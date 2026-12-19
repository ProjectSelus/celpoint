package com.celpoint.feature.camera

import com.celpoint.core.common.model.AlertChannelConfig
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference

class AlertDispatcherTest {
    @Test
    fun dispatchesTelegramNtfySmtpAndEnforcesCooldownExceptTamper() = runTest {
        var now = 10_000L
        val httpCalls = mutableListOf<String>()
        val smtpSubjects = mutableListOf<String>()

        val fakeHttp = object : AlertDispatcher.AlertHttpTransport {
            override fun postForm(url: String, fields: Map<String, String>): AlertDispatcher.HttpReply {
                httpCalls += "FORM:$url"
                return AlertDispatcher.HttpReply(200, "ok")
            }

            override fun postMultipartPhoto(
                url: String,
                fields: Map<String, String>,
                fileField: String,
                filename: String,
                jpegBytes: ByteArray
            ): AlertDispatcher.HttpReply {
                httpCalls += "PHOTO:$url"
                return AlertDispatcher.HttpReply(200, "ok")
            }

            override fun sendRaw(
                method: String,
                url: String,
                headers: Map<String, String>,
                body: ByteArray
            ): AlertDispatcher.HttpReply {
                httpCalls += "$method:$url:${headers["Title"]}"
                return AlertDispatcher.HttpReply(200, "ok")
            }
        }

        val fakeSmtp = object : AlertDispatcher.SmtpTransport {
            override fun sendEmail(
                config: AlertChannelConfig,
                subject: String,
                bodyText: String,
                jpegAttachment: ByteArray?
            ) {
                smtpSubjects += subject
            }
        }

        val dispatcher = AlertDispatcher(fakeHttp, fakeSmtp) { now }
        val cfg = AlertChannelConfig(
            telegramEnabled = true,
            telegramBotToken = "123456:ABCdefGHIjklMNOpqrsTUVwxyz01",
            telegramChatId = "987654321",
            ntfyEnabled = true,
            ntfyServerUrl = "https://ntfy.sh",
            ntfyTopic = "celpoint-casa-test",
            smtpEnabled = true,
            smtpHost = "smtp.example.com",
            smtpPort = 587,
            smtpUser = "bot@example.com",
            smtpPassword = "secret",
            smtpTo = "dono@example.com"
        )

        val first = dispatcher.dispatchEventAlert(
            config = cfg,
            cooldownSec = 60,
            eventType = "PERSON",
            title = "Pessoa detectada",
            message = "Sala",
            snapshotJpeg = byteArrayOf(1, 2, 3)
        )
        assertTrue(first.ok)
        assertEquals(2, httpCalls.size)
        assertEquals(1, smtpSubjects.size)

        // Dentro do cooldown -> suprimido
        now += 15_000L
        val suppressed = dispatcher.dispatchEventAlert(
            config = cfg,
            cooldownSec = 60,
            eventType = "PERSON",
            title = "Pessoa detectada",
            message = "Sala",
            snapshotJpeg = byteArrayOf(1, 2, 3)
        )
        assertEquals("ignorado_cooldown", suppressed.channelResults["cooldown"])
        assertEquals(2, httpCalls.size)

        // TAMPER ignora cooldown
        val tamper = dispatcher.dispatchEventAlert(
            config = cfg,
            cooldownSec = 60,
            eventType = "TAMPER",
            title = "Violacao fisica",
            message = "Celular movido",
            snapshotJpeg = null
        )
        assertTrue(tamper.ok)
        assertEquals(4, httpCalls.size)

        // URL insegura (file://, 127.0.0.1 loopback e bearer em HTTP hostname) falha validação
        val badUrlCfg = cfg.copy(telegramEnabled = false, smtpEnabled = false, ntfyServerUrl = "file:///etc/passwd")
        assertFalse(dispatcher.sendTest(badUrlCfg, "ntfy").ok)
        val loopbackCfg = cfg.copy(telegramEnabled = false, smtpEnabled = false, ntfyServerUrl = "http://127.0.0.1:8080")
        assertFalse(dispatcher.sendTest(loopbackCfg, "ntfy").ok)
        assertThrows(IllegalArgumentException::class.java) {
            AlertDispatcher.validateHttpUrl("http://ntfy.example.com", hasBearerToken = true)
        }
        assertEquals(
            "http://192.168.1.10:8080",
            AlertDispatcher.validateHttpUrl("http://192.168.1.10:8080", hasBearerToken = true)
        )

        // RFC 2047 chunking <= 75 chars e dot-stuffing SMTP sem duplicar ponto
        val longTitle = "Alerta Celpoint: Movimento em Árvore Única com Acentuação Muito Longa Para RFC2047"
        val encoded = AlertDispatcher.encodeRfc2047(longTitle)
        assertTrue(encoded.split(' ').all { it.length <= 75 })

        val stuffed = AlertDispatcher.normalizeAndDotStuffSmtp("linha1\r\n.ponto\n..dois")
        assertEquals("linha1\r\n..ponto\r\n...dois", stuffed)

        // Quoted-printable > 75 chars com soft-wrap antes de '.' + dot-stuffing
        val qpWrap = AlertDispatcher.normalizeAndDotStuffSmtp(
            AlertDispatcher.encodeQuotedPrintable("a".repeat(75) + ".fim")
        )
        val qpLines = qpWrap.split("\r\n")
        assertEquals(2, qpLines.size)
        assertEquals(76, qpLines[0].length)
        assertTrue(qpLines[0].endsWith("="))
        assertEquals("..fim", qpLines[1])

        // Real DefaultSmtpTransport sobre loopback controlado (captura erros da srvThread + join antes de asserts)
        val capturedLines = mutableListOf<String>()
        val srvError = AtomicReference<Throwable?>(null)
        val server = java.net.ServerSocket(0)
        val srvThread = Thread {
            try {
                server.accept().use { client ->
                    val r = java.io.BufferedReader(java.io.InputStreamReader(client.getInputStream()))
                    val w = client.getOutputStream()
                    fun reply(s: String) { w.write("$s\r\n".toByteArray()); w.flush() }
                    reply("220 fake.smtp ESMTP")
                    assertTrue(r.readLine().startsWith("EHLO"))
                    reply("250 OK")
                    assertTrue(r.readLine().startsWith("MAIL FROM:"))
                    reply("250 OK")
                    assertTrue(r.readLine().startsWith("RCPT TO:"))
                    reply("250 OK")
                    assertEquals("DATA", r.readLine())
                    reply("354 End data with <CR><LF>.<CR><LF>")
                    while (true) {
                        val l = r.readLine() ?: break
                        if (l == ".") break
                        capturedLines += l
                    }
                    reply("250 Queued")
                    assertEquals("QUIT", r.readLine())
                    reply("221 Bye")
                }
            } catch (t: Throwable) {
                srvError.set(t)
            }
        }
        srvThread.start()
        try {
            val smtpTransport = AlertDispatcher.DefaultSmtpTransport(enforcePublicIpCheck = false)
            smtpTransport.sendEmail(
                config = AlertChannelConfig(
                    smtpEnabled = true,
                    smtpHost = "127.0.0.1",
                    smtpPort = server.localPort,
                    smtpTo = "dono@example.com",
                    smtpStartTls = false
                ),
                subject = "Teste SMTP",
                bodyText = "Primeira linha\n.comecaComPonto",
                jpegAttachment = null
            )
            srvThread.join(3000)
            srvError.get()?.let { throw it }
            assertTrue("..comecaComPonto" in capturedLines)
            assertFalse("...comecaComPonto" in capturedLines)
            assertTrue(capturedLines.any { it.startsWith("Date: ") })
            assertTrue(capturedLines.any { it.startsWith("Message-ID: ") })
        } finally {
            server.close()
            srvThread.join(3000)
        }
    }

