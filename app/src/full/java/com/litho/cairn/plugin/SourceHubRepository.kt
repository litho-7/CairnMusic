package com.litho.cairn.plugin

import android.content.Context
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.flavor.OnlineSourceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI

data class SourceHubRepo(
    val id: String,
    val name: String,
    val url: String,
    val updatedAt: Long
)

data class RemoteLxSource(
    val name: String,
    val url: String,
    val version: String? = null,
    val author: String? = null,
    val description: String? = null,
    val platforms: List<String> = emptyList()
)

data class RemoteSourceHubCatalog(
    val title: String? = null,
    val description: String? = null,
    val sources: List<RemoteLxSource>
)

/**
 * Pure-Kotlin parser for LX source aggregator repositories:
 * - JSON manifests (`{ sources / plugins / data / list: [...] }` or root `[...]`)
 * - Markdown / README source indexes
 * - GitHub repository URLs automatically expanded to raw `README.md` candidates
 */
object SourceHubParser {

    fun isDirectJsUrl(url: String): Boolean {
        val clean = url.trim().substringBefore('?').substringBefore('#').lowercase()
        return clean.endsWith(".js")
    }

    fun normalizeRepoFetchUrls(rawUrl: String): List<String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (NetworkUrlValidator.validateUrl(trimmed) !is NetworkUrlValidator.ValidationResult.Allowed) {
            return emptyList()
        }
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return listOf(trimmed)
        val host = uri.host?.lowercase().orEmpty()
        if (host == "github.com" || host == "www.github.com") {
            val segments = uri.path.trim('/').split('/').filter { it.isNotEmpty() }
            if (segments.size >= 2) {
                val owner = segments[0]
                val repo = segments[1].removeSuffix(".git")
                if (segments.size >= 4 && (segments[2] == "blob" || segments[2] == "raw")) {
                    val branch = segments[3]
                    val filePath = segments.drop(4).joinToString("/").ifEmpty { "README.md" }
                    return listOf("https://raw.githubusercontent.com/$owner/$repo/$branch/$filePath")
                }
                if (segments.size >= 4 && segments[2] == "tree") {
                    val branch = segments[3]
                    val subPath = segments.drop(4).joinToString("/")
                    val readmePath = if (subPath.isEmpty()) "README.md" else "$subPath/README.md"
                    return listOf("https://raw.githubusercontent.com/$owner/$repo/$branch/$readmePath")
                }
                if (segments.size == 2) {
                    return listOf(
                        "https://raw.githubusercontent.com/$owner/$repo/main/README.md",
                        "https://raw.githubusercontent.com/$owner/$repo/master/README.md"
                    )
                }
            }
        }
        return listOf(trimmed)
    }

    fun resolveScriptUrl(baseUrl: String, targetUrl: String): String? {
        val clean = targetUrl.trim()
        if (clean.isEmpty()) return null
        val resolved = if (clean.startsWith("http://", ignoreCase = true) ||
            clean.startsWith("https://", ignoreCase = true)
        ) {
            clean
        } else {
            runCatching { URI(baseUrl).resolve(clean).toString() }.getOrNull() ?: return null
        }
        return when (NetworkUrlValidator.validateUrl(resolved)) {
            is NetworkUrlValidator.ValidationResult.Allowed -> resolved
            is NetworkUrlValidator.ValidationResult.Blocked -> null
        }
    }

    fun parseCatalog(rawText: String, baseCatalogUrl: String): RemoteSourceHubCatalog {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return RemoteSourceHubCatalog(sources = emptyList())
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val jsonCatalog = parseJsonCatalog(trimmed, baseCatalogUrl)
            if (jsonCatalog.sources.isNotEmpty() || jsonCatalog.title != null || jsonCatalog.description != null) {
                return jsonCatalog
            }
        }
        return parseMarkdownOrTextCatalog(trimmed, baseCatalogUrl)
    }

    private fun parseJsonCatalog(rawJson: String, baseCatalogUrl: String): RemoteSourceHubCatalog {
        val parsed = MiniJson.parse(rawJson) ?: return RemoteSourceHubCatalog(sources = emptyList())
        var title: String? = null
        var desc: String? = null
        val rawArr: MiniJson.JsonArr? = when (parsed) {
            is MiniJson.JsonObj -> {
                title = parsed.str("name")?.takeIf { it.isNotBlank() }
                    ?: parsed.str("title")?.takeIf { it.isNotBlank() }
                desc = parsed.str("desc")?.takeIf { it.isNotBlank() }
                    ?: parsed.str("description")?.takeIf { it.isNotBlank() }
                parsed.arr("sources")
                    ?: parsed.arr("plugins")
                    ?: parsed.arr("data")
                    ?: parsed.arr("list")
            }
            is MiniJson.JsonArr -> parsed
            else -> null
        }
        if (rawArr == null) return RemoteSourceHubCatalog(title = title, description = desc, sources = emptyList())

        val seenUrls = HashSet<String>()
        val out = ArrayList<RemoteLxSource>(rawArr.size)
        for (i in 0 until rawArr.size) {
            val obj = rawArr.obj(i) ?: continue
            val rawUrl = (obj.str("url") ?: obj.str("scriptUrl") ?: obj.str("src")).orEmpty().trim()
            if (rawUrl.isEmpty()) continue
            val resolvedUrl = resolveScriptUrl(baseCatalogUrl, rawUrl) ?: continue
            if (!seenUrls.add(resolvedUrl)) continue

            val name = obj.str("name")?.takeIf { it.isNotBlank() }
                ?: obj.str("title")?.takeIf { it.isNotBlank() }
                ?: deriveSourceNameFromUrl(resolvedUrl)
            val version = obj.str("version")?.takeIf { it.isNotBlank() }
            val author = obj.str("author")?.takeIf { it.isNotBlank() }
            val description = (obj.str("description") ?: obj.str("desc"))?.takeIf { it.isNotBlank() }
            val platforms = parsePlatformsArray(obj.arr("platforms") ?: obj.arr("sources"))

            out.add(
                RemoteLxSource(
                    name = name,
                    url = resolvedUrl,
                    version = version,
                    author = author,
                    description = description,
                    platforms = platforms
                )
            )
        }
        return RemoteSourceHubCatalog(title = title, description = desc, sources = out)
    }

    private fun parseMarkdownOrTextCatalog(rawText: String, baseCatalogUrl: String): RemoteSourceHubCatalog {
        val seenUrls = LinkedHashMap<String, RemoteLxSource>()
        var headingTitle: String? = null

        for (rawLine in rawText.lineSequence()) {
            val line = rawLine.trim()
            if (headingTitle == null && line.startsWith("# ")) {
                headingTitle = line.removePrefix("# ").trim().takeIf { it.isNotBlank() }
            }
            if (line.isEmpty()) continue

            // 1. Markdown links `[Label](url)`
            val mdMatches = MD_LINK_REGEX.findAll(line)
            for (m in mdMatches) {
                val label = m.groupValues[1].trim()
                val target = m.groupValues[2].trim().substringBefore(' ')
                val unwrapped = unwrapProxyUrl(target)
                if (!isDirectJsUrl(unwrapped)) continue
                val resolved = resolveScriptUrl(baseCatalogUrl, unwrapped) ?: continue
                if (seenUrls.containsKey(resolved)) continue
                val cleanName = cleanMarkdownLabel(label, line, resolved)
                seenUrls[resolved] = RemoteLxSource(
                    name = cleanName,
                    url = resolved
                )
            }

            // 2. Bare http(s)://.../*.js URLs
            val bareMatches = BARE_JS_URL_REGEX.findAll(line)
            for (m in bareMatches) {
                val target = m.groupValues[0].trim().trimEnd(')', ']', '>', ',', ';', '`', '"', '\'')
                val unwrapped = unwrapProxyUrl(target)
                if (!isDirectJsUrl(unwrapped)) continue
                val resolved = resolveScriptUrl(baseCatalogUrl, unwrapped) ?: continue
                if (seenUrls.containsKey(resolved)) continue
                val cleanName = deriveNameFromContextLine(line, resolved)
                seenUrls[resolved] = RemoteLxSource(
                    name = cleanName,
                    url = resolved
                )
            }
        }
        return RemoteSourceHubCatalog(title = headingTitle, sources = seenUrls.values.toList())
    }

    private fun parsePlatformsArray(arr: MiniJson.JsonArr?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.size)
        for (i in 0 until arr.size) {
            val p = arr.str(i)?.trim()?.lowercase().orEmpty()
            if (p.isNotEmpty()) out.add(p)
        }
        return out.distinct()
    }

    private fun unwrapProxyUrl(url: String): String {
        val lower = url.lowercase()
        val idx = lower.indexOf("https://raw.githubusercontent.com/")
        return if (idx > 0) url.substring(idx) else url
    }

    private fun cleanMarkdownLabel(label: String, line: String, resolvedUrl: String): String {
        val trimmed = label.replace("`", "").trim()
        val isGeneric = trimmed.isEmpty() ||
            trimmed.equals("latest.js", ignoreCase = true) ||
            trimmed.equals("直链", ignoreCase = true) ||
            trimmed.equals("raw", ignoreCase = true) ||
            trimmed.equals("下载", ignoreCase = true) ||
            trimmed.startsWith("http", ignoreCase = true)
        if (!isGeneric) return trimmed
        return deriveNameFromContextLine(line, resolvedUrl)
    }

    private fun deriveNameFromContextLine(line: String, resolvedUrl: String): String {
        if (line.startsWith("|")) {
            val cells = line.split('|').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("---") }
            val candidate = cells.firstOrNull { cell ->
                !cell.contains("http", ignoreCase = true) &&
                    !cell.contains(".js", ignoreCase = true) &&
                    !cell.startsWith("[")
            }
            if (!candidate.isNullOrBlank()) return candidate.replace("`", "").take(48)
        }
        return deriveSourceNameFromUrl(resolvedUrl)
    }

    private fun deriveSourceNameFromUrl(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#')
        val segments = clean.split('/').filter { it.isNotEmpty() }
        val fileName = segments.lastOrNull().orEmpty()
        return if ((fileName.equals("latest.js", ignoreCase = true) || fileName.equals("index.js", ignoreCase = true)) &&
            segments.size >= 2
        ) {
            segments[segments.size - 2]
        } else {
            fileName.removeSuffix(".js").ifBlank { "LX 音源" }
        }
    }

    private val MD_LINK_REGEX = Regex("""\[([^\]\r\n]+)\]\(([^)\r\n]+)\)""")
    private val BARE_JS_URL_REGEX = Regex("""https?://[^\s`"'<>)\]]+\.js(?:\?[^\s`"'<>)\]]*)?""", RegexOption.IGNORE_CASE)
}

