package com.ks.utility.applock

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A cipher for [askBiometric], or why there is none. */
public sealed interface BiometricCipher {
    public class Ready internal constructor(public val cipher: Cipher) : BiometricCipher

    /** The key is gone for good, for example a new fingerprint was enrolled: turn biometric unlock off. */
    public data object Gone : BiometricCipher

    /** Not now (no biometrics enrolled, the Keystore failed): use the PIN or pattern. */
    public data object Unavailable : BiometricCipher
}

/**
 * The Keystore key behind fingerprint or face unlock: AES-256-GCM, usable once per strong biometric
 * check (a prompt with this cipher), only while the phone is unlocked, and destroyed by Android when a
 * new fingerprint or face is enrolled. It seals a copy of the app's own key, or any token whose opening
 * proves the check; a prompt without such a sealed box proves nothing.
 *
 * Call it off the main thread where possible: the Keystore can be slow.
 */
public class BiometricKey(private val alias: String) {
    init {
        require(alias.isNotBlank()) { "The Keystore alias is blank" }
    }

    /** Turning biometric unlock on: a fresh key (an older box can no longer be opened) and its cipher for [seal]. */
    public fun newCipher(): BiometricCipher = try {
        destroy()
        BiometricCipher.Ready(Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, create()) })
    } catch (_: Exception) {
        BiometricCipher.Unavailable
    }

    /** The cipher to [open] a [box] from [seal]. Never makes a key. */
    public fun cipherFor(box: ByteArray): BiometricCipher {
        if (box.size <= NONCE_BYTES + TAG_BITS / 8) return BiometricCipher.Gone
        return try {
            val key = keyStore().getKey(alias, null) as SecretKey? ?: return BiometricCipher.Gone
            BiometricCipher.Ready(
                Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, box, 0, NONCE_BYTES)) },
            )
        } catch (_: KeyPermanentlyInvalidatedException) {
            BiometricCipher.Gone
        } catch (_: UnrecoverableKeyException) {
            BiometricCipher.Gone
        } catch (_: Exception) {
            BiometricCipher.Unavailable
        }
    }

    /** Seals [plain] (wiped by the caller) with a [newCipher] the prompt has confirmed: `nonce | ciphertext | tag`. */
    public fun seal(cipher: Cipher, plain: ByteArray): ByteArray {
        require(plain.isNotEmpty()) { "Nothing to seal" }
        return cipher.iv + cipher.doFinal(plain)
    }

    /** Opens [box] with a [cipherFor] it that the prompt has confirmed; the caller wipes the result. Throws when the box was changed. */
    public fun open(cipher: Cipher, box: ByteArray): ByteArray = cipher.doFinal(box, NONCE_BYTES, box.size - NONCE_BYTES)

    /** Turning biometric unlock off: deletes the key. The app deletes its box. */
    public fun destroy() {
        val store = keyStore()
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun create(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .apply {
                if (Build.VERSION.SDK_INT >= 30) {
                    setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                } else {
                    @Suppress("DEPRECATION")
                    setUserAuthenticationValidityDurationSeconds(-1)
                }
                if (Build.VERSION.SDK_INT >= 28) setUnlockedDeviceRequired(true)
            }
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(spec)
            generateKey()
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}
