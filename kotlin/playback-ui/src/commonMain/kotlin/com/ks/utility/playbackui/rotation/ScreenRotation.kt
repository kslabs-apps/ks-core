package com.ks.utility.playbackui.rotation

import com.ks.utility.playbackui.PlayerEvent

/*
 * How a phone's player turns (specs/playback-ui.md, "Phone rotation"). Plain logic with no
 * Android in it: the app (or the Android helper in this module) tells it what the phone and the
 * screen do, and asks it which orientation the window should be held in.
 */

/** The viewer's choice in Settings, Playback, Screen rotation; the app keeps it per OS user. */
public enum class ScreenRotation(public val id: String) {
    /** Turns with the phone, as the system's auto-rotate does (the default). */
    FollowPhone("follow"),

    /** A video is always shown sideways; a song follows the phone. */
    LandscapeForVideo("landscape"),

    /** Never turns. */
    KeepUpright("upright"),
    ;

    public companion object {
        /** The choice stored as [id]; the default for anything else, so an old or damaged value never breaks. */
        public fun fromId(id: String?): ScreenRotation = entries.firstOrNull { it.id == id } ?: FollowPhone
    }
}

/** How the phone is held, or how the screen is drawn. [Unknown] is flat on a table or not yet read. */
public enum class DeviceOrientation { Portrait, Landscape, Unknown }

/** What the activity is asked to be (Android's `requestedOrientation`). */
public enum class OrientationRequest {
    /** Whatever the system does: it turns with the phone if the system's auto-rotate is on. */
    FollowSystem,

    /** Upright. */
    Portrait,

    /** Sideways, either way up (by the sensor, even when the system's auto-rotate is off). */
    SensorLandscape,

    /** The way it is now, until released. */
    Locked,
}

/**
 * A turn the viewer asked for with the Rotate or Full screen button. Android's usual rule applies:
 * once the phone has been turned to [target] and is then turned away from it, the request is let
 * go ([PlayerRotation.withDevice]). [matched] says the phone has been held at [target] since the
 * request, so that turning it away counts.
 */
public data class ManualRotation(public val target: DeviceOrientation, public val matched: Boolean = false)

/** What Back in the player does. */
public enum class BackAction { LeavePlayer, ExitFullScreen }

