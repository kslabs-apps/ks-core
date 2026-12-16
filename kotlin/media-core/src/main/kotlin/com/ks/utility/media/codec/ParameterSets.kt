// spec: ITU-T H.264 §7.3.1 and §7.4.1 (NAL unit, emulation prevention), §7.3.2.1.1
// (seq_parameter_set_data), §7.3.2.1.1.1 (scaling_list), §9.1 (ue(v), se(v)), Annex E §E.1.1
// (vui_parameters); ITU-T H.265 §7.3.1.1 (NAL unit), §7.3.2.2.1
// (seq_parameter_set_rbsp), §7.3.3 (profile_tier_level), §7.3.4 (scaling_list_data), §7.3.7 and
// §7.4.8 equations 7-61 and 7-62 (st_ref_pic_set and its derived NumDeltaPocs), Annex E §E.2.1
// (vui_parameters); ITU-T H.273 for the colour code points. The decoder configuration records
// that carry the parameter sets (avcC, hvcC; ISO/IEC 14496-15, not free) are walked only as far
// as their parameter-set arrays, checked against the probe oracle on our own fixtures.
package com.ks.utility.media.codec

import com.ks.utility.media.ColourInfo

/**
 * Reads what the probe needs from H.264 and H.265 sequence parameter sets: the luma bit depth and
 * the VUI colour description (primaries, transfer, matrix, range). Used when the container states
 * no colour (no MP4 `colr`, no Matroska Colour), as many encoders write it only in the bitstream.
 */
internal object ParameterSets {
    /** What a sequence parameter set says about the picture; null fields were not present. */
    class Sps(val bitDepth: Int?, val primaries: Int?, val transfer: Int?, val matrix: Int?, val fullRange: Boolean?)

    /** The first SPS of an AVCDecoderConfigurationRecord, read; null when absent or not readable. */
    fun avc(record: ByteArray?): Sps? {
        if (record == null || record.size < 8 || record[0].toInt() != 1) return null
        val count = record[5].toInt() and 0x1F
        if (count == 0) return null
        val length = ((record[6].toInt() and 0xFF) shl 8) or (record[7].toInt() and 0xFF)
        if (8 + length > record.size || length < 4) return null
        return runCatching { avcSps(rbsp(record, 8 + 1, 8 + length)) }.getOrNull()
    }

    /** The first SPS (NAL unit type 33) of an HEVCDecoderConfigurationRecord, read; null when absent or not readable. */
    fun hevc(record: ByteArray?): Sps? {
        if (record == null || record.size < 23 || record[0].toInt() != 1) return null
        var at = 23
        repeat(record[22].toInt() and 0xFF) {
            if (at + 3 > record.size) return null
            val type = record[at].toInt() and 0x3F
            val count = ((record[at + 1].toInt() and 0xFF) shl 8) or (record[at + 2].toInt() and 0xFF)
            at += 3
            repeat(count) {
                if (at + 2 > record.size) return null
                val length = ((record[at].toInt() and 0xFF) shl 8) or (record[at + 1].toInt() and 0xFF)
                at += 2
                if (at + length > record.size) return null
                if (type == 33 && length > 2) return runCatching { hevcSps(rbsp(record, at + 2, at + length)) }.getOrNull()
                at += length
            }
        }
        return null
    }

    /**
     * [container]'s colour, each field it leaves unstated taken from [sps]'s VUI. Null when
     * neither states anything.
     */
    fun merge(container: ColourInfo?, sps: Sps?): ColourInfo? {
        if (sps == null || (sps.primaries == null && sps.transfer == null && sps.matrix == null && sps.fullRange == null)) return container
        return ColourInfo(
            primaries = container?.primaries ?: sps.primaries,
            transfer = container?.transfer ?: sps.transfer,
            matrix = container?.matrix ?: sps.matrix,
            fullRange = container?.fullRange ?: sps.fullRange,
            masteringDisplay = container?.masteringDisplay ?: false,
            maxCll = container?.maxCll,
            maxFall = container?.maxFall,
        )
    }

    /** §7.3.1 (both standards): the payload without its emulation prevention bytes (0x000003 → 0x0000). */
    private fun rbsp(bytes: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArray(to - from)
        var n = 0
        var zeros = 0
        for (i in from until to) {
            val b = bytes[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) { zeros = 0; continue }
            zeros = if (b == 0) zeros + 1 else 0
            out[n++] = b.toByte()
        }
        return out.copyOf(n)
    }

