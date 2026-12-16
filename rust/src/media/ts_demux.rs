// spec: ITU-T H.222.0 (06/2021) | ISO/IEC 13818-1: §2.4.3.2-§2.4.3.3 (transport packet,
// continuity_counter, duplicate packets), §2.4.3.4-§2.4.3.5 (adaptation field,
// discontinuity_indicator), §2.4.3.6-§2.4.3.7 (PES packet, PES_packet_length, PTS and DTS),
// §2.4.4.2-§2.4.4.3 (pointer_field), §2.4.4.4 and §2.4.4.6 (program association section),
// §2.4.4.9-§2.4.4.10 (TS program map section), Table 2-34 (stream_type), §2.6.8-§2.6.9
// (registration descriptor), §2.6.18-§2.6.19 (ISO 639 language descriptor), Annex A (CRC_32).
// ITU-T H.264: §7.3.1 and Table 7-1 (NAL unit header and types), §7.4.1 (emulation prevention;
// the last byte of a NAL unit is not 0x00), §9.1 (Exp-Golomb), §7.3.2.1.1 and §7.4.2.1.1
// (sequence parameter set, frame cropping), Table 6-1 (SubWidthC, SubHeightC), §7.3.2.3.1 and
// §D.1.8 (SEI message, recovery point), §7.3.3 and Table 7-6 (slice_type), Annex B (byte
// stream). ITU-T H.265: §7.3.1.2 and Table 7-1 (NAL unit header and types), §7.3.2.2.1
// (sequence parameter set up to bit_depth_chroma_minus8), §7.3.3 (profile_tier_level), Table
// 6-1, Annex B. ETSI TS 102 366 V1.4.1 (2017-09): §4.3.1-§4.3.2 (AC-3 syncinfo, bsi), Table 4.1
// (fscod), Table 4.3 (acmod), Table 4.13 (frame size code table), Annex A.2 (stream_type 0x81,
// registration "AC-3"), Annex E §E.1.2.2 and Tables E.1.1-E.1.4 (E-AC-3 bsi, strmtyp,
// numblkscod, chanmap), Annex F §F.6 and Table F.6.1 (`dec3`). ETSI EN 300 468 V1.17.1 Table 12
// and Annex D (AC-3_descriptor tag 0x6A, enhanced_AC-3_descriptor tag 0x7A). Not from a free
// document, as SOURCES-ts.md records: the `avcC` and `hvcC` layouts (ISO/IEC 14496-15), ADTS,
// the AudioSpecificConfig and the AAC sampling frequency table (ISO/IEC 13818-7, 14496-3), the
// 4-octet M2TS packet prefix, and stream_type 0x87 (ATSC A/52 Annex G): each checked against
// the bytes of our own fixtures or the ffprobe oracle.

//! Reads an MPEG transport stream (`.ts`, 188-octet packets, or `.m2ts`, 192) as tracks and
//! packets, for rewriting as MP4 without decoding: H.264 and H.265 access units become
//! length-prefixed samples with an `avcC`/`hvcC` record built from the parameter sets, AAC in
//! ADTS becomes raw frames with an AudioSpecificConfig, AC-3 and E-AC-3 stay sync frames.
//!
//! Decisions (also in SOURCES-ts.md):
//! - Only the first program of the PAT is read, and only the first version of its PMT.
//! - `open` scans up to [`SCAN_BYTES`] for every stream's configuration, then the packets are
//!   read again from the start. A stream with no configuration in that window is left out.
//! - One PES is one access unit, except that a video PES without a PTS that does not begin a
//!   new access unit is joined to the one before it.
//! - Video before the first keyframe is dropped (it cannot be decoded). Keyframes: H.264 IDR
//!   slices, H.265 IRAP pictures (NAL types 16 to 21); recovery points are not used.
//! - Access unit delimiters are dropped; parameter sets equal to those in the configuration
//!   record are dropped from the samples, changed ones stay in-band.
//! - Timestamps: the 33-bit PTS/DTS are unwrapped across the file against the previous
//!   timestamp of any stream, then the earliest timestamp of the scan becomes 0 for every track
//!   (relative offsets kept). Video ticks at 90 kHz; audio at its sample rate, with the PES
//!   time on the first frame that starts in the PES and whole frames after it.
//! - A continuity gap, a transport error or a scrambled packet drops the PES it falls in.

use std::collections::{HashMap, VecDeque};

use super::demux::{CodecConfig, DemuxTrack, Demuxer, Packet};
use super::error::{MResult, MediaError, MediaLimits, Reason, fail};
use super::model::{CodecId, ContainerFormat, TrackType};
use super::source::{ByteSource, SourceReader};

/// The payload of one transport packet (§2.4.3.2).
const PACKET: usize = 188;
const SYNC: u8 = 0x47;
/// How far `open` reads for the program tables and every stream's configuration.
pub(crate) const SCAN_BYTES: u64 = 8 << 20;
/// The system clock of PTS and DTS (§2.4.3.7): 90 kHz.
const CLOCK: i64 = 90_000;
/// PTS and DTS are 33-bit counters.
const WRAP: i64 = 1 << 33;
/// The largest PSI section kept (section_length is 12 bits).
const MAX_SECTION: usize = 4096 + 3;
/// Parameter sets kept for one configuration record.
const MAX_PARAMETER_SETS: usize = 32;
/// The most octets of an incomplete audio frame carried into the next PES (ADTS frames are at
/// most 8191 octets, AC-3 3840, E-AC-3 4096).
const MAX_CARRY: usize = 16 * 1024;

fn malformed<T>(message: impl Into<String>, position: u64) -> MResult<T> {
    fail(Reason::Malformed, message, position).map_err(|e| e.in_container(ContainerFormat::MpegTs))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Kind {
    H264,
    Hevc,
    Aac,
    Ac3,
    Eac3,
}

/// What a PMT stream_type (Table 2-34; 0x81 and 0x87 from ATSC, TS 102 366 Annex A) and its
/// descriptors say about a stream: read, refused, or not audio or video.
fn kind_of(stream_type: u8, descriptors: &[u8]) -> Result<Option<Kind>, &'static str> {
    Ok(Some(match stream_type {
        0x1B => Kind::H264,
        0x24 => Kind::Hevc,
        0x0F => Kind::Aac,
        0x81 => Kind::Ac3,
        0x87 => Kind::Eac3,
        0x06 => {
            let mut found = None;
            for (tag, body) in descriptor_list(descriptors) {
                match tag {
                    // EN 300 468 Table 12: AC-3_descriptor, enhanced_AC-3_descriptor.
                    0x6A => found = Some(Kind::Ac3),
                    0x7A => found = Some(Kind::Eac3),
                    // §2.6.8 registration descriptor; TS 102 366 Annex A.2.3: "AC-3".
                    0x05 if body.starts_with(b"AC-3") => found = Some(Kind::Ac3),
                    _ => continue,
                }
                break;
            }
            match found {
                Some(k) => k,
                None => return Ok(None),
            }
        }
        0x01 | 0x02 => return Err("MPEG-1 or MPEG-2 video"),
        0x03 | 0x04 => return Err("MPEG-1 or MPEG-2 audio"),
        0x10 => return Err("MPEG-4 Part 2 video"),
        0x11 | 0x1C => return Err("MPEG-4 audio in LATM or without ADTS"),
        _ => return Ok(None),
    }))
}

/// (tag, body) of each descriptor in a loop (§2.6); a descriptor that runs past the end ends it.
fn descriptor_list(bytes: &[u8]) -> Vec<(u8, &[u8])> {
    let mut out = Vec::new();
    let mut at = 0usize;
    while let (Some(&tag), Some(&len)) = (bytes.get(at), bytes.get(at + 1)) {
        let Some(body) = bytes.get(at + 2..at + 2 + len as usize) else { break };
        out.push((tag, body));
        at += 2 + len as usize;
    }
    out
}

/// CRC_32 of Annex A: polynomial 0x04C11DB7, initial value all ones, no reflection; a section
/// with its CRC_32 included gives 0.
fn crc32(bytes: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in bytes {
        crc ^= (b as u32) << 24;
        for _ in 0..8 {
            crc = if crc & 0x8000_0000 != 0 { (crc << 1) ^ 0x04C1_1DB7 } else { crc << 1 };
        }
    }
    crc
}

// ---------------------------------------------------------------------------------------------
// Packets

/// Where the packets are: the first unit's offset, the unit size (188 or 192) and where the sync
/// byte sits in a unit (0, or 4 after the M2TS prefix).
#[derive(Debug, Clone, Copy)]
struct Framing {
    start: u64,
    pitch: u64,
    sync_at: u64,
}

/// Whether the sync byte repeats at `sync_pos + k * pitch` for k below `hits` (the end of the
/// source counts as a hit, so short files are read).
fn confirms(r: &mut SourceReader, sync_pos: u64, pitch: u64, hits: u64) -> MResult<bool> {
    for k in 1..hits {
        match r.peek(sync_pos + k * pitch, 1)?.first() {
            None => return Ok(true),
            Some(&b) if b != SYNC => return Ok(false),
            Some(_) => {}
        }
    }
    Ok(true)
}

/// The framing of the first run of packets that starts before `limit`.
fn detect(r: &mut SourceReader, limit: u64) -> MResult<Option<Framing>> {
    let mut at = 0u64;
    while at < limit {
        let chunk = r.peek(at, 64 * 1024)?;
        if chunk.is_empty() {
            break;
        }
        for (i, &b) in chunk.iter().enumerate() {
            if b != SYNC {
                continue;
            }
            let pos = at + i as u64;
            if confirms(r, pos, 188, 5)? {
                return Ok(Some(Framing { start: pos, pitch: 188, sync_at: 0 }));
            }
            if pos >= 4 && confirms(r, pos, 192, 5)? {
                return Ok(Some(Framing { start: pos - 4, pitch: 192, sync_at: 4 }));
            }
        }
        at += chunk.len() as u64;
    }
    Ok(None)
}

/// Reads packets one by one and finds the sync again after garbage.
struct Packets {
    framing: Framing,
    pos: u64,
}

impl Packets {
    fn new(framing: Framing) -> Self {
        Packets { framing, pos: framing.start }
    }

    /// The next packet and its position, or `None` at the end (a partial last packet is left).
    fn next(&mut self, r: &mut SourceReader) -> MResult<Option<(u64, [u8; PACKET])>> {
        let pitch = self.framing.pitch;
        let sync_at = self.framing.sync_at as usize;
        loop {
            // The unit and the next unit's sync byte: a sync byte must repeat at the pitch (or
            // the source end there), so a stray 0x47 in garbage is not taken for a packet.
            let unit = r.peek(self.pos, pitch as usize + sync_at + 1)?;
            if (unit.len() as u64) < pitch {
                return Ok(None);
            }
            let next_ok = unit.get(pitch as usize + sync_at).is_none_or(|&b| b == SYNC);
            // With nothing valid after it, an unconfirmed packet is taken: it is the last.
            if unit.get(sync_at) == Some(&SYNC)
                && !next_ok
                && let Some(p) = self.resync(r)?
            {
                self.pos = p;
                continue;
            }
            if unit.get(sync_at) == Some(&SYNC) {
                let mut p = [0u8; PACKET];
                let Some(bytes) = unit.get(sync_at..sync_at + PACKET) else { return Ok(None) };
                p.copy_from_slice(bytes);
                let at = self.pos;
                self.pos += pitch;
                return Ok(Some((at, p)));
            }
            match self.resync(r)? {
                Some(p) => self.pos = p,
                None => return Ok(None),
            }
        }
    }

