package com.celpoint.core.common.model

import kotlinx.serialization.Serializable

@Serializable
enum class CameraArmMode {
    AUTO_PRESENCE,
    ARMED,
    DISARMED
}

@Serializable
enum class CameraRecordingState {
    STOPPED,
    TIMELAPSE,
    RECORDING_EVENT,
    THERMAL_PAUSED
}

@Serializable
data class PresenceDevice(
    val name: String,
    val ipOrMac: String,
    val enabled: Boolean = true
)

@Serializable
data class CameraConfig(
    val enabled: Boolean = false,
    val armMode: CameraArmMode = CameraArmMode.AUTO_PRESENCE,
    val resolution: String = "720p",
    val cameraLens: String = "back",
    val timelapseIntervalSec: Int = 5,
    val clipLingerSec: Int = 15,
    val preBufferSec: Int = 6,
    val motionSensitivity: Int = 5,
    val motionMaskSpec: String = "g16x12:000000000000000000000000000000000000000000000000",
    val edgeAiEnabled: Boolean = true,
    val edgeAiLabels: List<String> = listOf("person", "pet", "vehicle"),
    val edgeAiMinConfidence: Float = 0.45f,
    val rtspEnabled: Boolean = false,
    val rtspPort: Int = 8554,
    val storageMode: String = "internal",
    val storageCapBytes: Long = 4L * 1024L * 1024L * 1024L,
    val timelapseRetentionDays: Int = 3,
    val eventRetentionDays: Int = 14,
    val nightExposureBoost: Boolean = true,
    val tamperSensitivityG: Float = 1.8f,
    val lowLightLuxThreshold: Float = 10.0f,
    val presenceDevices: List<PresenceDevice> = emptyList(),
    val presenceGraceSec: Int = 300,
    val alertCooldownSec: Int = 60
)

@Serializable
data class AlertChannelConfig(
    val telegramEnabled: Boolean = false,
    val telegramBotToken: String = "",
    val telegramChatId: String = "",
    val ntfyEnabled: Boolean = false,
    val ntfyServerUrl: String = "https://ntfy.sh",
    val ntfyTopic: String = "",
    val ntfyToken: String = "",
    val smtpEnabled: Boolean = false,
    val smtpHost: String = "",
    val smtpPort: Int = 587,
    val smtpUser: String = "",
    val smtpPassword: String = "",
    val smtpTo: String = "",
    val smtpStartTls: Boolean = true
) {
    fun toPublic(): AlertChannelConfigPublic = AlertChannelConfigPublic(
        telegramEnabled = telegramEnabled,
        hasTelegramBotToken = telegramBotToken.isNotBlank(),
        telegramChatId = telegramChatId,
        ntfyEnabled = ntfyEnabled,
        ntfyServerUrl = ntfyServerUrl,
        ntfyTopic = ntfyTopic,
        hasNtfyToken = ntfyToken.isNotBlank(),
        smtpEnabled = smtpEnabled,
        smtpHost = smtpHost,
        smtpPort = smtpPort,
        smtpUser = smtpUser,
        hasSmtpPassword = smtpPassword.isNotBlank(),
        smtpTo = smtpTo,
        smtpStartTls = smtpStartTls
    )

    fun mergePreservingSecrets(existing: AlertChannelConfig): AlertChannelConfig = copy(
        telegramBotToken = telegramBotToken.ifBlank { existing.telegramBotToken },
        ntfyToken = ntfyToken.ifBlank { existing.ntfyToken },
        smtpPassword = smtpPassword.ifBlank { existing.smtpPassword }
    )
}

@Serializable
data class AlertChannelConfigPublic(
    val telegramEnabled: Boolean = false,
    val hasTelegramBotToken: Boolean = false,
    val telegramChatId: String = "",
    val ntfyEnabled: Boolean = false,
    val ntfyServerUrl: String = "https://ntfy.sh",
    val ntfyTopic: String = "",
    val hasNtfyToken: Boolean = false,
    val smtpEnabled: Boolean = false,
    val smtpHost: String = "",
    val smtpPort: Int = 587,
    val smtpUser: String = "",
    val hasSmtpPassword: Boolean = false,
    val smtpTo: String = "",
    val smtpStartTls: Boolean = true
)

@Serializable
data class CameraEventRecord(
    val id: String,
    val timestampMs: Long,
    val type: String,
    val confidence: Float = 0f,
    val detectedLabels: List<String> = emptyList(),
    val clipFilename: String? = null,
    val snapshotFilename: String? = null,
    val durationSec: Int = 0,
    val sizeBytes: Long = 0L,
    val summary: String = ""
)

@Serializable
data class CameraMediaItem(
    val filename: String,
    val kind: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val mimeType: String
)

@Serializable
data class PresenceStatus(
    val mode: CameraArmMode = CameraArmMode.AUTO_PRESENCE,
    val armed: Boolean = true,
    val homeDetected: Boolean = false,
    val matchedDevices: List<String> = emptyList(),
    val lastSeenHomeMs: Long = 0L,
    val reason: String = "Aguardando dispositivos na LAN"
)

@Serializable
data class SensorTelemetry(
    val ambientLux: Float? = null,
    val lowLightActive: Boolean = false,
    val tamperTriggeredAtMs: Long? = null,
    val accelDeltaG: Float = 0f
)

@Serializable
data class CameraStatusSnapshot(
    val cameraPermissionGranted: Boolean = false,
    val active: Boolean = false,
    val recordingState: CameraRecordingState = CameraRecordingState.STOPPED,
    val armed: Boolean = false,
    val armReason: String = "Desligada",
    val rtspRunning: Boolean = false,
    val rtspUrl: String? = null,
    val rtspClientConnected: Boolean = false,
    val rtspUsername: String = "celpoint",
    val rtspHasPassword: Boolean = true,
    val activeStoragePath: String = "",
    val removableStorageAvailable: Boolean = false,
    val storageUsedBytes: Long = 0L,
    val storageCapBytes: Long = 4L * 1024L * 1024L * 1024L,
    val storageFreeBytes: Long = 0L,
    val clipCount: Int = 0,
    val timelapseCount: Int = 0,
    val edgeAiBackend: String = "MotionGate",
    val edgeAiModelLoaded: Boolean = false,
    val lastError: String? = null,
    val presence: PresenceStatus = PresenceStatus(),
    val sensors: SensorTelemetry = SensorTelemetry(),
    val lastEvent: CameraEventRecord? = null
)

@Serializable
data class CameraMaskUpdateRequest(val motionMaskSpec: String)

@Serializable
data class CameraArmUpdateRequest(val armMode: CameraArmMode)

@Serializable
data class PresenceWebhookRequest(
    val deviceName: String,
    val present: Boolean,
    val source: String = "webhook"
)

@Serializable
data class PresenceWebhookResponse(
    val ok: Boolean,
    val armed: Boolean
)

@Serializable
data class AlertTestRequest(val channel: String = "all")

@Serializable
data class AlertTestResult(
    val ok: Boolean,
    val channelResults: Map<String, String> = emptyMap()
)

@Serializable
data class RtspCredentialsResponse(
    val username: String,
    val password: String,
    val rtspUrl: String
)
