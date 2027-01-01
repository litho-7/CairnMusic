package com.litho.cairn.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ListeningStatsFormatterTest {

    @Test
    fun `compact and detailed duration formatters produce clean strings`() {
        assertEquals("0m", ListeningStatsFormatter.formatCompactDuration(0L))
        assertEquals("42m", ListeningStatsFormatter.formatCompactDuration(42 * 60_000L))
        assertEquals("1.5h", ListeningStatsFormatter.formatCompactDuration(90 * 60_000L))
        assertEquals("2h", ListeningStatsFormatter.formatCompactDuration(120 * 60_000L))

        assertEquals("0 分钟", ListeningStatsFormatter.formatDetailedDuration(0L))
        assertEquals("不到 1 分钟", ListeningStatsFormatter.formatDetailedDuration(25_000L))
        assertEquals("18 分钟", ListeningStatsFormatter.formatDetailedDuration(18 * 60_000L))
        assertEquals("2 小时", ListeningStatsFormatter.formatDetailedDuration(120 * 60_000L))
        assertEquals("1 小时 25 分钟", ListeningStatsFormatter.formatDetailedDuration(85 * 60_000L))
    }

    @Test
    fun `rankings order top tracks and aggregate top artists cleanly`() {
        val t1 = Track(id = "local:1", sourceType = TrackSourceType.LOCAL, sourceTrackId = "1", title = "A", artist = "Artist One", album = "X")
        val t2 = Track(id = "local:2", sourceType = TrackSourceType.LOCAL, sourceTrackId = "2", title = "B", artist = "Artist One", album = "Y")
        val t3 = Track(id = "plugin:wy:3", sourceType = TrackSourceType.PLUGIN, pluginId = "wy", sourceTrackId = "3", title = "C", artist = "Artist Two", album = "Z")
        val stats = listOf(
            TrackPlayStats("local:1", completeCount = 4, playCount = 5, totalListenMs = 600_000L),
            TrackPlayStats("local:2", completeCount = 3, playCount = 3, totalListenMs = 500_000L),
            TrackPlayStats("plugin:wy:3", completeCount = 6, playCount = 7, totalListenMs = 900_000L)
        )
        val (topTracks, topArtists) = ListeningStatsFormatter.buildRankings(
            statsList = stats,
            tracksById = mapOf(t1.id to t1, t2.id to t2, t3.id to t3)
        )
        assertEquals(listOf("plugin:wy:3", "local:1", "local:2"), topTracks.map { it.track.id })
        assertEquals(listOf("Artist One", "Artist Two"), topArtists.map { it.artist })
        assertEquals(7, topArtists[0].completeCount)
        assertEquals(2, topArtists[0].trackCount)
        assertEquals(6, topArtists[1].completeCount)
    }
}
