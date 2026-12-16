package com.ks.utility.file.pdf

import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileResult
import java.io.ByteArrayInputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The desktop OS renderer, for real: CoreGraphics on an Apple silicon Mac, Windows.Data.Pdf on
 * Windows (CI). Elsewhere (Linux) it must fail cleanly with RENDERER_UNAVAILABLE.
 */
class PdfRendererTest {
    private val os = System.getProperty("os.name").lowercase()
    private val arch = System.getProperty("os.arch").lowercase()
    private val rendererExpected =
        (os.contains("mac") && (arch == "aarch64" || arch == "arm64")) || os.contains("win")
    private val renderer = PdfEngine.desktop()

    /** Runs [block] where a renderer must exist; elsewhere checks the clean "not available" answer. */
    private fun withRenderer(block: () -> Unit) {
        if (!rendererExpected) {
            assertTrue(!renderer.isAvailable)
            val failure = assertIs<FileResult.Failure>(renderer.open(PdfSource.Bytes(TestPdfs.threePages())))
            assertEquals(PdfFailureReason.RENDERER_UNAVAILABLE, assertIs<FileEngineError.PdfFailure>(failure.error).reason)
            return
        }
        assertTrue(renderer.isAvailable, "No PDF renderer on ${renderer.platform}")
        block()
    }

    private fun open(bytes: ByteArray, limits: PdfLimits = PdfLimits()): PdfDocument =
        when (val r = renderer.open(PdfSource.Bytes(bytes), limits)) {
            is FileResult.Success -> r.value
            is FileResult.Failure -> fail("open failed: ${r.error}")
        }

    private fun pdfFailure(result: FileResult<*>): PdfFailureReason =
        assertIs<FileEngineError.PdfFailure>(assertIs<FileResult.Failure>(result).error).reason

    private fun rgb(png: ByteArray, x: Int, y: Int): Int =
        ImageIO.read(ByteArrayInputStream(png)).getRGB(x, y) and 0xFFFFFF

    @Test
    fun `multi-page document gives page count, sizes and rendered pixels`() = withRenderer {
        open(TestPdfs.threePages()).use { doc ->
            assertEquals(3, doc.pageCount)
            assertEquals(PdfPageSize(200f, 100f), doc.pageSize(0))
            assertEquals(PdfPageSize(100f, 200f), doc.pageSize(1), "rotation applied")
            assertEquals(PdfPageSize(595f, 842f), doc.pageSize(2))

            val page = assertIs<FileResult.Success<PdfPageImage>>(doc.renderPage(0, 400)).value
            assertEquals(400, page.widthPx)
            assertEquals(200, page.heightPx)
            val image = ImageIO.read(ByteArrayInputStream(page.png))
            assertEquals(400, image.width)
            assertEquals(200, image.height)
            assertRed(rgb(page.png, 50, 100))
            assertWhite(rgb(page.png, 350, 100))

            // Page 2 is page 1 turned 90 degrees clockwise: the red half is now on top.
            val turned = assertIs<FileResult.Success<PdfPageImage>>(doc.renderPage(1, 100)).value
            assertEquals(200, turned.heightPx)
            assertRed(rgb(turned.png, 50, 50))
            assertWhite(rgb(turned.png, 50, 150))
        }
    }

