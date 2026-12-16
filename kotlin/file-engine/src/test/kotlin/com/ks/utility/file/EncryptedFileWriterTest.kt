package com.ks.utility.file

import com.ks.utility.file.crypto.ChunkCryptoException
import com.ks.utility.file.crypto.ChunkedAesGcm
import com.ks.utility.file.crypto.EncryptedFileWriter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EncryptedFileWriterTest {
    @TempDir
    lateinit var dir: Path

    private val cs = 4096
    private val sealed = cs + ChunkedAesGcm.TAG_SIZE_BYTES

    private fun <T> ok(r: FileResult<T>): T = assertIs<FileResult.Success<T>>(r).value

    private fun cryptoReason(r: FileResult<*>): CryptoErrorReason =
        assertIs<FileEngineError.CryptoError>(assertIs<FileResult.Failure>(r).error).reason

    private fun readAll(path: Path, key: javax.crypto.SecretKey): ByteArray = ok(ChunkedAesGcm.decryptToBytes(path, key))

    @Test
    fun writesInOddPiecesAndReadsBackWithSeeksAtEveryChunkBoundary() {
        val key = ChunkedAesGcm.generateKey()
        val plain = Random(7).nextBytes(cs * 5 + 123)
        val target = dir.resolve("a.bin")
        val w = ok(EncryptedFileWriter.create(target, key, cs))
        assertEquals(0L, w.resumeOffset)
        var off = 0
        val sizes = intArrayOf(1, 4095, 4096, 7, 9000, 3)
        var i = 0
        while (off < plain.size) {
            val n = minOf(sizes[i++ % sizes.size], plain.size - off)
            w.write(plain, off, n)
            off += n
        }
        val info = ok(w.finish())
        assertEquals(plain.size.toLong(), info.plaintextSize)
        assertEquals(6L, info.chunkCount)
        assertEquals(Files.size(target), info.encryptedSize)
        assertFalse(Files.exists(EncryptedFileWriter.partPathFor(target)))
        assertContentEquals(plain, readAll(target, key))

        for (pos in listOf(0, cs - 1, cs, cs + 1, 2 * cs - 1, 5 * cs, plain.size - 1)) {
            val len = minOf(300, plain.size - pos)
            val got = ok(ChunkedAesGcm.readRange(target, key, pos.toLong(), len))
            assertContentEquals(plain.copyOfRange(pos, pos + len), got, "at $pos")
        }
        assertEquals(plain.size.toLong(), ok(ChunkedAesGcm.verify(target, key)))
        // A stream reader (image decoders) sees the same bytes.
        val streamed = ok(ChunkedAesGcm.openDecryptedInputStream(target, key)).use { it.readBytes() }
        assertContentEquals(plain, streamed)
    }

    @Test
    fun emptyAndExactMultipleDownloadsRoundTrip() {
        val key = ChunkedAesGcm.generateKey()
        val empty = dir.resolve("empty")
        val info = ok(ok(EncryptedFileWriter.create(empty, key, cs)).finish())
        assertEquals(0L, info.plaintextSize)
        assertEquals(0, readAll(empty, key).size)

        val exact = Random(3).nextBytes(cs * 3)
        val target = dir.resolve("exact")
        val w = ok(EncryptedFileWriter.create(target, key, cs))
        w.write(exact)
        assertEquals(3L, ok(w.finish()).chunkCount)
        assertContentEquals(exact, readAll(target, key))
    }

    @Test
    fun aClosedDownloadResumesAtTheLastWholeChunk() {
        val key = ChunkedAesGcm.generateKey()
        val plain = Random(11).nextBytes(cs * 6 + 77)
        val target = dir.resolve("movie")
        ok(EncryptedFileWriter.create(target, key, cs)).use { w ->
            w.write(plain, 0, cs * 2 + cs / 2) // two chunks sealed, half a chunk only in memory
            w.flush()
        }
        val r = ok(EncryptedFileWriter.resume(target, key))
        assertEquals(2L * cs, r.resumeOffset)
        r.write(plain.inputStream(r.resumeOffset.toInt(), plain.size - r.resumeOffset.toInt()))
        ok(r.finish())
        assertContentEquals(plain, readAll(target, key))
    }

    @Test
    fun aTornChunkResumesWhenTheSourceIsTheSame() {
        val key = ChunkedAesGcm.generateKey()
        val plain = Random(12).nextBytes(cs * 5 + 10)
        val target = dir.resolve("torn")
        writeTornPart(target, key, plain, wholeChunks = 2, tornBytes = 1000)
        val r = ok(EncryptedFileWriter.resume(target, key))
        assertEquals(2L * cs, r.resumeOffset)
        r.write(plain, r.resumeOffset.toInt(), plain.size - r.resumeOffset.toInt())
        ok(r.finish())
        assertContentEquals(plain, readAll(target, key))
    }

    // A changed source after a crash must never seal the same chunk index with other bytes (GCM nonce reuse).
    @Test
    fun aTornChunkWithOtherBytesIsRefusedAndNothingIsWritten() {
        val key = ChunkedAesGcm.generateKey()
        val plain = Random(13).nextBytes(cs * 5)
        val target = dir.resolve("changed")
        val part = EncryptedFileWriter.partPathFor(target)
        writeTornPart(target, key, plain, wholeChunks = 2, tornBytes = 500)
        val before = Files.readAllBytes(part)

        val changed = plain.copyOf().also { it[2 * cs + 5] = (it[2 * cs + 5] + 1).toByte() }
        val r = ok(EncryptedFileWriter.resume(target, key))
        val e = runCatching {
            r.write(changed, r.resumeOffset.toInt(), changed.size - r.resumeOffset.toInt())
            r.finish().also { if (it is FileResult.Failure) throw ChunkCryptoException(it.error as FileEngineError.CryptoError) }
        }.exceptionOrNull()
        assertEquals(CryptoErrorReason.RESUME_MISMATCH, assertIs<ChunkCryptoException>(e).error.reason)
        kotlin.test.assertFailsWith<java.io.IOException> { r.write(ByteArray(1)) } // unusable from then on
        r.close()
        assertContentEquals(before, Files.readAllBytes(part), "the refused chunk never reached the disk")
        assertTrue(EncryptedFileWriter.discard(target))
    }

    @Test
    fun aSourceThatEndsWhereThePartEndedIsRefused() {
        val key = ChunkedAesGcm.generateKey()
        val plain = Random(14).nextBytes(cs * 3)
        val target = dir.resolve("short")
        ok(EncryptedFileWriter.create(target, key, cs)).use { it.write(plain) } // 2 sealed + 1 buffered
        val r = ok(EncryptedFileWriter.resume(target, key))
        assertEquals(2L * cs, r.resumeOffset)
        assertEquals(CryptoErrorReason.RESUME_MISMATCH, cryptoReason(r.finish()))
    }

    @Test
    fun resumeRefusesAWrongKeyATamperedPartAndAMissingHeader() {
        val key = ChunkedAesGcm.generateKey()
        val plain = Random(15).nextBytes(cs * 4)
        val target = dir.resolve("p")
        writeTornPart(target, key, plain, wholeChunks = 3, tornBytes = 0)
        assertEquals(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, cryptoReason(EncryptedFileWriter.resume(target, ChunkedAesGcm.generateKey())))

        val part = EncryptedFileWriter.partPathFor(target)
        flipByte(part, ChunkedAesGcm.HEADER_SIZE + 2L * sealed + 17)
        assertEquals(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, cryptoReason(EncryptedFileWriter.resume(target, key)))

        FileChannel.open(part, StandardOpenOption.WRITE).use { it.truncate(30) }
        assertEquals(CryptoErrorReason.TRUNCATED, cryptoReason(EncryptedFileWriter.resume(target, key)))
        assertIs<FileResult.Failure>(EncryptedFileWriter.resume(dir.resolve("none"), key))
    }

    @Test
    fun aFinishedFileDetectsTamperingAndTruncation() {
        val key = ChunkedAesGcm.generateKey()
        val plain = Random(16).nextBytes(cs * 3 + 9)
        val target = dir.resolve("f")
        val fw = ok(EncryptedFileWriter.create(target, key, cs))
        fw.write(plain)
        ok(fw.finish())

        val tampered = dir.resolve("t")
        Files.copy(target, tampered)
        flipByte(tampered, ChunkedAesGcm.HEADER_SIZE + sealed + 3L)
        assertEquals(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, cryptoReason(ChunkedAesGcm.verify(tampered, key)))
        // Chunks before the tampered one still read: damage is found per chunk.
        assertContentEquals(plain.copyOf(100), ok(ChunkedAesGcm.readRange(tampered, key, 0, 100)))

        val cut = dir.resolve("c")
        Files.copy(target, cut)
        FileChannel.open(cut, StandardOpenOption.WRITE).use { it.truncate(Files.size(target) - 1) }
        assertEquals(CryptoErrorReason.TRUNCATED, cryptoReason(ChunkedAesGcm.verify(cut, key)))

        // The wrong key fails at the first chunk.
        assertEquals(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, cryptoReason(ChunkedAesGcm.verify(target, ChunkedAesGcm.generateKey())))
    }

    @Test
    fun noPlaintextReachesTheDiskWhileWritingOrAfter() {
        val key = ChunkedAesGcm.generateKey()
        val marker = "KS-PLAINTEXT-MARKER-".toByteArray()
        val plain = ByteArray(cs * 3) { marker[it % marker.size] }
        val target = dir.resolve("secret")
        val w = ok(EncryptedFileWriter.create(target, key, cs))
        w.write(plain)
        w.flush()
        assertFalse(contains(Files.readAllBytes(w.partPath), marker))
        ok(w.finish())
        assertFalse(contains(Files.readAllBytes(target), marker))
        Files.list(dir).use { files -> assertEquals(listOf("secret"), files.map { it.fileName.toString() }.toList()) }
    }

    @Test
    fun aLargeDownloadStreamsThroughWithoutBeingHeldInMemory() {
        val key = ChunkedAesGcm.generateKey()
        val size = 256L * 1024 * 1024
        val target = dir.resolve("large")
        val w = ok(EncryptedFileWriter.create(target, key))
        val inDigest = MessageDigest.getInstance("SHA-256")
        val copied = w.write(PatternStream(size, inDigest))
        assertEquals(size, copied)
        val info = ok(w.finish())
        assertEquals(size, info.plaintextSize)

        val outDigest = MessageDigest.getInstance("SHA-256")
        ok(ChunkedAesGcm.openDecryptedChannel(target, key)).use { ch ->
            val buf = ByteBuffer.allocate(1 shl 20)
            while (ch.read(buf.clear()) >= 0) outDigest.update(buf.flip())
            // A seek near the end decrypts only that chunk.
            ch.position(size - 10)
            val tail = ByteBuffer.allocate(10)
            ch.read(tail)
            assertContentEquals(PatternStream.bytesAt(size - 10, 10), tail.array())
        }
        assertContentEquals(inDigest.digest(), outDigest.digest())
    }

    /** Writes [wholeChunks] sealed chunks of [plain], then a torn first [tornBytes] of the next one, as a crash would leave it. */
    private fun writeTornPart(target: Path, key: javax.crypto.SecretKey, plain: ByteArray, wholeChunks: Int, tornBytes: Int) {
        ok(EncryptedFileWriter.create(target, key, cs)).use { w ->
            w.write(plain, 0, minOf(plain.size, (wholeChunks + 1) * cs + 1)) // seals wholeChunks + 1
            w.flush()
        }
        val part = EncryptedFileWriter.partPathFor(target)
        FileChannel.open(part, StandardOpenOption.WRITE).use {
            it.truncate(ChunkedAesGcm.HEADER_SIZE + wholeChunks.toLong() * sealed + tornBytes)
        }
    }

    private fun flipByte(path: Path, at: Long) {
        FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
            val b = ByteBuffer.allocate(1)
            ch.read(b, at)
            b.put(0, (b.get(0).toInt() xor 0x01).toByte())
            b.rewind()
            ch.write(b, at)
        }
    }

    private fun contains(hay: ByteArray, needle: ByteArray): Boolean {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    /** A deterministic stream of [size] bytes made on the fly (never held whole), digested as read. */
    private class PatternStream(private val size: Long, private val digest: MessageDigest) : InputStream() {
        private var pos = 0L
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= size) return -1
            val n = minOf(len.toLong(), size - pos).toInt()
            for (i in 0 until n) b[off + i] = byteAt(pos + i)
            digest.update(b, off, n)
            pos += n
            return n
        }

        companion object {
            fun byteAt(p: Long): Byte = ((p * 31 + (p ushr 12)) and 0xFF).toByte()
            fun bytesAt(p: Long, n: Int) = ByteArray(n) { byteAt(p + it) }
        }
    }
}
