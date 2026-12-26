//! Shared lock-free telemetry and error types for the macOS DroidToMac Mic receiver.

use droidtomac_core::{AtomicAudioControls, AtomicLevelMeter};
use droidtomac_protocol::DEFAULT_SAMPLE_RATE;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU16, AtomicU32, AtomicU64, Ordering};
use std::sync::Mutex;
use thiserror::Error;

/// Receiver lifecycle states matching `DroidToMacState` in `droidtomac_macos.h`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum ReceiverState {
    Idle = 0,
    Listening = 1,
    Connected = 2,
    Error = 3,
}

impl ReceiverState {
    pub fn from_u32(v: u32) -> Self {
        match v {
            0 => Self::Idle,
            1 => Self::Listening,
            2 => Self::Connected,
            _ => Self::Error,
        }
    }
}

/// FFI status codes matching `DROIDTOMAC_*` constants in `droidtomac_macos.h`.
pub const DROIDTOMAC_OK: i32 = 0;
pub const DROIDTOMAC_ERR_NULL_PTR: i32 = -1;
pub const DROIDTOMAC_ERR_INVALID_ARG: i32 = -2;
pub const DROIDTOMAC_ERR_ALREADY_RUNNING: i32 = -3;
pub const DROIDTOMAC_ERR_NO_BLACKHOLE: i32 = -4;
pub const DROIDTOMAC_ERR_DEVICE_NOT_FOUND: i32 = -5;
pub const DROIDTOMAC_ERR_AUDIO_INIT: i32 = -6;
pub const DROIDTOMAC_ERR_NETWORK: i32 = -7;
pub const DROIDTOMAC_ERR_INTERNAL: i32 = -8;

#[derive(Debug, Error)]
pub enum EngineError {
    #[error("receiver is already running")]
    AlreadyRunning,

    #[error("BlackHole 2ch virtual audio driver not found. Install BlackHole 2ch to route microphone audio without echo.")]
    BlackHoleNotFound,

    #[error("requested output audio device not found: {0}")]
    DeviceNotFound(String),

    #[error("failed to initialize audio output stream: {0}")]
    AudioInit(String),

    #[error("failed to bind UDP receiver socket: {0}")]
    Network(String),

    #[error("internal engine error: {0}")]
    Internal(String),
}

impl EngineError {
    pub fn status_code(&self) -> i32 {
        match self {
            Self::AlreadyRunning => DROIDTOMAC_ERR_ALREADY_RUNNING,
            Self::BlackHoleNotFound => DROIDTOMAC_ERR_NO_BLACKHOLE,
            Self::DeviceNotFound(_) => DROIDTOMAC_ERR_DEVICE_NOT_FOUND,
            Self::AudioInit(_) => DROIDTOMAC_ERR_AUDIO_INIT,
            Self::Network(_) => DROIDTOMAC_ERR_NETWORK,
            Self::Internal(_) => DROIDTOMAC_ERR_INTERNAL,
        }
    }
}

#[derive(Default)]
struct StatusStrings {
    active_device: String,
    peer_addr: String,
    peer_name: String,
    last_error: String,
}

/// Thread-safe telemetry container shared between the real-time audio callback,
/// UDP receiver thread, and FFI/UI polling threads.
///
/// The real-time audio callback ONLY accesses atomic fields and NEVER touches
/// `strings`.
pub struct SharedTelemetry {
    pub state: AtomicU32,
    pub bound_port: AtomicU16,
    pub connected: AtomicBool,
    pub input_sample_rate: AtomicU32,
    pub output_sample_rate: AtomicU32,
    pub output_channels: AtomicU16,
    pub target_fill_samples: AtomicU32,
    pub buffer_fill_samples: AtomicU32,
    pub packets_received: AtomicU64,
    pub packets_lost: AtomicU64,
    pub packets_reordered: AtomicU64,
    pub audio_underruns: AtomicU64,
    pub rejected_untrusted_packets: AtomicU64,
    pub jitter_ms_bits: AtomicU32,
    pub target_ms_bits: AtomicU32,
    pub drift_ppm: AtomicI32,
    pub controls: AtomicAudioControls,
    pub meter: AtomicLevelMeter,
    strings: Mutex<StatusStrings>,
}

