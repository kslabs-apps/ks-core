package com.ks.utility.archive.zip

import com.ks.utility.archive.ArchiveSource
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.zip.CRC32

internal object ZipSpec {
    const val SIG_LOCAL_FILE_HEADER = 0x04034B50
    const val SIG_DATA_DESCRIPTOR = 0x08074B50
    const val SIG_CENTRAL_DIRECTORY = 0x02014B50
    const val SIG_EOCD = 0x06054B50
    const val SIG_ZIP64_EOCD = 0x06064B50
    const val SIG_ZIP64_EOCD_LOCATOR = 0x07064B50

    const val METHOD_STORE = 0
    const val METHOD_DEFLATE = 8
    const val METHOD_DEFLATE64 = 9
    const val METHOD_BZIP2 = 12
    const val METHOD_LZMA = 14
    const val METHOD_WINZIP_AES = 99

    const val FLAG_ENCRYPTED = 0x0001
    const val FLAG_LZMA_EOS = 0x0002
    const val FLAG_DATA_DESCRIPTOR = 0x0008
    const val FLAG_UTF8 = 0x0800

    const val EXTRA_ZIP64 = 0x0001
    const val EXTRA_NTFS = 0x000A
    const val EXTRA_EXTENDED_TIMESTAMP = 0x5455
    const val EXTRA_INFOZIP_UNICODE_PATH = 0x7075
    const val EXTRA_WINZIP_AES = 0x9901

    const val ZIP64_LIMIT_U32 = 0xFFFFFFFFL
    const val ZIP64_LIMIT_U16 = 0xFFFF

    const val WINZIP_AES_VENDOR_ID = 0x4541 // "AE"
    const val WINZIP_AE1 = 1
    const val WINZIP_AE2 = 2

    fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    fun u32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    fun i32(bytes: ByteArray, offset: Int): Int = u32(bytes, offset).toInt()

    fun i64(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 4].toLong() and 0xFFL) shl 32) or
            ((bytes[offset + 5].toLong() and 0xFFL) shl 40) or
            ((bytes[offset + 6].toLong() and 0xFFL) shl 48) or
            ((bytes[offset + 7].toLong() and 0xFFL) shl 56)

    fun putU16(buf: ByteBuffer, value: Int) {
        buf.putShort((value and 0xFFFF).toShort())
    }

    fun putU32(buf: ByteBuffer, value: Long) {
        buf.putInt((value and 0xFFFFFFFFL).toInt())
    }

    fun putI64(buf: ByteBuffer, value: Long) {
        buf.putLong(value)
    }

    fun leBuffer(capacity: Int): ByteBuffer = ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN)

    fun dosToEpochMs(dosTime: Int, dosDate: Int): Long? {
        if (dosDate == 0 && dosTime == 0) return null
        val year = ((dosDate ushr 9) and 0x7F) + 1980
        val month = (dosDate ushr 5) and 0x0F
        val day = dosDate and 0x1F
        val hour = (dosTime ushr 11) and 0x1F
        val minute = (dosTime ushr 5) and 0x3F
        val second = (dosTime and 0x1F) * 2
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }
        return runCatching {
            LocalDateTime.of(year, month, day, hour, minute, second)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        }.getOrNull()
    }

    fun epochMsToDos(epochMs: Long): Pair<Int, Int> {
        val dt = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault())
        if (dt.year < 1980) return 0 to ((1 shl 5) or 1)
        val year = (dt.year - 1980).coerceIn(0, 127)
        val dosDate = (year shl 9) or (dt.monthValue shl 5) or dt.dayOfMonth
        val dosTime = (dt.hour shl 11) or (dt.minute shl 5) or (dt.second / 2)
        return dosTime to dosDate
    }

    fun decodeEntryName(rawBytes: ByteArray, flags: Int, extra: ByteArray): String {
        val unicodeName = parseInfoZipUnicodePath(rawBytes, extra)
        if (unicodeName != null) return unicodeName
        return if ((flags and FLAG_UTF8) != 0) {
            String(rawBytes, Charsets.UTF_8)
        } else {
            Cp437.decode(rawBytes)
        }
    }

    private fun parseInfoZipUnicodePath(rawNameBytes: ByteArray, extra: ByteArray): String? {
        var pos = 0
        while (pos + 4 <= extra.size) {
            val id = u16(extra, pos)
            val len = u16(extra, pos + 2)
            pos += 4
            if (pos + len > extra.size) break
            if (id == EXTRA_INFOZIP_UNICODE_PATH && len >= 5) {
                val version = extra[pos].toInt() and 0xFF
                if (version == 1) {
                    val expectedCrc = u32(extra, pos + 1)
                    val crc = CRC32().apply { update(rawNameBytes) }.value
                    if (crc == expectedCrc) {
                        return String(extra, pos + 5, len - 5, Charsets.UTF_8)
                    }
                }
            }
            pos += len
        }
        return null
    }

    fun openChannel(source: ArchiveSource): SeekableByteChannel = when (source) {
        is ArchiveSource.File -> FileChannel.open(source.path, StandardOpenOption.READ)
        is ArchiveSource.MultiVolume -> {
            if (source.parts.size == 1) {
                FileChannel.open(source.parts.first(), StandardOpenOption.READ)
            } else {
                val channels = source.parts.map { FileChannel.open(it, StandardOpenOption.READ) }
                org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel(channels)
            }
        }
        is ArchiveSource.Bytes -> InMemorySeekableByteChannel(source.data)
    }

    fun readFully(channel: SeekableByteChannel, offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        val buf = ByteBuffer.wrap(out)
        synchronized(channel) {
            channel.position(offset)
            while (buf.hasRemaining()) {
                val n = channel.read(buf)
                if (n < 0) throw EOFException("Unexpected EOF while reading ZIP structure at $offset")
            }
        }
        return out
    }
}

