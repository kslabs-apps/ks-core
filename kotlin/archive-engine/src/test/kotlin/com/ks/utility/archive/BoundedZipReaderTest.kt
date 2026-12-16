package com.ks.utility.archive

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

// issue: KU-053
// The bounded in-memory ZIP read path (AST-046): the checks of extraction, without a file.
class BoundedZipReaderTest {
    @TempDir
    lateinit var tmp: Path

    private fun zip(vararg entries: Pair<String, ByteArray>, stored: Boolean = false): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, data) in entries) {
                val e = ZipEntry(name)
                if (stored && !name.endsWith("/")) {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.compressedSize = data.size.toLong()
                    e.crc = CRC32().apply { update(data) }.value
                }
                zos.putNextEntry(e)
                zos.write(data)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun open(bytes: ByteArray, maxEntries: Int = 100, token: CancellationToken? = null): BoundedZipReader =
        (BoundedZipReader.open(ArchiveSource.Bytes(bytes, "t.zip"), maxEntries, token) as ArchiveResult.Success).value

    private fun <T> ArchiveResult<T>.error(): ArchiveError = (this as ArchiveResult.Failure).error

    @Test
    fun readsSelectedEntriesIntoMemoryAndSkipsDirectories() {
        val data = zip("a/" to ByteArray(0), "a/one.xml" to "<one/>".toByteArray(), "two.bin" to ByteArray(5000) { it.toByte() }, "skip.txt" to "x".toByteArray())
        open(data).use { r ->
            assertEquals(listOf("a/", "a/one.xml", "two.bin", "skip.txt"), r.entries.map { it.path })
            val res = r.readBytes { it.path != "skip.txt" }
            val parts = (res as ArchiveResult.Success).value
            assertEquals(listOf("a/one.xml", "two.bin"), parts.map { it.entry.path })
            assertContentEquals("<one/>".toByteArray(), parts[0].bytes)
            assertContentEquals(ByteArray(5000) { it.toByte() }, parts[1].bytes)
            // The same index serves a second read.
            val report = (r.read(select = { it.path == "skip.txt" }) { _, input -> input.readBytes() } as ArchiveResult.Success).value
            assertEquals(1, report.entriesRead)
            assertEquals(1L, report.totalBytesRead)
        }
    }

    @Test
    fun aCorruptEntryFailsItsCrcEvenWhenTheConsumerReadsOnlyThePrefix() {
        val payload = ByteArray(4000) { (it % 251).toByte() }
        val data = zip("p.bin" to payload, stored = true)
        // Flip the last payload byte (stored, so the bytes are verbatim in the file).
        val idx = 30 + u16(data, 26) + u16(data, 28) + payload.size - 1
        data[idx] = (data[idx] + 1).toByte()
        open(data).use { r ->
            val res = r.read(select = { true }) { _, input -> input.read() }
            val err = res.error()
            assertIs<ArchiveError.CorruptArchive>(err)
            assertTrue("CRC" in err.detail)
            assertIs<ArchiveError.CorruptArchive>(r.readBytes { true }.error())
        }
    }

    private fun u16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    @Test
    fun actualBytesAreBoundedPerEntryInTotalAndByRatio() {
        val data = zip("a.bin" to ByteArray(3000), "b.bin" to ByteArray(3000))
        open(data).use { r ->
            val perEntry = r.readBytes(ZipReadOptions(SecurityOptions(maxEntryBytes = 2000, minBytesForRatioWarning = Long.MAX_VALUE))) { true }.error()
            assertIs<ArchiveError.QuotaExceeded>(perEntry)
            val total = r.readBytes(ZipReadOptions(SecurityOptions(maxTotalBytes = 5000, minBytesForRatioWarning = Long.MAX_VALUE))) { true }.error()
            assertIs<ArchiveError.QuotaExceeded>(total)
            assertEquals("b.bin", total.entryPath)
            val ratio = r.readBytes(
                ZipReadOptions(SecurityOptions(maxCompressionRatio = 2.0, minBytesForRatioWarning = 100, ratioWarningHandler = { _, _, _, _ -> false })),
            ) { true }.error()
            assertIs<ArchiveError.SuspiciousCompressionRatio>(ratio)
            val ok = r.readBytes(ZipReadOptions(SecurityOptions(maxTotalBytes = 6000))) { true }
            assertIs<ArchiveResult.Success<*>>(ok)
        }
    }

    @Test
    fun entryCountIsBoundedAtOpenAndPerRead() {
        val data = zip("1" to byteArrayOf(1), "2" to byteArrayOf(2), "3" to byteArrayOf(3))
        val tooMany = BoundedZipReader.open(ArchiveSource.Bytes(data), maxEntries = 2).error()
        assertIs<ArchiveError.EntryLimitExceeded>(tooMany)
        open(data).use { r ->
            assertIs<ArchiveError.EntryLimitExceeded>(r.readBytes(ZipReadOptions(SecurityOptions(maxEntries = 2))) { true }.error())
        }
    }

    @Test
    fun unsafePathsFailOrAreSkippedByPolicy() {
        val data = zip("ok.txt" to "ok".toByteArray(), "../evil.txt" to "evil".toByteArray(), "/abs.txt" to "abs".toByteArray())
        open(data).use { r ->
            val fail = r.readBytes { true }.error()
            assertIs<ArchiveError.SecurityViolation>(fail)
            assertEquals(UnsafeEntryReason.PATH_TRAVERSAL, fail.reason)
            val abs = r.readBytes { it.path == "/abs.txt" }.error()
            assertIs<ArchiveError.SecurityViolation>(abs)
            assertEquals(UnsafeEntryReason.ABSOLUTE_PATH, abs.reason)
            val skip = r.read(ZipReadOptions(SecurityOptions(unsafePathPolicy = UnsafePathPolicy.SKIP_AND_REPORT)), { true }) { _, i -> i.readBytes() }
            val report = (skip as ArchiveResult.Success).value
            assertEquals(1, report.entriesRead)
            assertEquals(setOf("../evil.txt", "/abs.txt"), report.skippedUnsafeEntries.map { it.entryPath }.toSet())
        }
    }

    @Test
    fun cancellationStopsBeforeOpenBetweenEntriesAndMidStream() {
        val data = zip("a" to ByteArray(200_000) { it.toByte() }, "b" to ByteArray(10))
        val pre = CancellationToken().apply { cancel() }
        assertIs<ArchiveError.Cancelled>(BoundedZipReader.open(ArchiveSource.Bytes(data), cancellationToken = pre).error())
        open(data).use { r ->
            val between = CancellationToken()
            val seen = mutableListOf<String>()
            val res = r.read(ZipReadOptions(cancellationToken = between), { true }) { e, i ->
                i.readBytes()
                seen += e.path
                between.cancel()
            }
            assertIs<ArchiveError.Cancelled>(res.error())
            assertEquals(listOf("a"), seen)

            val mid = CancellationToken()
            val res2 = r.read(ZipReadOptions(cancellationToken = mid), { true }) { _, i ->
                i.read(ByteArray(1000))
                mid.cancel()
                try {
                    i.readBytes()
                } catch (_: IOException) {
                    // A consumer that swallows the stop cannot hide it.
                }
            }
            assertIs<ArchiveError.Cancelled>(res2.error())
        }
    }

    @Test
    fun aConsumersOwnExceptionPropagatesAndEncryptedEntriesNeedAPassword() {
        val data = zip("a" to byteArrayOf(1, 2, 3))
        open(data).use { r ->
            class Boom : RuntimeException()
            assertFailsWith<Boom> { r.read(select = { true }) { _, _ -> throw Boom() } }
        }
        // A WinZip AES-256 entry made by the engine's own writer.
        val src = Files.write(tmp.resolve("s.txt"), "secret".toByteArray())
        val out = tmp.resolve("enc.zip")
        val created = kotlinx.coroutines.runBlocking {
            ArchiveEngine.create(
                out,
                listOf(CreateInput(src, "s.txt")),
                CreateOptions(format = ArchiveFormat.ZIP, encryption = CreateEncryption.WinZipAes256("pw".toCharArray())),
            )
        }
        assertIs<ArchiveResult.Success<*>>(created)
        (BoundedZipReader.open(ArchiveSource.File(out)) as ArchiveResult.Success).value.use { r ->
            assertIs<ArchiveError.PasswordRequired>(r.readBytes { true }.error())
            val ok = r.readBytes(ZipReadOptions(password = "pw".toCharArray())) { true }
            assertContentEquals("secret".toByteArray(), (ok as ArchiveResult.Success).value.single().bytes)
            val wrong = r.readBytes(ZipReadOptions(password = "no".toCharArray())) { true }.error()
            assertTrue(wrong is ArchiveError.WrongPassword || wrong is ArchiveError.AuthenticationFailed, "$wrong")
        }
    }

    @Test
    fun malformedInputIsACorruptArchiveNotACrash() {
        assertIs<ArchiveError.CorruptArchive>(BoundedZipReader.open(ArchiveSource.Bytes(ByteArray(10))).error())
        assertIs<ArchiveError.CorruptArchive>(BoundedZipReader.open(ArchiveSource.Bytes(ByteArray(100) { 0x50 })).error())
        val missing = BoundedZipReader.open(ArchiveSource.File(tmp.resolve("none.zip"))).error()
        assertIs<ArchiveError.IoError>(missing)
        // A truncated archive: the central directory points past the data.
        val good = zip("a" to ByteArray(100) { 7 })
        val cut = good.copyOfRange(0, 20) + good.copyOfRange(good.size - 100, good.size)
        val res = BoundedZipReader.open(ArchiveSource.Bytes(cut))
        if (res is ArchiveResult.Success) {
            res.value.use { assertTrue(it.readBytes { true } is ArchiveResult.Failure) }
        } else {
            assertIs<ArchiveError.CorruptArchive>(res.error())
        }
    }

    // AST-040: a compression method the engine does not have is an explicit result, never a
    // silent partial one, in memory and when extracting.
    @Test
    fun anUnsupportedMethodIsAnExplicitResultNotPartialOutput() {
        val data = zip("first.txt" to "fine".toByteArray(), "second.bin" to "zstd?".toByteArray(), stored = true)
        // Mark the second entry as method 93 (Zstandard), in its local header and the central directory.
        val lfh2 = 30 + u16(data, 26) + u16(data, 28) + 4
        check(u32(data, lfh2) == 0x04034b50L)
        data[lfh2 + 8] = 93
        val eocd = data.size - 22
        var cd = u32(data, eocd + 16).toInt()
        cd += 46 + u16(data, cd + 28) + u16(data, cd + 30) + u16(data, cd + 32)
        check(u32(data, cd) == 0x02014b50L)
        data[cd + 10] = 93
        open(data).use { r ->
            assertEquals("Method-93", r.entries[1].compressionMethod)
            val err = r.readBytes { true }.error()
            assertIs<ArchiveError.UnsupportedFeature>(err)
            assertEquals(ArchiveFormat.ZIP, err.format)
        }
        val out = tmp.resolve("out")
        val res = kotlinx.coroutines.runBlocking { ArchiveEngine.extract(ArchiveSource.Bytes(data, "m.zip"), out) }
        assertIs<ArchiveError.UnsupportedFeature>(res.error())
        // Nothing half-written is left behind under a final or temporary name.
        val left = Files.walk(out).use { s -> s.filter { Files.isRegularFile(it) }.map { out.relativize(it).toString() }.toList() }
        assertTrue(left.none { it.startsWith("second") || it.endsWith(".tmp") }, "$left")
    }

    private fun u32(b: ByteArray, at: Int): Long = (u16(b, at) or (u16(b, at + 2) shl 16)).toLong() and 0xFFFFFFFFL
}
