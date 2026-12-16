// spec: ISO/IEC 14496-12 (ISO base media file format) §4.2 (Object structure: Box, FullBox,
// largesize, size 0 to the end of the file, 'uuid' extended type); Apple QuickTime File Format
// Specification, "Atoms" (the same layout, called atoms).
package com.ks.utility.media.isobmff

import com.ks.utility.media.MediaError.Reason
import com.ks.utility.media.fail
import com.ks.utility.media.internal.SourceReader
import com.ks.utility.media.internal.beUnsigned
import com.ks.utility.media.internal.fourccAt

/** One box's header: its four-character [type], where it starts, its header size, and its whole [size] (header included). */
internal class Box(val type: String, val start: Long, val headerSize: Int, val size: Long) {
    val dataStart: Long get() = start + headerSize
    val dataSize: Long get() = size - headerSize
    val end: Long get() = start + size

    override fun toString() = "Box('$type' at $start, $size bytes)"
}

/** Box headers, from a [SourceReader] (top level) or from bytes in memory (inside a loaded box). */
internal object Boxes {
    /**
     * The box header at [at] in [bytes] before [limit], or null when it is not whole or its size
     * does not fit. A size of 0 (to the end) is taken as running to [limit]. [base] is the file
     * position of `bytes[0]`.
     */
    fun header(bytes: ByteArray, at: Int, limit: Int, base: Long = 0): Box? {
        if (at < 0 || limit - at < 8) return null
        var size = beUnsigned(bytes, at, 4)
        val type = fourccAt(bytes, at + 4)
        var headerSize = 8
        if (size == 1L) {
            if (limit - at < 16) return null
            size = beUnsigned(bytes, at + 8, 8)
            headerSize = 16
        } else if (size == 0L) {
            size = (limit - at).toLong()
        }
        if (type == "uuid") headerSize += 16
        if (size < headerSize || size > limit - at) return null
        return Box(type, base + at, headerSize, size)
    }

    /**
     * The top-level box header at file [position], or null at the end of the source. A size of 0
     * runs to the end of a source of known size. Fails as malformed when the header is not valid.
     */
    fun header(reader: SourceReader, position: Long): Box? {
        if (reader.atEnd(position)) return null
        val bytes = reader.peek(position, 32)
        if (bytes.isEmpty()) return null
        reader.visit(position)
        if (bytes.size < 8) fail(Reason.TRUNCATED, "box header cut", position)
        var size = beUnsigned(bytes, 0, 4)
        val type = fourccAt(bytes, 4)
        var headerSize = 8
        when (size) {
            1L -> {
                if (bytes.size < 16) fail(Reason.TRUNCATED, "box header cut", position)
                size = beUnsigned(bytes, 8, 8)
                headerSize = 16
            }
            0L -> size = if (reader.size >= 0) reader.size - position else Long.MAX_VALUE - position
        }
        if (type == "uuid") headerSize += 16
        if (size < headerSize) fail(Reason.MALFORMED, "box '${printable(type)}' of $size bytes", position)
        return Box(type, position, headerSize, size)
    }

    /** Calls [action] with each child box in `bytes[from until to]`; stops at the first child that is not whole. */
    inline fun forEachChild(bytes: ByteArray, from: Int, to: Int, action: (Box) -> Unit) {
        var at = from
        while (at < to) {
            val child = header(bytes, at, to) ?: return
            action(child)
            at = (child.start + child.size).toInt()
        }
    }

    /** The first child of type [type] in `bytes[from until to]`, or null. */
    fun child(bytes: ByteArray, from: Int, to: Int, type: String): Box? {
        forEachChild(bytes, from, to) { if (it.type == type) return it }
        return null
    }

    /** A box type made safe for messages. */
    fun printable(type: String) = type.map { if (it in ' '..'~') it else '?' }.joinToString("")
}
