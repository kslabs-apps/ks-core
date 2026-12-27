package com.ks.utility.appupdate

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopInstallerTest {
    private class Recorder(os: String) {
        val events = mutableListOf<String>()
        var delayed: Pair<Long, () -> Unit>? = null
        val installer = DesktopInstaller(
            appName = "KS App",
            beforeQuit = { events += "beforeQuit" },
            osName = os,
            run = { cmd, wait -> events += "run(${cmd.joinToString(" ")}, wait=$wait)" },
            exit = { events += "exit" },
            later = { ms, action -> delayed = ms to action },
            program = { File("C:\\Program Files\\KS App\\KS App.exe") },
        )
    }

    @Test
    fun macOpensTheQuarantinedDiskImageThenQuitsLater() {
        val r = Recorder("Mac OS X")
        val dmg = File("/tmp/ks-app-v1.2.0-macos-arm64.dmg")
        assertEquals(DesktopInstaller.Opened.MAC, r.installer.open(dmg))
        assertEquals(
            listOf("run(xattr -w com.apple.quarantine 0081;00000000;KS App; ${dmg.path}, wait=true)", "run(open ${dmg.path}, wait=true)"),
            r.events,
            "nothing quits before the person has seen the sentence",
        )
        val (ms, action) = r.delayed!!
        assertEquals(6_000L, ms)
        action()
        assertEquals(listOf("beforeQuit", "exit"), r.events.takeLast(2))
    }

    @Test
    fun windowsStartsTheInstallerAndQuitsAtOnce() {
        val r = Recorder("Windows 11")
        val dir = kotlin.io.path.createTempDirectory("ks-install").toFile()
        val msi = File(dir, "ks-app-v1.2.0-windows-x64.msi").apply { writeText("x") }
        assertEquals(DesktopInstaller.Opened.WINDOWS, r.installer.open(msi))
        val waiting = DesktopInstaller.windowsRelaunchCommand(msi, ProcessHandle.current().pid(), File("C:\\Program Files\\KS App\\KS App.exe")).joinToString(" ")
        assertEquals(listOf("run($waiting, wait=false)", "beforeQuit", "exit"), r.events)
        assertEquals(listOf("setup.exe"), DesktopInstaller.windowsCommand(File("setup.exe")))
        dir.deleteRecursively()
    }

    /** Nothing of the app may be locked when the installer looks (D67): it waits for the process, then starts. */
    @Test
    fun windowsInstallerWaitsForTheAppToEnd() {
        fun script(path: String) = DesktopInstaller.windowsCommandAfterQuit(File(path), 4242).last()
        assertEquals(
            "Wait-Process -Id 4242 -Timeout 30 -ErrorAction SilentlyContinue; " +
                "Start-Process -FilePath msiexec.exe -ArgumentList @('/i', ([char]34 + 'a b.msi' + [char]34))",
            script("a b.msi"),
        )
        assertTrue(script("setup.exe").endsWith("; Start-Process -FilePath 'setup.exe'"))
        // A quote in the person's folder name stays inside the text, and no double quote reaches the command line.
        assertTrue("'O''Neil.exe'" in script("O'Neil.exe"))
        assertTrue('"' !in script("a b.msi"))
    }

    /** Waits for the app, runs the installer visibly, writes a failure marker on cancel/failure, and relaunches the app. */
    @Test
    fun windowsRelaunchScriptWaitsInstallsAndOpensTheAppAgain() {
        val script = DesktopInstaller.windowsRelaunchScript(
            File("C:\\Users\\O'Neil\\Down loads\\a.msi"), 4242, File("C:\\Program Files\\Karya Code\\karya.exe"),
        )
        // The same three lines as Rust's windows_relaunch_script, then the shared file.
        assertTrue(
            script.startsWith(
                "\$AppPid = 4242\r\n\$Installer = 'C:\\Users\\O''Neil\\Down loads\\a.msi'\r\n\$App = 'C:\\Program Files\\Karya Code\\karya.exe'\r\n",
            ),
            script,
        )
        val body = DesktopInstaller.WINDOWS_RELAUNCH_SCRIPT
        assertTrue(script.endsWith(body))
        fun at(needle: String) = body.indexOf(needle).also { check(it >= 0) { "missing: $needle" } }
        assertTrue(at("WaitForExit(60000)") < at("msiexec.exe") && at("msiexec.exe") < at("\$installing.WaitForExit()"))
        assertTrue(at("\$installing.WaitForExit()") < at("\$reason = if (\$code -eq 1602)"))
        assertTrue(at("\$reason = if (\$code -eq 1602)") < at("\$again.FileName = \$App"))
        assertTrue("failed-install.json" in body)
        assertTrue("\$code -eq 0 -or \$code -eq 3010" in body)
        assertTrue("if (\$code -eq 1602) { 'cancelled' } else { 'failed' }" in body)
        assertTrue("New-Object System.Text.UTF8Encoding \$false" in body, "must write failed-install.json without UTF-8 BOM")
        assertTrue("\"version\":\"" in body, "failed-install.json must carry version")
        assertTrue("Move-Item -LiteralPath \$tmp -Destination \$Failed -Force" in body, "failure marker is written atomically")
        assertTrue("if (\$App -ne '') {\n    \$again = New-Object System.Diagnostics.ProcessStartInfo" in body ||
            "if (\$App -ne '') {\r\n    \$again = New-Object System.Diagnostics.ProcessStartInfo" in body,
            "previous app relaunches on cancel/failure as well as success",
        )
        assertTrue("/q" !in body, "nothing silent")
        assertTrue("\$App = ''\r\n" in DesktopInstaller.windowsRelaunchScript(File("a.msi"), 1, null))
        assertTrue(body.all { it.code < 128 }, "windows-relaunch.ps1 must stay pure ASCII")
        val withMarker = DesktopInstaller.windowsRelaunchScript(
            File("C:\\T\\app-v1.2.3-windows-x64.msi"), 9, File("C:\\P\\app.exe"),
            File("C:\\L\\failed-install.json"), "1.2.3",
        )
        assertTrue("\$Failed = 'C:\\L\\failed-install.json'\r\n" in withMarker)
        assertTrue("\$Version = '1.2.3'\r\n" in withMarker)
        assertEquals("1.2.3", DesktopInstaller.versionFromFileName("app-v1.2.3-windows-x64.msi"))
    }

    @Test
    fun windowsCommandCarriesTheScriptEncodedAndQuoted() {
        assertEquals("'O''Neil'", DesktopInstaller.powershellLiteral("O'Neil"))
        assertEquals("'x\u2019\u2019y\u2018\u2018z'", DesktopInstaller.powershellLiteral("x\u2019y\u2018z"))
        assertEquals("'\$(calc) `\" ;'", DesktopInstaller.powershellLiteral("\$(calc) `\" ;"))
        assertEquals("ZABpAHIA", DesktopInstaller.powershellEncoded("dir"))
        val msi = File("C:\\T\\it's.msi")
        val app = File("C:\\P\\A.exe")
        val c = DesktopInstaller.windowsRelaunchCommand(msi, 7, app)
        assertTrue(c[0].endsWith("powershell.exe"))
        assertEquals(listOf("-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand"), c.subList(1, 6))
        assertEquals(DesktopInstaller.powershellEncoded(DesktopInstaller.windowsRelaunchScript(msi, 7, app)), c[6])
        assertTrue(c[6].all { it.isLetterOrDigit() || it in "+/=" }, "no path on the command line")
    }

    @Test
    fun theJarCarriesTheSharedWindowsScript() {
        val shared = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "shared/app-update/windows-relaunch.ps1") }.first { it.isFile }
        assertEquals(shared.readText(), DesktopInstaller.WINDOWS_RELAUNCH_SCRIPT)
    }

    @Test
    fun refusesOtherFilesAndSystems() {
        assertFailsWith<IllegalArgumentException> { Recorder("Mac OS X").installer.open(File("a.msi")) }
        assertFailsWith<IllegalArgumentException> { Recorder("Windows 10").installer.open(File("a.dmg")) }
        assertFailsWith<IllegalArgumentException> { Recorder("Linux").installer.open(File("a.dmg")) }
        assertTrue(Recorder("Linux").events.isEmpty())
    }

    @Test
    fun quarantineValueKeepsItsFourFields() {
        assertEquals("0081;00000000;A B;", DesktopInstaller.quarantineValue("A;B"))
    }
}
