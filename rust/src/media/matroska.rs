// spec: RFC 9559 (Matroska) §5.1 (Segment and its top-level children), §5.1.1 (SeekHead),
// §5.1.2 (Info), §5.1.4 (Tracks, TrackEntry, Video, Colour, Audio, ContentEncodings,
// BlockAdditionMapping), §5.1.8 (Tags); RFC 8794 §4-§7 (EBML); the Matroska Tags specification's
// statistics tag names (DURATION, NUMBER_OF_BYTES, BPS, NUMBER_OF_FRAMES); WebM container
// guidelines (DocType "webm"). The same walk and reading as media-core's `MatroskaProbe.kt`, so
// both give the same answer for the same file.

//! The probe of a Matroska or WebM file: EBML header, Info, Tracks and Tags, wherever they stand.

use std::collections::{HashMap, HashSet, VecDeque};

use super::codecs;
use super::ebml::{self, Element};
use super::error::{MResult, MediaLimits, Reason, fail};
use super::mkv_demux::ids::*;
use super::model::{AudioInfo, CodecId, ColourInfo, ContainerFormat, LayoutIssue, MediaInfo, TrackInfo, TrackType, VideoInfo};
use super::parameter_sets;
use super::source::SourceReader;

/// RFC 9559 element IDs the probe reads beyond those the reader shares (`mkv_demux::ids`).
const TITLE: u64 = 0x7BA9; // §5.1.2
const FLAG_FORCED: u64 = 0x55AA; // §5.1.4, default 0
const MAX_CLL: u64 = 0x55BC;
const MAX_FALL: u64 = 0x55BD;
const MASTERING_METADATA: u64 = 0x55D0;
const BLOCK_ADDITION_MAPPING: u64 = 0x41E4;
const BLOCK_ADD_ID_TYPE: u64 = 0x41E7;
const BLOCK_ADD_ID_EXTRA_DATA: u64 = 0x41ED;
const CONTENT_ENCRYPTION: u64 = 0x5035;
const TAG: u64 = 0x7373; // §5.1.8
const TARGETS: u64 = 0x63C0;
const TAG_TRACK_UID: u64 = 0x63C5;
const SIMPLE_TAG: u64 = 0x67C8;
const TAG_NAME: u64 = 0x45A3;
const TAG_STRING: u64 = 0x4487;

const DEFAULT_TIMESTAMP_SCALE: u64 = 1_000_000; // §5.1.2, TimestampScale default (ns)

