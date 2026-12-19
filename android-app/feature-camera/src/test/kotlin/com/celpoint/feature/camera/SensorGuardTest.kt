package com.celpoint.feature.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorGuardTest {
    @Test
    fun detectsTamperAfterTwoConsecutiveImpactsAndAppliesLightHysteresis() {
        var clock = 1_000L
        val guard = SensorGuard(tamperCooldownMs = 30_000L) { clock }

        // Repouso (~9.81 m/s2)
        assertFalse(guard.onAccelerometer(0f, 9.81f, 0f, sensitivityG = 1.5f))

        // Primeiro pico nao dispara sozinho
        assertFalse(guard.onAccelerometer(0f, 30f, 0f, sensitivityG = 1.5f))
        clock += 200L
        // Segundo pico dispara tamper
        assertTrue(guard.onAccelerometer(0f, 31f, 0f, sensitivityG = 1.5f))

        // Dentro do cooldown de 30s nao dispara novamente
        clock += 1_000L
        assertFalse(guard.onAccelerometer(0f, 35f, 0f, sensitivityG = 1.5f))
        clock += 200L
        assertFalse(guard.onAccelerometer(0f, 35f, 0f, sensitivityG = 1.5f))

        // Histerese de luz: limiar 10 lux
        assertTrue(guard.onLightLux(5f, thresholdLux = 10f))
        assertTrue(guard.snapshot().lowLightActive)
        // Em 12 lux (> 10 mas < 15) continua noturno
        assertFalse(guard.onLightLux(12f, thresholdLux = 10f))
        assertTrue(guard.snapshot().lowLightActive)
        // Em 16 lux (>= 1.5x) desativa modo noturno
        assertTrue(guard.onLightLux(16f, thresholdLux = 10f))
        assertFalse(guard.snapshot().lowLightActive)
    }
}
