//! KS Utility (Rust): generic utilities only. Nothing here may know about any one app.
//!
//! Standard library only; no `unsafe` but in `sha256/chip.rs` (the chip's SHA-256 commands). Each module is self-contained:
//! - [`http_date`]: HTTP-date and `Retry-After` parsing (RFC 9110).
//! - [`journal`]: privacy-first local issue ledger (`fault-journal.jsonl` and `user-notes.jsonl`, D113/D114, Spec 96).
//! - [`backoff`]: exponential backoff with full jitter, and its jitter-only random source.
//! - [`content_range`]: `Content-Range` parsing (RFC 9110).
//! - [`content_disposition`]: the file name in `Content-Disposition` (RFC 6266/8187), and
//!   percent-decoding.
//! - [`ranges`]: half-open byte ranges and a merging range set.
//! - [`atomic`]: replace a file atomically (temp file, sync, rename).
//! - [`file_name`]: safe file names, "name (n).ext" numbering, and reserving a free name.
//! - [`media_type`]: file extensions for media types (`Content-Type`).
//! - [`message`]: message codes with parameters, so Rust never builds display sentences.
//! - [`token_bucket`]: token-bucket arithmetic for rate limits.
//! - [`app_update`]: is a newer version of the app out, and which file installs it (no network).
//! - [`sha256`]: SHA-256, to check a download against its published checksum.
//! - [`lang`]: the shared `common.*` texts in English and Hindi.
//! - [`theme`]: the System, Light and Dark choice (mode only).
//! - [`voice`]: bilingual EN/HI/Hinglish spoken number/currency normalizer, date hints, PCM zeroizer, and secret-redacted learnt-words normalizer.
//! - `selftest` (feature `ks-selftest`, DEV builds only): the suite's self-test helpers (sandbox folder, result line).
//! - `media` (feature `media`): probe a media file, merge video and audio, TS to MP4 (clean room).

#![deny(unsafe_code)]

#[cfg(feature = "app-update")]
pub mod app_update;
pub mod atomic;
#[cfg(feature = "http")]
pub mod backoff;
#[cfg(feature = "http")]
pub mod content_disposition;
#[cfg(feature = "http")]
pub mod content_range;
pub mod file_name;
#[cfg(feature = "http")]
pub mod http_date;
pub mod journal;
pub mod lang;
#[cfg(feature = "media")]
pub mod media;
#[cfg(feature = "http")]
pub mod media_type;
pub mod message;
#[cfg(feature = "http")]
pub mod ranges;
#[cfg(feature = "ks-selftest")]
pub mod selftest;
pub mod sha256;
pub mod theme;
#[cfg(feature = "http")]
pub mod token_bucket;
pub mod voice;
