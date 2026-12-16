package com.ks.utility.playbackui

import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus

/** What the logic asks to be done. */
internal sealed interface EpisodeAction {
    data class Seek(val positionMs: Long) : EpisodeAction
    data class Play(val id: String) : EpisodeAction
    data object Pause : EpisodeAction
    data object Resume : EpisodeAction
}

/**
 * Skip intro and recap, the next episode card and its countdown, Previous, and "Are you still
 * watching?" (specs/playback-ui.md). No clock, engine or screen of its own: it is told the state
 * and the time, and answers with what to show and do. Not thread safe.
 */
internal class EpisodeLogic(private val settings: () -> EpisodeSettings) {
    var skippable: PlaybackMark? = null
        private set
    var card: NextEpisodeCard? = null
        private set
    var asking = false
        private set

    private var item: String? = null
    private var state = PlaybackState()
    private var episodes: EpisodeList? = null
    private var marks: List<PlaybackMark> = emptyList()

    private var countedMs = 0L
    private var lastTickMs: Long? = null
    /**
     * The countdown was running at the last update (a card with seconds, playing or ended). Time
     * is counted only between two updates that both ran it, so a pause, a seek away or a long
     * gap with no update never adds to the count when the timer starts again (AST-042).
     */
    private var timerRunning = false
    private var creditsKept = false
    private var advanced = false
    private val skipped = mutableSetOf<MarkKind>()
    /** Skip intro was pressed on the episode before: this one's intro is skipped too. */
    private var introCarried = false
    private var pressedIntroHere = false
    private var inputHere = false
    private var quietEpisodes = 0
    private var pauseOnArrival = false
    /** This item has been seen playing: only then does its end count (a song). */
    private var playedHere = false

    fun update(item: String?, state: PlaybackState, episodes: EpisodeList?, marks: List<PlaybackMark>, nowMs: Long): List<EpisodeAction> {
        val actions = mutableListOf<EpisodeAction>()
        if (item != this.item) arrive(item)
        this.state = state
        this.episodes = episodes
        this.marks = marks
        val elapsed = lastTickMs?.let { (nowMs - it).coerceAtLeast(0) } ?: 0
        lastTickMs = nowMs

        val playing = state.status == PlaybackStatus.Playing
        if (episodes?.current?.song != null) {
            // A queue of songs: no marks, no card and no question; the next song follows at the end.
            skippable = null
            card = null
            asking = false
            timerRunning = false
            pauseOnArrival = false
            if (playing) playedHere = true
            val next = episodes.next
            // Not the end the song before left in the engine, while this one is still opening.
            if (state.status == PlaybackStatus.Ended && playedHere && !advanced && next != null && settings().playNextAutomatically) {
                advanced = true
                actions += EpisodeAction.Play(next.id)
            }
            return actions
        }
        if (pauseOnArrival && playing) {
            pauseOnArrival = false
            asking = true
            actions += EpisodeAction.Pause
        }
        if (asking) {
            skippable = null
            card = null
            timerRunning = false
            return actions
        }

        val inside = marks.firstOrNull { it.kind != MarkKind.Credits && state.positionMs >= it.startMs && state.positionMs < it.endMs }
        val active = playing || state.status == PlaybackStatus.Paused
        if (inside != null && active && state.canSeek && inside.kind !in skipped &&
            (settings().skipAutomatically || (introCarried && inside.kind == MarkKind.Intro))
        ) {
            // Once: whoever seeks back into it afterwards watches it.
            skipped += inside.kind
            actions += EpisodeAction.Seek(inside.endMs)
            skippable = null
        } else {
            skippable = inside?.takeIf { active && state.canSeek }
        }

        card = nextCard(elapsed, actions)
        timerRunning = card?.secondsLeft != null && (state.status == PlaybackStatus.Playing || state.status == PlaybackStatus.Ended)
        return actions
    }

