//! The Rust probe against the shared fixture corpus (specs/media-fixtures.md):
//! - `the_probe_matches_the_baselines`: the same check as media-core's `FixtureBaselineTest`,
//!   against the ffprobe baselines (`ks-media-baseline/1`), the phase 0 exit criterion;
//! - `the_probe_matches_media_core`: field by field against media-core's own answers
//!   (`kotlin/media-core/src/test/resources/probe-results/`, `ks-media-probe/1`), so the Kotlin
//!   and Rust probes give the same result for the same file.
//!
//! `MEDIA_FIXTURES_DIR` may name the extended local corpus (tools/media-fixtures/out) for the
//! baseline check, as for the Kotlin test.
#![cfg(feature = "media")]

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use ks_utility::media::{
    ByteSource, CodecId, ContainerFormat, FileSource, HdrFormat, MediaError, MediaInfo, MediaLimits, Reason, TrackInfo, TrackType,
    probe, probe_file,
};

fn corpus() -> PathBuf {
    std::env::var_os("MEDIA_FIXTURES_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| Path::new(env!("CARGO_MANIFEST_DIR")).join("../kotlin/media-core/src/test/resources/fixtures"))
}

fn committed_corpus() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../kotlin/media-core/src/test/resources/fixtures")
}

fn results_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../kotlin/media-core/src/test/resources/probe-results")
}

// ---- A small JSON reader (tests only; the crate has no JSON dependency) ----

#[derive(Debug, Clone, PartialEq)]
enum Json {
    Null,
    Bool(bool),
    Num(f64),
    Str(String),
    Arr(Vec<Json>),
    Obj(BTreeMap<String, Json>),
}

impl Json {
    fn parse(text: &str) -> Json {
        let b = text.as_bytes();
        let mut at = 0;
        let v = value(b, &mut at);
        ws(b, &mut at);
        assert_eq!(at, b.len(), "trailing JSON text");
        v
    }

    fn get(&self, key: &str) -> &Json {
        match self {
            Json::Obj(m) => m.get(key).unwrap_or(&Json::Null),
            _ => &Json::Null,
        }
    }

    fn str(&self) -> Option<&str> {
        if let Json::Str(s) = self { Some(s) } else { None }
    }

    fn num(&self) -> Option<f64> {
        if let Json::Num(n) = self { Some(*n) } else { None }
    }

    fn int(&self) -> Option<i64> {
        self.num().map(|n| n as i64)
    }

    fn bool(&self) -> Option<bool> {
        if let Json::Bool(v) = self { Some(*v) } else { None }
    }

    fn arr(&self) -> &[Json] {
        if let Json::Arr(a) = self { a } else { &[] }
    }
}

fn ws(b: &[u8], at: &mut usize) {
    while *at < b.len() && b[*at].is_ascii_whitespace() {
        *at += 1;
    }
}

