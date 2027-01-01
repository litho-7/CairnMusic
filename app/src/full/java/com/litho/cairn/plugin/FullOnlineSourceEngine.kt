package com.litho.cairn.plugin

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.data.local.AudioTechnicalInfo
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.model.DownloadTrackResult
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.PluginSearchResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.flavor.PluginBackupEntry
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.plugin.lx.LxProtocolParser
import com.litho.cairn.plugin.lx.LxRequestTimeoutException
import com.litho.cairn.plugin.lx.LxRuntimePool
import com.litho.cairn.plugin.metadata.CustomMetadataProvider
import com.litho.cairn.plugin.metadata.MetadataServiceConfig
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** `full` flavor engine pairing a user-configured metadata endpoint with the QuickJS LX 2.0 pool. */
class FullOnlineSourceEngine(
    context: Context,
    private val database: CairnDatabaseHelper,
    private val httpClient: OkHttpClient
) : OnlineSourceEngine {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
    private val sourceDir = File(appContext.filesDir, "lx_sources").apply { mkdirs() }

    private val metadataHub = NativeMetadataHub(httpClient) { getMetadataServices() }
    private val runtimePool = LxRuntimePool(httpClient)
    private val streamCache = StreamUrlCache()
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightLyrics = ConcurrentHashMap<String, Deferred<PluginLyricResult?>>()
    private val scriptCache = ConcurrentHashMap<String, CachedScript>()
    private val streamTechInfoCache = ConcurrentHashMap<String, AudioTechnicalInfo>()
    private val artCacheDir = File(appContext.cacheDir, "cairn_remote_art")
    @Volatile
    private var audioDiskCacheRef: com.litho.cairn.flavor.AudioDiskCache? = null

    internal fun attachAudioDiskCache(cache: com.litho.cairn.flavor.AudioDiskCache?) {
        audioDiskCacheRef = cache
    }

    private data class CachedScript(
        val path: String,
        val length: Long,
        val lastModified: Long,
        val content: String,
        val sha256: String
    )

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
            val existing = database.getPlugins()
            val canonicalIncomingUrl = sourceUrl?.takeIf { it.isNotBlank() }?.let(SourceHubParser::canonicalUrlKey)
            val previousByUrl = if (canonicalIncomingUrl != null) {
                existing.firstOrNull { installed ->
                    val installedUrl = installed.sourceUrl
                    installedUrl != null && SourceHubParser.canonicalUrlKey(installedUrl) == canonicalIncomingUrl
                }
            } else {
                null
            }
            val derivedId = LxProtocolParser.deriveSafePluginId(rawName, fileNameHint, sourceUrl)
            val idTakenByAnother = previousByUrl == null &&
                canonicalIncomingUrl != null &&
                existing.any { it.id == derivedId }
            val pluginId = when {
                previousByUrl != null -> previousByUrl.id
                idTakenByAnother -> "${derivedId.take(48)}_${LxProtocolParser.shortHash(canonicalIncomingUrl!!)}"
                else -> derivedId
            }
            val displayName = header.name.ifBlank { pluginId }
            val version = header.version.ifBlank { "1.0.0" }
            val author = header.author.ifBlank { "LX Community" }
            val platformCodes = inspection.platforms.map { it.platform }.distinct()
            val description = header.description.ifBlank {
                "LX 2.0 音源 (${platformCodes.joinToString("/") { MusicPlatform.displayName(it) }})"
            }

            val previous = previousByUrl ?: existing.firstOrNull { it.id == pluginId }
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
            scriptCache.remove(pluginId)
            runtimePool.evict(pluginId)
            streamCache.clear()
            _plugins.value = database.getPlugins()
            CairnLogger.i(TAG, "Installed plugin id=${installed.id} version=${installed.version}")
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
        CairnLogger.i(TAG, "Set plugin enabled id=$pluginId enabled=$enabled")
        database.setPluginEnabled(pluginId, enabled)
        if (!enabled) {
            scriptCache.remove(pluginId)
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
        CairnLogger.i(TAG, "Uninstalling plugin id=$pluginId")
        val target = (_plugins.value.ifEmpty { database.getPlugins() }).firstOrNull { it.id == pluginId }
        if (target != null) {
            runCatching { File(target.scriptPath).delete() }
        }
        scriptCache.remove(pluginId)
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
                val cachedScript = readScriptCached(plugin) ?: continue
                val detail = plugin.platformDetails.firstOrNull { it.platform == platform }
                val declaredQualities = detail?.qualities.orEmpty()
                val qualityChain = LxProtocolParser.resolveQualityPlan(effectiveQuality, declaredQualities)

                for (lxQuality in qualityChain) {
                    val resultJson = try {
                        runtimePool.invokeRequest(
                            plugin = plugin,
                            scriptContent = cachedScript.content,
                            platform = platform,
                            action = "musicUrl",
                            quality = lxQuality,
                            musicInfoJson = musicInfoJson,
                            precomputedScriptHash = cachedScript.sha256
                        )
                    } catch (te: TimeoutCancellationException) {
                        CairnLogger.w(TAG, "LX musicUrl timed out for ${plugin.id} ($platform/$lxQuality)", te)
                        lastError = IOException("音源「${plugin.name}」解析超时", te)
                        break
                    } catch (te: LxRequestTimeoutException) {
                        CairnLogger.w(TAG, "LX musicUrl timed out for ${plugin.id} ($platform/$lxQuality)", te)
                        lastError = IOException("音源「${plugin.name}」解析超时", te)
                        break
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        CairnLogger.w(TAG, "LX musicUrl failed for ${plugin.id} ($platform/$lxQuality)", t)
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
                if (fetched != null && (!fetched.lrc.isNullOrBlank() || !fetched.tlyric.isNullOrBlank() || !fetched.verbatim.isNullOrBlank())) {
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
            val cachedScript = readScriptCached(plugin) ?: continue
            val json = runCatching {
                runtimePool.invokeRequest(
                    plugin = plugin,
                    scriptContent = cachedScript.content,
                    platform = platform,
                    action = "lyric",
                    quality = null,
                    musicInfoJson = musicInfoJson,
                    precomputedScriptHash = cachedScript.sha256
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

    fun getMetadataServices(): List<MetadataServiceConfig> {
        val raw = prefs.getString(KEY_METADATA_SERVICES, null)
        if (!raw.isNullOrBlank()) {
            return CustomMetadataProvider.parseConfigs(raw)
        }
        val legacyUrl = prefs.getString(KEY_METADATA_BASE_URL, "").orEmpty().trim()
        val normalized = CustomMetadataProvider.normalizeEndpointUrl(legacyUrl) ?: return emptyList()
        val migrated = listOf(
            MetadataServiceConfig(
                id = "legacy",
                name = CustomMetadataProvider.defaultNameFromUrl(normalized),
                provider = "custom",
                baseUrl = normalized,
                enabled = true
            )
        )
        saveMetadataServices(migrated)
        return migrated
    }

    fun saveMetadataServices(services: List<MetadataServiceConfig>) {
        prefs.edit()
            .putString(KEY_METADATA_SERVICES, CustomMetadataProvider.serializeConfigs(services))
            .remove(KEY_METADATA_BASE_URL)
            .apply()
        metadataHub.clearCaches()
    }

    fun upsertMetadataService(
        existingId: String?,
        name: String,
        provider: String,
        rawUrl: String,
        rawHeadersJson: String = "",
        rawScript: String = ""
    ): Result<MetadataServiceConfig> {
        val script = rawScript.trim()
        val trimmedUrl = rawUrl.trim()
        val normalized = if (trimmedUrl.isNotEmpty()) {
            val norm = CustomMetadataProvider.normalizeEndpointUrl(trimmedUrl)
                ?: return Result.failure(IllegalArgumentException("基础地址须以 http:// 或 https:// 开头"))
            if (NetworkUrlValidator.validateUrl(norm) !is NetworkUrlValidator.ValidationResult.Allowed) {
                return Result.failure(IllegalArgumentException("地址被安全策略拦截，请输入公网 http/https 地址"))
            }
            norm
        } else {
            ""
        }
        if (normalized.isEmpty() && script.isEmpty()) {
            return Result.failure(IllegalArgumentException("基础地址与解析脚本至少填写一项"))
        }
        val headers = CustomMetadataProvider.parseHeadersJson(rawHeadersJson)
            .getOrElse { return Result.failure(it) }
        val cleanName = name.trim().ifEmpty {
            if (normalized.isNotEmpty()) CustomMetadataProvider.defaultNameFromUrl(normalized) else "自定义脚本服务"
        }
        val cleanProvider = provider.trim().ifEmpty { "custom" }
        val current = getMetadataServices().toMutableList()
        val index = existingId?.let { id -> current.indexOfFirst { it.id == id } } ?: -1
        val saved = if (index >= 0) {
            current[index].copy(
                name = cleanName,
                provider = cleanProvider,
                baseUrl = normalized,
                headers = headers,
                script = script
            ).also { current[index] = it }
        } else {
            MetadataServiceConfig(
                name = cleanName,
                provider = cleanProvider,
                baseUrl = normalized,
                headers = headers,
                script = script,
                enabled = true
            ).also { current.add(it) }
        }
        saveMetadataServices(current)
        return Result.success(saved)
    }

    fun importMetadataServicesJson(rawJson: String): Result<Int> {
        val imported = CustomMetadataProvider.parseImportJson(rawJson)
            .getOrElse { return Result.failure(it) }
        val current = getMetadataServices().toMutableList()
        for (item in imported) {
            val idx = current.indexOfFirst { it.id == item.id }
            if (idx >= 0) {
                current[idx] = item
            } else {
                current.add(item)
            }
        }
        saveMetadataServices(current)
        return Result.success(imported.size)
    }

    fun setMetadataServiceEnabled(id: String, enabled: Boolean) {
        val updated = getMetadataServices().map { if (it.id == id) it.copy(enabled = enabled) else it }
        saveMetadataServices(updated)
    }

    fun deleteMetadataService(id: String) {
        val updated = getMetadataServices().filterNot { it.id == id }
        saveMetadataServices(updated)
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

    override fun exportMetadataServicesJson(): String? {
        return prefs.getString(KEY_METADATA_SERVICES, null)?.takeIf { it.isNotBlank() }
    }

    override fun importMetadataServicesJsonBackup(rawJson: String): Boolean {
        val imported = CustomMetadataProvider.parseImportJson(rawJson).getOrElse { return false }
        saveMetadataServices(imported)
        return true
    }

    override fun exportSourceHubBackupJson(): String? {
        return createSourceHubRepository().exportBackupJson()
    }

    override fun importSourceHubBackupJson(rawJson: String): Boolean {
        return createSourceHubRepository().importBackupJson(rawJson)
    }

    override fun exportInstalledPluginsBackup(): List<PluginBackupEntry> {
        val installed = database.getPlugins()
        if (installed.isEmpty()) return emptyList()
        val out = ArrayList<PluginBackupEntry>(installed.size)
        for (plugin in installed) {
            val file = plugin.scriptPath
                ?.takeIf { it.isNotBlank() }
                ?.let(::File)
                ?.takeIf { it.isFile }
                ?: File(sourceDir, "${plugin.id}.js").takeIf { it.isFile }
                ?: continue
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            if (bytes.isEmpty()) continue
            val safeFileName = "${plugin.id}.js".replace(Regex("""[^\w.\-]"""), "_")
            out.add(
                PluginBackupEntry(
                    id = plugin.id,
                    fileName = safeFileName,
                    scriptBytes = bytes,
                    enabled = plugin.enabled,
                    priority = plugin.priority,
                    sourceUrl = plugin.sourceUrl
                )
            )
        }
        return out
    }

    override suspend fun importInstalledPluginsBackup(entries: List<PluginBackupEntry>): Int =
        withContext(Dispatchers.IO) {
            if (entries.isEmpty()) return@withContext 0
            val sortedEntries = entries.sortedBy { it.priority }
            val importedOrderedIds = ArrayList<String>(sortedEntries.size)
            var count = 0
            for (entry in sortedEntries) {
                val scriptText = String(entry.scriptBytes, Charsets.UTF_8)
                val result = installPluginScript(
                    scriptContent = scriptText,
                    fileNameHint = entry.fileName,
                    sourceUrl = entry.sourceUrl
                )
                result.onSuccess { plugin ->
                    database.setPluginEnabled(plugin.id, entry.enabled)
                    if (!entry.enabled) {
                        scriptCache.remove(plugin.id)
                        runtimePool.evict(plugin.id)
                    }
                    importedOrderedIds.add(plugin.id)
                    count++
                }.onFailure { err ->
                    CairnLogger.w(TAG, "Failed to restore plugin backup entry ${entry.fileName}", err)
                }
            }
            if (importedOrderedIds.isNotEmpty()) {
                val remainingIds = database.getPlugins()
                    .map { it.id }
                    .filterNot { it in importedOrderedIds }
                database.updatePluginPriorities(importedOrderedIds + remainingIds)
                streamCache.clear()
                _plugins.value = database.getPlugins()
            }
            count
        }

    override suspend fun downloadTrack(
        track: Track,
        quality: String,
        replaceTrack: Track?
    ): Result<DownloadTrackResult> = withContext(Dispatchers.IO) {
        runCatching {
            val effectiveQuality = quality.takeIf { it in VALID_QUALITIES } ?: getPreferredQuality()
            val resolved = resolveStream(track, effectiveQuality)
                ?: throw IOException("未获取到「${track.title}」的可下载音频地址")

            val tempFile = File(appContext.cacheDir, "cairn_dl_${System.currentTimeMillis()}.tmp")
            var detectedContentType: String? = null
            try {
                val reqBuilder = Request.Builder().url(resolved.url).get()
                resolved.headers.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
                }
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("下载失败（HTTP ${resp.code}）")
                    }
                    val body = resp.body ?: throw IOException("下载响应为空")
                    detectedContentType = resp.header("Content-Type")
                    body.byteStream().use { input ->
                        tempFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }

                if (!tempFile.exists() || tempFile.length() < 1024L) {
                    throw IOException("下载的音频文件不完整")
                }

                val (ext, mime) = detectAudioFormat(tempFile, detectedContentType, resolved.url)
                val resolvedQuality = resolved.quality?.takeIf { it.isNotBlank() } ?: effectiveQuality
                val marker = CairnOnlineMarker.fromTrack(track, resolvedQuality)
                // Rename temp file with proper extension so format heuristics match, then write Cairn comment tag
                val taggedFile = File(appContext.cacheDir, "cairn_tagged_${System.currentTimeMillis()}.$ext")
                if (!tempFile.renameTo(taggedFile)) {
                    tempFile.copyTo(taggedFile, overwrite = true)
                    tempFile.delete()
                }
                try {
                    val coverArt = fetchCoverArtForDownload(track.artworkUri)
                    CairnTrackMetadataTag.writeCairnMarker(
                        file = taggedFile,
                        marker = marker,
                        track = track,
                        coverArtBytes = coverArt?.first,
                        coverMimeType = coverArt?.second
                    )
                    val baseFileName = replaceTrack?.filePath
                        ?.let { File(it).nameWithoutExtension }
                        ?.takeIf { it.isNotBlank() }
                        ?.let(::sanitizeFileName)
                        ?: sanitizeFileName("${track.title} - ${track.artist}")
                    val safeFileName = "$baseFileName.$ext"
                    val downloadResult = saveToPublicMusicFolder(
                        sourceFile = taggedFile,
                        displayName = safeFileName,
                        mimeType = mime,
                        quality = resolvedQuality,
                        track = track,
                        replaceTrack = replaceTrack
                    )
                    saveSidecarLyricsForDownload(track, downloadResult, safeFileName)
                    downloadResult
                } finally {
                    taggedFile.delete()
                }
            } finally {
                tempFile.delete()
            }
        }
    }

    private fun detectAudioFormat(file: File, contentType: String?, url: String): Pair<String, String> {
        val header = ByteArray(12)
        runCatching {
            file.inputStream().use { it.read(header) }
        }
        val headStr = String(header, 0, 4, Charsets.US_ASCII)
        if (headStr == "fLaC") return "flac" to "audio/flac"
        if (headStr.startsWith("ID3")) return "mp3" to "audio/mpeg"
        if (headStr == "OggS") return "ogg" to "audio/ogg"
        if (String(header, 4, 4, Charsets.US_ASCII) == "ftyp") return "m4a" to "audio/mp4"

        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return "mp3" to "audio/mpeg"

        val lowerMime = contentType?.lowercase().orEmpty()
        val lowerUrl = url.substringBefore('?').lowercase()
        return when {
            lowerMime.contains("flac") || lowerUrl.endsWith(".flac") -> "flac" to "audio/flac"
            lowerMime.contains("mp4") || lowerMime.contains("aac") || lowerUrl.endsWith(".m4a") -> "m4a" to "audio/mp4"
            lowerMime.contains("ogg") || lowerUrl.endsWith(".ogg") -> "ogg" to "audio/ogg"
            else -> "mp3" to "audio/mpeg"
        }
    }

    private fun sanitizeFileName(raw: String): String {
        return raw.replace(SANITIZE_FILE_NAME_REGEX, "_")
            .trim()
            .take(120)
            .ifEmpty { "CairnTrack_${System.currentTimeMillis()}" }
    }

    private fun fetchCoverArtForDownload(artworkUrl: String?): Pair<ByteArray, String>? {
        val url = artworkUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: return null
        if (NetworkUrlValidator.validateUrl(url) !is NetworkUrlValidator.ValidationResult.Allowed) {
            return null
        }
        return runCatching {
            val cacheFile = File(artCacheDir, sha256Short(url))
            if (cacheFile.isFile && cacheFile.length() in 1L..MAX_COVER_BYTES) {
                val cachedBytes = cacheFile.readBytes()
                return@runCatching cachedBytes to CairnTrackMetadataTag.detectImageMimeType(cachedBytes)
            }
            val request = Request.Builder().url(url).get().build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body ?: return@use null
                val source = body.source()
                if (source.request(MAX_COVER_BYTES + 1L)) return@use null
                val buffer = source.buffer
                if (buffer.size !in 1L..MAX_COVER_BYTES) return@use null
                val bytes = buffer.readByteArray()
                runCatching {
                    artCacheDir.mkdirs()
                    cacheFile.writeBytes(bytes)
                }
                val headerMime = response.header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase()
                    ?.takeIf { it == "image/jpeg" || it == "image/png" || it == "image/webp" }
                val mime = headerMime ?: CairnTrackMetadataTag.detectImageMimeType(bytes)
                bytes to mime
            }
        }.onFailure {
            CairnLogger.w(TAG, "Failed to fetch cover art for download url=$url", it)
        }.getOrNull()
    }

    private fun sha256Short(input: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return buildString(24) {
            for (i in 0 until minOf(12, digest.size)) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_DIGITS[b ushr 4])
                append(HEX_DIGITS[b and 0x0F])
            }
        }
    }

    override suspend fun probeStreamTechnicalInfo(
        track: Track,
        quality: String
    ): AudioTechnicalInfo? = withContext(Dispatchers.IO) {
        if (!track.isOnline) return@withContext null
        val effectiveQuality = quality.takeIf { it in VALID_QUALITIES } ?: getPreferredQuality()
        val cacheKey = "${track.id}@$effectiveQuality"
        streamTechInfoCache[cacheKey]?.let { return@withContext it }

        audioDiskCacheRef?.readCachedPrefix(track.id, effectiveQuality, 64)?.let { prefix ->
            CairnTrackMetadataTag.parseFlacStreamInfo(prefix)?.let { cachedInfo ->
                streamTechInfoCache[cacheKey] = cachedInfo
                return@withContext cachedInfo
            }
        }

        val resolved = streamCache.get(track.id, effectiveQuality)
            ?: return@withContext null
        val reqBuilder = Request.Builder()
            .url(resolved.url)
            .header("Range", "bytes=0-63")
            .get()
        resolved.headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank() && !k.equals("Range", ignoreCase = true)) {
                reqBuilder.header(k, v)
            }
        }
        val probed = runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@use null
                val body = resp.body ?: return@use null
                val source = body.source()
                source.request(64L)
                val available = source.buffer.size.coerceAtMost(64L).toInt()
                if (available < 26) return@use null
                val header = source.buffer.readByteArray(available.toLong())
                CairnTrackMetadataTag.parseFlacStreamInfo(header)
            }
        }.onFailure {
            CairnLogger.w(TAG, "Stream technical probe failed for ${track.id}", it)
        }.getOrNull()

        if (probed != null) {
            streamTechInfoCache[cacheKey] = probed
        }
        probed
    }

    private suspend fun saveSidecarLyricsForDownload(
        track: Track,
        downloadResult: DownloadTrackResult,
        audioFileName: String
    ) {
        val lyrics = runCatching { getLyrics(track) }
            .onFailure { CairnLogger.w(TAG, "Failed to fetch lyrics for download ${track.id}", it) }
            .getOrNull() ?: return
        val baseName = audioFileName.substringBeforeLast('.')
        if (baseName.isBlank()) return

        val sidecars = LinkedHashMap<String, String>()
        val verbatim = lyrics.verbatim?.trim()?.takeIf { it.isNotEmpty() }
        val lrc = lyrics.lrc?.trim()?.takeIf { it.isNotEmpty() }
        val tlyric = lyrics.tlyric?.trim()?.takeIf { it.isNotEmpty() }

        if (verbatim != null) {
            val ext = detectVerbatimSidecarExtension(verbatim)
            sidecars["$baseName.$ext"] = verbatim
        }
        if (lrc != null) {
            sidecars["$baseName.lrc"] = lrc
        }
        if (tlyric != null) {
            sidecars["$baseName.trans.lrc"] = tlyric
        }
        if (sidecars.isEmpty()) return

        val parentDir = downloadResult.filePath
            .takeIf { it.startsWith("/") }
            ?.let { File(it).parentFile }

        for ((fileName, content) in sidecars) {
            val bytes = content.toByteArray(Charsets.UTF_8)
            if (bytes.isEmpty()) continue
            writeSidecarFile(parentDir, fileName, bytes)
        }
    }

    private fun detectVerbatimSidecarExtension(raw: String): String {
        val trimmed = raw.trimStart()
        return when {
            trimmed.contains("<p", ignoreCase = true) && trimmed.contains("<span", ignoreCase = true) -> "ttml"
            trimmed.contains("LyricContent=", ignoreCase = true) -> "qrc"
            trimmed.startsWith("krc1") -> "krc"
            KRC_TAG_DETECT_REGEX.containsMatchIn(trimmed) -> "krc"
            else -> "yrc"
        }
    }

    private fun writeSidecarFile(parentDir: File?, fileName: String, bytes: ByteArray) {
        if (parentDir != null) {
            val directWritten = runCatching {
                if ((parentDir.exists() || parentDir.mkdirs()) && parentDir.canWrite()) {
                    val dest = File(parentDir, fileName)
                    if (!dest.exists() || dest.length() == 0L) {
                        dest.writeBytes(bytes)
                        MediaScannerConnection.scanFile(
                            appContext,
                            arrayOf(dest.absolutePath),
                            null,
                            null
                        )
                    }
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (directWritten) return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val resolver = appContext.contentResolver
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val relPath = "${Environment.DIRECTORY_MUSIC}/Cairn/"
                val exists = resolver.query(
                    collection,
                    arrayOf(MediaStore.Files.FileColumns._ID),
                    "${MediaStore.Files.FileColumns.DISPLAY_NAME} = ? AND ${MediaStore.Files.FileColumns.RELATIVE_PATH} LIKE ?",
                    arrayOf(fileName, "%Cairn%"),
                    null
                )?.use { cursor -> cursor.moveToFirst() } == true
                if (exists) return@runCatching

                val cv = ContentValues().apply {
                    put(MediaStore.Files.FileColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.Files.FileColumns.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.Files.FileColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.Files.FileColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, cv) ?: return@runCatching
                try {
                    resolver.openOutputStream(uri)?.use { out -> out.write(bytes) }
                        ?: throw IOException("Unable to open output stream for $fileName")
                    val done = ContentValues().apply {
                        put(MediaStore.Files.FileColumns.IS_PENDING, 0)
                    }
                    resolver.update(uri, done, null, null)
                } catch (t: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw t
                }
            }.onFailure {
                CairnLogger.w(TAG, "Failed to write sidecar lyric $fileName via MediaStore", it)
            }
        }
    }

    private fun saveToPublicMusicFolder(
        sourceFile: File,
        displayName: String,
        mimeType: String,
        quality: String,
        track: Track,
        replaceTrack: Track? = null
    ): DownloadTrackResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val relPath = "${Environment.DIRECTORY_MUSIC}/Cairn/"
            val oldUri = replaceTrack?.contentUri
                ?.takeIf { it.startsWith("content://") }
                ?.let { android.net.Uri.parse(it) }
            val oldPath = replaceTrack?.filePath
            val oldDisplayName = oldUri?.let { queryMediaDisplayName(resolver, it) }
                ?: oldPath?.let { File(it).name }

            // When upgrading an existing track with the same filename (e.g. mp3 128k -> mp3 320k),
            // overwrite it in place so no duplicate file is left behind.
            if (replaceTrack != null && oldUri != null && oldDisplayName.equals(displayName, ignoreCase = true)) {
                val overwritten = runCatching {
                    resolver.openOutputStream(oldUri, "wt")?.use { out ->
                        sourceFile.inputStream().use { input -> input.copyTo(out) }
                    } ?: throw IOException("Unable to open output stream for overwrite")
                    val meta = ContentValues().apply {
                        put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                        if (track.title.isNotBlank()) put(MediaStore.Audio.Media.TITLE, track.title)
                        if (track.artist.isNotBlank()) put(MediaStore.Audio.Media.ARTIST, track.artist)
                        if (track.album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, track.album)
                    }
                    resolver.update(oldUri, meta, null, null)
                    val resolvedPath = queryMediaPath(resolver, oldUri) ?: oldPath ?: displayName
                    if (resolvedPath.startsWith("/")) {
                        MediaScannerConnection.scanFile(
                            appContext,
                            arrayOf(resolvedPath),
                            arrayOf(mimeType),
                            null
                        )
                    }
                    DownloadTrackResult(
                        filePath = resolvedPath,
                        contentUri = oldUri.toString(),
                        quality = quality,
                        alreadyExists = false
                    )
                }.onFailure {
                    CairnLogger.w(TAG, "In-place overwrite failed for $oldUri; falling back to replace", it)
                }.getOrNull()
                if (overwritten != null) return overwritten
            }

            // Check if same displayName already exists in Music/Cairn
            var existingMatch: Pair<android.net.Uri, String>? = null
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATA),
                "${MediaStore.Audio.Media.DISPLAY_NAME} = ? AND ${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                arrayOf(displayName, "%Cairn%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val existingId = cursor.getLong(0)
                    val existingPath = cursor.getString(1).orEmpty()
                    val uri = android.content.ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        existingId
                    )
                    existingMatch = uri to existingPath
                }
            }

            if (existingMatch != null) {
                val (existingUri, existingPath) = existingMatch!!
                if (replaceTrack == null) {
                    return DownloadTrackResult(
                        filePath = existingPath,
                        contentUri = existingUri.toString(),
                        quality = quality,
                        alreadyExists = true
                    )
                }
                val overwritten = runCatching {
                    resolver.openOutputStream(existingUri, "wt")?.use { out ->
                        sourceFile.inputStream().use { input -> input.copyTo(out) }
                    } ?: throw IOException("Unable to open existing target for overwrite")
                    val meta = ContentValues().apply {
                        put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                        if (track.title.isNotBlank()) put(MediaStore.Audio.Media.TITLE, track.title)
                        if (track.artist.isNotBlank()) put(MediaStore.Audio.Media.ARTIST, track.artist)
                        if (track.album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, track.album)
                    }
                    resolver.update(existingUri, meta, null, null)
                    if (existingPath.startsWith("/")) {
                        MediaScannerConnection.scanFile(
                            appContext,
                            arrayOf(existingPath),
                            arrayOf(mimeType),
                            null
                        )
                    }
                    deleteReplacedMedia(resolver, oldUri, oldPath, existingUri, existingPath)
                    DownloadTrackResult(
                        filePath = existingPath,
                        contentUri = existingUri.toString(),
                        quality = quality,
                        alreadyExists = false
                    )
                }.onFailure {
                    CairnLogger.w(TAG, "Overwrite existing target failed for $existingUri", it)
                }.getOrNull()
                if (overwritten != null) return overwritten
            }

            val cv = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
                if (track.title.isNotBlank()) put(MediaStore.Audio.Media.TITLE, track.title)
                if (track.artist.isNotBlank()) put(MediaStore.Audio.Media.ARTIST, track.artist)
                if (track.album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, track.album)
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv)
                ?: throw IOException("无法在 Music/Cairn 创建音频文件")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { input -> input.copyTo(out) }
                } ?: throw IOException("无法写入目标音频文件")
                val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                val resolvedPath = queryMediaPath(resolver, uri) ?: displayName
                if (resolvedPath.startsWith("/")) {
                    MediaScannerConnection.scanFile(
                        appContext,
                        arrayOf(resolvedPath),
                        arrayOf(mimeType),
                        null
                    )
                }
                if (replaceTrack != null) {
                    deleteReplacedMedia(resolver, oldUri, oldPath, uri, resolvedPath)
                }
                return DownloadTrackResult(
                    filePath = resolvedPath,
                    contentUri = uri.toString(),
                    quality = quality,
                    alreadyExists = false
                )
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            @Suppress("DEPRECATION")
            val publicMusic = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            val targetDir = File(publicMusic, "Cairn")
            val dirReady = (targetDir.exists() || targetDir.mkdirs()) && targetDir.canWrite()
            val finalDir = if (dirReady) {
                targetDir
            } else {
                File(appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "Cairn").apply { mkdirs() }
            }
            val oldFile = replaceTrack?.filePath?.takeIf { it.isNotBlank() }?.let(::File)
            val targetParent = if (oldFile != null && oldFile.parentFile?.canWrite() == true) {
                oldFile.parentFile!!
            } else {
                finalDir
            }
            val destFile = File(targetParent, displayName)
            if (replaceTrack == null && destFile.exists() && destFile.length() > 1024L) {
                return DownloadTrackResult(
                    filePath = destFile.absolutePath,
                    contentUri = null,
                    quality = quality,
                    alreadyExists = true
                )
            }
            val stagedFile = File(targetParent, ".${displayName}.cairn_tmp")
            try {
                sourceFile.inputStream().use { input ->
                    stagedFile.outputStream().use { out -> input.copyTo(out) }
                }
                if (!stagedFile.renameTo(destFile)) {
                    stagedFile.copyTo(destFile, overwrite = true)
                    stagedFile.delete()
                }
            } finally {
                if (stagedFile.exists()) stagedFile.delete()
            }
            val scanPaths = mutableListOf(destFile.absolutePath)
            val scanMimes = mutableListOf<String?>(mimeType)
            if (oldFile != null && oldFile.exists() && oldFile.absolutePath != destFile.absolutePath) {
                if (oldFile.delete()) {
                    scanPaths.add(oldFile.absolutePath)
                    scanMimes.add(null)
                }
            }
            MediaScannerConnection.scanFile(
                appContext,
                scanPaths.toTypedArray(),
                scanMimes.toTypedArray(),
                null
            )
            return DownloadTrackResult(
                filePath = destFile.absolutePath,
                contentUri = null,
                quality = quality,
                alreadyExists = false
            )
        }
    }

    private fun queryMediaDisplayName(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri
    ): String? = runCatching {
        resolver.query(uri, arrayOf(MediaStore.Audio.Media.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun queryMediaPath(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri
    ): String? = runCatching {
        resolver.query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun deleteReplacedMedia(
        resolver: android.content.ContentResolver,
        oldUri: android.net.Uri?,
        oldPath: String?,
        newUri: android.net.Uri,
        newPath: String
    ) {
        if (oldUri != null && oldUri != newUri) {
            runCatching { resolver.delete(oldUri, null, null) }
                .onFailure { CairnLogger.w(TAG, "Failed to delete replaced MediaStore entry $oldUri", it) }
        }
        if (!oldPath.isNullOrBlank() && oldPath != newPath) {
            val oldFile = File(oldPath)
            if (oldFile.exists()) {
                val deleted = runCatching { oldFile.delete() }.getOrDefault(false)
                if (deleted) {
                    MediaScannerConnection.scanFile(appContext, arrayOf(oldPath), arrayOf(null), null)
                }
            }
        }
    }

    override fun invalidateStreamCache(trackId: String, quality: String?) {
        streamCache.invalidate(trackId, quality)
    }

    override fun clearCaches() {
        streamCache.clear()
        streamTechInfoCache.clear()
        runtimePool.clearCooldowns()
        metadataHub.clearCaches()
        database.clearLyricCache()
    }

    override fun releaseIdleRuntime() {
        scriptCache.clear()
        runtimePool.releaseAll()
        // OkHttp evictAll() closes pooled TLS sockets and may write close_notify, so run off the main thread.
        engineScope.launch {
            runCatching { httpClient.connectionPool.evictAll() }
        }
    }

    private fun readScriptCached(plugin: InstalledPlugin): CachedScript? {
        val file = File(plugin.scriptPath)
        if (!file.isFile || !file.canRead()) {
            scriptCache.remove(plugin.id)
            return null
        }
        val path = file.absolutePath
        val length = file.length()
        val lastModified = file.lastModified()
        val existing = scriptCache[plugin.id]
        if (existing != null &&
            existing.path == path &&
            existing.length == length &&
            existing.lastModified == lastModified
        ) {
            return existing
        }
        val content = file.readText(Charsets.UTF_8)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
        val hash = buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_DIGITS[v ushr 4])
                append(HEX_DIGITS[v and 0x0F])
            }
        }
        return CachedScript(path, length, lastModified, content, hash).also {
            scriptCache[plugin.id] = it
        }
    }

    companion object {
        private const val TAG = "CairnOnlineEngine"
        private const val HEX_DIGITS = "0123456789abcdef"
        private val SANITIZE_FILE_NAME_REGEX = Regex("""[\\/:*?"<>|\r\n]+""")
        private val KRC_TAG_DETECT_REGEX = Regex("""<\s*-?\d+\s*,\s*-?\d+\s*,\s*-?\d+\s*>""")
        private const val LYRIC_CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000L
        private const val MAX_SCRIPT_BYTES = 2 * 1024 * 1024L
        private const val MAX_COVER_BYTES = 4 * 1024 * 1024L
        private const val KEY_PREFERRED_QUALITY = "preferred_online_quality"
        private const val KEY_METADATA_BASE_URL = "custom_metadata_base_url"
        private const val KEY_METADATA_SERVICES = "custom_metadata_services_json"
        private val VALID_QUALITIES = setOf(
            OnlineSourceEngine.QUALITY_LOW,
            OnlineSourceEngine.QUALITY_STANDARD,
            OnlineSourceEngine.QUALITY_HIGH,
            OnlineSourceEngine.QUALITY_SUPER
        )
    }
}
