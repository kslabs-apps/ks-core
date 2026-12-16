package com.ks.utility.file

import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.BoundedZipReader
import com.ks.utility.archive.CancellationToken
import com.ks.utility.file.crypto.ChunkedAesGcm
import com.ks.utility.file.doc.DocumentReadOptions
import com.ks.utility.file.doc.DocumentReader
import com.ks.utility.file.doc.DocumentResult
import com.ks.utility.file.doc.DocxParser
import com.ks.utility.file.doc.MarkdownDocument
import com.ks.utility.file.doc.OoxmlPartObserver
import com.ks.utility.file.doc.OoxmlZipHelper
import com.ks.utility.file.doc.XlsxParser
import jdk.jfr.FlightRecorder
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordedEvent
import jdk.jfr.consumer.RecordingFile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.streams.toList
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

// issue: KU-053
// AST-046: decrypted DOCX/XLSX bytes never touch disk. Every parse here runs inside a Java Flight
// Recorder window that records every file write (jdk.FileWrite, threshold 0, with stack traces);
// the test fails on any write made from ks-utility code, on any new entry in java.io.tmpdir or the
// test's own temporary folder, and on any file there holding the document's unique marker. A
// bytecode check makes sure the document and ZIP read path reaches no file-writing API at all.
class EncryptedOoxmlNoDiskTest {
    @TempDir
    lateinit var tmp: Path

    private val tmpRoot: Path = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath()

    // ---- fixtures ------------------------------------------------------------------------------

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun docx(marker: String): ByteArray = zip(
        "[Content_Types].xml" to """<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""",
        "_rels/.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
        "word/document.xml" to """<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>Secret $marker</w:t></w:r></w:p></w:body></w:document>""",
    )

    private fun xlsx(marker: String): ByteArray = zip(
        "[Content_Types].xml" to """<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""",
        "_rels/.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
        "xl/workbook.xml" to """<?xml version="1.0"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="S" sheetId="1" r:id="rId1"/></sheets></workbook>""",
        "xl/_rels/workbook.xml.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
        "xl/sharedStrings.xml" to """<?xml version="1.0"?><sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><si><t>Secret $marker</t></si></sst>""",
        "xl/worksheets/sheet1.xml" to """<?xml version="1.0"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="s"><v>0</v></c></row></sheetData></worksheet>""",
    )

    private fun marker(): String = "KSMARK-" + UUID.randomUUID().toString().replace("-", "")

    /** Ciphertext only reaches disk (before the watched window); the plaintext never does. */
    private fun encryptToDisk(plain: ByteArray, name: String): Pair<Path, javax.crypto.SecretKey> {
        val key = ChunkedAesGcm.generateKey()
        val path = tmp.resolve("$name.ksenc")
        Files.write(path, ChunkedAesGcm.encryptBytes(plain, key))
        return path to key
    }

    // ---- the watch -----------------------------------------------------------------------------

    private class Watch(val writes: List<RecordedEvent>, val newEntries: List<Path>, val markerFiles: List<Path>)

    private fun snapshot(root: Path): Set<Path> =
        if (!Files.exists(root)) emptySet() else Files.walk(root).use { s -> s.toList().toSet() }

    private fun <T> watched(marker: String, block: () -> T): Pair<T, Watch> {
        assertTrue(FlightRecorder.isAvailable(), "Java Flight Recorder is needed to watch file writes")
        // JFR keeps its own chunk repository (by default under java.io.tmpdir): create it before the
        // snapshot and leave it out, it holds JFR's recordings, never document bytes.
        Recording().use { it.start(); it.stop() }
        val jfrRepository = System.getProperty("jdk.jfr.repository")?.let { Path.of(it).toAbsolutePath() }
        val roots = listOf(tmpRoot, tmp)
        val before = roots.flatMap(::snapshot).toSet()
        val recording = Recording()
        recording.enable("jdk.FileWrite").withThreshold(Duration.ZERO).withStackTrace()
        recording.start()
        val result = try {
            block()
        } finally {
            recording.stop()
        }
        val dump = Files.createTempFile(tmp, "watch-", ".jfr")
        recording.dump(dump)
        recording.close()
        val events = RecordingFile.readAllEvents(dump)
        Files.delete(dump)
        val ours = events.filter { e ->
            e.eventType.name == "jdk.FileWrite" &&
                (e.stackTrace?.frames.orEmpty().any { it.method.type.name.startsWith("com.ks.utility.") && !it.method.type.name.endsWith("Test") })
        }
        val after = roots.flatMap(::snapshot).filterNot { p -> jfrRepository != null && p.startsWith(jfrRepository) }.toSet()
        val markerBytes = marker.toByteArray(Charsets.UTF_8)
        val markerFiles = after.filter { it.isRegularFile() && runCatching { it.readBytes().containsSequence(markerBytes) }.getOrDefault(false) }
        return result to Watch(ours, (after - before).toList(), markerFiles)
    }

