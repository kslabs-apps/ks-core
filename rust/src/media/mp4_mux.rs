// spec: ISO/IEC 14496-12 (ISO base media file format, freely available edition) §4.2 (boxes,
// largesize), §4.3 `ftyp`, §8.1.1 `mdat`, §8.2.2 `mvhd`, §8.3.2 `tkhd`, §8.4.2 `mdhd`, §8.4.3
// `hdlr`, §8.4.5.2 `vmhd`, §8.4.5.3 `smhd`, §8.7.1-§8.7.2 `dinf`/`dref`/`url `, §8.5.2 `stsd`
// (§12.1.3 VisualSampleEntry, §12.2.3 AudioSampleEntry), §8.6.1.2 `stts`, §8.6.1.3 `ctts`
// (version 1 for negative offsets), §8.6.2 `stss`, §8.6.5-§8.6.6 `edts`/`elst`, §8.7.3 `stsz`,
// §8.7.4 `stsc`, §8.7.5 `stco`/`co64`; Encapsulation of Opus in ISO Base Media File Format v0.6.8
// §4.3 (`Opus` sample entry, `dOps`) with RFC 7845 §5.1 (OpusHead); Encapsulation of FLAC in ISO
// Base Media File Format v0.0.4 §3.3 (`fLaC`, `dfLa`) with RFC 9639 §8.1-§8.2 (metadata block
// header, STREAMINFO); ETSI TS 102 366 Annex F §F.4 (`ac-3`, `dac3`), §F.6 (`ec-3`, `dec3`) with
// ATSC A/52:2018 §5.3.1-§5.3.2 (syncinfo, bsi); AV1 Codec ISO Media File Format Binding v1.2.0
// §2.2-§2.3 (`av01`, `av1C`); VP Codec ISO Media File Format Binding v1.0 §2.1-§2.2 (`vp09`,
// `vpcC`) with the VP9 Bitstream and Decoding Process Specification v0.6 §6.2 (uncompressed
// header, color_config) and Annex A (levels); MP4 Registration Authority (brands, sample entry
// codes, object type indications 0x40 and 0x6B). The `esds` descriptors are written as
// SOURCES-mp4.md describes.

//! Writes the tracks of one or more demuxers into one progressive, fast-start MP4: `ftyp`, then
//! `moov`, then one `mdat` with the tracks interleaved in chunks of about half a second.
//!
//! Timing rules (each track keeps its own timescale):
//! - Decode times are stored from 0; the first packet's dts is the track's origin.
//! - A track whose packets carry only pts (all dts equal to pts, as Matroska gives them) but
//!   whose pts are not in order gets dts = the sorted pts, so B-frames keep their offsets.
//! - Decode times that go back or repeat are moved to 1 tick after the previous one (the pts
//!   stay), so `stts` only has positive deltas; the composition offset absorbs the change.
//! - Composition offsets are pts - dts, written to `ctts` version 0, or version 1 when one is
//!   negative. When a pts falls before the first dts, every offset is raised by the same amount
//!   so no composition time is negative.
//! - An edit list is written when a track's composition does not start at 0 (B-frames, audio
//!   priming) or when it starts later than the earliest track: an empty edit for the delay, then
//!   a media edit from the first presented sample (plus the audio priming).

use std::fs::{self, File};
use std::io::{self, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use super::demux::{CodecConfig, DemuxTrack, Demuxer, MuxedTrack};
use super::error::{MResult, MediaError, MediaLimits, Reason};
use super::model::TrackType;

/// The `mvhd` timescale: milliseconds, for the edit lists and track durations.
const MOVIE_TIMESCALE: u64 = 1000;
/// About this much media goes into one chunk, so players read video and audio together.
const CHUNK_SECONDS: f64 = 0.5;
const MAX_CHUNK_SAMPLES: usize = 1024;
const MAX_CHUNK_BYTES: u64 = 8 << 20;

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
    /// The duration the container stated, 0 when none.
    duration: u64,
    size: u32,
    sync: bool,
}

/// One output track during the write.
struct Out {
    input: usize,
    input_track: usize,
    track: DemuxTrack,
    path: PathBuf,
    writer: Option<BufWriter<File>>,
    samples: Vec<Raw>,
    bytes: u64,
    /// AC-3 without `dac3`, VP9 without `vpcC`: the first (key)frame, to derive one from.
    probe_frame: Option<Vec<u8>>,
}

/// A track's timing, ready for the sample tables.
#[derive(Debug, Default)]
struct Timing {
    /// Sample durations (decode deltas).
    durations: Vec<u32>,
    /// Composition offsets (pts - dts, raised so none presents before 0).
    offsets: Vec<i64>,
    /// Decode times from 0.
    decode: Vec<i64>,
    /// Sum of the durations (media timescale).
    media_duration: u64,
    /// The media time presented first (first composition time plus audio priming).
    media_time: i64,
    /// The end of the last composition (media timescale).
    composition_end: i64,
    /// When the track's content starts, in microseconds on the inputs' timeline.
    start_us: i128,
}

/// One chunk of samples, in the order they go in `mdat`.
#[derive(Debug, Clone, Copy)]
struct Chunk {
    track: usize,
    first: usize,
    count: usize,
    source: u64,
    length: u64,
    time: f64,
}

/// Writes every track of every input (input order, then track order) to `output` as one
/// progressive MP4 with `moov` first. Writes `<output>.part` and its `-t<n>` track files beside
/// it and renames the result over `output`; the temporary files are removed either way. Tracks
/// that yield no packet are left out. Codecs MP4 has no sample entry for here (subtitles,
/// Vorbis, VP8, E-AC-3 without `dec3`, anything else) fail with [`Reason::UnsupportedCodec`]
/// before anything is written.
pub(crate) fn write(
    inputs: &mut [Box<dyn Demuxer>],
    output: &Path,
    limits: &MediaLimits,
) -> MResult<Vec<MuxedTrack>> {
    write_with(inputs, output, limits, false)
}

