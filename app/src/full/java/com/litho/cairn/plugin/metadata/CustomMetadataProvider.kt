package com.litho.cairn.plugin.metadata

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.Track
import com.litho.cairn.plugin.MiniJson
import com.litho.cairn.plugin.NetworkUrlValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

data class MetadataServiceConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val provider: String = "custom",
    val baseUrl: String,
    val enabled: Boolean = true
)

/**
 * Generic HTTP JSON metadata client configured by user-supplied provider cards.
 * Returns empty results when no service is enabled.
 *
 * Expected endpoints relative to each `baseUrl`:
 * - `GET /search?q={keyword}&page={page}&limit={limit}[&platform={platform}]` -> `{ "tracks": [...] }` or `[...]`
 * - `GET /lyrics?platform={platform}&id={id}` -> `{ "lrc": "...", "tlyric": "...", "verbatim": "..." }`
 * - `GET /charts` -> `{ "charts": [...] }` or `[...]`
 * - `GET /charts/{chartId}[?platform={platform}]` -> `{ "tracks": [...] }` or `[...]`
 * - `GET /playlist?url={urlOrId}[&platform={platform}]` -> `{ "id": "...", "title": "...", "tracks": [...] }`
 */
class CustomMetadataProvider(
    private val httpClient: OkHttpClient,
    private val configsProvider: () -> List<MetadataServiceConfig>
) {
    constructor(httpClient: OkHttpClient, baseUrlProvider: () -> String, single: Boolean) : this(
        httpClient = httpClient,
        configsProvider = {
            val url = baseUrlProvider().trim()
            if (url.isEmpty()) emptyList()
            else listOf(MetadataServiceConfig(id = "default", name = "Default", provider = "custom", baseUrl = url))
        }
    )

    fun isConfigured(): Boolean = activeConfigs().isNotEmpty()

    suspend fun search(keyword: String, page: Int = 1, limit: Int = 20, platform: String? = null): List<Track> =
        withContext(Dispatchers.IO) {
            val targets = targetConfigs(platform)
            if (targets.isEmpty()) return@withContext emptyList()
            val encodedQ = URLEncoder.encode(keyword, "UTF-8")
            val platformParam = platform?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?.let { "&platform=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()

            val results = ArrayList<List<Track>>(targets.size)
            var lastError: Throwable? = null
            for (cfg in targets) {
                val base = validBaseUrl(cfg.baseUrl) ?: continue
                val url = "$base/search?q=$encodedQ&page=${page.coerceAtLeast(1)}&limit=${limit.coerceIn(1, 100)}$platformParam"
                try {
                    results.add(parseTrackListResponse(executeText(url), fallbackPlatform = cfg.provider))
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            if (results.isEmpty() && lastError != null) throw lastError
            interleave(results)
        }

    suspend fun getLyrics(track: Track): PluginLyricResult? = withContext(Dispatchers.IO) {
        val platform = MusicPlatform.normalizeCode(track.platformCode, track.extraJson)
            ?: track.platformCode?.trim()?.lowercase().orEmpty()
        val id = track.sourceTrackId.trim()
        if (id.isEmpty()) return@withContext null

        val ordered = prioritizedConfigs(platform)
        for (cfg in ordered) {
            val base = validBaseUrl(cfg.baseUrl) ?: continue
            val url = "$base/lyrics?platform=${URLEncoder.encode(platform, "UTF-8")}&id=${URLEncoder.encode(id, "UTF-8")}"
            val parsed = runCatching { parseLyricResponse(executeText(url)) }.getOrNull()
            if (parsed != null) return@withContext parsed
        }
        null
    }

    suspend fun getCharts(): List<PluginChart> = withContext(Dispatchers.IO) {
        val targets = activeConfigs()
        if (targets.isEmpty()) return@withContext emptyList()
        val charts = ArrayList<PluginChart>()
        for (cfg in targets) {
            val base = validBaseUrl(cfg.baseUrl) ?: continue
            val fetched = runCatching {
                parseChartListResponse(executeText("$base/charts"), fallbackPlatform = cfg.provider, fallbackName = cfg.name)
            }.getOrDefault(emptyList())
            charts.addAll(fetched)
        }
        charts
    }

    suspend fun getChartDetail(chart: PluginChart): List<Track> = withContext(Dispatchers.IO) {
        if (chart.tracks.isNotEmpty()) return@withContext chart.tracks
        val encodedId = URLEncoder.encode(chart.id.trim(), "UTF-8")
        val platformParam = chart.platform.trim().lowercase().takeIf { it.isNotEmpty() }
            ?.let { "?platform=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()

        for (cfg in prioritizedConfigs(chart.platform)) {
            val base = validBaseUrl(cfg.baseUrl) ?: continue
            val tracks = runCatching {
                parseTrackListResponse(executeText("$base/charts/$encodedId$platformParam"), fallbackPlatform = cfg.provider)
            }.getOrDefault(emptyList())
            if (tracks.isNotEmpty()) return@withContext tracks
        }
        emptyList()
    }

    suspend fun importPlaylist(urlOrId: String, platform: String? = null): PluginPlaylist? =
        withContext(Dispatchers.IO) {
            val input = urlOrId.trim()
            if (input.isEmpty()) return@withContext null
            val platformParam = platform?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?.let { "&platform=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()

            for (cfg in prioritizedConfigs(platform)) {
                val base = validBaseUrl(cfg.baseUrl) ?: continue
                val url = "$base/playlist?url=${URLEncoder.encode(input, "UTF-8")}$platformParam"
                val playlist = runCatching {
                    parsePlaylistResponse(executeText(url), fallbackId = input, fallbackPlatform = cfg.provider)
                }.getOrNull()
                if (playlist != null) return@withContext playlist
            }
            null
        }

    private fun activeConfigs(): List<MetadataServiceConfig> =
        configsProvider().filter { it.enabled && validBaseUrl(it.baseUrl) != null }

    private fun targetConfigs(platform: String?): List<MetadataServiceConfig> {
        val active = activeConfigs()
        val key = platform?.trim()?.lowercase().orEmpty()
        if (key.isEmpty()) return active
        val matched = active.filter { it.provider.trim().equals(key, ignoreCase = true) }
        return matched.ifEmpty { active }
    }

    private fun prioritizedConfigs(platform: String?): List<MetadataServiceConfig> {
        val active = activeConfigs()
        val key = platform?.trim()?.lowercase().orEmpty()
        if (key.isEmpty()) return active
        val matched = active.filter { it.provider.trim().equals(key, ignoreCase = true) }
        val rest = active.filter { !it.provider.trim().equals(key, ignoreCase = true) }
        return matched + rest
    }

    private fun validBaseUrl(rawUrl: String): String? {
        val clean = normalizeEndpointUrl(rawUrl) ?: return null
        return clean.takeIf { NetworkUrlValidator.validateUrl(it) is NetworkUrlValidator.ValidationResult.Allowed }
    }

    private fun executeText(url: String): String {
        if (NetworkUrlValidator.validateUrl(url) !is NetworkUrlValidator.ValidationResult.Allowed) {
            throw IllegalArgumentException("元数据服务地址不合法或被安全策略拦截")
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}")
            }
            return NativeMetadataUtils.readCappedBody(response)
        }
    }

    private fun interleave(lists: List<List<Track>>): List<Track> {
        if (lists.size <= 1) return lists.firstOrNull().orEmpty()
        val maxSize = lists.maxOfOrNull { it.size } ?: 0
        val out = ArrayList<Track>(lists.sumOf { it.size })
        for (i in 0 until maxSize) {
            for (list in lists) {
                if (i < list.size) out.add(list[i])
            }
        }
        return out
    }

    companion object {
        private const val USER_AGENT = "CairnMusic/1.0"
        private const val DEFAULT_PLATFORM = "custom"

        fun normalizeEndpointUrl(rawUrl: String?): String? {
            val trimmed = rawUrl?.trim()?.trimEnd('/') ?: return null
            if (trimmed.isEmpty()) return null
            val lower = trimmed.lowercase()
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
            return trimmed
        }

        fun defaultNameFromUrl(url: String): String =
            runCatching { URI(url).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: "自定义服务"

        fun serializeConfigs(configs: List<MetadataServiceConfig>): String {
            val list = configs.map { cfg ->
                linkedMapOf<String, Any?>(
                    "id" to cfg.id,
                    "name" to cfg.name,
                    "provider" to cfg.provider,
                    "baseUrl" to cfg.baseUrl,
                    "enabled" to cfg.enabled
                )
            }
            return MiniJson.encode(list)
        }

        fun parseConfigs(rawJson: String?): List<MetadataServiceConfig> {
            if (rawJson.isNullOrBlank()) return emptyList()
            val arr = MiniJson.parse(rawJson) as? MiniJson.JsonArr ?: return emptyList()
            val out = ArrayList<MetadataServiceConfig>(arr.size)
            for (i in 0 until arr.size) {
                val obj = arr.obj(i) ?: continue
                val baseUrl = normalizeEndpointUrl(obj.str("baseUrl")) ?: continue
                val id = obj.str("id")?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
                val name = obj.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: defaultNameFromUrl(baseUrl)
                val provider = obj.str("provider")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_PLATFORM
                val enabled = obj.bool("enabled") ?: true
                out.add(
                    MetadataServiceConfig(
                        id = id,
                        name = name,
                        provider = provider,
                        baseUrl = baseUrl,
                        enabled = enabled
                    )
                )
            }
            return out
        }

        fun parseTrackListResponse(rawJson: String, fallbackPlatform: String = DEFAULT_PLATFORM): List<Track> {
            val parsed = MiniJson.parse(rawJson) ?: return emptyList()
            val arr = when (parsed) {
                is MiniJson.JsonArr -> parsed
                is MiniJson.JsonObj -> parsed.arr("tracks")
                    ?: parsed.arr("list")
                    ?: parsed.arr("data")
                    ?: parsed.obj("data")?.arr("tracks")
                    ?: parsed.obj("data")?.arr("list")
                else -> null
            } ?: return emptyList()
            return parseTracksArray(arr, fallbackPlatform)
        }

        fun parseLyricResponse(rawJson: String): PluginLyricResult? {
            val root = MiniJson.parseObject(rawJson) ?: return null
            val payload = root.obj("data") ?: root
            val lrc = (payload.str("lrc") ?: payload.str("lyric"))?.takeIf { it.isNotBlank() }
            val tlyric = (payload.str("tlyric") ?: payload.str("translation") ?: payload.str("trans"))
                ?.takeIf { it.isNotBlank() }
            val verbatim = (payload.str("verbatim") ?: payload.str("yrc") ?: payload.str("qrc") ?: payload.str("elrc"))
                ?.takeIf { it.isNotBlank() }
            if (lrc == null && tlyric == null && verbatim == null) return null
            return PluginLyricResult(lrc = lrc, tlyric = tlyric, verbatim = verbatim)
        }

        fun parseChartListResponse(
            rawJson: String,
            fallbackPlatform: String = DEFAULT_PLATFORM,
            fallbackName: String? = null
        ): List<PluginChart> {
            val parsed = MiniJson.parse(rawJson) ?: return emptyList()
            val arr = when (parsed) {
                is MiniJson.JsonArr -> parsed
                is MiniJson.JsonObj -> parsed.arr("charts")
                    ?: parsed.arr("list")
                    ?: parsed.arr("data")
                else -> null
            } ?: return emptyList()

            val defaultCode = fallbackPlatform.trim().lowercase().ifEmpty { DEFAULT_PLATFORM }
            val charts = ArrayList<PluginChart>(arr.size)
            for (i in 0 until arr.size) {
                val obj = arr.obj(i) ?: continue
                val id = obj.str("id")?.trim().orEmpty()
                val title = (obj.str("title") ?: obj.str("name"))?.trim().orEmpty()
                if (id.isEmpty() || title.isEmpty()) continue
                val platform = obj.str("platform")?.trim()?.lowercase()?.ifEmpty { defaultCode }
                    ?: defaultCode
                val platformName = obj.str("platformName")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: fallbackName?.takeIf { it.isNotBlank() }
                    ?: MusicPlatform.displayName(platform)
                val desc = obj.str("description")?.trim().orEmpty()
                val tracks = obj.arr("tracks")?.let { parseTracksArray(it, platform) }.orEmpty()
                charts.add(
                    PluginChart(
                        id = id,
                        title = title,
                        platform = platform,
                        platformName = platformName,
                        description = desc,
                        tracks = tracks
                    )
                )
            }
            return charts
        }

        fun parsePlaylistResponse(
            rawJson: String,
            fallbackId: String,
            fallbackPlatform: String = DEFAULT_PLATFORM
        ): PluginPlaylist? {
            val root = MiniJson.parseObject(rawJson) ?: return null
            val payload = root.obj("playlist") ?: root.obj("data") ?: root
            val id = payload.str("id")?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackId
            val title = (payload.str("title") ?: payload.str("name"))?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val defaultCode = fallbackPlatform.trim().lowercase().ifEmpty { DEFAULT_PLATFORM }
            val platform = payload.str("platform")?.trim()?.lowercase()?.ifEmpty { defaultCode }
                ?: defaultCode
            val platformName = payload.str("platformName")?.trim()?.takeIf { it.isNotEmpty() }
                ?: MusicPlatform.displayName(platform)
            val coverUrl = NativeMetadataUtils.validateArtworkUrl(payload.str("coverUrl") ?: payload.str("cover"))
            val creator = payload.str("creator")?.trim()?.takeIf { it.isNotEmpty() }
            val desc = payload.str("description")?.trim()?.takeIf { it.isNotEmpty() }
            val tracks = payload.arr("tracks")?.let { parseTracksArray(it, platform) }.orEmpty()
            return PluginPlaylist(
                id = id,
                title = title,
                platform = platform,
                platformName = platformName,
                coverUrl = coverUrl,
                trackCount = tracks.size,
                creator = creator,
                description = desc,
                tracks = tracks
            )
        }

        private fun parseTracksArray(arr: MiniJson.JsonArr, fallbackPlatform: String): List<Track> {
            val defaultCode = fallbackPlatform.trim().lowercase().ifEmpty { DEFAULT_PLATFORM }
            val out = ArrayList<Track>(arr.size)
            for (i in 0 until arr.size) {
                val item = arr.obj(i) ?: continue
                val id = (item.str("id") ?: item.str("songmid") ?: item.str("songId"))?.trim().orEmpty()
                val title = (item.str("title") ?: item.str("name"))?.trim().orEmpty()
                if (id.isEmpty() || title.isEmpty()) continue
                val platform = (item.str("platform") ?: item.str("source"))
                    ?.trim()?.lowercase()?.ifEmpty { defaultCode } ?: defaultCode
                val artist = (item.str("artist") ?: item.str("singer"))?.trim().orEmpty()
                val album = (item.str("album") ?: item.str("albumName"))?.trim().orEmpty()
                val albumId = item.str("albumId")?.trim().orEmpty()
                val durationMs = item.long("durationMs") ?: item.long("duration")?.let {
                    if (it in 1..10_000L) it * 1000L else it
                } ?: 0L
                val artworkUrl = item.str("artworkUrl") ?: item.str("cover") ?: item.str("img")
                val strMediaMid = item.str("strMediaMid")?.trim().orEmpty()
                val hash = item.str("hash")?.trim().orEmpty()
                val copyrightId = item.str("copyrightId")?.trim().orEmpty()
                val qualities = item.arr("qualities")?.let { qArr ->
                    (0 until qArr.size).mapNotNull { idx -> qArr.str(idx)?.trim()?.takeIf { it.isNotEmpty() } }
                }.orEmpty().ifEmpty { listOf("128k", "320k", "flac") }

                out.add(
                    NativeMetadataUtils.buildStandardLxTrack(
                        platform = platform,
                        songmid = id,
                        title = title,
                        artist = artist,
                        album = album,
                        albumId = albumId,
                        durationMs = durationMs.coerceAtLeast(0L),
                        artworkUrl = artworkUrl,
                        songId = item.str("songId")?.trim()?.takeIf { it.isNotEmpty() } ?: id,
                        strMediaMid = strMediaMid,
                        hash = hash,
                        copyrightId = copyrightId,
                        qualities = qualities
                    )
                )
            }
            return out
        }
    }
}
