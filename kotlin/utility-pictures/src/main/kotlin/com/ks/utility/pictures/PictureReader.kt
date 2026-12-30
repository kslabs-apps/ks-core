package com.ks.utility.pictures

import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.IIOException
import javax.imageio.ImageIO
import javax.imageio.stream.ImageInputStream

/**
 * Small pictures from large photos. A JPEG is read at reduced size (every second, third, … pixel, but
 * never fewer than twice the pixels asked for), so a 36-megapixel photo takes a fraction of the time and
 * memory. Everything else Java can read (PNG, GIF, BMP) is read whole; what it cannot read (HEIC, WebP)
 * gives null, as `ImageIO.read` does. A damaged file throws [java.io.IOException].
 *
 * The orientation is always the caller's word: [orientation] says what a JPEG asks for, and only some
 * sources should be turned (a picture another program has made upright already must not be).
 */
object PictureReader {
    /**
     * The picture in [file], as it is stored turned by [orientation] (1 to 8, as in EXIF), read so that at least
     * twice [width] × [height] pixels are left where the file has that many. 0 means: this side does not matter.
     */
    fun read(file: Path, width: Int, height: Int = 0, orientation: Int = 1): BufferedImage? =
        stored(file.source(), width, height, orientation)?.image?.let { upright(it, orientation) }

    /** The same from [bytes]. */
    fun read(bytes: ByteArray, width: Int, height: Int = 0, orientation: Int = 1): BufferedImage? =
        stored(bytes.source(), width, height, orientation)?.image?.let { upright(it, orientation) }

    /**
     * The picture in [file], upright, at most [maxWidth] wide and [maxSide] on its longer side, never larger
     * than the file's own. [alpha] keeps transparency; without it the picture stands on black.
     */
    fun scaled(file: Path, maxWidth: Int, maxSide: Int = Int.MAX_VALUE, orientation: Int = 1, alpha: Boolean = false): BufferedImage? =
        scaled(file.source(), maxWidth, maxSide, orientation, alpha)

    /** The same from [bytes]. */
    fun scaled(bytes: ByteArray, maxWidth: Int, maxSide: Int = Int.MAX_VALUE, orientation: Int = 1, alpha: Boolean = false): BufferedImage? =
        scaled(bytes.source(), maxWidth, maxSide, orientation, alpha)

    /** The EXIF orientation (1 to 8) of a JPEG; 1 when it says nothing, is damaged or is no JPEG. */
    fun orientation(file: Path): Int = runCatching { Files.newInputStream(file).buffered().use(::exifOrientation) }.getOrDefault(1)

    /** The same from [bytes]. */
    fun orientation(bytes: ByteArray): Int = runCatching { exifOrientation(ByteArrayInputStream(bytes)) }.getOrDefault(1)

