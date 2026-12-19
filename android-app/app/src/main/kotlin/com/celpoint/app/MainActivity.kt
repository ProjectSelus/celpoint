package com.celpoint.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.celpoint.app.service.CelpointForegroundService
import com.celpoint.core.common.model.ChargeControlState

class MainActivity : AppCompatActivity() {

    private lateinit var txtStatus: TextView
    private lateinit var txtUrls: TextView
    private lateinit var btnToggleService: Button
    private lateinit var btnSentinelBlackout: Button
    private lateinit var btnGrantCamera: Button
    private lateinit var blackoutOverlay: FrameLayout

    private val handler = Handler(Looper.getMainLooper())
    private var lastBlackoutTapMs = 0L
    private var blackoutEnabled = false
    private var lastCameraReadyNotifyMs = 0L

    private val notificationPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshUi()
        }

    private val cameraPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                notifyServiceCameraReady()
            }
            refreshUi()
        }

    private val uiRefreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            handler.postDelayed(this, 2_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtStatus = findViewById(R.id.txt_status)
        txtUrls = findViewById(R.id.txt_urls)
        btnToggleService = findViewById(R.id.btn_toggle_service)
        btnSentinelBlackout = findViewById(R.id.btn_sentinel_blackout)
        btnGrantCamera = findViewById(R.id.btn_grant_camera)
        blackoutOverlay = findViewById(R.id.blackout_overlay)

        requestNotificationPermissionIfNeeded()

        btnGrantCamera.setOnClickListener {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }

        btnToggleService.setOnClickListener {
            val intent = Intent(this, CelpointForegroundService::class.java)
            if (CelpointForegroundService.isRunning) {
                stopService(intent)
            } else {
                ContextCompat.startForegroundService(this, intent)
            }
            handler.postDelayed({ refreshUi() }, 300L)
        }

        btnSentinelBlackout.setOnClickListener {
            setBlackoutMode(true)
        }

        blackoutOverlay.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastBlackoutTapMs < 400L) {
                setBlackoutMode(false)
            }
            lastBlackoutTapMs = now
        }

        if (!CelpointForegroundService.isRunning) {
            ContextCompat.startForegroundService(
                this,
                Intent(this, CelpointForegroundService::class.java)
            )
        }

        if (savedInstanceState?.getBoolean(KEY_BLACKOUT, false) == true) {
            setBlackoutMode(true)
        }
        refreshUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_BLACKOUT, blackoutEnabled)
    }

    private fun notifyServiceCameraReady() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastCameraReadyNotifyMs < 1_000L) return
        lastCameraReadyNotifyMs = now
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, CelpointForegroundService::class.java).apply {
                    action = CelpointForegroundService.ACTION_CAMERA_PERMISSION_GRANTED
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        val hasCameraPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (CelpointForegroundService.isRunning && hasCameraPerm && !CelpointForegroundService.cameraFgsElevated) {
            notifyServiceCameraReady()
        }
        handler.post(uiRefreshRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(uiRefreshRunnable)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && blackoutEnabled) {
            applyImmersiveSystemBars(hidden = true)
        }
    }

    private fun setBlackoutMode(enabled: Boolean) {
        blackoutEnabled = enabled
        blackoutOverlay.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        applyImmersiveSystemBars(hidden = enabled)
        val lp = window.attributes
        lp.screenBrightness = if (enabled) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun applyImmersiveSystemBars(hidden: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (hidden) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    companion object {
        private const val KEY_BLACKOUT = "blackout_enabled"
    }

    private fun refreshUi() {
        val running = CelpointForegroundService.isRunning
        val snap = CelpointForegroundService.latestSnapshot
        val camSnap = CelpointForegroundService.latestCameraStatus
        val fingerprint = CelpointForegroundService.caFingerprintSha256
        val hasCameraPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        btnGrantCamera.visibility = if (hasCameraPerm) View.GONE else View.VISIBLE

        btnToggleService.text = if (running) "Parar Serviço 24/7" else "Iniciar Serviço 24/7"

        if (snap != null) {
            val chargeLabel = when (snap.battery.chargeState) {
                ChargeControlState.PAUSED_BY_POLICY -> "Pausado (Proteção 24/7)"
                ChargeControlState.ON_BATTERY_UPS -> "Na Bateria (Nobreak)"
                ChargeControlState.UNSUPPORTED -> "Sem controle Root"
                ChargeControlState.CHARGING -> "Carregando"
            }
            val rootLabel = when {
                !snap.rootStatus.rootAvailable -> "Não detectado (modo básico)"
                snap.rootStatus.detectedDriver == null -> "Root ativo, mas sem driver sysfs"
                else -> "Ativo (${snap.rootStatus.detectedDriver})"
            }
            txtStatus.text = buildString {
                appendLine("Estado: ${if (running) "ATIVO" else "PARADO"}")
                appendLine("Bateria: ${snap.battery.levelPercent}% ($chargeLabel)")
                appendLine("Temperatura: ${snap.battery.temperatureC} °C (${snap.thermalLevel})")
                appendLine("Root: $rootLabel")
                appendLine("Câmera Sentinela: ${when {
                    !hasCameraPerm -> "Sem permissão CAMERA"
                    camSnap?.active == true -> "${camSnap.recordingState} (${if (camSnap.armed) "ARMADA" else "DESARMADA"})"
                    else -> "Pronta (inicie pelo Painel Web)"
                }}")
                append("RAM: ${snap.memoryUsedMb}/${snap.memoryTotalMb} MB")
            }
            txtUrls.text = buildString {
                appendLine("Painel Web (LAN):")
                appendLine("https://${snap.lanIp}:${snap.httpsPort}")
                appendLine("Certificado CA: http://${snap.lanIp}:8080/ca.crt")
                if (!fingerprint.isNullOrBlank()) {
                    append("SHA-256 CA: $fingerprint")
                }
            }
        } else {
            txtStatus.text = "Estado: ${if (running) "ATIVO (inicializando...)" else "PARADO"}"
            txtUrls.text = "Painel Web: inicializando servidor local..."
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
