package com.celpoint.app.camera

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import com.celpoint.app.config.AndroidConfigStore
import com.celpoint.core.common.event.CelpointEvent
import com.celpoint.core.common.event.CelpointEventBus
import com.celpoint.core.common.logging.RingBufferLogger
import com.celpoint.core.common.model.AlertChannelConfig
import com.celpoint.core.common.model.AlertChannelConfigPublic
import com.celpoint.core.common.model.AlertTestResult
import com.celpoint.core.common.model.CameraArmMode
import com.celpoint.core.common.model.CameraConfig
import com.celpoint.core.common.model.CameraEventRecord
import com.celpoint.core.common.model.CameraMediaItem
import com.celpoint.core.common.model.CameraStatusSnapshot
import com.celpoint.core.common.model.PresenceWebhookRequest
import com.celpoint.core.common.model.PresenceWebhookResponse
import com.celpoint.core.common.model.RtspCredentialsResponse
import com.celpoint.core.common.model.ThermalLevel
import com.celpoint.core.root.CommandExecutor
import com.celpoint.feature.camera.AlertDispatcher
import com.celpoint.feature.camera.CameraFeatureController
import com.celpoint.feature.camera.CameraMediaRepository
import com.celpoint.feature.camera.MotionMask
import com.celpoint.feature.camera.PresenceEvaluator
import com.celpoint.feature.camera.RtspTcpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Controlador principal da Fase 3 em `:app`:
 * - Mascara senha RTSP no `/status` e entrega credenciais completas apenas sob demanda
 * - Executa I/O de presença e tamper fora de locks `@Synchronized` / Main Thread
 * - Valida elevação FGS de câmera (Android 14/15) e disponibilidade real do cartão MicroSD
 */
