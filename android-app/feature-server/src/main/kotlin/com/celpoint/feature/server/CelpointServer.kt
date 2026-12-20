package com.celpoint.feature.server

import com.celpoint.core.common.model.AlertChannelConfig
import com.celpoint.core.common.model.AlertTestRequest
import com.celpoint.core.common.model.ApiErrorResponse
import com.celpoint.core.common.model.AuthCredentialsRequest
import com.celpoint.core.common.model.AuthStatusResponse
import com.celpoint.core.common.model.AuthTokenResponse
import com.celpoint.core.common.model.CameraArmUpdateRequest
import com.celpoint.core.common.model.CameraConfig
import com.celpoint.core.common.model.CameraEventRecord
import com.celpoint.core.common.model.CameraMaskUpdateRequest
import com.celpoint.core.common.model.ChargePolicyConfig
import com.celpoint.core.common.model.LogEntry
import com.celpoint.core.common.model.PresenceWebhookRequest
import com.celpoint.core.common.model.PresenceWebhookResponse
import com.celpoint.core.common.model.RootStatus
import com.celpoint.core.common.model.SystemTelemetrySnapshot
import com.celpoint.core.common.model.VaultListResponse
import com.celpoint.core.common.model.VaultMkdirRequest
import com.celpoint.core.common.model.VaultMoveRequest
import com.celpoint.core.common.model.VaultQuotaUpdateRequest
import com.celpoint.core.common.model.VaultUnlockRequest
import com.celpoint.core.common.validation.ChargePolicyValidator
import com.celpoint.core.security.AuthOutcome
import com.celpoint.core.security.TlsMaterials
import com.celpoint.core.security.TokenManager
import com.celpoint.core.security.VaultLockedException
import com.celpoint.feature.camera.CameraFeatureController
import com.celpoint.feature.vault.VaultConflictException
import com.celpoint.feature.vault.VaultHttpResponder
import com.celpoint.feature.vault.VaultInvalidPathException
import com.celpoint.feature.vault.VaultMethodNotAllowedException
import com.celpoint.feature.vault.VaultNotFoundException
import com.celpoint.feature.vault.VaultPreconditionFailedException
import com.celpoint.feature.vault.VaultQuotaExceededException
import com.celpoint.feature.vault.VaultRepository
import com.celpoint.feature.vault.WebDavHandler
import com.celpoint.feature.vault.mountWebDav
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.serverConfig
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import kotlinx.serialization.SerializationException
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

fun interface StaticAssetProvider {
    fun load(path: String): Pair<ByteArray, String>?
}

interface CelpointServerDeps {
    fun getTelemetry(): SystemTelemetrySnapshot
    val telemetryFlow: StateFlow<SystemTelemetrySnapshot?>? get() = null
    fun updateChargePolicy(policy: ChargePolicyConfig): ChargePolicyConfig
    fun probeRoot(): RootStatus
    fun getRecentLogs(limit: Int): List<LogEntry>
    val logFlow: Flow<LogEntry>
    fun caCertPem(): String
    fun isPasswordInitialized(): Boolean
    fun setupMasterPassword(password: String): Boolean
    fun verifyMasterPassword(password: String): Boolean
    fun loginWithRateLimit(password: String, clientIp: String): AuthOutcome =
        if (!isPasswordInitialized()) AuthOutcome.NOT_INITIALIZED
        else if (verifyMasterPassword(password)) AuthOutcome.SUCCESS
        else AuthOutcome.INVALID_PASSWORD
    fun unlockVaultWithRateLimit(password: String, clientIp: String): AuthOutcome =
        if (unlockVault(password)) AuthOutcome.SUCCESS else AuthOutcome.INVALID_PASSWORD
    val tokenManager: TokenManager
    val staticAssetProvider: StaticAssetProvider
    val vaultRepository: VaultRepository? get() = null
    val webDavHandler: WebDavHandler? get() = null
    val cameraController: CameraFeatureController? get() = null
    val cameraEventFlow: Flow<CameraEventRecord>? get() = null
    fun unlockVault(password: String): Boolean = false
    fun lockVault() {}
    val httpPortForGate: Int? get() = null
    val httpsPortForGate: Int get() = 8443
    val onInternalError: ((Throwable) -> Unit)? get() = null
}

@Serializable
private data class HealthResponse(val status: String, val service: String)

