package com.celpoint.feature.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveMotionDetectorTest {
    private fun uniformGrid(value: Float): FloatArray = FloatArray(64 * 48) { value }

    @Test
    fun detectsRealMotionRejectsGlobalLightSwitchAndRespectsMask() {
        val detector = AdaptiveMotionDetector().apply { sensitivity = 5 }

        // Warmup de 8 frames
        repeat(8) {
            val res = detector.analyzeGrid(uniformGrid(40f))
            assertTrue(res.warmingUp)
            assertFalse(res.triggered)
        }

        // Mudanca global uniforme (+120 em toda a cena) e cancelada por meanDiff sem falso alarme
        val uniformShift = detector.analyzeGrid(uniformGrid(160f))
        assertFalse(uniformShift.triggered)

        // Flash/sombra parcial cobrindo >65% dos pixels -> dispara globalLightReset
        val partialFlash = FloatArray(64 * 48) { idx -> if (idx < (64 * 48 * 3) / 4) 220f else 40f }
        val lightSwitch = detector.analyzeGrid(partialFlash)
        assertFalse(lightSwitch.triggered)
        assertTrue(lightSwitch.globalLightReset)

        // Estabiliza no novo cenario e simula movimento localizado (10% do frame) por 2 frames seguidos -> dispara
        val steady = uniformGrid(160f)
        detector.analyzeGrid(steady)
        val withPerson = uniformGrid(160f)
        for (y in 10..25) {
            for (x in 10..30) {
                withPerson[y * 64 + x] = 20f
            }
        }
        val hit1 = detector.analyzeGrid(withPerson)
        assertFalse(hit1.triggered) // precisa de 2 frames consecutivos
        val hit2 = detector.analyzeGrid(withPerson)
        assertTrue(hit2.triggered)

        // Mascara cobrindo toda a cena ignora o movimento
        val allIgnored = (0 until (16 * 12)).toSet()
        detector.setMask(MotionMask.DetectorMask(16, 12, allIgnored))
        val masked = detector.analyzeGrid(uniformGrid(0f))
        assertFalse(masked.triggered)
    }
}
