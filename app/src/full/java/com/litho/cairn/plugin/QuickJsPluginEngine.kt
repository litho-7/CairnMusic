package com.litho.cairn.plugin

import android.content.Context
import android.util.Base64
import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.quickJs
import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.flavor.OnlineSourceEngine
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

/**
 * Lightweight QuickJS-based third-party audio source plugin runtime (`full` flavor only).
 *
 * Memory design:
 * - Never initializes QuickJS on app startup.
 * - Executes each plugin call inside an isolated scoped `quickJs(Dispatchers.IO)` VM that is
 *   immediately closed once the call finishes, guaranteeing ~0MB native JS heap when idle or
 *   playing audio in the background.
 *
 * Protocol compatibility:
 * - Exposes `Cairn` and `QZMusic` global bridges (`http.request/get/post`, `crypto.md5/base64`).
 * - Supports plugin scripts exporting via `module.exports`, `globalThis.plugin`, or
 *   `globalThis.QZMusicPlugin` with `search`, `getMediaUrl`/`getPlayUrl`, and `getLyric`/`getLyrics`.
 */
class QuickJsPluginEngine(
    context: Context,
    private val database: CairnDatabaseHelper,
    private val httpClient: OkHttpClient
) : OnlineSourceEngine {

    private val pluginDir = File(context.filesDir, "js_plugins").apply { mkdirs() }

    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    override val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()

    override val isSupported: Boolean = true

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

            val metaJson = runPluginCall(
                script = trimmed,
                invocationJs = """
                    const __meta = {
                        id: String(__plugin.id || __plugin.platform || ""),
                        name: String(__plugin.name || __plugin.platform || ""),
                        version: String(__plugin.version || "1.0.0"),
                        author: String(__plugin.author || "Unknown"),
                        description: String(__plugin.description || "")
                    };
                    JSON.stringify(__meta);
                """.trimIndent()
            )
            val meta = JSONObject(metaJson)
            val fallbackId = fileNameHint
                ?.substringBeforeLast('.')
                ?.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                ?.takeIf { it.isNotBlank() }
                ?: "plugin_${System.currentTimeMillis()}"

            val pluginId = meta.optString("id").ifBlank { fallbackId }
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val name = meta.optString("name").ifBlank { pluginId }
            val version = meta.optString("version").ifBlank { "1.0.0" }
            val author = meta.optString("author").ifBlank { "Community" }
            val description = meta.optString("description")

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
                updatedAt = System.currentTimeMillis()
            )
            database.upsertPlugin(installed)
            _plugins.value = database.getPlugins()
            installed
        }
    }

    override suspend fun setPluginEnabled(pluginId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        database.setPluginEnabled(pluginId, enabled)
        _plugins.value = database.getPlugins()
    }

    override suspend fun uninstallPlugin(pluginId: String) = withContext(Dispatchers.IO) {
        val target = _plugins.value.firstOrNull { it.id == pluginId }
        if (target != null) {
            runCatching { File(target.scriptPath).delete() }
        }
        database.deletePlugin(pluginId)
        _plugins.value = database.getPlugins()
    }

    override suspend fun search(keyword: String, page: Int, pluginId: String?): List<Track> =
        withContext(Dispatchers.IO) {
            val query = keyword.trim()
            if (query.isEmpty()) return@withContext emptyList()

            val activePlugins = (_plugins.value.ifEmpty { database.getPlugins().also { _plugins.value = it } })
                .filter { it.enabled && (pluginId == null || it.id == pluginId) }

            if (activePlugins.isEmpty()) return@withContext emptyList()

            coroutineScope {
                activePlugins.map { plugin ->
                    async {
                        runCatching { searchSinglePlugin(plugin, query, page) }
                            .onFailure { Log.w(TAG, "Search failed for plugin ${plugin.id}", it) }
                            .getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
        }

    override suspend fun resolveStream(track: Track, quality: String): ResolvedStream? =
        withContext(Dispatchers.IO) {
            val pluginId = track.pluginId ?: return@withContext null
            val plugin = findPlugin(pluginId) ?: return@withContext null
            val script = readScript(plugin) ?: return@withContext null

            val trackJson = JSONObject().apply {
                put("id", track.sourceTrackId)
                put("title", track.title)
                put("name", track.title)
                put("artist", track.artist)
                put("singer", track.artist)
                put("album", track.album)
                put("duration", track.durationMs)
                put("artwork", track.artworkUri.orEmpty())
                put("extra", track.extraJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject())
            }.toString()

            val resultJson = runCatching {
                runPluginCall(
                    script = script,
                    invocationJs = """
                        const __fn = __plugin.getMediaUrl || __plugin.getPlayUrl || __plugin.getMediaSource;
                        if (typeof __fn !== 'function') {
                            JSON.stringify(null);
                        } else {
                            const __track = JSON.parse(${JSONObject.quote(trackJson)});
                            const __res = await __fn.call(__plugin, __track, ${JSONObject.quote(quality)});
                            JSON.stringify(__res ?? null);
                        }
                    """.trimIndent()
                )
            }.onFailure {
                Log.w(TAG, "resolveStream failed for ${track.id}", it)
            }.getOrNull() ?: return@withContext null

            parseResolvedStream(resultJson)
        }

    override suspend fun getLyrics(track: Track): PluginLyricResult? = withContext(Dispatchers.IO) {
        val pluginId = track.pluginId ?: return@withContext null
        val plugin = findPlugin(pluginId) ?: return@withContext null
        val script = readScript(plugin) ?: return@withContext null

        val trackJson = JSONObject().apply {
            put("id", track.sourceTrackId)
            put("title", track.title)
            put("artist", track.artist)
            put("album", track.album)
            put("extra", track.extraJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject())
        }.toString()

        val resultJson = runCatching {
            runPluginCall(
                script = script,
                invocationJs = """
                    const __fn = __plugin.getLyric || __plugin.getLyrics;
                    if (typeof __fn !== 'function') {
                        JSON.stringify(null);
                    } else {
                        const __track = JSON.parse(${JSONObject.quote(trackJson)});
                        const __res = await __fn.call(__plugin, __track);
                        JSON.stringify(__res ?? null);
                    }
                """.trimIndent()
            )
        }.getOrNull() ?: return@withContext null

        if (resultJson == "null" || resultJson.isBlank()) return@withContext null
        if (resultJson.startsWith("\"")) {
            val raw = JSONArray("[$resultJson]").optString(0)
            return@withContext PluginLyricResult(lrc = raw)
        }
        val obj = runCatching { JSONObject(resultJson) }.getOrNull() ?: return@withContext null
        PluginLyricResult(
            lrc = obj.optString("lrc").ifBlank { obj.optString("rawLrc").ifBlank { obj.optString("lyric") } }.ifBlank { null },
            tlyric = obj.optString("tlyric").ifBlank { obj.optString("translation") }.ifBlank { null }
        )
    }

    override fun releaseIdleRuntime() {
        // Scoped quickJs {} automatically releases native runtime after every call.
        // Also evict idle HTTP connections when UI goes to background.
        httpClient.connectionPool.evictAll()
    }

    override fun getSamplePluginScript(): String = SAMPLE_PLUGIN_TEMPLATE

    private suspend fun searchSinglePlugin(
        plugin: InstalledPlugin,
        keyword: String,
        page: Int
    ): List<Track> {
        val script = readScript(plugin) ?: return emptyList()
        val json = runPluginCall(
            script = script,
            invocationJs = """
                if (typeof __plugin.search !== 'function') {
                    "[]";
                } else {
                    const __res = await __plugin.search(${JSONObject.quote(keyword)}, $page);
                    const __list = Array.isArray(__res) ? __res : (__res && Array.isArray(__res.data) ? __res.data : []);
                    JSON.stringify(__list);
                }
            """.trimIndent()
        )
        return parseSearchTracks(plugin.id, json)
    }

    private suspend fun runPluginCall(script: String, invocationJs: String): String {
        return withTimeout(JS_EXECUTION_TIMEOUT_MS) {
            quickJs(Dispatchers.IO) {
                installBridge(this)

                val wrappedScript = """
                    (async () => {
                        const module = { exports: {} };
                        let exports = module.exports;
                        $script
                        const __plugin = (module.exports && Object.keys(module.exports).length > 0)
                            ? module.exports
                            : (globalThis.plugin || globalThis.QZMusicPlugin || exports || {});
                        return (async () => {
                            $invocationJs
                        })();
                    })();
                """.trimIndent()

                evaluate<String>(wrappedScript)
            }
        }
    }

    private suspend fun installBridge(qjs: QuickJs) {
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

        // Native HTTP bridge shared under `http`, `Cairn.http`, and `QZMusic.http`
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
        }

        // Alias globals for QZMusic / Cairn plugin ergonomics
        qjs.evaluate<Any?>(
            """
            globalThis.Cairn = { http: globalThis.http, crypto: globalThis.crypto };
            globalThis.QZMusic = { http: globalThis.http, crypto: globalThis.crypto };
            """.trimIndent()
        )
    }

    private suspend fun performHttpRequest(url: String, optionsJson: String?): String =
        withContext(Dispatchers.IO) {
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return@withContext JSONObject().apply {
                    put("status", 0)
                    put("error", "Unsupported URL scheme")
                    put("body", "")
                }.toString()
            }

            val options = optionsJson?.takeIf { it.isNotBlank() }?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
            val method = options?.optString("method", "GET")?.uppercase() ?: "GET"
            val builder = Request.Builder().url(url)

            val headersObj = options?.optJSONObject("headers")
            if (headersObj != null) {
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    builder.header(key, headersObj.optString(key))
                }
            }

            if (method == "POST" || method == "PUT") {
                val bodyStr = options?.optString("body").orEmpty()
                val contentType = headersObj?.optString("Content-Type")
                    ?.takeIf { it.isNotBlank() }
                    ?: "application/json; charset=utf-8"
                builder.method(method, bodyStr.toRequestBody(contentType.toMediaTypeOrNull()))
            } else {
                builder.get()
            }

            runCatching {
                httpClient.newCall(builder.build()).execute().use { response ->
                    val responseBody = response.body?.string().orEmpty()
                    JSONObject().apply {
                        put("status", response.code)
                        put("ok", response.isSuccessful)
                        put("body", responseBody)
                    }.toString()
                }
            }.getOrElse { ex ->
                JSONObject().apply {
                    put("status", 0)
                    put("ok", false)
                    put("error", ex.message ?: "Network error")
                    put("body", "")
                }.toString()
            }
        }

    private fun parseSearchTracks(pluginId: String, json: String): List<Track> {
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val result = ArrayList<Track>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val rawId = item.optString("id").ifBlank { item.optString("songId") }
            if (rawId.isBlank()) continue

            val title = item.optString("title").ifBlank { item.optString("name", "未知歌曲") }
            val artist = item.optString("artist").ifBlank { item.optString("singer", "未知艺术家") }
            val album = item.optString("album").ifBlank { item.optString("albumName", pluginId) }
            val rawDuration = item.optLong("duration", 0L)
            val durationMs = if (rawDuration in 1..3600) rawDuration * 1000L else rawDuration
            val artwork = item.optString("artwork")
                .ifBlank { item.optString("pic") }
                .ifBlank { item.optString("cover") }
                .ifBlank { null }
            val extra = item.optJSONObject("extra")?.toString() ?: item.toString()

            result.add(
                Track(
                    id = Track.pluginTrackId(pluginId, rawId),
                    sourceType = TrackSourceType.PLUGIN,
                    pluginId = pluginId,
                    sourceTrackId = rawId,
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = durationMs,
                    artworkUri = artwork,
                    extraJson = extra
                )
            )
        }
        return result
    }

    private fun parseResolvedStream(json: String): ResolvedStream? {
        if (json.isBlank() || json == "null") return null
        if (json.startsWith("\"")) {
            val url = JSONArray("[$json]").optString(0)
            return if (url.startsWith("http")) ResolvedStream(url = url) else null
        }
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val url = obj.optString("url").ifBlank { return null }
        val headers = LinkedHashMap<String, String>()
        obj.optJSONObject("headers")?.let { headerObj ->
            val keys = headerObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                headers[key] = headerObj.optString(key)
            }
        }
        return ResolvedStream(
            url = url,
            headers = headers,
            quality = obj.optString("quality").ifBlank { null },
            mimeType = obj.optString("mimeType").ifBlank { null }
        )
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

        val SAMPLE_PLUGIN_TEMPLATE = """
            // Cairn / QZMusic 风格轻量 JS 音源插件示例
            // 可使用全局对象 Cairn.http / QZMusic.http 与 Cairn.crypto
            module.exports = {
              id: "cairn_demo_source",
              name: "示例公开音源 (Demo)",
              version: "1.0.0",
              author: "Cairn",
              description: "用于验证 QuickJS 引擎、在线搜索与统一歌单集成的模板插件",

              async search(keyword, page) {
                // 实际插件中可调用:
                // const resp = JSON.parse(await QZMusic.http.get("https://api.example.com/search?q=" + encodeURIComponent(keyword)));
                return [
                  {
                    id: "demo_1",
                    title: keyword + " (示例曲目)",
                    artist: "Cairn Demo Source",
                    album: "QuickJS Runtime",
                    duration: 180000,
                    artwork: ""
                  }
                ];
              },

              async getMediaUrl(track, quality) {
                // 返回真实可播放音频直链与可选请求头
                return {
                  url: "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3",
                  headers: {
                    "User-Agent": "CairnPlayer/1.0"
                  },
                  quality: quality || "standard"
                };
              },

              async getLyric(track) {
                return {
                  lrc: "[00:00.00]欢迎使用 Cairn Full\n[00:04.00]这是一首来自 QuickJS 插件的示例曲目\n[00:09.00]在线曲目可直接收藏并加入统一歌单"
                };
              }
            };
        """.trimIndent()
    }
}