internal class InMemorySeekableByteChannel(private val data: ByteArray) : SeekableByteChannel {
    private var open = true
    private var pos = 0L

    override fun isOpen(): Boolean = open

    override fun close() {
        open = false
    }

    override fun read(dst: ByteBuffer): Int {
        if (!open) throw IOException("Channel closed")
        if (pos >= data.size) return -1
        val available = (data.size - pos.toInt()).coerceAtMost(dst.remaining())
        dst.put(data, pos.toInt(), available)
        pos += available
        return available
    }

    override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException("Read-only channel")

    override fun position(): Long = pos

    override fun position(newPosition: Long): SeekableByteChannel {
        require(newPosition >= 0) { "Negative position: $newPosition" }
        pos = newPosition
        return this
    }

    override fun size(): Long = data.size.toLong()

    override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException("Read-only channel")
}

internal class BoundedChannelInputStream(
    private val channel: SeekableByteChannel,
    startOffset: Long,
    length: Long,
) : InputStream() {
    private var offset = startOffset
    private var remaining = length
    private val single = ByteArray(1)

    override fun read(): Int {
        val n = read(single, 0, 1)
        return if (n < 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining <= 0L) return -1
        val toRead = minOf(len.toLong(), remaining).toInt()
        val buf = ByteBuffer.wrap(b, off, toRead)
        val read = synchronized(channel) {
            channel.position(offset)
            channel.read(buf)
        }
        if (read <= 0) return -1
        offset += read
        remaining -= read
        return read
    }
}

/**
 * Lock-free read-only input stream over a slice of a [FileChannel] using positional reads,
 * safe for concurrent decompression of multiple ZIP entries from the same channel.
 */
internal class PositionalFileChannelInputStream(
    private val channel: FileChannel,
    startOffset: Long,
    length: Long,
) : InputStream() {
    private var offset = startOffset
    private var remaining = length
    private val single = ByteArray(1)

    override fun read(): Int {
        val n = read(single, 0, 1)
        return if (n < 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining <= 0L) return -1
        val toRead = minOf(len.toLong(), remaining).toInt()
        val buf = ByteBuffer.wrap(b, off, toRead)
        val read = channel.read(buf, offset)
        if (read <= 0) return -1
        offset += read
        remaining -= read
        return read
    }
}
