package com.litho.cairn.player

import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackPlayStats
import java.util.Locale
import kotlin.math.ln
import kotlin.random.Random

/**
 * Smart multi-bucket home recommendation engine combining local tracks and cached online
 * favorites/playlist/history tracks with weighted familiarity, rediscovery, artist-affinity,
 * exploration slots, skip suppression, recency cooldown, and artist diversity.
 */
object HomeRecommendationEngine {

    private const val FAST_COOLDOWN_MS = 30L * 60L * 1000L // 30 minutes
    private const val MEDIUM_COOLDOWN_MS = 3L * 60L * 60L * 1000L // 3 hours
    private const val SOFT_COOLDOWN_MS = 12L * 60L * 60L * 1000L // 12 hours
    private const val REDISCOVERY_MIN_AGE_MS = 3L * 24L * 60L * 60L * 1000L // 3 days
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val RECENT_ADDED_WINDOW_SEC = 30L * 24L * 60L * 60L

    private enum class Bucket {
        FAMILIAR,
        REDISCOVERY,
        ARTIST_AFFINITY,
        EXPLORE
    }

    private val DEFAULT_SLOT_PLAN = listOf(
        Bucket.FAMILIAR,
        Bucket.REDISCOVERY,
        Bucket.EXPLORE,
        Bucket.FAMILIAR,
        Bucket.ARTIST_AFFINITY,
        Bucket.REDISCOVERY,
        Bucket.FAMILIAR,
        Bucket.EXPLORE
    )

