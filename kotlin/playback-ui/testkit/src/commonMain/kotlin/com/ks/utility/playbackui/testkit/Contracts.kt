package com.ks.utility.playbackui.testkit

import com.ks.utility.playbackui.EpisodeList
import com.ks.utility.playbackui.EpisodeNavigator
import com.ks.utility.playbackui.MarkKind
import com.ks.utility.playbackui.PlaybackMark
import com.ks.utility.playbackui.PlaybackMarks
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/*
 * What the shared player screen relies on from an app's data (specs/playback-ui.md). An app runs
 * these against its own EpisodeNavigator and PlaybackMarks in its tests and expects no problem.
 */

/**
 * The problems of [navigator], which must be on a list of at least two episodes. It is asked to
 * play the neighbours of the current one, and is put back on it. With [positionMs], where the
 * app's engine now is, it also checks that an episode it opens starts at its beginning.
 */
public suspend fun navigatorProblems(navigator: EpisodeNavigator, timeoutMs: Long = 5_000, positionMs: (() -> Long)? = null): List<String> {
    val problems = mutableListOf<String>()
    val start = withTimeoutOrNull(timeoutMs) { navigator.episodes.first { it != null } }
        ?: return listOf("no episode list within $timeoutMs ms")
    if (start.items.size < 2) return listOf("the check needs a list of at least two episodes, not ${start.items.size}")
    val ids = start.items.map { it.id }
    if (ids.toSet().size != ids.size) problems += "two episodes have the same id"
    start.items.filter { it.id.isEmpty() || it.title.isBlank() }.forEach { problems += "an episode has no id or no title: $it" }

    suspend fun goTo(id: String) {
        navigator.play(id)
        val there: EpisodeList? = withTimeoutOrNull(timeoutMs) { navigator.episodes.first { it?.current?.id == id } }
        if (there == null) problems += "play(\"$id\") did not make it the current episode within $timeoutMs ms"
        else if (there.items.map { it.id } != ids) problems += "playing \"$id\" changed the list or its order"
        val at = positionMs?.invoke() ?: 0
        // A moment may have played already.
        if (there != null && at > 5_000) problems += "\"$id\" did not start at its beginning but at $at ms"
    }
    start.next?.let { goTo(it.id) }
    goTo(start.current.id)
    start.previous?.let { goTo(it.id); goTo(start.current.id) }
    return problems
}

/** The problems of the marks [marks] gives for [itemId], an item [durationMs] long that has some. */
public suspend fun marksProblems(marks: PlaybackMarks, itemId: String, durationMs: Long, timeoutMs: Long = 5_000): List<String> {
    val list = withTimeoutOrNull(timeoutMs) { marks.marks(itemId).first { it.isNotEmpty() } }
        ?: return listOf("no marks for \"$itemId\" within $timeoutMs ms")
    return markProblems(list, durationMs)
}

/** What is wrong with one item's marks. */
public fun markProblems(marks: List<PlaybackMark>, durationMs: Long): List<String> {
    val problems = mutableListOf<String>()
    for (m in marks) {
        if (m.startMs < 0 || m.endMs <= m.startMs) problems += "a mark does not run forwards from 0 or later: $m"
        // A second of rounding at the end is allowed.
        else if (m.endMs > durationMs + 1_000) problems += "a mark ends after the item does: $m"
        if (m.kind != MarkKind.Credits && m.endMs - m.startMs > durationMs / 2) problems += "an intro or recap longer than half the item: $m"
    }
    for ((_, same) in marks.groupBy { it.kind }) {
        same.sortedBy { it.startMs }.zipWithNext().filter { (a, b) -> b.startMs < a.endMs }.forEach { (a, b) -> problems += "marks overlap: $a and $b" }
    }
    return problems
}
