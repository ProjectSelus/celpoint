package com.celpoint.feature.camera

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Servidor RTSP enxuto em Kotlin/JVM puro com RTP-over-TCP interleaved (RFC 2326 + RFC 6184).
 *
 * Endurecido na auditoria Goldfish:
 * - Fila limitada por sessão + thread emissora dedicada (um cliente travado NUNCA bloqueia a câmera)
 * - Suporte a pacotes binários RTCP interleaved (`$`) no stream TCP durante PLAY sem corromper parser ASCII
 * - Sobrevive a timeouts ociosos no loop de controle durante PLAY (`ffplay`/`mpv` sem `GET_PARAMETER`)
 * - `reuseAddress = true`, `sessionId` aleatório, rate limit anti-brute-force e `disconnectClient()`
 */
class RtspTcpServer(
    private val port: Int = 8554,
    private val username: String = "celpoint",
    private val passwordProvider: () -> String,
    private val onLog: (String) -> Unit = {}
) {
    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var clientConnected: Boolean = false
        private set

    @Volatile
    private var playing: Boolean = false

    val streaming: Boolean get() = playing

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPortCache: Int = port

    @Volatile
    private var activeSession: ClientSession? = null

    private val sessionLock = Any()

    @Volatile
    private var sps: ByteArray? = null

    @Volatile
    private var pps: ByteArray? = null

    @Volatile
    private var needIdrAfterDrop = false

    private var rtpSeq = 0
    private val ssrc = 0x43454C50 // "CELP"
    private val threadCounter = AtomicInteger(0)
    private val random = SecureRandom()

    private var failedAuthAttempts = 0
    private var lockoutUntilMs = 0L

    private class ClientSession(
        val socket: Socket,
        @Volatile var rtpChannel: Int = 0
    ) {
        val outboundQueue = ArrayBlockingQueue<ByteArray>(MAX_OUTBOUND_FRAMES)

        @Volatile
        var closed = false

        @Volatile
        var senderThread: Thread? = null

        fun close() {
            closed = true
            runCatching { socket.close() }
            senderThread?.interrupt()
        }
    }

    fun boundPort(): Int = serverSocket?.localPort ?: boundPortCache

    fun setParameterSets(spsNal: ByteArray?, ppsNal: ByteArray?) {
        if (spsNal != null && spsNal.isNotEmpty()) sps = spsNal.copyOf()
        if (ppsNal != null && ppsNal.isNotEmpty()) pps = ppsNal.copyOf()
    }

    @Synchronized
    fun start() {
        if (isRunning) return
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 4)
        }
        serverSocket = ss
        boundPortCache = ss.localPort
        isRunning = true
        Thread({ acceptLoop(ss) }, "celpoint-rtsp-accept-${threadCounter.incrementAndGet()}")
            .apply { isDaemon = true }
            .start()
        onLog("Servidor RTSP ativo na porta ${ss.localPort}.")
    }

    fun disconnectClient() {
        playing = false
        clientConnected = false
        val session = synchronized(sessionLock) {
            activeSession.also { activeSession = null }
        }
        session?.close()
    }

    @Synchronized
    fun stop() {
        isRunning = false
        disconnectClient()
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun acceptLoop(ss: ServerSocket) {
        try {
            while (isRunning && serverSocket === ss) {
                val sock = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                Thread({
                    try {
                        serveClient(sock)
                    } catch (_: Exception) {
                        // Encerramento normal ou timeout do cliente
                    }
                }, "celpoint-rtsp-client-${threadCounter.incrementAndGet()}")
                    .apply { isDaemon = true }
                    .start()
            }
        } finally {
            if (serverSocket === ss) {
                isRunning = false
            }
        }
    }

    private fun serveClient(sock: Socket) {
        sock.soTimeout = CLIENT_TIMEOUT_MS
        sock.tcpNoDelay = true
        val input = BufferedInputStream(sock.getInputStream(), 8192)
        val os = sock.getOutputStream()
        val sessionId = generateSessionId()
        var session = ClientSession(sock, rtpChannel = 0)
        var attached = false

        fun attachSession(rtpChan: Int) {
            val previous = synchronized(sessionLock) {
                val prev = activeSession
                session.rtpChannel = rtpChan
                if (attached && prev === session) {
                    null
                } else {
                    activeSession = session
                    attached = true
                    if (prev !== session) prev else null
                }
            }
            previous?.close()
            clientConnected = true
        }

        try {
            while (isRunning) {
                val req = try {
                    readRequest(input)
                } catch (_: SocketTimeoutException) {
                    if (playing && attached && activeSession === session) {
                        continue
                    }
                    break
                } ?: break

                val method = req.first
                val headers = req.second
                val cseq = headers["cseq"] ?: "0"

                if (method != "OPTIONS") {
                    if (System.currentTimeMillis() < lockoutUntilMs) {
                        sendText(os, "RTSP/1.0 429 Too Many Requests\r\nCSeq: $cseq\r\nRetry-After: 30\r\n\r\n")
                        break
                    }
                    if (!authOk(headers)) {
                        recordAuthFailure()
                        sendText(
                            os,
                            "RTSP/1.0 401 Unauthorized\r\nCSeq: $cseq\r\n" +
                                "WWW-Authenticate: Basic realm=\"CelpointRTSP\"\r\n\r\n"
                        )
                        continue
                    }
                    synchronized(sessionLock) { failedAuthAttempts = 0 }
                }

                when (method) {
                    "OPTIONS" -> sendText(
                        os,
                        "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n" +
                            "Public: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN\r\n\r\n"
                    )

                    "DESCRIBE" -> {
                        attachSession(0)
                        var sdp: String? = null
                        val deadline = System.currentTimeMillis() + 3_000L
                        while (isRunning && System.currentTimeMillis() < deadline) {
                            sdp = buildSdp(sock.localAddress.hostAddress ?: "0.0.0.0")
                            if (sdp != null) break
                            Thread.sleep(40L)
                        }
                        if (sdp == null) {
                            sendText(os, "RTSP/1.0 503 Service Unavailable\r\nCSeq: $cseq\r\n\r\n")
                        } else {
                            val localIp = sock.localAddress.hostAddress ?: "0.0.0.0"
                            val actualPort = boundPort()
                            sendText(
                                os,
                                "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n" +
                                    "Content-Base: rtsp://$localIp:$actualPort/live/\r\n" +
                                    "Content-Type: application/sdp\r\n" +
                                    "Content-Length: ${sdp.toByteArray(StandardCharsets.US_ASCII).size}\r\n\r\n$sdp"
                            )
                        }
                    }

                    "SETUP" -> {
                        val transport = headers["transport"].orEmpty()
                        if (!transport.contains("RTP/AVP/TCP", ignoreCase = true) && transport.isNotEmpty()) {
                            sendText(os, "RTSP/1.0 461 Unsupported Transport\r\nCSeq: $cseq\r\n\r\n")
                            continue
                        }
                        val match = Regex("""interleaved=(\d+)-(\d+)""").find(transport)
                        val rtpChan = match?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 254) ?: 0
                        val rtcpChan = (rtpChan + 1).coerceIn(1, 255)
                        attachSession(rtpChan)
                        sendText(
                            os,
                            "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n" +
                                "Transport: RTP/AVP/TCP;unicast;interleaved=$rtpChan-$rtcpChan;ssrc=${Integer.toHexString(ssrc)}\r\n" +
                                "Session: $sessionId;timeout=60\r\n\r\n"
                        )
                    }

                    "PLAY" -> {
                        if (!attached) attachSession(0)
                        sock.soTimeout = PLAYING_TIMEOUT_MS
                        val localIp = sock.localAddress.hostAddress ?: "0.0.0.0"
                        val actualPort = boundPort()
                        startSenderThread(session, os)
                        needIdrAfterDrop = true
                        playing = true
                        sendText(
                            os,
                            "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nSession: $sessionId\r\n" +
                                "RTP-Info: url=rtsp://$localIp:$actualPort/live/streamid=0\r\n\r\n"
                        )
                    }

                    "GET_PARAMETER" -> {
                        sendText(os, "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nSession: $sessionId\r\n\r\n")
                    }

                    "TEARDOWN" -> {
                        sendText(os, "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nSession: $sessionId\r\n\r\n")
                        break
                    }

                    else -> sendText(os, "RTSP/1.0 405 Method Not Allowed\r\nCSeq: $cseq\r\n\r\n")
                }
            }
        } finally {
            session.close()
            synchronized(sessionLock) {
                if (activeSession === session) {
                    activeSession = null
                    playing = false
                    clientConnected = false
                }
            }
        }
    }

    private fun startSenderThread(session: ClientSession, os: OutputStream) {
        if (session.senderThread != null) return
        val thread = Thread({
            try {
                while (isRunning && !session.closed) {
                    val frame = session.outboundQueue.poll(500L, TimeUnit.MILLISECONDS) ?: continue
                    synchronized(os) {
                        os.write(frame)
                        if (session.outboundQueue.isEmpty()) {
                            os.flush()
                        }
                    }
                }
            } catch (_: Exception) {
                // Cliente desconectou ou falhou escrita
            } finally {
                session.close()
                synchronized(sessionLock) {
                    if (activeSession === session) {
                        activeSession = null
                        playing = false
                        clientConnected = false
                    }
                }
            }
        }, "celpoint-rtsp-tx-${threadCounter.incrementAndGet()}").apply {
            isDaemon = true
        }
        session.senderThread = thread
        thread.start()
    }

    @Synchronized
    private fun recordAuthFailure() {
        failedAuthAttempts++
        if (failedAuthAttempts >= 5) {
            lockoutUntilMs = System.currentTimeMillis() + 30_000L
            failedAuthAttempts = 0
        }
    }

    private fun authOk(headers: Map<String, String>): Boolean {
        val expectedPass = passwordProvider()
        if (expectedPass.isBlank()) return false
        val auth = headers["authorization"] ?: return false
        if (!auth.startsWith("Basic ", ignoreCase = true)) return false
        val token = auth.substring(6).trim()
        val decoded = runCatching {
            String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8)
        }.getOrNull() ?: return false
        val colon = decoded.indexOf(':')
        if (colon <= 0) return false
        val user = decoded.substring(0, colon)
        val pass = decoded.substring(colon + 1)
        val userOk = MessageDigest.isEqual(
            user.toByteArray(StandardCharsets.UTF_8),
            username.toByteArray(StandardCharsets.UTF_8)
        )
        val passOk = MessageDigest.isEqual(
            pass.toByteArray(StandardCharsets.UTF_8),
            expectedPass.toByteArray(StandardCharsets.UTF_8)
        )
        return userOk && passOk
    }

    /**
     * Lê uma requisição RTSP diretamente de [BufferedInputStream], descartando de forma limpa
     * eventuais frames binários interleaved RTCP (`$` + canal + 2B len + payload).
     */
    private fun readRequest(input: BufferedInputStream): Pair<String, Map<String, String>>? {
        var requestLine: String
        var blanks = 0
        while (true) {
            input.mark(4)
            val first = input.read()
            if (first == -1) return null
            if (first == '$'.code) {
                val chan = input.read()
                val hi = input.read()
                val lo = input.read()
                if (chan < 0 || hi < 0 || lo < 0) return null
                val payloadLen = (hi shl 8) or lo
                if (!skipExact(input, payloadLen)) return null
                continue
            }
            input.reset()
            val line = readAsciiLine(input) ?: return null
            if (line.isNotBlank()) {
                requestLine = line
                break
            }
            if (++blanks > MAX_BLANK_LINES) return null
        }

        val method = requestLine.substringBefore(' ').uppercase()
        val headers = HashMap<String, String>()
        var headerCount = 0
        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isBlank()) break
            if (++headerCount > MAX_HEADERS) return null
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        return method to headers
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString(StandardCharsets.US_ASCII.name())
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (baos.size() >= MAX_LINE) return null
                baos.write(b)
            }
        }
        return baos.toString(StandardCharsets.US_ASCII.name())
    }

    private fun skipExact(input: InputStream, count: Int): Boolean {
        var rem = count
        while (rem > 0) {
            val skipped = input.skip(rem.toLong())
            if (skipped > 0) {
                rem -= skipped.toInt()
            } else {
                if (input.read() < 0) return false
                rem--
            }
        }
        return true
    }

    private fun buildSdp(ip: String): String? {
        val s = sps ?: return null
        val p = pps ?: return null
        val enc = Base64.getEncoder()
        val spsB64 = enc.encodeToString(s)
        val ppsB64 = enc.encodeToString(p)
        val profileLevel = if (s.size >= 4) {
            "%02x%02x%02x".format(s[1], s[2], s[3])
        } else {
            "42c01f"
        }
        return buildString {
            append("v=0\r\n")
            append("o=- 0 0 IN IP4 $ip\r\n")
            append("s=CelpointSentinel\r\n")
            append("c=IN IP4 $ip\r\n")
            append("t=0 0\r\n")
            append("m=video 0 RTP/AVP 96\r\n")
            append("a=rtpmap:96 H264/90000\r\n")
            append("a=fmtp:96 packetization-mode=1;profile-level-id=$profileLevel;")
            append("sprop-parameter-sets=$spsB64,$ppsB64\r\n")
            append("a=control:streamid=0\r\n")
        }
    }

    /**
     * Chamado na thread do encoder sem nunca bloquear em I/O de rede: apenas enfileira
     * pacotes RTP na fila limitada do cliente ativo.
     */
    fun onNal(nal: ByteArray, ptsUs: Long) {
        if (nal.isEmpty()) return
        val nalType = nal[0].toInt() and 0x1F
        if (nalType == 7) {
            sps = nal.copyOf()
            return
        }
        if (nalType == 8) {
            pps = nal.copyOf()
            return
        }
        if (!playing) return
        val session = activeSession ?: return
        if (session.closed) return

        val isIdr = (nalType == 5)
        if (needIdrAfterDrop && !isIdr) return
        if (isIdr) {
            needIdrAfterDrop = false
            sps?.let { enqueueNal(session, it, ptsUs) }
            pps?.let { enqueueNal(session, it, ptsUs) }
        }
        enqueueNal(session, nal, ptsUs)
    }

    private fun enqueueNal(session: ClientSession, nal: ByteArray, ptsUs: Long) {
        val packets = packetizeNal(nal, ptsUs, session.rtpChannel)
        if (session.outboundQueue.remainingCapacity() < packets.size) {
            needIdrAfterDrop = true
            return
        }
        for (pkt in packets) {
            if (!session.outboundQueue.offer(pkt)) {
                needIdrAfterDrop = true
                return
            }
        }
    }

    private fun packetizeNal(nal: ByteArray, ptsUs: Long, rtpChannel: Int): List<ByteArray> {
        val ts90k = ((ptsUs * 90L) / 1000L).toInt()
        if (nal.size <= MAX_RTP_PAYLOAD) {
            return listOf(buildInterleavedRtp(rtpChannel, nal, 0, nal.size, marker = true, ts90k = ts90k))
        }
        val packets = ArrayList<ByteArray>((nal.size / (MAX_RTP_PAYLOAD - 2)) + 1)
        val nalHeader = nal[0].toInt()
        val fuIndicator = ((nalHeader and 0xE0) or 28).toByte()
        val nalType = nalHeader and 0x1F
        var offset = 1
        val maxFrag = MAX_RTP_PAYLOAD - 2
        while (offset < nal.size) {
            val remaining = nal.size - offset
            val fragLen = minOf(maxFrag, remaining)
            val isStart = offset == 1
            val isEnd = offset + fragLen == nal.size
            var fuHeader = nalType
            if (isStart) fuHeader = fuHeader or 0x80
            if (isEnd) fuHeader = fuHeader or 0x40
            val payload = ByteArray(2 + fragLen)
            payload[0] = fuIndicator
            payload[1] = fuHeader.toByte()
            System.arraycopy(nal, offset, payload, 2, fragLen)
            packets += buildInterleavedRtp(rtpChannel, payload, 0, payload.size, marker = isEnd, ts90k = ts90k)
            offset += fragLen
        }
        return packets
    }

    private fun buildInterleavedRtp(
        channel: Int,
        payload: ByteArray,
        offset: Int,
        len: Int,
        marker: Boolean,
        ts90k: Int
    ): ByteArray {
        val rtpLen = 12 + len
        val frame = ByteArray(4 + rtpLen)
        frame[0] = '$'.code.toByte()
        frame[1] = channel.toByte()
        frame[2] = ((rtpLen ushr 8) and 0xFF).toByte()
        frame[3] = (rtpLen and 0xFF).toByte()

        frame[4] = 0x80.toByte()
        frame[5] = ((if (marker) 0x80 else 0x00) or 96).toByte()
        val seq = rtpSeq++ and 0xFFFF
        frame[6] = ((seq ushr 8) and 0xFF).toByte()
        frame[7] = (seq and 0xFF).toByte()
        frame[8] = ((ts90k ushr 24) and 0xFF).toByte()
        frame[9] = ((ts90k ushr 16) and 0xFF).toByte()
        frame[10] = ((ts90k ushr 8) and 0xFF).toByte()
        frame[11] = (ts90k and 0xFF).toByte()
        frame[12] = ((ssrc ushr 24) and 0xFF).toByte()
        frame[13] = ((ssrc ushr 16) and 0xFF).toByte()
        frame[14] = ((ssrc ushr 8) and 0xFF).toByte()
        frame[15] = (ssrc and 0xFF).toByte()
        System.arraycopy(payload, offset, frame, 16, len)
        return frame
    }

    private fun sendText(os: OutputStream, msg: String) {
        synchronized(os) {
            os.write(msg.toByteArray(StandardCharsets.US_ASCII))
            os.flush()
        }
    }

    private fun generateSessionId(): String {
        val bytes = ByteArray(6).also { random.nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    companion object {
        private const val CLIENT_TIMEOUT_MS = 15_000
        private const val PLAYING_TIMEOUT_MS = 60_000
        private const val MAX_BLANK_LINES = 8
        private const val MAX_HEADERS = 32
        private const val MAX_LINE = 1024
        private const val MAX_RTP_PAYLOAD = 1400
        private const val MAX_OUTBOUND_FRAMES = 96
    }
}
