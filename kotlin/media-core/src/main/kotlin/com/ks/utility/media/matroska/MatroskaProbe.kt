// spec: RFC 9559 (Matroska) §5.1 (Segment and its top-level children), §5.1.1 (SeekHead),
// §5.1.2 (Info), §5.1.4 (Tracks, TrackEntry, Video, Colour, Audio, ContentEncodings,
// BlockAdditionMapping), §5.1.8 (Tags); §6.4 for TargetTypeValue; RFC 8794 §4-§7 (EBML);
// the Matroska Tags specification's statistics tag names (DURATION, NUMBER_OF_BYTES, BPS,
// NUMBER_OF_FRAMES); WebM: the WebM container guidelines (DocType "webm").
package com.ks.utility.media.matroska

import com.ks.utility.media.AudioInfo
import com.ks.utility.media.CodecId
import com.ks.utility.media.ColourInfo
import com.ks.utility.media.ContainerFormat
import com.ks.utility.media.LayoutIssue
import com.ks.utility.media.MediaError.Reason
import com.ks.utility.media.MediaInfo
import com.ks.utility.media.MediaLimits
import com.ks.utility.media.MediaParseException
import com.ks.utility.media.TrackInfo
import com.ks.utility.media.TrackType
import com.ks.utility.media.VideoInfo
import com.ks.utility.media.codec.CodecConfigs
import com.ks.utility.media.codec.Codecs
import com.ks.utility.media.codec.ParameterSets
import com.ks.utility.media.ebml.Ebml
import com.ks.utility.media.ebml.EbmlElement
import com.ks.utility.media.fail
import com.ks.utility.media.internal.SourceReader
import com.ks.utility.media.internal.checkNesting
import kotlin.math.roundToLong

/** Reads a Matroska or WebM file's EBML header, Info, Tracks and Tags, wherever they stand. */
internal object MatroskaProbe {
    private const val DEFAULT_TIMESTAMP_SCALE = 1_000_000L // RFC 9559, TimestampScale default

    fun probe(reader: SourceReader): MediaInfo {
        val ebml = Ebml.header(reader, 0)?.takeIf { it.id == Ebml.EBML }
            ?: fail(Reason.MALFORMED, "no EBML header", 0)
        val ebmlEnd = ebml.end ?: fail(Reason.MALFORMED, "EBML header of unknown size", 0)
        val header = reader.readFully(ebml.dataStart, ebml.size)
        var docType = "matroska" // RFC 8794 §11.2.6 has no default; Matroska files that omit it are rare
        Ebml.forEachChild(header, 0, header.size) { child, end ->
            if (child.id == Ebml.DOC_TYPE) docType = Ebml.string(header, child.dataStart.toInt(), end)
        }
        val container = when (docType) {
            "webm" -> ContainerFormat.WEBM
            "matroska" -> ContainerFormat.MATROSKA
            else -> fail(Reason.UNKNOWN_FORMAT, "EBML DocType '$docType' is not Matroska", ebml.dataStart)
        }

        val segment = findSegment(reader, ebmlEnd)
        val walk = Walk(reader, segment)
        walk.run()
        val tracksBytes = walk.tracks ?: fail(Reason.MALFORMED, "no Tracks element found", segment.dataStart)

        val info = walk.info
        var timestampScale = DEFAULT_TIMESTAMP_SCALE
        var duration: Double? = null
        var title: String? = null
        var writingApp: String? = null
        if (info != null) {
            Ebml.forEachChild(info, 0, info.size) { child, end ->
                reader.limits.checkNesting(3, child.start)
                val from = child.dataStart.toInt()
                when (child.id) {
                    MatroskaIds.TIMESTAMP_SCALE -> Ebml.unsigned(info, from, end)?.takeIf { it > 0 }?.let { timestampScale = it }
                    MatroskaIds.DURATION -> duration = Ebml.float(info, from, end)
                    MatroskaIds.TITLE -> title = Ebml.string(info, from, end).ifBlank { null }
                    MatroskaIds.WRITING_APP -> writingApp = Ebml.string(info, from, end).ifBlank { null }
                }
            }
        }
        val durationUs = duration?.takeIf { it > 0 && it.isFinite() }?.let { (it * timestampScale / 1000.0).roundToLong() }

        val tags = Tags.parse(walk.tags, reader.limits)
        val tracks = mutableListOf<TrackInfo>()
        var encrypted = false
        Ebml.forEachChild(tracksBytes, 0, tracksBytes.size) { entry, end ->
            if (entry.id != MatroskaIds.TRACK_ENTRY) return@forEachChild
            reader.limits.checkNesting(3, entry.start)
            if (tracks.size >= reader.limits.maxTracks) fail(Reason.LIMIT_EXCEEDED, "more than ${reader.limits.maxTracks} tracks", entry.start)
            val track = TrackParser(tracksBytes, entry.dataStart.toInt(), end, reader.limits).parse(tags)
            if (track != null) {
                encrypted = encrypted || track.encrypted
                tracks += track
            }
        }

        val issues = mutableSetOf<LayoutIssue>()
        if (walk.tracksAfterClusters) issues += LayoutIssue.TRACKS_AFTER_CLUSTERS
        if (walk.cuesOnlyThroughChain) issues += LayoutIssue.CHAINED_SEEK_HEAD
        if (walk.noCues) issues += LayoutIssue.NO_CUES
        if (encrypted) issues += LayoutIssue.ENCRYPTED

        return MediaInfo(
            container = container,
            brand = docType,
            durationUs = durationUs,
            sizeBytes = reader.size,
            title = title ?: tags.global["TITLE"],
            writingApp = writingApp,
            tracks = tracks,
            layoutIssues = issues,
        )
    }