@Serializable
private data class TicketRequest(val scope: String)

@Serializable
private data class TicketResponse(val ticket: String, val expiresInSeconds: Long)

@Serializable
private data class TelemetryWsEnvelope(val type: String, val data: SystemTelemetrySnapshot)

@Serializable
private data class LogWsEnvelope(val type: String, val data: LogEntry)

@Serializable
private data class CameraEventWsEnvelope(val type: String, val data: CameraEventRecord)

private val CAMERA_MEDIA_SCOPE_REGEX =
    Regex("""^camera:(clip|timelapse|snapshot)/[A-Za-z0-9][A-Za-z0-9._-]{0,127}$""")

private const val WEBHOOK_RATE_LIMIT_MAX = 30
private const val WEBHOOK_RATE_LIMIT_WINDOW_MS = 60_000L
private const val WEBHOOK_RATE_LIMIT_MAX_IPS = 64
private const val WEBHOOK_MAX_DEVICE_NAME_LEN = 64

private class SlidingWindowRateLimiter(
    private val maxRequests: Int,
    private val windowMs: Long,
    private val maxIps: Int,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val buckets = object : LinkedHashMap<String, ArrayDeque<Long>>(maxIps, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArrayDeque<Long>>?): Boolean =
            size > maxIps
    }

    @Synchronized
    fun allow(key: String): Boolean {
        val now = nowMs()
        val dq = buckets.getOrPut(key) { ArrayDeque() }
        while (dq.isNotEmpty() && now - dq.first() >= windowMs) {
            dq.removeFirst()
        }
        if (dq.size >= maxRequests) return false
        dq.addLast(now)
        return true
    }
}

private val sharedJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

