package com.ks.utility.theme

/**
 * Which of an app's two palettes is in use (specs/plan-theme.md). Mode only, never colours: each
 * app keeps its own light and dark colours and asks [isDark].
 *
 * The rule: three choices, [SYSTEM] (the starting value, follows the OS and changes with it while
 * the app runs), [LIGHT] and [DARK]; a choice applies at once and is remembered per OS user, DEV
 * and PROD each with their own; found under Settings, Appearance, Theme, as three options, never
 * a toggle. The words are the catalogue's `common.theme.*` keys.
 */
enum class ThemeMode(
    /** What the app stores for this choice: `"system"`, `"light"` or `"dark"`. */
    val storedValue: String,
) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark"),
    ;

    /**
     * Whether the app draws its dark palette. [systemIsDark] is what the system says now; a
     * Compose app passes `isSystemInDarkTheme()`, which changes with the OS.
     */
    fun isDark(systemIsDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemIsDark
        LIGHT -> false
        DARK -> true
    }

    companion object {
        /** The mode [stored] names (case and surrounding spaces ignored); [SYSTEM] for a missing or unknown value. */
        fun parse(stored: String?): ThemeMode {
            val value = stored?.trim()?.lowercase()
            return entries.firstOrNull { it.storedValue == value } ?: SYSTEM
        }
    }
}
