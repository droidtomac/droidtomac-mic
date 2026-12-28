<p align="center">
  <strong>English</strong> · <a href="docs/i18n/README.ko.md">한국어</a> · <a href="docs/i18n/README.ja.md">日本語</a> · <a href="docs/i18n/README.zh-CN.md">简体中文</a>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo-dark.svg" />
    <source media="(prefers-color-scheme: light)" srcset="assets/logo-light.svg" />
    <img src="assets/logo-light.svg" alt="DroidToMac Mic" width="440" />
  </picture>
</p>

<p align="center">
  <a href="https://github.com/droidtomac/droidtomac-mic/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/droidtomac/droidtomac-mic/ci.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
  <a href="https://github.com/droidtomac/droidtomac-mic/releases"><img src="https://img.shields.io/github/v/release/droidtomac/droidtomac-mic?include_prereleases&style=flat-square&label=Release" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-3B82F6?style=flat-square" alt="License: MIT" /></a>
  <img src="https://img.shields.io/badge/Rust-1.88%2B-111827?style=flat-square&logo=rust&logoColor=white" alt="Rust 1.88+" />
  <img src="https://img.shields.io/badge/macOS-Intel%20%2B%20Apple%20Silicon-111827?style=flat-square&logo=apple&logoColor=white" alt="macOS Intel + Apple Silicon" />
  <img src="https://img.shields.io/badge/Android-arm64--v8a%20%7C%2016KB-111827?style=flat-square&logo=android&logoColor=3DDC84" alt="Android arm64-v8a 16KB" />
</p>

**DroidToMac Mic** turns your Android phone into a low-latency wireless microphone for your Mac over local Wi-Fi—powered by a shared zero-allocation Rust audio core, a native Swift menu bar app (Intel + Apple Silicon Universal Binary), and a zero-GC Kotlin Foreground Service Android app.

## Official Downloads

