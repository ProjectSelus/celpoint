package com.celpoint.core.root

import com.celpoint.core.common.event.CelpointEventBus
import com.celpoint.core.common.model.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class ThermalGuardTest {
    @Test
    fun thermalStateTransitionsRespectCooldownHysteresis() {
        val guard = ThermalGuard(CelpointEventBus())

        assertEquals(ThermalLevel.NORMAL, guard.evaluate(35.0))
        assertEquals(ThermalLevel.THROTTLE, guard.evaluate(40.0))
        // Stays THROTTLE until below 38.0°C (2°C hysteresis)
        assertEquals(ThermalLevel.THROTTLE, guard.evaluate(38.5))
        assertEquals(ThermalLevel.NORMAL, guard.evaluate(37.9))

        // Escalate to CRITICAL
        assertEquals(ThermalLevel.CRITICAL, guard.evaluate(46.0))
        // Stays CRITICAL at 44.5°C
        assertEquals(ThermalLevel.CRITICAL, guard.evaluate(44.5))
        // Drops to THROTTLE below 44.0°C
        assertEquals(ThermalLevel.THROTTLE, guard.evaluate(43.9))
    }
}
