package com.ks.utility.selftest

import kotlin.math.roundToLong

/**
 * The self-test settings from the environment (D61 section 1, `specs/self-test.md`), the same rules as the
 * Rust `Config`. [read] takes the map as a parameter, so a test or an Android host passes its own, and
 * gives `null` unless `KS_SELFTEST` is exactly `1`: a production build does not contain this module at all.
 */
class SelfTestEnvironment(
    /** `KS_SELFTEST_OUT`: the file the result line is written to, besides stdout. */
    val out: String?,
    /** `KS_SELFTEST_SHOTS`: the folder for failure screenshots. */
    val shots: String?,
    /** `KS_SELFTEST_TIMEOUT`: the app's own time limit, for a watchdog of its own; the runner kills at its limit anyway. */
    val timeoutMillis: Long,
) {
    companion object {
        const val DEFAULT_TIMEOUT_SECONDS: Int = 180

        /**
         * [alias] is an older name the app still knows (`KS_FORGE_SELFTEST`): `<alias>`, `<alias>_OUT`, `<alias>_SHOTS`
         * and `<alias>_TIMEOUT` are read where the main one is not set. An empty value counts as not set. A timeout
         * that is not a number from above 0 to 86400 seconds is [defaultTimeoutSeconds] (180; media and server apps pass 240).
         */
        fun read(env: Map<String, String> = System.getenv(), alias: String? = null, defaultTimeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS): SelfTestEnvironment? {
            fun value(suffix: String): String? =
                (env["KS_SELFTEST$suffix"]?.takeIf { it.isNotEmpty() }) ?: alias?.let { env["$it$suffix"]?.takeIf { v -> v.isNotEmpty() } }
            if (value("") != "1") return null
            val seconds = value("_TIMEOUT")?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 && it <= 86_400.0 }
            return SelfTestEnvironment(value("_OUT"), value("_SHOTS"), ((seconds ?: defaultTimeoutSeconds.toDouble()) * 1000).roundToLong())
        }
    }
}
