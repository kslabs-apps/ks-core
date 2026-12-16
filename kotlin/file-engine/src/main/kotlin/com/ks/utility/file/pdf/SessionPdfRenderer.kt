package com.ks.utility.file.pdf

import com.ks.utility.file.FileResult
import java.io.IOException
import java.lang.ref.Cleaner
import java.util.Base64

/** A desktop OS renderer reached through one long-lived helper process per open document. */
internal interface PdfSessionHelper : PdfPlatform {
    /** The command and environment that start one helper process. */
    fun sessionCommand(): Pair<List<String>, Map<String, String>>
}

/**
 * A [PdfRenderer] that keeps one helper process per open [PdfDocument] (Windows: PowerShell with
 * Windows.Data.Pdf), started when the document opens (never before) and ended by `close()`.
 * Opening sends the PDF once; page sizes and every render are then requests to the same process.
 * A request over its time limit kills the process: that call fails with TIMEOUT, and the next
 * call starts a new process and reopens the document. PDF bytes travel over the pipe only.
 */
internal class SessionPdfRenderer(private val helper: PdfSessionHelper) : PdfRenderer {
    override val platform: String get() = helper.platform
    override val isAvailable: Boolean get() = helper.unavailableReason() == null

    override fun open(source: PdfSource, limits: PdfLimits): FileResult<PdfDocument> {
        preflightSource(source, limits)?.let { return it }
        helper.unavailableReason()?.let { return PdfSafety.pdfFailure(PdfFailureReason.RENDERER_UNAVAILABLE, it) }
        val document = SessionDocument(helper, source, limits)
        val sizes = document.firstOpen()
        if (sizes is FileResult.Failure) {
            document.close()
            return sizes
        }
        return FileResult.Success(document)
    }
}

/** Holds the process of one document; shares no reference to the document so a [Cleaner] can end it. */
private class SessionHolder {
    @Volatile
    var session: HelperSession? = null

    fun release() {
        val current = session
        session = null
        current?.destroy()
    }
}

