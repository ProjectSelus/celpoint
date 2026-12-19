package com.celpoint.core.root

import com.celpoint.core.common.event.CelpointEvent
import com.celpoint.core.common.event.CelpointEventBus
import com.celpoint.core.common.model.ChargeControlState
import com.celpoint.core.common.model.ChargePolicyConfig
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeCommandExecutor(
    var rooted: Boolean = true,
    val files: MutableMap<String, String> = mutableMapOf(
        "/sys/class/power_supply/battery/input_suspend" to "0"
    )
) : CommandExecutor {
    override fun isRootAvailable(): Boolean = rooted

    override fun exec(command: String): ShellResult = ShellResult(exitCode = 1)

    override fun fileExists(path: String): Boolean = files.containsKey(path)

    override fun readFile(path: String): String? = files[path]

    override fun writeFile(path: String, value: String): Boolean {
        if (!rooted || !files.containsKey(path)) return false
        files[path] = value
        return true
    }
}

class BatteryChargeControllerTest {

    @Test
    fun hysteresisPausesAtMaxHoldsInMiddleAndResumesAtMin() {
        val fakeExec = FakeCommandExecutor()
        val driver = SysfsBatteryDriver(fakeExec)
        val bus = CelpointEventBus()
        val controller = BatteryChargeController(driver, bus)

        val status = controller.refreshRootStatus()
        assertTrue(status.rootAvailable)
        assertEquals("input_suspend", status.detectedDriver)

        val policy = ChargePolicyConfig(enabled = true, minPercent = 40, maxPercent = 60)

        // At 50% initially: charging normally
        assertEquals(ChargeControlState.CHARGING, controller.evaluate(50, isPlugged = true, policy))
        assertEquals("0", fakeExec.files["/sys/class/power_supply/battery/input_suspend"])

        // Hits 60%: pauses charging
        assertEquals(ChargeControlState.PAUSED_BY_POLICY, controller.evaluate(60, isPlugged = true, policy))
        assertEquals("1", fakeExec.files["/sys/class/power_supply/battery/input_suspend"])
        assertTrue(controller.isPausedByPolicy())

        // Drops to 50%: holds pause (hysteresis)
        assertEquals(ChargeControlState.PAUSED_BY_POLICY, controller.evaluate(50, isPlugged = false, policy))
        assertEquals("1", fakeExec.files["/sys/class/power_supply/battery/input_suspend"])
        assertTrue(controller.isPausedByPolicy())

        // Drops to 40%: resumes charging
        assertEquals(ChargeControlState.CHARGING, controller.evaluate(40, isPlugged = true, policy))
        assertEquals("0", fakeExec.files["/sys/class/power_supply/battery/input_suspend"])
        assertFalse(controller.isPausedByPolicy())
    }

    @Test
    fun unrootedDeviceDegradesGracefullyWithoutCrashing() {
        val fakeExec = FakeCommandExecutor(rooted = false)
        val driver = SysfsBatteryDriver(fakeExec)
        val bus = CelpointEventBus()
        val controller = BatteryChargeController(driver, bus)

        val status = controller.refreshRootStatus()
        assertFalse(status.rootAvailable)
        assertEquals(null, status.detectedDriver)

        val policy = ChargePolicyConfig(enabled = true, minPercent = 40, maxPercent = 60)
        assertEquals(ChargeControlState.UNSUPPORTED, controller.evaluate(85, isPlugged = true, policy))
        assertEquals(ChargeControlState.ON_BATTERY_UPS, controller.evaluate(85, isPlugged = false, policy))
    }

    @Test
    fun emitsPowerSourceChangedWhenUnpluggedOutsidePolicyPause() = runTest(UnconfinedTestDispatcher()) {
        val fakeExec = FakeCommandExecutor()
        val driver = SysfsBatteryDriver(fakeExec)
        val bus = CelpointEventBus()
        val controller = BatteryChargeController(driver, bus)
        controller.refreshRootStatus()

        val captured = mutableListOf<CelpointEvent>()
        val job = launch {
            bus.events.take(1).toList(captured)
        }

        val policy = ChargePolicyConfig(enabled = true, minPercent = 40, maxPercent = 60)
        controller.evaluate(50, isPlugged = true, policy)
        val state = controller.evaluate(49, isPlugged = false, policy)

        job.join()
        assertEquals(ChargeControlState.ON_BATTERY_UPS, state)
        assertEquals(1, captured.size)
        val evt = captured.first() as CelpointEvent.PowerSourceChanged
        assertTrue(evt.onBattery)
        assertEquals(49, evt.batteryPercent)
    }

