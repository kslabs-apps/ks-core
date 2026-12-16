package com.ks.utility.playbackengine.net

import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.ServerPin
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

/**
 * Lets an engine that cannot check a server's key (libVLC) play pinned streams
 * (specs/playback-contract.md, "Desktop pinned streams"): a server on 127.0.0.1 that fetches
 * through [PinnedHttp], passes byte ranges on, and rewrites HLS playlists so that every segment
 * and key comes back through it.
 *
 * Only addresses made by [address], or found in a playlist fetched that way, are served, and only
 * under this proxy's secret, so it is of no use to another program on the computer. One proxy
 * serves one piece of media; [close] ends it and its connections. It writes no log.
 */
class PinnedProxy(
    pins: Set<ServerPin>,
    /** The host's headers, sent to the pinned server with every request. */
    private val headers: Map<String, String> = emptyMap(),
) : AutoCloseable {
    private val http = PinnedHttp(pins)
    private val server = ServerSocket(0, BACKLOG, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    private val secret = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    private val ids = ConcurrentHashMap<String, Int>()
    private val addresses = ConcurrentHashMap<Int, String>()
    private val nextId = AtomicInteger()
    private val open = ConcurrentHashMap.newKeySet<AutoCloseable>()
    private val workers = Executors.newCachedThreadPool { r -> Thread(r, "pinned-proxy").apply { isDaemon = true } }

    val port: Int get() = server.localPort

    /** The address the socket listens on: this computer only. */
    val boundAddress: InetAddress get() = server.inetAddress

    /** Why the latest request to the media's server failed; null after one that worked. */
    @Volatile var failure: PlayerError? = null
        private set

    @Volatile private var closed = false

    init {
        workers.execute {
            while (!closed) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                runCatching { workers.execute { serve(socket) } }.onFailure { socket.close() }
            }
        }
    }

    /** The local address that stands for [upstream]. */
    fun address(upstream: String): String {
        val id = ids.computeIfAbsent(upstream) { url -> nextId.incrementAndGet().also { addresses[it] = url } }
        // The file's name stays, since players choose a reader by its ending; any query stays here.
        val name = upstream.substringBefore('?').substringBefore('#').substringAfterLast('/')
            .replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(80)
        return "http://127.0.0.1:$port/$secret/$id/$name"
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        open.forEach { runCatching { it.close() } }
        open.clear()
        workers.shutdown()
    }

    private fun serve(socket: Socket) {
        val tracked = AutoCloseable { socket.close() }
        open += tracked
        try {
            socket.use { s ->
                if (closed) return
                s.soTimeout = REQUEST_TIMEOUT_MS
                val head = readHead(s.getInputStream()) ?: return
                val (method, target) = head.first().split(' ').let { it.getOrElse(0) { "" } to it.getOrElse(1) { "" } }
                val out = s.getOutputStream()
                val parts = target.removePrefix("/").split('/')
                // The secret is compared in constant time, and nothing is fetched without it.
                if (!MessageDigest.isEqual(parts[0].toByteArray(), secret.toByteArray())) return answer(out, 403)
                if (method != "GET" && method != "HEAD") return answer(out, 405)
                val upstream = parts.getOrNull(1)?.toIntOrNull()?.let(addresses::get) ?: return answer(out, 404)
                val range = head.drop(1).firstOrNull { it.startsWith("Range:", ignoreCase = true) }?.substringAfter(':')?.trim()
                forward(out, upstream, range, method == "HEAD")
            }
        } catch (e: IOException) {
            // The player closed the connection (a seek, or stop).
        } finally {
            open -= tracked
        }
    }

    /** The request line and headers, or null when it is no sensible request. */
    private fun readHead(input: InputStream): List<String>? {
        val bytes = ByteArrayOutputStream()
        var ending = 0
        while (ending < 4) {
            val b = input.read()
            if (b < 0 || bytes.size() >= MAX_HEAD) return null
            bytes.write(b)
            ending = if (b == "\r\n\r\n"[ending].code) ending + 1 else if (b == '\r'.code) 1 else 0
        }
        return bytes.toByteArray().decodeToString().split("\r\n").filter { it.isNotEmpty() }.ifEmpty { null }
    }

    private fun forward(out: OutputStream, upstream: String, range: String?, headOnly: Boolean) {
        // A playlist is rewritten, so it is always fetched whole.
        val playlist = upstream.substringBefore('?').lowercase().let { it.endsWith(".m3u8") || it.endsWith(".m3u") }
        val asked = buildMap {
            putAll(headers)
            put("Accept-Encoding", "identity")
            if (range != null && !playlist) put("Range", range)
        }
        var connection: HttpsURLConnection? = null
        val upstreamClose = AutoCloseable { connection?.disconnect() }
        open += upstreamClose
        try {
            val response = try {
                http.get(upstream, asked, readMs = UPSTREAM_TIMEOUT_MS)
            } catch (e: IOException) {
                if (!closed) failure = if (isUntrusted(e)) PlayerError.Untrusted else PlayerError.Network
                return answer(out, 502)
            }
            connection = response
            val code = response.responseCode
            if (code !in 200..299) {
                // 416 only says a range was past the end.
                if (code != 416) failure = if (code == 401 || code == 403) PlayerError.Unauthorized else PlayerError.CannotOpen
                return answer(out, code, listOfNotNull(response.getHeaderField("Content-Range")?.let { "Content-Range" to it }))
            }
            failure = null
            val body = response.inputStream
            val start = body.readNBytesCompat(PLAYLIST_MARK.length)
            val whole = code == 200 || response.getHeaderField("Content-Range")?.let(::isWhole) == true
            if (whole && start.decodeToString().removePrefix("﻿").startsWith(PLAYLIST_MARK.take(start.size)) &&
                start.size == PLAYLIST_MARK.length
            ) {
                val rest = body.readNBytesCompat(MAX_PLAYLIST)
                if (rest.size >= MAX_PLAYLIST) return answer(out, 502)
                // Relative addresses count from where the playlist really came from, after redirects.
                val text = rewritePlaylist((start + rest).decodeToString(), response.url)
                val bytes = text.toByteArray()
                answerHead(out, 200, listOf("Content-Type" to "application/vnd.apple.mpegurl", "Content-Length" to "${bytes.size}"))
                if (!headOnly) out.write(bytes)
                return
            }
            val passed = listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges")
                .mapNotNull { name -> response.getHeaderField(name)?.let { name to it } }
            answerHead(out, code, passed)
            if (headOnly) return
            out.write(start)
            try {
                body.copyTo(out, COPY_BUFFER)
            } catch (e: IOException) {
                // Either side closed; the player asks again for what it still needs.
            }
            out.flush()
        } finally {
            open -= upstreamClose
            connection?.disconnect()
        }
    }

    /** [text] with every address, on its own line or in a URI attribute, pointing back here. */
    internal fun rewritePlaylist(text: String, base: URL): String {
        fun local(address: String): String {
            val resolved = runCatching { URL(base, address).toString() }.getOrNull()
            // data: and key-system addresses are not fetched over the network.
            val scheme = runCatching { URI(address).scheme }.getOrNull()?.lowercase()
            if (resolved == null || (scheme != null && scheme != "http" && scheme != "https")) return address
            return address(resolved)
        }
        return text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> URI_ATTRIBUTE.replace(line) { "URI=\"${local(it.groupValues[1])}\"" }
                else -> local(trimmed)
            }
        }
    }

    private fun answer(out: OutputStream, code: Int, more: List<Pair<String, String>> = emptyList()) =
        answerHead(out, code, more + ("Content-Length" to "0"))

    private fun answerHead(out: OutputStream, code: Int, fields: List<Pair<String, String>>) {
        val head = StringBuilder("HTTP/1.1 $code ${if (code in 200..299) "OK" else "Error"}\r\n")
        fields.forEach { (name, value) -> head.append(name).append(": ").append(value).append("\r\n") }
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    /** Whether a Content-Range such as `bytes 0-99/100` covers the whole file. */
    private fun isWhole(contentRange: String): Boolean {
        val match = Regex("""bytes 0-(\d+)/(\d+)""").matchEntire(contentRange.trim()) ?: return false
        return match.groupValues[1].toLong() + 1 == match.groupValues[2].toLong()
    }

    private fun InputStream.readNBytesCompat(count: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < count) {
            val read = read(buffer, 0, minOf(buffer.size, count - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private companion object {
        const val BACKLOG = 16
        const val MAX_HEAD = 16 * 1024
        const val MAX_PLAYLIST = 8 * 1024 * 1024
        const val COPY_BUFFER = 64 * 1024
        const val REQUEST_TIMEOUT_MS = 10_000
        const val UPSTREAM_TIMEOUT_MS = 15_000
        const val PLAYLIST_MARK = "#EXTM3U"
        val URI_ATTRIBUTE = Regex("""\bURI="([^"]*)"""")
    }
}
