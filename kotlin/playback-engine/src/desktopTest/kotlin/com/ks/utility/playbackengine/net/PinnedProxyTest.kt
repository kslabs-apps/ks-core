package com.ks.utility.playbackengine.net

import com.ks.utility.playbackengine.player.PlayerError
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PinnedProxyTest {
    private val server = TestHttpsServer()
    private val other = TestHttpsServer()
    private val proxy = PinnedProxy(setOf(server.pin))

    @AfterTest fun close() {
        proxy.close()
        server.close()
        other.close()
    }

    private class Answer(val code: Int, val body: String, val range: String?)

    private fun ask(address: String, range: String? = null): Answer {
        val c = URL(address).openConnection() as HttpURLConnection
        range?.let { c.setRequestProperty("Range", it) }
        c.connectTimeout = 5_000
        c.readTimeout = 5_000
        val code = c.responseCode
        val body = if (code < 400) c.inputStream.use { it.readBytes().decodeToString() } else ""
        return Answer(code, body, c.getHeaderField("Content-Range"))
    }

    @Test fun listensOnThisComputerOnly() {
        assertEquals("127.0.0.1", proxy.boundAddress.hostAddress)
        assertTrue(proxy.address("${server.base}/file").startsWith("http://127.0.0.1:${proxy.port}/"))
    }

    @Test fun passesTheWholeFileAndRangesOn() {
        val local = proxy.address("${server.base}/file")
        assertEquals("0123456789", ask(local).body)
        val part = ask(local, "bytes=6-")
        assertEquals(206, part.code)
        assertEquals("6789", part.body)
        assertEquals("bytes 6-9/10", part.range)
        // Seeking back.
        assertEquals("23456789", ask(local, "bytes=2-").body)
        assertNull(proxy.failure)
    }

    @Test fun refusesAnotherKeyOnTheFirstAndLaterRequests() {
        val local = proxy.address("${other.base}/file")
        repeat(3) { assertEquals(502, ask(local).code) }
        assertEquals(502, ask(local, "bytes=5-").code)
        assertEquals(PlayerError.Untrusted, proxy.failure)
        assertTrue(other.requests.isEmpty(), "the other server received ${other.requests}")
    }

    @Test fun servesNothingWithoutItsSecret() {
        val local = proxy.address("${server.base}/file")
        val secret = local.removePrefix("http://127.0.0.1:${proxy.port}/").substringBefore('/')
        assertEquals(32, secret.length)
        val base = "http://127.0.0.1:${proxy.port}"
        listOf("$base/", "$base/1/file", "$base/${"0".repeat(32)}/1/file", local.replace(secret, secret.dropLast(1)), local.replace(secret, secret + "0"))
            .forEach { assertEquals(403, ask(it).code, it) }
        // With the secret, still only the addresses it was given.
        assertEquals(404, ask("$base/$secret/99/file").code)
        assertEquals(404, ask("$base/$secret/${server.base}/file").code)
        assertTrue(server.requests.isEmpty(), "the server received ${server.requests}")
        // Each proxy has its own secret.
        PinnedProxy(setOf(server.pin)).use { second ->
            assertFalse(second.address("${server.base}/file").contains(secret))
        }
    }

    @Test fun playlistsComeBackThroughItWithEverySegmentAndKey() {
        server.handle("/hls/index.m3u8") { exchange ->
            val text = listOf(
                "#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin?token=secret\"",
                "#EXTINF:4,", "seg0.ts", "#EXTINF:4,", "${server.base}/hls/seg1.ts?token=secret", "#EXTINF:4,", "${other.base}/file", "#EXT-X-ENDLIST",
            ).joinToString("\r\n").toByteArray()
            exchange.sendResponseHeaders(200, text.size.toLong())
            exchange.responseBody.use { it.write(text) }
        }
        listOf("seg0.ts", "seg1.ts", "key.bin").forEach { name ->
            server.handle("/hls/$name") { it.sendResponseHeaders(200, name.length.toLong()); it.responseBody.use { b -> b.write(name.toByteArray()) } }
        }
        // libVLC asks for everything from the first byte.
        val playlist = ask(proxy.address("${server.base}/hls/index.m3u8"), "bytes=0-")
        assertEquals(200, playlist.code)
        assertFalse("token" in playlist.body || server.base in playlist.body || other.base in playlist.body, playlist.body)
        val local = "http://127.0.0.1:${proxy.port}/"
        val segments = playlist.body.lines().filter { it.startsWith(local) }
        assertEquals(3, segments.size, playlist.body)
        val key = playlist.body.substringAfter("URI=\"").substringBefore('"')
        assertEquals("key.bin", ask(key).body)
        assertEquals("seg0.ts", ask(segments[0]).body)
        assertEquals("seg1.ts", ask(segments[1]).body)
        // A segment on a server without a pinned key is refused there too.
        assertEquals(502, ask(segments[2]).code)
        assertTrue(other.requests.isEmpty())
        assertEquals(PlayerError.Untrusted, proxy.failure)
    }

    @Test fun sendsTheHostsHeadersAndReportsRefusal() {
        val seen = CopyOnWriteArrayList<String?>()
        server.handle("/auth") { exchange ->
            val given = exchange.requestHeaders.getFirst("Authorization")
            seen += given
            exchange.sendResponseHeaders(if (given == "test") 200 else 401, -1)
            exchange.close()
        }
        PinnedProxy(setOf(server.pin), mapOf("Authorization" to "test")).use {
            assertEquals(200, ask(it.address("${server.base}/auth")).code)
        }
        assertEquals(401, ask(proxy.address("${server.base}/auth")).code)
        assertEquals(PlayerError.Unauthorized, proxy.failure)
        assertEquals(listOf("test", null), seen.toList())
    }

    @Test fun anUnreachableServerIsANetworkFailure() {
        val local = proxy.address("https://127.0.0.1:1/file")
        assertEquals(502, ask(local).code)
        assertEquals(PlayerError.Network, proxy.failure)
    }

    @Test fun closingEndsIt() {
        val local = proxy.address("${server.base}/file")
        assertEquals("0123456789", ask(local).body)
        val waiting = Socket("127.0.0.1", proxy.port)
        proxy.close()
        waiting.use { s ->
            s.soTimeout = 3_000
            // An open connection is dropped rather than served.
            assertTrue(runCatching { s.getInputStream().read() }.getOrDefault(-1) == -1)
        }
        assertFailsWith<IOException> { ask(local) }
    }
}
