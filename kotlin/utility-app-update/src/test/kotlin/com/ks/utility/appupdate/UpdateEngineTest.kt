package com.ks.utility.appupdate

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val DAY = 24L * 60 * 60 * 1000
private const val MINUTE = 60L * 1000

class UpdateEngineTest {
    private val repo = GitHubRepo.parse("kslabs-apps/demo")!!
    private val folder: File = Files.createTempDirectory("ks-engine").toFile()
    private val key: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private var clock = 1_000 * DAY
    private val values = mutableMapOf<String, String>()
    private val store = object : UpdateStore {
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
    }

    /** The whole network: every request is written down; what is not answered fails the test. */
    private inner class Net : UpdateHttp {
        val asked = mutableListOf<String>()
        val headers = mutableListOf<Map<String, String>>()
        val answers = mutableMapOf<String, () -> HttpAnswer>()
        val files = mutableMapOf<String, ByteArray>()
        override fun get(url: String, headers: Map<String, String>, maxBytes: Int): HttpAnswer {
            asked += url
            this.headers += headers
            return (answers[url] ?: error("unexpected request: $url"))()
        }
        override fun download(url: String, to: File, progress: (Long, Long) -> Unit) {
            asked += url
            to.writeBytes(files[url] ?: error("unexpected download: $url"))
        }
    }
    private val net = Net()

    @AfterTest fun clean() { folder.deleteRecursively() }

    private fun engine(version: String = "1.0.0", platform: UpdatePlatform = UpdatePlatform.ANDROID) = UpdateEngine(
        repo, "demo", "app", platform, version, store, net, listOf(Base64.getEncoder().encodeToString(key.public.encoded)), now = { clock },
    )

    private fun manifest(version: String = "1.1.0", tag: String = "v$version", asset: String = "demo-v$version.apk", sha: String? = null) =
        """{"schema":1,"apps":{"demo":{"app":{"android":{"version":"$version","tag":"$tag","asset":"$asset"${sha?.let { ""","sha256":"$it"""" }.orEmpty()}}},"summary":["Sound"]}}}"""

    private fun manifestAnswers(body: String = manifest(), etag: String? = "\"a\"") {
        net.answers[UpdateManifest.URL] = { HttpAnswer(200, body.toByteArray(), etag) }
    }

    private fun offline() { net.answers[UpdateManifest.URL] = { throw IOException("offline") } }

    @Test fun offByDefaultAndThenNoRequestAtAll() {
        val e = engine()
        assertFalse(e.automatic)
        repeat(3) { assertNull(e.checkAutomatically()); clock += 30 * DAY }
        assertNull(e.known())
        assertFalse(e.showAtStart)
        assertEquals(emptyList(), net.asked)
    }

    @Test fun onAsksOnceAndThenRestsThreeDays() {
        manifestAnswers()
        val e = engine().apply { automatic = true }
        assertTrue(e.checkAutomatically() is UpdateAnswer.Available)
        assertNull(e.checkAutomatically())
        clock += 3 * DAY - 1
        assertNull(engine().checkAutomatically())
        assertEquals(1, net.asked.size)
        clock += 1
        assertTrue(engine().checkAutomatically() is UpdateAnswer.Available)
        assertEquals(listOf(UpdateManifest.URL, UpdateManifest.URL), net.asked)
    }

    @Test fun aFailedAutomaticCheckMakesNoSecondRequestAndRestsOneDay() {
        offline()
        val e = engine().apply { automatic = true }
        assertEquals(UpdateAnswer.CouldNotCheck, e.checkAutomatically())
        assertNull(values[UpdateEngine.LAST_SUCCESS])
        assertNull(engine().checkAutomatically(), "not at the next start")
        assertEquals(listOf(UpdateManifest.URL), net.asked, "no fallback by itself")
        clock += DAY
        manifestAnswers()
        assertTrue(engine().checkAutomatically() is UpdateAnswer.Available)
    }

