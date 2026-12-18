package com.litho.cairn.player

import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackPlayStats
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.random.Random

/**
 * Pure local personalized shuffle generator backed by listening history,
 * favorites, recency cooldown, and two user-controlled preference axes.
 */
object PersonalizedShuffleEngine {

    private const val MIN_WEIGHT = 0.08
    private const val COOLDOWN_WINDOW_MS = 2L * 60L * 60L * 1000L // 2 hours
    private const val FAST_COOLDOWN_MS = 25L * 60L * 1000L // 25 minutes
    private const val MAX_FULL_QUADRATIC_SIZE = 320
    private const val WINDOW_SAMPLE_SIZE = 64

    fun generateOrder(
        queue: List<Track>,
        anchorIndex: Int,
        preference: ShufflePreference,
        favoriteIds: Set<String>,
        statsMap: Map<String, TrackPlayStats>,
        nowMs: Long = System.currentTimeMillis(),
        random: Random = Random.Default
    ): IntArray {
        val n = queue.size
        if (n <= 1) return IntArray(n) { it }

        val clampedPref = preference.clamped()
        val f = clampedPref.familiarity.toDouble()
        val s = clampedPref.similarity.toDouble()

        val maxComplete = statsMap.values.maxOfOrNull { it.completeCount }?.coerceAtLeast(1) ?: 1
        val logDenom = ln(1.0 + maxComplete.toDouble()).coerceAtLeast(1.0)

        val baseWeights = DoubleArray(n) { idx ->
            val track = queue[idx]
            val stats = statsMap[track.id]
            val complete = stats?.completeCount ?: 0
            val skips = stats?.skipCount ?: 0
            val lastPlayed = stats?.lastPlayedAtMs ?: 0L

            val completeTerm = (ln(1.0 + complete.toDouble()) / logDenom).coerceIn(0.0, 1.0)
            val favBonus = if (track.id in favoriteIds) 0.45 else 0.0
            val skipRatio = skips.toDouble() / (1.0 + complete.toDouble() + skips.toDouble())
            val familiarityScore = (0.60 * completeTerm + favBonus - 0.35 * skipRatio).coerceIn(0.0, 1.0)

            val freqFactor = if (f >= 0.0) {
                1.0 + f * (2.6 * familiarityScore - 0.55)
            } else {
                val noveltyScore = 1.0 - familiarityScore
                1.0 + (-f) * (2.6 * noveltyScore - 0.55)
            }.coerceAtLeast(0.18)

            // Soft suppression for tracks that are frequently skipped.
            val skipFactor = (1.0 - 0.45 * skipRatio).coerceAtLeast(0.45)

            // Recency cooldown avoids repeating just-played tracks too soon.
            val recencyFactor = if (lastPlayed > 0L && nowMs > lastPlayed) {
                val ageMs = nowMs - lastPlayed
                when {
                    ageMs < FAST_COOLDOWN_MS -> 0.28 + 0.32 * (ageMs.toDouble() / FAST_COOLDOWN_MS)
                    ageMs < COOLDOWN_WINDOW_MS -> {
                        val ratio = (ageMs - FAST_COOLDOWN_MS).toDouble() / (COOLDOWN_WINDOW_MS - FAST_COOLDOWN_MS)
                        0.60 + 0.40 * ratio
                    }
                    else -> 1.0
                }
            } else {
                1.0
            }

            (freqFactor * skipFactor * recencyFactor).coerceAtLeast(MIN_WEIGHT)
        }

        val normalizedArtists = Array(n) { queue[it].artist.trim().lowercase() }
        val normalizedAlbums = Array(n) { queue[it].album.trim().lowercase() }
        val normalizedFolders = Array(n) { queue[it].folderPath?.trim()?.lowercase().orEmpty() }
        val artistTokens = Array(n) { extractArtistTokens(normalizedArtists[it]) }

        val remaining = IntArray(n) { it }
        var remainingCount = n
        val result = IntArray(n)
        var outPos = 0

        val hasAnchor = anchorIndex in 0 until n
        if (hasAnchor) {
            result[outPos++] = anchorIndex
            remaining[anchorIndex] = remaining[--remainingCount]
        } else {
            val firstSlot = pickWeightedSlot(remaining, remainingCount, baseWeights, null, s, queue, normalizedArtists, normalizedAlbums, normalizedFolders, artistTokens, random)
            result[outPos++] = remaining[firstSlot]
            remaining[firstSlot] = remaining[--remainingCount]
        }

        while (remainingCount > 0) {
            val prevIdx = result[outPos - 1]
            val slot = if (n <= MAX_FULL_QUADRATIC_SIZE || remainingCount <= WINDOW_SAMPLE_SIZE) {
                pickWeightedSlot(
                    remaining, remainingCount, baseWeights, prevIdx, s,
                    queue, normalizedArtists, normalizedAlbums, normalizedFolders, artistTokens, random
                )
            } else {
                pickWindowedWeightedSlot(
                    remaining, remainingCount, baseWeights, prevIdx, s,
                    queue, normalizedArtists, normalizedAlbums, normalizedFolders, artistTokens, random
                )
            }
            result[outPos++] = remaining[slot]
            remaining[slot] = remaining[--remainingCount]
        }

        return result
    }

