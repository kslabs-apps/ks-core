// spec: ISO/IEC 14496-12 (ISO base media file format, freely available edition) §4.2 (boxes),
// §8.3.2 `tkhd`, §8.4.2 `mdhd` (§8.4.2.3 packed ISO 639-2/T language), §8.4.3 `hdlr`, §8.5.2
// `stsd` and the sample entries (§12.1.3 VisualSampleEntry, §12.2.3 AudioSampleEntry), §8.6.1.2
// `stts`, §8.6.1.3 `ctts` (versions 0 and 1), §8.6.2 `stss`, §8.6.6 `elst`, §8.7.3 `stsz`/`stz2`,
// §8.7.4 `stsc`, §8.7.5 `stco`/`co64`, §8.8.3 `trex`, §8.8.7 `tfhd`, §8.8.8 `trun`, §8.8.12
// `tfdt`, §8.8.3.1 sample flags (`sample_is_non_sync_sample`); Apple QuickTime File Format
// Specification ("Sound sample description" versions 1 and 2, Macintosh language code 0, user
// data `name`); Encapsulation of Opus in ISO Base Media File Format v0.6.8 §4.3.2 (`dOps`) with
// RFC 7845 §5.1 (OpusHead); Encapsulation of FLAC in ISO Base Media File Format v0.0.4 §3.3.2
// (`dfLa`); ETSI TS 102 366 Annex F (`dac3`, `dec3`); AV1 Codec ISO Media File Format Binding
// v1.2.0 §2.3 (`av1C`); VP Codec ISO Media File Format Binding v1.0 §2.2 (`vpcC`); MP4
// Registration Authority (sample entry codes, object type indications). The `esds` descriptor
// nesting (ES_Descriptor tag 3, DecoderConfigDescriptor tag 4, DecoderSpecificInfo tag 5) is
// read as SOURCES-mp4.md describes.

//! Reads the packets of an MP4, MOV or M4A file: progressive (`moov` before or after `mdat`) and
//! fragmented (`moof`/`traf`/`trun`), in file order, with times in each track's `mdhd` timescale.
//!
//! Times are presentation times as the first edit places them: video and other tracks are
//! shifted by the leading empty edits minus the edit's `media_time` (so B-frame files read with pts
//! from 0); audio keeps its pts as stored and reports the `media_time` as
//! [`DemuxTrack::priming_samples`]. No sample is dropped, and edits after the first are ignored.

use std::collections::VecDeque;

use super::boxes::{BoxHeader, child, children, header_at};
use super::demux::{CodecConfig, DemuxTrack, Demuxer, Packet, VideoColour, pixel_aspect};
use super::error::{MResult, MediaError, MediaLimits, Reason, fail};
use super::model::{CodecId, ContainerFormat, TrackType};
use super::source::{ByteSource, Cursor, SourceReader, latin1, non_blank, utf8};

/// The most samples one track's tables may declare (or one fragment may hold, see below).
/// The most samples one `moof` may describe; they are held in memory until they are read.
const MAX_FRAGMENT_SAMPLES: usize = 4_000_000;

/// The top-level boxes that may open a file (§4.3, QuickTime "Atoms"); anything else is not MP4.
const FIRST_BOXES: [&[u8; 4]; 12] =
    [b"ftyp", b"styp", b"moov", b"mdat", b"free", b"skip", b"wide", b"pdin", b"sidx", b"moof", b"uuid", b"meta"];

/// Where one sample is and how it is timed.
#[derive(Debug, Clone, Copy)]
struct SampleRef {
    offset: u64,
    size: u32,
    dts: i64,
    /// Composition offset: pts = dts + this.
    cto: i64,
    duration: u32,
    sync: bool,
}

/// A progressive track's sample tables (§8.6, §8.7).
#[derive(Debug, Default)]
struct Tables {
    stts: Vec<(u32, u32)>,
    ctts: Vec<(u32, i64)>,
    stss: Option<Vec<u32>>,
    /// (first_chunk, samples_per_chunk).
    stsc: Vec<(u32, u32)>,
    constant_size: u32,
    sizes: Vec<u32>,
    sample_count: u32,
    chunk_offsets: Vec<u64>,
}

impl Tables {
    fn size_of(&self, sample: u32) -> u32 {
        if self.sizes.is_empty() { self.constant_size } else { self.sizes.get(sample as usize).copied().unwrap_or(0) }
    }
}

/// Walks a progressive track's tables one sample at a time (decode order).
#[derive(Debug, Default)]
struct TableCursor {
    t: Tables,
    sample: u32,
    chunk: usize,
    started: bool,
    left_in_chunk: u32,
    stsc_index: usize,
    offset: u64,
    stts_index: usize,
    stts_left: u32,
    last_delta: u32,
    ctts_index: usize,
    ctts_left: u32,
    ctts_value: i64,
    stss_index: usize,
    dts: i64,
}

impl TableCursor {
    fn next(&mut self) -> MResult<Option<SampleRef>> {
        if self.sample >= self.t.sample_count {
            return Ok(None);
        }
        if self.t.stsc.is_empty() {
            return fail(Reason::Malformed, "samples without a sample-to-chunk table", 0);
        }
        while self.left_in_chunk == 0 {
            if self.started {
                self.chunk += 1;
            }
            self.started = true;
            let Some(&offset) = self.t.chunk_offsets.get(self.chunk) else {
                return fail(Reason::Malformed, "chunk offset table ends before the samples", 0);
            };
            while self.stsc_index + 1 < self.t.stsc.len() && self.t.stsc[self.stsc_index + 1].0 as u64 <= self.chunk as u64 + 1 {
                self.stsc_index += 1;
            }
            self.left_in_chunk = self.t.stsc[self.stsc_index].1;
            self.offset = offset;
        }
        let size = self.t.size_of(self.sample);
        let delta = loop {
            if self.stts_left > 0 {
                self.stts_left -= 1;
                break self.last_delta;
            }
            match self.t.stts.get(self.stts_index) {
                Some(&(count, delta)) => {
                    self.stts_index += 1;
                    self.stts_left = count;
                    self.last_delta = delta;
                }
                // Past the table: keep the last delta.
                None => break self.last_delta,
            }
        };
        let cto = loop {
            if self.ctts_left > 0 {
                self.ctts_left -= 1;
                break self.ctts_value;
            }
            match self.t.ctts.get(self.ctts_index) {
                Some(&(count, value)) => {
                    self.ctts_index += 1;
                    self.ctts_left = count;
                    self.ctts_value = value;
                }
                None => break 0,
            }
        };
        let number = self.sample + 1;
        let sync = match &self.t.stss {
            None => true,
            Some(list) => {
                while self.stss_index < list.len() && list[self.stss_index] < number {
                    self.stss_index += 1;
                }
                list.get(self.stss_index) == Some(&number)
            }
        };
        let sample = SampleRef { offset: self.offset, size, dts: self.dts, cto, duration: delta, sync };
        self.offset = self.offset.saturating_add(size as u64);
        self.dts = self.dts.saturating_add(delta as i64);
        self.sample += 1;
        self.left_in_chunk -= 1;
        Ok(Some(sample))
    }
}

