//! Minimal hand-written JNI bridge for `com.ks.utility.sync.KsSyncNative` (zero `jni` crate).
//!
//! Vtable indices match the standard `JNINativeInterface_` layout verified against OpenJDK 17
//! (`jni.h`, unchanged since JNI 1.2):
//! - `6`  `FindClass`
//! - `14` `ThrowNew`
//! - `171` `GetArrayLength`
//! - `176` `NewByteArray`
//! - `200` `GetByteArrayRegion`
//! - `208` `SetByteArrayRegion`
//!
//! All secrets (PKCS#8 key, PIN, pairing token) cross the boundary as wipeable `byte[]` arrays
//! rather than immutable JVM `String` objects.
//!
//! # Safety
//! Every exported `Java_com_ks_utility_sync_KsSyncNative_*` function must only be invoked by the
//! JVM matching the exact signatures in `com.ks.utility.sync.KsSyncNative`, passing a valid
//! `JNIEnv` pointer for the calling thread and live opaque listener/session handles returned by
//! this library (each closed at most once).
#![allow(clippy::missing_safety_doc)]

use std::ffi::{CString, c_char, c_void};
use std::net::{IpAddr, TcpListener};
use std::sync::Arc;
use std::time::Duration;

use zeroize::Zeroizing;

use crate::ffi::{AutoDesk, FixedGuard, KsSyncListener, KsSyncSession, allowed_door, connect_tcp, fingerprint_door};
use crate::pairing;
use crate::tls::{self, Own, Purpose, Session};
use crate::types::{Bytes32, LARGEST_MESSAGE, Secret};

type JNIEnv = *mut *const *const c_void;
type JObject = *mut c_void;
type JClass = *mut c_void;
type JByteArray = *mut c_void;
type JSize = i32;
type JInt = i32;
type JLong = i64;
type JBoolean = u8;

const IDX_FIND_CLASS: usize = 6;
const IDX_THROW_NEW: usize = 14;
const IDX_GET_ARRAY_LENGTH: usize = 171;
const IDX_NEW_BYTE_ARRAY: usize = 176;
const IDX_GET_BYTE_ARRAY_REGION: usize = 200;
const IDX_SET_BYTE_ARRAY_REGION: usize = 208;

/// # Safety
/// `env` must be a valid JNI environment pointer from the JVM for the current thread.
unsafe fn vtable_fn(env: JNIEnv, index: usize) -> *const c_void {
    unsafe { *(*env).add(index) }
}

unsafe fn throw_sync_error(env: JNIEnv, code: &str, message: &str) {
    let find_class: extern "system" fn(JNIEnv, *const c_char) -> JClass =
        unsafe { std::mem::transmute(vtable_fn(env, IDX_FIND_CLASS)) };
    let throw_new: extern "system" fn(JNIEnv, JClass, *const c_char) -> JInt =
        unsafe { std::mem::transmute(vtable_fn(env, IDX_THROW_NEW)) };
    let class_name = CString::new("java/lang/IllegalStateException").expect("static");
    let cls = find_class(env, class_name.as_ptr());
    if !cls.is_null() {
        let text = CString::new(format!("{code}:{message}")).unwrap_or_else(|_| {
            CString::new(format!("{code}:error")).expect("static")
        });
        let _ = throw_new(env, cls, text.as_ptr());
    }
}

unsafe fn read_bytes(env: JNIEnv, array: JByteArray) -> Option<Zeroizing<Vec<u8>>> {
    if array.is_null() {
        return None;
    }
    let get_len: extern "system" fn(JNIEnv, JByteArray) -> JSize =
        unsafe { std::mem::transmute(vtable_fn(env, IDX_GET_ARRAY_LENGTH)) };
    let get_region: extern "system" fn(JNIEnv, JByteArray, JSize, JSize, *mut i8) =
        unsafe { std::mem::transmute(vtable_fn(env, IDX_GET_BYTE_ARRAY_REGION)) };
    let len = get_len(env, array);
    if len < 0 {
        return None;
    }
    let mut buf = Zeroizing::new(vec![0u8; len as usize]);
    if len > 0 {
        get_region(env, array, 0, len, buf.as_mut_ptr() as *mut i8);
    }
    Some(buf)
}