    @Test
    fun sanitizesTelegramNtfySmtpSecretsAndEncodedVariants() = runTest {
        val secretToken = "123456:ABCdefGHIjklMNOpqrsTUVwxyz01"
        val failingHttp = object : AlertDispatcher.AlertHttpTransport {
            override fun postForm(url: String, fields: Map<String, String>) =
                throw IOException("Failed POST https://api.telegram.org/BOT123456%3AABCdefGHIjklMNOpqrsTUVwxyz01/sendMessage")
            override fun postMultipartPhoto(
                url: String,
                fields: Map<String, String>,
                fileField: String,
                filename: String,
                jpegBytes: ByteArray
            ) = throw IOException("Failed POST https://api.telegram.org/bot$secretToken/sendPhoto")
            override fun sendRaw(method: String, url: String, headers: Map<String, String>, body: ByteArray) =
                throw IOException("Header leak tk_secret_ntfy")
        }
        val failingSmtp = object : AlertDispatcher.SmtpTransport {
            override fun sendEmail(config: AlertChannelConfig, subject: String, bodyText: String, jpegAttachment: ByteArray?) {
                throw IOException() // message == null -> fallback to class simpleName
            }
        }

        val dispatcher = AlertDispatcher(failingHttp, failingSmtp)
        val tgRes = dispatcher.sendTest(
            AlertChannelConfig(telegramEnabled = true, telegramBotToken = secretToken, telegramChatId = "987654321"),
            "telegram",
            byteArrayOf(1, 2, 3)
        )
        assertFalse(tgRes.ok)
        assertFalse(tgRes.channelResults["telegram"].orEmpty().contains(secretToken))
        assertTrue(tgRes.channelResults["telegram"].orEmpty().contains("***"))

        val sanitizedEncoded = AlertDispatcher.sanitizeErrorMessage(
            "POST https://api.telegram.org/BOT123456%3AABCdefGHIjklMNOpqrsTUVwxyz01/sendMessage",
            secretToken
        )
        assertFalse(sanitizedEncoded.contains("ABCdef"))
        assertTrue(sanitizedEncoded.contains("***"))

        val ntfyRes = dispatcher.sendTest(
            AlertChannelConfig(ntfyEnabled = true, ntfyServerUrl = "https://ntfy.sh", ntfyTopic = "celpoint-test", ntfyToken = "tk_secret_ntfy"),
            "ntfy"
        )
        assertFalse(ntfyRes.channelResults["ntfy"].orEmpty().contains("tk_secret_ntfy"))

        val smtpRes = dispatcher.sendTest(
            AlertChannelConfig(smtpEnabled = true, smtpHost = "smtp.example.com", smtpPort = 587, smtpTo = "dono@example.com"),
            "smtp"
        )
        assertTrue(smtpRes.channelResults["smtp"].orEmpty().contains("IOException"))
    }

