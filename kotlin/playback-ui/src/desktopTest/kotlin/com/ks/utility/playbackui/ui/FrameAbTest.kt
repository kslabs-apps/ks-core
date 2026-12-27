package com.ks.utility.playbackui.ui

import androidx.compose.ui.input.key.Key
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackui.AbRepeat
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerStateHolder
import com.ks.utility.playbackui.abLoopTarget
import com.ks.utility.playbackui.cycleAbRepeat
import com.ks.utility.playbackui.player.PlayerAction
import com.ks.utility.playbackui.testkit.FakeEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spec 53 J4 (Page 13 C4): frame step forward/back, A–B repeat, snapshot, and non-clashing shortcuts. */
class FrameAbTest {
    private val base = PlaybackState(
        status = PlaybackStatus.Playing,
        media = MediaRef("file:///film.mkv", "film.mkv"),
        positionMs = 10_000L,
        durationMs = 60_000L,
        hasVideo = true,
    )

    @Test fun abRepeatCyclesLoopsAndResetsOnNewMedia() {
        var ab = AbRepeat()
        assertFalse(ab.active)
        ab = cycleAbRepeat(ab, 10_000L)
        assertEquals(AbRepeat(10_000L, null), ab)
        ab = cycleAbRepeat(ab, 20_000L)
        assertTrue(ab.active)
        assertNull(abLoopTarget(ab, 15_000L))
        assertEquals(10_000L, abLoopTarget(ab, 20_000L))
        assertEquals(10_000L, abLoopTarget(ab, 25_000L))
        ab = cycleAbRepeat(ab, 12_000L)
        assertEquals(AbRepeat(), ab)

        // Setting B <= A clears cleanly.
        assertEquals(AbRepeat(), cycleAbRepeat(AbRepeat(10_000L, null), 10_000L))

        val engine = FakeEngine(base)
        val holder = PlayerStateHolder(engine, CoroutineScope(Dispatchers.Unconfined))
        holder.onEvent(PlayerEvent.CycleAbRepeat)
        engine.state.value = engine.state.value.copy(positionMs = 15_000L)
        holder.onEvent(PlayerEvent.CycleAbRepeat)
        assertTrue(holder.state.value.abRepeat.active)
        engine.state.value = engine.state.value.copy(positionMs = 16_000L)
        assertEquals(10_000L, engine.state.value.positionMs, "active A-B repeat seeks back to A")
        engine.open(MediaRef("file:///other.mkv", "other.mkv"))
        assertEquals(AbRepeat(), holder.state.value.abRepeat, "new media clears A-B repeat")
    }

    @Test fun frameStepAbAndSnapshotKeysMapWithoutClash() {
        assertEquals(PlayerAction.FrameBack, actionForKey(Key.Comma))
        assertEquals(PlayerAction.FrameForward, actionForKey(Key.Period))
        assertEquals(PlayerAction.CycleAbRepeat, actionForKey(Key.L))
        assertEquals(PlayerAction.SaveSnapshot, actionForKey(Key.T))

        assertEquals(PlayerEvent.StepFrameBack, eventFor(PlayerAction.FrameBack, base, PlayerFormFactor.Desktop))
        assertEquals(PlayerEvent.StepFrameForward, eventFor(PlayerAction.FrameForward, base, PlayerFormFactor.Desktop))
        assertEquals(PlayerEvent.CycleAbRepeat, eventFor(PlayerAction.CycleAbRepeat, base, PlayerFormFactor.Desktop))
        assertEquals(PlayerEvent.SaveSnapshot, eventFor(PlayerAction.SaveSnapshot, base, PlayerFormFactor.Desktop))

        val engine = FakeEngine(base)
        val holder = PlayerStateHolder(engine, CoroutineScope(Dispatchers.Unconfined))
        holder.onEvent(PlayerEvent.StepFrameForward)
        holder.onEvent(PlayerEvent.StepFrameBack)
        assertTrue("frameForward" in engine.calls)
        assertTrue("frameBack" in engine.calls)
    }
}
