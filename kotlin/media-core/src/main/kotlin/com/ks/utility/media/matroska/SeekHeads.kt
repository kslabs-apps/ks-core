// spec: RFC 9559 §5.1.1 (SeekHead, Seek, SeekID, SeekPosition: positions relative to the Segment's
// data), §5.1 (top-level Segment children, Tracks §5.1.4, Cluster §5.1.3, Cues §5.1.5);
// RFC 8794 §4-§6 (element headers, unknown size).
// Moved from playback-engine (commonMain matroska/SeekHeads.kt, KU-042) without change in behaviour.
package com.ks.utility.media.matroska

import com.ks.utility.media.ebml.Ebml
import com.ks.utility.media.ebml.EbmlElement

/** Where a Matroska file's Tracks stand relative to its first Cluster (KU-042, SF-075). */
enum class TracksLayout {
    /** Tracks come before the first Cluster, as players expect. */
    BeforeClusters,

    /** The first Cluster comes with no Tracks before it: the Tracks stand later (a second SeekHead names them), or are missing. */
    AfterClusters,

    /** Not a Matroska file, or the bytes looked at do not reach a Cluster: nothing is claimed. */
    Unknown,
}

/**
 * Reads a Matroska file's first bytes, as a player's extractor peeks them: the SeekHeads before the
 * first Cluster, a chained SeekHead read on its own, and where the Tracks stand. Works on byte
 * arrays so a Media3 extractor can use it on what it peeked (specs/playback-contract.md);
 * mkvmerge-style muxers write chained SeekHeads, and Media3 reads the first SeekHead only.
 */
object SeekHeads {
    const val EBML = Ebml.EBML
    const val SEGMENT = MatroskaIds.SEGMENT
    const val SEEK_HEAD = MatroskaIds.SEEK_HEAD
    const val SEEK = MatroskaIds.SEEK
    const val SEEK_ID = MatroskaIds.SEEK_ID
    const val SEEK_POSITION = MatroskaIds.SEEK_POSITION
    const val CUES = MatroskaIds.CUES
    const val TRACKS = MatroskaIds.TRACKS
    private const val CLUSTER = MatroskaIds.CLUSTER

    /** How much of the file's start is looked at; the first SeekHead stands right at its front. */
    const val HEAD_BYTES = 64 * 1024

    /** The most of a chained SeekHead that is read (real ones are a few hundred bytes). */
    const val SEEK_HEAD_BYTES = 16 * 1024

    /** The most chained SeekHeads that are followed. */
    const val MAX_HOPS = 4

    /** One SeekHead's entries: positions are counted from the start of the segment's data. */
    class Entries(
        /** The Cues' position, if this SeekHead names them. */
        val cues: Long?,
        /** The positions of further SeekHeads it names. */
        val seekHeads: List<Long>,
    ) {
        override fun equals(other: Any?) = other is Entries && cues == other.cues && seekHeads == other.seekHeads
        override fun hashCode() = 31 * (cues?.hashCode() ?: 0) + seekHeads.hashCode()
        override fun toString() = "Entries(cues=$cues, seekHeads=$seekHeads)"
    }

    /** The file's start: where the segment's data begins, and what its first SeekHeads list. */
    class Head(
        /** The file position of the Segment's data, which SeekHead positions count from. */
        val segmentStart: Long,
        /** The entries of every SeekHead before the first Cluster, together. */
        val entries: Entries,
    ) {
        override fun equals(other: Any?) = other is Head && segmentStart == other.segmentStart && entries == other.entries
        override fun hashCode() = 31 * segmentStart.hashCode() + entries.hashCode()
        override fun toString() = "Head(segmentStart=$segmentStart, entries=$entries)"
    }

    /** Null unless [bytes], the start of a file, hold a segment with a SeekHead before its first cluster. */
    @JvmStatic
    @JvmOverloads
    fun head(bytes: ByteArray, length: Int = bytes.size): Head? {
        val segment = segment(bytes, length) ?: return null
        var at = segment.dataStart.toInt()
        var cues: Long? = null
        val seekHeads = mutableListOf<Long>()
        var found = false
        while (true) {
            val child = Ebml.header(bytes, at, length) ?: break
            if (child.id == CLUSTER) break
            val end = end(child, length) ?: break
            if (child.id == SEEK_HEAD) {
                val entries = entries(bytes, child.dataStart.toInt(), end)
                found = true
                cues = cues ?: entries.cues
                seekHeads += entries.seekHeads
            }
            at = end
        }
        return if (found) Head(segment.dataStart, Entries(cues, seekHeads)) else null
    }

