package com.litho.cairn.player

import androidx.media3.common.Player

/**
 * Pure Kotlin phase-locked monotonic clock that smooths discrete AudioTrack HAL
 * timestamp updates for 60/120fps verbatim lyric rendering without backward flicker.
 */
internal class SmoothPositionClock {
    private var anchorTrackId: String? = null
    private var anchorIndex: Int = -1
    private var anchorMediaMs: Long = 0L
    private var anchorRealtimeMs: Long = 0L
    private var lastRawPosMs: Long = -1L
    private var lastEmittedMs: Long = 0L
    private var initialized: Boolean = false

    fun reset(trackId: String?, mediaItemIndex: Int, positionMs: Long, nowMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        anchorTrackId = trackId
        anchorIndex = mediaItemIndex
        anchorMediaMs = clamped
        anchorRealtimeMs = nowMs
        lastRawPosMs = clamped
        lastEmittedMs = clamped
        initialized = true
    }

    fun resolve(
        trackId: String?,
        mediaItemIndex: Int,
        rawPositionMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        playbackSpeed: Float,
        nowMs: Long
    ): Long {
        val rawPos = rawPositionMs.coerceAtLeast(0L)
        if (!initialized ||
            trackId != anchorTrackId ||
            mediaItemIndex != anchorIndex ||
            !isPlaying ||
            isBuffering
        ) {
            reset(trackId, mediaItemIndex, rawPos, nowMs)
            return rawPos
        }

        val speed = playbackSpeed.coerceIn(0.25f, 4f)
        val elapsedMs = (nowMs - anchorRealtimeMs).coerceAtLeast(0L)
        val predicted = anchorMediaMs + (elapsedMs * speed).toLong()
        val errorMs = rawPos - predicted

        // Only hard-reset immediately on forward catch-ups > 280ms or true large backward jumps
        // (e.g. seek or repeat loop > 650ms). Minor negative drift never flashes lyrics backward.
        if (errorMs > 280L || errorMs < -650L) {
            reset(trackId, mediaItemIndex, rawPos, nowMs)
            return rawPos
        }

        if (rawPos != lastRawPosMs) {
            lastRawPosMs = rawPos
            val gain = if (errorMs >= -220L) 0.28f else 0.14f
            anchorMediaMs = predicted + (errorMs * gain).toLong()
            anchorRealtimeMs = nowMs
        }

        val rawPredicted = anchorMediaMs + ((nowMs - anchorRealtimeMs).coerceAtLeast(0L) * speed).toLong()
        val clampedLead = if (rawPos in 1L..Long.MAX_VALUE) minOf(rawPredicted, rawPos + 220L) else rawPredicted
        val visualPos = clampedLead.coerceAtLeast(lastEmittedMs)
        lastEmittedMs = visualPos
        return visualPos
    }
}

internal fun mergePlaybackAudioFormats(
    existing: PlaybackAudioFormat?,
    incoming: PlaybackAudioFormat?
): PlaybackAudioFormat? {
    if (incoming == null) return existing
    if (existing == null) return incoming
    return PlaybackAudioFormat(
        mimeType = incoming.mimeType ?: existing.mimeType,
        sampleRateHz = incoming.sampleRateHz.takeIf { it > 0 } ?: existing.sampleRateHz,
        bitrateKbps = incoming.bitrateKbps.takeIf { it > 0 } ?: existing.bitrateKbps,
        bitDepth = incoming.bitDepth.takeIf { it > 0 } ?: existing.bitDepth
    )
}

internal fun isEarlyTrackSkip(positionMs: Long, durationMs: Long): Boolean {
    val pos = positionMs.coerceAtLeast(0L)
    if (pos < 1_000L) return false
    val dur = durationMs.takeIf { it > 0L } ?: 0L
    return if (dur > 0L) {
        pos < (dur * 0.30).toLong()
    } else {
        pos < 20_000L
    }
}

internal fun resolvePlayMode(repeatMode: Int, shuffleEnabled: Boolean): PlayMode = when {
    shuffleEnabled -> PlayMode.SHUFFLE
    repeatMode == Player.REPEAT_MODE_ONE -> PlayMode.SINGLE_REPEAT
    else -> PlayMode.LIST_REPEAT
}

internal fun initialPlaybackUiState(mode: PlayMode): PlaybackUiState = when (mode) {
    PlayMode.LIST_REPEAT -> PlaybackUiState(repeatMode = Player.REPEAT_MODE_ALL, shuffleEnabled = false)
    PlayMode.SINGLE_REPEAT -> PlaybackUiState(repeatMode = Player.REPEAT_MODE_ONE, shuffleEnabled = false)
    PlayMode.SHUFFLE -> PlaybackUiState(repeatMode = Player.REPEAT_MODE_ALL, shuffleEnabled = true)
}
