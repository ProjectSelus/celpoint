package com.celpoint.feature.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Base64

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

    @Test
    fun enforcesAuthStreamsFuAHandlesBinaryRtcpAndReconnects() {
        val server = RtspTcpServer(
            port = 0,
            username = "celpoint",
            passwordProvider = { "rtsp-secret-123" }
        )
        server.setParameterSets(
            byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F),
            byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        )
        server.start()
        try {
            val port = server.boundPort()
            val auth = Base64.getEncoder().encodeToString("celpoint:rtsp-secret-123".toByteArray())

            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()

                fun readHeadersAscii(): List<String> {
                    val lines = mutableListOf<String>()
                    while (true) {
                        val sb = StringBuilder()
                        while (true) {
                            val b = input.read()
                            if (b == -1 || b == '\n'.code) break
                            if (b != '\r'.code) sb.append(b.toChar())
                        }
                        val line = sb.toString()
                        if (line.isEmpty()) break
                        lines += line
                    }
                    return lines
                }

                // DESCRIBE sem auth -> 401
                out.write("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                out.flush()
                assertTrue(readHeadersAscii().first().contains("401 Unauthorized"))

                // DESCRIBE autenticado -> 200 + SDP
                out.write(
                    ("DESCRIBE rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 2\r\n" +
                        "Authorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                val descHeaders = readHeadersAscii()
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
                assertTrue(readHeadersAscii().first().contains("461 Unsupported Transport"))

                // SETUP TCP interleaved=2-3 -> 200
                out.write(
                    ("SETUP rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 4\r\n" +
                        "Authorization: Basic $auth\r\nTransport: RTP/AVP/TCP;unicast;interleaved=2-3\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersAscii().first().contains("200 OK"))

                // PLAY -> 200
                out.write(
                    ("PLAY rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 5\r\n" +
                        "Authorization: Basic $auth\r\n\r\n").toByteArray()
                )
                out.flush()
                assertTrue(readHeadersAscii().first().contains("200 OK"))
                assertTrue(server.streaming)

                // Cliente envia pacote binario RTCP interleaved ($) durante PLAY -> servidor nao corrompe parser
                out.write(byteArrayOf('$'.code.toByte(), 3, 0, 4, 0x01, 0x02, 0x03, 0x04))
                out.flush()

                // Envia IDR grande (3000 bytes) -> deve emitir SPS, PPS e fragmentos FU-A no canal 2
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
                assertEquals(28, pktFrag1[12].toInt() and 0x1F) // FU-A indicator
                assertTrue((pktFrag1[13].toInt() and 0x80) != 0) // S bit
                assertTrue((pktFrag3[13].toInt() and 0x40) != 0) // E bit

                // Comando GET_PARAMETER continua respondendo 200 OK apos RTCP binario
                out.write("GET_PARAMETER rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: 6\r\nAuthorization: Basic $auth\r\n\r\n".toByteArray())
                out.flush()
                assertTrue(readHeadersAscii().first().contains("200 OK"))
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
}
