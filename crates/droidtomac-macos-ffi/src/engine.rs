//! UDP audio receiver engine uniting `AudioOutputController`, the 4-digit PIN
//! trust & authorization manager, and the UDP socket thread.

use crate::audio::{ActiveStreamInfo, AudioOutputController};
use crate::telemetry::{EngineError, ReceiverState, SharedTelemetry};
use crate::trust::{
    PairRequestOutcome, PairSubmitOutcome, PendingPairPinSnapshot, TrustState, TrustedDeviceRecord,
};
use droidtomac_core::{
    audio_ring_buffer, AudioRingProducer, IncomingFrame, JitterBuffer, JitterConfig,
};
use droidtomac_protocol::{
    decode_packet, encode_control, PacketHeader, PacketType, PairPinSubmitPayload,
    PairRequestPayload, DEFAULT_CHANNELS, DEFAULT_SAMPLE_RATE, HEADER_SIZE, MAX_PACKET_SIZE,
    MAX_PCM16_SAMPLES, PAIR_ID_LEN, PAIR_TOKEN_LEN,
};
use std::io::ErrorKind;
use std::net::{SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

/// Ring buffer capacity (~250 ms at 48 kHz mono).
const RING_BUFFER_CAPACITY_SAMPLES: usize = 12_000;

/// Peer inactivity timeout once streaming has started before returning to `Listening`.
const CONNECTION_TIMEOUT: Duration = Duration::from_millis(2_500);

/// Grace period for a newly authorized session to transmit its first Audio/Heartbeat packet.
const AUTHORIZED_IDLE_TIMEOUT: Duration = Duration::from_secs(15);

/// UDP socket read timeout used to poll stop flag, PIN expiry, and connection timeouts.
const SOCKET_POLL_TIMEOUT: Duration = Duration::from_millis(10);

struct RunningSession {
    stop_flag: Arc<AtomicBool>,
    producer_tx: mpsc::Sender<AudioRingProducer>,
    net_thread: Option<JoinHandle<()>>,
    bound_port: u16,
}

impl RunningSession {
    fn shutdown(&mut self) {
        self.stop_flag.store(true, Ordering::Release);
        if let Some(handle) = self.net_thread.take() {
            let _ = handle.join();
        }
    }
}

/// Top-level macOS DroidToMac Mic receiver engine.
pub struct DroidToMacEngine {
    telemetry: Arc<SharedTelemetry>,
    trust: Arc<Mutex<TrustState>>,
    audio: AudioOutputController,
    preferred_device: Option<String>,
    session: Option<RunningSession>,
}

impl DroidToMacEngine {
    pub fn new() -> Result<Self, EngineError> {
        let telemetry = Arc::new(SharedTelemetry::new());
        let trust = Arc::new(Mutex::new(TrustState::new()));
        let audio = AudioOutputController::spawn(Arc::clone(&telemetry))?;
        Ok(Self {
            telemetry,
            trust,
            audio,
            preferred_device: None,
            session: None,
        })
    }

    pub fn telemetry(&self) -> &Arc<SharedTelemetry> {
        &self.telemetry
    }

    pub fn bound_port(&self) -> u16 {
        self.session.as_ref().map_or(0, |s| s.bound_port)
    }

    pub fn set_mac_id(&self, mac_id: [u8; PAIR_ID_LEN]) {
        if let Ok(mut trust) = self.trust.lock() {
            trust.set_mac_id(mac_id);
        }
    }

    pub fn mac_id(&self) -> [u8; PAIR_ID_LEN] {
        self.trust
            .lock()
            .map(|t| t.mac_id())
            .unwrap_or([0u8; PAIR_ID_LEN])
    }

    pub fn add_trusted_device(
        &self,
        client_id: [u8; PAIR_ID_LEN],
        auth_token: [u8; PAIR_TOKEN_LEN],
        device_name: String,
    ) {
        if let Ok(mut trust) = self.trust.lock() {
            trust.add_trusted_device(client_id, auth_token, device_name);
        }
    }

    pub fn remove_trusted_device(&self, client_id: [u8; PAIR_ID_LEN]) {
        let revoked_active = self
            .trust
            .lock()
            .map(|mut t| t.remove_trusted_device(client_id))
            .unwrap_or(false);

        if revoked_active {
            // Immediately drop live connection telemetry so CoreAudio fades to silence
            self.telemetry.connected.store(false, Ordering::Release);
            self.telemetry.meter.reset();
            self.telemetry.drift_ppm.store(0, Ordering::Relaxed);
            self.telemetry
                .buffer_fill_samples
                .store(0, Ordering::Relaxed);
            self.telemetry.set_peer_addr(String::new());
            self.telemetry.set_peer_name(String::new());
            if self.session.is_some() {
                self.telemetry.set_state(ReceiverState::Listening);
            }
        }
    }

    pub fn get_pending_pair_pin(&self) -> Option<PendingPairPinSnapshot> {
        self.trust
            .lock()
            .ok()
            .and_then(|mut t| t.get_pending_pair_pin(Instant::now()))
    }

    pub fn cancel_pair_request(&self, target_client_id: Option<[u8; PAIR_ID_LEN]>) {
        if let Ok(mut trust) = self.trust.lock() {
            trust.cancel_pair_request(target_client_id);
        }
    }

    pub fn pop_newly_trusted_device(&self) -> Option<TrustedDeviceRecord> {
        self.trust
            .lock()
            .ok()
            .and_then(|mut t| t.pop_newly_trusted_device())
    }

    /// Start listening on UDP `port` (0 = OS ephemeral port) and routing audio to
    /// `device_name` (or BlackHole 2ch when `None`/empty).
    pub fn start(&mut self, port: u16, device_name: Option<String>) -> Result<u16, EngineError> {
        if self.session.is_some() {
            return Err(EngineError::AlreadyRunning);
        }

        let target_device = device_name
            .and_then(|s| {
                let t = s.trim().to_string();
                if t.is_empty() {
                    None
                } else {
                    Some(t)
                }
            })
            .or_else(|| self.preferred_device.clone());

        self.telemetry.clear_last_error();
        self.telemetry.reset_stream_stats();

        // Bind UDP socket first so network errors surface immediately
        let socket = UdpSocket::bind(("0.0.0.0", port))
            .map_err(|e| self.record_error(EngineError::Network(e.to_string())))?;
        let bound_port = socket
            .local_addr()
            .map_err(|e| self.record_error(EngineError::Network(e.to_string())))?
            .port();
        socket
            .set_read_timeout(Some(SOCKET_POLL_TIMEOUT))
            .map_err(|e| self.record_error(EngineError::Network(e.to_string())))?;
        let tx_socket = socket
            .try_clone()
            .map_err(|e| self.record_error(EngineError::Network(e.to_string())))?;

        let (producer, consumer) = audio_ring_buffer(RING_BUFFER_CAPACITY_SAMPLES);

        // Start audio output stream (strictly BlackHole unless explicitly overridden)
        let stream_info: ActiveStreamInfo =
            match self.audio.start_stream(target_device.clone(), consumer) {
                Ok(info) => info,
                Err(err) => return Err(self.record_error(err)),
            };

        if let Ok(mut trust) = self.trust.lock() {
            trust.clear_runtime_sessions();
            trust.set_tx_socket(Some(tx_socket));
        }

        self.preferred_device = target_device;
        self.telemetry
            .set_active_device(stream_info.device_name.clone());
        self.telemetry
            .output_sample_rate
            .store(stream_info.sample_rate, Ordering::Relaxed);
        self.telemetry
            .output_channels
            .store(stream_info.channels, Ordering::Relaxed);
        self.telemetry
            .bound_port
            .store(bound_port, Ordering::Release);
        self.telemetry.set_state(ReceiverState::Listening);

        let stop_flag = Arc::new(AtomicBool::new(false));
        let (producer_tx, producer_rx) = mpsc::channel::<AudioRingProducer>();

        let net_stop = Arc::clone(&stop_flag);
        let net_telemetry = Arc::clone(&self.telemetry);
        let net_trust = Arc::clone(&self.trust);
        let net_thread = thread::Builder::new()
            .name("droidtomac-udp-rx".to_string())
            .spawn(move || {
                run_udp_receiver_loop(
                    socket,
                    producer,
                    producer_rx,
                    net_stop,
                    net_telemetry,
                    net_trust,
                );
            })
            .map_err(|e| {
                self.audio.stop_stream();
                if let Ok(mut trust) = self.trust.lock() {
                    trust.set_tx_socket(None);
                    trust.clear_runtime_sessions();
                }
                self.record_error(EngineError::Internal(format!(
                    "failed to spawn UDP receiver thread: {e}"
                )))
            })?;

        self.session = Some(RunningSession {
            stop_flag,
            producer_tx,
            net_thread: Some(net_thread),
            bound_port,
        });

        Ok(bound_port)
    }

    /// Stop listening and close the output audio stream cleanly.
    pub fn stop(&mut self) {
        if let Some(mut sess) = self.session.take() {
            sess.shutdown();
        }
        if let Ok(mut trust) = self.trust.lock() {
            trust.set_tx_socket(None);
            trust.clear_runtime_sessions();
        }
        self.audio.stop_stream();
        self.telemetry.bound_port.store(0, Ordering::Release);
        self.telemetry
            .output_sample_rate
            .store(0, Ordering::Relaxed);
        self.telemetry.output_channels.store(0, Ordering::Relaxed);
        self.telemetry.reset_stream_stats();
        self.telemetry.set_active_device(String::new());
        self.telemetry.set_state(ReceiverState::Idle);
    }

    /// Change the target output device. If currently running, seamlessly restarts
    /// the audio stream on the new device without dropping the UDP socket.
    pub fn set_output_device(&mut self, device_name: Option<String>) -> Result<(), EngineError> {
        let normalized = device_name.and_then(|s| {
            let t = s.trim().to_string();
            if t.is_empty() {
                None
            } else {
                Some(t)
            }
        });

        if let Some(sess) = &self.session {
            let (new_prod, new_cons) = audio_ring_buffer(RING_BUFFER_CAPACITY_SAMPLES);
            let info = match self.audio.start_stream(normalized.clone(), new_cons) {
                Ok(info) => info,
                Err(err) => {
                    self.telemetry.set_last_error(err.to_string());
                    return Err(err);
                }
            };
            let _ = sess.producer_tx.send(new_prod);
            self.telemetry.clear_last_error();
            self.telemetry.set_active_device(info.device_name);
            self.telemetry
                .output_sample_rate
                .store(info.sample_rate, Ordering::Relaxed);
            self.telemetry
                .output_channels
                .store(info.channels, Ordering::Relaxed);
        }

        self.preferred_device = normalized;
        Ok(())
    }

    pub fn set_mute(&self, muted: bool) {
        self.telemetry.controls.set_muted(muted);
    }

    pub fn set_gain(&self, gain: f32) {
        self.telemetry.controls.set_gain(gain);
    }

    fn record_error(&self, err: EngineError) -> EngineError {
        self.telemetry.set_last_error(err.to_string());
        self.telemetry.set_state(ReceiverState::Error);
        err
    }
}

impl Drop for DroidToMacEngine {
    fn drop(&mut self) {
        self.stop();
    }
}

fn run_udp_receiver_loop(
    socket: UdpSocket,
    mut producer: AudioRingProducer,
    producer_rx: mpsc::Receiver<AudioRingProducer>,
    stop_flag: Arc<AtomicBool>,
    telemetry: Arc<SharedTelemetry>,
    trust: Arc<Mutex<TrustState>>,
) {
    let start_instant = Instant::now();
    let mut jitter = JitterBuffer::new(JitterConfig::default());
    let mut rx_buf = [0u8; MAX_PACKET_SIZE];
    let mut ack_buf = [0u8; HEADER_SIZE];
    let mut pcm_f32 = [0.0_f32; MAX_PCM16_SAMPLES];

    let mut active_session_id: Option<u32> = None;
    let mut active_peer_addr: Option<SocketAddr> = None;
    let mut last_packet_at: Option<Instant> = None;
    let mut observed_epoch: u64 = trust.lock().map(|t| t.session_epoch()).unwrap_or(0);

    while !stop_flag.load(Ordering::Acquire) {
        // Pick up any newly swapped ring buffer producer (on output device hot-swap)
        while let Ok(new_prod) = producer_rx.try_recv() {
            producer = new_prod;
        }

        match socket.recv_from(&mut rx_buf) {
            Ok((len, src_addr)) => {
                let now = Instant::now();
                let arrival_secs = now.duration_since(start_instant).as_secs_f64();

                let Ok(pkt) = decode_packet(&rx_buf[..len]) else {
                    continue;
                };

                match pkt.header.packet_type {
                    PacketType::PairRequest => {
                        if let Ok(req) = PairRequestPayload::decode(&pkt) {
                            if let Ok(mut guard) = trust.lock() {
                                if let PairRequestOutcome::Approved {
                                    device_name,
                                    session_id,
                                    reused_existing,
                                } = guard.handle_pair_request(req, src_addr, now)
                                {
                                    observed_epoch = guard.session_epoch();
                                    if !reused_existing {
                                        jitter.reset();
                                        active_session_id = Some(session_id);
                                        active_peer_addr = None;
                                        last_packet_at = None;
                                        telemetry.set_peer_name(device_name);
                                    }
                                }
                            }
                        }
                    }
                    PacketType::PairPinSubmit => {
                        if let Ok(submit) = PairPinSubmitPayload::decode(&pkt) {
                            if let Ok(mut guard) = trust.lock() {
                                if let PairSubmitOutcome::Approved {
                                    device_name,
                                    session_id,
                                } = guard.handle_pair_pin_submit(submit, src_addr, now)
                                {
                                    observed_epoch = guard.session_epoch();
                                    jitter.reset();
                                    active_session_id = Some(session_id);
                                    active_peer_addr = None;
                                    last_packet_at = None;
                                    telemetry.set_peer_name(device_name);
                                }
                            }
                        }
                    }
                    PacketType::Audio => {
                        // STRICT SECURITY GATE (zero heap allocations on hot path):
                        let (authorized, epoch_now) = match trust.lock() {
                            Ok(guard) => (
                                guard.is_authorized(src_addr.ip(), pkt.header.session_id),
                                guard.session_epoch(),
                            ),
                            Err(_) => (false, observed_epoch),
                        };
                        if !authorized {
                            if epoch_now != observed_epoch {
                                observed_epoch = epoch_now;
                                jitter.reset();
                                active_session_id = None;
                                active_peer_addr = None;
                                last_packet_at = None;
                            }
                            telemetry
                                .rejected_untrusted_packets
                                .fetch_add(1, Ordering::Relaxed);
                            continue;
                        }

                        if epoch_now != observed_epoch {
                            observed_epoch = epoch_now;
                            jitter.reset();
                            active_peer_addr = None;
                        }
                        if active_peer_addr != Some(src_addr) {
                            active_peer_addr = Some(src_addr);
                            telemetry.set_peer_addr(src_addr.to_string());
                            if let Ok(guard) = trust.lock() {
                                if let Some(name) = guard
                                    .authorized_device_name(src_addr.ip(), pkt.header.session_id)
                                {
                                    telemetry.set_peer_name(name);
                                }
                            }
                        }
                        active_session_id = Some(pkt.header.session_id);
                        last_packet_at = Some(now);
                        telemetry
                            .input_sample_rate
                            .store(pkt.header.sample_rate, Ordering::Relaxed);
                        telemetry.connected.store(true, Ordering::Release);
                        telemetry.set_state(ReceiverState::Connected);

                        if let Ok(sample_count) = pkt.read_pcm16_as_f32_into(&mut pcm_f32) {
                            // Downmix stereo to mono if a 2ch packet arrives
                            let mono_len = if pkt.header.channels == 2 {
                                let frames = sample_count / 2;
                                for i in 0..frames {
                                    pcm_f32[i] = 0.5 * (pcm_f32[2 * i] + pcm_f32[2 * i + 1]);
                                }
                                frames
                            } else {
                                sample_count
                            };

                            jitter.push_packet(
                                IncomingFrame {
                                    session_id: pkt.header.session_id,
                                    seq: pkt.header.seq,
                                    sample_rate: pkt.header.sample_rate,
                                    samples: &pcm_f32[..mono_len],
                                    muted: pkt.header.is_muted(),
                                    arrival_secs,
                                },
                                |frame| {
                                    let _ = producer.push_all_or_drop(frame);
                                },
                            );

                            let jstats = jitter.stats();
                            telemetry
                                .packets_received
                                .store(jstats.packets_received, Ordering::Relaxed);
                            telemetry
                                .packets_lost
                                .store(jstats.packets_lost, Ordering::Relaxed);
                            telemetry
                                .packets_reordered
                                .store(jstats.packets_reordered, Ordering::Relaxed);
                            telemetry
                                .jitter_ms_bits
                                .store(jstats.jitter_ms.to_bits(), Ordering::Relaxed);
                            telemetry
                                .target_ms_bits
                                .store(jstats.target_buffer_ms.to_bits(), Ordering::Relaxed);
                            telemetry
                                .target_fill_samples
                                .store(jitter.target_buffer_samples() as u32, Ordering::Relaxed);
                        }
                    }
                    PacketType::Heartbeat => {
                        let (authorized, epoch_now) = match trust.lock() {
                            Ok(guard) => (
                                guard.is_authorized(src_addr.ip(), pkt.header.session_id),
                                guard.session_epoch(),
                            ),
                            Err(_) => (false, observed_epoch),
                        };
                        if !authorized {
                            telemetry
                                .rejected_untrusted_packets
                                .fetch_add(1, Ordering::Relaxed);
                            continue;
                        }
                        if epoch_now != observed_epoch {
                            observed_epoch = epoch_now;
                            jitter.reset();
                            active_peer_addr = None;
                        }
                        if active_peer_addr != Some(src_addr) {
                            active_peer_addr = Some(src_addr);
                            telemetry.set_peer_addr(src_addr.to_string());
                            if let Ok(guard) = trust.lock() {
                                if let Some(name) = guard
                                    .authorized_device_name(src_addr.ip(), pkt.header.session_id)
                                {
                                    telemetry.set_peer_name(name);
                                }
                            }
                        }
                        active_session_id = Some(pkt.header.session_id);
                        last_packet_at = Some(now);
                        telemetry
                            .input_sample_rate
                            .store(pkt.header.sample_rate, Ordering::Relaxed);
                        telemetry.connected.store(true, Ordering::Release);
                        telemetry.set_state(ReceiverState::Connected);

                        // Best-effort ControlAck reply
                        let ack = PacketHeader::control(
                            PacketType::ControlAck,
                            pkt.header.session_id,
                            pkt.header.seq,
                            pkt.header.timestamp_samples,
                            pkt.header.sample_rate,
                            pkt.header.channels,
                            false,
                        );
                        if let Ok(n) = encode_control(&ack, &mut ack_buf) {
                            let _ = socket.send_to(&ack_buf[..n], src_addr);
                        }
                    }
                    PacketType::Disconnect => {
                        // Only honor Disconnect from the authorized peer + session_id
                        let cleared = trust
                            .lock()
                            .map(|mut guard| {
                                let ok = guard.clear_active_session_if_matches(
                                    src_addr.ip(),
                                    pkt.header.session_id,
                                );
                                if ok {
                                    observed_epoch = guard.session_epoch();
                                }
                                ok
                            })
                            .unwrap_or(false);
                        if cleared {
                            disconnect_to_listening(
                                &mut jitter,
                                &mut active_session_id,
                                &mut active_peer_addr,
                                &mut last_packet_at,
                                &telemetry,
                            );
                        }
                    }
                    PacketType::ControlAck
                    | PacketType::PairPinRequired
                    | PacketType::PairPinInvalid
                    | PacketType::PairApproved
                    | PacketType::PairRejected => {}
                }
            }
            Err(e) if e.kind() == ErrorKind::WouldBlock || e.kind() == ErrorKind::TimedOut => {
                let now = Instant::now();
                if let Ok(mut guard) = trust.lock() {
                    guard.expire_pending_if_needed(now);
                    // Detect out-of-band revocation via FFI
                    if guard.session_epoch() != observed_epoch {
                        observed_epoch = guard.session_epoch();
                        if active_session_id.is_some() {
                            disconnect_to_listening(
                                &mut jitter,
                                &mut active_session_id,
                                &mut active_peer_addr,
                                &mut last_packet_at,
                                &telemetry,
                            );
                        }
                    } else if let Some(last) = last_packet_at {
                        if last.elapsed() >= CONNECTION_TIMEOUT {
                            guard.clear_active_session_if_epoch(observed_epoch);
                            observed_epoch = guard.session_epoch();
                            disconnect_to_listening(
                                &mut jitter,
                                &mut active_session_id,
                                &mut active_peer_addr,
                                &mut last_packet_at,
                                &telemetry,
                            );
                        }
                    } else if guard.expire_unstarted_session(now, AUTHORIZED_IDLE_TIMEOUT) {
                        observed_epoch = guard.session_epoch();
                        active_session_id = None;
                        active_peer_addr = None;
                        telemetry.set_peer_name(String::new());
                    }
                }
            }
            Err(_) => {
                // Transient socket error; continue unless stop requested
            }
        }
    }

    // Best-effort graceful Disconnect notification to the active Android client
    // before closing the UDP socket so intentional Mac stop/quit is detected immediately.
    let disconnect_target = match (active_peer_addr, active_session_id) {
        (Some(addr), Some(sid)) if sid != 0 => Some((addr, sid)),
        _ => trust
            .lock()
            .ok()
            .and_then(|guard| guard.active_session_endpoint()),
    };
    if let Some((peer_addr, session_id)) = disconnect_target {
        send_graceful_disconnect(&socket, peer_addr, session_id, &mut ack_buf);
    }
    if let Ok(mut guard) = trust.lock() {
        guard.cancel_pair_request(None);
    }

    telemetry.connected.store(false, Ordering::Release);
    telemetry
        .input_sample_rate
        .store(DEFAULT_SAMPLE_RATE, Ordering::Relaxed);
}

fn send_graceful_disconnect(
    socket: &UdpSocket,
    peer_addr: SocketAddr,
    session_id: u32,
    buf: &mut [u8; HEADER_SIZE],
) {
    let header = PacketHeader::control(
        PacketType::Disconnect,
        session_id,
        0,
        0,
        DEFAULT_SAMPLE_RATE,
        DEFAULT_CHANNELS,
        false,
    );
    if let Ok(len) = encode_control(&header, buf) {
        for attempt in 0..3 {
            let _ = socket.send_to(&buf[..len], peer_addr);
            if attempt < 2 {
                thread::sleep(Duration::from_millis(2));
            }
        }
    }
}

fn disconnect_to_listening(
    jitter: &mut JitterBuffer,
    active_session_id: &mut Option<u32>,
    active_peer_addr: &mut Option<SocketAddr>,
    last_packet_at: &mut Option<Instant>,
    telemetry: &SharedTelemetry,
) {
    jitter.reset();
    *active_session_id = None;
    *active_peer_addr = None;
    *last_packet_at = None;
    telemetry.connected.store(false, Ordering::Release);
    telemetry.meter.reset();
    telemetry.drift_ppm.store(0, Ordering::Relaxed);
    telemetry.buffer_fill_samples.store(0, Ordering::Relaxed);
    telemetry.set_peer_addr(String::new());
    telemetry.set_peer_name(String::new());
    telemetry.set_state(ReceiverState::Listening);
}