Find these files under **Assets** in the [latest official GitHub release](https://github.com/droidtomac/droidtomac-mic/releases/latest).

- **Android** — Signed `DroidToMac-Mic-<version>-android-arm64-v8a.apk`. The Android app ID is `com.droidtomac.mic`.
- **macOS** — `DroidToMac-Mic-<version>-macOS-Universal.zip` for Intel and Apple Silicon Macs. See the [Mac setup guide](https://droidtomac.github.io/droidtomac-mic/).
- **Checksums** — `SHA256SUMS.txt` lists the SHA-256 checksums for both downloads.

## Highlights

- **Intel + Apple Silicon Universal Binary (`x86_64` + `arm64`):** Single native `DroidToMac Mic.app` bundle for macOS 13.0+ with zero third-party dylib dependencies.
- **Zero-Allocation Rust Audio Core:** Lock-free SPSC ring buffer (`rtrb`), adaptive jitter buffer (20–80 ms) with packet reordering and smooth PLC, EMA + PI clock drift compensation with cubic Hermite resampling, click-free 5 ms gain/mute ramps, and soft clipping.
- **4-Digit PIN Trusted Pairing & Strict Packet Gate:** AirPlay-style first-time 4-digit PIN verification (60 s TTL, 5 attempts max, constant-time check), 128-bit persistent reconnect token, and strict per-packet `(source IP, session_id)` authorization in Rust before audio reaches CoreAudio.
- **Instant Disconnect & Auto-Reconnect:** Bidirectional `Heartbeat`/`ControlAck` liveness monitoring, graceful `Disconnect` teardown (< 200 ms), automatic transient Wi-Fi drop recovery, and mid-stream revocation.
- **Modern Android Support (API 26–36):** `arm64-v8a` JNI library with verified **16 KB ELF page-size alignment** (`0x4000`) and `zipalign -P 16` for Android 14–17 devices, persistent Foreground Service notification, and Android 16+ Live Updates / Samsung Now Bar support.
- **Bilingual Native UI:** Full English and Korean (`en` / `ko`) localization on both macOS and Android, plus real-time setup readiness checks.

## Architecture

```mermaid
flowchart LR
    A["Android App (Kotlin + Foreground Service)<br/>NsdManager (_droidtomac._udp.) · AudioRecord 48 kHz PCM16"] --> B["droidtomac-android-ffi (.so)<br/>16 KB Aligned JNI · Zero-GC 10 ms Framing"]
    B -->|"Local Wi-Fi UDP (DTMM v1)<br/>4-Digit PIN + Session Gate"| C["droidtomac-macos-ffi (.a)<br/>Adaptive Jitter · PLC · Drift Resampler · DSP"]
    C --> D["macOS Menu Bar App (Swift/SwiftUI)<br/>Universal Binary (x86_64 + arm64) · Bonjour"]
    C -->|"CoreAudio HAL<br/>(Strict BlackHole Guard)"| E["BlackHole 2ch Driver<br/>Virtual Input for Zoom / Meet / OBS / macOS"]
```

## Requirements

- **macOS:** macOS 13.0+ (Intel `x86_64` or Apple Silicon `arm64`) and [BlackHole 2ch](https://existential.audio/blackhole/) installed at `/Library/Audio/Plug-Ins/HAL/BlackHole2ch.driver`.
- **Android:** Android 8.0+ (API 26+), `arm64-v8a` device on the same local Wi-Fi network as your Mac.

## Quick Start

### 1. Install BlackHole 2ch on macOS

```sh
brew install blackhole-2ch
```

*(Alternatively, download the official installer from [existential.audio/blackhole](https://existential.audio/blackhole/).)*

### 2. Install & Launch the macOS App

1. Download the macOS Universal ZIP from [Official Downloads](#official-downloads), unzip it, and move `DroidToMac Mic.app` to `/Applications/`.
2. **Gatekeeper note (ad-hoc signed builds):** If macOS reports that the app cannot be verified because it is not notarized with a paid Apple Developer ID, clear the quarantine attribute once:
   ```sh
   xattr -cr "/Applications/DroidToMac Mic.app"
   ```
3. Launch **DroidToMac Mic** from `/Applications/` and confirm the menu bar popover shows **BlackHole 2ch** ready and listening (`_droidtomac._udp.`).

### 3. Install the Android App & Pair with 4-Digit PIN

1. Download the signed Android APK from [Official Downloads](#official-downloads) and install it on your phone (or via `adb install -r`).
2. Open **DroidToMac Mic** on Android, grant microphone (and notification) permissions, and select your discovered Mac (or enter its LAN `IP:port`).
3. Tap **Start Mic**. On first connection, your Mac displays a **4-digit PIN**—enter it on Android to establish trust. Future connections reconnect automatically with zero PIN prompt.
4. Select **BlackHole 2ch** as your microphone in **System Settings → Sound → Input** (or directly inside Zoom, Google Meet, Discord, OBS, etc.).

## Security & Privacy

- **100% Local LAN:** Audio and control packets never leave your local Wi-Fi network. Zero cloud servers, zero accounts, zero analytics or telemetry.
- **Trusted Session Gate:** Every audio packet must match an authorized `(IP, session_id)` established via 4-digit PIN or persisted 128-bit `auth_token`. Note that LAN UDP audio is **not** TLS/DTLS encrypted; use on trusted local networks only. See [SECURITY.md](SECURITY.md) for the full security model.
- **BlackHole 2ch Licensing:** BlackHole 2ch is a separate third-party virtual audio driver licensed under **GPL-3.0**. DroidToMac Mic does **not** bundle, link against, or redistribute BlackHole—it only routes audio through standard macOS CoreAudio APIs to a user-installed BlackHole device.

## Repository Layout

- [`crates/droidtomac-protocol/`](crates/droidtomac-protocol/) — Zero-allocation binary UDP packet & pairing codecs (`"DTMM"` v1). Spec: [docs/PROTOCOL.md](docs/PROTOCOL.md).
- [`crates/droidtomac-core/`](crates/droidtomac-core/) — Lock-free ring buffer, adaptive jitter buffer + PLC, clock drift controller + Hermite resampler, and DSP/metering.
- [`crates/droidtomac-macos-ffi/`](crates/droidtomac-macos-ffi/) — macOS C-ABI `staticlib` ([include/droidtomac_macos.h](include/droidtomac_macos.h)) with strict `BlackHole 2ch` CoreAudio routing.
- [`crates/droidtomac-android-ffi/`](crates/droidtomac-android-ffi/) — Android JNI `cdylib` (`com.droidtomac.mic.nativebridge.DroidToMacNative`). Spec: [docs/JNI_CONTRACT.md](docs/JNI_CONTRACT.md).
- [`macos/`](macos/) — Native Swift/SwiftUI menu bar app, Bonjour advertiser, setup readiness monitor, and `en`/`ko` resources.
- [`android/`](android/) — Kotlin Android app, Foreground Service, `NsdManager` discovery, PIN pairing UI, and JVM unit tests.
- [`scripts/`](scripts/) — Reproducible build & verification scripts (`build-macos.sh`, `build-android.sh`, `generate-icons.sh`).

## Building from Source

### Toolchains
- **Rust 1.88+** with targets `x86_64-apple-darwin`, `aarch64-apple-darwin`, and `aarch64-linux-android`
- **macOS:** Xcode Command Line Tools (`swiftc`, `lipo`, `otool`, `codesign`)
- **Android (macOS or Linux):** OpenJDK 21, Android SDK (`compileSdk = 36`), NDK `27.0.12077973`, Build-Tools 35/36
- **Linux Rust tests/lints:** `sudo apt-get install -y libasound2-dev pkg-config`

### Commands

```sh
# 1. Rust formatting, lints, and tests (works with BlackHole 2ch or headlessly via test null sink)
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# 2. macOS Universal Binary (works identically on Intel and Apple Silicon Macs)
./scripts/build-macos.sh

# 3. Android arm64-v8a APK + JVM unit tests + 16 KB alignment verification (macOS or Linux)
./scripts/build-android.sh            # Debug APK
./scripts/build-android.sh --release  # Release APK (signed when ANDROID_KEYSTORE_* env vars are set)
```

See [CONTRIBUTING.md](CONTRIBUTING.md) and [docs/RELEASING.md](docs/RELEASING.md) for contributor guidelines and release workflows.

## License

Licensed under the [MIT License](LICENSE). Copyright (c) 2026 KimSungBeen.

See the [App Name and Logo Policy](BRAND_POLICY.md) for guidance on referring to the project and identifying unofficial builds.
