package com.celpoint.app.config

import android.content.Context
import android.util.Base64
import com.celpoint.core.common.model.AlertChannelConfig
import com.celpoint.core.common.model.CameraConfig
import com.celpoint.core.common.model.ChargePolicyConfig
import com.celpoint.core.security.TokenManager
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom

class AndroidConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("celpoint_prefs", Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun getOrCreateTokenSecret(): ByteArray {
        val existing = prefs.getString(KEY_TOKEN_SECRET, null)
        if (existing != null) {
            return Base64.decode(existing, Base64.NO_WRAP)
        }
        val generated = TokenManager.generateSecretKey()
        prefs.edit().putString(KEY_TOKEN_SECRET, Base64.encodeToString(generated, Base64.NO_WRAP)).apply()
        return generated
    }

    @Synchronized
    fun getOrCreateKeystorePassword(): String {
        val existing = prefs.getString(KEY_STORE_PASSWORD, null)
        if (existing != null) return existing
        val generated = Base64.encodeToString(TokenManager.generateSecretKey(), Base64.NO_WRAP)
        prefs.edit().putString(KEY_STORE_PASSWORD, generated).apply()
        return generated
    }

    fun getPasswordHash(): String? = prefs.getString(KEY_PASSWORD_HASH, null)

    @Synchronized
    fun setPasswordHashIfAbsent(hash: String): Boolean {
        if (prefs.contains(KEY_PASSWORD_HASH)) return false
        prefs.edit().putString(KEY_PASSWORD_HASH, hash).commit()
        return true
    }

    fun getChargePolicy(): ChargePolicyConfig = ChargePolicyConfig(
        enabled = prefs.getBoolean(KEY_POLICY_ENABLED, true),
        minPercent = prefs.getInt(KEY_POLICY_MIN, 40),
        maxPercent = prefs.getInt(KEY_POLICY_MAX, 60)
    )

    fun saveChargePolicy(config: ChargePolicyConfig) {
        prefs.edit()
            .putBoolean(KEY_POLICY_ENABLED, config.enabled)
            .putInt(KEY_POLICY_MIN, config.minPercent)
            .putInt(KEY_POLICY_MAX, config.maxPercent)
            .apply()
    }

    fun getHttpPort(): Int = prefs.getInt(KEY_HTTP_PORT, 8080)
    fun getHttpsPort(): Int = prefs.getInt(KEY_HTTPS_PORT, 8443)

    @Synchronized
    fun getOrCreateVaultSalt(): ByteArray {
        val existing = prefs.getString(KEY_VAULT_SALT, null)
        if (existing != null) {
            return Base64.decode(existing, Base64.NO_WRAP)
        }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString(KEY_VAULT_SALT, Base64.encodeToString(salt, Base64.NO_WRAP)).apply()
        return salt
    }

    fun getVaultQuotaBytes(): Long = prefs.getLong(KEY_VAULT_QUOTA_BYTES, 10L * 1024L * 1024L * 1024L)

    fun saveVaultQuotaBytes(bytes: Long) {
        prefs.edit().putLong(KEY_VAULT_QUOTA_BYTES, bytes).apply()
    }

    @Synchronized
    fun getCameraConfig(): CameraConfig {
        val raw = prefs.getString(KEY_CAMERA_CONFIG, null) ?: return CameraConfig()
        return runCatching { json.decodeFromString<CameraConfig>(raw) }.getOrDefault(CameraConfig())
    }

    @Synchronized
    fun saveCameraConfig(config: CameraConfig) {
        prefs.edit().putString(KEY_CAMERA_CONFIG, json.encodeToString(config)).apply()
    }

    @Synchronized
    fun getAlertConfig(): AlertChannelConfig {
        val raw = prefs.getString(KEY_ALERT_CONFIG, null) ?: return AlertChannelConfig()
        return runCatching { json.decodeFromString<AlertChannelConfig>(raw) }.getOrDefault(AlertChannelConfig())
    }

    @Synchronized
    fun saveAlertConfig(config: AlertChannelConfig) {
        prefs.edit().putString(KEY_ALERT_CONFIG, json.encodeToString(config)).apply()
    }

    @Synchronized
    fun getOrCreateRtspPassword(): String {
        val existing = prefs.getString(KEY_RTSP_PASSWORD, null)
        if (!existing.isNullOrBlank()) return existing
        return rotateRtspPassword()
    }

    @Synchronized
    fun rotateRtspPassword(): String {
        val bytes = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val generated = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        prefs.edit().putString(KEY_RTSP_PASSWORD, generated).apply()
        return generated
    }

    companion object {
        private const val KEY_TOKEN_SECRET = "token_secret"
        private const val KEY_STORE_PASSWORD = "store_password"
        private const val KEY_PASSWORD_HASH = "password_hash"
        private const val KEY_POLICY_ENABLED = "charge_policy_enabled"
        private const val KEY_POLICY_MIN = "charge_policy_min"
        private const val KEY_POLICY_MAX = "charge_policy_max"
        private const val KEY_HTTP_PORT = "http_port"
        private const val KEY_HTTPS_PORT = "https_port"
        private const val KEY_VAULT_SALT = "vault_salt"
        private const val KEY_VAULT_QUOTA_BYTES = "vault_quota_bytes"
        private const val KEY_CAMERA_CONFIG = "camera_config_json"
        private const val KEY_ALERT_CONFIG = "alert_config_json"
        private const val KEY_RTSP_PASSWORD = "rtsp_password"
    }
}
