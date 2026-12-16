// spec: ISO/IEC 14496-12 §4.3 (ftyp), §8.2.2 (mvhd), §8.3.2 (tkhd), §8.3.3 (tref), §8.4.2 (mdhd,
// ISO 639-2/T packed language), §8.4.3 (hdlr), §8.4.6 (elng), §8.5.2 (stsd, SampleEntry,
// VisualSampleEntry, AudioSampleEntry), §8.6.1.2 (stts), §8.6.6 (elst), §8.7.3 (stsz, stz2), §8.8
// (mvex, mehd, trex, moof, tfhd, trun), §12.1.4 (pasp), §12.1.5 (colr 'nclx'), §8.12 (sinf, frma);
// Apple QuickTime File Format Specification: "Sound Sample Description (Version 1)" and "(Version
// 2)", "Color Parameter Atom ('colr', 'nclc')", "Mastering Display Color Volume Atom ('mdcv')",
// "Content Light Level Info Atom ('clli')", "Metadata Item List ('ilst')", "User Data Atoms"
// (©nam, ©too), "Language Code Values", "Chapter Lists" ('chap'), "MPEG-4 Elementary Stream
// Descriptor Atom ('esds')"; 3GPP TS 26.245 §5.16 (tx3g); ETSI TS 102 366 Annex F (dac3, dec3,
// Table F.6.1 chan_loc) with ATSC A/52:2018 Table 5.6 (fscod) and Table 5.8 (acmod);
// Encapsulation of Opus in ISO Base Media File Format v0.6.8 §4.3.2 (dOps) with RFC 7845 §5.1;
// Encapsulation of FLAC in ISO Base Media File Format v0.0.4 §3.3.2 (dfLa) with RFC 9639 §8.2
// (STREAMINFO). The same walk and reading as media-core's `isobmff/Mp4Probe.kt`, so both give the
// same answer for the same file.

//! The probe of an MP4, MOV or M4A file: `ftyp`, `moov` and, for fragmented files, its `moof`s.

use std::collections::{HashMap, HashSet};

use super::boxes::{self, BoxHeader};
use super::codecs;
use super::error::{MResult, MediaLimits, Reason, fail};
use super::model::{AudioInfo, CodecId, ColourInfo, ContainerFormat, DolbyVisionConfig, LayoutIssue, MediaInfo, TrackInfo, TrackType, VideoInfo};
use super::parameter_sets;
use super::source::{Cursor, SourceReader, be, fourcc_at, latin1, non_blank, utf8};

/// The most `moof` boxes read for fragment durations and sizes.
const MAX_FRAGMENTS: usize = 100_000;
/// The largest `moof` read (real ones are a few kilobytes).
const MAX_MOOF_BYTES: u64 = 4 * 1024 * 1024;

pub(crate) fn probe(reader: &mut SourceReader) -> MResult<MediaInfo> {
    let mut major_brand: Option<[u8; 4]> = None;
    let mut moov: Option<Vec<u8>> = None;
    let mut mdat_seen = false;
    let mut moov_after_mdat = false;
    let mut moofs: Vec<BoxHeader> = Vec::new();
    let mut at = 0u64;
    while let Some(b) = boxes::header_at(reader, at)? {
        match &b.kind {
            b"ftyp" => {
                if major_brand.is_none() && b.data_size() >= 4 {
                    let bytes = reader.read_kept(b.data_start(), 4)?;
                    major_brand = Some(fourcc_at(&bytes, 0));
                }
            }
            b"moov" => {
                if moov.is_none() {
                    moov = Some(reader.read_kept(b.data_start(), b.data_size())?);
                    moov_after_mdat = mdat_seen;
                }
            }
            b"mdat" => mdat_seen = true,
            b"moof"
                if moofs.len() < MAX_FRAGMENTS => {
                    moofs.push(b);
                }
            _ => {}
        }
        if b.open_ended {
            break; // size 0 on a source of unknown length
        }
        at = b.end();
        if reader.size.is_some_and(|s| at > s) {
            break; // the last box is cut; keep what was read
        }
    }
    let Some(movie_bytes) = moov else { return fail(Reason::Malformed, "no 'moov' box", 0) };
    let container = match major_brand.as_ref() {
        None | Some(b"qt  ") => ContainerFormat::Mov,
        Some(b"M4A " | b"M4B " | b"M4P ") => ContainerFormat::M4a,
        _ => ContainerFormat::Mp4,
    };
    let mut movie = MovieParser::new(&movie_bytes, container == ContainerFormat::Mov, reader.limits).parse()?;
    if !moofs.is_empty() {
        read_fragments(reader, &mut movie, &moofs)?;
    }

    let mut issues = Vec::new();
    if moov_after_mdat {
        issues.push(LayoutIssue::MoovAtEnd);
    }
    if !moofs.is_empty() || movie.has_mvex {
        issues.push(LayoutIssue::Fragmented);
    }
    let tracks: Vec<TrackInfo> = movie.tracks.iter().map(|t| t.to_info(movie.timescale)).collect();
    if tracks.iter().any(|t| t.encrypted) {
        issues.push(LayoutIssue::Encrypted);
    }
    issues.sort();

    let duration_us = movie
        .duration
        .filter(|&d| d > 0)
        .and_then(|d| scale(d, movie.timescale))
        .or_else(|| movie.fragment_duration.filter(|&d| d > 0).and_then(|d| scale(d, movie.timescale)))
        .or_else(|| tracks.iter().filter_map(|t| t.duration_us).max());
    Ok(MediaInfo {
        container,
        brand: major_brand.map(|b| latin1(&b)),
        duration_us,
        size_bytes: reader.size,
        title: movie.title,
        writing_app: movie.writing_app,
        tracks,
        layout_issues: issues,
    })
}

