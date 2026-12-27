package com.ks.utility.playbackui.ui

import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerTheme
import com.ks.utility.playbackui.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

// The audio and subtitle lists (the plan's U2a and U2f): used by the player, and by an app on
// its film and episode pages, so a choice looks the same everywhere.

/** A track as a list offers it: [id] is the app's own name for it, [language] a code (`hi`, `eng`). */
@Immutable
public data class ListedTrack(public val id: String, public val language: String? = null)

/**
 * The subtitle list: Off, the viewer's [languages] first (the app's language and English when
 * none are given), then every language A to Z, one with several tracks opening in place; Left and
 * Right jump a letter. [selected] is null for Off. It fills the height it is given; place and
 * size it with [modifier], and close it on Back yourself.
 */
@Composable
public fun PlayerSubtitleList(
    tracks: List<ListedTrack>,
    selected: String?,
    onSelect: (id: String?) -> Unit,
    formFactor: PlayerFormFactor,
    modifier: Modifier = Modifier,
    languages: List<String> = emptyList(),
    theme: PlayerTheme = PlayerTheme(),
) {
    Themed(formFactor, theme) { SubtitlePanel(tracks, selected, onSelect, languages, modifier) }
}

/** The audio list: one line per track, named by its language (an only track "Track 1"). [PlayerSubtitleList]'s look. */
@Composable
public fun PlayerAudioList(
    tracks: List<ListedTrack>,
    selected: String?,
    onSelect: (id: String) -> Unit,
    formFactor: PlayerFormFactor,
    modifier: Modifier = Modifier,
    theme: PlayerTheme = PlayerTheme(),
) {
    Themed(formFactor, theme) { AudioPanel(tracks, selected, onSelect, modifier) }
}

@Composable
private fun Themed(formFactor: PlayerFormFactor, theme: PlayerTheme, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalFormFactor provides formFactor) {
        MaterialTheme(colorScheme = theme.colors, typography = theme.typography, content = content)
    }
}

@Composable
internal fun unnamedTrack(): (Int) -> String {
    val pattern = stringResource(Res.string.player_track, "%n%")
    return { pattern.replace("%n%", it.toString()) }
}

/** The panel both lists share: the heading, a divider with space under it, and the lines. */
@Composable
private fun ListPanel(title: String, count: String?, modifier: Modifier, footer: String?, lines: @Composable ColumnScope.() -> Unit) {
    val focus = LocalFocusManager.current
    Column(
        // Up and down move through the lines on every device (a computer's keyboard included).
        modifier.onPreviewKeyEvent {
            if (it.key != Key.DirectionUp && it.key != Key.DirectionDown) return@onPreviewKeyEvent false
            if (it.type == KeyEventType.KeyDown) focus.moveFocus(if (it.key == Key.DirectionUp) FocusDirection.Up else FocusDirection.Down)
            true
        }.clip(RoundedCornerShape(16.px)).background(Overlay.panel.copy(alpha = 1f))
            // Touches on the panel stay on it.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 22.px, vertical = 22.px),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.px), verticalAlignment = Alignment.Bottom) {
            Text(title, color = Color.White, fontSize = 26.text, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            count?.let { Text(it, color = Overlay.faint, fontSize = 15.text) }
        }
        Box(Modifier.fillMaxWidth().padding(top = 8.px, bottom = 12.px).height(1.dp).background(Color.White.copy(alpha = 0.18f)))
        // Room round the lines for the focus ring, which the scrolling must never cut.
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 8.px, vertical = 8.px),
            verticalArrangement = Arrangement.spacedBy(lineGap), content = lines,
        )
        footer?.let { Text(it, Modifier.padding(horizontal = 20.px, vertical = 6.px), color = Overlay.faint, fontSize = 15.text) }
    }
}

