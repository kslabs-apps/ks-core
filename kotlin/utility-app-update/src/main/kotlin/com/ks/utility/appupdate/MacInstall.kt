package com.ks.utility.appupdate

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/*
 * The Mac's part of a signed update (specs/app-update.md, "Signed updates"): reading the app in
 * a disk image, copying it beside the running one, and the script that swaps them once the app
 * has quit. Only macOS's own tools.
 */

/** What an app bundle's `Info.plist` says it is. */
internal data class BundleInfo(val id: String, val version: String)

/** Runs [command] and gives what it printed; throws [IOException] when it fails or takes minutes. */
internal fun output(vararg command: String): String {
    val p = ProcessBuilder(*command).redirectErrorStream(true).start()
    p.outputStream.close()
    // Read as it runs, so a long output never blocks it.
    var text = ""
    val reader = Thread { text = p.inputStream.bufferedReader().readText() }.apply { start() }
    if (!p.waitFor(5, TimeUnit.MINUTES)) {
        p.destroyForcibly()
        throw IOException("${command.first()} took too long")
    }
    reader.join()
    if (p.exitValue() != 0) throw IOException("${command.first()} failed (${p.exitValue()}): ${text.trim().take(500)}")
    return text
}

internal fun bundleInfo(app: File): BundleInfo? {
    val plist = File(app, "Contents/Info.plist")
    if (!plist.isFile) return null
    fun value(key: String) = runCatching { output("/usr/libexec/PlistBuddy", "-c", "Print :$key", plist.path).trim() }.getOrNull()
    return BundleInfo(value("CFBundleIdentifier") ?: return null, value("CFBundleShortVersionString") ?: return null)
}

/** The `.app` the running program was started from (jpackage sets the property); null otherwise. */
internal fun runningBundle(appPath: String? = System.getProperty("jpackage.app-path")): File? {
    if (appPath.isNullOrEmpty()) return null
    return generateSequence(File(appPath)) { it.parentFile }.firstOrNull { it.name.endsWith(".app") }
}

/** Why [app] cannot be replaced where it is; null when it can. */
internal fun blockedBy(app: File): DesktopInstaller.Why? {
    val path = app.absoluteFile.invariantSeparatorsPath
    val parent = app.absoluteFile.parentFile
    return when {
        "/AppTranslocation/" in path -> DesktopInstaller.Why.TRANSLOCATED
        // A disk image is read-only; another volume that can be written to is fine.
        path.startsWith("/Volumes/") && !app.canWrite() -> DesktopInstaller.Why.DISK_IMAGE
        parent == null || !parent.canWrite() || !app.canWrite() -> DesktopInstaller.Why.NOT_WRITABLE
        else -> null
    }
}

/**
 * The ways to mount [dmg] out of sight, read-only, at [mount], in the order to try them: newer
 * macOS calls `hdiutil attach` deprecated (KU-036) and has `diskutil image attach`; older macOS
 * has only `hdiutil`.
 */
internal fun attachCommands(dmg: File, mount: File): List<List<String>> = listOf(
    listOf("/usr/sbin/diskutil", "image", "attach", "--mountOptions", "nobrowse", "--readOnly", "--mountPoint", mount.path, dmg.path),
    listOf("/usr/bin/hdiutil", "attach", "-nobrowse", "-readonly", "-noautoopen", "-mountpoint", mount.path, dmg.path),
)

/** The ways to let the image at [mount] go, in the order to try them (the last forces it). */
internal fun detachCommands(mount: File): List<List<String>> = listOf(
    listOf("/usr/sbin/diskutil", "eject", mount.path),
    listOf("/usr/bin/hdiutil", "detach", mount.path),
    listOf("/usr/bin/hdiutil", "detach", "-force", mount.path),
)

/** Runs each command until one succeeds (exit 0; a warning on stderr is not a failure); the last error otherwise. */
internal fun firstThatWorks(commands: List<List<String>>): String {
    var last: Exception = IOException("no command")
    for (c in commands) {
        try {
            return output(*c.toTypedArray())
        } catch (e: IOException) {
            last = e
        }
    }
    throw last
}

/**
 * Mounts [dmg] out of sight, finds the app with [bundleId] in it and gives it to [use]; the image
 * is let go afterwards. Null when it holds no such app.
 */
internal fun <T> withAppIn(dmg: File, bundleId: String, use: (File, BundleInfo) -> T): T? {
    val mount = java.nio.file.Files.createTempDirectory("ks-update-").toFile()
    try {
        firstThatWorks(attachCommands(dmg, mount))
        try {
            val found = mount.listFiles().orEmpty()
                .filter { it.name.endsWith(".app") && it.isDirectory && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .firstNotNullOfOrNull { app -> bundleInfo(app)?.takeIf { it.id == bundleId }?.let { app to it } }
                ?: return null
            return use(found.first, found.second)
        } finally {
            runCatching { firstThatWorks(detachCommands(mount)) }
        }
    } finally {
        // Empty once detached; never deleted with contents, which would be the image's.
        mount.delete()
    }
}

/**
 * The swap script, one file for Kotlin and Rust (`shared/app-update/mac-swap.sh`, copied into this
 * module's resources by the build): waits for the app to quit, puts the new app in place, opens it
 * and keeps the old one until the new one has shown that it started, else puts the old one back
 * (KU-067). See the file for its arguments.
 */
internal val SWAP_SCRIPT: String = checkNotNull(UpdateConfirm::class.java.getResourceAsStream("mac-swap.sh")) { "mac-swap.sh is missing from the jar" }
    .use { it.readBytes().toString(Charsets.UTF_8) }

/** The command that runs [script] (see the script for the arguments); [new] is staged beside [app], [old] is where the old app is kept. */
internal fun swapCommand(
    script: File,
    pid: Long,
    app: File,
    new: File,
    old: File,
    state: File,
    nonce: String,
    version: String,
    sha256: String,
    failed: File,
    graceSeconds: Int = UpdateConfirm.GRACE_SECONDS,
    ceilingSeconds: Int = UpdateConfirm.CEILING_SECONDS,
): List<String> = listOf(
    "/bin/sh", script.path, pid.toString(), app.path, new.path, old.path, "/usr/bin/open", state.path, nonce, version, sha256, failed.path,
    graceSeconds.toString(), ceilingSeconds.toString(),
)

/**
 * [command] in a process group of its own, started by a shell that ends at once, ignoring hang-up:
 * the script outlives the app and what is sent to the app's own group (a Force Quit of its process
 * tree, a hang-up of its session). The Rust installer does the same with `process_group(0)`.
 */
internal fun detached(command: List<String>): List<String> =
    listOf("/bin/sh", "-c", "trap '' HUP; set -m; \"\$@\" </dev/null >/dev/null 2>&1 &", "sh") + command

/** True when [app], or anything inside it, still has a quarantine mark, or when that cannot be told (KU-038). */
internal fun quarantineRemains(app: File): Boolean =
    runCatching { "com.apple.quarantine" in output("/usr/bin/xattr", "-lr", app.path) }.getOrDefault(true)
