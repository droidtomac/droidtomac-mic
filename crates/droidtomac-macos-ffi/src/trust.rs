//! Trust store, 4-digit PIN pairing challenge manager, and OS CSPRNG utilities
//! for the macOS DroidToMac Mic receiver.

use droidtomac_protocol::{
    constant_time_eq, encode_pair_approved, encode_pair_pin_invalid, encode_pair_pin_required,
    encode_pair_rejected, truncate_utf8_name, PairPinSubmitPayload, PairRejectReason,
    PairRequestPayload, MAX_PACKET_SIZE, PAIR_DEFAULT_MAX_ATTEMPTS, PAIR_ID_LEN, PAIR_PIN_LEN,
    PAIR_PIN_TTL_SECS, PAIR_TOKEN_LEN,
};
use std::collections::{HashMap, VecDeque};
use std::fs::File;
use std::io::Read;
use std::net::{IpAddr, SocketAddr, UdpSocket};
use std::time::{Duration, Instant};

/// Validity duration of a generated 4-digit pairing PIN.
pub const PAIR_PIN_TTL: Duration = Duration::from_secs(PAIR_PIN_TTL_SECS);

/// Fill `buf` with cryptographically strong random bytes from `/dev/urandom`.
fn fill_os_random(buf: &mut [u8]) -> std::io::Result<()> {
    let mut f = File::open("/dev/urandom")?;
    f.read_exact(buf)
}

/// Generate a cryptographically random non-zero 16-byte identifier or secret token.
pub fn generate_nonzero_secret16() -> [u8; PAIR_ID_LEN] {
    let mut buf = [0u8; PAIR_ID_LEN];
    loop {
        if fill_os_random(&mut buf).is_ok() && buf != [0u8; PAIR_ID_LEN] {
            return buf;
        }
    }
}

/// Generate a cryptographically random non-zero 32-bit session ID.
pub fn generate_nonzero_session_id() -> u32 {
    let mut buf = [0u8; 4];
    loop {
        if fill_os_random(&mut buf).is_ok() {
            let id = u32::from_le_bytes(buf);
            if id != 0 {
                return id;
            }
        }
    }
}

/// Generate a uniformly distributed 4-digit ASCII PIN (`"0000"`..=`"9999"`) using
/// rejection sampling over OS randomness (zero modulo bias).
pub fn generate_random_pin() -> [u8; PAIR_PIN_LEN] {
    // Largest multiple of 10_000 fitting in u32: 429_496 * 10_000 = 4_294_960_000.
    const LIMIT: u32 = (u32::MAX / 10_000) * 10_000;
    let mut buf = [0u8; 4];
    let num = loop {
        if fill_os_random(&mut buf).is_ok() {
            let v = u32::from_le_bytes(buf);
            if v < LIMIT {
                break v % 10_000;
            }
        }
    };
    let d0 = ((num / 1000) % 10) as u8;
    let d1 = ((num / 100) % 10) as u8;
    let d2 = ((num / 10) % 10) as u8;
    let d3 = (num % 10) as u8;
    [b'0' + d0, b'0' + d1, b'0' + d2, b'0' + d3]
}

/// Stored record of a trusted Android sender device.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TrustedDeviceRecord {
    pub client_id: [u8; PAIR_ID_LEN],
    pub auth_token: [u8; PAIR_TOKEN_LEN],
    pub device_name: String,
}

/// Active pending 4-digit PIN pairing challenge awaiting user PIN entry on Android.
#[derive(Debug, Clone)]
pub struct PendingPairPin {
    pub client_id: [u8; PAIR_ID_LEN],
    pub device_name: String,
    pub peer_addr: SocketAddr,
    pub pin_code: [u8; PAIR_PIN_LEN],
    pub remaining_attempts: u8,
    pub expires_at: Instant,
}

/// Snapshot returned across FFI to display the active PIN on macOS.
#[derive(Debug, Clone)]
pub struct PendingPairPinSnapshot {
    pub client_id: [u8; PAIR_ID_LEN],
    pub device_name: String,
    pub peer_addr: String,
    pub pin_code: [u8; PAIR_PIN_LEN],
    pub remaining_attempts: u8,
    pub expires_in_secs: u32,
}

/// Currently authorized streaming session bound to a single peer IP and session ID.
#[derive(Debug, Clone)]
pub struct ActiveAuthorizedSession {
    pub client_id: [u8; PAIR_ID_LEN],
    pub device_name: String,
    pub peer_ip: IpAddr,
    pub peer_addr: SocketAddr,
    pub session_id: u32,
    pub authorized_at: Instant,
}

