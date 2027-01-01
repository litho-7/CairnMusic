package com.litho.cairn.data.repository

import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.local.LocalMediaScanner
import com.litho.cairn.data.local.LocalOnlineLink
import com.litho.cairn.data.local.LocalOnlineLinkMatcher
import com.litho.cairn.data.local.ScanConfig
import com.litho.cairn.data.local.ScanPreferences
import com.litho.cairn.data.local.TrashManager
import com.litho.cairn.data.local.pairedOnlineMarker
import com.litho.cairn.data.model.AlbumGroup
import com.litho.cairn.data.model.ArtistGroup
import com.litho.cairn.data.model.FolderGroup
import com.litho.cairn.data.model.ListeningStatsDetail
import com.litho.cairn.data.model.ListeningStatsFormatter
import com.litho.cairn.data.model.ListeningStatsOverview
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackPlayStats
import com.litho.cairn.data.settings.UserDataBackup
import com.litho.cairn.data.settings.UserDataImportSummary
import com.litho.cairn.diagnostics.CairnLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

class MusicRepository(
    private val db: CairnDatabaseHelper,
    private val scanner: LocalMediaScanner,
    private val scanPreferences: ScanPreferences? = null,
    private val trashManager: TrashManager? = null
) {
    enum class SortOrder {
        TITLE_ASC,
        DATE_ADDED_DESC,
        ARTIST_ASC,
        DURATION_DESC
    }

    private val _sortOrder = MutableStateFlow(SortOrder.TITLE_ASC)
    val sortOrder: StateFlow<SortOrder> = _sortOrder.asStateFlow()

    private var rawLocalTracks: List<Track> = emptyList()

    // Initial empty flows are not a library snapshot. Wait before replacing saved selections.
    private val _libraryReady = MutableStateFlow(false)
    val libraryReady: StateFlow<Boolean> = _libraryReady.asStateFlow()

    private val _localTracks = MutableStateFlow<List<Track>>(emptyList())
    val localTracks: StateFlow<List<Track>> = _localTracks.asStateFlow()

    private val _albums = MutableStateFlow<List<AlbumGroup>>(emptyList())
    val albums: StateFlow<List<AlbumGroup>> = _albums.asStateFlow()

    private val _artists = MutableStateFlow<List<ArtistGroup>>(emptyList())
    val artists: StateFlow<List<ArtistGroup>> = _artists.asStateFlow()

    private val _folders = MutableStateFlow<List<FolderGroup>>(emptyList())
    val folders: StateFlow<List<FolderGroup>> = _folders.asStateFlow()

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    private val _favoriteIds = MutableStateFlow<Set<String>>(emptySet())
    val favoriteIds: StateFlow<Set<String>> = _favoriteIds.asStateFlow()

    private val _statsOverview = MutableStateFlow(ListeningStatsOverview())
    val statsOverview: StateFlow<ListeningStatsOverview> = _statsOverview.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    suspend fun loadCachedLibrary() = withContext(Dispatchers.IO) {
        val rawTracks = db.getLocalTracks().filterNot { track ->
            trashManager?.isTrashed(track.id, track.filePath) == true
        }
        val tracks = mergeStoredLinks(rawTracks)
        publishLocalTracks(tracks)
        refreshPlaylistsLocked()
        _libraryReady.value = true
        CairnLogger.i(TAG, "Loaded cached library tracks=${tracks.size} playlists=${_playlists.value.size}")
    }

    suspend fun scanLocalLibrary(): Int = withContext(Dispatchers.IO) {
        if (_isScanning.value) return@withContext _localTracks.value.size
        _isScanning.value = true
        CairnLogger.breadcrumb("LIBRARY", "Local media scan started")
        try {
            val config = scanPreferences?.config?.value ?: ScanConfig()
            val scanned = scanner.scan(config).filterNot { track ->
                trashManager?.isTrashed(track.id, track.filePath) == true
            }
            val enriched = mergeStoredLinks(scanned)
            db.replaceLocalTracks(enriched)
            publishLocalTracks(enriched)
            refreshPlaylistsLocked()
            CairnLogger.i(TAG, "Local media scan completed count=${enriched.size}")
            enriched.size
        } catch (t: Throwable) {
            CairnLogger.e(TAG, "Local media scan failed", t)
            throw t
        } finally {
            _isScanning.value = false
        }
    }

    private fun mergeStoredLinks(tracks: List<Track>): List<Track> {
        val links = runCatching { db.getLocalOnlineLinks() }.getOrDefault(emptyList())
        if (links.isEmpty()) return tracks
        val (merged, migrations) = LocalOnlineLinkMatcher.applyLinksToLocalTracks(tracks, links)
        for ((oldId, newId) in migrations) {
            runCatching { db.migrateLocalOnlineLinkId(oldId, newId) }
        }
        return merged
    }

    fun moveTrackToTrash(track: Track) {
        val tm = trashManager ?: return
        tm.moveToTrash(track)
        val remaining = rawLocalTracks.filterNot { it.id == track.id }
        publishLocalTracks(remaining)
    }

    suspend fun restoreTrackFromTrash(trackId: String): Boolean = withContext(Dispatchers.IO) {
        val tm = trashManager ?: return@withContext false
        val restored = tm.restore(trackId) ?: return@withContext false
        CairnLogger.i(TAG, "Restored track from trash id=${restored.id}")
        true
    }

    suspend fun restoreAllFromTrash(): Int = withContext(Dispatchers.IO) {
        val tm = trashManager ?: return@withContext 0
        tm.restoreAll()
    }

    suspend fun getTrackById(trackId: String): Track? = withContext(Dispatchers.IO) {
        _localTracks.value.firstOrNull { it.id == trackId } ?: db.getTrackById(trackId)
    }

    fun getOnlinePairingMarker(track: Track): CairnOnlineMarker? {
        CairnOnlineMarker.parseExtraJson(track.extraJson)?.let { return it }
        val filePath = track.filePath ?: return null
        return CairnTrackMetadataTag.readCairnMarker(File(filePath))
    }

    fun findMatchedLocalTrack(onlineTrack: Track): Track? {
        if (!onlineTrack.isOnline) return null
        return _localTracks.value.firstOrNull { local ->
            LocalOnlineLinkMatcher.matchesOnlineTrack(local, onlineTrack)
        }
    }

    suspend fun linkLocalTrackToOnline(localTrack: Track, onlineTrack: Track): Track = withContext(Dispatchers.IO) {
        require(localTrack.isLocal) { "只能将本地歌曲挂接到在线歌曲" }
        require(onlineTrack.isOnline) { "目标必须为在线歌曲" }

        val link = LocalOnlineLink.create(localTrack, onlineTrack)
        db.upsertLocalOnlineLink(link)
        db.upsertTrack(onlineTrack)

        val targetPlatform = MusicPlatform.normalizeCode(link.platform) ?: link.platform
        val updatedLocal = localTrack.copy(extraJson = link.toCairnOnlineMarker().toExtraJsonWrapper())
        val changedTracks = ArrayList<Track>(2)
        val refreshed = rawLocalTracks.map { item ->
            if (item.id == localTrack.id) {
                changedTracks.add(updatedLocal)
                updatedLocal
            } else {
                val existingMarker = item.pairedOnlineMarker()
                val existingPlatform = existingMarker?.platform?.let { MusicPlatform.normalizeCode(it) ?: it }
                val pointedToSameOnline = existingMarker?.manualLink == true && (
                    existingMarker.trackId == link.onlineTrackId ||
                        (existingPlatform.equals(targetPlatform, ignoreCase = true) &&
                            existingMarker.sourceId == link.sourceTrackId &&
                            link.sourceTrackId.isNotEmpty())
                    )
                if (pointedToSameOnline) {
                    val restored = restoreUnlinkedLocalTrack(item)
                    changedTracks.add(restored)
                    restored
                } else {
                    item
                }
            }
        }
        if (changedTracks.none { it.id == updatedLocal.id }) {
            changedTracks.add(updatedLocal)
        }
        db.upsertTracks(changedTracks)
        if (refreshed.isNotEmpty()) {
            publishLocalTracks(refreshed)
        }
        CairnLogger.i(TAG, "Linked local=${localTrack.id} -> online=${onlineTrack.id} (${link.platform})")
        updatedLocal
    }

    suspend fun unlinkLocalTrack(localTrackId: String): Track? = withContext(Dispatchers.IO) {
        db.deleteLocalOnlineLink(localTrackId)
        val existing = rawLocalTracks.firstOrNull { it.id == localTrackId }
            ?: db.getTrackById(localTrackId)
            ?: return@withContext null
        val restored = restoreUnlinkedLocalTrack(existing)
        db.upsertTrack(restored)
        if (rawLocalTracks.isNotEmpty()) {
            val refreshed = rawLocalTracks.map { if (it.id == localTrackId) restored else it }
            publishLocalTracks(refreshed)
        }
        CairnLogger.i(TAG, "Unlinked local=$localTrackId")
        restored
    }

    private fun restoreUnlinkedLocalTrack(track: Track): Track {
        val filePath = track.filePath
        val embeddedExtra = if (!filePath.isNullOrBlank() &&
            (filePath.contains("/Cairn/", ignoreCase = true) ||
                filePath.contains("\\Cairn\\", ignoreCase = true))
        ) {
            runCatching { CairnTrackMetadataTag.readCairnMarker(File(filePath))?.toExtraJsonWrapper() }.getOrNull()
        } else {
            null
        }
        return track.copy(extraJson = embeddedExtra)
    }

    fun isFavoriteTrack(track: Track, favIds: Set<String> = _favoriteIds.value): Boolean {
        if (track.id in favIds) return true
        val pairedOnlineId = track.pairedOnlineMarker()?.trackId
        if (!pairedOnlineId.isNullOrBlank() && pairedOnlineId in favIds) return true
        if (track.isOnline) {
            val matchedLocalId = findMatchedLocalTrack(track)?.id
            if (!matchedLocalId.isNullOrBlank() && matchedLocalId in favIds) return true
        }
        return false
    }

    suspend fun cacheTrack(track: Track) = withContext(Dispatchers.IO) {
        db.upsertTrack(track)
    }

    suspend fun cacheTracks(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        withContext(Dispatchers.IO) {
            db.upsertTracks(tracks)
        }
    }

    fun getTracksByAlbum(albumId: Long): List<Track> =
        _localTracks.value.filter { it.albumId == albumId }

    fun getTracksByArtist(artist: String): List<Track> =
        _localTracks.value.filter { it.artist == artist }

    fun getTracksByFolder(folderPath: String): List<Track> =
        _localTracks.value.filter { it.folderPath == folderPath }

    fun searchLocalTracks(query: String): List<Track> =
        LocalTrackSearch.search(_localTracks.value, query)

    suspend fun createPlaylist(name: String): Long = withContext(Dispatchers.IO) {
        val id = db.createPlaylist(name)
        refreshPlaylistsLocked()
        id
    }

    suspend fun saveAsLocalPlaylist(name: String, tracks: List<Track>): Long = withContext(Dispatchers.IO) {
        val id = db.createPlaylistWithTracks(name, tracks)
        refreshPlaylistsLocked()
        id
    }

    suspend fun deletePlaylist(playlistId: Long) = withContext(Dispatchers.IO) {
        db.deletePlaylist(playlistId)
        refreshPlaylistsLocked()
    }

    suspend fun renamePlaylist(playlistId: Long, newName: String) = withContext(Dispatchers.IO) {
        db.renamePlaylist(playlistId, newName)
        refreshPlaylistsLocked()
    }

    suspend fun addTrackToPlaylist(playlistId: Long, track: Track) = withContext(Dispatchers.IO) {
        db.addTrackToPlaylist(playlistId, track)
        refreshPlaylistsLocked()
    }

    suspend fun removeTrackFromPlaylist(playlistId: Long, trackId: String) = withContext(Dispatchers.IO) {
        db.removeTrackFromPlaylist(playlistId, trackId)
        refreshPlaylistsLocked()
    }

    suspend fun getTracksInPlaylist(playlistId: Long): List<Track> = withContext(Dispatchers.IO) {
        db.getTracksInPlaylist(playlistId).map { track ->
            if (track.isLocal && trashManager?.isTrashed(track.id, track.filePath) == true) {
                track.copy(isUnavailable = true)
            } else track
        }
    }

    suspend fun getTrackPlayStats(trackIds: Collection<String>): Map<String, TrackPlayStats> =
        withContext(Dispatchers.IO) {
            db.getTrackPlayStats(trackIds)
        }

    suspend fun getAllTrackPlayStats(): Map<String, TrackPlayStats> =
        withContext(Dispatchers.IO) {
            db.getAllTrackPlayStats().associateBy { it.trackId }
        }

    suspend fun getAllPlaylistTrackIds(): Set<String> =
        withContext(Dispatchers.IO) {
            db.getAllPlaylistTrackIds()
        }

    suspend fun getRecommendationCandidates(includeOnline: Boolean): List<Track> =
        withContext(Dispatchers.IO) {
            val locals = _localTracks.value
            if (!includeOnline) return@withContext locals
            val cachedOnline = runCatching { db.getCachedOnlineRecommendationTracks() }.getOrDefault(emptyList())
            if (cachedOnline.isEmpty()) return@withContext locals
            val merged = ArrayList<Track>(locals.size + cachedOnline.size)
            val seenIds = HashSet<String>(locals.size + cachedOnline.size)
            for (local in locals) {
                if (seenIds.add(local.id)) {
                    merged.add(local)
                }
            }
            for (online in cachedOnline) {
                if (online.id in seenIds) continue
                if (findMatchedLocalTrack(online) != null) continue
                if (seenIds.add(online.id)) {
                    merged.add(online)
                }
            }
            merged
        }

    suspend fun refreshStatsOverview(): ListeningStatsOverview = withContext(Dispatchers.IO) {
        val overview = runCatching { db.getListeningStatsOverview() }.getOrDefault(ListeningStatsOverview())
        _statsOverview.value = overview
        overview
    }

    suspend fun recordAppOpen() = withContext(Dispatchers.IO) {
        runCatching {
            db.recordAppOpen()
            _statsOverview.value = db.getListeningStatsOverview()
        }
    }

    suspend fun recordFirstListen(trackId: String, startedAtMs: Long) = withContext(Dispatchers.IO) {
        runCatching { db.recordFirstListen(trackId, startedAtMs) }
            .onFailure { CairnLogger.w(TAG, "Failed to record first listen", it) }
    }

    suspend fun recordTrackPlayed(trackId: String) = withContext(Dispatchers.IO) {
        runCatching {
            db.recordTrackPlayed(trackId)
            _statsOverview.value = db.getListeningStatsOverview()
        }
    }

    suspend fun recordTrackComplete(trackId: String) = withContext(Dispatchers.IO) {
        runCatching {
            db.incrementTrackComplete(trackId)
            _statsOverview.value = db.getListeningStatsOverview()
        }
    }

    suspend fun recordListeningDuration(trackId: String, deltaMs: Long) = withContext(Dispatchers.IO) {
        if (deltaMs < 1_500L) return@withContext
        runCatching {
            db.addTrackListenDuration(trackId, deltaMs)
            _statsOverview.value = db.getListeningStatsOverview()
        }
    }

    suspend fun recordTrackSkip(trackId: String) = withContext(Dispatchers.IO) {
        runCatching { db.incrementTrackSkip(trackId) }
    }

    suspend fun loadListeningStatsDetail(): ListeningStatsDetail = withContext(Dispatchers.IO) {
        val overview = db.getListeningStatsOverview()
        _statsOverview.value = overview
        val allStats = db.getAllTrackPlayStats()
        val tracksById = HashMap<String, Track>(_localTracks.value.size + allStats.size)
        for (local in _localTracks.value) {
            tracksById[local.id] = local
        }
        val missingIds = allStats.map { it.trackId }.filter { it !in tracksById }
        if (missingIds.isNotEmpty()) {
            tracksById.putAll(db.getTracksByIds(missingIds))
        }
        val (topTracks, topArtists) = ListeningStatsFormatter.buildRankings(
            statsList = allStats,
            tracksById = tracksById
        )
        ListeningStatsDetail(
            overview = overview,
            topTracks = topTracks,
            topArtists = topArtists
        )
    }

    suspend fun resetListeningStats() = withContext(Dispatchers.IO) {
        db.resetListeningStats()
        _statsOverview.value = db.getListeningStatsOverview()
    }

    suspend fun getCachedTrackLoudness(trackId: String): Pair<Float, Float>? = withContext(Dispatchers.IO) {
        runCatching { db.getCachedTrackLoudness(trackId) }.getOrNull()
    }

    suspend fun saveCachedTrackLoudness(trackId: String, integratedLufs: Float, observedPeak: Float) =
        withContext(Dispatchers.IO) {
            runCatching { db.upsertTrackLoudness(trackId, integratedLufs, observedPeak) }
        }

    suspend fun toggleFavorite(track: Track): Boolean = withContext(Dispatchers.IO) {
        val currentlyFav = isFavoriteTrack(track)
        if (currentlyFav) {
            db.removeTrackFromPlaylist(Playlist.FAVORITES_ID, track.id)
            track.pairedOnlineMarker()?.trackId?.takeIf { it.isNotBlank() && it != track.id }?.let { pairedId ->
                db.removeTrackFromPlaylist(Playlist.FAVORITES_ID, pairedId)
            }
            if (track.isOnline) {
                findMatchedLocalTrack(track)?.id?.takeIf { it != track.id }?.let { localId ->
                    db.removeTrackFromPlaylist(Playlist.FAVORITES_ID, localId)
                }
            }
        } else {
            db.addTrackToPlaylist(Playlist.FAVORITES_ID, track)
        }
        refreshPlaylistsLocked()
        !currentlyFav
    }

    private fun refreshPlaylistsLocked() {
        _playlists.value = db.getPlaylists()
        _favoriteIds.value = db.getFavoriteTrackIds()
    }

    suspend fun exportUserDataBackup(): UserDataBackup = withContext(Dispatchers.IO) {
        db.exportUserDataBackup()
    }

    suspend fun importUserDataBackup(backup: UserDataBackup): UserDataImportSummary = withContext(Dispatchers.IO) {
        val summary = db.importUserDataBackup(backup)
        refreshPlaylistsLocked()
        _statsOverview.value = db.getListeningStatsOverview()
        if (backup.localOnlineLinks.isNotEmpty() && rawLocalTracks.isNotEmpty()) {
            publishLocalTracks(mergeStoredLinks(rawLocalTracks))
        }
        summary
    }

    fun setSortOrder(order: SortOrder) {
        if (_sortOrder.value == order) return
        _sortOrder.value = order
        if (rawLocalTracks.isNotEmpty()) {
            _localTracks.value = sortTracks(rawLocalTracks, order)
        }
    }

    private fun sortTracks(tracks: List<Track>, order: SortOrder): List<Track> {
        if (tracks.size <= 1) return tracks
        return when (order) {
            SortOrder.TITLE_ASC -> tracks.sortedWith { a, b -> a.title.compareTo(b.title, ignoreCase = true) }
            SortOrder.DATE_ADDED_DESC -> tracks.sortedByDescending { it.dateAddedSec }
            SortOrder.ARTIST_ASC -> tracks.sortedWith { a, b -> a.artist.compareTo(b.artist, ignoreCase = true) }
            SortOrder.DURATION_DESC -> tracks.sortedByDescending { it.durationMs }
        }
    }

    private fun publishLocalTracks(tracks: List<Track>) {
        rawLocalTracks = tracks
        _localTracks.value = sortTracks(tracks, _sortOrder.value)

        val albumMap = LinkedHashMap<Pair<Long, String>, MutableList<Track>>(tracks.size / 4 + 4)
        val artistMap = LinkedHashMap<String, MutableList<Track>>(tracks.size / 4 + 4)
        val folderMap = LinkedHashMap<String, MutableList<Track>>(16)

        for (track in tracks) {
            albumMap.getOrPut(track.albumId to track.album) { ArrayList(4) }.add(track)
            artistMap.getOrPut(track.artist) { ArrayList(4) }.add(track)
            val folderKey = track.folderPath.orEmpty().ifBlank { "内部存储" }
            folderMap.getOrPut(folderKey) { ArrayList(8) }.add(track)
        }

        val albumList = ArrayList<AlbumGroup>(albumMap.size)
        for ((key, items) in albumMap) {
            var art: String? = null
            for (item in items) {
                if (!item.artworkUri.isNullOrBlank()) {
                    art = item.artworkUri
                    break
                }
            }
            albumList.add(
                AlbumGroup(
                    albumId = key.first,
                    name = key.second,
                    artist = items[0].artist,
                    trackCount = items.size,
                    artworkUri = art
                )
            )
        }
        albumList.sortWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
        _albums.value = albumList

        val artistList = ArrayList<ArtistGroup>(artistMap.size)
        for ((artist, items) in artistMap) {
            val albumCount = if (items.size <= 1) {
                items.size
            } else {
                val distinctAlbums = HashSet<String>(items.size)
                for (item in items) distinctAlbums.add(item.album)
                distinctAlbums.size
            }
            artistList.add(
                ArtistGroup(
                    name = artist,
                    trackCount = items.size,
                    albumCount = albumCount
                )
            )
        }
        artistList.sortWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
        _artists.value = artistList

        val folderList = ArrayList<FolderGroup>(folderMap.size)
        for ((path, items) in folderMap) {
            val trimmed = path.trimEnd('/', '\\')
            val slash = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
            val displayName = if (slash >= 0 && slash + 1 < trimmed.length) {
                trimmed.substring(slash + 1)
            } else {
                path
            }.ifBlank { path }
            folderList.add(
                FolderGroup(
                    path = path,
                    displayName = displayName,
                    trackCount = items.size
                )
            )
        }
        folderList.sortWith { a, b -> a.displayName.compareTo(b.displayName, ignoreCase = true) }
        _folders.value = folderList
    }

    private companion object {
        const val TAG = "MusicRepository"
    }
}

