//! Zero-GC-friendly UDP audio sender engine for Android with 4-digit PIN
//! pairing and trusted fast-reconnect handshake support.
//!
//! Pure Rust implementation so the full pairing state machine, framing,
//! metering, mute, heartbeat, revocation, and UDP loopback path is unit-tested
//! via `cargo test` without a JVM.

use droidtomac_core::AtomicLevelMeter;
use droidtomac_protocol::{
    decode_packet, encode_audio_pcm16, encode_control, encode_pair_pin_submit, encode_pair_request,
    hex_encode_16, parse_pin_code, truncate_utf8_name, PacketHeader, PacketType,
    PairApprovedPayload, PairPinInvalidPayload, PairPinRequiredPayload, PairRejectReason,
    PairRejectedPayload, DEFAULT_CHANNELS, DEFAULT_SAMPLE_RATE, HEADER_SIZE, MAX_PACKET_SIZE,
    MAX_PCM16_SAMPLES, MAX_SAMPLE_RATE, MIN_SAMPLE_RATE, PAIR_ID_LEN, PAIR_TOKEN_LEN,
};
use std::io::ErrorKind;
use std::net::{SocketAddr, ToSocketAddrs, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use thiserror::Error;

/// Error codes returned across JNI.
pub const ERR_INVALID_HANDLE: i32 = -1;
pub const ERR_INVALID_ARG: i32 = -2;
pub const ERR_NOT_CONNECTED: i32 = -3;
pub const ERR_NETWORK: i32 = -4;
pub const ERR_INTERNAL: i32 = -5;
pub const ERR_REVOKED: i32 = -6;
pub const ERR_PEER_DISCONNECTED: i32 = -7;

/// Heartbeat liveness status codes returned by `nativeSendHeartbeat`.
pub const HEARTBEAT_STATUS_CONNECTED: i32 = 0;
pub const HEARTBEAT_STATUS_RECONNECTING: i32 = 1;

/// Pairing poll status codes returned by `nativePollPairing`.
pub const PAIR_STATUS_WAITING: i32 = 0;
pub const PAIR_STATUS_PIN_REQUIRED: i32 = 1;
pub const PAIR_STATUS_APPROVED: i32 = 2;
pub const PAIR_STATUS_PIN_INVALID: i32 = 3;
pub const PAIR_STATUS_REJECTED_CANCELLED: i32 = 4;
pub const PAIR_STATUS_REJECTED_TOO_MANY_ATTEMPTS: i32 = 5;
pub const PAIR_STATUS_TIMED_OUT: i32 = 6;
pub const PAIR_STATUS_REVOKED: i32 = 7;
pub const PAIR_STATUS_PEER_DISCONNECTED: i32 = 8;

/// Default peer ACK silence duration before transitioning into `Reconnecting`.
pub const DEFAULT_PEER_RECONNECT_THRESHOLD: Duration = Duration::from_secs(4);

/// Default total peer ACK silence duration before cleanly stopping with `PeerDisconnected`.
pub const DEFAULT_PEER_DISCONNECT_TIMEOUT: Duration = Duration::from_secs(20);

/// Interval between trusted `PairRequest` probes while in `Reconnecting` state.
const RECONNECT_PAIR_REQUEST_INTERVAL: Duration = Duration::from_secs(1);

/// Minimum interval between opportunistic control-packet drains inside `send_pcm16`.
const CONTROL_DRAIN_INTERVAL: Duration = Duration::from_millis(100);

/// Retransmission interval for `PairRequest` while awaiting Mac response.
const PAIR_REQUEST_RETX_INTERVAL: Duration = Duration::from_millis(600);

/// Overall timeout waiting for Mac response to `PairRequest`.
const PAIR_REQUEST_TIMEOUT: Duration = Duration::from_secs(30);

/// Client-side safety timeout while user enters the 4-digit PIN (Mac expires at 60s).
const PAIR_PIN_WAIT_TIMEOUT: Duration = Duration::from_secs(65);

/// Fixed scratch chunk size (in PCM16 samples) for zero-allocation JNI reads.
pub const JNI_SCRATCH_LEN: usize = 4096;

/// Number of floats populated by `nativeGetStats`.
pub const STATS_ARRAY_LEN: usize = 5;

static SESSION_COUNTER: AtomicU32 = AtomicU32::new(1);

#[derive(Debug, Error)]
pub enum SenderError {
    #[error("invalid argument: {0}")]
    InvalidArg(&'static str),

    #[error("sender is not connected or pairing not yet approved")]
    NotConnected,

    #[error("network error: {0}")]
    Network(String),

    #[error("device trust was revoked by Mac")]
    Revoked,

    #[error("Mac receiver disconnected or stopped responding")]
    PeerDisconnected,
}

impl SenderError {
    pub fn code(&self) -> i32 {
        match self {
            Self::InvalidArg(_) => ERR_INVALID_ARG,
            Self::NotConnected => ERR_NOT_CONNECTED,
            Self::Network(_) => ERR_NETWORK,
            Self::Revoked => ERR_REVOKED,
            Self::PeerDisconnected => ERR_PEER_DISCONNECTED,
        }
    }
}

/// Peer liveness state returned by [`AndroidSenderEngine::send_heartbeat`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HeartbeatStatus {
    /// Mac peer is actively acknowledging heartbeats.
    Connected,
    /// No ACK received from Mac within the reconnect threshold; probing for recovery.
    Reconnecting,
}

impl HeartbeatStatus {
    pub fn status_code(self) -> i32 {
        match self {
            Self::Connected => HEARTBEAT_STATUS_CONNECTED,
            Self::Reconnecting => HEARTBEAT_STATUS_RECONNECTING,
        }
    }
}

/// Result returned by [`AndroidSenderEngine::poll_pairing`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PairPollResult {
    /// Still waiting for Mac response (`PairRequest` or `PairPinSubmit` in flight).
    Waiting,
    /// Mac generated a 4-digit PIN and requires user input on Android.
    PinRequired { remaining_attempts: u8 },
    /// Mac approved streaming; Android may now call `send_pcm16` and persist `(mac_id, auth_token)`.
    Approved {
        mac_id: [u8; PAIR_ID_LEN],
        auth_token: [u8; PAIR_TOKEN_LEN],
    },
    /// User submitted an incorrect PIN; retries still remain.
    PinInvalid { remaining_attempts: u8 },
    /// Mac user cancelled the pending pairing request.
    RejectedCancelled,
    /// Client exhausted all 5 PIN attempts.
    RejectedTooManyAttempts,
    /// Pairing request or 60-second PIN timed out.
    TimedOut,
    /// Mac owner revoked trust for this device.
    Revoked,
    /// Mac receiver disconnected cleanly or stopped responding to heartbeats.
    PeerDisconnected,
}

impl PairPollResult {
    /// Map to the JNI integer status code documented in `docs/JNI_CONTRACT.md`.
    pub fn status_code(&self) -> i32 {
        match self {
            Self::Waiting => PAIR_STATUS_WAITING,
            Self::PinRequired { .. } => PAIR_STATUS_PIN_REQUIRED,
            Self::Approved { .. } => PAIR_STATUS_APPROVED,
            Self::PinInvalid { .. } => PAIR_STATUS_PIN_INVALID,
            Self::RejectedCancelled => PAIR_STATUS_REJECTED_CANCELLED,
            Self::RejectedTooManyAttempts => PAIR_STATUS_REJECTED_TOO_MANY_ATTEMPTS,
            Self::TimedOut => PAIR_STATUS_TIMED_OUT,
            Self::Revoked => PAIR_STATUS_REVOKED,
            Self::PeerDisconnected => PAIR_STATUS_PEER_DISCONNECTED,
        }
    }

    /// Optional `(outStrings[0], outStrings[1])` values to populate for JNI callers.
    pub fn output_strings(&self) -> (Option<String>, Option<String>) {
        match self {
            Self::PinRequired { remaining_attempts } | Self::PinInvalid { remaining_attempts } => {
                (Some(remaining_attempts.to_string()), None)
            }
            Self::Approved { mac_id, auth_token } => {
                (Some(hex_encode_16(mac_id)), Some(hex_encode_16(auth_token)))
            }
            _ => (None, None),
        }
    }
}

