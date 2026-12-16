package com.ks.utility.playbackui

import com.ks.utility.playbackengine.player.Chapter
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackui.testkit.FakeEngine
import com.ks.utility.playbackui.testkit.markProblems
import com.ks.utility.playbackui.testkit.marksProblems
import com.ks.utility.playbackui.testkit.navigatorProblems
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val LENGTH = 600_000L
private val intro = PlaybackMark(MarkKind.Intro, 58_000, 148_000, MarkSource.Chapter)
private val credits = PlaybackMark(MarkKind.Credits, 540_000, LENGTH)

/** Three episodes whose navigator opens them in the engine. */
private class Show(val engine: FakeEngine, count: Int = 3, song: SongDetails? = null) : EpisodeNavigator {
    private val items = (1..count).map { EpisodeItem("e$it", "Episode $it", song = song) }
    override val episodes = MutableStateFlow<EpisodeList?>(EpisodeList(items, 0))
    override fun play(id: String) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return
        episodes.value = EpisodeList(items, i)
        engine.state.value = PlaybackState(PlaybackStatus.Playing, MediaRef("file:///$id.mkv", id), 0, LENGTH)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeTest {
    private class Setup(val scope: TestScope, count: Int, marks: List<PlaybackMark>, var settings: EpisodeSettings, song: SongDetails?) {
        val engine = FakeEngine()
        val show = Show(engine, count, song)
        val log = PlayerDebugLog()
        val holder = PlayerStateHolder(
            engine, scope.backgroundScope, show, { flowOf(marks) }, { settings }, log, { ResumePolicy.Ask }, null, null, null,
            { scope.testScheduler.currentTime },
        )
        val ui get() = holder.state.value
        val episode get() = show.episodes.value!!.current.id
        fun send(event: PlayerEvent) { holder.onEvent(event); scope.runCurrent() }
        fun at(positionMs: Long, status: PlaybackStatus = PlaybackStatus.Playing) {
            engine.state.value = engine.state.value.copy(positionMs = positionMs, status = status)
            scope.runCurrent()
        }
        fun pass(ms: Long) { scope.advanceTimeBy(ms); scope.runCurrent() }
    }

    private fun episodes(
        count: Int = 3, marks: List<PlaybackMark> = listOf(intro, credits), settings: EpisodeSettings = EpisodeSettings(),
        song: SongDetails? = null,
        test: Setup.() -> Unit,
    ) = runTest {
        Setup(this, count, marks, settings, song).apply { runCurrent(); show.play("e1"); runCurrent(); test() }
    }

    @Test fun aQueueOfSongsPlaysOnAtEachEndWithoutMarksCardOrQuestion() = episodes(count = 5, song = SongDetails("Asha Rao")) {
        at(60_000)
        assertNull(ui.skippable)
        at(LENGTH - 5_000)
        assertNull(ui.nextEpisode)
        for (next in 2..5) {
            at(LENGTH, PlaybackStatus.Ended)
            assertEquals("e$next", episode)
            at(1_000)
            assertFalse(ui.askStillWatching)
        }
        // The last one stays where it ended.
        at(LENGTH, PlaybackStatus.Ended)
        assertEquals("e5", episode)
    }

    @Test fun aSongDoesNotTakeTheOldSongsEndForItsOwnAndStaysWhenAutoPlayIsOff() = episodes(song = SongDetails()) {
        // The list moves to the next song while the engine still reports the last one ended.
        at(LENGTH, PlaybackStatus.Ended)
        assertEquals("e2", episode)
        show.episodes.value = show.episodes.value!!.copy(index = 2)
        at(LENGTH, PlaybackStatus.Ended)
        assertEquals("e3", episode)
        settings = EpisodeSettings(playNextAutomatically = false)
        show.play("e1"); scope.runCurrent()
        at(1_000)
        at(LENGTH, PlaybackStatus.Ended)
        assertEquals("e1", episode)
    }

    @Test fun skipIntroShowsInsideTheIntroAndJumpsToItsEnd() = episodes {
        at(10_000); assertNull(ui.skippable)
        at(60_000); assertEquals(intro, ui.skippable)
        send(PlayerEvent.Skip)
        assertEquals(148_000, engine.state.value.positionMs)
        assertNull(ui.skippable)
    }

    @Test fun theNextEpisodesIntroIsSkippedOnlyAfterAPressedSkip() = episodes {
        at(60_000); send(PlayerEvent.Skip)
        send(PlayerEvent.Next)
        at(60_000)
        assertEquals(148_000, engine.state.value.positionMs, "carried to episode 2")
        // Nobody pressed on episode 2: episode 3 plays its intro.
        send(PlayerEvent.Next)
        at(60_000)
        assertEquals(60_000, engine.state.value.positionMs)
        assertEquals(intro, ui.skippable)
    }

    @Test fun automaticSkipHappensOnce() = episodes(settings = EpisodeSettings(skipAutomatically = true)) {
        at(58_500); assertEquals(148_000, engine.state.value.positionMs)
        at(70_000); assertEquals(70_000, engine.state.value.positionMs, "seeking back into it plays it")
    }

    @Test fun theCardCountsTenSecondsAtTheCreditsAndPlaysTheNextEpisode() = episodes {
        at(539_000); assertNull(ui.nextEpisode)
        at(540_000)
        assertEquals(NextEpisodeCard(EpisodeItem("e2", "Episode 2"), 10), ui.nextEpisode)
        pass(5_000); assertEquals(5, ui.nextEpisode!!.secondsLeft)
        // Paused time does not count.
        at(545_000, PlaybackStatus.Paused); pass(20_000); assertEquals("e1", episode)
        at(545_000); pass(5_500)
        assertEquals("e2", episode)
        assertNull(ui.nextEpisode)
    }

    @Test fun withoutCreditsTheCardShowsTwentySecondsBeforeTheEnd() = episodes(marks = emptyList()) {
        at(LENGTH - 21_000); assertNull(ui.nextEpisode)
        at(LENGTH - 20_000); assertNotNull(ui.nextEpisode)
    }

    @Test fun watchCreditsKeepsThisEpisode() = episodes {
        at(541_000); send(PlayerEvent.WatchCredits)
        assertNull(ui.nextEpisode)
        pass(30_000); at(LENGTH, PlaybackStatus.Ended); pass(30_000)
        assertEquals("e1", episode)
    }

    @Test fun theLastEpisodeHasNoCardAndNoAutomaticNext() = episodes(count = 1) {
        at(541_000); assertNull(ui.nextEpisode)
        at(LENGTH, PlaybackStatus.Ended); pass(30_000)
        assertEquals("e1", episode)
    }

    @Test fun withoutAutomaticNextTheCardWaits() = episodes(settings = EpisodeSettings(playNextAutomatically = false)) {
        at(541_000); assertNull(ui.nextEpisode!!.secondsLeft)
        pass(60_000); assertEquals("e1", episode)
        send(PlayerEvent.PlayNextNow); assertEquals("e2", episode)
    }

    @Test fun previousInTheFirstFiveSecondsGoesBackAnEpisodeAndLaterRestarts() = episodes {
        send(PlayerEvent.Next); assertEquals("e2", episode)
        at(6_000); send(PlayerEvent.Previous)
        assertEquals("e2", episode); assertEquals(0, engine.state.value.positionMs)
        at(4_900); send(PlayerEvent.Previous)
        assertEquals("e1", episode)
        // The first episode: only back to its start.
        at(2_000); send(PlayerEvent.Previous)
        assertEquals("e1", episode); assertEquals(0, engine.state.value.positionMs)
    }

    @Test fun afterThreeQuietEpisodesItAsks() = episodes(count = 5) {
        fun finish() { at(541_000); pass(10_500) }
        finish(); finish()
        assertEquals("e3", episode); assertFalse(ui.askStillWatching)
        finish()
        runCurrentTick()
        assertEquals("e4", episode)
        assertTrue(ui.askStillWatching)
        assertEquals(PlaybackStatus.Paused, engine.state.value.status)
        send(PlayerEvent.TogglePlay)
        assertFalse(ui.askStillWatching)
        assertEquals(PlaybackStatus.Playing, engine.state.value.status, "the answering press only resumes")
    }

    private fun Setup.runCurrentTick() = pass(300)

    @Test fun anyInputStartsTheCountAgain() = episodes(count = 6) {
        fun finish() { at(541_000); pass(10_500) }
        finish(); finish()
        send(PlayerEvent.UserInput)
        finish(); finish(); finish()
        pass(300)
        assertEquals("e6", episode); assertFalse(ui.askStillWatching, "only two quiet episodes since the input")
    }

    @Test fun retryOpensTheFailedMediaWhereItStopped() = episodes {
        at(200_000)
        engine.state.value = engine.state.value.copy(status = PlaybackStatus.Error, error = PlayerError.Network, positionMs = 0)
        runCurrentTick()
        send(PlayerEvent.Retry)
        assertEquals("open file:///e1.mkv", engine.calls.last())
        assertEquals(200_000, engine.state.value.positionMs)
    }

    @Test fun theLogHoldsNoAddresses() = episodes {
        engine.state.value = engine.state.value.copy(media = MediaRef("https://nas.local:8096/v?token=abc", "x"))
        runCurrentTick()
        send(PlayerEvent.Next)
        val text = log.export()
        assertTrue("event Next" in text, text)
        assertFalse("nas" in text || "abc" in text, text)
    }

    @Test fun chapterNamesInEnglishAndHindi() {
        assertEquals(MarkKind.Intro, markKindOfChapter("Intro"))
        assertEquals(MarkKind.Intro, markKindOfChapter("Opening Credits"))
        assertEquals(MarkKind.Intro, markKindOfChapter("इंट्रो"))
        assertEquals(MarkKind.Recap, markKindOfChapter("Previously on the show"))
        assertEquals(MarkKind.Recap, markKindOfChapter("पिछली कहानी"))
        assertEquals(MarkKind.Credits, markKindOfChapter("End Credits"))
        assertEquals(MarkKind.Credits, markKindOfChapter("क्रेडिट"))
        assertNull(markKindOfChapter("Introducing Sam"))
        assertNull(markKindOfChapter("Chapter 3"))
        assertNull(markKindOfChapter("अंतरिक्ष"))
    }

    @Test fun marksComeFromTheChapters() {
        val chapters = listOf(Chapter("Story", 148_000), Chapter("Intro", 58_000), Chapter(null, 0), Chapter("Ending", 540_000))
        assertEquals(listOf(intro, PlaybackMark(MarkKind.Credits, 540_000, LENGTH, MarkSource.Chapter)), marksFromChapters(chapters, LENGTH))
        // "Preview" at the start is not the credits.
        assertTrue(marksFromChapters(listOf(Chapter("Preview", 0), Chapter("Story", 30_000)), LENGTH).isEmpty())
    }

    @Test fun addressesAndKeysAreTakenOut() {
        fun clean(t: String) = redactForLog(t)
        assertEquals("open <url> now", clean("open https://u:p@10.0.0.2/a.m3u8?sig=1 now"))
        assertEquals("host <address> and <address>", clean("host 192.168.1.5:8096 and [fe80::1]:80"))
        assertEquals("at <address>", clean("at media.example.com:443"))
        assertEquals("token=<secret> Bearer <secret>", clean("token=abc123 Bearer xyz.987"))
        assertEquals("<address> refused", clean("tower.local refused"))
        // Times and ordinary words stay.
        assertEquals("at 1:02:03 of 1.5x v2.0", clean("at 1:02:03 of 1.5x v2.0"))
    }

    @Test fun theTestKitFindsWhatTheScreenCannotUse() = runTest {
        assertEquals(emptyList(), navigatorProblems(Show(FakeEngine())))
        val stuck = object : EpisodeNavigator {
            override val episodes = MutableStateFlow<EpisodeList?>(EpisodeList(listOf(EpisodeItem("a", "A"), EpisodeItem("a", " ")), 0))
            override fun play(id: String) {}
        }
        val problems = navigatorProblems(stuck)
        assertTrue(problems.any { "same id" in it } && problems.any { "no title" in it }, problems.toString())
        assertEquals(emptyList(), marksProblems({ flowOf(listOf(intro, credits)) }, "e1", LENGTH))
        val bad = markProblems(listOf(PlaybackMark(MarkKind.Intro, 5, 5), PlaybackMark(MarkKind.Credits, 0, LENGTH + 5_000), PlaybackMark(MarkKind.Credits, 1, 9)), LENGTH)
        assertEquals(3, bad.size, bad.toString())
    }
}