    @Test
    fun noChannelsIsSilentAndPartialFailureStillEngagesCooldown() = runTest {
        var now = 1_000L
        var tgCalls = 0
        var smtpCalls = 0
        val http = object : AlertDispatcher.AlertHttpTransport {
            override fun postForm(url: String, fields: Map<String, String>): AlertDispatcher.HttpReply {
                tgCalls++
                return AlertDispatcher.HttpReply(200, "ok")
            }
            override fun postMultipartPhoto(url: String, fields: Map<String, String>, fileField: String, filename: String, jpegBytes: ByteArray): AlertDispatcher.HttpReply {
                tgCalls++
                return AlertDispatcher.HttpReply(200, "ok")
            }
            override fun sendRaw(method: String, url: String, headers: Map<String, String>, body: ByteArray) = AlertDispatcher.HttpReply(200, "ok")
        }
        val failingSmtp = object : AlertDispatcher.SmtpTransport {
            override fun sendEmail(config: AlertChannelConfig, subject: String, bodyText: String, jpegAttachment: ByteArray?) {
                smtpCalls++
                throw IOException("SMTP down")
            }
        }
        val dispatcher = AlertDispatcher(http, failingSmtp) { now }

        // All channels disabled -> silent ok = true
        val disabledRes = dispatcher.dispatchEventAlert(AlertChannelConfig(), 60, "MOTION", "t", "m", null)
        assertTrue(disabledRes.ok)
        assertEquals(0, tgCalls)

        // Unknown channel rejected in sendTest
        assertFalse(dispatcher.sendTest(AlertChannelConfig(), "pigeon").ok)

        // Telegram OK + SMTP FAIL -> cooldown MUST engage to avoid spamming Telegram
        val partialCfg = AlertChannelConfig(
            telegramEnabled = true,
            telegramBotToken = "123456:ABCdefGHIjklMNOpqrsTUVwxyz01",
            telegramChatId = "987654321",
            smtpEnabled = true,
            smtpHost = "smtp.example.com",
            smtpPort = 587,
            smtpTo = "dono@example.com"
        )
        val first = dispatcher.dispatchEventAlert(partialCfg, 60, "PERSON", "t", "m", null)
        assertFalse(first.ok)
        assertEquals(1, tgCalls)
        assertEquals(1, smtpCalls)

        now += 10_000L
        val second = dispatcher.dispatchEventAlert(partialCfg, 60, "PERSON", "t", "m", null)
        assertEquals("ignorado_cooldown", second.channelResults["cooldown"])
        assertEquals(1, tgCalls)
        assertEquals(1, smtpCalls)
    }

