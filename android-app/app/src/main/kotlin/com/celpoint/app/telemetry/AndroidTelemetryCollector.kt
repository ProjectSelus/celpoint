package com.celpoint.app.telemetry

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import com.celpoint.core.common.model.BatteryTelemetry
import com.celpoint.core.common.model.ChargeControlState
import com.celpoint.core.common.model.ChargePolicyConfig
import com.celpoint.core.common.model.RootStatus
import com.celpoint.core.common.model.StorageVolumeInfo
import com.celpoint.core.common.model.SystemTelemetrySnapshot
import com.celpoint.core.common.model.ThermalLevel
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

data class RawBatterySample(
    val levelPercent: Int,
    val temperatureC: Double,
    val voltageMv: Int,
    val isPlugged: Boolean
)

class AndroidTelemetryCollector(private val context: Context) {

    fun sampleBattery(): RawBatterySample {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else 0
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250) ?: 250
        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val plugged = (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        return RawBatterySample(
            levelPercent = percent,
            temperatureC = tempTenths / 10.0,
            voltageMv = voltageMv,
            isPlugged = plugged
        )
    }

    fun resolveLanIpv4(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { iface ->
                    val n = iface.name.lowercase()
                    when {
                        n.startsWith("wlan") -> 0
                        n.startsWith("eth") -> 1
                        n.startsWith("ap") || n.startsWith("softap") -> 2
                        n.startsWith("tun") || n.startsWith("rmnet") || n.startsWith("p2p") -> 9
                        else -> 5
                    }
                }
            val candidate = interfaces
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            candidate?.hostAddress ?: "127.0.0.1"
        }.getOrDefault("127.0.0.1")
    }

    fun collectSnapshot(
        httpsPort: Int,
        serviceStartedAtMs: Long,
        batterySample: RawBatterySample,
        chargeState: ChargeControlState,
        thermalLevel: ThermalLevel,
        chargePolicy: ChargePolicyConfig,
        rootStatus: RootStatus
    ): SystemTelemetrySnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val totalMb = memInfo.totalMem / (1024L * 1024L)
        val availMb = memInfo.availMem / (1024L * 1024L)

        return SystemTelemetrySnapshot(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            androidVersion = Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString(),
            lanIp = resolveLanIpv4(),
            hostname = "celpoint.local",
            httpsPort = httpsPort,
            uptimeSeconds = ((SystemClock.elapsedRealtime() - serviceStartedAtMs).coerceAtLeast(0L)) / 1000L,
            battery = BatteryTelemetry(
                levelPercent = batterySample.levelPercent,
                temperatureC = batterySample.temperatureC,
                voltageMv = batterySample.voltageMv,
                isPlugged = batterySample.isPlugged,
                chargeState = chargeState,
                driverName = rootStatus.detectedDriver
            ),
            thermalLevel = thermalLevel,
            chargePolicy = chargePolicy,
            rootStatus = rootStatus,
            storageVolumes = collectStorageVolumes(),
            memoryUsedMb = (totalMb - availMb).coerceAtLeast(0L),
            memoryTotalMb = totalMb
        )
    }

    private fun collectStorageVolumes(): List<StorageVolumeInfo> {
        val result = mutableListOf<StorageVolumeInfo>()
        val internalDir = context.filesDir
        result.add(statVolume("Interno", internalDir, removable = false))

        val externalDirs = context.getExternalFilesDirs(null).filterNotNull()
        externalDirs.forEachIndexed { index, dir ->
            val isRemovable = runCatching { Environment.isExternalStorageRemovable(dir) }.getOrDefault(false)
            if (isRemovable) {
                result.add(statVolume("Externo / SD #$index", dir, removable = true))
            }
        }
        return result
    }

    private fun statVolume(name: String, dir: File, removable: Boolean): StorageVolumeInfo {
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            StorageVolumeInfo(
                name = name,
                path = dir.absolutePath,
                totalBytes = stat.totalBytes,
                freeBytes = stat.availableBytes,
                removable = removable
            )
        }.getOrElse {
            StorageVolumeInfo(name = name, path = dir.absolutePath, totalBytes = 0L, freeBytes = 0L, removable = removable)
        }
    }
}
