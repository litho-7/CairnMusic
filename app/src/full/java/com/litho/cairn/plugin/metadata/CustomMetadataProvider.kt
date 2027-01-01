package com.litho.cairn.plugin.metadata

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.Track
import com.litho.cairn.plugin.MiniJson
import com.litho.cairn.plugin.NetworkUrlValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

data class MetadataServiceConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val provider: String = "custom",
    val baseUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val script: String = "",
    val enabled: Boolean = true
) {
    val hasScript: Boolean get() = script.isNotBlank()
}

/**
 * Generic metadata client supporting both:
 * 1. Standard JSON HTTP endpoints relative to `baseUrl`, and
 * 2. Sandboxed per-card JS parser scripts with card-local headers/parameters (e.g., Cookie).
 */
class CustomMetadataProvider(
    private val httpClient: OkHttpClient,
    private val configsProvider: () -> List<MetadataServiceConfig>
) {
    private val scriptRunner = MetadataScriptRunner(httpClient)

    fun isConfigured(): Boolean = activeConfigs().isNotEmpty()

    suspend fun search(keyword: String, page: Int = 1, limit: Int = 20, platform: String? = null): List<Track> =
        withContext(Dispatchers.IO) {
            val targets = targetConfigs(platform)
            if (targets.isEmpty()) return@withContext emptyList()
            val encodedQ = URLEncoder.encode(keyword, "UTF-8")
            val safePage = page.coerceAtLeast(1)
            val safeLimit = limit.coerceIn(1, 100)
            val platformParam = platform?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?.let { "&platform=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()

            val outcomes = coroutineScope {
                targets.map { cfg ->
                    async {
                        try {
                            val tracks = withTimeoutOrNull(SEARCH_CARD_TIMEOUT_MS) {
                                if (cfg.hasScript) {
                                    val json = scriptRunner.invoke(
                                        config = cfg,
                                        functionName = "search",
                                        argsJson = listOf(
                                            MiniJson.quote(keyword),
                                            safePage.toString(),
                                            safeLimit.toString()
                                        )
                                    )
                                    parseTrackListResponse(json, fallbackPlatform = cfg.provider)
                                } else {
                                    val base = validBaseUrl(cfg.baseUrl) ?: return@withTimeoutOrNull emptyList()
                                    val url = "$base/search?q=$encodedQ&page=$safePage&limit=$safeLimit$platformParam"
                                    parseTrackListResponse(executeText(url, cfg.headers), fallbackPlatform = cfg.provider)
                                }
                            }
                            if (tracks != null) {
                                tracks to null
                            } else {
                                null to java.io.IOException("搜索服务「${cfg.name}」超时")
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            null to t
                        }
                    }
                }.awaitAll()
            }
            val results = outcomes.mapNotNull { it.first }
            val lastError = outcomes.mapNotNull { it.second }.lastOrNull()
            if (results.isEmpty() && lastError != null) throw lastError
            interleave(results)
        }

    suspend fun getLyrics(track: Track): PluginLyricResult? = withContext(Dispatchers.IO) {
        val platform = MusicPlatform.normalizeCode(track.platformCode, track.extraJson)
            ?: track.platformCode?.trim()?.lowercase().orEmpty()
        val id = track.sourceTrackId.trim()
        if (id.isEmpty()) return@withContext null

        for (cfg in prioritizedConfigs(platform)) {
            val parsed = runCatching {
                val json = if (cfg.hasScript) {
                    scriptRunner.invoke(
                        config = cfg,
                        functionName = "getLyrics",
                        argsJson = listOf(trackToJson(track, platform))
                    )
                } else {
                    val base = validBaseUrl(cfg.baseUrl) ?: return@runCatching null
                    val url = "$base/lyrics?platform=${URLEncoder.encode(platform, "UTF-8")}&id=${URLEncoder.encode(id, "UTF-8")}"
                    executeText(url, cfg.headers)
                }
                parseLyricResponse(json)
            }.getOrNull()
            if (parsed != null) return@withContext parsed
        }
        null
    }

    suspend fun getCharts(): List<PluginChart> = withContext(Dispatchers.IO) {
        val targets = activeConfigs()
        if (targets.isEmpty()) return@withContext emptyList()
        val charts = ArrayList<PluginChart>()
        for (cfg in targets) {
            val fetched = runCatching {
                val json = if (cfg.hasScript) {
                    scriptRunner.invoke(config = cfg, functionName = "getCharts", argsJson = emptyList())
                } else {
                    val base = validBaseUrl(cfg.baseUrl) ?: return@runCatching emptyList()
                    executeText("$base/charts", cfg.headers)
                }
                parseChartListResponse(json, fallbackPlatform = cfg.provider, fallbackName = cfg.name)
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
            val tracks = runCatching {
                val json = if (cfg.hasScript) {
                    scriptRunner.invoke(
                        config = cfg,
                        functionName = "getChartDetail",
                        argsJson = listOf(chartToJson(chart))
                    )
                } else {
                    val base = validBaseUrl(cfg.baseUrl) ?: return@runCatching emptyList()
                    executeText("$base/charts/$encodedId$platformParam", cfg.headers)
                }
                parseTrackListResponse(json, fallbackPlatform = cfg.provider)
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
                val playlist = runCatching {
                    val json = if (cfg.hasScript) {
                        scriptRunner.invoke(
                            config = cfg,
                            functionName = "importPlaylist",
                            argsJson = listOf(MiniJson.quote(input))
                        )
                    } else {
                        val base = validBaseUrl(cfg.baseUrl) ?: return@runCatching null
                        val url = "$base/playlist?url=${URLEncoder.encode(input, "UTF-8")}$platformParam"
                        executeText(url, cfg.headers)
                    }
                    parsePlaylistResponse(json, fallbackId = input, fallbackPlatform = cfg.provider)
                }.getOrNull()
                if (playlist != null) return@withContext playlist
            }
            null
        }

    private fun activeConfigs(): List<MetadataServiceConfig> =
        configsProvider().filter { it.enabled && (it.hasScript || validBaseUrl(it.baseUrl) != null) }

    private fun targetConfigs(platform: String?): List<MetadataServiceConfig> {
        val active = activeConfigs()
        val key = platform?.trim()?.lowercase().orEmpty()
        if (key.isEmpty()) return active
        return active.filter { it.provider.trim().equals(key, ignoreCase = true) }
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

    private fun executeText(url: String, customHeaders: Map<String, String>): String {
        if (NetworkUrlValidator.validateUrl(url) !is NetworkUrlValidator.ValidationResult.Allowed) {
            throw IllegalArgumentException("元数据服务地址不合法或被安全策略拦截")
        }
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
        customHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) {
                builder.header(k.trim(), v)
            }
        }
        httpClient.newCall(builder.get().build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}")
            }
            return NativeMetadataUtils.readCappedBody(response)
        }
    }

    private fun trackToJson(track: Track, platform: String): String = MiniJson.encode(
        linkedMapOf<String, Any?>(
            "id" to track.sourceTrackId,
            "trackId" to track.id,
            "platform" to platform,
            "title" to track.title,
            "artist" to track.artist,
            "album" to track.album,
            "durationMs" to track.durationMs,
            "artworkUrl" to track.artworkUri
        )
    )

    private fun chartToJson(chart: PluginChart): String = MiniJson.encode(
        linkedMapOf<String, Any?>(
            "id" to chart.id,
            "title" to chart.title,
            "platform" to chart.platform,
            "platformName" to chart.platformName,
            "description" to chart.description
        )
    )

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
        private const val SEARCH_CARD_TIMEOUT_MS = 16_000L

        fun normalizeEndpointUrl(rawUrl: String?): String? {
            val trimmed = rawUrl?.trim()?.trimEnd('/') ?: return null
            if (trimmed.isEmpty()) return null
            val lower = trimmed.lowercase()
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
            return trimmed
        }

        fun defaultNameFromUrl(url: String): String =
            runCatching { URI(url).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: "自定义服务"

        fun parseHeadersJson(rawJson: String?): Result<Map<String, String>> {
            val trimmed = rawJson?.trim().orEmpty()
            if (trimmed.isEmpty()) return Result.success(emptyMap())
            val obj = MiniJson.parseObject(trimmed)
                ?: return Result.failure(IllegalArgumentException("请求头必须是合法的 JSON 对象，例如 {\"Cookie\":\"...\"}"))
            val map = LinkedHashMap<String, String>()
            obj.map.forEach { (k, v) ->
                val cleanKey = k.trim()
                val strVal = when (v) {
                    is MiniJson.JsonStr -> v.value
                    is MiniJson.JsonNum -> v.raw
                    is MiniJson.JsonBool -> v.value.toString()
                    else -> ""
                }
                if (cleanKey.isNotEmpty() && strVal.isNotEmpty()) {
                    map[cleanKey] = strVal
                }
            }
            return Result.success(map)
        }

        fun serializeHeaders(headers: Map<String, String>): String =
            if (headers.isEmpty()) "" else MiniJson.encode(headers)

        fun serializeConfigs(configs: List<MetadataServiceConfig>): String {
            val list = configs.map(::configToMap)
            return MiniJson.encode(list)
        }

        fun exportSingleConfigJson(config: MetadataServiceConfig): String =
            prettyPrintJson(MiniJson.encode(configToMap(config)))

        fun exportAllConfigsJson(configs: List<MetadataServiceConfig>): String =
            prettyPrintJson(MiniJson.encode(linkedMapOf("services" to configs.map(::configToMap))))

        private fun configToMap(cfg: MetadataServiceConfig): Map<String, Any?> =
            linkedMapOf(
                "id" to cfg.id,
                "name" to cfg.name,
                "provider" to cfg.provider,
                "baseUrl" to cfg.baseUrl,
                "headers" to cfg.headers,
                "script" to cfg.script,
                "enabled" to cfg.enabled
            )

        private fun prettyPrintJson(raw: String): String {
            val sb = StringBuilder(raw.length + 128)
            var indent = 0
            var inString = false
            var escaped = false
            for (ch in raw) {
                if (inString) {
                    sb.append(ch)
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> {
                        inString = true
                        sb.append(ch)
                    }
                    '{', '[' -> {
                        sb.append(ch)
                        indent++
                        sb.append('\n')
                        repeat(indent) { sb.append("  ") }
                    }
                    '}', ']' -> {
                        indent = (indent - 1).coerceAtLeast(0)
                        sb.append('\n')
                        repeat(indent) { sb.append("  ") }
                        sb.append(ch)
                    }
                    ',' -> {
                        sb.append(",\n")
                        repeat(indent) { sb.append("  ") }
                    }
                    ':' -> sb.append(": ")
                    ' ', '\t', '\r', '\n' -> Unit
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        fun parseConfigs(rawJson: String?): List<MetadataServiceConfig> {
            if (rawJson.isNullOrBlank()) return emptyList()
            val arr = MiniJson.parse(rawJson) as? MiniJson.JsonArr ?: return emptyList()
            return parseConfigArray(arr, validateNetworkUrl = false)
        }

        /**
         * Parses one-click import JSON accepting a single card object (`{...}`),
         * an array (`[...]`), or a wrapper object (`{ "services" / "providers" / "configs" / "data": [...] }`).
         */
        fun parseImportJson(rawJson: String?): Result<List<MetadataServiceConfig>> {
            val trimmed = rawJson?.trim().orEmpty()
            if (trimmed.isEmpty()) {
                return Result.failure(IllegalArgumentException("JSON 内容不能为空"))
            }
            val parsed = MiniJson.parse(trimmed)
                ?: return Result.failure(IllegalArgumentException("JSON 格式无效，请检查语法"))
            val items = when (parsed) {
                is MiniJson.JsonArr -> parseConfigArray(parsed, validateNetworkUrl = true)
                is MiniJson.JsonObj -> {
                    val wrapped = parsed.arr("services")
                        ?: parsed.arr("providers")
                        ?: parsed.arr("configs")
                        ?: parsed.arr("data")
                    if (wrapped != null) {
                        parseConfigArray(wrapped, validateNetworkUrl = true)
                    } else {
                        listOfNotNull(parseSingleConfigObject(parsed, validateNetworkUrl = true))
                    }
                }
                else -> emptyList()
            }
            return if (items.isEmpty()) {
                Result.failure(IllegalArgumentException("未找到有效配置（每张卡片至少需要合法的 baseUrl 或非空 script）"))
            } else {
                Result.success(items)
            }
        }

        private fun parseConfigArray(arr: MiniJson.JsonArr, validateNetworkUrl: Boolean): List<MetadataServiceConfig> {
            val out = ArrayList<MetadataServiceConfig>(arr.size)
            for (i in 0 until arr.size) {
                val obj = arr.obj(i) ?: continue
                parseSingleConfigObject(obj, validateNetworkUrl)?.let(out::add)
            }
            return out
        }

        private fun parseSingleConfigObject(
            obj: MiniJson.JsonObj,
            validateNetworkUrl: Boolean
        ): MetadataServiceConfig? {
            val rawUrl = obj.str("baseUrl")?.trim().orEmpty()
            val normalizedUrl = if (rawUrl.isNotEmpty()) {
                val norm = normalizeEndpointUrl(rawUrl) ?: return null
                if (validateNetworkUrl &&
                    NetworkUrlValidator.validateUrl(norm) !is NetworkUrlValidator.ValidationResult.Allowed
                ) {
                    return null
                }
                norm
            } else {
                ""
            }
            val script = obj.str("script")?.trim().orEmpty()
            if (normalizedUrl.isEmpty() && script.isEmpty()) return null

            val headers = LinkedHashMap<String, String>()
            obj.obj("headers")?.map?.forEach { (k, v) ->
                val key = k.trim()
                val value = when (v) {
                    is MiniJson.JsonStr -> v.value
                    is MiniJson.JsonNum -> v.raw
                    is MiniJson.JsonBool -> v.value.toString()
                    else -> ""
                }
                if (key.isNotEmpty() && value.isNotEmpty()) headers[key] = value
            }
            obj.str("cookie")?.takeIf { it.isNotBlank() }?.let { cookie ->
                if (headers.keys.none { it.equals("Cookie", ignoreCase = true) }) {
                    headers["Cookie"] = cookie
                }
            }

            val id = obj.str("id")?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
            val name = obj.str("name")?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (normalizedUrl.isNotEmpty()) defaultNameFromUrl(normalizedUrl) else "自定义脚本服务"
            val provider = obj.str("provider")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_PLATFORM
            val enabled = obj.bool("enabled") ?: true
            return MetadataServiceConfig(
                id = id,
                name = name,
                provider = provider,
                baseUrl = normalizedUrl,
                headers = headers,
                script = script,
                enabled = enabled
            )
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
                        coverUrl = NativeMetadataUtils.validateArtworkUrl(
                            obj.str("coverUrl")?.takeIf { it.isNotBlank() } ?: obj.artworkUrl()
                        ),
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

        private fun MiniJson.JsonObj.artworkUrl(): String? =
            sequenceOf("artworkUrl", "cover", "img", "picUrl", "coverUrl", "coverImgUrl")
                .firstNotNullOfOrNull { key -> str(key)?.takeIf { it.isNotBlank() } }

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
                val strMediaMid = item.str("strMediaMid")?.trim().orEmpty()
                val hash = item.str("hash")?.trim().orEmpty()
                val copyrightId = item.str("copyrightId")?.trim().orEmpty()
                val qualities = item.arr("qualities")?.let { qArr ->
                    (0 until qArr.size).mapNotNull { idx -> qArr.str(idx)?.trim()?.takeIf { it.isNotEmpty() } }
                }.orEmpty().ifEmpty { listOf("128k", "320k", "flac") }
                val originCoverType = item.long("originCoverType")?.toInt()
                val hasOriginRef = item.obj("originSongSimpleData") != null
                val isOriginal: Boolean? = when {
                    item.bool("isOriginal") != null -> item.bool("isOriginal")
                    item.bool("original") != null -> item.bool("original")
                    item.bool("isCover") == true -> false
                    originCoverType == 1 -> true
                    originCoverType == 2 || hasOriginRef -> false
                    else -> null
                }

                out.add(
                    NativeMetadataUtils.buildStandardLxTrack(
                        platform = platform,
                        songmid = id,
                        title = title,
                        artist = artist,
                        album = album,
                        albumId = albumId,
                        durationMs = durationMs.coerceAtLeast(0L),
                        artworkUrl = item.artworkUrl(),
                        songId = item.str("songId")?.trim()?.takeIf { it.isNotEmpty() } ?: id,
                        strMediaMid = strMediaMid,
                        hash = hash,
                        copyrightId = copyrightId,
                        qualities = qualities,
                        isOriginal = isOriginal
                    )
                )
            }
            return out
        }
    }
}