    private fun Watch.assertNoDisk() {
        if (writes.isNotEmpty() || newEntries.isNotEmpty() || markerFiles.isNotEmpty()) {
            fail(
                "Plaintext touched disk: writes=${writes.map { it.getString("path") }} " +
                    "newEntries=$newEntries markerFiles=$markerFiles",
            )
        }
    }

    private fun ByteArray.containsSequence(needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > size) return false
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    fun theWatchSeesAWriteSoAZeroCountMeansSomething() {
        val m = marker()
        val (_, watch) = watched(m) { probeWrite(tmp.resolve("probe.txt"), m) }
        assertTrue(watch.writes.isNotEmpty(), "JFR recorded no write; the no-disk checks would be blind")
        assertTrue(watch.markerFiles.isNotEmpty())
        Files.delete(tmp.resolve("probe.txt"))
    }

    @Test
    fun encryptedDocxAndXlsxAreReadWithZeroPlaintextWrites() {
        for ((name, build) in listOf<Pair<String, (String) -> ByteArray>>("secret.docx" to ::docx, "secret.xlsx" to ::xlsx)) {
            val m = marker()
            val (enc, key) = encryptToDisk(build(m), name)
            val (result, watch) = watched(m) { FileEngine.readEncryptedDocument(enc, key, fileNameHint = name) }
            watch.assertNoDisk()
            val doc = assertIs<DocumentResult.Success<*>>(result, "$name: $result").document
            assertTrue(m in DocumentReader.extractSearchableText(doc), "$name lost its text")
        }
    }

    @Test
    fun malformedEncryptedDocumentsFailWithoutWriting() {
        val m = marker()
        val good = docx(m)
        val cases = listOf(
            "truncated.docx" to good.copyOfRange(0, good.size / 2),
            "garbage.docx" to byteArrayOf(0x50, 0x4B, 0x03, 0x04) + m.toByteArray() + ByteArray(64) { (it * 37).toByte() },
            "xxe.docx" to zip(
                "_rels/.rels" to "<x/>",
                "word/document.xml" to """<?xml version="1.0"?><!DOCTYPE d [<!ENTITY e SYSTEM "file:///etc/passwd">]><d>$m &e;</d>""",
            ),
            "traversal.docx" to zip("../evil.xml" to m, "word/document.xml" to "<d>$m</d>"),
        )
        for ((name, bytes) in cases) {
            val (enc, key) = encryptToDisk(bytes, name)
            val (result, watch) = watched(m) { FileEngine.readEncryptedDocument(enc, key, fileNameHint = name) }
            watch.assertNoDisk()
            assertIs<DocumentResult.Failure>(result, "$name should fail, got $result")
        }
    }

    @Test
    fun cancellationAndAnExceptionMidReadLeaveNothingOnDisk() {
        val m = marker()
        val source = ArchiveSource.Bytes(docx(m), "c.docx")

        val pre = CancellationToken().apply { cancel() }
        val (r1, w1) = watched(m) { DocxParser.parse(source, DocumentReadOptions(), pre) }
        w1.assertNoDisk()
        assertEquals(FileEngineError.Cancelled, (r1 as DocumentResult.Failure).error)

        val mid = CancellationToken()
        val seen = mutableListOf<String>()
        val (r2, w2) = watched(m) {
            DocxParser.parse(source, DocumentReadOptions(), mid, OoxmlPartObserver { p -> seen += p; mid.cancel() })
        }
        w2.assertNoDisk()
        assertEquals(1, seen.size, "the read stops after the part during which it was cancelled")
        assertEquals(FileEngineError.Cancelled, (r2 as DocumentResult.Failure).error)

        val (r3, w3) = watched(m) {
            XlsxParser.parse(ArchiveSource.Bytes(xlsx(m), "e.xlsx"), DocumentReadOptions(), null, OoxmlPartObserver { throw IllegalStateException("boom") })
        }
        w3.assertNoDisk()
        assertIs<FileEngineError.IoError>((r3 as DocumentResult.Failure).error)
    }