    /** The Segment after the EBML header (Void and CRC-32 may stand between them). */
    private fun findSegment(reader: SourceReader, from: Long): EbmlElement {
        var at = from
        while (true) {
            val element = Ebml.header(reader, at) ?: fail(Reason.TRUNCATED, "no Segment", at)
            if (element.id == MatroskaIds.SEGMENT) return element
            at = element.end ?: fail(Reason.MALFORMED, "element of unknown size before the Segment", at)
        }
    }

    /**
     * The walk over the Segment's top-level children: first up to the first Cluster, then to the
     * positions the SeekHeads name (chained ones too), then, only when Info or Tracks are still
     * missing, or no SeekHead exists, on past the Clusters by their sizes to the end.
     */
    private class Walk(private val reader: SourceReader, segment: EbmlElement) {
        private val segmentStart = segment.dataStart
        private val segmentEnd = segment.end ?: if (reader.size >= 0) reader.size else Long.MAX_VALUE

        var info: ByteArray? = null
        var tracks: ByteArray? = null
        val tags = mutableListOf<ByteArray>()
        var tracksAfterClusters = false
        var cuesOnlyThroughChain = false
        var noCues = false

        private var firstCluster: Long? = null
        private var sawCues = false
        private var sawCuesBeforeCluster = false
        private var sawSeekHead = false
        private var cuesInFirstSeekHeads = false
        private var cuesInChain = false
        private val loadedAt = mutableSetOf<Long>()
        private val seekHeadsRead = mutableSetOf<Long>()
        private val pendingSeekHeads = ArrayDeque<Long>()
        private val targets = mutableListOf<Pair<Long, Long>>() // element ID, file position

        fun run() {
            // 1. Top level up to the first Cluster.
            walk(segmentStart, stopAtCluster = true)
            // 2. Chained SeekHeads, then the elements they name.
            var hops = 0
            while (pendingSeekHeads.isNotEmpty() && hops < reader.limits.maxSeekHeads) {
                val at = pendingSeekHeads.removeFirst()
                if (!seekHeadsRead.add(at)) continue
                hops++
                val element = headerAt(at) ?: continue
                if (element.id == MatroskaIds.SEEK_HEAD) readSeekHead(element, chained = true)
            }
            for ((id, at) in targets) {
                if (at in loadedAt) continue
                val element = headerAt(at) ?: continue
                if (element.id != id) continue
                load(element)
            }
            // 3. A forward scan when the index did not lead to what is needed.
            val scanFrom = firstCluster
            if (scanFrom != null && (tracks == null || info == null || !sawSeekHead)) {
                walk(scanFrom, stopAtCluster = false)
                if (!sawCues && !cuesInFirstSeekHeads && !cuesInChain) noCues = true
            } else if (sawSeekHead && !sawCues && !cuesInFirstSeekHeads && !cuesInChain) {
                noCues = true
            }
            cuesOnlyThroughChain = cuesInChain && !cuesInFirstSeekHeads && !sawCuesBeforeCluster
        }

