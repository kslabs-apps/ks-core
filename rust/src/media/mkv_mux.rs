// spec: RFC 9559 (Matroska Media Container Format Specification, October 2024) §5.1 (the Segment
// schema: §5.1.1 SeekHead, §5.1.2 Info (TimestampScale, Duration, MuxingApp, WritingApp), §5.1.3
// Cluster (Timestamp, SimpleBlock, BlockGroup, Block, BlockDuration), §5.1.4 Tracks (TrackEntry:
// TrackNumber, TrackUID, TrackType, FlagDefault, FlagLacing, DefaultDuration, Name, Language,
// LanguageBCP47, CodecID, CodecPrivate, CodecDelay, SeekPreRoll, Video PixelWidth/PixelHeight,
// Audio SamplingFrequency/Channels/BitDepth), §5.1.5 Cues (CuePoint, CueTime, CueTrackPositions,
// CueTrack, CueClusterPosition, CueRelativePosition)), §6 (element ordering), §7 (DocTypeVersion
// and DocTypeReadVersion), §10.1-§10.2 (Block and SimpleBlock structure, keyframe flag), §11
// (timestamps, signed 16-bit block timestamps), §12 (language codes), §16 (Segment Position),
// §22 (Cues), §25 (cluster size, SeekHead, optimum layout for a muxer); RFC 8794 (EBML) §4-§7,
// §11.2 (EBML header), §11.3.1 (Void); WebM Container Guidelines (webmproject.org: the DocType
// "webm" and its codecs VP8, VP9, AV1, Opus, Vorbis); Matroska Media Container Codec
// Specifications (draft-ietf-cellar-codec, current draft) for the Codec IDs and CodecPrivate
// layouts written (A_VORBIS Xiph-laced headers, A_FLAC "fLaC" and metadata blocks, A_OPUS
// OpusHead with CodecDelay and SeekPreRoll 80 ms); RFC 7845 §4.2 and §5.1; RFC 9639 §8.

//! Writes the tracks of one or more demuxers into one Matroska (or WebM) file:
//! EBML header, then one Segment of known size holding a SeekHead (to Info, Tracks and Cues),
//! Info, Tracks, the Clusters with the tracks interleaved, and the Cues.
//!
//! Timing: every track is written in milliseconds (TimestampScale 1 000 000 ns), each packet's
//! pts rescaled from its track's timescale and rounded to nearest; blocks of one track keep the
//! input's decode order. Tracks are interleaved by decode time (the dts when the input gives one,
//! else the sorted pts), so a B-frame track stays in decode order with its presentation times.
//! When a pts falls before 0, every track is moved later by the same amount (Cluster timestamps
//! are unsigned). A new Cluster starts at a video keyframe once the current one holds about 1 s
//! (any audio packet when there is no video), and always before a block's relative timestamp would
//! leave the signed 16-bit range or the Cluster would pass 5 s or 5 MB.

use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use super::demux::{CodecConfig, DemuxTrack, Demuxer, MuxedTrack, VideoColour};
use super::ebml::{self, id_bytes, size_bytes};
use super::error::{MResult, MediaError, MediaLimits, Reason};
use super::mkv_demux::ids::*;
use super::model::{CodecId, TrackType};

/// Nanoseconds per tick: ticks are milliseconds.
const TIMESTAMP_SCALE_NS: u64 = 1_000_000;
const APP: &str = "ks-utility";
/// RFC 7845 §4.2 and the codec specification: 80 ms of pre-roll after a seek.
const OPUS_SEEK_PRE_ROLL_NS: u64 = 80_000_000;
/// Cluster bounds (RFC 9559 §25.1 recommends at most 5 s and 5 MB).
const CLUSTER_MIN_MS: i64 = 1000;
const CLUSTER_MAX_MS: i64 = 5000;
const CLUSTER_MAX_BYTES: u64 = 5 << 20;

fn io_err(e: io::Error) -> MediaError {
    MediaError::io(&e)
}

fn unsupported<T>(message: impl Into<String>) -> MResult<T> {
    Err(MediaError::new(Reason::UnsupportedCodec, message, None))
}

fn limit<T>(message: impl Into<String>) -> MResult<T> {
    Err(MediaError::new(Reason::LimitExceeded, message, None))
}

/// `path` with `suffix` added to its file name.
fn with_suffix(path: &Path, suffix: &str) -> PathBuf {
    let mut s = path.as_os_str().to_owned();
    s.push(suffix);
    PathBuf::from(s)
}

/// Removes the temporary files when dropped.
struct Cleanup(Vec<PathBuf>);

impl Drop for Cleanup {
    fn drop(&mut self) {
        for p in &self.0 {
            let _ = fs::remove_file(p);
        }
    }
}

/// One packet's facts, kept while its bytes wait in the track's temporary file.
#[derive(Debug, Clone, Copy)]
struct Raw {
    dts: i64,
    pts: i64,
    duration: Option<u64>,
    size: u32,
    sync: bool,
}

/// One output track during the write.
struct Out {
    input: usize,
    input_track: usize,
    track: DemuxTrack,
    /// The 1-based TrackNumber, set once empty tracks are left out.
    number: u64,
    codec_id: &'static str,
    private: Option<Vec<u8>>,
    path: PathBuf,
    writer: Option<BufWriter<File>>,
    samples: Vec<Raw>,
    bytes: u64,
}

/// One track's times in milliseconds, after the common shift.
struct Times {
    /// Block timestamps (pts), per sample.
    pts: Vec<i64>,
    /// Decode keys for the interleave, never decreasing.
    keys: Vec<i64>,
    /// DefaultDuration in ns, when every packet states the same duration.
    default_duration_ns: Option<u64>,
    /// The end of the last presentation, in ms.
    end_ms: i64,
}

/// One block in the order it is written.
#[derive(Debug, Clone, Copy)]
struct Entry {
    key: i64,
    track: usize,
    sample: usize,
}

/// One planned Cluster: entries `first..last` and its timestamp.
#[derive(Debug, Clone, Copy)]
struct ClusterPlan {
    first: usize,
    last: usize,
    timestamp: i64,
}

