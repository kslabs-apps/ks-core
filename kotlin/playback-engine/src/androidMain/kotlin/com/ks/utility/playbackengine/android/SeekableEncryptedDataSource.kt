package com.ks.utility.playbackengine.android

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import com.ks.utility.playbackengine.player.EncryptedMediaSource
import com.ks.utility.playbackengine.player.SeekableDataSource
import com.ks.utility.playbackengine.player.SeekableDataSourceFactory
import java.io.IOException

/**
 * Media3 [DataSource] reading decrypted bytes directly from a [SeekableDataSource] in memory
 * with zero plaintext written to disk and full byte-range seek support.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SeekableEncryptedDataSource(
    private val factory: SeekableDataSourceFactory,
) : BaseDataSource(/* isNetwork = */ false) {
    private var source: SeekableDataSource? = null
    private var uri: Uri? = null
    private var position: Long = 0L
    private var remaining: Long = C.LENGTH_UNSET.toLong()
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val openedSource = try {
            factory.open()
        } catch (e: IOException) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        } catch (e: Exception) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }

        val totalLength = try {
            openedSource.length
        } catch (e: Exception) {
            runCatching { openedSource.close() }
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }

        val startPos = dataSpec.position
        if (startPos < 0L || (totalLength >= 0L && startPos > totalLength)) {
            runCatching { openedSource.close() }
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }

        source = openedSource
        uri = dataSpec.uri
        position = startPos
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            totalLength >= 0L -> totalLength - startPos
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val wanted = if (remaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), remaining).toInt()
        }
        val active = source ?: return C.RESULT_END_OF_INPUT
        val read = try {
            active.readAt(position, buffer, offset, wanted)
        } catch (e: IOException) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        } catch (e: Exception) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        if (read < 0) return C.RESULT_END_OF_INPUT
        if (read == 0) return 0
        position += read
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        val active = source
        source = null
        try {
            active?.close()
        } catch (_: Exception) {
        } finally {
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

/**
 * Routes requests matching [encryptedSource.uri] to [SeekableEncryptedDataSource] while letting
 * external subtitle `file:` / `content:` URIs resolve through [DefaultDataSource].
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class EncryptedRoutingDataSourceFactory(
    context: Context,
    private val encryptedSource: EncryptedMediaSource,
) : DataSource.Factory {
    private val fallback = DefaultDataSource.Factory(context.applicationContext)

    override fun createDataSource(): DataSource {
        val primary = SeekableEncryptedDataSource(encryptedSource.factory)
        val defaultSource = fallback.createDataSource()
        return object : DataSource {
            private var active: DataSource? = null

            override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
                primary.addTransferListener(transferListener)
                defaultSource.addTransferListener(transferListener)
            }

            override fun open(dataSpec: DataSpec): Long {
                val chosen = if (dataSpec.uri.toString() == encryptedSource.uri) primary else defaultSource
                active = chosen
                return chosen.open(dataSpec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

            override fun getUri(): Uri? = active?.uri

            override fun getResponseHeaders(): Map<String, List<String>> =
                active?.responseHeaders ?: emptyMap()

            override fun close() {
                try {
                    active?.close()
                } finally {
                    active = null
                }
            }
        }
    }
}
