package com.litho.cairn.data.local

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.data.repository.LocalTrackSearch
import java.util.Locale
import kotlin.math.abs

/**
 * Persistent user-created mapping between a local audio track and an online track identity.
 * Stored in SQLite so tracks downloaded from third-party channels (any format / directory)
 * retain their online pairing across MediaStore rescans without requiring audio file writes.
 */
data class LocalOnlineLink(
    val localTrackId: String,
    val filePath: String? = null,
    val onlineTrackId: String,
    val platform: String,
    val sourceTrackId: String,
    val quality: String = "standard",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artworkUri: String? = null,
    val linkedAt: Long = System.currentTimeMillis(),
    // Derived from the linked online track, including for links created before badges existed.
    val isOriginal: Boolean? = null
) {
    fun toCairnOnlineMarker(): CairnOnlineMarker = CairnOnlineMarker(
        platform = platform,
        sourceId = sourceTrackId,
        trackId = onlineTrackId.ifBlank { Track.pluginTrackId(platform, sourceTrackId) },
        quality = quality.ifBlank { "standard" },
        title = title,
        artist = artist,
        album = album,
        manualLink = true,
        artworkUri = artworkUri.orEmpty(),
        isOriginal = isOriginal
    )

    companion object {
        fun create(localTrack: Track, onlineTrack: Track, nowMs: Long = System.currentTimeMillis()): LocalOnlineLink {
            val platform = MusicPlatform.normalizeCode(onlineTrack.platformCode, onlineTrack.extraJson)
                ?: onlineTrack.pluginId?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val quality = CairnOnlineMarker.inferQualityForLocalTrack(localTrack)
            return LocalOnlineLink(
                localTrackId = localTrack.id,
                filePath = localTrack.filePath,
                onlineTrackId = onlineTrack.id.ifBlank { Track.pluginTrackId(platform, onlineTrack.sourceTrackId) },
                platform = platform,
                sourceTrackId = onlineTrack.sourceTrackId.trim(),
                quality = quality,
                title = onlineTrack.title,
                artist = onlineTrack.artist,
                album = onlineTrack.album,
                artworkUri = onlineTrack.artworkUri?.takeIf { it.isNotBlank() },
                linkedAt = nowMs,
                isOriginal = CairnOnlineMarker.parseOriginalFlagFromExtraJson(onlineTrack.extraJson)
            )
        }
    }
}

/** Returns the paired online identity marker embedded in or linked onto a local track. */
fun Track.pairedOnlineMarker(): CairnOnlineMarker? =
    if (isLocal) CairnOnlineMarker.parseExtraJson(extraJson) else null

/** True when this local track is paired with an online track (Cairn download or manual link). */
fun Track.isPairedOnlineLocal(): Boolean = pairedOnlineMarker() != null

/** True when this local track was manually linked by the user via `local_online_links`. */
fun Track.isManuallyLinkedLocal(): Boolean = pairedOnlineMarker()?.manualLink == true

/** Resolves the normalized platform code (`wy`, `tx`, etc.) for online or paired local tracks. */
fun Track.resolvedOnlinePlatformCode(): String? = when {
    isOnline -> MusicPlatform.normalizeCode(platformCode, extraJson)
    else -> pairedOnlineMarker()?.platform?.let { MusicPlatform.normalizeCode(it) ?: it.takeIf(String::isNotBlank) }
}

/**
 * True when this track should render with Cairn's unified online playback style
 * (both streaming online tracks and downloaded/linked local tracks when online mode is active).
 */
fun Track.usesOnlinePlaybackStyle(onlineEnabled: Boolean): Boolean =
    onlineEnabled && (isOnline || isPairedOnlineLocal())

/**
 * Builds the corresponding online [Track] identity for either an online track itself or
 * a downloaded/linked local track (used for quality upgrade, re-download, and online streaming).
 */