/// `value` units of 1/`timescale` s in microseconds, or `None` without a timescale.
fn scale(value: i64, timescale: i64) -> Option<i64> {
    if timescale <= 0 || value < 0 { None } else { Some((value as i128 * 1_000_000 / timescale as i128) as i64) }
}

/// The movie: timing, metadata and tracks from `moov`.
#[derive(Default)]
struct Movie {
    timescale: i64,
    duration: Option<i64>,
    fragment_duration: Option<i64>,
    has_mvex: bool,
    title: Option<String>,
    writing_app: Option<String>,
    tracks: Vec<Track>,
    trex: HashMap<i64, (i64, i64)>, // track ID to default sample duration and size
}

/// A track as read so far; fragments may add samples.
struct Track {
    id: i64,
    enabled: bool,
    handler: [u8; 4],
    timescale: i64,
    media_duration: Option<i64>,
    language: Option<String>,
    name: Option<String>,
    format: [u8; 4],
    codec: CodecId,
    encrypted: bool,
    sample_count: Option<i64>,
    sample_bytes: Option<i64>,
    sample_ticks: Option<i64>,
    avg_bitrate: Option<i64>,
    edit_duration: Option<i64>,
    chapter_track: bool,
    edits: Vec<(i64, i64)>, // segment duration (movie timescale), media time
    stts: Option<usize>,    // where the stts payload starts in moov
    stsz: Option<usize>,    // where the stsz payload starts in moov, after version and flags
    width: u32,
    height: u32,
    par_h: i64,
    par_v: i64,
    bit_depth: Option<u32>,
    colour: Option<ColourInfo>,
    mastering: bool,
    max_cll: Option<u32>,
    max_fall: Option<u32>,
    dolby_vision: Option<DolbyVisionConfig>,
    sample_rate: Option<u32>,
    channels: Option<u32>,
    sample_bits: Option<u32>,
}

impl Track {
    fn new(id: i64) -> Track {
        Track {
            id,
            enabled: true,
            handler: [0; 4],
            timescale: 0,
            media_duration: None,
            language: None,
            name: None,
            format: [0; 4],
            codec: CodecId::Unknown,
            encrypted: false,
            sample_count: None,
            sample_bytes: None,
            sample_ticks: None,
            avg_bitrate: None,
            edit_duration: None,
            chapter_track: false,
            edits: Vec::new(),
            stts: None,
            stsz: None,
            width: 0,
            height: 0,
            par_h: 1,
            par_v: 1,
            bit_depth: None,
            colour: None,
            mastering: false,
            max_cll: None,
            max_fall: None,
            dolby_vision: None,
            sample_rate: None,
            channels: None,
            sample_bits: None,
        }
    }

    fn kind(&self) -> TrackType {
        if self.chapter_track {
            return TrackType::Other;
        }
        match &self.handler {
            b"vide" => TrackType::Video,
            b"soun" => TrackType::Audio,
            b"subt" | b"sbtl" | b"text" | b"clcp" => TrackType::Subtitle,
            _ => self.codec.track_type(),
        }
    }

    fn to_info(&self, movie_timescale: i64) -> TrackInfo {
        let ticks = self.media_duration.filter(|&d| d > 0).or(self.sample_ticks);
        // The edit list's presented duration (movie timescale) wins over the media's, which may
        // hold priming or trailing samples the edit list cuts.
        let media_us = ticks.and_then(|t| scale(t, self.timescale));
        let duration_us = self.edit_duration.filter(|&d| d > 0).and_then(|d| scale(d, movie_timescale)).or(media_us);
        // The bit rate is over all the samples stored, so over the media's own duration.
        let bit_rate = match (self.sample_bytes, media_us) {
            (Some(bytes), Some(us)) if us > 0 => Some((bytes as i128 * 8_000_000 / us as i128) as i64),
            _ => self.avg_bitrate.filter(|&b| b > 0),
        };
        let kind = self.kind();
        let colour = match &self.colour {
            Some(c) => Some(ColourInfo {
                mastering_display: self.mastering,
                max_cll: self.max_cll,
                max_fall: self.max_fall,
                ..c.clone()
            }),
            None if self.mastering || self.max_cll.is_some() => Some(ColourInfo {
                primaries: None,
                transfer: None,
                matrix: None,
                full_range: None,
                mastering_display: self.mastering,
                max_cll: self.max_cll,
                max_fall: self.max_fall,
            }),
            None => None,
        };
        let video = (kind == TrackType::Video).then(|| {
            let display_width = if self.par_h > 0 && self.par_v > 0 && self.par_h != self.par_v {
                (self.width as i64 * self.par_h / self.par_v) as u32
            } else {
                self.width
            };
            VideoInfo {
                width: self.width,
                height: self.height,
                display_width,
                display_height: self.height,
                frame_rate: match (self.sample_count, media_us) {
                    (Some(n), Some(us)) if n > 0 && us > 0 => Some(n as f64 * 1_000_000.0 / us as f64),
                    _ => None,
                },
                bit_depth: self.bit_depth,
                colour,
                dolby_vision: self.dolby_vision.clone(),
            }
        });
        let audio = (kind == TrackType::Audio).then(|| AudioInfo {
            sample_rate: self.sample_rate,
            channels: self.channels,
            bit_depth: self.sample_bits.filter(|_| matches!(self.codec, CodecId::Pcm | CodecId::Flac | CodecId::Alac)),
        });
        TrackInfo {
            id: self.id as u64,
            kind,
            codec: if self.chapter_track { CodecId::Unknown } else { self.codec },
            codec_tag: latin1(&self.format),
            language: self.language.clone(),
            name: self.name.clone(),
            is_default: self.enabled,
            is_forced: false,
            duration_us,
            size_bytes: self.sample_bytes,
            bit_rate,
            sample_count: self.sample_count,
            encrypted: self.encrypted,
            video,
            audio,
        }
    }
}

