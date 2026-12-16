package com.ks.utility.file

import com.ks.utility.archive.ArchiveFormat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileTypeDetectorTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun magicBytesBeatSpoofedExtensions() {
        val pdfNamedTxt = tempDir.resolve("fake.txt")
        Files.write(pdfNamedTxt, "%PDF-1.7\n1 0 obj\n".toByteArray())
        val pdf = FileTypeDetector.detect(pdfNamedTxt)
        assertEquals(FileType.PDF, pdf.type)
        assertTrue(pdf.detectedByMagic)

        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13)
        val pngNamedCsv = FileTypeDetector.detect(pngHeader, "image.csv")
        assertEquals(FileType.IMAGE, pngNamedCsv.type)
        assertEquals("image/png", pngNamedCsv.mimeType)
        assertTrue(pngNamedCsv.detectedByMagic)

        val ole2Doc = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
        )
        assertEquals(FileType.DOC, FileTypeDetector.detect(ole2Doc, "legacy.doc").type)
        assertEquals(FileType.XLS, FileTypeDetector.detect(ole2Doc, "legacy.xls").type)
        assertEquals(FileType.DOC, FileTypeDetector.detect(ole2Doc, "renamed.docx").type)
    }

    @Test
    fun distinguishesDocxXlsxAndZipArchivesByContents() {
        val docxPath = tempDir.resolve("report.bin")
        Files.write(docxPath, minimalZip("word/document.xml" to "<w:document/>"))
        assertEquals(FileType.DOCX, FileTypeDetector.detect(docxPath).type)

        val xlsxPath = tempDir.resolve("sheet.bin")
        Files.write(xlsxPath, minimalZip("xl/workbook.xml" to "<workbook/>"))
        assertEquals(FileType.XLSX, FileTypeDetector.detect(xlsxPath).type)

        val plainZip = tempDir.resolve("renamed.docx")
        Files.write(plainZip, minimalZip("readme.txt" to "hello"))
        val zipDet = FileTypeDetector.detect(plainZip)
        assertEquals(FileType.ARCHIVE, zipDet.type)
        assertEquals(ArchiveFormat.ZIP, zipDet.archiveFormat)
    }

    @Test
    fun detectsMediaTextAndUnknownFormats() {
        val flac = "fLaC\u0000\u0000\u0000\u0022".toByteArray(Charsets.US_ASCII)
        assertEquals(FileType.AUDIO, FileTypeDetector.detect(flac, null).type)

        val mp4 = byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray(Charsets.US_ASCII) + ByteArray(8)
        assertEquals(FileType.VIDEO, FileTypeDetector.detect(mp4, null).type)

        val mkv = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x00)
        assertEquals(FileType.VIDEO, FileTypeDetector.detect(mkv, "movie.mkv").type)
        assertEquals(FileType.AUDIO, FileTypeDetector.detect(mkv, "soundtrack.mka").type)

        val md = FileTypeDetector.detect("# Title\n".toByteArray(), "notes.md")
        assertEquals(FileType.MD, md.type)
        assertFalse(md.detectedByMagic)

        assertEquals(FileType.CSV, FileTypeDetector.detect("a,b\n1,2\n".toByteArray(), "data.csv").type)
        assertEquals(FileType.TXT, FileTypeDetector.detect("hello".toByteArray(), "notes.txt").type)
        assertEquals(FileType.UNKNOWN, FileTypeDetector.detect(byteArrayOf(1, 2, 3, 4), "data.bin").type)
        assertEquals(FileType.UNKNOWN, FileTypeDetector.detectByExtension(null))
    }

    private fun minimalZip(vararg entries: Pair<String, String>): ByteArray {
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