/// Writes every track of every input (input order, then track order) to `output` as one Matroska
/// file, WebM when every track is VP8, VP9, AV1, Opus or Vorbis. Writes `<output>.part` (and
/// `<output>.part-t<n>` spool files beside it) and renames the result over `output`; the temporary
/// files are removed either way. Tracks that yield no packet are left out. A track whose codec
/// cannot be written here fails with [`Reason::UnsupportedCodec`] before the output is written.
pub(crate) fn write(inputs: &mut [Box<dyn Demuxer>], output: &Path, limits: &MediaLimits) -> MResult<Vec<MuxedTrack>> {
    let part = with_suffix(output, ".part");
    let mut cleanup = Cleanup(vec![part.clone()]);
    let mut outs: Vec<Out> = Vec::new();
    let mut bases = Vec::new();
    for (i, d) in inputs.iter().enumerate() {
        bases.push(outs.len());
        for (j, t) in d.tracks().iter().enumerate() {
            let (codec_id, private) = codec_private(t)?;
            if outs.len() >= limits.max_tracks {
                return limit(format!("more than {} tracks", limits.max_tracks));
            }
            if t.timescale == 0 {
                return Err(MediaError::new(Reason::Malformed, "track timescale 0", None));
            }
            let path = with_suffix(output, &format!(".part-t{}", outs.len()));
            cleanup.0.push(path.clone());
            outs.push(Out {
                input: i,
                input_track: j,
                track: t.clone(),
                number: 0,
                codec_id,
                private,
                path,
                writer: None,
                samples: Vec::new(),
                bytes: 0,
            });
        }
    }
    for o in &mut outs {
        o.writer = Some(BufWriter::with_capacity(1 << 20, File::create(&o.path).map_err(io_err)?));
    }

    // Pass 1: every packet's bytes to its track's file, its facts to memory.
    for (i, d) in inputs.iter_mut().enumerate() {
        let base = bases[i];
        let count = d.tracks().len();
        while let Some(p) = d.next_packet()? {
            if p.track >= count {
                return Err(MediaError::new(Reason::Malformed, "packet of an unknown track", None));
            }
            let o = &mut outs[base + p.track];
            if o.samples.len() as u64 >= limits.max_sample_count {
                return limit(format!("track of more than {} samples", limits.max_sample_count));
            }
            // Block sizes stay well inside 32 bits, with room for the block header.
            let Some(size) = u32::try_from(p.data.len()).ok().filter(|s| *s < u32::MAX - 64) else {
                return limit("packet of 4 GiB or more");
            };
            if o.samples.is_empty() && o.track.codec == CodecId::Webvtt && is_iso_cue(&p.data) {
                // ISO BMFF WebVTT samples (`vttc` boxes) are not WebM WebVTT blocks.
                return unsupported("WebVTT samples from ISO BMFF cannot be written to Matroska here");
            }
            if let Some(w) = o.writer.as_mut() {
                w.write_all(&p.data).map_err(io_err)?;
            }
            o.bytes += size as u64;
            o.samples.push(Raw { dts: p.dts, pts: p.pts, duration: p.duration, size, sync: p.keyframe });
        }
    }
    for o in &mut outs {
        if let Some(mut w) = o.writer.take() {
            w.flush().map_err(io_err)?;
        }
    }
    outs.retain(|o| !o.samples.is_empty());
    if outs.is_empty() {
        return Err(MediaError::new(Reason::Malformed, "no packets to write", None));
    }
    for (k, o) in outs.iter_mut().enumerate() {
        o.number = k as u64 + 1;
    }

    // Times in ms, the common shift, and the interleave.
    let mut times: Vec<Times> = outs.iter().map(times).collect();
    // Only presentation times must not be negative; decode keys before 0 (B-frames) only order.
    let earliest = times.iter().flat_map(|t| t.pts.iter()).copied().min().unwrap_or(0);
    let shift = if earliest < 0 { -earliest } else { 0 };
    for t in &mut times {
        t.pts.iter_mut().chain(t.keys.iter_mut()).for_each(|v| *v += shift);
        t.end_ms += shift;
    }
    let mut entries: Vec<Entry> = Vec::with_capacity(outs.iter().map(|o| o.samples.len()).sum());
    for (k, t) in times.iter().enumerate() {
        entries.extend(t.keys.iter().enumerate().map(|(i, &key)| Entry { key, track: k, sample: i }));
    }
    entries.sort_by_key(|e| (e.key, e.track, e.sample));
    let clusters = plan_clusters(&entries, &outs, &times);

    let webm = outs.iter().all(|o| matches!(o.track.codec, CodecId::Vp8 | CodecId::Vp9 | CodecId::Av1 | CodecId::Opus | CodecId::Vorbis));
    let duration_ms = times.iter().map(|t| t.end_ms).max().unwrap_or(0);

    // Pass 2: the file.
    let file = File::create(&part).map_err(io_err)?;
    let mut w = Sink { w: BufWriter::with_capacity(1 << 20, file), at: 0 };
    w.put(&ebml_header(webm))?;
    w.put(&id_bytes(SEGMENT))?;
    let segment_size_at = w.at;
    w.put(&size_bytes(0, 8))?;
    let segment_start = w.at;
    let seek_head_at = w.at;
    let seek_head_len = seek_head(&[(INFO, 0), (TRACKS, 0), (CUES, 0)]).len() as u64;
    w.put(&void(seek_head_len))?;
    let info_at = w.at - segment_start;
    w.put(&info(duration_ms))?;
    let tracks_at = w.at - segment_start;
    w.put(&tracks(&outs, &times))?;

    let mut readers: Vec<BufReader<File>> =
        outs.iter().map(|o| File::open(&o.path).map(|f| BufReader::with_capacity(256 << 10, f))).collect::<io::Result<_>>().map_err(io_err)?;
    let has_video = outs.iter().any(|o| o.track.kind == TrackType::Video);
    let mut cues: Vec<(i64, u64, u64, u64)> = Vec::new();
    let mut data = Vec::new();
    for c in &clusters {
        let blocks: Vec<Vec<u8>> = entries[c.first..c.last]
            .iter()
            .map(|e| block_header(&outs[e.track], &times[e.track], e.sample, c.timestamp))
            .collect::<MResult<_>>()?;
        let mut timestamp = Vec::new();
        uint(&mut timestamp, TIMESTAMP, c.timestamp as u64);
        let body: u64 = timestamp.len() as u64
            + entries[c.first..c.last]
                .iter()
                .zip(&blocks)
                .map(|(e, h)| block_element_len(&outs[e.track], h.len() as u64 + outs[e.track].samples[e.sample].size as u64, e.sample))
                .sum::<u64>();
        let cluster_at = w.at - segment_start;
        w.put(&id_bytes(CLUSTER))?;
        w.put(&size_bytes(body, 0))?;
        let cluster_data = w.at;
        w.put(&timestamp)?;
        for (n, (e, header)) in entries[c.first..c.last].iter().zip(&blocks).enumerate() {
            let o = &outs[e.track];
            let s = o.samples[e.sample];
            let relative = w.at - cluster_data;
            let pts = times[e.track].pts[e.sample];
            let wanted = if has_video { o.track.kind == TrackType::Video && s.sync } else { n == 0 };
            if wanted {
                cues.push((pts, o.number, cluster_at, relative));
            }
            data.resize(s.size as usize, 0);
            readers[e.track].read_exact(&mut data).map_err(io_err)?;
            let block_len = header.len() as u64 + s.size as u64;
            if o.track.kind == TrackType::Subtitle {
                let mut group_body = Vec::new();
                group_body.extend(id_bytes(BLOCK));
                group_body.extend(size_bytes(block_len, 0));
                let mut tail = Vec::new();
                if let Some(d) = subtitle_duration(o, e.sample) {
                    uint(&mut tail, BLOCK_DURATION, d);
                }
                w.put(&id_bytes(BLOCK_GROUP))?;
                w.put(&size_bytes(group_body.len() as u64 + block_len + tail.len() as u64, 0))?;
                w.put(&group_body)?;
                w.put(header)?;
                w.put(&data)?;
                w.put(&tail)?;
            } else {
                w.put(&id_bytes(SIMPLE_BLOCK))?;
                w.put(&size_bytes(block_len, 0))?;
                w.put(header)?;
                w.put(&data)?;
            }
        }
        if w.at - cluster_data != body {
            return Err(MediaError::new(Reason::Io, "cluster size mismatch", Some(cluster_data)));
        }
    }
    let cues_at = w.at - segment_start;
    cues.sort_by_key(|c| c.0);
    w.put(&cues_element(&cues))?;
    let end = w.at;
    let mut file = w.w.into_inner().map_err(|e| io_err(e.into_error()))?;
    file.seek(SeekFrom::Start(seek_head_at)).map_err(io_err)?;
    let head = seek_head(&[(INFO, info_at), (TRACKS, tracks_at), (CUES, cues_at)]);
    debug_assert_eq!(head.len() as u64, seek_head_len);
    file.write_all(&head).map_err(io_err)?;
    file.seek(SeekFrom::Start(segment_size_at)).map_err(io_err)?;
    file.write_all(&size_bytes(end - segment_start, 8)).map_err(io_err)?;
    file.sync_all().map_err(io_err)?;
    drop(file);
    drop(readers);
    fs::rename(&part, output).map_err(io_err)?;
    drop(cleanup);

    Ok(outs
        .iter()
        .map(|o| {
            let ts = o.track.timescale as i128;
            let first = o.samples.iter().map(|s| s.pts).min().unwrap_or(0) as i128;
            let end = o.samples.iter().map(|s| s.pts as i128 + s.duration.unwrap_or(0) as i128).max().unwrap_or(0);
            MuxedTrack {
                input: o.input,
                input_track: o.input_track,
                codec: o.track.codec,
                packets: o.samples.len() as u64,
                bytes: o.bytes,
                duration_us: ((end - first).max(0) * 1_000_000 / ts) as i64,
            }
        })
        .collect())
}

