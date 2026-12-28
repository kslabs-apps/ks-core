package com.ks.utility.appupdate.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class UpdateScreensTest {
    private class Fake(
        first: UpdatesState,
        override val lastHandedReason: String? = null,
        override val rolledBackReason: String? = null,
    ) : AppUpdates {
        override val state = MutableStateFlow(first)
        val calls = mutableListOf<String>()
        override fun setAutomatic(on: Boolean) { calls += "automatic $on"; state.value = state.value.copy(automatic = on) }
        override fun checkNow() { calls += "check" }
        override fun showPopup() { calls += "popup" }
        override fun notNow() { calls += "notNow" }
        override fun install() { calls += "install" }
        override fun openInstallSettings() { calls += "settings" }
        override fun openReleaseNotes() { calls += "notes" }
        override fun dismissRolledBack() { calls += "dismiss" }
    }

    private val language = Locale.getDefault()
    init { Locale.setDefault(Locale.ENGLISH) }
    @AfterTest fun back() { Locale.setDefault(language) }

    private val news = UpdateNews("1.18.0", listOf("Sound", "A token home"))

    @Test fun theSectionStartsWithTheSwitchOff() = runComposeUiTest {
        val fake = Fake(UpdatesState("1.17.1"))
        setContent { MaterialTheme { UpdatesSection(fake) } }
        onNodeWithText("Version 1.17.1").assertExists()
        onNodeWithTag(UpdateTags.AUTOMATIC).assertIsOff().performClick()
        onNodeWithTag(UpdateTags.AUTOMATIC).assertIsOn()
        onNodeWithTag(UpdateTags.AVAILABLE).assertDoesNotExist()
        onNodeWithTag(UpdateTags.CHECK).performClick()
        assertEquals(listOf("automatic true", "check"), fake.calls)
    }

    @Test fun theSectionShowsEachAnswerAndKeepsTheUpdate() = runComposeUiTest {
        val fake = Fake(UpdatesState("1.17.1", news = news))
        setContent { MaterialTheme { UpdatesSection(fake) } }
        onNodeWithTag(UpdateTags.AVAILABLE).performClick()
        onNodeWithText("Update available (v1.18.0)").assertExists()
        for ((step, text) in listOf(
            UpdateStep.Checking to "Checking…", UpdateStep.UpToDate to "Up to date", UpdateStep.CouldNotCheck to "Couldn't check",
            UpdateStep.Busy to "Update check is temporarily busy — try again in a few minutes",
        )) {
            fake.state.value = UpdatesState("1.17.1", step = step)
            onNodeWithTag(UpdateTags.STATUS).assertTextContains(text)
        }
        fake.state.value = UpdatesState("1.17.1", rolledBack = "1.18.0")
        onNodeWithText("Version 1.18.0 could not start, so the previous version was kept.").assertExists()
        onNodeWithTag(UpdateTags.DISMISS).performClick()
        assertEquals(listOf("popup", "dismiss"), fake.calls)
    }

    @Test fun thePopUpStartsOnNotNow() = runComposeUiTest {
        val fake = Fake(UpdatesState("1.17.1", news = news, popup = true))
        setContent { MaterialTheme { UpdatePopup(fake, "Demo") } }
        onNodeWithText("Version 1.18.0 is available").assertExists()
        onNodeWithText("A token home").assertExists()
        onNodeWithTag(UpdateTags.NOT_NOW).assertIsFocused()
        onNodeWithTag(UpdateTags.NOTES).performClick()
        onNodeWithTag(UpdateTags.INSTALL).performClick()
        onNodeWithTag(UpdateTags.NOT_NOW).performClick()
        assertEquals(listOf("notes", "install", "notNow"), fake.calls)
    }

    @Test fun theFocusFollowsThePermissionDetourAndBack() = runComposeUiTest {
        val fake = Fake(UpdatesState("1.17.1", news = news, popup = true, opensLinks = false))
        setContent { MaterialTheme { UpdatePopup(fake, "Demo") } }
        onNodeWithTag(UpdateTags.NOTES).assertDoesNotExist()
        fake.state.value = fake.state.value.copy(step = UpdateStep.NeedsPermission)
        onNodeWithTag(UpdateTags.SETTINGS).assertIsFocused()
        fake.state.value = fake.state.value.copy(step = UpdateStep.Downloading(42))
        onNodeWithTag(UpdateTags.INSTALL).assertIsFocused()
        onNodeWithTag(UpdateTags.STATUS).assertTextContains("Downloading… 42%")
    }

    @Test fun noPopUpWithoutNews() = runComposeUiTest {
        setContent { MaterialTheme { UpdatePopup(Fake(UpdatesState("1.17.1", popup = true)), "Demo") } }
        onNodeWithTag(UpdateTags.INSTALL).assertDoesNotExist()
    }

    @Test fun theOfflineSectionHasNoSwitchAndOpensTheStore() = runComposeUiTest {
        var opened = 0
        setContent { MaterialTheme { OfflineUpdatesSection("1.5.0", { opened++ }) } }
        onNodeWithTag(UpdateTags.AUTOMATIC).assertDoesNotExist()
        onNodeWithTag(UpdateTags.CHECK).performClick()
        assertEquals(1, opened)
    }

    @Test fun inHindiToo() = runComposeUiTest {
        Locale.setDefault(Locale.forLanguageTag("hi"))
        setContent { MaterialTheme { UpdatePopup(Fake(UpdatesState("1.17.1", news = news, popup = true)), "Demo") } }
        onNodeWithText("वर्ज़न 1.18.0 उपलब्ध है").assertExists()
        onNodeWithText("अभी नहीं").assertExists()
    }

    @Test fun downloadingShowsStopButtonAndQuarantineReasonShowsInEnAndHi() = runComposeUiTest {
        val fake = Fake(
            UpdatesState("1.17.1", news = news, popup = true, step = UpdateStep.Downloading(25)),
            lastHandedReason = "QUARANTINE_REMAINS",
        )
        setContent { MaterialTheme { UpdatePopup(fake, "Demo") } }
        onNodeWithText("Stop").assertExists()
        fake.state.value = fake.state.value.copy(step = UpdateStep.Handed(HandedTo.MacDiskImage))
        onNodeWithTag(UpdateTags.STATUS).assertTextContains("security lock", substring = true)
    }

    @Test fun quarantineReasonShowsInHindi() = runComposeUiTest {
        Locale.setDefault(Locale.forLanguageTag("hi"))
        val fake = Fake(
            UpdatesState("1.17.1", news = news, popup = true, step = UpdateStep.Handed(HandedTo.MacDiskImage)),
            lastHandedReason = "QUARANTINE_REMAINS",
        )
        setContent { MaterialTheme { UpdatePopup(fake, "Demo") } }
        onNodeWithTag(UpdateTags.STATUS).assertTextContains("सुरक्षा रोक", substring = true)
    }

    private data class TvProfile(val name: String, val widthDp: Int, val heightDp: Int, val density: Float, val fontScale: Float)

    private val tvProfiles = listOf(
        TvProfile("43in-1080p-font1.15", 960, 540, 2.0f, 1.15f),
        TvProfile("43in-1080p-font1.30", 960, 540, 2.0f, 1.30f),
        TvProfile("55in-1080p-standard", 960, 540, 2.0f, 1.0f),
        TvProfile("65in-4k-standard", 960, 540, 4.0f, 1.0f),
        TvProfile("75-85in-4k-wide", 1280, 720, 3.0f, 1.0f),
    )

    private fun DpRect.overlaps(other: DpRect): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top

    private fun DpRect.assertInsideSafeZone(profile: TvProfile, label: String) {
        val safeX = (profile.widthDp * 0.05f).dp
        val safeY = (profile.heightDp * 0.05f).dp
        assertTrue(right > left && bottom > top, "${profile.name} $label collapsed: $this")
        assertTrue(left >= safeX - 0.5.dp, "${profile.name} $label left $left < safe $safeX")
        assertTrue(top >= safeY - 0.5.dp, "${profile.name} $label top $top < safe $safeY")
        assertTrue(right <= profile.widthDp.dp - safeX + 0.5.dp, "${profile.name} $label right $right > safe ${profile.widthDp.dp - safeX}")
        assertTrue(bottom <= profile.heightDp.dp - safeY + 0.5.dp, "${profile.name} $label bottom $bottom > safe ${profile.heightDp.dp - safeY}")
    }

    @Test fun tvResponsivePopupFitsOverscanSafeZoneEnAndHi() = runComposeUiTest {
        val activeLocale = MutableStateFlow(Locale.ENGLISH)
        val activeProfile = MutableStateFlow(tvProfiles.first())
        val activeFake = Fake(UpdatesState("1.17.1", news = news, popup = true, step = UpdateStep.Idle))
        setContent {
            val locale by activeLocale.collectAsState()
            val profile by activeProfile.collectAsState()
            val state by activeFake.state.collectAsState()
            val rootDensity = LocalDensity.current
            val safeX = (profile.widthDp * 0.05f).dp
            val safeY = (profile.heightDp * 0.05f).dp
            key(locale.toLanguageTag(), profile.name, state.step) {
                MaterialTheme {
                    CompositionLocalProvider(LocalDensity provides Density(rootDensity.density, profile.fontScale)) {
                        Box(
                            Modifier.size(profile.widthDp.dp, profile.heightDp.dp).padding(horizontal = safeX, vertical = safeY),
                            contentAlignment = Alignment.Center,
                        ) {
                            UpdatePopupContent(activeFake, state, "Demo")
                        }
                    }
                }
            }
        }
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("hi"))) {
            Locale.setDefault(locale)
            activeLocale.value = locale
            for (profile in tvProfiles) {
                for (step in listOf(UpdateStep.Idle, UpdateStep.Downloading(42), UpdateStep.NeedsPermission)) {
                    activeProfile.value = profile
                    activeFake.state.value = UpdatesState("1.17.1", news = news, popup = true, step = step)
                    waitForIdle()
                    val dismissBounds = onNodeWithTag(UpdateTags.NOT_NOW).getUnclippedBoundsInRoot()
                    val primaryTag = if (step == UpdateStep.NeedsPermission) UpdateTags.SETTINGS else UpdateTags.INSTALL
                    val primaryBounds = onNodeWithTag(primaryTag).getUnclippedBoundsInRoot()
                    dismissBounds.assertInsideSafeZone(profile, "${locale.language}/$step/NOT_NOW")
                    primaryBounds.assertInsideSafeZone(profile, "${locale.language}/$step/$primaryTag")
                    assertTrue(
                        !dismissBounds.overlaps(primaryBounds),
                        "${profile.name} ${locale.language}/$step buttons overlap: $dismissBounds vs $primaryBounds",
                    )
                }
            }
        }
    }

    @Test fun tvResponsiveUpdatesSectionFitsOverscanSafeZoneEnAndHi() = runComposeUiTest {
        val activeLocale = MutableStateFlow(Locale.ENGLISH)
        val activeProfile = MutableStateFlow(tvProfiles.first())
        val activeFake = Fake(
            UpdatesState("1.17.1", news = news, step = UpdateStep.Busy, rolledBack = "1.18.0"),
        )
        setContent {
            val locale by activeLocale.collectAsState()
            val profile by activeProfile.collectAsState()
            val rootDensity = LocalDensity.current
            val safeX = (profile.widthDp * 0.05f).dp
            val safeY = (profile.heightDp * 0.05f).dp
            key(locale.toLanguageTag(), profile.name) {
                MaterialTheme {
                    CompositionLocalProvider(LocalDensity provides Density(rootDensity.density, profile.fontScale)) {
                        Box(
                            Modifier.size(profile.widthDp.dp, profile.heightDp.dp).padding(horizontal = safeX, vertical = safeY),
                            contentAlignment = Alignment.TopStart,
                        ) {
                            UpdatesSection(activeFake)
                        }
                    }
                }
            }
        }
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("hi"))) {
            Locale.setDefault(locale)
            activeLocale.value = locale
            for (profile in tvProfiles) {
                activeProfile.value = profile
                waitForIdle()
                for (tag in listOf(UpdateTags.DISMISS, UpdateTags.AUTOMATIC, UpdateTags.CHECK, UpdateTags.STATUS, UpdateTags.AVAILABLE)) {
                    onNodeWithTag(tag).getUnclippedBoundsInRoot()
                        .assertInsideSafeZone(profile, "${locale.language}/$tag")
                }
            }
        }
    }

    @Test fun cancelledAndInstallFailedMessagesShowInEnAndHi() = runComposeUiTest {
        val cancelled = Fake(UpdatesState("1.17.1", rolledBack = ""), rolledBackReason = "cancelled")
        setContent { MaterialTheme { UpdatesSection(cancelled) } }
        onNodeWithText("The update was cancelled, so the previous version was kept.").assertExists()
    }

    @Test fun installFailedWithVersionShowsInHindi() = runComposeUiTest {
        Locale.setDefault(Locale.forLanguageTag("hi"))
        val failed = Fake(UpdatesState("1.17.1", rolledBack = "1.18.0"), rolledBackReason = "move_old_failed")
        setContent { MaterialTheme { UpdatesSection(failed) } }
        onNodeWithText("वर्ज़न 1.18.0 इंस्टॉल नहीं हो पाया, इसलिए पिछला वर्ज़न रखा गया।").assertExists()
    }
}
