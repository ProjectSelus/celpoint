package com.celpoint.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MasterAuthCoordinatorTest {

    @Test
    fun rateLimitingBlocksBruteForceAndResetsAfterWindow() {
        var clock = 1_000_000L
        var storedHash: String? = null
        val keyMgr = VaultKeyManager(ByteArray(16) { 5 })
        val auth = MasterAuthCoordinator(
            vaultKeyManager = keyMgr,
            loadPasswordHash = { storedHash },
            savePasswordHashIfAbsent = { hash ->
                if (storedHash != null) false else {
                    storedHash = hash
                    true
                }
            },
            pbkdf2Iterations = 10_000,
            nowMillisProvider = { clock }
        )

        assertTrue(auth.setupMasterPassword("SenhaForte1"))

        repeat(5) {
            assertEquals(AuthOutcome.INVALID_PASSWORD, auth.login("errada", "192.168.1.50"))
        }
        // 6th attempt is rate-limited even with valid password
        assertEquals(AuthOutcome.RATE_LIMITED, auth.login("SenhaForte1", "192.168.1.50"))
        assertEquals(WebDavAuthOutcome.RATE_LIMITED, auth.verifyWebDavAccess("SenhaForte1", "192.168.1.50"))

        // Different IP is not blocked
        assertEquals(AuthOutcome.SUCCESS, auth.login("SenhaForte1", "192.168.1.51"))

        // After 30s lockout expires
        clock += 31_000L
        assertEquals(AuthOutcome.SUCCESS, auth.login("SenhaForte1", "192.168.1.50"))
    }

    @Test
    fun manualLockPreventsSilentWebDavAutoUnlockUntilExplicitUnlock() {
        var storedHash: String? = null
        val keyMgr = VaultKeyManager(ByteArray(16) { 9 })
        val auth = MasterAuthCoordinator(
            vaultKeyManager = keyMgr,
            loadPasswordHash = { storedHash },
            savePasswordHashIfAbsent = { hash ->
                if (storedHash != null) false else {
                    storedHash = hash
                    true
                }
            },
            pbkdf2Iterations = 10_000
        )

        assertTrue(auth.setupMasterPassword("SenhaForte1"))
        assertEquals(WebDavAuthOutcome.AUTHORIZED, auth.verifyWebDavAccess("SenhaForte1", "127.0.0.1"))
        // Fast-path cache succeeds
        assertEquals(WebDavAuthOutcome.AUTHORIZED, auth.verifyWebDavAccess("SenhaForte1", "127.0.0.1"))

        auth.lockVault()
        assertFalse(keyMgr.isUnlocked())
        assertTrue(auth.isManuallyLocked())
        assertEquals(WebDavAuthOutcome.VAULT_LOCKED, auth.verifyWebDavAccess("SenhaForte1", "127.0.0.1"))
        assertFalse(keyMgr.isUnlocked())

        // Explicit unlock restores both vault and WebDAV access
        assertEquals(AuthOutcome.SUCCESS, auth.unlockVault("SenhaForte1", "127.0.0.1"))
        assertTrue(keyMgr.isUnlocked())
        assertFalse(auth.isManuallyLocked())
        assertEquals(WebDavAuthOutcome.AUTHORIZED, auth.verifyWebDavAccess("SenhaForte1", "127.0.0.1"))
    }
}