fun Track.toOnlineTrackIdentity(): Track? {
    if (isOnline) return this
    val marker = pairedOnlineMarker() ?: return null
    val platform = MusicPlatform.normalizeCode(marker.platform) ?: marker.platform
    if (platform.isBlank() || marker.sourceId.isBlank()) return null
    return Track(
        id = marker.trackId.ifBlank { Track.pluginTrackId(platform, marker.sourceId) },
        sourceType = TrackSourceType.PLUGIN,
        pluginId = platform,
        sourceTrackId = marker.sourceId,
        title = marker.title.ifBlank { title },
        artist = marker.artist.ifBlank { artist },
        album = marker.album.ifBlank { album },
        durationMs = durationMs,
        artworkUri = marker.artworkUri.ifBlank { artworkUri.orEmpty() }.ifBlank { null },
        extraJson = marker.isOriginal?.let { """{"isOriginal":$it}""" }
    )
}

data class LocalLinkCandidate(
    val track: Track,
    val score: Int,
    val isRecommended: Boolean,
    val isCurrentTarget: Boolean,
    val isLinkedElsewhere: Boolean
)

/**
 * Pure-Kotlin matching, ranking, and search-merge helpers for local-to-online track pairing.
 */
object LocalOnlineLinkMatcher {

    /**
     * Merges stored [links] onto scanned/cached [localTracks] so manually linked local tracks
     * carry their [CairnOnlineMarker] across scans. Also detects MediaStore ID reassignments
     * via normalized file path and returns `(oldLocalTrackId -> newLocalTrackId)` migrations.
     */
    fun applyLinksToLocalTracks(
        localTracks: List<Track>,
        links: List<LocalOnlineLink>
    ): Pair<List<Track>, List<Pair<String, String>>> {
        if (localTracks.isEmpty() || links.isEmpty()) return localTracks to emptyList()
        val byId = HashMap<String, LocalOnlineLink>(links.size * 2)
        val byPath = HashMap<String, LocalOnlineLink>(links.size * 2)
        for (link in links) {
            byId[link.localTrackId] = link
            val normPath = normalizePath(link.filePath)
            if (normPath.isNotEmpty()) {
                byPath.putIfAbsent(normPath, link)
            }
        }
        val migrations = ArrayList<Pair<String, String>>()
        val updated = localTracks.map { track ->
            if (!track.isLocal) return@map track
            val matchedById = byId[track.id]
            val matched = matchedById ?: normalizePath(track.filePath).takeIf { it.isNotEmpty() }?.let(byPath::get)
            if (matched == null) {
                track
            } else {
                if (matchedById == null && matched.localTrackId != track.id) {
                    migrations.add(matched.localTrackId to track.id)
                }
                track.copy(extraJson = matched.toCairnOnlineMarker().toExtraJsonWrapper())
            }
        }
        return updated to migrations
    }

    /**
     * Returns true when a paired [localTrack] represents the same online track as [onlineTrack].
     * Checks canonical track ID, normalized `(platform, sourceId)` including alternate LX IDs
     * (`songmid` / `songId` / `hash`), and—only for tracks already paired to that exact platform—
     * exact trimmed title + normalized artist + compatible duration to handle API ID aliases.
     */
    fun matchesOnlineTrack(localTrack: Track, onlineTrack: Track): Boolean {
        if (!localTrack.isLocal || !onlineTrack.isOnline) return false
        val marker = localTrack.pairedOnlineMarker() ?: return false
        return markerMatchesOnlineTrack(marker, localTrack.durationMs, onlineTrack)
    }

