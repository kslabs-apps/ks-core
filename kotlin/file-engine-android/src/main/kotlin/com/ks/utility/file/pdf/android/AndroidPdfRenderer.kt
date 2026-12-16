package com.ks.utility.file.pdf.android

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileResult
import com.ks.utility.file.FileType
import com.ks.utility.file.pdf.PdfDocument
import com.ks.utility.file.pdf.PdfFailureReason
import com.ks.utility.file.pdf.PdfLimits
import com.ks.utility.file.pdf.PdfPageImage
import com.ks.utility.file.pdf.PdfPageSize
import com.ks.utility.file.pdf.PdfRenderer
import com.ks.utility.file.pdf.PdfSafety
import com.ks.utility.file.pdf.PdfSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import android.graphics.pdf.PdfRenderer as OsPdfRenderer

/**
 * Android's [PdfRenderer]: the OS's own `android.graphics.pdf.PdfRenderer`, no PDF library
 * (specs/file-engine.md, "PDF"). The same limits as on desktop apply ([PdfSafety]).
 *
 * The OS renderer needs a seekable file descriptor. A [PdfSource.File] is opened read-only; a
 * [PdfSource.Bytes] goes into an anonymous memory file (`memfd`, Android 11+), so it never touches
 * the disk; on Android 8 to 10 it is written to a file in [scratchDir] (pass the app's private
 * `cacheDir`) that is deleted as soon as it is open.
 *
 * Rendering runs in-process on one worker thread per document. A render over
 * [PdfLimits.renderTimeoutMillis] returns TIMEOUT and the document closes itself once the stuck
 * render ends (the OS renderer cannot be interrupted).
 */
class AndroidPdfRenderer(private val scratchDir: File) : PdfRenderer {
    override val platform: String = "android-pdfrenderer"
    override val isAvailable: Boolean = true

    override fun open(source: PdfSource, limits: PdfLimits): FileResult<PdfDocument> {
        val head: ByteArray
        val total: Long
        when (source) {
            is PdfSource.Bytes -> {
                head = source.bytes.copyOf(minOf(source.bytes.size, PdfSafety.HEADER_SEARCH_BYTES))
                total = source.bytes.size.toLong()
            }
            is PdfSource.File -> try {
                total = Files.size(source.path)
                head = Files.newInputStream(source.path).use { input ->
                    // InputStream.readNBytes needs Android 13; read the head by hand.
                    val buffer = ByteArray(PdfSafety.HEADER_SEARCH_BYTES)
                    var filled = 0
                    while (filled < buffer.size) {
                        val n = input.read(buffer, filled, buffer.size - filled)
                        if (n < 0) break
                        filled += n
                    }
                    buffer.copyOf(filled)
                }
            } catch (e: IOException) {
                return FileResult.Failure(FileEngineError.IoError(e.message ?: "Cannot read the PDF", source.path))
            }
        }
        PdfSafety.preflight(head, total, limits)?.let { return FileResult.Failure(it) }

        val descriptor = try {
            when (source) {
                is PdfSource.File -> ParcelFileDescriptor.open(source.path.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
                is PdfSource.Bytes -> descriptorFor(source.bytes)
            }
        } catch (e: Exception) {
            return failure(PdfFailureReason.RENDERER_UNAVAILABLE, "Cannot open the PDF: ${e.message}")
        }

        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "ks-pdf-render").apply { isDaemon = true } }
        val opened = executor.submit<FileResult<OsPdfRenderer>> {
            try {
                FileResult.Success(OsPdfRenderer(descriptor))
            } catch (e: SecurityException) {
                failure(PdfFailureReason.PASSWORD_PROTECTED, e.message ?: "The PDF needs a password")
            } catch (e: IOException) {
                FileResult.Failure(FileEngineError.MalformedDocument(e.message ?: "Not a readable PDF", FileType.PDF))
            } catch (e: RuntimeException) {
                FileResult.Failure(FileEngineError.MalformedDocument(e.message ?: "Not a readable PDF", FileType.PDF))
            }
        }
        val result = try {
            opened.get(limits.openTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            executor.submit { runCatching { (opened.get() as? FileResult.Success)?.value?.close() }; descriptor.close() }
            executor.shutdown()
            return failure(PdfFailureReason.TIMEOUT, "Stopped after ${limits.openTimeoutMillis} ms")
        } catch (e: ExecutionException) {
            FileResult.Failure(FileEngineError.MalformedDocument(e.cause?.message ?: "Not a readable PDF", FileType.PDF))
        }
        if (result is FileResult.Failure) {
            runCatching { descriptor.close() }
            executor.shutdown()
            return result
        }
        val renderer = (result as FileResult.Success).value
        val count = renderer.pageCount
        val refusal = when {
            count <= 0 -> FileResult.Failure(FileEngineError.MalformedDocument("The PDF has no pages", FileType.PDF))
            count > limits.maxPages -> failure(PdfFailureReason.TOO_MANY_PAGES, "$count pages, limit ${limits.maxPages}")
            else -> null
        }
        if (refusal != null) {
            executor.submit { renderer.close(); descriptor.close() }
            executor.shutdown()
            return refusal
        }
        return FileResult.Success(AndroidPdfDocument(renderer, descriptor, executor, limits))
    }