    @Test
    fun smtpEncodesUtf8WithQuotedPrintableAcceptsNonEmailUserAndRejectsInvalidEmails() = runTest {
        assertFalse(AlertDispatcher.isValidEmailAddress(".user@example.com"))
        assertFalse(AlertDispatcher.isValidEmailAddress("a..b@example.com"))
        assertFalse(AlertDispatcher.isValidEmailAddress("user@-example.com"))
        assertFalse(AlertDispatcher.isValidEmailAddress("evil>@example.com"))
        assertFalse(AlertDispatcher.isValidEmailAddress("<a@b.com>"))
        assertTrue(AlertDispatcher.isValidEmailAddress("dono+casa@example.com"))

        var mailFromLine = ""
        val capturedLines = mutableListOf<String>()
        val srvError = AtomicReference<Throwable?>(null)
        val server = java.net.ServerSocket(0)
        val srvThread = Thread {
            try {
                server.accept().use { client ->
                    val r = java.io.BufferedReader(java.io.InputStreamReader(client.getInputStream()))
                    val w = client.getOutputStream()
                    fun reply(s: String) { w.write("$s\r\n".toByteArray()); w.flush() }
                    reply("220 fake.smtp ESMTP")
                    assertTrue(r.readLine().startsWith("EHLO"))
                    reply("250 OK")
                    val maybeAuth = r.readLine()
                    if (maybeAuth == "AUTH LOGIN") {
                        reply("334 VXNlcm5hbWU6")
                        assertEquals(java.util.Base64.getEncoder().encodeToString("apikey".toByteArray()), r.readLine())
                        reply("334 UGFzc3dvcmQ6")
                        assertEquals(java.util.Base64.getEncoder().encodeToString("pw".toByteArray()), r.readLine())
                        reply("235 OK")
                        mailFromLine = r.readLine()
                    } else {
                        mailFromLine = maybeAuth
                    }
                    reply("250 OK")
                    assertTrue(r.readLine().startsWith("RCPT TO:"))
                    reply("250 OK")
                    assertEquals("DATA", r.readLine())
                    reply("354 End data")
                    while (true) {
                        val l = r.readLine() ?: break
                        if (l == ".") break
                        capturedLines += l
                    }
                    reply("250 Queued")
                    assertEquals("QUIT", r.readLine())
                    reply("221 Bye")
                }
            } catch (t: Throwable) {
                srvError.set(t)
            }
        }
        srvThread.start()
        try {
            val smtpTransport = AlertDispatcher.DefaultSmtpTransport(enforcePublicIpCheck = false)
            smtpTransport.sendEmail(
                config = AlertChannelConfig(
                    smtpEnabled = true,
                    smtpHost = "127.0.0.1",
                    smtpPort = server.localPort,
                    smtpUser = "apikey",
                    smtpPassword = "pw",
                    smtpTo = "dono@example.com",
                    smtpStartTls = false
                ),
                subject = "Teste QP",
                bodyText = "Atenção: câmera violada = 100%",
                jpegAttachment = null
            )
            srvThread.join(3000)
            srvError.get()?.let { throw it }
            assertEquals("MAIL FROM:<dono@example.com>", mailFromLine)
            assertTrue("Content-Transfer-Encoding: quoted-printable" in capturedLines)
            val fullBody = capturedLines.joinToString("\n")
            assertTrue("Expected =C3=A7 in body: $fullBody", fullBody.contains("=C3=A7"))
            assertTrue("Expected =C3=A3 in body: $fullBody", fullBody.contains("=C3=A3"))
            assertTrue("Expected =3D in body: $fullBody", fullBody.contains("=3D"))
            assertTrue("Body must be strictly 7-bit ASCII", capturedLines.all { line -> line.all { it.code in 0..127 } })
        } finally {
            server.close()
            srvThread.join(3000)
        }
    }

    @Test
    fun validateAndResolveTargetHostUsesInjectedResolverOnlyAndBlocksSpecialRanges() {
        val blockedIps = listOf(
            "127.0.0.1",
            "169.254.169.254",
            "0.1.2.3",
            "fd00:ec2::254",
            "64:ff9b::127.0.0.1"
        )
        for (ip in blockedIps) {
            val ex = assertThrows(IllegalArgumentException::class.java) {
                AlertDispatcher.validateAndResolveTargetHost(
                    host = "rebind.invalid",
                    failClosedOnDnsError = true,
                    dnsResolver = { arrayOf(InetAddress.getByName(ip)) }
                )
            }
            assertTrue("Unexpected error for $ip: ${ex.message}", ex.message.orEmpty().contains("proibido"))
        }

        val dnsEx = assertThrows(IllegalArgumentException::class.java) {
            AlertDispatcher.validateAndResolveTargetHost(
                host = "nxdomain.invalid",
                failClosedOnDnsError = true,
                dnsResolver = { throw UnknownHostException("NXDOMAIN") }
            )
        }
        assertTrue(dnsEx.message.orEmpty().contains("Falha ao resolver DNS"))

        val publicAddr = InetAddress.getByName("93.184.216.34")
        val resolved = AlertDispatcher.validateAndResolveTargetHost(
            host = "smtp.invalid",
            failClosedOnDnsError = true,
            dnsResolver = { arrayOf(publicAddr) }
        )
        assertEquals(publicAddr, resolved)
    }
}
