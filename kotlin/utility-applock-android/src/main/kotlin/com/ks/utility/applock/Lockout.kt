package com.ks.utility.applock

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Where the app keeps the count of wrong tries: one short text, not secret. Called off the main thread.
 *
 * - [write] returns only when the text is on disk, whole (for example one `SharedPreferences` string with
 *   `commit()`), and throws when it could not save it.
 * - [read] returns the last text written, null when there is none, and throws when it cannot tell.
 * - Not backed up and not synced: it belongs to this phone.
 */
public interface LockoutStorage {
    public fun read(): String?
    public fun write(text: String)
}

/** Whether a try is allowed now. */
public sealed interface LockoutStatus {
    /** A try is allowed; [triesLeft] more wrong ones are free of a wait (0: the next wrong one starts a wait). */
    public data class Open(val triesLeft: Int) : LockoutStatus

    /** No try for [waitMillis]. */
    public data class Wait(val waitMillis: Long) : LockoutStatus

    /** The count cannot be read or saved, so no try is allowed. */
    public data object Unavailable : LockoutStatus
}

/** What became of one try. */
public sealed interface Attempt<out T> {
    /** The secret was right; [value] is what the check returned. (No data class: its text never shows the value.) */
    public class Right<T>(public val value: T) : Attempt<T>

    /** Wrong; [waitMillis] until the next try (0: now), [triesLeft] as in [LockoutStatus.Open]. */
    public data class Wrong(val waitMillis: Long, val triesLeft: Int) : Attempt<Nothing>

    /** Not checked: a wait of [waitMillis] is running. */
    public data class Wait(val waitMillis: Long) : Attempt<Nothing>

    /** Not checked: the count cannot be read or saved. */
    public data object Unavailable : Attempt<Nothing>
}

internal interface LockoutClock {
    /** How often the phone has started, or null when Android does not say. */
    fun bootCount(): Int?

    /** Milliseconds since the phone started, sleep included. Nobody can set it. */
    fun elapsedRealtime(): Long
}

private class AndroidLockoutClock(context: Context) : LockoutClock {
    private val resolver = context.applicationContext.contentResolver
    override fun bootCount(): Int? = runCatching { Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT) }.getOrNull()
    override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()
}

/**
 * The stored state: wrong tries in a row, the boot and the uptime of the last one, and the boot in which
 * the secret was last right (null: not known). Its text is `1;failures;boot;at;secretBoot`, `-` for null.
 */
internal data class LockoutRecord(val failures: Int, val boot: Int?, val at: Long, val secretBoot: Int?) {
    fun encode(): String = "1;$failures;${boot ?: "-"};$at;${secretBoot ?: "-"}"

    companion object {
        private val FORMAT = Regex("1;(\\d{1,9});(\\d{1,9}|-);(\\d{1,18});(\\d{1,9}|-)")

        fun parse(text: String?): LockoutRecord? {
            val (failures, boot, at, secretBoot) = FORMAT.matchEntire(text ?: return null)?.destructured ?: return null
            return LockoutRecord(failures.toInt(), boot.toIntOrNull(), at.toLong(), secretBoot.toIntOrNull())
        }
    }
}

/**
 * The growing wait after wrong secrets: 5 free tries, then 30 s, 1 min, 5 min, 15 min, then 1 hour before
 * each further try. The right secret resets it.
 *
 * Time is the phone's uptime with its boot count, never the wall clock, so setting the date changes
 * nothing. After a restart only the time since that restart counts towards a wait. A missing or damaged
 * record is treated as the longest wait; storage that fails allows no try at all.
 *
 * Make one per process for one storage, and call [reset] when a secret is first set.
 */
