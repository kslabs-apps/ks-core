package com.ks.utility.file

import com.ks.utility.file.doc.DocumentBlock
import com.ks.utility.file.doc.DocumentReadOptions
import com.ks.utility.file.doc.DocumentReader
import com.ks.utility.file.doc.DocumentResult
import com.ks.utility.file.doc.MarkdownBlock
import com.ks.utility.file.doc.MarkdownDocument
import com.ks.utility.file.doc.PlainTextDocument
import com.ks.utility.file.doc.RichDocument
import com.ks.utility.file.doc.TableAlignment
import com.ks.utility.file.doc.TableDocument
import com.ks.utility.file.doc.TextSpan
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DocumentParsersTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun parsesPlainTextAndEnforcesByteCap() {
        val file = tempDir.resolve("notes.txt")
        val content = "\uFEFFLine one\r\nLine two\rLine three"
        Files.writeString(file, content)

        val res = assertIs<DocumentResult.Success<PlainTextDocument>>(DocumentReader.read(file))
        assertEquals("Line one\nLine two\nLine three", res.document.text)
        assertEquals(3, res.document.lineCount)

        val text = assertIs<FileResult.Success<String>>(DocumentReader.extractSearchableText(file))
        assertEquals("Line one\nLine two\nLine three", text.value)

        val overLimit = DocumentReader.read(file, DocumentReadOptions(maxBytes = 10L))
        val err = assertIs<DocumentResult.Failure>(overLimit).error
        assertIs<FileEngineError.SizeLimitExceeded>(err)
    }

    @Test
    fun parsesStructuredMarkdownSafelyWithZeroNetworkCalls() {
        val md = """
            # HomeHub Guide

            Intro with **bold**, *italic*, ~~old~~, `inline()`, [Safe](https://example.org/docs), and [Bad](javascript:alert(1)).

            > Quoted line
            > second line

            - Bullet one
            - Bullet two

            1. First step
            2. Second step

            | Name | Count | Align |
            | :--- | :---: | ---: |
            | Alpha | 10 | A\|B |
            | Beta | 20 | C |

            ```kotlin
            val ok = true
            ```

            ---
        """.trimIndent()

        val res = assertIs<DocumentResult.Success<MarkdownDocument>>(
            DocumentReader.read(md.toByteArray(), "guide.md"),
        )
        val doc = res.document
        assertEquals("HomeHub Guide", doc.title)
        assertEquals(8, doc.blocks.size)

        val heading = assertIs<MarkdownBlock.Heading>(doc.blocks[0])
        assertEquals(1, heading.level)
        assertEquals("HomeHub Guide", heading.text)

        val para = assertIs<MarkdownBlock.Paragraph>(doc.blocks[1])
        val safeLink = para.inlines.filterIsInstance<TextSpan.Link>().first { it.label == "Safe" }
        val unsafeLink = para.inlines.filterIsInstance<TextSpan.Link>().first { it.label == "Bad" }
        assertTrue(safeLink.isSafeScheme)
        assertFalse(unsafeLink.isSafeScheme)
        assertTrue(para.inlines.any { it is TextSpan.Text && it.bold && it.text == "bold" })
        assertTrue(para.inlines.any { it is TextSpan.Text && it.italic && it.text == "italic" })
        assertTrue(para.inlines.any { it is TextSpan.Text && it.strikethrough && it.text == "old" })
        assertTrue(para.inlines.any { it is TextSpan.Text && it.code && it.text == "inline()" })

        assertIs<MarkdownBlock.BlockQuote>(doc.blocks[2])
        assertEquals(2, assertIs<MarkdownBlock.BulletList>(doc.blocks[3]).items.size)
        val ordered = assertIs<MarkdownBlock.OrderedList>(doc.blocks[4])
        assertEquals(1, ordered.start)
        assertEquals(2, ordered.items.size)

        val table = assertIs<MarkdownBlock.Table>(doc.blocks[5])
        assertEquals(listOf("Name", "Count", "Align"), table.headers)
        assertEquals(listOf(TableAlignment.LEFT, TableAlignment.CENTER, TableAlignment.RIGHT), table.alignments)
        assertEquals(listOf("Alpha", "10", "A|B"), table.rows[0])

        val fence = assertIs<MarkdownBlock.CodeFence>(doc.blocks[6])
        assertEquals("kotlin", fence.language)
        assertEquals("val ok = true", fence.code)
        assertIs<MarkdownBlock.ThematicBreak>(doc.blocks[7])

        val search = assertIs<FileResult.Success<String>>(DocumentReader.extractSearchableText(md.toByteArray(), "guide.md")).value
        assertTrue("HomeHub Guide" in search)
        assertTrue("Bullet two" in search)
        assertTrue("val ok = true" in search)
    }

    @Test
    fun parsesRfc4180CsvWithMultilineEscapedQuotesAndSafetyCaps() {
        val csv = "\uFEFFname,notes,count\r\n" +
            "\"Smith, \"\"Ada\"\"\",\"line 1\nline 2\",42\r\n" +
            "Bob,plain,7\r\n"

        val res = assertIs<DocumentResult.Success<TableDocument>>(
            DocumentReader.read(csv.toByteArray(), "people.csv"),
        )
        val sheet = res.document.primarySheet!!
        assertEquals(listOf("name", "notes", "count"), sheet.headers)
        assertEquals(2, sheet.rows.size)
        assertEquals("Smith, \"Ada\"", sheet.rows[0][0])
        assertEquals("line 1\nline 2", sheet.rows[0][1])
        assertEquals("42", sheet.rows[0][2])
        assertEquals(listOf("Bob", "plain", "7"), sheet.rows[1])

        // Row & column caps
        val capped = assertIs<DocumentResult.Success<TableDocument>>(
            DocumentReader.read(csv.toByteArray(), "people.csv", DocumentReadOptions(maxRows = 2, maxColumns = 2)),
        ).document.primarySheet!!
        assertTrue(capped.truncated)
        assertEquals(2, capped.headers.size)
        assertEquals(1, capped.rows.size)

        // Unterminated quote -> MalformedDocument
        val brokenCsv = "a,b\n\"unclosed,2\n"
        val broken = assertIs<DocumentResult.Failure>(DocumentReader.read(brokenCsv.toByteArray(), "bad.csv"))
        assertIs<FileEngineError.MalformedDocument>(broken.error)
    }

    @Test
    fun parsesDocxStructuredBlocksTablesLinksImagesAndIgnoresMacros() {
        val docxBytes = buildZip(
            "[Content_Types].xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/contentTypes"/>
            """.trimIndent(),
            "_rels/.rels" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
                </Relationships>
            """.trimIndent(),
            "docProps/core.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <dc:title>Architecture Note</dc:title>
                </cp:coreProperties>
            """.trimIndent(),
            "word/styles.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:style w:type="paragraph" w:styleId="H1"><w:name w:val="Heading 1"/></w:style>
                </w:styles>
            """.trimIndent(),
            "word/numbering.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:abstractNum w:abstractNumId="10"><w:lvl w:ilvl="0"><w:numFmt w:val="bullet"/></w:lvl></w:abstractNum>
                  <w:abstractNum w:abstractNumId="20"><w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/></w:lvl></w:abstractNum>
                  <w:num w:numId="1"><w:abstractNumId w:val="10"/></w:num>
                  <w:num w:numId="2"><w:abstractNumId w:val="20"/></w:num>
                </w:numbering>
            """.trimIndent(),
            "word/_rels/document.xml.rels" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rLink1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" Target="https://example.org" TargetMode="External"/>
                  <Relationship Id="rImg1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/logo.png"/>
                </Relationships>
            """.trimIndent(),
            "word/document.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
                            xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing">
                  <w:body>
                    <w:p><w:pPr><w:pStyle w:val="H1"/></w:pPr><w:r><w:t>Welcome</w:t></w:r></w:p>
                    <w:p>
                      <w:r><w:rPr><w:b/></w:rPr><w:t>Hello </w:t></w:r>
                      <w:hyperlink r:id="rLink1"><w:r><w:t>HomeHub</w:t></w:r></w:hyperlink>
                    </w:p>
                    <w:p><w:pPr><w:numPr><w:numId w:val="1"/></w:numPr></w:pPr><w:r><w:t>Item A</w:t></w:r></w:p>
                    <w:p><w:pPr><w:numPr><w:numId w:val="1"/></w:numPr></w:pPr><w:r><w:t>Item B</w:t></w:r></w:p>
                    <w:p><w:pPr><w:numPr><w:numId w:val="2"/></w:numPr></w:pPr><w:r><w:t>Step 1</w:t></w:r></w:p>
                    <w:tbl>
                      <w:tr><w:tc><w:p><w:r><w:t>Col1</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>Col2</w:t></w:r></w:p></w:tc></w:tr>
                      <w:tr><w:tc><w:p><w:r><w:t>V1</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>V2</w:t></w:r></w:p></w:tc></w:tr>
                    </w:tbl>
                    <w:p><w:r><w:drawing><wp:inline><wp:docPr id="1" name="Logo" descr="Brand logo"/><a:graphic><a:graphicData><a:blip r:embed="rImg1"/></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>
                  </w:body>
                </w:document>
            """.trimIndent(),
            "word/media/logo.png" to "PNGDATA",
            "word/vbaProject.bin" to "MALICIOUS_MACRO_BYTES",
        )

        val res = assertIs<DocumentResult.Success<RichDocument>>(DocumentReader.read(docxBytes, "note.docx"))
        val doc = res.document
        assertEquals("Architecture Note", doc.title)
        assertTrue(doc.hasIgnoredMacros)
        assertEquals(1, doc.embeddedImages.size)
        assertEquals("word/media/logo.png", doc.embeddedImages[0].path)

        val h1 = assertIs<DocumentBlock.Heading>(doc.blocks[0])
        assertEquals(1, h1.level)
        assertEquals("Welcome", h1.text)

        val p = assertIs<DocumentBlock.Paragraph>(doc.blocks[1])
        assertEquals("Hello HomeHub", p.text)
        assertTrue(p.runs.any { it is TextSpan.Link && it.destination == "https://example.org" && it.isSafeScheme })

        val bullets = assertIs<DocumentBlock.BulletList>(doc.blocks[2])
        assertEquals(2, bullets.items.size)
        val ordered = assertIs<DocumentBlock.OrderedList>(doc.blocks[3])
        assertEquals(1, ordered.items.size)
        val table = assertIs<DocumentBlock.Table>(doc.blocks[4])
        assertEquals(listOf(listOf("Col1", "Col2"), listOf("V1", "V2")), table.rows)
        val img = assertIs<DocumentBlock.ImageRef>(doc.blocks[5])
        assertEquals("word/media/logo.png", img.targetPath)
        assertEquals("Brand logo", img.altText)

        val search = assertIs<FileResult.Success<String>>(DocumentReader.extractSearchableText(docxBytes, "note.docx")).value
        assertTrue("Architecture Note" in search)
        assertTrue("Welcome" in search)
        assertTrue("Item B" in search)
        assertTrue("Col2" in search)
    }

    @Test
    fun parsesXlsxMultiSheetTabsAndRichValues() {
        val xlsxBytes = buildZip(
            "_rels/.rels" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>
            """.trimIndent(),
            "xl/workbook.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets>
                    <sheet name="Expenses" sheetId="1" r:id="rIdSheet1"/>
                    <sheet name="Summary" sheetId="2" r:id="rIdSheet2"/>
                  </sheets>
                </workbook>
            """.trimIndent(),
            "xl/_rels/workbook.xml.rels" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rIdSheet1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                  <Relationship Id="rIdSheet2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/>
                </Relationships>
            """.trimIndent(),
            "xl/sharedStrings.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <si><t>Category</t></si>
                  <si><r><t>Amount </t></r><r><t>(INR)</t></r></si>
                  <si><t>Groceries</t></si>
                </sst>
            """.trimIndent(),
            "xl/worksheets/sheet1.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1">
                      <c r="A1" t="s"><v>0</v></c>
                      <c r="B1" t="s"><v>1</v></c>
                      <c r="D1" t="inlineStr"><is><t>Verified</t></is></c>
                    </row>
                    <row r="2">
                      <c r="A2" t="s"><v>2</v></c>
                      <c r="B2"><v>450</v></c>
                      <c r="C2" t="str"><v>Cash</v></c>
                      <c r="D2" t="b"><v>1</v></c>
                    </row>
                  </sheetData>
                </worksheet>
            """.trimIndent(),
            "xl/worksheets/sheet2.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1"><c r="A1" t="inlineStr"><is><t>Total</t></is></c></row>
                    <row r="2"><c r="A2"><f>SUM(Expenses!B2:B2)</f><v>450</v></c></row>
                  </sheetData>
                </worksheet>
            """.trimIndent(),
        )

        val res = assertIs<DocumentResult.Success<TableDocument>>(DocumentReader.read(xlsxBytes, "budget.xlsx"))
        val doc = res.document
        assertEquals(2, doc.sheets.size)

        val sheet1 = doc.sheets[0]
        assertEquals("Expenses", sheet1.name)
        assertEquals(listOf("Category", "Amount (INR)", "", "Verified"), sheet1.headers)
        assertEquals(listOf(listOf("Groceries", "450", "Cash", "TRUE")), sheet1.rows)

        val sheet2 = doc.sheets[1]
        assertEquals("Summary", sheet2.name)
        assertEquals(listOf("Total"), sheet2.headers)
        assertEquals(listOf(listOf("450")), sheet2.rows)

        val text = assertIs<FileResult.Success<String>>(DocumentReader.extractSearchableText(xlsxBytes, "budget.xlsx")).value
        assertTrue("Expenses" in text && "Groceries" in text && "Summary" in text && "450" in text)
    }

    @Test
    fun detectsLegacyDocAndXlsCleanlyWithoutCrash() {
        val ole2 = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
            0, 0, 0, 0,
        )
        val docFile = tempDir.resolve("old.doc")
        val xlsFile = tempDir.resolve("old.xls")
        Files.write(docFile, ole2)
        Files.write(xlsFile, ole2)

        val docRes = assertIs<DocumentResult.UnsupportedLegacyFormat>(DocumentReader.read(docFile))
        assertEquals(FileType.DOC, docRes.type)

        val xlsRes = assertIs<DocumentResult.UnsupportedLegacyFormat>(DocumentReader.read(xlsFile))
        assertEquals(FileType.XLS, xlsRes.type)
    }

    @Test
    fun rejectsHostileXxeZipSlipZipBombAndCorruptInputs() {
        // 1. XXE in DOCX document.xml
        val xxeDocx = buildZip(
            "word/document.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body>
                </w:document>
            """.trimIndent(),
        )
        val xxeRes = assertIs<DocumentResult.Failure>(DocumentReader.read(xxeDocx, "xxe.docx"))
        assertIs<FileEngineError.XxeAttempt>(xxeRes.error)

        // 2. Billion laughs / DTD entity in XLSX
        val xxeXlsx = buildZip(
            "xl/workbook.xml" to """
                <?xml version="1.0"?>
                <!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;">]>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"/>
            """.trimIndent(),
        )
        val xxeXlsxRes = assertIs<DocumentResult.Failure>(DocumentReader.read(xxeXlsx, "xxe.xlsx"))
        assertIs<FileEngineError.XxeAttempt>(xxeXlsxRes.error)

        // 3. Zip-Slip path traversal in DOCX
        val slipDocx = buildZip(
            "../../evil.txt" to "pwned",
            "word/document.xml" to "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body/></w:document>",
        )
        val slipRes = assertIs<DocumentResult.Failure>(DocumentReader.read(slipDocx, "slip.docx"))
        assertIs<FileEngineError.SecurityViolation>(slipRes.error)

        // 4. Zip bomb exceeding configured maxBytes limit
        val bombXml = "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>" +
            "A".repeat(400_000) +
            "</w:t></w:r></w:p></w:body></w:document>"
        val bombDocx = buildZip("word/document.xml" to bombXml)
        val bombRes = assertIs<DocumentResult.Failure>(
            DocumentReader.read(bombDocx, "bomb.docx", DocumentReadOptions(maxBytes = 100_000L)),
        )
        assertIs<FileEngineError.ZipBomb>(bombRes.error)

        // 5. Truncated/corrupt DOCX
        val corruptBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3, 4)
        val corruptRes = assertIs<DocumentResult.Failure>(DocumentReader.read(corruptBytes, "broken.docx"))
        assertIs<FileEngineError.MalformedDocument>(corruptRes.error)

        // 6. Malformed XML inside valid ZIP
        val badXmlDocx = buildZip("word/document.xml" to "<w:document><w:body><unclosed></w:document>")
        val badXmlRes = assertIs<DocumentResult.Failure>(DocumentReader.read(badXmlDocx, "badxml.docx"))
        assertIs<FileEngineError.MalformedDocument>(badXmlRes.error)
    }

    private fun buildZip(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
