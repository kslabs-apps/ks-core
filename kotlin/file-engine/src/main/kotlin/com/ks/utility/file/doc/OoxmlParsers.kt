package com.ks.utility.file.doc

import com.ks.utility.archive.AbsolutePathPolicy
import com.ks.utility.archive.ArchiveDetector
import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.BoundedZipReader
import com.ks.utility.archive.CancellationToken
import com.ks.utility.archive.RatioWarningHandler
import com.ks.utility.archive.SecurityOptions
import com.ks.utility.archive.SymlinkPolicy
import com.ks.utility.archive.UnsafePathPolicy
import com.ks.utility.archive.ZipReadOptions
import com.ks.utility.file.FileEngineError
import com.ks.utility.file.FileType
import org.xml.sax.Attributes

internal data class SafeOoxmlPackage(
    val entries: Map<String, ByteArray>,
    val embeddedImages: List<EmbeddedImageMeta>,
    val hasIgnoredMacros: Boolean,
) {
    fun xml(path: String): ByteArray? {
        val norm = normalizeEntryPath(path) ?: return null
        return entries[norm]
    }
}

/** Test seam: told of each package part once its bytes are in memory (cancellation and exception tests). */
internal fun interface OoxmlPartObserver {
    fun onPartRead(normalizedPath: String)
}

/**
 * Opens an OOXML package (DOCX/XLSX) and reads the parts a parser needs straight into memory
 * through [BoundedZipReader]: no temporary file or directory, so decrypted documents never touch
 * disk (KU-053, AST-046). The central directory is parsed once and checked (entry count,
 * symlinks, unsafe paths, encryption, declared sizes) before any part is read; the read itself
 * bounds actual bytes, ratio, paths and cancellation and verifies each part's CRC.
 */
internal object OoxmlZipHelper {
    private val DRIVE_PREFIX = Regex("""^[A-Za-z]:""")

    fun load(
        source: ArchiveSource,
        format: FileType,
        options: DocumentReadOptions,
        neededPredicate: (String) -> Boolean,
        imagePrefix: String,
        cancellationToken: CancellationToken? = null,
        observer: OoxmlPartObserver? = null,
    ): Result<SafeOoxmlPackage> {
        val detected = ArchiveDetector.detect(source)
        if (detected == null || detected.format != ArchiveFormat.ZIP) {
            return Result.failure(FileEngineException(FileEngineError.MalformedDocument("Not a valid OOXML ZIP container", format)))
        }

        val reader = when (val res = BoundedZipReader.open(source, maxEntries = options.maxEntries, cancellationToken = cancellationToken)) {
            is ArchiveResult.Success -> res.value
            is ArchiveResult.Failure -> return Result.failure(FileEngineException(mapArchiveError(res.error, format, options.maxBytes)))
        }
        return try {
            reader.use { readPackage(it, format, options, neededPredicate, imagePrefix, cancellationToken, observer) }
        } catch (_: DocumentCancelledException) {
            Result.failure(FileEngineException(FileEngineError.Cancelled))
        } catch (e: Exception) {
            Result.failure(FileEngineException(FileEngineError.IoError(e.message ?: "Failed reading OOXML package")))
        }
    }

