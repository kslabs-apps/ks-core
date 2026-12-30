package com.ks.utility.archive.zip

import java.io.EOFException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal class WinZipAuthenticationException(message: String) : IOException(message)

/**
 * Clean-room WinZip AE-1 / AE-2 encryption & decryption:
 * - PBKDF2-HMAC-SHA1 (1,000 iterations) -> `(aesKey, hmacKey, 2-byte pwVerify)`
 * - Little-endian 16-byte counter starting at `1, 0, ..., 0` via `AES/ECB/NoPadding`
 * - Mandatory 10-byte HMAC-SHA1 verification over ciphertext before finalizing output.
 */
internal object WinZipAes {
    const val PBKDF2_ITERATIONS = 1000
    const val PW_VERIFY_BYTES = 2
    const val AUTH_TAG_BYTES = 10

    enum class Strength(val code: Int, val saltBytes: Int, val keyBytes: Int) {
        AES_128(1, 8, 16),
        AES_192(2, 12, 24),
        AES_256(3, 16, 32),
        ;

        companion object {
            fun fromCode(code: Int): Strength? = entries.firstOrNull { it.code == code }
        }
    }

    data class DerivedKeys(
        val aesKey: ByteArray,
        val hmacKey: ByteArray,
        val pwVerify: ByteArray,
    ) {
        fun wipe() {
            aesKey.fill(0)
            hmacKey.fill(0)
            pwVerify.fill(0)
        }
    }

    fun deriveKeys(password: CharArray, salt: ByteArray, strength: Strength): DerivedKeys {
        val totalBytes = strength.keyBytes * 2 + PW_VERIFY_BYTES
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        val spec = PBEKeySpec(password, salt, PBKDF2_ITERATIONS, totalBytes * 8)
        val raw = try {
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            DerivedKeys(
                aesKey = raw.copyOfRange(0, strength.keyBytes),
                hmacKey = raw.copyOfRange(strength.keyBytes, strength.keyBytes * 2),
                pwVerify = raw.copyOfRange(strength.keyBytes * 2, totalBytes),
            )
        } finally {
            raw.fill(0)
        }
    }

    fun randomSalt(strength: Strength): ByteArray =
        ByteArray(strength.saltBytes).also { SecureRandom().nextBytes(it) }

    fun incrementLittleEndianCounter(counter: ByteArray) {
        for (i in counter.indices) {
            val next = (counter[i].toInt() and 0xFF) + 1
            counter[i] = next.toByte()
            if (next <= 0xFF) break
        }
    }

    /** How much key stream is made at a time: one call of the cipher for 4,096 counters, not one for each 16 bytes. */
    const val KEYSTREAM_BYTES = 64 * 1024

    fun readExact(input: InputStream, target: ByteArray, context: String) {
        var read = 0
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            if (n < 0) throw EOFException("Truncated WinZip AES $context")
            read += n
        }
    }
}

/**
 * WinZip's AES key stream (counter mode with a little-endian counter that starts at 1, which the JDK's
 * AES/CTR does not offer), XORed over data. The buffers are as large as the data needs, at most 64 KB, so
 * an archive of many tiny files does not pay for them.
 */
internal class WinZipKeystream(aesKey: ByteArray) {
    private val cipher: Cipher = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES")) }
    private val counter = ByteArray(16)
    private var counters = ByteArray(0)
    private var stream = ByteArray(0)
    private var pos = 0
    private var end = 0

    /** [from] XOR the next [len] bytes of the key stream, into [to] (which may be [from] itself). */
    fun apply(from: ByteArray, fromOff: Int, to: ByteArray, toOff: Int, len: Int) {
        var done = 0
        while (done < len) {
            if (pos == end) fill(len - done)
            val n = minOf(len - done, end - pos)
            for (i in 0 until n) to[toOff + done + i] = (from[fromOff + done + i].toInt() xor stream[pos + i].toInt()).toByte()
            pos += n
            done += n
        }
    }

    private fun fill(wanted: Int) {
        val size = (minOf(wanted, WinZipAes.KEYSTREAM_BYTES) + 15) and 15.inv()
        if (stream.size < size) {
            wipe()
            counters = ByteArray(size)
            stream = ByteArray(size)
        }
        for (off in 0 until size step 16) {
            WinZipAes.incrementLittleEndianCounter(counter)
            System.arraycopy(counter, 0, counters, off, 16)
        }
        cipher.update(counters, 0, size, stream, 0)
        pos = 0
        end = size
    }

    /** Forgets the key stream made so far. */
    fun wipe() {
        counters.fill(0)
        stream.fill(0)
        pos = 0
        end = 0
    }
}

