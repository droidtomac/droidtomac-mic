//! End-to-end loopback integration tests exercising the real Android Rust sender
//! (`AndroidSenderEngine`) against the real macOS C-FFI receiver (`DroidToMacHandle`).

use droidtomac_android_ffi::sender::{
    AndroidSenderEngine, HeartbeatStatus, PairPollResult, SenderError,
};
use droidtomac_macos_ffi::audio::TEST_NULL_AUDIO_DEVICE;
use droidtomac_macos_ffi::telemetry::{ReceiverState, DROIDTOMAC_ERR_NO_BLACKHOLE, DROIDTOMAC_OK};
use droidtomac_macos_ffi::{
    droidtomac_add_trusted_device, droidtomac_cancel_pair_request, droidtomac_create,
    droidtomac_destroy, droidtomac_get_bound_port, droidtomac_get_connected_device_name,
    droidtomac_get_mac_id, droidtomac_get_pending_pair_pin, droidtomac_get_stats,
    droidtomac_pop_newly_trusted_device, droidtomac_remove_trusted_device, droidtomac_set_mac_id,
    droidtomac_start, droidtomac_stop, DroidToMacHandle, DroidToMacPendingPairPin, DroidToMacStats,
    DroidToMacTrustedDevice,
};
use droidtomac_protocol::{
    encode_audio_pcm16, hex_encode_16, PacketHeader, DEFAULT_CHANNELS, DEFAULT_FRAME_SAMPLES,
    DEFAULT_SAMPLE_RATE, MAX_PACKET_SIZE,
};
use std::f32::consts::TAU;
use std::ffi::{c_char, CString};
use std::net::{SocketAddr, UdpSocket};
use std::ptr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

struct MacReceiverGuard {
    handle: *mut DroidToMacHandle,
}

impl MacReceiverGuard {
    fn start_ephemeral(mac_id: [u8; 16]) -> (Self, u16) {
        unsafe {
            let handle = droidtomac_create();
            assert!(!handle.is_null(), "droidtomac_create returned null");
            let mac_hex = CString::new(hex_encode_16(&mac_id)).unwrap();
            assert_eq!(
                droidtomac_set_mac_id(handle, mac_hex.as_ptr()),
                DROIDTOMAC_OK
            );

            // Verify get_mac_id round-trip
            let mut got_mac = [0 as c_char; 33];
            assert_eq!(
                droidtomac_get_mac_id(handle, got_mac.as_mut_ptr(), got_mac.len()),
                DROIDTOMAC_OK
            );
            assert_eq!(c_buf_to_string(&got_mac), hex_encode_16(&mac_id));

            let mut rc = droidtomac_start(handle, 0, ptr::null());
            if rc == DROIDTOMAC_ERR_NO_BLACKHOLE {
                // On headless CI runners (Linux / clean macOS) without BlackHole 2ch installed,
                // exercise the full pairing & UDP pipeline against the test-only null audio sink.
                let null_dev = CString::new(TEST_NULL_AUDIO_DEVICE).unwrap();
                rc = droidtomac_start(handle, 0, null_dev.as_ptr());
            }
            assert_eq!(rc, DROIDTOMAC_OK, "expected receiver start to succeed");
            let port = droidtomac_get_bound_port(handle);
            assert!(port > 0);
            (Self { handle }, port)
        }
    }

    fn stats(&self) -> DroidToMacStats {
        unsafe {
            let mut stats: DroidToMacStats = std::mem::zeroed();
            assert_eq!(droidtomac_get_stats(self.handle, &mut stats), DROIDTOMAC_OK);
            stats
        }
    }

    fn pending_pin(&self) -> Option<DroidToMacPendingPairPin> {
        unsafe {
            let mut out: DroidToMacPendingPairPin = std::mem::zeroed();
            let rc = droidtomac_get_pending_pair_pin(self.handle, &mut out);
            assert!(rc == 0 || rc == 1, "unexpected pending pin rc={rc}");
            if rc == 1 {
                Some(out)
            } else {
                None
            }
        }
    }
}

impl Drop for MacReceiverGuard {
    fn drop(&mut self) {
        unsafe {
            let _ = droidtomac_stop(self.handle);
            droidtomac_destroy(self.handle);
        }
    }
}

