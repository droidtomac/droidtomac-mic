//! Adaptive jitter buffer with zero-allocation packet reordering, RFC 3550
//! arrival jitter estimation, dynamic target buffer depth, and smooth PLC
//! (Packet Loss Concealment).

use droidtomac_protocol::{DEFAULT_FRAME_SAMPLES, DEFAULT_SAMPLE_RATE, MAX_PCM16_SAMPLES};

/// Fixed reorder window size (16 frames = 160 ms at 10 ms frames).
pub const REORDER_SLOTS: usize = 16;

/// Default minimum adaptive target buffer depth in milliseconds.
pub const DEFAULT_MIN_TARGET_MS: f32 = 20.0;

/// Default maximum adaptive target buffer depth in milliseconds.
pub const DEFAULT_MAX_TARGET_MS: f32 = 80.0;

/// Default initial adaptive target buffer depth in milliseconds.
pub const DEFAULT_INITIAL_TARGET_MS: f32 = 30.0;

/// Default number of later frames to wait before declaring a missing frame lost.
pub const DEFAULT_MAX_REORDER_WAIT_FRAMES: usize = 2;

/// Number of samples for linear crossfade when recovering from PLC back to live audio.
const RECOVERY_CROSSFADE_SAMPLES: usize = 16;

/// Configuration parameters for [`JitterBuffer`].
#[derive(Debug, Clone, Copy)]
pub struct JitterConfig {
    pub sample_rate: u32,
    pub frame_samples: usize,
    pub min_target_ms: f32,
    pub max_target_ms: f32,
    pub initial_target_ms: f32,
    pub max_reorder_wait_frames: usize,
}

impl Default for JitterConfig {
    fn default() -> Self {
        Self {
            sample_rate: DEFAULT_SAMPLE_RATE,
            frame_samples: usize::from(DEFAULT_FRAME_SAMPLES),
            min_target_ms: DEFAULT_MIN_TARGET_MS,
            max_target_ms: DEFAULT_MAX_TARGET_MS,
            initial_target_ms: DEFAULT_INITIAL_TARGET_MS,
            max_reorder_wait_frames: DEFAULT_MAX_REORDER_WAIT_FRAMES,
        }
    }
}

/// Metadata and decoded mono samples for one incoming audio packet.
#[derive(Debug, Clone, Copy)]
pub struct IncomingFrame<'a> {
    pub session_id: u32,
    pub seq: u32,
    pub sample_rate: u32,
    pub samples: &'a [f32],
    pub muted: bool,
    pub arrival_secs: f64,
}

/// Telemetry counters exposed by [`JitterBuffer`].
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct JitterStats {
    pub packets_received: u64,
    pub packets_lost: u64,
    pub packets_reordered: u64,
    pub packets_duplicate_or_stale: u64,
    pub plc_frames_generated: u64,
    pub jitter_ms: f32,
    pub target_buffer_ms: f32,
}

#[derive(Debug, Clone)]
struct ReorderSlot {
    occupied: bool,
    seq: u32,
    len: usize,
    muted: bool,
    samples: Vec<f32>,
}

impl ReorderSlot {
    fn new() -> Self {
        Self {
            occupied: false,
            seq: 0,
            len: 0,
            muted: false,
            samples: vec![0.0; MAX_PCM16_SAMPLES],
        }
    }

    fn clear(&mut self) {
        self.occupied = false;
        self.len = 0;
        self.muted = false;
    }
}

/// Adaptive jitter buffer and packet loss concealer.
///
/// All reorder slots and PLC scratch buffers are pre-allocated at construction so
/// steady-state [`push_packet`](Self::push_packet) calls perform zero heap allocations.
pub struct JitterBuffer {
    config: JitterConfig,
    initialized: bool,
    session_id: u32,
    expected_seq: u32,
    highest_seq_in_window: u32,
    slots: Vec<ReorderSlot>,
    plc_scratch: Vec<f32>,
    last_good_tail: Vec<f32>,
    last_good_len: usize,
    last_output_sample: f32,
    consecutive_plc_frames: u32,