/// `trex` defaults (§8.8.3).
#[derive(Debug, Clone, Copy, Default)]
struct Trex {
    duration: u32,
    size: u32,
    flags: u32,
}

struct TrackState {
    id: u32,
    tables: TableCursor,
    trex: Trex,
    queue: VecDeque<SampleRef>,
    pending: Option<SampleRef>,
    /// The decode time after the last sample seen (where the next fragment continues without `tfdt`).
    next_dts: i64,
    /// Added to every dts and pts: the edit list's start, see [`edit_shift`].
    shift: i64,
}

/// An MP4/MOV/M4A demuxer.
pub(crate) struct Mp4Demuxer {
    reader: SourceReader<'static>,
    tracks: Vec<DemuxTrack>,
    states: Vec<TrackState>,
    container: ContainerFormat,
    /// The next top-level box to look at for `moof`.
    scan_pos: u64,
    scan_done: bool,
}

impl Mp4Demuxer {
    /// Opens `source`: walks the top-level boxes to `moov`, reads its tracks and sample tables.
    pub(crate) fn open(source: Box<dyn ByteSource>, limits: MediaLimits) -> MResult<Self> {
        let mut reader = SourceReader::new(source, limits);
        let mut container = ContainerFormat::Mp4;
        let mut position = 0u64;
        let mut moov: Option<(BoxHeader, Vec<u8>)> = None;
        let mut first = true;
        while let Some(h) = header_at(&mut reader, position).map_err(|e| e.in_container(container))? {
            if first {
                first = false;
                if !FIRST_BOXES.contains(&&h.kind) {
                    return Err(MediaError::new(Reason::UnknownFormat, "not an MP4 file", Some(0)));
                }
            }
            match &h.kind {
                b"ftyp" => {
                    let bytes = reader.read_fully(h.data_start(), h.data_size().min(64))?;
                    if bytes.len() >= 4 {
                        container = match &bytes[0..4] {
                            b"qt  " => ContainerFormat::Mov,
                            b"M4A " | b"M4B " => ContainerFormat::M4a,
                            _ => ContainerFormat::Mp4,
                        };
                    }
                }
                b"moov" => {
                    if h.open_ended {
                        return Err(MediaError::new(Reason::Malformed, "moov box without a size", Some(h.start))
                            .in_container(container));
                    }
                    let bytes = reader.read_kept(h.data_start(), h.data_size()).map_err(|e| e.in_container(container))?;
                    moov = Some((h, bytes));
                    break;
                }
                _ => {}
            }
            if h.open_ended {
                break;
            }
            position = h.end();
        }
        let Some((_, moov)) = moov else {
            let reason = if first { Reason::UnknownFormat } else { Reason::Malformed };
            return Err(MediaError::new(reason, "no moov box", None).in_container(container));
        };
        let (tracks, states, fragmented) = parse_moov(&moov, &reader.limits).map_err(|e| e.in_container(container))?;
        Ok(Mp4Demuxer { reader, tracks, states, container, scan_pos: 0, scan_done: !fragmented })
    }

    /// Fills every track's next sample; true when one is waiting.
    fn fill(&mut self) -> MResult<bool> {
        let mut any = false;
        for s in &mut self.states {
            if s.pending.is_none() {
                s.pending = match s.tables.next()? {
                    Some(sample) => {
                        s.next_dts = sample.dts.saturating_add(sample.duration as i64);
                        Some(sample)
                    }
                    None => s.queue.pop_front(),
                };
            }
            any |= s.pending.is_some();
        }
        Ok(any)
    }

    /// Reads top-level boxes until the next `moof`, and queues its samples. False at the end.
    fn next_fragment(&mut self) -> MResult<bool> {
        while !self.scan_done {
            let Some(h) = header_at(&mut self.reader, self.scan_pos)? else {
                self.scan_done = true;
                break;
            };
            if h.open_ended {
                self.scan_done = true;
            } else {
                self.scan_pos = h.end();
            }
            if &h.kind == b"moof" {
                if h.open_ended {
                    return fail(Reason::Malformed, "moof box without a size", h.start);
                }
                let bytes = self.reader.read_fully(h.data_start(), h.data_size())?;
                self.parse_moof(&bytes, h.start)?;
                return Ok(true);
            }
        }
        Ok(false)
    }

    /// §8.8.4-§8.8.12: queues the samples of one movie fragment. `bytes` is the box's payload;
    /// `moof_start` is the file position of the box's first byte.
    fn parse_moof(&mut self, bytes: &[u8], moof_start: u64) -> MResult<()> {
        let mut total = 0usize;
        // Where the previous track fragment's data ended (the default base of the next one).
        let mut previous_end: Option<u64> = None;
        for traf in children(bytes, 0, bytes.len()).filter(|b| &b.kind == b"traf") {
            let tb = sub(bytes, &traf);
            let Some(tfhd) = child(tb, 0, tb.len(), b"tfhd") else { continue };
            let mut c = Cursor::new(tb, tfhd.range().0, tfhd.range().1);
            let flags = c.u32()? & 0x00FF_FFFF;
            let track_id = c.u32()?;
            let Some(index) = self.states.iter().position(|s| s.id == track_id) else { continue };
            let base_offset = if flags & 0x01 != 0 { Some(c.u64()?) } else { None };
            if flags & 0x02 != 0 {
                c.u32()?; // sample_description_index
            }
            let trex = self.states[index].trex;
            let default_duration = if flags & 0x08 != 0 { c.u32()? } else { trex.duration };
            let default_size = if flags & 0x10 != 0 { c.u32()? } else { trex.size };
            let default_flags = if flags & 0x20 != 0 { c.u32()? } else { trex.flags };
            let base = match base_offset {
                Some(b) => b,
                None if flags & 0x02_0000 != 0 => moof_start,
                None => previous_end.unwrap_or(moof_start),
            };
            if let Some(tfdt) = child(tb, 0, tb.len(), b"tfdt") {
                let mut c = Cursor::new(tb, tfdt.range().0, tfdt.range().1);
                let version = c.u8()?;
                c.skip(3)?;
                let time = if version == 1 { c.u64()? } else { c.u32()? as u64 };
                self.states[index].next_dts = i64::try_from(time).unwrap_or(i64::MAX);
            }
            let mut data_end = base;
            for trun in children(tb, 0, tb.len()).filter(|b| &b.kind == b"trun") {
                let mut c = Cursor::new(tb, trun.range().0, trun.range().1);
                let version = c.u8()?;
                let tr_flags = c.u24()?;
                let count = c.u32()? as usize;
                let mut position = data_end;
                if tr_flags & 0x01 != 0 {
                    let offset = c.u32()? as i32 as i64;
                    let p = base as i128 + offset as i128;
                    if p < 0 || p > u64::MAX as i128 {
                        return fail(Reason::Malformed, "trun data offset before the file", moof_start);
                    }
                    position = p as u64;
                }
                let first_flags = if tr_flags & 0x04 != 0 { Some(c.u32()?) } else { None };
                let entry_size = [0x100, 0x200, 0x400, 0x800].iter().filter(|&&f| tr_flags & f != 0).count() * 4;
                if entry_size > 0 && count > c.remaining() / entry_size {
                    return fail(Reason::Malformed, format!("trun claims {count} samples"), moof_start);
                }
                total = total.saturating_add(count);
                if total > MAX_FRAGMENT_SAMPLES {
                    return fail(
                        Reason::LimitExceeded,
                        format!("movie fragment of more than {MAX_FRAGMENT_SAMPLES} samples"),
                        moof_start,
                    );
                }
                let state = &mut self.states[index];
                state.queue.reserve(count.min(65_536));
                for i in 0..count {
                    let duration = if tr_flags & 0x100 != 0 { c.u32()? } else { default_duration };
                    let size = if tr_flags & 0x200 != 0 { c.u32()? } else { default_size };
                    let mut sample_flags = if tr_flags & 0x400 != 0 { c.u32()? } else { default_flags };
                    if i == 0
                        && let Some(f) = first_flags {
                            sample_flags = f;
                        }
                    // Version 0 is unsigned by the letter of §8.8.8; read both as signed, as writers
                    // that store negative offsets in version 0 intend.
                    let cto = if tr_flags & 0x800 != 0 {
                        let v = c.u32()?;
                        if version == 0 && v <= i32::MAX as u32 { v as i64 } else { v as i32 as i64 }
                    } else {
                        0
                    };
                    state.queue.push_back(SampleRef {
                        offset: position,
                        size,
                        dts: state.next_dts,
                        cto,
                        duration,
                        sync: sample_flags & 0x0001_0000 == 0,
                    });
                    position = position.saturating_add(size as u64);
                    state.next_dts = state.next_dts.saturating_add(duration as i64);
                }
                data_end = position;
            }
            previous_end = Some(data_end);
        }
        Ok(())
    }