/** One line: its name, a tick at the right when chosen, or how many it holds. */
@Composable
private fun ListLine(name: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, count: String? = null, under: Boolean = false) {
    // The chosen line is marked by a lighter ground, never by a colour of the app's that may read as unavailable.
    Pressable(onClick, modifier.fillMaxWidth().height(if (under) 48.px else 54.px), corner = 10.px, background = if (selected) Overlay.chosen else Color.Transparent, arrangement = Arrangement.Start) {
        val normal = LocalContentColor.current == Color.White
        val colour = LocalContentColor.current
        Row(Modifier.fillMaxWidth().padding(start = if (under) 44.px else 20.px, end = 20.px), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), color = colour, fontSize = if (under) 19.text else 21.text, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            count?.let { Text(it, color = if (normal) Overlay.faint else colour, fontSize = 16.text) }
            if (selected) Text("✓", color = colour, fontSize = 21.text)
        }
    }
}

/** Scrolls the chosen line into sight when the list opens, touched (no focus then) or not. */
@Composable
private fun inSight(): Modifier {
    val request = remember { BringIntoViewRequester() }
    LaunchedEffect(Unit) {
        repeat(2) { withFrameNanos { } }
        request.bringIntoView()
    }
    return Modifier.bringIntoViewRequester(request)
}

/** Asks for the focus once the lines are laid out. */
@Composable
private fun FocusOnce(focus: FocusRequester) {
    LaunchedEffect(Unit) {
        for (attempt in 1..5) {
            withFrameNanos { }
            if (runCatching { focus.requestFocus() }.isSuccess) break
        }
    }
}

/** Formats a timing offset in tenths of a second: "0.0 s", "+0.3 s", "−0.2 s". */
internal fun formatDelaySeconds(delayMs: Long): String {
    val tenths = kotlin.math.round(delayMs / 100.0).toInt()
    val sign = when {
        tenths > 0 -> "+"
        tenths < 0 -> "−"
        else -> ""
    }
    val absT = kotlin.math.abs(tenths)
    return "$sign${absT / 10}.${absT % 10} s"
}

/**
 * Compact timing offset row (±0.1 s and one-press Reset to 0) shown only where the engine supports it.
 * Reset sits to the left of `−` and the readout keeps a fixed width, so `−` and `+` never shift
 * horizontally when Reset appears or when the offset widens from `0.0 s` to `−10.0 s`.
 */
@Composable
internal fun TimingRow(delayMs: Long, onChange: (Long) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.px, vertical = 4.px),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.px),
    ) {
        Text(
            stringResource(Res.string.player_timing),
            Modifier.weight(1f),
            color = Overlay.soft,
            fontSize = 15.text,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
        if (delayMs != 0L) {
            Pill(stringResource(Res.string.player_delay_reset), { onChange(0L) }, height = 36.px, fontSize = 13.text, padding = 10.px)
        }
        Pill("−", { onChange(delayMs - DELAY_STEP_MS) }, label = stringResource(Res.string.player_delay_earlier), height = 36.px, fontSize = 18.text, padding = 10.px)
        Text(
            formatDelaySeconds(delayMs),
            Modifier.width(64.px),
            color = Color.White,
            fontSize = 15.text,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.Center,
        )
        Pill("+", { onChange(delayMs + DELAY_STEP_MS) }, label = stringResource(Res.string.player_delay_later), height = 36.px, fontSize = 18.text, padding = 10.px)
    }
}

@Composable
internal fun AudioPanel(
    tracks: List<ListedTrack>,
    selected: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier,
    delayMs: Long? = null,
    onDelayChange: ((Long) -> Unit)? = null,
) {
    val names = audioNames(tracks.map { it.language }, unnamedTrack())
    val start = tracks.indexOfFirst { it.id == selected }.coerceAtLeast(0)
    val focus = remember { FocusRequester() }
    ListPanel(stringResource(Res.string.player_audio), count = null, modifier, footer = null) {
        if (delayMs != null && onDelayChange != null) TimingRow(delayMs, onDelayChange)
        tracks.forEachIndexed { i, track ->
            ListLine(names[i], track.id == selected, { onSelect(track.id) }, if (i == start) inSight().focusRequester(focus) else Modifier)
        }
    }
    if (tracks.isNotEmpty()) FocusOnce(focus)
}

