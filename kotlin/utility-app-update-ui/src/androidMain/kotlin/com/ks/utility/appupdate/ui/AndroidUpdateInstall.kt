package com.ks.utility.appupdate.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.core.content.FileProvider
import com.ks.utility.appupdate.VerifiedUpdate
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * Android and Google TV: the verified APK goes to the system's installer, which asks the person and
 * refuses a file that is not signed by the app's own key.
 *
 * The app's manifest (never the one of a Google Play build) needs `INTERNET`,
 * `REQUEST_INSTALL_PACKAGES`, and a `FileProvider` with the authority `<application id>.updates` whose
 * paths hold `<cache-path name="update" path="update/" />`.
 *
 * It keeps the application, never an activity: [attach] names the screen the system's windows open from.
 */
public class AndroidUpdateInstall(context: Context) : UpdateInstall {
    private val app = context.applicationContext
    @Volatile private var screen = WeakReference<Activity>(null)
    @Volatile private var foreground = true
    private val started: MutableSet<Activity> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    @Volatile private var foregroundListener: (() -> Unit)? = null

    internal val lifecycleCallbacks: Application.ActivityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

        override fun onActivityStarted(activity: Activity) {
            markStarted(activity)
        }

        override fun onActivityResumed(activity: Activity) {
            markStarted(activity)
        }

        override fun onActivityPaused(activity: Activity) {}

        override fun onActivityStopped(activity: Activity) {
            started.remove(activity)
            if (started.isEmpty()) foreground = false
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

        override fun onActivityDestroyed(activity: Activity) {
            started.remove(activity)
        }

        private fun markStarted(activity: Activity) {
            screen = WeakReference(activity)
            val wasBackground = !foreground
            started.add(activity)
            foreground = true
            if (wasBackground) foregroundListener?.invoke()
        }
    }

    init {
        (app as? Application)?.registerActivityLifecycleCallbacks(lifecycleCallbacks)
    }

    override fun setForegroundListener(onForeground: () -> Unit) {
        foregroundListener = onForeground
    }

    /** [activity] is in front: call it in `onCreate`. */
    public fun attach(activity: Activity) {
        screen = WeakReference(activity)
        foreground = !activity.isFinishing && !activity.isDestroyed
    }

    /** The app returned to the foreground. */
    public fun onForeground() {
        foreground = true
    }

    /** The app moved to the background; any finished download waits until [onForeground]. */
    public fun onBackground() {
        foreground = false
    }

    override fun isInForeground(): Boolean {
        val current = screen.get()
        return foreground && (current == null || (!current.isFinishing && !current.isDestroyed))
    }

    private fun start(intent: Intent) {
        val from = screen.get()?.takeUnless { it.isFinishing || it.isDestroyed }
        if (from != null) from.startActivity(intent) else app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun downloadDir(): File = File(app.cacheDir, "update")

    override fun canInstall(): Boolean = app.packageManager.canRequestPackageInstalls()

    override fun openInstallSettings() {
        val own = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
        // Some TVs have only the list of all apps.
        runCatching { start(own) }.recoverCatching { start(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)) }
            .recoverCatching { start(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
    }

    override fun install(update: VerifiedUpdate): HandedTo {
        if (!update.file.isFile) throw IOException("The downloaded update file is no longer available")
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", update.file)
        start(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return HandedTo.AndroidInstaller
    }

    /** A TV has no browser. */
    override val opensLinks: Boolean = !app.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    override fun openLink(url: String) {
        runCatching { start(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }
}
