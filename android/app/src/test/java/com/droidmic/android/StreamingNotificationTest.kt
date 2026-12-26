package com.droidmic.android

import android.app.NotificationManager
import com.droidmic.android.model.ConnectionState
import com.droidmic.android.service.DroidMicService
import com.droidmic.android.service.StreamingChronometerTracker
import com.droidmic.android.service.StreamingNotificationMode
import com.droidmic.android.service.StreamingNotificationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingNotificationTest {

    @Test
    fun streamingChannelUsesSilentDefaultImportanceAndRetiresLegacyChannel() {
        assertEquals("droidmic_live_streaming_v2", StreamingNotificationPolicy.LIVE_CHANNEL_ID)
        assertEquals("droidmic_streaming", StreamingNotificationPolicy.LEGACY_CHANNEL_ID)
        assertNotEquals(
            StreamingNotificationPolicy.LIVE_CHANNEL_ID,
            StreamingNotificationPolicy.LEGACY_CHANNEL_ID,
        )
        assertEquals(
            NotificationManager.IMPORTANCE_DEFAULT,
            StreamingNotificationPolicy.LIVE_CHANNEL_IMPORTANCE,
        )
        assertTrue(
            StreamingNotificationPolicy.LIVE_CHANNEL_IMPORTANCE >= NotificationManager.IMPORTANCE_DEFAULT,
        )
        assertEquals(StreamingNotificationPolicy.LIVE_CHANNEL_ID, DroidMicService.CHANNEL_ID)
        assertEquals(StreamingNotificationPolicy.LEGACY_CHANNEL_ID, DroidMicService.LEGACY_CHANNEL_ID)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, DroidMicService.CHANNEL_IMPORTANCE)
    }

    @Test
    fun selectsNotificationModeForConnectingLiveAndMutedStates() {
        assertEquals(
            StreamingNotificationMode.CONNECTING,
            StreamingNotificationPolicy.modeFor(ConnectionState.CONNECTING, isMuted = false),
        )
        assertEquals(
            StreamingNotificationMode.CONNECTING,
            StreamingNotificationPolicy.modeFor(ConnectionState.CONNECTING, isMuted = true),
        )
        assertEquals(
            StreamingNotificationMode.LIVE,
            StreamingNotificationPolicy.modeFor(ConnectionState.CONNECTED, isMuted = false),
        )
        assertEquals(
            StreamingNotificationMode.MUTED,
            StreamingNotificationPolicy.modeFor(ConnectionState.CONNECTED, isMuted = true),
        )
    }

    @Test
    fun chronometerRetainsStartTimestampAcrossUpdatesAndResetsOnDisconnect() {
        val tracker = StreamingChronometerTracker()
        assertNull(tracker.currentTimestampOrNull())

        val startedAt = tracker.startNewSession(1_700_000_000_000L)
        assertEquals(1_700_000_000_000L, startedAt)

        // Transition to CONNECTED, mute toggle, locale refresh, and notification repost keep original start time.
        assertEquals(startedAt, tracker.currentOrStart(1_700_000_005_000L))
        assertEquals(startedAt, tracker.currentOrStart(1_700_000_030_000L))
        assertEquals(startedAt, tracker.currentOrStart(1_700_000_090_000L))
        assertEquals(startedAt, tracker.currentTimestampOrNull())

        // Disconnect resets the tracker so the next session starts a fresh timer.
        tracker.reset()
        assertNull(tracker.currentTimestampOrNull())

        val secondSessionStart = tracker.startNewSession(1_700_000_200_000L)
        assertEquals(1_700_000_200_000L, secondSessionStart)
        assertEquals(secondSessionStart, tracker.currentOrStart(1_700_000_210_000L))
    }

    @Test
    fun convertsWallClockSessionStartToElapsedRealtimeChronometerBase() {
        val base = StreamingNotificationPolicy.toElapsedRealtimeBase(
            wallStartedAtMs = 1_700_000_000_000L,
            nowWallMs = 1_700_000_045_000L,
            nowElapsedRealtimeMs = 500_000L,
        )
        assertEquals(455_000L, base)

        // Future/skewed wall timestamp clamps gracefully without negative elapsed shift.
        val skewedBase = StreamingNotificationPolicy.toElapsedRealtimeBase(
            wallStartedAtMs = 1_700_000_050_000L,
            nowWallMs = 1_700_000_045_000L,
            nowElapsedRealtimeMs = 500_000L,
        )
        assertEquals(500_000L, skewedBase)
    }

    @Test
    fun formatsCleanNotificationTitleWithoutDuplicateAppNameOrEndpointClutter() {
        assertEquals(
            "sungbin의 MacBook Pro",
            StreamingNotificationPolicy.formatCleanNotificationTitle(
                targetLabel = "sungbin의 MacBook Pro",
                targetHost = "192.168.45.106",
                fallbackTitle = "마이크 연결 중",
            ),
        )
        assertEquals(
            "sungbin의 MacBook Pro",
            StreamingNotificationPolicy.formatCleanNotificationTitle(
                targetLabel = "sungbin의 MacBook Pro (192.168.45.106:52368)",
                targetHost = "192.168.45.106",
                fallbackTitle = "마이크 연결 중",
            ),
        )
        assertEquals(
            "192.168.45.106",
            StreamingNotificationPolicy.formatCleanNotificationTitle(
                targetLabel = "",
                targetHost = "192.168.45.106",
                fallbackTitle = "마이크 연결 중",
            ),
        )
        assertEquals(
            "Connecting",
            StreamingNotificationPolicy.formatCleanNotificationTitle(
                targetLabel = "",
                targetHost = "",
                fallbackTitle = "Connecting",
            ),
        )
    }
}
