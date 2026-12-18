package com.ks.utility.appupdate

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Ed25519 signature checking (RFC 8032, section 5.1.7) for runtimes without it. Checking only: it
 * handles nothing secret, so it need not run in constant time. Used for one small file per update.
 */
internal object Ed25519 {
    // BigInteger.TWO is missing on Android before 12.
    private val TWO = BigInteger.valueOf(2)
    private val P = TWO.pow(255) - BigInteger.valueOf(19)
    private val L = TWO.pow(252) + BigInteger("27742317777372353535851937790883648493")
    private val D = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val SQRT_M1 = TWO.modPow((P - BigInteger.ONE) / BigInteger.valueOf(4), P)
    private val BASE: Point = point((BigInteger.valueOf(4) * BigInteger.valueOf(5).modInverse(P)).mod(P), odd = false)!!

    /** `SubjectPublicKeyInfo` of an Ed25519 key: this, then the 32 bytes of the key. */
    private val SPKI = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

    /** Whether [signature] (64 bytes) is one of [message] by the key [spki] (X.509 `SubjectPublicKeyInfo`). */
    fun verify(spki: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (signature.size != 64 || spki.size != SPKI.size + 32 || !spki.copyOf(SPKI.size).contentEquals(SPKI)) return false
        val key = spki.copyOfRange(SPKI.size, spki.size)
        val a = decode(key) ?: return false
        val r = signature.copyOf(32)
        val s = littleEndian(signature.copyOfRange(32, 64))
        // A larger S would be a second signature made from the first.
        if (s >= L) return false
        val k = littleEndian(MessageDigest.getInstance("SHA-512").run { update(r); update(key); digest(message) }).mod(L)
        // S·B = R + k·A, written as R = S·B + k·(−A) and compared as bytes.
        return (BASE * s + a.negated() * k).encoded().contentEquals(r)
    }

    private fun littleEndian(bytes: ByteArray) = BigInteger(1, bytes.reversedArray())

    private fun decode(bytes: ByteArray): Point? {
        val plain = bytes.copyOf()
        val odd = plain[31].toInt() and 0x80 != 0
        plain[31] = (plain[31].toInt() and 0x7f).toByte()
        val y = littleEndian(plain)
        return if (y >= P) null else point(y, odd)
    }

    /** The point with this y and the x whose lowest bit is [odd]; null when there is none. */
    private fun point(y: BigInteger, odd: Boolean): Point? {
        val yy = (y * y).mod(P)
        val xx = ((yy - BigInteger.ONE) * (D * yy + BigInteger.ONE).modInverse(P)).mod(P)
        var x = xx.modPow((P + BigInteger.valueOf(3)) / BigInteger.valueOf(8), P)
        if ((x * x).mod(P) != xx) x = (x * SQRT_M1).mod(P)
        if ((x * x).mod(P) != xx) return null
        if (x.signum() == 0 && odd) return null
        if (x.testBit(0) != odd) x = P - x
        return Point(x, y, BigInteger.ONE, (x * y).mod(P))
    }

    /** Extended coordinates: x = X/Z, y = Y/Z, xy = T/Z. */
    private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger) {
        /** The complete addition of RFC 8032, section 5.1.4: right for doubling and the neutral point too. */
        operator fun plus(o: Point): Point {
            val a = ((y - x) * (o.y - o.x)).mod(P)
            val b = ((y + x) * (o.y + o.x)).mod(P)
            val c = ((t * o.t).mod(P) * TWO * D).mod(P)
            val d = ((z * o.z).mod(P) * TWO).mod(P)
            val e = b - a
            val f = d - c
            val g = d + c
            val h = b + a
            return Point((e * f).mod(P), (g * h).mod(P), (f * g).mod(P), (e * h).mod(P))
        }

        operator fun times(n: BigInteger): Point {
            var sum = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
            for (i in n.bitLength() - 1 downTo 0) {
                sum += sum
                if (n.testBit(i)) sum += this
            }
            return sum
        }

        fun negated() = Point((-x).mod(P), y, z, (-t).mod(P))

        fun encoded(): ByteArray {
            val inverse = z.modInverse(P)
            val big = (y * inverse).mod(P).toByteArray()
            val out = ByteArray(32)
            for (i in 0 until minOf(32, big.size)) out[i] = big[big.size - 1 - i]
            if ((x * inverse).mod(P).testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }
    }
}
