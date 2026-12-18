package com.litho.cairn.plugin.metadata

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.Track
import com.litho.cairn.plugin.MiniJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/**
 * Native metadata provider for Kuwo Music (`kw`).
 */
class KwMetadataProvider(
    private val httpClient: OkHttpClient
) : PlatformMetadataProvider {

    override val platformCode: String = MusicPlatform.KW
    override val displayName: String = MusicPlatform.displayName(MusicPlatform.KW)

    override suspend fun search(keyword: String, page: Int, limit: Int): List<Track> = withContext(Dispatchers.IO) {
        val pn = (page.coerceAtLeast(1) - 1)
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val url = "https://search.kuwo.cn/r.s?client=kt&all=$encoded&pn=$pn&rn=$limit" +
            "&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1" +
            "&newver=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json" +
            "&vermerge=1&mobi=1&issubtitle=1"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        parseSearchResponse(executeText(req))
    }

    override suspend fun getLyrics(track: Track): PluginLyricResult? = withContext(Dispatchers.IO) {
        val rid = track.sourceTrackId.trim().removePrefix("kw_")
        if (rid.isEmpty()) return@withContext null
        val req = Request.Builder()
            .url("https://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=$rid&httpsStatus=1")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        parseLyricResponse(executeText(req))
    }

    override suspend fun getCharts(): List<PluginChart> {
        return listOf(
            PluginChart(id = "93", title = "酷我飙升榜", platform = MusicPlatform.KW, platformName = displayName, description = "每日更新"),
            PluginChart(id = "17", title = "酷我新歌榜", platform = MusicPlatform.KW, platformName = displayName, description = "每日更新"),
            PluginChart(id = "16", title = "酷我热歌榜", platform = MusicPlatform.KW, platformName = displayName, description = "每日更新"),
            PluginChart(id = "158", title = "抖音热歌榜", platform = MusicPlatform.KW, platformName = displayName, description = "每周更新")
        )
    }

    override suspend fun getChartDetail(chart: PluginChart): List<Track> = withContext(Dispatchers.IO) {
        if (chart.tracks.isNotEmpty()) return@withContext chart.tracks
        val url = "https://kbangserver.kuwo.cn/ksong.s?from=pc&fmt=json&pn=0&rn=100" +
            "&type=bang&data=content&id=${chart.id}&show_copyright_off=0&pcmp4=1&isbang=1"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        parseChartDetailResponse(executeText(req))
    }

    override fun matchPlaylistUrl(urlOrId: String): String? {
        val trimmed = urlOrId.trim()
        if (trimmed.startsWith("kw:", ignoreCase = true)) {
            return trimmed.substringAfter(':').trim().takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
        }
        if (trimmed.contains("kuwo.cn", ignoreCase = true)) {
            val match = PLAYLIST_URL_REGEX.find(trimmed)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    override suspend fun importPlaylist(playlistId: String): PluginPlaylist? = withContext(Dispatchers.IO) {
        val cleanId = playlistId.trim()
        if (cleanId.isEmpty() || !cleanId.all(Char::isDigit)) return@withContext null
        val url = "https://nplserver.kuwo.cn/pl.svc?op=getlistinfo&pid=$cleanId&pn=0&rn=100" +
            "&encode=utf8&keyset=pl2012&identity=kuwo&pcmp4=1&vipver=MUSIC_9.0.5.0_W1&newver=1"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        parsePlaylistResponse(executeText(req), cleanId)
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
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private val PLAYLIST_URL_REGEX = Regex("""(?:playlist_detail/|pid=)(\d+)""")

        fun parseSearchResponse(rawJson: String): List<Track> {
            val root = MiniJson.parseObject(rawJson) ?: return emptyList()
            val abslist = root.arr("abslist") ?: return emptyList()
            val out = ArrayList<Track>(abslist.size)
            for (i in 0 until abslist.size) {
                val item = abslist.obj(i) ?: continue
                val ridRaw = item.str("MUSICRID")?.trim().orEmpty()
                    .ifEmpty { item.str("DC_TARGETID")?.trim().orEmpty() }
                val songmid = ridRaw.removePrefix("MUSIC_").trim()
                if (songmid.isEmpty()) continue
                val title = item.str("SONGNAME")?.trim().orEmpty()
                    .ifEmpty { item.str("NAME")?.trim().orEmpty() }
                val artist = item.str("ARTIST")?.trim().orEmpty()
                    .replace("&", " / ")
                val album = item.str("ALBUM")?.trim().orEmpty()
                val albumId = item.str("ALBUMID")?.trim().orEmpty()
                val durationSec = item.long("DURATION") ?: 0L
                val pic = normalizeKuwoPic(item.str("hts_MVPIC") ?: item.str("web_albumpic_short"))
                val minfo = item.str("MINFO").orEmpty()
                val qualities = parseKuwoQualities(minfo)

                out.add(
                    NativeMetadataUtils.buildStandardLxTrack(
                        platform = MusicPlatform.KW,
                        songmid = songmid,
                        title = title,
                        artist = artist,
                        album = album,
                        albumId = albumId,
                        durationMs = durationSec * 1000L,
                        artworkUrl = pic,
                        songId = songmid,
                        qualities = qualities
                    )
                )
            }
            return out
        }

        fun parseLyricResponse(rawJson: String): PluginLyricResult? {
            val root = MiniJson.parseObject(rawJson) ?: return null
            val list = root.obj("data")?.arr("lrclist") ?: return null
            if (list.size == 0) return null
            val sb = StringBuilder()
            for (i in 0 until list.size) {
                val item = list.obj(i) ?: continue
                val timeSec = item.double("time") ?: continue
                val line = NativeMetadataUtils.unescapeHtml(item.str("lineLyric").orEmpty().trim())
                if (line.isEmpty()) continue
                sb.append('[')
                    .append(NativeMetadataUtils.formatLrcTimestamp(timeSec))
                    .append(']')
                    .append(line)
                    .append('\n')
            }
            val lrc = sb.toString().trim().takeIf { it.isNotEmpty() } ?: return null
            return PluginLyricResult(lrc = lrc)
        }

        fun parseChartDetailResponse(rawJson: String): List<Track> {
            val root = MiniJson.parseObject(rawJson) ?: return emptyList()
            val list = root.arr("musiclist") ?: return emptyList()
            return parseKuwoTrackList(list)
        }

        fun parsePlaylistResponse(rawJson: String, fallbackId: String = ""): PluginPlaylist? {
            val root = MiniJson.parseObject(rawJson) ?: return null
            val id = root.str("id")?.trim().orEmpty().ifEmpty { fallbackId }
            val title = NativeMetadataUtils.unescapeHtml(root.str("title")?.trim().orEmpty())
            if (id.isEmpty() || title.isEmpty()) return null
            val cover = NativeMetadataUtils.validateArtworkUrl(root.str("pic"))
            val creator = root.str("uname")?.takeIf { it.isNotBlank() }
            val desc = root.str("info")?.let(NativeMetadataUtils::unescapeHtml)?.takeIf { it.isNotBlank() }
            val musiclist = root.arr("musiclist")
            val tracks = if (musiclist != null) parseKuwoTrackList(musiclist) else emptyList()
            val count = root.int("total") ?: tracks.size
            return PluginPlaylist(
                id = id,
                title = title,
                platform = MusicPlatform.KW,
                platformName = MusicPlatform.displayName(MusicPlatform.KW),
                coverUrl = cover,
                trackCount = if (count > 0) count else tracks.size,
                creator = creator,
                description = desc,
                tracks = tracks
            )
        }

        private fun parseKuwoTrackList(list: MiniJson.JsonArr): List<Track> {
            val out = ArrayList<Track>(list.size)
            for (i in 0 until list.size) {
                val item = list.obj(i) ?: continue
                val songmid = item.str("id")?.trim().orEmpty()
                    .ifEmpty { item.str("rid")?.trim().orEmpty() }
                    .removePrefix("MUSIC_")
                if (songmid.isEmpty()) continue
                val title = item.str("name")?.trim().orEmpty()
                val artist = item.str("artist")?.trim().orEmpty().replace("&", " / ")
                val album = item.str("album")?.trim().orEmpty()
                val albumId = item.str("albumid")?.trim().orEmpty()
                val durationSec = item.long("duration") ?: 0L
                val pic = normalizeKuwoPic(item.str("pic") ?: item.str("albumpic"))
                out.add(
                    NativeMetadataUtils.buildStandardLxTrack(
                        platform = MusicPlatform.KW,
                        songmid = songmid,
                        title = title,
                        artist = artist,
                        album = album,
                        albumId = albumId,
                        durationMs = durationSec * 1000L,
                        artworkUrl = pic,
                        songId = songmid,
                        qualities = listOf("128k", "320k", "flac")
                    )
                )
            }
            return out
        }

        private fun normalizeKuwoPic(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                return trimmed
            }
            if (trimmed.startsWith("/")) {
                return "https://img1.kuwo.cn/star/albumcover$trimmed"
            }
            return "https://img1.kuwo.cn/star/albumcover/$trimmed"
        }

        private fun parseKuwoQualities(minfo: String): List<String> {
            if (minfo.isBlank()) return listOf("128k", "320k", "flac")
            return buildList {
                if (minfo.contains("128kmp3", ignoreCase = true)) add("128k")
                if (minfo.contains("320kmp3", ignoreCase = true)) add("320k")
                if (minfo.contains("2000kflac", ignoreCase = true) || minfo.contains("flac", ignoreCase = true)) {
                    add("flac")
                }
            }.ifEmpty { listOf("128k", "320k", "flac") }
        }
    }
}
