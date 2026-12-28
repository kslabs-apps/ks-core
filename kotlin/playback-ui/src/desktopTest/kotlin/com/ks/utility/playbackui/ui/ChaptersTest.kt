package com.ks.utility.playbackui.ui

import androidx.compose.ui.input.key.Key
import com.ks.utility.playbackengine.player.Chapter
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.chapterDisplayName
import com.ks.utility.playbackui.currentChapterIndex
import com.ks.utility.playbackui.nextChapterMs
import com.ks.utility.playbackui.player.PlayerAction
import com.ks.utility.playbackui.previousChapterMs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Spec 53 J3 (Page 13 C3): chapter list, selection, previous/next navigation, and key bindings. */
class ChaptersTest {
    private val chapters = listOf(
        Chapter("Opening", 0L),
        Chapter(null, 60_000L),
        Chapter("Finale", 180_000L),
    )

    @Test fun currentPreviousAndNextChapterRules() {
        assertEquals(-1, currentChapterIndex(emptyList(), 10_000L))
        assertEquals(0, currentChapterIndex(chapters, 15_000L))
        assertEquals(1, currentChapterIndex(chapters, 60_000L))
        assertEquals(2, currentChapterIndex(chapters, 200_000L))

        assertNull(previousChapterMs(emptyList(), 0L))
        assertEquals(0L, previousChapterMs(chapters, 1_000L))
        assertEquals(0L, previousChapterMs(chapters, 61_000L), "within 3s jumps to previous chapter")
        assertEquals(60_000L, previousChapterMs(chapters, 70_000L), "past 3s restarts current chapter")

        assertNull(nextChapterMs(emptyList(), 0L))
        assertEquals(60_000L, nextChapterMs(chapters, 10_000L))
        assertEquals(180_000L, nextChapterMs(chapters, 90_000L))
        assertNull(nextChapterMs(chapters, 180_000L))

        assertEquals("Opening", chapterDisplayName(chapters[0], 0) { "Chapter $it" })
        assertEquals("Chapter 2", chapterDisplayName(chapters[1], 1) { "Chapter $it" })
    }

    @Test fun pageUpAndPageDownNavigateChapters() {
        assertEquals(PlayerAction.PreviousChapter, actionForKey(Key.PageUp))
        assertEquals(PlayerAction.NextChapter, actionForKey(Key.PageDown))

        val state = PlaybackState(
            status = PlaybackStatus.Playing,
            media = MediaRef("file:///film.mkv", "film.mkv"),
            positionMs = 61_000L,
            durationMs = 240_000L,
            chapters = chapters,
        )
        assertEquals(PlayerEvent.SeekTo(0L), eventFor(PlayerAction.PreviousChapter, state, PlayerFormFactor.Desktop))
        assertEquals(PlayerEvent.SeekTo(180_000L), eventFor(PlayerAction.NextChapter, state, PlayerFormFactor.Desktop))
    }
}
