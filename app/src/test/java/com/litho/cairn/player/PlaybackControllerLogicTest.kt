package com.litho.cairn.player

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackControllerLogicTest {

    // region SmoothPositionClock

    @Test
    fun `clock initializes with clamped raw position on first resolve`() {
        val clock = SmoothPositionClock()

        assertEquals(
            0L,
            clock.resolve(
                trackId = "t1",
                mediaItemIndex = 0,
                rawPositionMs = -150L,
                isPlaying = true,
                isBuffering = false,
                playbackSpeed = 1.0f,
                nowMs = 1_000L
            )
        )
    }

    @Test
    fun `clock resets on track id or media item index change`() {
        val clock = SmoothPositionClock()
        clock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 5_000L, nowMs = 10_000L)

        // Track ID change resets immediately to raw position
        assertEquals(
            200L,
            clock.resolve(
                trackId = "t2",
                mediaItemIndex = 0,
                rawPositionMs = 200L,
                isPlaying = true,
                isBuffering = false,
                playbackSpeed = 1.0f,
                nowMs = 10_050L
            )
        )

        // Index change with same track ID also resets immediately
        assertEquals(
            0L,
            clock.resolve(
                trackId = "t2",
                mediaItemIndex = 1,
                rawPositionMs = 0L,
                isPlaying = true,
                isBuffering = false,
                playbackSpeed = 1.0f,
                nowMs = 10_100L
            )
        )
    }

    @Test
    fun `clock resets when paused or buffering`() {
        val clock = SmoothPositionClock()
        clock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)

        // Paused state returns raw position directly
        assertEquals(
            1_000L,
            clock.resolve(
                trackId = "t1",
                mediaItemIndex = 0,
                rawPositionMs = 1_000L,
                isPlaying = false,
                isBuffering = false,
                playbackSpeed = 1.0f,
                nowMs = 10_200L
            )
        )

        // Buffering state also resets to raw position
        assertEquals(
            1_500L,
            clock.resolve(
                trackId = "t1",
                mediaItemIndex = 0,
                rawPositionMs = 1_500L,
                isPlaying = true,
                isBuffering = true,
                playbackSpeed = 1.0f,
                nowMs = 10_400L
            )
        )
    }

    @Test
    fun `clock predicts forward steadily across playback speeds`() {
        val speeds = listOf(1.0f to 1_100L, 1.5f to 1_150L, 2.0f to 1_200L)
        for ((speed, expected) in speeds) {
            val clock = SmoothPositionClock()
            clock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)

            val actual = clock.resolve(
                trackId = "t1",
                mediaItemIndex = 0,
                rawPositionMs = 1_000L,
                isPlaying = true,
                isBuffering = false,
                playbackSpeed = speed,
                nowMs = 10_100L
            )
            assertEquals("speed=$speed", expected, actual)
        }
    }

    @Test
    fun `clock clamps extreme playback speed to valid range`() {
        val slowClock = SmoothPositionClock()
        slowClock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)
        // 0.0f clamped to 0.25f -> +25ms over 100ms
        assertEquals(
            1_025L,
            slowClock.resolve("t1", 0, 1_000L, isPlaying = true, isBuffering = false, playbackSpeed = 0.0f, nowMs = 10_100L)
        )

        val fastClock = SmoothPositionClock()
        fastClock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)
        // 10.0f clamped to 4.0f -> +400ms over 100ms, clamped to rawPos + 220L = 1220L
        assertEquals(
            1_220L,
            fastClock.resolve("t1", 0, 1_000L, isPlaying = true, isBuffering = false, playbackSpeed = 10.0f, nowMs = 10_100L)
        )
    }

    @Test
    fun `clock does not flash backward on small jitter`() {
        val clock = SmoothPositionClock()
        clock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)

        val first = clock.resolve("t1", 0, 1_000L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_150L)
        assertEquals(1_150L, first)

        // Small backward HAL jitter (-50ms raw) stays monotonic
        val afterSmallJitter = clock.resolve("t1", 0, 950L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_200L)
        assertEquals(1_165L, afterSmallJitter)
        assertTrue(afterSmallJitter >= first)

        // Deeper jitter where rawPos + 220L drops below lastEmitted still holds lastEmitted
        val clampedMonotonic = clock.resolve("t1", 0, 900L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_210L)
        assertEquals(afterSmallJitter, clampedMonotonic)
    }

    @Test
    fun `clock hard resets on forward catch-up greater than 280ms`() {
        val clock = SmoothPositionClock()
        clock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)

        // predicted = 1100, error = +280 (at threshold -> phase-lock, no hard reset)
        val atThreshold = clock.resolve("t1", 0, 1_380L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_100L)
        assertEquals(1_178L, atThreshold)

        // Reset and test error = +281 -> hard reset
        clock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)
        val aboveThreshold = clock.resolve("t1", 0, 1_381L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_100L)
        assertEquals(1_381L, aboveThreshold)
    }

    @Test
    fun `clock hard resets on large backward jump below minus 650ms`() {
        val clock = SmoothPositionClock()
        clock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 5_000L, nowMs = 10_000L)

        // predicted = 5100, error = -651 < -650 -> hard reset (seek/loop)
        assertEquals(
            4_449L,
            clock.resolve("t1", 0, 4_449L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_100L)
        )
    }

    @Test
    fun `clock clamps predicted lead to rawPos plus 220ms when rawPos is positive`() {
        val clock = SmoothPositionClock()
        clock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)

        // predicted = 1300, rawPos = 1000 -> clamped to 1000 + 220 = 1220
        assertEquals(
            1_220L,
            clock.resolve("t1", 0, 1_000L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_300L)
        )
    }

    @Test
    fun `clock phase-locks with 0_28 gain for normal drift and 0_14 gain for negative drift`() {
        val clock = SmoothPositionClock()
        clock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)

        // errorMs = +100 (>= -220) -> gain 0.28f -> anchorMediaMs = 1100 + 28 = 1128
        assertEquals(
            1_128L,
            clock.resolve("t1", 0, 1_200L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_100L)
        )
        // Next frame advances from the adjusted anchor (1128 + 50 = 1178)
        assertEquals(
            1_178L,
            clock.resolve("t1", 0, 1_200L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_150L)
        )

        // Negative drift (< -220) uses softer 0.14f gain
        val negClock = SmoothPositionClock()
        negClock.reset(trackId = "t1", mediaItemIndex = 0, positionMs = 1_000L, nowMs = 10_000L)
        // predicted = 1400, errorMs = -300 -> anchorMediaMs = 1400 - 42 = 1358; lead clamped to 1100 + 220 = 1320
        assertEquals(
            1_320L,
            negClock.resolve("t1", 0, 1_100L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_400L)
        )
        // At +50ms with rawPos=1400: predicted = 1358 + 50 = 1408, error = -8 -> gain 0.28f -> 1406
        assertEquals(
            1_406L,
            negClock.resolve("t1", 0, 1_400L, isPlaying = true, isBuffering = false, playbackSpeed = 1.0f, nowMs = 10_450L)
        )
    }

    // endregion

    // region mergePlaybackAudioFormats

    @Test
    fun `mergePlaybackAudioFormats handles null existing and incoming`() {
        val sample = PlaybackAudioFormat(mimeType = "audio/flac", sampleRateHz = 44_100, bitrateKbps = 900, bitDepth = 16)

        assertNull(mergePlaybackAudioFormats(null, null))
        assertEquals(sample, mergePlaybackAudioFormats(sample, null))
        assertEquals(sample, mergePlaybackAudioFormats(null, sample))
    }

    @Test
    fun `mergePlaybackAudioFormats preserves existing fields when incoming is partial`() {
        val existing = PlaybackAudioFormat(mimeType = "audio/flac", sampleRateHz = 96_000, bitrateKbps = 2_400, bitDepth = 24)
        val incoming = PlaybackAudioFormat(mimeType = null, sampleRateHz = 0, bitrateKbps = 2_800, bitDepth = 0)

        assertEquals(
            PlaybackAudioFormat(mimeType = "audio/flac", sampleRateHz = 96_000, bitrateKbps = 2_800, bitDepth = 24),
            mergePlaybackAudioFormats(existing, incoming)
        )
    }

    @Test
    fun `mergePlaybackAudioFormats overrides existing fields when incoming has non-null positive values`() {
        val existing = PlaybackAudioFormat(mimeType = "audio/mpeg", sampleRateHz = 44_100, bitrateKbps = 320, bitDepth = 16)
        val incoming = PlaybackAudioFormat(mimeType = "audio/flac", sampleRateHz = 48_000, bitrateKbps = 1_411, bitDepth = 24)

        assertEquals(incoming, mergePlaybackAudioFormats(existing, incoming))
    }

    // endregion

    // region isEarlyTrackSkip

    @Test
    fun `isEarlyTrackSkip ignores skips before 1 second`() {
        assertFalse(isEarlyTrackSkip(positionMs = -500L, durationMs = 180_000L))
        assertFalse(isEarlyTrackSkip(positionMs = 0L, durationMs = 180_000L))
        assertFalse(isEarlyTrackSkip(positionMs = 999L, durationMs = 180_000L))
        assertFalse(isEarlyTrackSkip(positionMs = 999L, durationMs = 0L))
    }

    @Test
    fun `isEarlyTrackSkip uses 30 percent threshold for known duration`() {
        // 30% of 100_000ms is 30_000ms
        assertTrue(isEarlyTrackSkip(positionMs = 1_000L, durationMs = 100_000L))
        assertTrue(isEarlyTrackSkip(positionMs = 29_999L, durationMs = 100_000L))
        assertFalse(isEarlyTrackSkip(positionMs = 30_000L, durationMs = 100_000L))
        assertFalse(isEarlyTrackSkip(positionMs = 90_000L, durationMs = 100_000L))
    }

    @Test
    fun `isEarlyTrackSkip uses 20 second fallback for unknown duration`() {
        assertTrue(isEarlyTrackSkip(positionMs = 1_000L, durationMs = 0L))
        assertTrue(isEarlyTrackSkip(positionMs = 19_999L, durationMs = -1L))
        assertFalse(isEarlyTrackSkip(positionMs = 20_000L, durationMs = 0L))
        assertFalse(isEarlyTrackSkip(positionMs = 45_000L, durationMs = -1L))
    }

    // endregion

    // region playMode mapping

    @Test
    fun `resolvePlayMode and initialPlaybackUiState round-trip all 3 modes`() {
        for (mode in PlayMode.entries) {
            val state = initialPlaybackUiState(mode)
            val resolved = resolvePlayMode(state.repeatMode, state.shuffleEnabled)
            assertEquals(mode, resolved)
        }
    }

    @Test
    fun `resolvePlayMode maps shuffle and repeatMode edge cases`() {
        // Shuffle always wins regardless of repeatMode
        assertEquals(PlayMode.SHUFFLE, resolvePlayMode(Player.REPEAT_MODE_ONE, shuffleEnabled = true))
        assertEquals(PlayMode.SHUFFLE, resolvePlayMode(Player.REPEAT_MODE_OFF, shuffleEnabled = true))
        // REPEAT_MODE_OFF without shuffle falls back to LIST_REPEAT
        assertEquals(PlayMode.LIST_REPEAT, resolvePlayMode(Player.REPEAT_MODE_OFF, shuffleEnabled = false))
    }

    // endregion

    // region PlaybackUiState loading and display intent

    @Test
    fun `PlaybackUiState prioritizes resolving track and reflects desired play state while loading`() {
        val localTrack = com.litho.cairn.data.model.Track(
            id = "local_1",
            sourceType = com.litho.cairn.data.model.TrackSourceType.LOCAL,
            sourceTrackId = "local_1",
            title = "Local Song",
            artist = "Artist A",
            album = "Album A",
            durationMs = 180_000L
        )
        val onlineTrack = com.litho.cairn.data.model.Track(
            id = "online_1",
            sourceType = com.litho.cairn.data.model.TrackSourceType.PLUGIN,
            pluginId = "wy",
            sourceTrackId = "123",
            title = "Online Song",
            artist = "Artist B",
            album = "Album B",
            durationMs = 210_000L
        )

        // While resolving with auto-play enabled
        val resolvingPlay = PlaybackUiState(
            currentTrack = localTrack,
            resolvingTrack = onlineTrack,
            resolvingPlayWhenReady = true,
            isPlaying = false
        )
        assertTrue(resolvingPlay.isResolving)
        assertTrue(resolvingPlay.isLoading)
        assertEquals(onlineTrack, resolvingPlay.displayTrack)
        assertTrue(resolvingPlay.isPlayIntended)

        // User taps pause while resolving -> stays loading, intends to stay paused when ready
        val resolvingPaused = resolvingPlay.copy(resolvingPlayWhenReady = false)
        assertTrue(resolvingPaused.isLoading)
        assertFalse(resolvingPaused.isPlayIntended)

        // Buffering with playWhenReady=false -> still loading, icon shows play (paused intent)
        val bufferingPaused = PlaybackUiState(
            currentTrack = onlineTrack,
            isBuffering = true,
            playWhenReady = false,
            isPlaying = false
        )
        assertTrue(bufferingPaused.isLoading)
        assertEquals(onlineTrack, bufferingPaused.displayTrack)
        assertFalse(bufferingPaused.isPlayIntended)

        // Buffering with playWhenReady=true -> still loading, icon shows pause (playing intent)
        val bufferingPlaying = bufferingPaused.copy(playWhenReady = true)
        assertTrue(bufferingPlaying.isPlayIntended)
    }

    // endregion
}
