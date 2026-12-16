package com.ks.utility.archive

import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SecurityGuardsTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun zipSlipTraversalAndAbsolutePathsBlockedInZipAndTar() = runTest {
        val vectors = listOf(
            "../../evil.txt" to UnsafeEntryReason.PATH_TRAVERSAL,
            "sub/../../../outside.txt" to UnsafeEntryReason.PATH_TRAVERSAL,
            "a\\..\\..\\win_escape.txt" to UnsafeEntryReason.PATH_TRAVERSAL,
            "C:\\Windows\\System32\\evil.dll" to UnsafeEntryReason.ABSOLUTE_PATH,
            "C:drive_relative.txt" to UnsafeEntryReason.ABSOLUTE_PATH,
            "\\\\attacker\\share\\evil.txt" to UnsafeEntryReason.ABSOLUTE_PATH,
            "/etc/passwd" to UnsafeEntryReason.ABSOLUTE_PATH,
            "bad\u0000name.txt" to UnsafeEntryReason.NUL_BYTE,
        )

        val outsideProbe = tempDir.resolve("evil.txt")
        for ((maliciousName, expectedReason) in vectors) {
            val zipPath = tempDir.resolve("slip_${expectedReason.name}_${maliciousName.hashCode()}.zip")
            ZipArchiveOutputStream(zipPath.toFile()).use { zos ->
                val e = ZipArchiveEntry(maliciousName)
                zos.putArchiveEntry(e)
                zos.write("pwned".toByteArray())
                zos.closeArchiveEntry()
            }
            val dest = tempDir.resolve("dest_${maliciousName.hashCode()}")
            val failRes = ArchiveEngine.extract(
                ArchiveSource.File(zipPath),
                dest,
                ExtractOptions(security = SecurityOptions(unsafePathPolicy = UnsafePathPolicy.FAIL)),
            )
            assertIs<ArchiveResult.Failure>(failRes, "expected failure for $maliciousName")
            val violation = assertIs<ArchiveError.SecurityViolation>(failRes.error)
            assertEquals(expectedReason, violation.reason, "wrong reason for $maliciousName")
            assertFalse(Files.exists(outsideProbe))
        }

        // Also test TAR with SKIP_AND_REPORT: unsafe entries skipped, safe entry extracted!
        val tarPath = tempDir.resolve("mixed_slip.tar")
        Files.newOutputStream(tarPath).use { raw ->
            TarArchiveOutputStream(raw, "UTF-8").use { tos ->
                fun add(name: String, content: String) {
                    val e = TarArchiveEntry(name, true)
                    val b = content.toByteArray()
                    e.size = b.size.toLong()
                    tos.putArchiveEntry(e)
                    tos.write(b)
                    tos.closeArchiveEntry()
                }
                add("../../escaped.txt", "bad")
                add("C:\\evil.txt", "bad")
                add("safe/good.txt", "ok")
            }
        }
        val tarDest = tempDir.resolve("tar_skip_dest")
        val skipRes = ArchiveEngine.extract(
            ArchiveSource.File(tarPath),
            tarDest,
            ExtractOptions(security = SecurityOptions(unsafePathPolicy = UnsafePathPolicy.SKIP_AND_REPORT)),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(skipRes)
        assertEquals(2, skipRes.value.skippedUnsafeEntries.size)
        assertEquals("ok", Files.readString(tarDest.resolve("safe/good.txt")))
        assertFalse(Files.exists(tempDir.resolve("escaped.txt")))
    }

    @Test
    fun symlinksAndPreexistingSymlinkEscapeBlocked() = runTest {
        // 1. Archive containing symlink entry + regular file
        val tarPath = tempDir.resolve("symlinks.tar")
        Files.newOutputStream(tarPath).use { raw ->
            TarArchiveOutputStream(raw, "UTF-8").use { tos ->
                val link = TarArchiveEntry("escape_link", TarArchiveEntry.LF_SYMLINK)
                link.linkName = "/etc/passwd"
                tos.putArchiveEntry(link)
                tos.closeArchiveEntry()

                val safe = TarArchiveEntry("normal.txt")
                val bytes = "hello".toByteArray()
                safe.size = bytes.size.toLong()
                tos.putArchiveEntry(safe)
                tos.write(bytes)
                tos.closeArchiveEntry()
            }
        }
        val dest = tempDir.resolve("sym_dest")
        val res = ArchiveEngine.extract(ArchiveSource.File(tarPath), dest)
        assertIs<ArchiveResult.Success<ExtractReport>>(res)
        assertFalse(Files.exists(dest.resolve("escape_link")))
        assertEquals(UnsafeEntryReason.SYMLINK, res.value.skippedUnsafeEntries.single().reason)
        assertEquals("hello", Files.readString(dest.resolve("normal.txt")))

        // 2. Pre-existing symlink on disk inside destination pointing outside!
        val outsideDir = Files.createDirectories(tempDir.resolve("outside_target"))
        val trickyDest = Files.createDirectories(tempDir.resolve("tricky_dest"))
        val preSymlink = trickyDest.resolve("sub")
        Files.createSymbolicLink(preSymlink, outsideDir)

        val zipPath = tempDir.resolve("write_through_symlink.zip")
        ZipArchiveOutputStream(zipPath.toFile()).use { zos ->
            zos.putArchiveEntry(ZipArchiveEntry("sub/pwned.txt"))
            zos.write("escaped via symlink".toByteArray())
            zos.closeArchiveEntry()
        }
        val escapeRes = ArchiveEngine.extract(ArchiveSource.File(zipPath), trickyDest)
        assertIs<ArchiveResult.Failure>(escapeRes)
        val err = assertIs<ArchiveError.SecurityViolation>(escapeRes.error)
        assertEquals(UnsafeEntryReason.SYMLINK_ESCAPE, err.reason)
        assertFalse(Files.exists(outsideDir.resolve("pwned.txt")))

        // 3. SymlinkPolicy.FAIL fails immediately when archive contains symlink
        val symFailRes = ArchiveEngine.extract(
            ArchiveSource.File(tarPath),
            tempDir.resolve("sym_fail_dest"),
            ExtractOptions(security = SecurityOptions(symlinkPolicy = SymlinkPolicy.FAIL)),
        )
        assertIs<ArchiveResult.Failure>(symFailRes)
        assertEquals(UnsafeEntryReason.SYMLINK, assertIs<ArchiveError.SecurityViolation>(symFailRes.error).reason)

        // 4. AbsolutePathPolicy.STRIP_ROOT strips leading / and C: safely inside destination, still blocks ..
        val absTar = tempDir.resolve("abs_strip.tar")
        Files.newOutputStream(absTar).use { raw ->
            TarArchiveOutputStream(raw, "UTF-8").use { tos ->
                fun add(name: String, text: String) {
                    val e = TarArchiveEntry(name)
                    val b = text.toByteArray()
                    e.size = b.size.toLong()
                    tos.putArchiveEntry(e)
                    tos.write(b)
                    tos.closeArchiveEntry()
                }
                add("/etc/app.conf", "conf")
                add("C:\\Data\\notes.txt", "notes")
            }
        }
        val stripDest = tempDir.resolve("strip_dest")
        val stripRes = ArchiveEngine.extract(
            ArchiveSource.File(absTar),
            stripDest,
            ExtractOptions(security = SecurityOptions(absolutePathPolicy = AbsolutePathPolicy.STRIP_ROOT)),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(stripRes)
        assertEquals("conf", Files.readString(stripDest.resolve("etc/app.conf")))
        assertEquals("notes", Files.readString(stripDest.resolve("Data/notes.txt")))
    }

    @Test
    fun windowsReservedNamesInvalidCharsAndBidiSpoofingSanitized() = runTest {
        assertEquals("_CON", SecurityGuards.sanitizeWindowsSegment("CON"))
        assertEquals("_NUL.txt", SecurityGuards.sanitizeWindowsSegment("NUL.txt"))
        assertEquals("_con .txt", SecurityGuards.sanitizeWindowsSegment("con .txt"))
        assertEquals("_LPT9.tar.gz", SecurityGuards.sanitizeWindowsSegment("LPT9.tar.gz"))
        assertEquals("_com1", SecurityGuards.sanitizeWindowsSegment("com1"))
        assertEquals("console.log", SecurityGuards.sanitizeWindowsSegment("console.log"))
        assertEquals(".gitignore", SecurityGuards.sanitizeWindowsSegment(".gitignore"))
        assertEquals("report.pdf", SecurityGuards.sanitizeWindowsSegment("report.pdf. . "))
        assertEquals("a_b_c_d_e_f_g", SecurityGuards.sanitizeWindowsSegment("a<b>c:d\"e|f?g"))
        assertEquals("bad_name", SecurityGuards.sanitizeWindowsSegment("bad\u0007name"))
        assertEquals("invoicefdp.exe", SecurityGuards.sanitizeWindowsSegment("invoice\u202Efdp.exe"))
        assertEquals("_", SecurityGuards.sanitizeWindowsSegment("...   "))

        // End-to-end extraction with sanitizeForWindows = true
        val zipPath = tempDir.resolve("win_names.zip")
        ZipArchiveOutputStream(zipPath.toFile()).use { zos ->
            for (name in listOf("CON", "NUL.txt", "trailing.txt. .", "bad<name>:port*?.txt", ".gitignore")) {
                zos.putArchiveEntry(ZipArchiveEntry(name))
                zos.write(name.toByteArray())
                zos.closeArchiveEntry()
            }
        }
        val dest = tempDir.resolve("win_out")
        val res = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            dest,
            ExtractOptions(security = SecurityOptions(sanitizeForWindows = true)),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(res)
        assertTrue(Files.exists(dest.resolve("_CON")))
        assertTrue(Files.exists(dest.resolve("_NUL.txt")))
        assertTrue(Files.exists(dest.resolve("trailing.txt")))
        assertTrue(Files.exists(dest.resolve("bad_name__port__.txt")))
        assertTrue(Files.exists(dest.resolve(".gitignore")))
    }

    @Test
    fun decompressionBombQuotaCutoffAndRatioCallback() = runTest {
        // Create a highly compressible 2 MB all-zero ZIP payload (~2 KB compressed -> ~1000:1 ratio)
        val rawZeros = Files.createTempFile(tempDir, "zeros", ".bin")
        Files.write(rawZeros, ByteArray(2 * 1024 * 1024))
        val bombZip = tempDir.resolve("bomb.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(
                bombZip,
                listOf(CreateInput(rawZeros, "zeros.bin")),
                CreateOptions(ArchiveFormat.ZIP, CompressionLevel.BEST),
            ),
        )

        // 1. Quota cutoff aborts and cleans temp files
        val quotaDest = tempDir.resolve("quota_dest")
        val quotaRes = ArchiveEngine.extract(
            ArchiveSource.File(bombZip),
            quotaDest,
            ExtractOptions(security = SecurityOptions(maxTotalBytes = 100_000L)),
        )
        assertIs<ArchiveResult.Failure>(quotaRes)
        assertIs<ArchiveError.QuotaExceeded>(quotaRes.error)
        assertFalse(Files.exists(quotaDest.resolve("zeros.bin")))
        Files.walk(quotaDest).use { s ->
            assertTrue(s.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }

        // 2. Ratio warning callback rejecting suspicious ratio
        var seenRatio = 0.0
        val ratioDest = tempDir.resolve("ratio_abort")
        val ratioAbort = ArchiveEngine.extract(
            ArchiveSource.File(bombZip),
            ratioDest,
            ExtractOptions(
                security = SecurityOptions(
                    maxCompressionRatio = 50.0,
                    minBytesForRatioWarning = 100_000L,
                    ratioWarningHandler = RatioWarningHandler { _, _, _, ratio ->
                        seenRatio = ratio
                        false
                    },
                ),
            ),
        )
        assertIs<ArchiveResult.Failure>(ratioAbort)
        assertIs<ArchiveError.SuspiciousCompressionRatio>(ratioAbort.error)
        assertTrue(seenRatio > 50.0)
        assertFalse(Files.exists(ratioDest.resolve("zeros.bin")))

        // 3. Ratio warning callback allowing extraction records warning
        val allowDest = tempDir.resolve("ratio_allow")
        val ratioAllow = ArchiveEngine.extract(
            ArchiveSource.File(bombZip),
            allowDest,
            ExtractOptions(
                security = SecurityOptions(
                    maxCompressionRatio = 50.0,
                    minBytesForRatioWarning = 100_000L,
                    ratioWarningHandler = RatioWarningHandler { _, _, _, _ -> true },
                ),
            ),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(ratioAllow)
        assertTrue(ratioAllow.value.warnings.any { it is ArchiveWarning.SuspiciousCompressionRatio })
        assertTrue(Files.exists(allowDest.resolve("zeros.bin")))
    }
}
