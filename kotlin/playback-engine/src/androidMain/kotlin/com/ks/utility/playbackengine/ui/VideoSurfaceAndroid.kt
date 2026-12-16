package com.ks.utility.playbackengine.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackengine.player.paddedBottomRows
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_SURFACE_VIEW
import com.ks.utility.playbackengine.android.ExoPlayerEngine
import com.ks.utility.playbackengine.player.PlayerEngine

@Composable
actual fun VideoSurface(engine: PlayerEngine, modifier: Modifier, fill: Boolean) {
    if (engine !is ExoPlayerEngine) return
    val player = engine.player
    var aspect by remember { mutableFloatStateOf(0f) }
    var height by remember { mutableIntStateOf(0) }
    var cues by remember { mutableStateOf(emptyList<Cue>()) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    height = videoSize.height
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                cues = cueGroup.cues
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    BoxWithConstraints(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        val surface = when {
            aspect <= 0f -> Modifier.fillMaxSize()
            // Fill: the side that is too short is stretched to the edge, the other overflows and is cut.
            fill -> {
                val boxAspect = maxWidth / maxHeight
                if (aspect > boxAspect) Modifier.requiredSize(maxHeight * aspect, maxHeight)
                else Modifier.requiredSize(maxWidth, maxWidth / aspect)
            }
            else -> Modifier.aspectRatio(aspect)
        }
        // How far into the picture the covered bottom reaches; below a fitted picture is a bar.
        val inset = LocalSubtitleBottomInset.current
        val bar = if (aspect > 0f && !fill) ((maxHeight - maxWidth / aspect) / 2).coerceAtLeast(0.dp) else 0.dp
        val lift = (inset - bar).coerceAtLeast(0.dp)
        // Where the picture is in the window: picture-in-picture animates from there.
        Box(surface.onGloballyPositioned { VideoBounds.update(it.boundsInWindow()) }, contentAlignment = Alignment.Center) {
            PlayerSurface(player = player, surfaceType = SURFACE_TYPE_SURFACE_VIEW, modifier = Modifier.matchParentSize())
            val stream = player.videoFormat
            val padded = paddedBottomRows(engine.videoDecoder, stream?.height ?: 0, height, rotated = (stream?.rotationDegrees ?: 0) % 180 != 0)
            if (padded > 0) {
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(padded.toFloat() / height).background(Color.Black))
            }
        }
        // Over a fitted picture; over a filled one against the screen, or they would grow with
        // the zoom and part of them would be cut off.
        // The text stays the size it has over the fitted picture.
        val fitted = if (fill && aspect > 0f) minOf(maxHeight, maxWidth / aspect) else Dp.Unspecified
        Box(if (fill) Modifier.fillMaxSize() else surface, contentAlignment = Alignment.Center) {
            Subtitles(cues, lift = lift, textBase = fitted)
        }
    }
}

/** The video's bounds in the window, for picture-in-picture's source rectangle hint (phone). */
object VideoBounds {
    @Volatile var rect: android.graphics.Rect? = null
        private set

    internal fun update(r: androidx.compose.ui.geometry.Rect) {
        rect = if (r.isEmpty) null else android.graphics.Rect(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
    }
}
