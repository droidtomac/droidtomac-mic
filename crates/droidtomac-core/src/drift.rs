//! Clock drift compensation (EMA + PI controller) and 4-point cubic Hermite
//! fractional resampler for real-time audio output callbacks.
//!
//! Operates with zero allocations and zero locks inside the CoreAudio callback.
//! Handles both crystal clock skew (e.g. ±100 ppm between Android and macOS)
//! and arbitrary nominal sample rate differences (e.g. 48 kHz -> 44.1 kHz).

use crate::ring::AudioRingConsumer;

/// Maximum fractional rate adjustment applied for clock drift compensation (±0.5% = ±5000 ppm).
pub const DEFAULT_MAX_DRIFT_ADJUST: f64 = 0.005;

/// PI + EMA controller that tracks ring buffer fill level and computes a gentle
/// fractional playback speed adjustment to prevent long-term underruns or latency creep.
#[derive(Debug, Clone)]
pub struct DriftController {
    input_sample_rate: f64,
    smoothed_fill: f64,
    initialized: bool,
    integral: f64,
    kp: f64,
    ki: f64,
    ema_tau_secs: f64,
    max_adjust: f64,
    last_adjust: f64,
}

impl DriftController {
    /// Create a critically-damped drift controller for `input_sample_rate` (Hz).
    pub fn new(input_sample_rate: u32) -> Self {
        let sr = f64::from(input_sample_rate.max(8_000));
        // Natural frequency ~0.45 rad/s, damping ratio ~1.1 (smooth, zero overshoot, inaudible pitch change)
        let omega_n = 0.45_f64;
        let zeta = 1.1_f64;
        Self {
            input_sample_rate: sr,
            smoothed_fill: 0.0,
            initialized: false,
            integral: 0.0,
            kp: (2.0 * zeta * omega_n) / sr,
            ki: (omega_n * omega_n) / sr,
            ema_tau_secs: 0.20,
            max_adjust: DEFAULT_MAX_DRIFT_ADJUST,
            last_adjust: 0.0,
        }
    }

    /// Reset internal smoothing and integrator state (call on new session / reconnect).
    pub fn reset(&mut self) {
        self.smoothed_fill = 0.0;
        self.initialized = false;
        self.integral = 0.0;
        self.last_adjust = 0.0;
    }

    /// Update the controller with the current ring buffer fill (in input samples),
    /// desired target fill (in input samples), and elapsed block duration `dt_secs`.
    ///
    /// Returns the fractional rate adjustment `adj` in `[-max_adjust, +max_adjust]`.
    /// Effective input-to-output step = `(input_rate / output_rate) * (1.0 + adj)`.
    pub fn update(
        &mut self,
        current_fill_samples: f64,
        target_fill_samples: f64,
        dt_secs: f64,
    ) -> f64 {
        if !current_fill_samples.is_finite()
            || !target_fill_samples.is_finite()
            || !dt_secs.is_finite()
            || dt_secs <= 0.0
        {
            return self.last_adjust;
        }

        if !self.initialized {
            self.smoothed_fill = current_fill_samples;
            self.initialized = true;
        } else {
            let alpha = (1.0 - (-dt_secs / self.ema_tau_secs).exp()).clamp(0.0, 1.0);
            self.smoothed_fill += alpha * (current_fill_samples - self.smoothed_fill);
        }

        // Positive error => buffer fuller than target => speed up consumer slightly.
        let error = self.smoothed_fill - target_fill_samples;
        let proportional = self.kp * error;

        // Conditional integration (anti-windup): only integrate if not pushing further past saturation.
        let next_integral =
            (self.integral + self.ki * error * dt_secs).clamp(-self.max_adjust, self.max_adjust);
        let raw = proportional + next_integral;
        if raw.abs() <= self.max_adjust || (raw.signum() != error.signum()) {
            self.integral = next_integral;
        }

        self.last_adjust = (proportional + self.integral).clamp(-self.max_adjust, self.max_adjust);
        self.last_adjust
    }

    /// Current drift adjustment expressed in parts-per-million (ppm).
    #[inline]
    pub fn drift_ppm(&self) -> i32 {
        (self.last_adjust * 1_000_000.0).round() as i32
    }

    /// Current EMA-smoothed fill level in input samples.
    #[inline]
    pub fn smoothed_fill_samples(&self) -> f64 {
        self.smoothed_fill
    }

    /// Input sample rate configured on this controller.
    #[inline]
    pub fn input_sample_rate(&self) -> f64 {
        self.input_sample_rate
    }
}

/// 4-point cubic Hermite interpolation between `y1` and `y2` at fractional position `t in [0, 1]`.
#[inline]
pub fn hermite_interp(y0: f32, y1: f32, y2: f32, y3: f32, t: f32) -> f32 {
    let c0 = y1;
    let c1 = 0.5 * (y2 - y0);
    let c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
    let c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);
    let out = ((c3 * t + c2) * t + c1) * t + c0;
    if out.is_finite() {
        out
    } else {
        0.0
    }
}

