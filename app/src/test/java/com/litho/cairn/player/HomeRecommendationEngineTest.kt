package com.litho.cairn.player

import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackPlayStats
import com.litho.cairn.data.model.TrackSourceType
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRecommendationEngineTest {

    private fun localTrack(id: String, artist: String, addedSec: Long = 100L) = Track(
        id = "local:$id",
        sourceType = TrackSourceType.LOCAL,
        sourceTrackId = id,
        title = "Track $id",
        artist = artist,
        album = "Album $id",
        dateAddedSec = addedSec
    )

    private fun onlineTrack(id: String, artist: String) = Track(
        id = "plugin:wy:$id",
        sourceType = TrackSourceType.PLUGIN,
        pluginId = "wy",
        sourceTrackId = id,
        title = "Online $id",
        artist = artist,
        album = "Online Album"
    )

    @Test
    fun `enforces artist diversity when enough distinct artists exist`() {
        val candidates = buildList {
            for (i in 1..6) add(localTrack("a$i", "Same Artist"))
            for (i in 1..10) add(localTrack("u$i", "Artist $i"))
        }
        val stats = candidates.associate { t ->
            t.id to TrackPlayStats(
                trackId = t.id,
                completeCount = if (t.artist == "Same Artist") 10 else 1,
                lastPlayedAtMs = 1_000L
            )
        }

        val result = HomeRecommendationEngine.recommend(
            candidates = candidates,
            statsMap = stats,
            favoriteIds = candidates.filter { it.artist == "Same Artist" }.map { it.id }.toSet(),
            limit = 8,
            nowMs = 10L * 24L * 3600L * 1000L,
            random = Random(42)
        )

        assertEquals(8, result.size)
        val sameArtistCount = result.count { it.artist == "Same Artist" }
        assertEquals(1, sameArtistCount)
        assertEquals(8, result.map { it.artist }.distinct().size)
    }

    @Test
    fun `suppresses heavily skipped tracks and favors favorites and rediscovery`() {
        val nowMs = 30L * 24L * 3600L * 1000L
        val favOld = onlineTrack("fav1", "Fav Artist")
        val skipped = localTrack("skip1", "Skip Artist")
        val others = (1..12).map { localTrack("o$it", "Other $it") }
        val candidates = listOf(favOld, skipped) + others

        val stats = mapOf(
            favOld.id to TrackPlayStats(
                trackId = favOld.id,
                completeCount = 12,
                playCount = 12,
                totalListenMs = 2_400_000L,
                lastPlayedAtMs = nowMs - 14L * 24L * 3600L * 1000L
            ),
            skipped.id to TrackPlayStats(
                trackId = skipped.id,
                completeCount = 0,
                skipCount = 10,
                lastPlayedAtMs = nowMs - 5L * 60L * 1000L
            )
        )

        var favHits = 0
        var skipHits = 0
        val trials = 40
        for (seed in 0 until trials) {
            val recs = HomeRecommendationEngine.recommend(
                candidates = candidates,
                statsMap = stats,
                favoriteIds = setOf(favOld.id),
                limit = 6,
                nowMs = nowMs,
                random = Random(seed)
            )
            if (recs.any { it.id == favOld.id }) favHits++
            if (recs.any { it.id == skipped.id }) skipHits++
        }

        assertTrue("Expected favorite rediscovery track ($favHits/$trials) to appear far more often than skipped ($skipHits/$trials)", favHits > skipHits * 2)
    }

    @Test
    fun `rotates away from recently shown recommendations on refresh`() {
        val candidates = (1..20).map { localTrack("t$it", "Artist $it") }
        val firstBatch = HomeRecommendationEngine.recommend(
            candidates = candidates,
            statsMap = emptyMap(),
            favoriteIds = emptySet(),
            limit = 8,
            random = Random(7)
        )
        val secondBatch = HomeRecommendationEngine.recommend(
            candidates = candidates,
            statsMap = emptyMap(),
            favoriteIds = emptySet(),
            limit = 8,
            recentShownIds = firstBatch.map { it.id }.toSet(),
            random = Random(8)
        )
        val overlap = firstBatch.map { it.id }.toSet().intersect(secondBatch.map { it.id }.toSet()).size
        assertTrue("Expected refresh batch to mostly rotate (overlap=$overlap)", overlap <= 3)
    }
}
