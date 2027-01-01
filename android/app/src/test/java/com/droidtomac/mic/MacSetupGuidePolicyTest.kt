package com.droidtomac.mic

import com.droidtomac.mic.ui.MacSetupGuidePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MacSetupGuidePolicyTest {

    @Test
    fun shownInEmptyNoMacIdleState() {
        assertTrue(
            MacSetupGuidePolicy.shouldShowIdlePrompt(
                hasDiscoveredMac = false,
                hasManualHost = false,
                isStreamingOrConnecting = false,
            ),
        )
    }

    @Test
    fun hiddenWhenAnyMacIsDiscovered() {
        assertFalse(
            MacSetupGuidePolicy.shouldShowIdlePrompt(
                hasDiscoveredMac = true,
                hasManualHost = false,
                isStreamingOrConnecting = false,
            ),
        )
    }

    @Test
    fun hiddenWhenManualHostIsConfigured() {
        assertFalse(
            MacSetupGuidePolicy.shouldShowIdlePrompt(
                hasDiscoveredMac = false,
                hasManualHost = true,
                isStreamingOrConnecting = false,
            ),
        )
    }

    @Test
    fun hiddenWhenStreamingOrConnectingEvenWithoutMac() {
        assertFalse(
            MacSetupGuidePolicy.shouldShowIdlePrompt(
                hasDiscoveredMac = false,
                hasManualHost = false,
                isStreamingOrConnecting = true,
            ),
        )
    }

    @Test
    fun hiddenWhenStreamingWithDiscoveredMacAndManualHost() {
        assertFalse(
            MacSetupGuidePolicy.shouldShowIdlePrompt(
                hasDiscoveredMac = true,
                hasManualHost = true,
                isStreamingOrConnecting = true,
            ),
        )
    }

    @Test
    fun setupUrlPointsToGitHubPagesLanding() {
        assertEquals(
            "https://droidtomac.github.io/droidtomac-mic/",
            MacSetupGuidePolicy.MAC_SETUP_URL,
        )
    }

    @Test
    fun startTapOpensGuideOnlyWhenNoMacAndNoManualHost() {
        assertTrue(
            MacSetupGuidePolicy.shouldOpenGuideOnStartTap(
                hasDiscoveredMac = false,
                hasManualHost = false,
            ),
        )
        assertFalse(
            MacSetupGuidePolicy.shouldOpenGuideOnStartTap(
                hasDiscoveredMac = true,
                hasManualHost = false,
            ),
        )
        assertFalse(
            MacSetupGuidePolicy.shouldOpenGuideOnStartTap(
                hasDiscoveredMac = false,
                hasManualHost = true,
            ),
        )
    }
}
