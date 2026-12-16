package com.ks.utility.appupdate

import com.ks.utility.appupdate.DesktopInstaller.Installation
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The update swap on a Mac, case by case (KU-067; shared/app-update/test/cases.tsv, the same table the Rust
 * `swap_matrix` test reads): the previous app is kept until the new one has shown that it started and
 * comes back, with a failed-update.json, when it did not; a failed or interrupted swap (SIGKILL and SIGTERM
 * at nine steps) never loses the old app or the person's data. Each case runs in its own temporary folder
 * with its own HOME and Applications folder, never the real ones (every path is checked, and the `mv` and
 * `rm` stand-ins refuse any path outside the case folder). The staging and the swap command are the
 * installer's own (`DesktopInstaller.install` for the `full` cases); the script is the shared one.
 * `a3` and `c3` use the real `/usr/bin/open` and only run with KS_TEST_REAL_OPEN=1.
 */
class SwapMatrixTest {
    private val mac = System.getProperty("os.name").startsWith("Mac")

    private class Case(val c: Map<String, String>) {
        val name get() = c.getValue("name")
        operator fun get(key: String) = c.getValue(key).let { if (it == "-") "" else it }
    }

    private fun shared(): File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .map { File(it, "shared/app-update") }.first { File(it, "mac-swap.sh").isFile }

