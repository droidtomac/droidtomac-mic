package com.droidmic.android

import com.droidmic.android.nativebridge.ManagedSenderBridge
import com.droidmic.android.nativebridge.NativeContract
import com.droidmic.android.nativebridge.NativeOps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedSenderBridgeTest {

    private class RecordingNativeOps : NativeOps {
        var destroyCalls = 0
        var disconnectCalls = 0
        var lastMuted: Boolean? = null

        override fun create(): Long = 42L
        override fun destroy(handle: Long) {
            destroyCalls += 1
        }
        override fun connect(handle: Long, host: String, port: Int, sampleRate: Int): Int = 0
        override fun disconnect(handle: Long) {
            disconnectCalls += 1
        }
        override fun setMuted(handle: Long, muted: Boolean) {
            lastMuted = muted
        }
        override fun sendPcm16(handle: Long, pcm: ShortArray, sampleCount: Int): Int = 1
        override fun sendHeartbeat(handle: Long): Int = 0
        override fun getStats(handle: Long, outStats: FloatArray): Int = 0
    }

    @Test
    fun closeDestroysHandleExactlyOnceAndRejectsFurtherCalls() {
        val ops = RecordingNativeOps()
        val bridge = ManagedSenderBridge(ops)

        assertTrue(bridge.isOpen)
        assertEquals(0, bridge.connect("192.168.1.5", 48000, 48000))
        bridge.setMuted(true)
        assertEquals(true, ops.lastMuted)

        bridge.disconnect()
        assertEquals(1, ops.disconnectCalls)

        bridge.close()
        bridge.close() // idempotent double close
        assertFalse(bridge.isOpen)
        assertEquals(1, ops.destroyCalls)

        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.connect("192.168.1.5", 48000, 48000))
        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.sendPcm16(ShortArray(480), 480))
        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.sendHeartbeat())
        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.getStats(FloatArray(5)))
    }
}
