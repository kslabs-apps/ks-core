package com.ks.utility.archive

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.zip.CRC32
import kotlin.coroutines.CoroutineContext

internal class ExtractionSession(
    private val format: ArchiveFormat,
    val destinationReal: Path,
    val options: ExtractOptions,
    private val smartPlan: SmartExtractPlan?,
    private val totalEntriesHint: Int,
    private val totalExpectedBytesHint: Long,
    coroutineContext: CoroutineContext,
    checkDiskSpace: Boolean = false,
    private val originCollector: OriginMarkCollector = OriginMarkCollector.NONE,
) {
    val quota = QuotaTracker(
        security = options.security,
        cancellationToken = options.cancellationToken,
        coroutineContext = coroutineContext,
        diskSpaceTarget = if (checkDiskSpace) destinationReal else null,
        expectedTotalBytes = totalExpectedBytesHint,
    )
    val extractedFiles = mutableListOf<Path>()
    val createdDirectories = mutableListOf<Path>()
    val skippedConflicts = mutableListOf<String>()
    val skippedUnsafeEntries = mutableListOf<ArchiveWarning.SkippedUnsafeEntry>()

    private var entriesProcessed: Int = 0

    /** Names promised to entries that a reader has prepared but not written yet ([SecurityGuards.sameFileKey]). */
    private val promised = HashSet<String>()

    fun promise(target: Path) {
        promised += SecurityGuards.sameFileKey(target)
    }

    fun promisesKept() = promised.clear()

    /** Whether [entry] would land on, or inside, a file that is promised but not on the disk yet. */
    fun waitsForPromised(entry: ArchiveEntry): Boolean {
        if (promised.isEmpty()) return false
        val safe = SecurityGuards.resolveSafePath(destinationReal, entry.path, options.security) as? SecurityGuards.PathCheckResult.Safe
        var path = safe?.targetPath
        while (path != null && path != destinationReal) {
            if (SecurityGuards.sameFileKey(path) in promised) return true
            path = path.parent
        }
        return false
    }

    private fun freeNameBeside(target: Path): Path =
        SecurityGuards.numberedAlternative(target, options.security.sanitizeForWindows) { SecurityGuards.sameFileKey(it) in promised }

    sealed interface PrepareOutcome {
        data object SkipEntry : PrepareOutcome
        data class ExtractToFile(val targetPath: Path) : PrepareOutcome
        data class Abort(val error: ArchiveError) : PrepareOutcome
    }

    suspend fun prepareEntry(entry: ArchiveEntry): PrepareOutcome {
        quota.checkNextEntry()?.let { return PrepareOutcome.Abort(it) }
        quota.checkPreFlightDiskSpace()?.let { return PrepareOutcome.Abort(it) }

        if (entry.isSymlink || entry.isSpecialEntry) {
            val reason = if (entry.isSymlink) UnsafeEntryReason.SYMLINK else UnsafeEntryReason.SPECIAL_ENTRY
            return when (options.security.symlinkPolicy) {
                SymlinkPolicy.SKIP_AND_REPORT -> {
                    skippedUnsafeEntries += ArchiveWarning.SkippedUnsafeEntry(entry.path, reason)
                    PrepareOutcome.SkipEntry
                }
                SymlinkPolicy.FAIL -> PrepareOutcome.Abort(ArchiveError.SecurityViolation(entry.path, reason))
            }
        }

        val resolved = when (val check = SecurityGuards.resolveSafePath(destinationReal, entry.path, options.security)) {
            SecurityGuards.PathCheckResult.RootOnly -> return PrepareOutcome.SkipEntry
            is SecurityGuards.PathCheckResult.Unsafe -> {
                return when (options.security.unsafePathPolicy) {
                    UnsafePathPolicy.FAIL -> PrepareOutcome.Abort(ArchiveError.SecurityViolation(check.rawEntryPath, check.reason))
                    UnsafePathPolicy.SKIP_AND_REPORT -> {
                        skippedUnsafeEntries += ArchiveWarning.SkippedUnsafeEntry(check.rawEntryPath, check.reason)
                        PrepareOutcome.SkipEntry
                    }
                }
            }
            is SecurityGuards.PathCheckResult.Safe -> check
        }

        if (entry.isDirectory) {
            val dirViolation = SecurityGuards.createDirectoriesSafely(destinationReal, resolved.segments, originCollector::recordDirectory)
            if (dirViolation != null) {
                return PrepareOutcome.Abort(ArchiveError.SecurityViolation(entry.path, dirViolation))
            }
            createdDirectories.add(resolved.targetPath)
            entriesProcessed++
            emitProgress(entry.path)
            return PrepareOutcome.SkipEntry
        }

        val parentSegments = resolved.segments.dropLast(1)
        if (parentSegments.isNotEmpty()) {
            val parentViolation = SecurityGuards.createDirectoriesSafely(destinationReal, parentSegments, originCollector::recordDirectory)
            if (parentViolation != null) {
                return PrepareOutcome.Abort(ArchiveError.SecurityViolation(entry.path, parentViolation))
            }
        }

        return resolveConflict(entry, resolved.targetPath)
    }

    private suspend fun resolveConflict(entry: ArchiveEntry, initialTarget: Path): PrepareOutcome {
        if (!Files.exists(initialTarget, LinkOption.NOFOLLOW_LINKS)) {
            return PrepareOutcome.ExtractToFile(initialTarget)
        }
        if (Files.isSymbolicLink(initialTarget)) {
            return PrepareOutcome.Abort(ArchiveError.SecurityViolation(entry.path, UnsafeEntryReason.SYMLINK_ESCAPE))
        }
        if (Files.isDirectory(initialTarget, LinkOption.NOFOLLOW_LINKS)) {
            return when (options.conflictPolicy) {
                ConflictPolicy.AUTO_RENAME -> PrepareOutcome.ExtractToFile(
                    freeNameBeside(initialTarget),
                )
                ConflictPolicy.SKIP -> {
                    skippedConflicts += entry.path
                    PrepareOutcome.SkipEntry
                }
                ConflictPolicy.FAIL -> PrepareOutcome.Abort(ArchiveError.TargetExists(initialTarget))
                ConflictPolicy.OVERWRITE -> PrepareOutcome.Abort(ArchiveError.TargetExists(initialTarget))
                ConflictPolicy.PROMPT -> handlePromptConflict(entry, initialTarget)
            }
        }

        return when (options.conflictPolicy) {
            ConflictPolicy.OVERWRITE -> PrepareOutcome.ExtractToFile(initialTarget)
            ConflictPolicy.SKIP -> {
                skippedConflicts += entry.path
                PrepareOutcome.SkipEntry
            }
            ConflictPolicy.AUTO_RENAME -> PrepareOutcome.ExtractToFile(
                freeNameBeside(initialTarget),
            )
            ConflictPolicy.FAIL -> PrepareOutcome.Abort(ArchiveError.TargetExists(initialTarget))
            ConflictPolicy.PROMPT -> handlePromptConflict(entry, initialTarget)
        }
    }

    private suspend fun handlePromptConflict(entry: ArchiveEntry, existingTarget: Path): PrepareOutcome {
        val handler = options.conflictHandler
            ?: return PrepareOutcome.Abort(ArchiveError.TargetExists(existingTarget))
        return when (handler.onConflict(entry, existingTarget)) {
            ConflictDecision.OVERWRITE -> {
                if (Files.isDirectory(existingTarget, LinkOption.NOFOLLOW_LINKS)) {
                    PrepareOutcome.Abort(ArchiveError.TargetExists(existingTarget))
                } else {
                    PrepareOutcome.ExtractToFile(existingTarget)
                }
            }
            ConflictDecision.SKIP -> {
                skippedConflicts += entry.path
                PrepareOutcome.SkipEntry
            }
            ConflictDecision.AUTO_RENAME -> PrepareOutcome.ExtractToFile(
                freeNameBeside(existingTarget),
            )
            ConflictDecision.CANCEL -> PrepareOutcome.Abort(ArchiveError.Cancelled)
        }
    }

    /**
     * Streams [input] into a sibling temp file, verifying quota, cancellation, and optional [expectedCrc32],
     * then atomically promotes to [targetPath]. Any error or cancellation deletes the temp file cleanly.
     */
    suspend fun writeStreamToTarget(
        entry: ArchiveEntry,
        targetPath: Path,
        input: InputStream,
        expectedCrc32: Long? = null,
    ): ArchiveError? {
        val parent = targetPath.parent ?: destinationReal
        val tempFile = Files.createTempFile(parent, ".ks-part-", ".tmp")
        var promoted = false
        try {
            val crc = if (expectedCrc32 != null) CRC32() else null
            val buffer = ByteArray(64 * 1024)
            var entryBytes = 0L
            Files.newOutputStream(tempFile).use { out ->
                while (true) {
                    quota.checkCancelled()?.let { return it }
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    entryBytes += read
                    quota.onBytesDecompressed(entry, read.toLong(), entryBytes, entry.compressedSize)?.let { return it }
                    crc?.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                    emitProgress(entry.path)
                }
            }
            if (crc != null && expectedCrc32 != null && crc.value != expectedCrc32) {
                return ArchiveError.CorruptArchive("CRC-32 mismatch", entry.path)
            }
            if (Files.isSymbolicLink(targetPath)) {
                return ArchiveError.SecurityViolation(entry.path, UnsafeEntryReason.SYMLINK_ESCAPE)
            }
            Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING)
            promoted = true
            originCollector.recordFile(targetPath)
            if (options.preserveModificationTime) {
                entry.lastModifiedEpochMs?.let { mtime ->
                    runCatching { Files.setLastModifiedTime(targetPath, FileTime.fromMillis(mtime)) }
                }
            }
            extractedFiles.add(targetPath)
            entriesProcessed++
            emitProgress(entry.path)
            return null
        } finally {
            if (!promoted) {
                runCatching { Files.deleteIfExists(tempFile) }
            }
        }
    }

    /** Consumes [input] completely without writing to disk, checking quota, cancellation, and CRC. */
    suspend fun testStream(
        entry: ArchiveEntry,
        input: InputStream,
        expectedCrc32: Long? = null,
    ): ArchiveError? {
        val crc = if (expectedCrc32 != null) CRC32() else null
        val buffer = ByteArray(64 * 1024)
        var entryBytes = 0L
        while (true) {
            quota.checkCancelled()?.let { return it }
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            entryBytes += read
            quota.onBytesDecompressed(entry, read.toLong(), entryBytes, entry.compressedSize)?.let { return it }
            crc?.update(buffer, 0, read)
            emitProgress(entry.path)
        }
        if (crc != null && expectedCrc32 != null && crc.value != expectedCrc32) {
            return ArchiveError.CorruptArchive("CRC-32 mismatch", entry.path)
        }
        entriesProcessed++
        emitProgress(entry.path)
        return null
    }

    fun markDirectoryTested(entryPath: String) {
        entriesProcessed++
        emitProgress(entryPath)
    }

    fun markExtractedFile(targetPath: Path, entryPath: String) {
        originCollector.recordFile(targetPath)
        extractedFiles.add(targetPath)
        entriesProcessed++
        emitProgress(entryPath)
    }

    fun recordOriginFile(targetPath: Path) {
        originCollector.recordFile(targetPath)
    }

    fun markFileTested(entryPath: String) {
        entriesProcessed++
        emitProgress(entryPath)
    }

    fun emitProgress(currentPath: String) {
        options.progressListener?.onProgress(
            ExtractProgress(
                entriesProcessed = entriesProcessed,
                totalEntries = totalEntriesHint,
                bytesProcessed = quota.totalBytesWritten,
                totalExpectedBytes = totalExpectedBytesHint,
                currentEntryPath = currentPath,
            ),
        )
    }

    fun buildReport(): ExtractReport {
        val allWarnings = (quota.warnings + skippedUnsafeEntries).distinct()
        return ExtractReport(
            format = format,
            targetDirectory = destinationReal,
            extractedFiles = extractedFiles.toList(),
            createdDirectories = createdDirectories.toList(),
            skippedConflicts = skippedConflicts.toList(),
            skippedUnsafeEntries = skippedUnsafeEntries.toList(),
            warnings = allWarnings,
            totalBytesWritten = quota.totalBytesWritten,
            smartExtractPlan = smartPlan,
        )
    }
}

internal object DestinationHelper {
    fun prepareRealDirectory(destination: Path, onCreated: ((Path) -> Unit)? = null): Path {
        val abs = destination.toAbsolutePath().normalize()
        if (!Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) {
            if (onCreated != null) {
                val created = ArrayList<Path>()
                var cursor: Path? = abs
                while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                    created.add(cursor)
                    cursor = cursor.parent
                }
                Files.createDirectories(abs)
                for (path in created.asReversed()) {
                    onCreated(path)
                }
            } else {
                Files.createDirectories(abs)
            }
        } else if (Files.isSymbolicLink(abs)) {
            throw IOException("Destination directory cannot be a symlink: $abs")
        } else if (!Files.isDirectory(abs)) {
            throw IOException("Destination exists and is not a directory: $abs")
        }
        return abs.toRealPath()
    }
}
