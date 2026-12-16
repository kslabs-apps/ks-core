// spec: AV1 Codec ISO Media File Format Binding v1.2.0 §2.3 (AV1CodecConfigurationRecord);
// VP Codec ISO Media File Format Binding v1.0 §2.2 (VPCodecConfigurationRecord);
// Dolby Vision Streams Within the ISO Base Media File Format v2.x §3.2
// (DOVIDecoderConfigurationRecord); ITU-T H.264 §7.4.2.1.1 and Annex A §A.2.1-§A.2.4
// (profile_idc and the bit depths each profile allows); ITU-T H.265 §7.3.3 / §7.4.4 for the meaning of the HEVC
// profile fields. HEVCDecoderConfigurationRecord's octet layout is in ISO/IEC 14496-15, which is
// not free (plan §0): only its bit-depth octets are read here, and they are checked by the probe
// oracle on the fixture corpus.
package com.ks.utility.media.codec

import com.ks.utility.media.DolbyVisionConfig

/** Small readers of codec configuration records, for the probe's bit depth, colour and HDR fields. */
internal object CodecConfigs {
    /**
     * Bit depth from an AVCDecoderConfigurationRecord (`avcC`, Matroska V_MPEG4/ISO/AVC
     * CodecPrivate), whose octet 1 is profile_idc (H.264 §7.4.2.1.1): the Baseline, Main,
     * Extended and High profiles allow 8-bit samples only (H.264 Annex A, §A.2.1 to §A.2.4).
     * Other profiles (High 10 and up) need the SPS, which is not parsed yet: null.
     */
    fun avcBitDepth(record: ByteArray?): Int? {
        if (record == null || record.size < 4 || record[0].toInt() != 1) return null
        return if (record[1].toInt() and 0xFF in setOf(66, 77, 88, 100)) 8 else null
    }

    /**
     * Luma bit depth from an HEVCDecoderConfigurationRecord (`hvcC`, Matroska V_MPEGH/ISO/HEVC
     * CodecPrivate): octet 17's low three bits are bitDepthLumaMinus8. Null when the record is
     * too short or not version 1.
     */
    fun hevcBitDepth(record: ByteArray?): Int? {
        if (record == null || record.size < 23 || record[0].toInt() != 1) return null
        return (record[17].toInt() and 0x07) + 8
    }

    /**
     * Bit depth from an AV1CodecConfigurationRecord (`av1C`, Matroska V_AV1 CodecPrivate), §2.3.3:
     * octet 0 is marker(1)=1 and version(7)=1; octet 2 holds seq_tier_0(1), high_bitdepth(1),
     * twelve_bit(1), then the chroma fields. BitDepth = high_bitdepth ? (twelve_bit ? 12 : 10) : 8
     * (AV1 bitstream specification §6.4.2, color_config semantics).
     */
    fun av1BitDepth(record: ByteArray?): Int? {
        if (record == null || record.size < 4 || record[0].toInt() and 0xFF != 0x81) return null
        val flags = record[2].toInt() and 0xFF
        val high = flags and 0x40 != 0
        val twelve = flags and 0x20 != 0
        return if (high) (if (twelve) 12 else 10) else 8
    }

    /** A VPCodecConfigurationRecord's fields (§2.2): bit depth and the H.273 colour code points. */
    class Vp(val bitDepth: Int, val primaries: Int, val transfer: Int, val matrix: Int, val fullRange: Boolean)

    /**
     * Reads `vpcC` (a full box: version(8), flags(24) come first, then the record): profile(8),
     * level(8), bitDepth(4) chromaSubsampling(3) videoFullRangeFlag(1), colourPrimaries(8),
     * transferCharacteristics(8), matrixCoefficients(8).
     */
    fun vpcC(box: ByteArray?): Vp? {
        if (box == null || box.size < 10 || box[0].toInt() != 1) return null
        val packed = box[6].toInt() and 0xFF
        return Vp(
            bitDepth = packed ushr 4,
            primaries = box[7].toInt() and 0xFF,
            transfer = box[8].toInt() and 0xFF,
            matrix = box[9].toInt() and 0xFF,
            fullRange = packed and 0x01 != 0,
        )
    }

    /**
     * DOVIDecoderConfigurationRecord (`dvcC`, `dvvC`, `dvwC`; Matroska BlockAddIDExtraData), §3.2:
     * dv_version_major(8), dv_version_minor(8), dv_profile(7), dv_level(6), rpu_present_flag(1),
     * el_present_flag(1), bl_present_flag(1), dv_bl_signal_compatibility_id(4), reserved.
     */
    fun dolbyVision(record: ByteArray?): DolbyVisionConfig? {
        if (record == null || record.size < 5) return null
        val bits = ((record[2].toInt() and 0xFF) shl 8) or (record[3].toInt() and 0xFF)
        return DolbyVisionConfig(
            profile = bits ushr 9,
            level = (bits ushr 3) and 0x3F,
            rpuPresent = bits and 0x04 != 0,
            enhancementLayerPresent = bits and 0x02 != 0,
            baseLayerPresent = bits and 0x01 != 0,
            baseLayerCompatibility = (record[4].toInt() and 0xFF) ushr 4,
        )
    }

    /** Four-character codes Matroska's BlockAddIDType uses for Dolby Vision (Matroska Block Additional Mapping registry). */
    val DOLBY_VISION_BLOCK_ADD_TYPES = setOf(fourcc("dvcC"), fourcc("dvvC"), fourcc("dvwC"))

    fun fourcc(text: String): Long = text.fold(0L) { acc, c -> (acc shl 8) or (c.code.toLong() and 0xFF) }
}
