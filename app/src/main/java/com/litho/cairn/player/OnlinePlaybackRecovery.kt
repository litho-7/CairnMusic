package com.litho.cairn.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.Loader
import com.litho.cairn.flavor.PluginExecutionException
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Pure-Kotlin retry and recovery policy for online audio streaming.
 * Handles mid-stream CDN disconnects, expired signed URLs, Range mismatches (HTTP 416),
 * and stalled sockets without hanging indefinitely in STATE_BUFFERING.
 */
@OptIn(UnstableApi::class)
object OnlinePlaybackRecoveryPolicy {

    const val MAX_INLINE_LOAD_RETRIES = 2
    const val FIRST_RETRY_DELAY_MS = 400L
    const val SECOND_RETRY_DELAY_MS = 1_200L

    private val RECOVERABLE_HTTP_CODES = setOf(
        401, 403, 404, 408, 410, 416, 429, 500, 502, 503, 504
    )

    private val CACHE_EVICTING_HTTP_CODES = setOf(
        404, 410, 416
    )

    fun isRecoverableOnlineError(error: PlaybackException): Boolean =
        isRecoverableOnlineError(error.errorCode, error)

    internal fun isRecoverableOnlineError(errorCode: Int, rootThrowable: Throwable?): Boolean {
        var cursor: Throwable? = rootThrowable
        while (cursor != null) {
            if (cursor is PluginExecutionException) return false
            if (cursor is HttpDataSource.InvalidResponseCodeException) {
                return isRecoverableHttpStatus(cursor.responseCode)
            }
            cursor = cursor.cause
        }
        return errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
            errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
            errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
            errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
    }

    fun isRecoverableHttpStatus(statusCode: Int): Boolean = statusCode in RECOVERABLE_HTTP_CODES

    fun shouldEvictDiskCache(error: PlaybackException, attemptNumber: Int): Boolean =
        shouldEvictDiskCache(error.errorCode, error, attemptNumber)

    internal fun shouldEvictDiskCache(
        errorCode: Int,
        rootThrowable: Throwable?,
        attemptNumber: Int
    ): Boolean {
        if (attemptNumber >= 2) return true
        var cursor: Throwable? = rootThrowable
        while (cursor != null) {
            if (cursor is HttpDataSource.InvalidResponseCodeException &&
                shouldEvictDiskCacheForHttpStatus(cursor.responseCode)
            ) {
                return true
            }
            cursor = cursor.cause
        }
        return errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
    }

    fun shouldEvictDiskCacheForHttpStatus(statusCode: Int): Boolean = statusCode in CACHE_EVICTING_HTTP_CODES

    fun isRetryableLoadException(exception: Throwable): Boolean {
        var cursor: Throwable? = exception
        while (cursor != null) {
            if (cursor is PluginExecutionException ||
                cursor is ParserException ||
                cursor is FileNotFoundException ||
                cursor is HttpDataSource.CleartextNotPermittedException ||
                cursor is Loader.UnexpectedLoaderException
            ) {
                return false
            }
            if (cursor is HttpDataSource.InvalidResponseCodeException) {
                // Fail 416 immediately so onPlayerError can evict mismatched partial disk cache and restart cleanly.
                if (cursor.responseCode == 416) return false
            }
            if (cursor is DataSourceException &&
                cursor.reason == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
            ) {
                return false
            }
            cursor = cursor.cause
        }
        return true
    }

    fun computeRetryDelayMs(errorCount: Int, exception: Throwable): Long {
        if (errorCount <= 0 || errorCount > MAX_INLINE_LOAD_RETRIES) return C.TIME_UNSET
        if (!isRetryableLoadException(exception)) return C.TIME_UNSET
        return when (errorCount) {
            1 -> FIRST_RETRY_DELAY_MS
            else -> SECOND_RETRY_DELAY_MS
        }
    }

    /**
     * Extracts a normalized base URL (scheme + host + path, without volatile query signature)
     * to detect when a refreshed stream URL points to a different upstream file/CDN object.
     */
    fun baseUrlSignature(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return url.substringBefore('?').substringBefore('#').trim().lowercase()
    }
}

/**
 * Responsive Media3 [LoadErrorHandlingPolicy] that fails fast on terminal plugin/range errors
 * and retries transient network hiccups quickly after URL cache invalidation.
 */
@OptIn(UnstableApi::class)
class CairnLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        return OnlinePlaybackRecoveryPolicy.computeRetryDelayMs(
            errorCount = loadErrorInfo.errorCount,
            exception = loadErrorInfo.exception
        )
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int {
        return OnlinePlaybackRecoveryPolicy.MAX_INLINE_LOAD_RETRIES
    }
}

/**
 * Bounded per-track recovery budget so mid-song drops auto-recover smoothly without
 * ever entering an infinite retry loop.
 */
class OnlineRecoveryTracker(
    private val maxAttemptsPerStall: Int = DEFAULT_MAX_ATTEMPTS,
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val episodeWindowMs: Long = DEFAULT_EPISODE_WINDOW_MS
) {
    private data class Record(
        val attempts: Int,
        val lastAttemptMs: Long,
        val episodeStartMs: Long
    )

    private val records = HashMap<String, Record>()

    @Synchronized
    fun tryConsumeAttempt(trackId: String, nowMs: Long): Int {
        val prev = records[trackId]
        if (prev != null) {
            if (nowMs - prev.lastAttemptMs < minIntervalMs) {
                return 0
            }
            if (nowMs - prev.episodeStartMs <= episodeWindowMs) {
                if (prev.attempts >= maxAttemptsPerStall) {
                    return 0
                }
                val nextAttempt = prev.attempts + 1
                records[trackId] = prev.copy(attempts = nextAttempt, lastAttemptMs = nowMs)
                return nextAttempt
            }
        }
        records[trackId] = Record(attempts = 1, lastAttemptMs = nowMs, episodeStartMs = nowMs)
        return 1
    }

    @Synchronized
    fun markPlaybackHealthy(trackId: String) {
        records.remove(trackId)
    }

    @Synchronized
    fun reset(trackId: String? = null) {
        if (trackId == null) {
            records.clear()
        } else {
            records.remove(trackId)
        }
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 2
        const val DEFAULT_MIN_INTERVAL_MS = 1_500L
        const val DEFAULT_EPISODE_WINDOW_MS = 90_000L
    }
}

/**
 * Rate-limits upstream stream URL cache invalidations during burst read/open failures.
 */
class StreamInvalidationThrottler(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS
) {
    private val lastInvalidated = HashMap<String, Long>()

    @Synchronized
    fun shouldInvalidate(key: String, nowMs: Long): Boolean {
        val prev = lastInvalidated[key]
        if (prev != null && nowMs - prev < minIntervalMs) {
            return false
        }
        lastInvalidated[key] = nowMs
        return true
    }

    @Synchronized
    fun clear(key: String? = null) {
        if (key == null) lastInvalidated.clear() else lastInvalidated.remove(key)
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS = 2_000L
    }
}
