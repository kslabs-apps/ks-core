package com.ks.utility.appupdate

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.NoSuchAlgorithmException
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Our own signature of a release (specs/app-update.md, "Signed updates"): the release workflow
 * signs the release's `SHA256SUMS` with the suite's update key (Ed25519) and attaches the
 * signature, so an app can tell a release the workflow made from files someone else put there.
 *
 * A packaged desktop app needs the JDK module `jdk.crypto.ec` in its runtime on JDK 17.
 */
object UpdateSignature {
    /** The release's list of checksums. */
    const val SUMS_NAME = "SHA256SUMS"

    /** Its signature: 64 bytes in base64, one line. */
    const val SIGNATURE_NAME = "SHA256SUMS.sig"

    enum class Check {
        VALID,

        /** Not a signature of these bytes by any of the keys. */
        INVALID,

        /** This runtime has no Ed25519, so nothing can be said. */
        UNAVAILABLE,
    }

    /**
     * Whether [signature] (the text of [SIGNATURE_NAME]) signs [sums] with one of [publicKeys]:
     * each an Ed25519 public key in base64 (X.509 `SubjectPublicKeyInfo`, as ks-utility's
     * `update-sign.mjs keygen` prints it). An app lists two, the key in use and a spare.
     */
    fun check(sums: ByteArray, signature: String, publicKeys: List<String>): Check {
        val verifier: Signature
        val keys: KeyFactory
        try {
            verifier = Signature.getInstance(ALGORITHM)
            keys = KeyFactory.getInstance(ALGORITHM)
        } catch (_: NoSuchAlgorithmException) {
            return Check.UNAVAILABLE
        }
        val signed = decode(signature) ?: return Check.INVALID
        val valid = publicKeys.any { text ->
            val encoded = decode(text) ?: return@any false
            try {
                verifier.initVerify(keys.generatePublic(X509EncodedKeySpec(encoded)))
                verifier.update(sums)
                verifier.verify(signed)
            } catch (_: GeneralSecurityException) {
                false
            }
        }
        return if (valid) Check.VALID else Check.INVALID
    }

    /** The SHA-256 that [sums] lists for the file [name]; null when it lists none, or two that differ. */
    fun checksum(sums: ByteArray, name: String): String? =
        sums.decodeToString().lineSequence()
            .mapNotNull { LINE.matchEntire(it.trimEnd('\r')) }
            .filter { it.groupValues[2] == name }
            .map { it.groupValues[1].lowercase() }
            .toSet().singleOrNull()

    private fun decode(text: String): ByteArray? = runCatching { Base64.getDecoder().decode(text.trim()) }.getOrNull()

    private const val ALGORITHM = "Ed25519"

    /** `sha256sum`'s line: the digest, two spaces (or a space and `*`), the name. */
    private val LINE = Regex("^([0-9a-fA-F]{64}) [ *](.+)$")
}
