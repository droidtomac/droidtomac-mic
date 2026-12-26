# DroidToMac Mic

Low-latency wireless Android-to-macOS external microphone powered by a shared Rust audio core, a native Swift menu bar app (Intel + Apple Silicon Universal Binary), and a zero-GC Kotlin Foreground Service Android app.

## Architecture

```text
Android (Galaxy / arm64-v8a)                         macOS (x86_64 + arm64 Universal)
┌────────────────────────────────────┐               ┌──────────────────────────────────────────────┐
│ Kotlin UI + Foreground Service     │               │ Swift Menu Bar App (DroidToMac Mic.app)      │
│  • NsdManager (_droidtomac._udp.)  │   mDNS/UDP    │  • Bonjour (_droidtomac._udp.)               │
│  • AudioRecord 48kHz Mono PCM16    │ ────────────► │  • Live Level Meter, Mute, Gain, Stats       │
│  • Zero-GC capture loop (10 ms)    │  (PCM16LE)    │  • BlackHole 2ch device guard                │
├────────────────────────────────────┤               ├──────────────────────────────────────────────┤
│ crates/droidtomac-android-ffi (.so)│               │ crates/droidtomac-macos-ffi (.a + C-ABI)     │
└─────────────────┬──────────────────┘               └──────────────────────┬───────────────────────┘
                  │                                                         │
                  ▼                                                         ▼
        ┌──────────────────────────────────────────────────────────────────────────┐
        │ Shared Rust Workspace: crates/droidtomac-protocol + crates/droidtomac-core│
        │  • 32-byte "DTMM" UDP header (MTU <= 1200 B, zero-alloc encode/decode)   │
        │  • Lock-free SPSC ring buffer (rtrb)                                     │
        │  • Adaptive jitter buffer (20–80 ms), packet reordering, smooth PLC      │
        │  • EMA + PI clock drift compensation & cubic Hermite resampling          │
        │  • Click-free 5 ms gain/mute ramp, soft clipper, atomic RMS/Peak meter   │
        └──────────────────────────────────────────────────────────────────────────┘
                                                                            │
                                                                            ▼
                                                                 BlackHole 2ch Driver
                                                         (Select as Mic in macOS / Zoom / Meet)
```

### Repository Layout

- `crates/droidtomac-protocol/` — Zero-allocation binary UDP packet encoder/decoder (`"DTMM"` v1, 48 kHz mono PCM16LE, 480-sample / 10 ms frames). See [docs/PROTOCOL.md](docs/PROTOCOL.md).
- `crates/droidtomac-core/` — Lock-free ring buffer, adaptive jitter buffer + PLC, clock drift controller + Hermite resampler, and DSP/metering utilities.
- `crates/droidtomac-macos-ffi/` — macOS `staticlib` C-FFI (`include/droidtomac_macos.h`, `include/module.modulemap`) with `cpal` CoreAudio output strictly targeting `BlackHole 2ch` by default (never silently falling back to built-in speakers).
- `crates/droidtomac-android-ffi/` — Android `cdylib` JNI bindings (`com.droidtomac.mic.nativebridge.DroidToMacNative`). See [docs/JNI_CONTRACT.md](docs/JNI_CONTRACT.md).
- `macos/` — Native Swift/SwiftUI macOS menu bar app (`NSStatusItem` + popover, Bonjour advertising, gain/mute controls, live stats).
- `android/` — Kotlin Android app with microphone Foreground Service, partial WakeLock, `NsdManager` auto-discovery, manual `host:port` override, and live RMS/Peak meter.
- `scripts/` — Reproducible build scripts for macOS (`build-macos.sh`) and Android (`build-android.sh`).

## Requirements

- **macOS:** macOS 13.0+ (Intel `x86_64` or Apple Silicon `arm64`), [BlackHole 2ch](https://existential.audio/blackhole/) installed at `/Library/Audio/Plug-Ins/HAL/BlackHole2ch.driver`.
- **Android:** Android 8.0+ (API 26+), `arm64-v8a` device on the same Wi-Fi network as the Mac.
- **Build Toolchain:**
  - Rust (`rustc`, `cargo`, `rustup`) with targets `x86_64-apple-darwin`, `aarch64-apple-darwin`, and `aarch64-linux-android`
  - Xcode Command Line Tools (`swiftc`, `lipo`, `codesign`)
  - OpenJDK 21 (`JAVA_HOME`) and Android SDK + NDK 27 (`ANDROID_HOME`)

## Build & Test

### 1. Run Rust Workspace Tests & Lints

```sh
cargo test --workspace
cargo clippy --workspace --all-targets -- -D warnings
```

### 2. Build macOS App (Universal Binary)

```sh
./scripts/build-macos.sh
```

Produces `dist/DroidToMac Mic.app` containing a Universal (`x86_64` + `arm64`) binary, ad-hoc signed and ready to launch. You can also run its built-in headless smoke test:

```sh
"./dist/DroidToMac Mic.app/Contents/MacOS/DroidToMacMic" --smoke-test
```

### 3. Build Android APK (`arm64-v8a`)

```sh
./scripts/build-android.sh
```

Cross-compiles `libdroidtomac_android_ffi.so`, stages it into `android/app/src/main/jniLibs/arm64-v8a/`, runs `:app:testDebugUnitTest`, and produces `dist/droidtomac-mic-android-arm64-v8a-debug.apk`.

## Quickstart

1. **Install BlackHole 2ch on your Mac** (if not already installed):
   ```sh
   brew install blackhole-2ch
   ```
2. **Launch the macOS receiver:**
   ```sh
   open "dist/DroidToMac Mic.app"
   ```
   Click the microphone icon in the macOS menu bar and confirm it is **Standby** / **Listening** (advertising `_droidtomac._udp.` over Bonjour) with output routed to **BlackHole 2ch**.
3. **Install and launch the Android app:**
   ```sh
   adb install -r dist/droidtomac-mic-android-arm64-v8a-debug.apk
   ```
   Open **DroidToMac Mic** on your phone, grant microphone (and notification) permissions, tap your discovered Mac (or enter `IP:port` shown in the Mac menu bar), and tap **Start Mic**.
4. **Select BlackHole 2ch as your microphone on macOS:**
   - Open **System Settings → Sound → Input** and choose **BlackHole 2ch** (or select **BlackHole 2ch** directly as the microphone in Zoom, Discord, Google Meet, OBS, etc.).
   - Speak into your Android phone and verify the live level meter moves on both Android and the Mac menu bar popover.
