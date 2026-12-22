//! `ks-sync`: the shared Rust core for zero-cloud peer pairing and sync (`specs/sync.md`, D73).
//!
//! Reuses Karya Code's reviewed J-PAKE (RFC 8236 / 8235 over ristretto255, RFC 9496) and raw
//! Ed25519 TLS 1.3 (RFC 7250) design with the exact owner-approved crate versions:
//! `curve25519-dalek =4.1.3` (`serial` backend forced on `x86_64` for RUSTSEC-2026-0620),
//! `ring =0.17.14`, `rustls =0.23.46`, `rustls-webpki =0.103.17`, and `zeroize 1.9`.
//!
//! Every protocol and crypto module forbids `unsafe`; only the coarse-grained C ABI ([`ffi`])
//! and hand-written JNI bridge ([`jni`]) contain `unsafe` code.

// A RUSTFLAGS in the environment overrides all `rustflags` in .cargo/config.toml, and nobody would see it.
#[cfg(all(target_arch = "x86_64", not(curve25519_dalek_backend = "serial")))]
compile_error!(
    "curve25519-dalek 4.1.3 needs its serial backend here (RUSTSEC-2026-0620): add --cfg curve25519_dalek_backend=\"serial\" to RUSTFLAGS, or to the rustflags of this target in .cargo/config.toml"
);

pub mod ffi;
pub mod frame;
pub mod jni;
pub mod jpake;
pub mod pairing;
pub mod tls;
pub mod types;
