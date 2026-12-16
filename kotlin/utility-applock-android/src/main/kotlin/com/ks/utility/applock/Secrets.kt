package com.ks.utility.applock

/** The rules for a new PIN or pattern, and how a pattern becomes the secret's characters. */
public object Secrets {
    public const val MIN_PIN: Int = 4
    public const val MAX_PIN: Int = 12
    public const val MIN_PATTERN_DOTS: Int = 4

    /** [MIN_PIN] to [MAX_PIN] digits, 0 to 9 only (no other script's digits). */
    public fun isPin(pin: CharArray): Boolean = pin.size in MIN_PIN..MAX_PIN && pin.all { it in '0'..'9' }

    /** A pattern as the pads hand it over: at least [MIN_PATTERN_DOTS] different dots, '1' to '9'. */
    public fun isPattern(pattern: CharArray): Boolean =
        pattern.size >= MIN_PATTERN_DOTS && pattern.all { it in '1'..'9' } && pattern.distinct().size == pattern.size

    /** Dots 0 to 8 (left to right, top to bottom) as the characters '1' to '9'. */
    internal fun patternChars(dots: List<Int>): CharArray {
        require(dots.all { it in 0..8 } && dots.distinct().size == dots.size) { "Not a pattern" }
        return CharArray(dots.size) { '1' + dots[it] }
    }

    /**
     * Adds dot [i] to [dots], with the dot passed over on the way from the last one (in a row, column
     * or diagonal) first, as on Android's own lock screen. The drawn pad and the button pad both use
     * it, so one pattern gives the same characters either way.
     */
    internal fun addPatternDot(dots: MutableList<Int>, i: Int) {
        if (i in dots) return
        val last = dots.lastOrNull()
        if (last != null) {
            val (r1, c1) = last / 3 to last % 3
            val (r2, c2) = i / 3 to i % 3
            if ((r1 + r2) % 2 == 0 && (c1 + c2) % 2 == 0) {
                val mid = (r1 + r2) / 2 * 3 + (c1 + c2) / 2
                if (mid != last && mid != i && mid !in dots) dots.add(mid)
            }
        }
        dots.add(i)
    }
}
