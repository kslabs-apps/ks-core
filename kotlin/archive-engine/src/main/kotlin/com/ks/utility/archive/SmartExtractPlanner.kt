package com.ks.utility.archive

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Computes Smart Extraction layout:
 * - Single root folder (or single root file) extracts directly into `baseDirectory` without creating
 *   redundant double-nested subfolders.
 * - Multiple top-level entries extract into an auto-created `<archive-name>/` subfolder inside
 *   `baseDirectory`.
 */
object SmartExtractPlanner {
    fun plan(
        archiveName: String,
        entries: List<ArchiveEntry>,
        baseDirectory: Path,
        security: SecurityOptions = SecurityOptions(),
        autoRenameSubfolder: Boolean = true,
    ): SmartExtractPlan {
        val rawStem = ArchiveDetector.stripArchiveExtension(archiveName).ifBlank { "extracted" }
        val sanitizedStem = if (security.sanitizeForWindows) {
            SecurityGuards.sanitizeWindowsSegment(rawStem)
        } else {
            rawStem.replace('/', '_').replace('\\', '_').ifBlank { "extracted" }
        }

        val meaningful = entries.filter { !isMacOsMetadataPath(it.path) }.ifEmpty { entries }
        if (meaningful.isEmpty()) {
            return SmartExtractPlan(
                targetDirectory = baseDirectory,
                usedSubfolder = false,
                reason = SmartExtractReason.EMPTY_ARCHIVE,
                singleRootName = null,
                suggestedSubfolderName = sanitizedStem,
            )
        }

        val topLevelItems = linkedSetOf<String>()
        var hasNestedOrDir = false
        for (entry in meaningful) {
            var trimmed = entry.path.replace('\\', '/').trimStart('/')
            while (trimmed.startsWith("./")) {
                trimmed = trimmed.removePrefix("./")
            }
            trimmed = trimmed.trimEnd('/')
            if (trimmed.isEmpty() || trimmed == ".") continue
            val slash = trimmed.indexOf('/')
            val first = if (slash >= 0) trimmed.substring(0, slash) else trimmed
            topLevelItems += first
            if (slash >= 0 || entry.isDirectory) {
                hasNestedOrDir = true
            }
        }

        if (topLevelItems.isEmpty()) {
            return SmartExtractPlan(
                targetDirectory = baseDirectory,
                usedSubfolder = false,
                reason = SmartExtractReason.EMPTY_ARCHIVE,
                singleRootName = null,
                suggestedSubfolderName = sanitizedStem,
            )
        }

        if (topLevelItems.size == 1) {
            val rootName = topLevelItems.first()
            val reason = if (hasNestedOrDir || meaningful.size > 1) {
                SmartExtractReason.SINGLE_ROOT_DIRECTORY
            } else {
                SmartExtractReason.SINGLE_ROOT_FILE
            }
            return SmartExtractPlan(
                targetDirectory = baseDirectory,
                usedSubfolder = false,
                reason = reason,
                singleRootName = rootName,
                suggestedSubfolderName = sanitizedStem,
            )
        }

        val subfolder = resolveSubfolderPath(baseDirectory, sanitizedStem, autoRenameSubfolder, security.sanitizeForWindows)
        return SmartExtractPlan(
            targetDirectory = subfolder,
            usedSubfolder = true,
            reason = SmartExtractReason.MULTI_TOP_LEVEL_ITEMS,
            singleRootName = null,
            suggestedSubfolderName = subfolder.fileName.toString(),
        )
    }

    private fun resolveSubfolderPath(
        baseDirectory: Path,
        stem: String,
        autoRenameSubfolder: Boolean,
        sanitizeForWindows: Boolean,
    ): Path {
        val candidate = baseDirectory.resolve(stem)
        if (!autoRenameSubfolder) return candidate
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return candidate
        if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
            val isEmpty = Files.list(candidate).use { !it.findFirst().isPresent }
            if (isEmpty) return candidate
        }
        return SecurityGuards.numberedAlternative(candidate, sanitizeForWindows)
    }

    private fun isMacOsMetadataPath(path: String): Boolean {
        val norm = path.replace('\\', '/').trimStart('/')
        return norm == "__MACOSX" || norm.startsWith("__MACOSX/")
    }
}
