package com.ks.utility.file

import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.CreateInput
import com.ks.utility.archive.CreateOptions
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FileEngineFacadeTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun delegatesArchiveOperationsToArchiveEngine() = runTest {
        val srcFile = tempDir.resolve("hello.txt")
        Files.writeString(srcFile, "hello archive delegation")
        val zipOut = tempDir.resolve("bundle.zip")

        val created = FileEngine.createArchive(
            zipOut,
            listOf(CreateInput(srcFile, "docs/hello.txt")),
            CreateOptions(format = ArchiveFormat.ZIP),
        )
        assertIs<ArchiveResult.Success<*>>(created)
        assertEquals(ArchiveFormat.ZIP, FileEngine.detectArchive(zipOut)?.format)

        val listing = assertIs<ArchiveResult.Success<*>>(FileEngine.listArchive(ArchiveSource.File(zipOut)))
        val extractDir = tempDir.resolve("out")
        val extracted = assertIs<ArchiveResult.Success<*>>(
            FileEngine.extractArchive(ArchiveSource.File(zipOut), extractDir),
        )
        assertTrue(Files.isRegularFile(extractDir.resolve("docs/hello.txt")))
        assertEquals("hello archive delegation", Files.readString(extractDir.resolve("docs/hello.txt")))
        assertTrue(FileEngine.archiveCapabilities().formats.containsKey(ArchiveFormat.ZIP))
        assertIs<ArchiveResult.Success<*>>(FileEngine.testArchive(ArchiveSource.File(zipOut)))
        assertEquals(listOf(zipOut), FileEngine.discoverArchiveVolumes(zipOut))
        assertTrue(listing.value != null && extracted.value != null)
    }

    @Test
    fun atomicWritesPreserveOriginalOnFailureAndLeaveNoTempFiles() {
        val target = tempDir.resolve("sub/config.json")
        assertIs<FileResult.Success<Path>>(FileEngine.writeBytesAtomically(target, """{"v":1}""".toByteArray()))
        assertEquals("""{"v":1}""", Files.readString(target))

        val failed = FileEngine.writeAtomically(target) { out ->
            out.write("""{"v":2""".toByteArray())
            throw IOException("simulated disk error")
        }
        assertIs<FileResult.Failure>(failed)
        assertEquals("""{"v":1}""", Files.readString(target))

        val entries = Files.list(target.parent).use { it.toList() }
        assertEquals(listOf(target), entries)
    }

    @Test
    fun directoryTraversalHandlesSymlinkLoopsAndOutsideEscapesSafely() {
        val root = Files.createDirectory(tempDir.resolve("root"))
        val sub = Files.createDirectory(root.resolve("sub"))
        val fileA = Files.writeString(root.resolve("a.txt"), "A")
        val fileB = Files.writeString(sub.resolve("b.txt"), "B")
        val outsideDir = Files.createDirectory(tempDir.resolve("outside"))
        Files.writeString(outsideDir.resolve("secret.txt"), "secret")

        val symlinkCreated = runCatching {
            Files.createSymbolicLink(sub.resolve("loop"), root)
            Files.createSymbolicLink(sub.resolve("escape"), outsideDir)
            true
        }.getOrDefault(false)
        assumeTrue(symlinkCreated, "Symbolic links require permission on this host")

        // 1. Default (followSymlinks = false): records symlink entries without descending into loop or outside
        val noFollow = assertIs<FileResult.Success<List<TraversedEntry>>>(
            FileEngine.walkDirectorySafely(root, followSymlinks = false),
        ).value
        val paths = noFollow.map { it.relativePath }.toSet()
        assertTrue("a.txt" in paths)
        assertTrue("sub/b.txt" in paths)
        assertFalse("sub/escape/secret.txt" in paths)
        assertTrue(noFollow.any { it.relativePath == "sub/loop" && it.isSymbolicLink })

        // 2. With followSymlinks = true: cycle detection stops infinite loop and containment blocks outsideDir
        val followed = assertIs<FileResult.Success<List<TraversedEntry>>>(
            FileEngine.walkDirectorySafely(root, followSymlinks = true),
        ).value
        val followedPaths = followed.map { it.relativePath }
        assertTrue("a.txt" in followedPaths)
        assertTrue("sub/b.txt" in followedPaths)
        assertFalse("sub/escape/secret.txt" in followedPaths)
        assertTrue(Files.isRegularFile(fileA) && Files.isRegularFile(fileB))
    }
}
