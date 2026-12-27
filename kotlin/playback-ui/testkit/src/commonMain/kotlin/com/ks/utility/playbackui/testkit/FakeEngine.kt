package com.ks.utility.playbackui.testkit

import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerEngine
import kotlinx.coroutines.flow.MutableStateFlow

/** An engine that only records the calls and changes its state to match, for tests. */
public class FakeEngine(initial: PlaybackState = PlaybackState()) : PlayerEngine {
    override val state: MutableStateFlow<PlaybackState> = MutableStateFlow(initial)
    public val calls: MutableList<String> = mutableListOf()

    private fun update(call: String, f: PlaybackState.() -> PlaybackState) {
        calls += call
        state.value = state.value.f()
    }

    override fun open(media: MediaRef, startPositionMs: Long): Unit =
        update("open ${media.uri}") { copy(media = media, status = PlaybackStatus.Playing, positionMs = startPositionMs, error = null, seekable = true, refusedSeeks = 0) }
    override fun play(): Unit = update("play") { copy(status = PlaybackStatus.Playing) }
    override fun pause(): Unit = update("pause") { copy(status = PlaybackStatus.Paused) }
    override fun seekTo(positionMs: Long): Unit = update("seek $positionMs") {
        if (seekable) copy(positionMs = positionMs) else copy(refusedSeeks = refusedSeeks + 1)
    }
    override fun setVolume(volume: Int): Unit = update("volume $volume") { copy(volume = volume) }
    override fun setMuted(muted: Boolean): Unit = update("muted $muted") { copy(muted = muted) }
    override fun setSpeed(speed: Float): Unit = update("speed $speed") { copy(speed = speed) }
    override fun selectAudioTrack(id: Int): Unit = update("audio $id") { copy(audioTrackId = id) }
    override fun selectSubtitleTrack(id: Int?): Unit = update("subtitle $id") { copy(subtitleTrackId = id) }
    override fun addSubtitle(uri: String): Unit = update("addSubtitle $uri") { this }
    override fun setSubtitleDelay(delayMs: Long): Unit = update("subDelay $delayMs") { copy(subtitleDelayMs = delayMs) }
    override fun setAudioDelay(delayMs: Long): Unit = update("audioDelay $delayMs") { copy(audioDelayMs = delayMs) }
    override fun stepFrameForward(): Unit { calls += "frameForward" }
    override fun stepFrameBack(): Unit { calls += "frameBack" }
    override fun takeSnapshot(filePath: String): Boolean { calls += "snapshot $filePath"; return true }
    override fun stop(): Unit = update("stop") { PlaybackState() }
    override fun release(): Unit = update("release") { this }
}