/// The output file, counting its position.
struct Sink {
    w: BufWriter<File>,
    at: u64,
}

impl Sink {
    fn put(&mut self, bytes: &[u8]) -> MResult<()> {
        self.w.write_all(bytes).map_err(io_err)?;
        self.at += bytes.len() as u64;
        Ok(())
    }
}

/// Whether a WebVTT sample is an ISO BMFF cue box (`vttc`, `vtte`, `vtta`).
fn is_iso_cue(data: &[u8]) -> bool {
    data.len() >= 8 && matches!(&data[4..8], b"vttc" | b"vtte" | b"vtta")
}

/// A `vpcC` payload (version 1, VP Codec ISO Media File Format Binding §2.2) as the WebM "VP9
/// codec feature metadata" Matroska's V_VP9 CodecPrivate holds: (ID, length, value) for profile
/// (1), level (2), bit depth (3) and chroma subsampling (4).
fn vp9_features(vpcc: &[u8]) -> Option<Vec<u8>> {
    if vpcc.len() < 12 || vpcc[0] != 1 {
        return None;
    }
    let (profile, level, packed) = (vpcc[4], vpcc[5], vpcc[6]);
    Some(vec![1, 1, profile, 2, 1, level, 3, 1, packed >> 4, 4, 1, (packed >> 1) & 0x07])
}

/// The colour to write in Video's Colour: the track's, else (VP9) what its `vpcC` states.
fn video_colour(t: &DemuxTrack) -> Option<VideoColour> {
    if let Some(c) = t.colour.filter(|c| c.is_stated()) {
        return Some(c);
    }
    let CodecConfig::Vp9(Some(p)) = &t.config else { return None };
    if p.len() < 12 || p[0] != 1 {
        return None;
    }
    let stated = |v: u8| (v != 2).then_some(v);
    let c = VideoColour { primaries: stated(p[7]), transfer: stated(p[8]), matrix: stated(p[9]), full_range: Some(p[6] & 1 != 0) };
    Some(c)
}

