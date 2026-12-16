package com.ks.utility.file.crypto

import com.ks.utility.file.CryptoErrorReason
import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileResult
import com.ks.utility.file.doc.DocumentReadOptions
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Host OS secure key wrapping abstraction (implemented by Android Keystore, macOS Keychain,
 * or Windows DPAPI in host applications to wrap/unwrap per-file AES-256 keys).
 */
interface KeyWrapper {
    fun wrap(dataKey: ByteArray): ByteArray
    fun unwrap(wrappedKey: ByteArray): ByteArray
}

/** Parsed header of a `KSENC1` chunked AES-256-GCM encrypted file. */
data class EncryptedHeader(
    val version: Int,
    val chunkSize: Int,
    val flags: Int,
    val plaintextSize: Long,
    val fileId: ByteArray,
    val baseNonce: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedHeader) return false
        return version == other.version &&
            chunkSize == other.chunkSize &&
            flags == other.flags &&
            plaintextSize == other.plaintextSize &&
            fileId.contentEquals(other.fileId) &&
            baseNonce.contentEquals(other.baseNonce)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + chunkSize
        result = 31 * result + flags
        result = 31 * result + plaintextSize.hashCode()
        result = 31 * result + fileId.contentHashCode()
        result = 31 * result + baseNonce.contentHashCode()
        return result
    }
}

/** Metadata returned after encrypting a stream/file into `KSENC1` format. */
data class EncryptedFileInfo(
    val outputPath: Path?,
    val plaintextSize: Long,
    val encryptedSize: Long,
    val chunkSize: Int,
    val chunkCount: Long,
    val fileId: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedFileInfo) return false
        return outputPath == other.outputPath &&
            plaintextSize == other.plaintextSize &&
            encryptedSize == other.encryptedSize &&
            chunkSize == other.chunkSize &&
            chunkCount == other.chunkCount &&
            fileId.contentEquals(other.fileId)
    }

    override fun hashCode(): Int {
        var result = outputPath?.hashCode() ?: 0
        result = 31 * result + plaintextSize.hashCode()
        result = 31 * result + encryptedSize.hashCode()
        result = 31 * result + chunkSize
        result = 31 * result + chunkCount.hashCode()
        result = 31 * result + fileId.contentHashCode()
        return result
    }
}

/** IOException carrying a structured [FileEngineError.CryptoError] thrown by [SeekableByteChannel] reads. */
class ChunkCryptoException(
    val error: FileEngineError.CryptoError,
    cause: Throwable? = null,
) : IOException(error.detail, cause)

/**
 * Seekable chunked AES-256-GCM encrypted file store (`KSENC1`).
 *
 * Format layout:
 * - 64-byte header: `"KSENC1"` magic (6B) | version=1 (2B) | chunkSize (4B) | flags=0 (4B) |
 *   plaintextSize (8B) | fileId (16B) | baseNonce (12B) | reserved=0 (12B).
 * - Fixed-size plaintext chunks (default 64 KiB) encrypted with `AES/GCM/NoPadding` (128-bit tag).
 * - Per-chunk deterministic 96-bit nonce = `baseNonce[0..3] || (baseNonce[4..11] XOR chunkIndexBE)`.
 * - Per-chunk AAD = header metadata (`magic`, `version`, `chunkSize`, `flags`, `fileId`, `baseNonce`)
 *   + `chunkIndex` (8B) + `chunkFlags` (1B, bit 0 = `isFinal`) + `chunkPlaintextLen` (4B).
 *
 * This guarantees chunks cannot be reordered, duplicated, swapped across files, or truncated, while
 * allowing O(1)-chunk random-access decryption strictly in memory with zero plaintext written to disk.
 */
object ChunkedAesGcm {
    const val MAGIC: String = "KSENC1"
    const val VERSION: Int = 1
    const val HEADER_SIZE: Int = 64
    const val DEFAULT_CHUNK_SIZE: Int = 64 * 1024
    const val MIN_CHUNK_SIZE: Int = 4096
    const val MAX_CHUNK_SIZE: Int = 16 * 1024 * 1024
    const val KEY_SIZE_BYTES: Int = 32
    const val NONCE_SIZE_BYTES: Int = 12
    const val TAG_SIZE_BYTES: Int = 16
    const val FILE_ID_BYTES: Int = 16

