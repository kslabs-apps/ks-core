package com.ks.utility.file.doc

import com.ks.utility.archive.ArchiveSource
import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileResult
import com.ks.utility.file.FileType
import com.ks.utility.file.FileTypeDetector
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/** Safe read-only entry point for document parsing (`TXT`, `MD`, `CSV`, `DOCX`, `XLSX`) and text search extraction. */
object DocumentReader {
    /** Reads and parses [path] safely according to magic-byte + extension detection. */
    fun read(path: Path, options: DocumentReadOptions = DocumentReadOptions()): DocumentResult<ParsedDocument> =
        cancellableRead(options) { readPath(path, options) }

    private fun readPath(path: Path, options: DocumentReadOptions): DocumentResult<ParsedDocument> {
        if (!Files.exists(path)) {
            return DocumentResult.Failure(FileEngineError.IoError("Document not found", path))
        }
        if (!Files.isRegularFile(path)) {
            return DocumentResult.Failure(FileEngineError.IoError("Document path is not a regular file", path))
        }
        val size = try {
            Files.size(path)
        } catch (e: IOException) {
            return DocumentResult.Failure(FileEngineError.IoError(e.message ?: "Unable to stat document", path))
        }
        val detection = FileTypeDetector.detect(path)
        val fileName = path.fileName?.toString()
        val ext = fileName?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() && '.' in fileName }?.lowercase()