/** Multi-token local track search with relevance ranking and pinyin matching. */
internal object LocalTrackSearch {
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun search(
        tracks: List<Track>,
        query: String,
        pinyinMatcher: PinyinMatcher = PinyinMatcher.Default
    ): List<Track> {
        val normalized = query.trim().lowercase().replace(WHITESPACE_REGEX, " ")
        if (normalized.isEmpty()) return tracks
        val tokens = normalized.split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return tracks
        val compact = normalized.replace(" ", "")

        return tracks.mapNotNull { track ->
            val pairedMarker = track.pairedOnlineMarker()
            val title = track.title.lowercase()
            val artist = track.artist.lowercase()
            val album = track.album.lowercase()
            val linkedTitle = pairedMarker?.title?.lowercase().orEmpty()
            val linkedArtist = pairedMarker?.artist?.lowercase().orEmpty()
            val linkedAlbum = pairedMarker?.album?.lowercase().orEmpty()
            val fileName = track.filePath
                ?.substringAfterLast('/')
                ?.substringAfterLast('\\')
                ?.lowercase()
                .orEmpty()
            val folderName = track.folderPath
                ?.substringAfterLast('/')
                ?.substringAfterLast('\\')
                ?.lowercase()
                .orEmpty()

            var allDirectMatched = true
            var titlePinyin: PinyinField? = null
            var artistPinyin: PinyinField? = null
            var albumPinyin: PinyinField? = null
            var linkedTitlePinyin: PinyinField? = null
            var linkedArtistPinyin: PinyinField? = null
            var linkedAlbumPinyin: PinyinField? = null
            var fileNamePinyin: PinyinField? = null
            var folderNamePinyin: PinyinField? = null
            var pinyinLoaded = false

            fun ensurePinyinLoaded() {
                if (pinyinLoaded) return
                pinyinLoaded = true
                titlePinyin = pinyinMatcher.fieldFor(title)
                artistPinyin = pinyinMatcher.fieldFor(artist)
                albumPinyin = pinyinMatcher.fieldFor(album)
                if (linkedTitle.isNotEmpty()) linkedTitlePinyin = pinyinMatcher.fieldFor(linkedTitle)
                if (linkedArtist.isNotEmpty()) linkedArtistPinyin = pinyinMatcher.fieldFor(linkedArtist)
                if (linkedAlbum.isNotEmpty()) linkedAlbumPinyin = pinyinMatcher.fieldFor(linkedAlbum)
                fileNamePinyin = pinyinMatcher.fieldFor(fileName)
                folderNamePinyin = pinyinMatcher.fieldFor(folderName)
            }

            val allTokensMatched = tokens.all { token ->
                val directHit = title.contains(token) ||
                    artist.contains(token) ||
                    album.contains(token) ||
                    linkedTitle.contains(token) ||
                    linkedArtist.contains(token) ||
                    linkedAlbum.contains(token) ||
                    fileName.contains(token) ||
                    folderName.contains(token)
                if (directHit) return@all true
                allDirectMatched = false
                ensurePinyinLoaded()
                titlePinyin?.matches(token) == true ||
                    artistPinyin?.matches(token) == true ||
                    albumPinyin?.matches(token) == true ||
                    linkedTitlePinyin?.matches(token) == true ||
                    linkedArtistPinyin?.matches(token) == true ||
                    linkedAlbumPinyin?.matches(token) == true ||
                    fileNamePinyin?.matches(token) == true ||
                    folderNamePinyin?.matches(token) == true
            }
            if (!allTokensMatched) return@mapNotNull null

            val score = if (allDirectMatched) {
                when {
                    title == normalized || linkedTitle == normalized -> 0
                    title.startsWith(normalized) || linkedTitle.startsWith(normalized) -> 10
                    title.contains(normalized) || linkedTitle.contains(normalized) -> 20
                    artist == normalized || linkedArtist == normalized -> 30
                    artist.startsWith(normalized) || linkedArtist.startsWith(normalized) -> 40
                    artist.contains(normalized) || linkedArtist.contains(normalized) -> 50
                    album.contains(normalized) || linkedAlbum.contains(normalized) -> 60
                    tokens.any { title.contains(it) || linkedTitle.contains(it) } -> 70
                    else -> 80
                }
            } else {
                when {
                    titlePinyin?.isExact(compact) == true || linkedTitlePinyin?.isExact(compact) == true -> 100
                    titlePinyin?.isPrefix(compact) == true || linkedTitlePinyin?.isPrefix(compact) == true -> 110
                    titlePinyin?.matches(compact) == true || linkedTitlePinyin?.matches(compact) == true -> 120
                    artistPinyin?.isExact(compact) == true || linkedArtistPinyin?.isExact(compact) == true -> 130
                    artistPinyin?.isPrefix(compact) == true || linkedArtistPinyin?.isPrefix(compact) == true -> 140
                    artistPinyin?.matches(compact) == true || linkedArtistPinyin?.matches(compact) == true -> 150
                    albumPinyin?.matches(compact) == true || linkedAlbumPinyin?.matches(compact) == true -> 160
                    tokens.any { titlePinyin?.matches(it) == true || linkedTitlePinyin?.matches(it) == true } -> 170
                    else -> 180
                }
            }
            ScoredTrack(track = track, score = score, titleKey = title)
        }.sortedWith(compareBy<ScoredTrack> { it.score }.thenBy { it.titleKey })
            .map { it.track }
    }

    private data class ScoredTrack(
        val track: Track,
        val score: Int,
        val titleKey: String
    )
}