    private fun markerMatchesOnlineTrack(
        marker: CairnOnlineMarker,
        localDurationMs: Long,
        onlineTrack: Track
    ): Boolean {
        val markerTrackId = normalizeId(marker.trackId)
        val onlineId = normalizeId(onlineTrack.id)
        if (markerTrackId.isNotEmpty() && markerTrackId == onlineId) return true

        val markerPlatform = MusicPlatform.normalizeCode(marker.platform)
            ?: marker.platform.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
        val onlinePlatform = MusicPlatform.normalizeCode(onlineTrack.platformCode, onlineTrack.extraJson)
            ?: onlineTrack.platformCode?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        if (markerPlatform != null && onlinePlatform != null && markerPlatform == onlinePlatform) {
            val markerSourceId = normalizeId(marker.sourceId)
            if (markerSourceId.isNotEmpty()) {
                val onlineCandidateIds = extractOnlineCandidateSourceIds(onlineTrack)
                if (markerSourceId in onlineCandidateIds) return true
            }
            val markerTitle = normalizeExactTitle(marker.title)
            val onlineTitle = normalizeExactTitle(onlineTrack.title)
            val markerArtist = normalizeMatchText(marker.artist)
            val onlineArtist = normalizeMatchText(onlineTrack.artist)
            if (markerTitle.isNotEmpty() &&
                markerTitle == onlineTitle &&
                markerArtist.isNotEmpty() &&
                markerArtist == onlineArtist
            ) {
                val durationCompatible = localDurationMs <= 0L ||
                    onlineTrack.durationMs <= 0L ||
                    abs(localDurationMs - onlineTrack.durationMs) <= 5_000L
                if (durationCompatible) return true
            }
        }
        return false
    }

    /**
     * Merges local search matches with online search results.
     * Only explicitly paired local tracks (downloaded by Cairn or manually linked) deduplicate
     * against online entries so unlinked third-party local files never hide online results that
     * the user may want to link to.
     *
     * Paired local tracks that matched in [localMatches] stay in their local slot (enriched with
     * missing online display metadata/cover), while paired local tracks matched only via
     * [allLocalTracks] merge in-place at the online result's rank instead of jumping to the top.
     */
    fun mergeSearchResults(
        localMatches: List<Track>,
        allLocalTracks: List<Track>,
        onlineTracks: List<Track>
    ): Pair<List<Track>, Set<String>> {
        if (onlineTracks.isEmpty()) {
            val distinctLocals = localMatches.distinctBy { it.id }
            val pairedIds = distinctLocals.filter { it.isPairedOnlineLocal() }.mapTo(HashSet()) { it.id }
            return distinctLocals to pairedIds
        }

        val allLocals = (localMatches + allLocalTracks).distinctBy { it.id }
        val localByOnlineId = HashMap<String, Track>()
        val localByPlatformSource = HashMap<Pair<String, String>, Track>()
        val localByPlatformTitleArtist = HashMap<Triple<String, String, String>, MutableList<Track>>()

        for (local in allLocals) {
            val marker = local.pairedOnlineMarker() ?: continue
            val normTrackId = normalizeId(marker.trackId)
            if (normTrackId.isNotEmpty()) {
                localByOnlineId.putIfAbsent(normTrackId, local)
            }
            val platform = MusicPlatform.normalizeCode(marker.platform)
                ?: marker.platform.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
            if (platform != null) {
                val normSourceId = normalizeId(marker.sourceId)
                if (normSourceId.isNotEmpty()) {
                    localByPlatformSource.putIfAbsent(platform to normSourceId, local)
                }
                val exactTitle = normalizeExactTitle(marker.title)
                val normArtist = normalizeMatchText(marker.artist)
                if (exactTitle.isNotEmpty() && normArtist.isNotEmpty()) {
                    localByPlatformTitleArtist
                        .getOrPut(Triple(platform, exactTitle, normArtist)) { ArrayList(2) }
                        .add(local)
                }
            }
        }

        val downloadedIds = HashSet<String>()
        val uniqueLocal = LinkedHashMap<String, Track>()
        for (local in localMatches) {
            uniqueLocal.putIfAbsent(local.id, local)
            if (local.isPairedOnlineLocal()) {
                downloadedIds.add(local.id)
            }
        }

        val filteredOnline = ArrayList<Track>(onlineTracks.size)
        val emittedLocalIds = HashSet<String>(uniqueLocal.keys)
        val seenOnlineKeys = HashSet<String>(onlineTracks.size * 2)

        for (online in onlineTracks) {
            val onlineIdKey = normalizeId(online.id)
            val platform = MusicPlatform.normalizeCode(online.platformCode, online.extraJson)
                ?: online.platformCode?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            val candidateSourceIds = extractOnlineCandidateSourceIds(online)

            val matchedLocal = localByOnlineId[onlineIdKey]
                ?: if (platform != null) {
                    candidateSourceIds.firstNotNullOfOrNull { sid -> localByPlatformSource[platform to sid] }
                        ?: run {
                            val exactTitle = normalizeExactTitle(online.title)
                            val normArtist = normalizeMatchText(online.artist)
                            if (exactTitle.isNotEmpty() && normArtist.isNotEmpty()) {
                                localByPlatformTitleArtist[Triple(platform, exactTitle, normArtist)]
                                    ?.firstOrNull { candidate ->
                                        candidate.durationMs <= 0L ||
                                            online.durationMs <= 0L ||
                                            abs(candidate.durationMs - online.durationMs) <= 5_000L
                                    }
                            } else {
                                null
                            }
                        }
                } else {
                    null
                }

            if (matchedLocal != null) {
                downloadedIds.add(matchedLocal.id)
                val enriched = enrichPairedLocalForSearch(matchedLocal, online)
                if (uniqueLocal.containsKey(matchedLocal.id)) {
                    uniqueLocal[matchedLocal.id] = enriched
                } else if (emittedLocalIds.add(matchedLocal.id)) {
                    filteredOnline.add(enriched)
                }
            } else {
                val canonicalOnlineKey = if (platform != null && online.sourceTrackId.isNotBlank()) {
                    "$platform:${normalizeId(online.sourceTrackId)}"
                } else {
                    onlineIdKey
                }
                if (seenOnlineKeys.add(canonicalOnlineKey) && seenOnlineKeys.add("id:$onlineIdKey")) {
                    filteredOnline.add(online)
                }
            }
        }
        return (uniqueLocal.values.toList() + filteredOnline) to downloadedIds
    }

