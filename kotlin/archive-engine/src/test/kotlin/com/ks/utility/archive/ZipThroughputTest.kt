package com.ks.utility.archive

import com.ks.utility.archive.zip.ZipReader
import com.ks.utility.archive.zip.ZipWriter
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Measures multi-file and single-large-file ZIP compression/decompression throughput (MB/s),
 * and verifies byte-for-byte determinism, CRC-32 combine accuracy, quota enforcement, and
 * corrupted-entry aborts on the parallel ZIP path.
 */
class ZipThroughputTest {
    @TempDir
    lateinit var tempDir: Path

    private fun buildSemiCompressible(bytes: Int, seed: Long): ByteArray {
        val rng = Random(seed)
        val out = ByteArray(bytes)
        val block = 4096
        var off = 0
        while (off < bytes) {
            val len = minOf(block, bytes - off)
            if (((off / block) and 1) == 0) {
                val pattern = "ks-core-zip-bench-${seed}-${off / block}-0123456789abcdef\n".toByteArray()
                var i = 0
                while (i < len) {
                    val copy = minOf(pattern.size, len - i)
                    System.arraycopy(pattern, 0, out, off + i, copy)
                    i += copy
                }
            } else {
                val noise = ByteArray(len)
                rng.nextBytes(noise)
                System.arraycopy(noise, 0, out, off, len)
            }
            off += len
        }
        return out
    }

