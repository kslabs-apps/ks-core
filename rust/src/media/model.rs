// spec: none (the probe model, the same as media-core's `MediaInfo.kt`; field meanings cite their
// sources where they are read: matroska.rs and mp4.rs). Colour code points: ITU-T H.273.

//! What a probe says about a file: container, tracks, codecs, timing, colour.

/// The container families the probe recognises. Only some are read; see [`ContainerFormat::readable`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ContainerFormat {
    /// Matroska (`.mkv`, `.mka`, `.mks`).
    Matroska,
    /// WebM, the Matroska profile with DocType `webm`.
    Webm,
    /// ISO base media file format (`.mp4`, `.m4v`, 3GP).
    Mp4,
    /// QuickTime (`.mov`): major brand `qt  `, or the older files with no `ftyp`.
    Mov,
    /// MPEG-4 audio (`.m4a`, `.m4b`): major brand `M4A ` or `M4B `.
    M4a,
    /// MPEG transport stream, 188-byte packets (`.ts`). Recognised, not probed.
    MpegTs,
    /// Blu-ray transport stream, 192-byte packets (`.m2ts`). Recognised, not probed.
    M2ts,
    /// Ogg. Recognised, not read.
    Ogg,
    /// Native FLAC. Recognised, not read.
    Flac,
    /// MP3 (an ID3v2 tag or an MPEG audio frame first). Recognised, not read.
    Mp3,
    /// AAC in ADTS frames. Recognised, not read.
    Adts,
    /// RIFF WAVE. Recognised, not read.
    Wav,
    /// RIFF AVI. Recognised, not planned.
    Avi,
    /// ASF (WMV, WMA). Recognised, not planned.
    Asf,
    /// Flash video. Recognised, not planned.
    Flv,
    /// Not recognised.
    Unknown,
}

impl ContainerFormat {
    /// Whether [`crate::media::probe`] reads this container's tracks.
    pub fn readable(self) -> bool {
        matches!(self, Self::Matroska | Self::Webm | Self::Mp4 | Self::Mov | Self::M4a)
    }

    /// The name media-core gives the same value (`MATROSKA`, `MPEG_TS`), for logs and parity tests.
    pub fn name(self) -> &'static str {
        match self {
            Self::Matroska => "MATROSKA",
            Self::Webm => "WEBM",
            Self::Mp4 => "MP4",
            Self::Mov => "MOV",
            Self::M4a => "M4A",
            Self::MpegTs => "MPEG_TS",
            Self::M2ts => "M2TS",
            Self::Ogg => "OGG",
            Self::Flac => "FLAC",
            Self::Mp3 => "MP3",
            Self::Adts => "ADTS",
            Self::Wav => "WAV",
            Self::Avi => "AVI",
            Self::Asf => "ASF",
            Self::Flv => "FLV",
            Self::Unknown => "UNKNOWN",
        }
    }
}

/// What a track carries.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum TrackType {
    Video,
    Audio,
    Subtitle,
    Other,
}

impl TrackType {
    /// media-core's name for it (`VIDEO`).
    pub fn name(self) -> &'static str {
        match self {
            Self::Video => "VIDEO",
            Self::Audio => "AUDIO",
            Self::Subtitle => "SUBTITLE",
            Self::Other => "OTHER",
        }
    }
}

macro_rules! codecs {
    ($($id:ident $name:literal $kind:ident,)*) => {
        /// The codecs the probe names. A codec it does not know is [`CodecId::Unknown`], with its
        /// raw tag kept in [`TrackInfo::codec_tag`].
        #[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
        pub enum CodecId { $($id,)* }

        impl CodecId {
            /// The kind of track this codec belongs to.
            pub fn track_type(self) -> TrackType {
                match self { $(Self::$id => TrackType::$kind,)* }
            }

            /// media-core's name for it (`H264`, `MPEG2_VIDEO`).
            pub fn name(self) -> &'static str {
                match self { $(Self::$id => $name,)* }
            }
        }
    };
}

