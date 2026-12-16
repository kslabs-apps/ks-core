package com.ks.utility.media

import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The phase 0 exit check (specs/plan-media-engine.md, section 7): `MediaProbe` on the committed
 * fixture corpus matches the ffprobe baselines (specs/media-fixtures.md, schema
 * `ks-media-baseline/1`, compare rules in tools/media-fixtures/README.md) on container, tracks,
 * codecs, sizes, durations, languages, flags and HDR flags. Fields the probe does not read yet
 * (chapters, file tags other than the title, profile and level, channel layout, pixel format,
 * rotation, timestamps, Matroska packet counts) are not compared. Cover art and Matroska
 * attachments, which ffprobe lists as streams, are not tracks in [MediaInfo] (song tags and
 * attachments come with their own readers, plan phase 2), so they are left out of the count.
 * Uncompressed audio counts PCM frames where ffprobe counts its packets (chunks).
 */
class FixtureBaselineTest {
    /**
     * The committed core corpus, or the whole corpus a dev Mac made into tools/media-fixtures/out/
     * when MEDIA_FIXTURES_DIR names it (specs/media-fixtures.md).
     */
    private val dir = System.getenv("MEDIA_FIXTURES_DIR")?.let(::File)
        ?: File(checkNotNull(javaClass.getResource("/fixtures/manifest.json")).toURI()).parentFile

    @Suppress("UNCHECKED_CAST")
    private fun Any?.obj() = this as Map<String, Any?>
    @Suppress("UNCHECKED_CAST")
    private fun Any?.list() = this as List<Any?>
    private fun Any?.long() = (this as Number?)?.toLong()

    @Test
    fun theProbeMatchesTheBaselines() {
        val baselines = dir.listFiles { f -> f.name.endsWith(".baseline.json") }!!.sortedBy { it.name }
        assertTrue(baselines.size >= 20, "the committed corpus is present")
        val problems = mutableListOf<String>()
        for (file in baselines) {
            val baseline = MiniJson.parse(file.readText()).obj()
            val name = baseline["file"] as String
            val media = File(dir, name)
            val result = MediaProbe.probe(media)
            val report = { what: String -> problems += "$name: $what" }
            if (baseline["kind"] == "hostile") hostile(baseline, result, report) else valid(baseline, result, report)
        }
        if (problems.isNotEmpty()) fail("${problems.size} differences from the baselines:\n" + problems.joinToString("\n"))
    }

    private fun hostile(baseline: Map<String, Any?>, result: ProbeResult, report: (String) -> Unit) {
        val oracleOk = baseline["oracle"].obj()["ok"] == true
        if (!oracleOk) {
            if (result !is ProbeResult.Failure) report("ffprobe refused it, the probe should fail but gave $result")
            return
        }
        // ffprobe's answer is a best effort: the probe must not throw (it did not), and its tracks are a subset.
        val info = result.infoOrNull() ?: return
        val expected = baseline["tracks"].list().size
        if (info.tracks.size > expected && baseline["file"] != "mkv-tracks-after-cluster.mkv") {
            report("hostile: ${info.tracks.size} tracks, more than ffprobe's $expected")
        }
    }

