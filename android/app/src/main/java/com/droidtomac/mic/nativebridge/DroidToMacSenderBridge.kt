package com.droidtomac.mic.nativebridge

import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong

/**
 * Error codes and array indices defined in `docs/JNI_CONTRACT.md`.
 * Kept outside [DroidToMacNative] so unit tests can inspect constants without loading the `.so`.
 */
object NativeContract {
    const val ERR_INVALID_HANDLE = -1
    const val ERR_INVALID_ARG = -2
    const val ERR_NOT_CONNECTED = -3
    const val ERR_NETWORK = -4
    const val ERR_INTERNAL = -5
    const val ERR_REVOKED = -6
    const val ERR_PEER_DISCONNECTED = -7

    const val HEARTBEAT_STATUS_CONNECTED = 0
    const val HEARTBEAT_STATUS_RECONNECTING = 1

    const val PAIR_STATUS_WAITING = 0
    const val PAIR_STATUS_PIN_REQUIRED = 1
    const val PAIR_STATUS_APPROVED = 2
    const val PAIR_STATUS_PIN_INVALID = 3
    const val PAIR_STATUS_REJECTED_CANCELLED = 4
    const val PAIR_STATUS_REJECTED_TOO_MANY_ATTEMPTS = 5
    const val PAIR_STATUS_TIMED_OUT = 6
    const val PAIR_STATUS_REVOKED = 7
    const val PAIR_STATUS_PEER_DISCONNECTED = 8
    const val PAIR_POLL_STRINGS_LEN = 2

    const val STATS_ARRAY_LEN = 5
    const val STAT_CONNECTED = 0
    const val STAT_RMS = 1
    const val STAT_PEAK = 2
    const val STAT_PACKETS_SENT = 3
    const val STAT_SEND_ERRORS = 4

    const val DEFAULT_SAMPLE_RATE = 48_000
    const val DEFAULT_FRAME_SAMPLES = 480

    fun describeError(code: Int): String = when (code) {
        ERR_INVALID_HANDLE -> "Invalid native handle"
        ERR_INVALID_ARG -> "Invalid endpoint or audio argument"
        ERR_NOT_CONNECTED -> "Sender is not connected"
        ERR_NETWORK -> "Network error (DNS resolve, UDP bind, or send failed)"
        ERR_INTERNAL -> "Internal JNI error"
        ERR_REVOKED -> "Device trust was revoked by Mac"
        ERR_PEER_DISCONNECTED -> "Mac disconnected"
        else -> if (code >= 0) "OK" else "Native error ($code)"
    }
}

/**
 * Abstraction over the native sender handle to enable clean lifecycle management and JVM unit tests.
 */
interface SenderBridge : Closeable {
    val isOpen: Boolean
    fun connect(host: String, port: Int, sampleRate: Int = NativeContract.DEFAULT_SAMPLE_RATE): Int
    fun startPairing(
        host: String,
        port: Int,
        sampleRate: Int = NativeContract.DEFAULT_SAMPLE_RATE,
        clientIdHex: String,
        deviceName: String,
        savedTokenHex: String,
    ): Int
    fun submitPairPin(pinCode: String): Int
    fun pollPairing(outStrings: Array<String>): Int
    fun disconnect()
    fun setMuted(muted: Boolean)
    fun sendPcm16(pcm: ShortArray, sampleCount: Int): Int
    fun sendHeartbeat(): Int
    fun getStats(outStats: FloatArray): Int
    override fun close()
}

/**
 * Low-level JNI call delegates so [ManagedSenderBridge] lifecycle rules can be tested on the JVM.
 */
interface NativeOps {
    fun create(): Long
    fun destroy(handle: Long)
    fun connect(handle: Long, host: String, port: Int, sampleRate: Int): Int
    fun startPairing(
        handle: Long,
        host: String,
        port: Int,
        sampleRate: Int,
        clientIdHex: String,
        deviceName: String,
        savedTokenHex: String,
    ): Int
    fun submitPairPin(handle: Long, pinCode: String): Int
    fun pollPairing(handle: Long, outStrings: Array<String>): Int
    fun disconnect(handle: Long)
    fun setMuted(handle: Long, muted: Boolean)
    fun sendPcm16(handle: Long, pcm: ShortArray, sampleCount: Int): Int
    fun sendHeartbeat(handle: Long): Int
    fun getStats(handle: Long, outStats: FloatArray): Int
}

