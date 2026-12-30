//! The chip's own SHA-256 commands: ARMv8 SHA2 and x86 SHA-NI, through `std::arch`. The one place in
//! this crate with `unsafe`; [`compress`] is safe to call on every chip and says whether it did the work.

#![allow(unsafe_code)]

/// Adds `blocks` (whole 64-byte blocks) to `state` with the chip's commands. False, with `state`
/// untouched, when this chip has none: the caller then uses the plain way.
pub(super) fn compress(state: &mut [u32; 8], blocks: &[u8]) -> bool {
    debug_assert_eq!(blocks.len() % 64, 0);
    #[cfg(all(target_arch = "aarch64", target_endian = "little"))]
    if std::arch::is_aarch64_feature_detected!("sha2") {
        // SAFETY: the chip has the feature the function is compiled for, checked just above.
        unsafe { arm(state, blocks) };
        return true;
    }
    #[cfg(target_arch = "x86_64")]
    if std::arch::is_x86_feature_detected!("sha")
        && std::arch::is_x86_feature_detected!("ssse3")
        && std::arch::is_x86_feature_detected!("sse4.1")
    {
        // SAFETY: the chip has the features the function is compiled for, checked just above.
        unsafe { x86(state, blocks) };
        return true;
    }
    let _ = (state, blocks);
    false
}

/// # Safety
/// The chip must have the `sha2` feature.
#[cfg(all(target_arch = "aarch64", target_endian = "little"))]
#[target_feature(enable = "neon,sha2")]
unsafe fn arm(state: &mut [u32; 8], blocks: &[u8]) {
    use super::K;
    use std::arch::aarch64::*;
    // SAFETY (every load and store below): each pointer comes from a reference to at least 16 readable
    // (for the stores, writable) bytes: `state` is 32 bytes, `K` is 256, and `as_chunks::<64>` gives 64.
    // These commands need no alignment beyond the element's own.
    unsafe {
        let mut abcd = vld1q_u32(state.as_ptr());
        let mut efgh = vld1q_u32(state.as_ptr().add(4));
        for block in blocks.as_chunks::<64>().0 {
            let (abcd_before, efgh_before) = (abcd, efgh);
            let word = |i: usize| vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block.as_ptr().add(16 * i))));
            let mut w = [word(0), word(1), word(2), word(3)];
            for i in 0..16 {
                let round = vaddq_u32(w[i % 4], vld1q_u32(K.as_ptr().add(4 * i)));
                if i < 12 {
                    w[i % 4] = vsha256su1q_u32(vsha256su0q_u32(w[i % 4], w[(i + 1) % 4]), w[(i + 2) % 4], w[(i + 3) % 4]);
                }
                let abcd_now = abcd;
                abcd = vsha256hq_u32(abcd, efgh, round);
                efgh = vsha256h2q_u32(efgh, abcd_now, round);
            }
            abcd = vaddq_u32(abcd, abcd_before);
            efgh = vaddq_u32(efgh, efgh_before);
        }
        vst1q_u32(state.as_mut_ptr(), abcd);
        vst1q_u32(state.as_mut_ptr().add(4), efgh);
    }
}

/// # Safety
/// The chip must have the `sha`, `ssse3` and `sse4.1` features.
#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "sha,sse2,ssse3,sse4.1")]
unsafe fn x86(state: &mut [u32; 8], blocks: &[u8]) {
    use super::K;
    use std::arch::x86_64::*;
    // SAFETY (every load and store below): each pointer comes from a reference to at least 16 readable
    // (for the stores, writable) bytes: `state` is 32 bytes, `K` is 256, and `as_chunks::<64>` gives 64.
    // `loadu` and `storeu` need no alignment.
    unsafe {
        let big_endian = _mm_set_epi64x(0x0c0d_0e0f_0809_0a0b, 0x0405_0607_0001_0203);
        // The commands want the state as ABEF and CDGH.
        let cdab = _mm_shuffle_epi32(_mm_loadu_si128(state.as_ptr().cast()), 0xB1);
        let efgh = _mm_shuffle_epi32(_mm_loadu_si128(state.as_ptr().add(4).cast()), 0x1B);
        let mut abef = _mm_alignr_epi8(cdab, efgh, 8);
        let mut cdgh = _mm_blend_epi16(efgh, cdab, 0xF0);
        for block in blocks.as_chunks::<64>().0 {
            let (abef_before, cdgh_before) = (abef, cdgh);
            let word = |i: usize| _mm_shuffle_epi8(_mm_loadu_si128(block.as_ptr().add(16 * i).cast()), big_endian);
            let mut w = [word(0), word(1), word(2), word(3)];
            for i in 0..16 {
                let round = _mm_add_epi32(w[i % 4], _mm_loadu_si128(K.as_ptr().add(4 * i).cast()));
                if i < 12 {
                    let (w1, w2, w3) = (w[(i + 1) % 4], w[(i + 2) % 4], w[(i + 3) % 4]);
                    let sum = _mm_add_epi32(_mm_sha256msg1_epu32(w[i % 4], w1), _mm_alignr_epi8(w3, w2, 4));
                    w[i % 4] = _mm_sha256msg2_epu32(sum, w3);
                }
                cdgh = _mm_sha256rnds2_epu32(cdgh, abef, round);
                abef = _mm_sha256rnds2_epu32(abef, cdgh, _mm_shuffle_epi32(round, 0x0E));
            }
            abef = _mm_add_epi32(abef, abef_before);
            cdgh = _mm_add_epi32(cdgh, cdgh_before);
        }
        let feba = _mm_shuffle_epi32(abef, 0x1B);
        let dchg = _mm_shuffle_epi32(cdgh, 0xB1);
        _mm_storeu_si128(state.as_mut_ptr().cast(), _mm_blend_epi16(feba, dchg, 0xF0));
        _mm_storeu_si128(state.as_mut_ptr().add(4).cast(), _mm_alignr_epi8(dchg, feba, 8));
    }
}
