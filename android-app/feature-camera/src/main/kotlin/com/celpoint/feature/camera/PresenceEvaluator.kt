package com.celpoint.feature.camera

import com.celpoint.core.common.model.CameraArmMode
import com.celpoint.core.common.model.PresenceDevice
import com.celpoint.core.common.model.PresenceStatus

/**
 * Máquina de decisão de presença por modo:
 * - ARMED / DISARMED explícitos
 * - AUTO_PRESENCE: desarma imediatamente ao detectar morador em casa e exige
 *   [gracePeriodSec] sem avistamentos antes de rearmar (evita falso disparo quando o Wi-Fi dorme).
 */
class PresenceEvaluator(
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val webhookStates = LinkedHashMap<String, Boolean>()
    private var lastLanMatches: List<String> = emptyList()
    private var lastSeenHomeMs: Long = 0L
    private var graceStartedAtMs: Long = 0L
    private var initializedAuto = false

    @Synchronized
    fun updateLanScan(matchedDeviceNames: List<String>, configuredDevices: List<PresenceDevice>) {
        lastLanMatches = matchedDeviceNames.distinct()
        val now = nowMs()
        if (!initializedAuto && configuredDevices.any { it.enabled }) {
            // Na primeira leitura com dispositivos cadastrados, dá um período de carência inicial
            initializedAuto = true
            if (lastSeenHomeMs == 0L) {
                lastSeenHomeMs = now
            }
        }
        if (lastLanMatches.isNotEmpty()) {
            lastSeenHomeMs = now
        }
    }

    @Synchronized
    fun onWebhook(deviceName: String, present: Boolean) {
        val clean = deviceName.trim()
        if (clean.isEmpty()) return
        webhookStates[clean] = present
        if (present) {
            lastSeenHomeMs = nowMs()
        }
    }

    @Synchronized
    fun evaluate(
        mode: CameraArmMode,
        configuredDevices: List<PresenceDevice>,
        gracePeriodSec: Int
    ): PresenceStatus {
        val now = nowMs()
        val webhookHome = webhookStates.filterValues { it }.keys.toList()
        val allHomeMatches = (lastLanMatches + webhookHome).distinct()

        return when (mode) {
            CameraArmMode.ARMED -> PresenceStatus(
                mode = mode,
                armed = true,
                homeDetected = allHomeMatches.isNotEmpty(),
                matchedDevices = allHomeMatches,
                lastSeenHomeMs = lastSeenHomeMs,
                reason = "Armada manualmente"
            )

            CameraArmMode.DISARMED -> PresenceStatus(
                mode = mode,
                armed = false,
                homeDetected = allHomeMatches.isNotEmpty(),
                matchedDevices = allHomeMatches,
                lastSeenHomeMs = lastSeenHomeMs,
                reason = "Desarmada manualmente"
            )

            CameraArmMode.AUTO_PRESENCE -> {
                val hasEnabledDevices = configuredDevices.any { it.enabled } || webhookStates.isNotEmpty()
                if (!hasEnabledDevices) {
                    return PresenceStatus(
                        mode = mode,
                        armed = true,
                        homeDetected = false,
                        matchedDevices = emptyList(),
                        lastSeenHomeMs = lastSeenHomeMs,
                        reason = "Auto (nenhum dispositivo cadastrado; armada por padrao)"
                    )
                }

                if (allHomeMatches.isNotEmpty()) {
                    return PresenceStatus(
                        mode = mode,
                        armed = false,
                        homeDetected = true,
                        matchedDevices = allHomeMatches,
                        lastSeenHomeMs = lastSeenHomeMs,
                        reason = "Desarmada — em casa: ${allHomeMatches.joinToString(", ")}"
                    )
                }

                if (!initializedAuto) {
                    initializedAuto = true
                    graceStartedAtMs = now
                    if (lastSeenHomeMs == 0L) lastSeenHomeMs = now
                }

                val referenceMs = maxOf(lastSeenHomeMs, graceStartedAtMs)
                val elapsedSec = ((now - referenceMs).coerceAtLeast(0L) / 1000L).toInt()
                val effectiveGrace = gracePeriodSec.coerceAtLeast(0)
                if (elapsedSec < effectiveGrace) {
                    val remaining = effectiveGrace - elapsedSec
                    PresenceStatus(
                        mode = mode,
                        armed = false,
                        homeDetected = false,
                        matchedDevices = emptyList(),
                        lastSeenHomeMs = lastSeenHomeMs,
                        reason = "Aguardando carencia de ausencia (${remaining}s)"
                    )
                } else {
                    PresenceStatus(
                        mode = mode,
                        armed = true,
                        homeDetected = false,
                        matchedDevices = emptyList(),
                        lastSeenHomeMs = lastSeenHomeMs,
                        reason = "Armada automaticamente (ninguem na rede)"
                    )
                }
            }
        }
    }
}