fn value(b: &[u8], at: &mut usize) -> Json {
    ws(b, at);
    match b[*at] {
        b'{' => {
            *at += 1;
            let mut m = BTreeMap::new();
            loop {
                ws(b, at);
                if b[*at] == b'}' {
                    *at += 1;
                    return Json::Obj(m);
                }
                let Json::Str(k) = value(b, at) else { panic!("object key") };
                ws(b, at);
                assert_eq!(b[*at], b':');
                *at += 1;
                m.insert(k, value(b, at));
                ws(b, at);
                if b[*at] == b',' {
                    *at += 1;
                }
            }
        }
        b'[' => {
            *at += 1;
            let mut v = Vec::new();
            loop {
                ws(b, at);
                if b[*at] == b']' {
                    *at += 1;
                    return Json::Arr(v);
                }
                v.push(value(b, at));
                ws(b, at);
                if b[*at] == b',' {
                    *at += 1;
                }
            }
        }
        b'"' => {
            *at += 1;
            let mut out: Vec<u8> = Vec::new();
            while b[*at] != b'"' {
                if b[*at] == b'\\' {
                    *at += 1;
                    match b[*at] {
                        b'u' => {
                            let hex = std::str::from_utf8(&b[*at + 1..*at + 5]).unwrap();
                            let mut code = u32::from_str_radix(hex, 16).unwrap();
                            *at += 4;
                            if (0xD800..0xDC00).contains(&code) && b.get(*at + 1) == Some(&b'\\') {
                                let low = u32::from_str_radix(std::str::from_utf8(&b[*at + 3..*at + 7]).unwrap(), 16).unwrap();
                                code = 0x10000 + ((code - 0xD800) << 10) + (low - 0xDC00);
                                *at += 6;
                            }
                            let mut buf = [0u8; 4];
                            out.extend(char::from_u32(code).unwrap_or('\u{FFFD}').encode_utf8(&mut buf).as_bytes());
                        }
                        b'n' => out.push(b'\n'),
                        b't' => out.push(b'\t'),
                        b'r' => out.push(b'\r'),
                        b'b' => out.push(8),
                        b'f' => out.push(12),
                        c => out.push(c),
                    }
                } else {
                    out.push(b[*at]);
                }
                *at += 1;
            }
            *at += 1;
            Json::Str(String::from_utf8(out).unwrap())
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

// ---- The baseline check, as media-core's FixtureBaselineTest ----

/// ffprobe's codec_name for each of our codec IDs: names of the oracle's output, nothing more.
fn ffprobe_name(codec: CodecId) -> Option<&'static str> {
    use CodecId::*;
    Some(match codec {
        H264 => "h264",
        Hevc => "hevc",
        Av1 => "av1",
        Vp8 => "vp8",
        Vp9 => "vp9",
        Mpeg1Video => "mpeg1video",
        Mpeg2Video => "mpeg2video",
        Mpeg4Video => "mpeg4",
        Vc1 => "vc1",
        Prores => "prores",
        Mjpeg => "mjpeg",
        Theora => "theora",
        Aac => "aac",
        Mp3 => "mp3",
        Mp2 => "mp2",
        Ac3 => "ac3",
        Eac3 => "eac3",
        Dts => "dts",
        Truehd => "truehd",
        Flac => "flac",
        Opus => "opus",
        Vorbis => "vorbis",
        Alac => "alac",
        Subrip => "subrip",
        Webvtt => "webvtt",
        Ssa | Ass => "ass",
        Pgs => "hdmv_pgs_subtitle",
        Vobsub => "dvd_subtitle",
        DvbSubtitle => "dvb_subtitle",
        MovText => "mov_text",
        Ttml => "ttml",
        Eia608 => "eia_608",
        Unknown => "bin_data",
        Pcm => return None,
    })
}

const READ_KINDS: [&str; 5] = ["mp4", "mov", "3gp", "matroska", "webm"];

#[test]
fn the_probe_matches_the_baselines() {
    let dir = corpus();
    let mut baselines: Vec<PathBuf> = std::fs::read_dir(&dir)
        .unwrap()
        .map(|e| e.unwrap().path())
        .filter(|p| p.to_string_lossy().ends_with(".baseline.json"))
        .collect();
    baselines.sort();
    assert!(baselines.len() >= 20, "the committed corpus is present");
    let mut problems = Vec::new();
    for path in baselines {
        let baseline = Json::parse(&std::fs::read_to_string(&path).unwrap());
        let name = baseline.get("file").str().unwrap().to_string();
        let result = probe_file(&dir.join(&name));
        let mut report = |what: String| problems.push(format!("{name}: {what}"));
        if baseline.get("kind").str() == Some("hostile") {
            hostile(&baseline, &result, &mut report);
        } else {
            valid(&baseline, &result, &mut report);
        }
    }
    assert!(problems.is_empty(), "{} differences from the baselines:\n{}", problems.len(), problems.join("\n"));
}

fn hostile(baseline: &Json, result: &Result<MediaInfo, MediaError>, report: &mut dyn FnMut(String)) {
    if baseline.get("oracle").get("ok").bool() != Some(true) {
        if result.is_ok() {
            report(format!("ffprobe refused it, the probe should fail but gave {result:?}"));
        }
        return;
    }
    // ffprobe's answer is a best effort: the probe must not panic (it did not), and its tracks are a subset.
    let Ok(info) = result else { return };
    let expected = baseline.get("tracks").arr().len();
    if info.tracks.len() > expected && baseline.get("file").str() != Some("mkv-tracks-after-cluster.mkv") {
        report(format!("hostile: {} tracks, more than ffprobe's {expected}", info.tracks.len()));
    }
}

fn check<T: PartialEq + std::fmt::Debug>(what: &str, expected: T, actual: T, report: &mut dyn FnMut(String)) {
    if expected != actual {
        report(format!("{what} {actual:?}, expected {expected:?}"));
    }
}

fn valid(baseline: &Json, result: &Result<MediaInfo, MediaError>, report: &mut dyn FnMut(String)) {
    let container = baseline.get("container");
    let kind = container.get("kind").str().unwrap_or("");
    if !READ_KINDS.contains(&kind) {
        match result {
            Err(e) if e.reason == Reason::UnsupportedContainer && e.container.name().to_lowercase().replace('_', "") == kind => {}
            other => report(format!("a {kind} file should be recognised and refused as unsupported, got {other:?}")),
        }
        return;
    }
    let info = match result {
        Ok(info) => info,
        Err(e) => return report(format!("probe failed: {e}")),
    };
    let ours = match info.container {
        ContainerFormat::Mp4 | ContainerFormat::M4a => "mp4".to_string(),
        ContainerFormat::Mov => "mov".to_string(),
        other => other.name().to_lowercase(),
    };
    if ours != kind && !(kind == "3gp" && ours == "mp4") {
        report(format!("container {ours}, expected {kind}"));
    }
    if matches!(kind, "mp4" | "mov" | "3gp") {
        check("brand", container.get("brand").str(), info.brand.as_deref(), report);
    }
    if let Some(expected) = container.get("durationUs").int() {
        match info.duration_us {
            None => report(format!("no duration, expected {expected}")),
            Some(d) if (d - expected).abs() > 50_000 => report(format!("duration {d}, expected {expected}")),
            _ => {}
        }
    }
    if let Some(title) = baseline.get("tags").get("title").str() {
        check("title", Some(title), info.title.as_deref(), report);
    }
    let tracks: Vec<&Json> = baseline
        .get("tracks")
        .arr()
        .iter()
        .filter(|t| t.get("kind").str() != Some("attachment") && t.get("attachedPicture").bool() != Some(true))
        .collect();
    if tracks.len() != info.tracks.len() {
        let codecs: Vec<&str> = info.tracks.iter().map(|t| t.codec.name()).collect();
        return report(format!("{} tracks, expected {}: {codecs:?}", info.tracks.len(), tracks.len()));
    }
    let matroska = kind == "matroska" || kind == "webm";
    for (i, (expected, track)) in tracks.iter().zip(&info.tracks).enumerate() {
        let mut at = |what: String| report(format!("track {i}: {what}"));
        valid_track(expected, track, matroska, &mut at);
    }
}

fn valid_track(e: &Json, t: &TrackInfo, matroska: bool, at: &mut dyn FnMut(String)) {
    let kind = match t.kind {
        TrackType::Video => "video",
        TrackType::Audio => "audio",
        TrackType::Subtitle => "subtitle",
        TrackType::Other => "data",
    };
    check("kind", e.get("kind").str(), Some(kind), at);
    if t.codec == CodecId::Pcm {
        if !e.get("codec").str().is_some_and(|c| c.starts_with("pcm_")) {
            at(format!("codec PCM, expected {:?}", e.get("codec")));
        }
    } else {
        check("codec", e.get("codec").str(), ffprobe_name(t.codec), at);
    }
    let tag = if matroska { e.get("containerCodecId") } else { e.get("codecTag") };
    check("codec tag", tag.str(), Some(t.codec_tag.as_str()), at);
    check("language", e.get("language").str().filter(|l| *l != "und"), t.language.as_deref(), at);
    check("title", e.get("title").str(), t.name.as_deref(), at);
    check("default", e.get("default").bool(), Some(t.is_default), at);
    check("forced", e.get("forced").bool(), Some(t.is_forced), at);
    if let Some(expected) = e.get("durationUs").int() {
        match t.duration_us {
            None => at(format!("no duration, expected {expected}")),
            Some(d) if (d - expected).abs() > if matroska { 1_000 } else { 1 } => {
                at(format!("duration {d}, expected {expected}"))
            }
            _ => {}
        }
    }
    if !matroska && t.codec != CodecId::Pcm {
        if let Some(n) = e.get("packetCount").int() {
            check("sample count", Some(n), t.sample_count, at);
        }
        if let Some(n) = e.get("payloadBytes").int() {
            check("sample bytes", Some(n), t.size_bytes, at);
        }
    }
    let v = e.get("video");
    if *v != Json::Null {
        let Some(video) = &t.video else { return at("no video info".into()) };
        check("width", v.get("width").int(), Some(video.width as i64), at);
        check("height", v.get("height").int(), Some(video.height as i64), at);
        if let Some((n, d)) = v.get("frameRate").str().and_then(|r| r.split_once('/')) {
            let expected = n.parse::<f64>().unwrap() / d.parse::<f64>().unwrap();
            if expected > 0.0 && video.frame_rate.is_none_or(|f| (f - expected).abs() / expected > 0.005) {
                at(format!("frame rate {:?}, expected {expected}", video.frame_rate));
            }
        }
        let h = v.get("hdr");
        if *h != Json::Null {
            let summary = match video.hdr() {
                HdrFormat::Sdr => "sdr",
                HdrFormat::Hdr10 => "hdr10",
                HdrFormat::Hlg => "hlg",
                HdrFormat::DolbyVision => "dolby-vision",
            };
            check("hdr", h.get("summary").str(), Some(summary), at);
            let colour = video.colour.as_ref();
            check("mastering display", h.get("masteringDisplay").bool(), Some(colour.is_some_and(|c| c.mastering_display)), at);
            check("max content light", h.get("maxContentLight").int(), colour.and_then(|c| c.max_cll).map(i64::from), at);
            check("max average light", h.get("maxAverageLight").int(), colour.and_then(|c| c.max_fall).map(i64::from), at);
        }
    }
    let a = e.get("audio");
    if *a != Json::Null {
        let Some(audio) = &t.audio else { return at("no audio info".into()) };
        check("sample rate", a.get("sampleRate").int(), audio.sample_rate.map(i64::from), at);
        check("channels", a.get("channels").int(), audio.channels.map(i64::from), at);
    }
}

// ---- Parity with media-core ----

fn opt<T: Into<Json>>(v: Option<T>) -> Json {
    v.map(Into::into).unwrap_or(Json::Null)
}

impl From<&str> for Json {
    fn from(s: &str) -> Json {
        Json::Str(s.to_string())
    }
}
impl From<String> for Json {
    fn from(s: String) -> Json {
        Json::Str(s)
    }
}
impl From<i64> for Json {
    fn from(n: i64) -> Json {
        Json::Num(n as f64)
    }
}
impl From<u64> for Json {
    fn from(n: u64) -> Json {
        Json::Num(n as f64)
    }
}
impl From<u32> for Json {
    fn from(n: u32) -> Json {
        Json::Num(n as f64)
    }
}
impl From<f64> for Json {
    fn from(n: f64) -> Json {
        Json::Num(n)
    }
}
impl From<bool> for Json {
    fn from(b: bool) -> Json {
        Json::Bool(b)
    }
}

fn obj(fields: Vec<(&str, Json)>) -> Json {
    Json::Obj(fields.into_iter().map(|(k, v)| (k.to_string(), v)).collect())
}

/// Our answer in media-core's `ks-media-probe/1` shape.
fn render(name: &str, result: &Result<MediaInfo, MediaError>) -> Json {
    let mut fields = vec![("schema", "ks-media-probe/1".into()), ("file", name.into())];
    match result {
        Err(e) => {
            fields.push(("ok", false.into()));
            fields.push(("reason", e.reason.name().into()));
            fields.push(("container", e.container.name().into()));
        }
        Ok(i) => {
            fields.push(("ok", true.into()));
            fields.push(("container", i.container.name().into()));
            fields.push(("brand", opt(i.brand.clone())));
            fields.push(("durationUs", opt(i.duration_us)));
            // media-core writes -1 for an unknown size.
            fields.push(("sizeBytes", i.size_bytes.map(|s| s as i64).unwrap_or(-1).into()));
            fields.push(("title", opt(i.title.clone())));
            fields.push(("writingApp", opt(i.writing_app.clone())));
            let mut issues: Vec<&str> = i.layout_issues.iter().map(|l| l.name()).collect();
            issues.sort();
            fields.push(("layoutIssues", Json::Arr(issues.into_iter().map(Json::from).collect())));
            fields.push(("tracks", Json::Arr(i.tracks.iter().map(render_track).collect())));
        }
    }
    obj(fields)
}

fn render_track(t: &TrackInfo) -> Json {
    let video = t.video.as_ref().map(|v| {
        obj(vec![
            ("width", v.width.into()),
            ("height", v.height.into()),
            ("displayWidth", v.display_width.into()),
            ("displayHeight", v.display_height.into()),
            ("frameRate", opt(v.frame_rate)),
            ("bitDepth", opt(v.bit_depth)),
            ("hdr", v.hdr().name().into()),
            (
                "colour",
                v.colour.as_ref().map_or(Json::Null, |c| {
                    obj(vec![
                        ("primaries", opt(c.primaries)),
                        ("transfer", opt(c.transfer)),
                        ("matrix", opt(c.matrix)),
                        ("fullRange", opt(c.full_range)),
                        ("masteringDisplay", c.mastering_display.into()),
                        ("maxCll", opt(c.max_cll)),
                        ("maxFall", opt(c.max_fall)),
                    ])
                }),
            ),
            (
                "dolbyVision",
                v.dolby_vision.as_ref().map_or(Json::Null, |d| {
                    obj(vec![
                        ("profile", d.profile.into()),
                        ("level", d.level.into()),
                        ("rpu", d.rpu_present.into()),
                        ("el", d.enhancement_layer_present.into()),
                        ("bl", d.base_layer_present.into()),
                        ("compatibility", d.base_layer_compatibility.into()),
                    ])
                }),
            ),
        ])
    });
    let audio = t.audio.as_ref().map(|a| {
        obj(vec![("sampleRate", opt(a.sample_rate)), ("channels", opt(a.channels)), ("bitDepth", opt(a.bit_depth))])
    });
    obj(vec![
        ("id", t.id.into()),
        ("type", t.kind.name().into()),
        ("codec", t.codec.name().into()),
        ("codecTag", t.codec_tag.clone().into()),
        ("language", opt(t.language.clone())),
        ("name", opt(t.name.clone())),
        ("default", t.is_default.into()),
        ("forced", t.is_forced.into()),
        ("durationUs", opt(t.duration_us)),
        ("sizeBytes", opt(t.size_bytes)),
        ("bitRate", opt(t.bit_rate)),
        ("sampleCount", opt(t.sample_count)),
        ("encrypted", t.encrypted.into()),
        ("video", video.unwrap_or(Json::Null)),
        ("audio", audio.unwrap_or(Json::Null)),
    ])
}

/// The differences between two answers, as paths; numbers equal within 1e-6 relative (frame rates
/// are printed with nine decimals by media-core).
fn diff(path: &str, expected: &Json, actual: &Json, out: &mut Vec<String>) {
    match (expected, actual) {
        (Json::Num(a), Json::Num(b)) => {
            if (a - b).abs() > 1e-6 * a.abs().max(1.0) {
                out.push(format!("{path}: {b}, media-core {a}"));
            }
        }
        (Json::Obj(a), Json::Obj(b)) => {
            for key in a.keys().chain(b.keys().filter(|k| !a.contains_key(*k))) {
                diff(&format!("{path}.{key}"), a.get(key).unwrap_or(&Json::Null), b.get(key).unwrap_or(&Json::Null), out);
            }
        }
        (Json::Arr(a), Json::Arr(b)) => {
            if a.len() != b.len() {
                out.push(format!("{path}: {} items, media-core {}", b.len(), a.len()));
            } else {
                for (i, (x, y)) in a.iter().zip(b).enumerate() {
                    diff(&format!("{path}[{i}]"), x, y, out);
                }
            }
        }
        (a, b) => {
            if a != b {
                out.push(format!("{path}: {b:?}, media-core {a:?}"));
            }
        }
    }
}

#[test]
fn the_probe_matches_media_core() {
    let dir = committed_corpus();
    let mut media: Vec<PathBuf> = std::fs::read_dir(&dir)
        .unwrap()
        .map(|e| e.unwrap().path())
        .filter(|p| {
            let n = p.file_name().unwrap().to_string_lossy();
            !n.ends_with(".json") && !n.starts_with('.')
        })
        .collect();
    media.sort();
    assert!(media.len() >= 20, "the committed corpus is present");
    let mut problems = Vec::new();
    for path in media {
        let name = path.file_name().unwrap().to_string_lossy().to_string();
        let committed = results_dir().join(format!("{name}.json"));
        let Ok(text) = std::fs::read_to_string(&committed) else {
            problems.push(format!("{name}: no media-core result (run media-core's ProbeResultsTest with KS_UPDATE_PROBE_RESULTS=1)"));
            continue;
        };
        let ours = render(&name, &probe_file(&path));
        let mut out = Vec::new();
        diff(&name, &Json::parse(&text), &ours, &mut out);
        problems.extend(out);
    }
    assert!(problems.is_empty(), "{} differences from media-core:\n{}", problems.len(), problems.join("\n"));
}

#[test]
fn bad_input_gives_errors_not_panics() {
    let base = std::fs::read(committed_corpus().join("mkv-h264-aac-multitrack.mkv")).unwrap();
    let mp4 = std::fs::read(committed_corpus().join("mp4-h264-aac-faststart.mp4")).unwrap();
    for file in [base, mp4] {
        let mut x: u32 = 0x9E37_79B9;
        for round in 0..400 {
            x ^= x << 13;
            x ^= x >> 17;
            x ^= x << 5;
            let mut bytes = file.clone();
            let at = x as usize % bytes.len();
            if round % 3 == 0 {
                bytes.truncate(at);
            } else {
                bytes[at] ^= 1 << (x >> 29);
                let at2 = (x >> 7) as usize % bytes.len();
                bytes[at2] = (x >> 11) as u8;
            }
            let _ = ks_utility::media::probe_bytes(&bytes);
        }
    }
    assert_eq!(probe_file(Path::new("/nonexistent/ks-media.mp4")).unwrap_err().reason, Reason::Io);
}

// ---- Limits (media-core's MediaLimitsTest) ----

fn limited(name: &str, limits: MediaLimits) -> Result<MediaInfo, MediaError> {
    let mut source = FileSource::open(&committed_corpus().join(name)).unwrap();
    probe(&mut source, limits)
}

#[test]
fn limits_are_enforced() {
    // issue: KU-064
    let files = ["mp4-h264-aac-faststart.mp4", "mp4-fragmented.mp4", "mkv-h264-aac-multitrack.mkv", "webm-vp9-opus.webm"];
    let reason = |name: &str, limits: MediaLimits| limited(name, limits).err().map(|e| e.reason);
    for name in files {
        assert!(limited(name, MediaLimits::DEFAULT).is_ok(), "{name}");
        // MP4: moov 1, trak 2, mdia 3, its children 4, stbl 5. Matroska: Segment's child 2,
        // TrackEntry 3, its children 4, Video's children 5.
        assert_eq!(reason(name, MediaLimits { max_nesting_depth: 4, ..MediaLimits::DEFAULT }), Some(Reason::LimitExceeded), "{name}");
        assert!(limited(name, MediaLimits { max_nesting_depth: 12, ..MediaLimits::DEFAULT }).is_ok(), "{name}");
        assert_eq!(
            reason(name, MediaLimits { max_total_allocation_bytes: 64, ..MediaLimits::DEFAULT }),
            Some(Reason::LimitExceeded),
            "{name}"
        );
    }
    // The H.264 fixtures hold 12 video samples; the fragmented one declares them in its trun boxes.
    for name in ["mp4-h264-aac-faststart.mp4", "mp4-fragmented.mp4"] {
        assert_eq!(reason(name, MediaLimits { max_sample_count: 5, ..MediaLimits::DEFAULT }), Some(Reason::LimitExceeded), "{name}");
    }
}

/// A source that claims to be enormous: its first bytes, then zeros.
struct Huge(Vec<u8>);

impl ByteSource for Huge {
    fn size(&self) -> Option<u64> {
        Some(1 << 62)
    }
    fn read_at(&mut self, position: u64, buf: &mut [u8]) -> std::io::Result<usize> {
        for (i, b) in buf.iter_mut().enumerate() {
            *b = self.0.get(position as usize + i).copied().unwrap_or(0);
        }
        Ok(buf.len())
    }
}

#[test]
fn an_allocation_the_system_refuses_is_a_limit_result_not_an_abort() {
    // issue: KU-064
    // ftyp, then a moov whose 64-bit size claims 2^60 bytes, with every other limit lifted.
    let mut head = Vec::new();
    head.extend_from_slice(&[0, 0, 0, 16]);
    head.extend_from_slice(b"ftypisom\0\0\0\0");
    head.extend_from_slice(&[0, 0, 0, 1]);
    head.extend_from_slice(b"moov");
    head.extend_from_slice(&((1u64 << 60) + 16).to_be_bytes());
    let limits = MediaLimits { max_element_bytes: u64::MAX, max_total_allocation_bytes: u64::MAX, ..MediaLimits::DEFAULT };
    let e = probe(&mut Huge(head), limits).unwrap_err();
    assert_eq!(e.reason, Reason::LimitExceeded, "{e}");
    assert!(e.message.contains("no memory"), "{e}");
}

// ---- Fuzz regressions (media-core's FuzzRegressionsTest, over the same files) ----

#[test]
fn fuzz_regressions_replay() {
    // Every saved fuzz failure and hand-made seed in media-core's fuzz-regressions directory must
    // give a result (a panic fails the test) within the time bound. Passes on an empty directory.
    let dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../kotlin/media-core/src/test/resources/fuzz-regressions");
    let mut inputs: Vec<PathBuf> = match std::fs::read_dir(&dir) {
        Ok(entries) => entries.map(|e| e.unwrap().path()).filter(|p| p.extension().is_some_and(|e| e == "bin")).collect(),
        Err(_) => Vec::new(),
    };
    inputs.sort();
    for input in inputs {
        let name = input.file_name().unwrap().to_string_lossy().into_owned();
        let started = std::time::Instant::now();
        let result = std::panic::catch_unwind(|| probe_file(&input));
        let Ok(result) = result else { panic!("{name}: the probe panicked") };
        assert!(started.elapsed().as_secs() < 10, "{name}: took {:?}", started.elapsed());
        if let Err(e) = result {
            assert_ne!(e.reason, Reason::Io, "{name}: {e}");
        }
    }
}
