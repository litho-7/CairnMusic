package com.litho.cairn.ui.home

import android.content.Context
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackPlayStats
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.data.repository.MusicRepository
import com.litho.cairn.player.HomeRecommendationEngine
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** A civil date, independent of the length of the local day at a DST transition. */
internal fun localDay(timeMs: Long, zone: TimeZone = TimeZone.getDefault()): Long =
    TimeUnit.MILLISECONDS.toDays(timeMs + zone.getOffset(timeMs))

internal data class HomeEdition(
    val day: Long,
    val songs: List<Track>,
    val memory: Track?,
    val memoryStats: TrackPlayStats?,
    val album: List<Track>
)

internal data class HomeEditionSnapshot(
    val edition: HomeEdition,
    val localCount: Int
)

/**
 * Persists daily selection IDs for recommendation continuity and a lightweight display snapshot
 * so cold starts can render the previous edition immediately before the SQLite library is ready.
 * Authoritative metadata and playback URIs are reconciled from the current library once ready.
 */
internal class HomeEditionStore(context: Context) {
    private val prefs = context.getSharedPreferences("home_edition", Context.MODE_PRIVATE)

    fun issueNumber(day: Long, firstOpenMs: Long): Long {
        // Freeze the founding date in its original zone. Only an older backup can extend it.
        var start = prefs.getLong("firstDay", day)
        if (firstOpenMs > 0 && firstOpenMs < prefs.getLong("firstOpen", Long.MAX_VALUE)) {
            start = minOf(start, localDay(firstOpenMs))
            prefs.edit().putLong("firstOpen", firstOpenMs).putLong("firstDay", start).apply()
        } else if (!prefs.contains("firstDay")) {
            prefs.edit().putLong("firstDay", day).apply()
        }
        return (day - start).coerceAtLeast(0L) + 1L
    }

    suspend fun prepare(
        repository: MusicRepository,
        online: Boolean,
        day: Long,
        refresh: Boolean
    ): HomeEdition {
        val candidates = repository.getRecommendationCandidates(online)
        val sameDay = prefs.getLong("day", -1L) == day
        val previous = readIds("songs")
        val savedMemory = prefs.getString("memory", null).takeIf { sameDay }
        val retained = if (sameDay && !refresh) {
            val byId = candidates.filter { it.id in previous }.associateBy { it.id }
            previous.mapNotNull(byId::get)
        } else emptyList()

        val needsPicks = retained.size < minOf(LIMIT, candidates.size)
        val stats = if (needsPicks) repository.getAllTrackPlayStats() else {
            repository.getTrackPlayStats(listOfNotNull(savedMemory))
        }
        val songs = if (needsPicks) {
            val picks = HomeRecommendationEngine.recommend(
                candidates = candidates,
                statsMap = stats,
                favoriteIds = repository.favoriteIds.value,
                playlistTrackIds = repository.getAllPlaylistTrackIds(),
                limit = LIMIT,
                recentShownIds = (previous + readIds("prior")).toSet()
            )
            // Keep the engine's selection. A tiny library can yield the same lead twice.
            val ordered = (retained + picks).distinctBy { it.id }.take(LIMIT)
            if (retained.isEmpty() && ordered.size > 1 && ordered.first().id == previous.firstOrNull()) {
                ordered.drop(1) + ordered.first()
            } else ordered
        } else retained

        val memory = savedMemory?.let { id -> candidates.firstOrNull { it.id == id } }
            ?.takeIf { it.id in stats && it !in songs }
            ?: if (needsPicks) findMemory(candidates, stats, day, songs) else null
        return HomeEdition(
            day = day,
            songs = songs,
            memory = memory,
            memoryStats = memory?.let { stats[it.id] },
            album = selectAlbum(repository, day, sameDay)
        )
    }

    private fun findMemory(
        candidates: List<Track>,
        stats: Map<String, TrackPlayStats>,
        day: Long,
        songs: List<Track>
    ): Track? {
        val zone = TimeZone.getDefault()
        return candidates.asSequence().filter { track ->
            val record = stats[track.id] ?: return@filter false
            record.lastPlayedAtMs > 0L && (record.completeCount > 0 || record.totalListenMs > 0) &&
                day - localDay(record.lastPlayedAtMs, zone) >= 3 && track !in songs
        }.minByOrNull { stats.getValue(it.id).lastPlayedAtMs }
    }

    private fun selectAlbum(repository: MusicRepository, day: Long, sameDay: Boolean): List<Track> {
        val albums = repository.albums.value.filter {
            it.trackCount > 1 && it.name.isNotBlank() && it.name != "未知专辑" && it.name != "<unknown>"
        }
        if (albums.isEmpty()) return emptyList()
        val savedAlbum = prefs.getLong("album", -1L)
        val selected = albums.firstOrNull { sameDay && it.albumId == savedAlbum }
            ?: albums[(day % albums.size).toInt()]
        return repository.getTracksByAlbum(selected.albumId).filter { it.album == selected.name }
    }

    // Commit only after the caller has checked that the load is still current.
    fun save(edition: HomeEdition, localCount: Int = 0) {
        if (edition.songs.isEmpty()) {
            prefs.edit().remove(KEY_SNAPSHOT).apply()
            return
        }
        val ids = edition.songs.map { it.id }
        val old = readIds("songs")
        val snapshotJson = runCatching { encodeSnapshot(HomeEditionSnapshot(edition, localCount)).toString() }.getOrNull()
        prefs.edit().apply {
            if (old != ids) putString("prior", JSONArray(old).toString())
            putString("songs", JSONArray(ids).toString())
            putLong("day", edition.day)
            putString("memory", edition.memory?.id)
            putLong("album", edition.album.firstOrNull()?.albumId ?: -1L)
            if (snapshotJson != null) putString(KEY_SNAPSHOT, snapshotJson)
        }.apply()
    }

