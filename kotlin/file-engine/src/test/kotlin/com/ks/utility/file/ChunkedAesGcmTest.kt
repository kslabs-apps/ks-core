package com.ks.utility.file

import com.ks.utility.file.crypto.ChunkedAesGcm
import com.ks.utility.file.crypto.EncryptedFileInfo
import com.ks.utility.file.crypto.KeyWrapper
import com.ks.utility.file.doc.DocumentResult
import com.ks.utility.file.doc.MarkdownDocument
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ChunkedAesGcmTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun roundTripsEmptyBoundaryAndMultiChunkWithRandomAccessSeeks() {
        val key = ChunkedAesGcm.generateKey()

        // 1. Empty file (0 bytes)
        val emptyPath = tempDir.resolve("empty.ksenc")
        val emptyInfo = assertIs<FileResult.Success<EncryptedFileInfo>>(
            ChunkedAesGcm.encrypt(ByteArray(0).inputStream(), emptyPath, key, chunkSize = 4096),
        ).value
        assertEquals(0L, emptyInfo.plaintextSize)
        assertEquals(1L, emptyInfo.chunkCount)
        val emptyRead = assertIs<FileResult.Success<ByteArray>>(ChunkedAesGcm.readRange(emptyPath, key, 0L, 64)).value
        assertEquals(0, emptyRead.size)

        // 2. Exact multiple of chunk size (2 * 4096 = 8192 bytes)
        val exactPlain = Random(1).nextBytes(8192)
        val exactEnc = ChunkedAesGcm.encryptBytes(exactPlain, key, chunkSize = 4096)
        val exactDec = Files.newByteChannel(tempDir.resolve("exact.ksenc").also { Files.write(it, exactEnc) }, StandardOpenOption.READ).use {
            assertIs<FileResult.Success<ByteArray>>(ChunkedAesGcm.decryptToBytes(it, key)).value
        }
        assertContentEquals(exactPlain, exactDec)

        // 3. Multi-chunk random-access seeks across chunk boundaries
        val plain = Random(42).nextBytes(175_123) // > 42 chunks at 4096 bytes
        val encPath = tempDir.resolve("multi.ksenc")
        val info = assertIs<FileResult.Success<EncryptedFileInfo>>(
            ChunkedAesGcm.encrypt(plain.inputStream(), encPath, key, chunkSize = 4096),
        ).value
        assertEquals(plain.size.toLong(), info.plaintextSize)
        assertEquals(43L, info.chunkCount)

        // Read straddling chunk boundaries: [4090..12300)
        val slice1 = assertIs<FileResult.Success<ByteArray>>(ChunkedAesGcm.readRange(encPath, key, 4090L, 8210)).value
        assertContentEquals(plain.copyOfRange(4090, 12300), slice1)

        // Seek backwards & read tail
        val tailOffset = plain.size.toLong() - 513L
        val tail = assertIs<FileResult.Success<ByteArray>>(ChunkedAesGcm.readRange(encPath, key, tailOffset, 1000)).value
        assertContentEquals(plain.copyOfRange(tailOffset.toInt(), plain.size), tail)

        // Verify SeekableByteChannel only reads the backing bytes for the requested chunk (not the whole file!)
        val rawBytes = Files.readAllBytes(encPath)
        val counting = CountingChannel(rawBytes)
        val ch = assertIs<FileResult.Success<SeekableByteChannel>>(
            ChunkedAesGcm.openDecryptedChannel(counting, key),
        ).value
        ch.use {
            val readAfterHeader = counting.bytesRead
            val buf = ByteBuffer.allocate(100)
            it.position(10 * 4096L + 50L) // strictly inside chunk 10
            val n = it.read(buf)
            assertEquals(100, n)
            assertContentEquals(plain.copyOfRange(10 * 4096 + 50, 10 * 4096 + 150), buf.array())
            val deltaBytes = counting.bytesRead - readAfterHeader
            assertEquals((4096 + ChunkedAesGcm.TAG_SIZE_BYTES).toLong(), deltaBytes)
        }
    }

    @Test
    fun rejectsWrongKeyTamperingReorderCrossFileSwapAndTruncation() {
        val keyA = ChunkedAesGcm.generateKey()
        val keyB = ChunkedAesGcm.generateKey()
        val chunkSize = 4096
        val plainA = Random(7).nextBytes(chunkSize * 3 + 100) // 4 chunks
        val plainB = Random(8).nextBytes(chunkSize * 3 + 100)
        val encA = ChunkedAesGcm.encryptBytes(plainA, keyA, chunkSize)
        val encB = ChunkedAesGcm.encryptBytes(plainB, keyA, chunkSize)

        // 1. Wrong key rejected
        val wrongKeyPath = tempDir.resolve("a.ksenc").also { Files.write(it, encA) }
        val wrongKeyRes = assertIs<FileResult.Failure>(ChunkedAesGcm.readRange(wrongKeyPath, keyB, 0L, 64))
        assertEquals(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, assertIs<FileEngineError.CryptoError>(wrongKeyRes.error).reason)

        // 2. Chunk reorder/swap within same file (swap chunk 0 and chunk 1)
        val swapped = encA.copyOf()
        val stride = chunkSize + ChunkedAesGcm.TAG_SIZE_BYTES
        val c0Start = ChunkedAesGcm.HEADER_SIZE
        val c1Start = c0Start + stride
        val c0 = swapped.copyOfRange(c0Start, c0Start + stride)
        System.arraycopy(swapped, c1Start, swapped, c0Start, stride)
        System.arraycopy(c0, 0, swapped, c1Start, stride)
        val swappedPath = tempDir.resolve("swapped.ksenc").also { Files.write(it, swapped) }
        val swapRes = assertIs<FileResult.Failure>(ChunkedAesGcm.readRange(swappedPath, keyA, 0L, 128))
        assertEquals(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, assertIs<FileEngineError.CryptoError>(swapRes.error).reason)

        // 3. Cross-file chunk splice (same key!)
        val spliced = encA.copyOf()
        System.arraycopy(encB, c0Start, spliced, c0Start, stride)
        val splicedPath = tempDir.resolve("spliced.ksenc").also { Files.write(it, spliced) }
        val spliceRes = assertIs<FileResult.Failure>(ChunkedAesGcm.readRange(splicedPath, keyA, 0L, 128))
        assertEquals(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, assertIs<FileEngineError.CryptoError>(spliceRes.error).reason)

        // 4. Truncation (drop last chunk)
        val truncatedRaw = encA.copyOf(encA.size - 200)
        val truncPath = tempDir.resolve("trunc.ksenc").also { Files.write(it, truncatedRaw) }
        val truncRes = assertIs<FileResult.Failure>(ChunkedAesGcm.readRange(truncPath, keyA, 0L, 64))
        assertEquals(CryptoErrorReason.TRUNCATED, assertIs<FileEngineError.CryptoError>(truncRes.error).reason)

        // 5. Sneaky truncation: drop chunk 3 AND patch header.plaintextSize down to 3 * chunkSize!
        val sneakyTrunc = encA.copyOf(ChunkedAesGcm.HEADER_SIZE + stride * 3)
        ByteBuffer.wrap(sneakyTrunc).putLong(16, (chunkSize * 3).toLong())
        val sneakyPath = tempDir.resolve("sneaky.ksenc").also { Files.write(it, sneakyTrunc) }
        // Chunk 2 was encrypted with isFinal=false, so reading it as final must fail authentication!
        val sneakyRes = assertIs<FileResult.Failure>(
            ChunkedAesGcm.readRange(sneakyPath, keyA, (chunkSize * 2).toLong(), 64),
        )
        assertEquals(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, assertIs<FileEngineError.CryptoError>(sneakyRes.error).reason)

        // 6. Header tamper (flip reserved byte or plaintextSize within last chunk)
        val headerTamper = encA.copyOf()
        ByteBuffer.wrap(headerTamper).putLong(16, plainA.size.toLong() - 1L)
        val truncTailCheck = headerTamper.copyOf(headerTamper.size - 1)
        val hdrTamperPath = tempDir.resolve("hdrtamper.ksenc").also { Files.write(it, truncTailCheck) }
        val hdrRes = assertIs<FileResult.Failure>(
            ChunkedAesGcm.readRange(hdrTamperPath, keyA, (chunkSize * 3).toLong(), 10),
        )
        assertEquals(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, assertIs<FileEngineError.CryptoError>(hdrRes.error).reason)
    }

    @Test
    fun wrapsKeysAndReadsEncryptedMarkdownInMemoryWithoutDiskPlaintext() {
        val xorMask = 0x5A.toByte()
        val wrapper = object : KeyWrapper {
            override fun wrap(dataKey: ByteArray): ByteArray = dataKey.map { (it.toInt() xor xorMask.toInt()).toByte() }.toByteArray()
            override fun unwrap(wrappedKey: ByteArray): ByteArray = wrappedKey.map { (it.toInt() xor xorMask.toInt()).toByte() }.toByteArray()
        }

        val originalKey = ChunkedAesGcm.generateKey()
        val wrapped = assertIs<FileResult.Success<ByteArray>>(ChunkedAesGcm.wrapKey(originalKey, wrapper)).value
        val unwrapped = assertIs<FileResult.Success<javax.crypto.SecretKey>>(ChunkedAesGcm.unwrapKey(wrapped, wrapper)).value
        assertContentEquals(originalKey.encoded, unwrapped.encoded)

        val mdPath = tempDir.resolve("secret.ksenc")
        val mdContent = "# Offline Secret\n\nEncrypted **in memory** only."
        ChunkedAesGcm.encrypt(mdContent.toByteArray().inputStream(), mdPath, originalKey)

        val docRes = assertIs<DocumentResult.Success<MarkdownDocument>>(
            FileEngine.readEncryptedDocument(mdPath, unwrapped, fileNameHint = "secret.md"),
        )
        assertEquals("Offline Secret", docRes.document.title)
        assertTrue("in memory" in FileEngine.extractSearchableText(docRes.document))
    }

    private class CountingChannel(private val bytes: ByteArray) : SeekableByteChannel {
        private var pos = 0L
        private var open = true
        var bytesRead = 0L
            private set

        override fun isOpen(): Boolean = open
        override fun close() { open = false }
        override fun position(): Long = pos
        override fun position(newPosition: Long): SeekableByteChannel { pos = newPosition; return this }
        override fun size(): Long = bytes.size.toLong()
        override fun read(dst: ByteBuffer): Int {
            if (pos >= bytes.size) return -1
            val n = minOf(dst.remaining(), (bytes.size - pos).toInt())
            dst.put(bytes, pos.toInt(), n)
            pos += n
            bytesRead += n
            return n
        }
        override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
        override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()
    }
}