    /// The next unit start after `pos` whose sync byte is confirmed by the two after it.
    fn resync(&self, r: &mut SourceReader) -> MResult<Option<u64>> {
        let Framing { pitch, sync_at, .. } = self.framing;
        let from = self.pos + 1;
        let mut at = from + sync_at;
        loop {
            let chunk = r.peek(at, 64 * 1024)?;
            if chunk.is_empty() {
                return Ok(None);
            }
            for (i, &b) in chunk.iter().enumerate() {
                let pos = at + i as u64;
                if b == SYNC && confirms(r, pos, pitch, 3)? {
                    return Ok(Some(pos - sync_at));
                }
            }
            at += chunk.len() as u64;
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Transport layer: PSI and PES

/// One elementary stream of the PMT.
struct Es {
    kind: Kind,
    language: Option<String>,
    buf: Vec<u8>,
    active: bool,
    start: u64,
    last_cc: Option<u8>,
}

/// A whole PES packet's payload with its unwrapped times (90 kHz).
struct Pes {
    es: usize,
    pts: Option<i64>,
    dts: Option<i64>,
    data: Vec<u8>,
    at: u64,
}

#[derive(Default)]
struct Section {
    buf: Vec<u8>,
    active: bool,
}

/// PAT and PMT, then PES packets per PID.
struct Transport {
    limits: MediaLimits,
    pat_read: bool,
    pmt_read: bool,
    program: u16,
    pmt_pid: Option<u16>,
    pat: Section,
    pmt: Section,
    es: Vec<Es>,
    by_pid: HashMap<u16, usize>,
    /// The last timestamp, unwrapped: the reference for the next one.
    last_time: Option<i64>,
    out: VecDeque<Pes>,
    /// A stream the PMT names that cannot be remuxed.
    refused: Option<MediaError>,
}

impl Transport {
    fn new(limits: MediaLimits) -> Self {
        Transport {
            limits,
            pat_read: false,
            pmt_read: false,
            program: 0,
            pmt_pid: None,
            pat: Section::default(),
            pmt: Section::default(),
            es: Vec::new(),
            by_pid: HashMap::new(),
            last_time: None,
            out: VecDeque::new(),
            refused: None,
        }
    }

    fn feed(&mut self, at: u64, p: &[u8; PACKET]) {
        let error = p[1] & 0x80 != 0;
        let unit_start = p[1] & 0x40 != 0;
        let pid = (((p[1] & 0x1F) as u16) << 8) | p[2] as u16;
        let scrambled = p[3] >> 6 != 0;
        let afc = (p[3] >> 4) & 3;
        let cc = p[3] & 0x0F;
        if pid == 0x1FFF || afc == 0 {
            return;
        }
        let mut off = 4usize;
        let mut discontinuity = false;
        let mut bad = error;
        if afc & 2 != 0 {
            let len = p[4] as usize;
            // §2.4.3.5: 183 with no payload, at most 182 with one.
            if (afc == 2 && len > 183) || (afc == 3 && len > 182) {
                bad = true;
            } else {
                if len > 0 {
                    discontinuity = p[5] & 0x80 != 0;
                }
                off = 5 + len;
            }
        }
        let has_payload = afc & 1 != 0 && off < PACKET;
        if pid == 0 || Some(pid) == self.pmt_pid {
            if !bad && !scrambled && has_payload {
                self.psi(pid == 0, unit_start, &p[off..]);
            }
            return;
        }
        let Some(&i) = self.by_pid.get(&pid) else { return };
        let max = self.limits.max_element_bytes;
        let es = &mut self.es[i];
        if bad {
            // A transport error: the header itself may be wrong, so the counter restarts too.
            es.active = false;
            es.buf.clear();
            es.last_cc = None;
            return;
        }
        if afc & 1 != 0 {
            if let Some(last) = es.last_cc {
                if cc == last && !discontinuity {
                    return; // §2.4.3.3: a duplicate packet
                }
                // A gap drops the PES in progress, unless it falls just before a new PES: then
                // nothing of it is known to be lost (HLS segments joined from a packager that
                // restarts the counters), and an unbounded video PES ends there.
                if cc != (last + 1) & 0x0F && !discontinuity && !(unit_start && has_payload) {
                    es.active = false;
                    es.buf.clear();
                }
            }
            es.last_cc = Some(cc);
        }
        if scrambled {
            es.active = false;
            es.buf.clear();
            return;
        }
        if !has_payload {
            return;
        }
        let payload = &p[off..];
        if unit_start {
            self.finish(i);
            let es = &mut self.es[i];
            es.buf.clear();
            es.buf.extend_from_slice(payload);
            es.active = true;
            es.start = at;
        } else if es.active {
            if (es.buf.len() + payload.len()) as u64 > max {
                es.active = false;
                es.buf.clear();
                return;
            }
            es.buf.extend_from_slice(payload);
        }
        let es = &self.es[i];
        if es.active && es.buf.len() >= 6 {
            let len = ((es.buf[4] as usize) << 8) | es.buf[5] as usize;
            if len > 0 && es.buf.len() >= 6 + len {
                self.finish(i);
            }
        }
    }

    /// Ends every PES in progress (the end of the file).
    fn finish_all(&mut self) {
        for i in 0..self.es.len() {
            self.finish(i);
        }
    }

    /// Completes the PES of stream `i`, if one is in progress and whole (§2.4.3.6).
    fn finish(&mut self, i: usize) {
        let es = &mut self.es[i];
        if !es.active {
            return;
        }
        es.active = false;
        let buf = std::mem::take(&mut es.buf);
        let at = es.start;
        if buf.len() < 9 || buf[0..3] != [0, 0, 1] {
            return;
        }
        let len = ((buf[4] as usize) << 8) | buf[5] as usize;
        let end = if len == 0 { buf.len() } else { 6 + len };
        if end > buf.len() {
            return; // cut short
        }
        // Stream ids without the optional header carry no audio or video.
        if matches!(buf[3], 0xBC | 0xBE | 0xBF | 0xF0 | 0xF1 | 0xF2 | 0xF8 | 0xFF) || buf[6] >> 6 != 2 {
            return;
        }
        let flags = buf[7] >> 6;
        let header = buf[8] as usize;
        let payload_at = 9 + header;
        if payload_at > end {
            return;
        }
        let mut pts = None;
        let mut dts = None;
        if flags & 2 != 0 && header >= 5 {
            let raw_pts = timestamp(&buf[9..14]);
            if flags == 3 && header >= 10 {
                let raw_dts = timestamp(&buf[14..19]);
                dts = Some(self.unwrap(raw_dts));
            }
            pts = Some(self.unwrap(raw_pts));
        }
        let data = buf[payload_at..end].to_vec();
        self.out.push_back(Pes { es: i, pts, dts, data, at });
    }

    /// A 33-bit time placed next to the previous one, so the 2^33 wrap is crossed (either way).
    fn unwrap(&mut self, raw: i64) -> i64 {
        let value = match self.last_time {
            None => raw,
            Some(last) => {
                let mut d = (raw - last.rem_euclid(WRAP)).rem_euclid(WRAP);
                if d >= WRAP / 2 {
                    d -= WRAP;
                }
                last.saturating_add(d)
            }
        };
        self.last_time = Some(value);
        value
    }

    /// Collects PSI sections (pointer_field: §2.4.4.2-§2.4.4.3) on the PAT or PMT PID.
    fn psi(&mut self, pat: bool, unit_start: bool, payload: &[u8]) {
        let mut sec = std::mem::take(if pat { &mut self.pat } else { &mut self.pmt });
        if unit_start {
            let pointer = payload[0] as usize;
            let Some(tail) = payload.get(1..1 + pointer) else {
                sec = Section::default();
                *(if pat { &mut self.pat } else { &mut self.pmt }) = sec;
                return;
            };
            if sec.active {
                sec.buf.extend_from_slice(tail);
                self.sections(pat, &mut sec);
            }
            sec.buf.clear();
            sec.buf.extend_from_slice(&payload[1 + pointer..]);
            sec.active = true;
        } else if sec.active {
            sec.buf.extend_from_slice(payload);
        }
        self.sections(pat, &mut sec);
        if sec.buf.len() > MAX_SECTION {
            sec = Section::default();
        }
        *(if pat { &mut self.pat } else { &mut self.pmt }) = sec;
    }

    fn sections(&mut self, pat: bool, sec: &mut Section) {
        while sec.active && sec.buf.len() >= 3 {
            if sec.buf[0] == 0xFF {
                *sec = Section::default(); // stuffing: no more sections in this packet
                return;
            }
            let len = 3 + ((((sec.buf[1] & 0x0F) as usize) << 8) | sec.buf[2] as usize);
            if sec.buf.len() < len {
                return;
            }
            let section: Vec<u8> = sec.buf.drain(..len).collect();
            if pat {
                self.read_pat(&section);
            } else {
                self.read_pmt(&section);
            }
        }
    }

    /// §2.4.4.4, §2.4.4.6: the first program's PMT PID.
    fn read_pat(&mut self, s: &[u8]) {
        if self.pat_read || s.len() < 12 || s[0] != 0x00 || s[5] & 1 == 0 || crc32(s) != 0 {
            return;
        }
        for entry in s[8..s.len() - 4].as_chunks::<4>().0 {
            let program = ((entry[0] as u16) << 8) | entry[1] as u16;
            let pid = (((entry[2] & 0x1F) as u16) << 8) | entry[3] as u16;
            if program != 0 {
                self.program = program;
                self.pmt_pid = Some(pid);
                self.pat_read = true;
                return;
            }
        }
    }

    /// §2.4.4.9-§2.4.4.10: the program's elementary streams.
    fn read_pmt(&mut self, s: &[u8]) {
        if self.pmt_read || s.len() < 16 || s[0] != 0x02 || s[5] & 1 == 0 || crc32(s) != 0 {
            return;
        }
        if ((s[3] as u16) << 8) | s[4] as u16 != self.program {
            return;
        }
        self.pmt_read = true;
        let end = s.len() - 4;
        let info = (((s[10] & 0x0F) as usize) << 8) | s[11] as usize;
        let mut at = 12 + info;
        while at + 5 <= end {
            let stream_type = s[at];
            let pid = (((s[at + 1] & 0x1F) as u16) << 8) | s[at + 2] as u16;
            let es_info = (((s[at + 3] & 0x0F) as usize) << 8) | s[at + 4] as usize;
            let descriptors = s.get(at + 5..(at + 5 + es_info).min(end)).unwrap_or(&[]);
            at += 5 + es_info;
            if self.by_pid.contains_key(&pid) || pid == 0 || Some(pid) == self.pmt_pid {
                continue;
            }
            let kind = match kind_of(stream_type, descriptors) {
                Ok(Some(k)) => k,
                Ok(None) => continue,
                Err(name) => {
                    if self.refused.is_none() {
                        self.refused = Some(
                            MediaError::new(
                                Reason::UnsupportedCodec,
                                format!("{name} (stream type 0x{stream_type:02X}, PID {pid}) is not remuxed"),
                                None,
                            )
                            .in_container(ContainerFormat::MpegTs),
                        );
                    }
                    continue;
                }
            };
            if self.es.len() >= self.limits.max_tracks {
                if self.refused.is_none() {
                    self.refused = Some(
                        MediaError::new(Reason::LimitExceeded, format!("more than {} tracks", self.limits.max_tracks), None)
                            .in_container(ContainerFormat::MpegTs),
                    );
                }
                break;
            }
            let language = descriptor_list(descriptors).into_iter().find_map(|(tag, body)| {
                // §2.6.18: ISO_639_language_code, 3 octets.
                let code = body.get(0..3).filter(|_| tag == 0x0A)?;
                let text: String = code.iter().map(|&b| b as char).collect();
                (code.iter().all(u8::is_ascii_alphabetic) && text != "und").then(|| text.to_ascii_lowercase())
            });
            self.by_pid.insert(pid, self.es.len());
            self.es.push(Es { kind, language, buf: Vec::new(), active: false, start: 0, last_cc: None });
        }
    }
}

/// §2.4.3.7: the 33-bit PTS or DTS in 5 octets (marker bits not checked).
fn timestamp(b: &[u8]) -> i64 {
    (((b[0] as i64 >> 1) & 7) << 30) | ((b[1] as i64) << 22) | ((b[2] as i64 >> 1) << 15) | ((b[3] as i64) << 7) | (b[4] as i64 >> 1)
}

// ---------------------------------------------------------------------------------------------
// Bit reading and parameter sets

/// The RBSP of a NAL unit: every emulation_prevention_three_byte (0x03 after 0x0000) removed
/// (H.264 §7.4.1, H.265 §7.4.2).
fn rbsp(nal: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(nal.len());
    let mut zeros = 0;
    for &b in nal {
        if zeros >= 2 && b == 3 {
            zeros = 0;
            continue;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        out.push(b);
    }
    out
}

/// Big-endian bits of an RBSP; reading past the end fails as malformed.
struct Bits<'a> {
    bytes: &'a [u8],
    bit: usize,
}

impl<'a> Bits<'a> {
    fn new(bytes: &'a [u8], byte: usize) -> Self {
        Bits { bytes, bit: byte * 8 }
    }

    fn u(&mut self, n: u32) -> MResult<u32> {
        let mut v = 0u32;
        for _ in 0..n {
            let Some(&byte) = self.bytes.get(self.bit / 8) else {
                return malformed("parameter set ends early", 0);
            };
            v = (v << 1) | ((byte >> (7 - self.bit % 8)) & 1) as u32;
            self.bit += 1;
        }
        Ok(v)
    }

    fn flag(&mut self) -> MResult<bool> {
        Ok(self.u(1)? == 1)
    }

    fn skip(&mut self, n: usize) -> MResult<()> {
        if self.bit + n > self.bytes.len() * 8 {
            return malformed("parameter set ends early", 0);
        }
        self.bit += n;
        Ok(())
    }

    /// ue(v), §9.1 (H.264) / §9.2 (H.265).
    fn ue(&mut self) -> MResult<u32> {
        let mut zeros = 0;
        while !self.flag()? {
            zeros += 1;
            if zeros > 31 {
                return malformed("Exp-Golomb code too long", 0);
            }
        }
        let rest = self.u(zeros)? as u64;
        u32::try_from((1u64 << zeros) - 1 + rest).or_else(|_| malformed("Exp-Golomb value too large", 0))
    }

    fn se(&mut self) -> MResult<i64> {
        let k = self.ue()? as i64;
        Ok(if k % 2 == 1 { (k + 1) / 2 } else { -(k / 2) })
    }
}

/// What the configuration record and the track need from a sequence parameter set.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct SpsInfo {
    chroma_format_idc: u32,
    bit_depth_luma_minus8: u32,
    bit_depth_chroma_minus8: u32,
    width: u32,
    height: u32,
    /// H.265: sps_max_sub_layers_minus1 + 1 and sps_temporal_id_nesting_flag.
    temporal_layers: u32,
    temporal_id_nested: bool,
}

/// (SubWidthC, SubHeightC) of Table 6-1 (H.264 and H.265 alike); 1 and 1 for monochrome or
/// separate colour planes.
fn sub_sampling(chroma_format_idc: u32, separate_planes: bool) -> (u64, u64) {
    match (chroma_format_idc, separate_planes) {
        (1, false) => (2, 2),
        (2, false) => (2, 1),
        _ => (1, 1),
    }
}

/// H.264 §7.3.2.1.1: the fields up to frame cropping. `nal` is the whole NAL unit.
fn parse_avc_sps(nal: &[u8]) -> MResult<SpsInfo> {
    let r = rbsp(nal);
    if r.len() < 4 {
        return malformed("H.264 sequence parameter set too short", 0);
    }
    let profile = r[1];
    let mut b = Bits::new(&r, 4);
    b.ue()?; // seq_parameter_set_id
    let (mut chroma, mut separate, mut bdl, mut bdc) = (1, false, 0, 0);
    if matches!(profile, 100 | 110 | 122 | 244 | 44 | 83 | 86 | 118 | 128 | 138 | 139 | 134 | 135) {
        chroma = b.ue()?;
        if chroma > 3 {
            return malformed("H.264 chroma_format_idc out of range", 0);
        }
        if chroma == 3 {
            separate = b.flag()?;
        }
        bdl = b.ue()?;
        bdc = b.ue()?;
        if bdl > 6 || bdc > 6 {
            return malformed("H.264 bit depth out of range", 0);
        }
        b.flag()?; // qpprime_y_zero_transform_bypass_flag
        if b.flag()? {
            // seq_scaling_matrix_present_flag: scaling_list() of §7.3.2.1.1.1, read to skip it.
            for i in 0..(if chroma != 3 { 8 } else { 12 }) {
                if b.flag()? {
                    let size = if i < 6 { 16 } else { 64 };
                    let (mut last, mut next) = (8i64, 8i64);
                    for _ in 0..size {
                        if next != 0 {
                            next = (last + b.se()? + 256).rem_euclid(256);
                        }
                        if next != 0 {
                            last = next;
                        }
                    }
                }
            }
        }
    }
    b.ue()?; // log2_max_frame_num_minus4
    match b.ue()? {
        0 => {
            b.ue()?; // log2_max_pic_order_cnt_lsb_minus4
        }
        1 => {
            b.flag()?;
            b.se()?;
            b.se()?;
            let cycle = b.ue()?;
            if cycle > 255 {
                return malformed("H.264 num_ref_frames_in_pic_order_cnt_cycle out of range", 0);
            }
            for _ in 0..cycle {
                b.se()?;
            }
        }
        _ => {}
    }
    b.ue()?; // max_num_ref_frames
    b.flag()?; // gaps_in_frame_num_value_allowed_flag
    let width_mbs = b.ue()? as u64 + 1;
    let height_units = b.ue()? as u64 + 1;
    let frame_mbs_only = b.flag()?;
    if !frame_mbs_only {
        b.flag()?; // mb_adaptive_frame_field_flag
    }
    b.flag()?; // direct_8x8_inference_flag
    let (mut left, mut right, mut top, mut bottom) = (0u64, 0u64, 0u64, 0u64);
    if b.flag()? {
        left = b.ue()? as u64;
        right = b.ue()? as u64;
        top = b.ue()? as u64;
        bottom = b.ue()? as u64;
    }
    // §7.4.2.1.1: CropUnitX and CropUnitY.
    let field = if frame_mbs_only { 1 } else { 2 };
    let (crop_x, crop_y) = if chroma == 0 || separate {
        (1, field)
    } else {
        let (sw, sh) = sub_sampling(chroma, false);
        (sw, sh * field)
    };
    let width = (width_mbs * 16).checked_sub(crop_x * (left + right));
    let height = (field * height_units * 16).checked_sub(crop_y * (top + bottom));
    let (Some(width), Some(height)) = (width, height) else {
        return malformed("H.264 cropping larger than the picture", 0);
    };
    Ok(SpsInfo {
        chroma_format_idc: chroma,
        bit_depth_luma_minus8: bdl,
        bit_depth_chroma_minus8: bdc,
        width: u32::try_from(width).unwrap_or(u32::MAX),
        height: u32::try_from(height).unwrap_or(u32::MAX),
        temporal_layers: 1,
        temporal_id_nested: false,
    })
}

/// H.265 §7.3.2.2.1 with §7.3.3: the fields up to bit_depth_chroma_minus8.
fn parse_hevc_sps(nal: &[u8]) -> MResult<SpsInfo> {
    let r = rbsp(nal);
    if r.len() < 15 {
        return malformed("H.265 sequence parameter set too short", 0);
    }
    let mut b = Bits::new(&r, 2);
    b.u(4)?; // sps_video_parameter_set_id
    let max_sub_layers_minus1 = b.u(3)?;
    let nested = b.flag()?;
    b.skip(96)?; // general profile, tier, compatibility, constraint flags and level
    let mut present = Vec::new();
    for _ in 0..max_sub_layers_minus1 {
        present.push((b.flag()?, b.flag()?));
    }
    if max_sub_layers_minus1 > 0 {
        b.skip(2 * (8 - max_sub_layers_minus1 as usize))?;
    }
    for (profile, level) in present {
        if profile {
            b.skip(88)?;
        }
        if level {
            b.skip(8)?;
        }
    }
    b.ue()?; // sps_seq_parameter_set_id
    let chroma = b.ue()?;
    if chroma > 3 {
        return malformed("H.265 chroma_format_idc out of range", 0);
    }
    let separate = chroma == 3 && b.flag()?;
    let width = b.ue()? as u64;
    let height = b.ue()? as u64;
    let (mut left, mut right, mut top, mut bottom) = (0u64, 0u64, 0u64, 0u64);
    if b.flag()? {
        left = b.ue()? as u64;
        right = b.ue()? as u64;
        top = b.ue()? as u64;
        bottom = b.ue()? as u64;
    }
    let bdl = b.ue()?;
    let bdc = b.ue()?;
    if bdl > 8 || bdc > 8 {
        return malformed("H.265 bit depth out of range", 0);
    }
    let (sw, sh) = sub_sampling(chroma, separate);
    let w = width.checked_sub(sw * (left + right));
    let h = height.checked_sub(sh * (top + bottom));
    let (Some(w), Some(h)) = (w, h) else {
        return malformed("H.265 conformance window larger than the picture", 0);
    };
    Ok(SpsInfo {
        chroma_format_idc: chroma,
        bit_depth_luma_minus8: bdl,
        bit_depth_chroma_minus8: bdc,
        width: u32::try_from(w).unwrap_or(u32::MAX),
        height: u32::try_from(h).unwrap_or(u32::MAX),
        temporal_layers: max_sub_layers_minus1 + 1,
        temporal_id_nested: nested,
    })
}

/// The AVCDecoderConfigurationRecord (layout as observed, SOURCES-ts.md): version 1, the
/// first SPS's profile, compatibility and level octets, 4-octet lengths, the SPS and PPS lists,
/// and for the High profiles the chroma format, bit depths and no SPS extensions.
fn build_avcc(sps: &[Vec<u8>], pps: &[Vec<u8>], info: &SpsInfo) -> Option<Vec<u8>> {
    let first = sps.first()?;
    let head = first.get(1..4)?;
    let mut v = vec![1, head[0], head[1], head[2], 0xFC | 3, 0xE0 | (sps.len().min(31) as u8)];
    for s in sps.iter().take(31) {
        v.extend_from_slice(&u16::try_from(s.len()).ok()?.to_be_bytes());
        v.extend_from_slice(s);
    }
    v.push(pps.len().min(255) as u8);
    for p in pps.iter().take(255) {
        v.extend_from_slice(&u16::try_from(p.len()).ok()?.to_be_bytes());
        v.extend_from_slice(p);
    }
    if matches!(head[0], 100 | 110 | 122 | 144) {
        v.push(0xFC | info.chroma_format_idc as u8);
        v.push(0xF8 | info.bit_depth_luma_minus8 as u8);
        v.push(0xF8 | info.bit_depth_chroma_minus8 as u8);
        v.push(0);
    }
    Some(v)
}

/// The HEVCDecoderConfigurationRecord (layout as observed, SOURCES-ts.md): version 1, the 12
/// octets of the first SPS's general profile_tier_level, no spatial segmentation or
/// parallelism, chroma format and bit depths, frame rate unknown, the temporal layers, 4-octet
/// lengths, then complete arrays of VPS, SPS and PPS.
fn build_hvcc(vps: &[Vec<u8>], sps: &[Vec<u8>], pps: &[Vec<u8>], info: &SpsInfo) -> Option<Vec<u8>> {
    let r = rbsp(sps.first()?);
    let general = r.get(3..15)?;
    let mut v = vec![1];
    v.extend_from_slice(general);
    v.extend_from_slice(&[0xF0, 0x00, 0xFC, 0xFC | info.chroma_format_idc as u8]);
    v.push(0xF8 | info.bit_depth_luma_minus8 as u8);
    v.push(0xF8 | info.bit_depth_chroma_minus8 as u8);
    v.extend_from_slice(&[0, 0]);
    v.push(((info.temporal_layers.min(7) as u8) << 3) | ((info.temporal_id_nested as u8) << 2) | 3);
    let arrays = [(32u8, vps), (33, sps), (34, pps)];
    v.push(arrays.iter().filter(|(_, a)| !a.is_empty()).count() as u8);
    for (kind, list) in arrays {
        if list.is_empty() {
            continue;
        }
        v.push(0x80 | kind);
        v.extend_from_slice(&u16::try_from(list.len()).ok()?.to_be_bytes());
        for n in list {
            v.extend_from_slice(&u16::try_from(n.len()).ok()?.to_be_bytes());
            v.extend_from_slice(n);
        }
    }
    Some(v)
}

/// The NAL units of an Annex B byte stream (start codes 0x000001, leading zero_byte and
/// trailing zeros removed: §7.4.1, the last byte of a NAL unit is not 0x00).
fn nal_units(data: &[u8]) -> Vec<&[u8]> {
    let mut starts = Vec::new();
    let mut i = 0;
    while i + 3 <= data.len() {
        if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            starts.push(i + 3);
            i += 3;
        } else {
            i += 1;
        }
    }
    let mut out = Vec::with_capacity(starts.len());
    for (k, &s) in starts.iter().enumerate() {
        let mut end = starts.get(k + 1).map_or(data.len(), |&n| n - 3);
        while end > s && data[end - 1] == 0 {
            end -= 1;
        }
        if end > s {
            out.push(&data[s..end]);
        }
    }
    out
}

/// H.264 §7.3.2.3.1 and §D.1.8: whether an SEI NAL unit holds a recovery_point message with
/// recovery_frame_cnt 0.
fn has_recovery_point(nal: &[u8]) -> bool {
    let r = rbsp(nal);
    let mut at = 1;
    // Each sei_message: payloadType and payloadSize as runs of 0xFF plus a last byte.
    while at < r.len() && r[at] != 0x80 {
        let value = |at: &mut usize| -> Option<usize> {
            let mut v = 0usize;
            loop {
                let b = *r.get(*at)?;
                *at += 1;
                v = v.saturating_add(b as usize);
                if b != 0xFF {
                    return Some(v);
                }
            }
        };
        let (Some(kind), Some(size)) = (value(&mut at), value(&mut at)) else { return false };
        let Some(body) = r.get(at..at + size) else { return false };
        if kind == 6 {
            return Bits::new(body, 0).ue().is_ok_and(|count| count == 0);
        }
        at += size;
    }
    false
}

/// H.264 §7.3.3 and Table 7-6: whether a non-IDR slice is an I or SI slice.
fn is_intra_slice(nal: &[u8]) -> bool {
    let head: Vec<u8> = rbsp(nal.get(..nal.len().min(32)).unwrap_or(&[]));
    let mut b = Bits::new(&head, 1);
    b.ue().is_ok() && b.ue().is_ok_and(|t| matches!(t, 2 | 4 | 7 | 9))
}

fn nal_type(kind: Kind, nal: &[u8]) -> u8 {
    let h = nal.first().copied().unwrap_or(0);
    if kind == Kind::H264 { h & 0x1F } else { (h >> 1) & 0x3F }
}

// ---------------------------------------------------------------------------------------------
// Audio frame headers

/// An ADTS frame header (layout as observed, SOURCES-ts.md).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Adts {
    header: usize,
    length: usize,
    profile: u8,
    rate_index: u8,
    channel_config: u8,
    blocks: u8,
}