    private fun readPackage(
        reader: BoundedZipReader,
        format: FileType,
        options: DocumentReadOptions,
        neededPredicate: (String) -> Boolean,
        imagePrefix: String,
        cancellationToken: CancellationToken?,
        observer: OoxmlPartObserver?,
    ): Result<SafeOoxmlPackage> {
        val listing = reader.entries
        if (listing.size > options.maxEntries) {
            return Result.failure(
                FileEngineException(
                    FileEngineError.ZipBomb(
                        detail = "OOXML archive entry count ${listing.size} exceeds limit ${options.maxEntries}",
                        limitBytes = options.maxBytes,
                    ),
                ),
            )
        }

        var declaredTotal = 0L
        var hasMacros = false
        val images = mutableListOf<EmbeddedImageMeta>()

        for (entry in listing) {
            if (entry.isSymlink || entry.isSpecialEntry) {
                return Result.failure(
                    FileEngineException(
                        FileEngineError.SecurityViolation("OOXML package contains disallowed symlink/special entry", entry.path),
                    ),
                )
            }
            if (!isSafePackageEntryPath(entry.path)) {
                return Result.failure(
                    FileEngineException(
                        FileEngineError.SecurityViolation("OOXML package contains unsafe path traversal or NUL entry", entry.path),
                    ),
                )
            }
            if (entry.isEncrypted) {
                return Result.failure(
                    FileEngineException(
                        FileEngineError.MalformedDocument("Encrypted OOXML documents are not supported", format),
                    ),
                )
            }
            if (entry.uncompressedSize > options.maxBytes || declaredTotal > options.maxBytes - entry.uncompressedSize.coerceAtLeast(0L)) {
                return Result.failure(
                    FileEngineException(
                        FileEngineError.ZipBomb(
                            detail = "Declared OOXML uncompressed size exceeds ${options.maxBytes} byte limit",
                            entryPath = entry.path,
                            limitBytes = options.maxBytes,
                        ),
                    ),
                )
            }
            if (!entry.isDirectory) {
                declaredTotal += entry.uncompressedSize.coerceAtLeast(0L)
            }
            val lower = entry.path.lowercase()
            if (lower.endsWith("vbaproject.bin") || lower.endsWith("vbadata.xml")) {
                hasMacros = true
            }
            if (!entry.isDirectory && lower.startsWith(imagePrefix)) {
                images += EmbeddedImageMeta(
                    path = entry.path,
                    contentType = guessImageContentType(lower),
                    sizeBytes = entry.uncompressedSize.coerceAtLeast(0L),
                )
            }
        }

        val security = SecurityOptions(
            maxTotalBytes = options.maxBytes,
            maxEntryBytes = minOf(options.maxBytes, BoundedZipReader.MAX_ARRAY_BYTES),
            maxEntries = options.maxEntries,
            maxCompressionRatio = options.maxCompressionRatio,
            minBytesForRatioWarning = minOf(options.maxBytes, 10L * 1024 * 1024),
            absolutePathPolicy = AbsolutePathPolicy.REJECT,
            unsafePathPolicy = UnsafePathPolicy.FAIL,
            symlinkPolicy = SymlinkPolicy.FAIL,
            sanitizeForWindows = false,
            ratioWarningHandler = RatioWarningHandler { _, _, _, _ -> false },
        )
        val parts = LinkedHashMap<String, ByteArray>()
        var duplicate: String? = null
        val read = reader.read(
            options = ZipReadOptions(security = security, cancellationToken = cancellationToken),
            select = { entry -> !entry.isDirectory && neededPredicate(entry.path.lowercase()) },
        ) { entry, input ->
            options.throwIfCancelled()
            val bytes = input.cancellable(options).readBytes()
            val key = normalizeEntryPath(entry.path)
            if (key != null) {
                if (parts.put(key, bytes) != null && duplicate == null) duplicate = key
                observer?.onPartRead(key)
            }
        }
        if (read is ArchiveResult.Failure) {
            return Result.failure(FileEngineException(mapArchiveError(read.error, format, options.maxBytes)))
        }
        duplicate?.let {
            return Result.failure(FileEngineException(FileEngineError.MalformedDocument("Duplicate OOXML part name: $it", format)))
        }
        return Result.success(SafeOoxmlPackage(parts, images, hasMacros))
    }

    fun isSafePackageEntryPath(raw: String): Boolean {
        if (raw.isEmpty() || '\u0000' in raw) return false
        if (raw.startsWith('/') || raw.startsWith('\\')) return false
        if (raw.startsWith("\\\\") || raw.startsWith("//")) return false
        if (DRIVE_PREFIX.containsMatchIn(raw)) return false
        val parts = raw.split('/', '\\')
        return parts.none { it == ".." || it.trimEnd(' ', '.') == ".." }
    }

    private fun guessImageContentType(lowerPath: String): String? = when {
        lowerPath.endsWith(".png") -> "image/png"
        lowerPath.endsWith(".jpg") || lowerPath.endsWith(".jpeg") -> "image/jpeg"
        lowerPath.endsWith(".gif") -> "image/gif"
        lowerPath.endsWith(".webp") -> "image/webp"
        lowerPath.endsWith(".svg") -> "image/svg+xml"
        lowerPath.endsWith(".bmp") -> "image/bmp"
        else -> null
    }

    private fun mapArchiveError(error: ArchiveError, format: FileType, limitBytes: Long): FileEngineError = when (error) {
        is ArchiveError.QuotaExceeded -> FileEngineError.ZipBomb(
            detail = "Decompressed OOXML size ${error.bytesWritten} exceeds limit ${error.limitBytes}",
            entryPath = error.entryPath,
            limitBytes = error.limitBytes,
        )
        is ArchiveError.SuspiciousCompressionRatio -> FileEngineError.ZipBomb(
            detail = "Suspicious OOXML compression ratio ${"%.1f".format(error.ratio)}:1",
            entryPath = error.entryPath,
            limitBytes = limitBytes,
        )
        is ArchiveError.EntryLimitExceeded -> FileEngineError.ZipBomb(
            detail = "OOXML entry count ${error.entryCount} exceeds limit ${error.limit}",
            limitBytes = limitBytes,
        )
        is ArchiveError.SecurityViolation -> FileEngineError.SecurityViolation(
            detail = "OOXML security violation: ${error.reason}",
            entryPath = error.entryPath,
        )
        is ArchiveError.CorruptArchive -> FileEngineError.MalformedDocument(error.detail, format)
        is ArchiveError.UnsupportedFormat -> FileEngineError.MalformedDocument(error.hint ?: "Invalid OOXML ZIP", format)
        is ArchiveError.UnsupportedFeature -> FileEngineError.MalformedDocument(error.feature, format)
        is ArchiveError.IoError -> FileEngineError.IoError(error.message, error.path)
        ArchiveError.Cancelled -> FileEngineError.Cancelled
        else -> FileEngineError.ArchiveFailure(error)
    }
}

