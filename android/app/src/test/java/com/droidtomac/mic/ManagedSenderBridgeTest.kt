package com.droidtomac.mic

import com.droidtomac.mic.nativebridge.ManagedSenderBridge
import com.droidtomac.mic.nativebridge.NativeContract
import com.droidtomac.mic.nativebridge.NativeOps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedSenderBridgeTest {

    private class RecordingNativeOps : NativeOps {
        var destroyCalls = 0
        var disconnectCalls = 0
        var startPairingCalls = 0
        var submitPinCalls = 0
        var pollPairingCalls = 0
        var lastMuted: Boolean? = null
        var lastSubmittedPin: String? = null

        override fun create(): Long = 42L
        override fun destroy(handle: Long) {
            destroyCalls += 1
        }
        override fun connect(handle: Long, host: String, port: Int, sampleRate: Int): Int = 0
        override fun startPairing(
            handle: Long,
            host: String,
            port: Int,
            sampleRate: Int,
            clientIdHex: String,
            deviceName: String,
            savedTokenHex: String,
        ): Int {
            startPairingCalls += 1
            return 0
        }
        override fun submitPairPin(handle: Long, pinCode: String): Int {
            submitPinCalls += 1
            lastSubmittedPin = pinCode
            return 0
        }
        override fun pollPairing(handle: Long, outStrings: Array<String>): Int {
            pollPairingCalls += 1
            return NativeContract.PAIR_STATUS_WAITING
        }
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
        val outStrings = Array(NativeContract.PAIR_POLL_STRINGS_LEN) { "" }

        assertTrue(bridge.isOpen)
        assertEquals(0, bridge.connect("192.168.1.5", 48000, 48000))
        assertEquals(
            0,
            bridge.startPairing(
                host = "192.168.1.5",
                port = 50000,
                sampleRate = 48000,
                clientIdHex = "0123456789abcdef0123456789abcdef",
                deviceName = "Pixel",
                savedTokenHex = "",
            ),
        )
        assertEquals(1, ops.startPairingCalls)
        assertEquals(NativeContract.PAIR_STATUS_WAITING, bridge.pollPairing(outStrings))
        assertEquals(1, ops.pollPairingCalls)
        assertEquals(0, bridge.submitPairPin("4821"))
        assertEquals("4821", ops.lastSubmittedPin)
        assertEquals(1, ops.submitPinCalls)

        bridge.setMuted(true)
        assertEquals(true, ops.lastMuted)

        bridge.disconnect()
        assertEquals(1, ops.disconnectCalls)

        bridge.close()
        bridge.close() // idempotent double close
        assertFalse(bridge.isOpen)
        assertEquals(1, ops.destroyCalls)

        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.connect("192.168.1.5", 48000, 48000))
        assertEquals(
            NativeContract.ERR_INVALID_HANDLE,
            bridge.startPairing("192.168.1.5", 50000, 48000, "0123456789abcdef0123456789abcdef", "Pixel", ""),
        )
        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.submitPairPin("4821"))
        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.pollPairing(outStrings))
        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.sendPcm16(ShortArray(480), 480))
        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.sendHeartbeat())
        assertEquals(NativeContract.ERR_INVALID_HANDLE, bridge.getStats(FloatArray(5)))
    }
}
