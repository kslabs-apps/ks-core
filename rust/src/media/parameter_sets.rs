// spec: ITU-T H.264 §7.3.1 and §7.4.1 (NAL unit, emulation prevention), §7.3.2.1.1
// (seq_parameter_set_data), §7.3.2.1.1.1 (scaling_list), §9.1 (ue(v), se(v)), Annex E §E.1.1
// (vui_parameters); ITU-T H.265 §7.3.1.1 (NAL unit), §7.3.2.2.1 (seq_parameter_set_rbsp), §7.3.3
// (profile_tier_level), §7.3.4 (scaling_list_data), §7.3.7 and §7.4.8 equations 7-61 and 7-62
// (st_ref_pic_set, NumDeltaPocs), Annex E §E.2.1 (vui_parameters); ITU-T H.273 code points. The
// records carrying the parameter sets (avcC, hvcC; ISO/IEC 14496-15, not free) are walked only as
// far as their parameter-set arrays, checked against the probe oracle on our own fixtures. The
// same reading as media-core's `codec/ParameterSets.kt`.

//! What the probe needs from H.264 and H.265 sequence parameter sets: the luma bit depth and the
//! VUI colour description, used when the container states no colour.

use super::model::ColourInfo;

/// What a sequence parameter set says about the picture; `None` fields were not present.
pub(crate) struct Sps {
    pub bit_depth: Option<u32>,
    pub primaries: Option<u32>,
    pub transfer: Option<u32>,
    pub matrix: Option<u32>,
    pub full_range: Option<bool>,
}

/// The first SPS of an AVCDecoderConfigurationRecord, read; `None` when absent or not readable.
pub(crate) fn avc(record: Option<&[u8]>) -> Option<Sps> {
    let r = record.filter(|r| r.len() >= 8 && r[0] == 1)?;
    if r[5] & 0x1F == 0 {
        return None;
    }
    let length = ((r[6] as usize) << 8) | r[7] as usize;
    if 8 + length > r.len() || length < 4 {
        return None;
    }
    avc_sps(&rbsp(&r[9..8 + length]))
}

/// The first SPS (NAL unit type 33) of an HEVCDecoderConfigurationRecord, read.
pub(crate) fn hevc(record: Option<&[u8]>) -> Option<Sps> {
    let r = record.filter(|r| r.len() >= 23 && r[0] == 1)?;
    let mut at = 23;
    for _ in 0..r[22] {
        if at + 3 > r.len() {
            return None;
        }
        let kind = r[at] & 0x3F;
        let count = ((r[at + 1] as usize) << 8) | r[at + 2] as usize;
        at += 3;
        for _ in 0..count {
            if at + 2 > r.len() {
                return None;
            }
            let length = ((r[at] as usize) << 8) | r[at + 1] as usize;
            at += 2;
            if at + length > r.len() {
                return None;
            }
            if kind == 33 && length > 2 {
                return hevc_sps(&rbsp(&r[at + 2..at + length]));
            }
            at += length;
        }
    }
    None
}

/// `container`'s colour, each field it leaves unstated taken from `sps`'s VUI; `None` when neither
/// states anything.
pub(crate) fn merge(container: Option<ColourInfo>, sps: Option<&Sps>) -> Option<ColourInfo> {
    let Some(s) = sps else { return container };
    if s.primaries.is_none() && s.transfer.is_none() && s.matrix.is_none() && s.full_range.is_none() {
        return container;
    }
    let c = container.as_ref();
    Some(ColourInfo {
        primaries: c.and_then(|c| c.primaries).or(s.primaries),
        transfer: c.and_then(|c| c.transfer).or(s.transfer),
        matrix: c.and_then(|c| c.matrix).or(s.matrix),
        full_range: c.and_then(|c| c.full_range).or(s.full_range),
        mastering_display: c.is_some_and(|c| c.mastering_display),
        max_cll: c.and_then(|c| c.max_cll),
        max_fall: c.and_then(|c| c.max_fall),
    })
}