    @Test fun notChangedCountsAsAnAnswerAndKeepsTheUpdateThatWasPutOff() {
        manifestAnswers()
        val e = engine().apply { automatic = true }
        e.checkAutomatically()
        net.answers[UpdateManifest.URL] = { HttpAnswer(304, ByteArray(0)) }
        clock += 3 * DAY
        assertEquals("1.1.0", (e.checkAutomatically() as UpdateAnswer.Available).offer.version)
        assertEquals("\"a\"", net.headers.last()["If-None-Match"])
        assertEquals(clock.toString(), values[UpdateEngine.LAST_SUCCESS])
        // After the update is installed the same answer means up to date.
        assertEquals(UpdateAnswer.UpToDate, engine("1.1.0").checkNow())
        assertNull(engine("1.1.0").known())
    }

    @Test fun noETagIsSentWithoutTheAnswerItBelongsTo() {
        values[UpdateEngine.ETAG] = "\"old\""
        manifestAnswers()
        engine().checkNow()
        assertNull(net.headers.single()["If-None-Match"])
    }

    @Test fun aPressIgnoresBothTimersAndAsksTheCdnCopyOnlyWhenTheManifestFails() {
        manifestAnswers()
        repeat(2) { assertTrue(engine().checkNow() is UpdateAnswer.Available) }
        assertEquals(2, net.asked.size)
        net.asked.clear()
        offline()
        net.answers[UpdateManifest.FALLBACK_URL] = { HttpAnswer(200, manifest("1.2.0").toByteArray(), "\"cdn\"") }
        val offer = (engine().checkNow() as UpdateAnswer.Available).offer
        assertEquals("1.2.0" to "demo-v1.2.0.apk", offer.version to offer.asset)
        assertEquals(listOf(UpdateManifest.URL, UpdateManifest.FALLBACK_URL), net.asked)
        assertNull(net.headers.last()["If-None-Match"], "the CDN copy is never asked with the primary's ETag")
        assertNull(values[UpdateEngine.ETAG], "nor is its own ETag kept")
        assertFalse(net.asked.any { "api.github.com" in it }, "GitHub's API is never asked (D73)")
        net.asked.clear()
        net.answers[UpdateManifest.FALLBACK_URL] = { HttpAnswer(503, ByteArray(0)) }
        assertEquals(UpdateAnswer.CouldNotCheck, engine().checkNow())
        assertEquals(2, net.asked.size, "never more than two")
        assertEquals("1.2.0", engine().known()?.version, "what was found before stays")
    }

    @Test fun aRateLimitIsBusyWithARisingWaitAndNoRequestDuringIt() {
        for (status in listOf(403, 429)) {
            values.clear(); net.asked.clear()
            net.answers[UpdateManifest.URL] = { HttpAnswer(status, ByteArray(0)) }
            net.answers[UpdateManifest.FALLBACK_URL] = { HttpAnswer(status, ByteArray(0)) }
            val busy = engine().checkNow()
            assertEquals(UpdateAnswer.Busy(clock + 2 * MINUTE), busy, "HTTP $status")
            assertEquals(2, net.asked.size)
            assertEquals(busy, engine().checkNow(), "pressed again: the same answer")
            assertEquals(2, net.asked.size, "and no request while it waits")
            clock += 2 * MINUTE
            assertEquals(UpdateAnswer.Busy(clock + 4 * MINUTE), engine().checkNow(), "the next wait is twice as long")
            assertEquals(4, net.asked.size)
            clock += 4 * MINUTE
            manifestAnswers()
            assertTrue(engine().checkNow() is UpdateAnswer.Available)
            assertNull(values[UpdateEngine.BUSY_UNTIL]); assertNull(values[UpdateEngine.BUSY_COUNT])
        }
    }

    @Test fun oneServerBusyAndTheOtherAnsweringIsAnAnswer() {
        net.answers[UpdateManifest.URL] = { HttpAnswer(429, ByteArray(0)) }
        net.answers[UpdateManifest.FALLBACK_URL] = { HttpAnswer(200, manifest().toByteArray()) }
        assertTrue(engine().checkNow() is UpdateAnswer.Available)
        assertNull(values[UpdateEngine.BUSY_UNTIL])
        // Busy and offline together: busy, so the person is told to wait, not that it failed.
        net.answers[UpdateManifest.FALLBACK_URL] = { throw IOException("offline") }
        assertTrue(engine().checkNow() is UpdateAnswer.Busy)
    }

