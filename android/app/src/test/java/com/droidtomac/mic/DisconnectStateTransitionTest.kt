package com.droidtomac.mic

import com.droidtomac.mic.model.ConnectionState
import com.droidtomac.mic.model.StreamingError
import com.droidtomac.mic.nativebridge.NativeContract
import com.droidtomac.mic.service.DroidToMacStateRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisconnectStateTransitionTest {

    @Test
    fun repositoryTransitionsConnectedToReconnectingToConnectedAndDisconnected() {
        DroidToMacStateRepository.setDisconnected(error = null)

        DroidToMacStateRepository.setConnected(
            host = "192.168.1.50",
            port = 50000,
            label = "Studio Mac",
            muted = false,
            macIdHex = "0123456789abcdef0123456789abcdef",
        )
        DroidToMacStateRepository.updateTelemetry(
            rms = 0.42f,
            peak = 0.85f,
            packetsSent = 100L,
            sendErrors = 0L,
        )
        val live = DroidToMacStateRepository.state.value
        assertEquals(ConnectionState.CONNECTED, live.connectionState)
        assertTrue(live.isStreamingOrConnecting)
        assertEquals(0.42f, live.rms, 0.001f)

        // Transition to RECONNECTING clears live meter levels while keeping session active
        DroidToMacStateRepository.setReconnecting()
        val reconnecting = DroidToMacStateRepository.state.value
        assertEquals(ConnectionState.RECONNECTING, reconnecting.connectionState)
        assertTrue(reconnecting.isStreamingOrConnecting)
        assertEquals(0f, reconnecting.rms, 0.0001f)
        assertEquals(0f, reconnecting.peak, 0.0001f)
        assertNull(reconnecting.error)

        // Telemetry updates while RECONNECTING must not revive equalizer levels
        DroidToMacStateRepository.updateTelemetry(
            rms = 0.50f,
            peak = 0.90f,
            packetsSent = 105L,
            sendErrors = 2L,
        )
        assertEquals(0f, DroidToMacStateRepository.state.value.rms, 0.0001f)

        // Recovery returns to CONNECTED cleanly
        DroidToMacStateRepository.setReconnected()
        val recovered = DroidToMacStateRepository.state.value
        assertEquals(ConnectionState.CONNECTED, recovered.connectionState)
        assertTrue(recovered.isStreamingOrConnecting)
        assertNull(recovered.error)

        // Final Mac disconnect transitions to ERROR with MacDisconnected and stops streaming state
        DroidToMacStateRepository.setDisconnected(StreamingError.MacDisconnected)
        val disconnected = DroidToMacStateRepository.state.value
        assertEquals(ConnectionState.ERROR, disconnected.connectionState)
        assertFalse(disconnected.isStreamingOrConnecting)
        assertEquals(StreamingError.MacDisconnected, disconnected.error)
        assertEquals(0f, disconnected.rms, 0.0001f)

        // Clean up global singleton for sibling tests
        DroidToMacStateRepository.setDisconnected(error = null)
    }

    @Test
    fun nativeContractDescribesPeerDisconnectedAndHeartbeatConstants() {
        assertEquals(-7, NativeContract.ERR_PEER_DISCONNECTED)
        assertEquals(0, NativeContract.HEARTBEAT_STATUS_CONNECTED)
        assertEquals(1, NativeContract.HEARTBEAT_STATUS_RECONNECTING)
        assertEquals(8, NativeContract.PAIR_STATUS_PEER_DISCONNECTED)
        assertEquals(
            "Mac disconnected",
            NativeContract.describeError(NativeContract.ERR_PEER_DISCONNECTED),
        )
    }
}