/// Result summary from pulling a block through [`DriftResampler`].
#[derive(Debug, Clone, Copy, Default)]
pub struct ResampleBlockStats {
    pub underrun_samples: u64,
    pub drift_ppm: i32,
    pub primed: bool,
}

/// Real-time fractional resampler with integrated clock drift compensation and
/// smooth underrun/disconnect fade-out.
pub struct DriftResampler {
    input_sample_rate: u32,
    output_sample_rate: u32,
    controller: DriftController,
    history: [f32; 4],
    frac: f64,
    primed: bool,
    fade_sample: f32,
}

impl DriftResampler {
    pub fn new(input_sample_rate: u32, output_sample_rate: u32) -> Self {
        let in_sr = input_sample_rate.max(8_000);
        let out_sr = output_sample_rate.max(8_000);
        Self {
            input_sample_rate: in_sr,
            output_sample_rate: out_sr,
            controller: DriftController::new(in_sr),
            history: [0.0; 4],
            frac: 0.0,
            primed: false,
            fade_sample: 0.0,
        }
    }

    /// Update the input sample rate if the remote sender changes rate.
    pub fn set_input_sample_rate(&mut self, input_sample_rate: u32) {
        let in_sr = input_sample_rate.max(8_000);
        if in_sr != self.input_sample_rate {
            self.input_sample_rate = in_sr;
            self.controller = DriftController::new(in_sr);
        }
    }

    /// Reset resampler and drift controller state (e.g. on disconnect/reconnect).
    pub fn reset(&mut self) {
        self.controller.reset();
        self.history = [0.0; 4];
        self.frac = 0.0;
        self.primed = false;
    }

    #[inline]
    pub fn is_primed(&self) -> bool {
        self.primed
    }

    #[inline]
    pub fn drift_ppm(&self) -> i32 {
        self.controller.drift_ppm()
    }

