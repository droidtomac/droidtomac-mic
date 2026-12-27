# DroidToMac Mic Wire Protocol & Discovery Specification (v1)

## 1. Transport & Audio Format

- **Transport:** UDP over local Wi-Fi (IPv4/IPv6).
- **Default Audio Format:** 48,000 Hz, Mono (1 channel), Signed 16-bit PCM Little-Endian (`PCM16LE`).
- **Default Frame Size:** 480 samples (10 ms at 48 kHz) = 960 bytes audio payload + 32 bytes header = **992 bytes** total UDP payload.
- **MTU Cap:** Maximum packet size is **1,200 bytes** (`MAX_PACKET_SIZE = 1200`, `MAX_PAYLOAD_BYTES = 1168`, up to 584 mono PCM16 samples) to avoid IPv4/IPv6 fragmentation across standard Wi-Fi networks.

## 2. Binary Packet Header (32 Bytes, Little-Endian)

All multi-byte integers and PCM16 samples are encoded in **little-endian** byte order. The 32-byte header layout is unchanged across audio and pairing control packets so the 48 kHz audio hot path remains zero-allocation and fixed-offset.

| Offset | Size | Field               | Type     | Description |
|--------|------|---------------------|----------|-------------|
| `0`    | 4    | `magic`             | `[u8; 4]`| ASCII `"DTMM"` (`0x44 0x54 0x4D 0x4D`) |
| `4`    | 1    | `version`           | `u8`     | Protocol version (`1`) |
| `5`    | 1    | `packet_type`       | `u8`     | See Packet Type table below |
| `6`    | 1    | `flags`             | `u8`     | Bit `0` (`0x01`): `FLAG_MUTED` (sender mic muted). Bits `1..7`: reserved (`0`) |
| `7`    | 1    | `channels`          | `u8`     | Channel count (`1` = mono default; `1..=2` allowed in v1) |
| `8`    | 4    | `session_id`        | `u32` LE | Mac-authorized session ID stamped on `Audio`, `Heartbeat`, `ControlAck`, and `Disconnect` |
| `12`   | 4    | `seq`               | `u32` LE | Monotonically increasing sequence number for `Audio` packets (wraps at `u32::MAX`) |
| `16`   | 8    | `timestamp_samples` | `u64` LE | Cumulative sample frame offset from start of session at `sample_rate` |
| `24`   | 4    | `sample_rate`       | `u32` LE | Sample rate in Hz (`48000` default; valid `8000..=192000`) |
| `28`   | 2    | `frame_samples`     | `u16` LE | Samples per channel in payload (`480` for 10 ms @ 48 kHz; `0` for all non-Audio packets) |
| `30`   | 2    | `reserved`          | `u16` LE | Reserved for future use (`0`) |
| `32`   | `N`  | `payload`           | `[u8; N]`| `Audio`: `frame_samples * channels * 2` bytes of PCM16LE. `Heartbeat`/`ControlAck`/`Disconnect`: `0` bytes. Pairing packets: see Section 4 |

### Packet Types

| Value | Name              | Direction        | Payload Size | Description |
|-------|-------------------|------------------|--------------|-------------|
| `1`   | `Audio`           | Android → Mac    | `2 * N`      | PCM16LE audio frame (requires authorized session) |
| `2`   | `Heartbeat`       | Android → Mac    | `0`          | Keepalive (requires authorized session) |
| `3`   | `ControlAck`      | Mac → Android    | `0`          | Receiver liveness acknowledgement to `Heartbeat` (echoes `session_id`) |
| `4`   | `Disconnect`      | Android ↔ Mac    | `0`          | Bidirectional graceful session teardown (must match active `session_id`) |
| `5`   | `PairRequest`     | Android → Mac    | `33..=97`    | First-time pairing or trusted-token fast reconnect request |
| `6`   | `PairPinRequired` | Mac → Android    | `17`         | Untrusted client must enter the 4-digit PIN displayed on Mac |
| `7`   | `PairPinSubmit`   | Android → Mac    | `20`         | Client submits the 4-digit ASCII PIN code |
| `8`   | `PairPinInvalid`  | Mac → Android    | `17`         | Submitted PIN was wrong; includes remaining attempts |
| `9`   | `PairApproved`    | Mac → Android    | `52`         | Grants `mac_id`, persisted `auth_token`, and `authorized_session_id` |
| `10`  | `PairRejected`    | Mac → Android    | `17`         | Pairing cancelled, timed out, locked out, or trust revoked |

