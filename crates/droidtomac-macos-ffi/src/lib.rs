//! macOS C-FFI static library (`staticlib`) for DroidToMac Mic.
//!
//! Exports a panic-safe, C-ABI interface documented in `include/droidtomac_macos.h`
//! for direct Swift bridging on Intel (`x86_64`) and Apple Silicon (`arm64`) Macs.

pub mod audio;
pub mod engine;
pub mod telemetry;

use crate::audio::list_output_devices;
use crate::engine::DroidToMacEngine;
use crate::telemetry::{
    SharedTelemetry, DROIDTOMAC_ERR_INTERNAL, DROIDTOMAC_ERR_INVALID_ARG, DROIDTOMAC_ERR_NULL_PTR,
    DROIDTOMAC_OK,
};
use std::ffi::{c_char, CStr};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;
use std::sync::atomic::Ordering;
use std::sync::Mutex;

/// Opaque C handle owning a [`DroidToMacEngine`] instance.
pub struct DroidToMacHandle {
    engine: Mutex<DroidToMacEngine>,
}

/// C-ABI device descriptor matching `DroidToMacDeviceInfo` in `include/droidtomac_macos.h`.
#[repr(C)]
pub struct DroidToMacDeviceInfo {
    pub name: [c_char; 128],
    pub is_blackhole: bool,
    pub is_default: bool,
}

/// C-ABI device list matching `DroidToMacDeviceList` in `include/droidtomac_macos.h`.
#[repr(C)]
pub struct DroidToMacDeviceList {
    pub devices: *mut DroidToMacDeviceInfo,
    pub count: usize,
}

/// C-ABI telemetry snapshot matching `DroidToMacStats` in `include/droidtomac_macos.h`.
#[repr(C)]
pub struct DroidToMacStats {
    pub state: u32,
    pub bound_port: u16,
    pub muted: u8,
    pub _pad0: u8,
    pub gain: f32,
    pub rms: f32,
    pub peak: f32,
    pub rms_dbfs: f32,
    pub peak_dbfs: f32,
    pub packets_received: u64,
    pub packets_lost: u64,
    pub packets_reordered: u64,
    pub audio_underruns: u64,
    pub jitter_ms: f32,
    pub buffer_ms: f32,
    pub target_buffer_ms: f32,
    pub drift_ppm: i32,
    pub output_sample_rate: u32,
    pub output_channels: u16,
    pub _pad1: u16,
    pub active_device: [c_char; 128],
    pub peer_addr: [c_char; 64],
    pub last_error: [c_char; 256],
}

fn write_c_str_buf<const N: usize>(dst: &mut [c_char; N], src: &str) {
    dst.fill(0);
    let bytes = src.as_bytes();
    let max_len = N.saturating_sub(1);
    let copy_len = bytes.len().min(max_len);
    for (d, &b) in dst[..copy_len].iter_mut().zip(bytes[..copy_len].iter()) {
        *d = b as c_char;
    }
}

unsafe fn parse_optional_utf8(ptr: *const c_char) -> Result<Option<String>, i32> {
    if ptr.is_null() {
        return Ok(None);
    }
    let cstr = CStr::from_ptr(ptr);
    cstr.to_str()
        .map(|s| {
            let t = s.trim();
            if t.is_empty() {
                None
            } else {
                Some(t.to_string())
            }
        })
        .map_err(|_| DROIDTOMAC_ERR_INVALID_ARG)
}

