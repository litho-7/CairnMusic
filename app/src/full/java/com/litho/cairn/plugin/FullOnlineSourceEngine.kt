package com.litho.cairn.plugin

import android.content.Context
import android.util.Log
import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.PluginSearchResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.plugin.lx.LxProtocolParser
import com.litho.cairn.plugin.lx.LxRuntimePool
import com.litho.cairn.plugin.metadata.NativeMetadataHub
import com.litho.cairn.ui.me.MeFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * `full` flavor online engine combining:
 * - Native Kotlin + OkHttp metadata providers (`wy`, `tx`, `kw`) for search, lyrics, charts, and playlist import.
 * - Minimal QuickJS LX Music 2.0 runtime pool (`globalThis.lx`) with session reuse and priority fallback
 *   for resolving playable stream URLs (plus optional lyric fallback).
 */
class FullOnlineSourceEngine(
    context: Context,
    private val database: CairnDatabaseHelper,
    private val httpClient: OkHttpClient
) : OnlineSourceEngine {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
    private val sourceDir = File(appContext.filesDir, "lx_sources").apply { mkdirs() }

    private val metadataHub = NativeMetadataHub(httpClient)
    private val runtimePool = LxRuntimePool(httpClient)
    private val streamCache = StreamUrlCache()
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightLyrics = ConcurrentHashMap<String, Deferred<PluginLyricResult?>>()

    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    override val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()

    override val isSupported: Boolean = true

    internal fun createSourceHubRepository(): SourceHubRepository =
        SourceHubRepository(appContext, httpClient, this)

    override suspend fun reloadPlugins() = withContext(Dispatchers.IO) {
        _plugins.value = database.getPlugins()
    }

    override suspend fun installPluginScript(
        scriptContent: String,
        fileNameHint: String?,
        sourceUrl: String?
    ): Result<InstalledPlugin> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = scriptContent.trim()
            require(trimmed.isNotEmpty()) { "音源脚本内容不能为空" }

            val inspection = runtimePool.inspectScript(trimmed)
            val header = inspection.header
            val rawName = header.name.ifBlank {
                fileNameHint?.substringBeforeLast('.')?.trim().orEmpty()
            }
            val pluginId = LxProtocolParser.deriveSafePluginId(rawName, fileNameHint)
            val displayName = header.name.ifBlank { pluginId }
            val version = header.version.ifBlank { "1.0.0" }
            val author = header.author.ifBlank { "LX Community" }
            val platformCodes = inspection.platforms.map { it.platform }.distinct()
            val description = header.description.ifBlank {
                "LX 2.0 音源 (${platformCodes.joinToString("/") { MusicPlatform.displayName(it) }})"
            }

            val existing = database.getPlugins()
            val previous = existing.firstOrNull { it.id == pluginId }
            val nextPriority = previous?.priority ?: ((existing.maxOfOrNull { it.priority } ?: -1) + 1)

            val scriptFile = File(sourceDir, "$pluginId.js")
            scriptFile.writeText(trimmed, Charsets.UTF_8)

            val installed = InstalledPlugin(
                id = pluginId,
                name = displayName,
                version = version,
                author = author,
                description = description,
                enabled = previous?.enabled ?: true,
                scriptPath = scriptFile.absolutePath,
                updatedAt = System.currentTimeMillis(),
                priority = nextPriority,
                sourceUrl = sourceUrl ?: previous?.sourceUrl,
                supportedPlatforms = platformCodes,
                platformDetails = inspection.platforms
            )
            database.upsertPlugin(installed)
            runtimePool.evict(pluginId)
            streamCache.clear()
            _plugins.value = database.getPlugins()
            installed
        }
    }

    override suspend fun installPluginFromUrl(url: String): Result<InstalledPlugin> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmedUrl = url.trim()
            when (val check = NetworkUrlValidator.validateUrl(trimmedUrl)) {
                is NetworkUrlValidator.ValidationResult.Blocked ->
                    throw IllegalArgumentException("不安全的脚本链接：${check.reason}")
                is NetworkUrlValidator.ValidationResult.Allowed -> Unit
            }
            val request = Request.Builder()
                .url(trimmedUrl)
                .header("Accept", "text/javascript, application/javascript, text/plain, */*")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 CairnMusic/1.0")
                .get()
                .build()
            val scriptText = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("下载失败：HTTP ${response.code}")
                }
                val body = response.body ?: throw IllegalStateException("响应内容为空")
                val source = body.source()
                source.request(MAX_SCRIPT_BYTES + 1L)
                val buffer = source.buffer
                if (buffer.size > MAX_SCRIPT_BYTES) {
                    throw IllegalStateException("脚本大小超过 ${MAX_SCRIPT_BYTES / (1024 * 1024)}MB 限制")
                }
                val text = String(buffer.readByteArray(), Charsets.UTF_8)
                val head = text.trimStart()
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("text/html") ||
                    head.startsWith("<!DOCTYPE", ignoreCase = true) ||
                    head.startsWith("<html", ignoreCase = true)
                ) {
                    throw IllegalStateException("该链接返回了 HTML 页面而非 .js 脚本")
                }
                text
            }
            val fileHint = trimmedUrl.substringAfterLast('/').substringBefore('?').ifBlank { "lx_source.js" }
            installPluginScript(scriptText, fileNameHint = fileHint, sourceUrl = trimmedUrl).getOrThrow()
        }
    }

    override suspend fun setPluginEnabled(pluginId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        database.setPluginEnabled(pluginId, enabled)
        if (!enabled) {
            runtimePool.evict(pluginId)
        }
        streamCache.clear()
        _plugins.value = database.getPlugins()
    }

    override suspend fun movePluginPriority(pluginId: String, delta: Int) = withContext(Dispatchers.IO) {
        if (delta == 0) return@withContext
        val current = database.getPlugins().toMutableList()
        val index = current.indexOfFirst { it.id == pluginId }
        if (index < 0) return@withContext
        val targetIndex = (index + delta).coerceIn(0, current.lastIndex)
        if (targetIndex == index) return@withContext
        val item = current.removeAt(index)
        current.add(targetIndex, item)
        database.updatePluginPriorities(current.map { it.id })
        streamCache.clear()
        _plugins.value = database.getPlugins()
    }

    override suspend fun reorderPlugins(orderedIds: List<String>) = withContext(Dispatchers.IO) {
        if (orderedIds.isEmpty()) return@withContext
        database.updatePluginPriorities(orderedIds)
        streamCache.clear()
        _plugins.value = database.getPlugins()
    }

    override suspend fun uninstallPlugin(pluginId: String) = withContext(Dispatchers.IO) {
        val target = (_plugins.value.ifEmpty { database.getPlugins() }).firstOrNull { it.id == pluginId }
        if (target != null) {
            runCatching { File(target.scriptPath).delete() }
        }
        runtimePool.evict(pluginId)
        database.deletePlugin(pluginId)
        streamCache.clear()
        _plugins.value = database.getPlugins()
    }

    override suspend fun search(keyword: String, page: Int, platform: String?): List<Track> =
        searchWithReport(keyword, page, platform).tracks

    override suspend fun searchWithReport(keyword: String, page: Int, platform: String?): PluginSearchResult =
        metadataHub.searchWithReport(keyword, page, platform)

    override suspend fun resolveStream(track: Track, quality: String): ResolvedStream? =
        withContext(Dispatchers.IO) {
            val effectiveQuality = quality.ifBlank { getPreferredQuality() }
            streamCache.get(track.id, effectiveQuality)?.let { return@withContext it }

            val platform = MusicPlatform.normalizeCode(track.platformCode, track.extraJson)
            if (platform.isNullOrEmpty()) return@withContext null

            val allPlugins = _plugins.value.ifEmpty { database.getPlugins().also { _plugins.value = it } }
            val enabledPlugins = allPlugins.filter { it.enabled }.sortedBy { it.priority }
            if (enabledPlugins.isEmpty()) {
                throw PluginExecutionException(
                    pluginId = platform,
                    pluginName = MusicPlatform.displayName(platform),
                    userMessage = "未启用任何 LX 音源，请先在「在线音源」中导入并启用"
                )
            }

            val candidates = enabledPlugins.filter { plugin ->
                platform in plugin.supportedPlatforms
            }
            if (candidates.isEmpty()) {
                throw PluginExecutionException(
                    pluginId = platform,
                    pluginName = MusicPlatform.displayName(platform),
                    userMessage = "已启用的 LX 音源均不支持「${MusicPlatform.displayName(platform)}」平台"
                )
            }

            val musicInfoJson = LxProtocolParser.normalizeLxMusicInfoJson(track, platform)
            var lastError: Throwable? = null

            for (plugin in candidates) {
                val script = readScript(plugin) ?: continue
                val detail = plugin.platformDetails.firstOrNull { it.platform == platform }
                val declaredQualities = detail?.qualities.orEmpty()
                val qualityChain = LxProtocolParser.resolveQualityPlan(effectiveQuality, declaredQualities)

                for (lxQuality in qualityChain) {
                    val resultJson = try {
                        runtimePool.invokeRequest(
                            plugin = plugin,
                            scriptContent = script,
                            platform = platform,
                            action = "musicUrl",
                            quality = lxQuality,
                            musicInfoJson = musicInfoJson
                        )
                    } catch (te: TimeoutCancellationException) {
                        Log.w(TAG, "LX musicUrl timed out for ${plugin.id} ($platform/$lxQuality)", te)
                        lastError = IOException("音源「${plugin.name}」解析超时", te)
                        continue
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "LX musicUrl failed for ${plugin.id} ($platform/$lxQuality)", t)
                        lastError = t
                        continue
                    }

                    val parsed = try {
                        LxProtocolParser.parseMusicUrlResult(
                            sourceId = plugin.id,
                            sourceName = plugin.name,
                            rawJson = resultJson,
                            requestedQuality = lxQuality
                        )
                    } catch (pe: PluginExecutionException) {
                        lastError = pe
                        null
                    }

                    if (parsed != null) {
                        streamCache.put(
                            trackId = track.id,
                            quality = effectiveQuality,
                            stream = parsed,
                            pluginId = plugin.id
                        )
                        return@withContext parsed
                    }
                }
            }

            if (lastError is PluginExecutionException) throw lastError
            val detailMsg = lastError?.let { LxProtocolParser.cleanJsErrorMessage(it.message) }
            throw PluginExecutionException(
                pluginId = platform,
                pluginName = MusicPlatform.displayName(platform),
                userMessage = if (!detailMsg.isNullOrBlank()) {
                    "${MusicPlatform.displayName(platform)} 换源解析失败：$detailMsg"
                } else {
                    "当前音源无法解析「${track.title}」的播放链接"
                },
                cause = lastError
            )
        }

    override suspend fun getLyrics(track: Track): PluginLyricResult? = withContext(Dispatchers.IO) {
        database.getCachedLyric(track.id, LYRIC_CACHE_TTL_MS)?.let { return@withContext it }

        val existing = inFlightLyrics[track.id]
        if (existing != null) return@withContext existing.await()

        val created = engineScope.async(start = CoroutineStart.LAZY) {
            try {
                val fetched = metadataHub.getLyrics(track) ?: fetchLyricsFromLxFallback(track)
                if (fetched != null && (!fetched.lrc.isNullOrBlank() || !fetched.tlyric.isNullOrBlank())) {
                    database.putCachedLyric(track.id, fetched)
                }
                fetched
            } finally {
                inFlightLyrics.remove(track.id)
            }
        }
        val winner = inFlightLyrics.putIfAbsent(track.id, created)
        if (winner != null) {
            created.cancel()
            return@withContext winner.await()
        }
        created.start()
        created.await()
    }

    private suspend fun fetchLyricsFromLxFallback(track: Track): PluginLyricResult? {
        val platform = MusicPlatform.normalizeCode(track.platformCode, track.extraJson) ?: return null
        val enabledPlugins = (_plugins.value.ifEmpty { database.getPlugins().also { _plugins.value = it } })
            .filter { it.enabled && platform in it.supportedPlatforms }
            .sortedBy { it.priority }

        val musicInfoJson = LxProtocolParser.normalizeLxMusicInfoJson(track, platform)
        for (plugin in enabledPlugins) {
            val detail = plugin.platformDetails.firstOrNull { it.platform == platform }
            if (detail != null && "lyric" !in detail.actions) continue
            val script = readScript(plugin) ?: continue
            val json = runCatching {
                runtimePool.invokeRequest(
                    plugin = plugin,
                    scriptContent = script,
                    platform = platform,
                    action = "lyric",
                    quality = null,
                    musicInfoJson = musicInfoJson
                )
            }.getOrNull() ?: continue
            val parsed = LxProtocolParser.parseLyricResult(json)
            if (parsed != null) return parsed
        }
        return null
    }

    override suspend fun getCharts(): List<PluginChart> = metadataHub.getCharts()

    override suspend fun getChartDetail(chart: PluginChart): List<Track> = metadataHub.getChartDetail(chart)

    override suspend fun getPlaylistDetail(playlist: PluginPlaylist, page: Int): List<Track> =
        playlist.tracks

    override suspend fun importPlaylist(urlOrId: String, platform: String?): PluginPlaylist? =
        metadataHub.importPlaylist(urlOrId, platform)

    override fun getPreferredQuality(): String {
        return prefs.getString(KEY_PREFERRED_QUALITY, OnlineSourceEngine.QUALITY_STANDARD)
            ?.takeIf { it in VALID_QUALITIES }
            ?: OnlineSourceEngine.QUALITY_STANDARD
    }

    override fun setPreferredQuality(quality: String) {
        val safe = if (quality in VALID_QUALITIES) quality else OnlineSourceEngine.QUALITY_STANDARD
        prefs.edit().putString(KEY_PREFERRED_QUALITY, safe).apply()
    }

    override fun invalidateStreamCache(trackId: String, quality: String?) {
        streamCache.invalidate(trackId, quality)
    }

    override fun clearCaches() {
        streamCache.clear()
        metadataHub.clearCaches()
        database.clearLyricCache()
    }

    override fun releaseIdleRuntime() {
        runtimePool.releaseAll()
        httpClient.connectionPool.evictAll()
    }

    private fun readScript(plugin: InstalledPlugin): String? {
        val file = File(plugin.scriptPath)
        return if (file.isFile && file.canRead()) file.readText(Charsets.UTF_8) else null
    }

    companion object {
        private const val TAG = "CairnOnlineEngine"
        private const val LYRIC_CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000L
        private const val MAX_SCRIPT_BYTES = 2 * 1024 * 1024L
        private const val KEY_PREFERRED_QUALITY = "preferred_online_quality"
        private val VALID_QUALITIES = setOf(
            OnlineSourceEngine.QUALITY_LOW,
            OnlineSourceEngine.QUALITY_STANDARD,
            OnlineSourceEngine.QUALITY_HIGH,
            OnlineSourceEngine.QUALITY_SUPER
        )
    }
}
