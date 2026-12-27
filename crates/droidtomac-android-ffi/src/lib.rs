//! Android JNI bindings (`cdylib`) for `com.droidtomac.mic.nativebridge.DroidToMacNative`.
//!
//! See `docs/JNI_CONTRACT.md` for the exact Kotlin declarations, error codes,
//! pairing status codes, thread-safety rules, and stats array layout.

pub mod sender;

use crate::sender::{
    AndroidSenderEngine, ERR_INTERNAL, ERR_INVALID_ARG, ERR_INVALID_HANDLE, STATS_ARRAY_LEN,
};
use droidtomac_protocol::{hex_decode_16, PAIR_TOKEN_LEN};
use jni::objects::{JFloatArray, JObject, JObjectArray, JShortArray, JString};
use jni::sys::{jboolean, jint, jlong, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

unsafe fn borrow_engine<'a>(handle: jlong) -> Option<&'a AndroidSenderEngine> {
    if handle == 0 {
        return None;
    }
    let ptr = handle as usize as *const AndroidSenderEngine;
    ptr.as_ref()
}

/// `external fun nativeCreate(): Long`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeCreate(
    _env: JNIEnv,
    _this: JObject,
) -> jlong {
    catch_unwind(|| {
        let engine = Box::new(AndroidSenderEngine::new());
        Box::into_raw(engine) as usize as jlong
    })
    .unwrap_or(0)
}

/// `external fun nativeDestroy(handle: Long)`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeDestroy(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        let ptr = handle as usize as *mut AndroidSenderEngine;
        let boxed = Box::from_raw(ptr);
        boxed.disconnect();
    }));
}

/// `external fun nativeConnect(handle: Long, host: String, port: Int, sampleRate: Int): Int`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeConnect<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    host: JString<'local>,
    port: jint,
    sample_rate: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine) = (unsafe { borrow_engine(handle) }) else {
            return ERR_INVALID_HANDLE;
        };
        if !(1..=65535).contains(&port) || sample_rate < 0 {
            return ERR_INVALID_ARG;
        }
        let Ok(host_jstr) = env.get_string(&host) else {
            return ERR_INVALID_ARG;
        };
        let host_str: String = host_jstr.into();
        match engine.connect(&host_str, port as u16, sample_rate as u32) {
            Ok(()) => 0,
            Err(e) => e.code(),
        }
    }))
    .unwrap_or(ERR_INTERNAL)
}

/// `external fun nativeStartPairing(handle: Long, host: String, port: Int, sampleRate: Int, clientIdHex: String, deviceName: String, savedTokenHex: String): Int`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeStartPairing<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    host: JString<'local>,
    port: jint,
    sample_rate: jint,
    client_id_hex: JString<'local>,
    device_name: JString<'local>,
    saved_token_hex: JString<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine) = (unsafe { borrow_engine(handle) }) else {
            return ERR_INVALID_HANDLE;
        };
        if !(1..=65535).contains(&port) || sample_rate < 0 {
            return ERR_INVALID_ARG;
        }
        let Ok(host_jstr) = env.get_string(&host) else {
            return ERR_INVALID_ARG;
        };
        let Ok(cid_jstr) = env.get_string(&client_id_hex) else {
            return ERR_INVALID_ARG;
        };
        let Ok(name_jstr) = env.get_string(&device_name) else {
            return ERR_INVALID_ARG;
        };
        let Ok(tok_jstr) = env.get_string(&saved_token_hex) else {
            return ERR_INVALID_ARG;
        };

        let host_str: String = host_jstr.into();
        let cid_str: String = cid_jstr.into();
        let name_str: String = name_jstr.into();
        let tok_str: String = tok_jstr.into();

        let Some(client_id) = hex_decode_16(cid_str.trim()) else {
            return ERR_INVALID_ARG;
        };
        let saved_token = if tok_str.trim().is_empty() {
            [0u8; PAIR_TOKEN_LEN]
        } else {
            match hex_decode_16(tok_str.trim()) {
                Some(tok) => tok,
                None => return ERR_INVALID_ARG,
            }
        };

        match engine.start_pairing(
            &host_str,
            port as u16,
            sample_rate as u32,
            client_id,
            &name_str,
            saved_token,
        ) {
            Ok(()) => 0,
            Err(e) => e.code(),
        }
    }))
    .unwrap_or(ERR_INTERNAL)
}