    /// The container the `ftyp` brand names.
    #[cfg_attr(not(test), allow(dead_code))] // read by the tests
    pub(crate) fn container(&self) -> ContainerFormat {
        self.container
    }
}

impl Demuxer for Mp4Demuxer {
    fn tracks(&self) -> &[DemuxTrack] {
        &self.tracks
    }

    fn next_packet(&mut self) -> MResult<Option<Packet>> {
        loop {
            if self.fill()? {
                break;
            }
            if !self.next_fragment()? {
                return Ok(None);
            }
        }
        let mut best: Option<usize> = None;
        for (i, s) in self.states.iter().enumerate() {
            if let Some(p) = &s.pending
                && best.is_none_or(|b| p.offset < self.states[b].pending.map_or(u64::MAX, |q| q.offset)) {
                    best = Some(i);
                }
        }
        let Some(track) = best else { return Ok(None) };
        let Some(sample) = self.states[track].pending.take() else { return Ok(None) };
        let data = self.reader.read_fully(sample.offset, sample.size as u64).map_err(|e| e.in_container(self.container))?;
        Ok(Some(Packet {
            track,
            dts: sample.dts.saturating_add(self.states[track].shift),
            pts: sample.dts.saturating_add(sample.cto).saturating_add(self.states[track].shift),
            duration: Some(sample.duration as u64),
            keyframe: sample.sync,
            data,
        }))
    }
}

/// The payload of `h` within `bytes` (the box's own bounds were checked when it was read).
fn sub<'b>(bytes: &'b [u8], h: &BoxHeader) -> &'b [u8] {
    let (from, to) = h.range();
    &bytes[from..to]
}

/// The payload of the first `kind` child of `bytes`.
fn find<'b>(bytes: &'b [u8], kind: &[u8; 4]) -> Option<&'b [u8]> {
    child(bytes, 0, bytes.len(), kind).map(|h| sub(bytes, &h))
}

/// A cursor after a full box's version and flags (§4.2).
fn full(bytes: &[u8]) -> MResult<(u8, u32, Cursor<'_>)> {
    let mut c = Cursor::new(bytes, 0, bytes.len());
    let version = c.u8()?;
    let flags = c.u24()?;
    Ok((version, flags, c))
}

type Parsed = (Vec<DemuxTrack>, Vec<TrackState>, bool);

fn parse_moov(moov: &[u8], limits: &MediaLimits) -> MResult<Parsed> {
    let mut trex: Vec<(u32, Trex)> = Vec::new();
    let mvex = find(moov, b"mvex");
    if let Some(mvex) = mvex {
        for h in children(mvex, 0, mvex.len()).filter(|b| &b.kind == b"trex") {
            let (_, _, mut c) = full(sub(mvex, &h))?;
            let id = c.u32()?;
            c.u32()?; // default_sample_description_index
            let duration = c.u32()?;
            let size = c.u32()?;
            let flags = c.u32()?;
            trex.push((id, Trex { duration, size, flags }));
        }
    }
    // §8.2.2: the movie timescale, in which edit durations are counted.
    let movie_timescale = match find(moov, b"mvhd") {
        Some(b) => {
            let (version, _, mut c) = full(b)?;
            c.skip(if version == 1 { 16 } else { 8 })?;
            c.u32()?
        }
        None => 0,
    };
    let mut tracks = Vec::new();
    let mut states = Vec::new();
    for h in children(moov, 0, moov.len()).filter(|b| &b.kind == b"trak") {
        if tracks.len() >= limits.max_tracks {
            return fail(Reason::LimitExceeded, format!("more than {} tracks", limits.max_tracks), h.start);
        }
        let (track, mut state) = parse_trak(sub(moov, &h), movie_timescale, limits.max_sample_count)?;
        state.trex = trex.iter().find(|(id, _)| *id == state.id).map(|(_, t)| *t).unwrap_or_default();
        tracks.push(track);
        states.push(state);
    }
    if tracks.is_empty() {
        return fail(Reason::Malformed, "moov has no tracks", 0);
    }
    Ok((tracks, states, mvex.is_some()))
}

