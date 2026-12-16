package com.ks.utility.playbackui

import com.ks.utility.playbackui.rotation.BackAction
import com.ks.utility.playbackui.rotation.DeviceOrientation.Landscape
import com.ks.utility.playbackui.rotation.DeviceOrientation.Portrait
import com.ks.utility.playbackui.rotation.DeviceOrientation.Unknown
import com.ks.utility.playbackui.rotation.OrientationRequest
import com.ks.utility.playbackui.rotation.PlayerRotation
import com.ks.utility.playbackui.rotation.ScreenRotation
import com.ks.utility.playbackui.rotation.deviceOrientationOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The phone player's orientation policy (specs/playback-ui.md, "Phone rotation"). */
class RotationPolicyTest {
    private fun at(setting: ScreenRotation, device: com.ks.utility.playbackui.rotation.DeviceOrientation = Portrait, auto: Boolean = true, video: Boolean = true) =
        PlayerRotation(setting = setting, video = video, systemAutoRotate = auto, device = device, shown = device.takeIf { it != Unknown } ?: Portrait)

    @Test fun theSettingAloneDecidesWhileNothingElseIsAsked() {
        for (auto in listOf(true, false)) for (device in listOf(Portrait, Landscape, Unknown)) {
            // Follow the phone leaves it to the system, which respects its own auto-rotate switch.
            assertEquals(OrientationRequest.FollowSystem, at(ScreenRotation.FollowPhone, device, auto).request, "follow $device auto=$auto")
            assertEquals(OrientationRequest.SensorLandscape, at(ScreenRotation.LandscapeForVideo, device, auto).request, "landscape $device auto=$auto")
            assertEquals(OrientationRequest.Portrait, at(ScreenRotation.KeepUpright, device, auto).request, "upright $device auto=$auto")
        }
    }

    @Test fun aSongIsNeverForcedSideways() {
        assertEquals(OrientationRequest.FollowSystem, at(ScreenRotation.LandscapeForVideo, video = false).request)
        assertEquals(OrientationRequest.Portrait, at(ScreenRotation.KeepUpright, video = false).request)
    }

    @Test fun aLockHoldsWhateverTheSettingSays() {
        for (setting in ScreenRotation.entries) {
            val sideways = at(setting, Landscape).copy(shown = Landscape)
            assertEquals(OrientationRequest.Locked, sideways.toggleLock().request, "$setting")
            assertEquals(sideways.request, sideways.toggleLock().toggleLock().request, "$setting unlocked")
        }
        // Upright there is nothing to lock.
        assertFalse(at(ScreenRotation.FollowPhone, Portrait).toggleLock().locked)
    }

    @Test fun aLockSurvivesThePhoneBeingTurnedAndTheRotateButtonIsDeadUntilItIsReleased() {
        val locked = at(ScreenRotation.FollowPhone, Landscape).toggleLock().withDevice(Portrait)
        assertEquals(OrientationRequest.Locked, locked.request)
        assertEquals(locked, locked.rotate())
    }

    @Test fun theRotateButtonWorksWithTheSystemsAutoRotateOff() {
        val upright = at(ScreenRotation.FollowPhone, Portrait, auto = false)
        assertEquals(OrientationRequest.FollowSystem, upright.request)
        val sideways = upright.rotate()
        assertEquals(OrientationRequest.SensorLandscape, sideways.request)
        assertTrue(upright.showsAutoRotateHint)
        assertFalse(at(ScreenRotation.FollowPhone, Portrait, auto = true).showsAutoRotateHint)
    }

    @Test fun aTurnAskedForHoldsUntilThePhoneIsTurnedToItAndAwayAgain() {
        // Held upright, the button turns the picture; the phone still stands upright, so nothing is let go.
        var s = at(ScreenRotation.FollowPhone, Portrait, auto = false).rotate().withShown(Landscape)
        assertEquals(OrientationRequest.SensorLandscape, s.request)
        // Jitter in the same position changes nothing.
        s = s.withDevice(Portrait)
        assertEquals(OrientationRequest.SensorLandscape, s.request)
        // The phone is turned sideways to match; the screen stays sideways (auto-rotate is off, so it is held).
        s = s.withDevice(Landscape)
        assertEquals(OrientationRequest.SensorLandscape, s.request)
        // Turned back upright: released, the system takes over (upright, with auto-rotate off).
        s = s.withDevice(Portrait)
        assertEquals(OrientationRequest.FollowSystem, s.request)
        assertNull(s.manual)
    }

    @Test fun withAutoRotateOnTheSystemTakesOverAsSoonAsThePhoneMatchesAndFollowsTheSetting() {
        var s = at(ScreenRotation.FollowPhone, Portrait, auto = true).rotate()
        assertEquals(OrientationRequest.SensorLandscape, s.request)
        s = s.withDevice(Landscape)
        assertEquals(OrientationRequest.FollowSystem, s.request)
        // Keep upright and Landscape for video are the viewer's wish: the button holds until the phone is turned away.
        s = at(ScreenRotation.KeepUpright, Portrait, auto = true).rotate().withDevice(Landscape)
        assertEquals(OrientationRequest.SensorLandscape, s.request)
        s = s.withDevice(Portrait)
        assertEquals(OrientationRequest.Portrait, s.request)
    }

