package com.ks.utility.playbackui.ui

import com.ks.utility.playbackengine.player.PlaybackState

/** A picture is on its way (the media opened, or came back after Home) and no frame is on the screen yet. */
internal val PlaybackState.loadingPicture: Boolean get() = hasVideo && !pictureReady && error == null

/** Play may be offered: not while the picture is loading, so the screen does not start black. */
internal val PlaybackState.pictureLoaded: Boolean get() = !loadingPicture

/**
 * Whether the loading notice shows over the picture (the owner, 2026-12-04: "the loading should
 * only be there until the black screen is there"). With a picture, only while no frame is on the
 * screen yet, and not at all once one is, whatever a rebuffer says; the controls' spinner says it
 * while they show. Without a picture (audio), the wait for data.
 */
internal fun showsLoadingNotice(playback: PlaybackState, controlsShown: Boolean): Boolean = when {
    playback.hasVideo -> playback.loadingPicture && !controlsShown
    else -> playback.buffering
}
