// spec: RFC 9559 (Matroska Media Container Format Specification, October 2024) §5.1 (Segment and
// its schema: §5.1.1 SeekHead, §5.1.2 Info (TimestampScale, Duration), §5.1.3 Cluster (Timestamp,
// SimpleBlock, BlockGroup, Block, BlockDuration, ReferenceBlock), §5.1.4 Tracks (TrackEntry,
// §5.1.4.1.28 Video, §5.1.4.1.29 Audio, §5.1.4.1.31 ContentEncodings: ContentCompAlgo 3 header
// stripping)), §6.1 (top-level elements), §6.3 (SeekHead), §10.1-§10.2 (Block and SimpleBlock
// structure), §10.3 (lacing: §10.3.2 Xiph, §10.3.3 EBML, §10.3.4 fixed-size, §10.3.5 laced frame
// timestamps), §10.4 (random access points), §11 (timestamps: ticks, §11.2 block timestamps),
// §12 (language codes), §16 (Segment Position); RFC 8794 (EBML) §4-§7, §6.2 (unknown data size,
// the end of an unknown-sized element), §11.2 (EBML header, DocType); Matroska Media Container
// Codec Specifications (draft-ietf-cellar-codec, current draft) for the Codec IDs and CodecPrivate
// layouts of V_MPEG4/ISO/AVC, V_MPEGH/ISO/HEVC, V_AV1, V_VP8, V_VP9, A_AAC, A_OPUS, A_VORBIS,
// A_FLAC, A_AC3, A_EAC3, A_MPEG/L2, A_MPEG/L3 and the S_TEXT and other subtitle IDs; RFC 7845 §5.1
// (OpusHead, CodecDelay at 48 kHz); Xiph Vorbis I §4.2 (the three header packets); RFC 9639 §8
// ("fLaC" marker and metadata blocks).

//! Reads the packets of a Matroska or WebM file, in file order, with times in Matroska ticks.
//!
//! Times: a track's timescale is `1e9 / TimestampScale` ticks per second, so packet times are the
//! file's own ticks; when TimestampScale does not divide 1e9 the track counts nanoseconds instead
//! and every tick is multiplied out (exact, and nothing is refused). `pts` is the Cluster
//! Timestamp plus the block's relative timestamp, and `dts = pts`: Matroska stores presentation
//! times only (a muxer that needs decode times derives them by sorting). Laced frames after the
//! first are placed by DefaultDuration when the track has one. CodecDelay is not subtracted: it is
//! reported as [`DemuxTrack::priming_samples`], as the MP4 reader reports its audio edit.

use std::collections::VecDeque;

use super::demux::{CodecConfig, DemuxTrack, Demuxer, Packet, VideoColour, pixel_aspect};
use super::ebml::{self, Element, children, float, header_at, string, unsigned, vint_length};
use super::error::{MResult, MediaError, MediaLimits, Reason, fail};
use super::model::{CodecId, ContainerFormat, TrackType};
use super::source::{ByteSource, SourceReader, be, non_blank};

/// Matroska Element IDs (RFC 9559 §5.1, VINT_MARKER kept), shared with the writer.
pub(crate) mod ids {
    pub const SEGMENT: u64 = 0x1853_8067;
    pub const SEEK_HEAD: u64 = 0x114D_9B74;
    pub const SEEK: u64 = 0x4DBB;
    pub const SEEK_ID: u64 = 0x53AB;
    pub const SEEK_POSITION: u64 = 0x53AC;
    pub const INFO: u64 = 0x1549_A966;
    pub const TIMESTAMP_SCALE: u64 = 0x2A_D7B1;
    pub const DURATION: u64 = 0x4489;
    pub const MUXING_APP: u64 = 0x4D80;
    pub const WRITING_APP: u64 = 0x5741;
    pub const CLUSTER: u64 = 0x1F43_B675;
    pub const TIMESTAMP: u64 = 0xE7;
    pub const POSITION: u64 = 0xA7;
    pub const PREV_SIZE: u64 = 0xAB;
    pub const SIMPLE_BLOCK: u64 = 0xA3;
    pub const BLOCK_GROUP: u64 = 0xA0;
    pub const BLOCK: u64 = 0xA1;
    pub const BLOCK_DURATION: u64 = 0x9B;
    pub const REFERENCE_BLOCK: u64 = 0xFB;
    pub const ENCRYPTED_BLOCK: u64 = 0xAF;
    pub const SILENT_TRACKS: u64 = 0x5854;
    pub const TRACKS: u64 = 0x1654_AE6B;
    pub const TRACK_ENTRY: u64 = 0xAE;
    pub const TRACK_NUMBER: u64 = 0xD7;
    pub const TRACK_UID: u64 = 0x73C5;
    pub const TRACK_TYPE: u64 = 0x83;
    pub const FLAG_DEFAULT: u64 = 0x88;
    pub const FLAG_LACING: u64 = 0x9C;
    pub const DEFAULT_DURATION: u64 = 0x23_E383;
    pub const NAME: u64 = 0x536E;
    pub const LANGUAGE: u64 = 0x22_B59C;
    pub const LANGUAGE_BCP47: u64 = 0x22_B59D;
    pub const CODEC_ID: u64 = 0x86;
    pub const CODEC_PRIVATE: u64 = 0x63A2;
    pub const CODEC_DELAY: u64 = 0x56AA;
    pub const SEEK_PRE_ROLL: u64 = 0x56BB;
    pub const VIDEO: u64 = 0xE0;
    pub const PIXEL_WIDTH: u64 = 0xB0;
    pub const PIXEL_HEIGHT: u64 = 0xBA;
    pub const DISPLAY_WIDTH: u64 = 0x54B0;
    pub const DISPLAY_HEIGHT: u64 = 0x54BA;
    pub const DISPLAY_UNIT: u64 = 0x54B2; // 0 pixels, 3 display aspect ratio
    pub const COLOUR: u64 = 0x55B0;
    pub const MATRIX_COEFFICIENTS: u64 = 0x55B1;
    pub const BITS_PER_CHANNEL: u64 = 0x55B2;
    pub const RANGE: u64 = 0x55B9; // 1 broadcast (limited), 2 full
    pub const TRANSFER_CHARACTERISTICS: u64 = 0x55BA;
    pub const PRIMARIES: u64 = 0x55BB;
    pub const AUDIO: u64 = 0xE1;
    pub const SAMPLING_FREQUENCY: u64 = 0xB5;
    pub const OUTPUT_SAMPLING_FREQUENCY: u64 = 0x78B5;
    pub const CHANNELS: u64 = 0x9F;
    pub const BIT_DEPTH: u64 = 0x6264;
    pub const CONTENT_ENCODINGS: u64 = 0x6D80;
    pub const CONTENT_ENCODING: u64 = 0x6240;
    pub const CONTENT_ENCODING_ORDER: u64 = 0x5031;
    pub const CONTENT_ENCODING_SCOPE: u64 = 0x5032;
    pub const CONTENT_ENCODING_TYPE: u64 = 0x5033;
    pub const CONTENT_COMPRESSION: u64 = 0x5034;
    pub const CONTENT_COMP_ALGO: u64 = 0x4254;
    pub const CONTENT_COMP_SETTINGS: u64 = 0x4255;
    pub const CUES: u64 = 0x1C53_BB6B;
    pub const CUE_POINT: u64 = 0xBB;
    pub const CUE_TIME: u64 = 0xB3;
    pub const CUE_TRACK_POSITIONS: u64 = 0xB7;
    pub const CUE_TRACK: u64 = 0xF7;
    pub const CUE_CLUSTER_POSITION: u64 = 0xF1;
    pub const CUE_RELATIVE_POSITION: u64 = 0xF0;
    pub const TAGS: u64 = 0x1254_C367;
}

use ids::*;

/// §5.1.2: TimestampScale's default, 1 ms per tick.
const DEFAULT_TIMESTAMP_SCALE: u64 = 1_000_000;
/// The EBML header is small; a larger one is not a Matroska file.
const MAX_EBML_HEADER: u64 = 4096;
/// §10.3: at most 256 frames in one lace (the count is stored minus one in an octet).
const MAX_LACED_FRAMES: usize = 256;

