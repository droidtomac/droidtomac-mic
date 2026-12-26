package com.droidmic.android.model

import com.droidmic.android.nativebridge.NativeContract
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import kotlin.math.log10

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
}

data class DiscoveredMac(
    val serviceName: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val sampleRate: Int = NativeContract.DEFAULT_SAMPLE_RATE,
    val channels: Int = 1,
    val frameSamples: Int = NativeContract.DEFAULT_FRAME_SAMPLES,
    val protocolVersion: Int = 1,
) {
    val endpoint: String
        get() = "$host:$port"

    companion object {
        /**
         * Parse mDNS TXT attributes specified in `docs/PROTOCOL.md`:
         *   `v=1`, `sr=48000`, `ch=1`, `frame=480`, `name=<Mac Display Name>`.
         */
        fun fromResolvedService(
            serviceName: String,
            host: String,
            port: Int,
            txtAttributes: Map<String, ByteArray?>,
        ): DiscoveredMac {
            fun txtString(key: String): String? =
                txtAttributes[key]?.let { bytes ->
                    String(bytes, StandardCharsets.UTF_8).trim().takeIf { it.isNotEmpty() }
                }

            val displayName = txtString("name") ?: serviceName.trim().ifEmpty { host }
            val sampleRate = txtString("sr")?.toIntOrNull()?.takeIf { it in 8_000..192_000 }
                ?: NativeContract.DEFAULT_SAMPLE_RATE
            val channels = txtString("ch")?.toIntOrNull()?.takeIf { it in 1..2 } ?: 1
            val frameSamples = txtString("frame")?.toIntOrNull()?.takeIf { it in 160..584 }
                ?: NativeContract.DEFAULT_FRAME_SAMPLES
            val version = txtString("v")?.toIntOrNull() ?: 1

            return DiscoveredMac(
                serviceName = serviceName,
                displayName = displayName,
                host = host,
                port = port,
                sampleRate = sampleRate,
                channels = channels,
                frameSamples = frameSamples,
                protocolVersion = version,
            )
        }

        /**
         * Select the best host address from mDNS resolution results:
         * prefer non-loopback IPv4, then any IPv4, then non-link-local IPv6, then first available.
         */
        fun selectPreferredHost(addresses: List<InetAddress>): String? {
            if (addresses.isEmpty()) return null
            val chosen = addresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?: addresses.firstOrNull { it is Inet4Address }
                ?: addresses.firstOrNull { !it.isLinkLocalAddress && !it.isLoopbackAddress }
                ?: addresses.first()
            return chosen.hostAddress?.substringBefore('%')
        }
    }
}

data class StreamingSnapshot(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val targetHost: String = "",
    val targetPort: Int = 0,
    val targetLabel: String = "",
    val isMuted: Boolean = false,
    val rms: Float = 0f,
    val peak: Float = 0f,
    val packetsSent: Long = 0L,
    val sendErrors: Long = 0L,
    val errorMessage: String? = null,
) {
    val isStreamingOrConnecting: Boolean
        get() = connectionState == ConnectionState.CONNECTED ||
            connectionState == ConnectionState.CONNECTING

    val displayTarget: String
        get() = when {
            targetLabel.isNotBlank() && targetHost.isNotBlank() && targetPort > 0 ->
                "$targetLabel ($targetHost:$targetPort)"
            targetHost.isNotBlank() && targetPort > 0 -> "$targetHost:$targetPort"
            else -> targetLabel
        }
}

object EndpointValidator {
    fun normalizeHost(raw: String): String = raw.trim()

    fun parsePort(raw: String): Int? {
        val port = raw.trim().toIntOrNull() ?: return null
        return port.takeIf { it in 1..65535 }
    }

    fun isValid(host: String, port: Int?): Boolean {
        val trimmed = host.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return false
        return port != null && port in 1..65535
    }

    /** Convert linear RMS amplitude (0..1) into dBFS clamped to [-60, 0], or null for silence. */
    fun linearToDbfs(linear: Float): Float? {
        if (linear <= 0.0001f) return null
        val db = (20.0 * log10(linear.toDouble())).toFloat()
        return db.coerceIn(-60f, 0f)
    }
}
