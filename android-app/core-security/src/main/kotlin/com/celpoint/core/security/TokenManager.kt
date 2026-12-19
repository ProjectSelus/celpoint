package com.celpoint.core.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Serializable
data class TokenClaims(
    val sub: String,
    val iat: Long,
    val exp: Long,
    val scope: String = TokenManager.SCOPE_ADMIN,
    val epoch: Long = 0L
)

class TokenManager(
    private val secretKey: ByteArray,
    private val ttlSeconds: Long = 86_400L,
    private val nowProvider: () -> Long = { System.currentTimeMillis() / 1000L }
) {
    init {
        require(secretKey.size >= 32) { "Token secret must be at least 32 bytes." }
    }

    private val currentEpoch = AtomicLong(0L)

    private val json = Json { ignoreUnknownKeys = true }
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder = Base64.getUrlDecoder()

    fun issue(subject: String = "admin"): String =
        issueWithScope(subject = subject, scope = SCOPE_ADMIN, ttlSeconds = ttlSeconds)

    fun issueScopedTicket(scope: String, ttlSeconds: Long = 60L, subject: String = "ticket"): String {
        require(scope != SCOPE_ADMIN) { "Scoped ticket cannot use admin scope." }
        return issueWithScope(subject = subject, scope = scope, ttlSeconds = ttlSeconds)
    }

    fun revokeAll() {
        currentEpoch.incrementAndGet()
    }

    private fun issueWithScope(subject: String, scope: String, ttlSeconds: Long): String {
        val now = nowProvider()
        val claims = TokenClaims(
            sub = subject,
            iat = now,
            exp = now + ttlSeconds,
            scope = scope,
            epoch = currentEpoch.get()
        )
        val payloadB64 = urlEncoder.encodeToString(json.encodeToString(claims).toByteArray(StandardCharsets.UTF_8))
        val sig = sign(payloadB64.toByteArray(StandardCharsets.US_ASCII))
        return "$payloadB64.${urlEncoder.encodeToString(sig)}"
    }

    fun verify(token: String, requiredScope: String = SCOPE_ADMIN): TokenClaims? {
        val dotIndex = token.indexOf('.')
        if (dotIndex <= 0 || dotIndex >= token.length - 1) return null
        val payloadB64 = token.substring(0, dotIndex)
        val sigB64 = token.substring(dotIndex + 1)

        val providedSig = runCatching { urlDecoder.decode(sigB64) }.getOrNull() ?: return null
        val expectedSig = sign(payloadB64.toByteArray(StandardCharsets.US_ASCII))
        if (!MessageDigest.isEqual(expectedSig, providedSig)) return null

        val claimsJson = runCatching {
            String(urlDecoder.decode(payloadB64), StandardCharsets.UTF_8)
        }.getOrNull() ?: return null
        val claims = runCatching { json.decodeFromString<TokenClaims>(claimsJson) }.getOrNull() ?: return null

        val now = nowProvider()
        if (now > claims.exp) return null
        if (claims.epoch != currentEpoch.get()) return null

        if (claims.scope != SCOPE_ADMIN && claims.scope != requiredScope) {
            return null
        }
        return claims
    }

    private fun sign(data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretKey, "HmacSHA256"))
        return mac.doFinal(data)
    }

    companion object {
        const val SCOPE_ADMIN = "admin"
        const val SCOPE_WS = "ws"
        const val SCOPE_CAMERA_LIVE = "camera:live"
        fun fileScope(relativePath: String): String = "file:$relativePath"
        fun cameraMediaScope(kind: String, filename: String): String = "camera:$kind/$filename"
        fun generateSecretKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    }
}
