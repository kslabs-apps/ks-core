package com.ks.utility.appupdate.ui

import com.ks.utility.appupdate.AppUpdate
import com.ks.utility.appupdate.UpdateAnswer
import com.ks.utility.appupdate.UpdateDamaged
import com.ks.utility.appupdate.UpdateEngine
import com.ks.utility.appupdate.UpdateNotVerified
import com.ks.utility.appupdate.UpdateOffer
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
 * Make one, call [onAppOpened] when the first screen is there and, on Android, [onForeground] at every
 * return; show [UpdatesSection] in Settings and [UpdatePopup] at the root.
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

    private val working = AtomicBoolean()

    /** "Not now" during a download: the next piece ends it. */
    @Volatile private var stop = false

    private class Stopped : IOException()

    private fun UpdateOffer.news() = UpdateNews(version, summary)

    private fun step(step: UpdateStep) = flow.update { it.copy(step = step) }

    /** Runs [work] unless something runs already. */
    private fun work(work: () -> Unit) {
        if (!working.compareAndSet(false, true)) return
        scope.launch {
            try {
                work()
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
        }
    }

    private fun rolledBack() {
        val version = system.rolledBack() ?: return
        // A later version runs by now: the old failure is of no interest.
        if (AppUpdate.isNewer(version, engine.currentVersion)) flow.update { it.copy(rolledBack = version) } else system.forgetRolledBack()
    }

    private fun present(offer: UpdateOffer) {
        val busy = isBusy()
        engine.showAtStart = busy
        flow.update { it.copy(news = offer.news(), popup = !busy, step = UpdateStep.Idle) }
    }

    /** Android: the app is in front again, perhaps from the system's settings, where it was allowed to install. */
    public fun onForeground() {
        if (state.value.step == UpdateStep.NeedsPermission && state.value.popup && system.canInstall()) install()
    }

    override fun setAutomatic(on: Boolean) {
        engine.automatic = on
        if (!on) engine.showAtStart = false
        flow.update { it.copy(automatic = on) }
    }

    override fun checkNow() {
        if (engine.isDevBuild) return step(UpdateStep.DevBuild)
        work {
            step(UpdateStep.Checking)
            val answer = engine.checkNow()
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
        work {
            stop = false
            engine.showAtStart = false
            step(UpdateStep.Downloading(null))
            val result = try {
                val update = engine.download(offer, system.downloadDir()) { done, all ->
                    if (stop) throw Stopped()
                    val percent = if (all > 0) (done * 100 / all).toInt().coerceIn(0, 100) else null
                    if ((state.value.step as? UpdateStep.Downloading)?.percent != percent) step(UpdateStep.Downloading(percent))
                }
                if (stop) return@work
                try {
                    UpdateStep.Handed(system.install(update))
                } catch (e: UpdateNotVerified) {
                    throw e
                } catch (e: Exception) {
                    UpdateStep.Failed(UpdateProblem.Open, e.detail())
                }
            } catch (_: Stopped) {
                return@work
            } catch (_: UpdateNotVerified) {
                UpdateStep.Failed(UpdateProblem.NotVerified)
            } catch (_: UpdateDamaged) {
                UpdateStep.Failed(UpdateProblem.Damaged)
            } catch (e: IOException) {
                UpdateStep.Failed(UpdateProblem.Download, e.detail())
            }
            if (!stop) step(result)
        }
    }

    private fun Exception.detail() = message ?: javaClass.simpleName

    override fun openInstallSettings(): Unit = system.openInstallSettings()

    override fun openReleaseNotes() {
        engine.known()?.let { system.openLink(it.notesUrl) }
    }

    override fun dismissRolledBack() {
        system.forgetRolledBack()
        flow.update { it.copy(rolledBack = null) }
    }
}
