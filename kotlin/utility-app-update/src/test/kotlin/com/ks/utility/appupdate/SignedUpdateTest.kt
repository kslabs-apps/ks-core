package com.ks.utility.appupdate

import com.ks.utility.appupdate.DesktopInstaller.Installation
import com.ks.utility.appupdate.DesktopInstaller.Refusal
import com.ks.utility.appupdate.DesktopInstaller.Why
import java.io.File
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

private const val ID = "com.example.player"
private val PROGRAM = File("C:\\Program Files\\Player\\Player.exe")

class SignedUpdateTest {
    private val folder: File = Files.createTempDirectory("ks-signed").toFile()
    private val key = newKey()
    private val spare = newKey()
    private val trust = DesktopInstaller.Trust(listOf(public(key), public(spare)), ID, "1.0.0")

    @AfterTest fun clean() {
        ProcessBuilder("rm", "-rf", folder.path).start().waitFor()
    }

    private fun newKey(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private fun public(k: KeyPair) = Base64.getEncoder().encodeToString(k.public.encoded)
    private fun sign(bytes: ByteArray, k: KeyPair = key): String = Signature.getInstance("Ed25519").run {
        initSign(k.private)
        update(bytes)
        Base64.getEncoder().encodeToString(sign())
    }

    private fun sums(vararg files: File) = files.joinToString("") { "${Sha256.hex(it)}  ${it.name}\n" }.toByteArray()

    private val commands = mutableListOf<List<String>>()
    private var quits = 0

    private fun installer(os: String = "Mac OS X", run: (List<String>, Boolean) -> Unit = { c, _ -> commands += c }) =
        DesktopInstaller("Player", { quits++ }, osName = os, run = run, exit = {}, later = { _, action -> action() }, program = { PROGRAM })

    private fun file(name: String, text: String = "image") = File(folder, name).apply { writeText(text) }

    @Test fun theSignatureOfEitherKeyIsAcceptedAndNoOtherIs() {
        val bytes = "abc  file\n".toByteArray()
        fun check(signature: String, keys: List<String> = trust.publicKeys) = UpdateSignature.check(bytes, signature, keys)
        assertEquals(UpdateSignature.Check.VALID, check(sign(bytes)))
        assertEquals(UpdateSignature.Check.VALID, check(sign(bytes, spare) + "\n"))
        assertEquals(UpdateSignature.Check.INVALID, check(sign(bytes, newKey())))
        assertEquals(UpdateSignature.Check.INVALID, check(sign("other".toByteArray())))
        assertEquals(UpdateSignature.Check.INVALID, check("not base64 !"))
        assertEquals(UpdateSignature.Check.INVALID, check(""))
        assertEquals(UpdateSignature.Check.INVALID, check(sign(bytes), emptyList()))
        // A key that cannot be read does not stop the other.
        assertEquals(UpdateSignature.Check.VALID, check(sign(bytes), listOf("rubbish", public(key))))
    }

    /** The release workflow signs with Node; both must agree (typescript/test/updateSign.test.ts has the same values). */
    @Test fun aSignatureMadeByTheReleaseToolIsAccepted() {
        val bytes = "0000000000000000000000000000000000000000000000000000000000000000  app-v1.1.0-macos-arm64.dmg\n".toByteArray()
        assertEquals(UpdateSignature.Check.VALID, UpdateSignature.check(bytes, NODE_SIGNATURE, listOf(NODE_PUBLIC_KEY)))
    }

    /** The suite's keys are made with openssl; skipped where there is none that makes Ed25519. */
    @Test fun aSignatureByAnOpensslKeyIsAcceptedWithItsPublicKeyInBase64() {
        val openssl = listOf("openssl", "/opt/homebrew/bin/openssl").firstOrNull { path ->
            runCatching { ProcessBuilder(path, "genpkey", "-algorithm", "ed25519").redirectErrorStream(true).start().apply { inputStream.readBytes() }.waitFor() == 0 }.getOrDefault(false)
        } ?: return println("Skipped: no openssl with Ed25519")
        fun run(vararg args: String) = assertEquals(0, ProcessBuilder(openssl, *args).redirectErrorStream(true).start().apply { inputStream.readBytes() }.waitFor(), args.joinToString(" "))
        val pem = File(folder, "key.pem")
        val der = File(folder, "pub.der")
        val sums = File(folder, "SHA256SUMS").apply { writeText("${"a".repeat(64)}  app.dmg\n") }
        val signature = File(folder, "sig.bin")
        run("genpkey", "-algorithm", "ed25519", "-out", pem.path)
        run("pkey", "-in", pem.path, "-pubout", "-outform", "DER", "-out", der.path)
        run("pkeyutl", "-sign", "-rawin", "-inkey", pem.path, "-in", sums.path, "-out", signature.path)
        assertEquals(44, der.length().toInt())
        val encoder = Base64.getEncoder()
        val trust = DesktopInstaller.Trust(listOf(encoder.encodeToString(der.readBytes())), ID, "1.0.0")
        assertEquals(UpdateSignature.Check.VALID, UpdateSignature.check(sums.readBytes(), encoder.encodeToString(signature.readBytes()), trust.publicKeys))
    }

    @Test fun aSuiteAppTrustsTheSuitesTwoKeysAndNoOther() {
        val suite = DesktopInstaller.Trust(ID, "1.0.0")
        assertEquals(2, suite.publicKeys.toSet().size)
        assertEquals(DesktopInstaller.SUITE_PUBLIC_KEYS, suite.publicKeys)
        for (key in suite.publicKeys) {
            // Readable keys: a stranger's signature is judged, and refused.
            assertEquals(UpdateSignature.Check.INVALID, UpdateSignature.check(ByteArray(1), sign(ByteArray(1)), listOf(key)))
            java.security.KeyFactory.getInstance("Ed25519").generatePublic(java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode(key)))
        }
    }

