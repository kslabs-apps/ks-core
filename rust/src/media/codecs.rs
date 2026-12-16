// spec: Matroska Codec Specifications (IETF CELLAR, draft-ietf-cellar-codec), codec ID list;
// MP4 Registration Authority (mp4ra.org) sample entry codes and object type indications; Apple
// QuickTime File Format Specification, "Video Sample Description" and "Sound Sample Description"
// format lists; Microsoft documentation of WAVEFORMATEX (wFormatTag) and BITMAPINFOHEADER
// (biCompression), as the Matroska codec specification maps them for A_MS/ACM and V_MS/VFW/FOURCC.
// Configuration records: AV1 Codec ISO Media File Format Binding v1.2.0 §2.3 (av1C); VP Codec ISO
// Media File Format Binding v1.0 §2.2 (vpcC); Dolby Vision Streams Within the ISO Base Media File
// Format §3.2 (DOVIDecoderConfigurationRecord); ITU-T H.264 §7.4.2.1.1 and Annex A §A.2.1-§A.2.4
// (profile_idc and the bit depths each profile allows). HEVCDecoderConfigurationRecord is in
// ISO/IEC 14496-15, not free: only its bit-depth octet is read, checked by the probe oracle.
// The same mappings as media-core's `codec/Codecs.kt` and `codec/CodecConfigs.kt`.

//! Codec names in each container's vocabulary, and small readers of configuration records.

use super::model::{CodecId, DolbyVisionConfig};

/// Matroska CodecID strings (draft-ietf-cellar-codec, video, audio and subtitle mappings).
pub(crate) fn matroska(codec_id: &str, private: Option<&[u8]>) -> CodecId {
    use CodecId::*;
    match codec_id {
        "V_MPEG4/ISO/AVC" => H264,
        "V_MPEGH/ISO/HEVC" => Hevc,
        "V_AV1" => Av1,
        "V_VP8" => Vp8,
        "V_VP9" => Vp9,
        "V_MPEG1" => Mpeg1Video,
        "V_MPEG2" => Mpeg2Video,
        "V_PRORES" => Prores,
        "V_THEORA" => Theora,
        "V_MJPEG" => Mjpeg,
        "V_MS/VFW/FOURCC" => bitmap_info(private),
        "A_MPEG/L3" => Mp3,
        "A_MPEG/L2" => Mp2,
        "A_AC3" => Ac3,
        "A_EAC3" => Eac3,
        "A_DTS" => Dts,
        "A_TRUEHD" | "A_MLP" => Truehd,
        "A_FLAC" => Flac,
        "A_OPUS" => Opus,
        "A_VORBIS" => Vorbis,
        "A_ALAC" => Alac,
        "A_MS/ACM" => wave_format(private),
        "S_TEXT/UTF8" | "S_TEXT/ASCII" => Subrip,
        "S_TEXT/SSA" => Ssa,
        "S_TEXT/ASS" => Ass,
        "S_TEXT/WEBVTT" => Webvtt,
        "S_HDMV/PGS" => Pgs,
        "S_VOBSUB" => Vobsub,
        "S_DVBSUB" => DvbSubtitle,
        id if id.starts_with("V_MPEG4/ISO/") => Mpeg4Video,
        id if id.starts_with("A_AAC") => Aac,
        id if id.starts_with("A_AC3/") => Ac3,
        id if id.starts_with("A_DTS/") => Dts,
        id if id.starts_with("A_PCM/") => Pcm,
        id if id.starts_with("D_WEBVTT/") => Webvtt,
        _ => Unknown,
    }
}

