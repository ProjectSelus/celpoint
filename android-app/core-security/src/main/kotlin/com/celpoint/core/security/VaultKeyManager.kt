package com.celpoint.core.security

import java.util.Arrays
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class VaultLockedException(message: String = "Cofre trancado. Desbloqueie com a senha mestra.") :
    IllegalStateException(message)

class VaultKeyManager(private val vaultSalt: ByteArray) {
    init {
        require(vaultSalt.size >= 16) { "vaultSalt must be at least 16 bytes." }
    }

    @Volatile
    private var rawKeyBytes: ByteArray? = null

    @Volatile
    private var secretKey: SecretKey? = null

    @Synchronized
    fun unlockWithPassword(password: String, iterations: Int = 310_000) {
        val spec = PBEKeySpec(password.toCharArray(), vaultSalt, iterations, 256)
        val derived = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        rawKeyBytes?.let { Arrays.fill(it, 0.toByte()) }
        rawKeyBytes = derived
        secretKey = SecretKeySpec(derived, "AES")
    }

    @Synchronized
    fun lock() {
        rawKeyBytes?.let { Arrays.fill(it, 0.toByte()) }
        rawKeyBytes = null
        secretKey = null
    }

    fun isUnlocked(): Boolean = secretKey != null

    fun requireKey(): SecretKey = secretKey ?: throw VaultLockedException()
}