    @Test fun theChecksumIsTheOneListedForTheName() {
        val a = "a".repeat(64)
        val b = "B".repeat(64)
        val list = "$a  one.dmg\r\n$b *two.dmg\n$a  twice.dmg\n$b  twice.dmg\n".toByteArray()
        assertEquals(a, UpdateSignature.checksum(list, "one.dmg"))
        assertEquals(b.lowercase(), UpdateSignature.checksum(list, "two.dmg"))
        assertNull(UpdateSignature.checksum(list, "twice.dmg"))
        assertNull(UpdateSignature.checksum(list, "three.dmg"))
        assertNull(UpdateSignature.checksum(list, ".dmg"))
    }

    @Test fun aWrongSignatureOrFileIsRefusedAndNothingRuns() {
        val dmg = file("player-v1.1.0-macos-arm64.dmg")
        val list = sums(dmg)
        fun refused(signature: String, sums: ByteArray = list, os: String = "Mac OS X") =
            assertFailsWith<DesktopInstaller.RefusedException> { installer(os).install(dmg, sums, signature, trust, null, 1) }.reason
        assertEquals(Refusal.SIGNATURE, refused(sign(list, newKey())))
        assertEquals(Refusal.SIGNATURE, refused(sign(list, newKey()), os = "Windows 11"))
        // Signed, but for other contents, or for another name.
        dmg.writeText("changed")
        assertEquals(Refusal.CHECKSUM, refused(sign(list)))
        val other = sums(file("other.dmg", "changed"))
        assertEquals(Refusal.CHECKSUM, refused(sign(other), other))
        assertEquals(emptyList(), commands)
        assertEquals(0, quits)
    }

    @Test fun anUpdateWithoutASignatureIsRefusedAndNothingRuns() {
        val dmg = file("player-v1.1.0-macos-arm64.dmg")
        val msi = file("player-v1.1.0-windows-x64.msi")
        val noKey = DesktopInstaller.Trust(emptyList(), ID, "1.0.0")
        val devBuild = DesktopInstaller.Trust(trust.publicKeys, ID, "1.0.0-dev+abc1234")
        for ((os, download) in listOf("Mac OS X" to dmg, "Windows 11" to msi)) {
            for (t in listOf(trust, noKey, devBuild)) {
                val refused = assertFailsWith<DesktopInstaller.RefusedException> { installer(os).install(download, sums(download), null, t, null, 1) }
                assertEquals(Refusal.SIGNATURE, refused.reason)
            }
        }
        // Without a key nothing can be proven, so a signed update is refused too.
        val signed = assertFailsWith<DesktopInstaller.RefusedException> { installer().install(dmg, sums(dmg), sign(sums(dmg)), noKey, null, 1) }
        assertEquals(Refusal.SIGNATURE, signed.reason)
        assertEquals(emptyList(), commands)
        assertEquals(0, quits)
    }

