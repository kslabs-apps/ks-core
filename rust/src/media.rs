//! Clean-room media (specs/plan-media-engine.md, phase 1; behind the `media` feature): read a
//! file's container and tracks without decoding anything, merge separately downloaded video and
//! audio into one MP4 or Matroska file, and rewrite an MPEG transport stream as MP4. Pure remux:
//! no codec is decoded or encoded here (specs/clean-room.md, "Codecs").
//!
//! Written from free public specifications only, never from FFmpeg, libav, libVLC, GStreamer or
//! Media3 source; each file names its specification sections in its `spec:` header, and
//! `rust/src/media/SOURCES.md` lists them. It is the Rust twin of Kotlin's `media-core`: one
//! fixture corpus, one set of ffprobe baselines, two implementations.
//!
//! Files are untrusted input: every reader keeps [`MediaLimits`] and returns [`MediaError`]; none
//! panics on a bad file.

// Parts are used only by later parts of the feature while it grows.

mod boxes;
mod demux;
mod ebml;
mod codecs;
mod error;
mod matroska;
mod merge;
mod mkv_demux;
mod mkv_mux;
mod model;
mod mp4;
mod mp4_demux;
mod mp4_mux;
mod parameter_sets;
mod probe;
mod source;
mod ts_demux;
#[cfg(test)]
mod tests;

pub use merge::{MergeFormat, MergeReport, MergedTrack, merge, merge_with_limits, remux_ts_to_mp4};
pub use probe::{detect, probe, probe_bytes, probe_file};
pub use error::{MediaError, MediaLimits, Reason};
pub use model::{
    AudioInfo, CodecId, ColourInfo, ContainerFormat, DolbyVisionConfig, HdrFormat, LayoutIssue, MediaInfo, TrackInfo,
    TrackType, VideoInfo,
};
pub use source::{ByteSource, FileSource, SliceSource};
