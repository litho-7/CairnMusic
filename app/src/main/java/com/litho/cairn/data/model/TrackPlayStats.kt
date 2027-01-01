package com.litho.cairn.data.model

/**
 * Lightweight local listening statistics used by personalized shuffle,
 * home recommendations, and the listening stats overview.
 */
data class TrackPlayStats(
    val trackId: String,
    val completeCount: Int = 0,
    val skipCount: Int = 0,
    val lastPlayedAtMs: Long = 0L,
    val playCount: Int = 0,
    val totalListenMs: Long = 0L,
    val firstListenAtMs: Long = 0L
)
