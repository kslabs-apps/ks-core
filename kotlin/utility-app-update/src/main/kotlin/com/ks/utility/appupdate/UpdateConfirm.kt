package com.ks.utility.appupdate

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * What the app does so that an update can be undone (specs/app-update.md, "Keeping the previous
 * app", KU-067). The installer keeps the old app beside the new one until the new one has shown
 * that it started: call [onStart] as early as the process can, and [confirmStartup] when the
 * first window has been drawn. An app that calls neither is judged by the swap script alone: its
 * program must still be running [GRACE_SECONDS] after it was opened.
 *
 * Beside the app (`/Applications/`), hidden, the installer leaves `.X.app.update-state` (the
 * update's nonce and version; the app appends `started <nonce>` and `confirmed <nonce>` lines),
 * the new app as `.X.app.update` while it is staged, and the old one as `.X.app.previous` while
 * the new one is unconfirmed. When an update is rolled back, `failed-update.json`
 * (`{version, sha256, at}`) is written in the person's own `~/Library/Application Support/<bundle id>/`,
 * and [DesktopInstaller.install] refuses that file again unless asked ([failedUpdate]).
 * While the swap script runs it alone deletes the previous app: [confirmStartup] only writes its
 * mark, and [onStart] removes only what a script that died left behind (KU-074).
 * Nothing here runs on another system than macOS, and nothing opens a connection.
 */
object UpdateConfirm {
    /** How long the swap script waits for a sign from an app that does not use this helper. */
    const val GRACE_SECONDS = 15

    /** How long it waits for `confirmed` from an app that did call [onStart]. */
    const val CEILING_SECONDS = 60

    /** A staged `.update` folder, or a `.previous` copy that is confirmed or that no update waits for, older than this is removed by [onStart] (1 hour). */
    const val STALE_AFTER_MS = 60L * 60 * 1000

    /** An unconfirmed update's state file and its `.previous` copy older than this are removed by [onStart] (24 hours). */
    const val STALE_PENDING_AFTER_MS = 24L * 60 * 60 * 1000

    /** The record of an update that was rolled back: the version, the sha256 of its disk image, when (UTC, ISO 8601). */
    data class FailedUpdate(val version: String, val sha256: String, val at: String)

    /** The record of a Windows update that was cancelled or failed (`failed-install.json`). */
    data class FailedInstall(val reason: String, val code: Int, val at: String, val version: String = "")

    /** What [onStart] removed. */
    data class Cleaned(val staging: Boolean, val previous: Boolean, val state: Boolean)

    /** Call at process start: tells the swap script that this new app is running the helper, and removes what an update whose script died left behind. */
    fun onStart(): Cleaned = onStart(runningBundle(), System.currentTimeMillis())

    /**
     * Call when the first window has been drawn (any screen the person can see counts, a sign-in
     * included): confirms the update to the swap script, which then removes the previous app.
     * True when an update was waiting for it. Safe on the UI thread: it reads two small files, never
     * throws, and writes the mark on a thread of its own.
     */
    fun confirmStartup(): Boolean = confirmStartup(runCatching { runningBundle() }.getOrNull()) { job ->
        thread(isDaemon = true, name = "ks-update-confirm") { job() }
    }

    /** The update that was rolled back, if it is the one recorded for [bundleId]; null when none. */
    fun failedUpdate(bundleId: String): FailedUpdate? = failedUpdate(failedFile(bundleId, userHome()))

    /** The optional `reason` field recorded in macOS `failed-update.json` for [bundleId]; null when absent or missing. */
    fun failedUpdateReason(bundleId: String): String? = failedUpdateReason(failedFile(bundleId, userHome()))

    /** Forgets the recorded failure of [bundleId], so [DesktopInstaller.install] offers that file again. */
    fun clearFailedUpdate(bundleId: String) {
        failedFile(bundleId, userHome()).delete()
    }

    /** Path to Windows `failed-install.json` for [bundleId] under `%LOCALAPPDATA%\KS-Suite\updates\<safeId>\` (falling back to `%TEMP%`). */
    fun failedInstallFile(bundleId: String): File =
        failedInstallFile(bundleId, System.getenv("LOCALAPPDATA"), System.getenv("TEMP"))

    /** The Windows install failure/cancellation record for [bundleId]; null when none or unreadable. */
    fun failedInstall(bundleId: String): FailedInstall? = failedInstall(failedInstallFile(bundleId))

    /** Removes the Windows install failure/cancellation marker for [bundleId]. */
    fun clearFailedInstall(bundleId: String) {
        failedInstallFile(bundleId).delete()
    }

    // ---- The pieces, with the app and the clock given, for the tests. ----

    internal class State(val nonce: String, val version: String, val lines: List<String>) {
        fun has(mark: String) = lines.any { it == "$mark $nonce" }
    }

    internal fun stagedFile(app: File) = File(app.parentFile, ".${app.name}.update")
    internal fun previousFile(app: File) = File(app.parentFile, ".${app.name}.previous")
    internal fun stateFile(app: File) = File(app.parentFile, ".${app.name}.update-state")
    internal fun userHome() = File(System.getProperty("user.home").orEmpty())
    internal fun failedFile(bundleId: String, home: File) = File(home, "Library/Application Support/$bundleId/failed-update.json")

    internal fun failedInstallFile(bundleId: String, localAppData: String?, tempDir: String?): File {
        val safe = bundleId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val base = localAppData?.takeIf { it.isNotBlank() } ?: tempDir?.takeIf { it.isNotBlank() } ?: System.getProperty("java.io.tmpdir").orEmpty()
        return File(base, "KS-Suite/updates/$safe/failed-install.json")
    }

    internal fun newNonce(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    internal fun readState(app: File): State? {
        val lines = runCatching { stateFile(app).readLines() }.getOrNull() ?: return null
        val nonce = lines.firstOrNull { it.startsWith("nonce ") }?.removePrefix("nonce ")?.trim().orEmpty()
        val version = lines.firstOrNull { it.startsWith("version ") }?.removePrefix("version ")?.trim().orEmpty()
        return if (nonce.isEmpty() || version.isEmpty()) null else State(nonce, version, lines.map { it.trim() })
    }

    internal fun writeState(app: File, nonce: String, version: String) {
        stateFile(app).writeText("nonce $nonce\nversion ${version.filter { !it.isWhitespace() }}\n")
    }

    private fun append(file: File, line: String) {
        // Never created: without the file no swap script is waiting any more.
        Files.write(file.toPath(), (line + "\n").toByteArray(), StandardOpenOption.WRITE, StandardOpenOption.APPEND)
    }

    private fun remove(file: File) {
        if (file.exists() || Files.isSymbolicLink(file.toPath())) output("/bin/rm", "-rf", file.path)
    }

    /** Whether the running [app] is the version the pending update brings (an old app left running by a dead script is not). */
    private fun isTheNewApp(app: File, state: State) = (plainVersion(app) ?: bundleInfo(app)?.version) == state.version

    /** The version in [app]'s `Info.plist` when that is plain XML (as jpackage and Tauri write it), read without starting a program; null otherwise. */
    private fun plainVersion(app: File): String? = runCatching { File(app, "Contents/Info.plist").readText() }.getOrNull()
        ?.let { Regex("<key>CFBundleShortVersionString</key>\\s*<string>([^<&]*)</string>").find(it)?.groupValues?.get(1)?.trim() }

    internal fun onStart(app: File?, now: Long): Cleaned {
        if (app == null || !app.isDirectory) return Cleaned(staging = false, previous = false, state = false)
        val state = readState(app)
        if (state != null && !state.has("started") && !state.has("confirmed") && isTheNewApp(app, state)) {
            runCatching { append(stateFile(app), "started ${state.nonce}") }
        }
        val old = previousFile(app)
        val stateFile = stateFile(app)
        val staged = stagedFile(app)
        var removedStaging = false
        var removedPrevious = false
        var removedState = false
        if (staged.exists() && now - ctime(staged) > STALE_AFTER_MS) {
            runCatching { remove(staged) }.onSuccess { removedStaging = true }
        }
        // A swap script that still runs deletes the previous app itself, or needs it for a rollback, and ends
        // within minutes of the last mark: only what is much older was left by one that died (KU-074).
        val stateAge = now - stateFile.lastModified()
        if (state != null && stateAge > if (state.has("confirmed")) STALE_AFTER_MS else STALE_PENDING_AFTER_MS) {
            if (old.exists()) runCatching { remove(old) }.onSuccess { removedPrevious = true }
            runCatching { remove(stateFile) }.onSuccess { removedState = true }
        } else if (state == null) {
            if (stateFile.exists() && stateAge > STALE_AFTER_MS) runCatching { remove(stateFile) }.onSuccess { removedState = true } // not readable: nothing waits for it
            if (old.exists() && now - ctime(old) > STALE_AFTER_MS) runCatching { remove(old) }.onSuccess { removedPrevious = true }
        }
        return Cleaned(removedStaging, removedPrevious, removedState)
    }

    /** [background] runs the part that may wait: writing the mark, and asking macOS for the version when the `Info.plist` is not plain XML. */
    internal fun confirmStartup(app: File?, background: (() -> Unit) -> Unit = { it() }): Boolean = runCatching {
        if (app == null || !app.isDirectory) return false
        val state = readState(app) ?: return false
        val version = plainVersion(app)
        if (version != null && version != state.version) return false
        if (!state.has("confirmed")) {
            background { runCatching { if (version != null || isTheNewApp(app, state)) append(stateFile(app), "confirmed ${state.nonce}") } }
        }
        // Not plain XML: `started` was written by onStart after the full check.
        version != null || state.has("started")
    }.getOrDefault(false)

    internal fun failedUpdate(file: File): FailedUpdate? {
        val text = runCatching { file.readText().removePrefix("\uFEFF") }.getOrNull() ?: return null
        fun field(name: String) = Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
        return FailedUpdate(field("version") ?: return null, field("sha256") ?: return null, field("at") ?: return null)
    }

    internal fun failedUpdateReason(file: File): String? {
        val text = runCatching { file.readText().removePrefix("\uFEFF") }.getOrNull() ?: return null
        return Regex("\"reason\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
    }

    /**
     * True only when [file] records a rollback caused by the new app failing to start (`dead`, `timeout`,
     * `open_failed`, or a legacy record without `reason`). Transient swap errors (`app_still_running`,
     * `move_old_failed`, `move_new_failed`) never permanently block a healthy version.
     */
    internal fun isStartupRollback(file: File): Boolean {
        if (failedUpdate(file) == null) return false
        val reason = failedUpdateReason(file)
        return reason == null || reason in STARTUP_ROLLBACK_REASONS
    }

    internal fun failedInstall(file: File): FailedInstall? {
        val text = runCatching { file.readText().removePrefix("\uFEFF") }.getOrNull() ?: return null
        fun field(name: String) = Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
        val reason = field("reason") ?: return null
        val code = Regex("\"code\"\\s*:\\s*(-?\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val at = field("at") ?: return null
        val version = field("version").orEmpty()
        return FailedInstall(reason, code, at, version)
    }

    private val STARTUP_ROLLBACK_REASONS = setOf("dead", "timeout", "open_failed")

    /** When the folder last changed its name or place (a renamed folder keeps its contents' times). */
    private fun ctime(file: File): Long = runCatching {
        (Files.getAttribute(file.toPath(), "unix:ctime", java.nio.file.LinkOption.NOFOLLOW_LINKS) as java.nio.file.attribute.FileTime).toMillis()
    }.getOrDefault(file.lastModified())
}