    @Test fun whereItCannotReplaceTheAppTheSystemGetsTheFile() {
        val dmg = file("player-v1.1.0-macos-arm64.dmg")
        val list = sums(dmg)
        fun handed(trust: DesktopInstaller.Trust = this.trust, running: File? = null): Why {
            commands.clear()
            val result = installer().install(dmg, list, sign(list), trust, running, 1) as Installation.Handed
            assertEquals(DesktopInstaller.Opened.MAC, result.how)
            // As a download: quarantined, so Gatekeeper checks it.
            assertEquals(listOf("xattr", "open"), commands.map { it.first() })
            return result.why
        }
        assertEquals(Why.DEV_BUILD, handed(DesktopInstaller.Trust(trust.publicKeys, ID, "1.0.0-dev+abc1234")))
        assertEquals(Why.NOT_PACKAGED, handed())
        assertEquals(Why.TRANSLOCATED, handed(running = File("/private/var/folders/x/AppTranslocation/y/d/Player.app")))
        assertEquals(Why.NOT_WRITABLE, handed(running = File("/System/Applications/Calculator.app")))
    }

    @Test fun windowsChecksTheFileAndThenShowsItsInstaller() {
        val msi = file("player-v1.1.0-windows-x64.msi")
        val list = sums(msi)
        val result = installer("Windows 11").install(msi, list, sign(list), trust, null, 1)
        assertEquals(Installation.Handed(DesktopInstaller.Opened.WINDOWS, Why.NOT_MAC), result)
        // The installer runs once the app has ended, writes failed-install.json on cancel/failure, and opens the app again.
        assertEquals(
            listOf(
                DesktopInstaller.windowsRelaunchCommand(
                    msi,
                    ProcessHandle.current().pid(),
                    PROGRAM,
                    UpdateConfirm.failedInstallFile(ID),
                    "1.1.0",
                ),
            ),
            commands,
        )
    }

    // issue: KU-036
    @Test fun aWarningOnStderrIsNotAFailureAndTheNextCommandIsTriedOnlyOnAFailure() {
        assertEquals("", output("/bin/sh", "-c", "echo 'WARNING: deprecated' >&2").trim().removePrefix("WARNING: deprecated").trim())
        assertEquals("ok", firstThatWorks(listOf(listOf("/bin/sh", "-c", "echo warn >&2; echo ok"), listOf("/bin/false"))).lines().last { it.isNotBlank() })
        assertEquals("second", firstThatWorks(listOf(listOf("/bin/false"), listOf("/bin/echo", "second"))).trim())
        assertFailsWith<java.io.IOException> { firstThatWorks(listOf(listOf("/bin/false"), listOf("/bin/false"))) }
        val attach = attachCommands(File("/a.dmg"), File("/m"))
        assertEquals(listOf("/usr/sbin/diskutil", "/usr/bin/hdiutil"), attach.map { it.first() })
        assertEquals(listOf("eject", "detach", "detach"), detachCommands(File("/m")).map { it[1] })
    }

    @Test fun theRunningAppIsFoundFromTheLaunchersPath() {
        assertEquals(File("/Applications/KS Player.app"), runningBundle("/Applications/KS Player.app/Contents/MacOS/KS Player"))
        assertNull(runningBundle("/usr/local/bin/java"))
        assertNull(runningBundle(null))
    }

    // ---- With macOS's own tools; skipped elsewhere. ----

    private val mac = System.getProperty("os.name").startsWith("Mac")

    private fun app(where: File, version: String, id: String = ID, text: String = version): File {
        val app = File(where, "Player.app")
        File(app, "Contents/MacOS").mkdirs()
        File(app, "Contents/Info.plist").writeText(
            """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>
            <key>CFBundleIdentifier</key><string>$id</string><key>CFBundleShortVersionString</key><string>$version</string>
            </dict></plist>""",
        )
        File(app, "Contents/MacOS/Player").apply {
            writeText("#!/bin/sh\n/bin/sleep 4\n# $text\n")
            setExecutable(true)
        }
        return app
    }

    private fun image(version: String, id: String = ID, name: String = "player-v$version-macos-arm64.dmg"): File {
        val content = File(folder, "content-$name").apply { mkdirs() }
        app(content, version, id)
        val dmg = File(folder, name)
        output("/usr/bin/hdiutil", "create", "-quiet", "-srcfolder", content.path, "-volname", "Player", "-ov", dmg.path)
        return dmg
    }