    /** [image] turned and mirrored as [orientation] (1 to 8, as in EXIF) says; any other number leaves it as it is. */
    fun upright(image: BufferedImage, orientation: Int): BufferedImage {
        if (orientation !in 2..8) return image
        val w = image.width.toDouble()
        val h = image.height.toDouble()
        // Where a pixel (x, y) goes: x' = m00·x + m01·y + m02, y' = m10·x + m11·y + m12.
        val place = when (orientation) {
            2 -> AffineTransform(-1.0, 0.0, 0.0, 1.0, w, 0.0)
            3 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, w, h)
            4 -> AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h)
            5 -> AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
            6 -> AffineTransform(0.0, 1.0, -1.0, 0.0, h, 0.0)
            7 -> AffineTransform(0.0, -1.0, -1.0, 0.0, h, w)
            else -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w)
        }
        val sideways = orientation >= 5
        val out = BufferedImage(
            if (sideways) image.height else image.width, if (sideways) image.width else image.height,
            if (image.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB,
        )
        out.createGraphics().run { drawImage(image, place, null); dispose() }
        return out
    }

    // ----- inside -----

    /** A picture as the file stores it, maybe reduced, with the size it has in the file. */
    private class Stored(val image: BufferedImage, val width: Int, val height: Int)

    private fun Path.source(): () -> ImageInputStream? = {
        // ImageIO.read(File) says "can't read" for a missing file; a stream would be null.
        if (!Files.isReadable(this)) throw IIOException("Can't read the picture file")
        ImageIO.createImageInputStream(toFile())
    }

    private fun ByteArray.source(): () -> ImageInputStream? = { ImageIO.createImageInputStream(ByteArrayInputStream(this)) }

    private fun scaled(source: () -> ImageInputStream?, maxWidth: Int, maxSide: Int, orientation: Int, alpha: Boolean): BufferedImage? {
        require(maxWidth > 0 && maxSide > 0) { "no size" }
        val sideways = orientation in 5..8
        // How small: known only with the file's size, so the reduction is chosen in there.
        fun target(storedWidth: Int, storedHeight: Int): Pair<Int, Int> {
            val w = if (sideways) storedHeight else storedWidth
            val h = if (sideways) storedWidth else storedHeight
            var tw = minOf(maxWidth, w)
            var th = (h.toLong() * tw / w).toInt()
            if (maxOf(tw, th) > maxSide) {
                if (h > w) { th = maxSide; tw = (w.toLong() * th / h).toInt() } else { tw = maxSide; th = (h.toLong() * tw / w).toInt() }
            }
            tw = tw.coerceAtLeast(1)
            th = th.coerceAtLeast(1)
            return if (sideways) th to tw else tw to th
        }
        val stored = stored(source, orientation = 1) { w, h -> target(w, h) } ?: return null
        val (w, h) = target(stored.width, stored.height)
        val out = BufferedImage(w, h, if (alpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)
        out.createGraphics().run {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            drawImage(stored.image, 0, 0, w, h, null)
            dispose()
        }
        // Turned when it is small already.
        return upright(out, orientation)
    }

    private fun stored(source: () -> ImageInputStream?, width: Int, height: Int, orientation: Int): Stored? =
        stored(source, orientation) { _, _ -> width to height }

    /** Reads the picture; [wanted] says, from the stored size, how many pixels are needed (upright, by [orientation]). */
    private fun stored(source: () -> ImageInputStream?, orientation: Int, wanted: (Int, Int) -> Pair<Int, Int>): Stored? {
        fun read(reduced: Boolean): Stored? = source()?.use { stream ->
            val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return null
            try {
                reader.setInput(stream, true, true)
                val w = reader.getWidth(0)
                val h = reader.getHeight(0)
                val param = reader.defaultReadParam
                if (reduced && reader.formatName.equals("jpeg", ignoreCase = true)) {
                    val (a, b) = wanted(w, h)
                    val step = step(w, h, if (orientation in 5..8) b to a else a to b)
                    param.setSourceSubsampling(step, step, 0, 0)
                }
                Stored(reader.read(0, param), w, h)
            } finally {
                reader.dispose()
            }
        }
        // A JPEG that cannot be read in steps may still be readable whole; if not, that error counts.
        return try { read(reduced = true) } catch (_: Exception) { read(reduced = false) }
    }

    /** Every how many pixels one is enough: at least twice the wanted ones stay on each side that matters. */
    internal fun step(width: Int, height: Int, wanted: Pair<Int, Int>): Int {
        val (w, h) = wanted
        val across = if (w > 0) width / (2L * w) else Long.MAX_VALUE
        val down = if (h > 0) height / (2L * h) else Long.MAX_VALUE
        val step = minOf(across, down)
        return if (step == Long.MAX_VALUE) 1 else step.coerceIn(1, minOf(width, height).toLong().coerceAtLeast(1)).toInt()
    }

    private fun exifOrientation(stream: InputStream): Int {
        val data = DataInputStream(stream)
        if (data.readUnsignedShort() != 0xFFD8) return 1
        while (true) {
            if (data.readUnsignedByte() != 0xFF) return 1
            var marker = data.readUnsignedByte()
            while (marker == 0xFF) marker = data.readUnsignedByte()
            if (marker == 0xDA || marker == 0xD9) return 1 // the picture itself, or its end
            if (marker == 0x01 || marker in 0xD0..0xD7) continue // markers without a length
            val length = data.readUnsignedShort() - 2
            if (length < 0) return 1
            if (marker == 0xE1) {
                val segment = ByteArray(length).also(data::readFully)
                if (length >= 14 && String(segment, 0, 6, Charsets.ISO_8859_1) == "Exif\u0000\u0000") return tiffOrientation(segment, 6)
            } else {
                var left = length.toLong()
                while (left > 0) {
                    val skipped = data.skip(left)
                    if (skipped > 0) left -= skipped else { if (data.read() < 0) throw EOFException(); left-- }
                }
            }
        }
    }

    /** Tag 0x0112 of the first directory of the TIFF data that starts at [start]. */
    private fun tiffOrientation(bytes: ByteArray, start: Int): Int {
        val little = when (bytes[start].toInt()) { 'I'.code -> true; 'M'.code -> false; else -> return 1 }
        fun number(at: Int, size: Int): Long {
            if (at < 0 || at + size > bytes.size) throw EOFException()
            return (0 until size).fold(0L) { n, i -> (n shl 8) or (bytes[at + if (little) size - 1 - i else i].toLong() and 0xFF) }
        }
        if (number(start + 2, 2) != 42L) return 1
        val directory = start + number(start + 4, 4)
        if (directory < start + 8 || directory > bytes.size) return 1
        for (i in 0 until number(directory.toInt(), 2).toInt()) {
            val entry = directory.toInt() + 2 + 12 * i
            if (number(entry, 2) == 0x0112L) return number(entry + 8, 2).toInt().takeIf { it in 1..8 } ?: 1
        }
        return 1
    }
}
