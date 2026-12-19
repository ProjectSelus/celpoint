package com.celpoint.feature.camera

import com.celpoint.core.common.model.SensorTelemetry
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Analisador puro (JVM) para tamper via acelerômetro e baixa luminosidade (TYPE_LIGHT).
 */
class SensorGuard(
    private val tamperCooldownMs: Long = 30_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private var ambientLux: Float? = null
    private var lowLightActive = false
    private var accelDeltaG = 0f
    private var tamperHitCount = 0
    private var lastTamperHitAtMs = 0L
    private var tamperTriggeredAtMs: Long? = null

    /**
     * Avalia leitura do acelerômetro em m/s² e retorna `true` se disparar um novo evento de tamper.
     */
    @Synchronized
    fun onAccelerometer(x: Float, y: Float, z: Float, sensitivityG: Float): Boolean {
        val now = nowMs()
        val norm = sqrt(x * x + y * y + z * z)
        val deltaG = abs(norm - EARTH_GRAVITY) / EARTH_GRAVITY
        accelDeltaG = deltaG

        val thresholdG = sensitivityG.coerceIn(0.3f, 8.0f)
        if (deltaG >= thresholdG) {
            if (now - lastTamperHitAtMs > 2_000L) {
                tamperHitCount = 1
            } else {
                tamperHitCount++
            }
            lastTamperHitAtMs = now
            val prevTriggered = tamperTriggeredAtMs
            val cooldownElapsed = prevTriggered == null || (now - prevTriggered) >= tamperCooldownMs
            if (tamperHitCount >= 2 && cooldownElapsed) {
                tamperTriggeredAtMs = now
                tamperHitCount = 0
                return true
            }
        } else if (now - lastTamperHitAtMs > 2_000L) {
            tamperHitCount = 0
        }
        return false
    }

    /**
     * Avalia sensor TYPE_LIGHT com histerese (desliga apenas em 1.5x o limiar).
     * Retorna `true` se houve transição de estado claro <-> escuro.
     */
    @Synchronized
    fun onLightLux(lux: Float, thresholdLux: Float): Boolean {
        ambientLux = lux
        val threshold = thresholdLux.coerceAtLeast(1.0f)
        val prev = lowLightActive
        lowLightActive = when {
            !prev && lux < threshold -> true
            prev && lux >= threshold * 1.5f -> false
            else -> prev
        }
        return prev != lowLightActive
    }

    @Synchronized
    fun snapshot(): SensorTelemetry = SensorTelemetry(
        ambientLux = ambientLux,
        lowLightActive = lowLightActive,
        tamperTriggeredAtMs = tamperTriggeredAtMs,
        accelDeltaG = accelDeltaG
    )

    companion object {
        private const val EARTH_GRAVITY = 9.80665f
    }
}
