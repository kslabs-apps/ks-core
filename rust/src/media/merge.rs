// spec: none (the public remux API over this module's readers and writers: mp4_demux.rs,
// mkv_demux.rs, ts_demux.rs, mp4_mux.rs and mkv_mux.rs cite their specifications).

//! Merge separately downloaded video and audio into one file, and rewrite an MPEG transport
//! stream as MP4. Pure remux: packets are copied, never decoded or encoded.

use std::path::Path;

use super::demux::{DemuxTrack, Demuxer, Packet};
use super::error::{MResult, MediaError, MediaLimits, Reason};
use super::mkv_demux::MatroskaDemuxer;
use super::model::{CodecId, ContainerFormat, TrackType};
use super::mp4_demux::Mp4Demuxer;
use super::probe::detect_bytes;
use super::source::{ByteSource, FileSource};
use super::ts_demux::TsDemuxer;
use super::{mkv_mux, mp4_mux};

/// The container [`merge`] writes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum MergeFormat {
    /// Progressive MP4 with `moov` first (fast start): H.264, HEVC, AV1, VP9 with AAC, MP3, Opus,
    /// FLAC, AC-3, E-AC-3.
    Mp4,
    /// Matroska, written as WebM (DocType `webm`) when every track is VP8, VP9, AV1, Opus or Vorbis.
    Matroska,
}

impl MergeFormat {
    /// Whether this container can carry `codec` here. Lets an app choose MP4 when it can and
    /// Matroska otherwise, before downloading anything.
    pub fn can_carry(self, codec: CodecId) -> bool {
        use CodecId::*;
        match self {
            MergeFormat::Mp4 => matches!(codec, H264 | Hevc | Av1 | Vp9 | Aac | Mp3 | Opus | Flac | Ac3 | Eac3),
            MergeFormat::Matroska => {
                matches!(codec, H264 | Hevc | Av1 | Vp8 | Vp9 | Aac | Mp3 | Mp2 | Opus | Vorbis | Flac | Ac3 | Eac3)
            }
        }
    }
}

/// One track [`merge`] wrote.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MergedTrack {
    /// Which input it came from (index into the `inputs` given).
    pub input: usize,
    /// The track's index among that input's tracks, in file order.
    pub input_track: usize,
    pub kind: TrackType,
    pub codec: CodecId,
    /// Packets (frames) written.
    pub packets: u64,
    /// Bytes of sample data written.
    pub bytes: u64,
    /// The track's duration in microseconds.
    pub duration_us: i64,
}

/// What [`merge`] or [`remux_ts_to_mp4`] wrote.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MergeReport {
    pub tracks: Vec<MergedTrack>,
    /// The longest track's duration in microseconds.
    pub duration_us: i64,
}

/// Writes the video and audio tracks of every file in `inputs` (in input order, then track order)
/// into one `format` file at `output`, copying the packets without decoding them. Made for the
/// separate video and audio downloads of DASH sites (MP4/M4A or WebM, fragmented or not); any mix
/// of MP4, MOV, M4A, Matroska, WebM and MPEG-TS inputs works when `format` can carry their codecs
/// ([`MergeFormat::can_carry`]). Subtitle and data tracks are left out.
///
/// The output is written beside `output` and renamed over it at the end, so a failed or cut
/// merge never leaves a half-written `output`; `output` must not be one of the inputs.
/// Blocking: call it off the UI thread.
pub fn merge(inputs: &[&Path], output: &Path, format: MergeFormat) -> Result<MergeReport, MediaError> {
    merge_with_limits(inputs, output, format, MediaLimits::DEFAULT)
}

/// [`merge`] within `limits`.
pub fn merge_with_limits(
    inputs: &[&Path],
    output: &Path,
    format: MergeFormat,
    limits: MediaLimits,
) -> Result<MergeReport, MediaError> {
    if inputs.is_empty() {
        return Err(MediaError::new(Reason::Malformed, "no input to merge", None));
    }
    let out = std::fs::canonicalize(output).ok();
    let mut demuxers: Vec<Box<dyn Demuxer>> = Vec::with_capacity(inputs.len());
    let mut keeps: Vec<Vec<usize>> = Vec::with_capacity(inputs.len());
    for (i, path) in inputs.iter().enumerate() {
        if out.is_some() && std::fs::canonicalize(path).ok() == out {
            return Err(MediaError::new(Reason::Io, format!("the output is input {i}"), None));
        }
        let inner = open_path(path, limits).map_err(|e| prefix(e, i))?;
        let keep: Vec<usize> = inner
            .tracks()
            .iter()
            .enumerate()
            .filter(|(_, t)| matches!(t.kind, TrackType::Video | TrackType::Audio))
            .map(|(n, _)| n)
            .collect();
        for &n in &keep {
            let t = &inner.tracks()[n];
            if !format.can_carry(t.codec) {
                return Err(MediaError::new(
                    Reason::UnsupportedCodec,
                    format!("input {i} track {n}: {} cannot go into {format:?}", t.codec.name()),
                    None,
                ));
            }
        }
        demuxers.push(Box::new(TrackFilter::new(inner, &keep)));
        keeps.push(keep);
    }
    if keeps.iter().all(|k| k.is_empty()) {
        return Err(MediaError::new(Reason::Malformed, "the inputs have no video or audio track", None));
    }
    let written = match format {
        MergeFormat::Mp4 => mp4_mux::write(&mut demuxers, output, &limits)?,
        MergeFormat::Matroska => mkv_mux::write(&mut demuxers, output, &limits)?,
    };
    let tracks: Vec<MergedTrack> = written
        .into_iter()
        .map(|w| MergedTrack {
            input: w.input,
            input_track: keeps.get(w.input).and_then(|k| k.get(w.input_track)).copied().unwrap_or(w.input_track),
            kind: w.codec.track_type(),
            codec: w.codec,
            packets: w.packets,
            bytes: w.bytes,
            duration_us: w.duration_us,
        })
        .collect();
    let duration_us = tracks.iter().map(|t| t.duration_us).max().unwrap_or(0);
    Ok(MergeReport { tracks, duration_us })
}

