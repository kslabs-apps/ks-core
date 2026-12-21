//! Shared wire types, limits, and error codes for `ks-sync`.
#![forbid(unsafe_code)]

use std::fmt;

use zeroize::Zeroize;

/// Protocol version spoken by peers. Peers with another number stop with [`PairingTrouble::OtherVersion`].
pub const PROTOCOL: u32 = 1;

/// Largest framed message carried over an established link (8 MiB).
pub const LARGEST_MESSAGE: usize = 8 << 20;

/// Largest number of paired devices allowed by the spec.
pub const MOST_DEVICES: usize = 8;

/// Longest device display name in Unicode scalar values.
pub const LONGEST_NAME: usize = 64;

/// Why a value or message was refused.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Invalid(pub &'static str);

impl fmt::Display for Invalid {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.0)
    }
}

impl std::error::Error for Invalid {}

/// 32 bytes (an Ed25519 public key, a SHA-256 fingerprint, or a token hash).
#[derive(Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct Bytes32(pub [u8; 32]);

impl fmt::Display for Bytes32 {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&hex(&self.0))
    }
}

impl fmt::Debug for Bytes32 {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        fmt::Display::fmt(self, f)
    }
}

impl TryFrom<&str> for Bytes32 {
    type Error = Invalid;

    fn try_from(text: &str) -> Result<Bytes32, Invalid> {
        unhex(text)
            .and_then(|b| b.try_into().ok())
            .map(Bytes32)
            .ok_or(Invalid("not 64 lowercase hex digits"))
    }
}

/// Lowercase hexadecimal encoding.
pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// Lowercase-only hexadecimal decoding, so each value has one canonical representation.
pub fn unhex(text: &str) -> Option<Vec<u8>> {
    let digit = |b: u8| match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        _ => None,
    };
    let (pairs, rest) = text.as_bytes().as_chunks::<2>();
    rest.is_empty()
        .then(|| pairs.iter().map(|[a, b]| Some(digit(*a)? << 4 | digit(*b)?)).collect())?
}

/// A private key, a pairing token, or a PIN. Wiped on drop and redacted from `Debug`.
#[derive(Clone, PartialEq, Eq)]
pub struct Secret(String);

impl Secret {
    pub fn new(text: String) -> Secret {
        Secret(text)
    }

    pub fn reveal(&self) -> &str {
        &self.0
    }
}

impl fmt::Debug for Secret {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Secret(…)")
    }
}

impl Drop for Secret {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

/// Whether a device name may be shown to the person during pairing: non-empty, bounded length,
/// no control characters and no Unicode bidi/line-separator overrides that could spoof it.
pub fn is_device_name(name: &str) -> bool {
    let turns = |c| {
        matches!(
            c,
            '\u{61c}' | '\u{200e}' | '\u{200f}' | '\u{2028}'..='\u{202e}' | '\u{2066}'..='\u{2069}'
        )
    };
    !name.trim().is_empty()
        && name.chars().count() <= LONGEST_NAME
        && !name.chars().any(|c| c.is_control() || turns(c))
}

/// Why a pairing attempt ended without pairing. Numeric codes are stable across C ABI and JNI.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PairingTrouble {
    WrongPin = 1,
    TooManyTries = 2,
    ClosedForAnHour = 3,
    TimeOver = 4,
    NotAgreed = 5,
    NotOpen = 6,
    Busy = 7,
    TooManyDevices = 8,
    NotReached = 9,
    NotPrivate = 10,
    OtherVersion = 11,
    Broken = 12,
    WrongKey = 13,
}

impl PairingTrouble {
    pub fn from_code(code: u8) -> Option<PairingTrouble> {
        match code {
            1 => Some(PairingTrouble::WrongPin),
            2 => Some(PairingTrouble::TooManyTries),
            3 => Some(PairingTrouble::ClosedForAnHour),
            4 => Some(PairingTrouble::TimeOver),
            5 => Some(PairingTrouble::NotAgreed),
            6 => Some(PairingTrouble::NotOpen),
            7 => Some(PairingTrouble::Busy),
            8 => Some(PairingTrouble::TooManyDevices),
            9 => Some(PairingTrouble::NotReached),
            10 => Some(PairingTrouble::NotPrivate),
            11 => Some(PairingTrouble::OtherVersion),
            12 => Some(PairingTrouble::Broken),
            13 => Some(PairingTrouble::WrongKey),
            _ => None,
        }
    }
}
