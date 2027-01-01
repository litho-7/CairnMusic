package com.litho.cairn.data.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AppUsageStats(
    val appOpenCount: Int = 0,
    val totalListenMs: Long = 0L,
    val firstOpenAtMs: Long = 0L,
    val lastOpenAtMs: Long = 0L
)

data class ListeningStatsOverview(
    val appOpenCount: Int = 0,
    val totalCompleteCount: Int = 0,
    val totalPlayCount: Int = 0,
    val totalListenMs: Long = 0L,
    val uniqueTracksPlayed: Int = 0,
    val firstOpenAtMs: Long = 0L,
    val lastOpenAtMs: Long = 0L
)

data class TrackPlayRank(
    val track: Track,
    val stats: TrackPlayStats
)

data class ArtistPlayRank(
    val artist: String,
    val completeCount: Int,
    val playCount: Int,
    val totalListenMs: Long,
    val trackCount: Int,
    val sampleTrack: Track?
)

data class ListeningStatsDetail(
    val overview: ListeningStatsOverview,
    val topTracks: List<TrackPlayRank>,
    val topArtists: List<ArtistPlayRank>
)

object ListeningStatsFormatter {

    fun formatTimestamp(timeMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timeMs))

    /**
     * Compact duration string for dense summary cards (e.g. "0m", "42m", "3.5h", "128h").
     */
    fun formatCompactDuration(durationMs: Long): String {
        val totalMinutes = (durationMs.coerceAtLeast(0L) / 60_000L)
        return when {
            totalMinutes < 60L -> "${totalMinutes}m"
            totalMinutes < 6_000L -> {
                val hours = totalMinutes / 60.0
                val rounded = kotlin.math.round(hours * 10.0) / 10.0
                if (rounded % 1.0 == 0.0) {
                    "${rounded.toLong()}h"
                } else {
                    String.format(Locale.US, "%.1fh", rounded)
                }
            }
            else -> "${totalMinutes / 60L}h"
        }
    }

    /**
     * Readable duration string for detailed stats cards (e.g. "不到 1 分钟", "42 分钟", "2 小时 15 分钟").
     */
    fun formatDetailedDuration(durationMs: Long): String {
        val safeMs = durationMs.coerceAtLeast(0L)
        val totalMinutes = safeMs / 60_000L
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            safeMs == 0L -> "0 分钟"
            totalMinutes == 0L -> "不到 1 分钟"
            hours == 0L -> "$minutes 分钟"
            minutes == 0L -> "$hours 小时"
            else -> "$hours 小时 $minutes 分钟"
        }
    }

    /**
     * Builds ranked top tracks and top artists from raw per-track statistics and resolved tracks.
     */
    fun buildRankings(
        statsList: List<TrackPlayStats>,
        tracksById: Map<String, Track>,
        topTrackLimit: Int = 15,
        topArtistLimit: Int = 8
    ): Pair<List<TrackPlayRank>, List<ArtistPlayRank>> {
        val activeRanked = statsList
            .filter { it.completeCount > 0 || it.playCount > 0 || it.totalListenMs > 0L }
            .mapNotNull { stat ->
                val track = tracksById[stat.trackId] ?: return@mapNotNull null
                TrackPlayRank(track = track, stats = stat)
            }
            .sortedWith(
                compareByDescending<TrackPlayRank> { it.stats.completeCount }
                    .thenByDescending { it.stats.totalListenMs }
                    .thenByDescending { it.stats.playCount }
                    .thenByDescending { it.stats.lastPlayedAtMs }
            )

        val topTracks = activeRanked.take(topTrackLimit)

        class ArtistAcc(val displayName: String) {
            var completeCount = 0
            var playCount = 0
            var totalListenMs = 0L
            var trackCount = 0
            var bestTrack: Track? = null
            var bestScore = -1L
        }

        val artistMap = LinkedHashMap<String, ArtistAcc>()
        for (item in activeRanked) {
            val rawArtist = item.track.artist.trim()
            if (rawArtist.isEmpty() || rawArtist == "未知艺术家" || rawArtist.equals("unknown", ignoreCase = true)) {
                continue
            }
            val key = rawArtist.lowercase(Locale.ROOT)
            val acc = artistMap.getOrPut(key) { ArtistAcc(rawArtist) }
            val effectivePlays = maxOf(item.stats.playCount, item.stats.completeCount)
            acc.completeCount += item.stats.completeCount
            acc.playCount += effectivePlays
            acc.totalListenMs += item.stats.totalListenMs
            acc.trackCount++
            val trackScore = item.stats.completeCount * 10_000L + item.stats.totalListenMs / 1_000L + effectivePlays
            if (trackScore > acc.bestScore) {
                acc.bestScore = trackScore
                acc.bestTrack = item.track
            }
        }

        val topArtists = artistMap.values
            .sortedWith(
                compareByDescending<ArtistAcc> { it.completeCount }
                    .thenByDescending { it.totalListenMs }
                    .thenByDescending { it.playCount }
            )
            .take(topArtistLimit)
            .map {
                ArtistPlayRank(
                    artist = it.displayName,
                    completeCount = it.completeCount,
                    playCount = it.playCount,
                    totalListenMs = it.totalListenMs,
                    trackCount = it.trackCount,
                    sampleTrack = it.bestTrack
                )
            }

        return topTracks to topArtists
    }
}