    /**
     * How long from the last [update] until the countdown next changes what it shows (its seconds,
     * or its end, which plays the next episode); null when nothing is counting: no card, a paused
     * video, a question, or automatic play off. Without a deadline nothing needs to wake up.
     */
    fun nextWakeMs(): Long? {
        val seconds = card?.secondsLeft ?: return null
        if (!timerRunning) return null
        // The card shows whole seconds, rounded up: it next changes where the remainder drops to the next whole second.
        return (COUNTDOWN_MS - countedMs - (seconds - 1) * 1000L).coerceAtLeast(1)
    }

    private fun nextCard(elapsed: Long, actions: MutableList<EpisodeAction>): NextEpisodeCard? {
        val next = episodes?.next ?: return null
        val ended = state.status == PlaybackStatus.Ended
        if (state.durationMs <= 0 || (!ended && state.status != PlaybackStatus.Playing && state.status != PlaybackStatus.Paused)) return null
        val credits = marks.firstOrNull { it.kind == MarkKind.Credits }
        val from = credits?.startMs ?: (state.durationMs - CARD_BEFORE_END_MS).coerceAtLeast(state.durationMs / 2)
        if (!ended && state.positionMs < from) {
            // Seeking back out of the credits starts afresh.
            countedMs = 0
            creditsKept = false
            return null
        }
        if (creditsKept || advanced) return null
        if (!settings().playNextAutomatically) return NextEpisodeCard(next, null, pressedIntroHere)
        // The card's first tick counts nothing: the time before it was not shown.
        if (card != null && timerRunning && (state.status == PlaybackStatus.Playing || ended)) countedMs += elapsed
        if (countedMs >= COUNTDOWN_MS) {
            advance(next, actions)
            return null
        }
        return NextEpisodeCard(next, ((COUNTDOWN_MS - countedMs + 999) / 1000).toInt(), pressedIntroHere)
    }

    /** The next episode plays by itself. */
    private fun advance(next: EpisodeItem, actions: MutableList<EpisodeAction>) {
        advanced = true
        quietEpisodes = if (inputHere) 0 else quietEpisodes + 1
        if (settings().askStillWatching && quietEpisodes >= QUIET_EPISODES) pauseOnArrival = true
        actions += EpisodeAction.Play(next.id)
    }

    private fun arrive(id: String?) {
        item = id
        introCarried = pressedIntroHere
        pressedIntroHere = false
        inputHere = false
        countedMs = 0
        timerRunning = false
        creditsKept = false
        advanced = false
        playedHere = false
        skipped.clear()
        skippable = null
        card = null
    }

    /** Any input of the viewer's. Answers "Are you still watching?". */
    fun input(): List<EpisodeAction> {
        inputHere = true
        quietEpisodes = 0
        pauseOnArrival = false
        if (!asking) return emptyList()
        asking = false
        return listOf(EpisodeAction.Resume)
    }

    fun skip(): List<EpisodeAction> {
        val answered = input()
        val mark = skippable ?: return answered
        skipped += mark.kind
        if (mark.kind == MarkKind.Intro) pressedIntroHere = true
        skippable = null
        return answered + EpisodeAction.Seek(mark.endMs)
    }

    fun previous(): List<EpisodeAction> {
        val answered = input()
        val earlier = episodes?.previous
        return answered + if (earlier != null && state.positionMs < PREVIOUS_WINDOW_MS) EpisodeAction.Play(earlier.id) else EpisodeAction.Seek(0)
    }

    fun next(): List<EpisodeAction> {
        val answered = input()
        val next = episodes?.next ?: return answered
        card = null
        advanced = true
        return answered + EpisodeAction.Play(next.id)
    }

    fun watchCredits() {
        input()
        creditsKept = true
        card = null
    }

    companion object {
        const val COUNTDOWN_MS = 10_000L
        /** Without a credits mark, the card shows this long before the end. */
        const val CARD_BEFORE_END_MS = 20_000L
        /** Previous goes to the earlier episode within this much of the start. */
        const val PREVIOUS_WINDOW_MS = 5_000L
        const val QUIET_EPISODES = 3
    }
}
