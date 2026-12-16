package com.ks.utility.archive

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmartExtractAndCancelTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun smartExtractPlannerHandlesSingleRootAndMultiFileLayouts() = runTest {
        val base = Files.createDirectories(tempDir.resolve("extract_base"))

        // 1. Single root folder (even with __MACOSX metadata) -> no extra subfolder
        val singleRootEntries = listOf(
            ArchiveEntry("my-project/", true, 0L, 0L),
            ArchiveEntry("my-project/README.md", false, 100L, 60L),
            ArchiveEntry("my-project/src/Main.kt", false, 200L, 120L),
            ArchiveEntry("__MACOSX/my-project/._README.md", false, 50L, 40L),
        )
        val planSingle = ArchiveEngine.planSmartExtract("my-project.zip", singleRootEntries, base)
        assertEquals(SmartExtractReason.SINGLE_ROOT_DIRECTORY, planSingle.reason)
        assertFalse(planSingle.usedSubfolder)
        assertEquals(base, planSingle.targetDirectory)
        assertEquals("my-project", planSingle.singleRootName)

        // 2. Single root file -> directly in base directory
        val singleFileEntries = listOf(ArchiveEntry("notes.txt", false, 50L, 30L))
        val planFile = ArchiveEngine.planSmartExtract("notes.zip", singleFileEntries, base)
        assertEquals(SmartExtractReason.SINGLE_ROOT_FILE, planFile.reason)
        assertFalse(planFile.usedSubfolder)
        assertEquals(base, planFile.targetDirectory)

        // 3. Multi-file archive -> auto-creates <archive-name>/ subfolder
        val multiEntries = listOf(
            ArchiveEntry("a.txt", false, 10L, 10L),
            ArchiveEntry("b.txt", false, 20L, 15L),
        )
        val planMulti = ArchiveEngine.planSmartExtract("photos.tar.gz", multiEntries, base)
        assertEquals(SmartExtractReason.MULTI_TOP_LEVEL_ITEMS, planMulti.reason)
        assertTrue(planMulti.usedSubfolder)
        assertEquals(base.resolve("photos"), planMulti.targetDirectory)

        // 4. End-to-end Smart Extraction on real ZIP & TAR.GZ archives
        val f1 = Files.writeString(tempDir.resolve("one.txt"), "one")
        val f2 = Files.writeString(tempDir.resolve("two.txt"), "two")
        val multiZip = tempDir.resolve("bundle.tar.gz")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(
                multiZip,
                listOf(CreateInput(f1), CreateInput(f2)),
                CreateOptions(ArchiveFormat.TAR_GZ),
            ),
        )
        val realDest = Files.createDirectories(tempDir.resolve("real_smart"))
        val extMulti = ArchiveEngine.extract(
            ArchiveSource.File(multiZip),
            realDest,
            ExtractOptions(smartExtract = true),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(extMulti)
        assertEquals(realDest.toRealPath().resolve("bundle"), extMulti.value.targetDirectory)
        assertEquals("one", Files.readString(realDest.resolve("bundle/one.txt")))
        assertEquals("two", Files.readString(realDest.resolve("bundle/two.txt")))

        // Existing non-empty subfolder triggers auto-rename
        val planAgain = ArchiveEngine.planSmartExtract("bundle.tar.gz", multiEntries, realDest)
        assertEquals(realDest.resolve("bundle (1)"), planAgain.targetDirectory)

        // Single-root ZIP extracts without extra wrapper folder
        val rootFolder = Files.createDirectories(tempDir.resolve("app-release"))
        Files.writeString(rootFolder.resolve("app.txt"), "payload")
        val singleZip = tempDir.resolve("app-release.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(singleZip, listOf(CreateInput(rootFolder)), CreateOptions(ArchiveFormat.ZIP)),
        )
        val singleOut = Files.createDirectories(tempDir.resolve("single_smart"))
        val extSingle = ArchiveEngine.extract(
            ArchiveSource.File(singleZip),
            singleOut,
            ExtractOptions(smartExtract = true),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(extSingle)
        assertEquals(singleOut.toRealPath(), extSingle.value.targetDirectory)
        assertEquals("payload", Files.readString(singleOut.resolve("app-release/app.txt")))
        assertNull(extSingle.value.smartExtractPlan?.takeIf { it.usedSubfolder })
    }

    @Test
    fun midStreamCancellationCleansTempFilesAndLeavesNoPartialOutput() = runTest {
        val bigFile = tempDir.resolve("big.bin")
        val payload = ByteArray(1024 * 1024) { (it * 13).toByte() }
        Files.write(bigFile, payload)

        val zipPath = tempDir.resolve("cancel.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(
                zipPath,
                listOf(CreateInput(bigFile)),
                CreateOptions(ArchiveFormat.ZIP, CompressionLevel.STORE),
            ),
        )

        val token = CancellationToken()
        val dest = Files.createDirectories(tempDir.resolve("cancel_out"))
        val res = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            dest,
            ExtractOptions(
                cancellationToken = token,
                progressListener = ProgressListener { progress ->
                    if (progress.bytesProcessed > 0) {
                        token.cancel()
                    }
                },
            ),
        )
        assertIs<ArchiveResult.Failure>(res)
        assertEquals(ArchiveError.Cancelled, res.error)
        assertFalse(Files.exists(dest.resolve("big.bin")))
        Files.walk(dest).use { s ->
            assertTrue(s.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }

        // Cancel during create as well
        val createToken = CancellationToken()
        val cancelledArchive = tempDir.resolve("never_created.zip")
        val createCancelled = ArchiveEngine.create(
            cancelledArchive,
            listOf(CreateInput(bigFile)),
            CreateOptions(
                format = ArchiveFormat.ZIP,
                compressionLevel = CompressionLevel.FAST,
                cancellationToken = createToken,
                progressListener = ProgressListener { progress ->
                    if (progress.bytesProcessed > 0) createToken.cancel()
                },
            ),
        )
        assertIs<ArchiveResult.Failure>(createCancelled)
        assertEquals(ArchiveError.Cancelled, createCancelled.error)
        assertFalse(Files.exists(cancelledArchive))
        Files.walk(tempDir).use { s ->
            assertTrue(s.noneMatch { it.fileName.toString().startsWith(".ks-zip-create-") })
        }
    }
}
