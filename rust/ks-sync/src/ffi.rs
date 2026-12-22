//! Coarse-grained C ABI for `ks-sync`.
//!
//! All `unsafe` pointer dereferencing is confined to this module. Callers pass explicit byte
//! lengths for every buffer; buffers allocated by `ks_sync_link_receive` are wiped on free via
//! `ks_sync_free_bytes`.

use std::net::{IpAddr, TcpListener, TcpStream, ToSocketAddrs};
use std::slice;
use std::sync::Arc;
use std::time::Duration;

use zeroize::Zeroize;

use crate::pairing::{self, Desk, Guard};
use crate::tls::{self, Door, Own, Purpose, Session};
use crate::types::{Bytes32, LARGEST_MESSAGE, PairingTrouble, Secret};

pub const KS_SYNC_OK: i32 = 0;
pub const KS_SYNC_ERR_BAD_ARG: i32 = -1;
pub const KS_SYNC_ERR_IO: i32 = -2;
pub const KS_SYNC_ERR_TOO_SMALL: i32 = -3;
pub const KS_SYNC_ERR_KEY_MISMATCH: i32 = -4;
pub const KS_SYNC_ERR_TOO_LARGE: i32 = -5;

/// Opaque listening TCP socket handle.
pub struct KsSyncListener(pub(crate) TcpListener);

/// Opaque authenticated TLS 1.3 link session handle.
pub struct KsSyncSession(pub(crate) Session);

pub(crate) struct AutoDesk;

impl Desk for AutoDesk {
    fn agree(&self, _name: &str, _signs: &str) -> Result<(), PairingTrouble> {
        Ok(())
    }
    fn spend(&self) -> bool {
        true
    }
    fn right(&self) -> Result<(), PairingTrouble> {
        Ok(())
    }
}

pub(crate) struct FixedGuard {
    pub(crate) pin: Secret,
}

impl Desk for FixedGuard {
    fn agree(&self, _name: &str, _signs: &str) -> Result<(), PairingTrouble> {
        Ok(())
    }
    fn spend(&self) -> bool {
        true
    }
    fn right(&self) -> Result<(), PairingTrouble> {
        Ok(())
    }
}

impl Guard for FixedGuard {
    fn pin(&self) -> Result<Secret, PairingTrouble> {
        Ok(self.pin.clone())
    }
    fn open(&self) -> bool {
        true
    }
    fn room(&self, _key: Bytes32) -> Result<(), PairingTrouble> {
        Ok(())
    }
    fn keep(&self, _key: Bytes32, _name: &str, _token_hash: Bytes32) -> Result<(), PairingTrouble> {
        Ok(())
    }
}

pub(crate) fn connect_tcp(host: &str, port: u16, timeout: Duration) -> Result<TcpStream, PairingTrouble> {
    let mut addrs = (host, port)
        .to_socket_addrs()
        .map_err(|_| PairingTrouble::NotReached)?;
    let addr = addrs.next().ok_or(PairingTrouble::NotReached)?;
    TcpStream::connect_timeout(&addr, timeout).map_err(|_| PairingTrouble::NotReached)
}

pub(crate) fn allowed_door(flat_keys: &[u8]) -> Option<Door> {
    if flat_keys.is_empty() || !flat_keys.len().is_multiple_of(32) {
        return None;
    }
    let keys: Vec<Bytes32> = flat_keys
        .as_chunks::<32>()
        .0
        .iter()
        .map(|chunk| Bytes32(*chunk))
        .collect();
    Some(Arc::new(move |k| keys.contains(k)))
}

pub(crate) fn fingerprint_door(expected: Option<Bytes32>) -> Door {
    match expected {
        None => Arc::new(|_| true),
        Some(fp) => Arc::new(move |k| pairing::key_fingerprint(k) == fp),
    }
}

