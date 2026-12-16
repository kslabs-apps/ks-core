package com.ks.utility.archive

import com.ks.utility.archive.unrar.UnrarNative
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RarBackendTest {
    @TempDir
    lateinit var tempDir: Path

    private fun copyFixture(name: String, targetDir: Path = tempDir): Path {
        val stream = javaClass.getResourceAsStream("/rar/$name")
            ?: error("Missing test fixture resource: /rar/$name")
        val dest = targetDir.resolve(name)
        Files.createDirectories(dest.parent)
        stream.use { Files.write(dest, it.readBytes()) }
        return dest
    }

    private fun fixtureBytes(name: String): ByteArray {
        val stream = javaClass.getResourceAsStream("/rar/$name")
            ?: error("Missing test fixture resource: /rar/$name")
        return stream.use { it.readBytes() }
    }

    private fun expectedPatternBytes(prefix: String, count: Int): ByteArray {
        val out = ByteArray(count * 32)
        val md = MessageDigest.getInstance("SHA-256")
        for (i in 0 until count) {
            val digest = md.digest("$prefix-$i".toByteArray(Charsets.UTF_8))
            System.arraycopy(digest, 0, out, i * 32, 32)
        }
        return out
    }

    @Test
    fun nativeLibraryLoadsAndCapabilitiesReportRarAvailable() = runTest {
        val state = UnrarNative.state()
        assertIs<UnrarNative.LoadState.Ready>(state, "Expected bundled UnRAR JNI library to load on host OS, got: $state")
        assertTrue(state.dllVersion >= 8, "Unexpected UnRAR DLL version: ${state.dllVersion}")

        val caps = ArchiveEngine.capabilities().formats[ArchiveFormat.RAR]
        assertNotNull(caps)
        assertTrue(caps.canExtract)
        assertFalse(caps.canCreate)
        assertTrue(caps.supportsEncryption)

        val src = Files.writeString(tempDir.resolve("a.txt"), "x")
        val createRes = ArchiveEngine.create(
            tempDir.resolve("out.rar"),
            listOf(CreateInput(src)),
            CreateOptions(ArchiveFormat.RAR),
        )
        assertIs<ArchiveResult.Failure>(createRes)
        assertIs<ArchiveError.UnsupportedFormat>(createRes.error)
    }

    @Test
    fun rar4BasicListTestAndExtractWithUnicode() = runTest {
        val rar = copyFixture("rar4-basic.rar")
        val detected = ArchiveEngine.detect(rar)
        assertNotNull(detected)
        assertEquals(ArchiveFormat.RAR, detected.format)
        assertTrue(detected.detectedByMagic)

        val listing = ArchiveEngine.list(ArchiveSource.File(rar))
        assertIs<ArchiveResult.Success<ArchiveListing>>(listing)
        assertEquals(ArchiveFormat.RAR, listing.value.format)
        assertFalse(listing.value.isHeaderEncrypted)
        assertFalse(listing.value.hasEncryptedEntries)
        assertTrue(listing.value.entries.any { it.path == "hello.txt" })
        assertTrue(listing.value.entries.any { it.path == "nested/info.txt" })
        assertTrue(listing.value.entries.any { it.path == "nested/नमस्ते.txt" })

        val testRes = ArchiveEngine.test(ArchiveSource.File(rar))
        assertIs<ArchiveResult.Success<TestReport>>(testRes)
        assertTrue(testRes.value.entriesVerified >= 3)

        val dest = tempDir.resolve("out_rar4")
        val extractRes = ArchiveEngine.extract(ArchiveSource.File(rar), dest)
        assertIs<ArchiveResult.Success<ExtractReport>>(extractRes)
        assertEquals("Hello from RAR4!\n", Files.readString(dest.resolve("hello.txt")))
        assertEquals("Nested RAR4 file\n", Files.readString(dest.resolve("nested/info.txt")))
        assertEquals("नमस्ते RAR4 दुनिया", Files.readString(dest.resolve("nested/नमस्ते.txt")))

        // Also verify ArchiveSource.Bytes path for RAR
        val bytesOut = tempDir.resolve("out_rar4_bytes")
        val bytesRes = ArchiveEngine.extract(ArchiveSource.Bytes(fixtureBytes("rar4-basic.rar"), "mem.rar"), bytesOut)
        assertIs<ArchiveResult.Success<ExtractReport>>(bytesRes)
        assertEquals("नमस्ते RAR4 दुनिया", Files.readString(bytesOut.resolve("nested/नमस्ते.txt")))
    }

    @Test
    fun rar5BasicListTestExtractSmartExtractAndConflictPolicies() = runTest {
        val rar = copyFixture("rar5-basic.rar")
        val listing = ArchiveEngine.list(ArchiveSource.File(rar))
        assertIs<ArchiveResult.Success<ArchiveListing>>(listing)
        assertTrue(listing.value.rootTree.fileCount >= 4)

        val testRes = ArchiveEngine.test(ArchiveSource.File(rar))
        assertIs<ArchiveResult.Success<TestReport>>(testRes)
        assertTrue(testRes.value.entriesVerified >= 4)

        // Smart extract: single root directory "sample" extracts directly into dest
        val dest = tempDir.resolve("out_rar5")
        val extractRes = ArchiveEngine.extract(
            ArchiveSource.File(rar),
            dest,
            ExtractOptions(smartExtract = true),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(extractRes)
        val plan = extractRes.value.smartExtractPlan
        assertNotNull(plan)
        assertFalse(plan.usedSubfolder)
        assertEquals(SmartExtractReason.SINGLE_ROOT_DIRECTORY, plan.reason)
        assertEquals("Hello KS ZipExtractor RAR5!\nHello KS ZipExtractor RAR5!\n", Files.readString(dest.resolve("sample/hello.txt")))
        assertContentEquals(ByteArray(0), Files.readAllBytes(dest.resolve("sample/empty.bin")))
        assertEquals("UTF-8 पाठ और इमोजी 🎉", Files.readString(dest.resolve("sample/docs/हिंदी/नमस्ते-notes.txt")))
        assertContentEquals(
            ByteArray(4096) { (it * 31).toByte() },
            Files.readAllBytes(dest.resolve("sample/docs/binary.dat")),
        )

        // Conflict policies
        Files.writeString(dest.resolve("sample/hello.txt"), "local-override")
        val skipped = ArchiveEngine.extract(
            ArchiveSource.File(rar),
            dest,
            ExtractOptions(
                entryFilter = { it.path == "sample/hello.txt" },
                conflictPolicy = ConflictPolicy.SKIP,
            ),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(skipped)
        assertEquals(listOf("sample/hello.txt"), skipped.value.skippedConflicts)
        assertEquals("local-override", Files.readString(dest.resolve("sample/hello.txt")))

        val renamed = ArchiveEngine.extract(
            ArchiveSource.File(rar),
            dest,
            ExtractOptions(
                entryFilter = { it.path == "sample/hello.txt" },
                conflictPolicy = ConflictPolicy.AUTO_RENAME,
            ),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(renamed)
        assertTrue(Files.exists(dest.resolve("sample/hello (1).txt")))
    }

    @Test
    fun rar5SolidArchiveFullAndSelectiveExtraction() = runTest {
        val rar = copyFixture("rar5-solid.rar")

        val testRes = ArchiveEngine.test(ArchiveSource.File(rar))
        assertIs<ArchiveResult.Success<TestReport>>(testRes)
        assertEquals(3, testRes.value.entriesVerified)

        // Selective extraction of the LAST file in a solid block requires skipping a.txt and b.txt
        // through the solid dictionary without writing them to disk.
        val selectiveOut = tempDir.resolve("out_solid_sel")
        val selRes = ArchiveEngine.extract(
            ArchiveSource.File(rar),
            selectiveOut,
            ExtractOptions(entryFilter = { it.path == "c.txt" }),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(selRes)
        assertFalse(Files.exists(selectiveOut.resolve("a.txt")))
        assertFalse(Files.exists(selectiveOut.resolve("b.txt")))
        assertEquals("Charlie-solid-block-content-12345\n".repeat(120), Files.readString(selectiveOut.resolve("c.txt")))

        // Full extraction
        val fullOut = tempDir.resolve("out_solid_full")
        val fullRes = ArchiveEngine.extract(ArchiveSource.File(rar), fullOut)
        assertIs<ArchiveResult.Success<ExtractReport>>(fullRes)
        assertEquals("Alpha-solid-block-content-12345\n".repeat(120), Files.readString(fullOut.resolve("a.txt")))
        assertEquals("Bravo-solid-block-content-12345\n".repeat(120), Files.readString(fullOut.resolve("b.txt")))
        assertEquals("Charlie-solid-block-content-12345\n".repeat(120), Files.readString(fullOut.resolve("c.txt")))
    }

    @Test
    fun rar5PartAndRar4OldMultiVolumeDiscoveryListingAndExtraction() = runTest {
        val mv5Dir = Files.createDirectories(tempDir.resolve("mv5"))
        val p1 = copyFixture("rar5-multivol.part1.rar", mv5Dir)
        val p2 = copyFixture("rar5-multivol.part2.rar", mv5Dir)
        val p3 = copyFixture("rar5-multivol.part3.rar", mv5Dir)

        assertEquals(listOf(p1, p2, p3), ArchiveEngine.discoverVolumes(p1))
        assertEquals(listOf(p1, p2, p3), ArchiveEngine.discoverVolumes(p2))

        val list5 = ArchiveEngine.list(ArchiveSource.File(p1))
        assertIs<ArchiveResult.Success<ArchiveListing>>(list5)
        // Split file spanning 3 volumes must be deduplicated to 1 entry in listing
        assertEquals(1, list5.value.entries.size)
        assertEquals("stream.bin", list5.value.entries.single().path)
        assertEquals(120L * 32L, list5.value.entries.single().uncompressedSize)

        val out5 = tempDir.resolve("out_mv5")
        val ext5 = ArchiveEngine.extract(ArchiveSource.MultiVolume(listOf(p1, p2, p3)), out5)
        assertIs<ArchiveResult.Success<ExtractReport>>(ext5)
        assertContentEquals(expectedPatternBytes("mv5", 120), Files.readAllBytes(out5.resolve("stream.bin")))

        // Missing volume fails cleanly with IoError (never loops infinitely)
        val brokenDir = Files.createDirectories(tempDir.resolve("mv5_missing"))
        val onlyP1 = copyFixture("rar5-multivol.part1.rar", brokenDir)
        val missingRes = ArchiveEngine.extract(ArchiveSource.File(onlyP1), tempDir.resolve("out_missing"))
        assertIs<ArchiveResult.Failure>(missingRes)
        assertIs<ArchiveError.IoError>(missingRes.error)

        // Old-style RAR4 .rar + .r00 multi-volume
        val mv4Dir = Files.createDirectories(tempDir.resolve("mv4"))
        val v0 = copyFixture("rar4-oldvol.rar", mv4Dir)
        val v1 = copyFixture("rar4-oldvol.r00", mv4Dir)
        assertEquals(listOf(v0, v1), ArchiveEngine.discoverVolumes(v0))

        val out4 = tempDir.resolve("out_mv4")
        val ext4 = ArchiveEngine.extract(ArchiveSource.File(v0), out4)
        assertIs<ArchiveResult.Success<ExtractReport>>(ext4)
        assertContentEquals(expectedPatternBytes("mv4", 120), Files.readAllBytes(out4.resolve("legacy.bin")))
    }

    @Test
    fun rar5EncryptedDataMissingWrongAndRightPassword() = runTest {
        val rar = copyFixture("rar5-encrypted.rar")

        // Headers are readable without password
        val listing = ArchiveEngine.list(ArchiveSource.File(rar))
        assertIs<ArchiveResult.Success<ArchiveListing>>(listing)
        assertFalse(listing.value.isHeaderEncrypted)
        assertTrue(listing.value.hasEncryptedEntries)
        assertEquals(EncryptionMethod.RAR, listing.value.entries.first().encryptionMethod)

        // Missing password fails cleanly
        val noPw = ArchiveEngine.extract(ArchiveSource.File(rar), tempDir.resolve("enc_nopw"))
        assertIs<ArchiveResult.Failure>(noPw)
        assertIs<ArchiveError.PasswordRequired>(noPw.error)
        assertFalse(noPw.error.headerEncrypted)

        // Wrong password fails cleanly and leaves zero output or temp files
        val wrongDir = tempDir.resolve("enc_wrong")
        val wrongPw = ArchiveEngine.extract(
            ArchiveSource.File(rar),
            wrongDir,
            ExtractOptions(password = "WrongPassword!".toCharArray()),
        )
        assertIs<ArchiveResult.Failure>(wrongPw)
        assertIs<ArchiveError.WrongPassword>(wrongPw.error)
        assertFalse(Files.exists(wrongDir.resolve("secret.txt")))
        Files.walk(wrongDir).use { stream ->
            assertTrue(stream.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }

        // Right password extracts both files and passes test
        val okDir = tempDir.resolve("enc_ok")
        val pw = "TestPass123".toCharArray()
        val okRes = ArchiveEngine.extract(ArchiveSource.File(rar), okDir, ExtractOptions(password = pw))
        assertIs<ArchiveResult.Success<ExtractReport>>(okRes)
        assertEquals("Confidential RAR5 data payload!\n", Files.readString(okDir.resolve("secret.txt")))
        assertEquals("Second encrypted entry\n", Files.readString(okDir.resolve("second.txt")))

        val testOk = ArchiveEngine.test(ArchiveSource.File(rar), password = pw)
        assertIs<ArchiveResult.Success<TestReport>>(testOk)
    }

    @Test
    fun rar5EncryptedHeadersMissingWrongAndRightPassword() = runTest {
        val rar = copyFixture("rar5-encheaders.rar")

        // Listing without password requires password with headerEncrypted = true
        val listNoPw = ArchiveEngine.list(ArchiveSource.File(rar))
        assertIs<ArchiveResult.Failure>(listNoPw)
        assertIs<ArchiveError.PasswordRequired>(listNoPw.error)
        assertTrue(listNoPw.error.headerEncrypted)

        // Listing with wrong password fails with WrongPassword
        val listWrong = ArchiveEngine.list(ArchiveSource.File(rar), password = "Nope".toCharArray())
        assertIs<ArchiveResult.Failure>(listWrong)
        assertIs<ArchiveError.WrongPassword>(listWrong.error)

        // Correct password lists, tests, and extracts
        val pw = "HeaderPass456".toCharArray()
        val listOk = ArchiveEngine.list(ArchiveSource.File(rar), password = pw)
        assertIs<ArchiveResult.Success<ArchiveListing>>(listOk)
        assertTrue(listOk.value.isHeaderEncrypted)
        assertEquals(listOf("hidden.txt"), listOk.value.entries.map { it.path })

        val testOk = ArchiveEngine.test(ArchiveSource.File(rar), password = pw)
        assertIs<ArchiveResult.Success<TestReport>>(testOk)

        val outDir = tempDir.resolve("enchdr_ok")
        val extOk = ArchiveEngine.extract(ArchiveSource.File(rar), outDir, ExtractOptions(password = pw))
        assertIs<ArchiveResult.Success<ExtractReport>>(extOk)
        assertEquals("Hidden filename & payload!\n", Files.readString(outDir.resolve("hidden.txt")))
    }

    @Test
    fun rar5ZipSlipAndSymlinkSecurityGuards() = runTest {
        // 1. Zip-Slip traversal inside RAR5: C++ never touches disk; Kotlin SecurityGuards blocks it.
        val zipSlip = copyFixture("rar5-zipslip.rar")
        val parentDir = Files.createDirectories(tempDir.resolve("zs_root"))
        val destFail = Files.createDirectories(parentDir.resolve("sub"))

        val failRes = ArchiveEngine.extract(
            ArchiveSource.File(zipSlip),
            destFail,
            ExtractOptions(security = SecurityOptions(unsafePathPolicy = UnsafePathPolicy.FAIL)),
        )
        assertIs<ArchiveResult.Failure>(failRes)
        val secErr = assertIs<ArchiveError.SecurityViolation>(failRes.error)
        assertEquals(UnsafeEntryReason.PATH_TRAVERSAL, secErr.reason)
        assertFalse(Files.exists(parentDir.resolve("evil.txt")))

        val destSkip = Files.createDirectories(parentDir.resolve("sub_skip"))
        val skipRes = ArchiveEngine.extract(
            ArchiveSource.File(zipSlip),
            destSkip,
            ExtractOptions(security = SecurityOptions(unsafePathPolicy = UnsafePathPolicy.SKIP_AND_REPORT)),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(skipRes)
        assertTrue(skipRes.value.extractedFiles.isEmpty())
        assertEquals(UnsafeEntryReason.PATH_TRAVERSAL, skipRes.value.skippedUnsafeEntries.single().reason)
        assertFalse(Files.exists(parentDir.resolve("evil.txt")))

        // 2. Symlink entry inside RAR5
        val symRar = copyFixture("rar5-symlink.rar")
        val symDest = tempDir.resolve("sym_skip")
        val symSkipRes = ArchiveEngine.extract(
            ArchiveSource.File(symRar),
            symDest,
            ExtractOptions(security = SecurityOptions(symlinkPolicy = SymlinkPolicy.SKIP_AND_REPORT)),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(symSkipRes)
        assertEquals("safe content\n", Files.readString(symDest.resolve("safe.txt")))
        assertFalse(Files.exists(symDest.resolve("escape_link"), LinkOption.NOFOLLOW_LINKS))
        assertEquals(UnsafeEntryReason.SYMLINK, symSkipRes.value.skippedUnsafeEntries.single().reason)

        val symFailRes = ArchiveEngine.extract(
            ArchiveSource.File(symRar),
            tempDir.resolve("sym_fail"),
            ExtractOptions(security = SecurityOptions(symlinkPolicy = SymlinkPolicy.FAIL)),
        )
        assertIs<ArchiveResult.Failure>(symFailRes)
        assertEquals(UnsafeEntryReason.SYMLINK, assertIs<ArchiveError.SecurityViolation>(symFailRes.error).reason)
    }

    @Test
    fun rar5BombQuotaRatioAndCancellationAbortCleanly() = runTest {
        val bomb = copyFixture("rar5-bomb.rar")

        // 1. Bomb quota abort via UCM_PROCESSDATA returning -1
        val quotaOut = tempDir.resolve("bomb_quota")
        val quotaRes = ArchiveEngine.extract(
            ArchiveSource.File(bomb),
            quotaOut,
            ExtractOptions(security = SecurityOptions(maxTotalBytes = 32 * 1024L)),
        )
        assertIs<ArchiveResult.Failure>(quotaRes)
        assertIs<ArchiveError.QuotaExceeded>(quotaRes.error)
        assertFalse(Files.exists(quotaOut.resolve("zeros.bin")))
        Files.walk(quotaOut).use { stream ->
            assertTrue(stream.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }

        // 2. Suspicious compression ratio abort
        val ratioOut = tempDir.resolve("bomb_ratio")
        val ratioRes = ArchiveEngine.extract(
            ArchiveSource.File(bomb),
            ratioOut,
            ExtractOptions(
                security = SecurityOptions(
                    maxCompressionRatio = 10.0,
                    minBytesForRatioWarning = 16 * 1024L,
                    ratioWarningHandler = RatioWarningHandler { _, _, _, _ -> false },
                ),
            ),
        )
        assertIs<ArchiveResult.Failure>(ratioRes)
        assertIs<ArchiveError.SuspiciousCompressionRatio>(ratioRes.error)
        assertFalse(Files.exists(ratioOut.resolve("zeros.bin")))

        // 3. Mid-stream cooperative cancellation
        val cancelOut = tempDir.resolve("bomb_cancel")
        val token = CancellationToken()
        var progressEvents = 0
        val cancelRes = ArchiveEngine.extract(
            ArchiveSource.File(bomb),
            cancelOut,
            ExtractOptions(
                cancellationToken = token,
                progressListener = ProgressListener {
                    progressEvents++
                    if (progressEvents >= 2) token.cancel()
                },
            ),
        )
        assertIs<ArchiveResult.Failure>(cancelRes)
        assertIs<ArchiveError.Cancelled>(cancelRes.error)
        assertFalse(Files.exists(cancelOut.resolve("zeros.bin")))
        Files.walk(cancelOut).use { stream ->
            assertTrue(stream.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }
    }

    @Test
    fun corruptRarFailsCleanlyWithoutCrashingOrLeavingTempFiles() = runTest {
        // 1. Corrupt payload byte inside rar5-basic.rar
        val raw = fixtureBytes("rar5-basic.rar")
        val tampered = raw.copyOf()
        // Flip a byte inside the compressed data near the middle of the archive
        tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 0xFF).toByte()
        val tamperedFile = tempDir.resolve("tampered.rar")
        Files.write(tamperedFile, tampered)

        val outDir = tempDir.resolve("out_corrupt")
        val res = ArchiveEngine.extract(ArchiveSource.File(tamperedFile), outDir)
        assertIs<ArchiveResult.Failure>(res)
        assertIs<ArchiveError.CorruptArchive>(res.error)
        Files.walk(outDir).use { stream ->
            assertTrue(stream.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }

        // 2. Truncated RAR5 header
        val truncated = tempDir.resolve("truncated.rar")
        Files.write(truncated, raw.copyOf(12))
        val truncRes = ArchiveEngine.list(ArchiveSource.File(truncated))
        assertIs<ArchiveResult.Failure>(truncRes)
        assertIs<ArchiveError.CorruptArchive>(truncRes.error)
    }
}
