// spec: none (byte access only; no media format is implemented here).
package com.ks.utility.media

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Random access to the bytes of a media file, wherever they are: a local file, memory, or ranges
 * fetched on demand (an HTTP range request, an encrypted store). Every parser in media-core reads
 * through one, by position, so nothing assumes a whole file in memory or a forward-only stream.
 *
 * Reads are positional and do not move any shared cursor. Implementations made by the factories
 * below are safe to read from several threads.
 */
interface ByteSource : Closeable {
    /** The total length in bytes, or [UNKNOWN_SIZE] when the source cannot tell (a live stream). */
    val size: Long

    /**
     * Reads up to [length] bytes at [position] into [buffer] from [offset]. Returns how many were
     * read (at least 1 when [length] is above 0 and [position] is before the end), or -1 at the end.
     * Throws [IOException] when the underlying storage fails.
     */
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int

    /** Closes the source; reading afterwards throws [IOException]. The default does nothing. */
    override fun close() {}

    companion object {
        /** The value of [size] when the length is not known. */
        const val UNKNOWN_SIZE: Long = -1L

        /** The bytes of [bytes] from [offset] for [length] bytes, without copying. */
        @JvmStatic
        @JvmOverloads
        fun of(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): ByteSource {
            require(offset >= 0 && length >= 0 && offset.toLong() + length <= bytes.size) { "range outside the array" }
            return MemorySource(bytes, offset, length)
        }

        /** The local file [file], opened for reading; close the source when done. */
        @JvmStatic
        fun open(file: File): ByteSource = FileSource(file)

        /**
         * A source of [size] bytes (or [UNKNOWN_SIZE]) read in aligned blocks of [blockSize] bytes
         * through [fetcher], keeping the last [cachedBlocks] blocks. Suits HTTP range requests:
         * probing a file touches a handful of blocks at its start and wherever its index points.
         */
        @JvmStatic
        @JvmOverloads
        fun ranged(
            size: Long,
            fetcher: RangeFetcher,
            blockSize: Int = 64 * 1024,
            cachedBlocks: Int = 16,
        ): ByteSource {
            require(size >= 0 || size == UNKNOWN_SIZE) { "size must be known or UNKNOWN_SIZE" }
            require(blockSize > 0 && cachedBlocks > 0) { "blockSize and cachedBlocks must be positive" }
            return RangedSource(size, fetcher, blockSize, cachedBlocks)
        }
    }
}

/** Fetches [length] bytes at [position] of a remote or derived resource, for [ByteSource.ranged]. */
fun interface RangeFetcher {
    /**
     * The bytes at [position]: at most [length], fewer only at the end of the resource (an empty
     * array past it). Throws [IOException] on failure.
     */
    fun fetch(position: Long, length: Int): ByteArray
}

/** The bytes of this source from [start] for [length] bytes, as a source of their own. */
fun ByteSource.slice(start: Long, length: Long): ByteSource {
    require(start >= 0 && length >= 0) { "negative range" }
    if (size != ByteSource.UNKNOWN_SIZE) require(start + length <= size) { "range outside the source" }
    return SliceSource(this, start, length)
}

private class MemorySource(private val bytes: ByteArray, private val offset: Int, length: Int) : ByteSource {
    override val size: Long = length.toLong()

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        checkArgs(position, buffer, offset, length)
        if (position >= size) return -1
        val n = minOf(length.toLong(), size - position).toInt()
        System.arraycopy(bytes, this.offset + position.toInt(), buffer, offset, n)
        return n
    }
}

private class FileSource(file: File) : ByteSource {
    private val raf = RandomAccessFile(file, "r")
    private val channel: FileChannel = raf.channel
    override val size: Long = channel.size()

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        checkArgs(position, buffer, offset, length)
        if (length == 0) return 0
        if (position >= size) return -1
        // FileChannel's positional read does not move the channel's position, so threads may share it.
        return channel.read(ByteBuffer.wrap(buffer, offset, length), position)
    }

    override fun close() = raf.close()
}

private class SliceSource(private val parent: ByteSource, private val start: Long, length: Long) : ByteSource {
    override val size: Long = length

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        checkArgs(position, buffer, offset, length)
        if (position >= size) return -1
        val n = minOf(length.toLong(), size - position).toInt()
        return parent.read(start + position, buffer, offset, n)
    }
}

private class RangedSource(
    override val size: Long,
    private val fetcher: RangeFetcher,
    private val blockSize: Int,
    private val cachedBlocks: Int,
) : ByteSource {
    // Least recently used first; a LinkedHashMap in access order is a small LRU cache.
    private val cache = object : LinkedHashMap<Long, ByteArray>(cachedBlocks * 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>) = size > cachedBlocks
    }
    @Volatile private var closed = false

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        checkArgs(position, buffer, offset, length)
        if (closed) throw IOException("source closed")
        if (length == 0) return 0
        if (size != ByteSource.UNKNOWN_SIZE && position >= size) return -1
        val index = position / blockSize
        val block = block(index)
        val within = (position - index * blockSize).toInt()
        if (within >= block.size) return -1
        val n = minOf(length, block.size - within)
        System.arraycopy(block, within, buffer, offset, n)
        return n
    }

    private fun block(index: Long): ByteArray {
        synchronized(cache) { cache[index] }?.let { return it }
        val start = index * blockSize
        val want = if (size == ByteSource.UNKNOWN_SIZE) blockSize else minOf(blockSize.toLong(), size - start).toInt()
        val bytes = fetcher.fetch(start, want)
        if (bytes.size > want) throw IOException("fetcher returned ${bytes.size} bytes for $want")
        synchronized(cache) { cache[index] = bytes }
        return bytes
    }

    override fun close() {
        closed = true
        synchronized(cache) { cache.clear() }
    }
}

private fun checkArgs(position: Long, buffer: ByteArray, offset: Int, length: Int) {
    if (position < 0 || offset < 0 || length < 0 || offset.toLong() + length > buffer.size) {
        throw IndexOutOfBoundsException("position $position, offset $offset, length $length, buffer ${buffer.size}")
    }
}
