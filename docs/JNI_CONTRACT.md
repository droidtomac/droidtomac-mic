# DroidToMac Mic Android JNI Contract

Native library: `libdroidtomac_android_ffi.so` (built from `crates/droidtomac-android-ffi` for `aarch64-linux-android` / `arm64-v8a` with 16 KB ELF alignment).
Place the built `.so` at `app/src/main/jniLibs/arm64-v8a/libdroidtomac_android_ffi.so`.

## 1. Exact Kotlin Declarations

```kotlin
package com.droidtomac.mic.nativebridge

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
        savedTokenHex: String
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
     * @return status code 0..7 (see Section 2), or negative error code (see Section 3).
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
     * Blocked (returns ERR_NOT_CONNECTED = -3) until pairing is APPROVED.
     * Opportunistically drains incoming control packets (~100 ms cadence) to catch graceful
     * Mac Disconnect or mid-stream revocation with < 200 ms latency. While Reconnecting,
     * audio transmission pauses (returns 0) until peer ACKs or PairApproved resumes.
     *
     * @param pcm caller-reused ShortArray containing mono PCM16LE samples
     * @param sampleCount number of valid samples in pcm (0 <= sampleCount <= pcm.size)
     * @return number of UDP audio packets transmitted (>= 0), ERR_REVOKED (-6),
     *         ERR_PEER_DISCONNECTED (-7), or negative error code
     */
    external fun nativeSendPcm16(handle: Long, pcm: ShortArray, sampleCount: Int): Int

    /**
     * Transmit a Heartbeat control packet, non-blockingly drain incoming control packets
     * (ControlAck, Disconnect, PairApproved, PairRejected), and evaluate peer liveness.
     *
     * While silent >= 4.0 s, transitions to Reconnecting (also probing with trusted PairRequest
     * every 1 s for seamless auto-recovery). At >= 20.0 s silence (or on explicit Mac Disconnect),
     * closes the session and returns ERR_PEER_DISCONNECTED (-7).
     *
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
```

## 2. `nativePollPairing` Status Codes

| Code | Name                        | `outStrings` Output | Meaning |
|------|-----------------------------|---------------------|---------|
| `0`  | `WAITING`                   | unchanged           | Waiting for Mac response (`PairRequest` or `PairPinSubmit` in flight) |
| `1`  | `PIN_REQUIRED`              | `[0]` = remaining attempts (e.g. `"5"`) | Mac generated a 4-digit PIN — show 4-digit PIN entry UI on Android |
| `2`  | `APPROVED`                  | `[0]` = `macIdHex`, `[1]` = `authTokenHex` | Approved! Persist `(macIdHex, authTokenHex)` and start streaming `AudioRecord` PCM16 |
| `3`  | `PIN_INVALID`               | `[0]` = remaining attempts (e.g. `"4"`) | Wrong PIN entered; show error & allow retry |
| `4`  | `REJECTED_CANCELLED`        | unchanged           | Mac user clicked Cancel on the PIN popup |
| `5`  | `REJECTED_TOO_MANY_ATTEMPTS`| unchanged           | Exhausted all 5 PIN entry attempts |
| `6`  | `TIMED_OUT`                 | unchanged           | Pairing request (30 s) or Mac 4-digit PIN (60 s) timed out |
| `7`  | `REVOKED`                   | unchanged           | Mac owner revoked trust for this device (stream stopped) |
| `8`  | `PEER_DISCONNECTED`         | unchanged           | Mac disconnected cleanly or stopped responding to heartbeats (stream stopped) |
| `< 0`| Error code                  | unchanged           | See Section 3 |

## 2b. `nativeSendHeartbeat` Status Codes

| Code | Name                        | Meaning |
|------|-----------------------------|---------|
| `0`  | `HEARTBEAT_STATUS_CONNECTED`| Peer is responsive (`ControlAck` received within 4.0 s) |
| `1`  | `HEARTBEAT_STATUS_RECONNECTING` | No `ControlAck` for >= 4.0 s; audio paused while probing Mac for recovery |
| `-6` | `ERR_REVOKED`               | Mac revoked trust mid-stream (stream stopped) |
| `-7` | `ERR_PEER_DISCONNECTED`     | Mac sent graceful `Disconnect` or remained unreachable for >= 20.0 s (stream stopped) |

## 3. Error Codes

| Code | Name                 | Meaning |
|------|----------------------|---------|
| `>= 0` | `OK` / packet count / poll status | Success (`nativeSendPcm16` returns number of packets sent) |
| `-1` | `ERR_INVALID_HANDLE` | `handle == 0L` |
| `-2` | `ERR_INVALID_ARG`    | Invalid host, port (`1..=65535`), sampleRate, hex ID/token, 4-digit PIN, state, or array length |
| `-3` | `ERR_NOT_CONNECTED`  | Streaming/polling called before `nativeStartPairing` or prior to `APPROVED` |
| `-4` | `ERR_NETWORK`        | DNS resolution, UDP bind/connect, or non-blocking send error |
| `-5` | `ERR_INTERNAL`       | Unexpected JNI failure or internal error |
| `-6` | `ERR_REVOKED`        | Mac revoked trust mid-stream (detected during `nativeSendHeartbeat` / `nativeSendPcm16`) |
| `-7` | `ERR_PEER_DISCONNECTED` | Mac disconnected cleanly (`Disconnect` packet) or timed out (>= 20.0 s without `ControlAck`) |

## 4. Threading & Zero-GC Guidelines

- **`nativeGetStats` and `nativeSetMuted`** are completely lock-free (pure atomics) and safe to call at 30–60 Hz from the UI/ViewModel thread while `AudioRecord` streams on a high-priority audio thread.
- **Pairing polling:** Call `nativePollPairing` every ~100–200 ms on a background/IO coroutine during pairing (and optionally every ~500 ms alongside `nativeSendHeartbeat` while streaming to catch mid-stream revocation).
- **Reuse buffers:** Allocate one `ShortArray(960)` (or `AudioRecord.getMinBufferSize(...) / 2`) for capture, one `FloatArray(5)` for telemetry polling, and one `Array(2) { "" }` for `nativePollPairing`.
- **Lifecycle:** Ensure all capture threads have stopped calling `nativeSendPcm16` before invoking `nativeDestroy(handle)`.
- **Android Build (16 KB ELF aligned):** Cross-compile with NDK API 26+ (`aarch64-linux-android26-clang`, using `darwin-x86_64` on macOS or `linux-x86_64` on Linux):
  ```sh
  NDK_HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64" # darwin-x86_64 or linux-x86_64
  CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ANDROID_HOME/ndk/27.0.12077973/toolchains/llvm/prebuilt/${NDK_HOST_TAG}/bin/aarch64-linux-android26-clang" \
    cargo build -p droidtomac-android-ffi --release --target aarch64-linux-android
  ```