    // Arrival jitter tracking (RFC 3550 EWMA)
    last_arrival_secs: Option<f64>,
    last_arrival_seq: u32,
    jitter_secs: f64,
    target_ms: f32,

    // Counters
    packets_received: u64,
    packets_lost: u64,
    packets_reordered: u64,
    packets_duplicate_or_stale: u64,
    plc_frames_generated: u64,
}

impl JitterBuffer {
    /// Construct a new jitter buffer with pre-allocated reorder slots and scratch buffers.
    pub fn new(config: JitterConfig) -> Self {
        let min_ms = config.min_target_ms.max(10.0);
        let max_ms = config.max_target_ms.max(min_ms);
        let init_ms = config.initial_target_ms.clamp(min_ms, max_ms);
        let cfg = JitterConfig {
            min_target_ms: min_ms,
            max_target_ms: max_ms,
            initial_target_ms: init_ms,
            max_reorder_wait_frames: config.max_reorder_wait_frames.clamp(1, REORDER_SLOTS - 2),
            ..config
        };

        let mut slots = Vec::with_capacity(REORDER_SLOTS);
        for _ in 0..REORDER_SLOTS {
            slots.push(ReorderSlot::new());
        }

        Self {
            config: cfg,
            initialized: false,
            session_id: 0,
            expected_seq: 0,
            highest_seq_in_window: 0,
            slots,
            plc_scratch: vec![0.0; MAX_PCM16_SAMPLES],
            last_good_tail: vec![0.0; MAX_PCM16_SAMPLES],
            last_good_len: 0,
            last_output_sample: 0.0,
            consecutive_plc_frames: 0,
            last_arrival_secs: None,
            last_arrival_seq: 0,
            jitter_secs: 0.0,
            target_ms: init_ms,
            packets_received: 0,
            packets_lost: 0,
            packets_reordered: 0,
            packets_duplicate_or_stale: 0,
            plc_frames_generated: 0,
        }
    }

    /// Reset all state (called on disconnect or new session).
    pub fn reset(&mut self) {
        self.initialized = false;
        self.session_id = 0;
        self.expected_seq = 0;
        self.highest_seq_in_window = 0;
        for slot in &mut self.slots {
            slot.clear();
        }
        self.last_good_len = 0;
        self.last_output_sample = 0.0;
        self.consecutive_plc_frames = 0;
        self.last_arrival_secs = None;
        self.last_arrival_seq = 0;
        self.jitter_secs = 0.0;
        self.target_ms = self.config.initial_target_ms;
    }

    /// Reset counters as well as runtime state.
    pub fn reset_all(&mut self) {
        self.reset();
        self.packets_received = 0;
        self.packets_lost = 0;
        self.packets_reordered = 0;
        self.packets_duplicate_or_stale = 0;
        self.plc_frames_generated = 0;
    }

    /// Current adaptive target buffer depth in milliseconds (clamped to `[min_target_ms, max_target_ms]`).
    #[inline]
    pub fn target_buffer_ms(&self) -> f32 {
        self.target_ms
    }

    /// Current adaptive target buffer depth converted to input samples.
    #[inline]
    pub fn target_buffer_samples(&self) -> usize {
        ((self.target_ms as f64 / 1000.0) * f64::from(self.config.sample_rate)).round() as usize
    }

    /// Snapshot of jitter buffer telemetry counters.
    pub fn stats(&self) -> JitterStats {
        JitterStats {
            packets_received: self.packets_received,
            packets_lost: self.packets_lost,
            packets_reordered: self.packets_reordered,
            packets_duplicate_or_stale: self.packets_duplicate_or_stale,
            plc_frames_generated: self.plc_frames_generated,
            jitter_ms: (self.jitter_secs * 1000.0) as f32,
            target_buffer_ms: self.target_ms,
        }
    }