fun Application.configureCelpointModule(deps: CelpointServerDeps) {
    val webhookRateLimiter = SlidingWindowRateLimiter(
        maxRequests = WEBHOOK_RATE_LIMIT_MAX,
        windowMs = WEBHOOK_RATE_LIMIT_WINDOW_MS,
        maxIps = WEBHOOK_RATE_LIMIT_MAX_IPS
    )

    install(ContentNegotiation) {
        json(sharedJson)
    }

    install(WebSockets) {
        pingPeriodMillis = 15_000L
        timeoutMillis = 30_000L
        maxFrameSize = 65_536L
        masking = false
    }

    install(StatusPages) {
        exception<BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ApiErrorResponse("Requisicao JSON invalida ou campos malformados."))
        }
        exception<SerializationException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ApiErrorResponse("Formato JSON ou valor de campo invalido."))
        }
        exception<IllegalArgumentException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(cause.message ?: "Parametro invalido."))
        }
        exception<Throwable> { call, cause ->
            deps.onInternalError?.invoke(cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ApiErrorResponse("Erro interno no servidor.")
            )
        }
    }

    // P0-1: Strict HTTP-port gate — plaintext HTTP may ONLY serve /health and /ca.crt
    val gatePort = deps.httpPortForGate
    if (gatePort != null) {
        intercept(ApplicationCallPipeline.Plugins) {
            if (call.request.local.localPort == gatePort) {
                val path = call.request.path()
                val method = call.request.httpMethod
                val allowedPublic = (method == HttpMethod.Get || method == HttpMethod.Head) &&
                    (path == "/health" || path == "/ca.crt")
                if (!allowedPublic) {
                    if (method == HttpMethod.Get || method == HttpMethod.Head) {
                        val hostOnly = call.request.header(HttpHeaders.Host)?.substringBefore(':') ?: "celpoint.local"
                        call.respondRedirect(
                            url = "https://$hostOnly:${deps.httpsPortForGate}${call.request.uri}",
                            permanent = true
                        )
                    } else {
                        call.respond(
                            HttpStatusCode.UpgradeRequired,
                            ApiErrorResponse("Conexao segura HTTPS obrigatoria na porta ${deps.httpsPortForGate}.")
                        )
                    }
                    finish()
                    return@intercept
                }
            }
        }
    }

    routing {
        get("/health") {
            call.respond(HealthResponse(status = "ok", service = "celpoint"))
        }

        get("/ca.crt") {
            val pem = deps.caCertPem()
            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(
                    ContentDisposition.Parameters.FileName,
                    "celpoint-ca.crt"
                ).toString()
            )
            call.respondBytes(
                bytes = pem.toByteArray(Charsets.UTF_8),
                contentType = ContentType("application", "x-x509-ca-cert")
            )
        }

        get("/api/v1/auth/status") {
            val initialized = deps.isPasswordInitialized()
            val authenticated = call.extractBearerToken()?.let { deps.tokenManager.verify(it) != null } ?: false
            call.respond(AuthStatusResponse(initialized = initialized, authenticated = authenticated))
        }

        post("/api/v1/auth/setup") {
            if (deps.isPasswordInitialized()) {
                call.respond(HttpStatusCode.Conflict, ApiErrorResponse("Senha mestra ja configurada."))
                return@post
            }
            val body = call.receive<AuthCredentialsRequest>()
            if (body.password.length < 8) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiErrorResponse("A senha mestra deve ter pelo menos 8 caracteres.")
                )
                return@post
            }
            if (!deps.setupMasterPassword(body.password)) {
                call.respond(HttpStatusCode.Conflict, ApiErrorResponse("Senha mestra ja configurada."))
                return@post
            }
            val token = deps.tokenManager.issue("admin")
            call.respond(AuthTokenResponse(token = token))
        }

        post("/api/v1/auth/login") {
            val body = call.receive<AuthCredentialsRequest>()
            val clientIp = call.clientIp()
            when (deps.loginWithRateLimit(body.password, clientIp)) {
                AuthOutcome.SUCCESS -> {
                    val token = deps.tokenManager.issue("admin")
                    call.respond(AuthTokenResponse(token = token))
                }
                AuthOutcome.NOT_INITIALIZED -> call.respond(
                    HttpStatusCode.PreconditionFailed,
                    ApiErrorResponse("Senha mestra ainda nao configurada.")
                )
                AuthOutcome.RATE_LIMITED -> call.respond(
                    HttpStatusCode.TooManyRequests,
                    ApiErrorResponse("Muitas tentativas incorretas. Aguarde 30 segundos.")
                )
                AuthOutcome.INVALID_PASSWORD -> call.respond(
                    HttpStatusCode.Unauthorized,
                    ApiErrorResponse("Senha incorreta.")
                )
            }
        }

        post("/api/v1/auth/logout") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            deps.tokenManager.revokeAll()
            call.respond(HttpStatusCode.NoContent)
        }

        post("/api/v1/auth/ticket") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val req = call.receive<TicketRequest>()
            val validFileScope = req.scope.startsWith("file:") &&
                req.scope.length > 5 &&
                !req.scope.contains("..") &&
                req.scope.none { it == '\r' || it == '\n' || it == '\u0000' }
            val validCameraMediaScope = CAMERA_MEDIA_SCOPE_REGEX.matches(req.scope) &&
                !req.scope.endsWith(".tmp", ignoreCase = true)
            val validScope = req.scope == TokenManager.SCOPE_WS ||
                req.scope == TokenManager.SCOPE_CAMERA_LIVE ||
                req.scope == TokenManager.SCOPE_PRESENCE_WEBHOOK ||
                validFileScope ||
                validCameraMediaScope
            if (!validScope) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse("Escopo de ticket invalido."))
                return@post
            }
            val ttl = when {
                req.scope == TokenManager.SCOPE_PRESENCE_WEBHOOK -> 365L * 86_400L
                req.scope.startsWith("camera:clip/") || req.scope.startsWith("camera:timelapse/") -> 900L
                else -> 60L
            }
            val ticket = deps.tokenManager.issueScopedTicket(scope = req.scope, ttlSeconds = ttl)
            if (req.scope == TokenManager.SCOPE_PRESENCE_WEBHOOK) {
                call.response.header(HttpHeaders.CacheControl, "no-store")
            }
            call.respond(TicketResponse(ticket = ticket, expiresInSeconds = ttl))
        }

        get("/api/v1/system/telemetry") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@get
            call.respond(deps.getTelemetry())
        }

        put("/api/v1/system/charge-policy") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@put
            val policy = call.receive<ChargePolicyConfig>()
            val err = ChargePolicyValidator.validate(policy)
            if (err != null) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(err))
                return@put
            }
            val saved = deps.updateChargePolicy(policy)
            call.respond(saved)
        }

        post("/api/v1/system/root-probe") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            call.respond(deps.probeRoot())
        }

        get("/api/v1/system/logs") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 100
            call.respond(deps.getRecentLogs(limit))
        }

        // --- Vault REST APIs (Phase 2) ---
        get("/api/v1/vault/status") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@get
            val repo = deps.vaultRepository ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Cofre nao habilitado."))
                return@get
            }
            call.respond(withContext(Dispatchers.IO) { repo.status() })
        }

        post("/api/v1/vault/unlock") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val body = call.receive<VaultUnlockRequest>()
            val clientIp = call.clientIp()
            when (deps.unlockVaultWithRateLimit(body.password, clientIp)) {
                AuthOutcome.SUCCESS -> {
                    val repo = deps.vaultRepository
                    if (repo != null) {
                        call.respond(withContext(Dispatchers.IO) { repo.status() })
                    } else {
                        call.respond(HttpStatusCode.OK)
                    }
                }
                AuthOutcome.RATE_LIMITED -> call.respond(
                    HttpStatusCode.TooManyRequests,
                    ApiErrorResponse("Muitas tentativas incorretas. Aguarde 30 segundos.")
                )
                else -> call.respond(
                    HttpStatusCode.Unauthorized,
                    ApiErrorResponse("Senha mestra invalida para o cofre.")
                )
            }
        }

        post("/api/v1/vault/lock") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            deps.lockVault()
            val repo = deps.vaultRepository
            if (repo != null) {
                call.respond(withContext(Dispatchers.IO) { repo.status() })
            } else {
                call.respond(HttpStatusCode.OK)
            }
        }

        put("/api/v1/vault/quota") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@put
            val repo = deps.vaultRepository ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Cofre nao habilitado."))
                return@put
            }
            val req = call.receive<VaultQuotaUpdateRequest>()
            try {
                withContext(Dispatchers.IO) { repo.updateQuota(req.quotaBytes) }
                call.respond(withContext(Dispatchers.IO) { repo.status() })
            } catch (ex: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(ex.message ?: "Cota invalida."))
            }
        }

        get("/api/v1/vault/list") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@get
            val repo = deps.vaultRepository ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Cofre nao habilitado."))
                return@get
            }
            val path = call.request.queryParameters["path"] ?: ""
            call.handleVaultErrors {
                val normalized = repo.normalizeRelativePath(path)
                val items = withContext(Dispatchers.IO) { repo.list(normalized) }
                val st = withContext(Dispatchers.IO) { repo.status() }
                call.respond(VaultListResponse(path = normalized, items = items, status = st))
            }
        }

        post("/api/v1/vault/mkdir") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val repo = deps.vaultRepository ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Cofre nao habilitado."))
                return@post
            }
            val req = call.receive<VaultMkdirRequest>()
            call.handleVaultErrors {
                val item = withContext(Dispatchers.IO) { repo.createDirectory(req.path) }
                call.respond(HttpStatusCode.Created, item)
            }
        }

        put("/api/v1/vault/upload") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@put
            val repo = deps.vaultRepository ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Cofre nao habilitado."))
                return@put
            }
            val targetPath = call.request.queryParameters["path"].orEmpty()
            val expectedLen = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
            call.handleVaultErrors {
                val channel = call.receiveChannel()
                val (item, created) = withContext(Dispatchers.IO) {
                    channel.toInputStream().use { stream ->
                        repo.writeFileStream(targetPath, stream, expectedLen)
                    }
                }
                call.respond(if (created) HttpStatusCode.Created else HttpStatusCode.OK, item)
            }
        }

        get("/api/v1/vault/file") {
            val repo = deps.vaultRepository ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Cofre nao habilitado."))
                return@get
            }
            val rawPath = call.request.queryParameters["path"].orEmpty()
            val normalizedPath = try {
                repo.normalizeRelativePath(rawPath)
            } catch (ex: VaultInvalidPathException) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(ex.message ?: "Caminho invalido."))
                return@get
            }
            val requiredScope = TokenManager.fileScope(normalizedPath)
            if (!call.requireAdminOrScopedTicket(deps.tokenManager, requiredScope)) return@get

            val download = call.request.queryParameters["download"] == "1"
            call.handleVaultErrors {
                VaultHttpResponder.streamVaultFile(
                    call = call,
                    repo = repo,
                    relPath = normalizedPath,
                    isHead = false,
                    forceDownload = download
                )
            }
        }

        post("/api/v1/vault/move") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val repo = deps.vaultRepository ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Cofre nao habilitado."))
                return@post
            }
            val req = call.receive<VaultMoveRequest>()
            call.handleVaultErrors {
                val (moved, _) = withContext(Dispatchers.IO) {
                    repo.move(req.srcPath, req.destPath, req.overwrite)
                }
                call.respond(moved)
            }
        }

        delete("/api/v1/vault/item") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@delete
            val repo = deps.vaultRepository ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Cofre nao habilitado."))
                return@delete
            }
            val path = call.request.queryParameters["path"].orEmpty()
            call.handleVaultErrors {
                withContext(Dispatchers.IO) { repo.delete(path) }
                call.respond(HttpStatusCode.NoContent)
            }
        }

        // --- WebDAV RFC 4918 (/dav) ---
        deps.webDavHandler?.let { davHandler ->
            mountWebDav(davHandler)
        }

        // --- Camera Sentinela (Phase 3) ---
        get("/api/v1/camera/status") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@get
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@get
            }
            call.respond(withContext(Dispatchers.IO) { cam.getStatus() })
        }

        get("/api/v1/camera/config") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@get
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@get
            }
            call.respond(withContext(Dispatchers.IO) { cam.getConfig() })
        }

        put("/api/v1/camera/config") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@put
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@put
            }
            val body = call.receive<CameraConfig>()
            try {
                val updated = withContext(Dispatchers.IO) { cam.updateConfig(body) }
                call.respond(updated)
            } catch (ex: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(ex.message ?: "Configuracao invalida."))
            }
        }

        put("/api/v1/camera/mask") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@put
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@put
            }
            val body = call.receive<CameraMaskUpdateRequest>()
            try {
                val updated = withContext(Dispatchers.IO) { cam.updateMask(body.motionMaskSpec) }
                call.respond(updated)
            } catch (ex: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(ex.message ?: "Mascara invalida."))
            }
        }

        put("/api/v1/camera/arm") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@put
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@put
            }
            val body = call.receive<CameraArmUpdateRequest>()
            call.respond(withContext(Dispatchers.IO) { cam.updateArmMode(body.armMode) })
        }

        post("/api/v1/camera/start") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@post
            }
            call.respond(withContext(Dispatchers.IO) { cam.startCamera() })
        }

        post("/api/v1/camera/stop") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@post
            }
            call.respond(withContext(Dispatchers.IO) { cam.stopCamera() })
        }

        post("/api/v1/camera/rtsp/credentials") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@post
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(withContext(Dispatchers.IO) { cam.getRtspCredentials() })
        }

        post("/api/v1/camera/rtsp/rotate-password") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@post
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(withContext(Dispatchers.IO) { cam.rotateRtspPassword() })
        }

        get("/api/v1/camera/snapshot") {
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@get
            }
            if (!call.requireAdminOrScopedTicket(deps.tokenManager, TokenManager.SCOPE_CAMERA_LIVE)) return@get
            val jpeg = withContext(Dispatchers.IO) { cam.latestSnapshotJpeg() }
            if (jpeg == null || jpeg.isEmpty()) {
                call.respond(HttpStatusCode.NotFound, ApiErrorResponse("Nenhum frame capturado ainda."))
                return@get
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondBytes(jpeg, ContentType.Image.JPEG)
        }

        get("/api/v1/camera/events") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@get
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@get
            }
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 100
            call.respond(withContext(Dispatchers.IO) { cam.listEvents(limit) })
        }

        get("/api/v1/camera/media") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@get
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@get
            }
            val kind = call.request.queryParameters["kind"]
            try {
                call.respond(withContext(Dispatchers.IO) { cam.listMedia(kind) })
            } catch (ex: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(ex.message ?: "Tipo invalido."))
            }
        }

        get("/api/v1/camera/media/{kind}/{filename}") {
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@get
            }
            val rawKind = call.parameters["kind"].orEmpty()
            val normKind = when (rawKind.lowercase()) {
                "clip", "clips" -> "clip"
                "timelapse" -> "timelapse"
                "snapshot", "snapshots" -> "snapshot"
                else -> {
                    call.respond(HttpStatusCode.BadRequest, ApiErrorResponse("Tipo de midia invalido."))
                    return@get
                }
            }
            val filename = call.parameters["filename"].orEmpty()
            val requiredScope = TokenManager.cameraMediaScope(normKind, filename)
            if (!call.requireAdminOrScopedTicket(deps.tokenManager, requiredScope)) return@get
            if (filename.trim().endsWith(".tmp", ignoreCase = true)) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse("Arquivo temporario nao acessivel."))
                return@get
            }

            val file = try {
                withContext(Dispatchers.IO) { cam.resolveMediaFile(normKind, filename) }
            } catch (ex: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(ex.message ?: "Nome invalido."))
                return@get
            }
            if (!file.exists() || !file.isFile) {
                call.respond(HttpStatusCode.NotFound, ApiErrorResponse("Midia nao encontrada."))
                return@get
            }

            val contentType = if (normKind == "snapshot") ContentType.Image.JPEG else ContentType.Video.MP4
            val forceDownload = call.request.queryParameters["download"] == "1"
            val totalLen = file.length()
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Content-Security-Policy", "default-src 'none'; sandbox;")
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            if (forceDownload) {
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(
                        ContentDisposition.Parameters.FileName,
                        file.name
                    ).toString()
                )
            }

            val rangeHeader = call.request.header(HttpHeaders.Range)
            if (rangeHeader != null) {
                val range = VaultHttpResponder.parseByteRange(rangeHeader, totalLen)
                if (range == null) {
                    call.response.header(HttpHeaders.ContentRange, "bytes */$totalLen")
                    call.respondText("416 Range Not Satisfiable", status = HttpStatusCode.RequestedRangeNotSatisfiable)
                    return@get
                }
                val (start, end) = range
                call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$totalLen")
                call.response.header(HttpHeaders.ContentLength, (end - start + 1L).toString())
                call.respondOutputStream(contentType, HttpStatusCode.PartialContent) {
                    withContext(Dispatchers.IO) {
                        java.io.RandomAccessFile(file, "r").use { raf ->
                            raf.seek(start)
                            val buf = ByteArray(32 * 1024)
                            var remaining = end - start + 1L
                            while (remaining > 0L) {
                                val read = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                                if (read <= 0) break
                                write(buf, 0, read)
                                remaining -= read
                            }
                        }
                    }
                }
                return@get
            }

            call.response.header(HttpHeaders.ContentLength, totalLen.toString())
            call.respondOutputStream(contentType, HttpStatusCode.OK) {
                withContext(Dispatchers.IO) {
                    file.inputStream().use { input ->
                        input.copyTo(this@respondOutputStream, 32 * 1024)
                    }
                }
            }
        }

        delete("/api/v1/camera/media/{kind}/{filename}") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@delete
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@delete
            }
            val kind = call.parameters["kind"].orEmpty()
            val filename = call.parameters["filename"].orEmpty()
            if (filename.trim().endsWith(".tmp", ignoreCase = true)) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse("Arquivo temporario nao acessivel."))
                return@delete
            }
            try {
                val deleted = withContext(Dispatchers.IO) { cam.deleteMedia(kind, filename) }
                if (!deleted) {
                    call.respond(HttpStatusCode.NotFound, ApiErrorResponse("Midia nao encontrada."))
                } else {
                    call.respond(HttpStatusCode.NoContent)
                }
            } catch (ex: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(ex.message ?: "Parametros invalidos."))
            }
        }

        get("/api/v1/camera/alerts/config") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@get
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@get
            }
            call.respond(withContext(Dispatchers.IO) { cam.getAlertConfigPublic() })
        }

        put("/api/v1/camera/alerts/config") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@put
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@put
            }
            val body = call.receive<AlertChannelConfig>()
            try {
                val updated = withContext(Dispatchers.IO) { cam.updateAlertConfig(body) }
                call.respond(updated)
            } catch (ex: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse(ex.message ?: "Configuracao de alertas invalida."))
            }
        }

        post("/api/v1/camera/alerts/test") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@post
            }
            val body = runCatching { call.receive<AlertTestRequest>() }.getOrDefault(AlertTestRequest())
            call.respond(cam.testAlert(body.channel))
        }

        post("/api/v1/camera/presence/webhook-token") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            val ttl = 365L * 86_400L
            val token = deps.tokenManager.issueScopedTicket(
                scope = TokenManager.SCOPE_PRESENCE_WEBHOOK,
                ttlSeconds = ttl,
                subject = "presence-webhook"
            )
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(TicketResponse(ticket = token, expiresInSeconds = ttl))
        }

        post("/api/v1/camera/presence/webhook-token/revoke") {
            if (!call.requireAdminAuth(deps.tokenManager)) return@post
            deps.tokenManager.revokeWebhookTokens()
            call.respond(HttpStatusCode.NoContent)
        }

        post("/api/v1/camera/presence/webhook") {
            val bearer = call.extractBearerToken()
            if (bearer == null || deps.tokenManager.verify(bearer, TokenManager.SCOPE_PRESENCE_WEBHOOK) == null) {
                call.respond(HttpStatusCode.Unauthorized, ApiErrorResponse("Token ausente ou invalido."))
                return@post
            }
            if (!webhookRateLimiter.allow(call.clientIp())) {
                call.respond(HttpStatusCode.TooManyRequests, ApiErrorResponse("Muitas requisicoes de webhook."))
                return@post
            }
            val cam = deps.cameraController ?: run {
                call.respond(HttpStatusCode.NotImplemented, ApiErrorResponse("Camera Sentinela nao habilitada."))
                return@post
            }
            val body = call.receive<PresenceWebhookRequest>()
            val cleanName = body.deviceName.trim()
            if (cleanName.isEmpty() ||
                cleanName.length > WEBHOOK_MAX_DEVICE_NAME_LEN ||
                cleanName.any { it == '\r' || it == '\n' || it == '\u0000' }
            ) {
                call.respond(HttpStatusCode.BadRequest, ApiErrorResponse("deviceName invalido (1..64 caracteres)."))
                return@post
            }
            call.respond(withContext(Dispatchers.IO) { cam.onPresenceWebhook(body.copy(deviceName = cleanName)) })
        }

        webSocket("/ws/telemetry") {
            val bearer = call.extractBearerToken()
            val ticket = call.request.queryParameters["ticket"]
            val authorized = when {
                bearer != null -> deps.tokenManager.verify(bearer, TokenManager.SCOPE_ADMIN) != null
                ticket != null -> deps.tokenManager.verifyExactScope(ticket, TokenManager.SCOPE_WS) != null
                else -> false
            }
            if (!authorized) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized"))
                return@webSocket
            }

            val logCollector = launch {
                deps.logFlow.collect { entry ->
                    val payload = sharedJson.encodeToString(LogWsEnvelope("log", entry))
                    send(Frame.Text(payload))
                }
            }

            val telemetryLoop = launch {
                val flow = deps.telemetryFlow
                if (flow != null) {
                    flow.filterNotNull().collect { snapshot ->
                        val payload = sharedJson.encodeToString(TelemetryWsEnvelope("telemetry", snapshot))
                        send(Frame.Text(payload))
                    }
                } else {
                    while (isActive) {
                        val snapshot = deps.getTelemetry()
                        val payload = sharedJson.encodeToString(TelemetryWsEnvelope("telemetry", snapshot))
                        send(Frame.Text(payload))
                        delay(2_000L)
                    }
                }
            }

            val cameraEventCollector = deps.cameraEventFlow?.let { flow ->
                launch {
                    flow.collect { ev ->
                        val payload = sharedJson.encodeToString(CameraEventWsEnvelope("camera_event", ev))
                        send(Frame.Text(payload))
                    }
                }
            }

            try {
                for (frame in incoming) {
                    if (frame is Frame.Close) break
                }
            } finally {
                cameraEventCollector?.cancel()
                telemetryLoop.cancel()
                logCollector.cancel()
            }
        }

        get("/{...}") {
            val path = call.request.path()
            if (path.startsWith("/api/") || path.startsWith("/ws/") || path == "/dav" || path.startsWith("/dav/")) {
                call.respond(HttpStatusCode.NotFound, ApiErrorResponse("Endpoint nao encontrado."))
                return@get
            }
            val normalized = path.trimStart('/').ifEmpty { "index.html" }
            val asset = deps.staticAssetProvider.load(normalized)
                ?: deps.staticAssetProvider.load("index.html")
            if (asset != null) {
                val ct = runCatching { ContentType.parse(asset.second) }.getOrDefault(ContentType.Application.OctetStream)
                call.respondBytes(asset.first, ct)
            } else {
                call.respond(HttpStatusCode.NotFound, ApiErrorResponse("Dashboard web nao encontrado."))
            }
        }
    }
}

