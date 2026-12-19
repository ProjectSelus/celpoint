package com.celpoint.feature.camera

import com.celpoint.core.common.model.AlertChannelConfig
import com.celpoint.core.common.model.AlertTestResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Despachante de alertas multi-canal (Telegram Bot API, ntfy e SMTP Email) em Kotlin/JVM puro.
 * Endurecido na auditoria Goldfish:
 * - Verificação obrigatória de hostname TLS (`endpointIdentificationAlgorithm = "HTTPS"`) no SMTP
 * - Proteção anti-SSRF (bloqueia loopback, any-local, link-local, multicast e tokens em HTTP claro)
 * - Dot-stuffing RFC 5321 linha-a-linha + fragmentação RFC 2047 <= 75 caracteres + teto anti-OOM
 */
class AlertDispatcher(
    private val httpClient: AlertHttpTransport = DefaultAlertHttpTransport(),
    private val smtpClient: SmtpTransport = DefaultSmtpTransport(),
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    interface AlertHttpTransport {
        fun postForm(url: String, fields: Map<String, String>): HttpReply
        fun postMultipartPhoto(
            url: String,
            fields: Map<String, String>,
            fileField: String,
            filename: String,
            jpegBytes: ByteArray
        ): HttpReply

        fun sendRaw(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: ByteArray
        ): HttpReply
    }

    interface SmtpTransport {
        fun sendEmail(
            config: AlertChannelConfig,
            subject: String,
            bodyText: String,
            jpegAttachment: ByteArray?
        )
    }

    data class HttpReply(val statusCode: Int, val body: String)

    private val lastSentByType = ConcurrentHashMap<String, Long>()
    private val cooldownLock = Any()

    suspend fun dispatchEventAlert(
        config: AlertChannelConfig,
        cooldownSec: Int,
        eventType: String,
        title: String,
        message: String,
        snapshotJpeg: ByteArray?
    ): AlertTestResult {
        val now = nowMs()
        if (eventType != "TAMPER" && cooldownSec > 0) {
            synchronized(cooldownLock) {
                val prev = lastSentByType[eventType]
                if (prev != null && (now - prev) < cooldownSec * 1000L) {
                    return AlertTestResult(
                        ok = true,
                        channelResults = mapOf("cooldown" to "ignorado_cooldown")
                    )
                }
            }
        }
        val res = sendAllEnabled(config, title, message, snapshotJpeg, targetChannel = "all")
        if (res.ok) {
            synchronized(cooldownLock) {
                lastSentByType[eventType] = nowMs()
            }
        }
        return res
    }

    suspend fun sendTest(
        config: AlertChannelConfig,
        channel: String,
        sampleJpeg: ByteArray? = null
    ): AlertTestResult = sendAllEnabled(
        config = config,
        title = "Celpoint: Alerta de Teste",
        message = "Teste de notificacao da Camera Sentinela Celpoint funcionando.",
        snapshotJpeg = sampleJpeg,
        targetChannel = channel.lowercase()
    )

    private suspend fun sendAllEnabled(
        config: AlertChannelConfig,
        title: String,
        message: String,
        snapshotJpeg: ByteArray?,
        targetChannel: String
    ): AlertTestResult = withContext(Dispatchers.IO) {
        val results = LinkedHashMap<String, String>()
        var anyAttempted = false
        var allOk = true

        val wantTelegram = (targetChannel == "all" || targetChannel == "telegram") && config.telegramEnabled
        val wantNtfy = (targetChannel == "all" || targetChannel == "ntfy") && config.ntfyEnabled
        val wantSmtp = (targetChannel == "all" || targetChannel == "smtp") && config.smtpEnabled

        if (wantTelegram) {
            anyAttempted = true
            val res = runCatching { sendTelegram(config, title, message, snapshotJpeg) }
            if (res.isSuccess) {
                results["telegram"] = "ok"
            } else {
                allOk = false
                results["telegram"] = "erro: ${res.exceptionOrNull()?.message}"
            }
        }

        if (wantNtfy) {
            anyAttempted = true
            val res = runCatching { sendNtfy(config, title, message, snapshotJpeg) }
            if (res.isSuccess) {
                results["ntfy"] = "ok"
            } else {
                allOk = false
                results["ntfy"] = "erro: ${res.exceptionOrNull()?.message}"
            }
        }

        if (wantSmtp) {
            anyAttempted = true
            val res = runCatching { sendSmtp(config, title, message, snapshotJpeg) }
            if (res.isSuccess) {
                results["smtp"] = "ok"
            } else {
                allOk = false
                results["smtp"] = "erro: ${res.exceptionOrNull()?.message}"
            }
        }

        if (!anyAttempted) {
            return@withContext AlertTestResult(
                ok = false,
                channelResults = mapOf("status" to "Nenhum canal selecionado esta habilitado.")
            )
        }
        AlertTestResult(ok = allOk, channelResults = results)
    }

    private fun sendTelegram(
        config: AlertChannelConfig,
        title: String,
        message: String,
        snapshotJpeg: ByteArray?
    ) {
        val token = config.telegramBotToken.trim()
        val chatId = config.telegramChatId.trim()
        require(token.matches(TELEGRAM_TOKEN_REGEX)) { "Bot Token do Telegram invalido." }
        require(chatId.matches(TELEGRAM_CHAT_ID_REGEX)) { "Chat ID do Telegram invalido." }

        val fullText = "${stripControl(title)}\n${message.trim()}"
        val reply = if (snapshotJpeg != null && snapshotJpeg.isNotEmpty()) {
            httpClient.postMultipartPhoto(
                url = "https://api.telegram.org/bot$token/sendPhoto",
                fields = mapOf("chat_id" to chatId, "caption" to fullText.take(1024)),
                fileField = "photo",
                filename = "snapshot.jpg",
                jpegBytes = snapshotJpeg
            )
        } else {
            httpClient.postForm(
                url = "https://api.telegram.org/bot$token/sendMessage",
                fields = mapOf("chat_id" to chatId, "text" to fullText.take(4096))
            )
        }
        if (reply.statusCode !in 200..299) {
            error("HTTP ${reply.statusCode}")
        }
    }

    private fun sendNtfy(
        config: AlertChannelConfig,
        title: String,
        message: String,
        snapshotJpeg: ByteArray?
    ) {
        val base = validateHttpUrl(config.ntfyServerUrl.trim().trimEnd('/'), hasBearerToken = config.ntfyToken.isNotBlank())
        val topic = config.ntfyTopic.trim()
        require(topic.matches(NTFY_TOPIC_REGEX)) { "Topico ntfy invalido." }

        val targetUrl = "$base/$topic"
        val headers = LinkedHashMap<String, String>()
        headers["Title"] = encodeRfc2047(stripControl(title))
        headers["Priority"] = "4"
        headers["Tags"] = "rotating_light,camera"
        if (config.ntfyToken.isNotBlank()) {
            headers["Authorization"] = "Bearer ${stripControl(config.ntfyToken.trim())}"
        }

        val reply = if (snapshotJpeg != null && snapshotJpeg.isNotEmpty()) {
            headers["Filename"] = "snapshot.jpg"
            headers["Message"] = encodeRfc2047(stripControl(message))
            httpClient.sendRaw("PUT", targetUrl, headers, snapshotJpeg)
        } else {
            httpClient.sendRaw("POST", targetUrl, headers, message.toByteArray(StandardCharsets.UTF_8))
        }
        if (reply.statusCode !in 200..299) {
            error("HTTP ${reply.statusCode}")
        }
    }

    private fun sendSmtp(
        config: AlertChannelConfig,
        title: String,
        message: String,
        snapshotJpeg: ByteArray?
    ) {
        val host = validateTargetHost(stripControl(config.smtpHost.trim()))
        val to = stripControl(config.smtpTo.trim())
        require(config.smtpPort in 1..65535) { "Porta SMTP invalida." }
        require(to.contains('@') && !to.contains(' ')) { "Destinatario de e-mail invalido." }
        if (config.smtpUser.isNotBlank()) {
            require(config.smtpPort == 465 || config.smtpStartTls) {
                "Autenticacao SMTP exige TLS (porta 465 ou STARTTLS)."
            }
        }
        smtpClient.sendEmail(
            config = config.copy(smtpHost = host, smtpTo = to),
            subject = stripControl(title),
            bodyText = message,
            jpegAttachment = snapshotJpeg
        )
    }

    companion object {
        private val TELEGRAM_TOKEN_REGEX = Regex("""^\d+:[A-Za-z0-9_-]{20,}$""")
        private val TELEGRAM_CHAT_ID_REGEX = Regex("""^-?\d+$|^@[A-Za-z0-9_]{4,}$""")
        private val NTFY_TOPIC_REGEX = Regex("""^[A-Za-z0-9_-]{3,64}$""")
        private const val MAX_HTTP_REPLY_BYTES = 16 * 1024
        private const val MAX_SMTP_LINES = 64
        private const val MAX_SMTP_LINE_LEN = 1024

        fun validateHttpUrl(raw: String, hasBearerToken: Boolean = false): String {
            val uri = URI(raw)
            val scheme = uri.scheme?.lowercase()
            require(scheme == "https" || scheme == "http") { "Esquema de URL nao permitido: $scheme" }
            val host = uri.host?.trim().orEmpty()
            require(host.isNotEmpty()) { "Host de URL ausente." }
            require(uri.userInfo == null) { "Credenciais na URL nao permitidas." }
            require(uri.rawQuery == null && uri.rawFragment == null) { "Query/fragment nao permitidos na URL base." }
            validateTargetHost(host)
            if (hasBearerToken && scheme == "http") {
                val parsed = runCatching { InetAddress.getByName(host) }.getOrNull()
                require(parsed?.isSiteLocalAddress == true) {
                    "Bearer token exige HTTPS (ou IP privado da LAN)."
                }
            }
            return raw
        }

        fun validateTargetHost(host: String): String {
            val clean = stripControl(host)
            require(clean.isNotEmpty() && !clean.contains(' ') && !clean.contains('/')) {
                "Host invalido."
            }
            val lower = clean.lowercase().trim('[', ']')
            require(
                lower != "localhost" &&
                    lower != "0.0.0.0" &&
                    lower != "::" &&
                    lower != "::1" &&
                    !lower.startsWith("127.") &&
                    !lower.startsWith("169.254.")
            ) {
                "Host local/loopback ou link-local nao permitido ($clean)."
            }
            // Se resolver em DNS localmente, rejeitar enderecos proibidos (sem falhar em testes offline)
            val resolved = runCatching { InetAddress.getAllByName(lower) }.getOrNull()
            if (resolved != null) {
                for (addr in resolved) {
                    require(
                        !addr.isLoopbackAddress &&
                            !addr.isAnyLocalAddress &&
                            !addr.isLinkLocalAddress &&
                            !addr.isMulticastAddress
                    ) {
                        "Endereco IP destino proibido para alertas."
                    }
                }
            }
            return clean
        }

        fun stripControl(text: String): String =
            text.replace('\r', ' ').replace('\n', ' ').replace('\u0000', ' ').trim()

        /**
         * Codifica em RFC 2047 mantendo cada encoded-word <= 75 caracteres (máx. 45 bytes UTF-8 por bloco).
         */
        fun encodeRfc2047(text: String): String {
            val clean = stripControl(text)
            if (clean.all { it.code in 0x20..0x7E }) return clean
            val bytes = clean.toByteArray(StandardCharsets.UTF_8)
            val words = ArrayList<String>()
            var offset = 0
            while (offset < bytes.size) {
                var end = minOf(offset + 45, bytes.size)
                // Nunca partir sequência multi-byte UTF-8 no meio
                while (end < bytes.size && end > offset && (bytes[end].toInt() and 0xC0) == 0x80) {
                    end--
                }
                if (end == offset) end = minOf(offset + 45, bytes.size)
                val b64 = Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end))
                words += "=?UTF-8?B?$b64?="
                offset = end
            }
            return words.joinToString(" ")
        }

        fun normalizeAndDotStuffSmtp(bodyText: String): String {
            val normalized = bodyText
                .replace("\r\n", "\n")
                .replace('\r', '\n')
            val lines = normalized.split('\n')
            return lines.joinToString("\r\n") { line ->
                if (line.startsWith(".")) ".$line" else line
            }
        }
    }

    class DefaultAlertHttpTransport : AlertHttpTransport {
        override fun postForm(url: String, fields: Map<String, String>): HttpReply {
            val encoded = fields.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }.toByteArray(StandardCharsets.UTF_8)
            return sendRaw(
                method = "POST",
                url = url,
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                body = encoded
            )
        }

        override fun postMultipartPhoto(
            url: String,
            fields: Map<String, String>,
            fileField: String,
            filename: String,
            jpegBytes: ByteArray
        ): HttpReply {
            val boundary = "----CelpointBoundary${UUID.randomUUID().toString().replace("-", "")}"
            val out = ByteArrayOutputStream()
            for ((k, v) in fields) {
                out.write("--$boundary\r\n".toByteArray(StandardCharsets.UTF_8))
                out.write("Content-Disposition: form-data; name=\"${stripControl(k)}\"\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                out.write(v.toByteArray(StandardCharsets.UTF_8))
                out.write("\r\n".toByteArray(StandardCharsets.UTF_8))
            }
            out.write("--$boundary\r\n".toByteArray(StandardCharsets.UTF_8))
            out.write(
                "Content-Disposition: form-data; name=\"${stripControl(fileField)}\"; filename=\"${stripControl(filename)}\"\r\nContent-Type: image/jpeg\r\n\r\n"
                    .toByteArray(StandardCharsets.UTF_8)
            )
            out.write(jpegBytes)
            out.write("\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
            return sendRaw(
                method = "POST",
                url = url,
                headers = mapOf("Content-Type" to "multipart/form-data; boundary=$boundary"),
                body = out.toByteArray()
            )
        }

        override fun sendRaw(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: ByteArray
        ): HttpReply {
            val uri = URI(url)
            uri.host?.let { validateTargetHost(it) }
            val conn = (uri.toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = method
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 15_000
                doOutput = true
                for ((k, v) in headers) {
                    setRequestProperty(stripControl(k), stripControl(v))
                }
            }
            return try {
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val respBody = stream?.let { readBoundedUtf8(it, MAX_HTTP_REPLY_BYTES) }.orEmpty()
                HttpReply(code, respBody)
            } finally {
                conn.disconnect()
            }
        }

        private fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
            val buf = ByteArray(4096)
            val baos = ByteArrayOutputStream()
            input.use { stream ->
                while (baos.size() < maxBytes) {
                    val toRead = minOf(buf.size, maxBytes - baos.size())
                    val n = stream.read(buf, 0, toRead)
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                }
            }
            return String(baos.toByteArray(), StandardCharsets.UTF_8)
        }
    }

    class DefaultSmtpTransport(
        private val enforcePublicIpCheck: Boolean = true,
        private val customSslFactory: SSLSocketFactory? = null
    ) : SmtpTransport {
        override fun sendEmail(
            config: AlertChannelConfig,
            subject: String,
            bodyText: String,
            jpegAttachment: ByteArray?
        ) {
            val host = if (enforcePublicIpCheck) {
                validateTargetHost(config.smtpHost)
            } else {
                stripControl(config.smtpHost)
            }
            val port = config.smtpPort
            val useImplicitTls = port == 465

            val rawSocket = Socket()
            var activeSocket: Socket = rawSocket
            try {
                rawSocket.connect(InetSocketAddress(host, port), 10_000)
                rawSocket.soTimeout = 15_000

                if (useImplicitTls) {
                    activeSocket = wrapTlsWithHostnameVerification(rawSocket, host, port)
                }

                var reader = BufferedReader(InputStreamReader(activeSocket.getInputStream(), StandardCharsets.US_ASCII))
                var out = activeSocket.getOutputStream()

                expectCode(reader, 220)
                sendCmd(out, "EHLO celpoint.local")
                expectCode(reader, 250)

                if (!useImplicitTls && config.smtpStartTls) {
                    sendCmd(out, "STARTTLS")
                    expectCode(reader, 220)
                    val tlsSocket = wrapTlsWithHostnameVerification(activeSocket, host, port)
                    activeSocket = tlsSocket
                    reader = BufferedReader(InputStreamReader(tlsSocket.getInputStream(), StandardCharsets.US_ASCII))
                    out = tlsSocket.getOutputStream()
                    sendCmd(out, "EHLO celpoint.local")
                    expectCode(reader, 250)
                }

                if (config.smtpUser.isNotBlank()) {
                    sendCmd(out, "AUTH LOGIN")
                    expectCode(reader, 334)
                    sendCmd(out, Base64.getEncoder().encodeToString(stripControl(config.smtpUser).toByteArray(StandardCharsets.UTF_8)))
                    expectCode(reader, 334)
                    sendCmd(out, Base64.getEncoder().encodeToString(config.smtpPassword.toByteArray(StandardCharsets.UTF_8)))
                    expectCode(reader, 235)
                }

                val recipient = stripControl(config.smtpTo)
                val sender = when {
                    config.smtpUser.contains('@') -> stripControl(config.smtpUser)
                    else -> recipient
                }
                sendCmd(out, "MAIL FROM:<$sender>")
                expectCode(reader, 250)
                sendCmd(out, "RCPT TO:<$recipient>")
                expectCode(reader, 250)
                sendCmd(out, "DATA")
                expectCode(reader, 354)

                val mimeMessage = buildMimeMessage(sender, recipient, subject, bodyText, jpegAttachment)
                out.write(mimeMessage.toByteArray(StandardCharsets.UTF_8))
                out.write("\r\n.\r\n".toByteArray(StandardCharsets.US_ASCII))
                out.flush()
                expectCode(reader, 250)

                sendCmd(out, "QUIT")
                runCatching { expectCode(reader, 221) }
            } finally {
                runCatching { activeSocket.close() }
                runCatching { rawSocket.close() }
            }
        }

        private fun wrapTlsWithHostnameVerification(underlying: Socket, host: String, port: Int): SSLSocket {
            val factory = customSslFactory ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
            val tlsSocket = factory.createSocket(underlying, host, port, true) as SSLSocket
            val params = tlsSocket.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            tlsSocket.sslParameters = params
            tlsSocket.startHandshake()
            return tlsSocket
        }

        private fun sendCmd(out: OutputStream, cmd: String) {
            out.write((cmd + "\r\n").toByteArray(StandardCharsets.UTF_8))
            out.flush()
        }

        private fun expectCode(reader: BufferedReader, expected: Int) {
            val prefix = expected.toString()
            var linesRead = 0
            while (linesRead < MAX_SMTP_LINES) {
                val line = reader.readLine() ?: error("Conexao SMTP encerrada inesperadamente.")
                linesRead++
                if (line.length > MAX_SMTP_LINE_LEN) error("Resposta SMTP excedeu limite de caracteres.")
                if (line.length < 3) continue
                val code = line.substring(0, 3)
                val cont = line.length >= 4 && line[3] == '-'
                if (!cont) {
                    if (code != prefix) {
                        error("Erro SMTP codigo $code, esperado $expected")
                    }
                    return
                }
            }
            error("Resposta SMTP excedeu $MAX_SMTP_LINES linhas.")
        }

        private fun buildMimeMessage(
            from: String,
            to: String,
            subject: String,
            bodyText: String,
            jpegAttachment: ByteArray?
        ): String {
            val boundary = "celpoint_${UUID.randomUUID().toString().replace("-", "")}"
            val safeBody = normalizeAndDotStuffSmtp(bodyText)
            return buildString {
                append("From: <$from>\r\n")
                append("To: <$to>\r\n")
                append("Subject: ${encodeRfc2047(subject)}\r\n")
                append("MIME-Version: 1.0\r\n")
                if (jpegAttachment != null && jpegAttachment.isNotEmpty()) {
                    append("Content-Type: multipart/mixed; boundary=\"$boundary\"\r\n\r\n")
                    append("--$boundary\r\n")
                    append("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
                    append("$safeBody\r\n\r\n")
                    append("--$boundary\r\n")
                    append("Content-Type: image/jpeg; name=\"snapshot.jpg\"\r\n")
                    append("Content-Transfer-Encoding: base64\r\n")
                    append("Content-Disposition: attachment; filename=\"snapshot.jpg\"\r\n\r\n")
                    append(Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(jpegAttachment))
                    append("\r\n--$boundary--\r\n")
                } else {
                    append("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
                    append("$safeBody\r\n")
                }
            }
        }
    }
}
