package com.ks.utility.applock

import android.content.Context
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where the app keeps [PhoneLockRecovery]'s one short text, under the same rules as [LockoutStorage]. */
public interface RecoveryStorage {
    public fun read(): String?
    public fun write(text: String)
}

/** Something to tell the person once, until [PhoneLockRecovery.noticeSeen]. */
public enum class RecoveryNotice {
    /** The recovery was prepared by itself, for a lock from before it existed. */
    PREPARED,

    /** The phone's lock was removed, so the recovery is off. */
    PHONE_LOCK_REMOVED,
}

public data class RecoveryState(val on: Boolean, val notice: RecoveryNotice?)

/** What became of [PhoneLockRecovery.open]. */
public enum class RecoveryResult {
    OPENED,

    /** The phone's question was closed without success. */
    CLOSED,

    /** The recovery is off, or Android destroyed its key because the phone's lock was removed. */
    GONE,

    /** The Keystore or the storage failed: try again later. */
    NOT_NOW,
}

/** The stored text: `1;box;notice;digest`, `-` for none. No box: the person or a removed phone lock switched it off. */
internal class RecoveryRecord(val box: ByteArray?, val notice: RecoveryNotice?, val digest: ByteArray? = null) {
    fun encode(): String = listOf("1", box.text(), notice?.name ?: "-", digest.text()).joinToString(";")

    private fun ByteArray?.text() = this?.let(Base64.getEncoder()::encodeToString) ?: "-"

    companion object {
        /** A damaged text counts as switched off. */
        fun parse(text: String): RecoveryRecord {
            val parts = text.split(';')
            if (parts.size != 4 || parts[0] != "1") return RecoveryRecord(null, null)
            fun bytes(part: String) = part.takeIf { it != "-" }?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            return RecoveryRecord(bytes(parts[1]), RecoveryNotice.entries.firstOrNull { it.name == parts[2] }, bytes(parts[3]))
        }
    }
}

/**
 * "Forgot PIN?" through the phone's own lock (specs/applock-android.md, "Forgot PIN"). It keeps a copy of the
 * app's key, or a random token, in a box that opens only right after the person confirmed the phone's PIN,
 * pattern, password, or a strong fingerprint or face. [open] gives the content; that is the proof, a
 * prompt alone is none. Then the app lets the person set a new lock.
 *
 * With `keepDigest` the SHA-256 of the content is kept beside the box, and only a content that matches it
 * opens: for a random token, which the app cannot check itself. An app that seals its real key checks that
 * key against its data instead.
 *
 * It never touches the app's lock, and a failure of its own never makes a new key for an old box. Make one
 * per process.
 */