    fun describePreference(preference: ShufflePreference): String {
        val pref = preference.clamped()
        val fStep = kotlin.math.round(pref.familiarity * 2f).toInt().coerceIn(-2, 2)
        val sStep = kotlin.math.round(pref.similarity * 2f).toInt().coerceIn(-2, 2)
        val horiz = when {
            fStep > 0 -> "常听 +$fStep"
            fStep < 0 -> "极少 +${-fStep}"
            else -> null
        }
        val vert = when {
            sStep > 0 -> "相似 +$sStep"
            sStep < 0 -> "跳跃 +${-sStep}"
            else -> null
        }
        return when {
            horiz == null && vert == null -> "均衡"
            horiz != null && vert == null -> horiz
            horiz == null && vert != null -> vert
            else -> "$horiz · $vert"
        }
    }

    private fun pickWeightedSlot(
        remaining: IntArray,
        remainingCount: Int,
        baseWeights: DoubleArray,
        prevIdx: Int?,
        similarityAxis: Double,
        queue: List<Track>,
        artists: Array<String>,
        albums: Array<String>,
        folders: Array<String>,
        artistTokens: Array<Set<String>>,
        random: Random
    ): Int {
        if (remainingCount == 1) return 0
        var total = 0.0
        val weights = DoubleArray(remainingCount)
        for (slot in 0 until remainingCount) {
            val idx = remaining[slot]
            val w = computeStepWeight(
                baseWeights[idx], prevIdx, idx, similarityAxis,
                queue, artists, albums, folders, artistTokens
            )
            weights[slot] = w
            total += w
        }
        if (total <= 0.0) return random.nextInt(remainingCount)
        var target = random.nextDouble() * total
        for (slot in 0 until remainingCount) {
            target -= weights[slot]
            if (target <= 0.0) return slot
        }
        return remainingCount - 1
    }

    private fun pickWindowedWeightedSlot(
        remaining: IntArray,
        remainingCount: Int,
        baseWeights: DoubleArray,
        prevIdx: Int,
        similarityAxis: Double,
        queue: List<Track>,
        artists: Array<String>,
        albums: Array<String>,
        folders: Array<String>,
        artistTokens: Array<Set<String>>,
        random: Random
    ): Int {
        val sampleCount = WINDOW_SAMPLE_SIZE.coerceAtMost(remainingCount)
        val sampledSlots = IntArray(sampleCount)
        val weights = DoubleArray(sampleCount)
        var total = 0.0
        for (i in 0 until sampleCount) {
            val slot = random.nextInt(remainingCount)
            sampledSlots[i] = slot
            val idx = remaining[slot]
            val w = computeStepWeight(
                baseWeights[idx], prevIdx, idx, similarityAxis,
                queue, artists, albums, folders, artistTokens
            )
            weights[i] = w
            total += w
        }
        if (total <= 0.0) return sampledSlots[0]
        var target = random.nextDouble() * total
        for (i in 0 until sampleCount) {
            target -= weights[i]
            if (target <= 0.0) return sampledSlots[i]
        }
        return sampledSlots[sampleCount - 1]
    }