#[derive(Debug, Clone)]
enum PairingState {
    Idle,
    Requesting {
        started_at: Instant,
        last_tx_at: Instant,
    },
    PinRequired {
        remaining_attempts: u8,
        started_at: Instant,
    },
    PinSubmitting {
        started_at: Instant,
    },
    PinInvalid {
        remaining_attempts: u8,
        started_at: Instant,
    },
    Approved {
        mac_id: [u8; PAIR_ID_LEN],
        auth_token: [u8; PAIR_TOKEN_LEN],
    },
    RejectedCancelled,
    RejectedTooManyAttempts,
    TimedOut,
    Revoked,
    PeerDisconnected,
}

/// Snapshot of sender telemetry written to Android's pre-allocated `FloatArray`.
#[derive(Debug, Clone, Copy, Default)]
pub struct SenderStatsSnapshot {
    pub connected: bool,
    pub rms: f32,
    pub peak: f32,
    pub packets_sent: u64,
    pub send_errors: u64,
}

impl SenderStatsSnapshot {
    pub fn to_f32_array(self) -> [f32; STATS_ARRAY_LEN] {
        [
            if self.connected { 1.0 } else { 0.0 },
            self.rms,
            self.peak,
            self.packets_sent as f32,
            self.send_errors as f32,
        ]
    }
}

/// Lock-free atomic stats & mute flags readable from UI thread while audio thread transmits.
struct SenderAtomics {
    connected: AtomicBool,
    reconnecting: AtomicBool,
    revoked: AtomicBool,
    peer_disconnected: AtomicBool,
    muted: AtomicBool,
    meter: AtomicLevelMeter,
    packets_sent: AtomicU64,
    send_errors: AtomicU64,
}

impl SenderAtomics {
    fn new() -> Self {
        Self {
            connected: AtomicBool::new(false),
            reconnecting: AtomicBool::new(false),
            revoked: AtomicBool::new(false),
            peer_disconnected: AtomicBool::new(false),
            muted: AtomicBool::new(false),
            meter: AtomicLevelMeter::new(),
            packets_sent: AtomicU64::new(0),
            send_errors: AtomicU64::new(0),
        }
    }

    fn reset_session_counters(&self) {
        self.reconnecting.store(false, Ordering::Release);
        self.revoked.store(false, Ordering::Release);
        self.peer_disconnected.store(false, Ordering::Release);
        self.meter.reset();
        self.packets_sent.store(0, Ordering::Relaxed);
        self.send_errors.store(0, Ordering::Relaxed);
    }
}

/// Pre-allocated transmit/receive state (never allocates inside `send_pcm16` or `send_heartbeat`).
struct SenderCore {
    socket: Option<UdpSocket>,
    session_id: u32,
    seq: u32,
    timestamp_samples: u64,
    sample_rate: u32,
    frame_samples: usize,
    pending_pcm: [i16; MAX_PCM16_SAMPLES],
    pending_len: usize,
    zero_frame: [i16; MAX_PCM16_SAMPLES],
    tx_buf: [u8; MAX_PACKET_SIZE],
    rx_buf: [u8; MAX_PACKET_SIZE],
    jni_scratch: Vec<i16>,
    // Pairing context
    pairing_state: PairingState,
    client_id: [u8; PAIR_ID_LEN],
    saved_token: [u8; PAIR_TOKEN_LEN],
    device_name: String,
    // Peer liveness tracking
    last_peer_ack_at: Option<Instant>,
    last_control_drain_at: Option<Instant>,
    last_reconnect_pair_tx_at: Option<Instant>,
    reconnecting: bool,
    peer_disconnected: bool,
    peer_reconnect_threshold: Duration,
    peer_disconnect_timeout: Duration,
}

impl SenderCore {
    fn new(peer_reconnect_threshold: Duration, peer_disconnect_timeout: Duration) -> Self {
        Self {
            socket: None,
            session_id: 0,
            seq: 0,
            timestamp_samples: 0,
            sample_rate: DEFAULT_SAMPLE_RATE,
            frame_samples: frame_samples_for_rate(DEFAULT_SAMPLE_RATE),
            pending_pcm: [0; MAX_PCM16_SAMPLES],
            pending_len: 0,
            zero_frame: [0; MAX_PCM16_SAMPLES],
            tx_buf: [0; MAX_PACKET_SIZE],
            rx_buf: [0; MAX_PACKET_SIZE],
            jni_scratch: vec![0; JNI_SCRATCH_LEN],
            pairing_state: PairingState::Idle,
            client_id: [0u8; PAIR_ID_LEN],
            saved_token: [0u8; PAIR_TOKEN_LEN],
            device_name: String::new(),
            last_peer_ack_at: None,
            last_control_drain_at: None,
            last_reconnect_pair_tx_at: None,
            reconnecting: false,
            peer_disconnected: false,
            peer_reconnect_threshold,
            peer_disconnect_timeout,
        }
    }
}

/// Compute 10 ms frame length clamped within safe MTU PCM16 bounds.
#[inline]
pub fn frame_samples_for_rate(sample_rate: u32) -> usize {
    ((sample_rate / 100) as usize).clamp(160, MAX_PCM16_SAMPLES)
}

fn next_session_id() -> u32 {
    let time_part = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.subsec_nanos() ^ (d.as_secs() as u32))
        .unwrap_or(0xA5A5_5A5A);
    let seq_part = SESSION_COUNTER.fetch_add(1, Ordering::Relaxed);
    let id = time_part.wrapping_add(seq_part.wrapping_mul(0x9E37_79B9));
    if id == 0 {
        1
    } else {
        id
    }
}

fn resolve_and_connect_udp(host: &str, port: u16) -> Result<UdpSocket, SenderError> {
    let trimmed = host.trim();
    if trimmed.is_empty() || port == 0 {
        return Err(SenderError::InvalidArg(
            "host must be non-empty and port > 0",
        ));
    }
    let target_addr: SocketAddr = (trimmed, port)
        .to_socket_addrs()
        .map_err(|e| SenderError::Network(format!("resolve failed: {e}")))?
        .next()
        .ok_or_else(|| SenderError::Network("no socket address resolved".to_string()))?;

    let bind_addr = if target_addr.is_ipv6() {
        "[::]:0"
    } else {
        "0.0.0.0:0"
    };
    let socket = UdpSocket::bind(bind_addr)
        .map_err(|e| SenderError::Network(format!("bind failed: {e}")))?;
    socket
        .connect(target_addr)
        .map_err(|e| SenderError::Network(format!("connect failed: {e}")))?;
    socket
        .set_nonblocking(true)
        .map_err(|e| SenderError::Network(format!("set_nonblocking failed: {e}")))?;
    Ok(socket)
}

fn validate_sample_rate(sample_rate: u32) -> Result<u32, SenderError> {
    if sample_rate == 0 {
        Ok(DEFAULT_SAMPLE_RATE)
    } else if (MIN_SAMPLE_RATE..=MAX_SAMPLE_RATE).contains(&sample_rate) {
        Ok(sample_rate)
    } else {
        Err(SenderError::InvalidArg("sample_rate out of valid range"))
    }
}

/// Thread-safe Android UDP audio sender handle.
pub struct AndroidSenderEngine {
    atomics: SenderAtomics,
    core: Mutex<SenderCore>,
}

impl Default for AndroidSenderEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl AndroidSenderEngine {
    pub fn new() -> Self {
        Self::with_liveness_timeouts(
            DEFAULT_PEER_RECONNECT_THRESHOLD,
            DEFAULT_PEER_DISCONNECT_TIMEOUT,
        )
    }

    /// Construct a sender engine with custom peer liveness thresholds (useful for tests).
    pub fn with_liveness_timeouts(
        peer_reconnect_threshold: Duration,
        peer_disconnect_timeout: Duration,
    ) -> Self {
        let disconnect_timeout = peer_disconnect_timeout.max(peer_reconnect_threshold);
        Self {
            atomics: SenderAtomics::new(),
            core: Mutex::new(SenderCore::new(
                peer_reconnect_threshold,
                disconnect_timeout,
            )),
        }
    }

    /// Returns `true` when connected but currently awaiting peer ACK recovery.
    pub fn is_reconnecting(&self) -> bool {
        self.atomics.reconnecting.load(Ordering::Acquire)
    }

