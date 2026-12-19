package com.celpoint.feature.camera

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
import java.io.File

/**
 * Contrato entre o servidor HTTP embutido (`:feature-server`) e o motor de câmera em `:app`.
 */
interface CameraFeatureController {
    fun getStatus(): CameraStatusSnapshot
    fun getConfig(): CameraConfig
    fun updateConfig(config: CameraConfig): CameraConfig
    fun updateMask(motionMaskSpec: String): CameraConfig
    fun updateArmMode(armMode: CameraArmMode): CameraStatusSnapshot
    fun startCamera(): CameraStatusSnapshot
    fun stopCamera(): CameraStatusSnapshot
    fun getRtspCredentials(): RtspCredentialsResponse
    fun rotateRtspPassword(): RtspCredentialsResponse
    fun latestSnapshotJpeg(): ByteArray?
    fun listEvents(limit: Int = 100): List<CameraEventRecord>
    fun listMedia(kind: String? = null): List<CameraMediaItem>
    fun resolveMediaFile(kind: String, filename: String): File
    fun deleteMedia(kind: String, filename: String): Boolean
    fun getAlertConfigPublic(): AlertChannelConfigPublic
    fun updateAlertConfig(config: AlertChannelConfig): AlertChannelConfigPublic
    suspend fun testAlert(channel: String): AlertTestResult
    fun onPresenceWebhook(request: PresenceWebhookRequest): PresenceWebhookResponse
}