object JniNativeOps : NativeOps {
    override fun create(): Long = DroidToMacNative.nativeCreate()
    override fun destroy(handle: Long) = DroidToMacNative.nativeDestroy(handle)
    override fun connect(handle: Long, host: String, port: Int, sampleRate: Int): Int =
        DroidToMacNative.nativeConnect(handle, host, port, sampleRate)
    override fun startPairing(
        handle: Long,
        host: String,
        port: Int,
        sampleRate: Int,
        clientIdHex: String,
        deviceName: String,
        savedTokenHex: String,
    ): Int = DroidToMacNative.nativeStartPairing(
        handle,
        host,
        port,
        sampleRate,
        clientIdHex,
        deviceName,
        savedTokenHex,
    )
    override fun submitPairPin(handle: Long, pinCode: String): Int =
        DroidToMacNative.nativeSubmitPairPin(handle, pinCode)
    override fun pollPairing(handle: Long, outStrings: Array<String>): Int =
        DroidToMacNative.nativePollPairing(handle, outStrings)
    override fun disconnect(handle: Long) = DroidToMacNative.nativeDisconnect(handle)
    override fun setMuted(handle: Long, muted: Boolean) = DroidToMacNative.nativeSetMuted(handle, muted)
    override fun sendPcm16(handle: Long, pcm: ShortArray, sampleCount: Int): Int =
        DroidToMacNative.nativeSendPcm16(handle, pcm, sampleCount)
    override fun sendHeartbeat(handle: Long): Int = DroidToMacNative.nativeSendHeartbeat(handle)
    override fun getStats(handle: Long, outStats: FloatArray): Int =
        DroidToMacNative.nativeGetStats(handle, outStats)
}

/**
 * Safe wrapper managing the native `Long` handle lifecycle.
 *
 * Callers must stop any active audio capture thread before calling [close], per
 * `docs/JNI_CONTRACT.md` threading guidelines. Double-[close] is safe and idempotent.
 */
class ManagedSenderBridge(
    private val ops: NativeOps = JniNativeOps,
) : SenderBridge {
    private val handleRef = AtomicLong(ops.create())

    override val isOpen: Boolean
        get() = handleRef.get() != 0L

    override fun connect(host: String, port: Int, sampleRate: Int): Int {
        val h = handleRef.get()
        if (h == 0L) return NativeContract.ERR_INVALID_HANDLE
        return ops.connect(h, host, port, sampleRate)
    }

    override fun startPairing(
        host: String,
        port: Int,
        sampleRate: Int,
        clientIdHex: String,
        deviceName: String,
        savedTokenHex: String,
    ): Int {
        val h = handleRef.get()
        if (h == 0L) return NativeContract.ERR_INVALID_HANDLE
        return ops.startPairing(h, host, port, sampleRate, clientIdHex, deviceName, savedTokenHex)
    }

    override fun submitPairPin(pinCode: String): Int {
        val h = handleRef.get()
        if (h == 0L) return NativeContract.ERR_INVALID_HANDLE
        return ops.submitPairPin(h, pinCode)
    }

    override fun pollPairing(outStrings: Array<String>): Int {
        val h = handleRef.get()
        if (h == 0L) return NativeContract.ERR_INVALID_HANDLE
        return ops.pollPairing(h, outStrings)
    }

    override fun disconnect() {
        val h = handleRef.get()
        if (h != 0L) {
            ops.disconnect(h)
        }
    }

    override fun setMuted(muted: Boolean) {
        val h = handleRef.get()
        if (h != 0L) {
            ops.setMuted(h, muted)
        }
    }

    override fun sendPcm16(pcm: ShortArray, sampleCount: Int): Int {
        val h = handleRef.get()
        if (h == 0L) return NativeContract.ERR_INVALID_HANDLE
        return ops.sendPcm16(h, pcm, sampleCount)
    }

    override fun sendHeartbeat(): Int {
        val h = handleRef.get()
        if (h == 0L) return NativeContract.ERR_INVALID_HANDLE
        return ops.sendHeartbeat(h)
    }

    override fun getStats(outStats: FloatArray): Int {
        val h = handleRef.get()
        if (h == 0L) return NativeContract.ERR_INVALID_HANDLE
        return ops.getStats(h, outStats)
    }

    override fun close() {
        val h = handleRef.getAndSet(0L)
        if (h != 0L) {
            ops.destroy(h)
        }
    }
}