pub(crate) fn probe(reader: &mut SourceReader) -> MResult<MediaInfo> {
    let Some(header) = ebml::header_at(reader, 0)?.filter(|e| e.id == ebml::EBML) else {
        return fail(Reason::Malformed, "no EBML header", 0);
    };
    let Some(header_end) = header.end() else { return fail(Reason::Malformed, "EBML header of unknown size", 0) };
    let body = reader.read_kept(header.data_start, header.size.unwrap_or(0))?;
    let mut doc_type = "matroska".to_string(); // RFC 8794 §11.2.6 has no default
    for (child, end) in ebml::children(&body, 0, body.len()) {
        if child.id == ebml::DOC_TYPE {
            doc_type = ebml::string(&body, child.data_start as usize, end);
        }
    }
    let container = match doc_type.as_str() {
        "webm" => ContainerFormat::Webm,
        "matroska" => ContainerFormat::Matroska,
        _ => return fail(Reason::UnknownFormat, format!("EBML DocType '{doc_type}' is not Matroska"), header.data_start),
    };

    let segment = find_segment(reader, header_end)?;
    let mut walk = Walk::new(reader, &segment);
    walk.run(reader)?;
    let Some(tracks_bytes) = walk.tracks.take() else {
        return fail(Reason::Malformed, "no Tracks element found", segment.data_start);
    };

    let mut timestamp_scale = DEFAULT_TIMESTAMP_SCALE;
    let mut duration: Option<f64> = None;
    let mut title: Option<String> = None;
    let mut writing_app: Option<String> = None;
    if let Some(info) = &walk.info {
        for (child, end) in ebml::children(info, 0, info.len()) {
            reader.limits.check_nesting(3, child.start)?;
            let from = child.data_start as usize;
            match child.id {
                TIMESTAMP_SCALE => {
                    if let Some(s) = ebml::unsigned(info, from, end).filter(|&s| s > 0) {
                        timestamp_scale = s;
                    }
                }
                DURATION => duration = ebml::float(info, from, end),
                TITLE => title = blank_none(ebml::string(info, from, end)),
                WRITING_APP => writing_app = blank_none(ebml::string(info, from, end)),
                _ => {}
            }
        }
    }
    let duration_us = duration
        .filter(|d| *d > 0.0 && d.is_finite())
        .map(|d| (d * timestamp_scale as f64 / 1000.0).round() as i64);

    let tags = Tags::parse(&walk.tags, &reader.limits)?;
    let mut tracks = Vec::new();
    let mut encrypted = false;
    for (entry, end) in ebml::children(&tracks_bytes, 0, tracks_bytes.len()) {
        if entry.id != TRACK_ENTRY {
            continue;
        }
        reader.limits.check_nesting(3, entry.start)?;
        if tracks.len() >= reader.limits.max_tracks {
            return fail(Reason::LimitExceeded, format!("more than {} tracks", reader.limits.max_tracks), entry.start);
        }
        if let Some(track) = TrackParser::new(&tracks_bytes, entry.data_start as usize, end, &reader.limits).parse(&tags)? {
            encrypted |= track.encrypted;
            tracks.push(track);
        }
    }

    let mut issues = Vec::new();
    if walk.tracks_after_clusters {
        issues.push(LayoutIssue::TracksAfterClusters);
    }
    if walk.cues_only_through_chain {
        issues.push(LayoutIssue::ChainedSeekHead);
    }
    if walk.no_cues {
        issues.push(LayoutIssue::NoCues);
    }
    if encrypted {
        issues.push(LayoutIssue::Encrypted);
    }
    issues.sort();

    Ok(MediaInfo {
        container,
        brand: Some(doc_type),
        duration_us,
        size_bytes: reader.size,
        title: title.or_else(|| tags.global.get("TITLE").cloned()),
        writing_app,
        tracks,
        layout_issues: issues,
    })
}

fn blank_none(s: String) -> Option<String> {
    if s.trim().is_empty() { None } else { Some(s) }
}

/// The Segment after the EBML header (Void and CRC-32 may stand between them).
fn find_segment(reader: &mut SourceReader, from: u64) -> MResult<Element> {
    let mut at = from;
    loop {
        let Some(element) = ebml::header_at(reader, at)? else { return fail(Reason::Truncated, "no Segment", at) };
        if element.id == SEGMENT {
            return Ok(element);
        }
        match element.end() {
            Some(end) => at = end,
            None => return fail(Reason::Malformed, "element of unknown size before the Segment", at),
        }
    }
}

/// The walk over the Segment's top-level children: up to the first Cluster, then the positions
/// the SeekHeads name (chained ones too), then, only when Info or Tracks are still missing or no
/// SeekHead exists, on past the Clusters by their sizes to the end.
struct Walk {
    segment_start: u64,
    segment_end: u64,
    info: Option<Vec<u8>>,
    tracks: Option<Vec<u8>>,
    tags: Vec<Vec<u8>>,
    tracks_after_clusters: bool,
    cues_only_through_chain: bool,
    no_cues: bool,
    first_cluster: Option<u64>,
    saw_cues: bool,
    saw_cues_before_cluster: bool,
    saw_seek_head: bool,
    cues_in_first_seek_heads: bool,
    cues_in_chain: bool,
    loaded_at: HashSet<u64>,
    seek_heads_read: HashSet<u64>,
    pending_seek_heads: VecDeque<u64>,
    targets: Vec<(u64, u64)>, // element ID, file position
}

