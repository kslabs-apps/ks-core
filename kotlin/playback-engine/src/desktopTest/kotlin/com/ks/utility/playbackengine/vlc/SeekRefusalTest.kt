package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.player.PlaybackState
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SeekRefusalTest {
    @Test
    fun aSeekThatLeftPlaybackWhereItWasIsRefused() {
        assertTrue(seekRefused(from = 5_000, target = 600_000, now = 7_000))
        assertTrue(seekRefused(from = 600_000, target = 10_000, now = 602_000))
        // Back to the start although a later point was asked for.
        assertTrue(seekRefused(from = 60_000, target = 600_000, now = 1_000))
    }

    @Test
    fun aSeekThatArrivedIsNot() {
        assertFalse(seekRefused(from = 5_000, target = 600_000, now = 601_500))
        // A distant keyframe: short of the target, but much nearer to it than to the start.
        assertFalse(seekRefused(from = 5_000, target = 600_000, now = 580_000))
        // A short jump is within what a keyframe can miss by.
        assertFalse(seekRefused(from = 5_000, target = 15_000, now = 6_000))
    }

    @Test
    fun unseekableMediaCannotBeSought() {
        assertTrue(PlaybackState(durationMs = 1_000).canSeek)
        assertFalse(PlaybackState(durationMs = 1_000, seekable = false).canSeek)
        assertFalse(PlaybackState().canSeek)
    }
}
