package com.ks.utility.file.pdf

import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileResult
import com.ks.utility.file.FileType
import java.nio.file.Path
import kotlin.math.roundToLong

/**
 * Limits applied to every untrusted PDF (specs/file-engine.md, "PDF").
 *
 * @property maxBytes largest PDF accepted (default 200 MiB, the plan's preview limit).
 * @property maxPages documents with more pages are refused at open.
 * @property maxRenderPixels largest rendered image, width x height (default 40 megapixels).
 * @property maxRenderDimension largest rendered width or height in pixels.
 * @property openTimeoutMillis time allowed to open a document and read its page sizes.
 * @property renderTimeoutMillis time allowed to render one page; the renderer is stopped after it.
 */
data class PdfLimits(
    val maxBytes: Long = 200L * 1024 * 1024,
    val maxPages: Int = 10_000,
    val maxRenderPixels: Long = 40_000_000L,
    val maxRenderDimension: Int = 16_384,
    val openTimeoutMillis: Long = 30_000L,
    val renderTimeoutMillis: Long = 30_000L,
)

/** A page's size in PDF points (1/72 inch), crop box with the page rotation applied. */
data class PdfPageSize(val widthPoints: Float, val heightPoints: Float)

/** One rendered page: a PNG image of [widthPx] x [heightPx] pixels on a white background. */
class PdfPageImage(val widthPx: Int, val heightPx: Int, val png: ByteArray)

/** Where a PDF comes from. [Bytes] stays in memory: no renderer writes it to disk on desktop. */
sealed interface PdfSource {
    class File(val path: Path) : PdfSource
    class Bytes(val bytes: ByteArray) : PdfSource
}

/** Why a PDF operation failed; carried by [FileEngineError.PdfFailure]. */
enum class PdfFailureReason {
    /** The document needs a password (an empty password did not open it). */
    PASSWORD_PROTECTED,

    /** More pages than [PdfLimits.maxPages]. */
    TOO_MANY_PAGES,

    /** The asked image is over [PdfLimits.maxRenderPixels] or [PdfLimits.maxRenderDimension]. */
    RENDER_TOO_LARGE,

    /** The page index is outside the document. */
    PAGE_OUT_OF_RANGE,

    /** The OS renderer did not finish within the time limit and was stopped. */
    TIMEOUT,

    /** The OS renderer failed on a page it had opened. */
    RENDER_FAILED,

    /** No OS PDF renderer on this platform (yet), or it could not be started. */
    RENDERER_UNAVAILABLE,

    /** The document was closed. */
    CLOSED,
}

/** An open PDF. Not thread-safe; [close] it when done. */
interface PdfDocument : AutoCloseable {
    val pageCount: Int

    /** Size of page [index] (0-based), in points. */
    fun pageSize(index: Int): PdfPageSize

    /**
     * Renders page [index] (0-based) [targetWidthPx] pixels wide, height from the page's aspect
     * ratio, to a PNG image. Failures: [PdfFailureReason.PAGE_OUT_OF_RANGE],
     * [PdfFailureReason.RENDER_TOO_LARGE], [PdfFailureReason.TIMEOUT], [PdfFailureReason.RENDER_FAILED].
     */
    fun renderPage(index: Int, targetWidthPx: Int): FileResult<PdfPageImage>

    override fun close()
}

/** A platform's OS PDF renderer: [PdfEngine.desktop] on macOS and Windows, a separate module on Android. */
interface PdfRenderer {
    /** Short platform name, such as "macos-coregraphics" or "windows-data-pdf". */
    val platform: String

    /** False where this platform has no renderer yet; [open] then fails with RENDERER_UNAVAILABLE. */
    val isAvailable: Boolean

    /**
     * Opens [source] under [limits]: checks size and the `%PDF-` header, then asks the OS renderer
     * for the page count and sizes. Malformed, truncated or page-less files fail with
     * [FileEngineError.MalformedDocument]; a file over [PdfLimits.maxBytes] with
     * [FileEngineError.SizeLimitExceeded]; the rest with [FileEngineError.PdfFailure].
     */
    fun open(source: PdfSource, limits: PdfLimits = PdfLimits()): FileResult<PdfDocument>
}

/** Checks shared by every renderer, so each platform applies the same limits. */
object PdfSafety {
    private val PDF_MAGIC = "%PDF-".toByteArray(Charsets.US_ASCII)

    /** How far into the file the `%PDF-` header may start (as most readers allow). */
    const val HEADER_SEARCH_BYTES = 1024

    /** Size and header check before any OS renderer sees the bytes. Returns null when fine. */
    fun preflight(head: ByteArray, totalBytes: Long, limits: PdfLimits): FileEngineError? {
        if (totalBytes > limits.maxBytes) return FileEngineError.SizeLimitExceeded(totalBytes, limits.maxBytes)
        if (totalBytes == 0L) return FileEngineError.MalformedDocument("Empty file", FileType.PDF)
        val end = minOf(head.size, HEADER_SEARCH_BYTES) - PDF_MAGIC.size
        for (start in 0..end) {
            if (PDF_MAGIC.indices.all { head[start + it] == PDF_MAGIC[it] }) return null
        }
        return FileEngineError.MalformedDocument("No %PDF- header", FileType.PDF)
    }

    /**
     * The pixel size for rendering [page] [targetWidthPx] wide, or the failure when it breaks a
     * limit. Height keeps the page's aspect ratio and is at least 1 pixel.
     */
    fun renderSize(page: PdfPageSize, targetWidthPx: Int, limits: PdfLimits): FileResult<Pair<Int, Int>> {
        if (targetWidthPx <= 0 || page.widthPoints <= 0f || page.heightPoints <= 0f ||
            !page.widthPoints.isFinite() || !page.heightPoints.isFinite()
        ) {
            return pdfFailure(PdfFailureReason.RENDER_TOO_LARGE, "Bad width or page size")
        }
        val height = (targetWidthPx.toDouble() * page.heightPoints / page.widthPoints).roundToLong().coerceAtLeast(1)
        if (targetWidthPx > limits.maxRenderDimension || height > limits.maxRenderDimension ||
            targetWidthPx.toLong() * height > limits.maxRenderPixels
        ) {
            return pdfFailure(PdfFailureReason.RENDER_TOO_LARGE, "${targetWidthPx}x$height is over the render limit")
        }
        return FileResult.Success(targetWidthPx to height.toInt())
    }

    internal fun pdfFailure(reason: PdfFailureReason, detail: String): FileResult.Failure =
        FileResult.Failure(FileEngineError.PdfFailure(reason, detail))
}