fn fill_stats(telemetry: &SharedTelemetry, out: &mut DroidToMacStats) {
    let levels = telemetry.meter.snapshot();
    let input_sr = telemetry.input_sample_rate.load(Ordering::Relaxed).max(8_000);
    let fill_samples = telemetry.buffer_fill_samples.load(Ordering::Relaxed);
    let buffer_ms = (fill_samples as f32 / input_sr as f32) * 1000.0;
    let (active_device, peer_addr, last_error) = telemetry.strings_snapshot();

    out.state = telemetry.state.load(Ordering::Acquire);
    out.bound_port = telemetry.bound_port.load(Ordering::Acquire);
    out.muted = u8::from(telemetry.controls.is_muted());
    out._pad0 = 0;
    out.gain = telemetry.controls.gain();
    out.rms = levels.rms;
    out.peak = levels.peak;
    out.rms_dbfs = levels.rms_dbfs;
    out.peak_dbfs = levels.peak_dbfs;
    out.packets_received = telemetry.packets_received.load(Ordering::Relaxed);
    out.packets_lost = telemetry.packets_lost.load(Ordering::Relaxed);
    out.packets_reordered = telemetry.packets_reordered.load(Ordering::Relaxed);
    out.audio_underruns = telemetry.audio_underruns.load(Ordering::Relaxed);
    out.jitter_ms = f32::from_bits(telemetry.jitter_ms_bits.load(Ordering::Relaxed));
    out.buffer_ms = buffer_ms;
    out.target_buffer_ms = f32::from_bits(telemetry.target_ms_bits.load(Ordering::Relaxed));
    out.drift_ppm = telemetry.drift_ppm.load(Ordering::Relaxed);
    out.output_sample_rate = telemetry.output_sample_rate.load(Ordering::Relaxed);
    out.output_channels = telemetry.output_channels.load(Ordering::Relaxed);
    out._pad1 = 0;
    write_c_str_buf(&mut out.active_device, &active_device);
    write_c_str_buf(&mut out.peer_addr, &peer_addr);
    write_c_str_buf(&mut out.last_error, &last_error);
}

/// Allocate and initialize a new DroidToMac Mic receiver handle. Returns NULL on failure.
#[no_mangle]
pub extern "C" fn droidtomac_create() -> *mut DroidToMacHandle {
    catch_unwind(|| match DroidToMacEngine::new() {
        Ok(engine) => Box::into_raw(Box::new(DroidToMacHandle {
            engine: Mutex::new(engine),
        })),
        Err(_) => ptr::null_mut(),
    })
    .unwrap_or(ptr::null_mut())
}

/// Stop and free a DroidToMac Mic receiver handle created by [`droidtomac_create`].
///
/// # Safety
/// `handle` must be NULL or a valid pointer previously returned by `droidtomac_create`
/// and must not be used after this call.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_destroy(handle: *mut DroidToMacHandle) {
    if handle.is_null() {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let boxed = Box::from_raw(handle);
        if let Ok(mut engine) = boxed.engine.lock() {
            engine.stop();
        };
    }));
}

/// Start listening on UDP `port` (0 = OS ephemeral port) and routing audio to
/// `device_name_utf8` (NULL or empty = BlackHole 2ch strictly, never speakers).
///
/// # Safety
/// `handle` must be a valid pointer from `droidtomac_create`; `device_name_utf8` must be
/// NULL or a valid NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_start(
    handle: *mut DroidToMacHandle,
    port: u16,
    device_name_utf8: *const c_char,
) -> i32 {
    if handle.is_null() {
        return DROIDTOMAC_ERR_NULL_PTR;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let requested = match parse_optional_utf8(device_name_utf8) {
            Ok(v) => v,
            Err(code) => return code,
        };
        let Ok(mut engine) = (*handle).engine.lock() else {
            return DROIDTOMAC_ERR_INTERNAL;
        };
        match engine.start(port, requested) {
            Ok(_) => DROIDTOMAC_OK,
            Err(e) => e.status_code(),
        }
    }))
    .unwrap_or(DROIDTOMAC_ERR_INTERNAL)
}

/// Stop receiving audio and close the output stream.
///
/// # Safety
/// `handle` must be a valid pointer from `droidtomac_create`.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_stop(handle: *mut DroidToMacHandle) -> i32 {
    if handle.is_null() {
        return DROIDTOMAC_ERR_NULL_PTR;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(mut engine) = (*handle).engine.lock() else {
            return DROIDTOMAC_ERR_INTERNAL;
        };
        engine.stop();
        DROIDTOMAC_OK
    }))
    .unwrap_or(DROIDTOMAC_ERR_INTERNAL)
}

