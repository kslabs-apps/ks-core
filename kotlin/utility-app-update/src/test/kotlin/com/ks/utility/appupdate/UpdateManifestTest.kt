package com.ks.utility.appupdate

import com.ks.utility.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The numbers and cases every language's updater shares (`shared/`, D67). */
class UpdateManifestTest {
    private val repo = GitHubRepo.parse("kslabs-apps/demo")!!
    private fun fixture(name: String) = File("../../shared/$name").readText()
    private fun obj(v: Any?) = v as Map<*, *>
    private fun long(v: Any?) = (v as? Json.JsonNumber)?.text?.toLong()

    /** The reader drops nothing, so a manifest can be written back as text for the case. */
    private fun text(v: Any?): String = when (v) {
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { "${text(it.key)}:${text(it.value)}" }
        is List<*> -> v.joinToString(",", "[", "]") { text(it) }
        is Json.JsonNumber -> v.text
        is String -> "\"" + v.flatMap { c ->
            (if (c == '"' || c == '\\') "\\$c" else if (c < ' ') "\\u%04x".format(c.code) else "$c").toList()
        }.joinToString("") + "\""
        Unit -> "null"
        else -> v.toString()
    }

    @Test fun theNumbersAreTheSuites() {
        val t = obj(Json.parse(fixture("update-timing.json")))
        assertEquals(long(t["checkIntervalMs"]), AppUpdate.CHECK_INTERVAL_MS)
        assertEquals(long(t["failureBackoffMs"]), AppUpdate.FAILURE_BACKOFF_MS)
        assertEquals(long(t["manifestMaxBytes"]), UpdateManifest.MAX_BYTES.toLong())
        assertEquals(long(t["busyBackoffFirstMs"]), AppUpdate.BUSY_BACKOFF_FIRST_MS)
        assertEquals(long(t["busyBackoffMaxMs"]), AppUpdate.BUSY_BACKOFF_MAX_MS)
    }

    @Test fun theWaitAfterARateLimitIsAsTheSharedCasesSay() {
        val cases = obj(Json.parse(fixture("update-timing.json")))["busyCases"] as List<*>
        assertTrue(cases.size >= 10)
        for (c in cases.map(::obj)) {
            val refusals = long(c["refusals"])!!.toInt()
            assertEquals(long(c["waitMs"]), AppUpdate.busyBackoffMs(refusals, long(c["retryAfterSeconds"])), c.toString())
        }
    }

    @Test fun aCheckIsDueAsTheSharedCasesSay() {
        val cases = obj(Json.parse(fixture("update-timing.json")))["cases"] as List<*>
        assertTrue(cases.size >= 9)
        for (c in cases.map(::obj)) {
            assertEquals(
                c["due"],
                AppUpdate.isCheckDue(c["enabled"] == true, c["current"] as String, long(c["lastSuccess"]), long(c["lastAttempt"]), long(c["now"])!!),
                c["name"] as String,
            )
        }
    }

    @Test fun theManifestIsReadAsTheSharedCasesSay() {
        val cases = obj(Json.parse(fixture("app-update/manifest-cases.json")))["cases"] as List<*>
        assertTrue(cases.size >= 38)
        for (c in cases.map(::obj)) {
            val platform = UpdatePlatform.entries.first { UpdateManifest.platformKey(it) == c["platform"] }
            val offer = UpdateManifest.read(text(c["manifest"]), repo, c["app"] as String, c["part"] as String, platform)
            val answer = offer?.let { UpdateManifest.answer(it, c["current"] as String, platform) } ?: UpdateAnswer.CouldNotCheck
            val expect = obj(c["expect"])
            val name = c["name"] as String
            when (expect["result"]) {
                "upToDate" -> assertEquals(UpdateAnswer.UpToDate, answer, name)
                "couldNotCheck" -> assertEquals(UpdateAnswer.CouldNotCheck, answer, name)
                else -> (answer as? UpdateAnswer.Available ?: error("$name: $answer")).offer.let {
                    assertEquals(listOf(expect["version"], expect["tag"], expect["asset"], expect["summary"]), listOf(it.version, it.tag, it.asset, it.summary), name)
                }
            }
        }
    }

    @Test fun everyAddressIsBuiltFromTheAppsOwnRepository() {
        val offer = UpdateOffer(repo, "1.2.0", "v1.2.0", "ks demo-v1.2.0.apk")
        assertEquals("https://github.com/kslabs-apps/demo/releases/download/v1.2.0/ks%20demo-v1.2.0.apk", offer.assetUrl)
        assertEquals("https://github.com/kslabs-apps/demo/releases/download/v1.2.0/SHA256SUMS", offer.sumsUrl)
        assertEquals("https://github.com/kslabs-apps/demo/releases/download/v1.2.0/SHA256SUMS.sig", offer.signatureUrl)
        assertEquals("https://github.com/kslabs-apps/demo/releases/tag/v1.2.0", offer.notesUrl)
    }

    @Test fun aLongSummaryIsCutAt400CharactersAndKeepsHindiWhole() {
        fun summary(vararg s: String) = UpdateManifest.offer(repo, UpdatePlatform.ANDROID, "1.0.1", "v1.0.1", "a.apk", null, s.toList())!!.summary
        assertEquals(400, summary("a".repeat(300), "b".repeat(300), "c").sumOf { it.length })
        assertEquals(listOf("क्\u200dष"), summary("क्\u200dष\u202e"))
    }

    @Test fun aLargeManifestIsNotRead() {
        assertNull(UpdateManifest.read(" ".repeat(UpdateManifest.MAX_BYTES + 1), repo, "demo", "app", UpdatePlatform.ANDROID))
    }

    @Test fun anIntelMacIsNotOfferedAnAppleSiliconFile() {
        val offer = UpdateOffer(repo, "1.2.0", "v1.2.0", "ks-demo-v1.2.0-macos-arm64.dmg")
        assertEquals(UpdateAnswer.UpToDate, UpdateManifest.answer(offer, "1.0.0", UpdatePlatform.MACOS_X64))
        assertEquals(UpdateAnswer.Available(offer), UpdateManifest.answer(offer, "1.0.0", UpdatePlatform.MACOS_ARM64))
    }
}
