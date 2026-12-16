package com.ks.utility.media

import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ByteSourceTest {
    private val data = ByteArray(1000) { (it * 7).toByte() }

    private fun ByteSource.readAll(): ByteArray {
        val out = ByteArray(size.toInt())
        var at = 0
        while (at < out.size) {
            val n = read(at.toLong(), out, at, out.size - at)
            check(n > 0)
            at += n
        }
        return out
    }

    @Test
    fun memoryReadsWithinItsRangeAndEndsWithMinusOne() {
        val source = ByteSource.of(data, 100, 50)
        assertEquals(50, source.size)
        assertContentEquals(data.copyOfRange(100, 150), source.readAll())
        val buffer = ByteArray(10)
        assertEquals(5, source.read(45, buffer, 0, 10))
        assertEquals(-1, source.read(50, buffer, 0, 10))
        assertFailsWith<IndexOutOfBoundsException> { source.read(-1, buffer, 0, 1) }
        assertFailsWith<IndexOutOfBoundsException> { source.read(0, buffer, 5, 6) }
    }

    @Test
    fun fileReadsArePositional() {
        val file = File.createTempFile("media-core", ".bin").apply { deleteOnExit(); writeBytes(data) }
        ByteSource.open(file).use { source ->
            assertEquals(1000, source.size)
            assertContentEquals(data, source.readAll())
            val buffer = ByteArray(4)
            assertEquals(4, source.read(996, buffer, 0, 4))
            assertContentEquals(data.copyOfRange(996, 1000), buffer)
            assertEquals(-1, source.read(1000, buffer, 0, 4))
        }
        assertFailsWith<IOException> { ByteSource.open(File(file.parentFile, "no-such-file-${System.nanoTime()}")) }
    }

    @Test
    fun rangedFetchesAlignedBlocksAndCachesThem() {
        val asked = mutableListOf<Pair<Long, Int>>()
        val source = ByteSource.ranged(data.size.toLong(), { position, length ->
            asked += position to length
            data.copyOfRange(position.toInt(), minOf(data.size, position.toInt() + length))
        }, blockSize = 128, cachedBlocks = 2)
        assertContentEquals(data, source.readAll())
        assertEquals((0 until 8).map { it * 128L to minOf(128, 1000 - it * 128) }, asked)
        asked.clear()
        val buffer = ByteArray(10)
        source.read(900, buffer, 0, 10) // the last two blocks are cached
        source.read(800, buffer, 0, 10)
        assertEquals(emptyList(), asked)
        source.read(0, buffer, 0, 10)
        assertEquals(listOf(0L to 128), asked)
        assertEquals(-1, source.read(1000, buffer, 0, 1))
        source.close()
        assertFailsWith<IOException> { source.read(0, buffer, 0, 1) }
    }

    @Test
    fun rangedOfUnknownSizeEndsWhereTheFetcherDoes() {
        val source = ByteSource.ranged(ByteSource.UNKNOWN_SIZE, { position, length ->
            if (position >= data.size) ByteArray(0) else data.copyOfRange(position.toInt(), minOf(data.size, position.toInt() + length))
        }, blockSize = 300)
        val buffer = ByteArray(300)
        assertEquals(100, source.read(900, buffer, 0, 300))
        assertEquals(-1, source.read(1000, buffer, 0, 300))
        assertEquals(-1, source.read(5000, buffer, 0, 300))
    }

    @Test
    fun aFetcherThatReturnsTooMuchIsAnError() {
        val source = ByteSource.ranged(100, { _, length -> ByteArray(length + 1) }, blockSize = 10)
        assertFailsWith<IOException> { source.read(0, ByteArray(1), 0, 1) }
    }

    @Test
    fun aSliceIsASourceOfItsOwn() {
        val slice = ByteSource.of(data).slice(10, 20)
        assertEquals(20, slice.size)
        assertContentEquals(data.copyOfRange(10, 30), slice.readAll())
        assertEquals(-1, slice.read(20, ByteArray(1), 0, 1))
        assertFailsWith<IllegalArgumentException> { ByteSource.of(data).slice(990, 20) }
    }
}