/// Return the actual UDP port currently bound by the receiver (0 if stopped).
///
/// # Safety
/// `handle` must be NULL or a valid pointer from `droidtomac_create`.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_get_bound_port(handle: *const DroidToMacHandle) -> u16 {
    if handle.is_null() {
        return 0;
    }
    catch_unwind(AssertUnwindSafe(|| {
        (*handle)
            .engine
            .lock()
            .map(|e| e.bound_port())
            .unwrap_or(0)
    }))
    .unwrap_or(0)
}

/// Enable or disable smooth output mute.
///
/// # Safety
/// `handle` must be a valid pointer from `droidtomac_create`.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_set_mute(handle: *mut DroidToMacHandle, muted: bool) -> i32 {
    if handle.is_null() {
        return DROIDTOMAC_ERR_NULL_PTR;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(engine) = (*handle).engine.lock() else {
            return DROIDTOMAC_ERR_INTERNAL;
        };
        engine.set_mute(muted);
        DROIDTOMAC_OK
    }))
    .unwrap_or(DROIDTOMAC_ERR_INTERNAL)
}

/// Set linear output gain (clamped to `[0.0, 4.0]`, smoothed to avoid clicks).
///
/// # Safety
/// `handle` must be a valid pointer from `droidtomac_create`.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_set_gain(handle: *mut DroidToMacHandle, gain: f32) -> i32 {
    if handle.is_null() {
        return DROIDTOMAC_ERR_NULL_PTR;
    }
    if !gain.is_finite() || gain < 0.0 {
        return DROIDTOMAC_ERR_INVALID_ARG;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(engine) = (*handle).engine.lock() else {
            return DROIDTOMAC_ERR_INTERNAL;
        };
        engine.set_gain(gain);
        DROIDTOMAC_OK
    }))
    .unwrap_or(DROIDTOMAC_ERR_INTERNAL)
}

/// Select output device by UTF-8 name (NULL or empty = BlackHole 2ch default).
/// If running, hot-swaps the audio output stream without dropping the UDP socket.
///
/// # Safety
/// `handle` must be a valid pointer from `droidtomac_create`; `device_name_utf8` must be
/// NULL or a valid NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_set_output_device(
    handle: *mut DroidToMacHandle,
    device_name_utf8: *const c_char,
) -> i32 {
    if handle.is_null() {
        return DROIDTOMAC_ERR_NULL_PTR;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let requested = match parse_optional_utf8(device_name_utf8) {
            Ok(v) => v,
            Err(code) => return code,
        };
        let Ok(mut engine) = (*handle).engine.lock() else {
            return DROIDTOMAC_ERR_INTERNAL;
        };
        match engine.set_output_device(requested) {
            Ok(()) => DROIDTOMAC_OK,
            Err(e) => e.status_code(),
        }
    }))
    .unwrap_or(DROIDTOMAC_ERR_INTERNAL)
}

/// Populate `out_stats` with a thread-safe telemetry snapshot.
///
/// # Safety
/// `handle` and `out_stats` must be valid non-null pointers.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_get_stats(
    handle: *const DroidToMacHandle,
    out_stats: *mut DroidToMacStats,
) -> i32 {
    if handle.is_null() || out_stats.is_null() {
        return DROIDTOMAC_ERR_NULL_PTR;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(engine) = (*handle).engine.lock() else {
            return DROIDTOMAC_ERR_INTERNAL;
        };
        fill_stats(engine.telemetry(), &mut *out_stats);
        DROIDTOMAC_OK
    }))
    .unwrap_or(DROIDTOMAC_ERR_INTERNAL)
}

