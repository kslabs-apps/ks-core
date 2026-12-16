package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test

/**
 * The measurements of AST-042 and AST-047 on the real libVLC, from this computer: no device and
 * no window. It runs only when asked, and prints one `OPEN ...` or `POLL ...` line per sample
 * (and appends them to the file named by KS_HARNESS_OUT), so the same test runs on the code
 * before and after a change and the raw runs are kept (scripts/playback-open-harness.sh).
 *
 *  - KS_REAL_VLC=<folder with lib/ and plugins/>   KS_FIXTURES=<folder>   (both needed)
 *  - KS_HARNESS=open   time from `open()` to the first picture, over a local server with a delay
 *  - KS_HARNESS=poll   libVLC calls per second in each state, and the time the track lists take
 *  - KS_HARNESS_RUNS (default 5), KS_HARNESS_DELAYS_MS (default `0,150`), KS_HARNESS_ONLY=<name part>
 *
 * Fixtures (`tools/playback-fixtures.sh` makes them with ffmpeg): sdr-faststart.mp4, sdr-moovend.mp4,
 * hdr10.mkv, hdr10.mp4, hls-sdr/index.m3u8 (MPEG-TS), hls-hdr/index.m3u8 (fMP4).
 */
class RealVlcHarnessTest {
    private val vlcDir = System.getenv("KS_REAL_VLC")?.let(::File)
    private val fixtures = System.getenv("KS_FIXTURES")?.let(::File)
    private val mode = System.getenv("KS_HARNESS")
    private val runs = System.getenv("KS_HARNESS_RUNS")?.toIntOrNull() ?: 5
    private val delays = (System.getenv("KS_HARNESS_DELAYS_MS") ?: "0,150").split(',').map { it.trim().toLong() }
    private val only = System.getenv("KS_HARNESS_ONLY")
    private val out = System.getenv("KS_HARNESS_OUT")?.let(::File)

    private fun emit(line: String) {
        println(line)
        out?.appendText(line + "\n")
    }

    /** libVLC with every call counted and timed, by name. */
    private class Counted(real: LibVlc) {
        val calls = ConcurrentHashMap<String, AtomicLong>()
        val nanos = ConcurrentHashMap<String, AtomicLong>()
        val lib: LibVlc = Proxy.newProxyInstance(LibVlc::class.java.classLoader, arrayOf(LibVlc::class.java)) { _, method, args ->
            val start = System.nanoTime()
            try {
                method.invoke(real, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            } finally {
                calls.computeIfAbsent(method.name) { AtomicLong() }.incrementAndGet()
                nanos.computeIfAbsent(method.name) { AtomicLong() }.addAndGet(System.nanoTime() - start)
            }
        } as LibVlc
        fun count(name: String) = calls[name]?.get() ?: 0L
        fun ms(name: String) = (nanos[name]?.get() ?: 0L) / 1e6
    }

    /** Serves [root] over http on this computer with byte ranges, and [delayMs] before every answer. */
    private class Fixtures(private val root: File) : AutoCloseable {
        @Volatile var delayMs = 0L
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 0).apply {
            executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
            createContext("/") { ex -> serve(ex) }
            start()
        }
        val base get() = "http://127.0.0.1:${server.address.port}"

        private fun serve(ex: HttpExchange) {
            runCatching {
                val file = File(root, ex.requestURI.path.removePrefix("/"))
                val range = ex.requestHeaders.getFirst("Range")
                requests += "${ex.requestURI.path} ${range ?: "-"}"
                if (delayMs > 0) Thread.sleep(delayMs)
                if (!file.isFile) { ex.sendResponseHeaders(404, -1); return }
                val size = file.length()
                val wanted = range?.removePrefix("bytes=")?.split('-')
                val from = wanted?.get(0)?.toLongOrNull() ?: 0L
                val to = wanted?.getOrNull(1)?.toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                if (wanted != null) {
                    ex.responseHeaders.add("Content-Range", "bytes $from-$to/$size")
                    ex.sendResponseHeaders(206, to - from + 1)
                } else {
                    ex.sendResponseHeaders(200, size)
                }
                java.io.RandomAccessFile(file, "r").use { f ->
                    f.seek(from)
                    val buffer = ByteArray(64 * 1024)
                    var left = to - from + 1
                    while (left > 0) {
                        val n = f.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (n < 0) break
                        ex.responseBody.write(buffer, 0, n)
                        left -= n
                    }
                }
            }
            runCatching { ex.responseBody.close() }
            ex.close()
        }

        override fun close() = server.stop(0)
    }

    private class Scenario(val name: String, val path: String, val hdr: Boolean)

    private val scenarios = listOf(
        Scenario("mp4-faststart-sdr", "sdr-faststart.mp4", hdr = false),
        Scenario("mp4-moovend-sdr", "sdr-moovend.mp4", hdr = false),
        Scenario("mkv-hdr10", "hdr10.mkv", hdr = true),
        Scenario("mp4-hdr10", "hdr10.mp4", hdr = true),
        Scenario("hls-ts-sdr", "hls-sdr/index.m3u8", hdr = false),
        Scenario("hls-fmp4-hdr10", "hls-hdr/index.m3u8", hdr = true),
    )

    private fun engineOrNull(): Pair<VlcPlayerEngine, Counted>? {
        val dir = vlcDir ?: return null
        if (!dir.isDirectory || fixtures?.isDirectory != true) return null
        val location = VlcLocation(File(dir, "lib"), File(dir, "plugins"))
        val real = VlcLoader.load(listOf(location)) ?: return null
        val counted = Counted(real.lib)
        return VlcPlayerEngine.of(LoadedVlc(counted.lib, real.version, location)) to counted
    }