class AndroidCameraController(
    private val context: Context,
    lifecycleOwner: LifecycleOwner,
    private val configStore: AndroidConfigStore,
    private val commandExecutor: CommandExecutor,
    private val eventBus: CelpointEventBus,
    private val logger: RingBufferLogger,
    private val scope: CoroutineScope,
    private val getLanIp: () -> String,
    private val onRequestFgsCameraElevation: () -> Boolean
) : CameraFeatureController {

    @Volatile
    private var config: CameraConfig = configStore.getCameraConfig()

    private val mediaRepo = CameraMediaRepository(resolveStorageRoot(config.storageMode))
    private val presenceEvaluator = PresenceEvaluator(
        monotonicMs = { android.os.SystemClock.elapsedRealtime() },
        initialWebhookStates = configStore.getPresenceWebhookStates(),
        onWebhookStatesChanged = { states -> configStore.savePresenceWebhookStates(states) }
    )
    private val presenceScanner = LanPresenceScanner(commandExecutor)
    private val alertDispatcher = AlertDispatcher()
    private val tflite = TfliteObjectDetector(context)
    private val tamperSeq = AtomicLong(0L)

    @Volatile
    private var rtspServer = createRtspServer(config.rtspPort)

    private data class PendingAlert(
        val eventType: String,
        val title: String,
        val message: String,
        val jpeg: ByteArray?
    )

    private val urgentAlertQueue = Channel<PendingAlert>(
        capacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val alertQueue = Channel<PendingAlert>(
        capacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    @Volatile
    private var isShutDown: Boolean = false

    @Volatile
    private var lastArmedState: Boolean? = null

    @Volatile
    private var lastThermalLevel: ThermalLevel = ThermalLevel.NORMAL

    @Volatile
    private var lastCameraError: String? = null

    private val _cameraEvents = MutableSharedFlow<CameraEventRecord>(extraBufferCapacity = 32)
    val cameraEventFlow: SharedFlow<CameraEventRecord> = _cameraEvents.asSharedFlow()

    private val sensorMonitor = AndroidSensorMonitor(
        context = context,
        getTamperSensitivityG = { config.tamperSensitivityG },
        getLowLightLuxThreshold = { config.lowLightLuxThreshold },
        onTamper = { deltaG -> handleTamper(deltaG) },
        onLowLightChanged = { lowLight, lux ->
            engine.updateLowLight(lowLight)
            eventBus.emit(CelpointEvent.LowLightStateChanged(lowLight, lux))
            logger.info("Camera", "Modo noturno por exposicao=${if (lowLight) "ATIVO" else "INATIVO"} (${lux.toInt()} lux).")
        }
    )

    private val engine: AndroidCameraEngine = AndroidCameraEngine(
        context = context,
        lifecycleOwner = lifecycleOwner,
        mediaRepo = mediaRepo,
        rtspServerProvider = { rtspServer },
        tflite = tflite,
        onEventReady = { event, jpeg ->
            _cameraEvents.tryEmit(event)
            eventBus.emit(
                CelpointEvent.CameraEventDetected(
                    eventId = event.id,
                    eventType = event.type,
                    labels = event.detectedLabels,
                    summary = event.summary
                )
            )
            logger.info("Camera", "Evento ${event.type}: ${event.summary}")
            dispatchAsyncAlert(event.type, "Celpoint: ${event.type}", event.summary, jpeg)
        },
        onEventUpdated = { updatedEvent ->
            _cameraEvents.tryEmit(updatedEvent)
            logger.info(
                "Camera",
                "Clipe finalizado (${updatedEvent.clipFilename}, ${updatedEvent.durationSec}s) para evento ${updatedEvent.id}."
            )
        },
        onLog = { level, msg ->
            when (level) {
                "ERROR" -> {
                    lastCameraError = msg
                    logger.error("Camera", msg)
                }
                "WARN" -> logger.warn("Camera", msg)
                else -> logger.info("Camera", msg)
            }
        }
    )

    init {
        scope.launch(Dispatchers.IO) {
            while (true) {
                // Prioriza alertas urgentes (TAMPER / SYSTEM) antes de eventos comuns
                val next = urgentAlertQueue.tryReceive().getOrNull() ?: select<PendingAlert?> {
                    urgentAlertQueue.onReceiveCatching { it.getOrNull() }
                    alertQueue.onReceiveCatching { it.getOrNull() }
                }
                if (next == null) {
                    if (urgentAlertQueue.isClosedForReceive && alertQueue.isClosedForReceive) break
                    continue
                }
                try {
                    val alertCfg = configStore.getAlertConfig()
                    val cooldown = config.alertCooldownSec
                    val res = alertDispatcher.dispatchEventAlert(
                        config = alertCfg,
                        cooldownSec = cooldown,
                        eventType = next.eventType,
                        title = next.title,
                        message = next.message,
                        snapshotJpeg = next.jpeg
                    )
                    if (!res.ok) {
                        logger.warn("Alertas", "Falha parcial ao enviar alerta: ${res.channelResults}")
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    logger.warn("Alertas", "Erro ao despachar alerta: ${err.message}")
                }
            }
        }
    }

    fun initialize() {
        tflite.initializeIfNeeded()
    }

    private fun createRtspServer(port: Int): RtspTcpServer = RtspTcpServer(
        port = port,
        username = "celpoint",
        passwordProvider = { configStore.getOrCreateRtspPassword() },
        onLog = { msg -> logger.info("RTSP", msg) }
    )

    fun startIfEnabled() {
        if (isShutDown) return
        if (config.enabled && !engine.active) {
            startCameraInternal(notifyOnElevationFailure = true)
        }
    }

    fun shutdown() {
        synchronized(this) {
            isShutDown = true
            urgentAlertQueue.close()
            alertQueue.close()
            sensorMonitor.stop()
            rtspServer.stop()
        }
        engine.release()
        tflite.close()
    }

    fun onThermalLevelUpdated(level: ThermalLevel) {
        lastThermalLevel = level
        engine.updateThermal(level)
    }

    fun pollPresence() {
        val cfg = config
        if (cfg.armMode == CameraArmMode.AUTO_PRESENCE && cfg.presenceDevices.any { it.enabled }) {
            // Rede / ping roda fora de locks sincronizados
            val matched = presenceScanner.scanPresentDevices(cfg.presenceDevices)
            presenceEvaluator.updateLanScan(matched, cfg.presenceDevices)
        } else {
            presenceEvaluator.clearLanMatches()
        }
        applyEvaluatedPresence(cfg)
    }

    private fun applyEvaluatedPresence(cfg: CameraConfig) {
        val presence = presenceEvaluator.evaluate(cfg.armMode, cfg.presenceDevices, cfg.presenceGraceSec)
        if (lastArmedState != presence.armed) {
            lastArmedState = presence.armed
            eventBus.emit(CelpointEvent.CameraArmStateChanged(presence.armed, presence.reason))
            logger.info("Presenca", "Estado armado=${presence.armed} (${presence.reason})")
        }
        engine.updateArm(presence.armed)
    }

    override fun getStatus(): CameraStatusSnapshot {
        val cfg = config
        val presence = presenceEvaluator.evaluate(cfg.armMode, cfg.presenceDevices, cfg.presenceGraceSec)
        val counts = mediaRepo.counts()
        val rtspPass = configStore.getOrCreateRtspPassword()
        val ip = getLanIp()
        // Nunca expor a senha RTSP em texto puro no polling /status
        val maskedRtspUrl = if (rtspServer.isRunning) {
            "rtsp://celpoint@$ip:${rtspServer.boundPort()}/live"
        } else {
            null
        }
        return CameraStatusSnapshot(
            cameraPermissionGranted = engine.hasCameraPermission(),
            active = engine.active,
            recordingState = engine.recordingState(),
            armed = presence.armed,
            armReason = presence.reason,
            rtspRunning = rtspServer.isRunning,
            rtspUrl = maskedRtspUrl,
            rtspClientConnected = rtspServer.clientConnected,
            rtspUsername = "celpoint",
            rtspHasPassword = rtspPass.isNotBlank(),
            activeStoragePath = mediaRepo.activeRootPath(),
            removableStorageAvailable = findWritableRemovableCameraDir() != null,
            storageUsedBytes = mediaRepo.totalUsedBytes(),
            storageCapBytes = cfg.storageCapBytes,
            storageFreeBytes = mediaRepo.freeDiskBytes(),
            clipCount = counts.clips,
            timelapseCount = counts.timelapses,
            edgeAiBackend = tflite.backendName,
            edgeAiModelLoaded = tflite.modelLoaded,
            lastError = lastCameraError,
            presence = presence,
            sensors = sensorMonitor.snapshot(),
            lastEvent = mediaRepo.latestEvent()
        )
    }

    override fun getConfig(): CameraConfig = config

    @Synchronized
    override fun updateConfig(config: CameraConfig): CameraConfig {
        MotionMask.parseStrict(config.motionMaskSpec)
        val sanitized = config.copy(
            resolution = if (config.resolution == "1080p") "1080p" else "720p",
            cameraLens = if (config.cameraLens == "front") "front" else "back",
            timelapseIntervalSec = config.timelapseIntervalSec.coerceIn(1, 300),
            clipLingerSec = config.clipLingerSec.coerceIn(5, 60),
            preBufferSec = config.preBufferSec.coerceIn(0, 15),
            motionSensitivity = config.motionSensitivity.coerceIn(1, 10),
            edgeAiMinConfidence = config.edgeAiMinConfidence.coerceIn(0.15f, 0.95f),
            rtspPort = config.rtspPort.coerceIn(1024, 65535),
            storageMode = if (config.storageMode == "removable") "removable" else "internal",
            storageCapBytes = config.storageCapBytes.coerceAtLeast(256L * 1024L * 1024L),
            timelapseRetentionDays = config.timelapseRetentionDays.coerceIn(1, 90),
            eventRetentionDays = config.eventRetentionDays.coerceIn(1, 180),
            presenceDevices = config.presenceDevices
                .take(MAX_PRESENCE_DEVICES)
                .map { dev ->
                    dev.copy(
                        name = dev.name.trim().take(PresenceEvaluator.MAX_DEVICE_NAME_LEN),
                        ipOrMac = dev.ipOrMac.trim().take(PresenceEvaluator.MAX_DEVICE_NAME_LEN)
                    )
                },
            presenceGraceSec = config.presenceGraceSec.coerceIn(0, 3600),
            alertCooldownSec = config.alertCooldownSec.coerceIn(5, 3600)
        )
        val storageChanged = sanitized.storageMode != this.config.storageMode
        val rtspChanged = sanitized.rtspEnabled != this.config.rtspEnabled ||
            sanitized.rtspPort != this.config.rtspPort

        if (storageChanged) {
            val newRoot = resolveStorageRoot(sanitized.storageMode)
            engine.switchStorageRoot {
                mediaRepo.updateStorageRoot(newRoot)
            }
        }
        this.config = sanitized
        configStore.saveCameraConfig(sanitized)
        engine.applyConfig(sanitized)

        if (rtspChanged) {
            rtspServer.stop()
            if (sanitized.rtspEnabled && engine.active) {
                val (sps, pps) = engine.currentParameterSets()
                val nextServer = createRtspServer(sanitized.rtspPort)
                nextServer.setParameterSets(sps, pps)
                runCatching { nextServer.start() }
                    .onSuccess {
                        rtspServer = nextServer
                        val (latestSps, latestPps) = engine.currentParameterSets()
                        nextServer.setParameterSets(latestSps, latestPps)
                    }
                    .onFailure { err ->
                        val msg = "Falha ao iniciar RTSP na porta ${sanitized.rtspPort}: ${err.message}"
                        lastCameraError = msg
                        logger.error("RTSP", msg)
                    }
            }
        }
        applyEvaluatedPresence(sanitized)
        return sanitized
    }

    override fun updateMask(motionMaskSpec: String): CameraConfig {
        MotionMask.parseStrict(motionMaskSpec)
        return updateConfig(config.copy(motionMaskSpec = motionMaskSpec))
    }

    override fun updateArmMode(armMode: CameraArmMode): CameraStatusSnapshot {
        val updated = updateConfig(config.copy(armMode = armMode))
        applyEvaluatedPresence(updated)
        return getStatus()
    }

    override fun startCamera(): CameraStatusSnapshot =
        startCameraInternal(notifyOnElevationFailure = false)

    private fun startCameraInternal(notifyOnElevationFailure: Boolean): CameraStatusSnapshot {
        synchronized(this) {
            if (isShutDown) return getStatus()
            val c = config.copy(enabled = true)
            config = c
            configStore.saveCameraConfig(c)
        }

        if (!engine.hasCameraPermission()) {
            lastCameraError = "Permissão CAMERA não concedida no aparelho. Toque em 'Permitir Câmera Sentinela' na tela do celular."
            return getStatus()
        }

        val elevated = onRequestFgsCameraElevation()
        if (!elevated) {
            val msg = "Android 14/15 bloqueou elevar a câmera em segundo plano. Abra o app Celpoint na tela do celular uma vez."
            lastCameraError = msg
            if (notifyOnElevationFailure) {
                dispatchAsyncAlert("SYSTEM", "Celpoint ALERTA: Câmera não retomada", msg, null)
            }
            return getStatus()
        }

        synchronized(this) {
            if (isShutDown || !config.enabled) return getStatus()
            val currentCfg = config
            lastCameraError = null
            sensorMonitor.start()
            val presence = presenceEvaluator.evaluate(
                currentCfg.armMode,
                currentCfg.presenceDevices,
                currentCfg.presenceGraceSec
            )
            val started = engine.start(currentCfg, presence.armed, lastThermalLevel)
            if (started && currentCfg.rtspEnabled && !rtspServer.isRunning) {
                val (sps, pps) = engine.currentParameterSets()
                val nextServer = createRtspServer(currentCfg.rtspPort)
                nextServer.setParameterSets(sps, pps)
                runCatching { nextServer.start() }
                    .onSuccess {
                        rtspServer = nextServer
                        val (latestSps, latestPps) = engine.currentParameterSets()
                        nextServer.setParameterSets(latestSps, latestPps)
                    }
                    .onFailure { err ->
                        val msg = "Falha ao iniciar RTSP na porta ${currentCfg.rtspPort}: ${err.message}"
                        lastCameraError = msg
                        logger.error("RTSP", msg)
                    }
            }
        }
        return getStatus()
    }

    @Synchronized
    override fun stopCamera(): CameraStatusSnapshot {
        val updated = config.copy(enabled = false)
        config = updated
        configStore.saveCameraConfig(updated)
        sensorMonitor.stop()
        rtspServer.stop()
        engine.stop()
        return getStatus()
    }

    override fun getRtspCredentials(): RtspCredentialsResponse {
        val pass = configStore.getOrCreateRtspPassword()
        val ip = getLanIp()
        val port = rtspServer.boundPort()
        return RtspCredentialsResponse(
            username = "celpoint",
            password = pass,
            rtspUrl = "rtsp://celpoint:$pass@$ip:$port/live"
        )
    }

    @Synchronized
    override fun rotateRtspPassword(): RtspCredentialsResponse {
        val newPass = configStore.rotateRtspPassword()
        rtspServer.disconnectAllClients()
        val ip = getLanIp()
        val port = rtspServer.boundPort()
        return RtspCredentialsResponse(
            username = "celpoint",
            password = newPass,
            rtspUrl = "rtsp://celpoint:$newPass@$ip:$port/live"
        )
    }

    override fun latestSnapshotJpeg(): ByteArray? = engine.latestSnapshot()
    override fun listEvents(limit: Int): List<CameraEventRecord> = mediaRepo.listEvents(limit)
    override fun listMedia(kind: String?): List<CameraMediaItem> = mediaRepo.listMedia(kind)
    override fun resolveMediaFile(kind: String, filename: String): File = mediaRepo.resolveMediaFile(kind, filename)
    override fun deleteMedia(kind: String, filename: String): Boolean = mediaRepo.deleteMedia(kind, filename)

    @Synchronized
    override fun getAlertConfigPublic(): AlertChannelConfigPublic = configStore.getAlertConfig().toPublic()

    override fun updateAlertConfig(config: AlertChannelConfig): AlertChannelConfigPublic {
        val merged = synchronized(this) {
            val existing = configStore.getAlertConfig()
            config.mergePreservingSecrets(existing)
        }
        // Pure syntactic validation outside @Synchronized (no blocking DNS)
        if (merged.telegramEnabled) {
            require(merged.telegramBotToken.trim().matches(AlertDispatcher.TELEGRAM_TOKEN_REGEX)) {
                "Bot Token do Telegram invalido."
            }
            require(merged.telegramChatId.trim().matches(AlertDispatcher.TELEGRAM_CHAT_ID_REGEX)) {
                "Chat ID do Telegram invalido."
            }
        }
        if (merged.ntfyEnabled) {
            require(merged.ntfyServerUrl.isNotBlank()) { "URL do servidor ntfy obrigatoria." }
            AlertDispatcher.validateHttpUrl(
                merged.ntfyServerUrl.trim().trimEnd('/'),
                hasBearerToken = merged.ntfyToken.isNotBlank()
            )
            require(merged.ntfyTopic.trim().matches(AlertDispatcher.NTFY_TOPIC_REGEX)) {
                "Topico ntfy invalido."
            }
        }
        if (merged.smtpEnabled) {
            require(merged.smtpHost.isNotBlank()) { "Host SMTP obrigatorio." }
            AlertDispatcher.validateHostSyntax(merged.smtpHost.trim())
            AlertDispatcher.validateTargetHost(merged.smtpHost.trim())
            require(merged.smtpPort in 1..65535) { "Porta SMTP invalida." }
            require(AlertDispatcher.isValidEmailAddress(merged.smtpTo.trim())) {
                "Destinatario de e-mail invalido."
            }
            if (merged.smtpUser.isNotBlank()) {
                require(merged.smtpPort == 465 || merged.smtpStartTls) {
                    "Autenticacao SMTP exige TLS (porta 465 ou STARTTLS)."
                }
            }
        }
        synchronized(this) {
            configStore.saveAlertConfig(merged)
        }
        return merged.toPublic()
    }

    override suspend fun testAlert(channel: String): AlertTestResult {
        val cfg = configStore.getAlertConfig()
        return alertDispatcher.sendTest(cfg, channel, engine.latestSnapshot())
    }

    override fun onPresenceWebhook(request: PresenceWebhookRequest): PresenceWebhookResponse {
        presenceEvaluator.onWebhook(request.deviceName, request.present)
        val cfg = config
        applyEvaluatedPresence(cfg)
        val presence = presenceEvaluator.evaluate(cfg.armMode, cfg.presenceDevices, cfg.presenceGraceSec)
        return PresenceWebhookResponse(ok = true, armed = presence.armed)
    }

    private fun handleTamper(deltaG: Float) {
        val now = System.currentTimeMillis()
        eventBus.emit(CelpointEvent.TamperDetected(deltaG, now))
        logger.warn("Seguranca", "Tamper detectado no acelerometro (${"%.2f".format(deltaG)}g)!")
        val snap = engine.latestSnapshot()
        // Despacha escrita em disco e envio de alertas para Dispatchers.IO (fora da thread de Sensor)
        scope.launch(Dispatchers.IO) {
            val hasDiskRoom = mediaRepo.hasRoomForNewRecording(config.storageCapBytes)
            val snapFile = if (snap != null && hasDiskRoom) {
                val seq = tamperSeq.incrementAndGet()
                val name = "tamper_${now}_${seq}.jpg"
                if (runCatching { mediaRepo.writeSnapshot(name, snap) }.isSuccess) name else null
            } else {
                null
            }
            val ev = CameraEventRecord(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = now,
                type = "TAMPER",
                snapshotFilename = snapFile,
                summary = "Movimentacao fisica brusca detectada (${"%.2f".format(deltaG)}g)"
            )
            runCatching { mediaRepo.recordEvent(ev) }
                .onFailure { err ->
                    logger.warn("Seguranca", "Falha ao registrar evento tamper em disco: ${err.message}")
                }
            _cameraEvents.tryEmit(ev)
            dispatchAsyncAlert("TAMPER", "Celpoint ALERTA: Violacao Fisica", ev.summary, snap)
        }
    }

    private fun dispatchAsyncAlert(eventType: String, title: String, message: String, jpeg: ByteArray?) {
        val pending = PendingAlert(eventType, title, message, jpeg)
        if (eventType == "TAMPER" || eventType == "SYSTEM") {
            urgentAlertQueue.trySend(pending)
        } else {
            alertQueue.trySend(pending)
        }
    }

    private fun findWritableRemovableCameraDir(): File? {
        val external = context.getExternalFilesDirs(null).drop(1).firstOrNull { dir ->
            dir != null && dir.exists() && dir.canWrite()
        } ?: return null
        return File(external, "camera")
    }

    private fun resolveStorageRoot(mode: String): File {
        if (mode == "removable") {
            findWritableRemovableCameraDir()?.let { return it }
        }
        return File(context.filesDir, "camera")
    }

    companion object {
        private const val MAX_PRESENCE_DEVICES = 20
    }
}
