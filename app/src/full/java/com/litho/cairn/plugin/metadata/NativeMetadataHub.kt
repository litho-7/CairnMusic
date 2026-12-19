package com.litho.cairn.plugin.metadata

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginError
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.PluginSearchResult
import com.litho.cairn.data.model.Track
import com.litho.cairn.diagnostics.CairnLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates metadata lookup via either a user-configured custom HTTP JSON endpoint
 * or explicitly injected [PlatformMetadataProvider] instances.
 */
class NativeMetadataHub(
    private val providers: List<PlatformMetadataProvider> = emptyList(),
    private val customProvider: CustomMetadataProvider? = null
) {
    constructor(httpClient: OkHttpClient, configsProvider: () -> List<MetadataServiceConfig>) : this(
        providers = emptyList(),
        customProvider = CustomMetadataProvider(httpClient, configsProvider)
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

        val custom = customProvider
        if (providers.isEmpty() && custom != null) {
            if (!custom.isConfigured()) return@withContext PluginSearchResult(emptyList())
            return@withContext try {
                val tracks = custom.search(query, page = page, limit = DEFAULT_SEARCH_LIMIT, platform = platform)
                PluginSearchResult(tracks = tracks)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                CairnLogger.w(TAG, "Custom metadata search failed", t)
                PluginSearchResult(
                    tracks = emptyList(),
                    errors = listOf(
                        PluginError(
                            sourceId = "custom",
                            sourceName = "元数据服务",
                            message = t.message?.take(120) ?: "搜索请求失败"
                        )
                    )
                )
            }
        }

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
                        CairnLogger.w(TAG, "Provider search failed for ${provider.platformCode}", t)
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
        val provider = platform?.let { providersByCode[it] }
        if (provider != null) {
            return@withContext runCatching { provider.getLyrics(track) }
                .onFailure { CairnLogger.w(TAG, "Provider getLyrics failed for ${track.id}", it) }
                .getOrNull()
        }
        val custom = customProvider ?: return@withContext null
        if (!custom.isConfigured()) return@withContext null
        runCatching { custom.getLyrics(track) }
            .onFailure { CairnLogger.w(TAG, "Custom getLyrics failed for ${track.id}", it) }
            .getOrNull()
    }

    suspend fun getCharts(): List<PluginChart> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        chartListCache?.let { cached ->
            if (now < cached.expiresAtMs) return@withContext cached.charts
        }

        val fetched = if (providers.isNotEmpty()) {
            coroutineScope {
                providers.map { provider ->
                    async {
                        runCatching { provider.getCharts() }
                            .onFailure { CairnLogger.w(TAG, "Provider getCharts failed for ${provider.platformCode}", it) }
                            .getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
        } else {
            val custom = customProvider ?: return@withContext emptyList()
            if (!custom.isConfigured()) return@withContext emptyList()
            runCatching { custom.getCharts() }
                .onFailure { CairnLogger.w(TAG, "Custom getCharts failed", it) }
                .getOrDefault(emptyList())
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

        val provider = providersByCode[chart.platform.lowercase().trim()]
        val tracks = when {
            provider != null -> provider.getChartDetail(chart)
            customProvider != null && customProvider.isConfigured() -> customProvider.getChartDetail(chart)
            else -> emptyList()
        }
        if (tracks.isNotEmpty()) {
            chartDetailCache[key] = CachedTracks(tracks = tracks, expiresAtMs = now + CHART_CACHE_TTL_MS)
        }
        tracks
    }

    suspend fun importPlaylist(urlOrId: String, platform: String? = null): PluginPlaylist? =
        withContext(Dispatchers.IO) {
            val input = urlOrId.trim()
            if (input.isEmpty()) return@withContext null

            if (providers.isNotEmpty()) {
                if (!platform.isNullOrBlank()) {
                    val p = providersByCode[platform.lowercase().trim()] ?: return@withContext null
                    val matchedId = p.matchPlaylistUrl(input) ?: input.takeIf { it.all(Char::isDigit) }
                    return@withContext matchedId?.let { runCatching { p.importPlaylist(it) }.getOrNull() }
                }
                for (provider in providers) {
                    val matchedId = provider.matchPlaylistUrl(input)
                    if (matchedId != null) {
                        val imported = runCatching { provider.importPlaylist(matchedId) }.getOrNull()
                        if (imported != null) return@withContext imported
                    }
                }
                return@withContext null
            }

            val custom = customProvider ?: return@withContext null
            if (!custom.isConfigured()) return@withContext null
            runCatching { custom.importPlaylist(input, platform) }
                .onFailure { CairnLogger.w(TAG, "Custom importPlaylist failed", it) }
                .getOrNull()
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
    }
}