fn parse_trak(trak: &[u8], movie_timescale: u32, max_samples: u64) -> MResult<(DemuxTrack, TrackState)> {
    let Some(tkhd) = find(trak, b"tkhd") else { return fail(Reason::Malformed, "track without tkhd", 0) };
    let (version, flags, mut c) = full(tkhd)?;
    let skip = if version == 1 { 16 } else { 8 };
    c.skip(skip)?;
    let id = c.u32()?;
    let enabled = flags & 1 != 0;
    // reserved, duration, reserved[2], layer, alternate_group, volume, reserved, matrix
    c.skip(4 + if version == 1 { 8 } else { 4 } + 8 + 2 + 2 + 2 + 2 + 36)?;
    let tkhd_width = c.u32().map(|w| w >> 16).unwrap_or(0);
    let tkhd_height = c.u32().map(|h| h >> 16).unwrap_or(0);

    let Some(mdia) = find(trak, b"mdia") else { return fail(Reason::Malformed, "track without mdia", 0) };
    let Some(mdhd) = find(mdia, b"mdhd") else { return fail(Reason::Malformed, "track without mdhd", 0) };
    let (version, _, mut c) = full(mdhd)?;
    c.skip(if version == 1 { 16 } else { 8 })?;
    let timescale = c.u32()?;
    c.skip(if version == 1 { 8 } else { 4 })?;
    let language = language(c.u16()?);
    if timescale == 0 {
        return fail(Reason::Malformed, "track timescale 0", 0);
    }
    let handler = match find(mdia, b"hdlr") {
        Some(h) => {
            let (_, _, mut c) = full(h)?;
            c.u32()?;
            c.fourcc()?
        }
        None => *b"    ",
    };
    let kind = match &handler {
        b"vide" => TrackType::Video,
        b"soun" => TrackType::Audio,
        b"sbtl" | b"subt" | b"text" | b"clcp" => TrackType::Subtitle,
        _ => TrackType::Other,
    };

    let stbl = find(mdia, b"minf").and_then(|m| find(m, b"stbl"));
    let mut track = DemuxTrack {
        kind,
        codec: CodecId::Unknown,
        config: CodecConfig::Other(None),
        timescale,
        language,
        name: find(trak, b"udta").and_then(|u| find(u, b"name")).and_then(|n| non_blank(utf8(n))),
        is_default: enabled,
        width: 0,
        height: 0,
        sample_rate: 0,
        channels: 0,
        bits_per_sample: 0,
        priming_samples: None,
        colour: None,
        pixel_aspect: None,
    };
    let mut tables = Tables::default();
    if let Some(stbl) = stbl {
        if let Some(stsd) = find(stbl, b"stsd") {
            let (_, _, mut c) = full(stsd)?;
            c.u32()?; // entry_count: the first entry describes the track
            if let Some(entry) = children(stsd, c.at, stsd.len()).next() {
                sample_entry(&mut track, &entry.kind, sub(stsd, &entry))?;
            }
        }
        tables = read_tables(stbl, max_samples)?;
    }
    if track.width == 0 && track.kind == TrackType::Video {
        track.width = tkhd_width;
        track.height = tkhd_height;
    }
    let (empty, media_time) = match find(trak, b"edts").and_then(|e| find(e, b"elst")) {
        Some(elst) => first_edit(elst)?,
        None => (0, None),
    };
    let media_time = media_time.unwrap_or(0).max(0);
    let audio_priming = track.kind == TrackType::Audio && media_time > 0;
    if audio_priming {
        let rate = if track.sample_rate > 0 { track.sample_rate as u128 } else { timescale as u128 };
        track.priming_samples = Some((media_time as u128 * rate / timescale as u128) as u64);
    }
    let shift = edit_shift(empty, movie_timescale, if audio_priming { 0 } else { media_time }, timescale);
    let state = TrackState {
        id,
        tables: TableCursor { t: tables, ..TableCursor::default() },
        trex: Trex::default(),
        queue: VecDeque::new(),
        pending: None,
        next_dts: 0,
        shift,
    };
    Ok((track, state))
}

/// §8.4.2.3: three 5-bit letters offset by 0x60; QuickTime's Macintosh code 0 is English.
fn language(packed: u16) -> Option<String> {
    if packed == 0 {
        return Some("eng".into());
    }
    if packed < 0x400 {
        return None;
    }
    let letters: Vec<u8> = [10, 5, 0].iter().map(|s| (((packed >> s) & 0x1F) as u8).wrapping_add(0x60)).collect();
    if !letters.iter().all(u8::is_ascii_lowercase) {
        return None;
    }
    let text = latin1(&letters);
    if text == "und" { None } else { Some(text) }
}

/// §8.6.6: the leading empty edits' total duration (movie timescale) and the media_time of the
/// first edit that is not empty. Later edits are not applied.
fn first_edit(elst: &[u8]) -> MResult<(u64, Option<i64>)> {
    let (version, _, mut c) = full(elst)?;
    let count = c.u32()?;
    let mut empty = 0u64;
    for _ in 0..count {
        let (duration, media_time) = if version == 1 {
            (c.u64()?, c.u64()? as i64)
        } else {
            (c.u32()? as u64, c.u32()? as i32 as i64)
        };
        c.u32()?; // media_rate
        if media_time != -1 {
            return Ok((empty, Some(media_time)));
        }
        empty = empty.saturating_add(duration);
    }
    Ok((empty, None))
}

/// What the demuxer adds to a track's dts and pts so that they are presentation times, as the
/// first edit places them: the leading empty edits (a start delay, in the movie timescale) minus
/// the first edit's media_time. Audio keeps its media_time out of this: it is the encoder
/// priming, given in [`DemuxTrack::priming_samples`], and the audio pts stay as stored.
fn edit_shift(empty: u64, movie_timescale: u32, media_time: i64, timescale: u32) -> i64 {
    let delay = if movie_timescale > 0 { empty as i128 * timescale as i128 / movie_timescale as i128 } else { 0 };
    (delay - media_time as i128).clamp(i64::MIN as i128 / 2, i64::MAX as i128 / 2) as i64
}

/// §12.1.3, §12.2.3 and the codec bindings: fills codec, configuration and format from one
/// sample entry (`body` is its payload).
fn sample_entry(track: &mut DemuxTrack, kind: &[u8; 4], body: &[u8]) -> MResult<()> {
    let mut c = Cursor::new(body, 0, body.len());
    c.skip(8)?; // reserved[6], data_reference_index
    
    let boxes_from = match track.kind {
        TrackType::Video => {
            c.skip(16)?;
            track.width = c.u16()? as u32;
            track.height = c.u16()? as u32;
            c.skip(50)?;
            c.at
        }
        TrackType::Audio => {
            let version = c.u16()?;
            c.skip(6)?;
            track.channels = c.u16()? as u32;
            let sample_size = c.u16()? as u32;
            c.skip(4)?;
            track.sample_rate = c.u32()? >> 16;
            match version {
                1 => c.skip(16)?,
                2 => {
                    // QuickTime sound description version 2: the real rate and channel count.
                    c.skip(4)?;
                    let rate = f64::from_bits(c.u64()?);
                    track.channels = c.u32()?;
                    c.skip(20)?;
                    if rate.is_finite() && rate > 0.0 && rate < u32::MAX as f64 {
                        track.sample_rate = rate as u32;
                    }
                }
                _ => {}
            }
            if kind == b"fLaC" || kind == b"lpcm" || kind == b"sowt" || kind == b"twos" {
                track.bits_per_sample = sample_size;
            }
            c.at
        }
        _ => body.len(),
    };
    let config_of = |name: &[u8; 4]| child(body, boxes_from, body.len(), name).map(|h| sub(body, &h));
    if track.kind == TrackType::Video {
        // §12.1.5 `colr` ('nclx'; QuickTime 'nclc' has no range bit) and §12.1.4 `pasp`.
        if let Some(p) = config_of(b"colr").filter(|p| p.len() >= 10 && (&p[..4] == b"nclx" || &p[..4] == b"nclc")) {
            let code = |at: usize| u8::try_from(u16::from_be_bytes([p[at], p[at + 1]])).ok().filter(|&v| v != 2);
            let full_range = (&p[..4] == b"nclx" && p.len() >= 11).then(|| p[10] & 0x80 != 0);
            track.colour = Some(VideoColour { primaries: code(4), transfer: code(6), matrix: code(8), full_range });
        }
        if let Some(p) = config_of(b"pasp").filter(|p| p.len() >= 8) {
            let h = u32::from_be_bytes([p[0], p[1], p[2], p[3]]);
            let v = u32::from_be_bytes([p[4], p[5], p[6], p[7]]);
            track.pixel_aspect = pixel_aspect(h as u64, v as u64);
        }
    }
    let (codec, config) = match kind {
        b"avc1" | b"avc3" => (CodecId::H264, config_of(b"avcC").map(|b| CodecConfig::Avc(b.to_vec()))),
        b"hvc1" | b"hev1" => (CodecId::Hevc, config_of(b"hvcC").map(|b| CodecConfig::Hevc(b.to_vec()))),
        b"av01" => (CodecId::Av1, config_of(b"av1C").map(|b| CodecConfig::Av1(b.to_vec()))),
        b"vp09" => (CodecId::Vp9, Some(CodecConfig::Vp9(config_of(b"vpcC").map(<[u8]>::to_vec)))),
        b"vp08" => (CodecId::Vp8, Some(CodecConfig::Vp8(config_of(b"vpcC").map(<[u8]>::to_vec)))),
        b"mp4v" => (CodecId::Mpeg4Video, None),
        b"mp4a" => match config_of(b"esds").map(esds).transpose()? {
            Some((0x40 | 0x66..=0x68, info)) => (CodecId::Aac, Some(CodecConfig::Aac(info.unwrap_or_default()))),
            Some((0x69 | 0x6B, _)) => (CodecId::Mp3, Some(CodecConfig::Mpeg1Audio)),
            _ => (CodecId::Unknown, None),
        },
        b".mp3" => (CodecId::Mp3, Some(CodecConfig::Mpeg1Audio)),
        b"Opus" => match config_of(b"dOps") {
            Some(d) => {
                let head = opus_head(d)?;
                track.channels = head[9] as u32;
                (CodecId::Opus, Some(CodecConfig::Opus(head)))
            }
            None => (CodecId::Opus, None),
        },
        b"fLaC" => (CodecId::Flac, config_of(b"dfLa").filter(|d| d.len() >= 4).map(|d| CodecConfig::Flac(d[4..].to_vec()))),
        b"ac-3" => (CodecId::Ac3, Some(CodecConfig::Ac3(config_of(b"dac3").map(<[u8]>::to_vec)))),
        b"ec-3" => (CodecId::Eac3, Some(CodecConfig::Eac3(config_of(b"dec3").map(<[u8]>::to_vec)))),
        b"alac" => (CodecId::Alac, None),
        b"tx3g" => (CodecId::MovText, None),
        b"wvtt" => (CodecId::Webvtt, None),
        b"stpp" => (CodecId::Ttml, None),
        b"c608" => (CodecId::Eia608, None),
        _ => (CodecId::Unknown, None),
    };
    track.codec = codec;
    track.config = config.unwrap_or(CodecConfig::Other(None));
    if track.kind == TrackType::Audio && codec == CodecId::Opus {
        track.sample_rate = 48_000;
    }
    Ok(())
}

