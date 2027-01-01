package com.litho.cairn.ui.common

import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.isPairedOnlineLocal
import com.litho.cairn.data.local.resolvedOnlinePlatformCode
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track

enum class TrackTagKind {
    DOWNLOADED,
    SOURCE,
    ORIGINAL,
    RESOLVING
}

data class TrackTag(
    val kind: TrackTagKind,
    val label: String
)

data class SearchTrackDisplayTags(
    val isDownloaded: Boolean,
    val sourceLabel: String?,
    val isOriginal: Boolean,
    val isResolving: Boolean = false
) {
    fun toOrderedTags(): List<TrackTag> = buildList(4) {
        if (isResolving) {
            add(TrackTag(TrackTagKind.RESOLVING, "解析中…"))
            return@buildList
        }
        if (isDownloaded) {
            add(TrackTag(TrackTagKind.DOWNLOADED, "已下载"))
        }
        if (!sourceLabel.isNullOrBlank()) {
            add(TrackTag(TrackTagKind.SOURCE, sourceLabel))
        }
        if (isOriginal) {
            add(TrackTag(TrackTagKind.ORIGINAL, "原唱"))
        }
    }
}

/**
 * Unified tag resolution logic for track list surfaces (search results, playlists, charts).
 * Original-version (`原唱`) badges are strictly driven by explicit metadata service flags
 * (`isOriginal` / `original` / `originCoverType` / `isCover`) rather than hardcoded heuristics.
 */
object TrackTagResolver {

    fun parseExplicitOriginalFlag(extraJson: String?): Boolean? =
        CairnOnlineMarker.parseOriginalFlagFromExtraJson(extraJson)

    fun resolveBatchTags(
        tracks: List<Track>,
        downloadedTrackIds: Set<String>,
        onlineEnabled: Boolean,
        explicitOriginalOverrides: Map<String, Boolean> = emptyMap()
    ): Map<String, SearchTrackDisplayTags> = tracks.associate { track ->
        track.id to resolveTags(track, downloadedTrackIds, onlineEnabled, explicitOriginalOverrides[track.id])
    }

    fun resolveTags(
        track: Track,
        downloadedTrackIds: Set<String>,
        onlineEnabled: Boolean,
        explicitOriginal: Boolean? = null
    ): SearchTrackDisplayTags {
        val paired = onlineEnabled && track.isPairedOnlineLocal()
        val online = onlineEnabled && (track.isOnline || paired)
        return SearchTrackDisplayTags(
            isDownloaded = onlineEnabled && (track.id in downloadedTrackIds || paired),
            sourceLabel = if (online) MusicPlatform.displayName(track.resolvedOnlinePlatformCode()) else null,
            isOriginal = online && (explicitOriginal ?: parseExplicitOriginalFlag(track.extraJson)) == true
        )
    }

    fun formatArtistSubtitle(track: Track): String {
        val artist = track.artist.trim().ifBlank { "未知艺术家" }
        val album = track.album.trim()
        return if (album.isNotEmpty() && album != "未知专辑") {
            "$artist - $album"
        } else {
            artist
        }
    }
}