/// BITMAPINFOHEADER: biCompression is the FOURCC at octet 16 of the 40-octet header.
fn bitmap_info(header: Option<&[u8]>) -> CodecId {
    let Some(h) = header.filter(|h| h.len() >= 20) else { return CodecId::Unknown };
    match h[16..20].to_ascii_uppercase().as_slice() {
        b"H264" | b"AVC1" | b"X264" => CodecId::H264,
        b"HEVC" | b"HVC1" | b"H265" => CodecId::Hevc,
        b"WVC1" | b"WMV3" => CodecId::Vc1,
        b"XVID" | b"DIVX" | b"DX50" | b"FMP4" | b"MP4V" => CodecId::Mpeg4Video,
        b"MPG2" => CodecId::Mpeg2Video,
        b"MJPG" => CodecId::Mjpeg,
        b"VP80" => CodecId::Vp8,
        b"VP90" => CodecId::Vp9,
        b"AV01" => CodecId::Av1,
        _ => CodecId::Unknown,
    }
}

/// WAVEFORMATEX: wFormatTag is the little-endian 16-bit value at octet 0.
fn wave_format(header: Option<&[u8]>) -> CodecId {
    let Some(h) = header.filter(|h| h.len() >= 2) else { return CodecId::Unknown };
    match u16::from_le_bytes([h[0], h[1]]) {
        0x0001 | 0x0003 | 0xFFFE => CodecId::Pcm,
        0x0050 => CodecId::Mp2,
        0x0055 => CodecId::Mp3,
        0x00FF | 0x1610 | 0x706D => CodecId::Aac,
        0x2000 => CodecId::Ac3,
        0x2001 => CodecId::Dts,
        0xF1AC => CodecId::Flac,
        _ => CodecId::Unknown,
    }
}

/// MP4 and QuickTime sample entry codes (mp4ra.org; QuickTime "Video/Sound Sample Description").
/// `mp4v` and `mp4a` depend on the `esds` object type indication (mp4ra.org "Object Types").
pub(crate) fn mp4(format: &[u8; 4], object_type: Option<u8>) -> CodecId {
    use CodecId::*;
    match format {
        b"avc1" | b"avc2" | b"avc3" | b"avc4" | b"dva1" | b"dvav" => H264,
        b"hvc1" | b"hev1" | b"dvh1" | b"dvhe" => Hevc,
        b"av01" | b"dav1" => Av1,
        b"vp08" => Vp8,
        b"vp09" => Vp9,
        b"mp4v" => match object_type {
            Some(0x20) => Mpeg4Video,
            Some(0x21) => H264,
            Some(0x23) => Hevc,
            Some(0x60..=0x65) => Mpeg2Video,
            Some(0x6A) => Mpeg1Video,
            Some(0x6C) => Mjpeg,
            Some(0xA3) => Vc1,
            _ => Unknown,
        },
        b"vc-1" => Vc1,
        b"apch" | b"apcn" | b"apcs" | b"apco" | b"ap4h" | b"ap4x" => Prores,
        b"jpeg" | b"mjpa" | b"mjpb" => Mjpeg,
        b"m2v1" | b"mp2v" | b"hdv2" | b"hdv3" | b"hdv5" | b"hdv6" | b"xdv4" | b"xdv5" | b"xdvd" => Mpeg2Video,
        b"mp4a" => match object_type {
            Some(0x40 | 0x66 | 0x67 | 0x68) => Aac,
            Some(0x69 | 0x6B) => Mp3, // MPEG-2 and MPEG-1 audio; layer III is by far the most common
            Some(0xA5) => Ac3,
            Some(0xA6) => Eac3,
            Some(0xA9..=0xAC) => Dts,
            Some(0xAD) => Opus,
            Some(0xDD) => Vorbis,
            None => Aac, // QuickTime files without esds: AAC is the only common case
            _ => Unknown,
        },
        b".mp3" => Mp3,
        b"ac-3" | b"sac3" => Ac3,
        b"ec-3" => Eac3,
        b"dtsc" | b"dtsh" | b"dtsl" | b"dtse" | b"dtsx" => Dts,
        b"mlpa" => Truehd,
        b"fLaC" => Flac,
        b"Opus" => Opus,
        b"alac" => Alac,
        b"lpcm" | b"sowt" | b"twos" | b"in24" | b"in32" | b"fl32" | b"fl64" | b"raw " | b"ipcm" | b"fpcm" => Pcm,
        b"tx3g" | b"text" => MovText,
        b"wvtt" => Webvtt,
        b"stpp" => Ttml,
        b"c608" => Eia608,
        _ => Unknown,
    }
}

