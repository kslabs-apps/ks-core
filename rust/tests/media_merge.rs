//! Merge and TS to MP4 through the public API, on the committed fixture corpus: each output is
//! read back by our own probe and, when `ffprobe` is on the PATH, by ffprobe as a black-box oracle
//! (specs/clean-room.md: FFmpeg is only ever a test reference).
#![cfg(feature = "media")]

use std::path::{Path, PathBuf};
use std::process::Command;

use ks_utility::media::{CodecId, ContainerFormat, MergeFormat, Reason, TrackType, merge, probe_file, remux_ts_to_mp4};

fn fixture(name: &str) -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../kotlin/media-core/src/test/resources/fixtures").join(name)
}

struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> TempDir {
        let n = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("ks-media-merge-{tag}-{}-{n}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        TempDir(dir)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// ffprobe's stream codec names and packet counts for `path`, or `None` without ffprobe.
fn oracle(path: &Path) -> Option<Vec<(String, usize)>> {
    let out = Command::new("ffprobe")
        .args(["-v", "error", "-show_entries", "stream=codec_name", "-count_packets", "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0"])
        .arg(path)
        .output()
        .ok()?;
    if !out.status.success() {
        panic!("ffprobe refused {}: {}", path.display(), String::from_utf8_lossy(&out.stderr));
    }
    Some(
        String::from_utf8_lossy(&out.stdout)
            .lines()
            .filter(|l| !l.is_empty())
            .map(|l| {
                let mut parts = l.split(',');
                (parts.next().unwrap().to_string(), parts.next().unwrap_or("0").parse().unwrap_or(0))
            })
            .collect(),
    )
}

fn check_with_oracle(path: &Path, packets: &[(CodecId, u64)]) {
    let Some(streams) = oracle(path) else { return };
    assert_eq!(streams.len(), packets.len(), "{}: {streams:?}", path.display());
    for ((name, count), (codec, ours)) in streams.iter().zip(packets) {
        assert_eq!(name, &codec.name().to_lowercase(), "{}", path.display());
        assert_eq!(*count as u64, *ours, "{}: {name} packets", path.display());
    }
}

#[test]
fn dash_h264_and_aac_merge_into_mp4() {
    let dir = TempDir::new("mp4");
    let out = dir.0.join("merged.mp4");
    let report = merge(&[&fixture("dash-h264-video.mp4"), &fixture("dash-aac-audio.m4a")], &out, MergeFormat::Mp4).unwrap();
    let codecs: Vec<(usize, CodecId)> = report.tracks.iter().map(|t| (t.input, t.codec)).collect();
    assert_eq!(codecs, [(0, CodecId::H264), (1, CodecId::Aac)]);
    let info = probe_file(&out).unwrap();
    assert_eq!(info.container, ContainerFormat::Mp4);
    assert_eq!(info.tracks.len(), 2);
    assert!(info.layout_issues.is_empty(), "fast start, not fragmented: {:?}", info.layout_issues);
    for (t, r) in info.tracks.iter().zip(&report.tracks) {
        assert_eq!(t.codec, r.codec);
        assert_eq!(t.sample_count, Some(r.packets as i64));
        assert_eq!(t.size_bytes, Some(r.bytes as i64));
    }
    let duration = info.duration_us.unwrap();
    assert!((900_000..=1_100_000).contains(&duration), "{duration}");
    check_with_oracle(&out, &[(CodecId::H264, report.tracks[0].packets), (CodecId::Aac, report.tracks[1].packets)]);
}

#[test]
fn dash_vp9_and_opus_merge_into_webm_and_mp4() {
    let dir = TempDir::new("webm");
    let inputs = [fixture("dash-vp9-video.webm"), fixture("dash-opus-audio.webm")];
    let inputs: Vec<&Path> = inputs.iter().map(PathBuf::as_path).collect();
    for (format, name, container) in
        [(MergeFormat::Matroska, "merged.webm", ContainerFormat::Webm), (MergeFormat::Mp4, "merged.mp4", ContainerFormat::Mp4)]
    {
        let out = dir.0.join(name);
        let report = merge(&inputs, &out, format).unwrap();
        let info = probe_file(&out).unwrap();
        assert_eq!(info.container, container, "{name}");
        let codecs: Vec<CodecId> = info.tracks.iter().map(|t| t.codec).collect();
        assert_eq!(codecs, [CodecId::Vp9, CodecId::Opus], "{name}");
        assert_eq!(info.tracks[1].audio.as_ref().unwrap().sample_rate, Some(48_000));
        check_with_oracle(&out, &[(CodecId::Vp9, report.tracks[0].packets), (CodecId::Opus, report.tracks[1].packets)]);
    }
}

#[test]
fn mpeg_ts_becomes_mp4() {
    let dir = TempDir::new("ts");
    let out = dir.0.join("from-ts.mp4");
    let report = remux_ts_to_mp4(&fixture("ts-h264-aac.ts"), &out).unwrap();
    let packets: Vec<(CodecId, u64)> = report.tracks.iter().map(|t| (t.codec, t.packets)).collect();
    // The fixture's baseline: 12 H.264 and 45 AAC packets.
    assert_eq!(packets, [(CodecId::H264, 12), (CodecId::Aac, 45)]);
    let info = probe_file(&out).unwrap();
    assert_eq!(info.container, ContainerFormat::Mp4);
    let video = info.tracks.iter().find(|t| t.kind == TrackType::Video).unwrap().video.as_ref().unwrap();
    assert_eq!((video.width, video.height), (128, 96));
    check_with_oracle(&out, &packets);
}

#[test]
fn refusals_are_errors_and_leave_no_output() {
    let dir = TempDir::new("refuse");
    let out = dir.0.join("x.mp4");
    let e = remux_ts_to_mp4(&fixture("mp4-h264-aac-faststart.mp4"), &out).unwrap_err();
    assert_eq!(e.reason, Reason::UnsupportedContainer);
    // Ogg is recognised but not read here.
    let e = merge(&[&fixture("ogg-vorbis.ogg")], &out, MergeFormat::Matroska).unwrap_err();
    assert_eq!((e.reason, e.container), (Reason::UnsupportedContainer, ContainerFormat::Ogg), "{e}");
    // VP8 and Vorbis have no MP4 sample entry here; Matroska takes both.
    assert!(!MergeFormat::Mp4.can_carry(CodecId::Vp8) && !MergeFormat::Mp4.can_carry(CodecId::Vorbis));
    assert!(MergeFormat::Matroska.can_carry(CodecId::Vp8) && MergeFormat::Matroska.can_carry(CodecId::Vorbis));
    let e = merge(&[], &out, MergeFormat::Mp4).unwrap_err();
    assert_eq!(e.reason, Reason::Malformed);
    let e = merge(&[Path::new("/nonexistent/ks.mp4")], &out, MergeFormat::Mp4).unwrap_err();
    assert_eq!(e.reason, Reason::Io);
    assert!(!out.exists());
    assert_eq!(std::fs::read_dir(&dir.0).unwrap().count(), 0, "no temporary file is left");
}
