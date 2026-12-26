package com.ks.utility.applock

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The rules for PINs and patterns, and key derivation, are tested where they live: kotlin/utility-crypto. */
class PinBufferTest {
    @Test fun thePinBufferHandsOverTheWholePinAndForgetsIt() {
        val pin = PinBuffer(4)
        pin.deleteLast() // nothing to delete
        assertNull(pin.add('1'))
        assertNull(pin.add('9'))
        pin.deleteLast()
        assertEquals(1, pin.count)
        assertNull(pin.add('2'))
        assertNull(pin.add('3'))
        val first = pin.add('4')!!
        assertContentEquals("1234".toCharArray(), first)
        assertEquals(0, pin.count)
        // The PIN handed over is the caller's own copy.
        "5678".dropLast(1).forEach { assertNull(pin.add(it)) }
        assertContentEquals("1234".toCharArray(), first)
        pin.wipe()
        assertEquals(0, pin.count)
        "000".forEach { assertNull(pin.add(it)) }
        assertContentEquals("0000".toCharArray(), pin.add('0'))
    }
}
