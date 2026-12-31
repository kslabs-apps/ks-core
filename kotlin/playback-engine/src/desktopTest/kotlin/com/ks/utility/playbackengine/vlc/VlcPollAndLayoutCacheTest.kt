package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.player.WakeGate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VlcPollAndLayoutCacheTest {
    @Test
    fun trackEventsIncludeLengthAndElementaryStreamChanges() {
        val events = VlcPlayerEngine.TRACK_EVENTS.toSet()
        assertEquals(
            setOf(
                LibVlc.EVENT_LENGTH_CHANGED,
                LibVlc.EVENT_ES_ADDED,
                LibVlc.EVENT_ES_DELETED,
                LibVlc.EVENT_ES_SELECTED,
            ),
            events,
        )
    }

    @Test
    fun tracksRefreshOnlyOnStateTransitionOrDirtyEvent() {
        assertTrue(VlcPlayerEngine.shouldRefreshTracks(LibVlc.STATE_PLAYING, LibVlc.STATE_OPENING, tracksDirty = false))
        assertTrue(VlcPlayerEngine.shouldRefreshTracks(LibVlc.STATE_PLAYING, LibVlc.STATE_PLAYING, tracksDirty = true))
        assertTrue(VlcPlayerEngine.shouldRefreshTracks(LibVlc.STATE_PAUSED, LibVlc.STATE_PLAYING, tracksDirty = false))
        assertFalse(VlcPlayerEngine.shouldRefreshTracks(LibVlc.STATE_PLAYING, LibVlc.STATE_PLAYING, tracksDirty = false))
        assertFalse(VlcPlayerEngine.shouldRefreshTracks(LibVlc.STATE_PAUSED, LibVlc.STATE_PAUSED, tracksDirty = false))
    }

    @Test
    fun pollIntervalDropsToOneHertzWhenHudHiddenDuringSteadyPlayback() {
        assertEquals(
            VlcPlayerEngine.POLL_HIDDEN_MS,
            VlcPlayerEngine.pollIntervalMs(LibVlc.STATE_PLAYING, hudVisible = false, buffering = false, seekSettling = false),
        )
        assertEquals(1_000L, VlcPlayerEngine.POLL_HIDDEN_MS)
        assertEquals(200L, VlcPlayerEngine.POLL_MS)

        assertEquals(
            VlcPlayerEngine.POLL_MS,
            VlcPlayerEngine.pollIntervalMs(LibVlc.STATE_PLAYING, hudVisible = true, buffering = false, seekSettling = false),
        )
        assertEquals(
            VlcPlayerEngine.POLL_MS,
            VlcPlayerEngine.pollIntervalMs(LibVlc.STATE_PLAYING, hudVisible = false, buffering = true, seekSettling = false),
        )
        assertEquals(
            VlcPlayerEngine.POLL_MS,
            VlcPlayerEngine.pollIntervalMs(LibVlc.STATE_PLAYING, hudVisible = false, buffering = false, seekSettling = true),
        )
        assertEquals(
            VlcPlayerEngine.POLL_MS,
            VlcPlayerEngine.pollIntervalMs(LibVlc.STATE_OPENING, hudVisible = false, buffering = false, seekSettling = false),
        )
    }

    @Test
    fun wakeGateSleepUpToWakesEarlyAndTimesOutCleanly() = runTest {
        val gate = WakeGate()
        assertFalse(gate.sleepUpTo(500L))

        gate.wake()
        gate.drain()
        assertFalse(gate.sleepUpTo(200L))

        val waker = launch {
            delay(50L)
            gate.wake()
        }
        assertTrue(gate.sleepUpTo(1_000L))
        waker.join()
    }

    @Test
    fun videoLayoutCachesSharedRangeAndMatrixArrays() {
        val hdA = VideoFrames.Layout(1920, 1080, VideoFrames.Chroma.I420, VideoColour(fullRange = false, matrix = 0))
        val hdB = VideoFrames.Layout(1280, 720, VideoFrames.Chroma.I420, VideoColour(fullRange = false, matrix = 1))
        assertSame(hdA.range, hdB.range, "I420 limited range should reuse shared array")
        assertSame(hdA.matrix, hdB.matrix, "BT.709 matrix should reuse shared array")

        val sd = VideoFrames.Layout(640, 480, VideoFrames.Chroma.I420, VideoColour(fullRange = true, matrix = 0))
        assertContentEquals(floatArrayOf(0f, 1f, 128f / 255f, 1f), sd.range)
        assertContentEquals(floatArrayOf(1.402f, 0.34414f, 0.71414f, 1.772f), sd.matrix)

        val uhd = VideoFrames.Layout(3840, 2160, VideoFrames.Chroma.P010, VideoColour(fullRange = false, matrix = 0))
        assertContentEquals(
            floatArrayOf(4096f / 65535f, 65535f / (876f * 64f), 32768f / 65535f, 65535f / (896f * 64f)),
            uhd.range,
        )
        assertContentEquals(floatArrayOf(1.4746f, 0.16455f, 0.57135f, 1.8814f), uhd.matrix)

        val p010Full = VideoFrames.Layout(1920, 1080, VideoFrames.Chroma.P010, VideoColour(fullRange = true, matrix = 9))
        assertContentEquals(floatArrayOf(0f, 65535f / 65472f, 32768f / 65535f, 65535f / 65472f), p010Full.range)
        assertSame(uhd.matrix, p010Full.matrix, "BT.2020 matrix should reuse shared array")
    }
}