    @Test fun retryAfterIsHonouredUpToAnHour() {
        net.answers[UpdateManifest.URL] = { HttpAnswer(429, ByteArray(0), retryAfterSeconds = 600) }
        net.answers[UpdateManifest.FALLBACK_URL] = { HttpAnswer(403, ByteArray(0), retryAfterSeconds = 900) }
        assertEquals(UpdateAnswer.Busy(clock + 15 * MINUTE), engine().checkNow())
        values.clear()
        net.answers[UpdateManifest.URL] = { HttpAnswer(429, ByteArray(0), retryAfterSeconds = 999_999) }
        assertEquals(UpdateAnswer.Busy(clock + 60 * MINUTE), engine().checkNow())
    }

    @Test fun theAutomaticCheckWaitsOutABusyServerSilently() {
        val e = engine().apply { automatic = true }
        net.answers[UpdateManifest.URL] = { HttpAnswer(403, ByteArray(0)) }
        assertTrue(e.checkAutomatically() is UpdateAnswer.Busy)
        assertEquals(listOf(UpdateManifest.URL), net.asked, "no fallback by itself")
        clock += DAY
        assertNull(engine().apply { values[UpdateEngine.BUSY_UNTIL] = (clock + MINUTE).toString() }.checkAutomatically(), "not while busy")
        clock += MINUTE
        manifestAnswers()
        assertTrue(engine().checkAutomatically() is UpdateAnswer.Available)
    }

    @Test fun aWaitFromAClockSetBackIsOver() {
        values[UpdateEngine.BUSY_UNTIL] = (clock + 2 * 60 * MINUTE).toString()
        manifestAnswers()
        assertTrue(engine().checkNow() is UpdateAnswer.Available)
    }

    @Test fun theBackoffMatchesTheSharedTiming() {
        assertEquals(listOf(2L, 4, 8, 16, 32, 60, 60).map { it * MINUTE }, (1..7).map { AppUpdate.busyBackoffMs(it, null) })
        assertEquals(10 * MINUTE, AppUpdate.busyBackoffMs(1, 600))
        assertEquals(60 * MINUTE, AppUpdate.busyBackoffMs(1, Long.MAX_VALUE))
        assertTrue(AppUpdate.isRateLimited(403) && AppUpdate.isRateLimited(429) && !AppUpdate.isRateLimited(500))
    }

    @Test fun aServerErrorOrAnUnreadableAnswerIsAFailure() {
        val e = engine().apply { automatic = true }
        for (answer in listOf(HttpAnswer(500, ByteArray(0)), HttpAnswer(200, "<html>".toByteArray()), HttpAnswer(304, ByteArray(0)))) {
            net.answers[UpdateManifest.URL] = { answer }
            assertEquals(UpdateAnswer.CouldNotCheck, e.checkAutomatically())
            assertNull(values[UpdateEngine.LAST_SUCCESS])
            clock += DAY
        }
    }

    @Test fun aDevBuildNeverAsks() {
        val e = engine("1.2.0-dev+abc1234").apply { automatic = true }
        assertNull(e.checkAutomatically())
        assertEquals(UpdateAnswer.UpToDate, e.checkNow())
        assertEquals(emptyList(), net.asked)
    }

    @Test fun aChoiceMadeInAnEarlierVersionStays() {
        values["update.automatic"] = "true"
        assertTrue(engine().automatic)
    }

    @Test fun aChangedStoreIsCheckedAgainLikeTheManifest() {
        values[UpdateEngine.FOUND] = "9.0.0\nv9.0.0\n../../evil.apk\n"
        assertNull(engine().known())
        values[UpdateEngine.FOUND] = "9.0.0"
        assertNull(engine().known())
    }

    private val apk = "the new app".toByteArray()
    private fun offer(sha: String? = null) = UpdateOffer(repo, "1.1.0", "v1.1.0", "demo-v1.1.0.apk", sha)
    private fun sha(bytes: ByteArray) = File(folder, "x").run { writeBytes(bytes); Sha256.hex(this) }