    /** H.264 §7.3.2.1.1, after the one-byte NAL header. */
    private fun avcSps(b: ByteArray): Sps {
        val r = Bits(b)
        val profile = r.u(8)
        r.u(8) // constraint_set flags, reserved_zero_2bits
        r.u(8) // level_idc
        r.ue() // seq_parameter_set_id
        var bitDepth = 8
        if (profile in HIGH_PROFILES) {
            val chroma = r.ue()
            if (chroma == 3) r.u(1)
            bitDepth = r.ue() + 8
            r.ue() // bit_depth_chroma_minus8
            r.u(1) // qpprime_y_zero_transform_bypass_flag
            if (r.u(1) == 1) { // seq_scaling_matrix_present_flag
                repeat(if (chroma != 3) 8 else 12) { i -> if (r.u(1) == 1) avcScalingList(r, if (i < 6) 16 else 64) }
            }
        }
        r.ue() // log2_max_frame_num_minus4
        when (r.ue()) { // pic_order_cnt_type
            0 -> r.ue()
            1 -> {
                r.u(1)
                r.se()
                r.se()
                repeat(r.ue()) { r.se() }
            }
        }
        r.ue() // max_num_ref_frames
        r.u(1) // gaps_in_frame_num_value_allowed_flag
        r.ue() // pic_width_in_mbs_minus1
        r.ue() // pic_height_in_map_units_minus1
        if (r.u(1) == 0) r.u(1) // frame_mbs_only_flag, mb_adaptive_frame_field_flag
        r.u(1) // direct_8x8_inference_flag
        if (r.u(1) == 1) repeat(4) { r.ue() } // frame_cropping
        return vui(r, bitDepth)
    }

    /** H.264 §7.3.2.1.1.1. */
    private fun avcScalingList(r: Bits, size: Int) {
        var last = 8
        var next = 8
        repeat(size) {
            if (next != 0) next = (last + r.se() + 256) % 256
            last = if (next == 0) last else next
        }
    }

    /** H.265 §7.3.2.2.1, after the two-byte NAL header. */
    private fun hevcSps(b: ByteArray): Sps {
        val r = Bits(b)
        r.u(4) // sps_video_parameter_set_id
        val maxSubLayersMinus1 = r.u(3)
        r.u(1) // sps_temporal_id_nesting_flag
        profileTierLevel(r, maxSubLayersMinus1)
        r.ue() // sps_seq_parameter_set_id
        if (r.ue() == 3) r.u(1) // chroma_format_idc, separate_colour_plane_flag
        r.ue() // pic_width_in_luma_samples
        r.ue() // pic_height_in_luma_samples
        if (r.u(1) == 1) repeat(4) { r.ue() } // conformance_window
        val bitDepth = r.ue() + 8
        r.ue() // bit_depth_chroma_minus8
        val pocLsbBits = r.ue() + 4
        val orderingAll = r.u(1) == 1
        repeat(if (orderingAll) maxSubLayersMinus1 + 1 else 1) { repeat(3) { r.ue() } }
        repeat(6) { r.ue() } // coding and transform block sizes, transform hierarchy depths
        if (r.u(1) == 1 && r.u(1) == 1) scalingListData(r) // scaling_list_enabled, sps_scaling_list_data_present
        r.u(1) // amp_enabled_flag
        r.u(1) // sample_adaptive_offset_enabled_flag
        if (r.u(1) == 1) { // pcm_enabled_flag
            r.u(4)
            r.u(4)
            r.ue()
            r.ue()
            r.u(1)
        }
        val sets = r.ue()
        if (sets > 64) error("num_short_term_ref_pic_sets out of range")
        val rps = ArrayList<Pair<IntArray, IntArray>>(sets)
        for (i in 0 until sets) rps += shortTermRefPicSet(r, i, rps)
        if (r.u(1) == 1) { // long_term_ref_pics_present_flag
            repeat(r.ue()) {
                r.u(pocLsbBits)
                r.u(1)
            }
        }
        r.u(1) // sps_temporal_mvp_enabled_flag
        r.u(1) // strong_intra_smoothing_enabled_flag
        return vui(r, bitDepth)
    }

    /** H.265 §7.3.3 with profilePresentFlag 1. */
    private fun profileTierLevel(r: Bits, maxSubLayersMinus1: Int) {
        r.skip(88) // general profile space, tier, profile, compatibility and constraint flags
        r.u(8) // general_level_idc
        val profilePresent = BooleanArray(maxSubLayersMinus1)
        val levelPresent = BooleanArray(maxSubLayersMinus1)
        for (i in 0 until maxSubLayersMinus1) {
            profilePresent[i] = r.u(1) == 1
            levelPresent[i] = r.u(1) == 1
        }
        if (maxSubLayersMinus1 > 0) for (i in maxSubLayersMinus1 until 8) r.u(2)
        for (i in 0 until maxSubLayersMinus1) {
            if (profilePresent[i]) r.skip(88)
            if (levelPresent[i]) r.u(8)
        }
    }

