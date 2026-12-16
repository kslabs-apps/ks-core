package com.ks.utility.file.pdf

import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileResult
import com.ks.utility.file.FileType
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * How a desktop OS renderer is started per call: one helper process per call, speaking the protocol of
 * `native/pdf/ks_pdf_mac.c` (info / render, PDF path or bytes on stdin, PNG or text on stdout). Used by
 * macOS; Windows keeps one process per open document instead ([SessionPdfRenderer]).
 */
internal interface PdfPlatform {
    val platform: String

    /** Why the helper cannot run here, or null when it can. */
    fun unavailableReason(): String?
}

internal interface PdfHelper : PdfPlatform {
    /** The command and environment for one call. [args] are the protocol arguments after the mode. */
    fun command(mode: String, src: String, args: List<String>): Pair<List<String>, Map<String, String>>
}

internal class ProcessResult(val exitCode: Int, val stdout: ByteArray, val stderr: String, val timedOut: Boolean)

internal object HelperProcess {
    fun run(
        command: List<String>,
        environment: Map<String, String>,
        stdin: ByteArray?,
        timeoutMillis: Long,
        maxStdoutBytes: Long,
    ): ProcessResult {
        val builder = ProcessBuilder(command)
        builder.environment().putAll(environment)
        val process = builder.start()
        val stdout = Drain(process.inputStream, maxStdoutBytes)
        val stderr = Drain(process.errorStream, 64L * 1024)
        val writer = Thread {
            try {
                process.outputStream.use { out -> if (stdin != null) out.write(stdin) }
            } catch (_: IOException) {
                // The helper stopped reading (it failed early); its exit code says why.
            }
        }
        listOf(stdout, stderr, writer).forEach { it.isDaemon = true; it.start() }
        val finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        if (!finished || stdout.overflow) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        stdout.join(2_000)
        stderr.join(2_000)
        val err = stderr.bytes().toString(Charsets.UTF_8).lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("CoreGraphics PDF has logged") }
            .joinToString(" ")
            .take(500)
        return when {
            !finished -> ProcessResult(-1, ByteArray(0), err, timedOut = true)
            stdout.overflow -> ProcessResult(-1, ByteArray(0), "Output over $maxStdoutBytes bytes", timedOut = false)
            else -> ProcessResult(process.exitValue(), stdout.bytes(), err, timedOut = false)
        }
    }

    private class Drain(private val input: InputStream, private val limit: Long) : Thread() {
        private val buffer = ByteArrayOutputStream()

        @Volatile
        var overflow = false

        override fun run() {
            val chunk = ByteArray(64 * 1024)
            try {
                input.use {
                    while (true) {
                        val n = it.read(chunk)
                        if (n < 0) break
                        if (buffer.size() + n > limit) {
                            overflow = true
                            break
                        }
                        buffer.write(chunk, 0, n)
                    }
                }
            } catch (_: IOException) {
                // The process was stopped.
            }
        }

        fun bytes(): ByteArray = synchronized(this) { buffer.toByteArray() }
    }
}

/** A [PdfRenderer] backed by a [PdfHelper] process per call: macOS CoreGraphics. */
internal class ProcessPdfRenderer(private val helper: PdfHelper) : PdfRenderer {
    override val platform: String get() = helper.platform
    override val isAvailable: Boolean get() = helper.unavailableReason() == null

    override fun open(source: PdfSource, limits: PdfLimits): FileResult<PdfDocument> {
        preflightSource(source, limits)?.let { return it }
        helper.unavailableReason()?.let { return PdfSafety.pdfFailure(PdfFailureReason.RENDERER_UNAVAILABLE, it) }

        val result = call(source, "info", listOf(limits.maxPages.toString()), limits.openTimeoutMillis, 1L shl 20)
        if (result is FileResult.Failure) return result
        return when (val sizes = parsePageInfo((result as FileResult.Success).value, limits)) {
            is FileResult.Failure -> sizes
            is FileResult.Success -> FileResult.Success(ProcessPdfDocument(source, sizes.value, limits))
        }
    }

    /** Runs one helper call; maps exit codes to the engine's errors. */
    private fun call(
        source: PdfSource,
        mode: String,
        args: List<String>,
        timeoutMillis: Long,
        maxStdout: Long,
    ): FileResult<ByteArray> {
        val src = when (source) {
            is PdfSource.File -> source.path.toAbsolutePath().toString()
            is PdfSource.Bytes -> "-"
        }
        val (command, env) = helper.command(mode, src, args)
        val result = try {
            HelperProcess.run(command, env, (source as? PdfSource.Bytes)?.bytes, timeoutMillis, maxStdout)
        } catch (e: IOException) {
            return PdfSafety.pdfFailure(PdfFailureReason.RENDERER_UNAVAILABLE, "Cannot start the renderer: ${e.message}")
        }
        if (result.timedOut) {
            return PdfSafety.pdfFailure(PdfFailureReason.TIMEOUT, "Stopped after $timeoutMillis ms")
        }
        if (result.exitCode == 0) return FileResult.Success(result.stdout)
        return mapHelperCode(result.exitCode, result.stderr.ifBlank { "Renderer exit code ${result.exitCode}" })
    }

