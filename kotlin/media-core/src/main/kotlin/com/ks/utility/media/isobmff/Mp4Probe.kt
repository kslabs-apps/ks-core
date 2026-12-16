// spec: ISO/IEC 14496-12 §4.3 (ftyp), §8.2.2 (mvhd), §8.3.2 (tkhd), §8.4.2 (mdhd, ISO 639-2/T
// packed language), §8.4.3 (hdlr), §8.4.6 (elng), §8.5.2 (stsd, SampleEntry, VisualSampleEntry,
// AudioSampleEntry), §8.6.1.2 (stts), §8.6.6 (elst), §8.7.3 (stsz, stz2), §8.8 (mvex, mehd, trex, moof, tfhd,
// trun), §12.1.4 (pasp), §12.1.5 (colr 'nclx'), §8.12 (sinf, frma);
// Apple QuickTime File Format Specification: "Sound Sample Description (Version 1)" and
// "(Version 2)", "Color Parameter Atom ('colr', 'nclc')", "Mastering Display Color Volume Atom
// ('mdcv')", "Content Light Level Info Atom ('clli')", "Metadata Item List ('ilst')", "User Data
// Atoms" (©nam, ©too), "Language Code Values" (Macintosh language codes), "MPEG-4 Elementary
// Stream Descriptor Atom ('esds')";
// 3GPP TS 26.245 §5.16 (timed text sample entry); §8.3.3 (tref);
// ETSI TS 102 366 Annex F (AC-3 and E-AC-3 in ISO BMFF: dac3, dec3) with ATSC A/52 Table 5.8 (acmod);
// Encapsulation of Opus in ISO Base Media File Format v0.6.8 §4.3.2 (dOps);
// Encapsulation of FLAC in ISO Base Media File Format v0.0.4 §3.3.2 (dfLa) with RFC 9639 §8.2 (STREAMINFO).
package com.ks.utility.media.isobmff

import com.ks.utility.media.AudioInfo
import com.ks.utility.media.CodecId
import com.ks.utility.media.ColourInfo
import com.ks.utility.media.ContainerFormat
import com.ks.utility.media.DolbyVisionConfig
import com.ks.utility.media.LayoutIssue
import com.ks.utility.media.MediaError.Reason
import com.ks.utility.media.MediaInfo
import com.ks.utility.media.MediaLimits
import com.ks.utility.media.TrackInfo
import com.ks.utility.media.TrackType
import com.ks.utility.media.VideoInfo
import com.ks.utility.media.codec.CodecConfigs
import com.ks.utility.media.codec.Codecs
import com.ks.utility.media.codec.ParameterSets
import com.ks.utility.media.fail
import com.ks.utility.media.internal.Cursor
import com.ks.utility.media.internal.SourceReader
import com.ks.utility.media.internal.beUnsigned
import com.ks.utility.media.internal.checkNesting
import com.ks.utility.media.internal.checkSamples
import com.ks.utility.media.internal.fourccAt

/** Reads an MP4, MOV or M4A file's `ftyp`, `moov` and, for fragmented files, its `moof` boxes. */
internal object Mp4Probe {
    /** The most `moof` boxes read for fragment durations and sizes. */
    private const val MAX_FRAGMENTS = 100_000

    /** The largest `moof` read (real ones are a few kilobytes). */
    private const val MAX_MOOF_BYTES = 4 * 1024 * 1024

    fun probe(reader: SourceReader): MediaInfo {
        var majorBrand: String? = null
        var moov: ByteArray? = null
        var mdatSeen = false
        var moovAfterMdat = false
        val moofs = mutableListOf<Box>()
        var at = 0L
        while (true) {
            val box = Boxes.header(reader, at) ?: break
            when (box.type) {
                "ftyp" -> if (majorBrand == null && box.dataSize >= 4) {
                    majorBrand = fourccAt(reader.readFully(box.dataStart, 4), 0)
                }
                "moov" -> if (moov == null) {
                    moov = reader.readFully(box.dataStart, box.dataSize)
                    moovAfterMdat = mdatSeen
                }
                "mdat" -> mdatSeen = true
                "moof" -> if (moofs.size < MAX_FRAGMENTS) moofs += box
            }
            if (box.size == Long.MAX_VALUE - at) break // size 0 on a source of unknown length
            at = box.end
            if (reader.size >= 0 && at > reader.size) break // the last box is cut; keep what was read
        }
        val movie = moov ?: fail(Reason.MALFORMED, "no 'moov' box", 0)
        val container = when (majorBrand) {
            null, "qt  " -> ContainerFormat.MOV
            "M4A ", "M4B ", "M4P " -> ContainerFormat.M4A
            else -> ContainerFormat.MP4
        }
        val parsed = MovieParser(movie, container == ContainerFormat.MOV, reader.limits).parse()
        if (moofs.isNotEmpty()) Fragments(reader, parsed).read(moofs)

        val issues = mutableSetOf<LayoutIssue>()
        if (moovAfterMdat) issues += LayoutIssue.MOOV_AT_END
        if (moofs.isNotEmpty() || parsed.hasMvex) issues += LayoutIssue.FRAGMENTED
        val tracks = parsed.tracks.map { it.toInfo(parsed.timescale) }
        if (tracks.any { it.encrypted }) issues += LayoutIssue.ENCRYPTED

        val movieDuration = parsed.duration?.takeIf { it > 0 }?.let { scale(it, parsed.timescale) }
            ?: parsed.fragmentDuration?.takeIf { it > 0 }?.let { scale(it, parsed.timescale) }
            ?: tracks.mapNotNull { it.durationUs }.maxOrNull()
        return MediaInfo(
            container = container,
            brand = majorBrand,
            durationUs = movieDuration,
            sizeBytes = reader.size,
            title = parsed.title,
            writingApp = parsed.writingApp,
            tracks = tracks,
            layoutIssues = issues,
        )
    }

