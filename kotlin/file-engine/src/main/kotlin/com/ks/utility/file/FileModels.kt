package com.ks.utility.file

import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import java.nio.file.Path

/** High-level file category recognized by [FileTypeDetector]. */
enum class FileType {
    PDF,
    TXT,
    MD,
    CSV,
    DOCX,
    XLSX,
    DOC,
    XLS,
    IMAGE,
    AUDIO,
    VIDEO,
    ARCHIVE,
    UNKNOWN,
}

/** Result of magic-byte and extension inspection by [FileTypeDetector]. */
data class FileDetection(
    val type: FileType,
    val detectedByMagic: Boolean,
    val archiveFormat: ArchiveFormat? = null,
    val mimeType: String? = null,
)

/** Specific failure categories for [FileEngineError.CryptoError]. */
enum class CryptoErrorReason {
    INVALID_HEADER,
    WRONG_KEY_OR_TAMPERED,
    TRUNCATED,
    CHUNK_REORDER_OR_SWAP,
    INVALID_OFFSET_OR_LENGTH,
    KEY_WRAP_FAILED,

    /**
     * A resumed download produced different bytes for a chunk that was already partly on disk
     * (the source changed): writing it would reuse a GCM nonce with other plaintext, so the writer
     * refuses. Discard the partial file and start again with a fresh key.
     */
    RESUME_MISMATCH,
}

/** Typed, UI-agnostic error hierarchy returned by `file-engine` operations. */
sealed interface FileEngineError {
    data class UnsupportedFormat(
        val detectedType: FileType,
        val detail: String? = null,
    ) : FileEngineError

    data class SizeLimitExceeded(
        val actualBytes: Long,
        val limitBytes: Long,
    ) : FileEngineError

    data class ZipBomb(
        val detail: String,
        val entryPath: String? = null,
        val limitBytes: Long? = null,
    ) : FileEngineError

    data class SecurityViolation(
        val detail: String,
        val entryPath: String? = null,
    ) : FileEngineError

    data class XxeAttempt(
        val detail: String,
        val entryPath: String? = null,
    ) : FileEngineError

    data class MalformedDocument(
        val detail: String,
        val format: FileType? = null,
    ) : FileEngineError

    data class CryptoError(
        val reason: CryptoErrorReason,
        val detail: String,
    ) : FileEngineError

    data class IoError(
        val message: String,
        val path: Path? = null,
    ) : FileEngineError

    data class ArchiveFailure(
        val error: ArchiveError,
    ) : FileEngineError

    /** A PDF could not be opened or rendered (`com.ks.utility.file.pdf`). */
    data class PdfFailure(
        val reason: com.ks.utility.file.pdf.PdfFailureReason,
        val detail: String,
    ) : FileEngineError

    /** The read was cancelled through `DocumentReadOptions.isCancelled` (AST-049); nothing was returned. */
    data object Cancelled : FileEngineError
}

/** Result wrapper returned by `file-engine` operations. */
sealed interface FileResult<out T> {
    data class Success<T>(val value: T) : FileResult<T>
    data class Failure(val error: FileEngineError) : FileResult<Nothing>
}

/** Entry discovered by symlink-loop-safe directory traversal. */
data class TraversedEntry(
    val path: Path,
    val relativePath: String,
    val isDirectory: Boolean,
    val isSymbolicLink: Boolean,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
)
