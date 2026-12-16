package com.ks.utility.playbackui.rotation

import android.app.Activity
import android.content.pm.ActivityInfo
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.OrientationEventListener
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import com.ks.utility.playbackui.PlayerEvent

/** Android's `requestedOrientation` for [this]. */
public fun OrientationRequest.toActivityOrientation(): Int = when (this) {
    OrientationRequest.FollowSystem -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    OrientationRequest.Portrait -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    OrientationRequest.SensorLandscape -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    OrientationRequest.Locked -> ActivityInfo.SCREEN_ORIENTATION_LOCKED
}

/** The phone player's rotation as an app uses it: the state to give [com.ks.utility.playbackui.PlayerConfig.rotation], and the events. */
public class RotationHolder internal constructor(initial: PlayerRotation) {
    public var state: PlayerRotation by mutableStateOf(initial)
        internal set

    /**
     * Feeds [event] to the rotation. True when it was one (the Rotate, lock and Full screen buttons,
     * and Back from a sideways screen that was upright before): the app does nothing more with it.
     */
    public fun handle(event: PlayerEvent): Boolean {
        val next = state.handle(event) ?: return false
        state = next
        return true
    }
}

/**
 * Holds the phone player's orientation for as long as it is on the screen (specs/playback-ui.md,
 * "Phone rotation"): reads how the phone is held and whether the system's auto-rotate is on, asks
 * [activity] for the orientation [PlayerRotation.request] says, and gives the activity back to the
 * system when the player leaves. The activity must handle `orientation|screenSize` itself (no
 * rebuild, so playback is not touched); [paused] (a picture-in-picture window) leaves the
 * orientation alone.
 */
@Composable
public fun rememberPlayerRotation(activity: Activity?, setting: ScreenRotation, video: Boolean, paused: Boolean = false): RotationHolder {
    val holder = remember { RotationHolder(PlayerRotation(setting = setting, video = video)) }
    LaunchedEffect(setting, video) { holder.state = holder.state.with(setting, video) }

    // The system's auto-rotate switch, now and as it changes.
    DisposableEffect(activity) {
        val resolver = activity?.contentResolver
        fun read() = resolver != null && Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        holder.state = holder.state.withSystemAutoRotate(read())
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { holder.state = holder.state.withSystemAutoRotate(read()) }
        }
        resolver?.registerContentObserver(Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false, observer)
        onDispose { resolver?.unregisterContentObserver(observer) }
    }

    // How the phone is held, by its sensor: it answers even when the system's auto-rotate is off.
    DisposableEffect(activity) {
        val listener = activity?.let {
            object : OrientationEventListener(it) {
                override fun onOrientationChanged(degrees: Int) {
                    holder.state = holder.state.withDevice(deviceOrientationOf(degrees, holder.state.device))
                }
            }
        }
        if (listener?.canDetectOrientation() == true) listener.enable()
        onDispose { listener?.disable() }
    }

    // How the screen is drawn now (the window's shape), unless it is a small window.
    val configuration = LocalConfiguration.current
    val drawn = if (configuration.screenHeightDp > configuration.screenWidthDp) DeviceOrientation.Portrait else DeviceOrientation.Landscape
    LaunchedEffect(drawn, paused) { if (!paused) holder.state = holder.state.withShown(drawn) }

    // The orientation asked for; the player leaving gives it back.
    val request = holder.state.request
    LaunchedEffect(request, paused, activity) {
        if (!paused) activity?.requestedOrientation = request.toActivityOrientation()
    }
    DisposableEffect(activity) {
        onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    return holder
}
