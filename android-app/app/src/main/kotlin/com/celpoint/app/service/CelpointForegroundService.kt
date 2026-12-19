package com.celpoint.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.celpoint.app.MainActivity
import com.celpoint.app.R
import com.celpoint.app.camera.AndroidCameraController
import com.celpoint.app.config.AndroidConfigStore
import com.celpoint.app.telemetry.AndroidTelemetryCollector
import com.celpoint.core.common.event.CelpointEvent
import com.celpoint.core.common.event.CelpointEventBus
import com.celpoint.core.common.logging.RingBufferLogger
import com.celpoint.core.common.model.ChargeControlState
import com.celpoint.core.common.model.ChargePolicyConfig
import com.celpoint.core.common.model.CameraEventRecord
import com.celpoint.core.common.model.CameraStatusSnapshot
import com.celpoint.core.common.model.LogEntry
import com.celpoint.core.common.model.RootStatus
import com.celpoint.core.common.model.SystemTelemetrySnapshot
import com.celpoint.core.common.model.ThermalLevel
import com.celpoint.core.root.BatteryChargeController
import com.celpoint.core.root.LibSuCommandExecutor
import com.celpoint.core.root.SysfsBatteryDriver
import com.celpoint.core.root.ThermalGuard
import com.celpoint.core.security.AuthOutcome
import com.celpoint.core.security.LocalCaGenerator
import com.celpoint.core.security.MasterAuthCoordinator
import com.celpoint.core.security.TokenManager
import com.celpoint.core.security.VaultKeyManager
import com.celpoint.feature.camera.CameraFeatureController
import com.celpoint.feature.server.CelpointEmbeddedServer
import com.celpoint.feature.server.CelpointServerDeps
import com.celpoint.feature.server.StaticAssetProvider
import com.celpoint.feature.vault.VaultRepository
import com.celpoint.feature.vault.WebDavHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address

class CelpointForegroundService : LifecycleService() {

    companion object {
        private const val CHANNEL_ID = "celpoint_hub_channel"
        private const val NOTIFICATION_ID = 1001
        private const val RESERVE_INTERNAL_FREE_BYTES = 512L * 1024L * 1024L
        const val ACTION_CAMERA_PERMISSION_GRANTED = "com.celpoint.app.ACTION_CAMERA_PERMISSION_GRANTED"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var latestSnapshot: SystemTelemetrySnapshot? = null
            private set

        @Volatile
        var caFingerprintSha256: String? = null
            private set

        @Volatile
        var latestCameraStatus: CameraStatusSnapshot? = null
            private set

        @Volatile
        var cameraFgsElevated: Boolean = false
            private set
    }

    private lateinit var configStore: AndroidConfigStore
    private lateinit var telemetryCollector: AndroidTelemetryCollector
    private val eventBus = CelpointEventBus()
    private val logger = RingBufferLogger(500)
    private val rootExecutor = LibSuCommandExecutor()
    private lateinit var sysfsDriver: SysfsBatteryDriver
    private lateinit var chargeController: BatteryChargeController
    private lateinit var thermalGuard: ThermalGuard
    private lateinit var cameraController: AndroidCameraController

    private val telemetryState = MutableStateFlow<SystemTelemetrySnapshot?>(null)
    private val evalTriggerChannel = Channel<Unit>(Channel.CONFLATED)

    private var serverDeps: CelpointServerDeps? = null
    private var server: CelpointEmbeddedServer? = null
    private var mdnsBroadcaster: MdnsBroadcaster? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var activeLanIp: String = "127.0.0.1"

    @Volatile
    private var serviceStartedAtMs: Long = 0L

    @Volatile
    private var lastChargeState: ChargeControlState = ChargeControlState.CHARGING

    @Volatile
    private var lastThermalLevel: ThermalLevel = ThermalLevel.NORMAL

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Never run blocking su/StatFs on the Main Thread
            evalTriggerChannel.trySend(Unit)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        serviceStartedAtMs = SystemClock.elapsedRealtime()