/// Enumerate available CoreAudio output devices into `out_list`.
/// Caller must release `out_list` via [`droidtomac_free_device_list`].
///
/// # Safety
/// `out_list` must be a valid non-null pointer.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_list_output_devices(out_list: *mut DroidToMacDeviceList) -> i32 {
    if out_list.is_null() {
        return DROIDTOMAC_ERR_NULL_PTR;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let devices = match list_output_devices() {
            Ok(d) => d,
            Err(e) => return e.status_code(),
        };
        let mut boxed_vec: Vec<DroidToMacDeviceInfo> = devices
            .into_iter()
            .map(|d| {
                let mut info = DroidToMacDeviceInfo {
                    name: [0; 128],
                    is_blackhole: d.is_blackhole,
                    is_default: d.is_default,
                };
                write_c_str_buf(&mut info.name, &d.name);
                info
            })
            .collect();
        boxed_vec.shrink_to_fit();
        let count = boxed_vec.len();
        let ptr = if count == 0 {
            ptr::null_mut()
        } else {
            let slice = boxed_vec.into_boxed_slice();
            Box::into_raw(slice) as *mut DroidToMacDeviceInfo
        };
        (*out_list).devices = ptr;
        (*out_list).count = count;
        DROIDTOMAC_OK
    }))
    .unwrap_or(DROIDTOMAC_ERR_INTERNAL)
}

