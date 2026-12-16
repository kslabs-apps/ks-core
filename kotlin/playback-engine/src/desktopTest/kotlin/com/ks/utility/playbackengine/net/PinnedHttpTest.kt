package com.ks.utility.playbackengine.net

import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.ServerPin
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A local server with its own self-signed key, made for the test; [requests] are the paths it was asked for. */
class TestHttpsServer : AutoCloseable {
    val requests = CopyOnWriteArrayList<String>()
    val pin: ServerPin
    private val server: HttpsServer
    val base: String

    init {
        val folder = Files.createTempDirectory("pin").toFile()
        val store = File(folder, "server.p12")
        val password = "test-only-password"
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val made = ProcessBuilder(
            keytool, "-genkeypair", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=test", "-validity", "2",
            "-alias", "s", "-keystore", store.path, "-storetype", "PKCS12", "-storepass", password,
        ).redirectErrorStream(true).start()
        check(made.waitFor() == 0) { made.inputStream.bufferedReader().readText() }
        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, password.toCharArray()) } }
        folder.deleteRecursively()
        pin = serverPinOf(keys.getCertificate("s"))
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password.toCharArray()) }
        val tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(tls)
        // A player holds one request open while it makes the next (a seek).
        server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        base = "https://127.0.0.1:${server.address.port}"
        handle("/file") { exchange ->
            val body = "0123456789".toByteArray()
            val from = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toInt()
            val part = body.copyOfRange(from ?: 0, body.size)
            if (from != null) exchange.responseHeaders.add("Content-Range", "bytes $from-${body.size - 1}/${body.size}")
            exchange.sendResponseHeaders(if (from == null) 200 else 206, part.size.toLong())
            exchange.responseBody.use { it.write(part) }
        }
        handle("/denied") { it.sendResponseHeaders(403, -1); it.close() }
        server.start()
    }

    fun handle(path: String, answer: (com.sun.net.httpserver.HttpExchange) -> Unit) {
        server.createContext(path) { exchange ->
            requests += exchange.requestURI.path
            answer(exchange)
        }
    }

    fun redirect(path: String, to: String) = handle(path) {
        it.responseHeaders.add("Location", to)
        it.sendResponseHeaders(302, -1)
        it.close()
    }

    override fun close() = server.stop(0)
}

class PinnedHttpTest {
    private val server = TestHttpsServer()
    private val other = TestHttpsServer()

    @AfterTest fun close() {
        server.close()
        other.close()
    }

    private fun PinnedHttp.text(url: String, headers: Map<String, String> = emptyMap()) =
        get(url, headers).inputStream.use { it.readBytes().decodeToString() }

    @Test fun readsWholeAndByRangeWithThePinnedKey() {
        val http = PinnedHttp(setOf(server.pin))
        assertEquals("0123456789", http.text("${server.base}/file"))
        assertEquals("789", http.text("${server.base}/file", mapOf("Range" to "bytes=7-")))
    }

    @Test fun refusesAnotherKeyBeforeSendingTheRequest() {
        val http = PinnedHttp(setOf(other.pin))
        repeat(2) { assertFailsWith<UntrustedServerException> { http.get("${server.base}/file") } }
        assertTrue(server.requests.isEmpty(), "the server received ${server.requests}")
    }

    @Test fun acceptsEitherOfTwoPinsDuringAKeyChange() {
        val http = PinnedHttp(setOf(server.pin, other.pin))
        assertEquals("0123456789", http.text("${server.base}/file"))
        assertEquals("0123456789", http.text("${other.base}/file"))
    }

    @Test fun aConnectionOpenedForOnePinIsNotUsedForAnother() {
        assertEquals("0123456789", PinnedHttp(setOf(server.pin)).text("${server.base}/file"))
        assertFailsWith<UntrustedServerException> { PinnedHttp(setOf(other.pin)).get("${server.base}/file") }
        assertEquals(1, server.requests.size)
    }

    @Test fun checksEveryRedirect() {
        server.redirect("/same", "/file")
        server.redirect("/away", "${other.base}/file")
        val http = PinnedHttp(setOf(server.pin))
        assertEquals("0123456789", http.text("${server.base}/same"))
        assertFailsWith<UntrustedServerException> { http.get("${server.base}/away") }
        assertTrue(other.requests.isEmpty(), "the other server received ${other.requests}")
    }

    @Test fun refusesPlainHttpAlsoAsARedirect() {
        val plain = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var asked = 0
        plain.createContext("/") { asked++; it.sendResponseHeaders(200, -1); it.close() }
        plain.start()
        try {
            val url = "http://127.0.0.1:${plain.address.port}/file"
            server.redirect("/down", url)
            val http = PinnedHttp(setOf(server.pin))
            assertFailsWith<UntrustedServerException> { http.get(url) }
            assertFailsWith<UntrustedServerException> { http.get("${server.base}/down") }
            assertEquals(0, asked)
        } finally {
            plain.stop(0)
        }
    }

    @Test fun classifiesWhyAStreamFailed() {
        // A self-signed key no authority vouches for.
        assertEquals(PlayerError.Untrusted, classifyStreamFailure("${server.base}/file", played = false))
        val plain = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        plain.createContext("/denied") { it.sendResponseHeaders(401, -1); it.close() }
        plain.createContext("/odd") { it.sendResponseHeaders(200, 3); it.responseBody.use { b -> b.write("abc".toByteArray()) } }
        plain.start()
        val base = "http://127.0.0.1:${plain.address.port}"
        try {
            assertEquals(PlayerError.Unauthorized, classifyStreamFailure("$base/denied", played = false))
            assertEquals(PlayerError.Unsupported, classifyStreamFailure("$base/odd", played = false))
            assertEquals(PlayerError.Playback, classifyStreamFailure("$base/odd", played = true))
            assertEquals(PlayerError.CannotOpen, classifyStreamFailure("$base/missing", played = false))
        } finally {
            plain.stop(0)
        }
        assertEquals(PlayerError.Network, classifyStreamFailure("$base/odd", played = false))
    }

    @Test fun hostHeadersGoWithEveryRequestAndRedirect() {
        val seen = CopyOnWriteArrayList<String?>()
        server.handle("/auth") {
            seen += it.requestHeaders.getFirst("Authorization")
            it.responseHeaders.add("Location", "/auth2")
            it.sendResponseHeaders(302, -1)
            it.close()
        }
        server.handle("/auth2") {
            seen += it.requestHeaders.getFirst("Authorization")
            it.sendResponseHeaders(200, -1)
            it.close()
        }
        PinnedHttp(setOf(server.pin)).get("${server.base}/auth", mapOf("Authorization" to "Bearer test")).disconnect()
        assertEquals(listOf<String?>("Bearer test", "Bearer test"), seen.toList())
    }

    @Test fun headersNeedPinsAndStayOutOfLogs() {
        val headers = mapOf("Authorization" to "Bearer test")
        assertFailsWith<IllegalArgumentException> { MediaRef("https://host/a.mp4", "a", headers = headers) }
        val text = MediaRef("https://host/a.mp4", "a", setOf(server.pin), headers).toString()
        assertTrue("Authorization" in text && "Bearer" !in text, text)
    }

    @Test fun aPinIsSixtyFourHexDigits() {
        val hex = "ab".repeat(32)
        assertEquals(ServerPin(hex), ServerPin("AB:".repeat(32).removeSuffix(":")))
        assertFailsWith<IllegalArgumentException> { ServerPin("abcd") }
        assertFailsWith<IllegalArgumentException> { ServerPin("zz".repeat(32)) }
    }
}
