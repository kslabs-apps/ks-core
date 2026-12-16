package com.ks.utility.playbackui

import kotlin.time.TimeSource

/**
 * A short record of what the player did, kept in memory only when the app makes one, for the
 * viewer to send with a bug report. Addresses and keys are taken out as lines are written, so
 * none is ever held. Nothing is sent anywhere. Safe from any thread is not promised: use it from
 * the holder's scope.
 */
public class PlayerDebugLog(private val capacity: Int = 500) {
    private val lines = ArrayDeque<String>()
    private val start = TimeSource.Monotonic.markNow()

    public fun add(message: String) {
        while (lines.size >= capacity) lines.removeFirst()
        lines.addLast("${start.elapsedNow().inWholeMilliseconds} ${redactForLog(message)}")
    }

    /** The lines, oldest first: milliseconds since the log began, then the message. */
    public fun export(): String = lines.joinToString("\n")

    public fun clear() {
        lines.clear()
    }
}

private val REDACTIONS = listOf(
    // Any address with a scheme, whole: its path and query may hold a key.
    Regex("""\b[a-zA-Z][a-zA-Z0-9+.-]*://\S+""") to "<url>",
    Regex("""(?i)\bbearer\s+\S+""") to "Bearer <secret>",
    Regex("""(?i)\b(token|api[_-]?key|key|auth|authorization|password|secret|session|sig|signature)(\s*[=:]\s*)(?!<)\S+""") to "$1$2<secret>",
    Regex("""\b(?:\d{1,3}\.){3}\d{1,3}(?::\d+)?\b""") to "<address>",
    // IPv6: with "::", or at least five groups (a time like 1:02:03 has three).
    Regex("""\[?(?:[0-9a-fA-F]{1,4}:){0,6}(?:[0-9a-fA-F]{1,4})?::(?:[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){0,6})?(?:%\w+)?\]?(?::\d+)?""") to "<address>",
    Regex("""\[?(?:[0-9a-fA-F]{1,4}:){4,7}[0-9a-fA-F]{1,4}\]?(?::\d+)?""") to "<address>",
    // Host names: with a port, or on a home network.
    Regex("""\b[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+:\d+\b""") to "<address>",
    Regex("""(?i)\b[a-z0-9-]+(?:\.[a-z0-9-]+)*\.(?:local|lan|home|internal)\b""") to "<address>",
)

/** [text] without web addresses, server addresses and keys. */
public fun redactForLog(text: String): String = REDACTIONS.fold(text) { t, (pattern, with) -> pattern.replace(t, with) }
