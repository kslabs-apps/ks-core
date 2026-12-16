package com.ks.utility.applock

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** The PIN pad's texts for a screen reader, in the app's language. The digits are 0 to 9 in every language. */
public class PinPadLabels(
    /** "2 of 4 digits entered"; never the digits themselves. */
    public val entered: (entered: Int, length: Int) -> String,
    /** "Delete the last digit". */
    public val delete: String,
)

/** The digits typed so far, in an array that is wiped; only their number is Compose state. */
internal class PinBuffer(private val length: Int) {
    private val digits = CharArray(length)
    var count by mutableIntStateOf(0)
        private set

    /** Adds [digit]; the last one gives the whole PIN and empties the buffer. */
    fun add(digit: Char): CharArray? {
        digits[count] = digit
        count++
        return if (count == length) digits.copyOf().also { wipe() } else null
    }

    fun deleteLast() {
        if (count == 0) return
        count--
        digits[count] = '\u0000'
    }

    fun wipe() {
        digits.wipe()
        count = 0
    }
}

/**
 * A PIN pad of its own, so the PIN never goes through a keyboard app: a row of marks and the digits.
 * [onDone] gets the PIN when its last digit of [length] is typed, and wipes it; the pad clears itself.
 * What is typed is also wiped when the pad is disabled or leaves the screen, and is never saved state.
 */
@Composable
public fun PinPad(
    length: Int,
    onDone: (CharArray) -> Unit,
    labels: PinPadLabels,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    require(length in Secrets.MIN_PIN..Secrets.MAX_PIN) { "The PIN length is out of range" }
    val pin = remember(length) { PinBuffer(length) }
    DisposableEffect(pin, enabled) { onDispose { pin.wipe() } }

    Column(
        modifier.widthIn(max = 360.dp).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Marks(pin.count, length, labels.entered(pin.count, length))
        for (row in listOf("123", "456", "789")) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (digit in row) Digit(digit, enabled, Modifier.weight(1f)) { pin.add(digit)?.let(onDone) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            Digit('0', enabled, Modifier.weight(1f)) { pin.add('0')?.let(onDone) }
            TextButton(
                onClick = pin::deleteLast,
                enabled = enabled && pin.count > 0,
                modifier = Modifier.weight(1f).heightIn(min = KEY_HEIGHT).testTag("pinDelete")
                    .semantics { contentDescription = labels.delete },
            ) { DeleteIcon() }
        }
    }
}

private val KEY_HEIGHT = 64.dp

@Composable
private fun Digit(digit: Char, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = PaddingValues(4.dp),
        modifier = modifier.heightIn(min = KEY_HEIGHT).testTag("pin$digit"),
    ) { Text(digit.toString(), style = MaterialTheme.typography.headlineSmall) }
}

@Composable
private fun Marks(count: Int, length: Int, description: String) {
    val color = MaterialTheme.colorScheme.primary
    Row(
        Modifier.padding(vertical = 16.dp).testTag("pinMarks").clearAndSetSemantics {
            contentDescription = description
            liveRegion = LiveRegionMode.Polite
        },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        repeat(length) { i ->
            Canvas(Modifier.size(14.dp)) {
                val stroke = 2.dp.toPx()
                if (i < count) drawCircle(color) else drawCircle(color, radius = (size.minDimension - stroke) / 2, style = Stroke(stroke))
            }
        }
    }
}

/** The usual "delete to the left" key, drawn here so no icon library is needed. */
@Composable
private fun DeleteIcon() {
    val color = LocalContentColor.current
    Canvas(Modifier.size(28.dp)) {
        val stroke = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val outline = Path().apply {
            moveTo(size.width * 0.08f, size.height * 0.5f)
            lineTo(size.width * 0.32f, size.height * 0.2f)
            lineTo(size.width * 0.92f, size.height * 0.2f)
            lineTo(size.width * 0.92f, size.height * 0.8f)
            lineTo(size.width * 0.32f, size.height * 0.8f)
            close()
        }
        drawPath(outline, color, style = stroke)
        drawLine(color, Offset(size.width * 0.5f, size.height * 0.38f), Offset(size.width * 0.74f, size.height * 0.62f), stroke.width, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.74f, size.height * 0.38f), Offset(size.width * 0.5f, size.height * 0.62f), stroke.width, StrokeCap.Round)
    }
}