## 3. Discovery (mDNS / Bonjour)

- macOS receiver binds a UDP socket (configurable port or `0` for OS-assigned ephemeral port) and publishes a Bonjour service:
  - **Service Type:** `_droidtomac._udp.`
  - **Domain:** `local.`
  - **Port:** Actual UDP port returned by `droidtomac_get_bound_port()`.
  - **TXT Records:**
    - `v=1` — Protocol version
    - `id=<mac_id_hex>` — 32-character lowercase hex Mac UUID (persisted on macOS and passed via `droidtomac_set_mac_id`). Allows Android to reliably match discovered Macs against saved trusted Mac entries even if the Mac's LAN IP, ephemeral UDP port, or display name changes!
    - `sr=48000` — Preferred sample rate (Hz)
    - `ch=1` — Preferred channel count
    - `frame=480` — Preferred frame size (samples per channel)
    - `proto=pcm16le` — Sample encoding
    - `name=<Mac Display Name>` — Human-readable receiver name for Android multi-Mac picker
- Android discovers `_droidtomac._udp.` via `NsdManager`, resolves host IP + port + `id` TXT record, looks up any saved `auth_token` for `mac_id`, and initiates the pairing handshake before streaming audio.

## 4. Pairing Packet Payloads (Starting at Byte Offset 32)

All pairing packets have `frame_samples = 0` in the 32-byte header.

### `PairRequest` (`packet_type = 5`, 33..=97 bytes)
| Payload Offset | Size | Field | Type | Description |
|----------------|------|-------|------|-------------|
| `0`  | 16 | `client_id`   | `[u8; 16]` | Stable random 128-bit UUID per Android install (must be non-zero) |
| `16` | 16 | `auth_token`  | `[u8; 16]` | All-zero `[0; 16]` on first connect, or Mac-issued 16-byte secret token on trusted reconnect |
| `32` | 1  | `name_len`    | `u8`       | UTF-8 byte length of `device_name` (`0..=64`) |
| `33` | `name_len` | `device_name` | UTF-8 bytes | Human-readable phone name (e.g. `"Galaxy S26 Ultra"`), truncated safely at UTF-8 char boundary |

### `PairPinRequired` (`packet_type = 6`, 17 bytes)
| Payload Offset | Size | Field | Type | Description |
|----------------|------|-------|------|-------------|
| `0`  | 16 | `client_id`          | `[u8; 16]` | Echoed client UUID |
| `16` | 1  | `remaining_attempts` | `u8`       | Remaining PIN verification attempts (initially `5`) |

### `PairPinSubmit` (`packet_type = 7`, 20 bytes)
| Payload Offset | Size | Field | Type | Description |
|----------------|------|-------|------|-------------|
| `0`  | 16 | `client_id` | `[u8; 16]` | Client UUID |
| `16` | 4  | `pin`       | `[u8; 4]`  | 4 ASCII digits (`'0'..='9'`, e.g. `b"4829"`) |

### `PairPinInvalid` (`packet_type = 8`, 17 bytes)
| Payload Offset | Size | Field | Type | Description |
|----------------|------|-------|------|-------------|
| `0`  | 16 | `client_id`          | `[u8; 16]` | Echoed client UUID |
| `16` | 1  | `remaining_attempts` | `u8`       | Remaining attempts (`1..=4`; when `0`, Mac sends `PairRejected(TooManyAttempts)` instead) |

### `PairApproved` (`packet_type = 9`, 52 bytes)
| Payload Offset | Size | Field | Type | Description |
|----------------|------|-------|------|-------------|
| `0`  | 16 | `client_id`             | `[u8; 16]` | Echoed client UUID |
| `16` | 16 | `mac_id`                | `[u8; 16]` | Stable random 128-bit UUID of the Mac receiver |
| `32` | 16 | `auth_token`            | `[u8; 16]` | Cryptographically random 16-byte secret token for Android to persist for future fast reconnects |
| `48` | 4  | `authorized_session_id` | `u32` LE   | Non-zero session ID the Android sender MUST stamp on `Audio`, `Heartbeat`, and `Disconnect` packets |

### `PairRejected` (`packet_type = 10`, 17 bytes)
| Payload Offset | Size | Field | Type | Description |
|----------------|------|-------|------|-------------|
| `0`  | 16 | `client_id` | `[u8; 16]` | Echoed client UUID |
| `16` | 1  | `reason`    | `u8`       | `1 = cancelled_by_mac`, `2 = timeout`, `3 = revoked`, `4 = too_many_attempts` |

