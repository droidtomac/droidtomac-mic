package com.droidmic.android.prefs

import android.content.Context

data class SavedEndpoint(
    val host: String,
    val port: String,
)

class EndpointPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): SavedEndpoint {
        val host = prefs.getString(KEY_HOST, "") ?: ""
        val port = prefs.getString(KEY_PORT, DEFAULT_PORT) ?: DEFAULT_PORT
        return SavedEndpoint(host = host, port = port)
    }

    fun save(host: String, port: String) {
        prefs.edit()
            .putString(KEY_HOST, host.trim())
            .putString(KEY_PORT, port.trim())
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "droidmic_endpoint_prefs"
        private const val KEY_HOST = "manual_host"
        private const val KEY_PORT = "manual_port"
        const val DEFAULT_PORT = "48000"
    }
}