    /// Feed an incoming decoded `Audio` packet into the jitter buffer.
    ///
    /// Every contiguous ready frame (and any PLC concealment frames required to bridge
    /// lost packets) is emitted in sequence order via `emit_frame`.
    pub fn push_packet(&mut self, incoming: IncomingFrame<'_>, mut emit_frame: impl FnMut(&[f32])) {
        let IncomingFrame {
            session_id,
            seq,
            sample_rate,
            samples,
            muted,
            arrival_secs,
        } = incoming;
        let len = samples.len().min(MAX_PCM16_SAMPLES);
        if len == 0 {
            return;
        }

        if sample_rate >= 8_000 {
            self.config.sample_rate = sample_rate;
        }
        self.config.frame_samples = len;

        // Detect new session -> reset reorder state cleanly
        if !self.initialized || self.session_id != session_id {
            self.reset();
            self.initialized = true;
            self.session_id = session_id;
            self.expected_seq = seq;
            self.highest_seq_in_window = seq;
        }

        self.packets_received += 1;
        self.update_arrival_jitter(seq, arrival_secs);

        let delta = seq.wrapping_sub(self.expected_seq) as i32;

        if delta < 0 {
            // Stale or duplicate packet behind playout cursor
            self.packets_duplicate_or_stale += 1;
            return;
        }

        if delta == 0 {
            // Exact next expected frame! Emit immediately (with recovery crossfade if needed).
            self.emit_real_frame(samples[..len].iter().copied(), len, muted, &mut emit_frame);
            self.expected_seq = self.expected_seq.wrapping_add(1);
            if (self.highest_seq_in_window.wrapping_sub(self.expected_seq) as i32) < 0 {
                self.highest_seq_in_window = self.expected_seq;
            }
            self.drain_ready_slots(&mut emit_frame);
            return;
        }

        let udelta = delta as usize;
        if udelta >= REORDER_SLOTS {
            // Huge forward jump (burst loss > window or sender restart):
            // conceal up to 4 frames to smooth audio, then resync cursor directly to `seq`.
            let lost_count = udelta as u64;
            self.packets_lost += lost_count;
            for slot in &mut self.slots {
                slot.clear();
            }
            let conceal_frames = udelta.min(4);
            for _ in 0..conceal_frames {
                self.emit_plc_frame(&mut emit_frame);
            }
            self.expected_seq = seq.wrapping_add(1);
            self.highest_seq_in_window = self.expected_seq;
            self.emit_real_frame(samples[..len].iter().copied(), len, muted, &mut emit_frame);
            return;
        }

        // Out-of-order early packet within reorder window: store in slot
        let slot_idx = (seq as usize) % REORDER_SLOTS;
        if self.slots[slot_idx].occupied && self.slots[slot_idx].seq == seq {
            self.packets_duplicate_or_stale += 1;
            return;
        }

        self.packets_reordered += 1;
        {
            let slot = &mut self.slots[slot_idx];
            slot.occupied = true;
            slot.seq = seq;
            slot.len = len;
            slot.muted = muted;
            slot.samples[..len].copy_from_slice(&samples[..len]);
        }

        if (seq.wrapping_sub(self.highest_seq_in_window) as i32) > 0 {
            self.highest_seq_in_window = seq;
        }

        // If packets ahead exceed max_reorder_wait_frames, declare missing packet(s) lost
        // and emit PLC so latency stays low and buffered future packets can drain.
        while (self.highest_seq_in_window.wrapping_sub(self.expected_seq) as i32)
            >= self.config.max_reorder_wait_frames as i32
        {
            let next_idx = (self.expected_seq as usize) % REORDER_SLOTS;
            if self.slots[next_idx].occupied && self.slots[next_idx].seq == self.expected_seq {
                self.drain_ready_slots(&mut emit_frame);
            } else {
                self.packets_lost += 1;
                self.emit_plc_frame(&mut emit_frame);
                self.expected_seq = self.expected_seq.wrapping_add(1);
                self.drain_ready_slots(&mut emit_frame);
            }
        }
    }