impl Walk {
    fn new(reader: &SourceReader, segment: &Element) -> Self {
        Walk {
            segment_start: segment.data_start,
            segment_end: segment.end().or(reader.size).unwrap_or(u64::MAX),
            info: None,
            tracks: None,
            tags: Vec::new(),
            tracks_after_clusters: false,
            cues_only_through_chain: false,
            no_cues: false,
            first_cluster: None,
            saw_cues: false,
            saw_cues_before_cluster: false,
            saw_seek_head: false,
            cues_in_first_seek_heads: false,
            cues_in_chain: false,
            loaded_at: HashSet::new(),
            seek_heads_read: HashSet::new(),
            pending_seek_heads: VecDeque::new(),
            targets: Vec::new(),
        }
    }

    fn run(&mut self, reader: &mut SourceReader) -> MResult<()> {
        // 1. Top level up to the first Cluster.
        self.walk(reader, self.segment_start, true)?;
        // 2. Chained SeekHeads, then the elements they name.
        let mut hops = 0;
        while hops < reader.limits.max_seek_heads {
            let Some(at) = self.pending_seek_heads.pop_front() else { break };
            if !self.seek_heads_read.insert(at) {
                continue;
            }
            hops += 1;
            if let Some(element) = self.header_at(reader, at)?
                && element.id == SEEK_HEAD
            {
                self.read_seek_head(reader, &element, true)?;
            }
        }
        for (id, at) in std::mem::take(&mut self.targets) {
            if self.loaded_at.contains(&at) {
                continue;
            }
            if let Some(element) = self.header_at(reader, at)?
                && element.id == id
            {
                self.load(reader, &element)?;
            }
        }
        // 3. A forward scan when the index did not lead to what is needed.
        let no_cues_anywhere = |w: &Walk| !w.saw_cues && !w.cues_in_first_seek_heads && !w.cues_in_chain;
        match self.first_cluster {
            Some(from) if self.tracks.is_none() || self.info.is_none() || !self.saw_seek_head => {
                self.walk(reader, from, false)?;
                if no_cues_anywhere(self) {
                    self.no_cues = true;
                }
            }
            _ => {
                if self.saw_seek_head && no_cues_anywhere(self) {
                    self.no_cues = true;
                }
            }
        }
        self.cues_only_through_chain = self.cues_in_chain && !self.cues_in_first_seek_heads && !self.saw_cues_before_cluster;
        Ok(())
    }

    /// The element header at `at`, or `None` when it is outside the segment or broken.
    fn header_at(&self, reader: &mut SourceReader, at: u64) -> MResult<Option<Element>> {
        if at < self.segment_start || at >= self.segment_end || reader.at_end(at) {
            return Ok(None);
        }
        match ebml::header_at(reader, at) {
            Ok(e) => Ok(e),
            Err(e) if matches!(e.reason, Reason::LimitExceeded | Reason::Io) => Err(e),
            Err(_) => Ok(None),
        }
    }

    fn walk(&mut self, reader: &mut SourceReader, from: u64, stop_at_cluster: bool) -> MResult<()> {
        let mut at = from;
        while at < self.segment_end {
            let Some(element) = ebml::header_at(reader, at)? else { return Ok(()) };
            reader.limits.check_nesting(2, at)?;
            match element.id {
                CLUSTER => {
                    if self.first_cluster.is_none() {
                        self.first_cluster = Some(at);
                        if self.tracks.is_none() {
                            self.tracks_after_clusters = true;
                        }
                    }
                    if stop_at_cluster {
                        return Ok(());
                    }
                }
                SEEK_HEAD => {
                    if self.seek_heads_read.insert(at) {
                        let chained = self.first_cluster.is_some();
                        self.read_seek_head(reader, &element, chained)?;
                    }
                }
                CUES => {
                    self.saw_cues = true;
                    if self.first_cluster.is_none() {
                        self.saw_cues_before_cluster = true;
                    }
                }
                INFO | TRACKS | TAGS
                    if !self.loaded_at.contains(&at) => {
                        self.load(reader, &element)?;
                    }
                _ => {}
            }
            // An element of unknown size (a live Cluster) cannot be skipped.
            match element.end() {
                Some(end) => at = end,
                None => return Ok(()),
            }
        }
        Ok(())
    }

