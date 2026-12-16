// spec: Matroska Codec Specifications (IETF CELLAR, draft-ietf-cellar-codec), codec ID list;
// MP4 Registration Authority (mp4ra.org) sample entry codes and object type indications;
// Apple QuickTime File Format Specification, "Video Sample Description" and "Sound Sample
// Description" format lists; Microsoft documentation of WAVEFORMATEX (wFormatTag) and
// BITMAPINFOHEADER (biCompression), as mapped by the Matroska codec specification for
// A_MS/ACM and V_MS/VFW/FOURCC.
package com.ks.utility.media.codec

import com.ks.utility.media.CodecId
import com.ks.utility.media.internal.fourccAt

/** Codec names in each container's own vocabulary, mapped to [CodecId]. */
internal object Codecs {
    /** Matroska CodecID strings (draft-ietf-cellar-codec, sections "Video Codec Mappings", "Audio...", "Subtitle..."). */
    fun matroska(codecId: String, codecPrivate: ByteArray?): CodecId = when {
        codecId == "V_MPEG4/ISO/AVC" -> CodecId.H264
        codecId == "V_MPEGH/ISO/HEVC" -> CodecId.HEVC
        codecId == "V_AV1" -> CodecId.AV1
        codecId == "V_VP8" -> CodecId.VP8
        codecId == "V_VP9" -> CodecId.VP9
        codecId == "V_MPEG1" -> CodecId.MPEG1_VIDEO
        codecId == "V_MPEG2" -> CodecId.MPEG2_VIDEO
        codecId.startsWith("V_MPEG4/ISO/") -> CodecId.MPEG4_VIDEO // SP, ASP, AP
        codecId == "V_PRORES" -> CodecId.PRORES
        codecId == "V_THEORA" -> CodecId.THEORA
        codecId == "V_MJPEG" -> CodecId.MJPEG
        codecId == "V_MS/VFW/FOURCC" -> bitmapInfo(codecPrivate)
        codecId.startsWith("A_AAC") -> CodecId.AAC
        codecId == "A_MPEG/L3" -> CodecId.MP3
        codecId == "A_MPEG/L2" -> CodecId.MP2
        codecId == "A_AC3" || codecId.startsWith("A_AC3/") -> CodecId.AC3
        codecId == "A_EAC3" -> CodecId.EAC3
        codecId == "A_DTS" || codecId.startsWith("A_DTS/") -> CodecId.DTS
        codecId == "A_TRUEHD" || codecId == "A_MLP" -> CodecId.TRUEHD
        codecId == "A_FLAC" -> CodecId.FLAC
        codecId == "A_OPUS" -> CodecId.OPUS
        codecId == "A_VORBIS" -> CodecId.VORBIS
        codecId == "A_ALAC" -> CodecId.ALAC
        codecId.startsWith("A_PCM/") -> CodecId.PCM
        codecId == "A_MS/ACM" -> waveFormat(codecPrivate)
        codecId == "S_TEXT/UTF8" || codecId == "S_TEXT/ASCII" -> CodecId.SUBRIP
        codecId == "S_TEXT/SSA" -> CodecId.SSA
        codecId == "S_TEXT/ASS" -> CodecId.ASS
        codecId == "S_TEXT/WEBVTT" || codecId.startsWith("D_WEBVTT/") -> CodecId.WEBVTT
        codecId == "S_HDMV/PGS" -> CodecId.PGS
        codecId == "S_VOBSUB" -> CodecId.VOBSUB
        codecId == "S_DVBSUB" -> CodecId.DVB_SUBTITLE
        else -> CodecId.UNKNOWN
    }

    /** BITMAPINFOHEADER: biCompression is the FOURCC at octet 16 of the 40-octet header. */
    private fun bitmapInfo(header: ByteArray?): CodecId {
        if (header == null || header.size < 20) return CodecId.UNKNOWN
        return when (fourccAt(header, 16).uppercase()) {
            "H264", "AVC1", "X264" -> CodecId.H264
            "HEVC", "HVC1", "H265" -> CodecId.HEVC
            "WVC1", "WMV3" -> CodecId.VC1
            "XVID", "DIVX", "DX50", "FMP4", "MP4V" -> CodecId.MPEG4_VIDEO
            "MPG2" -> CodecId.MPEG2_VIDEO
            "MJPG" -> CodecId.MJPEG
            "VP80" -> CodecId.VP8
            "VP90" -> CodecId.VP9
            "AV01" -> CodecId.AV1
            else -> CodecId.UNKNOWN
        }
    }

