package com.droidtomac.mic.ui

enum class ReadinessBanner {
    NONE,
    WIFI_OFF,
    MAC_APP_NEEDED,
}

data class SetupReadinessState(
    val isMacReachable: Boolean,
    val readinessBanner: ReadinessBanner,
    val isFullyReady: Boolean,
    val micOk: Boolean,
    val wifiOk: Boolean,
    val macOk: Boolean,
)

/**
 * Pure, JVM-testable readiness policy for Style 1 ("quiet when ready, 1-line inline cue
 * only when something is missing").
 *
 * Wi-Fi status is treated as advisory when the user has explicitly configured a manual host
 * (e.g. Hotspot, USB tethering, or VPN/Tailscale) so manual connections are never blocked or
 * interrupted by a WIFI_OFF banner.
 */
object SetupReadinessPolicy {

    fun evaluate(
        hasMicPermission: Boolean,
        isWifiConnected: Boolean,
        hasDiscoveredMac: Boolean,
        hasManualHost: Boolean,
        isStreamingOrConnecting: Boolean,
    ): SetupReadinessState {
        val isMacReachable = hasDiscoveredMac || hasManualHost

        val readinessBanner = when {
            isStreamingOrConnecting -> ReadinessBanner.NONE
            !isWifiConnected && !hasManualHost -> ReadinessBanner.WIFI_OFF
            !isMacReachable -> ReadinessBanner.MAC_APP_NEEDED
            else -> ReadinessBanner.NONE
        }

        val isFullyReady = hasMicPermission && isMacReachable && (isWifiConnected || hasManualHost)

        return SetupReadinessState(
            isMacReachable = isMacReachable,
            readinessBanner = readinessBanner,
            isFullyReady = isFullyReady,
            micOk = hasMicPermission,
            wifiOk = isWifiConnected,
            macOk = isMacReachable,
        )
    }
}