    fn read_seek_head(&mut self, reader: &mut SourceReader, element: &Element, chained: bool) -> MResult<()> {
        self.saw_seek_head = true;
        let body = reader.read_kept(element.data_start, element.size.unwrap_or(0))?;
        for (id, position) in seeks(&body) {
            let Some(at) = self.segment_start.checked_add(position) else { continue };
            match id {
                SEEK_HEAD => self.pending_seek_heads.push_back(at),
                CUES => {
                    if chained {
                        self.cues_in_chain = true;
                    } else {
                        self.cues_in_first_seek_heads = true;
                    }
                }
                INFO | TRACKS | TAGS => self.targets.push((id, at)),
                _ => {}
            }
        }
        Ok(())
    }

    fn load(&mut self, reader: &mut SourceReader, element: &Element) -> MResult<()> {
        let Some(size) = element.size else { return Ok(()) };
        self.loaded_at.insert(element.start);
        let body = reader.read_kept(element.data_start, size)?;
        match element.id {
            INFO if self.info.is_none() => self.info = Some(body),
            TRACKS if self.tracks.is_none() => self.tracks = Some(body),
            TAGS => self.tags.push(body),
            _ => {}
        }
        Ok(())
    }
}

/// §5.1.1: each Seek's (SeekID, SeekPosition), skipping incomplete ones.
fn seeks(bytes: &[u8]) -> Vec<(u64, u64)> {
    let mut out = Vec::new();
    for (seek, end) in ebml::children(bytes, 0, bytes.len()) {
        if seek.id != SEEK || seek.size.is_none() {
            continue;
        }
        let mut id = None;
        let mut position = None;
        for (field, field_end) in ebml::children(bytes, seek.data_start as usize, end) {
            let start = field.data_start as usize;
            if field.size.is_some() && field_end > start {
                match field.id {
                    SEEK_ID => id = ebml::unsigned(bytes, start, field_end),
                    SEEK_POSITION => position = ebml::unsigned(bytes, start, field_end),
                    _ => {}
                }
            }
        }
        if let (Some(id), Some(position)) = (id, position) {
            out.push((id, position));
        }
    }
    out
}

/// The Tags elements' simple tags: per TrackUID, and for the whole file.
struct Tags {
    by_track: HashMap<u64, HashMap<String, String>>,
    global: HashMap<String, String>,
}

