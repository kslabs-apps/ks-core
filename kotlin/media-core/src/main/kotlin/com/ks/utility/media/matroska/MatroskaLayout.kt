// spec: RFC 9559 §5.1 (Segment children: Tracks §5.1.4 before or after Cluster §5.1.3);
// RFC 8794 §4-§6 (element headers). Replaces StreamFlix's MatroskaLayout (SF-075) for servers.
package com.ks.utility.media.matroska

import com.ks.utility.media.ByteSource
import com.ks.utility.media.MediaLimits
import com.ks.utility.media.MediaParseException
import com.ks.utility.media.ebml.Ebml
import com.ks.utility.media.internal.SourceReader
import java.io.File

/**
 * Where a whole Matroska file's Tracks stand (SF-075, KU-042): a server sends a file whose Tracks
 * follow its Clusters through a remux, because Media3 cannot play it. Reads only element headers
 * from the start up to the Tracks or the first Cluster, wherever they are, so it is cheap.
 */
object MatroskaLayout {
    /** The layout of the Matroska file in [source]; [TracksLayout.Unknown] for anything else or a damaged start. */
    @JvmStatic
    @JvmOverloads
    fun tracksLayout(source: ByteSource, limits: MediaLimits = MediaLimits.DEFAULT): TracksLayout = try {
        walk(SourceReader(source, limits))
    } catch (e: MediaParseException) {
        TracksLayout.Unknown
    } catch (e: RuntimeException) {
        TracksLayout.Unknown
    }

    /** The layout of the Matroska file [file]; [TracksLayout.Unknown] when it cannot be read. */
    @JvmStatic
    fun tracksLayout(file: File): TracksLayout = try {
        ByteSource.open(file).use { tracksLayout(it) }
    } catch (e: java.io.IOException) {
        TracksLayout.Unknown
    }

    private fun walk(reader: SourceReader): TracksLayout {
        val ebml = Ebml.header(reader, 0)?.takeIf { it.id == Ebml.EBML } ?: return TracksLayout.Unknown
        val segment = Ebml.header(reader, ebml.end ?: return TracksLayout.Unknown)
            ?.takeIf { it.id == MatroskaIds.SEGMENT } ?: return TracksLayout.Unknown
        var at = segment.dataStart
        val end = segment.end ?: Long.MAX_VALUE
        while (at < end) {
            val child = Ebml.header(reader, at) ?: return TracksLayout.Unknown
            if (child.id == MatroskaIds.TRACKS) return TracksLayout.BeforeClusters
            if (child.id == MatroskaIds.CLUSTER) return TracksLayout.AfterClusters
            at = child.end ?: return TracksLayout.Unknown
        }
        return TracksLayout.Unknown
    }
}
