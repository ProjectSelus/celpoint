package com.celpoint.feature.camera

import com.celpoint.core.common.model.AlertChannelConfig
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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

        // URL insegura (file:// e 127.0.0.1 loopback) falha validação
        val badUrlCfg = cfg.copy(telegramEnabled = false, smtpEnabled = false, ntfyServerUrl = "file:///etc/passwd")
        assertFalse(dispatcher.sendTest(badUrlCfg, "ntfy").ok)
        val loopbackCfg = cfg.copy(telegramEnabled = false, smtpEnabled = false, ntfyServerUrl = "http://127.0.0.1:8080")
        assertFalse(dispatcher.sendTest(loopbackCfg, "ntfy").ok)

        // RFC 2047 chunking <= 75 chars e dot-stuffing SMTP sem duplicar ponto
        val longTitle = "Alerta Celpoint: Movimento em Árvore Única com Acentuação Muito Longa Para RFC2047"
        val encoded = AlertDispatcher.encodeRfc2047(longTitle)
        assertTrue(encoded.split(' ').all { it.length <= 75 })

        val stuffed = AlertDispatcher.normalizeAndDotStuffSmtp("linha1\r\n.ponto\n..dois")
        assertEquals("linha1\r\n..ponto\r\n...dois", stuffed)

        // Real DefaultSmtpTransport sobre loopback controlado (verifica dot-stuffing + MIME)
        val capturedLines = mutableListOf<String>()
        val server = java.net.ServerSocket(0)
        val srvThread = Thread {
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
            assertTrue("..comecaComPonto" in capturedLines)
            assertFalse("...comecaComPonto" in capturedLines)
        } finally {
            server.close()
            srvThread.join(3000)
        }
    }
}
