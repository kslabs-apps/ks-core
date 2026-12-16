package com.ks.utility.file.doc

import com.ks.utility.file.FileEngineError
import java.io.InputStream
import java.nio.charset.Charset

/** Safe read-only parser for plain text (`.txt`) documents. */
internal object PlainTextParser {
    fun parse(
        input: InputStream,
        title: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): DocumentResult<PlainTextDocument> {
        val bytes = try {
            readBoundedBytes(input.cancellable(options), options.maxBytes)
        } catch (e: SizeLimitException) {
            return DocumentResult.Failure(FileEngineError.SizeLimitExceeded(e.actualBytes, e.limitBytes))
        }
        return parseBytes(bytes, title, options)
    }

    fun parseBytes(
        bytes: ByteArray,
        title: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): DocumentResult<PlainTextDocument> {
        if (bytes.size.toLong() > options.maxBytes) {
            return DocumentResult.Failure(FileEngineError.SizeLimitExceeded(bytes.size.toLong(), options.maxBytes))
        }
        val (charset, offset) = detectBomCharset(bytes, options.charset)
        val raw = String(bytes, offset, bytes.size - offset, charset)
        val normalized = stripLeadingBom(raw).replace("\r\n", "\n").replace('\r', '\n')
        val lineCount = if (normalized.isEmpty()) 0 else normalized.count { it == '\n' } + 1
        return DocumentResult.Success(
            PlainTextDocument(
                title = title,
                text = normalized,
                lineCount = lineCount,
                byteCount = bytes.size.toLong(),
            ),
        )
    }
}

/**
 * Clean-room structured Markdown parser (`.md`) with zero network calls.
 * Parses headings, paragraphs, bullet/ordered lists, block quotes, fenced code blocks,
 * GFM pipe tables, thematic breaks, and inline spans/links safely.
 */
internal object MarkdownParser {
    private val ATX_HEADING = Regex("""^(#{1,6})(?:[ \t]+(.*?))?[ \t]*#*[ \t]*$""")
    private val SETEXT_H1 = Regex("""^=+[ \t]*$""")
    private val SETEXT_H2 = Regex("""^-+[ \t]*$""")
    private val THEMATIC_BREAK = Regex("""^[ \t]{0,3}(?:(\*[ \t]*){3,}|(-[ \t]*){3,}|(_[ \t]*){3,})$""")
    private val FENCE_START = Regex("""^[ \t]{0,3}(`{3,}|~{3,})(.*)$""")
    private val BULLET_ITEM = Regex("""^[ \t]{0,3}[-*+][ \t]+(.*)$""")
    private val ORDERED_ITEM = Regex("""^[ \t]{0,3}(\d{1,9})[.)][ \t]+(.*)$""")
    private val BLOCKQUOTE_LINE = Regex("""^[ \t]{0,3}> ?(.*)$""")
    private const val LINES_PER_CANCEL_CHECK = 256

    fun parse(
        input: InputStream,
        fallbackTitle: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): DocumentResult<MarkdownDocument> {
        val bytes = try {
            readBoundedBytes(input.cancellable(options), options.maxBytes)
        } catch (e: SizeLimitException) {
            return DocumentResult.Failure(FileEngineError.SizeLimitExceeded(e.actualBytes, e.limitBytes))
        }
        return parseBytes(bytes, fallbackTitle, options)
    }

    fun parseBytes(
        bytes: ByteArray,
        fallbackTitle: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): DocumentResult<MarkdownDocument> {
        if (bytes.size.toLong() > options.maxBytes) {
            return DocumentResult.Failure(FileEngineError.SizeLimitExceeded(bytes.size.toLong(), options.maxBytes))
        }
        val (charset, offset) = detectBomCharset(bytes, options.charset)
        val raw = stripLeadingBom(String(bytes, offset, bytes.size - offset, charset))
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        val lines = if (raw.isEmpty()) emptyList() else raw.split('\n')
        val blocks = parseBlocks(lines, options)
        val firstHeading = blocks.filterIsInstance<MarkdownBlock.Heading>().firstOrNull { it.level == 1 }?.text
        return DocumentResult.Success(
            MarkdownDocument(
                title = firstHeading ?: fallbackTitle,
                blocks = blocks,
                rawText = raw,
            ),
        )
    }