/// Generates a new Ed25519 PKCS#8 private key (DER bytes).
///
/// # Safety
/// `out_len` must be valid for writes. If `out_buf` is non-null, it must be valid for `out_cap` bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_generate_key(
    out_buf: *mut u8,
    out_cap: usize,
    out_len: *mut usize,
) -> i32 {
    if out_len.is_null() {
        return KS_SYNC_ERR_BAD_ARG;
    }
    let pkcs8 = Own::generate_pkcs8();
    // SAFETY: caller guarantees `out_len` is writable.
    unsafe { *out_len = pkcs8.len() };
    if out_buf.is_null() || out_cap < pkcs8.len() {
        return KS_SYNC_ERR_TOO_SMALL;
    }
    // SAFETY: caller guarantees `out_buf` is writable for `out_cap >= pkcs8.len()` bytes.
    unsafe {
        std::ptr::copy_nonoverlapping(pkcs8.as_ptr(), out_buf, pkcs8.len());
    }
    KS_SYNC_OK
}

/// Derives the 32-byte raw Ed25519 public key from a PKCS#8 private key.
///
/// # Safety
/// `pkcs8` must be valid for `pkcs8_len` reads and `out_pub32` must be valid for 32 writes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_public_key(
    pkcs8: *const u8,
    pkcs8_len: usize,
    out_pub32: *mut u8,
) -> i32 {
    if pkcs8.is_null() || out_pub32.is_null() {
        return KS_SYNC_ERR_BAD_ARG;
    }
    // SAFETY: caller guarantees valid slice.
    let bytes = unsafe { slice::from_raw_parts(pkcs8, pkcs8_len) };
    let Some(own) = Own::from_pkcs8(bytes) else {
        return KS_SYNC_ERR_BAD_ARG;
    };
    // SAFETY: caller guarantees 32 writable bytes.
    unsafe { std::ptr::copy_nonoverlapping(own.key.0.as_ptr(), out_pub32, 32) };
    KS_SYNC_OK
}

/// Writes the SHA-256 fingerprint of a 32-byte Ed25519 public key.
///
/// # Safety
/// `pub32` must be valid for 32 reads and `out_fp32` for 32 writes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_key_fingerprint(pub32: *const u8, out_fp32: *mut u8) -> i32 {
    if pub32.is_null() || out_fp32.is_null() {
        return KS_SYNC_ERR_BAD_ARG;
    }
    // SAFETY: caller guarantees 32 readable bytes.
    let key: [u8; 32] = unsafe { slice::from_raw_parts(pub32, 32) }
        .try_into()
        .expect("32 bytes");
    let fp = pairing::key_fingerprint(&Bytes32(key));
    // SAFETY: caller guarantees 32 writable bytes.
    unsafe { std::ptr::copy_nonoverlapping(fp.0.as_ptr(), out_fp32, 32) };
    KS_SYNC_OK
}

/// Writes an unbiased 6-digit ASCII PIN into `out_pin6`.
///
/// # Safety
/// `out_pin6` must be valid for 6 writes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_new_pin(out_pin6: *mut u8) -> i32 {
    if out_pin6.is_null() {
        return KS_SYNC_ERR_BAD_ARG;
    }
    let pin = pairing::new_pin();
    // SAFETY: `new_pin` always returns 6 ASCII bytes; caller guarantees 6 writable bytes.
    unsafe { std::ptr::copy_nonoverlapping(pin.reveal().as_ptr(), out_pin6, 6) };
    KS_SYNC_OK
}

/// Returns `1` if `ip_utf8` parses as a private/loopback/link-local IP address, `0` otherwise.
///
/// # Safety
/// `ip_utf8` must be valid for `ip_len` reads.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_is_private_ip(ip_utf8: *const u8, ip_len: usize) -> i32 {
    if ip_utf8.is_null() {
        return 0;
    }
    // SAFETY: caller guarantees valid slice.
    let bytes = unsafe { slice::from_raw_parts(ip_utf8, ip_len) };
    let Ok(text) = std::str::from_utf8(bytes) else {
        return 0;
    };
    let Ok(ip) = text.parse::<IpAddr>() else {
        return 0;
    };
    i32::from(tls::is_private(ip))
}

