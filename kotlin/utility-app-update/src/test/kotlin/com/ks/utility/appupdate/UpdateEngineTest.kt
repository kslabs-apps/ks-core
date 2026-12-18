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

    @Test fun aPressIgnoresBothTimersAndAsksGitHubOnlyWhenTheManifestFails() {
        manifestAnswers()
        repeat(2) { assertTrue(engine().checkNow() is UpdateAnswer.Available) }
        assertEquals(2, net.asked.size)
        net.asked.clear()
        offline()
        net.answers[repo.releasesApiUrl] = { HttpAnswer(200, releases("1.2.0")) }
        val offer = (engine().checkNow() as UpdateAnswer.Available).offer
        assertEquals("1.2.0" to "demo-v1.2.0.apk", offer.version to offer.asset)
        assertEquals(listOf(UpdateManifest.URL, repo.releasesApiUrl), net.asked)
        net.asked.clear()
        net.answers[repo.releasesApiUrl] = { HttpAnswer(503, ByteArray(0)) }
        assertEquals(UpdateAnswer.CouldNotCheck, engine().checkNow())
        assertEquals(2, net.asked.size, "never more than two")
        assertEquals("1.2.0", engine().known()?.version, "what was found before stays")
    }

    private fun releases(version: String) = """[{"tag_name":"v$version","assets":[{"name":"demo-v$version.apk","size":9,
        "browser_download_url":"${repo.downloadPrefix}v$version/demo-v$version.apk","digest":"sha256:${"0".repeat(64)}"}]}]""".toByteArray()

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
}
