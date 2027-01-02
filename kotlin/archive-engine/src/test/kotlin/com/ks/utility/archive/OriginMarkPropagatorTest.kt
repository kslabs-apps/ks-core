package com.ks.utility.archive

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// issue: KU-089
class OriginMarkPropagatorTest {
    private val sampleQuarantine = "0081;65a1b2c3;Safari;12345678-1234-1234-1234-1234567890AB"

    @Test
    fun sanitizeQuarantineHexNormalizesValidAndRejectsInvalid() {
        assertEquals("00a1ff", OriginMarkPropagator.sanitizeQuarantineHex("00 A1\nff\t\r"))
        assertEquals(
            "ab".repeat(OriginMarkPropagator.MAX_QUARANTINE_HEX_CHARS / 2),
            OriginMarkPropagator.sanitizeQuarantineHex("AB".repeat(OriginMarkPropagator.MAX_QUARANTINE_HEX_CHARS / 2)),
        )

        assertNull(OriginMarkPropagator.sanitizeQuarantineHex(""))
        assertNull(OriginMarkPropagator.sanitizeQuarantineHex("   \n\t  "))
        assertNull(OriginMarkPropagator.sanitizeQuarantineHex("abc")) // odd length
        assertNull(OriginMarkPropagator.sanitizeQuarantineHex("00zz")) // non-hex
        assertNull(OriginMarkPropagator.sanitizeQuarantineHex("00;rm -rf /")) // injection attempt
        assertNull(OriginMarkPropagator.sanitizeQuarantineHex("ab".repeat(OriginMarkPropagator.MAX_QUARANTINE_HEX_CHARS / 2 + 1)))
    }

    @Test
    fun isValidZoneIdentifierChecksPrefixKeyAndSize() {
        assertTrue(OriginMarkPropagator.isValidZoneIdentifier("[ZoneTransfer]\r\nZoneId=3\r\n".toByteArray(Charsets.UTF_8)))
        assertTrue(
            OriginMarkPropagator.isValidZoneIdentifier(
                "\uFEFF[ZoneTransfer]\nReferrerUrl=https://example.com/\nZoneId=3\n".toByteArray(Charsets.UTF_8),
            ),
        )

        assertTrue(!OriginMarkPropagator.isValidZoneIdentifier(ByteArray(0)))
        assertTrue(!OriginMarkPropagator.isValidZoneIdentifier("ZoneId=3\n".toByteArray(Charsets.UTF_8)))
        assertTrue(!OriginMarkPropagator.isValidZoneIdentifier("junk\n[ZoneTransfer]\nZoneId=3\n".toByteArray(Charsets.UTF_8)))
        assertTrue(!OriginMarkPropagator.isValidZoneIdentifier("[ZoneTransfer]\nHostUrl=https://example.com/\n".toByteArray(Charsets.UTF_8)))

        val oversized = ("[ZoneTransfer]\r\nZoneId=3\r\n" + "A".repeat(OriginMarkPropagator.MAX_ZONE_IDENTIFIER_BYTES))
            .toByteArray(Charsets.UTF_8)
        assertTrue(!OriginMarkPropagator.isValidZoneIdentifier(oversized))
    }

    @Test
    fun sourcePathForResolvesFileMultiVolumeAndBytes() {
        val first = Path.of("/tmp/archive.7z.001")
        val second = Path.of("/tmp/archive.7z.002")
        assertEquals(first, OriginMarkPropagator.sourcePathFor(ArchiveSource.File(first)))
        assertEquals(first, OriginMarkPropagator.sourcePathFor(ArchiveSource.MultiVolume(listOf(first, second))))
        assertNull(OriginMarkPropagator.sourcePathFor(ArchiveSource.Bytes(byteArrayOf(1, 2, 3), "test.zip")))
    }

