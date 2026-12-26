package com.droidtomac.mic.prefs

import android.content.Context

data class SavedEndpoint(
    val host: String,
    val port: String,
    val isManual: Boolean = false,
)

class EndpointPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): SavedEndpoint {
        val host = prefs.getString(KEY_HOST, "")
        val port = prefs.getString(KEY_PORT, DEFAULT_PORT)
        val normalized = normalizeLoadedEndpoint(host, port)
        val hasManualFlag = prefs.contains(KEY_IS_MANUAL)
        val isManual = if (hasManualFlag) {
            prefs.getBoolean(KEY_IS_MANUAL, false)
        } else {
            normalized.host.isNotEmpty()
        }
        return normalized.copy(isManual = isManual && normalized.host.isNotEmpty())
    }

    fun save(host: String, port: String, isManual: Boolean = true) {
        val trimmedHost = host.trim()
        prefs.edit()
            .putString(KEY_HOST, trimmedHost)
            .putString(KEY_PORT, port.trim())
            .putBoolean(KEY_IS_MANUAL, isManual && trimmedHost.isNotEmpty())
            .apply()
    }

    fun isFirstTimeTipDismissed(): Boolean =
        prefs.getBoolean(KEY_FIRST_TIME_TIP_DISMISSED, false)

    fun setFirstTimeTipDismissed(dismissed: Boolean) {
        prefs.edit()
            .putBoolean(KEY_FIRST_TIME_TIP_DISMISSED, dismissed)
            .apply()
    }

    fun isMicPermissionPermanentlyDenied(): Boolean =
        prefs.getBoolean(KEY_MIC_PERMISSION_PERMANENTLY_DENIED, false)

    fun setMicPermissionPermanentlyDenied(permanentlyDenied: Boolean) {
        prefs.edit()
            .putBoolean(KEY_MIC_PERMISSION_PERMANENTLY_DENIED, permanentlyDenied)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "droidtomac_endpoint_prefs"
        private const val KEY_HOST = "manual_host"
        private const val KEY_PORT = "manual_port"
        private const val KEY_IS_MANUAL = "endpoint_is_manual"
        private const val KEY_FIRST_TIME_TIP_DISMISSED = "first_time_tip_dismissed"
        private const val KEY_MIC_PERMISSION_PERMANENTLY_DENIED = "mic_permission_permanently_denied"
        const val DEFAULT_PORT = ""
        private const val LEGACY_DEFAULT_PORT = "48000"

        internal fun normalizeLoadedEndpoint(rawHost: String?, rawPort: String?): SavedEndpoint {
            val host = rawHost?.trim().orEmpty()
            val port = rawPort?.trim().orEmpty()
            // Avoid showing the old 48000 placeholder (easily confused with 48 kHz sample rate)
            // when no host has been saved yet.
            val normalizedPort = if (host.isEmpty() && port == LEGACY_DEFAULT_PORT) "" else port
            return SavedEndpoint(host = host, port = normalizedPort)
        }
    }
}
