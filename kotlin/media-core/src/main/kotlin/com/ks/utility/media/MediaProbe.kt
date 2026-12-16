// spec: container signatures: RFC 8794 §11.2.1 (EBML header ID 0x1A45DFA3); ISO/IEC 14496-12 §4.2
// and §4.3 (box header, ftyp) with the QuickTime File Format's top-level atom types; ITU-T H.222.0
// §2.4.3.2 (transport packet sync byte 0x47, 188-octet packets); RFC 3533 §6 ("OggS");
// RFC 9639 §6 ("fLaC"); the RIFF WAVE and AVI forms (Microsoft RIFF documentation); ASF header
// object GUID (Microsoft ASF specification, free); FLV header (Adobe Flash Video File Format
// Specification v10.1, Annex E.2); ID3v2 header ("ID3", id3.org ID3v2.4.0 structure §3.1);
// ADTS and MPEG audio frame sync words (ITU-T/ISO public descriptions summarised in the
// WebM/Matroska and HLS RFC 8216 references to these formats).
package com.ks.utility.media

import com.ks.utility.media.MediaError.Reason
import com.ks.utility.media.internal.SourceReader
import com.ks.utility.media.internal.fourccAt
import com.ks.utility.media.isobmff.Mp4Probe
import com.ks.utility.media.matroska.MatroskaProbe
import java.io.File
import java.io.IOException

/**
 * Describes a media file from its headers: container, tracks, codecs, languages, durations,
 * sizes and HDR flags, without decoding anything. Reads MP4/MOV/M4A and Matroska/WebM; other
 * containers are recognised by [detect] and refused with [MediaError.Reason.UNSUPPORTED_CONTAINER].
 *
 * Blocking: call it off the main thread. Never throws for a bad file: every failure, including a
 * failing [ByteSource], comes back as [ProbeResult.Failure].
 */
object MediaProbe {
    /** Recognises the container from the first bytes of [source], or [ContainerFormat.UNKNOWN]. */
    @JvmStatic
    fun detect(source: ByteSource): ContainerFormat = try {
        detect(SourceReader(source, MediaLimits.DEFAULT).peek(0, 512))
    } catch (e: MediaParseException) {
        ContainerFormat.UNKNOWN
    } catch (e: RuntimeException) {
        ContainerFormat.UNKNOWN
    }

    /** Describes the file in [source], within [limits]. */
    @JvmStatic
    @JvmOverloads
    fun probe(source: ByteSource, limits: MediaLimits = MediaLimits.DEFAULT): ProbeResult {
        var container = ContainerFormat.UNKNOWN
        return try {
            val reader = SourceReader(source, limits)
            container = detect(reader.peek(0, 512))
            val info = when (container) {
                ContainerFormat.MATROSKA, ContainerFormat.WEBM -> MatroskaProbe.probe(reader)
                ContainerFormat.MP4, ContainerFormat.MOV, ContainerFormat.M4A -> Mp4Probe.probe(reader)
                ContainerFormat.UNKNOWN -> return failure(Reason.UNKNOWN_FORMAT, "not a recognised media container", container)
                else -> return failure(Reason.UNSUPPORTED_CONTAINER, "${container.name} is recognised but not read", container)
            }
            ProbeResult.Success(info)
        } catch (e: MediaParseException) {
            ProbeResult.Failure(MediaError(e.error.reason, e.error.message, container, e.error.position))
        } catch (e: StackOverflowError) {
            // A structure deeper than any limit foresaw: reported as over a limit, never a crash.
            failure(Reason.LIMIT_EXCEEDED, "structures nested too deeply", container)
        } catch (e: OutOfMemoryError) {
            // The probe's own allocations are bounded by MediaLimits; this is the last guard at its boundary.
            failure(Reason.LIMIT_EXCEEDED, "not enough memory for this file's structures", container)
        } catch (e: RuntimeException) {
            // A parser bug must not reach the caller as a crash; it is reported as a damaged file.
            failure(Reason.MALFORMED, "unreadable structure (${e.javaClass.simpleName})", container)
        }
    }

