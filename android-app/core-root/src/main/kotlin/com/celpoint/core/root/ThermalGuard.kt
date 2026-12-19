package com.celpoint.core.root

import com.celpoint.core.common.event.CelpointEvent
import com.celpoint.core.common.event.CelpointEventBus
import com.celpoint.core.common.model.ThermalLevel

class ThermalGuard(
    private val eventBus: CelpointEventBus,
    private val throttleThresholdC: Double = 40.0,
    private val criticalThresholdC: Double = 46.0,
    private val cooldownHysteresisC: Double = 2.0
) {
    @Volatile
    private var currentLevel: ThermalLevel = ThermalLevel.NORMAL

    fun current(): ThermalLevel = currentLevel

    fun evaluate(temperatureC: Double): ThermalLevel {
        val next = when (currentLevel) {
            ThermalLevel.NORMAL -> when {
                temperatureC >= criticalThresholdC -> ThermalLevel.CRITICAL
                temperatureC >= throttleThresholdC -> ThermalLevel.THROTTLE
                else -> ThermalLevel.NORMAL
            }
            ThermalLevel.THROTTLE -> when {
                temperatureC >= criticalThresholdC -> ThermalLevel.CRITICAL
                temperatureC < (throttleThresholdC - cooldownHysteresisC) -> ThermalLevel.NORMAL
                else -> ThermalLevel.THROTTLE
            }
            ThermalLevel.CRITICAL -> when {
                temperatureC < (throttleThresholdC - cooldownHysteresisC) -> ThermalLevel.NORMAL
                temperatureC < (criticalThresholdC - cooldownHysteresisC) -> ThermalLevel.THROTTLE
                else -> ThermalLevel.CRITICAL
            }
        }

        if (next != currentLevel) {
            val prev = currentLevel
            currentLevel = next
            eventBus.emit(
                CelpointEvent.ThermalLevelChanged(
                    previous = prev,
                    current = next,
                    temperatureC = temperatureC
                )
            )
        }
        return currentLevel
    }
}
