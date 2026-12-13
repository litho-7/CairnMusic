package com.litho.cairn.flavor

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.litho.cairn.data.model.DownloadTrackResult
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.PluginSearchResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

/**
 * User-facing error raised by an online metadata or LX 2.0 custom source call.
 */
class PluginExecutionException(
    val pluginId: String,
    val pluginName: String,
    val userMessage: String,
    cause: Throwable? = null
) : IOException(userMessage, cause)

/**
 * Abstraction for online metadata + LX Music 2.0 custom audio sources.
 * - `store` flavor binds a zero-network no-op implementation.
 * - `full` flavor binds native Kotlin metadata providers + reusable QuickJS LX 2.0 runtime.
 */
interface OnlineSourceEngine {
    val isSupported: Boolean
    val plugins: StateFlow<List<InstalledPlugin>>

    suspend fun reloadPlugins()

    suspend fun installPluginScript(
        scriptContent: String,
        fileNameHint: String? = null,
        sourceUrl: String? = null
    ): Result<InstalledPlugin>

    suspend fun installPluginFromUrl(url: String): Result<InstalledPlugin> =
        Result.failure(UnsupportedOperationException("Not supported"))

    suspend fun setPluginEnabled(pluginId: String, enabled: Boolean)
    suspend fun movePluginPriority(pluginId: String, delta: Int) = Unit
    suspend fun reorderPlugins(orderedIds: List<String>) = Unit
    suspend fun uninstallPlugin(pluginId: String)

    /**
     * Aggregated search across built-in native platforms (or a single [platform] code if specified).
     */
    suspend fun search(keyword: String, page: Int = 1, platform: String? = null): List<Track>

    /**
     * Aggregated search returning both matched tracks and per-platform readable errors.
     */
    suspend fun searchWithReport(keyword: String, page: Int = 1, platform: String? = null): PluginSearchResult =
        PluginSearchResult(tracks = search(keyword, page, platform))

    /**
     * Resolves a fresh playable audio URL + HTTP headers for an online [track] via enabled LX 2.0 sources.
     */
    suspend fun resolveStream(track: Track, quality: String = QUALITY_STANDARD): ResolvedStream?

    /**
     * Fetches synchronized/translated lyrics from native platform metadata (with LX fallback if available).
     */
    suspend fun getLyrics(track: Track): PluginLyricResult?

    /**
     * Built-in platform charts/top-lists.
     */
    suspend fun getCharts(): List<PluginChart> = emptyList()

    /**
     * Loads full track list for a chart when [PluginChart.tracks] was lazily omitted.
     */
    suspend fun getChartDetail(chart: PluginChart): List<Track> = chart.tracks

    /**
     * Loads tracks inside an online [playlist].
     */
    suspend fun getPlaylistDetail(playlist: PluginPlaylist, page: Int = 1): List<Track> = playlist.tracks

    /**
     * Imports an online playlist by URL or platform-prefixed ID via native metadata providers.
     */
    suspend fun importPlaylist(urlOrId: String, platform: String? = null): PluginPlaylist? = null

    /**
     * Preferred stream quality key (`low`, `standard`, `high`, `super`).
     */
    fun getPreferredQuality(): String = QUALITY_STANDARD

    fun setPreferredQuality(quality: String) = Unit

    /**
     * Downloads an online [track] to local device storage (`Music/Cairn`) with embedded
     * Cairn online pairing metadata in its audio tags (`full` flavor only).
     */
    suspend fun downloadTrack(
        track: Track,
        quality: String = getPreferredQuality()
    ): Result<DownloadTrackResult> = Result.failure(UnsupportedOperationException("当前版本不支持在线下载"))

    /**
     * Invalidates short-lived resolved stream URL cache entries (e.g., on 403/404 expiration).
     */
    fun invalidateStreamCache(trackId: String, quality: String? = null) = Unit

    /**
     * Clears transient online caches (stream URLs, charts, online lyrics).
     */
    fun clearCaches() = Unit

    /**
     * Releases any idle JS runtime memory immediately (called when UI moves to background).
     */
    fun releaseIdleRuntime()

    companion object {
        const val QUALITY_LOW = "low"
        const val QUALITY_STANDARD = "standard"
        const val QUALITY_HIGH = "high"
        const val QUALITY_SUPER = "super"
    }
}

/**
 * Optional remote artwork fetcher. Always null in `store` flavor so zero networking code is bundled.
 */
interface RemoteArtworkFetcher {
    suspend fun fetch(url: String, targetSizePx: Int): Bitmap?
}

/**
 * Optional bounded disk cache for streamed online audio bytes (`full` flavor only).
 * Always null in `store` flavor.
 */
interface AudioDiskCache {
    @OptIn(UnstableApi::class)
    fun wrapOnlineDataSourceFactory(
        upstreamFactory: DataSource.Factory,
        qualityProvider: () -> String
    ): DataSource.Factory

    fun isFullyCached(trackId: String, quality: String): Boolean
    fun getCacheSizeBytes(): Long
    fun remove(trackId: String, quality: String) = Unit
    fun clear()
}

interface FlavorCapabilities {
    val isOnlineEnabled: Boolean
    val onlineSourceEngine: OnlineSourceEngine
    val remoteArtworkFetcher: RemoteArtworkFetcher?
    val audioDiskCache: AudioDiskCache? get() = null

    /**
     * Launches the flavor-specific LX source manager screen if supported.
     */
    fun openPluginManager(context: Context): Boolean = false
}
