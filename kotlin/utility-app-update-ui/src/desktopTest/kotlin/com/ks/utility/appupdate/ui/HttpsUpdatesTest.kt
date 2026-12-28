package com.ks.utility.appupdate.ui

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HttpsUpdatesTest {
    private class Answer(val code: Int, val body: String = "", val headers: Map<String, String> = emptyMap())

    private val asked = mutableListOf<String>()
    private fun client(answers: Map<String, Answer>) = HttpsUpdates { uri ->
        asked += uri.toString()
        val a = answers[uri.toString()] ?: error("unexpected: $uri")
        object : HttpURLConnection(URI("https://x.test").toURL()) {
            override fun connect() {}
            override fun disconnect() {}
            override fun usingProxy() = false
            override fun getResponseCode() = a.code
            override fun getInputStream() = a.body.byteInputStream()
            override fun getHeaderField(name: String) = a.headers[name]
        }
    }

    @Test fun readsTheBodyAndTheETag() {
        val answer = client(mapOf("https://a.test/m" to Answer(200, "body", mapOf("ETag" to "\"1\"")))).get("https://a.test/m", emptyMap(), 4)
        assertEquals(listOf("body", "\"1\""), listOf(answer.body.decodeToString(), answer.etag))
    }

    @Test fun aTooLargeAnswerAndAnotherStatusGiveNoBody() {
        val c = client(mapOf("https://a.test/m" to Answer(200, "12345"), "https://a.test/n" to Answer(304)))
        assertFailsWith<IOException> { c.get("https://a.test/m", emptyMap(), 4) }
        assertEquals(304 to 0, c.get("https://a.test/n", emptyMap(), 4).let { it.status to it.body.size })
    }

    @Test fun followsRedirectsToHttpsOnlyAndNotForever() {
        val to = File.createTempFile("ks-update", ".apk")
        fun hop(url: String) = Answer(302, headers = mapOf("Location" to url))
        client(mapOf("https://a.test/f" to hop("https://b.test/f"), "https://b.test/f" to Answer(200, "file"))).download("https://a.test/f", to) { _, _ -> }
        assertEquals("file", to.readText())
        assertFailsWith<IOException> { client(mapOf("https://a.test/f" to hop("http://b.test/f"))).download("https://a.test/f", to) { _, _ -> } }
        assertFailsWith<IOException> { client(emptyMap()).get("http://a.test/f", emptyMap(), 4) }
        asked.clear()
        assertFailsWith<IOException> { client(mapOf("https://a.test/f" to hop("/f"))).download("https://a.test/f", to) { _, _ -> } }
        assertEquals(5, asked.size)
        to.delete()
    }

    @Test fun aDownloadThatEndsEarlyFails() {
        val to = File.createTempFile("ks-update", ".apk")
        assertFailsWith<IOException> {
            client(mapOf("https://a.test/f" to Answer(200, "half", mapOf("Content-Length" to "8")))).download("https://a.test/f", to) { _, _ -> }
        }
        to.delete()
    }

    @Test fun parseContentRangeValidatesFormatAndBounds() {
        assertEquals(HttpsUpdates.ContentRange(10, 99, 100), HttpsUpdates.parseContentRange("bytes 10-99/100"))
        assertEquals(HttpsUpdates.ContentRange(0, 9, null), HttpsUpdates.parseContentRange("BYTES 0-9/*"))
        assertEquals(null, HttpsUpdates.parseContentRange(null))
        assertEquals(null, HttpsUpdates.parseContentRange("items 0-9/10"))
        assertEquals(null, HttpsUpdates.parseContentRange("bytes 10-5/100"))
        assertEquals(null, HttpsUpdates.parseContentRange("bytes 0-100/100"))
        assertEquals(null, HttpsUpdates.parseContentRange("bytes */100"))
    }
}
