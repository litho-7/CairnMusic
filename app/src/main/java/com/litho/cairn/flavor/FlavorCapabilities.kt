package com.litho.cairn.flavor

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.litho.cairn.data.local.AudioTechnicalInfo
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

class PluginExecutionException(
    val pluginId: String,
    val pluginName: String,
    val userMessage: String,
    cause: Throwable? = null
) : IOException(userMessage, cause)

data class PluginBackupEntry(
    val id: String,
    val fileName: String,
    val scriptBytes: ByteArray,
    val enabled: Boolean = true,
    val priority: Int = 0,
    val sourceUrl: String? = null
)

/** Online metadata + LX 2.0 source engine; `store` binds a no-op, `full` binds QuickJS. */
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

    suspend fun search(keyword: String, page: Int = 1, platform: String? = null): List<Track>

    suspend fun searchWithReport(keyword: String, page: Int = 1, platform: String? = null): PluginSearchResult =
        PluginSearchResult(tracks = search(keyword, page, platform))

    suspend fun resolveStream(track: Track, quality: String = QUALITY_STANDARD): ResolvedStream?

    suspend fun getLyrics(track: Track): PluginLyricResult?

    suspend fun getCharts(): List<PluginChart> = emptyList()

    suspend fun getChartDetail(chart: PluginChart): List<Track> = chart.tracks

    suspend fun getPlaylistDetail(playlist: PluginPlaylist, page: Int = 1): List<Track> = playlist.tracks

    suspend fun importPlaylist(urlOrId: String, platform: String? = null): PluginPlaylist? = null

    fun getPreferredQuality(): String = QUALITY_STANDARD

    fun setPreferredQuality(quality: String) = Unit

    fun exportMetadataServicesJson(): String? = null

    fun importMetadataServicesJsonBackup(rawJson: String): Boolean = false

    fun exportSourceHubBackupJson(): String? = null

    fun importSourceHubBackupJson(rawJson: String): Boolean = false

    fun exportInstalledPluginsBackup(): List<PluginBackupEntry> = emptyList()

    suspend fun importInstalledPluginsBackup(entries: List<PluginBackupEntry>): Int = 0

    suspend fun downloadTrack(
        track: Track,
        quality: String = getPreferredQuality(),
        replaceTrack: Track? = null
    ): Result<DownloadTrackResult> = Result.failure(UnsupportedOperationException("当前版本不支持在线下载"))

    suspend fun probeStreamTechnicalInfo(
        track: Track,
        quality: String = getPreferredQuality()
    ): AudioTechnicalInfo? = null

    fun invalidateStreamCache(trackId: String, quality: String? = null) = Unit

    fun clearCaches() = Unit

    /** Releases idle JS runtime memory when the UI moves to background. */
    fun releaseIdleRuntime()

    companion object {
        const val QUALITY_LOW = "low"
        const val QUALITY_STANDARD = "standard"
        const val QUALITY_HIGH = "high"
        const val QUALITY_SUPER = "super"
    }
}

interface RemoteArtworkFetcher {
    suspend fun fetch(url: String, targetSizePx: Int): Bitmap?
}

interface AudioDiskCache {
    @OptIn(UnstableApi::class)
    fun wrapOnlineDataSourceFactory(
        upstreamFactory: DataSource.Factory,
        qualityProvider: () -> String
    ): DataSource.Factory

    fun isFullyCached(trackId: String, quality: String): Boolean
    fun readCachedPrefix(trackId: String, quality: String, maxBytes: Int = 64): ByteArray? = null
    fun getCacheSizeBytes(): Long
    fun remove(trackId: String, quality: String) = Unit
    fun clear()
}

interface FlavorCapabilities {
    val isOnlineEnabled: Boolean
    val onlineSourceEngine: OnlineSourceEngine
    val remoteArtworkFetcher: RemoteArtworkFetcher?
    val audioDiskCache: AudioDiskCache? get() = null
    @OptIn(UnstableApi::class)
    val onlineHttpDataSourceFactory: DataSource.Factory? get() = null

    fun openPluginManager(context: Context): Boolean = false
}
