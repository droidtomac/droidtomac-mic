package com.droidmic.android

import com.droidmic.android.audio.AudioFrameSource
import com.droidmic.android.audio.ZeroGcAudioCaptureLoop
import com.droidmic.android.nativebridge.NativeContract
import com.droidmic.android.nativebridge.SenderBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroGcAudioCaptureLoopTest {

    private class FakeSenderBridge : SenderBridge {
        override var isOpen: Boolean = true
        var packetsSent: Long = 0
        var heartbeatsSent: Int = 0
        val seenPcmBuffers = mutableListOf<ShortArray>()
        val seenStatsBuffers = mutableListOf<FloatArray>()
        val seenSampleCounts = mutableListOf<Int>()

        override fun connect(host: String, port: Int, sampleRate: Int): Int = 0
        override fun disconnect() {}
        override fun setMuted(muted: Boolean) {}

        override fun sendPcm16(pcm: ShortArray, sampleCount: Int): Int {
            seenPcmBuffers.add(pcm)
            seenSampleCounts.add(sampleCount)
            packetsSent += 1
            return 1
        }

        override fun sendHeartbeat(): Int {
            heartbeatsSent += 1
            return 0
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
}
