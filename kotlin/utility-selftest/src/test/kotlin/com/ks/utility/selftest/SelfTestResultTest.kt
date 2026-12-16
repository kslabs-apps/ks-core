package com.ks.utility.selftest

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the shared cases (`ResultLinesFixtureTest`) do not say: the file, the heartbeats, the rules of the API. */
class SelfTestResultTest {
    private val progress = mutableListOf<String>()
    private val printed = mutableListOf<String>()
    private var now = 1_000L
    private fun result() = SelfTestResult("ks-zipextractor", "macos", "1.2.3", { progress += it }, { printed += it }, { now })

    @Test fun passWritesTheLineToTheFileWithItsFoldersAndToStdout() {
        val dir = Files.createTempDirectory("ks-st-result").toFile()
        try {
            val r = result()
            r.step("open.zip"); now += 250
            val out = dir.resolve("deep/result.txt")
            val line = r.pass(out)
            assertEquals("KS_SELFTEST ks-zipextractor PASS platform=macos version=1.2.3 dur=250ms steps=[open.zip]", line)
            assertEquals(line + "\n", out.readText())
            assertEquals(listOf(line), printed)
            assertFalse(dir.resolve("deep/result.txt.tmp").exists(), "the temporary file is renamed")
        } finally { dir.deleteRecursively() }
    }

    @Test fun aNewLineReplacesAnOlderFile() {
        val dir = Files.createTempDirectory("ks-st-result").toFile()
        try {
            val out = dir.resolve("r.txt").apply { writeText("old") }
            val line = result().fail("b", "boom", out, "/tmp/s.png")
            assertEquals(line + "\n", out.readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun everyStepAndStartSendsAHeartbeatAndARefusedOneSendsNone() {
        val r = result()
        r.progress("a"); r.step("a"); r.step("b")
        assertEquals(listOf("a", "a", "b").map { "KS_SELFTEST_PROGRESS $it" }, progress)
        assertEquals(listOf("a", "b"), r.passedSteps)
        for (bad in listOf("", "a b", "a,b", "a]", "a\nb", "é", "-a", ".a", "a=b")) {
            assertFailsWith<IllegalArgumentException>(bad) { r.step(bad) }
            assertFailsWith<IllegalArgumentException>(bad) { r.progress(bad) }
        }
        assertFailsWith<IllegalArgumentException> { r.step("a") }
        assertEquals(3, progress.size)
    }

    @Test fun passWithNoStepIsImpossibleAndAnythingRefusedWritesNothing() {
        val dir = Files.createTempDirectory("ks-st-result").toFile()
        try {
            val out = dir.resolve("r.txt")
            assertFailsWith<IllegalStateException> { result().pass(out) }
            assertTrue(printed.isEmpty()); assertFalse(out.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun aFailWithNoStepOrFailureIsFine() {
        assertEquals("KS_SELFTEST ks-zipextractor FAIL platform=macos version=1.2.3 dur=0ms steps=[]", result().fail(null, null, null))
    }

    @Test fun aLongReasonIsCutAtAThousandCharactersNotInTheMiddleOfAPair() {
        val line = result().fail("s", "x".repeat(999) + "😀" + "y".repeat(50), null)
        val reason = line.substringAfter("reason=\"").removeSuffix("\"")
        assertEquals("x".repeat(999) + "😀...", reason)
        assertEquals(1000 + 3, reason.codePointCount(0, reason.length))
    }

    @Test fun theFileThatCannotBeWrittenStillPrintsTheLineAndThrows() {
        val dir = Files.createTempDirectory("ks-st-result").toFile()
        try {
            val blocker = dir.resolve("file").apply { writeText("x") }
            val r = result(); r.step("a")
            assertFailsWith<java.io.IOException> { r.pass(blocker.resolve("result.txt")) }
            assertEquals(1, printed.size)
        } finally { dir.deleteRecursively() }
    }

    @Test fun thePlatformWordOfThisRuntime() {
        assertEquals("macos", SelfTestResult.platform("Mac OS X", "Oracle Corporation"))
        assertEquals("windows", SelfTestResult.platform("Windows 11", "Eclipse Adoptium"))
        assertEquals("linux", SelfTestResult.platform("Linux", "Eclipse Adoptium"))
        assertEquals("android", SelfTestResult.platform("Linux", "The Android Project"))
        assertTrue(SelfTestResult.platform() in listOf("macos", "windows", "linux", "android"))
    }
}