    /// Legacy direct UDP connect (preserved for backwards compatibility).
    /// Prefer [`Self::start_pairing`] for authenticated pairing with macOS receivers.
    pub fn connect(&self, host: &str, port: u16, sample_rate: u32) -> Result<(), SenderError> {
        let sr = validate_sample_rate(sample_rate)?;
        let socket = resolve_and_connect_udp(host, port)?;

        let mut core = self
            .core
            .lock()
            .map_err(|_| SenderError::Network("sender mutex poisoned".to_string()))?;

        // Gracefully disconnect any previous active session first
        Self::send_disconnect_locked(&mut core);

        let now = Instant::now();
        core.socket = Some(socket);
        core.session_id = next_session_id();
        core.seq = 0;
        core.timestamp_samples = 0;
        core.sample_rate = sr;
        core.frame_samples = frame_samples_for_rate(sr);
        core.pending_len = 0;
        core.pairing_state = PairingState::Idle;
        core.last_peer_ack_at = Some(now);
        core.last_control_drain_at = Some(now);
        core.last_reconnect_pair_tx_at = None;
        core.reconnecting = false;
        core.peer_disconnected = false;

        self.atomics.reset_session_counters();
        self.atomics.connected.store(true, Ordering::Release);

        // Send an initial Heartbeat so receiver recognizes the session right away
        let _ = Self::send_heartbeat_locked(&mut core, &self.atomics);
        Ok(())
    }

    /// Start the 4-digit PIN pairing or trusted-token fast-reconnect handshake with a Mac receiver.
    ///
    /// Audio streaming (`send_pcm16` / `send_heartbeat`) remains strictly blocked until
    /// [`Self::poll_pairing`] receives [`PairPollResult::Approved`].
    pub fn start_pairing(
        &self,
        host: &str,
        port: u16,
        sample_rate: u32,
        client_id: [u8; PAIR_ID_LEN],
        device_name: &str,
        saved_token: [u8; PAIR_TOKEN_LEN],
    ) -> Result<(), SenderError> {
        if client_id == [0u8; PAIR_ID_LEN] {
            return Err(SenderError::InvalidArg("client_id must be non-zero"));
        }
        let sr = validate_sample_rate(sample_rate)?;
        let socket = resolve_and_connect_udp(host, port)?;
        let clean_name = truncate_utf8_name(device_name.trim()).to_string();

        let mut core = self
            .core
            .lock()
            .map_err(|_| SenderError::Network("sender mutex poisoned".to_string()))?;

        // Cleanly disconnect any prior session first
        if self.atomics.connected.load(Ordering::Acquire) {
            Self::send_disconnect_locked(&mut core);
        }
        self.atomics.connected.store(false, Ordering::Release);
        self.atomics.reset_session_counters();

        core.socket = Some(socket);
        core.session_id = 0;
        core.seq = 0;
        core.timestamp_samples = 0;
        core.sample_rate = sr;
        core.frame_samples = frame_samples_for_rate(sr);
        core.pending_len = 0;
        core.client_id = client_id;
        core.saved_token = saved_token;
        core.device_name = clean_name;
        core.last_peer_ack_at = None;
        core.last_control_drain_at = None;
        core.last_reconnect_pair_tx_at = None;
        core.reconnecting = false;
        core.peer_disconnected = false;

        let now = Instant::now();
        core.pairing_state = PairingState::Requesting {
            started_at: now,
            last_tx_at: now,
        };

        Self::send_pair_request_locked(&mut core)?;
        Ok(())
    }

    /// Submit a 4-digit ASCII PIN code (`"0000"`..=`"9999"`) to the Mac receiver.
    pub fn submit_pair_pin(&self, pin_code: &str) -> Result<(), SenderError> {
        let pin = parse_pin_code(pin_code.trim())
            .ok_or(SenderError::InvalidArg("pin_code must be 4 ASCII digits"))?;

        let mut core = self
            .core
            .lock()
            .map_err(|_| SenderError::Network("sender mutex poisoned".to_string()))?;

        let started_at = match core.pairing_state {
            PairingState::PinRequired { started_at, .. }
            | PairingState::PinInvalid { started_at, .. } => started_at,
            _ => {
                return Err(SenderError::InvalidArg(
                    "sender is not awaiting a 4-digit PIN",
                ));
            }
        };

        if core.socket.is_none() {
            return Err(SenderError::NotConnected);
        }

        let client_id = core.client_id;
        let len = encode_pair_pin_submit(&client_id, &pin, &mut core.tx_buf)
            .map_err(|e| SenderError::Network(e.to_string()))?;
        let sock = core.socket.as_ref().ok_or(SenderError::NotConnected)?;
        sock.send(&core.tx_buf[..len])
            .map_err(|e| SenderError::Network(e.to_string()))?;

        core.pairing_state = PairingState::PinSubmitting { started_at };
        Ok(())
    }

    /// Poll pairing handshake progress (and detect mid-stream revocation while streaming).
    ///
    /// Non-blocking: drains all pending UDP control replies from the Mac, retransmits
    /// `PairRequest` every ~600 ms while waiting (up to 30 s), and updates authorization state.
    pub fn poll_pairing(&self) -> Result<PairPollResult, SenderError> {
        let mut core = self
            .core
            .lock()
            .map_err(|_| SenderError::Network("sender mutex poisoned".to_string()))?;

        if matches!(core.pairing_state, PairingState::Idle) {
            return Err(SenderError::NotConnected);
        }

        let now = Instant::now();
        Self::drain_control_packets_locked(&mut core, &self.atomics, now);

        // Retransmit PairRequest or apply timeouts after draining incoming replies
        match core.pairing_state.clone() {
            PairingState::Requesting {
                started_at,
                last_tx_at,
            } => {
                if now.saturating_duration_since(started_at) >= PAIR_REQUEST_TIMEOUT {
                    core.pairing_state = PairingState::TimedOut;
                    core.socket = None;
                    self.atomics.connected.store(false, Ordering::Release);
                } else if now.saturating_duration_since(last_tx_at) >= PAIR_REQUEST_RETX_INTERVAL {
                    let _ = Self::send_pair_request_locked(&mut core);
                    core.pairing_state = PairingState::Requesting {
                        started_at,
                        last_tx_at: now,
                    };
                }
            }
            PairingState::PinRequired { started_at, .. }
            | PairingState::PinInvalid { started_at, .. }
            | PairingState::PinSubmitting { started_at }
                if now.saturating_duration_since(started_at) >= PAIR_PIN_WAIT_TIMEOUT =>
            {
                core.pairing_state = PairingState::TimedOut;
                core.socket = None;
                self.atomics.connected.store(false, Ordering::Release);
            }
            _ => {}
        }

        let res = match &core.pairing_state {
            PairingState::Idle => return Err(SenderError::NotConnected),
            PairingState::Requesting { .. } | PairingState::PinSubmitting { .. } => {
                PairPollResult::Waiting
            }
            PairingState::PinRequired {
                remaining_attempts, ..
            } => PairPollResult::PinRequired {
                remaining_attempts: *remaining_attempts,
            },
            PairingState::PinInvalid {
                remaining_attempts, ..
            } => PairPollResult::PinInvalid {
                remaining_attempts: *remaining_attempts,
            },
            PairingState::Approved { mac_id, auth_token } => PairPollResult::Approved {
                mac_id: *mac_id,
                auth_token: *auth_token,
            },
            PairingState::RejectedCancelled => PairPollResult::RejectedCancelled,
            PairingState::RejectedTooManyAttempts => PairPollResult::RejectedTooManyAttempts,
            PairingState::TimedOut => PairPollResult::TimedOut,
            PairingState::Revoked => PairPollResult::Revoked,
            PairingState::PeerDisconnected => PairPollResult::PeerDisconnected,
        };
        Ok(res)
    }

    /// Gracefully send a `Disconnect` packet (twice for UDP reliability) and close the socket.
    pub fn disconnect(&self) {
        let was_connected = self.atomics.connected.swap(false, Ordering::AcqRel);
        self.atomics.reconnecting.store(false, Ordering::Release);
        self.atomics.revoked.store(false, Ordering::Release);
        self.atomics
            .peer_disconnected
            .store(false, Ordering::Release);
        self.atomics.meter.reset();
        if let Ok(mut core) = self.core.lock() {
            if was_connected {
                Self::send_disconnect_locked(&mut core);
            }
            core.socket = None;
            core.session_id = 0;
            core.pending_len = 0;
            core.pairing_state = PairingState::Idle;
            core.last_peer_ack_at = None;
            core.last_control_drain_at = None;
            core.last_reconnect_pair_tx_at = None;
            core.reconnecting = false;
            core.peer_disconnected = false;
        }
    }

