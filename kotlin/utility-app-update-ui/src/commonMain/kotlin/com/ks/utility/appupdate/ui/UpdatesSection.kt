package com.ks.utility.appupdate.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ks.utility.appupdate.ui.resources.Res
import com.ks.utility.appupdate.ui.resources.common_app_update_auto
import com.ks.utility.appupdate.ui.resources.common_app_update_auto_hint
import com.ks.utility.appupdate.ui.resources.common_app_update_available_short
import com.ks.utility.appupdate.ui.resources.common_app_update_check_button
import com.ks.utility.appupdate.ui.resources.common_app_update_checking
import com.ks.utility.appupdate.ui.resources.common_app_update_check_busy
import com.ks.utility.appupdate.ui.resources.common_app_update_could_not_check
import com.ks.utility.appupdate.ui.resources.common_app_update_dismiss
import com.ks.utility.appupdate.ui.resources.common_app_update_install_cancelled_kept
import com.ks.utility.appupdate.ui.resources.common_app_update_install_failed_kept
import com.ks.utility.appupdate.ui.resources.common_app_update_rolled_back
import com.ks.utility.appupdate.ui.resources.common_app_update_store_hint
import com.ks.utility.appupdate.ui.resources.common_app_update_title
import com.ks.utility.appupdate.ui.resources.common_app_update_up_to_date_short
import com.ks.utility.appupdate.ui.resources.common_app_update_update_install_failed_kept
import com.ks.utility.appupdate.ui.resources.common_app_update_version
import com.ks.utility.appupdate.ui.resources.update_dev_build
import org.jetbrains.compose.resources.stringResource

/** Names of the controls, for an app's own tests. */
public object UpdateTags {
    public const val AUTOMATIC: String = "ks-update-automatic"
    public const val CHECK: String = "ks-update-check"
    public const val AVAILABLE: String = "ks-update-available"
    public const val STATUS: String = "ks-update-status"
    public const val NOT_NOW: String = "ks-update-not-now"
    public const val INSTALL: String = "ks-update-install"
    public const val NOTES: String = "ks-update-notes"
    public const val SETTINGS: String = "ks-update-settings"
    public const val DISMISS: String = "ks-update-dismiss"
}

/**
 * Settings, Updates. Put [UpdatePopup] at the root of the app as well: "Check for updates" and
 * "Update available" open it.
 */
@Composable
public fun UpdatesSection(updates: AppUpdates, modifier: Modifier = Modifier) {
    val state by updates.state.collectAsState()
    // An answer that appears below the visible part of Settings is scrolled into view.
    val answer = remember { BringIntoViewRequester() }
    LaunchedEffect(state.step) {
        if (state.step != UpdateStep.Idle) {
            withFrameNanos { }
            answer.bringIntoView()
        }
    }
    SectionFrame(state.version, modifier) {
        state.rolledBack?.let { version ->
            Text(rolledBackText(version, updates.rolledBackReason), style = MaterialTheme.typography.bodyMedium)
            QuietButton(stringResource(Res.string.common_app_update_dismiss), UpdateTags.DISMISS, updates::dismissRolledBack)
        }
        AutomaticSwitch(state.automatic, updates::setAutomatic)
        // Never disabled: a disabled button loses the remote's focus (JP-022). A press during a check does nothing.
        OutlineButton(stringResource(Res.string.common_app_update_check_button), UpdateTags.CHECK, onClick = updates::checkNow)
        Column(Modifier.bringIntoViewRequester(answer)) {
            sectionText(state.step)?.let {
                Text(
                    it, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag(UpdateTags.STATUS).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            val news = state.news
            if (news != null && state.step != UpdateStep.Checking) {
                QuietButton(stringResource(Res.string.common_app_update_available_short, news.version), UpdateTags.AVAILABLE, updates::showPopup)
            }
        }
    }
}

/**
 * Settings, Updates, for an app that never goes online: "Check for updates" opens the store's page in
 * the browser ([onOpenStore]). No switch, no pop-up, and no request from the app.
 */
@Composable
public fun OfflineUpdatesSection(version: String, onOpenStore: () -> Unit, modifier: Modifier = Modifier) {
    SectionFrame(version, modifier) {
        OutlineButton(stringResource(Res.string.common_app_update_check_button), UpdateTags.CHECK, onClick = onOpenStore)
        Text(
            stringResource(Res.string.common_app_update_store_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionFrame(version: String, modifier: Modifier, content: @Composable () -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(Res.string.common_app_update_title), style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() },
        )
        Text(stringResource(Res.string.common_app_update_version, version), style = MaterialTheme.typography.bodyMedium)
        content()
    }
}

/** The whole row is the switch, so the remote has one large target. */
@Composable
private fun AutomaticSwitch(on: Boolean, onChange: (Boolean) -> Unit) {
    val touches = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth().focusBorder(touches)
            .toggleable(on, interactionSource = touches, indication = null, role = Role.Switch, onValueChange = onChange)
            .testTag(UpdateTags.AUTOMATIC).heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(Res.string.common_app_update_auto), style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(Res.string.common_app_update_auto_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = null)
    }
}

@Composable
private fun rolledBackText(version: String, reason: String?): String = when (reason) {
    "cancelled" -> stringResource(Res.string.common_app_update_install_cancelled_kept)
    "app_still_running", "move_old_failed", "move_new_failed", "failed" ->
        if (version.isNotEmpty()) stringResource(Res.string.common_app_update_install_failed_kept, version)
        else stringResource(Res.string.common_app_update_update_install_failed_kept)
    else ->
        if (version.isNotEmpty()) stringResource(Res.string.common_app_update_rolled_back, version)
        else stringResource(Res.string.common_app_update_update_install_failed_kept)
}

@Composable
private fun sectionText(step: UpdateStep): String? = when (step) {
    UpdateStep.Checking -> stringResource(Res.string.common_app_update_checking)
    UpdateStep.UpToDate -> stringResource(Res.string.common_app_update_up_to_date_short)
    UpdateStep.CouldNotCheck -> stringResource(Res.string.common_app_update_could_not_check)
    UpdateStep.Busy -> stringResource(Res.string.common_app_update_check_busy)
    UpdateStep.DevBuild -> stringResource(Res.string.update_dev_build)
    else -> null // the pop-up shows the rest
}

/** A focused control wears a border that can be seen across a room. */
@Composable
internal fun Modifier.focusBorder(touches: MutableInteractionSource): Modifier {
    val focused by touches.collectIsFocusedAsState()
    return border(BorderStroke(2.dp, if (focused) MaterialTheme.colorScheme.onSurface else Color.Transparent), RoundedCornerShape(8.dp))
}

@Composable
internal fun OutlineButton(text: String, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val touches = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick, modifier.focusBorder(touches).heightIn(min = 48.dp).testTag(tag),
        shape = RoundedCornerShape(8.dp), interactionSource = touches,
    ) { Text(text) }
}

@Composable
internal fun MainButton(text: String, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val touches = remember { MutableInteractionSource() }
    Button(
        onClick, modifier.focusBorder(touches).heightIn(min = 48.dp).testTag(tag),
        shape = RoundedCornerShape(8.dp), interactionSource = touches,
    ) { Text(text) }
}

@Composable
internal fun QuietButton(text: String, tag: String, onClick: () -> Unit) {
    val touches = remember { MutableInteractionSource() }
    TextButton(
        onClick, Modifier.focusBorder(touches).heightIn(min = 48.dp).testTag(tag),
        shape = RoundedCornerShape(8.dp), interactionSource = touches,
    ) { Text(text) }
}
