@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.ks.utility.playbackui.ui

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackui.EpisodeItem
import com.ks.utility.playbackui.MarkKind
import com.ks.utility.playbackui.NextEpisodeCard
import com.ks.utility.playbackui.PlaybackMark
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.ResumePrompt
import com.ks.utility.playbackui.player.formatPlaybackTime
import com.ks.utility.playbackui.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

// What the screen offers over the picture: resume or start over, skip, the next episode,
// "Are you still watching?", errors and notices.

/** A thin bar filled to [part]. */
@Composable
private fun Progress(part: Float, modifier: Modifier, height: Int, colour: Color) {
    Box(modifier.height(height.px).clip(RoundedCornerShape(height.px)).background(Overlay.track)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(part.coerceIn(0f, 1f)).background(colour))
    }
}

/** A question over a dimmed picture, which takes every touch. */
@Composable
private fun Question(alpha: Float, content: @Composable () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(Overlay.dim.copy(alpha = alpha)).pointerInput(Unit) { detectTapGestures { } },
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
internal fun ResumeQuestion(prompt: ResumePrompt, title: String, detail: String?, send: (PlayerEvent) -> Unit, focus: FocusRequester) {
    val form = LocalFormFactor.current
    Question(0.72f) {
        Column(
            // Wide enough for the buttons side by side with a large system font.
            Modifier.widthIn(max = 1000.px).padding(horizontal = 24.px),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(28.px),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.px)) {
                detail?.let { Text(it, color = Overlay.softer, fontSize = 20.text) }
                Text(title.breakableName(), color = Color.White, fontSize = 40.text, lineHeight = 50.text, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (prompt.durationMs > 0) {
                Column(Modifier.widthIn(min = 420.px), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.px)) {
                    Progress(prompt.positionMs.toFloat() / prompt.durationMs, Modifier.fillMaxWidth(), 6, MaterialTheme.colorScheme.primary)
                    Text(
                        stringResource(Res.string.player_stopped_at, formatPlaybackTime(prompt.positionMs), formatPlaybackTime(prompt.durationMs)),
                        color = Overlay.softer, fontSize = 18.text, maxLines = 1, softWrap = false,
                    )
                }
            }
            // TV: the hint names what OK does on the button that has the focus.
            var startOverFocused by remember { mutableStateOf(false) }
            // A phone held upright has no room for both side by side: they go under each other.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(20.px, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(12.px)) {
                Pill(
                    stringResource(Res.string.player_resume_from, formatPlaybackTime(prompt.positionMs)), { send(PlayerEvent.Resume) },
                    Modifier.focusRequester(focus), icon = PlayerIcons.Play, height = 72.px, fontSize = 24.text, padding = 32.px,
                )
                Pill(
                    stringResource(Res.string.player_start_over), { send(PlayerEvent.StartOver) },
                    Modifier.onFocusChanged { startOverFocused = it.hasFocus },
                    icon = PlayerIcons.Back10, height = 72.px, fontSize = 24.text, padding = 32.px,
                )
            }
            if (form == PlayerFormFactor.Tv) {
                val hint = if (startOverFocused) Res.string.player_resume_hint_start_over else Res.string.player_resume_hint
                Text(stringResource(hint), color = Overlay.faint, fontSize = 16.text)
            }
        }
    }
}

@Composable
internal fun StillWatching(episode: EpisodeItem?, send: (PlayerEvent) -> Unit, focus: FocusRequester) {
    Question(0.85f) {
        Column(
            Modifier.widthIn(max = 700.px).padding(horizontal = 24.px),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(26.px),
        ) {
            Text(stringResource(Res.string.player_still_watching), color = Color.White, fontSize = 44.text, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            episode?.let { Text(stringResource(Res.string.player_paused_at, it.title), color = Overlay.softer, fontSize = 22.text, textAlign = TextAlign.Center) }
            Row(horizontalArrangement = Arrangement.spacedBy(20.px)) {
                Pill(stringResource(Res.string.player_keep_watching), { send(PlayerEvent.ContinueWatching) }, Modifier.focusRequester(focus), height = 68.px, fontSize = 22.text, padding = 32.px)
                Pill(stringResource(Res.string.player_back_to_list), { send(PlayerEvent.Close) }, height = 68.px, fontSize = 22.text, padding = 32.px)
            }
        }
    }
}

/** Skip intro or recap: a white button, and under it how far the stretch has played. */
@Composable
internal fun SkipButton(mark: PlaybackMark, clock: PlaybackClock, send: (PlayerEvent) -> Unit, focus: FocusRequester, modifier: Modifier) {
    recordRecomposition("skipButton")
    Column(modifier, horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(10.px)) {
        Pressable({ send(PlayerEvent.Skip) }, Modifier.height(64.px).focusRequester(focus), corner = 12.px, filled = true) {
            Row(Modifier.padding(horizontal = 28.px), horizontalArrangement = Arrangement.spacedBy(12.px), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(if (mark.kind == MarkKind.Recap) Res.string.player_skip_recap else Res.string.player_skip_intro),
                    fontSize = 24.text, fontWeight = FontWeight.SemiBold,
                )
                Icon(PlayerIcons.Next, null, Modifier.size(26.px), tint = LocalContentColor.current)
            }
        }
        SkipProgress(mark, clock)
    }
}

@Composable
private fun SkipProgress(mark: PlaybackMark, clock: PlaybackClock) {
    recordRecomposition("skipProgress")
    Progress((clock.positionMs - mark.startMs).toFloat() / (mark.endMs - mark.startMs).coerceAtLeast(1), Modifier.width(180.px), 4, Color.White)
}

