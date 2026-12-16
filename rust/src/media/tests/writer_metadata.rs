//! The writers keep colour, pixel aspect and VP9's `vpcC` (Neon High review of media phase 1):
//! read back with our demuxers and probe, and with `ffprobe` as the oracle where it is installed.

use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

use crate::media::demux::{CodecConfig, DemuxTrack, Demuxer, Packet, VideoColour};
use crate::media::error::{MResult, MediaLimits};
use crate::media::mkv_demux::MatroskaDemuxer;
use crate::media::model::TrackType;
use crate::media::mp4_demux::tests::{all_packets, fixtures, open_fixture};
use crate::media::source::FileSource;
use crate::media::{mkv_demux, mkv_mux, mp4_demux, mp4_mux};

/// A demuxer over one track's packets in memory.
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

fn scratch(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("ks-media-writer-metadata-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    dir.join(name)
}

/// The first video track of `d` as the only track of a [`Fake`], changed by `edit`.
fn video_only(d: &mut dyn Demuxer, edit: impl FnOnce(DemuxTrack) -> DemuxTrack) -> Fake {
    let video = d.tracks().iter().position(|t| t.kind == TrackType::Video).unwrap();
    let track = edit(d.tracks()[video].clone());
    let packets: Vec<Packet> =
        all_packets(d).unwrap().into_iter().filter(|p| p.track == video).map(|p| Packet { track: 0, ..p }).collect();
    Fake { tracks: vec![track], packets: packets.into_iter() }
}

/// ffprobe's streams as JSON text, or `None` when ffprobe is not installed.
fn ffprobe_streams(out: &Path) -> Option<String> {
    let probe = Command::new("ffprobe").args(["-v", "error", "-show_streams", "-of", "json"]).arg(out).output().ok()?;
    assert!(probe.status.success(), "ffprobe: {}", String::from_utf8_lossy(&probe.stderr));
    Some(String::from_utf8_lossy(&probe.stdout).into_owned())
}

fn assert_fields(out: &Path, fields: &[&str]) {
    if let Some(json) = ffprobe_streams(out) {
        for field in fields {
            assert!(json.contains(field), "{field} not in {json}");
        }
    }
}

#[test]
fn colour_and_pixel_aspect_are_written() {
    // issue: KU-065
    let mut source = open_fixture("mp4-h264-aac-faststart.mp4");
    let colour = VideoColour { primaries: Some(9), transfer: Some(16), matrix: Some(9), full_range: Some(false) };
    let fake = video_only(&mut source, |t| DemuxTrack { colour: Some(colour), pixel_aspect: Some((3, 2)), ..t });
    let mut inputs: Vec<Box<dyn Demuxer>> = vec![Box::new(fake)];
    let out = scratch("colour-pasp.mp4");
    mp4_mux::write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap();
    let back = mp4_demux::tests::open_path(&out).unwrap();
    assert_eq!(back.tracks()[0].colour, Some(colour));
    assert_eq!(back.tracks()[0].pixel_aspect, Some((3, 2)));
    let info = crate::media::probe::probe_file(&out).unwrap();
    let c = info.tracks[0].video.as_ref().unwrap().colour.clone().unwrap();
    assert_eq!((c.primaries, c.transfer, c.matrix, c.full_range), (Some(9), Some(16), Some(9), Some(false)));
    assert_fields(
        &out,
        &[
            "\"color_primaries\": \"bt2020\"",
            "\"color_transfer\": \"smpte2084\"",
            "\"color_space\": \"bt2020nc\"",
            "\"color_range\": \"tv\"",
            "\"sample_aspect_ratio\": \"3:2\"",
        ],
    );
    fs::remove_file(out).unwrap();
}

#[test]
fn vp9_vpcc_colour_and_pixel_aspect_survive_mp4_to_matroska_and_back() {
    // issue: KU-066
    let source = FileSource::open(&fixtures().join("webm-vp9-opus.webm")).unwrap();
    let mut source = MatroskaDemuxer::open(Box::new(source), MediaLimits::DEFAULT).unwrap();
    // vpcC version 1: profile 0, level 3.1, 8 bits, 4:2:0 colocated (1), full range; BT.709.
    let vpcc = vec![1, 0, 0, 0, 0, 31, 0x80 | 1 << 1 | 1, 1, 1, 1, 0, 0];
    let fake = video_only(&mut source, |t| DemuxTrack {
        config: CodecConfig::Vp9(Some(vpcc.clone())),
        colour: None,
        pixel_aspect: Some((4, 1)),
        ..t
    });
    let mut inputs: Vec<Box<dyn Demuxer>> = vec![Box::new(fake)];
    let out = scratch("vp9-vpcc.webm");
    mkv_mux::write(&mut inputs, &out, &MediaLimits::DEFAULT).unwrap();
    let back = mkv_demux::tests::open_path(&out).unwrap();
    let t = &back.tracks()[0];
    assert_eq!(t.config, CodecConfig::Vp9(Some(vpcc.clone())), "the vpcC comes back from CodecPrivate and Colour");
    assert_eq!(t.colour, Some(VideoColour { primaries: Some(1), transfer: Some(1), matrix: Some(1), full_range: Some(true) }));
    assert_eq!(t.pixel_aspect, Some((4, 1)));
    assert_fields(&out, &["\"color_primaries\": \"bt709\"", "\"color_range\": \"pc\"", "\"sample_aspect_ratio\": \"4:1\""]);
    // And on to MP4: the same vpcC.
    let mut again: Vec<Box<dyn Demuxer>> = vec![Box::new(back)];
    let mp4 = scratch("vp9-vpcc.mp4");
    mp4_mux::write(&mut again, &mp4, &MediaLimits::DEFAULT).unwrap();
    let m = mp4_demux::tests::open_path(&mp4).unwrap();
    assert_eq!(m.tracks()[0].config, CodecConfig::Vp9(Some(vpcc)));
    assert_eq!(m.tracks()[0].pixel_aspect, Some((4, 1)));
    fs::remove_file(out).unwrap();
    fs::remove_file(mp4).unwrap();
}
