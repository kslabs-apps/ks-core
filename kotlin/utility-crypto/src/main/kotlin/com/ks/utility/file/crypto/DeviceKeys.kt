package com.ks.utility.file.crypto

import com.ks.utility.crypto.KeyMissingException
import com.ks.utility.crypto.createAtomically
import com.ks.utility.crypto.isMissing
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A [KeyWrapper] that seals per-file keys with AES-256-GCM under a device master key held in
 * memory (on desktop, the key [DeviceMasterKey] keeps in the OS's secure store).
 *
 * Wrapped form (61 bytes for a 32-byte key): `0x01` | random 96-bit nonce | ciphertext | 128-bit tag,
 * with AAD `"KSWRAP1"` + [context]. Pass the same [context] (for example the app's name and a
 * profile ID) to bind wrapped keys to it; a key wrapped under another context does not unwrap.
 */
class MasterKeyWrapper(
    masterKey: SecretKey,
    context: ByteArray = ByteArray(0),
) : KeyWrapper {
    private val key: SecretKey = masterKey
    private val aad: ByteArray = AAD_PREFIX + context

    override fun wrap(dataKey: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(RANDOM::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(dataKey)
        return ByteBuffer.allocate(1 + NONCE_BYTES + sealed.size).put(FORMAT).put(nonce).put(sealed).array()
    }

    override fun unwrap(wrappedKey: ByteArray): ByteArray {
        if (wrappedKey.size < 1 + NONCE_BYTES + TAG_BITS / 8 || wrappedKey[0] != FORMAT) {
            throw GeneralSecurityException("Not a wrapped key")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, wrappedKey, 1, NONCE_BYTES))
        cipher.updateAAD(aad)
        return cipher.doFinal(wrappedKey, 1 + NONCE_BYTES, wrappedKey.size - 1 - NONCE_BYTES)
    }

    private companion object {
        const val FORMAT: Byte = 1
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        val AAD_PREFIX = "KSWRAP1".toByteArray(Charsets.US_ASCII)
        val RANDOM = SecureRandom()
    }
}

/**
 * The desktop device master key, one per app and per OS user: 32 random bytes kept in the OS's
 * secure store ([OsSecretStore]: macOS Keychain, Windows DPAPI). Only the store's reference (a
 * Keychain account name, or the DPAPI-protected blob) is written to the reference file, in the
 * app's private folder; the key itself is never written to a file.
 *
 * Opening the key there is and making a new one are two calls ([openExisting], [createNew]): an app
 * that already has data under the key calls only the first (specs/encryption-standard.md).
 */
object DeviceMasterKey {
    private const val KEY_BYTES = 32
    private val RANDOM = SecureRandom()

    /**
     * The master key behind [referenceFile]; never makes one. Throws [KeyMissingException] when there is
     * no reference file, [SecretStoreException] when the store refuses, is locked or lost the key, and
     * [IOException] when the reference file is empty or cannot be read.
     */
    fun openExisting(store: OsSecretStore, referenceFile: Path): SecretKey = toKey(openBytes(store, referenceFile))

    /**
     * Makes, stores and reads back a new master key, then writes its reference. Only for an app that has
     * no data under an earlier one. Throws, and leaves nothing behind, when [referenceFile] exists or cannot
     * be written, or when the store does not give back the same key.
     */
    fun createNew(store: OsSecretStore, referenceFile: Path): SecretKey = toKey(createBytes(store, referenceFile))

    /**
     * [createNew] when there is certainly no [referenceFile], [openExisting] in every other case: an error
     * is never taken for "no key yet". It cannot know whether the app has data, so an app that can tell
     * uses the two calls above.
     */
    fun loadOrCreate(store: OsSecretStore, referenceFile: Path): SecretKey = toKey(loadOrCreateBytes(store, referenceFile))

    /**
     * Forgets the master key (for example when the app's data or a profile is removed): every
     * file key wrapped by it, and so every file, can no longer be opened.
     */
    fun destroy(store: OsSecretStore, referenceFile: Path) {
        if (isMissing(referenceFile)) return
        val reference = Files.readString(referenceFile).trim()
        if (reference.isNotEmpty()) runCatching { store.forget(reference) }
        Files.deleteIfExists(referenceFile)
    }

    internal fun loadOrCreateBytes(store: OsSecretStore, referenceFile: Path): ByteArray =
        if (isMissing(referenceFile)) createBytes(store, referenceFile) else openBytes(store, referenceFile)

    /** The raw key; the caller wipes it. */
    internal fun openBytes(store: OsSecretStore, referenceFile: Path): ByteArray {
        val reference = try {
            Files.readString(referenceFile).trim()
        } catch (_: NoSuchFileException) {
            throw KeyMissingException("There is no key reference file")
        }
        if (reference.isEmpty()) throw IOException("Empty key reference file")
        val raw = store.reveal(reference)
        if (raw.size != KEY_BYTES) {
            raw.fill(0)
            throw SecretStoreException("The stored master key has the wrong length")
        }
        return raw
    }

    private fun createBytes(store: OsSecretStore, referenceFile: Path): ByteArray {
        if (!isMissing(referenceFile)) throw FileAlreadyExistsException(referenceFile.toString())
        val raw = ByteArray(KEY_BYTES).also(RANDOM::nextBytes)
        var reference: String? = null
        var done = false
        try {
            reference = store.protect(raw)
            if (reference.isBlank()) throw SecretStoreException("The secure store gave no reference")
            val back = store.reveal(reference)
            val same = MessageDigest.isEqual(raw, back)
            back.fill(0)
            if (!same) throw SecretStoreException("The secure store did not keep the key")
            createAtomically(referenceFile, reference.toByteArray())
            done = true
            return raw
        } finally {
            // Nothing was sealed under this key yet: take the entry back instead of leaving it behind.
            if (!done) {
                raw.fill(0)
                reference?.let { runCatching { store.forget(it) } }
            }
        }
    }

    private fun toKey(raw: ByteArray): SecretKey = try {
        SecretKeySpec(raw, "AES")
    } finally {
        raw.fill(0)
    }
}