/// `external fun nativeSubmitPairPin(handle: Long, pinCode: String): Int`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeSubmitPairPin<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    pin_code: JString<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine) = (unsafe { borrow_engine(handle) }) else {
            return ERR_INVALID_HANDLE;
        };
        let Ok(pin_jstr) = env.get_string(&pin_code) else {
            return ERR_INVALID_ARG;
        };
        let pin_str: String = pin_jstr.into();
        match engine.submit_pair_pin(&pin_str) {
            Ok(()) => 0,
            Err(e) => e.code(),
        }
    }))
    .unwrap_or(ERR_INTERNAL)
}

/// `external fun nativePollPairing(handle: Long, outStrings: Array<String>): Int`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativePollPairing<
    'local,
>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    out_strings: JObjectArray<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine) = (unsafe { borrow_engine(handle) }) else {
            return ERR_INVALID_HANDLE;
        };
        let Ok(len) = env.get_array_length(&out_strings) else {
            return ERR_INVALID_ARG;
        };
        if len < 2 {
            return ERR_INVALID_ARG;
        }

        let res = match engine.poll_pairing() {
            Ok(r) => r,
            Err(e) => return e.code(),
        };

        let (s0, s1) = res.output_strings();
        if let Some(v0) = s0 {
            let Ok(j0) = env.new_string(v0) else {
                return ERR_INTERNAL;
            };
            if env.set_object_array_element(&out_strings, 0, j0).is_err() {
                return ERR_INTERNAL;
            }
        }
        if let Some(v1) = s1 {
            let Ok(j1) = env.new_string(v1) else {
                return ERR_INTERNAL;
            };
            if env.set_object_array_element(&out_strings, 1, j1).is_err() {
                return ERR_INTERNAL;
            }
        }

        res.status_code()
    }))
    .unwrap_or(ERR_INTERNAL)
}

/// `external fun nativeDisconnect(handle: Long)`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeDisconnect(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(engine) = unsafe { borrow_engine(handle) } {
            engine.disconnect();
        }
    }));
}

/// `external fun nativeSetMuted(handle: Long, muted: Boolean)`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeSetMuted(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    muted: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(engine) = unsafe { borrow_engine(handle) } {
            engine.set_muted(muted == JNI_TRUE);
        }
    }));
}

/// `external fun nativeSendPcm16(handle: Long, pcm: ShortArray, sampleCount: Int): Int`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeSendPcm16<
    'local,
>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    pcm: JShortArray<'local>,
    sample_count: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine) = (unsafe { borrow_engine(handle) }) else {
            return ERR_INVALID_HANDLE;
        };
        if sample_count < 0 {
            return ERR_INVALID_ARG;
        }
        let Ok(array_len) = env.get_array_length(&pcm) else {
            return ERR_INVALID_ARG;
        };
        if sample_count > array_len {
            return ERR_INVALID_ARG;
        }
        let count = sample_count as usize;
        if count == 0 {
            return 0;
        }

        match engine.send_pcm16_via_chunks(count, |offset, dst| {
            env.get_short_array_region(&pcm, offset as i32, dst)
        }) {
            Ok(Ok(packets_sent)) => packets_sent.min(i32::MAX as usize) as jint,
            Ok(Err(e)) => e.code(),
            Err(_) => ERR_INTERNAL,
        }
    }))
    .unwrap_or(ERR_INTERNAL)
}

/// `external fun nativeSendHeartbeat(handle: Long): Int`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeSendHeartbeat(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine) = (unsafe { borrow_engine(handle) }) else {
            return ERR_INVALID_HANDLE;
        };
        match engine.send_heartbeat() {
            Ok(status) => status.status_code(),
            Err(e) => e.code(),
        }
    }))
    .unwrap_or(ERR_INTERNAL)
}

/// `external fun nativeGetStats(handle: Long, outStats: FloatArray): Int`
#[no_mangle]
pub extern "system" fn Java_com_droidtomac_mic_nativebridge_DroidToMacNative_nativeGetStats<
    'local,
>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    out_stats: JFloatArray<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine) = (unsafe { borrow_engine(handle) }) else {
            return ERR_INVALID_HANDLE;
        };
        let Ok(len) = env.get_array_length(&out_stats) else {
            return ERR_INVALID_ARG;
        };
        if (len as usize) < STATS_ARRAY_LEN {
            return ERR_INVALID_ARG;
        }
        let values = engine.stats().to_f32_array();
        match env.set_float_array_region(&out_stats, 0, &values) {
            Ok(()) => 0,
            Err(_) => ERR_INTERNAL,
        }
    }))
    .unwrap_or(ERR_INTERNAL)
}
