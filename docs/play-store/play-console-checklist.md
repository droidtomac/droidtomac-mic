# Google Play Console Submission & Policy Checklist

This checklist contains exact pre-filled policy declarations, keystore setup commands, and launch requirements for **`DroidToMac Mic`** (`com.droidtomac.mic`, `versionCode = 1`, `versionName = "0.1.0"`).

---

## 1. Pre-Submission Prerequisites

1. **Publish GitHub Pages (Privacy Policy + Mac Setup Landing):**
   - Enable GitHub Pages on `droidtomac/droidtomac-mic` from branch `main`, folder `/docs`.
   - Confirm both URLs return HTTP 200 over HTTPS:
     - Mac Setup Landing: `https://droidtomac.github.io/droidtomac-mic/`
     - Privacy Policy: `https://droidtomac.github.io/droidtomac-mic/privacy-policy.html`
   - Note: If the repo remains private while testing, remember that GitHub Pages on a private repo requires GitHub Pro/Team/Enterprise (or hosting `docs/` on a public repo / static host like Cloudflare Pages) so Google Play reviewers can open the Privacy Policy URL without logging in!
2. **Publish macOS Companion Binary (`v0.1.0`):**
   - Ensure the macOS Universal `.zip` (`DroidToMac-Mic-v0.1.0-macOS-Universal.zip`) is downloadable by reviewers and testers at `https://github.com/droidtomac/droidtomac-mic/releases/latest` (or public release mirror if the code repo stays private).
3. **Verify Release AAB Artifact:**
   - Built via `./scripts/build-android.sh --release` (with signing env vars configured).
   - `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`.
   - R8 minification + resource shrinking enabled, JNI symbols verified, `ndk.debugSymbolLevel = "SYMBOL_TABLE"`.
   - 16 KB ELF page alignment (`0x4000`) verified on `base/lib/arm64-v8a/libdroidtomac_android_ffi.so`.

---

## 2. Data Safety Form (Exact Answers)

In **Play Console → Policy → App content → Data safety**:

| Question | Answer |
| --- | --- |
| Does your app collect or share any of the required user data types? | **No** |
| Is all of the user data collected by your app encrypted in transit? | *(N/A — no data collected)* |
| Do you provide a way for users to request that their data is deleted? | *(N/A — no data collected; local pairing tokens are deleted via in-app "Forget" or uninstalling)* |
| Privacy Policy URL | `https://droidtomac.github.io/droidtomac-mic/privacy-policy.html` |

**Why "No data collected / No data shared" is accurate under Google Play policy:**
- Live microphone PCM audio is streamed exclusively on the user's own local Wi-Fi network (device-to-device LAN) and is never sent to developer servers, never persisted, and never collected off-device.
- Pairing tokens, installation UUID, manual IP/port, and language preference stay strictly on-device (`android:allowBackup="false"`).
- Zero analytics, ads, crash SDKs, or third-party trackers are bundled.

---

## 3. Foreground Service (`microphone`) Declaration

In **Play Console → Policy → App content → Foreground service permissions**:

### Declared Type
- `FOREGROUND_SERVICE_MICROPHONE` (`android:foregroundServiceType="microphone"` on `com.droidtomac.mic.service.DroidToMacService`)

### Justification Paragraph (Copy-Paste Ready — English)
```text
DroidToMac Mic turns an Android device into a live wireless microphone for the user's Mac computer over local Wi-Fi (for video calls, voice meetings, podcasts, and recording). When the user explicitly taps "Start Mic", DroidToMacService runs a microphone foreground service so live 48 kHz audio capture and local LAN streaming continue uninterrupted when the user locks their screen or switches to another app. While active, the app always displays a persistent ongoing notification showing LIVE / MUTED status with one-tap Mute, Unmute, and End controls so the user can immediately stop microphone capture at any time. Microphone capture never starts automatically in the background and stops immediately when the user taps Disconnect/End or when the Mac disconnects.
```

### Required Screen Recording Video (What to Show — ~20–30 seconds)
Google Play requires a short video (unlisted YouTube link or MP4 upload) demonstrating the core user-initiated foreground service flow:
1. Open **DroidToMac Mic** on Android (showing a discovered Mac or opening the Mac Setup / Mac Selector sheet).
2. Tap **Start Mic** → grant `RECORD_AUDIO` permission if prompted → show the **On Air** live equalizer responding to voice.
3. Pull down the notification shade (and optionally lock/switch away from the app) to clearly show the persistent **DroidToMac Mic** ongoing notification with the live timer, **Mute**, and **End** buttons.
4. Tap **Mute** from the notification to show state switching to **Muted**, then tap **End** to immediately stop the foreground service and dismiss the notification.

---

## 4. App Content Declarations

### App Access
- **Answer:** **All functionality is available without special access** (no login, no account, no subscription).
- **Optional Reviewer Note:**
  > DroidToMac Mic is a local Wi-Fi wireless microphone companion app for macOS. No account or login is required. You can inspect the UI, Mac Setup Guide ("Send link to Mac" / "Copy link"), Language switcher, and Manual IP & Port settings without a Mac. To test live audio streaming, install the free macOS companion app and BlackHole 2ch from https://droidtomac.github.io/droidtomac-mic/ on a Mac connected to the same Wi-Fi network.