        /** The element header at file position [at], or null when it is outside the segment or broken. */
        private fun headerAt(at: Long): EbmlElement? {
            if (at < segmentStart || at >= segmentEnd || reader.atEnd(at)) return null
            return try {
                Ebml.header(reader, at)
            } catch (e: MediaParseException) {
                if (e.error.reason == Reason.LIMIT_EXCEEDED || e.error.reason == Reason.IO) throw e
                null
            }
        }

        private fun walk(from: Long, stopAtCluster: Boolean) {
            var at = from
            while (at < segmentEnd) {
                val element = Ebml.header(reader, at) ?: return
                reader.limits.checkNesting(2, at)
                when (element.id) {
                    MatroskaIds.CLUSTER -> {
                        if (firstCluster == null) {
                            firstCluster = at
                            if (tracks == null) tracksAfterClusters = true
                        }
                        if (stopAtCluster) return
                    }
                    MatroskaIds.SEEK_HEAD -> {
                        if (seekHeadsRead.add(at)) readSeekHead(element, chained = firstCluster != null)
                    }
                    MatroskaIds.CUES -> {
                        sawCues = true
                        if (firstCluster == null) sawCuesBeforeCluster = true
                    }
                    MatroskaIds.INFO, MatroskaIds.TRACKS, MatroskaIds.TAGS -> if (at !in loadedAt) load(element)
                }
                at = element.end ?: return // an element of unknown size (a live Cluster) cannot be skipped
            }
        }

        private fun readSeekHead(element: EbmlElement, chained: Boolean) {
            sawSeekHead = true
            val body = reader.readFully(element.dataStart, element.size.coerceAtLeast(0))
            SeekHeads.seeks(body, 0, body.size) { id, position ->
                val at = segmentStart + position
                when (id) {
                    MatroskaIds.SEEK_HEAD -> pendingSeekHeads += at
                    MatroskaIds.CUES -> if (chained) cuesInChain = true else cuesInFirstSeekHeads = true
                    MatroskaIds.INFO, MatroskaIds.TRACKS, MatroskaIds.TAGS -> targets += id to at
                }
            }
        }

        private fun load(element: EbmlElement) {
            if (!element.sizeKnown) return
            loadedAt += element.start
            val body = reader.readFully(element.dataStart, element.size)
            when (element.id) {
                MatroskaIds.INFO -> if (info == null) info = body
                MatroskaIds.TRACKS -> if (tracks == null) tracks = body
                MatroskaIds.TAGS -> tags += body
            }
        }
    }

    /** The Tags elements' simple tags: per TrackUID, and for the whole file. */
    private class Tags(val byTrack: Map<Long, Map<String, String>>, val global: Map<String, String>) {
        companion object {
            fun parse(elements: List<ByteArray>, limits: MediaLimits): Tags {
                val byTrack = mutableMapOf<Long, MutableMap<String, String>>()
                val global = mutableMapOf<String, String>()
                for (bytes in elements) {
                    Ebml.forEachChild(bytes, 0, bytes.size) { tag, tagEnd ->
                        if (tag.id != MatroskaIds.TAG) return@forEachChild
                        limits.checkNesting(3, tag.start)
                        val trackUids = mutableListOf<Long>()
                        val simple = mutableMapOf<String, String>()
                        Ebml.forEachChild(bytes, tag.dataStart.toInt(), tagEnd) { child, end ->
                            limits.checkNesting(4, child.start)
                            when (child.id) {
                                MatroskaIds.TARGETS -> Ebml.forEachChild(bytes, child.dataStart.toInt(), end) { t, tEnd ->
                                    limits.checkNesting(5, t.start)
                                    if (t.id == MatroskaIds.TAG_TRACK_UID) {
                                        Ebml.unsigned(bytes, t.dataStart.toInt(), tEnd)?.takeIf { it != 0L }?.let { trackUids += it }
                                    }
                                }
                                MatroskaIds.SIMPLE_TAG -> {
                                    var name: String? = null
                                    var value: String? = null
                                    Ebml.forEachChild(bytes, child.dataStart.toInt(), end) { s, sEnd ->
                                        limits.checkNesting(5, s.start)
                                        if (s.id == MatroskaIds.TAG_NAME) name = Ebml.string(bytes, s.dataStart.toInt(), sEnd)
                                        if (s.id == MatroskaIds.TAG_STRING) value = Ebml.string(bytes, s.dataStart.toInt(), sEnd)
                                    }
                                    val n = name
                                    val v = value
                                    if (n != null && v != null) simple.putIfAbsent(n.uppercase(), v)
                                }
                            }
                        }
                        if (trackUids.isEmpty()) {
                            simple.forEach { (k, v) -> global.putIfAbsent(k, v) }
                        } else {
                            for (uid in trackUids) {
                                val map = byTrack.getOrPut(uid) { mutableMapOf() }
                                simple.forEach { (k, v) -> map.putIfAbsent(k, v) }
                            }
                        }
                    }
                }
                return Tags(byTrack, global)
            }
        }
    }

