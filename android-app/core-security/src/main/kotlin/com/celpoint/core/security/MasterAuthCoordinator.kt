package com.celpoint.core.security

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class AuthOutcome {
    SUCCESS,
    INVALID_PASSWORD,
    NOT_INITIALIZED,
    RATE_LIMITED
}

enum class WebDavAuthOutcome {
    AUTHORIZED,
    UNAUTHORIZED,
    VAULT_LOCKED,
    RATE_LIMITED
}

class MasterAuthCoordinator(
    private val vaultKeyManager: VaultKeyManager,
    private val loadPasswordHash: () -> String?,
    private val savePasswordHashIfAbsent: (String) -> Boolean,
    private val pbkdf2Iterations: Int = 310_000,
    private val nowMillisProvider: () -> Long = { System.currentTimeMillis() }
) {
    private data class AttemptWindow(
        var failures: Int = 0,
        var windowStartMs: Long = 0L,
        var lockedUntilMs: Long = 0L
    )

    private val ephemeralFastKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val attemptsByIp = ConcurrentHashMap<String, AttemptWindow>()

    @Volatile
    private var manuallyLocked: Boolean = false

    @Volatile
    private var cachedFastDigest: ByteArray? = null

    @Volatile
    private var cachedFastExpiresAtMs: Long = 0L

    fun isInitialized(): Boolean = loadPasswordHash() != null

    fun isManuallyLocked(): Boolean = manuallyLocked

    @Synchronized
    fun setupMasterPassword(password: String): Boolean {
        if (password.length < 8) return false
        val hash = PasswordHasher.hash(password, iterations = pbkdf2Iterations)
        if (!savePasswordHashIfAbsent(hash)) return false
        manuallyLocked = false
        vaultKeyManager.unlockWithPassword(password, iterations = pbkdf2Iterations)
        cacheFastCredential(password)
        return true
    }

    fun login(password: String, clientIp: String): AuthOutcome =
        verifyAndUnlockInternal(password, clientIp)

    fun unlockVault(password: String, clientIp: String): AuthOutcome =
        verifyAndUnlockInternal(password, clientIp)

    @Synchronized
    fun lockVault() {
        manuallyLocked = true
        cachedFastDigest = null
        cachedFastExpiresAtMs = 0L
        vaultKeyManager.lock()
    }

    fun verifyWebDavAccess(password: String, clientIp: String): WebDavAuthOutcome {
        if (isRateLimited(clientIp)) return WebDavAuthOutcome.RATE_LIMITED
        if (manuallyLocked) return WebDavAuthOutcome.VAULT_LOCKED

        val stored = loadPasswordHash() ?: return WebDavAuthOutcome.UNAUTHORIZED
        val now = nowMillisProvider()
        val cached = cachedFastDigest
        if (cached != null && now <= cachedFastExpiresAtMs) {
            if (MessageDigest.isEqual(hmacFast(password), cached)) {
                resetFailures(clientIp)
                if (!vaultKeyManager.isUnlocked()) {
                    synchronized(this) {
                        if (!manuallyLocked && !vaultKeyManager.isUnlocked()) {
                            vaultKeyManager.unlockWithPassword(password, iterations = pbkdf2Iterations)
                        }
                    }
                }
                return if (manuallyLocked) WebDavAuthOutcome.VAULT_LOCKED else WebDavAuthOutcome.AUTHORIZED
            }
        }

        return if (PasswordHasher.verify(password, stored)) {
            resetFailures(clientIp)
            synchronized(this) {
                if (manuallyLocked) return WebDavAuthOutcome.VAULT_LOCKED
                if (!vaultKeyManager.isUnlocked()) {
                    vaultKeyManager.unlockWithPassword(password, iterations = pbkdf2Iterations)
                }
                cacheFastCredential(password)
            }
            WebDavAuthOutcome.AUTHORIZED
        } else {
            recordFailure(clientIp)
            WebDavAuthOutcome.UNAUTHORIZED
        }
    }

    private fun verifyAndUnlockInternal(password: String, clientIp: String): AuthOutcome {
        if (isRateLimited(clientIp)) return AuthOutcome.RATE_LIMITED
        val stored = loadPasswordHash() ?: return AuthOutcome.NOT_INITIALIZED

        return if (PasswordHasher.verify(password, stored)) {
            resetFailures(clientIp)
            synchronized(this) {
                manuallyLocked = false
                if (!vaultKeyManager.isUnlocked()) {
                    vaultKeyManager.unlockWithPassword(password, iterations = pbkdf2Iterations)
                }
                cacheFastCredential(password)
            }
            AuthOutcome.SUCCESS
        } else {
            recordFailure(clientIp)
            AuthOutcome.INVALID_PASSWORD
        }
    }

    private fun cacheFastCredential(password: String) {
        cachedFastDigest = hmacFast(password)
        cachedFastExpiresAtMs = nowMillisProvider() + FAST_CACHE_TTL_MS
    }

    private fun hmacFast(password: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ephemeralFastKey, "HmacSHA256"))
        return mac.doFinal(password.toByteArray(StandardCharsets.UTF_8))
    }

    private fun isRateLimited(clientIp: String): Boolean {
        val win = attemptsByIp[clientIp] ?: return false
        val now = nowMillisProvider()
        synchronized(win) {
            return win.lockedUntilMs > now
        }
    }

    private fun recordFailure(clientIp: String) {
        val win = attemptsByIp.computeIfAbsent(clientIp) { AttemptWindow() }
        val now = nowMillisProvider()
        synchronized(win) {
            if (now - win.windowStartMs > ATTEMPT_WINDOW_MS) {
                win.failures = 0
                win.windowStartMs = now
            }
            win.failures += 1
            if (win.failures >= MAX_FAILURES) {
                win.lockedUntilMs = now + LOCKOUT_DURATION_MS
                win.failures = 0
            }
        }
    }

    private fun resetFailures(clientIp: String) {
        attemptsByIp.remove(clientIp)
    }

    companion object {
        private const val MAX_FAILURES = 5
        private const val ATTEMPT_WINDOW_MS = 60_000L
        private const val LOCKOUT_DURATION_MS = 30_000L
        private const val FAST_CACHE_TTL_MS = 10L * 60_000L
    }
}