impl Tags {
    fn parse(elements: &[Vec<u8>], limits: &MediaLimits) -> MResult<Tags> {
        let mut by_track: HashMap<u64, HashMap<String, String>> = HashMap::new();
        let mut global = HashMap::new();
        for bytes in elements {
            for (tag, tag_end) in ebml::children(bytes, 0, bytes.len()) {
                if tag.id != TAG {
                    continue;
                }
                limits.check_nesting(3, tag.start)?;
                let mut uids = Vec::new();
                let mut simple: Vec<(String, String)> = Vec::new();
                for (child, end) in ebml::children(bytes, tag.data_start as usize, tag_end) {
                    limits.check_nesting(4, child.start)?;
                    match child.id {
                        TARGETS => {
                            for (t, t_end) in ebml::children(bytes, child.data_start as usize, end) {
                                limits.check_nesting(5, t.start)?;
                                if t.id == TAG_TRACK_UID
                                    && let Some(uid) = ebml::unsigned(bytes, t.data_start as usize, t_end).filter(|&u| u != 0)
                                {
                                    uids.push(uid);
                                }
                            }
                        }
                        SIMPLE_TAG => {
                            let mut name = None;
                            let mut value = None;
                            for (s, s_end) in ebml::children(bytes, child.data_start as usize, end) {
                                limits.check_nesting(5, s.start)?;
                                if s.id == TAG_NAME {
                                    name = Some(ebml::string(bytes, s.data_start as usize, s_end));
                                }
                                if s.id == TAG_STRING {
                                    value = Some(ebml::string(bytes, s.data_start as usize, s_end));
                                }
                            }
                            if let (Some(n), Some(v)) = (name, value) {
                                let n = n.to_uppercase();
                                if !simple.iter().any(|(k, _)| *k == n) {
                                    simple.push((n, v));
                                }
                            }
                        }
                        _ => {}
                    }
                }
                if uids.is_empty() {
                    for (k, v) in simple {
                        global.entry(k).or_insert(v);
                    }
                } else {
                    for uid in uids {
                        let map = by_track.entry(uid).or_default();
                        for (k, v) in &simple {
                            map.entry(k.clone()).or_insert_with(|| v.clone());
                        }
                    }
                }
            }
        }
        Ok(Tags { by_track, global })
    }
}

/// RFC 9559 Video and its Colour.
#[derive(Default)]
struct VideoFields {
    width: Option<u32>,
    height: Option<u32>,
    display_width: Option<u64>,
    display_height: Option<u64>,
    display_unit: u64,
    bits_per_channel: Option<u64>,
    colour: Option<ColourInfo>,
}

fn clamp_u32(v: Option<u64>) -> Option<u32> {
    v.map(|v| v.min(i32::MAX as u64) as u32)
}

impl VideoFields {
    fn parse(b: &[u8], from: usize, to: usize, limits: &MediaLimits) -> MResult<VideoFields> {
        let mut v = VideoFields::default();
        for (c, end) in ebml::children(b, from, to) {
            limits.check_nesting(5, c.start)?;
            let s = c.data_start as usize;
            match c.id {
                PIXEL_WIDTH => v.width = clamp_u32(ebml::unsigned(b, s, end)),
                PIXEL_HEIGHT => v.height = clamp_u32(ebml::unsigned(b, s, end)),
                DISPLAY_WIDTH => v.display_width = ebml::unsigned(b, s, end),
                DISPLAY_HEIGHT => v.display_height = ebml::unsigned(b, s, end),
                DISPLAY_UNIT => v.display_unit = ebml::unsigned(b, s, end).unwrap_or(0),
                COLOUR => v.colour = Some(Self::colour(b, s, end, &mut v.bits_per_channel, limits)?),
                _ => {}
            }
        }
        Ok(v)
    }

    fn colour(b: &[u8], from: usize, to: usize, bits: &mut Option<u64>, limits: &MediaLimits) -> MResult<ColourInfo> {
        let mut c = ColourInfo {
            primaries: None,
            transfer: None,
            matrix: None,
            full_range: None,
            mastering_display: false,
            max_cll: None,
            max_fall: None,
        };
        let mut range = None;
        for (e, end) in ebml::children(b, from, to) {
            limits.check_nesting(6, e.start)?;
            let s = e.data_start as usize;
            let value = clamp_u32(ebml::unsigned(b, s, end));
            match e.id {
                PRIMARIES => c.primaries = value,
                TRANSFER_CHARACTERISTICS => c.transfer = value,
                MATRIX_COEFFICIENTS => c.matrix = value,
                RANGE => range = ebml::unsigned(b, s, end),
                BITS_PER_CHANNEL => {
                    if let Some(v) = ebml::unsigned(b, s, end) {
                        *bits = Some(v);
                    }
                }
                MAX_CLL => c.max_cll = value,
                MAX_FALL => c.max_fall = value,
                MASTERING_METADATA => c.mastering_display = true,
                _ => {}
            }
        }
        // RFC 9559 Colour: 2 (unspecified) is the schema's default; keep it as "not stated".
        let stated = |v: Option<u32>| v.filter(|&v| v != 2);
        c.primaries = stated(c.primaries);
        c.transfer = stated(c.transfer);
        c.matrix = stated(c.matrix);
        c.full_range = match range {
            Some(1) => Some(false),
            Some(2) => Some(true),
            _ => None,
        };
        Ok(c)
    }
}