/** [add], when given, is a last line that asks the app for a subtitle file. */
@Composable
internal fun SubtitlePanel(
    tracks: List<ListedTrack>, selected: String?, onSelect: (String?) -> Unit, languages: List<String>, modifier: Modifier,
    add: (() -> Unit)? = null,
    delayMs: Long? = null,
    onDelayChange: ((Long) -> Unit)? = null,
) {
    val yours = languages.ifEmpty { listOf(Locale.current.language, "en") }
    val unnamed = unnamedTrack()
    val pairs = tracks.map { it.id to it.language }
    // The language of the chosen track starts open, so the choice is in sight.
    var open by remember {
        mutableStateOf(setOfNotNull(spokenLanguage(tracks.firstOrNull { it.id == selected }?.language)))
    }
    val lines = subtitleLines(pairs, yours, open, unnamed)
    val chosen = lines.indexOfFirst { (it is SubtitleLine.One && it.id == selected) || (it == SubtitleLine.Off && selected == null) }.coerceAtLeast(0)
    val focus = remember { mutableMapOf<Int, FocusRequester>() }
    var at by remember { mutableStateOf(chosen) }
    // The line chosen when the list opened.
    val first = remember { chosen }
    val grouped = lines.any { it is SubtitleLine.Heading }
    ListPanel(
        stringResource(Res.string.player_subtitles),
        count = if (tracks.size > 1) pluralStringResource(Res.plurals.player_track_count, tracks.size, tracks.size.toString()) else null,
        modifier.onPreviewKeyEvent {
            if (it.key != Key.DirectionLeft && it.key != Key.DirectionRight) return@onPreviewKeyEvent false
            if (it.type == KeyEventType.KeyDown) {
                letterJump(lines, at, forward = it.key == Key.DirectionRight)?.let { to -> runCatching { focus[to]?.requestFocus() } }
            }
            true
        },
        footer = if (grouped && LocalFormFactor.current == PlayerFormFactor.Tv) stringResource(Res.string.player_list_hint) else null,
    ) {
        if (delayMs != null && onDelayChange != null) TimingRow(delayMs, onDelayChange)
        lines.forEachIndexed { i, line ->
            val sight = if (i == first) inSight() else Modifier
            val here = sight.focusRequester(focus.getOrPut(i) { FocusRequester() }).onFocusChanged { if (it.isFocused || it.hasFocus) at = i }
            when (line) {
                SubtitleLine.Off -> ListLine(stringResource(Res.string.player_subtitles_off), selected == null, { onSelect(null) }, here)
                is SubtitleLine.Heading -> Text(
                    stringResource(if (line.yours) Res.string.player_your_languages else Res.string.player_all_languages).uppercase(),
                    Modifier.padding(start = 20.px, top = 12.px, bottom = 4.px),
                    color = Overlay.accentText(MaterialTheme.colorScheme.primary), fontSize = 13.text, fontWeight = FontWeight.Bold,
                )
                is SubtitleLine.One -> ListLine(line.name, line.id == selected, { onSelect(line.id) }, here, under = line.under)
                is SubtitleLine.Several -> ListLine(
                    line.name, selected = false,
                    onClick = { open = if (line.open) open - line.name else open + line.name }, modifier = here,
                    count = "${line.count} ${if (line.open) "⌄" else "›"}",
                )
            }
        }
        add?.let { ListLine(stringResource(Res.string.player_subtitle_add), selected = false, onClick = it) }
    }
    LaunchedEffect(Unit) {
        for (attempt in 1..5) {
            withFrameNanos { }
            if (runCatching { focus[chosen]?.requestFocus() }.isSuccess) break
        }
    }
}