private fun ApplicationCall.clientIp(): String =
    runCatching { request.origin.remoteHost }.getOrNull().orEmpty().ifBlank { "unknown" }

private fun ApplicationCall.extractBearerToken(): String? {
    val authHeader = request.header(HttpHeaders.Authorization) ?: return null
    if (!authHeader.startsWith("Bearer ", ignoreCase = true)) return null
    return authHeader.substring(7).trim().ifEmpty { null }
}

private suspend fun ApplicationCall.requireAdminAuth(tokenManager: TokenManager): Boolean {
    val token = extractBearerToken()
    if (token == null || tokenManager.verify(token, TokenManager.SCOPE_ADMIN) == null) {
        respond(HttpStatusCode.Unauthorized, ApiErrorResponse("Token ausente ou invalido."))
        return false
    }
    return true
}

private suspend fun ApplicationCall.requireAdminOrScopedTicket(
    tokenManager: TokenManager,
    requiredScope: String
): Boolean {
    val bearer = extractBearerToken()
    if (bearer != null && tokenManager.verify(bearer, TokenManager.SCOPE_ADMIN) != null) {
        return true
    }
    val ticket = request.queryParameters["ticket"]?.trim()?.ifEmpty { null }
    if (ticket != null && tokenManager.verifyExactScope(ticket, requiredScope) != null) {
        return true
    }
    respond(HttpStatusCode.Unauthorized, ApiErrorResponse("Token ou ticket ausente/invalido."))
    return false
}

