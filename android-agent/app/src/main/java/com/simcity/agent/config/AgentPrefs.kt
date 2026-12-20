package com.simcity.agent.config

import android.content.Context
import java.util.UUID

/**
 * SharedPreferences persistence for user-supplied server URL, Bearer API token,
 * stable device ID, and the latest local self-test summary.
 */
class AgentPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE,
    )

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "")?.trim().orEmpty()
        set(value) {
            prefs.edit().putString(KEY_SERVER_URL, value.trim()).apply()
        }

    var apiToken: String
        get() = prefs.getString(KEY_API_TOKEN, "")?.trim().orEmpty()
        set(value) {
            prefs.edit().putString(KEY_API_TOKEN, value.trim()).apply()
        }

    var deviceId: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_ID, null)?.trim()
            if (!existing.isNullOrEmpty()) return existing
            val generated = "android-${UUID.randomUUID().toString().take(8)}"
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
            return generated
        }
        set(value) {
            val clean = value.trim()
            if (clean.isNotEmpty()) {
                prefs.edit().putString(KEY_DEVICE_ID, clean).apply()
            }
        }

    var lastSelfTestSummary: String
        get() = prefs.getString(KEY_LAST_SELF_TEST, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_LAST_SELF_TEST, value).apply()
        }

    var oledShieldEnabled: Boolean
        get() = prefs.getBoolean(KEY_OLED_SHIELD_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_OLED_SHIELD_ENABLED, value).apply()
        }

    var statusHudEnabled: Boolean
        get() = prefs.getBoolean(KEY_STATUS_HUD_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_STATUS_HUD_ENABLED, value).apply()
        }

    fun allocateNextSeqId(): Long = synchronized(seqLock) {
        val next = prefs.getLong(KEY_LAST_SEQ_ID, 0L).coerceAtLeast(0L) + 1L
        prefs.edit().putLong(KEY_LAST_SEQ_ID, next).apply()
        next
    }

    companion object {
        private val seqLock = Any()
        private const val PREFS_NAME = "simcity_agent_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_API_TOKEN = "api_token"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_LAST_SELF_TEST = "last_self_test"
        private const val KEY_OLED_SHIELD_ENABLED = "oled_shield_enabled"
        private const val KEY_STATUS_HUD_ENABLED = "status_hud_enabled"
        private const val KEY_LAST_SEQ_ID = "last_seq_id"
    }
}
