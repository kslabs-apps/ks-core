package com.ks.utility.appupdate.ui

import com.ks.utility.appupdate.GitHubRepo
import com.ks.utility.appupdate.UpdateAnswer
import com.ks.utility.appupdate.UpdateEngine
import com.ks.utility.appupdate.UpdateManifest
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.UpdateStore
import com.sun.net.httpserver.HttpServer
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The real HTTP client and the engine against a server on 127.0.0.1 (D73): `200`, `304`, `403` and `429`,
 * the CDN copy after a failed manifest, and never a request to the internet. The two public addresses are
 * sent to the local server, which tells them apart by path.
 */
class LoopbackUpdatesTest {
    private class Reply(val status: Int, val body: String = "", val headers: Map<String, String> = emptyMap())

    private val replies = Collections.synchronizedMap(mutableMapOf<String, Reply>())
    private val seen = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { x ->
            seen += x.requestURI.path to x.requestHeaders.getFirst("If-None-Match")
            val r = replies[x.requestURI.path] ?: Reply(404)
            r.headers.forEach { (k, v) -> x.responseHeaders.add(k, v) }
            val bytes = r.body.toByteArray()
            x.sendResponseHeaders(r.status, if (r.status == 304 || bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty() && r.status != 304) x.responseBody.use { it.write(bytes) } else x.close()
        }
        start()
    }

    @AfterTest fun stop() = server.stop(0)

    private val http = HttpsUpdates { uri ->
        val path = when (uri.toString()) {
            UpdateManifest.URL -> "/primary"
            UpdateManifest.FALLBACK_URL -> "/cdn"
            else -> error("not a manifest address: $uri")
        }
        URI("http://127.0.0.1:${server.address.port}$path").toURL().openConnection() as HttpURLConnection
    }

    private val values = mutableMapOf<String, String>()
    private val store = object : UpdateStore {
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
    }
    private var clock = 1_000_000_000_000L
    private fun engine() = UpdateEngine(GitHubRepo.parse("kslabs-apps/demo")!!, "demo", "app", UpdatePlatform.ANDROID, "1.0.0", store, http, now = { clock })

    private val manifest = """{"schema":1,"apps":{"demo":{"app":{"android":{"version":"1.1.0","tag":"v1.1.0","asset":"demo-v1.1.0.apk"}}}}}"""

    @Test fun okThenNotChanged() {
        replies["/primary"] = Reply(200, manifest, mapOf("ETag" to "\"m1\""))
        assertEquals("1.1.0", (engine().checkNow() as UpdateAnswer.Available).offer.version)
        replies["/primary"] = Reply(304)
        assertEquals("1.1.0", (engine().checkNow() as UpdateAnswer.Available).offer.version)
        assertEquals(listOf("/primary" to null, "/primary" to "\"m1\""), seen.toList())
    }

    @Test fun aFailedManifestIsAnsweredByTheCdnCopy() {
        replies["/primary"] = Reply(503)
        replies["/cdn"] = Reply(200, manifest, mapOf("ETag" to "\"cdn\""))
        assertTrue(engine().checkNow() is UpdateAnswer.Available)
        assertEquals(listOf("/primary" to null, "/cdn" to null), seen.toList())
        assertNull(values[UpdateEngine.ETAG])
    }

    @Test fun forbiddenAndTooManyAreBusyWithTheServersWait() {
        for (status in listOf(403, 429)) {
            values.clear(); seen.clear()
            replies["/primary"] = Reply(status, "rate limit", mapOf("Retry-After" to "300"))
            replies["/cdn"] = Reply(status)
            assertEquals(UpdateAnswer.Busy(clock + 5 * 60_000), engine().checkNow(), "HTTP $status")
            assertEquals(UpdateAnswer.Busy(clock + 5 * 60_000), engine().checkNow())
            assertEquals(2, seen.size, "no request while it waits")
            assertFalse(seen.any { it.first !in setOf("/primary", "/cdn") })
        }
    }

    @Test fun twoDifferentRefusalsAreOneBusyAnswer() {
        replies["/primary"] = Reply(429)
        replies["/cdn"] = Reply(403)
        assertEquals(UpdateAnswer.Busy(clock + 2 * 60_000), engine().checkNow())
    }
}