    fun loadSnapshot(): HomeEditionSnapshot? {
        val raw = prefs.getString(KEY_SNAPSHOT, null) ?: return null
        return runCatching { decodeSnapshot(JSONObject(raw)) }.getOrNull()
            ?.takeIf { it.edition.songs.isNotEmpty() }
    }

    private fun readIds(key: String): List<String> {
        val ids = JSONArray(prefs.getString(key, "[]"))
        return List(ids.length()) { ids.getString(it) }
    }

    internal companion object {
        const val LIMIT = 8
        private const val KEY_SNAPSHOT = "snapshot"

        internal fun encodeSnapshot(snapshot: HomeEditionSnapshot): JSONObject = JSONObject().apply {
            val edition = snapshot.edition
            put("day", edition.day)
            put("localCount", snapshot.localCount)
            put("songs", JSONArray().apply { edition.songs.forEach { put(encodeTrack(it)) } })
            edition.memory?.let { put("memory", encodeTrack(it)) }
            edition.memoryStats?.let { put("memoryStats", encodeStats(it)) }
            put("album", JSONArray().apply { edition.album.forEach { put(encodeTrack(it)) } })
        }

        internal fun decodeSnapshot(json: JSONObject): HomeEditionSnapshot {
            val songsArray = json.optJSONArray("songs") ?: JSONArray()
            val songs = List(songsArray.length()) { decodeTrack(songsArray.getJSONObject(it)) }
            val albumArray = json.optJSONArray("album") ?: JSONArray()
            val album = List(albumArray.length()) { decodeTrack(albumArray.getJSONObject(it)) }
            val memory = json.optJSONObject("memory")?.let(::decodeTrack)
            val memoryStats = json.optJSONObject("memoryStats")?.let(::decodeStats)
            return HomeEditionSnapshot(
                edition = HomeEdition(
                    day = json.getLong("day"),
                    songs = songs,
                    memory = memory,
                    memoryStats = memoryStats,
                    album = album
                ),
                localCount = json.optInt("localCount", 0)
            )
        }

        private fun encodeTrack(track: Track): JSONObject = JSONObject().apply {
            put("id", track.id)
            put("sourceType", track.sourceType.value)
            putNullable("pluginId", track.pluginId)
            put("sourceTrackId", track.sourceTrackId)
            put("title", track.title)
            put("artist", track.artist)
            put("album", track.album)
            put("albumId", track.albumId)
            put("durationMs", track.durationMs)
            putNullable("filePath", track.filePath)
            putNullable("folderPath", track.folderPath)
            putNullable("contentUri", track.contentUri)
            putNullable("artworkUri", track.artworkUri)
            put("bitrateKbps", track.bitrateKbps)
            putNullable("mimeType", track.mimeType)
            putNullable("extraJson", track.extraJson)
            put("dateAddedSec", track.dateAddedSec)
            put("isUnavailable", track.isUnavailable)
        }

        private fun decodeTrack(json: JSONObject): Track = Track(
            id = json.getString("id"),
            sourceType = TrackSourceType.fromValue(json.optInt("sourceType", 0)),
            pluginId = json.optNullableString("pluginId"),
            sourceTrackId = json.optString("sourceTrackId", ""),
            title = json.optString("title", ""),
            artist = json.optString("artist", ""),
            album = json.optString("album", ""),
            albumId = json.optLong("albumId", 0L),
            durationMs = json.optLong("durationMs", 0L),
            filePath = json.optNullableString("filePath"),
            folderPath = json.optNullableString("folderPath"),
            contentUri = json.optNullableString("contentUri"),
            artworkUri = json.optNullableString("artworkUri"),
            bitrateKbps = json.optInt("bitrateKbps", 0),
            mimeType = json.optNullableString("mimeType"),
            extraJson = json.optNullableString("extraJson"),
            dateAddedSec = json.optLong("dateAddedSec", 0L),
            isUnavailable = json.optBoolean("isUnavailable", false)
        )

        private fun encodeStats(stats: TrackPlayStats): JSONObject = JSONObject().apply {
            put("trackId", stats.trackId)
            put("completeCount", stats.completeCount)
            put("skipCount", stats.skipCount)
            put("lastPlayedAtMs", stats.lastPlayedAtMs)
            put("playCount", stats.playCount)
            put("totalListenMs", stats.totalListenMs)
            put("firstListenAtMs", stats.firstListenAtMs)
        }

        private fun decodeStats(json: JSONObject): TrackPlayStats = TrackPlayStats(
            trackId = json.getString("trackId"),
            completeCount = json.optInt("completeCount", 0),
            skipCount = json.optInt("skipCount", 0),
            lastPlayedAtMs = json.optLong("lastPlayedAtMs", 0L),
            playCount = json.optInt("playCount", 0),
            totalListenMs = json.optLong("totalListenMs", 0L),
            firstListenAtMs = json.optLong("firstListenAtMs", 0L)
        )

        private fun JSONObject.putNullable(key: String, value: String?) {
            if (value != null) put(key, value)
        }

        private fun JSONObject.optNullableString(key: String): String? =
            if (has(key) && !isNull(key)) getString(key) else null
    }
}