    /** [value] units of 1/[timescale] s in microseconds, or null without a timescale. */
    internal fun scale(value: Long, timescale: Long): Long? =
        if (timescale <= 0 || value < 0) null else (value.toBigInteger() * 1_000_000.toBigInteger() / timescale.toBigInteger()).toLong()

    /** The movie: timing, metadata and tracks from `moov`. */
    private class Movie {
        var timescale = 0L
        var duration: Long? = null
        var fragmentDuration: Long? = null
        var hasMvex = false
        var title: String? = null
        var writingApp: String? = null
        val tracks = mutableListOf<Track>()
        val trex = mutableMapOf<Long, Pair<Long, Long>>() // track ID to default sample duration and size
    }

    /** A track as read so far; fragments may add samples. */
    private class Track(val id: Long) {
        var enabled = true
        var handler = ""
        var timescale = 0L
        var mediaDuration: Long? = null
        var language: String? = null
        var name: String? = null
        var format = ""
        var codec = CodecId.UNKNOWN
        var encrypted = false
        var sampleCount: Long? = null
        var sampleBytes: Long? = null
        var sampleTicks: Long? = null
        var avgBitrate: Long? = null
        var editDuration: Long? = null
        var chapterTrack = false
        var edits: List<Pair<Long, Long>> = emptyList() // segment duration (movie timescale), media time
        var stts: Int? = null // where the stts payload starts in moov
        var stsz: Int? = null // where the stsz payload starts in moov, after version and flags
        // Video
        var width = 0
        var height = 0
        var parH = 1L
        var parV = 1L
        var bitDepth: Int? = null
        var colour: ColourInfo? = null
        var mastering = false
        var maxCll: Int? = null
        var maxFall: Int? = null
        var dolbyVision: DolbyVisionConfig? = null
        // Audio
        var sampleRate: Int? = null
        var channels: Int? = null
        var sampleBits: Int? = null

        val type: TrackType
            get() = when {
                chapterTrack -> TrackType.OTHER
                else -> typeOfHandler
            }

        private val typeOfHandler: TrackType
            get() = when (handler) {
                "vide" -> TrackType.VIDEO
                "soun" -> TrackType.AUDIO
                "subt", "sbtl", "text", "clcp" -> TrackType.SUBTITLE
                else -> if (codec != CodecId.UNKNOWN) codec.type else TrackType.OTHER
            }

        fun toInfo(movieTimescale: Long): TrackInfo {
            val ticks = mediaDuration?.takeIf { it > 0 } ?: sampleTicks
            // The edit list's presented duration (in the movie's timescale) wins over the media's,
            // which may hold priming or trailing samples the edit list cuts.
            val mediaUs = ticks?.let { scale(it, timescale) }
            val durationUs = editDuration?.takeIf { it > 0 }?.let { scale(it, movieTimescale) } ?: mediaUs
            // The bit rate is over all the samples stored, so over the media's own duration.
            val bitRate = if (sampleBytes != null && mediaUs != null && mediaUs > 0) {
                sampleBytes!! * 8_000_000 / mediaUs
            } else {
                avgBitrate?.takeIf { it > 0 }
            }
            val t = type
            val colourInfo = colour?.let {
                ColourInfo(it.primaries, it.transfer, it.matrix, it.fullRange, mastering, maxCll, maxFall)
            } ?: if (mastering || maxCll != null) ColourInfo(null, null, null, null, mastering, maxCll, maxFall) else null
            return TrackInfo(
                id = id,
                type = t,
                codec = if (chapterTrack) CodecId.UNKNOWN else codec,
                codecTag = format,
                language = language,
                name = name,
                isDefault = enabled,
                isForced = false,
                durationUs = durationUs,
                sizeBytes = sampleBytes,
                bitRate = bitRate,
                sampleCount = sampleCount,
                encrypted = encrypted,
                video = if (t == TrackType.VIDEO) {
                    val displayWidth = if (parH > 0 && parV > 0 && parH != parV) (width * parH / parV).toInt() else width
                    VideoInfo(
                        width = width,
                        height = height,
                        displayWidth = displayWidth,
                        displayHeight = height,
                        frameRate = if (sampleCount != null && sampleCount!! > 0 && mediaUs != null && mediaUs > 0) {
                            sampleCount!! * 1_000_000.0 / mediaUs
                        } else {
                            null
                        },
                        bitDepth = bitDepth,
                        colour = colourInfo,
                        dolbyVision = dolbyVision,
                    )
                } else {
                    null
                },
                audio = if (t == TrackType.AUDIO) AudioInfo(sampleRate, channels, sampleBits.takeIf { codec == CodecId.PCM || codec == CodecId.FLAC || codec == CodecId.ALAC }) else null,
            )
        }
    }

