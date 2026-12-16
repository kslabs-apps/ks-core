package com.ks.utility.archive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal data class CollectedInputItem(
    val sourcePath: Path?,
    val archivePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

internal object CreateInputHelper {
    fun collect(inputs: List<CreateInput>, followSymlinks: Boolean): List<CollectedInputItem> {
        val out = mutableListOf<CollectedInputItem>()
        val linkOpts = if (followSymlinks) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)
        for (input in inputs) {
            val src = input.sourcePath.toAbsolutePath().normalize()
            if (!Files.exists(src, *linkOpts)) {
                throw IOException("Input path does not exist: $src")
            }
            if (!followSymlinks && Files.isSymbolicLink(src)) continue
            val rootEntryName = (input.archivePath ?: src.fileName.toString())
                .replace('\\', '/')
                .trim('/')
            if (rootEntryName.isEmpty()) continue

            if (Files.isDirectory(src, *linkOpts)) {
                val options = if (followSymlinks) setOf(FileVisitOption.FOLLOW_LINKS) else emptySet()
                Files.walkFileTree(src, options, Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (!followSymlinks && attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        val rel = src.relativize(dir).toString().replace('\\', '/').trim('/')
                        val archiveDirPath = if (rel.isEmpty()) "$rootEntryName/" else "$rootEntryName/$rel/"
                        out += CollectedInputItem(
                            sourcePath = null,
                            archivePath = archiveDirPath,
                            isDirectory = true,
                            sizeBytes = 0L,
                            lastModifiedMs = attrs.lastModifiedTime().toMillis(),
                        )
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (!followSymlinks && attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                        if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                        val rel = src.relativize(file).toString().replace('\\', '/').trim('/')
                        val archiveFilePath = if (rel.isEmpty()) rootEntryName else "$rootEntryName/$rel"
                        out += CollectedInputItem(
                            sourcePath = file,
                            archivePath = archiveFilePath,
                            isDirectory = false,
                            sizeBytes = attrs.size(),
                            lastModifiedMs = attrs.lastModifiedTime().toMillis(),
                        )
                        return FileVisitResult.CONTINUE
                    }
                })
            } else if (Files.isRegularFile(src, *linkOpts)) {
                val attrs = Files.readAttributes(src, BasicFileAttributes::class.java, *linkOpts)
                out += CollectedInputItem(
                    sourcePath = src,
                    archivePath = rootEntryName,
                    isDirectory = false,
                    sizeBytes = attrs.size(),
                    lastModifiedMs = attrs.lastModifiedTime().toMillis(),
                )
            }
        }
        return out
    }

    suspend fun checkCancelled(options: CreateOptions): ArchiveError? {
        if (options.cancellationToken?.isCancelled == true) return ArchiveError.Cancelled
        return try {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: CancellationException) {
            ArchiveError.Cancelled
        }
    }
}