public class Lockout internal constructor(
    private val storage: LockoutStorage,
    private val clock: LockoutClock,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    public constructor(storage: LockoutStorage, context: Context) : this(storage, AndroidLockoutClock(context))

    private val mutex = Mutex()

    /** Whether a try is allowed now, for the lock screen's message and countdown. */
    public suspend fun status(): LockoutStatus = mutex.withLock {
        val record = load() ?: return LockoutStatus.Unavailable
        val wait = waitOf(record)
        if (wait > 0) LockoutStatus.Wait(wait) else LockoutStatus.Open(triesLeft(record))
    }

    /**
     * One try. The try is counted and saved as wrong before [check] runs, so ending the app in the
     * middle does not give a free guess; [check] returning a value takes it back, null means wrong. If
     * [check] throws or is cancelled the try stays counted, so run this in a scope that outlives a
     * screen rotation. Tries run one at a time; [check] must not call this object.
     *
     * Every check of the secret goes through here, also the one before changing it.
     */
    public suspend fun <T : Any> attempt(check: suspend () -> T?): Attempt<T> = mutex.withLock {
        val before = load() ?: return Attempt.Unavailable
        val wait = waitOf(before)
        if (wait > 0) return Attempt.Wait(wait)
        val failures = (before.failures + 1).coerceAtMost(MAX_FAILURES)
        val counted = LockoutRecord(failures, clock.bootCount(), clock.elapsedRealtime(), before.secretBoot)
        if (!trySave(counted)) return Attempt.Unavailable
        val value = check() ?: return Attempt.Wrong(waitOf(counted), triesLeft(counted))
        // If this cannot be saved the try stays counted, which is the safe side; the secret was right.
        withContext(NonCancellable) { trySave(cleared()) }
        Attempt.Right(value)
    }

    /**
     * Starts from zero. Only for a secret that has just been set, or after the app erased what the old
     * secret protected; never to let somebody past a wait. Throws when it cannot be saved.
     */
    public suspend fun reset(): Unit = mutex.withLock { withContext(io) { storage.write(cleared().encode()) } }

    /**
     * Whether a fingerprint or face may open the app now: the secret was right since the phone last
     * started, and no wait is running. [askBiometric] asks this itself.
     */
    public suspend fun biometricAllowed(): Boolean = mutex.withLock {
        val record = load() ?: return false
        val boot = clock.bootCount()
        boot != null && boot == record.secretBoot && waitOf(record) == 0L
    }

    private fun cleared(): LockoutRecord = clock.bootCount().let { LockoutRecord(0, it, clock.elapsedRealtime(), it) }

    private suspend fun trySave(record: LockoutRecord): Boolean = withContext(io) {
        try {
            storage.write(record.encode())
            true
        } catch (_: Exception) {
            false
        }
    }

    /** The stored record, put right where it cannot be true; null when the storage fails. */
    private suspend fun load(): LockoutRecord? {
        val text = withContext(io) {
            try {
                Result.success(storage.read())
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        if (text.isFailure) return null
        val stored = LockoutRecord.parse(text.getOrNull())
        val boot = clock.bootCount()
        val now = clock.elapsedRealtime()
        val record = when {
            // Missing or damaged: the longest wait, from now.
            stored == null -> LockoutRecord(MAX_WAIT_FAILURES, boot, now, secretBoot = null)
            // The uptime went back within one boot: that cannot be, so the whole wait starts again.
            !restartedSince(stored, boot) && now < stored.at -> stored.copy(boot = boot, at = now, secretBoot = null)
            else -> return stored
        }
        return if (trySave(record)) record else null
    }

    private fun restartedSince(record: LockoutRecord, boot: Int?) = boot != null && record.boot != null && boot != record.boot

    private fun waitOf(record: LockoutRecord): Long {
        // After a restart the uptime itself is time that has passed since the wrong try for certain.
        val since = if (restartedSince(record, clock.bootCount())) 0 else record.at
        return (delayAfter(record.failures) - (clock.elapsedRealtime() - since)).coerceAtLeast(0)
    }

    private fun triesLeft(record: LockoutRecord) = (FREE_TRIES - record.failures).coerceAtLeast(0)

    public companion object {
        /** Wrong tries in a row before the first wait. */
        public const val FREE_TRIES: Int = 5
        private val STEPS = longArrayOf(30_000, 60_000, 5 * 60_000, 15 * 60_000)
        private const val MAX_WAIT = 60 * 60_000L
        private val MAX_WAIT_FAILURES = FREE_TRIES + STEPS.size + 1
        private const val MAX_FAILURES = 1_000_000

        /** The wait after [failures] wrong tries in a row. */
        internal fun delayAfter(failures: Int): Long = when {
            failures <= FREE_TRIES -> 0
            failures - FREE_TRIES - 1 < STEPS.size -> STEPS[failures - FREE_TRIES - 1]
            else -> MAX_WAIT
        }

        /** A wait as minutes and seconds, "4:59" (Latin digits), rounded up. */
        public fun formatWait(millis: Long): String {
            val s = (millis + 999) / 1000
            return "%d:%02d".format(Locale.ROOT, s / 60, s % 60)
        }
    }
}