    /// Lock-free mute toggle (safe to call from UI thread at any time).
    pub fn set_muted(&self, muted: bool) {
        self.atomics.muted.store(muted, Ordering::Release);
        if muted {
            self.atomics.meter.reset();
        }
    }

    pub fn is_muted(&self) -> bool {
        self.atomics.muted.load(Ordering::Acquire)
    }

    /// Frame `pcm` mono PCM16 samples into 10 ms UDP packets and transmit without heap allocations.
    ///
    /// Strictly blocked (returns [`SenderError::NotConnected`]) until pairing is approved.
    /// Returns the number of UDP audio packets transmitted (`>= 0`).
    pub fn send_pcm16(&self, pcm: &[i16]) -> Result<usize, SenderError> {
        if !self.atomics.connected.load(Ordering::Acquire) {
            return Err(SenderError::NotConnected);
        }
        if pcm.is_empty() {
            return Ok(0);
        }

        let muted = self.atomics.muted.load(Ordering::Acquire);
        let mut core = self
            .core
            .lock()
            .map_err(|_| SenderError::Network("sender mutex poisoned".to_string()))?;

        let now = Instant::now();
        Self::maybe_drain_control_packets_locked(&mut core, &self.atomics, now);
        if matches!(core.pairing_state, PairingState::Revoked) {
            return Err(SenderError::Revoked);
        }
        if core.peer_disconnected {
            return Err(SenderError::PeerDisconnected);
        }
        if !self.atomics.connected.load(Ordering::Acquire) {
            return Err(SenderError::NotConnected);
        }
        if core.reconnecting {
            core.pending_len = 0;
            self.atomics.meter.reset();
            return Ok(0);
        }

        if muted {
            self.atomics.meter.reset();
        } else {
            self.atomics.meter.update_pcm16(pcm);
        }

        Self::send_pcm16_locked(&mut core, &self.atomics, pcm, muted)
    }

    /// Transmit a `Heartbeat` control packet without allocating, poll non-blockingly
    /// for `ControlAck`, graceful `Disconnect`, `PairApproved`, and `PairRejected(Revoked)`,
    /// and evaluate peer liveness timeouts (`Connected -> Reconnecting -> PeerDisconnected`).
    pub fn send_heartbeat(&self) -> Result<HeartbeatStatus, SenderError> {
        if !self.atomics.connected.load(Ordering::Acquire) {
            return Err(SenderError::NotConnected);
        }
        let mut core = self
            .core
            .lock()
            .map_err(|_| SenderError::Network("sender mutex poisoned".to_string()))?;

        let now = Instant::now();
        // Drain control packets to process ControlAck, Disconnect, PairApproved, and Revoked (zero alloc)
        Self::drain_control_packets_locked(&mut core, &self.atomics, now);
        core.last_control_drain_at = Some(now);

        if matches!(core.pairing_state, PairingState::Revoked) {
            return Err(SenderError::Revoked);
        }
        if core.peer_disconnected {
            return Err(SenderError::PeerDisconnected);
        }
        if !self.atomics.connected.load(Ordering::Acquire) {
            return Err(SenderError::NotConnected);
        }

        // Evaluate peer ACK liveness
        if let Some(last_ack) = core.last_peer_ack_at {
            let silent_for = now.saturating_duration_since(last_ack);
            if silent_for >= core.peer_disconnect_timeout {
                Self::mark_peer_disconnected_locked(&mut core, &self.atomics);
                return Err(SenderError::PeerDisconnected);
            }
            if silent_for >= core.peer_reconnect_threshold && !core.reconnecting {
                core.reconnecting = true;
                core.pending_len = 0;
                core.last_reconnect_pair_tx_at = None;
                self.atomics.reconnecting.store(true, Ordering::Release);
                self.atomics.meter.reset();
            }
        }

        // Best-effort heartbeat probe (ignore transient ICMP/network errors like ECONNREFUSED
        // so the liveness timeout state machine continues to progress cleanly).
        let _ = Self::send_heartbeat_locked(&mut core, &self.atomics);

        // While reconnecting in a paired session, periodically resend trusted PairRequest so we
        // auto-recover even after Mac's 2.5s inactivity timeout clears the old session_id.
        if core.reconnecting
            && core.client_id != [0u8; PAIR_ID_LEN]
            && core.saved_token != [0u8; PAIR_TOKEN_LEN]
        {
            let should_probe_pair = core.last_reconnect_pair_tx_at.is_none_or(|last| {
                now.saturating_duration_since(last) >= RECONNECT_PAIR_REQUEST_INTERVAL
            });
            if should_probe_pair {
                let _ = Self::send_pair_request_locked(&mut core);
                core.last_reconnect_pair_tx_at = Some(now);
            }
        }

        if core.reconnecting {
            Ok(HeartbeatStatus::Reconnecting)
        } else {
            Ok(HeartbeatStatus::Connected)
        }
    }

    /// Lock-free telemetry snapshot (zero allocations, zero mutexes).
    pub fn stats(&self) -> SenderStatsSnapshot {
        SenderStatsSnapshot {
            connected: self.atomics.connected.load(Ordering::Acquire),
            rms: self.atomics.meter.rms_linear(),
            peak: self.atomics.meter.peak_linear(),
            packets_sent: self.atomics.packets_sent.load(Ordering::Relaxed),
            send_errors: self.atomics.send_errors.load(Ordering::Relaxed),
        }
    }

    /// Zero-allocation helper used by JNI to copy chunks from a Java `ShortArray` into the
    /// pre-allocated internal scratch buffer and transmit them.
    pub fn send_pcm16_via_chunks<E>(
        &self,
        total_samples: usize,
        mut fill_chunk: impl FnMut(usize, &mut [i16]) -> Result<(), E>,
    ) -> Result<Result<usize, SenderError>, E> {
        if !self.atomics.connected.load(Ordering::Acquire) {
            return Ok(Err(SenderError::NotConnected));
        }
        if total_samples == 0 {
            return Ok(Ok(0));
        }

        let muted = self.atomics.muted.load(Ordering::Acquire);
        let Ok(mut core) = self.core.lock() else {
            return Ok(Err(SenderError::Network(
                "sender mutex poisoned".to_string(),
            )));
        };

        let now = Instant::now();
        Self::maybe_drain_control_packets_locked(&mut core, &self.atomics, now);
        if matches!(core.pairing_state, PairingState::Revoked) {
            return Ok(Err(SenderError::Revoked));
        }
        if core.peer_disconnected {
            return Ok(Err(SenderError::PeerDisconnected));
        }
        if !self.atomics.connected.load(Ordering::Acquire) {
            return Ok(Err(SenderError::NotConnected));
        }
        if core.reconnecting {
            core.pending_len = 0;
            self.atomics.meter.reset();
            return Ok(Ok(0));
        }

        let mut offset = 0usize;
        let mut total_sent = 0usize;
        let mut chunk_sum_sq = 0.0_f64;
        let mut chunk_peak = 0.0_f32;
        const INV_SCALE: f64 = 1.0 / 32768.0;

        while offset < total_samples {
            let chunk_len = (total_samples - offset).min(core.jni_scratch.len());
            fill_chunk(offset, &mut core.jni_scratch[..chunk_len])?;

            if !muted {
                for &s in &core.jni_scratch[..chunk_len] {
                    let v = (f64::from(s) * INV_SCALE).abs().min(1.0);
                    let vf = v as f32;
                    if vf > chunk_peak {
                        chunk_peak = vf;
                    }
                    chunk_sum_sq += v * v;
                }
            }

            match Self::send_jni_scratch_locked(&mut core, &self.atomics, chunk_len, muted) {
                Ok(n) => total_sent += n,
                Err(e) => return Ok(Err(e)),
            }
            offset += chunk_len;
        }

        if muted {
            self.atomics.meter.reset();
        } else {
            let rms = ((chunk_sum_sq / total_samples as f64).sqrt() as f32).clamp(0.0, 1.0);
            self.atomics.meter.store(rms, chunk_peak);
        }

        Ok(Ok(total_sent))
    }

