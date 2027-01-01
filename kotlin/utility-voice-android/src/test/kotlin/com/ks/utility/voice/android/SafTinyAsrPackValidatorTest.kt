package com.ks.utility.voice.android

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SafTinyAsrPackValidatorTest {
    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    @Test
    fun acceptsValidPackWithExactOrUppercaseSha256Pin() {
        val payload = ByteArray(2048) { (it % 251).toByte() }
        val pin = sha256Hex(payload)

        val lower = SafTinyAsrPackValidator.validate(ByteArrayInputStream(payload), pin)
        val upper = SafTinyAsrPackValidator.validate(ByteArrayInputStream(payload), "  ${pin.uppercase()}  ")

        val acceptedLower = assertIs<TinyAsrValidationResult.Accepted>(lower)
        assertEquals(2048L, acceptedLower.bytesRead)
        assertEquals(pin, acceptedLower.sha256Hex)
        assertEquals(acceptedLower, assertIs<TinyAsrValidationResult.Accepted>(upper))
    }

    @Test
    fun rejectsMismatchedSha256AndInvalidPins() {
        val payload = ByteArray(2048) { 7 }
        val wrongPin = "0".repeat(64)

        val mismatch = assertIs<TinyAsrValidationResult.Rejected>(
            SafTinyAsrPackValidator.validate(ByteArrayInputStream(payload), wrongPin),
        )
        assertEquals(TinyAsrRejectReason.SHA256_MISMATCH, mismatch.reason)

        val badPin = assertIs<TinyAsrValidationResult.Rejected>(
            SafTinyAsrPackValidator.validate(ByteArrayInputStream(payload), "not-a-sha256"),
        )
        assertEquals(TinyAsrRejectReason.INVALID_PIN, badPin.reason)
    }

    @Test
    fun rejectsEmptyTooSmallAndOversizedStreams() {
        val emptyPin = sha256Hex(ByteArray(0))
        val empty = assertIs<TinyAsrValidationResult.Rejected>(
            SafTinyAsrPackValidator.validate(ByteArrayInputStream(ByteArray(0)), emptyPin),
        )
        assertEquals(TinyAsrRejectReason.EMPTY_STREAM, empty.reason)

        val tiny = ByteArray(128) { 1 }
        val tooSmall = assertIs<TinyAsrValidationResult.Rejected>(
            SafTinyAsrPackValidator.validate(ByteArrayInputStream(tiny), sha256Hex(tiny), minBytes = 1024L),
        )
        assertEquals(TinyAsrRejectReason.TOO_SMALL, tooSmall.reason)

        val big = ByteArray(4096) { 2 }
        val tooLarge = assertIs<TinyAsrValidationResult.Rejected>(
            SafTinyAsrPackValidator.validate(ByteArrayInputStream(big), sha256Hex(big), minBytes = 1L, maxBytes = 2048L),
        )
        assertEquals(TinyAsrRejectReason.TOO_LARGE, tooLarge.reason)
    }

    @Test
    fun atomicImportPreservesExistingFileOnFailureAndCleansUpTempFile() {
        val dir = Files.createTempDirectory("tinyasr-test-").toFile()
        try {
            val dest = File(dir, "tinyasr-en-hi.bin")
            val original = ByteArray(1500) { 42 }
            dest.writeBytes(original)

            val corrupt = ByteArray(1500) { 99 }
            val rejected = assertIs<TinyAsrValidationResult.Rejected>(
                SafTinyAsrPackValidator.importAtomically(
                    stream = ByteArrayInputStream(corrupt),
                    expectedSha256Hex = sha256Hex(original),
                    destination = dest,
                ),
            )
            assertEquals(TinyAsrRejectReason.SHA256_MISMATCH, rejected.reason)
            assertContentEquals(original, dest.readBytes())
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

            val next = ByteArray(2048) { (it * 3).toByte() }
            val accepted = assertIs<TinyAsrValidationResult.Accepted>(
                SafTinyAsrPackValidator.importAtomically(
                    stream = ByteArrayInputStream(next),
                    expectedSha256Hex = sha256Hex(next),
                    destination = dest,
                ),
            )
            assertEquals(2048L, accepted.bytesRead)
            assertContentEquals(next, dest.readBytes())
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        } finally {
            dir.deleteRecursively()
        }
    }
}
