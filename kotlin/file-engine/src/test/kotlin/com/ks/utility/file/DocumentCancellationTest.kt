package com.ks.utility.file

import com.ks.utility.file.crypto.ChunkedAesGcm
import com.ks.utility.file.doc.DocumentReadOptions
import com.ks.utility.file.doc.DocumentReader
import com.ks.utility.file.doc.DocumentResult
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

// issue: KU-073
// AST-049: a caller (StreamFlix's document extraction) must be able to stop a real parser.
// DocumentReadOptions.isCancelled is asked before a read starts, on every bulk read of the
// document's bytes, between OOXML parts and worksheets, inside the SAX parse of the large parts,
// and every 256 Markdown lines (text already in memory is one decode, asked before it starts);
// a cancelled read returns FileEngineError.Cancelled.
class DocumentCancellationTest {
    @TempDir
    lateinit var tmp: Path

    // ---- fixtures: each large enough that its read asks isCancelled many times ----------------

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

    private val paragraphs = 20_000
    private val rows = 20_000

    private fun docx(): ByteArray = zip(
        "[Content_Types].xml" to """<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""",
        "_rels/.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
        "word/document.xml" to buildString {
            append("""<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")
            repeat(paragraphs) { append("<w:p><w:r><w:t>Paragraph number $it of the long letter</w:t></w:r></w:p>") }
            append("</w:body></w:document>")
        },
    )

    private fun xlsx(): ByteArray = zip(
        "[Content_Types].xml" to """<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""",
        "_rels/.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
        "xl/workbook.xml" to """<?xml version="1.0"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="S" sheetId="1" r:id="rId1"/></sheets></workbook>""",
        "xl/_rels/workbook.xml.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
        "xl/worksheets/sheet1.xml" to buildString {
            append("""<?xml version="1.0"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
            repeat(rows) { append("""<row r="${it + 1}"><c r="A${it + 1}" t="inlineStr"><is><t>row $it</t></is></c><c r="B${it + 1}"><v>$it</v></c></row>""") }
            append("</sheetData></worksheet>")
        },
    )

    private fun csv(): ByteArray = buildString { repeat(rows) { append("name $it,$it,\"quoted, $it\"\n") } }.toByteArray()

    private fun markdown(): ByteArray = buildString { repeat(paragraphs) { append("Line $it of the notes\n\n") } }.toByteArray()

    private fun text(): ByteArray = buildString { repeat(paragraphs) { append("Plain line $it\n") } }.toByteArray()

    private val documents: List<Pair<String, () -> ByteArray>> = listOf(
        "notes.txt" to ::text,
        "notes.md" to ::markdown,
        "stock.csv" to ::csv,
        "letter.docx" to ::docx,
        "book.xlsx" to ::xlsx,
    )

    /** Says "cancel" from its [n]th question on, counting every question. */
    private class CancelAt(private val n: Int) : () -> Boolean {
        val asked = AtomicInteger()
        override fun invoke(): Boolean = asked.incrementAndGet() >= n
    }

    private fun DocumentResult<*>.assertCancelled(what: String) {
        assertEquals(FileEngineError.Cancelled, assertIs<DocumentResult.Failure>(this, "$what: $this").error, what)
    }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    fun aReadCancelledBeforeItStartsReturnsCancelled() {
        val options = DocumentReadOptions(isCancelled = { true })
        for ((name, build) in documents) {
            val bytes = build()
            val file = tmp.resolve(name).also { Files.write(it, bytes) }
            DocumentReader.read(bytes, name, options).assertCancelled("$name (bytes)")
            DocumentReader.read(file, options).assertCancelled("$name (path)")
            assertEquals(FileResult.Failure(FileEngineError.Cancelled), FileEngine.extractSearchableText(file, options), name)
        }
        DocumentReader.readStream(ByteArrayInputStream(csv()), FileType.CSV, "s", options).assertCancelled("CSV stream")
    }

    @Test
    fun aReadCancelledWhileItRunsStopsAndReturnsCancelled() {
        for ((name, build) in documents) {
            val bytes = build()
            val file = tmp.resolve(name).also { Files.write(it, bytes) }
            // Plain text already in memory is one decode, asked only before it starts (above).
            val sources = if (name.endsWith(".txt")) listOf("path") else listOf("bytes", "path")
            for (source in sources) {
                // The first few questions say "go on": the read has started before it is cancelled.
                val cancel = CancelAt(5)
                val options = DocumentReadOptions(isCancelled = cancel)
                val result = if (source == "bytes") DocumentReader.read(bytes, name, options) else DocumentReader.read(file, options)
                result.assertCancelled("$name ($source)")
                assertEquals(5, cancel.asked.get(), "$name ($source) stopped at the first 'cancel'")
            }
        }
    }

    @Test
    fun aReadThatIsNeverCancelledAsksAndStillSucceeds() {
        for ((name, build) in documents) {
            val asked = AtomicInteger()
            val options = DocumentReadOptions(isCancelled = { asked.incrementAndGet(); false })
            val file = tmp.resolve(name).also { Files.write(it, build()) }
            val result = DocumentReader.read(file, options)
            assertIs<DocumentResult.Success<*>>(result, "$name: $result")
            assertTrue(asked.get() >= 5, "$name asked only ${asked.get()} times")
        }
    }

    @Test
    fun anotherThreadCanStopALongRead() {
        // As StreamFlix does it: an AtomicBoolean set by a timeout on another thread.
        val bytes = xlsx()
        val cancelled = AtomicBoolean(false)
        val started = AtomicInteger()
        val options = DocumentReadOptions(isCancelled = {
            if (started.incrementAndGet() == 3) {
                val setter = Thread { cancelled.set(true) }
                setter.start()
                setter.join()
            }
            cancelled.get()
        })
        DocumentReader.read(bytes, "book.xlsx", options).assertCancelled("xlsx")
    }

    @Test
    fun encryptedDocumentsCanBeCancelledToo() {
        val key = ChunkedAesGcm.generateKey()
        for ((name, build) in documents) {
            val enc = tmp.resolve("$name.ksenc")
            Files.write(enc, ChunkedAesGcm.encryptBytes(build(), key))
            FileEngine.readEncryptedDocument(enc, key, name, DocumentReadOptions(isCancelled = { true }))
                .assertCancelled("$name (encrypted, before)")
            val cancel = CancelAt(4)
            FileEngine.readEncryptedDocument(enc, key, name, DocumentReadOptions(isCancelled = cancel))
                .assertCancelled("$name (encrypted, during)")
            assertEquals(4, cancel.asked.get(), name)
        }
    }

    @Test
    fun theOptionsStayCompatible() {
        // The v0.30.0 constructor is still in the class file for code compiled against it.
        val old = DocumentReadOptions::class.java.getConstructor(
            Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, Double::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Charset::class.java,
        ).newInstance(5L, 6, 7.0, 8, 9, 10, Charsets.UTF_8)
        assertEquals(DocumentReadOptions(5L, 6, 7.0, 8, 9, 10, Charsets.UTF_8), old)
        assertEquals(null, old.isCancelled)
        // And its default-arguments bridge, which named-argument calls compiled against v0.30.0 use.
        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        val bridge = DocumentReadOptions::class.java.getConstructor(
            Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, Double::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Charset::class.java,
            Int::class.javaPrimitiveType, marker,
        ).newInstance(5L, 0, 0.0, 0, 0, 0, null, 0b1111110, null)
        assertEquals(DocumentReadOptions(maxBytes = 5L), bridge)
        val check = { false }
        assertEquals(check, DocumentReadOptions(isCancelled = check).copy(maxRows = 3).isCancelled, "copy keeps the check")
    }
}
