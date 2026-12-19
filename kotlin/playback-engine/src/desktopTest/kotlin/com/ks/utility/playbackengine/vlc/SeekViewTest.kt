package com.ks.utility.playbackengine.vlc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SeekViewTest {
    private var now = 0L
    private val seeks = SeekView { now }
    private val keep = SeekView.Polled(null, refused = false)
    private fun shows(ms: Long) = SeekView.Polled(ms, refused = false)

    // issue: KU-081
    @Test
    fun aPollFromBeforeASeekDoesNotPutTheOldPlaceBack() {
        val seen = seeks.begin()
        assertTrue(seeks.isCurrent(seen))
        // The viewer seeks while libVLC is being asked.
        seeks.ask(shownMs = 3_000, toMs = 50_000)
        assertFalse(seeks.isCurrent(seen))
        assertEquals(keep, seeks.polled(seen, 3_000, playing = true))
        assertTrue(seeks.settling, "the seek is still waited for")
        // The next polls know of it: the asked place stays until libVLC is there.
        assertEquals(keep, seeks.polled(seeks.begin(), 3_100, playing = true))
        assertEquals(shows(50_200), seeks.polled(seeks.begin(), 50_200, playing = true))
        assertFalse(seeks.settling)
        assertEquals(shows(50_300), seeks.polled(seeks.begin(), 50_300, playing = true))
    }

    @Test
    fun aSeekThatLibVlcDoesNotDoIsRefusedOnce() {
        seeks.ask(shownMs = 3_000, toMs = 50_000)
        // A second one on top still comes from where the first one did.
        seeks.ask(shownMs = 50_000, toMs = 60_000)
        assertEquals(keep, seeks.polled(seeks.begin(), 3_500, playing = true))
        now = 2_000_000_000
        assertEquals(SeekView.Polled(5_000, refused = true), seeks.polled(seeks.begin(), 5_000, playing = true))
        assertEquals(shows(5_100), seeks.polled(seeks.begin(), 5_100, playing = true))
    }

    @Test
    fun anotherFileStartsWithoutTheLastOnesSeek() {
        val seen = seeks.begin()
        seeks.ask(shownMs = 3_000, toMs = 50_000)
        seeks.forget()
        assertFalse(seeks.settling || seeks.isCurrent(seen))
        assertEquals(shows(100), seeks.polled(seeks.begin(), 100, playing = true))
    }
}