    @Test
    fun applyMacQuarantineChunksInBatchesOf200() {
        val temp = createTempDirectory("ks-origin-batch")
        try {
            val files = (1..405).map { temp.resolve("f$it.txt") }
            val batches = mutableListOf<List<String>>()
            OriginMarkPropagator.applyMacQuarantine(
                hexValue = "3030 3831",
                targets = files,
                batchRunner = { cmd -> batches += cmd },
            )
            assertEquals(3, batches.size)
            assertEquals(listOf("/usr/bin/xattr", "-s", "-wx", "com.apple.quarantine", "30303831", "--"), batches[0].take(6))
            assertEquals(200, batches[0].size - 6)
            assertEquals(200, batches[1].size - 6)
            assertEquals(5, batches[2].size - 6)
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun applyOriginMarkNonePerformsZeroCallsAndSkipsSymlinks() {
        val temp = createTempDirectory("ks-origin-skip")
        try {
            val file = temp.resolve("real.txt").also { Files.writeString(it, "ok") }
            val link = temp.resolve("link.txt")
            runCatching { Files.createSymbolicLink(link, file) }

            var calls = 0
            OriginMarkPropagator.applyOriginMark(
                mark = OriginMarkPropagator.OriginMark.None,
                extractedFiles = listOf(file),
                macBatchRunner = { calls++ },
            )
            assertEquals(0, calls)

            if (Files.isSymbolicLink(link)) {
                val commands = mutableListOf<List<String>>()
                OriginMarkPropagator.applyOriginMark(
                    mark = OriginMarkPropagator.OriginMark.MacQuarantine("30303831"),
                    extractedFiles = listOf(file, link),
                    macBatchRunner = { commands += it },
                )
                assertEquals(1, commands.size)
                assertEquals(listOf(file.toString()), commands[0].drop(6))
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun macQuarantinePropagatesOnZipAndTarGzAndNotWhenUnquarantined() = runBlocking {
        assumeTrue(OriginMarkPropagator.isMacHost(), "macOS-only xattr test")
        val temp = createTempDirectory("ks-origin-mac")
        try {
            val srcDir = temp.resolve("src").also { Files.createDirectories(it) }
            val subDir = srcDir.resolve("nested").also { Files.createDirectories(it) }
            val alpha = srcDir.resolve("alpha.txt").also { Files.writeString(it, "alpha") }
            val beta = subDir.resolve("beta.txt").also { Files.writeString(it, "beta") }
            val inputs = listOf(
                CreateInput(alpha, "alpha.txt"),
                CreateInput(beta, "nested/beta.txt"),
            )

            // Quarantined .zip
            val zip = temp.resolve("quarantined.zip")
            assertIs<ArchiveResult.Success<CreateReport>>(ArchiveEngine.create(zip, inputs, CreateOptions(ArchiveFormat.ZIP)))
            setMacQuarantine(zip, sampleQuarantine)
            val expectedHex = readMacQuarantineHex(zip)
            assertNotNull(expectedHex)

            val zipOut = temp.resolve("zip-out").also { Files.createDirectories(it) }
            assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(zip), zipOut))
            assertEquals(expectedHex, readMacQuarantineHex(zipOut.resolve("alpha.txt")))
            assertEquals(expectedHex, readMacQuarantineHex(zipOut.resolve("nested")))
            assertEquals(expectedHex, readMacQuarantineHex(zipOut.resolve("nested/beta.txt")))

            // Quarantined .tar.gz
            val tarGz = temp.resolve("quarantined.tar.gz")
            assertIs<ArchiveResult.Success<CreateReport>>(ArchiveEngine.create(tarGz, inputs, CreateOptions(ArchiveFormat.TAR_GZ)))
            setMacQuarantine(tarGz, sampleQuarantine)

            val tarOut = temp.resolve("tar-out").also { Files.createDirectories(it) }
            assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(tarGz), tarOut))
            assertEquals(expectedHex, readMacQuarantineHex(tarOut.resolve("alpha.txt")))
            assertEquals(expectedHex, readMacQuarantineHex(tarOut.resolve("nested")))
            assertEquals(expectedHex, readMacQuarantineHex(tarOut.resolve("nested/beta.txt")))

            // Pre-existing directory must NOT be stamped
            val existingOut = temp.resolve("existing-out").also { Files.createDirectories(it.resolve("nested")) }
            assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(zip), existingOut))
            assertNull(readMacQuarantineHex(existingOut.resolve("nested")))
            assertEquals(expectedHex, readMacQuarantineHex(existingOut.resolve("nested/beta.txt")))

            // Unquarantined .zip negative test
            val cleanZip = temp.resolve("clean.zip")
            assertIs<ArchiveResult.Success<CreateReport>>(ArchiveEngine.create(cleanZip, inputs, CreateOptions(ArchiveFormat.ZIP)))
            assertNull(readMacQuarantineHex(cleanZip))
            val cleanOut = temp.resolve("clean-out").also { Files.createDirectories(it) }
            assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(cleanZip), cleanOut))
            assertNull(readMacQuarantineHex(cleanOut.resolve("alpha.txt")))
            assertNull(readMacQuarantineHex(cleanOut.resolve("nested")))
            assertNull(readMacQuarantineHex(cleanOut.resolve("nested/beta.txt")))
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun macQuarantinePropagatesOnPartialErrorAndParallelZip() = runBlocking {
        assumeTrue(OriginMarkPropagator.isMacHost(), "macOS-only xattr test")
        val temp = createTempDirectory("ks-origin-partial")
        try {
            val srcDir = temp.resolve("src").also { Files.createDirectories(it) }
            val first = srcDir.resolve("a-first.txt").also { Files.writeString(it, "first") }
            val second = srcDir.resolve("b-second.txt").also { Files.writeString(it, "second") }
            val zip = temp.resolve("partial.zip")
            assertIs<ArchiveResult.Success<CreateReport>>(
                ArchiveEngine.create(
                    zip,
                    listOf(CreateInput(first, "a-first.txt"), CreateInput(second, "b-second.txt")),
                    CreateOptions(ArchiveFormat.ZIP),
                ),
            )
            setMacQuarantine(zip, sampleQuarantine)
            val expectedHex = readMacQuarantineHex(zip)
            assertNotNull(expectedHex)

            // Cancel after first file is written -> finally still stamps the partial file
            val partialOut = temp.resolve("partial-out").also { Files.createDirectories(it) }
            val token = CancellationToken()
            val partialRes = ArchiveEngine.extract(
                ArchiveSource.File(zip),
                partialOut,
                ExtractOptions(
                    conflictPolicy = ConflictPolicy.FAIL,
                    cancellationToken = token,
                    progressListener = ProgressListener { progress ->
                        if (progress.entriesProcessed >= 1) token.cancel()
                    },
                ),
            )
            assertIs<ArchiveResult.Failure>(partialRes)
            assertTrue(Files.exists(partialOut.resolve("a-first.txt")))
            assertEquals(expectedHex, readMacQuarantineHex(partialOut.resolve("a-first.txt")))

            // Large multi-file ZIP (> 256 KB) exercising ZipReader.extractParallel
            val bigA = srcDir.resolve("bigA.bin").also { Files.write(it, ByteArray(180 * 1024) { i -> (i % 251).toByte() }) }
            val bigB = srcDir.resolve("bigB.bin").also { Files.write(it, ByteArray(180 * 1024) { i -> ((i + 7) % 251).toByte() }) }
            val bigZip = temp.resolve("parallel.zip")
            assertIs<ArchiveResult.Success<CreateReport>>(
                ArchiveEngine.create(
                    bigZip,
                    listOf(CreateInput(bigA, "bigA.bin"), CreateInput(bigB, "bigB.bin")),
                    CreateOptions(ArchiveFormat.ZIP),
                ),
            )
            setMacQuarantine(bigZip, sampleQuarantine)
            val bigOut = temp.resolve("parallel-out").also { Files.createDirectories(it) }
            assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(bigZip), bigOut))
            assertEquals(expectedHex, readMacQuarantineHex(bigOut.resolve("bigA.bin")))
            assertEquals(expectedHex, readMacQuarantineHex(bigOut.resolve("bigB.bin")))
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    private fun setMacQuarantine(path: Path, value: String) {
        val process = ProcessBuilder("/usr/bin/xattr", "-s", "-w", "com.apple.quarantine", value, "--", path.toString())
            .redirectErrorStream(true)
            .start()
        val out = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "xattr -w timed out")
        assertEquals(0, process.exitValue(), "xattr -w failed: $out")
    }

    private fun readMacQuarantineHex(path: Path): String? {
        val process = ProcessBuilder("/usr/bin/xattr", "-s", "-px", "com.apple.quarantine", "--", path.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val out = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "xattr -px timed out")
        return if (process.exitValue() == 0) OriginMarkPropagator.sanitizeQuarantineHex(out) else null
    }
}