unsafe fn write_bytes(env: JNIEnv, data: &[u8]) -> JByteArray {
    let new_array: extern "system" fn(JNIEnv, JSize) -> JByteArray =
        unsafe { std::mem::transmute(vtable_fn(env, IDX_NEW_BYTE_ARRAY)) };
    let set_region: extern "system" fn(JNIEnv, JByteArray, JSize, JSize, *const i8) =
        unsafe { std::mem::transmute(vtable_fn(env, IDX_SET_BYTE_ARRAY_REGION)) };
    let Ok(len) = JSize::try_from(data.len()) else {
        unsafe { throw_sync_error(env, "TOO_LARGE", "byte array exceeds JNI size") };
        return std::ptr::null_mut();
    };
    let arr = new_array(env, len);
    if !arr.is_null() && len > 0 {
        set_region(env, arr, 0, len, data.as_ptr() as *const i8);
    }
    arr
}

fn pack_pair_result(peer_key: &Bytes32, second32_or_token: &[u8], signs: &str, name: &str) -> Zeroizing<Vec<u8>> {
    let mut out = Zeroizing::new(Vec::with_capacity(
        32 + second32_or_token.len() + 4 + signs.len() + name.len(),
    ));
    out.extend_from_slice(&peer_key.0);
    out.extend_from_slice(second32_or_token);
    let sb = signs.as_bytes();
    out.extend_from_slice(&(sb.len() as u16).to_be_bytes());
    out.extend_from_slice(sb);
    let nb = name.as_bytes();
    out.extend_from_slice(&(nb.len() as u16).to_be_bytes());
    out.extend_from_slice(nb);
    out
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeGenerateKey(
    env: JNIEnv,
    _cls: JClass,
) -> JByteArray {
    let pkcs8 = Own::generate_pkcs8();
    unsafe { write_bytes(env, &pkcs8) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativePublicKey(
    env: JNIEnv,
    _cls: JClass,
    pkcs8_arr: JByteArray,
) -> JByteArray {
    let Some(pkcs8) = (unsafe { read_bytes(env, pkcs8_arr) }) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "null private key") };
        return std::ptr::null_mut();
    };
    let Some(own) = Own::from_pkcs8(&pkcs8) else {
        unsafe { throw_sync_error(env, "BAD_KEY", "invalid Ed25519 PKCS#8 key") };
        return std::ptr::null_mut();
    };
    unsafe { write_bytes(env, &own.key.0) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeKeyFingerprint(
    env: JNIEnv,
    _cls: JClass,
    pub_arr: JByteArray,
) -> JByteArray {
    let Some(bytes) = (unsafe { read_bytes(env, pub_arr) }) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "null public key") };
        return std::ptr::null_mut();
    };
    let Ok(key): Result<[u8; 32], _> = bytes.as_slice().try_into() else {
        unsafe { throw_sync_error(env, "BAD_KEY", "public key must be 32 bytes") };
        return std::ptr::null_mut();
    };
    let fp = pairing::key_fingerprint(&Bytes32(key));
    unsafe { write_bytes(env, &fp.0) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeNewPin(
    env: JNIEnv,
    _cls: JClass,
) -> JByteArray {
    let pin = pairing::new_pin();
    unsafe { write_bytes(env, pin.reveal().as_bytes()) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeTokenHash(
    env: JNIEnv,
    _cls: JClass,
    token_arr: JByteArray,
) -> JByteArray {
    let Some(bytes) = (unsafe { read_bytes(env, token_arr) }) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "null token") };
        return std::ptr::null_mut();
    };
    let Ok(text) = std::str::from_utf8(&bytes) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "token is not UTF-8") };
        return std::ptr::null_mut();
    };
    let hash = pairing::token_hash(&Secret::new(text.to_owned()));
    unsafe { write_bytes(env, &hash.0) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeIsPrivateIp(
    env: JNIEnv,
    _cls: JClass,
    ip_arr: JByteArray,
) -> JBoolean {
    let Some(bytes) = (unsafe { read_bytes(env, ip_arr) }) else {
        return 0;
    };
    let Ok(text) = std::str::from_utf8(&bytes) else {
        return 0;
    };
    let Ok(ip) = text.parse::<IpAddr>() else {
        return 0;
    };
    u8::from(tls::is_private(ip))
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeListenerBind(
    env: JNIEnv,
    _cls: JClass,
    host_arr: JByteArray,
    port: JInt,
) -> JLong {
    let Some(host_bytes) = (unsafe { read_bytes(env, host_arr) }) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "null host") };
        return 0;
    };
    let (Ok(host), Ok(port)) = (std::str::from_utf8(&host_bytes), u16::try_from(port)) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "invalid host or port") };
        return 0;
    };
    match TcpListener::bind((host, port)) {
        Ok(listener) => Box::into_raw(Box::new(KsSyncListener(listener))) as JLong,
        Err(e) => {
            unsafe { throw_sync_error(env, "IO", &e.to_string()) };
            0
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeListenerPort(
    _env: JNIEnv,
    _cls: JClass,
    handle: JLong,
) -> JInt {
    if handle == 0 {
        return 0;
    }
    let listener = unsafe { &*(handle as *const KsSyncListener) };
    listener
        .0
        .local_addr()
        .map(|a| i32::from(a.port()))
        .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeListenerClose(
    _env: JNIEnv,
    _cls: JClass,
    handle: JLong,
) {
    if handle != 0 {
        unsafe { drop(Box::from_raw(handle as *mut KsSyncListener)) };
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativePairListen(
    env: JNIEnv,
    _cls: JClass,
    listener_handle: JLong,
    own_pkcs8_arr: JByteArray,
    own_name_arr: JByteArray,
    pin_arr: JByteArray,
    timeout_ms: JInt,
) -> JByteArray {
    if listener_handle == 0 {
        unsafe { throw_sync_error(env, "BAD_ARG", "null listener") };
        return std::ptr::null_mut();
    }
    let (Some(pkcs8), Some(name_b), Some(pin_b)) = (
        unsafe { read_bytes(env, own_pkcs8_arr) },
        unsafe { read_bytes(env, own_name_arr) },
        unsafe { read_bytes(env, pin_arr) },
    ) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "null pairing argument") };
        return std::ptr::null_mut();
    };
    let (Some(own), Ok(name), Ok(pin_s)) = (
        Own::from_pkcs8(&pkcs8),
        std::str::from_utf8(&name_b),
        std::str::from_utf8(&pin_b),
    ) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "invalid key, name, or pin") };
        return std::ptr::null_mut();
    };
    let listener = unsafe { &*(listener_handle as *const KsSyncListener) };
    let Ok((stream, _)) = listener.0.accept() else {
        unsafe { throw_sync_error(env, "NOT_REACHED", "accept failed") };
        return std::ptr::null_mut();
    };
    let timeout = Duration::from_millis(timeout_ms.max(100) as u64);
    let mut session = match Session::accept(stream, own.listening(Arc::new(|_| true)), timeout) {
        Ok(s) if s.purpose == Purpose::Pairing => s,
        Ok(s) => {
            s.close();
            unsafe { throw_sync_error(env, "BROKEN", "unexpected ALPN for pairing") };
            return std::ptr::null_mut();
        }
        Err(e) => {
            unsafe { throw_sync_error(env, "TLS", &e.to_string()) };
            return std::ptr::null_mut();
        }
    };
    let guard = FixedGuard {
        pin: Secret::new(pin_s.to_owned()),
    };
    match pairing::listen(&mut session, &own.key, name, &guard) {
        Ok(res) => {
            session.close();
            let packed = pack_pair_result(&res.peer_key, &res.token_hash.0, &res.signs, &res.peer_name);
            unsafe { write_bytes(env, &packed) }
        }
        Err(ended) => {
            session.close();
            unsafe { throw_sync_error(env, &format!("{:?}", ended.why), "pairing failed") };
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativePairJoin(
    env: JNIEnv,
    _cls: JClass,
    host_arr: JByteArray,
    port: JInt,
    own_pkcs8_arr: JByteArray,
    own_name_arr: JByteArray,
    pin_arr: JByteArray,
    pinned_fp_arr: JByteArray,
    timeout_ms: JInt,
) -> JByteArray {
    let (Some(host_b), Some(pkcs8), Some(name_b), Some(pin_b)) = (
        unsafe { read_bytes(env, host_arr) },
        unsafe { read_bytes(env, own_pkcs8_arr) },
        unsafe { read_bytes(env, own_name_arr) },
        unsafe { read_bytes(env, pin_arr) },
    ) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "null pairing argument") };
        return std::ptr::null_mut();
    };
    let pinned_fp = if pinned_fp_arr.is_null() {
        None
    } else {
        let Some(fp_b) = (unsafe { read_bytes(env, pinned_fp_arr) }) else {
            return std::ptr::null_mut();
        };
        let Ok(fp): Result<[u8; 32], _> = fp_b.as_slice().try_into() else {
            unsafe { throw_sync_error(env, "BAD_ARG", "pinned fingerprint must be 32 bytes") };
            return std::ptr::null_mut();
        };
        Some(Bytes32(fp))
    };
    let (Ok(host), Ok(port), Some(own), Ok(name), Ok(pin_s)) = (
        std::str::from_utf8(&host_b),
        u16::try_from(port),
        Own::from_pkcs8(&pkcs8),
        std::str::from_utf8(&name_b),
        std::str::from_utf8(&pin_b),
    ) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "invalid pairing argument") };
        return std::ptr::null_mut();
    };
    let timeout = Duration::from_millis(timeout_ms.max(100) as u64);
    let stream = match connect_tcp(host, port, timeout) {
        Ok(s) => s,
        Err(why) => {
            unsafe { throw_sync_error(env, &format!("{why:?}"), "connect failed") };
            return std::ptr::null_mut();
        }
    };
    let mut session = match Session::connect(
        stream,
        &own,
        Purpose::Pairing,
        fingerprint_door(pinned_fp),
        timeout,
    ) {
        Ok(s) => s,
        Err(e) => {
            unsafe { throw_sync_error(env, "WRONG_KEY", &e.to_string()) };
            return std::ptr::null_mut();
        }
    };
    let pin = Secret::new(pin_s.to_owned());
    match pairing::join(&mut session, &own.key, name, &pin, &AutoDesk) {
        Ok(res) => {
            session.close();
            let packed = pack_pair_result(
                &res.peer_key,
                res.token.reveal().as_bytes(),
                &res.signs,
                &res.peer_name,
            );
            unsafe { write_bytes(env, &packed) }
        }
        Err(ended) => {
            session.close();
            unsafe { throw_sync_error(env, &format!("{:?}", ended.why), "pairing failed") };
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeLinkAccept(
    env: JNIEnv,
    _cls: JClass,
    listener_handle: JLong,
    own_pkcs8_arr: JByteArray,
    allowed_keys_arr: JByteArray,
    timeout_ms: JInt,
) -> JLong {
    if listener_handle == 0 {
        unsafe { throw_sync_error(env, "BAD_ARG", "null listener") };
        return 0;
    }
    let (Some(pkcs8), Some(keys)) = (
        unsafe { read_bytes(env, own_pkcs8_arr) },
        unsafe { read_bytes(env, allowed_keys_arr) },
    ) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "null link argument") };
        return 0;
    };
    let (Some(own), Some(door)) = (Own::from_pkcs8(&pkcs8), allowed_door(&keys)) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "invalid key or allowed keys") };
        return 0;
    };
    let listener = unsafe { &*(listener_handle as *const KsSyncListener) };
    let Ok((stream, _)) = listener.0.accept() else {
        unsafe { throw_sync_error(env, "IO", "accept failed") };
        return 0;
    };
    let timeout = Duration::from_millis(timeout_ms.max(100) as u64);
    match Session::accept(stream, own.listening(door), timeout) {
        Ok(mut s) if s.purpose == Purpose::Link => {
            s.unlock_link_budget();
            s.extend(Duration::from_secs(365 * 24 * 3600));
            Box::into_raw(Box::new(KsSyncSession(s))) as JLong
        }
        Ok(s) => {
            s.close();
            unsafe { throw_sync_error(env, "BROKEN", "unexpected ALPN for link") };
            0
        }
        Err(e) => {
            unsafe { throw_sync_error(env, "HANDSHAKE", &e.to_string()) };
            0
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeLinkConnect(
    env: JNIEnv,
    _cls: JClass,
    host_arr: JByteArray,
    port: JInt,
    own_pkcs8_arr: JByteArray,
    allowed_keys_arr: JByteArray,
    timeout_ms: JInt,
) -> JLong {
    let (Some(host_b), Some(pkcs8), Some(keys)) = (
        unsafe { read_bytes(env, host_arr) },
        unsafe { read_bytes(env, own_pkcs8_arr) },
        unsafe { read_bytes(env, allowed_keys_arr) },
    ) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "null link argument") };
        return 0;
    };
    let (Ok(host), Ok(port), Some(own), Some(door)) = (
        std::str::from_utf8(&host_b),
        u16::try_from(port),
        Own::from_pkcs8(&pkcs8),
        allowed_door(&keys),
    ) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "invalid link argument") };
        return 0;
    };
    let timeout = Duration::from_millis(timeout_ms.max(100) as u64);
    let Ok(stream) = connect_tcp(host, port, timeout) else {
        unsafe { throw_sync_error(env, "NOT_REACHED", "connect failed") };
        return 0;
    };
    match Session::connect(stream, &own, Purpose::Link, door, timeout) {
        Ok(mut s) => {
            s.unlock_link_budget();
            s.extend(Duration::from_secs(365 * 24 * 3600));
            Box::into_raw(Box::new(KsSyncSession(s))) as JLong
        }
        Err(e) => {
            unsafe { throw_sync_error(env, "HANDSHAKE", &e.to_string()) };
            0
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeLinkPeerKey(
    env: JNIEnv,
    _cls: JClass,
    session_handle: JLong,
) -> JByteArray {
    if session_handle == 0 {
        unsafe { throw_sync_error(env, "BAD_ARG", "null session") };
        return std::ptr::null_mut();
    }
    let session = unsafe { &*(session_handle as *const KsSyncSession) };
    unsafe { write_bytes(env, &session.0.other.0) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeLinkBinding(
    env: JNIEnv,
    _cls: JClass,
    session_handle: JLong,
) -> JByteArray {
    if session_handle == 0 {
        unsafe { throw_sync_error(env, "BAD_ARG", "null session") };
        return std::ptr::null_mut();
    }
    let session = unsafe { &*(session_handle as *const KsSyncSession) };
    match session.0.binding() {
        Ok(b) => unsafe { write_bytes(env, &b) },
        Err(e) => {
            unsafe { throw_sync_error(env, "IO", &e.to_string()) };
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeLinkSend(
    env: JNIEnv,
    _cls: JClass,
    session_handle: JLong,
    data_arr: JByteArray,
) {
    if session_handle == 0 {
        unsafe { throw_sync_error(env, "BAD_ARG", "null session") };
        return;
    }
    let Some(data) = (unsafe { read_bytes(env, data_arr) }) else {
        unsafe { throw_sync_error(env, "BAD_ARG", "null payload") };
        return;
    };
    if data.len() > LARGEST_MESSAGE {
        unsafe { throw_sync_error(env, "TOO_LARGE", "message exceeds 8 MiB") };
        return;
    }
    let session = unsafe { &mut *(session_handle as *mut KsSyncSession) };
    if let Err(e) = session.0.send_bytes(&data) {
        unsafe { throw_sync_error(env, "IO", &e.to_string()) };
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeLinkReceive(
    env: JNIEnv,
    _cls: JClass,
    session_handle: JLong,
    max_bytes: JInt,
) -> JByteArray {
    if session_handle == 0 {
        unsafe { throw_sync_error(env, "BAD_ARG", "null session") };
        return std::ptr::null_mut();
    }
    let limit = (max_bytes.max(1) as usize).min(LARGEST_MESSAGE);
    let session = unsafe { &mut *(session_handle as *mut KsSyncSession) };
    match session.0.receive_bytes(limit) {
        Ok(data) => unsafe { write_bytes(env, &data) },
        Err(e) => {
            unsafe { throw_sync_error(env, "IO", &e.to_string()) };
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_ks_utility_sync_KsSyncNative_nativeLinkClose(
    _env: JNIEnv,
    _cls: JClass,
    session_handle: JLong,
) {
    if session_handle != 0 {
        unsafe { Box::from_raw(session_handle as *mut KsSyncSession).0.close() };
    }
}

// Keep JObject referenced cleanly when checking ABI signatures.
const _: Option<JObject> = None;
