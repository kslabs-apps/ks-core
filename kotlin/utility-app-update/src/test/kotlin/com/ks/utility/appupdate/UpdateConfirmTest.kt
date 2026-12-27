package com.ks.utility.appupdate

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the app does to confirm an update, and the swap script's launcher (KU-067). */
class UpdateConfirmTest {
    private val folder: File = Files.createTempDirectory("ks-confirm").toFile().canonicalFile
    private val mac = System.getProperty("os.name").startsWith("Mac")

    @AfterTest fun clean() {
        ProcessBuilder("rm", "-rf", folder.path).start().waitFor()
    }

    private fun app(version: String): File {
        val app = File(File(folder, "Applications").apply { mkdirs() }, "Player.app")
        File(app, "Contents/MacOS").mkdirs()
        File(app, "Contents/Info.plist").writeText(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict><key>CFBundleIdentifier</key><string>com.example.player</string>" +
                "<key>CFBundleShortVersionString</key><string>$version</string></dict></plist>",
        )
        return app
    }

    private fun folderWith(vararg names: String, at: File) = names.forEach { File(at, "$it/x").apply { parentFile.mkdirs() }.writeText(it) }

    private fun stateLines(app: File) = File(app.parentFile, ".Player.app.update-state").readLines()

    // issue: KU-067
    // issue: KU-074
    @Test fun theNewAppConfirmsAndLeavesTheOldOneToTheScriptAndOnlyTheNewAppConfirms() {
        if (!mac) return
        val new = app("1.1.0")
        UpdateConfirm.writeState(new, "abc123", "1.1.0")
        val previous = UpdateConfirm.previousFile(new).apply { mkdirs() }
        File(previous, "x").writeText("old app")
        // Not the app the update brings (the old one, left running when its swap script was killed): nothing happens.
        val oldApp = File(folder, "other/Player.app").also { File(it, "Contents").mkdirs() }
        File(new.parentFile, ".Player.app.update-state").copyTo(File(oldApp.parentFile, ".Player.app.update-state"))
        File(new, "Contents/Info.plist").copyTo(File(oldApp, "Contents/Info.plist"))
        File(oldApp, "Contents/Info.plist").writeText(File(oldApp, "Contents/Info.plist").readText().replace("1.1.0", "1.0.0"))
        assertFalse(UpdateConfirm.confirmStartup(oldApp))
        assertEquals(listOf("nonce abc123", "version 1.1.0"), stateLines(new))
        assertTrue(previous.exists())
        // The new app: started, then confirmed; the previous copy and the state file stay for the script, its only deleter.
        assertEquals(UpdateConfirm.Cleaned(staging = false, previous = false, state = false), UpdateConfirm.onStart(new, System.currentTimeMillis()))
        assertEquals(listOf("nonce abc123", "version 1.1.0", "started abc123"), stateLines(new))
        UpdateConfirm.onStart(new, System.currentTimeMillis())
        assertEquals(3, stateLines(new).size, "started is written once")
        assertTrue(UpdateConfirm.confirmStartup(new))
        assertEquals("confirmed abc123", stateLines(new).last())
        assertTrue(File(previous, "x").exists(), "the app never deletes it: a rollback may need it")
        assertEquals(UpdateConfirm.Cleaned(false, false, false), UpdateConfirm.onStart(new, System.currentTimeMillis()), "another start while the script may still run")
        assertTrue(File(previous, "x").exists())
        assertTrue(UpdateConfirm.confirmStartup(new), "a second call is harmless")
        assertEquals(1, stateLines(new).count { it.startsWith("confirmed") })
        // Nothing pending, nothing to do.
        File(new.parentFile, ".Player.app.update-state").delete()
        assertFalse(UpdateConfirm.confirmStartup(new))
        assertFalse(UpdateConfirm.confirmStartup(null))
    }

    // issue: KU-074
    @Test fun confirmingNeverThrowsAndWritesOffTheCallersThread() {
        if (!mac) return
        val app = app("1.1.0")
        val state = UpdateConfirm.stateFile(app)
        UpdateConfirm.writeState(app, "abc123", "1.1.0")
        val jobs = mutableListOf<() -> Unit>()
        assertTrue(UpdateConfirm.confirmStartup(app) { jobs += it })
        assertEquals(listOf("nonce abc123", "version 1.1.0"), stateLines(app), "nothing is written on the caller's thread")
        // The script ended in between: no state file comes back.
        state.delete()
        jobs.single()()
        assertFalse(state.exists())
        // A state file that cannot be written, and a thread that cannot start.
        UpdateConfirm.writeState(app, "abc123", "1.1.0")
        assertFalse(UpdateConfirm.confirmStartup(app) { throw OutOfMemoryError("unable to create native thread") })
        assertTrue(state.setWritable(false))
        assertTrue(UpdateConfirm.confirmStartup(app))
        assertEquals(2, stateLines(app).size)
    }

