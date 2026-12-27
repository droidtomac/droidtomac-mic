//! CoreAudio output management via `cpal`, with strict BlackHole 2ch default
//! selection (never silently falling back to built-in speakers).

use crate::telemetry::{EngineError, SharedTelemetry};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{Device, SampleFormat, Stream, StreamConfig, SupportedStreamConfig};
use droidtomac_core::{AudioRingConsumer, DriftResampler, GainMuteProcessor};
use droidtomac_protocol::DEFAULT_SAMPLE_RATE;
#[cfg(feature = "test-null-audio")]
use std::sync::atomic::AtomicBool;
use std::sync::atomic::Ordering;
use std::sync::{mpsc, Arc};
use std::thread::{self, JoinHandle};
#[cfg(feature = "test-null-audio")]
use std::time::Duration;

/// Sentinel device name accepted ONLY when the `test-null-audio` feature is enabled
/// (dev-dependencies / integration tests on headless CI runners without BlackHole 2ch).
/// Never compiled into release or production builds.
#[cfg(feature = "test-null-audio")]
pub const TEST_NULL_AUDIO_DEVICE: &str = "__droidtomac_test_null_audio__";

#[cfg(feature = "test-null-audio")]
fn env_test_null_audio_enabled() -> bool {
    std::env::var_os("DROIDTOMAC_TEST_NULL_AUDIO")
        .is_some_and(|v| v == "1" || v.eq_ignore_ascii_case("true"))
}

/// Description of an enumerated output audio device.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OutputDeviceDesc {
    pub name: String,
    pub is_blackhole: bool,
    pub is_default: bool,
}

/// Information about an opened audio output stream.
#[derive(Debug, Clone)]
pub struct ActiveStreamInfo {
    pub device_name: String,
    pub sample_rate: u32,
    pub channels: u16,
}

/// Returns true if a device name looks like a BlackHole virtual audio device.
pub fn is_blackhole_name(name: &str) -> bool {
    name.to_ascii_lowercase().contains("blackhole")
}

/// Pure device selection logic enforcing the no-speaker-fallback rule.
///
/// - When `requested` is `None` or empty:
///   1. Prefer any device containing `"blackhole 2ch"` (case-insensitive).
///   2. Fallback ONLY to any device containing `"blackhole"` (case-insensitive).
///   3. Otherwise return [`EngineError::BlackHoleNotFound`] (NEVER select built-in speakers).
/// - When `requested` is non-empty:
///   1. Prefer exact case-insensitive match.
///   2. Else match case-insensitive substring.
///   3. Otherwise return [`EngineError::DeviceNotFound`].
pub fn select_device_index(
    devices: &[OutputDeviceDesc],
    requested: Option<&str>,
) -> Result<usize, EngineError> {
    let trimmed = requested.map(str::trim).filter(|s| !s.is_empty());

    if let Some(req) = trimmed {
        let req_lower = req.to_ascii_lowercase();
        if let Some(idx) = devices
            .iter()
            .position(|d| d.name.to_ascii_lowercase() == req_lower)
        {
            return Ok(idx);
        }
        if let Some(idx) = devices
            .iter()
            .position(|d| d.name.to_ascii_lowercase().contains(&req_lower))
        {
            return Ok(idx);
        }
        return Err(EngineError::DeviceNotFound(req.to_string()));
    }

    if let Some(idx) = devices
        .iter()
        .position(|d| d.name.to_ascii_lowercase().contains("blackhole 2ch"))
    {
        return Ok(idx);
    }
    if let Some(idx) = devices
        .iter()
        .position(|d| d.name.to_ascii_lowercase().contains("blackhole"))
    {
        return Ok(idx);
    }
    Err(EngineError::BlackHoleNotFound)
}

/// Enumerate all available CoreAudio output devices on the host.
pub fn list_output_devices() -> Result<Vec<OutputDeviceDesc>, EngineError> {
    let host = cpal::default_host();
    let default_name = host
        .default_output_device()
        .and_then(|d| d.name().ok())
        .unwrap_or_default();

    let iter = host
        .output_devices()
        .map_err(|e| EngineError::AudioInit(format!("failed to enumerate output devices: {e}")))?;

    let mut out = Vec::new();
    for dev in iter {
        if let Ok(name) = dev.name() {
            let is_blackhole = is_blackhole_name(&name);
            let is_default = !default_name.is_empty() && name == default_name;
            out.push(OutputDeviceDesc {
                name,
                is_blackhole,
                is_default,
            });
        }
    }
    Ok(out)
}

