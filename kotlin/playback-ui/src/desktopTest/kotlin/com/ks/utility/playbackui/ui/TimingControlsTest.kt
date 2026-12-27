package com.ks.utility.playbackui.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Spec 53 J2 (Page 13 C1): subtitle and audio timing offset in ±0.1 s steps, reset to 0,
 * keyboard bindings G/H/J/K, corner HUD formatting, clamping, and fixed − / + button positions.
 */
@OptIn(InternalComposeUiApi::class)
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

    @Test fun minusAndPlusButtonsNeverShiftWhenResetAppearsOrWidthChangesInEnAndHi() {
        val before = Locale.getDefault()
        try {
            for ((lang, earlierLabel, laterLabel) in listOf(
                Triple("en", "Earlier (−0.1 s)", "Later (+0.1 s)"),
                Triple("hi", "पहले (−0.1 s)", "बाद में (+0.1 s)"),
            )) {
                Locale.setDefault(Locale.forLanguageTag(lang))
                var delayMs by mutableStateOf(0L)
                val scene = ImageComposeScene(420, 120, Density(1f)) {
                    CompositionLocalProvider(
                        LocalFormFactor provides PlayerFormFactor.Desktop,
                    ) {
                        Box(Modifier.width(380.dp)) {
                            TimingRow(delayMs = delayMs, onChange = { delayMs = it })
                        }
                    }
                }
                try {
                    var time = 0L
                    fun pump() {
                        repeat(6) { time += 16_000_000L; scene.render(time) }
                    }
                    fun findBounds(desc: String): Rect {
                        val all = mutableListOf<SemanticsNode>()
                        fun walk(n: SemanticsNode) { all += n; n.children.forEach(::walk) }
                        scene.semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
                        return all.first {
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(desc) == true
                        }.boundsInRoot
                    }
                    fun clickAt(pt: Offset) {
                        scene.sendPointerEvent(PointerEventType.Press, pt, timeMillis = time / 1_000_000L)
                        pump()
                        scene.sendPointerEvent(PointerEventType.Release, pt, timeMillis = time / 1_000_000L)
                        pump()
                    }

                    pump()
                    val minusAt0 = findBounds(earlierLabel)
                    val plusAt0 = findBounds(laterLabel)
                    val plusCenter = plusAt0.center

                    // Click the EXACT same coordinate twice without re-finding `+`: must reach +200 ms.
                    clickAt(plusCenter)
                    assertEquals(100L, delayMs, "$lang first click at fixed coordinate")
                    clickAt(plusCenter)
                    assertEquals(200L, delayMs, "$lang second click at fixed coordinate")

                    // With Reset visible at +0.2 s, both − and + bounds must not move.
                    assertEquals(minusAt0, findBounds(earlierLabel), "$lang minus moved at +0.2 s")
                    assertEquals(plusAt0, findBounds(laterLabel), "$lang plus moved at +0.2 s")

                    // Even at −10.0 s (widest readout), both − and + bounds must stay fixed.
                    delayMs = -10_000L
                    pump()
                    assertEquals(minusAt0, findBounds(earlierLabel), "$lang minus moved at −10.0 s")
                    assertEquals(plusAt0, findBounds(laterLabel), "$lang plus moved at −10.0 s")
                } finally {
                    scene.close()
                }
            }
        } finally {
            Locale.setDefault(before)
        }
    }
}
