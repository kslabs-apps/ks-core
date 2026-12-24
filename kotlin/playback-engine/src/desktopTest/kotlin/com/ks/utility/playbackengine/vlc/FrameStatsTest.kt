package com.ks.utility.playbackengine.vlc

import com.sun.jna.Pointer
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals

class FrameStatsTest {
    private class StubOutput : NativeVideoOutput {
        var calls = 0
        override val videoWidth: Int = 0
        override fun install(libDir: File, player: Pointer) = false
        override fun prepare(primaries: Int, transfer: Int, matrix: Int, fullRange: Boolean, mastering: ByteArray?, lightLevel: ByteArray?) = Unit
        override fun show(visible: Boolean, fill: Boolean) = Unit
        override fun frameCounts(): LongArray {
            calls += 1
            return longArrayOf(0L, 0L, 0L)
        }
    }

    @Test
    fun watchDoesNotStartThreadWhenDisabled() {
        if (FrameStats.enabled) return
        val output = StubOutput()
        FrameStats.watch(output)
        Thread.sleep(50)
        assertEquals(0, output.calls, "watch should return early without polling when disabled")
        val spawned = Thread.getAllStackTraces().keys.any { it.name == "frame-stats" }
        assertFalse(spawned, "frame-stats thread must not be spawned when disabled")
    }
}
