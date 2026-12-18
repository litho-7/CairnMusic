package com.litho.cairn.data.model

/**
 * Lightweight local listening statistics used by personalized shuffle.
 */
data class TrackPlayStats(
    val trackId: String,
    val completeCount: Int = 0,
    val skipCount: Int = 0,
    val lastPlayedAtMs: Long = 0L
)
