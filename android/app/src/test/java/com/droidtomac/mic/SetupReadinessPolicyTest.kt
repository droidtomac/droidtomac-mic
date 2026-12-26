package com.droidtomac.mic

import com.droidtomac.mic.ui.ReadinessBanner
import com.droidtomac.mic.ui.SetupReadinessPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupReadinessPolicyTest {

    @Test
    fun fullyReadyWithDiscoveredMacHidesBanner() {
        val state = SetupReadinessPolicy.evaluate(
            hasMicPermission = true,
            isWifiConnected = true,
            hasDiscoveredMac = true,
            hasManualHost = false,
            isStreamingOrConnecting = false,
        )

        assertTrue(state.isMacReachable)
        assertEquals(ReadinessBanner.NONE, state.readinessBanner)
        assertTrue(state.isFullyReady)
        assertTrue(state.micOk)
        assertTrue(state.wifiOk)
        assertTrue(state.macOk)
    }

    @Test
    fun fullyReadyWithManualHostOnWifiHidesBanner() {
        val state = SetupReadinessPolicy.evaluate(
            hasMicPermission = true,
            isWifiConnected = true,
            hasDiscoveredMac = false,
            hasManualHost = true,
            isStreamingOrConnecting = false,
        )

        assertTrue(state.isMacReachable)
        assertEquals(ReadinessBanner.NONE, state.readinessBanner)
        assertTrue(state.isFullyReady)
        assertTrue(state.micOk)
        assertTrue(state.wifiOk)
        assertTrue(state.macOk)
    }

    @Test
    fun manualHostWithoutWifiStaysReadyAndUnblockedForHotspotOrVpn() {
        val state = SetupReadinessPolicy.evaluate(
            hasMicPermission = true,
            isWifiConnected = false,
            hasDiscoveredMac = false,
            hasManualHost = true,
            isStreamingOrConnecting = false,
        )

        assertTrue(state.isMacReachable)
        assertEquals(ReadinessBanner.NONE, state.readinessBanner)
        assertTrue(state.isFullyReady)
        assertTrue(state.micOk)
        assertFalse(state.wifiOk)
        assertTrue(state.macOk)
    }

    @Test
    fun manualHostWithoutWifiAndWithoutMicPermissionSuppressesWifiOffBanner() {
        val state = SetupReadinessPolicy.evaluate(
            hasMicPermission = false,
            isWifiConnected = false,
            hasDiscoveredMac = false,
            hasManualHost = true,
            isStreamingOrConnecting = false,
        )

        assertTrue(state.isMacReachable)
        assertEquals(ReadinessBanner.NONE, state.readinessBanner)
        assertFalse(state.isFullyReady)
        assertFalse(state.micOk)
        assertFalse(state.wifiOk)
        assertTrue(state.macOk)
    }

    @Test
    fun wifiOffWithoutManualHostShowsWifiOffBanner() {
        val state = SetupReadinessPolicy.evaluate(
            hasMicPermission = true,
            isWifiConnected = false,
            hasDiscoveredMac = false,
            hasManualHost = false,
            isStreamingOrConnecting = false,
        )

        assertFalse(state.isMacReachable)
        assertEquals(ReadinessBanner.WIFI_OFF, state.readinessBanner)
        assertFalse(state.isFullyReady)
        assertTrue(state.micOk)
        assertFalse(state.wifiOk)
        assertFalse(state.macOk)
    }

    @Test
    fun wifiConnectedWithoutMacShowsMacAppNeededBanner() {
        val state = SetupReadinessPolicy.evaluate(
            hasMicPermission = true,
            isWifiConnected = true,
            hasDiscoveredMac = false,
            hasManualHost = false,
            isStreamingOrConnecting = false,
        )

        assertFalse(state.isMacReachable)
        assertEquals(ReadinessBanner.MAC_APP_NEEDED, state.readinessBanner)
        assertFalse(state.isFullyReady)
        assertTrue(state.micOk)
        assertTrue(state.wifiOk)
        assertFalse(state.macOk)
    }

    @Test
    fun missingMicPermissionAloneMarksNotFullyReadyWithoutAmberBanner() {
        val state = SetupReadinessPolicy.evaluate(
            hasMicPermission = false,
            isWifiConnected = true,
            hasDiscoveredMac = true,
            hasManualHost = false,
            isStreamingOrConnecting = false,
        )

        assertTrue(state.isMacReachable)
        assertEquals(ReadinessBanner.NONE, state.readinessBanner)
        assertFalse(state.isFullyReady)
        assertFalse(state.micOk)
        assertTrue(state.wifiOk)
        assertTrue(state.macOk)
    }

    @Test
    fun streamingOrConnectingNeverShowsReadinessBanner() {
        val wifiOffWhileStreaming = SetupReadinessPolicy.evaluate(
            hasMicPermission = true,
            isWifiConnected = false,
            hasDiscoveredMac = false,
            hasManualHost = false,
            isStreamingOrConnecting = true,
        )
        assertEquals(ReadinessBanner.NONE, wifiOffWhileStreaming.readinessBanner)

        val macMissingWhileStreaming = SetupReadinessPolicy.evaluate(
            hasMicPermission = true,
            isWifiConnected = true,
            hasDiscoveredMac = false,
            hasManualHost = false,
            isStreamingOrConnecting = true,
        )
        assertEquals(ReadinessBanner.NONE, macMissingWhileStreaming.readinessBanner)
    }
}