    private class Parsed(val movie: Movie) {
        val tracks get() = movie.tracks
        val timescale get() = movie.timescale
        val duration get() = movie.duration
        val fragmentDuration get() = movie.fragmentDuration
        val hasMvex get() = movie.hasMvex
        val title get() = movie.title
        val writingApp get() = movie.writingApp
    }

    /** §8.2 to §8.8: the boxes inside `moov`. */
    private class MovieParser(private val b: ByteArray, private val quickTime: Boolean, private val limits: MediaLimits) {
        private val maxTracks = limits.maxTracks

        private val movie = Movie()
        private val chapterTracks = mutableSetOf<Long>()
        private var current: Track? = null

        fun parse(): Parsed {
            Boxes.forEachChild(b, 0, b.size) { box ->
                val s = (box.start + box.headerSize).toInt()
                val e = box.end.toInt()
                when (box.type) {
                    "mvhd" -> mvhd(Cursor(b, s, e))
                    "trak" -> {
                        if (movie.tracks.size >= maxTracks) fail(Reason.LIMIT_EXCEEDED, "more than $maxTracks tracks", box.start)
                        trak(s, e)?.let { movie.tracks += it }
                    }
                    "mvex" -> mvex(s, e)
                    "udta" -> udta(s, e)
                    "meta" -> meta(s, e, depth = 2)
                }
            }
            for (track in movie.tracks) trimToEdits(track)
            // QuickTime chapter lists: a text track named by another track's 'chap' reference holds
            // chapter titles, not subtitles.
            for (track in movie.tracks) if (track.id in chapterTracks) track.chapterTrack = true
            return Parsed(movie)
        }

        private fun mvhd(c: Cursor) {
            val version = c.u8()
            c.skip(3)
            if (version == 1) {
                c.skip(16)
                movie.timescale = c.u32()
                movie.duration = c.u64().takeIf { it != -1L }
            } else {
                c.skip(8)
                movie.timescale = c.u32()
                movie.duration = c.u32().takeIf { it != 0xFFFFFFFFL }
            }
        }

        private fun mvex(from: Int, to: Int) {
            movie.hasMvex = true
            Boxes.forEachChild(b, from, to) { box ->
                val c = Cursor(b, (box.start + box.headerSize).toInt(), box.end.toInt())
                when (box.type) {
                    "mehd" -> {
                        val version = c.u8()
                        c.skip(3)
                        movie.fragmentDuration = if (version == 1) c.u64() else c.u32()
                    }
                    "trex" -> {
                        c.skip(4)
                        val id = c.u32()
                        c.skip(4) // default_sample_description_index
                        val duration = c.u32()
                        val size = c.u32()
                        movie.trex[id] = duration to size
                    }
                }
            }
        }

        /** QuickTime user data text (©nam, ©too): 16-bit length, 16-bit language, text. */
        private fun udta(from: Int, to: Int) {
            Boxes.forEachChild(b, from, to) { box ->
                limits.checkNesting(3, box.start)
                val s = (box.start + box.headerSize).toInt()
                val e = box.end.toInt()
                when (box.type) {
                    "©nam" -> movie.title = movie.title ?: userText(s, e)
                    "©too", "©swr" -> movie.writingApp = movie.writingApp ?: userText(s, e)
                    "meta" -> meta(s, e, depth = 3)
                }
            }
        }

        private fun userText(from: Int, to: Int): String? {
            if (to - from < 4) return null
            val length = beUnsigned(b, from, 2).toInt()
            if (length <= 0 || length > to - from - 4) return null
            return String(b, from + 4, length, Charsets.UTF_8).trimEnd('\u0000').ifBlank { null }
        }

        /** `meta` with an `ilst` (QuickTime "Metadata Item List"; in MP4 a full box, in QuickTime not). */
        private fun meta(from: Int, to: Int, depth: Int) {
            // A full box in ISO files: its first four octets are version and flags, not a box size.
            val start = if (to - from >= 8 && fourccAt(b, from + 4) == "hdlr") from else from + 4
            val ilst = Boxes.child(b, start, to, "ilst") ?: return
            limits.checkNesting(depth + 1, ilst.start)
            Boxes.forEachChild(b, (ilst.start + ilst.headerSize).toInt(), ilst.end.toInt()) { item ->
                limits.checkNesting(depth + 3, item.start) // the item's 'data'
                val data = Boxes.child(b, (item.start + item.headerSize).toInt(), item.end.toInt(), "data")
                    ?: return@forEachChild
                val ds = (data.start + data.headerSize).toInt()
                val de = data.end.toInt()
                if (de - ds < 8) return@forEachChild
                val text = String(b, ds + 8, de - ds - 8, Charsets.UTF_8).trimEnd('\u0000').ifBlank { null }
                when (item.type) {
                    "©nam" -> movie.title = text ?: movie.title
                    "©too" -> movie.writingApp = text ?: movie.writingApp
                }
            }
        }

