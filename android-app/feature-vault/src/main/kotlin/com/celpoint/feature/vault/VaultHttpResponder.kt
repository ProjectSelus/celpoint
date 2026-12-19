package com.celpoint.feature.vault

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

object VaultHttpResponder {
    private val rfc1123Formatter = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)

    private val activeContentMimes = setOf(
        "text/html",
        "application/xhtml+xml",
        "image/svg+xml",
        "application/javascript",
        "text/javascript",
        "application/xml",
        "text/xml"
    )

    fun parseByteRange(header: String, totalLength: Long): Pair<Long, Long>? {
        if (totalLength <= 0L || !header.startsWith("bytes=", ignoreCase = true)) return null
        val spec = header.substring(6).split(',').firstOrNull()?.trim() ?: return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()
        return runCatching {
            val start: Long
            val end: Long
            if (startPart.isEmpty()) {
                val suffixLen = endPart.toLong()
                if (suffixLen <= 0L) return null
                start = (totalLength - suffixLen).coerceAtLeast(0L)
                end = totalLength - 1L
            } else {
                start = startPart.toLong()
                end = if (endPart.isEmpty()) totalLength - 1L else endPart.toLong().coerceAtMost(totalLength - 1L)
            }
            if (start in 0L until totalLength && end >= start) start to end else null
        }.getOrNull()
    }

    suspend fun streamVaultFile(
        call: ApplicationCall,
        repo: VaultRepository,
        relPath: String,
        isHead: Boolean,
        forceDownload: Boolean
    ) {
        val item = withContext(Dispatchers.IO) { repo.stat(relPath) }
            ?: throw VaultNotFoundException("Arquivo nao encontrado.")

        if (item.isDirectory) {
            if (forceDownload) {
                throw VaultMethodNotAllowedException("Nao e possivel baixar uma pasta diretamente.")
            }
            call.respondText(
                "Celpoint WebDAV collection — use um cliente WebDAV ou o Painel Web.",
                ContentType.Text.Plain,
                HttpStatusCode.OK
            )
            return
        }

        // Verify vault unlock BEFORE committing 200/Content-Length headers
        repo.requireUnlocked()

        val ifNoneMatch = call.request.header(HttpHeaders.IfNoneMatch)
        if (ifNoneMatch != null && ifNoneMatch == item.etag) {
            call.response.header(HttpHeaders.ETag, item.etag)
            call.respondText("", status = HttpStatusCode.NotModified)
            return
        }

        val contentType = runCatching { ContentType.parse(item.mimeType) }
            .getOrDefault(ContentType.Application.OctetStream)
        val baseMime = item.mimeType.substringBefore(';').trim().lowercase()
        val mustAttach = forceDownload || baseMime in activeContentMimes

        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Content-Security-Policy", "default-src 'none'; sandbox;")
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        call.response.header(HttpHeaders.ETag, item.etag)
        val modInstant = Instant.ofEpochMilli(item.lastModifiedMs.coerceAtLeast(0L))
        call.response.header(HttpHeaders.LastModified, rfc1123Formatter.format(modInstant))

        if (mustAttach) {
            val encodedName = URLEncoder.encode(item.name, StandardCharsets.UTF_8.name()).replace("+", "%20")
            val safeAsciiName = item.name.replace("\"", "").replace('\r', '_').replace('\n', '_')
            call.response.header(
                HttpHeaders.ContentDisposition,
                "attachment; filename=\"$safeAsciiName\"; filename*=UTF-8''$encodedName"
            )
        }

        if (isHead) {
            call.response.header(HttpHeaders.ContentLength, item.sizeBytes.toString())
            call.respondText("", contentType, HttpStatusCode.OK)
            return
        }

        val rangeHeader = call.request.header(HttpHeaders.Range)
        if (rangeHeader != null) {
            val range = parseByteRange(rangeHeader, item.sizeBytes)
            if (range == null) {
                call.response.header(HttpHeaders.ContentRange, "bytes */${item.sizeBytes}")
                call.respondText("416 Range Not Satisfiable", status = HttpStatusCode.RequestedRangeNotSatisfiable)
                return
            }
            val (start, end) = range
            call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/${item.sizeBytes}")
            call.response.header(HttpHeaders.ContentLength, (end - start + 1L).toString())
            call.respondOutputStream(contentType, HttpStatusCode.PartialContent) {
                withContext(Dispatchers.IO) {
                    repo.readFileRange(relPath, start, end, this@respondOutputStream)
                }
            }
            return
        }

        call.response.header(HttpHeaders.ContentLength, item.sizeBytes.toString())
        call.respondOutputStream(contentType, HttpStatusCode.OK) {
            withContext(Dispatchers.IO) {
                repo.readFileRange(relPath, null, null, this@respondOutputStream)
            }
        }
    }
}
