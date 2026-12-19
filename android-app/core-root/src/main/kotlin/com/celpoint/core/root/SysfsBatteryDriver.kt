package com.celpoint.core.root

import com.celpoint.core.common.model.RootStatus

data class SysfsCandidate(
    val name: String,
    val path: String,
    val pauseValue: String,
    val resumeValue: String
)

class SysfsBatteryDriver(private val executor: CommandExecutor) {
    private val sysfsCandidates = listOf(
        // Prefer battery-isolation / pass-through nodes first (keep USB rail online for UPS detection)
        SysfsCandidate(
            name = "charging_enabled",
            path = "/sys/class/power_supply/battery/charging_enabled",
            pauseValue = "0",
            resumeValue = "1"
        ),
        SysfsCandidate(
            name = "battery_charging_enabled",
            path = "/sys/class/power_supply/battery/battery_charging_enabled",
            pauseValue = "0",
            resumeValue = "1"
        ),
        SysfsCandidate(
            name = "mmi_charging_enable",
            path = "/sys/class/power_supply/battery/mmi_charging_enable",
            pauseValue = "0",
            resumeValue = "1"
        ),
        SysfsCandidate(
            name = "oplus_mmi_charging_enable",
            path = "/sys/class/oplus_chg/battery/mmi_charging_enable",
            pauseValue = "0",
            resumeValue = "1"
        ),
        SysfsCandidate(
            name = "batt_slate_mode",
            path = "/sys/class/power_supply/battery/batt_slate_mode",
            pauseValue = "1",
            resumeValue = "0"
        ),
        // Fallback: USB input-suspend nodes (may cut VBUS on some PMICs)
        SysfsCandidate(
            name = "input_suspend",
            path = "/sys/class/power_supply/battery/input_suspend",
            pauseValue = "1",
            resumeValue = "0"
        ),
        SysfsCandidate(
            name = "usb_input_suspend",
            path = "/sys/class/power_supply/usb/input_suspend",
            pauseValue = "1",
            resumeValue = "0"
        )
    )

    private val externalPowerNodes = listOf(
        "/sys/class/power_supply/usb/online",
        "/sys/class/power_supply/usb/present",
        "/sys/class/power_supply/ac/online"
    )

    @Volatile
    private var activeSysfs: SysfsCandidate? = null

    @Volatile
    private var accAvailable: Boolean = false

    fun probe(): RootStatus {
        val hasRoot = executor.isRootAvailable()
        if (!hasRoot) {
            activeSysfs = null
            accAvailable = false
            return RootStatus(rootAvailable = false, detectedDriver = null, probedNodes = emptyList())
        }

        val foundNodes = mutableListOf<String>()
        var chosen: SysfsCandidate? = null

        for (candidate in sysfsCandidates) {
            if (executor.fileExists(candidate.path)) {
                foundNodes.add(candidate.path)
                if (chosen == null) {
                    chosen = candidate
                }
            }
        }

        val hasAcc = executor.exec("which acc").isSuccess
        if (hasAcc) {
            foundNodes.add("acc (Magisk CLI)")
        }

        activeSysfs = chosen
        accAvailable = hasAcc

        val driverName = chosen?.name ?: if (hasAcc) "acc_cli" else null
        return RootStatus(
            rootAvailable = true,
            detectedDriver = driverName,
            probedNodes = foundNodes
        )
    }

    fun currentDriverName(): String? =
        activeSysfs?.name ?: if (accAvailable) "acc_cli" else null

    fun readExternalPowerOnline(): Boolean? {
        if (!executor.isRootAvailable()) return null
        for (node in externalPowerNodes) {
            val raw = executor.readFile(node)?.trim() ?: continue
            if (raw == "1") return true
            if (raw == "0") return false
        }
        return null
    }

    fun setChargingEnabled(enabled: Boolean): Boolean {
        if (!executor.isRootAvailable()) return false

        val sysfs = activeSysfs
        if (sysfs != null) {
            val value = if (enabled) sysfs.resumeValue else sysfs.pauseValue
            return executor.writeFile(sysfs.path, value)
        }

        if (accAvailable) {
            val cmd = if (enabled) "acc -e" else "acc -d"
            return executor.exec(cmd).isSuccess
        }

        return false
    }
}
