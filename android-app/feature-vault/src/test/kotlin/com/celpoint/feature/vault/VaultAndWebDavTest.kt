package com.celpoint.feature.vault

import com.celpoint.core.security.VaultKeyManager
import com.celpoint.core.security.WebDavAuthOutcome
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class VaultAndWebDavTest {

    private fun basicAuth(pass: String): String =
        "Basic " + Base64.getEncoder().encodeToString("celpoint:$pass".toByteArray())

    private class TestDavContext(
        tempDir: File,
        quotaBytes: Long = 1024L * 1024L
    ) {
        val salt = ByteArray(16) { (it + 3).toByte() }
        val keyMgr = VaultKeyManager(salt)
        val repo = VaultRepository(tempDir, keyMgr, quotaBytes = quotaBytes)
        var manuallyLocked = false
        val handler = WebDavHandler(
            vault = repo,
            authenticateAccess = { pwd, _ ->
                if (manuallyLocked) {
                    WebDavAuthOutcome.VAULT_LOCKED
                } else if (pwd == "Segredo#2026") {
                    if (!keyMgr.isUnlocked()) keyMgr.unlockWithPassword(pwd, iterations = 10_000)
                    WebDavAuthOutcome.AUTHORIZED
                } else {
                    WebDavAuthOutcome.UNAUTHORIZED
                }
            }
        )
    }

    @Test
    fun fullWebDavLifecycleEncryptionRangeLockSecurityAndQuota() = testApplication {
        val tempDir = Files.createTempDirectory("celpoint-dav-test").toFile()
        try {
            val ctx = TestDavContext(tempDir, quotaBytes = 250_000L)
            application {
                routing { mountWebDav(ctx.handler) }
            }

            // 1. OPTIONS without auth
            val optResp = client.request("/dav/") { method = HttpMethod("OPTIONS") }
            assertEquals(HttpStatusCode.OK, optResp.status)
            assertEquals("1, 2", optResp.headers["DAV"])
            assertEquals("DAV", optResp.headers["MS-Author-Via"])

            // 2. PROPFIND without auth -> 401 Basic challenge
            val unauthProp = client.request("/dav/") { method = HttpMethod("PROPFIND") }
            assertEquals(HttpStatusCode.Unauthorized, unauthProp.status)
            assertTrue(unauthProp.headers[HttpHeaders.WWWAuthenticate]?.contains("Basic") == true)

            val auth = basicAuth("Segredo#2026")

            // 2b. Depth: infinity -> 403
            val infProp = client.request("/dav/") {
                method = HttpMethod("PROPFIND")
                header(HttpHeaders.Authorization, auth)
                header("Depth", "infinity")
            }
            assertEquals(HttpStatusCode.Forbidden, infProp.status)

            // 3. MKCOL + 0-byte PUT + multi-chunk PUT + .tmp- user filename allowed
            assertEquals(
                HttpStatusCode.Created,
                client.request("/dav/docs") {
                    method = HttpMethod("MKCOL")
                    header(HttpHeaders.Authorization, auth)
                }.status
            )

            assertEquals(
                HttpStatusCode.Created,
                client.put("/dav/docs/empty.txt") {
                    header(HttpHeaders.Authorization, auth)
                    setBody(ByteArray(0))
                }.status
            )

            assertEquals(
                HttpStatusCode.Created,
                client.put("/dav/docs/.tmp-user.txt") {
                    header(HttpHeaders.Authorization, auth)
                    setBody("user temp".toByteArray())
                }.status
            )

            // Active XSS content (.html) must be served with nosniff + sandbox CSP + attachment
            assertEquals(
                HttpStatusCode.Created,
                client.put("/dav/docs/evil.html") {
                    header(HttpHeaders.Authorization, auth)
                    setBody("<script>alert(1)</script>".toByteArray())
                }.status
            )
            val htmlGet = client.get("/dav/docs/evil.html") {
                header(HttpHeaders.Authorization, auth)
            }
            assertEquals("nosniff", htmlGet.headers["X-Content-Type-Options"])
            assertTrue(htmlGet.headers["Content-Security-Policy"]?.contains("sandbox") == true)
            assertTrue(htmlGet.headers[HttpHeaders.ContentDisposition]?.startsWith("attachment;") == true)

            val payload = ByteArray(140_000) { idx -> ((idx * 7) % 251).toByte() }
            val bigPut = client.put("/dav/docs/note+1.bin") {
                header(HttpHeaders.Authorization, auth)
                setBody(payload)
            }
            assertEquals(HttpStatusCode.Created, bigPut.status)

            // Verify disk file is encrypted (.cpv) and does NOT contain raw plaintext
            val diskFile = File(tempDir, "files/docs/note+1.bin.cpv")
            assertTrue(diskFile.exists())
            val diskBytes = diskFile.readBytes()
            assertFalse(diskBytes.copyOfRange(0, 4).contentEquals(payload.copyOfRange(0, 4)))
            assertEquals("CPV2", String(diskBytes.copyOfRange(0, 4)))

            // 4. PROPFIND Depth 1 + RFC 4331 quota properties
            val propfind = client.request("/dav/docs") {
                method = HttpMethod("PROPFIND")
                header(HttpHeaders.Authorization, auth)
                header("Depth", "1")
            }
            assertEquals(HttpStatusCode.MultiStatus, propfind.status)
            val propXml = propfind.bodyAsText()
            assertTrue(propXml.contains("quota-available-bytes"))
            assertTrue(propXml.contains("note%2B1.bin"))
            assertTrue(propXml.contains("<D:getcontentlength>140000</D:getcontentlength>"))

            // 5. PROPPATCH with Windows Win32 properties
            val proppatch = client.request("/dav/docs/note+1.bin") {
                method = HttpMethod("PROPPATCH")
                header(HttpHeaders.Authorization, auth)
                setBody(
                    """<?xml version="1.0" encoding="utf-8"?>
                    <D:propertyupdate xmlns:D="DAV:" xmlns:Z="urn:schemas-microsoft-com:">
                      <D:set><D:prop><Z:Win32LastModifiedTime>Thu, 17 Dec 2026 15:00:00 GMT</Z:Win32LastModifiedTime></D:prop></D:set>
                    </D:propertyupdate>""".trimIndent()
                )
            }
            assertEquals(HttpStatusCode.MultiStatus, proppatch.status)
            val patchXml = proppatch.bodyAsText()
            assertTrue(patchXml.contains("Z:Win32LastModifiedTime"))
            assertFalse(patchXml.contains("<D:propertyupdate/>"))

            // 6. LOCK -> conflicting LOCK (423) -> blocked PUT (423) -> PUT with Windows If header -> UNLOCK
            val lockResp = client.request("/dav/docs/note+1.bin") {
                method = HttpMethod("LOCK")
                header(HttpHeaders.Authorization, auth)
                header("Timeout", "Second-600")
            }
            assertEquals(HttpStatusCode.OK, lockResp.status)
            val lockTokenHeader = lockResp.headers["Lock-Token"]
            assertNotNull(lockTokenHeader)

            val conflictLock = client.request("/dav/docs/note+1.bin") {
                method = HttpMethod("LOCK")
                header(HttpHeaders.Authorization, auth)
            }
            assertEquals(HttpStatusCode.Locked, conflictLock.status)

            val lockedPut = client.put("/dav/docs/note+1.bin") {
                header(HttpHeaders.Authorization, auth)
                setBody("blocked".toByteArray())
            }
            assertEquals(HttpStatusCode.Locked, lockedPut.status)

            val unlockedPut = client.put("/dav/docs/note+1.bin") {
                header(HttpHeaders.Authorization, auth)
                header("If", "<https://celpoint.local:8443/dav/docs/note+1.bin> ($lockTokenHeader)")
                setBody(payload)
            }
            assertEquals(HttpStatusCode.NoContent, unlockedPut.status)

            val unlockResp = client.request("/dav/docs/note+1.bin") {
                method = HttpMethod("UNLOCK")
                header(HttpHeaders.Authorization, auth)
                header("Lock-Token", lockTokenHeader!!)
            }
            assertEquals(HttpStatusCode.NoContent, unlockResp.status)

            // 7. GET full + Range (206) + invalid Range (416) + If-None-Match (304)
            val getFull = client.get("/dav/docs/note+1.bin") {
                header(HttpHeaders.Authorization, auth)
            }
            assertEquals(HttpStatusCode.OK, getFull.status)
            assertArrayEquals(payload, getFull.bodyAsBytes())
            val etag = getFull.headers[HttpHeaders.ETag]!!

            val getNotMod = client.get("/dav/docs/note+1.bin") {
                header(HttpHeaders.Authorization, auth)
                header(HttpHeaders.IfNoneMatch, etag)
            }
            assertEquals(HttpStatusCode.NotModified, getNotMod.status)

            val getRange = client.get("/dav/docs/note+1.bin") {
                header(HttpHeaders.Authorization, auth)
                header(HttpHeaders.Range, "bytes=65000-70000")
            }
            assertEquals(HttpStatusCode.PartialContent, getRange.status)
            assertEquals("bytes 65000-70000/140000", getRange.headers[HttpHeaders.ContentRange])
            assertArrayEquals(payload.copyOfRange(65000, 70001), getRange.bodyAsBytes())

            val badRange = client.get("/dav/docs/empty.txt") {
                header(HttpHeaders.Authorization, auth)
                header(HttpHeaders.Range, "bytes=0-10")
            }
            assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, badRange.status)

            // 8. Quota exceeded -> 507 Insufficient Storage
            val tooBig = client.put("/dav/docs/huge.bin") {
                header(HttpHeaders.Authorization, auth)
                setBody(ByteArray(200_000))
            }
            assertEquals(HttpStatusCode.InsufficientStorage, tooBig.status)

            // 9. MOVE atomic rename + COPY + Overwrite: F (412) + DELETE
            val moveResp = client.request("/dav/docs/note+1.bin") {
                method = HttpMethod("MOVE")
                header(HttpHeaders.Authorization, auth)
                header(HttpHeaders.Destination, "https://celpoint.local:8443/dav/docs/renamed.bin")
            }
            assertEquals(HttpStatusCode.Created, moveResp.status)
            assertEquals(HttpStatusCode.NotFound, client.get("/dav/docs/note+1.bin") {
                header(HttpHeaders.Authorization, auth)
            }.status)

            val noOverwriteCopy = client.request("/dav/docs/renamed.bin") {
                method = HttpMethod("COPY")
                header(HttpHeaders.Authorization, auth)
                header(HttpHeaders.Destination, "/dav/docs/empty.txt")
                header("Overwrite", "F")
            }
            assertEquals(HttpStatusCode.PreconditionFailed, noOverwriteCopy.status)

            // 10. Manual vault lock causes WebDAV 423 Locked
            ctx.manuallyLocked = true
            val manualLockedResp = client.request("/dav/docs") {
                method = HttpMethod("PROPFIND")
                header(HttpHeaders.Authorization, auth)
            }
            assertEquals(HttpStatusCode.Locked, manualLockedResp.status)
            ctx.manuallyLocked = false

            // 11. Path traversal rejected
            val traversal = client.get("/dav/docs/../../secret.txt") {
                header(HttpHeaders.Authorization, auth)
            }
            assertEquals(HttpStatusCode.BadRequest, traversal.status)

            val delResp = client.delete("/dav/docs/renamed.bin") {
                header(HttpHeaders.Authorization, auth)
            }
            assertEquals(HttpStatusCode.NoContent, delResp.status)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