/// One descriptor header (tag, then a size of up to four 7-bit groups); returns (tag, from, to).
fn descriptor(c: &mut Cursor) -> MResult<(u8, usize, usize)> {
    let tag = c.u8()?;
    let mut size = 0usize;
    for _ in 0..4 {
        let b = c.u8()?;
        size = (size << 7) | (b & 0x7F) as usize;
        if b & 0x80 == 0 {
            break;
        }
    }
    let from = c.at;
    if size > c.remaining() {
        return fail(Reason::Malformed, "esds descriptor larger than its box", from as u64);
    }
    Ok((tag, from, from + size))
}

/// `esds`: the object type indication and the DecoderSpecificInfo bytes.
fn esds(body: &[u8]) -> MResult<(u8, Option<Vec<u8>>)> {
    let (_, _, mut c) = full(body)?;
    let (tag, _, end) = descriptor(&mut c)?;
    if tag != 3 {
        return fail(Reason::Malformed, "esds without an ES_Descriptor", 0);
    }
    c.end = end;
    c.u16()?; // ES_ID
    let flags = c.u8()?;
    if flags & 0x80 != 0 {
        c.u16()?;
    }
    if flags & 0x40 != 0 {
        let length = c.u8()? as usize;
        c.skip(length)?;
    }
    if flags & 0x20 != 0 {
        c.u16()?;
    }
    while c.remaining() > 0 {
        let (tag, from, to) = descriptor(&mut c)?;
        if tag == 4 {
            let mut d = Cursor::new(body, from, to);
            let object_type = d.u8()?;
            d.skip(12)?;
            let mut info = None;
            while d.remaining() > 0 {
                let (tag, from, to) = descriptor(&mut d)?;
                if tag == 5 {
                    info = Some(body[from..to].to_vec());
                    break;
                }
                d.at = to;
            }
            return Ok((object_type, info));
        }
        c.at = to;
    }
    fail(Reason::Malformed, "esds without a DecoderConfigDescriptor", 0)
}

/// `dOps` (Opus in ISOBMFF §4.3.2) as the RFC 7845 §5.1 identification header: "OpusHead",
/// version 1, then the same fields little-endian.
pub(crate) fn opus_head(dops: &[u8]) -> MResult<Vec<u8>> {
    let mut c = Cursor::new(dops, 0, dops.len());
    let version = c.u8()?;
    if version != 0 {
        return fail(Reason::Malformed, format!("dOps version {version}"), 0);
    }
    let channels = c.u8()?;
    let pre_skip = c.u16()?;
    let rate = c.u32()?;
    let gain = c.u16()?;
    let family = c.u8()?;
    let mut head = b"OpusHead".to_vec();
    head.push(1);
    head.push(channels);
    head.extend_from_slice(&pre_skip.to_le_bytes());
    head.extend_from_slice(&rate.to_le_bytes());
    head.extend_from_slice(&gain.to_le_bytes());
    head.push(family);
    if family != 0 {
        head.push(c.u8()?); // stream count
        head.push(c.u8()?); // coupled count
        for _ in 0..channels {
            head.push(c.u8()?);
        }
    }
    Ok(head)
}

/// Fails when `count` entries of `size` bytes do not fit in what is left of `c`.
fn entries_fit(c: &Cursor, count: u32, size: usize, what: &str, max: u64) -> MResult<()> {
    if count as u64 > max {
        return fail(Reason::LimitExceeded, format!("{what} of {count} entries is over {max}"), c.at as u64);
    }
    if (count as usize).saturating_mul(size) > c.remaining() {
        return fail(Reason::Malformed, format!("{what} claims {count} entries"), c.at as u64);
    }
    Ok(())
}

