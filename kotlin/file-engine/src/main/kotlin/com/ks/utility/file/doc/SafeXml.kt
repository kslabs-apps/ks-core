package com.ks.utility.file.doc

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.LexicalHandler
import org.xml.sax.helpers.DefaultHandler

internal class SizeLimitException(val actualBytes: Long, val limitBytes: Long) :
    RuntimeException("Size limit exceeded: $actualBytes > $limitBytes")

internal class XxeSecurityException(message: String) : SecurityException(message)

/** Malformed (not hostile) XML: mapped to `FileEngineError.MalformedDocument`. */
internal class MalformedXmlException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Thrown by a handler to stop reading early once it has all it needs (for example a row cap reached). */
internal class StopXmlParsing : RuntimeException(null, null, false, false)

/**
 * Hardened XML parsing for OOXML parts, built only on `javax.xml.parsers` SAX/DOM and `org.xml.sax`,
 * which both JDK 17 and Android (API 26+) ship. StAX (`javax.xml.stream`) is never used: Android
 * has no StAX (KU-041). DOCTYPE/ENTITY declarations are refused by a byte-level check before any
 * parser runs, so safety never depends on which parser features a platform supports; the parser
 * is then also hardened (secure processing, no DOCTYPE, no external entities or DTD loading, no
 * XInclude) and every DTD, entity or external-resolution callback is refused.
 */
internal object SafeXml {
    private val DOCTYPE_REGEX = Regex("""<!(?:DOCTYPE|ENTITY)\b""", RegexOption.IGNORE_CASE)

    private const val FEATURE_DISALLOW_DOCTYPE = "http://apache.org/xml/features/disallow-doctype-decl"
    private const val FEATURE_EXTERNAL_GENERAL = "http://xml.org/sax/features/external-general-entities"
    private const val FEATURE_EXTERNAL_PARAMETER = "http://xml.org/sax/features/external-parameter-entities"
    private const val FEATURE_LOAD_EXTERNAL_DTD = "http://apache.org/xml/features/nonvalidating/load-external-dtd"
    private const val PROPERTY_LEXICAL_HANDLER = "http://xml.org/sax/properties/lexical-handler"

    /** Refuses any `<!DOCTYPE` or `<!ENTITY` in [xmlBytes], read as UTF-8 and, when a BOM says so, UTF-16. */
    fun rejectDeclarations(xmlBytes: ByteArray) {
        val texts = buildList {
            add(String(xmlBytes, Charsets.UTF_8))
            if (xmlBytes.size >= 2) {
                val b0 = xmlBytes[0].toInt() and 0xFF
                val b1 = xmlBytes[1].toInt() and 0xFF
                if ((b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE) || b0 == 0x00 || b1 == 0x00) {
                    add(String(xmlBytes, Charsets.UTF_16))
                    add(String(xmlBytes, Charsets.UTF_16LE))
                }
            }
        }
        if (texts.any { DOCTYPE_REGEX.containsMatchIn(it) }) {
            throw XxeSecurityException("XML DOCTYPE/ENTITY declarations are disallowed")
        }
    }

    fun newSaxParserFactory(): SAXParserFactory {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = true
        factory.isValidating = false
        // Each feature is optional: Android's parser does not support all of them, and the
        // byte-level check plus the handler's refusals keep parsing safe without them.
        runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        runCatching { factory.setFeature(FEATURE_DISALLOW_DOCTYPE, true) }
        runCatching { factory.setFeature(FEATURE_EXTERNAL_GENERAL, false) }
        runCatching { factory.setFeature(FEATURE_EXTERNAL_PARAMETER, false) }
        runCatching { factory.setFeature(FEATURE_LOAD_EXTERNAL_DTD, false) }
        runCatching { factory.isXIncludeAware = false }
        return factory
    }

