package com.ks.utility.file.crypto.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.ks.utility.file.crypto.KeyWrapper
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android's [KeyWrapper] (specs/encrypted-store.md): per-file keys are sealed with AES-256-GCM by a
 * device key that lives in the Android Keystore and can never be exported (hardware-backed where
 * the device has it). The key belongs to this app and this Android user; uninstalling the app or
 * [deleteKey] destroys it, and with it every file key it wrapped.
 *
 * Wrapped form: `0x01` | 12-byte IV chosen by the Keystore | ciphertext | 128-bit tag, with AAD
 * `"KSWRAP1"` + [context] (for example a profile ID), as the desktop `MasterKeyWrapper`.
 *
 * The key needs no screen lock or user authentication, so downloads keep playing offline; a host
 * that wants more can pass [unlockedDeviceRequired] (Android 9+: wrap and unwrap only while the
 * device is unlocked).
 */
class AndroidKeystoreKeyWrapper(
    private val alias: String,
    context: ByteArray = ByteArray(0),
    private val unlockedDeviceRequired: Boolean = false,
) : KeyWrapper {
    private val aad: ByteArray = AAD_PREFIX + context

    init {
        require(alias.isNotBlank()) { "Keystore alias must not be blank" }
    }

    override fun wrap(dataKey: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // The Keystore picks the IV itself (randomized encryption is required by default).
        cipher.init(Cipher.ENCRYPT_MODE, deviceKey())
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(dataKey)
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) throw GeneralSecurityException("Unexpected Keystore IV")
        return ByteBuffer.allocate(1 + IV_BYTES + sealed.size).put(FORMAT).put(iv).put(sealed).array()
    }

    override fun unwrap(wrappedKey: ByteArray): ByteArray {
        if (wrappedKey.size < 1 + IV_BYTES + TAG_BITS / 8 || wrappedKey[0] != FORMAT) {
            throw GeneralSecurityException("Not a wrapped key")
        }
        val key = existingKey() ?: throw GeneralSecurityException("The device key is gone")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, wrappedKey, 1, IV_BYTES))
        cipher.updateAAD(aad)
        return cipher.doFinal(wrappedKey, 1 + IV_BYTES, wrappedKey.size - 1 - IV_BYTES)
    }

    /** Whether the device key exists (it is made on the first [wrap]). */
    fun hasKey(): Boolean = existingKey() != null

    /** Deletes the device key: every file key it wrapped, and so every file, can no longer be opened. */
    fun deleteKey() {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    private fun existingKey(): SecretKey? {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        return (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    @Synchronized
    private fun deviceKey(): SecretKey = existingKey() ?: run {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .apply { if (unlockedDeviceRequired && android.os.Build.VERSION.SDK_INT >= 28) setUnlockedDeviceRequired(true) }
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(spec)
            generateKey()
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val FORMAT: Byte = 1
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        val AAD_PREFIX = "KSWRAP1".toByteArray(Charsets.US_ASCII)
    }
}
