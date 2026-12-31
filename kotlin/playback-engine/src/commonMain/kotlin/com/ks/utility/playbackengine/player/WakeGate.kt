package com.ks.utility.playbackengine.player

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lets a polling loop sleep with no timer at all while there is nothing to watch, until something
 * wakes it (AST-042). The loop asks [sleep] where it would otherwise `delay`; whatever can make it
 * worth watching again calls [wake], from any thread. A wake that comes before the loop sleeps is
 * kept, so it is never lost; one too many only costs the loop a look.
 */
internal class WakeGate {
    private val signal = Channel<Unit>(Channel.CONFLATED)

    fun wake() {
        signal.trySend(Unit)
    }

    /** Clears any pending wake before a new poll pass begins. */
    fun drain() {
        signal.tryReceive()
    }

    /** Returns when [wake] has been called since the last return. Takes no timer. */
    suspend fun sleep() {
        signal.receive()
    }

    /** Returns true when woken by [wake], or false once [timeoutMs] elapses. */
    suspend fun sleepUpTo(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { signal.receive(); true } ?: false
}
