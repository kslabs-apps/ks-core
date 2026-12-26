package com.ks.utility.applock

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Fills the array with zeros, so a key does not stay in memory after use. */
public fun ByteArray.wipe(): Unit = fill(0)

/** Fills the array with zeros, so a PIN, pattern or password does not stay in memory after use. */
public fun CharArray.wipe(): Unit = fill('\u0000')

/**
 * Turns a PIN, pattern or password into key bytes: PBKDF2-HMAC-SHA256 with a random salt, on
 * [Dispatchers.Default] (it takes a noticeable part of a second by design). Built into Android and the JDK, no library.
 *
 * The app keeps the salt and the iteration count beside whatever the key seals, and wipes both the
 * secret and the returned key.
 */
public object Kdf {
    /** The least number of rounds this module derives with, or accepts in a stored verifier. */
    public const val MIN_ITERATIONS: Int = 210_000

    /** The rounds for a new secret (OWASP 2023). */
    public const val ITERATIONS: Int = 600_000

    /** The most rounds accepted, so a damaged count cannot keep the device busy for minutes. */
    public const val MAX_ITERATIONS: Int = 10_000_000

    public const val SALT_BYTES: Int = 16
    public const val KEY_BYTES: Int = 32
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"

    /** A new random salt. Every secret, and every use of a secret, gets its own. */
    public fun newSalt(): ByteArray = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)

    /** The key for [secret]; the caller wipes both. */
    public suspend fun derive(
        secret: CharArray,
        salt: ByteArray,
        iterations: Int = ITERATIONS,
        bytes: Int = KEY_BYTES,
    ): ByteArray {
        require(salt.size >= SALT_BYTES) { "The salt is too short" }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "The iteration count is out of range" }
        require(bytes >= KEY_BYTES) { "The key is too short" }
        return withContext(Dispatchers.Default) { pbkdf2(secret, salt, iterations, bytes) }
    }

    /** Without the limits above: internal, for the published test vector. */
    internal fun pbkdf2(secret: CharArray, salt: ByteArray, iterations: Int, bytes: Int): ByteArray {
        require(secret.isNotEmpty()) { "The secret is empty" }
        val spec = PBEKeySpec(secret, salt, iterations, bytes * 8)
        try {
            return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}

/** A stored verifier that is damaged, of another format, or weaker than this module accepts. */
public class VerifierUnreadableException : Exception("The stored verifier cannot be used")

/**
 * Checks a secret without storing it, for an app whose lock is a gate in front of its screens. The
 * stored bytes are `"KSPV" | version | iterations | salt | PBKDF2 output`, with a salt of their own.
 *
 * - A short PIN has few values, so whoever can read these bytes can try them all in minutes. Keep them
 *   sealed by a Keystore key, in storage that is not backed up (specs/applock-android.md).
 * - Never use the verifier's bytes as a key: derive keys with [Kdf.derive] and another salt.
 * - Call [verify] only inside `Lockout.attempt` (`com.ks:utility-applock-android`), so that every guess is counted.
 */
public object SecretVerifier {
    private val MAGIC = "KSPV".toByteArray(Charsets.US_ASCII)
    private const val VERSION: Byte = 1
    private const val SALT_AT = 4 + 1 + 4
    private const val HASH_AT = SALT_AT + Kdf.SALT_BYTES
    private const val SIZE = HASH_AT + Kdf.KEY_BYTES

    /** The bytes to store for [secret], which the caller wipes. */
    public suspend fun create(secret: CharArray, iterations: Int = Kdf.ITERATIONS): ByteArray {
        val salt = Kdf.newSalt()
        val hash = Kdf.derive(secret, salt, iterations)
        val count = ByteArray(4) { (iterations ushr (24 - 8 * it)).toByte() }
        return (MAGIC + VERSION + count + salt + hash).also { hash.wipe() }
    }

    /**
     * Whether [secret] (wiped by the caller) is the one [stored] was made from, compared in constant time.
     * @throws VerifierUnreadableException when [stored] is damaged or has fewer than [Kdf.MIN_ITERATIONS]
     * rounds: the app must stay locked.
     */
    public suspend fun verify(secret: CharArray, stored: ByteArray): Boolean {
        if (stored.size != SIZE || !stored.copyOf(4).contentEquals(MAGIC) || stored[4] != VERSION) throw VerifierUnreadableException()
        val iterations = (5..8).fold(0) { n, i -> (n shl 8) or (stored[i].toInt() and 0xff) }
        if (iterations !in Kdf.MIN_ITERATIONS..Kdf.MAX_ITERATIONS) throw VerifierUnreadableException()
        if (secret.isEmpty()) return false
        val expected = stored.copyOfRange(HASH_AT, SIZE)
        val hash = Kdf.derive(secret, stored.copyOfRange(SALT_AT, HASH_AT), iterations)
        try {
            return MessageDigest.isEqual(expected, hash)
        } finally {
            hash.wipe()
            expected.wipe()
        }
    }
}
