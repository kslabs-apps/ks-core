package com.ks.utility.playbackui.sample.gate

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import com.ks.utility.playbackengine.android.ExoPlayerEngine
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackui.EpisodeSettings
import com.ks.utility.playbackui.ProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The Picture-in-Picture step of the device gate: `am start -n .../.gate.GateActivity -e base http://127.0.0.1:PORT`
 * (the screen on and unlocked). It plays, goes to Picture-in-Picture and checks that the progress
 * is still kept every ten seconds and the video goes on.
 */
class GateActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var inPip = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val base = intent.getStringExtra("base") ?: run { finish(); return }
        scope.launch {
            val gate = Gate(applicationContext, base, scope)
            val ticks = mutableListOf<Pair<Long, Long>>()
            val engine = ExoPlayerEngine(this@GateActivity)
            val holder = gate.holderFor(engine, EpisodeSettings(), null, null, ProgressListener { _, at, _ -> ticks += SystemClock.elapsedRealtime() to at })
            holder.open(gate.media("sdr-faststart.mp4"), 0, 0)
            gate.check("playing", gate.until(30_000) { engine.state.value.status == PlaybackStatus.Playing }, "never played: ${engine.state.value.status}")
            delay(3_000)
            val entered = runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) }.getOrDefault(false)
            gate.check("enters Picture-in-Picture", entered && gate.until(5_000) { inPip }, "entered=$entered inPip=$inPip")
            val from = SystemClock.elapsedRealtime()
            val posFrom = engine.state.value.positionMs
            val ticksFrom = ticks.size
            delay(32_000)
            val got = ticks.drop(ticksFrom).filter { it.first >= from }
            gate.check("still in Picture-in-Picture", inPip, "left it")
            gate.check("progress kept in Picture-in-Picture", got.size >= 2, "${got.size} reports in 32 s")
            gate.check("reports are ten seconds apart", got.zipWithNext().all { (a, b) -> b.first - a.first in 8_000..12_000 }, "gaps ${got.zipWithNext().map { (a, b) -> b.first - a.first }}")
            val moved = engine.state.value.positionMs - posFrom
            gate.check("playback went on", moved in 29_000..35_000, "moved $moved ms in 32 s")
            engine.stop()
            engine.release()
            gate.result("pip")
            finish()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        inPip = isInPictureInPictureMode
        Log.i(TAG, "GATE INFO pip=$isInPictureInPictureMode")
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