    /** An `open -n APP` that starts the app's program, so the swap script sees the new app running. */
    private fun openerThatStarts(): File = File(folder, "opener.sh").apply {
        writeText("#!/bin/sh\n( \"\$2/Contents/MacOS/Player\" >/dev/null 2>&1 & )\n")
        setExecutable(true)
    }

    /** The swap command the installer started, without its detached-group wrapper (which is checked here). */
    private fun swapOf(ran: List<List<String>>): MutableList<String> {
        val c = ran.single()
        assertEquals(listOf("/bin/sh", "-c"), c.take(2))
        assertTrue("set -m" in c[2] && "trap '' HUP" in c[2], "its own process group, ignoring hang-up")
        assertEquals("sh", c[3])
        return c.drop(4).toMutableList()
    }

    @Test fun onAMacTheNewAppIsPutBesideTheRunningOneAndSwappedInAfterItQuits() {
        if (!mac) return
        val installed = app(File(folder, "Applications").apply { mkdirs() }, "1.0.0")
        val dmg = image("1.1.0")
        val list = sums(dmg)
        // A process that has already ended stands for the app that quits.
        val gone = ProcessBuilder("true").start().apply { waitFor() }.pid()
        val ran = mutableListOf<List<String>>()
        val home = File(folder, "home").apply { mkdirs() }
        val result = installer(run = { c, _ -> ran += c }).install(dmg, list, sign(list), trust, installed, gone, home, false, 1, 3)
        assertEquals(Installation.Installing, result)
        assertEquals(1, quits)
        val command = swapOf(ran)
        assertEquals(listOf("/bin/sh", gone.toString(), installed.path), listOf(command[0], command[2], command[3]))
        val new = File(command[4])
        assertEquals(installed.parentFile, new.parentFile)
        assertEquals(BundleInfo(ID, "1.1.0"), bundleInfo(new))
        // Untouched until the script runs; the state file holds the update's nonce and version.
        assertEquals(BundleInfo(ID, "1.0.0"), bundleInfo(installed))
        val state = UpdateConfirm.readState(installed)!!
        assertEquals(listOf(state.nonce, state.version), listOf(command[8], command[9]))
        assertEquals("1.1.0", state.version)
        assertEquals(dmg.name.let { Sha256.hex(dmg) }, command[10])
        // The script, with `open` replaced so no window opens in a test; the new app (a script) runs and the old one goes.
        command[6] = openerThatStarts().path
        command[12] = "1"
        command[13] = "3"
        val script = File(command[1])
        output(*command.toTypedArray())
        assertEquals(BundleInfo(ID, "1.1.0"), bundleInfo(installed))
        assertEquals(listOf("Player.app"), installed.parentFile.list()!!.toList())
        assertFalse(script.exists())
    }

    @Test fun onAMacAnotherAppOrAnOlderVersionIsRefused() {
        if (!mac) return
        val installed = app(File(folder, "Applications").apply { mkdirs() }, "1.1.0")
        fun refused(dmg: File, trust: DesktopInstaller.Trust = this.trust): Refusal {
            val list = sums(dmg)
            return assertFailsWith<DesktopInstaller.RefusedException> { installer().install(dmg, list, sign(list), trust, installed, 1) }.reason
        }
        assertEquals(Refusal.NOT_NEWER, refused(image("1.0.0")))
        assertEquals(Refusal.NOT_NEWER, refused(image("1.1.0", name = "same.dmg")))
        assertEquals(Refusal.WRONG_APP, refused(image("1.2.0", id = "com.example.other")))
        assertEquals(Refusal.WRONG_APP, refused(image("1.2.0", name = "newer.dmg"), DesktopInstaller.Trust(trust.publicKeys, "com.example.other", "1.1.0")))
        assertEquals(listOf("Player.app"), installed.parentFile.list()!!.toList())
        assertTrue(commands.isEmpty())
        assertEquals(0, quits)
    }

