package com.ks.utility.playbackui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import com.ks.utility.playbackui.PlayerFormFactor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackengine.player.MAX_SPEED
import com.ks.utility.playbackengine.player.MIN_SPEED
import com.ks.utility.playbackengine.player.playbackSpeeds
import com.ks.utility.playbackui.PlayerConfig
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerUiState
import com.ks.utility.playbackui.chapterDisplayName
import com.ks.utility.playbackui.currentChapterIndex
import com.ks.utility.playbackui.player.formatPlaybackTime
import com.ks.utility.playbackui.player.formatSpeed
import com.ks.utility.playbackui.player.stepSpeed
import com.ks.utility.playbackui.resources.*
import org.jetbrains.compose.resources.stringResource

/** The screen's own lists: one at a time, over the picture; Back closes it. */
internal enum class Menu { Speed, Audio, Subtitles, Episodes, Chapters, Sound }

/** One line of a list: what it says, a quieter note after it, whether it is the one in use. */
internal data class Choice(val name: String, val selected: Boolean, val event: PlayerEvent)

private const val TRACK = "track:"
private const val FILE = "file:"

/** The subtitle tracks as the list takes them: the engine's, then the outside files not loaded yet. */
internal fun listedSubtitles(state: PlayerUiState): List<ListedTrack> =
    state.playback.subtitleTracks.map { t ->
        // A loaded outside file is named as the app names it.
        ListedTrack(TRACK + t.id, state.loadedSubtitles[t.id]?.language ?: t.language)
    } + state.outsideSubtitles.map { ListedTrack(FILE + it.uri, it.language) }

internal fun selectedSubtitle(state: PlayerUiState): String? = state.playback.subtitleTrackId?.let { TRACK + it }

/** The event a line of the subtitle list stands for. */
internal fun subtitleEvent(id: String?): PlayerEvent = when {
    id == null -> PlayerEvent.SelectSubtitleTrack(null)
    id.startsWith(FILE) -> PlayerEvent.SelectOutsideSubtitle(id.removePrefix(FILE))
    else -> PlayerEvent.SelectSubtitleTrack(id.removePrefix(TRACK).toInt())
}

internal fun listedAudio(state: PlayerUiState): List<ListedTrack> = state.playback.audioTracks.map { ListedTrack(it.id.toString(), it.language) }

/** What the audio button says: the chosen track's name. */
@Composable
internal fun audioName(state: PlayerUiState): String? {
    val tracks = state.playback.audioTracks
    val names = audioNames(tracks.map { it.language }, unnamedTrack())
    return names.getOrNull(tracks.indexOfFirst { it.id == state.playback.audioTrackId })
}

/** What the subtitle button says: the chosen track's name, or Off. */
@Composable
internal fun subtitleName(state: PlayerUiState): String {
    val tracks = listedSubtitles(state)
    val names = trackNames(tracks.map { it.language }, unnamedTrack())
    val selected = selectedSubtitle(state)
    return names.getOrNull(tracks.indexOfFirst { it.id == selected }) ?: stringResource(Res.string.player_subtitles_off)
}