    /** Describes the local file [file], within [limits]. */
    @JvmStatic
    @JvmOverloads
    fun probe(file: File, limits: MediaLimits = MediaLimits.DEFAULT): ProbeResult = try {
        ByteSource.open(file).use { probe(it, limits) }
    } catch (e: IOException) {
        failure(Reason.IO, "cannot open: ${e.message}", ContainerFormat.UNKNOWN)
    }

    private fun failure(reason: Reason, message: String, container: ContainerFormat) =
        ProbeResult.Failure(MediaError(reason, message, container))

    /** The container whose signature starts [b]. */
    internal fun detect(b: ByteArray): ContainerFormat {
        fun at(i: Int, vararg values: Int) = b.size >= i + values.size && values.indices.all { (b[i + it].toInt() and 0xFF) == values[it] }
        fun text(i: Int, s: String) = b.size >= i + s.length && s.indices.all { b[i + it].toInt() and 0xFF == s[it].code }
        return when {
            at(0, 0x1A, 0x45, 0xDF, 0xA3) -> matroskaDocType(b)
            b.size >= 8 && fourccAt(b, 4) in TOP_LEVEL_BOXES -> isoFamily(b)
            text(0, "OggS") -> ContainerFormat.OGG
            text(0, "fLaC") -> ContainerFormat.FLAC
            text(0, "RIFF") && text(8, "WAVE") -> ContainerFormat.WAV
            text(0, "RIFF") && text(8, "AVI ") -> ContainerFormat.AVI
            at(0, 0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11, 0xA6, 0xD9, 0x00, 0xAA, 0x00, 0x62, 0xCE, 0x6C) -> ContainerFormat.ASF
            text(0, "FLV") && at(3, 0x01) -> ContainerFormat.FLV
            at(0, 0x47) && at(188, 0x47) && (b.size < 377 || at(376, 0x47)) -> ContainerFormat.MPEG_TS
            at(4, 0x47) && at(196, 0x47) -> ContainerFormat.M2TS
            text(0, "ID3") -> ContainerFormat.MP3
            b.size >= 2 && b[0].toInt() and 0xFF == 0xFF && b[1].toInt() and 0xF6 == 0xF0 -> ContainerFormat.ADTS
            b.size >= 2 && b[0].toInt() and 0xFF == 0xFF && b[1].toInt() and 0xE0 == 0xE0 && b[1].toInt() and 0x06 != 0 -> ContainerFormat.MP3
            else -> ContainerFormat.UNKNOWN
        }
    }

    /** MP4, MOV or M4A from the `ftyp` major brand (QuickTime files may have no `ftyp`). */
    private fun isoFamily(b: ByteArray): ContainerFormat {
        if (fourccAt(b, 4) != "ftyp" || b.size < 12) return ContainerFormat.MOV
        return when (fourccAt(b, 8)) {
            "qt  " -> ContainerFormat.MOV
            "M4A ", "M4B ", "M4P " -> ContainerFormat.M4A
            else -> ContainerFormat.MP4
        }
    }

    /** WebM or Matroska from the DocType in the EBML header (both share the signature). */
    private fun matroskaDocType(b: ByteArray): ContainerFormat {
        // RFC 8794 §11.2.6: DocType 0x4282; the header is small, so it is within the first bytes.
        for (i in 4 until b.size - 3) {
            if (b[i].toInt() and 0xFF == 0x42 && b[i + 1].toInt() and 0xFF == 0x82) {
                val sizeByte = b[i + 2].toInt() and 0xFF
                if (sizeByte and 0x80 == 0) continue
                val length = sizeByte and 0x7F
                if (i + 3 + length > b.size) break
                return if (String(b, i + 3, length, Charsets.US_ASCII).trimEnd('\u0000') == "webm") ContainerFormat.WEBM else ContainerFormat.MATROSKA
            }
        }
        return ContainerFormat.MATROSKA
    }

    /** Top-level box types that start ISO BMFF and QuickTime files. */
    private val TOP_LEVEL_BOXES = setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "pnot", "styp", "sidx")
}