    /** One TrackEntry (RFC 9559 §5.1.4). */
    private class TrackParser(private val b: ByteArray, private val from: Int, private val to: Int, private val limits: MediaLimits) {
        private var number: Long? = null
        private var uid: Long? = null
        private var trackType: Long? = null
        private var flagDefault = true
        private var flagForced = false
        private var defaultDuration: Long? = null
        private var name: String? = null
        private var language: String = "eng"
        private var languageBcp47: String? = null
        private var codecId = ""
        private var codecPrivate: ByteArray? = null
        private var encrypted = false
        private var dolbyVision: ByteArray? = null
        private var video: VideoFields? = null
        private var audio: AudioFields? = null

        fun parse(tags: Tags): TrackInfo? {
            Ebml.forEachChild(b, from, to) { c, end ->
                limits.checkNesting(4, c.start)
                val s = c.dataStart.toInt()
                when (c.id) {
                    MatroskaIds.TRACK_NUMBER -> number = Ebml.unsigned(b, s, end)
                    MatroskaIds.TRACK_UID -> uid = Ebml.unsigned(b, s, end)
                    MatroskaIds.TRACK_TYPE -> trackType = Ebml.unsigned(b, s, end)
                    MatroskaIds.FLAG_DEFAULT -> flagDefault = Ebml.unsigned(b, s, end) != 0L
                    MatroskaIds.FLAG_FORCED -> flagForced = (Ebml.unsigned(b, s, end) ?: 0L) != 0L
                    MatroskaIds.DEFAULT_DURATION -> defaultDuration = Ebml.unsigned(b, s, end)
                    MatroskaIds.NAME -> name = Ebml.string(b, s, end).ifBlank { null }
                    MatroskaIds.LANGUAGE -> language = Ebml.string(b, s, end)
                    MatroskaIds.LANGUAGE_BCP47 -> languageBcp47 = Ebml.string(b, s, end).ifBlank { null }
                    MatroskaIds.CODEC_ID -> codecId = Ebml.string(b, s, end)
                    MatroskaIds.CODEC_PRIVATE -> codecPrivate = b.copyOfRange(s, end)
                    MatroskaIds.VIDEO -> video = VideoFields.parse(b, s, end, limits)
                    MatroskaIds.AUDIO -> audio = AudioFields.parse(b, s, end, limits)
                    MatroskaIds.CONTENT_ENCODINGS -> encrypted = encrypted || isEncrypted(s, end)
                    MatroskaIds.BLOCK_ADDITION_MAPPING -> dolbyVision = dolbyVision ?: dolbyVisionMapping(s, end)
                }
            }
            val id = number ?: return null
            val codec = Codecs.matroska(codecId, codecPrivate)
            val type = when (trackType) {
                1L -> TrackType.VIDEO
                2L -> TrackType.AUDIO
                17L -> TrackType.SUBTITLE
                else -> if (codec != CodecId.UNKNOWN) codec.type else TrackType.OTHER
            }
            val stats = uid?.let { tags.byTrack[it] }.orEmpty()
            val lang = (languageBcp47 ?: language).takeIf { it.isNotBlank() && it != "und" }
            return TrackInfo(
                id = id,
                type = type,
                codec = codec,
                codecTag = codecId,
                language = lang,
                name = name,
                isDefault = flagDefault,
                isForced = flagForced,
                durationUs = stats["DURATION"]?.let(::parseDuration),
                sizeBytes = stats["NUMBER_OF_BYTES"]?.trim()?.toLongOrNull(),
                bitRate = stats["BPS"]?.trim()?.toLongOrNull(),
                sampleCount = stats["NUMBER_OF_FRAMES"]?.trim()?.toLongOrNull(),
                encrypted = encrypted,
                video = if (type == TrackType.VIDEO) videoInfo(codec) else null,
                audio = if (type == TrackType.AUDIO) {
                    // BitDepth means bits per sample only for uncompressed and lossless codecs.
                    val depth = audio?.bitDepth.takeIf { codec == CodecId.PCM || codec == CodecId.FLAC || codec == CodecId.ALAC }
                    AudioInfo(audio?.rate ?: 8000, audio?.channels ?: 1, depth)
                } else {
                    null
                },
            )
        }

