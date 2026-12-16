package com.ks.utility.file

import com.ks.utility.file.doc.DocumentReader
import com.ks.utility.file.doc.DocumentResult
import com.ks.utility.file.doc.RichDocument
import com.ks.utility.file.doc.TableDocument
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Android has no StAX (`javax.xml.stream`), so the file engine must never use it (KU-041). */
class NoStaxTest {
    // issue: KU-041
    @Test
    fun noFileEngineMainClassOrSourceReferencesStax() {
        val classesDir = File("build/classes/kotlin/main")
        val classFiles = classesDir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.toList()
        assertTrue(classFiles.isNotEmpty(), "no compiled main classes found in ${classesDir.absolutePath}")
        val needle = "javax/xml/stream".toByteArray(Charsets.ISO_8859_1)
        val offendingClasses = classFiles.filter { indexOf(it.readBytes(), needle) >= 0 }.map { it.relativeTo(classesDir).path }
        assertEquals(emptyList(), offendingClasses, "main classes reference javax.xml.stream, which Android lacks")

        val sourceDir = File("src/main")
        val usage = Regex("""javax\.xml\.stream\.[A-Za-z*]""")
        val offendingSources = sourceDir.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
            .filter { usage.containsMatchIn(it.readText()) }
            .map { it.relativeTo(sourceDir).path }
            .toList()
        assertEquals(emptyList(), offendingSources, "main sources use javax.xml.stream, which Android lacks")
    }

    // issue: KU-041
    @Test
    fun docxAndXlsxStillReadAndRefuseUtf16Doctype() {
        val docx = zip(
            "word/document.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t xml:space="preserve">A &amp; B</w:t></w:r></w:p></w:body>
                </w:document>""".toByteArray(),
        )
        val doc = assertIs<DocumentResult.Success<*>>(DocumentReader.read(docx, "a.docx")).document as RichDocument
        assertEquals("A & B", DocumentReader.extractSearchableText(doc).trim())

        val xlsx = zip(
            "xl/workbook.xml" to """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                <sheets><sheet name="S" r:id="rId1"/></sheets></workbook>""".toByteArray(),
            "xl/_rels/workbook.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                </Relationships>""".toByteArray(),
            "xl/worksheets/sheet1.xml" to """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>H</t></is></c><c r="B1"><v>1</v></c></row>
                <row r="2"><c r="B2" t="b"><v>1</v></c></row>
                </sheetData></worksheet>""".toByteArray(),
        )
        val table = assertIs<DocumentResult.Success<*>>(DocumentReader.read(xlsx, "a.xlsx")).document as TableDocument
        assertEquals(listOf("H", "1"), table.sheets.single().headers)
        assertEquals(listOf(listOf("", "TRUE")), table.sheets.single().rows)

        val utf16 = """<?xml version="1.0" encoding="UTF-16"?>
            <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body></w:document>"""
            .toByteArray(Charsets.UTF_16)
        val res = assertIs<DocumentResult.Failure>(DocumentReader.read(zip("word/document.xml" to utf16), "x.docx"))
        assertIs<FileEngineError.XxeAttempt>(res.error)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