internal class FileEngineException(val error: FileEngineError) : RuntimeException(error.toString())

/** Clean-room, hardened SAX OOXML `.docx` parser. */
internal object DocxParser {
    private data class Relationship(val target: String, val isExternal: Boolean)

    private val ORDERED_NUM_FORMATS = setOf(
        "decimal", "lowerLetter", "upperLetter", "lowerRoman", "upperRoman",
        "decimalZero", "ordinal", "cardinalText", "ordinalText",
    )

    fun parse(
        source: ArchiveSource,
        options: DocumentReadOptions,
        cancellationToken: CancellationToken? = null,
        observer: OoxmlPartObserver? = null,
    ): DocumentResult<RichDocument> {
        val pkg = OoxmlZipHelper.load(
            source = source,
            format = FileType.DOCX,
            options = options,
            cancellationToken = cancellationToken,
            observer = observer,
            neededPredicate = { p ->
                p == "[content_types].xml" ||
                    p == "_rels/.rels" ||
                    p == "docprops/core.xml" ||
                    (p.startsWith("word/") && (p.endsWith(".xml") || p.endsWith(".rels")))
            },
            imagePrefix = "word/media/",
        ).getOrElse { ex ->
            val err = (ex as? FileEngineException)?.error ?: FileEngineError.MalformedDocument(ex.message ?: "DOCX open failed", FileType.DOCX)
            return DocumentResult.Failure(err)
        }

        return try {
            val rootRels = pkg.xml("_rels/.rels")?.let(::parseRelationships).orEmpty()
            val documentPath = resolvePackageTarget("", rootRels.values.firstOrNull { it.typeSuffix == "officeDocument" }?.target)
                ?: "word/document.xml"
            val docXml = pkg.xml(documentPath)
                ?: return DocumentResult.Failure(FileEngineError.MalformedDocument("Missing $documentPath in DOCX package", FileType.DOCX))

            val title = pkg.xml("docprops/core.xml")?.let(::parseCoreTitle)
            val styles = pkg.xml("word/styles.xml")?.let(::parseStyles).orEmpty()
            val orderedNumIds = pkg.xml("word/numbering.xml")?.let(::parseOrderedNumIds).orEmpty()
            val docRelsPath = relsPathFor(documentPath)
            val docRels = pkg.xml(docRelsPath)?.let(::parseRelationships).orEmpty()
            val docParentDir = documentPath.substringBeforeLast('/', "")

            options.throwIfCancelled()
            val blocks = parseDocumentXml(docXml, styles, orderedNumIds, docRels, docParentDir, options)
            DocumentResult.Success(
                RichDocument(
                    type = FileType.DOCX,
                    title = title,
                    blocks = blocks,
                    embeddedImages = pkg.embeddedImages,
                    hasIgnoredMacros = pkg.hasIgnoredMacros,
                ),
            )
        } catch (_: DocumentCancelledException) {
            DocumentResult.Failure(FileEngineError.Cancelled)
        } catch (e: XxeSecurityException) {
            DocumentResult.Failure(FileEngineError.XxeAttempt(e.message ?: "XXE attempt blocked in DOCX"))
        } catch (e: MalformedXmlException) {
            DocumentResult.Failure(FileEngineError.MalformedDocument(e.message ?: "Malformed XML in DOCX", FileType.DOCX))
        } catch (e: Exception) {
            DocumentResult.Failure(FileEngineError.MalformedDocument(e.message ?: "Failed to parse DOCX", FileType.DOCX))
        }
    }

    private data class RawParagraph(
        val styleId: String?,
        val outlineLevel: Int?,
        val numId: String?,
        val spans: List<TextSpan>,
        val images: List<DocumentBlock.ImageRef>,
    )

