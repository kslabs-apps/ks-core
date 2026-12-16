package com.ks.utility.selftest

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Runs every `build` and `refuse` case of `shared/selftest/result-lines.tsv`, the cases the Node runner and the Rust writer
 * read too (`specs/self-test.md`): the writer must write exactly the line, or refuse and write nothing. The `invalid` cases are
 * for readers; this module only writes.
 */
class ResultLinesFixtureTest {
    private class Case(val kind: String, val name: String, val cells: List<String?>) {
        val app = cells[2]; val status = cells[3]; val platform = cells[4]; val version = cells[5]
        val dur = cells[6]?.toLong() ?: 0L
        val steps = cells[7]?.split(",").orEmpty()
        val failed = cells[8]; val reason = cells[9]; val shot = cells[10]; val line = cells[11]
        override fun toString() = "$kind $name"
    }

    /** `\\`, `\n`, `\t`, `\r` and `\u{HEX}`; nothing else is special. */
    private fun unescape(cell: String): String? {
        if (cell.isEmpty()) return null
        val out = StringBuilder()
        var i = 0
        while (i < cell.length) {
            val c = cell[i]
            if (c != '\\') { out.append(c); i++; continue }
            when (val n = cell.getOrNull(i + 1)) {
                '\\' -> { out.append('\\'); i += 2 }
                'n' -> { out.append('\n'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                'u' -> {
                    val end = cell.indexOf('}', i)
                    assertTrue(cell.startsWith("u{", i + 1) && end > 0, "bad escape in $cell")
                    out.appendCodePoint(cell.substring(i + 3, end).toInt(16)); i = end + 1
                }
                else -> fail("unknown escape \\$n in $cell")
            }
        }
        return out.toString()
    }

    private fun cases(): List<Case> {
        val path = assertNotNull(System.getProperty("ks.selftest.resultLines"), "the Gradle test sets the fixture path")
        return File(path).readLines(Charsets.UTF_8).filter { it.isNotBlank() && !it.startsWith("#") }.map { row ->
            val cells = row.split("\t")
            assertTrue(cells.size in 11..12, "columns of: $row")
            Case(cells[0], cells[1], (cells + List(12 - cells.size) { "" }).map(::unescape))
        }
    }

    private class Run(val printed: MutableList<String> = mutableListOf(), val heartbeats: MutableList<String> = mutableListOf(), var now: Long = 0L)

    private fun write(c: Case, run: Run, out: File): String {
        val r = SelfTestResult(c.app.orEmpty(), c.platform.orEmpty(), c.version.orEmpty(), { run.heartbeats += it }, { run.printed += it }, { run.now })
        c.steps.forEach(r::step)
        run.now = c.dur
        return r.finish(c.status == "PASS", c.failed, c.reason, c.shot, out)
    }

    @Test fun everyBuildCaseWritesExactlyItsLineAndEveryRefuseCaseIsRefused() {
        val all = cases()
        assertTrue(all.count { it.kind == "build" } >= 12 && all.count { it.kind == "refuse" } >= 15, "the fixture is read")
        val dir = Files.createTempDirectory("ks-st-fixture").toFile()
        try {
            for (c in all.filter { it.kind == "build" || it.kind == "refuse" }) {
                val run = Run()
                val out = File(dir, "${c.name}.txt")
                if (c.kind == "build") {
                    val line = write(c, run, out)
                    assertEquals(c.line, line, "$c")
                    assertEquals(c.line + "\n", out.readText(), "$c file")
                    assertEquals(listOf(c.line), run.printed, "$c stdout")
                    assertEquals(c.steps.filter { it.isNotEmpty() }.map { "KS_SELFTEST_PROGRESS $it" }, run.heartbeats, "$c heartbeats")
                    assertFalse(line.contains('\n') || line.contains('\u2028') || line.contains('\u2029') || line.contains('\u0085'), "$c one line")
                } else {
                    val e = try { write(c, run, out); null } catch (e: Exception) { e }
                    assertTrue(e is IllegalArgumentException || e is IllegalStateException, "$c must be refused, got $e")
                    assertTrue(run.printed.isEmpty() && !out.exists(), "$c writes nothing")
                }
            }
        } finally { dir.deleteRecursively() }
    }
}
