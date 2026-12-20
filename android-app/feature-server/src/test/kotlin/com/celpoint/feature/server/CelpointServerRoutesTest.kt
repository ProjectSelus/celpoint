package com.celpoint.feature.server

import com.celpoint.core.common.model.AlertChannelConfig
import com.celpoint.core.common.model.AlertChannelConfigPublic
import com.celpoint.core.common.model.AlertTestResult
import com.celpoint.core.common.model.AuthCredentialsRequest
import com.celpoint.core.common.model.AuthStatusResponse
import com.celpoint.core.common.model.AuthTokenResponse
import com.celpoint.core.common.model.BatteryTelemetry
import com.celpoint.core.common.model.CameraArmMode
import com.celpoint.core.common.model.CameraArmUpdateRequest
import com.celpoint.core.common.model.CameraConfig
import com.celpoint.core.common.model.CameraEventRecord
import com.celpoint.core.common.model.CameraMaskUpdateRequest
import com.celpoint.core.common.model.CameraMediaItem
import com.celpoint.core.common.model.CameraStatusSnapshot
import com.celpoint.core.common.model.ChargeControlState
import com.celpoint.core.common.model.ChargePolicyConfig
import com.celpoint.core.common.model.LogEntry
import com.celpoint.core.common.model.PresenceWebhookRequest
import com.celpoint.core.common.model.PresenceWebhookResponse
import com.celpoint.core.common.model.RootStatus
import com.celpoint.core.common.model.RtspCredentialsResponse
import com.celpoint.core.common.model.StorageVolumeInfo
import com.celpoint.core.common.model.SystemTelemetrySnapshot
import com.celpoint.core.common.model.ThermalLevel
import com.celpoint.core.common.model.VaultListResponse
import com.celpoint.core.common.model.VaultMkdirRequest
import com.celpoint.core.common.model.VaultMoveRequest
import com.celpoint.core.common.model.VaultStatusDto
import com.celpoint.core.common.model.VaultUnlockRequest
import com.celpoint.core.security.AuthOutcome
import com.celpoint.core.security.MasterAuthCoordinator
import com.celpoint.core.security.TokenManager
import com.celpoint.core.security.VaultKeyManager
import com.celpoint.feature.camera.CameraFeatureController
import com.celpoint.feature.camera.MotionMask
import com.celpoint.feature.vault.VaultRepository
import com.celpoint.feature.vault.WebDavHandler
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

@Serializable
private data class TestTicketResponse(val ticket: String, val expiresInSeconds: Long)

private class FakeCameraController(private val mediaDir: File) : CameraFeatureController {
    private var currentConfig = CameraConfig()
    private var alertCfg = AlertChannelConfig()
    private var armMode = CameraArmMode.AUTO_PRESENCE
    private var active = false

    init {
        File(mediaDir, "clips").mkdirs()
        File(mediaDir, "clips/ev_test.mp4").writeBytes("0123456789ABCDEF".toByteArray())
    }

    override fun getStatus(): CameraStatusSnapshot = CameraStatusSnapshot(
        cameraPermissionGranted = true,
        active = active,
        armed = armMode != CameraArmMode.DISARMED,
        armReason = "Fake",
        activeStoragePath = mediaDir.absolutePath
    )

    override fun getConfig(): CameraConfig = currentConfig
    override fun updateConfig(config: CameraConfig): CameraConfig {
        this.currentConfig = config
        return config
    }

    override fun updateMask(motionMaskSpec: String): CameraConfig {
        MotionMask.parseStrict(motionMaskSpec)
        currentConfig = currentConfig.copy(motionMaskSpec = motionMaskSpec)
        return currentConfig
    }

    override fun updateArmMode(armMode: CameraArmMode): CameraStatusSnapshot {
        this.armMode = armMode
        return getStatus()
    }

    override fun startCamera(): CameraStatusSnapshot {
        active = true
        return getStatus()
    }