/// [`write`], with 64-bit chunk offsets forced on (for tests of `co64` without a 4 GiB file).
fn write_with(
    inputs: &mut [Box<dyn Demuxer>],
    output: &Path,
    limits: &MediaLimits,
    force_co64: bool,
) -> MResult<Vec<MuxedTrack>> {
    let part = with_suffix(output, ".part");
    let mut cleanup = Cleanup(vec![part.clone()]);
    let mut outs: Vec<Out> = Vec::new();
    let mut bases = Vec::new();
    for (i, d) in inputs.iter().enumerate() {
        bases.push(outs.len());
        for (j, t) in d.tracks().iter().enumerate() {
            check_supported(t)?;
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
                path,
                writer: None,
                samples: Vec::new(),
                bytes: 0,
                probe_frame: None,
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
            let Ok(size) = u32::try_from(p.data.len()) else { return limit("packet of 4 GiB or more") };
            if o.probe_frame.is_none() && wants_probe_frame(&o.track.config) && (p.keyframe || o.track.kind != TrackType::Video) {
                o.probe_frame = Some(p.data.iter().take(64).copied().collect());
            }
            if let Some(w) = o.writer.as_mut() {
                w.write_all(&p.data).map_err(io_err)?;
            }
            o.bytes += size as u64;
            o.samples.push(Raw { dts: p.dts, pts: p.pts, duration: p.duration.unwrap_or(0), size, sync: p.keyframe });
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

    // Timing per track, then the common origin.
    let mut timings = Vec::with_capacity(outs.len());
    for o in &mut outs {
        timings.push(timing(o)?);
    }
    let origin = timings.iter().map(|t| t.start_us).min().unwrap_or(0);
    let entries: Vec<Vec<u8>> = outs.iter().map(sample_entry).collect::<MResult<_>>()?;

    // Chunks, interleaved by decode time.
    let mut chunks = Vec::new();
    for (k, (o, t)) in outs.iter().zip(&timings).enumerate() {
        let ts = o.track.timescale as f64;
        let delay = (t.start_us - origin) as f64 / 1e6;
        let mut source = 0u64;
        let mut current: Option<Chunk> = None;
        for (i, s) in o.samples.iter().enumerate() {
            let time = delay + (t.decode[i] - t.media_time) as f64 / ts;
            if let Some(c) = current.as_mut() {
                if time - c.time < CHUNK_SECONDS && c.count < MAX_CHUNK_SAMPLES && c.length + s.size as u64 <= MAX_CHUNK_BYTES {
                    c.count += 1;
                    c.length += s.size as u64;
                    source += s.size as u64;
                    continue;
                }
                chunks.push(*c);
            }
            current = Some(Chunk { track: k, first: i, count: 1, source, length: s.size as u64, time });
            source += s.size as u64;
        }
        chunks.extend(current);
    }
    chunks.sort_by(|a, b| a.time.total_cmp(&b.time).then(a.track.cmp(&b.track)).then(a.first.cmp(&b.first)));
    let body: u64 = chunks.iter().map(|c| c.length).sum();

    // moov's size does not depend on the offsets' values, only on stco versus co64.
    let ftyp = ftyp(&outs);
    let mdat_header: u64 = if body + 8 > u32::MAX as u64 { 16 } else { 8 };
    let layout = |base: u64, co64: bool| moov(&outs, &timings, &entries, &chunks, origin, base, co64);
    let mut co64 = force_co64;
    let mut size = layout(0, co64)?.len() as u64;
    if ftyp.len() as u64 + size + mdat_header + body > u32::MAX as u64 {
        co64 = true;
        size = layout(0, co64)?.len() as u64;
    }
    let moov = layout(ftyp.len() as u64 + size + mdat_header, co64)?;

    // Pass 2: ftyp, moov, mdat with the chunks copied from the track files.
    let file = File::create(&part).map_err(io_err)?;
    let mut w = BufWriter::with_capacity(1 << 20, file);
    w.write_all(&ftyp).map_err(io_err)?;
    w.write_all(&moov).map_err(io_err)?;
    if mdat_header == 16 {
        w.write_all(&1u32.to_be_bytes()).map_err(io_err)?;
        w.write_all(b"mdat").map_err(io_err)?;
        w.write_all(&(body + 16).to_be_bytes()).map_err(io_err)?;
    } else {
        w.write_all(&((body + 8) as u32).to_be_bytes()).map_err(io_err)?;
        w.write_all(b"mdat").map_err(io_err)?;
    }
    let mut sources: Vec<File> = outs.iter().map(|o| File::open(&o.path)).collect::<io::Result<_>>().map_err(io_err)?;
    let mut buffer = vec![0u8; 1 << 20];
    for c in &chunks {
        let f = &mut sources[c.track];
        f.seek(SeekFrom::Start(c.source)).map_err(io_err)?;
        let mut left = c.length;
        while left > 0 {
            let n = (left as usize).min(buffer.len());
            f.read_exact(&mut buffer[..n]).map_err(io_err)?;
            w.write_all(&buffer[..n]).map_err(io_err)?;
            left -= n as u64;
        }
    }
    let file = w.into_inner().map_err(|e| io_err(e.into_error()))?;
    file.sync_all().map_err(io_err)?;
    drop(file);
    drop(sources);
    fs::rename(&part, output).map_err(io_err)?;
    drop(cleanup);

    Ok(outs
        .iter()
        .zip(&timings)
        .map(|(o, t)| MuxedTrack {
            input: o.input,
            input_track: o.input_track,
            codec: o.track.codec,
            packets: o.samples.len() as u64,
            bytes: o.bytes,
            duration_us: (t.media_duration as i128 * 1_000_000 / o.track.timescale as i128) as i64,
        })
        .collect())
}

/// Whether MP4 has a sample entry here for the track's codec.
fn check_supported(t: &DemuxTrack) -> MResult<()> {
    let ok = match &t.config {
        CodecConfig::Avc(_) | CodecConfig::Hevc(_) | CodecConfig::Av1(_) | CodecConfig::Vp9(_) => t.kind == TrackType::Video,
        CodecConfig::Aac(_) | CodecConfig::Opus(_) | CodecConfig::Flac(_) | CodecConfig::Ac3(_) | CodecConfig::Mpeg1Audio => {
            t.kind == TrackType::Audio
        }
        CodecConfig::Eac3(Some(_)) => t.kind == TrackType::Audio,
        CodecConfig::Eac3(None) | CodecConfig::Vp8(_) | CodecConfig::Vorbis(_) | CodecConfig::Other(_) => false,
    };
    if ok { Ok(()) } else { unsupported(format!("{} ({}) cannot be written to MP4 here", t.codec.name(), t.kind.name())) }
}

fn wants_probe_frame(config: &CodecConfig) -> bool {
    matches!(config, CodecConfig::Ac3(None) | CodecConfig::Vp9(None))
}

/// The timing rules of the module comment, for one track.
fn timing(o: &mut Out) -> MResult<Timing> {
    let ts = o.track.timescale as i128;
    let s = &mut o.samples;
    let n = s.len();
    let dts_given = s.iter().any(|x| x.pts != x.dts);
    if !dts_given && s.windows(2).any(|w| w[1].pts < w[0].pts) {
        let mut sorted: Vec<i64> = s.iter().map(|x| x.pts).collect();
        sorted.sort_unstable();
        for (x, d) in s.iter_mut().zip(sorted) {
            x.dts = d;
        }
    }
    for i in 1..n {
        if s[i].dts <= s[i - 1].dts {
            s[i].dts = s[i - 1].dts.saturating_add(1);
        }
    }
    let dts0 = s[0].dts;
    let mut t = Timing::default();
    t.durations.reserve(n);
    for i in 0..n {
        let d: i128 = if i + 1 < n {
            s[i + 1].dts as i128 - s[i].dts as i128
        } else if s[i].duration > 0 {
            s[i].duration as i128
        } else {
            t.durations.last().copied().unwrap_or(0) as i128
        };
        let Ok(d) = u32::try_from(d) else {
            return limit(format!("a gap of {d} ticks between two packets (timescale {ts}) does not fit stts"));
        };
        t.durations.push(d);
    }
    let start_pts = s.iter().map(|x| x.pts).min().unwrap_or(0);
    let shift = (dts0 as i128 - start_pts as i128).max(0);
    t.offsets.reserve(n);
    t.decode.reserve(n);
    let mut end: i128 = 0;
    for (i, x) in s.iter().enumerate() {
        let decode = x.dts as i128 - dts0 as i128;
        let offset = x.pts as i128 - x.dts as i128 + shift;
        if offset < i32::MIN as i128 || offset > i32::MAX as i128 {
            return limit("a composition offset does not fit ctts");
        }
        end = end.max(decode + offset + t.durations[i] as i128);
        t.decode.push(decode as i64);
        t.offsets.push(offset as i64);
    }
    t.media_duration = t.durations.iter().map(|&d| d as u64).sum();
    let priming = match (o.track.kind, o.track.priming_samples) {
        (TrackType::Audio, Some(p)) if p > 0 => {
            let rate = if o.track.sample_rate > 0 { o.track.sample_rate as i128 } else { ts };
            (p as i128 * ts + rate / 2) / rate
        }
        _ => 0,
    };
    t.media_time = (start_pts as i128 - dts0 as i128 + shift + priming) as i64;
    t.composition_end = end as i64;
    t.start_us = start_pts as i128 * 1_000_000 / ts;
    Ok(t)
}

/// A box writer: `open` writes a size placeholder that `close` fills.
#[derive(Default)]
struct W(Vec<u8>);

impl W {
    fn u8(&mut self, v: u8) {
        self.0.push(v);
    }
    fn u16(&mut self, v: u16) {
        self.0.extend_from_slice(&v.to_be_bytes());
    }
    fn u24(&mut self, v: u32) {
        self.0.extend_from_slice(&v.to_be_bytes()[1..]);
    }
    fn u32(&mut self, v: u32) {
        self.0.extend_from_slice(&v.to_be_bytes());
    }
    fn u64(&mut self, v: u64) {
        self.0.extend_from_slice(&v.to_be_bytes());
    }
    fn bytes(&mut self, b: &[u8]) {
        self.0.extend_from_slice(b);
    }
    fn zeros(&mut self, n: usize) {
        self.0.resize(self.0.len() + n, 0);
    }
    fn open(&mut self, kind: &[u8; 4]) -> usize {
        let at = self.0.len();
        self.u32(0);
        self.bytes(kind);
        at
    }
    fn open_full(&mut self, kind: &[u8; 4], version: u8, flags: u32) -> usize {
        let at = self.open(kind);
        self.u8(version);
        self.u24(flags);
        at
    }
    fn close(&mut self, at: usize) -> MResult<()> {
        let Ok(size) = u32::try_from(self.0.len() - at) else { return limit("a box of 4 GiB or more") };
        self.0[at..at + 4].copy_from_slice(&size.to_be_bytes());
        Ok(())
    }
    /// A whole box with `payload`.
    fn leaf(&mut self, kind: &[u8; 4], payload: &[u8]) -> MResult<()> {
        let at = self.open(kind);
        self.bytes(payload);
        self.close(at)
    }
}

/// The unity matrix of §8.2.2 and §8.3.2.
const MATRIX: [u32; 9] = [0x0001_0000, 0, 0, 0, 0x0001_0000, 0, 0, 0, 0x4000_0000];

fn ftyp(outs: &[Out]) -> Vec<u8> {
    let mut w = W::default();
    let at = w.open(b"ftyp");
    w.bytes(b"isom");
    w.u32(512);
    for brand in [b"isom", b"iso2", b"avc1", b"mp41"] {
        w.bytes(brand);
    }
    if outs.iter().any(|o| matches!(o.track.config, CodecConfig::Av1(_))) {
        w.bytes(b"av01");
    }
    if outs.iter().any(|o| matches!(o.track.config, CodecConfig::Opus(_))) {
        w.bytes(b"Opus");
    }
    let _ = w.close(at);
    w.0
}

#[allow(clippy::too_many_arguments)]
fn moov(
    outs: &[Out],
    timings: &[Timing],
    entries: &[Vec<u8>],
    chunks: &[Chunk],
    origin: i128,
    base: u64,
    co64: bool,
) -> MResult<Vec<u8>> {
    // Each track's chunks in mdat order, with their file offsets.
    let mut per_track: Vec<Vec<(u64, u32)>> = vec![Vec::new(); outs.len()];
    let mut position = base;
    for c in chunks {
        per_track[c.track].push((position, c.count as u32));
        position += c.length;
    }
    let mut w = W::default();
    let moov = w.open(b"moov");
    let mut track_boxes = W::default();
    let mut movie_duration = 0u64;
    let videos = outs.iter().filter(|o| o.track.kind == TrackType::Video).count();
    let audios = outs.iter().filter(|o| o.track.kind == TrackType::Audio).count();
    let mut seen = [false; 2];
    for (k, (o, t)) in outs.iter().zip(timings).enumerate() {
        let ts = o.track.timescale as u64;
        let video = o.track.kind == TrackType::Video;
        let empty = ((t.start_us - origin).max(0) * MOVIE_TIMESCALE as i128 / 1_000_000) as u64;
        let presented = (t.composition_end - t.media_time).max(0) as u64;
        let segment = ((presented as u128 * MOVIE_TIMESCALE as u128 + ts as u128 / 2) / ts as u128) as u64;
        let edit = empty > 0 || t.media_time != 0;
        let track_duration = if edit {
            empty.saturating_add(segment)
        } else {
            ((t.media_duration as u128 * MOVIE_TIMESCALE as u128 + ts as u128 / 2) / ts as u128) as u64
        };
        movie_duration = movie_duration.max(track_duration);
        let first_of_kind = !std::mem::replace(&mut seen[usize::from(!video)], true);

        let w = &mut track_boxes;
        let trak = w.open(b"trak");
        // tkhd: enabled (first of its kind), in movie, in preview.
        let wide = track_duration > u32::MAX as u64;
        let tkhd = w.open_full(b"tkhd", u8::from(wide), if first_of_kind { 0x7 } else { 0x6 });
        if wide {
            w.zeros(16);
            w.u32(k as u32 + 1);
            w.u32(0);
            w.u64(track_duration);
        } else {
            w.zeros(8);
            w.u32(k as u32 + 1);
            w.u32(0);
            w.u32(track_duration as u32);
        }
        w.zeros(8);
        w.u16(0); // layer
        let group = match o.track.kind {
            TrackType::Audio if audios > 1 => 1,
            TrackType::Video if videos > 1 => 2,
            _ => 0,
        };
        w.u16(group);
        w.u16(if video { 0 } else { 0x0100 });
        w.u16(0);
        MATRIX.iter().for_each(|&m| w.u32(m));
        let (width, height) = if video { (o.track.width.min(0xFFFF), o.track.height.min(0xFFFF)) } else { (0, 0) };
        w.u32(width << 16);
        w.u32(height << 16);
        w.close(tkhd)?;

        if edit {
            let edts = w.open(b"edts");
            let entries = if empty > 0 { 2 } else { 1 };
            let wide = empty > u32::MAX as u64 || segment > u32::MAX as u64 || t.media_time > i32::MAX as i64;
            let elst = w.open_full(b"elst", u8::from(wide), 0);
            w.u32(entries);
            let entry = |w: &mut W, duration: u64, media_time: i64| {
                if wide {
                    w.u64(duration);
                    w.u64(media_time as u64);
                } else {
                    w.u32(duration as u32);
                    w.u32(media_time as i32 as u32);
                }
                w.u32(0x0001_0000); // media_rate 1.0
            };
            if empty > 0 {
                entry(w, empty, -1);
            }
            entry(w, segment, t.media_time);
            w.close(elst)?;
            w.close(edts)?;
        }

        let mdia = w.open(b"mdia");
        let wide = t.media_duration > u32::MAX as u64;
        let mdhd = w.open_full(b"mdhd", u8::from(wide), 0);
        if wide {
            w.zeros(16);
            w.u32(o.track.timescale);
            w.u64(t.media_duration);
        } else {
            w.zeros(8);
            w.u32(o.track.timescale);
            w.u32(t.media_duration as u32);
        }
        w.u16(pack_language(o.track.language.as_deref()));
        w.u16(0);
        w.close(mdhd)?;
        let hdlr = w.open_full(b"hdlr", 0, 0);
        w.u32(0);
        w.bytes(if video { b"vide" } else { b"soun" });
        w.zeros(12);
        w.bytes(if video { b"VideoHandler\0" } else { b"SoundHandler\0" });
        w.close(hdlr)?;
        let minf = w.open(b"minf");
        if video {
            let vmhd = w.open_full(b"vmhd", 0, 1);
            w.zeros(8);
            w.close(vmhd)?;
        } else {
            let smhd = w.open_full(b"smhd", 0, 0);
            w.zeros(4);
            w.close(smhd)?;
        }
        let dinf = w.open(b"dinf");
        let dref = w.open_full(b"dref", 0, 0);
        w.u32(1);
        let url = w.open_full(b"url ", 0, 1);
        w.close(url)?;
        w.close(dref)?;
        w.close(dinf)?;
        let stbl = w.open(b"stbl");
        let stsd = w.open_full(b"stsd", 0, 0);
        w.u32(1);
        w.bytes(&entries[k]);
        w.close(stsd)?;
        sample_tables(w, o, t, &per_track[k], co64)?;
        w.close(stbl)?;
        w.close(minf)?;
        w.close(mdia)?;
        w.close(trak)?;
    }

    let wide = movie_duration > u32::MAX as u64;
    let mvhd = w.open_full(b"mvhd", u8::from(wide), 0);
    if wide {
        w.zeros(16);
        w.u32(MOVIE_TIMESCALE as u32);
        w.u64(movie_duration);
    } else {
        w.zeros(8);
        w.u32(MOVIE_TIMESCALE as u32);
        w.u32(movie_duration as u32);
    }
    w.u32(0x0001_0000); // rate 1.0
    w.u16(0x0100); // volume 1.0
    w.zeros(10);
    MATRIX.iter().for_each(|&m| w.u32(m));
    w.zeros(24);
    w.u32(outs.len() as u32 + 1); // next_track_ID
    w.close(mvhd)?;
    w.bytes(&track_boxes.0);
    w.close(moov)?;
    Ok(w.0)
}

/// Run-length pairs of `values`.
fn runs<T: PartialEq + Copy>(values: impl Iterator<Item = T>) -> Vec<(u32, T)> {
    let mut out: Vec<(u32, T)> = Vec::new();
    for v in values {
        match out.last_mut() {
            Some((count, last)) if *last == v && *count < u32::MAX => *count += 1,
            _ => out.push((1, v)),
        }
    }
    out
}

fn sample_tables(w: &mut W, o: &Out, t: &Timing, chunks: &[(u64, u32)], co64: bool) -> MResult<()> {
    let stts = runs(t.durations.iter().copied());
    let at = w.open_full(b"stts", 0, 0);
    w.u32(stts.len() as u32);
    for (count, delta) in stts {
        w.u32(count);
        w.u32(delta);
    }
    w.close(at)?;

    if t.offsets.iter().any(|&x| x != 0) {
        let negative = t.offsets.iter().any(|&x| x < 0);
        let ctts = runs(t.offsets.iter().copied());
        let at = w.open_full(b"ctts", u8::from(negative), 0);
        w.u32(ctts.len() as u32);
        for (count, offset) in ctts {
            w.u32(count);
            w.u32(offset as i32 as u32);
        }
        w.close(at)?;
    }

    if o.samples.iter().any(|s| !s.sync) {
        let at = w.open_full(b"stss", 0, 0);
        let sync: Vec<u32> = (0..o.samples.len()).filter(|&i| o.samples[i].sync).map(|i| i as u32 + 1).collect();
        w.u32(sync.len() as u32);
        sync.iter().for_each(|&n| w.u32(n));
        w.close(at)?;
    }

    let at = w.open_full(b"stsc", 0, 0);
    let mut stsc: Vec<(u32, u32)> = Vec::new();
    for (i, &(_, count)) in chunks.iter().enumerate() {
        if stsc.last().map(|e| e.1) != Some(count) {
            stsc.push((i as u32 + 1, count));
        }
    }
    w.u32(stsc.len() as u32);
    for (first, count) in stsc {
        w.u32(first);
        w.u32(count);
        w.u32(1);
    }
    w.close(at)?;

    let at = w.open_full(b"stsz", 0, 0);
    let first = o.samples[0].size;
    if o.samples.iter().all(|s| s.size == first) {
        w.u32(first);
        w.u32(o.samples.len() as u32);
    } else {
        w.u32(0);
        w.u32(o.samples.len() as u32);
        o.samples.iter().for_each(|s| w.u32(s.size));
    }
    w.close(at)?;

    let at = w.open_full(if co64 { b"co64" } else { b"stco" }, 0, 0);
    w.u32(chunks.len() as u32);
    for &(offset, _) in chunks {
        if co64 {
            w.u64(offset);
        } else {
            w.u32(offset as u32);
        }
    }
    w.close(at)
}

/// §8.4.2.3: ISO 639-2/T, three lowercase letters packed in 15 bits; anything else is `und`.
fn pack_language(language: Option<&str>) -> u16 {
    let code = language.and_then(|l| l.split(['-', '_']).next()).unwrap_or("und");
    let code = if code.len() == 3 && code.bytes().all(|b| b.is_ascii_lowercase()) { code } else { "und" };
    code.bytes().fold(0u16, |v, b| (v << 5) | (b - 0x60) as u16)
}

/// The `stsd` entry for one track.
fn sample_entry(o: &Out) -> MResult<Vec<u8>> {
    let t = &o.track;
    let mut w = W::default();
    match &t.config {
        CodecConfig::Avc(c) => visual(&mut w, b"avc1", t, b"avcC", c)?,
        CodecConfig::Hevc(c) => visual(&mut w, b"hvc1", t, b"hvcC", c)?,
        CodecConfig::Av1(c) => visual(&mut w, b"av01", t, b"av1C", c)?,
        CodecConfig::Vp9(c) => {
            let derived;
            let c = match c {
                Some(c) => c,
                None => {
                    derived = vpcc_from_frame(o.probe_frame.as_deref().unwrap_or(&[]), t.width, t.height);
                    &derived
                }
            };
            visual(&mut w, b"vp09", t, b"vpcC", c)?
        }
        CodecConfig::Aac(asc) => {
            let at = audio(&mut w, b"mp4a", t.channels, 16, t.sample_rate);
            esds(&mut w, o, 0x40, Some(asc))?;
            w.close(at)?;
        }
        CodecConfig::Mpeg1Audio => {
            let at = audio(&mut w, b"mp4a", t.channels, 16, t.sample_rate);
            esds(&mut w, o, 0x6B, None)?;
            w.close(at)?;
        }
        CodecConfig::Opus(head) => {
            let dops = dops_from_head(head)?;
            let at = audio(&mut w, b"Opus", dops[1] as u32, 16, 48_000);
            w.leaf(b"dOps", &dops)?;
            w.close(at)?;
        }
        CodecConfig::Flac(blocks) => {
            let (blocks, rate, channels, bits) = flac_blocks(blocks)?;
            let at = audio(&mut w, b"fLaC", channels, bits, rate);
            let dfla = w.open_full(b"dfLa", 0, 0);
            w.bytes(&blocks);
            w.close(dfla)?;
            w.close(at)?;
        }
        CodecConfig::Ac3(dac3) => {
            let dac3 = match dac3 {
                Some(d) => d.clone(),
                None => match dac3_from_frame(o.probe_frame.as_deref().unwrap_or(&[])) {
                    Some(d) => d.to_vec(),
                    None => return unsupported("AC-3 track without dac3 and no AC-3 sync frame to make one from"),
                },
            };
            let at = audio(&mut w, b"ac-3", t.channels, 16, t.sample_rate);
            w.leaf(b"dac3", &dac3)?;
            w.close(at)?;
        }
        CodecConfig::Eac3(Some(dec3)) => {
            let at = audio(&mut w, b"ec-3", t.channels, 16, t.sample_rate);
            w.leaf(b"dec3", dec3)?;
            w.close(at)?;
        }
        _ => return unsupported(format!("{} cannot be written to MP4 here", t.codec.name())),
    }
    Ok(w.0)
}

/// §12.1.3 VisualSampleEntry with its configuration box.
fn visual(w: &mut W, kind: &[u8; 4], t: &DemuxTrack, config_kind: &[u8; 4], config: &[u8]) -> MResult<()> {
    let at = w.open(kind);
    w.zeros(6);
    w.u16(1); // data_reference_index
    w.zeros(16); // pre_defined, reserved, pre_defined[3]
    w.u16(t.width.min(0xFFFF) as u16);
    w.u16(t.height.min(0xFFFF) as u16);
    w.u32(0x0048_0000); // 72 dpi
    w.u32(0x0048_0000);
    w.u32(0);
    w.u16(1); // frame_count
    w.zeros(32); // compressorname
    w.u16(0x0018); // depth
    w.u16(0xFFFF); // pre_defined = -1
    w.leaf(config_kind, config)?;
    // §12.1.5 ColourInformationBox, 'nclx': H.273 code points (2 where not stated) and the
    // full-range flag, so a player need not look inside the bitstream.
    if let Some(c) = t.colour.filter(|c| c.is_stated()) {
        let mut p = b"nclx".to_vec();
        for code in [c.primaries, c.transfer, c.matrix] {
            p.extend_from_slice(&(code.unwrap_or(2) as u16).to_be_bytes());
        }
        p.push(if c.full_range == Some(true) { 0x80 } else { 0 });
        w.leaf(b"colr", &p)?;
    }
    // §12.1.4 PixelAspectRatioBox, for pixels that are not square.
    if let Some((h, v)) = t.pixel_aspect {
        w.leaf(b"pasp", &[h.to_be_bytes(), v.to_be_bytes()].concat())?;
    }
    w.close(at)
}

/// §12.2.3 AudioSampleEntry (version 0); the caller adds the configuration box and closes it.
fn audio(w: &mut W, kind: &[u8; 4], channels: u32, sample_size: u32, rate: u32) -> usize {
    let at = w.open(kind);
    w.zeros(6);
    w.u16(1);
    w.zeros(8);
    w.u16(channels.clamp(1, 0xFFFF) as u16);
    w.u16(sample_size as u16);
    w.zeros(4);
    // 16.16 fixed point; a rate that does not fit is written as 0 (the FLAC binding's rule).
    w.u32(if rate <= 0xFFFF { rate << 16 } else { 0 });
    at
}

/// One descriptor: tag, size in 7-bit groups, payload.
fn descriptor(w: &mut W, tag: u8, payload: &[u8]) {
    w.u8(tag);
    let size = payload.len() as u32;
    let groups: Vec<u8> = (0..4).rev().map(|i| ((size >> (7 * i)) & 0x7F) as u8).skip_while(|&g| g == 0).collect();
    let groups = if groups.is_empty() { vec![0] } else { groups };
    for (i, g) in groups.iter().enumerate() {
        w.u8(if i + 1 < groups.len() { g | 0x80 } else { *g });
    }
    w.bytes(payload);
}

/// `esds`: ES_Descriptor > DecoderConfigDescriptor (> DecoderSpecificInfo), SLConfigDescriptor.
fn esds(w: &mut W, o: &Out, object_type: u8, info: Option<&[u8]>) -> MResult<()> {
    let ts = o.track.timescale as u64;
    let duration: u64 = {
        let first = o.samples.first().map_or(0, |s| s.dts);
        let last = o.samples.last().map_or(0, |s| s.dts);
        (last - first).max(0) as u64
    };
    let avg = if duration > 0 { (o.bytes as u128 * 8 * ts as u128 / duration as u128).min(u32::MAX as u128) as u32 } else { 0 };
    let mut window: Vec<(i64, u64)> = Vec::new();
    for s in &o.samples {
        let second = s.dts.div_euclid(ts as i64);
        match window.last_mut() {
            Some((sec, bytes)) if *sec == second => *bytes += s.size as u64,
            _ => window.push((second, s.size as u64)),
        }
    }
    let max = window.iter().map(|&(_, b)| b * 8).max().unwrap_or(0).max(avg as u64).min(u32::MAX as u64) as u32;
    let buffer = o.samples.iter().map(|s| s.size).max().unwrap_or(0).min(0xFF_FFFF);

    let mut config = W::default();
    config.u8(object_type);
    config.u8(0x15); // streamType 5 (audio) << 2, upStream 0, reserved 1
    config.u24(buffer);
    config.u32(max);
    config.u32(avg);
    if let Some(info) = info {
        descriptor(&mut config, 5, info);
    }
    let mut es = W::default();
    es.u16(0); // ES_ID
    es.u8(0); // no dependsOn, URL or OCR stream
    descriptor(&mut es, 4, &config.0);
    descriptor(&mut es, 6, &[0x02]); // SLConfigDescriptor, predefined 2
    let at = w.open_full(b"esds", 0, 0);
    descriptor(w, 3, &es.0);
    w.close(at)
}

/// RFC 7845 §5.1 OpusHead to the `dOps` payload of Opus in ISOBMFF §4.3.2.
fn dops_from_head(head: &[u8]) -> MResult<Vec<u8>> {
    let bad = || Err(MediaError::new(Reason::Malformed, "Opus identification header is not valid", None));
    if head.len() < 19 || &head[..8] != b"OpusHead" || head[8] & 0xF0 != 0 {
        return bad();
    }
    let channels = head[9];
    let family = head[18];
    let mut d = vec![0, channels];
    d.extend_from_slice(&u16::from_le_bytes([head[10], head[11]]).to_be_bytes());
    d.extend_from_slice(&u32::from_le_bytes([head[12], head[13], head[14], head[15]]).to_be_bytes());
    d.extend_from_slice(&u16::from_le_bytes([head[16], head[17]]).to_be_bytes());
    d.push(family);
    if family != 0 {
        let end = 21 + channels as usize;
        if head.len() < end {
            return bad();
        }
        d.extend_from_slice(&head[19..end]);
    }
    Ok(d)
}

/// The FLAC metadata blocks with the last-block flag set on the final one only, and the sample
/// rate, channel count and bits per sample from STREAMINFO (RFC 9639 §8.2).
fn flac_blocks(blocks: &[u8]) -> MResult<(Vec<u8>, u32, u32, u32)> {
    let bad = || Err(MediaError::new(Reason::Malformed, "FLAC metadata blocks are not valid", None));
    let mut out = blocks.to_vec();
    let mut at = 0;
    let mut starts = Vec::new();
    while at + 4 <= out.len() {
        let length = ((out[at + 1] as usize) << 16) | ((out[at + 2] as usize) << 8) | out[at + 3] as usize;
        starts.push(at);
        at += 4 + length;
    }
    if at != out.len() || starts.is_empty() || out[0] & 0x7F != 0 || out.len() < 4 + 34 {
        return bad();
    }
    for (i, &s) in starts.iter().enumerate() {
        out[s] = (out[s] & 0x7F) | if i + 1 == starts.len() { 0x80 } else { 0 };
    }
    let info = &out[4..38];
    let rate = ((info[10] as u32) << 12) | ((info[11] as u32) << 4) | (info[12] as u32 >> 4);
    let channels = ((info[12] >> 1) & 0x07) as u32 + 1;
    let bits = ((((info[12] & 1) << 4) | (info[13] >> 4)) as u32) + 1;
    Ok((out, rate, channels, bits))
}

/// MSB-first bits.
struct Bits<'b> {
    bytes: &'b [u8],
    at: usize,
}

impl Bits<'_> {
    fn bits(&mut self, n: usize) -> Option<u32> {
        let mut v = 0u32;
        for _ in 0..n {
            let byte = *self.bytes.get(self.at / 8)?;
            v = (v << 1) | ((byte >> (7 - self.at % 8)) & 1) as u32;
            self.at += 1;
        }
        Some(v)
    }
}