fn c_buf_to_string(buf: &[c_char]) -> String {
    let bytes: Vec<u8> = buf
        .iter()
        .take_while(|&&c| c != 0)
        .map(|&c| c as u8)
        .collect();
    String::from_utf8_lossy(&bytes).into_owned()
}

fn poll_until(
    sender: &AndroidSenderEngine,
    timeout: Duration,
    mut predicate: impl FnMut(&PairPollResult) -> bool,
) -> PairPollResult {
    let deadline = Instant::now() + timeout;
    loop {
        let res = sender.poll_pairing().expect("poll_pairing ok");
        if predicate(&res) {
            return res;
        }
        assert!(
            Instant::now() < deadline,
            "timed out waiting for pairing state; last={res:?}"
        );
        thread::sleep(Duration::from_millis(5));
    }
}

fn make_sine_pcm(frames: usize) -> Vec<i16> {
    let total = frames * usize::from(DEFAULT_FRAME_SAMPLES);
    (0..total)
        .map(|i| {
            let t = i as f32 / DEFAULT_SAMPLE_RATE as f32;
            ((TAU * 1000.0 * t).sin() * 20_000.0) as i16
        })
        .collect()
}

fn wrong_pin_different_from(real_pin: &str) -> String {
    if real_pin == "0000" {
        "9999".to_string()
    } else {
        "0000".to_string()
    }
}

#[test]
fn e2e_first_time_pin_pairing_retry_approval_and_audio_stream() {
    let mac_id = [0xA1u8; 16];
    let client_id = [0xB2u8; 16];
    let (mac, port) = MacReceiverGuard::start_ephemeral(mac_id);

    let android = AndroidSenderEngine::new();
    android
        .start_pairing(
            "127.0.0.1",
            port,
            DEFAULT_SAMPLE_RATE,
            client_id,
            "Galaxy S26 Ultra",
            [0u8; 16],
        )
        .unwrap();

    // Audio is strictly blocked before PIN approval
    assert!(matches!(
        android.send_pcm16(&[1000i16; 480]),
        Err(SenderError::NotConnected)
    ));

    // Step 1: Android receives PIN_REQUIRED (5 attempts)
    let pin_req = poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::PinRequired { .. })
    });
    assert_eq!(
        pin_req,
        PairPollResult::PinRequired {
            remaining_attempts: 5
        }
    );

    // Step 2: Mac exposes the 4-digit PIN via C-FFI
    let pending = mac
        .pending_pin()
        .expect("Mac should have active pending PIN");
    let pin_str = c_buf_to_string(&pending.pin_code);
    assert_eq!(pin_str.len(), 4);
    assert!(pin_str.bytes().all(|b| b.is_ascii_digit()));
    assert_eq!(
        c_buf_to_string(&pending.client_id_hex),
        hex_encode_16(&client_id)
    );
    assert_eq!(c_buf_to_string(&pending.device_name), "Galaxy S26 Ultra");
    assert_eq!(pending.remaining_attempts, 5);
    assert!(pending.expires_in_secs > 0 && pending.expires_in_secs <= 60);

    // Step 3: Wrong PIN -> PIN_INVALID(4), audio still blocked
    let bad_pin = wrong_pin_different_from(&pin_str);
    android.submit_pair_pin(&bad_pin).unwrap();
    let inv = poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::PinInvalid { .. })
    });
    assert_eq!(
        inv,
        PairPollResult::PinInvalid {
            remaining_attempts: 4
        }
    );
    let pending_after_wrong = mac.pending_pin().expect("PIN still active with 4 attempts");
    assert_eq!(pending_after_wrong.remaining_attempts, 4);
    assert!(matches!(
        android.send_pcm16(&[1000i16; 480]),
        Err(SenderError::NotConnected)
    ));

    // Step 4: Correct PIN -> APPROVED + newly trusted device popped on Mac
    android.submit_pair_pin(&pin_str).unwrap();
    let approved = poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::Approved { .. })
    });
    let PairPollResult::Approved {
        mac_id: recv_mac_id,
        auth_token: recv_token,
    } = approved
    else {
        unreachable!();
    };
    assert_eq!(recv_mac_id, mac_id);
    assert_ne!(recv_token, [0u8; 16]);
    assert!(
        mac.pending_pin().is_none(),
        "pending PIN cleared after approval"
    );

    // Mac pops newly trusted device for persistence in UserDefaults
    unsafe {
        let mut dev: DroidToMacTrustedDevice = std::mem::zeroed();
        assert_eq!(droidtomac_pop_newly_trusted_device(mac.handle, &mut dev), 1);
        assert_eq!(
            c_buf_to_string(&dev.client_id_hex),
            hex_encode_16(&client_id)
        );
        assert_eq!(
            c_buf_to_string(&dev.auth_token_hex),
            hex_encode_16(&recv_token)
        );
        assert_eq!(c_buf_to_string(&dev.device_name), "Galaxy S26 Ultra");
        // Queue is now empty
        assert_eq!(droidtomac_pop_newly_trusted_device(mac.handle, &mut dev), 0);
    }

    // Step 5: Stream 25 audio frames (250 ms) at real-time cadence and observe live levels
    let pcm = make_sine_pcm(1);
    let mut max_rms: f32 = 0.0;
    let mut max_peak: f32 = 0.0;
    for _ in 0..25 {
        assert_eq!(android.send_pcm16(&pcm).unwrap(), 1);
        thread::sleep(Duration::from_millis(10));
        let live = mac.stats();
        max_rms = max_rms.max(live.rms);
        max_peak = max_peak.max(live.peak);
    }

    let stats = mac.stats();
    assert_eq!(stats.state, ReceiverState::Connected as u32);
    assert!(
        stats.packets_received >= 15,
        "expected >= 15 packets, got {}",
        stats.packets_received
    );
    assert_eq!(stats.rejected_untrusted_packets, 0);
    assert_eq!(c_buf_to_string(&stats.peer_name), "Galaxy S26 Ultra");
    assert!(
        max_rms > 0.05 && max_peak > 0.1,
        "expected live audio levels to rise (max_rms={max_rms}, max_peak={max_peak})"
    );

    // Verify dedicated connected device name helper
    unsafe {
        let mut name_buf = [0 as c_char; 65];
        assert_eq!(
            droidtomac_get_connected_device_name(mac.handle, name_buf.as_mut_ptr(), name_buf.len()),
            DROIDTOMAC_OK
        );
        assert_eq!(c_buf_to_string(&name_buf), "Galaxy S26 Ultra");
    }

    android.disconnect();
}

