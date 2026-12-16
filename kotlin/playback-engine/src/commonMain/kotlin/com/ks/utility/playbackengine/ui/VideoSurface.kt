package com.ks.utility.playbackengine.ui

import androidx.compose.ui.unit.dp
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.ks.utility.playbackengine.player.PlayerEngine

/**
 * How much of the surface's bottom something else covers, such as a screen's controls: subtitle
 * text is drawn above it. Android only; the desktop engine draws its subtitles into the picture.
 */
val LocalSubtitleBottomInset = compositionLocalOf { 0.dp }

/**
 * Draws the engine's picture. Each platform draws its own engine's frames. With [fill] the
 * picture covers the whole area and its edges are cut off; otherwise it fits inside.
 */
@Composable
expect fun VideoSurface(engine: PlayerEngine, modifier: Modifier = Modifier, fill: Boolean = false)
