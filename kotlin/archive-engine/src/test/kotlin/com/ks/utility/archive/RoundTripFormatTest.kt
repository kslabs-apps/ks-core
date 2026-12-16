package com.ks.utility.archive

import com.ks.utility.archive.zip.ZipWriter
import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipParameters
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoundTripFormatTest {
    @TempDir
    lateinit var tempDir: Path

    private fun createSampleTree(): Path {
        val src = Files.createDirectories(tempDir.resolve("sample"))
        Files.writeString(src.resolve("hello.txt"), "Hello KS ZipExtractor!\n".repeat(40))
        Files.write(src.resolve("empty.bin"), ByteArray(0))
        val sub = Files.createDirectories(src.resolve("docs/हिंदी"))
        Files.writeString(sub.resolve("नमस्ते-notes.txt"), "UTF-8 पाठ और इमोजी 🎉")
        Files.write(sub.resolve("binary.dat"), ByteArray(16_384) { (it * 31).toByte() })
        return src
    }

    @Test
    fun roundTripAllWritableFormats() = runTest {
        val src = createSampleTree()
        val formats = listOf(
            ArchiveFormat.ZIP to "bundle.zip",
            ArchiveFormat.SEVEN_Z to "bundle.7z",
            ArchiveFormat.TAR to "bundle.tar",
            ArchiveFormat.TAR_GZ to "bundle.tar.gz",
            ArchiveFormat.TAR_BZ2 to "bundle.tar.bz2",
            ArchiveFormat.TAR_XZ to "bundle.tar.xz",
        )

        for ((format, fileName) in formats) {
            val archive = tempDir.resolve(fileName)
            val createRes = ArchiveEngine.create(
                output = archive,
                inputs = listOf(CreateInput(src)),
                options = CreateOptions(format = format, compressionLevel = CompressionLevel.NORMAL),
            )
            assertIs<ArchiveResult.Success<CreateReport>>(createRes, "create failed for $format")
            assertTrue(Files.isRegularFile(archive), "archive missing for $format")

            // Verify magic detection even with stripped extension.
            val renamed = tempDir.resolve("magic_${format.name}.bin")
            Files.copy(archive, renamed)
            val detected = ArchiveEngine.detect(renamed)
            assertNotNull(detected, "detect returned null for $format")
            assertEquals(format, detected.format, "format mismatch for renamed $format")
            assertTrue(detected.detectedByMagic, "expected magic detection for $format")

            // Verify listing + tree index.
            val listRes = ArchiveEngine.list(ArchiveSource.File(archive))
            assertIs<ArchiveResult.Success<ArchiveListing>>(listRes, "list failed for $format")
            assertEquals(format, listRes.value.format)
            assertTrue(listRes.value.entries.any { it.path.endsWith("नमस्ते-notes.txt") }, "missing UTF-8 entry in $format")
            assertTrue(listRes.value.rootTree.fileCount >= 4, "tree fileCount wrong for $format")

            // Verify integrity check.
            val testRes = ArchiveEngine.test(ArchiveSource.File(archive))
            assertIs<ArchiveResult.Success<TestReport>>(testRes, "test failed for $format")
            assertTrue(testRes.value.entriesVerified >= 4)

            // Verify extraction fidelity.
            val dest = tempDir.resolve("out_${format.name}")
            val extractRes = ArchiveEngine.extract(ArchiveSource.File(archive), dest)
            assertIs<ArchiveResult.Success<ExtractReport>>(extractRes, "extract failed for $format")
            assertEquals(
                Files.readString(src.resolve("hello.txt")),
                Files.readString(dest.resolve("sample/hello.txt")),
            )
            assertContentEquals(ByteArray(0), Files.readAllBytes(dest.resolve("sample/empty.bin")))
            assertEquals(
                Files.readString(src.resolve("docs/हिंदी/नमस्ते-notes.txt")),
                Files.readString(dest.resolve("sample/docs/हिंदी/नमस्ते-notes.txt")),
            )
            assertContentEquals(
                Files.readAllBytes(src.resolve("docs/हिंदी/binary.dat")),
                Files.readAllBytes(dest.resolve("sample/docs/हिंदी/binary.dat")),
            )
        }
    }

    @Test
    fun zipRoundTripIsReadableByStdlibAndSupportsZip64() = runTest {
        val src = createSampleTree()
        val zipPath = tempDir.resolve("std.zip")
        val createRes = ArchiveEngine.create(
            zipPath,
            listOf(CreateInput(src)),
            CreateOptions(ArchiveFormat.ZIP, CompressionLevel.BEST),
        )
        assertIs<ArchiveResult.Success<CreateReport>>(createRes)

        ZipFile(zipPath.toFile()).use { zf ->
            val entry = zf.getEntry("sample/docs/हिंदी/नमस्ते-notes.txt")
            assertNotNull(entry)
            assertEquals(
                Files.readString(src.resolve("docs/हिंदी/नमस्ते-notes.txt")),
                zf.getInputStream(entry).bufferedReader(Charsets.UTF_8).readText(),
            )
        }

        // Forced ZIP64 record round-trip.
        val zip64Path = tempDir.resolve("forced64.zip")
        val z64Res = ZipWriter.createWithReport(
            output = zip64Path,
            inputs = listOf(CreateInput(src)),
            options = CreateOptions(ArchiveFormat.ZIP, CompressionLevel.STORE),
            forceZip64ForTests = true,
        )
        assertIs<ArchiveResult.Success<CreateReport>>(z64Res)
        val out64 = tempDir.resolve("out64")
        val ext64 = ArchiveEngine.extract(ArchiveSource.File(zip64Path), out64)
        assertIs<ArchiveResult.Success<ExtractReport>>(ext64)
        assertContentEquals(
            Files.readAllBytes(src.resolve("docs/हिंदी/binary.dat")),
            Files.readAllBytes(out64.resolve("sample/docs/हिंदी/binary.dat")),
        )
    }

    @Test
    fun singleFileCompressedFormatsExtractAndVerify() = runTest {
        val payload = "Single file stream payload — line 1\nline 2\n".repeat(100).toByteArray(Charsets.UTF_8)

        val gzFile = tempDir.resolve("report.txt.gz")
        Files.newOutputStream(gzFile).use { raw ->
            val params = GzipParameters().apply { fileName = "original-name.txt" }
            GzipCompressorOutputStream(raw, params).use { it.write(payload) }
        }
        val bz2File = tempDir.resolve("dump.log.bz2")
        Files.newOutputStream(bz2File).use { raw ->
            BZip2CompressorOutputStream(raw).use { it.write(payload) }
        }
        val xzFile = tempDir.resolve("backup.bin.xz")
        Files.newOutputStream(xzFile).use { raw ->
            XZCompressorOutputStream(raw).use { it.write(payload) }
        }

        val gzOut = tempDir.resolve("gz_out")
        assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(gzFile), gzOut))
        assertContentEquals(payload, Files.readAllBytes(gzOut.resolve("original-name.txt")))

        val bz2Out = tempDir.resolve("bz2_out")
        assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(bz2File), bz2Out))
        assertContentEquals(payload, Files.readAllBytes(bz2Out.resolve("dump.log")))

        val xzOut = tempDir.resolve("xz_out")
        assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(xzFile), xzOut))
        assertContentEquals(payload, Files.readAllBytes(xzOut.resolve("backup.bin")))

        assertIs<ArchiveResult.Success<TestReport>>(ArchiveEngine.test(ArchiveSource.File(xzFile)))
    }

    @Test
    fun splitMultiVolume7zAndVolumeDiscovery() = runTest {
        val src = createSampleTree()
        val full7z = tempDir.resolve("split.7z")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(full7z, listOf(CreateInput(src)), CreateOptions(ArchiveFormat.SEVEN_Z)),
        )
        val bytes = Files.readAllBytes(full7z)
        val mid = bytes.size / 2
        val part1 = tempDir.resolve("split.7z.001")
        val part2 = tempDir.resolve("split.7z.002")
        Files.write(part1, bytes.copyOfRange(0, mid))
        Files.write(part2, bytes.copyOfRange(mid, bytes.size))

        val volumes = ArchiveEngine.discoverVolumes(part1)
        assertEquals(listOf(part1, part2), volumes)
        val detected = ArchiveEngine.detect(ArchiveSource.MultiVolume(volumes))
        assertNotNull(detected)
        assertEquals(ArchiveFormat.SEVEN_Z, detected.format)
        assertTrue(detected.isMultiVolume)

        val outDir = tempDir.resolve("split_out")
        val ext = ArchiveEngine.extract(ArchiveSource.MultiVolume(volumes), outDir)
        assertIs<ArchiveResult.Success<ExtractReport>>(ext)
        assertContentEquals(
            Files.readAllBytes(src.resolve("docs/हिंदी/binary.dat")),
            Files.readAllBytes(outDir.resolve("sample/docs/हिंदी/binary.dat")),
        )

        // RAR multi-volume discovery & magic detection
        val rarPart1 = tempDir.resolve("movie.part01.rar")
        val rarPart2 = tempDir.resolve("movie.part02.rar")
        Files.write(rarPart1, byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00, 0x00))
        Files.write(rarPart2, byteArrayOf(0x00, 0x01))
        assertEquals(listOf(rarPart1, rarPart2), ArchiveEngine.discoverVolumes(rarPart1))
        val rarDetect = ArchiveEngine.detect(rarPart1)
        assertNotNull(rarDetect)
        assertEquals(ArchiveFormat.RAR, rarDetect.format)
        assertTrue(rarDetect.detectedByMagic)
        val rarList = ArchiveEngine.list(ArchiveSource.File(rarPart1))
        assertIs<ArchiveResult.Failure>(rarList)
        assertIs<ArchiveError.CorruptArchive>(rarList.error)
    }

    @Test
    fun entryFilterAndConflictPoliciesWorkConsistently() = runTest {
        val src = createSampleTree()
        val zipPath = tempDir.resolve("filter.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(zipPath, listOf(CreateInput(src)), CreateOptions(ArchiveFormat.ZIP)),
        )

        val dest = tempDir.resolve("filter_out")
        // Selective extraction: only hello.txt
        val selective = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            dest,
            ExtractOptions(entryFilter = { it.path.endsWith("hello.txt") }),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(selective)
        assertTrue(Files.exists(dest.resolve("sample/hello.txt")))
        assertFalse(Files.exists(dest.resolve("sample/empty.bin")))

        // Auto-rename conflict
        Files.writeString(dest.resolve("sample/hello.txt"), "existing")
        val autoRename = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            dest,
            ExtractOptions(
                entryFilter = { it.path.endsWith("hello.txt") },
                conflictPolicy = ConflictPolicy.AUTO_RENAME,
            ),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(autoRename)
        assertEquals("existing", Files.readString(dest.resolve("sample/hello.txt")))
        assertTrue(Files.exists(dest.resolve("sample/hello (1).txt")))

        // Skip conflict
        val skipRes = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            dest,
            ExtractOptions(
                entryFilter = { it.path.endsWith("hello.txt") },
                conflictPolicy = ConflictPolicy.SKIP,
            ),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(skipRes)
        assertEquals(listOf("sample/hello.txt"), skipRes.value.skippedConflicts)

        // Overwrite conflict
        val overwriteRes = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            dest,
            ExtractOptions(
                entryFilter = { it.path.endsWith("hello.txt") },
                conflictPolicy = ConflictPolicy.OVERWRITE,
            ),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(overwriteRes)
        assertTrue(Files.readString(dest.resolve("sample/hello.txt")).startsWith("Hello KS ZipExtractor"))
    }

    @Test
    fun detectorFallbackAndV7TarChecksum() {
        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(baos, "UTF-8").use { tos ->
            val e = TarArchiveEntry("folder/a.txt")
            val data = "hello tar".toByteArray()
            e.size = data.size.toLong()
            tos.putArchiveEntry(e)
            tos.write(data)
            tos.closeArchiveEntry()
        }
        val tarBytes = baos.toByteArray()
        assertEquals(ArchiveFormat.TAR, ArchiveEngine.detect(tarBytes, "unknown.dat")?.format)
        assertEquals(ArchiveFormat.TAR_GZ, ArchiveEngine.detect(ByteArray(0), "archive.tgz")?.format)
        assertFalse(ArchiveEngine.detect(ByteArray(0), "archive.tgz")!!.detectedByMagic)
        assertNull(ArchiveEngine.detect(byteArrayOf(1, 2, 3, 4), "plain.txt"))
        assertEquals("archive", ArchiveDetector.stripArchiveExtension("archive.tar.gz"))
        assertEquals("backup", ArchiveDetector.stripArchiveExtension("backup.7z.001"))
        assertEquals("film", ArchiveDetector.stripArchiveExtension("film.part02.rar"))
    }
}
