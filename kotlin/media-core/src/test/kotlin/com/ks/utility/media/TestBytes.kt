package com.ks.utility.media

import java.nio.ByteBuffer

/** Builders for tiny hand-made Matroska and MP4 files (RFC 8794 element headers, ISO BMFF boxes). */
object Mkv {
    fun idBytes(id: Long) = (7 downTo 0).map { (id ushr (it * 8)).toByte() }.dropWhile { it == 0.toByte() }.toByteArray()

    /** A size VINT of the shortest length that holds [n] (all-ones is reserved for "unknown"). */
    fun size(n: Long): ByteArray {
        var length = 1
        while (n >= (1L shl (7 * length)) - 1) length++
        val value = n or (1L shl (7 * length))
        return ByteArray(length) { (value ushr ((length - 1 - it) * 8)).toByte() }
    }

    fun el(id: Long, vararg content: ByteArray): ByteArray {
        val data = content.fold(byteArrayOf(), ByteArray::plus)
        return idBytes(id) + size(data.size.toLong()) + data
    }

    /** An element of unknown size (RFC 8794 §6.2): an 8-octet size with all data bits set. */
    fun unknown(id: Long, vararg content: ByteArray): ByteArray =
        idBytes(id) + byteArrayOf(0x01, -1, -1, -1, -1, -1, -1, -1) + content.fold(byteArrayOf(), ByteArray::plus)

    fun uint(id: Long, value: Long): ByteArray {
        val bytes = (7 downTo 0).map { (value ushr (it * 8)).toByte() }.dropWhile { it == 0.toByte() }.toByteArray()
        return el(id, if (bytes.isEmpty()) byteArrayOf(0) else bytes)
    }

    fun str(id: Long, text: String) = el(id, text.encodeToByteArray())
    fun float(id: Long, value: Double) = el(id, ByteBuffer.allocate(8).putDouble(value).array())
    fun float32(id: Long, value: Float) = el(id, ByteBuffer.allocate(4).putFloat(value).array())

    fun header(docType: String = "matroska") = el(
        0x1A45DFA3,
        uint(0x4286, 1), uint(0x42F7, 1), uint(0x42F2, 4), uint(0x42F3, 8),
        str(0x4282, docType), uint(0x4287, 4), uint(0x4285, 2),
    )
}

object Mp4 {
    fun u8(v: Int) = byteArrayOf(v.toByte())
    fun u16(v: Int) = ByteBuffer.allocate(2).putShort(v.toShort()).array()
    fun u32(v: Long) = ByteBuffer.allocate(4).putInt(v.toInt()).array()
    fun u64(v: Long) = ByteBuffer.allocate(8).putLong(v).array()
    fun cc(s: String) = s.toByteArray(Charsets.ISO_8859_1).also { require(it.size == 4) }
    fun zeros(n: Int) = ByteArray(n)

    fun box(type: String, vararg content: ByteArray): ByteArray {
        val data = content.fold(byteArrayOf(), ByteArray::plus)
        return u32(8L + data.size) + cc(type) + data
    }

    fun fullBox(type: String, version: Int, flags: Int, vararg content: ByteArray) =
        box(type, u8(version), byteArrayOf((flags ushr 16).toByte(), (flags ushr 8).toByte(), flags.toByte()), *content)

    /** A box written with a 64-bit largesize. */
    fun largeBox(type: String, vararg content: ByteArray): ByteArray {
        val data = content.fold(byteArrayOf(), ByteArray::plus)
        return u32(1) + cc(type) + u64(16L + data.size) + data
    }

    fun ftyp(major: String, vararg compatible: String) =
        box("ftyp", cc(major), u32(0), *compatible.map(::cc).toTypedArray())

    fun mvhd(timescale: Long, duration: Long) =
        fullBox("mvhd", 0, 0, u32(0), u32(0), u32(timescale), u32(duration), zeros(80))

    fun tkhd(id: Long, enabled: Boolean, width: Int = 0, height: Int = 0) = fullBox(
        "tkhd", 0, if (enabled) 3 else 2,
        u32(0), u32(0), u32(id), u32(0), u32(0), zeros(8), u16(0), u16(0), u16(0), u16(0), zeros(36),
        u32(width.toLong() shl 16), u32(height.toLong() shl 16),
    )

    /** Packed ISO 639-2/T language (§8.4.2.3). */
    fun lang(code: String) = ((code[0].code - 0x60) shl 10) or ((code[1].code - 0x60) shl 5) or (code[2].code - 0x60)

    fun mdhd(timescale: Long, duration: Long, language: Int) =
        fullBox("mdhd", 0, 0, u32(0), u32(0), u32(timescale), u32(duration), u16(language), u16(0))

    fun hdlr(type: String) = fullBox("hdlr", 0, 0, u32(0), cc(type), zeros(12), "Handler\u0000".encodeToByteArray())

    fun visualEntry(format: String, width: Int, height: Int, vararg children: ByteArray) = box(
        format, zeros(6), u16(1), zeros(16), u16(width), u16(height), u32(0x00480000), u32(0x00480000),
        u32(0), u16(1), zeros(32), u16(0x18), u16(0xFFFF), *children,
    )

    fun audioEntry(format: String, channels: Int, bits: Int, rate: Int, vararg children: ByteArray, version: Int = 0) = box(
        format, zeros(6), u16(1), u16(version), u16(0), u32(0), u16(channels), u16(bits), u16(0), u16(0),
        u32(rate.toLong() shl 16), *children,
    )

    fun stsd(entry: ByteArray) = fullBox("stsd", 0, 0, u32(1), entry)
    fun stts(count: Long, delta: Long) = fullBox("stts", 0, 0, u32(1), u32(count), u32(delta))
    fun stsz(vararg sizes: Long) = fullBox("stsz", 0, 0, u32(0), u32(sizes.size.toLong()), *sizes.map(::u32).toTypedArray())

    fun trak(tkhd: ByteArray, mdhd: ByteArray, hdlr: ByteArray, stbl: ByteArray, vararg extra: ByteArray) =
        box("trak", tkhd, box("mdia", mdhd, hdlr, box("minf", stbl)), *extra)

    /** esds with an ES descriptor holding a decoder config descriptor of [objectType]. */
    fun esds(objectType: Int): ByteArray {
        val config = byteArrayOf(0x04, 13, objectType.toByte(), 0x15) + zeros(3) + u32(0) + u32(128_000)
        val es = byteArrayOf(0x03, (3 + config.size).toByte()) + u16(1) + u8(0) + config
        return fullBox("esds", 0, 0, es)
    }
}
