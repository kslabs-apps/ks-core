package com.ks.utility.file.crypto

import com.ks.utility.file.CryptoErrorReason
import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileResult
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Writes a download into a `KSENC1` file as it arrives, so it can be resumed after a crash or a
 * lost connection and is only visible at its final name once complete (see `specs/encrypted-store.md`).
 *
 * - Bytes go to a sibling `<target>.part` file, sealed one whole chunk at a time; nothing
 *   decrypted is ever written to disk. Up to one chunk of plaintext is held in memory.
 * - [finish] seals the last chunk, writes the real header, flushes to the device and moves the
 *   part file onto the target atomically.
 * - [resume] reopens a part file: every whole chunk on disk is kept, so the download continues at
 *   [resumeOffset] (a multiple of the chunk size, for an HTTP `Range` request). The last whole
 *   chunk is decrypted first, which checks the key.
 * - **No nonce reuse:** a chunk index is never sealed twice with different bytes. The only index
 *   sealed again after a resume is the one whose partial ciphertext was left on disk; the new
 *   ciphertext must start with exactly those bytes (same plaintext, so the same ciphertext), or
 *   [write]/[finish] fail with [CryptoErrorReason.RESUME_MISMATCH] before anything is written.
 *   Then [discard] the part and start again with [create] and a fresh key.
 *
 * Not thread-safe: one writer per download. [close] without [finish] keeps the part file. Call
 * [flush] now and then (for example every few MB, and when pausing): after a power cut, chunks the
 * OS had not yet written can be lost even when later ones were kept, and such a file fails its
 * check ([ChunkedAesGcm.verify]) instead of playing wrong bytes.
 */