/// The children of a Cluster that can appear (§5.1.3), global elements included.
const CLUSTER_CHILDREN: [u64; 9] =
    [TIMESTAMP, POSITION, PREV_SIZE, SIMPLE_BLOCK, BLOCK_GROUP, ENCRYPTED_BLOCK, SILENT_TRACKS, ebml::VOID, ebml::CRC32];

/// Why a track's packets cannot be returned.
#[derive(Debug, Clone)]
struct Refusal(Reason, String);

/// What the reader keeps per track besides [`DemuxTrack`].
#[derive(Debug, Clone, Default)]
struct TrackState {
    number: u64,
    /// DefaultDuration, in the track's ticks.
    default_duration: Option<u64>,
    /// Bytes removed by header stripping, put back before every frame.
    stripped: Vec<u8>,
    refused: Option<Refusal>,
}

/// The Cluster being read.
#[derive(Debug, Clone, Copy)]
struct ClusterState {
    /// The end of its data, `None` for an unknown size (it ends at an element it cannot hold).
    end: Option<u64>,
    timestamp: u64,
}

/// A Matroska or WebM demuxer.
pub(crate) struct MatroskaDemuxer {
    reader: SourceReader<'static>,
    tracks: Vec<DemuxTrack>,
    states: Vec<TrackState>,
    container: ContainerFormat,
    /// Ticks are multiplied by this to reach the tracks' timescale (1, or TimestampScale in ns).
    tick_factor: i64,
    /// Info's Duration in the tracks' timescale, when stated.
    #[cfg_attr(not(test), allow(dead_code))] // read by the tests
    duration: Option<f64>,
    /// The end of the Segment's data (the file size for an unknown size).
    segment_end: u64,
    /// Where the walk goes on.
    position: u64,
    cluster: Option<ClusterState>,
    pending: VecDeque<Packet>,
    done: bool,
}

/// The facts gathered at open.
#[derive(Default)]
struct Walk {
    seek_heads: usize,
    /// (element ID, absolute position) from the SeekHeads.
    seeks: Vec<(u64, u64)>,
    info: Option<Vec<u8>>,
    tracks: Option<Vec<u8>>,
    first_cluster: Option<u64>,
}

impl MatroskaDemuxer {
    /// Opens `source`: the EBML header, the Segment, the top-level elements before the first
    /// Cluster, and the Tracks (found before the first Cluster, through the SeekHead, or by a
    /// bounded forward walk of the top level after the Clusters).
    pub(crate) fn open(source: Box<dyn ByteSource>, limits: MediaLimits) -> MResult<Self> {
        let mut reader = SourceReader::new(source, limits);
        let container = read_ebml_header(&mut reader)?;
        Self::open_segment(reader, container).map_err(|e| e.in_container(container))
    }

    fn open_segment(mut reader: SourceReader<'static>, container: ContainerFormat) -> MResult<Self> {
        let header = header_at(&mut reader, 0)?.ok_or_else(|| MediaError::new(Reason::UnknownFormat, "empty file", Some(0)))?;
        let mut position = header.end().unwrap_or(u64::MAX);
        // The Segment, after any Void.
        let segment = loop {
            let Some(e) = header_at(&mut reader, position)? else {
                return fail(Reason::Malformed, "no Segment", position);
            };
            if e.id == SEGMENT {
                break e;
            }
            if e.id != ebml::VOID && e.id != ebml::CRC32 {
                return fail(Reason::Malformed, "no Segment after the EBML header", position);
            }
            position = known_end(&e)?;
        };
        let file_size = reader.size.unwrap_or(u64::MAX);
        let segment_start = segment.data_start;
        let segment_end = segment.end().map_or(file_size, |end| end.min(file_size));

        let mut walk = Walk::default();
        let mut at = segment_start;
        while at < segment_end {
            let Some(e) = header_at(&mut reader, at)? else { break };
            match e.id {
                CLUSTER => {
                    walk.first_cluster = Some(e.start);
                    break;
                }
                SEEK_HEAD => read_seek_head(&mut reader, &e, segment_start, &mut walk)?,
                INFO => walk.info = Some(read_element(&mut reader, &e)?),
                TRACKS => walk.tracks = Some(read_element(&mut reader, &e)?),
                ebml::EBML | SEGMENT => break,
                _ => {}
            }
            at = known_end(&e)?;
        }
        // Info or Tracks after the Clusters: the SeekHead first, then a bounded forward walk.
        for (id, slot) in [(INFO, 0usize), (TRACKS, 1)] {
            let missing = if slot == 0 { walk.info.is_none() } else { walk.tracks.is_none() };
            if !missing {
                continue;
            }
            let targets: Vec<u64> = walk.seeks.iter().filter(|s| s.0 == id).map(|s| s.1).collect();
            for target in targets {
                if let Ok(Some(e)) = header_at(&mut reader, target)
                    && e.id == id
                {
                    let bytes = read_element(&mut reader, &e)?;
                    if slot == 0 { walk.info = Some(bytes) } else { walk.tracks = Some(bytes) }
                    break;
                }
            }
        }
        if walk.tracks.is_none()
            && let Some(first) = walk.first_cluster
        {
            walk.tracks = scan_for(&mut reader, first, segment_end, TRACKS)?;
        }
        let Some(tracks_bytes) = walk.tracks else {
            return fail(Reason::Malformed, "no Tracks element", segment_start);
        };

        let (scale, duration) = match &walk.info {
            Some(info) => parse_info(info)?,
            None => (DEFAULT_TIMESTAMP_SCALE, None),
        };
        let (timescale, tick_factor) = if 1_000_000_000 % scale == 0 {
            ((1_000_000_000 / scale) as u32, 1i64)
        } else {
            let Ok(factor) = i64::try_from(scale) else {
                return fail(Reason::Malformed, "TimestampScale out of range", segment_start);
            };
            (1_000_000_000, factor)
        };
        let (tracks, states) = parse_tracks(&tracks_bytes, timescale, &reader.limits)?;
        let duration = duration.map(|d| d * tick_factor as f64);
        Ok(MatroskaDemuxer {
            reader,
            tracks,
            states,
            container,
            tick_factor,
            duration,
            segment_end,
            position: walk.first_cluster.unwrap_or(segment_end),
            cluster: None,
            pending: VecDeque::new(),
            done: walk.first_cluster.is_none(),
        })
    }

    /// Matroska or WebM, from the DocType.
    #[cfg_attr(not(test), allow(dead_code))] // read by the tests
    pub(crate) fn container(&self) -> ContainerFormat {
        self.container
    }

    /// Info's Duration in seconds, when the file states it.
    #[cfg_attr(not(test), allow(dead_code))] // read by the tests
    pub(crate) fn duration_seconds(&self) -> Option<f64> {
        let ts = self.tracks.first().map_or(1000, |t| t.timescale) as f64;
        self.duration.map(|d| d / ts)
    }

    fn ticks(&self, value: i64) -> MResult<i64> {
        value
            .checked_mul(self.tick_factor)
            .ok_or_else(|| MediaError::new(Reason::Malformed, "timestamp out of range", Some(self.position)))
    }

    /// Reads the next element of the walk; true when the walk can go on.
    fn step(&mut self) -> MResult<bool> {
        if let Some(cluster) = self.cluster {
            if cluster.end.is_some_and(|end| self.position >= end) {
                self.cluster = None;
                return Ok(true);
            }
            let Some(e) = header_at(&mut self.reader, self.position)? else {
                if cluster.end.is_some_and(|end| end > self.position) {
                    return fail(Reason::Truncated, "file ends inside a Cluster", self.position);
                }
                return Ok(false);
            };
            if cluster.end.is_none() && !CLUSTER_CHILDREN.contains(&e.id) {
                // RFC 8794 §6.2: an element that cannot be a child ends the unknown-sized Cluster.
                self.cluster = None;
                return Ok(true);
            }
            let end = known_end(&e)?;
            if cluster.end.is_some_and(|c| end > c) {
                return fail(Reason::Malformed, "element overruns its Cluster", e.start);
            }
            match e.id {
                TIMESTAMP => {
                    let bytes = read_element(&mut self.reader, &e)?;
                    let value = unsigned(&bytes, 0, bytes.len())
                        .ok_or_else(|| MediaError::new(Reason::Malformed, "bad Cluster Timestamp", Some(e.start)))?;
                    if value > i64::MAX as u64 / 2 {
                        return fail(Reason::Malformed, "Cluster Timestamp out of range", e.start);
                    }
                    if let Some(c) = self.cluster.as_mut() {
                        c.timestamp = value;
                    }
                }
                SIMPLE_BLOCK => {
                    let bytes = read_element(&mut self.reader, &e)?;
                    self.block(&bytes, 0, bytes.len(), None, None, e.start)?;
                }
                BLOCK_GROUP => {
                    let bytes = read_element(&mut self.reader, &e)?;
                    self.block_group(&bytes, e.start)?;
                }
                _ => {}
            }
            self.position = end;
            return Ok(true);
        }
        if self.position >= self.segment_end {
            return Ok(false);
        }
        let Some(e) = header_at(&mut self.reader, self.position)? else { return Ok(false) };
        match e.id {
            CLUSTER => {
                self.cluster = Some(ClusterState { end: e.end(), timestamp: 0 });
                self.position = e.data_start;
            }
            // Another EBML document or Segment: chained segments are not read.
            ebml::EBML | SEGMENT => return Ok(false),
            _ => self.position = known_end(&e)?,
        }
        Ok(true)
    }

