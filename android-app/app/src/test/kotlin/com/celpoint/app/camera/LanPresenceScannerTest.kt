package com.celpoint.app.camera

import com.celpoint.core.common.model.PresenceDevice
import com.celpoint.core.root.CommandExecutor
import com.celpoint.core.root.ShellResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class LanPresenceScannerTest {
    private fun fakeExecutor(stdoutLines: List<String>, exitCode: Int = 0): CommandExecutor = object : CommandExecutor {
        override fun isRootAvailable(): Boolean = true
        override fun exec(command: String): ShellResult =
            if (command == "ip neigh show") {
                ShellResult(exitCode = exitCode, stdout = stdoutLines, stderr = emptyList())
            } else {
                ShellResult(exitCode = 1, stdout = emptyList(), stderr = emptyList())
            }

        override fun fileExists(path: String): Boolean = false
        override fun readFile(path: String): String? = null
        override fun writeFile(path: String, value: String): Boolean = false
    }

    @Test
    fun normalizesHyphenatedMacAndExactIpTokens() {
        val emptyArp = Files.createTempFile("celpoint-arp", ".txt").toFile()
        try {
            val scanner = LanPresenceScanner(
                commandExecutor = fakeExecutor(
                    listOf(
                        "",
                        "192.168.1.20 dev wlan0 lladdr aa:bb:cc:dd:ee:ff REACHABLE",
                        "192.168.1.30 dev wlan0 lladdr 11:22:33:44:55:66 DELAY",
                        "192.168.1.31 dev wlan0 lladdr 22:33:44:55:66:77 FAILED",
                        "192.168.1.32 dev wlan0 INCOMPLETE"
                    )
                ),
                procArpFile = emptyArp,
                ipReachabilityProbe = { false }
            )
            val matched = scanner.scanPresentDevices(
                listOf(
                    PresenceDevice("MacHifen", "AA-BB-CC-DD-EE-FF"),
                    PresenceDevice("IpDois", "192.168.1.2"),
                    PresenceDevice("IpVinte", "192.168.1.20"),
                    PresenceDevice("FailedMac", "22:33:44:55:66:77"),
                    PresenceDevice("Disabled", "192.168.1.30", enabled = false)
                )
            )
            assertEquals(listOf("MacHifen", "IpVinte"), matched)
        } finally {
            emptyArp.delete()
        }
    }

    @Test
    fun ipNeighStaleOverridesProcNetArpFlags0x2AndRequiresActiveProbe() {
        val arpFile = Files.createTempFile("celpoint-arp-conflict", ".txt").toFile()
        val probedIps = ArrayList<String>()
        try {
            arpFile.writeText(
                "IP address       HW type     Flags       HW address            Mask     Device\n" +
                    "192.168.1.50     0x1         0x2         aa:bb:cc:dd:ee:01     *        wlan0\n"
            )
            val scanner = LanPresenceScanner(
                commandExecutor = fakeExecutor(
                    listOf("192.168.1.50 dev wlan0 lladdr aa:bb:cc:dd:ee:01 STALE")
                ),
                procArpFile = arpFile,
                ipReachabilityProbe = { ip ->
                    probedIps += ip
                    false
                }
            )
            val matched = scanner.scanPresentDevices(
                listOf(PresenceDevice("MoradorSaiu", "AA-BB-CC-DD-EE-01"))
            )
            assertTrue("ip neigh STALE must override /proc/net/arp 0x2", matched.isEmpty())
            assertEquals(listOf("192.168.1.50"), probedIps)
        } finally {
            arpFile.delete()
        }
    }

    @Test
    fun procNetArpFallbackRequiresProbeFor0x2EntriesAndRejectsInvalidIpv4() {
        val arpFile = Files.createTempFile("celpoint-arp-fallback", ".txt").toFile()
        val probedIps = ArrayList<String>()
        try {
            arpFile.writeText(
                "IP address       HW type     Flags       HW address            Mask     Device\n" +
                    "192.168.1.60     0x1         0x2         aa:bb:cc:dd:ee:09     *        wlan0\n"
            )
            val scanner = LanPresenceScanner(
                commandExecutor = fakeExecutor(emptyList(), exitCode = 1),
                procArpFile = arpFile,
                ipReachabilityProbe = { ip ->
                    probedIps += ip
                    ip == "192.168.1.60"
                }
            )
            val matched = scanner.scanPresentDevices(
                listOf(
                    PresenceDevice("MacFallback", "aa:bb:cc:dd:ee:09"),
                    PresenceDevice("BadOctet", "999.999.999.999"),
                    PresenceDevice("Loopback", "127.0.0.1"),
                    PresenceDevice("Unspecified", "0.0.0.0"),
                    PresenceDevice("Octal", "010.000.000.001"),
                    PresenceDevice("Ipv6", "fe80::1")
                )
            )
            assertEquals(listOf("MacFallback"), matched)
            assertEquals(listOf("192.168.1.60"), probedIps)
            assertFalse(LanPresenceScanner.isValidLanIpv4("999.999.999.999"))
            assertFalse(LanPresenceScanner.isValidLanIpv4("127.0.0.1"))
            assertFalse(LanPresenceScanner.isValidLanIpv4("0.0.0.0"))
            assertFalse(LanPresenceScanner.isValidLanIpv4("010.000.000.001"))
            assertTrue(LanPresenceScanner.isValidLanIpv4("192.168.1.60"))
        } finally {
            arpFile.delete()
        }
    }

    @Test
    fun revalidatesStaleMacEntriesViaReachabilityProbe() {
        val emptyArp = Files.createTempFile("celpoint-arp-stale", ".txt").toFile()
        val probedIps = ArrayList<String>()
        try {
            val scanner = LanPresenceScanner(
                commandExecutor = fakeExecutor(
                    listOf(
                        "192.168.1.50 dev wlan0 lladdr aa:bb:cc:dd:ee:01 STALE",
                        "192.168.1.51 dev wlan0 lladdr aa:bb:cc:dd:ee:02 STALE"
                    )
                ),
                procArpFile = emptyArp,
                ipReachabilityProbe = { ip ->
                    probedIps += ip
                    ip == "192.168.1.50"
                }
            )
            val matched = scanner.scanPresentDevices(
                listOf(
                    PresenceDevice("MoradorPresente", "AA-BB-CC-DD-EE-01"),
                    PresenceDevice("MoradorAusente", "aa:bb:cc:dd:ee:02")
                )
            )
            assertEquals(listOf("MoradorPresente"), matched)
            assertTrue(probedIps.contains("192.168.1.50"))
            assertTrue(probedIps.contains("192.168.1.51"))
        } finally {
            emptyArp.delete()
        }
    }
}
