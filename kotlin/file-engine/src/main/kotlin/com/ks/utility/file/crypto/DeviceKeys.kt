package com.ks.utility.file.crypto

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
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
 * Keychain account name, or the DPAPI-protected blob) is written to [referenceFile], in the
 * app's private folder; the key itself is never written to a file.
 */
object DeviceMasterKey {
    private val RANDOM = SecureRandom()

    /**
     * The master key behind [referenceFile], made and stored on first use. Throws
     * [SecretStoreException] when the store refuses or is locked, and [IOException] when the
     * reference file cannot be read or written; never makes a second key over an unreadable one.
     */
    fun loadOrCreate(store: OsSecretStore, referenceFile: Path): SecretKey {
        if (Files.exists(referenceFile)) {
            val reference = Files.readString(referenceFile).trim()
            if (reference.isEmpty()) throw IOException("Empty key reference file")
            return toKey(store.reveal(reference))
        }
        val raw = ByteArray(ChunkedAesGcm.KEY_SIZE_BYTES).also(RANDOM::nextBytes)
        try {
            val reference = store.protect(raw)
            try {
                writeAtomically(referenceFile, reference)
            } catch (e: IOException) {
                runCatching { store.forget(reference) }
                throw e
            }
            return SecretKeySpec(raw, "AES")
        } finally {
            raw.fill(0)
        }
    }

    /**
     * Forgets the master key (for example when the app's data or a profile is removed): every
     * file key wrapped by it, and so every file, can no longer be opened.
     */
    fun destroy(store: OsSecretStore, referenceFile: Path) {
        if (!Files.exists(referenceFile)) return
        val reference = Files.readString(referenceFile).trim()
        if (reference.isNotEmpty()) runCatching { store.forget(reference) }
        Files.deleteIfExists(referenceFile)
    }

    private fun toKey(raw: ByteArray): SecretKey = try {
        if (raw.size != ChunkedAesGcm.KEY_SIZE_BYTES) throw SecretStoreException("The stored master key has the wrong length")
        SecretKeySpec(raw, "AES")
    } finally {
        raw.fill(0)
    }

    private fun writeAtomically(target: Path, text: String) {
        val parent = target.toAbsolutePath().parent
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, ".ks-key-", ".tmp")
        try {
            Files.writeString(tmp, text)
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
