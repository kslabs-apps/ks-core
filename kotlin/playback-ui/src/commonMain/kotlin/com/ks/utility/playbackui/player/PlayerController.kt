package com.ks.utility.playbackui.player

import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerEngine
import com.ks.utility.playbackengine.player.SEEK_STEP_MS

/**
 * Turns user actions into engine calls. Holds no state of its own: every decision is made from
 * the engine's current [PlaybackState], so the controller is the same on every platform.
 */
internal class PlayerController(
    private val engine: PlayerEngine,
    /** Milliseconds from any fixed point; only differences are used (holding a seek key). */
    now: () -> Long,
) {

    private val state get() = engine.state.value
    private val hold = SeekHold(now)

    /** One press or repeat of a seek key: further the longer it is held ([SeekHold]). */
    fun seekStep(forward: Boolean) = seekBy(if (forward) hold.step(true) else -hold.step(false))

    fun togglePlay() {
        when (state.status) {
            PlaybackStatus.Playing -> engine.pause()
            PlaybackStatus.Ended -> {
                engine.seekTo(0)
                engine.play()
            }
            PlaybackStatus.Idle, PlaybackStatus.Error -> state.media?.let(engine::open)
            else -> engine.play()
        }
    }

    fun seekBy(deltaMs: Long) = seekTo(state.positionMs + deltaMs)

    /** Kept within the media. Media that allows no seeking still gets the call, which it counts as refused. */
    fun seekTo(positionMs: Long) {
        val s = state
        if (s.durationMs <= 0) return
        engine.seekTo(positionMs.coerceIn(0, s.durationMs))
    }

    /** Changing the volume also unmutes, as on every player people know. */
    fun setVolume(volume: Int) {
        engine.setVolume(volume.coerceIn(0, MAX_VOLUME))
        if (state.muted) engine.setMuted(false)
    }

    fun changeVolume(delta: Int) = setVolume(state.volume + delta)

    companion object {
        const val SEEK_LONG_STEP_MS = 60_000L
        const val VOLUME_STEP = 5
        const val MAX_VOLUME = 100
    }
}

/**
 * Holding a seek key (an arrow on the keyboard, left or right on the remote) moves further the
 * longer it is held: 10 seconds per repeat at first, then 30 seconds, then a minute. A pause
 * longer than [GAP_MS] or a change of direction starts again at 10 seconds.
 */
internal class SeekHold(private val now: () -> Long) {
    private var lastMs = Long.MIN_VALUE
    private var forward = true
    private var repeats = 0

    fun step(forward: Boolean): Long {
        val t = now()
        repeats = if (forward == this.forward && lastMs != Long.MIN_VALUE && t - lastMs <= GAP_MS) repeats + 1 else 0
        this.forward = forward
        lastMs = t
        return when {
            repeats < 6 -> SEEK_STEP_MS
            repeats < 16 -> 30_000L
            else -> 60_000L
        }
    }

    companion object {
        /** Key repeats arrive every 30–100 ms; a gap longer than this is a new press. */
        const val GAP_MS = 400L
    }
}
