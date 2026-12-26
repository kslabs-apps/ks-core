package com.ks.utility.applock

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SecretsTest {
    @Test fun pinRules() {
        for (ok in listOf("0000", "1234", "123456", "123456789012")) assertTrue(Secrets.isPin(ok.toCharArray()), ok)
        for (bad in listOf("", "123", "1234567890123", "12a4", "12 4", "१२३४")) assertFalse(Secrets.isPin(bad.toCharArray()), bad)
    }

    @Test fun patternRules() {
        for (ok in listOf("1236", "123654789")) assertTrue(Secrets.isPattern(ok.toCharArray()), ok)
        for (bad in listOf("", "123", "1231", "0123", "12a3")) assertFalse(Secrets.isPattern(bad.toCharArray()), bad)
    }

    @Test fun patternChars() {
        assertContentEquals("1259".toCharArray(), Secrets.patternChars(listOf(0, 1, 4, 8)))
        assertFailsWith<IllegalArgumentException> { Secrets.patternChars(listOf(0, 1, 0)) }
        assertFailsWith<IllegalArgumentException> { Secrets.patternChars(listOf(9)) }
    }

    @Test fun skippedMiddleDotIsAdded() {
        fun pattern(vararg taps: Int) = mutableListOf<Int>().also { d -> taps.forEach { Secrets.addPatternDot(d, it) } }
        assertEquals(listOf(0, 1, 2), pattern(0, 2)) // row
        assertEquals(listOf(0, 3, 6), pattern(0, 6)) // column
        assertEquals(listOf(0, 4, 8), pattern(0, 8)) // diagonal
        assertEquals(listOf(4, 0, 1, 2), pattern(4, 0, 2)) // 0 -> 2 passes 1
        assertEquals(listOf(1, 0, 2), pattern(1, 0, 2)) // 1 already chosen: not added twice
        assertEquals(listOf(0, 5), pattern(0, 5)) // a knight's move passes no dot
        assertEquals(listOf(0, 1), pattern(0, 1, 1)) // a dot is used once
    }

    @Test fun wipe() {
        assertContentEquals(CharArray(3), "123".toCharArray().also { it.wipe() })
        assertContentEquals(ByteArray(3), byteArrayOf(1, 2, 3).also { it.wipe() })
    }
}
