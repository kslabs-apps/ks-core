package com.ks.utility.playbackengine.vlc

import kotlin.test.Test
import kotlin.test.assertEquals

/** The step script for checks without a person reads times and actions, skipping what it cannot read. */
class TestStepsTest {
    @Test
    fun readsStepsAndSkipsBadOnes() {
        assertEquals(
            listOf(5.0 to "speed=0.25", 10.5 to "seek=2000", 12.0 to "pause"),
            TestSteps.parse("5:speed=0.25; 10.5:seek=2000;x:play;12:pause;14:"),
        )
    }
}