    override fun stopCamera(): CameraStatusSnapshot {
        active = false
        return getStatus()
    }

    override fun getRtspCredentials(): RtspCredentialsResponse =
        RtspCredentialsResponse("celpoint", "senha-atual-rtsp", "rtsp://celpoint:senha-atual-rtsp@192.168.1.40:8554/live")

    override fun rotateRtspPassword(): RtspCredentialsResponse =
        RtspCredentialsResponse("celpoint", "nova-senha-rtsp", "rtsp://celpoint:nova-senha-rtsp@192.168.1.40:8554/live")

    override fun latestSnapshotJpeg(): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

    override fun listEvents(limit: Int): List<CameraEventRecord> = emptyList()

    override fun listMedia(kind: String?): List<CameraMediaItem> = listOf(
        CameraMediaItem("ev_test.mp4", "clip", 16L, 1_700_000_000_000L, "video/mp4")
    )

    override fun resolveMediaFile(kind: String, filename: String): File =
        File(File(mediaDir, "clips"), filename)

    override fun deleteMedia(kind: String, filename: String): Boolean = false

    override fun getAlertConfigPublic(): AlertChannelConfigPublic = alertCfg.toPublic()

    override fun updateAlertConfig(config: AlertChannelConfig): AlertChannelConfigPublic {
        alertCfg = config.mergePreservingSecrets(alertCfg)
        return alertCfg.toPublic()
    }

    var lastWebhookRequest: PresenceWebhookRequest? = null

    override suspend fun testAlert(channel: String): AlertTestResult = AlertTestResult(ok = true, channelResults = mapOf(channel to "ok"))
    override fun onPresenceWebhook(request: PresenceWebhookRequest): PresenceWebhookResponse {
        lastWebhookRequest = request
        return PresenceWebhookResponse(ok = true, armed = !request.present)
    }
}

private class FakeServerDeps(
    vaultDir: File? = null,
    cameraDir: File? = null,
    override val httpPortForGate: Int? = null
) : CelpointServerDeps {
    var passwordHash: String? = null
    var policy = ChargePolicyConfig(enabled = true, minPercent = 40, maxPercent = 60)
    private val keyManager = VaultKeyManager(ByteArray(16) { 7 })
    private val authCoordinator = MasterAuthCoordinator(
        vaultKeyManager = keyManager,
        loadPasswordHash = { passwordHash },
        savePasswordHashIfAbsent = { hash ->
            if (passwordHash != null) false else {
                passwordHash = hash
                true
            }
        },
        pbkdf2Iterations = 10_000
    )
    override val vaultRepository: VaultRepository? = vaultDir?.let { VaultRepository(it, keyManager) }
    override val webDavHandler: WebDavHandler? = vaultRepository?.let { repo ->
        WebDavHandler(repo, authenticateAccess = { pwd, ip -> authCoordinator.verifyWebDavAccess(pwd, ip) })
    }
    override val cameraController: CameraFeatureController? = cameraDir?.let { FakeCameraController(it) }
    override val logFlow = MutableSharedFlow<LogEntry>(extraBufferCapacity = 8)
    override val tokenManager = TokenManager(TokenManager.generateSecretKey())
    override val staticAssetProvider = StaticAssetProvider { path ->
        if (path == "index.html") {
            "<html><body>Celpoint</body></html>".toByteArray() to "text/html; charset=utf-8"
        } else {
            null
        }
    }

    override fun getTelemetry(): SystemTelemetrySnapshot = SystemTelemetrySnapshot(
        deviceModel = "Pixel Test",
        androidVersion = "14",
        lanIp = "192.168.1.40",
        hostname = "celpoint.local",
        httpsPort = 8443,
        uptimeSeconds = 123L,
        battery = BatteryTelemetry(
            levelPercent = 55,
            temperatureC = 31.4,
            voltageMv = 3920,
            isPlugged = true,
            chargeState = ChargeControlState.PAUSED_BY_POLICY,
            driverName = "input_suspend"
        ),
        thermalLevel = ThermalLevel.NORMAL,
        chargePolicy = policy,
        rootStatus = RootStatus(rootAvailable = true, detectedDriver = "input_suspend"),
        storageVolumes = listOf(StorageVolumeInfo("Interno", "/data", 64_000_000_000L, 42_000_000_000L, false)),
        memoryUsedMb = 1200L,
        memoryTotalMb = 4096L
    )

    override fun updateChargePolicy(policy: ChargePolicyConfig): ChargePolicyConfig {
        this.policy = policy
        return policy
    }

    override fun probeRoot(): RootStatus = RootStatus(
        rootAvailable = true,
        detectedDriver = "input_suspend",
        probedNodes = listOf("/sys/class/power_supply/battery/input_suspend")
    )

    override fun getRecentLogs(limit: Int): List<LogEntry> = listOf(
        LogEntry(1_700_000_000_000L, "INFO", "Core", "Sistema inicializado")
    )

    override fun caCertPem(): String = "-----BEGIN CERTIFICATE-----\nFAKECERT\n-----END CERTIFICATE-----\n"

    override fun isPasswordInitialized(): Boolean = authCoordinator.isInitialized()

    override fun setupMasterPassword(password: String): Boolean = authCoordinator.setupMasterPassword(password)

    override fun verifyMasterPassword(password: String): Boolean =
        authCoordinator.login(password, "127.0.0.1") == AuthOutcome.SUCCESS

    override fun loginWithRateLimit(password: String, clientIp: String): AuthOutcome =
        authCoordinator.login(password, clientIp)

    override fun unlockVaultWithRateLimit(password: String, clientIp: String): AuthOutcome =
        authCoordinator.unlockVault(password, clientIp)

    override fun unlockVault(password: String): Boolean =
        authCoordinator.unlockVault(password, "127.0.0.1") == AuthOutcome.SUCCESS

    override fun lockVault() {
        authCoordinator.lockVault()
    }
}

class CelpointServerRoutesTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun authTelemetryLogoutAndChargePolicyFlow() = testApplication {
        val deps = FakeServerDeps()
        application {
            configureCelpointModule(deps)
        }

        // Health & CA download are public
        val healthResp = client.get("/health")
        assertEquals(HttpStatusCode.OK, healthResp.status)
        assertTrue(healthResp.bodyAsText().contains("celpoint"))

        val caResp = client.get("/ca.crt")
        assertEquals(HttpStatusCode.OK, caResp.status)
        assertTrue(caResp.bodyAsText().contains("BEGIN CERTIFICATE"))

        // Telemetry rejects unauthenticated requests
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/system/telemetry").status)

        // Initial auth status
        val statusBefore = json.decodeFromString<AuthStatusResponse>(
            client.get("/api/v1/auth/status").bodyAsText()
        )
        assertFalse(statusBefore.initialized)

        // Setup master password
        val setupResp = client.post("/api/v1/auth/setup") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AuthCredentialsRequest("MinhaSenhaForte1")))
        }
        assertEquals(HttpStatusCode.OK, setupResp.status)
        val token = json.decodeFromString<AuthTokenResponse>(setupResp.bodyAsText()).token

        // Second setup must conflict
        val secondSetup = client.post("/api/v1/auth/setup") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AuthCredentialsRequest("OutraSenha123")))
        }
        assertEquals(HttpStatusCode.Conflict, secondSetup.status)

        // Login with wrong vs right password
        val badLogin = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AuthCredentialsRequest("errada")))
        }
        assertEquals(HttpStatusCode.Unauthorized, badLogin.status)

        val goodLogin = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AuthCredentialsRequest("MinhaSenhaForte1")))
        }
        assertEquals(HttpStatusCode.OK, goodLogin.status)

        // Authenticated telemetry
        val telemetryResp = client.get("/api/v1/system/telemetry") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, telemetryResp.status)
        val snap = json.decodeFromString<SystemTelemetrySnapshot>(telemetryResp.bodyAsText())
        assertEquals("Pixel Test", snap.deviceModel)
        assertEquals(55, snap.battery.levelPercent)

        // Update charge policy: valid and invalid
        val invalidPolicyResp = client.put("/api/v1/system/charge-policy") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ChargePolicyConfig(enabled = true, minPercent = 58, maxPercent = 60)))
        }
        assertEquals(HttpStatusCode.BadRequest, invalidPolicyResp.status)

        val validPolicyResp = client.put("/api/v1/system/charge-policy") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ChargePolicyConfig(enabled = true, minPercent = 45, maxPercent = 65)))
        }
        assertEquals(HttpStatusCode.OK, validPolicyResp.status)
        val updated = json.decodeFromString<ChargePolicyConfig>(validPolicyResp.bodyAsText())
        assertEquals(45, updated.minPercent)
        assertEquals(65, updated.maxPercent)

        // Logout revokes active tokens
        assertEquals(
            HttpStatusCode.NoContent,
            client.post("/api/v1/auth/logout") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/system/telemetry") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status
        )
    }

    @Test
    fun vaultRestScopedTicketsXssHeadersAndDavOptionsWork() = testApplication {
        val tempDir = Files.createTempDirectory("celpoint-srv-vault").toFile()
        try {
            val deps = FakeServerDeps(tempDir)
            application { configureCelpointModule(deps) }

            val setupResp = client.post("/api/v1/auth/setup") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(AuthCredentialsRequest("MinhaSenhaForte1")))
            }
            val token = json.decodeFromString<AuthTokenResponse>(setupResp.bodyAsText()).token

            // Unlock vault
            val unlockResp = client.post("/api/v1/vault/unlock") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(VaultUnlockRequest("MinhaSenhaForte1")))
            }
            assertEquals(HttpStatusCode.OK, unlockResp.status)
            assertTrue(json.decodeFromString<VaultStatusDto>(unlockResp.bodyAsText()).unlocked)

            // Mkdir + upload + list + scoped ticket + range + move + lock
            assertEquals(
                HttpStatusCode.Created,
                client.post("/api/v1/vault/mkdir") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VaultMkdirRequest("docs")))
                }.status
            )

            assertEquals(
                HttpStatusCode.Created,
                client.put("/api/v1/vault/upload?path=docs%2Fhello.txt") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    setBody("Ola Celpoint Vault!".toByteArray())
                }.status
            )

            // Upload HTML to verify XSS protection headers
            assertEquals(
                HttpStatusCode.Created,
                client.put("/api/v1/vault/upload?path=docs%2Fxss.html") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    setBody("<h1>XSS</h1>".toByteArray())
                }.status
            )
            val htmlResp = client.get("/api/v1/vault/file?path=docs%2Fxss.html") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            assertEquals("nosniff", htmlResp.headers["X-Content-Type-Options"])
            assertTrue(htmlResp.headers["Content-Security-Policy"]?.contains("sandbox") == true)
            assertTrue(htmlResp.headers[HttpHeaders.ContentDisposition]?.startsWith("attachment;") == true)

            val listResp = client.get("/api/v1/vault/list?path=docs") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            assertEquals(HttpStatusCode.OK, listResp.status)
            val listed = json.decodeFromString<VaultListResponse>(listResp.bodyAsText())
            assertEquals(2, listed.items.size)

            // Scoped ticket for docs/hello.txt works ONLY for docs/hello.txt
            val ticketResp = client.post("/api/v1/auth/ticket") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"scope":"file:docs/hello.txt"}""")
            }
            assertEquals(HttpStatusCode.OK, ticketResp.status)
            val ticket = json.decodeFromString<TestTicketResponse>(ticketResp.bodyAsText()).ticket

            val rangeResp = client.get("/api/v1/vault/file?path=docs%2Fhello.txt&ticket=$ticket") {
                header(HttpHeaders.Range, "bytes=4-11")
            }
            assertEquals(HttpStatusCode.PartialContent, rangeResp.status)
            assertEquals("Celpoint", rangeResp.bodyAsText())

            // Scoped ticket cannot read another file or access admin telemetry
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/vault/file?path=docs%2Fxss.html&ticket=$ticket").status
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/system/telemetry") {
                    header(HttpHeaders.Authorization, "Bearer $ticket")
                }.status
            )

            // Raw 24h admin token in ?token= query is rejected
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/vault/file?path=docs%2Fhello.txt&token=$token").status
            )

            val moveResp = client.post("/api/v1/vault/move") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(VaultMoveRequest("docs/hello.txt", "docs/ola.txt")))
            }
            assertEquals(HttpStatusCode.OK, moveResp.status)

            // Lock blocks file download cleanly with 423
            val lockResp = client.post("/api/v1/vault/lock") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            assertEquals(HttpStatusCode.OK, lockResp.status)
            assertFalse(json.decodeFromString<VaultStatusDto>(lockResp.bodyAsText()).unlocked)

            val lockedRead = client.get("/api/v1/vault/file?path=docs%2Fola.txt") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            assertEquals(HttpStatusCode.Locked, lockedRead.status)

            // WebDAV OPTIONS works
            val davOpt = client.request("/dav") { method = HttpMethod("OPTIONS") }
            assertEquals(HttpStatusCode.OK, davOpt.status)
            assertEquals("1, 2", davOpt.headers["DAV"])

            // Cleanup delete works even when locked
            val delResp = client.delete("/api/v1/vault/item?path=docs%2Fola.txt") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            assertEquals(HttpStatusCode.NoContent, delResp.status)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun httpPortGateBlocksSensitiveRoutesOverPlaintextHttp() = testApplication {
        // Ktor testApplication default localPort is 80
        val deps = FakeServerDeps(httpPortForGate = 80)
        application { configureCelpointModule(deps) }

        assertEquals(HttpStatusCode.OK, client.get("/health").status)
        assertEquals(HttpStatusCode.OK, client.get("/ca.crt").status)
        assertEquals(
            HttpStatusCode.UpgradeRequired,
            client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"password":"test"}""")
            }.status
        )
        assertEquals(
            HttpStatusCode.UpgradeRequired,
            client.request("/dav/") { method = HttpMethod("PROPFIND") }.status
        )
        val noRedirectClient = createClient { followRedirects = false }
        assertEquals(
            HttpStatusCode.MovedPermanently,
            noRedirectClient.get("/api/v1/camera/status").status
        )
        assertEquals(
            HttpStatusCode.UpgradeRequired,
            client.post("/api/v1/camera/start").status
        )
    }

    @Test
    fun cameraRoutesScopedTicketsRangeAndAlertSecretProtectionWork() = testApplication {
        val camDir = Files.createTempDirectory("celpoint-srv-cam").toFile()
        try {
            val deps = FakeServerDeps(cameraDir = camDir)
            application { configureCelpointModule(deps) }

            val setupResp = client.post("/api/v1/auth/setup") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(AuthCredentialsRequest("MinhaSenhaForte1")))
            }
            val token = json.decodeFromString<AuthTokenResponse>(setupResp.bodyAsText()).token

            // Arm + Mask update
            val armResp = client.put("/api/v1/camera/arm") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CameraArmUpdateRequest(CameraArmMode.ARMED)))
            }
            assertEquals(HttpStatusCode.OK, armResp.status)
            assertTrue(json.decodeFromString<CameraStatusSnapshot>(armResp.bodyAsText()).armed)

            val badMask = client.put("/api/v1/camera/mask") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CameraMaskUpdateRequest("invalida")))
            }
            assertEquals(HttpStatusCode.BadRequest, badMask.status)

            // Snapshot via scoped ticket camera:live
            val liveTicketResp = client.post("/api/v1/auth/ticket") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"scope":"camera:live"}""")
            }
            val liveTicket = json.decodeFromString<TestTicketResponse>(liveTicketResp.bodyAsText()).ticket
            val snapResp = client.get("/api/v1/camera/snapshot?ticket=$liveTicket")
            assertEquals(HttpStatusCode.OK, snapResp.status)
            assertEquals("nosniff", snapResp.headers["X-Content-Type-Options"])

            // Media Range 206 via scoped ticket camera:clip/ev_test.mp4
            val clipTicketResp = client.post("/api/v1/auth/ticket") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"scope":"camera:clip/ev_test.mp4"}""")
            }
            val clipTicket = json.decodeFromString<TestTicketResponse>(clipTicketResp.bodyAsText()).ticket
            val clipRangeResp = client.get("/api/v1/camera/media/clip/ev_test.mp4?ticket=$clipTicket") {
                header(HttpHeaders.Range, "bytes=2-5")
            }
            assertEquals(HttpStatusCode.PartialContent, clipRangeResp.status)
            assertEquals("2345", clipRangeResp.bodyAsText())

            // Alert config sanitizes secrets on GET and preserves existing secrets on blank PUT
            val putAlerts = client.put("/api/v1/camera/alerts/config") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(
                    json.encodeToString(
                        AlertChannelConfig(
                            telegramEnabled = true,
                            telegramBotToken = "123456:secretoTelegramSuperToken",
                            telegramChatId = "999"
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.OK, putAlerts.status)
            val pub1 = json.decodeFromString<AlertChannelConfigPublic>(putAlerts.bodyAsText())
            assertTrue(pub1.hasTelegramBotToken)
            assertFalse(putAlerts.bodyAsText().contains("secretoTelegramSuperToken"))

            val putAlertsBlankSecret = client.put("/api/v1/camera/alerts/config") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(
                    json.encodeToString(
                        AlertChannelConfig(
                            telegramEnabled = true,
                            telegramBotToken = "",
                            telegramChatId = "888"
                        )
                    )
                )
            }
            val pub2 = json.decodeFromString<AlertChannelConfigPublic>(putAlertsBlankSecret.bodyAsText())
            assertTrue(pub2.hasTelegramBotToken)
            assertEquals("888", pub2.telegramChatId)

            // RTSP credentials + rotate + JSON malformado -> 400 + scope traversal rejeitado
            val credResp = client.post("/api/v1/camera/rtsp/credentials") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            assertEquals(HttpStatusCode.OK, credResp.status)
            assertEquals("no-store", credResp.headers[HttpHeaders.CacheControl])
            assertTrue(credResp.bodyAsText().contains("senha-atual-rtsp"))

            val malformedJson = client.put("/api/v1/camera/arm") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"armMode":"MODO_INVALIDO"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, malformedJson.status)

            val badFileTicket = client.post("/api/v1/auth/ticket") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"scope":"file:../segredo"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badFileTicket.status)
        } finally {
            camDir.deleteRecursively()
        }
    }

    @Test
    fun restrictedPresenceWebhookTokenWorksOnlyOnWebhookEndpoint() = testApplication {
        val camDir = Files.createTempDirectory("celpoint-srv-presence").toFile()
        try {
            val deps = FakeServerDeps(cameraDir = camDir)
            application { configureCelpointModule(deps) }

            val setupResp = client.post("/api/v1/auth/setup") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(AuthCredentialsRequest("MinhaSenhaForte1")))
            }
            val adminToken = json.decodeFromString<AuthTokenResponse>(setupResp.bodyAsText()).token

            // Token dedicado via endpoint dedicado
            val whTokenResp = client.post("/api/v1/camera/presence/webhook-token") {
                header(HttpHeaders.Authorization, "Bearer $adminToken")
            }
            assertEquals(HttpStatusCode.OK, whTokenResp.status)
            assertEquals("no-store", whTokenResp.headers[HttpHeaders.CacheControl])
            val whTokenDto = json.decodeFromString<TestTicketResponse>(whTokenResp.bodyAsText())
            assertEquals(365L * 86_400L, whTokenDto.expiresInSeconds)
            val whToken = whTokenDto.ticket

            // Também emitido via /api/v1/auth/ticket com scope=presence:webhook
            val whTicketResp = client.post("/api/v1/auth/ticket") {
                header(HttpHeaders.Authorization, "Bearer $adminToken")
                contentType(ContentType.Application.Json)
                setBody("""{"scope":"presence:webhook"}""")
            }
            assertEquals(HttpStatusCode.OK, whTicketResp.status)
            assertEquals("no-store", whTicketResp.headers[HttpHeaders.CacheControl])
            val whTicket = json.decodeFromString<TestTicketResponse>(whTicketResp.bodyAsText()).ticket

            // Ambos funcionam no webhook e retornam resposta mínima (sem vazar CameraStatusSnapshot)
            for (tok in listOf(whToken, whTicket)) {
                val okResp = client.post("/api/v1/camera/presence/webhook") {
                    header(HttpHeaders.Authorization, "Bearer $tok")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PresenceWebhookRequest("Tasker", true)))
                }
                assertEquals(HttpStatusCode.OK, okResp.status)
                val bodyText = okResp.bodyAsText()
                val dto = json.decodeFromString<PresenceWebhookResponse>(bodyText)
                assertTrue(dto.ok)
                assertFalse(dto.armed)
                assertFalse(bodyText.contains("rtspUrl"))
                assertFalse(bodyText.contains("activeStoragePath"))
                assertEquals("Tasker", (deps.cameraController as FakeCameraController).lastWebhookRequest?.deviceName)
            }

            // deviceName vazio ou > 64 chars -> 400 Bad Request
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post("/api/v1/camera/presence/webhook") {
                    header(HttpHeaders.Authorization, "Bearer $whToken")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PresenceWebhookRequest("   ", false)))
                }.status
            )

            // Query param ?ticket= deve ser rejeitado no webhook
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.post("/api/v1/camera/presence/webhook?ticket=$whToken") {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PresenceWebhookRequest("Tasker", false)))
                }.status
            )

            // Logout admin NAO invalida o token de webhook de 365 dias
            assertEquals(
                HttpStatusCode.NoContent,
                client.post("/api/v1/auth/logout") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                }.status
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/system/telemetry") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                }.status
            )
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/v1/camera/presence/webhook") {
                    header(HttpHeaders.Authorization, "Bearer $whToken")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PresenceWebhookRequest("Tasker", false)))
                }.status
            )

            // Novo login admin para testar revogação dedicada do webhook e isolamento de rotas
            val login2 = client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(AuthCredentialsRequest("MinhaSenhaForte1")))
            }
            val adminToken2 = json.decodeFromString<AuthTokenResponse>(login2.bodyAsText()).token

            // Token restrito NAO pode acessar rotas administrativas ou sensíveis
            for (path in listOf(
                "/api/v1/system/telemetry",
                "/api/v1/camera/config",
                "/api/v1/vault/status",
                "/api/v1/camera/snapshot"
            )) {
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get(path) {
                        header(HttpHeaders.Authorization, "Bearer $whToken")
                    }.status
                )
            }
            for (path in listOf(
                "/api/v1/camera/rtsp/credentials",
                "/api/v1/camera/presence/webhook-token",
                "/api/v1/auth/logout"
            )) {
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.post(path) {
                        header(HttpHeaders.Authorization, "Bearer $whToken")
                    }.status
                )
            }
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.post("/api/v1/auth/ticket") {
                    header(HttpHeaders.Authorization, "Bearer $whToken")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope":"camera:live"}""")
                }.status
            )

            // Revogação dedicada invalida webhook token mantendo adminToken2 válido
            assertEquals(
                HttpStatusCode.NoContent,
                client.post("/api/v1/camera/presence/webhook-token/revoke") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken2")
                }.status
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.post("/api/v1/camera/presence/webhook") {
                    header(HttpHeaders.Authorization, "Bearer $whToken")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PresenceWebhookRequest("Tasker", true)))
                }.status
            )
            assertEquals(
                HttpStatusCode.OK,
                client.get("/api/v1/system/telemetry") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken2")
                }.status
            )

            // Ticket camera:live NAO pode acionar webhook
            val liveTicketResp = client.post("/api/v1/auth/ticket") {
                header(HttpHeaders.Authorization, "Bearer $adminToken2")
                contentType(ContentType.Application.Json)
                setBody("""{"scope":"camera:live"}""")
            }
            val liveTicket = json.decodeFromString<TestTicketResponse>(liveTicketResp.bodyAsText()).ticket
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.post("/api/v1/camera/presence/webhook") {
                    header(HttpHeaders.Authorization, "Bearer $liveTicket")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PresenceWebhookRequest("Live", true)))
                }.status
            )
        } finally {
            camDir.deleteRecursively()
        }
    }

    @Test
    fun mediaTicketsRespectVideoTtlRejectTmpAndEnforceExactScopeOnQueryTicket() = testApplication {
        val vaultDir = Files.createTempDirectory("celpoint-srv-tickets-vault").toFile()
        val camDir = Files.createTempDirectory("celpoint-srv-tickets").toFile()
        try {
            val deps = FakeServerDeps(vaultDir = vaultDir, cameraDir = camDir)
            application { configureCelpointModule(deps) }

            val setupResp = client.post("/api/v1/auth/setup") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(AuthCredentialsRequest("MinhaSenhaForte1")))
            }
            val adminToken = json.decodeFromString<AuthTokenResponse>(setupResp.bodyAsText()).token

            // Vídeo (clip/timelapse) -> 900s; live/snapshot/ws -> 60s
            for (scope in listOf("camera:clip/ev_test.mp4", "camera:timelapse/tl_1.mp4")) {
                val resp = client.post("/api/v1/auth/ticket") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope":"$scope"}""")
                }
                assertEquals(HttpStatusCode.OK, resp.status)
                assertEquals(900L, json.decodeFromString<TestTicketResponse>(resp.bodyAsText()).expiresInSeconds)
            }
            for (scope in listOf("camera:live", "camera:snapshot/s1.jpg", "ws")) {
                val resp = client.post("/api/v1/auth/ticket") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope":"$scope"}""")
                }
                assertEquals(HttpStatusCode.OK, resp.status)
                assertEquals(60L, json.decodeFromString<TestTicketResponse>(resp.bodyAsText()).expiresInSeconds)
            }

            // Requisição sem autenticação para .tmp deve retornar 401 antes de validar nome (não vaza 400)
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/camera/media/clip/test.mp4.tmp").status
            )

            // Escopo .tmp rejeitado na emissão de ticket e nos endpoints autenticados GET/DELETE de mídia
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post("/api/v1/auth/ticket") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope":"camera:clip/open.mp4.tmp"}""")
                }.status
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.get("/api/v1/camera/media/clip/test.mp4.tmp") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                }.status
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.delete("/api/v1/camera/media/clip/test.mp4.tmp") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                }.status
            )

            // Token SCOPE_ADMIN NÃO pode ser passado como query parameter ?ticket=
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/camera/snapshot?ticket=$adminToken").status
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/camera/media/clip/ev_test.mp4?ticket=$adminToken").status
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/vault/file?path=docs/a.txt&ticket=$adminToken").status
            )
        } finally {
            vaultDir.deleteRecursively()
            camDir.deleteRecursively()
        }
    }
}