    fn send_pair_request_locked(core: &mut SenderCore) -> Result<(), SenderError> {
        let len = encode_pair_request(
            core.sample_rate,
            &core.client_id,
            &core.saved_token,
            &core.device_name,
            &mut core.tx_buf,
        )
        .map_err(|e| SenderError::Network(e.to_string()))?;
        let sock = core.socket.as_ref().ok_or(SenderError::NotConnected)?;
        sock.send(&core.tx_buf[..len])
            .map_err(|e| SenderError::Network(e.to_string()))?;
        Ok(())
    }

    fn maybe_drain_control_packets_locked(
        core: &mut SenderCore,
        atomics: &SenderAtomics,
        now: Instant,
    ) {
        let should_drain = core
            .last_control_drain_at
            .is_none_or(|last| now.saturating_duration_since(last) >= CONTROL_DRAIN_INTERVAL);
        if should_drain {
            Self::drain_control_packets_locked(core, atomics, now);
            core.last_control_drain_at = Some(now);
        }
    }

    fn mark_peer_disconnected_locked(core: &mut SenderCore, atomics: &SenderAtomics) {
        core.peer_disconnected = true;
        core.reconnecting = false;
        core.last_reconnect_pair_tx_at = None;
        if matches!(core.pairing_state, PairingState::Approved { .. }) {
            core.pairing_state = PairingState::PeerDisconnected;
        }
        atomics.peer_disconnected.store(true, Ordering::Release);
        atomics.reconnecting.store(false, Ordering::Release);
        atomics.connected.store(false, Ordering::Release);
        atomics.meter.reset();
        core.socket = None;
        core.session_id = 0;
        core.pending_len = 0;
    }

    /// Non-blocking drain of incoming UDP control packets (zero heap allocations).
    fn drain_control_packets_locked(core: &mut SenderCore, atomics: &SenderAtomics, now: Instant) {
        // Bound iterations per poll to prevent starvation under a packet flood
        for _ in 0..32 {
            let recv_res = match core.socket.as_ref() {
                Some(sock) => sock.recv(&mut core.rx_buf),
                None => break,
            };
            let n = match recv_res {
                Ok(n) => n,
                Err(e) if e.kind() == ErrorKind::WouldBlock || e.kind() == ErrorKind::TimedOut => {
                    break;
                }
                Err(_) => break,
            };

            let Ok(pkt) = decode_packet(&core.rx_buf[..n]) else {
                continue;
            };

            match pkt.header.packet_type {
                PacketType::ControlAck => {
                    if core.session_id != 0 && pkt.header.session_id == core.session_id {
                        core.last_peer_ack_at = Some(now);
                        if core.reconnecting {
                            core.reconnecting = false;
                            core.last_reconnect_pair_tx_at = None;
                            atomics.reconnecting.store(false, Ordering::Release);
                        }
                    }
                }
                PacketType::Disconnect => {
                    if core.session_id != 0 && pkt.header.session_id == core.session_id {
                        Self::mark_peer_disconnected_locked(core, atomics);
                        break;
                    }
                }
                PacketType::PairPinRequired => {
                    if let Ok(req) = PairPinRequiredPayload::decode(&pkt) {
                        if req.client_id == core.client_id {
                            if let PairingState::Requesting { started_at, .. }
                            | PairingState::PinRequired { started_at, .. } = core.pairing_state
                            {
                                core.pairing_state = PairingState::PinRequired {
                                    remaining_attempts: req.remaining_attempts,
                                    started_at,
                                };
                            }
                        }
                    }
                }
                PacketType::PairPinInvalid => {
                    if let Ok(inv) = PairPinInvalidPayload::decode(&pkt) {
                        if inv.client_id == core.client_id {
                            if let PairingState::PinSubmitting { started_at }
                            | PairingState::PinRequired { started_at, .. }
                            | PairingState::PinInvalid { started_at, .. } = core.pairing_state
                            {
                                core.pairing_state = PairingState::PinInvalid {
                                    remaining_attempts: inv.remaining_attempts,
                                    started_at,
                                };
                            }
                        }
                    }
                }
                PacketType::PairApproved => {
                    if let Ok(app) = PairApprovedPayload::decode(&pkt) {
                        if app.client_id == core.client_id
                            && app.authorized_session_id != 0
                            && app.auth_token != [0u8; PAIR_TOKEN_LEN]
                        {
                            let already_approved =
                                matches!(core.pairing_state, PairingState::Approved { .. });
                            if !already_approved {
                                core.session_id = app.authorized_session_id;
                                core.seq = 0;
                                core.timestamp_samples = 0;
                                core.pending_len = 0;
                                core.saved_token = app.auth_token;
                                core.last_peer_ack_at = Some(now);
                                core.last_control_drain_at = Some(now);
                                core.last_reconnect_pair_tx_at = None;
                                core.reconnecting = false;
                                core.peer_disconnected = false;
                                core.pairing_state = PairingState::Approved {
                                    mac_id: app.mac_id,
                                    auth_token: app.auth_token,
                                };
                                atomics.reset_session_counters();
                                atomics.connected.store(true, Ordering::Release);
                            } else if core.reconnecting {
                                if core.session_id != app.authorized_session_id {
                                    core.session_id = app.authorized_session_id;
                                    core.seq = 0;
                                    core.timestamp_samples = 0;
                                    core.pending_len = 0;
                                }
                                core.saved_token = app.auth_token;
                                core.last_peer_ack_at = Some(now);
                                core.last_reconnect_pair_tx_at = None;
                                core.reconnecting = false;
                                core.pairing_state = PairingState::Approved {
                                    mac_id: app.mac_id,
                                    auth_token: app.auth_token,
                                };
                                atomics.reconnecting.store(false, Ordering::Release);
                                atomics.connected.store(true, Ordering::Release);
                            } else if app.authorized_session_id == core.session_id {
                                core.last_peer_ack_at = Some(now);
                            }
                        }
                    }
                }
                PacketType::PairRejected => {
                    if let Ok(rej) = PairRejectedPayload::decode(&pkt) {
                        if rej.client_id == core.client_id {
                            core.pairing_state = match rej.reason {
                                PairRejectReason::CancelledByMac => PairingState::RejectedCancelled,
                                PairRejectReason::Timeout => PairingState::TimedOut,
                                PairRejectReason::Revoked => PairingState::Revoked,
                                PairRejectReason::TooManyAttempts => {
                                    PairingState::RejectedTooManyAttempts
                                }
                            };
                            core.reconnecting = false;
                            core.last_reconnect_pair_tx_at = None;
                            if rej.reason == PairRejectReason::Revoked {
                                atomics.revoked.store(true, Ordering::Release);
                            }
                            atomics.reconnecting.store(false, Ordering::Release);
                            atomics.connected.store(false, Ordering::Release);
                            atomics.meter.reset();
                            core.socket = None;
                            core.session_id = 0;
                            core.pending_len = 0;
                            break;
                        }
                    }
                }
                _ => {}
            }
        }
    }

    fn send_jni_scratch_locked(
        core: &mut SenderCore,
        atomics: &SenderAtomics,
        chunk_len: usize,
        muted: bool,
    ) -> Result<usize, SenderError> {
        if core.socket.is_none() {
            return Err(SenderError::NotConnected);
        }
        let frame_samples = core.frame_samples;
        let mut pos = 0usize;
        let mut sent = 0usize;

        while pos < chunk_len {
            let need = frame_samples - core.pending_len;
            let take = (chunk_len - pos).min(need);
            core.pending_pcm[core.pending_len..core.pending_len + take]
                .copy_from_slice(&core.jni_scratch[pos..pos + take]);
            core.pending_len += take;
            pos += take;

            if core.pending_len == frame_samples {
                Self::transmit_frame_from_pending(core, atomics, muted)?;
                core.pending_len = 0;
                sent += 1;
            }
        }
        Ok(sent)
    }

