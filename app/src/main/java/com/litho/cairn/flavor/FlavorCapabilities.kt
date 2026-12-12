package com.litho.cairn.flavor

import android.content.Context
import android.graphics.Bitmap
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import kotlinx.coroutines.flow.StateFlow

/**
 * Abstraction for online JS audio source plugins.
 * - `store` flavor binds a zero-network no-op implementation.
 * - `full` flavor binds a lazy-loaded QuickJS + OkHttp runtime.
 */
interface OnlineSourceEngine {
    val isSupported: Boolean
    val plugins: StateFlow<List<InstalledPlugin>>

    suspend fun reloadPlugins()
    suspend fun installPluginScript(scriptContent: String, fileNameHint: String? = null): Result<InstalledPlugin>
    suspend fun setPluginEnabled(pluginId: String, enabled: Boolean)
    suspend fun uninstallPlugin(pluginId: String)

    /**
     * Aggregated search across all enabled plugins (or a single [pluginId] if specified).
     */
    suspend fun search(keyword: String, page: Int = 1, pluginId: String? = null): List<Track>

    /**
     * Resolves a fresh playable audio URL + HTTP headers for a plugin [track].
     */
    suspend fun resolveStream(track: Track, quality: String = "standard"): ResolvedStream?

    /**
     * Fetches synchronized/translated lyrics from the owning plugin.
     */
    suspend fun getLyrics(track: Track): PluginLyricResult?

    /**
     * Optional online charts/top-lists provided by enabled plugins.
     */
    suspend fun getCharts(): List<PluginChart> = emptyList()

    /**
     * Releases any idle JS runtime memory immediately (called when UI moves to background).
     */
    fun releaseIdleRuntime()

    /**
     * Optional template script shown in Plugin Manager for authoring or testing plugins.
     */
    fun getSamplePluginScript(): String = ""
}

/**
 * Optional remote artwork fetcher. Always null in `store` flavor so zero networking code is bundled.
 */
interface RemoteArtworkFetcher {
    suspend fun fetch(url: String, targetSizePx: Int): Bitmap?
}

interface FlavorCapabilities {
    val isOnlineEnabled: Boolean
    val onlineSourceEngine: OnlineSourceEngine
    val remoteArtworkFetcher: RemoteArtworkFetcher?

    /**
     * Launches the flavor-specific Plugin Manager screen if supported.
     */
    fun openPluginManager(context: Context): Boolean = false
}
