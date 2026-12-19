package com.celpoint.feature.camera

import com.celpoint.core.common.model.AlertChannelConfig
import com.celpoint.core.common.model.AlertTestResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Despachante de alertas multi-canal (Telegram Bot API, ntfy e SMTP Email) em Kotlin/JVM puro.
 * Endurecido na auditoria Goldfish:
 * - Verificação obrigatória de hostname TLS (`endpointIdentificationAlgorithm = "HTTPS"`) no HTTP/SMTP
 * - Proteção anti-SSRF/anti-DNS-rebinding com IP fixado na conexão real (HTTP e SMTP) e bloqueio de IPv6/IPv4 especiais
 * - Dot-stuffing RFC 5321 + `quoted-printable` RFC 2045 + leitura SMTP com teto rígido por byte (anti-OOM)
 * - Mascaramento de segredos em erros e cooldown atômico resistente a falha parcial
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
        if (!config.telegramEnabled && !config.ntfyEnabled && !config.smtpEnabled) {
            return AlertTestResult(
                ok = true,
                channelResults = mapOf("status" to "sem_canais_habilitados")
            )
        }

        val useCooldown = eventType != "TAMPER" && cooldownSec > 0
        var prevTimestamp: Long? = null
        if (useCooldown) {
            val now = nowMs()
            synchronized(cooldownLock) {
                val prev = lastSentByType[eventType]
                if (prev != null && (now - prev) < cooldownSec * 1000L) {
                    return AlertTestResult(
                        ok = true,
                        channelResults = mapOf("cooldown" to "ignorado_cooldown")
                    )
                }
                prevTimestamp = prev
                // Reserva o slot atomicamente antes do I/O para evitar disparos concorrentes duplicados
                lastSentByType[eventType] = now
            }
        }

        val res = sendAllEnabled(config, title, message, snapshotJpeg, targetChannel = "all")
        if (useCooldown) {
            val anySucceeded = res.channelResults.values.any { it == "ok" }
            synchronized(cooldownLock) {
                if (anySucceeded) {
                    lastSentByType[eventType] = nowMs()
                } else {
                    if (prevTimestamp != null) {
                        lastSentByType[eventType] = prevTimestamp!!
                    } else {
                        lastSentByType.remove(eventType)
                    }
                }
            }
        }
        return res
    }

    suspend fun sendTest(
        config: AlertChannelConfig,
        channel: String,
        sampleJpeg: ByteArray? = null
    ): AlertTestResult {
        val target = channel.trim().lowercase()
        if (target !in VALID_CHANNELS) {
            return AlertTestResult(
                ok = false,
                channelResults = mapOf("status" to "Canal de alerta invalido: $channel")
            )
        }
        return sendAllEnabled(
            config = config,
            title = "Celpoint: Alerta de Teste",
            message = "Teste de notificacao da Camera Sentinela Celpoint funcionando.",
            snapshotJpeg = sampleJpeg,
            targetChannel = target
        )
    }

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
                val err = res.exceptionOrNull()
                results["telegram"] = "erro: ${
                    sanitizeErrorMessage(
                        raw = err?.message,
                        secrets = arrayOf(config.telegramBotToken),
                        fallbackLabel = err?.let { it::class.simpleName } ?: "erro"
                    )
                }"
            }
        }

        if (wantNtfy) {
            anyAttempted = true
            val res = runCatching { sendNtfy(config, title, message, snapshotJpeg) }
            if (res.isSuccess) {
                results["ntfy"] = "ok"
            } else {
                allOk = false
                val err = res.exceptionOrNull()
                results["ntfy"] = "erro: ${
                    sanitizeErrorMessage(
                        raw = err?.message,
                        secrets = arrayOf(config.ntfyToken),
                        fallbackLabel = err?.let { it::class.simpleName } ?: "erro"
                    )
                }"
            }
        }

        if (wantSmtp) {
            anyAttempted = true
            val res = runCatching { sendSmtp(config, title, message, snapshotJpeg) }
            if (res.isSuccess) {
                results["smtp"] = "ok"
            } else {
                allOk = false
                val err = res.exceptionOrNull()
                results["smtp"] = "erro: ${
                    sanitizeErrorMessage(
                        raw = err?.message,
                        secrets = arrayOf(config.smtpPassword),
                        fallbackLabel = err?.let { it::class.simpleName } ?: "erro"
                    )
                }"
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
        require(isValidEmailAddress(to)) { "Destinatario de e-mail invalido." }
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
        private val VALID_CHANNELS = setOf("all", "telegram", "ntfy", "smtp")
        val TELEGRAM_TOKEN_REGEX = Regex("""^\d+:[A-Za-z0-9_-]{20,}$""")
        private val TELEGRAM_URL_TOKEN_REGEX = Regex("""(/?bot)\d+(?::|%3a)[A-Za-z0-9_-]+""", RegexOption.IGNORE_CASE)
        val TELEGRAM_CHAT_ID_REGEX = Regex("""^-?\d+$|^@[A-Za-z0-9_]{4,}$""")
        val NTFY_TOPIC_REGEX = Regex("""^[A-Za-z0-9_-]{3,64}$""")
        private val SMTP_EMAIL_REGEX = Regex(
            """^[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*@(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,63}$"""
        )
        private val IPV4_LITERAL_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
        private const val MAX_HTTP_REPLY_BYTES = 16 * 1024
        private const val MAX_SMTP_LINES = 64
        private const val MAX_SMTP_LINE_LEN = 1024

        fun isValidEmailAddress(email: String): Boolean {
            val clean = stripControl(email)
            return clean.length <= 254 &&
                clean.substringBefore('@').length <= 64 &&
                clean.matches(SMTP_EMAIL_REGEX)
        }

        fun sanitizeErrorMessage(
            raw: String?,
            vararg secrets: String,
            fallbackLabel: String = "erro"
        ): String {
            var cleaned = raw.orEmpty()
            for (secret in secrets) {
                val trimmed = secret.trim()
                if (trimmed.isEmpty()) continue
                cleaned = cleaned.replace(trimmed, "***")
                val stripped = stripControl(trimmed)
                if (stripped.isNotEmpty() && stripped != trimmed) {
                    cleaned = cleaned.replace(stripped, "***")
                }
                val encoded = runCatching { URLEncoder.encode(trimmed, "UTF-8") }.getOrNull()
                if (!encoded.isNullOrEmpty() && encoded != trimmed) {
                    cleaned = cleaned.replace(encoded, "***", ignoreCase = true)
                }
            }
            cleaned = TELEGRAM_URL_TOKEN_REGEX.replace(cleaned, "$1***")
            return cleaned.ifBlank { fallbackLabel }
        }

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
                require(isLiteralPrivateIpv4(host)) {
                    "Bearer token exige HTTPS (ou IP privado literal da LAN)."
                }
            }
            return raw
        }

        private fun isLiteralPrivateIpv4(host: String): Boolean {
            val match = IPV4_LITERAL_REGEX.matchEntire(host.trim()) ?: return false
            val a = match.groupValues[1].toIntOrNull() ?: return false
            val b = match.groupValues[2].toIntOrNull() ?: return false
            val c = match.groupValues[3].toIntOrNull() ?: return false
            val d = match.groupValues[4].toIntOrNull() ?: return false
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
            return a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168)
        }

        private fun isIpLiteral(host: String): Boolean {
            val lower = host.trim().trim('[', ']')
            return lower.contains(':') || IPV4_LITERAL_REGEX.matches(lower)
        }

        /**
         * Validação puramente sintática de host/IP literal, sem executar DNS bloqueante.
         */
        fun validateHostSyntax(host: String): String {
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
                    !lower.startsWith("0.") &&
                    !lower.startsWith("127.") &&
                    !lower.startsWith("169.254.")
            ) {
                "Host local/loopback ou link-local nao permitido ($clean)."
            }
            return clean
        }

        fun isForbiddenAddress(addr: InetAddress): Boolean {
            if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) {
                return true
            }
            val bytes = addr.address
            if (bytes.size == 4) {
                return isForbiddenIpv4Bytes(bytes[0], bytes[1], bytes[2], bytes[3])
            }
            if (bytes.size == 16) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val b2 = bytes[2].toInt() and 0xFF
                val b3 = bytes[3].toInt() and 0xFF
                val b10 = bytes[10].toInt() and 0xFF
                val b11 = bytes[11].toInt() and 0xFF

                // ::/128 or ::1/128
                val first15Zero = (0..14).all { bytes[it] == 0.toByte() }
                if (first15Zero && ((bytes[15].toInt() and 0xFF) <= 1)) return true
                // fe80::/10 link-local
                if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
                // ff00::/8 multicast
                if (b0 == 0xFF) return true
                // fc00::/7 Unique Local (includes AWS IMDSv2 fd00:ec2::254)
                if ((b0 and 0xFE) == 0xFC) return true
                // 2002::/16 6to4
                if (b0 == 0x20 && b1 == 0x02) return true
                // ::/96 deprecated IPv4-compatible
                val first12Zero = (0..11).all { bytes[it] == 0.toByte() }
                if (first12Zero) return true
                // ::ffff:0:0/96 IPv4-mapped IPv6
                val first10Zero = (0..9).all { bytes[it] == 0.toByte() }
                if (first10Zero && b10 == 0xFF && b11 == 0xFF) {
                    return isForbiddenIpv4Bytes(bytes[12], bytes[13], bytes[14], bytes[15])
                }
                // 64:ff9b::/96 NAT64
                val nat64MiddleZero = (4..11).all { bytes[it] == 0.toByte() }
                if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && nat64MiddleZero) {
                    return isForbiddenIpv4Bytes(bytes[12], bytes[13], bytes[14], bytes[15])
                }
            }
            return false
        }

        private fun isForbiddenIpv4Bytes(raw0: Byte, raw1: Byte, raw2: Byte, raw3: Byte): Boolean {
            val a = raw0.toInt() and 0xFF
            val b = raw1.toInt() and 0xFF
            // 0.0.0.0/8, 127.0.0.0/8, 169.254.0.0/16, 224.0.0.0/4, 240.0.0.0/4
            return a == 0 ||
                a == 127 ||
                (a == 169 && b == 254) ||
                a >= 224
        }

        /**
         * Valida sintaxe do host e, se for literal IPv4/IPv6, valida faixas proibidas **sem DNS**.
         */
        fun validateTargetHost(host: String): String {
            val clean = validateHostSyntax(host)
            val lower = clean.lowercase().trim('[', ']')
            if (isIpLiteral(lower)) {
                val addr = runCatching { InetAddress.getByName(lower) }.getOrNull()
                    ?: throw IllegalArgumentException("Endereco IP invalido ($clean).")
                require(!isForbiddenAddress(addr)) {
                    "Endereco IP destino proibido para alertas."
                }
            }
            return clean
        }

        /**
         * Resolve o host uma única vez exclusivamente via [dnsResolver] e valida todos os endereços
         * retornados contra SSRF (IPv4/IPv6/NAT64/ULA/loopback/link-local).
         */
        fun validateAndResolveTargetHost(
            host: String,
            failClosedOnDnsError: Boolean = true,
            dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
        ): InetAddress {
            val clean = validateHostSyntax(host)
            val lower = clean.lowercase().trim('[', ']')
            val resolved = runCatching { dnsResolver(lower) }.getOrNull()
            if (resolved.isNullOrEmpty()) {
                if (failClosedOnDnsError) {
                    throw IllegalArgumentException("Falha ao resolver DNS do host de alerta ($clean).")
                }
                return InetAddress.getByName(lower)
            }
            for (addr in resolved) {
                require(!isForbiddenAddress(addr)) {
                    "Endereco IP destino proibido para alertas."
                }
            }
            return resolved.firstOrNull { it is Inet4Address } ?: resolved.first()
        }

        fun stripControl(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in text) {
                if (ch.code in 0x00..0x1F || ch.code == 0x7F) {
                    sb.append(' ')
                } else {
                    sb.append(ch)
                }
            }
            return sb.toString().trim()
        }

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

        fun encodeQuotedPrintable(text: String): String {
            val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
            val lines = normalized.split('\n')
            val outLines = ArrayList<String>(lines.size)
            for (rawLine in lines) {
                val bytes = rawLine.toByteArray(StandardCharsets.UTF_8)
                val sb = StringBuilder()
                var col = 0
                for (i in bytes.indices) {
                    val b = bytes[i].toInt() and 0xFF
                    val isTrailingWs = (i == bytes.lastIndex) && (b == 0x20 || b == 0x09)
                    val token = when {
                        isTrailingWs -> "=%02X".format(b)
                        b == 0x20 || b == 0x09 -> b.toChar().toString()
                        b in 0x21..0x7E && b != '='.code -> b.toChar().toString()
                        else -> "=%02X".format(b)
                    }
                    if (col + token.length > 75) {
                        sb.append("=\r\n")
                        col = 0
                    }
                    sb.append(token)
                    col += token.length
                }
                outLines += sb.toString()
            }
            return outLines.joinToString("\r\n")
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

    class DefaultAlertHttpTransport(
        private val dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
    ) : AlertHttpTransport {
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
            val scheme = uri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") { "Esquema de URL nao permitido: $scheme" }
            val uriHost = uri.host?.trim().orEmpty()
            require(uriHost.isNotEmpty()) { "Host de URL ausente." }
            val validatedAddr = validateAndResolveTargetHost(
                host = uriHost,
                failClosedOnDnsError = true,
                dnsResolver = dnsResolver
            )
            val explicitPort = uri.port
            val targetPort = if (explicitPort > 0) explicitPort else if (scheme == "https") 443 else 80

            val conn: HttpURLConnection = if (scheme == "http") {
                val ipLiteral = if (validatedAddr is Inet6Address) "[${validatedAddr.hostAddress}]" else validatedAddr.hostAddress
                val pathAndQuery = buildString {
                    append(if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath)
                    if (!uri.rawQuery.isNullOrEmpty()) append("?${uri.rawQuery}")
                }
                val pinnedUrl = URL("http://$ipLiteral:$targetPort$pathAndQuery")
                val hostHeader = if (explicitPort > 0) "$uriHost:$explicitPort" else uriHost
                (pinnedUrl.openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Host", hostHeader)
                }
            } else {
                val baseFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                (uri.toURL().openConnection() as HttpsURLConnection).apply {
                    sslSocketFactory = PinnedIpSslSocketFactory(baseFactory, validatedAddr, uriHost, targetPort)
                }
            }

            conn.apply {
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

        private class PinnedIpSslSocketFactory(
            private val delegate: SSLSocketFactory,
            private val pinnedAddr: InetAddress,
            private val sniHost: String,
            private val targetPort: Int
        ) : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
            override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

            private fun connectPinned(): Socket {
                val raw = Socket()
                raw.connect(InetSocketAddress(pinnedAddr, targetPort), 10_000)
                raw.soTimeout = 15_000
                val ssl = delegate.createSocket(raw, sniHost, targetPort, true) as SSLSocket
                val params = ssl.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                ssl.sslParameters = params
                return ssl
            }

            override fun createSocket(): Socket = connectPinned()
            override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
                val ssl = delegate.createSocket(s, sniHost, if (port > 0) port else targetPort, autoClose) as SSLSocket
                val params = ssl.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                ssl.sslParameters = params
                return ssl
            }

            override fun createSocket(host: String?, port: Int): Socket = connectPinned()
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = connectPinned()
            override fun createSocket(host: InetAddress?, port: Int): Socket = connectPinned()
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = connectPinned()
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
        private val customSslFactory: SSLSocketFactory? = null,
        private val dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
    ) : SmtpTransport {
        override fun sendEmail(
            config: AlertChannelConfig,
            subject: String,
            bodyText: String,
            jpegAttachment: ByteArray?
        ) {
            val host = stripControl(config.smtpHost)
            val recipient = stripControl(config.smtpTo)
            require(isValidEmailAddress(recipient)) { "Destinatario de e-mail invalido." }
            val port = config.smtpPort
            val useImplicitTls = port == 465
            if (config.smtpUser.isNotBlank() && enforcePublicIpCheck) {
                require(useImplicitTls || config.smtpStartTls) {
                    "Autenticacao SMTP exige TLS (porta 465 ou STARTTLS)."
                }
            }
            val connectAddress = if (enforcePublicIpCheck) {
                val validatedAddr = validateAndResolveTargetHost(
                    host = host,
                    failClosedOnDnsError = true,
                    dnsResolver = dnsResolver
                )
                InetSocketAddress(validatedAddr, port)
            } else {
                InetSocketAddress(host, port)
            }

            val rawSocket = Socket()
            var activeSocket: Socket = rawSocket
            try {
                rawSocket.connect(connectAddress, 10_000)
                rawSocket.soTimeout = 15_000

                if (useImplicitTls) {
                    activeSocket = wrapTlsWithHostnameVerification(rawSocket, host, port)
                }

                var input = activeSocket.getInputStream()
                var out = activeSocket.getOutputStream()

                expectCode(input, 220)
                sendCmd(out, "EHLO celpoint.local")
                expectCode(input, 250)

                if (!useImplicitTls && config.smtpStartTls) {
                    sendCmd(out, "STARTTLS")
                    expectCode(input, 220)
                    val tlsSocket = wrapTlsWithHostnameVerification(activeSocket, host, port)
                    activeSocket = tlsSocket
                    input = tlsSocket.getInputStream()
                    out = tlsSocket.getOutputStream()
                    sendCmd(out, "EHLO celpoint.local")
                    expectCode(input, 250)
                }

                if (config.smtpUser.isNotBlank()) {
                    sendCmd(out, "AUTH LOGIN")
                    expectCode(input, 334)
                    sendCmd(out, Base64.getEncoder().encodeToString(stripControl(config.smtpUser).toByteArray(StandardCharsets.UTF_8)))
                    expectCode(input, 334)
                    sendCmd(out, Base64.getEncoder().encodeToString(config.smtpPassword.toByteArray(StandardCharsets.UTF_8)))
                    expectCode(input, 235)
                }

                val rawUser = stripControl(config.smtpUser)
                val sender = if (isValidEmailAddress(rawUser)) rawUser else recipient
                sendCmd(out, "MAIL FROM:<$sender>")
                expectCode(input, 250)
                sendCmd(out, "RCPT TO:<$recipient>")
                expectCode(input, 250)
                sendCmd(out, "DATA")
                expectCode(input, 354)

                val mimeMessage = buildMimeMessage(sender, recipient, subject, bodyText, jpegAttachment)
                out.write(mimeMessage.toByteArray(StandardCharsets.UTF_8))
                out.write("\r\n.\r\n".toByteArray(StandardCharsets.US_ASCII))
                out.flush()
                expectCode(input, 250)

                sendCmd(out, "QUIT")
                runCatching { expectCode(input, 221) }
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

        private fun readBoundedSmtpLine(input: InputStream, maxLen: Int = MAX_SMTP_LINE_LEN): String? {
            val baos = ByteArrayOutputStream(128)
            while (true) {
                val b = input.read()
                if (b == -1) {
                    return if (baos.size() == 0) null else baos.toString(StandardCharsets.US_ASCII.name())
                }
                if (b == '\n'.code) break
                if (b != '\r'.code) {
                    if (baos.size() >= maxLen) {
                        throw IllegalStateException("Resposta SMTP excedeu limite de caracteres.")
                    }
                    baos.write(b)
                }
            }
            return baos.toString(StandardCharsets.US_ASCII.name())
        }

        private fun expectCode(input: InputStream, expected: Int) {
            val prefix = expected.toString()
            var linesRead = 0
            while (linesRead < MAX_SMTP_LINES) {
                val line = readBoundedSmtpLine(input) ?: error("Conexao SMTP encerrada inesperadamente.")
                linesRead++
                if (line.length < 3) continue
                val code = line.substring(0, 3)
                if (line.length >= 4 && line[3] != ' ' && line[3] != '-') {
                    error("Formato SMTP invalido na resposta.")
                }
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
            val safeBody = normalizeAndDotStuffSmtp(encodeQuotedPrintable(bodyText))
            val dateHeader = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.RFC_1123_DATE_TIME)
            val messageId = "<${UUID.randomUUID()}@celpoint.local>"
            return buildString {
                append("Date: $dateHeader\r\n")
                append("Message-ID: $messageId\r\n")
                append("From: <$from>\r\n")
                append("To: <$to>\r\n")
                append("Subject: ${encodeRfc2047(subject)}\r\n")
                append("MIME-Version: 1.0\r\n")
                if (jpegAttachment != null && jpegAttachment.isNotEmpty()) {
                    append("Content-Type: multipart/mixed; boundary=\"$boundary\"\r\n\r\n")
                    append("--$boundary\r\n")
                    append("Content-Type: text/plain; charset=UTF-8\r\n")
                    append("Content-Transfer-Encoding: quoted-printable\r\n\r\n")
                    append("$safeBody\r\n")
                    append("--$boundary\r\n")
                    append("Content-Type: image/jpeg; name=\"snapshot.jpg\"\r\n")
                    append("Content-Transfer-Encoding: base64\r\n")
                    append("Content-Disposition: attachment; filename=\"snapshot.jpg\"\r\n\r\n")
                    append(Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(jpegAttachment))
                    append("\r\n--$boundary--")
                } else {
                    append("Content-Type: text/plain; charset=UTF-8\r\n")
                    append("Content-Transfer-Encoding: quoted-printable\r\n\r\n")
                    append(safeBody)
                }
            }
        }
    }
}
