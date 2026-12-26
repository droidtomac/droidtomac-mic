package com.droidtomac.mic.prefs

import android.content.Context

data class SavedEndpoint(
    val host: String,
    val port: String,
)

class EndpointPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): SavedEndpoint {
        val host = prefs.getString(KEY_HOST, "")
        val port = prefs.getString(KEY_PORT, DEFAULT_PORT)
        return normalizeLoadedEndpoint(host, port)
    }

    fun save(host: String, port: String) {
        prefs.edit()
            .putString(KEY_HOST, host.trim())
            .putString(KEY_PORT, port.trim())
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
