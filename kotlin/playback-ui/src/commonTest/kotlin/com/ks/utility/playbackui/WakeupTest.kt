package com.ks.utility.playbackui

import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.Track
import com.ks.utility.playbackui.testkit.FakeEngine
import com.ks.utility.playbackui.ui.msToNextMinute
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val LENGTH = 600_000L
private val credits = PlaybackMark(MarkKind.Credits, 540_000, LENGTH)

/**
 * The screen's state is made when something changes, and a clock runs only for a time that will
 * matter: the next second of the countdown, the next progress report (AST-042). The fake clock is
 * the test scheduler's; [PlayerStateHolder.wakeups] counts the times the holder woke by itself.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WakeupTest {
    private class Show(val engine: FakeEngine, count: Int = 3) : EpisodeNavigator {
        private val items = (1..count).map { EpisodeItem("e$it", "Episode $it") }
        override val episodes = MutableStateFlow<EpisodeList?>(EpisodeList(items, 0))
        override fun play(id: String) {
            val i = items.indexOfFirst { it.id == id }
            if (i < 0) return
            episodes.value = EpisodeList(items, i)
            engine.state.value = PlaybackState(PlaybackStatus.Playing, MediaRef("file:///$id.mkv", id), 0, LENGTH)
        }
    }

    private class Setup(val scope: TestScope, episodes: Boolean, var settings: EpisodeSettings, withProgress: Boolean) {
        val engine = FakeEngine()
        val show = if (episodes) Show(engine) else null
        val reports = mutableListOf<Pair<Long, Long>>()
        val outside = MutableStateFlow<List<ExternalSubtitle>>(emptyList())
        val holder = PlayerStateHolder(
            engine, scope.backgroundScope, show, { flowOf(listOf(credits)) }, { settings }, null, { ResumePolicy.Ask },
            if (withProgress) ProgressListener { _, at, length -> reports += at to length } else null,
            { outside }, null, { scope.testScheduler.currentTime },
        )
        val ui get() = holder.state.value
        val wakeups get() = holder.wakeups
        val refreshes get() = holder.refreshes
        val time get() = scope.testScheduler.currentTime
        fun send(event: PlayerEvent) { holder.onEvent(event); scope.runCurrent() }
        fun at(positionMs: Long, status: PlaybackStatus = PlaybackStatus.Playing, durationMs: Long = LENGTH) {
            engine.state.value = engine.state.value.copy(
                media = engine.state.value.media ?: MediaRef("file:///e1.mkv", "e1"), positionMs = positionMs, status = status, durationMs = durationMs,
            )
            scope.runCurrent()
        }
        fun pass(ms: Long) { scope.advanceTimeBy(ms); scope.runCurrent() }
        fun runCurrent() = scope.runCurrent()
        fun episode() = show!!.episodes.value!!.current.id
    }

    private fun player(
        episodes: Boolean = false, settings: EpisodeSettings = EpisodeSettings(), progress: Boolean = false,
        test: Setup.() -> Unit,
    ) = runTest { Setup(this, episodes, settings, progress).apply { runCurrent(); test() } }

    private fun Setup.quiet(forMs: Long = 120_000) {
        val before = refreshes
        val woke = wakeups
        pass(forMs)
        assertEquals(woke, wakeups, "woke by itself")
        assertEquals(before, refreshes, "the state was made again with nothing changed")
    }

    // issue: KU-058
    @Test fun nothingWakesWhileIdle() = player(episodes = true, progress = true) {
        // No media at all.
        quiet()
        // Paused part way: no countdown, nothing to report.
        at(300_000, PlaybackStatus.Paused)
        quiet()
        // Failed.
        at(300_000, PlaybackStatus.Error)
        quiet()
        // Ended with the next episode, and automatic play off: the card waits for the viewer.
        settings = EpisodeSettings(playNextAutomatically = false)
        at(LENGTH, PlaybackStatus.Ended)
        assertNotNull(ui.nextEpisode)
        quiet()
    }

    // issue: KU-058
    @Test fun aLiveStreamHasNoDeadline() = player(progress = true) {
        at(5_000, durationMs = 0)
        quiet()
        // Its position moving is the engine's doing, and makes the state; the holder sets no clock for it.
        at(65_000, durationMs = 0)
        quiet()
        assertTrue(reports.isEmpty(), "a stream with no length has nothing to keep")
    }

    // issue: KU-058
    @Test fun theEndedCountdownWakesOncePerShownSecondAndThenPlaysTheNext() = player(episodes = true) {
        show!!.play("e1"); runCurrent()
        at(LENGTH, PlaybackStatus.Ended)
        assertEquals(10, ui.nextEpisode!!.secondsLeft)
        val start = time
        val seen = mutableListOf(10)
        while (episode() == "e1" && time - start < 20_000) {
            pass(1)
            ui.nextEpisode?.secondsLeft?.let { if (seen.last() != it) seen += it }
        }
        assertEquals("e2", episode())
        assertEquals((10 downTo 1).toList(), seen)
        assertEquals(10_000, time - start, "the next episode plays at the tenth second")
        // Ten changes: nine seconds counted down and the one that ends it.
        assertEquals(10, wakeups)
    }

    // issue: KU-058
    @Test fun aPausedCountdownWakesNothingAndResumesWithoutTheTimeItWasPaused() = player(episodes = true) {
        show!!.play("e1"); runCurrent()
        at(LENGTH - 15_000)
        assertEquals(10, ui.nextEpisode!!.secondsLeft)
        pass(3_000)
        assertEquals(7, ui.nextEpisode!!.secondsLeft)
        at(LENGTH - 12_000, PlaybackStatus.Paused)
        val wakes = wakeups
        quiet(600_000)
        assertEquals(wakes, wakeups)
        assertEquals(7, ui.nextEpisode!!.secondsLeft, "paused time does not count")
        at(LENGTH - 12_000)
        // The pause's ten minutes are not counted when the timer starts again.
        assertEquals(7, ui.nextEpisode!!.secondsLeft)
        assertEquals("e1", episode())
        pass(2_000)
        assertEquals(5, ui.nextEpisode!!.secondsLeft)
        pass(5_000)
        assertEquals("e2", episode())
    }

    // issue: KU-058
    @Test fun seekingBackOutOfTheCreditsDropsTheClockAndComingBackStartsAfresh() = player(episodes = true) {
        show!!.play("e1"); runCurrent()
        at(541_000)
        assertEquals(10, ui.nextEpisode!!.secondsLeft)
        pass(4_000)
        assertEquals(6, ui.nextEpisode!!.secondsLeft)
        at(200_000)
        assertNull(ui.nextEpisode)
        quiet(300_000)
        at(541_000)
        assertEquals(10, ui.nextEpisode!!.secondsLeft)
        pass(9_000)
        assertEquals("e1", episode())
        pass(1_100)
        assertEquals("e2", episode())
    }

    // issue: KU-058
    @Test fun watchingTheCreditsAndTheNextBlockEndTheClock() = player(episodes = true) {
        show!!.play("e1"); runCurrent()
        at(541_000)
        send(PlayerEvent.WatchCredits)
        assertNull(ui.nextEpisode)
        val before = wakeups
        quiet(60_000)
        assertEquals(before, wakeups)
        assertEquals("e1", episode())
    }

    // issue: KU-058
    @Test fun progressIsKeptEveryTenSecondsWhilePlayingWhateverTheScreenDoes() = player(progress = true) {
        at(100_000)
        send(PlayerEvent.Background)
        val first = reports.size
        // In the background, in Picture-in-Picture, with nothing on screen: the holder goes on.
        pass(35_000)
        assertEquals(3, reports.size - first, "10 s, 20 s and 30 s")
        assertEquals(3, wakeups)
        // Paused: one report on the change and then nothing, however long.
        at(135_000, PlaybackStatus.Paused)
        val kept = reports.size
        val wakes = wakeups
        pass(600_000)
        assertEquals(kept, reports.size)
        assertEquals(wakes, wakeups)
        assertEquals(135_000, reports.last().first)
    }

    // issue: KU-058
    @Test fun aQuestionWaitingForTheViewerHasNoClock() = player(progress = true) {
        val media = MediaRef("file:///film.mkv", "film")
        holderOpen(media, 120_000, 600_000)
        scope.runCurrent()
        engine.state.value = engine.state.value.copy(status = PlaybackStatus.Playing, durationMs = LENGTH)
        scope.runCurrent()
        assertNotNull(ui.resume)
        assertTrue(engine.calls.contains("pause"))
        quiet(300_000)
        send(PlayerEvent.Resume)
        assertNull(ui.resume)
    }

    private fun Setup.holderOpen(media: MediaRef, saved: Long, length: Long) = holder.open(media, saved, length)

    // issue: KU-058
    @Test fun subtitlesAndTracksChangeTheScreenAtOnceWithNoClock() = player(progress = true) {
        at(50_000, PlaybackStatus.Paused)
        outside.value = listOf(ExternalSubtitle("file:///film.hi.srt", "hi"))
        scope.runCurrent()
        assertEquals(1, ui.outsideSubtitles.size)
        send(PlayerEvent.SelectOutsideSubtitle("file:///film.hi.srt"))
        engine.state.value = engine.state.value.copy(subtitleTracks = listOf(Track(7, "hi", "hi")), subtitleTrackId = 7)
        scope.runCurrent()
        assertTrue(ui.outsideSubtitles.isEmpty(), "the file's track appeared: it is loaded")
        assertEquals(1, ui.loadedSubtitles.size)
        engine.state.value = engine.state.value.copy(audioTracks = listOf(Track(1), Track(2)), audioTrackId = 2)
        scope.runCurrent()
        assertEquals(2, ui.playback.audioTrackId)
        // Only the engine's and the app's own events were needed, and the time between them cost nothing.
        quiet()
    }

    // issue: KU-058
    @Test fun aTvRemotesFocusMovesAndInputNeverArmAClock() = player(episodes = true) {
        show!!.play("e1"); runCurrent()
        at(100_000, PlaybackStatus.Paused)
        repeat(30) { send(PlayerEvent.UserInput) }
        quiet()
        // A press that answers nothing changes nothing; a seek is a call to the engine, not a deadline.
        send(PlayerEvent.SeekBy(10_000))
        quiet()
    }

    // issue: KU-058
    @Test fun theCountdownNeverMissesItsEndWhenTheEngineReportsOftenAndWhenItReportsNothing() = player(episodes = true) {
        show!!.play("e1"); runCurrent()
        // A real engine reports the position five times a second while it plays.
        var position = 541_000L
        at(position)
        var elapsed = 0L
        while (episode() == "e1" && elapsed < 15_000) {
            pass(200); elapsed += 200
            position += 200
            engine.state.value = engine.state.value.copy(positionMs = position)
            scope.runCurrent()
        }
        assertEquals("e2", episode())
        assertTrue(elapsed in 10_000..10_400, "$elapsed")
    }

    @Test fun theCountdownLogicNamesItsOwnNextChange() {
        val logic = EpisodeLogic { EpisodeSettings() }
        val items = listOf(EpisodeItem("a", "A"), EpisodeItem("b", "B"))
        val list = EpisodeList(items, 0)
        fun playing(position: Long, status: PlaybackStatus = PlaybackStatus.Playing) =
            PlaybackState(status, MediaRef("file:///a", "a"), position, LENGTH)
        assertNull(logic.nextWakeMs())
        logic.update("a", playing(100_000), list, listOf(credits), 0)
        assertNull(logic.nextWakeMs(), "no card yet")
        logic.update("a", playing(541_000), list, listOf(credits), 100)
        assertEquals(1000, logic.nextWakeMs(), "ten whole seconds shown: the next change is a second away")
        logic.update("a", playing(541_400), list, listOf(credits), 500)
        assertEquals(600, logic.nextWakeMs(), "400 ms of the first second are gone")
        logic.update("a", playing(542_000), list, listOf(credits), 1_100)
        assertEquals(1000, logic.nextWakeMs(), "9 s shown, and 9,000 ms left exactly")
        logic.update("a", playing(542_000, PlaybackStatus.Paused), list, listOf(credits), 1_500)
        assertNull(logic.nextWakeMs(), "paused")
    }

    @Test fun theReporterNamesWhenItsNextReportIsDue() {
        val reporter = ProgressReporter { _, _, _ -> }
        assertNull(reporter.nextDueMs(0))
        reporter.update("a", 1_000, 600_000, isPlaying = true, active = true, nowMs = 1_000)
        assertEquals(10_000, reporter.nextDueMs(1_000))
        assertEquals(4_000, reporter.nextDueMs(7_000))
        reporter.update("a", 5_000, 600_000, isPlaying = false, active = true, nowMs = 7_000)
        assertNull(reporter.nextDueMs(7_000), "paused")
        reporter.update("a", 5_000, 0, isPlaying = true, active = true, nowMs = 8_000)
        assertNull(reporter.nextDueMs(8_000), "no length")
        assertNull(ProgressReporter(null).nextDueMs(0))
    }

    // issue: KU-058
    @Test fun aTextOfMinutesIsDrawnAgainOnlyWhenItsMinuteTurns() {
        assertEquals(60_000, msToNextMinute(0))
        assertEquals(1, msToNextMinute(59_999))
        assertEquals(30_000, msToNextMinute(90_000))
        // Before the epoch too: the minute still turns on the whole minute.
        assertEquals(20_000, msToNextMinute(-20_000))
    }
}