fn find_cpal_device(requested: Option<&str>) -> Result<(Device, String), EngineError> {
    let host = cpal::default_host();
    let iter = host
        .output_devices()
        .map_err(|e| EngineError::AudioInit(format!("failed to enumerate output devices: {e}")))?;

    let mut devices = Vec::new();
    let mut descs = Vec::new();
    for dev in iter {
        if let Ok(name) = dev.name() {
            descs.push(OutputDeviceDesc {
                is_blackhole: is_blackhole_name(&name),
                is_default: false,
                name,
            });
            devices.push(dev);
        }
    }

    let idx = select_device_index(&descs, requested)?;
    let name = descs[idx].name.clone();
    let dev = devices.swap_remove(idx);
    Ok((dev, name))
}

fn pick_supported_config(device: &Device) -> Result<SupportedStreamConfig, EngineError> {
    let ranges = device
        .supported_output_configs()
        .map_err(|e| EngineError::AudioInit(format!("failed to query output configs: {e}")))?;

    let mut best: Option<(i32, SupportedStreamConfig)> = None;

    for range in ranges {
        let format_score = match range.sample_format() {
            SampleFormat::F32 => 300,
            SampleFormat::I16 => 200,
            SampleFormat::U16 => 100,
            _ => continue,
        };

        let target_rate = if range.min_sample_rate().0 <= DEFAULT_SAMPLE_RATE
            && range.max_sample_rate().0 >= DEFAULT_SAMPLE_RATE
        {
            DEFAULT_SAMPLE_RATE
        } else if range.max_sample_rate().0 < DEFAULT_SAMPLE_RATE {
            range.max_sample_rate().0
        } else {
            range.min_sample_rate().0
        };

        let rate_penalty =
            ((target_rate as i64 - i64::from(DEFAULT_SAMPLE_RATE)).abs() / 100) as i32;
        // Prefer 2ch (BlackHole 2ch) or 1ch, avoid overly wide channel configs if 2ch exists
        let ch_score = match range.channels() {
            2 => 50,
            1 => 40,
            _ => 10,
        };

        let score = format_score + ch_score - rate_penalty;
        let cfg = range.with_sample_rate(cpal::SampleRate(target_rate));

        if best.as_ref().is_none_or(|(s, _)| score > *s) {
            best = Some((score, cfg));
        }
    }

    if let Some((_, cfg)) = best {
        return Ok(cfg);
    }

    device
        .default_output_config()
        .map_err(|e| EngineError::AudioInit(format!("no supported output config: {e}")))
}

/// Real-time audio callback state (owned exclusively by CoreAudio callback thread).
struct RtCallbackState {
    consumer: AudioRingConsumer,
    resampler: DriftResampler,
    gain_proc: GainMuteProcessor,
    telemetry: Arc<SharedTelemetry>,
    channels: usize,
    mono_scratch: Vec<f32>,
}

impl RtCallbackState {
    fn new(
        consumer: AudioRingConsumer,
        telemetry: Arc<SharedTelemetry>,
        output_sample_rate: u32,
        channels: u16,
    ) -> Self {
        let input_sr = telemetry.input_sample_rate.load(Ordering::Relaxed);
        let initial_gain = telemetry.controls.gain();
        Self {
            consumer,
            resampler: DriftResampler::new(input_sr, output_sample_rate),
            gain_proc: GainMuteProcessor::new(output_sample_rate, initial_gain),
            telemetry,
            channels: usize::from(channels.max(1)),
            // Pre-allocated scratch buffer (4096 mono frames) -> zero allocations in callback
            mono_scratch: vec![0.0; 4096],
        }
    }