    // issue: KU-074
    @Test fun aBinaryInfoPlistIsReadByMacOsAndNotOnTheCallersThread() {
        if (!mac) return
        val app = app("1.1.0")
        output("/usr/bin/plutil", "-convert", "binary1", File(app, "Contents/Info.plist").path)
        UpdateConfirm.writeState(app, "abc123", "1.1.0")
        UpdateConfirm.onStart(app, System.currentTimeMillis())
        assertEquals("started abc123", stateLines(app).last())
        assertTrue(UpdateConfirm.confirmStartup(app))
        assertEquals("confirmed abc123", stateLines(app).last())
        // Another version: not confirmed.
        UpdateConfirm.writeState(app, "def456", "1.2.0")
        assertFalse(UpdateConfirm.confirmStartup(app))
        assertEquals(listOf("nonce def456", "version 1.2.0"), stateLines(app))
    }

    // issue: KU-067
    // issue: KU-074
    @Test fun whatAnUpdateLeftBehindIsRemovedWhenItIsStaleAndNotBefore() {
        if (!mac) return
        val app = app("1.1.0")
        val now = System.currentTimeMillis()
        val later = now + 2 * 60 * 60 * 1000L      // 2 hours on
        val muchLater = now + 25 * 60 * 60 * 1000L // 25 hours on
        val staged = UpdateConfirm.stagedFile(app).apply { mkdirs() }
        File(staged, "x").writeText("partial")
        val previous = UpdateConfirm.previousFile(app).apply { mkdirs() }
        // A fresh staging folder and a fresh previous copy stay.
        assertEquals(UpdateConfirm.Cleaned(false, false, false), UpdateConfirm.onStart(app, now))
        assertTrue(staged.exists() && previous.exists())
        // After an hour, with no state file waiting for them, both go.
        assertEquals(UpdateConfirm.Cleaned(staging = true, previous = true, state = false), UpdateConfirm.onStart(app, later))
        assertFalse(staged.exists() || previous.exists())
        // An unconfirmed update that is not a day old keeps its previous copy; a day later it goes with its state file.
        UpdateConfirm.previousFile(app).mkdirs()
        UpdateConfirm.writeState(app, "n1", "1.1.0")
        assertEquals(UpdateConfirm.Cleaned(false, false, false), UpdateConfirm.onStart(app, later))
        assertTrue(previous.exists())
        assertEquals(UpdateConfirm.Cleaned(staging = false, previous = true, state = true), UpdateConfirm.onStart(app, muchLater))
        // A confirmed one is the script's to remove; what a dead script left goes after an hour.
        UpdateConfirm.previousFile(app).mkdirs()
        UpdateConfirm.writeState(app, "n2", "1.1.0")
        assertTrue(UpdateConfirm.confirmStartup(app))
        assertEquals(UpdateConfirm.Cleaned(false, false, false), UpdateConfirm.onStart(app, now))
        assertTrue(previous.exists())
        assertEquals(UpdateConfirm.Cleaned(staging = false, previous = true, state = true), UpdateConfirm.onStart(app, later))
        // A state file that cannot be read may be one the installer is writing: it goes after an hour too.
        UpdateConfirm.stateFile(app).writeText("")
        assertEquals(UpdateConfirm.Cleaned(false, false, false), UpdateConfirm.onStart(app, now))
        assertEquals(UpdateConfirm.Cleaned(staging = false, previous = false, state = true), UpdateConfirm.onStart(app, later))
        // A staged copy keeps the (old) time of the app in the disk image; its age is when it was put there.
        staged.mkdirs()
        assertTrue(staged.setLastModified(now - 48L * 60 * 60 * 1000))
        assertEquals(UpdateConfirm.Cleaned(false, false, false), UpdateConfirm.onStart(app, now))
        assertTrue(staged.exists())
        // No app, no bundle: nothing.
        assertEquals(UpdateConfirm.Cleaned(false, false, false), UpdateConfirm.onStart(null, now))
    }

