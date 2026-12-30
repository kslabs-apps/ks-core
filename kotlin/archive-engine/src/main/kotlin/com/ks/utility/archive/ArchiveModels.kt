package com.ks.utility.archive

import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Archive formats recognized by `archive-engine`. */
enum class ArchiveFormat(
    val id: String,
    val extensions: List<String>,
    val canExtract: Boolean,
    val canCreate: Boolean,
    val supportsEncryption: Boolean,
    val isSingleFileCompressed: Boolean,
) {
    ZIP("zip", listOf("zip", "cbz"), canExtract = true, canCreate = true, supportsEncryption = true, isSingleFileCompressed = false),
    RAR("rar", listOf("rar", "cbr"), canExtract = true, canCreate = false, supportsEncryption = true, isSingleFileCompressed = false),
    SEVEN_Z("7z", listOf("7z", "cb7"), canExtract = true, canCreate = true, supportsEncryption = true, isSingleFileCompressed = false),
    TAR("tar", listOf("tar"), canExtract = true, canCreate = true, supportsEncryption = false, isSingleFileCompressed = false),
    TAR_GZ("tar.gz", listOf("tar.gz", "tgz"), canExtract = true, canCreate = true, supportsEncryption = false, isSingleFileCompressed = false),
    TAR_BZ2("tar.bz2", listOf("tar.bz2", "tbz2", "tbz"), canExtract = true, canCreate = true, supportsEncryption = false, isSingleFileCompressed = false),
    TAR_XZ("tar.xz", listOf("tar.xz", "txz"), canExtract = true, canCreate = true, supportsEncryption = false, isSingleFileCompressed = false),
    GZIP("gz", listOf("gz"), canExtract = true, canCreate = false, supportsEncryption = false, isSingleFileCompressed = true),
    BZIP2("bz2", listOf("bz2"), canExtract = true, canCreate = false, supportsEncryption = false, isSingleFileCompressed = true),
    XZ("xz", listOf("xz"), canExtract = true, canCreate = false, supportsEncryption = false, isSingleFileCompressed = true),
}

/** Source of archive bytes to inspect, test, or extract. */
sealed interface ArchiveSource {
    /** A single archive file on disk. */
    data class File(val path: Path) : ArchiveSource

    /** An ordered multi-volume archive sequence (for example `.7z.001`, `.7z.002`). */
    data class MultiVolume(val parts: List<Path>) : ArchiveSource {
        init {
            require(parts.isNotEmpty()) { "MultiVolume requires at least one part path." }
        }
    }

    /** An in-memory archive buffer, primarily for lightweight inspection and tests. */
    class Bytes(val data: ByteArray, val nameHint: String = "archive") : ArchiveSource {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Bytes && nameHint == other.nameHint && data.contentEquals(other.data))

        override fun hashCode(): Int = 31 * data.contentHashCode() + nameHint.hashCode()

        override fun toString(): String = "Bytes(size=${data.size}, nameHint='$nameHint')"
    }
}

/** Result of [ArchiveDetector] inspection. */
data class ArchiveDetection(
    val format: ArchiveFormat,
    val detectedByMagic: Boolean,
    val isMultiVolume: Boolean = false,
)

/** Encryption scheme used by an archive entry or header. */
enum class EncryptionMethod {
    NONE,
    ZIP_CRYPTO,
    WINZIP_AES_128,
    WINZIP_AES_192,
    WINZIP_AES_256,
    SEVEN_Z_AES_256,
    RAR,
    UNKNOWN,
}

/** Single entry inside an archive. */
data class ArchiveEntry(
    val path: String,
    val isDirectory: Boolean,
    val uncompressedSize: Long,
    val compressedSize: Long,
    val lastModifiedEpochMs: Long? = null,
    val crc32: Long? = null,
    val isEncrypted: Boolean = false,
    val encryptionMethod: EncryptionMethod = EncryptionMethod.NONE,
    val compressionMethod: String? = null,
    val isSymlink: Boolean = false,
    val isSpecialEntry: Boolean = false,
    val symlinkTarget: String? = null,
)

/** Folder/file tree node built from an archive listing. */
data class ArchiveTreeNode(
    val name: String,
    val fullPath: String,
    val isDirectory: Boolean,
    val entry: ArchiveEntry? = null,
    val children: List<ArchiveTreeNode> = emptyList(),
    val totalUncompressedSize: Long = 0L,
    val fileCount: Int = 0,
)

