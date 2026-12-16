package com.ks.utility.playbackui

import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackui.testkit.FakeEngine
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The counting harness of AST-042: the same states, the same minute of fake time, before and
 * after. It counts what costs a device its sleep, the timers the holder arms (every `delay` is
 * one wake-up) and the tasks it is given to run, with no device and no real time. The numbers
 * are printed, and written to the file named by the environment variable `KS_WAKEUPS_REPORT` when it
 * is set (specs/playback-contract.md, "Wake-ups").
 */
@OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)
class WakeupHarnessTest {
    /** A test dispatcher that counts the timers set on it and the tasks sent to it. */
    private class Counting(private val inner: TestDispatcher) : CoroutineDispatcher(), Delay {
        var timers = 0
        var tasks = 0
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks++; inner.dispatch(context, block) }
        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            timers++
            (inner as Delay).scheduleResumeAfterDelay(timeMillis, continuation)
        }
        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
            timers++
            return (inner as Delay).invokeOnTimeout(timeMillis, block, context)
        }
    }

    private class Show(val engine: FakeEngine) : EpisodeNavigator {
        private val items = (1..3).map { EpisodeItem("e$it", "Episode $it") }
        override val episodes = MutableStateFlow<EpisodeList?>(EpisodeList(items, 0))
        override fun play(id: String) {
            val i = items.indexOfFirst { it.id == id }
            if (i < 0) return
            episodes.value = EpisodeList(items, i)
            engine.state.value = PlaybackState(PlaybackStatus.Playing, MediaRef("file:///$id.mkv", id), 0, LENGTH)
        }
    }

    private class Rig(val scope: TestScope, episodes: Boolean, autoNext: Boolean, progress: Boolean) {
        val counting = Counting(StandardTestDispatcher(scope.testScheduler))
        val engine = FakeEngine()
        val show = if (episodes) Show(engine) else null
        val holder = PlayerStateHolder(
            engine, scope.backgroundScope + counting, show, { flowOf(listOf(PlaybackMark(MarkKind.Credits, 540_000, LENGTH))) },
            { EpisodeSettings(playNextAutomatically = autoNext) }, null, { ResumePolicy.Ask },
            if (progress) ProgressListener { _, _, _ -> } else null, null, null, { scope.testScheduler.currentTime },
        )
        fun state(status: PlaybackStatus, position: Long, duration: Long = LENGTH) {
            engine.state.value = PlaybackState(status, MediaRef("file:///e1.mkv", "e1"), position, duration)
            scope.runCurrent()
        }
    }

    private class Scenario(val name: String, val windowMs: Long, val setup: Rig.() -> Unit, val episodes: Boolean = false, val autoNext: Boolean = true, val progress: Boolean = false)

    private val scenarios = listOf(
        Scenario("idle: nothing opened", 60_000, {}),
        Scenario("paused at 5:00, no episodes", 60_000, { state(PlaybackStatus.Paused, 300_000) }),
        Scenario("error: could not open", 60_000, { state(PlaybackStatus.Error, 0, 0) }),
        Scenario("ended, last item", 60_000, { state(PlaybackStatus.Ended, LENGTH) }),
        Scenario("ended, next card waits (auto-next off)", 60_000, { state(PlaybackStatus.Ended, LENGTH) }, episodes = true, autoNext = false),
        Scenario("paused, countdown card visible", 60_000, { state(PlaybackStatus.Paused, 585_000) }, episodes = true),
        Scenario("playing, engine quiet", 60_000, { state(PlaybackStatus.Playing, 300_000) }),
        Scenario("playing, progress listener", 60_000, { state(PlaybackStatus.Playing, 300_000) }, progress = true),
        Scenario("live stream playing, progress listener", 60_000, { state(PlaybackStatus.Playing, 5_000, 0) }, progress = true),
        Scenario("ended, next episode countdown (10 s window)", 10_000, { state(PlaybackStatus.Ended, LENGTH) }, episodes = true),
    )

    private data class Counts(val timers: Int, val tasks: Int)

    private fun measure(s: Scenario): Counts {
        var result = Counts(-1, -1)
        runTest {
            val rig = Rig(this, s.episodes, s.autoNext, s.progress)
            runCurrent()
            if (s.episodes) rig.show!!.play("e1")
            runCurrent()
            s.setup(rig)
            // Starting up is not counted; the window is a quiet stretch of the state it settled in.
            val t0 = rig.counting.timers
            val d0 = rig.counting.tasks
            advanceTimeBy(s.windowMs)
            runCurrent()
            result = Counts(rig.counting.timers - t0, rig.counting.tasks - d0)
        }
        return result
    }

    @Test fun reportTheWakeupsOfEachState() {
        val lines = scenarios.map { s ->
            val c = measure(s)
            "%-48s %6d s  timers armed %4d  tasks run %4d".format(s.name, s.windowMs / 1000, c.timers, c.tasks)
        }
        val text = lines.joinToString("\n")
        println("WAKEUPS\n$text")
        System.getenv("KS_WAKEUPS_REPORT")?.let { File(it).writeText(text + "\n") }
    }

    // issue: KU-058
    @Test fun noStateThatIsIdleOrWaitingArmsATimerOrRunsATask() {
        val idle = scenarios.filter { it.name.startsWith("idle") || it.name.startsWith("paused") || it.name.startsWith("error") || it.name.startsWith("ended, last") || it.name.startsWith("ended, next card") || it.name.startsWith("playing, engine quiet") || it.name.startsWith("live") }
        for (s in idle) assertEquals(Counts(0, 0), measure(s), s.name)
    }

    // issue: KU-058
    @Test fun aProgressListenerCostsOneTimerEveryTenSecondsWhilePlaying() {
        assertEquals(6, measure(scenarios.first { it.name.startsWith("playing, progress") }).timers)
    }

    // issue: KU-058
    @Test fun theEndedCountdownCostsOneTimerForEachSecondShownAfterTheFirst() {
        assertEquals(9, measure(scenarios.first { it.name.startsWith("ended, next episode") }).timers)
    }
}

private const val LENGTH = 600_000L