public class PhoneLockRecovery internal constructor(
    private val storage: RecoveryStorage,
    private val key: RecoverySeal,
    private val phoneLock: () -> PhoneLock,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val keepDigest: Boolean = false,
) {
    public constructor(alias: String, storage: RecoveryStorage, context: Context, keepDigest: Boolean = false) :
        this(storage, PhoneLockKey(alias), context.applicationContext.let { app -> { phoneLock(app) } }, keepDigest = keepDigest)

    private val mutex = Mutex()
    private val _state = MutableStateFlow(runCatching { storage.read() }.getOrNull().toState())
    public val state: StateFlow<RecoveryState> = _state.asStateFlow()

    /** Whether tapping "Forgot PIN?" can ask the phone's question now. */
    public fun usable(): Boolean = _state.value.on && phoneLock() == PhoneLock.READY

    /**
     * After every normal unlock, with [secret] (the caller wipes it). Prepares the recovery when nobody has
     * decided about it yet and the phone has a lock, and switches it off when the phone's lock was removed.
     * Both leave a [RecoveryNotice].
     */
    public suspend fun afterUnlock(secret: ByteArray): Unit = locked {
        val text = try { storage.read() } catch (_: Exception) { return@locked }
        val record = text?.let(RecoveryRecord::parse)
        when {
            record == null -> if (phoneLock() == PhoneLock.READY) prepare(secret, RecoveryNotice.PREPARED)
            // Off: a key that could not be destroyed then goes now.
            record.box == null -> runCatching { key.destroy() }
            phoneLock() == PhoneLock.NONE || key.cipherFor(record.box) is BiometricCipher.Gone -> switchOff(RecoveryNotice.PHONE_LOCK_REMOVED)
        }
    }

    /** Switches it on with [secret] (the caller wipes it), only right after the app's lock was opened or set. False: not now, it is off. */
    public suspend fun turnOn(secret: ByteArray): Boolean = locked { phoneLock() == PhoneLock.READY && prepare(secret, null) }

    /**
     * Switches it off for good and destroys the key, only right after the app's lock was opened or set. False:
     * it was not saved. A key that the Keystore did not destroy opens nothing without the box, and goes at the
     * next [afterUnlock].
     */
    public suspend fun turnOff(): Boolean = locked { switchOff(null) }

    public suspend fun noticeSeen(): Unit = locked {
        val record = runCatching { storage.read() }.getOrNull()?.let(RecoveryRecord::parse) ?: return@locked
        save(RecoveryRecord(record.box, null, record.digest))
    }

    /**
     * Opens the box after the phone's question, which [ask] shows with [askPhoneLock]. [use] gets the content,
     * which is wiped when it returns; it is not cancelled half-way.
     */
    public suspend fun open(ask: suspend (Cipher) -> BiometricResult, use: suspend (ByteArray) -> Unit): RecoveryResult {
        val text = withContext(io) { runCatching { storage.read() } }.getOrElse { return RecoveryResult.NOT_NOW }
        val record = text?.let(RecoveryRecord::parse)
        val box = record?.box
        if (box == null || phoneLock() != PhoneLock.READY) return RecoveryResult.GONE
        val cipher = when (val c = withContext(io) { key.cipherFor(box) }) {
            is BiometricCipher.Ready -> c.cipher
            BiometricCipher.Gone -> return RecoveryResult.GONE
            BiometricCipher.Unavailable -> return RecoveryResult.NOT_NOW
        }
        val confirmed = ask(cipher) as? BiometricResult.Confirmed ?: return RecoveryResult.CLOSED
        return withContext(NonCancellable) {
            val content = withContext(io) { runCatching { key.open(confirmed.cipher, box) } }.getOrNull() ?: return@withContext RecoveryResult.NOT_NOW
            try {
                if (keepDigest && !MessageDigest.isEqual(digest(content), record.digest)) return@withContext RecoveryResult.NOT_NOW
                use(content)
            } finally {
                content.wipe()
            }
            RecoveryResult.OPENED
        }
    }

    private fun prepare(secret: ByteArray, notice: RecoveryNotice?): Boolean {
        val box = try { key.seal(secret) } catch (_: Exception) { null }
        if (box != null && save(RecoveryRecord(box, notice, if (keepDigest) digest(secret) else null))) return true
        // An earlier box, if there was one, lost its key.
        runCatching { key.destroy() }
        if (_state.value.on) save(RecoveryRecord(null, null))
        return false
    }

    private fun digest(content: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(content)

    private fun switchOff(notice: RecoveryNotice?): Boolean {
        runCatching { key.destroy() }
        return save(RecoveryRecord(null, notice))
    }

    /** Saved and read back. */
    private fun save(record: RecoveryRecord): Boolean {
        val text = record.encode()
        val saved = runCatching { storage.write(text); storage.read() == text }.getOrDefault(false)
        if (saved) _state.value = text.toState()
        return saved
    }

    private fun String?.toState() = this?.let(RecoveryRecord::parse).let { RecoveryState(on = it?.box != null, notice = it?.notice) }

    private suspend fun <T> locked(block: () -> T): T = withContext(NonCancellable) { mutex.withLock { withContext(io) { block() } } }
}
