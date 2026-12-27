package com.ks.utility.appupdate.ui

import com.ks.utility.appupdate.AppUpdate
import com.ks.utility.appupdate.GitHubRepo
import com.ks.utility.appupdate.Sha256
import com.ks.utility.appupdate.UpdateAnswer
import com.ks.utility.appupdate.UpdateEngine
import com.ks.utility.appupdate.UpdateManifest
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.UpdateStore
import com.ks.utility.appupdate.VerifiedUpdate
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The real HTTP client, engine, and SharedAppUpdates against a server on 127.0.0.1 (D73 + Section D
 * loopback matrix): normal update, slow line, mid-stream drop + resume (`206`, `200`, `416`, bad
 * `Content-Range`), damaged file, wrong signature, installer cancelled, permission refused then
 * granted, backgrounded download + foreground resume (incl. cache eviction), second start after
 * update, "Later", and Stop/Cancel with resume. Never touches the internet.
 */
class LoopbackUpdatesTest {
    private class Reply(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap()) {
        constructor(status: Int, body: String, headers: Map<String, String> = emptyMap()) : this(status, body.toByteArray(), headers)
    }

    private val folder: File = Files.createTempDirectory("ks-loopback").toFile()
    private val key: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val publicKey: String = Base64.getEncoder().encodeToString(key.public.encoded)
    private val repo = GitHubRepo.parse("kslabs-apps/demo")!!
    private val replies = Collections.synchronizedMap(mutableMapOf<String, Reply>())
    private val customHandlers = Collections.synchronizedMap(mutableMapOf<String, (com.sun.net.httpserver.HttpExchange) -> Unit>())
    private val seen = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
    private val seenRanges = Collections.synchronizedList(mutableListOf<String?>())
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { x ->
            seen += x.requestURI.path to x.requestHeaders.getFirst("If-None-Match")
            val custom = customHandlers[x.requestURI.path]
            if (custom != null) {
                custom(x)
                return@createContext
            }
            val r = replies[x.requestURI.path] ?: Reply(404)
            r.headers.forEach { (k, v) -> x.responseHeaders.add(k, v) }
            x.sendResponseHeaders(r.status, if (r.status == 304 || r.body.isEmpty()) -1 else r.body.size.toLong())
            if (r.body.isNotEmpty() && r.status != 304) x.responseBody.use { it.write(r.body) } else x.close()
        }
        start()
    }

    @AfterTest fun stop() {
        server.stop(0)
        folder.deleteRecursively()
    }

    private val http = HttpsUpdates { uri ->
        val path = when {
            uri.toString() == UpdateManifest.URL -> "/primary"
            uri.toString() == UpdateManifest.FALLBACK_URL -> "/cdn"
            uri.toString().endsWith("/SHA256SUMS") -> "/sums"
            uri.toString().endsWith("/SHA256SUMS.sig") -> "/sig"
            uri.toString().endsWith("/demo-v1.1.0.apk") -> "/asset"
            else -> error("unexpected loopback address: $uri")
        }
        URI("http://127.0.0.1:${server.address.port}$path").toURL().openConnection() as HttpURLConnection
    }

    private val values = mutableMapOf<String, String>()
    private val store = object : UpdateStore {
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
    }
    private var clock = 1_000_000_000_000L

    private fun engine(version: String = "1.0.0") = UpdateEngine(
        repo, "demo", "app", UpdatePlatform.ANDROID, version, store, http, listOf(publicKey), now = { clock },
    )

    private inner class FakeSystem : UpdateInstall {
        var allowed = true
        var failed: String? = null
        var installError: Exception? = null
        val installed = mutableListOf<File>()
        override fun downloadDir(): File = File(folder, "update")
        override fun canInstall(): Boolean = allowed
        override fun install(update: VerifiedUpdate): HandedTo {
            installError?.let { throw it }
            installed += update.file
            return HandedTo.AndroidInstaller
        }
        override fun openLink(url: String) {}
        override fun rolledBack(): String? = failed
        override fun forgetRolledBack() { failed = null }
    }

    private fun shared(version: String = "1.0.0", system: FakeSystem = FakeSystem()) =
        SharedAppUpdates(engine(version), system, scope = CoroutineScope(Dispatchers.Unconfined))

    private fun shaOf(bytes: ByteArray): String = File(folder, "hash.tmp").run { writeBytes(bytes); Sha256.hex(this) }

    private fun sign(sums: ByteArray, kp: KeyPair = key): ByteArray =
        Base64.getEncoder().encode(Signature.getInstance("Ed25519").run { initSign(kp.private); update(sums); sign() })

    private fun stageSignedRelease(payload: ByteArray, signer: KeyPair = key, sumsOverride: ByteArray? = null, version: String = "1.1.0") {
        val assetName = "demo-v$version.apk"
        val sums = sumsOverride ?: "${shaOf(payload)}  $assetName\n".toByteArray()
        replies["/primary"] = Reply(200, manifestJson(version, assetName), mapOf("ETag" to "\"m-$version\""))
        replies["/sums"] = Reply(200, sums)
        replies["/sig"] = Reply(200, sign(sums, signer))
        replies["/asset"] = Reply(200, payload, mapOf("Content-Length" to payload.size.toString()))
    }

    private fun manifestJson(version: String = "1.1.0", asset: String = "demo-v1.1.0.apk") =
        """{"schema":1,"apps":{"demo":{"app":{"android":{"version":"$version","tag":"v$version","asset":"$asset"}}}}}"""

    private val manifest = manifestJson()

    // ---- Manifest & rate limit checks ----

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

    // ---- Section D loopback matrix ----

    @Test fun normalUpdateDownloadsVerifiesAndInstallsOverLoopback() {
        val payload = ByteArray(16 * 1024) { (it % 251).toByte() }
        stageSignedRelease(payload)
        val system = FakeSystem()
        val updates = shared(system = system)
        updates.checkNow()
        assertTrue(updates.state.value.popup)
        updates.install()
        assertEquals(UpdateStep.Handed(HandedTo.AndroidInstaller), updates.state.value.step)
        assertEquals(1, system.installed.size)
        assertEquals(shaOf(payload), Sha256.hex(system.installed.single()))
    }

    @Test fun slowLineStreamsWithProgressAndCompletes() {
        val payload = ByteArray(64 * 1024) { (it % 97).toByte() }
        stageSignedRelease(payload)
        val offer = (engine().checkNow() as UpdateAnswer.Available).offer
        customHandlers["/asset"] = { x ->
            x.responseHeaders.add("Content-Length", payload.size.toString())
            x.sendResponseHeaders(200, payload.size.toLong())
            x.responseBody.use { out ->
                var offset = 0
                while (offset < payload.size) {
                    val end = minOf(offset + 4096, payload.size)
                    out.write(payload, offset, end - offset)
                    out.flush()
                    Thread.sleep(25)
                    offset = end
                }
            }
        }
        val progress = mutableListOf<Long>()
        val update = engine().download(offer, File(folder, "update")) { done, _ -> progress += done }
        assertTrue(progress.size >= 4, "slow line must report incremental progress: $progress")
        assertEquals(payload.size.toLong(), progress.last())
        assertEquals(shaOf(payload), Sha256.hex(update.file))
    }

    @Test fun midStreamDropResumesWith206PartialContent() {
        val payload = ByteArray(20 * 1024) { (it % 199).toByte() }
        stageSignedRelease(payload)
        val offer = (engine().checkNow() as UpdateAnswer.Available).offer
        val calls = AtomicInteger()
        customHandlers["/asset"] = { x ->
            val range = x.requestHeaders.getFirst("Range")
            seenRanges += range
            val n = calls.incrementAndGet()
            if (n == 1) {
                assertNull(range)
                x.responseHeaders.add("Content-Length", payload.size.toString())
                x.sendResponseHeaders(200, payload.size.toLong())
                x.responseBody.use { out ->
                    out.write(payload, 0, 8192)
                    out.flush()
                }
            } else {
                val start = range!!.removePrefix("bytes=").removeSuffix("-").toInt()
                val rest = payload.copyOfRange(start, payload.size)
                x.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                x.responseHeaders.add("Content-Length", rest.size.toString())
                x.sendResponseHeaders(206, rest.size.toLong())
                x.responseBody.use { it.write(rest) }
            }
        }
        val update = engine().download(offer, File(folder, "update"))
        assertEquals(2, calls.get())
        assertEquals(listOf(null, "bytes=8192-"), seenRanges.toList())
        assertEquals(shaOf(payload), Sha256.hex(update.file))
    }

    @Test fun midStreamDropRestartsCleanlyOn200And416AndInvalidContentRange() {
        val payload = ByteArray(10 * 1024) { (it % 131).toByte() }
        for (mode in listOf("200", "416", "bad206")) {
            val dir = File(folder, "case-$mode")
            seenRanges.clear()
            stageSignedRelease(payload)
            val offer = (engine().checkNow() as UpdateAnswer.Available).offer
            val calls = AtomicInteger()
            customHandlers["/asset"] = { x ->
                val range = x.requestHeaders.getFirst("Range")
                seenRanges += range
                val n = calls.incrementAndGet()
                if (n == 1) {
                    x.responseHeaders.add("Content-Length", payload.size.toString())
                    x.sendResponseHeaders(200, payload.size.toLong())
                    x.responseBody.use { it.write(payload, 0, 4096) }
                } else if (range != null && mode == "416") {
                    x.responseHeaders.add("Content-Range", "bytes */${payload.size}")
                    x.sendResponseHeaders(416, -1)
                    x.close()
                } else if (range != null && mode == "bad206") {
                    x.responseHeaders.add("Content-Range", "bytes 0-${payload.size - 1}/*")
                    x.sendResponseHeaders(206, payload.size.toLong())
                    x.responseBody.use { it.write(payload) }
                } else {
                    x.responseHeaders.add("Content-Length", payload.size.toString())
                    x.sendResponseHeaders(200, payload.size.toLong())
                    x.responseBody.use { it.write(payload) }
                }
            }
            val update = engine().download(offer, dir)
            assertEquals(shaOf(payload), Sha256.hex(update.file), "mode=$mode must produce exact bytes")
            assertEquals(payload.size.toLong(), update.file.length(), "mode=$mode must not double bytes")
            assertTrue(seenRanges.any { it == "bytes=4096-" }, "mode=$mode must attempt Range resume first: $seenRanges")
            if (mode != "200") {
                assertNull(seenRanges.last(), "mode=$mode must restart cleanly without Range")
            }
        }
    }

    @Test fun damagedFileIsDeletedAndNeverInstalled() {
        val good = "good installer bytes".toByteArray()
        val bad = "corrupted installer!".toByteArray()
        stageSignedRelease(good)
        replies["/asset"] = Reply(200, bad, mapOf("Content-Length" to bad.size.toString()))
        val system = FakeSystem()
        val updates = shared(system = system)
        updates.checkNow()
        updates.install()
        assertEquals(UpdateStep.Failed(UpdateProblem.Damaged), updates.state.value.step)
        assertTrue(system.installed.isEmpty())
        assertEquals(0, system.downloadDir().listFiles().orEmpty().size)
    }

    @Test fun wrongSignaturePreventsAssetDownload() {
        val payload = "signed by stranger".toByteArray()
        val stranger = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        stageSignedRelease(payload, signer = stranger)
        val system = FakeSystem()
        val updates = shared(system = system)
        updates.checkNow()
        updates.install()
        assertEquals(UpdateStep.Failed(UpdateProblem.NotVerified), updates.state.value.step)
        assertTrue(system.installed.isEmpty())
        assertFalse("/asset" in seen.map { it.first }, "asset must never be downloaded with wrong signature")
    }

    @Test fun installerCancelledReportsOpenFailureCleanly() {
        val payload = "valid installer".toByteArray()
        stageSignedRelease(payload)
        val system = FakeSystem().apply { installError = IOException("cancelled") }
        val updates = shared(system = system)
        updates.checkNow()
        updates.install()
        assertEquals(UpdateStep.Failed(UpdateProblem.Open, "cancelled"), updates.state.value.step)
        assertTrue(system.installed.isEmpty())
    }

    @Test fun permissionRefusedThenGrantedAutoResumes() {
        val payload = "valid installer".toByteArray()
        stageSignedRelease(payload)
        val system = FakeSystem().apply { allowed = false }
        val updates = shared(system = system)
        updates.checkNow()
        updates.install()
        assertEquals(UpdateStep.NeedsPermission, updates.state.value.step)
        updates.onForeground()
        assertTrue(system.installed.isEmpty())
        system.allowed = true
        updates.onForeground()
        assertEquals(1, system.installed.size)
        assertEquals(UpdateStep.Handed(HandedTo.AndroidInstaller), updates.state.value.step)
    }

    @Test fun backgroundedDuringDownloadResumesOnForegroundAndHandlesEviction() {
        val payload = ByteArray(8 * 1024) { (it % 73).toByte() }
        stageSignedRelease(payload)
        val system = FakeSystem()
        val updates = shared(system = system)
        updates.checkNow()
        val downloads = AtomicInteger()
        customHandlers["/asset"] = { x ->
            val attempt = downloads.incrementAndGet()
            x.responseHeaders.add("Content-Length", payload.size.toString())
            x.sendResponseHeaders(200, payload.size.toLong())
            x.responseBody.use { out ->
                out.write(payload, 0, 2048)
                out.flush()
                if (attempt == 1) updates.onBackground()
                out.write(payload, 2048, payload.size - 2048)
            }
        }
        updates.install()
        assertTrue(system.installed.isEmpty(), "must wait while backgrounded")
        assertEquals(1, downloads.get())
        // Evict cached APK before returning to foreground: must re-download cleanly and install.
        File(system.downloadDir(), "demo-v1.1.0.apk").delete()
        updates.onForeground()
        assertEquals(2, downloads.get(), "evicted cache must trigger re-download")
        assertEquals(1, system.installed.size)
        assertEquals(shaOf(payload), Sha256.hex(system.installed.single()))
    }

    @Test fun secondStartAfterUpdateCleansOldInstallerAndReportsUpToDate() {
        stageSignedRelease("old".toByteArray())
        val system = FakeSystem().apply { failed = "1.1.0" }
        val dir = system.downloadDir().apply { mkdirs() }
        File(dir, "demo-v1.1.0.apk").writeText("old")
        val updated = shared(version = "1.1.0", system = system)
        updated.onAppOpened()
        assertEquals(0, dir.listFiles().orEmpty().size)
        assertNull(updated.state.value.rolledBack)
        assertNull(system.failed)
        updated.checkNow()
        assertEquals(UpdateStep.UpToDate, updated.state.value.step)
        assertEquals(0, AppUpdate.removeInstalledDownloads(dir, "1.1.0"))
    }

    @Test fun laterDismissesPopupAndKeepsSettingsEntry() {
        stageSignedRelease("v".toByteArray())
        val system = FakeSystem()
        val first = shared(system = system)
        first.setAutomatic(true)
        first.onAppOpened()
        assertTrue(first.state.value.popup)
        first.notNow()
        assertFalse(first.state.value.popup)
        val next = shared(system = system)
        next.onAppOpened()
        assertFalse(next.state.value.popup)
        assertEquals("1.1.0", next.state.value.news?.version)
    }

    @Test fun stopMidDownloadKeepsPartialAndResumesViaRange() {
        val payload = ByteArray(16 * 1024) { (it % 109).toByte() }
        stageSignedRelease(payload)
        val system = FakeSystem()
        val updates = shared(system = system)
        updates.checkNow()
        val calls = AtomicInteger()
        customHandlers["/asset"] = { x ->
            val range = x.requestHeaders.getFirst("Range")
            seenRanges += range
            val n = calls.incrementAndGet()
            if (n == 1) {
                x.responseHeaders.add("Content-Length", payload.size.toString())
                x.sendResponseHeaders(200, payload.size.toLong())
                x.responseBody.use { out ->
                    out.write(payload, 0, 4096)
                    out.flush()
                    updates.notNow()
                }
            } else {
                val start = range!!.removePrefix("bytes=").removeSuffix("-").toInt()
                val rest = payload.copyOfRange(start, payload.size)
                x.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                x.responseHeaders.add("Content-Length", rest.size.toString())
                x.sendResponseHeaders(206, rest.size.toLong())
                x.responseBody.use { it.write(rest) }
            }
        }
        updates.install()
        assertTrue(system.installed.isEmpty())
        assertEquals(UpdateStep.Idle, updates.state.value.step)
        assertTrue(File(system.downloadDir(), "demo-v1.1.0.apk.part").length() >= 4096L)
        updates.showPopup()
        updates.install()
        assertEquals(1, system.installed.size)
        assertEquals(shaOf(payload), Sha256.hex(system.installed.single()))
        assertTrue(seenRanges.last()?.startsWith("bytes=") == true, "second attempt must resume with Range: $seenRanges")
    }
}
