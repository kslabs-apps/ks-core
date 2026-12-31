package com.ks.utility.playbackui

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BilingualTypographyTest {
    private val expectedStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Proportional,
        trim = LineHeightStyle.Trim.None,
    )

    @Test
    fun allMaterialSlotsEnforceMinimumDevanagariLineHeightAndTrimNone() {
        val t = ksBilingualTypography(Typography())
        val slots = listOf(
            "displayLarge" to t.displayLarge,
            "displayMedium" to t.displayMedium,
            "displaySmall" to t.displaySmall,
            "headlineLarge" to t.headlineLarge,
            "headlineMedium" to t.headlineMedium,
            "headlineSmall" to t.headlineSmall,
            "titleLarge" to t.titleLarge,
            "titleMedium" to t.titleMedium,
            "titleSmall" to t.titleSmall,
            "bodyLarge" to t.bodyLarge,
            "bodyMedium" to t.bodyMedium,
            "bodySmall" to t.bodySmall,
            "labelLarge" to t.labelLarge,
            "labelMedium" to t.labelMedium,
            "labelSmall" to t.labelSmall,
        )
        for ((name, style) in slots) {
            assertTrue(style.lineHeight.isSp, "$name lineHeight should be sp")
            val minExpected = style.fontSize.value * KS_BILINGUAL_LINE_HEIGHT_RATIO
            assertTrue(
                style.lineHeight.value + 0.001f >= minExpected,
                "$name lineHeight ${style.lineHeight} < $minExpected",
            )
            assertEquals(expectedStyle, style.lineHeightStyle, "$name lineHeightStyle")
        }
    }

    @Test
    fun preservesGenerousLineHeightAndFixesCompactOrEmOrUnspecifiedValues() {
        val generous = TextStyle(fontSize = 14.sp, lineHeight = 24.sp).withBilingualLineHeight()
        assertEquals(24.sp, generous.lineHeight)
        assertEquals(expectedStyle, generous.lineHeightStyle)

        val compact = TextStyle(fontSize = 14.sp, lineHeight = 16.sp).withBilingualLineHeight()
        assertEquals(14f * 1.35f, compact.lineHeight.value, 0.001f)
        assertEquals(expectedStyle, compact.lineHeightStyle)

        val tightEm = TextStyle(fontSize = 16.sp, lineHeight = 1.15.em).withBilingualLineHeight()
        assertTrue(tightEm.lineHeight.isSp)
        assertEquals(16f * 1.35f, tightEm.lineHeight.value, 0.001f)

        val generousEm = TextStyle(fontSize = 16.sp, lineHeight = 1.5.em).withBilingualLineHeight()
        assertEquals(1.5.em, generousEm.lineHeight)

        val unsetLine = TextStyle(fontSize = 12.sp, lineHeight = TextUnit.Unspecified).withBilingualLineHeight()
        assertEquals(12f * 1.35f, unsetLine.lineHeight.value, 0.001f)

        val unsetFont = TextStyle(fontSize = TextUnit.Unspecified, lineHeight = 18.sp).withBilingualLineHeight()
        assertEquals(18.sp, unsetFont.lineHeight)
        assertEquals(expectedStyle, unsetFont.lineHeightStyle)
    }

    @Test
    fun rejectsInvalidRatio() {
        assertFailsWith<IllegalArgumentException> { ksBilingualTypography(minLineHeightRatio = 0f) }
        assertFailsWith<IllegalArgumentException> { ksBilingualTypography(minLineHeightRatio = -1f) }
        assertFailsWith<IllegalArgumentException> { ksBilingualTypography(minLineHeightRatio = Float.NaN) }
    }
}