/// §7.3.1 (both standards): the payload without its emulation prevention bytes (0x000003 → 0x0000).
fn rbsp(bytes: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(bytes.len());
    let mut zeros = 0;
    for &b in bytes {
        if zeros >= 2 && b == 3 {
            zeros = 0;
            continue;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        out.push(b);
    }
    out
}

/// H.264 §7.3.2.1.1: the profiles whose SPS carries chroma format and bit depths.
const HIGH_PROFILES: [u32; 13] = [100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135];

/// H.264 §7.3.2.1.1, after the one-byte NAL header.
fn avc_sps(b: &[u8]) -> Option<Sps> {
    let mut r = Bits::new(b);
    let profile = r.u(8)?;
    r.u(8)?; // constraint_set flags, reserved_zero_2bits
    r.u(8)?; // level_idc
    r.ue()?; // seq_parameter_set_id
    let mut bit_depth = 8;
    if HIGH_PROFILES.contains(&profile) {
        let chroma = r.ue()?;
        if chroma == 3 {
            r.u(1)?;
        }
        bit_depth = r.ue()?.wrapping_add(8);
        r.ue()?; // bit_depth_chroma_minus8
        r.u(1)?; // qpprime_y_zero_transform_bypass_flag
        if r.u(1)? == 1 {
            // seq_scaling_matrix_present_flag
            for i in 0..(if chroma != 3 { 8 } else { 12 }) {
                if r.u(1)? == 1 {
                    avc_scaling_list(&mut r, if i < 6 { 16 } else { 64 })?;
                }
            }
        }
    }
    r.ue()?; // log2_max_frame_num_minus4
    match r.ue()? {
        // pic_order_cnt_type
        0 => {
            r.ue()?;
        }
        1 => {
            r.u(1)?;
            r.se()?;
            r.se()?;
            for _ in 0..r.ue()? {
                r.se()?;
            }
        }
        _ => {}
    }
    r.ue()?; // max_num_ref_frames
    r.u(1)?; // gaps_in_frame_num_value_allowed_flag
    r.ue()?; // pic_width_in_mbs_minus1
    r.ue()?; // pic_height_in_map_units_minus1
    if r.u(1)? == 0 {
        r.u(1)?; // frame_mbs_only_flag, mb_adaptive_frame_field_flag
    }
    r.u(1)?; // direct_8x8_inference_flag
    if r.u(1)? == 1 {
        for _ in 0..4 {
            r.ue()?; // frame_cropping
        }
    }
    vui(&mut r, bit_depth)
}

/// H.264 §7.3.2.1.1.1.
fn avc_scaling_list(r: &mut Bits, size: usize) -> Option<()> {
    let mut last: i64 = 8;
    let mut next: i64 = 8;
    for _ in 0..size {
        if next != 0 {
            next = (last + r.se()? + 256) % 256;
        }
        if next != 0 {
            last = next;
        }
    }
    Some(())
}

/// H.265 §7.3.2.2.1, after the two-byte NAL header.
fn hevc_sps(b: &[u8]) -> Option<Sps> {
    let mut r = Bits::new(b);
    r.u(4)?; // sps_video_parameter_set_id
    let max_sub_layers_minus1 = r.u(3)? as usize;
    r.u(1)?; // sps_temporal_id_nesting_flag
    profile_tier_level(&mut r, max_sub_layers_minus1)?;
    r.ue()?; // sps_seq_parameter_set_id
    if r.ue()? == 3 {
        r.u(1)?; // chroma_format_idc, separate_colour_plane_flag
    }
    r.ue()?; // pic_width_in_luma_samples
    r.ue()?; // pic_height_in_luma_samples
    if r.u(1)? == 1 {
        for _ in 0..4 {
            r.ue()?; // conformance_window
        }
    }
    let bit_depth = r.ue()?.wrapping_add(8);
    r.ue()?; // bit_depth_chroma_minus8
    let poc_lsb_bits = r.ue()?.wrapping_add(4);
    let ordering_all = r.u(1)? == 1;
    for _ in 0..(if ordering_all { max_sub_layers_minus1 + 1 } else { 1 }) {
        for _ in 0..3 {
            r.ue()?;
        }
    }
    for _ in 0..6 {
        r.ue()?; // coding and transform block sizes, transform hierarchy depths
    }
    if r.u(1)? == 1 && r.u(1)? == 1 {
        scaling_list_data(&mut r)?; // scaling_list_enabled, sps_scaling_list_data_present
    }
    r.u(1)?; // amp_enabled_flag
    r.u(1)?; // sample_adaptive_offset_enabled_flag
    if r.u(1)? == 1 {
        // pcm_enabled_flag
        r.u(4)?;
        r.u(4)?;
        r.ue()?;
        r.ue()?;
        r.u(1)?;
    }
    let sets = r.ue()?;
    if sets > 64 {
        return None; // num_short_term_ref_pic_sets out of range
    }
    let mut rps: Vec<(Vec<i64>, Vec<i64>)> = Vec::with_capacity(sets as usize);
    for i in 0..sets as usize {
        let set = short_term_ref_pic_set(&mut r, i, &rps)?;
        rps.push(set);
    }
    if r.u(1)? == 1 {
        // long_term_ref_pics_present_flag
        for _ in 0..r.ue()? {
            r.u(poc_lsb_bits)?;
            r.u(1)?;
        }
    }
    r.u(1)?; // sps_temporal_mvp_enabled_flag
    r.u(1)?; // strong_intra_smoothing_enabled_flag
    vui(&mut r, bit_depth)
}

/// H.265 §7.3.3 with profilePresentFlag 1.
fn profile_tier_level(r: &mut Bits, max_sub_layers_minus1: usize) -> Option<()> {
    r.skip(88)?; // general profile space, tier, profile, compatibility and constraint flags
    r.u(8)?; // general_level_idc
    let mut profile_present = vec![false; max_sub_layers_minus1];
    let mut level_present = vec![false; max_sub_layers_minus1];
    for i in 0..max_sub_layers_minus1 {
        profile_present[i] = r.u(1)? == 1;
        level_present[i] = r.u(1)? == 1;
    }
    if max_sub_layers_minus1 > 0 {
        for _ in max_sub_layers_minus1..8 {
            r.u(2)?;
        }
    }
    for i in 0..max_sub_layers_minus1 {
        if profile_present[i] {
            r.skip(88)?;
        }
        if level_present[i] {
            r.u(8)?;
        }
    }
    Some(())
}

/// H.265 §7.3.4.
fn scaling_list_data(r: &mut Bits) -> Option<()> {
    for size_id in 0..4u32 {
        let mut matrix_id = 0;
        while matrix_id < 6 {
            if r.u(1)? == 0 {
                r.ue()?;
            } else {
                let coefficients = 64.min(1 << (4 + (size_id << 1)));
                if size_id > 1 {
                    r.se()?;
                }
                for _ in 0..coefficients {
                    r.se()?;
                }
            }
            matrix_id += if size_id == 3 { 3 } else { 1 };
        }
    }
    Some(())
}

/// H.265 §7.3.7 in an SPS, and §7.4.8 (7-61, 7-62) for the delta POCs the next set may predict
/// from. Returns the set's (DeltaPocS0, DeltaPocS1).
fn short_term_ref_pic_set(r: &mut Bits, index: usize, previous: &[(Vec<i64>, Vec<i64>)]) -> Option<(Vec<i64>, Vec<i64>)> {
    let predicted = index != 0 && r.u(1)? == 1;
    if !predicted {
        let negative = r.ue()?;
        let positive = r.ue()?;
        if negative > 16 || positive > 16 {
            return None; // too many reference pictures
        }
        let mut poc = 0i64;
        let mut s0 = Vec::new();
        for _ in 0..negative {
            poc -= r.ue()? as i64 + 1;
            r.u(1)?;
            s0.push(poc);
        }
        poc = 0;
        let mut s1 = Vec::new();
        for _ in 0..positive {
            poc += r.ue()? as i64 + 1;
            r.u(1)?;
            s1.push(poc);
        }
        return Some((s0, s1));
    }
    // In an SPS delta_idx_minus1 is absent (inferred 0): the reference is the previous set.
    let sign = r.u(1)? as i64;
    let delta_rps = (1 - 2 * sign) * (r.ue()? as i64 + 1);
    let (ref_s0, ref_s1) = previous.get(index - 1)?;
    let num_delta = ref_s0.len() + ref_s1.len();
    let mut use_delta = vec![true; num_delta + 1];
    for flag in use_delta.iter_mut() {
        let used = r.u(1)? == 1;
        if !used {
            *flag = r.u(1)? == 1;
        }
    }
    let mut s0 = Vec::new();
    for j in (0..ref_s1.len()).rev() {
        let d = ref_s1[j] + delta_rps;
        if d < 0 && use_delta[ref_s0.len() + j] {
            s0.push(d);
        }
    }
    if delta_rps < 0 && use_delta[num_delta] {
        s0.push(delta_rps);
    }
    for (j, &p) in ref_s0.iter().enumerate() {
        let d = p + delta_rps;
        if d < 0 && use_delta[j] {
            s0.push(d);
        }
    }
    let mut s1 = Vec::new();
    for j in (0..ref_s0.len()).rev() {
        let d = ref_s0[j] + delta_rps;
        if d > 0 && use_delta[j] {
            s1.push(d);
        }
    }
    if delta_rps > 0 && use_delta[num_delta] {
        s1.push(delta_rps);
    }
    for (j, &p) in ref_s1.iter().enumerate() {
        let d = p + delta_rps;
        if d > 0 && use_delta[ref_s0.len() + j] {
            s1.push(d);
        }
    }
    Some((s0, s1))
}

/// vui_parameters_present_flag and the start of vui_parameters, the same in H.264 §E.1.1 and
/// H.265 §E.2.1: aspect ratio, overscan, then the video signal type with the colour description.
fn vui(r: &mut Bits, bit_depth: u32) -> Option<Sps> {
    let none = |full_range| Sps { bit_depth: Some(bit_depth), primaries: None, transfer: None, matrix: None, full_range };
    if r.u(1)? == 0 {
        return Some(none(None));
    }
    if r.u(1)? == 1 && r.u(8)? == 255 {
        r.skip(32)?; // aspect_ratio_idc 255: sar_width, sar_height
    }
    if r.u(1)? == 1 {
        r.u(1)?; // overscan
    }
    if r.u(1)? == 0 {
        return Some(none(None));
    }
    r.u(3)?; // video_format
    let full_range = r.u(1)? == 1;
    if r.u(1)? == 0 {
        return Some(none(Some(full_range)));
    }
    let stated = |v: u32| (v != 2).then_some(v); // H.273: 2 is "unspecified"
    let primaries = stated(r.u(8)?);
    let transfer = stated(r.u(8)?);
    let matrix = stated(r.u(8)?);
    Some(Sps { bit_depth: Some(bit_depth), primaries, transfer, matrix, full_range: Some(full_range) })
}

/// A bit reader with Exp-Golomb codes (H.264 §9.1, H.265 §9.2); reading past the end gives `None`.
struct Bits<'b> {
    b: &'b [u8],
    bit: u64,
}

impl<'b> Bits<'b> {
    fn new(b: &'b [u8]) -> Self {
        Bits { b, bit: 0 }
    }

    fn u(&mut self, n: u32) -> Option<u32> {
        let mut v: u32 = 0;
        for _ in 0..n {
            let byte = *self.b.get((self.bit >> 3) as usize)?;
            v = (v << 1) | ((byte >> (7 - (self.bit & 7))) & 1) as u32;
            self.bit += 1;
        }
        Some(v)
    }

    fn skip(&mut self, n: u64) -> Option<()> {
        self.bit += n;
        (self.bit.div_ceil(8) <= self.b.len() as u64).then_some(())
    }

    fn ue(&mut self) -> Option<u32> {
        let mut zeros = 0;
        while self.u(1)? == 0 {
            zeros += 1;
            if zeros > 31 {
                return None; // bad Exp-Golomb code
            }
        }
        Some(((1u64 << zeros) - 1 + self.u(zeros)? as u64) as u32)
    }

    fn se(&mut self) -> Option<i64> {
        let k = self.ue()? as i64;
        Some(if k % 2 == 1 { (k + 1) / 2 } else { -(k / 2) })
    }
}