/// ETSI TS 102 366 §F.4 `dac3` from an AC-3 sync frame (ATSC A/52 §5.3.1 syncinfo, §5.3.2 bsi).
fn dac3_from_frame(frame: &[u8]) -> Option<[u8; 3]> {
    let mut b = Bits { bytes: frame, at: 0 };
    if b.bits(16)? != 0x0B77 {
        return None;
    }
    b.bits(16)?; // crc1
    let fscod = b.bits(2)?;
    let frmsizecod = b.bits(6)?;
    let bsid = b.bits(5)?;
    let bsmod = b.bits(3)?;
    let acmod = b.bits(3)?;
    if bsid > 8 || fscod == 3 {
        return None;
    }
    if acmod & 1 != 0 && acmod != 1 {
        b.bits(2)?; // cmixlev
    }
    if acmod & 4 != 0 {
        b.bits(2)?; // surmixlev
    }
    if acmod == 2 {
        b.bits(2)?; // dsurmod
    }
    let lfeon = b.bits(1)?;
    let v = (fscod << 22) | (bsid << 17) | (bsmod << 14) | (acmod << 11) | (lfeon << 10) | ((frmsizecod >> 1) << 5);
    Some([(v >> 16) as u8, (v >> 8) as u8, v as u8])
}

/// A minimal `vpcC` payload (full-box header included) from what the first keyframe's
/// uncompressed header says (VP9 §6.2) and the picture size (level, Annex A). Colour primaries
/// and transfer are written as unspecified (2).
fn vpcc_from_frame(frame: &[u8], width: u32, height: u32) -> Vec<u8> {
    let (mut profile, mut depth, mut chroma, mut full_range, mut matrix) = (0u8, 8u8, 0u8, 0u8, 2u8);
    let mut b = Bits { bytes: frame, at: 0 };
    let mut parse = || -> Option<()> {
        if b.bits(2)? != 2 {
            return None;
        }
        let low = b.bits(1)?;
        let high = b.bits(1)?;
        profile = ((high << 1) | low) as u8;
        if profile == 3 {
            b.bits(1)?;
        }
        if b.bits(1)? == 1 || b.bits(1)? != 0 {
            return None; // show_existing_frame, or not a key frame
        }
        b.bits(2)?; // show_frame, error_resilient_mode
        if b.bits(24)? != 0x49_8342 {
            return None;
        }
        if profile >= 2 {
            depth = if b.bits(1)? == 1 { 12 } else { 10 };
        }
        let color_space = b.bits(3)?;
        let (ss_x, ss_y);
        if color_space != 7 {
            full_range = b.bits(1)? as u8;
            if profile == 1 || profile == 3 {
                ss_x = b.bits(1)?;
                ss_y = b.bits(1)?;
            } else {
                (ss_x, ss_y) = (1, 1);
            }
        } else {
            full_range = 1;
            matrix = 0;
            (ss_x, ss_y) = (0, 0);
        }
        // vpcC chromaSubsampling: 0 4:2:0 (siting not stated), 2 4:2:2, 3 4:4:4.
        chroma = match (ss_x, ss_y) {
            (1, 0) => 2,
            (0, 0) => 3,
            _ => 0,
        };
        Some(())
    };
    let _ = parse();
    // VP9 Annex A: the smallest level whose maximum picture size holds the picture.
    const LEVELS: [(u64, u8); 9] = [
        (36_864, 10),
        (73_728, 11),
        (122_880, 20),
        (245_760, 21),
        (552_960, 30),
        (983_040, 31),
        (2_228_224, 40),
        (8_912_896, 50),
        (35_651_584, 60),
    ];
    let area = width as u64 * height as u64;
    let level = LEVELS.iter().find(|&&(max, _)| area <= max).map_or(62, |&(_, l)| l);
    vec![1, 0, 0, 0, profile, level, (depth << 4) | (chroma << 1) | full_range, 2, 2, matrix, 0, 0]
}

