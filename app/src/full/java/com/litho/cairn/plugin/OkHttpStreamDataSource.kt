package com.litho.cairn.plugin

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * Media3 [DataSource] backed by Cairn's safe [OkHttpClient] (`full` flavor only).
 * Provides reliable HTTP/2 & HTTP/1.1 connection management, bounded connect/read timeouts,
 * strict premature-EOF detection, and clean Range/200-OK handling for upstream music CDNs.
 */
@OptIn(UnstableApi::class)
class OkHttpStreamDataSource(
    private val callFactory: Call.Factory,
    private val defaultUserAgent: String = DEFAULT_USER_AGENT
) : BaseDataSource(/* isNetwork = */ true) {

    private var activeDataSpec: DataSpec? = null
    private var activeCall: Call? = null
    private var activeResponse: Response? = null
    private var responseStream: InputStream? = null
    private var opened = false
    private var bytesToSkip: Long = 0L
    private var bytesToRead: Long = C.LENGTH_UNSET.toLong()
    private var bytesRead: Long = 0L

    override fun open(dataSpec: DataSpec): Long {
        activeDataSpec = dataSpec
        bytesRead = 0L
        bytesToSkip = 0L
        bytesToRead = C.LENGTH_UNSET.toLong()
        transferInitializing(dataSpec)

        val request = buildRequest(dataSpec)
        val call = callFactory.newCall(request)
        activeCall = call
        val response = try {
            call.execute()
        } catch (io: IOException) {
            closeQuietly()
            throw wrapHttpException(io, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
        activeResponse = response

        val code = response.code
        val headers = response.headers.toMultimap()
        if (!response.isSuccessful) {
            val errorBody = runCatching { response.body?.bytes() }.getOrNull() ?: ByteArray(0)
            closeQuietly()
            throw HttpDataSource.InvalidResponseCodeException(
                code,
                response.message,
                null,
                headers,
                dataSpec,
                errorBody
            )
        }

        val body = response.body
        if (body == null) {
            closeQuietly()
            throw HttpDataSource.HttpDataSourceException(
                IOException("Empty HTTP response body"),
                dataSpec,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        }

        val contentLength = body.contentLength()
        // If we requested a byte range (position > 0) and the server ignored Range and returned 200 OK,
        // skip to the requested position before returning data.
        bytesToSkip = if (code == 200 && dataSpec.position > 0L) dataSpec.position else 0L

        bytesToRead = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            contentLength != -1L -> (contentLength - bytesToSkip).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }

        responseStream = body.byteStream()
        opened = true
        transferStarted(dataSpec)

        try {
            skipFullyIfNeeded(dataSpec)
        } catch (io: IOException) {
            closeQuietly()
            throw wrapHttpException(io, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }

        return bytesToRead
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesToRead != C.LENGTH_UNSET.toLong()) {
            val remaining = bytesToRead - bytesRead
            if (remaining <= 0L) return C.RESULT_END_OF_INPUT
            val boundedLen = minOf(length.toLong(), remaining).toInt()
            return readInternal(buffer, offset, boundedLen)
        }
        return readInternal(buffer, offset, length)
    }

    private fun readInternal(buffer: ByteArray, offset: Int, length: Int): Int {
        val stream = responseStream ?: return C.RESULT_END_OF_INPUT
        val dataSpec = activeDataSpec
        val read = try {
            stream.read(buffer, offset, length)
        } catch (io: IOException) {
            throw wrapHttpException(
                io,
                dataSpec ?: DataSpec(Uri.EMPTY),
                HttpDataSource.HttpDataSourceException.TYPE_READ
            )
        }
        if (read == -1) {
            if (bytesToRead != C.LENGTH_UNSET.toLong() && bytesRead < bytesToRead) {
                throw HttpDataSource.HttpDataSourceException(
                    EOFException("Upstream closed prematurely ($bytesRead / $bytesToRead bytes)"),
                    dataSpec ?: DataSpec(Uri.EMPTY),
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    HttpDataSource.HttpDataSourceException.TYPE_READ
                )
            }
            return C.RESULT_END_OF_INPUT
        }
        bytesRead += read
        bytesTransferred(read)
        return read
    }

    private fun skipFullyIfNeeded(dataSpec: DataSpec) {
        if (bytesToSkip <= 0L) return
        val stream = responseStream ?: throw EOFException("Stream unavailable while skipping")
        val scratch = ByteArray(SKIP_BUFFER_BYTES)
        var remaining = bytesToSkip
        while (remaining > 0L) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("Interrupted while skipping non-range HTTP response")
            }
            val toRead = minOf(remaining, scratch.size.toLong()).toInt()
            val n = stream.read(scratch, 0, toRead)
            if (n == -1) {
                throw HttpDataSource.HttpDataSourceException(
                    EOFException("EOF while skipping to offset ${dataSpec.position}"),
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN
                )
            }
            remaining -= n
            bytesTransferred(n)
        }
        bytesToSkip = 0L
    }

    override fun getUri(): Uri? {
        val finalUrl = activeResponse?.request?.url?.toString()
        return if (!finalUrl.isNullOrBlank()) Uri.parse(finalUrl) else activeDataSpec?.uri
    }

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeResponse?.headers?.toMultimap() ?: emptyMap()

    override fun close() {
        val wasOpened = opened
        closeQuietly()
        if (wasOpened) {
            transferEnded()
        }
    }

    private fun closeQuietly() {
        opened = false
        val call = activeCall
        activeCall = null
        val stream = responseStream
        responseStream = null
        val resp = activeResponse
        activeResponse = null
        activeDataSpec = null
        runCatching { call?.cancel() }
        runCatching { stream?.close() }
        runCatching { resp?.close() }
    }

    private fun buildRequest(dataSpec: DataSpec): Request {
        val builder = Request.Builder()
            .url(dataSpec.uri.toString())
            .get()

        var hasUserAgent = false
        var hasAcceptEncoding = false
        dataSpec.httpRequestHeaders.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank()) {
                if (key.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
                if (key.equals("Accept-Encoding", ignoreCase = true)) hasAcceptEncoding = true
                if (!key.equals("Range", ignoreCase = true)) {
                    builder.header(key, value)
                }
            }
        }
        if (!hasUserAgent) {
            builder.header("User-Agent", defaultUserAgent)
        }
        if (!hasAcceptEncoding) {
            builder.header("Accept-Encoding", "identity")
        }

        val rangeHeader = buildRangeHeader(dataSpec.position, dataSpec.length)
        if (rangeHeader != null) {
            builder.header("Range", rangeHeader)
        }
        return builder.build()
    }

    private fun wrapHttpException(
        io: IOException,
        dataSpec: DataSpec,
        type: Int
    ): HttpDataSource.HttpDataSourceException {
        if (io is HttpDataSource.HttpDataSourceException) return io
        val code = when (io) {
            is SocketTimeoutException -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            is InterruptedIOException -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            else -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        }
        return HttpDataSource.HttpDataSourceException(io, dataSpec, code, type)
    }

    class Factory(
        private val httpClient: OkHttpClient,
        private val userAgent: String = DEFAULT_USER_AGENT
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = OkHttpStreamDataSource(httpClient, userAgent)
    }

    companion object {
        private const val SKIP_BUFFER_BYTES = 4096
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 CairnMusic/1.0"

        internal fun buildRangeHeader(position: Long, length: Long): String? {
            if (position == 0L && length == C.LENGTH_UNSET.toLong()) return null
            val start = position.coerceAtLeast(0L)
            return if (length != C.LENGTH_UNSET.toLong() && length > 0L) {
                "bytes=$start-${start + length - 1L}"
            } else {
                "bytes=$start-"
            }
        }
    }
}