        private fun trak(from: Int, to: Int): Track? {
            var track: Track? = null
            Boxes.child(b, from, to, "tkhd")?.let { box ->
                val c = Cursor(b, (box.start + box.headerSize).toInt(), box.end.toInt())
                val version = c.u8()
                val flags = c.u24()
                c.skip(if (version == 1) 16 else 8)
                track = Track(c.u32()).also { it.enabled = flags and 0x01 != 0 }
            }
            val t = track ?: return null
            Boxes.forEachChild(b, from, to) { box ->
                limits.checkNesting(3, box.start)
                val s = (box.start + box.headerSize).toInt()
                val e = box.end.toInt()
                when (box.type) {
                    "mdia" -> mdia(t, s, e)
                    "edts" -> Boxes.child(b, s, e, "elst")?.let {
                        current = t
                        t.editDuration = elst(it)
                    }
                    // §8.3.3 TrackReferenceBox; QuickTime File Format "Chapter Lists" ('chap').
                    "tref" -> Boxes.child(b, s, e, "chap")?.let { chap ->
                        val c = Cursor(b, (chap.start + chap.headerSize).toInt(), chap.end.toInt())
                        while (c.remaining >= 4) chapterTracks += c.u32()
                    }
                    "udta" -> Boxes.child(b, s, e, "name")?.let { n ->
                        val ns = (n.start + n.headerSize).toInt()
                        t.name = String(b, ns, n.end.toInt() - ns, Charsets.UTF_8).trimEnd('\u0000').ifBlank { null }
                    }
                }
            }
            return t
        }

        /**
         * §8.6.6 `elst`: the sum of the segment durations of the edits that show media
         * (media_time not -1), in the movie's timescale; null when there are none.
         */
        /** The bytes of the first [n] samples of the `stsz` table at [at] (after its version and flags). */
        private fun sizes(at: Int, fixed: Long, n: Long): Long {
            if (fixed != 0L) return fixed * n
            val c = Cursor(b, at + 8)
            var sum = 0L
            var i = 0L
            while (i < n && c.remaining >= 4) { sum += c.u32(); i++ }
            return sum
        }

        /**
         * §8.6.6: samples that start at or after the end of the last edit are not presented, so
         * they are not counted (a zero-length last sample, for example). Samples before the
         * first edit stay: they are needed to decode (AAC priming, B-frames).
         */
        private fun trimToEdits(t: Track) {
            val edits = t.edits.filter { it.second >= 0 && it.first > 0 }
            val sttsAt = t.stts ?: return
            val stszAt = t.stsz ?: return
            val count = t.sampleCount ?: return
            if (edits.isEmpty() || movie.timescale <= 0 || t.timescale <= 0) return
            val end = edits.maxOf { (duration, mediaTime) ->
                val exact = mediaTime.toBigInteger() * movie.timescale.toBigInteger() + duration.toBigInteger() * t.timescale.toBigInteger()
                val (q, r) = exact.divideAndRemainder(movie.timescale.toBigInteger())
                (if (r.signum() > 0) q + java.math.BigInteger.ONE else q).toLong()
            }
            val c = Cursor(b, sttsAt + 4)
            val runs = c.u32()
            var time = 0L
            var presented = 0L
            var run = 0L
            while (run < runs && c.remaining >= 8 && time < end) {
                val n = c.u32()
                val delta = c.u32()
                val inRun = if (delta == 0L) (if (time < end) n else 0L) else minOf(n, ((end - time) + delta - 1) / delta)
                presented += inRun
                time += n * delta
                run++
            }
            if (presented >= count) return
            t.sampleCount = presented
            val fixed = beUnsigned(b, stszAt, 4)
            t.sampleBytes = sizes(stszAt, fixed, presented)
        }

        private fun elst(box: Box): Long? {
            val c = Cursor(b, (box.start + box.headerSize).toInt(), box.end.toInt())
            val version = c.u8()
            c.skip(3)
            val count = c.u32()
            var total = 0L
            val edits = mutableListOf<Pair<Long, Long>>()
            var i = 0L
            while (i < count && c.remaining >= (if (version == 1) 20 else 12)) {
                val duration = if (version == 1) c.u64() else c.u32()
                val mediaTime = if (version == 1) c.u64() else c.u32().toInt().toLong()
                c.skip(4)
                if (mediaTime != -1L && duration > 0) total += duration
                edits += duration to mediaTime
                i++
            }
            current?.edits = edits
            return total.takeIf { it > 0 }
        }

