package com.litho.cairn.plugin.metadata

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.Track
import com.litho.cairn.plugin.MiniJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Native metadata provider for QQ Music (`tx`).
 */
class TxMetadataProvider(
    private val httpClient: OkHttpClient
) : PlatformMetadataProvider {

    override val platformCode: String = MusicPlatform.TX
    override val displayName: String = MusicPlatform.displayName(MusicPlatform.TX)

    override suspend fun search(keyword: String, page: Int, limit: Int): List<Track> = withContext(Dispatchers.IO) {
        val payload = MiniJson.encode(
            linkedMapOf(
                "comm" to linkedMapOf("ct" to "19", "cv" to "1859", "uin" to "0"),
                "req" to linkedMapOf(
                    "method" to "DoSearchForQQMusicDesktop",
                    "module" to "music.search.SearchCgiService",
                    "param" to linkedMapOf(
                        "grp" to 1,
                        "num_per_page" to limit,
                        "page_num" to page.coerceAtLeast(1),
                        "query" to keyword,
                        "search_type" to 0
                    )
                )
            )
        )
        val req = Request.Builder()
            .url("https://u.y.qq.com/cgi-bin/musicu.fcg")
            .header("Referer", REFERER)
            .header("Origin", "https://y.qq.com")
            .header("User-Agent", USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        parseSearchResponse(executeText(req))
    }

    override suspend fun getLyrics(track: Track): PluginLyricResult? = withContext(Dispatchers.IO) {
        val songmid = track.sourceTrackId.trim().removePrefix("tx_")
        if (songmid.isEmpty()) return@withContext null
        val req = Request.Builder()
            .url("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$songmid&g_tk=5381&format=json&inCharset=utf8&outCharset=utf-8&nobase64=0")
            .header("Referer", REFERER)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        parseLyricResponse(executeText(req))
    }

    override suspend fun getCharts(): List<PluginChart> {
        return listOf(
            PluginChart(id = "4", title = "流行指数榜", platform = MusicPlatform.TX, platformName = displayName, description = "QQ音乐官方榜"),
            PluginChart(id = "26", title = "热歌榜", platform = MusicPlatform.TX, platformName = displayName, description = "QQ音乐官方榜"),
            PluginChart(id = "27", title = "新歌榜", platform = MusicPlatform.TX, platformName = displayName, description = "QQ音乐官方榜"),
            PluginChart(id = "62", title = "飙升榜", platform = MusicPlatform.TX, platformName = displayName, description = "QQ音乐官方榜")
        )
    }

    override suspend fun getChartDetail(chart: PluginChart): List<Track> = withContext(Dispatchers.IO) {
        if (chart.tracks.isNotEmpty()) return@withContext chart.tracks
        val topId = chart.id.toIntOrNull() ?: return@withContext emptyList()
        val payload = MiniJson.encode(
            linkedMapOf(
                "detail" to linkedMapOf(
                    "module" to "musicToplist.ToplistInfoServer",
                    "method" to "GetDetail",
                    "param" to linkedMapOf(
                        "topId" to topId,
                        "offset" to 0,
                        "num" to 100
                    )
                ),
                "comm" to linkedMapOf("ct" to 24, "cv" to 0)
            )
        )
        val req = Request.Builder()
            .url("https://u.y.qq.com/cgi-bin/musicu.fcg")
            .header("Referer", REFERER)
            .header("User-Agent", USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        parseChartDetailResponse(executeText(req))
    }

    override fun matchPlaylistUrl(urlOrId: String): String? {
        val trimmed = urlOrId.trim()
        if (trimmed.startsWith("tx:", ignoreCase = true)) {
            return trimmed.substringAfter(':').trim().takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
        }
        if (trimmed.contains("qq.com", ignoreCase = true)) {
            val match = PLAYLIST_URL_REGEX.find(trimmed)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    override suspend fun importPlaylist(playlistId: String): PluginPlaylist? = withContext(Dispatchers.IO) {
        val cleanId = playlistId.trim()
        if (cleanId.isEmpty() || !cleanId.all(Char::isDigit)) return@withContext null
        val req = Request.Builder()
            .url("https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?type=1&json=1&utf8=1&onlysong=0&new_format=1&disstid=$cleanId&format=json")
            .header("Referer", REFERER)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        parsePlaylistResponse(executeText(req))
    }

    private fun executeText(request: Request): String {
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}")
            }
            return NativeMetadataUtils.readCappedBody(response)
        }
    }

    companion object {
        private const val REFERER = "https://y.qq.com/"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val PLAYLIST_URL_REGEX = Regex("""(?:playlist/|details\?id=|disstid=)(\d+)""")

        fun parseSearchResponse(rawJson: String): List<Track> {
            val root = MiniJson.parseObject(rawJson) ?: return emptyList()
            val list = root.obj("req")
                ?.obj("data")
                ?.obj("body")
                ?.obj("song")
                ?.arr("list")
                ?: return emptyList()
            return parseSongInfoArray(list)
        }

        fun parseChartDetailResponse(rawJson: String): List<Track> {
            val root = MiniJson.parseObject(rawJson) ?: return emptyList()
            val data = root.obj("detail")?.obj("data") ?: return emptyList()
            val songInfoList = data.arr("songInfoList")
            if (songInfoList != null) {
                return parseSongInfoArray(songInfoList)
            }
            return emptyList()
        }

        fun parseLyricResponse(rawJson: String): PluginLyricResult? {
            val cleaned = unwrapJsonp(rawJson)
            val root = MiniJson.parseObject(cleaned) ?: return null
            val rawLrc = root.str("lyric")?.takeIf { it.isNotBlank() }
            val rawTrans = root.str("trans")?.takeIf { it.isNotBlank() }
            val rawQrc = (root.str("qrc") ?: root.str("yrc") ?: root.str("verbatim"))?.takeIf { it.isNotBlank() }
            val lrc = rawLrc?.let { decodeIfBase64(it) }?.takeIf { it.isNotBlank() }
            val tlyric = rawTrans?.let { decodeIfBase64(it) }?.takeIf { it.isNotBlank() }
            val verbatim = rawQrc?.let { decodeIfBase64(it) }?.takeIf { it.isNotBlank() }
            if (lrc == null && tlyric == null && verbatim == null) return null
            return PluginLyricResult(lrc = lrc, tlyric = tlyric, verbatim = verbatim)
        }

        fun parsePlaylistResponse(rawJson: String): PluginPlaylist? {
            val cleaned = unwrapJsonp(rawJson)
            val root = MiniJson.parseObject(cleaned) ?: return null
            val cdlist = root.arr("cdlist") ?: return null
            val cd = cdlist.obj(0) ?: return null
            val id = cd.str("disstid")?.trim().orEmpty()
            val title = NativeMetadataUtils.unescapeHtml(cd.str("dissname")?.trim().orEmpty())
            if (id.isEmpty() || title.isEmpty()) return null
            val cover = NativeMetadataUtils.validateArtworkUrl(cd.str("logo"))
            val creator = cd.str("nickname")?.takeIf { it.isNotBlank() }
            val desc = cd.str("desc")?.let(NativeMetadataUtils::unescapeHtml)?.takeIf { it.isNotBlank() }
            val songs = cd.arr("songlist")
            val tracks = if (songs != null) parseSongInfoArray(songs) else emptyList()
            val count = cd.int("total_song_num") ?: cd.int("songnum") ?: tracks.size
            return PluginPlaylist(
                id = id,
                title = title,
                platform = MusicPlatform.TX,
                platformName = MusicPlatform.displayName(MusicPlatform.TX),
                coverUrl = cover,
                trackCount = if (count > 0) count else tracks.size,
                creator = creator,
                description = desc,
                tracks = tracks
            )
        }

        private fun parseSongInfoArray(list: MiniJson.JsonArr): List<Track> {
            val out = ArrayList<Track>(list.size)
            for (i in 0 until list.size) {
                val item = list.obj(i) ?: continue
                val songmid = item.str("mid")?.trim().orEmpty()
                    .ifEmpty { item.str("songmid")?.trim().orEmpty() }
                if (songmid.isEmpty()) continue
                val songId = item.str("id")?.trim().orEmpty()
                    .ifEmpty { item.str("songid")?.trim().orEmpty() }
                    .ifEmpty { songmid }
                val title = item.str("name")?.trim().orEmpty()
                    .ifEmpty { item.str("title")?.trim().orEmpty() }
                    .ifEmpty { item.str("songname")?.trim().orEmpty() }

                val singerArr = item.arr("singer")
                val artist = buildString {
                    if (singerArr != null) {
                        for (j in 0 until singerArr.size) {
                            val name = singerArr.obj(j)?.str("name")?.trim().orEmpty()
                            if (name.isNotEmpty()) {
                                if (isNotEmpty()) append(" / ")
                                append(name)
                            }
                        }
                    }
                }

                val albumObj = item.obj("album")
                val album = albumObj?.str("name")?.trim().orEmpty()
                    .ifEmpty { item.str("albumname")?.trim().orEmpty() }
                val albumMid = albumObj?.str("mid")?.trim().orEmpty()
                    .ifEmpty { item.str("albummid")?.trim().orEmpty() }
                val albumId = albumObj?.str("id")?.trim().orEmpty()
                val pic = if (albumMid.isNotEmpty()) {
                    "https://y.gtimg.cn/music/photo_new/T002R300x300M000$albumMid.jpg"
                } else {
                    null
                }

                val intervalSec = item.long("interval") ?: 0L
                val fileObj = item.obj("file")
                val strMediaMid = fileObj?.str("media_mid")?.trim().orEmpty().ifEmpty { songmid }
                val qualities = buildList {
                    if ((fileObj?.long("size_128mp3") ?: 0L) > 0L) add("128k")
                    if ((fileObj?.long("size_320mp3") ?: 0L) > 0L) add("320k")
                    if ((fileObj?.long("size_flac") ?: 0L) > 0L) add("flac")
                    if ((fileObj?.long("size_hires") ?: 0L) > 0L) add("flac24bit")
                }.ifEmpty { listOf("128k", "320k", "flac") }

                out.add(
                    NativeMetadataUtils.buildStandardLxTrack(
                        platform = MusicPlatform.TX,
                        songmid = songmid,
                        title = title,
                        artist = artist,
                        album = album,
                        albumId = albumId,
                        durationMs = intervalSec * 1000L,
                        artworkUrl = pic,
                        songId = songId,
                        strMediaMid = strMediaMid,
                        qualities = qualities
                    )
                )
            }
            return out
        }

        private fun decodeIfBase64(value: String): String {
            val trimmed = value.trim()
            if (trimmed.contains('[') && trimmed.contains(']')) {
                return NativeMetadataUtils.unescapeHtml(trimmed)
            }
            val decoded = NativeMetadataUtils.decodeBase64Utf8(trimmed)
            return NativeMetadataUtils.unescapeHtml(decoded.ifBlank { trimmed })
        }

        private fun unwrapJsonp(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) return trimmed
            val start = trimmed.indexOf('(')
            val end = trimmed.lastIndexOf(')')
            return if (start >= 0 && end > start) trimmed.substring(start + 1, end) else trimmed
        }
    }
}