/// Binds a TCP listener on `host:port` (port 0 chooses an ephemeral port).
///
/// # Safety
/// `host_utf8` must be valid for `host_len` reads. Caller owns the returned handle until
/// `ks_sync_listener_close`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_listener_bind(
    host_utf8: *const u8,
    host_len: usize,
    port: u16,
) -> *mut KsSyncListener {
    if host_utf8.is_null() {
        return std::ptr::null_mut();
    }
    // SAFETY: caller guarantees valid slice.
    let Ok(host) = std::str::from_utf8(unsafe { slice::from_raw_parts(host_utf8, host_len) }) else {
        return std::ptr::null_mut();
    };
    let Ok(listener) = TcpListener::bind((host, port)) else {
        return std::ptr::null_mut();
    };
    Box::into_raw(Box::new(KsSyncListener(listener)))
}

/// Returns the bound port, or `0` on error.
///
/// # Safety
/// `listener` must be null or a live handle from `ks_sync_listener_bind`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_listener_port(listener: *const KsSyncListener) -> u16 {
    if listener.is_null() {
        return 0;
    }
    // SAFETY: caller guarantees live handle.
    unsafe { &*listener }
        .0
        .local_addr()
        .map(|a| a.port())
        .unwrap_or(0)
}

/// Closes and frees a listener handle.
///
/// # Safety
/// `listener` must be null or a live handle from `ks_sync_listener_bind`, freed at most once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_listener_close(listener: *mut KsSyncListener) {
    if !listener.is_null() {
        // SAFETY: caller transfers ownership back once.
        unsafe { drop(Box::from_raw(listener)) };
    }
}

/// Performs the listener side of an RFC 7250 TLS 1.3 link handshake against `allowed_keys`.
///
/// # Safety
/// All non-null pointers must remain valid for the duration of the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_link_accept(
    listener: *const KsSyncListener,
    own_pkcs8: *const u8,
    own_len: usize,
    allowed_keys: *const u8,
    allowed_len: usize,
    timeout_ms: u32,
    out_peer_key32: *mut u8,
) -> *mut KsSyncSession {
    if listener.is_null() || own_pkcs8.is_null() || allowed_keys.is_null() {
        return std::ptr::null_mut();
    }
    // SAFETY: caller guarantees valid pointers and lengths.
    let (listener, own_bytes, keys_bytes) = unsafe {
        (
            &*listener,
            slice::from_raw_parts(own_pkcs8, own_len),
            slice::from_raw_parts(allowed_keys, allowed_len),
        )
    };
    let (Some(own), Some(door)) = (Own::from_pkcs8(own_bytes), allowed_door(keys_bytes)) else {
        return std::ptr::null_mut();
    };
    let Ok((stream, _)) = listener.0.accept() else {
        return std::ptr::null_mut();
    };
    let timeout = Duration::from_millis(u64::from(timeout_ms).max(100));
    let Ok(mut session) = Session::accept(stream, own.listening(door), timeout) else {
        return std::ptr::null_mut();
    };
    if session.purpose != Purpose::Link {
        session.close();
        return std::ptr::null_mut();
    }
    session.unlock_link_budget();
    session.extend(Duration::from_secs(365 * 24 * 3600));
    if !out_peer_key32.is_null() {
        // SAFETY: caller guarantees 32 writable bytes when non-null.
        unsafe { std::ptr::copy_nonoverlapping(session.other.0.as_ptr(), out_peer_key32, 32) };
    }
    Box::into_raw(Box::new(KsSyncSession(session)))
}