class EncryptedFileWriter private constructor(
    /** The final file name, created by [finish]. */
    val target: Path,
    /** The part file written until [finish]. */
    val partPath: Path,
    private val channel: FileChannel,
    private val key: SecretKey,
    private val header: EncryptedHeader,
    private var chunkIndex: Long,
    /** Ciphertext of chunk [chunkIndex] left on disk by an interrupted run (compared, never trusted). */
    private var tornTail: ByteArray?,
) : AutoCloseable {
    private val chunkSize = header.chunkSize
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val buffer = ByteArray(chunkSize)
    private var buffered = 0
    private var open = true

    /** Plaintext offset the download continues from: whole chunks already on disk. */
    val resumeOffset: Long = chunkIndex * chunkSize

    /** Plaintext bytes taken so far, including [resumeOffset]. */
    val bytesWritten: Long get() = chunkIndex * chunkSize + buffered

    /** Adds [len] bytes of [bytes] from [off]. Throws [ChunkCryptoException] on [CryptoErrorReason.RESUME_MISMATCH]. */
    fun write(bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off) {
        ensureOpen()
        require(off >= 0 && len >= 0 && off + len <= bytes.size) { "Invalid range off=$off len=$len size=${bytes.size}" }
        var from = off
        var left = len
        while (left > 0) {
            if (buffered == chunkSize) {
                // More data follows, so the full buffer is not the last chunk.
                sealBuffer(isFinal = false)
            }
            val n = minOf(left, chunkSize - buffered)
            System.arraycopy(bytes, from, buffer, buffered, n)
            buffered += n
            from += n
            left -= n
        }
    }

    /** Copies all of [input] (the download stream) and returns the bytes copied. */
    fun write(input: InputStream): Long {
        val tmp = ByteArray(minOf(chunkSize, 64 * 1024))
        var total = 0L
        try {
            while (true) {
                val n = input.read(tmp)
                if (n < 0) break
                write(tmp, 0, n)
                total += n
            }
        } finally {
            tmp.fill(0)
        }
        return total
    }

    /**
     * Forces the sealed chunks to the storage device, so a crash after this loses at most the
     * plaintext still in memory (less than one chunk). Call it when pausing a download.
     */
    fun flush() {
        ensureOpen()
        channel.force(false)
    }

    /** Seals the last chunk, writes the header and moves the part file to [target] atomically. */
    fun finish(): FileResult<EncryptedFileInfo> {
        if (!open) return FileResult.Failure(FileEngineError.IoError("Writer is closed", target))
        return try {
            if (buffered == 0 && chunkIndex > 0L) {
                // Every chunk on disk was sealed as "not last": only a resumed download whose source
                // got shorter (or ended exactly where the part did) can reach this.
                throw ChunkCryptoException(
                    FileEngineError.CryptoError(
                        CryptoErrorReason.RESUME_MISMATCH,
                        "The download ended at a chunk already sealed as not last; discard and start again",
                    ),
                )
            }
            sealBuffer(isFinal = true)
            val plaintextSize = (chunkIndex - 1L) * chunkSize + lastChunkLength
            val encryptedSize = ChunkedAesGcm.HEADER_SIZE.toLong() +
                (chunkIndex - 1L) * (chunkSize + ChunkedAesGcm.TAG_SIZE_BYTES) +
                lastChunkLength + ChunkedAesGcm.TAG_SIZE_BYTES
            channel.truncate(encryptedSize)
            writeAt(ChunkedAesGcm.encodeHeader(header.copy(plaintextSize = plaintextSize)), 0L)
            channel.force(true)
            closeQuietly()
            moveAtomically(partPath, target)
            FileResult.Success(
                EncryptedFileInfo(
                    outputPath = target,
                    plaintextSize = plaintextSize,
                    encryptedSize = encryptedSize,
                    chunkSize = chunkSize,
                    chunkCount = chunkIndex,
                    fileId = header.fileId.copyOf(),
                ),
            )
        } catch (e: ChunkCryptoException) {
            closeQuietly()
            FileResult.Failure(e.error)
        } catch (e: IOException) {
            closeQuietly()
            FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed finishing encrypted file", target))
        }
    }

    /** Stops writing; the part file stays for [resume]. Plaintext still in memory is wiped and lost. */
    override fun close() {
        closeQuietly()
    }

    private var lastChunkLength = 0

    private fun sealBuffer(isFinal: Boolean) {
        val len = buffered
        val sealed = try {
            val aad = ChunkedAesGcm.buildChunkAad(
                header.version, chunkSize, header.flags, header.fileId, header.baseNonce, chunkIndex, isFinal, len,
            )
            cipher.init(
                Cipher.ENCRYPT_MODE,
                key,
                GCMParameterSpec(ChunkedAesGcm.TAG_SIZE_BYTES * 8, ChunkedAesGcm.deriveChunkNonce(header.baseNonce, chunkIndex)),
            )
            cipher.updateAAD(aad)
            cipher.doFinal(buffer, 0, len)
        } catch (e: GeneralSecurityException) {
            throw ChunkCryptoException(
                FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, e.message ?: "AES-GCM encryption failure"),
                e,
            )
        }
        val tail = tornTail
        if (tail != null) {
            // The only chunk index ever sealed twice: allowed only when it gives the same bytes.
            val same = tail.size <= sealed.size &&
                MessageDigest.isEqual(tail, sealed.copyOf(tail.size))
            if (!same) {
                sealed.fill(0)
                closeQuietly() // the writer is unusable from here: discard and start again
                throw ChunkCryptoException(
                    FileEngineError.CryptoError(
                        CryptoErrorReason.RESUME_MISMATCH,
                        "Chunk $chunkIndex differs from the partial chunk on disk: the source changed; discard and start again",
                    ),
                )
            }
            tornTail = null
        }
        writeAt(sealed, chunkOffset(chunkIndex))
        buffer.fill(0, 0, len)
        buffered = 0
        lastChunkLength = len
        chunkIndex++
    }

    private fun writeAt(bytes: ByteArray, position: Long) {
        val buf = ByteBuffer.wrap(bytes)
        var pos = position
        while (buf.hasRemaining()) {
            pos += channel.write(buf, pos)
        }
    }

    private fun chunkOffset(index: Long): Long =
        ChunkedAesGcm.HEADER_SIZE.toLong() + index * (chunkSize + ChunkedAesGcm.TAG_SIZE_BYTES)

    private fun ensureOpen() {
        if (!open) throw IOException("Writer is closed")
    }

    private fun closeQuietly() {
        if (!open) return
        open = false
        buffer.fill(0)
        buffered = 0
        tornTail = null
        runCatching { channel.close() }
    }

    companion object {
        private val RANDOM = SecureRandom()

        /** The part file used while [target] is being written. */
        fun partPathFor(target: Path): Path = target.resolveSibling(target.fileName.toString() + ".part")

        /**
         * Starts a new encrypted download into [target] with [key] (a fresh per-file key from
         * [ChunkedAesGcm.generateKey]); an old part file for [target] is replaced.
         */
        fun create(
            target: Path,
            key: SecretKey,
            chunkSize: Int = ChunkedAesGcm.DEFAULT_CHUNK_SIZE,
        ): FileResult<EncryptedFileWriter> {
            checkKey(key)?.let { return FileResult.Failure(it) }
            if (chunkSize !in ChunkedAesGcm.MIN_CHUNK_SIZE..ChunkedAesGcm.MAX_CHUNK_SIZE) {
                return FileResult.Failure(
                    FileEngineError.CryptoError(
                        CryptoErrorReason.INVALID_HEADER,
                        "chunkSize $chunkSize must be in ${ChunkedAesGcm.MIN_CHUNK_SIZE}..${ChunkedAesGcm.MAX_CHUNK_SIZE}",
                    ),
                )
            }
            val part = partPathFor(target)
            return try {
                part.toAbsolutePath().parent?.let { Files.createDirectories(it) }
                val header = EncryptedHeader(
                    version = ChunkedAesGcm.VERSION,
                    chunkSize = chunkSize,
                    flags = 0,
                    plaintextSize = 0L,
                    fileId = ByteArray(ChunkedAesGcm.FILE_ID_BYTES).also(RANDOM::nextBytes),
                    baseNonce = ByteArray(ChunkedAesGcm.NONCE_SIZE_BYTES).also(RANDOM::nextBytes),
                )
                val channel = FileChannel.open(
                    part,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                )
                val writer = EncryptedFileWriter(target, part, channel, key, header, chunkIndex = 0L, tornTail = null)
                try {
                    writer.writeAt(ChunkedAesGcm.encodeHeader(header), 0L)
                } catch (e: IOException) {
                    writer.close()
                    throw e
                }
                FileResult.Success(writer)
            } catch (e: IOException) {
                FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed creating part file", part))
            }
        }

        /**
         * Reopens the part file of [target] written with [key]. Fails with
         * [CryptoErrorReason.WRONG_KEY_OR_TAMPERED] when the last whole chunk does not decrypt
         * (wrong key, tampering, or a chunk sealed as last before a crash), and with
         * [CryptoErrorReason.INVALID_HEADER]/[CryptoErrorReason.TRUNCATED] when there is no usable
         * header: [discard] and [create] again in those cases.
         */
        fun resume(target: Path, key: SecretKey): FileResult<EncryptedFileWriter> {
            checkKey(key)?.let { return FileResult.Failure(it) }
            val part = partPathFor(target)
            if (!Files.isRegularFile(part)) {
                return FileResult.Failure(FileEngineError.IoError("No part file to resume", part))
            }
            var channel: FileChannel? = null
            return try {
                channel = FileChannel.open(part, StandardOpenOption.READ, StandardOpenOption.WRITE)
                val size = channel.size()
                if (size < ChunkedAesGcm.HEADER_SIZE) {
                    channel.close()
                    return FileResult.Failure(
                        FileEngineError.CryptoError(CryptoErrorReason.TRUNCATED, "Part file has no complete header"),
                    )
                }
                val headerBytes = readAt(channel, 0L, ChunkedAesGcm.HEADER_SIZE)
                val header = when (val parsed = ChunkedAesGcm.decodeHeaderFields(headerBytes)) {
                    is FileResult.Failure -> {
                        channel.close()
                        return parsed
                    }
                    is FileResult.Success -> parsed.value
                }
                if (header.plaintextSize != 0L) {
                    channel.close()
                    return FileResult.Failure(
                        FileEngineError.CryptoError(CryptoErrorReason.INVALID_HEADER, "Part file already has a final header"),
                    )
                }
                val sealedLen = header.chunkSize.toLong() + ChunkedAesGcm.TAG_SIZE_BYTES
                val body = size - ChunkedAesGcm.HEADER_SIZE
                val whole = body / sealedLen
                val tailLen = (body % sealedLen).toInt()
                if (whole > 0L) {
                    verifyChunk(channel, header, key, whole - 1L)
                }
                val tail = if (tailLen > 0) {
                    readAt(channel, ChunkedAesGcm.HEADER_SIZE + whole * sealedLen, tailLen)
                } else {
                    null
                }
                FileResult.Success(EncryptedFileWriter(target, part, channel, key, header, whole, tail))
            } catch (e: ChunkCryptoException) {
                runCatching { channel?.close() }
                FileResult.Failure(e.error)
            } catch (e: IOException) {
                runCatching { channel?.close() }
                FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed resuming part file", part))
            }
        }

        /** Deletes the part file of [target], if any. */
        fun discard(target: Path): Boolean = Files.deleteIfExists(partPathFor(target))

        private fun verifyChunk(channel: FileChannel, header: EncryptedHeader, key: SecretKey, index: Long) {
            val sealedLen = header.chunkSize + ChunkedAesGcm.TAG_SIZE_BYTES
            val sealed = readAt(channel, ChunkedAesGcm.HEADER_SIZE + index * sealedLen, sealedLen)
            val aad = ChunkedAesGcm.buildChunkAad(
                header.version, header.chunkSize, header.flags, header.fileId, header.baseNonce, index,
                isFinal = false, chunkPlaintextLen = header.chunkSize,
            )
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    GCMParameterSpec(ChunkedAesGcm.TAG_SIZE_BYTES * 8, ChunkedAesGcm.deriveChunkNonce(header.baseNonce, index)),
                )
                cipher.updateAAD(aad)
                cipher.doFinal(sealed).fill(0)
            } catch (e: AEADBadTagException) {
                throw ChunkCryptoException(
                    FileEngineError.CryptoError(
                        CryptoErrorReason.WRONG_KEY_OR_TAMPERED,
                        "Chunk $index of the part file does not decrypt with this key",
                    ),
                    e,
                )
            } catch (e: GeneralSecurityException) {
                throw ChunkCryptoException(
                    FileEngineError.CryptoError(CryptoErrorReason.WRONG_KEY_OR_TAMPERED, e.message ?: "Decryption failed"),
                    e,
                )
            }
        }

        private fun readAt(channel: FileChannel, position: Long, length: Int): ByteArray {
            val buf = ByteBuffer.allocate(length)
            var pos = position
            while (buf.hasRemaining()) {
                val n = channel.read(buf, pos)
                if (n < 0) throw IOException("Unexpected end of part file")
                pos += n
            }
            return buf.array()
        }

        private fun checkKey(key: SecretKey): FileEngineError.CryptoError? {
            val enc = key.encoded ?: return null
            val ok = enc.size == ChunkedAesGcm.KEY_SIZE_BYTES
            enc.fill(0)
            return if (ok) null else FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, "AES-256 requires a 32-byte key")
        }

        private fun moveAtomically(source: Path, target: Path) {
            try {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