    @Test
    fun markdownStillParsesFromAnEncryptedFile() {
        val m = marker()
        val (enc, key) = encryptToDisk("# Title\n\nBody $m\n".toByteArray(), "note.md")
        val (result, watch) = watched(m) { FileEngine.readEncryptedDocument(enc, key, fileNameHint = "note.md") }
        watch.assertNoDisk()
        val doc = assertIs<MarkdownDocument>((result as DocumentResult.Success).document)
        assertTrue(m in DocumentReader.extractSearchableText(doc))
    }

    @Test
    fun theReadPathReachesNoFileWritingApi() {
        val violations = mutableListOf<String>()
        val docDir = Path.of(OoxmlZipHelper::class.java.protectionDomain.codeSource.location.toURI())
            .resolve("com/ks/utility/file/doc")
        val docClasses = Files.list(docDir).use { s -> s.toList() }.filter { it.toString().endsWith(".class") }
        assertTrue(docClasses.size > 10, "found the document classes in $docDir")
        for (c in docClasses) violations += forbiddenRefs(c.fileName.toString(), Files.readAllBytes(c), allowReadOnlyFileChannel = false)

        // Every class of the in-memory ZIP path, from wherever the archive engine was built (classes or jar).
        val readPath = Regex("""com/ks/utility/archive/(BoundedZipReader|CheckedEntryStream|ZipRead|ZipEntry|QuotaTracker|zip/ZipEntries|zip/ZipSpec|zip/InMemorySeekableByteChannel|zip/BoundedChannelInputStream|zip/ZipCrypto|zip/WinZipAes|zip/Cp437)[^/]*\.class""")
        val archiveClasses = classEntries(Path.of(BoundedZipReader::class.java.protectionDomain.codeSource.location.toURI()))
            .filterKeys { readPath.matches(it) }
        assertTrue(archiveClasses.keys.any { it.endsWith("zip/ZipEntries.class") } && archiveClasses.size > 8, "found ${archiveClasses.keys}")
        for ((name, bytes) in archiveClasses) {
            violations += forbiddenRefs(name, bytes, allowReadOnlyFileChannel = name.endsWith("zip/ZipSpec.class"))
        }
        assertEquals(emptyList(), violations)

        // The check is not blind: extraction's writer is flagged.
        val session = BoundedZipReader::class.java.classLoader.getResourceAsStream("com/ks/utility/archive/ExtractionSession.class")!!.use { it.readBytes() }
        assertTrue(forbiddenRefs("ExtractionSession", session, false).isNotEmpty())
    }

    // AST-039: the document path (detection, DOCX/XLSX) reads ZIPs only through the bounded
    // in-memory reader: no archive-engine dispatch (list, extract, test, create), no RAR/7z/TAR
    // backend, no runBlocking hop.
    @Test
    fun theDocumentPathUsesOnlyTheBoundedZipReader() {
        val root = Path.of(OoxmlZipHelper::class.java.protectionDomain.codeSource.location.toURI())
        val classes = classEntries(root).filterKeys { it.startsWith("com/ks/utility/file/doc/") || it.startsWith("com/ks/utility/file/FileTypeDetector") }
        assertTrue(classes.keys.any { it.startsWith("com/ks/utility/file/FileTypeDetector") } && classes.size > 10)
        val problems = mutableListOf<String>()
        for ((name, bytes) in classes) {
            val pool = pool(name, bytes)
            pool.owners.filter {
                it == "com/ks/utility/archive/ArchiveEngine" || it.startsWith("com/ks/utility/archive/unrar/") ||
                    it.startsWith("com/ks/utility/archive/compress/") || it == "com/ks/utility/archive/zip/ZipReader"
            }.forEach { problems += "$name -> $it" }
            pool.methods.filter { (o, m) -> o.startsWith("kotlinx/coroutines/BuildersKt") && m.startsWith("runBlocking") }.forEach { problems += "$name -> runBlocking" }
        }
        assertEquals(emptyList(), problems)
    }