## 5. Pairing Handshake & Security Gate Lifecycle

1. **First-Time 4-Digit PIN Pairing (AirPlay Style):**
   - Android calls `start_pairing(..., saved_token = [0; 16])` and sends `PairRequest` (retransmitting every ~600 ms up to 30 s while waiting).
   - Mac sees an untrusted `client_id` (or zero/wrong `auth_token`), generates a fresh cryptographically random 4-digit PIN (`0000`–`9999`, valid for **60 seconds**, max **5 attempts**), displays the PIN in the macOS UI, and immediately replies `PairPinRequired(client_id, 5)`.
   - User reads the 4-digit PIN on the Mac screen and enters it on Android, sending `PairPinSubmit(client_id, pin)`.
   - Mac verifies `pin` in **constant time**:
     - **Match:** Mac generates a cryptographically random 16-byte `auth_token` and non-zero `authorized_session_id`, adds `(client_id, auth_token, device_name)` to trusted devices, queues a newly-trusted notification for macOS UI persistence, clears the pending PIN, and replies `PairApproved`.
     - **Mismatch:** Mac decrements `remaining_attempts`. If `> 0`, replies `PairPinInvalid(client_id, remaining_attempts)`. If `0`, clears the pending PIN and replies `PairRejected(TooManyAttempts)`.
   - If the Mac user clicks Cancel, Mac clears the pending PIN and replies `PairRejected(CancelledByMac)`. If 60 seconds elapse without success, Mac clears the pending PIN and replies `PairRejected(Timeout)`.

2. **Trusted Fast Reconnect (Zero PIN Prompt):**
   - On subsequent connections, Android sends `PairRequest` with its persisted `(client_id, auth_token)`.
   - Mac looks up `client_id` and verifies `auth_token` (non-zero) in **constant time**.
   - On match, Mac authorizes a fresh non-zero `authorized_session_id` and immediately replies `PairApproved` (< 1 ms, no PIN popup).

3. **Strict Audio & Control Authorization Gate:**
   - Every incoming `Audio`, `Heartbeat`, and `Disconnect` packet is checked against the active authorized session:
     - An active authorized session MUST exist,
     - `source_addr.ip() == authorized_ip`, AND
     - `header.session_id == authorized_session_id`.
   - Any packet failing this gate is **immediately dropped** before touching the jitter buffer or CoreAudio, and `rejected_untrusted_packets` is incremented.

4. **Mute, Heartbeat, Timeout, Disconnect & Revocation:**
   - **Mute:** When muted on Android, the sender continues sending zeroed `Audio` packets with `FLAG_MUTED` (or periodic `Heartbeat` packets) so the session stays alive.
   - **Bidirectional Heartbeat & Liveness:** Android sends periodic `Heartbeat` packets (~500 ms) while streaming, and Mac immediately replies with `ControlAck` (matching `session_id`) on the same UDP socket (zero heap allocations).
     - **Mac side:** If no authorized packet arrives for **2.5 seconds** once streaming has started, Mac clears the active session, transitions to `Listening`, and fades audio output smoothly to silence.
     - **Android side:** Android tracks the last received `ControlAck` timestamp (seeded on `PairApproved`). If no `ControlAck` arrives for **4.0 seconds**, Android enters `Reconnecting` (pausing audio frames while continuing lightweight `Heartbeat` + trusted `PairRequest` probes every 1 s so brief Wi-Fi drops or Mac inactivity resets auto-recover seamlessly). If still unreachable at **20.0 seconds** total silence, Android cleanly stops streaming with `Mac disconnected`.
   - **Bidirectional Graceful Disconnect:**
     - **Android → Mac:** Android sends `Disconnect` (twice for UDP reliability). Mac honors it only from the authorized peer + `session_id`, transitioning immediately to `Listening`.
     - **Mac → Android:** When the Mac receiver stops cleanly (Stop Listening or app quit), Mac sends best-effort `Disconnect` packets (3 quick UDP packets carrying the active `session_id`) to the active Android client before closing the socket. Android drains control packets non-blockingly (~100 ms cadence during audio + on heartbeat) and stops cleanly within < 200 ms.
   - **Mid-Stream Revocation:** Removing a trusted device on Mac immediately invalidates its active session (if streaming), sends `PairRejected(Revoked)` to Android, and fades audio to silence. Android detects `PairRejected(Revoked)` on heartbeat/poll and disconnects cleanly.