/// Result of handling an incoming `PairRequest` packet.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PairRequestOutcome {
    /// Trusted device authenticated via saved token; `PairApproved` sent.
    Approved {
        device_name: String,
        session_id: u32,
        reused_existing: bool,
    },
    /// Untrusted device (or wrong/zero token); `PairPinRequired` sent.
    PinRequired,
}

/// Result of handling an incoming `PairPinSubmit` packet.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PairSubmitOutcome {
    /// PIN matched! Device added to trusted store, session authorized, `PairApproved` sent.
    Approved {
        device_name: String,
        session_id: u32,
    },
    /// PIN wrong; `PairPinInvalid` sent with remaining attempts.
    Invalid { remaining_attempts: u8 },
    /// Attempts exhausted; `PairRejected(TooManyAttempts)` sent.
    TooManyAttempts,
    /// No matching pending challenge (ignored or timed out).
    Ignored,
}

/// Shared trust, pending PIN, and active authorization state.
pub struct TrustState {
    mac_id: [u8; PAIR_ID_LEN],
    trusted_devices: HashMap<[u8; PAIR_ID_LEN], TrustedDeviceRecord>,
    pending_pair_pin: Option<PendingPairPin>,
    newly_trusted_queue: VecDeque<TrustedDeviceRecord>,
    active_session: Option<ActiveAuthorizedSession>,
    tx_socket: Option<UdpSocket>,
    session_epoch: u64,
}

impl Default for TrustState {
    fn default() -> Self {
        Self::new()
    }
}

impl TrustState {
    pub fn new() -> Self {
        Self {
            mac_id: generate_nonzero_secret16(),
            trusted_devices: HashMap::new(),
            pending_pair_pin: None,
            newly_trusted_queue: VecDeque::new(),
            active_session: None,
            tx_socket: None,
            session_epoch: 0,
        }
    }

    pub fn mac_id(&self) -> [u8; PAIR_ID_LEN] {
        self.mac_id
    }

    pub fn set_mac_id(&mut self, mac_id: [u8; PAIR_ID_LEN]) {
        self.mac_id = mac_id;
    }

    pub fn set_tx_socket(&mut self, socket: Option<UdpSocket>) {
        self.tx_socket = socket;
    }

    pub fn session_epoch(&self) -> u64 {
        self.session_epoch
    }

    /// Clear runtime pairing challenge and active session (preserves `mac_id` and `trusted_devices`).
    pub fn clear_runtime_sessions(&mut self) {
        self.pending_pair_pin = None;
        self.active_session = None;
        self.session_epoch = self.session_epoch.wrapping_add(1);
    }

    /// Preload or update a trusted device entry (typically loaded from `UserDefaults` at startup).
    pub fn add_trusted_device(
        &mut self,
        client_id: [u8; PAIR_ID_LEN],
        auth_token: [u8; PAIR_TOKEN_LEN],
        device_name: String,
    ) {
        let name = truncate_utf8_name(device_name.trim()).to_string();
        self.trusted_devices.insert(
            client_id,
            TrustedDeviceRecord {
                client_id,
                auth_token,
                device_name: name,
            },
        );
    }

    /// Revoke trust for `client_id`.
    ///
    /// If that device is currently streaming, immediately clears its authorized session,
    /// sends `PairRejected(Revoked)` twice, and returns `true` so the engine transitions
    /// telemetry back to `Listening` and fades audio to silence.
    pub fn remove_trusted_device(&mut self, client_id: [u8; PAIR_ID_LEN]) -> bool {
        self.trusted_devices.remove(&client_id);
        self.newly_trusted_queue
            .retain(|d| d.client_id != client_id);

        if let Some(pending) = self.pending_pair_pin.as_ref() {
            if pending.client_id == client_id {
                let peer_addr = pending.peer_addr;
                self.pending_pair_pin = None;
                self.send_pair_rejected(peer_addr, client_id, PairRejectReason::Revoked, 1);
            }
        }

        if let Some(active) = self.active_session.as_ref() {
            if active.client_id == client_id {
                let peer_addr = active.peer_addr;
                self.active_session = None;
                self.session_epoch = self.session_epoch.wrapping_add(1);
                // Transmit twice for UDP reliability so Android exits cleanly mid-stream
                self.send_pair_rejected(peer_addr, client_id, PairRejectReason::Revoked, 2);
                return true;
            }
        }
        false
    }