    private fun parseDocumentXml(
        xmlBytes: ByteArray,
        styles: Map<String, Int>,
        orderedNumIds: Set<String>,
        rels: Map<String, OoxmlRel>,
        docDir: String,
        options: DocumentReadOptions,
    ): List<DocumentBlock> {
        val rawBlocks = mutableListOf<Any>() // RawParagraph or DocumentBlock.Table

        run {
            var inBody = false
            var inTable = false
            var tableRows = mutableListOf<List<String>>()
            var currentRow = mutableListOf<String>()
            var inCell = false
            var cellText = StringBuilder()

            var inParagraph = false
            var pStyle: String? = null
            var pOutline: Int? = null
            var pNumId: String? = null
            var pSpans = mutableListOf<TextSpan>()
            var pImages = mutableListOf<DocumentBlock.ImageRef>()

            var inRun = false
            var runBold = false
            var runItalic = false
            var runStrike = false
            var runCode = false
            var inDeleted = 0
            var inInstr = 0
            var activeLinkId: String? = null
            var activeLinkAnchor: String? = null
            var linkSpans = mutableListOf<TextSpan>()
            var pendingImageAlt: String? = null

            fun emitRunText(text: String, targetSpans: MutableList<TextSpan>) {
                if (text.isEmpty()) return
                val last = targetSpans.lastOrNull()
                if (last is TextSpan.Text && last.bold == runBold && last.italic == runItalic &&
                    last.strikethrough == runStrike && last.code == runCode
                ) {
                    targetSpans[targetSpans.lastIndex] = last.copy(text = last.text + text)
                } else {
                    targetSpans += TextSpan.Text(text, bold = runBold, italic = runItalic, code = runCode, strikethrough = runStrike)
                }
            }

            SafeXml.parse(xmlBytes, options.isCancelled, object : OoxmlSaxHandler() {
                override fun onStart(name: String, attrs: Attributes) {
                    run {
                        if (name == "body") {
                            inBody = true
                        } else if (!inBody) {
                            return
                        }
                        when (name) {
                            "del" -> inDeleted++
                            "instrText" -> inInstr++
                            "tbl" -> if (!inTable) {
                                inTable = true
                                tableRows = mutableListOf()
                            }
                            "tr" -> if (inTable) {
                                currentRow = mutableListOf()
                            }
                            "tc" -> if (inTable) {
                                inCell = true
                                cellText = StringBuilder()
                            }
                            "p" -> {
                                inParagraph = true
                                pStyle = null
                                pOutline = null
                                pNumId = null
                                pSpans = mutableListOf()
                                pImages = mutableListOf()
                                pendingImageAlt = null
                            }
                            "drawing" -> if (inParagraph && !inCell) {
                                pendingImageAlt = null
                            }
                            "pStyle" -> if (inParagraph) {
                                pStyle = attrs.attr("val")
                            }
                            "outlineLvl" -> if (inParagraph) {
                                pOutline = attrs.attr("val")?.toIntOrNull()?.let { it + 1 }
                            }
                            "numId" -> if (inParagraph) {
                                pNumId = attrs.attr("val")
                            }
                            "hyperlink" -> if (inParagraph) {
                                activeLinkId = attrs.attr("id")
                                activeLinkAnchor = attrs.attr("anchor")
                                linkSpans = mutableListOf()
                            }
                            "r" -> if (inParagraph && inDeleted == 0) {
                                inRun = true
                                runBold = false
                                runItalic = false
                                runStrike = false
                                runCode = false
                            }
                            "b" -> if (inRun) {
                                runBold = attrs.attr("val") !in setOf("0", "false")
                            }
                            "i" -> if (inRun) {
                                runItalic = attrs.attr("val") !in setOf("0", "false")
                            }
                            "strike" -> if (inRun) {
                                runStrike = attrs.attr("val") !in setOf("0", "false")
                            }
                            "rFonts" -> if (inRun) {
                                val font = attrs.attr("ascii")?.lowercase().orEmpty()
                                if ("mono" in font || "courier" in font || "consolas" in font) runCode = true
                            }
                            "br" -> if (inRun && inDeleted == 0 && inInstr == 0) {
                                if (inCell) cellText.append('\n')
                                else emitRunText("\n", if (activeLinkId != null || activeLinkAnchor != null) linkSpans else pSpans)
                            }
                            "tab" -> if (inRun && inDeleted == 0 && inInstr == 0) {
                                if (inCell) cellText.append('\t')
                                else emitRunText("\t", if (activeLinkId != null || activeLinkAnchor != null) linkSpans else pSpans)
                            }
                            "t" -> if (inParagraph && inDeleted == 0 && inInstr == 0) {
                                captureText { text ->
                                    if (inCell) {
                                        cellText.append(text)
                                    } else {
                                        emitRunText(text, if (activeLinkId != null || activeLinkAnchor != null) linkSpans else pSpans)
                                    }
                                }
                            }
                            "blip" -> if (inParagraph && !inCell) {
                                val rId = attrs.attr("embed") ?: attrs.attr("link")
                                if (rId != null) {
                                    val rel = rels[rId]
                                    val target = if (rel != null && !rel.isExternal) resolvePackageTarget(docDir, rel.target) else null
                                    pImages += DocumentBlock.ImageRef(rId, target, pendingImageAlt)
                                    pendingImageAlt = null
                                }
                            }
                            "docPr" -> if (inParagraph && !inCell) {
                                val descr = attrs.attr("descr")?.takeIf { it.isNotBlank() }
                                    ?: attrs.attr("name")?.takeIf { it.isNotBlank() }
                                if (descr != null) {
                                    val last = pImages.lastOrNull()
                                    if (last != null && last.altText == null) {
                                        pImages[pImages.lastIndex] = last.copy(altText = descr)
                                    } else {
                                        pendingImageAlt = descr
                                    }
                                }
                            }
                        }
                    }
                }

                override fun onEnd(name: String) {
                    run {
                        if (!inBody) return
                        when (name) {
                            "del" -> if (inDeleted > 0) inDeleted--
                            "instrText" -> if (inInstr > 0) inInstr--
                            "r" -> inRun = false
                            "hyperlink" -> {
                                val label = linkSpans.joinToString("") {
                                    when (it) {
                                        is TextSpan.Text -> it.text
                                        is TextSpan.Link -> it.label
                                    }
                                }
                                val relTarget = activeLinkId?.let { rels[it]?.target }
                                val dest = relTarget ?: activeLinkAnchor?.let { "#$it" }
                                if (!dest.isNullOrBlank()) {
                                    pSpans += TextSpan.Link(label.ifBlank { dest }, dest, isSafeLinkDestination(dest))
                                } else {
                                    pSpans += linkSpans
                                }
                                activeLinkId = null
                                activeLinkAnchor = null
                                linkSpans = mutableListOf()
                            }
                            "drawing" -> pendingImageAlt = null
                            "p" -> {
                                if (inCell) {
                                    if (cellText.isNotEmpty() && !cellText.endsWith("\n")) {
                                        cellText.append('\n')
                                    }
                                } else if (!inTable) {
                                    rawBlocks += RawParagraph(pStyle, pOutline, pNumId, pSpans, pImages)
                                }
                                inParagraph = false
                            }
                            "tc" -> if (inTable) {
                                currentRow += cellText.toString().trimEnd('\n')
                                inCell = false
                            }
                            "tr" -> if (inTable) {
                                tableRows += currentRow.toList()
                            }
                            "tbl" -> if (inTable) {
                                rawBlocks += DocumentBlock.Table(tableRows.toList())
                                inTable = false
                            }
                            "body" -> inBody = false
                        }
                    }
                }
            })
        }

        return groupBlocks(rawBlocks, styles, orderedNumIds)
    }