/// RFC 9559 Audio.
#[derive(Default)]
struct AudioFields {
    rate: Option<u32>,
    channels: Option<u32>,
    bit_depth: Option<u32>,
}

impl AudioFields {
    fn parse(b: &[u8], from: usize, to: usize, limits: &MediaLimits) -> MResult<AudioFields> {
        let mut a = AudioFields::default();
        let mut output = None;
        let mut sampling = None;
        for (c, end) in ebml::children(b, from, to) {
            limits.check_nesting(5, c.start)?;
            let s = c.data_start as usize;
            match c.id {
                SAMPLING_FREQUENCY => sampling = ebml::float(b, s, end),
                OUTPUT_SAMPLING_FREQUENCY => output = ebml::float(b, s, end),
                CHANNELS => a.channels = clamp_u32(ebml::unsigned(b, s, end)),
                BIT_DEPTH => a.bit_depth = clamp_u32(ebml::unsigned(b, s, end)),
                _ => {}
            }
        }
        // OutputSamplingFrequency is the real rate for SBR (HE-AAC) streams.
        a.rate = output.or(sampling).filter(|r| *r > 0.0 && r.is_finite()).map(|r| r.round() as i64 as u32);
        Ok(a)
    }
}

/// One TrackEntry (RFC 9559 §5.1.4).
struct TrackParser<'b> {
    b: &'b [u8],
    from: usize,
    to: usize,
    limits: &'b MediaLimits,
}

impl<'b> TrackParser<'b> {
    fn new(b: &'b [u8], from: usize, to: usize, limits: &'b MediaLimits) -> Self {
        TrackParser { b, from, to, limits }
    }