### Ads
- **Does your app contain ads?** → **No**

### Content Rating (IARC)
- **Category:** Utility, Productivity, Communication, or Other
- **Violence / Sexual / Language / Controlled Substances / User Interaction / Location Sharing / Digital Purchases:** **No** to all
- **Expected Rating:** Everyone / PEGI 3 / ALL (전체이용가)

### Target Audience & Content
- **Target Age Group:** `18 and over` (or `13–15`, `16–17`, `18 and over` — avoid selecting under-13 to skip Families Policy review overhead while remaining a general utility app).
- **Could your store listing unintentionally appeal to children?** → **No**

### News / COVID-19 / Financial / Health / Government Apps
- **Answer:** **No** to all.

### Advertising ID
- **Does your app use advertising ID?** → **No**

---

## 5. Upload Keystore, Play App Signing & GitHub Secrets Guide

> **NEVER commit any `.keystore`, `.jks`, or password file into Git.** Always generate and back up your upload keystore outside the repository (e.g., `~/.android-keys/` + encrypted password manager backup).

### Step A: Generate an Upload Keystore (Outside the Repo)
```sh
mkdir -p ~/.android-keys
chmod 700 ~/.android-keys

keytool -genkeypair -v \
  -keystore ~/.android-keys/droidtomac-mic-upload.jks \
  -storetype PKCS12 \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000 \
  -alias droidtomac-upload
```
Keep a secure offline backup of `droidtomac-mic-upload.jks` and its passwords.

### Step B: Build a Signed Play Store `.aab` Locally
```sh
export ANDROID_KEYSTORE_PATH="$HOME/.android-keys/droidtomac-mic-upload.jks"
export ANDROID_KEYSTORE_PASSWORD="<your-keystore-password>"
export ANDROID_KEY_ALIAS="droidtomac-upload"
export ANDROID_KEY_PASSWORD="<your-key-password>"

./scripts/build-android.sh --release
```
This produces signed, R8-optimized, 16 KB ELF aligned artifacts:
- `dist/droidtomac-mic-android-arm64-v8a-release.aab` ← **Upload this file to Google Play Console**
- `dist/droidtomac-mic-android-arm64-v8a-release.apk`

### Step C: Configure GitHub Actions Secrets (Optional CI Release Signing)
Encode the keystore cleanly as single-line Base64:
```sh
base64 -i ~/.android-keys/droidtomac-mic-upload.jks | tr -d '\n' | pbcopy
```
Add these 4 repository secrets under **Settings → Secrets and variables → Actions**:
- `ANDROID_KEYSTORE_B64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

### Step D: Enroll in Play App Signing
1. In **Play Console → Setup → App signing**, let Google manage and protect your **App Signing Key** (default for all new apps).
2. Upload your signed `droidtomac-mic-android-arm64-v8a-release.aab` — Google automatically registers the certificate inside your `.aab` as your **Upload Key** and re-signs APKs distributed to users with the Google-managed App Signing Key.
3. Also note that Gradle packages native symbol tables (`ndk.debugSymbolLevel = "SYMBOL_TABLE"`) inside the `.aab` automatically for Play Console crash symbolication.

---

## 6. Personal Developer Account Closed Testing Requirement (12 Testers × 14 Days)

If publishing under a **personal Google Play Developer account** created after November 13, 2023, Google Play requires a closed test before granting Production access:

1. Create a **Closed testing** track (e.g., `Closed beta`) and upload your signed `.aab` (`versionCode = 1`).
2. Add at least **12 opted-in testers** (recommend inviting **15–20 testers** for buffer in case someone opts out) via email list or Google Group.
3. Have at least **12 testers stay continuously opted-in for at least 14 consecutive days** — encourage testers to install the app, open the Mac Setup Guide, and (for Mac owners) stream audio over Wi-Fi.
4. Collect tester feedback and ship at least one small polish update if any issues arise (bump `versionCode` to `2`).
5. After 14 continuous days, complete the **Apply for production access** questionnaire in Play Console (explaining how you recruited testers, what feedback was gathered, and how you verified 16 KB alignment & Mac companion onboarding).

---

## 7. Play Store Visual Assets Inventory (`docs/play-store/assets/`)

| Asset | Path | Exact Dimensions |
| --- | --- | --- |
| High-res App Icon | `docs/play-store/assets/app-icon-512.png` | `512 × 512` PNG (opaque 32-bit, no alpha transparency issues) |
| Feature Graphic | `docs/play-store/assets/feature-graphic-1024x500.png` | `1024 × 500` PNG |
| Korean Phone Screenshots (4) | `docs/play-store/assets/screenshots-ko/01..04.png` | `1080 × 1920` PNG each |
| English Phone Screenshots (4) | `docs/play-store/assets/screenshots-en/01..04.png` | `1080 × 1920` PNG each |