impl Default for SharedTelemetry {
    fn default() -> Self {
        Self::new()
    }
}

impl SharedTelemetry {
    pub fn new() -> Self {
        let initial_target_ms: f32 = droidtomac_core::DEFAULT_INITIAL_TARGET_MS;
        let initial_target_samples =
            ((f64::from(initial_target_ms) / 1000.0) * f64::from(DEFAULT_SAMPLE_RATE)).round()
                as u32;
        Self {
            state: AtomicU32::new(ReceiverState::Idle as u32),
            bound_port: AtomicU16::new(0),
            connected: AtomicBool::new(false),
            input_sample_rate: AtomicU32::new(DEFAULT_SAMPLE_RATE),
            output_sample_rate: AtomicU32::new(0),
            output_channels: AtomicU16::new(0),
            target_fill_samples: AtomicU32::new(initial_target_samples),
            buffer_fill_samples: AtomicU32::new(0),
            packets_received: AtomicU64::new(0),
            packets_lost: AtomicU64::new(0),
            packets_reordered: AtomicU64::new(0),
            audio_underruns: AtomicU64::new(0),
            rejected_untrusted_packets: AtomicU64::new(0),
            jitter_ms_bits: AtomicU32::new(0.0_f32.to_bits()),
            target_ms_bits: AtomicU32::new(initial_target_ms.to_bits()),
            drift_ppm: AtomicI32::new(0),
            controls: AtomicAudioControls::default(),
            meter: AtomicLevelMeter::new(),
            strings: Mutex::new(StatusStrings::default()),
        }
    }

    pub fn set_state(&self, st: ReceiverState) {
        self.state.store(st as u32, Ordering::Release);
    }

    pub fn get_state(&self) -> ReceiverState {
        ReceiverState::from_u32(self.state.load(Ordering::Acquire))
    }

    pub fn set_active_device(&self, name: impl Into<String>) {
        if let Ok(mut s) = self.strings.lock() {
            s.active_device = name.into();
        }
    }

    pub fn set_peer_addr(&self, addr: impl Into<String>) {
        if let Ok(mut s) = self.strings.lock() {
            s.peer_addr = addr.into();
        }
    }

    pub fn set_peer_name(&self, name: impl Into<String>) {
        if let Ok(mut s) = self.strings.lock() {
            s.peer_name = name.into();
        }
    }

    pub fn peer_name_snapshot(&self) -> String {
        if let Ok(s) = self.strings.lock() {
            s.peer_name.clone()
        } else {
            String::new()
        }
    }

    pub fn set_last_error(&self, err: impl Into<String>) {
        if let Ok(mut s) = self.strings.lock() {
            s.last_error = err.into();
        }
    }

    pub fn clear_last_error(&self) {
        self.set_last_error(String::new());
    }

    pub fn strings_snapshot(&self) -> (String, String, String, String) {
        if let Ok(s) = self.strings.lock() {
            (
                s.active_device.clone(),
                s.peer_addr.clone(),
                s.peer_name.clone(),
                s.last_error.clone(),
            )
        } else {
            (String::new(), String::new(), String::new(), String::new())
        }
    }

    pub fn reset_stream_stats(&self) {
        self.connected.store(false, Ordering::Release);
        self.buffer_fill_samples.store(0, Ordering::Relaxed);
        self.packets_received.store(0, Ordering::Relaxed);
        self.packets_lost.store(0, Ordering::Relaxed);
        self.packets_reordered.store(0, Ordering::Relaxed);
        self.audio_underruns.store(0, Ordering::Relaxed);
        self.rejected_untrusted_packets.store(0, Ordering::Relaxed);
        self.jitter_ms_bits
            .store(0.0_f32.to_bits(), Ordering::Relaxed);
        self.drift_ppm.store(0, Ordering::Relaxed);
        self.meter.reset();
        self.set_peer_addr(String::new());
        self.set_peer_name(String::new());
    }
}