    /// Expire any pending PIN challenge whose 60-second TTL has elapsed.
    pub fn expire_pending_if_needed(&mut self, now: Instant) {
        let expired = self
            .pending_pair_pin
            .as_ref()
            .is_some_and(|p| now >= p.expires_at);
        if expired {
            if let Some(p) = self.pending_pair_pin.take() {
                self.send_pair_rejected(p.peer_addr, p.client_id, PairRejectReason::Timeout, 1);
            }
        }
    }

    /// Return a snapshot of the active pending 4-digit PIN challenge, if any.
    pub fn get_pending_pair_pin(&mut self, now: Instant) -> Option<PendingPairPinSnapshot> {
        self.expire_pending_if_needed(now);
        let p = self.pending_pair_pin.as_ref()?;
        let remaining = p.expires_at.saturating_duration_since(now);
        let secs = remaining.as_secs().min(u64::from(u32::MAX)) as u32;
        Some(PendingPairPinSnapshot {
            client_id: p.client_id,
            device_name: p.device_name.clone(),
            peer_addr: p.peer_addr.to_string(),
            pin_code: p.pin_code,
            remaining_attempts: p.remaining_attempts,
            expires_in_secs: secs,
        })
    }

    /// Cancel an active pending PIN request from the macOS UI.
    ///
    /// If `target_client_id` is `Some(id)`, cancels only if it matches the active challenge.
    /// If `None`, cancels whichever challenge is currently active.
    pub fn cancel_pair_request(&mut self, target_client_id: Option<[u8; PAIR_ID_LEN]>) {
        let should_cancel = match (self.pending_pair_pin.as_ref(), target_client_id) {
            (Some(p), Some(id)) => p.client_id == id,
            (Some(_), None) => true,
            (None, _) => false,
        };
        if should_cancel {
            if let Some(p) = self.pending_pair_pin.take() {
                self.send_pair_rejected(
                    p.peer_addr,
                    p.client_id,
                    PairRejectReason::CancelledByMac,
                    2,
                );
            }
        }
    }

    /// Pop the next newly PIN-paired trusted device so macOS UI can persist it.
    pub fn pop_newly_trusted_device(&mut self) -> Option<TrustedDeviceRecord> {
        self.newly_trusted_queue.pop_front()
    }

    /// Process an incoming `PairRequest` packet from `src_addr`.
    pub fn handle_pair_request(
        &mut self,
        req: PairRequestPayload<'_>,
        src_addr: SocketAddr,
        now: Instant,
    ) -> PairRequestOutcome {
        self.expire_pending_if_needed(now);

        // Ignore invalid all-zero client IDs
        if req.client_id == [0u8; PAIR_ID_LEN] {
            return PairRequestOutcome::PinRequired;
        }

        let clean_name = truncate_utf8_name(req.device_name.trim()).to_string();

        // Check trusted device match with constant-time non-zero token comparison
        let is_trusted_match = req.auth_token != [0u8; PAIR_TOKEN_LEN]
            && self
                .trusted_devices
                .get(&req.client_id)
                .is_some_and(|entry| constant_time_eq(&entry.auth_token, &req.auth_token));

        if is_trusted_match {
            let (auth_token, resolved_name) = {
                let entry = self
                    .trusted_devices
                    .get_mut(&req.client_id)
                    .expect("checked present");
                if !clean_name.is_empty() {
                    entry.device_name = clean_name;
                }
                (entry.auth_token, entry.device_name.clone())
            };

            // Clear any stale pending PIN for this same client
            if self
                .pending_pair_pin
                .as_ref()
                .is_some_and(|p| p.client_id == req.client_id)
            {
                self.pending_pair_pin = None;
            }

            // Idempotent handling if Android retransmitted PairRequest from the exact same socket
            if let Some(active) = self.active_session.as_mut() {
                if active.client_id == req.client_id && active.peer_addr == src_addr {
                    active.device_name = resolved_name.clone();
                    let session_id = active.session_id;
                    self.send_pair_approved(src_addr, req.client_id, auth_token, session_id);
                    return PairRequestOutcome::Approved {
                        device_name: resolved_name,
                        session_id,
                        reused_existing: true,
                    };
                }
            }

            let session_id = generate_nonzero_session_id();
            self.active_session = Some(ActiveAuthorizedSession {
                client_id: req.client_id,
                device_name: resolved_name.clone(),
                peer_ip: src_addr.ip(),
                peer_addr: src_addr,
                session_id,
                authorized_at: now,
            });
            self.session_epoch = self.session_epoch.wrapping_add(1);
            self.send_pair_approved(src_addr, req.client_id, auth_token, session_id);
            return PairRequestOutcome::Approved {
                device_name: resolved_name,
                session_id,
                reused_existing: false,
            };
        }

        // Untrusted device or missing/wrong token -> 4-digit PIN challenge
        // If the same client_id already has an active pending PIN, keep the same PIN code
        // so UDP retransmits don't rotate the digits while the user is typing!
        if let Some(existing) = self.pending_pair_pin.as_mut() {
            if existing.client_id == req.client_id {
                existing.peer_addr = src_addr;
                if !clean_name.is_empty() {
                    existing.device_name = clean_name;
                }
                let rem = existing.remaining_attempts;
                self.send_pair_pin_required(src_addr, req.client_id, rem);
                return PairRequestOutcome::PinRequired;
            } else {
                // Another client requested pairing while a previous challenge was pending:
                // cleanly cancel the older challenge so at most one pending PIN exists.
                let old_client = existing.client_id;
                let old_peer = existing.peer_addr;
                self.pending_pair_pin = None;
                self.send_pair_rejected(old_peer, old_client, PairRejectReason::CancelledByMac, 1);
            }
        }

        let pin_code = generate_random_pin();
        let display_name = if clean_name.is_empty() {
            "Android Device".to_string()
        } else {
            clean_name
        };
        self.pending_pair_pin = Some(PendingPairPin {
            client_id: req.client_id,
            device_name: display_name,
            peer_addr: src_addr,
            pin_code,
            remaining_attempts: PAIR_DEFAULT_MAX_ATTEMPTS,
            expires_at: now + PAIR_PIN_TTL,
        });
        self.send_pair_pin_required(src_addr, req.client_id, PAIR_DEFAULT_MAX_ATTEMPTS);
        PairRequestOutcome::PinRequired
    }