    @Test
    fun detectsSamsungBattSlateModeAndTogglesCharging() {
        val fakeExec = FakeCommandExecutor(
            files = mutableMapOf("/sys/class/power_supply/battery/batt_slate_mode" to "0")
        )
        val controller = BatteryChargeController(SysfsBatteryDriver(fakeExec), CelpointEventBus())
        val status = controller.refreshRootStatus()
        assertEquals("batt_slate_mode", status.detectedDriver)

        val policy = ChargePolicyConfig(enabled = true, minPercent = 40, maxPercent = 60)
        assertEquals(ChargeControlState.PAUSED_BY_POLICY, controller.evaluate(60, isPlugged = true, policy))
        assertEquals("1", fakeExec.files["/sys/class/power_supply/battery/batt_slate_mode"])
        assertEquals(ChargeControlState.CHARGING, controller.evaluate(40, isPlugged = true, policy))
        assertEquals("0", fakeExec.files["/sys/class/power_supply/battery/batt_slate_mode"])
    }

    @Test
    fun detectsMotorolaMmiChargingEnableAndTogglesCharging() {
        val fakeExec = FakeCommandExecutor(
            files = mutableMapOf("/sys/class/power_supply/battery/mmi_charging_enable" to "1")
        )
        val controller = BatteryChargeController(SysfsBatteryDriver(fakeExec), CelpointEventBus())
        val status = controller.refreshRootStatus()
        assertEquals("mmi_charging_enable", status.detectedDriver)

        val policy = ChargePolicyConfig(enabled = true, minPercent = 40, maxPercent = 60)
        assertEquals(ChargeControlState.PAUSED_BY_POLICY, controller.evaluate(60, isPlugged = true, policy))
        assertEquals("0", fakeExec.files["/sys/class/power_supply/battery/mmi_charging_enable"])
        assertEquals(ChargeControlState.CHARGING, controller.evaluate(40, isPlugged = true, policy))
        assertEquals("1", fakeExec.files["/sys/class/power_supply/battery/mmi_charging_enable"])
    }

    @Test
    fun prefersPassThroughChargingEnabledOverInputSuspend() {
        val fakeExec = FakeCommandExecutor(
            files = mutableMapOf(
                "/sys/class/power_supply/battery/input_suspend" to "0",
                "/sys/class/power_supply/battery/charging_enabled" to "1"
            )
        )
        val controller = BatteryChargeController(SysfsBatteryDriver(fakeExec), CelpointEventBus())
        val status = controller.refreshRootStatus()
        assertEquals("charging_enabled", status.detectedDriver)
    }

    @Test
    fun reconcileOnStartupPreventsDeadlockAndExternalPowerDetectsUpsWhilePaused() = runTest(UnconfinedTestDispatcher()) {
        val fakeExec = FakeCommandExecutor(
            files = mutableMapOf(
                "/sys/class/power_supply/battery/input_suspend" to "1",
                "/sys/class/power_supply/usb/online" to "1"
            )
        )
        val bus = CelpointEventBus()
        val driver = SysfsBatteryDriver(fakeExec)
        val controller = BatteryChargeController(driver, bus)
        controller.refreshRootStatus()
        controller.reconcileOnStartup()
        assertEquals("0", fakeExec.files["/sys/class/power_supply/battery/input_suspend"])

        val captured = mutableListOf<CelpointEvent>()
        val job = launch { bus.events.take(2).toList(captured) }

        val policy = ChargePolicyConfig(enabled = true, minPercent = 40, maxPercent = 60)
        // Pause at 60% with AC online
        assertEquals(ChargeControlState.PAUSED_BY_POLICY, controller.evaluate(60, isPlugged = true, policy, externalPowerOnline = true))

        // Wall power lost at 55% while paused -> immediate UPS detection via externalPowerOnline=false
        assertEquals(ChargeControlState.ON_BATTERY_UPS, controller.evaluate(55, isPlugged = false, policy, externalPowerOnline = false))

        job.join()
        assertTrue(captured.any { it is CelpointEvent.PowerSourceChanged && it.onBattery && it.batteryPercent == 55 })
    }
}
