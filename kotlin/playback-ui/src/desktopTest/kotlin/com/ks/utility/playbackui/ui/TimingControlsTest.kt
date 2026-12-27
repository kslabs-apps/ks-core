package com.ks.utility.playbackui.ui

import androidx.compose.ui.input.key.Key
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerStateHolder
import com.ks.utility.playbackui.player.PlayerAction
import com.ks.utility.playbackui.testkit.FakeEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Spec 53 J2 (Page 13 C1): subtitle and audio timing offset in ±0.1 s steps, reset to 0,
 * keyboard bindings G/H/J/K, corner HUD formatting, and clamping in PlayerStateHolder.
 */
class TimingControlsTest {
    private val base = PlaybackState(
        status = PlaybackStatus.Playing,
        media = MediaRef("file:///film.mkv", "film.mkv"),
        subtitleDelayMs = 200L,
        audioDelayMs = -100L,
    )

    @Test fun formatDelayFormatsTenthsOfASecond() {
        assertEquals("0.0 s", formatDelaySeconds(0L))
        assertEquals("+0.1 s", formatDelaySeconds(100L))
        assertEquals("−0.2 s", formatDelaySeconds(-200L))
        assertEquals("+1.5 s", formatDelaySeconds(1_500L))
    }

    @Test fun keysAndHudMapSubtitleAndAudioTiming() {
        assertEquals(PlayerAction.SubtitleEarlier, actionForKey(Key.G))
        assertEquals(PlayerAction.SubtitleLater, actionForKey(Key.H))
        assertEquals(PlayerAction.AudioEarlier, actionForKey(Key.J))
        assertEquals(PlayerAction.AudioLater, actionForKey(Key.K))

        assertEquals(PlayerEvent.SetSubtitleDelay(100L), eventFor(PlayerAction.SubtitleEarlier, base, PlayerFormFactor.Desktop))
        assertEquals(PlayerEvent.SetSubtitleDelay(300L), eventFor(PlayerAction.SubtitleLater, base, PlayerFormFactor.Desktop))
        assertEquals(PlayerEvent.SetAudioDelay(-200L), eventFor(PlayerAction.AudioEarlier, base, PlayerFormFactor.Desktop))
        assertEquals(PlayerEvent.SetAudioDelay(0L), eventFor(PlayerAction.AudioLater, base, PlayerFormFactor.Desktop))

        assertEquals(GestureHint.Timing(subtitle = true, delayMs = 300L), desktopHudHint(PlayerAction.SubtitleLater, base))
        assertEquals(GestureHint.Timing(subtitle = false, delayMs = -200L), desktopHudHint(PlayerAction.AudioEarlier, base))
    }

    @Test fun holderForwardsClampedTimingOffsetsAndReset() {
        val engine = FakeEngine(base)
        val holder = PlayerStateHolder(engine, CoroutineScope(Dispatchers.Unconfined))
        holder.onEvent(PlayerEvent.SetSubtitleDelay(500L))
        assertEquals(500L, engine.state.value.subtitleDelayMs)
        holder.onEvent(PlayerEvent.SetSubtitleDelay(999_999L))
        assertEquals(60_000L, engine.state.value.subtitleDelayMs)
        holder.onEvent(PlayerEvent.SetSubtitleDelay(0L))
        assertEquals(0L, engine.state.value.subtitleDelayMs)

        holder.onEvent(PlayerEvent.SetAudioDelay(-300L))
        assertEquals(-300L, engine.state.value.audioDelayMs)
        holder.onEvent(PlayerEvent.SetAudioDelay(-999_999L))
        assertEquals(-60_000L, engine.state.value.audioDelayMs)
        holder.onEvent(PlayerEvent.SetAudioDelay(0L))
        assertEquals(0L, engine.state.value.audioDelayMs)
    }
}
