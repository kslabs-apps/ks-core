package com.ks.utility.media.matroska

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SeekHeadsTest {
    private fun bytes(id: Long) = (7 downTo 0).map { (id ushr (it * 8)).toByte() }.dropWhile { it == 0.toByte() }.toByteArray()

    /** An element with a one-byte or eight-byte size. */
    private fun element(id: Long, vararg content: ByteArray): ByteArray {
        val data = content.fold(byteArrayOf(), ByteArray::plus)
        val size = if (data.size < 127) {
            byteArrayOf((0x80 or data.size).toByte())
        } else {
            byteArrayOf(1) + ByteArray(7) { (data.size.toLong() ushr ((6 - it) * 8)).toByte() }
        }
        return bytes(id) + size + data
    }

    private fun seek(id: Long, position: Long) = element(
        SeekHeads.SEEK,
        element(SeekHeads.SEEK_ID, bytes(id)),
        element(SeekHeads.SEEK_POSITION, ByteArray(8) { (position ushr ((7 - it) * 8)).toByte() }),
    )

    private fun seekHead(vararg seeks: ByteArray) = element(SeekHeads.SEEK_HEAD, *seeks)

    private val cluster = element(0x1F43B675, ByteArray(40))
    private fun file(vararg children: ByteArray) =
        element(SeekHeads.EBML, ByteArray(10)) + element(SeekHeads.SEGMENT, *children)

    /** What the walk asks for, reading each position from [file]. */
    private fun search(file: ByteArray, length: Long = file.size.toLong()): Pair<Long?, List<Long>> {
        val search = CuesSearch(SeekHeads.head(file), length)
        val asked = mutableListOf<Long>()
        while (true) {
            val next = search.next ?: break
            asked += next
            search.read(file.copyOfRange(next.toInt(), file.size))
        }
        return search.cues to asked
    }

    // issue: KU-009
    @Test
    fun theTestFileNamesItsCuesInTheSecondSeekHead() {
        val file = checkNotNull(javaClass.getResourceAsStream("/matroska/chained-seekheads.mkv")).use { it.readBytes() }
        val head = assertNotNull(SeekHeads.head(file, minOf(file.size, SeekHeads.HEAD_BYTES)))
        assertNull(head.entries.cues)
        val (cues, asked) = search(file)
        assertEquals(1, asked.size)
        val at = (head.segmentStart + assertNotNull(cues)).toInt()
        assertEquals(listOf(0x1C, 0x53, 0xBB, 0x6B), file.copyOfRange(at, at + 4).map { it.toInt() and 0xFF })
    }

    // issue: KU-009
    @Test
    fun aFirstSeekHeadThatNamesTheCuesIsLeftToMedia3() {
        val file = file(seekHead(seek(SeekHeads.CUES, 500), seek(SeekHeads.SEEK_HEAD, 100)), cluster, ByteArray(600))
        assertEquals(null to emptyList(), search(file))
    }

    // issue: KU-009
    @Test
    fun aChainOfSeekHeadsIsFollowed() {
        // Positions count from the segment's data. The sizes are fixed, so a first pass finds them.
        fun build(second: Long, third: Long) = listOf(
            seekHead(seek(SeekHeads.SEEK_HEAD, second)),
            cluster,
            seekHead(seek(SeekHeads.SEEK_HEAD, third)),
            seekHead(seek(SeekHeads.CUES, 7)),
        )
        val parts = build(0, 0)
        val second = (parts[0].size + parts[1].size).toLong()
        val third = second + parts[2].size
        val file = file(*build(second, third).toTypedArray())
        val segmentStart = SeekHeads.head(file)!!.segmentStart
        assertEquals(7L to listOf(segmentStart + second, segmentStart + third), search(file))
    }

    @Test
    fun aLoopEnds() {
        val first = seekHead(seek(SeekHeads.SEEK_HEAD, 0))
        val (cues, asked) = search(file(first, cluster))
        assertNull(cues)
        assertEquals(1, asked.size)
    }

    @Test
    fun nothingOutsideTheFileIsAskedFor() {
        // A cut-off download: the second SeekHead lies past the end.
        assertEquals(null to emptyList(), search(file(seekHead(seek(SeekHeads.SEEK_HEAD, 1_000_000)), cluster)))
        // Cues past the end are not taken either.
        val first = seekHead(seek(SeekHeads.SEEK_HEAD, 0))
        val second = (first.size + cluster.size).toLong()
        val file = file(seekHead(seek(SeekHeads.SEEK_HEAD, second)), cluster, seekHead(seek(SeekHeads.CUES, 1_000_000)))
        assertNull(search(file).first)
        // Nor anything when the length is not known (-1).
        assertEquals(null to emptyList(), search(file, length = -1))
    }

    @Test
    fun otherAndDamagedBytesAreIgnored() {
        assertNull(SeekHeads.head(ByteArray(100)))
        assertNull(SeekHeads.head(byteArrayOf()))
        assertNull(SeekHeads.seekHead(cluster))
        val file = file(seekHead(seek(SeekHeads.SEEK_HEAD, 3)), cluster)
        // Every cut of a file is read without failing.
        for (length in file.indices) SeekHeads.head(file, length)
        val random = kotlin.random.Random(1)
        repeat(2_000) {
            val damaged = file.copyOf()
            repeat(3) { damaged[random.nextInt(damaged.size)] = random.nextInt().toByte() }
            search(damaged)
        }
    }
}
