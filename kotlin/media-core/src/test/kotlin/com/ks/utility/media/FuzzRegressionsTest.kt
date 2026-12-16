package com.ks.utility.media

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Replays `src/test/resources/fuzz-regressions/` (specs/plan-media-engine.md, section 6): every
 * input a fuzzer has broken the probe with, saved as `<name>.bin`, plus hand-made seeds (`seed-*`:
 * a 2^60-octet `moov`, a `stsz` claiming 4G samples, 300 nested `udta`, an EBML header alone, a
 * Tracks element claiming 4 GiB). Each must give a result, not an exception, a catch-all
 * failure or a hang. Passes on an empty directory. The Rust twin is `fuzz_regressions_replay`
 * in `rust/tests/media_probe.rs`, over the same files.
 */
class FuzzRegressionsTest {
    private val corpus = File("src/test/resources/fuzz-regressions")

    @Test
    fun everySavedInputGivesAResult() {
        val inputs = corpus.listFiles { f -> f.isFile && f.name.endsWith(".bin") }.orEmpty().sortedBy { it.name }
        for (input in inputs) {
            val started = System.nanoTime()
            val result = try {
                MediaProbe.probe(input)
            } catch (e: Throwable) {
                fail("${input.name}: ${e.javaClass.simpleName} escaped the probe: ${e.message}")
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            assertTrue(ms < 10_000, "${input.name}: took $ms ms")
            if (result is ProbeResult.Failure) {
                // MediaProbe's last-resort catch: a parser bug, not a refusal.
                assertFalse(result.error.message.startsWith("unreadable structure"), "${input.name}: ${result.error.message}")
            }
        }
    }
}