/// Connects to `host:port` and performs an RFC 7250 TLS 1.3 link handshake pinned to `allowed_keys`.
///
/// # Safety
/// All non-null pointers must remain valid for the duration of the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_link_connect(
    host_utf8: *const u8,
    host_len: usize,
    port: u16,
    own_pkcs8: *const u8,
    own_len: usize,
    allowed_keys: *const u8,
    allowed_len: usize,
    timeout_ms: u32,
    out_peer_key32: *mut u8,
) -> *mut KsSyncSession {
    if host_utf8.is_null() || own_pkcs8.is_null() || allowed_keys.is_null() {
        return std::ptr::null_mut();
    }
    // SAFETY: caller guarantees valid pointers and lengths.
    let (host_bytes, own_bytes, keys_bytes) = unsafe {
        (
            slice::from_raw_parts(host_utf8, host_len),
            slice::from_raw_parts(own_pkcs8, own_len),
            slice::from_raw_parts(allowed_keys, allowed_len),
        )
    };
    let (Ok(host), Some(own), Some(door)) = (
        std::str::from_utf8(host_bytes),
        Own::from_pkcs8(own_bytes),
        allowed_door(keys_bytes),
    ) else {
        return std::ptr::null_mut();
    };
    let timeout = Duration::from_millis(u64::from(timeout_ms).max(100));
    let Ok(stream) = connect_tcp(host, port, timeout) else {
        return std::ptr::null_mut();
    };
    let Ok(mut session) = Session::connect(stream, &own, Purpose::Link, door, timeout) else {
        return std::ptr::null_mut();
    };
    session.unlock_link_budget();
    session.extend(Duration::from_secs(365 * 24 * 3600));
    if !out_peer_key32.is_null() {
        // SAFETY: caller guarantees 32 writable bytes when non-null.
        unsafe { std::ptr::copy_nonoverlapping(session.other.0.as_ptr(), out_peer_key32, 32) };
    }
    Box::into_raw(Box::new(KsSyncSession(session)))
}

/// Sends a framed binary message (up to [`LARGEST_MESSAGE`]) over an active link session.
///
/// # Safety
/// `session` must be a live handle and `data` valid for `data_len` reads.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_link_send(
    session: *mut KsSyncSession,
    data: *const u8,
    data_len: usize,
) -> i32 {
    if session.is_null() || (data.is_null() && data_len > 0) {
        return KS_SYNC_ERR_BAD_ARG;
    }
    if data_len > LARGEST_MESSAGE {
        return KS_SYNC_ERR_TOO_LARGE;
    }
    // SAFETY: caller guarantees live session and valid slice.
    let payload = if data_len == 0 {
        &[]
    } else {
        unsafe { slice::from_raw_parts(data, data_len) }
    };
    match unsafe { &mut *session }.0.send_bytes(payload) {
        Ok(()) => KS_SYNC_OK,
        Err(_) => KS_SYNC_ERR_IO,
    }
}

/// Receives the next framed binary message into a heap buffer that must be freed with
/// `ks_sync_free_bytes`.
///
/// # Safety
/// `session`, `out_ptr`, and `out_len` must be valid.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_link_receive(
    session: *mut KsSyncSession,
    max_bytes: usize,
    out_ptr: *mut *mut u8,
    out_len: *mut usize,
) -> i32 {
    if session.is_null() || out_ptr.is_null() || out_len.is_null() {
        return KS_SYNC_ERR_BAD_ARG;
    }
    let limit = max_bytes.min(LARGEST_MESSAGE);
    // SAFETY: caller guarantees live handle.
    let Ok(msg) = unsafe { &mut *session }.0.receive_bytes(limit) else {
        return KS_SYNC_ERR_IO;
    };
    let mut boxed: Box<[u8]> = msg.to_vec().into_boxed_slice();
    let len = boxed.len();
    let ptr = boxed.as_mut_ptr();
    std::mem::forget(boxed);
    // SAFETY: caller guarantees writable out pointers.
    unsafe {
        *out_ptr = ptr;
        *out_len = len;
    }
    KS_SYNC_OK
}

/// Wipes and frees a buffer returned by `ks_sync_link_receive`.
///
/// # Safety
/// `(ptr, len)` must match an allocation returned by `ks_sync_link_receive`, freed at most once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_free_bytes(ptr: *mut u8, len: usize) {
    if !ptr.is_null() {
        // SAFETY: reconstruct exact slice allocated via `into_boxed_slice`.
        let mut boxed = unsafe { Box::from_raw(std::ptr::slice_from_raw_parts_mut(ptr, len)) };
        boxed.zeroize();
    }
}

/// Closes and frees a link session handle.
///
/// # Safety
/// `session` must be null or a live handle, freed at most once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ks_sync_link_close(session: *mut KsSyncSession) {
    if !session.is_null() {
        // SAFETY: caller transfers ownership back once.
        unsafe { Box::from_raw(session).0.close() };
    }
}