/// §8.6-§8.7: the sample tables of one `stbl`.
fn read_tables(stbl: &[u8], max: u64) -> MResult<Tables> {
    let mut t = Tables::default();
    if let Some(b) = find(stbl, b"stts") {
        let (_, _, mut c) = full(b)?;
        let n = c.u32()?;
        entries_fit(&c, n, 8, "stts", max)?;
        t.stts = (0..n).map(|_| Ok((c.u32()?, c.u32()?))).collect::<MResult<_>>()?;
    }
    if let Some(b) = find(stbl, b"ctts") {
        let (version, _, mut c) = full(b)?;
        let n = c.u32()?;
        entries_fit(&c, n, 8, "ctts", max)?;
        t.ctts = (0..n)
            .map(|_| {
                let count = c.u32()?;
                let v = c.u32()?;
                // Version 0 is unsigned; values past i32::MAX are taken as the negative offsets
                // some writers store there.
                Ok((count, if version == 0 && v <= i32::MAX as u32 { v as i64 } else { v as i32 as i64 }))
            })
            .collect::<MResult<_>>()?;
    }
    if let Some(b) = find(stbl, b"stss") {
        let (_, _, mut c) = full(b)?;
        let n = c.u32()?;
        entries_fit(&c, n, 4, "stss", max)?;
        t.stss = Some((0..n).map(|_| c.u32()).collect::<MResult<_>>()?);
    }
    if let Some(b) = find(stbl, b"stsc") {
        let (_, _, mut c) = full(b)?;
        let n = c.u32()?;
        entries_fit(&c, n, 12, "stsc", max)?;
        t.stsc = (0..n)
            .map(|_| {
                let first = c.u32()?;
                let per_chunk = c.u32()?;
                c.u32()?;
                Ok((first, per_chunk))
            })
            .collect::<MResult<_>>()?;
    }
    if let Some(b) = find(stbl, b"stsz") {
        let (_, _, mut c) = full(b)?;
        t.constant_size = c.u32()?;
        let n = c.u32()?;
        if t.constant_size == 0 {
            entries_fit(&c, n, 4, "stsz", max)?;
            t.sizes = (0..n).map(|_| c.u32()).collect::<MResult<_>>()?;
        } else if n as u64 > max {
            return fail(Reason::LimitExceeded, format!("{n} samples is over {max}"), 0);
        }
        t.sample_count = n;
    } else if let Some(b) = find(stbl, b"stz2") {
        let (_, _, mut c) = full(b)?;
        c.skip(3)?;
        let field = c.u8()?;
        let n = c.u32()?;
        let bits = match field {
            4 | 8 | 16 => field as u64,
            _ => return fail(Reason::Malformed, format!("stz2 field size {field}"), 0),
        };
        if n as u64 > max {
            return fail(Reason::LimitExceeded, format!("{n} samples is over {max}"), 0);
        }
        if (n as u64 * bits).div_ceil(8) > c.remaining() as u64 {
            return fail(Reason::Malformed, format!("stz2 claims {n} entries"), 0);
        }
        let mut sizes = Vec::with_capacity(n as usize);
        let mut i = 0;
        while i < n {
            match bits {
                16 => sizes.push(c.u16()? as u32),
                8 => sizes.push(c.u8()? as u32),
                _ => {
                    let b = c.u8()?;
                    sizes.push((b >> 4) as u32);
                    if i + 1 < n {
                        sizes.push((b & 0x0F) as u32);
                        i += 1;
                    }
                }
            }
            i += 1;
        }
        t.sizes = sizes;
        t.sample_count = n;
    }
    if let Some(b) = find(stbl, b"stco") {
        let (_, _, mut c) = full(b)?;
        let n = c.u32()?;
        entries_fit(&c, n, 4, "stco", max)?;
        t.chunk_offsets = (0..n).map(|_| Ok(c.u32()? as u64)).collect::<MResult<_>>()?;
    } else if let Some(b) = find(stbl, b"co64") {
        let (_, _, mut c) = full(b)?;
        let n = c.u32()?;
        entries_fit(&c, n, 8, "co64", max)?;
        t.chunk_offsets = (0..n).map(|_| c.u64()).collect::<MResult<_>>()?;
    }
    Ok(t)
}

#[cfg(test)]
pub(crate) mod tests {
    use std::path::{Path, PathBuf};

    use super::*;
    use crate::media::source::FileSource;

    /// Owned bytes as a source (the demuxer takes a `'static` source).
    pub(crate) struct VecSource(pub Vec<u8>);

    impl ByteSource for VecSource {
        fn size(&self) -> Option<u64> {
            Some(self.0.len() as u64)
        }

        fn read_at(&mut self, position: u64, buf: &mut [u8]) -> std::io::Result<usize> {
            let from = (position.min(self.0.len() as u64)) as usize;
            let n = buf.len().min(self.0.len() - from);
            buf[..n].copy_from_slice(&self.0[from..from + n]);
            Ok(n)
        }
    }

