package com.ks.utility.file

import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.ArchiveSource
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.streams.toList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

// D47 (owner, 2026-12-14), AST-040 step 2: the file engine takes the archive engine's no-UnRAR
// variant, so no host of the file engine (StreamFlix desktop, server, phone, TV) packages the
// native UnRAR library, and a RAR input answers an explicit "library unavailable" error.
class NoUnrarDependencyTest {
    @TempDir
    lateinit var tmp: Path

    private val runtimeClasspath: List<File> =
        (System.getProperty("ks.fileEngine.runtimeClasspath") ?: error("ks.fileEngine.runtimeClasspath is not set"))
            .split(File.pathSeparator).filter { it.isNotBlank() }.map(::File)

    private fun entries(file: File): List<String> =
        if (file.isDirectory) {
            file.walk().filter { it.isFile }.map { it.relativeTo(file).invariantSeparatorsPath }.toList()
        } else {
            ZipFile(file).use { z -> z.entries().asSequence().map { it.name }.toList() }
        }

    @Test
    fun theRuntimeClasspathCarriesNoUnrarLibrary() {
        val engines = runtimeClasspath.filter { it.name.startsWith("archive-engine") }
        assertEquals(listOf("archive-engine-no-unrar.jar"), engines.map { it.name }, "resolved $runtimeClasspath")
        for (file in runtimeClasspath) {
            val unrar = entries(file).filter { "unrar" in it.lowercase() && (it.startsWith("natives/") || it.endsWith(".so") || it.endsWith(".dll") || it.endsWith(".dylib")) }
            assertTrue(unrar.isEmpty(), "${file.name} carries $unrar")
        }
    }

    @Test
    fun aRarInputGivesTheExplicitLibraryUnavailableError() = runTest {
        val caps = FileEngine.archiveCapabilities()
        assertFalse(caps.formats.getValue(ArchiveFormat.RAR).canExtract, "$caps")
        assertTrue(caps.formats.getValue(ArchiveFormat.ZIP).canExtract, "$caps")

        val rar = tmp.resolve("a.rar")
        Files.write(rar, javaClass.getResourceAsStream("/rar/rar5-basic.rar")!!.use { it.readBytes() })
        val listed = FileEngine.listArchive(ArchiveSource.File(rar))
        assertIs<ArchiveError.NativeLibraryUnavailable>(assertIs<ArchiveResult.Failure>(listed, "$listed").error)

        val out = tmp.resolve("out")
        val extracted = FileEngine.extractArchive(ArchiveSource.File(rar), out)
        assertIs<ArchiveError.NativeLibraryUnavailable>(assertIs<ArchiveResult.Failure>(extracted, "$extracted").error)
        assertEquals(listOf("a.rar"), Files.list(tmp).use { s -> s.map { it.fileName.toString() }.toList() })
    }
}