    private fun parseBlocks(lines: List<String>, options: DocumentReadOptions): List<MarkdownBlock> {
        val blocks = mutableListOf<MarkdownBlock>()
        var i = 0
        var checkedAt = 0
        while (i < lines.size) {
            if (i - checkedAt >= LINES_PER_CANCEL_CHECK || i == 0) {
                checkedAt = i
                options.throwIfCancelled()
            }
            val line = lines[i]
            if (line.isBlank()) {
                i++
                continue
            }

            // 1. Fenced code block (``` or ~~~)
            val fence = FENCE_START.matchEntire(line)
            if (fence != null) {
                val marker = fence.groupValues[1]
                val markerChar = marker[0]
                val markerLen = marker.length
                val info = fence.groupValues[2].trim().takeIf { it.isNotEmpty() }
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size) {
                    val candidate = lines[i].trim()
                    if (candidate.length >= markerLen && candidate.all { it == markerChar }) {
                        i++
                        break
                    }
                    codeLines += lines[i]
                    i++
                }
                blocks += MarkdownBlock.CodeFence(language = info, code = codeLines.joinToString("\n"))
                continue
            }

            // 2. ATX Heading (# ... ######)
            val atx = ATX_HEADING.matchEntire(line.trimStart())
            if (atx != null) {
                val level = atx.groupValues[1].length
                val rawContent = atx.groupValues[2].trim()
                val inlines = parseInlines(rawContent)
                blocks += MarkdownBlock.Heading(level, inlines, plainTextOf(inlines))
                i++
                continue
            }

            // 3. Block quote (>)
            if (BLOCKQUOTE_LINE.matches(line)) {
                val quoteLines = mutableListOf<String>()
                while (i < lines.size) {
                    val m = BLOCKQUOTE_LINE.matchEntire(lines[i]) ?: break
                    quoteLines += m.groupValues[1]
                    i++
                }
                blocks += MarkdownBlock.BlockQuote(parseBlocks(quoteLines, options))
                continue
            }

            // 4. Thematic break (---, ***, ___) — check before bullet list because "* * *" can look like list
            if (THEMATIC_BREAK.matches(line)) {
                blocks += MarkdownBlock.ThematicBreak
                i++
                continue
            }

            // 5. GFM Pipe Table (header row + delimiter row)
            if (i + 1 < lines.size && '|' in line) {
                val alignments = parseTableDelimiterRow(lines[i + 1])
                if (alignments != null) {
                    val headers = splitTableRow(line, alignments.size, options.maxColumns)
                    i += 2
                    val rows = mutableListOf<List<String>>()
                    while (i < lines.size && rows.size < options.maxRows) {
                        val rowLine = lines[i]
                        if (rowLine.isBlank() || '|' !in rowLine) break
                        if (isBlockBoundary(rowLine)) break
                        rows += splitTableRow(rowLine, headers.size, options.maxColumns)
                        i++
                    }
                    blocks += MarkdownBlock.Table(headers, alignments, rows)
                    continue
                }
            }

            // 6. Bullet list
            if (BULLET_ITEM.matches(line)) {
                val items = mutableListOf<ListItem>()
                while (i < lines.size) {
                    val m = BULLET_ITEM.matchEntire(lines[i]) ?: break
                    val text = collectListItemContinuation(m.groupValues[1], lines, i + 1).let { (content, nextIndex) ->
                        i = nextIndex
                        content
                    }
                    val inlines = parseInlines(text.trim())
                    items += ListItem(inlines, plainTextOf(inlines))
                }
                blocks += MarkdownBlock.BulletList(items)
                continue
            }

            // 7. Ordered list
            val orderedFirst = ORDERED_ITEM.matchEntire(line)
            if (orderedFirst != null) {
                val start = orderedFirst.groupValues[1].toIntOrNull() ?: 1
                val items = mutableListOf<ListItem>()
                while (i < lines.size) {
                    val m = ORDERED_ITEM.matchEntire(lines[i]) ?: break
                    val text = collectListItemContinuation(m.groupValues[2], lines, i + 1).let { (content, nextIndex) ->
                        i = nextIndex
                        content
                    }
                    val inlines = parseInlines(text.trim())
                    items += ListItem(inlines, plainTextOf(inlines))
                }
                blocks += MarkdownBlock.OrderedList(start, items)
                continue
            }

            // 8. Paragraph (or Setext heading if next line is === or ---)
            val paraLines = mutableListOf<String>()
            var setextLevel: Int? = null
            while (i < lines.size) {
                val cur = lines[i]
                if (cur.isBlank()) break
                if (paraLines.isNotEmpty()) {
                    if (SETEXT_H1.matches(cur)) {
                        setextLevel = 1
                        i++
                        break
                    }
                    if (SETEXT_H2.matches(cur)) {
                        setextLevel = 2
                        i++
                        break
                    }
                    if (isBlockBoundary(cur)) break
                }
                paraLines += cur.trim()
                i++
            }
            val joined = paraLines.joinToString(" ")
            val inlines = parseInlines(joined)
            if (setextLevel != null) {
                blocks += MarkdownBlock.Heading(setextLevel, inlines, plainTextOf(inlines))
            } else if (joined.isNotEmpty()) {
                blocks += MarkdownBlock.Paragraph(inlines, plainTextOf(inlines))
            }
        }
        return blocks
    }

    private fun collectListItemContinuation(
        firstLine: String,
        lines: List<String>,
        startIndex: Int,
    ): Pair<String, Int> {
        val sb = StringBuilder(firstLine)
        var idx = startIndex
        while (idx < lines.size) {
            val next = lines[idx]
            if (next.isBlank()) break
            if (isBlockBoundary(next)) break
            if (!next.startsWith("  ") && !next.startsWith("\t")) {
                // Lazy continuation line inside list item
                sb.append(' ').append(next.trim())
            } else {
                sb.append(' ').append(next.trim())
            }
            idx++
        }
        return sb.toString() to idx
    }

    private fun isBlockBoundary(line: String): Boolean =
        FENCE_START.matches(line) ||
            ATX_HEADING.matches(line.trimStart()) ||
            BLOCKQUOTE_LINE.matches(line) ||
            THEMATIC_BREAK.matches(line) ||
            BULLET_ITEM.matches(line) ||
            ORDERED_ITEM.matches(line)

    private fun parseTableDelimiterRow(line: String): List<TableAlignment>? {
        if ('|' !in line && '-' !in line) return null
        val cells = rawPipeCells(line)
        if (cells.isEmpty()) return null
        val alignments = mutableListOf<TableAlignment>()
        for (rawCell in cells) {
            val cell = rawCell.trim()
            if (cell.isEmpty()) return null
            val leftColon = cell.startsWith(':')
            val rightColon = cell.endsWith(':')
            val inner = cell.removePrefix(":").removeSuffix(":")
            if (inner.isEmpty() || !inner.all { it == '-' }) return null
            alignments += when {
                leftColon && rightColon -> TableAlignment.CENTER
                leftColon -> TableAlignment.LEFT
                rightColon -> TableAlignment.RIGHT
                else -> TableAlignment.NONE
            }
        }
        return alignments
    }

    private fun splitTableRow(line: String, targetCols: Int, maxColumns: Int): List<String> {
        val raw = rawPipeCells(line).take(maxColumns)
        val normalized = raw.map { it.trim().replace("\\|", "|") }.toMutableList()
        while (normalized.size < targetCols) normalized += ""
        return if (normalized.size > targetCols) normalized.subList(0, targetCols) else normalized
    }

    private fun rawPipeCells(line: String): List<String> {
        var trimmed = line.trim()
        if (trimmed.startsWith('|')) trimmed = trimmed.substring(1)
        if (trimmed.endsWith('|') && !trimmed.endsWith("\\|")) {
            trimmed = trimmed.substring(0, trimmed.length - 1)
        }
        val cells = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < trimmed.length) {
            val ch = trimmed[i]
            if (ch == '\\' && i + 1 < trimmed.length && trimmed[i + 1] == '|') {
                cur.append("\\|")
                i += 2
                continue
            }
            if (ch == '|') {
                cells += cur.toString()
                cur.setLength(0)
            } else {
                cur.append(ch)
            }
            i++
        }
        cells += cur.toString()
        return cells
    }

    internal fun parseInlines(input: String): List<TextSpan> {
        if (input.isEmpty()) return emptyList()
        val spans = mutableListOf<TextSpan>()
        val textBuf = StringBuilder()

        fun flushPlain() {
            if (textBuf.isNotEmpty()) {
                spans += TextSpan.Text(textBuf.toString())
                textBuf.setLength(0)
            }
        }

        var i = 0
        while (i < input.length) {
            val ch = input[i]
            // Escaped ASCII punctuation
            if (ch == '\\' && i + 1 < input.length && input[i + 1] in ESCAPABLE) {
                textBuf.append(input[i + 1])
                i += 2
                continue
            }
            // Inline code span (`...`)
            if (ch == '`') {
                var ticks = 0
                while (i + ticks < input.length && input[i + ticks] == '`') ticks++
                val closer = input.indexOf("`".repeat(ticks), i + ticks)
                if (closer >= 0) {
                    flushPlain()
                    val code = input.substring(i + ticks, closer).trim()
                    spans += TextSpan.Text(code, code = true)
                    i = closer + ticks
                    continue
                }
            }
            // Image ![alt](url) -> keep alt label cleanly with zero network request
            if (ch == '!' && i + 1 < input.length && input[i + 1] == '[') {
                val parsed = parseBracketLink(input, i + 1)
                if (parsed != null) {
                    flushPlain()
                    val label = parsed.label.ifBlank { parsed.destination }
                    spans += TextSpan.Link(label = label, destination = parsed.destination, isSafeScheme = isSafeLinkDestination(parsed.destination))
                    i = parsed.nextIndex
                    continue
                }
            }
            // Link [label](url)
            if (ch == '[') {
                val parsed = parseBracketLink(input, i)
                if (parsed != null) {
                    flushPlain()
                    spans += TextSpan.Link(label = parsed.label, destination = parsed.destination, isSafeScheme = isSafeLinkDestination(parsed.destination))
                    i = parsed.nextIndex
                    continue
                }
            }
            // Bold **...** or __...__
            if ((ch == '*' || ch == '_') && i + 1 < input.length && input[i + 1] == ch) {
                val delim = "$ch$ch"
                val closer = input.indexOf(delim, i + 2)
                if (closer > i + 2) {
                    flushPlain()
                    spans += TextSpan.Text(input.substring(i + 2, closer), bold = true)
                    i = closer + 2
                    continue
                }
            }
            // Strikethrough ~~...~~
            if (ch == '~' && i + 1 < input.length && input[i + 1] == '~') {
                val closer = input.indexOf("~~", i + 2)
                if (closer > i + 2) {
                    flushPlain()
                    spans += TextSpan.Text(input.substring(i + 2, closer), strikethrough = true)
                    i = closer + 2
                    continue
                }
            }
            // Italic *...* or _..._
            if (ch == '*' || ch == '_') {
                val closer = input.indexOf(ch, i + 1)
                if (closer > i + 1) {
                    flushPlain()
                    spans += TextSpan.Text(input.substring(i + 1, closer), italic = true)
                    i = closer + 1
                    continue
                }
            }
            textBuf.append(ch)
            i++
        }
        flushPlain()
        return spans
    }

    private data class ParsedLink(val label: String, val destination: String, val nextIndex: Int)

    private fun parseBracketLink(input: String, openBracket: Int): ParsedLink? {
        val closeBracket = findMatchingBracket(input, openBracket) ?: return null
        if (closeBracket + 1 >= input.length || input[closeBracket + 1] != '(') return null
        var pos = closeBracket + 2
        while (pos < input.length && input[pos].isWhitespace()) pos++
        var depth = 1
        val destStart = pos
        while (pos < input.length && depth > 0) {
            when (input[pos]) {
                '\\' -> if (pos + 1 < input.length) pos++
                '(' -> depth++
                ')' -> depth--
            }
            if (depth > 0) pos++
        }
        if (depth != 0) return null
        var rawDest = input.substring(destStart, pos).trim()
        // Strip optional title after whitespace (e.g., https://example.com "Title")
        if (rawDest.startsWith("<") && '>' in rawDest) {
            rawDest = rawDest.substring(1, rawDest.indexOf('>')).trim()
        } else {
            val spaceIdx = rawDest.indexOfFirst { it.isWhitespace() }
            if (spaceIdx > 0) rawDest = rawDest.substring(0, spaceIdx)
        }
        val label = input.substring(openBracket + 1, closeBracket)
        return ParsedLink(label, rawDest, pos + 1)
    }

    private fun findMatchingBracket(input: String, start: Int): Int? {
        var depth = 0
        var i = start
        while (i < input.length) {
            when (input[i]) {
                '\\' -> if (i + 1 < input.length) i++
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return null
    }

    internal fun plainTextOf(spans: List<TextSpan>): String = buildString {
        for (span in spans) {
            when (span) {
                is TextSpan.Text -> append(span.text)
                is TextSpan.Link -> append(span.label)
            }
        }
    }

    private val ESCAPABLE = setOf('\\', '`', '*', '_', '{', '}', '[', ']', '(', ')', '#', '+', '-', '.', '!', '|', '~')
}

internal fun detectBomCharset(bytes: ByteArray, defaultCharset: Charset): Pair<Charset, Int> {
    if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
        return Charsets.UTF_8 to 3
    }
    if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
        return Charsets.UTF_16LE to 2
    }
    if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
        return Charsets.UTF_16BE to 2
    }
    return defaultCharset to 0
}