    private fun enrichPairedLocalForSearch(local: Track, online: Track): Track {
        val cleanTitle = if (local.title.isBlank() || local.title == "未知歌曲") online.title else local.title
        val cleanArtist = if (local.artist.isBlank() || local.artist == "未知艺术家") online.artist else local.artist
        val cleanAlbum = if (local.album.isBlank() || local.album == "未知专辑") online.album else local.album
        val cleanDuration = if (local.durationMs <= 0L && online.durationMs > 0L) online.durationMs else local.durationMs
        val cleanArtwork = if (local.artworkUri.isNullOrBlank()) online.artworkUri else local.artworkUri
        // Keep live service flags with the merged track when it moves to the queue or a playlist.
        val original = CairnOnlineMarker.parseOriginalFlagFromExtraJson(online.extraJson)
        val marker = local.pairedOnlineMarker()
        val extra = if (original != null && marker != null && marker.isOriginal != original) {
            marker.copy(isOriginal = original).toExtraJsonWrapper()
        } else local.extraJson
        return if (extra == local.extraJson &&
            cleanTitle == local.title &&
            cleanArtist == local.artist &&
            cleanAlbum == local.album &&
            cleanDuration == local.durationMs &&
            cleanArtwork == local.artworkUri
        ) {
            local
        } else {
            local.copy(
                title = cleanTitle,
                artist = cleanArtist,
                album = cleanAlbum,
                durationMs = cleanDuration,
                artworkUri = cleanArtwork,
                extraJson = extra
            )
        }
    }

    private fun extractOnlineCandidateSourceIds(online: Track): Set<String> {
        val ids = LinkedHashSet<String>(4)
        val primary = normalizeId(online.sourceTrackId)
        if (primary.isNotEmpty()) ids.add(primary)
        val parsedId = Track.parsePluginTrackId(online.id)?.second?.let(::normalizeId)
        if (!parsedId.isNullOrEmpty()) ids.add(parsedId)
        val extra = online.extraJson
        if (!extra.isNullOrBlank()) {
            for (match in EXTRA_ID_FIELD_REGEX.findAll(extra)) {
                val raw = match.groupValues.getOrNull(1)?.let(::normalizeId).orEmpty()
                if (raw.isNotEmpty()) ids.add(raw)
            }
        }
        return ids
    }

    private fun normalizeId(raw: String?): String = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()

    private fun normalizeExactTitle(raw: String?): String =
        raw?.trim()?.lowercase(Locale.ROOT)?.replace(WHITESPACE_REGEX, " ").orEmpty()