/// §8.2 to §8.8: the boxes inside `moov`.
struct MovieParser<'b> {
    b: &'b [u8],
    quick_time: bool,
    limits: MediaLimits,
    movie: Movie,
    chapter_tracks: HashSet<i64>,
    object_type: Option<u8>,
}

/// H.273 value 2 means "unspecified": reported as not stated.
fn stated(v: u32) -> Option<u32> {
    (v != 2).then_some(v)
}

impl<'b> MovieParser<'b> {
    fn new(b: &'b [u8], quick_time: bool, limits: MediaLimits) -> Self {
        MovieParser { b, quick_time, limits, movie: Movie::default(), chapter_tracks: HashSet::new(), object_type: None }
    }

    fn parse(mut self) -> MResult<Movie> {
        let b = self.b;
        for h in boxes::children(b, 0, b.len()) {
            let (s, e) = h.range();
            match &h.kind {
                b"mvhd" => self.mvhd(s, e)?,
                b"trak" => {
                    if self.movie.tracks.len() >= self.limits.max_tracks {
                        return fail(Reason::LimitExceeded, format!("more than {} tracks", self.limits.max_tracks), h.start);
                    }
                    if let Some(t) = self.trak(s, e)? {
                        self.movie.tracks.push(t);
                    }
                }
                b"mvex" => self.mvex(s, e)?,
                b"udta" => self.udta(s, e)?,
                b"meta" => self.meta(s, e, 2)?,
                _ => {}
            }
        }
        let mut tracks = std::mem::take(&mut self.movie.tracks);
        for t in tracks.iter_mut() {
            self.trim_to_edits(t)?;
        }
        // QuickTime chapter lists: a text track named by another track's 'chap' reference holds
        // chapter titles, not subtitles.
        for t in tracks.iter_mut() {
            if self.chapter_tracks.contains(&t.id) {
                t.chapter_track = true;
            }
        }
        self.movie.tracks = tracks;
        Ok(self.movie)
    }

    fn mvhd(&mut self, s: usize, e: usize) -> MResult<()> {
        let mut c = Cursor::new(self.b, s, e);
        let version = c.u8()?;
        c.skip(3)?;
        if version == 1 {
            c.skip(16)?;
            self.movie.timescale = c.u32()? as i64;
            self.movie.duration = Some(c.u64()? as i64).filter(|&d| d != -1);
        } else {
            c.skip(8)?;
            self.movie.timescale = c.u32()? as i64;
            self.movie.duration = Some(c.u32()?).filter(|&d| d != u32::MAX).map(|d| d as i64);
        }
        Ok(())
    }

    fn mvex(&mut self, from: usize, to: usize) -> MResult<()> {
        self.movie.has_mvex = true;
        for h in boxes::children(self.b, from, to) {
            let (s, e) = h.range();
            let mut c = Cursor::new(self.b, s, e);
            match &h.kind {
                b"mehd" => {
                    let version = c.u8()?;
                    c.skip(3)?;
                    self.movie.fragment_duration = Some(if version == 1 { c.u64()? as i64 } else { c.u32()? as i64 });
                }
                b"trex" => {
                    c.skip(4)?;
                    let id = c.u32()? as i64;
                    c.skip(4)?; // default_sample_description_index
                    let duration = c.u32()? as i64;
                    let size = c.u32()? as i64;
                    self.movie.trex.insert(id, (duration, size));
                }
                _ => {}
            }
        }
        Ok(())
    }

    /// QuickTime user data text (©nam, ©too): 16-bit length, 16-bit language, text.
    fn udta(&mut self, from: usize, to: usize) -> MResult<()> {
        for h in boxes::children(self.b, from, to) {
            self.limits.check_nesting(3, h.start)?;
            let (s, e) = h.range();
            match &h.kind {
                b"\xA9nam" => {
                    if self.movie.title.is_none() {
                        self.movie.title = self.user_text(s, e);
                    }
                }
                b"\xA9too" | b"\xA9swr" => {
                    if self.movie.writing_app.is_none() {
                        self.movie.writing_app = self.user_text(s, e);
                    }
                }
                b"meta" => self.meta(s, e, 3)?,
                _ => {}
            }
        }
        Ok(())
    }

    fn user_text(&self, from: usize, to: usize) -> Option<String> {
        if to - from < 4 {
            return None;
        }
        let length = be(self.b, from, 2) as usize;
        if length == 0 || length > to - from - 4 {
            return None;
        }
        non_blank(utf8(&self.b[from + 4..from + 4 + length]))
    }

    /// `meta` with an `ilst` (in MP4 a full box, in QuickTime not).
    fn meta(&mut self, from: usize, to: usize, depth: u32) -> MResult<()> {
        let b = self.b;
        // A full box in ISO files: its first four octets are version and flags, not a box size.
        let start = if to - from >= 8 && &fourcc_at(b, from + 4) == b"hdlr" { from } else { from + 4 };
        let Some(ilst) = boxes::child(b, start, to, b"ilst") else { return Ok(()) };
        self.limits.check_nesting(depth + 1, ilst.start)?;
        let (is, ie) = ilst.range();
        for item in boxes::children(b, is, ie) {
            self.limits.check_nesting(depth + 3, item.start)?; // the item's 'data'
            let (s, e) = item.range();
            let Some(data) = boxes::child(b, s, e, b"data") else { continue };
            let (ds, de) = data.range();
            if de - ds < 8 {
                continue;
            }
            let text = non_blank(utf8(&b[ds + 8..de]));
            match &item.kind {
                b"\xA9nam" => self.movie.title = text.or(self.movie.title.take()),
                b"\xA9too" => self.movie.writing_app = text.or(self.movie.writing_app.take()),
                _ => {}
            }
        }
        Ok(())
    }

