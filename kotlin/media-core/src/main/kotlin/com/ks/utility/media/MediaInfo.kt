// spec: none (the probe model; field meanings cite their sources where they are read:
// matroska/MatroskaProbe.kt and isobmff/Mp4Probe.kt). Colour code points: ITU-T H.273.
package com.ks.utility.media

/** The container families media-core recognises. Only some are read; see [readable]. */
enum class ContainerFormat(
    /** Whether [MediaProbe.probe] reads this container's tracks. */
    val readable: Boolean,
) {
    /** Matroska (`.mkv`, `.mka`, `.mks`). */
    MATROSKA(true),

    /** WebM, the Matroska profile with DocType `webm`. */
    WEBM(true),

    /** ISO base media file format (`.mp4`, `.m4v`, 3GP). */
    MP4(true),

    /** QuickTime (`.mov`): major brand `qt  `, or the older files with no `ftyp`. */
    MOV(true),

    /** MPEG-4 audio (`.m4a`, `.m4b`): major brand `M4A ` or `M4B `. */
    M4A(true),

    /** MPEG transport stream, 188-byte packets (`.ts`). Recognised, not read yet. */
    MPEG_TS(false),

    /** Blu-ray transport stream, 192-byte packets (`.m2ts`). Recognised, not read yet. */
    M2TS(false),

    /** Ogg (`.ogg`, `.opus`, `.oga`). Recognised, not read yet. */
    OGG(false),

    /** Native FLAC. Recognised, not read yet. */
    FLAC(false),

    /** MP3 (an ID3v2 tag or an MPEG audio frame first). Recognised, not read yet. */
    MP3(false),

    /** AAC in ADTS frames. Recognised, not read yet. */
    ADTS(false),

    /** RIFF WAVE. Recognised, not read yet. */
    WAV(false),

    /** RIFF AVI. Recognised, not planned. */
    AVI(false),

    /** ASF (WMV, WMA). Recognised, not planned. */
    ASF(false),

    /** Flash video. Recognised, not planned. */
    FLV(false),

    /** Not recognised. */
    UNKNOWN(false),
}

/** What a track carries. */
enum class TrackType { VIDEO, AUDIO, SUBTITLE, OTHER }

/** The codecs media-core names. A codec it does not know is [UNKNOWN], with its raw tag kept in [TrackInfo.codecTag]. */
enum class CodecId(
    /** The kind of track this codec belongs to. */
    val type: TrackType,
) {
    H264(TrackType.VIDEO),
    HEVC(TrackType.VIDEO),
    AV1(TrackType.VIDEO),
    VP8(TrackType.VIDEO),
    VP9(TrackType.VIDEO),
    MPEG1_VIDEO(TrackType.VIDEO),
    MPEG2_VIDEO(TrackType.VIDEO),
    MPEG4_VIDEO(TrackType.VIDEO),
    VC1(TrackType.VIDEO),
    PRORES(TrackType.VIDEO),
    MJPEG(TrackType.VIDEO),
    THEORA(TrackType.VIDEO),

    AAC(TrackType.AUDIO),
    MP3(TrackType.AUDIO),
    MP2(TrackType.AUDIO),
    AC3(TrackType.AUDIO),
    EAC3(TrackType.AUDIO),
    DTS(TrackType.AUDIO),
    TRUEHD(TrackType.AUDIO),
    FLAC(TrackType.AUDIO),
    OPUS(TrackType.AUDIO),
    VORBIS(TrackType.AUDIO),
    ALAC(TrackType.AUDIO),
    PCM(TrackType.AUDIO),

    SUBRIP(TrackType.SUBTITLE),
    WEBVTT(TrackType.SUBTITLE),
    SSA(TrackType.SUBTITLE),
    ASS(TrackType.SUBTITLE),
    PGS(TrackType.SUBTITLE),
    VOBSUB(TrackType.SUBTITLE),
    DVB_SUBTITLE(TrackType.SUBTITLE),
    MOV_TEXT(TrackType.SUBTITLE),
    TTML(TrackType.SUBTITLE),
    EIA_608(TrackType.SUBTITLE),

    UNKNOWN(TrackType.OTHER),
}

/** How a video track's picture is to be shown. */
enum class HdrFormat {
    /** Standard dynamic range, or nothing in the file says otherwise. */
    SDR,