    fun recommend(
        candidates: List<Track>,
        statsMap: Map<String, TrackPlayStats>,
        favoriteIds: Set<String>,
        playlistTrackIds: Set<String> = emptySet(),
        limit: Int = 8,
        nowMs: Long = System.currentTimeMillis(),
        recentShownIds: Set<String> = emptySet(),
        random: Random = Random.Default
    ): List<Track> {
        if (candidates.isEmpty() || limit <= 0) return emptyList()
        if (candidates.size <= limit) {
            return candidates.shuffled(random)
        }

        val uniqueCandidates = ArrayList<Track>(candidates.size)
        val seenTrackIds = HashSet<String>(candidates.size)
        for (track in candidates) {
            if (seenTrackIds.add(track.id)) {
                uniqueCandidates.add(track)
            }
        }
        if (uniqueCandidates.size <= limit) {
            return uniqueCandidates.shuffled(random)
        }

        val maxComplete = statsMap.values.maxOfOrNull { it.completeCount }?.coerceAtLeast(1) ?: 1
        val logCompleteDenom = ln(1.0 + maxComplete.toDouble()).coerceAtLeast(1.0)
        val nowSec = nowMs / 1_000L

        val artistKeys = HashMap<String, String>(uniqueCandidates.size)
        val artistAffinity = HashMap<String, Double>()
        for (track in uniqueCandidates) {
            val artistKey = normalizeArtistKey(track.artist)
            artistKeys[track.id] = artistKey
            if (artistKey.isEmpty()) continue
            val stats = statsMap[track.id]
            val completes = stats?.completeCount ?: 0
            val listenHours = (stats?.totalListenMs ?: 0L) / 3_600_000.0
            val isFav = track.id in favoriteIds
            val contribution = (if (isFav) 1.8 else 0.0) +
                ln(1.0 + completes.toDouble()) +
                listenHours.coerceAtMost(2.0)
            if (contribution > 0.0) {
                artistAffinity[artistKey] = (artistAffinity[artistKey] ?: 0.0) + contribution
            }
        }

        val familiarPool = ArrayList<Pair<Track, Double>>()
        val rediscoveryPool = ArrayList<Pair<Track, Double>>()
        val affinityPool = ArrayList<Pair<Track, Double>>()
        val explorePool = ArrayList<Pair<Track, Double>>()
        val fallbackPool = ArrayList<Pair<Track, Double>>(uniqueCandidates.size)

        for (track in uniqueCandidates) {
            val stats = statsMap[track.id]
            val completes = stats?.completeCount ?: 0
            val plays = maxOf(stats?.playCount ?: 0, completes)
            val skips = stats?.skipCount ?: 0
            val lastPlayed = stats?.lastPlayedAtMs ?: 0L
            val listenMs = stats?.totalListenMs ?: 0L
            val isFav = track.id in favoriteIds
            val inPlaylist = track.id in playlistTrackIds
            val artistKey = artistKeys[track.id].orEmpty()
            val affinity = if (artistKey.isNotEmpty()) artistAffinity[artistKey] ?: 0.0 else 0.0

            val skipRatio = skips.toDouble() / (1.0 + completes.toDouble() + skips.toDouble())
            val skipFactor = if (skips >= 3 && skipRatio > 0.6) {
                0.15
            } else {
                (1.0 - 0.60 * skipRatio).coerceAtLeast(0.25)
            }

            val recencyFactor = if (lastPlayed > 0L && nowMs > lastPlayed) {
                val ageMs = nowMs - lastPlayed
                when {
                    ageMs < FAST_COOLDOWN_MS -> 0.18
                    ageMs < MEDIUM_COOLDOWN_MS -> {
                        val t = (ageMs - FAST_COOLDOWN_MS).toDouble() / (MEDIUM_COOLDOWN_MS - FAST_COOLDOWN_MS)
                        0.22 + 0.56 * t
                    }
                    ageMs < SOFT_COOLDOWN_MS -> {
                        val t = (ageMs - MEDIUM_COOLDOWN_MS).toDouble() / (SOFT_COOLDOWN_MS - MEDIUM_COOLDOWN_MS)
                        0.78 + 0.22 * t
                    }
                    else -> 1.0
                }
            } else {
                1.0
            }

            val refreshFactor = if (track.id in recentShownIds) 0.12 else 1.0
            val commonFactor = (skipFactor * recencyFactor * refreshFactor).coerceAtLeast(0.02)

            val completeNorm = (ln(1.0 + completes.toDouble()) / logCompleteDenom).coerceIn(0.0, 1.0)
            val listenBonus = ln(1.0 + listenMs / 60_000.0).coerceAtMost(2.5) * 0.22
            val favBonus = if (isFav) 1.25 else 0.0
            val playlistBonus = if (inPlaylist) 0.45 else 0.0

            val fallbackWeight = (0.65 + completeNorm + favBonus * 0.5 + playlistBonus * 0.5) * commonFactor
            fallbackPool.add(track to fallbackWeight)

            if (completes >= 1 || isFav || inPlaylist) {
                val w = (0.45 + 1.65 * completeNorm + favBonus + playlistBonus + listenBonus) * commonFactor
                familiarPool.add(track to w)
            }

            val ageMs = if (lastPlayed > 0L && nowMs > lastPlayed) nowMs - lastPlayed else 0L
            if ((completes >= 1 || isFav) && ageMs >= REDISCOVERY_MIN_AGE_MS) {
                val ageDays = (ageMs.toDouble() / DAY_MS).coerceAtMost(90.0)
                val nostalgiaBoost = 1.0 + ln(1.0 + ageDays / 3.0)
                val w = (0.6 + completeNorm + favBonus * 0.7) * nostalgiaBoost * commonFactor
                rediscoveryPool.add(track to w)
            }

            if (completes <= 1 && affinity >= 0.8) {
                val w = (0.5 + ln(1.0 + affinity)) * commonFactor
                affinityPool.add(track to w)
            }

            if (completes == 0 || plays <= 1) {
                val freshnessBoost = if (track.dateAddedSec > 0L && nowSec > track.dateAddedSec) {
                    val addedAgeSec = nowSec - track.dateAddedSec
                    if (addedAgeSec <= RECENT_ADDED_WINDOW_SEC) {
                        1.0 + 0.65 * (1.0 - addedAgeSec.toDouble() / RECENT_ADDED_WINDOW_SEC)
                    } else {
                        1.0
                    }
                } else {
                    1.0
                }
                val noveltyBoost = if (plays == 0) 1.25 else 0.85
                val w = freshnessBoost * noveltyBoost * commonFactor
                explorePool.add(track to w)
            }
        }

        val pools = mapOf(
            Bucket.FAMILIAR to familiarPool,
            Bucket.REDISCOVERY to rediscoveryPool,
            Bucket.ARTIST_AFFINITY to affinityPool,
            Bucket.EXPLORE to explorePool
        )

        val picked = ArrayList<Track>(limit)
        val pickedIds = HashSet<String>(limit * 2)
        val pickedArtists = HashSet<String>(limit * 2)

        fun pickFromPool(
            pool: List<Pair<Track, Double>>,
            enforceUniqueArtist: Boolean
        ): Track? {
            var total = 0.0
            val eligible = ArrayList<Pair<Track, Double>>()
            for (entry in pool) {
                val track = entry.first
                if (track.id in pickedIds) continue
                if (enforceUniqueArtist) {
                    val artistKey = artistKeys[track.id].orEmpty()
                    if (artistKey.isNotEmpty() && artistKey in pickedArtists) continue
                }
                val w = entry.second.coerceAtLeast(0.01)
                eligible.add(track to w)
                total += w
            }
            if (eligible.isEmpty() || total <= 0.0) return null
            var target = random.nextDouble() * total
            for ((track, w) in eligible) {
                target -= w
                if (target <= 0.0) return track
            }
            return eligible.last().first
        }

        fun accept(track: Track) {
            picked.add(track)
            pickedIds.add(track.id)
            val artistKey = artistKeys[track.id].orEmpty()
            if (artistKey.isNotEmpty()) {
                pickedArtists.add(artistKey)
            }
        }

        for (slotIdx in 0 until limit) {
            val bucket = DEFAULT_SLOT_PLAN[slotIdx % DEFAULT_SLOT_PLAN.size]
            val chosen = pickFromPool(pools[bucket].orEmpty(), enforceUniqueArtist = true)
                ?: pickFromPool(fallbackPool, enforceUniqueArtist = true)
                ?: pickFromPool(pools[bucket].orEmpty(), enforceUniqueArtist = false)
                ?: pickFromPool(fallbackPool, enforceUniqueArtist = false)
            if (chosen != null) {
                accept(chosen)
            } else {
                break
            }
        }

        return picked
    }

    private fun normalizeArtistKey(artist: String): String {
        val trimmed = artist.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty() || trimmed == "未知艺术家" || trimmed == "unknown") return ""
        return trimmed.substringBefore('/').substringBefore('&').substringBefore(',').trim()
    }
}