    fn trak(&mut self, from: usize, to: usize) -> MResult<Option<Track>> {
        let b = self.b;
        let Some(tkhd) = boxes::child(b, from, to, b"tkhd") else { return Ok(None) };
        let (s, e) = tkhd.range();
        let mut c = Cursor::new(b, s, e);
        let version = c.u8()?;
        let flags = c.u24()?;
        c.skip(if version == 1 { 16 } else { 8 })?;
        let mut t = Track::new(c.u32()? as i64);
        t.enabled = flags & 0x01 != 0;
        for h in boxes::children(b, from, to) {
            self.limits.check_nesting(3, h.start)?;
            let (s, e) = h.range();
            match &h.kind {
                b"mdia" => self.mdia(&mut t, s, e)?,
                b"edts" => {
                    if let Some(elst) = boxes::child(b, s, e, b"elst") {
                        t.edit_duration = self.elst(&mut t, &elst)?;
                    }
                }
                // §8.3.3 TrackReferenceBox; QuickTime File Format "Chapter Lists" ('chap').
                b"tref" => {
                    if let Some(chap) = boxes::child(b, s, e, b"chap") {
                        let (cs, ce) = chap.range();
                        let mut c = Cursor::new(b, cs, ce);
                        while c.remaining() >= 4 {
                            self.chapter_tracks.insert(c.u32()? as i64);
                        }
                    }
                }
                b"udta" => {
                    if let Some(n) = boxes::child(b, s, e, b"name") {
                        let (ns, ne) = n.range();
                        t.name = non_blank(utf8(&b[ns..ne]));
                    }
                }
                _ => {}
            }
        }
        Ok(Some(t))
    }

    /// The bytes of the first `n` samples of the `stsz` table at `at` (after its version and flags).
    fn sizes(&self, at: usize, fixed: i64, n: i64) -> MResult<i64> {
        if fixed != 0 {
            return Ok(fixed.wrapping_mul(n));
        }
        let mut c = Cursor::new(self.b, at + 8, self.b.len());
        let mut sum = 0i64;
        let mut i = 0i64;
        while i < n && c.remaining() >= 4 {
            sum += c.u32()? as i64;
            i += 1;
        }
        Ok(sum)
    }

    /// §8.6.6: samples that start at or after the end of the last edit are not presented, so they
    /// are not counted. Samples before the first edit stay: they are needed to decode.
    fn trim_to_edits(&self, t: &mut Track) -> MResult<()> {
        let edits: Vec<(i64, i64)> = t.edits.iter().copied().filter(|&(d, m)| m >= 0 && d > 0).collect();
        let (Some(stts_at), Some(stsz_at), Some(count)) = (t.stts, t.stsz, t.sample_count) else { return Ok(()) };
        if edits.is_empty() || self.movie.timescale <= 0 || t.timescale <= 0 {
            return Ok(());
        }
        let movie_ts = self.movie.timescale as i128;
        let end = edits
            .iter()
            .map(|&(duration, media_time)| {
                let exact = media_time as i128 * movie_ts + duration as i128 * t.timescale as i128;
                (exact + movie_ts - 1).div_euclid(movie_ts)
            })
            .max()
            .unwrap_or(0);
        let mut c = Cursor::new(self.b, stts_at + 4, self.b.len());
        let runs = c.u32()? as i64;
        let mut time: i128 = 0;
        let mut presented: i128 = 0;
        let mut run = 0;
        while run < runs && c.remaining() >= 8 && time < end {
            let n = c.u32()? as i128;
            let delta = c.u32()? as i128;
            let in_run = if delta == 0 { if time < end { n } else { 0 } } else { n.min((end - time + delta - 1) / delta) };
            presented += in_run;
            time += n * delta;
            run += 1;
        }
        if presented >= count as i128 {
            return Ok(());
        }
        let presented = presented as i64;
        t.sample_count = Some(presented);
        let fixed = be(self.b, stsz_at, 4) as i64;
        t.sample_bytes = Some(self.sizes(stsz_at, fixed, presented)?);
        Ok(())
    }

    /// §8.6.6 `elst`: the sum of the segment durations of the edits that show media (media_time
    /// not -1), in the movie's timescale; `None` when there are none.
    fn elst(&self, t: &mut Track, h: &BoxHeader) -> MResult<Option<i64>> {
        let (s, e) = h.range();
        let mut c = Cursor::new(self.b, s, e);
        let version = c.u8()?;
        c.skip(3)?;
        let count = c.u32()?;
        let mut total = 0i64;
        let mut edits = Vec::new();
        let mut i = 0;
        while i < count && c.remaining() >= (if version == 1 { 20 } else { 12 }) {
            let duration = if version == 1 { c.u64()? as i64 } else { c.u32()? as i64 };
            let media_time = if version == 1 { c.u64()? as i64 } else { c.u32()? as i32 as i64 };
            c.skip(4)?;
            if media_time != -1 && duration > 0 {
                total = total.wrapping_add(duration);
            }
            edits.push((duration, media_time));
            i += 1;
        }
        t.edits = edits;
        Ok((total > 0).then_some(total))
    }

