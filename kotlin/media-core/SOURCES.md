# media-core: sources

The clean-room record for `kotlin/media-core` ([clean-room rule](../../specs/clean-room.md); [plan](../../specs/plan-media-engine.md), section 0). Each source file also names, in its `// spec:` header, the document and sections it implements. All documents below are free to read. No FFmpeg, libav, libVLC, GStreamer, mpv or Media3 extractor source was opened to write this module; `ffprobe` ran only as a program on our own synthetic fixtures, to compare results (the test oracle). Session for every row: Claude (Opus), media-core phase 0, 2026-12-14; it had read no third-party media source.

| File or component | Document and version | Sections or tables |
|---|---|---|
| `ebml/Ebml.kt` | RFC 8794, Extensible Binary Meta Language (2020) | §4 VINT, §5 Element ID, §6 Element Data Size (§6.2 unknown size), §7 data types, §11.2-§11.3 EBML header and global elements |
| `matroska/MatroskaIds.kt`, `matroska/MatroskaProbe.kt`, `matroska/MatroskaLayout.kt`, `matroska/SeekHeads.kt` | RFC 9559, Matroska Media Container Format Specification (2024) | §5.1 Segment children; §5.1.1 SeekHead; §5.1.2 Info; §5.1.3 Cluster; §5.1.4 Tracks, TrackEntry, Video, Colour, Audio, ContentEncodings, BlockAdditionMapping; §5.1.5 Cues; §5.1.8 Tags; element IDs and defaults as the schema gives them |
| `matroska/MatroskaProbe.kt` | Matroska Tags specification (matroska.org) | statistics tags `DURATION`, `NUMBER_OF_BYTES`, `BPS`, `NUMBER_OF_FRAMES` |
| `matroska/MatroskaProbe.kt` | WebM container guidelines (webmproject.org) | DocType `webm` |
| `codec/Codecs.kt` | Matroska Codec Specifications, IETF CELLAR draft-ietf-cellar-codec | CodecID lists for video, audio and subtitles; A_MS/ACM and V_MS/VFW/FOURCC |
| `codec/Codecs.kt` | Microsoft documentation of WAVEFORMATEX and BITMAPINFOHEADER | `wFormatTag` values, `biCompression` at octet 16 |
| `codec/Codecs.kt` | MP4 Registration Authority (mp4ra.org) | sample entry codes; object type indications |
| `codec/Codecs.kt`, `isobmff/Mp4Probe.kt` | Apple QuickTime File Format Specification (developer.apple.com, current online edition) | atoms; video and sound sample descriptions (sound versions 1 and 2); `colr` `nclc`; `mdcv`; `clli`; `ilst`; user data text; Macintosh language code 0; `esds` atom; chapter lists (`chap`) |
| `isobmff/Boxes.kt`, `isobmff/Mp4Probe.kt` | ISO/IEC 14496-12, ISO base media file format (on ISO's list of freely available standards) | §4.2 boxes; §4.3 `ftyp`; §8.2.2 `mvhd`; §8.3.2 `tkhd`; §8.3.3 `tref`; §8.4.2 `mdhd` (§8.4.2.3 language); §8.4.3 `hdlr`; §8.4.6 `elng`; §8.5.2 sample entries; §8.6.1.2 `stts`; §8.6.6 `elst`; §8.7.3 `stsz`/`stz2`; §8.8 `mvex`, `mehd`, `trex`, `moof`, `tfhd`, `trun`; §8.12 `sinf`/`frma`; §12.1.4 `pasp`; §12.1.5 `colr` |
| `isobmff/Mp4Probe.kt` | 3GPP TS 26.245 (timed text) | §5.16 sample entry `tx3g` |
| `isobmff/Mp4Probe.kt` | ETSI TS 102 366 (AC-3, E-AC-3; edition in force on 2026-12-14) | Annex F: `dac3`, `dec3`, Table F.6.1 (`chan_loc`) |
| `isobmff/Mp4Probe.kt` | ATSC A/52:2018 | Table 5.6 (`fscod`), Table 5.8 (`acmod`) |
| `isobmff/Mp4Probe.kt` | Encapsulation of Opus in ISO Base Media File Format v0.6.8 (opus-codec.org); RFC 7845 | §4.3.2 `dOps`; RFC 7845 §5.1 (48 kHz output) |
| `isobmff/Mp4Probe.kt` | Encapsulation of FLAC in ISO Base Media File Format v0.0.4 (xiph.org); RFC 9639 | §3.3.2 `dfLa`; RFC 9639 §8.2 STREAMINFO |
| `codec/CodecConfigs.kt` | AV1 Codec ISO Media File Format Binding v1.2.0 (AOMedia); AV1 Bitstream and Decoding Process Specification | §2.3 `av1C`; §6.4.2 color_config (BitDepth) |
| `codec/CodecConfigs.kt` | VP Codec ISO Media File Format Binding v1.0 (webmproject.org) | §2.2 `vpcC` |
| `codec/CodecConfigs.kt` | Dolby Vision Streams Within the ISO Base Media File Format (dolby.com, free download) | §3.2 `dvcC`/`dvvC`/`dvwC` |
| `codec/CodecConfigs.kt`, `codec/ParameterSets.kt` | ITU-T H.264 (edition in force on 2026-12-14) | §7.3.1, §7.3.2.1.1, §7.3.2.1.1.1, §7.4.2.1.1, §9.1, Annex A §A.2.1-§A.2.4, Annex E §E.1.1 |
| `codec/ParameterSets.kt` | ITU-T H.265 (edition in force on 2026-12-14) | §7.3.1.1, §7.3.2.2.1, §7.3.3, §7.3.4, §7.3.7, §7.4.8 (7-61, 7-62), §9.2, Annex E §E.2.1 |
| `MediaInfo.kt`, `codec/ParameterSets.kt` | ITU-T H.273 (edition in force on 2026-12-14) | colour primaries, transfer characteristics, matrix coefficients code points |
| `MediaProbe.kt` (`detect`) | ITU-T H.222.0 §2.4.3.2; RFC 3533 §6; RFC 9639 §6; Microsoft RIFF and ASF documentation; Adobe FLV specification v10.1 Annex E.2; id3.org ID3v2.4.0 §3.1 | signatures only |

## Not from a free specification

- **HEVCDecoderConfigurationRecord (`hvcC`) and AVCDecoderConfigurationRecord (`avcC`) layouts** are in ISO/IEC 14496-15, which is not free. Only the octets needed to reach the profile, the bit depth and the parameter-set arrays are read; the parameter sets themselves are parsed from H.264 and H.265. The readings are checked against the ffprobe oracle on our own synthetic fixtures (plan section 0, "observed bytes").
- **The `esds` descriptors** (ISO/IEC 14496-1, not free): only the object type indication is read, checked the same way.
- **AudioSpecificConfig** (ISO/IEC 14496-3, not free) is not read: AAC channel counts come from the sample entry.

## Moved, not written here

`matroska/SeekHeads.kt` (with `CuesSearch` and `TracksLayout`) moved from `playback-engine` (KU-009, KU-042); its tests and `src/test/resources/matroska/chained-seekheads.mkv` moved with it.