    fn parse(&self, tags: &Tags) -> MResult<Option<TrackInfo>> {
        let b = self.b;
        let mut number = None;
        let mut uid = None;
        let mut track_type = None;
        let mut flag_default = true;
        let mut flag_forced = false;
        let mut default_duration = None;
        let mut name = None;
        let mut language = "eng".to_string();
        let mut language_bcp47 = None;
        let mut codec_id = String::new();
        let mut codec_private: Option<Vec<u8>> = None;
        let mut encrypted = false;
        let mut dolby_vision: Option<Vec<u8>> = None;
        let mut video = None;
        let mut audio = None;
        for (c, end) in ebml::children(b, self.from, self.to) {
            self.limits.check_nesting(4, c.start)?;
            let s = c.data_start as usize;
            match c.id {
                TRACK_NUMBER => number = ebml::unsigned(b, s, end),
                TRACK_UID => uid = ebml::unsigned(b, s, end),
                TRACK_TYPE => track_type = ebml::unsigned(b, s, end),
                FLAG_DEFAULT => flag_default = ebml::unsigned(b, s, end) != Some(0),
                FLAG_FORCED => flag_forced = ebml::unsigned(b, s, end).unwrap_or(0) != 0,
                DEFAULT_DURATION => default_duration = ebml::unsigned(b, s, end),
                NAME => name = blank_none(ebml::string(b, s, end)),
                LANGUAGE => language = ebml::string(b, s, end),
                LANGUAGE_BCP47 => language_bcp47 = blank_none(ebml::string(b, s, end)),
                CODEC_ID => codec_id = ebml::string(b, s, end),
                CODEC_PRIVATE => codec_private = Some(b[s..end].to_vec()),
                VIDEO => video = Some(VideoFields::parse(b, s, end, self.limits)?),
                AUDIO => audio = Some(AudioFields::parse(b, s, end, self.limits)?),
                CONTENT_ENCODINGS => {
                    let found = self.is_encrypted(s, end)?;
                    encrypted = encrypted || found;
                }
                BLOCK_ADDITION_MAPPING
                    if dolby_vision.is_none() => {
                        dolby_vision = self.dolby_vision_mapping(s, end)?;
                    }
                _ => {}
            }
        }
        let Some(id) = number else { return Ok(None) };
        let codec = codecs::matroska(&codec_id, codec_private.as_deref());
        let kind = match track_type {
            Some(1) => TrackType::Video,
            Some(2) => TrackType::Audio,
            Some(17) => TrackType::Subtitle,
            _ => codec.track_type(),
        };
        let empty = HashMap::new();
        let stats = uid.and_then(|u| tags.by_track.get(&u)).unwrap_or(&empty);
        let lang = language_bcp47.unwrap_or(language);
        let language = (!lang.trim().is_empty() && lang != "und").then_some(lang);
        let number_tag = |key: &str| stats.get(key).and_then(|v| v.trim().parse::<i64>().ok());
        let video = (kind == TrackType::Video).then(|| {
            video_info(codec, video.unwrap_or_default(), default_duration, codec_private.as_deref(), dolby_vision.as_deref())
        });
        let audio = (kind == TrackType::Audio).then(|| {
            let a = audio.unwrap_or_default();
            // BitDepth means bits per sample only for uncompressed and lossless codecs.
            let depth = a.bit_depth.filter(|_| matches!(codec, CodecId::Pcm | CodecId::Flac | CodecId::Alac));
            AudioInfo { sample_rate: Some(a.rate.unwrap_or(8000)), channels: Some(a.channels.unwrap_or(1)), bit_depth: depth }
        });
        Ok(Some(TrackInfo {
            id,
            kind,
            codec,
            codec_tag: codec_id,
            language,
            name,
            is_default: flag_default,
            is_forced: flag_forced,
            duration_us: stats.get("DURATION").and_then(|d| parse_duration(d)),
            size_bytes: number_tag("NUMBER_OF_BYTES"),
            bit_rate: number_tag("BPS"),
            sample_count: number_tag("NUMBER_OF_FRAMES"),
            encrypted,
            video,
            audio,
        }))
    }

    /// RFC 9559: a ContentEncoding of type 1, or with a ContentEncryption, encrypts the samples.
    fn is_encrypted(&self, from: usize, to: usize) -> MResult<bool> {
        let b = self.b;
        let mut found = false;
        for (enc, end) in ebml::children(b, from, to) {
            self.limits.check_nesting(5, enc.start)?;
            if enc.id != CONTENT_ENCODING {
                continue;
            }
            for (c, c_end) in ebml::children(b, enc.data_start as usize, end) {
                self.limits.check_nesting(6, c.start)?;
                if c.id == CONTENT_ENCRYPTION {
                    found = true;
                }
                if c.id == CONTENT_ENCODING_TYPE && ebml::unsigned(b, c.data_start as usize, c_end) == Some(1) {
                    found = true;
                }
            }
        }
        Ok(found)
    }

    /// RFC 9559: a BlockAdditionMapping whose BlockAddIDType is a Dolby Vision configuration.
    fn dolby_vision_mapping(&self, from: usize, to: usize) -> MResult<Option<Vec<u8>>> {
        let b = self.b;
        let mut kind = None;
        let mut extra = None;
        for (c, end) in ebml::children(b, from, to) {
            self.limits.check_nesting(5, c.start)?;
            let s = c.data_start as usize;
            if c.id == BLOCK_ADD_ID_TYPE {
                kind = ebml::unsigned(b, s, end);
            }
            if c.id == BLOCK_ADD_ID_EXTRA_DATA {
                extra = Some(b[s..end].to_vec());
            }
        }
        Ok(extra.filter(|_| kind.is_some_and(codecs::is_dolby_vision_block_add_type)))
    }
}

