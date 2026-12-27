package com.ks.utility.appupdate

import java.io.File
import kotlin.system.exitProcess

/**
 * Installs a downloaded desktop update (specs/app-update.md). [install] checks the release's
 * signature and, on a Mac, replaces the app and opens it again. [open] hands the file to the
 * system and quits the app so it can be replaced, without installing anything silently: the
 * system's own installer or Finder does the rest, with the person watching.
 *
 * - **Windows:** marks the installer as downloaded from the internet (`Zone.Identifier`, zone 3,
 *   so SmartScreen checks it), calls [beforeQuit] and quits at once; a hidden PowerShell process
 *   ([windowsRelaunchCommand]) starts the installer (`msiexec /i` for an `.msi`) when this process
 *   has ended, so no file it replaces is locked, and when it succeeds (0 or 3010) starts the app
 *   again from the same path.
 * - **macOS:** quarantines the disk image as a browser download would (so Gatekeeper checks it),
 *   opens it, and returns [Opened.MAC] so the app shows `common.appUpdate.openedMacCloses`; after
 *   [quitAfterMs] it calls [beforeQuit] and quits, because Finder cannot replace a running app.
 *
 * [beforeQuit] saves what the app must keep (settings, a playlist position). The other
 * parameters are for tests.
 */
class DesktopInstaller(
    /** The app's name as people see it, recorded in the macOS quarantine mark (e.g. KS JaiPlayer). */
    private val appName: String,
    private val beforeQuit: () -> Unit,
    private val quitAfterMs: Long = MAC_QUIT_AFTER_MS,
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val run: (List<String>, Boolean) -> Unit = ::runProcess,
    private val exit: () -> Unit = { exitProcess(0) },
    private val later: (Long, () -> Unit) -> Unit = ::afterDelay,
    /** The program to start again after a Windows install; null starts nothing. */
    private val program: () -> File? = ::runningProgram,
) {
    enum class Opened { MAC, WINDOWS }

    /**
     * What an app trusts: the update key's public keys ([UpdateSignature.check]), its own macOS
     * bundle ID, and the version it runs.
     */
    class Trust(val publicKeys: List<String>, val bundleId: String, val currentVersion: String) {
        /** What a KS-Suite app trusts: the suite's keys ([SUITE_PUBLIC_KEYS]). */
        constructor(bundleId: String, currentVersion: String) : this(SUITE_PUBLIC_KEYS, bundleId, currentVersion)
    }

    /** Why an update was not installed in place but handed to the system as [open] does. */
    enum class Why {
        /** Windows shows its own installer. */
        NOT_MAC,
        /** No longer happens: an update without a signature is refused ([Refusal.SIGNATURE]). Kept so that apps which name it still build. */
        NOT_SIGNED,
        /** This runtime cannot check signatures (`jdk.crypto.ec` is missing). */
        CANNOT_CHECK,
        /** A DEV build never updates itself. */
        DEV_BUILD,
        /** The program does not run from an app bundle. */
        NOT_PACKAGED,
        /** The app runs from its disk image. */
        DISK_IMAGE,
        /** macOS runs a copy of the app from elsewhere (translocation). */
        TRANSLOCATED,
        /** The app or its folder cannot be written to. */
        NOT_WRITABLE,
        /** The quarantine mark could not be taken off the staged app (KU-038): Gatekeeper must check it. */
        QUARANTINE_REMAINS,
    }

    sealed interface Installation {
        /** The new version is ready: the app quits shortly and opens again (`common.appUpdate.installing`). */
        data object Installing : Installation

        /** Handed to the system; say what [open] says for [how] (`openedMacCloses`, `openedWindows`). */
        data class Handed(val how: Opened, val why: Why) : Installation
    }

    /** What an update failed to prove. Nothing was opened or changed (`common.appUpdate.refused`). */
    enum class Refusal {
        SIGNATURE, CHECKSUM, WRONG_APP, NOT_NEWER,

        /** This very file was installed before and rolled back because the new app did not start (KU-067); [install] with `retryFailed` tries it again. */
        PREVIOUSLY_FAILED,
    }

    class RefusedException(val reason: Refusal) : SecurityException("The update was refused: $reason")

    /**
     * Installs the downloaded [file] and opens the app again, after checking it against the
     * release's own signature: [sums] is the release's `SHA256SUMS` as downloaded and [signature]
     * the text of `SHA256SUMS.sig`, or null when the release has none (refused with
     * [Refusal.SIGNATURE]). [file] must keep its name from the release.
     *
     * The signature must be by one of [Trust.publicKeys] and the file's checksum must be the one
     * signed for its name; on a Mac the app in the image must have [Trust.bundleId] and a higher
     * version than the one running. Anything else throws [RefusedException]. An update that passes
     * is put in place of the running app once it has quit, without Gatekeeper's check; where that
     * cannot be done ([Why]) it goes to [open], which keeps Gatekeeper's check.
     *
     * Blocking (the image is copied): not for the interface's thread.
     */
    fun install(file: File, sums: ByteArray, signature: String?, trust: Trust): Installation =
        install(file, sums, signature, trust, retryFailed = false)

    /**
     * [install], with the choice of trying again a file that was installed before and rolled back
     * because the new app did not start (KU-067): without [retryFailed] that file is refused with
     * [Refusal.PREVIOUSLY_FAILED] and nothing is changed; with it the record is cleared first.
     * A different file (a fixed build has another checksum) is never refused for this.
     */
    fun install(file: File, sums: ByteArray, signature: String?, trust: Trust, retryFailed: Boolean): Installation =
        install(file, sums, signature, trust, runningBundle(), ProcessHandle.current().pid(), UpdateConfirm.userHome(), retryFailed)

    internal fun install(
        file: File,
        sums: ByteArray,
        signature: String?,
        trust: Trust,
        running: File?,
        pid: Long,
        home: File = UpdateConfirm.userHome(),
        retryFailed: Boolean = false,
        graceSeconds: Int = UpdateConfirm.GRACE_SECONDS,
        ceilingSeconds: Int = UpdateConfirm.CEILING_SECONDS,
    ): Installation {
        fun hand(why: Why) = Installation.Handed(open(file, if (windows) UpdateConfirm.failedInstallFile(trust.bundleId) else null, versionFromFileName(file.name)), why)
        // An unsigned update is never handed on: nothing shows that the release workflow made it.
        if (signature == null) throw RefusedException(Refusal.SIGNATURE)
        when (UpdateSignature.check(sums, signature, trust.publicKeys)) {
            UpdateSignature.Check.VALID -> Unit
            UpdateSignature.Check.INVALID -> throw RefusedException(Refusal.SIGNATURE)
            // Unchecked, but the checksum below still holds and the system still looks at it.
            UpdateSignature.Check.UNAVAILABLE -> {
                checkSum(file, sums)
                return hand(Why.CANNOT_CHECK)
            }
        }
        checkSum(file, sums)
        if (!mac) return hand(Why.NOT_MAC)
        require(file.name.endsWith(".dmg", ignoreCase = true)) { "not a disk image: ${file.name}" }
        if (AppUpdate.isDevBuild(trust.currentVersion)) return hand(Why.DEV_BUILD)
        if (running == null) return hand(Why.NOT_PACKAGED)
        blockedBy(running)?.let { return hand(it) }
        val installed = bundleInfo(running) ?: return hand(Why.NOT_PACKAGED)
        if (installed.id != trust.bundleId) throw RefusedException(Refusal.WRONG_APP)

        val app = running.absoluteFile
        val new = UpdateConfirm.stagedFile(app)
        val old = UpdateConfirm.previousFile(app)
        val sha256 = UpdateSignature.checksum(sums, file.name).orEmpty()
        val failedFile = UpdateConfirm.failedFile(trust.bundleId, home)
        if (retryFailed) failedFile.delete()
        else if (UpdateConfirm.isStartupRollback(failedFile) && UpdateConfirm.failedUpdate(failedFile)?.sha256.equals(sha256, ignoreCase = true)) {
            throw RefusedException(Refusal.PREVIOUSLY_FAILED)
        }
        var newVersion = ""
        withAppIn(file, trust.bundleId) { source, info ->
            newVersion = info.version
            // The version inside, so an older signed release cannot be played again.
            if (!AppUpdate.isNewer(info.version, installed.version)) throw RefusedException(Refusal.NOT_NEWER)
            new.deleteRecursivelyNoFollow()
            try {
                output("/usr/bin/ditto", source.path, new.path)
            } catch (e: Exception) {
                new.deleteRecursivelyNoFollow()
                throw e
            }
        } ?: throw RefusedException(Refusal.WRONG_APP)
        // Checked by us now; without this Gatekeeper would stop an update it was told to check.
        // If that fails, or any mark is left, the app is never put in place: it would stay
        // quarantined and Gatekeeper would only offer "Move to Bin" (KU-038).
        runCatching { output("/usr/bin/xattr", "-dr", "com.apple.quarantine", new.path) }
        if (quarantineRemains(new)) {
            new.deleteRecursivelyNoFollow()
            return hand(Why.QUARANTINE_REMAINS)
        }
        // Not deleted until the new app has shown that it started: the old one is kept beside it (KU-067).
        val nonce = UpdateConfirm.newNonce()
        val state = UpdateConfirm.stateFile(app)
        UpdateConfirm.writeState(app, nonce, newVersion)
        val script = File.createTempFile("ks-update-", ".sh").apply { writeText(SWAP_SCRIPT) }
        run(detached(swapCommand(script, pid, app, new, old, state, nonce, newVersion, sha256, failedFile, graceSeconds, ceilingSeconds)), false)
        later(INSTALL_QUIT_AFTER_MS) {
            beforeQuit()
            exit()
        }
        return Installation.Installing
    }

    private fun checkSum(file: File, sums: ByteArray) {
        val expected = UpdateSignature.checksum(sums, file.name)
        if (expected == null || !Sha256.matches(Sha256.hex(file), expected)) throw RefusedException(Refusal.CHECKSUM)
    }

    /** Deletes a folder without going through links in it (an app bundle has some). */
    private fun File.deleteRecursivelyNoFollow() {
        if (!exists()) return
        output("/bin/rm", "-rf", path)
    }

    private val windows get() = osName.startsWith("Windows", ignoreCase = true)
    private val mac get() = osName.lowercase().let { it.contains("mac") || it.contains("darwin") }

    /** Opens [file] (a `.dmg`, `.msi` or `.exe`); throws for another system or file, so the app shows `openFailed`. */
    fun open(file: File): Opened = open(file, failed = null, version = "")

    internal fun open(file: File, failed: File?, version: String): Opened {
        val name = file.name.lowercase()
        if (windows) {
            require(name.endsWith(".msi") || name.endsWith(".exe")) { "not a Windows installer: ${file.name}" }
            markFromInternet(file)
            run(windowsRelaunchCommand(file, ProcessHandle.current().pid(), program(), failed, version), false)
            beforeQuit()
            exit()
            return Opened.WINDOWS
        }
        require(mac) { "updates are installed by this helper only on macOS and Windows" }
        require(name.endsWith(".dmg")) { "not a disk image: ${file.name}" }
        runCatching { run(listOf("xattr", "-w", "com.apple.quarantine", quarantineValue(appName), file.path), true) }
        run(listOf("open", file.path), true)
        later(quitAfterMs) {
            beforeQuit()
            exit()
        }
        return Opened.MAC
    }

    companion object {
        /** How long the Mac app shows that it now closes before it quits (6 s). */
        const val MAC_QUIT_AFTER_MS = 6_000L

        /** How long the Mac app shows that it installs before it quits to be replaced (1.5 s). */
        const val INSTALL_QUIT_AFTER_MS = 1_500L

        /**
         * The public keys of the KS-Suite update key, the one in use and the spare (made
         * 2026-12-01); a release signed by either is accepted. Public: the private keys are the
         * owner's (specs/release-workflow.md, "Update signature").
         */
        val SUITE_PUBLIC_KEYS: List<String> = listOf(
            "MCowBQYDK2VwAyEA6mIx9vHeHPRrm15yIMKhVJW+t8bbUAa0FVx5/gkKxRQ=",
            "MCowBQYDK2VwAyEAtrGyXoLmofDh0lzNt4J4FGHUqG8mdovcIqk6W1UnWwA=",
        )

        /** The command that starts a Windows installer. */
        fun windowsCommand(file: File): List<String> =
            if (file.name.endsWith(".msi", ignoreCase = true)) listOf("msiexec", "/i", file.path) else listOf(file.path)

        /**
         * Starts the installer once the process [pid] (this app) has ended, so that no file of the app is
         * locked when it is replaced (decision D67); after 30 s it starts anyway. The installer opens with
         * its own window; Windows' own PowerShell does the waiting, with no script file. Does not open
         * the app again: [open] uses [windowsRelaunchCommand] from v0.33.2.
         */
        fun windowsCommandAfterQuit(file: File, pid: Long): List<String> {
            val path = "'" + file.path.replace("'", "''") + "'"
            val start = if (file.name.endsWith(".msi", ignoreCase = true)) {
                "Start-Process -FilePath msiexec.exe -ArgumentList @('/i', ([char]34 + $path + [char]34))"
            } else {
                "Start-Process -FilePath $path"
            }
            return listOf(
                "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command",
                "Wait-Process -Id $pid -Timeout 30 -ErrorAction SilentlyContinue; $start",
            )
        }

        /**
         * The Windows update script, one file for Kotlin and Rust (`shared/app-update/windows-relaunch.ps1`,
         * copied into this module's resources by the build): waits for the app to end, runs the
         * installer visibly and, when it exits with 0 or 3010, starts the app again.
         */
        internal val WINDOWS_RELAUNCH_SCRIPT: String by lazy {
            checkNotNull(DesktopInstaller::class.java.getResourceAsStream("windows-relaunch.ps1")) { "windows-relaunch.ps1 is missing from the jar" }
                .use { it.readBytes().toString(Charsets.UTF_8) }
        }

        /**
         * [text] as a PowerShell single-quoted string. Inside one only a single quote is special, and
         * PowerShell also takes the typographic ones (U+2018 to U+201B) for it, so each is doubled.
         */
        fun powershellLiteral(text: String): String = buildString {
            append('\'')
            for (c in text) {
                if (c == '\'' || c in '\u2018'..'\u201B') append(c)
                append(c)
            }
            append('\'')
        }

        /**
         * The whole script [windowsRelaunchCommand] runs: the app's process [pid], the [installer] and
         * the program to start again ([app]; null starts nothing), then the shared script.
         */
        fun windowsRelaunchScript(installer: File, pid: Long, app: File?): String =
            "\$AppPid = $pid\r\n\$Installer = ${powershellLiteral(installer.path)}\r\n" +
                "\$App = ${powershellLiteral(app?.path.orEmpty())}\r\n$WINDOWS_RELAUNCH_SCRIPT"

        internal fun windowsRelaunchScript(installer: File, pid: Long, app: File?, failed: File?, version: String): String =
            if (failed == null && version.isEmpty()) {
                windowsRelaunchScript(installer, pid, app)
            } else {
                "\$AppPid = $pid\r\n\$Installer = ${powershellLiteral(installer.path)}\r\n" +
                    "\$App = ${powershellLiteral(app?.path.orEmpty())}\r\n" +
                    "\$Failed = ${powershellLiteral(failed?.path.orEmpty())}\r\n" +
                    "\$Version = ${powershellLiteral(version)}\r\n$WINDOWS_RELAUNCH_SCRIPT"
            }

        internal fun versionFromFileName(name: String): String =
            Regex("""-v(\d{1,9}(?:\.\d{1,9}){1,3})(?![\d.]*\d)""").find(name)?.groupValues?.get(1).orEmpty()

        /** [script] as PowerShell's `-EncodedCommand` takes it: base64 of its UTF-16LE bytes. */
        fun powershellEncoded(script: String): String =
            java.util.Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))

        /**
         * The command that starts the hidden PowerShell process of a Windows update (decision D67): it
         * waits for the process [pid] (this app) to end, runs [installer] visibly and waits for it, and
         * when that exits with 0 or 3010 starts [app] again from the same path (an MSI upgrade keeps
         * the folder). Every path is inside the encoded script, never pasted into the line.
         */
        fun windowsRelaunchCommand(installer: File, pid: Long, app: File?): List<String> = listOf(
            powershellExe(), "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
            "-EncodedCommand", powershellEncoded(windowsRelaunchScript(installer, pid, app)),
        )

        internal fun windowsRelaunchCommand(installer: File, pid: Long, app: File?, failed: File?, version: String): List<String> = listOf(
            powershellExe(), "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
            "-EncodedCommand", powershellEncoded(windowsRelaunchScript(installer, pid, app, failed, version)),
        )

        private fun powershellExe(): String =
            System.getenv("SystemRoot")?.takeIf { it.isNotEmpty() }?.let { "$it\\System32\\WindowsPowerShell\\v1.0\\powershell.exe" } ?: "powershell.exe"

        /**
         * The packaged program this app runs as: jpackage's launcher sets `jpackage.app-path`; else
         * the process's own program, unless that is a bare `java` (a run from Gradle), which is not
         * started again.
         */
        internal fun runningProgram(): File? {
            System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() }?.let { return File(it) }
            val command = ProcessHandle.current().info().command().orElse(null) ?: return null
            val name = File(command).name.lowercase()
            return if (name == "java.exe" || name == "javaw.exe" || name == "java") null else File(command)
        }

        /** The `com.apple.quarantine` value of a download: flags 0081, no time, the app as the downloader. */
        fun quarantineValue(appName: String): String = "0081;00000000;${appName.replace(";", " ")};"

        /** The internet zone mark of a Windows download. */
        const val ZONE_IDENTIFIER = "[ZoneTransfer]\r\nZoneId=3\r\n"

        private fun markFromInternet(file: File) {
            runCatching { File(file.path + ":Zone.Identifier").writeText(ZONE_IDENTIFIER) }
        }

        private fun runProcess(command: List<String>, wait: Boolean) {
            val builder = ProcessBuilder(command)
            // What is not waited for outlives the app, so it must not write into the app's pipes.
            if (!wait) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
            val p = builder.start()
            if (wait) p.waitFor()
        }

        private fun afterDelay(ms: Long, action: () -> Unit) {
            Thread({
                Thread.sleep(ms)
                action()
            }, "update-quit").apply { isDaemon = true }.start()
        }
    }
}
