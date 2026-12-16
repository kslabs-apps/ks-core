package com.ks.utility.playbackengine.vlc

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * The colour description of an http(s) stream, so HDR over the network is shown as HDR in a file
 * is: the start of an MP4 or Matroska stream, fetched in parts, or for HLS what the playlist
 * states (`VIDEO-RANGE`) or its MP4 initialisation segment. It asks the address libVLC is given,
 * so a pinned stream goes through the local route and its checks. MPEG-TS states its colours
 * where this does not look: [VideoColour.Unknown], as for anything not found within [BUDGET_MS].
 */
internal object StreamColour {
    /** Playback waits for this at most. */
    const val BUDGET_MS = 2_000L
    private const val MAX_PLAYLIST = 1 shl 20
    private const val PLAYLIST_MARK = "#EXTM3U"

    fun read(address: String, budgetMs: Long = BUDGET_MS): VideoColour = start(address, budgetMs).await()

    /**
     * Starts reading and returns at once, so playback can start beside it. The result is the
     * read's own and belongs to one source: [Read.cancel] ends the work and frees its connection,
     * and nothing of it outlives the read (no cache, nothing written down).
     */
    fun start(address: String, budgetMs: Long = BUDGET_MS): Read = Read(address, budgetMs)

    /** One colour read of one address, on a thread of its own: a name that never resolves cannot hold playback beyond the budget. */
    class Read internal constructor(address: String, private val budgetMs: Long) {
        private val deadline = System.nanoTime() + budgetMs * 1_000_000
        private val result = java.util.concurrent.CompletableFuture<VideoColour>()
        private val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        @Volatile private var connection: HttpURLConnection? = null

        init {
            val scheme = address.substringBefore("://").lowercase()
            if (scheme != "http" && scheme != "https") {
                result.complete(VideoColour.Unknown)
            } else {
                Thread({
                    result.complete(runCatching { of(address, this, depth = 0) }.getOrDefault(VideoColour.Unknown))
                }, "stream-colour").apply { isDaemon = true }.start()
            }
        }

        val isDone: Boolean get() = result.isDone

        /** The colours, once found; [VideoColour.Unknown] when none are found within the budget counted from the start, or after [cancel]. */
        fun await(): VideoColour {
            val left = ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(0)
            return runCatching { result.get(left, TimeUnit.MILLISECONDS) }.getOrDefault(VideoColour.Unknown)
        }

        fun cancel() {
            cancelled.set(true)
            runCatching { connection?.disconnect() }
            result.complete(VideoColour.Unknown)
        }

        internal fun deadlineNanos() = deadline
        internal fun check() {
            if (cancelled.get()) throw IOException("cancelled")
            if (System.nanoTime() > deadline) throw IOException("out of time")
        }
        internal fun track(c: HttpURLConnection?) {
            connection = c
            if (cancelled.get()) runCatching { c?.disconnect() }
        }
    }

    private fun of(address: String, read: Read, depth: Int): VideoColour = HttpSource(address, read).use { source ->
        val start = ByteArray(PLAYLIST_MARK.length)
        source.readFully(start)
        if (start.decodeToString() != PLAYLIST_MARK) return@use VideoColour.read(source)
        // A master playlist leads to a variant's, and that to its initialisation segment.
        if (depth > 1) return@use VideoColour.Unknown
        source.seek(0)
        val text = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (text.size() < MAX_PLAYLIST) {
            val n = source.read(buffer)
            if (n < 0) break
            text.write(buffer, 0, n)
        }
        playlist(text.toByteArray().decodeToString(), source.address, read, depth)
    }