    /// Process an incoming `PairPinSubmit` packet from `src_addr`.
    pub fn handle_pair_pin_submit(
        &mut self,
        submit: PairPinSubmitPayload,
        src_addr: SocketAddr,
        now: Instant,
    ) -> PairSubmitOutcome {
        self.expire_pending_if_needed(now);

        let matches_pending = self
            .pending_pair_pin
            .as_ref()
            .is_some_and(|p| p.client_id == submit.client_id && p.peer_addr == src_addr);

        if !matches_pending {
            return PairSubmitOutcome::Ignored;
        }

        let pin_matches = {
            let pending = self.pending_pair_pin.as_ref().expect("checked present");
            constant_time_eq(&submit.pin, &pending.pin_code)
        };

        if pin_matches {
            let pending = self.pending_pair_pin.take().expect("checked present");
            let auth_token = generate_nonzero_secret16();
            let session_id = generate_nonzero_session_id();
            let record = TrustedDeviceRecord {
                client_id: pending.client_id,
                auth_token,
                device_name: pending.device_name.clone(),
            };
            self.trusted_devices
                .insert(pending.client_id, record.clone());
            self.newly_trusted_queue.push_back(record);
            self.active_session = Some(ActiveAuthorizedSession {
                client_id: pending.client_id,
                device_name: pending.device_name.clone(),
                peer_ip: src_addr.ip(),
                peer_addr: src_addr,
                session_id,
                authorized_at: now,
            });
            self.session_epoch = self.session_epoch.wrapping_add(1);
            self.send_pair_approved(src_addr, pending.client_id, auth_token, session_id);
            return PairSubmitOutcome::Approved {
                device_name: pending.device_name,
                session_id,
            };
        }

        // Wrong PIN
        let remaining = {
            let pending = self.pending_pair_pin.as_mut().expect("checked present");
            pending.remaining_attempts = pending.remaining_attempts.saturating_sub(1);
            pending.remaining_attempts
        };

        if remaining > 0 {
            self.send_pair_pin_invalid(src_addr, submit.client_id, remaining);
            PairSubmitOutcome::Invalid {
                remaining_attempts: remaining,
            }
        } else {
            self.pending_pair_pin = None;
            self.send_pair_rejected(
                src_addr,
                submit.client_id,
                PairRejectReason::TooManyAttempts,
                2,
            );
            PairSubmitOutcome::TooManyAttempts
        }
    }

