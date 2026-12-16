package com.ks.utility.theme

import kotlin.test.Test
import kotlin.test.assertEquals

class ThemeModeTest {
    @Test fun storedValuesGoBothWays() {
        assertEquals(listOf("system", "light", "dark"), ThemeMode.entries.map { it.storedValue })
        for (mode in ThemeMode.entries) assertEquals(mode, ThemeMode.parse(mode.storedValue))
    }

    @Test fun aMissingOrUnknownValueIsTheSystemDefault() {
        for (bad in listOf(null, "", " ", "auto", "Black", "dark mode", "0")) assertEquals(ThemeMode.SYSTEM, ThemeMode.parse(bad), "$bad")
        assertEquals(ThemeMode.DARK, ThemeMode.parse(" DARK "))
    }

    @Test fun isDarkForAllSixCombinations() {
        assertEquals(false, ThemeMode.SYSTEM.isDark(false))
        assertEquals(true, ThemeMode.SYSTEM.isDark(true))
        assertEquals(false, ThemeMode.LIGHT.isDark(false))
        assertEquals(false, ThemeMode.LIGHT.isDark(true))
        assertEquals(true, ThemeMode.DARK.isDark(false))
        assertEquals(true, ThemeMode.DARK.isDark(true))
    }
}

class ThemePreferenceTest {
    @Test fun startsFromWhatIsStoredAndSavesAChoiceAndTellsListeners() {
        var stored: String? = "dark"
        val saves = mutableListOf<String>()
        val p = ThemePreference({ stored }, { stored = it; saves += it })
        assertEquals(ThemeMode.DARK, p.mode)
        val heard = mutableListOf<ThemeMode>()
        val l: (ThemeMode) -> Unit = { heard += it }
        p.addListener(l)
        p.set(ThemeMode.LIGHT)
        p.set(ThemeMode.LIGHT)
        assertEquals(listOf("light"), saves)
        assertEquals(listOf(ThemeMode.LIGHT), heard)
        p.removeListener(l)
        p.set(ThemeMode.SYSTEM)
        assertEquals(listOf(ThemeMode.LIGHT), heard)
        assertEquals("system", stored)
        assertEquals(ThemeMode.SYSTEM, ThemePreference({ null }, {}).mode)
        assertEquals(ThemeMode.SYSTEM, ThemePreference({ "junk" }, {}).mode)
    }
}
