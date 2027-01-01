package com.litho.cairn.ui.home

import android.content.Context
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackPlayStats
import com.litho.cairn.data.repository.MusicRepository
import com.litho.cairn.player.HomeRecommendationEngine
import org.json.JSONArray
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

/** Store only IDs. Metadata and playback URIs always come from the current library. */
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
    fun save(edition: HomeEdition) {
        if (edition.songs.isEmpty()) return
        val ids = edition.songs.map { it.id }
        val old = readIds("songs")
        prefs.edit().apply {
            if (old != ids) putString("prior", JSONArray(old).toString())
            putString("songs", JSONArray(ids).toString())
            putLong("day", edition.day)
            putString("memory", edition.memory?.id)
            putLong("album", edition.album.firstOrNull()?.albumId ?: -1L)
        }.apply()
    }

    private fun readIds(key: String): List<String> {
        val ids = JSONArray(prefs.getString(key, "[]"))
        return List(ids.length()) { ids.getString(it) }
    }

    private companion object {
        const val LIMIT = 8
    }
}