fn video_info(
    codec: CodecId,
    v: VideoFields,
    default_duration: Option<u64>,
    private: Option<&[u8]>,
    dolby_vision: Option<&[u8]>,
) -> VideoInfo {
    let width = v.width.unwrap_or(0);
    let height = v.height.unwrap_or(0);
    let (mut display_width, mut display_height) = (width, height);
    if let (Some(dw), Some(dh)) = (v.display_width, v.display_height)
        && dw > 0
        && dh > 0
    {
        match v.display_unit {
            0 => {
                display_width = dw as u32;
                display_height = dh as u32;
            }
            3 => display_width = (height as u64).saturating_mul(dw).checked_div(dh).unwrap_or(0) as u32,
            _ => {}
        }
    }
    // The colour and bit depth the SPS states, where the Colour element leaves them out.
    let sps = match codec {
        CodecId::H264 => parameter_sets::avc(private),
        CodecId::Hevc => parameter_sets::hevc(private),
        _ => None,
    };
    let bit_depth = v
        .bits_per_channel
        .map(|b| b as u32)
        .filter(|&b| b > 0)
        .or(sps.as_ref().and_then(|s| s.bit_depth))
        .or(match codec {
            CodecId::Hevc => codecs::hevc_bit_depth(private),
            CodecId::Av1 => codecs::av1_bit_depth(private),
            CodecId::H264 => codecs::avc_bit_depth(private),
            _ => None,
        });
    VideoInfo {
        width,
        height,
        display_width,
        display_height,
        frame_rate: default_duration.filter(|&d| d > 0).map(|d| 1_000_000_000.0 / d as f64),
        bit_depth,
        colour: parameter_sets::merge(v.colour, sps.as_ref()),
        dolby_vision: codecs::dolby_vision(dolby_vision),
    }
}

/// A statistics DURATION tag, "HH:MM:SS.nnnnnnnnn", in microseconds (fraction truncated).
pub(crate) fn parse_duration(text: &str) -> Option<i64> {
    let parts: Vec<&str> = text.trim().split(':').collect();
    let [h, m, s] = parts.as_slice() else { return None };
    let hours: i64 = h.parse().ok()?;
    let minutes: i64 = m.parse().ok()?;
    if hours < 0 || !(0..=59).contains(&minutes) {
        return None;
    }
    let (whole, fraction) = s.split_once('.').unwrap_or((s, ""));
    if whole.is_empty() && fraction.is_empty() {
        return None;
    }
    let whole = whole.strip_prefix('+').unwrap_or(whole);
    if !whole.bytes().all(|c| c.is_ascii_digit()) || !fraction.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let seconds: i64 = if whole.is_empty() { 0 } else { whole.parse().ok()? };
    let mut micros: i64 = 0;
    for (i, c) in fraction.bytes().chain(std::iter::repeat(b'0')).take(6).enumerate() {
        let _ = i;
        micros = micros * 10 + (c - b'0') as i64;
    }
    hours.checked_mul(3600)?.checked_add(minutes * 60)?.checked_mul(1_000_000)?.checked_add(seconds.checked_mul(1_000_000)?)?.checked_add(micros)
}

#[cfg(test)]
mod tests {
    use super::parse_duration;

    #[test]
    fn statistics_durations() {
        assert_eq!(parse_duration("00:00:01.023000000"), Some(1_023_000));
        assert_eq!(parse_duration("01:02:03.5"), Some(3_723_500_000));
        assert_eq!(parse_duration("00:00:00.0000019"), Some(1));
        assert_eq!(parse_duration("00:61:00.0"), None);
        assert_eq!(parse_duration("1:2"), None);
        assert_eq!(parse_duration("00:00:-1.0"), None);
    }
}
