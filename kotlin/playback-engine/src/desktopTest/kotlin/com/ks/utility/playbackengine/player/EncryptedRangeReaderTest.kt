package com.ks.utility.playbackengine.player

import com.ks.utility.file.FileResult
import com.ks.utility.file.crypto.ChunkedAesGcm
import com.ks.utility.file.crypto.DeviceMasterKey
import com.ks.utility.file.crypto.EncryptedFileWriter
import com.ks.utility.file.crypto.MasterKeyWrapper
import com.ks.utility.file.crypto.OsSecretStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKey
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The logic of the Media3 `SeekableEncryptedDataSource` ([EncryptedRangeReader]) over real
 * `KSENC1` files: a device key from a (fake, in-memory) OS secure store, a wrapped file key, a
 * file written by [EncryptedFileWriter], and the same path an app takes to play it
 * (unwrap, [ChunkedAesGcm.openDecryptedChannel], [channelDataSourceFactory]).
 */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
class EncryptedRangeReaderTest {
    private val dir: Path = Files.createTempDirectory("ks-range-reader")

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    /** An in-memory stand-in for the Keychain or DPAPI: the reference is a random name. */
    private class FakeSecretStore : OsSecretStore {
        val values = HashMap<String, ByteArray>()
        override fun protect(value: ByteArray): String = UUID.randomUUID().toString().also { values[it] = value.copyOf() }
        override fun reveal(reference: String): ByteArray = values[reference]?.copyOf() ?: throw IOException("no such secret")
        override fun forget(reference: String) {
            values.remove(reference)
        }
    }

    private class Stored(val path: Path, val plaintext: ByteArray, val wrappedKey: ByteArray, val wrapper: MasterKeyWrapper)

    private val store = FakeSecretStore()
    private val context = "test-app/profile-1".toByteArray()

    private fun deviceWrapper(): MasterKeyWrapper =
        MasterKeyWrapper(DeviceMasterKey.loadOrCreate(store, dir.resolve("device-key.ref")), context)

    private fun plaintext(size: Int): ByteArray {
        val marker = "KS-PLAINTEXT-MARKER".toByteArray()
        return ByteArray(size) { i -> if (i % 4096 < marker.size) marker[i % 4096] else ((i * 131 + 17) xor (i ushr 7)).toByte() }
    }

    private fun writeFile(name: String, size: Int, chunkSize: Int): Stored {
        val wrapper = deviceWrapper()
        val fileKey = ChunkedAesGcm.generateKey()
        val wrapped = (ChunkedAesGcm.wrapKey(fileKey, wrapper) as FileResult.Success).value
        val data = plaintext(size)
        val target = dir.resolve(name)
        val writer = (EncryptedFileWriter.create(target, fileKey, chunkSize) as FileResult.Success).value
        // Odd-sized writes, as a download arrives.
        var at = 0
        var step = 777
        while (at < data.size) {
            val n = minOf(step, data.size - at)
            writer.write(data, at, n)
            at += n
            step = step * 3 % 5003 + 1
        }
        assertTrue(writer.finish() is FileResult.Success)
        return Stored(target, data, wrapped, wrapper)
    }

    private fun unwrap(stored: Stored, wrapper: MasterKeyWrapper = stored.wrapper): SecretKey =
        (ChunkedAesGcm.unwrapKey(stored.wrappedKey, wrapper) as FileResult.Success).value

    private fun readerFor(path: Path, key: SecretKey) = EncryptedRangeReader(
        channelDataSourceFactory {
            when (val opened = ChunkedAesGcm.openDecryptedChannel(path, key)) {
                is FileResult.Success -> opened.value
                is FileResult.Failure -> throw IOException(opened.error.toString())
            }
        },
    )

    /** Reads everything the reader gives, in reads of [step] bytes, until the end. */
    private fun EncryptedRangeReader.drain(step: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(step + 5)
        while (true) {
            val n = read(buf, 5, step)
            if (n == EncryptedRangeReader.END_OF_INPUT) break
            assertTrue(n > 0, "a read of $step bytes returned $n")
            out.write(buf, 5, n)
        }
        return out.toByteArray()
    }

    private val chunk = 4096
    private val size = chunk * 5 + 1234

    @Test
    fun readsFromEveryKindOfStartAndAcrossChunks() {
        val stored = writeFile("movie.ksenc", size, chunk)
        val key = unwrap(stored)
        val starts = listOf(0L, 100L, chunk - 1L, chunk.toLong(), chunk + 1L, 3L * chunk + 50, size - 1L)
        for (start in starts) {
            for (step in listOf(1000, chunk + 7, 3 * chunk)) {
                val reader = readerFor(stored.path, key)
                assertEquals(size - start, reader.open(start), "start $start")
                assertContentEquals(stored.plaintext.copyOfRange(start.toInt(), size), reader.drain(step), "start $start step $step")
                assertEquals(0L, reader.remaining)
                assertEquals(EncryptedRangeReader.END_OF_INPUT, reader.read(ByteArray(8), 0, 8))
                assertTrue(reader.close())
            }
        }
    }

    @Test
    fun explicitLengthAcrossAChunkBoundaryStopsThere() {
        val stored = writeFile("clip.ksenc", size, chunk)
        val reader = readerFor(stored.path, unwrap(stored))
        val start = 2L * chunk - 300
        assertEquals(1000L, reader.open(start, 1000L))
        // A read asking for more than is left is clamped to what is left.
        val buf = ByteArray(4000)
        var got = 0
        while (true) {
            val n = reader.read(buf, got, buf.size - got)
            if (n == EncryptedRangeReader.END_OF_INPUT) break
            got += n
        }
        assertEquals(1000, got)
        assertContentEquals(stored.plaintext.copyOfRange(start.toInt(), start.toInt() + 1000), buf.copyOf(1000))
        assertTrue(reader.close())
    }