#[cfg(test)]
mod tests {
    use std::process::Command;

    use super::*;
    use crate::media::model::CodecId;
    use crate::media::demux::Packet;
    use crate::media::mp4_demux::tests::{Json, all_packets, open_fixture, open_path};

    fn scratch(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("ks-mp4-mux-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        dir.join(name)
    }

    /// Per output track: (input, input track) and the input's packets.
    fn merge(names: &[&str], out_name: &str) -> (PathBuf, Vec<MuxedTrack>, Vec<Vec<Packet>>) {
        let mut inputs: Vec<Box<dyn Demuxer>> = names.iter().map(|n| Box::new(open_fixture(n)) as Box<dyn Demuxer>).collect();
        let out = scratch(out_name);
        let muxed = write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap_or_else(|e| panic!("{out_name}: {e}"));
        let mut expected = Vec::new();
        for m in &muxed {
            let mut d = open_fixture(names[m.input]);
            let packets = all_packets(&mut d).unwrap();
            expected.push(packets.into_iter().filter(|p| p.track == m.input_track).collect());
        }
        (out, muxed, expected)
    }

    fn top_level(path: &Path) -> Vec<String> {
        let bytes = fs::read(path).unwrap();
        let mut at = 0usize;
        let mut kinds = Vec::new();
        while at + 8 <= bytes.len() {
            let mut size = u32::from_be_bytes(bytes[at..at + 4].try_into().unwrap()) as u64;
            if size == 1 {
                size = u64::from_be_bytes(bytes[at + 8..at + 16].try_into().unwrap());
            }
            kinds.push(String::from_utf8_lossy(&bytes[at + 4..at + 8]).into_owned());
            at += size as usize;
        }
        assert_eq!(at, bytes.len(), "boxes cover the file");
        kinds
    }

    fn check_round_trip(names: &[&str], out_name: &str) -> PathBuf {
        let (out, muxed, expected) = merge(names, out_name);
        assert_eq!(top_level(&out), ["ftyp", "moov", "mdat"], "{out_name}");
        let mut d = open_path(&out).unwrap();
        let packets = all_packets(&mut d).unwrap();
        assert_eq!(d.tracks().len(), muxed.len());
        for (k, m) in muxed.iter().enumerate() {
            let got: Vec<&Packet> = packets.iter().filter(|p| p.track == k).collect();
            let want = &expected[k];
            assert_eq!(got.len(), want.len(), "{out_name} track {k}");
            assert_eq!(m.packets as usize, want.len());
            assert_eq!(m.bytes, want.iter().map(|p| p.data.len() as u64).sum::<u64>());
            for (g, w) in got.iter().zip(want) {
                assert_eq!(g.data, w.data, "{out_name} track {k}");
                assert_eq!(g.keyframe, w.keyframe, "{out_name} track {k}");
                assert_eq!(g.pts - g.dts, w.pts - w.dts, "{out_name} track {k}: composition offset");
            }
            let input = &open_fixture(names[m.input]).tracks()[m.input_track].clone();
            let t = &d.tracks()[k];
            assert_eq!((t.codec, &t.config, t.timescale), (input.codec, &input.config, input.timescale));
            assert_eq!(t.language, input.language);
            assert_eq!(t.priming_samples, input.priming_samples, "{out_name} track {k}: priming");
            assert_eq!((t.width, t.height, t.channels, t.sample_rate), (input.width, input.height, input.channels, input.sample_rate));
        }
        // Interleaved: neither track's data is all in one run.
        if muxed.len() > 1 {
            let switches = packets.windows(2).filter(|w| w[0].track != w[1].track).count();
            assert!(switches > 1, "{out_name}: not interleaved");
        }
        oracle(&out, &muxed);
        out
    }

    /// ffprobe and ffmpeg as test oracles (programs only), when they are installed.
    fn oracle(out: &Path, muxed: &[MuxedTrack]) {
        let Ok(probe) = Command::new("ffprobe").args(["-v", "error", "-show_streams", "-of", "json"]).arg(out).output() else {
            eprintln!("ffprobe not found: oracle skipped");
            return;
        };
        assert!(probe.status.success(), "ffprobe: {}", String::from_utf8_lossy(&probe.stderr));
        assert!(probe.stderr.is_empty(), "ffprobe: {}", String::from_utf8_lossy(&probe.stderr));
        let json = Json::parse(&String::from_utf8_lossy(&probe.stdout));
        let streams = json.get("streams").unwrap().arr();
        assert_eq!(streams.len(), muxed.len());
        for (s, m) in streams.iter().zip(muxed) {
            let name = s.get("codec_name").and_then(Json::str).unwrap();
            let expected = match m.codec {
                CodecId::H264 => "h264",
                CodecId::Hevc => "hevc",
                CodecId::Aac => "aac",
                other => other.name(),
            };
            assert_eq!(name, expected);
            let frames: u64 = s.get("nb_frames").and_then(Json::str).unwrap().parse().unwrap();
            assert_eq!(frames, m.packets, "{name}: nb_frames");
        }
        if let Ok(decode) = Command::new("ffmpeg").args(["-v", "error", "-i"]).arg(out).args(["-f", "null", "-"]).output() {
            assert!(decode.status.success() && decode.stderr.is_empty(), "ffmpeg: {}", String::from_utf8_lossy(&decode.stderr));
        }
    }

    #[test]
    fn merges_dash_video_and_audio() {
        let out = check_round_trip(&["dash-h264-video.mp4", "dash-aac-audio.m4a"], "dash.mp4");
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn merges_progressive_video_and_m4a() {
        let out = check_round_trip(&["mp4-h264-aac-faststart.mp4", "m4a-aac-tags.m4a"], "faststart-m4a.mp4");
        let d = open_path(&out).unwrap();
        assert_eq!(d.tracks().len(), 3);
        // The first track of each kind is enabled, the second audio track is not.
        assert_eq!(d.tracks().iter().map(|t| t.is_default).collect::<Vec<_>>(), [true, true, false]);
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn rewrites_hevc() {
        let out = check_round_trip(&["mp4-hevc-aac.mp4"], "hevc.mp4");
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn keeps_bframes_and_the_edit_list() {
        let out = check_round_trip(&["mp4-h264-bframes-editlist.mp4"], "bframes.mp4");
        let bytes = fs::read(&out).unwrap();
        assert!(bytes.windows(4).any(|w| w == b"ctts"));
        assert!(bytes.windows(4).any(|w| w == b"elst"));
        // ffprobe presents the video from 0, as it does the input.
        if let Ok(p) = Command::new("ffprobe")
            .args(["-v", "error", "-select_streams", "v", "-show_entries", "stream=start_time", "-of", "csv=p=0"])
            .arg(&out)
            .output()
        {
            assert_eq!(String::from_utf8_lossy(&p.stdout).trim(), "0.000000");
        }
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn writes_co64_offsets() {
        let mut inputs: Vec<Box<dyn Demuxer>> =
            vec![Box::new(open_fixture("dash-h264-video.mp4")), Box::new(open_fixture("dash-aac-audio.m4a"))];
        let out = scratch("co64.mp4");
        let muxed = write_with(&mut inputs, &out, &MediaLimits::DEFAULT, true).unwrap();
        let bytes = fs::read(&out).unwrap();
        assert!(bytes.windows(4).any(|w| w == b"co64") && !bytes.windows(4).any(|w| w == b"stco"));
        let mut d = open_path(&out).unwrap();
        let back = all_packets(&mut d).unwrap();
        for (k, m) in muxed.iter().enumerate() {
            let mut input = open_fixture(if k == 0 { "dash-h264-video.mp4" } else { "dash-aac-audio.m4a" });
            let want: Vec<Vec<u8>> = all_packets(&mut input).unwrap().into_iter().map(|p| p.data).collect();
            let got: Vec<Vec<u8>> = back.iter().filter(|p| p.track == k).map(|p| p.data.clone()).collect();
            assert_eq!(got, want);
            assert_eq!(m.packets as usize, want.len());
        }
        oracle(&out, &muxed);
        fs::remove_file(out).unwrap();
    }

    /// Merges the files in `KS_MP4_MERGE_IN` (comma-separated MP4/M4A paths) into
    /// `KS_MP4_MERGE_OUT`, for trying other codecs and long files by hand:
    /// `KS_MP4_MERGE_IN=a.mp4,b.m4a KS_MP4_MERGE_OUT=out.mp4 cargo test --features media merge_files_from_env -- --ignored`
    #[test]
    #[ignore]
    fn merge_files_from_env() {
        let inputs = std::env::var("KS_MP4_MERGE_IN").expect("KS_MP4_MERGE_IN");
        let out = PathBuf::from(std::env::var("KS_MP4_MERGE_OUT").expect("KS_MP4_MERGE_OUT"));
        let mut demuxers: Vec<Box<dyn Demuxer>> =
            inputs.split(',').map(|p| Box::new(open_path(Path::new(p)).unwrap()) as Box<dyn Demuxer>).collect();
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
    fn refuses_subtitles_and_cleans_up() {
        let mut inputs: Vec<Box<dyn Demuxer>> = vec![Box::new(open_fixture("mp4-mov-text-subtitle.mp4"))];
        let out = scratch("subtitle.mp4");
        let e = write(&mut inputs, &out, &MediaLimits::DEFAULT).err().unwrap();
        assert_eq!(e.reason, Reason::UnsupportedCodec);
        assert!(!out.exists() && !with_suffix(&out, ".part").exists() && !with_suffix(&out, ".part-t0").exists());
    }

    /// A demuxer over packets in memory, for the timing rules.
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

    fn video_track(timescale: u32) -> DemuxTrack {
        let d = open_fixture("mp4-h264-aac-faststart.mp4");
        DemuxTrack { timescale, ..d.tracks()[0].clone() }
    }

    #[test]
    fn pts_only_input_gets_sorted_dts() {
        // Matroska-like: pts only, B-frame order I P B B, 1000 ticks per second.
        let pts = [0i64, 120, 40, 80, 240, 160, 200];
        let packets = pts
            .iter()
            .enumerate()
            .map(|(i, &p)| Packet { track: 0, dts: p, pts: p, duration: Some(40), keyframe: i == 0, data: vec![0, 0, 0, 1, i as u8] })
            .collect::<Vec<_>>();
        let mut inputs: Vec<Box<dyn Demuxer>> = vec![Box::new(Fake { tracks: vec![video_track(1000)], packets: packets.into_iter() })];
        let out = scratch("pts-only.mp4");
        let muxed = write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap();
        assert_eq!(muxed[0].packets, 7);
        assert_eq!(muxed[0].duration_us, 280_000);
        let mut d = open_path(&out).unwrap();
        let back = all_packets(&mut d).unwrap();
        assert_eq!(back.iter().map(|p| p.dts).collect::<Vec<_>>(), [0, 40, 80, 120, 160, 200, 240]);
        assert_eq!(back.iter().map(|p| p.pts).collect::<Vec<_>>(), pts);
        assert!(fs::read(&out).unwrap().windows(4).any(|w| w == b"ctts"));
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn decreasing_dts_are_clamped() {
        let times = [(0i64, 0i64), (40, 40), (30, 80), (120, 120)];
        let packets = times
            .iter()
            .map(|&(dts, pts)| Packet { track: 0, dts, pts, duration: None, keyframe: true, data: vec![1, 2, 3] })
            .collect::<Vec<_>>();
        let mut inputs: Vec<Box<dyn Demuxer>> = vec![Box::new(Fake { tracks: vec![video_track(1000)], packets: packets.into_iter() })];
        let out = scratch("clamped.mp4");
        write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap();
        let mut d = open_path(&out).unwrap();
        let back = all_packets(&mut d).unwrap();
        assert_eq!(back.iter().map(|p| p.dts).collect::<Vec<_>>(), [0, 40, 41, 120]);
        assert_eq!(back.iter().map(|p| p.pts).collect::<Vec<_>>(), [0, 40, 80, 120]);
        fs::remove_file(out).unwrap();
    }

    #[test]
    fn opus_and_flac_configs_round_trip() {
        let head = [b"OpusHead".as_slice(), &[1, 2, 0x38, 0x01, 0x80, 0xBB, 0, 0, 0, 0, 0]].concat();
        let dops = dops_from_head(&head).unwrap();
        assert_eq!(crate::media::mp4_demux::opus_head(&dops).unwrap(), head);
        // STREAMINFO for 44.1 kHz, 2 channels, 16 bits, not marked last; then a PADDING block.
        let mut info = vec![0u8, 0, 0, 34];
        info.extend_from_slice(&[0x10, 0x00, 0x10, 0x00, 0, 0, 0, 0, 0, 0]);
        info.extend_from_slice(&[0x0A, 0xC4, 0x42, 0xF0, 0, 0, 0, 0]);
        info.extend_from_slice(&[0; 16]);
        info.extend_from_slice(&[1, 0, 0, 2, 0, 0]);
        let (blocks, rate, channels, bits) = flac_blocks(&info).unwrap();
        assert_eq!((rate, channels, bits), (44_100, 2, 16));
        assert_eq!((blocks[0] & 0x80, blocks[38] & 0x80), (0, 0x80));
        assert!(flac_blocks(&info[..20]).is_err());
    }

    #[test]
    fn derived_configs() {
        // AC-3: 48 kHz (fscod 0), frmsizecod 0x0E, bsid 8, bsmod 0, acmod 2 (dsurmod), lfeon 0.
        let frame = [0x0B, 0x77, 0, 0, 0x0E, 0x40, 0x40, 0x00];
        let dac3 = dac3_from_frame(&frame).unwrap();
        let v = u32::from_be_bytes([0, dac3[0], dac3[1], dac3[2]]);
        assert_eq!((v >> 22, (v >> 17) & 0x1F, (v >> 11) & 7, (v >> 10) & 1, (v >> 5) & 0x1F), (0, 8, 2, 0, 7));
        assert!(dac3_from_frame(&[0, 0, 0]).is_none());
        // VP9 profile 0 key frame: marker 2, profile 0, show_existing 0, key frame, show, not
        // error resilient, sync code, color_space 1 (BT.601), studio range.
        let header = [0b1000_0010, 0x49, 0x83, 0x42, 0b0010_0000];
        let vpcc = vpcc_from_frame(&header, 1280, 720);
        assert_eq!(vpcc, [1, 0, 0, 0, 0, 31, 0x80, 2, 2, 2, 0, 0]);
    }

    #[test]
    fn languages_pack() {
        assert_eq!(pack_language(Some("eng")), 0x15C7);
        assert_eq!(pack_language(Some("hin")), ((b'h' - 0x60) as u16) << 10 | ((b'i' - 0x60) as u16) << 5 | (b'n' - 0x60) as u16);
        assert_eq!(pack_language(Some("en-US")), 0x55C4);
        assert_eq!(pack_language(None), 0x55C4);
    }

    #[test]
    fn audio_starting_later_gets_an_empty_edit() {
        let video = video_track(1000);
        let d = open_fixture("m4a-aac-tags.m4a");
        let audio = DemuxTrack { timescale: 1000, priming_samples: None, ..d.tracks()[0].clone() };
        let mut packets = Vec::new();
        for i in 0..10 {
            packets.push(Packet { track: 0, dts: i * 100, pts: i * 100, duration: Some(100), keyframe: i == 0, data: vec![9; 10] });
            packets.push(Packet { track: 1, dts: 500 + i * 50, pts: 500 + i * 50, duration: Some(50), keyframe: true, data: vec![7; 5] });
        }
        let mut inputs: Vec<Box<dyn Demuxer>> =
            vec![Box::new(Fake { tracks: vec![video, audio], packets: packets.into_iter() })];
        let out = scratch("late-audio.mp4");
        write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap();
        let bytes = fs::read(&out).unwrap();
        let at = bytes.windows(4).position(|w| w == b"elst").unwrap();
        // One elst (audio): two entries, an empty edit of 500 ms then the media from time 0.
        assert_eq!(bytes.windows(4).filter(|w| w == b"elst").count(), 1);
        assert_eq!(u32::from_be_bytes(bytes[at + 8..at + 12].try_into().unwrap()), 2);
        assert_eq!(u32::from_be_bytes(bytes[at + 12..at + 16].try_into().unwrap()), 500);
        assert_eq!(u32::from_be_bytes(bytes[at + 16..at + 20].try_into().unwrap()), u32::MAX);
        assert_eq!(u32::from_be_bytes(bytes[at + 28..at + 32].try_into().unwrap()), 0);
        fs::remove_file(out).unwrap();
    }
}
