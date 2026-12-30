package com.ks.utility.archive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the fast ZIP path must not lose: the conflict policy between entries of one archive, and a clean stop. */
class ZipSameNameTest {
    @TempDir
    lateinit var dir: Path

    /** Large enough together that the parallel path is taken. */
    private fun body(text: String) = text + "\n" + "x".repeat(200 * 1024)

    /** Entries under names that [ZipOutputStream] itself would refuse as double: written apart, renamed in place. */
    private fun zip(vararg entries: Pair<String, String>): Path {
        val file = dir.resolve("same.zip")
        val placeholders = entries.mapIndexed { i, (name, _) -> name to String(CharArray(name.length) { '#' }).replaceRange(0, 1, "$i") }
        ZipOutputStream(Files.newOutputStream(file)).use { out ->
            entries.forEachIndexed { i, (_, text) ->
                out.putNextEntry(ZipEntry(placeholders[i].second))
                out.write(body(text).toByteArray())
                out.closeEntry()
            }
        }
        var raw = String(Files.readAllBytes(file), Charsets.ISO_8859_1)
        for ((name, stand) in placeholders) raw = raw.replace(stand, name)
        Files.write(file, raw.toByteArray(Charsets.ISO_8859_1))
        return file
    }

    private fun extract(zip: Path, options: ExtractOptions, into: String = "out"): Pair<ArchiveResult<ExtractReport>, Path> {
        val out = Files.createDirectories(dir.resolve(into))
        return runBlocking { ArchiveEngine.extract(ArchiveSource.File(zip), out, options) } to out
    }

    private fun firstLines(out: Path) =
        Files.walk(out).use { s -> s.filter(Files::isRegularFile).map { it.readText().substringBefore('\n') }.sorted().toList() }

    // issue: KU-088
    @Test
    fun twoEntriesWithOneNameBothArriveUnderAutoRename() {
        val (result, out) = extract(zip("notes.txt" to "one", "notes.txt" to "two"), ExtractOptions(conflictPolicy = ConflictPolicy.AUTO_RENAME))
        assertIs<ArchiveResult.Success<ExtractReport>>(result)
        assertEquals(listOf("one", "two"), firstLines(out))
    }

    // issue: KU-088 (a disk that ignores case, as the Mac's and Windows' do, has one place for the two)
    @Test
    fun namesThatDifferOnlyInCaseBothArriveUnderAutoRename() {
        val (result, out) = extract(zip("Notes.txt" to "one", "nOTES.txt" to "two"), ExtractOptions(conflictPolicy = ConflictPolicy.AUTO_RENAME))
        assertIs<ArchiveResult.Success<ExtractReport>>(result)
        assertEquals(listOf("one", "two"), firstLines(out))
    }

    // issue: KU-088
    @Test
    fun skipKeepsTheFirstAndReportsTheSecond_failStops() {
        val same = zip("notes.txt" to "one", "notes.txt" to "two")
        val (skipped, out) = extract(same, ExtractOptions(conflictPolicy = ConflictPolicy.SKIP), "skip")
        assertIs<ArchiveResult.Success<ExtractReport>>(skipped)
        assertEquals(listOf("one"), firstLines(out))
        val (failed, _) = extract(same, ExtractOptions(conflictPolicy = ConflictPolicy.FAIL), "fail")
        assertIs<ArchiveResult.Failure>(failed)
        assertIs<ArchiveError.TargetExists>(failed.error)
    }

    // issue: KU-088
    @Test
    fun aNumberedNameIsNotGivenAwayTwice() {
        val out = Files.createDirectories(dir.resolve("taken"))
        Files.writeString(out.resolve("a.txt"), "old\n")
        val zip = zip("a (1).txt" to "one", "a.txt" to "two")
        val (result, _) = extract(zip, ExtractOptions(conflictPolicy = ConflictPolicy.AUTO_RENAME), "taken")
        assertIs<ArchiveResult.Success<ExtractReport>>(result)
        assertEquals(listOf("old", "one", "two"), firstLines(out))
    }

    @Test
    fun aFileThatIsAlsoAFolderNeverEndsInSilence() {
        val (result, out) = extract(zip("a" to "one", "a/b" to "two"), ExtractOptions(conflictPolicy = ConflictPolicy.AUTO_RENAME))
        assertIs<ArchiveResult.Failure>(result)
        assertEquals(listOf("one"), firstLines(out))
    }

    private fun lock(password: String?) =
        if (password == null) CreateEncryption.None else CreateEncryption.WinZipAes256(password.toCharArray())

    private fun leftovers(root: Path) =
        Files.walk(root).use { s -> s.filter { it.name.startsWith(".ks-") }.map { it.name }.toList() }

    /** 96 MB that hardly pack, so that the work is still going on when it is stopped. */
    private fun large(): Path {
        val src = Files.createDirectories(dir.resolve("large"))
        for (i in 0 until 12) Files.write(src.resolve("part$i.bin"), ByteArray(8 * 1024 * 1024).also { Random(i.toLong()).nextBytes(it) })
        return src
    }

    /** The app closes the window or the page: the coroutine is cancelled, no token is given. */
    @Test
    fun aCancelledCoroutineStopsPackingAndLeavesNothing() = runBlocking {
        val src = large()
        for (password in listOf(null, "secret")) {
            val work = Files.createDirectories(dir.resolve("work-${password != null}"))
            val zip = work.resolve("large.zip")
            val job = launch(Dispatchers.IO) {
                try {
                    ArchiveEngine.create(zip, listOf(CreateInput(src)), CreateOptions(ArchiveFormat.ZIP, CompressionLevel.NORMAL, lock(password)))
                } catch (_: CancellationException) {
                }
            }
            while (job.isActive && Files.list(work).use { it.count() } == 0L) delay(1)
            job.cancelAndJoin()
            assertTrue(!Files.exists(zip), "a stopped archive must not be there under its own name")
            assertEquals(emptyList(), leftovers(work))
        }
    }

    @Test
    fun aCancelledCoroutineStopsExtractingAndLeavesOnlyWholeFiles() = runBlocking {
        val src = large()
        val zip = dir.resolve("large.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(zip, listOf(CreateInput(src)), CreateOptions(ArchiveFormat.ZIP, CompressionLevel.FAST, lock("secret"))),
        )
        val out = Files.createDirectories(dir.resolve("stopped"))
        val job = launch(Dispatchers.IO) {
            try {
                ArchiveEngine.extract(ArchiveSource.File(zip), out, ExtractOptions(password = "secret".toCharArray()))
            } catch (_: CancellationException) {
            }
        }
        while (job.isActive && leftovers(out).isEmpty()) delay(1)
        job.cancelAndJoin()
        assertEquals(emptyList(), leftovers(out))
        Files.walk(out).use { s -> s.filter(Files::isRegularFile).forEach { assertEquals(8L * 1024 * 1024, Files.size(it)) } }
    }
}
