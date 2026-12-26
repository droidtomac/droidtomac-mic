# DroidToMac Mic Android JNI Contract

Native library: `libdroidtomac_android_ffi.so` (built from `crates/droidtomac-android-ffi` for `aarch64-linux-android` / `arm64-v8a`).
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
```

## 2. Error Codes

| Code | Name                 | Meaning |
|------|----------------------|---------|
| `>= 0` | `OK` / packet count | Success (`nativeSendPcm16` returns number of packets sent) |
| `-1` | `ERR_INVALID_HANDLE` | `handle == 0L` |
| `-2` | `ERR_INVALID_ARG`    | Invalid host, port (`1..=65535`), sampleRate, sampleCount, or `outStats.size < 5` |
| `-3` | `ERR_NOT_CONNECTED`  | `nativeSendPcm16` or `nativeSendHeartbeat` called before `nativeConnect` |
| `-4` | `ERR_NETWORK`        | DNS resolution, UDP bind/connect, or non-blocking send error |
| `-5` | `ERR_INTERNAL`       | Unexpected JNI failure or internal error |

## 3. Threading & Zero-GC Guidelines

- **`nativeGetStats` and `nativeSetMuted`** are completely lock-free (pure atomics) and safe to call at 30–60 Hz from the UI/ViewModel thread while `AudioRecord` streams on a high-priority audio thread.
- **Reuse buffers:** Allocate one `ShortArray(960)` (or `AudioRecord.getMinBufferSize(...) / 2`) for capture and one `FloatArray(5)` for telemetry polling so the Android capture loop generates zero garbage.
- **Lifecycle:** Ensure all capture threads have stopped calling `nativeSendPcm16` before invoking `nativeDestroy(handle)`.
- **Android Build:** Cross-compile with NDK API 26+ (`aarch64-linux-android26-clang`):
  ```sh
  CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ANDROID_HOME/ndk/27.0.12077973/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang" \
    cargo build -p droidtomac-android-ffi --release --target aarch64-linux-android
  ```
