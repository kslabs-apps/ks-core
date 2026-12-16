package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.net.TestHttpsServer
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.ServerPin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The bundled libVLC playing pinned https media through the local route, from a server on this
 * computer. Runs with JAIPLAYER_TEST_MEDIA (a video of at least 60 s); with JAIPLAYER_TEST_HLS=
 * <folder with index.m3u8> it plays that playlist too. Skipped otherwise.
 */
class VlcPinnedPlaybackTest {
    private val vlcDir = System.getenv("JAIPLAYER_TEST_VLC")?.let(::File)
        ?: File("../../desktop/mac/build/vlc-resources/common/vlc").absoluteFile
    private val media = System.getenv("JAIPLAYER_TEST_MEDIA")?.let(::File)
    private val hls = System.getenv("JAIPLAYER_TEST_HLS")?.let(::File)

    /** Serves [file] at [path], with byte ranges; [ranges] collects the ones asked for. */
    private fun TestHttpsServer.file(path: String, file: File, ranges: MutableList<Long>) = handle(path) { exchange ->
        if (exchange.requestHeaders.getFirst("Authorization") != "test") {
            exchange.sendResponseHeaders(401, -1)
            exchange.close()
            return@handle
        }
        val from = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toLong()
        val start = from ?: 0
        synchronized(ranges) { ranges += start }
        if (from != null) exchange.responseHeaders.add("Content-Range", "bytes $start-${file.length() - 1}/${file.length()}")
        exchange.sendResponseHeaders(if (from == null) 200 else 206, file.length() - start)
        try {
            RandomAccessFile(file, "r").use { input ->
                input.seek(start)
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    exchange.responseBody.write(buffer, 0, read)
                }
            }
            exchange.responseBody.close()
        } catch (e: IOException) {
            exchange.close() // The player moved elsewhere.
        }
    }

    @Test fun playsSeeksAndRefusesWithTheBundledPlayer(): Unit = runBlocking {
        if (!vlcDir.isDirectory || media?.isFile != true) return@runBlocking println("Skipped: VLC or JAIPLAYER_TEST_MEDIA missing")
        val engine = VlcPlayerEngine.create(listOf(VlcLocation(File(vlcDir, "lib"), File(vlcDir, "plugins"))), listOf("--codec=avcodec,all", "--avcodec-hw=none"))
        suspend fun await(what: String, test: (PlaybackState) -> Boolean) =
            runCatching { withTimeout(30_000) { engine.state.first(test) } }.getOrElse { error("Timed out waiting for $what; state: ${engine.state.value}") }
        val auth = mapOf("Authorization" to "test")
        try {
            TestHttpsServer().use { server ->
                val ranges = mutableListOf<Long>()
                server.file("/film/${media.name.replace(' ', '_')}", media, ranges)
                val url = "${server.base}/film/${media.name.replace(' ', '_')}"
                engine.open(MediaRef(url, "film", setOf(server.pin), auth))
                await("playing") { it.status == PlaybackStatus.Playing && it.positionMs > 1_000 && it.durationMs > 60_000 && it.hasVideo }
                engine.seekTo(50_000)
                await("seek forward") { it.status == PlaybackStatus.Playing && it.positionMs in 50_500..60_000 }
                engine.seekTo(5_000)
                await("seek back") { it.status == PlaybackStatus.Playing && it.positionMs in 5_500..15_000 }
                assertTrue(synchronized(ranges) { ranges.any { it > 0 } }, "no byte range was asked for: $ranges")

                val before = server.requests.size
                engine.open(MediaRef(url, "wrong key", setOf(ServerPin("0".repeat(64))), auth))
                assertEquals(PlayerError.Untrusted, await("refusal") { it.media?.title == "wrong key" && it.status == PlaybackStatus.Error }.error)
                assertEquals(before, server.requests.size, "requests reached the server under a wrong pin")

                if (hls?.isDirectory == true) {
                    val segments = mutableListOf<Long>()
                    hls.listFiles()!!.forEach { server.file("/hls/${it.name}", it, segments) }
                    engine.open(MediaRef("${server.base}/hls/index.m3u8", "hls", setOf(server.pin), auth))
                    await("HLS playing") { it.media?.title == "hls" && it.status == PlaybackStatus.Playing && it.positionMs > 1_000 && it.durationMs > 30_000 }
                    engine.seekTo(30_000)
                    await("HLS seek") { it.status == PlaybackStatus.Playing && it.positionMs in 30_500..45_000 }
                    println("HLS played through ${server.requests.count { it.startsWith("/hls/") }} requests")
                } else {
                    println("HLS not checked: JAIPLAYER_TEST_HLS missing")
                }
                engine.stop()
            }
        } finally {
            engine.release()
        }
    }
}
