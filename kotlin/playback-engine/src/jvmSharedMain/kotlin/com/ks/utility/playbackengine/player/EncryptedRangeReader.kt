package com.ks.utility.playbackengine.player

import java.io.IOException

/**
 * The player-independent part of reading a byte range from a [SeekableDataSource]: open at a
 * position with an optional length, refuse a start outside the data, count what is left, clamp
 * reads to it, report the end, and close once. The Media3 `SeekableEncryptedDataSource` is a thin
 * adapter over it (it maps the exceptions to `DataSourceException` codes and reports transfers),
 * so this logic is tested on the JVM with real `KSENC1` files.
 *
 * Not thread-safe: one player loader thread drives it, as Media3 does with a `DataSource`.
 */
internal class EncryptedRangeReader(private val factory: SeekableDataSourceFactory) {
    /** The start asked for is negative or past the end of the data. */
    class PositionOutOfRangeException(position: Long, length: Long) :
        IOException("Read position $position is outside 0..$length")

    private var source: SeekableDataSource? = null
    private var position: Long = 0L

    /** Bytes left to read, or [LENGTH_UNSET] when neither the caller nor the source knows. */
    var remaining: Long = LENGTH_UNSET
        private set

    /** True between a successful [open] and the next [close]. */
    var isOpen: Boolean = false
        private set

    /**
     * Opens a fresh source from the factory and starts at [startPosition]. [requestedLength] is
     * the number of bytes asked for, or [LENGTH_UNSET] for "to the end". Returns the number of
     * bytes that can be read ([remaining]), or [LENGTH_UNSET] when unknown.
     *
     * Throws [PositionOutOfRangeException] for a negative start or one past the end, and passes on
     * any exception of the factory or of the source's length; the source is closed in both cases.
     */
    fun open(startPosition: Long, requestedLength: Long = LENGTH_UNSET): Long {
        val openedSource = factory.open()
        val totalLength = try {
            openedSource.length
        } catch (e: Exception) {
            runCatching { openedSource.close() }
            throw e
        }
        if (startPosition < 0L || (totalLength >= 0L && startPosition > totalLength)) {
            runCatching { openedSource.close() }
            throw PositionOutOfRangeException(startPosition, totalLength)
        }
        source = openedSource
        position = startPosition
        remaining = when {
            requestedLength != LENGTH_UNSET -> requestedLength
            totalLength >= 0L -> totalLength - startPosition
            else -> LENGTH_UNSET
        }
        isOpen = true
        return remaining
    }

    /**
     * Reads up to [length] bytes into [buffer] at [offset], never more than [remaining]. Returns
     * the count read (0 when [length] is 0), or [END_OF_INPUT] at the end or when not open.
     * Exceptions of the source (a failed chunk tag is an [IOException]) are passed on.
     */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return END_OF_INPUT
        val wanted = if (remaining == LENGTH_UNSET) length else minOf(length.toLong(), remaining).toInt()
        val active = source ?: return END_OF_INPUT
        val read = active.readAt(position, buffer, offset, wanted)
        if (read < 0) return END_OF_INPUT
        if (read == 0) return 0
        position += read
        if (remaining != LENGTH_UNSET) remaining -= read
        return read
    }

    /**
     * Closes the source, ignoring its errors. Returns true only for the first close after a
     * successful [open], when the caller reports the end of the transfer; false otherwise.
     */
    fun close(): Boolean {
        val active = source
        source = null
        try {
            active?.close()
        } catch (_: Exception) {
        }
        val wasOpen = isOpen
        isOpen = false
        return wasOpen
    }

    companion object {
        /** Same value as Media3's `C.LENGTH_UNSET`. */
        const val LENGTH_UNSET: Long = -1L

        /** Same value as Media3's `C.RESULT_END_OF_INPUT`. */
        const val END_OF_INPUT: Int = -1
    }
}