    private fun groupBlocks(
        rawBlocks: List<Any>,
        styles: Map<String, Int>,
        orderedNumIds: Set<String>,
    ): List<DocumentBlock> {
        val out = mutableListOf<DocumentBlock>()
        var i = 0
        while (i < rawBlocks.size) {
            val item = rawBlocks[i]
            if (item is DocumentBlock.Table) {
                out += item
                i++
                continue
            }
            val p = item as RawParagraph
            val numId = p.numId?.takeIf { it != "0" }
            if (numId != null && p.spans.isNotEmpty()) {
                val ordered = numId in orderedNumIds
                val grouped = mutableListOf<List<TextSpan>>()
                while (i < rawBlocks.size) {
                    val next = rawBlocks[i] as? RawParagraph ?: break
                    val nextNum = next.numId?.takeIf { it != "0" } ?: break
                    if ((nextNum in orderedNumIds) != ordered) break
                    grouped += next.spans
                    i++
                }
                out += if (ordered) DocumentBlock.OrderedList(grouped) else DocumentBlock.BulletList(grouped)
                continue
            }

            val headingLevel = p.outlineLevel?.coerceIn(1, 6) ?: headingLevelForStyle(p.styleId, styles)
            val text = MarkdownParser.plainTextOf(p.spans)
            if (p.spans.isNotEmpty() || text.isNotEmpty()) {
                if (headingLevel != null) {
                    out += DocumentBlock.Heading(headingLevel, p.spans, text)
                } else {
                    out += DocumentBlock.Paragraph(p.spans, text)
                }
            }
            for (img in p.images) {
                out += img
            }
            i++
        }
        return out
    }

