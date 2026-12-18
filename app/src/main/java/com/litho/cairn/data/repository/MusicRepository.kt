package com.litho.cairn.data.repository

import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.local.LocalMediaScanner
import com.litho.cairn.data.model.AlbumGroup
import com.litho.cairn.data.model.ArtistGroup
import com.litho.cairn.data.model.FolderGroup
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.data.model.Track
import com.litho.cairn.diagnostics.CairnLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Single source of truth for local library index, unified playlists (local + online),
 * and quick derived views (albums, artists, folders).
 */
class MusicRepository(
    private val db: CairnDatabaseHelper,
    private val scanner: LocalMediaScanner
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

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    /**
     * Loads cached tracks & playlists directly from SQLite for instant cold-start rendering.
     */
    suspend fun loadCachedLibrary() = withContext(Dispatchers.IO) {
        val tracks = db.getLocalTracks()
        publishLocalTracks(tracks)
        refreshPlaylistsLocked()
        CairnLogger.i(TAG, "Loaded cached library tracks=${tracks.size} playlists=${_playlists.value.size}")
    }

    /**
     * Scans MediaStore on IO dispatcher and incrementally syncs SQLite cache.
     */
    suspend fun scanLocalLibrary(): Int = withContext(Dispatchers.IO) {
        if (_isScanning.value) return@withContext _localTracks.value.size
        _isScanning.value = true
        CairnLogger.breadcrumb("LIBRARY", "Local media scan started")
        try {
            val scanned = scanner.scan()
            db.replaceLocalTracks(scanned)
            publishLocalTracks(scanned)
            refreshPlaylistsLocked()
            CairnLogger.i(TAG, "Local media scan completed count=${scanned.size}")
            scanned.size
        } catch (t: Throwable) {
            CairnLogger.e(TAG, "Local media scan failed", t)
            throw t
        } finally {
            _isScanning.value = false
        }
    }

    suspend fun getTrackById(trackId: String): Track? = withContext(Dispatchers.IO) {
        _localTracks.value.firstOrNull { it.id == trackId } ?: db.getTrackById(trackId)
    }

    fun getOnlinePairingMarker(track: Track): CairnOnlineMarker? {
        CairnOnlineMarker.parseExtraJson(track.extraJson)?.let { return it }
        val filePath = track.filePath ?: return null
        return CairnTrackMetadataTag.readCairnMarker(File(filePath))
    }

    /**
     * Finds a local track that was previously downloaded/tagged from [onlineTrack].
     */
    fun findMatchedLocalTrack(onlineTrack: Track): Track? {
        if (!onlineTrack.isOnline) return null
        val targetId = onlineTrack.id
        val targetPlatform = onlineTrack.platformCode?.lowercase()?.trim().orEmpty()
        val targetSourceId = onlineTrack.sourceTrackId.trim()
        return _localTracks.value.firstOrNull { local ->
            val marker = CairnOnlineMarker.parseExtraJson(local.extraJson) ?: return@firstOrNull false
            marker.trackId == targetId ||
                (marker.platform.equals(targetPlatform, ignoreCase = true) &&
                    marker.sourceId == targetSourceId &&
                    targetSourceId.isNotEmpty())
        }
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

    fun searchLocalTracks(query: String): List<Track> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return _localTracks.value
        return _localTracks.value.filter {
            it.title.contains(trimmed, ignoreCase = true) ||
                it.artist.contains(trimmed, ignoreCase = true) ||
                it.album.contains(trimmed, ignoreCase = true)
        }
    }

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
        db.getTracksInPlaylist(playlistId)
    }

    suspend fun toggleFavorite(track: Track): Boolean = withContext(Dispatchers.IO) {
        val currentlyFav = _favoriteIds.value.contains(track.id)
        if (currentlyFav) {
            db.removeTrackFromPlaylist(Playlist.FAVORITES_ID, track.id)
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

    fun setSortOrder(order: SortOrder) {
        if (_sortOrder.value == order) return
        _sortOrder.value = order
        if (rawLocalTracks.isNotEmpty()) {
            publishLocalTracks(rawLocalTracks)
        }
    }

    private fun publishLocalTracks(tracks: List<Track>) {
        rawLocalTracks = tracks
        val sorted = when (_sortOrder.value) {
            SortOrder.TITLE_ASC -> tracks.sortedBy { it.title.lowercase() }
            SortOrder.DATE_ADDED_DESC -> tracks.sortedByDescending { it.dateAddedSec }
            SortOrder.ARTIST_ASC -> tracks.sortedBy { it.artist.lowercase() }
            SortOrder.DURATION_DESC -> tracks.sortedByDescending { it.durationMs }
        }
        _localTracks.value = sorted

        _albums.value = tracks
            .groupBy { it.albumId to it.album }
            .map { (key, items) ->
                AlbumGroup(
                    albumId = key.first,
                    name = key.second,
                    artist = items.firstOrNull()?.artist.orEmpty(),
                    trackCount = items.size,
                    artworkUri = items.firstOrNull { !it.artworkUri.isNullOrBlank() }?.artworkUri
                )
            }
            .sortedBy { it.name.lowercase() }

        _artists.value = tracks
            .groupBy { it.artist }
            .map { (artist, items) ->
                ArtistGroup(
                    name = artist,
                    trackCount = items.size,
                    albumCount = items.map { it.album }.distinct().size
                )
            }
            .sortedBy { it.name.lowercase() }

        _folders.value = tracks
            .groupBy { it.folderPath.orEmpty().ifBlank { "内部存储" } }
            .map { (path, items) ->
                val displayName = File(path).name.ifBlank { path }
                FolderGroup(
                    path = path,
                    displayName = displayName,
                    trackCount = items.size
                )
            }
            .sortedBy { it.displayName.lowercase() }
    }

    private companion object {
        const val TAG = "MusicRepository"
    }
}
