package com.ks.utility.appupdate.ui

import com.ks.utility.appupdate.AppUpdate
import com.ks.utility.appupdate.Sha256
import com.ks.utility.appupdate.UpdateAnswer
import com.ks.utility.appupdate.UpdateCancelled
import com.ks.utility.appupdate.UpdateDamaged
import com.ks.utility.appupdate.UpdateEngine
import com.ks.utility.appupdate.UpdateNotVerified
import com.ks.utility.appupdate.UpdateOffer
import com.ks.utility.appupdate.UpdateSignature
import com.ks.utility.appupdate.VerifiedUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The updater of one app, for the whole life of its process (specs/app-update.md, decision D67).
 * Make one, call [onAppOpened] when the first screen is there and, on Android, [onBackground] /
 * [onForeground] as the app leaves and returns; show [UpdatesSection] in Settings and [UpdatePopup]
 * at the root.
 *
 * Everything runs in [scope], one thing at a time; a press while something runs does nothing.
 */
public class SharedAppUpdates(
    private val engine: UpdateEngine,
    private val system: UpdateInstall,
    /** True while the person must not be interrupted: playback, a game, a running task. Asked from a background thread. */
    private val isBusy: () -> Boolean = { false },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AppUpdates {
    private val flow = MutableStateFlow(
        UpdatesState(engine.currentVersion, engine.automatic && !engine.isDevBuild, engine.known()?.news(), opensLinks = system.opensLinks),
    )
    override val state: StateFlow<UpdatesState> = flow.asStateFlow()

    @Volatile private var handedReason: String? = null
    override val lastHandedReason: String? get() = handedReason

    @Volatile private var rolledBackReasonValue: String? = null
    override val rolledBackReason: String? get() = rolledBackReasonValue

    init {
        system.setForegroundListener { onForeground() }
    }

    private val working = AtomicBoolean()

    /** "Not now" / Stop during a download: ends the download and keeps partial bytes for resume. */
    @Volatile private var stop = false

    /** Whether the app is currently visible to the person. */
    @Volatile private var inForeground = true

    /** A verified update whose installer launch was deferred while the app was in the background or waiting for permission. */
    @Volatile private var pendingInstall: PendingInstall? = null

    private data class PendingInstall(val offer: UpdateOffer, val update: VerifiedUpdate, val expectedSha256: String?)

    private fun UpdateOffer.news() = UpdateNews(version, summary)

    private fun step(step: UpdateStep) = flow.update { it.copy(step = step) }

    /** Runs [work] unless something runs already. */
    private fun work(work: () -> Unit) {
        if (!working.compareAndSet(false, true)) return
        scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } finally {
                working.set(false)
            }
        }
    }

    /**
     * The app was opened and its first screen is drawn: at each start of the program and, on Android,
     * each time its screen is opened anew (not after a rotation), because Android keeps the process.
     * With the switch on it asks once if a check is due; the pop-up comes only if the app is not busy,
     * else at the next start.
     */
    public fun onAppOpened() {
        work {
            try {
                AppUpdate.removeInstalledDownloads(system.downloadDir(), engine.currentVersion)
                rolledBack()
                if (engine.isDevBuild) return@work
                val known = engine.known()
                if (known != null && engine.showAtStart) {
                    present(known)
                } else {
                    engine.showAtStart = false
                    (engine.checkAutomatically() as? UpdateAnswer.Available)?.let { present(it.offer) }
                }
                flow.update { it.copy(news = engine.known()?.news()) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never crash app startup because of an updater error.
            }
        }
    }

    private fun rolledBack() {
        val version = system.rolledBack() ?: return
        val reason = system.rolledBackReason()
        // Empty version (e.g. a Windows failed-install.json without version) is still shown once.
        if (version.isEmpty() || AppUpdate.isNewer(version, engine.currentVersion)) {
            rolledBackReasonValue = reason
            flow.update { it.copy(rolledBack = version) }
        } else {
            system.forgetRolledBack()
        }
    }

    private fun present(offer: UpdateOffer) {
        val busy = isBusy()
        engine.showAtStart = busy
        flow.update { it.copy(news = offer.news(), popup = !busy, step = UpdateStep.Idle) }
    }

    /** Android: the app moved to the background; a finished download waits until [onForeground]. */
    public fun onBackground() {
        inForeground = false
    }

    /**
     * Android: the app is in front again, perhaps from the system's settings where it was allowed to
     * install, or after leaving during a download. Verifies any cached APK still exists and matches its
     * SHA-256 (re-downloading cleanly if Android evicted it).
     */
    public fun onForeground() {
        inForeground = true
        val pending = pendingInstall
        val permissionResumed = state.value.step == UpdateStep.NeedsPermission && state.value.popup && system.canInstall()
        if (pending != null) {
            work { resumePending(pending) }
        } else if (permissionResumed) {
            install()
        }
    }

    private fun resumePending(pending: PendingInstall) {
        if (!system.canInstall()) {
            engine.showAtStart = true
            step(UpdateStep.NeedsPermission)
            return
        }
        val intact = pending.update.file.isFile && pending.expectedSha256 != null &&
            runCatching { Sha256.matches(Sha256.hex(pending.update.file), pending.expectedSha256) }.getOrDefault(false)
        pendingInstall = null
        if (intact) {
            stop = false
            engine.showAtStart = false
            handedReason = null
            val result = launchSystemInstaller(pending.update)
            if (!stop) step(result)
        } else {
            pending.update.file.delete()
            runDownloadAndInstall(pending.offer)
        }
    }

    override fun setAutomatic(on: Boolean) {
        engine.automatic = on
        if (!on) engine.showAtStart = false
        flow.update { it.copy(automatic = on) }
    }

    override fun checkNow() {
        if (engine.isDevBuild) return step(UpdateStep.DevBuild)
        work {
            handedReason = null
            step(UpdateStep.Checking)
            val answer = try {
                engine.checkNow()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                UpdateAnswer.CouldNotCheck
            }
            flow.update {
                when (answer) {
                    is UpdateAnswer.Available -> it.copy(news = answer.offer.news(), popup = true, step = UpdateStep.Idle)
                    UpdateAnswer.UpToDate -> it.copy(news = null, step = UpdateStep.UpToDate)
                    UpdateAnswer.CouldNotCheck -> it.copy(step = UpdateStep.CouldNotCheck)
                    is UpdateAnswer.Busy -> it.copy(step = UpdateStep.Busy)
                }
            }
        }
    }

    override fun showPopup() {
        flow.update { if (it.news == null) it else it.copy(popup = true, step = if (it.step is UpdateStep.Downloading) it.step else UpdateStep.Idle) }
    }

    override fun notNow() {
        stop = true
        pendingInstall = null
        handedReason = null
        engine.showAtStart = false
        flow.update { it.copy(popup = false, step = UpdateStep.Idle) }
    }

    override fun install() {
        val offer = engine.known() ?: return
        if (!system.canInstall()) {
            // Android may end the app when the permission is given: the pop-up is then there at the next start.
            engine.showAtStart = true
            return step(UpdateStep.NeedsPermission)
        }
        work { runDownloadAndInstall(offer) }
    }

    private fun runDownloadAndInstall(offer: UpdateOffer) {
        stop = false
        pendingInstall = null
        handedReason = null
        engine.showAtStart = false
        step(UpdateStep.Downloading(null))
        val result = try {
            val update = engine.download(offer, system.downloadDir(), isCancelled = { stop }) { done, all ->
                if (stop) throw UpdateCancelled()
                val percent = if (all > 0) (done * 100 / all).toInt().coerceIn(0, 100) else null
                if ((state.value.step as? UpdateStep.Downloading)?.percent != percent) step(UpdateStep.Downloading(percent))
            }
            if (stop) return
            if (!inForeground || !system.isInForeground()) {
                pendingInstall = PendingInstall(offer, update, UpdateSignature.checksum(update.sums, offer.asset))
                engine.showAtStart = true
                UpdateStep.Idle
            } else {
                launchSystemInstaller(update)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: UpdateCancelled) {
            return
        } catch (_: UpdateNotVerified) {
            UpdateStep.Failed(UpdateProblem.NotVerified)
        } catch (_: UpdateDamaged) {
            UpdateStep.Failed(UpdateProblem.Damaged)
        } catch (e: IOException) {
            UpdateStep.Failed(UpdateProblem.Download, e.detail())
        } catch (e: Exception) {
            UpdateStep.Failed(UpdateProblem.Download, e.detail())
        }
        if (!stop) step(result)
    }

    private fun launchSystemInstaller(update: VerifiedUpdate): UpdateStep = try {
        val target = system.install(update)
        handedReason = system.lastHandedReason()
        UpdateStep.Handed(target)
    } catch (e: CancellationException) {
        throw e
    } catch (_: UpdateNotVerified) {
        UpdateStep.Failed(UpdateProblem.NotVerified)
    } catch (e: Exception) {
        UpdateStep.Failed(UpdateProblem.Open, e.detail())
    }

    private fun Exception.detail() = message ?: javaClass.simpleName

    override fun openInstallSettings(): Unit = system.openInstallSettings()

    override fun openReleaseNotes() {
        engine.known()?.let { system.openLink(it.notesUrl) }
    }

    override fun dismissRolledBack() {
        system.forgetRolledBack()
        rolledBackReasonValue = null
        flow.update { it.copy(rolledBack = null) }
    }
}
