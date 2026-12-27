//! Real-time safe audio DSP utilities: gain/mute ramping, soft clipping,
//! and lock-free atomic RMS/Peak level metering.

use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};

/// Floor value in dBFS returned for silence (`linear <= 10^(-96/20)`).
pub const MIN_DBFS: f32 = -96.0;

/// Maximum supported linear gain factor (roughly +12 dB).
pub const MAX_GAIN: f32 = 4.0;

/// Convert a linear amplitude (`>= 0.0`) to decibels relative to full scale (`dBFS`).
#[inline]
pub fn linear_to_dbfs(linear: f32) -> f32 {
    if !linear.is_finite() || linear <= 1.584_893_2e-5 {
        MIN_DBFS
    } else {
        (20.0 * linear.log10()).clamp(MIN_DBFS, 0.0)
    }
}

/// Convert a decibel gain offset (`dB`) to a linear multiplier.
#[inline]
pub fn db_to_linear(db: f32) -> f32 {
    if !db.is_finite() {
        1.0
    } else {
        10.0_f32.powf(db / 20.0)
    }
}

/// Soft-clip an audio sample cleanly into `[-1.0, 1.0]`.
///
/// Linear below `|x| <= 0.9`, with a smooth `tanh` knee approaching `±1.0` above `0.9`
/// so elevated gain avoids harsh digital clipping while guaranteeing output stays in `[-1.0, 1.0]`.
#[inline]
pub fn soft_clip(x: f32) -> f32 {
    if !x.is_finite() {
        return 0.0;
    }
    const KNEE: f32 = 0.9;
    const HEADROOM: f32 = 1.0 - KNEE;
    let abs = x.abs();
    if abs <= KNEE {
        x
    } else {
        let excess = (abs - KNEE) / HEADROOM;
        let shaped = KNEE + HEADROOM * excess.tanh();
        shaped.copysign(x).clamp(-1.0, 1.0)
    }
}

/// Shared atomic controls for gain and mute, readable from the real-time callback
/// and writable from UI/FFI threads without locks.
pub struct AtomicAudioControls {
    gain_bits: AtomicU32,
    muted: AtomicBool,
}

impl Default for AtomicAudioControls {
    fn default() -> Self {
        Self::new(1.0, false)
    }
}

impl AtomicAudioControls {
    pub fn new(initial_gain: f32, initial_muted: bool) -> Self {
        let clamped = sanitize_gain(initial_gain);
        Self {
            gain_bits: AtomicU32::new(clamped.to_bits()),
            muted: AtomicBool::new(initial_muted),
        }
    }