    fn send_pcm16_locked(
        core: &mut SenderCore,
        atomics: &SenderAtomics,
        pcm: &[i16],
        muted: bool,
    ) -> Result<usize, SenderError> {
        if core.socket.is_none() {
            return Err(SenderError::NotConnected);
        }
        let frame_samples = core.frame_samples;
        let mut pos = 0usize;
        let mut sent = 0usize;

        while pos < pcm.len() {
            if core.pending_len == 0 && (pcm.len() - pos) >= frame_samples {
                let slice = if muted {
                    None
                } else {
                    Some(&pcm[pos..pos + frame_samples])
                };
                Self::transmit_audio_slice(core, atomics, slice, frame_samples, muted)?;
                pos += frame_samples;
                sent += 1;
            } else {
                let need = frame_samples - core.pending_len;
                let take = (pcm.len() - pos).min(need);
                core.pending_pcm[core.pending_len..core.pending_len + take]
                    .copy_from_slice(&pcm[pos..pos + take]);
                core.pending_len += take;
                pos += take;

                if core.pending_len == frame_samples {
                    Self::transmit_frame_from_pending(core, atomics, muted)?;
                    core.pending_len = 0;
                    sent += 1;
                }
            }
        }

        Ok(sent)
    }

    fn transmit_frame_from_pending(
        core: &mut SenderCore,
        atomics: &SenderAtomics,
        muted: bool,
    ) -> Result<(), SenderError> {
        let frame_samples = core.frame_samples;
        let header = PacketHeader::audio(
            core.session_id,
            core.seq,
            core.timestamp_samples,
            core.sample_rate,
            DEFAULT_CHANNELS,
            frame_samples as u16,
            muted,
        );
        let src = if muted {
            &core.zero_frame[..frame_samples]
        } else {
            &core.pending_pcm[..frame_samples]
        };
        let encoded_len = encode_audio_pcm16(&header, src, &mut core.tx_buf)
            .map_err(|e| SenderError::Network(e.to_string()))?;
        core.seq = core.seq.wrapping_add(1);
        core.timestamp_samples = core.timestamp_samples.wrapping_add(frame_samples as u64);
        Self::send_raw(core, atomics, encoded_len)
    }

    fn transmit_audio_slice(
        core: &mut SenderCore,
        atomics: &SenderAtomics,
        samples: Option<&[i16]>,
        frame_samples: usize,
        muted: bool,
    ) -> Result<(), SenderError> {
        let header = PacketHeader::audio(
            core.session_id,
            core.seq,
            core.timestamp_samples,
            core.sample_rate,
            DEFAULT_CHANNELS,
            frame_samples as u16,
            muted,
        );
        let src = samples.unwrap_or(&core.zero_frame[..frame_samples]);
        let encoded_len = encode_audio_pcm16(&header, src, &mut core.tx_buf)
            .map_err(|e| SenderError::Network(e.to_string()))?;
        core.seq = core.seq.wrapping_add(1);
        core.timestamp_samples = core.timestamp_samples.wrapping_add(frame_samples as u64);
        Self::send_raw(core, atomics, encoded_len)
    }

    fn send_raw(core: &SenderCore, atomics: &SenderAtomics, len: usize) -> Result<(), SenderError> {
        let Some(sock) = core.socket.as_ref() else {
            return Err(SenderError::NotConnected);
        };
        match sock.send(&core.tx_buf[..len]) {
            Ok(_) => {
                atomics.packets_sent.fetch_add(1, Ordering::Relaxed);
                Ok(())
            }
            Err(e) => {
                atomics.send_errors.fetch_add(1, Ordering::Relaxed);
                Err(SenderError::Network(e.to_string()))
            }
        }
    }

    fn send_heartbeat_locked(
        core: &mut SenderCore,
        atomics: &SenderAtomics,
    ) -> Result<(), SenderError> {
        if core.socket.is_none() {
            return Err(SenderError::NotConnected);
        }
        let header = PacketHeader::control(
            PacketType::Heartbeat,
            core.session_id,
            core.seq,
            core.timestamp_samples,
            core.sample_rate,
            DEFAULT_CHANNELS,
            atomics.muted.load(Ordering::Acquire),
        );
        let len = encode_control(&header, &mut core.tx_buf[..HEADER_SIZE])
            .map_err(|e| SenderError::Network(e.to_string()))?;
        Self::send_raw(core, atomics, len)
    }

