package com.ks.utility.applock

import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class KdfTest {
    private val least = Kdf.MIN_ITERATIONS
    private val salt = ByteArray(Kdf.SALT_BYTES) { it.toByte() }

    @Test fun pbkdf2MatchesTheRfc7914Vector() {
        // RFC 7914, section 11: PBKDF2-HMAC-SHA256, P = "passwd", S = "salt", c = 1, dkLen = 64.
        val key = Kdf.pbkdf2("passwd".toCharArray(), "salt".toByteArray(), iterations = 1, bytes = 64)
        assertEquals(
            "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc" +
                "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783",
            key.joinToString("") { "%02x".format(it) },
        )
    }

    @Test fun roundsHaveAFloorAndTheDefaultIsAboveIt() = runBlocking<Unit> {
        assertTrue(Kdf.MIN_ITERATIONS >= 210_000)
        assertTrue(Kdf.ITERATIONS >= Kdf.MIN_ITERATIONS)
        for (n in listOf(0, 1, least - 1, Kdf.MAX_ITERATIONS + 1)) {
            assertFailsWith<IllegalArgumentException> { Kdf.derive("1234".toCharArray(), salt, n) }
        }
        assertFailsWith<IllegalArgumentException> { Kdf.derive("1234".toCharArray(), ByteArray(8), least) }
        assertFailsWith<IllegalArgumentException> { Kdf.derive(CharArray(0), salt, least) }
    }

    @Test fun theKeyDependsOnTheSecretAndTheSalt() = runBlocking {
        val key = Kdf.derive("1234".toCharArray(), salt, least)
        assertEquals(Kdf.KEY_BYTES, key.size)
        assertContentEquals(key, Kdf.derive("1234".toCharArray(), salt, least))
        assertFalse(key.contentEquals(Kdf.derive("1235".toCharArray(), salt, least)))
        assertFalse(key.contentEquals(Kdf.derive("1234".toCharArray(), Kdf.newSalt(), least)))
    }

    @Test fun theCallingThreadStaysFreeWhileDeriving() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { ui ->
            runBlocking(ui) {
                val key = async { Kdf.derive("1234".toCharArray(), salt, 1_000_000) }
                var turns = 0
                while (!key.isCompleted) {
                    delay(1)
                    turns++
                }
                assertTrue(turns > 5, "only $turns turns")
            }
        }
    }

    @Test fun theVerifierAcceptsOnlyItsSecret() = runBlocking {
        val stored = SecretVerifier.create("2580".toCharArray(), least)
        assertTrue(SecretVerifier.verify("2580".toCharArray(), stored))
        assertFalse(SecretVerifier.verify("2581".toCharArray(), stored))
        assertFalse(SecretVerifier.verify("258".toCharArray(), stored))
        assertFalse(SecretVerifier.verify(CharArray(0), stored))
    }

    @Test fun theCallersSecretAndTheStoredBytesAreLeftAsTheyAre() = runBlocking {
        val secret = "2580".toCharArray()
        val stored = SecretVerifier.create(secret, least)
        val copy = stored.copyOf()
        SecretVerifier.verify(secret, stored)
        assertContentEquals("2580".toCharArray(), secret)
        assertContentEquals(copy, stored)
    }

    @Test fun twoVerifiersOfOneSecretDifferAndHoldNoSecret() = runBlocking {
        val a = SecretVerifier.create("25802580".toCharArray(), least)
        val b = SecretVerifier.create("25802580".toCharArray(), least)
        assertFalse(a.contentEquals(b))
        assertFalse(String(a, Charsets.ISO_8859_1).contains("2580"))
    }

    @Test fun theVerifierUsesTheRoundsItWasStoredWith() = runBlocking {
        val stored = SecretVerifier.create("2580".toCharArray(), least + 1)
        assertEquals(least + 1, rounds(stored))
        assertTrue(SecretVerifier.verify("2580".toCharArray(), stored))
        assertFalse(SecretVerifier.verify("2580".toCharArray(), stored.withRounds(least)))
    }

    @Test fun aWeakenedOrDamagedVerifierIsRefused() = runBlocking {
        val good = SecretVerifier.create("2580".toCharArray(), least)
        val bad = listOf(
            good.withRounds(least - 1), good.withRounds(1), good.withRounds(0), good.withRounds(-1), good.withRounds(Int.MAX_VALUE),
            ByteArray(0), good.copyOf(good.size - 1), good.copyOf(good.size + 1),
            good.copyOf().also { it[0] = 0 }, good.copyOf().also { it[4] = 2 },
        )
        for (b in bad) {
            val e = assertFailsWith<VerifierUnreadableException> { SecretVerifier.verify("2580".toCharArray(), b) }
            assertFalse(e.toString().contains("2580"))
        }
        // A changed salt or hash is simply a wrong secret.
        for (i in listOf(9, good.size - 1)) {
            assertFalse(SecretVerifier.verify("2580".toCharArray(), good.copyOf().also { it[i] = (it[i] + 1).toByte() }))
        }
    }

    private fun rounds(b: ByteArray) = java.nio.ByteBuffer.wrap(b).getInt(5)
    private fun ByteArray.withRounds(n: Int) = copyOf().also { java.nio.ByteBuffer.wrap(it).putInt(5, n) }
}
