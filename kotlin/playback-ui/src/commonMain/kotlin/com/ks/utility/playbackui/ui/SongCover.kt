package com.ks.utility.playbackui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackui.EpisodeItem
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerUiState
import com.ks.utility.playbackui.SongDetails

/** The song playing now; null while what plays is not one. */
internal val PlayerUiState.song: SongDetails? get() = episodes?.current?.song

/** A song with no picture to show: its cover takes the picture's place. */
internal fun showsCover(state: PlayerUiState): Boolean =
    state.song != null && !state.playback.hasVideo && state.playback.error == null && state.playback.status != PlaybackStatus.Error

/**
 * The cover ([artwork], or a note where the app has none), the song's name, artist and album,
 * placed clear of the controls: side by side, or one above another on a phone held upright.
 */
@Composable
internal fun SongCover(
    item: EpisodeItem, form: PlayerFormFactor, upright: Boolean,
    artwork: (@Composable (episode: EpisodeItem, modifier: Modifier) -> Unit)?,
) {
    val phone = form == PlayerFormFactor.Phone
    val side = when {
        form == PlayerFormFactor.Tv -> 260.px
        form == PlayerFormFactor.Desktop -> 280.dp
        upright -> 240.dp
        else -> 128.dp
    }
    val picture: @Composable () -> Unit = {
        Box(Modifier.size(side).clip(RoundedCornerShape(12.dp)).background(Color(0xFF1B222C)), contentAlignment = Alignment.Center) {
            Icon(PlayerIcons.Audio, null, Modifier.size(side / 3), tint = MaterialTheme.colorScheme.primary)
            artwork?.invoke(item, Modifier.fillMaxSize())
        }
    }
    val names: @Composable (Modifier, TextAlign) -> Unit = { modifier, align ->
        Column(
            modifier, verticalArrangement = Arrangement.spacedBy(if (phone) 4.dp else 10.px),
            horizontalAlignment = if (align == TextAlign.Center) Alignment.CenterHorizontally else Alignment.Start,
        ) {
            Text(
                item.title, color = Color.White, fontSize = if (phone) 20.text else 34.text, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = align,
            )
            item.song?.artist?.let { Text(it, color = Overlay.soft, fontSize = if (phone) 16.text else 24.text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            item.song?.album?.let { Text(it, color = Overlay.softer, fontSize = if (phone) 14.text else 20.text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
    // The room the title row above and the controls below leave.
    val room = when {
        form == PlayerFormFactor.Tv -> Modifier.padding(top = 90.px, bottom = 230.px)
        form == PlayerFormFactor.Desktop -> Modifier.padding(top = 44.dp, bottom = 150.dp)
        upright -> Modifier.padding(top = 110.dp, bottom = UPRIGHT_CONTROLS_HEIGHT)
        else -> Modifier.padding(top = 56.dp, bottom = 144.dp)
    }
    // Its own background: nothing of the video before shows behind it.
    Box(Modifier.fillMaxSize().background(Color(0xFF0B0E13)).windowInsetsPadding(WindowInsets.safeDrawing).then(room), contentAlignment = Alignment.Center) {
        if (upright) {
            Column(Modifier.padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
                picture()
                names(Modifier, TextAlign.Center)
            }
        } else {
            Row(Modifier.padding(horizontal = 32.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (phone) 20.dp else 40.px)) {
                picture()
                names(Modifier.widthIn(max = if (phone) 420.dp else 560.px), TextAlign.Start)
            }
        }
    }
}
