package com.ks.utility.appupdate.ui

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.StateFlow

/** A newer version, as it is shown. */
@Immutable
public data class UpdateNews(
    val version: String,
    /** What is new: plain text, at most 5 lines, or none. */
    val summary: List<String> = emptyList(),
)

/** Where the verified update went. */
public enum class HandedTo { AndroidInstaller, WindowsInstaller, MacDiskImage, MacInPlace }

/** Why an update was not installed. Nothing was changed in any of these. */
public enum class UpdateProblem { Download, Damaged, NotVerified, Open }

/** What the updater is doing, or the result of the last thing it did. */
public sealed interface UpdateStep {
    public data object Idle : UpdateStep
    public data object Checking : UpdateStep
    public data object UpToDate : UpdateStep
    public data object CouldNotCheck : UpdateStep

    /** The servers refuse for now (a rate limit, D73): "Update check is temporarily busy", never a number. */
    public data object Busy : UpdateStep

    /** A DEV build: it is never offered production files, and asks nobody. */
    public data object DevBuild : UpdateStep

    /** [percent] null while the size is not known. */
    public data class Downloading(val percent: Int?) : UpdateStep

    /** Android: this app may not install apps yet. */
    public data object NeedsPermission : UpdateStep
    public data class Handed(val to: HandedTo) : UpdateStep
    public data class Failed(val problem: UpdateProblem, val detail: String = "") : UpdateStep
}

@Immutable
public data class UpdatesState(
    /** The running version. */
    val version: String,
    /** "Check for updates automatically". */
    val automatic: Boolean = false,
    /** The newer version known of; stays until it is installed. */
    val news: UpdateNews? = null,
    val popup: Boolean = false,
    val step: UpdateStep = UpdateStep.Idle,
    /** A version that could not start, after which the previous one was put back (macOS). */
    val rolledBack: String? = null,
    /** Whether "Release notes" can open a browser here (not on a TV). */
    val opensLinks: Boolean = true,
)

/**
 * The updater as the screens see it. The person decides everything: nothing is looked up, with the
 * switch off, until [checkNow], and nothing is downloaded until [install].
 */
public interface AppUpdates {
    public val state: StateFlow<UpdatesState>
    public val lastHandedReason: String? get() = null
    public val rolledBackReason: String? get() = null
    public fun setAutomatic(on: Boolean)
    public fun checkNow()

    /** "Update available": opens the pop-up again. */
    public fun showPopup()

    /** Closes the pop-up and ends a download in progress. */
    public fun notNow()
    public fun install()

    /** Android's "Install unknown apps" for this app; the update goes on when the person comes back. */
    public fun openInstallSettings()
    public fun openReleaseNotes()
    public fun dismissRolledBack()
}