    @Test
    fun `file source and thumbnail`() = withRenderer {
        val file = Files.createTempFile("ks-pdf-test", ".pdf")
        try {
            Files.write(file, TestPdfs.threePages())
            val thumb = PdfEngine.thumbnail(renderer, PdfSource.File(file), widthPx = 64)
            val image = assertIs<FileResult.Success<PdfPageImage>>(thumb).value
            assertEquals(64, image.widthPx)
            assertEquals(32, image.heightPx)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `password-protected PDF fails clearly, permissions-only PDF opens`() = withRenderer {
        assertEquals(PdfFailureReason.PASSWORD_PROTECTED, pdfFailure(renderer.open(PdfSource.Bytes(TestPdfs.encrypted("secret")))))
        open(TestPdfs.encrypted("")).use { assertEquals(2, it.pageCount) }
    }

    @Test
    fun `zero pages, garbage and truncated files fail without a crash`() = withRenderer {
        val zero = assertIs<FileResult.Failure>(renderer.open(PdfSource.Bytes(TestPdfs.zeroPages())))
        assertIs<FileEngineError.MalformedDocument>(zero.error)

        val garbage = "%PDF-1.7\n".toByteArray() + ByteArray(4096) { (it * 31 + 7).toByte() }
        assertIs<FileEngineError.MalformedDocument>(assertIs<FileResult.Failure>(renderer.open(PdfSource.Bytes(garbage))).error)

        // A cut file may be repaired by the OS renderer or refused; either way a clean result.
        val full = TestPdfs.threePages()
        for (cut in listOf(12, full.size / 3, full.size / 2, full.size - 30)) {
            when (val r = renderer.open(PdfSource.Bytes(full.copyOf(cut)))) {
                is FileResult.Success -> r.value.use { doc ->
                    val result = doc.renderPage(0, 50)
                    assertTrue(result is FileResult.Success || result is FileResult.Failure)
                }
                is FileResult.Failure -> Unit
            }
        }
    }

    @Test
    fun `huge pages render scaled and over-limit images are refused`() = withRenderer {
        val huge = TestPdfs.build(listOf(TestPdfs.Page(14_400, 14_400), TestPdfs.Page(1, 100_000)))
        open(huge).use { doc ->
            assertEquals(PdfPageSize(14_400f, 14_400f), doc.pageSize(0))
            assertIs<FileResult.Success<PdfPageImage>>(doc.renderPage(0, 300))
            assertEquals(PdfFailureReason.RENDER_TOO_LARGE, pdfFailure(doc.renderPage(0, 20_000)))
            // 1 x 100,000 pt at 200 px wide would be 20 million pixels tall.
            assertEquals(PdfFailureReason.RENDER_TOO_LARGE, pdfFailure(doc.renderPage(1, 200)))
            assertEquals(PdfFailureReason.PAGE_OUT_OF_RANGE, pdfFailure(doc.renderPage(2, 100)))
            assertEquals(PdfFailureReason.PAGE_OUT_OF_RANGE, pdfFailure(doc.renderPage(-1, 100)))
        }
    }

    @Test
    fun `page cap, size limit and closed document`() = withRenderer {
        assertEquals(
            PdfFailureReason.TOO_MANY_PAGES,
            pdfFailure(renderer.open(PdfSource.Bytes(TestPdfs.manyPages(30)), PdfLimits(maxPages = 10))),
        )
        val big = assertIs<FileResult.Failure>(renderer.open(PdfSource.Bytes(TestPdfs.threePages()), PdfLimits(maxBytes = 100)))
        assertIs<FileEngineError.SizeLimitExceeded>(big.error)
        val doc = open(TestPdfs.threePages())
        doc.close()
        assertEquals(PdfFailureReason.CLOSED, pdfFailure(doc.renderPage(0, 100)))
    }

    @Test
    fun `a render over its time limit is stopped`() = withRenderer {
        open(TestPdfs.threePages(), PdfLimits(renderTimeoutMillis = 1)).use { doc ->
            assertEquals(PdfFailureReason.TIMEOUT, pdfFailure(doc.renderPage(2, 2000)))
        }
    }

    @Test
    fun `JavaScript, launch and link actions are ignored and the page still renders`() = withRenderer {
        open(TestPdfs.hostileActions()).use { doc ->
            val page = assertIs<FileResult.Success<PdfPageImage>>(doc.renderPage(0, 200)).value
            assertRed(rgb(page.png, 20, 50))
        }
    }

    @Test
    fun `on Windows many pages from one open document use one renderer process`() = withRenderer {
        if (!os.contains("win")) return@withRenderer
        val before = HelperSessions.started
        open(TestPdfs.manyPages(12)).use { doc ->
            assertEquals(before + 1, HelperSessions.started, "started by open")
            repeat(12) { assertIs<FileResult.Success<PdfPageImage>>(doc.renderPage(it, 120)) }
            repeat(5) { assertIs<FileResult.Success<PdfPageImage>>(doc.renderPage(0, 240)) }
            assertEquals(before + 1, HelperSessions.started, "17 renders, still one process")
            assertEquals(1, HelperSessions.liveProcesses().size)
        }
        assertTrue(HelperSessions.liveProcesses().isEmpty(), "close() ended the process")
    }

    @Test
    fun `on Windows a stopped render recovers on the next call`() = withRenderer {
        if (!os.contains("win")) return@withRenderer
        val before = HelperSessions.started
        // Opened with a generous limit; the 1 ms limit applies to renders only.
        val doc = open(TestPdfs.threePages(), PdfLimits(renderTimeoutMillis = 1))
        assertEquals(PdfFailureReason.TIMEOUT, pdfFailure(doc.renderPage(2, 2000)))
        assertTrue(HelperSessions.liveProcesses().isEmpty(), "the stuck process was killed")
        doc.close()
        open(TestPdfs.threePages()).use { assertIs<FileResult.Success<PdfPageImage>>(it.renderPage(0, 100)) }
        assertEquals(before + 2, HelperSessions.started)
    }

    private fun assertRed(rgb: Int) {
        val r = rgb shr 16 and 0xFF
        val g = rgb shr 8 and 0xFF
        val b = rgb and 0xFF
        assertTrue(r > 200 && g < 60 && b < 60, "expected red, got #%06x".format(rgb))
    }

    private fun assertWhite(rgb: Int) {
        assertTrue((rgb shr 16 and 0xFF) > 240 && (rgb shr 8 and 0xFF) > 240 && (rgb and 0xFF) > 240, "expected white, got #%06x".format(rgb))
    }
}
