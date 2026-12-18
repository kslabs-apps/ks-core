package com.ks.utility.appupdate

import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The checker for runtimes without Ed25519 (Android before 14), against the RFC's own examples and the JDK. */
class Ed25519Test {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun spki(key: String) = hex("302a300506032b6570032100$key")

    /** RFC 8032, section 7.1: key, message, signature. */
    private val vectors = listOf(
        Triple(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        ),
        Triple(
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        ),
        Triple(
            "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025", "af82",
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
        ),
    )

    @Test fun theRfcsExamplesAreValid() {
        for ((key, message, signature) in vectors) assertTrue(Ed25519.verify(spki(key), hex(message), hex(signature)), key)
    }

    @Test fun oneChangedBitAnywhereIsInvalid() {
        val (key, message, signature) = vectors[2]
        for (i in 0 until 64) {
            val s = hex(signature).also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertFalse(Ed25519.verify(spki(key), hex(message), s), "byte $i")
        }
        assertFalse(Ed25519.verify(spki(key), hex("af83"), hex(signature)))
        assertFalse(Ed25519.verify(spki(vectors[0].first), hex(message), hex(signature)))
    }

    @Test fun aSecondFormOfTheSameSignatureIsInvalid() {
        val (key, message, signature) = vectors[1]
        val order = java.math.BigInteger("7237005577332262213973186563042994240857116359379907606001950938285454250989")
        val s = hex(signature)
        val larger = (java.math.BigInteger(1, s.copyOfRange(32, 64).reversedArray()) + order).toByteArray().reversedArray().copyOf(32)
        assertFalse(Ed25519.verify(spki(key), hex(message), s.copyOf(32) + larger))
    }

    @Test fun wrongSizesAndKeysAreInvalid() {
        val (key, message, signature) = vectors[0]
        assertFalse(Ed25519.verify(spki(key).copyOf(43), hex(message), hex(signature)))
        assertFalse(Ed25519.verify(hex(key), hex(message), hex(signature)))
        assertFalse(Ed25519.verify(spki(key), hex(message), hex(signature).copyOf(63)))
        assertFalse(Ed25519.verify(spki("ff".repeat(32)), hex(message), hex(signature)))
    }

    @Test fun itAgreesWithTheJdk() {
        repeat(20) { round ->
            val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val message = ByteArray(round * 37) { (it * round).toByte() }
            val signature = Signature.getInstance("Ed25519").run { initSign(pair.private); update(message); sign() }
            assertTrue(Ed25519.verify(pair.public.encoded, message, signature), "round $round")
            assertFalse(Ed25519.verify(pair.public.encoded, message + 1, signature), "round $round")
        }
    }

    @Test fun theSuitesKeysAreReadable() {
        for (key in DesktopInstaller.SUITE_PUBLIC_KEYS) assertEquals(44, Base64.getDecoder().decode(key).size)
    }
}