    @Test fun anUnknownReadingChangesNothing() {
        val s = at(ScreenRotation.FollowPhone, Landscape, auto = false).rotate()
        assertEquals(s, s.withDevice(Unknown))
        assertEquals(s, s.withShown(Unknown))
    }

    @Test fun fullScreenAndExitFullScreenTurnTheScreenAndExitWorksWhateverTheSetting() {
        for (setting in ScreenRotation.entries) {
            val up = at(setting, Portrait)
            val side = up.enterFullScreen().withShown(Landscape)
            assertEquals(OrientationRequest.SensorLandscape, side.request, "$setting")
            assertTrue(side.fullScreen)
            val back = side.exitFullScreen().withShown(Portrait)
            assertEquals(OrientationRequest.Portrait, back.request, "$setting")
            assertFalse(back.fullScreen)
            assertFalse(back.locked)
        }
    }

    @Test fun exitingFullScreenReleasesALock() {
        val s = at(ScreenRotation.FollowPhone, Landscape).toggleLock().exitFullScreen()
        assertFalse(s.locked)
        assertEquals(OrientationRequest.Portrait, s.request)
    }

    @Test fun backFromSidewaysGoesToUprightOnlyWhereItCameFrom() {
        // Entered from upright (button or turning the phone): Back returns there.
        val fromUpright = at(ScreenRotation.FollowPhone, Portrait).withShown(Portrait).enterFullScreen().withShown(Landscape)
        assertEquals(BackAction.ExitFullScreen, fromUpright.back)
        val after = fromUpright.onBack()!!.withShown(Portrait)
        assertEquals(BackAction.LeavePlayer, after.back)
        assertNull(after.onBack())
        // Opened sideways (the setting, or the phone held that way): Back leaves the player.
        val opened = PlayerRotation(setting = ScreenRotation.LandscapeForVideo).withShown(Landscape)
        assertEquals(BackAction.LeavePlayer, opened.back)
        assertNull(opened.onBack())
        // Turning the phone from upright counts as coming from upright.
        assertEquals(BackAction.ExitFullScreen, at(ScreenRotation.FollowPhone, Portrait).withShown(Portrait).withShown(Landscape).back)
        // A lock does not stop Back.
        assertFalse(fromUpright.toggleLock().onBack()!!.locked)
    }

    @Test fun theScreensEventsAreHandledHere() {
        val up = at(ScreenRotation.FollowPhone, Portrait).withShown(Portrait)
        assertEquals(OrientationRequest.SensorLandscape, up.handle(PlayerEvent.Rotate)!!.request)
        assertEquals(OrientationRequest.SensorLandscape, up.handle(PlayerEvent.ToggleFullScreen)!!.request)
        assertNull(up.handle(PlayerEvent.Close), "Back leaves the player from the upright screen")
        assertNull(up.handle(PlayerEvent.TogglePlay))
        val side = up.enterFullScreen().withShown(Landscape)
        assertEquals(OrientationRequest.Locked, side.handle(PlayerEvent.ToggleRotationLock)!!.request)
        assertEquals(OrientationRequest.Portrait, side.handle(PlayerEvent.ToggleFullScreen)!!.request)
        assertEquals(OrientationRequest.Portrait, side.handle(PlayerEvent.Close)!!.request)
    }

    @Test fun theSensorsAngleBecomesHowThePhoneIsHeldWithoutFlicker() {
        assertEquals(Portrait, deviceOrientationOf(0))
        assertEquals(Portrait, deviceOrientationOf(350))
        assertEquals(Portrait, deviceOrientationOf(180))
        assertEquals(Landscape, deviceOrientationOf(90))
        assertEquals(Landscape, deviceOrientationOf(270))
        assertEquals(Unknown, deviceOrientationOf(-1, Landscape))
        // Between the positions the last one stays.
        assertEquals(Portrait, deviceOrientationOf(45, Portrait))
        assertEquals(Landscape, deviceOrientationOf(45, Landscape))
        assertEquals(Unknown, deviceOrientationOf(45))
    }

    @Test fun theSettingIsStoredByIdAndAnythingElseIsTheDefault() {
        for (setting in ScreenRotation.entries) assertEquals(setting, ScreenRotation.fromId(setting.id))
        assertEquals(ScreenRotation.FollowPhone, ScreenRotation.fromId(null))
        assertEquals(ScreenRotation.FollowPhone, ScreenRotation.fromId("garbage"))
        assertEquals(ScreenRotation.FollowPhone, ScreenRotation.entries.first())
    }
}
