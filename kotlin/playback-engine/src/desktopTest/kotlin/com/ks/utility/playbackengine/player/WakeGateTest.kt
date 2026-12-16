package com.ks.utility.playbackengine.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class WakeGateTest {
    // issue: KU-059
    @Test fun aSleepingLoopArmsNoTimerAndAWakeIsNeverLost() = runTest {
        val gate = WakeGate()
        var wanted = false
        var looks = 0
        // The shape of both engines' loops.
        backgroundScope.launch {
            while (true) {
                if (!wanted) { gate.sleep(); continue }
                looks++
                delay(250)
            }
        }
        runCurrent()
        advanceTimeBy(10 * 60_000)
        runCurrent()
        assertEquals(0, looks, "a loop with nothing to watch looked anyway")
        // Playback is wanted: one wake, and it looks at its pace.
        wanted = true
        gate.wake()
        runCurrent()
        assertEquals(1, looks)
        advanceTimeBy(1_000)
        assertEquals(4, looks)
        // Nothing wanted again: at most one more look, then it sleeps for good.
        wanted = false
        advanceTimeBy(250)
        runCurrent()
        val settled = looks
        advanceTimeBy(10 * 60_000)
        runCurrent()
        assertEquals(settled, looks)
        // A wake that comes while it is looking is kept, so the next sleep returns at once.
        wanted = true
        gate.wake()
        gate.wake()
        runCurrent()
        assertEquals(settled + 1, looks)
    }
}
