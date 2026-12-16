package com.ks.utility.selftest

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Records the steps of one self-test run and writes its one-line result, exactly as `specs/self-test.md` says (the cases
 * of `shared/selftest/result-lines.tsv` are the test):
 * `KS_SELFTEST <app> <PASS|FAIL> platform=<os> version=<ver> dur=<ms>ms steps=[a,b] [failed=<id> reason="<json>"] [shot="<json>"]`.
 * Every field but `reason` and `shot` is a plain word and is refused ([IllegalArgumentException]) when invalid, never repaired.
 * [step] records a passed step and sends `KS_SELFTEST_PROGRESS <id>` to [heartbeat] (standard error; Android passes a logcat call).
 * [pass], [fail] and [finish] write the line to the file (a temporary file, then a rename) and to [stdout], and return it;
 * a refused line writes nothing.
 */
class SelfTestResult(
    appId: String,
    platform: String,
    version: String,
    private val heartbeat: (String) -> Unit = { System.err.println(it) },
    private val stdout: (String) -> Unit = { println(it) },
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    private val appId = valid(appId, APP, "app")
    private val platform = valid(platform, PLATFORM, "platform")
    private val version = valid(version, VERSION, "version")
    private val started = clockMillis()
    private val steps = LinkedHashSet<String>()

    /** The steps passed so far, in order. */
    val passedSteps: List<String> get() = steps.toList()

    /** A step has started: only the heartbeat, so a hang shows where the run stopped. */
    fun progress(id: String) = heartbeat("KS_SELFTEST_PROGRESS ${valid(id, ID, "step")}")

    /** A step passed. [id] is a letter or digit, then letters, digits and `. _ : -`; each id once. */
    fun step(id: String) {
        require(steps.add(valid(id, ID, "step"))) { "duplicate self-test step: \"$id\"" }
        heartbeat("KS_SELFTEST_PROGRESS $id")
    }

    fun pass(out: File?): String = finish(true, out = out)

    /** [failedStep] and [reason] come together or not at all (a timeout has neither); [shot] is the failure screenshot. */
    fun fail(failedStep: String?, reason: String?, out: File?, shot: String? = null): String = finish(false, failedStep, reason, shot, out)

    /** The one place the line is built: a PASS needs a step and has no [failedStep], [reason] or [shot]. */
    fun finish(passed: Boolean, failedStep: String? = null, reason: String? = null, shot: String? = null, out: File? = null): String {
        val failure = if (failedStep == null) {
            require(reason == null) { "a self-test reason needs the failed step" }
            ""
        } else {
            require(!reason.isNullOrEmpty()) { "a failed self-test step needs a reason" }
            " failed=${valid(failedStep, ID, "failed")} reason=${quote(cut(reason))}"
        }
        require(shot == null || shot.isNotEmpty()) { "an empty self-test shot" }
        if (passed) {
            require(failedStep == null && shot == null) { "a PASS has no failed step or shot" }
            check(steps.isNotEmpty()) { "a self-test with no passed step cannot pass" }
        }
        val line = "KS_SELFTEST $appId ${if (passed) "PASS" else "FAIL"} platform=$platform version=$version dur=${maxOf(0L, clockMillis() - started)}ms" +
            " steps=[${steps.joinToString(",")}]$failure${shot?.let { " shot=${quote(it)}" }.orEmpty()}"
        try {
            if (out != null) writeAtomically(out, line)
        } finally {
            stdout(line)
        }
        return line
    }

    companion object {
        private val ID = Regex("[A-Za-z0-9][A-Za-z0-9._:-]*")
        private val APP = Regex("[a-z0-9][a-z0-9-]*")
        private val VERSION = Regex("[A-Za-z0-9][A-Za-z0-9.+-]*")
        private val PLATFORM = Regex("macos|windows|linux|android")
        private const val REASON_LIMIT = 1000

        private fun valid(value: String, rule: Regex, name: String): String = value.also { require(rule.matches(it)) { "not a valid self-test $name: \"$it\"" } }

        /** `macos`, `windows`, `linux` or `android` (Google TV too), for this runtime. */
        fun platform(osName: String? = System.getProperty("os.name"), vendor: String? = System.getProperty("java.vendor")): String {
            val os = osName.orEmpty().lowercase()
            return when {
                vendor.orEmpty().contains("Android", ignoreCase = true) -> "android"
                "mac" in os -> "macos"
                "win" in os -> "windows"
                else -> "linux"
            }
        }

        /** A reason is cut to 1000 characters and `...`, so a log dump cannot make a huge line. */
        private fun cut(text: String): String =
            if (text.codePointCount(0, text.length) > REASON_LIMIT) text.substring(0, text.offsetByCodePoints(0, REASON_LIMIT)) + "..." else text

        /** A JSON string literal; controls, DEL, the C1 controls, U+2028 and U+2029 are escapes, so the line stays one line. */
        private fun quote(text: String): String = buildString {
            append('"')
            for (c in text) when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c <= '\u001f' || c in '\u007f'..'\u009f' || c == '\u2028' || c == '\u2029' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
            append('"')
        }

        private fun writeAtomically(out: File, line: String) {
            val target = out.absoluteFile.toPath()
            Files.createDirectories(target.parent)
            val tmp = target.resolveSibling(target.fileName.toString() + ".tmp")
            Files.write(tmp, (line + "\n").toByteArray(Charsets.UTF_8))
            try {
                Files.move(tmp, target, ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, REPLACE_EXISTING)
            }
        }
    }
}
