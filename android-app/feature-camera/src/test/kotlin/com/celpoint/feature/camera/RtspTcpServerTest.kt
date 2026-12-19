package com.celpoint.feature.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RtspTcpServerTest {
    private fun readRtpFrame(input: InputStream): Pair<Int, ByteArray> {
        val marker = input.read()
        assertEquals('$'.code, marker)
        val channel = input.read()
        val hi = input.read()
        val lo = input.read()
        val len = (hi shl 8) or lo
        val payload = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(payload, off, len - off)
            if (n < 0) break
            off += n
        }
        return channel to payload
    }

    private fun readHeadersFrom(input: InputStream): List<String> {
        val lines = mutableListOf<String>()
        while (true) {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b == -1) return lines
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
            }
            val line = sb.toString()
            if (line.isEmpty()) break
            lines += line
        }
        return lines
    }

    private fun extractSessionId(headers: List<String>): String {
        val raw = headers.first { it.startsWith("Session:", ignoreCase = true) }
            .substringAfter(':')
            .substringBefore(';')
            .trim()
        assertTrue("Missing Session ID in headers: $headers", raw.isNotEmpty())
        return raw
    }

    private fun readExactBytes(input: InputStream, count: Int) {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) break
            off += n
        }
    }

    private fun createConfiguredServer(
        maxConcurrentConnections: Int = 4,
        withParameterSets: Boolean = true
    ): RtspTcpServer {
        return RtspTcpServer(
            port = 0,
            username = "celpoint",
            passwordProvider = { "rtsp-secret-123" },
            maxConcurrentConnections = maxConcurrentConnections
        ).apply {
            if (withParameterSets) {
                setParameterSets(
                    byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F),
                    byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
                )
            }
            start()
        }
    }

    @Test
    fun enforcesAuthStreamsFuAHandlesBinaryRtcpAndReconnects() {
        val server = createConfiguredServer()
        try {
            val port = server.boundPort()
            val auth = Base64.getEncoder().encodeToString("celpoint:rtsp-secret-123".toByteArray())

            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()

                // DESCRIBE sem auth -> 401
                out.write("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("401 Unauthorized"))

                // DESCRIBE autenticado -> 200 + SDP
                out.write(
                    ("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 2\r\n" +
                        "Authorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                val descHeaders = readHeadersFrom(input)
                assertTrue(descHeaders.first().contains("200 OK"))
                val len = descHeaders.first { it.startsWith("Content-Length:", true) }
                    .substringAfter(':').trim().toInt()
                val sdpBytes = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = input.read(sdpBytes, off, len - off)
                    if (n < 0) break
                    off += n
                }
                val sdp = String(sdpBytes, StandardCharsets.US_ASCII)
                assertTrue(sdp.contains("m=video 0 RTP/AVP 96"))
                assertTrue(sdp.contains("sprop-parameter-sets="))

                // SETUP UDP nao suportado -> 461
                out.write(
                    ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 3\r\n" +
                        "Authorization: Basic $auth\r\nTransport: RTP/AVP;unicast;client_port=5000-5001\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("461 Unsupported Transport"))

                // SETUP TCP interleaved=2-3 -> 200
                out.write(
                    ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 4\r\n" +
                        "Authorization: Basic $auth\r\nTransport: RTP/AVP/TCP;unicast;interleaved=2-3\r\n\r\n").toByteArray()
                )
                out.flush()
                val setupHeaders = readHeadersFrom(input)
                assertTrue(setupHeaders.first().contains("200 OK"))
                val sessionId = extractSessionId(setupHeaders)

                // PLAY -> 200 (with Session header)
                out.write(
                    ("PLAY rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 5\r\n" +
                        "Session: $sessionId\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("200 OK"))
                assertTrue(server.streaming)

                // Cliente envia pacote binario RTCP interleaved ($) durante PLAY -> servidor nao corrompe parser
                out.write(byteArrayOf('$'.code.toByte(), 3, 0, 4, 0x01, 0x02, 0x03, 0x04))
                out.flush()

                // Envia IDR grande (3000 bytes) -> SPS/PPS (M=0) + fragmentos FU-A (S=1 ... E=1, M=1) no canal 2
                val bigIdr = ByteArray(3000) { 0x11 }.apply { this[0] = 0x65 }
                server.onNal(bigIdr, ptsUs = 100_000L)

                val (chSps, pktSps) = readRtpFrame(input)
                val (chPps, pktPps) = readRtpFrame(input)
                val (chFrag1, pktFrag1) = readRtpFrame(input)
                val (chFrag2, pktFrag2) = readRtpFrame(input)
                val (chFrag3, pktFrag3) = readRtpFrame(input)

                assertEquals(2, chSps)
                assertEquals(2, chPps)
                assertEquals(2, chFrag1)
                assertEquals(2, chFrag2)
                assertEquals(2, chFrag3)
                assertEquals(7, pktSps[12].toInt() and 0x1F)
                assertEquals(8, pktPps[12].toInt() and 0x1F)
                // RFC 6184 §5.1: SPS/PPS must have Marker bit M=0; final VCL fragment must have M=1
                assertEquals(0, pktSps[1].toInt() and 0x80)
                assertEquals(0, pktPps[1].toInt() and 0x80)
                assertEquals(0, pktFrag1[1].toInt() and 0x80)
                assertEquals(0, pktFrag2[1].toInt() and 0x80)
                assertEquals(0x80, pktFrag3[1].toInt() and 0x80)
                assertEquals(28, pktFrag1[12].toInt() and 0x1F) // FU-A indicator
                assertTrue((pktFrag1[13].toInt() and 0x80) != 0) // S bit
                assertTrue((pktFrag3[13].toInt() and 0x40) != 0) // E bit

                // GET_PARAMETER continua respondendo 200 OK apos RTCP binario
                out.write(
                    ("GET_PARAMETER rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 6\r\n" +
                        "Session: $sessionId\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("200 OK"))

                // TEARDOWN encerra sessao corretamente
                out.write(
                    ("TEARDOWN rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 7\r\n" +
                        "Session: $sessionId\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("200 OK"))
            }

            // Reconexao imediata por novo cliente
            Socket("127.0.0.1", port).use { sock2 ->
                sock2.soTimeout = 3_000
                sock2.getOutputStream().write("OPTIONS rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                sock2.getOutputStream().flush()
                val reader2 = BufferedReader(InputStreamReader(sock2.getInputStream()))
                assertTrue(reader2.readLine().contains("200 OK"))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun enforcesStrictStateMachineSetupTransportAndSessionValidation() {
        val server = createConfiguredServer()
        try {
            val port = server.boundPort()
            val auth = Base64.getEncoder().encodeToString("celpoint:rtsp-secret-123".toByteArray())

            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 3_000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()

                // PLAY before SETUP -> 455 Method Not Valid in This State
                out.write(
                    ("PLAY rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n" +
                        "Authorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("455 Method Not Valid in This State"))
                assertFalse(server.streaming)

                // SETUP without Transport -> 400 Bad Request
                out.write(
                    ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 2\r\n" +
                        "Authorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("400 Bad Request"))
                assertFalse(server.clientConnected)

                // Valid SETUP with single-channel interleaved=2
                out.write(
                    ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 3\r\n" +
                        "Authorization: Basic $auth\r\nTransport: RTP/AVP/TCP;unicast;interleaved=2\r\n\r\n").toByteArray()
                )
                out.flush()
                val setupHeaders = readHeadersFrom(input)
                assertTrue(setupHeaders.first().contains("200 OK"))
                assertTrue(setupHeaders.any { it.contains("interleaved=2-3") })
                val sessionId = extractSessionId(setupHeaders)

                // PLAY with wrong Session -> 454 Session Not Found
                out.write(
                    ("PLAY rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 4\r\n" +
                        "Session: deadbeef0000\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("454 Session Not Found"))
                assertFalse(server.streaming)

                // PLAY with correct Session -> 200 OK, then disconnectClient() stops streaming
                out.write(
                    ("PLAY rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 5\r\n" +
                        "Session: $sessionId\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("200 OK"))
                assertTrue(server.streaming)

                server.disconnectClient()
                assertFalse(server.streaming)
                assertEquals(-1, input.read())
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun describeWithoutParameterSetsReturns503AndOversizedHeaderClosesConnection() {
        val server = createConfiguredServer(withParameterSets = false)
        try {
            val port = server.boundPort()
            val auth = Base64.getEncoder().encodeToString("celpoint:rtsp-secret-123".toByteArray())

            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()
                out.write(
                    ("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n" +
                        "Authorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("503 Service Unavailable"))
            }

            // Header line > MAX_LINE (1024) must close connection instead of executing truncated request
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 3_000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()
                val huge = "A".repeat(1200)
                out.write(
                    ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n" +
                        "User-Agent: $huge\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertEquals(-1, input.read())
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun describeAndRejectedUdpSetupDoNotHijackActivePlayingClient() {
        val server = createConfiguredServer()
        try {
            val port = server.boundPort()
            val auth = Base64.getEncoder().encodeToString("celpoint:rtsp-secret-123".toByteArray())

            Socket("127.0.0.1", port).use { sockA ->
                sockA.soTimeout = 5_000
                val outA = sockA.getOutputStream()
                val inA = sockA.getInputStream()

                outA.write(
                    ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n" +
                        "Authorization: Basic $auth\r\nTransport: RTP/AVP/TCP;unicast;interleaved=2-3\r\n\r\n").toByteArray()
                )
                outA.flush()
                val sessionA = extractSessionId(readHeadersFrom(inA))

                outA.write(
                    ("PLAY rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 2\r\n" +
                        "Session: $sessionA\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                )
                outA.flush()
                assertTrue(readHeadersFrom(inA).first().contains("200 OK"))
                assertTrue(server.streaming)

                // Client B sends DESCRIBE + rejected UDP SETUP (461) + empty SETUP (400) and disconnects
                Socket("127.0.0.1", port).use { sockB ->
                    sockB.soTimeout = 5_000
                    val outB = sockB.getOutputStream()
                    val inB = sockB.getInputStream()

                    outB.write(
                        ("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n" +
                            "Authorization: Basic $auth\r\n\r\n").toByteArray()
                    )
                    outB.flush()
                    val descHeaders = readHeadersFrom(inB)
                    assertTrue(descHeaders.first().contains("200 OK"))
                    val sdpLen = descHeaders.first { it.startsWith("Content-Length:", true) }
                        .substringAfter(':').trim().toInt()
                    readExactBytes(inB, sdpLen)

                    outB.write(
                        ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 2\r\n" +
                            "Authorization: Basic $auth\r\nTransport: RTP/AVP;unicast;client_port=5000-5001\r\n\r\n").toByteArray()
                    )
                    outB.flush()
                    assertTrue(readHeadersFrom(inB).first().contains("461 Unsupported Transport"))

                    outB.write(
                        ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 3\r\n" +
                            "Authorization: Basic $auth\r\n\r\n").toByteArray()
                    )
                    outB.flush()
                    assertTrue(readHeadersFrom(inB).first().contains("400 Bad Request"))
                }

                // Client A must still be streaming and receive IDR frames on channel 2
                assertTrue(server.streaming)
                val idr = ByteArray(100) { 0x22 }.apply { this[0] = 0x65 }
                server.onNal(idr, ptsUs = 200_000L)

                val (chSps, pktSps) = readRtpFrame(inA)
                val (chPps, pktPps) = readRtpFrame(inA)
                val (chIdr, pktIdr) = readRtpFrame(inA)
                assertEquals(2, chSps)
                assertEquals(2, chPps)
                assertEquals(2, chIdr)
                assertEquals(7, pktSps[12].toInt() and 0x1F)
                assertEquals(8, pktPps[12].toInt() and 0x1F)
                assertEquals(5, pktIdr[12].toInt() and 0x1F)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun newClientNegotiatingChannel2AfterClientAOnChannel0ReceivesOnlyChannel2AfterPlay() {
        val server = createConfiguredServer()
        try {
            val port = server.boundPort()
            val auth = Base64.getEncoder().encodeToString("celpoint:rtsp-secret-123".toByteArray())

            val sockA = Socket("127.0.0.1", port)
            sockA.soTimeout = 5_000
            try {
                val outA = sockA.getOutputStream()
                val inA = sockA.getInputStream()

                outA.write(
                    ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n" +
                        "Authorization: Basic $auth\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n\r\n").toByteArray()
                )
                outA.flush()
                val sessionA = extractSessionId(readHeadersFrom(inA))

                outA.write(
                    ("PLAY rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 2\r\n" +
                        "Session: $sessionA\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                )
                outA.flush()
                assertTrue(readHeadersFrom(inA).first().contains("200 OK"))
                assertTrue(server.streaming)

                Socket("127.0.0.1", port).use { sockB ->
                    sockB.soTimeout = 5_000
                    val outB = sockB.getOutputStream()
                    val inB = sockB.getInputStream()

                    outB.write(
                        ("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n" +
                            "Authorization: Basic $auth\r\n\r\n").toByteArray()
                    )
                    outB.flush()
                    val descHeaders = readHeadersFrom(inB)
                    assertTrue(descHeaders.first().contains("200 OK"))
                    val sdpLen = descHeaders.first { it.startsWith("Content-Length:", true) }
                        .substringAfter(':').trim().toInt()
                    readExactBytes(inB, sdpLen)

                    outB.write(
                        ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 2\r\n" +
                            "Authorization: Basic $auth\r\nTransport: RTP/AVP/TCP;unicast;interleaved=2-3\r\n\r\n").toByteArray()
                    )
                    outB.flush()
                    val sessionB = extractSessionId(readHeadersFrom(inB))

                    // Client A must be disconnected after Client B completes valid TCP SETUP
                    assertEquals(-1, inA.read())

                    // Push IDR BEFORE Client B sends PLAY: must NOT leak on channel 0
                    val staleIdr = ByteArray(80) { 0x33 }.apply { this[0] = 0x65 }
                    server.onNal(staleIdr, ptsUs = 100_000L)
                    assertFalse(server.streaming)

                    outB.write(
                        ("PLAY rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 3\r\n" +
                            "Session: $sessionB\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                    )
                    outB.flush()
                    assertTrue(readHeadersFrom(inB).first().contains("200 OK"))
                    assertTrue(server.streaming)

                    val freshIdr = ByteArray(90) { 0x44 }.apply { this[0] = 0x65 }
                    server.onNal(freshIdr, ptsUs = 300_000L)

                    val (chSps, pktSps) = readRtpFrame(inB)
                    val (chPps, pktPps) = readRtpFrame(inB)
                    val (chIdr, pktIdr) = readRtpFrame(inB)
                    assertEquals(2, chSps)
                    assertEquals(2, chPps)
                    assertEquals(2, chIdr)
                    assertEquals(7, pktSps[12].toInt() and 0x1F)
                    assertEquals(8, pktPps[12].toInt() and 0x1F)
                    assertEquals(5, pktIdr[12].toInt() and 0x1F)
                    assertEquals(0x44.toByte(), pktIdr[13])
                }
            } finally {
                runCatching { sockA.close() }
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun enforcesConcurrentConnectionLimitAndConcurrentAuthLockout429() {
        val server = createConfiguredServer(maxConcurrentConnections = 2)
        try {
            val port = server.boundPort()
            val held1 = Socket("127.0.0.1", port).apply { soTimeout = 3_000 }
            val held2 = Socket("127.0.0.1", port).apply { soTimeout = 3_000 }
            try {
                held1.getOutputStream().write("OPTIONS rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                held1.getOutputStream().flush()
                assertTrue(readHeadersFrom(held1.getInputStream()).first().contains("200 OK"))

                held2.getOutputStream().write("OPTIONS rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                held2.getOutputStream().flush()
                assertTrue(readHeadersFrom(held2.getInputStream()).first().contains("200 OK"))

                // 3rd connection must be rejected with EOF (must NOT pass via SocketTimeoutException)
                Socket("127.0.0.1", port).use { overflow ->
                    overflow.soTimeout = 2_000
                    try {
                        val firstByte = overflow.getInputStream().read()
                        assertEquals("Expected immediate EOF for 3rd connection", -1, firstByte)
                    } catch (ex: SocketTimeoutException) {
                        fail("3rd connection timed out instead of being rejected immediately: ${ex.message}")
                    }
                }
            } finally {
                runCatching { held1.close() }
                runCatching { held2.close() }
            }

            // Trigger concurrent auth lockout (429) across the 2 allowed concurrent connections
            val badAuth = Base64.getEncoder().encodeToString("celpoint:wrong-pass".toByteArray())
            val count429 = AtomicInteger(0)
            val count401 = AtomicInteger(0)
            val workerError = AtomicReference<Throwable?>(null)
            val startLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(2)

            repeat(2) { worker ->
                Thread {
                    try {
                        startLatch.await(3, TimeUnit.SECONDS)
                        var connected = false
                        var attempt = 0
                        while (!connected && attempt < 20) {
                            attempt++
                            Socket("127.0.0.1", port).use { s ->
                                s.soTimeout = 3_000
                                val out = s.getOutputStream()
                                val input = s.getInputStream()
                                for (seq in 1..4) {
                                    out.write(
                                        ("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: ${worker * 10 + seq}\r\n" +
                                            "Authorization: Basic $badAuth\r\n\r\n").toByteArray()
                                    )
                                    out.flush()
                                    val first = readHeadersFrom(input).firstOrNull().orEmpty()
                                    if (first.isEmpty()) break
                                    connected = true
                                    if (first.contains("429 Too Many Requests")) {
                                        count429.incrementAndGet()
                                        break
                                    } else if (first.contains("401 Unauthorized")) {
                                        count401.incrementAndGet()
                                    }
                                }
                            }
                            if (!connected) Thread.sleep(20L)
                        }
                    } catch (t: Throwable) {
                        workerError.compareAndSet(null, t)
                    } finally {
                        doneLatch.countDown()
                    }
                }.start()
            }
            startLatch.countDown()
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
            workerError.get()?.let { throw it }
            assertTrue("Expected at least 5 401 failures, got ${count401.get()}", count401.get() >= 5)

            Socket("127.0.0.1", port).use { checkSock ->
                checkSock.soTimeout = 3_000
                checkSock.getOutputStream().write(
                    ("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 99\r\n" +
                        "Authorization: Basic $badAuth\r\n\r\n").toByteArray()
                )
                checkSock.getOutputStream().flush()
                val status = readHeadersFrom(checkSock.getInputStream()).firstOrNull().orEmpty()
                assertTrue(
                    "Expected 429 Too Many Requests, got: $status (401=${count401.get()}, 429=${count429.get()})",
                    status.contains("429 Too Many Requests")
                )
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun onAccessUnitSetsRtpMarkerOnlyOnLastVclNal() {
        val server = createConfiguredServer()
        try {
            val port = server.boundPort()
            val auth = Base64.getEncoder().encodeToString("celpoint:rtsp-secret-123".toByteArray())
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()

                out.write(
                    ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n" +
                        "Authorization: Basic $auth\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n\r\n").toByteArray()
                )
                out.flush()
                val sessionId = extractSessionId(readHeadersFrom(input))

                out.write(
                    ("PLAY rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 2\r\n" +
                        "Session: $sessionId\r\nAuthorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersFrom(input).first().contains("200 OK"))

                val aud = byteArrayOf(0x09, 0xF0.toByte())
                val filler = byteArrayOf(0x0C, 0xFF.toByte())
                val sei = byteArrayOf(0x06, 0x05, 0x01)
                val idr1 = ByteArray(40) { 0x11 }.apply { this[0] = 0x65 }
                val idr2 = ByteArray(40) { 0x22 }.apply { this[0] = 0x65 }
                // AUD (9) e Filler (12) devem ser descartados; M=1 exclusivamente no último VCL (IDR2)
                server.onAccessUnit(listOf(aud, sei, idr1, idr2, filler), ptsUs = 500_000L)

                // Ordem esperada: SPS (M=0), PPS (M=0), SEI (M=0), IDR1 (M=0), IDR2 (M=1)
                val packets = (0 until 5).map { readRtpFrame(input).second }
                val markers = packets.map { (it[1].toInt() and 0x80) != 0 }
                val nalTypes = packets.map { it[12].toInt() and 0x1F }
                val timestamps = packets.map {
                    ((it[4].toInt() and 0xFF) shl 24) or
                        ((it[5].toInt() and 0xFF) shl 16) or
                        ((it[6].toInt() and 0xFF) shl 8) or
                        (it[7].toInt() and 0xFF)
                }
                val seqs = packets.map { ((it[2].toInt() and 0xFF) shl 8) or (it[3].toInt() and 0xFF) }
                assertEquals(listOf(false, false, false, false, true), markers)
                assertEquals(listOf(7, 8, 6, 5, 5), nalTypes)
                assertEquals(listOf(45_000, 45_000, 45_000, 45_000, 45_000), timestamps)
                assertEquals(listOf(0, 1, 2, 3, 4), seqs)

                // AU composta apenas por não-VCL ([SEI, AUD]) deve ser ignorada
                server.onAccessUnit(listOf(sei, aud), ptsUs = 550_000L)

                // P-frame multi-slice com último VCL fragmentado em FU-A
                val p1 = ByteArray(20) { 0x33 }.apply { this[0] = 0x41 }
                val p2Big = ByteArray(2_000) { 0x44 }.apply { this[0] = 0x41 }
                server.onAccessUnit(listOf(p1, p2Big), ptsUs = 600_000L)
                val (_, pktP1) = readRtpFrame(input)
                val (_, pktFuStart) = readRtpFrame(input)
                val (_, pktFuEnd) = readRtpFrame(input)
                assertEquals(false, (pktP1[1].toInt() and 0x80) != 0)
                assertEquals(false, (pktFuStart[1].toInt() and 0x80) != 0)
                assertEquals(true, (pktFuEnd[1].toInt() and 0x80) != 0)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun disconnectAllClientsEvictsAuthenticatedPreSetupSockets() {
        val server = createConfiguredServer()
        try {
            val port = server.boundPort()
            val auth = Base64.getEncoder().encodeToString("celpoint:rtsp-secret-123".toByteArray())
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 3_000
                sock.getOutputStream().write(
                    ("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n" +
                        "Authorization: Basic $auth\r\n\r\n").toByteArray()
                )
                sock.getOutputStream().flush()
                val headers = readHeadersFrom(sock.getInputStream())
                assertTrue(headers.first().contains("200 OK"))
                val sdpLen = headers.first { it.startsWith("Content-Length:", true) }
                    .substringAfter(':').trim().toInt()
                readExactBytes(sock.getInputStream(), sdpLen)

                server.disconnectAllClients()
                assertEquals(-1, sock.getInputStream().read())
            }
        } finally {
            server.stop()
        }
    }
}