    fn mdia(&mut self, t: &mut Track, from: usize, to: usize) -> MResult<()> {
        let b = self.b;
        let mut elng: Option<String> = None;
        for h in boxes::children(b, from, to) {
            self.limits.check_nesting(4, h.start)?;
            let (s, e) = h.range();
            let mut c = Cursor::new(b, s, e);
            match &h.kind {
                b"mdhd" => {
                    let version = c.u8()?;
                    c.skip(3)?;
                    if version == 1 {
                        c.skip(16)?;
                        t.timescale = c.u32()? as i64;
                        t.media_duration = Some(c.u64()? as i64).filter(|&d| d != -1);
                    } else {
                        c.skip(8)?;
                        t.timescale = c.u32()? as i64;
                        t.media_duration = Some(c.u32()?).filter(|&d| d != u32::MAX).map(|d| d as i64);
                    }
                    t.language = language(c.u16()?);
                }
                b"hdlr" => {
                    c.skip(8)?;
                    t.handler = c.fourcc()?;
                }
                b"elng" => {
                    c.skip(4)?;
                    let text: String = b[c.at..e].iter().map(|&x| if x < 0x80 { x as char } else { '\u{FFFD}' }).collect();
                    elng = non_blank(text);
                }
                b"minf" => {
                    if let Some(stbl) = boxes::child(b, s, e, b"stbl") {
                        self.limits.check_nesting(5, stbl.start)?;
                        let (ss, se) = stbl.range();
                        self.stbl(t, ss, se)?;
                    }
                }
                _ => {}
            }
        }
        if let Some(l) = elng.filter(|l| l != "und") {
            t.language = Some(l);
        }
        Ok(())
    }

    fn stbl(&mut self, t: &mut Track, from: usize, to: usize) -> MResult<()> {
        let b = self.b;
        for h in boxes::children(b, from, to) {
            self.limits.check_nesting(6, h.start)?;
            let (s, e) = h.range();
            let mut c = Cursor::new(b, s, e);
            match &h.kind {
                b"stsd" => {
                    c.skip(4)?;
                    if c.u32()? > 0
                        && let Some(entry) = boxes::header_in(b, c.at, e, 0)
                    {
                        self.limits.check_nesting(7, entry.start)?;
                        self.sample_entry(t, &entry)?;
                    }
                }
                b"stts" => {
                    t.stts = Some(s);
                    c.skip(4)?;
                    let count = c.u32()?;
                    let mut ticks = 0i64;
                    let mut samples = 0i64;
                    let mut i = 0;
                    while i < count && c.remaining() >= 8 {
                        let n = c.u32()? as i64;
                        ticks = ticks.wrapping_add(n.wrapping_mul(c.u32()? as i64));
                        samples += n;
                        i += 1;
                    }
                    self.limits.check_samples(samples as u64, h.start)?;
                    t.sample_ticks = Some(ticks);
                    if t.sample_count.is_none() {
                        t.sample_count = Some(samples);
                    }
                }
                b"stsz" => {
                    c.skip(4)?;
                    let fixed = c.u32()? as i64;
                    let count = c.u32()? as i64;
                    self.limits.check_samples(count as u64, h.start)?;
                    t.sample_count = Some(count);
                    t.stsz = Some(s + 4);
                    t.sample_bytes = Some(self.sizes(s + 4, fixed, count)?);
                }
                b"stz2" => {
                    c.skip(7)?;
                    let field_size = c.u8()?;
                    let count = c.u32()? as i64;
                    self.limits.check_samples(count as u64, h.start)?;
                    t.sample_count = Some(count);
                    let mut sum = 0i64;
                    let mut i = 0i64;
                    while i < count {
                        let v = match field_size {
                            4 => {
                                if c.remaining() < 1 {
                                    break;
                                }
                                let byte = b[c.at];
                                let nibble = if i % 2 == 0 {
                                    byte >> 4
                                } else {
                                    c.at += 1;
                                    byte & 0x0F
                                };
                                nibble as i64
                            }
                            8 => {
                                if c.remaining() < 1 {
                                    break;
                                }
                                c.u8()? as i64
                            }
                            16 => {
                                if c.remaining() < 2 {
                                    break;
                                }
                                c.u16()? as i64
                            }
                            _ => break,
                        };
                        sum += v;
                        i += 1;
                    }
                    t.sample_bytes = Some(sum);
                }
                _ => {}
            }
        }
        Ok(())
    }

    fn sample_entry(&mut self, t: &mut Track, entry: &BoxHeader) -> MResult<()> {
        let b = self.b;
        let (s, e) = entry.range();
        t.format = entry.kind;
        let mut format = entry.kind;
        self.object_type = None;
        match &t.handler {
            b"vide" => self.visual(t, s, e)?,
            b"soun" => self.audio(t, s, e)?,
            _ => {}
        }
        if &format == b"encv" || &format == b"enca" {
            t.encrypted = true;
            let children_from = (s + if &t.handler == b"vide" { 78 } else { 28 }).min(e);
            if let Some(sinf) = boxes::child(b, children_from, e, b"sinf") {
                let (ss, se) = sinf.range();
                if let Some(frma) = boxes::child(b, ss, se, b"frma") {
                    let (fs, fe) = frma.range();
                    if fe - fs >= 4 {
                        format = fourcc_at(b, fs);
                    }
                }
            }
            t.format = format;
        }
        if t.codec == CodecId::Unknown || format != entry.kind {
            t.codec = codecs::mp4(&format, self.object_type);
        }
        Ok(())
    }

