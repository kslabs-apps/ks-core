package com.ks.utility.playbackui

import androidx.compose.runtime.Immutable
import com.ks.utility.playbackengine.player.Chapter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** One thing that can play: [id] is the app's own name for it. */
@Immutable
public data class EpisodeItem(
    public val id: String,
    public val title: String,
    /** A line under the title ("Season 2 · Episode 4"). */
    public val detail: String? = null,
    /** Its length, if the app knows it before it plays; 0 otherwise. */
    public val durationMs: Long = 0,
    /**
     * Given for a song, music video or not: the screen then shows the song controls (the list is
     * a queue), and for one without a picture its cover, artist and album.
     */
    public val song: SongDetails? = null,
)

/** What a song says about itself beside its name, which is its [EpisodeItem.title]. */
@Immutable
public data class SongDetails(public val artist: String? = null, public val album: String? = null)

/** What plays one after another, and which of them plays now. */
@Immutable
public data class EpisodeList(public val items: List<EpisodeItem>, public val index: Int) {
    init {
        require(index in items.indices) { "Index $index is outside the ${items.size} episodes" }
    }

    public val current: EpisodeItem get() = items[index]
    public val previous: EpisodeItem? get() = items.getOrNull(index - 1)
    public val next: EpisodeItem? get() = items.getOrNull(index + 1)
}

/**
 * The app's episodes. Where they come from (a server, a folder, a playlist) is the app's: the
 * screen only shows them and asks for one.
 */
public interface EpisodeNavigator {
    /** Null while what plays is not one of a list. */
    public val episodes: StateFlow<EpisodeList?>

    /** Opens the episode [id] in the engine, from its beginning, and makes it current in [episodes]. */
    public fun play(id: String)
}

public enum class MarkKind { Intro, Recap, Credits }

public enum class MarkSource { Chapter, Detected, User, Other }

/** A stretch of an episode, from [startMs] up to [endMs]. */
@Immutable
public data class PlaybackMark(
    public val kind: MarkKind,
    public val startMs: Long,
    public val endMs: Long,
    public val source: MarkSource = MarkSource.Other,
)

/** The app's marks. How they are found is the app's. */
public fun interface PlaybackMarks {
    /**
     * The marks of one item: the current episode's [EpisodeItem.id], or the media's URI when
     * there is no episode list. May emit again as marks are found.
     */
    public fun marks(itemId: String): Flow<List<PlaybackMark>>
}

/** How episodes play on; the app keeps the viewer's choices. */
@Immutable
public data class EpisodeSettings(
    public val skipAutomatically: Boolean = false,
    public val playNextAutomatically: Boolean = true,
    public val askStillWatching: Boolean = true,
)

private val CHAPTER_NAMES = listOf(
    // "Previously" before "intro": a recap is often called "previously on …".
    MarkKind.Recap to listOf("recap", "previously", "रीकैप", "पिछली कहानी", "पिछली कड़ी", "अब तक"),
    MarkKind.Intro to listOf("intro", "introduction", "opening", "opening credits", "title sequence", "theme song", "इंट्रो", "परिचय", "शुरुआत", "ओपनिंग"),
    MarkKind.Credits to listOf("credits", "end credits", "closing credits", "ending", "outro", "preview", "क्रेडिट", "समापन", "अंत", "झलक"),
)

/**
 * What a chapter name means, in English or Hindi; null for an ordinary chapter. The whole words
 * must be there ("Introducing Sam" is no intro).
 */
public fun markKindOfChapter(name: String): MarkKind? {
    val words = " " + name.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }.joinToString(" ") + " "
    return CHAPTER_NAMES.firstOrNull { (_, names) -> names.any { " $it " in words } }?.first
}

/**
 * The marks a file's chapters state: each chapter named as an intro, recap or credits lasts up to
 * the next chapter, or to [durationMs]. "Preview" and "ending" in the first half of a file are
 * not credits.
 */
public fun marksFromChapters(chapters: List<Chapter>, durationMs: Long): List<PlaybackMark> {
    val ordered = chapters.sortedBy { it.startMs }
    return ordered.mapIndexedNotNull { i, chapter ->
        val kind = chapter.name?.let(::markKindOfChapter) ?: return@mapIndexedNotNull null
        val end = ordered.getOrNull(i + 1)?.startMs ?: durationMs
        if (end <= chapter.startMs) return@mapIndexedNotNull null
        if (kind == MarkKind.Credits && durationMs > 0 && chapter.startMs < durationMs / 2) return@mapIndexedNotNull null
        PlaybackMark(kind, chapter.startMs, end, MarkSource.Chapter)
    }
}
