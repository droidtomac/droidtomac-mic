# Security Policy

## Supported Versions

Security updates are provided for the latest minor release line:

| Version | Supported |
| ------- | --------- |
| `0.1.x` | Yes       |

## Reporting a Vulnerability

Please **do not** report security vulnerabilities through public GitHub issues.

Instead, report them privately via [GitHub Security Advisories](https://github.com/KimSungBeen/droidtomac-mic/security/advisories/new) on `KimSungBeen/droidtomac-mic`.

Include as much of the following as possible:

- Affected component (`droidtomac-protocol`, `droidtomac-core`, `droidtomac-macos-ffi`, `droidtomac-android-ffi`, `macos`, or `android`)
- Reproduction steps or proof-of-concept packet sequence
- Expected vs. actual behavior and potential impact

We aim to acknowledge reports within 72 hours and coordinate a fix and disclosure timeline with you.

## Security Model & Known Limitations

DroidToMac Mic is designed for **trusted local Wi-Fi networks** (home, office, or studio LAN) with zero cloud servers and zero telemetry. Please understand its exact security boundaries:

1. **Authorization & Session Gating (4-Digit PIN + 128-Bit Token):**
   - First-time connections require entering an ephemeral, cryptographically random 4-digit PIN displayed on the Mac screen (60-second TTL, maximum 5 attempts, constant-time verification).
   - Once approved, the Mac issues a 128-bit random `auth_token` and a per-session `authorized_session_id`.
   - Every incoming `Audio`, `Heartbeat`, and `Disconnect` packet is strictly validated against both the active `authorized_session_id` and the authorized peer's source IP address before reaching the jitter buffer or CoreAudio. Unauthorized packets are dropped immediately.
   - Revoking a trusted device on macOS immediately terminates any active session from that device, sends `PairRejected(Revoked)`, and fades output audio to silence.

2. **Unencrypted LAN Transport:**
   - UDP audio frames (`PCM16LE`) and pairing control packets are **not** encrypted with TLS/DTLS.
   - Treat DroidToMac Mic as **authorized local-network streaming**, not confidentiality-protected audio over hostile or untrusted public Wi-Fi networks.

3. **Local Credential Storage:**
   - **Android:** Paired Mac `auth_token` values are stored in app-private storage, and `android:allowBackup="false"` is enforced in `AndroidManifest.xml` so tokens are not synced to cloud backups.
   - **macOS:** Trusted device records (`client_id`, `auth_token`, display name) are currently stored in local `UserDefaults` (user-scoped preferences on disk, not macOS Keychain).

4. **Third-Party Virtual Audio Driver:**
   - DroidToMac Mic routes audio into [BlackHole 2ch](https://existential.audio/blackhole/) via standard macOS CoreAudio APIs and does not bundle, install, or run privileged kernel/HAL drivers of its own.