        private fun videoInfo(codec: CodecId): VideoInfo {
            val v = video ?: VideoFields()
            val width = v.width ?: 0
            val height = v.height ?: 0
            var displayWidth = width
            var displayHeight = height
            val dw = v.displayWidth
            val dh = v.displayHeight
            if (dw != null && dh != null && dw > 0 && dh > 0) {
                when (v.displayUnit) {
                    0L -> { displayWidth = dw.toInt(); displayHeight = dh.toInt() }
                    3L -> { displayWidth = (height.toLong() * dw / dh).toInt(); displayHeight = height }
                }
            }
            // The colour and bit depth the SPS states, where the Colour element leaves them out.
            val sps = when (codec) {
                CodecId.H264 -> ParameterSets.avc(codecPrivate)
                CodecId.HEVC -> ParameterSets.hevc(codecPrivate)
                else -> null
            }
            val bitDepth = v.bitsPerChannel?.toInt()?.takeIf { it > 0 } ?: sps?.bitDepth ?: when (codec) {
                CodecId.HEVC -> CodecConfigs.hevcBitDepth(codecPrivate)
                CodecId.AV1 -> CodecConfigs.av1BitDepth(codecPrivate)
                CodecId.H264 -> CodecConfigs.avcBitDepth(codecPrivate)
                else -> null
            }
            return VideoInfo(
                width = width,
                height = height,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                frameRate = defaultDuration?.takeIf { it > 0 }?.let { 1_000_000_000.0 / it },
                bitDepth = bitDepth,
                colour = ParameterSets.merge(v.colour, sps),
                dolbyVision = CodecConfigs.dolbyVision(dolbyVision),
            )
        }

        /** RFC 9559: a ContentEncoding of type 1, or with a ContentEncryption, encrypts the samples. */
        private fun isEncrypted(from: Int, to: Int): Boolean {
            var found = false
            Ebml.forEachChild(b, from, to) { enc, end ->
                limits.checkNesting(5, enc.start)
                if (enc.id != MatroskaIds.CONTENT_ENCODING) return@forEachChild
                Ebml.forEachChild(b, enc.dataStart.toInt(), end) { c, cEnd ->
                    limits.checkNesting(6, c.start)
                    if (c.id == MatroskaIds.CONTENT_ENCRYPTION) found = true
                    if (c.id == MatroskaIds.CONTENT_ENCODING_TYPE && Ebml.unsigned(b, c.dataStart.toInt(), cEnd) == 1L) found = true
                }
            }
            return found
        }

        /** RFC 9559: a BlockAdditionMapping whose BlockAddIDType is a Dolby Vision configuration. */
        private fun dolbyVisionMapping(from: Int, to: Int): ByteArray? {
            var type: Long? = null
            var extra: ByteArray? = null
            Ebml.forEachChild(b, from, to) { c, end ->
                limits.checkNesting(5, c.start)
                val s = c.dataStart.toInt()
                if (c.id == MatroskaIds.BLOCK_ADD_ID_TYPE) type = Ebml.unsigned(b, s, end)
                if (c.id == MatroskaIds.BLOCK_ADD_ID_EXTRA_DATA) extra = b.copyOfRange(s, end)
            }
            return extra.takeIf { type in CodecConfigs.DOLBY_VISION_BLOCK_ADD_TYPES }
        }
    }

