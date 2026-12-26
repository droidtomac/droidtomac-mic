package com.droidtomac.mic.prefs

import android.content.Context
import java.util.Locale
import java.util.UUID

data class SavedEndpoint(
    val host: String,
    val port: String,
    val isManual: Boolean = false,
)

data class TrustedMac(
    val macIdHex: String,
    val authTokenHex: String,
    val displayName: String,
    val lastHost: String,
)

/**
 * Abstraction for trusted Mac persistence so pairing state-machine logic is JVM-testable.
 */
interface TrustedMacRepository {
    fun getOrCreateClientIdHex(): String
    fun getTokenFor(macIdHex: String?, host: String): String
    fun saveTrustedMac(macIdHex: String, authTokenHex: String, displayName: String, host: String)
    fun isTrustedMac(macIdHex: String?, host: String): Boolean
    fun removeTrustedMac(macIdHex: String)
    fun removeTrustedMacMatching(macIdHex: String?, host: String)
}

/**
 * Pure Kotlin JSON codec & lookup helper for [TrustedMac] records.
 * Avoids Android `org.json` runtime stubs so persistence logic runs cleanly in JVM unit tests.
 */
object TrustedMacStoreCodec {
    private val HEX_32_REGEX = Regex("^[0-9a-f]{32}$")
    private val ALL_ZEROS_32 = "0".repeat(32)

    fun normalizeNonZeroHex32(raw: String?): String? {
        val candidate = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (!HEX_32_REGEX.matches(candidate) || candidate == ALL_ZEROS_32) return null
        return candidate
    }

    fun generateClientIdHex(): String {
        while (true) {
            val candidate = UUID.randomUUID().toString().replace("-", "").lowercase(Locale.US)
            if (normalizeNonZeroHex32(candidate) != null) return candidate
        }
    }

    fun findTrustedMac(
        trustedMacs: Map<String, TrustedMac>,
        macIdHex: String?,
        host: String,
    ): TrustedMac? {
        val normalizedId = normalizeNonZeroHex32(macIdHex)
        if (normalizedId != null) {
            trustedMacs[normalizedId]?.let { return it }
        }
        val normalizedHost = host.trim()
        if (normalizedHost.isNotEmpty()) {
            return trustedMacs.values.firstOrNull {
                it.lastHost.equals(normalizedHost, ignoreCase = true)
            }
        }
        return null
    }

    fun encode(trustedMacs: Map<String, TrustedMac>): String {
        if (trustedMacs.isEmpty()) return "[]"
        val sb = StringBuilder(trustedMacs.size * 128)
        sb.append('[')
        var first = true
        for (mac in trustedMacs.values) {
            if (!first) sb.append(',')
            first = false
            sb.append('{')
            appendJsonField(sb, "macIdHex", mac.macIdHex, first = true)
            appendJsonField(sb, "authTokenHex", mac.authTokenHex, first = false)
            appendJsonField(sb, "displayName", mac.displayName, first = false)
            appendJsonField(sb, "lastHost", mac.lastHost, first = false)
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    fun decode(rawJson: String?): LinkedHashMap<String, TrustedMac> {
        val result = LinkedHashMap<String, TrustedMac>()
        if (rawJson.isNullOrBlank()) return result
        val parser = MinimalJsonParser(rawJson)
        val objects = runCatching { parser.parseObjectArray() }.getOrNull() ?: return result
        for (obj in objects) {
            val macId = normalizeNonZeroHex32(obj["macIdHex"]) ?: continue
            val token = normalizeNonZeroHex32(obj["authTokenHex"]) ?: continue
            val displayName = obj["displayName"].orEmpty().trim()
            val lastHost = obj["lastHost"].orEmpty().trim()
            result[macId] = TrustedMac(
                macIdHex = macId,
                authTokenHex = token,
                displayName = displayName,
                lastHost = lastHost,
            )
        }
        return result
    }

    private fun appendJsonField(sb: StringBuilder, key: String, value: String, first: Boolean) {
        if (!first) sb.append(',')
        appendJsonString(sb, key)
        sb.append(':')
        appendJsonString(sb, value)
    }

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private class MinimalJsonParser(private val input: String) {
        private var pos = 0

        fun parseObjectArray(): List<Map<String, String>> {
            val list = mutableListOf<Map<String, String>>()
            skipWhitespace()
            if (pos >= input.length || input[pos] != '[') return emptyList()
            pos++
            skipWhitespace()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (pos < input.length) {
                skipWhitespace()
                list.add(parseStringObject())
                skipWhitespace()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < input.length && input[pos] == ']') {
                    pos++
                    break
                }
                break
            }
            return list
        }

        private fun parseStringObject(): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            skipWhitespace()
            if (pos >= input.length || input[pos] != '{') return map
            pos++
            skipWhitespace()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (pos < input.length) {
                skipWhitespace()
                val key = parseString() ?: break
                skipWhitespace()
                if (pos >= input.length || input[pos] != ':') break
                pos++
                skipWhitespace()
                val value = parseString() ?: break
                map[key] = value
                skipWhitespace()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < input.length && input[pos] == '}') {
                    pos++
                    break
                }
                break
            }
            return map
        }

