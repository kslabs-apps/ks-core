package com.ks.utility.appupdate.ui

import com.ks.utility.appupdate.VerifiedUpdate
import java.io.File

/** The system's part of an update: where it is kept and how the verified file is installed. */
public interface UpdateInstall {
    /** A folder of the app's own, emptied before each download. */
    public fun downloadDir(): File

    /** False when the system does not let this app install files yet (Android). */
    public fun canInstall(): Boolean = true
    public fun openInstallSettings() {}

    /** False while the app is in the background, so the installer waits until the person returns. */
    public fun isInForeground(): Boolean = true

    /** Why the last update was handed to the system instead of installed in place (e.g. `QUARANTINE_REMAINS`). */
    public fun lastHandedReason(): String? = null

    /** Installs [update] or hands it to the system's installer. Blocks; throws when neither worked. */
    public fun install(update: VerifiedUpdate): HandedTo

    /** Opens [url] in the browser. */
    public fun openLink(url: String)
    public val opensLinks: Boolean get() = true

    /** The version that was rolled back because it could not start (macOS). */
    public fun rolledBack(): String? = null
    public fun forgetRolledBack() {}
}
