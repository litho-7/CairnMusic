package com.litho.cairn.flavor

import android.content.Context
import android.content.Intent
import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.plugin.NetworkUrlValidator
import com.litho.cairn.plugin.OkHttpRemoteArtworkFetcher
import com.litho.cairn.plugin.PluginManagerActivity
import com.litho.cairn.plugin.QuickJsPluginEngine
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * `full` edition capability provider: wires lazy QuickJS plugin runtime,
 * OkHttp network bridge, remote artwork fetcher, and Plugin Manager UI.
 */
object FlavorCapabilitiesProvider {
    fun create(context: Context, database: CairnDatabaseHelper): FlavorCapabilities {
        val httpClient = OkHttpClient.Builder()
            .dns(NetworkUrlValidator.createSafeDns())
            .addInterceptor(NetworkUrlValidator.createSafeInterceptor())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        val pluginEngine = QuickJsPluginEngine(context, database, httpClient)
        val remoteArtwork = OkHttpRemoteArtworkFetcher(context, httpClient)
        return FullFlavorCapabilities(pluginEngine, remoteArtwork)
    }
}

private class FullFlavorCapabilities(
    override val onlineSourceEngine: OnlineSourceEngine,
    override val remoteArtworkFetcher: RemoteArtworkFetcher
) : FlavorCapabilities {

    override val isOnlineEnabled: Boolean = true

    override fun openPluginManager(context: Context): Boolean {
        context.startActivity(Intent(context, PluginManagerActivity::class.java))
        return true
    }
}
