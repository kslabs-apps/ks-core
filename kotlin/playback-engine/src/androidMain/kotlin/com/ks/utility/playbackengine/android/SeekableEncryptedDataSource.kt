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
import com.ks.utility.playbackengine.player.EncryptedRangeReader
import com.ks.utility.playbackengine.player.SeekableDataSource
import com.ks.utility.playbackengine.player.SeekableDataSourceFactory

/**
 * Media3 [DataSource] reading decrypted bytes directly from a [SeekableDataSource] in memory
 * with zero plaintext written to disk and full byte-range seek support.
 *
 * A thin adapter: the range logic (start, length, clamping, end, close) is [EncryptedRangeReader],
 * tested on the JVM with real `KSENC1` files. This class maps its errors to [DataSourceException]
 * codes and reports the transfer events.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SeekableEncryptedDataSource(
    factory: SeekableDataSourceFactory,
) : BaseDataSource(/* isNetwork = */ false) {
    private val reader = EncryptedRangeReader(factory)
    private var uri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val remaining = try {
            reader.open(dataSpec.position, dataSpec.length)
        } catch (_: EncryptedRangeReader.PositionOutOfRangeException) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        } catch (e: Exception) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        uri = dataSpec.uri
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = try {
            reader.read(buffer, offset, length)
        } catch (e: Exception) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        if (read > 0) bytesTransferred(read)
        return if (read < 0) C.RESULT_END_OF_INPUT else read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        if (reader.close()) transferEnded()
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
