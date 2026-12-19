package com.celpoint.feature.vault

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class WebDavLock(
    val token: String,
    val path: String,
    val owner: String,
    val depth: String,
    val expiresAtMs: Long
)

class WebDavLockManager {
    private val locks = ConcurrentHashMap<String, WebDavLock>()
    private val tokenRegex = Regex("""opaquelocktoken:[A-Za-z0-9-]+""")

    fun pruneExpired(nowMs: Long = System.currentTimeMillis()) {
        locks.entries.removeIf { it.value.expiresAtMs < nowMs }
    }

    fun activeLock(normalizedPath: String): WebDavLock? {
        val lock = locks[normalizedPath] ?: return null
        if (lock.expiresAtMs < System.currentTimeMillis()) {
            locks.remove(normalizedPath)
            return null
        }
        return lock
    }

    fun isLockedByOther(normalizedPath: String, ifHeader: String?): Boolean {
        val lock = activeLock(normalizedPath) ?: return false
        if (ifHeader.isNullOrBlank()) return true
        val tokensInHeader = tokenRegex.findAll(ifHeader).map { it.value }.toSet()
        return lock.token !in tokensInHeader
    }

    /**
     * Returns null if [normalizedPath] already holds an active lock and the caller
     * did not present its matching token in [ifHeader] (caller must return 423 Locked).
     */
    fun createOrRefresh(
        normalizedPath: String,
        owner: String,
        depth: String,
        timeoutSeconds: Long,
        ifHeader: String?
    ): WebDavLock? {
        pruneExpired()
        val existing = activeLock(normalizedPath)
        if (existing != null) {
            val tokens = ifHeader?.let { hdr -> tokenRegex.findAll(hdr).map { it.value }.toSet() }.orEmpty()
            if (existing.token !in tokens) {
                return null
            }
            val refreshed = existing.copy(expiresAtMs = System.currentTimeMillis() + timeoutSeconds * 1000L)
            locks[normalizedPath] = refreshed
            return refreshed
        }
        val created = WebDavLock(
            token = "opaquelocktoken:${UUID.randomUUID()}",
            path = normalizedPath,
            owner = owner,
            depth = depth,
            expiresAtMs = System.currentTimeMillis() + timeoutSeconds * 1000L
        )
        locks[normalizedPath] = created
        return created
    }

    fun removeByPath(normalizedPath: String) {
        locks.remove(normalizedPath)
    }

    fun moveLock(srcPath: String, destPath: String) {
        val existing = locks.remove(srcPath) ?: return
        locks[destPath] = existing.copy(path = destPath)
    }

    fun removeByTokenHeader(lockTokenHeader: String?): Boolean {
        if (lockTokenHeader.isNullOrBlank()) return false
        val token = tokenRegex.find(lockTokenHeader)?.value ?: lockTokenHeader.trim('<', '>', ' ')
        val key = locks.entries.firstOrNull { it.value.token == token }?.key ?: return false
        locks.remove(key)
        return true
    }
}