#[test]
fn e2e_five_wrong_pins_triggers_lockout_and_blocks_audio() {
    let (mac, port) = MacReceiverGuard::start_ephemeral([0xC1u8; 16]);
    let client_id = [0xC2u8; 16];

    let android = AndroidSenderEngine::new();
    android
        .start_pairing(
            "127.0.0.1",
            port,
            DEFAULT_SAMPLE_RATE,
            client_id,
            "Attacker Phone",
            [0u8; 16],
        )
        .unwrap();

    poll_until(&android, Duration::from_secs(2), |r| {
        matches!(
            r,
            PairPollResult::PinRequired {
                remaining_attempts: 5
            }
        )
    });

    let real_pin = c_buf_to_string(&mac.pending_pin().unwrap().pin_code);
    let wrong_pin = wrong_pin_different_from(&real_pin);

    // 4 wrong attempts -> PinInvalid with decreasing remaining attempts
    for expected_rem in [4u8, 3, 2, 1] {
        android.submit_pair_pin(&wrong_pin).unwrap();
        let res = poll_until(
            &android,
            Duration::from_secs(2),
            |r| matches!(r, PairPollResult::PinInvalid { remaining_attempts } if *remaining_attempts == expected_rem),
        );
        assert_eq!(
            res,
            PairPollResult::PinInvalid {
                remaining_attempts: expected_rem
            }
        );
    }

    // 5th wrong attempt -> RejectedTooManyAttempts
    android.submit_pair_pin(&wrong_pin).unwrap();
    let res = poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::RejectedTooManyAttempts)
    });
    assert_eq!(res, PairPollResult::RejectedTooManyAttempts);
    assert!(mac.pending_pin().is_none());

    // Zero trusted devices created and zero audio accepted
    unsafe {
        let mut dev: DroidToMacTrustedDevice = std::mem::zeroed();
        assert_eq!(droidtomac_pop_newly_trusted_device(mac.handle, &mut dev), 0);
    }
    assert!(matches!(
        android.send_pcm16(&[5000i16; 480]),
        Err(SenderError::NotConnected)
    ));
    let stats = mac.stats();
    assert_eq!(stats.packets_received, 0);
    assert_eq!(stats.state, ReceiverState::Listening as u32);
}

