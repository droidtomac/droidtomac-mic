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
     * Legacy unauthenticated UDP connect (kept for backwards compatibility).
     * Prefer nativeStartPairing + nativePollPairing + nativeSubmitPairPin for all
     * macOS receiver connections.
     */
    external fun nativeConnect(handle: Long, host: String, port: Int, sampleRate: Int): Int

    /**
     * Initiate trusted pairing or fast reconnect with a Mac receiver at host:port.
     * Audio transmission via nativeSendPcm16() is strictly blocked until nativePollPairing()
     * returns PAIR_STATUS_APPROVED (2).
     *
     * @param sampleRate 48000 (or 0 for default 48 kHz)
     * @param clientIdHex 32-char lowercase hex UUID persisted once per Android install (non-zero)
     * @param deviceName UTF-8 display name (e.g. "Galaxy S26 Ultra", truncated safely to <= 64 bytes)
     * @param savedTokenHex "" or 32 zeros on first-time connect, or 32-char hex token saved for this Mac
     * @return 0 on success (initial PairRequest transmitted), negative error code on failure.
     */
    external fun nativeStartPairing(
        handle: Long,
        host: String,
        port: Int,
        sampleRate: Int,
        clientIdHex: String,
        deviceName: String,
        savedTokenHex: String,
    ): Int

    /**
     * Submit the 4-digit ASCII PIN code shown on the Mac screen.
     * Call after nativePollPairing() returns PIN_REQUIRED (1) or PIN_INVALID (3).
     *
     * @param pinCode exactly 4 ASCII digits ("0000".."9999")
     * @return 0 on success, negative error code on invalid PIN or wrong state.
     */
    external fun nativeSubmitPairPin(handle: Long, pinCode: String): Int

    /**
     * Non-blocking poll of pairing progress and mid-stream revocation.
     * Drains UDP replies from Mac and retransmits PairRequest every ~600 ms while waiting.
     *
     * @param outStrings caller-supplied Array<String> of length >= 2:
     *   - On PIN_REQUIRED (1) or PIN_INVALID (3): outStrings[0] = remaining attempts (e.g. "5")
     *   - On APPROVED (2): outStrings[0] = macIdHex (32 hex), outStrings[1] = authTokenHex (32 hex)
     * @return status code 0..7, or negative error code.
     */
    external fun nativePollPairing(handle: Long, outStrings: Array<String>): Int

    /** Send Disconnect control packets (if authorized) and close the UDP socket. */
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
     * Transmit a Heartbeat control packet, drain incoming control packets (ControlAck, Disconnect,
     * PairApproved, PairRejected), and evaluate peer liveness.
     * @return HEARTBEAT_STATUS_CONNECTED (0), HEARTBEAT_STATUS_RECONNECTING (1),
     *         ERR_REVOKED (-6), ERR_PEER_DISCONNECTED (-7), or negative error code.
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