    private val EXTRA_ID_FIELD_REGEX = Regex(""""(?:songmid|songId|hash|copyrightId)"\s*:\s*"([^"]+)"""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    /**
     * Filters and ranks [localTracks] as candidates to link onto [onlineTrack].
     */
    fun rankCandidates(
        localTracks: List<Track>,
        onlineTrack: Track,
        query: String = ""
    ): List<LocalLinkCandidate> {
        val localsOnly = localTracks.filter { it.isLocal }
        if (localsOnly.isEmpty()) return emptyList()

        val trimmedQuery = query.trim()
        val pool = if (trimmedQuery.isEmpty()) {
            localsOnly
        } else {
            val bySearch = LocalTrackSearch.search(localsOnly, trimmedQuery)
            val bySearchIds = bySearch.mapTo(HashSet(bySearch.size * 2)) { it.id }
            val queryLower = trimmedQuery.lowercase(Locale.ROOT)
            val byFileName = localsOnly.filter { track ->
                track.id !in bySearchIds &&
                    track.filePath.orEmpty().substringAfterLast('/').substringAfterLast('\\')
                        .lowercase(Locale.ROOT)
                        .contains(queryLower)
            }
            bySearch + byFileName
        }

        val targetPlatform = MusicPlatform.normalizeCode(onlineTrack.platformCode, onlineTrack.extraJson)
        val targetSourceId = onlineTrack.sourceTrackId.trim()
        val normOnlineTitle = normalizeMatchText(onlineTrack.title)
        val normOnlineArtist = normalizeMatchText(onlineTrack.artist)

        return pool.map { local ->
            val marker = local.pairedOnlineMarker()
            val isCurrent = marker != null && (
                marker.trackId == onlineTrack.id ||
                    (targetPlatform != null &&
                        marker.platform.equals(targetPlatform, ignoreCase = true) &&
                        marker.sourceId == targetSourceId &&
                        targetSourceId.isNotEmpty())
                )
            val isElsewhere = marker != null && !isCurrent

            var score = 0
            val normTitle = normalizeMatchText(local.title)
            val normArtist = normalizeMatchText(local.artist)
            val normFile = normalizeMatchText(
                local.filePath.orEmpty()
                    .substringAfterLast('/')
                    .substringAfterLast('\\')
                    .substringBeforeLast('.')
            )

            if (normOnlineTitle.isNotEmpty()) {
                when {
                    normTitle == normOnlineTitle -> score += 120
                    normTitle.contains(normOnlineTitle) || normOnlineTitle.contains(normTitle) && normTitle.length >= 2 -> score += 70
                    normFile.contains(normOnlineTitle) -> score += 65
                }
            }
            if (normOnlineArtist.isNotEmpty() && normArtist.isNotEmpty() && normArtist != "未知艺术家") {
                when {
                    normArtist == normOnlineArtist -> score += 45
                    normArtist.contains(normOnlineArtist) || normOnlineArtist.contains(normArtist) -> score += 20
                }
            }
            if (onlineTrack.durationMs > 0L && local.durationMs > 0L) {
                val diffMs = abs(onlineTrack.durationMs - local.durationMs)
                when {
                    diffMs <= 5_000L -> score += 20
                    diffMs <= 15_000L -> score += 10
                }
            }
            if (isCurrent) score += 500
            if (isElsewhere) score -= 15

            LocalLinkCandidate(
                track = local,
                score = score,
                isRecommended = !isCurrent && score >= 65,
                isCurrentTarget = isCurrent,
                isLinkedElsewhere = isElsewhere
            )
        }.sortedWith(
            compareByDescending<LocalLinkCandidate> { it.isCurrentTarget }
                .thenByDescending { it.score }
                .thenBy { it.track.title.lowercase(Locale.ROOT) }
        )
    }

    private fun normalizePath(path: String?): String =
        path?.trim()?.replace('\\', '/')?.lowercase(Locale.ROOT).orEmpty()

    private fun normalizeMatchText(value: String): String =
        value.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("""[\s\-_·•()（）\[\]【】《》'"`.,!?！？]+"""), "")
}
