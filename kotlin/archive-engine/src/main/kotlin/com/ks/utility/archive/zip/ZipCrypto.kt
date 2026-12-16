package com.ks.utility.archive.zip

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

internal class ZipWrongPasswordException(message: String) : IOException(message)

/** Traditional PKWARE ZipCrypto stream cipher for decrypting legacy encrypted ZIP entries. */
internal class ZipCryptoCipher(password: CharArray) {
    private var key0: Int = 0x12345678
    private var key1: Int = 0x23456789
    private var key2: Int = 0x34567890

    init {
        val bytes = String(password).toByteArray(Charsets.UTF_8)
        for (b in bytes) {
            updateKeys(b.toInt() and 0xFF)
        }
        bytes.fill(0)
    }

    fun decryptByte(): Int {
        val temp = (key2 and 0xFFFF) or 2
        return ((temp * (temp xor 1)) ushr 8) and 0xFF
    }

    fun decryptAndAdvance(cipherByte: Int): Int {
        val plain = (cipherByte and 0xFF) xor decryptByte()
        updateKeys(plain)
        return plain
    }

    private fun updateKeys(plainByte: Int) {
        key0 = crc32Step(key0, plainByte)
        key1 = (key1 + (key0 and 0xFF)) * 134775813 + 1
        key2 = crc32Step(key2, (key1 ushr 24) and 0xFF)
    }

    companion object {
        private val CRC_TABLE = IntArray(256) { index ->
            var c = index
            repeat(8) {
                c = if ((c and 1) != 0) {
                    (c ushr 1) xor 0xEDB88320.toInt()
                } else {
                    c ushr 1
                }
            }
            c
        }

        private fun crc32Step(crc: Int, b: Int): Int =
            (crc ushr 8) xor CRC_TABLE[(crc xor b) and 0xFF]
    }
}

internal class ZipCryptoInputStream(
    private val upstream: InputStream,
    password: CharArray,
    expectedCheckByte: Int,
) : InputStream() {
    private val cipher = ZipCryptoCipher(password)
    private val single = ByteArray(1)

    init {
        val header = ByteArray(12)
        var read = 0
        while (read < 12) {
            val n = upstream.read(header, read, 12 - read)
            if (n < 0) throw EOFException("Truncated ZipCrypto encryption header")
            read += n
        }
        var lastPlain = 0
        for (i in 0 until 12) {
            lastPlain = cipher.decryptAndAdvance(header[i].toInt() and 0xFF)
        }
        if (lastPlain != (expectedCheckByte and 0xFF)) {
            throw ZipWrongPasswordException("ZipCrypto password check byte mismatch")
        }
    }

    override fun read(): Int {
        val n = read(single, 0, 1)
        return if (n < 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = upstream.read(b, off, len)
        if (n <= 0) return n
        for (i in off until off + n) {
            b[i] = cipher.decryptAndAdvance(b[i].toInt() and 0xFF).toByte()
        }
        return n
    }

    override fun close() {
        upstream.close()
    }
}