    // issue: KU-067
    @Test fun aFileThatWasRolledBackIsNotInstalledAgainUnlessAskedAndAnotherFileIs() {
        if (!mac) return
        val installed = app(File(folder, "Applications").apply { mkdirs() }, "1.0.0")
        val home = File(folder, "home").apply { mkdirs() }
        val dmg = image("1.1.0")
        val list = sums(dmg)
        val record = UpdateConfirm.failedFile(ID, home).apply { parentFile.mkdirs() }
        fun failedWith(sha: String) = record.writeText("{\"version\":\"1.1.0\",\"sha256\":\"$sha\",\"at\":\"2026-12-14T20:00:00Z\"}\n")
        fun install(retry: Boolean = false, ran: MutableList<List<String>> = mutableListOf()) =
            installer(run = { c, _ -> ran += c }).install(dmg, list, sign(list), trust, installed, 1, home, retry, 1, 3)
        // This very file: refused, and nothing in the folder changes.
        failedWith(Sha256.hex(dmg).uppercase())
        assertEquals(Refusal.PREVIOUSLY_FAILED, assertFailsWith<DesktopInstaller.RefusedException> { install() }.reason)
        assertEquals(listOf("Player.app"), installed.parentFile.list()!!.toList())
        assertEquals(0, quits)
        // Another file of the same version (a rebuild) is not the one that failed.
        failedWith("b".repeat(64))
        val ran = mutableListOf<List<String>>()
        assertEquals(Installation.Installing, install(ran = ran))
        assertTrue(record.exists(), "the record of another file stays")
        // Asked to try again: the record is cleared first.
        failedWith(Sha256.hex(dmg))
        assertEquals(Installation.Installing, install(retry = true))
        assertFalse(record.exists())
        // Non-startup swap errors never permanently block a healthy version when retryFailed = false.
        for (reason in listOf("app_still_running", "move_old_failed", "move_new_failed")) {
            record.writeText("{\"version\":\"1.1.0\",\"sha256\":\"${Sha256.hex(dmg)}\",\"at\":\"2026-12-27T00:00:00Z\",\"reason\":\"$reason\"}\n")
            assertEquals(Installation.Installing, install(retry = false), "reason=$reason must not block install")
        }
    }

    // issue: KU-038
    @Test fun onAMacAQuarantinedImageAndAppEndUpInstalledWithNoQuarantine() {
        if (!mac) return
        val installed = app(File(folder, "Applications").apply { mkdirs() }, "1.0.0")
        val content = File(folder, "content-q").apply { mkdirs() }
        val inside = app(content, "1.1.0")
        val mark = DesktopInstaller.quarantineValue("Player")
        output("/usr/bin/xattr", "-wr", "com.apple.quarantine", mark, inside.path)
        val dmg = File(folder, "player-v1.1.0-macos-arm64.dmg")
        output("/usr/bin/hdiutil", "create", "-quiet", "-srcfolder", content.path, "-volname", "Player", "-ov", dmg.path)
        output("/usr/bin/xattr", "-w", "com.apple.quarantine", mark, dmg.path)
        val list = sums(dmg)
        val gone = ProcessBuilder("true").start().apply { waitFor() }.pid()
        val ran = mutableListOf<List<String>>()
        val result = installer(run = { c, _ -> ran += c }).install(dmg, list, sign(list), trust, installed, gone, File(folder, "home").apply { mkdirs() }, false, 1, 3)
        assertEquals(Installation.Installing, result)
        val command = swapOf(ran)
        val new = File(command[4])
        assertFalse(quarantineRemains(new), "the staged app has no quarantine mark, inside or out")
        command[6] = openerThatStarts().path
        command[12] = "1"
        command[13] = "3"
        output(*command.toTypedArray())
        assertFalse(quarantineRemains(installed), "nor has the installed app")
    }

    // issue: KU-038
    @Test fun aQuarantineMarkLeftOrNotCheckableIsNeverTreatedAsGone() {
        if (!mac) return
        val marked = app(File(folder, "marked").apply { mkdirs() }, "1.0.0")
        val clean = app(File(folder, "clean").apply { mkdirs() }, "1.0.0")
        output("/usr/bin/xattr", "-w", "com.apple.quarantine", DesktopInstaller.quarantineValue("Player"), File(marked, "Contents/Info.plist").path)
        assertTrue(quarantineRemains(marked), "a mark deep inside counts")
        assertFalse(quarantineRemains(clean))
        assertTrue(quarantineRemains(File(folder, "missing.app")), "when it cannot be checked, the app is not installed in place")
    }
}

/** From `update-sign.mjs`, with a key made for this test and thrown away. */
private const val NODE_PUBLIC_KEY = "MCowBQYDK2VwAyEAlFYTQacfaDH6y9oMzAmjE0HVBSCJtveKCUlU4FZmz6A="
private const val NODE_SIGNATURE = "S6o+U7nXGylc93/t0kcNjWQ1c3hqsHATBnor6ZPN+5IL1SJP7NduI7ADDJ4mewxj/ckrncxIC/m1SRTGQ8hnBQ=="