/** Flat and hierarchical inspection result of an archive. */
data class ArchiveListing(
    val format: ArchiveFormat,
    val entries: List<ArchiveEntry>,
    val totalUncompressedSize: Long,
    val totalCompressedSize: Long,
    val isHeaderEncrypted: Boolean = false,
    val hasEncryptedEntries: Boolean = entries.any { it.isEncrypted },
    val rootTree: ArchiveTreeNode = ArchiveTreeBuilder.build(entries),
    val warnings: List<ArchiveWarning> = emptyList(),
)

/** Reasons an entry may be rejected or skipped by [SecurityGuards]. */
enum class UnsafeEntryReason {
    PATH_TRAVERSAL,
    ABSOLUTE_PATH,
    NUL_BYTE,
    SYMLINK,
    SPECIAL_ENTRY,
    SYMLINK_ESCAPE,
    INVALID_NAME,
}

/** Non-fatal security or format warning encountered during inspection or extraction. */
sealed interface ArchiveWarning {
    data class SuspiciousCompressionRatio(
        val entryPath: String,
        val uncompressedBytes: Long,
        val compressedBytes: Long,
        val ratio: Double,
    ) : ArchiveWarning

    data class SkippedUnsafeEntry(
        val entryPath: String,
        val reason: UnsafeEntryReason,
    ) : ArchiveWarning

    data class GeneralWarning(val code: String) : ArchiveWarning
}

/** Policy when an extracted file path already exists on disk. */
enum class ConflictPolicy {
    OVERWRITE,
    SKIP,
    AUTO_RENAME,
    FAIL,
    PROMPT,
}

/** Decision returned by [ConflictHandler] when [ConflictPolicy.PROMPT] is active. */
enum class ConflictDecision {
    OVERWRITE,
    SKIP,
    AUTO_RENAME,
    CANCEL,
}

/** Callback invoked when [ConflictPolicy.PROMPT] encounters an existing file. */
fun interface ConflictHandler {
    suspend fun onConflict(entry: ArchiveEntry, existingTarget: Path): ConflictDecision
}

/** Callback invoked when an entry exceeds [SecurityOptions.maxCompressionRatio]. Return true to continue. */
fun interface RatioWarningHandler {
    suspend fun shouldContinue(
        entry: ArchiveEntry,
        uncompressedBytes: Long,
        compressedBytes: Long,
        ratio: Double,
    ): Boolean
}

/** Provides available free disk bytes at the extraction destination path. */
fun interface FreeSpaceProvider {
    fun availableBytes(destination: Path): Long
}

/**
 * Callback invoked when an extraction requires more disk space than reported free.
 * Return true to continue anyway, or false to abort with [ArchiveError.InsufficientDiskSpace].
 */
fun interface InsufficientSpaceHandler {
    suspend fun shouldContinue(
        requiredBytes: Long,
        availableBytes: Long,
        entryPath: String?,
    ): Boolean
}

/** Cooperative cancellation token usable from both coroutine and non-coroutine callers. */
class CancellationToken {
    private val cancelled = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    val isCancelled: Boolean
        get() = cancelled.get()

    fun cancel() {
        if (cancelled.compareAndSet(false, true)) {
            for (listener in listeners) {
                runCatching { listener() }
            }
        }
    }

    fun onCancel(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        if (cancelled.get()) {
            runCatching { listener() }
        }
        return { listeners.remove(listener) }
    }
}

/** How [SecurityGuards] handles leading `/` or Windows drive/UNC prefixes in entry names. */
enum class AbsolutePathPolicy {
    REJECT,
    STRIP_ROOT,
}

/** How [SecurityGuards] responds to unsafe traversal/absolute paths. */
enum class UnsafePathPolicy {
    FAIL,
    SKIP_AND_REPORT,
}

/** How [SecurityGuards] handles symlinks and special filesystem entries inside an archive. */
enum class SymlinkPolicy {
    SKIP_AND_REPORT,
    FAIL,
}

