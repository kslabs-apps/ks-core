package com.ks.utility.pictures

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PictureReaderTest {
    // The four corners as someone looking at the upright photo sees them.
    private val corners = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE) // top left, top right, bottom left, bottom right

    /** An upright picture whose quarters have the four colours. */
    private fun quarters(w: Int, h: Int) = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply {
        createGraphics().run {
            corners.forEachIndexed { i, c -> color = c; fillRect(if (i % 2 == 0) 0 else w / 2, if (i < 2) 0 else h / 2, w - w / 2, h - h / 2) }
            dispose()
        }
    }

    private fun BufferedImage.encoded(format: String) = ByteArrayOutputStream().also { check(ImageIO.write(this, format, it)) }.toByteArray()

    /** [jpeg] with an EXIF block that holds [orientation]. */
    private fun withOrientation(jpeg: ByteArray, orientation: Int, little: Boolean = false): ByteArray {
        fun n(value: Int, size: Int) = ByteArray(size) { i -> (value shr 8 * (if (little) i else size - 1 - i)).toByte() }
        val tiff = (if (little) "II" else "MM").toByteArray() + n(42, 2) + n(8, 4) + n(2, 2) +
            n(0x010F, 2) + n(2, 2) + n(1, 4) + n(0, 4) + n(0x0112, 2) + n(3, 2) + n(1, 4) + n(orientation, 2) + n(0, 2) + n(0, 4)
        val body = "Exif\u0000\u0000".toByteArray() + tiff
        val length = body.size + 2
        return jpeg.copyOf(2) + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()) + body + jpeg.copyOfRange(2, jpeg.size)
    }

    /** The upright picture [w]×[h], stored the way a camera held for [orientation] stores it. */
    private fun photo(w: Int, h: Int, orientation: Int): ByteArray {
        // The way back of 6 is 8 and the other way round; every other one undoes itself.
        val back = when (orientation) { 6 -> 8; 8 -> 6; else -> orientation }
        return withOrientation(PictureReader.upright(quarters(w, h), back).encoded("jpg"), orientation)
    }

    private fun assertUpright(image: BufferedImage, what: String) {
        corners.forEachIndexed { i, want ->
            val got = Color(image.getRGB(image.width * (if (i % 2 == 0) 1 else 3) / 4, image.height * (if (i < 2) 1 else 3) / 4))
            assertTrue(abs(got.red - want.red) + abs(got.green - want.green) + abs(got.blue - want.blue) < 30, "$what, corner $i: $got")
        }
    }

    @Test
    fun everyOrientationComesOutUprightAndSmall() {
        for (orientation in 1..8) {
            val bytes = photo(1200, 800, orientation)
            assertEquals(orientation, PictureReader.orientation(bytes))
            val scaled = PictureReader.scaled(bytes, 120, orientation = orientation)!!
            assertEquals(120 to 80, scaled.width to scaled.height, "orientation $orientation")
            assertUpright(scaled, "scaled, orientation $orientation")
            val read = PictureReader.read(bytes, 120, orientation = orientation)!!
            assertEquals(240 to 160, read.width to read.height, "orientation $orientation")
            assertUpright(read, "read, orientation $orientation")
        }
    }

    @Test
    fun atLeastTwiceTheWantedSizeIsLeft() {
        val bytes = quarters(1000, 700).encoded("jpg")
        for (wanted in listOf(1, 7, 99, 100, 166, 167, 249, 250, 251, 499, 500, 999, 1000, 4000)) {
            val read = PictureReader.read(bytes, wanted)!!
            assertTrue(read.width >= minOf(2 * wanted, 1000), "$wanted: ${read.width}")
        }
        // The other side counts too when it is named: a square is cut from the smaller one.
        assertTrue(PictureReader.read(bytes, 100, 100)!!.height >= 200)
        assertEquals(1000 to 700, PictureReader.read(bytes, 0).let { it!!.width to it.height }, "no wish: whole")
    }

    /** A thumbnail made the new way looks like the one made from the whole photo. */
    @Test
    fun theReducedReadLooksLikeTheWholeOne() {
        val soft = BufferedImage(1600, 1200, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 1200) for (x in 0 until 1600) soft.setRGB(x, y, Color(x * 255 / 1599, y * 255 / 1199, (x + y) * 255 / 2798).rgb)
        val jpeg = PictureReader.scaled(soft.encoded("jpg"), 160)!!
        val whole = PictureReader.scaled(soft.encoded("png"), 160)!!
        var sum = 0L
        for (y in 0 until 120) for (x in 0 until 160) {
            val a = Color(jpeg.getRGB(x, y)); val b = Color(whole.getRGB(x, y))
            sum += abs(a.red - b.red) + abs(a.green - b.green) + abs(a.blue - b.blue)
        }
        assertTrue(sum / (160 * 120 * 3.0) < 3.0, "mean difference ${sum / (160 * 120 * 3.0)}")
    }

    @Test
    fun sizesNeverGrowAndTheLongerSideIsKept() {
        fun size(w: Int, h: Int, maxWidth: Int, maxSide: Int = Int.MAX_VALUE) =
            PictureReader.scaled(quarters(w, h).encoded("jpg"), maxWidth, maxSide)!!.let { it.width to it.height }
        assertEquals(100 to 60, size(100, 60, 320))
        assertEquals(320 to 240, size(800, 600, 320))
        assertEquals(240 to 320, size(600, 800, 320, maxSide = 320))
        assertEquals(320 to 1, size(2000, 2, 320), "never 0 high")
    }

    @Test
    fun aPngKeepsItsTransparencyAndIsReadWhole() {
        val png = BufferedImage(400, 200, BufferedImage.TYPE_INT_ARGB).apply { setRGB(0, 0, 200, 200, IntArray(200 * 200) { 0xFFFF0000.toInt() }, 0, 200) }.encoded("png")
        assertEquals(1, PictureReader.orientation(png))
        assertEquals(400, PictureReader.read(png, 20)!!.width)
        val clear = PictureReader.scaled(png, 100, alpha = true)!!
        assertEquals(0, clear.getRGB(75, 25) ushr 24)
        assertEquals(0xFFFF0000.toInt(), clear.getRGB(25, 25))
        assertEquals(Color.BLACK.rgb, PictureReader.scaled(png, 100)!!.getRGB(75, 25))
    }

    @Test
    fun whatJavaCannotReadGivesNullAndADamagedPhotoAnError() {
        val webp = "RIFF".toByteArray() + ByteArray(4) + "WEBPVP8 ".toByteArray() + ByteArray(32)
        val heic = byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray() + ByteArray(32)
        for (bytes in listOf(webp, heic, "plain text".toByteArray(), ByteArray(0))) {
            assertNull(PictureReader.scaled(bytes, 100))
            assertNull(PictureReader.read(bytes, 100))
            assertEquals(1, PictureReader.orientation(bytes))
        }
        val photo = photo(400, 300, 6)
        assertFailsWith<IOException> { PictureReader.scaled(photo.copyOf(120), 100) }
        // Cut anywhere, the orientation is found or 1, never an error.
        for (n in 0..200) assertTrue(PictureReader.orientation(photo.copyOf(n)) in setOf(1, 6))
        assertEquals(1, PictureReader.orientation(withOrientation(photo(40, 30, 1), 9)))
        assertEquals(6, PictureReader.orientation(withOrientation(quarters(40, 30).encoded("jpg"), 6, little = true)))
    }

    @Test
    fun aFileGivesTheSameAsItsBytes() {
        val file: Path = Files.createTempFile("ks-picture", ".jpg")
        try {
            Files.write(file, photo(900, 600, 8))
            assertEquals(8, PictureReader.orientation(file))
            assertUpright(PictureReader.scaled(file, 90, orientation = 8)!!, "file")
            assertUpright(PictureReader.read(file, 90, orientation = 8)!!, "file")
        } finally {
            Files.delete(file)
        }
        assertFailsWith<IOException> { PictureReader.scaled(file, 90) }
        assertEquals(1, PictureReader.orientation(file))
    }
}
