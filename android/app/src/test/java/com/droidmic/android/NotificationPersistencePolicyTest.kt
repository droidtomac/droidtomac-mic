package com.droidmic.android

import com.droidmic.android.model.ConnectionState
import com.droidmic.android.model.StreamingError
import com.droidmic.android.model.StreamingSnapshot
import com.droidmic.android.service.NotificationPersistencePolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPersistencePolicyTest {

    @Test
    fun repostsWhenConnectingOrConnectedAndNotStopping() {
        assertTrue(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                connectionState = ConnectionState.CONNECTING,
                isStopping = false,
            ),
        )
        assertTrue(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                connectionState = ConnectionState.CONNECTED,
                isStopping = false,
            ),
        )

        val mutedStreamingSnapshot = StreamingSnapshot(
            connectionState = ConnectionState.CONNECTED,
            targetHost = "192.168.1.42",
            targetPort = 50000,
            targetLabel = "Studio Mac",
            isMuted = true,
        )
        assertTrue(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                snapshot = mutedStreamingSnapshot,
                isStopping = false,
            ),
        )
    }

    @Test
    fun doesNotRepostWhenDisconnectedOrError() {
        assertFalse(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                connectionState = ConnectionState.DISCONNECTED,
                isStopping = false,
            ),
        )
        assertFalse(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                connectionState = ConnectionState.ERROR,
                isStopping = false,
            ),
        )

        val errorSnapshot = StreamingSnapshot(
            connectionState = ConnectionState.ERROR,
            error = StreamingError.MicPermissionRequired,
        )
        assertFalse(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                snapshot = errorSnapshot,
                isStopping = false,
            ),
        )
    }

    @Test
    fun doesNotRepostWhenServiceIsStoppingEvenIfSnapshotStillShowsActive() {
        assertFalse(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                connectionState = ConnectionState.CONNECTING,
                isStopping = true,
            ),
        )
        assertFalse(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                connectionState = ConnectionState.CONNECTED,
                isStopping = true,
            ),
        )
        assertFalse(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                connectionState = ConnectionState.DISCONNECTED,
                isStopping = true,
            ),
        )
        assertFalse(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                connectionState = ConnectionState.ERROR,
                isStopping = true,
            ),
        )
    }
}
