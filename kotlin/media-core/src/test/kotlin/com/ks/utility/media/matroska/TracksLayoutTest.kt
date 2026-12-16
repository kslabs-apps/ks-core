package com.ks.utility.media.matroska

import kotlin.test.Test
import kotlin.test.assertEquals

class TracksLayoutTest {
    private fun bytes(id: Long) = (7 downTo 0).map { (id ushr (it * 8)).toByte() }.dropWhile { it == 0.toByte() }.toByteArray()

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

    private val info = element(0x1549A966, ByteArray(20))
    private val tracks = element(SeekHeads.TRACKS, element(0xAE, ByteArray(30)))
    private val cluster = element(0x1F43B675, ByteArray(60))
    private val void = element(0xEC, ByteArray(300))
    private val ebml = element(SeekHeads.EBML, ByteArray(10))

    private fun file(vararg children: ByteArray) = ebml + element(SeekHeads.SEGMENT, *children)

    // issue: KU-042
    @Test
    fun aNormalLayoutHasItsTracksBeforeTheFirstCluster() {
        val file = file(element(SeekHeads.SEEK_HEAD, seek(SeekHeads.TRACKS, 100)), void, info, tracks, cluster, cluster)
        assertEquals(TracksLayout.BeforeClusters, SeekHeads.tracksLayout(file))
    }

    // issue: KU-042
    @Test
    fun tracksAtTheEndBehindASecondSeekHeadAreFlaggedAtTheFirstCluster() {
        // Old Lavf58.29: SeekHead, Void, Info, then Clusters, and the Tracks and a second SeekHead at the end.
        val first = element(SeekHeads.SEEK_HEAD, seek(SeekHeads.SEEK_HEAD, 9000), seek(0x1549A966, 400))
        val second = element(SeekHeads.SEEK_HEAD, seek(SeekHeads.TRACKS, 9100), seek(SeekHeads.CUES, 9500))
        val file = file(first, void, info, cluster, cluster, cluster, second, tracks)
        assertEquals(TracksLayout.AfterClusters, SeekHeads.tracksLayout(file))
        // The same bytes, only the first stretch of the file read, as the extractor peeks them.
        assertEquals(TracksLayout.AfterClusters, SeekHeads.tracksLayout(file + ByteArray(5000), file.size))
    }

    // issue: KU-042
    @Test
    fun aFileWithNoTracksAtAllIsAlsoFlaggedOnceItsClusterIsReached() {
        assertEquals(TracksLayout.AfterClusters, SeekHeads.tracksLayout(file(info, cluster)))
    }

    // issue: KU-042
    @Test
    fun nothingIsClaimedWhenTheStartDoesNotReachACluster() {
        // A start cut before the Tracks or the Cluster (a long Void or attachments) says nothing.
        val whole = file(info, void, tracks, cluster)
        for (cut in listOf(whole.size - cluster.size - tracks.size - 5, 40, 12, 5, 0)) {
            assertEquals(TracksLayout.Unknown, SeekHeads.tracksLayout(whole, cut), "cut at $cut")
        }
        assertEquals(TracksLayout.Unknown, SeekHeads.tracksLayout("not a matroska file at all".encodeToByteArray()))
        assertEquals(TracksLayout.Unknown, SeekHeads.tracksLayout(ebml))
    }

    // issue: KU-042
    @Test
    fun theChainedSeekHeadTestFileKeepsItsNormalLayout() {
        val file = checkNotNull(javaClass.getResourceAsStream("/matroska/chained-seekheads.mkv")).use { it.readBytes() }
        assertEquals(TracksLayout.BeforeClusters, SeekHeads.tracksLayout(file, minOf(file.size, SeekHeads.HEAD_BYTES)))
    }
}
