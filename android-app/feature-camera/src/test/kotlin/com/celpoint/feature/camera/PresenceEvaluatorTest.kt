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
        val evaluator = PresenceEvaluator(nowMs = { now })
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

    @Test
    fun webhookExitAfterTwoHoursHonorsFullGracePeriod() {
        var now = 1_000_000L
        val evaluator = PresenceEvaluator(nowMs = { now })
        val devices = listOf(PresenceDevice("Pixel Casa", "192.168.1.50"))

        evaluator.onWebhook("Pixel Casa", present = true)
        assertFalse(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 180).armed)

        // Passam-se 2 horas sem novos eventos de chegada
        now += 2L * 3_600_000L
        assertFalse(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 180).armed)

        // Saida via webhook deve iniciar a carencia completa (180s) a partir da transicao
        evaluator.onWebhook("Pixel Casa", present = false)
        val rightAfterExit = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 180)
        assertFalse(rightAfterExit.armed)
        assertFalse(rightAfterExit.homeDetected)
        assertTrue(rightAfterExit.reason.contains("180s"))

        now += 179_000L
        assertFalse(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 180).armed)

        now += 1_000L
        assertTrue(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 180).armed)
    }

    @Test
    fun bootWithoutLanMatchesDoesNotFakeLastSeenHomeMs() {
        var now = 50_000L
        val evaluator = PresenceEvaluator(nowMs = { now })
        val devices = listOf(PresenceDevice("Pixel Casa", "192.168.1.50"))

        evaluator.updateLanScan(emptyList(), devices)
        val duringGrace = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 60)
        assertFalse(duringGrace.armed)
        assertEquals(0L, duringGrace.lastSeenHomeMs)

        now += 60_000L
        val afterGrace = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, gracePeriodSec = 60)
        assertTrue(afterGrace.armed)
        assertEquals(0L, afterGrace.lastSeenHomeMs)
    }

    @Test
    fun webhookOnlyExitWithoutConfiguredLanDevicesHonorsGraceAndClearsWebhookState() {
        var now = 100_000L
        val evaluator = PresenceEvaluator(nowMs = { now })

        // Sem dispositivos cadastrados: armado por padrao no boot
        assertTrue(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, emptyList(), gracePeriodSec = 120).armed)

        evaluator.onWebhook("Tasker", present = true)
        assertFalse(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, emptyList(), gracePeriodSec = 120).armed)

        now += 3_600_000L
        evaluator.onWebhook("Tasker", present = false)
        assertFalse(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, emptyList(), gracePeriodSec = 120).armed)

        now += 119_000L
        assertFalse(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, emptyList(), gracePeriodSec = 120).armed)

        now += 1_000L
        val armed = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, emptyList(), gracePeriodSec = 120)
        assertTrue(armed.armed)
        assertTrue(armed.matchedDevices.isEmpty())
    }

    @Test
    fun handlesMultiResidentOverlapDisableDevicesCaseInsensitiveAndDisarmedTransition() {
        var wall = 1_000_000L
        var mono = 10_000L
        var persisted: Map<String, String> = emptyMap()
        val evaluator = PresenceEvaluator(
            nowMs = { wall },
            monotonicMs = { mono },
            onWebhookStatesChanged = { persisted = it }
        )
        val devices = listOf(PresenceDevice("LanPhone", "192.168.1.50"))

        // LAN + Webhook simultâneos: saída de um mantém desarmada
        evaluator.updateLanScan(listOf("LanPhone"), devices)
        evaluator.onWebhook("Alice", present = true)
        assertTrue(persisted.containsKey("alice"))
        assertEquals(listOf("LanPhone", "Alice"), evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, 60).matchedDevices)

        // Saída case-insensitive ("alice" remove "Alice")
        evaluator.onWebhook("alice", present = false)
        assertTrue(persisted.isEmpty())
        val stillHome = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, 60)
        assertFalse(stillHome.armed)
        assertEquals(listOf("LanPhone"), stillHome.matchedDevices)

        // Desabilitar dispositivos LAN limpa lastLanMatches obsoleto imediatamente na avaliação
        val disabled = listOf(PresenceDevice("LanPhone", "192.168.1.50", enabled = false))
        assertTrue(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, disabled, 0).matchedDevices.isEmpty())

        // Webhook desconhecido ou vazio não reinicia carência
        mono += 60_000L
        assertTrue(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, disabled, 60).armed)
        evaluator.onWebhook("Desconhecido", present = false)
        evaluator.onWebhook("   ", present = true)
        assertTrue(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, disabled, 60).armed)

        // Transição DISARMED -> AUTO_PRESENCE concede nova carência quando ninguém está em casa
        evaluator.clearLanMatches()
        assertFalse(evaluator.evaluate(CameraArmMode.DISARMED, devices, 60).armed)
        val afterSwitch = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, 60)
        assertFalse(afterSwitch.armed)
        assertTrue(afterSwitch.reason.contains("60s"))

        // Salto retrógrado do relógio de parede (NTP) não quebra a carência monotônica
        wall -= 10_000_000L
        mono += 60_000L
        assertTrue(evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, devices, 60).armed)
    }

    @Test
    fun restoresPersistedWebhookStatesAfterRestart() {
        val evaluator = PresenceEvaluator(
            initialWebhookStates = mapOf("bob" to "Bob")
        )
        val status = evaluator.evaluate(CameraArmMode.AUTO_PRESENCE, emptyList(), gracePeriodSec = 120)
        assertFalse(status.armed)
        assertTrue(status.homeDetected)
        assertEquals(listOf("Bob"), status.matchedDevices)
    }
}