    /** SMPTE ST 2084 (PQ) transfer: HDR10 (and HDR10+, which headers cannot tell apart). */
    HDR10,

    /** ARIB STD-B67 (HLG) transfer. */
    HLG,

    /** A Dolby Vision configuration record is present; see [VideoInfo.dolbyVision] for its base layer. */
    DOLBY_VISION,
}

/** Things about a file's layout that matter to players and servers. */
enum class LayoutIssue {
    /** Matroska: the Tracks element comes after the first Cluster (SF-075, KU-042); Media3 cannot play it. */
    TRACKS_AFTER_CLUSTERS,

    /** Matroska: the Cues are found only through a second, chained SeekHead. */
    CHAINED_SEEK_HEAD,

    /** Matroska: no Cues were found, so seeking needs a scan. */
    NO_CUES,

    /** MP4/MOV: the `moov` box comes after the media data, so streaming must fetch the end first. */
    MOOV_AT_END,

    /** MP4: the file is fragmented (`moof` boxes). */
    FRAGMENTED,

    /** A track's samples are encrypted (Matroska ContentEncryption, MP4 `encv`/`enca`). */
    ENCRYPTED,
}

/** A probed file: its container, tracks and timing. Made by [MediaProbe]. */
class MediaInfo internal constructor(
    /** The container. */
    val container: ContainerFormat,
    /** MP4/MOV major brand (`isom`, `qt  `), or Matroska DocType (`matroska`, `webm`). */
    val brand: String?,
    /** The presentation's duration in microseconds, or null when the file does not say. */
    val durationUs: Long?,
    /** The file's size in bytes, or [ByteSource.UNKNOWN_SIZE]. */
    val sizeBytes: Long,
    /** The file's title, if it names one. */
    val title: String?,
    /** The program that wrote the file (Matroska WritingApp, MP4 `©too`), if named. */
    val writingApp: String?,
    /** The tracks, in file order. */
    val tracks: List<TrackInfo>,
    /** Layout findings. */
    val layoutIssues: Set<LayoutIssue>,
) {
    /** The average bit rate of the whole file in bits per second, when size and duration are known. */
    val bitRate: Long?
        get() = if (sizeBytes > 0 && durationUs != null && durationUs > 0) sizeBytes * 8_000_000 / durationUs else null

    /** The tracks of [type]. */
    fun tracks(type: TrackType): List<TrackInfo> = tracks.filter { it.type == type }

    override fun toString() =
        "MediaInfo($container brand=$brand durationUs=$durationUs size=$sizeBytes title=$title app=$writingApp " +
            "issues=$layoutIssues tracks=$tracks)"
}

/** One track of a probed file. */
class TrackInfo internal constructor(
    /** The track's number in its container (Matroska TrackNumber, MP4 `track_ID`). */
    val id: Long,
    /** What it carries. */
    val type: TrackType,
    /** The codec, or [CodecId.UNKNOWN]. */
    val codec: CodecId,
    /** The container's own codec tag (Matroska CodecID `V_MPEG4/ISO/AVC`, MP4 sample entry `avc1`). */
    val codecTag: String,
    /** The language: a BCP 47 tag when the file gives one, else its ISO 639-2 code; null when undetermined. */
    val language: String?,
    /** The track's name, if the file gives one. */
    val name: String?,
    /** Whether the file marks this track as a default choice (Matroska FlagDefault, MP4 track enabled). */
    val isDefault: Boolean,
    /** Whether the file marks this track as forced (Matroska FlagForced). */
    val isForced: Boolean,
    /** The track's duration in microseconds, if known. */
    val durationUs: Long?,
    /** The bytes of the track's samples, if known (MP4 sample sizes, Matroska statistics tags). */
    val sizeBytes: Long?,
    /** The track's average bit rate in bits per second, if known. */
    val bitRate: Long?,
    /** The number of samples (frames), if known. */
    val sampleCount: Long?,
    /** Whether the samples are encrypted. */
    val encrypted: Boolean,
    /** Video properties, for video tracks. */
    val video: VideoInfo?,
    /** Audio properties, for audio tracks. */
    val audio: AudioInfo?,
) {
    override fun toString() =
        "Track($id $type $codec '$codecTag' lang=$language name=$name default=$isDefault forced=$isForced " +
            "durationUs=$durationUs size=$sizeBytes bitRate=$bitRate samples=$sampleCount enc=$encrypted" +
            (video?.let { " $it" } ?: "") + (audio?.let { " $it" } ?: "") + ")"
}