    // issue: KU-067
    @Test fun aFailedUpdateIsReadBackAndForgotten() {
        val home = File(folder, "home")
        val file = UpdateConfirm.failedFile("com.example.player", home)
        assertNull(UpdateConfirm.failedUpdate(file))
        file.parentFile.mkdirs()
        file.writeText("{\"version\":\"1.1.0\",\"sha256\":\"${"a".repeat(64)}\",\"at\":\"2026-12-14T20:00:00Z\"}\n")
        assertEquals(UpdateConfirm.FailedUpdate("1.1.0", "a".repeat(64), "2026-12-14T20:00:00Z"), UpdateConfirm.failedUpdate(file))
        file.writeText("{\"version\":\"1.1.0\"")
        assertNull(UpdateConfirm.failedUpdate(file), "a torn file is no record")
        assertEquals(File(home, "Library/Application Support/com.example.player/failed-update.json"), file)
    }

    @Test fun failedUpdateReasonAndStartupRollbackClassification() {
        val file = UpdateConfirm.failedFile("com.example.player", File(folder, "home")).apply { parentFile.mkdirs() }
        val sha = "a".repeat(64)
        // Legacy record (no reason) counts as startup rollback, even with a UTF-8 BOM.
        file.writeText("\uFEFF{\"version\":\"1.1.0\",\"sha256\":\"$sha\",\"at\":\"2026-12-27T00:00:00Z\"}\n")
        assertNull(UpdateConfirm.failedUpdateReason(file))
        assertTrue(UpdateConfirm.isStartupRollback(file))
        for (reason in listOf("dead", "timeout", "open_failed")) {
            file.writeText("\uFEFF{\"version\":\"1.1.0\",\"sha256\":\"$sha\",\"at\":\"2026-12-27T00:00:00Z\",\"reason\":\"$reason\"}\n")
            assertEquals(reason, UpdateConfirm.failedUpdateReason(file))
            assertTrue(UpdateConfirm.isStartupRollback(file), "$reason must count as startup rollback")
        }
        for (reason in listOf("app_still_running", "move_old_failed", "move_new_failed")) {
            file.writeText("{\"version\":\"1.1.0\",\"sha256\":\"$sha\",\"at\":\"2026-12-27T00:00:00Z\",\"reason\":\"$reason\"}\n")
            assertEquals(reason, UpdateConfirm.failedUpdateReason(file))
            assertFalse(UpdateConfirm.isStartupRollback(file), "$reason must not permanently block a healthy version")
        }
    }

    @Test fun windowsFailedInstallIsParsedWithOrWithoutBomAndVersion() {
        val target = UpdateConfirm.failedInstallFile("com.example.player", folder.path, null)
        assertEquals(File(folder, "KS-Suite/updates/com.example.player/failed-install.json"), target)
        assertNull(UpdateConfirm.failedInstall(target))
        target.parentFile.mkdirs()
        target.writeText("\uFEFF{\"reason\":\"cancelled\",\"code\":1602,\"at\":\"2026-12-27T12:00:00Z\",\"version\":\"1.4.0\"}")
        assertEquals(UpdateConfirm.FailedInstall("cancelled", 1602, "2026-12-27T12:00:00Z", "1.4.0"), UpdateConfirm.failedInstall(target))
        target.writeText("{\"reason\":\"failed\",\"code\":1603,\"at\":\"2026-12-27T12:00:00Z\"}")
        assertEquals(UpdateConfirm.FailedInstall("failed", 1603, "2026-12-27T12:00:00Z", ""), UpdateConfirm.failedInstall(target))
        target.delete()
        assertNull(UpdateConfirm.failedInstall(target))
    }

    // issue: KU-067
    @Test fun theSwapScriptStartsInAGroupOfItsOwnAndIgnoresHangUp() {
        if (!mac) return
        val script = File(folder, "rec.sh").apply {
            writeText("#!/bin/sh\necho \"\$\$ \$(ps -o pgid= -p \$\$ | tr -d ' ')\" > \"${folder.path}/started\"\n/bin/sleep 2\necho alive > \"${folder.path}/alive\"\n")
        }
        output(*detached(listOf("/bin/sh", script.path)).toTypedArray())
        val started = File(folder, "started")
        val until = System.currentTimeMillis() + 10_000
        while (!started.exists() && System.currentTimeMillis() < until) Thread.sleep(50)
        val (pid, pgid) = started.readText().trim().split(' ')
        val mine = output("/bin/ps", "-o", "pgid=", "-p", ProcessHandle.current().pid().toString()).trim()
        assertNotEquals(mine, pgid, "not in this program's process group")
        assertEquals(pid, pgid, "leader of a group of its own")
        output("/bin/kill", "-HUP", pid)
        val alive = File(folder, "alive")
        val end = System.currentTimeMillis() + 10_000
        while (!alive.exists() && System.currentTimeMillis() < end) Thread.sleep(50)
        assertTrue(alive.exists(), "it went on after a hang-up")
    }
}
