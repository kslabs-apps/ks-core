package com.ks.utility.file.doc

import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileType
import java.nio.charset.Charset

/**
 * Safety limits and decoding options for document parsers.
 *
 * @property isCancelled asked while a document is read: before it starts, on every bulk read of its
 *   bytes, between OOXML parts and worksheets, and every few hundred Markdown lines. Once it returns
 *   true the read stops and returns [FileEngineError.Cancelled]. It must be cheap and thread-safe
 *   (for example an `AtomicBoolean` or `Thread.currentThread().isInterrupted`). `null`: the read
 *   cannot be cancelled (AST-049).
 */
data class DocumentReadOptions(
    val maxBytes: Long = DEFAULT_MAX_BYTES,
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val maxCompressionRatio: Double = DEFAULT_MAX_COMPRESSION_RATIO,
    val maxRows: Int = DEFAULT_MAX_ROWS,
    val maxColumns: Int = DEFAULT_MAX_COLUMNS,
    val maxCellChars: Int = DEFAULT_MAX_CELL_CHARS,
    val charset: Charset = Charsets.UTF_8,
    val isCancelled: (() -> Boolean)? = null,
) {
    /** The constructors of v0.30.0 and earlier (with its default-arguments bridge), kept for code compiled against them. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        maxBytes: Long = DEFAULT_MAX_BYTES,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        maxCompressionRatio: Double = DEFAULT_MAX_COMPRESSION_RATIO,
        maxRows: Int = DEFAULT_MAX_ROWS,
        maxColumns: Int = DEFAULT_MAX_COLUMNS,
        maxCellChars: Int = DEFAULT_MAX_CELL_CHARS,
        charset: Charset = Charsets.UTF_8,
    ) : this(maxBytes, maxEntries, maxCompressionRatio, maxRows, maxColumns, maxCellChars, charset, null)

    init {
        require(maxBytes > 0L) { "maxBytes must be positive" }
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxCompressionRatio >= 1.0) { "maxCompressionRatio must be >= 1.0" }
        require(maxRows > 0) { "maxRows must be positive" }
        require(maxColumns > 0) { "maxColumns must be positive" }
        require(maxCellChars > 0) { "maxCellChars must be positive" }
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 200L * 1024 * 1024
        const val DEFAULT_MAX_ENTRIES: Int = 10_000
        const val DEFAULT_MAX_COMPRESSION_RATIO: Double = 500.0
        const val DEFAULT_MAX_ROWS: Int = 200_000
        const val DEFAULT_MAX_COLUMNS: Int = 1_024
        const val DEFAULT_MAX_CELL_CHARS: Int = 1_000_000
    }
}

/** Result returned by safe read-only document readers. */
sealed interface DocumentResult<out T : ParsedDocument> {
    data class Success<T : ParsedDocument>(val document: T) : DocumentResult<T>

    /** Legacy OLE2 binary Office formats (`.doc`, `.xls`) that are detected cleanly without crashing. */
    data class UnsupportedLegacyFormat(
        val type: FileType,
        val extension: String? = null,
    ) : DocumentResult<Nothing>

    data class Failure(val error: FileEngineError) : DocumentResult<Nothing>
}

/** Base type for parsed read-only document models. */
sealed interface ParsedDocument {
    val type: FileType
    val title: String?
}

/** Plain text document (`TXT`). */
data class PlainTextDocument(
    override val title: String? = null,
    val text: String,
    val lineCount: Int,
    val byteCount: Long,
) : ParsedDocument {
    override val type: FileType get() = FileType.TXT
}

/** Inline span inside Markdown or DOCX text blocks. */
sealed interface TextSpan {
    data class Text(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val code: Boolean = false,
        val strikethrough: Boolean = false,
    ) : TextSpan

    data class Link(
        val label: String,
        val destination: String,
        val isSafeScheme: Boolean,
    ) : TextSpan
}

/** Column alignment inside a Markdown GFM table. */
enum class TableAlignment {
    LEFT,
    CENTER,
    RIGHT,
    NONE,
}

/** Single item in a Markdown list. */
data class ListItem(
    val inlines: List<TextSpan>,
    val text: String,
)

/** Structured Markdown AST block. */
sealed interface MarkdownBlock {
    data class Heading(
        val level: Int,
        val inlines: List<TextSpan>,
        val text: String,
    ) : MarkdownBlock

    data class Paragraph(
        val inlines: List<TextSpan>,
        val text: String,
    ) : MarkdownBlock

    data class BulletList(val items: List<ListItem>) : MarkdownBlock

    data class OrderedList(
        val start: Int,
        val items: List<ListItem>,
    ) : MarkdownBlock

    data class BlockQuote(val blocks: List<MarkdownBlock>) : MarkdownBlock

    data class CodeFence(
        val language: String?,
        val code: String,
    ) : MarkdownBlock

    data class Table(
        val headers: List<String>,
        val alignments: List<TableAlignment>,
        val rows: List<List<String>>,
    ) : MarkdownBlock

    data object ThematicBreak : MarkdownBlock
}

/** Structured Markdown document (`MD`). */
data class MarkdownDocument(
    override val title: String? = null,
    val blocks: List<MarkdownBlock>,
    val rawText: String,
) : ParsedDocument {
    override val type: FileType get() = FileType.MD
}

/** Single sheet/table tab inside a [TableDocument] (`CSV` or `XLSX`). */
data class SheetTable(
    val name: String,
    val headers: List<String>,
    val rows: List<List<String>>,
    val truncated: Boolean = false,
)

/** Tabular document (`CSV` with one sheet, or `XLSX` with one sheet per tab). */
data class TableDocument(
    override val type: FileType,
    override val title: String? = null,
    val sheets: List<SheetTable>,
) : ParsedDocument {
    val primarySheet: SheetTable? get() = sheets.firstOrNull()
}

/** Metadata of an embedded image found inside an OOXML package (never executed or auto-loaded). */
data class EmbeddedImageMeta(
    val path: String,
    val contentType: String?,
    val sizeBytes: Long,
)

/** Structured block inside a [RichDocument] (`DOCX`). */
sealed interface DocumentBlock {
    data class Heading(
        val level: Int,
        val runs: List<TextSpan>,
        val text: String,
    ) : DocumentBlock

    data class Paragraph(
        val runs: List<TextSpan>,
        val text: String,
    ) : DocumentBlock

    data class BulletList(val items: List<List<TextSpan>>) : DocumentBlock

    data class OrderedList(val items: List<List<TextSpan>>) : DocumentBlock

    data class Table(val rows: List<List<String>>) : DocumentBlock

    data class ImageRef(
        val relationshipId: String,
        val targetPath: String?,
        val altText: String?,
    ) : DocumentBlock
}

/** Structured rich document (`DOCX`). */
data class RichDocument(
    override val type: FileType,
    override val title: String? = null,
    val blocks: List<DocumentBlock>,
    val embeddedImages: List<EmbeddedImageMeta> = emptyList(),
    val hasIgnoredMacros: Boolean = false,
) : ParsedDocument
