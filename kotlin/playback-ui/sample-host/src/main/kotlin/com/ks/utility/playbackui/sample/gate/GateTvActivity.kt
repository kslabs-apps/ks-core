package com.ks.utility.playbackui.sample.gate

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.ks.utility.playbackengine.android.ExoPlayerEngine
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.ui.VideoSurface
import com.ks.utility.playbackui.EpisodeItem
import com.ks.utility.playbackui.EpisodeList
import com.ks.utility.playbackui.EpisodeNavigator
import com.ks.utility.playbackui.EpisodeSettings
import com.ks.utility.playbackui.PlayerConfig
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerSlots
import com.ks.utility.playbackui.PlayerStateHolder
import com.ks.utility.playbackui.ui.PlayerScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * The TV step of the device gate: the player screen over the real engine, the "next episode"
 * countdown, and the host pressing the remote's direction keys (`input keyevent KEYCODE_DPAD_*`) all
 * the while: moving the focus must leave the count alone. `am start -n .../.gate.GateTvActivity -e base http://127.0.0.1:PORT`,
 * after the host has checked that this app has the focus. It logs `GATE READY dpad` when the host may start pressing keys.
 */
class GateTvActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var engine: ExoPlayerEngine? = null
    @Volatile private var keysDelivered = 0

    // Counted where the system hands a key to this window: proof the remote's keys arrived here.
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.keyCode in DPAD) keysDelivered++
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val base = intent.getStringExtra("base") ?: run { finish(); return }
        val gate = Gate(applicationContext, base, scope)
        val engine = ExoPlayerEngine(this).also { engine = it }
        val items = listOf("a", "b").map { EpisodeItem(it, "Item $it", "Season 1", 5_000) }
        val played = mutableListOf<Pair<String, Long>>()
        val navigator = object : EpisodeNavigator {
            override val episodes = MutableStateFlow<EpisodeList?>(EpisodeList(items, 0))
            override fun play(id: String) {
                episodes.value = EpisodeList(items, items.indexOfFirst { it.id == id })
                played += id to SystemClock.elapsedRealtime()
                engine.open(gate.media("short.mp4"))
            }
        }
        val holder = PlayerStateHolder(engine, scope, navigator, null, { EpisodeSettings(playNextAutomatically = true, askStillWatching = false) })
        navigator.play("a")
        var keys = 0
        setContent {
            val state by holder.state.collectAsState()
            PlayerScreen(
                state,
                onEvent = {
                    if (it == PlayerEvent.UserInput) keys++
                    holder.onEvent(it)
                },
                config = PlayerConfig(PlayerFormFactor.Tv, episodeMenu = true),
                slots = PlayerSlots(video = { modifier, fill -> VideoSurface(engine, modifier, fill) }),
            )
        }
        scope.launch {
            val seen = mutableListOf<Pair<Int, Long>>()
            val job = launch { holder.state.collect { s -> s.nextEpisode?.secondsLeft?.let { v -> if (seen.lastOrNull()?.first != v) seen += v to SystemClock.elapsedRealtime() } } }
            Log.i(TAG, "GATE READY dpad")
            gate.check("countdown starts", gate.until(60_000) { seen.isNotEmpty() }, "no countdown after the clip")
            gate.check("next item is played", gate.until(20_000) { played.count { it.first == "b" } > 0 }, "the next item was not played; saw ${seen.map { it.first }}")
            job.cancel()
            val values = seen.map { it.first }
            gate.check("counts down by one with keys pressed", values.zipWithNext().all { (a, b) -> a - b == 1 } && values.firstOrNull() in 9..10 && values.lastOrNull() in 1..2, "saw $values")
            val first = seen.firstOrNull()?.second ?: 0
            val start = played.firstOrNull { it.first == "b" }?.second ?: 0
            gate.check("takes about ten seconds with keys pressed", start - first in 8_500..11_500, "${start - first} ms from the first card to the next item")
            seen.zipWithNext().forEach { (a, b) -> if (b.second - a.second !in 650..1_400) gate.fail("interval ${a.first} to ${b.first}", "${b.second - a.second} ms") }
            gate.check("the window received the keys", keysDelivered >= 5, "only $keysDelivered direction keys reached the window: the host's keys did not arrive (focus?)")
            Log.i(TAG, "GATE INFO direction keys delivered: $keysDelivered; user inputs the screen counted: $keys")
            delay(500)
            gate.result("tvcountdown")
            finish()
        }
    }

    private companion object {
        val DPAD = setOf(
            android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
        )
    }

    override fun onDestroy() {
        scope.cancel()
        engine?.release()
        engine = null
        super.onDestroy()
    }
}
