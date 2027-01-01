package com.droidtomac.mic.ui

/**
 * Pure, JVM-testable visibility policy for the inline Mac setup guide entry point
 * on the main screen.
 *
 * Shown ONLY in the idle empty no-Mac state (not streaming/connecting, zero Macs
 * discovered on Wi-Fi, and no valid manual IP configured). The settings bottom sheet
 * always keeps the setup guide row accessible regardless of state.
 */
object MacSetupGuidePolicy {

    const val MAC_SETUP_URL = "https://droidtomac.github.io/droidtomac-mic/"

    fun shouldShowIdlePrompt(
        hasDiscoveredMac: Boolean,
        hasManualHost: Boolean,
        isStreamingOrConnecting: Boolean,
    ): Boolean = !isStreamingOrConnecting && !hasDiscoveredMac && !hasManualHost

    /**
     * When no Mac is discovered and no valid manual host is configured, tapping the primary
     * bottom CTA opens the Mac Setup Guide instead of failing with an InvalidEndpoint error.
     */
    fun shouldOpenGuideOnStartTap(
        hasDiscoveredMac: Boolean,
        hasManualHost: Boolean,
    ): Boolean = !hasDiscoveredMac && !hasManualHost
}
