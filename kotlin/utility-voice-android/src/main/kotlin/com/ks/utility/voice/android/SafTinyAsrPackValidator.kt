package com.ks.utility.voice.android

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/** Reason an optional user-selected SAF TinyASR model pack was refused. */
public enum class TinyAsrRejectReason {
    /** The pinned SHA-256 hex digest is not a valid 64-character hex string. */
    INVALID_PIN,

    /** The selected stream contained 0 bytes. */
    EMPTY_STREAM,

    /** The selected pack is smaller than [SafTinyAsrPackValidator.minBytes]. */
    TOO_SMALL,

    /** The selected pack exceeded [SafTinyAsrPackValidator.maxBytes] (prevents memory/disk exhaustion). */
    TOO_LARGE,

    /** The computed SHA-256 did not match the pinned digest (constant-time compare). */
    SHA256_MISMATCH,

    /** Reading the SAF stream or writing the atomic destination file failed. */
    IO_ERROR,
}

/** Result returned by [SafTinyAsrPackValidator.validate] and [SafTinyAsrPackValidator.importAtomically]. */
public sealed interface TinyAsrValidationResult {
    public data class Accepted(
        public val bytesRead: Long,
        public val sha256Hex: String,
    ) : TinyAsrValidationResult

    public data class Rejected(
        public val reason: TinyAsrRejectReason,
        public val detail: String,
    ) : TinyAsrValidationResult
}

/**
 * Offline streaming validator for an optional user-selected Apache-2.0 `TinyASR` INT4 EN/HI pack
 * (`~32 MB`) opened through Android's Storage Access Framework (`contentResolver.openInputStream(uri)`).
 *
 * Guarantees:
 * - Zero network calls (operates strictly on the supplied [InputStream]).
 * - Constant-time SHA-256 digest verification via [MessageDigest.isEqual].
 * - Strict streaming byte cap (`maxBytes`, default 64 MiB) so oversized streams are rejected early
 *   without loading the pack into memory.
 * - Atomic sibling temp file handling in [importAtomically]: any mismatch, overflow, or I/O error
 *   deletes the temp file and leaves any previous valid pack untouched.
 */
public object SafTinyAsrPackValidator {
    /** Default maximum allowed pack size (64 MiB covers the ~32 MB INT4 EN/HI pack with headroom). */
    public const val DEFAULT_MAX_BYTES: Long = 64L * 1024L * 1024L

    /** Default minimum allowed pack size (1 KiB prevents empty or stub files). */
    public const val DEFAULT_MIN_BYTES: Long = 1024L

    private const val STREAM_BUFFER_BYTES: Int = 32 * 1024
    private const val SHA256_HEX_LEN: Int = 64

    /** Validates [stream] against [expectedSha256Hex] and byte bounds without storing anything. */
    public fun validate(
        stream: InputStream,
        expectedSha256Hex: String,
        minBytes: Long = DEFAULT_MIN_BYTES,
        maxBytes: Long = DEFAULT_MAX_BYTES,
    ): TinyAsrValidationResult = streamAndVerify(
        stream = stream,
        expectedSha256Hex = expectedSha256Hex,
        minBytes = minBytes,
        maxBytes = maxBytes,
        destination = null,
    )

    /**
     * Streams [stream] to a sibling temp file next to [destination], verifies size and pinned
     * SHA-256 while streaming, and atomically replaces [destination] ONLY on acceptance.
     */
    public fun importAtomically(
        stream: InputStream,
        expectedSha256Hex: String,
        destination: File,
        minBytes: Long = DEFAULT_MIN_BYTES,
        maxBytes: Long = DEFAULT_MAX_BYTES,
    ): TinyAsrValidationResult = streamAndVerify(
        stream = stream,
        expectedSha256Hex = expectedSha256Hex,
        minBytes = minBytes,
        maxBytes = maxBytes,
        destination = destination,
    )

