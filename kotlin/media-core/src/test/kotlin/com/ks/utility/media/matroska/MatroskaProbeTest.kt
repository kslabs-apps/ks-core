package com.ks.utility.media.matroska

import com.ks.utility.media.ByteSource
import com.ks.utility.media.CodecId
import com.ks.utility.media.ColourInfo
import com.ks.utility.media.ContainerFormat
import com.ks.utility.media.HdrFormat
import com.ks.utility.media.LayoutIssue
import com.ks.utility.media.MediaError
import com.ks.utility.media.MediaInfo
import com.ks.utility.media.MediaLimits
import com.ks.utility.media.MediaProbe
import com.ks.utility.media.Mkv.el
import com.ks.utility.media.Mkv.float
import com.ks.utility.media.Mkv.header
import com.ks.utility.media.Mkv.str
import com.ks.utility.media.Mkv.uint
import com.ks.utility.media.Mkv.unknown
import com.ks.utility.media.ProbeResult
import com.ks.utility.media.TrackType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MatroskaProbeTest {
    private val hvcC = ByteArray(23).also { it[0] = 1; it[17] = (0xF8 or 2).toByte() } // bitDepthLumaMinus8 = 2
    private val dvcC = byteArrayOf(1, 0, 0x10, 0x35, 0x10) // profile 8, level 6, RPU and BL, compatibility 1

    private val video = el(
        MatroskaIds.TRACK_ENTRY,
        uint(MatroskaIds.TRACK_NUMBER, 1), uint(MatroskaIds.TRACK_UID, 11), uint(MatroskaIds.TRACK_TYPE, 1),
        str(MatroskaIds.CODEC_ID, "V_MPEGH/ISO/HEVC"), el(MatroskaIds.CODEC_PRIVATE, hvcC),
        uint(MatroskaIds.DEFAULT_DURATION, 40_000_000),
        el(
            MatroskaIds.VIDEO, uint(MatroskaIds.PIXEL_WIDTH, 3840), uint(MatroskaIds.PIXEL_HEIGHT, 2160),
            el(
                MatroskaIds.COLOUR, uint(MatroskaIds.PRIMARIES, 9), uint(MatroskaIds.TRANSFER_CHARACTERISTICS, 16),
                uint(MatroskaIds.MATRIX_COEFFICIENTS, 9), uint(MatroskaIds.RANGE, 1), uint(MatroskaIds.MAX_CLL, 1000),
                uint(MatroskaIds.MAX_FALL, 400), el(MatroskaIds.MASTERING_METADATA, float(0x55D1, 0.68)),
            ),
        ),
        el(MatroskaIds.BLOCK_ADDITION_MAPPING, uint(MatroskaIds.BLOCK_ADD_ID_TYPE, 0x64766343), el(MatroskaIds.BLOCK_ADD_ID_EXTRA_DATA, dvcC)),
    )
    private val audio = el(
        MatroskaIds.TRACK_ENTRY,
        uint(MatroskaIds.TRACK_NUMBER, 2), uint(MatroskaIds.TRACK_UID, 22), uint(MatroskaIds.TRACK_TYPE, 2),
        str(MatroskaIds.CODEC_ID, "A_EAC3"), str(MatroskaIds.LANGUAGE, "fre"), str(MatroskaIds.LANGUAGE_BCP47, "fr-CA"),
        uint(MatroskaIds.FLAG_DEFAULT, 0),
        el(MatroskaIds.AUDIO, float(MatroskaIds.SAMPLING_FREQUENCY, 48_000.0), uint(MatroskaIds.CHANNELS, 6)),
    )
    private val subtitle = el(
        MatroskaIds.TRACK_ENTRY,
        uint(MatroskaIds.TRACK_NUMBER, 3), uint(MatroskaIds.TRACK_UID, 33), uint(MatroskaIds.TRACK_TYPE, 17),
        str(MatroskaIds.CODEC_ID, "S_TEXT/UTF8"), str(MatroskaIds.LANGUAGE, "hin"), uint(MatroskaIds.FLAG_FORCED, 1),
        str(MatroskaIds.NAME, "Forced"),
    )
    private val tracks = el(MatroskaIds.TRACKS, video, audio, subtitle)
    private val info = el(
        MatroskaIds.INFO, uint(MatroskaIds.TIMESTAMP_SCALE, 1_000_000), float(MatroskaIds.DURATION, 10_000.0),
        str(MatroskaIds.TITLE, "A test"), str(MatroskaIds.WRITING_APP, "ks-test"),
    )
    private val tags = el(
        MatroskaIds.TAGS,
        el(
            MatroskaIds.TAG, el(MatroskaIds.TARGETS, uint(MatroskaIds.TAG_TRACK_UID, 11)),
            simpleTag("DURATION", "00:00:09.960000000"), simpleTag("NUMBER_OF_BYTES", "123456"), simpleTag("BPS", "98765"),
            simpleTag("NUMBER_OF_FRAMES", "249"),
        ),
    )
    private val cluster = el(MatroskaIds.CLUSTER, uint(0xE7, 0), el(0xA3, ByteArray(20)))
    private val cues = el(MatroskaIds.CUES, ByteArray(10))
    private val void = el(0xEC, ByteArray(40))

    private fun simpleTag(name: String, value: String) =
        el(MatroskaIds.SIMPLE_TAG, str(MatroskaIds.TAG_NAME, name), str(MatroskaIds.TAG_STRING, value))

    private fun seek(id: Long, position: Long) = el(
        MatroskaIds.SEEK,
        el(MatroskaIds.SEEK_ID, com.ks.utility.media.Mkv.idBytes(id)),
        el(MatroskaIds.SEEK_POSITION, ByteArray(8) { (position ushr ((7 - it) * 8)).toByte() }),
    )

    private fun seekHead(vararg seeks: ByteArray) = el(MatroskaIds.SEEK_HEAD, *seeks)

    private fun file(vararg children: ByteArray, docType: String = "matroska") =
        header(docType) + el(MatroskaIds.SEGMENT, *children)

    /** Segment-relative position of child [index] among [children]. */
    private fun at(children: List<ByteArray>, index: Int) = children.take(index).sumOf { it.size }.toLong()

    private fun probe(bytes: ByteArray, limits: MediaLimits = MediaLimits.DEFAULT): ProbeResult =
        MediaProbe.probe(ByteSource.of(bytes), limits)

    private fun info(bytes: ByteArray): MediaInfo = assertIs<ProbeResult.Success>(probe(bytes)).info

    @Test
    fun aWholeFileIsDescribed() {
        val result = info(file(info, tracks, cluster, cluster, cues, tags))
        assertEquals(ContainerFormat.MATROSKA, result.container)
        assertEquals("matroska", result.brand)
        assertEquals(10_000_000L, result.durationUs)
        assertEquals("A test", result.title)
        assertEquals("ks-test", result.writingApp)
        assertEquals(emptySet(), result.layoutIssues)
        assertEquals(listOf(TrackType.VIDEO, TrackType.AUDIO, TrackType.SUBTITLE), result.tracks.map { it.type })

        val v = result.tracks[0]
        assertEquals(1L, v.id)
        assertEquals(CodecId.HEVC, v.codec)
        assertEquals("V_MPEGH/ISO/HEVC", v.codecTag)
        assertEquals("eng", v.language) // RFC 9559 §5.1.4.1.19: the default
        assertTrue(v.isDefault)
        assertEquals(9_960_000L, v.durationUs)
        assertEquals(123_456L, v.sizeBytes)
        assertEquals(98_765L, v.bitRate)
        assertEquals(249L, v.sampleCount)
        val picture = assertNotNull(v.video)
        assertEquals(3840, picture.width)
        assertEquals(2160, picture.height)
        assertEquals(3840, picture.displayWidth)
        assertEquals(25.0, picture.frameRate)
        assertEquals(10, picture.bitDepth)
        val colour = assertNotNull(picture.colour)
        assertEquals(9, colour.primaries)
        assertEquals(ColourInfo.TRANSFER_PQ, colour.transfer)
        assertEquals(9, colour.matrix)
        assertEquals(false, colour.fullRange)
        assertTrue(colour.masteringDisplay)
        assertEquals(1000, colour.maxCll)
        assertEquals(400, colour.maxFall)
        val dv = assertNotNull(picture.dolbyVision)
        assertEquals(8, dv.profile)
        assertEquals(6, dv.level)
        assertTrue(dv.rpuPresent && dv.baseLayerPresent && !dv.enhancementLayerPresent)
        assertEquals(1, dv.baseLayerCompatibility)
        assertEquals(HdrFormat.DOLBY_VISION, picture.hdr)

        val a = result.tracks[1]
        assertEquals(CodecId.EAC3, a.codec)
        assertEquals("fr-CA", a.language) // LanguageBCP47 wins
        assertEquals(false, a.isDefault)
        assertEquals(48_000, a.audio?.sampleRate)
        assertEquals(6, a.audio?.channels)
        assertNull(a.durationUs)

        val s = result.tracks[2]
        assertEquals(CodecId.SUBRIP, s.codec)
        assertEquals("hin", s.language)
        assertTrue(s.isForced)
        assertEquals("Forced", s.name)
    }

    @Test
    fun webmIsNamedByItsDocType() {
        val result = info(file(info, tracks, cluster, docType = "webm"))
        assertEquals(ContainerFormat.WEBM, result.container)
        assertEquals(ContainerFormat.WEBM, MediaProbe.detect(ByteSource.of(file(info, docType = "webm"))))
    }

    // issue: KU-042
    @Test
    fun tracksAfterTheClustersAreFoundThroughTheSeekHead() {
        fun build(tracksAt: Long, cuesAt: Long): List<ByteArray> =
            listOf(seekHead(seek(MatroskaIds.TRACKS, tracksAt), seek(MatroskaIds.CUES, cuesAt)), void, info, cluster, cluster, tracks, cues)
        val draft = build(0, 0)
        val children = build(at(draft, 5), at(draft, 6))
        val bytes = file(*children.toTypedArray())
        val result = info(bytes)
        assertEquals(setOf(LayoutIssue.TRACKS_AFTER_CLUSTERS), result.layoutIssues)
        assertEquals(3, result.tracks.size)
        assertEquals(TracksLayout.AfterClusters, MatroskaLayout.tracksLayout(ByteSource.of(bytes)))
        assertEquals(TracksLayout.BeforeClusters, MatroskaLayout.tracksLayout(ByteSource.of(file(info, tracks, cluster))))
        assertEquals(TracksLayout.Unknown, MatroskaLayout.tracksLayout(ByteSource.of(ByteArray(64))))
    }

    // issue: KU-042
    @Test
    fun tracksAfterTheClustersWithoutAnyIndexAreFoundByAScan() {
        val result = info(file(info, cluster, cluster, tracks))
        assertEquals(setOf(LayoutIssue.TRACKS_AFTER_CLUSTERS, LayoutIssue.NO_CUES), result.layoutIssues)
        assertEquals(3, result.tracks.size)
        assertEquals(10_000_000L, result.durationUs)
    }

    @Test
    fun cuesNamedOnlyByASecondSeekHeadAreReported() {
        fun build(secondAt: Long, cuesAt: Long, tracksAt: Long): List<ByteArray> = listOf(
            seekHead(seek(MatroskaIds.SEEK_HEAD, secondAt), seek(MatroskaIds.TRACKS, tracksAt)), info, tracks, cluster,
            seekHead(seek(MatroskaIds.CUES, cuesAt)), cues,
        )
        val draft = build(0, 0, 0)
        val children = build(at(draft, 4), at(draft, 5), at(draft, 2))
        val result = info(file(*children.toTypedArray()))
        assertEquals(setOf(LayoutIssue.CHAINED_SEEK_HEAD), result.layoutIssues)
    }

    // issue: KU-009
    @Test
    fun theChainedSeekHeadTestFileIsDescribed() {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/matroska/chained-seekheads.mkv")).use { it.readBytes() }
        val result = info(bytes)
        assertEquals(ContainerFormat.MATROSKA, result.container)
        // ffprobe (the oracle): h264 video, aac audio, 20.023 s.
        assertEquals(listOf(CodecId.H264, CodecId.AAC), result.tracks.map { it.codec })
        assertEquals(20_023_000L, result.durationUs)
        assertTrue(LayoutIssue.CHAINED_SEEK_HEAD in result.layoutIssues)
    }

    @Test
    fun aLiveClusterOfUnknownSizeEndsTheWalkCleanly() {
        val result = info(file(info, tracks, unknown(MatroskaIds.CLUSTER, uint(0xE7, 0), el(0xA3, ByteArray(10)))))
        assertEquals(3, result.tracks.size)
    }

    @Test
    fun aSegmentOfUnknownSizeIsRead() {
        val bytes = header() + unknown(MatroskaIds.SEGMENT, info, tracks, cluster)
        assertEquals(3, info(bytes).tracks.size)
    }

    @Test
    fun aFileWithoutTracksIsMalformed() {
        val error = assertIs<ProbeResult.Failure>(probe(file(info, cluster))).error
        assertEquals(MediaError.Reason.MALFORMED, error.reason)
        assertEquals(ContainerFormat.MATROSKA, error.container)
    }

    @Test
    fun aSeekHeadLoopEnds() {
        fun build(selfAt: Long) = listOf(seekHead(seek(MatroskaIds.SEEK_HEAD, selfAt), seek(MatroskaIds.SEEK_HEAD, 0)), info, cluster, tracks)
        val children = build(0)
        val bytes = file(*children.toTypedArray())
        assertEquals(3, info(bytes).tracks.size)
    }

    @Test
    fun anOversizedElementIsRefusedWithinTheLimits() {
        val big = el(MatroskaIds.TRACKS, video, el(0xEC, ByteArray(5000)))
        val error = assertIs<ProbeResult.Failure>(probe(file(info, big, cluster), MediaLimits(maxElementBytes = 4096))).error
        assertEquals(MediaError.Reason.LIMIT_EXCEEDED, error.reason)
    }

    @Test
    fun cutAndDamagedFilesNeverThrow() {
        val bytes = file(seekHead(seek(MatroskaIds.CUES, 5000)), info, tracks, cluster, cluster, cues, tags)
        for (length in bytes.indices) probe(bytes.copyOf(length))
        val random = Random(42)
        repeat(3000) {
            val damaged = bytes.copyOf()
            repeat(1 + random.nextInt(4)) { damaged[random.nextInt(damaged.size)] = random.nextInt().toByte() }
            probe(damaged)
            MatroskaLayout.tracksLayout(ByteSource.of(damaged))
        }
    }

    @Test
    fun statisticsDurationsAreParsed() {
        assertEquals(3_723_500_000L, MatroskaProbe.parseDuration("01:02:03.500000000"))
        assertEquals(1L, MatroskaProbe.parseDuration("00:00:00.000001"))
        assertNull(MatroskaProbe.parseDuration("1:2"))
        assertNull(MatroskaProbe.parseDuration("00:61:00.0"))
    }
}
