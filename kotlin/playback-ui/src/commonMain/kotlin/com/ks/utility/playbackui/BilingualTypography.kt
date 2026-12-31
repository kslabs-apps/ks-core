package com.ks.utility.playbackui

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isUnspecified
import androidx.compose.ui.unit.sp

/** Minimum line-height ratio so Devanagari upper/lower matras never clip (`DESIGN.md` §5). */
public const val KS_BILINGUAL_LINE_HEIGHT_RATIO: Float = 1.35f

private val bilingualLineHeightStyle: LineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Proportional,
    trim = LineHeightStyle.Trim.None,
)

/**
 * Ensures [this] style uses at least `fontSize * minLineHeightRatio` line height (when
 * [TextStyle.fontSize] is in `sp`) and `LineHeightStyle(Alignment.Proportional, Trim.None)`
 * so Devanagari upper and lower matras never clip.
 */
public fun TextStyle.withBilingualLineHeight(minLineHeightRatio: Float = KS_BILINGUAL_LINE_HEIGHT_RATIO): TextStyle {
    require(minLineHeightRatio.isFinite() && minLineHeightRatio > 0f) {
        "minLineHeightRatio must be finite and positive, got $minLineHeightRatio"
    }
    val nextLineHeight: TextUnit = when {
        fontSize.isUnspecified || !fontSize.isSp -> lineHeight
        else -> {
            val minSp = fontSize.value * minLineHeightRatio
            when {
                lineHeight.isUnspecified -> minSp.sp
                lineHeight.isSp && lineHeight.value < minSp -> minSp.sp
                lineHeight.isEm && lineHeight.value < minLineHeightRatio -> minSp.sp
                else -> lineHeight
            }
        }
    }
    return copy(lineHeight = nextLineHeight, lineHeightStyle = bilingualLineHeightStyle)
}

/**
 * Transforms every slot of [base] Material 3 [Typography] to enforce
 * `lineHeight >= fontSize * minLineHeightRatio` (default `1.35f`) and
 * `LineHeightStyle(Alignment.Proportional, Trim.None)` so Devanagari matras never clip.
 */
public fun ksBilingualTypography(
    base: Typography = Typography(),
    minLineHeightRatio: Float = KS_BILINGUAL_LINE_HEIGHT_RATIO,
): Typography = Typography(
    displayLarge = base.displayLarge.withBilingualLineHeight(minLineHeightRatio),
    displayMedium = base.displayMedium.withBilingualLineHeight(minLineHeightRatio),
    displaySmall = base.displaySmall.withBilingualLineHeight(minLineHeightRatio),
    headlineLarge = base.headlineLarge.withBilingualLineHeight(minLineHeightRatio),
    headlineMedium = base.headlineMedium.withBilingualLineHeight(minLineHeightRatio),
    headlineSmall = base.headlineSmall.withBilingualLineHeight(minLineHeightRatio),
    titleLarge = base.titleLarge.withBilingualLineHeight(minLineHeightRatio),
    titleMedium = base.titleMedium.withBilingualLineHeight(minLineHeightRatio),
    titleSmall = base.titleSmall.withBilingualLineHeight(minLineHeightRatio),
    bodyLarge = base.bodyLarge.withBilingualLineHeight(minLineHeightRatio),
    bodyMedium = base.bodyMedium.withBilingualLineHeight(minLineHeightRatio),
    bodySmall = base.bodySmall.withBilingualLineHeight(minLineHeightRatio),
    labelLarge = base.labelLarge.withBilingualLineHeight(minLineHeightRatio),
    labelMedium = base.labelMedium.withBilingualLineHeight(minLineHeightRatio),
    labelSmall = base.labelSmall.withBilingualLineHeight(minLineHeightRatio),
)
