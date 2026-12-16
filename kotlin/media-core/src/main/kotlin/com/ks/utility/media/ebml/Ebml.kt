// spec: RFC 8794 (Extensible Binary Meta Language), §4 (Variable-Size Integer), §5 (Element ID),
// §6 (Element Data Size, including §6.2 unknown data size), §7 (Element data types).
package com.ks.utility.media.ebml

import com.ks.utility.media.MediaError.Reason
import com.ks.utility.media.fail
import com.ks.utility.media.internal.SourceReader
import com.ks.utility.media.internal.beUnsigned

/**
 * One EBML element's header: its [id] (RFC 8794 §5, VINT_MARKER kept, as specifications write
 * IDs), where it starts, where its data starts, and its data [size] in bytes, or [UNKNOWN_SIZE].
 */
internal class EbmlElement(val id: Long, val start: Long, val dataStart: Long, val size: Long) {
    val headerSize: Int get() = (dataStart - start).toInt()
    val sizeKnown: Boolean get() = size != UNKNOWN_SIZE

    /** The position just after the data, or null for an unknown size. */
    val end: Long? get() = if (sizeKnown) dataStart + size else null

    override fun toString() = "EbmlElement(0x${id.toString(16)} at $start, data $dataStart+$size)"

    companion object {
        /** Data size whose VINT_DATA bits are all one (RFC 8794 §6.2). */
        const val UNKNOWN_SIZE = -1L
    }
}

/** EBML reading over a [SourceReader] (headers) and over bytes already in memory (element bodies). */
internal object Ebml {
    /** RFC 8794 §11.2.x: the EBML header element and the children read from it. */
    const val EBML = 0x1A45DFA3L
    const val EBML_VERSION = 0x4286L
    const val EBML_READ_VERSION = 0x42F7L
    const val EBML_MAX_ID_LENGTH = 0x42F2L
    const val EBML_MAX_SIZE_LENGTH = 0x42F3L
    const val DOC_TYPE = 0x4282L
    const val DOC_TYPE_VERSION = 0x4287L
    const val DOC_TYPE_READ_VERSION = 0x4285L

    /** RFC 8794 §11.3: global elements that may stand anywhere. */
    const val CRC32 = 0xBFL
    const val VOID = 0xECL

    /** §5: IDs are at most 4 octets long unless EBMLMaxIDLength says otherwise. */
    private const val MAX_ID_LENGTH = 4

    /** §6: Element Data Size is at most 8 octets long. */
    private const val MAX_SIZE_LENGTH = 8

    /**
     * The VINT length from its first octet (§4.1: the count of leading zero bits plus one), or 0
     * when the octet is zero (no marker within the first 8 bits, invalid for IDs and sizes here).
     */
    fun vintLength(first: Int): Int = if (first and 0xFF == 0) 0 else Integer.numberOfLeadingZeros(first and 0xFF) - 23

    /**
     * The element header at [at] in [bytes] (between [at] and [limit]), or null when the header
     * is not whole there or is not valid. [base] is the file position of `bytes[0]`.
     */
    fun header(bytes: ByteArray, at: Int, limit: Int, base: Long = 0): EbmlElement? {
        if (at < 0 || at >= limit) return null
        val idLength = vintLength(bytes[at].toInt())
        if (idLength !in 1..MAX_ID_LENGTH || at + idLength > limit) return null
        val id = beUnsigned(bytes, at, idLength)
        val sizeAt = at + idLength
        if (sizeAt >= limit) return null
        val sizeLength = vintLength(bytes[sizeAt].toInt())
        if (sizeLength !in 1..MAX_SIZE_LENGTH || sizeAt + sizeLength > limit) return null
        val raw = beUnsigned(bytes, sizeAt, sizeLength)
        val marker = 1L shl (7 * sizeLength)
        val value = raw xor marker
        // §6.2: all VINT_DATA bits set means unknown size.
        val size = if (value == marker - 1) EbmlElement.UNKNOWN_SIZE else value
        return EbmlElement(id, base + at, base + sizeAt + sizeLength, size)
    }

    /**
     * The element header at file [position], or null at the end of the source. Fails as
     * malformed when the bytes there are not a valid header.
     */
    fun header(reader: SourceReader, position: Long): EbmlElement? {
        if (reader.atEnd(position)) return null
        val bytes = reader.peek(position, MAX_ID_LENGTH + MAX_SIZE_LENGTH)
        if (bytes.isEmpty()) return null
        reader.visit(position)
        return header(bytes, 0, bytes.size, position)
            ?: fail(if (bytes.size < MAX_ID_LENGTH + MAX_SIZE_LENGTH) Reason.TRUNCATED else Reason.MALFORMED, "invalid EBML element header", position)
    }

    /**
     * Calls [action] with each child of the element whose data is `bytes[from until to]`, and the
     * end of that child's data. A child of unknown size runs to [to]. The walk stops at the first
     * child that is not whole (a damaged or cut file keeps what was read before it).
     */
    inline fun forEachChild(bytes: ByteArray, from: Int, to: Int, action: (EbmlElement, Int) -> Unit) {
        var at = from
        while (at < to) {
            val child = header(bytes, at, to) ?: return
            val dataStart = child.dataStart.toInt()
            val end = if (child.sizeKnown) {
                if (child.size > to - dataStart) return
                dataStart + child.size.toInt()
            } else {
                to
            }
            action(child, end)
            at = end
        }
    }

    /** §7.2 Unsigned Integer: 0 to 8 octets, big-endian; an empty element is 0. Null when longer. */
    fun unsigned(bytes: ByteArray, from: Int, to: Int): Long? = if (to - from in 0..8) beUnsigned(bytes, from, to - from) else null

    /** §7.1 Signed Integer: 0 to 8 octets, two's complement. */
    fun signed(bytes: ByteArray, from: Int, to: Int): Long? {
        val length = to - from
        if (length !in 0..8) return null
        if (length == 0) return 0
        val raw = beUnsigned(bytes, from, length)
        val shift = 64 - 8 * length
        return (raw shl shift) shr shift
    }

    /** §7.3 Float: 0, 4 or 8 octets, IEEE 754 big-endian; an empty element is 0. */
    fun float(bytes: ByteArray, from: Int, to: Int): Double? = when (to - from) {
        0 -> 0.0
        4 -> java.lang.Float.intBitsToFloat(beUnsigned(bytes, from, 4).toInt()).toDouble()
        8 -> java.lang.Double.longBitsToDouble(beUnsigned(bytes, from, 8))
        else -> null
    }

    /** §7.4 String and §7.5 UTF-8: the text up to the first zero octet (§7.4 allows zero padding). */
    fun string(bytes: ByteArray, from: Int, to: Int): String {
        var end = from
        while (end < to && bytes[end].toInt() != 0) end++
        return String(bytes, from, end - from, Charsets.UTF_8)
    }
}