        private fun mdia(t: Track, from: Int, to: Int) {
            var elng: String? = null
            Boxes.forEachChild(b, from, to) { box ->
                limits.checkNesting(4, box.start)
                val s = (box.start + box.headerSize).toInt()
                val e = box.end.toInt()
                val c = Cursor(b, s, e)
                when (box.type) {
                    "mdhd" -> {
                        val version = c.u8()
                        c.skip(3)
                        if (version == 1) {
                            c.skip(16)
                            t.timescale = c.u32()
                            t.mediaDuration = c.u64().takeIf { it != -1L }
                        } else {
                            c.skip(8)
                            t.timescale = c.u32()
                            t.mediaDuration = c.u32().takeIf { it != 0xFFFFFFFFL }
                        }
                        t.language = language(c.u16())
                    }
                    "hdlr" -> {
                        c.skip(8)
                        t.handler = c.fourcc()
                    }
                    "elng" -> {
                        c.skip(4)
                        elng = String(b, c.at, e - c.at, Charsets.US_ASCII).trimEnd('\u0000').ifBlank { null }
                    }
                    "minf" -> Boxes.child(b, s, e, "stbl")?.let {
                        limits.checkNesting(5, it.start)
                        stbl(t, (it.start + it.headerSize).toInt(), it.end.toInt())
                    }
                }
            }
            elng?.takeIf { it != "und" }?.let { t.language = it }
        }

        /** §8.4.2.3: three 5-bit letters, each the letter's code minus 0x60; QuickTime values under 0x400 are Macintosh codes. */
        private fun language(packed: Int): String? {
            if (packed == 0x7FFF) return null
            if (packed < 0x400) return if (packed == 0) "eng" else null
            val text = String(charArrayOf(
                ((packed ushr 10 and 0x1F) + 0x60).toChar(),
                ((packed ushr 5 and 0x1F) + 0x60).toChar(),
                ((packed and 0x1F) + 0x60).toChar(),
            ))
            return text.takeIf { it != "und" && it.all { ch -> ch in 'a'..'z' } }
        }

        private fun stbl(t: Track, from: Int, to: Int) {
            Boxes.forEachChild(b, from, to) { box ->
                limits.checkNesting(6, box.start)
                val s = (box.start + box.headerSize).toInt()
                val e = box.end.toInt()
                val c = Cursor(b, s, e)
                when (box.type) {
                    "stsd" -> {
                        c.skip(4)
                        if (c.u32() > 0) {
                            Boxes.header(b, c.at, e)?.let {
                                limits.checkNesting(7, it.start)
                                sampleEntry(t, it)
                            }
                        }
                    }
                    "stts" -> {
                        t.stts = s
                        c.skip(4)
                        val count = c.u32()
                        var ticks = 0L
                        var samples = 0L
                        var i = 0L
                        while (i < count && c.remaining >= 8) {
                            val n = c.u32()
                            ticks += n * c.u32()
                            samples += n
                            i++
                        }
                        limits.checkSamples(samples, box.start)
                        t.sampleTicks = ticks
                        if (t.sampleCount == null) t.sampleCount = samples
                    }
                    "stsz" -> {
                        c.skip(4)
                        val fixed = c.u32()
                        val count = c.u32()
                        limits.checkSamples(count, box.start)
                        t.sampleCount = count
                        t.stsz = s + 4
                        t.sampleBytes = sizes(s + 4, fixed, count)
                    }
                    "stz2" -> {
                        c.skip(7)
                        val fieldSize = c.u8()
                        val count = c.u32()
                        limits.checkSamples(count, box.start)
                        t.sampleCount = count
                        var sum = 0L
                        var i = 0L
                        while (i < count) {
                            sum += when (fieldSize) {
                                4 -> {
                                    if (c.remaining < 1) break
                                    val byte = b[c.at].toInt() and 0xFF
                                    if (i % 2 == 0L) byte ushr 4 else { c.at++; byte and 0x0F }
                                }
                                8 -> { if (c.remaining < 1) break; c.u8() }
                                16 -> { if (c.remaining < 2) break; c.u16() }
                                else -> break
                            }.toLong()
                            i++
                        }
                        t.sampleBytes = sum
                    }
                }
            }
        }

        private fun sampleEntry(t: Track, entry: Box) {
            val s = (entry.start + entry.headerSize).toInt()
            val e = entry.end.toInt()
            t.format = entry.type
            var format = entry.type
            objectType = null
            when (t.handler) {
                "vide" -> visual(t, s, e)
                "soun" -> audio(t, s, e)
            }
            if (format == "encv" || format == "enca") {
                t.encrypted = true
                val childrenFrom = s + if (t.handler == "vide") 78 else 28
                Boxes.child(b, childrenFrom.coerceAtMost(e), e, "sinf")?.let { sinf ->
                    Boxes.child(b, (sinf.start + sinf.headerSize).toInt(), sinf.end.toInt(), "frma")?.let { frma ->
                        val fs = (frma.start + frma.headerSize).toInt()
                        if (frma.end.toInt() - fs >= 4) format = fourccAt(b, fs)
                    }
                }
                t.format = format
            }
            if (t.codec == CodecId.UNKNOWN || format != entry.type) t.codec = Codecs.mp4(format, objectType)
        }

