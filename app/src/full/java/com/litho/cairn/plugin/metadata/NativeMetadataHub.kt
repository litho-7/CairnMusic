package com.litho.cairn.plugin.metadata

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginError
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.PluginSearchResult
import com.litho.cairn.data.model.Track
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.plugin.NetworkUrlValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates built-in native metadata providers (`wy`, `tx`, `kw`, extensible to `kg`/`mg`).
 * Provides platform-bound tracks, lyrics, charts, and playlist importing without needing any JS plugin.
 */
class NativeMetadataHub(
    private val providers: List<PlatformMetadataProvider>,
    private val httpClient: OkHttpClient? = null
) {
    constructor(httpClient: OkHttpClient) : this(
        providers = listOf(
            WyMetadataProvider(httpClient),
            TxMetadataProvider(httpClient),
            KwMetadataProvider(httpClient)
        ),
        httpClient = httpClient
    )

    private val providersByCode = providers.associateBy { it.platformCode }

    private data class CachedCharts(
        val charts: List<PluginChart>,
        val expiresAtMs: Long
    )

    private data class CachedTracks(
        val tracks: List<Track>,
        val expiresAtMs: Long
    )

    @Volatile
    private var chartListCache: CachedCharts? = null
    private val chartDetailCache = ConcurrentHashMap<String, CachedTracks>()

    fun supportedPlatforms(): List<String> = providers.map { it.platformCode }

    suspend fun searchWithReport(
        keyword: String,
        page: Int = 1,
        platform: String? = null
    ): PluginSearchResult = withContext(Dispatchers.IO) {
        val query = keyword.trim()
        if (query.isEmpty()) return@withContext PluginSearchResult(emptyList())

        val targetProviders = if (platform.isNullOrBlank()) {
            providers
        } else {
            listOfNotNull(providersByCode[platform.lowercase().trim()])
        }
        if (targetProviders.isEmpty()) return@withContext PluginSearchResult(emptyList())

        coroutineScope {
            val perPlatform = targetProviders.map { provider ->
                async {
                    try {
                        provider.search(query, page = page, limit = DEFAULT_SEARCH_LIMIT) to null
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        CairnLogger.w(TAG, "Native search failed for ${provider.platformCode}", t)
                        emptyList<Track>() to PluginError(
                            sourceId = provider.platformCode,
                            sourceName = provider.displayName,
                            message = t.message?.take(120) ?: "搜索请求失败"
                        )
                    }
                }
            }.awaitAll()

            val interleaved = interleaveLists(perPlatform.map { it.first })
            PluginSearchResult(
                tracks = interleaved,
                errors = perPlatform.mapNotNull { it.second }
            )
        }
    }

    suspend fun getLyrics(track: Track): PluginLyricResult? = withContext(Dispatchers.IO) {
        val platform = MusicPlatform.normalizeCode(track.platformCode, track.extraJson)
            ?: return@withContext null
        val provider = providersByCode[platform] ?: return@withContext null
        runCatching { provider.getLyrics(track) }
            .onFailure { CairnLogger.w(TAG, "Native getLyrics failed for ${track.id}", it) }
            .getOrNull()
    }

    suspend fun getCharts(): List<PluginChart> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        chartListCache?.let { cached ->
            if (now < cached.expiresAtMs) return@withContext cached.charts
        }

        val fetched = coroutineScope {
            providers.map { provider ->
                async {
                    runCatching { provider.getCharts() }
                        .onFailure { CairnLogger.w(TAG, "Native getCharts failed for ${provider.platformCode}", it) }
                        .getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }

        if (fetched.isNotEmpty()) {
            chartListCache = CachedCharts(charts = fetched, expiresAtMs = now + CHART_CACHE_TTL_MS)
        }
        fetched
    }

    suspend fun getChartDetail(chart: PluginChart): List<Track> = withContext(Dispatchers.IO) {
        if (chart.tracks.isNotEmpty()) return@withContext chart.tracks
        val key = "${chart.platform}:${chart.id}"
        val now = System.currentTimeMillis()
        chartDetailCache[key]?.let { cached ->
            if (now < cached.expiresAtMs) return@withContext cached.tracks
            chartDetailCache.remove(key)
        }

        val provider = providersByCode[chart.platform.lowercase().trim()] ?: return@withContext emptyList()
        val tracks = provider.getChartDetail(chart)
        if (tracks.isNotEmpty()) {
            chartDetailCache[key] = CachedTracks(tracks = tracks, expiresAtMs = now + CHART_CACHE_TTL_MS)
        }
        tracks
    }

    suspend fun importPlaylist(urlOrId: String, platform: String? = null): PluginPlaylist? =
        withContext(Dispatchers.IO) {
            val input = urlOrId.trim()
            if (input.isEmpty()) return@withContext null

            if (!platform.isNullOrBlank()) {
                val p = providersByCode[platform.lowercase().trim()] ?: return@withContext null
                val matchedId = p.matchPlaylistUrl(input) ?: input.takeIf { it.all(Char::isDigit) }
                return@withContext matchedId?.let { runCatching { p.importPlaylist(it) }.getOrNull() }
            }

            // 1. Match explicit platform URL or prefix (`wy:123`, `tx:123`, `kw:123`)
            for (provider in providers) {
                val matchedId = provider.matchPlaylistUrl(input)
                if (matchedId != null) {
                    val imported = runCatching { provider.importPlaylist(matchedId) }.getOrNull()
                    if (imported != null) return@withContext imported
                }
            }

            // 2. Follow short-link redirects (e.g. `http://163cn.tv/xxxx` from NetEase share text)
            val embeddedUrl = URL_REGEX.find(input)?.value
            if (embeddedUrl != null) {
                val resolvedUrl = resolveRedirectUrl(embeddedUrl)
                if (resolvedUrl != null && resolvedUrl != embeddedUrl) {
                    for (provider in providers) {
                        val matchedId = provider.matchPlaylistUrl(resolvedUrl)
                        if (matchedId != null) {
                            val imported = runCatching { provider.importPlaylist(matchedId) }.getOrNull()
                            if (imported != null) return@withContext imported
                        }
                    }
                }
            }

            // 3. Fallback for bare numeric ID: try providers in order
            if (input.all(Char::isDigit)) {
                for (provider in providers) {
                    val imported = runCatching { provider.importPlaylist(input) }.getOrNull()
                    if (imported != null && imported.tracks.isNotEmpty()) {
                        return@withContext imported
                    }
                }
            }
            null
        }

    private fun resolveRedirectUrl(rawUrl: String): String? {
        val client = httpClient ?: return null
        if (NetworkUrlValidator.validateUrl(rawUrl) !is NetworkUrlValidator.ValidationResult.Allowed) {
            return null
        }
        val req = Request.Builder()
            .url(rawUrl)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 CairnMusic/1.0")
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { response ->
                response.request.url.toString()
            }
        }.getOrNull()
    }

    fun clearCaches() {
        chartListCache = null
        chartDetailCache.clear()
    }

    private fun interleaveLists(lists: List<List<Track>>): List<Track> {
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
        private const val TAG = "CairnMetadataHub"
        private const val DEFAULT_SEARCH_LIMIT = 20
        private const val CHART_CACHE_TTL_MS = 10 * 60 * 1000L
        private val URL_REGEX = Regex("""https?://[^\s"'<>]+""")
    }
}