    fn block_group(&mut self, bytes: &[u8], at: u64) -> MResult<()> {
        let mut block = None;
        let mut duration = None;
        let mut referenced = false;
        for (c, end) in children(bytes, 0, bytes.len()) {
            let from = c.data_start as usize;
            match c.id {
                BLOCK => block = Some((from, end)),
                BLOCK_DURATION => duration = unsigned(bytes, from, end),
                REFERENCE_BLOCK => referenced = true,
                _ => {}
            }
        }
        let Some((from, to)) = block else {
            return fail(Reason::Malformed, "BlockGroup without a Block", at);
        };
        // §10.4: a Block with no ReferenceBlock is a random access point.
        self.block(bytes, from, to, Some(!referenced), duration, at)
    }

    /// §10.1-§10.3: one Block or SimpleBlock in `bytes[from..to]`. `keyframe` is set for a Block
    /// (from its BlockGroup) and `None` for a SimpleBlock (its flags say).
    fn block(
        &mut self,
        bytes: &[u8],
        from: usize,
        to: usize,
        keyframe: Option<bool>,
        block_duration: Option<u64>,
        at: u64,
    ) -> MResult<()> {
        let malformed = |what: &str| MediaError::new(Reason::Malformed, format!("bad block: {what}"), Some(at));
        let data = bytes.get(from..to).ok_or_else(|| malformed("bounds"))?;
        let first = *data.first().ok_or_else(|| malformed("empty"))?;
        let n = vint_length(first);
        if n == 0 || n > 8 || data.len() < n + 3 {
            return Err(malformed("header"));
        }
        let number = be(data, 0, n) ^ (1u64 << (7 * n));
        let Some(index) = self.states.iter().position(|s| s.number == number) else {
            // A block of a track the Tracks element does not list is skipped.
            return Ok(());
        };
        if let Some(Refusal(reason, message)) = &self.states[index].refused {
            return Err(MediaError::new(*reason, message.clone(), Some(at)));
        }
        let relative = i16::from_be_bytes([data[n], data[n + 1]]) as i64;
        let flags = data[n + 2];
        let keyframe = keyframe.unwrap_or(flags & 0x80 != 0);
        let frames = lace(data, n + 3, (flags >> 1) & 3).ok_or_else(|| malformed("lacing"))?;
        let cluster = self.cluster.map_or(0, |c| c.timestamp) as i64;
        let base = self.ticks(cluster + relative)?;
        let state = &self.states[index];
        let count = frames.len() as u64;
        let block_ticks = match block_duration {
            Some(d) => Some(self.ticks(i64::try_from(d).map_err(|_| malformed("duration"))?)? as u64),
            None => None,
        };
        // §10.3.5: frames after the first follow at DefaultDuration; without it, the
        // BlockDuration is shared out, and failing both they keep the block's time.
        let step = state.default_duration.or(block_ticks.map(|d| d / count.max(1)));
        let frame_duration = if count > 1 { step } else { block_ticks.or(state.default_duration) };
        for (i, (s, e)) in frames.into_iter().enumerate() {
            let offset = step.unwrap_or(0).saturating_mul(i as u64);
            let pts = base.saturating_add(i64::try_from(offset).unwrap_or(i64::MAX));
            let mut out = Vec::with_capacity(state.stripped.len() + (e - s));
            out.extend_from_slice(&state.stripped);
            out.extend_from_slice(&data[s..e]);
            self.pending.push_back(Packet { track: index, dts: pts, pts, duration: frame_duration, keyframe, data: out });
        }
        Ok(())
    }
}

impl Demuxer for MatroskaDemuxer {
    fn tracks(&self) -> &[DemuxTrack] {
        &self.tracks
    }

    fn next_packet(&mut self) -> MResult<Option<Packet>> {
        loop {
            if let Some(p) = self.pending.pop_front() {
                return Ok(Some(p));
            }
            if self.done {
                return Ok(None);
            }
            match self.step() {
                Ok(true) => {}
                Ok(false) => self.done = true,
                Err(e) => {
                    self.done = true;
                    self.pending.clear();
                    return Err(e.in_container(self.container));
                }
            }
        }
    }
}

/// §10.3: the frames of a block whose frame data starts at `at`, as ranges of `data`.
fn lace(data: &[u8], at: usize, lacing: u8) -> Option<Vec<(usize, usize)>> {
    if lacing == 0 {
        return Some(vec![(at, data.len())]);
    }
    let count = *data.get(at)? as usize + 1;
    let mut at = at + 1;
    let mut sizes = Vec::with_capacity(count);
    match lacing {
        // §10.3.2 Xiph: each size but the last as a run of 255s and a final octet below 255.
        1 => {
            for _ in 0..count - 1 {
                let mut size = 0usize;
                loop {
                    let b = *data.get(at)?;
                    at += 1;
                    size += b as usize;
                    if b != 255 {
                        break;
                    }
                }
                sizes.push(size);
            }
        }
        // §10.3.3 EBML: the first size as a VINT, then signed VINT differences.
        3 if count > 1 => {
            let (first, n) = read_vint(data, at)?;
            at += n;
            let mut size = i64::try_from(first).ok()?;
            sizes.push(usize::try_from(size).ok()?);
            for _ in 1..count - 1 {
                let (raw, n) = read_vint(data, at)?;
                at += n;
                let bias = (1i64 << (7 * n - 1)) - 1;
                size = size.checked_add(raw as i64 - bias)?;
                sizes.push(usize::try_from(size).ok()?);
            }
        }
        // One laced frame: no sizes are stored.
        3 => {}
        // §10.3.4 fixed-size: the rest split evenly.
        2 => {
            let rest = data.len().checked_sub(at)?;
            if rest % count != 0 {
                return None;
            }
            return Some((0..count).map(|i| (at + i * rest / count, at + (i + 1) * rest / count)).collect());
        }
        _ => return None,
    }
    if count > MAX_LACED_FRAMES {
        return None;
    }
    let mut frames = Vec::with_capacity(count);
    for size in sizes {
        let end = at.checked_add(size)?;
        if end > data.len() {
            return None;
        }
        frames.push((at, end));
        at = end;
    }
    frames.push((at, data.len()));
    Some(frames)
}

/// RFC 8794 §4: a VINT's value (marker removed) and length at `at`.
fn read_vint(data: &[u8], at: usize) -> Option<(u64, usize)> {
    let n = vint_length(*data.get(at)?);
    if n == 0 || n > 8 || at + n > data.len() {
        return None;
    }
    Some((be(data, at, n) ^ (1u64 << (7 * n)), n))
}

/// The end of an element that must have a known size.
fn known_end(e: &Element) -> MResult<u64> {
    e.end().ok_or_else(|| MediaError::new(Reason::Malformed, "unknown size where it is not allowed", Some(e.start)))
}

/// An element's data, which must have a known size within the limits.
fn read_element(reader: &mut SourceReader, e: &Element) -> MResult<Vec<u8>> {
    let size = e.size.ok_or_else(|| MediaError::new(Reason::Malformed, "unknown size where it is not allowed", Some(e.start)))?;
    reader.read_fully(e.data_start, size)
}