fn adts(b: &[u8]) -> Option<Adts> {
    let h = b.get(0..7)?;
    if h[0] != 0xFF || h[1] & 0xF6 != 0xF0 {
        return None; // syncword, layer 0
    }
    let header = if h[1] & 1 == 1 { 7 } else { 9 };
    let rate_index = (h[2] >> 2) & 0x0F;
    let length = (((h[3] & 3) as usize) << 11) | ((h[4] as usize) << 3) | (h[5] as usize >> 5);
    if rate_index >= 13 || length <= header {
        return None;
    }
    Some(Adts { header, length, profile: h[2] >> 6, rate_index, channel_config: ((h[2] & 1) << 2) | (h[3] >> 6), blocks: h[6] & 3 })
}

/// Sampling frequencies by index (as observed and checked by the oracle, SOURCES-ts.md).
const AAC_RATES: [u32; 13] = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350];

/// TS 102 366 Table 4.13: words per syncframe by frmsizecod, for 32, 44.1 and 48 kHz.
const AC3_WORDS: [[u16; 3]; 38] = [
    [96, 69, 64],
    [96, 70, 64],
    [120, 87, 80],
    [120, 88, 80],
    [144, 104, 96],
    [144, 105, 96],
    [168, 121, 112],
    [168, 122, 112],
    [192, 139, 128],
    [192, 140, 128],
    [240, 174, 160],
    [240, 175, 160],
    [288, 208, 192],
    [288, 209, 192],
    [336, 243, 224],
    [336, 244, 224],
    [384, 278, 256],
    [384, 279, 256],
    [480, 348, 320],
    [480, 349, 320],
    [576, 417, 384],
    [576, 418, 384],
    [672, 487, 448],
    [672, 488, 448],
    [768, 557, 512],
    [768, 558, 512],
    [960, 696, 640],
    [960, 697, 640],
    [1152, 835, 768],
    [1152, 836, 768],
    [1344, 975, 896],
    [1344, 976, 896],
    [1536, 1114, 1024],
    [1536, 1115, 1024],
    [1728, 1253, 1152],
    [1728, 1254, 1152],
    [1920, 1393, 1280],
    [1920, 1394, 1280],
];

/// TS 102 366 Table 4.1 and Table E.1.2: fscod 0, 1, 2.
const AC3_RATES: [u32; 3] = [48000, 44100, 32000];

/// TS 102 366 Table 4.3: full-bandwidth channels by acmod.
const ACMOD_CHANNELS: [u32; 8] = [2, 1, 2, 3, 3, 4, 4, 5];

/// An AC-3 or E-AC-3 sync frame header (TS 102 366 §4.3, §E.1.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct SyncFrame {
    length: usize,
    eac3: bool,
    /// E-AC-3 strmtyp (0 independent, 1 dependent, 2 converted from AC-3); 0 for AC-3.
    strmtyp: u8,
    substreamid: u8,
    fscod: u8,
    rate: u32,
    /// Audio blocks of 256 samples (6 for AC-3).
    blocks: u32,
    bsid: u8,
    bsmod: u8,
    acmod: u8,
    lfeon: bool,
    /// E-AC-3 frmsiz.
    frmsiz: u32,
    /// E-AC-3 dependent substreams: chanmap, when chanmape is set.
    chanmap: Option<u16>,
}

impl SyncFrame {
    fn channels(&self) -> u32 {
        ACMOD_CHANNELS[self.acmod as usize & 7] + self.lfeon as u32
    }

    /// Starts an access unit: AC-3, or an E-AC-3 independent substream 0.
    fn starts_unit(&self) -> bool {
        !self.eac3 || (self.strmtyp != 1 && self.substreamid == 0)
    }
}

