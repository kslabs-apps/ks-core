package com.ks.utility.playbackui.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackui.BrightnessControl
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.player.PlayerController
import kotlin.math.abs

/** What a touch gesture on the video is doing, shown in the middle of the screen while it lasts. */
internal sealed interface GestureHint {
    data class Seek(val targetMs: Long, val deltaMs: Long) : GestureHint
    data class Volume(val level: Int) : GestureHint
    data class Muted(val muted: Boolean) : GestureHint
    data class Speed(val speed: Float) : GestureHint
    data class Timing(val subtitle: Boolean, val delayMs: Long) : GestureHint
    data class Brightness(val level: Float) : GestureHint
    data class Fill(val fill: Boolean) : GestureHint
    data object Fast : GestureHint
}

/**
 * The phone's gestures on the video, as in the players people know:
 * - drag sideways to seek (the whole width is 90 seconds, or the file's length if shorter),
 *   with the target time shown, seeking when the finger lifts;
 * - drag up or down on the right half for volume, on the left half for brightness;
 * - pinch out to fill the screen (edges cut off), pinch in to fit the whole picture.
 * A drag that starts at the top or bottom edge is the system's (Home, the app switcher, the
 * notification shade) and does nothing here.
 * Taps, double taps and the long press for 2× are handled by the player's tap detector; a
 * gesture here consumes its events, so a drag is never also a tap.
 */
internal fun Modifier.phoneGestures(
    state: () -> PlaybackState,
    onEvent: () -> (PlayerEvent) -> Unit,
    /** Asked at each touch: an app may hand over a new object at every recomposition. */
    brightnessNow: () -> BrightnessControl?,
    fill: () -> Boolean,
    onFill: (Boolean) -> Unit,
    onHint: (GestureHint?) -> Unit,
    /** Whether something on the screen (the seek bar) has this touch for itself. */
    taken: () -> Boolean = { false },
    /** Told while a volume or brightness drag lasts. */
    onLevel: (Boolean) -> Unit = {},
    /** The system's gesture areas, asked at each touch. */
    systemEdges: () -> WindowInsets = { WindowInsets(0, 0, 0, 0) },
): Modifier = pointerInput(Unit) {
    // Never restarted by a recomposition: that would drop the drag in hand and leave its hint up.
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val start = down.position
        // The system may report nothing while its bars are hidden, so each edge has a least width.
        val least = EDGE.toPx()
        val atEdge = start.y < maxOf(systemEdges().getTop(this@pointerInput).toFloat(), least) ||
            start.y > size.height - maxOf(systemEdges().getBottom(this@pointerInput).toFloat(), least)
        val s0 = state()
        val brightness = brightnessNow()
        val startVolume = s0.volume
        val startBrightness = brightness?.current() ?: 0.5f
        var mode: Mode? = null
        var pinchStart = 0f
        var pinchDone = false
        var seekTarget = s0.positionMs
        try {
            do {
                val event = awaitPointerEvent()
                val pressed = event.changes.filter { it.pressed }
                // A drag a control has taken is not also one on the video.
                if (mode == null && (taken() || event.changes.any { it.isConsumed && it.pressed && it.previousPosition != it.position })) mode = Mode.Ignore
                if (pressed.size >= 2 && (mode == null || mode == Mode.Pinch)) {
                    val d = (pressed[0].position - pressed[1].position).getDistance()
                    if (mode == null) { mode = Mode.Pinch; pinchStart = d }
                    if (!pinchDone && pinchStart > 0f) {
                        val ratio = d / pinchStart
                        val wanted = when {
                            ratio > 1.2f -> true
                            ratio < 0.83f -> false
                            else -> null
                        }
                        if (wanted != null) {
                            pinchDone = true
                            if (wanted != fill()) onFill(wanted)
                            onHint(GestureHint.Fill(wanted))
                        }
                    }
                } else if (pressed.size == 1 && mode == null) {
                    val d: Offset = pressed[0].position - start
                    if (d.getDistance() > viewConfiguration.touchSlop) {
                        mode = when {
                            atEdge -> Mode.Edge
                            abs(d.x) > abs(d.y) -> if (s0.canSeek) Mode.Seek else Mode.Ignore
                            start.x > size.width / 2 -> Mode.Volume
                            brightness != null -> Mode.Brightness
                            else -> Mode.Ignore
                        }
                    }
                }
                val now = pressed.firstOrNull()?.position
                if (now != null) when (mode) {
                    Mode.Seek -> {
                        val span = minOf(SEEK_SPAN_MS, s0.durationMs)
                        val delta = ((now.x - start.x) / size.width * span).toLong()
                        seekTarget = (s0.positionMs + delta).coerceIn(0, s0.durationMs)
                        onHint(GestureHint.Seek(seekTarget, seekTarget - s0.positionMs))
                    }
                    Mode.Volume -> {
                        val level = (startVolume - (now.y - start.y) / size.height * 150f).toInt()
                            .coerceIn(0, PlayerController.MAX_VOLUME)
                        onEvent()(PlayerEvent.SetVolume(level))
                        onHint(GestureHint.Volume(level))
                    }
                    Mode.Brightness -> {
                        val level = (startBrightness - (now.y - start.y) / size.height * 1.5f).coerceIn(0.02f, 1f)
                        brightness?.set(level)
                        onHint(GestureHint.Brightness(level))
                    }
                    else -> Unit
                }
                if (mode == Mode.Volume || mode == Mode.Brightness) onLevel(true)
                if (mode != null && mode != Mode.Ignore) event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
            if (mode == Mode.Seek) onEvent()(PlayerEvent.SeekTo(seekTarget))
        } finally {
            // Also when the gesture is cut off (a question takes the screen): nothing stays up.
            // A level stays a while after the finger, which the screen times.
            if (mode == Mode.Volume || mode == Mode.Brightness) onLevel(false)
            else if (mode != null && mode != Mode.Ignore && mode != Mode.Edge) onHint(null)
        }
    }
}

/** [Edge] is consumed, so that it is not a tap or a long press either, and does nothing. */
private enum class Mode { Seek, Volume, Brightness, Pinch, Edge, Ignore }

private const val SEEK_SPAN_MS = 90_000L
private val EDGE = 32.dp