    private fun headingLevelForStyle(styleId: String?, styles: Map<String, Int>): Int? {
        if (styleId == null) return null
        styles[styleId]?.let { return it }
        val lower = styleId.lowercase()
        if (lower == "title") return 1
        if (lower == "subtitle") return 2
        val m = Regex("""^(?:heading|h)(\d)$""").matchEntire(lower) ?: return null
        return m.groupValues[1].toIntOrNull()?.coerceIn(1, 6)
    }

    private fun parseStyles(xmlBytes: ByteArray): Map<String, Int> {
        val out = mutableMapOf<String, Int>()
        var currentId: String? = null
        var currentName: String? = null
        var currentOutline: Int? = null
        SafeXml.parse(xmlBytes, object : OoxmlSaxHandler() {
            override fun onStart(name: String, attrs: Attributes) {
                when (name) {
                    "style" -> {
                        currentId = attrs.attr("styleId")
                        currentName = null
                        currentOutline = null
                    }
                    "name" -> if (currentId != null) currentName = attrs.attr("val")
                    "outlineLvl" -> if (currentId != null) currentOutline = attrs.attr("val")?.toIntOrNull()?.plus(1)
                }
            }

            override fun onEnd(name: String) {
                if (name == "style") {
                    val id = currentId
                    if (id != null) {
                        val level = currentOutline?.coerceIn(1, 6) ?: parseHeadingName(currentName)
                        if (level != null) out[id] = level
                    }
                    currentId = null
                }
            }
        })
        return out
    }

    private fun parseHeadingName(name: String?): Int? {
        val lower = name?.trim()?.lowercase() ?: return null
        if (lower == "title") return 1
        if (lower == "subtitle") return 2
        val m = Regex("""^heading\s*(\d)$""").matchEntire(lower) ?: return null
        return m.groupValues[1].toIntOrNull()?.coerceIn(1, 6)
    }

    private fun parseOrderedNumIds(xmlBytes: ByteArray): Set<String> {
        val orderedAbstracts = mutableSetOf<String>()
        val numToAbstract = mutableMapOf<String, String>()
        var currentAbstractId: String? = null
        var currentNumId: String? = null
        SafeXml.parse(xmlBytes, object : OoxmlSaxHandler() {
            override fun onStart(name: String, attrs: Attributes) {
                when (name) {
                    "abstractNum" -> currentAbstractId = attrs.attr("abstractNumId")
                    "numFmt" -> {
                        val fmt = attrs.attr("val")
                        val absId = currentAbstractId
                        if (absId != null && fmt in ORDERED_NUM_FORMATS) {
                            orderedAbstracts += absId
                        }
                    }
                    "num" -> currentNumId = attrs.attr("numId")
                    "abstractNumId" -> {
                        val numId = currentNumId
                        if (numId != null) {
                            attrs.attr("val")?.let { absId -> numToAbstract[numId] = absId }
                        }
                    }
                }
            }

            override fun onEnd(name: String) {
                when (name) {
                    "abstractNum" -> currentAbstractId = null
                    "num" -> currentNumId = null
                }
            }
        })
        return numToAbstract.filterValues { it in orderedAbstracts }.keys
    }
}

/** Clean-room, hardened SAX OOXML `.xlsx` parser. */
internal object XlsxParser {
    private data class SheetRef(val name: String, val relId: String)