        private fun parseString(): String? {
            if (pos >= input.length || input[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= input.length) return null
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) return null
                                val code = input.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            return null
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) {
                pos++
            }
        }
    }
}

class EndpointPreferences(context: Context) : TrustedMacRepository {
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

    override fun getOrCreateClientIdHex(): String {
        val existing = TrustedMacStoreCodec.normalizeNonZeroHex32(prefs.getString(KEY_CLIENT_ID_HEX, null))
        if (existing != null) return existing
        val generated = TrustedMacStoreCodec.generateClientIdHex()
        prefs.edit().putString(KEY_CLIENT_ID_HEX, generated).apply()
        return generated
    }

    fun loadTrustedMacs(): Map<String, TrustedMac> =
        TrustedMacStoreCodec.decode(prefs.getString(KEY_TRUSTED_MACS_JSON, null))

    override fun getTokenFor(macIdHex: String?, host: String): String =
        TrustedMacStoreCodec.findTrustedMac(loadTrustedMacs(), macIdHex, host)?.authTokenHex.orEmpty()

    override fun saveTrustedMac(
        macIdHex: String,
        authTokenHex: String,
        displayName: String,
        host: String,
    ) {
        val normalizedId = TrustedMacStoreCodec.normalizeNonZeroHex32(macIdHex) ?: return
        val normalizedToken = TrustedMacStoreCodec.normalizeNonZeroHex32(authTokenHex) ?: return
        val updated = TrustedMacStoreCodec.decode(prefs.getString(KEY_TRUSTED_MACS_JSON, null))
        updated[normalizedId] = TrustedMac(
            macIdHex = normalizedId,
            authTokenHex = normalizedToken,
            displayName = displayName.trim(),
            lastHost = host.trim(),
        )
        prefs.edit()
            .putString(KEY_TRUSTED_MACS_JSON, TrustedMacStoreCodec.encode(updated))
            .apply()
    }

    override fun isTrustedMac(macIdHex: String?, host: String): Boolean =
        TrustedMacStoreCodec.findTrustedMac(loadTrustedMacs(), macIdHex, host) != null

    override fun removeTrustedMac(macIdHex: String) {
        val normalizedId = TrustedMacStoreCodec.normalizeNonZeroHex32(macIdHex) ?: return
        val updated = TrustedMacStoreCodec.decode(prefs.getString(KEY_TRUSTED_MACS_JSON, null))
        if (updated.remove(normalizedId) != null) {
            prefs.edit()
                .putString(KEY_TRUSTED_MACS_JSON, TrustedMacStoreCodec.encode(updated))
                .apply()
        }
    }

    override fun removeTrustedMacMatching(macIdHex: String?, host: String) {
        val updated = TrustedMacStoreCodec.decode(prefs.getString(KEY_TRUSTED_MACS_JSON, null))
        var changed = false
        val normalizedId = TrustedMacStoreCodec.normalizeNonZeroHex32(macIdHex)
        if (normalizedId != null && updated.remove(normalizedId) != null) {
            changed = true
        }
        val normalizedHost = host.trim()
        if (!changed && normalizedHost.isNotEmpty()) {
            val matchingKeys = updated.values
                .filter { it.lastHost.equals(normalizedHost, ignoreCase = true) }
                .map { it.macIdHex }
            for (key in matchingKeys) {
                if (updated.remove(key) != null) {
                    changed = true
                }
            }
        }
        if (changed) {
            prefs.edit()
                .putString(KEY_TRUSTED_MACS_JSON, TrustedMacStoreCodec.encode(updated))
                .apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "droidtomac_endpoint_prefs"
        private const val KEY_HOST = "manual_host"
        private const val KEY_PORT = "manual_port"
        private const val KEY_IS_MANUAL = "endpoint_is_manual"
        private const val KEY_FIRST_TIME_TIP_DISMISSED = "first_time_tip_dismissed"
        private const val KEY_MIC_PERMISSION_PERMANENTLY_DENIED = "mic_permission_permanently_denied"
        private const val KEY_CLIENT_ID_HEX = "client_id_hex"
        private const val KEY_TRUSTED_MACS_JSON = "trusted_macs_json"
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
