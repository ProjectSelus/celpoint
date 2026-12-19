package com.celpoint.app.camera

import com.celpoint.core.common.model.PresenceDevice
import com.celpoint.core.root.CommandExecutor
import java.io.File
import java.net.InetAddress

/**
 * Scanner passivo na LAN com comparação exata por tokens (evitando falsos positivos
 * por substring entre `.2` e `.20`) e filtro por estados ativos (`REACHABLE|DELAY|PROBE|0x2`).
 */
class LanPresenceScanner(
    private val commandExecutor: CommandExecutor
) {
    fun scanPresentDevices(devices: List<PresenceDevice>): List<String> {
        val activeDevices = devices.filter { it.enabled && it.ipOrMac.isNotBlank() }
        if (activeDevices.isEmpty()) return emptyList()

        val neighEntries = readNeighborEntries()
        val matched = ArrayList<String>()

        for (device in activeDevices) {
            val target = device.ipOrMac.trim()
            if (IPV4_REGEX.matches(target)) {
                val inArpActive = neighEntries.any { it.ip == target && it.isActiveState }
                val reachable = if (inArpActive) {
                    true
                } else {
                    runCatching { InetAddress.getByName(target).isReachable(900) }.getOrDefault(false)
                }
                if (reachable) {
                    matched += device.name.ifBlank { target }
                }
            } else {
                val macNorm = target.lowercase()
                val inArpActive = neighEntries.any { it.mac == macNorm && it.isActiveState }
                if (inArpActive) {
                    matched += device.name.ifBlank { target }
                }
            }
        }
        return matched.distinct()
    }

    private data class NeighborEntry(
        val ip: String,
        val mac: String?,
        val isActiveState: Boolean
    )

    private fun readNeighborEntries(): List<NeighborEntry> {
        val out = ArrayList<NeighborEntry>()
        val procLines = runCatching { File("/proc/net/arp").readLines() }.getOrDefault(emptyList())
        for (line in procLines.drop(1)) {
            val cols = line.trim().split(WHITESPACE_REGEX)
            if (cols.size >= 4) {
                val ip = cols[0]
                val flags = cols[2].lowercase()
                val mac = cols[3].lowercase()
                if (mac != "00:00:00:00:00:00") {
                    out += NeighborEntry(ip = ip, mac = mac, isActiveState = (flags == "0x2"))
                }
            }
        }
        val cmdRes = runCatching { commandExecutor.exec("ip neigh show") }.getOrNull()
        if (cmdRes?.isSuccess == true) {
            for (line in cmdRes.stdout) {
                val cols = line.trim().split(WHITESPACE_REGEX)
                if (cols.isEmpty()) continue
                val ip = cols[0]
                val lladdrIdx = cols.indexOf("lladdr")
                val mac = if (lladdrIdx >= 0 && lladdrIdx + 1 < cols.size) {
                    cols[lladdrIdx + 1].lowercase()
                } else {
                    null
                }
                val state = cols.lastOrNull()?.uppercase().orEmpty()
                val active = state == "REACHABLE" || state == "DELAY" || state == "PROBE"
                out += NeighborEntry(ip = ip, mac = mac, isActiveState = active)
            }
        }
        return out
    }

    companion object {
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
}