    private inner class ProcessPdfDocument(
        private var source: PdfSource?,
        private val sizes: List<PdfPageSize>,
        private val limits: PdfLimits,
    ) : PdfDocument {
        override val pageCount: Int get() = sizes.size

        override fun pageSize(index: Int): PdfPageSize = sizes[index]

        override fun renderPage(index: Int, targetWidthPx: Int): FileResult<PdfPageImage> {
            val current = source ?: return PdfSafety.pdfFailure(PdfFailureReason.CLOSED, "The document is closed")
            if (index !in sizes.indices) {
                return PdfSafety.pdfFailure(PdfFailureReason.PAGE_OUT_OF_RANGE, "Page $index of ${sizes.size}")
            }
            val size = PdfSafety.renderSize(sizes[index], targetWidthPx, limits)
            if (size is FileResult.Failure) return size
            val (w, h) = (size as FileResult.Success).value
            // A PNG is at most the raw RGBA bitmap plus a little framing.
            val maxPng = w.toLong() * h * 4 + (1L shl 20)
            val result = call(current, "render", listOf(index.toString(), w.toString(), h.toString()), limits.renderTimeoutMillis, maxPng)
            if (result is FileResult.Failure) return result
            val png = (result as FileResult.Success).value
            if (png.size < 8 || png[1] != 'P'.code.toByte() || png[2] != 'N'.code.toByte()) {
                return PdfSafety.pdfFailure(PdfFailureReason.RENDER_FAILED, "The renderer gave no PNG image")
            }
            return FileResult.Success(PdfPageImage(w, h, png))
        }

        override fun close() {
            source = null
        }
    }
}

/** Size and `%PDF-` header check on [source] before any OS renderer sees it; null when fine. */
internal fun preflightSource(source: PdfSource, limits: PdfLimits): FileResult.Failure? {
    val head: ByteArray
    val total: Long
    when (source) {
        is PdfSource.Bytes -> {
            head = source.bytes.copyOf(minOf(source.bytes.size, PdfSafety.HEADER_SEARCH_BYTES))
            total = source.bytes.size.toLong()
        }
        is PdfSource.File -> try {
            total = Files.size(source.path)
            head = Files.newInputStream(source.path).use { it.readNBytes(PdfSafety.HEADER_SEARCH_BYTES) }
        } catch (e: IOException) {
            return FileResult.Failure(FileEngineError.IoError(e.message ?: "Cannot read the PDF", source.path))
        }
    }
    return PdfSafety.preflight(head, total, limits)?.let { FileResult.Failure(it) }
}

/** Reads a helper's page list ("OK n" then "widthPt heightPt" per page) into page sizes. */
internal fun parsePageInfo(info: ByteArray, limits: PdfLimits): FileResult<List<PdfPageSize>> {
    val lines = info.toString(Charsets.US_ASCII).lines().filter { it.isNotBlank() }
    val count = lines.firstOrNull()?.takeIf { it.startsWith("OK ") }?.removePrefix("OK ")?.trim()?.toIntOrNull()
    if (count == null || count <= 0 || lines.size != count + 1) {
        return FileResult.Failure(FileEngineError.MalformedDocument("Unexpected renderer answer", FileType.PDF))
    }
    if (count > limits.maxPages) {
        return PdfSafety.pdfFailure(PdfFailureReason.TOO_MANY_PAGES, "$count pages, limit ${limits.maxPages}")
    }
    return FileResult.Success(
        lines.drop(1).map { line ->
            val parts = line.trim().split(' ')
            PdfPageSize(parts.getOrNull(0)?.toFloatOrNull() ?: 0f, parts.getOrNull(1)?.toFloatOrNull() ?: 0f)
        },
    )
}

/** Maps a helper's non-zero exit or answer code (the protocol of both helpers) to the engine's errors. */
internal fun mapHelperCode(code: Int, detail: String): FileResult.Failure = when (code) {
    10 -> FileResult.Failure(FileEngineError.MalformedDocument(detail, FileType.PDF))
    11 -> PdfSafety.pdfFailure(PdfFailureReason.PASSWORD_PROTECTED, detail)
    12 -> PdfSafety.pdfFailure(PdfFailureReason.PAGE_OUT_OF_RANGE, detail)
    13 -> PdfSafety.pdfFailure(PdfFailureReason.TOO_MANY_PAGES, detail)
    15 -> PdfSafety.pdfFailure(PdfFailureReason.RENDERER_UNAVAILABLE, detail)
    else -> PdfSafety.pdfFailure(PdfFailureReason.RENDER_FAILED, detail)
}