        configStore = AndroidConfigStore(this)
        telemetryCollector = AndroidTelemetryCollector(this)
        sysfsDriver = SysfsBatteryDriver(rootExecutor)
        chargeController = BatteryChargeController(sysfsDriver, eventBus)
        thermalGuard = ThermalGuard(eventBus)
        cameraController = AndroidCameraController(
            context = this,
            lifecycleOwner = this,
            configStore = configStore,
            commandExecutor = rootExecutor,
            eventBus = eventBus,
            logger = logger,
            scope = lifecycleScope,
            getLanIp = { activeLanIp },
            onRequestFgsCameraElevation = { elevateForegroundTypeWithCamera() }
        )

        createNotificationChannel()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification("Iniciando Celpoint Hub..."), fgsType)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            cameraFgsElevated = true
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            elevateForegroundTypeWithCamera()
        }

        acquireLocks()
        registerEventLogging()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        registerNetworkWatcher()

        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { startCoreServices() }
                .onFailure { err ->
                    logger.error("Boot", "Falha critica ao iniciar servicos: ${err.message}")
                    updateNotification("Erro ao iniciar servidor: ${err.message}")
                }
        }

        lifecycleScope.launch(Dispatchers.IO) {
            for (trigger in evalTriggerChannel) {
                runCatching { evaluatePowerAndThermal() }
                    .onFailure { err -> logger.warn("Power", "Erro na avaliacao termica/energia: ${err.message}") }
            }
        }

        lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                evalTriggerChannel.trySend(Unit)
                runCatching { cameraController.pollPresence() }
                latestCameraStatus = runCatching { cameraController.getStatus() }.getOrNull()
                delay(15_000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_CAMERA_PERMISSION_GRANTED && ::cameraController.isInitialized) {
            val elevated = elevateForegroundTypeWithCamera()
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    if (elevated) {
                        cameraController.startIfEnabled()
                    }
                    latestCameraStatus = cameraController.getStatus()
                }.onFailure { err ->
                    logger.warn("Camera", "Falha ao iniciar camera apos permissao: ${err.message}")
                }
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        logger.warn("Service", "Timeout do ForegroundService recebido pelo Android (type=$fgsType); encerrando.")
        stopSelf()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        isRunning = false
        cameraFgsElevated = false
        evalTriggerChannel.close()
        runCatching { unregisterReceiver(batteryReceiver) }
        runCatching { networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) } }
        val srv = server
        server = null
        val mdns = mdnsBroadcaster
        mdnsBroadcaster = null
        runCatching { cameraController.shutdown() }
        Thread({
            runCatching { mdns?.unregister() }
            runCatching { srv?.stop() }
        }, "celpoint-shutdown").start()
        releaseLocks()
        logger.info("Service", "CelpointForegroundService encerrado.")
        super.onDestroy()
    }

    private fun startCoreServices() {
        logger.info("Boot", "Sondando permissoes Root e nos sysfs de bateria...")
        val rootStatus = chargeController.refreshRootStatus()
        chargeController.reconcileOnStartup()
        if (rootStatus.rootAvailable) {
            runCatching { rootExecutor.exec("dumpsys deviceidle whitelist +$packageName") }
            runCatching { rootExecutor.exec("appops set $packageName SYSTEM_ALERT_WINDOW allow") }
        }
        logger.info(
            "Root",
            "Root=${rootStatus.rootAvailable}, driver=${rootStatus.detectedDriver ?: "nenhum"}"
        )

        val lanIp = telemetryCollector.resolveLanIpv4()
        activeLanIp = lanIp
        val tlsDir = File(filesDir, "tls")
        val tlsMaterials = LocalCaGenerator.generateOrLoadMaterials(
            storageDir = tlsDir,
            lanIp = lanIp,
            hostname = "celpoint.local",
            storePassword = configStore.getOrCreateKeystorePassword()
        )
        caFingerprintSha256 = tlsMaterials.caFingerprintSha256
        logger.info("TLS", "CA Local (${tlsMaterials.caFingerprintSha256.take(23)}...) pronta para IP $lanIp.")

        val tokenManager = TokenManager(configStore.getOrCreateTokenSecret())
        val staticAssets = StaticAssetProvider { rawPath -> loadWebAsset(rawPath) }
        val vaultKeyManager = VaultKeyManager(configStore.getOrCreateVaultSalt())
        val authCoordinator = MasterAuthCoordinator(
            vaultKeyManager = vaultKeyManager,
            loadPasswordHash = { configStore.getPasswordHash() },
            savePasswordHashIfAbsent = { hash -> configStore.setPasswordHashIfAbsent(hash) }
        )
        val vaultRepo = VaultRepository(
            vaultRoot = File(filesDir, "vault"),
            keyManager = vaultKeyManager,
            quotaBytes = configStore.getVaultQuotaBytes(),
            minFreeDiskReserveBytes = RESERVE_INTERNAL_FREE_BYTES,
            onQuotaChanged = { updated -> configStore.saveVaultQuotaBytes(updated) }
        )
        val davHandler = WebDavHandler(
            vault = vaultRepo,
            authenticateAccess = { password, clientIp ->
                authCoordinator.verifyWebDavAccess(password, clientIp)
            }
        )

        val deps = object : CelpointServerDeps {
            override fun getTelemetry(): SystemTelemetrySnapshot = buildCurrentSnapshot()
            override val telemetryFlow: StateFlow<SystemTelemetrySnapshot?> = telemetryState

            override fun updateChargePolicy(policy: ChargePolicyConfig): ChargePolicyConfig {
                configStore.saveChargePolicy(policy)
                eventBus.emit(CelpointEvent.ChargePolicyUpdated(policy))
                evalTriggerChannel.trySend(Unit)
                return policy
            }

            override fun probeRoot(): RootStatus {
                val res = chargeController.refreshRootStatus()
                logger.info("Root", "Nova sondagem: driver=${res.detectedDriver ?: "nenhum"}")
                return res
            }

            override fun getRecentLogs(limit: Int): List<LogEntry> = logger.recent(limit)
            override val logFlow: Flow<LogEntry> = logger.stream
            override fun caCertPem(): String = tlsMaterials.caCertPem
            override fun isPasswordInitialized(): Boolean = authCoordinator.isInitialized()

            override fun setupMasterPassword(password: String): Boolean {
                return authCoordinator.setupMasterPassword(password).also { saved ->
                    if (saved) logger.info("Auth", "Senha mestra configurada e cofre desbloqueado.")
                }
            }

            override fun verifyMasterPassword(password: String): Boolean =
                authCoordinator.login(password, "local") == AuthOutcome.SUCCESS

            override fun loginWithRateLimit(password: String, clientIp: String): AuthOutcome =
                authCoordinator.login(password, clientIp)

            override fun unlockVaultWithRateLimit(password: String, clientIp: String): AuthOutcome =
                authCoordinator.unlockVault(password, clientIp).also { outcome ->
                    if (outcome == AuthOutcome.SUCCESS) logger.info("Vault", "Cofre desbloqueado.")
                }

            override val tokenManager: TokenManager = tokenManager
            override val staticAssetProvider: StaticAssetProvider = staticAssets
            override val vaultRepository: VaultRepository = vaultRepo
            override val webDavHandler: WebDavHandler = davHandler
            override val cameraController: CameraFeatureController = this@CelpointForegroundService.cameraController
            override val cameraEventFlow: Flow<CameraEventRecord> =
                this@CelpointForegroundService.cameraController.cameraEventFlow

            override fun unlockVault(password: String): Boolean =
                unlockVaultWithRateLimit(password, "local") == AuthOutcome.SUCCESS

            override fun lockVault() {
                authCoordinator.lockVault()
                logger.info("Vault", "Cofre trancado manualmente.")
            }

            override val onInternalError: (Throwable) -> Unit = { err ->
                logger.error("Server", "Erro interno no endpoint: ${err.message}")
            }
        }
        serverDeps = deps

        val httpPort = configStore.getHttpPort()
        val httpsPort = configStore.getHttpsPort()
        server = CelpointEmbeddedServer(
            deps = deps,
            tlsMaterials = tlsMaterials,
            httpPort = httpPort,
            httpsPort = httpsPort
        ).also { it.start() }

        mdnsBroadcaster = MdnsBroadcaster(this, logger).also { it.register(httpsPort) }
        cameraController.startIfEnabled()
        evaluatePowerAndThermal()
        latestCameraStatus = runCatching { cameraController.getStatus() }.getOrNull()
        logger.info("Server", "Servidor ativo em https://$lanIp:$httpsPort (CA em http://$lanIp:$httpPort/ca.crt)")
        updateNotification("Ativo: https://$lanIp:$httpsPort")
    }

    @Synchronized
    private fun elevateForegroundTypeWithCamera(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            cameraFgsElevated = true
            return true
        }
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            cameraFgsElevated = false
            logger.warn("Camera", "Elevacao FGS ignorada: permissao CAMERA nao concedida.")
            return false
        }
        if (cameraFgsElevated) {
            return true
        }
        return runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("Ativo (+ Câmera): https://$activeLanIp:${configStore.getHttpsPort()}"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
            cameraFgsElevated = true
            true
        }.getOrElse { err ->
            cameraFgsElevated = false
            logger.error("Camera", "Falha ao elevar FGS para camera (Android 14/15): ${err.message}")
            false
        }
    }

    private fun registerNetworkWatcher() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val newIp = linkProperties.linkAddresses
                    .map { it.address }
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                    ?.hostAddress ?: return

                if (newIp != activeLanIp && serverDeps != null) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        rotateServerForNewIp(newIp)
                    }
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(request, cb) }
    }

    @Synchronized
    private fun rotateServerForNewIp(newIp: String) {
        if (newIp == activeLanIp) return
        val deps = serverDeps ?: return
        logger.info("Rede", "IP LAN alterado ($activeLanIp -> $newIp); atualizando certificado TLS...")
        activeLanIp = newIp

        val tlsMaterials = LocalCaGenerator.generateOrLoadMaterials(
            storageDir = File(filesDir, "tls"),
            lanIp = newIp,
            hostname = "celpoint.local",
            storePassword = configStore.getOrCreateKeystorePassword()
        )
        caFingerprintSha256 = tlsMaterials.caFingerprintSha256

        mdnsBroadcaster?.unregister()
        server?.stop()

        val httpPort = configStore.getHttpPort()
        val httpsPort = configStore.getHttpsPort()
        server = CelpointEmbeddedServer(deps, tlsMaterials, httpPort, httpsPort).also { it.start() }
        mdnsBroadcaster = MdnsBroadcaster(this, logger).also { it.register(httpsPort) }
        evalTriggerChannel.trySend(Unit)
        updateNotification("Ativo: https://$newIp:$httpsPort")
    }

    private fun evaluatePowerAndThermal() {
        val sample = telemetryCollector.sampleBattery()
        val policy = configStore.getChargePolicy()
        val extPower = sysfsDriver.readExternalPowerOnline()
        lastChargeState = chargeController.evaluate(
            levelPercent = sample.levelPercent,
            isPlugged = sample.isPlugged,
            policy = policy,
            externalPowerOnline = extPower
        )
        lastThermalLevel = thermalGuard.evaluate(sample.temperatureC)
        cameraController.onThermalLevelUpdated(lastThermalLevel)
        if (lastThermalLevel == ThermalLevel.CRITICAL) {
            chargeController.forcePauseForThermal(sample.levelPercent)
        }
        val snap = telemetryCollector.collectSnapshot(
            httpsPort = configStore.getHttpsPort(),
            serviceStartedAtMs = serviceStartedAtMs,
            batterySample = sample,
            chargeState = lastChargeState,
            thermalLevel = lastThermalLevel,
            chargePolicy = policy,
            rootStatus = chargeController.currentRootStatus()
        )
        latestSnapshot = snap
        telemetryState.value = snap
    }

    private fun buildCurrentSnapshot(): SystemTelemetrySnapshot {
        val existing = latestSnapshot
        if (existing != null) return existing
        evaluatePowerAndThermal()
        return requireNotNull(latestSnapshot)
    }

    private fun registerEventLogging() {
        lifecycleScope.launch {
            eventBus.events.collect { event ->
                when (event) {
                    is CelpointEvent.PowerSourceChanged -> {
                        if (event.onBattery) {
                            logger.warn("Energia", "Queda de energia detectada! Operando em bateria (${event.batteryPercent}%).")
                        } else {
                            logger.info("Energia", "Energia eletrica restaurada (${event.batteryPercent}%).")
                        }
                    }
                    is CelpointEvent.ThermalLevelChanged -> {
                        logger.warn("Termico", "Nivel termico mudou de ${event.previous} para ${event.current} (${event.temperatureC}C).")
                    }
                    is CelpointEvent.ChargeActionApplied -> {
                        val action = if (event.chargingEnabled) "retomado" else "pausado"
                        logger.info("Bateria", "Carregamento $action via ${event.driverName} em ${event.batteryPercent}%.")
                    }
                    is CelpointEvent.ChargePolicyUpdated -> {
                        logger.info("Bateria", "Politica atualizada: enabled=${event.policy.enabled} (${event.policy.minPercent}%-${event.policy.maxPercent}%).")
                    }
                    is CelpointEvent.CameraEventDetected -> {
                        logger.info("Camera", "Evento ${event.eventType}: ${event.summary}")
                    }
                    is CelpointEvent.CameraArmStateChanged -> {
                        logger.info("Presenca", "Camera ${if (event.armed) "ARMADA" else "DESARMADA"}: ${event.reason}")
                    }
                    is CelpointEvent.TamperDetected -> {
                        logger.warn("Seguranca", "Tamper detectado (${"%.2f".format(event.accelDeltaG)}g).")
                    }
                    is CelpointEvent.LowLightStateChanged -> {
                        logger.info("Camera", "Luz ambiente ${event.lux.toInt()} lux — noturno=${event.lowLightActive}.")
                    }
                }
            }
        }
    }

    private fun loadWebAsset(rawPath: String): Pair<ByteArray, String>? {
        if (rawPath.contains('\\') || rawPath.contains('\u0000')) return null
        val trimmed = rawPath.trimStart('/')
        val segments = if (trimmed.isEmpty()) listOf("index.html") else trimmed.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." || it.any { ch -> ch.code < 32 } }) {
            return null
        }
        val assetPath = "web/${segments.joinToString("/")}"
        val bytes = runCatching {
            assets.open(assetPath).use { it.readBytes() }
        }.getOrNull() ?: return null
        val mime = when {
            assetPath.endsWith(".html") -> "text/html; charset=utf-8"
            assetPath.endsWith(".js") -> "application/javascript; charset=utf-8"
            assetPath.endsWith(".css") -> "text/css; charset=utf-8"
            assetPath.endsWith(".svg") -> "image/svg+xml"
            assetPath.endsWith(".png") -> "image/png"
            assetPath.endsWith(".json") -> "application/json; charset=utf-8"
            assetPath.endsWith(".ico") -> "image/x-icon"
            else -> "application/octet-stream"
        }
        return bytes to mime
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "celpoint:hub-wakelock").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(mode, "celpoint:hub-wifilock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Celpoint Hub 24/7")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }
}