/// The Codec ID and CodecPrivate for a track, or [`Reason::UnsupportedCodec`].
fn codec_private(t: &DemuxTrack) -> MResult<(&'static str, Option<Vec<u8>>)> {
    let video = t.kind == TrackType::Video;
    let audio = t.kind == TrackType::Audio;
    let some = |b: &Vec<u8>| if b.is_empty() { None } else { Some(b.clone()) };
    let found = match &t.config {
        CodecConfig::Avc(b) if video && !b.is_empty() => Some(("V_MPEG4/ISO/AVC", Some(b.clone()))),
        CodecConfig::Hevc(b) if video && !b.is_empty() => Some(("V_MPEGH/ISO/HEVC", Some(b.clone()))),
        CodecConfig::Av1(b) if video => Some(("V_AV1", some(b))),
        CodecConfig::Vp9(c) if video => Some(("V_VP9", c.as_deref().and_then(vp9_features))),
        CodecConfig::Vp8(_) if video => Some(("V_VP8", None)),
        CodecConfig::Aac(b) if audio && !b.is_empty() => Some(("A_AAC", Some(b.clone()))),
        CodecConfig::Opus(b) if audio && b.starts_with(b"OpusHead") => Some(("A_OPUS", Some(b.clone()))),
        CodecConfig::Vorbis(h) if audio && h.len() == 3 => Some(("A_VORBIS", Some(xiph_lace(h)))),
        CodecConfig::Flac(b) if audio && !b.is_empty() => Some(("A_FLAC", Some([b"fLaC".as_slice(), b].concat()))),
        CodecConfig::Ac3(_) if audio => Some(("A_AC3", None)),
        CodecConfig::Eac3(_) if audio => Some(("A_EAC3", None)),
        CodecConfig::Mpeg1Audio if audio && t.codec == CodecId::Mp3 => Some(("A_MPEG/L3", None)),
        CodecConfig::Mpeg1Audio if audio && t.codec == CodecId::Mp2 => Some(("A_MPEG/L2", None)),
        CodecConfig::Other(p) if t.kind == TrackType::Subtitle => {
            let id = match t.codec {
                CodecId::Subrip => Some("S_TEXT/UTF8"),
                CodecId::Ass => Some("S_TEXT/ASS"),
                CodecId::Ssa => Some("S_TEXT/SSA"),
                CodecId::Webvtt => Some("D_WEBVTT/SUBTITLES"),
                CodecId::Pgs => Some("S_HDMV/PGS"),
                CodecId::Vobsub if p.is_some() => Some("S_VOBSUB"),
                _ => None,
            };
            id.map(|id| (id, p.clone()))
        }
        _ => None,
    };
    match found {
        Some(f) => Ok(f),
        None => unsupported(format!("{} ({}) cannot be written to Matroska here", t.codec.name(), t.kind.name())),
    }
}

/// A_VORBIS CodecPrivate: the packet count minus one, the sizes of all but the last in Xiph
/// lacing (runs of 255 and a last octet below 255), then the packets.
fn xiph_lace(packets: &[Vec<u8>]) -> Vec<u8> {
    let mut out = vec![packets.len().saturating_sub(1) as u8];
    for p in packets.iter().take(packets.len().saturating_sub(1)) {
        let mut n = p.len();
        while n >= 255 {
            out.push(255);
            n -= 255;
        }
        out.push(n as u8);
    }
    for p in packets {
        out.extend_from_slice(p);
    }
    out
}

/// `v` ticks of `timescale` per second, in ms, rounded to nearest.
fn to_ms(v: i64, timescale: u32) -> i64 {
    let ts = timescale as i128;
    ((v as i128 * 2000 + ts).div_euclid(2 * ts)).clamp(i64::MIN as i128 / 4, i64::MAX as i128 / 4) as i64
}

/// A track's block times and interleave keys (before the common shift).
fn times(o: &Out) -> Times {
    let ts = o.track.timescale;
    let s = &o.samples;
    let pts: Vec<i64> = s.iter().map(|x| to_ms(x.pts, ts)).collect();
    let dts_given = s.iter().any(|x| x.pts != x.dts);
    let mut keys: Vec<i64> = if dts_given {
        s.iter().map(|x| to_ms(x.dts, ts)).collect()
    } else if pts.windows(2).any(|w| w[1] < w[0]) {
        // Presentation times only, out of order (B-frames): decode times are the sorted pts.
        let mut sorted = pts.clone();
        sorted.sort_unstable();
        sorted
    } else {
        pts.clone()
    };
    for i in 1..keys.len() {
        keys[i] = keys[i].max(keys[i - 1]);
    }
    let first = s.first().and_then(|x| x.duration);
    let default_duration_ns = first
        .filter(|d| *d > 0 && s.iter().all(|x| x.duration == Some(*d)))
        .map(|d| ((d as u128 * 1_000_000_000 + ts as u128 / 2) / ts as u128).min(u64::MAX as u128) as u64)
        .filter(|d| *d > 0);
    let end_ms = s
        .iter()
        .map(|x| to_ms(x.pts.saturating_add(i64::try_from(x.duration.unwrap_or(0)).unwrap_or(0)), ts))
        .max()
        .unwrap_or(0);
    Times { pts, keys, default_duration_ns, end_ms }
}

/// The Clusters, as the module comment describes.
fn plan_clusters(entries: &[Entry], outs: &[Out], times: &[Times]) -> Vec<ClusterPlan> {
    let has_video = outs.iter().any(|o| o.track.kind == TrackType::Video);
    let mut plans = Vec::new();
    let mut current: Option<(ClusterPlan, i64, i64, u64)> = None; // plan, min, max, bytes
    for (n, e) in entries.iter().enumerate() {
        let o = &outs[e.track];
        let pts = times[e.track].pts[e.sample];
        let size = o.samples[e.sample].size as u64 + 16;
        if let Some((plan, min, max, bytes)) = current.as_mut() {
            let lo = (*min).min(pts);
            let hi = (*max).max(pts);
            let anchor = if has_video { o.track.kind == TrackType::Video && o.samples[e.sample].sync } else { o.track.kind == TrackType::Audio };
            let split = (anchor && pts - *min >= CLUSTER_MIN_MS)
                || hi - lo > i16::MAX as i64
                || hi - lo >= CLUSTER_MAX_MS
                || *bytes + size > CLUSTER_MAX_BYTES;
            if !split {
                *min = lo;
                *max = hi;
                *bytes += size;
                plan.last = n + 1;
                plan.timestamp = lo;
                continue;
            }
            plans.push(*plan);
        }
        current = Some((ClusterPlan { first: n, last: n + 1, timestamp: pts }, pts, pts, size));
    }
    plans.extend(current.map(|c| c.0));
    plans
}

/// §10.1-§10.2: the block header (track number, relative timestamp, flags) of one sample.
fn block_header(o: &Out, t: &Times, sample: usize, cluster: i64) -> MResult<Vec<u8>> {
    let relative = t.pts[sample] - cluster;
    let Ok(relative) = i16::try_from(relative) else {
        return Err(MediaError::new(Reason::Malformed, "block timestamp out of the Cluster's range", None));
    };
    let mut h = size_bytes(o.number, 0);
    h.extend_from_slice(&relative.to_be_bytes());
    // SimpleBlock: 0x80 keyframe (every audio frame is one). A Block (subtitles) has no flags.
    let keyframe = o.samples[sample].sync || o.track.kind == TrackType::Audio;
    h.push(if o.track.kind != TrackType::Subtitle && keyframe { 0x80 } else { 0 });
    Ok(h)
}

