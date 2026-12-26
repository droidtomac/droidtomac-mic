package com.droidmic.android

import android.app.NotificationManager
import com.droidmic.android.model.ConnectionState
import com.droidmic.android.service.DroidMicService
import com.droidmic.android.service.LiveUpdateChipKind
import com.droidmic.android.service.LiveUpdateNotificationPolicy
import com.droidmic.android.service.StreamingChronometerTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LiveUpdateNotificationTest {

    @Test
    fun liveStreamingChannelUsesFreshDefaultImportanceChannelAndRetiresLegacyChannel() {
        assertEquals("droidmic_live_streaming_v2", LiveUpdateNotificationPolicy.LIVE_CHANNEL_ID)
        assertEquals("droidmic_streaming", LiveUpdateNotificationPolicy.LEGACY_CHANNEL_ID)
        assertNotEquals(
            LiveUpdateNotificationPolicy.LIVE_CHANNEL_ID,
            LiveUpdateNotificationPolicy.LEGACY_CHANNEL_ID,
        )
        assertEquals(
            NotificationManager.IMPORTANCE_DEFAULT,
            LiveUpdateNotificationPolicy.LIVE_CHANNEL_IMPORTANCE,
        )
        assertTrue(
            "Live Update channel must have >= IMPORTANCE_DEFAULT so Android 16+/Now Bar promotes it",
            LiveUpdateNotificationPolicy.LIVE_CHANNEL_IMPORTANCE >= NotificationManager.IMPORTANCE_DEFAULT,
        )
        assertEquals(LiveUpdateNotificationPolicy.LIVE_CHANNEL_ID, DroidMicService.CHANNEL_ID)
        assertEquals(LiveUpdateNotificationPolicy.LEGACY_CHANNEL_ID, DroidMicService.LEGACY_CHANNEL_ID)
        assertEquals(
            NotificationManager.IMPORTANCE_DEFAULT,
            DroidMicService.CHANNEL_IMPORTANCE,
        )
    }

    @Test
    fun selectsShortCriticalTextForStreamingMutedAndConnectingStates() {
        assertEquals(
            LiveUpdateChipKind.CONNECTING,
            LiveUpdateNotificationPolicy.chipKindFor(ConnectionState.CONNECTING, isMuted = false),
        )
        assertEquals(
            LiveUpdateChipKind.CONNECTING,
            LiveUpdateNotificationPolicy.chipKindFor(ConnectionState.CONNECTING, isMuted = true),
        )
        assertEquals(
            LiveUpdateChipKind.STREAMING,
            LiveUpdateNotificationPolicy.chipKindFor(ConnectionState.CONNECTED, isMuted = false),
        )
        assertEquals(
            LiveUpdateChipKind.MUTED,
            LiveUpdateNotificationPolicy.chipKindFor(ConnectionState.CONNECTED, isMuted = true),
        )

        assertEquals(
            "SYNC",
            LiveUpdateNotificationPolicy.selectShortCriticalText(
                connectionState = ConnectionState.CONNECTING,
                isMuted = false,
                streamingText = "LIVE",
                mutedText = "MUTED",
                connectingText = "SYNC",
            ),
        )
        assertEquals(
            "LIVE",
            LiveUpdateNotificationPolicy.selectShortCriticalText(
                connectionState = ConnectionState.CONNECTED,
                isMuted = false,
                streamingText = "LIVE",
                mutedText = "MUTED",
                connectingText = "SYNC",
            ),
        )
        assertEquals(
            "MUTED",
            LiveUpdateNotificationPolicy.selectShortCriticalText(
                connectionState = ConnectionState.CONNECTED,
                isMuted = true,
                streamingText = "LIVE",
                mutedText = "MUTED",
                connectingText = "SYNC",
            ),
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
    fun localizedShortCriticalTextsStayWithinChipLengthLimit() {
        val resDir = listOf(File("src/main/res"), File("app/src/main/res"))
            .firstOrNull { it.isDirectory }
            ?: error("Could not locate Android res directory")

        val shortKeys = listOf(
            "notification_short_live",
            "notification_short_muted",
            "notification_short_connecting",
        )

        for (relPath in listOf("values/strings.xml", "values-ko/strings.xml")) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(resDir, relPath))
            val nodes = doc.getElementsByTagName("string")
            val values = mutableMapOf<String, String>()
            for (i in 0 until nodes.length) {
                val elem = nodes.item(i) as Element
                values[elem.getAttribute("name")] = elem.textContent
            }
            for (key in shortKeys) {
                val text = values[key]
                assertTrue("Missing $key in $relPath", !text.isNullOrBlank())
                assertTrue(
                    "Expected $key ('$text') in $relPath to be <= ${LiveUpdateNotificationPolicy.MAX_SHORT_CRITICAL_TEXT_LENGTH} chars",
                    text!!.length <= LiveUpdateNotificationPolicy.MAX_SHORT_CRITICAL_TEXT_LENGTH,
                )
            }
        }
    }

    @Test
    fun formatsCleanNotificationTitleWithoutDuplicateAppNameOrEndpointClutter() {
        assertEquals(
            "sungbin의 MacBook Pro",
            LiveUpdateNotificationPolicy.formatCleanNotificationTitle(
                targetLabel = "sungbin의 MacBook Pro",
                targetHost = "192.168.45.106",
                fallbackTitle = "마이크 연결 중",
            ),
        )
        assertEquals(
            "sungbin의 MacBook Pro",
            LiveUpdateNotificationPolicy.formatCleanNotificationTitle(
                targetLabel = "sungbin의 MacBook Pro (192.168.45.106:52368)",
                targetHost = "192.168.45.106",
                fallbackTitle = "마이크 연결 중",
            ),
        )
        assertEquals(
            "192.168.45.106",
            LiveUpdateNotificationPolicy.formatCleanNotificationTitle(
                targetLabel = "",
                targetHost = "192.168.45.106",
                fallbackTitle = "마이크 연결 중",
            ),
        )
        assertEquals(
            "Connecting",
            LiveUpdateNotificationPolicy.formatCleanNotificationTitle(
                targetLabel = "",
                targetHost = "",
                fallbackTitle = "Connecting",
            ),
        )
    }
}
