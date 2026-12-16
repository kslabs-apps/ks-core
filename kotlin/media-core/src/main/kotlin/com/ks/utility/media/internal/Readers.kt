// spec: none (bounded big-endian reading shared by the EBML and ISO BMFF readers).
package com.ks.utility.media.internal

import com.ks.utility.media.ByteSource
import com.ks.utility.media.MediaError.Reason
import com.ks.utility.media.MediaLimits
import com.ks.utility.media.fail
import java.io.IOException

/**
 * Reads ranges of a [ByteSource] for the parsers, keeping one window of recent bytes so the many
 * small header reads of a walk cost one read of the source each window. Counts visited structures
 * against [MediaLimits.maxElements] and the bytes of the structures it reads into memory against
 * [MediaLimits.maxTotalAllocationBytes], before allocating them; the parsers check nesting depth and
 * sample counts with [checkNesting] and [checkSamples].
 */
internal class SourceReader(val source: ByteSource, val limits: MediaLimits) {
    val size: Long = source.size
    private var windowStart = 0L
    private var window = ByteArray(0)
    private var visited = 0
    private var allocated = 0L

    /** Counts one more structure visited; fails past the limit. */
    fun visit(position: Long) {
        if (++visited > limits.maxElements) fail(Reason.LIMIT_EXCEEDED, "more than ${limits.maxElements} elements", position)
    }

    /** Whether [position] is at or past the end of a source of known size. */
    fun atEnd(position: Long) = size != ByteSource.UNKNOWN_SIZE && position >= size

    /**
     * Up to [length] bytes at [position], fewer only at the end of the source. Small reads go
     * through the window.
     */
    fun peek(position: Long, length: Int): ByteArray {
        if (position < 0) fail(Reason.MALFORMED, "negative position", position)
        if (length > WINDOW) return readRaw(position, length)
        if (position < windowStart || position + length > windowStart + window.size) {
            window = readRaw(position, WINDOW)
            windowStart = position
        }
        val from = (position - windowStart).toInt()
        val to = minOf(from + length, window.size)
        return if (from >= to) ByteArray(0) else window.copyOfRange(from, to)
    }

    /**
     * Exactly [length] bytes at [position], within [MediaLimits.maxElementBytes]; fails when the
     * source ends first. Kept structures ([keep], the default) also count towards
     * [MediaLimits.maxTotalAllocationBytes]; a caller that drops the bytes before its next read
     * (an MP4 `moof`) passes false.
     */
    fun readFully(position: Long, length: Long, keep: Boolean = true): ByteArray {
        if (length < 0) fail(Reason.MALFORMED, "negative length", position)
        if (length > limits.maxElementBytes) {
            fail(Reason.LIMIT_EXCEEDED, "structure of $length bytes is over ${limits.maxElementBytes}", position)
        }
        if (keep) {
            if (length > limits.maxTotalAllocationBytes - allocated) {
                fail(Reason.LIMIT_EXCEEDED, "structures of more than ${limits.maxTotalAllocationBytes} bytes in all", position)
            }
            allocated += length
        }
        val bytes = peek(position, length.toInt())
        if (bytes.size < length) fail(Reason.TRUNCATED, "file ends inside a structure", position)
        return bytes
    }

    private fun readRaw(position: Long, length: Int): ByteArray {
        val want = if (size == ByteSource.UNKNOWN_SIZE) length else minOf(length.toLong(), (size - position).coerceAtLeast(0)).toInt()
        val out = ByteArray(want)
        var done = 0
        try {
            while (done < want) {
                val n = source.read(position + done, out, done, want - done)
                if (n <= 0) break
                done += n
            }
        } catch (e: IOException) {
            fail(Reason.IO, "read failed: ${e.message}", position + done)
        }
        return if (done == want) out else out.copyOf(done)
    }

    private companion object {
        const val WINDOW = 64 * 1024
    }
}

/** Big-endian reads from a byte array; any read past [end] fails as truncated. */
internal class Cursor(val bytes: ByteArray, var at: Int = 0, val end: Int = bytes.size, private val base: Long = 0) {
    val remaining: Int get() = end - at

    fun need(n: Int) {
        if (n < 0 || n > end - at) fail(Reason.TRUNCATED, "structure ends early", base + at)
    }

    fun u8(): Int { need(1); return bytes[at++].toInt() and 0xFF }
    fun u16(): Int { need(2); return (u8() shl 8) or u8() }
    fun u24(): Int { need(3); return (u16() shl 8) or u8() }
    fun u32(): Long { need(4); return (u16().toLong() shl 16) or u16().toLong() }
    fun u64(): Long { need(8); return (u32() shl 32) or u32() }
    fun skip(n: Int) { need(n); at += n }
    fun bytes(n: Int): ByteArray { need(n); return bytes.copyOfRange(at, at + n).also { at += n } }
    fun fourcc(): String { need(4); return fourccAt(bytes, at).also { at += 4 } }
}

/** The four bytes at [at] as text, for box types and codec tags (ISO-8859-1, so every byte maps to one char). */
internal fun fourccAt(bytes: ByteArray, at: Int): String = String(bytes, at, 4, Charsets.ISO_8859_1)

/** Big-endian unsigned value of [length] bytes (1 to 8) at [at]. */
internal fun beUnsigned(bytes: ByteArray, at: Int, length: Int): Long {
    var value = 0L
    for (i in at until at + length) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
    return value
}

/** Fails when a structure at [depth] (1 for a top-level box or a Segment's child) is nested deeper than [MediaLimits.maxNestingDepth]. */
internal fun MediaLimits.checkNesting(depth: Int, position: Long) {
    if (depth > maxNestingDepth) fail(Reason.LIMIT_EXCEEDED, "structures nested deeper than $maxNestingDepth", position)
}

/** Fails when one track's tables declare more than [MediaLimits.maxSampleCount] samples. */
internal fun MediaLimits.checkSamples(count: Long, position: Long) {
    if (count < 0 || count > maxSampleCount) fail(Reason.LIMIT_EXCEEDED, "a track of $count samples is over $maxSampleCount", position)
}