    private fun playlist(text: String, base: String, read: Read, depth: Int): VideoColour {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        fun resolve(link: String) = URI(base).resolve(link).toString()
        val variants = lines.filter { it.startsWith("#EXT-X-STREAM-INF:") }
        if (variants.isNotEmpty()) {
            val ranges = variants.map { Regex("""\bVIDEO-RANGE=([A-Z]+)""").find(it)?.groupValues?.get(1) }.distinct()
            // Only when every variant states the same range: which one plays is libVLC's choice.
            val transfer = when (ranges.singleOrNull()) {
                "PQ" -> VideoColour.PQ
                "HLG" -> VideoColour.HLG
                "SDR" -> return VideoColour.Unknown
                else -> null
            }
            if (transfer != null) return VideoColour(primaries = VideoColour.BT2020, transfer = transfer, matrix = VideoColour.BT2020)
            if (ranges.size > 1) return VideoColour.Unknown
            val first = lines.drop(lines.indexOf(variants.first()) + 1).firstOrNull { !it.startsWith("#") } ?: return VideoColour.Unknown
            return of(resolve(first), read, depth + 1)
        }
        val map = lines.firstOrNull { it.startsWith("#EXT-X-MAP:") } ?: return VideoColour.Unknown
        val link = Regex("""\bURI="([^"]*)"""").find(map)?.groupValues?.get(1) ?: return VideoColour.Unknown
        return of(resolve(link), read, depth + 1)
    }

    /**
     * An address read in parts by byte ranges. From a server that ignores ranges only the start is
     * read, kept as it arrives. Bounded in requests and bytes, and by the read's deadline.
     */
    private class HttpSource(private val first: String, private val read: Read) : ColourSource, AutoCloseable {
        /** Where the bytes really came from, after redirects. */
        var address = first
            private set
        override var filePointer = 0L
            private set
        override val maxHeader: Long get() = MAX_HEADER

        private var total = -1L
        private var blockStart = 0L
        private var block = ByteArray(0)
        private var requests = 0

        /** Set when the server answered with the whole file: its body, read on as needed. */
        private var whole: InputStream? = null
        private var connection: HttpURLConnection? = null
        private val kept = ByteArrayOutputStream()
        private var keptBytes = ByteArray(0)

        init {
            fetch(0)
        }

        override fun length() = total

        override fun seek(position: Long) {
            filePointer = position
        }

        override fun read(into: ByteArray, at: Int, count: Int): Int {
            if (filePointer >= total) return -1
            checkTime()
            val stream = whole
            val (data, from) = if (stream != null) {
                val wanted = filePointer + 1
                if (wanted > MAX_HEADER) throw IOException("too far into a stream without byte ranges")
                if (kept.size() < wanted) {
                    val buffer = ByteArray(BLOCK)
                    while (kept.size() < minOf(filePointer + count, MAX_HEADER)) {
                        checkTime()
                        val n = stream.read(buffer)
                        if (n < 0) break
                        kept.write(buffer, 0, n)
                    }
                    keptBytes = kept.toByteArray()
                }
                keptBytes to 0L
            } else {
                if (filePointer < blockStart || filePointer >= blockStart + block.size) fetch(filePointer)
                block to blockStart
            }
            val offset = (filePointer - from).toInt()
            if (offset >= data.size) return -1
            val n = minOf(count, data.size - offset)
            data.copyInto(into, at, offset, offset + n)
            filePointer += n
            return n
        }

        private fun checkTime() = read.check()

        private fun fetch(position: Long) {
            checkTime()
            if (++requests > MAX_REQUESTS) throw IOException("too many requests")
            val left = ((read.deadlineNanos() - System.nanoTime()) / 1_000_000).toInt().coerceAtLeast(1)
            val c = URI(address).toURL().openConnection() as HttpURLConnection
            read.track(c)
            c.connectTimeout = left
            c.readTimeout = left
            c.setRequestProperty("Range", "bytes=$position-${position + BLOCK - 1}")
            c.setRequestProperty("Accept-Encoding", "identity")
            val code = c.responseCode
            address = c.url.toString()
            if (code == 200 && position == 0L) {
                connection = c
                whole = c.inputStream
                total = c.contentLengthLong.takeIf { it >= 0 } ?: Long.MAX_VALUE
                return
            }
            val range = c.getHeaderField("Content-Range")?.let { Regex("""bytes (\d+)-\d+/(\d+|\*)""").matchEntire(it.trim()) }
            if (code != 206 || range == null || range.groupValues[1].toLong() != position) {
                c.disconnect()
                throw IOException("no byte range ($code)")
            }
            total = range.groupValues[2].toLongOrNull() ?: Long.MAX_VALUE
            val bytes = ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buffer = ByteArray(8 * 1024)
                while (bytes.size() < BLOCK) {
                    checkTime()
                    val n = input.read(buffer, 0, minOf(buffer.size, BLOCK - bytes.size()))
                    if (n < 0) break
                    bytes.write(buffer, 0, n)
                }
            }
            blockStart = position
            block = bytes.toByteArray()
        }

        override fun close() {
            connection?.disconnect()
        }

        private companion object {
            const val BLOCK = 64 * 1024
            const val MAX_REQUESTS = 40
            const val MAX_HEADER = 4L shl 20
        }
    }
}
