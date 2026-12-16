package com.ks.utility.file.pdf

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Small PDFs written by the tests themselves (no outside files): valid, hostile and broken. */
object TestPdfs {
    class Page(
        val width: Int,
        val height: Int,
        val rotate: Int = 0,
        val content: String? = null,
        val extra: String = "",
    )

    /** A red square over the left half of a 200 x 100 pt page. */
    val RED_LEFT_HALF = "1 0 0 rg 0 0 100 100 re f"

    fun build(
        pages: List<Page>,
        catalogExtra: String = "",
        encrypt: String? = null,
        id: ByteArray? = null,
        extraObjects: List<String> = emptyList(),
    ): ByteArray {
        // Objects: 1 catalog, 2 pages, then per page: page and (optional) content, then extras.
        val objects = mutableListOf<String>()
        objects += "" // catalog, filled below
        objects += "" // pages, filled below
        val kids = mutableListOf<Int>()
        for (page in pages) {
            val pageNum = objects.size + 1
            kids += pageNum
            objects += "" // placeholder
            val contentRef = page.content?.let {
                objects += "<< /Length ${it.length} >>\nstream\n$it\nendstream"
                " /Contents ${objects.size} 0 R"
            } ?: ""
            objects[pageNum - 1] = "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${page.width} ${page.height}]" +
                (if (page.rotate != 0) " /Rotate ${page.rotate}" else "") + contentRef + page.extra + " >>"
        }
        objects[0] = "<< /Type /Catalog /Pages 2 0 R$catalogExtra >>"
        objects[1] = "<< /Type /Pages /Kids [${kids.joinToString(" ") { "$it 0 R" }}] /Count ${kids.size} >>"
        objects += extraObjects
        var encryptRef = ""
        if (encrypt != null) {
            objects += encrypt
            encryptRef = " /Encrypt ${objects.size} 0 R"
        }
        val idRef = id?.let { " /ID [<${it.hex()}> <${it.hex()}>]" } ?: ""

        val out = ByteArrayOutputStream()
        fun write(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        write("%PDF-1.4\n%âãÏÓ\n")
        val offsets = objects.mapIndexed { i, body ->
            val offset = out.size()
            write("${i + 1} 0 obj\n$body\nendobj\n")
            offset
        }
        val xref = out.size()
        write("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { write("%010d 00000 n \n".format(it)) }
        write("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R$encryptRef$idRef >>\nstartxref\n$xref\n%%EOF\n")
        return out.toByteArray()
    }

    fun threePages(): ByteArray = build(
        listOf(
            Page(200, 100, content = RED_LEFT_HALF),
            Page(200, 100, rotate = 90, content = RED_LEFT_HALF),
            Page(595, 842),
        ),
    )

    fun zeroPages(): ByteArray = build(emptyList())

    fun manyPages(count: Int): ByteArray = build(List(count) { Page(100, 100) })

    /** JavaScript on open, a launch action and a web link: all must be ignored, the page drawn. */
    fun hostileActions(): ByteArray = build(
        listOf(
            Page(
                200, 100, content = RED_LEFT_HALF,
                extra = " /Annots [5 0 R 6 0 R]",
            ),
        ),
        catalogExtra = " /OpenAction << /S /JavaScript /JS (app.launchURL\\(\"https://example.invalid/\"\\);) >>",
        extraObjects = listOf(
            "<< /Type /Annot /Subtype /Link /Rect [0 0 100 100] /A << /S /Launch /F (calc.exe) >> >>",
            "<< /Type /Annot /Subtype /Link /Rect [100 0 200 100] /A << /S /URI /URI (https://example.invalid/) >> >>",
        ),
    )

    // Standard security handler, revision 2 (RC4, 40-bit), written by hand for the tests.
    private val PAD = intArrayOf(
        0x28, 0xBF, 0x4E, 0x5E, 0x4E, 0x75, 0x8A, 0x41, 0x64, 0x00, 0x4E, 0x56, 0xFF, 0xFA, 0x01, 0x08,
        0x2E, 0x2E, 0x00, 0xB6, 0xD0, 0x68, 0x3E, 0x80, 0x2F, 0x0C, 0xA9, 0xFE, 0x64, 0x53, 0x69, 0x7A,
    ).map { it.toByte() }.toByteArray()

    /**
     * An encrypted PDF (pages without content, so no object needs encrypting). With a non-empty
     * [userPassword] it cannot be opened without the password; with an empty one it opens.
     */
    fun encrypted(userPassword: String, ownerPassword: String = "owner"): ByteArray {
        val id = ByteArray(16) { (it * 7 + 3).toByte() }
        val permissions = -44
        val ownerKey = md5(pad(ownerPassword)).copyOf(5)
        val o = rc4(ownerKey, pad(userPassword))
        val p = byteArrayOf(permissions.toByte(), (permissions shr 8).toByte(), (permissions shr 16).toByte(), (permissions shr 24).toByte())
        val key = md5(pad(userPassword) + o + p + id).copyOf(5)
        val u = rc4(key, PAD)
        val dict = "<< /Filter /Standard /V 1 /R 2 /O <${o.hex()}> /U <${u.hex()}> /P $permissions >>"
        return build(listOf(Page(200, 100), Page(200, 100)), encrypt = dict, id = id)
    }

    private fun pad(password: String): ByteArray =
        (password.toByteArray(Charsets.ISO_8859_1) + PAD).copyOf(32)

    private fun md5(bytes: ByteArray) = MessageDigest.getInstance("MD5").digest(bytes)

    private fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            s[i] = s[j].also { s[j] = s[i] }
        }
        var i = 0
        j = 0
        return ByteArray(data.size) { n ->
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            s[i] = s[j].also { s[j] = s[i] }
            (data[n].toInt() xor s[(s[i] + s[j]) and 0xFF]).toByte()
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
