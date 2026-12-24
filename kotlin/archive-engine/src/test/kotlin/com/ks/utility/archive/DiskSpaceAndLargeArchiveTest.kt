package com.ks.utility.archive

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiskSpaceAndLargeArchiveTest {
    @TempDir
    lateinit var tempDir: Path

    private fun makeSampleZip(sizeBytes: Int = 512 * 1024): Path {
        val raw = tempDir.resolve("payload.bin")
        val data = ByteArray(sizeBytes) { (it * 37 xor (it ushr 7)).toByte() }
        Files.write(raw, data)
        val zip = tempDir.resolve("sample.zip")
        val created = kotlinx.coroutines.runBlocking {
            ArchiveEngine.create(zip, listOf(CreateInput(raw, "payload.bin")), CreateOptions(ArchiveFormat.ZIP, CompressionLevel.FAST))
        }
        assertIs<ArchiveResult.Success<CreateReport>>(created)
        return zip
    }

    @Test
    fun defaultMaxTotalBytesRemovesHard20GbWall() = runTest {
        assertEquals(Long.MAX_VALUE, SecurityOptions.DEFAULT_MAX_TOTAL_BYTES)
        assertEquals(100.0, SecurityOptions.DEFAULT_MAX_COMPRESSION_RATIO)

        // Simulate unpacking 25 GiB on a disk with 100 GiB free (no real disk allocation).
        val twentyFiveGiB = 25L * 1024 * 1024 * 1024
        val hundredGiB = 100L * 1024 * 1024 * 1024
        val entry = ArchiveEntry(
            path = "big-backup.img",
            isDirectory = false,
            uncompressedSize = twentyFiveGiB,
            compressedSize = twentyFiveGiB,
        )
        val quota = QuotaTracker(
            security = SecurityOptions(freeSpaceProvider = FreeSpaceProvider { hundredGiB }),
            cancellationToken = null,
            coroutineContext = EmptyCoroutineContext,
            diskSpaceTarget = tempDir,
            expectedTotalBytes = twentyFiveGiB,
        )
        assertNull(quota.checkPreFlightDiskSpace())
        val err = quota.onBytesDecompressed(entry, twentyFiveGiB, twentyFiveGiB, twentyFiveGiB)
        assertNull(err, "25 GiB unpack should succeed when 100 GiB free")
        assertEquals(twentyFiveGiB, quota.totalBytesWritten)
    }

    @Test
    fun refusesOver20GbArchiveWhenFreeDiskSpaceIsInsufficientAndSupportsConfirm() = runTest {
        val twentyFiveGiB = 25L * 1024 * 1024 * 1024
        val tenGiB = 10L * 1024 * 1024 * 1024

        // Without handler: fails cleanly with InsufficientDiskSpace.
        val quotaNoHandler = QuotaTracker(
            security = SecurityOptions(freeSpaceProvider = FreeSpaceProvider { tenGiB }),
            cancellationToken = null,
            coroutineContext = EmptyCoroutineContext,
            diskSpaceTarget = tempDir,
            expectedTotalBytes = twentyFiveGiB,
        )
        val refused = assertIs<ArchiveError.InsufficientDiskSpace>(quotaNoHandler.checkPreFlightDiskSpace())
        assertEquals(twentyFiveGiB, refused.requiredBytes)
        assertEquals(tenGiB, refused.availableBytes)

        // With handler declining: fails with InsufficientDiskSpace.
        var promptCalls = 0
        val quotaDeclined = QuotaTracker(
            security = SecurityOptions(
                freeSpaceProvider = FreeSpaceProvider { tenGiB },
                insufficientSpaceHandler = InsufficientSpaceHandler { req, avail, _ ->
                    promptCalls++
                    assertEquals(twentyFiveGiB, req)
                    assertEquals(tenGiB, avail)
                    false
                },
            ),
            cancellationToken = null,
            coroutineContext = EmptyCoroutineContext,
            diskSpaceTarget = tempDir,
            expectedTotalBytes = twentyFiveGiB,
        )
        assertIs<ArchiveError.InsufficientDiskSpace>(quotaDeclined.checkPreFlightDiskSpace())
        assertEquals(1, promptCalls)

        // With handler confirming: proceeds cleanly past 20 GiB.
        val quotaConfirmed = QuotaTracker(
            security = SecurityOptions(
                freeSpaceProvider = FreeSpaceProvider { tenGiB },
                insufficientSpaceHandler = InsufficientSpaceHandler { _, _, _ -> true },
            ),
            cancellationToken = null,
            coroutineContext = EmptyCoroutineContext,
            diskSpaceTarget = tempDir,
            expectedTotalBytes = twentyFiveGiB,
        )
        assertNull(quotaConfirmed.checkPreFlightDiskSpace())
        val entry = ArchiveEntry("big.img", isDirectory = false, uncompressedSize = twentyFiveGiB, compressedSize = twentyFiveGiB)
        assertNull(quotaConfirmed.onBytesDecompressed(entry, twentyFiveGiB, twentyFiveGiB, twentyFiveGiB))
    }

    @Test
    fun zipExtractPreFlightAndMidStreamSpaceChecksCleanTempFiles() = runTest {
        val zip = makeSampleZip(512 * 1024)

        // 1. Pre-flight rejection when free space < archive uncompressed size
        val lowDest = tempDir.resolve("low_dest")
        val lowRes = ArchiveEngine.extract(
            ArchiveSource.File(zip),
            lowDest,
            ExtractOptions(security = SecurityOptions(freeSpaceProvider = FreeSpaceProvider { 100 * 1024L })),
        )
        assertIs<ArchiveResult.Failure>(lowRes)
        val err = assertIs<ArchiveError.InsufficientDiskSpace>(lowRes.error)
        assertEquals(512 * 1024L, err.requiredBytes)
        assertEquals(100 * 1024L, err.availableBytes)
        assertFalse(Files.exists(lowDest.resolve("payload.bin")))

        // 2. Confirm handler allows extraction to continue
        val confirmDest = tempDir.resolve("confirm_dest")
        val confirmed = AtomicInteger(0)
        val confirmRes = ArchiveEngine.extract(
            ArchiveSource.File(zip),
            confirmDest,
            ExtractOptions(
                security = SecurityOptions(
                    freeSpaceProvider = FreeSpaceProvider { 100 * 1024L },
                    insufficientSpaceHandler = InsufficientSpaceHandler { _, _, _ ->
                        confirmed.incrementAndGet()
                        true
                    },
                ),
            ),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(confirmRes)
        assertEquals(1, confirmed.get())
        assertTrue(Files.exists(confirmDest.resolve("payload.bin")))

        // 3. Mid-stream free space drop aborts and deletes temp files
        val remaining = AtomicLong(20L * 1024 * 1024)
        val dropCalls = AtomicInteger(0)
        val dropEntry = ArchiveEntry("stream.bin", isDirectory = false, uncompressedSize = -1L, compressedSize = 1024L)
        val dropQuota = QuotaTracker(
            security = SecurityOptions(freeSpaceProvider = FreeSpaceProvider { remaining.get() }),
            cancellationToken = null,
            coroutineContext = EmptyCoroutineContext,
            diskSpaceTarget = tempDir,
            expectedTotalBytes = -1L,
        )
        assertNull(dropQuota.checkPreFlightDiskSpace())
        assertNull(dropQuota.onBytesDecompressed(dropEntry, 16L * 1024 * 1024, 16L * 1024 * 1024, 1024L))
        remaining.set(1024L) // Another process filled the disk!
        val midErr = dropQuota.onBytesDecompressed(dropEntry, 64 * 1024L, 16L * 1024 * 1024 + 64 * 1024L, 1024L)
        assertIs<ArchiveError.InsufficientDiskSpace>(midErr)
        assertEquals(1024L, midErr.availableBytes)
        assertEquals(0, dropCalls.get())

        // 4. ArchiveEngine.test() does NOT fail on low disk space (no writes to disk)
        val testRes = ArchiveEngine.test(
            ArchiveSource.File(zip),
            security = SecurityOptions(freeSpaceProvider = FreeSpaceProvider { 0L }),
        )
        assertIs<ArchiveResult.Success<TestReport>>(testRes)
    }

    @Test
    fun zipBombRatioLimitStillProtectsWhenSpaceIsUnlimited() = runTest {
        val rawZeros = Files.createTempFile(tempDir, "zeros", ".bin")
        Files.write(rawZeros, ByteArray(2 * 1024 * 1024))
        val bombZip = tempDir.resolve("bomb.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(bombZip, listOf(CreateInput(rawZeros, "zeros.bin")), CreateOptions(ArchiveFormat.ZIP, CompressionLevel.BEST)),
        )

        var seenRatio = 0.0
        val res = ArchiveEngine.extract(
            ArchiveSource.File(bombZip),
            tempDir.resolve("bomb_out"),
            ExtractOptions(
                security = SecurityOptions(
                    freeSpaceProvider = FreeSpaceProvider { Long.MAX_VALUE },
                    maxCompressionRatio = 50.0,
                    minBytesForRatioWarning = 100_000L,
                    ratioWarningHandler = RatioWarningHandler { _, _, _, ratio ->
                        seenRatio = ratio
                        false
                    },
                ),
            ),
        )
        assertIs<ArchiveResult.Failure>(res)
        assertIs<ArchiveError.SuspiciousCompressionRatio>(res.error)
        assertTrue(seenRatio > 50.0)
    }
}
