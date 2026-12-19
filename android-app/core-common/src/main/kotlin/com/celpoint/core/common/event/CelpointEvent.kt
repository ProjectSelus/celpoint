package com.celpoint.core.common.event

import com.celpoint.core.common.model.ChargePolicyConfig
import com.celpoint.core.common.model.ThermalLevel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

sealed interface CelpointEvent {
    val timestampMs: Long

    data class PowerSourceChanged(
        val onBattery: Boolean,
        val batteryPercent: Int,
        override val timestampMs: Long = System.currentTimeMillis()
    ) : CelpointEvent

    data class ThermalLevelChanged(
        val previous: ThermalLevel,
        val current: ThermalLevel,
        val temperatureC: Double,
        override val timestampMs: Long = System.currentTimeMillis()
    ) : CelpointEvent

    data class ChargePolicyUpdated(
        val policy: ChargePolicyConfig,
        override val timestampMs: Long = System.currentTimeMillis()
    ) : CelpointEvent

    data class ChargeActionApplied(
        val chargingEnabled: Boolean,
        val driverName: String,
        val batteryPercent: Int,
        override val timestampMs: Long = System.currentTimeMillis()
    ) : CelpointEvent

    data class CameraEventDetected(
        val eventId: String,
        val eventType: String,
        val labels: List<String>,
        val summary: String,
        override val timestampMs: Long = System.currentTimeMillis()
    ) : CelpointEvent

    data class CameraArmStateChanged(
        val armed: Boolean,
        val reason: String,
        override val timestampMs: Long = System.currentTimeMillis()
    ) : CelpointEvent

    data class TamperDetected(
        val accelDeltaG: Float,
        override val timestampMs: Long = System.currentTimeMillis()
    ) : CelpointEvent

    data class LowLightStateChanged(
        val lowLightActive: Boolean,
        val lux: Float,
        override val timestampMs: Long = System.currentTimeMillis()
    ) : CelpointEvent
}

class CelpointEventBus {
    private val _events = MutableSharedFlow<CelpointEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<CelpointEvent> = _events.asSharedFlow()

    fun emit(event: CelpointEvent): Boolean = _events.tryEmit(event)
}