@Composable
internal fun NextCard(
    card: NextEpisodeCard, artwork: (@Composable (EpisodeItem, Modifier) -> Unit)?,
    send: (PlayerEvent) -> Unit, focus: FocusRequester, modifier: Modifier,
) {
    Column(
        modifier.width(520.px).clip(RoundedCornerShape(16.px)).background(Color(0xF51E242D)).pointerInput(Unit) { detectTapGestures { } }.padding(28.px),
        verticalArrangement = Arrangement.spacedBy(18.px),
    ) {
        val seconds = card.secondsLeft
        Text(
            if (seconds == null) stringResource(Res.string.player_next) else stringResource(Res.string.player_next_up, seconds.toString()),
            color = Overlay.softer, fontSize = 18.text,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(18.px), verticalAlignment = Alignment.CenterVertically) {
            artwork?.invoke(card.episode, Modifier.size(176.px, 99.px).clip(RoundedCornerShape(8.px)))
            Column(verticalArrangement = Arrangement.spacedBy(6.px)) {
                Text(card.episode.title, color = Color.White, fontSize = 24.text, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val minutes = (card.episode.durationMs / 60_000).toInt()
                val facts = listOfNotNull(
                    if (minutes > 0) pluralStringResource(Res.plurals.player_minutes, minutes, minutes.toString()) else null,
                    if (card.startsAfterIntro) stringResource(Res.string.player_starts_after_intro) else null,
                )
                if (facts.isNotEmpty()) Text(facts.joinToString(" · "), color = Overlay.softer, fontSize = 17.text)
            }
        }
        if (seconds != null) Progress(1f - seconds / 10f, Modifier.fillMaxWidth(), 4, MaterialTheme.colorScheme.primary)
        Row(horizontalArrangement = Arrangement.spacedBy(14.px)) {
            Pill(stringResource(Res.string.player_next_now), { send(PlayerEvent.PlayNextNow) }, Modifier.focusRequester(focus), icon = PlayerIcons.Play, height = 56.px, fontSize = 20.text)
            Pill(stringResource(Res.string.player_watch_credits), { send(PlayerEvent.WatchCredits) }, height = 56.px, fontSize = 20.text)
        }
    }
}

@Composable
internal fun Notice(modifier: Modifier, content: @Composable () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(12.px)).background(Overlay.panel).padding(horizontal = 20.px, vertical = 12.px)) { content() }
}

/** The sentence for each error; a stream that took too long, and a file layout that cannot be played, have their own. */
internal fun errorMessage(error: PlayerError, timedOut: Boolean, unsupportedLayout: Boolean = false): StringResource = when {
    timedOut -> Res.string.error_timed_out
    unsupportedLayout && error == PlayerError.Unsupported -> Res.string.error_unsupported_layout
    else -> when (error) {
        PlayerError.EngineMissing -> Res.string.error_vlc_missing_title
        PlayerError.CannotOpen -> Res.string.error_cannot_open
        PlayerError.Playback -> Res.string.error_playback
        PlayerError.Network -> Res.string.error_network
        PlayerError.Unauthorized -> Res.string.error_unauthorized
        PlayerError.Untrusted -> Res.string.error_untrusted
        PlayerError.Decoder -> Res.string.error_decoder
        PlayerError.Unsupported -> Res.string.error_unsupported
    }
}

/** The one error view: what went wrong, Retry, and a way out. The app sees the error in the state. */
@Composable
internal fun BoxScope.ErrorView(state: PlaybackState, error: PlayerError, send: (PlayerEvent) -> Unit, focus: FocusRequester) {
    Notice(Modifier.align(Alignment.Center).padding(horizontal = 16.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.px)) {
            Text(stringResource(errorMessage(error, state.timedOut, state.unsupportedLayout), state.media?.title.orEmpty()), color = MaterialTheme.colorScheme.error, fontSize = 20.text, textAlign = TextAlign.Center)
            Row(horizontalArrangement = Arrangement.spacedBy(14.px)) {
                // A missing engine does not come back by trying again.
                val retry = error != PlayerError.EngineMissing
                if (retry) Pill(stringResource(Res.string.common_retry), { send(PlayerEvent.Retry) }, Modifier.focusRequester(focus), height = 56.px, fontSize = 20.text)
                Pill(stringResource(Res.string.player_close), { send(PlayerEvent.Close) }, if (retry) Modifier else Modifier.focusRequester(focus), height = 56.px, fontSize = 20.text)
            }
        }
    }
}

/** The computer's keys, shown with the / key. */
@Composable
internal fun KeyboardHelp(modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(Overlay.panel).padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(Res.string.player_keyboard), color = Color.White, fontSize = 14.text, fontWeight = FontWeight.SemiBold)
        listOf(
            "Space" to stringResource(Res.string.player_key_play),
            "← →" to stringResource(Res.string.player_key_seek),
        ).forEach { (key, what) ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(key, Modifier.clip(RoundedCornerShape(5.dp)).background(Color.White.copy(alpha = 0.16f)).padding(horizontal = 6.dp, vertical = 2.dp), color = Color.White, fontSize = 13.text)
                Text(what, color = Overlay.soft, fontSize = 14.text)
            }
        }
        Text(stringResource(Res.string.player_key_episodes), color = Overlay.soft, fontSize = 14.text)
        Text(stringResource(Res.string.player_key_other), color = Overlay.soft, fontSize = 14.text)
        Text(stringResource(Res.string.player_key_timing), color = Overlay.soft, fontSize = 14.text)
        Text(stringResource(Res.string.player_key_chapters), color = Overlay.soft, fontSize = 14.text)
        Text(stringResource(Res.string.player_key_extra), color = Overlay.soft, fontSize = 14.text)
    }
}
