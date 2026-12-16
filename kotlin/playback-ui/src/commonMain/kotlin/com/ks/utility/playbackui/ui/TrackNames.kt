package com.ks.utility.playbackui.ui

/** A language code as its name in the interface's language (`hin` → Hindi), or the code when unknown. */
internal expect fun languageName(code: String): String

/** The language of a track by name; null when the file states none. */
internal fun spokenLanguage(code: String?): String? =
    code?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }?.let(::languageName)

/**
 * Tracks as the lists name them (the plan's mockup A): the language only, numbered when several
 * share it ("Hindi 1", "Hindi 2"). What else a file calls a track (site tags and the like) is
 * left out. A track of no known language is [unnamed] with its number.
 */
internal fun trackNames(languages: List<String?>, unnamed: (number: Int) -> String): List<String> {
    val spoken = languages.map(::spokenLanguage)
    val seen = mutableMapOf<String, Int>()
    return spoken.mapIndexed { i, name ->
        when {
            name == null -> unnamed(i + 1)
            spoken.count { it == name } == 1 -> name
            else -> "$name ${((seen[name] ?: 0) + 1).also { seen[name] = it }}"
        }
    }
}

/**
 * The audio tracks' names. A file's only track goes by number, never by language: with nothing
 * to choose between, the tag says nothing and is often wrong.
 */
internal fun audioNames(languages: List<String?>, unnamed: (number: Int) -> String): List<String> =
    if (languages.size == 1) listOf(unnamed(1)) else trackNames(languages, unnamed)

/** One line of the subtitle list. */
internal sealed interface SubtitleLine {
    /** Subtitles off. */
    data object Off : SubtitleLine
    data class Heading(val yours: Boolean) : SubtitleLine
    /** A track to choose: [id], and [under] true when it is one of an opened language's. */
    data class One(val id: String, val name: String, val under: Boolean = false) : SubtitleLine
    /** A language with several tracks, which opens in place. */
    data class Several(val name: String, val count: Int, val open: Boolean) : SubtitleLine
}

/**
 * The subtitle list for files with many tracks (the plan's U2f): Off; the viewer's [yours]
 * languages, each track by itself; then every other language A to Z, one line per language, one
 * with several tracks opening in place when [open] names it. [tracks] are (id, language code).
 */
internal fun subtitleLines(
    tracks: List<Pair<String, String?>>, yours: List<String>, open: Set<String>, unnamed: (number: Int) -> String,
): List<SubtitleLine> {
    val names = trackNames(tracks.map { it.second }, unnamed)
    val spoken = tracks.map { spokenLanguage(it.second) }
    val wanted = yours.mapNotNull(::spokenLanguage).distinct()
    val lines = mutableListOf<SubtitleLine>(SubtitleLine.Off)
    val first = wanted.flatMap { language -> tracks.indices.filter { spoken[it] == language } }
    if (first.isNotEmpty()) {
        lines += SubtitleLine.Heading(yours = true)
        first.forEach { lines += SubtitleLine.One(tracks[it].first, names[it]) }
    }
    val rest = tracks.indices.filter { it !in first }
    if (rest.isEmpty()) return lines
    // A heading only where there is something to set the rest apart from.
    if (first.isNotEmpty()) lines += SubtitleLine.Heading(yours = false)
    val languages = rest.mapNotNull { spoken[it] }.distinct().sortedBy { it.lowercase() }
    for (language in languages) {
        val own = rest.filter { spoken[it] == language }
        if (own.size == 1) {
            lines += SubtitleLine.One(tracks[own[0]].first, names[own[0]])
        } else {
            val opened = language in open
            lines += SubtitleLine.Several(language, own.size, opened)
            if (opened) own.forEach { lines += SubtitleLine.One(tracks[it].first, names[it], under = true) }
        }
    }
    rest.filter { spoken[it] == null }.forEach { lines += SubtitleLine.One(tracks[it].first, names[it]) }
    return lines
}

/**
 * The line Left or Right moves to from [from]: the first language of the next or the earlier
 * letter, among the lines after the viewer's own; null where there is none that way.
 */
internal fun letterJump(lines: List<SubtitleLine>, from: Int, forward: Boolean): Int? {
    fun letter(line: SubtitleLine): String? = when (line) {
        is SubtitleLine.Several -> line.name.take(1).uppercase()
        is SubtitleLine.One -> if (line.under) null else line.name.take(1).uppercase()
        else -> null
    }
    val others = lines.indexOfFirst { it is SubtitleLine.Heading && !it.yours }
    val start = if (others >= 0) others + 1 else 1
    // Where each letter begins.
    val starts = mutableListOf<Pair<Int, String>>()
    for (i in start until lines.size) {
        val l = letter(lines[i]) ?: continue
        if (starts.lastOrNull()?.second != l) starts += i to l
    }
    if (starts.isEmpty()) return null
    val at = starts.indexOfLast { it.first <= from }
    return when {
        forward -> starts.getOrNull(at + 1)?.first
        // Within a letter, back to its first line; on it, to the letter before.
        at < 0 -> null
        from > starts[at].first -> starts[at].first
        else -> starts.getOrNull(at - 1)?.first
    }
}