#[test]
fn e2e_mac_cancel_rejects_pending_pairing() {
    let (mac, port) = MacReceiverGuard::start_ephemeral([0xD1u8; 16]);
    let client_id = [0xD2u8; 16];

    let android = AndroidSenderEngine::new();
    android
        .start_pairing(
            "127.0.0.1",
            port,
            DEFAULT_SAMPLE_RATE,
            client_id,
            "Pixel 9",
            [0u8; 16],
        )
        .unwrap();

    poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::PinRequired { .. })
    });
    assert!(mac.pending_pin().is_some());

    // Mac user clicks Cancel
    unsafe {
        let cid_c = CString::new(hex_encode_16(&client_id)).unwrap();
        assert_eq!(
            droidtomac_cancel_pair_request(mac.handle, cid_c.as_ptr()),
            DROIDTOMAC_OK
        );
    }
    assert!(mac.pending_pin().is_none());

    let res = poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::RejectedCancelled)
    });
    assert_eq!(res, PairPollResult::RejectedCancelled);
    assert!(matches!(
        android.send_pcm16(&[1000i16; 480]),
        Err(SenderError::NotConnected)
    ));
}

#[test]
fn e2e_trusted_fast_reconnect_skips_pin_and_streams_immediately() {
    let mac_id = [0xE1u8; 16];
    let client_id = [0xE2u8; 16];
    let saved_token = [0xE3u8; 16];
    let (mac, port) = MacReceiverGuard::start_ephemeral(mac_id);

    // Preload persisted trusted device on Mac (as Swift does from UserDefaults)
    unsafe {
        let cid_c = CString::new(hex_encode_16(&client_id)).unwrap();
        let tok_c = CString::new(hex_encode_16(&saved_token)).unwrap();
        let name_c = CString::new("Pixel 10 Pro").unwrap();
        assert_eq!(
            droidtomac_add_trusted_device(
                mac.handle,
                cid_c.as_ptr(),
                tok_c.as_ptr(),
                name_c.as_ptr()
            ),
            DROIDTOMAC_OK
        );
    }

    let android = AndroidSenderEngine::new();
    android
        .start_pairing(
            "127.0.0.1",
            port,
            DEFAULT_SAMPLE_RATE,
            client_id,
            "Pixel 10 Pro",
            saved_token,
        )
        .unwrap();

    // Must immediately approve with ZERO PIN challenge created
    let res = poll_until(&android, Duration::from_secs(2), |r| {
        !matches!(r, PairPollResult::Waiting)
    });
    assert_eq!(
        res,
        PairPollResult::Approved {
            mac_id,
            auth_token: saved_token
        }
    );
    assert!(
        mac.pending_pin().is_none(),
        "trusted reconnect must never create a pending PIN"
    );

    // Stream immediately
    let pcm = make_sine_pcm(1);
    for _ in 0..10 {
        assert_eq!(android.send_pcm16(&pcm).unwrap(), 1);
        thread::sleep(Duration::from_millis(8));
    }
    thread::sleep(Duration::from_millis(60));

    let stats = mac.stats();
    assert_eq!(stats.state, ReceiverState::Connected as u32);
    assert!(stats.packets_received >= 8);
    assert_eq!(stats.rejected_untrusted_packets, 0);
    assert_eq!(c_buf_to_string(&stats.peer_name), "Pixel 10 Pro");

    android.disconnect();
}

#[test]
fn e2e_rogue_untrusted_udp_audio_injection_is_100_percent_dropped() {
    let (mac, port) = MacReceiverGuard::start_ephemeral([0xF1u8; 16]);
    let rogue = UdpSocket::bind("127.0.0.1:0").unwrap();
    let target = format!("127.0.0.1:{port}");
    let mut wire = [0u8; MAX_PACKET_SIZE];
    let pcm = make_sine_pcm(1);

    // Blast 12 well-formed Audio packets without pairing
    for seq in 0..12u32 {
        let header = PacketHeader::audio(
            0xDEAD_BEEF,
            seq,
            u64::from(seq) * u64::from(DEFAULT_FRAME_SAMPLES),
            DEFAULT_SAMPLE_RATE,
            DEFAULT_CHANNELS,
            DEFAULT_FRAME_SAMPLES,
            false,
        );
        let n = encode_audio_pcm16(&header, &pcm, &mut wire).unwrap();
        rogue.send_to(&wire[..n], &target).unwrap();
        thread::sleep(Duration::from_millis(4));
    }
    thread::sleep(Duration::from_millis(60));

    let stats = mac.stats();
    assert_eq!(stats.state, ReceiverState::Listening as u32);
    assert_eq!(stats.packets_received, 0);
    assert!(
        stats.rejected_untrusted_packets >= 12,
        "expected >= 12 dropped untrusted packets, got {}",
        stats.rejected_untrusted_packets
    );
    assert_eq!(stats.rms, 0.0);
    assert_eq!(stats.peak, 0.0);
}

