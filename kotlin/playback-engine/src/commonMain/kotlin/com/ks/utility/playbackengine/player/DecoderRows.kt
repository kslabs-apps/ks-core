package com.ks.utility.playbackengine.player

/**
 * Rows at the bottom of a decoded picture that are not part of it, to be covered.
 *
 * MediaTek's VP9 decoder (a MediaTek Google TV, `c2.mtk.vp9.decoder`) shows green rows at the
 * bottom of the right half of 3840x2026 files, never 3840x2160 ones, while the same frames decode
 * cleanly elsewhere. The crop it reports is right (as tall as the stream), yet the rows past the
 * last whole 16 are not written: the right half is the second tile column, from x = 2048.
 *
 * So for that decoder: the rows it puts out beyond the stream's own height, if it puts out more;
 * otherwise, for a picture of 4K class (2000 rows or more), the rows past the last whole 16.
 * Smaller pictures, other decoders and heights that are multiples of 16 lose nothing.
 */
internal fun paddedBottomRows(decoder: String?, streamHeight: Int, outputHeight: Int, rotated: Boolean = false): Int {
    val mediaTekVp9 = decoder != null && decoder.contains("mtk", ignoreCase = true) && decoder.contains("vp9", ignoreCase = true)
    if (!mediaTekVp9 || rotated || outputHeight <= 0) return 0
    val extra = outputHeight - streamHeight
    if (streamHeight > 0 && extra in 1 until MOST_PADDING) return extra
    return if (outputHeight >= BIG_PICTURE) outputHeight % 16 else 0
}

private const val MOST_PADDING = 64
private const val BIG_PICTURE = 2000

/**
 * Whether the picture must be asked for again after the surface came back (the app was left for
 * Home and returned to): a paused picture is not drawn onto a new surface by itself on some
 * devices, and stays black until Play. A seek to where it stands draws it. Never for media that
 * allows no seeking, where Media3 would start from the beginning.
 */
internal fun redrawsOnNewSurface(wasGone: Boolean, width: Int, height: Int, playing: Boolean, ready: Boolean, seekable: Boolean): Boolean =
    wasGone && width > 0 && height > 0 && !playing && ready && seekable