    private fun release(sums: String = "${sha(apk)}  demo-v1.1.0.apk\n", signedBy: KeyPair = key, file: ByteArray = apk) {
        val signature = Signature.getInstance("Ed25519").run { initSign(signedBy.private); update(sums.toByteArray()); Base64.getEncoder().encodeToString(sign()) }
        net.answers[offer().sumsUrl] = { HttpAnswer(200, sums.toByteArray()) }
        net.answers[offer().signatureUrl] = { HttpAnswer(200, signature.toByteArray()) }
        net.files[offer().assetUrl] = file
    }

    private val downloads get() = File(folder, "update")

    @Test fun theInstallerOfASignedReleaseIsReturned() {
        release()
        File(downloads.apply { mkdirs() }, "old.apk").writeText("old")
        val update = engine().download(offer(sha(apk)), downloads)
        assertEquals("the new app", update.file.readText())
        assertEquals(listOf("demo-v1.1.0.apk"), downloads.list()!!.toList())
        assertEquals(listOf(offer().sumsUrl, offer().signatureUrl, offer().assetUrl), net.asked)
    }

    @Test fun withoutOurSignatureNothingIsEvenDownloaded() {
        release(signedBy = KeyPairGenerator.getInstance("Ed25519").generateKeyPair())
        assertFailsWith<UpdateNotVerified> { engine().download(offer(), downloads) }
        release(sums = "${"0".repeat(64)}  another.apk\n")
        assertFailsWith<UpdateNotVerified> { engine().download(offer(), downloads) }
        release()
        assertFailsWith<UpdateNotVerified> { engine().download(offer("0".repeat(64)), downloads) }
        net.answers[offer().signatureUrl] = { HttpAnswer(404, ByteArray(0)) }
        assertFailsWith<IOException> { engine().download(offer(), downloads) }
        assertFalse(offer().assetUrl in net.asked)
        assertEquals(0, downloads.list()!!.size)
    }

    @Test fun anotherFileThanTheSignedOneIsDeleted() {
        release(file = "something else".toByteArray())
        assertFailsWith<UpdateDamaged> { engine().download(offer(), downloads) }
        assertEquals(0, downloads.list()!!.size)
    }

    @Test fun anAlreadyVerifiedFileIsKeptWithoutDownloadingAgain() {
        release()
        downloads.mkdirs()
        val existing = File(downloads, "demo-v1.1.0.apk").apply { writeBytes(apk) }
        File(downloads, "stale.apk").writeText("old")
        val update = engine().download(offer(sha(apk)), downloads)
        assertEquals(existing.path, update.file.path)
        assertFalse(offer().assetUrl in net.asked, "verified file must not be downloaded again")
        assertEquals(listOf("demo-v1.1.0.apk"), downloads.list()!!.toList())
    }

    @Test fun fallbackCopyNeverOverwritesANewerFoundUpdate() {
        manifestAnswers(manifest("1.3.0"))
        assertEquals("1.3.0", (engine().checkNow() as UpdateAnswer.Available).offer.version)
        offline()
        net.answers[UpdateManifest.FALLBACK_URL] = { HttpAnswer(200, manifest("1.2.0").toByteArray(), "\"cdn\"") }
        val answer = engine().checkNow() as UpdateAnswer.Available
        assertEquals("1.3.0", answer.offer.version)
        assertEquals("1.3.0", engine().known()?.version)
    }

    @Test fun nonIoExceptionsDuringCheckDoNotCrash() {
        net.answers[UpdateManifest.URL] = { throw SecurityException("blocked") }
        net.answers[UpdateManifest.FALLBACK_URL] = { throw IllegalStateException("broken") }
        assertEquals(UpdateAnswer.CouldNotCheck, engine().checkNow())
        clock += DAY
        val e = engine().apply { automatic = true }
        assertEquals(UpdateAnswer.CouldNotCheck, e.checkAutomatically())
    }

