package com.ks.utility.file.doc

import com.ks.utility.file.FileEngineError
import java.io.FilterInputStream
import java.io.InputStream

// AST-049, KU-073: DocumentReadOptions.isCancelled stops a document read. The readers check it
// before they start, on every bulk read of the document's bytes (text, CSV, each OOXML part and
// the XML the SAX parser pulls), between OOXML parts and worksheets, and every few hundred
// Markdown lines; a cancelled read returns FileEngineError.Cancelled.

/** Thrown inside a reader when its options say the read is cancelled; never leaves file-engine. */
internal class DocumentCancelledException : RuntimeException("Document read cancelled", null, false, false)

internal fun DocumentReadOptions.throwIfCancelled() {
    if (isCancelled?.invoke() == true) throw DocumentCancelledException()
}

/** Checks [isCancelled] on every bulk read and at least every 64 KiB of single-byte reads. */
internal class CancellableInputStream(input: InputStream, private val isCancelled: () -> Boolean) : FilterInputStream(input) {
    private var singleReads = 0

    override fun read(): Int {
        if (++singleReads >= SINGLE_READS_PER_CHECK) {
            singleReads = 0
            check()
        }
        return super.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        check()
        return super.read(b, off, len)
    }

    override fun skip(n: Long): Long {
        check()
        return super.skip(n)
    }

    private fun check() {
        if (isCancelled()) throw DocumentCancelledException()
    }

    private companion object {
        const val SINGLE_READS_PER_CHECK = 64 * 1024
    }
}

/** [this] stream, checking [options]' cancellation as it is read (unchanged when nothing can cancel). */
internal fun InputStream.cancellable(options: DocumentReadOptions): InputStream =
    options.isCancelled?.let { CancellableInputStream(this, it) } ?: this

/** Runs a read, turning a cancellation (before it or during it) into [FileEngineError.Cancelled]. */
internal inline fun <T : ParsedDocument> cancellableRead(options: DocumentReadOptions, read: () -> DocumentResult<T>): DocumentResult<T> =
    try {
        options.throwIfCancelled()
        read()
    } catch (_: DocumentCancelledException) {
        DocumentResult.Failure(FileEngineError.Cancelled)
    }
