package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.player.SeekableDataSource
import com.ks.utility.playbackengine.player.SeekableDataSourceFactory
import com.sun.jna.Pointer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Holds JNA callback trampolines and active [SeekableDataSource] handles for
 * `libvlc_media_new_callbacks`, allowing libVLC to stream and seek chunk-encrypted media directly
 * from memory with zero plaintext ever written to disk.
 *
 * Strong references to [openCb], [readCb], [seekCb], and [closeCb] are retained by this session
 * until libVLC finishes stopping and releasing the media.
 */
internal class CallbackMediaSession(
    private val factory: SeekableDataSourceFactory,
) {
    private class StreamState(
        val source: SeekableDataSource,
        val length: Long,
    ) {
        var position: Long = 0L
        var scratch: ByteArray = ByteArray(INITIAL_SCRATCH_BYTES)

        fun ensureScratch(size: Int): ByteArray {
            if (scratch.size < size) {
                scratch.fill(0)
                scratch = ByteArray(size)
            }
            return scratch
        }

        fun close() {
            scratch.fill(0)
            runCatching { source.close() }
        }
    }

    private val nextToken = AtomicLong(1L)
    private val streams = ConcurrentHashMap<Long, StreamState>()

    @Volatile
    var failed: Boolean = false
        private set

    val openCb = LibVlc.MediaOpenCallback { _, datap, sizep ->
        try {
            val source = factory.open()
            val length = source.length
            sizep.setLong(0, if (length >= 0L) length else -1L)
            val token = nextToken.getAndIncrement()
            streams[token] = StreamState(source, length)
            datap.setPointer(0, Pointer.createConstant(token))
            0
        } catch (_: Throwable) {
            failed = true
            datap.setPointer(0, null)
            sizep.setLong(0, -1L)
            -1
        }
    }

    val readCb = LibVlc.MediaReadCallback { opaque, buf, len ->
        if (opaque == null || buf == null) {
            failed = true
            return@MediaReadCallback SSizeT(-1L)
        }
        val state = streams[Pointer.nativeValue(opaque)] ?: return@MediaReadCallback SSizeT(-1L)
        val requested = len.toLong()
        if (requested <= 0L) return@MediaReadCallback SSizeT(0L)
        val toRead = minOf(requested, MAX_READ_BYTES.toLong()).toInt()
        return@MediaReadCallback try {
            val scratch = state.ensureScratch(toRead)
            val n = state.source.readAt(state.position, scratch, 0, toRead)
            if (n < 0) {
                SSizeT(0L) // EOF
            } else {
                if (n > 0) {
                    buf.write(0, scratch, 0, n)
                    state.position += n
                }
                SSizeT(n.toLong())
            }
        } catch (_: Throwable) {
            failed = true
            SSizeT(-1L)
        }
    }

    val seekCb = LibVlc.MediaSeekCallback { opaque, offset ->
        if (opaque == null || offset < 0L) return@MediaSeekCallback -1
        val state = streams[Pointer.nativeValue(opaque)] ?: return@MediaSeekCallback -1
        if (state.length >= 0L && offset > state.length) return@MediaSeekCallback -1
        state.position = offset
        0
    }

    val closeCb = LibVlc.MediaCloseCallback { opaque ->
        if (opaque == null) return@MediaCloseCallback
        streams.remove(Pointer.nativeValue(opaque))?.close()
    }

    fun readColour(): VideoColour = runCatching {
        factory.open().use { src -> VideoColour.read(SeekableDataColourSource(src)) }
    }.getOrDefault(VideoColour.Unknown)

    fun closeAll() {
        val keys = streams.keys.toList()
        for (k in keys) {
            streams.remove(k)?.close()
        }
    }

    private class SeekableDataColourSource(
        private val source: SeekableDataSource,
    ) : ColourSource {
        private var pos = 0L

        override fun length(): Long = source.length.coerceAtLeast(0L)

        override val filePointer: Long get() = pos

        override fun seek(position: Long) {
            pos = position.coerceAtLeast(0L)
        }

        override fun read(into: ByteArray, at: Int, count: Int): Int {
            if (count <= 0) return 0
            val n = source.readAt(pos, into, at, count)
            if (n > 0) pos += n
            return n
        }
    }

    private companion object {
        const val INITIAL_SCRATCH_BYTES = 64 * 1024
        const val MAX_READ_BYTES = 256 * 1024
    }
}
