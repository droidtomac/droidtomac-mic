package com.droidtomac.mic.nativebridge

/**
 * Direct JNI bridge to `libdroidtomac_android_ffi.so` (`crates/droidtomac-android-ffi`).
 *
 * Declarations match `docs/JNI_CONTRACT.md` verbatim.
 */
object DroidToMacNative {
    init {
        System.loadLibrary("droidtomac_android_ffi")
    }

    /** Allocate a native sender handle. Returns 0L on failure. */
    external fun nativeCreate(): Long

    /** Disconnect (sending Disconnect packets) and release native memory. */
    external fun nativeDestroy(handle: Long)

    /**
     * Connect UDP sender to host:port at sampleRate Hz (pass 48000 or 0 for default 48 kHz).
     * Automatically transmits an initial Heartbeat packet.
     * @return 0 on success, negative error code on failure.
     */
    external fun nativeConnect(handle: Long, host: String, port: Int, sampleRate: Int): Int

    /** Send Disconnect control packets and close the UDP socket. */
    external fun nativeDisconnect(handle: Long)

    /**
     * Lock-free mute toggle (safe to call from UI thread).
     * While muted, nativeSendPcm16 still transmits 10 ms zeroed Audio frames with FLAG_MUTED
     * so the macOS receiver stays connected and reports silence (RMS = 0, Peak = 0).
     */
    external fun nativeSetMuted(handle: Long, muted: Boolean)

    /**
     * Frame mono PCM16 samples into 10 ms UDP packets (480 samples @ 48 kHz) and transmit.
     * Uses pre-allocated internal scratch & framing buffers (zero heap allocations per call).
     * Handles arbitrary AudioRecord read chunk sizes (e.g., 256, 480, 960, 1024 samples).
     *
     * @param pcm caller-reused ShortArray containing mono PCM16LE samples
     * @param sampleCount number of valid samples in pcm (0 <= sampleCount <= pcm.size)
     * @return number of UDP audio packets transmitted (>= 0), or negative error code
     */
    external fun nativeSendPcm16(handle: Long, pcm: ShortArray, sampleCount: Int): Int

    /**
     * Transmit a Heartbeat control packet (e.g., every 500 ms if audio capture is paused).
     * @return 0 on success, negative error code on failure.
     */
    external fun nativeSendHeartbeat(handle: Long): Int

    /**
     * Populate caller's pre-allocated FloatArray (length >= 5) with lock-free stats:
     *   outStats[0] = connected (0.0f or 1.0f)
     *   outStats[1] = rms (0.0f .. 1.0f linear)
     *   outStats[2] = peak (0.0f .. 1.0f linear)
     *   outStats[3] = packetsSent (monotonic count as float)
     *   outStats[4] = sendErrors (monotonic count as float)
     *
     * @return 0 on success, negative error code on failure.
     */
    external fun nativeGetStats(handle: Long, outStats: FloatArray): Int
}
