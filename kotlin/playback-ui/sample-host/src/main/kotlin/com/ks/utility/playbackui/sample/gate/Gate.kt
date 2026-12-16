package com.ks.utility.playbackui.sample.gate

import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.ks.utility.playbackengine.android.ExoPlayerEngine
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerEngine
import com.ks.utility.playbackui.EpisodeItem
import com.ks.utility.playbackui.EpisodeList
import com.ks.utility.playbackui.EpisodeNavigator
import com.ks.utility.playbackui.EpisodeSettings
import com.ks.utility.playbackui.MarkKind
import com.ks.utility.playbackui.PlaybackMark
import com.ks.utility.playbackui.PlaybackMarks
import com.ks.utility.playbackui.PlayerStateHolder
import com.ks.utility.playbackui.PlayerUiState
import com.ks.utility.playbackui.ProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import java.io.File

/**
 * The device gate's checks (specs/playback-contract.md, "Device gate before a tag") on the real
 * Media3 engine and the real state holder, run by [GateService] (and [GateActivity] for
 * Picture-in-Picture). Every step logs a `GATE` line under the tag `ks-gate`; the host script reads
 * them. The media is served by the Mac through `adb reverse`, so no test file is kept on the phone.
 */
internal const val TAG = "ks-gate"

internal class Gate(private val context: Context, private val base: String, private val scope: CoroutineScope) {
    val failures = mutableListOf<String>()
    /** Steps that could not be tried here (nothing was proved either way): reported, never counted as a pass. */
    val blockedSteps = mutableListOf<String>()
    private var steps = 0

    fun pass(step: String, why: String = "") { steps++; Log.i(TAG, "GATE PASS $step $why".trim()) }
    fun fail(step: String, why: String) { steps++; failures += "$step: $why"; Log.i(TAG, "GATE FAIL $step $why") }
    fun blocked(step: String, why: String) { blockedSteps += "$step: $why"; Log.i(TAG, "GATE BLOCKED $step $why") }
    fun check(step: String, ok: Boolean, why: String) = if (ok) pass(step) else fail(step, why)
    fun result(phase: String): Boolean {
        val ok = failures.isEmpty() && steps > 0
        Log.i(TAG, "GATE RESULT $phase ${if (ok) "PASS" else "FAIL"} steps=$steps failures=${failures.size} blocked=${blockedSteps.size}")
        failures.forEach { Log.i(TAG, "GATE FAILURE $it") }
        return ok
    }

    fun media(name: String) = MediaRef("$base/$name", name)

