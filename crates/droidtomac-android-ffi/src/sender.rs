//! Zero-GC-friendly UDP audio sender engine for Android.
//!
//! Pure Rust implementation so the full framing, metering, mute, heartbeat,
//! and UDP loopback path is unit-tested via `cargo test` without a JVM.

use droidtomac_core::AtomicLevelMeter;
use droidtomac_protocol::{
    encode_audio_pcm16, encode_control, PacketHeader, PacketType, DEFAULT_CHANNELS,
    DEFAULT_SAMPLE_RATE, HEADER_SIZE, MAX_PACKET_SIZE, MAX_PCM16_SAMPLES, MAX_SAMPLE_RATE,
    MIN_SAMPLE_RATE,
};
use std::net::{SocketAddr, ToSocketAddrs, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};
use thiserror::Error;

/// Error codes returned across JNI.
pub const ERR_INVALID_HANDLE: i32 = -1;
pub const ERR_INVALID_ARG: i32 = -2;
pub const ERR_NOT_CONNECTED: i32 = -3;
pub const ERR_NETWORK: i32 = -4;
pub const ERR_INTERNAL: i32 = -5;

/// Fixed scratch chunk size (in PCM16 samples) for zero-allocation JNI reads.
pub const JNI_SCRATCH_LEN: usize = 4096;

/// Number of floats populated by `nativeGetStats`.
pub const STATS_ARRAY_LEN: usize = 5;

static SESSION_COUNTER: AtomicU32 = AtomicU32::new(1);

#[derive(Debug, Error)]
pub enum SenderError {
    #[error("invalid argument: {0}")]
    InvalidArg(&'static str),

    #[error("sender is not connected")]
    NotConnected,

    #[error("network error: {0}")]
    Network(String),
}

impl SenderError {
    pub fn code(&self) -> i32 {
        match self {
            Self::InvalidArg(_) => ERR_INVALID_ARG,
            Self::NotConnected => ERR_NOT_CONNECTED,
            Self::Network(_) => ERR_NETWORK,
        }
    }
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
    muted: AtomicBool,
    meter: AtomicLevelMeter,
    packets_sent: AtomicU64,
    send_errors: AtomicU64,
}

impl SenderAtomics {
    fn new() -> Self {
        Self {
            connected: AtomicBool::new(false),
            muted: AtomicBool::new(false),
            meter: AtomicLevelMeter::new(),
            packets_sent: AtomicU64::new(0),
            send_errors: AtomicU64::new(0),
        }
    }

    fn reset_session_counters(&self) {
        self.meter.reset();
        self.packets_sent.store(0, Ordering::Relaxed);
        self.send_errors.store(0, Ordering::Relaxed);
    }
}

/// Pre-allocated transmit state (never allocates inside `send_pcm16` or `send_heartbeat`).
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
    jni_scratch: Vec<i16>,
}

impl SenderCore {
    fn new() -> Self {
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
            jni_scratch: vec![0; JNI_SCRATCH_LEN],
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
        Self {
            atomics: SenderAtomics::new(),
            core: Mutex::new(SenderCore::new()),
        }
    }

    /// Connect to `host:port` using `sample_rate` Hz mono PCM16 (pass `0` for 48 kHz default).
    pub fn connect(&self, host: &str, port: u16, sample_rate: u32) -> Result<(), SenderError> {
        let trimmed = host.trim();
        if trimmed.is_empty() || port == 0 {
            return Err(SenderError::InvalidArg("host must be non-empty and port > 0"));
        }
        let sr = if sample_rate == 0 {
            DEFAULT_SAMPLE_RATE
        } else if (MIN_SAMPLE_RATE..=MAX_SAMPLE_RATE).contains(&sample_rate) {
            sample_rate
        } else {
            return Err(SenderError::InvalidArg("sample_rate out of valid range"));
        };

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

        let mut core = self
            .core
            .lock()
            .map_err(|_| SenderError::Network("sender mutex poisoned".to_string()))?;

        // Gracefully disconnect any previous active session first
        Self::send_disconnect_locked(&mut core);

        core.socket = Some(socket);
        core.session_id = next_session_id();
        core.seq = 0;
        core.timestamp_samples = 0;
        core.sample_rate = sr;
        core.frame_samples = frame_samples_for_rate(sr);
        core.pending_len = 0;

        self.atomics.reset_session_counters();
        self.atomics.connected.store(true, Ordering::Release);

        // Send an initial Heartbeat so macOS recognizes the session right away
        let _ = Self::send_heartbeat_locked(&mut core, &self.atomics);
        Ok(())
    }

    /// Gracefully send a `Disconnect` packet (twice for UDP reliability) and close the socket.
    pub fn disconnect(&self) {
        self.atomics.connected.store(false, Ordering::Release);
        self.atomics.meter.reset();
        if let Ok(mut core) = self.core.lock() {
            Self::send_disconnect_locked(&mut core);
            core.socket = None;
            core.pending_len = 0;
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
    /// Returns the number of UDP audio packets transmitted (`>= 0`).
    pub fn send_pcm16(&self, pcm: &[i16]) -> Result<usize, SenderError> {
        if !self.atomics.connected.load(Ordering::Acquire) {
            return Err(SenderError::NotConnected);
        }
        if pcm.is_empty() {
            return Ok(0);
        }

        let muted = self.atomics.muted.load(Ordering::Acquire);
        if muted {
            self.atomics.meter.reset();
        } else {
            self.atomics.meter.update_pcm16(pcm);
        }

        let mut core = self
            .core
            .lock()
            .map_err(|_| SenderError::Network("sender mutex poisoned".to_string()))?;
        Self::send_pcm16_locked(&mut core, &self.atomics, pcm, muted)
    }

    /// Transmit a `Heartbeat` control packet without allocating.
    pub fn send_heartbeat(&self) -> Result<(), SenderError> {
        if !self.atomics.connected.load(Ordering::Acquire) {
            return Err(SenderError::NotConnected);
        }
        let mut core = self
            .core
            .lock()
            .map_err(|_| SenderError::Network("sender mutex poisoned".to_string()))?;
        Self::send_heartbeat_locked(&mut core, &self.atomics)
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
            return Ok(Err(SenderError::Network("sender mutex poisoned".to_string())));
        };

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

            // Split borrow: transmit directly from jni_scratch via temporary index loop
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

    fn send_jni_scratch_locked(
        core: &mut SenderCore,
        atomics: &SenderAtomics,
        chunk_len: usize,
        muted: bool,
    ) -> Result<usize, SenderError> {
        // Temporarily swap out `jni_scratch`? No — copy through `pending_pcm` or send slices.
        // We keep zero allocations by stepping through `jni_scratch` indices cleanly.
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

    fn send_raw(
        core: &SenderCore,
        atomics: &SenderAtomics,
        len: usize,
    ) -> Result<(), SenderError> {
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
    use droidtomac_protocol::{decode_packet, DEFAULT_FRAME_SAMPLES};
    use std::f32::consts::TAU;
    use std::time::Duration;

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
}
