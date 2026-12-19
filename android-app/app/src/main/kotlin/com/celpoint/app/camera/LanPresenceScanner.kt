package com.celpoint.app.camera

import com.celpoint.core.common.model.PresenceDevice
import com.celpoint.core.root.CommandExecutor
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Scanner passivo na LAN com comparação exata por tokens (evitando falsos positivos
 * por substring entre `.2` e `.20`), validação estrita de IPv4/MAC e `ip neigh show`
 * como fonte autoritativa (evitando falso positivo de `/proc/net/arp` flag `0x2` para `STALE`).
 */
class LanPresenceScanner(
    private val commandExecutor: CommandExecutor,
    private val procArpFile: File = File("/proc/net/arp"),
    private val ipReachabilityProbe: (String) -> Boolean = { ip -> defaultIpProbe(ip) }
) {
    fun scanPresentDevices(devices: List<PresenceDevice>): List<String> {
        val activeDevices = devices.filter { it.enabled && it.ipOrMac.isNotBlank() }
        if (activeDevices.isEmpty()) return emptyList()

        val neighEntries = readNeighborEntries()
        val probeCache = HashMap<String, Boolean>()
        val matched = ArrayList<String>()

        fun probeOnce(ip: String): Boolean = probeCache.getOrPut(ip) {
            if (!isValidLanIpv4(ip)) false else ipReachabilityProbe(ip)
        }

        for (device in activeDevices) {
            val target = device.ipOrMac.trim()
            if (isValidLanIpv4(target)) {
                val inArpActive = neighEntries.any { it.ip == target && it.isActiveState }
                val reachable = if (inArpActive) true else probeOnce(target)
                if (reachable) {
                    matched += device.name.ifBlank { target }
                }
            } else if (isValidMac(target)) {
                val macNorm = normalizeMac(target)
                val inArpActive = neighEntries.any { it.mac == macNorm && it.isActiveState }
                val reachable = if (inArpActive) {
                    true
                } else {
                    neighEntries.any {
                        it.mac == macNorm &&
                            it.state == "STALE" &&
                            isValidLanIpv4(it.ip) &&
                            probeOnce(it.ip)
                    }
                }
                if (reachable) {
                    matched += device.name.ifBlank { target }
                }
            }
        }
        return matched.distinct()
    }

    private data class NeighborEntry(
        val ip: String,
        val mac: String?,
        val state: String,
        val isActiveState: Boolean
    )

    private fun readNeighborEntries(): List<NeighborEntry> {
        val cmdRes = runCatching { commandExecutor.exec("ip neigh show") }.getOrNull()
        if (cmdRes?.isSuccess == true) {
            val ipNeighEntries = ArrayList<NeighborEntry>()
            for (line in cmdRes.stdout) {
                if (line.isBlank()) continue
                val cols = line.trim().split(WHITESPACE_REGEX)
                if (cols.isEmpty()) continue
                val ip = cols[0]
                val lladdrIdx = cols.indexOf("lladdr")
                val mac = if (lladdrIdx >= 0 && lladdrIdx + 1 < cols.size) {
                    normalizeMac(cols[lladdrIdx + 1])
                } else {
                    null
                }
                val state = cols.lastOrNull()?.uppercase().orEmpty()
                val active = state == "REACHABLE" || state == "DELAY" || state == "PROBE"
                ipNeighEntries += NeighborEntry(ip = ip, mac = mac, state = state, isActiveState = active)
            }
            if (ipNeighEntries.isNotEmpty()) {
                return ipNeighEntries
            }
        }

        // Fallback: no Linux, /proc/net/arp reporta 0x2 (ATF_COM) mesmo para entradas STALE;
        // tratamos como STALE para exigir revalidação ativa via ipReachabilityProbe.
        val out = ArrayList<NeighborEntry>()
        val procLines = runCatching { procArpFile.readLines() }.getOrDefault(emptyList())
        for (line in procLines.drop(1)) {
            if (line.isBlank()) continue
            val cols = line.trim().split(WHITESPACE_REGEX)
            if (cols.size >= 4) {
                val ip = cols[0]
                val flags = cols[2].lowercase()
                val mac = normalizeMac(cols[3])
                if (flags == "0x2" && mac != "00:00:00:00:00:00" && isValidMac(mac)) {
                    out += NeighborEntry(
                        ip = ip,
                        mac = mac,
                        state = "STALE",
                        isActiveState = false
                    )
                }
            }
        }
        return out
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val MAC_REGEX = Regex("""^[0-9a-f]{2}(:[0-9a-f]{2}){5}$""")
        private val DECIMAL_OCTET_REGEX = Regex("""^(0|[1-9]\d{0,2})$""")

        fun normalizeMac(raw: String): String = raw.trim().replace('-', ':').lowercase()

        fun isValidMac(raw: String): Boolean = MAC_REGEX.matches(normalizeMac(raw))

        fun isValidLanIpv4(raw: String): Boolean {
            val parts = raw.trim().split('.')
            if (parts.size != 4) return false
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (!DECIMAL_OCTET_REGEX.matches(p)) return false
                val v = p.toIntOrNull() ?: return false
                if (v !in 0..255) return false
                octets[i] = v
            }
            val first = octets[0]
            if (first == 0 || first == 127 || first >= 224) return false
            return true
        }

        private fun defaultIpProbe(ip: String): Boolean {
            if (!isValidLanIpv4(ip)) return false
            if (runCatching { InetAddress.getByName(ip).isReachable(900) }.getOrDefault(false)) {
                return true
            }
            return runCatching {
                val proc = ProcessBuilder("/system/bin/ping", "-n", "-c", "1", "-W", "1", ip)
                    .redirectErrorStream(true)
                    .start()
                val finished = proc.waitFor(1_200L, TimeUnit.MILLISECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    false
                } else {
                    proc.exitValue() == 0
                }
            }.getOrDefault(false)
        }
    }
}
