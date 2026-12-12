package com.litho.cairn.flavor

import android.content.Context
import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * `store` edition capability provider: strictly local-only with zero networking
 * dependencies, zero JS engine binaries, and zero INTERNET permission.
 */
object FlavorCapabilitiesProvider {
    fun create(context: Context, database: CairnDatabaseHelper): FlavorCapabilities {
        return StoreFlavorCapabilities
    }
}

private object StoreFlavorCapabilities : FlavorCapabilities {
    override val isOnlineEnabled: Boolean = false
    override val onlineSourceEngine: OnlineSourceEngine = NoOpOnlineSourceEngine
    override val remoteArtworkFetcher: RemoteArtworkFetcher? = null
}

private object NoOpOnlineSourceEngine : OnlineSourceEngine {
    private val emptyPlugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())

    override val isSupported: Boolean = false
    override val plugins: StateFlow<List<InstalledPlugin>> = emptyPlugins

    override suspend fun reloadPlugins() = Unit

    override suspend fun installPluginScript(
        scriptContent: String,
        fileNameHint: String?,
        sourceUrl: String?
    ): Result<InstalledPlugin> = Result.failure(UnsupportedOperationException("Store edition is local-only"))

    override suspend fun setPluginEnabled(pluginId: String, enabled: Boolean) = Unit

    override suspend fun uninstallPlugin(pluginId: String) = Unit

    override suspend fun search(keyword: String, page: Int, platform: String?): List<Track> = emptyList()

    override suspend fun resolveStream(track: Track, quality: String): ResolvedStream? = null

    override suspend fun getLyrics(track: Track): PluginLyricResult? = null

    override fun releaseIdleRuntime() = Unit
}
