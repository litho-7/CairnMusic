package com.litho.cairn.flavor

import android.content.Context
import android.graphics.Bitmap
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.PluginAuthResult
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLoginStatus
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.PluginQrCode
import com.litho.cairn.data.model.PluginQrStatus
import com.litho.cairn.data.model.PluginSearchResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

/**
 * User-facing error raised by an online JS plugin call (e.g. expired cookie, blocked host, script error).
 */
class PluginExecutionException(
    val pluginId: String,
    val pluginName: String,
    val userMessage: String,
    cause: Throwable? = null
) : IOException(userMessage, cause)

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
     * Aggregated search returning both matched tracks and per-plugin readable errors.
     */
    suspend fun searchWithReport(keyword: String, page: Int = 1, pluginId: String? = null): PluginSearchResult =
        PluginSearchResult(tracks = search(keyword, page, pluginId))

    /**
     * Resolves a fresh playable audio URL + HTTP headers for a plugin [track].
     */
    suspend fun resolveStream(track: Track, quality: String = QUALITY_STANDARD): ResolvedStream?

    /**
     * Fetches synchronized/translated lyrics from the owning plugin.
     */
    suspend fun getLyrics(track: Track): PluginLyricResult?

    /**
     * Optional online charts/top-lists provided by enabled plugins.
     */
    suspend fun getCharts(): List<PluginChart> = emptyList()

    /**
     * Loads full track list for a chart when [PluginChart.tracks] was lazily omitted by `getTopLists()`.
     */
    suspend fun getChartDetail(chart: PluginChart): List<Track> = chart.tracks

    /**
     * Queries current account login state for [pluginId].
     */
    suspend fun getLoginStatus(pluginId: String): PluginLoginStatus? = null

    /**
     * Logs out of [pluginId] and clears persisted session credentials.
     */
    suspend fun logout(pluginId: String): Boolean = false

    /**
     * Logs into [pluginId] using a user-supplied Cookie string.
     */
    suspend fun loginByCookie(pluginId: String, cookie: String): PluginAuthResult =
        PluginAuthResult(success = false, message = "当前版本不支持在线登录")

    /**
     * Logs into [pluginId] using account (phone/email) and password.
     */
    suspend fun loginByPassword(
        pluginId: String,
        account: String,
        password: String,
        countryCode: String = "86"
    ): PluginAuthResult = PluginAuthResult(success = false, message = "当前版本不支持密码登录")

    /**
     * Requests a verification SMS/captcha code for [phone].
     */
    suspend fun sendVerifyCode(
        pluginId: String,
        phone: String,
        countryCode: String = "86"
    ): PluginAuthResult = PluginAuthResult(success = false, message = "当前版本不支持验证码登录")

    /**
     * Logs into [pluginId] using [phone] and SMS [captcha].
     */
    suspend fun loginByCaptcha(
        pluginId: String,
        phone: String,
        captcha: String,
        countryCode: String = "86"
    ): PluginAuthResult = PluginAuthResult(success = false, message = "当前版本不支持验证码登录")

    /**
     * Creates a QR code session for scanning login on [pluginId].
     */
    suspend fun createQrLogin(pluginId: String): PluginQrCode? = null

    /**
     * Polls QR login status for [key] on [pluginId].
     */
    suspend fun checkQrLoginStatus(pluginId: String, key: String): PluginQrStatus =
        PluginQrStatus(status = PluginQrStatus.ERROR, message = "当前版本不支持扫码登录")

    /**
     * Fetches daily recommended tracks across enabled plugins (or a specific [pluginId]).
     */
    suspend fun getDailyRecommend(pluginId: String? = null, forceRefresh: Boolean = false): List<Track> = emptyList()

    /**
     * Fetches personal/subscribed playlists across enabled plugins (or a specific [pluginId]).
     */
    suspend fun getUserPlaylists(pluginId: String? = null, forceRefresh: Boolean = false): List<PluginPlaylist> = emptyList()

    /**
     * Loads tracks inside an online [playlist].
     */
    suspend fun getPlaylistDetail(playlist: PluginPlaylist, page: Int = 1): List<Track> = playlist.tracks

    /**
     * Imports an online playlist by URL or ID via enabled plugins (or a specific [pluginId]).
     */
    suspend fun importPlaylist(urlOrId: String, pluginId: String? = null): PluginPlaylist? = null

    /**
     * Reads persisted user configuration variables (`userVariables` / `env`) for [pluginId].
     */
    suspend fun getPluginEnv(pluginId: String): Map<String, String> = emptyMap()

    /**
     * Persists user configuration variables (`userVariables` / `env`) for [pluginId].
     */
    suspend fun setPluginEnv(pluginId: String, values: Map<String, String>) = Unit

    /**
     * Preferred stream quality key (`low`, `standard`, `high`, `super`).
     */
    fun getPreferredQuality(): String = QUALITY_STANDARD

    fun setPreferredQuality(quality: String) = Unit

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

    /**
     * Optional template script shown in Plugin Manager for authoring or testing plugins.
     */
    fun getSamplePluginScript(): String = ""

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

interface FlavorCapabilities {
    val isOnlineEnabled: Boolean
    val onlineSourceEngine: OnlineSourceEngine
    val remoteArtworkFetcher: RemoteArtworkFetcher?

    /**
     * Launches the flavor-specific Plugin Manager screen if supported.
     */
    fun openPluginManager(context: Context): Boolean = false
}