#[test]
fn e2e_mid_stream_revocation_immediately_stops_audio() {
    let mac_id = [0x71u8; 16];
    let client_id = [0x72u8; 16];
    let saved_token = [0x73u8; 16];
    let (mac, port) = MacReceiverGuard::start_ephemeral(mac_id);

    unsafe {
        let cid_c = CString::new(hex_encode_16(&client_id)).unwrap();
        let tok_c = CString::new(hex_encode_16(&saved_token)).unwrap();
        let name_c = CString::new("Revoke Target").unwrap();
        assert_eq!(
            droidtomac_add_trusted_device(
                mac.handle,
                cid_c.as_ptr(),
                tok_c.as_ptr(),
                name_c.as_ptr()
            ),
            DROIDTOMAC_OK
        );
    }

    let android = AndroidSenderEngine::new();
    android
        .start_pairing(
            "127.0.0.1",
            port,
            DEFAULT_SAMPLE_RATE,
            client_id,
            "Revoke Target",
            saved_token,
        )
        .unwrap();

    poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::Approved { .. })
    });

    // Stream 10 frames so Mac enters Connected
    let pcm = make_sine_pcm(1);
    for _ in 0..10 {
        assert_eq!(android.send_pcm16(&pcm).unwrap(), 1);
        thread::sleep(Duration::from_millis(8));
    }
    thread::sleep(Duration::from_millis(60));

    let before = mac.stats();
    assert_eq!(before.state, ReceiverState::Connected as u32);
    assert!(before.packets_received >= 8);

    // Revoke device mid-stream on Mac
    unsafe {
        let cid_c = CString::new(hex_encode_16(&client_id)).unwrap();
        assert_eq!(
            droidtomac_remove_trusted_device(mac.handle, cid_c.as_ptr()),
            DROIDTOMAC_OK
        );
    }

    // Mac immediately returns to Listening with cleared peer name
    let after_revoke = mac.stats();
    assert_eq!(after_revoke.state, ReceiverState::Listening as u32);
    assert_eq!(c_buf_to_string(&after_revoke.peer_name), "");

    // Allow PairRejected(Revoked) packet to arrive at Android
    thread::sleep(Duration::from_millis(30));

    // Android detects revocation on heartbeat & poll and blocks audio
    assert!(matches!(
        android.send_heartbeat(),
        Err(SenderError::Revoked)
    ));
    assert_eq!(android.poll_pairing().unwrap(), PairPollResult::Revoked);
    assert!(matches!(
        android.send_pcm16(&pcm),
        Err(SenderError::NotConnected)
    ));

    // Reconnecting with the revoked token must NOT auto-approve (requires fresh PIN!)
    let android_retry = AndroidSenderEngine::new();
    android_retry
        .start_pairing(
            "127.0.0.1",
            port,
            DEFAULT_SAMPLE_RATE,
            client_id,
            "Revoke Target",
            saved_token,
        )
        .unwrap();
    let retry_res = poll_until(&android_retry, Duration::from_secs(2), |r| {
        !matches!(r, PairPollResult::Waiting)
    });
    assert_eq!(
        retry_res,
        PairPollResult::PinRequired {
            remaining_attempts: 5
        }
    );
}