    private fun descriptorFor(bytes: ByteArray): ParcelFileDescriptor {
        if (Build.VERSION.SDK_INT >= 30) {
            val fd = Os.memfd_create("ks-pdf", 0)
            try {
                FileOutputStream(fd).write(bytes)
                Os.lseek(fd, 0, OsConstants.SEEK_SET)
                return ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
        }
        val file = File.createTempFile("ks-pdf-", ".pdf", scratchDir)
        try {
            file.writeBytes(bytes)
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            file.delete()
        }
    }
}

/** An open PDF on Android. Besides PNG, [renderBitmap] gives the [Bitmap] itself. */
class AndroidPdfDocument internal constructor(
    private val renderer: OsPdfRenderer,
    private val descriptor: ParcelFileDescriptor,
    private val executor: ExecutorService,
    private val limits: PdfLimits,
) : PdfDocument {
    private val sizes = arrayOfNulls<PdfPageSize>(renderer.pageCount)

    @Volatile
    private var closed = false

    override val pageCount: Int = renderer.pageCount

    override fun pageSize(index: Int): PdfPageSize {
        sizes[index]?.let { return it }
        val size = runOnRenderer {
            renderer.openPage(index).use { PdfPageSize(it.width.toFloat(), it.height.toFloat()) }
        }
        val value = (size as? FileResult.Success)?.value ?: PdfPageSize(0f, 0f)
        sizes[index] = value
        return value
    }

    /** Renders page [index] [targetWidthPx] wide into an ARGB_8888 [Bitmap] on white. */
    fun renderBitmap(index: Int, targetWidthPx: Int): FileResult<Bitmap> {
        if (closed) return failure(PdfFailureReason.CLOSED, "The document is closed")
        if (index !in 0 until pageCount) return failure(PdfFailureReason.PAGE_OUT_OF_RANGE, "Page $index of $pageCount")
        val size = PdfSafety.renderSize(pageSize(index), targetWidthPx, limits)
        if (size is FileResult.Failure) return size
        val (w, h) = (size as FileResult.Success).value
        return runOnRenderer {
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            renderer.openPage(index).use { it.render(bitmap, null, null, OsPdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
            bitmap
        }
    }

    override fun renderPage(index: Int, targetWidthPx: Int): FileResult<PdfPageImage> =
        when (val bitmap = renderBitmap(index, targetWidthPx)) {
            is FileResult.Failure -> bitmap
            is FileResult.Success -> {
                val out = ByteArrayOutputStream()
                bitmap.value.compress(Bitmap.CompressFormat.PNG, 100, out)
                val image = PdfPageImage(bitmap.value.width, bitmap.value.height, out.toByteArray())
                bitmap.value.recycle()
                FileResult.Success(image)
            }
        }

    override fun close() {
        if (closed) return
        closed = true
        executor.submit { runCatching { renderer.close() }; runCatching { descriptor.close() } }
        executor.shutdown()
    }

    private fun <T> runOnRenderer(block: () -> T): FileResult<T> {
        if (closed) return failure(PdfFailureReason.CLOSED, "The document is closed")
        val future = try {
            executor.submit<T> { block() }
        } catch (e: Exception) {
            return failure(PdfFailureReason.CLOSED, "The document is closed")
        }
        return try {
            FileResult.Success(future.get(limits.renderTimeoutMillis, TimeUnit.MILLISECONDS))
        } catch (_: TimeoutException) {
            close() // the queued close runs once the stuck render ends
            failure(PdfFailureReason.TIMEOUT, "Stopped after ${limits.renderTimeoutMillis} ms")
        } catch (e: ExecutionException) {
            failure(PdfFailureReason.RENDER_FAILED, e.cause?.message ?: "The page could not be rendered")
        }
    }
}

private fun failure(reason: PdfFailureReason, detail: String) =
    FileResult.Failure(FileEngineError.PdfFailure(reason, detail))
