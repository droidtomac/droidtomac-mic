package com.droidtomac.mic.model

import com.droidtomac.mic.nativebridge.NativeContract
import com.droidtomac.mic.prefs.TrustedMacStoreCodec
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import kotlin.math.log10

enum class ConnectionState {
    DISCONNECTED,
    PAIRING_REQUESTING,
    PAIRING_PIN_REQUIRED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR,
}

enum class PinError {
    INVALID_CODE,
}

sealed class StreamingError {
    data object InvalidEndpoint : StreamingError()
    data object MicPermissionRequired : StreamingError()
    data class NativeLibraryLoadFailed(val detail: String?) : StreamingError()
    data object NativeHandleAllocFailed : StreamingError()
    data class ConnectFailed(val nativeErrorCode: Int) : StreamingError()
    data object PairingCancelled : StreamingError()
    data object PairingTooManyAttempts : StreamingError()
    data object PairingTimedOut : StreamingError()
    data object PairingRevoked : StreamingError()
    data object MacDisconnected : StreamingError()
    data class MicrophoneInitFailed(val detail: String?) : StreamingError()
    data class AudioCaptureReadError(val errorCode: Int) : StreamingError()
    data class AudioCaptureFailed(val detail: String?) : StreamingError()
}

data class DiscoveredMac(
    val serviceName: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val macIdHex: String? = null,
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
         *   `v=1`, `id=<32-hex>`, `sr=48000`, `ch=1`, `frame=480`, `name=<Mac Display Name>`.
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
            val macIdHex = TrustedMacStoreCodec.normalizeNonZeroHex32(txtString("id"))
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
                macIdHex = macIdHex,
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
    val targetMacIdHex: String? = null,
    val isMuted: Boolean = false,
    val rms: Float = 0f,
    val peak: Float = 0f,
    val packetsSent: Long = 0L,
    val sendErrors: Long = 0L,
    val sessionStartedAtMs: Long = 0L,
    val error: StreamingError? = null,
    val pendingPinMacName: String = "",
    val pinError: PinError? = null,
    val pinRemainingAttempts: Int = 0,
    val isPinSubmitting: Boolean = false,
    val pinInvalidNonce: Int = 0,
) {
    val isPairing: Boolean
        get() = connectionState == ConnectionState.PAIRING_REQUESTING ||
            connectionState == ConnectionState.PAIRING_PIN_REQUIRED

    val isStreamingOrConnecting: Boolean
        get() = connectionState == ConnectionState.CONNECTED ||
            connectionState == ConnectionState.RECONNECTING ||
            connectionState == ConnectionState.CONNECTING ||
            isPairing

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

object PinInputHelper {
    const val PIN_LENGTH = 4

    fun sanitize(raw: String): String =
        raw.filter { it in '0'..'9' }.take(PIN_LENGTH)

    fun isComplete(pin: String): Boolean =
        pin.length == PIN_LENGTH && pin.all { it in '0'..'9' }
}

data class ResolvedConnectTarget(
    val host: String,
    val port: Int,
    val label: String,
    val macIdHex: String? = null,
    val autoSelectedMac: DiscoveredMac? = null,
)

sealed class MacSelectorDisplay {
    data object Searching : MacSelectorDisplay()
    data class SelectPrompt(val count: Int) : MacSelectorDisplay()
    data class Selected(val name: String, val otherCount: Int) : MacSelectorDisplay()
}

/**
 * Pure selection and fallback resolution logic connecting mDNS-discovered Macs,
 * trusted Mac persistence, and manual host/port fields.
 */
object MacEndpointResolver {

    /**
     * Decide whether an updated mDNS discovery list should auto-select a Mac:
     * 1. If the user's current selection matches a discovered Mac (by `macIdHex` or host),
     *    keep that Mac selected and update its host/port.
     * 2. If the user explicitly entered a manual host not in `discoveredMacs`, return null
     *    so manual input is never overwritten.
     * 3. If a trusted Mac is present in `discoveredMacs`, auto-select it (even when 2+ Macs exist).
     * 4. Else if exactly 1 Mac is discovered, auto-select it.
     * 5. Else (2+ untrusted Macs and no user pick yet), return null to leave unselected.
     */
    fun resolveAutoSelection(
        currentHost: String,
        currentPort: String,
        discoveredMacs: List<DiscoveredMac>,
        currentMacIdHex: String? = null,
        isManualEndpoint: Boolean = false,
        isTrusted: (DiscoveredMac) -> Boolean = { false },
    ): DiscoveredMac? {
        if (discoveredMacs.isEmpty()) return null

        val normalizedId = TrustedMacStoreCodec.normalizeNonZeroHex32(currentMacIdHex)
        if (normalizedId != null) {
            discoveredMacs.firstOrNull { it.macIdHex == normalizedId }?.let { return it }
        }

        val normalizedHost = EndpointValidator.normalizeHost(currentHost)
        val normalizedPort = currentPort.trim()
        if (normalizedHost.isNotEmpty()) {
            val sameHostMacs = discoveredMacs.filter { it.host.equals(normalizedHost, ignoreCase = true) }
            if (sameHostMacs.isNotEmpty()) {
                return sameHostMacs.firstOrNull { it.port.toString() == normalizedPort }
                    ?: sameHostMacs.first()
            }
            if (isManualEndpoint) {
                return null
            }
        }

        // No active matching selection (and no manual host override).
        discoveredMacs.firstOrNull(isTrusted)?.let { return it }
        if (discoveredMacs.size == 1) {
            return discoveredMacs.first()
        }
        return null
    }

    /**
     * Returns true when tapping Start Mic should open the Mac selection BottomSheet
     * rather than immediately connecting or showing an invalid-endpoint error.
     */
    fun shouldPromptMacSelection(
        rawHost: String,
        rawPort: String,
        isManualEndpoint: Boolean,
        discoveredMacs: List<DiscoveredMac>,
        currentMacIdHex: String? = null,
        isTrusted: (DiscoveredMac) -> Boolean = { false },
    ): Boolean {
        if (discoveredMacs.size < 2) return false
        val normalizedHost = EndpointValidator.normalizeHost(rawHost)
        val parsedPort = EndpointValidator.parsePort(rawPort)
        if (isManualEndpoint && EndpointValidator.isValid(normalizedHost, parsedPort)) {
            return false
        }
        val normalizedId = TrustedMacStoreCodec.normalizeNonZeroHex32(currentMacIdHex)
        val matchedDiscovered = (normalizedId != null && discoveredMacs.any { it.macIdHex == normalizedId }) ||
            (normalizedHost.isNotEmpty() && discoveredMacs.any { it.host.equals(normalizedHost, ignoreCase = true) })
        if (matchedDiscovered) return false
        return discoveredMacs.none(isTrusted)
    }

    /**
     * Resolve the endpoint to stream to when the user taps Connect:
     * - If the host field is blank:
     *   - Pick a trusted discovered Mac if one exists.
     *   - Else if exactly 1 Mac is discovered, pick it.
     *   - Else (0 Macs, or 2+ untrusted Macs) return null.
     * - If the host field is non-blank and the port is blank, adopt the port of a
     *   discovered Mac with the same host IP if one exists.
     * - Otherwise validate the host and port strictly and attach matching `macIdHex` if discovered.
     */
    fun resolveConnectTarget(
        rawHost: String,
        rawPort: String,
        currentLabel: String,
        discoveredMacs: List<DiscoveredMac>,
        currentMacIdHex: String? = null,
        isManualEndpoint: Boolean = false,
        isTrusted: (DiscoveredMac) -> Boolean = { false },
    ): ResolvedConnectTarget? {
        val normalizedHost = EndpointValidator.normalizeHost(rawHost)
        if (normalizedHost.isEmpty()) {
            val fallback = discoveredMacs.firstOrNull(isTrusted)
                ?: discoveredMacs.singleOrNull()
                ?: return null
            return ResolvedConnectTarget(
                host = fallback.host,
                port = fallback.port,
                label = fallback.displayName,
                macIdHex = fallback.macIdHex,
                autoSelectedMac = fallback,
            )
        }

        val normalizedId = TrustedMacStoreCodec.normalizeNonZeroHex32(currentMacIdHex)
        val trimmedPort = rawPort.trim()
        if (trimmedPort.isEmpty()) {
            val matchingMac = (if (normalizedId != null) {
                discoveredMacs.firstOrNull { it.macIdHex == normalizedId }
            } else {
                null
            }) ?: discoveredMacs.firstOrNull {
                it.host.equals(normalizedHost, ignoreCase = true)
            } ?: return null
            return ResolvedConnectTarget(
                host = matchingMac.host,
                port = matchingMac.port,
                label = matchingMac.displayName,
                macIdHex = matchingMac.macIdHex,
                autoSelectedMac = matchingMac,
            )
        }

        // If non-manual cached host is stale and 2+ untrusted Macs are present, require explicit pick.
        if (!isManualEndpoint && discoveredMacs.size >= 2) {
            val matchedDiscovered = discoveredMacs.firstOrNull {
                (normalizedId != null && it.macIdHex == normalizedId) ||
                    it.host.equals(normalizedHost, ignoreCase = true)
            }
            if (matchedDiscovered == null && discoveredMacs.none(isTrusted)) {
                return null
            }
        }

        val parsedPort = EndpointValidator.parsePort(trimmedPort)
        if (!EndpointValidator.isValid(normalizedHost, parsedPort)) {
            return null
        }

        val resolvedPort = parsedPort!!
        val matched = discoveredMacs.firstOrNull {
            it.host.equals(normalizedHost, ignoreCase = true) && it.port == resolvedPort
        } ?: if (normalizedId != null) {
            discoveredMacs.firstOrNull { it.macIdHex == normalizedId }
        } else {
            null
        }
        val label = currentLabel.trim().ifEmpty { matched?.displayName.orEmpty() }

        return ResolvedConnectTarget(
            host = normalizedHost,
            port = resolvedPort,
            label = label,
            macIdHex = matched?.macIdHex ?: normalizedId,
            autoSelectedMac = null,
        )
    }

    /**
     * Compute the top-bar Mac selector presentation state.
     */
    fun resolveSelectorDisplay(
        snapshot: StreamingSnapshot,
        currentHost: String,
        currentPort: String,
        selectedMacLabel: String,
        currentMacIdHex: String?,
        isManualEndpoint: Boolean,
        discoveredMacs: List<DiscoveredMac>,
    ): MacSelectorDisplay {
        if (snapshot.isStreamingOrConnecting) {
            val activeName = snapshot.targetLabel.ifBlank { snapshot.targetHost }
            return if (activeName.isNotBlank()) {
                MacSelectorDisplay.Selected(name = activeName, otherCount = 0)
            } else {
                MacSelectorDisplay.Searching
            }
        }

        val trimmedHost = currentHost.trim()
        val trimmedPort = currentPort.trim()
        val normalizedId = TrustedMacStoreCodec.normalizeNonZeroHex32(currentMacIdHex)

        val matchedDiscovered = (if (normalizedId != null) {
            discoveredMacs.firstOrNull { it.macIdHex == normalizedId }
        } else {
            null
        }) ?: if (trimmedHost.isNotEmpty()) {
            discoveredMacs.firstOrNull {
                it.host.equals(trimmedHost, ignoreCase = true) &&
                    (trimmedPort.isEmpty() || it.port.toString() == trimmedPort)
            } ?: discoveredMacs.firstOrNull { it.host.equals(trimmedHost, ignoreCase = true) }
        } else {
            null
        }

        if (matchedDiscovered != null) {
            val otherCount = (discoveredMacs.size - 1).coerceAtLeast(0)
            return MacSelectorDisplay.Selected(
                name = matchedDiscovered.displayName,
                otherCount = otherCount,
            )
        }

        if (isManualEndpoint &&
            trimmedHost.isNotEmpty() &&
            EndpointValidator.isValid(trimmedHost, EndpointValidator.parsePort(trimmedPort))
        ) {
            return MacSelectorDisplay.Selected(
                name = selectedMacLabel.ifBlank { trimmedHost },
                otherCount = 0,
            )
        }

        if (discoveredMacs.size >= 2) {
            return MacSelectorDisplay.SelectPrompt(count = discoveredMacs.size)
        }

        if (discoveredMacs.size == 1) {
            return MacSelectorDisplay.Selected(
                name = discoveredMacs.first().displayName,
                otherCount = 0,
            )
        }

        if (selectedMacLabel.isNotBlank()) {
            return MacSelectorDisplay.Selected(name = selectedMacLabel, otherCount = 0)
        }

        return MacSelectorDisplay.Searching
    }
}
