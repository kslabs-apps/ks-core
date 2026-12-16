package com.ks.utility.playbackui.ui

import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ks.utility.playbackui.PlayerFormFactor

internal val LocalFormFactor = staticCompositionLocalOf { PlayerFormFactor.Desktop }

/*
 * Sizes are written as the approved mockups draw them: a 1280 × 720 TV picture (a TV is 960 × 540
 * dp, so three quarters), an 844 × 390 phone and a 1280 × 800 computer window.
 */
private val PlayerFormFactor.scale: Float get() = if (this == PlayerFormFactor.Tv) 0.75f else 1f

internal val Int.px: Dp @Composable get() = (this * LocalFormFactor.current.scale).dp
internal val Int.text: TextUnit @Composable get() = (this * LocalFormFactor.current.scale).sp

/** The colours the mockups use over the picture, whatever the app's own are. */
internal object Overlay {
    val dim = Color(0xFF080A0E)
    val panel = Color(0xF5161B22)
    val button = Color.White.copy(alpha = 0.12f)
    val track = Color.White.copy(alpha = 0.25f)
    val markOnTrack = Color.White.copy(alpha = 0.45f)
    /** Round a phone's seek bar and thumb, over a bright picture. */
    val edge = Color.Black.copy(alpha = 0.6f)
    /** Text and icons on a white, focused button. */
    val onFocus = Color(0xFF0D1117)
    val soft = Color(0xFFDDE3EA)
    val softer = Color(0xFFC9D1DB)
    val faint = Color(0xFFAAB4C0)

    /** The ground of the chosen line of a list. */
    val chosen = Color.White.copy(alpha = 0.16f)

    /** The app's accent, lightened enough to read as text on a panel, a dark accent more. */
    fun accentText(accent: Color): Color = lerp(accent, Color.White, if (accent.luminance() < 0.18f) 0.75f else 0.35f)
}

/** Margins kept clear: the suite's 48 / 27 dp overscan margins on TV. */
internal fun safeMargins(form: PlayerFormFactor): PaddingValues = when (form) {
    PlayerFormFactor.Tv -> PaddingValues(horizontal = 36.dp, vertical = 27.dp)
    PlayerFormFactor.Phone -> PaddingValues(horizontal = 24.dp, vertical = 12.dp)
    PlayerFormFactor.Desktop -> PaddingValues(24.dp)
}