    #[inline]
    pub fn set_gain(&self, gain: f32) {
        let clamped = sanitize_gain(gain);
        self.gain_bits.store(clamped.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    pub fn gain(&self) -> f32 {
        f32::from_bits(self.gain_bits.load(Ordering::Relaxed))
    }

    #[inline]
    pub fn set_muted(&self, muted: bool) {
        self.muted.store(muted, Ordering::Relaxed);
    }

    #[inline]
    pub fn is_muted(&self) -> bool {
        self.muted.load(Ordering::Relaxed)
    }
}

#[inline]
fn sanitize_gain(gain: f32) -> f32 {
    if gain.is_finite() {
        gain.clamp(0.0, MAX_GAIN)
    } else {
        1.0
    }
}

/// Click-free gain & mute ramp processor with soft clipping.
///
/// Smooths gain transitions linearly over ~5 ms so toggling mute or moving
/// a gain slider never introduces audible pops or zipper noise.
#[derive(Debug, Clone)]
pub struct GainMuteProcessor {
    current_gain: f32,
    max_step_per_sample: f32,
}

impl GainMuteProcessor {
    /// Create a processor for the given output sample rate.
    pub fn new(sample_rate: u32, initial_gain: f32) -> Self {
        let ramp_samples = ((f32::from(sample_rate.min(192_000) as u16) * 0.005).max(16.0))
            .max((sample_rate as f32 * 0.005).max(16.0));
        Self {
            current_gain: sanitize_gain(initial_gain),
            max_step_per_sample: 1.0 / ramp_samples,
        }
    }

    /// Return the current smoothed linear gain value.
    #[inline]
    pub fn current_gain(&self) -> f32 {
        self.current_gain
    }

    /// Process a single sample toward `(target_gain, muted)`, applying soft clipping.
    #[inline]
    pub fn process_sample(&mut self, input: f32, target_gain: f32, muted: bool) -> f32 {
        let target = if muted {
            0.0
        } else {
            sanitize_gain(target_gain)
        };
        let diff = target - self.current_gain;
        // Scale ramp step so larger gain moves still finish in ~5ms.
        let step = self.max_step_per_sample * target.max(self.current_gain).max(1.0);
        if diff.abs() <= step {
            self.current_gain = target;
        } else {
            self.current_gain += step.copysign(diff);
        }
        soft_clip(input * self.current_gain)
    }

    /// Process a buffer of mono samples in place.
    pub fn process_block(&mut self, samples: &mut [f32], target_gain: f32, muted: bool) {
        for s in samples.iter_mut() {
            *s = self.process_sample(*s, target_gain, muted);
        }
    }
}

/// Snapshot of RMS and Peak audio levels.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LevelSnapshot {
    pub rms: f32,
    pub peak: f32,
    pub rms_dbfs: f32,
    pub peak_dbfs: f32,
}

/// Lock-free atomic RMS & Peak level meter safe to update from a real-time audio callback
/// and read from UI/telemetry threads concurrently.
pub struct AtomicLevelMeter {
    rms_bits: AtomicU32,
    peak_bits: AtomicU32,
}

impl Default for AtomicLevelMeter {
    fn default() -> Self {
        Self::new()
    }
}

impl AtomicLevelMeter {
    pub fn new() -> Self {
        Self {
            rms_bits: AtomicU32::new(0.0_f32.to_bits()),
            peak_bits: AtomicU32::new(0.0_f32.to_bits()),
        }
    }

    /// Compute block RMS & Peak from normalized `f32` samples and publish atomically.
    pub fn update_f32(&self, samples: &[f32]) -> (f32, f32) {
        if samples.is_empty() {
            return (self.rms_linear(), self.peak_linear());
        }
        let mut sum_sq = 0.0_f64;
        let mut peak = 0.0_f32;
        for &s in samples {
            if s.is_finite() {
                let a = s.abs().min(1.0);
                if a > peak {
                    peak = a;
                }
                sum_sq += f64::from(a) * f64::from(a);
            }
        }
        let rms = ((sum_sq / samples.len() as f64).sqrt() as f32).clamp(0.0, 1.0);
        self.store(rms, peak);
        (rms, peak)
    }

    /// Compute block RMS & Peak from `i16` PCM16 samples and publish atomically.
    pub fn update_pcm16(&self, samples: &[i16]) -> (f32, f32) {
        if samples.is_empty() {
            return (self.rms_linear(), self.peak_linear());
        }
        const INV_SCALE: f64 = 1.0 / 32768.0;
        let mut sum_sq = 0.0_f64;
        let mut peak = 0.0_f32;
        for &s in samples {
            let v = (f64::from(s) * INV_SCALE).abs().min(1.0);
            let vf = v as f32;
            if vf > peak {
                peak = vf;
            }
            sum_sq += v * v;
        }
        let rms = ((sum_sq / samples.len() as f64).sqrt() as f32).clamp(0.0, 1.0);
        self.store(rms, peak);
        (rms, peak)
    }

