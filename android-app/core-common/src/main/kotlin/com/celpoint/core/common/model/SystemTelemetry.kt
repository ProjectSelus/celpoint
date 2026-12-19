package com.celpoint.core.common.model

import kotlinx.serialization.Serializable

@Serializable
enum class ThermalLevel {
    NORMAL,
    THROTTLE,
    CRITICAL
}

@Serializable
enum class ChargeControlState {
    CHARGING,
    PAUSED_BY_POLICY,
    ON_BATTERY_UPS,
    UNSUPPORTED
}

@Serializable
data class BatteryTelemetry(
    val levelPercent: Int,
    val temperatureC: Double,
    val voltageMv: Int,
    val isPlugged: Boolean,
    val chargeState: ChargeControlState,
    val driverName: String? = null
)

@Serializable
data class ChargePolicyConfig(
    val enabled: Boolean = true,
    val minPercent: Int = 40,
    val maxPercent: Int = 60
)

@Serializable
data class StorageVolumeInfo(
    val name: String,
    val path: String,
    val totalBytes: Long,
    val freeBytes: Long,
    val removable: Boolean
)

@Serializable
data class RootStatus(
    val rootAvailable: Boolean,
    val detectedDriver: String? = null,
    val probedNodes: List<String> = emptyList()
)

@Serializable
data class LogEntry(
    val timestampMs: Long,
    val level: String,
    val tag: String,
    val message: String
)

@Serializable
data class SystemTelemetrySnapshot(
    val deviceModel: String,
    val androidVersion: String,
    val lanIp: String,
    val hostname: String,
    val httpsPort: Int,
    val uptimeSeconds: Long,
    val battery: BatteryTelemetry,
    val thermalLevel: ThermalLevel,
    val chargePolicy: ChargePolicyConfig,
    val rootStatus: RootStatus,
    val storageVolumes: List<StorageVolumeInfo>,
    val memoryUsedMb: Long,
    val memoryTotalMb: Long
)

@Serializable
data class AuthStatusResponse(
    val initialized: Boolean,
    val authenticated: Boolean
)

@Serializable
data class AuthCredentialsRequest(
    val password: String
)

@Serializable
data class AuthTokenResponse(
    val token: String
)

@Serializable
data class ApiErrorResponse(
    val error: String
)
