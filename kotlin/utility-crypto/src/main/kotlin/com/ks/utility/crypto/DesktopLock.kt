package com.ks.utility.crypto

import com.ks.utility.applock.Kdf
import com.ks.utility.applock.Secrets
import com.ks.utility.applock.wipe
import com.ks.utility.file.crypto.DeviceMasterKey
import com.ks.utility.file.crypto.OsSecretStore
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.Properties
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class SecretKind { PIN, PATTERN, PASSWORD }

sealed interface Unlock {
    /** The right secret. The app wipes [dataKey] when it locks. */
    class Open(val dataKey: ByteArray) : Unlock
    data class Wrong(val waitMillis: Long) : Unlock
    data class Wait(val waitMillis: Long) : Unlock

    /** The lock file, the key reference or the OS's secure store cannot be read. Nothing is reset, and the try is not counted. */
    data object Unavailable : Unlock
}

/**
 * The desktop app lock. A random data key is sealed under HMAC(device key, PBKDF2(secret)): neither
 * the secret nor the files alone open the data, and copied files are useless on another computer.
 * PBKDF2 and the OS store run on [io], never on the interface thread. A wrong secret fails the GCM
 * tag, so no verifier is stored. After [FREE_TRIES] wrong tries each further one waits, longer each time.
 *
 * **Not a protection against other programs of the same user:** they can read the device key as the app
 * does and then try every short PIN (specs/encryption-standard.md, "What this does not protect").
 *
 * @param file the lock file, in the app's private folder.
 * @param store the OS's secure store under this app's and this variant's own service name.
 * @param keyReference where the store's reference to the device key is kept.
 * @param dataExists whether the app has data under an earlier data key, for example
 * `{ !isMissing(database) }`. While it says so, [create] makes no new key.
 */
