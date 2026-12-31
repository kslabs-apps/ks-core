package com.ks.utility.playbackui.ui

import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ks.utility.playbackui.PlayerFormFactor

// Building blocks of the screen, shared with an app's own buttons in the slots, so every control
// looks and behaves the same.

/** Tells the player screen an app's menu is open, so the controls stay shown meanwhile. */
internal val LocalMenuOpen = staticCompositionLocalOf<(Boolean) -> Unit> { {} }

/** The width of the ring round a focused button. It reaches twice this far beyond the button. */
private val RING: Dp @Composable get() = 4.px

/**
 * The space between lines standing under each other: a focused line's ring needs it all, and a
 * little more to stand clear of the next line. A phone shows no ring.
 */
internal val lineGap: Dp @Composable get() = if (LocalFormFactor.current == PlayerFormFactor.Phone) 4.px else RING * 2.5f

/**
 * Something to press: translucent, or [filled] white. Focused (a TV remote, the Tab key) it turns
 * white with dark content inside a ring of the app's accent, as the mockups draw it.
 */
@Composable
internal fun Pressable(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    corner: Dp = 100.dp,
    background: Color = Overlay.button,
    filled: Boolean = false,
    label: String? = null,
    arrangement: Arrangement.Horizontal = Arrangement.Center,
    content: @Composable RowScope.() -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    var focused by remember { mutableStateOf(false) }
    // A phone is touched: nothing there needs to show where the focus is.
    val ringed = focused && LocalFormFactor.current != PlayerFormFactor.Phone
    val accent = MaterialTheme.colorScheme.primary
    val ring = RING
    val shape = RoundedCornerShape(corner)
    val white = ringed || filled
    Row(
        modifier
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .drawBehind {
                if (!ringed) return@drawBehind
                // The ring stands clear of the button by its own width.
                val w = ring.toPx()
                val out = w * 1.5f
                val radius = minOf(corner.toPx(), size.height / 2) + out
                drawRoundRect(accent, Offset(-out, -out), Size(size.width + out * 2, size.height + out * 2), CornerRadius(radius), Stroke(w))
            }
            .clip(shape)
            .background(if (white) Color.White else background)
            .clickable(interactions, indication = null, role = Role.Button, onClick = onClick)
            .then(if (label == null) Modifier else Modifier.semantics { contentDescription = label }),
        horizontalArrangement = arrangement,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides if (white) Overlay.onFocus else Color.White) { content() }
    }
}

/** A round button with an icon, and [inside] it a few characters (the seconds of a seek). */
@Composable
internal fun RoundButton(
    icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    size: Dp, iconSize: Dp, background: Color = Overlay.button, filled: Boolean = false, inside: String? = null,
) {
    Pressable(onClick, modifier.size(size), background = background, filled = filled) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(iconSize))
            if (inside != null) Text(inside, fontSize = (iconSize.value * 0.28f).sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** A pill with words, and an icon before them if given. */
@Composable
internal fun Pill(
    text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, label: String? = null,
    height: Dp, fontSize: androidx.compose.ui.unit.TextUnit, corner: Dp = 100.dp, background: Color = Overlay.button,
    weight: FontWeight = FontWeight.SemiBold, padding: Dp = 24.px,
    iconSize: Dp = 24.px,
    /** A count in a small pill after the words. */
    badge: String? = null,
    /** Faded: there is nothing to choose between, though it can still be opened. */
    dimmed: Boolean = false,
) {
    Pressable(onClick, modifier.defaultMinSize(minWidth = height, minHeight = height), corner, background, label = label) {
        Row(Modifier.alpha(if (dimmed) 0.55f else 1f).padding(horizontal = padding), horizontalArrangement = Arrangement.spacedBy(if (iconSize < 20.dp) 6.dp else 10.px), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) Icon(icon, null, Modifier.size(iconSize))
            Text(text, Modifier.weight(1f, fill = false), fontSize = fontSize, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
            badge?.let {
                Text(
                    it, Modifier.clip(RoundedCornerShape(10.px)).background(LocalContentColor.current.copy(alpha = 0.16f)).padding(horizontal = 7.px, vertical = 2.px),
                    fontSize = fontSize * 0.8f, maxLines = 1,
                )
            }
        }
    }
}

/** True while rendering inside the desktop More dropdown so [PlayerControlButton] renders as a labeled menu row. */
internal val LocalInMoreMenu = androidx.compose.runtime.compositionLocalOf { false }

/** A button of the control bar for an app's own use, which looks and behaves like the screen's. */
@Composable
public fun PlayerControlButton(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    if (LocalInMoreMenu.current) {
        androidx.compose.material3.DropdownMenuItem(
            text = { Text(label, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(icon, null, Modifier.size(18.dp), tint = Overlay.soft) },
            onClick = onClick,
            modifier = modifier,
        )
        return
    }
    val form = LocalFormFactor.current
    RoundButton(
        icon, label, onClick, modifier,
        size = when (form) { PlayerFormFactor.Tv -> 56.px; PlayerFormFactor.Phone -> 48.dp; PlayerFormFactor.Desktop -> 40.dp },
        iconSize = if (form == PlayerFormFactor.Tv) 26.px else 22.dp,
        background = Color.Transparent,
    )
}

/** A button for an app's own use that opens a menu of [PlayerMenuChoice]s. */
@Composable
public fun PlayerControlMenu(icon: ImageVector, label: String, items: @Composable (close: () -> Unit) -> Unit) {
    val onMenu = LocalMenuOpen.current
    var open by remember { mutableStateOf(false) }
    fun set(value: Boolean) { open = value; onMenu(value) }
    Box {
        PlayerControlButton(icon, label, { set(true) })
        DropdownMenu(expanded = open, onDismissRequest = { set(false) }) {
            Text(
                label, Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            items { set(false) }
        }
    }
}

/** One choice in an app's menu, ticked when [selected]. */
@Composable
public fun PlayerMenuChoice(text: String, selected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal) },
        leadingIcon = { Text(if (selected) "✓" else "", modifier = Modifier.padding(end = 4.dp)) },
        onClick = onClick,
    )
}

/** On desktop, the sliders never take keyboard focus: the arrow keys always seek and change the volume. */
@Composable
internal fun Modifier.desktopNoFocus(): Modifier =
    if (LocalFormFactor.current == PlayerFormFactor.Desktop) focusProperties { canFocus = false } else this