/**
 * Manages user-added music source aggregator repository URLs (`full` flavor only).
 * Ships with zero built-in repository URLs.
 */
class SourceHubRepository(
    context: Context,
    private val httpClient: OkHttpClient,
    private val engine: OnlineSourceEngine
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_HUB, Context.MODE_PRIVATE)

    fun getRepos(): List<SourceHubRepo> {
        val raw = prefs.getString(KEY_REPOS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        val arr = MiniJson.parseArray(raw) ?: return emptyList()
        val out = ArrayList<SourceHubRepo>(arr.size)
        for (i in 0 until arr.size) {
            val obj = arr.obj(i) ?: continue
            val url = obj.str("url")?.trim().orEmpty()
            if (url.isEmpty()) continue
            val id = obj.str("id")?.ifBlank { url } ?: url
            val name = obj.str("name")?.ifBlank { deriveDefaultName(url) } ?: deriveDefaultName(url)
            val updatedAt = obj.long("updatedAt") ?: 0L
            out.add(SourceHubRepo(id = id, name = name, url = url, updatedAt = updatedAt))
        }
        return out
    }

    fun getSelectedRepoId(): String? = prefs.getString(KEY_SELECTED_REPO_ID, null)

    fun setSelectedRepoId(id: String?) {
        prefs.edit().putString(KEY_SELECTED_REPO_ID, id).apply()
    }

    fun saveRepo(name: String, rawUrl: String): Result<SourceHubRepo> {
        val trimmedUrl = rawUrl.trim()
        return when (val check = NetworkUrlValidator.validateUrl(trimmedUrl)) {
            is NetworkUrlValidator.ValidationResult.Blocked -> {
                Result.failure(IllegalArgumentException("仓库地址不合法或被拦截：${check.reason}"))
            }
            is NetworkUrlValidator.ValidationResult.Allowed -> {
                val safeName = name.trim().ifBlank { deriveDefaultName(check.url) }
                val existing = getRepos().toMutableList()
                val idx = existing.indexOfFirst { it.url == check.url }
                val entry = SourceHubRepo(
                    id = if (idx >= 0) existing[idx].id else "repo_${System.currentTimeMillis()}",
                    name = safeName,
                    url = check.url,
                    updatedAt = System.currentTimeMillis()
                )
                if (idx >= 0) existing[idx] = entry else existing.add(0, entry)
                persistRepos(existing)
                setSelectedRepoId(entry.id)
                Result.success(entry)
            }
        }
    }

    fun deleteRepo(id: String) {
        val remaining = getRepos().filterNot { it.id == id }
        persistRepos(remaining)
        if (getSelectedRepoId() == id) {
            setSelectedRepoId(remaining.firstOrNull()?.id)
        }
    }

    suspend fun fetchCatalog(repoUrl: String): Result<RemoteSourceHubCatalog> = withContext(Dispatchers.IO) {
        runCatching {
            val candidates = SourceHubParser.normalizeRepoFetchUrls(repoUrl)
            require(candidates.isNotEmpty()) { "无效的仓库地址" }
            var lastError: Throwable? = null
            for (candidate in candidates) {
                try {
                    val body = downloadText(candidate, expectJs = false)
                    return@runCatching SourceHubParser.parseCatalog(body, candidate)
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            throw lastError ?: IllegalStateException("无法获取仓库内容")
        }
    }

    suspend fun installRemoteSource(remote: RemoteLxSource): Result<InstalledPlugin> {
        return engine.installPluginFromUrl(remote.url)
    }

    private fun downloadText(url: String, expectJs: Boolean): String {
        when (val check = NetworkUrlValidator.validateUrl(url)) {
            is NetworkUrlValidator.ValidationResult.Blocked -> throw IllegalArgumentException(check.reason)
            is NetworkUrlValidator.ValidationResult.Allowed -> Unit
        }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/markdown, text/plain, text/javascript, */*")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 CairnMusic/1.0")
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code} ${response.message}")
            }
            val body = response.body ?: throw IllegalStateException("响应内容为空")
            val source = body.source()
            source.request(MAX_DOWNLOAD_BYTES + 1L)
            val buffer = source.buffer
            if (buffer.size > MAX_DOWNLOAD_BYTES) {
                throw IllegalStateException("远程文件超过 ${MAX_DOWNLOAD_BYTES / (1024 * 1024)}MB 限制")
            }
            val text = String(buffer.readByteArray(), Charsets.UTF_8)
            val trimmed = text.trimStart()
            val contentType = response.header("Content-Type").orEmpty().lowercase()
            if (contentType.contains("text/html") ||
                trimmed.startsWith("<!DOCTYPE", ignoreCase = true) ||
                trimmed.startsWith("<html", ignoreCase = true)
            ) {
                val targetKind = if (expectJs) "JS 音源脚本" else "仓库索引"
                throw IllegalStateException("目标链接返回了 HTML 网页而非 $targetKind（请使用 raw 直链或 JSON 索引）")
            }
            return text
        }
    }

    fun exportBackupJson(): String? {
        val repos = getRepos()
        if (repos.isEmpty()) return null
        val payload = linkedMapOf<String, Any?>(
            "selectedRepoId" to getSelectedRepoId(),
            "repos" to repos.map { item ->
                linkedMapOf(
                    "id" to item.id,
                    "name" to item.name,
                    "url" to item.url,
                    "updatedAt" to item.updatedAt
                )
            }
        )
        return MiniJson.encode(payload)
    }

    fun importBackupJson(rawJson: String): Boolean {
        val root = runCatching { MiniJson.parseObject(rawJson) }.getOrNull() ?: return false
        val rawList = (root["repos"] as? List<*>) ?: return false
        val existing = getRepos().toMutableList()
        var changed = false
        for (entry in rawList) {
            val map = entry as? Map<*, *> ?: continue
            val rawUrl = (map["url"] as? String)?.trim().orEmpty()
            if (rawUrl.isBlank()) continue
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: continue
            val scheme = uri.scheme?.lowercase().orEmpty()
            if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) continue
            val name = (map["name"] as? String)?.trim().orEmpty().ifBlank { deriveDefaultName(rawUrl) }
            val updatedAt = (map["updatedAt"] as? Number)?.toLong() ?: System.currentTimeMillis()
            val idx = existing.indexOfFirst { it.url.equals(rawUrl, ignoreCase = true) }
            val repo = SourceHubRepo(
                id = (map["id"] as? String)?.takeIf { it.isNotBlank() }
                    ?: if (idx >= 0) existing[idx].id else "repo_${System.currentTimeMillis()}_${existing.size}",
                name = name,
                url = rawUrl,
                updatedAt = updatedAt
            )
            if (idx >= 0) {
                existing[idx] = repo
            } else {
                existing.add(repo)
            }
            changed = true
        }
        if (changed) {
            persistRepos(existing)
            val preferredSelected = (root["selectedRepoId"] as? String)?.takeIf { id ->
                existing.any { it.id == id }
            }
            if (preferredSelected != null) {
                setSelectedRepoId(preferredSelected)
            } else if (getSelectedRepoId().isNullOrBlank()) {
                setSelectedRepoId(existing.firstOrNull()?.id)
            }
        }
        return changed
    }

    private fun persistRepos(list: List<SourceHubRepo>) {
        val payload = list.map { item ->
            linkedMapOf(
                "id" to item.id,
                "name" to item.name,
                "url" to item.url,
                "updatedAt" to item.updatedAt
            )
        }
        prefs.edit().putString(KEY_REPOS, MiniJson.encode(payload)).apply()
    }

    private fun deriveDefaultName(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull()
        val host = uri?.host.orEmpty()
        val pathSegs = uri?.path?.trim('/')?.split('/')?.filter { it.isNotEmpty() }.orEmpty()
        if (host.contains("github.com") && pathSegs.size >= 2) {
            return "${pathSegs[0]}/${pathSegs[1]}"
        }
        val last = pathSegs.lastOrNull().orEmpty().ifBlank { "source_hub" }
        return if (host.isNotBlank()) "$host · $last" else last
    }

    companion object {
        private const val PREFS_HUB = "cairn_source_hubs"
        private const val KEY_REPOS = "repos_json"
        private const val KEY_SELECTED_REPO_ID = "selected_repo_id"
        private const val MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024L
    }
}
