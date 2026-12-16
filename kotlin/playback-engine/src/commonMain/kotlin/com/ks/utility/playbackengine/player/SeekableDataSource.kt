package com.ks.utility.playbackengine.player

/**
 * A seekable, read-only byte source (such as an in-memory decrypting channel over a chunk-encrypted
 * offline download) that feeds media directly to the player without writing plaintext to disk.
 * Implementations should allow concurrent [close] and sequential/random-access [readAt].
 */
interface SeekableDataSource : AutoCloseable {
    /** Total decrypted length in bytes, or `-1L` when unknown. */
    val length: Long

    /**
     * Reads up to [readLength] decrypted bytes starting at byte [position] into [buffer] at
     * [offset]. Returns the positive byte count read, or `-1` when [position] is at/past EOF.
     */
    fun readAt(position: Long, buffer: ByteArray, offset: Int, readLength: Int): Int

    override fun close()
}

/** Opens fresh [SeekableDataSource] instances on demand (for example when a player seeks or restarts). */
fun interface SeekableDataSourceFactory {
    fun open(): SeekableDataSource
}

/**
 * Descriptor for encrypted or in-memory seekable media played through [PlayerEngine] with zero
 * plaintext written to disk.
 */
class EncryptedMediaSource(
    val uri: String,
    val title: String,
    val mimeType: String? = null,
    val factory: SeekableDataSourceFactory,
) {
    init {
        require(uri.isNotBlank()) { "EncryptedMediaSource uri must not be blank" }
    }

    /** Converts this descriptor to a [MediaRef] with the same [uri] and [title]. */
    fun toMediaRef(): MediaRef = MediaRef(uri = uri, title = title)

    /** Never exposes factory details or credentials in logs. */
    override fun toString(): String = "EncryptedMediaSource(uri=$uri, title=$title, mimeType=$mimeType)"
}