    /// Zero-allocation authorization gate for every incoming `Audio` / `Heartbeat` packet.
    #[inline]
    pub fn is_authorized(&self, peer_ip: IpAddr, session_id: u32) -> bool {
        if session_id == 0 {
            return false;
        }
        self.active_session
            .as_ref()
            .is_some_and(|s| s.peer_ip == peer_ip && s.session_id == session_id)
    }

    /// Return the currently authorized device's friendly name if `(peer_ip, session_id)` matches.
    pub fn authorized_device_name(&self, peer_ip: IpAddr, session_id: u32) -> Option<String> {
        self.active_session
            .as_ref()
            .filter(|s| s.peer_ip == peer_ip && s.session_id == session_id)
            .map(|s| s.device_name.clone())
    }

    /// Return the currently authorized session's `(peer_addr, session_id)`, if any.
    pub fn active_session_endpoint(&self) -> Option<(SocketAddr, u32)> {
        self.active_session
            .as_ref()
            .filter(|s| s.session_id != 0)
            .map(|s| (s.peer_addr, s.session_id))
    }

    /// Clear `active_session` only if `(peer_ip, session_id)` matches (for authorized Disconnect).
    pub fn clear_active_session_if_matches(&mut self, peer_ip: IpAddr, session_id: u32) -> bool {
        if self.is_authorized(peer_ip, session_id) {
            self.active_session = None;
            self.session_epoch = self.session_epoch.wrapping_add(1);
            true
        } else {
            false
        }
    }

    /// Clear `active_session` if its epoch matches `expected_epoch` (used on inactivity timeout).
    pub fn clear_active_session_if_epoch(&mut self, expected_epoch: u64) {
        if self.session_epoch == expected_epoch && self.active_session.is_some() {
            self.active_session = None;
            self.session_epoch = self.session_epoch.wrapping_add(1);
        }
    }

    /// Expire an authorized session that never sent a single Audio/Heartbeat within `grace`.
    pub fn expire_unstarted_session(&mut self, now: Instant, grace: Duration) -> bool {
        let expired = self
            .active_session
            .as_ref()
            .is_some_and(|s| now.saturating_duration_since(s.authorized_at) >= grace);
        if expired {
            self.active_session = None;
            self.session_epoch = self.session_epoch.wrapping_add(1);
            true
        } else {
            false
        }
    }

    fn send_pair_pin_required(
        &self,
        dst: SocketAddr,
        client_id: [u8; PAIR_ID_LEN],
        remaining_attempts: u8,
    ) {
        let Some(sock) = self.tx_socket.as_ref() else {
            return;
        };
        let mut buf = [0u8; MAX_PACKET_SIZE];
        if let Ok(n) = encode_pair_pin_required(&client_id, remaining_attempts, &mut buf) {
            let _ = sock.send_to(&buf[..n], dst);
        }
    }

    fn send_pair_pin_invalid(
        &self,
        dst: SocketAddr,
        client_id: [u8; PAIR_ID_LEN],
        remaining_attempts: u8,
    ) {
        let Some(sock) = self.tx_socket.as_ref() else {
            return;
        };
        let mut buf = [0u8; MAX_PACKET_SIZE];
        if let Ok(n) = encode_pair_pin_invalid(&client_id, remaining_attempts, &mut buf) {
            let _ = sock.send_to(&buf[..n], dst);
        }
    }

    fn send_pair_approved(
        &self,
        dst: SocketAddr,
        client_id: [u8; PAIR_ID_LEN],
        auth_token: [u8; PAIR_TOKEN_LEN],
        session_id: u32,
    ) {
        let Some(sock) = self.tx_socket.as_ref() else {
            return;
        };
        let mut buf = [0u8; MAX_PACKET_SIZE];
        if let Ok(n) =
            encode_pair_approved(&client_id, &self.mac_id, &auth_token, session_id, &mut buf)
        {
            let _ = sock.send_to(&buf[..n], dst);
        }
    }

    fn send_pair_rejected(
        &self,
        dst: SocketAddr,
        client_id: [u8; PAIR_ID_LEN],
        reason: PairRejectReason,
        repeats: usize,
    ) {
        let Some(sock) = self.tx_socket.as_ref() else {
            return;
        };
        let mut buf = [0u8; MAX_PACKET_SIZE];
        if let Ok(n) = encode_pair_rejected(&client_id, reason, &mut buf) {
            for _ in 0..repeats {
                let _ = sock.send_to(&buf[..n], dst);
            }
        }
    }
}
