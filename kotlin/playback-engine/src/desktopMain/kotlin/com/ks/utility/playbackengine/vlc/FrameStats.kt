package com.ks.utility.playbackengine.vlc

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * For measuring smoothness: with JAIPLAYER_PERF=1 the app prints, once a second, how many frames
 * libVLC delivered, how many the window drew, and the slowest draw. Off (and free) otherwise.
 */
object FrameStats {
    val enabled = System.getenv("JAIPLAYER_PERF") == "1"
    private val decoded = AtomicInteger()
    private val drawn = AtomicInteger()
    private val slowestDrawNs = AtomicLong()
    @Volatile private var windowStart = System.nanoTime()

    fun frameDecoded() {
        if (enabled) decoded.incrementAndGet()
    }

    @Volatile private var firstFrameLogged = false

    /** With JAIPLAYER_PERF=1: prints a one-off fact, such as the frame layout libVLC delivers. */
    fun note(what: String) {
        if (enabled) System.err.println("jaiplayer-video $what")
    }

    /** With JAIPLAYER_PERF=1: prints how long after the process started [what] happened. */
    fun mark(what: String) {
        if (!enabled) return
        val started = ProcessHandle.current().info().startInstant().orElse(null) ?: return
        System.err.println("jaiplayer-startup $what=${java.time.Duration.between(started, java.time.Instant.now()).toMillis()}")
    }

    fun frameDrawn(drawNs: Long) {
        if (!enabled) return
        if (!firstFrameLogged) {
            firstFrameLogged = true
            // From the process starting to the first video frame on screen (cold start).
            val started = ProcessHandle.current().info().startInstant().orElse(null)
            if (started != null) System.err.println("jaiplayer-startup firstFrameMs=${java.time.Duration.between(started, java.time.Instant.now()).toMillis()}")
        }
        drawn.incrementAndGet()
        slowestDrawNs.accumulateAndGet(drawNs, ::maxOf)
        val now = System.nanoTime()
        if (now - windowStart >= 1_000_000_000L) {
            windowStart = now
            System.err.println(
                "jaiplayer-perf decoded=${decoded.getAndSet(0)} drawn=${drawn.getAndSet(0)} " +
                    "slowestDrawMs=${"%.2f".format(slowestDrawNs.getAndSet(0) / 1e6)}",
            )
        }
    }

    /**
     * With JAIPLAYER_PERF=1 and a platform video output ([NativeVideoOutput]): the same lines from
     * its counters, drawn being the frames handed to the screen (skipped ones not counted).
     */
    fun watch(output: NativeVideoOutput) {
        if (!enabled) return
        Thread({
            try {
                // The first frame is watched closely for the start-up time, then once a second.
                while (!Thread.currentThread().isInterrupted && output.frameCounts()[1] == 0L) {
                    Thread.sleep(25)
                }
                if (Thread.currentThread().isInterrupted) return@Thread
                val started = ProcessHandle.current().info().startInstant().orElse(null)
                if (started != null) System.err.println("jaiplayer-startup firstFrameMs=${java.time.Duration.between(started, java.time.Instant.now()).toMillis()}")
                var last = output.frameCounts()
                while (!Thread.currentThread().isInterrupted) {
                    Thread.sleep(1000)
                    val now = output.frameCounts()
                    System.err.println("jaiplayer-perf decoded=${now[0] - last[0]} drawn=${now[1] - last[1]} skipped=${now[2] - last[2]}")
                    last = now
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "frame-stats").apply { isDaemon = true }.start()
    }
}
