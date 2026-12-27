package com.ks.utility.appupdate.ui

import com.ks.utility.appupdate.GitHubRepo
import com.ks.utility.appupdate.HttpAnswer
import com.ks.utility.appupdate.Sha256
import com.ks.utility.appupdate.UpdateEngine
import com.ks.utility.appupdate.UpdateHttp
import com.ks.utility.appupdate.UpdateManifest
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.UpdateStore
import com.ks.utility.appupdate.VerifiedUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SharedAppUpdatesTest {
    private val folder: File = Files.createTempDirectory("ks-updates").toFile()
    private val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val repo = GitHubRepo.parse("kslabs-apps/demo")!!
    private val values = mutableMapOf<String, String>()
    private val store = object : UpdateStore {
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
    }
    private val asked = mutableListOf<String>()
    private var manifestFails = false
    private var apk = "new app".toByteArray()
    private var duringDownload: () -> Unit = {}
    private val http = object : UpdateHttp {
        val sums = "${File(folder, "x").run { writeText("new app"); Sha256.hex(this) }}  demo-v1.1.0.apk\n".toByteArray()
        override fun get(url: String, headers: Map<String, String>, maxBytes: Int): HttpAnswer {
            asked += url
            return when {
                url == UpdateManifest.URL && manifestFails -> throw IOException("offline")
                url == UpdateManifest.URL -> HttpAnswer(200, MANIFEST.toByteArray(), "\"a\"")
                url.endsWith("SHA256SUMS") -> HttpAnswer(200, sums)
                url.endsWith(".sig") -> HttpAnswer(200, Base64.getEncoder().encode(Signature.getInstance("Ed25519").run { initSign(key.private); update(sums); sign() }))
                else -> throw IOException("offline")
            }
        }
        override fun download(url: String, to: File, progress: (Long, Long) -> Unit) {
            asked += url
            progress(1, 2)
            duringDownload()
            progress(2, 2)
            to.writeBytes(apk)
        }
    }
    private inner class System : UpdateInstall {
        var allowed = true
        var foreground = true
        var failed: String? = null
        var failedReason: String? = null
        var reason: String? = null
        var foregroundCallback: (() -> Unit)? = null
        val installed = mutableListOf<String>()
        val links = mutableListOf<String>()
        override fun downloadDir() = File(folder, "update")
        override fun canInstall() = allowed
        override fun isInForeground() = foreground
        override fun setForegroundListener(onForeground: () -> Unit) { foregroundCallback = onForeground }
        override fun lastHandedReason() = reason
        override fun install(update: VerifiedUpdate): HandedTo { installed += update.file.name; return HandedTo.AndroidInstaller }
        override fun openLink(url: String) { links += url }
        override fun rolledBack() = failed
        override fun rolledBackReason() = failedReason
        override fun forgetRolledBack() { failed = null; failedReason = null }
    }
    private val system = System()
    private var busy = false

    /** A new process of the app: everything runs at once on the test's own thread. */
    private fun start(version: String = "1.0.0") = SharedAppUpdates(
        UpdateEngine(
            repo, "demo", platform = UpdatePlatform.ANDROID, currentVersion = version, store = store, http = http,
            publicKeys = listOf(Base64.getEncoder().encodeToString(key.public.encoded)),
        ),
        system, { busy }, CoroutineScope(Dispatchers.Unconfined),
    )

    @AfterTest fun clean() { folder.deleteRecursively() }

    @Test fun switchedOffNothingIsAskedByStartSettingsOrReturn() {
        val updates = start()
        assertFalse(updates.state.value.automatic)
        updates.onAppOpened()
        updates.onForeground()
        updates.showPopup()
        updates.notNow()
        assertEquals(emptyList(), asked)
        assertEquals(UpdatesState("1.0.0"), updates.state.value)
    }

    @Test fun switchedOnOneRequestAtTheStartAndThePopUpOnce() {
        start().setAutomatic(true)
        val updates = start()
        updates.onAppOpened()
        updates.onAppOpened()
        assertEquals(listOf(UpdateManifest.URL), asked)
        assertTrue(updates.state.value.popup)
        assertEquals(UpdateNews("1.1.0", listOf("Sound", "A token home")), updates.state.value.news)
        updates.notNow()
        assertFalse(updates.state.value.popup)
        // The next start is quiet and asks nobody; Settings still shows it.
        val next = start()
        next.onAppOpened()
        assertFalse(next.state.value.popup)
        assertEquals("1.1.0", next.state.value.news?.version)
        assertEquals(1, asked.size)
    }

    @Test fun neverWhileBusyButAtTheNextStart() {
        start().setAutomatic(true)
        busy = true
        val updates = start()
        updates.onAppOpened()
        assertFalse(updates.state.value.popup)
        assertEquals("1.1.0", updates.state.value.news?.version)
        busy = false
        assertTrue(start().also { it.onAppOpened() }.state.value.popup)
        assertEquals(1, asked.size, "shown from what is known, without a second request")
    }

    @Test fun aPressAlwaysAnswers() {
        val updates = start("1.1.0")
        updates.checkNow()
        assertEquals(UpdateStep.UpToDate, updates.state.value.step)
        manifestFails = true
        updates.checkNow()
        assertEquals(UpdateStep.CouldNotCheck, updates.state.value.step)
        manifestFails = false
        busy = true
        val older = start()
        older.checkNow()
        assertTrue(older.state.value.popup, "also while busy: the person asked")
    }

    @Test fun nothingIsDownloadedUntilInstall() {
        val updates = start()
        updates.checkNow()
        assertEquals(listOf(UpdateManifest.URL), asked)
        updates.install()
        assertEquals(listOf("demo-v1.1.0.apk"), system.installed)
        assertEquals(UpdateStep.Handed(HandedTo.AndroidInstaller), updates.state.value.step)
    }

    @Test fun notNowEndsADownload() {
        val updates = start()
        updates.checkNow()
        duringDownload = { assertEquals(UpdateStep.Downloading(50), updates.state.value.step); updates.notNow() }
        updates.install()
        assertEquals(emptyList(), system.installed)
        assertFalse(updates.state.value.popup)
        assertEquals(UpdateStep.Idle, updates.state.value.step)
        duringDownload = {}
        updates.showPopup()
        updates.install()
        assertEquals(1, system.installed.size, "and it can be started again")
    }

    @Test fun aDamagedFileIsNotInstalledAndThePopUpSaysWhy() {
        val updates = start()
        updates.checkNow()
        apk = "another".toByteArray()
        updates.install()
        assertEquals(UpdateStep.Failed(UpdateProblem.Damaged), updates.state.value.step)
        assertTrue(updates.state.value.popup)
        assertEquals(emptyList(), system.installed)
    }

    @Test fun thePermissionDetourGoesOnByItselfAlsoAfterARestart() {
        system.allowed = false
        val updates = start()
        updates.checkNow()
        updates.install()
        assertEquals(UpdateStep.NeedsPermission, updates.state.value.step)
        updates.onForeground()
        assertEquals(emptyList(), system.installed, "not allowed yet")
        system.allowed = true
        // Android ended the app: the switch is off, yet the pop-up the person was in comes back.
        assertTrue(start().also { it.onAppOpened() }.state.value.popup)
        updates.onForeground()
        assertEquals(1, system.installed.size)
    }

    @Test fun aRolledBackVersionIsToldUntilItIsRead() {
        system.failed = "1.1.0"
        val updates = start()
        updates.onAppOpened()
        assertEquals("1.1.0", updates.state.value.rolledBack)
        updates.dismissRolledBack()
        assertNull(updates.state.value.rolledBack)
        assertNull(system.failed)
        system.failed = "1.1.0"
        assertNull(start("1.2.0").also { it.onAppOpened() }.state.value.rolledBack)
        assertNull(system.failed)
    }

    @Test fun aDevBuildSaysSoAndAsksNobody() {
        val updates = start("1.2.0-dev+abc1234")
        updates.setAutomatic(true)
        updates.onAppOpened()
        updates.checkNow()
        assertEquals(UpdateStep.DevBuild, updates.state.value.step)
        assertEquals(emptyList(), asked)
    }

    @Test fun releaseNotesOpenOurOwnPage() {
        val updates = start()
        updates.checkNow()
        updates.openReleaseNotes()
        assertEquals(listOf("https://github.com/kslabs-apps/demo/releases/tag/v1.1.0"), system.links)
    }

    @Test fun backgroundedDownloadQueuesInstallAndResumesOnForeground() {
        val updates = start()
        updates.checkNow()
        duringDownload = { updates.onBackground() }
        updates.install()
        assertEquals(emptyList(), system.installed, "must not launch installer in background")
        assertEquals(UpdateStep.Idle, updates.state.value.step)
        assertTrue(updates.state.value.popup)
        duringDownload = {}
        updates.onForeground()
        assertEquals(listOf("demo-v1.1.0.apk"), system.installed)
        assertEquals(UpdateStep.Handed(HandedTo.AndroidInstaller), updates.state.value.step)
    }

    @Test fun evictedOrCorruptedCacheRedownloadsOnForeground() {
        for (evict in listOf(true, false)) {
            system.downloadDir().deleteRecursively()
            system.installed.clear()
            asked.clear()
            val updates = start()
            updates.checkNow()
            duringDownload = { updates.onBackground() }
            updates.install()
            assertEquals(emptyList(), system.installed)
            val cached = File(system.downloadDir(), "demo-v1.1.0.apk")
            assertTrue(cached.isFile)
            if (evict) cached.delete() else cached.writeText("corrupted")
            duringDownload = {}
            val downloadsBefore = asked.count { it.endsWith("demo-v1.1.0.apk") }
            updates.onForeground()
            assertEquals(downloadsBefore + 1, asked.count { it.endsWith("demo-v1.1.0.apk") }, "evict=$evict must re-download")
            assertEquals(listOf("demo-v1.1.0.apk"), system.installed)
        }
    }

    @Test fun handedReasonIsPreservedAndCleared() {
        system.reason = "QUARANTINE_REMAINS"
        val updates = start()
        updates.checkNow()
        updates.install()
        assertEquals("QUARANTINE_REMAINS", updates.lastHandedReason)
        updates.notNow()
        assertNull(updates.lastHandedReason)
    }

    @Test fun nonIoExceptionDuringInstallIsReportedCleanly() {
        val updates = start()
        updates.checkNow()
        val throwingHttp = object : UpdateHttp {
            override fun get(url: String, headers: Map<String, String>, maxBytes: Int) = http.get(url, headers, maxBytes)
            override fun download(url: String, to: File, progress: (Long, Long) -> Unit) {
                throw SecurityException("denied")
            }
        }
        val u = SharedAppUpdates(
            UpdateEngine(
                repo, "demo", platform = UpdatePlatform.ANDROID, currentVersion = "1.0.0", store = store, http = throwingHttp,
                publicKeys = listOf(Base64.getEncoder().encodeToString(key.public.encoded)),
            ),
            system, { busy }, CoroutineScope(Dispatchers.Unconfined),
        )
        u.install()
        assertEquals(UpdateStep.Failed(UpdateProblem.Download, "denied"), u.state.value.step)
    }

    @Test fun rolledBackReasonAndEmptyVersionWindowsMarkerArePreserved() {
        system.failed = ""
        system.failedReason = "cancelled"
        val updates = start("1.0.0")
        updates.onAppOpened()
        assertEquals("", updates.state.value.rolledBack)
        assertEquals("cancelled", updates.rolledBackReason)
        updates.dismissRolledBack()
        assertNull(updates.state.value.rolledBack)
        assertNull(updates.rolledBackReason)
        assertNull(system.failed)
    }

    @Test fun foregroundListenerAutoResumesQueuedInstall() {
        val updates = start()
        updates.checkNow()
        duringDownload = { system.foreground = false }
        updates.install()
        assertEquals(emptyList(), system.installed)
        duringDownload = {}
        system.foreground = true
        system.foregroundCallback!!.invoke()
        assertEquals(listOf("demo-v1.1.0.apk"), system.installed)
    }

    private companion object {
        const val MANIFEST = """{"schema":1,"apps":{"demo":{"app":{"android":{"version":"1.1.0","tag":"v1.1.0","asset":"demo-v1.1.0.apk"}},
            "summary":["Sound","A token home"],"notesUrl":"https://example.com/elsewhere"}}}"""
    }
}