/** Security limits and path policies enforced across all archive backends. */
data class SecurityOptions(
    val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    val maxEntryBytes: Long = Long.MAX_VALUE,
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val maxCompressionRatio: Double = DEFAULT_MAX_COMPRESSION_RATIO,
    val minBytesForRatioWarning: Long = DEFAULT_MIN_BYTES_FOR_RATIO_WARNING,
    val absolutePathPolicy: AbsolutePathPolicy = AbsolutePathPolicy.REJECT,
    val unsafePathPolicy: UnsafePathPolicy = UnsafePathPolicy.FAIL,
    val symlinkPolicy: SymlinkPolicy = SymlinkPolicy.SKIP_AND_REPORT,
    val sanitizeForWindows: Boolean = SecurityGuards.isWindowsHost(),
    val ratioWarningHandler: RatioWarningHandler? = null,
    val freeSpaceProvider: FreeSpaceProvider? = null,
    val insufficientSpaceHandler: InsufficientSpaceHandler? = null,
    val maxMemoryKb: Int? = null,
) {
    companion object {
        /** No fixed total-byte wall by default; extraction checks free disk space instead. */
        const val DEFAULT_MAX_TOTAL_BYTES: Long = Long.MAX_VALUE
        const val DEFAULT_MAX_ENTRIES: Int = 1_000_000
        const val DEFAULT_MAX_COMPRESSION_RATIO: Double = 100.0
        const val DEFAULT_MIN_BYTES_FOR_RATIO_WARNING: Long = 10L * 1024 * 1024
    }
}

/** Progress snapshot emitted during extract, test, and create operations. */
data class ExtractProgress(
    val entriesProcessed: Int,
    val totalEntries: Int,
    val bytesProcessed: Long,
    val totalExpectedBytes: Long,
    val currentEntryPath: String,
)

/** Listener notified with streaming progress updates. */
fun interface ProgressListener {
    fun onProgress(progress: ExtractProgress)
}

/** Options controlling archive extraction. */
class ExtractOptions(
    val password: CharArray? = null,
    val entryFilter: ((ArchiveEntry) -> Boolean)? = null,
    val smartExtract: Boolean = false,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
    val conflictHandler: ConflictHandler? = null,
    val preserveModificationTime: Boolean = true,
    val security: SecurityOptions = SecurityOptions(),
    val cancellationToken: CancellationToken? = null,
    val progressListener: ProgressListener? = null,
) {
    fun copy(
        password: CharArray? = this.password,
        entryFilter: ((ArchiveEntry) -> Boolean)? = this.entryFilter,
        smartExtract: Boolean = this.smartExtract,
        conflictPolicy: ConflictPolicy = this.conflictPolicy,
        conflictHandler: ConflictHandler? = this.conflictHandler,
        preserveModificationTime: Boolean = this.preserveModificationTime,
        security: SecurityOptions = this.security,
        cancellationToken: CancellationToken? = this.cancellationToken,
        progressListener: ProgressListener? = this.progressListener,
    ): ExtractOptions = ExtractOptions(
        password = password,
        entryFilter = entryFilter,
        smartExtract = smartExtract,
        conflictPolicy = conflictPolicy,
        conflictHandler = conflictHandler,
        preserveModificationTime = preserveModificationTime,
        security = security,
        cancellationToken = cancellationToken,
        progressListener = progressListener,
    )
}

/** Summary returned by a successful extraction. */
data class ExtractReport(
    val format: ArchiveFormat,
    val targetDirectory: Path,
    val extractedFiles: List<Path>,
    val createdDirectories: List<Path>,
    val skippedConflicts: List<String>,
    val skippedUnsafeEntries: List<ArchiveWarning.SkippedUnsafeEntry>,
    val warnings: List<ArchiveWarning>,
    val totalBytesWritten: Long,
    val smartExtractPlan: SmartExtractPlan? = null,
)

/** Reason chosen by [SmartExtractPlanner]. */
enum class SmartExtractReason {
    SINGLE_ROOT_DIRECTORY,
    SINGLE_ROOT_FILE,
    MULTI_TOP_LEVEL_ITEMS,
    EMPTY_ARCHIVE,
}

/** Planned destination layout computed by [SmartExtractPlanner]. */
data class SmartExtractPlan(
    val targetDirectory: Path,
    val usedSubfolder: Boolean,
    val reason: SmartExtractReason,
    val singleRootName: String?,
    val suggestedSubfolderName: String,
)