class DesktopLock(
    private val file: Path,
    private val store: OsSecretStore,
    private val keyReference: Path,
    private val dataExists: () -> Boolean,
    private val iterations: Int = Kdf.ITERATIONS,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    /** Whether there is a lock file. True also when that cannot be told: an error is not a new start. */
    val isSetUp: Boolean
        get() = try {
            !isMissing(file)
        } catch (_: IOException) {
            true
        }

    /** The lock file is gone but data is there, or that cannot be told: offer no new secret, say that the key is missing. */
    val isKeyLost: Boolean
        get() = try {
            !isSetUp && dataExists()
        } catch (_: IOException) {
            true
        }

    val kind: SecretKind? get() = load()?.getProperty("kind")?.let { runCatching { SecretKind.valueOf(it) }.getOrNull() }

    fun accepts(kind: SecretKind, secret: CharArray): Boolean = when (kind) {
        SecretKind.PIN -> Secrets.isPin(secret)
        SecretKind.PATTERN -> Secrets.isPattern(secret)
        SecretKind.PASSWORD -> secret.size >= MIN_PASSWORD
    }

    /**
     * Sets the first secret and returns the new data key. Never replaces an existing lock, and throws
     * [KeyMissingException] when there is data already. Every other failure is an `IOException` too, and
     * leaves no lock behind.
     */
    suspend fun create(kind: SecretKind, secret: CharArray): ByteArray = mutex.withLock {
        withContext(io) {
            check(isMissing(file)) { "A lock already exists" }
            require(accepts(kind, secret)) { "The secret is too short" }
            if (dataExists()) throw KeyMissingException("There is data, but the lock that holds its key is gone")
            val salt = Kdf.newSalt()
            val dataKey = ByteArray(Kdf.KEY_BYTES).also(SecureRandom()::nextBytes)
            var done = false
            try {
                val wrapping = wrappingKey(secret, salt, iterations) { DeviceMasterKey.loadOrCreateBytes(store, keyReference) }
                try {
                    val sealed = Seal.seal(wrapping, PURPOSE, dataKey)
                    val record = Properties().apply {
                        setProperty("kind", kind.name)
                        setProperty("salt", encode(salt))
                        setProperty("iterations", iterations.toString())
                        setProperty("key", encode(sealed))
                    }
                    createAtomically(file, bytes(record))
                    checkWritten(wrapping, dataKey)
                } finally {
                    wrapping.wipe()
                }
                done = true
                dataKey
            } finally {
                if (!done) dataKey.wipe()
            }
        }
    }

    suspend fun unlock(secret: CharArray): Unlock = mutex.withLock {
        withContext(io) {
            val record = load() ?: return@withContext Unlock.Unavailable
            val before = record.clone() as Properties
            val failures = record.getProperty("failures")?.toIntOrNull() ?: 0
            val last = record.getProperty("failedAt")?.toLongOrNull() ?: 0L
            // A clock set back never shortens the wait, and never makes it longer than the step.
            val wait = (delayAfter(failures) - (now() - last).coerceAtLeast(0)).coerceAtLeast(0)
            if (wait > 0) return@withContext Unlock.Wait(wait)
            // Counted before the check, so closing the app during it does not give a free try.
            record.setProperty("failures", (failures + 1).toString())
            record.setProperty("failedAt", now().toString())
            if (!save(record)) return@withContext Unlock.Unavailable
            val dataKey = try {
                openDataKey(record, secret)
            } catch (_: GeneralSecurityException) {
                return@withContext Unlock.Wrong(delayAfter(failures + 1))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                save(before)
                return@withContext Unlock.Unavailable
            }
            record.remove("failures")
            record.remove("failedAt")
            // If this fails, the count stays one too high: stricter, and the data opens all the same.
            save(record)
            Unlock.Open(dataKey)
        }
    }

    private suspend fun openDataKey(record: Properties, secret: CharArray): ByteArray {
        val sealed = decode(record.getProperty("key"))
        if (sealed.size != Kdf.KEY_BYTES + Seal.OVERHEAD_BYTES) throw IOException("The lock file is damaged")
        // Opens the device key there is: a missing one is an error, never a reason for a new one.
        val wrapping = wrappingKey(secret, decode(record.getProperty("salt")), record.getProperty("iterations").toInt()) {
            DeviceMasterKey.openBytes(store, keyReference)
        }
        return try {
            Seal.open(wrapping, PURPOSE, sealed)
        } finally {
            wrapping.wipe()
        }
    }

    private suspend fun wrappingKey(secret: CharArray, salt: ByteArray, rounds: Int, deviceKey: () -> ByteArray): ByteArray {
        val stretched = Kdf.derive(secret, salt, rounds)
        var device: ByteArray? = null
        return try {
            device = deviceKey()
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(device, "HmacSHA256"))
                doFinal(stretched)
            }
        } finally {
            stretched.wipe()
            device?.wipe()
        }
    }

    /** Reads the new lock file back and opens it, before anything is sealed under [dataKey]. */
    private fun checkWritten(wrapping: ByteArray, dataKey: ByteArray) {
        val same = runCatching {
            val back = Seal.open(wrapping, PURPOSE, decode(load()!!.getProperty("key")))
            back.contentEquals(dataKey).also { back.wipe() }
        }.getOrDefault(false)
        if (!same) {
            Files.deleteIfExists(file)
            throw IOException("The lock file was not written correctly")
        }
    }

    private fun load(): Properties? =
        runCatching { Properties().apply { load(StringReader(Files.readString(file))) } }.getOrNull()

    private fun save(record: Properties): Boolean = try {
        writeAtomically(file, bytes(record))
        true
    } catch (_: IOException) {
        false
    }

    private fun bytes(record: Properties) = StringWriter().also { record.store(it, null) }.toString().toByteArray()
    private fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun decode(text: String) = Base64.getDecoder().decode(text)

    companion object {
        const val FREE_TRIES = 5
        const val MIN_PASSWORD = 6
        private const val PURPOSE = "data-key"

        fun delayAfter(failures: Int): Long = when {
            failures < FREE_TRIES -> 0
            failures == FREE_TRIES -> 30_000
            failures == FREE_TRIES + 1 -> 60_000
            failures == FREE_TRIES + 2 -> 300_000
            else -> 900_000
        }
    }
}
