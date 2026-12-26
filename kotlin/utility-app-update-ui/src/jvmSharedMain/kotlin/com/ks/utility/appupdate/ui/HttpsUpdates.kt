package com.ks.utility.appupdate.ui

import com.ks.utility.appupdate.HttpAnswer
import com.ks.utility.appupdate.UpdateHttp
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

/** The updater's requests, with the system's own HTTP client: HTTPS only, also after a redirect. No cookies, no cache. */
public class HttpsUpdates internal constructor(private val connect: (URI) -> HttpURLConnection) : UpdateHttp {
    public constructor() : this({ it.toURL().openConnection() as HttpURLConnection })

    override fun get(url: String, headers: Map<String, String>, maxBytes: Int): HttpAnswer = request(url, headers) { c ->
        val status = c.responseCode
        val body = if (status == 200) c.inputStream.use { readAtMost(it, maxBytes) } else ByteArray(0)
        HttpAnswer(status, body, c.getHeaderField("ETag"), c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 })
    }

    override fun download(url: String, to: File, progress: (Long, Long) -> Unit): Unit =
        download(url, to, MAX_INSTALLER_BYTES, progress)

    internal fun download(url: String, to: File, maxBytes: Long, progress: (Long, Long) -> Unit): Unit = request(url, emptyMap()) { c ->
        if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
        val all = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        if (all > maxBytes) throw IOException("The download is too large ($all bytes, limit $maxBytes)")
        var completed = false
        try {
            c.inputStream.use { input ->
                to.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        done += n
                        if (done > maxBytes) throw IOException("The download is too large (limit $maxBytes bytes)")
                        output.write(buffer, 0, n)
                        progress(done, all)
                    }
                    if (all >= 0 && done != all) throw IOException("The download stopped early")
                }
            }
            completed = true
        } finally {
            if (!completed) to.delete()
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

    private companion object {
        const val MAX_HOPS = 5
        /** Hard cap on installer downloads (500 MiB), matching Karya Code's `MAX_INSTALLER_BYTES`. */
        const val MAX_INSTALLER_BYTES = 500L shl 20
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }

    internal fun maxInstallerBytes(): Long = MAX_INSTALLER_BYTES
}
