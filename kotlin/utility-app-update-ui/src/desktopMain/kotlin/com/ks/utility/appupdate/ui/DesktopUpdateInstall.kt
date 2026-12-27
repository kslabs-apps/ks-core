package com.ks.utility.appupdate.ui

import com.ks.utility.appupdate.DesktopInstaller
import com.ks.utility.appupdate.UpdateConfirm
import com.ks.utility.appupdate.UpdateNotVerified
import com.ks.utility.appupdate.VerifiedUpdate
import java.awt.Desktop
import java.io.File
import java.net.URI

/**
 * macOS and Windows. A Mac app is replaced in place and opened again, and the previous version comes
 * back when the new one does not start: the app calls `UpdateConfirm.onStart()` first thing in `main`
 * and `UpdateConfirm.confirmStartup()` when its window is drawn. On Windows the app quits and the
 * installer opens with its own window.
 */
public class DesktopUpdateInstall(
    private val bundleId: String,
    private val currentVersion: String,
    private val dir: File,
    private val installer: DesktopInstaller,
) : UpdateInstall {
    @Volatile private var handedReason: String? = null

    override fun downloadDir(): File = dir

    override fun lastHandedReason(): String? = handedReason

    override fun install(update: VerifiedUpdate): HandedTo {
        handedReason = null
        val result = try {
            // The person has asked for this version, also when it was rolled back before.
            installer.install(update.file, update.sums, update.signature, DesktopInstaller.Trust(bundleId, currentVersion), retryFailed = true)
        } catch (e: DesktopInstaller.RefusedException) {
            throw UpdateNotVerified(e.message.orEmpty())
        }
        return when (result) {
            DesktopInstaller.Installation.Installing -> HandedTo.MacInPlace
            is DesktopInstaller.Installation.Handed -> {
                handedReason = result.why.name
                when (result.how) {
                    DesktopInstaller.Opened.MAC -> HandedTo.MacDiskImage
                    DesktopInstaller.Opened.WINDOWS -> HandedTo.WindowsInstaller
                }
            }
        }
    }

    override fun openLink(url: String) {
        runCatching { Desktop.getDesktop().browse(URI(url)) }
    }

    override fun rolledBack(): String? =
        UpdateConfirm.failedUpdate(bundleId)?.version ?: UpdateConfirm.failedInstall(bundleId)?.version

    override fun rolledBackReason(): String? =
        if (UpdateConfirm.failedUpdate(bundleId) != null) {
            UpdateConfirm.failedUpdateReason(bundleId)
        } else {
            UpdateConfirm.failedInstall(bundleId)?.reason
        }

    override fun forgetRolledBack() {
        UpdateConfirm.clearFailedUpdate(bundleId)
        UpdateConfirm.clearFailedInstall(bundleId)
    }
}
