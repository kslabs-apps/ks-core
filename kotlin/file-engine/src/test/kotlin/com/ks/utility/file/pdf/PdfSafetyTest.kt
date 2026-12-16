package com.ks.utility.file.pdf

import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** The limits every platform's renderer applies (pure logic, runs on every host). */
class PdfSafetyTest {
    private val limits = PdfLimits()

    @Test
    fun `preflight accepts a PDF header and refuses other files`() {
        assertNull(PdfSafety.preflight(TestPdfs.threePages(), 1000, limits))
        assertNull(PdfSafety.preflight("junk\n%PDF-1.4".toByteArray(), 100, limits), "header may follow a short prefix")
        assertIs<FileEngineError.MalformedDocument>(PdfSafety.preflight("hello".toByteArray(), 5, limits))
        assertIs<FileEngineError.MalformedDocument>(PdfSafety.preflight(ByteArray(0), 0, limits))
        assertIs<FileEngineError.MalformedDocument>(PdfSafety.preflight(ByteArray(2000) + "%PDF-".toByteArray(), 2005, limits))
        val big = assertIs<FileEngineError.SizeLimitExceeded>(PdfSafety.preflight("%PDF-".toByteArray(), 300L shl 20, limits))
        assertEquals(limits.maxBytes, big.limitBytes)
    }

    @Test
    fun `render size keeps the aspect ratio and enforces the caps`() {
        assertEquals(400 to 200, (PdfSafety.renderSize(PdfPageSize(200f, 100f), 400, limits) as FileResult.Success).value)
        assertEquals(10 to 1, (PdfSafety.renderSize(PdfPageSize(1000f, 1f), 10, limits) as FileResult.Success).value)
        for ((page, width) in listOf(
            PdfPageSize(200f, 100f) to 0,
            PdfPageSize(0f, 100f) to 100,
            PdfPageSize(Float.NaN, 100f) to 100,
            PdfPageSize(200f, 100f) to 20_000,
            PdfPageSize(1f, 100_000f) to 200,
            PdfPageSize(100f, 100f) to 7_000, // 49 megapixels
        )) {
            val failure = assertIs<FileResult.Failure>(PdfSafety.renderSize(page, width, limits))
            assertEquals(PdfFailureReason.RENDER_TOO_LARGE, assertIs<FileEngineError.PdfFailure>(failure.error).reason)
        }
    }

    @Test
    fun `desktop helper is chosen by OS`() {
        assertEquals("macos-coregraphics", PdfEngine.desktopHelper("Mac OS X", "aarch64").platform)
        assertEquals("windows-data-pdf", PdfEngine.desktopHelper("Windows 11", "amd64").platform)
        val linux = PdfEngine.desktopHelper("Linux", "amd64")
        assertEquals("No OS PDF renderer on Linux yet", linux.unavailableReason())
        assertEquals("macOS builds are Apple silicon only", PdfEngine.desktopHelper("Mac OS X", "x86_64").unavailableReason())
    }
}