    suspend fun until(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (condition()) return true
            delay(20)
        }
        return condition()
    }

    // ---- the phases ----

    /** Wake-ups of the process in each state, from the threads' voluntary context switches. */
    suspend fun idle(windowS: Int) {
        suspend fun measure(state: String, active: Boolean = false) {
            delay(3_000)
            val before = switches()
            delay(windowS * 1_000L)
            val after = switches()
            val deltas = after.mapValues { (tid, v) -> v.second - (before[tid]?.second ?: 0L) to v.first }
            val total = deltas.values.sumOf { it.first }
            val top = deltas.values.sortedByDescending { it.first }.take(5).joinToString(",") { "${it.second}:${it.first}" }
            // The main thread runs the state holder's timer and the engine's loop: its switches are what this change moves.
            val main = deltas[android.os.Process.myPid()]?.first ?: 0L
            val playback = deltas.values.filter { it.second.startsWith("ExoPlayer:Playb") }.sumOf { it.first }
            Log.i(TAG, "WAKE state=$state windowS=$windowS switches=$total main=$main exoPlayback=$playback top=$top")
            wakeMain[state] = main
            wake[state] = total
        }
        measure("control-no-engine")
        val engine = ExoPlayerEngine(context)
        val holder = holderFor(engine, EpisodeSettings(playNextAutomatically = false), null, null)
        measure("idle-no-media")
        engine.open(media("sdr-faststart.mp4"))
        check("opened", until(30_000) { engine.state.value.status == PlaybackStatus.Playing }, "never played: ${engine.state.value.status} ${engine.state.value.error}")
        measure("playing", active = true)
        engine.pause()
        check("paused", until(5_000) { engine.state.value.status == PlaybackStatus.Paused }, "not paused")
        measure("paused")
        engine.open(media("short.mp4"))
        check("ended", until(40_000) { engine.state.value.status == PlaybackStatus.Ended }, "short clip did not end: ${engine.state.value.status}")
        measure("ended")
        engine.stop()
        engine.release()
        holder.hashCode()
        // The gate's own rule: a state with nothing to watch costs well under a quarter of playing.
        val playing = wake["playing"] ?: 0
        for (s in listOf("idle-no-media", "paused", "ended")) {
            val n = wake[s] ?: continue
            check("wakeups $s", n * 4 <= playing, "$s had $n switches in ${windowS}s against $playing playing")
        }
    }
    private val wake = mutableMapOf<String, Long>()
    private val wakeMain = mutableMapOf<String, Long>()

    private fun switches(): Map<Int, Pair<String, Long>> =
        File("/proc/self/task").listFiles().orEmpty().mapNotNull { dir ->
            val tid = dir.name.toIntOrNull() ?: return@mapNotNull null
            runCatching {
                val comm = File(dir, "comm").readText().trim()
                val status = File(dir, "status").readLines()
                val v = status.first { it.startsWith("voluntary_ctxt_switches") }.substringAfter(':').trim().toLong()
                val n = status.first { it.startsWith("nonvoluntary_ctxt_switches") }.substringAfter(':').trim().toLong()
                tid to (comm to v + n)
            }.getOrNull()
        }.toMap()

    /** A phone call pauses, and nothing starts during one. Real calls cannot be placed: the audio mode is set as a call does. */
    suspend fun call() {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val engine = ExoPlayerEngine(context)
        engine.open(media("sdr-faststart.mp4"))
        check("playing before", until(30_000) { engine.state.value.status == PlaybackStatus.Playing }, "never played: ${engine.state.value.status} ${engine.state.value.error}")
        for ((name, mode) in listOf("MODE_RINGTONE" to AudioManager.MODE_RINGTONE, "MODE_IN_COMMUNICATION" to AudioManager.MODE_IN_COMMUNICATION, "MODE_IN_CALL" to AudioManager.MODE_IN_CALL)) {
            if (engine.state.value.status != PlaybackStatus.Playing) { engine.play(); until(5_000) { engine.state.value.status == PlaybackStatus.Playing } }
            val set = runCatching { audio.mode = mode; audio.mode == mode }.getOrDefault(false)
            if (!set) { blocked("$name", "the audio mode could not be set by this app (it stays ${audio.mode})"); audio.mode = AudioManager.MODE_NORMAL; continue }
            val t0 = SystemClock.elapsedRealtime()
            val paused = until(2_000) { engine.state.value.status == PlaybackStatus.Paused }
            check("$name pauses", paused, "still ${engine.state.value.status} 2 s after the mode changed")
            if (paused) Log.i(TAG, "GATE INFO $name paused after ${SystemClock.elapsedRealtime() - t0} ms")
            delay(2_500)
            check("$name stays paused during the call", engine.state.value.status == PlaybackStatus.Paused, "went on by itself: ${engine.state.value.status}")
            // Opening something during the call does not start it.
            engine.open(media("short.mp4"))
            delay(2_500)
            check("$name opens paused", engine.state.value.status != PlaybackStatus.Playing, "playing during the call")
            audio.mode = AudioManager.MODE_NORMAL
            delay(2_500)
            check("$name does not resume by itself", engine.state.value.status != PlaybackStatus.Playing, "went on by itself after the call: ${engine.state.value.status}")
            engine.open(media("sdr-faststart.mp4"))
            check("$name plays again when asked", until(15_000) { engine.state.value.status == PlaybackStatus.Playing }, "did not play: ${engine.state.value.status}")
        }
        audio.mode = AudioManager.MODE_NORMAL
        engine.stop()
        engine.release()
    }

    /** The "next episode" countdown, on the real clock. */
    suspend fun countdown() {
        val engine = ExoPlayerEngine(context)
        // Part 1: a short clip ends, and the countdown runs 10, 9 ... 1, then plays the next item.
        val played = mutableListOf<Pair<String, Long>>()
        val nav = navigator(engine, "short.mp4") { id -> played += id to SystemClock.elapsedRealtime() }
        val holder = holderFor(engine, EpisodeSettings(playNextAutomatically = true, askStillWatching = false), nav, null)
        nav.play("a")
        val seen = mutableListOf<Pair<Int, Long>>()
        val collector = launchCollect(holder) { s -> s.nextEpisode?.secondsLeft?.let { v -> if (seen.lastOrNull()?.first != v) seen += v to SystemClock.elapsedRealtime() } }
        check("countdown starts", until(60_000) { seen.isNotEmpty() }, "no card with a countdown after the clip")
        check("next item is played", until(20_000) { played.count { it.first == "b" } > 0 }, "the next item was not played; saw ${seen.map { it.first }}")
        collector.cancel()
        val values = seen.map { it.first }
        check("counts down by one", values.zipWithNext().all { (a, b) -> a - b == 1 } && values.firstOrNull() in 9..10 && values.lastOrNull() in 1..2, "saw $values")
        val first = seen.firstOrNull()?.second ?: 0
        val start = played.firstOrNull { it.first == "b" }?.second ?: 0
        check("takes about ten seconds", start - first in 8_500..11_500, "${start - first} ms from the first card to the next item")
        seen.zipWithNext().forEach { (a, b) -> if (b.second - a.second !in 650..1_400) fail("interval ${a.first} to ${b.first}", "${b.second - a.second} ms") }
        engine.stop()

        // Part 2: while a video plays through its credits, a pause stops the count and the resume goes on from it.
        val engine2 = ExoPlayerEngine(context)
        val nav2 = navigator(engine2, "sdr-faststart.mp4") { }
        val holder2 = holderFor(engine2, EpisodeSettings(playNextAutomatically = true, askStillWatching = false), nav2, listOf(PlaybackMark(MarkKind.Credits, 3_000, 59_000)))
        nav2.play("a")
        val seen2 = mutableListOf<Pair<Int, Long>>()
        val c2 = launchCollect(holder2) { s -> s.nextEpisode?.secondsLeft?.let { v -> if (seen2.lastOrNull()?.first != v) seen2 += v to SystemClock.elapsedRealtime() } }
        check("credits countdown starts", until(30_000) { seen2.lastOrNull()?.first == 7 }, "no 7 after the credits began: ${seen2.map { it.first }}")
        engine2.pause()
        val pausedAt = SystemClock.elapsedRealtime()
        delay(5_000)
        check("pause stops the count", seen2.lastOrNull()?.first == 7, "the count moved while paused: ${seen2.map { it.first }}")
        engine2.play()
        val resumed = SystemClock.elapsedRealtime()
        check("count goes on after resume", until(4_000) { seen2.lastOrNull()?.first == 6 }, "no 6 after resume: ${seen2.map { it.first }}")
        val sixAt = seen2.lastOrNull { it.first == 6 }?.second ?: 0
        // From the 7 to the 6 is a second of counting however long the pause: the pause is not counted.
        val counted = (sixAt - seen2.first { it.first == 7 }.second) - (resumed - pausedAt)
        check("the paused time is not counted", counted in 400..1_600, "counted $counted ms between 7 and 6 beyond the pause")
        c2.cancel()
        engine2.stop()
        engine.release()
        engine2.release()
    }

    /** Progress is kept every ten seconds with the screen off. The host presses sleep when it sees READY. */
    suspend fun background(windowS: Int) {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val ticks = mutableListOf<Pair<Long, Long>>()
        val engine = ExoPlayerEngine(context)
        val holder = holderFor(engine, EpisodeSettings(), null, null, ProgressListener { _, at, _ -> ticks += SystemClock.elapsedRealtime() to at })
        holder.open(media("sdr-faststart.mp4"), 0, 0)
        check("playing", until(30_000) { engine.state.value.status == PlaybackStatus.Playing }, "never played: ${engine.state.value.status}")
        Log.i(TAG, "GATE READY screen-off")
        val off = until(90_000) { !power.isInteractive }
        check("screen went off", off, "the screen stayed on")
        val from = SystemClock.elapsedRealtime()
        val posFrom = engine.state.value.positionMs
        val ticksFrom = ticks.size
        delay(windowS * 1_000L)
        val got = ticks.drop(ticksFrom).filter { it.first >= from }
        val spacing = got.zipWithNext().map { (a, b) -> b.first - a.first }
        check("progress kept with the screen off", got.size >= windowS / 10 - 1, "${got.size} reports in ${windowS}s")
        check("reports are ten seconds apart", spacing.all { it in 8_000..12_000 }, "gaps $spacing")
        val moved = engine.state.value.positionMs - posFrom
        check("playback went on", moved in (windowS * 1_000L - 3_000)..(windowS * 1_000L + 3_000), "moved $moved ms in ${windowS}s")
        check("still playing", engine.state.value.status == PlaybackStatus.Playing, "${engine.state.value.status}")
        engine.stop()
        engine.release()
    }

    // ---- building blocks ----

    fun holderFor(engine: PlayerEngine, settings: EpisodeSettings, navigator: EpisodeNavigator?, marks: List<PlaybackMark>?, progress: ProgressListener? = null) =
        PlayerStateHolder(engine, scope, navigator, marks?.let { m -> PlaybackMarks { flowOf(m) } }, { settings }, progress = progress)

    fun launchCollect(holder: PlayerStateHolder, block: (PlayerUiState) -> Unit): Job = scope.launch { holder.state.collect { block(it) } }

    private fun navigator(engine: PlayerEngine, clip: String, played: (String) -> Unit): EpisodeNavigator {
        val items = listOf("a", "b").map { EpisodeItem(it, "Item $it", "Season 1", 5_000) }
        return object : EpisodeNavigator {
            override val episodes = MutableStateFlow<EpisodeList?>(EpisodeList(items, 0))
            override fun play(id: String) {
                episodes.value = EpisodeList(items, items.indexOfFirst { it.id == id })
                played(id)
                engine.open(media(clip))
            }
        }
    }
}