/// Free memory allocated by [`droidtomac_list_output_devices`].
///
/// # Safety
/// `list` must be NULL or a pointer previously populated by `droidtomac_list_output_devices`.
#[no_mangle]
pub unsafe extern "C" fn droidtomac_free_device_list(list: *mut DroidToMacDeviceList) {
    if list.is_null() {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let ptr = (*list).devices;
        let count = (*list).count;
        if !ptr.is_null() && count > 0 {
            let slice_ptr = ptr::slice_from_raw_parts_mut(ptr, count);
            drop(Box::from_raw(slice_ptr));
        }
        (*list).devices = ptr::null_mut();
        (*list).count = 0;
    }));
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::telemetry::ReceiverState;
    use droidtomac_protocol::{
        encode_audio_pcm16, encode_control, PacketHeader, PacketType, DEFAULT_CHANNELS,
        DEFAULT_FRAME_SAMPLES, DEFAULT_SAMPLE_RATE, MAX_PACKET_SIZE,
    };
    use std::f32::consts::TAU;
    use std::net::UdpSocket;
    use std::thread;
    use std::time::Duration;

    fn c_buf_to_string(buf: &[c_char]) -> String {
        let bytes: Vec<u8> = buf
            .iter()
            .take_while(|&&c| c != 0)
            .map(|&c| c as u8)
            .collect();
        String::from_utf8_lossy(&bytes).into_owned()
    }

    #[test]
    fn ffi_null_guards_and_device_listing() {
        unsafe {
            assert_eq!(
                droidtomac_start(ptr::null_mut(), 0, ptr::null()),
                DROIDTOMAC_ERR_NULL_PTR
            );
            assert_eq!(droidtomac_stop(ptr::null_mut()), DROIDTOMAC_ERR_NULL_PTR);
            assert_eq!(droidtomac_get_bound_port(ptr::null()), 0);
            assert_eq!(
                droidtomac_set_mute(ptr::null_mut(), true),
                DROIDTOMAC_ERR_NULL_PTR
            );
            assert_eq!(
                droidtomac_set_gain(ptr::null_mut(), 1.0),
                DROIDTOMAC_ERR_NULL_PTR
            );
            assert_eq!(
                droidtomac_get_stats(ptr::null(), ptr::null_mut()),
                DROIDTOMAC_ERR_NULL_PTR
            );

            let mut list = DroidToMacDeviceList {
                devices: ptr::null_mut(),
                count: 0,
            };
            assert_eq!(droidtomac_list_output_devices(&mut list), DROIDTOMAC_OK);
            droidtomac_free_device_list(&mut list);
            assert!(list.devices.is_null());
            assert_eq!(list.count, 0);
        }
    }

    #[test]
    fn ffi_lifecycle_and_udp_loopback_updates_stats() {
        unsafe {
            let handle = droidtomac_create();
            assert!(!handle.is_null());

            // Verify gain validation
            assert_eq!(droidtomac_set_gain(handle, -1.0), DROIDTOMAC_ERR_INVALID_ARG);
            assert_eq!(droidtomac_set_gain(handle, 1.25), DROIDTOMAC_OK);
            assert_eq!(droidtomac_set_mute(handle, false), DROIDTOMAC_OK);

            // Start with default device (BlackHole 2ch) on ephemeral port 0
            let start_rc = droidtomac_start(handle, 0, ptr::null());
            if start_rc == telemetry::DROIDTOMAC_ERR_NO_BLACKHOLE {
                // On headless CI without BlackHole installed, confirm clear error state
                let mut stats: DroidToMacStats = std::mem::zeroed();
                assert_eq!(droidtomac_get_stats(handle, &mut stats), DROIDTOMAC_OK);
                assert_eq!(stats.state, ReceiverState::Error as u32);
                assert!(c_buf_to_string(&stats.last_error).contains("BlackHole"));
                droidtomac_destroy(handle);
                return;
            }
            assert_eq!(start_rc, DROIDTOMAC_OK, "expected BlackHole 2ch start to succeed");

            let port = droidtomac_get_bound_port(handle);
            assert!(port > 0, "expected OS-assigned UDP port > 0");

            // Send 15 loopback UDP audio frames (150ms of 1kHz sine)
            let sender = UdpSocket::bind("127.0.0.1:0").expect("bind sender");
            let target = format!("127.0.0.1:{port}");
            let mut wire = [0u8; MAX_PACKET_SIZE];
            let frame_len = usize::from(DEFAULT_FRAME_SAMPLES);
            let session_id = 0xCAFE_BABEu32;

            for seq in 0..15u32 {
                let pcm: Vec<i16> = (0..frame_len)
                    .map(|i| {
                        let t = ((seq as usize) * frame_len + i) as f32 / DEFAULT_SAMPLE_RATE as f32;
                        ((TAU * 1000.0 * t).sin() * 16384.0) as i16
                    })
                    .collect();
                let header = PacketHeader::audio(
                    session_id,
                    seq,
                    u64::from(seq) * u64::from(DEFAULT_FRAME_SAMPLES),
                    DEFAULT_SAMPLE_RATE,
                    DEFAULT_CHANNELS,
                    DEFAULT_FRAME_SAMPLES,
                    false,
                );
                let n = encode_audio_pcm16(&header, &pcm, &mut wire).unwrap();
                sender.send_to(&wire[..n], &target).unwrap();
                thread::sleep(Duration::from_millis(8));
            }

            // Allow receiver thread to process
            thread::sleep(Duration::from_millis(60));

            let mut stats: DroidToMacStats = std::mem::zeroed();
            assert_eq!(droidtomac_get_stats(handle, &mut stats), DROIDTOMAC_OK);
            assert_eq!(stats.state, ReceiverState::Connected as u32);
            assert_eq!(stats.bound_port, port);
            assert!(
                stats.packets_received >= 10,
                "expected packets_received >= 10, got {}",
                stats.packets_received
            );
            assert_eq!(stats.packets_lost, 0);
            assert!((stats.gain - 1.25).abs() < 1e-4);
            assert!(c_buf_to_string(&stats.active_device)
                .to_ascii_lowercase()
                .contains("blackhole"));
            assert!(c_buf_to_string(&stats.peer_addr).starts_with("127.0.0.1:"));

            // Send graceful Disconnect and confirm transition back to Listening
            let disc = PacketHeader::control(
                PacketType::Disconnect,
                session_id,
                15,
                15 * u64::from(DEFAULT_FRAME_SAMPLES),
                DEFAULT_SAMPLE_RATE,
                DEFAULT_CHANNELS,
                false,
            );
            let n = encode_control(&disc, &mut wire).unwrap();
            sender.send_to(&wire[..n], &target).unwrap();
            thread::sleep(Duration::from_millis(50));

            assert_eq!(droidtomac_get_stats(handle, &mut stats), DROIDTOMAC_OK);
            assert_eq!(stats.state, ReceiverState::Listening as u32);

            assert_eq!(droidtomac_stop(handle), DROIDTOMAC_OK);
            assert_eq!(droidtomac_get_bound_port(handle), 0);
            droidtomac_destroy(handle);
        }
    }
}