private suspend inline fun ApplicationCall.handleVaultErrors(block: () -> Unit) {
    try {
        block()
    } catch (ex: VaultLockedException) {
        respond(HttpStatusCode.Locked, ApiErrorResponse(ex.message ?: "Cofre trancado."))
    } catch (ex: VaultPreconditionFailedException) {
        respond(HttpStatusCode.PreconditionFailed, ApiErrorResponse(ex.message ?: "Pre-condicao falhou."))
    } catch (ex: VaultQuotaExceededException) {
        respond(HttpStatusCode.InsufficientStorage, ApiErrorResponse(ex.message ?: "Cota excedida."))
    } catch (ex: VaultNotFoundException) {
        respond(HttpStatusCode.NotFound, ApiErrorResponse(ex.message ?: "Nao encontrado."))
    } catch (ex: VaultConflictException) {
        respond(HttpStatusCode.Conflict, ApiErrorResponse(ex.message ?: "Conflito."))
    } catch (ex: VaultMethodNotAllowedException) {
        respond(HttpStatusCode.MethodNotAllowed, ApiErrorResponse(ex.message ?: "Operacao nao permitida."))
    } catch (ex: VaultInvalidPathException) {
        respond(HttpStatusCode.BadRequest, ApiErrorResponse(ex.message ?: "Caminho invalido."))
    }
}

