package com.ks.utility.playbackui.ui

import java.util.Locale

/** Matroska's older three-letter codes, which Java does not name. */
private val BIBLIOGRAPHIC = mapOf(
    "chi" to "zh", "cze" to "cs", "dut" to "nl", "fre" to "fr", "ger" to "de", "gre" to "el", "ice" to "is",
    "may" to "ms", "per" to "fa", "rum" to "ro", "slo" to "sk", "wel" to "cy", "baq" to "eu", "arm" to "hy",
)

internal actual fun languageName(code: String): String {
    val tag = BIBLIOGRAPHIC[code.lowercase()] ?: code
    val name = Locale.forLanguageTag(tag.replace('_', '-')).getDisplayLanguage(Locale.getDefault())
    return name.takeIf { it.isNotBlank() && !it.equals(tag, ignoreCase = true) } ?: code
}