codecs! {
    H264 "H264" Video,
    Hevc "HEVC" Video,
    Av1 "AV1" Video,
    Vp8 "VP8" Video,
    Vp9 "VP9" Video,
    Mpeg1Video "MPEG1_VIDEO" Video,
    Mpeg2Video "MPEG2_VIDEO" Video,
    Mpeg4Video "MPEG4_VIDEO" Video,
    Vc1 "VC1" Video,
    Prores "PRORES" Video,
    Mjpeg "MJPEG" Video,
    Theora "THEORA" Video,
    Aac "AAC" Audio,
    Mp3 "MP3" Audio,
    Mp2 "MP2" Audio,
    Ac3 "AC3" Audio,
    Eac3 "EAC3" Audio,
    Dts "DTS" Audio,
    Truehd "TRUEHD" Audio,
    Flac "FLAC" Audio,
    Opus "OPUS" Audio,
    Vorbis "VORBIS" Audio,
    Alac "ALAC" Audio,
    Pcm "PCM" Audio,
    Subrip "SUBRIP" Subtitle,
    Webvtt "WEBVTT" Subtitle,
    Ssa "SSA" Subtitle,
    Ass "ASS" Subtitle,
    Pgs "PGS" Subtitle,
    Vobsub "VOBSUB" Subtitle,
    DvbSubtitle "DVB_SUBTITLE" Subtitle,
    MovText "MOV_TEXT" Subtitle,
    Ttml "TTML" Subtitle,
    Eia608 "EIA_608" Subtitle,
    Unknown "UNKNOWN" Other,
}

/// How a video track's picture is to be shown.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum HdrFormat {
    /// Standard dynamic range, or nothing in the file says otherwise.
    Sdr,
    /// SMPTE ST 2084 (PQ) transfer: HDR10 (and HDR10+, which headers cannot tell apart).
    Hdr10,
    /// ARIB STD-B67 (HLG) transfer.
    Hlg,
    /// A Dolby Vision configuration record is present; see [`VideoInfo::dolby_vision`].
    DolbyVision,
}

impl HdrFormat {
    /// media-core's name for it (`HDR10`).
    pub fn name(self) -> &'static str {
        match self {
            Self::Sdr => "SDR",
            Self::Hdr10 => "HDR10",
            Self::Hlg => "HLG",
            Self::DolbyVision => "DOLBY_VISION",
        }
    }
}

/// Things about a file's layout that matter to players and servers.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum LayoutIssue {
    /// Matroska: the Tracks element comes after the first Cluster (SF-075, KU-042).
    TracksAfterClusters,
    /// Matroska: the Cues are found only through a second, chained SeekHead.
    ChainedSeekHead,
    /// Matroska: no Cues were found, so seeking needs a scan.
    NoCues,
    /// MP4/MOV: the `moov` box comes after the media data.
    MoovAtEnd,
    /// MP4: the file is fragmented (`moof` boxes, or `mvex` in `moov`).
    Fragmented,
    /// A track's samples are encrypted (Matroska ContentEncryption, MP4 `encv`/`enca`).
    Encrypted,
}

impl LayoutIssue {
    /// media-core's name for it (`MOOV_AT_END`).
    pub fn name(self) -> &'static str {
        match self {
            Self::TracksAfterClusters => "TRACKS_AFTER_CLUSTERS",
            Self::ChainedSeekHead => "CHAINED_SEEK_HEAD",
            Self::NoCues => "NO_CUES",
            Self::MoovAtEnd => "MOOV_AT_END",
            Self::Fragmented => "FRAGMENTED",
            Self::Encrypted => "ENCRYPTED",
        }
    }
}

/// A probed file: its container, tracks and timing.
#[derive(Debug, Clone, PartialEq)]
pub struct MediaInfo {
    /// The container.
    pub container: ContainerFormat,
    /// MP4/MOV major brand (`isom`, `qt  `), or Matroska DocType (`matroska`, `webm`).
    pub brand: Option<String>,
    /// The presentation's duration in microseconds, if the file says.
    pub duration_us: Option<i64>,
    /// The file's size in bytes, if known.
    pub size_bytes: Option<u64>,
    /// The file's title, if it names one.
    pub title: Option<String>,
    /// The program that wrote the file (Matroska WritingApp, MP4 `©too`), if named.
    pub writing_app: Option<String>,
    /// The tracks, in file order.
    pub tracks: Vec<TrackInfo>,
    /// Layout findings, sorted.
    pub layout_issues: Vec<LayoutIssue>,
}

impl MediaInfo {
    /// The average bit rate of the whole file in bits per second, when size and duration are known.
    pub fn bit_rate(&self) -> Option<i64> {
        match (self.size_bytes, self.duration_us) {
            (Some(size), Some(d)) if size > 0 && d > 0 => Some((size as i128 * 8_000_000 / d as i128) as i64),
            _ => None,
        }
    }

    /// The tracks of `kind`.
    pub fn tracks_of(&self, kind: TrackType) -> impl Iterator<Item = &TrackInfo> {
        self.tracks.iter().filter(move |t| t.kind == kind)
    }
}

