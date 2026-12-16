package com.ks.utility.playbackengine.android

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.ks.utility.playbackengine.net.PinnedHttp
import java.io.IOException
import java.io.InputStream
import javax.net.ssl.HttpsURLConnection

/**
 * Media3's network reader for pinned streams: every request, for ranges, playlists and segments
 * alike, goes through [PinnedHttp], which refuses plain http and any other server key.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PinnedDataSource(
    private val http: PinnedHttp,
    /** The host's headers, sent with every request. */
    private val hostHeaders: Map<String, String>,
) : BaseDataSource(/* isNetwork = */ true), HttpDataSource {
    private var connection: HttpsURLConnection? = null
    private var input: InputStream? = null
    private var uri: Uri? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false
    private val requestProperties = mutableMapOf<String, String>()

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val position = dataSpec.position
        val headers = buildMap {
            putAll(hostHeaders)
            putAll(requestProperties)
            putAll(dataSpec.httpRequestHeaders)
            put("Accept-Encoding", "identity")
            if (position > 0 || dataSpec.length != C.LENGTH_UNSET.toLong()) {
                val end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) "" else (position + dataSpec.length - 1).toString()
                put("Range", "bytes=$position-$end")
            }
        }
        try {
            val response = http.get(dataSpec.uri.toString(), headers)
            connection = response
            uri = Uri.parse(response.url.toString())
            val code = response.responseCode
            // Asking from exactly the end is not an error: there is nothing left to read.
            val atEnd = code == 416 && response.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() == position
            if (atEnd) {
                remaining = 0
            } else {
                if (code !in 200..299) {
                    throw HttpDataSource.InvalidResponseCodeException(
                        code, response.responseMessage, null, response.headerFields.filterKeys { it != null }, dataSpec, ByteArray(0),
                    )
                }
                val stream = response.inputStream
                input = stream
                // A server that ignores the range sends everything: skip to the position.
                val skip = if (code == 200) position else 0
                skipFully(stream, skip)
                val length = response.getHeaderField("Content-Length")?.toLongOrNull()
                remaining = when {
                    dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                    length != null -> length - skip
                    else -> C.LENGTH_UNSET.toLong()
                }
            }
        } catch (e: HttpDataSource.HttpDataSourceException) {
            closeConnection()
            throw e
        } catch (e: IOException) {
            closeConnection()
            throw HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    private fun skipFully(stream: InputStream, count: Long) {
        val buffer = ByteArray(16 * 1024)
        var left = count
        while (left > 0) {
            val read = stream.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (read < 0) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            left -= read
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val wanted = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val read = try {
            input?.read(buffer, offset, wanted) ?: -1
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e, DataSpec(uri ?: Uri.EMPTY), HttpDataSource.HttpDataSourceException.TYPE_READ,
            )
        }
        if (read < 0) return C.RESULT_END_OF_INPUT
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = connection?.headerFields?.filterKeys { it != null }.orEmpty()

    override fun getResponseCode(): Int = connection?.responseCode ?: -1

    override fun setRequestProperty(name: String, value: String) {
        requestProperties[name] = value
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() = requestProperties.clear()

    override fun close() {
        closeConnection()
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private fun closeConnection() {
        runCatching { input?.close() }
        input = null
        connection?.disconnect()
        connection = null
    }
}