/** The list that is open, over a dimmed picture: speeds at the left, the others at the right. */
@Composable
internal fun BoxScope.MenuPanel(
    menu: Menu, state: PlayerUiState, config: PlayerConfig, send: (PlayerEvent) -> Unit,
    equalizer: Boolean, showEqualizer: (Boolean) -> Unit, close: () -> Unit,
) {
    recordRecomposition("menu")
    // A touch or a click beside the list closes it.
    Box(Modifier.fillMaxSize().background(Overlay.dim.copy(alpha = 0.45f)).pointerInput(Unit) { detectTapGestures { close() } })
    if (menu == Menu.Sound) {
        state.sound?.let { SoundPanel(it, equalizer, showEqualizer, send) }
        return
    }
    if (menu == Menu.Audio || menu == Menu.Subtitles) {
        // A phone is low: the list takes nearly all of its height.
        val phone = config.formFactor == PlayerFormFactor.Phone
        val side = Modifier.align(Alignment.CenterEnd)
            .padding(horizontal = if (phone) 8.dp else 40.px, vertical = if (phone) 8.dp else 32.px)
            .width(if (phone) 420.dp else 540.px).fillMaxHeight()
        if (menu == Menu.Audio) {
            AudioPanel(
                listedAudio(state), state.playback.audioTrackId?.toString(), { send(PlayerEvent.SelectAudioTrack(it.toInt())); close() }, side,
                delayMs = if (config.delayControls) state.playback.audioDelayMs else null,
                onDelayChange = if (config.delayControls) ({ send(PlayerEvent.SetAudioDelay(it)) }) else null,
            )
        } else {
            SubtitlePanel(
                listedSubtitles(state), selectedSubtitle(state), { send(subtitleEvent(it)); close() }, config.subtitleLanguages, side,
                add = if (config.addSubtitle) ({ send(PlayerEvent.AddSubtitle); close() }) else null,
                delayMs = if (config.delayControls) state.playback.subtitleDelayMs else null,
                onDelayChange = if (config.delayControls) ({ send(PlayerEvent.SetSubtitleDelay(it)) }) else null,
            )
        }
        return
    }
    val speed = state.playback.speed
    val choices = when (menu) {
        Menu.Speed -> playbackSpeeds.map {
            val normal = if (it == 1f) "  ·  ${stringResource(Res.string.player_speed_normal)}" else ""
            Choice(formatSpeed(it) + normal, selected = kotlin.math.abs(speed - it) < 0.001f, event = PlayerEvent.SetSpeed(it))
        }
        Menu.Audio, Menu.Subtitles, Menu.Sound -> emptyList()
        Menu.Episodes -> state.episodes?.let { list ->
            list.items.mapIndexed { i, item ->
                // A queue's lines name the artist too.
                val name = listOfNotNull(item.title, item.song?.artist).joinToString(" · ")
                Choice("${i + 1}.  $name", selected = i == list.index, event = PlayerEvent.PlayEpisode(item.id))
            }
        }.orEmpty()
        Menu.Chapters -> {
            val sorted = state.playback.chapters.sortedBy { it.startMs }
            val current = currentChapterIndex(sorted, state.playback.positionMs)
            val pattern = stringResource(Res.string.player_chapter_number, "%n%")
            sorted.mapIndexed { i, ch ->
                val name = chapterDisplayName(ch, i) { pattern.replace("%n%", it.toString()) }
                Choice("$name  ·  ${formatPlaybackTime(ch.startMs)}", selected = i == current, event = PlayerEvent.SeekTo(ch.startMs))
            }
        }
    }
    val title = stringResource(
        when (menu) {
            Menu.Speed -> Res.string.player_speed
            Menu.Audio -> Res.string.player_audio
            Menu.Subtitles -> Res.string.player_subtitles
            Menu.Episodes -> if (state.song != null) Res.string.player_queue else Res.string.player_episodes
            Menu.Chapters -> Res.string.player_chapters
            Menu.Sound -> Res.string.player_sound
        },
    )
    val start = choices.indexOfFirst { it.selected }.coerceAtLeast(0)
    val focus = remember(menu) { FocusRequester() }
    val list = rememberLazyListState((start - 3).coerceAtLeast(0))
    // The lines are laid out a frame after the list appears: ask until one can take the focus.
    LaunchedEffect(menu) {
        for (attempt in 1..5) {
            withFrameNanos { }
            if (runCatching { focus.requestFocus() }.isSuccess) break
        }
    }
    Column(
        Modifier.align(if (menu == Menu.Speed) Alignment.CenterStart else Alignment.CenterEnd)
            .padding(48.px)
            // A phone's lists are as wide as its audio and subtitle lists.
            .width(if (menu == Menu.Speed) 300.px else if (config.formFactor == PlayerFormFactor.Phone) 420.dp else 440.px)
            .fillMaxHeight()
            .clip(RoundedCornerShape(16.px))
            .background(Overlay.panel.copy(alpha = 1f))
            // Touches on the panel stay on it.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(20.px),
        verticalArrangement = Arrangement.spacedBy(lineGap),
    ) {
        Text(title, Modifier.padding(start = 20.px, top = 4.px, bottom = 12.px), color = Color.White, fontSize = 24.text, fontWeight = FontWeight.Bold)
        if (menu == Menu.Speed) {
            // Fine control first: any speed from 0.25× to 4× in steps of 0.05; the list stays open.
            Row(Modifier.padding(horizontal = 12.px), verticalAlignment = Alignment.CenterVertically) {
                Pill("−", { if (speed > MIN_SPEED) send(PlayerEvent.SetSpeed(stepSpeed(speed, faster = false))) }, label = stringResource(Res.string.player_speed_slower), height = 44.px, fontSize = 21.text, padding = 12.px)
                Spacer(Modifier.weight(1f))
                Text(formatSpeed(speed), color = Color.White, fontSize = 21.text, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                Pill("+", { if (speed < MAX_SPEED) send(PlayerEvent.SetSpeed(stepSpeed(speed, faster = true))) }, label = stringResource(Res.string.player_speed_faster), height = 44.px, fontSize = 21.text, padding = 12.px)
            }
            Spacer(Modifier.height(8.px))
        }
        // Room above and below the lines for the focus ring, which the scrolling must never cut.
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(vertical = 8.px), verticalArrangement = Arrangement.spacedBy(lineGap)) {
            itemsIndexed(choices) { i, choice ->
                Row2(choice, if (i == start) Modifier.focusRequester(focus) else Modifier) {
                    send(choice.event)
                    close()
                }
            }
        }
    }
}

@Composable
private fun Row2(choice: Choice, modifier: Modifier, onClick: () -> Unit) {
    Pressable(onClick, modifier.fillMaxWidth().height(56.px), corner = 10.px, background = if (choice.selected) Overlay.chosen else Color.Transparent, arrangement = Arrangement.Start) {
        val colour = LocalContentColor.current
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.px), verticalAlignment = Alignment.CenterVertically) {
            // A long line ends in an ellipsis, and keeps room for the tick.
            Text(choice.name, Modifier.weight(1f), color = colour, fontSize = 21.text, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (choice.selected) Text("✓", Modifier.padding(start = 12.px), color = colour, fontSize = 21.text)
        }
    }
}
