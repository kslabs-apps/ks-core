package com.ks.utility.media.isobmff

import com.ks.utility.media.ByteSource
import com.ks.utility.media.CodecId
import com.ks.utility.media.ContainerFormat
import com.ks.utility.media.HdrFormat
import com.ks.utility.media.LayoutIssue
import com.ks.utility.media.MediaError
import com.ks.utility.media.MediaInfo
import com.ks.utility.media.MediaProbe
import com.ks.utility.media.Mp4.audioEntry
import com.ks.utility.media.Mp4.box
import com.ks.utility.media.Mp4.cc
import com.ks.utility.media.Mp4.esds
import com.ks.utility.media.Mp4.ftyp
import com.ks.utility.media.Mp4.fullBox
import com.ks.utility.media.Mp4.hdlr
import com.ks.utility.media.Mp4.lang
import com.ks.utility.media.Mp4.largeBox
import com.ks.utility.media.Mp4.mdhd
import com.ks.utility.media.Mp4.mvhd
import com.ks.utility.media.Mp4.stsd
import com.ks.utility.media.Mp4.stsz
import com.ks.utility.media.Mp4.stts
import com.ks.utility.media.Mp4.tkhd
import com.ks.utility.media.Mp4.trak
import com.ks.utility.media.Mp4.u16
import com.ks.utility.media.Mp4.u32
import com.ks.utility.media.Mp4.u8
import com.ks.utility.media.Mp4.visualEntry
import com.ks.utility.media.Mp4.zeros
import com.ks.utility.media.ProbeResult
import com.ks.utility.media.TrackType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Mp4ProbeTest {
    private val avcC = box("avcC", byteArrayOf(1, 0x64, 0, 0x28, -1, -31) + u16(0) + u8(0))
    private val colr = box("colr", cc("nclx"), u16(9), u16(18), u16(9), u8(0x80))
    private val pasp = box("pasp", u32(4), u32(3))

    // 25 frames of 1/25 s in a 90 kHz media timescale: 1 s.
    private val videoTrak = trak(
        tkhd(1, enabled = true, width = 1920, height = 1080),
        mdhd(90_000, 90_000, lang("und")),
        hdlr("vide"),
        box("stbl", stsd(visualEntry("avc1", 1440, 1080, avcC, colr, pasp)), stts(25, 3600), stsz(*LongArray(25) { 1000 })),
    )
    private val audioTrak = trak(
        tkhd(2, enabled = true),
        mdhd(48_000, 48_000, lang("fra")),
        hdlr("soun"),
        box("stbl", stsd(audioEntry("mp4a", 2, 16, 48_000, esds(0x40))), stts(47, 1024), stsz(*LongArray(47) { 100 })),
        box("udta", box("name", "Commentary".encodeToByteArray())),
    )
    private val ac3Trak = trak(
        tkhd(3, enabled = false),
        mdhd(48_000, 96_000, lang("hin")),
        hdlr("soun"),
        // dac3: fscod 0 (48 kHz), bsid 8, bsmod 0, acmod 7 (3/2), lfeon 1, bit_rate_code 14.
        box("stbl", stsd(audioEntry("ac-3", 2, 16, 48_000, box("dac3", byteArrayOf(0x10, 0x3D, 0xC0.toByte())))), stts(62, 1536), stsz(1, 2, 3)),
    )
    private val subtitleTrak = trak(
        tkhd(4, enabled = false),
        mdhd(1000, 1000, lang("eng")),
        hdlr("sbtl"),
        box("stbl", stsd(box("tx3g", zeros(38))), stts(1, 1000), stsz(10)),
    )
    private val moov = box(
        "moov", mvhd(1000, 2000), videoTrak, audioTrak, ac3Trak, subtitleTrak,
        box("udta", fullBox("meta", 0, 0, hdlr("mdir"), box("ilst", box("©too", box("data", u32(1), u32(0), "ks-test".encodeToByteArray()))))),
    )
    private val mdat = box("mdat", zeros(100))

    private fun probe(bytes: ByteArray) = MediaProbe.probe(ByteSource.of(bytes))
    private fun info(bytes: ByteArray): MediaInfo = assertIs<ProbeResult.Success>(probe(bytes)).info

    @Test
    fun anMp4IsDescribed() {
        val result = info(ftyp("isom", "isom", "avc1") + moov + mdat)
        assertEquals(ContainerFormat.MP4, result.container)
        assertEquals("isom", result.brand)
        assertEquals(2_000_000L, result.durationUs)
        assertEquals("ks-test", result.writingApp)
        assertEquals(emptySet(), result.layoutIssues)
        assertEquals(listOf(TrackType.VIDEO, TrackType.AUDIO, TrackType.AUDIO, TrackType.SUBTITLE), result.tracks.map { it.type })

        val v = result.tracks[0]
        assertEquals(CodecId.H264, v.codec)
        assertEquals("avc1", v.codecTag)
        assertNull(v.language)
        assertTrue(v.isDefault)
        assertEquals(1_000_000L, v.durationUs)
        assertEquals(25L, v.sampleCount)
        assertEquals(25_000L, v.sizeBytes)
        assertEquals(200_000L, v.bitRate)
        val picture = assertNotNull(v.video)
        assertEquals(1440, picture.width)
        assertEquals(1080, picture.height)
        assertEquals(1920, picture.displayWidth)
        assertEquals(25.0, picture.frameRate)
        assertEquals(HdrFormat.HLG, picture.hdr)
        assertEquals(true, picture.colour?.fullRange)

        val a = result.tracks[1]
        assertEquals(CodecId.AAC, a.codec)
        assertEquals("fra", a.language)
        assertEquals("Commentary", a.name)
        assertEquals(48_000, a.audio?.sampleRate)
        assertEquals(2, a.audio?.channels)
        assertNull(a.audio?.bitDepth)

        val ac3 = result.tracks[2]
        assertEquals(CodecId.AC3, ac3.codec)
        assertEquals(6, ac3.audio?.channels)
        assertEquals(false, ac3.isDefault)
        assertEquals(2_000_000L, ac3.durationUs)

        val s = result.tracks[3]
        assertEquals(CodecId.MOV_TEXT, s.codec)
        assertEquals("eng", s.language)
    }

    @Test
    fun brandsNameTheContainer() {
        assertEquals(ContainerFormat.M4A, info(ftyp("M4A ") + moov).container)
        assertEquals(ContainerFormat.MOV, info(ftyp("qt  ") + moov).container)
        assertEquals(ContainerFormat.MOV, info(box("wide") + mdat + moov).container)
    }

    @Test
    fun moovAfterTheMediaIsReported() {
        val result = info(ftyp("isom") + mdat + moov)
        assertEquals(setOf(LayoutIssue.MOOV_AT_END), result.layoutIssues)
    }

    @Test
    fun aLargesizeMdatIsSkipped() {
        val result = info(ftyp("isom") + largeBox("mdat", zeros(50)) + moov)
        assertEquals(4, result.tracks.size)
    }

    @Test
    fun hdrBoxesAndOtherCodecsAreRead() {
        val hvcC = box("hvcC", ByteArray(23).also { it[0] = 1; it[17] = (0xF8 or 2).toByte() })
        val pq = box("colr", cc("nclx"), u16(9), u16(16), u16(9), u8(0))
        val mdcv = box("mdcv", zeros(24))
        val clli = box("clli", u16(1000), u16(300))
        val dvvC = box("dvvC", byteArrayOf(1, 0, 0x10, 0x35, 0x10))
        val hevc = trak(
            tkhd(1, true), mdhd(24_000, 24_000, lang("eng")), hdlr("vide"),
            box("stbl", stsd(visualEntry("hvc1", 3840, 2160, hvcC, pq, mdcv, clli)), stts(24, 1000), stsz(1)),
        )
        val dv = trak(
            tkhd(2, true), mdhd(24_000, 24_000, lang("eng")), hdlr("vide"),
            box("stbl", stsd(visualEntry("dvh1", 3840, 2160, hvcC, dvvC)), stts(24, 1000), stsz(1)),
        )
        // dOps: version 0, 6 output channels; dfLa: STREAMINFO for 44.1 kHz, 2 channels, 24 bits.
        val opus = trak(
            tkhd(3, true), mdhd(48_000, 48_000, lang("eng")), hdlr("soun"),
            box("stbl", stsd(audioEntry("Opus", 2, 16, 48_000, box("dOps", byteArrayOf(0, 6, 0, 0) + u32(44_100) + u16(0) + u8(1)))), stts(1, 1), stsz(1)),
        )
        val streamInfo = zeros(10) + byteArrayOf(0x0A, 0xC4.toByte(), 0x43, 0x70) + zeros(4) + zeros(16)
        val flac = trak(
            tkhd(4, true), mdhd(44_100, 44_100, lang("eng")), hdlr("soun"),
            box("stbl", stsd(audioEntry("fLaC", 2, 16, 44_100, fullBox("dfLa", 0, 0, byteArrayOf(0x80.toByte(), 0, 0, 34) + streamInfo))), stts(1, 1), stsz(1)),
        )
        val result = info(ftyp("mp42") + box("moov", mvhd(1000, 1000), hevc, dv, opus, flac))
        val h = assertNotNull(result.tracks[0].video)
        assertEquals(CodecId.HEVC, result.tracks[0].codec)
        assertEquals(10, h.bitDepth)
        assertEquals(HdrFormat.HDR10, h.hdr)
        assertTrue(h.colour!!.masteringDisplay)
        assertEquals(1000, h.colour.maxCll)
        assertEquals(300, h.colour.maxFall)
        val d = assertNotNull(result.tracks[1].video)
        assertEquals(CodecId.HEVC, result.tracks[1].codec)
        assertEquals(HdrFormat.DOLBY_VISION, d.hdr)
        assertEquals(8, d.dolbyVision?.profile)
        assertEquals(CodecId.OPUS, result.tracks[2].codec)
        assertEquals(6, result.tracks[2].audio?.channels)
        assertEquals(48_000, result.tracks[2].audio?.sampleRate)
        assertEquals(CodecId.FLAC, result.tracks[3].codec)
        assertEquals(44_100, result.tracks[3].audio?.sampleRate)
        assertEquals(2, result.tracks[3].audio?.channels)
        assertEquals(24, result.tracks[3].audio?.bitDepth)
    }

    @Test
    fun encryptedEntriesNameTheirOriginalFormat() {
        val sinf = box("sinf", box("frma", cc("avc1")), fullBox("schm", 0, 0, cc("cenc"), u32(0x10000)))
        val trak = trak(
            tkhd(1, true), mdhd(1000, 1000, lang("eng")), hdlr("vide"),
            box("stbl", stsd(visualEntry("encv", 640, 360, avcC, sinf)), stts(1, 1000), stsz(1)),
        )
        val result = info(ftyp("isom") + box("moov", mvhd(1000, 1000), trak))
        assertEquals(CodecId.H264, result.tracks[0].codec)
        assertEquals("avc1", result.tracks[0].codecTag)
        assertTrue(result.tracks[0].encrypted)
        assertEquals(setOf(LayoutIssue.ENCRYPTED), result.layoutIssues)
    }

    @Test
    fun fragmentsAddTheirSamples() {
        val trak = trak(
            tkhd(1, true), mdhd(1000, 0, lang("eng")), hdlr("vide"),
            box("stbl", stsd(visualEntry("avc1", 640, 360, avcC)), fullBox("stts", 0, 0, u32(0)), fullBox("stsz", 0, 0, u32(0), u32(0))),
        )
        val mvex = box("mvex", fullBox("trex", 0, 0, u32(1), u32(1), u32(40), u32(500), u32(0)))
        // Two fragments: one with explicit durations and sizes, one using the trex defaults.
        val moof1 = box(
            "moof", fullBox("mfhd", 0, 0, u32(1)),
            box("traf", fullBox("tfhd", 0, 0, u32(1)), fullBox("trun", 0, 0x300, u32(2), u32(40), u32(100), u32(40), u32(200))),
        )
        val moof2 = box(
            "moof", fullBox("mfhd", 0, 0, u32(2)),
            box("traf", fullBox("tfhd", 0, 0, u32(1)), fullBox("trun", 0, 0, u32(3))),
        )
        val result = info(ftyp("iso6") + box("moov", mvhd(1000, 0), trak, mvex) + moof1 + mdat + moof2 + mdat)
        val track = result.tracks[0]
        assertEquals(5L, track.sampleCount)
        assertEquals(1800L, track.sizeBytes)
        assertEquals(200_000L, track.durationUs)
        assertEquals(200_000L, result.durationUs)
        assertEquals(setOf(LayoutIssue.FRAGMENTED), result.layoutIssues)
    }

    @Test
    fun aQuickTimeVersion2SoundDescriptionGivesItsRealRateAndChannels() {
        val v2 = u32(72) + u64Double(96_000.0) + u32(6) + u32(0x7F000000) + u32(24) + u32(0) + u32(0) + u32(1)
        val entry = box(
            "lpcm", zeros(6), u16(1), u16(2), u16(0), u32(0), u16(3), u16(16), u16(0xFFFE), u16(0), u32(0x00010000), v2,
        )
        val trak = trak(tkhd(1, true), mdhd(96_000, 96_000, 0), hdlr("soun"), box("stbl", stsd(entry), stts(1, 1), stsz(1)))
        val result = info(ftyp("qt  ") + box("moov", mvhd(600, 600), trak))
        val audio = assertNotNull(result.tracks[0].audio)
        assertEquals(CodecId.PCM, result.tracks[0].codec)
        assertEquals(96_000, audio.sampleRate)
        assertEquals(6, audio.channels)
        assertEquals(24, audio.bitDepth)
        assertEquals("eng", result.tracks[0].language) // Macintosh language code 0
    }

    @Test
    fun aFileWithoutMoovIsMalformed() {
        val error = assertIs<ProbeResult.Failure>(probe(ftyp("isom") + mdat)).error
        assertEquals(MediaError.Reason.MALFORMED, error.reason)
        assertEquals(ContainerFormat.MP4, error.container)
    }

    @Test
    fun cutAndDamagedFilesNeverThrow() {
        val bytes = ftyp("isom") + moov + mdat
        for (length in bytes.indices) probe(bytes.copyOf(length))
        val random = Random(7)
        repeat(3000) {
            val damaged = bytes.copyOf()
            repeat(1 + random.nextInt(4)) { damaged[random.nextInt(damaged.size)] = random.nextInt().toByte() }
            probe(damaged)
        }
    }

    private fun u64Double(value: Double) = java.nio.ByteBuffer.allocate(8).putDouble(value).array()
}