/** A video track's picture. */
class VideoInfo internal constructor(
    /** Coded width in pixels. */
    val width: Int,
    /** Coded height in pixels. */
    val height: Int,
    /** Display width when it differs from [width] (non-square pixels), else [width]. */
    val displayWidth: Int,
    /** Display height when it differs from [height], else [height]. */
    val displayHeight: Int,
    /** Average frames per second, if known. */
    val frameRate: Double?,
    /** Bits per colour sample (8, 10, 12), if the file or codec configuration says. */
    val bitDepth: Int?,
    /** Colour description, if the file has one. */
    val colour: ColourInfo?,
    /** The Dolby Vision configuration, if present. */
    val dolbyVision: DolbyVisionConfig?,
) {
    /** The dynamic range the headers describe. */
    val hdr: HdrFormat
        get() = when {
            dolbyVision != null -> HdrFormat.DOLBY_VISION
            colour?.transfer == ColourInfo.TRANSFER_PQ -> HdrFormat.HDR10
            colour?.transfer == ColourInfo.TRANSFER_HLG -> HdrFormat.HLG
            else -> HdrFormat.SDR
        }

    override fun toString() =
        "Video(${width}x$height display=${displayWidth}x$displayHeight fps=$frameRate depth=$bitDepth hdr=$hdr " +
            "colour=$colour dv=$dolbyVision)"
}

/**
 * Colour description, as ITU-T H.273 code points (the values Matroska's Colour element, the MP4
 * `colr` box and the codecs' own headers all use). Null fields are not stated in the file.
 */
class ColourInfo internal constructor(
    /** H.273 ColourPrimaries (1 BT.709, 9 BT.2020). */
    val primaries: Int?,
    /** H.273 TransferCharacteristics (1 BT.709, 16 PQ, 18 HLG). */
    val transfer: Int?,
    /** H.273 MatrixCoefficients (1 BT.709, 9 BT.2020 non-constant). */
    val matrix: Int?,
    /** True for full range, false for limited (video) range. */
    val fullRange: Boolean?,
    /** Whether mastering display metadata (SMPTE ST 2086) is present. */
    val masteringDisplay: Boolean,
    /** Maximum content light level in cd/m², if stated. */
    val maxCll: Int?,
    /** Maximum frame-average light level in cd/m², if stated. */
    val maxFall: Int?,
) {
    override fun toString() =
        "Colour(primaries=$primaries transfer=$transfer matrix=$matrix full=$fullRange mastering=$masteringDisplay " +
            "maxCll=$maxCll maxFall=$maxFall)"

    companion object {
        /** H.273 TransferCharacteristics 16: SMPTE ST 2084 (PQ). */
        const val TRANSFER_PQ = 16

        /** H.273 TransferCharacteristics 18: ARIB STD-B67 (HLG). */
        const val TRANSFER_HLG = 18
    }
}

/** A Dolby Vision configuration record (`dvcC`/`dvvC`). */
class DolbyVisionConfig internal constructor(
    /** Dolby Vision profile (5, 7, 8, ...). */
    val profile: Int,
    /** Dolby Vision level. */
    val level: Int,
    /** Whether a reference processing unit is present. */
    val rpuPresent: Boolean,
    /** Whether an enhancement layer is present. */
    val enhancementLayerPresent: Boolean,
    /** Whether a base layer is present. */
    val baseLayerPresent: Boolean,
    /** The base layer's compatibility: 0 none, 1 HDR10, 2 SDR, 4 HLG. */
    val baseLayerCompatibility: Int,
) {
    override fun toString() =
        "DolbyVision(profile=$profile level=$level rpu=$rpuPresent el=$enhancementLayerPresent bl=$baseLayerPresent " +
            "compat=$baseLayerCompatibility)"
}

/** An audio track's sound. */
class AudioInfo internal constructor(
    /** Samples per second, if known. */
    val sampleRate: Int?,
    /** Channel count, if known. */
    val channels: Int?,
    /** Bits per sample, for codecs that have one (PCM, FLAC, ALAC). */
    val bitDepth: Int?,
) {
    override fun toString() = "Audio(rate=$sampleRate channels=$channels depth=$bitDepth)"
}
