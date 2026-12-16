package com.ks.utility.selftest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The same cases as the Rust `Config` tests (`rust/src/selftest/config.rs`). */
class SelfTestEnvironmentTest {
    private fun read(vararg vars: Pair<String, String>, alias: String? = null, default: Int = 180) = SelfTestEnvironment.read(mapOf(*vars), alias, default)
    private fun on(timeout: String) = assertNotNull(read("KS_SELFTEST" to "1", "KS_SELFTEST_TIMEOUT" to timeout)).timeoutMillis

    @Test fun offUnlessExactlyOne() {
        assertNull(read())
        for (v in listOf("", "0", "true", "yes", "11", " 1")) assertNull(read("KS_SELFTEST" to v), v)
    }

    @Test fun readsEveryVariable() {
        val e = assertNotNull(read("KS_SELFTEST" to "1", "KS_SELFTEST_OUT" to "/t/o r.txt", "KS_SELFTEST_SHOTS" to "/t/s", "KS_SELFTEST_TIMEOUT" to "240"))
        assertEquals("/t/o r.txt", e.out); assertEquals("/t/s", e.shots); assertEquals(240_000, e.timeoutMillis)
        val d = assertNotNull(read("KS_SELFTEST" to "1", "KS_SELFTEST_OUT" to ""))
        assertNull(d.out); assertNull(d.shots); assertEquals(180_000, d.timeoutMillis)
    }

    @Test fun aTimeoutIsASecondCountAboveZeroToADayElseTheDefault() {
        assertEquals(500, on("0.5"))
        assertEquals(30_000, on(" 30 "))
        for (bad in listOf("", "abc", "-5", "0", "NaN", "inf", "1e99", "86401")) assertEquals(180_000, on(bad), bad)
        assertEquals(240_000, assertNotNull(read("KS_SELFTEST" to "1", "KS_SELFTEST_TIMEOUT" to "x", default = 240)).timeoutMillis)
    }

    @Test fun theAliasWorksWhenGivenAndTheMainNameWins() {
        val old = arrayOf("KS_FORGE_SELFTEST" to "1", "KS_FORGE_SELFTEST_OUT" to "/a", "KS_FORGE_SELFTEST_TIMEOUT" to "30")
        val e = assertNotNull(read(*old, alias = "KS_FORGE_SELFTEST"))
        assertEquals("/a", e.out); assertEquals(30_000, e.timeoutMillis)
        assertNull(read(*old), "no alias given, no alias read")
        assertEquals("/main", assertNotNull(read("KS_SELFTEST" to "1", "KS_SELFTEST_OUT" to "/main", "KS_FORGE_SELFTEST_OUT" to "/old", alias = "KS_FORGE_SELFTEST")).out)
    }
}
