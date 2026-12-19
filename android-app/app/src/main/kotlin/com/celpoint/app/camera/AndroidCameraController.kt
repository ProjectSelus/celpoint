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
import com.celpoint.core.common.model.RtspCredentialsResponse
import com.celpoint.core.common.model.ThermalLevel
import com.celpoint.core.root.CommandExecutor
import com.celpoint.feature.camera.AlertDispatcher
import com.celpoint.feature.camera.CameraFeatureController
import com.celpoint.feature.camera.CameraMediaRepository
import com.celpoint.feature.camera.MotionMask
import com.celpoint.feature.camera.PresenceEvaluator
import com.celpoint.feature.camera.RtspTcpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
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
    private val presenceEvaluator = PresenceEvaluator()
    private val presenceScanner = LanPresenceScanner(commandExecutor)
    private val alertDispatcher = AlertDispatcher()
    private val tflite = TfliteObjectDetector(context)
    private val tamperSeq = AtomicLong(0L)

    @Volatile
    private var rtspServer = createRtspServer(config.rtspPort)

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

    private fun createRtspServer(port: Int): RtspTcpServer = RtspTcpServer(
        port = port,
        username = "celpoint",
        passwordProvider = { configStore.getOrCreateRtspPassword() },
        onLog = { msg -> logger.info("RTSP", msg) }
    )

    fun startIfEnabled() {
        sensorMonitor.start()
        if (config.enabled && !engine.active) {
            startCameraInternal(notifyOnElevationFailure = true)
        }
    }

    fun shutdown() {
        sensorMonitor.stop()
        engine.release()
        rtspServer.stop()
        tflite.close()
    }

    fun onThermalLevelUpdated(level: ThermalLevel) {
        lastThermalLevel = level
        val cfg = config
        val presence = presenceEvaluator.evaluate(cfg.armMode, cfg.presenceDevices, cfg.presenceGraceSec)
        engine.updateArmAndThermal(presence.armed, level)
    }

    fun pollPresence() {
        val cfg = config
        if (cfg.armMode == CameraArmMode.AUTO_PRESENCE && cfg.presenceDevices.any { it.enabled }) {
            // Rede / su roda fora de locks sincronizados
            val matched = presenceScanner.scanPresentDevices(cfg.presenceDevices)
            presenceEvaluator.updateLanScan(matched, cfg.presenceDevices)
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
        engine.updateArmAndThermal(presence.armed, lastThermalLevel)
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
            presenceGraceSec = config.presenceGraceSec.coerceIn(0, 3600),
            alertCooldownSec = config.alertCooldownSec.coerceIn(0, 3600)
        )
        val storageChanged = sanitized.storageMode != this.config.storageMode
        val rtspChanged = sanitized.rtspEnabled != this.config.rtspEnabled ||
            sanitized.rtspPort != this.config.rtspPort

        if (storageChanged) {
            engine.flushActiveWritersForStorageSwitch()
            mediaRepo.updateStorageRoot(resolveStorageRoot(sanitized.storageMode))
        }
        this.config = sanitized
        configStore.saveCameraConfig(sanitized)
        engine.applyConfig(sanitized)

        if (rtspChanged) {
            rtspServer.stop()
            if (sanitized.rtspEnabled && engine.active) {
                val (sps, pps) = engine.currentParameterSets()
                rtspServer = createRtspServer(sanitized.rtspPort).also {
                    it.setParameterSets(sps, pps)
                    it.start()
                }
            }
        }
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
        val updated = synchronized(this) {
            val c = config.copy(enabled = true)
            config = c
            configStore.saveCameraConfig(c)
            c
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

        lastCameraError = null
        sensorMonitor.start()
        val presence = presenceEvaluator.evaluate(updated.armMode, updated.presenceDevices, updated.presenceGraceSec)
        val started = engine.start(updated, presence.armed, lastThermalLevel)
        if (started && updated.rtspEnabled && !rtspServer.isRunning) {
            val (sps, pps) = engine.currentParameterSets()
            rtspServer = createRtspServer(updated.rtspPort).also {
                it.setParameterSets(sps, pps)
                it.start()
            }
        }
        return getStatus()
    }

    @Synchronized
    override fun stopCamera(): CameraStatusSnapshot {
        val updated = config.copy(enabled = false)
        config = updated
        configStore.saveCameraConfig(updated)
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
        rtspServer.disconnectClient()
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

    @Synchronized
    override fun updateAlertConfig(config: AlertChannelConfig): AlertChannelConfigPublic {
        val existing = configStore.getAlertConfig()
        val merged = config.mergePreservingSecrets(existing)
        if (merged.ntfyEnabled && merged.ntfyServerUrl.isNotBlank()) {
            AlertDispatcher.validateHttpUrl(
                merged.ntfyServerUrl.trim().trimEnd('/'),
                hasBearerToken = merged.ntfyToken.isNotBlank()
            )
        }
        if (merged.smtpEnabled && merged.smtpHost.isNotBlank()) {
            AlertDispatcher.validateTargetHost(merged.smtpHost.trim())
        }
        configStore.saveAlertConfig(merged)
        return merged.toPublic()
    }

    override suspend fun testAlert(channel: String): AlertTestResult {
        val cfg = configStore.getAlertConfig()
        return alertDispatcher.sendTest(cfg, channel, engine.latestSnapshot())
    }

    override fun onPresenceWebhook(request: PresenceWebhookRequest): CameraStatusSnapshot {
        presenceEvaluator.onWebhook(request.deviceName, request.present)
        applyEvaluatedPresence(config)
        return getStatus()
    }

    private fun handleTamper(deltaG: Float) {
        val now = System.currentTimeMillis()
        eventBus.emit(CelpointEvent.TamperDetected(deltaG, now))
        logger.warn("Seguranca", "Tamper detectado no acelerometro (${"%.2f".format(deltaG)}g)!")
        val snap = engine.latestSnapshot()
        // Despacha escrita em disco e envio de alertas para Dispatchers.IO (fora da thread de Sensor)
        scope.launch(Dispatchers.IO) {
            val snapFile = if (snap != null) {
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
            mediaRepo.recordEvent(ev)
            _cameraEvents.tryEmit(ev)
            dispatchAsyncAlert("TAMPER", "Celpoint ALERTA: Violacao Fisica", ev.summary, snap)
        }
    }

    private fun dispatchAsyncAlert(eventType: String, title: String, message: String, jpeg: ByteArray?) {
        val alertCfg = configStore.getAlertConfig()
        val cooldown = config.alertCooldownSec
        scope.launch(Dispatchers.IO) {
            val res = alertDispatcher.dispatchEventAlert(alertCfg, cooldown, eventType, title, message, jpeg)
            if (!res.ok) {
                logger.warn("Alertas", "Falha parcial ao enviar alerta: ${res.channelResults}")
            }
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
}