fn sync_frame(b: &[u8]) -> Option<SyncFrame> {
    let h = b.get(0..8)?;
    if h[0] != 0x0B || h[1] != 0x77 {
        return None;
    }
    let bsid = h[5] >> 3;
    if bsid <= 10 {
        // §4.3.1-§4.3.2: crc1, fscod, frmsizecod, then bsid, bsmod, acmod, mix levels, lfeon.
        let fscod = h[4] >> 6;
        let code = (h[4] & 0x3F) as usize;
        if fscod == 3 || code >= AC3_WORDS.len() {
            return None;
        }
        let length = AC3_WORDS[code][2 - fscod as usize] as usize * 2;
        let acmod = h[6] >> 5;
        let mut bits = Bits::new(h, 6);
        bits.u(3).ok()?;
        if acmod & 1 != 0 && acmod != 1 {
            bits.u(2).ok()?; // cmixlev
        }
        if acmod & 4 != 0 {
            bits.u(2).ok()?; // surmixlev
        }
        if acmod == 2 {
            bits.u(2).ok()?; // dsurmod
        }
        let lfeon = bits.flag().ok()?;
        return Some(SyncFrame {
            length,
            eac3: false,
            strmtyp: 0,
            substreamid: 0,
            fscod,
            rate: AC3_RATES[fscod as usize],
            blocks: 6,
            bsid,
            bsmod: h[5] & 7,
            acmod,
            lfeon,
            frmsiz: 0,
            chanmap: None,
        });
    }
    if !(11..=16).contains(&bsid) {
        return None;
    }
    // §E.1.2.2: strmtyp, substreamid, frmsiz, fscod, numblkscod, acmod, lfeon, bsid, ...
    let strmtyp = h[2] >> 6;
    let frmsiz = (((h[2] & 7) as u32) << 8) | h[3] as u32;
    let fscod = h[4] >> 6;
    if strmtyp == 3 || fscod == 3 {
        return None; // reserved type; half sample rates (fscod2) not read
    }
    let blocks = [1, 2, 3, 6][((h[4] >> 4) & 3) as usize];
    let acmod = (h[4] >> 1) & 7;
    let mut frame = SyncFrame {
        length: (frmsiz as usize + 1) * 2,
        eac3: true,
        strmtyp,
        substreamid: (h[2] >> 3) & 7,
        fscod,
        rate: AC3_RATES[fscod as usize],
        blocks,
        bsid,
        bsmod: 0,
        acmod,
        lfeon: h[4] & 1 != 0,
        frmsiz,
        chanmap: None,
    };
    let mut bits = Bits::new(b.get(..b.len().min(64))?, 5);
    let parsed: MResult<()> = (|| {
        bits.u(5)?; // bsid
        bits.u(5)?; // dialnorm
        if bits.flag()? {
            bits.u(8)?; // compr
        }
        if acmod == 0 {
            bits.u(5)?; // dialnorm2
            if bits.flag()? {
                bits.u(8)?; // compr2
            }
        }
        if strmtyp == 1 && bits.flag()? {
            frame.chanmap = Some(bits.u(16)? as u16);
        }
        // The mixing metadata block is not walked: bsmod is read only when it is absent.
        if !bits.flag()? && bits.flag()? {
            frame.bsmod = bits.u(3)? as u8; // infomdate, bsmod
        }
        Ok(())
    })();
    let _ = parsed;
    Some(frame)
}

/// TS 102 366 §F.6: `dec3` from the sync frames of one access unit. chan_loc (Table F.6.1)
/// collects the chanmap locations (Table E.1.4) beyond 5.1 of the dependent substreams.
/// Returns the payload and the channel count.
fn build_dec3(frames: &[SyncFrame]) -> Option<(Vec<u8>, u32)> {
    struct Ind {
        frame: SyncFrame,
        deps: u32,
        chan_loc: u16,
    }
    let mut subs: Vec<Ind> = Vec::new();
    let mut rate_sum = 0u64;
    for f in frames {
        rate_sum += (f.frmsiz as u64 + 1) * f.rate as u64 / (f.blocks as u64 * 16);
        if f.strmtyp != 1 {
            if subs.len() >= 8 {
                return None;
            }
            subs.push(Ind { frame: *f, deps: 0, chan_loc: 0 });
        } else {
            let ind = subs.last_mut()?;
            ind.deps += 1;
            if let Some(map) = f.chanmap {
                // chanmap bit k (MSB first) is value bit 15 - k: bits 5-12 give chan_loc 0-7,
                // bit 14 (LFE2) gives chan_loc 8.
                for j in 0..8 {
                    if map & (1 << (10 - j)) != 0 {
                        ind.chan_loc |= 1 << j;
                    }
                }
                if map & 2 != 0 {
                    ind.chan_loc |= 1 << 8;
                }
            }
        }
    }
    let first = subs.first()?;
    let mut channels = first.frame.channels();
    for j in 0..9 {
        if first.chan_loc & (1 << j) != 0 {
            channels += if matches!(j, 0 | 1 | 4 | 5 | 6) { 2 } else { 1 };
        }
    }
    let mut w = BitWriter::default();
    w.put((rate_sum / 1000).min(8191) as u32, 13);
    w.put(subs.len() as u32 - 1, 3);
    for s in &subs {
        let f = &s.frame;
        w.put(f.fscod as u32, 2);
        w.put(f.bsid as u32, 5);
        w.put(0, 1);
        w.put(0, 1); // asvc
        w.put(f.bsmod as u32, 3);
        w.put(f.acmod as u32, 3);
        w.put(f.lfeon as u32, 1);
        w.put(0, 3);
        w.put(s.deps.min(15), 4);
        if s.deps > 0 {
            w.put(s.chan_loc as u32, 9);
        } else {
            w.put(0, 1);
        }
    }
    Some((w.finish(), channels))
}

#[derive(Default)]
struct BitWriter {
    bytes: Vec<u8>,
    bits: u32,
}

impl BitWriter {
    fn put(&mut self, value: u32, n: u32) {
        for i in (0..n).rev() {
            if self.bits.is_multiple_of(8) {
                self.bytes.push(0);
            }
            if (value >> i) & 1 == 1
                && let Some(last) = self.bytes.last_mut()
            {
                *last |= 0x80 >> (self.bits % 8);
            }
            self.bits += 1;
        }
    }

    fn finish(self) -> Vec<u8> {
        self.bytes
    }
}

/// The sync frames of the first whole access unit in `data` (E-AC-3: an independent substream
/// 0 and what follows it up to the next one).
fn first_unit(data: &[u8]) -> Vec<SyncFrame> {
    let mut frames = Vec::new();
    let mut at = 0;
    while at < data.len() {
        let Some(f) = sync_frame(&data[at..]) else {
            at += 1;
            continue;
        };
        if at + f.length > data.len() {
            break;
        }
        if f.starts_unit() && !frames.is_empty() {
            return frames;
        }
        if !frames.is_empty() || f.starts_unit() {
            frames.push(f);
        }
        at += f.length;
    }
    frames
}

// ---------------------------------------------------------------------------------------------
// Configuration scan

/// What the scan found for one stream.
#[derive(Default)]
struct Found {
    vps: Vec<Vec<u8>>,
    sps: Vec<Vec<u8>>,
    pps: Vec<Vec<u8>>,
    track: Option<DemuxTrack>,
}

fn push_distinct(list: &mut Vec<Vec<u8>>, nal: &[u8]) {
    if list.len() < MAX_PARAMETER_SETS && !list.iter().any(|n| n == nal) {
        list.push(nal.to_vec());
    }
}

fn base_track(kind: TrackType, codec: CodecId, config: CodecConfig, timescale: u32) -> DemuxTrack {
    DemuxTrack {
        kind,
        codec,
        config,
        timescale,
        language: None,
        name: None,
        is_default: false,
        width: 0,
        height: 0,
        sample_rate: 0,
        channels: 0,
        bits_per_sample: 0,
        priming_samples: None,
        colour: None,
        pixel_aspect: None,
    }
}