/// RFC 8794 §11.2: the EBML header and its DocType.
fn read_ebml_header(reader: &mut SourceReader) -> MResult<ContainerFormat> {
    let first = reader.peek(0, 4)?;
    if first.len() < 4 || first[..] != [0x1A, 0x45, 0xDF, 0xA3] {
        return Err(MediaError::new(Reason::UnknownFormat, "not an EBML file", Some(0)));
    }
    let Some(e) = header_at(reader, 0)? else {
        return Err(MediaError::new(Reason::UnknownFormat, "not an EBML file", Some(0)));
    };
    let size = e.size.unwrap_or(u64::MAX);
    if size > MAX_EBML_HEADER {
        return fail(Reason::Malformed, "EBML header too large", 0);
    }
    let bytes = reader.read_fully(e.data_start, size)?;
    let mut doc_type = None;
    for (c, end) in children(&bytes, 0, bytes.len()) {
        let from = c.data_start as usize;
        match c.id {
            ebml::DOC_TYPE => doc_type = Some(string(&bytes, from, end)),
            ebml::EBML_MAX_ID_LENGTH if unsigned(&bytes, from, end).is_none_or(|v| v > 4) => {
                return fail(Reason::UnsupportedContainer, "EBMLMaxIDLength over 4", c.start);
            }
            ebml::EBML_MAX_SIZE_LENGTH if unsigned(&bytes, from, end).is_none_or(|v| v > 8) => {
                return fail(Reason::UnsupportedContainer, "EBMLMaxSizeLength over 8", c.start);
            }
            _ => {}
        }
    }
    match doc_type.as_deref() {
        Some("matroska") => Ok(ContainerFormat::Matroska),
        Some("webm") => Ok(ContainerFormat::Webm),
        Some(_) => Err(MediaError::new(Reason::UnsupportedContainer, "EBML document that is not Matroska", Some(0))),
        None => Err(MediaError::new(Reason::Malformed, "EBML header without a DocType", Some(0))),
    }
}

/// §5.1.1 and §6.3: a SeekHead's entries, and the SeekHeads it points to (within the limit).
fn read_seek_head(reader: &mut SourceReader, e: &Element, segment_start: u64, walk: &mut Walk) -> MResult<()> {
    let mut queue = vec![*e];
    while let Some(head) = queue.pop() {
        walk.seek_heads += 1;
        if walk.seek_heads > reader.limits.max_seek_heads {
            return fail(Reason::LimitExceeded, "too many SeekHeads", head.start);
        }
        let bytes = read_element(reader, &head)?;
        for (seek, end) in children(&bytes, 0, bytes.len()) {
            if seek.id != SEEK {
                continue;
            }
            let (mut id, mut position) = (None, None);
            for (c, c_end) in children(&bytes, seek.data_start as usize, end) {
                match c.id {
                    SEEK_ID => id = unsigned(&bytes, c.data_start as usize, c_end),
                    SEEK_POSITION => position = unsigned(&bytes, c.data_start as usize, c_end),
                    _ => {}
                }
            }
            let (Some(id), Some(position)) = (id, position) else { continue };
            let Some(absolute) = segment_start.checked_add(position) else { continue };
            if id == SEEK_HEAD {
                // A chained SeekHead (§25.2): followed once, if it is one and not this one.
                if absolute != head.start
                    && walk.seeks.iter().all(|s| s != &(SEEK_HEAD, absolute))
                    && let Ok(Some(next)) = header_at(reader, absolute)
                    && next.id == SEEK_HEAD
                {
                    queue.push(next);
                }
            }
            walk.seeks.push((id, absolute));
        }
    }
    Ok(())
}

/// The top level from `from` to `to`, Clusters of unknown size walked through, until an element
/// with `id`: its data, or `None`. Every header read counts against the element limit.
fn scan_for(reader: &mut SourceReader, from: u64, to: u64, id: u64) -> MResult<Option<Vec<u8>>> {
    let mut at = from;
    while at < to {
        let Some(e) = header_at(reader, at)? else { return Ok(None) };
        if e.id == id {
            return read_element(reader, &e).map(Some);
        }
        match (e.id, e.size) {
            (CLUSTER, None) => {
                // Walk the children to the first element that cannot be one.
                at = e.data_start;
                loop {
                    let Some(c) = header_at(reader, at)? else { return Ok(None) };
                    if !CLUSTER_CHILDREN.contains(&c.id) {
                        break;
                    }
                    at = known_end(&c)?;
                }
            }
            (ebml::EBML | SEGMENT, _) => return Ok(None),
            _ => at = known_end(&e)?,
        }
    }
    Ok(None)
}

/// §5.1.2: TimestampScale (ns per tick) and Duration (ticks).
fn parse_info(bytes: &[u8]) -> MResult<(u64, Option<f64>)> {
    let mut scale = DEFAULT_TIMESTAMP_SCALE;
    let mut duration = None;
    for (c, end) in children(bytes, 0, bytes.len()) {
        let from = c.data_start as usize;
        match c.id {
            TIMESTAMP_SCALE => {
                scale = unsigned(bytes, from, end).ok_or_else(|| MediaError::new(Reason::Malformed, "bad TimestampScale", None))?
            }
            DURATION => duration = float(bytes, from, end).filter(|d| d.is_finite() && *d >= 0.0),
            _ => {}
        }
    }
    if scale == 0 {
        return Err(MediaError::new(Reason::Malformed, "TimestampScale 0", None));
    }
    Ok((scale, duration))
}

/// §5.1.4: every TrackEntry.
fn parse_tracks(bytes: &[u8], timescale: u32, limits: &MediaLimits) -> MResult<(Vec<DemuxTrack>, Vec<TrackState>)> {
    let mut tracks = Vec::new();
    let mut states: Vec<TrackState> = Vec::new();
    for (entry, end) in children(bytes, 0, bytes.len()) {
        if entry.id != TRACK_ENTRY {
            continue;
        }
        if tracks.len() >= limits.max_tracks {
            return Err(MediaError::new(Reason::LimitExceeded, format!("more than {} tracks", limits.max_tracks), None));
        }
        let (track, state) = parse_track_entry(bytes, entry.data_start as usize, end, timescale)?;
        if state.number == 0 || states.iter().any(|s| s.number == state.number) {
            return Err(MediaError::new(Reason::Malformed, "missing or repeated TrackNumber", None));
        }
        tracks.push(track);
        states.push(state);
    }
    if tracks.is_empty() {
        return Err(MediaError::new(Reason::Malformed, "no TrackEntry", None));
    }
    Ok((tracks, states))
}

/// ns to `timescale` ticks, rounded to nearest.
fn ns_to_ticks(ns: u64, timescale: u32) -> u64 {
    ((ns as u128 * timescale as u128 + 500_000_000) / 1_000_000_000).min(u64::MAX as u128) as u64
}