/// Bit depth from an AVCDecoderConfigurationRecord, whose octet 1 is profile_idc (H.264
/// §7.4.2.1.1): Baseline, Main, Extended and High allow 8-bit samples only (Annex A §A.2.1-§A.2.4).
pub(crate) fn avc_bit_depth(record: Option<&[u8]>) -> Option<u32> {
    let r = record.filter(|r| r.len() >= 4 && r[0] == 1)?;
    matches!(r[1], 66 | 77 | 88 | 100).then_some(8)
}

/// Luma bit depth from an HEVCDecoderConfigurationRecord: octet 17's low three bits are
/// bitDepthLumaMinus8 (observed bytes; the record is in ISO/IEC 14496-15, not free).
pub(crate) fn hevc_bit_depth(record: Option<&[u8]>) -> Option<u32> {
    let r = record.filter(|r| r.len() >= 23 && r[0] == 1)?;
    Some((r[17] & 0x07) as u32 + 8)
}

/// Bit depth from an AV1CodecConfigurationRecord (§2.3.3): octet 0 is marker and version (0x81);
/// octet 2 holds seq_tier_0, high_bitdepth, twelve_bit (AV1 §6.4.2 color_config semantics).
pub(crate) fn av1_bit_depth(record: Option<&[u8]>) -> Option<u32> {
    let r = record.filter(|r| r.len() >= 4 && r[0] == 0x81)?;
    let high = r[2] & 0x40 != 0;
    let twelve = r[2] & 0x20 != 0;
    Some(if high { if twelve { 12 } else { 10 } } else { 8 })
}

/// A VPCodecConfigurationRecord's fields (§2.2): bit depth and the H.273 colour code points.
pub(crate) struct Vp {
    pub bit_depth: u32,
    pub primaries: u32,
    pub transfer: u32,
    pub matrix: u32,
    pub full_range: bool,
}

/// `vpcC` (a full box: version, flags, then profile, level, bitDepth(4) chromaSubsampling(3)
/// videoFullRangeFlag(1), colourPrimaries, transferCharacteristics, matrixCoefficients).
pub(crate) fn vpcc(b: &[u8]) -> Option<Vp> {
    if b.len() < 10 || b[0] != 1 {
        return None;
    }
    let packed = b[6];
    Some(Vp {
        bit_depth: (packed >> 4) as u32,
        primaries: b[7] as u32,
        transfer: b[8] as u32,
        matrix: b[9] as u32,
        full_range: packed & 0x01 != 0,
    })
}

/// DOVIDecoderConfigurationRecord (§3.2): dv_version_major(8), dv_version_minor(8), dv_profile(7),
/// dv_level(6), rpu_present_flag(1), el_present_flag(1), bl_present_flag(1),
/// dv_bl_signal_compatibility_id(4), reserved.
pub(crate) fn dolby_vision(record: Option<&[u8]>) -> Option<DolbyVisionConfig> {
    let r = record.filter(|r| r.len() >= 5)?;
    let bits = ((r[2] as u32) << 8) | r[3] as u32;
    Some(DolbyVisionConfig {
        profile: bits >> 9,
        level: (bits >> 3) & 0x3F,
        rpu_present: bits & 0x04 != 0,
        enhancement_layer_present: bits & 0x02 != 0,
        base_layer_present: bits & 0x01 != 0,
        base_layer_compatibility: (r[4] >> 4) as u32,
    })
}

/// Four-character codes Matroska's BlockAddIDType uses for Dolby Vision (Block Additional Mapping registry).
pub(crate) fn is_dolby_vision_block_add_type(value: u64) -> bool {
    [*b"dvcC", *b"dvvC", *b"dvwC"].iter().any(|c| u32::from_be_bytes(*c) as u64 == value)
}
