//! Core real-time audio streaming primitives for DroidToMac Mic.
//!
//! Combines a wait-free SPSC ring buffer ([`ring`]), an adaptive jitter buffer
//! with packet reordering and PLC ([`jitter`]), a PI/EMA clock drift compensator
//! with cubic Hermite fractional resampling ([`drift`]), and click-free gain,
//! mute, soft clipping, and atomic RMS/Peak metering ([`dsp`]).

pub mod drift;
pub mod dsp;
pub mod jitter;
pub mod ring;

pub use drift::{DriftController, DriftResampler, ResampleBlockStats, DEFAULT_MAX_DRIFT_ADJUST};
pub use dsp::{
    db_to_linear, linear_to_dbfs, soft_clip, AtomicAudioControls, AtomicLevelMeter,
    GainMuteProcessor, LevelSnapshot, MAX_GAIN, MIN_DBFS,
};
pub use jitter::{
    IncomingFrame, JitterBuffer, JitterConfig, JitterStats, DEFAULT_INITIAL_TARGET_MS,
    DEFAULT_MAX_REORDER_WAIT_FRAMES, DEFAULT_MAX_TARGET_MS, DEFAULT_MIN_TARGET_MS, REORDER_SLOTS,
};
pub use ring::{audio_ring_buffer, AudioRingConsumer, AudioRingProducer};

#[cfg(test)]
mod integration_tests {
    use super::*;
    use std::f32::consts::TAU;

    /// Full end-to-end simulation combining jitter buffer, packet loss, out-of-order
    /// delivery, +100 ppm clock drift, ring buffer, Hermite resampler, gain/mute,
    /// and atomic level metering.
    #[test]
    fn full_pipeline_loss_reorder_and_drift_stays_bounded() {
        let sample_rate = 48_000u32;
        let frame_samples = 480usize;
        let mut jb = JitterBuffer::new(JitterConfig::default());
        let (mut prod, mut cons) = audio_ring_buffer(12_000);
        let mut resampler = DriftResampler::new(sample_rate, sample_rate);
        let mut gain_proc = GainMuteProcessor::new(sample_rate, 1.0);
        let meter = AtomicLevelMeter::new();

        // Simulate 15 seconds (1500 frames) with +100 ppm sender drift, 5% loss, and occasional reorder
        let drift_factor = 1.0 + 100e-6;
        let mut sender_time = 0.0_f64;
        let mut consumer_time = 0.0_f64;
        let mut held_packet: Option<(u32, Vec<f32>)> = None;
        let mut out_block = vec![0.0f32; 240]; // 5ms CoreAudio callback blocks
        let mut max_fill = 0usize;

        for seq in 0..1_500u32 {
            // Advance sender clock by 10ms / drift_factor (faster sender)
            sender_time += 0.01 / drift_factor;

            // 5% deterministic packet loss
            let dropped = seq > 10 && seq % 20 == 7;
            if !dropped {
                let frame: Vec<f32> = (0..frame_samples)
                    .map(|i| {
                        let idx = (seq as usize) * frame_samples + i;
                        (TAU * 440.0 * (idx as f32) / sample_rate as f32).sin() * 0.6
                    })
                    .collect();

                // Hold every 37th packet for 1 frame to create out-of-order delivery
                if seq > 10 && seq % 37 == 5 && held_packet.is_none() {
                    held_packet = Some((seq, frame));
                } else {
                    jb.push_packet(
                        IncomingFrame {
                            session_id: 1,
                            seq,
                            sample_rate,
                            samples: &frame,
                            muted: false,
                            arrival_secs: sender_time,
                        },
                        |out| {
                            let _ = prod.push_slice(out);
                        },
                    );
                    if let Some((h_seq, h_frame)) = held_packet.take() {
                        jb.push_packet(
                            IncomingFrame {
                                session_id: 1,
                                seq: h_seq,
                                sample_rate,
                                samples: &h_frame,
                                muted: false,
                                arrival_secs: sender_time + 0.001,
                            },
                            |out| {
                                let _ = prod.push_slice(out);
                            },
                        );
                    }
                }
            }

            // Advance consumer audio callback in 5 ms blocks up to sender_time
            while consumer_time + 0.005 <= sender_time {
                consumer_time += 0.005;
                let target_samples = jb.target_buffer_samples();
                let _stats = resampler.pull_block(&mut cons, &mut out_block, target_samples, true);
                gain_proc.process_block(&mut out_block, 1.0, false);
                meter.update_f32(&out_block);
                assert!(out_block
                    .iter()
                    .all(|s| s.is_finite() && (-1.0..=1.0).contains(s)));
                max_fill = max_fill.max(cons.filled_slots());
            }
        }

        let jstats = jb.stats();
        assert!(jstats.packets_lost > 0);
        assert!(jstats.packets_reordered > 0);
        assert!(max_fill < 6_000, "ring fill grew too high: {max_fill}");
        assert!(meter.rms_linear() > 0.1, "expected audible output RMS");
    }
}