fn parse_track_entry(bytes: &[u8], from: usize, to: usize, timescale: u32) -> MResult<(DemuxTrack, TrackState)> {
    let mut state = TrackState::default();
    let mut track_type = 0u64;
    let mut codec_id = String::new();
    let mut private: Option<Vec<u8>> = None;
    let mut codec_delay = 0u64;
    let mut language = None;
    let mut bcp47 = None;
    let mut name = None;
    let mut is_default = true;
    let (mut width, mut height) = (0u32, 0u32);
    let (mut display_width, mut display_height, mut display_unit) = (None, None, 0u64);
    let mut colour = VideoColour::default();
    let (mut rate, mut output_rate, mut channels, mut bits) = (8000.0f64, None, 1u64, 0u64);
    let mut encodings: Vec<(u64, u64, u64, u64, Vec<u8>)> = Vec::new();
    let mut default_duration_ns = None;
    let uint = |f: usize, t: usize| unsigned(bytes, f, t).unwrap_or(0);
    for (c, end) in children(bytes, from, to) {
        let f = c.data_start as usize;
        match c.id {
            TRACK_NUMBER => state.number = uint(f, end),
            TRACK_TYPE => track_type = uint(f, end),
            CODEC_ID => codec_id = string(bytes, f, end),
            CODEC_PRIVATE => private = Some(bytes[f..end].to_vec()),
            CODEC_DELAY => codec_delay = uint(f, end),
            LANGUAGE => language = Some(string(bytes, f, end)),
            LANGUAGE_BCP47 => bcp47 = Some(string(bytes, f, end)),
            NAME => name = non_blank(string(bytes, f, end)),
            FLAG_DEFAULT => is_default = uint(f, end) != 0,
            DEFAULT_DURATION => default_duration_ns = unsigned(bytes, f, end).filter(|d| *d > 0),
            VIDEO => {
                for (v, v_end) in children(bytes, f, end) {
                    let vf = v.data_start as usize;
                    match v.id {
                        PIXEL_WIDTH => width = u32::try_from(uint(vf, v_end)).unwrap_or(0),
                        PIXEL_HEIGHT => height = u32::try_from(uint(vf, v_end)).unwrap_or(0),
                        DISPLAY_WIDTH => display_width = unsigned(bytes, vf, v_end),
                        DISPLAY_HEIGHT => display_height = unsigned(bytes, vf, v_end),
                        DISPLAY_UNIT => display_unit = uint(vf, v_end),
                        COLOUR => {
                            for (k, k_end) in children(bytes, vf, v_end) {
                                // 2 is "unspecified", the schema's default: not stated.
                                let code = || unsigned(bytes, k.data_start as usize, k_end).and_then(|v| u8::try_from(v).ok()).filter(|&v| v != 2);
                                match k.id {
                                    PRIMARIES => colour.primaries = code(),
                                    TRANSFER_CHARACTERISTICS => colour.transfer = code(),
                                    MATRIX_COEFFICIENTS => colour.matrix = code(),
                                    RANGE => {
                                        colour.full_range = match unsigned(bytes, k.data_start as usize, k_end) {
                                            Some(1) => Some(false),
                                            Some(2) => Some(true),
                                            _ => None,
                                        }
                                    }
                                    _ => {}
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
            AUDIO => {
                for (a, a_end) in children(bytes, f, end) {
                    let af = a.data_start as usize;
                    match a.id {
                        SAMPLING_FREQUENCY => rate = float(bytes, af, a_end).unwrap_or(rate),
                        OUTPUT_SAMPLING_FREQUENCY => output_rate = float(bytes, af, a_end),
                        CHANNELS => channels = uint(af, a_end),
                        BIT_DEPTH => bits = uint(af, a_end),
                        _ => {}
                    }
                }
            }
            CONTENT_ENCODINGS => {
                for (ce, ce_end) in children(bytes, f, end) {
                    if ce.id != CONTENT_ENCODING {
                        continue;
                    }
                    // (order, scope, type, algorithm, settings), with the schema's defaults.
                    let mut enc = (0u64, 1u64, 0u64, 0u64, Vec::new());
                    for (x, x_end) in children(bytes, ce.data_start as usize, ce_end) {
                        let xf = x.data_start as usize;
                        match x.id {
                            CONTENT_ENCODING_ORDER => enc.0 = uint(xf, x_end),
                            CONTENT_ENCODING_SCOPE => enc.1 = uint(xf, x_end),
                            CONTENT_ENCODING_TYPE => enc.2 = uint(xf, x_end),
                            CONTENT_COMPRESSION => {
                                for (y, y_end) in children(bytes, xf, x_end) {
                                    let yf = y.data_start as usize;
                                    match y.id {
                                        CONTENT_COMP_ALGO => enc.3 = uint(yf, y_end),
                                        CONTENT_COMP_SETTINGS => enc.4 = bytes[yf..y_end].to_vec(),
                                        _ => {}
                                    }
                                }
                            }
                            _ => {}
                        }
                    }
                    encodings.push(enc);
                }
            }
            _ => {}
        }
    }

    // §5.1.4.1.31: undo the encodings, the highest ContentEncodingOrder first. Only header
    // stripping (compression, algorithm 3) is undone; anything else refuses the track.
    encodings.sort_by_key(|e| e.0);
    for (_, scope, kind, algorithm, settings) in &encodings {
        if *kind != 0 || *algorithm != 3 {
            let what = if *kind != 0 { "encrypted".to_string() } else { format!("compressed (ContentCompAlgo {algorithm})") };
            state.refused =
                Some(Refusal(Reason::UnsupportedCodec, format!("track {}: {what} frames are not supported", state.number)));
            continue;
        }
        if scope & 1 != 0 {
            state.stripped.extend_from_slice(settings);
        }
        if scope & 2 != 0
            && let Some(p) = private.as_mut()
        {
            let mut whole = settings.clone();
            whole.extend_from_slice(p);
            *p = whole;
        }
    }

    let kind = match track_type {
        1 => TrackType::Video,
        2 => TrackType::Audio,
        0x11 => TrackType::Subtitle,
        _ => TrackType::Other,
    };
    let codec = codec_from_id(&codec_id);
    let sample_rate = output_rate.filter(|r| *r > 0.0).unwrap_or(rate);
    let sample_rate = if sample_rate.is_finite() && sample_rate > 0.0 && sample_rate < u32::MAX as f64 {
        sample_rate.round() as u32
    } else {
        0
    };
    let config = match normalise(&codec_id, private.as_deref()) {
        Ok(CodecConfig::Vp9(None)) => CodecConfig::Vp9(vpcc_from_features(private.as_deref(), &colour)),
        Ok(config) => config,
        Err(message) => {
            if state.refused.is_none() {
                state.refused = Some(Refusal(Reason::Malformed, format!("track {}: {message}", state.number)));
            }
            CodecConfig::Other(private.clone())
        }
    };
    // CodecDelay (ns) as samples: Opus counts at 48 kHz (RFC 7845 §4.2), others at their rate.
    let priming_rate = if codec == CodecId::Opus { 48_000 } else { sample_rate };
    let priming_samples = (kind == TrackType::Audio && codec_delay > 0 && priming_rate > 0)
        .then(|| ns_to_ticks(codec_delay, priming_rate));
    state.default_duration = default_duration_ns.map(|d| ns_to_ticks(d, timescale)).filter(|d| *d > 0);
    let language = bcp47
        .filter(|l| !l.trim().is_empty())
        .or_else(|| Some(language.unwrap_or_else(|| "eng".into())))
        .filter(|l| !l.is_empty() && l != "und");
    let audio = kind == TrackType::Audio;
    let video = kind == TrackType::Video;
    // DisplayWidth and DisplayHeight in pixels (0) or as a ratio (3): the pixel aspect ratio is
    // (DisplayWidth × PixelHeight) : (DisplayHeight × PixelWidth).
    let pixel_aspect = match (display_width, display_height) {
        (Some(dw), Some(dh)) if video && matches!(display_unit, 0 | 3) => {
            match (dw.checked_mul(height as u64), dh.checked_mul(width as u64)) {
                (Some(h), Some(v)) => pixel_aspect(h, v),
                _ => None,
            }
        }
        _ => None,
    };
    let track = DemuxTrack {
        kind,
        codec,
        config,
        timescale,
        language,
        name,
        is_default,
        width,
        height,
        sample_rate: if audio { sample_rate } else { 0 },
        channels: if audio { u32::try_from(channels).unwrap_or(0) } else { 0 },
        bits_per_sample: if audio { u32::try_from(bits).unwrap_or(0) } else { 0 },
        priming_samples,
        colour: (video && colour.is_stated()).then_some(colour),
        pixel_aspect,
    };
    Ok((track, state))
}

/// Matroska Codec Specifications: the Codec ID to our codec.
pub(crate) fn codec_from_id(id: &str) -> CodecId {
    match id {
        "V_MPEG4/ISO/AVC" => CodecId::H264,
        "V_MPEGH/ISO/HEVC" => CodecId::Hevc,
        "V_AV1" => CodecId::Av1,
        "V_VP8" => CodecId::Vp8,
        "V_VP9" => CodecId::Vp9,
        "V_MPEG1" => CodecId::Mpeg1Video,
        "V_MPEG2" => CodecId::Mpeg2Video,
        "V_MPEG4/ISO/SP" | "V_MPEG4/ISO/ASP" | "V_MPEG4/ISO/AP" => CodecId::Mpeg4Video,
        "V_MS/VFW/FOURCC" => CodecId::Unknown,
        "V_THEORA" => CodecId::Theora,
        "V_MJPEG" => CodecId::Mjpeg,
        "V_PRORES" => CodecId::Prores,
        "A_OPUS" => CodecId::Opus,
        "A_VORBIS" => CodecId::Vorbis,
        "A_FLAC" => CodecId::Flac,
        "A_AC3" => CodecId::Ac3,
        "A_EAC3" => CodecId::Eac3,
        "A_MPEG/L3" => CodecId::Mp3,
        "A_MPEG/L2" => CodecId::Mp2,
        "A_DTS" => CodecId::Dts,
        "A_TRUEHD" => CodecId::Truehd,
        "A_ALAC" => CodecId::Alac,
        "S_TEXT/UTF8" => CodecId::Subrip,
        "S_TEXT/ASS" => CodecId::Ass,
        "S_TEXT/SSA" => CodecId::Ssa,
        "S_TEXT/WEBVTT" | "D_WEBVTT/SUBTITLES" => CodecId::Webvtt,
        "S_HDMV/PGS" => CodecId::Pgs,
        "S_VOBSUB" => CodecId::Vobsub,
        "S_DVBSUB" => CodecId::DvbSubtitle,
        _ if id.starts_with("A_AAC") => CodecId::Aac,
        _ if id.starts_with("A_PCM/") => CodecId::Pcm,
        _ => CodecId::Unknown,
    }
}

/// Matroska Codec Specifications, V_VP9: the CodecPrivate is the WebM "VP9 codec feature
/// metadata", (ID, length, value) triplets: 1 profile, 2 level, 3 bit depth, 4 chroma subsampling
/// (the same values as `vpcC`). With all four, a `vpcC` payload (version 1, VP Codec ISO Media
/// File Format Binding §2.2) carrying them and the Colour element's code points; otherwise
/// `None`, and the MP4 writer derives one from the first keyframe.
pub(crate) fn vpcc_from_features(private: Option<&[u8]>, colour: &VideoColour) -> Option<Vec<u8>> {
    let p = private?;
    let mut feature = [None::<u8>; 5];
    let mut at = 0;
    while at + 2 <= p.len() {
        let (id, len) = (p[at] as usize, p[at + 1] as usize);
        let value = p.get(at + 2..at + 2 + len)?;
        if (1..=4).contains(&id) && len == 1 {
            feature[id] = Some(value[0]);
        }
        at += 2 + len;
    }
    let [_, Some(profile), Some(level), Some(bit_depth), Some(chroma)] = feature else { return None };
    if bit_depth > 15 || chroma > 7 {
        return None;
    }
    let range = colour.full_range == Some(true);
    Some(vec![
        1,
        0,
        0,
        0,
        profile,
        level,
        bit_depth << 4 | chroma << 1 | range as u8,
        colour.primaries.unwrap_or(2),
        colour.transfer.unwrap_or(2),
        colour.matrix.unwrap_or(2),
        0,
        0, // codecInitializationDataSize: VP9 has none
    ])
}

/// The CodecPrivate normalised as [`CodecConfig`] documents, or why it cannot be.
fn normalise(id: &str, private: Option<&[u8]>) -> Result<CodecConfig, String> {
    let owned = || private.map(<[u8]>::to_vec).unwrap_or_default();
    let required = |what: &str| -> Result<Vec<u8>, String> {
        match private {
            Some(p) if !p.is_empty() => Ok(p.to_vec()),
            _ => Err(format!("{what} without CodecPrivate")),
        }
    };
    Ok(match id {
        "V_MPEG4/ISO/AVC" => CodecConfig::Avc(required(id)?),
        "V_MPEGH/ISO/HEVC" => CodecConfig::Hevc(required(id)?),
        "V_AV1" => CodecConfig::Av1(owned()),
        "V_VP9" => CodecConfig::Vp9(None),
        "V_VP8" => CodecConfig::Vp8(None),
        "A_OPUS" => {
            let head = required(id)?;
            if !head.starts_with(b"OpusHead") {
                return Err("A_OPUS CodecPrivate is not an OpusHead".into());
            }
            CodecConfig::Opus(head)
        }
        "A_VORBIS" => CodecConfig::Vorbis(xiph_unlace(&required(id)?).ok_or("bad A_VORBIS CodecPrivate")?),
        "A_FLAC" => {
            let p = required(id)?;
            CodecConfig::Flac(p.strip_prefix(b"fLaC").map(<[u8]>::to_vec).unwrap_or(p))
        }
        "A_AC3" => CodecConfig::Ac3(None),
        "A_EAC3" => CodecConfig::Eac3(None),
        "A_MPEG/L3" | "A_MPEG/L2" => CodecConfig::Mpeg1Audio,
        // Only the AudioSpecificConfig form is read; legacy A_AAC/... IDs without it are refused.
        _ if id.starts_with("A_AAC") => CodecConfig::Aac(required("A_AAC")?),
        _ => CodecConfig::Other(private.map(<[u8]>::to_vec)),
    })
}

/// The Xiph-laced packets of a CodecPrivate (A_VORBIS): a count minus one, the sizes of all but
/// the last packet in Xiph lacing, then the packets. Exactly three for Vorbis.
pub(crate) fn xiph_unlace(p: &[u8]) -> Option<Vec<Vec<u8>>> {
    let count = *p.first()? as usize + 1;
    if count != 3 {
        return None;
    }
    let frames = lace(p, 0, 1)?;
    Some(frames.into_iter().map(|(s, e)| p[s..e].to_vec()).collect())
}

#[cfg(test)]
pub(crate) mod tests {
    use std::path::Path;

    use super::*;
    use crate::media::mp4_demux::tests::{Json, Rng, VecSource, all_packets, baseline, fixtures};
    use crate::media::source::FileSource;

    pub(crate) fn open_path(path: &Path) -> MResult<MatroskaDemuxer> {
        let source = FileSource::open(path).map_err(|e| MediaError::io(&e))?;
        MatroskaDemuxer::open(Box::new(source), MediaLimits::DEFAULT)
    }

    pub(crate) fn open_fixture(name: &str) -> MatroskaDemuxer {
        open_path(&fixtures().join(name)).unwrap_or_else(|e| panic!("{name}: {e}"))
    }

    /// Every valid Matroska/WebM fixture of the corpus, from the manifest.
    fn valid_mkv_fixtures() -> Vec<String> {
        let manifest = Json::parse(&std::fs::read_to_string(fixtures().join("manifest.json")).unwrap());
        manifest
            .get("fixtures")
            .unwrap()
            .arr()
            .iter()
            .filter(|f| f.get("kind").and_then(Json::str) == Some("valid"))
            .filter_map(|f| f.get("file").and_then(Json::str).map(str::to_string))
            .filter(|f| [".mkv", ".webm", ".mka"].iter().any(|e| f.ends_with(e)))
            .collect()
    }

    #[test]
    fn corpus_packets_match_the_baselines() {
        let names = valid_mkv_fixtures();
        assert!(names.len() >= 8, "{names:?}");
        for name in names {
            let mut d = open_fixture(&name);
            let packets = all_packets(&mut d).unwrap_or_else(|e| panic!("{name}: {e}"));
            let base = baseline(&name);
            let expected_container = if name.ends_with(".webm") { ContainerFormat::Webm } else { ContainerFormat::Matroska };
            assert_eq!(d.container(), expected_container, "{name}");
            let tracks = base.get("tracks").unwrap().arr();
            assert_eq!(d.tracks().len(), tracks.len(), "{name}: track count");
            for (i, bt) in tracks.iter().enumerate() {
                let mine: Vec<&Packet> = packets.iter().filter(|p| p.track == i).collect();
                let t = &d.tracks()[i];
                assert!(!mine.is_empty(), "{name} track {i}: no packets");
                // ffprobe lists a packet count for every Matroska fixture of the corpus, so no
                // NUMBER_OF_FRAMES statistics tag is needed.
                let count = bt.get("packetCount").and_then(Json::num).expect("packetCount");
                assert_eq!(mine.len() as f64, count, "{name} track {i}: packets");
                if let Some(bytes) = bt.get("payloadBytes").and_then(Json::num) {
                    // A WebM WebVTT block holds the cue identifier line and the cue settings line
                    // before the cue text (WebM WebVTT guidelines); ffprobe counts only the text.
                    let size = |p: &&Packet| {
                        if t.codec != CodecId::Webvtt {
                            return p.data.len();
                        }
                        let first = p.data.iter().position(|&b| b == b'\n').map_or(0, |n| n + 1);
                        let second = p.data[first..].iter().position(|&b| b == b'\n').map_or(0, |n| n + 1);
                        p.data.len() - first - second
                    };
                    assert_eq!(mine.iter().map(size).sum::<usize>() as f64, bytes, "{name} track {i}: bytes");
                }
                if let Some(keys) = bt.get("keyframeCount").and_then(Json::num) {
                    assert_eq!(mine.iter().filter(|p| p.keyframe).count() as f64, keys, "{name} track {i}: keyframes");
                }
                assert!(mine.iter().all(|p| p.pts == p.dts), "{name}: dts = pts");
                // ffprobe subtracts CodecDelay from every timestamp (RFC 9559 §5.1.4.1.25); we
                // report it as priming, so the first and last pts less the priming match.
                let priming_us = t.priming_samples.unwrap_or(0) as f64 * 1e6 / if t.codec == CodecId::Opus { 48_000.0 } else { t.sample_rate.max(1) as f64 };
                let us = |pts: i64| pts as f64 * 1e6 / t.timescale as f64 - priming_us;
                if let Some(first) = bt.get("firstTimestampUs").and_then(Json::num) {
                    let min = mine.iter().map(|p| p.pts).min().unwrap();
                    assert!((us(min) - first).abs() <= 1000.0, "{name} track {i}: first {} != {first}", us(min));
                }
                if let Some(last) = bt.get("lastTimestampUs").and_then(Json::num) {
                    let max = mine.iter().map(|p| p.pts).max().unwrap();
                    assert!((us(max) - last).abs() <= 1000.0, "{name} track {i}: last {} != {last}", us(max));
                }
                let kind = bt.get("kind").and_then(Json::str).unwrap();
                let expected_kind = match kind {
                    "video" => TrackType::Video,
                    "audio" => TrackType::Audio,
                    "subtitle" => TrackType::Subtitle,
                    _ => TrackType::Other,
                };
                assert_eq!(t.kind, expected_kind, "{name} track {i}");
                let lang = bt.get("language").and_then(Json::str);
                assert_eq!(t.language.as_deref(), lang.filter(|l| *l != "und"), "{name} track {i}: language");
                if let Some(default) = bt.get("default") {
                    assert_eq!(Json::Bool(t.is_default), *default, "{name} track {i}: default");
                }
                if let Some(title) = bt.get("title").and_then(Json::str) {
                    assert_eq!(t.name.as_deref(), Some(title), "{name} track {i}: name");
                }
                if kind == "video" {
                    let v = bt.get("video").unwrap();
                    assert_eq!(t.width as f64, v.get("width").and_then(Json::num).unwrap(), "{name}");
                    assert_eq!(t.height as f64, v.get("height").and_then(Json::num).unwrap(), "{name}");
                }
                if kind == "audio" {
                    let a = bt.get("audio").unwrap();
                    assert_eq!(t.sample_rate as f64, a.get("sampleRate").and_then(Json::num).unwrap(), "{name} track {i}");
                    assert_eq!(t.channels as f64, a.get("channels").and_then(Json::num).unwrap(), "{name} track {i}");
                }
            }
        }
    }

    #[test]
    fn codec_configs_are_normalised() {
        let d = open_fixture("mkv-h264-aac-multitrack.mkv");
        let t = d.tracks();
        assert_eq!(t.len(), 7);
        assert!(matches!(&t[0].config, CodecConfig::Avc(b) if b.first() == Some(&1)));
        assert!(matches!(&t[1].config, CodecConfig::Aac(b) if b.len() >= 2 && b[0] >> 3 == 2));
        assert!(matches!(&t[3].config, CodecConfig::Opus(b) if b.starts_with(b"OpusHead")));
        assert_eq!(t[3].priming_samples, Some(312));
        assert_eq!((t[4].codec, t[5].codec, t[6].codec), (CodecId::Subrip, CodecId::Ass, CodecId::Webvtt));
        assert!(matches!(&t[5].config, CodecConfig::Other(Some(p)) if p.starts_with(b"[Script Info]")));
        assert_eq!(t[0].timescale, 1000);
        assert!(d.duration_seconds().is_some_and(|s| (s - 1.023).abs() < 0.002), "{:?}", d.duration_seconds());
        let d = open_fixture("mkv-hevc-flac.mkv");
        assert!(matches!(&d.tracks()[0].config, CodecConfig::Hevc(b) if b.first() == Some(&1)));
        // STREAMINFO first, without the "fLaC" marker: block type 0, length 34.
        assert!(matches!(&d.tracks()[1].config, CodecConfig::Flac(b) if b[0] & 0x7F == 0 && b[1..4] == [0, 0, 34]));
        let d = open_fixture("mka-ac3-eac3.mka");
        assert_eq!((d.tracks()[0].config.clone(), d.tracks()[1].config.clone()), (CodecConfig::Ac3(None), CodecConfig::Eac3(None)));
        let d = open_fixture("webm-av1-opus.webm");
        assert!(matches!(&d.tracks()[0].config, CodecConfig::Av1(b) if b.first() == Some(&0x81)));
        let d = open_fixture("webm-vp9-opus.webm");
        assert_eq!(d.tracks()[0].config, CodecConfig::Vp9(None));
    }

    #[test]
    fn tracks_after_the_clusters_are_found() {
        // KU-042: Tracks moved after the first Cluster, the SeekHead pointing elsewhere.
        let mut moved = open_fixture("mkv-tracks-after-cluster.mkv");
        let mut original = open_fixture("mkv-h264-aac-multitrack.mkv");
        assert_eq!(moved.tracks(), original.tracks());
        let a = all_packets(&mut moved).unwrap();
        let b = all_packets(&mut original).unwrap();
        assert_eq!(a, b);
    }

    #[test]
    fn hostile_fixtures_fail_cleanly() {
        for name in ["garbage.mkv", "mkv-oversized-element.mkv", "truncated-mkv-mid-cluster.mkv", "empty.mp4", "text-not-media.mp4"] {
            let result = open_path(&fixtures().join(name)).and_then(|mut d| all_packets(&mut d).map(|p| p.len()));
            assert!(result.is_err(), "{name}: {result:?}");
        }
        assert_eq!(open_path(&fixtures().join("garbage.mkv")).err().unwrap().reason, Reason::UnknownFormat);
        // The cut file opens; its packets come up to the cut, then the read fails as truncated.
        let mut d = open_path(&fixtures().join("truncated-mkv-mid-cluster.mkv")).unwrap();
        let mut n = 0;
        let e = loop {
            match d.next_packet() {
                Ok(Some(_)) => n += 1,
                Ok(None) => panic!("no error"),
                Err(e) => break e,
            }
        };
        assert_eq!(e.reason, Reason::Truncated, "{e}");
        assert!(n > 20, "{n}");
        assert_eq!(e.container, ContainerFormat::Matroska);
    }

    #[test]
    fn lacing_kinds() {
        // Xiph: 3 frames of 2, 300 and 1 octets.
        let mut data = vec![2, 2, 255, 45];
        data.extend(std::iter::repeat_n(7u8, 303));
        assert_eq!(lace(&data, 0, 1).unwrap(), vec![(4, 6), (6, 306), (306, 307)]);
        // EBML: 3 frames of 10, 12, 5: first size 10 (0x8A), then +2 as a 1-octet signed VINT
        // (2 + 63 = 65 → 0xC1), then the rest.
        let mut data = vec![2, 0x8A, 0xC1];
        data.extend(std::iter::repeat_n(1u8, 27));
        assert_eq!(lace(&data, 0, 3).unwrap(), vec![(3, 13), (13, 25), (25, 30)]);
        // Fixed: 4 frames of 3.
        let mut data = vec![3];
        data.extend([0u8; 12]);
        assert_eq!(lace(&data, 0, 2).unwrap(), vec![(1, 4), (4, 7), (7, 10), (10, 13)]);
        assert!(lace(&data[..12], 0, 2).is_none());
        // Sizes past the end.
        assert!(lace(&[1, 200, 0], 0, 1).is_none());
        assert!(lace(&[1, 0x40], 0, 3).is_none());
    }

    /// A minimal Matroska file: EBML header, a Segment (known or unknown size), Info, one track,
    /// one Cluster of the given children.
    pub(crate) fn tiny_file(track_entry: &[u8], cluster: &[u8], unknown_sizes: bool) -> Vec<u8> {
        let mut header = el(ebml::DOC_TYPE, b"matroska");
        header.extend(el(ebml::DOC_TYPE_VERSION, &[4]));
        let mut file = el(ebml::EBML, &header);
        let mut segment = el(INFO, &el(TIMESTAMP_SCALE, &[0x0F, 0x42, 0x40]));
        segment.extend(el(TRACKS, &el(TRACK_ENTRY, track_entry)));
        if unknown_sizes {
            segment.extend(ebml::id_bytes(CLUSTER));
            segment.extend(ebml::UNKNOWN_SIZE_8);
            segment.extend_from_slice(cluster);
            segment.extend(el(CUES, &[]));
            file.extend(ebml::id_bytes(SEGMENT));
            file.extend(ebml::UNKNOWN_SIZE_8);
            file.extend(segment);
        } else {
            segment.extend(el(CLUSTER, cluster));
            file.extend(el(SEGMENT, &segment));
        }
        file
    }

    pub(crate) fn el(id: u64, data: &[u8]) -> Vec<u8> {
        let mut v = ebml::id_bytes(id);
        v.extend(ebml::size_bytes(data.len() as u64, 0));
        v.extend_from_slice(data);
        v
    }

    fn read_bytes(bytes: Vec<u8>) -> MResult<(Vec<DemuxTrack>, Vec<Packet>)> {
        let mut d = MatroskaDemuxer::open(Box::new(VecSource(bytes)), MediaLimits::DEFAULT)?;
        let packets = all_packets(&mut d)?;
        Ok((d.tracks().to_vec(), packets))
    }

    #[test]
    fn header_stripping_lacing_and_unknown_sizes() {
        // An audio track with DefaultDuration 20 ms and header stripping of [0xAA, 0xBB].
        let mut entry = el(TRACK_NUMBER, &[1]);
        entry.extend(el(TRACK_TYPE, &[2]));
        entry.extend(el(CODEC_ID, b"A_MPEG/L3"));
        entry.extend(el(DEFAULT_DURATION, &20_000_000u32.to_be_bytes()));
        let compression = [el(CONTENT_COMP_ALGO, &[3]), el(CONTENT_COMP_SETTINGS, &[0xAA, 0xBB])].concat();
        entry.extend(el(CONTENT_ENCODINGS, &el(CONTENT_ENCODING, &el(CONTENT_COMPRESSION, &compression))));
        // Cluster at 1000 ms; a SimpleBlock at +5 with Xiph lacing of 3 frames (1, 2, 3 octets).
        let mut cluster = el(TIMESTAMP, &[0x03, 0xE8]);
        cluster.extend(el(SIMPLE_BLOCK, &[0x81, 0, 5, 0x80 | 0x02, 2, 1, 2, 1, 2, 2, 3, 3, 3]));
        for unknown in [false, true] {
            let (tracks, packets) = read_bytes(tiny_file(&entry, &cluster, unknown)).unwrap();
            assert_eq!(tracks[0].codec, CodecId::Mp3);
            assert_eq!(tracks[0].config, CodecConfig::Mpeg1Audio);
            assert_eq!(tracks[0].language.as_deref(), Some("eng"), "the schema's default");
            let got: Vec<(i64, Vec<u8>, Option<u64>)> = packets.iter().map(|p| (p.pts, p.data.clone(), p.duration)).collect();
            assert_eq!(
                got,
                vec![
                    (1005, vec![0xAA, 0xBB, 1], Some(20)),
                    (1025, vec![0xAA, 0xBB, 2, 2], Some(20)),
                    (1045, vec![0xAA, 0xBB, 3, 3, 3], Some(20))
                ],
                "unknown sizes: {unknown}"
            );
            assert!(packets.iter().all(|p| p.keyframe));
        }
        // zlib compression: the track's packets are refused.
        let mut zlib = entry.clone();
        let at = zlib.windows(3).position(|w| w == [0x42, 0x54, 0x81]).unwrap();
        zlib[at + 3] = 0;
        let e = read_bytes(tiny_file(&zlib, &cluster, false)).err().unwrap();
        assert_eq!(e.reason, Reason::UnsupportedCodec, "{e}");
    }

    #[test]
    fn block_groups_and_odd_timestamp_scales() {
        let mut entry = el(TRACK_NUMBER, &[1]);
        entry.extend(el(TRACK_TYPE, &[0x11]));
        entry.extend(el(CODEC_ID, b"S_TEXT/UTF8"));
        entry.extend(el(LANGUAGE, b"und"));
        let mut group = el(BLOCK, &[0x81, 0xFF, 0xFE, 0x00, b'h', b'i']);
        group.extend(el(BLOCK_DURATION, &[100]));
        let mut referenced = el(BLOCK, &[0x81, 0, 10, 0x00, b'x']);
        referenced.extend(el(REFERENCE_BLOCK, &[0xF6]));
        let cluster = [el(TIMESTAMP, &[50]), el(BLOCK_GROUP, &group), el(BLOCK_GROUP, &referenced)].concat();
        let (tracks, packets) = read_bytes(tiny_file(&entry, &cluster, false)).unwrap();
        assert_eq!((tracks[0].kind, tracks[0].language.clone()), (TrackType::Subtitle, None));
        assert_eq!((packets[0].pts, packets[0].duration, packets[0].keyframe), (48, Some(100), true));
        assert_eq!((packets[1].pts, packets[1].keyframe), (60, false));
        // A TimestampScale of 1 234 567 ns does not divide 1 s: times are given in nanoseconds.
        let mut file = tiny_file(&entry, &cluster, false);
        let at = file.windows(3).position(|w| w == [0x0F, 0x42, 0x40]).unwrap();
        file[at..at + 3].copy_from_slice(&[0x12, 0xD6, 0x87]);
        let (tracks, packets) = read_bytes(file).unwrap();
        assert_eq!(tracks[0].timescale, 1_000_000_000);
        assert_eq!(packets[0].pts, 48 * 1_234_567);
        assert_eq!(packets[0].duration, Some(100 * 1_234_567));
    }

    #[test]
    fn missing_codec_private_refuses_the_track() {
        let mut entry = el(TRACK_NUMBER, &[1]);
        entry.extend(el(TRACK_TYPE, &[2]));
        entry.extend(el(CODEC_ID, b"A_AAC"));
        let cluster = [el(TIMESTAMP, &[0]), el(SIMPLE_BLOCK, &[0x81, 0, 0, 0x80, 1, 2])].concat();
        let file = tiny_file(&entry, &cluster, false);
        let d = MatroskaDemuxer::open(Box::new(VecSource(file.clone())), MediaLimits::DEFAULT).unwrap();
        assert_eq!((d.tracks()[0].codec, &d.tracks()[0].config), (CodecId::Aac, &CodecConfig::Other(None)));
        assert_eq!(read_bytes(file).err().unwrap().reason, Reason::Malformed);
    }

    fn read_everything(bytes: &[u8]) {
        let source: Box<dyn ByteSource> = Box::new(VecSource(bytes.to_vec()));
        if let Ok(mut d) = MatroskaDemuxer::open(source, MediaLimits::DEFAULT) {
            let mut n = 0;
            while let Ok(Some(_)) = d.next_packet() {
                n += 1;
                assert!(n < 1_000_000, "runaway");
            }
        }
    }

    #[test]
    fn truncations_and_bit_flips_never_panic() {
        // KS_MKV_FUZZ_ROUNDS raises the count for a longer run (30 000 per file takes seconds).
        let rounds = std::env::var("KS_MKV_FUZZ_ROUNDS").ok().and_then(|r| r.parse().ok()).unwrap_or(400);
        for name in ["mkv-h264-aac-multitrack.mkv", "mkv-tracks-after-cluster.mkv", "webm-vp9-opus.webm"] {
            let original = std::fs::read(fixtures().join(name)).unwrap();
            let mut rng = Rng(0x2545_F491_4F6C_DD1D ^ original.len() as u64);
            for i in 0..rounds {
                let mut bytes = original.clone();
                if i % 3 == 0 {
                    bytes.truncate((rng.next() % original.len() as u64) as usize);
                } else {
                    let span = if i % 3 == 1 { 4096.min(bytes.len()) } else { bytes.len() };
                    for _ in 0..1 + rng.next() % 4 {
                        let at = (rng.next() % span as u64) as usize;
                        bytes[at] ^= 1 << (rng.next() % 8);
                    }
                }
                read_everything(&bytes);
            }
        }
    }
}
