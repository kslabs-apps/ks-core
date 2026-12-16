package com.ks.utility.applock

import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager

/** Android's protection for a window that shows private data. */
public object SecureWindow {
    /**
     * Call in `onCreate`, before the content is set:
     * - no screenshots, no screen recording, a blank picture in recents (FLAG_SECURE; Compose dialogs
     *   and menus inherit it from this window);
     * - touches are ignored while another app draws over the window (tapjacking);
     * - autofill services are never offered the window's fields;
     * - on Android 14 and later, accessibility services that are not real accessibility tools
     *   (TalkBack and the like still work) cannot read the screen.
     */
    public fun protect(window: Window) {
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val decor = window.decorView
        decor.filterTouchesWhenObscured = true
        decor.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 34) decor.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
    }
}