    /// Process `frame_count` mono frames into `self.mono_scratch[..frame_count]`.
    #[inline]
    fn render_mono_chunk(&mut self, frame_count: usize) {
        let connected = self.telemetry.connected.load(Ordering::Acquire);
        let input_sr = self.telemetry.input_sample_rate.load(Ordering::Relaxed);
        self.resampler.set_input_sample_rate(input_sr);

        let target_samples = self.telemetry.target_fill_samples.load(Ordering::Relaxed) as usize;
        let stats = self.resampler.pull_block(
            &mut self.consumer,
            &mut self.mono_scratch[..frame_count],
            target_samples,
            connected,
        );

        let gain = self.telemetry.controls.gain();
        let muted = self.telemetry.controls.is_muted();
        self.gain_proc
            .process_block(&mut self.mono_scratch[..frame_count], gain, muted);

        if connected {
            self.telemetry
                .meter
                .update_f32(&self.mono_scratch[..frame_count]);
        } else {
            self.telemetry.meter.reset();
        }

        self.telemetry
            .buffer_fill_samples
            .store(self.consumer.filled_slots() as u32, Ordering::Relaxed);
        self.telemetry
            .drift_ppm
            .store(stats.drift_ppm, Ordering::Relaxed);
        if stats.underrun_samples > 0 {
            self.telemetry
                .audio_underruns
                .fetch_add(stats.underrun_samples, Ordering::Relaxed);
        }
    }

    fn write_f32(&mut self, output: &mut [f32]) {
        let ch = self.channels;
        let total_frames = output.len() / ch;
        let mut frame_offset = 0;
        while frame_offset < total_frames {
            let chunk = (total_frames - frame_offset).min(self.mono_scratch.len());
            self.render_mono_chunk(chunk);
            let out_slice = &mut output[frame_offset * ch..(frame_offset + chunk) * ch];
            for (&sample, frame) in self.mono_scratch[..chunk]
                .iter()
                .zip(out_slice.chunks_exact_mut(ch))
            {
                frame.fill(sample);
            }
            frame_offset += chunk;
        }
    }

    fn write_i16(&mut self, output: &mut [i16]) {
        let ch = self.channels;
        let total_frames = output.len() / ch;
        let mut frame_offset = 0;
        while frame_offset < total_frames {
            let chunk = (total_frames - frame_offset).min(self.mono_scratch.len());
            self.render_mono_chunk(chunk);
            let out_slice = &mut output[frame_offset * ch..(frame_offset + chunk) * ch];
            for (&raw, frame) in self.mono_scratch[..chunk]
                .iter()
                .zip(out_slice.chunks_exact_mut(ch))
            {
                let sample = (raw.clamp(-1.0, 1.0) * 32767.0).round() as i16;
                frame.fill(sample);
            }
            frame_offset += chunk;
        }
    }

    fn write_u16(&mut self, output: &mut [u16]) {
        let ch = self.channels;
        let total_frames = output.len() / ch;
        let mut frame_offset = 0;
        while frame_offset < total_frames {
            let chunk = (total_frames - frame_offset).min(self.mono_scratch.len());
            self.render_mono_chunk(chunk);
            let out_slice = &mut output[frame_offset * ch..(frame_offset + chunk) * ch];
            for (&raw, frame) in self.mono_scratch[..chunk]
                .iter()
                .zip(out_slice.chunks_exact_mut(ch))
            {
                let norm = (raw.clamp(-1.0, 1.0) * 0.5 + 0.5).clamp(0.0, 1.0);
                let sample = (norm * f32::from(u16::MAX)).round() as u16;
                frame.fill(sample);
            }
            frame_offset += chunk;
        }
    }
}

fn build_cpal_stream(
    requested_device: Option<&str>,
    consumer: AudioRingConsumer,
    telemetry: Arc<SharedTelemetry>,
) -> Result<(Stream, ActiveStreamInfo), EngineError> {
    let (device, device_name) = find_cpal_device(requested_device)?;
    let supported = pick_supported_config(&device)?;
    let sample_format = supported.sample_format();
    let sample_rate = supported.sample_rate().0;
    let channels = supported.channels();
    let config: StreamConfig = supported.into();

    let err_telemetry = Arc::clone(&telemetry);
    let err_fn = move |err: cpal::StreamError| {
        err_telemetry.set_last_error(format!("CoreAudio stream error: {err}"));
    };

    let mut rt_state =
        RtCallbackState::new(consumer, Arc::clone(&telemetry), sample_rate, channels);

    let stream = match sample_format {
        SampleFormat::F32 => device.build_output_stream(
            &config,
            move |data: &mut [f32], _| rt_state.write_f32(data),
            err_fn,
            None,
        ),
        SampleFormat::I16 => device.build_output_stream(
            &config,
            move |data: &mut [i16], _| rt_state.write_i16(data),
            err_fn,
            None,
        ),
        SampleFormat::U16 => device.build_output_stream(
            &config,
            move |data: &mut [u16], _| rt_state.write_u16(data),
            err_fn,
            None,
        ),
        other => {
            return Err(EngineError::AudioInit(format!(
                "unsupported output sample format: {other:?}"
            )));
        }
    }
    .map_err(|e| EngineError::AudioInit(format!("build_output_stream failed: {e}")))?;

    stream
        .play()
        .map_err(|e| EngineError::AudioInit(format!("stream.play() failed: {e}")))?;

    Ok((
        stream,
        ActiveStreamInfo {
            device_name,
            sample_rate,
            channels,
        },
    ))
}