    fun newDocumentBuilderFactory(): DocumentBuilderFactory {
        val dbf = DocumentBuilderFactory.newInstance()
        runCatching { dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        runCatching { dbf.setFeature(FEATURE_DISALLOW_DOCTYPE, true) }
        runCatching { dbf.setFeature(FEATURE_EXTERNAL_GENERAL, false) }
        runCatching { dbf.setFeature(FEATURE_EXTERNAL_PARAMETER, false) }
        runCatching { dbf.setFeature(FEATURE_LOAD_EXTERNAL_DTD, false) }
        runCatching { dbf.isXIncludeAware = false }
        runCatching { dbf.isExpandEntityReferences = false }
        dbf.isNamespaceAware = true
        runCatching { dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
        runCatching { dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }
        return dbf
    }

    /**
     * Streams [xmlBytes] through [handler] with a hardened SAX parser. Throws [XxeSecurityException]
     * for any DOCTYPE/ENTITY/DTD/entity event and [MalformedXmlException] for malformed XML.
     * A handler may throw [StopXmlParsing] to end early.
     */
    fun parse(xmlBytes: ByteArray, handler: OoxmlSaxHandler) = parse(xmlBytes, null, handler)

    /** As [parse], checking [isCancelled] as the parser reads [xmlBytes] (AST-049). */
    fun parse(xmlBytes: ByteArray, isCancelled: (() -> Boolean)?, handler: OoxmlSaxHandler) {
        rejectDeclarations(xmlBytes)
        val parser = try {
            newSaxParserFactory().newSAXParser()
        } catch (e: Exception) {
            throw MalformedXmlException("No XML parser available: ${e.message}", e)
        }
        runCatching { parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
        runCatching { parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }
        runCatching { parser.setProperty(PROPERTY_LEXICAL_HANDLER, handler) }
        try {
            val input: java.io.InputStream = ByteArrayInputStream(xmlBytes).let { bytes ->
                if (isCancelled == null) bytes else CancellableInputStream(bytes, isCancelled)
            }
            parser.parse(InputSource(input), handler)
        } catch (_: StopXmlParsing) {
            // The handler has what it needs.
        } catch (e: XxeSecurityException) {
            throw e
        } catch (e: SAXException) {
            val xxe = generateSequence<Throwable>(e) { it.cause ?: (it as? SAXException)?.exception }
                .take(8).firstOrNull { it is XxeSecurityException || it is StopXmlParsing || it is DocumentCancelledException }
            when (xxe) {
                is DocumentCancelledException -> throw xxe
                is StopXmlParsing -> return
                is XxeSecurityException -> throw xxe
            }
            val msg = e.message.orEmpty()
            if (msg.contains("DOCTYPE", ignoreCase = true) || msg.contains("ENTITY", ignoreCase = true)) {
                throw XxeSecurityException("XML DTD/entity refused: $msg")
            }
            throw MalformedXmlException(msg.ifEmpty { "Malformed XML" }, e)
        }
    }
}

/**
 * A SAX handler giving OOXML parsers element starts and ends by local name, plus [captureText],
 * which collects all text inside the current element (nested elements included) and hands it over
 * at its end; the captured element's inner starts and its end are not reported. Every DTD, entity
 * or external-resolution callback is refused with [XxeSecurityException].
 */
internal abstract class OoxmlSaxHandler : DefaultHandler(), LexicalHandler {
    private var capture: StringBuilder? = null
    private var captureDepth = 0
    private var onCaptured: ((String) -> Unit)? = null

    protected abstract fun onStart(name: String, attrs: Attributes)
    protected open fun onEnd(name: String) {}

    /** Collects the text of the element whose start is being reported, then calls [done] with it. */
    protected fun captureText(done: (String) -> Unit) {
        capture = StringBuilder()
        captureDepth = 1
        onCaptured = done
    }

    final override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
        if (capture != null) {
            captureDepth++
            return
        }
        onStart(nameOf(localName, qName), attributes)
    }

    final override fun endElement(uri: String?, localName: String?, qName: String?) {
        val buf = capture
        if (buf != null) {
            captureDepth--
            if (captureDepth == 0) {
                val done = onCaptured
                capture = null
                onCaptured = null
                done?.invoke(buf.toString())
            }
            return
        }
        onEnd(nameOf(localName, qName))
    }

    final override fun characters(ch: CharArray, start: Int, length: Int) {
        capture?.append(ch, start, length)
    }

    final override fun ignorableWhitespace(ch: CharArray, start: Int, length: Int) {
        capture?.append(ch, start, length)
    }

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
        throw XxeSecurityException("External entity resolution refused: $systemId")

    override fun notationDecl(name: String?, publicId: String?, systemId: String?) =
        throw XxeSecurityException("XML notation declaration refused")

    override fun unparsedEntityDecl(name: String?, publicId: String?, systemId: String?, notationName: String?) =
        throw XxeSecurityException("XML unparsed entity declaration refused")

    override fun skippedEntity(name: String?) =
        throw XxeSecurityException("XML entity reference refused: $name")

    override fun fatalError(e: org.xml.sax.SAXParseException) = throw e

    override fun startDTD(name: String?, publicId: String?, systemId: String?) =
        throw XxeSecurityException("XML DTD refused")

    override fun endDTD() {}

    override fun startEntity(name: String?) {
        // Predefined entities (&amp; and the like) and character references are fine; any other is not.
        if (name != null && name !in PREDEFINED_ENTITIES && !name.startsWith("#")) {
            throw XxeSecurityException("XML entity reference refused: $name")
        }
    }

    override fun endEntity(name: String?) {}
    override fun startCDATA() {}
    override fun endCDATA() {}
    override fun comment(ch: CharArray?, start: Int, length: Int) {}

    /** The attribute [localName] in any namespace, as the old StAX reader matched it. */
    protected fun Attributes.attr(localName: String): String? {
        for (i in 0 until length) {
            if (nameOf(getLocalName(i), getQName(i)) == localName) return getValue(i)
        }
        return null
    }

    private companion object {
        val PREDEFINED_ENTITIES = setOf("amp", "lt", "gt", "quot", "apos")

        fun nameOf(localName: String?, qName: String?): String =
            localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty().substringAfter(':')
    }
}

/** Reads [input] into memory up to [maxBytes], throwing [SizeLimitException] immediately if exceeded. */
internal fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
    val buffer = ByteArray(16 * 1024)
    val out = ByteArrayOutputStream()
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        if (total > maxBytes) {
            throw SizeLimitException(total, maxBytes)
        }
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

internal fun stripLeadingBom(text: String): String =
    if (text.isNotEmpty() && text[0] == '\uFEFF') text.substring(1) else text

internal fun isSafeLinkDestination(destination: String): Boolean {
    val trimmed = destination.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.startsWith("#")) return true
    val colon = trimmed.indexOf(':')
    if (colon < 0) {
        // Relative path without scheme, disallow protocol-relative "//evil" only? Relative paths are safe non-executing links.
        return !trimmed.startsWith("//")
    }
    // Check if scheme precedes any path/query delimiter
    val slash = trimmed.indexOf('/')
    val query = trimmed.indexOf('?')
    val hash = trimmed.indexOf('#')
    val firstDelimiter = listOf(slash, query, hash).filter { it >= 0 }.minOrNull() ?: Int.MAX_VALUE
    if (colon > firstDelimiter) return true
    val scheme = trimmed.substring(0, colon).lowercase()
    return scheme == "http" || scheme == "https" || scheme == "mailto"
}
