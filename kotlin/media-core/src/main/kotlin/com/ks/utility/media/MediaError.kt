// spec: none (error model and limits shared by every parser; specs/plan-media-engine.md, section 6).
package com.ks.utility.media

/**
 * The bounds every parser keeps, because media files are untrusted input: no parser reads more
 * than these into memory or visits more structures, whatever a file claims.
 * The defaults suit real films and songs with a wide margin.
 */
class MediaLimits @JvmOverloads constructor(
    /** The largest single structure read into memory (a Matroska Tracks element, an MP4 `moov` box). */
    val maxElementBytes: Int = 64 * 1024 * 1024,
    /** The most tracks one file may declare. */
    val maxTracks: Int = 512,
    /** The most elements or boxes visited in one probe, scanning included. */
    val maxElements: Int = 2_000_000,
    /** The most SeekHeads followed in a Matroska file (chained SeekHeads). */
    val maxSeekHeads: Int = 8,
    /** The deepest nesting of boxes or elements a parser descends into (real files stay under 12). */
    val maxNestingDepth: Int = 64,
    /** The most samples one track's tables may declare (about 90 hours at 60 frames a second). */
    val maxSampleCount: Long = 20_000_000,
    /** The most bytes of structures read into memory in one probe, all structures together. */
    val maxTotalAllocationBytes: Long = 256L * 1024 * 1024,
) {
    init {
        require(
            maxElementBytes > 0 && maxTracks > 0 && maxElements > 0 && maxSeekHeads > 0 &&
                maxNestingDepth > 0 && maxSampleCount > 0 && maxTotalAllocationBytes > 0,
        ) {
            "limits must be positive"
        }
    }

    companion object {
        /** The default limits. */
        @JvmField
        val DEFAULT = MediaLimits()
    }
}

/** Why a file could not be read, and where. Parsers return this; they never throw past their API. */
class MediaError internal constructor(
    /** The kind of failure. */
    val reason: Reason,
    /** A short English description for logs (not for users: apps word their own messages). */
    val message: String,
    /** The container the file was recognised as, or [ContainerFormat.UNKNOWN]. */
    val container: ContainerFormat = ContainerFormat.UNKNOWN,
    /** The byte position the failure was found at, or -1. */
    val position: Long = -1,
) {
    /** The kinds of failure. */
    enum class Reason {
        /** The bytes match no container media-core knows. */
        UNKNOWN_FORMAT,

        /** The container is recognised but media-core does not read it (yet): see [MediaError.container]. */
        UNSUPPORTED_CONTAINER,

        /** The file breaks its container's rules. */
        MALFORMED,

        /** The file ends before a structure it needs. */
        TRUNCATED,

        /** The file exceeds a [MediaLimits] bound. */
        LIMIT_EXCEEDED,

        /** The [ByteSource] failed to read. */
        IO,
    }

    override fun toString() = "MediaError($reason, $container at $position: $message)"
}

/** The answer of [MediaProbe.probe]: the file's description, or why there is none. */
sealed class ProbeResult {
    /** The file was read: [info] describes it. */
    class Success internal constructor(val info: MediaInfo) : ProbeResult() {
        override fun toString() = "Success($info)"
    }

    /** The file was not read: [error] says why. */
    class Failure internal constructor(val error: MediaError) : ProbeResult() {
        override fun toString() = "Failure($error)"
    }

    /** The description, or null on failure. */
    fun infoOrNull(): MediaInfo? = (this as? Success)?.info
}

/** Thrown inside media-core when parsing stops; turned into a [MediaError] at the API boundary. */
internal class MediaParseException(val error: MediaError) : Exception(error.message)

internal fun fail(reason: MediaError.Reason, message: String, position: Long = -1): Nothing =
    throw MediaParseException(MediaError(reason, message, ContainerFormat.UNKNOWN, position))
