package com.ks.utility.archive

import com.ks.utility.archive.zip.WinZipAes
import com.ks.utility.archive.zip.WinZipKeystream
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.xor
import kotlin.test.Test
import kotlin.test.assertContentEquals

class WinZipKeystreamTest {
    private val key = ByteArray(32) { (it * 7).toByte() }

    /** The definition, one block at a time: AES of a little-endian counter that starts at 1. */
    private fun reference(data: ByteArray): ByteArray {
        val aes = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
        val out = ByteArray(data.size)
        for (block in 0..(data.size - 1) / 16) {
            val counter = ByteArray(16)
            var n = block + 1L
            for (i in 0 until 8) { counter[i] = n.toByte(); n = n shr 8 }
            val stream = aes.doFinal(counter)
            for (i in block * 16 until minOf(data.size, block * 16 + 16)) out[i] = data[i] xor stream[i % 16]
        }
        return out
    }

    /** Over a carry of the counter's second byte (65,536 blocks), in pieces that never fit the blocks. */
    @Test
    fun anyPiecesGiveTheSameBytes() {
        val random = Random(7)
        val data = ByteArray(16 * 65_536 + 12_345).also(random::nextBytes)
        val expected = reference(data)
        for (largest in listOf(1, 5, 16, 17, 1000, WinZipAes.KEYSTREAM_BYTES, 3 * WinZipAes.KEYSTREAM_BYTES + 1)) {
            val size = if (largest == 1) 5000 else data.size
            val out = ByteArray(size)
            val stream = WinZipKeystream(key)
            var at = 0
            while (at < size) {
                val n = minOf(1 + random.nextInt(largest), size - at)
                stream.apply(data, at, out, at, n)
                at += n
            }
            assertContentEquals(expected.copyOf(size), out, "pieces up to $largest")
        }
    }
}