        private var objectType: Int? = null

        /** §8.5.2.2 VisualSampleEntry: 8 octets of SampleEntry, then 70 of visual fields, then boxes. */
        private fun visual(t: Track, from: Int, to: Int) {
            var avcConfig: ByteArray? = null
            var hevcConfig: ByteArray? = null
            if (to - from < 78) return
            t.width = beUnsigned(b, from + 24, 2).toInt()
            t.height = beUnsigned(b, from + 26, 2).toInt()
            objectType = null
            Boxes.forEachChild(b, from + 78, to) { box ->
                limits.checkNesting(8, box.start)
                val s = (box.start + box.headerSize).toInt()
                val e = box.end.toInt()
                val payload = { b.copyOfRange(s, e) }
                when (box.type) {
                    "avcC" -> {
                        avcConfig = payload()
                        t.bitDepth = CodecConfigs.avcBitDepth(avcConfig)
                    }
                    "hvcC" -> {
                        hevcConfig = payload()
                        t.bitDepth = CodecConfigs.hevcBitDepth(hevcConfig)
                    }
                    "av1C" -> t.bitDepth = CodecConfigs.av1BitDepth(payload())
                    "vpcC" -> CodecConfigs.vpcC(payload())?.let { vp ->
                        t.bitDepth = vp.bitDepth
                        if (t.colour == null) t.colour = ColourInfo(vp.primaries.stated(), vp.transfer.stated(), vp.matrix.stated(), vp.fullRange, false, null, null)
                    }
                    "colr" -> colr(t, s, e)
                    "pasp" -> if (e - s >= 8) {
                        t.parH = beUnsigned(b, s, 4)
                        t.parV = beUnsigned(b, s + 4, 4)
                    }
                    "mdcv" -> t.mastering = true
                    "clli" -> if (e - s >= 4) {
                        t.maxCll = beUnsigned(b, s, 2).toInt()
                        t.maxFall = beUnsigned(b, s + 2, 2).toInt()
                    }
                    "dvcC", "dvvC", "dvwC" -> t.dolbyVision = CodecConfigs.dolbyVision(payload())
                    "esds" -> objectType = esdsObjectType(s, e)
                    "btrt" -> if (e - s >= 12) t.avgBitrate = beUnsigned(b, s + 8, 4)
                }
            }
            // The colour and bit depth the SPS states, where the sample entry leaves them out.
            val sps = ParameterSets.avc(avcConfig) ?: ParameterSets.hevc(hevcConfig)
            if (sps != null) {
                t.colour = ParameterSets.merge(t.colour, sps)
                if (sps.bitDepth != null) t.bitDepth = sps.bitDepth
            }
            t.codec = Codecs.mp4(t.format, objectType)
        }

        /** §12.1.5 `colr`: 'nclx' (ISO, with the full-range bit) or 'nclc' (QuickTime, without). */
        private fun colr(t: Track, from: Int, to: Int) {
            if (to - from < 10) return
            val kind = fourccAt(b, from)
            if (kind != "nclx" && kind != "nclc") return
            val full = if (kind == "nclx" && to - from >= 11) (b[from + 10].toInt() and 0x80) != 0 else null
            t.colour = ColourInfo(
                beUnsigned(b, from + 4, 2).toInt().stated(),
                beUnsigned(b, from + 6, 2).toInt().stated(),
                beUnsigned(b, from + 8, 2).toInt().stated(),
                full,
                false,
                null,
                null,
            )
        }

        /** H.273 value 2 means "unspecified": reported as not stated. */
        private fun Int.stated(): Int? = takeIf { it != 2 }

        /**
         * AudioSampleEntry (§8.5.2.2) and QuickTime's sound sample descriptions: 8 octets of
         * SampleEntry, version(16), revision(16), vendor(32), channelcount(16), samplesize(16),
         * compression ID(16), packet size(16), samplerate(16.16) = 28 octets; QuickTime version 1
         * adds 16 octets, version 2 adds 36 (with the real rate and channel count).
         */
        private fun audio(t: Track, from: Int, to: Int) {
            if (to - from < 28) return
            val version = beUnsigned(b, from + 8, 2).toInt()
            t.channels = beUnsigned(b, from + 16, 2).toInt()
            t.sampleBits = beUnsigned(b, from + 18, 2).toInt()
            t.sampleRate = (beUnsigned(b, from + 24, 4) ushr 16).toInt()
            var children = from + 28
            if (quickTime && version == 1) {
                children += 16
            } else if (quickTime && version == 2 && to - from >= 64) {
                val rate = java.lang.Double.longBitsToDouble(beUnsigned(b, from + 32, 8))
                if (rate > 0 && rate.isFinite()) t.sampleRate = rate.toInt()
                t.channels = beUnsigned(b, from + 40, 4).toInt()
                t.sampleBits = beUnsigned(b, from + 48, 4).toInt()
                children += 36
            }
            objectType = null
            audioChildren(t, children.coerceAtMost(to), to)
            t.codec = Codecs.mp4(t.format, objectType)
            when (t.codec) {
                CodecId.OPUS -> t.sampleRate = 48_000 // RFC 7845 §5.1: Opus always decodes at 48 kHz
                // QuickTime "Sound Sample Description": these formats name their sample size.
                CodecId.PCM -> PCM_BITS[t.format]?.let { t.sampleBits = it }
                else -> {}
            }
        }

