package com.ks.utility.applock

import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.hypot

/** Fewer dots than this are a stray touch, not a try. */
private const val MIN_DRAWN_DOTS = 2

/** The pattern pads' texts, in the app's language. Dots and places count from 1. */
public class PatternPadLabels(
    /** What the drawn pad is, for a screen reader. */
    public val pad: String,
    /** "Dot 5". */
    public val dot: (dot: Int) -> String,
    /** "Dot 5, number 2 in the pattern". */
    public val dotChosen: (dot: Int, place: Int) -> String,
    public val clear: String,
    public val done: String,
)

/** True while TalkBack or another explore-by-touch service is on; follows changes. */
@Composable
public fun rememberTouchExploration(): Boolean {
    val context = LocalContext.current
    val am = remember { context.getSystemService(AccessibilityManager::class.java) }
    var on by remember { mutableStateOf(am?.isTouchExplorationEnabled == true) }
    DisposableEffect(am) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { on = it }
        am?.addTouchExplorationStateChangeListener(listener)
        onDispose { am?.removeTouchExplorationStateChangeListener(listener) }
    }
    return on
}

/**
 * A 3 x 3 pattern pad. A dot passed over between two chosen dots in a straight line is added too, as on
 * Android's own lock screen. [onDone] gets the dots as characters '1' to '9' (left to right, top to
 * bottom) when the finger lifts, and wipes them; the pad clears itself. A tap, or a gesture that reached
 * fewer than two dots, is no pattern and is not handed over, so that it never counts as a wrong try. A
 * pattern of two or three dots is: [Secrets.isPattern] is the rule for a new one.
 *
 * Only the first finger draws, from the dot it touches first. The pad keeps the gesture from a page that
 * scrolls. A gesture Android cancels, or a pad disabled meanwhile, hands over nothing.
 *
 * With TalkBack a drawn pattern cannot be used, so the dots become buttons ([AccessiblePatternPad]); pass
 * [buttons] to offer that to others too (Switch Access, a keyboard).
 */
@Composable
public fun PatternPad(
    onDone: (CharArray) -> Unit,
    labels: PatternPadLabels,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    buttons: Boolean = rememberTouchExploration(),
) {
    if (buttons) AccessiblePatternPad(onDone, labels, modifier, enabled) else DrawnPatternPad(onDone, labels.pad, modifier, enabled)
}

@Composable
private fun DrawnPatternPad(onDone: (CharArray) -> Unit, description: String, modifier: Modifier, enabled: Boolean) {
    val dots = remember { mutableStateListOf<Int>() }
    var finger by remember { mutableStateOf<Offset?>(null) }
    // The gesture code below starts once; it must still call the newest onDone.
    val done by rememberUpdatedState(onDone)
    val line = MaterialTheme.colorScheme.primary
    val dotColor = MaterialTheme.colorScheme.onSurfaceVariant

    Canvas(
        modifier
            .widthIn(max = 360.dp)
            .fillMaxWidth()
            .aspectRatio(1f)
            .semantics { contentDescription = description }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val cell = size.width / 3f
                fun center(i: Int) = Offset(cell * (i % 3) + cell / 2, cell * (i / 3) + cell / 2)
                fun visit(p: Offset) {
                    val dot = (0..8).firstOrNull { i ->
                        val c = center(i)
                        hypot(p.x - c.x, p.y - c.y) < cell * 0.32f
                    }
                    if (dot != null) Secrets.addPatternDot(dots, dot)
                    finger = p
                }
                // Not detectDragGestures: it starts where the finger is after the touch slop, so a
                // fast swipe would lose its first dot.
                awaitEachGesture {
                    var result: CharArray? = null
                    try {
                        val down = awaitFirstDown()
                        down.consume()
                        visit(down.position)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            // Taken by a parent, or cancelled by Android: no pattern.
                            if (change.isConsumed) break
                            change.historical.forEach { visit(it.position) }
                            visit(change.position)
                            // Other fingers too, so that none scrolls the page under the drawing.
                            event.changes.forEach { it.consume() }
                            if (!change.pressed) {
                                if (dots.size >= MIN_DRAWN_DOTS) result = Secrets.patternChars(dots)
                                break
                            }
                        }
                    } finally {
                        // Also when the pad is disabled or leaves the screen in the middle of a drawing.
                        dots.clear()
                        finger = null
                    }
                    result?.let(done)
                }
            },
    ) {
        val cell = size.width / 3f
        fun center(i: Int) = Offset(cell * (i % 3) + cell / 2, cell * (i / 3) + cell / 2)
        for (k in 1 until dots.size) {
            drawLine(line, center(dots[k - 1]), center(dots[k]), strokeWidth = 10f, cap = StrokeCap.Round)
        }
        val f = finger
        if (f != null && dots.isNotEmpty()) {
            drawLine(line.copy(alpha = 0.5f), center(dots.last()), f, strokeWidth = 10f, cap = StrokeCap.Round)
        }
        for (i in 0..8) {
            val on = i in dots
            drawCircle(if (on) line else dotColor, radius = if (on) cell * 0.11f else cell * 0.07f, center = center(i))
        }
    }
}

/**
 * The pattern pad for screen-reader users: nine buttons in the same 3 x 3 order. Each double tap adds
 * that dot; the button says which place it has in the pattern. Done hands the pattern
 * over, as [PatternPad], from two dots on.
 */
@Composable
public fun AccessiblePatternPad(
    onDone: (CharArray) -> Unit,
    labels: PatternPadLabels,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val dots = remember { mutableStateListOf<Int>() }
    Column(modifier.widthIn(max = 360.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in 0..2) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (col in 0..2) {
                    val dot = row * 3 + col
                    val place = dots.indexOf(dot)
                    val label = if (place >= 0) labels.dotChosen(dot + 1, place + 1) else labels.dot(dot + 1)
                    val content: @Composable () -> Unit = { Text(if (place >= 0) (place + 1).toString() else "•") }
                    val m = Modifier.weight(1f).aspectRatio(1f).testTag("dot$dot")
                        .semantics { contentDescription = label; selected = place >= 0 }
                    if (place >= 0) {
                        Button(onClick = {}, enabled = enabled, modifier = m) { content() }
                    } else {
                        OutlinedButton(onClick = { Secrets.addPatternDot(dots, dot) }, enabled = enabled, modifier = m) { content() }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                onClick = { dots.clear() },
                enabled = enabled && dots.isNotEmpty(),
                modifier = Modifier.weight(1f).testTag("patternClear"),
            ) { Text(labels.clear) }
            Button(
                onClick = {
                    val result = Secrets.patternChars(dots)
                    dots.clear()
                    onDone(result)
                },
                enabled = enabled && dots.size >= MIN_DRAWN_DOTS,
                modifier = Modifier.weight(1f).testTag("patternDone"),
            ) { Text(labels.done) }
        }
    }
}
