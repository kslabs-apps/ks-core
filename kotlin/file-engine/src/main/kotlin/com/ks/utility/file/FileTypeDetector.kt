package com.ks.utility.file

import com.ks.utility.archive.ArchiveDetector
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.BoundedZipReader
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * Magic-byte and extension detector for documents, media, and archives.
 *
 * Magic bytes always take priority over filename extensions so spoofed extensions (e.g., an executable
 * or archive renamed to `.txt` or `.docx`) are classified accurately.
 */
object FileTypeDetector {
    private const val HEADER_PROBE_BYTES = 8192

    private val MAGIC_PDF = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D) // %PDF-
    private val MAGIC_OLE2 = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
    )
    private val MAGIC_OLE2_SHORT = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte())
    private val MAGIC_PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val MAGIC_GIF87 = "GIF87a".toByteArray(Charsets.US_ASCII)
    private val MAGIC_GIF89 = "GIF89a".toByteArray(Charsets.US_ASCII)
    private val MAGIC_TIFF_LE = byteArrayOf(0x49, 0x49, 0x2A, 0x00)
    private val MAGIC_TIFF_BE = byteArrayOf(0x4D, 0x4D, 0x00, 0x2A)
    private val MAGIC_ICO = byteArrayOf(0x00, 0x00, 0x01, 0x00)
    private val MAGIC_FLAC = "fLaC".toByteArray(Charsets.US_ASCII)
    private val MAGIC_OGG = "OggS".toByteArray(Charsets.US_ASCII)
    private val MAGIC_EBML = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
    private val MAGIC_FLV = byteArrayOf(0x46, 0x4C, 0x56, 0x01)
    private val MAGIC_ASF = byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11)
    private val MAGIC_MPEG_PS = byteArrayOf(0x00, 0x00, 0x01, 0xBA.toByte())

    private val IMAGE_BRANDS = setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif", "avis")
    private val AUDIO_BRANDS = setOf("M4A ", "M4B ", "M4P ")
    private val VIDEO_BRANDS = setOf("mp41", "mp42", "isom", "iso2", "M4V ", "qt  ", "avc1", "hev1", "3gp4", "3gp5", "3gp6", "3g2a")

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "tiff", "tif", "heic", "heif", "avif", "ico", "svg", "jxl")
    private val AUDIO_EXTS = setOf("mp3", "flac", "wav", "aac", "m4a", "m4b", "ogg", "oga", "opus", "wma", "aiff", "aif", "alac", "amr", "mid", "midi", "mka")
    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "wmv", "flv", "ts", "m2ts", "mts", "mpg", "mpeg", "3gp", "ogv", "vob")
    private val TXT_EXTS = setOf("txt", "text", "log")
    private val MD_EXTS = setOf("md", "markdown")

    /** Detects the type of [path] using magic bytes (and OOXML zip inspection) with extension fallback. */
    fun detect(path: Path): FileDetection {
        if (!Files.isRegularFile(path)) return FileDetection(FileType.UNKNOWN, detectedByMagic = false)
        val header = ByteArray(HEADER_PROBE_BYTES)
        val readCount = runCatching {
            Files.newInputStream(path).use { readUpTo(it, header) }
        }.getOrElse { return FileDetection(FileType.UNKNOWN, detectedByMagic = false) }
        val slice = if (readCount == header.size) header else header.copyOf(readCount)
        val fileName = path.fileName?.toString()

        if (isZipMagic(slice)) {
            val ooxml = inspectOoxmlEntries(ArchiveSource.File(path), fileName)
            if (ooxml != null) return ooxml
        }

        val initial = detect(slice, fileName)
        if (initial.type == FileType.ARCHIVE) {
            val archiveDetection = ArchiveDetector.detect(path)
            if (archiveDetection != null) {
                return FileDetection(
                    type = FileType.ARCHIVE,
                    detectedByMagic = archiveDetection.detectedByMagic,
                    archiveFormat = archiveDetection.format,
                    mimeType = mimeForArchive(archiveDetection.format),
                )
            }
        }
        return initial
    }

    /** Detects the type of an in-memory [header] / payload buffer with optional [fileName] hint. */
    fun detect(header: ByteArray, fileName: String? = null): FileDetection {
        val ext = extensionOf(fileName)

        if (startsWith(header, MAGIC_PDF)) {
            return FileDetection(FileType.PDF, detectedByMagic = true, mimeType = "application/pdf")
        }

        if (startsWith(header, MAGIC_OLE2) || startsWith(header, MAGIC_OLE2_SHORT)) {
            val legacyType = classifyOle2(header, ext)
            val mime = if (legacyType == FileType.XLS) "application/vnd.ms-excel" else "application/msword"
            return FileDetection(legacyType, detectedByMagic = true, mimeType = mime)
        }

        if (isZipMagic(header)) {
            val ooxmlFromEntries = if (header.size > 64) inspectOoxmlEntries(ArchiveSource.Bytes(header, fileName ?: "doc"), fileName) else null
            if (ooxmlFromEntries != null) return ooxmlFromEntries
            if (ext == "docx") {
                return FileDetection(FileType.DOCX, detectedByMagic = true, mimeType = MIME_DOCX)
            }
            if (ext == "xlsx") {
                return FileDetection(FileType.XLSX, detectedByMagic = true, mimeType = MIME_XLSX)
            }
            return FileDetection(FileType.ARCHIVE, detectedByMagic = true, archiveFormat = ArchiveFormat.ZIP, mimeType = "application/zip")
        }

        detectImageMagic(header)?.let { mime ->
            return FileDetection(FileType.IMAGE, detectedByMagic = true, mimeType = mime)
        }
        detectAudioOrVideoMagic(header, ext)?.let { return it }

        ArchiveDetector.detect(header, fileName)?.let { arch ->
            if (arch.detectedByMagic) {
                return FileDetection(FileType.ARCHIVE, detectedByMagic = true, archiveFormat = arch.format, mimeType = mimeForArchive(arch.format))
            }
        }

        val byExt = detectByExtension(fileName)
        return FileDetection(
            type = byExt,
            detectedByMagic = false,
            archiveFormat = if (byExt == FileType.ARCHIVE) ArchiveDetector.detectByExtension(fileName) else null,
            mimeType = defaultMimeFor(byExt),
        )
    }

    /** Classifies purely from [fileName]'s extension. */
    fun detectByExtension(fileName: String?): FileType {
        if (fileName.isNullOrBlank()) return FileType.UNKNOWN
        if (ArchiveDetector.detectByExtension(fileName) != null) return FileType.ARCHIVE
        val ext = extensionOf(fileName) ?: return FileType.UNKNOWN
        return when {
            ext == "pdf" -> FileType.PDF
            ext == "docx" -> FileType.DOCX
            ext == "xlsx" -> FileType.XLSX
            ext == "doc" -> FileType.DOC
            ext == "xls" -> FileType.XLS
            ext in MD_EXTS -> FileType.MD
            ext == "csv" -> FileType.CSV
            ext in TXT_EXTS -> FileType.TXT
            ext in IMAGE_EXTS -> FileType.IMAGE
            ext in AUDIO_EXTS -> FileType.AUDIO
            ext in VIDEO_EXTS -> FileType.VIDEO
            else -> FileType.UNKNOWN
        }
    }

    /**
     * Tells DOCX and XLSX from other ZIPs by their part names, through the bounded in-memory ZIP
     * reader alone (AST-039): one central-directory parse, nothing extracted, no archive dispatch.
     */
    private fun inspectOoxmlEntries(source: ArchiveSource, fileName: String?): FileDetection? {
        val ext = extensionOf(fileName)
        val paths = when (val opened = BoundedZipReader.open(source, maxEntries = Int.MAX_VALUE)) {
            is ArchiveResult.Success -> opened.value.use { r -> r.entries.asSequence().map { it.path.lowercase() }.toSet() }
            is ArchiveResult.Failure -> null
        }
        return when {
            paths == null -> when (ext) {
                "docx" -> FileDetection(FileType.DOCX, detectedByMagic = true, mimeType = MIME_DOCX)
                "xlsx" -> FileDetection(FileType.XLSX, detectedByMagic = true, mimeType = MIME_XLSX)
                else -> null
            }
            "word/document.xml" in paths || paths.any { it.startsWith("word/") } ->
                FileDetection(FileType.DOCX, detectedByMagic = true, mimeType = MIME_DOCX)
            "xl/workbook.xml" in paths || paths.any { it.startsWith("xl/") } ->
                FileDetection(FileType.XLSX, detectedByMagic = true, mimeType = MIME_XLSX)
            else -> FileDetection(FileType.ARCHIVE, detectedByMagic = true, archiveFormat = ArchiveFormat.ZIP, mimeType = "application/zip")
        }
    }

    private fun classifyOle2(header: ByteArray, ext: String?): FileType {
        if (ext == "xls") return FileType.XLS
        if (ext == "doc") return FileType.DOC
        if (containsUtf16LeAscii(header, "Workbook") || containsUtf16LeAscii(header, "Book")) return FileType.XLS
        return FileType.DOC
    }

    private fun containsUtf16LeAscii(haystack: ByteArray, needle: String): Boolean {
        val pattern = ByteArray(needle.length * 2)
        for (i in needle.indices) {
            pattern[i * 2] = needle[i].code.toByte()
            pattern[i * 2 + 1] = 0
        }
        if (haystack.size < pattern.size) return false
        outer@ for (i in 0..(haystack.size - pattern.size)) {
            for (j in pattern.indices) {
                if (haystack[i + j] != pattern[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun detectImageMagic(header: ByteArray): String? {
        if (header.size >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()) {
            return "image/jpeg"
        }
        if (startsWith(header, MAGIC_PNG)) return "image/png"
        if (startsWith(header, MAGIC_GIF87) || startsWith(header, MAGIC_GIF89)) return "image/gif"
        if (header.size >= 12 &&
            header.copyOfRange(0, 4).contentEquals("RIFF".toByteArray(Charsets.US_ASCII)) &&
            header.copyOfRange(8, 12).contentEquals("WEBP".toByteArray(Charsets.US_ASCII))
        ) {
            return "image/webp"
        }
        if (startsWith(header, MAGIC_TIFF_LE) || startsWith(header, MAGIC_TIFF_BE)) return "image/tiff"
        if (startsWith(header, MAGIC_ICO)) return "image/x-icon"
        if (header.size >= 14 && header[0] == 0x42.toByte() && header[1] == 0x4D.toByte() &&
            header[6] == 0.toByte() && header[7] == 0.toByte() && header[8] == 0.toByte() && header[9] == 0.toByte()
        ) {
            return "image/bmp"
        }
        if (isIsoBmff(header)) {
            val brand = String(header, 8, 4, Charsets.US_ASCII)
            if (brand in IMAGE_BRANDS) return "image/$brand"
        }
        return null
    }

    private fun detectAudioOrVideoMagic(header: ByteArray, ext: String?): FileDetection? {
        if (header.size >= 12 && header.copyOfRange(0, 4).contentEquals("RIFF".toByteArray(Charsets.US_ASCII))) {
            val sub = String(header, 8, 4, Charsets.US_ASCII)
            if (sub == "WAVE") return FileDetection(FileType.AUDIO, detectedByMagic = true, mimeType = "audio/wav")
            if (sub == "AVI ") return FileDetection(FileType.VIDEO, detectedByMagic = true, mimeType = "video/x-msvideo")
        }
        if (header.size >= 12 && header.copyOfRange(0, 4).contentEquals("FORM".toByteArray(Charsets.US_ASCII))) {
            val sub = String(header, 8, 4, Charsets.US_ASCII)
            if (sub == "AIFF" || sub == "AIFC") return FileDetection(FileType.AUDIO, detectedByMagic = true, mimeType = "audio/aiff")
        }
        if (startsWith(header, MAGIC_FLAC)) return FileDetection(FileType.AUDIO, detectedByMagic = true, mimeType = "audio/flac")
        if (startsWith(header, MAGIC_OGG)) {
            val type = if (ext == "ogv") FileType.VIDEO else FileType.AUDIO
            return FileDetection(type, detectedByMagic = true, mimeType = if (type == FileType.VIDEO) "video/ogg" else "audio/ogg")
        }
        if (header.size >= 3 && header[0] == 0x49.toByte() && header[1] == 0x44.toByte() && header[2] == 0x33.toByte()) {
            return FileDetection(FileType.AUDIO, detectedByMagic = true, mimeType = "audio/mpeg")
        }
        if (header.size >= 2 && header[0] == 0xFF.toByte()) {
            val b1 = header[1].toInt() and 0xFF
            if (b1 == 0xFB || b1 == 0xF3 || b1 == 0xF2) {
                return FileDetection(FileType.AUDIO, detectedByMagic = true, mimeType = "audio/mpeg")
            }
            if ((b1 == 0xF1 || b1 == 0xF9) && (ext == "aac" || ext == null)) {
                return FileDetection(FileType.AUDIO, detectedByMagic = true, mimeType = "audio/aac")
            }
        }
        if (startsWith(header, MAGIC_EBML)) {
            val type = if (ext == "mka") FileType.AUDIO else FileType.VIDEO
            val mime = if (type == FileType.AUDIO) "audio/x-matroska" else if (ext == "webm") "video/webm" else "video/x-matroska"
            return FileDetection(type, detectedByMagic = true, mimeType = mime)
        }
        if (startsWith(header, MAGIC_FLV)) return FileDetection(FileType.VIDEO, detectedByMagic = true, mimeType = "video/x-flv")
        if (startsWith(header, MAGIC_ASF)) {
            val type = if (ext == "wma") FileType.AUDIO else FileType.VIDEO
            return FileDetection(type, detectedByMagic = true, mimeType = if (type == FileType.AUDIO) "audio/x-ms-wma" else "video/x-ms-wmv")
        }
        if (startsWith(header, MAGIC_MPEG_PS)) return FileDetection(FileType.VIDEO, detectedByMagic = true, mimeType = "video/mpeg")
        if (isIsoBmff(header)) {
            val brand = String(header, 8, 4, Charsets.US_ASCII)
            if (brand in AUDIO_BRANDS || ext == "m4a" || ext == "m4b") {
                return FileDetection(FileType.AUDIO, detectedByMagic = true, mimeType = "audio/mp4")
            }
            if (brand in VIDEO_BRANDS) {
                return FileDetection(FileType.VIDEO, detectedByMagic = true, mimeType = "video/mp4")
            }
        }
        if (ext in setOf("ts", "m2ts", "mts") && header.size >= 377 &&
            header[0] == 0x47.toByte() && header[188] == 0x47.toByte() && header[376] == 0x47.toByte()
        ) {
            return FileDetection(FileType.VIDEO, detectedByMagic = true, mimeType = "video/mp2t")
        }
        return null
    }

    private fun isZipMagic(header: ByteArray): Boolean {
        if (header.size < 4 || header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) return false
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        return (b2 == 0x03 && b3 == 0x04) || (b2 == 0x05 && b3 == 0x06) || (b2 == 0x07 && b3 == 0x08)
    }

    private fun isIsoBmff(header: ByteArray): Boolean =
        header.size >= 12 &&
            header[4] == 0x66.toByte() && header[5] == 0x74.toByte() &&
            header[6] == 0x79.toByte() && header[7] == 0x70.toByte()

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) {
            if (data[i] != prefix[i]) return false
        }
        return true
    }

    private fun extensionOf(fileName: String?): String? {
        if (fileName.isNullOrBlank()) return null
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.length - 1) return null
        return fileName.substring(dot + 1).lowercase()
    }

    private fun readUpTo(input: InputStream, target: ByteArray): Int {
        var total = 0
        while (total < target.size) {
            val n = input.read(target, total, target.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun mimeForArchive(format: ArchiveFormat): String = when (format) {
        ArchiveFormat.ZIP -> "application/zip"
        ArchiveFormat.RAR -> "application/vnd.rar"
        ArchiveFormat.SEVEN_Z -> "application/x-7z-compressed"
        ArchiveFormat.TAR -> "application/x-tar"
        ArchiveFormat.TAR_GZ, ArchiveFormat.GZIP -> "application/gzip"
        ArchiveFormat.TAR_BZ2, ArchiveFormat.BZIP2 -> "application/x-bzip2"
        ArchiveFormat.TAR_XZ, ArchiveFormat.XZ -> "application/x-xz"
    }

    private fun defaultMimeFor(type: FileType): String? = when (type) {
        FileType.PDF -> "application/pdf"
        FileType.TXT -> "text/plain"
        FileType.MD -> "text/markdown"
        FileType.CSV -> "text/csv"
        FileType.DOCX -> MIME_DOCX
        FileType.XLSX -> MIME_XLSX
        FileType.DOC -> "application/msword"
        FileType.XLS -> "application/vnd.ms-excel"
        FileType.IMAGE -> "image/*"
        FileType.AUDIO -> "audio/*"
        FileType.VIDEO -> "video/*"
        FileType.ARCHIVE -> "application/octet-stream"
        FileType.UNKNOWN -> null
    }

    private const val MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    private const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
}
