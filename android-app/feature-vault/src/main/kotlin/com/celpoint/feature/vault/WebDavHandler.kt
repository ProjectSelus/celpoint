package com.celpoint.feature.vault

import com.celpoint.core.common.model.VaultItemDto
import com.celpoint.core.security.VaultLockedException
import com.celpoint.core.security.WebDavAuthOutcome
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

fun Route.mountWebDav(handler: WebDavHandler) {
    WebDavHandler.METHODS.forEach { methodName ->
        val httpMethod = HttpMethod(methodName)
        route(handler.mountPrefix, httpMethod) { handle { handler.handle(call) } }
        route("${handler.mountPrefix}/{...}", httpMethod) { handle { handler.handle(call) } }
    }
}

class WebDavHandler(
    private val vault: VaultRepository,
    private val authenticateAccess: (password: String, clientIp: String) -> WebDavAuthOutcome,
    val mountPrefix: String = "/dav"
) {
    private val lockManager = WebDavLockManager()
    private val writeMethods = setOf("PUT", "DELETE", "MKCOL", "MOVE", "COPY", "PROPPATCH")

    private val xmlContentType = ContentType.parse("application/xml; charset=utf-8")
    private val rfc1123Formatter = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)
    private val isoFormatter = DateTimeFormatter.ISO_INSTANT

    companion object {
        const val DAV_COMPLIANCE = "1, 2"
        val METHODS = listOf(
            "OPTIONS", "GET", "HEAD", "PUT", "DELETE", "MKCOL",
            "COPY", "MOVE", "PROPFIND", "PROPPATCH", "LOCK", "UNLOCK"
        )
        val ALLOWED_METHODS = METHODS.joinToString(", ")
        const val REALM = "Celpoint Vault"
        private const val MAX_XML_BODY_BYTES = 65_536
    }

    suspend fun handle(call: ApplicationCall) {
        val method = call.request.httpMethod.value.uppercase()

        if (method == "OPTIONS") {
            call.response.header("DAV", DAV_COMPLIANCE)
            call.response.header("Allow", ALLOWED_METHODS)
            call.response.header("MS-Author-Via", "DAV")
            call.response.header("Accept-Ranges", "bytes")
            call.respondText("", status = HttpStatusCode.OK)
            return
        }

        val clientIp = runCatching { call.request.origin.remoteHost }.getOrNull().orEmpty().ifBlank { "unknown" }
        val authResult = authenticateBasic(call, clientIp)
        val username = when (authResult) {
            is BasicAuthCheck.Ok -> authResult.username
            BasicAuthCheck.VaultLocked -> {
                call.respondText("423 Vault Locked", status = HttpStatusCode.Locked)
                return
            }
            BasicAuthCheck.RateLimited -> {
                call.respondText("429 Too Many Requests", status = HttpStatusCode.TooManyRequests)
                return
            }
            BasicAuthCheck.Unauthorized -> {
                call.response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"$REALM\"")
                call.respondText("401 Unauthorized", status = HttpStatusCode.Unauthorized)
                return
            }
        }

        val relPath = try {
            extractRelativePath(call.request.path())
        } catch (ex: VaultInvalidPathException) {
            call.respondText(ex.message ?: "Bad path", status = HttpStatusCode.BadRequest)
            return
        }

        if (method in writeMethods) {
            val ifHeader = call.request.header("If")
            if (lockManager.isLockedByOther(relPath, ifHeader)) {
                call.respondText("423 Locked", status = HttpStatusCode.Locked)
                return
            }
        }

        try {
            when (method) {
                "PROPFIND" -> handlePropfind(call, relPath)
                "PROPPATCH" -> handleProppatch(call, relPath)
                "GET", "HEAD" -> VaultHttpResponder.streamVaultFile(
                    call = call,
                    repo = vault,
                    relPath = relPath,
                    isHead = (method == "HEAD"),
                    forceDownload = false
                )
                "PUT" -> handlePut(call, relPath)
                "MKCOL" -> handleMkcol(call, relPath)
                "DELETE" -> handleDelete(call, relPath)
                "MOVE" -> handleMoveOrCopy(call, relPath, isMove = true)
                "COPY" -> handleMoveOrCopy(call, relPath, isMove = false)
                "LOCK" -> handleLock(call, relPath, username)
                "UNLOCK" -> handleUnlock(call)
                else -> call.respondText("405 Method Not Allowed", status = HttpStatusCode.MethodNotAllowed)
            }
        } catch (_: VaultLockedException) {
            call.respondText("423 Vault Locked", status = HttpStatusCode.Locked)
        } catch (ex: VaultPreconditionFailedException) {
            call.respondText(ex.message ?: "412 Precondition Failed", status = HttpStatusCode.PreconditionFailed)
        } catch (ex: VaultQuotaExceededException) {
            call.respondText(ex.message ?: "507 Insufficient Storage", status = HttpStatusCode.InsufficientStorage)
        } catch (ex: VaultNotFoundException) {
            call.respondText(ex.message ?: "404 Not Found", status = HttpStatusCode.NotFound)
        } catch (ex: VaultConflictException) {
            call.respondText(ex.message ?: "409 Conflict", status = HttpStatusCode.Conflict)
        } catch (ex: VaultMethodNotAllowedException) {
            call.respondText(ex.message ?: "405 Method Not Allowed", status = HttpStatusCode.MethodNotAllowed)
        } catch (ex: VaultInvalidPathException) {
            call.respondText(ex.message ?: "400 Bad Request", status = HttpStatusCode.BadRequest)
        }
    }

    private sealed interface BasicAuthCheck {
        data class Ok(val username: String) : BasicAuthCheck
        data object Unauthorized : BasicAuthCheck
        data object VaultLocked : BasicAuthCheck
        data object RateLimited : BasicAuthCheck
    }

    private fun authenticateBasic(call: ApplicationCall, clientIp: String): BasicAuthCheck {
        val header = call.request.header(HttpHeaders.Authorization) ?: return BasicAuthCheck.Unauthorized
        if (!header.startsWith("Basic ", ignoreCase = true)) return BasicAuthCheck.Unauthorized
        val decoded = runCatching {
            String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8)
        }.getOrNull() ?: return BasicAuthCheck.Unauthorized
        val sep = decoded.indexOf(':')
        if (sep < 0) return BasicAuthCheck.Unauthorized
        val user = decoded.substring(0, sep).ifBlank { "celpoint" }
        val pass = decoded.substring(sep + 1)

        return when (authenticateAccess(pass, clientIp)) {
            WebDavAuthOutcome.AUTHORIZED -> BasicAuthCheck.Ok(user)
            WebDavAuthOutcome.VAULT_LOCKED -> BasicAuthCheck.VaultLocked
            WebDavAuthOutcome.RATE_LIMITED -> BasicAuthCheck.RateLimited
            WebDavAuthOutcome.UNAUTHORIZED -> BasicAuthCheck.Unauthorized
        }
    }

    private fun extractRelativePath(rawRequestPath: String): String {
        val stripped = when {
            rawRequestPath == mountPrefix || rawRequestPath == "$mountPrefix/" -> ""
            rawRequestPath.startsWith("$mountPrefix/") -> rawRequestPath.removePrefix("$mountPrefix/")
            else -> rawRequestPath.trimStart('/')
        }
        val decoded = decodePath(stripped)
        return vault.normalizeRelativePath(decoded)
    }

    private fun decodePath(raw: String): String {
        val safePlus = raw.replace("+", "%2B")
        return URLDecoder.decode(safePlus, StandardCharsets.UTF_8.name())
    }

    private fun encodeHref(relPath: String, isDir: Boolean): String {
        if (relPath.isEmpty()) return "$mountPrefix/"
        val encodedSegments = relPath.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, StandardCharsets.UTF_8.name()).replace("+", "%20")
        }
        return "$mountPrefix/$encodedSegments" + if (isDir) "/" else ""
    }

    private suspend fun handlePropfind(call: ApplicationCall, relPath: String) {
        val depth = call.request.header("Depth")?.trim() ?: "1"
        if (depth.equals("infinity", ignoreCase = true)) {
            call.respondText(
                "403 Forbidden — Depth infinity not supported",
                ContentType.Text.Plain,
                HttpStatusCode.Forbidden
            )
            return
        }

        val item = withContext(Dispatchers.IO) { vault.stat(relPath) }
        if (item == null) {
            call.respondText(
                notFoundXml(encodeHref(relPath, isDir = false)),
                xmlContentType,
                HttpStatusCode.NotFound
            )
            return
        }

        val statusSnapshot = withContext(Dispatchers.IO) { vault.status() }
        val quotaUsed = statusSnapshot.usedBytes
        val quotaAvail = (statusSnapshot.quotaBytes - quotaUsed).coerceAtLeast(0L)

        val children = if (item.isDirectory && depth != "0") {
            withContext(Dispatchers.IO) { vault.list(relPath) }
        } else {
            emptyList()
        }

        val xml = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
            append("<D:multistatus xmlns:D=\"DAV:\">\n")
            append(itemResponseXml(item, quotaUsed, quotaAvail))
            children.forEach { child ->
                append(itemResponseXml(child, quotaUsed, quotaAvail))
            }
            append("</D:multistatus>\n")
        }
        call.respondText(xml, xmlContentType, HttpStatusCode.MultiStatus)
    }

    private fun itemResponseXml(item: VaultItemDto, quotaUsed: Long, quotaAvail: Long): String {
        val href = encodeHref(item.path, item.isDirectory)
        val displayName = if (item.path.isEmpty()) "Celpoint Vault" else item.name
        val resourceType = if (item.isDirectory) "<D:collection/>" else ""
        val modInstant = Instant.ofEpochMilli(item.lastModifiedMs.coerceAtLeast(0L))
        val lastMod = rfc1123Formatter.format(modInstant)
        val creation = isoFormatter.format(modInstant)

        val fileProps = if (item.isDirectory) {
            """        <D:quota-available-bytes>$quotaAvail</D:quota-available-bytes>
        <D:quota-used-bytes>$quotaUsed</D:quota-used-bytes>
"""
        } else {
            """        <D:getcontentlength>${item.sizeBytes}</D:getcontentlength>
        <D:getcontenttype>${escapeXml(item.mimeType)}</D:getcontenttype>
"""
        }

        return """  <D:response>
    <D:href>${escapeXml(href)}</D:href>
    <D:propstat>
      <D:prop>
        <D:displayname>${escapeXml(displayName)}</D:displayname>
        <D:resourcetype>$resourceType</D:resourcetype>
$fileProps        <D:getlastmodified>$lastMod</D:getlastmodified>
        <D:creationdate>$creation</D:creationdate>
        <D:getetag>${escapeXml(item.etag)}</D:getetag>
        <D:supportedlock>
          <D:lockentry>
            <D:lockscope><D:exclusive/></D:lockscope>
            <D:locktype><D:write/></D:locktype>
          </D:lockentry>
        </D:supportedlock>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
"""
    }

    private suspend fun handleProppatch(call: ApplicationCall, relPath: String) {
        val item = withContext(Dispatchers.IO) { vault.stat(relPath) }
            ?: throw VaultNotFoundException("Recurso nao encontrado.")

        val packet = call.receiveChannel().readRemaining(MAX_XML_BODY_BYTES.toLong())
        val bodyBytes = packet.readByteArray()
        val body = String(bodyBytes, StandardCharsets.UTF_8)
        if (body.contains("<!DOCTYPE", ignoreCase = true) || body.contains("<!ENTITY", ignoreCase = true)) {
            call.respondText("400 Bad Request — DTD not allowed", status = HttpStatusCode.BadRequest)
            return
        }

        val requestedProps = extractProppatchPropsPureKotlin(body)

        val propsBlock = if (requestedProps.isEmpty()) {
            "      <D:prop/>\n      <D:status>HTTP/1.1 200 OK</D:status>\n"
        } else {
            buildString {
                append("      <D:prop>\n")
                requestedProps.forEach { prop ->
                    val nsAttr = if (!prop.namespaceUri.isNullOrBlank() && prop.prefix != null && prop.prefix != "D") {
                        " xmlns:${prop.prefix}=\"${escapeXml(prop.namespaceUri)}\""
                    } else {
                        ""
                    }
                    append("        <${prop.qualifiedName}$nsAttr/>\n")
                }
                append("      </D:prop>\n")
                append("      <D:status>HTTP/1.1 200 OK</D:status>\n")
            }
        }

        val href = encodeHref(item.path, item.isDirectory)
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:">
  <D:response>
    <D:href>${escapeXml(href)}</D:href>
    <D:propstat>
$propsBlock    </D:propstat>
  </D:response>
</D:multistatus>"""
        call.respondText(xml, xmlContentType, HttpStatusCode.MultiStatus)
    }

    private data class PropTag(val qualifiedName: String, val prefix: String?, val namespaceUri: String?)

    /**
     * Pure-Kotlin XML prop extractor (immune to Android Harmony vs JVM Xerces DOM differences):
     * extracts namespace declarations from the XML document, then reads direct element names inside
     * `<prop>...</prop>` blocks without capturing envelope tags.
     */
    private fun extractProppatchPropsPureKotlin(xmlBody: String): List<PropTag> {
        if (xmlBody.isBlank()) return emptyList()
        val nsMap = mutableMapOf<String, String>()
        Regex("""xmlns:([A-Za-z_][\w-]*)\s*=\s*["']([^"']+)["']""").findAll(xmlBody).forEach { m ->
            nsMap[m.groupValues[1]] = m.groupValues[2]
        }

        val propBlockRegex = Regex(
            """<(?:[A-Za-z_][\w-]*:)?prop(?:\s[^>]*)?>(.*?)</(?:[A-Za-z_][\w-]*:)?prop>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        val tagRegex = Regex("""<([A-Za-z_][\w-]*(?::[A-Za-z_][\w-]*)?)(?:\s|>|/)""")
        val result = mutableListOf<PropTag>()
        val seen = mutableSetOf<String>()

        for (block in propBlockRegex.findAll(xmlBody)) {
            val inner = block.groupValues[1]
            for (tag in tagRegex.findAll(inner)) {
                val qName = tag.groupValues[1]
                val colon = qName.indexOf(':')
                val prefix = if (colon > 0) qName.substring(0, colon) else null
                if (seen.add(qName)) {
                    result.add(PropTag(qName, prefix, prefix?.let { nsMap[it] }))
                }
            }
        }
        return result
    }

    private suspend fun handlePut(call: ApplicationCall, relPath: String) {
        val contentLengthHint = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        val channel = call.receiveChannel()
        val (_, created) = withContext(Dispatchers.IO) {
            channel.toInputStream().use { stream ->
                vault.writeFileStream(relPath, stream, contentLengthHint)
            }
        }
        val status = if (created) HttpStatusCode.Created else HttpStatusCode.NoContent
        call.respondText("", status = status)
    }

    private suspend fun handleMkcol(call: ApplicationCall, relPath: String) {
        withContext(Dispatchers.IO) {
            vault.createDirectory(relPath)
        }
        call.respondText("", status = HttpStatusCode.Created)
    }

    private suspend fun handleDelete(call: ApplicationCall, relPath: String) {
        withContext(Dispatchers.IO) {
            vault.delete(relPath)
        }
        lockManager.removeByPath(relPath)
        call.respondText("", status = HttpStatusCode.NoContent)
    }

    private suspend fun handleMoveOrCopy(call: ApplicationCall, srcRelPath: String, isMove: Boolean) {
        val destHeader = call.request.header(HttpHeaders.Destination)
        val destRelPath = parseDestination(destHeader)
        val ifHeader = call.request.header("If")
        if (lockManager.isLockedByOther(destRelPath, ifHeader)) {
            call.respondText("423 Locked (Destination)", status = HttpStatusCode.Locked)
            return
        }

        val overwrite = (call.request.header("Overwrite") ?: "T").equals("T", ignoreCase = true)
        val (_, created) = withContext(Dispatchers.IO) {
            if (isMove) {
                vault.move(srcRelPath, destRelPath, overwrite)
            } else {
                vault.copy(srcRelPath, destRelPath, overwrite)
            }
        }
        if (isMove) {
            lockManager.moveLock(srcRelPath, destRelPath)
        }
        val status = if (created) HttpStatusCode.Created else HttpStatusCode.NoContent
        call.respondText("", status = status)
    }

    private suspend fun handleLock(call: ApplicationCall, relPath: String, owner: String) {
        val timeout = parseTimeout(call.request.header("Timeout"))
        val depth = call.request.header("Depth") ?: "0"
        val ifHeader = call.request.header("If")

        val lock = lockManager.createOrRefresh(relPath, owner, depth, timeout, ifHeader)
        if (lock == null) {
            call.respondText("423 Locked", status = HttpStatusCode.Locked)
            return
        }
        val secondsLeft = ((lock.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        val isDir = withContext(Dispatchers.IO) { vault.stat(relPath)?.isDirectory == true }
        val href = encodeHref(relPath, isDir = isDir)

        val xml = """<?xml version="1.0" encoding="utf-8"?>
<D:prop xmlns:D="DAV:">
  <D:lockdiscovery>
    <D:activelock>
      <D:locktype><D:write/></D:locktype>
      <D:lockscope><D:exclusive/></D:lockscope>
      <D:depth>${escapeXml(lock.depth)}</D:depth>
      <D:owner>${escapeXml(lock.owner)}</D:owner>
      <D:timeout>Second-$secondsLeft</D:timeout>
      <D:locktoken><D:href>${lock.token}</D:href></D:locktoken>
      <D:lockroot><D:href>${escapeXml(href)}</D:href></D:lockroot>
    </D:activelock>
  </D:lockdiscovery>
</D:prop>"""

        call.response.header("Lock-Token", "<${lock.token}>")
        call.respondText(xml, xmlContentType, HttpStatusCode.OK)
    }

    private suspend fun handleUnlock(call: ApplicationCall) {
        val tokenHeader = call.request.header("Lock-Token")
        if (tokenHeader.isNullOrBlank()) {
            call.respondText("400 Bad Request", status = HttpStatusCode.BadRequest)
            return
        }
        lockManager.removeByTokenHeader(tokenHeader)
        call.respondText("", status = HttpStatusCode.NoContent)
    }

    private fun parseDestination(header: String?): String {
        if (header.isNullOrBlank()) {
            throw VaultInvalidPathException("Header Destination ausente.")
        }
        val rawPath = runCatching {
            val trimmed = header.trim()
            if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
                URI(trimmed).rawPath ?: ""
            } else {
                trimmed
            }
        }.getOrElse { throw VaultInvalidPathException("Header Destination invalido.") }
        return extractRelativePath(rawPath)
    }

    private fun parseTimeout(header: String?): Long {
        if (header.isNullOrBlank()) return 3600L
        val first = header.split(',').firstOrNull()?.trim() ?: return 3600L
        return when {
            first.equals("Infinite", ignoreCase = true) -> 86_400L
            first.startsWith("Second-", ignoreCase = true) ->
                first.substring(7).toLongOrNull()?.coerceIn(1L, 86_400L) ?: 3600L
            else -> 3600L
        }
    }

    private fun notFoundXml(href: String): String =
        """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:">
  <D:response>
    <D:href>${escapeXml(href)}</D:href>
    <D:status>HTTP/1.1 404 Not Found</D:status>
  </D:response>
</D:multistatus>"""

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