    @Test
    fun startAtTheEndGivesNothingAndPastItIsRefused() {
        val stored = writeFile("end.ksenc", size, chunk)
        val key = unwrap(stored)
        val atEnd = readerFor(stored.path, key)
        assertEquals(0L, atEnd.open(size.toLong()))
        assertEquals(EncryptedRangeReader.END_OF_INPUT, atEnd.read(ByteArray(16), 0, 16))
        assertEquals(0, atEnd.read(ByteArray(16), 0, 0))
        assertTrue(atEnd.close())

        for (bad in listOf(size + 1L, -1L)) {
            val reader = readerFor(stored.path, key)
            assertFailsWith<EncryptedRangeReader.PositionOutOfRangeException> { reader.open(bad) }
            assertFalse(reader.isOpen)
            assertEquals(EncryptedRangeReader.END_OF_INPUT, reader.read(ByteArray(4), 0, 4))
            assertFalse(reader.close(), "a refused open reports no transfer end")
        }
    }

    @Test
    fun aWrongKeyIsAnIoErrorAtTheFirstRead() {
        val stored = writeFile("wrong.ksenc", size, chunk)
        val reader = readerFor(stored.path, ChunkedAesGcm.generateKey())
        // The channel may check the key when it opens or at the first chunk it decrypts.
        assertFailsWith<IOException> {
            reader.open(0L)
            reader.read(ByteArray(64), 0, 64)
        }
        reader.close()
        assertFalse(reader.isOpen)
    }

    @Test
    fun aWrongDeviceKeyCannotUnwrapTheFileKey() {
        val stored = writeFile("other-device.ksenc", size, chunk)
        val otherDevice = MasterKeyWrapper(ChunkedAesGcm.generateKey(), context)
        assertTrue(ChunkedAesGcm.unwrapKey(stored.wrappedKey, otherDevice) is FileResult.Failure)
        // The same device key from the store unwraps it again.
        assertContentEquals(unwrap(stored).encoded, unwrap(stored, deviceWrapper()).encoded)
    }

    @Test
    fun aTamperedChunkIsAnIoErrorWhileEarlierChunksStillRead() {
        val stored = writeFile("tampered.ksenc", size, chunk)
        val bytes = stored.path.readBytes()
        // Flip a byte inside the third chunk's ciphertext (64-byte header, 16-byte tag per chunk).
        val third = 64 + 2 * (chunk + 16) + 10
        bytes[third] = (bytes[third].toInt() xor 0x40).toByte()
        Files.write(stored.path, bytes)
        val key = unwrap(stored)

        val early = readerFor(stored.path, key)
        early.open(0L, 2L * chunk)
        assertContentEquals(stored.plaintext.copyOf(2 * chunk), early.drain(chunk))
        assertTrue(early.close())

        val late = readerFor(stored.path, key)
        late.open(2L * chunk + 5)
        assertFailsWith<IOException> { late.read(ByteArray(64), 0, 64) }
        assertTrue(late.close())
    }

    @Test
    fun closeIsIdempotentAndReadsAfterCloseEnd() {
        val stored = writeFile("close.ksenc", size, chunk)
        val reader = readerFor(stored.path, unwrap(stored))
        assertFalse(reader.close(), "never opened")
        reader.open(10L)
        assertTrue(reader.isOpen)
        assertTrue(reader.close())
        assertFalse(reader.isOpen)
        assertFalse(reader.close())
        assertEquals(EncryptedRangeReader.END_OF_INPUT, reader.read(ByteArray(8), 0, 8))
        // The same reader opens again, as Media3 reuses a data source after a seek.
        assertEquals(size - 5L, reader.open(5L))
        assertContentEquals(stored.plaintext.copyOfRange(5, size), reader.drain(chunk))
        assertTrue(reader.close())
    }

    @Test
    fun noPlaintextOrKeyOnDisk() {
        val stored = writeFile("disk.ksenc", size, chunk)
        val marker = "KS-PLAINTEXT-MARKER".toByteArray()
        val reader = readerFor(stored.path, unwrap(stored))
        reader.open(0L)
        reader.drain(chunk)
        Files.walk(dir).use { paths ->
            paths.filter(Files::isRegularFile).forEach { file ->
                val bytes = file.readBytes()
                assertFalse(bytes.containsSlice(marker), "plaintext marker in $file")
                for (secret in store.values.values) {
                    assertFalse(bytes.containsSlice(secret), "device key in $file")
                    assertFalse(String(bytes).contains(Base64.getEncoder().encodeToString(secret)), "device key in $file")
                }
            }
        }
        reader.close()
    }

    @Test
    fun firstOpenAndReadOf64KiBIsFast() {
        // Default chunk size, a 4 MiB + odd file: unwrap the file key, open and read the first 64 KiB.
        val stored = writeFile("timed.ksenc", 4 * 1024 * 1024 + 4321, ChunkedAesGcm.DEFAULT_CHUNK_SIZE)
        val buf = ByteArray(64 * 1024)
        val started = System.nanoTime()
        val reader = readerFor(stored.path, unwrap(stored))
        reader.open(0L)
        var got = 0
        while (got < buf.size) {
            val n = reader.read(buf, got, buf.size - got)
            assertTrue(n > 0)
            got += n
        }
        val micros = (System.nanoTime() - started) / 1_000
        reader.close()
        assertContentEquals(stored.plaintext.copyOf(buf.size), buf)
        println("EncryptedRangeReader first open + 64 KiB read: ${micros / 1000.0} ms")
        assertTrue(micros < 200_000, "first open + 64 KiB read took ${micros / 1000.0} ms")
    }

    private fun ByteArray.containsSlice(needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > size) return false
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }
}
