package com.ks.utility.playbackengine.vlc

/**
 * How long a desktop open takes, from the call to the first picture on the screen (AST-047):
 * monotonic times ([System.nanoTime]) of the stages of the newest open. The first picture is the
 * first frame the surface draws (or the platform layer shows), not the moment libVLC was asked to
 * play. Each stage is noted once per open; a replaced open's late stages are ignored. With
 * JAIPLAYER_PERF=1 the stages are printed as one `jaiplayer-open` line at the first picture.
 */
internal class OpenTimeline {
    enum class Stage { Requested, OnPlayerThread, ColourKnown, PlayCalled, FirstFrameDecoded, FirstFramePresented }

    private val lock = Any()
    private var generation = 0L
    private val at = LongArray(Stage.entries.size) { -1 }
    private var printed = false

    /** A new open starts: the earlier one's stages are forgotten. Returns its number. */
    fun begin(): Long = synchronized(lock) {
        generation++
        at.fill(-1)
        printed = false
        at[Stage.Requested.ordinal] = System.nanoTime()
        generation
    }

    /** Notes [stage] for open [number] (the current one when null), the first time only. */
    fun mark(stage: Stage, number: Long? = null) {
        val line = synchronized(lock) {
            if (number != null && number != generation) return
            if (at[Stage.Requested.ordinal] < 0 || at[stage.ordinal] >= 0) return
            at[stage.ordinal] = System.nanoTime()
            if (stage == Stage.FirstFramePresented && !printed && FrameStats.enabled) {
                printed = true
                summary()
            } else {
                null
            }
        }
        if (line != null) System.err.println(line)
    }

    /** Milliseconds from the call to each stage reached; -1 for one not reached. */
    fun snapshot(): Map<Stage, Long> = synchronized(lock) {
        val start = at[Stage.Requested.ordinal]
        Stage.entries.associateWith { if (at[it.ordinal] < 0 || start < 0) -1L else (at[it.ordinal] - start) / 1_000_000 }
    }

    private fun summary(): String =
        "jaiplayer-open " + Stage.entries.drop(1).joinToString(" ") { stage ->
            val t = at[stage.ordinal]
            "${stage.name}Ms=${if (t < 0) -1 else (t - at[0]) / 1_000_000}"
        }
}
