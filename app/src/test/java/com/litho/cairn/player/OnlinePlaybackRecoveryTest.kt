package com.litho.cairn.player

import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSourceException
import com.litho.cairn.flavor.PluginExecutionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.FileNotFoundException
import java.net.SocketTimeoutException

class OnlinePlaybackRecoveryTest {

    @Test
    fun recoverableOnlineErrorsCoverMidStreamDisconnectsTimeoutsAndExpiredHttp() {
        assertTrue(
            OnlinePlaybackRecoveryPolicy.isRecoverableOnlineError(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                EOFException("reset")
            )
        )
        assertTrue(
            OnlinePlaybackRecoveryPolicy.isRecoverableOnlineError(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                SocketTimeoutException("read timed out")
            )
        )
        assertTrue(
            OnlinePlaybackRecoveryPolicy.isRecoverableOnlineError(
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                null
            )
        )
        assertTrue(
            OnlinePlaybackRecoveryPolicy.isRecoverableOnlineError(
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                null
            )
        )
        assertTrue(OnlinePlaybackRecoveryPolicy.isRecoverableHttpStatus(403))
        assertTrue(OnlinePlaybackRecoveryPolicy.isRecoverableHttpStatus(410))
        assertTrue(OnlinePlaybackRecoveryPolicy.isRecoverableHttpStatus(416))
        assertTrue(OnlinePlaybackRecoveryPolicy.isRecoverableHttpStatus(503))
        assertFalse(OnlinePlaybackRecoveryPolicy.isRecoverableHttpStatus(200))
    }

    @Test
    fun terminalPluginErrorsAreNotRetried() {
        val pluginErr = PluginExecutionException("fish", "Fish", "不支持当前音质")
        assertFalse(
            OnlinePlaybackRecoveryPolicy.isRecoverableOnlineError(
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                pluginErr
            )
        )
        assertFalse(OnlinePlaybackRecoveryPolicy.isRetryableLoadException(pluginErr))
        assertEquals(C.TIME_UNSET, OnlinePlaybackRecoveryPolicy.computeRetryDelayMs(1, pluginErr))
    }

    @Test
    fun inlineLoadRetriesAreFastAndFailFastOnRangeMismatchAndParserErrors() {
        val timeout = SocketTimeoutException("read timed out")
        assertEquals(
            OnlinePlaybackRecoveryPolicy.FIRST_RETRY_DELAY_MS,
            OnlinePlaybackRecoveryPolicy.computeRetryDelayMs(1, timeout)
        )
        assertEquals(
            OnlinePlaybackRecoveryPolicy.SECOND_RETRY_DELAY_MS,
            OnlinePlaybackRecoveryPolicy.computeRetryDelayMs(2, timeout)
        )
        assertEquals(C.TIME_UNSET, OnlinePlaybackRecoveryPolicy.computeRetryDelayMs(3, timeout))

        assertEquals(
            C.TIME_UNSET,
            OnlinePlaybackRecoveryPolicy.computeRetryDelayMs(
                1,
                DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            )
        )
        assertEquals(
            C.TIME_UNSET,
            OnlinePlaybackRecoveryPolicy.computeRetryDelayMs(
                1,
                ParserException.createForMalformedContainer("bad frame", null)
            )
        )
        assertEquals(
            C.TIME_UNSET,
            OnlinePlaybackRecoveryPolicy.computeRetryDelayMs(1, FileNotFoundException("missing"))
        )
    }

    @Test
    fun diskCacheEvictionTriggersOnRangeMismatchParseErrorsAndSecondAttempt() {
        assertFalse(
            OnlinePlaybackRecoveryPolicy.shouldEvictDiskCache(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                null,
                attemptNumber = 1
            )
        )
        assertTrue(
            OnlinePlaybackRecoveryPolicy.shouldEvictDiskCache(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                null,
                attemptNumber = 2
            )
        )
        assertTrue(OnlinePlaybackRecoveryPolicy.shouldEvictDiskCacheForHttpStatus(416))
        assertTrue(OnlinePlaybackRecoveryPolicy.shouldEvictDiskCacheForHttpStatus(410))
        assertFalse(OnlinePlaybackRecoveryPolicy.shouldEvictDiskCacheForHttpStatus(503))
        assertTrue(
            OnlinePlaybackRecoveryPolicy.shouldEvictDiskCache(
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                null,
                attemptNumber = 1
            )
        )
        assertTrue(
            OnlinePlaybackRecoveryPolicy.shouldEvictDiskCache(
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                null,
                attemptNumber = 1
            )
        )
    }

    @Test
    fun recoveryTrackerBoundsAttemptsResetsOnHealthyPlaybackAndRespectsCooldown() {
        val tracker = OnlineRecoveryTracker(
            maxAttemptsPerStall = 2,
            minIntervalMs = 1_500L,
            episodeWindowMs = 60_000L
        )
        assertEquals(1, tracker.tryConsumeAttempt("plugin:wy:1", nowMs = 10_000L))
        // Within minInterval cooldown -> rejected
        assertEquals(0, tracker.tryConsumeAttempt("plugin:wy:1", nowMs = 10_500L))
        // After cooldown -> attempt 2 allowed
        assertEquals(2, tracker.tryConsumeAttempt("plugin:wy:1", nowMs = 12_000L))
        // Budget exhausted within episode window
        assertEquals(0, tracker.tryConsumeAttempt("plugin:wy:1", nowMs = 20_000L))

        // Healthy playback resets budget
        tracker.markPlaybackHealthy("plugin:wy:1")
        assertEquals(1, tracker.tryConsumeAttempt("plugin:wy:1", nowMs = 25_000L))
    }

    @Test
    fun invalidationThrottlerDeduplicatesBurstFailures() {
        val throttler = StreamInvalidationThrottler(minIntervalMs = 2_000L)
        assertTrue(throttler.shouldInvalidate("plugin:wy:1@high", 1_000L))
        assertFalse(throttler.shouldInvalidate("plugin:wy:1@high", 2_500L))
        assertTrue(throttler.shouldInvalidate("plugin:wy:1@high", 3_100L))
        assertTrue(throttler.shouldInvalidate("plugin:wy:2@high", 3_100L))
    }

    @Test
    fun baseUrlSignatureIgnoresEphemeralQueryTokens() {
        val a = OnlinePlaybackRecoveryPolicy.baseUrlSignature("https://cdn.example.com/a/song.mp3?token=111&exp=1")
        val b = OnlinePlaybackRecoveryPolicy.baseUrlSignature("https://cdn.example.com/a/song.mp3?token=222&exp=2")
        val c = OnlinePlaybackRecoveryPolicy.baseUrlSignature("https://mirror.example.com/b/song.flac?token=333")
        assertEquals(a, b)
        assertTrue(a != c)
    }
}
