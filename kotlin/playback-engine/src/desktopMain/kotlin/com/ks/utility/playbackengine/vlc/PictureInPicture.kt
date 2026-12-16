package com.ks.utility.playbackengine.vlc

/**
 * The system's Picture-in-Picture for a platform video output (macOS's video layer). Its window's
 * play, pause and skip buttons come back as [Command]s.
 */
interface PictureInPicture {
    /** Whether this Mac offers Picture-in-Picture (macOS 12 or later). */
    val supported: Boolean

    /** Whether the video is in its Picture-in-Picture window now; Compose state. */
    val active: Boolean

    /** Starts or stops it; nothing happens while no video is showing. */
    fun toggle()

    /** The player's state for the window's controls. */
    fun playback(positionMs: Long, durationMs: Long, playing: Boolean, speed: Float)

    /** Receives the window's buttons. */
    var onCommand: ((Command) -> Unit)?

    sealed interface Command {
        data object Play : Command
        data object Pause : Command
        data class SkipBy(val seconds: Double) : Command
    }
}