    /// Drain contiguous buffered frames starting from `expected_seq`.
    fn drain_ready_slots(&mut self, emit_frame: &mut impl FnMut(&[f32])) {
        loop {
            let idx = (self.expected_seq as usize) % REORDER_SLOTS;
            if !self.slots[idx].occupied || self.slots[idx].seq != self.expected_seq {
                break;
            }
            let len = self.slots[idx].len;
            let muted = self.slots[idx].muted;
            // Copy into plc_scratch temporarily so we don't hold a borrow on `self.slots`
            self.plc_scratch[..len].copy_from_slice(&self.slots[idx].samples[..len]);
            self.slots[idx].clear();
            self.expected_seq = self.expected_seq.wrapping_add(1);

            self.apply_recovery_and_emit_scratch(len, muted, emit_frame);
        }
    }

    fn emit_real_frame(
        &mut self,
        iter: impl Iterator<Item = f32>,
        len: usize,
        muted: bool,
        emit_frame: &mut impl FnMut(&[f32]),
    ) {
        for (dst, s) in self.plc_scratch[..len].iter_mut().zip(iter) {
            *dst = if muted || !s.is_finite() { 0.0 } else { s };
        }
        self.apply_recovery_and_emit_scratch(len, muted, emit_frame);
    }

    fn apply_recovery_and_emit_scratch(
        &mut self,
        len: usize,
        muted: bool,
        emit_frame: &mut impl FnMut(&[f32]),
    ) {
        if muted {
            self.plc_scratch[..len].fill(0.0);
        }

        // Crossfade smoothly over 16 samples if recovering from PLC
        if self.consecutive_plc_frames > 0 {
            let fade_len = RECOVERY_CROSSFADE_SAMPLES.min(len);
            let start = self.last_output_sample;
            for (i, sample) in self.plc_scratch[..fade_len].iter_mut().enumerate() {
                let alpha = (i + 1) as f32 / (fade_len as f32);
                *sample = start * (1.0 - alpha) + (*sample) * alpha;
            }
            self.consecutive_plc_frames = 0;
        }

        self.last_good_tail[..len].copy_from_slice(&self.plc_scratch[..len]);
        self.last_good_len = len;
        if len > 0 {
            self.last_output_sample = self.plc_scratch[len - 1];
        }
        emit_frame(&self.plc_scratch[..len]);
    }

    /// Generate one smooth PLC frame into `plc_scratch` and emit it.
    fn emit_plc_frame(&mut self, emit_frame: &mut impl FnMut(&[f32])) {
        let len = self.config.frame_samples.clamp(1, MAX_PCM16_SAMPLES);
        self.plc_frames_generated += 1;
        self.consecutive_plc_frames = self.consecutive_plc_frames.saturating_add(1);

        if self.consecutive_plc_frames > 5 || self.last_good_len == 0 {
            // Smooth exponential fade from last_output_sample down to silence
            let mut val = self.last_output_sample;
            for dst in &mut self.plc_scratch[..len] {
                val *= 0.96;
                if val.abs() < 1e-6 {
                    val = 0.0;
                }
                *dst = val;
            }
            self.last_output_sample = val;
        } else {
            // Attenuated fade-out envelope starting continuously from `last_output_sample`
            // using a gentle reverse-mirrored tail blend so there are zero step clicks.
            let base_atten = 0.65_f32.powi(self.consecutive_plc_frames as i32);
            let tail_len = self.last_good_len;
            let start = self.last_output_sample;
            for (i, dst) in self.plc_scratch[..len].iter_mut().enumerate() {
                let frac = i as f32 / len as f32;
                // Mirror-read previous good frame backwards from its end for continuity
                let mirror_idx = tail_len.saturating_sub(1 + (i % tail_len));
                let mirrored = self.last_good_tail[mirror_idx];
                let env = base_atten * (1.0 - 0.5 * frac);
                // Blend first 16 samples from exact last_output_sample for click-free start
                let sample = mirrored * env;
                *dst = if i < RECOVERY_CROSSFADE_SAMPLES {
                    let a = (i + 1) as f32 / RECOVERY_CROSSFADE_SAMPLES as f32;
                    start * (1.0 - a) + sample * a
                } else {
                    sample
                };
            }
            self.last_output_sample = self.plc_scratch[len - 1];
        }

        emit_frame(&self.plc_scratch[..len]);
    }