impl Found {
    /// Looks at one PES of the stream; sets `track` once the configuration is known.
    fn observe(&mut self, kind: Kind, data: &[u8], at: u64) -> MResult<()> {
        if self.track.is_some() {
            return Ok(());
        }
        match kind {
            Kind::H264 | Kind::Hevc => {
                for nal in nal_units(data) {
                    match (kind, nal_type(kind, nal)) {
                        (Kind::H264, 7) | (Kind::Hevc, 33) => push_distinct(&mut self.sps, nal),
                        (Kind::H264, 8) | (Kind::Hevc, 34) => push_distinct(&mut self.pps, nal),
                        (Kind::Hevc, 32) => push_distinct(&mut self.vps, nal),
                        _ => {}
                    }
                }
                let Some(first) = self.sps.first() else { return Ok(()) };
                if self.pps.is_empty() || (kind == Kind::Hevc && self.vps.is_empty()) {
                    return Ok(());
                }
                let info = if kind == Kind::H264 { parse_avc_sps(first) } else { parse_hevc_sps(first) };
                let info = info.map_err(|e| MediaError { position: Some(at), ..e })?;
                let (codec, config) = if kind == Kind::H264 {
                    (CodecId::H264, build_avcc(&self.sps, &self.pps, &info).map(CodecConfig::Avc))
                } else {
                    (CodecId::Hevc, build_hvcc(&self.vps, &self.sps, &self.pps, &info).map(CodecConfig::Hevc))
                };
                let Some(config) = config else { return malformed("parameter set too large", at) };
                let mut t = base_track(TrackType::Video, codec, config, CLOCK as u32);
                t.width = info.width;
                t.height = info.height;
                self.track = Some(t);
            }
            Kind::Aac => {
                let Some(h) = (0..data.len()).find_map(|i| adts(&data[i..])) else { return Ok(()) };
                if h.channel_config == 0 {
                    return fail(Reason::UnsupportedCodec, "AAC with its channels in a program config element", at)
                        .map_err(|e| e.in_container(ContainerFormat::MpegTs));
                }
                let object_type = h.profile + 1;
                let asc = vec![(object_type << 3) | (h.rate_index >> 1), ((h.rate_index & 1) << 7) | (h.channel_config << 3)];
                let rate = AAC_RATES[h.rate_index as usize];
                let mut t = base_track(TrackType::Audio, CodecId::Aac, CodecConfig::Aac(asc), rate);
                t.sample_rate = rate;
                t.channels = if h.channel_config == 7 { 8 } else { h.channel_config as u32 };
                self.track = Some(t);
            }
            Kind::Ac3 | Kind::Eac3 => {
                let frames = first_unit(data);
                let Some(first) = frames.first() else { return Ok(()) };
                // The frames decide: some multiplexes label E-AC-3 as AC-3 or the reverse.
                let mut t = if !first.eac3 {
                    let mut t = base_track(TrackType::Audio, CodecId::Ac3, CodecConfig::Ac3(None), first.rate);
                    t.channels = first.channels();
                    t
                } else {
                    let Some((dec3, channels)) = build_dec3(&frames) else { return Ok(()) };
                    let mut t = base_track(TrackType::Audio, CodecId::Eac3, CodecConfig::Eac3(Some(dec3)), first.rate);
                    t.channels = channels;
                    t
                };
                t.sample_rate = first.rate;
                self.track = Some(t);
            }
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------------------------
// Packets per stream

/// One video access unit waiting for the next PES (which may continue it).
struct Unit {
    dts: i64,
    pts: i64,
    data: Vec<u8>,
    key: bool,
}

/// What each stream keeps between PES packets while packets are read.
struct StreamState {
    kind: Kind,
    track: Option<usize>,
    /// Video: parameter sets already in the configuration record.
    known_sets: Vec<Vec<u8>>,
    pending: Option<Unit>,
    started: bool,
    last_dts: Option<i64>,
    last_delta: i64,
    /// Audio: the start of a frame cut by the end of the PES.
    carry: Vec<u8>,
    /// Audio: the time of the next frame, in track ticks.
    next: Option<i64>,
    /// E-AC-3: the access unit being collected.
    eac3_unit: Option<(i64, u32, Vec<u8>)>,
}

/// Reads an MPEG-TS or M2TS file's packets.
pub(crate) struct TsDemuxer {
    reader: SourceReader<'static>,
    packets: Packets,
    transport: Transport,
    streams: Vec<StreamState>,
    tracks: Vec<DemuxTrack>,
    /// The earliest 90 kHz time of the scan, time 0 of every track.
    base: i64,
    out: VecDeque<Packet>,
    done: bool,
    container: ContainerFormat,
}

impl TsDemuxer {
    /// Finds the packets, the program and every track's configuration (scanning up to
    /// [`SCAN_BYTES`]), then is ready to read packets from the start.
    pub(crate) fn open(source: Box<dyn ByteSource>, limits: MediaLimits) -> MResult<Self> {
        let mut reader = SourceReader::new(source, limits);
        let Some(framing) = detect(&mut reader, SCAN_BYTES)? else {
            return fail(Reason::UnknownFormat, "no MPEG transport stream packets found", 0);
        };
        let container = if framing.pitch == 192 { ContainerFormat::M2ts } else { ContainerFormat::MpegTs };
        let tag = |e: MediaError| e.in_container(container);

        let mut packets = Packets::new(framing);
        let mut transport = Transport::new(limits);
        let mut found: Vec<Found> = Vec::new();
        let mut base: Option<i64> = None;
        let mut ended = false;
        loop {
            let Some((at, p)) = packets.next(&mut reader)? else {
                transport.finish_all();
                ended = true;
                break;
            };
            if at.saturating_sub(framing.start) >= SCAN_BYTES {
                break;
            }
            transport.feed(at, &p);
            if let Some(e) = transport.refused.take() {
                return Err(MediaError { container, ..e });
            }
            while let Some(pes) = transport.out.pop_front() {
                found.resize_with(transport.es.len(), Found::default);
                for t in [pes.pts, pes.dts].into_iter().flatten() {
                    base = Some(base.map_or(t, |b| b.min(t)));
                }
                found[pes.es].observe(transport.es[pes.es].kind, &pes.data, pes.at).map_err(tag)?;
            }
            if transport.pmt_read
                && found.len() == transport.es.len()
                && found.iter().all(|f| f.track.is_some())
            {
                break;
            }
        }
        if ended {
            found.resize_with(transport.es.len(), Found::default);
            while let Some(pes) = transport.out.pop_front() {
                for t in [pes.pts, pes.dts].into_iter().flatten() {
                    base = Some(base.map_or(t, |b| b.min(t)));
                }
                found[pes.es].observe(transport.es[pes.es].kind, &pes.data, pes.at).map_err(tag)?;
            }
        }
        if !transport.pat_read {
            return fail(Reason::UnknownFormat, "no program association table", 0).map_err(tag);
        }
        if !transport.pmt_read {
            return fail(Reason::Malformed, "no program map table for the first program", 0).map_err(tag);
        }
        found.resize_with(transport.es.len(), Found::default);
        let mut tracks = Vec::new();
        let mut streams = Vec::new();
        let (mut video_default, mut audio_default) = (false, false);
        for (es, f) in transport.es.iter().zip(found) {
            let mut state = StreamState {
                kind: es.kind,
                track: None,
                known_sets: Vec::new(),
                pending: None,
                started: false,
                last_dts: None,
                last_delta: 0,
                carry: Vec::new(),
                next: None,
                eac3_unit: None,
            };
            if let Some(mut t) = f.track {
                t.language = es.language.clone();
                let first = if t.kind == TrackType::Video { &mut video_default } else { &mut audio_default };
                t.is_default = !*first;
                *first = true;
                state.track = Some(tracks.len());
                state.known_sets = f.vps.into_iter().chain(f.sps).chain(f.pps).collect();
                tracks.push(t);
            }
            streams.push(state);
        }
        if tracks.is_empty() {
            return fail(Reason::Malformed, "no audio or video stream with its configuration", 0).map_err(tag);
        }
        Ok(TsDemuxer {
            reader,
            packets: Packets::new(framing),
            transport: Transport::new(limits),
            streams,
            tracks,
            base: base.unwrap_or(0),
            out: VecDeque::new(),
            done: false,
            container,
        })
    }

    #[cfg_attr(not(test), allow(dead_code))] // read by the tests
    pub(crate) fn container(&self) -> ContainerFormat {
        self.container
    }

    /// 90 kHz time to `timescale` ticks from the base, rounded.
    fn ticks(&self, t90: i64, timescale: u32) -> i64 {
        let v = (t90 as i128 - self.base as i128) * timescale as i128;
        let r = if v >= 0 { (v + CLOCK as i128 / 2) / CLOCK as i128 } else { (v - CLOCK as i128 / 2) / CLOCK as i128 };
        r.clamp(i64::MIN as i128, i64::MAX as i128) as i64
    }

    fn take_pes(&mut self, pes: Pes) {
        let Some(s) = self.streams.get(pes.es) else { return };
        let Some(track) = s.track else { return };
        let kind = s.kind;
        let timescale = self.tracks[track].timescale;
        match kind {
            Kind::H264 | Kind::Hevc => self.video(pes, track, kind),
            Kind::Aac => {
                let pts = pes.pts.map(|t| self.ticks(t, timescale));
                self.aac(pes.es, track, pts, &pes.data);
            }
            Kind::Ac3 | Kind::Eac3 => {
                let pts = pes.pts.map(|t| self.ticks(t, timescale));
                self.ac3(pes.es, track, pts, &pes.data);
            }
        }
    }

    /// Whether a PES without a PTS begins a new access unit: an AUD, parameter set or SEI first, or
    /// a first slice (H.264 first_mb_in_slice 0, coded as the bit '1'; H.265
    /// first_slice_segment_in_pic_flag).
    fn begins_unit(kind: Kind, first: Option<&&[u8]>) -> bool {
        let Some(n) = first else { return false };
        let t = nal_type(kind, n);
        if kind == Kind::H264 {
            matches!(t, 6..=9) || (matches!(t, 1 | 5) && n.get(1).is_some_and(|b| b & 0x80 != 0))
        } else {
            matches!(t, 32..=35 | 39) || (t <= 31 && n.get(2).is_some_and(|b| b & 0x80 != 0))
        }
    }

    fn video(&mut self, pes: Pes, track: usize, kind: Kind) {
        let nals = nal_units(&pes.data);
        let starts_unit = pes.pts.is_some() || Self::begins_unit(kind, nals.first());
        let aud = if kind == Kind::H264 { 9 } else { 35 };
        let base = self.base;
        let s = &mut self.streams[pes.es];
        let mut data = Vec::with_capacity(pes.data.len() + 16);
        let mut key = false;
        let mut recovery = false;
        let mut intra = false;
        for n in nals {
            let t = nal_type(kind, n);
            if t == aud || s.known_sets.iter().any(|k| k == n) {
                continue;
            }
            if kind == Kind::H264 {
                key |= t == 5;
                recovery |= t == 6 && has_recovery_point(n);
                intra |= t == 1 && is_intra_slice(n);
            } else {
                key |= (16..=21).contains(&t);
            }
            data.extend_from_slice(&(n.len() as u32).to_be_bytes());
            data.extend_from_slice(n);
        }
        // H.264 without IDR pictures (some broadcast encoders): a recovery point SEI that
        // recovers at once (recovery_frame_cnt 0) on an I picture is a random access point.
        key |= recovery && intra;
        if !starts_unit && let Some(p) = s.pending.as_mut() {
            p.data.extend_from_slice(&data);
            p.key |= key;
            return;
        }
        let (dts, pts) = match (pes.dts, pes.pts) {
            (Some(d), Some(p)) => (d, p),
            (None, Some(p)) => (p, p),
            _ => {
                let d = s.last_dts.map_or(base, |l| l.saturating_add(s.last_delta));
                (d, d)
            }
        };
        if let Some(last) = s.last_dts
            && dts > last
        {
            s.last_delta = dts.saturating_sub(last);
        }
        s.last_dts = Some(dts);
        if let Some(prev) = s.pending.replace(Unit { dts, pts, data, key }) {
            self.emit_video(pes.es, track, prev);
        }
    }

    /// Queues a video access unit; nothing before the first keyframe.
    fn emit_video(&mut self, es: usize, track: usize, u: Unit) {
        let s = &mut self.streams[es];
        if u.data.is_empty() || (!s.started && !u.key) {
            return;
        }
        s.started = true;
        let dts = self.ticks(u.dts, CLOCK as u32);
        let pts = self.ticks(u.pts, CLOCK as u32);
        self.out.push_back(Packet { track, dts, pts, duration: None, keyframe: u.key, data: u.data });
    }

    /// The time of a frame that starts at `offset` of the joined data (`fresh` = where the new
    /// PES begins): the PES time on its first frame (unless it is within a quarter frame of the
    /// running time), the running time otherwise.
    fn frame_time(s: &mut StreamState, pes_time: &mut Option<i64>, offset: usize, fresh: usize, samples: i64) -> i64 {
        let t = match (offset >= fresh, pes_time.take_if(|_| offset >= fresh), s.next) {
            (true, Some(p), Some(n)) if p.abs_diff(n) <= (samples / 4) as u64 => n,
            (true, Some(p), _) => p,
            (_, _, Some(n)) => n,
            (_, _, None) => 0,
        };
        s.next = Some(t.saturating_add(samples));
        t
    }

    fn aac(&mut self, es: usize, track: usize, mut pts: Option<i64>, payload: &[u8]) {
        let s = &mut self.streams[es];
        let mut data = std::mem::take(&mut s.carry);
        let fresh = data.len();
        data.extend_from_slice(payload);
        let mut at = 0;
        while at < data.len() {
            let Some(h) = adts(&data[at..]) else {
                if data.len() - at < 7 && data[at] == 0xFF {
                    break; // a header cut by the end of the PES
                }
                at += 1;
                continue;
            };
            if at + h.length > data.len() {
                break;
            }
            let t = Self::frame_time(s, &mut pts, at, fresh, 1024 * (h.blocks as i64 + 1));
            if h.blocks == 0 {
                let frame = data[at + h.header..at + h.length].to_vec();
                self.out.push_back(Packet { track, dts: t, pts: t, duration: Some(1024), keyframe: true, data: frame });
            }
            at += h.length;
        }
        if data.len() - at <= MAX_CARRY {
            s.carry = data[at..].to_vec();
        }
    }

    fn ac3(&mut self, es: usize, track: usize, mut pts: Option<i64>, payload: &[u8]) {
        let s = &mut self.streams[es];
        let mut data = std::mem::take(&mut s.carry);
        let fresh = data.len();
        data.extend_from_slice(payload);
        let mut at = 0;
        while at < data.len() {
            let Some(f) = sync_frame(&data[at..]) else {
                if data.len() - at < 8 && data[at] == 0x0B {
                    break;
                }
                at += 1;
                continue;
            };
            if at + f.length > data.len() {
                break;
            }
            let bytes = &data[at..at + f.length];
            let samples = 256 * f.blocks as i64;
            if f.starts_unit() {
                let t = Self::frame_time(s, &mut pts, at, fresh, samples);
                if let Some((t0, n, unit)) = s.eac3_unit.replace((t, samples as u32, bytes.to_vec())) {
                    self.out.push_back(Packet { track, dts: t0, pts: t0, duration: Some(n as u64), keyframe: true, data: unit });
                }
            } else if let Some((_, _, unit)) = s.eac3_unit.as_mut()
                && unit.len() + bytes.len() <= MAX_CARRY * 4
            {
                unit.extend_from_slice(bytes);
            }
            at += f.length;
        }
        if data.len() - at <= MAX_CARRY {
            s.carry = data[at..].to_vec();
        }
    }

    /// The end of the file: the PES in progress and the units still held.
    fn flush(&mut self) {
        self.transport.finish_all();
        while let Some(pes) = self.transport.out.pop_front() {
            self.take_pes(pes);
        }
        for i in 0..self.streams.len() {
            let Some(track) = self.streams[i].track else { continue };
            if let Some(u) = self.streams[i].pending.take() {
                self.emit_video(i, track, u);
            }
            if let Some((t, n, unit)) = self.streams[i].eac3_unit.take() {
                self.out.push_back(Packet { track, dts: t, pts: t, duration: Some(n as u64), keyframe: true, data: unit });
            }
        }
    }
}

impl Demuxer for TsDemuxer {
    fn tracks(&self) -> &[DemuxTrack] {
        &self.tracks
    }

    fn next_packet(&mut self) -> MResult<Option<Packet>> {
        loop {
            if let Some(p) = self.out.pop_front() {
                return Ok(Some(p));
            }
            if self.done {
                return Ok(None);
            }
            match self.packets.next(&mut self.reader).map_err(|e| e.in_container(self.container))? {
                Some((at, p)) => {
                    self.transport.feed(at, &p);
                    while let Some(pes) = self.transport.out.pop_front() {
                        self.take_pes(pes);
                    }
                }
                None => {
                    self.flush();
                    self.done = true;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::path::{Path, PathBuf};
    use std::process::Command;

    use super::*;
    use crate::media::demux::MuxedTrack;
    use crate::media::mp4_demux::tests::{Json, Rng, VecSource, all_packets, baseline, fixtures, open_fixture, open_path};
    use crate::media::mp4_mux;

    const FIXTURE: &str = "ts-h264-aac.ts";

    fn fixture(name: &str) -> Vec<u8> {
        fs::read(fixtures().join(name)).unwrap()
    }

    fn open_bytes(bytes: Vec<u8>) -> MResult<TsDemuxer> {
        TsDemuxer::open(Box::new(VecSource(bytes)), MediaLimits::DEFAULT)
    }

    fn read_all(bytes: Vec<u8>) -> (Vec<DemuxTrack>, Vec<Packet>) {
        let mut d = open_bytes(bytes).unwrap_or_else(|e| panic!("{e}"));
        let packets = all_packets(&mut d).unwrap();
        (d.tracks().to_vec(), packets)
    }

    fn of_track(packets: &[Packet], track: usize) -> Vec<&Packet> {
        packets.iter().filter(|p| p.track == track).collect()
    }

    /// A file under the temporary folder, removed when dropped (also when a test fails).
    struct Temp(PathBuf);

    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = fs::remove_file(&self.0);
        }
    }

    impl AsRef<Path> for Temp {
        fn as_ref(&self) -> &Path {
            &self.0
        }
    }

    impl std::ops::Deref for Temp {
        type Target = Path;
        fn deref(&self) -> &Path {
            &self.0
        }
    }

    fn scratch(name: &str) -> Temp {
        Temp(std::env::temp_dir().join(format!("ks-ts-demux-{}-{name}", std::process::id())))
    }

    // ----- A small transport stream writer for the synthetic inputs (our own code) -----

    #[derive(Default)]
    struct TsWriter {
        out: Vec<u8>,
        cc: HashMap<u16, u8>,
    }

    fn ts_field(t: i64, prefix: u8) -> [u8; 5] {
        let t = t.rem_euclid(WRAP);
        [
            (prefix << 4) | (((t >> 29) & 0x0E) as u8) | 1,
            (t >> 22) as u8,
            (((t >> 14) & 0xFE) as u8) | 1,
            (t >> 7) as u8,
            (((t << 1) & 0xFE) as u8) | 1,
        ]
    }

    impl TsWriter {
        /// `data` in packets of `pid`, the first with payload_unit_start_indicator, the last
        /// filled with adaptation-field stuffing.
        fn packets(&mut self, pid: u16, data: &[u8]) {
            let mut at = 0;
            let mut first = true;
            while at < data.len() || first {
                let n = (data.len() - at).min(184);
                let cc = self.cc.entry(pid).or_insert(0);
                let c = *cc;
                *cc = (c + 1) & 15;
                let mut p = vec![SYNC, (if first { 0x40 } else { 0 }) | (pid >> 8) as u8, pid as u8];
                if n == 184 {
                    p.push(0x10 | c);
                } else {
                    p.push(0x30 | c);
                    let af = 183 - n;
                    p.push(af as u8);
                    if af > 0 {
                        p.push(0);
                        p.extend(std::iter::repeat_n(0xFF, af - 1));
                    }
                }
                p.extend_from_slice(&data[at..at + n]);
                assert_eq!(p.len(), PACKET);
                self.out.extend(p);
                at += n;
                first = false;
            }
        }

        fn section(&mut self, pid: u16, body: &[u8]) {
            let mut s = body.to_vec();
            let crc = crc32(&s);
            s.extend(crc.to_be_bytes());
            let mut d = vec![0u8];
            d.extend(s);
            self.packets(pid, &d);
        }

        fn pat(&mut self, pmt_pid: u16) {
            self.section(0, &[0x00, 0xB0, 13, 0, 1, 0xC1, 0, 0, 0, 1, 0xE0 | (pmt_pid >> 8) as u8, pmt_pid as u8]);
        }

        /// (stream_type, PID, ES descriptors).
        fn pmt(&mut self, pmt_pid: u16, streams: &[(u8, u16, Vec<u8>)]) {
            let mut loops = Vec::new();
            for (st, pid, desc) in streams {
                loops.extend([*st, 0xE0 | (pid >> 8) as u8, *pid as u8, 0xF0 | (desc.len() >> 8) as u8, desc.len() as u8]);
                loops.extend(desc);
            }
            let len = 9 + loops.len() + 4;
            let pcr = streams.first().map_or(0x1FFF, |s| s.1);
            let mut body = vec![0x02, 0xB0 | (len >> 8) as u8, len as u8, 0, 1, 0xC1, 0, 0, 0xE0 | (pcr >> 8) as u8, pcr as u8, 0xF0, 0];
            body.extend(loops);
            self.section(pmt_pid, &body);
        }

        fn pes(&mut self, pid: u16, stream_id: u8, pts: Option<i64>, dts: Option<i64>, data: &[u8], bounded: bool) {
            let mut header = Vec::new();
            match (pts, dts) {
                (Some(p), Some(d)) => {
                    header.extend(ts_field(p, 3));
                    header.extend(ts_field(d, 1));
                }
                (Some(p), None) => header.extend(ts_field(p, 2)),
                _ => {}
            }
            let flags = match (pts, dts) {
                (Some(_), Some(_)) => 0xC0,
                (Some(_), None) => 0x80,
                _ => 0,
            };
            let len = if bounded { 3 + header.len() + data.len() } else { 0 };
            let mut pes = vec![0, 0, 1, stream_id, (len >> 8) as u8, len as u8, 0x80, flags, header.len() as u8];
            pes.extend(header);
            pes.extend_from_slice(data);
            self.packets(pid, &pes);
        }
    }

    fn adts_header(asc: &[u8], payload: usize) -> [u8; 7] {
        let aot = asc[0] >> 3;
        let sf = ((asc[0] & 7) << 1) | (asc[1] >> 7);
        let ch = (asc[1] >> 3) & 0x0F;
        let len = payload + 7;
        [
            0xFF,
            0xF1,
            ((aot - 1) << 6) | (sf << 2) | (ch >> 2),
            ((ch & 3) << 6) | ((len >> 11) & 3) as u8,
            (len >> 3) as u8,
            (((len & 7) << 5) as u8) | 0x1F,
            0xFC,
        ]
    }

    /// The parameter sets in an `avcC` or `hvcC` record (layout as SOURCES-ts.md records).
    fn record_sets(config: &CodecConfig) -> Vec<(u8, Vec<u8>)> {
        let mut out = Vec::new();
        match config {
            CodecConfig::Avc(b) => {
                let mut at = 6;
                for count in [b[5] & 31] {
                    for _ in 0..count {
                        let n = u16::from_be_bytes([b[at], b[at + 1]]) as usize;
                        out.push((7, b[at + 2..at + 2 + n].to_vec()));
                        at += 2 + n;
                    }
                }
                let count = b[at];
                at += 1;
                for _ in 0..count {
                    let n = u16::from_be_bytes([b[at], b[at + 1]]) as usize;
                    out.push((8, b[at + 2..at + 2 + n].to_vec()));
                    at += 2 + n;
                }
            }
            CodecConfig::Hevc(b) => {
                let mut at = 23;
                for _ in 0..b[22] {
                    let kind = b[at] & 0x3F;
                    let count = u16::from_be_bytes([b[at + 1], b[at + 2]]);
                    at += 3;
                    for _ in 0..count {
                        let n = u16::from_be_bytes([b[at], b[at + 1]]) as usize;
                        out.push((kind, b[at + 2..at + 2 + n].to_vec()));
                        at += 2 + n;
                    }
                }
            }
            other => panic!("not a video record: {other:?}"),
        }
        out
    }

    /// An MP4 fixture's H.264 or H.265 video and AAC audio rewritten as a transport stream the
    /// way a segmenter writes it (AUD, parameter sets before keyframes, ADTS), times moved by
    /// `offset` (90 kHz).
    fn ts_from_mp4(name: &str, offset: i64) -> Vec<u8> {
        let mut d = open_fixture(name);
        let tracks = d.tracks().to_vec();
        let packets = all_packets(&mut d).unwrap();
        let mut w = TsWriter::default();
        let mut streams = Vec::new();
        for (i, t) in tracks.iter().enumerate() {
            let pid = 0x100 + i as u16;
            match &t.config {
                CodecConfig::Avc(_) => streams.push((0x1B, pid, Vec::new())),
                CodecConfig::Hevc(_) => streams.push((0x24, pid, Vec::new())),
                CodecConfig::Aac(_) => streams.push((0x0F, pid, vec![0x0A, 4, b'h', b'i', b'n', 0])),
                other => panic!("{name}: {other:?}"),
            }
        }
        w.pat(0x1000);
        w.pmt(0x1000, &streams);
        /// (sort key, track, pts, dts, elementary stream bytes).
        type Unit = (i64, usize, Option<i64>, Option<i64>, Vec<u8>);
        let mut units: Vec<Unit> = Vec::new();
        for p in &packets {
            let t = &tracks[p.track];
            let to90 = |v: i64| offset + v * CLOCK / t.timescale as i64;
            match &t.config {
                CodecConfig::Avc(_) | CodecConfig::Hevc(_) => {
                    let hevc = matches!(t.config, CodecConfig::Hevc(_));
                    let mut es: Vec<u8> = if hevc { vec![0, 0, 0, 1, 0x46, 0x01, 0x50] } else { vec![0, 0, 0, 1, 0x09, 0xF0] };
                    if p.keyframe {
                        for (_, n) in record_sets(&t.config).into_iter().filter(|(k, _)| matches!(k, 7 | 8 | 32..=34)) {
                            es.extend([0, 0, 0, 1]);
                            es.extend(n);
                        }
                    }
                    let mut at = 0;
                    while at + 4 <= p.data.len() {
                        let n = u32::from_be_bytes(p.data[at..at + 4].try_into().unwrap()) as usize;
                        es.extend([0, 0, 1]);
                        es.extend(&p.data[at + 4..at + 4 + n]);
                        at += 4 + n;
                    }
                    let (pts, dts) = (to90(p.pts), to90(p.dts));
                    units.push((dts, p.track, Some(pts), (dts != pts).then_some(dts), es));
                }
                CodecConfig::Aac(asc) => {
                    let mut es = adts_header(asc, p.data.len()).to_vec();
                    es.extend(&p.data);
                    units.push((to90(p.pts), p.track, Some(to90(p.pts)), None, es));
                }
                _ => unreachable!(),
            }
        }
        units.sort_by_key(|u| u.0);
        for (_, track, pts, dts, es) in units {
            let video = tracks[track].kind == TrackType::Video;
            w.pes(0x100 + track as u16, if video { 0xE0 } else { 0xC0 }, pts, dts, &es, !video);
        }
        w.out
    }

    // ----- (a) The committed fixture against its baseline and its MP4 twin -----

    #[test]
    fn reads_the_fixture_like_its_baseline() {
        let (tracks, packets) = read_all(fixture(FIXTURE));
        let base = baseline(FIXTURE);
        let expected = base.get("tracks").unwrap().arr();
        assert_eq!(tracks.len(), expected.len());
        let video = &tracks[0];
        assert_eq!((video.kind, video.codec, video.timescale), (TrackType::Video, CodecId::H264, 90_000));
        assert_eq!((video.width, video.height), (128, 96));
        let audio = &tracks[1];
        assert_eq!((audio.kind, audio.codec, audio.sample_rate, audio.channels), (TrackType::Audio, CodecId::Aac, 44_100, 2));
        assert_eq!(audio.timescale, 44_100);
        for (k, e) in expected.iter().enumerate() {
            let got = of_track(&packets, k);
            let count = e.get("packetCount").and_then(Json::num).unwrap() as usize;
            let keys = e.get("keyframeCount").and_then(Json::num).unwrap() as usize;
            assert_eq!(got.len(), count, "track {k}: packets");
            assert_eq!(got.iter().filter(|p| p.keyframe).count(), keys, "track {k}: keyframes");
        }
        // ffprobe counts the ADTS headers in the audio payload; we strip them (7 octets each).
        let aac_bytes: usize = of_track(&packets, 1).iter().map(|p| p.data.len() + 7).sum();
        assert_eq!(aac_bytes as f64, expected[1].get("payloadBytes").and_then(Json::num).unwrap());
        // Start alignment: the baseline's per-track start times, relative to the earliest.
        let start = |k: usize| expected[k].get("startTimeUs").and_then(Json::num).unwrap() as i64;
        let first = |k: usize| of_track(&packets, k)[0].pts * 1_000_000 / tracks[k].timescale as i64;
        assert_eq!(first(1), 0);
        assert!((first(0) - (start(0) - start(1))).abs() <= 12, "video starts {} us after audio", first(0));
        for k in 0..2 {
            let t = of_track(&packets, k);
            assert!(t.windows(2).all(|w| w[1].dts > w[0].dts), "track {k}: dts increase");
        }
        let audio_packets = of_track(&packets, 1);
        assert!(audio_packets.windows(2).all(|w| w[1].pts - w[0].pts == 1024));
        assert!(audio_packets.iter().all(|p| p.duration == Some(1024)));
    }

    #[test]
    fn configs_and_samples_equal_the_mp4_twin() {
        let (tracks, packets) = read_all(fixture(FIXTURE));
        let mut twin = open_fixture("mp4-h264-aac-faststart.mp4");
        let twin_tracks = twin.tracks().to_vec();
        let twin_packets = all_packets(&mut twin).unwrap();
        let tv = twin_tracks.iter().position(|t| t.kind == TrackType::Video).unwrap();
        let ta = twin_tracks.iter().position(|t| t.kind == TrackType::Audio).unwrap();
        // The avcC built from the in-band SPS and PPS is the encoder's own, byte for byte.
        assert_eq!(tracks[0].config, twin_tracks[tv].config);
        // The AudioSpecificConfig: the MP4's has 3 more octets (sync extension 0x2B7, SBR not
        // present), which ADTS cannot carry; the 2 octets ADTS gives are equal.
        let (CodecConfig::Aac(ours), CodecConfig::Aac(theirs)) = (&tracks[1].config, &twin_tracks[ta].config) else { panic!() };
        assert_eq!(ours.as_slice(), &[0x12, 0x10]);
        assert_eq!(ours.as_slice(), &theirs[..2]);
        // Same encoder: the access units equal the MP4's samples once AUDs and the repeated
        // SPS/PPS are left out; the AAC frames equal its samples too.
        for (k, t) in [(0, tv), (1, ta)] {
            let ours = of_track(&packets, k);
            let theirs = of_track(&twin_packets, t);
            assert_eq!(ours.len(), theirs.len());
            for (a, b) in ours.iter().zip(&theirs) {
                assert_eq!(a.data, b.data, "track {k}");
                assert_eq!(a.keyframe, b.keyframe, "track {k}");
            }
        }
    }

    // ----- (b) End to end with the MP4 writer, and the ffprobe/ffmpeg oracle -----

    fn remux(bytes: Vec<u8>, name: &str) -> (Temp, Vec<MuxedTrack>) {
        let d = open_bytes(bytes).unwrap_or_else(|e| panic!("{name}: {e}"));
        let mut inputs: Vec<Box<dyn Demuxer>> = vec![Box::new(d)];
        let out = scratch(name);
        let muxed = mp4_mux::write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap_or_else(|e| panic!("{name}: {e}"));
        (out, muxed)
    }

    fn have(tool: &str) -> bool {
        Command::new(tool).arg("-version").output().is_ok_and(|o| o.status.success())
    }

    /// ffprobe and ffmpeg run as programs, when installed: the streams, their frame counts, and
    /// a full decode with no error.
    fn oracle(out: &Path, muxed: &[MuxedTrack], names: &[&str]) {
        if !have("ffprobe") || !have("ffmpeg") {
            eprintln!("ffprobe/ffmpeg not found: oracle skipped");
            return;
        }
        let probe = Command::new("ffprobe").args(["-v", "error", "-show_streams", "-of", "json"]).arg(out).output().unwrap();
        assert!(probe.status.success() && probe.stderr.is_empty(), "ffprobe: {}", String::from_utf8_lossy(&probe.stderr));
        let json = Json::parse(&String::from_utf8_lossy(&probe.stdout));
        let streams = json.get("streams").unwrap().arr();
        assert_eq!(streams.len(), muxed.len());
        for ((s, m), name) in streams.iter().zip(muxed).zip(names) {
            assert_eq!(s.get("codec_name").and_then(Json::str), Some(*name));
            let frames: u64 = s.get("nb_frames").and_then(Json::str).unwrap().parse().unwrap();
            assert_eq!(frames, m.packets, "{name}: nb_frames");
        }
        let decode = Command::new("ffmpeg").args(["-v", "error", "-i"]).arg(out).args(["-f", "null", "-"]).output().unwrap();
        assert!(decode.status.success() && decode.stderr.is_empty(), "ffmpeg: {}", String::from_utf8_lossy(&decode.stderr));
    }

    /// The first presentation time of each track of an MP4 we wrote, in seconds.
    fn starts(path: &Path) -> Vec<f64> {
        let mut d = open_path(path).unwrap();
        let tracks = d.tracks().to_vec();
        let packets = all_packets(&mut d).unwrap();
        (0..tracks.len())
            .map(|k| {
                let first = of_track(&packets, k).iter().map(|p| p.pts).min().unwrap();
                first as f64 / tracks[k].timescale as f64
            })
            .collect()
    }

    #[test]
    fn remuxes_the_fixture_to_mp4() {
        let (tracks, packets) = read_all(fixture(FIXTURE));
        let (out, muxed) = remux(fixture(FIXTURE), "fixture.mp4");
        assert_eq!(muxed.len(), 2);
        let mut d = open_path(&out).unwrap();
        let back = all_packets(&mut d).unwrap();
        assert_eq!(d.tracks().len(), 2);
        for k in 0..2 {
            let (a, b) = (of_track(&packets, k), of_track(&back, k));
            assert_eq!(a.len(), b.len());
            assert_eq!(muxed[k].packets as usize, a.len());
            for (x, y) in a.iter().zip(&b) {
                assert_eq!((&x.data, x.keyframe), (&y.data, y.keyframe));
            }
            assert_eq!(d.tracks()[k].config, tracks[k].config);
        }
        // A/V start alignment survives: video starts 1024 samples (the AAC priming in the TS
        // timeline) after audio.
        let s = starts(&out);
        assert!(s[1].abs() < 1e-6, "audio starts at {}", s[1]);
        assert!((s[0] - 1024.0 / 44_100.0).abs() < 0.001, "video starts at {}", s[0]);
        oracle(&out, &muxed, &["h264", "aac"]);
    }

    #[test]
    fn hevc_with_bframes_and_hvcc() {
        // H.265 from our MP4 fixture, written as TS by our own test writer.
        let ts = ts_from_mp4("mp4-hevc-aac.mp4", 900_000);
        let (tracks, packets) = read_all(ts.clone());
        let mut twin = open_fixture("mp4-hevc-aac.mp4");
        let twin_tracks = twin.tracks().to_vec();
        let twin_packets = all_packets(&mut twin).unwrap();
        assert_eq!(tracks[0].codec, CodecId::Hevc);
        assert_eq!((tracks[0].width, tracks[0].height), (twin_tracks[0].width, twin_tracks[0].height));
        assert_eq!(tracks[1].language.as_deref(), Some("hin"));
        let (CodecConfig::Hevc(ours), CodecConfig::Hevc(theirs)) = (&tracks[0].config, &twin_tracks[0].config) else { panic!() };
        // The record's fixed part equals the encoder's; its arrays hold the same VPS, SPS and
        // PPS (the encoder's record also carries an SEI array, which TS carries in-band).
        assert_eq!(ours[..22], theirs[..22]);
        let sets = |c: &CodecConfig| record_sets(c).into_iter().filter(|(t, _)| (32..=34).contains(t)).collect::<Vec<_>>();
        assert_eq!(record_sets(&tracks[0].config), sets(&twin_tracks[0].config));
        assert_eq!(ours[22], 3);
        for k in 0..2 {
            let (a, b) = (of_track(&packets, k), of_track(&twin_packets, k));
            assert_eq!(a.len(), b.len(), "track {k}");
            for (i, (x, y)) in a.iter().zip(&b).enumerate() {
                assert!(x.data == y.data, "track {k} packet {i}: {} against {} octets", x.data.len(), y.data.len());
                assert_eq!(x.keyframe, y.keyframe, "track {k}");
            }
        }
        let (out, muxed) = remux(ts, "hevc.mp4");
        oracle(&out, &muxed, &["hevc", "aac"]);
    }

    #[test]
    fn h264_bframes_keep_their_composition_offsets() {
        let name = "mp4-h264-bframes-editlist.mp4";
        let (tracks, packets) = read_all(ts_from_mp4(name, 0));
        let mut twin = open_fixture(name);
        let twin_tracks = twin.tracks().to_vec();
        let twin_packets = all_packets(&mut twin).unwrap();
        let tv = twin_tracks.iter().position(|t| t.kind == TrackType::Video).unwrap();
        let ours = of_track(&packets, 0);
        let theirs = of_track(&twin_packets, tv);
        assert_eq!(ours.len(), theirs.len());
        let scale = twin_tracks[tv].timescale as f64;
        for (a, b) in ours.iter().zip(&theirs) {
            assert_eq!(a.data, b.data);
            let ours_offset = (a.pts - a.dts) as f64 / 90_000.0;
            let theirs_offset = (b.pts - b.dts) as f64 / scale;
            assert!((ours_offset - theirs_offset).abs() < 2.0 / 90_000.0);
        }
        assert!(ours.iter().any(|p| p.pts != p.dts));
        assert_eq!(tracks[0].config, twin_tracks[tv].config);
        let (out, muxed) = remux(ts_from_mp4(name, 0), "bframes.mp4");
        oracle(&out, &muxed, &["h264", "aac"]);
    }

    // ----- (c) The 33-bit wrap -----

    /// The fixture with every PTS and DTS moved by `shift` (mod 2^33).
    fn shift_times(bytes: &[u8], shift: i64) -> Vec<u8> {
        let mut out = bytes.to_vec();
        for p in out.as_chunks_mut::<PACKET>().0 {
            if p[1] & 0x40 == 0 || p[3] & 0x10 == 0 {
                continue;
            }
            let off = if p[3] & 0x20 != 0 { 5 + p[4] as usize } else { 4 };
            let pes = &mut p[off..];
            if pes.len() < 19 || pes[0..3] != [0, 0, 1] || pes[3] < 0xBD {
                continue;
            }
            let flags = pes[7] >> 6;
            if flags & 2 != 0 {
                let t = timestamp(&pes[9..14]) + shift;
                pes[9..14].copy_from_slice(&ts_field(t, if flags == 3 { 3 } else { 2 }));
            }
            if flags == 3 {
                let t = timestamp(&pes[14..19]) + shift;
                pes[14..19].copy_from_slice(&ts_field(t, 1));
            }
        }
        out
    }

    #[test]
    fn timestamps_cross_the_33_bit_wrap() {
        let original = fixture(FIXTURE);
        let (_, want) = read_all(original.clone());
        // The first audio PTS is 1.4 s (126000); put it half a second before the wrap.
        let shifted = shift_times(&original, WRAP - 126_000 - 45_000);
        assert_ne!(shifted, original);
        let (_, got) = read_all(shifted);
        assert_eq!(got, want);
        for k in 0..2 {
            assert!(of_track(&got, k).windows(2).all(|w| w[1].dts > w[0].dts));
        }
        // And on a longer synthetic stream that starts 0.2 s before the wrap.
        let (_, wrapped) = read_all(ts_from_mp4("mp4-h264-aac-faststart.mp4", WRAP - 18_000));
        let (_, plain) = read_all(ts_from_mp4("mp4-h264-aac-faststart.mp4", 0));
        assert_eq!(wrapped, plain);
    }

    // ----- AC-3 and E-AC-3 (synthetic sync frames; only headers matter to a remux) -----

    fn ac3_frame(fscod: u8, code: usize, acmod: u8, lfe: bool, mark: u8) -> Vec<u8> {
        let words = AC3_WORDS[code][2 - fscod as usize] as usize;
        let mut f = vec![0u8; words * 2];
        let mut w = BitWriter::default();
        w.put(0x0B77, 16);
        w.put(0, 16);
        w.put(fscod as u32, 2);
        w.put(code as u32, 6);
        w.put(8, 5); // bsid
        w.put(0, 3); // bsmod
        w.put(acmod as u32, 3);
        if acmod & 1 != 0 && acmod != 1 {
            w.put(0, 2);
        }
        if acmod & 4 != 0 {
            w.put(0, 2);
        }
        if acmod == 2 {
            w.put(0, 2);
        }
        w.put(lfe as u32, 1);
        let head = w.finish();
        f[..head.len()].copy_from_slice(&head);
        f[20] = mark;
        f
    }

    fn eac3_frame(strmtyp: u8, frmsiz: u32, acmod: u8, lfe: bool, chanmap: Option<u16>, bsmod: u8) -> Vec<u8> {
        let mut w = BitWriter::default();
        w.put(0x0B77, 16);
        w.put(strmtyp as u32, 2);
        w.put(0, 3); // substreamid
        w.put(frmsiz, 11);
        w.put(0, 2); // fscod: 48 kHz
        w.put(3, 2); // numblkscod: 6 blocks
        w.put(acmod as u32, 3);
        w.put(lfe as u32, 1);
        w.put(16, 5); // bsid
        w.put(31, 5); // dialnorm
        w.put(0, 1); // compre
        if strmtyp == 1 {
            w.put(chanmap.is_some() as u32, 1);
            if let Some(m) = chanmap {
                w.put(m as u32, 16);
            }
        }
        w.put(0, 1); // mixmdate
        w.put(1, 1); // infomdate
        w.put(bsmod as u32, 3);
        let mut f = w.finish();
        f.resize((frmsiz as usize + 1) * 2, 0);
        f
    }

    /// One audio stream: the frames' bytes cut into PES of `chunk` octets, each PES with the
    /// time of the first frame that starts in it (none when no frame starts in it).
    fn audio_ts(stream_type: u8, descriptors: Vec<u8>, frames: &[Vec<u8>], samples: i64, chunk: usize) -> Vec<u8> {
        let mut w = TsWriter::default();
        w.pat(0x1000);
        w.pmt(0x1000, &[(stream_type, 0x101, descriptors)]);
        let mut starts = Vec::new();
        let mut all = Vec::new();
        for f in frames {
            starts.push(all.len());
            all.extend_from_slice(f);
        }
        for (k, piece) in all.chunks(chunk).enumerate() {
            let (from, to) = (k * chunk, k * chunk + piece.len());
            let pts = starts.iter().position(|&s| s >= from && s < to).map(|i| 90_000 + i as i64 * samples * 90_000 / 48_000);
            w.pes(0x101, 0xBD, pts, None, piece, true);
        }
        w.out
    }

    #[test]
    fn ac3_frames_split_across_pes() {
        let frames: Vec<Vec<u8>> = (0..10).map(|i| ac3_frame(0, 18, 7, true, i)).collect(); // 160 kbit/s, 5.1
        for (st, desc) in [(0x81, Vec::new()), (0x06, vec![0x05, 4, b'A', b'C', b'-', b'3']), (0x06, vec![0x6A, 1, 0])] {
            let (tracks, packets) = read_all(audio_ts(st, desc, &frames, 1536, 1000));
            assert_eq!(tracks.len(), 1);
            let t = &tracks[0];
            assert_eq!((t.codec, &t.config, t.sample_rate, t.channels, t.timescale), (CodecId::Ac3, &CodecConfig::Ac3(None), 48_000, 6, 48_000));
            assert_eq!(packets.len(), 10);
            for (i, p) in packets.iter().enumerate() {
                assert_eq!(p.data, frames[i]);
                assert_eq!((p.pts, p.dts, p.duration, p.keyframe), (i as i64 * 1536, i as i64 * 1536, Some(1536), true));
            }
        }
        // The frame size table at the other rates (Table 4.13): 44.1 kHz pads odd codes.
        assert_eq!(sync_frame(&ac3_frame(1, 19, 2, false, 0)).unwrap().length, 349 * 2);
        assert_eq!(sync_frame(&ac3_frame(2, 37, 1, false, 0)).unwrap().length, 1920 * 2);
        let (out, muxed) = remux(audio_ts(0x81, Vec::new(), &frames, 1536, 1000), "ac3.mp4");
        let back = open_path(&out).unwrap();
        assert!(matches!(&back.tracks()[0].config, CodecConfig::Ac3(Some(d)) if d.len() == 3));
        assert_eq!(muxed[0].packets, 10);
    }

    #[test]
    fn eac3_access_units_and_dec3() {
        // 5.1 independent substream plus a dependent one carrying Lrs/Rrs: 7.1.
        let mut frames = Vec::new();
        let mut units = Vec::new();
        for _ in 0..6 {
            let ind = eac3_frame(0, 767, 7, true, None, 2);
            let dep = eac3_frame(1, 255, 2, false, Some(0x0200), 0);
            units.push([ind.clone(), dep.clone()].concat());
            frames.push(ind);
            frames.push(dep);
        }
        // Stream type 0x81 (AC-3) on E-AC-3 frames: the frames decide.
        for (st, desc) in [(0x87, Vec::new()), (0x06, vec![0x7A, 1, 0]), (0x81, Vec::new())] {
            let mut w = TsWriter::default();
            w.pat(0x1000);
            w.pmt(0x1000, &[(st, 0x101, desc)]);
            for (i, u) in units.iter().enumerate() {
                w.pes(0x101, 0xBD, Some(90_000 + i as i64 * 2880), None, u, true);
            }
            let (tracks, packets) = read_all(w.out);
            let t = &tracks[0];
            // data_rate 512, one independent substream: fscod 0, bsid 16, bsmod 2, acmod 7,
            // lfeon 1, one dependent substream with chan_loc Lrs/Rrs (bit 1).
            assert_eq!(t.config, CodecConfig::Eac3(Some(vec![0x10, 0x00, 0x20, 0x2F, 0x02, 0x02])));
            assert_eq!((t.codec, t.channels, t.sample_rate), (CodecId::Eac3, 8, 48_000));
            assert_eq!(packets.len(), 6);
            for (i, p) in packets.iter().enumerate() {
                assert_eq!(p.data, units[i]);
                assert_eq!((p.pts, p.duration), (i as i64 * 1536, Some(1536)));
            }
        }
        let plain = eac3_frame(0, 383, 2, false, None, 0);
        let (tracks, _) = read_all(audio_ts(0x87, Vec::new(), &[plain.clone(), plain.clone(), plain], 1536, 768));
        assert_eq!(tracks[0].config, CodecConfig::Eac3(Some(vec![0x06, 0x00, 0x20, 0x04, 0x00])));
        assert_eq!(tracks[0].channels, 2);
    }

    // ----- (d) Hostile input -----

    fn read_everything(bytes: Vec<u8>) -> Option<usize> {
        let mut d = open_bytes(bytes).ok()?;
        let mut n = 0;
        while let Ok(Some(_)) = d.next_packet() {
            n += 1;
            assert!(n < 1_000_000, "runaway");
        }
        Some(n)
    }

    fn counts(packets: &[Packet]) -> (usize, usize) {
        (of_track(packets, 0).len(), of_track(packets, 1).len())
    }

    #[test]
    fn truncated_streams_fail_or_end_cleanly() {
        let original = fixture(FIXTURE);
        assert!(open_bytes(Vec::new()).is_err_and(|e| e.reason == Reason::UnknownFormat));
        // SDT and PAT only: the PMT is missing.
        let e = open_bytes(original[..2 * PACKET].to_vec()).err().unwrap();
        assert_eq!(e.reason, Reason::Malformed);
        assert_eq!(e.container, ContainerFormat::MpegTs);
        for cut in [3 * PACKET, 5 * PACKET + 77, original.len() / 2, original.len() - 100] {
            let n = read_everything(original[..cut].to_vec());
            assert!(n.is_none_or(|n| n < 57), "cut {cut}: {n:?}");
        }
        assert_eq!(read_everything(original.clone()), Some(57));
    }

    #[test]
    fn garbage_between_packets_is_skipped() {
        let original = fixture(FIXTURE);
        let mut bytes = Vec::new();
        for (i, p) in original.chunks(PACKET).enumerate() {
            bytes.extend_from_slice(p);
            if i % 7 == 3 {
                // Garbage, with stray sync bytes that do not repeat at the packet pitch.
                bytes.extend((0..61u8).map(|b| if b % 20 == 0 { SYNC } else { b.wrapping_mul(13) | 1 }));
            }
        }
        let (tracks, packets) = read_all(bytes);
        let (_, want) = read_all(original.clone());
        assert_eq!(tracks.len(), 2);
        assert_eq!(packets, want);
        // Garbage at the start too.
        let mut lead = vec![0xA5u8; 1000];
        lead.extend(&original);
        assert_eq!(read_all(lead).1, want);
    }

    #[test]
    fn m2ts_192_octet_packets() {
        let original = fixture(FIXTURE);
        let mut bytes = Vec::new();
        for (i, p) in original.chunks(PACKET).enumerate() {
            bytes.extend((i as u32 * 1000).to_be_bytes());
            bytes.extend_from_slice(p);
        }
        let d = open_bytes(bytes.clone()).unwrap();
        assert_eq!(d.container(), ContainerFormat::M2ts);
        assert_eq!(read_all(bytes).1, read_all(original).1);
    }

    #[test]
    fn continuity_errors_drop_only_the_damaged_pes() {
        let original = fixture(FIXTURE);
        let (_, want) = read_all(original.clone());
        // Leave out one video packet in the middle of a PES (not its first).
        let packets: Vec<&[u8]> = original.chunks(PACKET).collect();
        let pid = |p: &[u8]| (((p[1] & 0x1F) as u16) << 8) | p[2] as u16;
        let victim = packets
            .iter()
            .enumerate()
            .filter(|(_, p)| pid(p) == 0x100 && p[1] & 0x40 == 0)
            .map(|(i, _)| i)
            .nth(20)
            .unwrap();
        let bytes: Vec<u8> = packets.iter().enumerate().filter(|(i, _)| *i != victim).flat_map(|(_, p)| p.iter().copied()).collect();
        let (_, got) = read_all(bytes);
        assert_eq!(counts(&got), (counts(&want).0 - 1, counts(&want).1));
        // A counter jump on the first packet of a PES (joined segments) loses nothing.
        let mut jumped = original.clone();
        let first_of_pes = packets.iter().enumerate().filter(|(_, p)| pid(p) == 0x100 && p[1] & 0x40 != 0).map(|(i, _)| i).nth(5).unwrap();
        for (i, p) in packets.iter().enumerate().skip(first_of_pes) {
            if pid(p) == 0x100 {
                let at = i * PACKET + 3;
                jumped[at] = (jumped[at] & 0xF0) | ((jumped[at] + 5) & 0x0F);
            }
        }
        assert!(read_all(jumped).1 == want, "a counter jump at a PES start lost data");
        // A transport_error_indicator drops its PES the same way.
        let mut flagged = original.clone();
        flagged[victim * PACKET + 1] |= 0x80;
        assert_eq!(counts(&read_all(flagged).1), (counts(&want).0 - 1, counts(&want).1));
        // A repeated packet (same continuity_counter) is a duplicate and is ignored.
        let mut dup = Vec::new();
        for (i, p) in packets.iter().enumerate() {
            dup.extend_from_slice(p);
            if i == victim {
                dup.extend_from_slice(p);
            }
        }
        assert!(read_all(dup).1 == want, "a duplicate packet changed the output");
    }

    #[test]
    fn program_tables_that_point_nowhere() {
        // A PAT whose PMT never comes.
        let mut w = TsWriter::default();
        w.pat(0x200);
        w.pes(0x101, 0xC0, Some(0), None, &[1, 2, 3], true);
        assert_eq!(open_bytes(w.out).err().unwrap().reason, Reason::Malformed);
        // A PMT whose video PID carries nothing: the stream is left out, the audio stays.
        let frames: Vec<Vec<u8>> = (0..3).map(|i| ac3_frame(0, 8, 2, false, i)).collect();
        let mut w = TsWriter::default();
        w.pat(0x1000);
        w.pmt(0x1000, &[(0x1B, 0x300, Vec::new()), (0x81, 0x101, Vec::new())]);
        for (i, f) in frames.iter().enumerate() {
            w.pes(0x101, 0xBD, Some(i as i64 * 2880), None, f, true);
        }
        let (tracks, packets) = read_all(w.out);
        assert_eq!((tracks.len(), tracks[0].codec, packets.len()), (1, CodecId::Ac3, 3));
        // Only streams that carry nothing.
        let mut w = TsWriter::default();
        w.pat(0x1000);
        w.pmt(0x1000, &[(0x1B, 0x300, Vec::new())]);
        assert_eq!(open_bytes(w.out).err().unwrap().reason, Reason::Malformed);
        // A PMT with a bad CRC is not read.
        let mut w = TsWriter::default();
        w.pat(0x1000);
        w.pmt(0x1000, &[(0x81, 0x101, Vec::new())]);
        let last = w.out.len() - PACKET;
        w.out[last + 5 + 12] ^= 0xFF;
        assert_eq!(open_bytes(w.out).err().unwrap().reason, Reason::Malformed);
        // Codecs we do not remux are refused, not dropped.
        let mut w = TsWriter::default();
        w.pat(0x1000);
        w.pmt(0x1000, &[(0x03, 0x101, Vec::new())]);
        assert_eq!(open_bytes(w.out).err().unwrap().reason, Reason::UnsupportedCodec);
        // Not a transport stream at all.
        assert_eq!(open_bytes(fixture("mp4-h264-aac.mp4")).err().unwrap().reason, Reason::UnknownFormat);
    }

    #[test]
    fn oversized_pes_is_bounded() {
        let limits = MediaLimits { max_element_bytes: 4096, ..MediaLimits::DEFAULT };
        let d = TsDemuxer::open(Box::new(VecSource(fixture(FIXTURE))), limits);
        // The 1765-octet keyframes fit; nothing grows past the bound or panics.
        let mut d = d.unwrap();
        assert!(all_packets(&mut d).is_ok());
        let limits = MediaLimits { max_element_bytes: 1000, ..MediaLimits::DEFAULT };
        if let Ok(mut d) = TsDemuxer::open(Box::new(VecSource(fixture(FIXTURE))), limits) {
            let p = all_packets(&mut d).unwrap();
            assert!(p.iter().all(|p| p.data.len() <= 1000));
        }
    }

    #[test]
    fn truncations_and_bit_flips_never_panic() {
        let inputs = [fixture(FIXTURE), ts_from_mp4("mp4-hevc-aac.mp4", 0)];
        let rounds = std::env::var("KS_TS_FUZZ_ROUNDS").ok().and_then(|r| r.parse().ok()).unwrap_or(300);
        for original in inputs {
            let mut rng = Rng(0x9E37_79B9_7F4A_7C15 ^ original.len() as u64);
            let mut opened = 0;
            for i in 0..rounds {
                let mut bytes = original.clone();
                if i % 3 == 0 {
                    bytes.truncate((rng.next() % original.len() as u64) as usize);
                } else {
                    let span = if i % 3 == 1 { (6 * PACKET).min(bytes.len()) } else { bytes.len() };
                    for _ in 0..1 + rng.next() % 8 {
                        let at = (rng.next() % span as u64) as usize;
                        bytes[at] ^= 1 << (rng.next() % 8);
                    }
                }
                opened += read_everything(bytes).is_some() as u32;
            }
            // Most damage leaves a readable stream: the loop reaches the packet code too.
            assert!(opened > rounds / 2, "only {opened} of {rounds} opened");
        }
    }

    #[test]
    fn recovery_points_without_idr() {
        // SEI: payloadType 6, size 1, recovery_frame_cnt 0 ('1'), then rbsp trailing bits.
        assert!(has_recovery_point(&[0x06, 0x06, 0x01, 0xC0, 0x80]));
        assert!(!has_recovery_point(&[0x06, 0x06, 0x01, 0x40, 0x80])); // recovery_frame_cnt 1
        assert!(!has_recovery_point(&[0x06, 0x05, 0x02, 0xFF]));
        // Non-IDR slices: first_mb_in_slice 0, slice_type 7 (I) or 5 (P).
        assert!(is_intra_slice(&[0x41, 0b1000_1000, 0]));
        assert!(!is_intra_slice(&[0x41, 0b1001_1000, 0]));
        // A stream of such pictures: the first one starts the track and is a keyframe.
        let sps = [0x67, 0x42, 0x00, 0x0A, 0xFB, 0xD0];
        let pps = [0x68, 0xCE, 0x38, 0x80];
        let mut w = TsWriter::default();
        w.pat(0x1000);
        w.pmt(0x1000, &[(0x1B, 0x100, Vec::new())]);
        for i in 0..4i64 {
            let mut es = vec![0, 0, 0, 1, 0x09, 0xF0, 0, 0, 0, 1];
            es.extend(sps);
            es.extend([0, 0, 0, 1]);
            es.extend(pps);
            if i % 2 == 1 {
                es.extend([0, 0, 1, 0x06, 0x06, 0x01, 0xC0, 0x80, 0, 0, 1, 0x41, 0b1000_1000, 0x10]);
            } else {
                es.extend([0, 0, 1, 0x41, 0b1001_1000, 0x10]);
            }
            w.pes(0x100, 0xE0, Some(i * 3600), None, &es, false);
        }
        let (tracks, packets) = read_all(w.out);
        assert_eq!((tracks[0].width, tracks[0].height), (16, 16));
        assert_eq!(packets.len(), 3, "the P picture before the first recovery point is dropped");
        assert_eq!(packets.iter().map(|p| p.keyframe).collect::<Vec<_>>(), [true, false, true]);
        assert_eq!(packets[0].pts, 3600);
    }

    #[test]
    fn parameter_set_parsers_reject_garbage() {
        for bad in [&[][..], &[0x67], &[0x67, 100, 0, 10, 0, 0, 0, 0], &[0x67, 100, 0, 10, 0xFF, 0xFF, 0xFF]] {
            let _ = parse_avc_sps(bad);
        }
        assert!(parse_hevc_sps(&[0x42, 0x01, 0x01]).is_err());
        assert_eq!(rbsp(&[0, 0, 3, 1, 0, 0, 3]), [0, 0, 1, 0, 0]);
        assert_eq!(nal_units(&[0, 0, 0, 1, 9, 0xF0, 0, 0, 1, 0x65, 1, 0, 0, 0, 0, 1, 0x41]), [&[9, 0xF0][..], &[0x65, 1], &[0x41]]);
        assert_eq!(crc32(&[]), 0xFFFF_FFFF);
    }

    /// A real file on the dev Mac: `KS_TS_IN=a.ts KS_TS_OUT=a.mp4 cargo test --release
    /// --features media remux_file_from_env -- --ignored --nocapture`.
    #[test]
    #[ignore]
    fn remux_file_from_env() {
        let input = PathBuf::from(std::env::var("KS_TS_IN").expect("KS_TS_IN"));
        let out = PathBuf::from(std::env::var("KS_TS_OUT").expect("KS_TS_OUT"));
        let started = std::time::Instant::now();
        let source = crate::media::source::FileSource::open(&input).unwrap();
        let d = TsDemuxer::open(Box::new(source), MediaLimits::DEFAULT).unwrap();
        eprintln!("{:?}", d.tracks().iter().map(|t| (t.codec, t.width, t.height, t.sample_rate, t.channels)).collect::<Vec<_>>());
        let mut inputs: Vec<Box<dyn Demuxer>> = vec![Box::new(d)];
        let muxed = mp4_mux::write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap();
        eprintln!("{muxed:?} in {:?}", started.elapsed());
        let names: Vec<&str> = muxed.iter().map(|m| match m.codec {
            CodecId::H264 => "h264",
            CodecId::Hevc => "hevc",
            CodecId::Aac => "aac",
            CodecId::Ac3 => "ac3",
            _ => "eac3",
        }).collect();
        oracle(&out, &muxed, &names);
    }

    // ----- Oracle-only: inputs encoded by the ffmpeg program, when installed -----

    /// Runs ffmpeg to make a TS in the temporary folder; `None` when ffmpeg is absent or cannot
    /// encode it (an encoder missing).
    fn ffmpeg_ts(name: &str, args: &[&str]) -> Option<Temp> {
        if !have("ffmpeg") {
            return None;
        }
        let out = scratch(name);
        let ok = Command::new("ffmpeg").args(["-v", "error", "-y"]).args(args).args(["-f", "mpegts"]).arg(&*out).output().ok()?;
        if !ok.status.success() {
            eprintln!("{name}: ffmpeg could not make it: {}", String::from_utf8_lossy(&ok.stderr));
            return None;
        }
        Some(out)
    }

    /// ffprobe's packet count per stream of a file.
    fn probe_counts(path: &Path) -> Vec<u64> {
        let o = Command::new("ffprobe")
            .args(["-v", "error", "-count_packets", "-show_entries", "stream=nb_read_packets", "-of", "json"])
            .arg(path)
            .output()
            .unwrap();
        let json = Json::parse(&String::from_utf8_lossy(&o.stdout));
        json.get("streams").unwrap().arr().iter().map(|s| s.get("nb_read_packets").and_then(Json::str).unwrap().parse().unwrap()).collect()
    }

    #[test]
    fn oracle_encoded_streams() {
        let sine = |rate: u32| format!("sine=frequency=440:sample_rate={rate}:duration=1");
        // AAC at every sampling frequency index ffmpeg's encoder takes: the rate table.
        for rate in [8000u32, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 64000, 88200, 96000] {
            let Some(ts) = ffmpeg_ts(&format!("aac-{rate}.ts"), &["-f", "lavfi", "-i", &sine(rate), "-c:a", "aac", "-b:a", "32k"]) else {
                return;
            };
            let (tracks, packets) = read_all(fs::read(&ts).unwrap());
            assert_eq!((tracks[0].sample_rate, tracks[0].channels), (rate, 1), "AAC at {rate}");
            assert_eq!(vec![packets.len() as u64], probe_counts(&ts), "AAC at {rate}");
        }
        // AC-3 at the three rates and a 44.1 kHz bit rate that pads frames; E-AC-3.
        for (codec, rate, bitrate, name) in
            [("ac3", 48000, "192k", "ac3"), ("ac3", 44100, "160k", "ac3"), ("ac3", 32000, "96k", "ac3"), ("eac3", 48000, "192k", "eac3")]
        {
            let file = format!("{codec}-{rate}.ts");
            let args = ["-f", "lavfi", "-i", &sine(rate), "-ac", "2", "-c:a", codec, "-b:a", bitrate];
            let Some(ts) = ffmpeg_ts(&file, &args) else { continue };
            let (tracks, packets) = read_all(fs::read(&ts).unwrap());
            assert_eq!((tracks[0].sample_rate, tracks[0].channels), (rate, 2), "{file}");
            assert_eq!(vec![packets.len() as u64], probe_counts(&ts), "{file}");
            let (out, muxed) = remux(fs::read(&ts).unwrap(), &format!("{file}.mp4"));
            oracle(&out, &muxed, &[name]);
        }
        // H.264 with B-frames and H.265, with AAC, as a segmenter would write them.
        let video = ["-f", "lavfi", "-i", "testsrc2=size=160x90:rate=25:duration=2"];
        for (name, codec, extra) in [("h264-b.ts", "libx264", &["-bf", "2"][..]), ("hevc.ts", "libx265", &["-x265-params", "log-level=error"][..])] {
            let mut args = video.to_vec();
            let s = sine(48000);
            args.extend(["-f", "lavfi", "-i", &s, "-c:v", codec, "-g", "12"]);
            args.extend(extra);
            args.extend(["-c:a", "aac", "-b:a", "48k"]);
            let Some(ts) = ffmpeg_ts(name, &args) else { continue };
            let (tracks, packets) = read_all(fs::read(&ts).unwrap());
            assert_eq!((tracks[0].width, tracks[0].height), (160, 90), "{name}");
            assert_eq!(vec![of_track(&packets, 0).len() as u64, of_track(&packets, 1).len() as u64], probe_counts(&ts), "{name}");
            let (out, muxed) = remux(fs::read(&ts).unwrap(), &format!("{name}.mp4"));
            oracle(&out, &muxed, &[if codec == "libx264" { "h264" } else { "hevc" }, "aac"]);
        }
    }
}