    /** WAVEFORMATEX: wFormatTag is the little-endian 16-bit value at octet 0. */
    private fun waveFormat(header: ByteArray?): CodecId {
        if (header == null || header.size < 2) return CodecId.UNKNOWN
        return when ((header[0].toInt() and 0xFF) or ((header[1].toInt() and 0xFF) shl 8)) {
            0x0001, 0x0003, 0xFFFE -> CodecId.PCM // PCM, IEEE float, extensible (assumed PCM)
            0x0050 -> CodecId.MP2
            0x0055 -> CodecId.MP3
            0x00FF, 0x1610, 0x706D -> CodecId.AAC
            0x2000 -> CodecId.AC3
            0x2001 -> CodecId.DTS
            0xF1AC -> CodecId.FLAC
            else -> CodecId.UNKNOWN
        }
    }

    /**
     * MP4 and QuickTime sample entry codes (mp4ra.org "Sample entry codes"; QuickTime File Format
     * "Video Sample Description" and "Sound Sample Description"). `mp4v` and `mp4a` depend on the
     * `esds` object type indication, passed as [objectType] (mp4ra.org "Object Types").
     */
    fun mp4(format: String, objectType: Int?): CodecId = when (format) {
        "avc1", "avc2", "avc3", "avc4", "dva1", "dvav" -> CodecId.H264
        "hvc1", "hev1", "dvh1", "dvhe" -> CodecId.HEVC
        "av01", "dav1" -> CodecId.AV1
        "vp08" -> CodecId.VP8
        "vp09" -> CodecId.VP9
        "mp4v" -> when (objectType) {
            0x20 -> CodecId.MPEG4_VIDEO
            0x21 -> CodecId.H264
            0x23 -> CodecId.HEVC
            in 0x60..0x65 -> CodecId.MPEG2_VIDEO
            0x6A -> CodecId.MPEG1_VIDEO
            0x6C -> CodecId.MJPEG
            0xA3 -> CodecId.VC1
            else -> CodecId.UNKNOWN
        }
        "vc-1" -> CodecId.VC1
        "apch", "apcn", "apcs", "apco", "ap4h", "ap4x" -> CodecId.PRORES
        "jpeg", "mjpa", "mjpb" -> CodecId.MJPEG
        "m2v1", "mp2v", "hdv2", "hdv3", "hdv5", "hdv6", "xdv4", "xdv5", "xdvd" -> CodecId.MPEG2_VIDEO
        "mp4a" -> when (objectType) {
            0x40, 0x66, 0x67, 0x68 -> CodecId.AAC
            0x69, 0x6B -> CodecId.MP3 // MPEG-2 and MPEG-1 audio; layer III is by far the most common
            0xA5 -> CodecId.AC3
            0xA6 -> CodecId.EAC3
            0xA9, 0xAA, 0xAB, 0xAC -> CodecId.DTS
            0xAD -> CodecId.OPUS
            0xDD -> CodecId.VORBIS
            null -> CodecId.AAC // QuickTime files without esds: AAC is the only common case
            else -> CodecId.UNKNOWN
        }
        ".mp3" -> CodecId.MP3
        "ac-3", "sac3" -> CodecId.AC3
        "ec-3" -> CodecId.EAC3
        "dtsc", "dtsh", "dtsl", "dtse", "dtsx" -> CodecId.DTS
        "mlpa" -> CodecId.TRUEHD
        "fLaC" -> CodecId.FLAC
        "Opus" -> CodecId.OPUS
        "alac" -> CodecId.ALAC
        "lpcm", "sowt", "twos", "in24", "in32", "fl32", "fl64", "raw ", "ipcm", "fpcm" -> CodecId.PCM
        "tx3g", "text" -> CodecId.MOV_TEXT
        "wvtt" -> CodecId.WEBVTT
        "stpp" -> CodecId.TTML
        "c608" -> CodecId.EIA_608
        else -> CodecId.UNKNOWN
    }
}