    /**
     * Where the Tracks stand in the file whose first [length] bytes are [bytes]. Media3's Matroska
     * extractor reads Clusters as they come and drops the samples of tracks it has not heard of,
     * so a file whose Tracks stand after its Clusters (old Lavf 58.29 muxes) never gets a decoder
     * and never errors. Only the top-level elements up to the first Cluster are walked.
     * [MatroskaLayout.tracksLayout] does the same over a whole file.
     */
    @JvmStatic
    @JvmOverloads
    fun tracksLayout(bytes: ByteArray, length: Int = bytes.size): TracksLayout {
        val segment = segment(bytes, length) ?: return TracksLayout.Unknown
        var at = segment.dataStart.toInt()
        while (true) {
            val child = Ebml.header(bytes, at, length) ?: return TracksLayout.Unknown
            if (child.id == TRACKS) return TracksLayout.BeforeClusters
            if (child.id == CLUSTER) return TracksLayout.AfterClusters
            at = end(child, length) ?: return TracksLayout.Unknown
        }
    }

    /** The entries of the SeekHead at the start of [bytes]; null when something else stands there. */
    @JvmStatic
    @JvmOverloads
    fun seekHead(bytes: ByteArray, length: Int = bytes.size): Entries? {
        val element = Ebml.header(bytes, 0, length)?.takeIf { it.id == SEEK_HEAD } ?: return null
        return entries(bytes, element.dataStart.toInt(), end(element, length) ?: return null)
    }

    /** The entries of the SeekHead whose data is `bytes[from until to]`. */
    internal fun entries(bytes: ByteArray, from: Int, to: Int): Entries {
        var cues: Long? = null
        val seekHeads = mutableListOf<Long>()
        seeks(bytes, from, to) { id, at ->
            if (id == CUES && cues == null) cues = at
            if (id == SEEK_HEAD) seekHeads += at
        }
        return Entries(cues, seekHeads)
    }

    /** Each Seek of the SeekHead data `bytes[from until to]`: the element ID it names and its position. */
    internal inline fun seeks(bytes: ByteArray, from: Int, to: Int, action: (Long, Long) -> Unit) {
        Ebml.forEachChild(bytes, from, to) { seek, end ->
            if (seek.id != SEEK || !seek.sizeKnown) return@forEachChild
            var id: Long? = null
            var position: Long? = null
            Ebml.forEachChild(bytes, seek.dataStart.toInt(), end) { field, fieldEnd ->
                val start = field.dataStart.toInt()
                if (field.sizeKnown && fieldEnd > start) {
                    if (field.id == SEEK_ID) id = Ebml.unsigned(bytes, start, fieldEnd)
                    if (field.id == SEEK_POSITION) position = Ebml.unsigned(bytes, start, fieldEnd)
                }
            }
            val at = position?.takeIf { it >= 0 } ?: return@forEachChild
            action(id ?: return@forEachChild, at)
        }
    }

    /** The Segment after the EBML header at the start of [bytes]. */
    private fun segment(bytes: ByteArray, length: Int): EbmlElement? {
        val ebml = Ebml.header(bytes, 0, length)?.takeIf { it.id == EBML } ?: return null
        return Ebml.header(bytes, end(ebml, length) ?: return null, length)?.takeIf { it.id == SEGMENT }
    }

    /** The end of [element]'s content, when its size is known and all of it is within [limit]. */
    private fun end(element: EbmlElement, limit: Int): Int? =
        element.end?.takeIf { it <= limit }?.toInt()
}

/**
 * The walk from a file's first SeekHead to its Cues: [next] is the position in the file to read a
 * SeekHead from, until it is null; [cues] is then the Cues' position in the segment, if found.
 * Nothing is walked when the first SeekHead names the Cues itself (Media3 handles that), and no
 * position outside [fileLength] is ever asked for.
 */
class CuesSearch(head: SeekHeads.Head?, private val fileLength: Long) {
    private val segmentStart = head?.segmentStart ?: 0
    private val pending = ArrayDeque<Long>()
    private val seen = mutableSetOf<Long>()
    private var hops = 0

    /** The Cues' position in the segment, once found. */
    var cues: Long? = null
        private set

    /** The file position to read the next SeekHead from, or null when the walk is over. */
    var next: Long? = null
        private set

    init {
        if (head != null && head.entries.cues == null) {
            pending += head.entries.seekHeads
            advance()
        }
    }

    /** The bytes read at [next]. */
    @JvmOverloads
    fun read(bytes: ByteArray, length: Int = bytes.size) {
        val entries = SeekHeads.seekHead(bytes, length)
        val found = entries?.cues?.takeIf { inFile(it) }
        if (found != null) {
            cues = found
            next = null
            return
        }
        if (entries != null) pending += entries.seekHeads
        advance()
    }

    private fun inFile(inSegment: Long) = inSegment < fileLength - segmentStart

    private fun advance() {
        next = null
        while (hops < SeekHeads.MAX_HOPS) {
            val candidate = pending.removeFirstOrNull() ?: return
            if (inFile(candidate) && seen.add(candidate)) {
                hops++
                next = segmentStart + candidate
                return
            }
        }
    }
}