    private fun computeStepWeight(
        baseWeight: Double,
        prevIdx: Int?,
        candidateIdx: Int,
        similarityAxis: Double,
        queue: List<Track>,
        artists: Array<String>,
        albums: Array<String>,
        folders: Array<String>,
        artistTokens: Array<Set<String>>
    ): Double {
        if (prevIdx == null) return baseWeight
        val sim = computeSimilarity(prevIdx, candidateIdx, queue, artists, albums, folders, artistTokens)
        val styleFactor = if (similarityAxis >= 0.0) {
            val neutral = 1.0 - similarityAxis
            val similarBoost = 0.22 + 2.6 * sim
            neutral * defaultScatter(prevIdx, candidateIdx, artists, albums) + similarityAxis * similarBoost
        } else {
            val jump = -similarityAxis
            val neutral = 1.0 - jump
            val jumpBoost = 0.20 + 2.4 * (1.0 - sim)
            neutral * defaultScatter(prevIdx, candidateIdx, artists, albums) + jump * jumpBoost
        }.coerceAtLeast(0.10)
        return (baseWeight * styleFactor).coerceAtLeast(MIN_WEIGHT)
    }

    private fun defaultScatter(
        prevIdx: Int,
        candidateIdx: Int,
        artists: Array<String>,
        albums: Array<String>
    ): Double {
        val prevArtist = artists[prevIdx]
        val candArtist = artists[candidateIdx]
        if (prevArtist.isNotEmpty() && prevArtist == candArtist) {
            val prevAlbum = albums[prevIdx]
            val candAlbum = albums[candidateIdx]
            return if (prevAlbum.isNotEmpty() && prevAlbum == candAlbum) 0.40 else 0.58
        }
        return 1.0
    }

    private fun computeSimilarity(
        prevIdx: Int,
        candidateIdx: Int,
        queue: List<Track>,
        artists: Array<String>,
        albums: Array<String>,
        folders: Array<String>,
        artistTokens: Array<Set<String>>
    ): Double {
        var score = 0.0
        val prevArtist = artists[prevIdx]
        val candArtist = artists[candidateIdx]
        if (prevArtist.isNotEmpty() && prevArtist == candArtist) {
            score += 0.48
        } else if (artistTokens[prevIdx].isNotEmpty() && artistTokens[candidateIdx].isNotEmpty()) {
            val overlap = artistTokens[prevIdx].intersect(artistTokens[candidateIdx]).size
            if (overlap > 0) score += 0.30
        }

        val prevAlbum = albums[prevIdx]
        val candAlbum = albums[candidateIdx]
        if (prevAlbum.isNotEmpty() && prevAlbum == candAlbum) {
            score += 0.28
        }

        val prevFolder = folders[prevIdx]
        val candFolder = folders[candidateIdx]
        if (prevFolder.isNotEmpty() && prevFolder == candFolder) {
            score += 0.12
        }

        val prevDur = queue[prevIdx].durationMs
        val candDur = queue[candidateIdx].durationMs
        if (prevDur > 0L && candDur > 0L) {
            val diffSec = abs(prevDur - candDur) / 1000.0
            score += 0.12 * exp(-diffSec / 75.0)
        }

        return score.coerceIn(0.0, 1.0)
    }

    private fun extractArtistTokens(normalizedArtist: String): Set<String> {
        if (normalizedArtist.isEmpty()) return emptySet()
        return normalizedArtist
            .split('/', '&', ',', '、', ';', '；', '×')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }
}
