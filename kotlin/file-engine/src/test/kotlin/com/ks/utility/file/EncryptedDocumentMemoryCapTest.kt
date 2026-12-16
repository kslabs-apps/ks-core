package com.ks.utility.file

import com.ks.utility.file.crypto.ChunkedAesGcm
import com.ks.utility.file.doc.DocumentReadOptions
import com.ks.utility.file.doc.DocumentReader
import com.ks.utility.file.doc.DocumentResult
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

// issue: KU-062
// AST-046 follow-up: an encrypted DOCX/XLSX is read whole in memory, so Android phones and
// Google TV get a 32 MiB in-memory limit and desktop/server JVMs 100 MiB. The limit bounds both
// the decrypted container and the parts decompressed from it, and a document over it fails with
// a size error before its bytes are buffered. Streamed text formats keep DocumentReadOptions.maxBytes.
class EncryptedDocumentMemoryCapTest {
    @TempDir
    lateinit var tmp: Path

    private fun docx(text: String): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            fun put(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            put("[Content_Types].xml", """<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""")
            put("_rels/.rels", """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""")
            put("word/document.xml", """<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:body></w:document>""")
        }
        return bos.toByteArray()
    }

    private fun encrypt(plain: ByteArray, name: String): Pair<Path, javax.crypto.SecretKey> {
        val key = ChunkedAesGcm.generateKey()
        val path = tmp.resolve("$name.ksenc")
        Files.write(path, ChunkedAesGcm.encryptBytes(plain, key))
        return path to key
    }

    @Test
    fun androidAndGoogleTvGetTheSmallerLimitAndDesktopTheLarger() {
        val mib = 1024L * 1024
        assertEquals(32 * mib, EncryptedDocumentLimits.ANDROID_MAX_IN_MEMORY_BYTES)
        assertEquals(100 * mib, EncryptedDocumentLimits.DESKTOP_MAX_IN_MEMORY_BYTES)
        // What ART reports on a Pixel and on a Google TV.
        assertEquals(32 * mib, EncryptedDocumentLimits.forRuntime("Dalvik", "The Android Project"))
        assertEquals(32 * mib, EncryptedDocumentLimits.forRuntime(null, "The Android Project"))
        // HotSpot on macOS, Windows and Linux, and an unknown runtime.
        assertEquals(100 * mib, EncryptedDocumentLimits.forRuntime("OpenJDK 64-Bit Server VM", "Eclipse Adoptium"))
        assertEquals(100 * mib, EncryptedDocumentLimits.forRuntime(null, null))
        // These tests run on a desktop JVM.
        assertEquals(100 * mib, EncryptedDocumentLimits.defaultMaxInMemoryBytes)
    }

    @Test
    fun aDocumentOverTheLimitFailsAndOneAtTheLimitReads() {
        val plain = docx("Secret cap text")
        val (enc, key) = encrypt(plain, "cap.docx")
        val size = plain.size.toLong()

        val over = FileEngine.readEncryptedDocument(enc, key, "cap.docx", DocumentReadOptions(), size - 1)
        val error = assertIs<FileEngineError.SizeLimitExceeded>(assertIs<DocumentResult.Failure>(over, "$over").error)
        assertEquals(size, error.actualBytes)
        assertEquals(size - 1, error.limitBytes)

        val at = FileEngine.readEncryptedDocument(enc, key, "cap.docx", DocumentReadOptions(), size)
        val doc = assertIs<DocumentResult.Success<*>>(at, "$at").document
        assertTrue("Secret cap text" in DocumentReader.extractSearchableText(doc))
    }

    @Test
    fun partsThatDecompressPastTheLimitFailEvenWhenTheContainerFits() {
        // About 1.5 MiB of hard-to-compress text: the container is just over 1 MiB, the part 1.5 MiB.
        val text = Base64.getEncoder().encodeToString(Random(62).nextBytes(1_150_000))
        val plain = docx(text)
        val (enc, key) = encrypt(plain, "big.docx")
        val limit = plain.size.toLong() + 4096
        assertTrue(text.length > limit, "the fixture must decompress past the limit")

        val result = FileEngine.readEncryptedDocument(enc, key, "big.docx", DocumentReadOptions(), limit)
        val error = assertIs<FileEngineError.ZipBomb>(assertIs<DocumentResult.Failure>(result, "$result").error)
        assertEquals(limit, error.limitBytes)

        // The same document reads with the desktop default.
        val ok = FileEngine.readEncryptedDocument(enc, key, fileNameHint = "big.docx")
        assertIs<DocumentResult.Success<*>>(ok, "$ok")
    }

    @Test
    fun theSmallerOfTheLimitAndMaxBytesApplies() {
        val plain = docx("Secret max bytes")
        val (enc, key) = encrypt(plain, "m.docx")
        val result = FileEngine.readEncryptedDocument(
            enc, key, "m.docx", DocumentReadOptions(maxBytes = plain.size.toLong() - 1), EncryptedDocumentLimits.ANDROID_MAX_IN_MEMORY_BYTES,
        )
        val error = assertIs<FileEngineError.SizeLimitExceeded>(assertIs<DocumentResult.Failure>(result).error)
        assertEquals(plain.size.toLong() - 1, error.limitBytes)
        assertFailsWith<IllegalArgumentException> {
            FileEngine.readEncryptedDocument(enc, key, "m.docx", DocumentReadOptions(), 0L)
        }
    }

    @Test
    fun streamedTextIsNotHeldToTheInMemoryLimit() {
        val body = "line of text\n".repeat(2_000)
        val (enc, key) = encrypt(body.toByteArray(), "notes.txt")
        val result = FileEngine.readEncryptedDocument(enc, key, "notes.txt", DocumentReadOptions(), 1024L)
        val doc = assertIs<DocumentResult.Success<*>>(result, "$result").document
        assertTrue(DocumentReader.extractSearchableText(doc).contains("line of text"))
    }
}
