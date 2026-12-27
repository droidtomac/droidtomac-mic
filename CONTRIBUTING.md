# Contributing to DroidToMac Mic

Thank you for your interest in contributing to **DroidToMac Mic**!

## Repository Layout

```text
crates/
  droidtomac-protocol/     # Zero-allocation "DTMM" UDP binary wire protocol & pairing codecs
  droidtomac-core/         # Lock-free SPSC ring buffer, adaptive jitter buffer, PLC, drift resampler, DSP
  droidtomac-macos-ffi/    # macOS C-ABI staticlib receiver engine & BlackHole 2ch CoreAudio backend
  droidtomac-android-ffi/  # Android JNI cdylib UDP sender & pairing client
include/                   # C header (droidtomac_macos.h) & Clang module map for Swift
macos/                     # Native Swift/SwiftUI macOS menu bar app (Intel + Apple Silicon Universal)
android/                   # Kotlin Android app (Foreground Service, NsdManager discovery, PIN pairing UI)
scripts/                   # Reproducible build & icon scripts (build-macos.sh, build-android.sh, generate-icons.sh)
docs/                      # Wire protocol spec, JNI contract, release process, and i18n READMEs
```

## Development Prerequisites

- **Rust:** `1.88+` (stable) with `rustfmt`, `clippy`, and targets:
  - `x86_64-apple-darwin` & `aarch64-apple-darwin` (for macOS Universal Binary)
  - `aarch64-linux-android` (for Android `arm64-v8a` JNI `.so`)
- **macOS App:** macOS 13.0+ with Xcode Command Line Tools (`swiftc`, `lipo`, `otool`, `codesign`) and [BlackHole 2ch](https://existential.audio/blackhole/) (`brew install blackhole-2ch`) for live audio testing.
- **Android App:** OpenJDK 21, Android SDK (`compileSdk = 36`), Android NDK `27.0.12077973`, and Android Build-Tools 35/36 (`zipalign -P 16`).
- **Linux Rust CI Parity:** `sudo apt-get install -y libasound2-dev pkg-config` (required by `cpal` when compiling the workspace on Linux).

## Engineering Rules & Guardrails

Please follow these project invariants in every pull request:

1. **Zero-Allocation Audio Hot Path:** Never allocate on the heap, block on mutexes, or perform I/O in the CoreAudio callback (`crates/droidtomac-macos-ffi/src/audio.rs`) or the Android PCM16 capture loop (`AudioRecord` → `nativeSendPcm16`).
2. **Strict BlackHole 2ch Guard on macOS:** The macOS receiver must **never** silently fall back to built-in speakers or a null sink in production builds. The `test-null-audio` feature in `droidtomac-macos-ffi` is strictly for tests/CI and must never be enabled in release builds.
3. **Keep `lto = false` in `Cargo.toml`:** Release profiles intentionally keep `lto = false` (with `codegen-units = 1`, `opt-level = 3`) for reliable cross-architecture linking and fast reproducible builds.
4. **16 KB Page-Size Alignment on Android:** Preserve `-Wl,-z,max-page-size=16384` and `-Wl,-z,common-page-size=16384` in `.cargo/config.toml` and `scripts/build-android.sh`, plus `useLegacyPackaging = false` in `android/app/build.gradle.kts`.
5. **100% Localization Parity (`en` & `ko`):** Any UI string added, renamed, or removed on Android (`values/strings.xml` & `values-ko/strings.xml`) or macOS (`en.lproj/Localizable.strings` & `ko.lproj/Localizable.strings`) must stay in 100% parity with zero unused keys (enforced by `LocalizationStringsParityTest`).
6. **Concept C Editorial UI:** Keep both macOS and Android interfaces crisp, calm, and free of filler copy or redundant chrome.

## Local Verification Checklist

Before opening a pull request, run the relevant checks locally:

```sh
# 1. Rust formatting, lints, and tests (both real BlackHole and headless null-audio modes)
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
DROIDTOMAC_TEST_NULL_AUDIO=1 cargo test --workspace

# 2. macOS Universal Binary build (x86_64 + arm64), dylib audit, signature, and smoke test
./scripts/build-macos.sh

# 3. Android arm64-v8a JNI build, 16 KB alignment check, and JVM unit tests
./scripts/build-android.sh
```

## Pull Request Guidelines

- Keep PRs focused on a single concern and explain **why** the change is needed.
- Update [docs/PROTOCOL.md](docs/PROTOCOL.md) or [docs/JNI_CONTRACT.md](docs/JNI_CONTRACT.md) whenever wire formats, pairing states, or FFI/JNI signatures change.
- Never commit personal hostnames, real local network IP addresses, device serial numbers, or signing keystores into code or tests—use generic names (e.g., `"Alex's MacBook Pro"`) and RFC 5737 / RFC 1918 documentation IPs (`192.0.2.x` or `192.168.1.x`).
- All contributions are licensed under the [MIT License](LICENSE).
