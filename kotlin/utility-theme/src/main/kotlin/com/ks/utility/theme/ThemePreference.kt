package com.ks.utility.theme

/**
 * The remembered theme choice (specs/plan-theme.md). The app gives where it is kept: [load]
 * reads the stored text (null when none) and [save] writes it; DEV and PROD, and each OS user,
 * keep their own by the app's own storage. No interface: the app builds the control.
 */
class ThemePreference(private val load: () -> String?, private val save: (String) -> Unit) {
    private val listeners = mutableListOf<(ThemeMode) -> Unit>()

    /** The current choice; [ThemeMode.SYSTEM] until one is made. */
    var mode: ThemeMode = ThemeMode.parse(load())
        private set

    /** Applies [mode] at once, saves it and tells the listeners (once, and only when it changed). */
    fun set(mode: ThemeMode) {
        if (mode == this.mode) return
        this.mode = mode
        save(mode.storedValue)
        for (l in listeners.toList()) l(mode)
    }

    fun addListener(listener: (ThemeMode) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (ThemeMode) -> Unit) {
        listeners -= listener
    }
}
