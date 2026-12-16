package com.ks.utility.applock

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The pads on a device: what they hand over, their labels, sizes, and Hindi at the largest font. */
@RunWith(AndroidJUnit4::class)
class PadsTest {
    @get:Rule val rule = createComposeRule()

    private val pinLabels = PinPadLabels({ n, of -> "$of में से $n अंक भरे" }, "आखिरी अंक हटाएँ")
    private val patternLabels = PatternPadLabels("पैटर्न पैड", { "बिंदु $it" }, { d, p -> "बिंदु $d, पैटर्न में $p" }, "साफ़ करें", "हो गया")
    private var result: String? = null

    private fun type(digits: String) = digits.forEach { rule.onNodeWithTag("pin$it").performClick() }

    /** A 320 dp wide phone at font scale 2, on a page that scrolls. */
    @Composable private fun SmallPhoneLargeFont(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
            Column(Modifier.width(272.dp).verticalScroll(rememberScrollState())) { content() }
        }
    }

    @Test fun tapsGiveTheDrawnPattern() {
        rule.setContent { AccessiblePatternPad({ result = String(it) }, patternLabels) }
        // An L: 0, then 6 (passes 3), then 8 (passes 7).
        listOf(0, 6, 8).forEach { rule.onNodeWithTag("dot$it").performClick() }
        rule.onNodeWithTag("dot3").assertIsSelected().assertContentDescriptionEquals("बिंदु 4, पैटर्न में 2")
        rule.onNodeWithTag("dot1").assertContentDescriptionEquals("बिंदु 2")
        rule.onNodeWithTag("patternDone").performClick()
        rule.waitForIdle()
        assertEquals("14789", result)
        rule.onNodeWithTag("patternDone").assertIsNotEnabled()
    }

    private fun TouchInjectionScope.dot(i: Int) = Offset(width / 6f * (2 * (i % 3) + 1), height / 6f * (2 * (i / 3) + 1))

    private fun draw(gesture: TouchInjectionScope.() -> Unit) {
        rule.onNodeWithTag("pad").performTouchInput(gesture)
        rule.waitForIdle()
    }

    private fun setDrawnPad() = rule.setContent { DrawnPad() }

    @Composable private fun DrawnPad(enabled: Boolean = true) =
        PatternPad({ result = String(it) }, patternLabels, Modifier.testTag("pad"), enabled, buttons = false)

    @Test fun aDrawnPatternReachesTheNewestCallback() {
        var second by mutableStateOf(false)
        rule.setContent {
            val now = second
            PatternPad({ result = (if (now) "second " else "first ") + String(it) }, patternLabels, Modifier.testTag("pad"), buttons = false)
        }
        rule.runOnIdle { second = true }
        draw { down(dot(0)); listOf(1, 2, 5, 8).forEach { moveTo(dot(it)) }; up() }
        assertEquals("second 12369", result)
    }

    @Test fun aFastSwipeKeepsItsFirstDot() {
        setDrawnPad()
        draw { down(dot(0)); moveTo(dot(2)); up() }
        assertEquals("123", result)
        draw { down(dot(4)); moveTo(dot(5)); up() }
        assertEquals("56", result)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun dotsPassedBetweenTwoFramesAreRead() {
        setDrawnPad()
        // One move event: the finger went 0, 4, 2 and is now at 5. Only the history has 4 and 2.
        draw {
            down(dot(0))
            updatePointerTo(0, dot(5))
            moveWithHistory(relativeHistoricalTimes = listOf(-8, -4), historicalCoordinates = listOf(dot(4), dot(2)), delayMillis = 16)
            up()
        }
        assertEquals("1536", result)
    }

    @Test fun aTapOrOneDotIsNoPattern() {
        setDrawnPad()
        draw { down(dot(4)); up() }
        // Within one dot but past the touch slop, then from between the dots to one dot.
        draw { down(dot(4) - Offset(width * 0.09f, 0f)); moveTo(dot(4) + Offset(width * 0.09f, 0f)); up() }
        draw { down(Offset(width / 3f, height / 3f)); moveTo(dot(4)); up() }
        draw { down(Offset(width / 3f, height / 3f)); up() }
        assertNull(result)
        draw { down(dot(0)); moveTo(dot(1)); up() }
        assertEquals("12", result)
    }

    @Test fun aSecondFingerIsIgnored() {
        setDrawnPad()
        draw {
            down(0, dot(0))
            moveTo(0, dot(1))
            down(1, dot(6))
            moveTo(1, dot(7))
            moveTo(0, dot(2))
            up(0)
            moveTo(1, dot(8))
            up(1)
        }
        assertEquals("123", result)
    }

    @Test fun aScrollingPageDoesNotTakeTheGesture() {
        val scroll = ScrollState(0)
        rule.setContent {
            Column(Modifier.height(300.dp).verticalScroll(scroll)) {
                DrawnPad()
                Spacer(Modifier.height(1000.dp))
            }
        }
        // Upwards, the way that scrolls this page; only the top of the pad is visible.
        draw { down(dot(3)); repeat(10) { moveBy(Offset(0f, -height / 30f)) }; moveTo(dot(1)); up() }
        assertEquals("412", result)
        assertEquals(0, scroll.value)
    }

    @Test fun aCancelledGestureClears() {
        setDrawnPad()
        val empty = pixels()
        draw { down(dot(0)); moveTo(dot(1)); moveTo(dot(2)) }
        assertFalse(empty.contentEquals(pixels()), "the drawing is visible")
        draw { cancel() }
        assertNull(result)
        assertContentEquals(empty, pixels())
        draw { down(dot(6)); moveTo(dot(7)); up() }
        assertEquals("78", result)
    }

    @Test fun disablingThePatternPadClears() {
        var enabled by mutableStateOf(true)
        rule.setContent { DrawnPad(enabled) }
        val empty = pixels()
        draw { down(dot(0)); moveTo(dot(1)) }
        rule.runOnIdle { enabled = false }
        assertContentEquals(empty, pixels())
        rule.runOnIdle { enabled = true }
        draw { moveTo(dot(2)); up() }
        assertNull(result)
        assertContentEquals(empty, pixels())
    }

    private fun pixels(): IntArray = rule.onNodeWithTag("pad").captureToImage().toPixelMap().buffer

    @Test fun thePinIsHandedOverAtItsLastDigit() {
        rule.setContent { PinPad(4, { result = String(it) }, pinLabels) }
        type("19")
        rule.onNodeWithTag("pinMarks").assertContentDescriptionEquals("4 में से 2 अंक भरे")
        rule.onNodeWithTag("pinDelete").assertContentDescriptionEquals("आखिरी अंक हटाएँ").performClick()
        type("23")
        assertNull(result)
        type("0")
        rule.waitForIdle()
        assertEquals("1230", result)
        rule.onNodeWithTag("pinMarks").assertContentDescriptionEquals("4 में से 0 अंक भरे")
        rule.onNodeWithTag("pinDelete").assertIsNotEnabled()
    }

    @Test fun disablingThePinPadForgetsWhatWasTyped() {
        var enabled by mutableStateOf(true)
        rule.setContent { PinPad(4, { result = String(it) }, pinLabels, enabled = enabled) }
        type("12")
        rule.runOnIdle { enabled = false }
        rule.onNodeWithTag("pin1").assertIsNotEnabled()
        rule.runOnIdle { enabled = true }
        rule.onNodeWithTag("pinMarks").assertContentDescriptionEquals("4 में से 0 अंक भरे")
    }

    @Test fun whatIsTypedIsNoSavedState() {
        val restoration = StateRestorationTester(rule)
        restoration.setContent { PinPad(4, { result = String(it) }, pinLabels) }
        type("12")
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("pinMarks").assertContentDescriptionEquals("4 में से 0 अंक भरे")
    }

    @Test fun everyKeyIsLargeEnoughToTouch() {
        rule.setContent { SmallPhoneLargeFont { PinPad(12, {}, pinLabels); AccessiblePatternPad({}, patternLabels) } }
        for (tag in ('0'..'9').map { "pin$it" } + "pinDelete" + (0..8).map { "dot$it" }) {
            rule.onNodeWithTag(tag).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        }
    }

    /**
     * Whether some of [text] is not shown: lines past the text's own box, lines left out, or the box
     * cut by what is around it. Not `hasVisualOverflow`: for a text narrower than the room it has, the
     * result read through semantics keeps the room's width for the paragraph and the text's own width
     * for `size`, and calls that an overflow (measured: 218 px of text, 282 px of room, one line).
     */
    private fun cutOff(text: String): Boolean {
        val node = rule.onNodeWithText(text, useUnmergedTree = true).performScrollTo()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val l = layouts.single()
        val lines = 0 until l.lineCount
        val shown = node.fetchSemanticsNode().boundsInRoot
        return l.multiParagraph.didExceedMaxLines || l.getLineEnd(l.lineCount - 1) < text.length ||
            lines.any { l.isLineEllipsized(it) || l.getLineRight(it) - l.getLineLeft(it) > l.size.width + 1 } ||
            l.getLineBottom(l.lineCount - 1) > l.size.height + 1 ||
            shown.width < l.size.width - 1 || shown.height < l.size.height - 1
    }

    @Test fun hindiIsNotCutOffAtTheLargestFont() {
        val long = PatternPadLabels("", patternLabels.dot, patternLabels.dotChosen, "पैटर्न मिटाएँ और फिर से बनाएँ", "पैटर्न पूरा हो गया, आगे बढ़ें")
        var labels by mutableStateOf(patternLabels)
        rule.setContent { SmallPhoneLargeFont { AccessiblePatternPad({}, labels) } }
        for (l in listOf(patternLabels, long)) {
            rule.runOnIdle { labels = l }
            for (text in listOf(l.clear, l.done)) assertFalse(cutOff(text), text)
        }
        // The digits and the numbers of chosen dots.
        rule.onNodeWithTag("dot0").performScrollTo().performClick()
        assertFalse(cutOff("1"))
    }

    @Test fun pinDigitsAreNotCutOffAtTheLargestFont() {
        rule.setContent { SmallPhoneLargeFont { PinPad(4, {}, pinLabels) } }
        for (digit in '0'..'9') assertFalse(cutOff(digit.toString()), "$digit")
    }

    /** The check above does see a text that is cut off: too narrow, too low, or cut by its parent. */
    @Test fun aCutOffTextIsNoticed() {
        rule.setContent {
            SmallPhoneLargeFont {
                val style = MaterialTheme.typography.labelLarge // a button's
                Text("साफ़ करें एक", Modifier.width(40.dp), maxLines = 1, style = style)
                Text("साफ़ करें दो", Modifier.width(40.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = style)
                Text("साफ़ करें तीन", Modifier.height(20.dp), style = style)
                Box(Modifier.size(40.dp).clipToBounds()) { Text("साफ़ करें चार", Modifier.requiredWidth(200.dp), style = style) }
            }
        }
        for (n in listOf("एक", "दो", "तीन", "चार")) assertTrue(cutOff("साफ़ करें $n"), n)
    }
}
