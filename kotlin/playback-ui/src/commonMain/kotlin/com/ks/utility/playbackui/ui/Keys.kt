package com.ks.utility.playbackui.ui

import androidx.compose.ui.input.key.Key
import com.ks.utility.playbackui.player.PlayerAction

/**
 * The one key map, shared by the desktop keyboard and the TV remote, so the same key does the
 * same thing everywhere. The app gets the keys not mapped here ([com.ks.utility.playbackui.PlayerSlots.onKey]).
 *
 * On TV, while the controls bar is shown, the arrows and the centre button move focus and press
 * the focused control instead, so they are not mapped then ([tvControlsShown]).
 */
internal fun actionForKey(key: Key, shift: Boolean = false, tvControlsShown: Boolean = false, metaOrCtrl: Boolean = false): PlayerAction? {
    when (key) {
        Key.MediaPlayPause -> return PlayerAction.TogglePlay
        // A headset or the system may send Play while playing; it must not pause.
        Key.MediaPlay -> return PlayerAction.Play
        Key.MediaPause -> return PlayerAction.Pause
        Key.MediaFastForward -> return PlayerAction.SeekForward
        Key.MediaRewind -> return PlayerAction.SeekBack
        Key.Escape, Key.Back -> return PlayerAction.Back
        Key.MediaNext -> return PlayerAction.NextItem
        Key.MediaPrevious -> return PlayerAction.PreviousItem
    }
    if (metaOrCtrl && key == Key.I) return PlayerAction.ToggleInspector
    if (tvControlsShown) return null
    return when (key) {
        Key.Spacebar, Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> PlayerAction.TogglePlay
        Key.DirectionLeft -> if (shift) PlayerAction.SeekBackLong else PlayerAction.SeekBack
        Key.DirectionRight -> if (shift) PlayerAction.SeekForwardLong else PlayerAction.SeekForward
        Key.DirectionUp -> PlayerAction.VolumeUp
        Key.DirectionDown -> PlayerAction.VolumeDown
        Key.F -> PlayerAction.ToggleFullScreen
        Key.M -> PlayerAction.ToggleMute
        Key.LeftBracket -> PlayerAction.Slower
        Key.RightBracket -> PlayerAction.Faster
        Key.N -> PlayerAction.NextItem
        Key.P -> PlayerAction.PreviousItem
        Key.PageDown -> PlayerAction.NextChapter
        Key.PageUp -> PlayerAction.PreviousChapter
        Key.S -> PlayerAction.Skip
        Key.C -> PlayerAction.Subtitles
        Key.G -> PlayerAction.SubtitleEarlier
        Key.H -> PlayerAction.SubtitleLater
        Key.J -> PlayerAction.AudioEarlier
        Key.K -> PlayerAction.AudioLater
        Key.Comma -> PlayerAction.FrameBack
        Key.Period -> PlayerAction.FrameForward
        Key.L -> PlayerAction.CycleAbRepeat
        Key.T -> PlayerAction.SaveSnapshot
        Key.Slash -> PlayerAction.Help
        else -> null
    }
}