/// The size of a block's element: SimpleBlock, or BlockGroup with Block and BlockDuration.
fn block_element_len(o: &Out, block_len: u64, sample: usize) -> u64 {
    if o.track.kind == TrackType::Subtitle {
        let mut tail = Vec::new();
        if let Some(d) = subtitle_duration(o, sample) {
            uint(&mut tail, BLOCK_DURATION, d);
        }
        let inner = 1 + size_bytes(block_len, 0).len() as u64 + block_len + tail.len() as u64;
        1 + size_bytes(inner, 0).len() as u64 + inner
    } else {
        1 + size_bytes(block_len, 0).len() as u64 + block_len
    }
}

/// A subtitle's BlockDuration in ms, when the input states one.
fn subtitle_duration(o: &Out, sample: usize) -> Option<u64> {
    let s = o.samples[sample];
    s.duration.map(|d| to_ms(i64::try_from(d).unwrap_or(i64::MAX / 4000), o.track.timescale).max(0) as u64)
}

// --- EBML writing (RFC 8794 §4-§7) ---

fn element(out: &mut Vec<u8>, id: u64, data: &[u8]) {
    out.extend(id_bytes(id));
    out.extend(size_bytes(data.len() as u64, 0));
    out.extend_from_slice(data);
}

/// §7.2: an unsigned integer in the fewest octets (at least one).
fn uint(out: &mut Vec<u8>, id: u64, v: u64) {
    let n = (8 - v.leading_zeros() as usize / 8).max(1);
    element(out, id, &v.to_be_bytes()[8 - n..]);
}

fn float(out: &mut Vec<u8>, id: u64, v: f64) {
    element(out, id, &v.to_be_bytes());
}

fn text(out: &mut Vec<u8>, id: u64, v: &str) {
    element(out, id, v.as_bytes());
}

fn master(out: &mut Vec<u8>, id: u64, fill: impl FnOnce(&mut Vec<u8>)) {
    let mut body = Vec::new();
    fill(&mut body);
    element(out, id, &body);
}

/// RFC 8794 §11.3.1: a Void element of exactly `total` octets (at least 2).
fn void(total: u64) -> Vec<u8> {
    let (size_len, data) = if total - 2 < 127 { (1, total - 2) } else { (8, total - 9) };
    let mut out = id_bytes(ebml::VOID);
    out.extend(size_bytes(data, size_len));
    out.resize(total as usize, 0);
    out
}

/// RFC 8794 §11.2 with RFC 9559 §7: DocTypeVersion 4, DocTypeReadVersion 2.
fn ebml_header(webm: bool) -> Vec<u8> {
    let mut out = Vec::new();
    master(&mut out, ebml::EBML, |h| {
        uint(h, ebml::EBML_VERSION, 1);
        uint(h, ebml::EBML_READ_VERSION, 1);
        uint(h, ebml::EBML_MAX_ID_LENGTH, 4);
        uint(h, ebml::EBML_MAX_SIZE_LENGTH, 8);
        text(h, ebml::DOC_TYPE, if webm { "webm" } else { "matroska" });
        uint(h, ebml::DOC_TYPE_VERSION, 4);
        uint(h, ebml::DOC_TYPE_READ_VERSION, 2);
    });
    out
}

/// §5.1.1: a SeekHead with fixed-width positions, so it is the same size whatever they are.
fn seek_head(entries: &[(u64, u64)]) -> Vec<u8> {
    let mut out = Vec::new();
    master(&mut out, SEEK_HEAD, |h| {
        for (id, position) in entries {
            master(h, SEEK, |s| {
                element(s, SEEK_ID, &id_bytes(*id));
                element(s, SEEK_POSITION, &position.to_be_bytes());
            });
        }
    });
    out
}

/// §5.1.2.
fn info(duration_ms: i64) -> Vec<u8> {
    let mut out = Vec::new();
    master(&mut out, INFO, |i| {
        uint(i, TIMESTAMP_SCALE, TIMESTAMP_SCALE_NS);
        text(i, MUXING_APP, APP);
        text(i, WRITING_APP, APP);
        float(i, DURATION, duration_ms.max(0) as f64);
    });
    out
}

/// RFC 9559 §12: an ISO 639-2 code is three lowercase ASCII letters.
fn is_iso639_2(l: &str) -> bool {
    l.len() == 3 && l.bytes().all(|b| b.is_ascii_lowercase())
}

/// A non-zero TrackUID that depends only on the track's place (splitmix64 of its number).
fn track_uid(number: u64) -> u64 {
    let mut z = number.wrapping_add(0x9E37_79B9_7F4A_7C15);
    z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
    z ^= z >> 31;
    if z == 0 { number } else { z }
}

/// §5.1.4.
fn tracks(outs: &[Out], times: &[Times]) -> Vec<u8> {
    let mut out = Vec::new();
    master(&mut out, TRACKS, |all| {
        for (k, (o, t)) in outs.iter().zip(times).enumerate() {
            let number = k as u64 + 1;
            let tr = &o.track;
            master(all, TRACK_ENTRY, |e| {
                uint(e, TRACK_NUMBER, number);
                uint(e, TRACK_UID, track_uid(number));
                uint(
                    e,
                    TRACK_TYPE,
                    match tr.kind {
                        TrackType::Video => 1,
                        TrackType::Audio => 2,
                        TrackType::Subtitle => 0x11,
                        TrackType::Other => 0x21,
                    },
                );
                uint(e, FLAG_DEFAULT, tr.is_default as u64);
                uint(e, FLAG_LACING, 0);
                if let Some(name) = &tr.name {
                    text(e, NAME, name);
                }
                // The schema's default Language is "eng", so an undetermined one is written.
                match tr.language.as_deref() {
                    Some(l) if is_iso639_2(l) => text(e, LANGUAGE, l),
                    Some(l) if !l.is_empty() => {
                        text(e, LANGUAGE, "und");
                        text(e, LANGUAGE_BCP47, l);
                    }
                    _ => text(e, LANGUAGE, "und"),
                }
                text(e, CODEC_ID, o.codec_id);
                if let Some(p) = &o.private {
                    element(e, CODEC_PRIVATE, p);
                }
                if let Some(d) = t.default_duration_ns {
                    uint(e, DEFAULT_DURATION, d);
                }
                if tr.kind == TrackType::Audio {
                    let rate = if tr.codec == CodecId::Opus { 48_000 } else { tr.sample_rate as u64 };
                    if let Some(p) = tr.priming_samples.filter(|p| *p > 0 && rate > 0) {
                        uint(e, CODEC_DELAY, ((p as u128 * 1_000_000_000 + rate as u128 / 2) / rate as u128) as u64);
                    }
                    if tr.codec == CodecId::Opus {
                        uint(e, SEEK_PRE_ROLL, OPUS_SEEK_PRE_ROLL_NS);
                    }
                }
                if tr.kind == TrackType::Video && tr.width > 0 && tr.height > 0 {
                    master(e, VIDEO, |v| {
                        uint(v, PIXEL_WIDTH, tr.width as u64);
                        uint(v, PIXEL_HEIGHT, tr.height as u64);
                        // In pixels (DisplayUnit's default): the width the picture is shown at.
                        if let Some((h, vv)) = tr.pixel_aspect {
                            let shown = (tr.width as u64 * h as u64 + vv as u64 / 2) / vv as u64;
                            uint(v, DISPLAY_WIDTH, shown.max(1));
                            uint(v, DISPLAY_HEIGHT, tr.height as u64);
                        }
                        if let Some(c) = video_colour(tr) {
                            master(v, COLOUR, |k| {
                                if let Some(m) = c.matrix {
                                    uint(k, MATRIX_COEFFICIENTS, m as u64);
                                }
                                if let Some(r) = c.full_range {
                                    uint(k, RANGE, if r { 2 } else { 1 });
                                }
                                if let Some(t) = c.transfer {
                                    uint(k, TRANSFER_CHARACTERISTICS, t as u64);
                                }
                                if let Some(p) = c.primaries {
                                    uint(k, PRIMARIES, p as u64);
                                }
                            });
                        }
                    });
                }
                if tr.kind == TrackType::Audio {
                    master(e, AUDIO, |a| {
                        if tr.sample_rate > 0 {
                            float(a, SAMPLING_FREQUENCY, tr.sample_rate as f64);
                        }
                        if tr.channels > 0 {
                            uint(a, CHANNELS, tr.channels as u64);
                        }
                        if tr.bits_per_sample > 0 {
                            uint(a, BIT_DEPTH, tr.bits_per_sample as u64);
                        }
                    });
                }
            });
        }
    });
    out
}