class CelpointEmbeddedServer(
    private val deps: CelpointServerDeps,
    private val tlsMaterials: TlsMaterials,
    private val httpPort: Int = 8080,
    private val httpsPort: Int = 8443
) {
    private var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

    fun start() {
        if (server != null) return
        val passChars = tlsMaterials.storePassword.toCharArray()
        val gatedDeps = object : CelpointServerDeps by deps {
            override val httpPortForGate: Int = httpPort
            override val httpsPortForGate: Int = httpsPort
        }
        val created = embeddedServer(
            factory = Netty,
            rootConfig = serverConfig {
                module {
                    configureCelpointModule(gatedDeps)
                }
            },
            configure = {
                connectionGroupSize = 1
                workerGroupSize = 2
                callGroupSize = 2
                requestReadTimeoutSeconds = 30
                responseWriteTimeoutSeconds = 120
                tcpKeepAlive = true

                connector {
                    host = "0.0.0.0"
                    port = httpPort
                }
                sslConnector(
                    keyStore = tlsMaterials.serverKeyStore,
                    keyAlias = tlsMaterials.serverAlias,
                    keyStorePassword = { passChars },
                    privateKeyPassword = { passChars }
                ) {
                    host = "0.0.0.0"
                    port = httpsPort
                }
            }
        )
        created.start(wait = false)
        server = created
    }

    fun stop() {
        server?.stop(gracePeriodMillis = 500L, timeoutMillis = 2_000L)
        server = null
    }
}
