package com.ks.utility.archive

import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class MemoryLimitTest {
    private lateinit var tempDir: Path

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("ks-archive-memlimit-test-")
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private val payloadText = "Memory limit protection test payload. ".repeat(32)
    private val payloadBytes = payloadText.toByteArray(StandardCharsets.UTF_8)
    private val largeDictBytes = 8 * 1024 * 1024 // 8 MiB LZMA2 dictionary
    private val tightLimitKb = 1024 // 1 MiB limit

    private fun lzma2LargeDictOptions(): LZMA2Options = LZMA2Options(LZMA2Options.PRESET_DEFAULT).apply {
        dictSize = largeDictBytes
    }

    private fun createLargeDictXz(name: String = "sample.txt.xz"): Path {
        val out = tempDir.resolve(name)
        Files.newOutputStream(out).use { raw ->
            XZOutputStream(raw, lzma2LargeDictOptions()).use { xz ->
                xz.write(payloadBytes)
            }
        }
        return out
    }

    private fun createLargeDictTarXz(name: String = "sample.tar.xz"): Path {
        val out = tempDir.resolve(name)
        val tarBytes = ByteArrayOutputStream().use { bos ->
            TarArchiveOutputStream(bos, "UTF-8").use { tar ->
                val entry = TarArchiveEntry("hello.txt").apply {
                    size = payloadBytes.size.toLong()
                }
                tar.putArchiveEntry(entry)
                tar.write(payloadBytes)
                tar.closeArchiveEntry()
                tar.finish()
            }
            bos.toByteArray()
        }
        Files.newOutputStream(out).use { raw ->
            XZOutputStream(raw, lzma2LargeDictOptions()).use { xz ->
                xz.write(tarBytes)
            }
        }
        return out
    }

    private fun createLargeDict7z(name: String = "sample.7z"): Path {
        val out = tempDir.resolve(name)
        SevenZOutputFile(out.toFile()).use { sz ->
            sz.setContentMethods(listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, lzma2LargeDictOptions())))
            val entry = SevenZArchiveEntry().apply {
                this.name = "hello.txt"
                size = payloadBytes.size.toLong()
            }
            sz.putArchiveEntry(entry)
            sz.write(payloadBytes)
            sz.closeArchiveEntry()
            sz.finish()
        }
        return out
    }

    @Test
    fun xzRespectsMemoryLimitOnListExtractAndTest() = runTest {
        val archive = createLargeDictXz()
        val source = ArchiveSource.File(archive)
        val tightSecurity = SecurityOptions(maxMemoryKb = tightLimitKb)

        val listRes = ArchiveEngine.list(source, maxMemoryKb = tightLimitKb)
        assertIs<ArchiveResult.Failure>(listRes)
        val listErr = assertIs<ArchiveError.MemoryLimitExceeded>(listRes.error)
        assertEquals(tightLimitKb, listErr.limitKb)
        assertNotNull(listErr.requiredKb)
        assertTrue(listErr.requiredKb > tightLimitKb)

        val extractDir = tempDir.resolve("xz-out-fail")
        val extractRes = ArchiveEngine.extract(source, extractDir, ExtractOptions(security = tightSecurity))
        assertIs<ArchiveResult.Failure>(extractRes)
        val extractErr = assertIs<ArchiveError.MemoryLimitExceeded>(extractRes.error)
        assertEquals(tightLimitKb, extractErr.limitKb)
        assertNotNull(extractErr.requiredKb)
        assertTrue(extractErr.requiredKb > tightLimitKb)

        val testRes = ArchiveEngine.test(source, security = tightSecurity)
        assertIs<ArchiveResult.Failure>(testRes)
        val testErr = assertIs<ArchiveError.MemoryLimitExceeded>(testRes.error)
        assertEquals(tightLimitKb, testErr.limitKb)
        assertNotNull(testErr.requiredKb)
        assertTrue(testErr.requiredKb > tightLimitKb)

        // Default (null) and generous limit both succeed.
        val okDir = tempDir.resolve("xz-out-ok")
        val okExtract = ArchiveEngine.extract(source, okDir)
        assertIs<ArchiveResult.Success<ExtractReport>>(okExtract)
        assertEquals(payloadText, okExtract.value.extractedFiles.single().readText())

        val okTest = ArchiveEngine.test(source, security = SecurityOptions(maxMemoryKb = 32 * 1024))
        assertIs<ArchiveResult.Success<TestReport>>(okTest)
        assertEquals(1, okTest.value.entriesVerified)
    }

    @Test
    fun tarXzRespectsMemoryLimitOnListExtractAndTest() = runTest {
        val archive = createLargeDictTarXz()
        val source = ArchiveSource.File(archive)
        val tightSecurity = SecurityOptions(maxMemoryKb = tightLimitKb)

        val listRes = ArchiveEngine.list(source, maxMemoryKb = tightLimitKb)
        assertIs<ArchiveResult.Failure>(listRes)
        val listErr = assertIs<ArchiveError.MemoryLimitExceeded>(listRes.error)
        assertEquals(tightLimitKb, listErr.limitKb)
        assertNotNull(listErr.requiredKb)
        assertTrue(listErr.requiredKb > tightLimitKb)

        val extractDir = tempDir.resolve("tarxz-out-fail")
        val extractRes = ArchiveEngine.extract(source, extractDir, ExtractOptions(security = tightSecurity))
        assertIs<ArchiveResult.Failure>(extractRes)
        val extractErr = assertIs<ArchiveError.MemoryLimitExceeded>(extractRes.error)
        assertEquals(tightLimitKb, extractErr.limitKb)
        assertNotNull(extractErr.requiredKb)
        assertTrue(extractErr.requiredKb > tightLimitKb)

        val testRes = ArchiveEngine.test(source, security = tightSecurity)
        assertIs<ArchiveResult.Failure>(testRes)
        val testErr = assertIs<ArchiveError.MemoryLimitExceeded>(testRes.error)
        assertEquals(tightLimitKb, testErr.limitKb)
        assertNotNull(testErr.requiredKb)
        assertTrue(testErr.requiredKb > tightLimitKb)

        val okDir = tempDir.resolve("tarxz-out-ok")
        val okExtract = ArchiveEngine.extract(source, okDir)
        assertIs<ArchiveResult.Success<ExtractReport>>(okExtract)
        assertEquals(payloadText, okExtract.value.extractedFiles.single().readText())
    }

    @Test
    fun sevenZRespectsMemoryLimitOnExtractAndTest() = runTest {
        val archive = createLargeDict7z()
        val source = ArchiveSource.File(archive)
        val tightSecurity = SecurityOptions(maxMemoryKb = tightLimitKb)

        val extractDir = tempDir.resolve("7z-out-fail")
        val extractRes = ArchiveEngine.extract(source, extractDir, ExtractOptions(security = tightSecurity))
        assertIs<ArchiveResult.Failure>(extractRes)
        val extractErr = assertIs<ArchiveError.MemoryLimitExceeded>(extractRes.error)
        assertEquals(tightLimitKb, extractErr.limitKb)
        assertNotNull(extractErr.requiredKb)
        assertTrue(extractErr.requiredKb > tightLimitKb)

        val testRes = ArchiveEngine.test(source, security = tightSecurity)
        assertIs<ArchiveResult.Failure>(testRes)
        val testErr = assertIs<ArchiveError.MemoryLimitExceeded>(testRes.error)
        assertEquals(tightLimitKb, testErr.limitKb)
        assertNotNull(testErr.requiredKb)
        assertTrue(testErr.requiredKb > tightLimitKb)

        val okDir = tempDir.resolve("7z-out-ok")
        val okExtract = ArchiveEngine.extract(source, okDir)
        assertIs<ArchiveResult.Success<ExtractReport>>(okExtract)
        assertEquals(payloadText, okExtract.value.extractedFiles.single().readText())

        val okTest = ArchiveEngine.test(source, security = SecurityOptions(maxMemoryKb = 32 * 1024))
        assertIs<ArchiveResult.Success<TestReport>>(okTest)
        assertEquals(1, okTest.value.entriesVerified)
    }

    @Test
    fun detectorPeeksXzPreset9TarWithoutExtensionWhileHugeDictStillExceedsLimit() = runTest {
        val tarBytes = ByteArrayOutputStream().use { bos ->
            TarArchiveOutputStream(bos, "UTF-8").use { tar ->
                val entry = TarArchiveEntry("hello.txt").apply {
                    size = payloadBytes.size.toLong()
                }
                tar.putArchiveEntry(entry)
                tar.write(payloadBytes)
                tar.closeArchiveEntry()
                tar.finish()
            }
            bos.toByteArray()
        }

        // Real xz -9 (64 MiB dictionary; requires ~65,640 KiB in xz-java) without .tar.xz extension.
        // Use MODE_FAST/MF_HC4 so the encoder fits inside the default 512 MiB test JVM heap while
        // emitting the exact same 64 MiB LZMA2 dictionary header as `xz -9`.
        val preset9Options = LZMA2Options(9).apply {
            mode = LZMA2Options.MODE_FAST
            matchFinder = LZMA2Options.MF_HC4
        }
        assertEquals(64 * 1024 * 1024, preset9Options.dictSize)
        val preset9Archive = tempDir.resolve("archive.bin")
        val preset9Bytes = ByteArrayOutputStream().use { bos ->
            XZOutputStream(bos, preset9Options).use { xz ->
                xz.write(tarBytes)
            }
            bos.toByteArray()
        }
        Files.write(preset9Archive, preset9Bytes)
        val detected = ArchiveDetector.detect(preset9Archive)
        assertNotNull(detected)
        assertEquals(ArchiveFormat.TAR_XZ, detected.format)

        // Rewrite the XZ block header's LZMA2 dictionary-size property from 64 MiB (28) to 96 MiB (29)
        // per the XZ spec formula dictSize = (2 | (p & 1)) << (p / 2 + 11), and recompute the block header CRC32.
        val hugeBytes = preset9Bytes.copyOf()
        val blockHeaderStart = 12 // 12-byte XZ stream header
        val headerSize = ((hugeBytes[blockHeaderStart].toInt() and 0xFF) + 1) * 4
        // Locate LZMA2 filter entry: filter id 0x21, size 0x01, props byte 28 (64 MiB).
        val filterIdx = (blockHeaderStart + 2 until blockHeaderStart + headerSize - 4).first { i ->
            hugeBytes[i] == 0x21.toByte() && hugeBytes[i + 1] == 0x01.toByte() && hugeBytes[i + 2] == 28.toByte()
        }
        hugeBytes[filterIdx + 2] = 29.toByte() // 96 MiB LZMA2 dictionary
        val crc = java.util.zip.CRC32()
        crc.update(hugeBytes, blockHeaderStart, headerSize - 4)
        val crcVal = crc.value.toInt()
        val crcOffset = blockHeaderStart + headerSize - 4
        hugeBytes[crcOffset] = (crcVal and 0xFF).toByte()
        hugeBytes[crcOffset + 1] = ((crcVal ushr 8) and 0xFF).toByte()
        hugeBytes[crcOffset + 2] = ((crcVal ushr 16) and 0xFF).toByte()
        hugeBytes[crcOffset + 3] = ((crcVal ushr 24) and 0xFF).toByte()

        val hugeArchive = tempDir.resolve("huge.bin")
        Files.write(hugeArchive, hugeBytes)
        val hugeDetected = ArchiveDetector.detect(hugeArchive)
        assertNotNull(hugeDetected)
        assertEquals(ArchiveFormat.XZ, hugeDetected.format)

        val limit80MbKb = 80 * 1024
        val listRes = ArchiveEngine.list(ArchiveSource.File(hugeArchive), maxMemoryKb = limit80MbKb)
        assertIs<ArchiveResult.Failure>(listRes)
        val listErr = assertIs<ArchiveError.MemoryLimitExceeded>(listRes.error)
        assertEquals(limit80MbKb, listErr.limitKb)
        assertNotNull(listErr.requiredKb)
        assertTrue(listErr.requiredKb > limit80MbKb)
    }
}
