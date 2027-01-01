package com.ks.utility.appupdate.ui

import com.ks.utility.appupdate.HttpAnswer
import com.ks.utility.appupdate.UpdateHttp
import com.ks.utility.appupdate.openUpdateConnection
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

/** The updater's requests, with the system's own HTTP client: HTTPS only, also after a redirect. No cookies, no cache. */
public class HttpsUpdates internal constructor(private val connect: (URI) -> HttpURLConnection) : UpdateHttp {
    public constructor() : this(::openUpdateConnection)

    override fun get(url: String, headers: Map<String, String>, maxBytes: Int): HttpAnswer = request(url, headers) { c ->
        val status = c.responseCode
        val body = if (status == 200) c.inputStream.use { readAtMost(it, maxBytes) } else ByteArray(0)
        HttpAnswer(status, body, c.getHeaderField("ETag"), c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 })
    }

    override fun download(url: String, to: File, progress: (Long, Long) -> Unit) {
        download(url, to, MAX_INSTALLER_BYTES, progress)
    }

    internal fun download(url: String, to: File, maxBytes: Long, progress: (Long, Long) -> Unit) {
        downloadOnce(url, to, allowResume = to.isFile && to.length() > 0L, maxBytes = maxBytes, progress = progress)
    }

    private fun downloadOnce(url: String, to: File, allowResume: Boolean, maxBytes: Long, progress: (Long, Long) -> Unit) {
        var existing = if (allowResume) to.length() else 0L
        if (existing > maxBytes) {
            to.delete()
            existing = 0L
        }
        val headers = if (existing > 0L) mapOf("Range" to "bytes=$existing-") else emptyMap()
        val restart = request(url, headers) { c ->
            val status = c.responseCode
            when {
                existing > 0L && status == 416 -> true
                existing > 0L && status == 206 -> {
                    val range = parseContentRange(c.getHeaderField("Content-Range"))
                    val contentLength = c.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
                    if (range?.total != null && range.total > maxBytes) {
                        to.delete()
                        throw IOException("The download is too large (${range.total} bytes, limit $maxBytes)")
                    }
                    if (contentLength != null && (contentLength > maxBytes || existing > maxBytes - contentLength)) {
                        to.delete()
                        throw IOException("The download is too large (limit $maxBytes bytes)")
                    }
                    val lengthMatches = contentLength == null || (range?.total != null && existing + contentLength == range.total)
                    if (range == null || range.start != existing || range.total == null || range.end != range.total - 1 || !lengthMatches) {
                        true
                    } else {
                        c.inputStream.use { input ->
                            streamToFile(input, to, append = true, startOffset = existing, total = range.total, maxBytes = maxBytes, progress = progress)
                        }
                        false
                    }
                }
                status == 200 -> {
                    val all = c.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                    if (all > maxBytes) {
                        if (existing > 0L) to.delete()
                        throw IOException("The download is too large ($all bytes, limit $maxBytes)")
                    }
                    c.inputStream.use { input ->
                        streamToFile(input, to, append = false, startOffset = 0L, total = all, maxBytes = maxBytes, progress = progress)
                    }
                    false
                }
                else -> throw IOException("HTTP $status")
            }
        }
        if (restart) {
            to.delete()
            downloadOnce(url, to, allowResume = false, maxBytes = maxBytes, progress = progress)
        }
    }

    private fun streamToFile(
        input: InputStream,
        to: File,
        append: Boolean,
        startOffset: Long,
        total: Long,
        maxBytes: Long,
        progress: (Long, Long) -> Unit,
    ) {
        var oversized = false
        try {
            FileOutputStream(to, append).use { output ->
                val buffer = ByteArray(64 * 1024)
                var done = startOffset
                if (startOffset > 0L) progress(done, total)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > maxBytes - done) {
                        oversized = true
                        throw IOException("The download is too large (limit $maxBytes bytes)")
                    }
                    output.write(buffer, 0, n)
                    done += n
                    progress(done, total)
                }
                if (total >= 0 && done != total) throw IOException("The download stopped early")
            }
        } finally {
            if (oversized) to.delete()
        }
    }

    private fun <T> request(url: String, headers: Map<String, String>, answer: (HttpURLConnection) -> T): T {
        var address = URI(url)
        repeat(MAX_HOPS) {
            if (address.scheme != "https") throw IOException("Refused an address that is not HTTPS")
            val c = connect(address)
            try {
                c.instanceFollowRedirects = false
                c.useCaches = false
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                for ((name, value) in headers) c.setRequestProperty(name, value)
                if (c.responseCode !in REDIRECTS) return answer(c)
                address = address.resolve(c.getHeaderField("Location") ?: throw IOException("HTTP ${c.responseCode}"))
            } catch (e: IllegalArgumentException) {
                throw IOException("Unreadable address", e)
            } finally {
                c.disconnect()
            }
        }
        throw IOException("Too many redirects")
    }

    /** `InputStream.readNBytes` is missing on Android before 13. */
    private fun readAtMost(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
            if (out.size() > max) throw IOException("The answer is too large")
        }
    }

    internal data class ContentRange(val start: Long, val end: Long, val total: Long?)

    internal companion object {
        const val MAX_HOPS = 5
        /** Hard cap on installer downloads (500 MiB), matching Karya Code's `MAX_INSTALLER_BYTES`. */
        const val MAX_INSTALLER_BYTES = 500L shl 20
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val CONTENT_RANGE = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)

        internal fun parseContentRange(header: String?): ContentRange? {
            val value = header?.trim() ?: return null
            val match = CONTENT_RANGE.matchEntire(value) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            val total = match.groupValues[3].takeUnless { it == "*" }?.toLongOrNull()
            if (match.groupValues[3] != "*" && total == null) return null
            if (start < 0 || end < start) return null
            if (total != null && end >= total) return null
            return ContentRange(start, end, total)
        }
    }

    internal fun maxInstallerBytes(): Long = MAX_INSTALLER_BYTES
}
