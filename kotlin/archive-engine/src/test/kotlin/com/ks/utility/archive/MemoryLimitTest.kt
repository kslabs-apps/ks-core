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
}