    fn send_disconnect_locked(core: &mut SenderCore) {
        let Some(sock) = core.socket.as_ref() else {
            return;
        };
        if core.session_id == 0 {
            return;
        }
        let header = PacketHeader::control(
            PacketType::Disconnect,
            core.session_id,
            core.seq,
            core.timestamp_samples,
            core.sample_rate,
            DEFAULT_CHANNELS,
            false,
        );
        if let Ok(len) = encode_control(&header, &mut core.tx_buf[..HEADER_SIZE]) {
            let _ = sock.send(&core.tx_buf[..len]);
            let _ = sock.send(&core.tx_buf[..len]);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use droidtomac_protocol::{
        encode_pair_approved, encode_pair_pin_invalid, encode_pair_pin_required,
        encode_pair_rejected, PairPinSubmitPayload, PairRequestPayload, DEFAULT_FRAME_SAMPLES,
    };
    use std::f32::consts::TAU;

    #[test]
    fn loopback_audio_framing_mute_heartbeat_and_disconnect() {
        let rx = UdpSocket::bind("127.0.0.1:0").expect("bind receiver");
        rx.set_read_timeout(Some(Duration::from_millis(500)))
            .unwrap();
        let port = rx.local_addr().unwrap().port();

        let engine = AndroidSenderEngine::new();
        assert!(!engine.stats().connected);

        // Connect sends initial Heartbeat
        engine.connect("127.0.0.1", port, 48_000).unwrap();
        assert!(engine.stats().connected);

        let mut buf = [0u8; MAX_PACKET_SIZE];
        let (n, _) = rx.recv_from(&mut buf).expect("receive initial heartbeat");
        let hb = decode_packet(&buf[..n]).unwrap();
        assert_eq!(hb.header.packet_type, PacketType::Heartbeat);
        let session_id = hb.header.session_id;
        assert_ne!(session_id, 0);

        // Send 1000 samples (not a multiple of 480 -> should emit 2 packets and buffer 40 samples)
        let pcm: Vec<i16> = (0..1000)
            .map(|i| ((TAU * 1000.0 * (i as f32) / 48_000.0).sin() * 20_000.0) as i16)
            .collect();
        let sent = engine.send_pcm16(&pcm).unwrap();
        assert_eq!(sent, 2);

        for expected_seq in 0..2u32 {
            let (n, _) = rx.recv_from(&mut buf).expect("receive audio packet");
            let pkt = decode_packet(&buf[..n]).unwrap();
            assert_eq!(pkt.header.packet_type, PacketType::Audio);
            assert_eq!(pkt.header.session_id, session_id);
            assert_eq!(pkt.header.seq, expected_seq);
            assert_eq!(pkt.header.frame_samples, DEFAULT_FRAME_SAMPLES);
            assert!(!pkt.header.is_muted());
        }

        let st = engine.stats();
        assert!(st.rms > 0.3 && st.peak > 0.5);
        assert_eq!(st.packets_sent, 3); // 1 heartbeat + 2 audio
        assert_eq!(st.send_errors, 0);

        // Mute and send 440 more samples (40 buffered + 440 = 480 -> 1 muted zeroed audio frame)
        engine.set_muted(true);
        let sent_muted = engine.send_pcm16(&vec![12345i16; 440]).unwrap();
        assert_eq!(sent_muted, 1);

        let (n, _) = rx.recv_from(&mut buf).expect("receive muted audio packet");
        let muted_pkt = decode_packet(&buf[..n]).unwrap();
        assert_eq!(muted_pkt.header.packet_type, PacketType::Audio);
        assert_eq!(muted_pkt.header.seq, 2);
        assert!(muted_pkt.header.is_muted());
        let mut decoded_pcm = vec![1i16; 480];
        muted_pkt.read_pcm16_into(&mut decoded_pcm).unwrap();
        assert!(decoded_pcm.iter().all(|&s| s == 0));
        assert_eq!(engine.stats().rms, 0.0);

        // Explicit heartbeat
        engine.send_heartbeat().unwrap();
        let (n, _) = rx.recv_from(&mut buf).expect("receive heartbeat");
        let hb2 = decode_packet(&buf[..n]).unwrap();
        assert_eq!(hb2.header.packet_type, PacketType::Heartbeat);
        assert!(hb2.header.is_muted());

        // Disconnect transmits Disconnect control packets
        engine.disconnect();
        assert!(!engine.stats().connected);
        let (n, _) = rx.recv_from(&mut buf).expect("receive disconnect");
        let disc = decode_packet(&buf[..n]).unwrap();
        assert_eq!(disc.header.packet_type, PacketType::Disconnect);
        assert_eq!(disc.header.session_id, session_id);
    }

    #[test]
    fn chunked_jni_path_frames_without_allocating() {
        let rx = UdpSocket::bind("127.0.0.1:0").unwrap();
        rx.set_read_timeout(Some(Duration::from_millis(500)))
            .unwrap();
        let port = rx.local_addr().unwrap().port();

        let engine = AndroidSenderEngine::new();
        engine.connect("127.0.0.1", port, 48_000).unwrap();

        // Drain initial heartbeat
        let mut buf = [0u8; MAX_PACKET_SIZE];
        let _ = rx.recv_from(&mut buf).unwrap();

        let src = vec![8000i16; 960];
        let res = engine
            .send_pcm16_via_chunks::<()>(src.len(), |offset, dst| {
                dst.copy_from_slice(&src[offset..offset + dst.len()]);
                Ok(())
            })
            .unwrap()
            .unwrap();
        assert_eq!(res, 2);

        for seq in 0..2u32 {
            let (n, _) = rx.recv_from(&mut buf).unwrap();
            let pkt = decode_packet(&buf[..n]).unwrap();
            assert_eq!(pkt.header.packet_type, PacketType::Audio);
            assert_eq!(pkt.header.seq, seq);
        }
        assert!(engine.stats().rms > 0.2);
    }

    #[test]
    fn sender_pairing_state_machine_blocks_audio_until_approved_and_handles_revocation() {
        let mac_sock = UdpSocket::bind("127.0.0.1:0").unwrap();
        mac_sock
            .set_read_timeout(Some(Duration::from_millis(500)))
            .unwrap();
        let port = mac_sock.local_addr().unwrap().port();

        let client_id = [0x12u8; 16];
        let mac_id = [0x34u8; 16];
        let auth_token = [0x56u8; 16];
        let session_id = 0x789A_BCDEu32;

        let sender = AndroidSenderEngine::new();
        sender
            .start_pairing(
                "127.0.0.1",
                port,
                48_000,
                client_id,
                "Pixel 10 Pro",
                [0u8; 16],
            )
            .unwrap();

        // Audio MUST be strictly blocked prior to approval
        assert!(matches!(
            sender.send_pcm16(&[1000i16; 480]),
            Err(SenderError::NotConnected)
        ));
        assert!(!sender.stats().connected);

        // Receive PairRequest on mock Mac socket
        let mut buf = [0u8; MAX_PACKET_SIZE];
        let (n, client_addr) = mac_sock.recv_from(&mut buf).unwrap();
        let pkt = decode_packet(&buf[..n]).unwrap();
        let req = PairRequestPayload::decode(&pkt).unwrap();
        assert_eq!(req.client_id, client_id);
        assert_eq!(req.auth_token, [0u8; 16]);
        assert_eq!(req.device_name, "Pixel 10 Pro");

        let poll_until = |sender: &AndroidSenderEngine, expected: PairPollResult| {
            let deadline = Instant::now() + Duration::from_millis(500);
            loop {
                let got = sender.poll_pairing().unwrap();
                if got == expected {
                    return;
                }
                assert!(
                    Instant::now() < deadline,
                    "timed out waiting for {expected:?}, got {got:?}"
                );
                std::thread::sleep(Duration::from_millis(2));
            }
        };

        // Reply PairPinRequired(5)
        let n = encode_pair_pin_required(&client_id, 5, &mut buf).unwrap();
        mac_sock.send_to(&buf[..n], client_addr).unwrap();
        poll_until(
            &sender,
            PairPollResult::PinRequired {
                remaining_attempts: 5,
            },
        );

        // Invalid PIN format rejected locally
        assert!(matches!(
            sender.submit_pair_pin("12ab"),
            Err(SenderError::InvalidArg(_))
        ));

        // Submit wrong PIN -> Mac replies PairPinInvalid(4)
        sender.submit_pair_pin("0000").unwrap();
        assert_eq!(sender.poll_pairing().unwrap(), PairPollResult::Waiting);
        let (n, _) = mac_sock.recv_from(&mut buf).unwrap();
        let submit = PairPinSubmitPayload::decode(&decode_packet(&buf[..n]).unwrap()).unwrap();
        assert_eq!(&submit.pin, b"0000");

        let n = encode_pair_pin_invalid(&client_id, 4, &mut buf).unwrap();
        mac_sock.send_to(&buf[..n], client_addr).unwrap();
        poll_until(
            &sender,
            PairPollResult::PinInvalid {
                remaining_attempts: 4,
            },
        );
        assert!(matches!(
            sender.send_pcm16(&[1000i16; 480]),
            Err(SenderError::NotConnected)
        ));

        // Submit correct PIN -> Mac replies PairApproved
        sender.submit_pair_pin("4829").unwrap();
        let (n, _) = mac_sock.recv_from(&mut buf).unwrap();
        let submit2 = PairPinSubmitPayload::decode(&decode_packet(&buf[..n]).unwrap()).unwrap();
        assert_eq!(&submit2.pin, b"4829");

        let n =
            encode_pair_approved(&client_id, &mac_id, &auth_token, session_id, &mut buf).unwrap();
        mac_sock.send_to(&buf[..n], client_addr).unwrap();
        poll_until(&sender, PairPollResult::Approved { mac_id, auth_token });
        assert!(sender.stats().connected);

        // Audio now flows stamped with authorized_session_id
        assert_eq!(sender.send_pcm16(&[2000i16; 480]).unwrap(), 1);
        let (n, _) = mac_sock.recv_from(&mut buf).unwrap();
        let audio = decode_packet(&buf[..n]).unwrap();
        assert_eq!(audio.header.packet_type, PacketType::Audio);
        assert_eq!(audio.header.session_id, session_id);

        // Mid-stream revocation detected via send_heartbeat & poll_pairing
        let n = encode_pair_rejected(&client_id, PairRejectReason::Revoked, &mut buf).unwrap();
        mac_sock.send_to(&buf[..n], client_addr).unwrap();
        std::thread::sleep(Duration::from_millis(10));
        assert!(matches!(sender.send_heartbeat(), Err(SenderError::Revoked)));
        assert!(!sender.stats().connected);
        assert_eq!(sender.poll_pairing().unwrap(), PairPollResult::Revoked);
        assert!(matches!(
            sender.send_pcm16(&[2000i16; 480]),
            Err(SenderError::NotConnected)
        ));
    }

    fn approve_paired_session(
        sender: &AndroidSenderEngine,
        mac_sock: &UdpSocket,
        client_id: [u8; 16],
        mac_id: [u8; 16],
        auth_token: [u8; 16],
        session_id: u32,
    ) -> SocketAddr {
        let port = mac_sock.local_addr().unwrap().port();
        sender
            .start_pairing(
                "127.0.0.1",
                port,
                48_000,
                client_id,
                "Pixel 10 Pro",
                auth_token,
            )
            .unwrap();
        let mut buf = [0u8; MAX_PACKET_SIZE];
        let (n, client_addr) = mac_sock.recv_from(&mut buf).unwrap();
        let pkt = decode_packet(&buf[..n]).unwrap();
        assert_eq!(pkt.header.packet_type, PacketType::PairRequest);

        let n =
            encode_pair_approved(&client_id, &mac_id, &auth_token, session_id, &mut buf).unwrap();
        mac_sock.send_to(&buf[..n], client_addr).unwrap();

        let deadline = Instant::now() + Duration::from_millis(500);
        loop {
            if let Ok(PairPollResult::Approved { .. }) = sender.poll_pairing() {
                return client_addr;
            }
            assert!(Instant::now() < deadline, "timed out awaiting PairApproved");
            std::thread::sleep(Duration::from_millis(2));
        }
    }

    #[test]
    fn heartbeat_control_ack_keeps_session_healthy_and_graceful_disconnect_stops_immediately() {
        let mac_sock = UdpSocket::bind("127.0.0.1:0").unwrap();
        mac_sock
            .set_read_timeout(Some(Duration::from_millis(500)))
            .unwrap();

        let client_id = [0x21u8; 16];
        let mac_id = [0x22u8; 16];
        let auth_token = [0x23u8; 16];
        let session_id = 0x1122_3344u32;

        let sender = AndroidSenderEngine::with_liveness_timeouts(
            Duration::from_millis(80),
            Duration::from_millis(250),
        );
        let client_addr = approve_paired_session(
            &sender, &mac_sock, client_id, mac_id, auth_token, session_id,
        );

        let mut buf = [0u8; MAX_PACKET_SIZE];
        // Repeatedly exchange Heartbeat -> ControlAck well past the 80ms reconnect threshold
        for _ in 0..5 {
            std::thread::sleep(Duration::from_millis(30));
            assert_eq!(sender.send_heartbeat().unwrap(), HeartbeatStatus::Connected);
            assert!(!sender.is_reconnecting());

            let (n, _) = mac_sock.recv_from(&mut buf).unwrap();
            let hb = decode_packet(&buf[..n]).unwrap();
            assert_eq!(hb.header.packet_type, PacketType::Heartbeat);
            assert_eq!(hb.header.session_id, session_id);

            let ack = PacketHeader::control(
                PacketType::ControlAck,
                hb.header.session_id,
                hb.header.seq,
                hb.header.timestamp_samples,
                hb.header.sample_rate,
                hb.header.channels,
                false,
            );
            let ack_len = encode_control(&ack, &mut buf).unwrap();
            mac_sock.send_to(&buf[..ack_len], client_addr).unwrap();
        }
        assert!(sender.stats().connected);
        assert!(!sender.is_reconnecting());

        // Disconnect with WRONG session_id must be ignored
        let bogus_disc = PacketHeader::control(
            PacketType::Disconnect,
            session_id ^ 0xFFFF,
            0,
            0,
            DEFAULT_SAMPLE_RATE,
            DEFAULT_CHANNELS,
            false,
        );
        let len = encode_control(&bogus_disc, &mut buf).unwrap();
        mac_sock.send_to(&buf[..len], client_addr).unwrap();
        std::thread::sleep(Duration::from_millis(10));
        assert_eq!(sender.send_heartbeat().unwrap(), HeartbeatStatus::Connected);
        let _ = mac_sock.recv_from(&mut buf).unwrap();

        // Disconnect with MATCHING session_id immediately terminates stream on send_heartbeat
        let valid_disc = PacketHeader::control(
            PacketType::Disconnect,
            session_id,
            0,
            0,
            DEFAULT_SAMPLE_RATE,
            DEFAULT_CHANNELS,
            false,
        );
        let len = encode_control(&valid_disc, &mut buf).unwrap();
        mac_sock.send_to(&buf[..len], client_addr).unwrap();
        std::thread::sleep(Duration::from_millis(10));

        assert!(matches!(
            sender.send_heartbeat(),
            Err(SenderError::PeerDisconnected)
        ));
        assert!(!sender.stats().connected);
        assert!(!sender.is_reconnecting());
        assert_eq!(
            sender.poll_pairing().unwrap(),
            PairPollResult::PeerDisconnected
        );
        assert!(matches!(
            sender.send_pcm16(&[1000i16; 480]),
            Err(SenderError::NotConnected)
        ));
    }

    #[test]
    fn peer_silence_transitions_connected_to_reconnecting_to_disconnected() {
        let mac_sock = UdpSocket::bind("127.0.0.1:0").unwrap();
        mac_sock
            .set_read_timeout(Some(Duration::from_millis(500)))
            .unwrap();

        let sender = AndroidSenderEngine::with_liveness_timeouts(
            Duration::from_millis(70),
            Duration::from_millis(180),
        );
        approve_paired_session(
            &sender,
            &mac_sock,
            [0x31u8; 16],
            [0x32u8; 16],
            [0x33u8; 16],
            0x2233_4455,
        );

        // Immediately after approval -> Connected
        assert_eq!(sender.send_heartbeat().unwrap(), HeartbeatStatus::Connected);
        assert!(!sender.is_reconnecting());

        // Peer stops replying -> after 70ms enters Reconnecting
        std::thread::sleep(Duration::from_millis(85));
        assert_eq!(
            sender.send_heartbeat().unwrap(),
            HeartbeatStatus::Reconnecting
        );
        assert!(sender.is_reconnecting());
        assert!(sender.stats().connected);

        // While Reconnecting, send_pcm16 pauses audio emission and keeps meter at 0
        assert_eq!(sender.send_pcm16(&[12_000i16; 480]).unwrap(), 0);
        assert_eq!(sender.stats().rms, 0.0);
        assert_eq!(sender.stats().peak, 0.0);

        // After >= 180ms total silence -> PeerDisconnected
        std::thread::sleep(Duration::from_millis(115));
        assert!(matches!(
            sender.send_heartbeat(),
            Err(SenderError::PeerDisconnected)
        ));
        assert!(!sender.stats().connected);
        assert!(!sender.is_reconnecting());
        assert_eq!(
            sender.poll_pairing().unwrap(),
            PairPollResult::PeerDisconnected
        );
    }

    #[test]
    fn reconnecting_recovers_to_connected_on_control_ack_and_pair_approved() {
        let mac_sock = UdpSocket::bind("127.0.0.1:0").unwrap();
        mac_sock
            .set_read_timeout(Some(Duration::from_millis(500)))
            .unwrap();

        let client_id = [0x41u8; 16];
        let mac_id = [0x42u8; 16];
        let auth_token = [0x43u8; 16];
        let session_id = 0x5566_7788u32;

        let sender = AndroidSenderEngine::with_liveness_timeouts(
            Duration::from_millis(70),
            Duration::from_millis(500),
        );
        let client_addr = approve_paired_session(
            &sender, &mac_sock, client_id, mac_id, auth_token, session_id,
        );

        // Enter Reconnecting due to peer silence
        std::thread::sleep(Duration::from_millis(85));
        assert_eq!(
            sender.send_heartbeat().unwrap(),
            HeartbeatStatus::Reconnecting
        );
        assert!(sender.is_reconnecting());

        // Recovery path 1: Mac replies with ControlAck for the active session
        let mut buf = [0u8; MAX_PACKET_SIZE];
        let ack = PacketHeader::control(
            PacketType::ControlAck,
            session_id,
            0,
            0,
            DEFAULT_SAMPLE_RATE,
            DEFAULT_CHANNELS,
            false,
        );
        let ack_len = encode_control(&ack, &mut buf).unwrap();
        mac_sock.send_to(&buf[..ack_len], client_addr).unwrap();
        std::thread::sleep(Duration::from_millis(10));

        assert_eq!(sender.send_heartbeat().unwrap(), HeartbeatStatus::Connected);
        assert!(!sender.is_reconnecting());
        assert_eq!(sender.send_pcm16(&[5000i16; 480]).unwrap(), 1);

        // Drain queued packets on mock Mac socket
        mac_sock.set_nonblocking(true).unwrap();
        while mac_sock.recv_from(&mut buf).is_ok() {}
        mac_sock.set_nonblocking(false).unwrap();

        // Enter Reconnecting again and recover via PairApproved with a fresh session_id
        std::thread::sleep(Duration::from_millis(85));
        assert_eq!(
            sender.send_heartbeat().unwrap(),
            HeartbeatStatus::Reconnecting
        );
        assert!(sender.is_reconnecting());

        let new_session_id = 0x99AA_BBCCu32;
        let app_len =
            encode_pair_approved(&client_id, &mac_id, &auth_token, new_session_id, &mut buf)
                .unwrap();
        mac_sock.send_to(&buf[..app_len], client_addr).unwrap();
        std::thread::sleep(Duration::from_millis(10));

        assert_eq!(sender.send_heartbeat().unwrap(), HeartbeatStatus::Connected);
        assert!(!sender.is_reconnecting());

        // Subsequent Audio packet MUST carry the newly authorized session_id
        mac_sock.set_nonblocking(true).unwrap();
        while mac_sock.recv_from(&mut buf).is_ok() {}
        mac_sock.set_nonblocking(false).unwrap();

        assert_eq!(sender.send_pcm16(&[6000i16; 480]).unwrap(), 1);
        let mut received_audio = None;
        for _ in 0..8 {
            let (n, _) = mac_sock.recv_from(&mut buf).unwrap();
            let pkt = decode_packet(&buf[..n]).unwrap();
            if pkt.header.packet_type == PacketType::Audio {
                received_audio = Some(pkt.header.session_id);
                break;
            }
        }
        assert_eq!(received_audio, Some(new_session_id));
    }
}