    private val MAGIC_BYTES = MAGIC.toByteArray(Charsets.US_ASCII)
    private val RANDOM = SecureRandom()

    /** Generates a fresh 256-bit AES key using [SecureRandom]. */
    fun generateKey(): SecretKey {
        val gen = KeyGenerator.getInstance("AES")
        gen.init(KEY_SIZE_BYTES * 8, RANDOM)
        return gen.generateKey()
    }

    /** Wraps raw 32-byte AES-256 key material into a [SecretKey]. */
    fun keyFromBytes(rawKey: ByteArray): SecretKey {
        require(rawKey.size == KEY_SIZE_BYTES) {
            "AES-256 key must be exactly $KEY_SIZE_BYTES bytes (got ${rawKey.size})"
        }
        return SecretKeySpec(rawKey.copyOf(), "AES")
    }

    /** Wraps [key] with host [wrapper] without leaving unzeroed raw key copies around. */
    fun wrapKey(key: SecretKey, wrapper: KeyWrapper): FileResult<ByteArray> {
        val encoded = key.encoded
            ?: return FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, "Key material is not extractable"))
        return try {
            if (encoded.size != KEY_SIZE_BYTES) {
                FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, "Expected 32-byte AES-256 key"))
            } else {
                FileResult.Success(wrapper.wrap(encoded))
            }
        } catch (e: Exception) {
            FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, e.message ?: "Key wrap failed"))
        } finally {
            encoded.fill(0)
        }
    }

    /** Unwraps an AES-256 [SecretKey] via host [wrapper]. */
    fun unwrapKey(wrappedKey: ByteArray, wrapper: KeyWrapper): FileResult<SecretKey> {
        var raw: ByteArray? = null
        return try {
            raw = wrapper.unwrap(wrappedKey)
            if (raw.size != KEY_SIZE_BYTES) {
                FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, "Unwrapped key length ${raw.size} != $KEY_SIZE_BYTES"))
            } else {
                FileResult.Success(SecretKeySpec(raw.copyOf(), "AES"))
            }
        } catch (e: Exception) {
            FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, e.message ?: "Key unwrap failed"))
        } finally {
            raw?.fill(0)
        }
    }

    /** Streams [input] into an encrypted `KSENC1` file at [output] via an atomic sibling temp file. */
    fun encrypt(
        input: InputStream,
        output: Path,
        key: SecretKey,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
    ): FileResult<EncryptedFileInfo> {
        validateKeyAndChunkSize(key, chunkSize)?.let { return FileResult.Failure(it) }
        val parent = output.toAbsolutePath().normalize().parent ?: Path.of(".")
        Files.createDirectories(parent)
        val tmp = parent.resolve(".ksenc-${UUID.randomUUID()}.tmp")
        return try {
            val result = Files.newByteChannel(
                tmp,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                StandardOpenOption.READ,
            ).use { channel ->
                encrypt(input, channel, key, chunkSize)
            }
            when (result) {
                is FileResult.Failure -> {
                    Files.deleteIfExists(tmp)
                    result
                }
                is FileResult.Success -> {
                    moveAtomically(tmp, output)
                    FileResult.Success(result.value.copy(outputPath = output))
                }
            }
        } catch (e: IOException) {
            runCatching { Files.deleteIfExists(tmp) }
            FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed writing encrypted file", output))
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, e.message ?: "Encryption failed"))
        }
    }

    /** Streams [input] into an encrypted `KSENC1` container written to seekable [output]. */
    fun encrypt(
        input: InputStream,
        output: SeekableByteChannel,
        key: SecretKey,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
    ): FileResult<EncryptedFileInfo> {
        validateKeyAndChunkSize(key, chunkSize)?.let { return FileResult.Failure(it) }
        return try {
            val fileId = ByteArray(FILE_ID_BYTES).also(RANDOM::nextBytes)
            val baseNonce = ByteArray(NONCE_SIZE_BYTES).also(RANDOM::nextBytes)
            val placeholderHeader = encodeHeader(
                EncryptedHeader(VERSION, chunkSize, flags = 0, plaintextSize = 0L, fileId = fileId, baseNonce = baseNonce),
            )
            output.position(0L)
            writeFully(output, ByteBuffer.wrap(placeholderHeader))

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val chunkBuf = ByteArray(chunkSize)
            var lookahead = input.read()
            var chunkIndex = 0L
            var totalPlaintext = 0L
            var totalEncrypted = HEADER_SIZE.toLong()

            if (lookahead < 0) {
                // Empty 0-byte file still emits 1 authenticated empty chunk so truncation/key errors are caught.
                val aad = buildChunkAad(VERSION, chunkSize, 0, fileId, baseNonce, 0L, isFinal = true, chunkPlaintextLen = 0)
                val nonce = deriveChunkNonce(baseNonce, 0L)
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BYTES * 8, nonce))
                cipher.updateAAD(aad)
                val sealed = cipher.doFinal(ByteArray(0))
                writeFully(output, ByteBuffer.wrap(sealed))
                totalEncrypted += sealed.size
                chunkIndex = 1L
            } else {
                while (lookahead >= 0) {
                    chunkBuf[0] = lookahead.toByte()
                    val filled = 1 + readUpTo(input, chunkBuf, 1, chunkSize - 1)
                    lookahead = if (filled == chunkSize) input.read() else -1
                    val isFinal = lookahead < 0

                    val aad = buildChunkAad(VERSION, chunkSize, 0, fileId, baseNonce, chunkIndex, isFinal, filled)
                    val nonce = deriveChunkNonce(baseNonce, chunkIndex)
                    cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BYTES * 8, nonce))
                    cipher.updateAAD(aad)
                    val sealed = cipher.doFinal(chunkBuf, 0, filled)
                    writeFully(output, ByteBuffer.wrap(sealed))

                    totalPlaintext += filled
                    totalEncrypted += sealed.size
                    chunkIndex++
                }
            }
            chunkBuf.fill(0)

            val finalHeader = encodeHeader(
                EncryptedHeader(VERSION, chunkSize, flags = 0, plaintextSize = totalPlaintext, fileId = fileId, baseNonce = baseNonce),
            )
            output.position(0L)
            writeFully(output, ByteBuffer.wrap(finalHeader))
            output.position(totalEncrypted)

            FileResult.Success(
                EncryptedFileInfo(
                    outputPath = null,
                    plaintextSize = totalPlaintext,
                    encryptedSize = totalEncrypted,
                    chunkSize = chunkSize,
                    chunkCount = chunkIndex,
                    fileId = fileId,
                ),
            )
        } catch (e: IOException) {
            FileResult.Failure(FileEngineError.IoError(e.message ?: "I/O error during encryption"))
        } catch (e: GeneralSecurityException) {
            FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, e.message ?: "AES-GCM encryption failure"))
        }
    }

    /** Convenience helper encrypting an in-memory [plaintext] array directly into `KSENC1` bytes. */
    fun encryptBytes(
        plaintext: ByteArray,
        key: SecretKey,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
    ): ByteArray {
        val channel = InMemorySeekableChannel()
        val res = encrypt(plaintext.inputStream(), channel, key, chunkSize)
        return when (res) {
            is FileResult.Success -> channel.toByteArray()
            is FileResult.Failure -> throw ChunkCryptoException(
                res.error as? FileEngineError.CryptoError
                    ?: FileEngineError.CryptoError(CryptoErrorReason.KEY_WRAP_FAILED, res.error.toString()),
            )
        }
    }

    /** Inspects the `KSENC1` header of [path] without needing the key. */
    fun inspectHeader(path: Path): FileResult<EncryptedHeader> {
        if (!Files.isRegularFile(path)) {
            return FileResult.Failure(FileEngineError.IoError("Encrypted file not found", path))
        }
        return try {
            Files.newByteChannel(path, StandardOpenOption.READ).use { inspectHeader(it) }
        } catch (e: IOException) {
            FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed reading header", path))
        }
    }

    /** Inspects the `KSENC1` header from seekable [channel]. */
    fun inspectHeader(channel: SeekableByteChannel): FileResult<EncryptedHeader> = try {
        if (channel.size() < HEADER_SIZE) {
            FileResult.Failure(
                FileEngineError.CryptoError(CryptoErrorReason.TRUNCATED, "Encrypted file shorter than $HEADER_SIZE-byte header"),
            )
        } else {
            val buf = ByteBuffer.allocate(HEADER_SIZE)
            channel.position(0L)
            readChannelFully(channel, buf)
            decodeAndValidateHeader(buf.array(), channel.size())
        }
    } catch (e: IOException) {
        FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed reading encrypted header"))
    }

    /** Opens a seekable, thread-safe, memory-only decrypting [SeekableByteChannel] over [path]. */
    fun openDecryptedChannel(path: Path, key: SecretKey): FileResult<SeekableByteChannel> {
        if (!Files.isRegularFile(path)) {
            return FileResult.Failure(FileEngineError.IoError("Encrypted file not found", path))
        }
        return try {
            val raw = Files.newByteChannel(path, StandardOpenOption.READ)
            when (val res = openDecryptedChannel(raw, key, closeDelegate = true)) {
                is FileResult.Success -> res
                is FileResult.Failure -> {
                    runCatching { raw.close() }
                    res
                }
            }
        } catch (e: IOException) {
            FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed opening encrypted file", path))
        }
    }

    /** Opens a seekable, memory-only decrypting [SeekableByteChannel] over an existing encrypted [channel]. */
    fun openDecryptedChannel(
        channel: SeekableByteChannel,
        key: SecretKey,
        closeDelegate: Boolean = false,
    ): FileResult<SeekableByteChannel> {
        validateKeySize(key)?.let { return FileResult.Failure(it) }
        val header = when (val hdr = inspectHeader(channel)) {
            is FileResult.Success -> hdr.value
            is FileResult.Failure -> return hdr
        }
        return FileResult.Success(DecryptingSeekableByteChannel(channel, header, key, closeDelegate))
    }

    /** Decrypts only the chunks covering `[offset, offset + length)` in memory and returns the exact slice. */
    fun readRange(path: Path, key: SecretKey, offset: Long, length: Int): FileResult<ByteArray> =
        when (val opened = openDecryptedChannel(path, key)) {
            is FileResult.Failure -> opened
            is FileResult.Success -> opened.value.use { ch -> readChannelRange(ch, offset, length) }
        }

    /** Decrypts only the chunks covering `[offset, offset + length)` from [channel] in memory. */
    fun readRange(channel: SeekableByteChannel, key: SecretKey, offset: Long, length: Int): FileResult<ByteArray> =
        when (val opened = openDecryptedChannel(channel, key, closeDelegate = false)) {
            is FileResult.Failure -> opened
            is FileResult.Success -> opened.value.use { ch -> readChannelRange(ch, offset, length) }
        }

    /**
     * Opens a decrypting [InputStream] over [path] (for viewers that read a stream, such as an image
     * decoder). Chunks are decrypted in memory as they are read; a tampered chunk fails the read
     * with [ChunkCryptoException].
     */
    fun openDecryptedInputStream(path: Path, key: SecretKey): FileResult<InputStream> =
        when (val opened = openDecryptedChannel(path, key)) {
            is FileResult.Failure -> opened
            is FileResult.Success -> FileResult.Success(java.nio.channels.Channels.newInputStream(opened.value))
        }

    /**
     * Decrypts every chunk of [path] in memory and throws the plaintext away: checks a finished
     * download end to end (key, every tag, length) without writing or keeping anything.
     */
    fun verify(path: Path, key: SecretKey): FileResult<Long> =
        when (val opened = openDecryptedChannel(path, key)) {
            is FileResult.Failure -> opened
            is FileResult.Success -> opened.value.use { ch ->
                val buf = ByteBuffer.allocate(DEFAULT_CHUNK_SIZE)
                var total = 0L
                try {
                    while (true) {
                        buf.clear()
                        val n = ch.read(buf)
                        if (n < 0) break
                        total += n
                    }
                    FileResult.Success(total)
                } catch (e: ChunkCryptoException) {
                    FileResult.Failure(e.error)
                } catch (e: IOException) {
                    FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed verifying encrypted file", path))
                } finally {
                    buf.array().fill(0)
                }
            }
        }

    /** Decrypts a small encrypted file (a thumbnail, a photo) at [path] into memory, up to [maxBytes]. */
    fun decryptToBytes(
        path: Path,
        key: SecretKey,
        maxBytes: Long = DocumentReadOptions.DEFAULT_MAX_BYTES,
    ): FileResult<ByteArray> {
        if (!Files.isRegularFile(path)) {
            return FileResult.Failure(FileEngineError.IoError("Encrypted file not found", path))
        }
        return try {
            Files.newByteChannel(path, StandardOpenOption.READ).use { decryptToBytes(it, key, maxBytes) }
        } catch (e: IOException) {
            FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed reading encrypted file", path))
        }
    }

    /** Decrypts the full plaintext into memory up to [maxBytes]. */
    fun decryptToBytes(
        channel: SeekableByteChannel,
        key: SecretKey,
        maxBytes: Long = DocumentReadOptions.DEFAULT_MAX_BYTES,
    ): FileResult<ByteArray> = when (val opened = openDecryptedChannel(channel, key, closeDelegate = false)) {
        is FileResult.Failure -> opened
        is FileResult.Success -> opened.value.use { ch ->
            val size = ch.size()
            if (size > maxBytes) {
                FileResult.Failure(FileEngineError.SizeLimitExceeded(size, maxBytes))
            } else {
                readChannelRange(ch, 0L, size.toInt())
            }
        }
    }

    private fun readChannelRange(ch: SeekableByteChannel, offset: Long, length: Int): FileResult<ByteArray> {
        if (offset < 0L || length < 0) {
            return FileResult.Failure(
                FileEngineError.CryptoError(CryptoErrorReason.INVALID_OFFSET_OR_LENGTH, "Invalid range offset=$offset length=$length"),
            )
        }
        return try {
            val total = ch.size()
            if (offset > total) {
                return FileResult.Failure(
                    FileEngineError.CryptoError(CryptoErrorReason.INVALID_OFFSET_OR_LENGTH, "Offset $offset exceeds plaintext size $total"),
                )
            }
            val wanted = minOf(length.toLong(), total - offset).toInt()
            if (wanted == 0) {
                // Still authenticate at least the final/first chunk on 0-byte or empty range? Only read requested chunks if wanted > 0, or verify 0-byte file if total == 0.
                if (total == 0L) {
                    val probe = ByteBuffer.allocate(1)
                    ch.position(0L)
                    ch.read(probe)
                }
                return FileResult.Success(ByteArray(0))
            }
            val out = ByteBuffer.allocate(wanted)
            ch.position(offset)
            while (out.hasRemaining()) {
                val n = ch.read(out)
                if (n < 0) break
            }
            FileResult.Success(out.array())
        } catch (e: ChunkCryptoException) {
            FileResult.Failure(e.error)
        } catch (e: IOException) {
            FileResult.Failure(FileEngineError.IoError(e.message ?: "Failed reading decrypted range"))
        }
    }

    internal fun deriveChunkNonce(baseNonce: ByteArray, chunkIndex: Long): ByteArray {
        val nonce = baseNonce.copyOf()
        for (i in 0 until 8) {
            val shift = (7 - i) * 8
            val indexByte = ((chunkIndex ushr shift) and 0xFFL).toInt()
            nonce[4 + i] = ((nonce[4 + i].toInt() and 0xFF) xor indexByte).toByte()
        }
        return nonce
    }

    internal fun buildChunkAad(
        version: Int,
        chunkSize: Int,
        flags: Int,
        fileId: ByteArray,
        baseNonce: ByteArray,
        chunkIndex: Long,
        isFinal: Boolean,
        chunkPlaintextLen: Int,
    ): ByteArray {
        val buf = ByteBuffer.allocate(6 + 2 + 4 + 4 + FILE_ID_BYTES + NONCE_SIZE_BYTES + 8 + 1 + 4)
        buf.put(MAGIC_BYTES)
        buf.putShort(version.toShort())
        buf.putInt(chunkSize)
        buf.putInt(flags)
        buf.put(fileId)
        buf.put(baseNonce)
        buf.putLong(chunkIndex)
        buf.put(if (isFinal) 1.toByte() else 0.toByte())
        buf.putInt(chunkPlaintextLen)
        return buf.array()
    }

    internal fun encodeHeader(header: EncryptedHeader): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE)
        buf.put(MAGIC_BYTES)
        buf.putShort(header.version.toShort())
        buf.putInt(header.chunkSize)
        buf.putInt(header.flags)
        buf.putLong(header.plaintextSize)
        buf.put(header.fileId)
        buf.put(header.baseNonce)
        buf.put(ByteArray(12)) // reserved zero bytes
        return buf.array()
    }

    private fun decodeAndValidateHeader(bytes: ByteArray, fileSize: Long): FileResult<EncryptedHeader> {
        val header = when (val fields = decodeHeaderFields(bytes)) {
            is FileResult.Failure -> return fields
            is FileResult.Success -> fields.value
        }
        val plaintextSize = header.plaintextSize
        val chunkSize = header.chunkSize
        val chunkCount = chunkCountFor(plaintextSize, chunkSize)
        val expectedFileSize = HEADER_SIZE.toLong() + plaintextSize + chunkCount * TAG_SIZE_BYTES
        if (fileSize < expectedFileSize) {
            return FileResult.Failure(
                FileEngineError.CryptoError(
                    CryptoErrorReason.TRUNCATED,
                    "Encrypted container truncated: expected $expectedFileSize bytes, got $fileSize",
                ),
            )
        }
        if (fileSize > expectedFileSize) {
            return FileResult.Failure(
                FileEngineError.CryptoError(
                    CryptoErrorReason.WRONG_KEY_OR_TAMPERED,
                    "Encrypted container has unexpected trailing bytes: expected $expectedFileSize, got $fileSize",
                ),
            )
        }
        return FileResult.Success(header)
    }

    /** Parses and checks the fixed header fields, without comparing against the file's size. */
    internal fun decodeHeaderFields(bytes: ByteArray): FileResult<EncryptedHeader> {
        val buf = ByteBuffer.wrap(bytes)
        val magic = ByteArray(6)
        buf.get(magic)
        if (!magic.contentEquals(MAGIC_BYTES)) {
            return FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.INVALID_HEADER, "Invalid KSENC1 magic"))
        }
        val version = buf.short.toInt() and 0xFFFF
        if (version != VERSION) {
            return FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.INVALID_HEADER, "Unsupported KSENC version $version"))
        }
        val chunkSize = buf.int
        if (chunkSize !in MIN_CHUNK_SIZE..MAX_CHUNK_SIZE) {
            return FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.INVALID_HEADER, "Invalid chunk size $chunkSize"))
        }
        val flags = buf.int
        if (flags != 0) {
            return FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.INVALID_HEADER, "Unsupported flags $flags"))
        }
        val plaintextSize = buf.long
        if (plaintextSize < 0L) {
            return FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.INVALID_HEADER, "Negative plaintext size"))
        }
        val fileId = ByteArray(FILE_ID_BYTES).also { buf.get(it) }
        val baseNonce = ByteArray(NONCE_SIZE_BYTES).also { buf.get(it) }
        val reserved = ByteArray(12).also { buf.get(it) }
        if (reserved.any { it != 0.toByte() }) {
            return FileResult.Failure(FileEngineError.CryptoError(CryptoErrorReason.INVALID_HEADER, "Non-zero reserved header bytes"))
        }
        return FileResult.Success(EncryptedHeader(version, chunkSize, flags, plaintextSize, fileId, baseNonce))
    }

    internal fun chunkCountFor(plaintextSize: Long, chunkSize: Int): Long =
        if (plaintextSize == 0L) 1L else (plaintextSize - 1L) / chunkSize.toLong() + 1L

    private fun validateKeyAndChunkSize(key: SecretKey, chunkSize: Int): FileEngineError.CryptoError? {
        validateKeySize(key)?.let { return it }
        if (chunkSize !in MIN_CHUNK_SIZE..MAX_CHUNK_SIZE) {
            return FileEngineError.CryptoError(
                CryptoErrorReason.INVALID_HEADER,
                "chunkSize $chunkSize must be in $MIN_CHUNK_SIZE..$MAX_CHUNK_SIZE",
            )
        }
        return null
    }

    private fun validateKeySize(key: SecretKey): FileEngineError.CryptoError? {
        val enc = key.encoded
        if (enc != null) {
            val ok = enc.size == KEY_SIZE_BYTES
            enc.fill(0)
            if (!ok) {
                return FileEngineError.CryptoError(
                    CryptoErrorReason.KEY_WRAP_FAILED,
                    "AES-256 requires a 32-byte key",
                )
            }
        }
        return null
    }

    private fun writeFully(channel: SeekableByteChannel, buf: ByteBuffer) {
        while (buf.hasRemaining()) {
            channel.write(buf)
        }
    }

    private fun readChannelFully(channel: SeekableByteChannel, buf: ByteBuffer) {
        while (buf.hasRemaining()) {
            val n = channel.read(buf)
            if (n < 0) throw IOException("Unexpected EOF reading encrypted file")
        }
    }

    private fun readUpTo(input: InputStream, dest: ByteArray, offset: Int, len: Int): Int {
        var total = 0
        while (total < len) {
            val n = input.read(dest, offset + total, len - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun moveAtomically(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

private class DecryptingSeekableByteChannel(
    private val backing: SeekableByteChannel,
    private val header: EncryptedHeader,
    private val key: SecretKey,
    private val closeDelegate: Boolean,
) : SeekableByteChannel {
    private var open = true
    private var pos = 0L
    private val totalChunks = ChunkedAesGcm.chunkCountFor(header.plaintextSize, header.chunkSize)
    private var cachedChunkIndex: Long = -1L
    private var cachedPlaintext: ByteArray? = null
    private var verifiedEmptyFile = false
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

    @Synchronized
    override fun isOpen(): Boolean = open

    @Synchronized
    override fun position(): Long {
        ensureOpen()
        return pos
    }

    @Synchronized
    override fun position(newPosition: Long): SeekableByteChannel {
        ensureOpen()
        require(newPosition >= 0L) { "Negative position $newPosition" }
        pos = newPosition
        return this
    }

    @Synchronized
    override fun size(): Long {
        ensureOpen()
        return header.plaintextSize
    }

    @Synchronized
    override fun read(dst: ByteBuffer): Int {
        ensureOpen()
        if (header.plaintextSize == 0L) {
            if (!verifiedEmptyFile) {
                decryptChunk(0L)
                verifiedEmptyFile = true
            }
            return -1
        }
        if (pos >= header.plaintextSize) return -1
        if (!dst.hasRemaining()) return 0

        var totalRead = 0
        while (dst.hasRemaining() && pos < header.plaintextSize) {
            val chunkIndex = pos / header.chunkSize
            val offsetInChunk = (pos % header.chunkSize).toInt()
            val plain = getOrDecryptChunk(chunkIndex)
            val available = plain.size - offsetInChunk
            if (available <= 0) break
            val copyLen = minOf(available, dst.remaining())
            dst.put(plain, offsetInChunk, copyLen)
            pos += copyLen
            totalRead += copyLen
        }
        return if (totalRead == 0) -1 else totalRead
    }

    @Synchronized
    override fun write(src: ByteBuffer): Int {
        ensureOpen()
        throw NonWritableChannelException()
    }

    @Synchronized
    override fun truncate(size: Long): SeekableByteChannel {
        ensureOpen()
        throw NonWritableChannelException()
    }

    @Synchronized
    override fun close() {
        if (!open) return
        open = false
        cachedPlaintext?.fill(0)
        cachedPlaintext = null
        cachedChunkIndex = -1L
        if (closeDelegate) {
            backing.close()
        }
    }

    private fun ensureOpen() {
        if (!open) throw ClosedChannelException()
    }

    private fun getOrDecryptChunk(chunkIndex: Long): ByteArray {
        val cached = cachedPlaintext
        if (cached != null && cachedChunkIndex == chunkIndex) {
            return cached
        }
        cached?.fill(0)
        cachedPlaintext = null
        cachedChunkIndex = -1L
        val decrypted = decryptChunk(chunkIndex)
        cachedPlaintext = decrypted
        cachedChunkIndex = chunkIndex
        return decrypted
    }

    private fun decryptChunk(chunkIndex: Long): ByteArray {
        val isFinal = chunkIndex == totalChunks - 1L
        val expectedPlainLen = if (header.plaintextSize == 0L) {
            0
        } else if (!isFinal) {
            header.chunkSize
        } else {
            val rem = (header.plaintextSize % header.chunkSize).toInt()
            if (rem == 0) header.chunkSize else rem
        }

        val cipherLen = expectedPlainLen + ChunkedAesGcm.TAG_SIZE_BYTES
        val fileOffset = ChunkedAesGcm.HEADER_SIZE.toLong() +
            chunkIndex * (header.chunkSize.toLong() + ChunkedAesGcm.TAG_SIZE_BYTES)
        val cipherBuf = ByteBuffer.allocate(cipherLen)
        backing.position(fileOffset)
        while (cipherBuf.hasRemaining()) {
            val n = backing.read(cipherBuf)
            if (n < 0) {
                throw ChunkCryptoException(
                    FileEngineError.CryptoError(
                        CryptoErrorReason.TRUNCATED,
                        "Truncated chunk $chunkIndex at offset $fileOffset",
                    ),
                )
            }
        }

        val nonce = ChunkedAesGcm.deriveChunkNonce(header.baseNonce, chunkIndex)
        val aad = ChunkedAesGcm.buildChunkAad(
            version = header.version,
            chunkSize = header.chunkSize,
            flags = header.flags,
            fileId = header.fileId,
            baseNonce = header.baseNonce,
            chunkIndex = chunkIndex,
            isFinal = isFinal,
            chunkPlaintextLen = expectedPlainLen,
        )
        return try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(ChunkedAesGcm.TAG_SIZE_BYTES * 8, nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(cipherBuf.array())
        } catch (e: AEADBadTagException) {
            throw ChunkCryptoException(
                FileEngineError.CryptoError(
                    CryptoErrorReason.WRONG_KEY_OR_TAMPERED,
                    "GCM authentication failed for chunk $chunkIndex",
                ),
                e,
            )
        } catch (e: GeneralSecurityException) {
            throw ChunkCryptoException(
                FileEngineError.CryptoError(
                    CryptoErrorReason.WRONG_KEY_OR_TAMPERED,
                    e.message ?: "Decryption failed for chunk $chunkIndex",
                ),
                e,
            )
        }
    }
}

private class InMemorySeekableChannel : SeekableByteChannel {
    private var data = ByteArray(1024)
    private var size = 0
    private var pos = 0
    private var open = true

    override fun isOpen(): Boolean = open

    override fun close() {
        open = false
    }

    override fun position(): Long = pos.toLong()

    override fun position(newPosition: Long): SeekableByteChannel {
        require(newPosition >= 0L)
        pos = newPosition.toInt()
        return this
    }

    override fun size(): Long = size.toLong()

    override fun read(dst: ByteBuffer): Int {
        if (pos >= size) return -1
        val n = minOf(dst.remaining(), size - pos)
        dst.put(data, pos, n)
        pos += n
        return n
    }

    override fun write(src: ByteBuffer): Int {
        val len = src.remaining()
        val end = pos + len
        if (end > data.size) {
            data = data.copyOf(maxOf(end, data.size * 2))
        }
        src.get(data, pos, len)
        pos = end
        if (end > size) size = end
        return len
    }

    override fun truncate(size: Long): SeekableByteChannel {
        this.size = minOf(this.size, size.toInt())
        if (pos > this.size) pos = this.size
        return this
    }

    fun toByteArray(): ByteArray = data.copyOf(size)
}