/// Rewrites the MPEG transport stream at `input` (for example HLS segments joined into one
/// `.ts`; 188- or 192-octet packets) as a fast-start MP4 at `output`: H.264 or HEVC with AAC,
/// AC-3 or E-AC-3, packets copied without decoding. Written beside `output`, then renamed over it.
pub fn remux_ts_to_mp4(input: &Path, output: &Path) -> Result<MergeReport, MediaError> {
    let mut source = FileSource::open(input).map_err(|e| MediaError::new(Reason::Io, format!("cannot open: {e}"), None))?;
    let mut head = vec![0u8; 512];
    let n = source.read_at(0, &mut head).map_err(|e| MediaError::io(&e))?;
    head.truncate(n);
    let container = detect_bytes(&head);
    if !matches!(container, ContainerFormat::MpegTs | ContainerFormat::M2ts) {
        return Err(MediaError::new(Reason::UnsupportedContainer, "not an MPEG transport stream", None).in_container(container));
    }
    merge(&[input], output, MergeFormat::Mp4)
}

fn prefix(mut e: MediaError, input: usize) -> MediaError {
    e.message = format!("input {input}: {}", e.message);
    e
}

/// Opens the right reader for the file at `path`.
fn open_path(path: &Path, limits: MediaLimits) -> MResult<Box<dyn Demuxer>> {
    let mut source = FileSource::open(path).map_err(|e| MediaError::new(Reason::Io, format!("cannot open: {e}"), None))?;
    let mut head = vec![0u8; 512];
    let n = source.read_at(0, &mut head).map_err(|e| MediaError::io(&e))?;
    head.truncate(n);
    let container = detect_bytes(&head);
    let result: MResult<Box<dyn Demuxer>> = match container {
        ContainerFormat::Mp4 | ContainerFormat::Mov | ContainerFormat::M4a => {
            Mp4Demuxer::open(Box::new(source), limits).map(|d| Box::new(d) as Box<dyn Demuxer>)
        }
        ContainerFormat::Matroska | ContainerFormat::Webm => {
            MatroskaDemuxer::open(Box::new(source), limits).map(|d| Box::new(d) as Box<dyn Demuxer>)
        }
        ContainerFormat::MpegTs | ContainerFormat::M2ts => {
            TsDemuxer::open(Box::new(source), limits).map(|d| Box::new(d) as Box<dyn Demuxer>)
        }
        ContainerFormat::Unknown => Err(MediaError::new(Reason::UnknownFormat, "not a recognised media container", None)),
        other => Err(MediaError::new(Reason::UnsupportedContainer, format!("{} is not read here", other.name()), None)),
    };
    result.map_err(|e| e.in_container(container))
}

/// A demuxer that shows only some of another's tracks, renumbered from 0.
struct TrackFilter {
    inner: Box<dyn Demuxer>,
    tracks: Vec<DemuxTrack>,
    /// For each inner track, its new index, if kept.
    map: Vec<Option<usize>>,
}

impl TrackFilter {
    fn new(inner: Box<dyn Demuxer>, keep: &[usize]) -> Self {
        let tracks = keep.iter().map(|&n| inner.tracks()[n].clone()).collect();
        let mut map = vec![None; inner.tracks().len()];
        for (new, &old) in keep.iter().enumerate() {
            map[old] = Some(new);
        }
        TrackFilter { inner, tracks, map }
    }
}

impl Demuxer for TrackFilter {
    fn tracks(&self) -> &[DemuxTrack] {
        &self.tracks
    }

    fn next_packet(&mut self) -> MResult<Option<Packet>> {
        while let Some(mut p) = self.inner.next_packet()? {
            if let Some(Some(n)) = self.map.get(p.track) {
                p.track = *n;
                return Ok(Some(p));
            }
        }
        Ok(None)
    }
}