    private fun streamAndVerify(
        stream: InputStream,
        expectedSha256Hex: String,
        minBytes: Long,
        maxBytes: Long,
        destination: File?,
    ): TinyAsrValidationResult {
        val expectedBytes = decodeSha256Hex(expectedSha256Hex)
            ?: return TinyAsrValidationResult.Rejected(
                TinyAsrRejectReason.INVALID_PIN,
                "Expected SHA-256 pin must be exactly $SHA256_HEX_LEN hex characters",
            )
        if (minBytes < 0L || maxBytes <= 0L || minBytes > maxBytes) {
            return TinyAsrValidationResult.Rejected(
                TinyAsrRejectReason.IO_ERROR,
                "Invalid byte bounds minBytes=$minBytes maxBytes=$maxBytes",
            )
        }

        val tempFile = destination?.let { dest ->
            val parent = dest.absoluteFile.parentFile ?: File(".")
            parent.mkdirs()
            File(parent, ".tinyasr-${UUID.randomUUID()}.tmp")
        }

        var totalBytes = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var outStream: FileOutputStream? = null

        try {
            if (tempFile != null) {
                outStream = FileOutputStream(tempFile)
            }
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                totalBytes += read
                if (totalBytes > maxBytes) {
                    closeQuietly(outStream)
                    outStream = null
                    tempFile?.delete()
                    return TinyAsrValidationResult.Rejected(
                        TinyAsrRejectReason.TOO_LARGE,
                        "Pack exceeds maxBytes=$maxBytes",
                    )
                }
                digest.update(buffer, 0, read)
                outStream?.write(buffer, 0, read)
            }
            outStream?.fd?.sync()
            closeQuietly(outStream)
            outStream = null

            if (totalBytes == 0L) {
                tempFile?.delete()
                return TinyAsrValidationResult.Rejected(
                    TinyAsrRejectReason.EMPTY_STREAM,
                    "Selected TinyASR pack stream is empty",
                )
            }
            if (totalBytes < minBytes) {
                tempFile?.delete()
                return TinyAsrValidationResult.Rejected(
                    TinyAsrRejectReason.TOO_SMALL,
                    "Selected TinyASR pack ($totalBytes bytes) is smaller than minBytes=$minBytes",
                )
            }

            val actualBytes = digest.digest()
            if (!MessageDigest.isEqual(actualBytes, expectedBytes)) {
                tempFile?.delete()
                return TinyAsrValidationResult.Rejected(
                    TinyAsrRejectReason.SHA256_MISMATCH,
                    "SHA-256 mismatch for selected TinyASR pack",
                )
            }

            if (tempFile != null && destination != null) {
                try {
                    Files.move(
                        tempFile.toPath(),
                        destination.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        tempFile.toPath(),
                        destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            }

            return TinyAsrValidationResult.Accepted(
                bytesRead = totalBytes,
                sha256Hex = toLowerHex(actualBytes),
            )
        } catch (e: IOException) {
            closeQuietly(outStream)
            tempFile?.delete()
            return TinyAsrValidationResult.Rejected(
                TinyAsrRejectReason.IO_ERROR,
                e.message ?: "I/O error while validating TinyASR pack",
            )
        } finally {
            closeQuietly(outStream)
            buffer.fill(0)
        }
    }

    private fun decodeSha256Hex(raw: String): ByteArray? {
        val hex = raw.trim()
        if (hex.length != SHA256_HEX_LEN) return null
        val out = ByteArray(SHA256_HEX_LEN / 2)
        for (i in out.indices) {
            val hi = hexDigit(hex[i * 2]) ?: return null
            val lo = hexDigit(hex[i * 2 + 1]) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexDigit(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> 10 + (ch - 'a')
        in 'A'..'F' -> 10 + (ch - 'A')
        else -> null
    }

    private fun toLowerHex(bytes: ByteArray): String {
        val chars = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(chars[v ushr 4])
            out.append(chars[v and 0x0F])
        }
        return out.toString()
    }

    private fun closeQuietly(stream: FileOutputStream?) {
        try {
            stream?.close()
        } catch (_: IOException) {
        }
    }
}
