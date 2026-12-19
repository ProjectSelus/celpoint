package com.celpoint.feature.camera

import com.celpoint.core.common.model.CameraArmMode
import com.celpoint.core.common.model.PresenceDevice
import com.celpoint.core.common.model.PresenceStatus

/**
 * Máquina de decisão de presença por modo:
 * - ARMED / DISARMED explícitos
 * - AUTO_PRESENCE: desarma imediatamente ao detectar morador em casa e exige
 *   [gracePeriodSec] sem avistamentos (medido em relógio monotônico) antes de rearmar.
 */
class PresenceEvaluator(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicMs: () -> Long = nowMs,
    initialWebhookStates: Map<String, String> = emptyMap(),
    private val onWebhookStatesChanged: (Map<String, String>) -> Unit = {}
) {
    private val webhookStates = LinkedHashMap<String, String>()
    private var lastLanMatches: List<String> = emptyList()
    private var lastSeenHomeWallMs: Long = 0L
    private var lastSeenHomeMonoMs: Long = 0L
    private var graceStartedMonoMs: Long = 0L
    private var initializedAuto = false
    private var lastMode: CameraArmMode? = null

    init {
        for ((k, v) in initialWebhookStates) {
            if (webhookStates.size >= MAX_WEBHOOK_ENTRIES) break
            val display = v.trim().take(MAX_DEVICE_NAME_LEN)
            val normKey = k.trim().lowercase().take(MAX_DEVICE_NAME_LEN)
            if (display.isNotEmpty() && normKey.isNotEmpty()) {
                webhookStates[normKey] = display
            }
        }
    }

    @Synchronized
    fun clearLanMatches() {
        lastLanMatches = emptyList()
    }

    @Synchronized
    fun updateLanScan(matchedDeviceNames: List<String>, configuredDevices: List<PresenceDevice>) {
        lastLanMatches = matchedDeviceNames.distinct()
        val now = nowMs()
        val monoNow = monotonicMs()
        if (!initializedAuto && configuredDevices.any { it.enabled }) {
            // Na primeira leitura com dispositivos cadastrados, dá um período de carência inicial
            initializedAuto = true
            if (graceStartedMonoMs == 0L) {
                graceStartedMonoMs = monoNow
            }
        }
        if (lastLanMatches.isNotEmpty()) {
            lastSeenHomeWallMs = now
            lastSeenHomeMonoMs = monoNow
        }
    }

    @Synchronized
    fun onWebhook(deviceName: String, present: Boolean) {
        val clean = deviceName.trim().take(MAX_DEVICE_NAME_LEN)
        if (clean.isEmpty()) return
        val key = clean.lowercase()
        val now = nowMs()
        val monoNow = monotonicMs()
        if (present) {
            if (key !in webhookStates && webhookStates.size >= MAX_WEBHOOK_ENTRIES) {
                return
            }
            webhookStates[key] = clean
            lastSeenHomeWallMs = now
            lastSeenHomeMonoMs = monoNow
            onWebhookStatesChanged(LinkedHashMap(webhookStates))
        } else {
            val wasPresent = webhookStates.remove(key) != null
            if (wasPresent) {
                lastSeenHomeWallMs = now
                lastSeenHomeMonoMs = monoNow
                graceStartedMonoMs = monoNow
                initializedAuto = true
                onWebhookStatesChanged(LinkedHashMap(webhookStates))
            }
        }
    }

    @Synchronized
    fun evaluate(
        mode: CameraArmMode,
        configuredDevices: List<PresenceDevice>,
        gracePeriodSec: Int
    ): PresenceStatus {
        val monoNow = monotonicMs()
        val prevMode = lastMode
        lastMode = mode

        val enabledLanNames = configuredDevices
            .filter { it.enabled }
            .mapTo(HashSet()) { it.name.ifBlank { it.ipOrMac.trim() } }
        val activeLanMatches = if (enabledLanNames.isEmpty()) {
            emptyList()
        } else {
            lastLanMatches.filter { it in enabledLanNames }
        }
        val webhookHome = webhookStates.values.toList()
        val allHomeMatches = (activeLanMatches + webhookHome).distinct()

        return when (mode) {
            CameraArmMode.ARMED -> PresenceStatus(
                mode = mode,
                armed = true,
                homeDetected = allHomeMatches.isNotEmpty(),
                matchedDevices = allHomeMatches,
                lastSeenHomeMs = lastSeenHomeWallMs,
                reason = "Armada manualmente"
            )

            CameraArmMode.DISARMED -> PresenceStatus(
                mode = mode,
                armed = false,
                homeDetected = allHomeMatches.isNotEmpty(),
                matchedDevices = allHomeMatches,
                lastSeenHomeMs = lastSeenHomeWallMs,
                reason = "Desarmada manualmente"
            )

            CameraArmMode.AUTO_PRESENCE -> {
                val hasEnabledDevices = configuredDevices.any { it.enabled } || webhookStates.isNotEmpty()
                if (!hasEnabledDevices) {
                    val effectiveGrace = gracePeriodSec.coerceAtLeast(0).toLong()
                    val referenceMono = maxOf(lastSeenHomeMonoMs, graceStartedMonoMs)
                    if (referenceMono > 0L) {
                        val elapsedSec = (monoNow - referenceMono).coerceAtLeast(0L) / 1000L
                        if (elapsedSec < effectiveGrace) {
                            val remaining = effectiveGrace - elapsedSec
                            return PresenceStatus(
                                mode = mode,
                                armed = false,
                                homeDetected = false,
                                matchedDevices = emptyList(),
                                lastSeenHomeMs = lastSeenHomeWallMs,
                                reason = "Aguardando carencia de ausencia (${remaining}s)"
                            )
                        }
                    }
                    return PresenceStatus(
                        mode = mode,
                        armed = true,
                        homeDetected = false,
                        matchedDevices = emptyList(),
                        lastSeenHomeMs = lastSeenHomeWallMs,
                        reason = "Auto (nenhum dispositivo cadastrado; armada por padrao)"
                    )
                }

                if (allHomeMatches.isNotEmpty()) {
                    return PresenceStatus(
                        mode = mode,
                        armed = false,
                        homeDetected = true,
                        matchedDevices = allHomeMatches,
                        lastSeenHomeMs = lastSeenHomeWallMs,
                        reason = "Desarmada — em casa: ${allHomeMatches.joinToString(", ")}"
                    )
                }

                if (!initializedAuto || prevMode == CameraArmMode.DISARMED) {
                    initializedAuto = true
                    graceStartedMonoMs = monoNow
                }

                val referenceMono = maxOf(lastSeenHomeMonoMs, graceStartedMonoMs)
                val elapsedSec = (monoNow - referenceMono).coerceAtLeast(0L) / 1000L
                val effectiveGrace = gracePeriodSec.coerceAtLeast(0).toLong()
                if (elapsedSec < effectiveGrace) {
                    val remaining = effectiveGrace - elapsedSec
                    PresenceStatus(
                        mode = mode,
                        armed = false,
                        homeDetected = false,
                        matchedDevices = emptyList(),
                        lastSeenHomeMs = lastSeenHomeWallMs,
                        reason = "Aguardando carencia de ausencia (${remaining}s)"
                    )
                } else {
                    PresenceStatus(
                        mode = mode,
                        armed = true,
                        homeDetected = false,
                        matchedDevices = emptyList(),
                        lastSeenHomeMs = lastSeenHomeWallMs,
                        reason = "Armada automaticamente (ninguem na rede)"
                    )
                }
            }
        }
    }

    companion object {
        const val MAX_WEBHOOK_ENTRIES = 32
        const val MAX_DEVICE_NAME_LEN = 64
    }
}