#[cfg(feature = "test-null-audio")]
struct NullAudioStream {
    stop_flag: Arc<AtomicBool>,
    join_handle: Option<JoinHandle<()>>,
}

#[cfg(feature = "test-null-audio")]
impl NullAudioStream {
    fn start(
        consumer: AudioRingConsumer,
        telemetry: Arc<SharedTelemetry>,
    ) -> Result<(Self, ActiveStreamInfo), EngineError> {
        let sample_rate = DEFAULT_SAMPLE_RATE;
        let channels: u16 = 2;
        let stop_flag = Arc::new(AtomicBool::new(false));
        let thread_stop = Arc::clone(&stop_flag);

        let join_handle = thread::Builder::new()
            .name("droidtomac-null-audio".to_string())
            .spawn(move || {
                let mut rt_state = RtCallbackState::new(consumer, telemetry, sample_rate, channels);
                // 10 ms @ 48 kHz stereo = 480 frames * 2 channels = 960 samples
                let mut sink_buf = vec![0.0f32; 960];
                while !thread_stop.load(Ordering::Acquire) {
                    rt_state.write_f32(&mut sink_buf);
                    thread::sleep(Duration::from_millis(10));
                }
            })
            .map_err(|e| EngineError::AudioInit(format!("failed to spawn test null audio: {e}")))?;

        Ok((
            Self {
                stop_flag,
                join_handle: Some(join_handle),
            },
            ActiveStreamInfo {
                device_name: "BlackHole 2ch (Test Null Sink)".to_string(),
                sample_rate,
                channels,
            },
        ))
    }
}

#[cfg(feature = "test-null-audio")]
impl Drop for NullAudioStream {
    fn drop(&mut self) {
        self.stop_flag.store(true, Ordering::Release);
        if let Some(handle) = self.join_handle.take() {
            let _ = handle.join();
        }
    }
}

/// Held for RAII `Drop` semantics so the active audio stream stays alive until stopped.
#[allow(dead_code)]
enum ActiveStream {
    Cpal(Stream),
    #[cfg(feature = "test-null-audio")]
    Null(NullAudioStream),
}

fn build_audio_stream(
    requested_device: Option<&str>,
    consumer: AudioRingConsumer,
    telemetry: Arc<SharedTelemetry>,
) -> Result<(ActiveStream, ActiveStreamInfo), EngineError> {
    #[cfg(feature = "test-null-audio")]
    {
        let explicit_null = requested_device == Some(TEST_NULL_AUDIO_DEVICE);
        let env_null = requested_device.is_none() && env_test_null_audio_enabled();
        if explicit_null || env_null {
            let (null_stream, info) = NullAudioStream::start(consumer, telemetry)?;
            return Ok((ActiveStream::Null(null_stream), info));
        }
    }

    let (stream, info) = build_cpal_stream(requested_device, consumer, telemetry)?;
    Ok((ActiveStream::Cpal(stream), info))
}

enum AudioCommand {
    Start {
        requested_device: Option<String>,
        consumer: AudioRingConsumer,
        reply: mpsc::Sender<Result<ActiveStreamInfo, EngineError>>,
    },
    Stop {
        reply: mpsc::Sender<()>,
    },
    Shutdown,
}

/// Thread-safe handle to a dedicated audio owner thread holding the `!Send` `cpal::Stream`.
pub struct AudioOutputController {
    cmd_tx: mpsc::Sender<AudioCommand>,
    join_handle: Option<JoinHandle<()>>,
}

