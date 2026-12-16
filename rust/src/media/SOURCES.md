# Rust `media`: sources

The clean-room record for `rust/src/media` (feature `media`; [clean-room rule](../../../specs/clean-room.md); [plan](../../../specs/plan-media-engine.md), section 0). Each source file also names, in its `// spec:` header, the document and sections it implements. All documents below are free to read. No FFmpeg, libav, libVLC, GStreamer, mpv or Media3 extractor source was opened to write this module; `ffprobe` and `ffmpeg` ran only as programs, on our own synthetic fixtures and on files we wrote, to compare results (the test oracle). The probe files are ports of media-core's own Kotlin (`kotlin/media-core`, whose record is [its SOURCES.md](../../../kotlin/media-core/SOURCES.md)), written from the same documents and checked field by field against media-core's answers (`rust/tests/media_probe.rs`).

The readers and writers keep their own records, written by the sessions that wrote them:

- [SOURCES-mp4.md](SOURCES-mp4.md): `mp4_demux.rs`, `mp4_mux.rs`;
- [SOURCES-mkv.md](SOURCES-mkv.md): `mkv_demux.rs`, `mkv_mux.rs`;
- [SOURCES-ts.md](SOURCES-ts.md): `ts_demux.rs`.

| File or component | Document and version | Sections or tables | Date | Session |
|---|---|---|---|---|
| `ebml.rs` | RFC 8794, Extensible Binary Meta Language (2020) | §4 VINT, §5 Element ID, §6 Element Data Size (§6.2 unknown size), §7 data types, §11.2-§11.3 EBML header and global elements | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `matroska.rs` | RFC 9559, Matroska Media Container Format Specification (2024) | §5.1 Segment children; §5.1.1 SeekHead; §5.1.2 Info; §5.1.3 Cluster; §5.1.4 Tracks, TrackEntry, Video, Colour, Audio, ContentEncodings, BlockAdditionMapping; §5.1.5 Cues; §5.1.8 Tags | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `matroska.rs` | Matroska Tags specification (matroska.org); WebM container guidelines (webmproject.org) | statistics tags `DURATION`, `NUMBER_OF_BYTES`, `BPS`, `NUMBER_OF_FRAMES`; DocType `webm` | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `codecs.rs` | Matroska Codec Specifications (IETF CELLAR draft-ietf-cellar-codec); Microsoft WAVEFORMATEX and BITMAPINFOHEADER documentation; MP4 Registration Authority (mp4ra.org) | CodecID lists; A_MS/ACM, V_MS/VFW/FOURCC; sample entry codes; object type indications | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `codecs.rs` | AV1 Codec ISO Media File Format Binding v1.2.0; VP Codec ISO Media File Format Binding v1.0; Dolby Vision Streams Within the ISO Base Media File Format | §2.3 `av1C` (AV1 spec §6.4.2 BitDepth); §2.2 `vpcC`; §3.2 `dvcC`/`dvvC`/`dvwC` | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `parameter_sets.rs` | ITU-T H.264, H.265, H.273 (editions in force on 2026-12-14) | H.264 §7.3.1, §7.3.2.1.1, §7.3.2.1.1.1, §7.4.2.1.1, §9.1, Annex E §E.1.1; H.265 §7.3.1.1, §7.3.2.2.1, §7.3.3, §7.3.4, §7.3.7, §7.4.8, §9.2, Annex E §E.2.1; H.273 code points | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `boxes.rs`, `mp4.rs` | ISO/IEC 14496-12 (on ISO's list of freely available standards) | §4.2 boxes; §4.3 `ftyp`; §8.2.2 `mvhd`; §8.3.2 `tkhd`; §8.3.3 `tref`; §8.4.2 `mdhd`; §8.4.3 `hdlr`; §8.4.6 `elng`; §8.5.2 sample entries; §8.6.1.2 `stts`; §8.6.6 `elst`; §8.7.3 `stsz`/`stz2`; §8.8 `mvex`, `mehd`, `trex`, `moof`, `tfhd`, `trun`; §8.12 `sinf`/`frma`; §12.1.4 `pasp`; §12.1.5 `colr` | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `mp4.rs` | Apple QuickTime File Format Specification (current online edition); 3GPP TS 26.245 | sound sample descriptions v1 and v2; `colr` `nclc`; `mdcv`; `clli`; `ilst`; user data text; language codes; `esds` atom; chapter lists; TS 26.245 §5.16 `tx3g` | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `mp4.rs` | ETSI TS 102 366; ATSC A/52:2018; Opus in ISOBMFF v0.6.8 with RFC 7845; FLAC in ISOBMFF v0.0.4 with RFC 9639 | Annex F `dac3`, `dec3`, Table F.6.1; A/52 Tables 5.6 and 5.8; §4.3.2 `dOps`, RFC 7845 §5.1; §3.3.2 `dfLa`, RFC 9639 §8.2 | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `probe.rs` (`detect`) | RFC 8794 §11.2; ISO/IEC 14496-12 §4.2-§4.3; ITU-T H.222.0 §2.4.3.2; RFC 3533 §6; RFC 9639 §6; Microsoft RIFF and ASF documentation; Adobe FLV specification v10.1 Annex E.2; id3.org ID3v2.4.0 §3.1 | signatures only | 2026-12-14 | Claude (Opus), Rust media phase 1 |
| `model.rs`, `error.rs`, `source.rs`, `demux.rs`, `merge.rs` | none: our own types, the shared packet model and the public API | | 2026-12-14 | Claude (Opus), Rust media phase 1 |

## Not from a free specification

- **`avcC` and `hvcC`** (ISO/IEC 14496-15, not free): the probe reads only the octets needed to reach the profile, the bit depth and the parameter-set arrays; the parameter sets themselves are parsed from H.264 and H.265. Checked against the ffprobe oracle on our own synthetic fixtures (plan section 0, "observed bytes").
- **The `esds` descriptors** (ISO/IEC 14496-1, not free): the probe reads only the object type indication, checked the same way.
- **AudioSpecificConfig** (ISO/IEC 14496-3, not free) is not parsed by the probe: AAC channel counts come from the sample entry.