    // ---- bytecode check ------------------------------------------------------------------------

    private fun classEntries(location: Path): Map<String, ByteArray> =
        if (Files.isDirectory(location)) {
            Files.walk(location).use { s -> s.toList() }.filter { it.toString().endsWith(".class") }
                .associate { location.relativize(it).toString().replace('\\', '/') to Files.readAllBytes(it) }
        } else {
            java.util.jar.JarFile(location.toFile()).use { jar ->
                jar.entries().toList().filter { it.name.endsWith(".class") }.associate { e -> e.name to jar.getInputStream(e).use { it.readBytes() } }
            }
        }

    private val forbiddenOwners = setOf(
        "java/io/FileOutputStream", "java/io/FileWriter", "java/io/RandomAccessFile",
        "com/ks/utility/archive/ExtractionSession", "com/ks/utility/archive/DestinationHelper",
    )
    private val forbiddenFilesMethods = setOf(
        "write", "writeString", "newOutputStream", "newBufferedWriter", "newByteChannel", "createTempFile",
        "createTempDirectory", "createFile", "createDirectory", "createDirectories", "copy", "move", "createLink", "createSymbolicLink",
    )

    private class Pool(val owners: List<String>, val methods: List<Pair<String, String>>)

    /** The classes and methods a compiled class refers to (its constant pool). */
    private fun pool(name: String, classBytes: ByteArray): Pool {
        val input = DataInputStream(classBytes.inputStream())
        require(input.readInt() == 0xCAFEBABE.toInt())
        input.readUnsignedShort(); input.readUnsignedShort()
        val count = input.readUnsignedShort()
        val utf8 = arrayOfNulls<String>(count)
        val classIdx = IntArray(count)
        val refs = mutableListOf<Pair<Int, Int>>() // class index, name-and-type index
        val natName = IntArray(count)
        var i = 1
        while (i < count) {
            when (val tag = input.readUnsignedByte()) {
                1 -> utf8[i] = input.readUTF()
                3, 4 -> input.readInt()
                5, 6 -> { input.readLong(); i++ }
                7 -> classIdx[i] = input.readUnsignedShort()
                8, 16, 19, 20 -> input.readUnsignedShort()
                9, 10, 11 -> refs += input.readUnsignedShort() to input.readUnsignedShort()
                12 -> { natName[i] = input.readUnsignedShort(); input.readUnsignedShort() }
                15 -> { input.readUnsignedByte(); input.readUnsignedShort() }
                17, 18 -> { input.readUnsignedShort(); input.readUnsignedShort() }
                else -> error("unknown constant pool tag $tag in $name")
            }
            i++
        }
        return Pool(
            owners = (1 until count).filter { classIdx[it] != 0 }.map { utf8[classIdx[it]].orEmpty() },
            methods = refs.map { (c, nat) -> utf8[classIdx[c]].orEmpty() to utf8[natName[nat]].orEmpty() },
        )
    }

    /** Lists the file-writing methods and classes a compiled class refers to. */
    private fun forbiddenRefs(name: String, classBytes: ByteArray, allowReadOnlyFileChannel: Boolean): List<String> {
        val pool = pool(name, classBytes)
        val out = mutableListOf<String>()
        for (owner in pool.owners) if (owner in forbiddenOwners) out += "$name -> $owner"
        for ((owner, method) in pool.methods) {
            val bad = when {
                owner == "java/nio/file/Files" -> method in forbiddenFilesMethods
                owner == "java/nio/channels/FileChannel" -> !allowReadOnlyFileChannel || method in setOf("write", "truncate", "transferFrom")
                owner.startsWith("kotlin/io/") -> listOf("write", "append", "copy", "create", "move").any(method::startsWith)
                owner == "com/ks/utility/archive/ArchiveEngine" -> method.startsWith("extract") || method.startsWith("create")
                else -> false
            }
            if (bad) out += "$name -> $owner.$method"
        }
        return out
    }
}

/** A deliberate write, outside the classes the watch filters as tests, to calibrate it. */
internal fun probeWrite(path: Path, text: String) {
    Files.write(path, text.toByteArray())
}