    fun parse(
        source: ArchiveSource,
        options: DocumentReadOptions,
        cancellationToken: CancellationToken? = null,
        observer: OoxmlPartObserver? = null,
    ): DocumentResult<TableDocument> {
        val pkg = OoxmlZipHelper.load(
            source = source,
            format = FileType.XLSX,
            options = options,
            cancellationToken = cancellationToken,
            observer = observer,
            neededPredicate = { p ->
                p == "[content_types].xml" ||
                    p == "_rels/.rels" ||
                    p == "docprops/core.xml" ||
                    (p.startsWith("xl/") && (p.endsWith(".xml") || p.endsWith(".rels")))
            },
            imagePrefix = "xl/media/",
        ).getOrElse { ex ->
            val err = (ex as? FileEngineException)?.error ?: FileEngineError.MalformedDocument(ex.message ?: "XLSX open failed", FileType.XLSX)
            return DocumentResult.Failure(err)
        }

        return try {
            val rootRels = pkg.xml("_rels/.rels")?.let(::parseRelationships).orEmpty()
            val workbookPath = resolvePackageTarget("", rootRels.values.firstOrNull { it.typeSuffix == "officeDocument" }?.target)
                ?: "xl/workbook.xml"
            val workbookXml = pkg.xml(workbookPath)
                ?: return DocumentResult.Failure(FileEngineError.MalformedDocument("Missing $workbookPath in XLSX package", FileType.XLSX))

            val title = pkg.xml("docprops/core.xml")?.let(::parseCoreTitle)
            options.throwIfCancelled()
            val sharedStrings = pkg.xml("xl/sharedstrings.xml")?.let { parseSharedStrings(it, options) }.orEmpty()
            val wbRels = pkg.xml(relsPathFor(workbookPath))?.let(::parseRelationships).orEmpty()
            val wbDir = workbookPath.substringBeforeLast('/', "")
            val sheetRefs = parseWorkbookSheets(workbookXml)
            if (sheetRefs.isEmpty()) {
                return DocumentResult.Failure(FileEngineError.MalformedDocument("XLSX workbook contains no sheets", FileType.XLSX))
            }

            val sheets = mutableListOf<SheetTable>()
            for (ref in sheetRefs) {
                val rel = wbRels[ref.relId]
                val sheetPath = rel?.let { resolvePackageTarget(wbDir, it.target) } ?: continue
                val sheetBytes = pkg.xml(sheetPath) ?: continue
                options.throwIfCancelled()
                sheets += parseWorksheet(ref.name, sheetBytes, sharedStrings, options)
            }
            if (sheets.isEmpty()) {
                return DocumentResult.Failure(FileEngineError.MalformedDocument("No readable worksheets in XLSX workbook", FileType.XLSX))
            }

            DocumentResult.Success(TableDocument(type = FileType.XLSX, title = title, sheets = sheets))
        } catch (_: DocumentCancelledException) {
            DocumentResult.Failure(FileEngineError.Cancelled)
        } catch (e: XxeSecurityException) {
            DocumentResult.Failure(FileEngineError.XxeAttempt(e.message ?: "XXE attempt blocked in XLSX"))
        } catch (e: MalformedXmlException) {
            DocumentResult.Failure(FileEngineError.MalformedDocument(e.message ?: "Malformed XML in XLSX", FileType.XLSX))
        } catch (e: Exception) {
            DocumentResult.Failure(FileEngineError.MalformedDocument(e.message ?: "Failed to parse XLSX", FileType.XLSX))
        }
    }

    private fun parseSharedStrings(xmlBytes: ByteArray, options: DocumentReadOptions): List<String> {
        val strings = mutableListOf<String>()
        var inSi = false
        val buf = StringBuilder()
        SafeXml.parse(xmlBytes, options.isCancelled, object : OoxmlSaxHandler() {
            override fun onStart(name: String, attrs: Attributes) {
                when (name) {
                    "si" -> {
                        inSi = true
                        buf.setLength(0)
                    }
                    "t" -> if (inSi) {
                        captureText { t ->
                            if (buf.length + t.length <= options.maxCellChars) {
                                buf.append(t)
                            }
                        }
                    }
                }
            }

            override fun onEnd(name: String) {
                if (name == "si") {
                    strings += buf.toString()
                    inSi = false
                }
            }
        })
        return strings
    }

    private fun parseWorkbookSheets(xmlBytes: ByteArray): List<SheetRef> {
        val sheets = mutableListOf<SheetRef>()
        SafeXml.parse(xmlBytes, object : OoxmlSaxHandler() {
            override fun onStart(name: String, attrs: Attributes) {
                if (name == "sheet") {
                    val sheetName = attrs.attr("name") ?: "Sheet${sheets.size + 1}"
                    val rId = attrs.attr("id")
                    if (!rId.isNullOrBlank()) {
                        sheets += SheetRef(sheetName, rId)
                    }
                }
            }
        })
        return sheets
    }