        private fun audioChildren(t: Track, from: Int, to: Int, depth: Int = 0) {
            Boxes.forEachChild(b, from, to) { box ->
                limits.checkNesting(8 + depth, box.start)
                val s = (box.start + box.headerSize).toInt()
                val e = box.end.toInt()
                when (box.type) {
                    "esds" -> objectType = esdsObjectType(s, e)
                    "wave" -> if (depth < 2) audioChildren(t, s, e, depth + 1) // QuickTime: the codec's own atoms sit inside 'wave'
                    "dac3" -> if (e - s >= 3) dac3(t, s)
                    "dec3" -> if (e - s >= 5) dec3(t, s, e)
                    "dOps" -> if (e - s >= 2) t.channels = b[s + 1].toInt() and 0xFF
                    "dfLa" -> dfLa(t, s, e)
                    "srat" -> if (e - s >= 8) t.sampleRate = beUnsigned(b, s + 4, 4).toInt()
                    "btrt" -> if (e - s >= 12) t.avgBitrate = beUnsigned(b, s + 8, 4)
                }
            }
        }

        /** ETSI TS 102 366 F.4: fscod(2) bsid(5) bsmod(3) acmod(3) lfeon(1) bit_rate_code(5). */
        private fun dac3(t: Track, from: Int) {
            val bits = beUnsigned(b, from, 3).toInt()
            val acmod = (bits ushr 11) and 0x07
            val lfe = (bits ushr 10) and 0x01
            t.channels = ACMOD_CHANNELS[acmod] + lfe
            SAMPLE_RATES[(bits ushr 22) and 0x03]?.let { t.sampleRate = it }
        }

        /**
         * ETSI TS 102 366 F.6: data_rate(13) num_ind_sub(3), then per independent substream
         * fscod(2) bsid(5) reserved(1) asvc(1) bsmod(3) acmod(3) lfeon(1) reserved(3)
         * num_dep_sub(4) and chan_loc(9) or reserved(1). Channels of the first substream, plus
         * those its dependent substreams add (chan_loc, Table F.6.1).
         */
        private fun dec3(t: Track, from: Int, to: Int) {
            val c = BitCursor(b, from, to)
            c.bits(13)
            c.bits(3)
            val fscod = c.bits(2)
            c.bits(5 + 1 + 1 + 3)
            val acmod = c.bits(3)
            val lfe = c.bits(1)
            c.bits(3)
            val dependents = c.bits(4)
            var extra = 0
            if (dependents > 0) {
                val loc = c.bits(9)
                for (bit in 0 until 9) if (loc and (1 shl (8 - bit)) != 0) extra += CHAN_LOC_CHANNELS[bit]
            }
            t.channels = ACMOD_CHANNELS[acmod] + lfe + extra
            SAMPLE_RATES[fscod]?.let { t.sampleRate = it }
        }

        /** dfLa: a full box, then FLAC metadata blocks; STREAMINFO (RFC 9639 §8.2) gives rate, channels and bits. */
        private fun dfLa(t: Track, from: Int, to: Int) {
            val at = from + 4
            if (to - at < 4 + 18) return
            if (b[at].toInt() and 0x7F != 0) return // the first block must be STREAMINFO
            val c = BitCursor(b, at + 4 + 10, to)
            t.sampleRate = c.bits(20)
            t.channels = c.bits(3) + 1
            t.sampleBits = c.bits(5) + 1
        }

        /**
         * The object type indication in `esds`: a full box holding an ES descriptor (tag 3) with
         * a decoder config descriptor (tag 4) whose first octet is the object type indication.
         * Descriptor sizes are 1 to 4 octets of 7 bits each.
         */
        private fun esdsObjectType(from: Int, to: Int): Int? {
            var at = from + 4
            fun descriptor(): Pair<Int, Int>? { // tag, payload start
                if (at >= to) return null
                val tag = b[at++].toInt() and 0xFF
                var length = 0
                for (i in 0 until 4) {
                    if (at >= to) return null
                    val byte = b[at++].toInt() and 0xFF
                    length = (length shl 7) or (byte and 0x7F)
                    if (byte and 0x80 == 0) break
                }
                return tag to at
            }
            val es = descriptor() ?: return null
            if (es.first != 0x03) return null
            if (to - at < 3) return null
            at += 2 // ES_ID
            val flags = b[at++].toInt() and 0xFF
            if (flags and 0x80 != 0) at += 2 // dependsOn_ES_ID
            if (flags and 0x40 != 0) { if (at >= to) return null; at += 1 + (b[at].toInt() and 0xFF) } // URL
            if (flags and 0x20 != 0) at += 2 // OCR_ES_Id
            val config = descriptor() ?: return null
            if (config.first != 0x04 || at >= to) return null
            return b[at].toInt() and 0xFF
        }
    }