    private fun sha256Hex(path: Path): String =
        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)).joinToString("") { "%02x".format(it) }

    @Test
    fun crc32CombineMatchesSinglePassCrc() {
        val data = buildSemiCompressible(2_500_000, 42L)
        val expected = CRC32().apply { update(data) }.value

        for (split in listOf(1, 17, 4096, 1_048_576, data.size - 1)) {
            val c1 = CRC32().apply { update(data, 0, split) }.value
            val c2 = CRC32().apply { update(data, split, data.size - split) }.value
            assertEquals(expected, ZipWriter.crc32Combine(c1, c2, (data.size - split).toLong()), "split=$split")
        }
    }

    @Test
    fun parallelMultiFileZipIsByteForByteIdenticalToSingleCore() = runTest {
        val src = Files.createDirectories(tempDir.resolve("det"))
        for (i in 0 until 8) {
            Files.write(src.resolve("entry_$i.bin"), buildSemiCompressible(256 * 1024, 50L + i))
        }
        val seqZip = tempDir.resolve("seq.zip")
        val parZip = tempDir.resolve("par.zip")

        val seqRes = ZipWriter.createWithReport(
            seqZip,
            listOf(CreateInput(src)),
            CreateOptions(ArchiveFormat.ZIP, CompressionLevel.NORMAL),
            maxWorkers = 1,
        )
        val parRes = ZipWriter.createWithReport(
            parZip,
            listOf(CreateInput(src)),
            CreateOptions(ArchiveFormat.ZIP, CompressionLevel.NORMAL),
            maxWorkers = 8,
        )
        assertIs<ArchiveResult.Success<CreateReport>>(seqRes)
        assertIs<ArchiveResult.Success<CreateReport>>(parRes)
        assertEquals(sha256Hex(seqZip), sha256Hex(parZip), "multi-file parallel ZIP must match single-core byte-for-byte")
    }

    @Test
    fun parallelExtractEnforcesQuotaAndDetectsCorruptCrc() = runTest {
        val src = Files.createDirectories(tempDir.resolve("safety"))
        for (i in 0 until 6) {
            Files.write(src.resolve("part_$i.dat"), buildSemiCompressible(512 * 1024, 200L + i))
        }
        val zip = tempDir.resolve("safety.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(zip, listOf(CreateInput(src)), CreateOptions(ArchiveFormat.ZIP, CompressionLevel.FAST)),
        )

        // 1. Quota cutoff aborts and removes temp files.
        val quotaDest = Files.createDirectories(tempDir.resolve("quota_out"))
        val quotaRes = ZipReader.extract(
            ArchiveSource.File(zip),
            quotaDest,
            ExtractOptions(security = SecurityOptions(maxTotalBytes = 1024 * 1024L)),
            "safety.zip",
            maxWorkers = 4,
        )
        assertIs<ArchiveResult.Failure>(quotaRes)
        assertIs<ArchiveError.QuotaExceeded>(quotaRes.error)
        Files.walk(quotaDest).use { s ->
            assertTrue(s.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }

        // 2. Corrupted payload fails CRC check in both extract and test.
        val bytes = Files.readAllBytes(zip)
        // Flip a byte deep inside the first entry's compressed payload (after directory entry + file LFH/name).
        bytes[200] = (bytes[200].toInt() xor 0xFF).toByte()
        val badZip = tempDir.resolve("bad.zip")
        Files.write(badZip, bytes)
        val badOut = Files.createDirectories(tempDir.resolve("bad_out"))
        val badExtract = ZipReader.extract(ArchiveSource.File(badZip), badOut, ExtractOptions(), "bad.zip", maxWorkers = 4)
        assertIs<ArchiveResult.Failure>(badExtract)
        assertIs<ArchiveError.CorruptArchive>(badExtract.error)
        Files.walk(badOut).use { s ->
            assertTrue(s.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }
        val badTest = ZipReader.test(ArchiveSource.File(badZip), null, SecurityOptions(), null, null, maxWorkers = 4)
        assertIs<ArchiveResult.Failure>(badTest)
        assertIs<ArchiveError.CorruptArchive>(badTest.error)
    }

    @Test
    fun measureZipCreateAndExtractThroughput() = runTest {
        val multiDir = Files.createDirectories(tempDir.resolve("multi"))
        val fileCount = 24
        val perFileBytes = 2 * 1024 * 1024 // 48 MiB total across 24 files
        val totalMultiBytes = fileCount.toLong() * perFileBytes
        val multiSamples = mutableMapOf<String, ByteArray>()
        for (i in 0 until fileCount) {
            val name = "file_${"%02d".format(i)}.dat"
            val data = buildSemiCompressible(perFileBytes, 100L + i)
            Files.write(multiDir.resolve(name), data)
            if (i == 0 || i == fileCount - 1) multiSamples[name] = data
        }

        val multiZip = tempDir.resolve("multi.zip")
        val multiOut = tempDir.resolve("multi_out")

        // Warmup run (tiny)
        val warmFile = tempDir.resolve("warm.bin")
        Files.write(warmFile, buildSemiCompressible(256 * 1024, 1L))
        val warmZip = tempDir.resolve("warm.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(warmZip, listOf(CreateInput(warmFile)), CreateOptions(ArchiveFormat.ZIP, CompressionLevel.NORMAL)),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(
            ArchiveEngine.extract(ArchiveSource.File(warmZip), tempDir.resolve("warm_out")),
        )

        val tCreate0 = System.nanoTime()
        val createMulti = ArchiveEngine.create(
            multiZip,
            listOf(CreateInput(multiDir)),
            CreateOptions(ArchiveFormat.ZIP, CompressionLevel.NORMAL),
        )
        val createMultiMs = (System.nanoTime() - tCreate0) / 1_000_000.0
        assertIs<ArchiveResult.Success<CreateReport>>(createMulti)

        val tExtract0 = System.nanoTime()
        val extractMulti = ArchiveEngine.extract(ArchiveSource.File(multiZip), multiOut)
        val extractMultiMs = (System.nanoTime() - tExtract0) / 1_000_000.0
        assertIs<ArchiveResult.Success<ExtractReport>>(extractMulti)

        val tTest0 = System.nanoTime()
        val testMulti = ArchiveEngine.test(ArchiveSource.File(multiZip))
        val testMultiMs = (System.nanoTime() - tTest0) / 1_000_000.0
        assertIs<ArchiveResult.Success<TestReport>>(testMulti)

        val multiMb = totalMultiBytes / (1024.0 * 1024.0)
        println(
            "ZIP_BENCH[multi ${fileCount}x2MiB=${"%.1f".format(multiMb)}MiB, cores=${Runtime.getRuntime().availableProcessors()}] " +
                "create=${"%.1f".format(multiMb / (createMultiMs / 1000.0))} MB/s (${"%.0f".format(createMultiMs)}ms, zip=${createMulti.value.archiveSizeBytes}B) " +
                "extract=${"%.1f".format(multiMb / (extractMultiMs / 1000.0))} MB/s (${"%.0f".format(extractMultiMs)}ms) " +
                "test=${"%.1f".format(multiMb / (testMultiMs / 1000.0))} MB/s (${"%.0f".format(testMultiMs)}ms)",
        )
        for ((name, expected) in multiSamples) {
            assertContentEquals(expected, Files.readAllBytes(multiOut.resolve("multi/$name")))
        }
        assertEquals(totalMultiBytes, testMulti.value.totalBytesVerified)

        // Single large file: 32 MiB (parallel block deflate, deterministic across runs, readable by JDK ZipFile)
        val bigBytes = 32 * 1024 * 1024
        val bigData = buildSemiCompressible(bigBytes, 999L)
        val bigFile = tempDir.resolve("big.dat")
        Files.write(bigFile, bigData)
        val bigZip = tempDir.resolve("big.zip")
        val bigZip2 = tempDir.resolve("big2.zip")

        val tBig0 = System.nanoTime()
        val createBig = ArchiveEngine.create(
            bigZip,
            listOf(CreateInput(bigFile, "big.dat")),
            CreateOptions(ArchiveFormat.ZIP, CompressionLevel.NORMAL),
        )
        val createBigMs = (System.nanoTime() - tBig0) / 1_000_000.0
        assertIs<ArchiveResult.Success<CreateReport>>(createBig)
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(bigZip2, listOf(CreateInput(bigFile, "big.dat")), CreateOptions(ArchiveFormat.ZIP, CompressionLevel.NORMAL)),
        )
        assertEquals(sha256Hex(bigZip), sha256Hex(bigZip2), "single-file parallel deflate must be deterministic")

        ZipFile(bigZip.toFile()).use { zf ->
            val e = zf.getEntry("big.dat")
            assertNotNull(e)
            assertContentEquals(bigData, zf.getInputStream(e).readBytes())
        }

        val bigOut = tempDir.resolve("big_out")
        val extBig = ArchiveEngine.extract(ArchiveSource.File(bigZip), bigOut)
        assertIs<ArchiveResult.Success<ExtractReport>>(extBig)
        assertContentEquals(bigData, Files.readAllBytes(bigOut.resolve("big.dat")))
        val bigMb = bigBytes / (1024.0 * 1024.0)
        println(
            "ZIP_BENCH[single 32MiB, cores=${Runtime.getRuntime().availableProcessors()}] " +
                "create=${"%.1f".format(bigMb / (createBigMs / 1000.0))} MB/s (${"%.0f".format(createBigMs)}ms, zip=${createBig.value.archiveSizeBytes}B)",
        )
        assertFalse(Files.exists(bigOut.resolve(".ks-part-")))
    }
}
