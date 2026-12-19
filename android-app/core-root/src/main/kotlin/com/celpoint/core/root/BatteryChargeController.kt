package com.celpoint.core.root

import com.celpoint.core.common.event.CelpointEvent
import com.celpoint.core.common.event.CelpointEventBus
import com.celpoint.core.common.model.ChargeControlState
import com.celpoint.core.common.model.ChargePolicyConfig
import com.celpoint.core.common.model.RootStatus

class BatteryChargeController(
    private val driver: SysfsBatteryDriver,
    private val eventBus: CelpointEventBus
) {
    @Volatile
    private var pausedByPolicy: Boolean = false

    @Volatile
    private var lastEffectivePlugged: Boolean? = null

    @Volatile
    private var rootStatus: RootStatus = RootStatus(rootAvailable = false)

    @Synchronized
    fun refreshRootStatus(): RootStatus {
        rootStatus = driver.probe()
        return rootStatus
    }

    @Synchronized
    fun reconcileOnStartup() {
        pausedByPolicy = false
        if (rootStatus.rootAvailable && rootStatus.detectedDriver != null) {
            driver.setChargingEnabled(true)
        }
    }

    fun currentRootStatus(): RootStatus = rootStatus

    fun isPausedByPolicy(): Boolean = pausedByPolicy

    @Synchronized
    fun forcePauseForThermal(levelPercent: Int): Boolean {
        if (!rootStatus.rootAvailable || rootStatus.detectedDriver == null) return false
        if (pausedByPolicy) return true
        val ok = driver.setChargingEnabled(false)
        if (ok) {
            pausedByPolicy = true
            eventBus.emit(
                CelpointEvent.ChargeActionApplied(
                    chargingEnabled = false,
                    driverName = rootStatus.detectedDriver ?: "unknown",
                    batteryPercent = levelPercent
                )
            )
        }
        return ok
    }

    @Synchronized
    fun evaluate(
        levelPercent: Int,
        isPlugged: Boolean,
        policy: ChargePolicyConfig,
        externalPowerOnline: Boolean? = null
    ): ChargeControlState {
        val effectivePlugged = externalPowerOnline ?: isPlugged
        val prevPlugged = lastEffectivePlugged
        val canDetectWhilePaused = externalPowerOnline != null

        if (prevPlugged != null && prevPlugged != effectivePlugged) {
            if (!effectivePlugged && (!pausedByPolicy || canDetectWhilePaused)) {
                eventBus.emit(CelpointEvent.PowerSourceChanged(onBattery = true, batteryPercent = levelPercent))
            } else if (effectivePlugged && (!pausedByPolicy || canDetectWhilePaused)) {
                eventBus.emit(CelpointEvent.PowerSourceChanged(onBattery = false, batteryPercent = levelPercent))
            }
        }
        if (!pausedByPolicy || canDetectWhilePaused) {
            lastEffectivePlugged = effectivePlugged
        }

        if (!rootStatus.rootAvailable || rootStatus.detectedDriver == null) {
            pausedByPolicy = false
            return if (!effectivePlugged) ChargeControlState.ON_BATTERY_UPS else ChargeControlState.UNSUPPORTED
        }

        val driverName = rootStatus.detectedDriver ?: "unknown"

        if (!policy.enabled) {
            if (pausedByPolicy) {
                if (driver.setChargingEnabled(true)) {
                    pausedByPolicy = false
                    eventBus.emit(CelpointEvent.ChargeActionApplied(true, driverName, levelPercent))
                }
            }
            return if (!effectivePlugged) ChargeControlState.ON_BATTERY_UPS else ChargeControlState.CHARGING
        }

        if (levelPercent >= policy.maxPercent && !pausedByPolicy && effectivePlugged) {
            if (driver.setChargingEnabled(false)) {
                pausedByPolicy = true
                eventBus.emit(CelpointEvent.ChargeActionApplied(false, driverName, levelPercent))
                return ChargeControlState.PAUSED_BY_POLICY
            }
        } else if (levelPercent <= policy.minPercent) {
            val wasPaused = pausedByPolicy
            if (wasPaused) {
                if (driver.setChargingEnabled(true)) {
                    pausedByPolicy = false
                    eventBus.emit(CelpointEvent.ChargeActionApplied(true, driverName, levelPercent))
                }
            } else {
                // Defensive resume in case a prior process left kernel charging disabled
                driver.setChargingEnabled(true)
            }

            if (!effectivePlugged && prevPlugged != false && wasPaused && !canDetectWhilePaused) {
                lastEffectivePlugged = false
                eventBus.emit(CelpointEvent.PowerSourceChanged(onBattery = true, batteryPercent = levelPercent))
            }
            return if (effectivePlugged) ChargeControlState.CHARGING else ChargeControlState.ON_BATTERY_UPS
        }

        return when {
            pausedByPolicy && !effectivePlugged && canDetectWhilePaused -> ChargeControlState.ON_BATTERY_UPS
            pausedByPolicy -> ChargeControlState.PAUSED_BY_POLICY
            !effectivePlugged -> ChargeControlState.ON_BATTERY_UPS
            else -> ChargeControlState.CHARGING
        }
    }
}
