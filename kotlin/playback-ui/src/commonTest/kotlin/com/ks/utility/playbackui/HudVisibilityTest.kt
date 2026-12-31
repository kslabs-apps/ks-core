package com.ks.utility.playbackui

import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HudVisibilityTest {
    private class RecordingEngine(initial: PlaybackState) : PlayerEngine {
        override val state: MutableStateFlow<PlaybackState> = MutableStateFlow(initial)
        val hudHistory: MutableList<Boolean> = mutableListOf()

        override fun setHudVisible(visible: Boolean) { hudHistory += visible }
        override fun open(media: MediaRef, startPositionMs: Long) {}
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { state.value = state.value.copy(positionMs = positionMs) }
        override fun setVolume(volume: Int) {}
        override fun setMuted(muted: Boolean) {}
        override fun setSpeed(speed: Float) {}
        override fun selectAudioTrack(id: Int) {}
        override fun selectSubtitleTrack(id: Int?) {}
        override fun addSubtitle(uri: String) {}
        override fun stop() {}
        override fun release() {}
    }

    @Test
    fun activeBoundaryDetectsAbRepeatSkippableAndLookaheadWindow() {
        val intro = PlaybackMark(kind = MarkKind.Intro, startMs = 10_000L, endMs = 40_000L, source = MarkSource.User)
        assertFalse(hasActiveBoundary(50_000L, AbRepeat(), emptyList(), null))
        assertFalse(hasActiveBoundary(50_000L, AbRepeat(startMs = 5_000L), emptyList(), null))
        assertTrue(hasActiveBoundary(50_000L, AbRepeat(startMs = 5_000L, endMs = 15_000L), emptyList(), null))
        assertTrue(hasActiveBoundary(50_000L, AbRepeat(), emptyList(), intro))

        assertFalse(hasActiveBoundary(7_999L, AbRepeat(), listOf(intro), null))
        assertTrue(hasActiveBoundary(8_000L, AbRepeat(), listOf(intro), null))
        assertTrue(hasActiveBoundary(25_000L, AbRepeat(), listOf(intro), null))
        assertTrue(hasActiveBoundary(40_000L, AbRepeat(), listOf(intro), null))
        assertFalse(hasActiveBoundary(40_001L, AbRepeat(), listOf(intro), null))
    }

    @Test
    fun stateHolderForwardsHudVisibilityAndOverridesForAbRepeatAndSkipMarks() = runTest {
        val media = MediaRef("file:///movie.mkv", "Movie")
        val intro = PlaybackMark(kind = MarkKind.Intro, startMs = 10_000L, endMs = 40_000L, source = MarkSource.User)
        val marks = object : PlaybackMarks {
            override fun marks(itemId: String): Flow<List<PlaybackMark>> = flowOf(listOf(intro))
        }
        val engine = RecordingEngine(
            PlaybackState(status = PlaybackStatus.Playing, media = media, positionMs = 60_000L, durationMs = 600_000L),
        )
        val holder = PlayerStateHolder(engine, backgroundScope, marks = marks)
        runCurrent()
        assertEquals(listOf(true), engine.hudHistory)

        holder.onEvent(PlayerEvent.SetHudVisible(false))
        assertEquals(listOf(true, false), engine.hudHistory)

        // Setting only A does not keep 5 Hz polling active.
        holder.onEvent(PlayerEvent.CycleAbRepeat)
        assertEquals(listOf(true, false), engine.hudHistory)

        // Setting B activates the loop and forces 5 Hz polling while HUD stays hidden.
        engine.state.value = engine.state.value.copy(positionMs = 65_000L)
        runCurrent()
        holder.onEvent(PlayerEvent.CycleAbRepeat)
        assertEquals(listOf(true, false, true), engine.hudHistory)

        // Clearing A-B repeat drops back to 1 Hz while HUD stays hidden.
        holder.onEvent(PlayerEvent.ClearAbRepeat)
        assertEquals(listOf(true, false, true, false), engine.hudHistory)

        // Entering the skip-mark lookahead window promotes polling to 5 Hz.
        engine.state.value = engine.state.value.copy(positionMs = 9_000L)
        runCurrent()
        assertEquals(listOf(true, false, true, false, true), engine.hudHistory)

        // Past the mark drops back to 1 Hz.
        engine.state.value = engine.state.value.copy(positionMs = 50_000L)
        runCurrent()
        assertEquals(listOf(true, false, true, false, true, false), engine.hudHistory)

        // Restoring HUD visibility promotes back to 5 Hz.
        holder.onEvent(PlayerEvent.SetHudVisible(true))
        assertEquals(listOf(true, false, true, false, true, false, true), engine.hudHistory)
    }
}