/// One track of a probed file.
#[derive(Debug, Clone, PartialEq)]
pub struct TrackInfo {
    /// The track's number in its container (Matroska TrackNumber, MP4 `track_ID`).
    pub id: u64,
    /// What it carries.
    pub kind: TrackType,
    /// The codec, or [`CodecId::Unknown`].
    pub codec: CodecId,
    /// The container's own codec tag (Matroska CodecID `V_MPEG4/ISO/AVC`, MP4 sample entry `avc1`).
    pub codec_tag: String,
    /// A BCP 47 tag when the file gives one, else its ISO 639-2 code; `None` when undetermined.
    pub language: Option<String>,
    /// The track's name, if the file gives one.
    pub name: Option<String>,
    /// Whether the file marks this track as a default choice.
    pub is_default: bool,
    /// Whether the file marks this track as forced (Matroska FlagForced).
    pub is_forced: bool,
    /// The track's duration in microseconds, if known.
    pub duration_us: Option<i64>,
    /// The bytes of the track's samples, if known.
    pub size_bytes: Option<i64>,
    /// The track's average bit rate in bits per second, if known.
    pub bit_rate: Option<i64>,
    /// The number of samples (frames), if known.
    pub sample_count: Option<i64>,
    /// Whether the samples are encrypted.
    pub encrypted: bool,
    /// Video properties, for video tracks.
    pub video: Option<VideoInfo>,
    /// Audio properties, for audio tracks.
    pub audio: Option<AudioInfo>,
}

/// A video track's picture.
#[derive(Debug, Clone, PartialEq)]
pub struct VideoInfo {
    /// Coded width in pixels.
    pub width: u32,
    /// Coded height in pixels.
    pub height: u32,
    /// Display width (differs from `width` for non-square pixels).
    pub display_width: u32,
    /// Display height.
    pub display_height: u32,
    /// Average frames per second, if known.
    pub frame_rate: Option<f64>,
    /// Bits per colour sample (8, 10, 12), if stated.
    pub bit_depth: Option<u32>,
    /// Colour description, if the file has one.
    pub colour: Option<ColourInfo>,
    /// The Dolby Vision configuration, if present.
    pub dolby_vision: Option<DolbyVisionConfig>,
}

impl VideoInfo {
    /// The dynamic range the headers describe.
    pub fn hdr(&self) -> HdrFormat {
        if self.dolby_vision.is_some() {
            return HdrFormat::DolbyVision;
        }
        match self.colour.as_ref().and_then(|c| c.transfer) {
            Some(ColourInfo::TRANSFER_PQ) => HdrFormat::Hdr10,
            Some(ColourInfo::TRANSFER_HLG) => HdrFormat::Hlg,
            _ => HdrFormat::Sdr,
        }
    }
}

/// Colour description as ITU-T H.273 code points; `None` fields are not stated in the file.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ColourInfo {
    /// H.273 ColourPrimaries (1 BT.709, 9 BT.2020).
    pub primaries: Option<u32>,
    /// H.273 TransferCharacteristics (1 BT.709, 16 PQ, 18 HLG).
    pub transfer: Option<u32>,
    /// H.273 MatrixCoefficients.
    pub matrix: Option<u32>,
    /// True for full range, false for limited range.
    pub full_range: Option<bool>,
    /// Whether mastering display metadata (SMPTE ST 2086) is present.
    pub mastering_display: bool,
    /// Maximum content light level in cd/m², if stated.
    pub max_cll: Option<u32>,
    /// Maximum frame-average light level in cd/m², if stated.
    pub max_fall: Option<u32>,
}

impl ColourInfo {
    /// H.273 TransferCharacteristics 16: SMPTE ST 2084 (PQ).
    pub const TRANSFER_PQ: u32 = 16;
    /// H.273 TransferCharacteristics 18: ARIB STD-B67 (HLG).
    pub const TRANSFER_HLG: u32 = 18;
}

/// A Dolby Vision configuration record (`dvcC`/`dvvC`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DolbyVisionConfig {
    pub profile: u32,
    pub level: u32,
    pub rpu_present: bool,
    pub enhancement_layer_present: bool,
    pub base_layer_present: bool,
    /// The base layer's compatibility: 0 none, 1 HDR10, 2 SDR, 4 HLG.
    pub base_layer_compatibility: u32,
}

/// An audio track's sound.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioInfo {
    /// Samples per second, if known.
    pub sample_rate: Option<u32>,
    /// Channel count, if known.
    pub channels: Option<u32>,
    /// Bits per sample, for codecs that have one (PCM, FLAC, ALAC).
    pub bit_depth: Option<u32>,
}