/** The phone player's whole rotation state; every change returns a new one. */
public data class PlayerRotation(
    public val setting: ScreenRotation = ScreenRotation.FollowPhone,
    /** False for a song (it has no picture to turn). */
    public val video: Boolean = true,
    /** The system's auto-rotate switch. */
    public val systemAutoRotate: Boolean = true,
    /** How the phone is physically held, from its sensor. */
    public val device: DeviceOrientation = DeviceOrientation.Unknown,
    /** How the screen is drawn now. */
    public val shown: DeviceOrientation = DeviceOrientation.Unknown,
    public val manual: ManualRotation? = null,
    /** The viewer locked the orientation in landscape. */
    public val locked: Boolean = false,
    /** The screen was upright before it went sideways: Back goes back there, not out of the player. */
    public val fromPortrait: Boolean = false,
) {
    /** Sideways: the picture fills the screen and the system bars are hidden. */
    public val fullScreen: Boolean get() = shown == DeviceOrientation.Landscape

    /**
     * The orientation to hold. In order: a lock; a turn the viewer asked for; the setting.
     * "Follow the phone" leaves it to the system, so it respects the system's auto-rotate.
     */
    public val request: OrientationRequest
        get() = when {
            locked -> OrientationRequest.Locked
            manual != null -> if (manual.target == DeviceOrientation.Landscape) OrientationRequest.SensorLandscape else OrientationRequest.Portrait
            setting == ScreenRotation.KeepUpright -> OrientationRequest.Portrait
            setting == ScreenRotation.LandscapeForVideo && video -> OrientationRequest.SensorLandscape
            else -> OrientationRequest.FollowSystem
        }

    /** What Back does now: from a sideways screen that was upright before, it goes back to upright. */
    public val back: BackAction
        get() = if (fullScreen && fromPortrait) BackAction.ExitFullScreen else BackAction.LeavePlayer

    /** The hint "Phone's auto-rotate off? The rotate button still works." is useful only then. */
    public val showsAutoRotateHint: Boolean get() = !systemAutoRotate

    /** The phone is held [device]. A turn the viewer asked for is let go when the phone is turned away after matching it. */
    public fun withDevice(device: DeviceOrientation): PlayerRotation {
        if (device == DeviceOrientation.Unknown || device == this.device) return this
        val ask = manual
        val kept = when {
            ask == null -> null
            device == ask.target ->
                // With the system's auto-rotate on and the setting "Follow the phone", the system
                // holds it from here: nothing left to keep.
                if (systemAutoRotate && setting == ScreenRotation.FollowPhone) null else ask.copy(matched = true)
            ask.matched -> null
            else -> ask
        }
        return copy(device = device, manual = kept)
    }

    /** The system's auto-rotate switch was read. */
    public fun withSystemAutoRotate(on: Boolean): PlayerRotation = if (on == systemAutoRotate) this else copy(systemAutoRotate = on)

    /** The screen is drawn [shown] now (the window's size). Ignored while it is unknown. */
    public fun withShown(shown: DeviceOrientation): PlayerRotation {
        if (shown == DeviceOrientation.Unknown || shown == this.shown) return this
        return when (shown) {
            DeviceOrientation.Landscape -> copy(shown = shown, fromPortrait = this.shown == DeviceOrientation.Portrait)
            else -> copy(shown = shown, fromPortrait = false, locked = false)
        }
    }

    /** The setting, or whether this is a video, changed. */
    public fun with(setting: ScreenRotation = this.setting, video: Boolean = this.video): PlayerRotation =
        if (setting == this.setting && video == this.video) this else copy(setting = setting, video = video)

    /** The Rotate button: the other way up from the one on show. A lock must be released first. */
    public fun rotate(): PlayerRotation {
        if (locked) return this
        val target = if (fullScreen) DeviceOrientation.Portrait else DeviceOrientation.Landscape
        return copy(manual = ManualRotation(target, matched = device == target))
    }

    /** The Full screen button (upright): the picture fills the screen, sideways. */
    public fun enterFullScreen(): PlayerRotation = if (fullScreen) this else rotate()

    /** The Exit full screen button, or Back from a sideways screen that was upright before. */
    public fun exitFullScreen(): PlayerRotation {
        if (!fullScreen) return this
        return copy(locked = false, manual = ManualRotation(DeviceOrientation.Portrait, matched = device == DeviceOrientation.Portrait))
    }

    /** The lock button (sideways): keeps the orientation until pressed again. */
    public fun toggleLock(): PlayerRotation = if (!fullScreen && !locked) this else copy(locked = !locked)

    /** Full screen button pressed: in when upright, out when sideways. */
    public fun toggleFullScreen(): PlayerRotation = if (fullScreen) exitFullScreen() else enterFullScreen()

    /** Back: out of full screen if that is where it came from; null when Back leaves the player. */
    public fun onBack(): PlayerRotation? = if (back == BackAction.ExitFullScreen) exitFullScreen() else null

    /**
     * What the screen's events do to the rotation: the new state, or null when [event] is none of
     * its business (and for [PlayerEvent.Close] when Back leaves the player, which the app does).
     */
    public fun handle(event: PlayerEvent): PlayerRotation? = when (event) {
        PlayerEvent.Rotate -> rotate()
        PlayerEvent.ToggleRotationLock -> toggleLock()
        PlayerEvent.ToggleFullScreen -> toggleFullScreen()
        PlayerEvent.Close -> onBack()
        else -> null
    }
}

/**
 * How the phone is held, from the sensor's angle (Android's `OrientationEventListener`: 0 upright,
 * 90 and 270 on a side, 180 upside down). Within 30 degrees of a position counts as that; between
 * them the [previous] stays, so a phone near 45 degrees does not flicker; -1 (flat) is unknown.
 */
public fun deviceOrientationOf(degrees: Int, previous: DeviceOrientation = DeviceOrientation.Unknown): DeviceOrientation {
    if (degrees < 0) return DeviceOrientation.Unknown
    val d = degrees % 360
    fun near(centre: Int): Boolean {
        val gap = kotlin.math.abs(d - centre)
        return minOf(gap, 360 - gap) <= 30
    }
    return when {
        near(0) || near(180) -> DeviceOrientation.Portrait
        near(90) || near(270) -> DeviceOrientation.Landscape
        else -> previous
    }
}