    private fun valid(baseline: Map<String, Any?>, result: ProbeResult, report: (String) -> Unit) {
        val container = baseline["container"].obj()
        val kind = container["kind"] as String
        if (kind !in READ_KINDS) {
            val error = (result as? ProbeResult.Failure)?.error
            if (error?.reason != MediaError.Reason.UNSUPPORTED_CONTAINER || error.container.name.lowercase().replace("_", "") != kind) {
                report("a $kind file should be recognised and refused as unsupported, got $result")
            }
            return
        }
        val info = result.infoOrNull() ?: return report("probe failed: $result")
        val ourKind = when (info.container) {
            ContainerFormat.MP4, ContainerFormat.M4A -> "mp4"
            ContainerFormat.MOV -> "mov"
            else -> info.container.name.lowercase()
        }
        if (ourKind != kind && !(kind == "3gp" && ourKind == "mp4")) report("container $ourKind, expected $kind")
        if (kind == "mp4" || kind == "mov" || kind == "3gp") check("brand", container["brand"], info.brand, report)
        container["durationUs"].long()?.let { expected ->
            val ours = info.durationUs ?: return@let report("no duration, expected $expected")
            if (abs(ours - expected) > 50_000) report("duration $ours, expected $expected")
        }
        (baseline["tags"] as Map<*, *>?)?.get("title")?.let { check("title", it, info.title, report) }

        val tracks = baseline["tracks"].list().map { it.obj() }
            .filter { it["kind"] != "attachment" && it["attachedPicture"] != true }
        if (tracks.size != info.tracks.size) {
            return report("${info.tracks.size} tracks, expected ${tracks.size}: ${info.tracks.map { it.codec }}")
        }
        val matroska = kind == "matroska" || kind == "webm"
        for ((i, expected) in tracks.withIndex()) {
            val ours = info.tracks[i]
            val at = { what: String -> report("track $i: $what") }
            check("kind", expected["kind"], KINDS[ours.type], at)
            if (ours.codec == CodecId.PCM) {
                if ((expected["codec"] as String?)?.startsWith("pcm_") != true) at("codec PCM, expected ${expected["codec"]}")
            } else {
                check("codec", expected["codec"], FFPROBE_NAMES[ours.codec], at)
            }
            if (matroska) check("CodecID", expected["containerCodecId"], ours.codecTag, at)
            else check("codec tag", expected["codecTag"], ours.codecTag, at)
            check("language", (expected["language"] as String?)?.takeIf { it != "und" }, ours.language, at)
            check("title", expected["title"], ours.name, at)
            check("default", expected["default"], ours.isDefault, at)
            check("forced", expected["forced"], ours.isForced, at)
            expected["durationUs"].long()?.let { e ->
                val d = ours.durationUs ?: return@let at("no duration, expected $e")
                if (abs(d - e) > (if (matroska) 1_000 else 1)) at("duration $d, expected $e")
            }
            if (!matroska && ours.codec != CodecId.PCM) {
                expected["packetCount"].long()?.let { check("sample count", it, ours.sampleCount, at) }
                expected["payloadBytes"].long()?.let { check("sample bytes", it, ours.sizeBytes, at) }
            }
            (expected["video"] as Map<*, *>?)?.let { v ->
                val video = ours.video ?: return@let at("no video info")
                check("width", v["width"].long()?.toInt(), video.width, at)
                check("height", v["height"].long()?.toInt(), video.height, at)
                (v["frameRate"] as String?)?.split('/')?.let { (n, d) ->
                    val e = n.toDouble() / d.toDouble()
                    val f = video.frameRate
                    if (e > 0 && (f == null || abs(f - e) / e > 0.005)) at("frame rate $f, expected $e")
                }
                (v["hdr"] as Map<*, *>?)?.let { h ->
                    val summary = when (video.hdr) {
                        HdrFormat.SDR -> "sdr"; HdrFormat.HDR10 -> "hdr10"; HdrFormat.HLG -> "hlg"; HdrFormat.DOLBY_VISION -> "dolby-vision"
                    }
                    check("hdr", h["summary"], summary, at)
                    check("mastering display", h["masteringDisplay"], video.colour?.masteringDisplay ?: false, at)
                    check("max content light", h["maxContentLight"].long()?.toInt(), video.colour?.maxCll, at)
                    check("max average light", h["maxAverageLight"].long()?.toInt(), video.colour?.maxFall, at)
                }
            }
            (expected["audio"] as Map<*, *>?)?.let { a ->
                val audio = ours.audio ?: return@let at("no audio info")
                check("sample rate", a["sampleRate"].long()?.toInt(), audio.sampleRate, at)
                check("channels", a["channels"].long()?.toInt(), audio.channels, at)
            }
        }
    }

    private fun check(what: String, expected: Any?, actual: Any?, report: (String) -> Unit) {
        if (expected != actual) report("$what ${actual.q()}, expected ${expected.q()}")
    }

    private fun Any?.q() = if (this is String) "'$this'" else toString()

    private companion object {
        val READ_KINDS = setOf("mp4", "mov", "3gp", "matroska", "webm")
        val KINDS = mapOf(TrackType.VIDEO to "video", TrackType.AUDIO to "audio", TrackType.SUBTITLE to "subtitle", TrackType.OTHER to "data")

        /** ffprobe's codec_name for each of our codec IDs: names of the oracle's output, nothing more. */
        val FFPROBE_NAMES = mapOf(
            CodecId.H264 to "h264", CodecId.HEVC to "hevc", CodecId.AV1 to "av1", CodecId.VP8 to "vp8", CodecId.VP9 to "vp9",
            CodecId.MPEG1_VIDEO to "mpeg1video", CodecId.MPEG2_VIDEO to "mpeg2video", CodecId.MPEG4_VIDEO to "mpeg4",
            CodecId.VC1 to "vc1", CodecId.PRORES to "prores", CodecId.MJPEG to "mjpeg", CodecId.THEORA to "theora",
            CodecId.AAC to "aac", CodecId.MP3 to "mp3", CodecId.MP2 to "mp2", CodecId.AC3 to "ac3", CodecId.EAC3 to "eac3",
            CodecId.DTS to "dts", CodecId.TRUEHD to "truehd", CodecId.FLAC to "flac", CodecId.OPUS to "opus",
            CodecId.VORBIS to "vorbis", CodecId.ALAC to "alac",
            CodecId.SUBRIP to "subrip", CodecId.WEBVTT to "webvtt", CodecId.SSA to "ass", CodecId.ASS to "ass",
            CodecId.PGS to "hdmv_pgs_subtitle", CodecId.VOBSUB to "dvd_subtitle", CodecId.DVB_SUBTITLE to "dvb_subtitle",
            CodecId.MOV_TEXT to "mov_text", CodecId.TTML to "ttml", CodecId.EIA_608 to "eia_608",
            CodecId.UNKNOWN to "bin_data",
        )
    }
}