    @Test fun transientDownloadFailuresRetryAndKeepPartialFile() {
        val full = "0123456789abcdef".toByteArray()
        release(sums = "${sha(full)}  demo-v1.1.0.apk\n", file = full)
        var attempts = 0
        val resumeNet = object : UpdateHttp {
            override fun get(url: String, headers: Map<String, String>, maxBytes: Int) = net.get(url, headers, maxBytes)
            override fun download(url: String, to: File, progress: (Long, Long) -> Unit) {
                attempts++
                if (attempts == 1) {
                    to.writeBytes(full.copyOfRange(0, 8))
                    throw IOException("dropped")
                }
                assertEquals(8L, to.length(), "partial file must be kept across retries")
                to.appendBytes(full.copyOfRange(8, full.size))
            }
        }
        val e = UpdateEngine(
            repo, "demo", "app", UpdatePlatform.ANDROID, "1.0.0", store, resumeNet,
            listOf(Base64.getEncoder().encodeToString(key.public.encoded)), now = { clock },
        )
        val update = e.downloadWithBackoff(offer(sha(full)), downloads, { false }, listOf(0L, 0L))
        assertEquals(2, attempts)
        assertEquals(full.decodeToString(), update.file.readText())
    }

    @Test fun cancellationStopsImmediatelyAndKeepsPartialFile() {
        val full = "0123456789abcdef".toByteArray()
        release(sums = "${sha(full)}  demo-v1.1.0.apk\n", file = full)
        var cancelled = false
        var attempts = 0
        val cancelNet = object : UpdateHttp {
            override fun get(url: String, headers: Map<String, String>, maxBytes: Int) = net.get(url, headers, maxBytes)
            override fun download(url: String, to: File, progress: (Long, Long) -> Unit) {
                attempts++
                to.writeBytes(full.copyOfRange(0, 6))
                cancelled = true
                progress(6, full.size.toLong())
            }
        }
        val e = UpdateEngine(
            repo, "demo", "app", UpdatePlatform.ANDROID, "1.0.0", store, cancelNet,
            listOf(Base64.getEncoder().encodeToString(key.public.encoded)), now = { clock },
        )
        assertFailsWith<UpdateCancelled> {
            e.downloadWithBackoff(offer(sha(full)), downloads, { cancelled }, listOf(0L, 0L))
        }
        assertEquals(1, attempts)
        assertEquals(6L, File(downloads, "demo-v1.1.0.apk.part").length())
    }

    @Test fun permanent404OnSignatureIsNotRetried() {
        release()
        var sigCalls = 0
        net.answers[offer().signatureUrl] = { sigCalls++; HttpAnswer(404, ByteArray(0)) }
        assertFailsWith<IOException> {
            engine().downloadWithBackoff(offer(), downloads, { false }, listOf(0L, 0L))
        }
        assertEquals(1, sigCalls)
    }

    @Test fun stalePartialFromAnotherReleaseIsDiscarded() {
        val full = "new release bytes".toByteArray()
        release(sums = "${sha(full)}  demo-v1.1.0.apk\n", file = full)
        downloads.mkdirs()
        File(downloads, "demo-v1.1.0.apk.part").writeText("stale bytes")
        File(downloads, "demo-v1.1.0.apk.part.sha256").writeText("f".repeat(64))
        var seenLength = -1L
        val checkNet = object : UpdateHttp {
            override fun get(url: String, headers: Map<String, String>, maxBytes: Int) = net.get(url, headers, maxBytes)
            override fun download(url: String, to: File, progress: (Long, Long) -> Unit) {
                seenLength = if (to.exists()) to.length() else 0L
                to.writeBytes(full)
            }
        }
        val e = UpdateEngine(
            repo, "demo", "app", UpdatePlatform.ANDROID, "1.0.0", store, checkNet,
            listOf(Base64.getEncoder().encodeToString(key.public.encoded)), now = { clock },
        )
        val update = e.downloadWithBackoff(offer(sha(full)), downloads, { false }, listOf(0L))
        assertEquals(0L, seenLength)
        assertEquals(full.decodeToString(), update.file.readText())
    }
}
