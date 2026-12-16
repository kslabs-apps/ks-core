package com.ks.utility.playbackengine.player

import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * Adapts a JVM [SeekableByteChannel] (such as a `ChunkedAesGcm` in-memory decrypting channel)
 * into a [SeekableDataSource] for Android Media3 and Desktop libVLC playback.
 */
class ChannelSeekableDataSource(
    private val channel: SeekableByteChannel,
) : SeekableDataSource {
    override val length: Long
        @Synchronized get() = if (channel.isOpen) channel.size() else -1L

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, readLength: Int): Int {
        require(position >= 0L) { "Negative read position: $position" }
        require(offset >= 0 && readLength >= 0 && offset + readLength <= buffer.size) {
            "Invalid buffer bounds: offset=$offset readLength=$readLength bufferSize=${buffer.size}"
        }
        if (readLength == 0) return 0
        val size = channel.size()
        if (position >= size) return -1
        channel.position(position)
        val bb = ByteBuffer.wrap(buffer, offset, readLength)
        return channel.read(bb)
    }

    @Synchronized
    override fun close() {
        channel.close()
    }
}

/** Wraps this [SeekableByteChannel] as a [SeekableDataSource]. */
fun SeekableByteChannel.asSeekableDataSource(): SeekableDataSource = ChannelSeekableDataSource(this)

/** Creates a [SeekableDataSourceFactory] backed by [openChannel]. */
fun channelDataSourceFactory(openChannel: () -> SeekableByteChannel): SeekableDataSourceFactory =
    SeekableDataSourceFactory { ChannelSeekableDataSource(openChannel()) }