        return when (detection.type) {
            FileType.DOC, FileType.XLS -> DocumentResult.UnsupportedLegacyFormat(detection.type, ext)
            FileType.TXT -> {
                if (size > options.maxBytes) return DocumentResult.Failure(FileEngineError.SizeLimitExceeded(size, options.maxBytes))
                try {
                    Files.newInputStream(path).use { PlainTextParser.parse(it, title = fileName, options = options) }
                } catch (e: IOException) {
                    DocumentResult.Failure(FileEngineError.IoError(e.message ?: "Failed reading TXT", path))
                }
            }
            FileType.MD -> {
                if (size > options.maxBytes) return DocumentResult.Failure(FileEngineError.SizeLimitExceeded(size, options.maxBytes))
                try {
                    Files.newInputStream(path).use { MarkdownParser.parse(it, fallbackTitle = fileName, options = options) }
                } catch (e: IOException) {
                    DocumentResult.Failure(FileEngineError.IoError(e.message ?: "Failed reading MD", path))
                }
            }
            FileType.CSV -> {
                if (size > options.maxBytes) return DocumentResult.Failure(FileEngineError.SizeLimitExceeded(size, options.maxBytes))
                try {
                    val sheetName = fileName?.substringBeforeLast('.')?.ifBlank { "CSV" } ?: "CSV"
                    Files.newInputStream(path).use { CsvParser.parse(it, sheetName = sheetName, options = options) }
                } catch (e: IOException) {
                    DocumentResult.Failure(FileEngineError.IoError(e.message ?: "Failed reading CSV", path))
                }
            }
            FileType.DOCX -> DocxParser.parse(ArchiveSource.File(path), options)
            FileType.XLSX -> XlsxParser.parse(ArchiveSource.File(path), options)
            else -> DocumentResult.Failure(
                FileEngineError.UnsupportedFormat(detection.type, "Document parsing is not supported for ${detection.type}"),
            )
        }
    }

    /** Reads and parses in-memory [bytes] with optional [fileName] hint. */
    fun read(
        bytes: ByteArray,
        fileName: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): DocumentResult<ParsedDocument> = cancellableRead(options) { readBytes(bytes, fileName, options) }

    private fun readBytes(bytes: ByteArray, fileName: String?, options: DocumentReadOptions): DocumentResult<ParsedDocument> {
        val detection = FileTypeDetector.detect(bytes, fileName)
        val ext = fileName?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() && '.' in fileName }?.lowercase()
        return when (detection.type) {
            FileType.DOC, FileType.XLS -> DocumentResult.UnsupportedLegacyFormat(detection.type, ext)
            FileType.TXT -> PlainTextParser.parseBytes(bytes, title = fileName, options = options)
            FileType.MD -> MarkdownParser.parseBytes(bytes, fallbackTitle = fileName, options = options)
            FileType.CSV -> {
                val sheetName = fileName?.substringBeforeLast('.')?.ifBlank { "CSV" } ?: "CSV"
                CsvParser.parse(ByteArrayInputStream(bytes), sheetName = sheetName, options = options)
            }
            FileType.DOCX -> DocxParser.parse(ArchiveSource.Bytes(bytes, fileName ?: "document.docx"), options)
            FileType.XLSX -> XlsxParser.parse(ArchiveSource.Bytes(bytes, fileName ?: "workbook.xlsx"), options)
            else -> DocumentResult.Failure(
                FileEngineError.UnsupportedFormat(detection.type, "Document parsing is not supported for ${detection.type}"),
            )
        }
    }

    /** Reads a stream for streamable text formats (`TXT`, `MD`, `CSV`) up to [options.maxBytes]. */
    fun readStream(
        input: InputStream,
        type: FileType,
        title: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): DocumentResult<ParsedDocument> = cancellableRead(options) { readStreamOf(input, type, title, options) }

    private fun readStreamOf(
        input: InputStream,
        type: FileType,
        title: String?,
        options: DocumentReadOptions,
    ): DocumentResult<ParsedDocument> = when (type) {
        FileType.DOC, FileType.XLS -> DocumentResult.UnsupportedLegacyFormat(type, type.name.lowercase())
        FileType.TXT -> PlainTextParser.parse(input, title = title, options = options)
        FileType.MD -> MarkdownParser.parse(input, fallbackTitle = title, options = options)
        FileType.CSV -> CsvParser.parse(input, sheetName = title ?: "CSV", options = options)
        FileType.DOCX, FileType.XLSX -> {
            val bounded = try {
                readBoundedBytes(input.cancellable(options), options.maxBytes)
            } catch (e: SizeLimitException) {
                return DocumentResult.Failure(FileEngineError.SizeLimitExceeded(e.actualBytes, e.limitBytes))
            } catch (e: IOException) {
                return DocumentResult.Failure(FileEngineError.IoError(e.message ?: "Failed reading stream"))
            }
            if (type == FileType.DOCX) {
                DocxParser.parse(ArchiveSource.Bytes(bounded, title ?: "document.docx"), options)
            } else {
                XlsxParser.parse(ArchiveSource.Bytes(bounded, title ?: "workbook.xlsx"), options)
            }
        }
        else -> DocumentResult.Failure(FileEngineError.UnsupportedFormat(type, "Document parsing is not supported for $type"))
    }

    /** Extracts searchable plain text from [path] across `TXT`, `MD`, `CSV`, `DOCX`, and `XLSX`. */
    fun extractSearchableText(
        path: Path,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): FileResult<String> = when (val result = read(path, options)) {
        is DocumentResult.Success -> FileResult.Success(extractSearchableText(result.document))
        is DocumentResult.UnsupportedLegacyFormat -> FileResult.Failure(
            FileEngineError.UnsupportedFormat(result.type, "Legacy ${result.type} format is not searchable"),
        )
        is DocumentResult.Failure -> FileResult.Failure(result.error)
    }

    /** Extracts searchable plain text from in-memory [bytes] across `TXT`, `MD`, `CSV`, `DOCX`, and `XLSX`. */
    fun extractSearchableText(
        bytes: ByteArray,
        fileName: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): FileResult<String> = when (val result = read(bytes, fileName, options)) {
        is DocumentResult.Success -> FileResult.Success(extractSearchableText(result.document))
        is DocumentResult.UnsupportedLegacyFormat -> FileResult.Failure(
            FileEngineError.UnsupportedFormat(result.type, "Legacy ${result.type} format is not searchable"),
        )
        is DocumentResult.Failure -> FileResult.Failure(result.error)
    }

    /** Flattens an already-parsed [document] into searchable plain text. */
    fun extractSearchableText(document: ParsedDocument): String = when (document) {
        is PlainTextDocument -> document.text
        is MarkdownDocument -> buildString {
            for (block in document.blocks) {
                appendMarkdownBlockText(block, this)
            }
        }.trim()
        is TableDocument -> buildString {
            document.sheets.forEachIndexed { idx, sheet ->
                if (idx > 0) append('\n')
                if (document.type == FileType.XLSX && sheet.name.isNotBlank()) {
                    append(sheet.name).append('\n')
                }
                if (sheet.headers.isNotEmpty()) {
                    append(sheet.headers.joinToString("\t")).append('\n')
                }
                for (row in sheet.rows) {
                    append(row.joinToString("\t")).append('\n')
                }
            }
        }.trim()
        is RichDocument -> buildString {
            if (!document.title.isNullOrBlank()) {
                append(document.title).append('\n')
            }
            for (block in document.blocks) {
                when (block) {
                    is DocumentBlock.Heading -> append(block.text).append('\n')
                    is DocumentBlock.Paragraph -> append(block.text).append('\n')
                    is DocumentBlock.BulletList -> block.items.forEach { append(MarkdownParser.plainTextOf(it)).append('\n') }
                    is DocumentBlock.OrderedList -> block.items.forEach { append(MarkdownParser.plainTextOf(it)).append('\n') }
                    is DocumentBlock.Table -> block.rows.forEach { append(it.joinToString("\t")).append('\n') }
                    is DocumentBlock.ImageRef -> block.altText?.takeIf { it.isNotBlank() }?.let { append(it).append('\n') }
                }
            }
        }.trim()
    }

    private fun appendMarkdownBlockText(block: MarkdownBlock, out: StringBuilder) {
        when (block) {
            is MarkdownBlock.Heading -> out.append(block.text).append('\n')
            is MarkdownBlock.Paragraph -> out.append(block.text).append('\n')
            is MarkdownBlock.BulletList -> block.items.forEach { out.append(it.text).append('\n') }
            is MarkdownBlock.OrderedList -> block.items.forEach { out.append(it.text).append('\n') }
            is MarkdownBlock.BlockQuote -> block.blocks.forEach { appendMarkdownBlockText(it, out) }
            is MarkdownBlock.CodeFence -> out.append(block.code).append('\n')
            is MarkdownBlock.Table -> {
                if (block.headers.isNotEmpty()) out.append(block.headers.joinToString("\t")).append('\n')
                block.rows.forEach { out.append(it.joinToString("\t")).append('\n') }
            }
            MarkdownBlock.ThematicBreak -> Unit
        }
    }
}
