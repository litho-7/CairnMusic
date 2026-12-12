package com.litho.cairn.plugin

import android.content.Context
import android.util.Base64
import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.quickJs
import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.PluginAuthResult
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginError
import com.litho.cairn.data.model.PluginLoginMethod
import com.litho.cairn.data.model.PluginLoginStatus
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.PluginQrCode
import com.litho.cairn.data.model.PluginQrStatus
import com.litho.cairn.data.model.PluginSearchResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.ui.me.MeFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight QuickJS-based audio source plugin runtime (`full` flavor only).
 *
 * Memory & security design:
 * - Never initializes QuickJS on app startup.
 * - Executes each plugin call inside an isolated scoped `quickJs(Dispatchers.IO)` VM that is
 *   immediately closed once the call finishes, guaranteeing ~0MB native JS heap when idle or
 *   playing audio in the background.
 * - Loads JS library shims (`qs`, `he`, `dayjs`, `crypto-js`, `cheerio`) from assets lazily
 *   only when requested by `require()`, and clears cached shim strings when UI goes to background.
 * - Enforces SSRF/private-network URL blocking and disables `eval` inside plugin scripts.
 */
class QuickJsPluginEngine(
    context: Context,
    private val database: CairnDatabaseHelper,
    private val httpClient: OkHttpClient
) : OnlineSourceEngine {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
    private val pluginDir = File(appContext.filesDir, "js_plugins").apply { mkdirs() }

    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    override val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()

    override val isSupported: Boolean = true

    internal fun createMarketRepository(): PluginMarketRepository =
        PluginMarketRepository(appContext, httpClient, this)

    private val streamCache = StreamUrlCache()
    private val shimAssetCache = ConcurrentHashMap<String, String>()
    private val inFlightLyrics = ConcurrentHashMap<String, CompletableDeferred<PluginLyricResult?>>()

    private data class CachedCharts(
        val signature: String,
        val charts: List<PluginChart>,
        val expiresAtMs: Long
    )

    private data class CachedChartTracks(
        val tracks: List<Track>,
        val expiresAtMs: Long
    )

    private data class CachedDailyRecommend(
        val signature: String,
        val tracks: List<Track>,
        val expiresAtMs: Long
    )

    private data class CachedUserPlaylists(
        val signature: String,
        val playlists: List<PluginPlaylist>,
        val expiresAtMs: Long
    )

    @Volatile
    private var chartListCache: CachedCharts? = null
    private val chartDetailCache = ConcurrentHashMap<String, CachedChartTracks>()

    @Volatile
    private var dailyRecommendCache: CachedDailyRecommend? = null

    @Volatile
    private var userPlaylistsCache: CachedUserPlaylists? = null
    private val playlistDetailCache = ConcurrentHashMap<String, CachedChartTracks>()

    override suspend fun reloadPlugins() = withContext(Dispatchers.IO) {
        _plugins.value = database.getPlugins()
    }

    override suspend fun installPluginScript(
        scriptContent: String,
        fileNameHint: String?
    ): Result<InstalledPlugin> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = scriptContent.trim()
            require(trimmed.isNotEmpty()) { "插件脚本内容不能为空" }

            val header = PluginResponseParser.parseLxScriptHeader(trimmed)
            val metaJson = runPluginCall(
                script = trimmed,
                pluginIdForEnv = null,
                invocationJs = """
                    const __lxPayload = globalThis.__cairnLx && globalThis.__cairnLx.initedPayload;
                    const __lxHandler = globalThis.__cairnLx && globalThis.__cairnLx.requestHandler;
                    const __isLx = typeof __plugin.search !== 'function' &&
                        typeof __plugin.getMediaSource !== 'function' &&
                        typeof __plugin.getMediaUrl !== 'function' &&
                        (Boolean(__lxPayload) || typeof __lxHandler === 'function');

                    if (__isLx) {
                        const __sourcesObj = (__lxPayload && __lxPayload.sources && typeof __lxPayload.sources === 'object')
                            ? __lxPayload.sources
                            : {};
                        const __lxKeys = Object.keys(__sourcesObj).filter((k) => Boolean(k));
                        const __firstSourceName = __lxKeys.length > 0 && __sourcesObj[__lxKeys[0]]
                            ? String(__sourcesObj[__lxKeys[0]].name || "")
                            : "";
                        const __meta = {
                            id: String(${JSONObject.quote(header.name.ifBlank { "" })} || __firstSourceName || ""),
                            name: String(${JSONObject.quote(header.name)} || __firstSourceName || ""),
                            version: String(${JSONObject.quote(header.version.ifBlank { "1.0.0" })}),
                            author: String(${JSONObject.quote(header.author.ifBlank { "LX Community" })}),
                            description: String(${JSONObject.quote(header.description)} || ("LX 兼容音源 (" + __lxKeys.join(", ") + ")")),
                            userVariables: [],
                            capabilities: {
                                loginMethods: [],
                                supportsLoginStatus: false,
                                supportsCharts: false,
                                supportsDailyRecommend: false,
                                supportsUserPlaylists: false,
                                supportsImportPlaylist: false,
                                supportsLxSource: true,
                                lxSources: __lxKeys
                            }
                        };
                        return JSON.stringify(__meta);
                    } else {
                        const __varsRaw = Array.isArray(__plugin.userVariables) ? __plugin.userVariables : [];
                        const __vars = __varsRaw
                            .filter((v) => v && (v.key || v.name))
                            .map((v) => ({
                                key: String(v.key || v.name || "").trim(),
                                name: String(v.name || v.key || "").trim(),
                                hint: String(v.hint || "")
                            }));
                        const __declaredLogin = Array.isArray(__plugin.loginMethods)
                            ? __plugin.loginMethods.map((m) => String(m || "").trim().toLowerCase())
                            : [];
                        const __methods = new Set(__declaredLogin);
                        if (typeof __plugin.loginByCookie === 'function') __methods.add('cookie');
                        if (typeof __plugin.loginByPassword === 'function') __methods.add('password');
                        if (typeof __plugin.loginByCaptcha === 'function') __methods.add('captcha');
                        if (typeof __plugin.getQrLoginKey === 'function' && typeof __plugin.checkQrLoginStatus === 'function') __methods.add('qr');
                        if (__methods.size === 0 && __vars.some((v) => v.key.toLowerCase().includes('cookie'))) {
                            __methods.add('cookie');
                        }
                        const __caps = {
                            loginMethods: Array.from(__methods),
                            supportsLoginStatus: typeof __plugin.getLoginStatus === 'function',
                            supportsCharts: typeof __plugin.getCharts === 'function' || typeof __plugin.getTopLists === 'function',
                            supportsDailyRecommend: typeof __plugin.getDailyRecommend === 'function' || typeof __plugin.getRecommendSongs === 'function',
                            supportsUserPlaylists: typeof __plugin.getUserPlaylists === 'function' || typeof __plugin.getUserSheets === 'function',
                            supportsImportPlaylist: typeof __plugin.importPlaylist === 'function' || typeof __plugin.importMusicSheet === 'function' || typeof __plugin.getMusicSheetInfo === 'function',
                            supportsLxSource: false,
                            lxSources: []
                        };
                        const __meta = {
                            id: String(__plugin.id || __plugin.platform || ""),
                            name: String(__plugin.name || __plugin.platform || ""),
                            version: String(__plugin.version || "1.0.0"),
                            author: String(__plugin.author || "Unknown"),
                            description: String(__plugin.description || ""),
                            userVariables: __vars,
                            capabilities: __caps
                        };
                        return JSON.stringify(__meta);
                    }
                """.trimIndent()
            )
            val meta = JSONObject(metaJson)
            val rawId = meta.optString("id")
            val pluginId = PluginResponseParser.deriveSafePluginId(rawId, fileNameHint)
            val name = meta.optString("name").ifBlank { pluginId }
            val version = meta.optString("version").ifBlank { "1.0.0" }
            val author = meta.optString("author").ifBlank { "Community" }
            val description = meta.optString("description")
            val userVars = PluginResponseParser.parseUserVariables(meta.optJSONArray("userVariables")?.toString())
            val capabilities = PluginResponseParser.parseCapabilities(meta.optJSONObject("capabilities"))

            val scriptFile = File(pluginDir, "$pluginId.js")
            scriptFile.writeText(trimmed, Charsets.UTF_8)

            val installed = InstalledPlugin(
                id = pluginId,
                name = name,
                version = version,
                author = author,
                description = description,
                enabled = true,
                scriptPath = scriptFile.absolutePath,
                updatedAt = System.currentTimeMillis(),
                userVariables = userVars,
                capabilities = capabilities
            )
            database.upsertPlugin(installed)
            invalidatePluginCaches(pluginId)
            _plugins.value = database.getPlugins()
            installed
        }
    }

    override suspend fun setPluginEnabled(pluginId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        database.setPluginEnabled(pluginId, enabled)
        invalidatePluginCaches(pluginId)
        _plugins.value = database.getPlugins()
    }

    override suspend fun uninstallPlugin(pluginId: String) = withContext(Dispatchers.IO) {
        val target = _plugins.value.firstOrNull { it.id == pluginId }
        if (target != null) {
            runCatching { File(target.scriptPath).delete() }
        }
        database.deletePlugin(pluginId)
        invalidatePluginCaches(pluginId)
        _plugins.value = database.getPlugins()
    }

    override suspend fun search(keyword: String, page: Int, pluginId: String?): List<Track> {
        return searchWithReport(keyword, page, pluginId).tracks
    }

    override suspend fun searchWithReport(
        keyword: String,
        page: Int,
        pluginId: String?
    ): PluginSearchResult = withContext(Dispatchers.IO) {
        val query = keyword.trim()
        if (query.isEmpty()) return@withContext PluginSearchResult(emptyList())

        val activePlugins = (_plugins.value.ifEmpty { database.getPlugins().also { _plugins.value = it } })
            .filter { it.enabled && (pluginId == null || it.id == pluginId) }

        if (activePlugins.isEmpty()) return@withContext PluginSearchResult(emptyList())

        coroutineScope {
            val perPlugin = activePlugins.map { plugin ->
                async {
                    try {
                        val tracks = searchSinglePlugin(plugin, query, page)
                        tracks to null
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "Search failed for plugin ${plugin.id}", t)
                        val msg = if (t is PluginExecutionException) {
                            t.userMessage
                        } else {
                            PluginResponseParser.cleanJsErrorMessage(t.message)
                        }
                        emptyList<Track>() to PluginError(
                            pluginId = plugin.id,
                            pluginName = plugin.name,
                            message = msg
                        )
                    }
                }
            }.awaitAll()

            PluginSearchResult(
                tracks = perPlugin.flatMap { it.first },
                errors = perPlugin.mapNotNull { it.second }
            )
        }
    }

    override suspend fun resolveStream(track: Track, quality: String): ResolvedStream? =
        withContext(Dispatchers.IO) {
            val effectiveQuality = quality.ifBlank { getPreferredQuality() }
            streamCache.get(track.id, effectiveQuality)?.let { return@withContext it }

            val pluginId = track.pluginId ?: return@withContext null
            val plugin = findPlugin(pluginId)
            val trackJson = PluginResponseParser.buildPluginTrackJson(track)

            var primaryError: PluginExecutionException? = null
            var resolved: ResolvedStream? = null

            if (plugin != null) {
                val script = readScript(plugin)
                if (script != null) {
                    if (plugin.capabilities.supportsLxSource) {
                        resolved = resolveViaLxPlugin(plugin, script, track, trackJson, effectiveQuality)
                    } else {
                        try {
                            resolved = invokeMediaSource(plugin, script, trackJson, effectiveQuality)
                                ?: if (effectiveQuality != OnlineSourceEngine.QUALITY_STANDARD) {
                                    invokeMediaSource(plugin, script, trackJson, OnlineSourceEngine.QUALITY_STANDARD)
                                } else {
                                    null
                                }
                        } catch (pe: PluginExecutionException) {
                            primaryError = pe
                        }
                    }
                }
            }

            // Fallback to any enabled LX custom source plugins when primary plugin cannot resolve stream
            if (resolved == null) {
                val lxFallbacks = activePluginsList(null).filter {
                    it.id != pluginId && it.capabilities.supportsLxSource
                }
                for (lxPlugin in lxFallbacks) {
                    val lxScript = readScript(lxPlugin) ?: continue
                    val candidate = runCatching {
                        resolveViaLxPlugin(lxPlugin, lxScript, track, trackJson, effectiveQuality)
                    }.getOrNull()
                    if (candidate != null) {
                        resolved = candidate
                        break
                    }
                }
            }

            if (resolved != null) {
                streamCache.put(
                    trackId = track.id,
                    quality = effectiveQuality,
                    stream = resolved,
                    pluginId = pluginId
                )
                return@withContext resolved
            }

            if (primaryError != null) throw primaryError
            null
        }

    private suspend fun resolveViaLxPlugin(
        plugin: InstalledPlugin,
        script: String,
        track: Track,
        trackJson: String,
        quality: String
    ): ResolvedStream? {
        val sources = PluginResponseParser.inferLxSourceCandidates(
            pluginId = track.pluginId,
            extraJson = track.extraJson,
            supportedSources = plugin.capabilities.lxSources
        )
        if (sources.isEmpty()) return null

        val lxQualities = when (quality) {
            OnlineSourceEngine.QUALITY_SUPER -> listOf("flac24bit", "flac", "320k", "128k")
            OnlineSourceEngine.QUALITY_HIGH -> listOf("flac", "320k", "128k")
            OnlineSourceEngine.QUALITY_STANDARD -> listOf("320k", "128k")
            else -> listOf("128k")
        }

        for (src in sources) {
            for (q in lxQualities) {
                val resultJson = runCatching {
                    runPluginCall(
                        script = script,
                        pluginIdForEnv = plugin.id,
                        invocationJs = """
                            const __handler = globalThis.__cairnLx && globalThis.__cairnLx.requestHandler;
                            if (typeof __handler !== 'function') {
                                return JSON.stringify(null);
                            } else {
                                const __raw = JSON.parse(${JSONObject.quote(trackJson)});
                                const __musicInfo = Object.assign({}, __raw, {
                                    id: __raw.id || ${JSONObject.quote(track.sourceTrackId)},
                                    songmid: __raw.songmid || __raw.mid || __raw.id || ${JSONObject.quote(track.sourceTrackId)},
                                    name: __raw.name || __raw.title || ${JSONObject.quote(track.title)},
                                    singer: __raw.singer || __raw.artist || ${JSONObject.quote(track.artist)},
                                    albumName: __raw.albumName || (typeof __raw.album === 'string' ? __raw.album : (__raw.album && __raw.album.name)) || ${JSONObject.quote(track.album)},
                                    interval: __raw.interval || Math.round((${track.durationMs}) / 1000)
                                });
                                const __res = await __handler({
                                    source: ${JSONObject.quote(src)},
                                    action: "musicUrl",
                                    info: {
                                        type: ${JSONObject.quote(q)},
                                        musicInfo: __musicInfo
                                    }
                                });
                                return JSON.stringify(__res ?? null);
                            }
                        """.trimIndent()
                    )
                }.onFailure {
                    Log.w(TAG, "LX musicUrl failed for ${plugin.id} ($src/$q)", it)
                }.getOrNull() ?: continue

                val parsed = runCatching {
                    PluginResponseParser.parseResolvedStream(plugin.id, plugin.name, resultJson)
                }.getOrNull()
                if (parsed != null) return parsed
            }
        }
        return null
    }

    private suspend fun invokeMediaSource(
        plugin: InstalledPlugin,
        script: String,
        trackJson: String,
        quality: String
    ): ResolvedStream? {
        val resultJson = try {
            runPluginCall(
                script = script,
                pluginIdForEnv = plugin.id,
                invocationJs = """
                    const __fn = __plugin.getMediaSource || __plugin.getMediaUrl || __plugin.getPlayUrl;
                    if (typeof __fn !== 'function') {
                        return JSON.stringify(null);
                    } else {
                        const __track = JSON.parse(${JSONObject.quote(trackJson)});
                        const __res = await __fn.call(__plugin, __track, ${JSONObject.quote(quality)});
                        return JSON.stringify(__res ?? null);
                    }
                """.trimIndent()
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "resolveStream failed for ${plugin.id}", t)
            throw PluginExecutionException(
                pluginId = plugin.id,
                pluginName = plugin.name,
                userMessage = "${plugin.name}：${PluginResponseParser.cleanJsErrorMessage(t.message)}",
                cause = t
            )
        }

        return PluginResponseParser.parseResolvedStream(plugin.id, plugin.name, resultJson)
    }

    override suspend fun getLyrics(track: Track): PluginLyricResult? = withContext(Dispatchers.IO) {
        database.getCachedLyric(track.id, LYRIC_CACHE_TTL_MS)?.let { return@withContext it }

        val existing = inFlightLyrics[track.id]
        if (existing != null) {
            return@withContext existing.await()
        }

        val deferred = CompletableDeferred<PluginLyricResult?>()
        val raced = inFlightLyrics.putIfAbsent(track.id, deferred)
        if (raced != null) {
            return@withContext raced.await()
        }

        try {
            val fetched = fetchLyricsFromPlugin(track)
            if (fetched != null && (!fetched.lrc.isNullOrBlank() || !fetched.tlyric.isNullOrBlank())) {
                database.putCachedLyric(track.id, fetched)
            }
            deferred.complete(fetched)
            fetched
        } catch (t: Throwable) {
            deferred.complete(null)
            if (t is CancellationException) throw t
            null
        } finally {
            inFlightLyrics.remove(track.id, deferred)
        }
    }

    private suspend fun fetchLyricsFromPlugin(track: Track): PluginLyricResult? {
        val pluginId = track.pluginId ?: return null
        val plugin = findPlugin(pluginId) ?: return null
        val script = readScript(plugin) ?: return null
        val trackJson = PluginResponseParser.buildPluginTrackJson(track)

        val resultJson = runCatching {
            runPluginCall(
                script = script,
                pluginIdForEnv = plugin.id,
                invocationJs = """
                    const __fn = __plugin.getLyric || __plugin.getLyrics;
                    if (typeof __fn !== 'function') {
                        return JSON.stringify(null);
                    } else {
                        const __track = JSON.parse(${JSONObject.quote(trackJson)});
                        const __res = await __fn.call(__plugin, __track);
                        return JSON.stringify(__res ?? null);
                    }
                """.trimIndent()
            )
        }.onFailure {
            Log.w(TAG, "getLyrics failed for ${track.id}", it)
        }.getOrNull() ?: return null

        if (resultJson == "null" || resultJson.isBlank()) return null
        if (resultJson.startsWith("\"")) {
            val raw = JSONArray("[$resultJson]").optString(0).ifBlank { null }
            return raw?.let { PluginLyricResult(lrc = it) }
        }
        val obj = runCatching { JSONObject(resultJson) }.getOrNull() ?: return null
        val lrc = obj.optString("lrc")
            .ifBlank { obj.optString("rawLrc") }
            .ifBlank { obj.optString("lyric") }
            .ifBlank { null }
        val tlyric = obj.optString("tlyric")
            .ifBlank { obj.optString("translation") }
            .ifBlank { obj.optString("trans") }
            .ifBlank { null }
        return if (lrc == null && tlyric == null) null else PluginLyricResult(lrc = lrc, tlyric = tlyric)
    }

    override suspend fun getCharts(): List<PluginChart> = withContext(Dispatchers.IO) {
        val activePlugins = (_plugins.value.ifEmpty { database.getPlugins().also { _plugins.value = it } })
            .filter { it.enabled }
        if (activePlugins.isEmpty()) return@withContext emptyList()

        val signature = activePlugins.joinToString("|") { "${it.id}:${it.updatedAt}" }
        val now = System.currentTimeMillis()
        chartListCache?.let { cached ->
            if (cached.signature == signature && now < cached.expiresAtMs) {
                return@withContext cached.charts
            }
        }

        val fetched = coroutineScope {
            activePlugins.map { plugin ->
                async {
                    runCatching { fetchPluginCharts(plugin) }
                        .onFailure { Log.w(TAG, "getCharts failed for ${plugin.id}", it) }
                        .getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }

        chartListCache = CachedCharts(
            signature = signature,
            charts = fetched,
            expiresAtMs = now + CHART_CACHE_TTL_MS
        )
        fetched
    }

    override suspend fun getChartDetail(chart: PluginChart): List<Track> = withContext(Dispatchers.IO) {
        if (chart.tracks.isNotEmpty()) return@withContext chart.tracks

        val cacheKey = "${chart.pluginId}:${chart.id}"
        val now = System.currentTimeMillis()
        chartDetailCache[cacheKey]?.let { cached ->
            if (now < cached.expiresAtMs) {
                return@withContext cached.tracks
            } else {
                chartDetailCache.remove(cacheKey)
            }
        }

        val plugin = findPlugin(chart.pluginId) ?: return@withContext emptyList()
        val script = readScript(plugin) ?: return@withContext emptyList()
        val topListJson = chart.extraJson ?: JSONObject().apply {
            put("id", chart.id)
            put("title", chart.title)
        }.toString()

        val resultJson = try {
            runPluginCall(
                script = script,
                pluginIdForEnv = plugin.id,
                invocationJs = """
                    const __fn = __plugin.getTopListDetail || __plugin.getChartDetail;
                    if (typeof __fn !== 'function') {
                        return "[]";
                    } else {
                        const __item = JSON.parse(${JSONObject.quote(topListJson)});
                        const __res = await __fn.call(__plugin, __item, 1);
                        if (Array.isArray(__res)) {
                            return JSON.stringify(__res);
                        } else if (__res && Array.isArray(__res.musicList)) {
                            return JSON.stringify(__res.musicList);
                        } else if (__res && Array.isArray(__res.tracks)) {
                            return JSON.stringify(__res.tracks);
                        } else if (__res && Array.isArray(__res.data)) {
                            return JSON.stringify(__res.data);
                        } else {
                            return "[]";
                        }
                    }
                """.trimIndent()
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "getChartDetail failed for ${chart.pluginId}/${chart.id}", t)
            throw PluginExecutionException(
                pluginId = plugin.id,
                pluginName = plugin.name,
                userMessage = "${plugin.name}：${PluginResponseParser.cleanJsErrorMessage(t.message)}",
                cause = t
            )
        }

        val tracks = PluginResponseParser.parseSearchTracks(plugin.id, resultJson)
        if (tracks.isNotEmpty()) {
            chartDetailCache[cacheKey] = CachedChartTracks(
                tracks = tracks,
                expiresAtMs = System.currentTimeMillis() + CHART_CACHE_TTL_MS
            )
        }
        tracks
    }

    override suspend fun getLoginStatus(pluginId: String): PluginLoginStatus? = withContext(Dispatchers.IO) {
        val plugin = findAnyPlugin(pluginId) ?: return@withContext null
        val script = readScript(plugin) ?: return@withContext null
        val json = runCatching {
            runPluginCall(
                script = script,
                pluginIdForEnv = plugin.id,
                invocationJs = """
                    if (typeof __plugin.getLoginStatus !== 'function') {
                        const __vars = env.getUserVariables();
                        const __hasCookie = Object.keys(__vars).some((k) => {
                            const kl = k.toLowerCase();
                            return (kl.includes('cookie') || kl === 'music_u' || kl === 'token') && String(__vars[k] || '').trim().length > 0;
                        });
                        return JSON.stringify(__hasCookie ? { loggedIn: true, summary: '已配置凭证' } : { loggedIn: false });
                    } else {
                        const __res = await __plugin.getLoginStatus();
                        return JSON.stringify(__res ?? null);
                    }
                """.trimIndent()
            )
        }.onFailure {
            Log.w(TAG, "getLoginStatus failed for $pluginId", it)
        }.getOrNull() ?: return@withContext null
        PluginResponseParser.parseLoginStatus(json)
    }

    override suspend fun logout(pluginId: String): Boolean = withContext(Dispatchers.IO) {
        val plugin = findAnyPlugin(pluginId) ?: return@withContext false
        val script = readScript(plugin) ?: return@withContext false
        runCatching {
            runPluginCall(
                script = script,
                pluginIdForEnv = plugin.id,
                invocationJs = """
                    if (typeof __plugin.logout === 'function') {
                        await __plugin.logout();
                    }
                    return "true";
                """.trimIndent()
            )
        }.onFailure {
            Log.w(TAG, "logout script hook failed for $pluginId", it)
        }
        database.removePluginEnvKeys(pluginId, DEFAULT_AUTH_ENV_KEYS)
        invalidatePluginCaches(pluginId)
        true
    }

    override suspend fun loginByCookie(pluginId: String, cookie: String): PluginAuthResult =
        withContext(Dispatchers.IO) {
            val trimmed = cookie.trim()
            if (trimmed.isEmpty()) {
                return@withContext PluginAuthResult(success = false, message = "Cookie 不能为空")
            }
            val plugin = findAnyPlugin(pluginId)
                ?: return@withContext PluginAuthResult(success = false, message = "未找到对应插件")
            val script = readScript(plugin)
                ?: return@withContext PluginAuthResult(success = false, message = "插件脚本文件不存在")

            val result = invokeAuthScript(plugin, script) {
                """
                    const __cookie = ${JSONObject.quote(trimmed)};
                    if (typeof __plugin.loginByCookie === 'function') {
                        const __res = await __plugin.loginByCookie(__cookie);
                        return JSON.stringify(__res ?? { success: false });
                    } else {
                        const __vars = Array.isArray(__plugin.userVariables) ? __plugin.userVariables : [];
                        const __target = __vars.find((v) => v && v.key && String(v.key).toLowerCase().includes('cookie'));
                        env.setUserVariable(__target ? __target.key : 'cookie', __cookie);
                        if (typeof __plugin.getLoginStatus === 'function') {
                            const __st = await __plugin.getLoginStatus();
                            return JSON.stringify({ success: Boolean(__st && __st.loggedIn), status: __st, message: (__st && __st.loggedIn) ? 'Cookie 登录成功' : 'Cookie 验证失败' });
                        } else {
                            return JSON.stringify({ success: true, message: '已保存 Cookie', status: { loggedIn: true, summary: 'Cookie 已配置' } });
                        }
                    }
                """.trimIndent()
            }
            if (result.success) invalidatePluginCaches(plugin.id)
            result
        }

    override suspend fun loginByPassword(
        pluginId: String,
        account: String,
        password: String,
        countryCode: String
    ): PluginAuthResult = withContext(Dispatchers.IO) {
        val acc = account.trim()
        if (acc.isEmpty() || password.isEmpty()) {
            return@withContext PluginAuthResult(success = false, message = "账号和密码不能为空")
        }
        val plugin = findAnyPlugin(pluginId)
            ?: return@withContext PluginAuthResult(success = false, message = "未找到对应插件")
        val script = readScript(plugin)
            ?: return@withContext PluginAuthResult(success = false, message = "插件脚本文件不存在")

        val payloadJson = JSONObject().apply {
            put("account", acc)
            put("password", password)
            put("countryCode", countryCode.ifBlank { "86" })
        }.toString()

        val result = invokeAuthScript(plugin, script) {
            """
                if (typeof __plugin.loginByPassword !== 'function') {
                    return JSON.stringify({ success: false, message: '该插件未实现密码登录' });
                } else {
                    const __payload = JSON.parse(${JSONObject.quote(payloadJson)});
                    const __res = await __plugin.loginByPassword(__payload);
                    return JSON.stringify(__res ?? { success: false });
                }
            """.trimIndent()
        }
        if (result.success) invalidatePluginCaches(plugin.id)
        result
    }

    override suspend fun sendVerifyCode(
        pluginId: String,
        phone: String,
        countryCode: String
    ): PluginAuthResult = withContext(Dispatchers.IO) {
        val cleanPhone = phone.trim()
        if (cleanPhone.isEmpty()) {
            return@withContext PluginAuthResult(success = false, message = "手机号不能为空")
        }
        val plugin = findAnyPlugin(pluginId)
            ?: return@withContext PluginAuthResult(success = false, message = "未找到对应插件")
        val script = readScript(plugin)
            ?: return@withContext PluginAuthResult(success = false, message = "插件脚本文件不存在")

        val payloadJson = JSONObject().apply {
            put("phone", cleanPhone)
            put("countryCode", countryCode.ifBlank { "86" })
        }.toString()

        invokeAuthScript(plugin, script) {
            """
                const __fn = __plugin.sendVerifyCode || __plugin.sendCaptcha;
                if (typeof __fn !== 'function') {
                    return JSON.stringify({ success: false, message: '该插件未实现发送验证码' });
                } else {
                    const __payload = JSON.parse(${JSONObject.quote(payloadJson)});
                    const __res = await __fn.call(__plugin, __payload);
                    return JSON.stringify(__res ?? { success: false });
                }
            """.trimIndent()
        }
    }

    override suspend fun loginByCaptcha(
        pluginId: String,
        phone: String,
        captcha: String,
        countryCode: String
    ): PluginAuthResult = withContext(Dispatchers.IO) {
        val cleanPhone = phone.trim()
        val cleanCode = captcha.trim()
        if (cleanPhone.isEmpty() || cleanCode.isEmpty()) {
            return@withContext PluginAuthResult(success = false, message = "手机号和验证码不能为空")
        }
        val plugin = findAnyPlugin(pluginId)
            ?: return@withContext PluginAuthResult(success = false, message = "未找到对应插件")
        val script = readScript(plugin)
            ?: return@withContext PluginAuthResult(success = false, message = "插件脚本文件不存在")

        val payloadJson = JSONObject().apply {
            put("phone", cleanPhone)
            put("captcha", cleanCode)
            put("countryCode", countryCode.ifBlank { "86" })
        }.toString()

        val result = invokeAuthScript(plugin, script) {
            """
                if (typeof __plugin.loginByCaptcha !== 'function') {
                    return JSON.stringify({ success: false, message: '该插件未实现验证码登录' });
                } else {
                    const __payload = JSON.parse(${JSONObject.quote(payloadJson)});
                    const __res = await __plugin.loginByCaptcha(__payload);
                    return JSON.stringify(__res ?? { success: false });
                }
            """.trimIndent()
        }
        if (result.success) invalidatePluginCaches(plugin.id)
        result
    }

    override suspend fun createQrLogin(pluginId: String): PluginQrCode? = withContext(Dispatchers.IO) {
        val plugin = findAnyPlugin(pluginId) ?: return@withContext null
        val script = readScript(plugin) ?: return@withContext null
        val json = runCatching {
            runPluginCall(
                script = script,
                pluginIdForEnv = plugin.id,
                invocationJs = """
                    if (typeof __plugin.getQrLoginKey !== 'function') {
                        return JSON.stringify(null);
                    } else {
                        const __res = await __plugin.getQrLoginKey();
                        return JSON.stringify(__res ?? null);
                    }
                """.trimIndent()
            )
        }.onFailure {
            Log.w(TAG, "createQrLogin failed for $pluginId", it)
        }.getOrNull() ?: return@withContext null
        PluginResponseParser.parseQrCode(json)
    }

    override suspend fun checkQrLoginStatus(pluginId: String, key: String): PluginQrStatus =
        withContext(Dispatchers.IO) {
            val plugin = findAnyPlugin(pluginId)
                ?: return@withContext PluginQrStatus(PluginQrStatus.ERROR, "未找到插件")
            val script = readScript(plugin)
                ?: return@withContext PluginQrStatus(PluginQrStatus.ERROR, "插件脚本缺失")
            val json = runCatching {
                runPluginCall(
                    script = script,
                    pluginIdForEnv = plugin.id,
                    invocationJs = """
                        if (typeof __plugin.checkQrLoginStatus !== 'function') {
                            return JSON.stringify({ status: 'error', message: '未实现扫码轮询方法' });
                        } else {
                            const __res = await __plugin.checkQrLoginStatus(${JSONObject.quote(key)});
                            return JSON.stringify(__res ?? { status: 'error' });
                        }
                    """.trimIndent()
                )
            }.getOrElse { ex ->
                return@withContext PluginQrStatus(
                    status = PluginQrStatus.ERROR,
                    message = PluginResponseParser.cleanJsErrorMessage(ex.message)
                )
            }
            val parsed = PluginResponseParser.parseQrStatus(json)
            if (parsed.status == PluginQrStatus.CONFIRMED) {
                invalidatePluginCaches(plugin.id)
            }
            parsed
        }

    override suspend fun getDailyRecommend(pluginId: String?, forceRefresh: Boolean): List<Track> =
        withContext(Dispatchers.IO) {
            val activePlugins = activePluginsList(pluginId)
                .filter { it.capabilities.supportsDailyRecommend }
            if (activePlugins.isEmpty()) return@withContext emptyList()

            val signature = activePlugins.joinToString("|") { "${it.id}:${it.updatedAt}" }
            val now = System.currentTimeMillis()
            if (!forceRefresh && pluginId == null) {
                dailyRecommendCache?.let { cached ->
                    if (cached.signature == signature && now < cached.expiresAtMs) {
                        return@withContext cached.tracks
                    }
                }
            }

            val fetched = coroutineScope {
                activePlugins.map { plugin ->
                    async {
                        runCatching { fetchPluginDailyRecommend(plugin) }
                            .onFailure { Log.w(TAG, "getDailyRecommend failed for ${plugin.id}", it) }
                            .getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }

            if (pluginId == null && fetched.isNotEmpty()) {
                dailyRecommendCache = CachedDailyRecommend(
                    signature = signature,
                    tracks = fetched,
                    expiresAtMs = now + CHART_CACHE_TTL_MS
                )
            }
            fetched
        }

    override suspend fun getUserPlaylists(pluginId: String?, forceRefresh: Boolean): List<PluginPlaylist> =
        withContext(Dispatchers.IO) {
            val activePlugins = activePluginsList(pluginId)
                .filter { it.capabilities.supportsUserPlaylists }
            if (activePlugins.isEmpty()) return@withContext emptyList()

            val signature = activePlugins.joinToString("|") { "${it.id}:${it.updatedAt}" }
            val now = System.currentTimeMillis()
            if (!forceRefresh && pluginId == null) {
                userPlaylistsCache?.let { cached ->
                    if (cached.signature == signature && now < cached.expiresAtMs) {
                        return@withContext cached.playlists
                    }
                }
            }

            val fetched = coroutineScope {
                activePlugins.map { plugin ->
                    async {
                        runCatching { fetchPluginUserPlaylists(plugin) }
                            .onFailure { Log.w(TAG, "getUserPlaylists failed for ${plugin.id}", it) }
                            .getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }

            if (pluginId == null) {
                userPlaylistsCache = CachedUserPlaylists(
                    signature = signature,
                    playlists = fetched,
                    expiresAtMs = now + USER_PLAYLIST_CACHE_TTL_MS
                )
            }
            fetched
        }

    override suspend fun getPlaylistDetail(playlist: PluginPlaylist, page: Int): List<Track> =
        withContext(Dispatchers.IO) {
            if (playlist.tracks.isNotEmpty() && page <= 1) return@withContext playlist.tracks

            val cacheKey = "${playlist.pluginId}:${playlist.id}:$page"
            val now = System.currentTimeMillis()
            playlistDetailCache[cacheKey]?.let { cached ->
                if (now < cached.expiresAtMs) {
                    return@withContext cached.tracks
                } else {
                    playlistDetailCache.remove(cacheKey)
                }
            }

            val plugin = findPlugin(playlist.pluginId) ?: return@withContext emptyList()
            val script = readScript(plugin) ?: return@withContext emptyList()
            val itemJson = playlist.extraJson ?: JSONObject().apply {
                put("id", playlist.id)
                put("title", playlist.title)
            }.toString()

            val resultJson = try {
                runPluginCall(
                    script = script,
                    pluginIdForEnv = plugin.id,
                    invocationJs = """
                        const __fn = __plugin.getPlaylistDetail || __plugin.getMusicSheetInfo;
                        if (typeof __fn !== 'function') {
                            return "[]";
                        } else {
                            const __item = JSON.parse(${JSONObject.quote(itemJson)});
                            const __res = await __fn.call(__plugin, __item, $page);
                            return JSON.stringify(__res ?? []);
                        }
                    """.trimIndent()
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "getPlaylistDetail failed for ${playlist.pluginId}/${playlist.id}", t)
                throw PluginExecutionException(
                    pluginId = plugin.id,
                    pluginName = plugin.name,
                    userMessage = "${plugin.name}：${PluginResponseParser.cleanJsErrorMessage(t.message)}",
                    cause = t
                )
            }

            val tracks = PluginResponseParser.parseSearchTracks(plugin.id, resultJson)
            if (tracks.isNotEmpty()) {
                playlistDetailCache[cacheKey] = CachedChartTracks(
                    tracks = tracks,
                    expiresAtMs = System.currentTimeMillis() + CHART_CACHE_TTL_MS
                )
            }
            tracks
        }

    override suspend fun importPlaylist(urlOrId: String, pluginId: String?): PluginPlaylist? =
        withContext(Dispatchers.IO) {
            val query = urlOrId.trim()
            if (query.isEmpty()) return@withContext null
            val candidates = activePluginsList(pluginId)
                .filter { it.capabilities.supportsImportPlaylist }
            for (plugin in candidates) {
                val script = readScript(plugin) ?: continue
                val resultJson = runCatching {
                    runPluginCall(
                        script = script,
                        pluginIdForEnv = plugin.id,
                        invocationJs = """
                            const __fn = __plugin.importPlaylist || __plugin.importMusicSheet || __plugin.getMusicSheetInfo;
                            if (typeof __fn !== 'function') {
                                return JSON.stringify(null);
                            } else {
                                const __arg = ${JSONObject.quote(query)};
                                const __res = await __fn.call(__plugin, __fn === __plugin.getMusicSheetInfo ? { id: __arg } : __arg, 1);
                                return JSON.stringify(__res ?? null);
                            }
                        """.trimIndent()
                    )
                }.onFailure {
                    Log.w(TAG, "importPlaylist failed for ${plugin.id}", it)
                }.getOrNull() ?: continue
                val parsed = PluginResponseParser.parseSinglePlaylist(plugin.id, plugin.name, resultJson)
                if (parsed != null) return@withContext parsed
            }
            null
        }

    override suspend fun getPluginEnv(pluginId: String): Map<String, String> = withContext(Dispatchers.IO) {
        database.getPluginEnv(pluginId)
    }

    override suspend fun setPluginEnv(pluginId: String, values: Map<String, String>) =
        withContext(Dispatchers.IO) {
            database.setPluginEnv(pluginId, values)
            invalidatePluginCaches(pluginId)
        }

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
        chartListCache = null
        chartDetailCache.clear()
        dailyRecommendCache = null
        userPlaylistsCache = null
        playlistDetailCache.clear()
        shimAssetCache.clear()
        database.clearLyricCache()
    }

    override fun releaseIdleRuntime() {
        // Scoped quickJs {} automatically releases native runtime after every call.
        // Evict idle HTTP connections and unload cached JS shim strings when UI goes to background.
        httpClient.connectionPool.evictAll()
        shimAssetCache.clear()
    }

    override fun getSamplePluginScript(): String = SAMPLE_PLUGIN_TEMPLATE

    private suspend fun invokeAuthScript(
        plugin: InstalledPlugin,
        script: String,
        invocationBuilder: () -> String
    ): PluginAuthResult {
        return try {
            val json = runPluginCall(
                script = script,
                pluginIdForEnv = plugin.id,
                invocationJs = invocationBuilder()
            )
            PluginResponseParser.parseAuthResult(json)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Auth script failed for ${plugin.id}", t)
            PluginAuthResult(
                success = false,
                message = PluginResponseParser.cleanJsErrorMessage(t.message)
            )
        }
    }

    private suspend fun fetchPluginDailyRecommend(plugin: InstalledPlugin): List<Track> {
        val script = readScript(plugin) ?: return emptyList()
        val json = runPluginCall(
            script = script,
            pluginIdForEnv = plugin.id,
            invocationJs = """
                const __fn = __plugin.getDailyRecommend || __plugin.getRecommendSongs;
                if (typeof __fn !== 'function') {
                    return "[]";
                } else {
                    const __res = await __fn.call(__plugin);
                    return JSON.stringify(__res ?? []);
                }
            """.trimIndent()
        )
        return PluginResponseParser.parseSearchTracks(plugin.id, json)
    }

    private suspend fun fetchPluginUserPlaylists(plugin: InstalledPlugin): List<PluginPlaylist> {
        val script = readScript(plugin) ?: return emptyList()
        val json = runPluginCall(
            script = script,
            pluginIdForEnv = plugin.id,
            invocationJs = """
                const __fn = __plugin.getUserPlaylists || __plugin.getUserSheets;
                if (typeof __fn !== 'function') {
                    return "[]";
                } else {
                    const __res = await __fn.call(__plugin);
                    return JSON.stringify(__res ?? []);
                }
            """.trimIndent()
        )
        return PluginResponseParser.parsePluginPlaylists(plugin.id, plugin.name, json)
    }

    private suspend fun fetchPluginCharts(plugin: InstalledPlugin): List<PluginChart> {
        val script = readScript(plugin) ?: return emptyList()
        val json = runPluginCall(
            script = script,
            pluginIdForEnv = plugin.id,
            invocationJs = """
                const __fn = __plugin.getCharts || __plugin.getTopLists;
                if (typeof __fn !== 'function') {
                    return "[]";
                } else {
                    const __res = await __fn.call(__plugin);
                    return JSON.stringify(__res ?? []);
                }
            """.trimIndent()
        )
        return PluginResponseParser.parseCharts(plugin.id, plugin.name, json)
    }

    private suspend fun searchSinglePlugin(
        plugin: InstalledPlugin,
        keyword: String,
        page: Int
    ): List<Track> {
        val script = readScript(plugin) ?: return emptyList()
        val json = runPluginCall(
            script = script,
            pluginIdForEnv = plugin.id,
            invocationJs = """
                if (typeof __plugin.search !== 'function') {
                    return "[]";
                } else {
                    const __res = await __plugin.search(${JSONObject.quote(keyword)}, $page, "music");
                    return JSON.stringify(__res ?? []);
                }
            """.trimIndent()
        )
        return PluginResponseParser.parseSearchTracks(plugin.id, json)
    }

    private suspend fun runPluginCall(
        script: String,
        pluginIdForEnv: String?,
        invocationJs: String
    ): String {
        val envJson = if (!pluginIdForEnv.isNullOrBlank()) {
            val envMap = database.getPluginEnv(pluginIdForEnv)
            if (envMap.isEmpty()) "{}" else JSONObject(envMap).toString()
        } else {
            "{}"
        }
        val bootstrapJs = loadBootstrapAsset()
        val envMutated = booleanArrayOf(false)
        val header = PluginResponseParser.parseLxScriptHeader(script)
        val scriptInfoJson = JSONObject().apply {
            put("name", header.name)
            put("description", header.description)
            put("version", header.version)
            put("author", header.author)
            put("homepage", header.homepage)
        }.toString()

        var callResult: String? = null
        var callError: String? = null
        val callResolved = booleanArrayOf(false)

        withTimeout(JS_EXECUTION_TIMEOUT_MS) {
            quickJs(Dispatchers.IO) {
                define("__cairnCall") {
                    function("resolve") { args ->
                        callResolved[0] = true
                        callResult = args.getOrNull(0)?.toString()
                    }
                    function("reject") { args ->
                        callResolved[0] = true
                        callError = args.getOrNull(0)?.toString() ?: "Plugin execution failed"
                    }
                }
                installBridge(
                    qjs = this,
                    envJson = envJson,
                    bootstrapJs = bootstrapJs,
                    pluginIdForEnv = pluginIdForEnv,
                    onEnvMutated = { envMutated[0] = true }
                )

                val wrappedScript = """
                    (() => {
                        const __resolveCall = globalThis.__cairnCall.resolve;
                        const __rejectCall = globalThis.__cairnCall.reject;
                        (async () => {
                            try {
                                if (globalThis.lx && globalThis.lx.currentScriptInfo) {
                                    Object.assign(globalThis.lx.currentScriptInfo, JSON.parse(${JSONObject.quote(scriptInfoJson)}), {
                                        rawScript: ${JSONObject.quote(script)}
                                    });
                                }
                                const __module = { exports: {} };
                                const __exports = __module.exports;
                                const __loader = new Function("module", "exports", "require", "__filename", "__dirname", ${JSONObject.quote(script)});
                                __loader(__module, __exports, globalThis.require, "/plugin.js", "/");
                                await Promise.resolve();
                                let __plugin = (__module.exports && Object.keys(__module.exports).length > 0)
                                    ? __module.exports
                                    : (globalThis.plugin || globalThis.CairnPlugin || __exports || {});
                                if (__plugin && __plugin.__esModule && __plugin.default && (typeof __plugin.default === 'object' || typeof __plugin.default === 'function')) {
                                    if (!__plugin.platform && !__plugin.search && !__plugin.getMediaSource && !__plugin.getMediaUrl) {
                                        __plugin = __plugin.default;
                                    }
                                }
                                const __out = await (async () => {
                                    $invocationJs
                                })();
                                __resolveCall(typeof __out === "string" ? __out : JSON.stringify(__out ?? null));
                            } catch (__err) {
                                const __msg = (__err && (__err.stack || __err.message)) ? String(__err.stack || __err.message) : String(__err);
                                __rejectCall(__msg);
                            }
                        })();
                    })();
                """.trimIndent()

                evaluate<Any?>(wrappedScript)
            }
        }
        if (envMutated[0] && !pluginIdForEnv.isNullOrBlank()) {
            invalidatePluginCaches(pluginIdForEnv)
        }
        callError?.let { throw IllegalStateException(it) }
        if (!callResolved[0]) {
            throw IllegalStateException("插件异步执行未完成（存在未兑现的 Promise）")
        }
        return callResult ?: "null"
    }

    private suspend fun installBridge(
        qjs: QuickJs,
        envJson: String,
        bootstrapJs: String,
        pluginIdForEnv: String?,
        onEnvMutated: () -> Unit
    ) {
        qjs.define("console") {
            function("log") { args ->
                Log.d(TAG, args.joinToString(" ") { it?.toString().orEmpty() })
            }
            function("warn") { args ->
                Log.w(TAG, args.joinToString(" ") { it?.toString().orEmpty() })
            }
            function("error") { args ->
                Log.e(TAG, args.joinToString(" ") { it?.toString().orEmpty() })
            }
        }

        // Native HTTP bridge shared under `http`, `fetch`, `axios`, and `Cairn.http`
        qjs.define("http") {
            asyncFunction("request") { args ->
                val url = args.getOrNull(0)?.toString().orEmpty()
                val optionsJson = args.getOrNull(1)?.toString()
                performHttpRequest(url, optionsJson)
            }
            asyncFunction("get") { args ->
                val url = args.getOrNull(0)?.toString().orEmpty()
                val headersJson = args.getOrNull(1)?.toString()
                val opts = JSONObject().apply {
                    put("method", "GET")
                    if (!headersJson.isNullOrBlank()) {
                        runCatching { put("headers", JSONObject(headersJson)) }
                    }
                }.toString()
                performHttpRequest(url, opts)
            }
            asyncFunction("post") { args ->
                val url = args.getOrNull(0)?.toString().orEmpty()
                val body = args.getOrNull(1)?.toString().orEmpty()
                val headersJson = args.getOrNull(2)?.toString()
                val opts = JSONObject().apply {
                    put("method", "POST")
                    put("body", body)
                    if (!headersJson.isNullOrBlank()) {
                        runCatching { put("headers", JSONObject(headersJson)) }
                    }
                }.toString()
                performHttpRequest(url, opts)
            }
        }

        qjs.define("crypto") {
            function("md5") { args ->
                val input = args.getOrNull(0)?.toString().orEmpty()
                md5Hex(input)
            }
            function("base64Encode") { args ->
                val input = args.getOrNull(0)?.toString().orEmpty()
                Base64.encodeToString(input.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            }
            function("base64Decode") { args ->
                val input = args.getOrNull(0)?.toString().orEmpty()
                String(Base64.decode(input, Base64.DEFAULT), Charsets.UTF_8)
            }
            function("rsaEncryptHex") { args ->
                val dataHex = args.getOrNull(0)?.toString().orEmpty()
                val publicKey = args.getOrNull(1)?.toString().orEmpty()
                val padding = args.getOrNull(2)?.toString() ?: "NoPadding"
                PluginCryptoBridge.rsaEncryptHex(dataHex, publicKey, padding)
            }
        }

        qjs.define("__cairnBridge") {
            function("loadShim") { args ->
                val key = args.getOrNull(0)?.toString().orEmpty()
                loadShimAsset(key)
            }
            function("getEnvJson") { _ -> envJson }
            function("setEnvVar") { args ->
                if (!pluginIdForEnv.isNullOrBlank()) {
                    val key = args.getOrNull(0)?.toString().orEmpty().trim()
                    val value = args.getOrNull(1)?.toString().orEmpty()
                    if (key.isNotEmpty()) {
                        database.upsertPluginEnvEntries(pluginIdForEnv, mapOf(key to value))
                        onEnvMutated()
                    }
                }
            }
            function("setEnvVarsJson") { args ->
                if (!pluginIdForEnv.isNullOrBlank()) {
                    val raw = args.getOrNull(0)?.toString().orEmpty()
                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                    if (obj != null) {
                        val map = LinkedHashMap<String, String>()
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            map[k] = obj.optString(k)
                        }
                        database.upsertPluginEnvEntries(pluginIdForEnv, map)
                        onEnvMutated()
                    }
                }
            }
            function("removeEnvVar") { args ->
                if (!pluginIdForEnv.isNullOrBlank()) {
                    val key = args.getOrNull(0)?.toString().orEmpty().trim()
                    if (key.isNotEmpty()) {
                        database.removePluginEnvKeys(pluginIdForEnv, listOf(key))
                        onEnvMutated()
                    }
                }
            }
            function("hash") { args ->
                val algo = args.getOrNull(0)?.toString().orEmpty()
                val dataHex = args.getOrNull(1)?.toString().orEmpty()
                PluginCryptoBridge.hashHex(algo, dataHex)
            }
            function("hmac") { args ->
                val algo = args.getOrNull(0)?.toString().orEmpty()
                val keyHex = args.getOrNull(1)?.toString().orEmpty()
                val dataHex = args.getOrNull(2)?.toString().orEmpty()
                PluginCryptoBridge.hmacHex(algo, keyHex, dataHex)
            }
            function("aes") { args ->
                val encrypt = args.getOrNull(0) as? Boolean ?: (args.getOrNull(0)?.toString() == "true")
                val mode = args.getOrNull(1)?.toString().orEmpty()
                val padding = args.getOrNull(2)?.toString().orEmpty()
                val keyHex = args.getOrNull(3)?.toString().orEmpty()
                val ivHex = args.getOrNull(4)?.toString()
                val dataHex = args.getOrNull(5)?.toString().orEmpty()
                PluginCryptoBridge.aesHex(encrypt, mode, padding, keyHex, ivHex, dataHex)
            }
            function("rsaEncryptHex") { args ->
                val dataHex = args.getOrNull(0)?.toString().orEmpty()
                val publicKey = args.getOrNull(1)?.toString().orEmpty()
                val padding = args.getOrNull(2)?.toString() ?: "NoPadding"
                PluginCryptoBridge.rsaEncryptHex(dataHex, publicKey, padding)
            }
            function("randomBytesHex") { args ->
                val size = (args.getOrNull(0) as? Number)?.toInt() ?: args.getOrNull(0)?.toString()?.toIntOrNull() ?: 16
                PluginCryptoBridge.randomBytesHex(size)
            }
            function("zlibInflateHex") { args ->
                val dataHex = args.getOrNull(0)?.toString().orEmpty()
                PluginCryptoBridge.zlibInflateHex(dataHex)
            }
            function("zlibDeflateHex") { args ->
                val dataHex = args.getOrNull(0)?.toString().orEmpty()
                PluginCryptoBridge.zlibDeflateHex(dataHex)
            }
            function("utf8ToHex") { args ->
                val input = args.getOrNull(0)?.toString().orEmpty()
                PluginCryptoBridge.bytesToHex(input.toByteArray(Charsets.UTF_8))
            }
            function("hexToUtf8") { args ->
                val hex = args.getOrNull(0)?.toString().orEmpty()
                String(PluginCryptoBridge.hexToBytes(hex), Charsets.UTF_8)
            }
            function("base64EncodeHex") { args ->
                val hex = args.getOrNull(0)?.toString().orEmpty()
                Base64.encodeToString(PluginCryptoBridge.hexToBytes(hex), Base64.NO_WRAP)
            }
            function("base64DecodeToHex") { args ->
                val b64 = args.getOrNull(0)?.toString().orEmpty()
                PluginCryptoBridge.bytesToHex(Base64.decode(b64, Base64.DEFAULT))
            }
        }

        qjs.evaluate<Any?>(bootstrapJs)
    }

    private fun loadBootstrapAsset(): String {
        return shimAssetCache.getOrPut("__bootstrap") {
            appContext.assets.open("js_shims/runtime_bootstrap.js").bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }
        }
    }

    private fun loadShimAsset(key: String): String {
        if (key !in ALLOWED_SHIM_KEYS) {
            throw SecurityException("Shim '$key' is not in allowlist")
        }
        return shimAssetCache.getOrPut(key) {
            appContext.assets.open("js_shims/$key.js").bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }
        }
    }

    private suspend fun performHttpRequest(url: String, optionsJson: String?): String =
        withContext(Dispatchers.IO) {
            when (val check = NetworkUrlValidator.validateUrl(url)) {
                is NetworkUrlValidator.ValidationResult.Blocked -> {
                    return@withContext JSONObject().apply {
                        put("status", 0)
                        put("statusText", "")
                        put("ok", false)
                        put("url", url)
                        put("headers", JSONObject())
                        put("error", check.reason)
                        put("body", "")
                    }.toString()
                }
                is NetworkUrlValidator.ValidationResult.Allowed -> Unit
            }

            val options = optionsJson?.takeIf { it.isNotBlank() }?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
            val method = options?.optString("method", "GET")
                ?.uppercase()
                ?.takeIf { it in SUPPORTED_HTTP_METHODS }
                ?: "GET"

            val builder = Request.Builder().url(url)
            val headersObj = options?.optJSONObject("headers")
            var explicitContentType: String? = null
            if (headersObj != null) {
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = headersObj.optString(key)
                    if (value.isNotEmpty()) {
                        builder.header(key, value)
                        if (key.equals("Content-Type", ignoreCase = true)) {
                            explicitContentType = value
                        }
                    }
                }
            }

            if (method == "POST" || method == "PUT" || method == "PATCH" || method == "DELETE") {
                val hasBody = options?.has("body") == true && !options.isNull("body")
                if (hasBody) {
                    val bodyStr = options?.optString("body").orEmpty()
                    val mediaType = (explicitContentType ?: "application/json; charset=utf-8").toMediaTypeOrNull()
                    builder.method(method, bodyStr.toRequestBody(mediaType))
                } else if (method == "POST" || method == "PUT" || method == "PATCH") {
                    val mediaType = (explicitContentType ?: "application/json; charset=utf-8").toMediaTypeOrNull()
                    builder.method(method, "".toRequestBody(mediaType))
                } else {
                    builder.method(method, null)
                }
            } else if (method == "HEAD") {
                builder.head()
            } else if (method == "OPTIONS") {
                builder.method("OPTIONS", null)
            } else {
                builder.get()
            }

            runCatching {
                httpClient.newCall(builder.build()).execute().use { response ->
                    val responseBody = readCappedBody(response)
                    val resHeaders = JSONObject()
                    val multimap = response.headers.toMultimap()
                    for ((name, values) in multimap) {
                        val lowerName = name.lowercase()
                        if (lowerName == "set-cookie" && values.size > 1) {
                            resHeaders.put(lowerName, JSONArray(values))
                        } else {
                            resHeaders.put(lowerName, values.joinToString(", "))
                        }
                    }
                    JSONObject().apply {
                        put("status", response.code)
                        put("statusText", response.message)
                        put("ok", response.isSuccessful)
                        put("url", response.request.url.toString())
                        put("headers", resHeaders)
                        put("body", responseBody)
                    }.toString()
                }
            }.getOrElse { ex ->
                JSONObject().apply {
                    put("status", 0)
                    put("statusText", "")
                    put("ok", false)
                    put("url", url)
                    put("headers", JSONObject())
                    put("error", ex.message ?: "Network error")
                    put("body", "")
                }.toString()
            }
        }

    private fun readCappedBody(response: okhttp3.Response): String {
        val body = response.body ?: return ""
        val source = body.source()
        source.request(MAX_HTTP_RESPONSE_BYTES + 1L)
        val buffer = source.buffer
        val count = minOf(buffer.size, MAX_HTTP_RESPONSE_BYTES.toLong())
        val bytes = buffer.readByteArray(count)
        return String(bytes, Charsets.UTF_8)
    }

    private fun invalidatePluginCaches(pluginId: String) {
        streamCache.invalidateByPlugin(pluginId)
        chartListCache = null
        dailyRecommendCache = null
        userPlaylistsCache = null
        val prefix = "$pluginId:"
        chartDetailCache.keys.removeAll { it.startsWith(prefix) }
        playlistDetailCache.keys.removeAll { it.startsWith(prefix) }
    }

    private fun activePluginsList(pluginId: String?): List<InstalledPlugin> {
        return (_plugins.value.ifEmpty { database.getPlugins().also { _plugins.value = it } })
            .filter { it.enabled && (pluginId == null || it.id == pluginId) }
    }

    private fun findAnyPlugin(pluginId: String): InstalledPlugin? {
        val current = _plugins.value.ifEmpty { database.getPlugins().also { _plugins.value = it } }
        return current.firstOrNull { it.id == pluginId }
    }

    private fun findPlugin(pluginId: String): InstalledPlugin? {
        val current = _plugins.value.ifEmpty { database.getPlugins().also { _plugins.value = it } }
        return current.firstOrNull { it.id == pluginId && it.enabled }
    }

    private fun readScript(plugin: InstalledPlugin): String? {
        val file = File(plugin.scriptPath)
        return if (file.isFile && file.canRead()) file.readText(Charsets.UTF_8) else null
    }

    private fun md5Hex(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "CairnQuickJs"
        private const val JS_EXECUTION_TIMEOUT_MS = 12_000L
        private const val MAX_HTTP_RESPONSE_BYTES = 4 * 1024 * 1024 // 4MB cap
        private const val CHART_CACHE_TTL_MS = 10 * 60 * 1000L // 10 minutes
        private const val USER_PLAYLIST_CACHE_TTL_MS = 5 * 60 * 1000L // 5 minutes
        private const val LYRIC_CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000L // 7 days
        private const val KEY_PREFERRED_QUALITY = "preferred_online_quality"

        private val DEFAULT_AUTH_ENV_KEYS = listOf("cookie", "Cookie", "MUSIC_U", "token", "userId", "nickname", "avatarUrl")
        private val ALLOWED_SHIM_KEYS = setOf("qs", "he", "dayjs", "crypto-js", "cheerio", "big-integer")
        private val SUPPORTED_HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
        private val VALID_QUALITIES = setOf(
            OnlineSourceEngine.QUALITY_LOW,
            OnlineSourceEngine.QUALITY_STANDARD,
            OnlineSourceEngine.QUALITY_HIGH,
            OnlineSourceEngine.QUALITY_SUPER
        )

        val SAMPLE_PLUGIN_TEMPLATE = """
            // Cairn 通用 CommonJS 音源插件示例 (兼容 MusicFree 协议)
            // 支持 require("axios" / "qs" / "he" / "dayjs" / "crypto-js" / "cheerio")、fetch、Cairn.http 与 env.getUserVariables()
            const dayjs = require("dayjs");

            module.exports = {
              id: "cairn_demo_source",
              platform: "示例公开音源 (Demo)",
              version: "1.1.0",
              author: "Cairn",
              description: "用于验证 QuickJS 运行时垫片、榜单、歌词缓存与统一歌单集成的模板插件",
              userVariables: [
                { key: "apiToken", name: "API Token (可选)", hint: "示例配置项，可在脚本内通过 env.getUserVariables() 读取" }
              ],

              async search(keyword, page, type) {
                if (type && type !== "music") return { isEnd: true, data: [] };
                return {
                  isEnd: true,
                  data: [
                    {
                      id: "demo_1",
                      title: keyword + " (示例曲目)",
                      artist: "Cairn Demo Source",
                      album: "QuickJS Runtime · " + dayjs().format("YYYY"),
                      duration: "03:32",
                      artwork: ""
                    }
                  ]
                };
              },

              async getMediaSource(musicItem, quality) {
                return {
                  url: "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3",
                  headers: {
                    "User-Agent": "CairnPlayer/1.0"
                  },
                  quality: quality || "standard"
                };
              },

              async getLyric(musicItem) {
                return {
                  rawLrc: "[00:00.00]欢迎使用 Cairn\n[00:04.00]这是一首来自通用 JS 插件的示例曲目\n[00:09.00]在线曲目支持直接收藏、歌词缓存与加入统一歌单"
                };
              },

              async getTopLists() {
                return [
                  {
                    title: "Cairn 示例榜单",
                    data: [
                      { id: "demo_hot", title: "示例热门榜", description: "点击加载示例榜单曲目" }
                    ]
                  }
                ];
              },

              async getTopListDetail(topListItem) {
                return {
                  musicList: [
                    {
                      id: "demo_chart_1",
                      title: "SoundHelix Sample #1",
                      artist: "Cairn Demo Source",
                      album: topListItem.title || "示例热门榜",
                      duration: 372
                    }
                  ]
                };
              },

              // --- 可选：账号登录与个人内容接口示例 ---
              loginMethods: ["qr", "captcha", "password", "cookie"],

              async getLoginStatus() {
                const vars = env.getUserVariables();
                if (vars.cookie) {
                  return { loggedIn: true, nickname: vars.nickname || "Demo 用户", summary: "已登录示例会话" };
                }
                return { loggedIn: false };
              },

              async logout() {
                env.removeUserVariable("cookie");
                env.removeUserVariable("nickname");
              },

              async loginByCookie(cookie) {
                env.setUserVariables({ cookie: String(cookie || "").trim(), nickname: "Cookie 用户" });
                return { success: true, message: "Cookie 登录成功", status: { loggedIn: true, nickname: "Cookie 用户" } };
              },

              async loginByPassword({ account, password }) {
                if (!account || !password) return { success: false, message: "请输入账号密码" };
                env.setUserVariables({ cookie: "DEMO_SESSION_" + account, nickname: account });
                return { success: true, message: "密码登录成功", status: { loggedIn: true, nickname: account } };
              },

              async sendVerifyCode({ phone }) {
                return { success: true, message: "示例验证码 123456 已发送到 " + phone };
              },

              async loginByCaptcha({ phone, captcha }) {
                if (captcha !== "123456") return { success: false, message: "示例验证码为 123456" };
                env.setUserVariables({ cookie: "DEMO_SMS_" + phone, nickname: phone });
                return { success: true, message: "验证码登录成功", status: { loggedIn: true, nickname: phone } };
              },

              async getQrLoginKey() {
                return { key: "demo_qr_key", qrUrl: "https://example.com/cairn-demo-qr?k=demo_qr_key" };
              },

              async checkQrLoginStatus(key) {
                env.setUserVariables({ cookie: "DEMO_QR_" + key, nickname: "扫码用户" });
                return { status: "confirmed", message: "示例扫码登录成功", nickname: "扫码用户" };
              },

              async getDailyRecommend() {
                return [
                  {
                    id: "demo_daily_1",
                    title: "今日示例推荐 · SoundHelix #2",
                    artist: "Cairn Demo Source",
                    album: "每日推荐",
                    duration: 425
                  }
                ];
              },

              async getUserPlaylists() {
                const vars = env.getUserVariables();
                if (!vars.cookie) return [];
                return [
                  {
                    id: "demo_user_pl_1",
                    title: (vars.nickname || "我的") + " 的示例收藏",
                    creator: vars.nickname || "Demo 用户",
                    trackCount: 1,
                    musicList: [
                      {
                        id: "demo_pl_track_1",
                        title: "SoundHelix Sample #3",
                        artist: "Cairn Demo Source",
                        album: "示例歌单",
                        duration: 344
                      }
                    ]
                  }
                ];
              }
            };
        """.trimIndent()
    }
}