impl AudioOutputController {
    pub fn spawn(telemetry: Arc<SharedTelemetry>) -> Result<Self, EngineError> {
        let (cmd_tx, cmd_rx) = mpsc::channel::<AudioCommand>();
        let join_handle = thread::Builder::new()
            .name("droidtomac-audio-ctl".to_string())
            .spawn(move || {
                let mut active_stream: Option<ActiveStream> = None;
                while let Ok(cmd) = cmd_rx.recv() {
                    match cmd {
                        AudioCommand::Start {
                            requested_device,
                            consumer,
                            reply,
                        } => {
                            let res = build_audio_stream(
                                requested_device.as_deref(),
                                consumer,
                                Arc::clone(&telemetry),
                            );
                            match res {
                                Ok((new_stream, info)) => {
                                    // Drop old stream only after new stream starts cleanly
                                    drop(active_stream.replace(new_stream));
                                    let _ = reply.send(Ok(info));
                                }
                                Err(e) => {
                                    let _ = reply.send(Err(e));
                                }
                            }
                        }
                        AudioCommand::Stop { reply } => {
                            drop(active_stream.take());
                            let _ = reply.send(());
                        }
                        AudioCommand::Shutdown => {
                            drop(active_stream.take());
                            break;
                        }
                    }
                }
            })
            .map_err(|e| EngineError::Internal(format!("failed to spawn audio thread: {e}")))?;

        Ok(Self {
            cmd_tx,
            join_handle: Some(join_handle),
        })
    }

    pub fn start_stream(
        &self,
        requested_device: Option<String>,
        consumer: AudioRingConsumer,
    ) -> Result<ActiveStreamInfo, EngineError> {
        let (reply_tx, reply_rx) = mpsc::channel();
        self.cmd_tx
            .send(AudioCommand::Start {
                requested_device,
                consumer,
                reply: reply_tx,
            })
            .map_err(|_| EngineError::Internal("audio control thread terminated".to_string()))?;
        reply_rx
            .recv()
            .map_err(|_| EngineError::Internal("audio control thread dropped reply".to_string()))?
    }

    pub fn stop_stream(&self) {
        let (reply_tx, reply_rx) = mpsc::channel();
        if self
            .cmd_tx
            .send(AudioCommand::Stop { reply: reply_tx })
            .is_ok()
        {
            let _ = reply_rx.recv();
        }
    }
}

impl Drop for AudioOutputController {
    fn drop(&mut self) {
        let _ = self.cmd_tx.send(AudioCommand::Shutdown);
        if let Some(handle) = self.join_handle.take() {
            let _ = handle.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn desc(name: &str, is_default: bool) -> OutputDeviceDesc {
        OutputDeviceDesc {
            name: name.to_string(),
            is_blackhole: is_blackhole_name(name),
            is_default,
        }
    }

    #[test]
    fn default_selection_prefers_blackhole_2ch_and_never_falls_back_to_speakers() {
        let with_both = vec![
            desc("MacBook Pro Speakers", true),
            desc("BlackHole 16ch", false),
            desc("BlackHole 2ch", false),
        ];
        assert_eq!(select_device_index(&with_both, None).unwrap(), 2);

        let only_16ch = vec![
            desc("MacBook Pro Speakers", true),
            desc("BlackHole 16ch", false),
        ];
        assert_eq!(select_device_index(&only_16ch, None).unwrap(), 1);

        let no_blackhole = vec![
            desc("MacBook Pro Speakers", true),
            desc("External Headphones", false),
        ];
        assert!(matches!(
            select_device_index(&no_blackhole, None),
            Err(EngineError::BlackHoleNotFound)
        ));
    }

    #[test]
    fn explicit_device_selection_matches_case_insensitive_or_errors() {
        let devices = vec![
            desc("MacBook Pro Speakers", true),
            desc("BlackHole 2ch", false),
        ];
        assert_eq!(
            select_device_index(&devices, Some("blackhole 2ch")).unwrap(),
            1
        );
        assert_eq!(select_device_index(&devices, Some("Speakers")).unwrap(), 0);
        assert!(matches!(
            select_device_index(&devices, Some("NonExistent Device")),
            Err(EngineError::DeviceNotFound(_))
        ));
    }
}
