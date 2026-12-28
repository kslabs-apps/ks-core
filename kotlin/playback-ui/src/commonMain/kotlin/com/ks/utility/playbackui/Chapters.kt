package com.ks.utility.playbackui

import com.ks.utility.playbackengine.player.Chapter

/** After this many ms into a chapter, "Previous chapter" restarts the current one before jumping back. */
internal const val CHAPTER_RESTART_MS = 3_000L

/** Index of the chapter active at [positionMs], or -1 when [chapters] is empty. */
internal fun currentChapterIndex(chapters: List<Chapter>, positionMs: Long): Int {
    if (chapters.isEmpty()) return -1
    var index = 0
    for (i in chapters.indices) {
        if (chapters[i].startMs <= positionMs) index = i else break
    }
    return index
}

/** Target timestamp for "Previous chapter", or null when there are no chapters. */
internal fun previousChapterMs(chapters: List<Chapter>, positionMs: Long): Long? {
    val sorted = chapters.sortedBy { it.startMs }
    val i = currentChapterIndex(sorted, positionMs)
    if (i < 0) return null
    val current = sorted[i]
    return if (positionMs - current.startMs > CHAPTER_RESTART_MS || i == 0) current.startMs else sorted[i - 1].startMs
}

/** Target timestamp for "Next chapter", or null when already on the last chapter or empty. */
internal fun nextChapterMs(chapters: List<Chapter>, positionMs: Long): Long? {
    val sorted = chapters.sortedBy { it.startMs }
    val i = currentChapterIndex(sorted, positionMs)
    if (i < 0 || i >= sorted.lastIndex) return null
    return sorted[i + 1].startMs
}

internal fun chapterDisplayName(chapter: Chapter, index: Int, unnamed: (Int) -> String): String =
    chapter.name?.trim()?.takeIf { it.isNotEmpty() } ?: unnamed(index + 1)