    /// Pull `out.len()` mono output samples from `consumer` at `output_sample_rate`.
    ///
    /// - When `connected == false`: smoothly fades out to silence and drains stale buffered audio.
    /// - While initial pre-buffering (`!primed`): waits until `consumer.filled_slots() >= target_fill_samples`
    ///   (minimum 4 samples) before starting playback, outputting silence until ready.
    /// - During steady playback: applies EMA+PI clock drift adjustment and cubic Hermite resampling.
    /// - On underrun: decays smoothly to silence rather than producing a hard click.
    pub fn pull_block(
        &mut self,
        consumer: &mut AudioRingConsumer,
        out: &mut [f32],
        target_fill_samples: usize,
        connected: bool,
    ) -> ResampleBlockStats {
        if out.is_empty() {
            return ResampleBlockStats {
                underrun_samples: 0,
                drift_ppm: self.controller.drift_ppm(),
                primed: self.primed,
            };
        }

        if !connected {
            if self.primed {
                self.reset();
            }
            consumer.clear();
            for s in out.iter_mut() {
                self.fade_sample *= 0.96;
                if self.fade_sample.abs() < 1e-6 {
                    self.fade_sample = 0.0;
                }
                *s = self.fade_sample;
            }
            return ResampleBlockStats {
                underrun_samples: 0,
                drift_ppm: 0,
                primed: false,
            };
        }

        let filled = consumer.filled_slots();
        let target = target_fill_samples.max(16);

        if !self.primed {
            if filled < target {
                for s in out.iter_mut() {
                    self.fade_sample *= 0.96;
                    if self.fade_sample.abs() < 1e-6 {
                        self.fade_sample = 0.0;
                    }
                    *s = self.fade_sample;
                }
                return ResampleBlockStats {
                    underrun_samples: 0,
                    drift_ppm: 0,
                    primed: false,
                };
            }
            // Prime 4-sample Hermite window
            self.history[0] = self.fade_sample;
            self.history[1] = consumer.pop_one().unwrap_or(0.0);
            self.history[2] = consumer.pop_one().unwrap_or(self.history[1]);
            self.history[3] = consumer.pop_one().unwrap_or(self.history[2]);
            self.frac = 0.0;
            self.primed = true;
        }

        // Guard against extreme latency buildup (e.g. OS paused callback briefly):
        // trim excess oldest samples if ring buffer exceeds 3x target + 40ms.
        let max_allowed_fill = target
            .saturating_mul(3)
            .saturating_add((self.input_sample_rate / 25) as usize);
        let filled_after_prime = consumer.filled_slots();
        if filled_after_prime > max_allowed_fill {
            let excess = filled_after_prime - target;
            consumer.discard(excess);
        }

        let current_fill = consumer.filled_slots() as f64;
        let dt_secs = out.len() as f64 / f64::from(self.output_sample_rate);
        let adjust = if current_fill > 0.0 {
            self.controller.update(current_fill, target as f64, dt_secs)
        } else {
            self.controller.last_adjust
        };

        let nominal_ratio = f64::from(self.input_sample_rate) / f64::from(self.output_sample_rate);
        let step = (nominal_ratio * (1.0 + adjust)).max(0.1);

        let mut underrun_samples: u64 = 0;

        for s in out.iter_mut() {
            let y = hermite_interp(
                self.history[0],
                self.history[1],
                self.history[2],
                self.history[3],
                self.frac as f32,
            );
            *s = y;
            self.fade_sample = y;

            self.frac += step;
            while self.frac >= 1.0 {
                self.frac -= 1.0;
                let next = match consumer.pop_one() {
                    Some(sample) => sample,
                    None => {
                        underrun_samples += 1;
                        // Smooth decay on underrun to avoid clicks/pops
                        let decayed = self.history[3] * 0.98;
                        if decayed.abs() < 1e-6 {
                            0.0
                        } else {
                            decayed
                        }
                    }
                };
                self.history[0] = self.history[1];
                self.history[1] = self.history[2];
                self.history[2] = self.history[3];
                self.history[3] = next;
            }
        }

        ResampleBlockStats {
            underrun_samples,
            drift_ppm: self.controller.drift_ppm(),
            primed: self.primed,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ring::audio_ring_buffer;
    use std::f32::consts::TAU;

    fn simulate_drift(drift_ppm: f64, duration_secs: f64) {
        let sample_rate = 48_000u32;
        let target_fill = 1_440usize; // 30 ms
        let (mut prod, mut cons) = audio_ring_buffer(12_000); // 250 ms
        let mut resampler = DriftResampler::new(sample_rate, sample_rate);

        let block = 240usize; // 5 ms consumer blocks
        let total_blocks = (duration_secs * (sample_rate as f64) / (block as f64)) as usize;

        // Producer emits at 48000 * (1 + drift_ppm * 1e-6)
        let mut prod_accum = 0.0_f64;
        let prod_per_block = (block as f64) * (1.0 + drift_ppm * 1e-6);
        let mut prod_phase: usize = 0;

        let mut min_fill_steady = usize::MAX;
        let mut max_fill_steady = 0usize;
        let mut steady_underruns = 0u64;
        let mut out = vec![0.0f32; block];

        for b in 0..total_blocks {
            prod_accum += prod_per_block;
            let to_push = prod_accum.floor() as usize;
            prod_accum -= to_push as f64;

            for _ in 0..to_push {
                let sample = (TAU * 440.0 * (prod_phase as f32) / sample_rate as f32).sin() * 0.5;
                prod_phase += 1;
                assert_eq!(
                    prod.push_slice(&[sample]),
                    1,
                    "ring buffer should never overflow"
                );
            }

            let stats = resampler.pull_block(&mut cons, &mut out, target_fill, true);
            for &s in &out {
                assert!(s.is_finite(), "NaN/inf produced during drift simulation");
            }

            // Check steady state after first 2 seconds
            if b > 400 {
                let fill = cons.filled_slots();
                min_fill_steady = min_fill_steady.min(fill);
                max_fill_steady = max_fill_steady.max(fill);
                steady_underruns += stats.underrun_samples;
            }
        }

        assert_eq!(
            steady_underruns, 0,
            "unexpected underruns at {drift_ppm} ppm"
        );
        // Buffer fill should stay tightly bounded around 1440 samples (±400 samples = ±8.3 ms)
        assert!(
            min_fill_steady >= 1_000 && max_fill_steady <= 1_900,
            "fill drifted out of bounds for {drift_ppm} ppm: [{min_fill_steady}, {max_fill_steady}]"
        );
        // Estimated drift should converge close to true drift_ppm
        let est = resampler.drift_ppm() as f64;
        assert!(
            (est - drift_ppm).abs() < 35.0,
            "drift estimate {est} ppm did not converge near {drift_ppm} ppm"
        );
    }

    #[test]
    fn handles_positive_100ppm_clock_drift() {
        simulate_drift(100.0, 30.0);
    }

    #[test]
    fn handles_negative_100ppm_clock_drift() {
        simulate_drift(-100.0, 30.0);
    }

    #[test]
    fn resamples_48khz_to_44100hz_cleanly() {
        let (mut prod, mut cons) = audio_ring_buffer(24_000);
        let mut resampler = DriftResampler::new(48_000, 44_100);

        // Push 100 ms of 48 kHz 1 kHz sine
        let input: Vec<f32> = (0..4_800)
            .map(|i| (TAU * 1000.0 * (i as f32) / 48_000.0).sin() * 0.8)
            .collect();
        assert_eq!(prod.push_slice(&input), input.len());

        // Pull 50 ms at 44.1 kHz (2205 samples)
        let mut out = vec![0.0f32; 2_205];
        let stats = resampler.pull_block(&mut cons, &mut out, 1_440, true);
        assert!(stats.primed);
        assert_eq!(stats.underrun_samples, 0);
        assert!(out.iter().all(|s| s.is_finite() && s.abs() <= 1.05));
        // Roughly 2400 input samples consumed, leaving ~2400 samples
        let remaining = cons.filled_slots();
        assert!(
            (2_200..=2_600).contains(&remaining),
            "remaining={remaining}"
        );
    }
}
