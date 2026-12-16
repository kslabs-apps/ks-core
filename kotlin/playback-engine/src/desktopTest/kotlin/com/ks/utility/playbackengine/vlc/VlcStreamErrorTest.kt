package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.net.TestHttpsServer
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.ServerPin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The error codes of failed streams (specs/playback-contract.md), with the bundled libVLC; skipped without it. */
class VlcStreamErrorTest {
    private val vlcDir = System.getenv("JAIPLAYER_TEST_VLC")?.let(::File)
        ?: File("../../desktop/mac/build/vlc-resources/common/vlc").absoluteFile

    @Test fun reportsWhyAStreamFailed(): Unit = runBlocking {
        if (!vlcDir.isDirectory) return@runBlocking println("Skipped: no bundled VLC")
        val engine = VlcPlayerEngine.create(listOf(VlcLocation(File(vlcDir, "lib"), File(vlcDir, "plugins"))), emptyList())
        suspend fun errorOf(media: MediaRef): PlayerError? {
            engine.open(media)
            return withTimeout(30_000) { engine.state.first { it.media == media && it.status == PlaybackStatus.Error } }.error
        }
        try {
            TestHttpsServer().use { server ->
                // A key no authority vouches for: libVLC refuses it before asking for anything.
                assertEquals(PlayerError.Untrusted, errorOf(MediaRef("${server.base}/file", "self-signed")))
                assertTrue(server.requests.isEmpty(), "an untrusted server received ${server.requests}")
                // Pinned to another key: refused without a single request, however often.
                val wrong = setOf(ServerPin("0".repeat(64)))
                repeat(2) { assertEquals(PlayerError.Untrusted, errorOf(MediaRef("${server.base}/file", "wrong pin $it", wrong))) }
                assertTrue(server.requests.isEmpty())
                // The right key reaches the server; what it sends here is no film.
                assertEquals(PlayerError.Unsupported, errorOf(MediaRef("${server.base}/file", "not a film", setOf(server.pin))))
                assertTrue(server.requests.isNotEmpty())
                assertEquals(PlayerError.Unauthorized, errorOf(MediaRef("${server.base}/denied", "denied", setOf(server.pin))))
            }
            val closed = ServerSocket(0).use { it.localPort }
            assertEquals(PlayerError.Network, errorOf(MediaRef("http://127.0.0.1:$closed/film.mp4", "nobody there")))
        } finally {
            engine.release()
        }
    }
}