    /// Publish explicit RMS and Peak linear values (`0.0..=1.0`).
    #[inline]
    pub fn store(&self, rms: f32, peak: f32) {
        let rms_c = if rms.is_finite() {
            rms.clamp(0.0, 1.0)
        } else {
            0.0
        };
        let peak_c = if peak.is_finite() {
            peak.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.rms_bits.store(rms_c.to_bits(), Ordering::Relaxed);
        self.peak_bits.store(peak_c.to_bits(), Ordering::Relaxed);
    }

    /// Reset meter levels to silence (`0.0`).
    #[inline]
    pub fn reset(&self) {
        self.store(0.0, 0.0);
    }

    #[inline]
    pub fn rms_linear(&self) -> f32 {
        f32::from_bits(self.rms_bits.load(Ordering::Relaxed))
    }

    #[inline]
    pub fn peak_linear(&self) -> f32 {
        f32::from_bits(self.peak_bits.load(Ordering::Relaxed))
    }

    #[inline]
    pub fn rms_dbfs(&self) -> f32 {
        linear_to_dbfs(self.rms_linear())
    }

    #[inline]
    pub fn peak_dbfs(&self) -> f32 {
        linear_to_dbfs(self.peak_linear())
    }

    #[inline]
    pub fn snapshot(&self) -> LevelSnapshot {
        let rms = self.rms_linear();
        let peak = self.peak_linear();
        LevelSnapshot {
            rms,
            peak,
            rms_dbfs: linear_to_dbfs(rms),
            peak_dbfs: linear_to_dbfs(peak),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f32::consts::TAU;

    #[test]
    fn level_meter_silence_and_full_scale_sine() {
        let meter = AtomicLevelMeter::new();

        // Silence
        let silence = vec![0.0f32; 480];
        let (rms, peak) = meter.update_f32(&silence);
        assert_eq!(rms, 0.0);
        assert_eq!(peak, 0.0);
        assert_eq!(meter.rms_dbfs(), MIN_DBFS);
        assert_eq!(meter.peak_dbfs(), MIN_DBFS);

        // Full-scale 1 kHz sine wave over 480 samples (exact 10 periods at 48 kHz)
        let sine: Vec<f32> = (0..480)
            .map(|i| (TAU * 1000.0 * (i as f32) / 48_000.0).sin())
            .collect();
        let (rms, peak) = meter.update_f32(&sine);
        assert!((peak - 1.0).abs() < 1e-3, "peak={peak}");
        assert!(
            (rms - std::f32::consts::FRAC_1_SQRT_2).abs() < 1e-3,
            "rms={rms}"
        );
        assert!((meter.peak_dbfs() - 0.0).abs() < 0.05);
        assert!((meter.rms_dbfs() - (-3.0103)).abs() < 0.05);
    }

    #[test]
    fn level_meter_pcm16_matches_f32() {
        let meter = AtomicLevelMeter::new();
        let pcm: Vec<i16> = (0..480)
            .map(|i| ((TAU * 1000.0 * (i as f32) / 48_000.0).sin() * 16384.0) as i16)
            .collect();
        let (rms, peak) = meter.update_pcm16(&pcm);
        assert!((peak - 0.5).abs() < 0.01);
        assert!((rms - 0.5 * std::f32::consts::FRAC_1_SQRT_2).abs() < 0.01);
    }

    #[test]
    fn gain_mute_ramp_is_smooth_and_clamped() {
        let mut proc = GainMuteProcessor::new(48_000, 1.0);
        let mut buf = vec![0.5f32; 480];

        // Mute ramp should decay smoothly without abrupt jump on sample 0
        proc.process_block(&mut buf, 1.0, true);
        assert!(
            buf[0] > 0.45,
            "first sample should ramp smoothly, got {}",
            buf[0]
        );
        assert_eq!(buf[479], 0.0, "should reach silence well within 10ms");

        // Unmute ramp back to 2.0 gain (0.5 * 2.0 = 1.0, soft clipped <= 1.0)
        let mut buf2 = vec![0.8f32; 480];
        proc.process_block(&mut buf2, 2.0, false);
        assert!(
            buf2[0] < 0.05,
            "unmute should start near 0, got {}",
            buf2[0]
        );
        for &s in &buf2 {
            assert!(s.is_finite() && (-1.0..=1.0).contains(&s));
        }
        assert!(buf2[479] > 0.95 && buf2[479] <= 1.0);
    }

    #[test]
    fn db_helpers_round_trip() {
        assert!((db_to_linear(0.0) - 1.0).abs() < 1e-6);
        assert!((db_to_linear(6.0206) - 2.0).abs() < 1e-3);
        assert!((linear_to_dbfs(0.5) - (-6.0206)).abs() < 1e-3);
    }
}
