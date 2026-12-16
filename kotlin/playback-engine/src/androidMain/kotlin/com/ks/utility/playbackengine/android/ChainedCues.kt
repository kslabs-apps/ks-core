package com.ks.utility.playbackengine.android

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import com.ks.utility.media.matroska.CuesSearch
import com.ks.utility.media.matroska.SeekHeads
import com.ks.utility.media.matroska.TracksLayout

/**
 * Media3's extractors, with Matroska files that name their Cues only in a chained SeekHead made
 * seekable (Media3 1.11.1 and 1.12.0-rc01 report them unseekable). To be removed when Media3
 * follows chained SeekHeads itself.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SeekableExtractorsFactory : ExtractorsFactory {
    private val media3 = DefaultExtractorsFactory()

    // What Media3 builds its Matroska extractor from, kept so that ours is built the same way.
    private var subtitleParsers: SubtitleParser.Factory = DefaultSubtitleParserFactory()
    private var transcodeSubtitles = true
    private var parseHagcMetadata = true

    @Deprecated("Media3's own deprecated switch, passed on")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
        transcodeSubtitles = textTrackTranscodingEnabled
        media3.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        return this
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        subtitleParsers = subtitleParserFactory
        media3.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory {
        media3.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
        return this
    }

    override fun setParseHagcMetadata(parseHagcMetadata: Boolean): ExtractorsFactory {
        this.parseHagcMetadata = parseHagcMetadata
        media3.setParseHagcMetadata(parseHagcMetadata)
        return this
    }

    override fun createExtractors(): Array<Extractor> = replaced(media3.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        replaced(media3.createExtractors(uri, responseHeaders))

    private fun replaced(extractors: Array<Extractor>): Array<Extractor> = Array(extractors.size) { i ->
        val extractor = extractors[i]
        if (extractor.javaClass == MatroskaExtractor::class.java) {
            val flags = (if (transcodeSubtitles) 0 else MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA) or
                (if (parseHagcMetadata) 0 else MatroskaExtractor.FLAG_DISABLE_HAGC_METADATA)
            ChainedCuesExtractor(CuesMatroskaExtractor(subtitleParsers, flags))
        } else {
            extractor
        }
    }
}

/**
 * Before Media3 reads a Matroska file, looks for Cues behind a chained SeekHead: it reads the
 * file's start, reads the SeekHeads it points to, and goes back to the start. A file whose first
 * SeekHead names its Cues, or of unknown length, is read exactly as before.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private class ChainedCuesExtractor(private val matroska: CuesMatroskaExtractor) : Extractor {
    private var search: CuesSearch? = null
    private var done = false

    override fun sniff(input: ExtractorInput): Boolean = matroska.sniff(input)

    override fun getSniffFailureDetails(): List<SniffFailure> = matroska.sniffFailureDetails

    override fun init(output: ExtractorOutput) = matroska.init(output)

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (done) return matroska.read(input, seekPosition)
        val current = search
        if (current == null) {
            if (input.position != 0L) return seek(seekPosition, 0)
            val length = input.length
            // One look at the file's start: where its Tracks stand, and what its SeekHeads list.
            val (layout, head) = peek(input, SeekHeads.HEAD_BYTES) { bytes, read ->
                SeekHeads.tracksLayout(bytes, read) to
                    if (length == C.LENGTH_UNSET.toLong()) null else SeekHeads.head(bytes, read)
            }
            // Media3 would read every Cluster, drop its samples and never make a decoder (KU-042).
            if (layout == TracksLayout.AfterClusters) throw UnsupportedLayoutException()
            val started = CuesSearch(head, length)
            search = started
            val next = started.next
            if (next != null) return seek(seekPosition, next)
            done = true
            return matroska.read(input, seekPosition)
        }
        val wanted = current.next
        if (wanted != null) {
            if (input.position != wanted) return seek(seekPosition, wanted)
            peek(input, SeekHeads.SEEK_HEAD_BYTES) { bytes, read -> current.read(bytes, read) }
            current.next?.let { return seek(seekPosition, it) }
        }
        matroska.cues = current.cues
        done = true
        return seek(seekPosition, 0)
    }

    private fun seek(holder: PositionHolder, position: Long): Int {
        holder.position = position
        return Extractor.RESULT_SEEK
    }

    /** Up to [most] bytes from here, left unread. */
    private fun <T> peek(input: ExtractorInput, most: Int, use: (ByteArray, Int) -> T): T {
        val bytes = ByteArray(most)
        var read = 0
        input.resetPeekPosition()
        while (read < most) {
            val count = input.peek(bytes, read, most - read)
            if (count == C.RESULT_END_OF_INPUT) break
            read += count
        }
        input.resetPeekPosition()
        return use(bytes, read)
    }

    override fun seek(position: Long, timeUs: Long) = matroska.seek(position, timeUs)

    override fun release() = matroska.release()
}

/** Media3's Matroska extractor, told where the Cues are as if the first SeekHead had said so. */
@androidx.annotation.OptIn(UnstableApi::class)
private class CuesMatroskaExtractor(subtitleParsers: SubtitleParser.Factory, flags: Int) :
    MatroskaExtractor(subtitleParsers, flags) {
    /** The Cues' position in the segment, from a chained SeekHead. */
    var cues: Long? = null

    override fun endMasterElement(id: Int) {
        super.endMasterElement(id)
        if (id != SeekHeads.SEEK_HEAD.toInt()) return
        val position = cues ?: return
        cues = null
        // The entry Media3 would have read: <Seek><SeekID>Cues</SeekID><SeekPosition>…
        super.startMasterElement(SeekHeads.SEEK.toInt(), 0, 0)
        super.binaryElement(SeekHeads.SEEK_ID.toInt(), CUES_ID.size, inputOf(CUES_ID))
        super.integerElement(SeekHeads.SEEK_POSITION.toInt(), position)
        super.endMasterElement(SeekHeads.SEEK.toInt())
    }

    private fun inputOf(bytes: ByteArray): ExtractorInput {
        var at = 0
        val reader = DataReader { target, offset, length ->
            if (at == bytes.size) {
                C.RESULT_END_OF_INPUT
            } else {
                val count = minOf(length, bytes.size - at)
                bytes.copyInto(target, offset, at, at + count)
                at += count
                count
            }
        }
        return DefaultExtractorInput(reader, 0, bytes.size.toLong())
    }

    private companion object {
        val CUES_ID = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)
    }
}
