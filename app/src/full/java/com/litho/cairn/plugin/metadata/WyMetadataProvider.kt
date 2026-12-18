package com.litho.cairn.plugin.metadata

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.Track
import com.litho.cairn.plugin.MiniJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/**
 * Native metadata provider for NetEase Cloud Music (`wy`).
 */
class WyMetadataProvider(
    private val httpClient: OkHttpClient
) : PlatformMetadataProvider {

    override val platformCode: String = MusicPlatform.WY
    override val displayName: String = MusicPlatform.displayName(MusicPlatform.WY)

    override suspend fun search(keyword: String, page: Int, limit: Int): List<Track> = withContext(Dispatchers.IO) {
        val offset = ((page.coerceAtLeast(1) - 1) * limit).toString()
        val formBody = FormBody.Builder()
            .add("s", keyword)
            .add("type", "1")
            .add("offset", offset)
            .add("limit", limit.toString())
            .add("total", "true")
            .build()

        val primaryReq = Request.Builder()
            .url("https://music.163.com/api/cloudsearch/pc")
            .header("Referer", REFERER)
            .header("User-Agent", USER_AGENT)
            .header("Cookie", "os=pc; appver=2.9.7")
            .post(formBody)
            .build()

        val primaryBody = executeText(primaryReq)
        val primaryTracks = parseSearchResponse(primaryBody)
        if (primaryTracks.isNotEmpty()) return@withContext primaryTracks

        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val fallbackReq = Request.Builder()
            .url("https://music.163.com/api/search/get/web?s=$encoded&type=1&offset=$offset&limit=$limit&total=true")
            .header("Referer", REFERER)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        parseSearchResponse(executeText(fallbackReq))
    }

    override suspend fun getLyrics(track: Track): PluginLyricResult? = withContext(Dispatchers.IO) {
        val songId = track.sourceTrackId.trim().removePrefix("wy_")
        if (songId.isEmpty()) return@withContext null

        val primaryReq = Request.Builder()
            .url("https://music.163.com/api/song/lyric?os=pc&id=$songId&lv=-1&kv=-1&tv=-1&rv=-1&yv=-1")
            .header("Referer", REFERER)
            .header("User-Agent", USER_AGENT)
            .header("Cookie", "os=pc; appver=2.9.7")
            .get()
            .build()
        val primary = runCatching { parseLyricResponse(executeText(primaryReq)) }.getOrNull()
        if (primary != null) return@withContext primary

        val fallbackReq = Request.Builder()
            .url("https://interface.music.163.com/api/song/lyric?os=pc&id=$songId&lv=-1&kv=-1&tv=-1&yv=-1")
            .header("Referer", REFERER)
            .header("User-Agent", USER_AGENT)
            .header("Cookie", "os=pc; appver=2.9.7")
            .get()
            .build()
        runCatching { parseLyricResponse(executeText(fallbackReq)) }.getOrNull()
    }

    override suspend fun getCharts(): List<PluginChart> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://music.163.com/api/toplist")
            .header("Referer", REFERER)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        val parsed = runCatching { parseToplistResponse(executeText(req)) }.getOrDefault(emptyList())
        if (parsed.isNotEmpty()) parsed else fallbackCharts()
    }

    override suspend fun getChartDetail(chart: PluginChart): List<Track> = withContext(Dispatchers.IO) {
        if (chart.tracks.isNotEmpty()) return@withContext chart.tracks
        fetchPlaylistTracks(chart.id)?.tracks.orEmpty()
    }

    override fun matchPlaylistUrl(urlOrId: String): String? {
        val trimmed = urlOrId.trim()
        if (trimmed.startsWith("wy:", ignoreCase = true)) {
            return trimmed.substringAfter(':').trim().takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
        }
        if (trimmed.contains("163.com", ignoreCase = true) || trimmed.contains("163cn", ignoreCase = true)) {
            val match = PLAYLIST_URL_REGEX.find(trimmed)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    override suspend fun importPlaylist(playlistId: String): PluginPlaylist? = withContext(Dispatchers.IO) {
        val cleanId = playlistId.trim()
        if (cleanId.isEmpty() || !cleanId.all(Char::isDigit)) return@withContext null
        fetchPlaylistTracks(cleanId)
    }

    private fun fetchPlaylistTracks(playlistId: String): PluginPlaylist? {
        val v6Req = Request.Builder()
            .url("https://music.163.com/api/v6/playlist/detail?id=$playlistId&n=200")
            .header("Referer", REFERER)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        val v6Body = runCatching { executeText(v6Req) }.getOrNull()
        val parsedV6 = v6Body?.let(::parsePlaylistDetailResponse)
        val v6TrackIds = v6Body?.let(::extractPlaylistTrackIds).orEmpty()

        val basePlaylist = if (parsedV6 != null && parsedV6.tracks.isNotEmpty()) {
            parsedV6
        } else {
            val legacyReq = Request.Builder()
                .url("https://music.163.com/api/playlist/detail?id=$playlistId")
                .header("Referer", REFERER)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val legacyBody = runCatching { executeText(legacyReq) }.getOrNull()
            legacyBody?.let(::parsePlaylistDetailResponse) ?: parsedV6
        } ?: return null

        val targetIds = v6TrackIds.take(MAX_HYDRATE_TRACKS)
        if (targetIds.size <= basePlaylist.tracks.size) {
            return basePlaylist
        }

        val existingById = basePlaylist.tracks.associateBy { it.sourceTrackId }
        val missingIds = targetIds.filter { it !in existingById }
        if (missingIds.isEmpty()) return basePlaylist

        val fetchedExtra = LinkedHashMap<String, Track>(missingIds.size)
        for (chunk in missingIds.chunked(DETAIL_BATCH_SIZE)) {
            val cParam = MiniJson.encode(chunk.map { linkedMapOf("id" to it) })
            val formBody = FormBody.Builder()
                .add("c", cParam)
                .build()
            val detailReq = Request.Builder()
                .url("https://music.163.com/api/v3/song/detail")
                .header("Referer", REFERER)
                .header("User-Agent", USER_AGENT)
                .post(formBody)
                .build()
            val detailBody = runCatching { executeText(detailReq) }.getOrNull() ?: continue
            for (track in parseSongDetailResponse(detailBody)) {
                fetchedExtra[track.sourceTrackId] = track
            }
        }

        val mergedTracks = targetIds.mapNotNull { id -> existingById[id] ?: fetchedExtra[id] }
        return if (mergedTracks.size > basePlaylist.tracks.size) {
            basePlaylist.copy(tracks = mergedTracks)
        } else {
            basePlaylist
        }
    }

    private fun executeText(request: Request): String {
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}")
            }
            return NativeMetadataUtils.readCappedBody(response)
        }
    }

    private fun fallbackCharts(): List<PluginChart> = listOf(
        PluginChart(id = "19723756", title = "飙升榜", platform = MusicPlatform.WY, platformName = displayName, description = "每天更新"),
        PluginChart(id = "3779629", title = "新歌榜", platform = MusicPlatform.WY, platformName = displayName, description = "每天更新"),
        PluginChart(id = "3778678", title = "热歌榜", platform = MusicPlatform.WY, platformName = displayName, description = "每周四更新"),
        PluginChart(id = "2884035", title = "原创榜", platform = MusicPlatform.WY, platformName = displayName, description = "每周四更新")
    )

    companion object {
        private const val REFERER = "https://music.163.com/"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val MAX_HYDRATE_TRACKS = 200
        private const val DETAIL_BATCH_SIZE = 100
        private val PLAYLIST_URL_REGEX = Regex("""(?:id=|/playlist/)(\d+)""")

        fun extractPlaylistTrackIds(rawJson: String): List<String> {
            val root = MiniJson.parseObject(rawJson) ?: return emptyList()
            val playlist = root.obj("playlist") ?: root.obj("result") ?: return emptyList()
            val trackIds = playlist.arr("trackIds") ?: return emptyList()
            val out = ArrayList<String>(trackIds.size)
            for (i in 0 until trackIds.size) {
                val id = trackIds.obj(i)?.str("id")?.trim().orEmpty()
                if (id.isNotEmpty()) out.add(id)
            }
            return out
        }

        fun parseSongDetailResponse(rawJson: String): List<Track> {
            val root = MiniJson.parseObject(rawJson) ?: return emptyList()
            val songs = root.arr("songs") ?: return emptyList()
            return parseSongArray(songs)
        }

        fun parseSearchResponse(rawJson: String): List<Track> {
            val root = MiniJson.parseObject(rawJson) ?: return emptyList()
            val result = root.obj("result") ?: return emptyList()
            val songs = result.arr("songs") ?: return emptyList()
            return parseSongArray(songs)
        }

        fun parseLyricResponse(rawJson: String): PluginLyricResult? {
            val root = MiniJson.parseObject(rawJson) ?: return null
            val lrc = root.obj("lrc")?.str("lyric")?.takeIf { it.isNotBlank() }
            val tlyric = root.obj("tlyric")?.str("lyric")?.takeIf { it.isNotBlank() }
            val verbatim = root.obj("yrc")?.str("lyric")?.takeIf { it.isNotBlank() }
            if (lrc == null && tlyric == null && verbatim == null) return null
            return PluginLyricResult(lrc = lrc, tlyric = tlyric, verbatim = verbatim)
        }

        fun parseToplistResponse(rawJson: String, maxCharts: Int = 6): List<PluginChart> {
            val root = MiniJson.parseObject(rawJson) ?: return emptyList()
            val list = root.arr("list") ?: return emptyList()
            val platformName = MusicPlatform.displayName(MusicPlatform.WY)
            val charts = ArrayList<PluginChart>(minOf(list.size, maxCharts))
            for (i in 0 until list.size) {
                if (charts.size >= maxCharts) break
                val item = list.obj(i) ?: continue
                val id = item.str("id")?.trim().orEmpty()
                val title = item.str("name")?.trim().orEmpty()
                if (id.isEmpty() || title.isEmpty()) continue
                val cover = NativeMetadataUtils.validateArtworkUrl(item.str("coverImgUrl"))
                val desc = item.str("updateFrequency")?.takeIf { it.isNotBlank() }
                    ?: item.str("description")?.takeIf { it.isNotBlank() }
                charts.add(
                    PluginChart(
                        id = id,
                        title = title,
                        platform = MusicPlatform.WY,
                        platformName = platformName,
                        coverUrl = cover,
                        description = desc
                    )
                )
            }
            return charts
        }

        fun parsePlaylistDetailResponse(rawJson: String): PluginPlaylist? {
            val root = MiniJson.parseObject(rawJson) ?: return null
            val playlist = root.obj("playlist") ?: root.obj("result") ?: return null
            val id = playlist.str("id")?.trim().orEmpty()
            val title = playlist.str("name")?.trim().orEmpty()
            if (id.isEmpty() || title.isEmpty()) return null
            val cover = NativeMetadataUtils.validateArtworkUrl(playlist.str("coverImgUrl"))
            val creator = playlist.obj("creator")?.str("nickname")?.takeIf { it.isNotBlank() }
            val desc = playlist.str("description")?.takeIf { it.isNotBlank() }
            val rawTracks = playlist.arr("tracks")
            val tracks = if (rawTracks != null) parseSongArray(rawTracks) else emptyList()
            val count = playlist.int("trackCount") ?: tracks.size
            return PluginPlaylist(
                id = id,
                title = title,
                platform = MusicPlatform.WY,
                platformName = MusicPlatform.displayName(MusicPlatform.WY),
                coverUrl = cover,
                trackCount = if (count > 0) count else tracks.size,
                creator = creator,
                description = desc,
                tracks = tracks
            )
        }

        private fun parseSongArray(songs: MiniJson.JsonArr): List<Track> {
            val out = ArrayList<Track>(songs.size)
            for (i in 0 until songs.size) {
                val item = songs.obj(i) ?: continue
                val id = item.str("id")?.trim().orEmpty()
                if (id.isEmpty()) continue
                val title = item.str("name")?.trim().orEmpty()
                val artistsArr = item.arr("ar") ?: item.arr("artists")
                val artist = buildString {
                    if (artistsArr != null) {
                        for (j in 0 until artistsArr.size) {
                            val name = artistsArr.obj(j)?.str("name")?.trim().orEmpty()
                            if (name.isNotEmpty()) {
                                if (isNotEmpty()) append(" / ")
                                append(name)
                            }
                        }
                    }
                }
                val albumObj = item.obj("al") ?: item.obj("album")
                val album = albumObj?.str("name")?.trim().orEmpty()
                val albumId = albumObj?.str("id")?.trim().orEmpty()
                val pic = albumObj?.str("picUrl")
                val durationMs = item.long("dt") ?: item.long("duration") ?: 0L

                val qualities = buildList {
                    add("128k")
                    if (item.obj("h") != null || item.obj("hMusic") != null) add("320k")
                    if (item.obj("sq") != null) add("flac")
                    if (item.obj("hr") != null) add("flac24bit")
                }.ifEmpty { listOf("128k", "320k", "flac") }

                out.add(
                    NativeMetadataUtils.buildStandardLxTrack(
                        platform = MusicPlatform.WY,
                        songmid = id,
                        title = title,
                        artist = artist,
                        album = album,
                        albumId = albumId,
                        durationMs = durationMs,
                        artworkUrl = pic,
                        songId = id,
                        qualities = qualities
                    )
                )
            }
            return out
        }
    }
}