    /** Streams a worksheet with SAX (no DOM), enforcing the row, column and cell caps as it reads. */
    private fun parseWorksheet(
        sheetName: String,
        xmlBytes: ByteArray,
        sharedStrings: List<String>,
        options: DocumentReadOptions,
    ): SheetTable {
        val rawRows = mutableListOf<MutableList<String>>()
        var maxCols = 0
        var truncated = false
        var inRow = false
        var currentRow = mutableListOf<String>()
        var inCell = false
        var cellColIndex = 0
        var cellType = "n"
        var cellValue = StringBuilder()
        var inInlineStr = false

        SafeXml.parse(xmlBytes, options.isCancelled, object : OoxmlSaxHandler() {
            override fun onStart(name: String, attrs: Attributes) {
                when (name) {
                    "row" -> {
                        if (rawRows.size >= options.maxRows) {
                            // Row cap reached: the rest of the sheet is never read.
                            truncated = true
                            throw StopXmlParsing()
                        }
                        inRow = true
                        currentRow = mutableListOf()
                    }
                    "c" -> if (inRow) {
                        inCell = true
                        val ref = attrs.attr("r")
                        cellColIndex = ref?.let(::columnIndexFromRef) ?: currentRow.size
                        cellType = attrs.attr("t") ?: "n"
                        cellValue = StringBuilder()
                        inInlineStr = false
                    }
                    "is" -> if (inCell) {
                        inInlineStr = true
                    }
                    "v" -> if (inCell) {
                        captureText { v ->
                            if (cellValue.length + v.length <= options.maxCellChars) {
                                cellValue.append(v)
                            }
                        }
                    }
                    "t" -> if (inCell && (inInlineStr || cellType == "inlineStr")) {
                        captureText { part ->
                            if (cellValue.length + part.length <= options.maxCellChars) {
                                cellValue.append(part)
                            }
                        }
                    }
                }
            }

            override fun onEnd(name: String) {
                when (name) {
                    "is" -> inInlineStr = false
                    "c" -> if (inCell) {
                        val resolved = when (cellType) {
                            "s" -> {
                                val idx = cellValue.toString().trim().toIntOrNull()
                                if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                            }
                            "b" -> when (cellValue.toString().trim()) {
                                "1", "true", "TRUE" -> "TRUE"
                                "0", "false", "FALSE" -> "FALSE"
                                else -> cellValue.toString()
                            }
                            else -> cellValue.toString()
                        }
                        if (cellColIndex >= options.maxColumns) {
                            truncated = true
                        } else {
                            while (currentRow.size < cellColIndex) currentRow += ""
                            currentRow += resolved
                            if (currentRow.size > maxCols) maxCols = currentRow.size
                        }
                        inCell = false
                    }
                    "row" -> if (inRow) {
                        rawRows += currentRow
                        inRow = false
                    }
                }
            }
        })

        val normalizedRows = rawRows.map { row ->
            if (row.size >= maxCols) row.toList()
            else row + List(maxCols - row.size) { "" }
        }
        val headers = normalizedRows.firstOrNull().orEmpty()
        val dataRows = if (normalizedRows.size > 1) normalizedRows.drop(1) else emptyList()
        return SheetTable(name = sheetName, headers = headers, rows = dataRows, truncated = truncated)
    }

    private fun columnIndexFromRef(ref: String): Int? {
        var col = 0
        var sawLetter = false
        for (ch in ref) {
            if (ch in 'A'..'Z') {
                sawLetter = true
                col = col * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                sawLetter = true
                col = col * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return if (sawLetter && col > 0) col - 1 else null
    }
}

internal data class OoxmlRel(
    val id: String,
    val typeSuffix: String,
    val target: String,
    val isExternal: Boolean,
)

private fun parseRelationships(xmlBytes: ByteArray): Map<String, OoxmlRel> {
    val rels = mutableMapOf<String, OoxmlRel>()
    SafeXml.parse(xmlBytes, object : OoxmlSaxHandler() {
        override fun onStart(name: String, attrs: Attributes) {
            if (name != "Relationship") return
            val id = attrs.attr("Id") ?: return
            val type = attrs.attr("Type").orEmpty()
            val target = attrs.attr("Target") ?: return
            val mode = attrs.attr("TargetMode").orEmpty()
            rels[id] = OoxmlRel(
                id = id,
                typeSuffix = type.substringAfterLast('/'),
                target = target,
                isExternal = mode.equals("External", ignoreCase = true),
            )
        }
    })
    return rels
}

private fun parseCoreTitle(xmlBytes: ByteArray): String? {
    var title: String? = null
    SafeXml.parse(xmlBytes, object : OoxmlSaxHandler() {
        override fun onStart(name: String, attrs: Attributes) {
            if (name == "title") {
                captureText { text ->
                    title = text.trim().takeIf { it.isNotEmpty() }
                    throw StopXmlParsing()
                }
            }
        }
    })
    return title
}

private fun relsPathFor(partPath: String): String {
    val dir = partPath.substringBeforeLast('/', "")
    val file = partPath.substringAfterLast('/')
    return if (dir.isEmpty()) "_rels/$file.rels" else "$dir/_rels/$file.rels"
}

private fun resolvePackageTarget(baseDir: String, rawTarget: String?): String? {
    if (rawTarget.isNullOrBlank()) return null
    val clean = rawTarget.replace('\\', '/')
    val combined = if (clean.startsWith("/")) {
        clean.removePrefix("/")
    } else if (baseDir.isEmpty()) {
        clean
    } else {
        "$baseDir/$clean"
    }
    return normalizeEntryPath(combined)
}

internal fun normalizeEntryPath(rawPath: String): String? {
    val parts = rawPath.replace('\\', '/').split('/')
    val stack = ArrayDeque<String>()
    for (part in parts) {
        if (part.isEmpty() || part == ".") continue
        if (part == "..") {
            if (stack.isEmpty()) return null
            stack.removeLast()
        } else {
            stack.addLast(part)
        }
    }
    return stack.joinToString("/").lowercase()
}