    pub(crate) fn fixtures() -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../kotlin/media-core/src/test/resources/fixtures")
    }

    pub(crate) fn open_path(path: &Path) -> MResult<Mp4Demuxer> {
        let source = FileSource::open(path).map_err(|e| MediaError::io(&e))?;
        Mp4Demuxer::open(Box::new(source), MediaLimits::DEFAULT)
    }

    pub(crate) fn open_fixture(name: &str) -> Mp4Demuxer {
        open_path(&fixtures().join(name)).unwrap_or_else(|e| panic!("{name}: {e}"))
    }

    pub(crate) fn all_packets(d: &mut dyn Demuxer) -> MResult<Vec<Packet>> {
        let mut out = Vec::new();
        while let Some(p) = d.next_packet()? {
            out.push(p);
        }
        Ok(out)
    }

    /// A small JSON reader for the baselines (objects, arrays, strings, numbers, literals).
    #[derive(Debug, Clone, PartialEq)]
    pub(crate) enum Json {
        Null,
        Bool(bool),
        Num(f64),
        Str(String),
        Arr(Vec<Json>),
        Obj(Vec<(String, Json)>),
    }

    impl Json {
        pub(crate) fn parse(text: &str) -> Json {
            let b = text.as_bytes();
            let mut at = 0;
            
            Self::value(b, &mut at)
        }

        pub(crate) fn get(&self, key: &str) -> Option<&Json> {
            match self {
                Json::Obj(fields) => fields.iter().find(|(k, _)| k == key).map(|(_, v)| v),
                _ => None,
            }
        }

        pub(crate) fn num(&self) -> Option<f64> {
            if let Json::Num(n) = self { Some(*n) } else { None }
        }

        pub(crate) fn str(&self) -> Option<&str> {
            if let Json::Str(s) = self { Some(s) } else { None }
        }

        pub(crate) fn arr(&self) -> &[Json] {
            if let Json::Arr(a) = self { a } else { &[] }
        }

        fn ws(b: &[u8], at: &mut usize) {
            while *at < b.len() && b[*at].is_ascii_whitespace() {
                *at += 1;
            }
        }

        fn value(b: &[u8], at: &mut usize) -> Json {
            Self::ws(b, at);
            match b[*at] {
                b'{' => {
                    *at += 1;
                    let mut fields = Vec::new();
                    loop {
                        Self::ws(b, at);
                        if b[*at] == b'}' {
                            *at += 1;
                            break;
                        }
                        let Json::Str(k) = Self::value(b, at) else { panic!("key") };
                        Self::ws(b, at);
                        *at += 1; // ':'
                        let v = Self::value(b, at);
                        fields.push((k, v));
                        Self::ws(b, at);
                        if b[*at] == b',' {
                            *at += 1;
                        }
                    }
                    Json::Obj(fields)
                }
                b'[' => {
                    *at += 1;
                    let mut items = Vec::new();
                    loop {
                        Self::ws(b, at);
                        if b[*at] == b']' {
                            *at += 1;
                            break;
                        }
                        items.push(Self::value(b, at));
                        Self::ws(b, at);
                        if b[*at] == b',' {
                            *at += 1;
                        }
                    }
                    Json::Arr(items)
                }
                b'"' => {
                    *at += 1;
                    let mut s = Vec::new();
                    while b[*at] != b'"' {
                        if b[*at] == b'\\' {
                            *at += 1;
                            match b[*at] {
                                b'n' => s.push(b'\n'),
                                b't' => s.push(b'\t'),
                                b'u' => {
                                    let hex = std::str::from_utf8(&b[*at + 1..*at + 5]).unwrap();
                                    let c = char::from_u32(u32::from_str_radix(hex, 16).unwrap()).unwrap_or('?');
                                    s.extend_from_slice(c.to_string().as_bytes());
                                    *at += 4;
                                }
                                other => s.push(other),
                            }
                        } else {
                            s.push(b[*at]);
                        }
                        *at += 1;
                    }
                    *at += 1;
                    Json::Str(String::from_utf8_lossy(&s).into_owned())
                }
                b't' => {
                    *at += 4;
                    Json::Bool(true)
                }
                b'f' => {
                    *at += 5;
                    Json::Bool(false)
                }
                b'n' => {
                    *at += 4;
                    Json::Null
                }
                _ => {
                    let from = *at;
                    while *at < b.len() && matches!(b[*at], b'-' | b'+' | b'.' | b'e' | b'E' | b'0'..=b'9') {
                        *at += 1;
                    }
                    Json::Num(std::str::from_utf8(&b[from..*at]).unwrap().parse().unwrap())
                }
            }
        }
    }

    pub(crate) fn baseline(name: &str) -> Json {
        let text = std::fs::read_to_string(fixtures().join(format!("{name}.baseline.json"))).unwrap();
        Json::parse(&text)
    }

    /// Every valid MP4-family fixture of the corpus, from the manifest.
    fn valid_mp4_fixtures() -> Vec<String> {
        let manifest = Json::parse(&std::fs::read_to_string(fixtures().join("manifest.json")).unwrap());
        manifest
            .get("fixtures")
            .unwrap()
            .arr()
            .iter()
            .filter(|f| f.get("kind").and_then(Json::str) == Some("valid"))
            .filter_map(|f| f.get("file").and_then(Json::str).map(str::to_string))
            .filter(|f| [".mp4", ".m4a", ".m4b", ".mov"].iter().any(|e| f.ends_with(e)))
            .collect()
    }

    #[test]
    fn corpus_packets_match_the_baselines() {
        let names = valid_mp4_fixtures();
        assert!(names.len() >= 10, "{names:?}");
        for name in names {
            let mut d = open_fixture(&name);
            let packets = all_packets(&mut d).unwrap_or_else(|e| panic!("{name}: {e}"));
            let base = baseline(&name);
            let tracks = base.get("tracks").unwrap().arr();
            assert_eq!(d.tracks().len(), tracks.len(), "{name}: track count");
            for (i, bt) in tracks.iter().enumerate() {
                let mut mine: Vec<&Packet> = packets.iter().filter(|p| p.track == i).collect();
                // ffprobe counts every sample of the track, priming samples that the edit list
                // cuts included, so the counts match one for one. One known difference: a timed
                // text track ends with an empty sample (2 bytes, duration 0) that closes the last
                // cue; we return it, ffprobe does not list it.
                if d.tracks()[i].kind == TrackType::Subtitle
                    && mine.last().is_some_and(|p| p.duration == Some(0) && p.data.len() == 2)
                {
                    mine.pop();
                }
                if let Some(count) = bt.get("packetCount").and_then(Json::num) {
                    assert_eq!(mine.len() as f64, count, "{name} track {i}: packets");
                }
                if let Some(bytes) = bt.get("payloadBytes").and_then(Json::num) {
                    assert_eq!(mine.iter().map(|p| p.data.len()).sum::<usize>() as f64, bytes, "{name} track {i}: bytes");
                }
                if let Some(keys) = bt.get("keyframeCount").and_then(Json::num) {
                    assert_eq!(mine.iter().filter(|p| p.keyframe).count() as f64, keys, "{name} track {i}: keyframes");
                }
                assert!(mine.windows(2).all(|w| w[0].dts < w[1].dts), "{name} track {i}: dts not increasing");
                let kind = bt.get("kind").and_then(Json::str).unwrap();
                let t = &d.tracks()[i];
                // Presentation times: the first pts, less the audio priming, is where ffprobe
                // (which applies the edit list) starts the track.
                if let (Some(first_us), Some(min_pts)) =
                    (bt.get("firstTimestampUs").and_then(Json::num), mine.iter().map(|p| p.pts).min())
                {
                    let priming = t.priming_samples.unwrap_or(0) as f64 * t.timescale as f64 / t.sample_rate.max(1) as f64;
                    let us = (min_pts as f64 - priming) * 1e6 / t.timescale as f64;
                    assert!((us - first_us).abs() < 50.0, "{name} track {i}: first timestamp {us} != {first_us}");
                }
                match kind {
                    "video" => assert_eq!(t.kind, TrackType::Video, "{name}"),
                    "audio" => assert_eq!(t.kind, TrackType::Audio, "{name}"),
                    _ => {}
                }
                let lang = bt.get("language").and_then(Json::str);
                let expected = lang.filter(|l| *l != "und").map(str::to_string);
                assert_eq!(t.language, expected, "{name} track {i}: language");
                if let Some(default) = bt.get("default") {
                    assert_eq!(Json::Bool(t.is_default), *default, "{name} track {i}: default");
                }
                if kind == "video" {
                    let v = bt.get("video").unwrap();
                    assert_eq!(t.width as f64, v.get("width").and_then(Json::num).unwrap(), "{name}");
                    assert_eq!(t.height as f64, v.get("height").and_then(Json::num).unwrap(), "{name}");
                }
            }
            // File order: offsets only grow, so the packets of a progressive file interleave as stored.
        }
    }

    #[test]
    fn codec_configs_are_normalised() {
        let d = open_fixture("mp4-h264-aac-faststart.mp4");
        let t = d.tracks();
        assert_eq!(t[0].codec, CodecId::H264);
        assert!(matches!(&t[0].config, CodecConfig::Avc(b) if b.first() == Some(&1)));
        assert_eq!(t[1].codec, CodecId::Aac);
        // 44.1 kHz stereo AAC-LC: object type 2, frequency index 4, channel configuration 2.
        assert!(matches!(&t[1].config, CodecConfig::Aac(b) if b.len() >= 2 && b[0] >> 3 == 2 && ((b[0] & 7) << 1 | b[1] >> 7) == 4));
        assert_eq!((t[1].sample_rate, t[1].channels), (44_100, 2));
        // The edit list's media_time of 1024 is the AAC encoder delay.
        assert_eq!(t[1].priming_samples, Some(1024));
        assert_eq!(t[0].priming_samples, None);
        let d = open_fixture("mp4-hevc-aac.mp4");
        assert!(matches!(&d.tracks()[0].config, CodecConfig::Hevc(b) if b.first() == Some(&1)));
        let d = open_fixture("mp4-mov-text-subtitle.mp4");
        assert_eq!(d.tracks()[2].kind, TrackType::Subtitle);
        assert_eq!(d.tracks()[2].codec, CodecId::MovText);
        assert_eq!(d.tracks()[2].config, CodecConfig::Other(None));
        assert_eq!(d.container(), ContainerFormat::Mp4);
        assert_eq!(open_fixture("m4a-aac-tags.m4a").container(), ContainerFormat::M4a);
    }

    #[test]
    fn bframes_keep_composition_offsets() {
        let mut d = open_fixture("mp4-h264-bframes-editlist.mp4");
        let packets = all_packets(&mut d).unwrap();
        let video: Vec<&Packet> = packets.iter().filter(|p| p.track == 0).collect();
        assert!(video.iter().any(|p| p.pts != p.dts), "no composition offsets");
        assert!(video.windows(2).any(|w| w[1].pts < w[0].pts), "no reordering");
    }

    #[test]
    fn fragmented_files_match_progressive_ones() {
        let mut frag = open_fixture("mp4-fragmented.mp4");
        let mut prog = open_fixture("mp4-h264-aac-faststart.mp4");
        let a = all_packets(&mut frag).unwrap();
        let b = all_packets(&mut prog).unwrap();
        for track in 0..2 {
            let x: Vec<_> = a.iter().filter(|p| p.track == track).map(|p| (&p.data, p.keyframe)).collect();
            let y: Vec<_> = b.iter().filter(|p| p.track == track).map(|p| (&p.data, p.keyframe)).collect();
            assert_eq!(x, y, "track {track}");
        }
    }

    #[test]
    fn opus_head_from_dops() {
        // dOps: version 0, 2 channels, pre-skip 312, 48000 Hz, gain 0, family 0.
        let dops = [0, 2, 0x01, 0x38, 0, 0, 0xBB, 0x80, 0, 0, 0];
        let head = opus_head(&dops).unwrap();
        assert_eq!(&head[..8], b"OpusHead");
        assert_eq!(head[8..], [1, 2, 0x38, 0x01, 0x80, 0xBB, 0, 0, 0, 0, 0]);
        assert!(opus_head(&[1, 2]).is_err());
    }

    #[test]
    fn language_codes() {
        assert_eq!(language(0x15C7), Some("eng".into()));
        assert_eq!(language(0x55C4), None); // und
        assert_eq!(language(0), Some("eng".into()));
        assert_eq!(language(5), None);
    }

    #[test]
    fn hostile_fixtures_fail_cleanly() {
        for (name, must_fail) in [
            ("empty.mp4", true),
            ("text-not-media.mp4", true),
            ("garbage.mkv", true),
            ("truncated-mp4-60pct.mp4", true),
            ("truncated-mp4-faststart-60pct.mp4", true),
            ("mp4-moov-size-lies.mp4", true),
            // Legal: a last box of size 0 runs to the end of the file.
            ("mp4-trailing-size0-box.mp4", false),
        ] {
            let result = open_path(&fixtures().join(name)).and_then(|mut d| all_packets(&mut d).map(|p| p.len()));
            assert_eq!(result.is_err(), must_fail, "{name}: {result:?}");
        }
        let e = open_path(&fixtures().join("empty.mp4")).err().unwrap();
        assert_eq!(e.reason, Reason::UnknownFormat);
        let e = open_path(&fixtures().join("text-not-media.mp4")).err().unwrap();
        assert_eq!(e.reason, Reason::UnknownFormat);
        let e = open_path(&fixtures().join("mp4-moov-size-lies.mp4")).err().unwrap();
        assert!(matches!(e.reason, Reason::Truncated | Reason::LimitExceeded), "{e}");
        // The headers of the cut faststart file are whole: it opens, and reading stops at the cut.
        let mut d = open_path(&fixtures().join("truncated-mp4-faststart-60pct.mp4")).unwrap();
        assert_eq!(all_packets(&mut d).err().unwrap().reason, Reason::Truncated);
    }

    /// A tiny deterministic generator (xorshift64*), so the fuzz loop needs no dependency.
    pub(crate) struct Rng(pub u64);

    impl Rng {
        pub(crate) fn next(&mut self) -> u64 {
            self.0 ^= self.0 >> 12;
            self.0 ^= self.0 << 25;
            self.0 ^= self.0 >> 27;
            self.0.wrapping_mul(0x2545_F491_4F6C_DD1D)
        }
    }

    fn read_everything(bytes: &[u8]) {
        let source: Box<dyn ByteSource> = Box::new(VecSource(bytes.to_vec()));
        if let Ok(mut d) = Mp4Demuxer::open(source, MediaLimits::DEFAULT) {
            let mut n = 0;
            while let Ok(Some(_)) = d.next_packet() {
                n += 1;
                assert!(n < 1_000_000, "runaway");
            }
        }
    }

    #[test]
    fn truncations_and_bit_flips_never_panic() {
        for name in ["mp4-h264-aac-faststart.mp4", "mp4-fragmented.mp4", "mp4-h264-bframes-editlist.mp4"] {
            let original = std::fs::read(fixtures().join(name)).unwrap();
            let mut rng = Rng(0x9E37_79B9_7F4A_7C15 ^ original.len() as u64);
            // KS_MP4_FUZZ_ROUNDS raises the count for a longer run on the dev Mac.
            let rounds = std::env::var("KS_MP4_FUZZ_ROUNDS").ok().and_then(|r| r.parse().ok()).unwrap_or(300);
            for i in 0..rounds {
                let mut bytes = original.clone();
                if i % 3 == 0 {
                    bytes.truncate((rng.next() % original.len() as u64) as usize);
                } else {
                    // Most hits land in the headers: they are what parsing reads.
                    let span = if i % 3 == 1 { 2048.min(bytes.len()) } else { bytes.len() };
                    for _ in 0..1 + rng.next() % 4 {
                        let at = (rng.next() % span as u64) as usize;
                        bytes[at] ^= 1 << (rng.next() % 8);
                    }
                }
                read_everything(&bytes);
            }
        }
    }

    #[test]
    fn claimed_counts_are_checked_before_allocating() {
        // A stsz with sample_size 0 claiming 4 billion entries in a 20-byte box.
        let mut stbl = Vec::new();
        stbl.extend_from_slice(&20u32.to_be_bytes());
        stbl.extend_from_slice(b"stsz");
        stbl.extend_from_slice(&[0; 4]);
        stbl.extend_from_slice(&0u32.to_be_bytes());
        stbl.extend_from_slice(&u32::MAX.to_be_bytes());
        let max = MediaLimits::DEFAULT.max_sample_count;
        let e = read_tables(&stbl, max).err().unwrap();
        assert_eq!(e.reason, Reason::LimitExceeded);
        // A constant-size stsz over the sample limit.
        stbl[12..16].copy_from_slice(&100u32.to_be_bytes());
        stbl[16..20].copy_from_slice(&60_000_000u32.to_be_bytes());
        assert_eq!(read_tables(&stbl, max).err().unwrap().reason, Reason::LimitExceeded);
        // stts claiming more entries than its box holds.
        let mut stts = Vec::new();
        stts.extend_from_slice(&24u32.to_be_bytes());
        stts.extend_from_slice(b"stts");
        stts.extend_from_slice(&[0; 4]);
        stts.extend_from_slice(&1000u32.to_be_bytes());
        stts.extend_from_slice(&[0; 8]);
        assert_eq!(read_tables(&stts, max).err().unwrap().reason, Reason::Malformed);
    }
}
