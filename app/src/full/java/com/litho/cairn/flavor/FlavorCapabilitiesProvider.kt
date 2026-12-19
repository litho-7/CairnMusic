package com.litho.cairn.flavor

import android.content.Context
import android.content.Intent
import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.plugin.FullOnlineSourceEngine
import com.litho.cairn.plugin.Media3AudioDiskCache
import com.litho.cairn.plugin.NetworkUrlValidator
import com.litho.cairn.plugin.OkHttpRemoteArtworkFetcher
import com.litho.cairn.plugin.PluginManagerActivity
import com.litho.cairn.ui.common.CairnMotion
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * `full` edition capability provider: wires native Kotlin metadata providers,
 * reusable QuickJS LX 2.0 runtime pool, OkHttp network bridge, remote artwork fetcher,
 * and the LX Source Manager UI.
 */
object FlavorCapabilitiesProvider {
    fun create(context: Context, database: CairnDatabaseHelper): FlavorCapabilities {
        val httpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(2, 60, TimeUnit.SECONDS))
            .dns(NetworkUrlValidator.createSafeDns())
            .addInterceptor(NetworkUrlValidator.createSafeInterceptor())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        val engine = FullOnlineSourceEngine(context, database, httpClient)
        val remoteArtwork = OkHttpRemoteArtworkFetcher(context, httpClient)
        val audioDiskCache = Media3AudioDiskCache(context)
        engine.attachAudioDiskCache(audioDiskCache)
        return FullFlavorCapabilities(engine, remoteArtwork, audioDiskCache)
    }
}

private class FullFlavorCapabilities(
    override val onlineSourceEngine: OnlineSourceEngine,
    override val remoteArtworkFetcher: RemoteArtworkFetcher,
    override val audioDiskCache: AudioDiskCache
) : FlavorCapabilities {

    override val isOnlineEnabled: Boolean = true

    override fun openPluginManager(context: Context): Boolean {
        CairnMotion.startSlidePage(context, Intent(context, PluginManagerActivity::class.java))
        return true
    }
}