private class SessionDocument(
    private val helper: PdfSessionHelper,
    @Volatile private var source: PdfSource?,
    private val limits: PdfLimits,
) : PdfDocument {
    private val holder = SessionHolder()
    private val lock = Any()

    @Volatile
    private var closed = false
    private var sizes: List<PdfPageSize> = emptyList()

    init {
        HelperSessions.cleaner.register(this, holder::release)
    }

    override val pageCount: Int get() = sizes.size

    override fun pageSize(index: Int): PdfPageSize = sizes[index]

    /** Starts the process and opens the document in it; the page sizes, or why not. */
    fun firstOpen(): FileResult<List<PdfPageSize>> = synchronized(lock) {
        val result = openInNewProcess(firstTime = true)
        if (result is FileResult.Failure) result else FileResult.Success(sizes)
    }

    override fun renderPage(index: Int, targetWidthPx: Int): FileResult<PdfPageImage> {
        if (closed) return PdfSafety.pdfFailure(PdfFailureReason.CLOSED, "The document is closed")
        if (index !in sizes.indices) {
            return PdfSafety.pdfFailure(PdfFailureReason.PAGE_OUT_OF_RANGE, "Page $index of ${sizes.size}")
        }
        val size = PdfSafety.renderSize(sizes[index], targetWidthPx, limits)
        if (size is FileResult.Failure) return size
        val (w, h) = (size as FileResult.Success).value
        // A PNG is at most the raw RGBA bitmap plus a little framing.
        val maxPng = w.toLong() * h * 4 + (1L shl 20)
        synchronized(lock) {
            if (closed) return PdfSafety.pdfFailure(PdfFailureReason.CLOSED, "The document is closed")
            var session = holder.session?.takeIf { it.alive }
            if (session == null) {
                val reopened = openInNewProcess(firstTime = false)
                if (reopened is FileResult.Failure) return reopened
                session = holder.session ?: return PdfSafety.pdfFailure(PdfFailureReason.CLOSED, "The document is closed")
            }
            val reply = session.request("RENDER $index $w $h\n".toByteArray(), null, limits.renderTimeoutMillis, maxPng)
            val payload = when (val r = interpret(reply, session, limits.renderTimeoutMillis, whileOpening = false)) {
                is FileResult.Failure -> return r
                is FileResult.Success -> r.value
            }
            if (payload.size < 8 || payload[1] != 'P'.code.toByte() || payload[2] != 'N'.code.toByte()) {
                return PdfSafety.pdfFailure(PdfFailureReason.RENDER_FAILED, "The renderer gave no PNG image")
            }
            return FileResult.Success(PdfPageImage(w, h, payload))
        }
    }

    /** Starts a process, sends the document and checks the page list. Caller holds [lock]. */
    private fun openInNewProcess(firstTime: Boolean): FileResult<Unit> {
        val current = source ?: return PdfSafety.pdfFailure(PdfFailureReason.CLOSED, "The document is closed")
        holder.release()
        val (command, environment) = helper.sessionCommand()
        val session = try {
            HelperSession.start(command, environment)
        } catch (e: IOException) {
            return PdfSafety.pdfFailure(PdfFailureReason.RENDERER_UNAVAILABLE, "Cannot start the renderer: ${e.message}")
        }
        holder.session = session
        if (closed) {
            holder.release()
            return PdfSafety.pdfFailure(PdfFailureReason.CLOSED, "The document is closed")
        }
        val header: String
        val body: ByteArray?
        when (current) {
            is PdfSource.Bytes -> {
                header = "OPEN ${limits.maxPages} BYTES ${current.bytes.size}\n"
                body = current.bytes
            }
            is PdfSource.File -> {
                val path = Base64.getEncoder().encodeToString(current.path.toAbsolutePath().toString().toByteArray(Charsets.UTF_8))
                header = "OPEN ${limits.maxPages} FILE $path\n"
                body = null
            }
        }
        val reply = session.request(header.toByteArray(), body, limits.openTimeoutMillis, 1L shl 20)
        val info = when (val r = interpret(reply, session, limits.openTimeoutMillis, whileOpening = true)) {
            is FileResult.Failure -> {
                holder.release()
                return r
            }
            is FileResult.Success -> r.value
        }
        val parsed = when (val p = parsePageInfo(info, limits)) {
            is FileResult.Failure -> {
                holder.release()
                return p
            }
            is FileResult.Success -> p.value
        }
        if (firstTime) {
            sizes = parsed
        } else if (parsed != sizes) {
            holder.release()
            return PdfSafety.pdfFailure(PdfFailureReason.RENDER_FAILED, "The document changed while open")
        }
        return FileResult.Success(Unit)
    }

    /** Turns a helper answer into the payload or the engine's error; a dead process is dropped. */
    private fun interpret(
        reply: HelperSession.Reply,
        session: HelperSession,
        timeoutMillis: Long,
        whileOpening: Boolean,
    ): FileResult<ByteArray> = when (reply) {
        is HelperSession.Reply.TimedOut -> {
            holder.release()
            PdfSafety.pdfFailure(PdfFailureReason.TIMEOUT, "Stopped after $timeoutMillis ms")
        }
        is HelperSession.Reply.Dead -> {
            holder.release()
            when {
                closed -> PdfSafety.pdfFailure(PdfFailureReason.CLOSED, "The document is closed")
                // No answer from a process just started: it cannot run here (blocked, or no WinRT).
                whileOpening -> PdfSafety.pdfFailure(PdfFailureReason.RENDERER_UNAVAILABLE, reply.detail)
                else -> PdfSafety.pdfFailure(PdfFailureReason.RENDER_FAILED, reply.detail)
            }
        }
        is HelperSession.Reply.Frame -> when {
            reply.code == 0 -> FileResult.Success(reply.payload)
            else -> {
                val detail = reply.payload.toString(Charsets.UTF_8).take(500).ifBlank { "Renderer code ${reply.code}" }
                if (reply.code == 15) session.destroy()
                mapHelperCode(reply.code, detail)
            }
        }
    }

    override fun close() {
        closed = true
        source = null
        holder.release()
    }
}