    /// §8.5.2.2 VisualSampleEntry: 8 octets of SampleEntry, then 70 of visual fields, then boxes.
    fn visual(&mut self, t: &mut Track, from: usize, to: usize) -> MResult<()> {
        let b = self.b;
        if to - from < 78 {
            return Ok(());
        }
        let mut avc_config: Option<&[u8]> = None;
        let mut hevc_config: Option<&[u8]> = None;
        t.width = be(b, from + 24, 2) as u32;
        t.height = be(b, from + 26, 2) as u32;
        self.object_type = None;
        for h in boxes::children(b, from + 78, to) {
            self.limits.check_nesting(8, h.start)?;
            let (s, e) = h.range();
            let payload = &b[s..e];
            match &h.kind {
                b"avcC" => {
                    avc_config = Some(payload);
                    t.bit_depth = codecs::avc_bit_depth(Some(payload));
                }
                b"hvcC" => {
                    hevc_config = Some(payload);
                    t.bit_depth = codecs::hevc_bit_depth(Some(payload));
                }
                b"av1C" => t.bit_depth = codecs::av1_bit_depth(Some(payload)),
                b"vpcC" => {
                    if let Some(vp) = codecs::vpcc(payload) {
                        t.bit_depth = Some(vp.bit_depth);
                        if t.colour.is_none() {
                            t.colour = Some(ColourInfo {
                                primaries: stated(vp.primaries),
                                transfer: stated(vp.transfer),
                                matrix: stated(vp.matrix),
                                full_range: Some(vp.full_range),
                                mastering_display: false,
                                max_cll: None,
                                max_fall: None,
                            });
                        }
                    }
                }
                b"colr" => colr(t, payload),
                b"pasp" => {
                    if e - s >= 8 {
                        t.par_h = be(b, s, 4) as i64;
                        t.par_v = be(b, s + 4, 4) as i64;
                    }
                }
                b"mdcv" => t.mastering = true,
                b"clli" => {
                    if e - s >= 4 {
                        t.max_cll = Some(be(b, s, 2) as u32);
                        t.max_fall = Some(be(b, s + 2, 2) as u32);
                    }
                }
                b"dvcC" | b"dvvC" | b"dvwC" => t.dolby_vision = codecs::dolby_vision(Some(payload)),
                b"esds" => self.object_type = esds_object_type(b, s, e),
                b"btrt"
                    if e - s >= 12 => {
                        t.avg_bitrate = Some(be(b, s + 8, 4) as i64);
                    }
                _ => {}
            }
        }
        // The colour and bit depth the SPS states, where the sample entry leaves them out.
        let sps = parameter_sets::avc(avc_config).or_else(|| parameter_sets::hevc(hevc_config));
        if let Some(sps) = sps {
            t.colour = parameter_sets::merge(t.colour.take(), Some(&sps));
            if sps.bit_depth.is_some() {
                t.bit_depth = sps.bit_depth;
            }
        }
        t.codec = codecs::mp4(&t.format, self.object_type);
        Ok(())
    }

    /// AudioSampleEntry (§8.5.2.2) and QuickTime's sound sample descriptions: 28 octets; QuickTime
    /// version 1 adds 16 octets, version 2 adds 36 (with the real rate and channel count).
    fn audio(&mut self, t: &mut Track, from: usize, to: usize) -> MResult<()> {
        let b = self.b;
        if to - from < 28 {
            return Ok(());
        }
        let version = be(b, from + 8, 2);
        t.channels = Some(be(b, from + 16, 2) as u32);
        t.sample_bits = Some(be(b, from + 18, 2) as u32);
        t.sample_rate = Some((be(b, from + 24, 4) >> 16) as u32);
        let mut children = from + 28;
        if self.quick_time && version == 1 {
            children += 16;
        } else if self.quick_time && version == 2 && to - from >= 64 {
            let rate = f64::from_bits(be(b, from + 32, 8));
            if rate > 0.0 && rate.is_finite() {
                t.sample_rate = Some(rate as u32);
            }
            t.channels = Some(be(b, from + 40, 4) as u32);
            t.sample_bits = Some(be(b, from + 48, 4) as u32);
            children += 36;
        }
        self.object_type = None;
        self.audio_children(t, children.min(to), to, 0)?;
        t.codec = codecs::mp4(&t.format, self.object_type);
        match t.codec {
            CodecId::Opus => t.sample_rate = Some(48_000), // RFC 7845 §5.1: Opus decodes at 48 kHz
            // QuickTime "Sound Sample Description": these formats name their sample size.
            CodecId::Pcm => {
                if let Some(bits) = pcm_bits(&t.format) {
                    t.sample_bits = Some(bits);
                }
            }
            _ => {}
        }
        Ok(())
    }

    fn audio_children(&mut self, t: &mut Track, from: usize, to: usize, depth: u32) -> MResult<()> {
        let b = self.b;
        for h in boxes::children(b, from, to) {
            self.limits.check_nesting(8 + depth, h.start)?;
            let (s, e) = h.range();
            match &h.kind {
                b"esds" => self.object_type = esds_object_type(b, s, e),
                // QuickTime: the codec's own atoms sit inside 'wave'.
                b"wave" => {
                    if depth < 2 {
                        self.audio_children(t, s, e, depth + 1)?;
                    }
                }
                b"dac3" => {
                    if e - s >= 3 {
                        dac3(t, b, s);
                    }
                }
                b"dec3" => {
                    if e - s >= 5 {
                        dec3(t, b, s, e);
                    }
                }
                b"dOps" => {
                    if e - s >= 2 {
                        t.channels = Some(b[s + 1] as u32);
                    }
                }
                b"dfLa" => dfla(t, b, s, e),
                b"srat" => {
                    if e - s >= 8 {
                        t.sample_rate = Some(be(b, s + 4, 4) as u32);
                    }
                }
                b"btrt"
                    if e - s >= 12 => {
                        t.avg_bitrate = Some(be(b, s + 8, 4) as i64);
                    }
                _ => {}
            }
        }
        Ok(())
    }
}