internal class WinZipAesInputStream(
    private val upstream: InputStream,
    totalPayloadBytes: Long,
    password: CharArray,
    strength: WinZipAes.Strength,
) : InputStream() {
    private val ciphertextLength: Long
    private var remainingCiphertext: Long
    private val keystream: WinZipKeystream
    private val hmac: Mac
    private val single = ByteArray(1)
    private var authVerified = false

    init {
        val overhead = strength.saltBytes.toLong() + WinZipAes.PW_VERIFY_BYTES + WinZipAes.AUTH_TAG_BYTES
        if (totalPayloadBytes < overhead) {
            throw IOException("Corrupt WinZip AES entry: payload too short ($totalPayloadBytes bytes)")
        }
        ciphertextLength = totalPayloadBytes - overhead
        remainingCiphertext = ciphertextLength

        val salt = ByteArray(strength.saltBytes)
        WinZipAes.readExact(upstream, salt, "salt")
        val storedVerify = ByteArray(WinZipAes.PW_VERIFY_BYTES)
        WinZipAes.readExact(upstream, storedVerify, "password verifier")

        val keys = WinZipAes.deriveKeys(password, salt, strength)
        try {
            if (!MessageDigest.isEqual(keys.pwVerify, storedVerify)) {
                throw ZipWrongPasswordException("WinZip AES password verifier mismatch")
            }
            keystream = WinZipKeystream(keys.aesKey)
            hmac = Mac.getInstance("HmacSHA1").apply {
                init(SecretKeySpec(keys.hmacKey, "HmacSHA1"))
            }
        } finally {
            keys.wipe()
        }
    }

    override fun read(): Int {
        val n = read(single, 0, 1)
        return if (n < 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remainingCiphertext <= 0L) {
            verifyAuthenticationIfNeeded()
            return -1
        }
        val toRead = minOf(len.toLong(), remainingCiphertext).toInt()
        val n = upstream.read(b, off, toRead)
        if (n < 0) {
            throw EOFException("Unexpected EOF inside WinZip AES ciphertext")
        }
        if (n == 0) return 0
        hmac.update(b, off, n)
        remainingCiphertext -= n

        keystream.apply(b, off, b, off, n)
        if (remainingCiphertext == 0L) {
            verifyAuthenticationIfNeeded()
        }
        return n
    }

    /**
     * Must be invoked after decompression finishes (in case the decompressor stopped on end-of-block
     * without requesting one more read past EOF). Drains any remaining ciphertext and validates the
     * trailing 10-byte HMAC-SHA1 tag.
     */
    fun verifyAuthenticationIfNeeded() {
        if (authVerified) return
        if (remainingCiphertext > 0L) {
            val drain = ByteArray(4096)
            while (remainingCiphertext > 0L) {
                val want = minOf(drain.size.toLong(), remainingCiphertext).toInt()
                val n = upstream.read(drain, 0, want)
                if (n < 0) throw EOFException("Unexpected EOF draining WinZip AES ciphertext")
                hmac.update(drain, 0, n)
                remainingCiphertext -= n
            }
        }
        val storedTag = ByteArray(WinZipAes.AUTH_TAG_BYTES)
        WinZipAes.readExact(upstream, storedTag, "HMAC-SHA1 authentication tag")
        val computedTag = hmac.doFinal().copyOf(WinZipAes.AUTH_TAG_BYTES)
        authVerified = true
        if (!MessageDigest.isEqual(computedTag, storedTag)) {
            throw WinZipAuthenticationException("WinZip AES HMAC-SHA1 verification failed")
        }
    }

    override fun close() {
        keystream.wipe()
        upstream.close()
    }
}

internal class WinZipAesOutputStream(
    target: OutputStream,
    password: CharArray,
    private val strength: WinZipAes.Strength = WinZipAes.Strength.AES_256,
) : FilterOutputStream(target) {
    private val keystream: WinZipKeystream
    private val hmac: Mac
    private val single = ByteArray(1)
    private var finished = false
    var ciphertextBytesWritten: Long = 0L
        private set
    val headerAndFooterOverhead: Long
        get() = strength.saltBytes.toLong() + WinZipAes.PW_VERIFY_BYTES + WinZipAes.AUTH_TAG_BYTES

    init {
        val salt = WinZipAes.randomSalt(strength)
        val keys = WinZipAes.deriveKeys(password, salt, strength)
        try {
            keystream = WinZipKeystream(keys.aesKey)
            hmac = Mac.getInstance("HmacSHA1").apply {
                init(SecretKeySpec(keys.hmacKey, "HmacSHA1"))
            }
            out.write(salt)
            out.write(keys.pwVerify)
        } finally {
            keys.wipe()
        }
    }

    override fun write(b: Int) {
        single[0] = b.toByte()
        write(single, 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len == 0) return
        val encrypted = ByteArray(len)
        keystream.apply(b, off, encrypted, 0, len)
        hmac.update(encrypted, 0, len)
        out.write(encrypted, 0, len)
        ciphertextBytesWritten += len
    }

    fun finishAuthentication() {
        if (finished) return
        finished = true
        val tag = hmac.doFinal().copyOf(WinZipAes.AUTH_TAG_BYTES)
        out.write(tag)
    }

    override fun close() {
        finishAuthentication()
        keystream.wipe()
        out.flush()
        // Intentionally do not close underlying archive channel stream here when wrapping a ZipWriter stream.
    }
}
