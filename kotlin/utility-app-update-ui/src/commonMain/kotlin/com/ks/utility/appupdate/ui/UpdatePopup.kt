package com.ks.utility.appupdate.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.ks.utility.appupdate.ui.resources.Res
import com.ks.utility.appupdate.ui.resources.common_app_update_allow_install_button
import com.ks.utility.appupdate.ui.resources.common_app_update_damaged
import com.ks.utility.appupdate.ui.resources.common_app_update_download_failed
import com.ks.utility.appupdate.ui.resources.common_app_update_install
import com.ks.utility.appupdate.ui.resources.common_app_update_installing
import com.ks.utility.appupdate.ui.resources.common_app_update_not_now
import com.ks.utility.appupdate.ui.resources.common_app_update_open_failed
import com.ks.utility.appupdate.ui.resources.common_app_update_opened_android
import com.ks.utility.appupdate.ui.resources.common_app_update_opened_mac_closes
import com.ks.utility.appupdate.ui.resources.common_app_update_opened_windows
import com.ks.utility.appupdate.ui.resources.common_app_update_popup_title
import com.ks.utility.appupdate.ui.resources.common_app_update_progress
import com.ks.utility.appupdate.ui.resources.common_app_update_refused
import com.ks.utility.appupdate.ui.resources.common_app_update_release_notes
import com.ks.utility.appupdate.ui.resources.common_app_update_stop
import com.ks.utility.appupdate.ui.resources.common_app_update_whats_new
import com.ks.utility.appupdate.ui.resources.common_app_update_why_cannot_check
import com.ks.utility.appupdate.ui.resources.common_app_update_why_dev_build
import com.ks.utility.appupdate.ui.resources.common_app_update_why_disk_image
import com.ks.utility.appupdate.ui.resources.common_app_update_why_not_packaged
import com.ks.utility.appupdate.ui.resources.common_app_update_why_not_writable
import com.ks.utility.appupdate.ui.resources.common_app_update_why_quarantine_remains
import com.ks.utility.appupdate.ui.resources.common_app_update_why_translocated
import com.ks.utility.appupdate.ui.resources.update_allow_install
import org.jetbrains.compose.resources.stringResource

/**
 * "Version X is available", over whatever the app shows. Draws nothing until there is something to
 * say. [appName] is the app's name as people see it.
 */
@Composable
public fun UpdatePopup(updates: AppUpdates, appName: String) {
    val state by updates.state.collectAsState()
    if (state.popup && state.news != null) {
        Dialog(onDismissRequest = updates::notNow) { UpdatePopupContent(updates, state, appName) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UpdatePopupContent(updates: AppUpdates, state: UpdatesState, appName: String) {
    val news = state.news ?: return
    val notNow = remember { FocusRequester() }
    val install = remember { FocusRequester() }
    val asksPermission = state.step == UpdateStep.NeedsPermission
    // Starts on "Not now", so a stray press of the remote never installs. After the detour to the system's
    // settings (or when it ends in a problem) it is on the button that goes on.
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { (if (state.step == UpdateStep.Idle) notNow else install).requestFocus() }
    }
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
        Column(Modifier.widthIn(min = 280.dp, max = 480.dp).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(Res.string.common_app_update_popup_title, news.version),
                    style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() },
                )
                if (news.summary.isNotEmpty()) {
                    Text(stringResource(Res.string.common_app_update_whats_new), style = MaterialTheme.typography.titleSmall)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (line in news.summary) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("•", style = MaterialTheme.typography.bodyMedium)
                                Text(line, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                if (state.opensLinks) {
                    QuietButton(stringResource(Res.string.common_app_update_release_notes) + " ↗", UpdateTags.NOTES, updates::openReleaseNotes)
                }
                popupText(state.step, appName, updates.lastHandedReason)?.let {
                    Text(
                        it, style = MaterialTheme.typography.bodyMedium,
                        color = if (state.step is UpdateStep.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        // Read out once per kind of step, not at every percent.
                        modifier = Modifier.testTag(UpdateTags.STATUS).semantics {
                            if (state.step !is UpdateStep.Downloading) liveRegion = LiveRegionMode.Polite
                        },
                    )
                }
                (state.step as? UpdateStep.Downloading)?.let { step ->
                    if (step.percent == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(progress = { step.percent / 100f }, modifier = Modifier.fillMaxWidth())
                }
            }
            FlowRow(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val dismissLabel = if (state.step is UpdateStep.Downloading) {
                    stringResource(Res.string.common_app_update_stop)
                } else {
                    stringResource(Res.string.common_app_update_not_now)
                }
                OutlineButton(dismissLabel, UpdateTags.NOT_NOW, Modifier.focusRequester(notNow), updates::notNow)
                // One button that stays, so the remote's focus stays too.
                if (asksPermission) {
                    MainButton(
                        stringResource(Res.string.common_app_update_allow_install_button), UpdateTags.SETTINGS,
                        Modifier.focusRequester(install), updates::openInstallSettings,
                    )
                } else {
                    MainButton(stringResource(Res.string.common_app_update_install), UpdateTags.INSTALL, Modifier.focusRequester(install), updates::install)
                }
            }
        }
    }
    LaunchedEffect(asksPermission) {
        // The button changed between "Install" and "Open system settings" under the person's finger.
        if (state.step != UpdateStep.Idle) {
            withFrameNanos { }
            runCatching { install.requestFocus() }
        }
    }
}

@Composable
private fun popupText(step: UpdateStep, appName: String, handedReason: String?): String? = when (step) {
    is UpdateStep.Downloading ->
        step.percent?.let { stringResource(Res.string.common_app_update_progress, it.toString()) }
            ?: stringResource(Res.string.common_app_update_progress, "0")
    UpdateStep.NeedsPermission -> stringResource(Res.string.update_allow_install)
    is UpdateStep.Handed -> when (step.to) {
        HandedTo.AndroidInstaller -> stringResource(Res.string.common_app_update_opened_android)
        HandedTo.WindowsInstaller -> stringResource(Res.string.common_app_update_opened_windows)
        HandedTo.MacDiskImage -> {
            val base = stringResource(Res.string.common_app_update_opened_mac_closes, appName)
            val why = handedReasonText(handedReason)
            if (why != null) "$base\n$why" else base
        }
        HandedTo.MacInPlace -> stringResource(Res.string.common_app_update_installing, appName)
    }
    is UpdateStep.Failed -> when (step.problem) {
        UpdateProblem.Download -> stringResource(Res.string.common_app_update_download_failed, step.detail)
        UpdateProblem.Damaged -> stringResource(Res.string.common_app_update_damaged)
        UpdateProblem.NotVerified -> stringResource(Res.string.common_app_update_refused)
        UpdateProblem.Open -> stringResource(Res.string.common_app_update_open_failed, step.detail)
    }
    else -> null
}

@Composable
private fun handedReasonText(reason: String?): String? = when (reason) {
    "QUARANTINE_REMAINS" -> stringResource(Res.string.common_app_update_why_quarantine_remains)
    "NOT_WRITABLE" -> stringResource(Res.string.common_app_update_why_not_writable)
    "TRANSLOCATED" -> stringResource(Res.string.common_app_update_why_translocated)
    "DISK_IMAGE" -> stringResource(Res.string.common_app_update_why_disk_image)
    "NOT_PACKAGED" -> stringResource(Res.string.common_app_update_why_not_packaged)
    "CANNOT_CHECK" -> stringResource(Res.string.common_app_update_why_cannot_check)
    "DEV_BUILD" -> stringResource(Res.string.common_app_update_why_dev_build)
    else -> null
}