/// §5.1.5: (time, track, cluster position, relative position) per CuePoint.
fn cues_element(cues: &[(i64, u64, u64, u64)]) -> Vec<u8> {
    let mut out = Vec::new();
    master(&mut out, CUES, |all| {
        for (time, track, cluster, relative) in cues {
            master(all, CUE_POINT, |p| {
                uint(p, CUE_TIME, (*time).max(0) as u64);
                master(p, CUE_TRACK_POSITIONS, |c| {
                    uint(c, CUE_TRACK, *track);
                    uint(c, CUE_CLUSTER_POSITION, *cluster);
                    uint(c, CUE_RELATIVE_POSITION, *relative);
                });
            });
        }
    });
    out
}

#[cfg(test)]
mod tests {
    use std::process::Command;

    use super::*;
    use crate::media::demux::Packet;
    use crate::media::ebml::header_in;
    use crate::media::mkv_demux::MatroskaDemuxer;
    use crate::media::mkv_demux::tests::open_path;
    use crate::media::model::ContainerFormat;
    use crate::media::mp4_demux::Mp4Demuxer;
    use crate::media::mp4_demux::tests::{Json, all_packets, fixtures};

    fn scratch(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("ks-mkv-mux-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        dir.join(name)
    }

    /// Any fixture, by its extension: MP4 family or Matroska.
    fn open_any(name: &str) -> Box<dyn Demuxer> {
        let path = fixtures().join(name);
        let source = crate::media::source::FileSource::open(&path).unwrap();
        if [".mp4", ".m4a", ".mov"].iter().any(|e| name.ends_with(e)) {
            Box::new(Mp4Demuxer::open(Box::new(source), MediaLimits::DEFAULT).unwrap())
        } else {
            Box::new(MatroskaDemuxer::open(Box::new(source), MediaLimits::DEFAULT).unwrap())
        }
    }

    /// The Segment's children: (ID, position relative to the Segment data, element start).
    fn segment_children(bytes: &[u8]) -> (String, Vec<(u64, u64)>) {
        let header = header_in(bytes, 0, bytes.len(), 0).unwrap();
        let mut doc = String::new();
        let h_end = header.end().unwrap() as usize;
        for (c, end) in ebml::children(bytes, header.data_start as usize, h_end) {
            if c.id == ebml::DOC_TYPE {
                doc = ebml::string(bytes, c.data_start as usize, end);
            }
        }
        let segment = header_in(bytes, h_end, bytes.len(), 0).unwrap();
        assert_eq!(segment.id, SEGMENT);
        assert_eq!(segment.end(), Some(bytes.len() as u64), "Segment size covers the file");
        let start = segment.data_start as usize;
        let kids = ebml::children(bytes, start, bytes.len()).map(|(c, _)| (c.id, c.start - start as u64)).collect();
        (doc, kids)
    }

    /// Merges `names`, re-reads the output and checks every track against its input.
    fn check_merge(names: &[&str], out_name: &str, doc_type: &str) -> PathBuf {
        let mut inputs: Vec<Box<dyn Demuxer>> = names.iter().map(|n| open_any(n)).collect();
        let out = scratch(out_name);
        let muxed = write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap_or_else(|e| panic!("{out_name}: {e}"));
        assert!(!with_suffix(&out, ".part").exists() && !with_suffix(&out, ".part-t0").exists());

        // Layout: DocType, SeekHead first, then Info, Tracks, Clusters, Cues; the SeekHead points
        // at them.
        let bytes = fs::read(&out).unwrap();
        let (doc, kids) = segment_children(&bytes);
        assert_eq!(doc, doc_type, "{out_name}");
        let ids: Vec<u64> = kids.iter().map(|k| k.0).collect();
        assert_eq!(&ids[..3], &[SEEK_HEAD, INFO, TRACKS], "{out_name}");
        assert_eq!(ids.last(), Some(&CUES));
        assert!(ids[3..ids.len() - 1].iter().all(|&i| i == CLUSTER));
        let segment_start = bytes.len() as u64 - {
            let h = header_in(&bytes, 0, bytes.len(), 0).unwrap();
            let s = header_in(&bytes, h.end().unwrap() as usize, bytes.len(), 0).unwrap();
            s.size.unwrap()
        };
        let head = &kids[0];
        let head_el = header_in(&bytes, (segment_start + head.1) as usize, bytes.len(), 0).unwrap();
        let mut seeks = Vec::new();
        for (seek, end) in ebml::children(&bytes, head_el.data_start as usize, head_el.end().unwrap() as usize) {
            let mut id = 0;
            let mut pos = 0;
            for (c, c_end) in ebml::children(&bytes, seek.data_start as usize, end) {
                let v = ebml::unsigned(&bytes, c.data_start as usize, c_end).unwrap();
                if c.id == SEEK_ID { id = v } else if c.id == SEEK_POSITION { pos = v }
            }
            seeks.push((id, pos));
        }
        for (id, pos) in &seeks {
            assert!(kids.contains(&(*id, *pos)), "{out_name}: SeekHead entry {id:x} at {pos}");
        }
        assert_eq!(seeks.len(), 3);

        let mut d = open_path(&out).unwrap();
        assert_eq!(d.container(), if doc_type == "webm" { ContainerFormat::Webm } else { ContainerFormat::Matroska });
        let back = all_packets(&mut d).unwrap();
        assert_eq!(d.tracks().len(), muxed.len(), "{out_name}");
        let mut video_keyframes = 0;
        for (k, m) in muxed.iter().enumerate() {
            let mut input = open_any(names[m.input]);
            let it = input.tracks()[m.input_track].clone();
            let want: Vec<Packet> = all_packets(input.as_mut()).unwrap().into_iter().filter(|p| p.track == m.input_track).collect();
            let got: Vec<&Packet> = back.iter().filter(|p| p.track == k).collect();
            assert_eq!(got.len(), want.len(), "{out_name} track {k}: packets");
            assert_eq!(m.packets as usize, want.len());
            assert_eq!(m.bytes, want.iter().map(|p| p.data.len() as u64).sum::<u64>());
            for (g, w) in got.iter().zip(&want) {
                assert_eq!(g.data, w.data, "{out_name} track {k}: bytes");
                assert_eq!(g.keyframe, w.keyframe, "{out_name} track {k}: keyframe");
                let want_ms = w.pts as f64 * 1000.0 / it.timescale as f64;
                assert!((g.pts as f64 - want_ms).abs() <= 1.0, "{out_name} track {k}: pts {} != {want_ms}", g.pts);
            }
            if it.kind == TrackType::Video {
                video_keyframes += want.iter().filter(|p| p.keyframe).count();
            }
            // Round trip: the same track description and codec configuration.
            let t = &d.tracks()[k];
            assert_eq!((t.kind, t.codec, &t.config), (it.kind, it.codec, &it.config), "{out_name} track {k}");
            assert_eq!((&t.language, &t.name, t.is_default), (&it.language, &it.name, it.is_default), "{out_name} track {k}");
            assert_eq!((t.width, t.height), (it.width, it.height));
            assert_eq!((t.sample_rate, t.channels, t.bits_per_sample), (it.sample_rate, it.channels, it.bits_per_sample));
            assert_eq!(t.priming_samples, it.priming_samples, "{out_name} track {k}: priming");
            assert_eq!(t.timescale, 1000);
        }
        if muxed.len() > 1 {
            let switches = back.windows(2).filter(|w| w[0].track != w[1].track).count();
            assert!(switches > 2, "{out_name}: not interleaved");
        }
        // One CuePoint per video keyframe (or per Cluster without video).
        let cues_pos = kids.last().unwrap().1;
        let cues = header_in(&bytes, (segment_start + cues_pos) as usize, bytes.len(), 0).unwrap();
        let points = ebml::children(&bytes, cues.data_start as usize, cues.end().unwrap() as usize).count();
        let clusters = ids.iter().filter(|&&i| i == CLUSTER).count();
        assert_eq!(points, if video_keyframes > 0 { video_keyframes } else { clusters }, "{out_name}: cues");
        oracle(&out, &muxed);
        out
    }

    /// ffprobe and ffmpeg as test oracles (programs only), when they are installed.
    fn oracle(out: &Path, muxed: &[MuxedTrack]) {
        let Ok(probe) =
            Command::new("ffprobe").args(["-v", "error", "-count_packets", "-show_streams", "-of", "json"]).arg(out).output()
        else {
            eprintln!("ffprobe not found: oracle skipped");
            return;
        };
        assert!(probe.status.success() && probe.stderr.is_empty(), "ffprobe: {}", String::from_utf8_lossy(&probe.stderr));
        let json = Json::parse(&String::from_utf8_lossy(&probe.stdout));
        let streams = json.get("streams").unwrap().arr();
        assert_eq!(streams.len(), muxed.len());
        for (s, m) in streams.iter().zip(muxed) {
            let name = s.get("codec_name").and_then(Json::str).unwrap();
            let expected = match m.codec {
                CodecId::Subrip => "subrip".to_string(),
                other => other.name().to_lowercase(),
            };
            assert_eq!(name, expected);
            let packets: u64 = s.get("nb_read_packets").and_then(Json::str).unwrap().parse().unwrap();
            assert_eq!(packets, m.packets, "{name}: packets");
        }
        if let Ok(decode) = Command::new("ffmpeg").args(["-v", "error", "-i"]).arg(out).args(["-f", "null", "-"]).output() {
            assert!(decode.status.success() && decode.stderr.is_empty(), "ffmpeg: {}", String::from_utf8_lossy(&decode.stderr));
        }
    }

    #[test]
    fn merges_dash_vp9_and_opus_into_webm() {
        let out = check_merge(&["dash-vp9-video.webm", "dash-opus-audio.webm"], "dash.webm", "webm");
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn rewrites_av1_opus_webm() {
        let out = check_merge(&["webm-av1-opus.webm"], "av1.webm", "webm");
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn rewrites_hevc_flac() {
        let out = check_merge(&["mkv-hevc-flac.mkv"], "hevc-flac.mkv", "matroska");
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn rewrites_ac3_eac3_audio_only() {
        let out = check_merge(&["mka-ac3-eac3.mka"], "ac3.mka", "matroska");
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn rewrites_multitrack_with_subtitles() {
        let out = check_merge(&["mkv-h264-aac-multitrack.mkv"], "multitrack.mkv", "matroska");
        // Subtitles keep their durations through BlockGroup/BlockDuration.
        let mut d = open_path(&out).unwrap();
        let subs: Vec<Packet> = all_packets(&mut d).unwrap().into_iter().filter(|p| p.track == 4).collect();
        assert_eq!(subs.iter().map(|p| p.duration).collect::<Vec<_>>(), [Some(400), Some(350)]);
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn merges_mp4_video_with_webm_opus() {
        let out = check_merge(&["mp4-h264-aac-faststart.mp4", "dash-opus-audio.webm"], "cross.mkv", "matroska");
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn keeps_mp4_bframes_in_decode_order() {
        let out = check_merge(&["mp4-h264-bframes-editlist.mp4"], "bframes.mkv", "matroska");
        let mut d = open_path(&out).unwrap();
        let video: Vec<Packet> = all_packets(&mut d).unwrap().into_iter().filter(|p| p.track == 0).collect();
        assert!(video.windows(2).any(|w| w[1].pts < w[0].pts), "no reordering");
        fs::remove_file(out).unwrap();
    }

    /// Merges the files in `KS_MKV_MERGE_IN` (comma-separated MP4/M4A/Matroska/WebM paths) into
    /// `KS_MKV_MERGE_OUT`, for trying other files by hand:
    /// `KS_MKV_MERGE_IN=a.webm,b.webm KS_MKV_MERGE_OUT=out.webm cargo test --features media mkv_merge_files_from_env -- --ignored`
    #[test]
    #[ignore]
    fn mkv_merge_files_from_env() {
        let inputs = std::env::var("KS_MKV_MERGE_IN").expect("KS_MKV_MERGE_IN");
        let out = PathBuf::from(std::env::var("KS_MKV_MERGE_OUT").expect("KS_MKV_MERGE_OUT"));
        let mut demuxers: Vec<Box<dyn Demuxer>> = inputs
            .split(',')
            .map(|p| {
                let source = crate::media::source::FileSource::open(Path::new(p)).unwrap();
                if [".mp4", ".m4a", ".mov"].iter().any(|e| p.ends_with(e)) {
                    Box::new(Mp4Demuxer::open(Box::new(source), MediaLimits::DEFAULT).unwrap()) as Box<dyn Demuxer>
                } else {
                    Box::new(MatroskaDemuxer::open(Box::new(source), MediaLimits::DEFAULT).unwrap())
                }
            })
            .collect();
        let started = std::time::Instant::now();
        let muxed = write(&mut demuxers, &out, &MediaLimits::DEFAULT).unwrap();
        eprintln!("{muxed:?} in {:?}", started.elapsed());
        let mut d = open_path(&out).unwrap();
        let back = all_packets(&mut d).unwrap();
        for (k, m) in muxed.iter().enumerate() {
            assert_eq!(back.iter().filter(|p| p.track == k).count() as u64, m.packets);
        }
    }

    #[test]
    fn refuses_unwritable_codecs_and_cleans_up() {
        let mut inputs: Vec<Box<dyn Demuxer>> = vec![open_any("mp4-mov-text-subtitle.mp4")];
        let out = scratch("subtitle.mkv");
        let e = write(&mut inputs, &out, &MediaLimits::DEFAULT).err().unwrap();
        assert_eq!(e.reason, Reason::UnsupportedCodec, "{e}");
        assert!(!out.exists() && !with_suffix(&out, ".part").exists() && !with_suffix(&out, ".part-t0").exists());
    }

    /// A demuxer over packets in memory.
    struct Fake {
        tracks: Vec<DemuxTrack>,
        packets: std::vec::IntoIter<Packet>,
    }

    impl Demuxer for Fake {
        fn tracks(&self) -> &[DemuxTrack] {
            &self.tracks
        }
        fn next_packet(&mut self) -> MResult<Option<Packet>> {
            Ok(self.packets.next())
        }
    }

    fn vorbis_track() -> DemuxTrack {
        DemuxTrack {
            kind: TrackType::Audio,
            codec: CodecId::Vorbis,
            config: CodecConfig::Vorbis(vec![vec![1; 30], vec![3; 300], vec![5; 40]]),
            timescale: 48_000,
            language: Some("en-US".into()),
            name: Some("Vorbis".into()),
            is_default: false,
            width: 0,
            height: 0,
            sample_rate: 48_000,
            channels: 2,
            bits_per_sample: 0,
            priming_samples: None,
            colour: None,
            pixel_aspect: None,
        }
    }

    #[test]
    fn long_and_negative_timelines_split_clusters() {
        // 40 s of 1024-sample frames starting at -2048 samples: shifted to start at 0, and split
        // into Clusters of at most 5 s; Vorbis headers and a BCP 47 language round-trip.
        let packets: Vec<Packet> = (0..1900i64)
            .map(|i| Packet { track: 0, dts: i * 1024 - 2048, pts: i * 1024 - 2048, duration: Some(1024), keyframe: true, data: vec![i as u8; 3] })
            .collect();
        let mut inputs: Vec<Box<dyn Demuxer>> = vec![Box::new(Fake { tracks: vec![vorbis_track()], packets: packets.clone().into_iter() })];
        let out = scratch("vorbis.webm");
        write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap();
        let bytes = fs::read(&out).unwrap();
        let (doc, kids) = segment_children(&bytes);
        assert_eq!(doc, "webm");
        let clusters = kids.iter().filter(|k| k.0 == CLUSTER).count();
        assert!((8..=41).contains(&clusters), "{clusters}");
        let mut d = open_path(&out).unwrap();
        let t = d.tracks()[0].clone();
        assert_eq!(t.config, vorbis_track().config);
        assert_eq!(t.language.as_deref(), Some("en-US"));
        let back = all_packets(&mut d).unwrap();
        assert_eq!(back.len(), packets.len());
        assert_eq!(back[0].pts, 0);
        // -2048 samples is -42.67 ms, rounded to -43: everything moves 43 ms later.
        assert_eq!(back[1].pts, 22); // -1024 samples = -21.33 ms → -21 + 43
        assert!(back.iter().zip(&packets).all(|(a, b)| a.data == b.data));
        assert_eq!(back[0].duration, Some(21), "DefaultDuration 21.333 ms");
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn xiph_lacing_of_headers() {
        let laced = xiph_lace(&[vec![0; 2], vec![0; 255], vec![0; 1]]);
        assert_eq!(&laced[..4], &[2, 2, 255, 0]);
        assert_eq!(laced.len(), 4 + 258);
        assert_eq!(crate::media::mkv_demux::xiph_unlace(&laced).unwrap().iter().map(Vec::len).collect::<Vec<_>>(), [2, 255, 1]);
        assert_eq!(void(2), vec![0xEC, 0x80]);
        assert_eq!(void(200).len(), 200);
        assert_eq!(to_ms(1, 3), 333);
        // Halves round up, on both sides of 0.
        assert_eq!((to_ms(-1, 2000), to_ms(-3, 2000), to_ms(1, 2000)), (0, -1, 1));
    }
}
