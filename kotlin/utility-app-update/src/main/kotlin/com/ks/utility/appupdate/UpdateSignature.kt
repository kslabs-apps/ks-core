package com.ks.utility.appupdate

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Our own signature of a release (specs/app-update.md, "Signed updates"): the release workflow
 * signs the release's `SHA256SUMS` with the suite's update key (Ed25519) and attaches the
 * signature, so an app can tell a release the workflow made from files someone else put there.
 *
 * Works on every system: where the runtime has no Ed25519 (Android before 14, a packaged app without
 * the JDK module `jdk.crypto.ec`) the signature is checked by [Ed25519].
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

        /** Not returned any more: [Ed25519] answers where the runtime cannot. Kept for apps that name it. */
        UNAVAILABLE,
    }

    /**
     * Whether [signature] (the text of [SIGNATURE_NAME]) signs [sums] with one of [publicKeys]:
     * each an Ed25519 public key in base64 (X.509 `SubjectPublicKeyInfo`, as ks-utility's
     * `update-sign.mjs keygen` prints it). An app lists two, the key in use and a spare.
     */
    fun check(sums: ByteArray, signature: String, publicKeys: List<String>): Check {
        val signed = decode(signature) ?: return Check.INVALID
        val valid = publicKeys.any { text ->
            val encoded = decode(text) ?: return@any false
            platformSays(sums, signed, encoded) || Ed25519.verify(encoded, sums, signed)
        }
        return if (valid) Check.VALID else Check.INVALID
    }

    /**
     * The system's own Ed25519, false when it has none or says no. Android has it only in its newest
     * versions, and some offer a provider that takes keys of its own store only; [Ed25519] then decides.
     */
    private fun platformSays(sums: ByteArray, signed: ByteArray, key: ByteArray): Boolean = try {
        Signature.getInstance(ALGORITHM).run {
            initVerify(KeyFactory.getInstance(ALGORITHM).generatePublic(X509EncodedKeySpec(key)))
            update(sums)
            verify(signed)
        }
    } catch (_: GeneralSecurityException) {
        false
    } catch (_: RuntimeException) {
        false // a provider's own failure (ProviderException)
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