    /** ISO BMFF fragments (§8.8): sample counts, durations and sizes added from each `moof`. */
    private class Fragments(private val reader: SourceReader, private val parsed: Parsed) {
        private val byId = parsed.tracks.associateBy { it.id }
        private val counts = mutableMapOf<Long, Long>()
        private val ticks = mutableMapOf<Long, Long>()
        private val bytes = mutableMapOf<Long, Long>()

        fun read(moofs: List<Box>) {
            for (moof in moofs) {
                if (moof.dataSize > MAX_MOOF_BYTES) continue
                val m = reader.readFully(moof.dataStart, moof.dataSize, keep = false) // dropped before the next
                Boxes.forEachChild(m, 0, m.size) { traf ->
                    reader.limits.checkNesting(2, moof.dataStart + traf.start)
                    if (traf.type == "traf") traf(m, (traf.start + traf.headerSize).toInt(), traf.end.toInt(), moof.dataStart)
                }
            }
            for ((id, track) in byId) {
                val n = counts[id] ?: continue
                reader.limits.checkSamples((track.sampleCount ?: 0) + n, 0)
                track.sampleCount = (track.sampleCount ?: 0) + n
                track.sampleBytes = (track.sampleBytes ?: 0) + (bytes[id] ?: 0)
                val d = ticks[id] ?: 0
                if (track.mediaDuration == null || track.mediaDuration == 0L) track.sampleTicks = (track.sampleTicks ?: 0) + d
            }
        }

        private fun traf(m: ByteArray, from: Int, to: Int, base: Long) {
            var id = -1L
            var defaultDuration = 0L
            var defaultSize = 0L
            Boxes.forEachChild(m, from, to) { box ->
                reader.limits.checkNesting(3, base + box.start)
                val c = Cursor(m, (box.start + box.headerSize).toInt(), box.end.toInt())
                when (box.type) {
                    "tfhd" -> {
                        c.skip(1)
                        val flags = c.u24()
                        id = c.u32()
                        val trex = parsed.movie.trex[id]
                        defaultDuration = trex?.first ?: 0
                        defaultSize = trex?.second ?: 0
                        if (flags and 0x01 != 0) c.skip(8)
                        if (flags and 0x02 != 0) c.skip(4)
                        if (flags and 0x08 != 0) defaultDuration = c.u32()
                        if (flags and 0x10 != 0) defaultSize = c.u32()
                    }
                    "trun" -> if (id >= 0) {
                        c.skip(1)
                        val flags = c.u24()
                        val n = c.u32()
                        reader.limits.checkSamples((counts[id] ?: 0) + n, base + box.start) // before the loop over them
                        if (flags and 0x01 != 0) c.skip(4)
                        if (flags and 0x04 != 0) c.skip(4)
                        var d = 0L
                        var s = 0L
                        var i = 0L
                        val perSample = Integer.bitCount(flags and 0xF00) * 4
                        while (i < n) {
                            if (perSample > 0 && c.remaining < perSample) break
                            d += if (flags and 0x100 != 0) c.u32() else defaultDuration
                            s += if (flags and 0x200 != 0) c.u32() else defaultSize
                            if (flags and 0x400 != 0) c.skip(4)
                            if (flags and 0x800 != 0) c.skip(4)
                            i++
                        }
                        counts.merge(id, i, Long::plus)
                        ticks.merge(id, d, Long::plus)
                        bytes.merge(id, s, Long::plus)
                    }
                }
            }
        }
    }

    /** QuickTime uncompressed sound formats whose name gives the bits per sample. */
    private val PCM_BITS = mapOf("in24" to 24, "in32" to 32, "fl32" to 32, "fl64" to 64)

    /** A/52 Table 5.8: full-bandwidth channels per acmod. */
    private val ACMOD_CHANNELS = intArrayOf(2, 1, 2, 3, 3, 4, 4, 5)

    /** ETSI TS 102 366 Table F.6.1, chan_loc bits from the most significant: channels each location adds. */
    private val CHAN_LOC_CHANNELS = intArrayOf(2, 2, 1, 1, 2, 2, 2, 1, 1)

    /** A/52 Table 5.6: fscod to sample rate (3 is reserved). */
    private val SAMPLE_RATES = arrayOf<Int?>(48_000, 44_100, 32_000, null)

    /** Reads bits most significant first; reads past the end give zeros. */
    private class BitCursor(private val b: ByteArray, from: Int, private val to: Int) {
        private var bit = from.toLong() * 8

        fun bits(n: Int): Int {
            var value = 0
            repeat(n) {
                val byte = (bit ushr 3).toInt()
                val v = if (byte < to) (b[byte].toInt() ushr (7 - (bit and 7).toInt())) and 1 else 0
                value = (value shl 1) or v
                bit++
            }
            return value
        }
    }
}