#[test]
fn e2e_heartbeat_control_ack_round_trip_keeps_stream_healthy() {
    let mac_id = [0x81u8; 16];
    let client_id = [0x82u8; 16];
    let saved_token = [0x83u8; 16];
    let (mac, port) = MacReceiverGuard::start_ephemeral(mac_id);

    unsafe {
        let cid_c = CString::new(hex_encode_16(&client_id)).unwrap();
        let tok_c = CString::new(hex_encode_16(&saved_token)).unwrap();
        let name_c = CString::new("Heartbeat Phone").unwrap();
        assert_eq!(
            droidtomac_add_trusted_device(
                mac.handle,
                cid_c.as_ptr(),
                tok_c.as_ptr(),
                name_c.as_ptr()
            ),
            DROIDTOMAC_OK
        );
    }

    let android = AndroidSenderEngine::with_liveness_timeouts(
        Duration::from_millis(120),
        Duration::from_millis(400),
    );
    android
        .start_pairing(
            "127.0.0.1",
            port,
            DEFAULT_SAMPLE_RATE,
            client_id,
            "Heartbeat Phone",
            saved_token,
        )
        .unwrap();

    poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::Approved { .. })
    });

    // Exchange heartbeats & audio for > 250ms (more than 2x the 120ms reconnect threshold).
    // Mac must reply ControlAck to each Heartbeat so Android stays Connected throughout.
    let pcm = make_sine_pcm(1);
    for _ in 0..8 {
        assert_eq!(android.send_pcm16(&pcm).unwrap(), 1);
        assert_eq!(
            android.send_heartbeat().unwrap(),
            HeartbeatStatus::Connected
        );
        assert!(!android.is_reconnecting());
        thread::sleep(Duration::from_millis(35));
    }

    assert!(android.stats().connected);
    assert_eq!(mac.stats().state, ReceiverState::Connected as u32);
    android.disconnect();
}

#[test]
fn e2e_graceful_mac_stop_immediately_disconnects_android() {
    let mac_id = [0x91u8; 16];
    let client_id = [0x92u8; 16];
    let saved_token = [0x93u8; 16];
    let (mac, port) = MacReceiverGuard::start_ephemeral(mac_id);

    unsafe {
        let cid_c = CString::new(hex_encode_16(&client_id)).unwrap();
        let tok_c = CString::new(hex_encode_16(&saved_token)).unwrap();
        let name_c = CString::new("Graceful Quit Phone").unwrap();
        assert_eq!(
            droidtomac_add_trusted_device(
                mac.handle,
                cid_c.as_ptr(),
                tok_c.as_ptr(),
                name_c.as_ptr()
            ),
            DROIDTOMAC_OK
        );
    }

    let android = AndroidSenderEngine::new();
    android
        .start_pairing(
            "127.0.0.1",
            port,
            DEFAULT_SAMPLE_RATE,
            client_id,
            "Graceful Quit Phone",
            saved_token,
        )
        .unwrap();

    poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::Approved { .. })
    });

    let pcm = make_sine_pcm(1);
    for _ in 0..6 {
        assert_eq!(android.send_pcm16(&pcm).unwrap(), 1);
        thread::sleep(Duration::from_millis(8));
    }
    assert_eq!(mac.stats().state, ReceiverState::Connected as u32);

    // Stop Mac receiver cleanly (same path as applicationWillTerminate / Stop Listening)
    let stop_started = Instant::now();
    unsafe {
        assert_eq!(droidtomac_stop(mac.handle), DROIDTOMAC_OK);
    }

    // Android detects Mac's graceful Disconnect packet well under 200ms
    let deadline = Instant::now() + Duration::from_millis(200);
    let mut detected = false;
    while Instant::now() < deadline {
        match android.send_heartbeat() {
            Err(SenderError::PeerDisconnected) => {
                detected = true;
                break;
            }
            Ok(_) => thread::sleep(Duration::from_millis(5)),
            Err(other) => panic!("unexpected error after Mac stop: {other:?}"),
        }
    }
    assert!(
        detected,
        "Android should detect graceful Mac stop within 200ms (elapsed={:?})",
        stop_started.elapsed()
    );
    assert!(!android.stats().connected);
    assert_eq!(
        android.poll_pairing().unwrap(),
        PairPollResult::PeerDisconnected
    );
}

