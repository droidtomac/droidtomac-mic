package com.droidtomac.mic

import com.droidtomac.mic.audio.AudioFrameSource
import com.droidtomac.mic.audio.ZeroGcAudioCaptureLoop
import com.droidtomac.mic.nativebridge.NativeContract
import com.droidtomac.mic.nativebridge.SenderBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroGcAudioCaptureLoopTest {

    private class FakeSenderBridge : SenderBridge {
        override var isOpen: Boolean = true
        var packetsSent: Long = 0
        var heartbeatsSent: Int = 0
        var nextSendPcmResult: Int = 1
        var nextHeartbeatResult: Int = 0
        var heartbeatResults: ArrayDeque<Int> = ArrayDeque()
        val seenPcmBuffers = mutableListOf<ShortArray>()
        val seenStatsBuffers = mutableListOf<FloatArray>()
        val seenSampleCounts = mutableListOf<Int>()

        override fun connect(host: String, port: Int, sampleRate: Int): Int = 0
        override fun startPairing(
            host: String,
            port: Int,
            sampleRate: Int,
            clientIdHex: String,
            deviceName: String,
            savedTokenHex: String,
        ): Int = 0
        override fun submitPairPin(pinCode: String): Int = 0
        override fun pollPairing(outStrings: Array<String>): Int = NativeContract.PAIR_STATUS_APPROVED
        override fun disconnect() {}
        override fun setMuted(muted: Boolean) {}

        override fun sendPcm16(pcm: ShortArray, sampleCount: Int): Int {
            seenPcmBuffers.add(pcm)
            seenSampleCounts.add(sampleCount)
            if (nextSendPcmResult >= 0) {
                packetsSent += nextSendPcmResult.toLong()
            }
            return nextSendPcmResult
        }

        override fun sendHeartbeat(): Int {
            heartbeatsSent += 1
            return if (heartbeatResults.isNotEmpty()) heartbeatResults.removeFirst() else nextHeartbeatResult
        }

        override fun getStats(outStats: FloatArray): Int {
            seenStatsBuffers.add(outStats)
            outStats[NativeContract.STAT_CONNECTED] = 1.0f
            outStats[NativeContract.STAT_RMS] = 0.25f
            outStats[NativeContract.STAT_PEAK] = 0.50f
            outStats[NativeContract.STAT_PACKETS_SENT] = packetsSent.toFloat()
            outStats[NativeContract.STAT_SEND_ERRORS] = 0f
            return 0
        }

        override fun close() {
            isOpen = false
        }
    }

    @Test
    fun reusesSinglePcmAndStatsBuffersAcrossIterations() {
        val sender = FakeSenderBridge()
        var nowMs = 1_000L
        var readsRemaining = 5
        var stoppedAndReleased = false
        var statsCallbacks = 0
        lateinit var loop: ZeroGcAudioCaptureLoop

        val source = object : AudioFrameSource {
            override fun startRecording() {}
            override fun readBlocking(buffer: ShortArray, offset: Int, size: Int): Int {
                nowMs += 40L // exceed statsIntervalMs on every read
                if (readsRemaining <= 0) {
                    loop.stop()
                    return 0
                }
                readsRemaining -= 1
                buffer[offset] = 1234
                return size
            }

            override fun stopAndRelease() {
                stoppedAndReleased = true
            }
        }

        loop = ZeroGcAudioCaptureLoop(
            sender = sender,
            audioSource = source,
            frameSamples = 480,
            statsIntervalMs = 33L,
            clockMs = { nowMs },
            setUrgentThreadPriority = {},
            onStats = { connected, rms, peak, packets, errors ->
                assertTrue(connected)
                assertEquals(0.25f, rms, 0.001f)
                assertEquals(0.50f, peak, 0.001f)
                assertEquals(0L, errors)
                assertTrue(packets >= 1L)
                statsCallbacks += 1
            },
        )

        loop.runLoop()

        assertTrue(stoppedAndReleased)
        assertEquals(5, sender.seenPcmBuffers.size)
        assertEquals(listOf(480, 480, 480, 480, 480), sender.seenSampleCounts)
        // Strict zero-GC identity check: every iteration receives the exact same pre-allocated arrays.
        val firstPcm = sender.seenPcmBuffers.first()
        for (buf in sender.seenPcmBuffers) {
            assertSame(firstPcm, buf)
        }
        assertTrue(sender.seenStatsBuffers.size >= 5)
        val firstStats = sender.seenStatsBuffers.first()
        for (buf in sender.seenStatsBuffers) {
            assertSame(firstStats, buf)
        }
        assertEquals(sender.seenStatsBuffers.size, statsCallbacks)
    }

    @Test
    fun sendsPeriodicHeartbeatWhenCaptureYieldsZeroSamples() {
        val sender = FakeSenderBridge()
        var nowMs = 0L
        var emptyReads = 0
        lateinit var loop: ZeroGcAudioCaptureLoop

        val source = object : AudioFrameSource {
            override fun startRecording() {}
            override fun readBlocking(buffer: ShortArray, offset: Int, size: Int): Int {
                nowMs += 300L
                emptyReads += 1
                if (emptyReads >= 4) {
                    loop.stop()
                }
                return 0
            }

            override fun stopAndRelease() {}
        }

        loop = ZeroGcAudioCaptureLoop(
            sender = sender,
            audioSource = source,
            heartbeatIntervalMs = 500L,
            clockMs = { nowMs },
            setUrgentThreadPriority = {},
        )

        loop.runLoop()

        // At 300ms (no), 600ms (hb #1), 900ms (no), 1200ms (hb #2) -> 2 heartbeats.
        assertEquals(2, sender.heartbeatsSent)
    }

    @Test
    fun detectsMidStreamRevocationDuringPeriodicHeartbeatAndStopsCleanly() {
        val sender = FakeSenderBridge().apply {
            nextHeartbeatResult = NativeContract.ERR_REVOKED
        }
        var nowMs = 0L
        var stoppedAndReleased = false
        var revokedCallbacks = 0

        val source = object : AudioFrameSource {
            override fun startRecording() {}
            override fun readBlocking(buffer: ShortArray, offset: Int, size: Int): Int {
                nowMs += 260L
                buffer[offset] = 512
                return size
            }

            override fun stopAndRelease() {
                stoppedAndReleased = true
            }
        }

        val loop = ZeroGcAudioCaptureLoop(
            sender = sender,
            audioSource = source,
            heartbeatIntervalMs = 500L,
            clockMs = { nowMs },
            setUrgentThreadPriority = {},
            onRevoked = { revokedCallbacks += 1 },
        )

        loop.runLoop()

        assertTrue(stoppedAndReleased)
        assertEquals(1, revokedCallbacks)
        assertEquals(1, sender.heartbeatsSent)
        assertEquals(2, sender.seenPcmBuffers.size)
    }

    @Test
    fun reportsReconnectingRecoveryAndPeerDisconnectTransitionsCleanly() {
        val sender = FakeSenderBridge().apply {
            heartbeatResults = ArrayDeque(
                listOf(
                    NativeContract.HEARTBEAT_STATUS_CONNECTED,
                    NativeContract.HEARTBEAT_STATUS_RECONNECTING,
                    NativeContract.HEARTBEAT_STATUS_RECONNECTING, // duplicate should not re-fire
                    NativeContract.HEARTBEAT_STATUS_CONNECTED,
                    NativeContract.HEARTBEAT_STATUS_CONNECTED, // duplicate should not re-fire
                    NativeContract.HEARTBEAT_STATUS_RECONNECTING,
                    NativeContract.ERR_PEER_DISCONNECTED,
                ),
            )
        }
        var nowMs = 0L
        var stoppedAndReleased = false
        val healthTransitions = mutableListOf<Boolean>()
        var peerDisconnectedCallbacks = 0

        val source = object : AudioFrameSource {
            override fun startRecording() {}
            override fun readBlocking(buffer: ShortArray, offset: Int, size: Int): Int {
                nowMs += 500L
                buffer[offset] = 256
                return size
            }

            override fun stopAndRelease() {
                stoppedAndReleased = true
            }
        }

        val loop = ZeroGcAudioCaptureLoop(
            sender = sender,
            audioSource = source,
            heartbeatIntervalMs = 500L,
            clockMs = { nowMs },
            setUrgentThreadPriority = {},
            onConnectionHealthChanged = { reconnecting -> healthTransitions.add(reconnecting) },
            onPeerDisconnected = { peerDisconnectedCallbacks += 1 },
        )

        loop.runLoop()

        assertTrue(stoppedAndReleased)
        assertEquals(listOf(true, false, true), healthTransitions)
        assertEquals(1, peerDisconnectedCallbacks)
        assertEquals(7, sender.heartbeatsSent)
    }

    @Test
    fun detectsGracefulMacDisconnectImmediatelyDuringSendPcm16() {
        val sender = FakeSenderBridge().apply {
            nextSendPcmResult = NativeContract.ERR_PEER_DISCONNECTED
        }
        var nowMs = 0L
        var stoppedAndReleased = false
        var peerDisconnectedCallbacks = 0

        val source = object : AudioFrameSource {
            override fun startRecording() {}
            override fun readBlocking(buffer: ShortArray, offset: Int, size: Int): Int {
                nowMs += 10L
                buffer[offset] = 512
                return size
            }

            override fun stopAndRelease() {
                stoppedAndReleased = true
            }
        }

        val loop = ZeroGcAudioCaptureLoop(
            sender = sender,
            audioSource = source,
            heartbeatIntervalMs = 500L,
            clockMs = { nowMs },
            setUrgentThreadPriority = {},
            onPeerDisconnected = { peerDisconnectedCallbacks += 1 },
        )

        loop.runLoop()

        assertTrue(stoppedAndReleased)
        assertEquals(1, peerDisconnectedCallbacks)
        assertEquals(0, sender.heartbeatsSent)
        assertEquals(1, sender.seenPcmBuffers.size)
    }
}
