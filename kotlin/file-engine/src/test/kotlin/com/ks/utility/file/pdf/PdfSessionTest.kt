package com.ks.utility.file.pdf

import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The long-lived helper process behind the Windows renderer, tested on every host with a fake
 * helper (a POSIX shell script speaking the same protocol as `ks-pdf-windows.ps1`): one process
 * per open document, time-limit recovery, `close()` ending the process, clean failures.
 * The real Windows.Data.Pdf run of the same behaviour is in [PdfRendererTest].
 */
class PdfSessionTest {
    private val isWindows = System.getProperty("os.name").lowercase().contains("win")

    /** Answers OPEN with 3 pages, RENDER of page 2 never (sleeps), any other page with a PNG header. */
    private class FakeHelper(private val script: String) : PdfSessionHelper {
        override val platform = "fake"
        override fun unavailableReason(): String? = null
        override fun sessionCommand() = listOf("/bin/sh", "-c", script) to emptyMap<String, String>()
    }

    private val protocolScript = """
        while IFS= read -r line; do
          set -- ${'$'}line
          case "${'$'}1" in
            OPEN)
              if [ "${'$'}3" = BYTES ]; then head -c "${'$'}4" > /dev/null; fi
              printf 'R 0 29\nOK 3\n200 100\n100 200\n595 842\n' ;;
            RENDER)
              case "${'$'}2" in
                2) sleep 30 ;;
                1) printf 'R 12 4\nnope' ;;
                *) printf 'R 0 8\n\211PNG\r\n\032\n' ;;
              esac ;;
            *) exit 2 ;;
          esac
        done
    """.trimIndent()

    private fun open(helper: PdfSessionHelper, limits: PdfLimits = PdfLimits()): PdfDocument =
        when (val r = SessionPdfRenderer(helper).open(PdfSource.Bytes(TestPdfs.threePages()), limits)) {
            is FileResult.Success -> r.value
            is FileResult.Failure -> fail("open failed: ${r.error}")
        }

    private fun reason(result: FileResult<*>): PdfFailureReason =
        assertIs<FileEngineError.PdfFailure>(assertIs<FileResult.Failure>(result).error).reason

    private fun awaitEnded(process: Process) {
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "process still running")
    }

    @Test
    fun `many pages from one open document use one process, started on open`() {
        if (isWindows) return
        val before = HelperSessions.started
        val doc = open(FakeHelper(protocolScript))
        assertEquals(before + 1, HelperSessions.started, "one process, started by open")
        assertEquals(3, doc.pageCount)
        assertEquals(PdfPageSize(595f, 842f), doc.pageSize(2))
        repeat(25) { assertIs<FileResult.Success<PdfPageImage>>(doc.renderPage(0, 100)) }
        assertEquals(before + 1, HelperSessions.started, "25 renders reused the process")
        assertEquals(1, HelperSessions.liveProcesses().size)
        doc.close()
    }

    @Test
    fun `an error answer keeps the process and the next render works`() {
        if (isWindows) return
        val before = HelperSessions.started
        open(FakeHelper(protocolScript)).use { doc ->
            assertEquals(PdfFailureReason.PAGE_OUT_OF_RANGE, reason(doc.renderPage(1, 100)))
            assertIs<FileResult.Success<PdfPageImage>>(doc.renderPage(0, 100))
            assertEquals(before + 1, HelperSessions.started)
        }
    }

    @Test
    fun `a render over its time limit kills the process, reports TIMEOUT and the next call reopens`() {
        if (isWindows) return
        val before = HelperSessions.started
        val doc = open(FakeHelper(protocolScript), PdfLimits(renderTimeoutMillis = 700))
        val stuck = HelperSessions.liveProcesses().single()
        assertEquals(PdfFailureReason.TIMEOUT, reason(doc.renderPage(2, 100)))
        awaitEnded(stuck)
        assertTrue(HelperSessions.liveProcesses().isEmpty())

        assertIs<FileResult.Success<PdfPageImage>>(doc.renderPage(0, 100))
        assertEquals(before + 2, HelperSessions.started, "a new process after the timeout")
        assertEquals(3, doc.pageCount)
        doc.close()
        assertTrue(HelperSessions.liveProcesses().isEmpty())
    }

    @Test
    fun `close ends the process and later calls fail with CLOSED`() {
        if (isWindows) return
        val doc = open(FakeHelper(protocolScript))
        val process = HelperSessions.liveProcesses().single()
        doc.close()
        awaitEnded(process)
        assertEquals(PdfFailureReason.CLOSED, reason(doc.renderPage(0, 100)))
        doc.close()
    }

    @Test
    fun `an abandoned document does not leave its process running`() {
        if (isWindows) return
        var doc: PdfDocument? = open(FakeHelper(protocolScript))
        val process = HelperSessions.liveProcesses().single()
        doc = null
        // The Cleaner runs after garbage collection; nudge it for up to 20 seconds.
        val end = System.nanoTime() + 20_000_000_000L
        while (process.isAlive && System.nanoTime() < end) {
            System.gc()
            Thread.sleep(100)
        }
        assertFalse(process.isAlive, "the Cleaner ends the process of a document never closed")
        assertEquals(null, doc)
    }

    @Test
    fun `a helper that cannot start or dies at once is RENDERER_UNAVAILABLE`() {
        val missing = object : PdfSessionHelper {
            override val platform = "fake"
            override fun unavailableReason(): String? = null
            override fun sessionCommand() = listOf("ks-no-such-powershell-binary") to emptyMap<String, String>()
        }
        val blocked = SessionPdfRenderer(missing).open(PdfSource.Bytes(TestPdfs.threePages()))
        assertEquals(PdfFailureReason.RENDERER_UNAVAILABLE, reason(blocked))
        if (isWindows) return
        val dies = SessionPdfRenderer(FakeHelper("echo 'script blocked' >&2; exit 1")).open(PdfSource.Bytes(TestPdfs.threePages()))
        assertEquals(PdfFailureReason.RENDERER_UNAVAILABLE, reason(dies))
        assertTrue(HelperSessions.liveProcesses().isEmpty())
    }

    @Test
    fun `output that is not a frame, or too big, ends the process`() {
        if (isWindows) return
        val noise = SessionPdfRenderer(FakeHelper("echo hello; sleep 30")).open(PdfSource.Bytes(TestPdfs.threePages()))
        assertEquals(PdfFailureReason.RENDERER_UNAVAILABLE, reason(noise))
        val huge = FakeHelper(protocolScript.replace("R 0 8\\n", "R 0 999999999999\\n"))
        open(huge).use { doc ->
            assertEquals(PdfFailureReason.RENDER_FAILED, reason(doc.renderPage(0, 100)))
        }
        assertTrue(HelperSessions.liveProcesses().isEmpty())
    }

    @Test
    fun `the Windows script fits a command line`() {
        val encoded = WindowsPdfHelper().encodedScript
        assertTrue(encoded != null && encoded.length < WindowsPdfHelper.MAX_ENCODED_SCRIPT, "script is ${encoded?.length} characters")
    }
}