    /** H.265 §7.3.4. */
    private fun scalingListData(r: Bits) {
        for (sizeId in 0 until 4) {
            var matrixId = 0
            while (matrixId < 6) {
                if (r.u(1) == 0) {
                    r.ue()
                } else {
                    val coefficients = minOf(64, 1 shl (4 + (sizeId shl 1)))
                    if (sizeId > 1) r.se()
                    repeat(coefficients) { r.se() }
                }
                matrixId += if (sizeId == 3) 3 else 1
            }
        }
    }

    /**
     * H.265 §7.3.7 in an SPS, and §7.4.8 (7-61, 7-62) for the delta POCs the next set may predict
     * from. Returns the set's (DeltaPocS0, DeltaPocS1).
     */
    private fun shortTermRefPicSet(r: Bits, index: Int, previous: List<Pair<IntArray, IntArray>>): Pair<IntArray, IntArray> {
        val predicted = index != 0 && r.u(1) == 1
        if (!predicted) {
            val negative = r.ue()
            val positive = r.ue()
            if (negative > 16 || positive > 16) error("too many reference pictures")
            var poc = 0
            val s0 = IntArray(negative) { poc -= r.ue() + 1; r.u(1); poc }
            poc = 0
            val s1 = IntArray(positive) { poc += r.ue() + 1; r.u(1); poc }
            return s0 to s1
        }
        // In an SPS delta_idx_minus1 is absent (inferred 0): the reference is the previous set.
        val sign = r.u(1)
        val deltaRps = (1 - 2 * sign) * (r.ue() + 1)
        val (refS0, refS1) = previous[index - 1]
        val numDelta = refS0.size + refS1.size
        val useDelta = BooleanArray(numDelta + 1) { true }
        for (j in 0..numDelta) {
            val used = r.u(1) == 1
            if (!used) useDelta[j] = r.u(1) == 1
        }
        val s0 = mutableListOf<Int>()
        for (j in refS1.indices.reversed()) {
            val d = refS1[j] + deltaRps
            if (d < 0 && useDelta[refS0.size + j]) s0 += d
        }
        if (deltaRps < 0 && useDelta[numDelta]) s0 += deltaRps
        for (j in refS0.indices) {
            val d = refS0[j] + deltaRps
            if (d < 0 && useDelta[j]) s0 += d
        }
        val s1 = mutableListOf<Int>()
        for (j in refS0.indices.reversed()) {
            val d = refS0[j] + deltaRps
            if (d > 0 && useDelta[j]) s1 += d
        }
        if (deltaRps > 0 && useDelta[numDelta]) s1 += deltaRps
        for (j in refS1.indices) {
            val d = refS1[j] + deltaRps
            if (d > 0 && useDelta[refS0.size + j]) s1 += d
        }
        return s0.toIntArray() to s1.toIntArray()
    }

    /**
     * vui_parameters_present_flag and the start of vui_parameters, the same in H.264 §E.1.1 and
     * H.265 §E.2.1: aspect ratio, overscan, then the video signal type with the colour description.
     */
    private fun vui(r: Bits, bitDepth: Int): Sps {
        if (r.u(1) == 0) return Sps(bitDepth, null, null, null, null)
        if (r.u(1) == 1 && r.u(8) == 255) r.skip(32) // aspect_ratio_idc 255: sar_width, sar_height
        if (r.u(1) == 1) r.u(1) // overscan
        if (r.u(1) == 0) return Sps(bitDepth, null, null, null, null)
        r.u(3) // video_format
        val fullRange = r.u(1) == 1
        if (r.u(1) == 0) return Sps(bitDepth, null, null, null, fullRange)
        val primaries = r.u(8)
        val transfer = r.u(8)
        val matrix = r.u(8)
        // H.273: 2 is "unspecified", reported as not stated.
        return Sps(bitDepth, primaries.takeIf { it != 2 }, transfer.takeIf { it != 2 }, matrix.takeIf { it != 2 }, fullRange)
    }

    /** H.264 §7.3.2.1.1: the profiles whose SPS carries chroma format and bit depths. */
    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    /** A bit reader with Exp-Golomb codes (H.264 §9.1, H.265 §9.2); reading past the end fails. */
    private class Bits(private val b: ByteArray) {
        private var bit = 0L

        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = (bit ushr 3).toInt()
                if (byte >= b.size) error("past the end")
                v = (v shl 1) or ((b[byte].toInt() ushr (7 - (bit and 7).toInt())) and 1)
                bit++
            }
            return v
        }

        fun skip(n: Int) {
            bit += n
            if ((bit + 7) / 8 > b.size) error("past the end")
        }

        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) if (++zeros > 31) error("bad Exp-Golomb code")
            return ((1L shl zeros) - 1 + u(zeros)).toInt()
        }

        fun se(): Int {
            val k = ue().toLong()
            return if (k % 2 == 1L) ((k + 1) / 2).toInt() else (-(k / 2)).toInt()
        }
    }
}