/** Compression strength preset when creating archives. */
enum class CompressionLevel {
    STORE,
    FAST,
    NORMAL,
    BEST,
}

/** Optional encryption configuration when creating an archive. */
sealed interface CreateEncryption {
    data object None : CreateEncryption

    class WinZipAes256(val password: CharArray) : CreateEncryption

    class SevenZipAes256(
        val password: CharArray,
        val encryptHeaders: Boolean = true,
    ) : CreateEncryption
}

/** Input file or directory to include in a newly created archive. */
data class CreateInput(
    val sourcePath: Path,
    val archivePath: String? = null,
)

/** Options controlling archive creation. */
data class CreateOptions(
    val format: ArchiveFormat,
    val compressionLevel: CompressionLevel = CompressionLevel.NORMAL,
    val encryption: CreateEncryption = CreateEncryption.None,
    val followSymlinks: Boolean = false,
    val cancellationToken: CancellationToken? = null,
    val progressListener: ProgressListener? = null,
)

/** Summary returned after creating an archive. */
data class CreateReport(
    val outputPath: Path,
    val format: ArchiveFormat,
    val entryCount: Int,
    val totalUncompressedBytes: Long,
    val archiveSizeBytes: Long,
)

/** Summary returned by archive integrity verification ([ArchiveEngine.test]). */
data class TestReport(
    val format: ArchiveFormat,
    val entriesVerified: Int,
    val totalBytesVerified: Long,
    val warnings: List<ArchiveWarning> = emptyList(),
)

/** Per-format runtime support flags reported by [ArchiveEngine.capabilities]. */
data class FormatCapability(
    val format: ArchiveFormat,
    val canExtract: Boolean,
    val canCreate: Boolean,
    val supportsEncryption: Boolean,
)

/** Runtime capability matrix of the archive engine. */
data class ArchiveCapabilities(
    val formats: Map<ArchiveFormat, FormatCapability>,
)

/** Structured, UI-agnostic errors returned by [ArchiveEngine]. */
sealed interface ArchiveError {
    data class UnsupportedFormat(
        val detectedFormat: ArchiveFormat? = null,
        val hint: String? = null,
    ) : ArchiveError

    data class NativeLibraryUnavailable(
        val format: ArchiveFormat,
        val platform: String,
        val detail: String? = null,
    ) : ArchiveError

    data class UnsupportedFeature(
        val feature: String,
        val format: ArchiveFormat? = null,
    ) : ArchiveError

    data class PasswordRequired(
        val headerEncrypted: Boolean = false,
        val entryPath: String? = null,
    ) : ArchiveError

    data class WrongPassword(val entryPath: String? = null) : ArchiveError

    data class AuthenticationFailed(val entryPath: String) : ArchiveError

    data class CorruptArchive(
        val detail: String,
        val entryPath: String? = null,
    ) : ArchiveError

    data class SecurityViolation(
        val entryPath: String,
        val reason: UnsafeEntryReason,
    ) : ArchiveError

    data class QuotaExceeded(
        val bytesWritten: Long,
        val limitBytes: Long,
        val entryPath: String? = null,
    ) : ArchiveError

    data class InsufficientDiskSpace(
        val requiredBytes: Long,
        val availableBytes: Long,
        val entryPath: String? = null,
    ) : ArchiveError

    data class SuspiciousCompressionRatio(
        val entryPath: String,
        val ratio: Double,
    ) : ArchiveError

    data class EntryLimitExceeded(
        val entryCount: Int,
        val limit: Int,
    ) : ArchiveError

    data class MemoryLimitExceeded(
        val requiredKb: Int? = null,
        val limitKb: Int? = null,
        val entryPath: String? = null,
    ) : ArchiveError

    data class TargetExists(val targetPath: Path) : ArchiveError

    data object Cancelled : ArchiveError

    data class IoError(
        val message: String,
        val path: Path? = null,
    ) : ArchiveError
}

/** Result wrapper returned by all [ArchiveEngine] operations. */
sealed interface ArchiveResult<out T> {
    data class Success<T>(val value: T) : ArchiveResult<T>
    data class Failure(val error: ArchiveError) : ArchiveResult<Nothing>
}
