# Release Process

This document describes how to cut a versioned release of **DroidToMac Mic** (`KimSungBeen/droidtomac-mic`).

## 1. Version Bump Checklist

All three surfaces must share the exact same semantic version before tagging:

| Surface | File | Fields to Update |
| --- | --- | --- |
| Rust workspace (4 crates) | `Cargo.toml` | `[workspace.package] version = "X.Y.Z"` (then run `cargo check` to refresh `Cargo.lock`) |
| macOS app bundle | `macos/Info.plist` | `CFBundleShortVersionString` (`X.Y.Z`) and `CFBundleVersion` (increment integer) |
| Android app | `android/app/build.gradle.kts` | `versionName = "X.Y.Z"` and `versionCode` (increment integer) |

## 2. Pre-Tag Verification

Run the full verification suite locally before tagging:

```sh
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
DROIDTOMAC_TEST_NULL_AUDIO=1 cargo test --workspace
./scripts/build-macos.sh
./scripts/build-android.sh
```

Confirm:
- `lipo -archs "dist/DroidToMac Mic.app/Contents/MacOS/DroidToMacMic"` reports both `x86_64` and `arm64`.
- `otool -L` on both slices shows only Apple system frameworks (`/System/Library/...` and `/usr/lib/...`).
- `scripts/build-android.sh` passes 16 KB ELF (`0x4000`) and `zipalign -c -P 16 -v 4` checks.

## 3. Creating a Release

Push an annotated semver tag starting with `v` (for example, `v0.1.0`):

```sh
git tag -a v0.1.0 -m "Release v0.1.0"
git push origin v0.1.0
```

The [`.github/workflows/release.yml`](../.github/workflows/release.yml) workflow will automatically:

1. Build the **macOS Universal Binary** (`x86_64` + `arm64`) on `macos-15`, verify architectures/dylibs/signature/smoke-test, optionally sign & notarize with Developer ID secrets if configured, and package `DroidToMac-Mic-<tag>-macOS-Universal.zip`.
2. Build the **Android `arm64-v8a` APK** on `ubuntu-latest` (signed release APK when keystore secrets are configured; otherwise unsigned release APK with a Step Summary note), verify 16 KB ELF alignment and `zipalign -P 16`, and package `DroidToMac-Mic-<tag>-android-arm64-v8a.apk` (or `-unsigned.apk`).
3. Generate combined `SHA256SUMS.txt` and attach SLSA Build Provenance via `actions/attest-build-provenance@v2`.
4. Publish the GitHub Release with auto-generated release notes and install instructions.

You can also trigger a dry-run/manual release build via **Actions → Release → Run workflow** (`workflow_dispatch`).

## 4. Optional Release Signing Secrets

The release workflow succeeds without signing secrets (ad-hoc signed macOS app + unsigned Android release APK) and prints clear guidance in the GitHub Actions Step Summary. To enable full production signing, configure these repository secrets:

### macOS Developer ID & Notarization (Optional)
- `APPLE_CERTIFICATE_P12_B64` — Base64-encoded `.p12` containing a **Developer ID Application** certificate
- `APPLE_CERTIFICATE_PASSWORD` — Password for the `.p12` archive
- `APPLE_SIGNING_IDENTITY` — Exact `codesign` identity string (e.g., `Developer ID Application: Name (TEAMID)`)
- `APPLE_NOTARY_APPLE_ID` — Apple ID email for `xcrun notarytool`
- `APPLE_NOTARY_APP_PASSWORD` — App-specific password for `xcrun notarytool`
- `APPLE_TEAM_ID` — 10-character Apple Developer Team ID

### Android Release Keystore (Optional)
- `ANDROID_KEYSTORE_B64` — Base64-encoded release `.jks` / `.keystore` file
- `ANDROID_KEYSTORE_PASSWORD` — Keystore store password
- `ANDROID_KEY_ALIAS` — Signing key alias
- `ANDROID_KEY_PASSWORD` — Signing key password
