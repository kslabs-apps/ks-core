package com.ks.utility.crypto

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A small secret or record under AES-256-GCM: a 12-byte random nonce, then the sealed bytes with their
 * 16-byte tag. The purpose is authenticated, so bytes sealed for one use do not open for another. For
 * files use `ChunkedAesGcm` (`com.ks:file-engine`).
 */
object Seal {
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16

    /** How many bytes longer the sealed form is. */
    const val OVERHEAD_BYTES: Int = NONCE_BYTES + TAG_BYTES

    fun seal(key: ByteArray, purpose: String, plain: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(SecureRandom()::nextBytes)
        return nonce + cipher(Cipher.ENCRYPT_MODE, key, purpose, nonce).doFinal(plain)
    }

    /** Throws [GeneralSecurityException] for a wrong key, another purpose or changed bytes. */
    fun open(key: ByteArray, purpose: String, sealed: ByteArray): ByteArray {
        if (sealed.size < OVERHEAD_BYTES) throw GeneralSecurityException("Not sealed bytes")
        return cipher(Cipher.DECRYPT_MODE, key, purpose, sealed.copyOf(NONCE_BYTES))
            .doFinal(sealed, NONCE_BYTES, sealed.size - NONCE_BYTES)
    }

    private fun cipher(mode: Int, key: ByteArray, purpose: String, nonce: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            updateAAD(purpose.toByteArray())
        }
}