    private fun waitFor(ms: Long, test: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            if (test()) return true
            Thread.sleep(1)
        }
        return test()
    }

    @Test fun measure() {
        if (mode == null) return println("Skipped: KS_HARNESS not set")
        val (engine, counted) = engineOrNull() ?: return println("Skipped: KS_REAL_VLC or KS_FIXTURES missing")
        try {
            engine.setMuted(true)
            engine.setVolume(0)
            when (mode) {
                "open" -> open(engine)
                "poll" -> poll(engine, counted)
                else -> error("unknown KS_HARNESS $mode")
            }
        } finally {
            engine.release()
        }
    }

    private fun open(engine: VlcPlayerEngine) {
        Fixtures(fixtures!!).use { server ->
            for (s in scenarios.filter { only == null || only in it.name }) for (delay in delays) {
                server.delayMs = delay
                // One open that is not counted: libVLC's own first start-up (plugin scan) is not the stream's.
                openOnce(engine, server, scenarios.first(), 0)
                for (i in 1..runs) {
                    val r = openOnce(engine, server, s, i)
                    emit("OPEN scenario=${s.name} delayMs=$delay run=$i firstFrameMs=${r.firstFrameMs} playingMs=${r.playingMs} hdrFirstFrame=${r.hdr} expectedHdr=${s.hdr} requests=${r.requests}")
                }
            }
        }
    }

    private class Open(val firstFrameMs: Long, val playingMs: Long, val hdr: Boolean?, val requests: Int)

    private fun openOnce(engine: VlcPlayerEngine, server: Fixtures, s: Scenario, run: Int): Open {
        engine.stop()
        waitFor(3_000) { engine.state.value.status == PlaybackStatus.Idle }
        Thread.sleep(300)
        server.requests.clear()
        val base = engine.frames.version.longValue
        val t0 = System.nanoTime()
        engine.open(MediaRef("${server.base}/${s.path}", "harness $run"))
        var playingAt = -1L
        val got = waitFor(40_000) {
            if (playingAt < 0 && engine.state.value.status == PlaybackStatus.Playing) playingAt = System.nanoTime()
            // The surface draws the newest frame whenever the version changes: asking for it stands for the first presented frame.
            engine.frames.version.longValue > base && engine.frames.frameToDraw() != null
        }
        val t1 = System.nanoTime()
        val colour = engine.frames.frameToDraw()?.layout?.colour
        return Open(
            firstFrameMs = if (got) (t1 - t0) / 1_000_000 else -1,
            playingMs = if (playingAt > 0) (playingAt - t0) / 1_000_000 else -1,
            hdr = colour?.isHdr,
            requests = server.requests.size,
        )
    }

    private fun poll(engine: VlcPlayerEngine, counted: Counted) {
        val file = File(fixtures!!, "sdr-faststart.mp4")
        val windowMs = 10_000L
        fun window(state: String) {
            val before = counted.calls.mapValues { it.value.get() }
            val beforeNanos = counted.nanos.mapValues { it.value.get() }
            val cpu = (java.lang.management.ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).processCpuTime
            val t0 = System.nanoTime()
            Thread.sleep(windowMs)
            val wall = System.nanoTime() - t0
            fun d(name: String) = (counted.calls[name]?.get() ?: 0L) - (before[name] ?: 0L)
            fun ms(name: String) = ((counted.nanos[name]?.get() ?: 0L) - (beforeNanos[name] ?: 0L)) / 1e6
            val cpuUsed = (java.lang.management.ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).processCpuTime - cpu
            val perSecond = 1e9 / wall
            emit(
                "POLL state=$state windowS=${windowMs / 1000} getState=${d("libvlc_media_player_get_state")} " +
                    "getTime=${d("libvlc_media_player_get_time")} audioTrackLists=${d("libvlc_audio_get_track_description")} " +
                    "subtitleTrackLists=${d("libvlc_video_get_spu_description")} mediaTracks=${d("libvlc_media_tracks_get")} chapterLists=${d("libvlc_media_player_get_full_chapter_descriptions")} " +
                    "enumerationMs=${"%.2f".format(ms("libvlc_audio_get_track_description") + ms("libvlc_video_get_spu_description") + ms("libvlc_media_tracks_get") + ms("libvlc_media_player_get_full_chapter_descriptions"))} " +
                    "cpuPercentOfOneCore=${"%.2f".format(cpuUsed * perSecond / 1e9 * 100)}",
            )
        }
        for (run in 1..runs.coerceAtMost(3)) {
            emit("POLL run=$run")
            // The engine keeps polling for a few seconds after a call or an event, so a state is measured once it has settled.
            Thread.sleep(4_000)
            window("idle-no-media")
            engine.open(MediaRef(file.toURI().toString(), "poll"))
            waitFor(20_000) { engine.state.value.status == PlaybackStatus.Playing && engine.state.value.audioTracks.size >= 2 }
            window("playing")
            engine.pause()
            waitFor(5_000) { engine.state.value.status == PlaybackStatus.Paused }
            Thread.sleep(4_000)
            window("paused")
            engine.seekTo(engine.state.value.durationMs - 300)
            engine.play()
            waitFor(20_000) { engine.state.value.status == PlaybackStatus.Ended }
            Thread.sleep(4_000)
            window("ended")
            engine.stop()
            waitFor(3_000) { engine.state.value.status == PlaybackStatus.Idle }
            Thread.sleep(500)
        }
    }
}
