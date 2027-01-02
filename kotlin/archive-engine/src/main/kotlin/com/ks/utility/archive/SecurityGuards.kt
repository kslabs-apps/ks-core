package com.ks.utility.archive

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.text.Normalizer
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking

/** Path canonicalization, Windows filename sanitization, symlink escape guard, and bomb quotas. */
object SecurityGuards {
    const val MAX_WINDOWS_SEGMENT_BYTES: Int = 200

    private val WINDOWS_RESERVED_STEMS = setOf("CON", "PRN", "AUX", "NUL")
    private val WINDOWS_INVALID_CHARS = setOf('/', '\\', ':', '<', '>', '"', '|', '?', '*')
    private val DRIVE_PREFIX = Regex("^[A-Za-z]:")

    fun isWindowsHost(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    /** Removes invisible bidirectional overrides/isolates and zero-width formatting marks except ZWJ/ZWNJ. */
    fun isInvisibleFormatChar(c: Char): Boolean = when (c.code) {
        0x061C, 0x180E, 0x200B, 0x200E, 0x200F, 0xFEFF -> true
        in 0x202A..0x202E -> true
        in 0x2060..0x2064 -> true
        in 0x2066..0x2069 -> true
        else -> false
    }

    /**
     * Sanitizes a single path segment for Windows NTFS/FAT safety (matching `ks-utility` Rust
     * `file_name` semantics): strips invisible format chars, replaces `< > : " / \ | ? *` and
     * ASCII control chars with `_`, trims trailing spaces/dots, guards Windows reserved stems
     * (`CON`, `PRN`, `AUX`, `NUL`, `COM1..9`, `LPT1..9` before the first dot), and bounds UTF-8
     * length while keeping the extension.
     */
    fun sanitizeWindowsSegment(raw: String, maxBytes: Int = MAX_WINDOWS_SEGMENT_BYTES): String {
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (isInvisibleFormatChar(ch)) continue
                when {
                    ch in WINDOWS_INVALID_CHARS -> append('_')
                    ch.code < 0x20 || ch.code == 0x7F -> append('_')
                    else -> append(ch)
                }
            }
        }
        var name = cleaned.trimEnd { it == ' ' || it == '.' }
        if (name.isEmpty() || name == "." || name == "..") {
            name = "_"
        }
        val dotIndex = name.indexOf('.')
        val stem = (if (dotIndex >= 0) name.substring(0, dotIndex) else name).trimEnd().uppercase()
        val isReserved = stem in WINDOWS_RESERVED_STEMS ||
            ((stem.startsWith("COM") || stem.startsWith("LPT")) && stem.length == 4 && stem[3] in '1'..'9')
        if (isReserved) {
            name = "_$name"
        }
        return truncateUtf8PreservingExtension(name, maxBytes)
    }

    internal sealed interface PathCheckResult {
        data class Safe(
            val relativePath: String,
            val targetPath: Path,
            val segments: List<String>,
        ) : PathCheckResult

        data object RootOnly : PathCheckResult

        data class Unsafe(
            val reason: UnsafeEntryReason,
            val rawEntryPath: String,
        ) : PathCheckResult
    }

    internal fun resolveSafePath(
        destinationReal: Path,
        rawEntryPath: String,
        options: SecurityOptions = SecurityOptions(),
    ): PathCheckResult {
        if ('\u0000' in rawEntryPath) {
            return PathCheckResult.Unsafe(UnsafeEntryReason.NUL_BYTE, rawEntryPath)
        }

        var working = rawEntryPath
        val startsWithUnc = working.startsWith("\\\\") || working.startsWith("//")
        val hasDrivePrefix = DRIVE_PREFIX.containsMatchIn(working)
        val startsWithSlash = working.startsWith('/') || working.startsWith('\\')

        if (startsWithUnc || hasDrivePrefix || startsWithSlash) {
            if (options.absolutePathPolicy == AbsolutePathPolicy.REJECT) {
                return PathCheckResult.Unsafe(UnsafeEntryReason.ABSOLUTE_PATH, rawEntryPath)
            }
            if (hasDrivePrefix) {
                working = working.substring(2)
            }
            working = working.trimStart('/', '\\')
        }

        val rawParts = working.split('/', '\\')
        val cleanSegments = mutableListOf<String>()
        for (rawPart in rawParts) {
            val withoutFormat = buildString(rawPart.length) {
                for (ch in rawPart) {
                    if (!isInvisibleFormatChar(ch)) append(ch)
                }
            }
            if (withoutFormat.isEmpty() || withoutFormat == ".") continue
            if (withoutFormat == ".." || withoutFormat.trimEnd(' ', '.') == "..") {
                return PathCheckResult.Unsafe(UnsafeEntryReason.PATH_TRAVERSAL, rawEntryPath)
            }
            val sanitized = if (options.sanitizeForWindows) {
                sanitizeWindowsSegment(withoutFormat)
            } else {
                withoutFormat.map { ch -> if (ch.code < 0x20 || ch.code == 0x7F) '_' else ch }.joinToString("")
            }
            if (sanitized.isEmpty() || sanitized == "." || sanitized == "..") {
                return PathCheckResult.Unsafe(UnsafeEntryReason.INVALID_NAME, rawEntryPath)
            }
            cleanSegments += sanitized
        }

        if (cleanSegments.isEmpty()) {
            return PathCheckResult.RootOnly
        }

        var candidate = destinationReal
        for (segment in cleanSegments) {
            candidate = candidate.resolve(segment)
        }
        val normalized = candidate.normalize()
        if (!normalized.startsWith(destinationReal) || normalized == destinationReal) {
            return PathCheckResult.Unsafe(UnsafeEntryReason.PATH_TRAVERSAL, rawEntryPath)
        }

        val symlinkEscape = checkExistingAncestorsForSymlink(destinationReal, cleanSegments)
        if (symlinkEscape != null) {
            return PathCheckResult.Unsafe(symlinkEscape, rawEntryPath)
        }

        return PathCheckResult.Safe(
            relativePath = cleanSegments.joinToString("/"),
            targetPath = normalized,
            segments = cleanSegments,
        )
    }

    internal sealed interface EntryNameCheck {
        data object Safe : EntryNameCheck
        data object RootOnly : EntryNameCheck
        data class Unsafe(val reason: UnsafeEntryReason) : EntryNameCheck
    }

    /**
     * The destination-free part of [resolveSafePath], for reads that never touch a file system
     * ([BoundedZipReader]): NUL bytes, absolute paths (per [SecurityOptions.absolutePathPolicy])
     * and `..` traversal are judged exactly as in extraction.
     */
    internal fun checkEntryName(rawEntryPath: String, options: SecurityOptions): EntryNameCheck {
        if ('\u0000' in rawEntryPath) return EntryNameCheck.Unsafe(UnsafeEntryReason.NUL_BYTE)
        var working = rawEntryPath
        val startsWithUnc = working.startsWith("\\\\") || working.startsWith("//")
        val hasDrivePrefix = DRIVE_PREFIX.containsMatchIn(working)
        val startsWithSlash = working.startsWith('/') || working.startsWith('\\')
        if (startsWithUnc || hasDrivePrefix || startsWithSlash) {
            if (options.absolutePathPolicy == AbsolutePathPolicy.REJECT) {
                return EntryNameCheck.Unsafe(UnsafeEntryReason.ABSOLUTE_PATH)
            }
            if (hasDrivePrefix) working = working.substring(2)
            working = working.trimStart('/', '\\')
        }
        var named = false
        for (rawPart in working.split('/', '\\')) {
            val part = rawPart.filterNot(::isInvisibleFormatChar)
            if (part.isEmpty() || part == ".") continue
            if (part == ".." || part.trimEnd(' ', '.') == "..") return EntryNameCheck.Unsafe(UnsafeEntryReason.PATH_TRAVERSAL)
            named = true
        }
        return if (named) EntryNameCheck.Safe else EntryNameCheck.RootOnly
    }

    internal fun checkExistingAncestorsForSymlink(destinationReal: Path, segments: List<String>): UnsafeEntryReason? {
        var current = destinationReal
        for (segment in segments) {
            current = current.resolve(segment)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current)) {
                    return UnsafeEntryReason.SYMLINK_ESCAPE
                }
                val real = current.toRealPath(LinkOption.NOFOLLOW_LINKS)
                if (!real.startsWith(destinationReal)) {
                    return UnsafeEntryReason.SYMLINK_ESCAPE
                }
            }
        }
        return null
    }

    internal fun createDirectoriesSafely(
        destinationReal: Path,
        segments: List<String>,
        onDirectoryCreated: ((Path) -> Unit)? = null,
    ): UnsafeEntryReason? {
        var current = destinationReal
        for (segment in segments) {
            current = current.resolve(segment)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current)) {
                    return UnsafeEntryReason.SYMLINK_ESCAPE
                }
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("Cannot create directory because a file already exists at $current")
                }
                val real = current.toRealPath(LinkOption.NOFOLLOW_LINKS)
                if (!real.startsWith(destinationReal)) {
                    return UnsafeEntryReason.SYMLINK_ESCAPE
                }
            } else {
                Files.createDirectory(current)
                val real = current.toRealPath(LinkOption.NOFOLLOW_LINKS)
                if (!real.startsWith(destinationReal)) {
                    return UnsafeEntryReason.SYMLINK_ESCAPE
                }
                onDirectoryCreated?.invoke(current)
            }
        }
        return null
    }

    /** The first free "name (n).ext"; [isTaken] knows names that are given away but not written yet. */
    internal fun numberedAlternative(target: Path, sanitizeForWindows: Boolean, isTaken: (Path) -> Boolean = { false }): Path {
        val parent = target.parent ?: Path.of(".")
        val fileName = target.fileName.toString()
        val (stem, ext) = splitExtension(fileName)
        for (n in 1..9999) {
            val suffix = " ($n)"
            val candidateName = if (sanitizeForWindows) {
                val stemRoom = (MAX_WINDOWS_SEGMENT_BYTES - suffix.toByteArray(Charsets.UTF_8).size - ext.toByteArray(Charsets.UTF_8).size).coerceAtLeast(1)
                truncateUtf8(stem, stemRoom) + suffix + ext
            } else {
                "$stem$suffix$ext"
            }
            val candidate = parent.resolve(candidateName)
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) && !isTaken(candidate)) {
                return candidate
            }
        }
        throw IOException("No free filename left for $fileName")
    }

    /**
     * The path as a disk that ignores case and Unicode form would compare it (the Mac's and Windows' own).
     * Two paths with different keys are different files everywhere.
     */
    internal fun sameFileKey(path: Path): String =
        Normalizer.normalize(path.toString(), Normalizer.Form.NFC).uppercase(Locale.ROOT).lowercase(Locale.ROOT)

    internal fun usableDiskBytes(destination: Path): Long = try {
        Files.getFileStore(destination).usableSpace
    } catch (_: IOException) {
        Long.MAX_VALUE
    }

    internal fun splitExtension(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
    }

    private fun truncateUtf8PreservingExtension(name: String, maxBytes: Int): String {
        val utf8 = name.toByteArray(Charsets.UTF_8)
        if (utf8.size <= maxBytes) return name
        val (stem, ext) = splitExtension(name)
        val extBytes = ext.toByteArray(Charsets.UTF_8)
        val keptExt = if (extBytes.size < maxBytes / 2) ext else ""
        val keptExtBytes = if (keptExt.isEmpty()) 0 else extBytes.size
        val stemBudget = (maxBytes - keptExtBytes).coerceAtLeast(1)
        return truncateUtf8(stem, stemBudget) + keptExt
    }

    private fun truncateUtf8(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val sb = StringBuilder(text.length)
        var used = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val charCount = Character.charCount(cp)
            val chunk = text.substring(i, i + charCount)
            val bytes = chunk.toByteArray(Charsets.UTF_8).size
            if (used + bytes > maxBytes) break
            sb.append(chunk)
            used += bytes
            i += charCount
        }
        return sb.toString().ifEmpty { "_" }
    }
}

