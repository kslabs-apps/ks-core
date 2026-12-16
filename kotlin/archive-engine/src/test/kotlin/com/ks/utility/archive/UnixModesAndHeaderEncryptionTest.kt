package com.ks.utility.archive

import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Unix modes written into ZIP and 7z (KU-043, KU-045) and 7z "encrypt file names" (KU-044). */
class UnixModesAndHeaderEncryptionTest {
    @TempDir
    lateinit var tempDir: Path

    private fun sampleTree(): Path {
        val src = Files.createDirectories(tempDir.resolve("tree"))
        Files.createDirectories(src.resolve("sub"))
        Files.writeString(src.resolve("sub/note.txt"), "hello modes")
        return src
    }

    private fun create(archive: Path, format: ArchiveFormat, src: Path, encryption: CreateEncryption = CreateEncryption.None) = runTest {
        val r = ArchiveEngine.create(archive, listOf(CreateInput(src)), CreateOptions(format = format, encryption = encryption))
        assertIs<ArchiveResult.Success<CreateReport>>(r)
    }

    private fun run(vararg cmd: String, dir: Path? = null): Pair<Int, String>? {
        val exe = java.io.File(cmd[0])
        if (!exe.canExecute()) return null
        val pb = ProcessBuilder(*cmd).redirectErrorStream(true)
        if (dir != null) pb.directory(dir.toFile())
        val p = pb.start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return null
        }
        return p.exitValue() to out
    }

    private fun perms(p: Path): Set<PosixFilePermission> = Files.getPosixFilePermissions(p)

    // issue: KU-043
    @Test
    fun zipCentralDirectoryCarriesUnixModesInOctalNotHex() {
        val archive = tempDir.resolve("modes.zip")
        create(archive, ArchiveFormat.ZIP, sampleTree())
        val data = Files.readAllBytes(archive)
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var found = 0
        var i = 0
        while (i <= data.size - 46) {
            if (bb.getInt(i) == 0x02014b50) {
                val madeBy = bb.getShort(i + 4).toInt() and 0xFFFF
                val ext = bb.getInt(i + 38).toLong() and 0xFFFFFFFFL
                val nameLen = bb.getShort(i + 28).toInt() and 0xFFFF
                val name = String(data, i + 46, nameLen, Charsets.UTF_8)
                assertEquals(3, madeBy ushr 8, "made-by host must be Unix (3) when Unix modes are written: $name")
                if (name.endsWith("/")) {
                    assertEquals(0x41EDL, ext ushr 16, "directory mode must be 040755: $name")
                    assertEquals(0x10L, ext and 0xFFFFL, "directory keeps the MS-DOS directory bit: $name")
                } else {
                    assertEquals(0x81A4L, ext ushr 16, "file mode must be 0100644: $name")
                }
                found++
                i += 46 + nameLen
            } else {
                i++
            }
        }
        assertEquals(3, found) // tree/, tree/sub/, tree/sub/note.txt
    }

    // issue: KU-043
    @Test
    fun systemUnzipAndBsdtarExtractZipEntriesReadable() {
        val archive = tempDir.resolve("sys.zip")
        create(archive, ArchiveFormat.ZIP, sampleTree())
        val unzipOut = Files.createDirectories(tempDir.resolve("unzip-out"))
        val u = run("/usr/bin/unzip", "-q", archive.toString(), "-d", unzipOut.toString())
        assumeTrue(u != null, "unzip not available")
        assertEquals(0, u!!.first, u.second)
        val file = unzipOut.resolve("tree/sub/note.txt")
        assertTrue(PosixFilePermission.OWNER_READ in perms(file), "unzip left the file unreadable: ${perms(file)}")
        assertTrue(PosixFilePermission.OWNER_WRITE in perms(file))
        assertTrue(PosixFilePermission.OWNER_EXECUTE in perms(unzipOut.resolve("tree/sub")), "directory lost its x bit")

        val tarOut = Files.createDirectories(tempDir.resolve("tar-out"))
        val t = run("/usr/bin/bsdtar", "-xf", archive.toString(), "-C", tarOut.toString())
        assumeTrue(t != null, "bsdtar not available")
        assertEquals(0, t!!.first, t.second)
        assertTrue(PosixFilePermission.OWNER_READ in perms(tarOut.resolve("tree/sub/note.txt")))
        assertTrue(PosixFilePermission.OWNER_EXECUTE in perms(tarOut.resolve("tree/sub")))
    }

    // issue: KU-045
    @Test
    fun sevenZEntriesCarryUnixModesInTheAttributeHighBits() {
        val archive = tempDir.resolve("modes.7z")
        create(archive, ArchiveFormat.SEVEN_Z, sampleTree())
        SevenZFile.builder().setFile(archive.toFile()).get().use { sz ->
            var n = 0
            for (e in sz.entries) {
                assertTrue(e.hasWindowsAttributes, e.name)
                val a = e.windowsAttributes
                assertTrue((a and 0x8000) != 0, "Unix extension flag: ${e.name}")
                if (e.isDirectory) {
                    assertEquals(0x41ED, (a ushr 16) and 0xFFFF, "directory mode 040755: ${e.name}")
                    assertTrue((a and 0x10) != 0, "Windows directory bit: ${e.name}")
                } else {
                    assertEquals(0x81A4, (a ushr 16) and 0xFFFF, "file mode 0100644: ${e.name}")
                }
                n++
            }
            assertEquals(3, n)
        }
        // Still extracts with this engine.
        val out = tempDir.resolve("7z-out")
        runTest {
            assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(archive), out))
        }
        assertEquals("hello modes", Files.readString(out.resolve("tree/sub/note.txt")))
        val tv = run("/usr/bin/bsdtar", "-tvf", archive.toString())
        assumeTrue(tv != null, "bsdtar not available")
        val dirLine = tv!!.second.lines().first { it.trimEnd().endsWith("tree/sub") || it.trimEnd().endsWith("tree/sub/") }
        assertTrue(dirLine.startsWith("drwxr-xr-x"), dirLine)
        val fileLine = tv.second.lines().first { it.contains("note.txt") }
        assertTrue(fileLine.startsWith("-rw-r--r--"), fileLine)
        val x = Files.createDirectories(tempDir.resolve("bsdtar-7z-out"))
        val ex = run("/usr/bin/bsdtar", "-xf", archive.toString(), "-C", x.toString())
        assertEquals(0, ex!!.first, ex.second)
        assertTrue(PosixFilePermission.OWNER_EXECUTE in perms(x.resolve("tree/sub")))
    }

    // issue: KU-044
    @Test
    fun encryptedHeaderHidesNamesAndNeedsThePassword() = runTest {
        val src = Files.createDirectories(tempDir.resolve("hdr"))
        val secretName = "very-secret-file-name-4711.txt"
        Files.writeString(src.resolve(secretName), "payload ".repeat(100))
        val archive = tempDir.resolve("hdr.7z")
        val pw = "hdr-Pass-हिंदी".toCharArray()
        create(archive, ArchiveFormat.SEVEN_Z, src, CreateEncryption.SevenZipAes256(pw, encryptHeaders = true))

        val raw = Files.readAllBytes(archive)
        assertFalse(indexOf(raw, secretName.toByteArray(Charsets.UTF_8)) >= 0, "name in clear (UTF-8)")
        assertFalse(indexOf(raw, secretName.toByteArray(Charsets.UTF_16LE)) >= 0, "name in clear (UTF-16LE, the 7z form)")

        val noPw = ArchiveEngine.list(ArchiveSource.File(archive))
        assertIs<ArchiveResult.Failure>(noPw)
        val req = assertIs<ArchiveError.PasswordRequired>(noPw.error)
        assertTrue(req.headerEncrypted)

        val wrong = ArchiveEngine.list(ArchiveSource.File(archive), password = "nope".toCharArray())
        assertIs<ArchiveResult.Failure>(wrong)
        assertIs<ArchiveError.WrongPassword>(wrong.error)

        val ok = ArchiveEngine.list(ArchiveSource.File(archive), password = pw)
        assertIs<ArchiveResult.Success<ArchiveListing>>(ok)
        assertTrue(ok.value.isHeaderEncrypted)
        assertTrue(ok.value.entries.any { it.path.endsWith(secretName) })

        val out = tempDir.resolve("hdr-out")
        assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(archive), out, ExtractOptions(password = pw)))
        assertEquals("payload ".repeat(100), Files.readString(out.resolve("hdr/$secretName")))
        assertIs<ArchiveResult.Success<TestReport>>(ArchiveEngine.test(ArchiveSource.File(archive), password = pw))

        val wrongExtract = ArchiveEngine.extract(ArchiveSource.File(archive), tempDir.resolve("hdr-bad"), ExtractOptions(password = "nope".toCharArray()))
        assertIs<ArchiveResult.Failure>(wrongExtract)

        // bsdtar cannot read an encrypted 7z header: it must not list the name without the password.
        val t = run("/usr/bin/bsdtar", "-tf", archive.toString())
        assumeTrue(t != null, "bsdtar not available")
        assertFalse(t!!.second.contains(secretName), "bsdtar listed the name: ${t.second}")
        assertTrue(t.first != 0, "bsdtar should refuse an encrypted header: ${t.second}")
    }

    // issue: KU-044
    @Test
    fun plainHeaderStaysListableWhenEncryptHeadersIsOff() = runTest {
        val src = Files.createDirectories(tempDir.resolve("plain"))
        Files.writeString(src.resolve("visible-name.txt"), "content content content")
        val archive = tempDir.resolve("plain.7z")
        val pw = "pw-1234".toCharArray()
        create(archive, ArchiveFormat.SEVEN_Z, src, CreateEncryption.SevenZipAes256(pw, encryptHeaders = false))
        val listing = ArchiveEngine.list(ArchiveSource.File(archive))
        assertIs<ArchiveResult.Success<ArchiveListing>>(listing)
        assertFalse(listing.value.isHeaderEncrypted)
        assertTrue(listing.value.entries.any { it.path.endsWith("visible-name.txt") })
        assertTrue(listing.value.hasEncryptedEntries)
        val t = run("/usr/bin/bsdtar", "-tf", archive.toString())
        assumeTrue(t != null, "bsdtar not available")
        assertTrue(t!!.second.contains("visible-name.txt"), t.second)
    }

    // issue: KU-044
    @Test
    fun encryptedHeaderWithManyEntriesAndALargePackedStreamRoundTrips() = runTest {
        // A long header (many names) and a long packed area exercise the multi-byte 7z NUMBER encoding.
        val src = Files.createDirectories(tempDir.resolve("many"))
        val rnd = Random(7)
        for (i in 0 until 400) Files.write(src.resolve("file-number-$i-with-a-long-name.bin"), rnd.nextBytes(300))
        val big = rnd.nextBytes(300_000)
        Files.write(src.resolve("big.bin"), big)
        val archive = tempDir.resolve("many.7z")
        val pw = "many-Pass".toCharArray()
        create(archive, ArchiveFormat.SEVEN_Z, src, CreateEncryption.SevenZipAes256(pw))
        val listing = ArchiveEngine.list(ArchiveSource.File(archive), password = pw)
        assertIs<ArchiveResult.Success<ArchiveListing>>(listing)
        assertEquals(402, listing.value.entries.size) // 401 files + the folder
        assertTrue(listing.value.isHeaderEncrypted)
        val out = tempDir.resolve("many-out")
        assertIs<ArchiveResult.Success<ExtractReport>>(ArchiveEngine.extract(ArchiveSource.File(archive), out, ExtractOptions(password = pw)))
        assertContentEquals(big, Files.readAllBytes(out.resolve("many/big.bin")))
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