    fn update_arrival_jitter(&mut self, seq: u32, arrival_secs: f64) {
        if !arrival_secs.is_finite() {
            return;
        }
        if let Some(prev_time) = self.last_arrival_secs {
            let seq_delta = seq.wrapping_sub(self.last_arrival_seq) as i32;
            if seq_delta > 0 && seq_delta <= 8 {
                let frame_dur = self.config.frame_samples as f64
                    / f64::from(self.config.sample_rate.max(8_000));
                let expected_dt = f64::from(seq_delta) * frame_dur;
                let actual_dt = (arrival_secs - prev_time).max(0.0);
                let transit_diff = (actual_dt - expected_dt).abs().min(0.25);
                // RFC 3550 EWMA smoothing factor 1/16
                self.jitter_secs += (transit_diff - self.jitter_secs) / 16.0;

                let jitter_ms = (self.jitter_secs * 1000.0) as f32;
                let desired = (self.config.min_target_ms + 3.0 * jitter_ms)
                    .clamp(self.config.min_target_ms, self.config.max_target_ms);
                if desired > self.target_ms {
                    // React quickly to jitter spikes
                    self.target_ms += 0.35 * (desired - self.target_ms);
                } else {
                    // Relax gently when network stabilizes
                    self.target_ms += 0.02 * (desired - self.target_ms);
                }
                self.target_ms = self
                    .target_ms
                    .clamp(self.config.min_target_ms, self.config.max_target_ms);
            }
        }
        self.last_arrival_secs = Some(arrival_secs);
        self.last_arrival_seq = seq;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f32::consts::TAU;

    fn make_frame(seq: u32, len: usize) -> Vec<f32> {
        let base = (seq as usize) * len;
        (0..len)
            .map(|i| (TAU * 440.0 * ((base + i) as f32) / 48_000.0).sin() * 0.5)
            .collect()
    }

    #[test]
    fn normal_stream_emits_exact_samples_with_zero_loss() {
        let mut jb = JitterBuffer::new(JitterConfig::default());
        let mut emitted = Vec::new();
        for seq in 0..100u32 {
            let frame = make_frame(seq, 480);
            jb.push_packet(
                IncomingFrame {
                    session_id: 1,
                    seq,
                    sample_rate: 48_000,
                    samples: &frame,
                    muted: false,
                    arrival_secs: seq as f64 * 0.01,
                },
                |f| {
                    emitted.extend_from_slice(f);
                },
            );
        }
        let stats = jb.stats();
        assert_eq!(stats.packets_received, 100);
        assert_eq!(stats.packets_lost, 0);
        assert_eq!(stats.packets_reordered, 0);
        assert_eq!(stats.plc_frames_generated, 0);
        assert_eq!(emitted.len(), 100 * 480);
        assert!(stats.jitter_ms < 0.5);
        assert!(stats.target_buffer_ms >= DEFAULT_MIN_TARGET_MS);
        assert!(stats.target_buffer_ms <= DEFAULT_MAX_TARGET_MS);
    }

    #[test]
    fn reorders_out_of_order_and_drops_duplicates() {
        let mut jb = JitterBuffer::new(JitterConfig::default());
        let mut emitted_frames = 0usize;

        // Send order: 0, 2, 1 (reordered!), 2 (duplicate!), 3, 4, 3 (stale!)
        let order = [0u32, 2, 1, 2, 3, 4, 3];
        for (i, &seq) in order.iter().enumerate() {
            let frame = make_frame(seq, 480);
            jb.push_packet(
                IncomingFrame {
                    session_id: 42,
                    seq,
                    sample_rate: 48_000,
                    samples: &frame,
                    muted: false,
                    arrival_secs: i as f64 * 0.01,
                },
                |f| {
                    assert_eq!(f.len(), 480);
                    emitted_frames += 1;
                },
            );
        }

        let stats = jb.stats();
        assert_eq!(stats.packets_lost, 0);
        assert_eq!(stats.packets_reordered, 1);
        assert_eq!(stats.packets_duplicate_or_stale, 2);
        assert_eq!(emitted_frames, 5);
    }

    #[test]
    fn random_packet_loss_triggers_smooth_plc_without_clicks_or_nans() {
        let mut jb = JitterBuffer::new(JitterConfig::default());
        let mut emitted = Vec::new();
        // Deterministic ~12% packet loss pattern (every 8th packet dropped + a double loss)
        for seq in 0..200u32 {
            if seq % 8 == 3 || seq == 50 || seq == 51 {
                continue;
            }
            let frame = make_frame(seq, 480);
            jb.push_packet(
                IncomingFrame {
                    session_id: 7,
                    seq,
                    sample_rate: 48_000,
                    samples: &frame,
                    muted: false,
                    arrival_secs: seq as f64 * 0.01,
                },
                |f| {
                    emitted.extend_from_slice(f);
                },
            );
        }

        let stats = jb.stats();
        assert!(
            stats.packets_lost >= 25,
            "expected ~27 lost packets, got {}",
            stats.packets_lost
        );
        assert_eq!(stats.plc_frames_generated, stats.packets_lost);
        assert!(emitted.iter().all(|s| s.is_finite() && s.abs() <= 1.0));

        // Verify no massive single-sample step discontinuities (clicks)
        let mut max_diff = 0.0_f32;
        for w in emitted.windows(2) {
            max_diff = max_diff.max((w[1] - w[0]).abs());
        }
        assert!(
            max_diff < 0.25,
            "PLC introduced large discontinuity step: {max_diff}"
        );
    }

    #[test]
    fn burst_jitter_adapts_target_depth_within_bounds() {
        let mut jb = JitterBuffer::new(JitterConfig::default());
        let mut t = 0.0_f64;
        for seq in 0..120u32 {
            // Alternate fast/slow arrivals to simulate 18 ms Wi-Fi jitter bursts
            let delta = if seq % 2 == 0 { 0.002 } else { 0.018 };
            t += delta;
            let frame = make_frame(seq, 480);
            jb.push_packet(
                IncomingFrame {
                    session_id: 9,
                    seq,
                    sample_rate: 48_000,
                    samples: &frame,
                    muted: false,
                    arrival_secs: t,
                },
                |_| {},
            );
        }
        let stats = jb.stats();
        assert!(
            stats.jitter_ms > 5.0,
            "expected jitter > 5 ms, got {}",
            stats.jitter_ms
        );
        assert!(
            stats.target_buffer_ms > DEFAULT_INITIAL_TARGET_MS,
            "expected target depth to grow under burst jitter, got {}",
            stats.target_buffer_ms
        );
        assert!(stats.target_buffer_ms <= DEFAULT_MAX_TARGET_MS);
    }

    #[test]
    fn session_change_resets_sequence_tracking() {
        let mut jb = JitterBuffer::new(JitterConfig::default());
        let frame = make_frame(0, 480);
        for seq in 100..110u32 {
            jb.push_packet(
                IncomingFrame {
                    session_id: 1,
                    seq,
                    sample_rate: 48_000,
                    samples: &frame,
                    muted: false,
                    arrival_secs: seq as f64 * 0.01,
                },
                |_| {},
            );
        }
        // New session restarts seq at 0
        let mut count = 0usize;
        for seq in 0..10u32 {
            jb.push_packet(
                IncomingFrame {
                    session_id: 2,
                    seq,
                    sample_rate: 48_000,
                    samples: &frame,
                    muted: false,
                    arrival_secs: 5.0 + seq as f64 * 0.01,
                },
                |_| {
                    count += 1;
                },
            );
        }
        assert_eq!(count, 10);
        assert_eq!(jb.stats().packets_lost, 0);
    }
}