/// §12.1.5 `colr`: 'nclx' (ISO, with the full-range bit) or 'nclc' (QuickTime, without).
fn colr(t: &mut Track, p: &[u8]) {
    if p.len() < 10 {
        return;
    }
    let kind = fourcc_at(p, 0);
    if &kind != b"nclx" && &kind != b"nclc" {
        return;
    }
    let full = (&kind == b"nclx" && p.len() >= 11).then(|| p[10] & 0x80 != 0);
    t.colour = Some(ColourInfo {
        primaries: stated(be(p, 4, 2) as u32),
        transfer: stated(be(p, 6, 2) as u32),
        matrix: stated(be(p, 8, 2) as u32),
        full_range: full,
        mastering_display: false,
        max_cll: None,
        max_fall: None,
    });
}

/// §8.4.2.3: three 5-bit letters, each the letter's code minus 0x60; QuickTime values under
/// 0x400 are Macintosh codes (0 is English).
fn language(packed: u16) -> Option<String> {
    if packed == 0x7FFF {
        return None;
    }
    if packed < 0x400 {
        return (packed == 0).then(|| "eng".to_string());
    }
    let letter = |shift: u16| (((packed >> shift) & 0x1F) as u8 + 0x60) as char;
    let text: String = [letter(10), letter(5), letter(0)].iter().collect();
    (text != "und" && text.chars().all(|c| c.is_ascii_lowercase())).then_some(text)
}

/// QuickTime uncompressed sound formats whose name gives the bits per sample.
fn pcm_bits(format: &[u8; 4]) -> Option<u32> {
    match format {
        b"in24" => Some(24),
        b"in32" | b"fl32" => Some(32),
        b"fl64" => Some(64),
        _ => None,
    }
}

/// ATSC A/52 Table 5.8: full-bandwidth channels per acmod.
const ACMOD_CHANNELS: [u32; 8] = [2, 1, 2, 3, 3, 4, 4, 5];
/// ETSI TS 102 366 Table F.6.1, chan_loc bits from the most significant: channels each location adds.
const CHAN_LOC_CHANNELS: [u32; 9] = [2, 2, 1, 1, 2, 2, 2, 1, 1];
/// ATSC A/52 Table 5.6: fscod to sample rate (3 is reserved).
const SAMPLE_RATES: [Option<u32>; 4] = [Some(48_000), Some(44_100), Some(32_000), None];

/// ETSI TS 102 366 F.4: fscod(2) bsid(5) bsmod(3) acmod(3) lfeon(1) bit_rate_code(5).
fn dac3(t: &mut Track, b: &[u8], from: usize) {
    let bits = be(b, from, 3) as u32;
    let acmod = ((bits >> 11) & 0x07) as usize;
    let lfe = (bits >> 10) & 0x01;
    t.channels = Some(ACMOD_CHANNELS[acmod] + lfe);
    if let Some(rate) = SAMPLE_RATES[((bits >> 22) & 0x03) as usize] {
        t.sample_rate = Some(rate);
    }
}

/// ETSI TS 102 366 F.6: data_rate(13) num_ind_sub(3), then per independent substream fscod(2)
/// bsid(5) reserved(1) asvc(1) bsmod(3) acmod(3) lfeon(1) reserved(3) num_dep_sub(4) and chan_loc(9).
/// Channels of the first substream plus those its dependent substreams add (Table F.6.1).
fn dec3(t: &mut Track, b: &[u8], from: usize, to: usize) {
    let mut c = BitCursor { b, bit: from as u64 * 8, to };
    c.bits(13);
    c.bits(3);
    let fscod = c.bits(2);
    c.bits(5 + 1 + 1 + 3);
    let acmod = c.bits(3) as usize;
    let lfe = c.bits(1);
    c.bits(3);
    let dependents = c.bits(4);
    let mut extra = 0;
    if dependents > 0 {
        let loc = c.bits(9);
        for (bit, channels) in CHAN_LOC_CHANNELS.iter().enumerate() {
            if loc & (1 << (8 - bit)) != 0 {
                extra += channels;
            }
        }
    }
    t.channels = Some(ACMOD_CHANNELS[acmod] + lfe + extra);
    if let Some(rate) = SAMPLE_RATES[fscod as usize] {
        t.sample_rate = Some(rate);
    }
}

/// dfLa: a full box, then FLAC metadata blocks; STREAMINFO (RFC 9639 §8.2) gives rate, channels, bits.
fn dfla(t: &mut Track, b: &[u8], from: usize, to: usize) {
    let at = from + 4;
    if to < at || to - at < 4 + 18 {
        return;
    }
    if b[at] & 0x7F != 0 {
        return; // the first block must be STREAMINFO
    }
    let mut c = BitCursor { b, bit: (at + 4 + 10) as u64 * 8, to };
    t.sample_rate = Some(c.bits(20));
    t.channels = Some(c.bits(3) + 1);
    t.sample_bits = Some(c.bits(5) + 1);
}

/// The object type indication in `esds`: a full box holding an ES descriptor (tag 3) with a
/// decoder config descriptor (tag 4) whose first octet is the object type indication. Descriptor
/// sizes are 1 to 4 octets of 7 bits each (observed bytes; ISO/IEC 14496-1 is not free).
fn esds_object_type(b: &[u8], from: usize, to: usize) -> Option<u8> {
    let mut at = from + 4;
    let descriptor = |at: &mut usize| -> Option<u8> {
        if *at >= to {
            return None;
        }
        let tag = b[*at];
        *at += 1;
        for _ in 0..4 {
            if *at >= to {
                return None;
            }
            let byte = b[*at];
            *at += 1;
            if byte & 0x80 == 0 {
                break;
            }
        }
        Some(tag)
    };
    if descriptor(&mut at)? != 0x03 {
        return None;
    }
    if to < at + 3 {
        return None;
    }
    at += 2; // ES_ID
    let flags = b[at];
    at += 1;
    if flags & 0x80 != 0 {
        at += 2; // dependsOn_ES_ID
    }
    if flags & 0x40 != 0 {
        if at >= to {
            return None;
        }
        at += 1 + b[at] as usize; // URL
    }
    if flags & 0x20 != 0 {
        at += 2; // OCR_ES_Id
    }
    let tag = descriptor(&mut at)?;
    if tag != 0x04 || at >= to {
        return None;
    }
    Some(b[at])
}