internal class QuotaTracker(
    private val security: SecurityOptions,
    private val cancellationToken: CancellationToken?,
    private val coroutineContext: CoroutineContext,
    private val diskSpaceTarget: Path? = null,
    private val expectedTotalBytes: Long = -1L,
) {
    var totalBytesWritten: Long = 0L
        private set
    var entryCount: Int = 0
        private set
    val warnings = mutableListOf<ArchiveWarning>()
    private val ratioCheckedForCurrentEntry = mutableSetOf<String>()
    private var preFlightChecked: Boolean = false
    private var spaceConfirmed: Boolean = false
    private var spaceCheckedOnce: Boolean = false
    private var cachedAvailableBytes: Long = Long.MAX_VALUE
    private var bytesSinceSpaceCheck: Long = 0L

    private fun queryAvailableBytes(): Long {
        val target = diskSpaceTarget ?: return Long.MAX_VALUE
        val provided = security.freeSpaceProvider?.availableBytes(target) ?: SecurityGuards.usableDiskBytes(target)
        return provided.coerceAtLeast(0L)
    }

    suspend fun checkPreFlightDiskSpace(): ArchiveError? {
        if (preFlightChecked) return null
        preFlightChecked = true
        if (diskSpaceTarget == null || spaceConfirmed) return null
        val available = queryAvailableBytes()
        cachedAvailableBytes = available
        spaceCheckedOnce = true
        bytesSinceSpaceCheck = 0L
        if (expectedTotalBytes > 0L && available < expectedTotalBytes) {
            val proceed = security.insufficientSpaceHandler?.shouldContinue(
                requiredBytes = expectedTotalBytes,
                availableBytes = available,
                entryPath = null,
            ) == true
            if (proceed) {
                spaceConfirmed = true
                return null
            }
            return ArchiveError.InsufficientDiskSpace(expectedTotalBytes, available, null)
        }
        return null
    }

    private suspend fun checkStreamingDiskSpace(entryPath: String, deltaBytes: Long): ArchiveError? {
        if (diskSpaceTarget == null || spaceConfirmed) return null
        val shouldQuery = !spaceCheckedOnce ||
            bytesSinceSpaceCheck >= SPACE_RECHECK_INTERVAL_BYTES ||
            (cachedAvailableBytes != Long.MAX_VALUE && deltaBytes > cachedAvailableBytes - bytesSinceSpaceCheck)
        if (shouldQuery) {
            cachedAvailableBytes = queryAvailableBytes()
            spaceCheckedOnce = true
            bytesSinceSpaceCheck = 0L
        }
        val remainingExpected = if (expectedTotalBytes > 0L) {
            (expectedTotalBytes - totalBytesWritten).coerceAtLeast(deltaBytes)
        } else {
            deltaBytes
        }
        val needed = maxOf(deltaBytes, remainingExpected)
        if (cachedAvailableBytes < needed) {
            val proceed = security.insufficientSpaceHandler?.shouldContinue(
                requiredBytes = needed,
                availableBytes = cachedAvailableBytes,
                entryPath = entryPath,
            ) == true
            if (proceed) {
                spaceConfirmed = true
                return null
            }
            return ArchiveError.InsufficientDiskSpace(needed, cachedAvailableBytes, entryPath)
        }
        bytesSinceSpaceCheck += deltaBytes
        return null
    }

    private fun checkStreamingDiskSpaceBlocking(entryPath: String, deltaBytes: Long): ArchiveError? {
        if (diskSpaceTarget == null || spaceConfirmed) return null
        val shouldQuery = !spaceCheckedOnce ||
            bytesSinceSpaceCheck >= SPACE_RECHECK_INTERVAL_BYTES ||
            (cachedAvailableBytes != Long.MAX_VALUE && deltaBytes > cachedAvailableBytes - bytesSinceSpaceCheck)
        if (shouldQuery) {
            cachedAvailableBytes = queryAvailableBytes()
            spaceCheckedOnce = true
            bytesSinceSpaceCheck = 0L
        }
        val remainingExpected = if (expectedTotalBytes > 0L) {
            (expectedTotalBytes - totalBytesWritten).coerceAtLeast(deltaBytes)
        } else {
            deltaBytes
        }
        val needed = maxOf(deltaBytes, remainingExpected)
        if (cachedAvailableBytes < needed) {
            val handler = security.insufficientSpaceHandler
            val proceed = handler != null && runBlocking {
                handler.shouldContinue(needed, cachedAvailableBytes, entryPath)
            }
            if (proceed) {
                spaceConfirmed = true
                return null
            }
            return ArchiveError.InsufficientDiskSpace(needed, cachedAvailableBytes, entryPath)
        }
        bytesSinceSpaceCheck += deltaBytes
        return null
    }

    fun checkCancelled(): ArchiveError? {
        if (cancellationToken?.isCancelled == true) return ArchiveError.Cancelled
        return try {
            coroutineContext.ensureActive()
            null
        } catch (_: CancellationException) {
            ArchiveError.Cancelled
        }
    }

    fun checkNextEntry(): ArchiveError? {
        checkCancelled()?.let { return it }
        entryCount += 1
        if (entryCount > security.maxEntries) {
            return ArchiveError.EntryLimitExceeded(entryCount, security.maxEntries)
        }
        return null
    }

    suspend fun onBytesDecompressed(
        entry: ArchiveEntry,
        deltaBytes: Long,
        entryBytesSoFar: Long,
        entryCompressedSize: Long,
    ): ArchiveError? {
        checkCancelled()?.let { return it }
        if (deltaBytes < 0) return ArchiveError.CorruptArchive("Negative byte count", entry.path)
        if (entryBytesSoFar > security.maxEntryBytes) {
            return ArchiveError.QuotaExceeded(entryBytesSoFar, security.maxEntryBytes, entry.path)
        }
        if (totalBytesWritten > security.maxTotalBytes - deltaBytes) {
            return ArchiveError.QuotaExceeded(totalBytesWritten + deltaBytes, security.maxTotalBytes, entry.path)
        }
        checkStreamingDiskSpace(entry.path, deltaBytes)?.let { return it }
        totalBytesWritten += deltaBytes

        if (entryCompressedSize > 0L &&
            entryBytesSoFar >= security.minBytesForRatioWarning &&
            entry.path !in ratioCheckedForCurrentEntry
        ) {
            val ratio = entryBytesSoFar.toDouble() / entryCompressedSize.toDouble()
            if (ratio > security.maxCompressionRatio) {
                ratioCheckedForCurrentEntry += entry.path
                warnings += ArchiveWarning.SuspiciousCompressionRatio(
                    entryPath = entry.path,
                    uncompressedBytes = entryBytesSoFar,
                    compressedBytes = entryCompressedSize,
                    ratio = ratio,
                )
                val handler = security.ratioWarningHandler
                if (handler != null && !handler.shouldContinue(entry, entryBytesSoFar, entryCompressedSize, ratio)) {
                    return ArchiveError.SuspiciousCompressionRatio(entry.path, ratio)
                }
            }
        }
        return null
    }

    /**
     * Non-suspending quota check for JNI streaming callbacks (such as UnRAR `UCM_PROCESSDATA`).
     * Only bridges into `runBlocking` if a suspending [RatioWarningHandler] is actually triggered.
     */
    fun onBytesDecompressedBlocking(
        entry: ArchiveEntry,
        deltaBytes: Long,
        entryBytesSoFar: Long,
        entryCompressedSize: Long,
    ): ArchiveError? {
        checkCancelled()?.let { return it }
        if (deltaBytes < 0) return ArchiveError.CorruptArchive("Negative byte count", entry.path)
        if (entryBytesSoFar > security.maxEntryBytes) {
            return ArchiveError.QuotaExceeded(entryBytesSoFar, security.maxEntryBytes, entry.path)
        }
        if (totalBytesWritten > security.maxTotalBytes - deltaBytes) {
            return ArchiveError.QuotaExceeded(totalBytesWritten + deltaBytes, security.maxTotalBytes, entry.path)
        }
        checkStreamingDiskSpaceBlocking(entry.path, deltaBytes)?.let { return it }
        totalBytesWritten += deltaBytes

        if (entryCompressedSize > 0L &&
            entryBytesSoFar >= security.minBytesForRatioWarning &&
            entry.path !in ratioCheckedForCurrentEntry
        ) {
            val ratio = entryBytesSoFar.toDouble() / entryCompressedSize.toDouble()
            if (ratio > security.maxCompressionRatio) {
                ratioCheckedForCurrentEntry += entry.path
                warnings += ArchiveWarning.SuspiciousCompressionRatio(
                    entryPath = entry.path,
                    uncompressedBytes = entryBytesSoFar,
                    compressedBytes = entryCompressedSize,
                    ratio = ratio,
                )
                val handler = security.ratioWarningHandler
                if (handler != null) {
                    val proceed = runBlocking {
                        handler.shouldContinue(entry, entryBytesSoFar, entryCompressedSize, ratio)
                    }
                    if (!proceed) {
                        return ArchiveError.SuspiciousCompressionRatio(entry.path, ratio)
                    }
                }
            }
        }
        return null
    }

    companion object {
        private const val SPACE_RECHECK_INTERVAL_BYTES: Long = 16L * 1024 * 1024
    }
}