    private fun cases(shared: File): List<Case> {
        val lines = File(shared, "test/cases.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        val head = lines.first().split('\t')
        return lines.drop(1).map { l -> Case(head.zip(l.split('\t')).toMap()) }
    }

    @Test fun theSwapKeepsTheOldAppUntilTheNewOneHasStartedAndNeverLosesData() { // issue: KU-067 // issue: KU-074 // issue: KU-075
        if (!mac) return
        val shared = shared()
        assertEquals(File(shared, "mac-swap.sh").readText(), SWAP_SCRIPT, "the jar carries the shared script")
        val root = Files.createTempDirectory("ks-swap-matrix").toFile().canonicalFile
        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val realOpen = System.getenv("KS_TEST_REAL_OPEN") == "1"
        val pool = Executors.newFixedThreadPool(6)
        try {
            val all = cases(shared)
            assertTrue(all.size >= 30, "the table is read")
            val results = all.filter { realOpen || it["opener"] != "real" }.map { c -> c to pool.submit(Callable { runCase(root, shared, c, keys) }) }
            val problems = results.flatMap { (c, f) -> runCatching { f.get() }.getOrElse { listOf("${c.name}: ${it.cause ?: it}") } }
            if (problems.isNotEmpty()) fail("${problems.size} differences (case folders kept in $root):\n" + problems.joinToString("\n"))
            // No image stays mounted, and no process of a case stays.
            assertTrue(root.path !in output("/sbin/mount"), "a volume of this test is still mounted")
            output("/bin/rm", "-rf", root.path)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun write(f: File, text: String, executable: Boolean = false) {
        f.parentFile.mkdirs()
        f.writeText(text)
        Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString(if (executable) "rwxr-xr-x" else "rw-r--r--"))
    }

    /** A fake program: it logs, and as the mode says exits, keeps running, or writes its signs to the state file like the helper does. */
    private fun exe(version: String, mode: String, marker: File, state: File): String {
        val head = "#!/bin/sh\nM=\"${marker.path}\"; S=\"${state.path}\"\nN=\$(sed -n 's/^nonce //p' \"\$S\" 2>/dev/null)\necho \"started $version ($mode)\" >> \"\$M\"\n"
        val started = "[ ! -f \"\$S\" ] || echo \"started \$N\" >> \"\$S\"\n"
        val confirmed = "[ ! -f \"\$S\" ] || echo \"confirmed \$N\" >> \"\$S\"\n"
        val stay = "/bin/sleep 30\n"
        return head + when (mode) {
            "exit0" -> "exit 0\n"
            "crash" -> "exit 3\n"
            "exit1s" -> "/bin/sleep 1\nexit 0\n"
            "adopt" -> started + "/bin/sleep 1\n" + confirmed + stay
            "late" -> started + "/bin/sleep 3\n" + confirmed + stay
            "hang" -> started + stay
            "dropold" -> started + "O=\"${UpdateConfirm.previousFile(File(state.parentFile, "Player.app")).path}\"\ncase \"\$O\" in */ks-swap-matrix*/Applications/.Player.app.previous) /bin/rm -rf \"\$O\" ;; esac\n" + stay
            "diestarted" -> started + "/bin/sleep 1\nexit 0\n"
            else -> stay
        }
    }

    private fun fakeApp(dir: File, version: String, mode: String, marker: File, state: File): File {
        val app = File(dir, "Player.app")
        write(
            File(app, "Contents/Info.plist"),
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict>" +
                "<key>CFBundleIdentifier</key><string>com.example.player</string><key>CFBundleExecutable</key><string>Player</string>" +
                "<key>LSBackgroundOnly</key><true/>" + // with the real `open`: no Dock icon, no focus
                "<key>CFBundleName</key><string>Player</string><key>CFBundlePackageType</key><string>APPL</string>" +
                "<key>CFBundleShortVersionString</key><string>$version</string></dict></plist>",
        )
        write(File(app, "Contents/MacOS/Player"), exe(version, mode, marker, state), executable = true)
        write(File(app, "Contents/Resources/payload.txt"), "resources of $version\n" + "x".repeat(2048))
        return app
    }

    private fun inside(f: File, root: File): File {
        val real = File(f.absoluteFile.parentFile.canonicalFile, f.name)
        check(real.path.startsWith(root.path + "/")) { "GUARD: ${real.path} is outside ${root.path}" }
        return real
    }

    private fun runCase(root: File, shared: File, c: Case, keys: KeyPair): List<String> {
        val casedir = inside(File(root, c.name), root)
        val apps = File(casedir, "Applications")
        val home = File(casedir, "home")
        val marker = File(home, "launch.log")
        listOf(apps, home, File(casedir, "tmp"), File(casedir, "content"), File(casedir, "dmg")).forEach { check(it.path.startsWith(casedir.path)); it.mkdirs() }
        // The person's data, outside the bundle: hashed by the driver before and after.
        val data = File(home, "Library/Application Support/Player")
        write(File(data, "library.db"), (0 until 4096).map { 'a' + (it % 26) }.joinToString(""))
        write(File(data, "settings.json"), "{\"theme\":\"dark\",\"language\":\"hi\"}\n")
        write(File(home, ".config/player/token.txt"), "TEST-TOKEN-NOT-REAL\n")
        val state = File(apps, ".Player.app.update-state")
        val installed = fakeApp(apps, "1.0.0", "stay", marker, state)
        val new = UpdateConfirm.stagedFile(installed)
        val old = UpdateConfirm.previousFile(installed)
        if (c["stale"] == "yes") {
            check(fakeApp(File(casedir, "stale-src"), "0.9.0", "stay", marker, state).renameTo(old))
            write(File(casedir, "unused"), "")
        }
        val blocked = c["blocked"] == "yes"
        if (blocked) {
            write(File(new, "keep.txt"), "blocked")
            check(ProcessBuilder("/usr/bin/chflags", "-R", "uchg", new.path).start().waitFor() == 0)
        }
        val failedFile = UpdateConfirm.failedFile("com.example.player", home)
        val sha: String
        var argv: List<String>
        var pidmode = c["pid"]
        val opener = if (c["opener"] == "real") "/usr/bin/open" else "open"
        if (c["path"] == "full") {
            val content = File(casedir, "content")
            fakeApp(content, "1.1.0", c["exe"], marker, state)
            val dmg = File(casedir, "dmg/player-v1.1.0-macos-arm64.dmg")
            output("/usr/bin/hdiutil", "create", "-quiet", "-srcfolder", content.path, "-volname", "Player", "-ov", dmg.path)
            val sums = "${Sha256.hex(dmg)}  ${dmg.name}\n".toByteArray()
            sha = Sha256.hex(dmg)
            val signature = Signature.getInstance("Ed25519").run { initSign(keys.private); update(sums); Base64.getEncoder().encodeToString(sign()) }
            val trust = DesktopInstaller.Trust(listOf(Base64.getEncoder().encodeToString(keys.public.encoded)), "com.example.player", "1.0.0")
            val ran = mutableListOf<List<String>>()
            val installer = DesktopInstaller("Player", { }, osName = "Mac OS X", run = { cmd, _ -> ran += cmd }, exit = {}, later = { _, a -> a() })
            val result = runCatching { installer.install(dmg, sums, signature, trust, installed, 0, home, false, c["grace"].toInt(), c["ceiling"].toInt()) }
            File(casedir, "staging.txt").writeText("install returned: $result\n")
            if (result.getOrNull() == Installation.Installing) {
                val cmd = ran.single()
                check(cmd.take(4) == listOf("/bin/sh", "-c", cmd[2], "sh") && "set -m" in cmd[2] && "trap '' HUP" in cmd[2]) { "the script is not started in a group of its own: $cmd" }
                val inner = cmd.drop(4).toMutableList()
                val original = File(inner[1])
                check(original.name.startsWith("ks-update-") && original.readText() == SWAP_SCRIPT)
                val mine = File(File(casedir, "tmp"), original.name)
                write(mine, original.readText())
                original.delete()
                inner[1] = mine.path
                inner[6] = opener
                argv = inner
            } else {
                pidmode = "none"
                argv = listOf("/usr/bin/true", "none", "0", installed.path, new.path, old.path)
            }
        } else {
            // The same staging in a faster way: the new app is put beside the old one, then the installer's own command is built.
            val staged = fakeApp(File(casedir, "content"), "1.1.0", c["exe"], marker, state)
            check(staged.renameTo(new))
            sha = "5".repeat(64)
            val nonce = UpdateConfirm.newNonce()
            UpdateConfirm.writeState(installed, nonce, "1.1.0")
            val script = File(File(casedir, "tmp"), "ks-update-fast.sh")
            write(script, SWAP_SCRIPT)
            argv = swapCommand(script, 0, installed, new, old, state, nonce, "1.1.0", sha, failedFile, c["grace"].toInt(), c["ceiling"].toInt()).toMutableList().also { it[6] = opener }
        }
        val driver = File(shared, "test/swapcase.sh")
        val pb = ProcessBuilder(listOf("bash", driver.path, casedir.path, c["fault"], pidmode, "--") + argv)
        pb.environment()["AST_GUARD"] = root.path
        if (c["openFails"].isNotEmpty()) pb.environment()["AST_OPEN_FAILS_FOR"] = c["openFails"]
        pb.redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        check(pb.start().waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) { "the driver did not end" }
        ProcessBuilder("/usr/bin/chflags", "-R", "nouchg", casedir.path).start().waitFor()
        val verdict = File(casedir, "verdict.txt").readLines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        val problems = mutableListOf<String>()
        fun expect(what: String, expected: String, actual: String) { if (expected != actual) problems += "${c.name}: $what is '$actual', expected '$expected'" }
        val appText = verdict.getValue("app_at_original_path")
        expect("app at its path", c["expApp"], if (appText == "ABSENT") "ABSENT" else appText.substringAfter("version=").substringBefore(' '))
        expect("old app restorable", c["expOld"], if (verdict.getValue("old_recoverable").startsWith("YES")) "yes" else "no")
        expect("failed-update.json", c["expFailed"], if (verdict.getValue("failed_update").contains(sha)) "yes" else "no")
        expect("state file left", c["expState"], verdict.getValue("state_file_left"))
        expect("script left", c["expScript"], verdict.getValue("script_file_left"))
        expect("entries in Applications", c["expEntries"], verdict.getValue("applications_entries").trim())
        if (!verdict.getValue("test_data").startsWith("UNCHANGED")) problems += "${c.name}: the person's data changed"
        if (c["expPolls"].isNotEmpty()) {
            val (min, max) = c["expPolls"].split('-').map { it.toInt() }
            val polls = verdict.getValue("polls").toInt()
            if (polls !in min..max) problems += "${c.name}: looked $polls times for the program, expected ${c["expPolls"]}"
        }
        expect("refused paths", "0", verdict.getValue("guard_refusals"))
        if (problems.isEmpty()) output("/bin/rm", "-rf", casedir.path)
        return problems
    }
}