/// Reads bits most significant first; reads past `to` give zeros.
struct BitCursor<'b> {
    b: &'b [u8],
    bit: u64,
    to: usize,
}

impl BitCursor<'_> {
    fn bits(&mut self, n: u32) -> u32 {
        let mut value = 0u32;
        for _ in 0..n {
            let byte = (self.bit >> 3) as usize;
            let v = if byte < self.to && byte < self.b.len() { (self.b[byte] >> (7 - (self.bit & 7))) & 1 } else { 0 };
            value = (value << 1) | v as u32;
            self.bit += 1;
        }
        value
    }
}

/// ISO BMFF fragments (§8.8): sample counts, durations and sizes added from each `moof`.
fn read_fragments(reader: &mut SourceReader, movie: &mut Movie, moofs: &[BoxHeader]) -> MResult<()> {
    let mut counts: HashMap<i64, i64> = HashMap::new();
    let mut ticks: HashMap<i64, i64> = HashMap::new();
    let mut bytes: HashMap<i64, i64> = HashMap::new();
    for moof in moofs {
        if moof.data_size() > MAX_MOOF_BYTES {
            continue;
        }
        let m = reader.read_fully(moof.data_start(), moof.data_size())?; // dropped before the next
        let base = moof.data_start();
        for traf in boxes::children(&m, 0, m.len()) {
            reader.limits.check_nesting(2, base + traf.start)?;
            if &traf.kind == b"traf" {
                let (s, e) = traf.range();
                read_traf(&m, s, e, base, &reader.limits, &movie.trex, &mut counts, &mut ticks, &mut bytes)?;
            }
        }
    }
    // As media-core's map by track ID: when two tracks share an ID, the last one takes the samples.
    let mut by_id: HashMap<i64, usize> = HashMap::new();
    for (i, t) in movie.tracks.iter().enumerate() {
        by_id.insert(t.id, i);
    }
    for (i, track) in movie.tracks.iter_mut().enumerate() {
        if by_id.get(&track.id) != Some(&i) {
            continue;
        }
        let Some(&n) = counts.get(&track.id) else { continue };
        reader.limits.check_samples((track.sample_count.unwrap_or(0) + n) as u64, 0)?;
        track.sample_count = Some(track.sample_count.unwrap_or(0) + n);
        track.sample_bytes = Some(track.sample_bytes.unwrap_or(0) + bytes.get(&track.id).copied().unwrap_or(0));
        let d = ticks.get(&track.id).copied().unwrap_or(0);
        if track.media_duration.is_none_or(|m| m == 0) {
            track.sample_ticks = Some(track.sample_ticks.unwrap_or(0) + d);
        }
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn read_traf(
    m: &[u8],
    from: usize,
    to: usize,
    base: u64,
    limits: &MediaLimits,
    trex: &HashMap<i64, (i64, i64)>,
    counts: &mut HashMap<i64, i64>,
    ticks: &mut HashMap<i64, i64>,
    bytes: &mut HashMap<i64, i64>,
) -> MResult<()> {
    let mut id = -1i64;
    let mut default_duration = 0i64;
    let mut default_size = 0i64;
    for h in boxes::children(m, from, to) {
        limits.check_nesting(3, base + h.start)?;
        let (s, e) = h.range();
        let mut c = Cursor::new(m, s, e);
        match &h.kind {
            b"tfhd" => {
                c.skip(1)?;
                let flags = c.u24()?;
                id = c.u32()? as i64;
                let (d, z) = trex.get(&id).copied().unwrap_or((0, 0));
                default_duration = d;
                default_size = z;
                if flags & 0x01 != 0 {
                    c.skip(8)?;
                }
                if flags & 0x02 != 0 {
                    c.skip(4)?;
                }
                if flags & 0x08 != 0 {
                    default_duration = c.u32()? as i64;
                }
                if flags & 0x10 != 0 {
                    default_size = c.u32()? as i64;
                }
            }
            b"trun" if id >= 0 => {
                c.skip(1)?;
                let flags = c.u24()?;
                let n = c.u32()? as i64;
                // Before the loop over them.
                limits.check_samples((counts.get(&id).copied().unwrap_or(0) + n) as u64, base + h.start)?;
                if flags & 0x01 != 0 {
                    c.skip(4)?;
                }
                if flags & 0x04 != 0 {
                    c.skip(4)?;
                }
                let per_sample = (flags & 0xF00).count_ones() as usize * 4;
                let (mut d, mut z, mut i) = (0i64, 0i64, 0i64);
                if per_sample == 0 {
                    // Every sample takes the defaults: the same sums without a loop per sample.
                    d = n.wrapping_mul(default_duration);
                    z = n.wrapping_mul(default_size);
                    i = n;
                } else {
                    while i < n {
                        if c.remaining() < per_sample {
                            break;
                        }
                        d += if flags & 0x100 != 0 { c.u32()? as i64 } else { default_duration };
                        z += if flags & 0x200 != 0 { c.u32()? as i64 } else { default_size };
                        if flags & 0x400 != 0 {
                            c.skip(4)?;
                        }
                        if flags & 0x800 != 0 {
                            c.skip(4)?;
                        }
                        i += 1;
                    }
                }
                *counts.entry(id).or_insert(0) += i;
                *ticks.entry(id).or_insert(0) += d;
                *bytes.entry(id).or_insert(0) += z;
            }
            _ => {}
        }
    }
    Ok(())
}