    /** RFC 9559 Video and its Colour. */
    private class VideoFields(
        var width: Int? = null,
        var height: Int? = null,
        var displayWidth: Long? = null,
        var displayHeight: Long? = null,
        var displayUnit: Long = 0,
        var bitsPerChannel: Long? = null,
        var colour: ColourInfo? = null,
    ) {
        companion object {
            fun parse(b: ByteArray, from: Int, to: Int, limits: MediaLimits): VideoFields {
                val v = VideoFields()
                Ebml.forEachChild(b, from, to) { c, end ->
                    limits.checkNesting(5, c.start)
                    val s = c.dataStart.toInt()
                    when (c.id) {
                        MatroskaIds.PIXEL_WIDTH -> v.width = Ebml.unsigned(b, s, end)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                        MatroskaIds.PIXEL_HEIGHT -> v.height = Ebml.unsigned(b, s, end)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                        MatroskaIds.DISPLAY_WIDTH -> v.displayWidth = Ebml.unsigned(b, s, end)
                        MatroskaIds.DISPLAY_HEIGHT -> v.displayHeight = Ebml.unsigned(b, s, end)
                        MatroskaIds.DISPLAY_UNIT -> v.displayUnit = Ebml.unsigned(b, s, end) ?: 0
                        MatroskaIds.COLOUR -> v.colour = colour(b, s, end, limits) { v.bitsPerChannel = it }
                    }
                }
                return v
            }

            private fun colour(b: ByteArray, from: Int, to: Int, limits: MediaLimits, bits: (Long) -> Unit): ColourInfo {
                var primaries: Int? = null
                var transfer: Int? = null
                var matrix: Int? = null
                var range: Long? = null
                var mastering = false
                var maxCll: Int? = null
                var maxFall: Int? = null
                Ebml.forEachChild(b, from, to) { c, end ->
                    limits.checkNesting(6, c.start)
                    val s = c.dataStart.toInt()
                    val value = { Ebml.unsigned(b, s, end)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() }
                    when (c.id) {
                        MatroskaIds.PRIMARIES -> primaries = value()
                        MatroskaIds.TRANSFER_CHARACTERISTICS -> transfer = value()
                        MatroskaIds.MATRIX_COEFFICIENTS -> matrix = value()
                        MatroskaIds.RANGE -> range = Ebml.unsigned(b, s, end)
                        MatroskaIds.BITS_PER_CHANNEL -> Ebml.unsigned(b, s, end)?.let(bits)
                        MatroskaIds.MAX_CLL -> maxCll = value()
                        MatroskaIds.MAX_FALL -> maxFall = value()
                        MatroskaIds.MASTERING_METADATA -> mastering = true
                    }
                }
                // RFC 9559 Colour: 2 (unspecified) is the schema's default; keep it as "not stated".
                return ColourInfo(
                    primaries = primaries?.takeIf { it != 2 },
                    transfer = transfer?.takeIf { it != 2 },
                    matrix = matrix?.takeIf { it != 2 },
                    fullRange = when (range) { 1L -> false; 2L -> true; else -> null },
                    masteringDisplay = mastering,
                    maxCll = maxCll,
                    maxFall = maxFall,
                )
            }
        }
    }

    /** RFC 9559 Audio. */
    private class AudioFields(var rate: Int? = null, var channels: Int? = null, var bitDepth: Int? = null) {
        companion object {
            fun parse(b: ByteArray, from: Int, to: Int, limits: MediaLimits): AudioFields {
                val a = AudioFields()
                var output: Double? = null
                var sampling: Double? = null
                Ebml.forEachChild(b, from, to) { c, end ->
                    limits.checkNesting(5, c.start)
                    val s = c.dataStart.toInt()
                    when (c.id) {
                        MatroskaIds.SAMPLING_FREQUENCY -> sampling = Ebml.float(b, s, end)
                        MatroskaIds.OUTPUT_SAMPLING_FREQUENCY -> output = Ebml.float(b, s, end)
                        MatroskaIds.CHANNELS -> a.channels = Ebml.unsigned(b, s, end)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                        MatroskaIds.BIT_DEPTH -> a.bitDepth = Ebml.unsigned(b, s, end)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                    }
                }
                // OutputSamplingFrequency is the real rate for SBR (HE-AAC) streams.
                a.rate = (output ?: sampling)?.takeIf { it > 0 && it.isFinite() }?.roundToLong()?.toInt()
                return a
            }
        }
    }

    /** A statistics DURATION tag, "HH:MM:SS.nnnnnnnnn", in microseconds. */
    internal fun parseDuration(text: String): Long? {
        val parts = text.trim().split(':')
        if (parts.size != 3) return null
        val hours = parts[0].toLongOrNull() ?: return null
        val minutes = parts[1].toLongOrNull() ?: return null
        val seconds = parts[2].toBigDecimalOrNull() ?: return null
        if (hours < 0 || minutes !in 0..59 || seconds.signum() < 0) return null
        val micros = seconds.movePointRight(6).toLong()
        return (hours * 3600 + minutes * 60) * 1_000_000 + micros
    }
}