#[test]
fn e2e_simulated_packet_blackout_recovers_and_times_out_cleanly() {
    let mac_id = [0x94u8; 16];
    let client_id = [0x95u8; 16];
    let saved_token = [0x96u8; 16];
    let (mac, mac_port) = MacReceiverGuard::start_ephemeral(mac_id);

    unsafe {
        let cid_c = CString::new(hex_encode_16(&client_id)).unwrap();
        let tok_c = CString::new(hex_encode_16(&saved_token)).unwrap();
        let name_c = CString::new("Relay Phone").unwrap();
        assert_eq!(
            droidtomac_add_trusted_device(
                mac.handle,
                cid_c.as_ptr(),
                tok_c.as_ptr(),
                name_c.as_ptr()
            ),
            DROIDTOMAC_OK
        );
    }

    // Minimal local UDP relay so we can simulate clean Wi-Fi packet blackouts between
    // the real Android sender and real Mac receiver.
    let relay_sock = UdpSocket::bind("127.0.0.1:0").unwrap();
    let relay_port = relay_sock.local_addr().unwrap().port();
    relay_sock
        .set_read_timeout(Some(Duration::from_millis(5)))
        .unwrap();
    let mac_addr: SocketAddr = format!("127.0.0.1:{mac_port}").parse().unwrap();
    let relay_open = Arc::new(AtomicBool::new(true));
    let relay_stop = Arc::new(AtomicBool::new(false));

    let r_open = Arc::clone(&relay_open);
    let r_stop = Arc::clone(&relay_stop);
    let relay_thread = thread::spawn(move || {
        let mut buf = [0u8; MAX_PACKET_SIZE];
        let mut client_addr: Option<SocketAddr> = None;
        while !r_stop.load(Ordering::Acquire) {
            if let Ok((n, src)) = relay_sock.recv_from(&mut buf) {
                if !r_open.load(Ordering::Acquire) {
                    continue;
                }
                if src == mac_addr {
                    if let Some(dst) = client_addr {
                        let _ = relay_sock.send_to(&buf[..n], dst);
                    }
                } else {
                    client_addr = Some(src);
                    let _ = relay_sock.send_to(&buf[..n], mac_addr);
                }
            }
        }
    });

    let android = AndroidSenderEngine::with_liveness_timeouts(
        Duration::from_millis(120),
        Duration::from_millis(350),
    );
    android
        .start_pairing(
            "127.0.0.1",
            relay_port,
            DEFAULT_SAMPLE_RATE,
            client_id,
            "Relay Phone",
            saved_token,
        )
        .unwrap();

    poll_until(&android, Duration::from_secs(2), |r| {
        matches!(r, PairPollResult::Approved { .. })
    });

    let pcm = make_sine_pcm(1);
    assert_eq!(android.send_pcm16(&pcm).unwrap(), 1);
    assert_eq!(
        android.send_heartbeat().unwrap(),
        HeartbeatStatus::Connected
    );

    // Phase 1: Drop packets long enough to enter Reconnecting (> 120ms), then restore relay -> recovers to Connected
    relay_open.store(false, Ordering::Release);
    thread::sleep(Duration::from_millis(150));
    assert_eq!(
        android.send_heartbeat().unwrap(),
        HeartbeatStatus::Reconnecting
    );
    assert!(android.is_reconnecting());

    relay_open.store(true, Ordering::Release);
    let recovery_deadline = Instant::now() + Duration::from_secs(2);
    let mut recovered = false;
    while Instant::now() < recovery_deadline {
        if android.send_heartbeat().unwrap() == HeartbeatStatus::Connected {
            recovered = true;
            break;
        }
        thread::sleep(Duration::from_millis(20));
    }
    assert!(
        recovered,
        "Android should recover from Reconnecting to Connected when ACKs resume"
    );
    assert!(!android.is_reconnecting());
    assert_eq!(android.send_pcm16(&pcm).unwrap(), 1);

    // Phase 2: Sustained packet blackout past disconnect timeout (350ms) -> cleanly stops with PeerDisconnected
    relay_open.store(false, Ordering::Release);
    thread::sleep(Duration::from_millis(150));
    assert_eq!(
        android.send_heartbeat().unwrap(),
        HeartbeatStatus::Reconnecting
    );
    thread::sleep(Duration::from_millis(240));
    assert!(matches!(
        android.send_heartbeat(),
        Err(SenderError::PeerDisconnected)
    ));
    assert!(!android.stats().connected);
    assert_eq!(
        android.poll_pairing().unwrap(),
        PairPollResult::PeerDisconnected
    );

    relay_stop.store(true, Ordering::Release);
    let _ = relay_thread.join();
}
