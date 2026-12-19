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
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Servidor RTSP enxuto em Kotlin/JVM puro com RTP-over-TCP interleaved (RFC 2326 + RFC 6184).
 *
 * Endurecido na auditoria Goldfish:
 * - Estado de reprodução isolado por `ClientSession` (`DESCRIBE` não sequestra stream ativo)
 * - Máquina de estados estrita: `SETUP` exige `Transport: RTP/AVP/TCP` unicast; `PLAY` exige `SETUP` + `Session`
 * - Rate-limit anti-brute-force por IP (LRU limitado); sessões já autenticadas nunca caem por 429 externo
 * - Limite de conexões simultâneas (`Semaphore`), deadline total de autenticação (anti-Slowloris) e `keepAlive = true`
 * - `SPS`/`PPS` emitidos com Marker `M=0`, enfileiramento atômico de `SPS+PPS+IDR` e `rtpSeq` protegido por `txLock`
 */
class RtspTcpServer(
    private val port: Int = 8554,
    private val username: String = "celpoint",
    private val passwordProvider: () -> String,
    private val onLog: (String) -> Unit = {},
    private val maxConcurrentConnections: Int = DEFAULT_MAX_CONCURRENT_CONNECTIONS
) {
    @Volatile
    var isRunning: Boolean = false
        private set

    private val describeWaiters = AtomicInteger(0)

    val clientConnected: Boolean
        get() = (activeSession?.let { !it.closed } == true) || describeWaiters.get() > 0

    val streaming: Boolean
        get() = activeSession?.let { !it.closed && it.playing } == true

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPortCache: Int = port

    @Volatile
    private var activeSession: ClientSession? = null

    private val sessionLock = Any()
    private val authLock = Any()
    private val connectionPermits = Semaphore(maxConcurrentConnections.coerceAtLeast(1))
    private val openSockets: MutableSet<Socket> = Collections.synchronizedSet(HashSet())

    private val paramLock = Any()

    @Volatile
    private var paramSets: Pair<ByteArray?, ByteArray?> = null to null

    private val ssrc = 0x43454C50 // "CELP"
    private val threadCounter = AtomicInteger(0)
    private val random = SecureRandom()

    private class AuthRateState(var failedAttempts: Int = 0, var lockoutUntilMs: Long = 0L)

    private val authByIp = object : LinkedHashMap<String, AuthRateState>(MAX_AUTH_IPS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AuthRateState>?): Boolean =
            size > MAX_AUTH_IPS
    }

    private sealed class ReadResult {
        data class Request(val method: String, val headers: Map<String, String>) : ReadResult()
        data object IdleTimeout : ReadResult()
        data object Closed : ReadResult()
    }

    private class ClientSession(
        val socket: Socket,
        @Volatile var rtpChannel: Int = 0
    ) {
        val outboundQueue = ArrayBlockingQueue<ByteArray>(MAX_OUTBOUND_FRAMES)
        val txLock = Any()
        var rtpSeq: Int = 0

        @Volatile
        var playing: Boolean = false

        @Volatile
        var needIdrAfterDrop: Boolean = true

        @Volatile
        var closed: Boolean = false

        @Volatile
        var senderThread: Thread? = null

        fun close() {
            playing = false
            closed = true
            runCatching { socket.close() }
            senderThread?.interrupt()
        }
    }

    fun boundPort(): Int = serverSocket?.localPort ?: boundPortCache

    fun setParameterSets(spsNal: ByteArray?, ppsNal: ByteArray?) {
        synchronized(paramLock) {
            val (curSps, curPps) = paramSets
            val nextSps = if (spsNal != null && spsNal.isNotEmpty()) spsNal.copyOf() else curSps
            val nextPps = if (ppsNal != null && ppsNal.isNotEmpty()) ppsNal.copyOf() else curPps
            paramSets = nextSps to nextPps
        }
    }

    fun resetParameterSets() {
        synchronized(paramLock) {
            paramSets = null to null
        }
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
        val session = synchronized(sessionLock) {
            activeSession.also { activeSession = null }
        }
        session?.close()
    }

    /**
     * Desconecta o cliente ativo e fecha todos os sockets abertos (incluindo conexões
     * autenticadas pré-`SETUP`), usado ao rotacionar a senha RTSP.
     */
    fun disconnectAllClients() {
        disconnectClient()
        val snapshot = synchronized(openSockets) { openSockets.toList() }
        for (sock in snapshot) {
            runCatching { sock.close() }
        }
    }

    @Synchronized
    fun stop() {
        isRunning = false
        disconnectClient()
        runCatching { serverSocket?.close() }
        serverSocket = null
        val snapshot = synchronized(openSockets) { openSockets.toList() }
        for (sock in snapshot) {
            runCatching { sock.close() }
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        try {
            while (isRunning && serverSocket === ss) {
                val sock = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                if (!connectionPermits.tryAcquire()) {
                    runCatching { sock.close() }
                    continue
                }
                openSockets.add(sock)
                val started = runCatching {
                    Thread({
                        try {
                            serveClient(sock)
                        } catch (_: Exception) {
                            // Encerramento normal ou timeout do cliente
                        } finally {
                            openSockets.remove(sock)
                            runCatching { sock.close() }
                            connectionPermits.release()
                        }
                    }, "celpoint-rtsp-client-${threadCounter.incrementAndGet()}")
                        .apply { isDaemon = true }
                        .start()
                }.isSuccess
                if (!started) {
                    openSockets.remove(sock)
                    runCatching { sock.close() }
                    connectionPermits.release()
                }
            }
        } finally {
            runCatching { ss.close() }
            if (serverSocket === ss) {
                serverSocket = null
                isRunning = false
            }
        }
    }

    private fun serveClient(sock: Socket) {
        sock.soTimeout = CLIENT_TIMEOUT_MS
        sock.tcpNoDelay = true
        sock.keepAlive = true
        val remoteIp = sock.inetAddress?.hostAddress ?: "unknown"
        val input = BufferedInputStream(sock.getInputStream(), 8192)
        val os = sock.getOutputStream()
        val sessionId = generateSessionId()
        val session = ClientSession(sock, rtpChannel = 0)
        var attached = false
        var authenticated = false
        val authDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AUTH_DEADLINE_MS)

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
        }

        try {
            while (isRunning && !session.closed) {
                if (!authenticated) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(authDeadlineNs - System.nanoTime())
                    if (remainingMs <= 0L) break
                    sock.soTimeout = minOf(CLIENT_TIMEOUT_MS.toLong(), remainingMs).toInt().coerceAtLeast(1)
                }

                val readResult = readRequest(input, allowInterleavedBinary = session.playing)
                val req = when (readResult) {
                    is ReadResult.Request -> readResult
                    ReadResult.IdleTimeout -> {
                        if (session.playing && attached && activeSession === session) {
                            continue
                        }
                        break
                    }
                    ReadResult.Closed -> break
                }

                val method = req.method
                val headers = req.headers
                val cseq = headers["cseq"] ?: "0"

                if (method != "OPTIONS" && !authenticated) {
                    val nowMs = System.currentTimeMillis()
                    if (isAuthLockedOut(remoteIp, nowMs)) {
                        sendText(os, "RTSP/1.0 429 Too Many Requests\r\nCSeq: $cseq\r\nRetry-After: 30\r\n\r\n")
                        break
                    }
                    if (!authOk(headers)) {
                        recordAuthFailure(remoteIp, nowMs)
                        sendText(
                            os,
                            "RTSP/1.0 401 Unauthorized\r\nCSeq: $cseq\r\n" +
                                "WWW-Authenticate: Basic realm=\"CelpointRTSP\"\r\n\r\n"
                        )
                        continue
                    }
                    resetAuthFailures(remoteIp)
                    authenticated = true
                    sock.soTimeout = CLIENT_TIMEOUT_MS
                }

                when (method) {
                    "OPTIONS" -> sendText(
                        os,
                        "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n" +
                            "Public: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN\r\n\r\n"
                    )

                    "DESCRIBE" -> {
                        var sdp: String? = null
                        val localIp = sock.localAddress.hostAddress ?: "0.0.0.0"
                        describeWaiters.incrementAndGet()
                        try {
                            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L)
                            while (isRunning && !session.closed && System.nanoTime() < deadlineNs) {
                                sdp = buildSdp(localIp)
                                if (sdp != null) break
                                Thread.sleep(40L)
                            }
                        } finally {
                            describeWaiters.decrementAndGet()
                        }
                        if (sdp == null) {
                            sendText(os, "RTSP/1.0 503 Service Unavailable\r\nCSeq: $cseq\r\n\r\n")
                        } else {
                            val urlHost = formatHostForUrl(localIp)
                            val actualPort = boundPort()
                            sendText(
                                os,
                                "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n" +
                                    "Content-Base: rtsp://$urlHost:$actualPort/live/\r\n" +
                                    "Content-Type: application/sdp\r\n" +
                                    "Content-Length: ${sdp.toByteArray(StandardCharsets.US_ASCII).size}\r\n\r\n$sdp"
                            )
                        }
                    }

                    "SETUP" -> {
                        val transport = headers["transport"].orEmpty().trim()
                        if (transport.isEmpty()) {
                            sendText(os, "RTSP/1.0 400 Bad Request\r\nCSeq: $cseq\r\n\r\n")
                            continue
                        }
                        val tcpSpec = transport.split(',')
                            .map { it.trim() }
                            .firstOrNull { spec ->
                                spec.contains("RTP/AVP/TCP", ignoreCase = true) &&
                                    !spec.contains("multicast", ignoreCase = true)
                            }
                        if (tcpSpec == null) {
                            sendText(os, "RTSP/1.0 461 Unsupported Transport\r\nCSeq: $cseq\r\n\r\n")
                            continue
                        }
                        val match = INTERLEAVED_REGEX.find(tcpSpec)
                        val rtpChan = if (match != null) {
                            val parsed = match.groupValues[1].toIntOrNull()
                            if (parsed == null || parsed !in 0..254) {
                                sendText(os, "RTSP/1.0 400 Bad Request\r\nCSeq: $cseq\r\n\r\n")
                                continue
                            }
                            parsed
                        } else {
                            0
                        }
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
                        if (!attached) {
                            sendText(os, "RTSP/1.0 455 Method Not Valid in This State\r\nCSeq: $cseq\r\n\r\n")
                            continue
                        }
                        val reqSession = headers["session"]?.substringBefore(';')?.trim()
                        if (reqSession != sessionId) {
                            sendText(os, "RTSP/1.0 454 Session Not Found\r\nCSeq: $cseq\r\n\r\n")
                            continue
                        }
                        sock.soTimeout = PLAYING_TIMEOUT_MS
                        val urlHost = formatHostForUrl(sock.localAddress.hostAddress ?: "0.0.0.0")
                        val actualPort = boundPort()
                        val playReply = (
                            "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nSession: $sessionId\r\n" +
                                "RTP-Info: url=rtsp://$urlHost:$actualPort/live/streamid=0\r\n\r\n"
                            ).toByteArray(StandardCharsets.US_ASCII)
                        synchronized(session.txLock) {
                            synchronized(os) {
                                session.outboundQueue.clear()
                                session.needIdrAfterDrop = true
                                os.write(playReply)
                                if (!session.closed && activeSession === session) {
                                    session.playing = true
                                }
                                os.flush()
                            }
                        }
                        startSenderThread(session, os)
                    }

                    "GET_PARAMETER" -> {
                        val reqSession = headers["session"]?.substringBefore(';')?.trim()
                        if (attached && reqSession != null && reqSession != sessionId) {
                            sendText(os, "RTSP/1.0 454 Session Not Found\r\nCSeq: $cseq\r\n\r\n")
                            continue
                        }
                        sendText(os, "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nSession: $sessionId\r\n\r\n")
                    }

                    "TEARDOWN" -> {
                        val reqSession = headers["session"]?.substringBefore(';')?.trim()
                        if (attached && reqSession != null && reqSession != sessionId) {
                            sendText(os, "RTSP/1.0 454 Session Not Found\r\nCSeq: $cseq\r\n\r\n")
                            continue
                        }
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
                    }
                }
            }
        }, "celpoint-rtsp-tx-${threadCounter.incrementAndGet()}").apply {
            isDaemon = true
        }
        session.senderThread = thread
        thread.start()
    }

    private fun isAuthLockedOut(remoteIp: String, nowMs: Long): Boolean = synchronized(authLock) {
        val state = authByIp[remoteIp] ?: return false
        nowMs < state.lockoutUntilMs
    }

    private fun recordAuthFailure(remoteIp: String, nowMs: Long) {
        synchronized(authLock) {
            val state = authByIp.getOrPut(remoteIp) { AuthRateState() }
            state.failedAttempts++
            if (state.failedAttempts >= MAX_AUTH_FAILURES) {
                state.lockoutUntilMs = nowMs + AUTH_LOCKOUT_MS
                state.failedAttempts = 0
            }
        }
    }

    private fun resetAuthFailures(remoteIp: String) {
        synchronized(authLock) {
            authByIp.remove(remoteIp)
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
     * eventuais frames binários interleaved RTCP (`$`) somente quando [allowInterleavedBinary] é true.
     * Tolera `SocketTimeoutException` apenas antes de consumir o primeiro byte da próxima mensagem.
     */
    private fun readRequest(
        input: BufferedInputStream,
        allowInterleavedBinary: Boolean
    ): ReadResult {
        var requestLine: String
        var blanks = 0
        while (true) {
            input.mark(4)
            val first = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                return ReadResult.IdleTimeout
            }
            if (first == -1) return ReadResult.Closed
            if (first == '$'.code) {
                if (!allowInterleavedBinary) return ReadResult.Closed
                val ok = try {
                    val chan = input.read()
                    val hi = input.read()
                    val lo = input.read()
                    if (chan < 0 || hi < 0 || lo < 0) return ReadResult.Closed
                    val payloadLen = (hi shl 8) or lo
                    skipExact(input, payloadLen)
                } catch (_: SocketTimeoutException) {
                    return ReadResult.Closed
                }
                if (!ok) return ReadResult.Closed
                continue
            }
            input.reset()
            val line = try {
                readAsciiLine(input)
            } catch (_: SocketTimeoutException) {
                return ReadResult.Closed
            } ?: return ReadResult.Closed
            if (line.isNotBlank()) {
                requestLine = line
                break
            }
            if (++blanks > MAX_BLANK_LINES) return ReadResult.Closed
        }

        val method = requestLine.substringBefore(' ').uppercase()
        val headers = HashMap<String, String>()
        var headerCount = 0
        while (true) {
            val line = try {
                readAsciiLine(input)
            } catch (_: SocketTimeoutException) {
                return ReadResult.Closed
            } ?: return ReadResult.Closed
            if (line.isBlank()) break
            if (++headerCount > MAX_HEADERS) return ReadResult.Closed
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }

        val contentLenRaw = headers["content-length"]
        if (contentLenRaw != null) {
            val bodyLen = contentLenRaw.toIntOrNull() ?: return ReadResult.Closed
            if (bodyLen < 0 || bodyLen > MAX_BODY_BYTES) return ReadResult.Closed
            if (bodyLen > 0) {
                val consumed = try {
                    skipExact(input, bodyLen)
                } catch (_: SocketTimeoutException) {
                    return ReadResult.Closed
                }
                if (!consumed) return ReadResult.Closed
            }
        }
        return ReadResult.Request(method, headers)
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

    private fun formatHostForUrl(ip: String): String =
        if (ip.contains(':') && !ip.startsWith('[')) "[$ip]" else ip

    private fun buildSdp(ip: String): String? {
        val (s, p) = paramSets
        if (s == null || p == null) return null
        val addrType = if (ip.contains(':')) "IP6" else "IP4"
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
            append("o=- 0 0 IN $addrType $ip\r\n")
            append("s=CelpointSentinel\r\n")
            append("c=IN $addrType $ip\r\n")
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
     * pacotes RTP na fila limitada do cliente ativo de forma atômica por grupo (SPS+PPS+IDR).
     */
    fun onNal(nal: ByteArray, ptsUs: Long) {
        onAccessUnit(listOf(nal), ptsUs)
    }

    /**
     * Enfileira uma Access Unit inteira (ex.: `[SEI, slice1, slice2]`) marcando o bit RTP Marker
     * (`M=1`) exclusivamente no último NAL VCL (tipo `1..5`) da unidade, conforme RFC 6184 §5.1.
     */
    fun onAccessUnit(nals: List<ByteArray>, ptsUs: Long) {
        if (nals.isEmpty()) return
        val filtered = ArrayList<ByteArray>(nals.size)
        var newSps: ByteArray? = null
        var newPps: ByteArray? = null
        for (nal in nals) {
            if (nal.isEmpty()) continue
            val nalType = nal[0].toInt() and 0x1F
            when (nalType) {
                7 -> newSps = nal.copyOf()
                8 -> newPps = nal.copyOf()
                9, 10, 11, 12 -> Unit // AUD, EOSeq, EOStream, Filler descartados no RTSP
                else -> filtered += nal
            }
        }
        if (newSps != null || newPps != null) {
            setParameterSets(newSps, newPps)
        }
        if (filtered.isEmpty()) return
        val lastVclIndex = filtered.indexOfLast { (it[0].toInt() and 0x1F) in 1..5 }
        if (lastVclIndex < 0) return
        // Garante conforme RFC 6184 §5.1 que nenhum NAL não-VCL seja enviado após o pacote com M=1
        val trimmed = if (lastVclIndex < filtered.lastIndex) filtered.subList(0, lastVclIndex + 1) else filtered
        val hasIdr = trimmed.any { (it[0].toInt() and 0x1F) == 5 }

        val session = activeSession ?: return
        val (curSps, curPps) = paramSets
        synchronized(session.txLock) {
            if (session.closed || !session.playing) return
            if (session.needIdrAfterDrop && !hasIdr) return

            val nalsToSend = ArrayList<Pair<ByteArray, Boolean>>(trimmed.size + 2)
            if (hasIdr) {
                curSps?.let { nalsToSend += it to false }
                curPps?.let { nalsToSend += it to false }
            }
            for (idx in trimmed.indices) {
                nalsToSend += trimmed[idx] to (idx == lastVclIndex)
            }

            val totalPackets = nalsToSend.sumOf { (bytes, _) -> countRtpPackets(bytes.size) }
            if (session.outboundQueue.remainingCapacity() < totalPackets) {
                session.needIdrAfterDrop = true
                return
            }

            if (hasIdr) {
                session.needIdrAfterDrop = false
            }
            for ((bytes, isAuEnd) in nalsToSend) {
                val packets = packetizeNal(session, bytes, ptsUs, session.rtpChannel, isAuEnd)
                for (pkt in packets) {
                    if (!session.outboundQueue.offer(pkt)) {
                        session.needIdrAfterDrop = true
                        return
                    }
                }
            }
        }
    }

    private fun countRtpPackets(nalSize: Int): Int {
        if (nalSize <= MAX_RTP_PAYLOAD) return 1
        val maxFrag = MAX_RTP_PAYLOAD - 2
        val payloadBytes = nalSize - 1
        return (payloadBytes + maxFrag - 1) / maxFrag
    }

    private fun packetizeNal(
        session: ClientSession,
        nal: ByteArray,
        ptsUs: Long,
        rtpChannel: Int,
        isAccessUnitEnd: Boolean
    ): List<ByteArray> {
        val ts90k = ((ptsUs * 90L) / 1000L).toInt()
        if (nal.size <= MAX_RTP_PAYLOAD) {
            return listOf(buildInterleavedRtp(session, rtpChannel, nal, 0, nal.size, marker = isAccessUnitEnd, ts90k = ts90k))
        }
        val packets = ArrayList<ByteArray>(countRtpPackets(nal.size))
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
            packets += buildInterleavedRtp(
                session = session,
                channel = rtpChannel,
                payload = payload,
                offset = 0,
                len = payload.size,
                marker = isEnd && isAccessUnitEnd,
                ts90k = ts90k
            )
            offset += fragLen
        }
        return packets
    }

    private fun buildInterleavedRtp(
        session: ClientSession,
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
        val seq = session.rtpSeq++ and 0xFFFF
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
        private val INTERLEAVED_REGEX = Regex("""interleaved=(\d+)(?:-(\d+))?""", RegexOption.IGNORE_CASE)
        private const val AUTH_DEADLINE_MS = 10_000L
        private const val CLIENT_TIMEOUT_MS = 15_000
        private const val PLAYING_TIMEOUT_MS = 60_000
        private const val MAX_AUTH_FAILURES = 5
        private const val AUTH_LOCKOUT_MS = 30_000L
        private const val MAX_AUTH_IPS = 64
        private const val MAX_BLANK_LINES = 8
        private const val MAX_HEADERS = 32
        private const val MAX_LINE = 1024
        private const val MAX_BODY_BYTES = 4096
        private const val MAX_RTP_PAYLOAD = 1400
        private const val MAX_OUTBOUND_FRAMES = 512
        private const val DEFAULT_MAX_CONCURRENT_CONNECTIONS = 4
    }
}
