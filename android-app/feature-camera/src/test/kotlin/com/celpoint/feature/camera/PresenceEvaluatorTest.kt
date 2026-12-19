package com.celpoint.feature.camera

import com.celpoint.core.common.model.CameraArmMode
import com.celpoint.core.common.model.PresenceDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresenceEvaluatorTest {
    @Test
    fun autoPresenceDisarmsOnHomeAndWaitsGraceBeforeArming() {
        var now = 10_000L
        val evaluator = PresenceEvaluator { now }
        val devices = listOf(PresenceDevice("Meu Pixel", "192.168.1.50"))

        // Morador visto na rede -> desarma imediatamente
        evaluator.updateLanScan(listOf("Meu Pixel"), devices)
        val home = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 120)
        assertFalse(home.armed)
        assertTrue(home.homeDetected)

        // Saiu do Wi-Fi: dentro da carencia (60s < 120s) continua desarmada
        now += 60_000L
        evaluator.updateLanScan(emptyList(), devices)
        val grace = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 120)
        assertFalse(grace.armed)
        assertFalse(grace.homeDetected)

        // Apos passar carencia (>= 120s) -> arma automaticamente
        now += 65_000L
        val away = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 120)
        assertTrue(away.armed)

        // Webhook indica chegada -> desarma
        evaluator.onWebhook("Meu Pixel", present = true)
        val backHome = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 120)
        assertFalse(backHome.armed)
        assertEquals(listOf("Meu Pixel"), backHome.matchedDevices)

        // Modo manual ARMED sobrepoe presenca e DISARMED desarma
        assertTrue(evaluator.evaluate(CameraArmMode.ARMED, devices, 120).armed)
        assertFalse(evaluator.evaluate(CameraArmMode.DISARMED, devices, 120).armed)

        // evaluate() nao deve mutar lastSeenHomeMs quando chamado apenas para status
        val tsBefore = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, 0).lastSeenHomeMs
        now += 5_000L
        val tsAfter = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, 0).lastSeenHomeMs
        assertEquals(tsBefore, tsAfter)
    }
}
