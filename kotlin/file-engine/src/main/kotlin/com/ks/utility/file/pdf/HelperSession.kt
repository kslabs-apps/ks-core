package com.ks.utility.file.pdf

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.Cleaner
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One long-lived helper process speaking the framed protocol of `ks-pdf-windows.ps1`: a request is
 * a header line (and maybe bytes) on its stdin; the answer is `R <code> <length>` + LF and
 * `length` bytes on its stdout. One request at a time (the caller serialises).
 *
 * Safety: a request that is not answered within its time limit kills the process (with its
 * children) and the session is dead; an answer over the size limit, or any output that is not a
 * frame, does the same. The process also ends when the JVM exits (shutdown hook) or when its
 * owner is garbage collected without `close()` (a [Cleaner]); and, because its stdin closes with
 * the JVM, when the JVM dies abruptly.
 */
internal class HelperSession private constructor(private val process: Process) {
    sealed interface Reply {
        class Frame(val code: Int, val payload: ByteArray) : Reply
        object TimedOut : Reply
        class Dead(val detail: String) : Reply
    }

    private val frames = LinkedBlockingQueue<Reply>()
    private val stderrTail = StringBuffer()
    private val out: OutputStream = process.outputStream

    @Volatile
    private var maxPayload = 1L shl 20

    @Volatile
    private var timedOut = false

    @Volatile
    var alive = true
        private set

    private fun startThreads() {
        Thread({ readFrames() }, "ks-pdf-reader").apply { isDaemon = true; start() }
        Thread({ drainStderr() }, "ks-pdf-stderr").apply { isDaemon = true; start() }
    }

    /** Sends [header] (a line ending in LF) and [body], then waits for the answer for [timeoutMillis]. */
    fun request(header: ByteArray, body: ByteArray?, timeoutMillis: Long, maxPayloadBytes: Long): Reply {
        if (!alive) return Reply.Dead("The renderer process has ended")
        maxPayload = maxPayloadBytes
        val watchdog: ScheduledFuture<*> = HelperSessions.schedule(timeoutMillis) {
            timedOut = true
            destroy()
        }
        try {
            try {
                out.write(header)
                if (body != null) out.write(body)
                out.flush()
            } catch (_: IOException) {
                // The process ended or was stopped; the reader reports it.
            }
            val reply = frames.take()
            return if (timedOut) Reply.TimedOut else reply
        } finally {
            watchdog.cancel(false)
        }
    }

    /** Ends the process and its children at once; safe to call again and from any thread. */
    fun destroy() {
        alive = false
        HelperSessions.forget(this)
        try {
            process.descendants().forEach { it.destroyForcibly() }
        } catch (_: RuntimeException) {
            // Already gone.
        }
        process.destroyForcibly()
        try {
            out.close()
        } catch (_: IOException) {
            // Already closed.
        }
    }

    /** For tests: the process behind this session. */
    internal val processForTest: Process get() = process

    private fun readFrames() {
        var detail = "The renderer process ended"
        try {
            val input = BufferedInputStream(process.inputStream, 64 * 1024)
            while (true) {
                val line = readHeader(input) ?: break
                val parts = line.split(' ')
                val code = parts.getOrNull(1)?.toIntOrNull()
                val length = parts.getOrNull(2)?.toLongOrNull()
                if (parts.size != 3 || parts[0] != "R" || code == null || length == null || length < 0) {
                    detail = "The renderer gave an answer that is not a frame"
                    break
                }
                if (length > maxPayload) {
                    detail = "The renderer's answer is over $maxPayload bytes"
                    break
                }
                val payload = input.readNBytes(length.toInt())
                if (payload.size.toLong() != length) break
                frames.put(Reply.Frame(code, payload))
            }
        } catch (_: IOException) {
            // The process was stopped.
        } catch (_: OutOfMemoryError) {
            detail = "Not enough memory for the renderer's answer"
        } finally {
            alive = false
            destroy()
            val err = stderrTail.toString().trim()
            frames.put(Reply.Dead(if (err.isEmpty()) detail else "$detail: $err"))
        }
    }

    /** One header line without its LF; null at the end of the stream; IOException when over 64 bytes. */
    private fun readHeader(input: InputStream): String? {
        val text = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) return text.toString()
            if (text.length >= 64) throw IOException("Header too long")
            text.append(b.toChar())
        }
    }

    private fun drainStderr() {
        try {
            process.errorStream.use {
                val chunk = ByteArray(4096)
                while (true) {
                    val n = it.read(chunk)
                    if (n < 0) break
                    if (stderrTail.length < 500) {
                        stderrTail.append(String(chunk, 0, n, Charsets.UTF_8).replace(Regex("\\s+"), " "))
                    }
                }
            }
        } catch (_: IOException) {
            // The process was stopped.
        }
    }

    companion object {
        /** Starts [command]; throws [IOException] when it cannot start (missing, or blocked by policy). */
        fun start(command: List<String>, environment: Map<String, String>): HelperSession {
            val builder = ProcessBuilder(command)
            builder.environment().putAll(environment)
            val session = HelperSession(builder.start())
            HelperSessions.register(session)
            session.startThreads()
            return session
        }
    }
}

/**
 * The live helper sessions: counts for tests, the JVM shutdown hook that ends every process still
 * running, the [Cleaner] for abandoned documents, and the shared timer behind request time limits.
 * Nothing here starts until the first session does (never at app start).
 */
internal object HelperSessions {
    private val live = ConcurrentHashMap.newKeySet<HelperSession>()
    private val startedCount = AtomicInteger()
    private val hookRegistered = java.util.concurrent.atomic.AtomicBoolean(false)

    /** How many helper processes were started in this JVM (for tests). */
    val started: Int get() = startedCount.get()

    /** The processes still alive (for tests). */
    fun liveProcesses(): List<Process> = live.map { it.processForTest }.filter { it.isAlive }

    val cleaner: Cleaner by lazy { Cleaner.create { r -> Thread(r, "ks-pdf-cleaner").apply { isDaemon = true } } }

    private val timer: ScheduledThreadPoolExecutor by lazy {
        ScheduledThreadPoolExecutor(1) { r -> Thread(r, "ks-pdf-watchdog").apply { isDaemon = true } }.apply {
            setRemoveOnCancelPolicy(true)
            setKeepAliveTime(10, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }

    fun schedule(delayMillis: Long, action: () -> Unit): ScheduledFuture<*> =
        timer.schedule(action, delayMillis.coerceAtLeast(1), TimeUnit.MILLISECONDS)

    fun register(session: HelperSession) {
        startedCount.incrementAndGet()
        live.add(session)
        if (hookRegistered.compareAndSet(false, true)) {
            try {
                Runtime.getRuntime().addShutdownHook(
                    Thread({ live.toList().forEach { it.destroy() } }, "ks-pdf-shutdown"),
                )
            } catch (_: IllegalStateException) {
                // The JVM is already shutting down.
            }
        }
    }

    fun forget(session: HelperSession) {
        live.remove(session)
    }
}
