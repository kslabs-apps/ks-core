package com.ks.utility.archive.compress

import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.zip.ZipSpec
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted 7z headers ("encrypt file names", `-mhe=on`).
 *
 * Written from the public 7z format description (`7zFormat.txt`, "Header" and "StreamsInfo") and the
 * documented 7z AES coder (id `06 F1 07 01`): the file's header, which lists every name, size and date, is
 * stored as a packed stream, encrypted with the same AES-256-CBC and SHA-256 key derivation as the content,
 * and the archive's end header becomes a small `kEncodedHeader` that only says where that stream stands.
 * No code of 7-Zip or p7zip is used.
 */
internal object SevenZHeaderEncryption {
    private val SIGNATURE = byteArrayOf('7'.code.toByte(), 'z'.code.toByte(), 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
    private const val START_HEADER_SIZE = 32L

    private const val K_END = 0x00
    private const val K_PACK_INFO = 0x06
    private const val K_UNPACK_INFO = 0x07
    private const val K_SIZE = 0x09
    private const val K_CRC = 0x0A
    private const val K_FOLDER = 0x0B
    private const val K_CODERS_UNPACK_SIZE = 0x0C
    private const val K_ENCODED_HEADER = 0x17

    /** Coder flags: id size 4, has properties (bit 5). */
    private const val AES_CODER_FLAGS = 0x24
    private val AES_CODER_ID = byteArrayOf(0x06, 0xF1.toByte(), 0x07, 0x01)

    /** 2^19 SHA-256 rounds, the same cost as the content key. */
    private const val NUM_CYCLES_POWER = 19
    private const val IV_SIZE = 16
    private const val SALT_SIZE = 16

    /** Replaces the plain end header of a finished 7z file with an encrypted one, in place. */
    fun encryptInPlace(file: Path, password: CharArray) {
        RandomAccessFile(file.toFile(), "rw").use { raf ->
            val start = ByteArray(START_HEADER_SIZE.toInt())
            raf.seek(0)
            raf.readFully(start)
            for (i in SIGNATURE.indices) if (start[i] != SIGNATURE[i]) throw IOException("Not a 7z file")
            val bb = ByteBuffer.wrap(start).order(ByteOrder.LITTLE_ENDIAN)
            val nextOffset = bb.getLong(12)
            val nextSize = bb.getLong(20)
            if (nextSize == 0L) return // an empty archive has no names to hide
            if (nextSize < 0 || nextSize > 64L * 1024 * 1024) throw IOException("Unexpected 7z header size")
            val headerPos = START_HEADER_SIZE + nextOffset
            if (headerPos + nextSize != raf.length()) throw IOException("Unexpected 7z layout")
            val header = ByteArray(nextSize.toInt())
            raf.seek(headerPos)
            raf.readFully(header)

            val salt = ByteArray(SALT_SIZE).also { SecureRandom().nextBytes(it) }
            val iv = ByteArray(IV_SIZE).also { SecureRandom().nextBytes(it) }
            val key = deriveKey(password, salt, NUM_CYCLES_POWER)
            val padded = header.copyOf((header.size + 15) / 16 * 16)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val packed = cipher.doFinal(padded)
            key.fill(0)

            val crc = CRC32().apply { update(header) }.value
            val props = ByteArrayOutputStream().apply {
                // bit 7: a salt follows, bit 6: an IV follows; low 6 bits: log2 of the SHA-256 rounds.
                write(0xC0 or NUM_CYCLES_POWER)
                write(((SALT_SIZE - 1) shl 4) or (IV_SIZE - 1))
                write(salt)
                write(iv)
            }.toByteArray()

            val encoded = ByteArrayOutputStream().apply {
                write(K_ENCODED_HEADER)
                write(K_PACK_INFO)
                writeNumber(nextOffset) // the packed stream stands where the old header stood
                writeNumber(1)
                write(K_SIZE)
                writeNumber(packed.size.toLong())
                write(K_END)
                write(K_UNPACK_INFO)
                write(K_FOLDER)
                writeNumber(1) // one folder
                write(0) // not external
                writeNumber(1) // one coder
                write(AES_CODER_FLAGS)
                write(AES_CODER_ID)
                writeNumber(props.size.toLong())
                write(props)
                write(K_CODERS_UNPACK_SIZE)
                writeNumber(header.size.toLong())
                write(K_CRC)
                write(1) // all defined
                write(le32(crc))
                write(K_END)
                write(K_END) // end of StreamsInfo
            }.toByteArray()

            raf.setLength(headerPos)
            raf.seek(headerPos)
            raf.write(packed)
            raf.write(encoded)

            val newOffset = nextOffset + packed.size
            val tail = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            tail.putLong(newOffset)
            tail.putLong(encoded.size.toLong())
            tail.putInt(CRC32().apply { update(encoded) }.value.toInt())
            val tailBytes = tail.array()
            raf.seek(8)
            raf.write(le32(CRC32().apply { update(tailBytes) }.value))
            raf.write(tailBytes)
        }
    }

    /** True when the archive's end header is an encoded header whose coder is the 7z AES coder. */
    fun isHeaderEncrypted(source: ArchiveSource): Boolean {
        return try {
            ZipSpec.openChannel(source).use { ch ->
                val size = ch.size()
                if (size < START_HEADER_SIZE) return false
                val start = ByteBuffer.allocate(START_HEADER_SIZE.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                ch.position(0)
                while (start.hasRemaining()) if (ch.read(start) < 0) return false
                val nextOffset = start.getLong(12)
                val nextSize = start.getLong(20)
                if (nextSize < 6 || nextSize > 4096 || nextOffset < 0) return false
                val pos = START_HEADER_SIZE + nextOffset
                if (pos + nextSize > size) return false
                val hdr = ByteBuffer.allocate(nextSize.toInt())
                ch.position(pos)
                while (hdr.hasRemaining()) if (ch.read(hdr) < 0) return false
                val b = hdr.array()
                if ((b[0].toInt() and 0xFF) != K_ENCODED_HEADER) return false
                // A coder written as flags byte, then the 4-byte AES id.
                val needle = byteArrayOf(AES_CODER_FLAGS.toByte()) + AES_CODER_ID
                (0..b.size - needle.size).any { i -> needle.indices.all { b[i + it] == needle[it] } }
            }
        } catch (_: IOException) {
            false
        }
    }

    /** The 7z AES key: SHA-256 over (salt, password as UTF-16LE, 64-bit round counter), 2^power rounds. */
    internal fun deriveKey(password: CharArray, salt: ByteArray, power: Int): ByteArray {
        val pw = ByteArray(password.size * 2)
        for (i in password.indices) {
            pw[2 * i] = (password[i].code and 0xFF).toByte()
            pw[2 * i + 1] = (password[i].code ushr 8).toByte()
        }
        val sha = MessageDigest.getInstance("SHA-256")
        val counter = ByteArray(8)
        val rounds = 1L shl power
        var r = 0L
        while (r < rounds) {
            sha.update(salt)
            sha.update(pw)
            var v = r
            for (i in 0 until 8) {
                counter[i] = (v and 0xFF).toByte()
                v = v ushr 8
            }
            sha.update(counter)
            r++
        }
        pw.fill(0)
        return sha.digest()
    }

    private fun le32(v: Long): ByteArray =
        byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())

    /** The 7z variable-length NUMBER: leading one bits of the first byte count the extra bytes. */
    private fun ByteArrayOutputStream.writeNumber(value: Long) {
        var first = 0
        var mask = 0x80
        var i = 0
        while (i < 8) {
            if (value < (1L shl (7 * (i + 1)))) {
                first = first or (value ushr (8 * i)).toInt()
                break
            }
            first = first or mask
            mask = mask ushr 1
            i++
        }
        write(first)
        for (j in 0 until i) write(((value ushr (8 * j)) and 0xFF).toInt())
    }
}
