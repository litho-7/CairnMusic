package com.litho.cairn.plugin

import android.content.Context
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.flavor.OnlineSourceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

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
    val platforms: List<String> = emptyList(),
    val backupUrls: List<String> = emptyList()
) {
    val allUrls: List<String>
        get() = buildList(1 + backupUrls.size) {
            add(url)
            backupUrls.forEach { candidate ->
                if (candidate.isNotBlank() && candidate != url) add(candidate)
            }
        }
}

data class RemoteSourceHubCatalog(
    val title: String? = null,
    val description: String? = null,
    val sources: List<RemoteLxSource>,
    val deduplicatedCount: Int = 0
)

data class CachedSourceHubCatalog(
    val repoUrl: String,
    val fetchedAtMs: Long,
    val catalog: RemoteSourceHubCatalog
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

        val candidates = ArrayList<RawSourceCandidate>(rawArr.size)
        for (i in 0 until rawArr.size) {
            val obj = rawArr.obj(i) ?: continue
            val rawUrls = LinkedHashSet<String>()
            listOf("url", "scriptUrl", "src").forEach { key ->
                obj.str(key)?.trim()?.takeIf { it.isNotEmpty() }?.let(rawUrls::add)
            }
            listOf("backupUrls", "backups", "mirrors", "urls").forEach { key ->
                val arr = obj.arr(key) ?: return@forEach
                for (j in 0 until arr.size) {
                    arr.str(j)?.trim()?.takeIf { it.isNotEmpty() }?.let(rawUrls::add)
                }
            }
            val resolvedUrls = rawUrls.mapNotNull { candidate ->
                resolveScriptUrl(baseCatalogUrl, normalizeDirectScriptUrl(candidate))
            }.distinct()
            if (resolvedUrls.isEmpty()) continue

            val rawName = obj.str("name")?.takeIf { it.isNotBlank() }
                ?: obj.str("title")?.takeIf { it.isNotBlank() }
                ?: deriveSourceNameFromUrl(resolvedUrls.first())
            val version = obj.str("version")?.takeIf { it.isNotBlank() }
            val author = obj.str("author")?.takeIf { it.isNotBlank() }
            val description = (obj.str("description") ?: obj.str("desc"))?.takeIf { it.isNotBlank() }
            val platforms = parsePlatformsArray(obj.arr("platforms") ?: obj.arr("sources"))

            candidates.add(
                RawSourceCandidate(
                    name = rawName,
                    urls = resolvedUrls,
                    version = version,
                    author = author,
                    description = description,
                    platforms = platforms,
                    groupKey = "json:$i"
                )
            )
        }
        val (merged, dedupedCount) = deduplicateCandidates(candidates)
        return RemoteSourceHubCatalog(
            title = title,
            description = desc,
            sources = merged,
            deduplicatedCount = dedupedCount
        )
    }

    private fun parseMarkdownOrTextCatalog(rawText: String, baseCatalogUrl: String): RemoteSourceHubCatalog {
        val candidates = ArrayList<RawSourceCandidate>()
        var headingTitle: String? = null
        var currentSectionName: String? = null
        var lineIndex = 0

        for (rawLine in rawText.lineSequence()) {
            lineIndex++
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("# ")) {
                if (headingTitle == null) {
                    headingTitle = line.removePrefix("# ").trim().takeIf { it.isNotBlank() }
                }
                currentSectionName = null
                continue
            }
            if (line.startsWith("## ") || line.startsWith("### ") || line.startsWith("#### ")) {
                val heading = line.trimStart('#').trim()
                val cleaned = cleanDisplayName(heading)
                currentSectionName = cleaned.takeIf { it.isNotBlank() && !isGenericHeadingOrLabel(it) }
                continue
            }

            val lineCandidates = ArrayList<Pair<String?, String>>()
            val seenOnLine = HashSet<String>()

            // 1. Markdown links `[Label](url)`
            for (m in MD_LINK_REGEX.findAll(line)) {
                val label = m.groupValues[1].trim()
                val target = m.groupValues[2].trim().substringBefore(' ')
                if (!isDirectJsUrl(target) && !isDirectJsUrl(unwrapProxyUrl(target))) continue
                val normalizedTarget = normalizeDirectScriptUrl(target)
                val resolved = resolveScriptUrl(baseCatalogUrl, normalizedTarget) ?: continue
                if (seenOnLine.add(resolved)) {
                    lineCandidates.add(label to resolved)
                }
            }

            // 2. Bare http(s)://.../*.js URLs outside Markdown link syntax
            val lineWithoutMdLinks = MD_LINK_REGEX.replace(line, " ")
            for (m in BARE_JS_URL_REGEX.findAll(lineWithoutMdLinks)) {
                val target = m.groupValues[0].trim().trimEnd(')', ']', '>', ',', ';', '`', '"', '\'')
                if (!isDirectJsUrl(target) && !isDirectJsUrl(unwrapProxyUrl(target))) continue
                val normalizedTarget = normalizeDirectScriptUrl(target)
                val resolved = resolveScriptUrl(baseCatalogUrl, normalizedTarget) ?: continue
                if (seenOnLine.add(resolved)) {
                    lineCandidates.add(null to resolved)
                }
            }

            if (lineCandidates.isEmpty()) continue

            // Multiple JS links on the same Markdown table row or bullet line belong to the same source.
            val rowContextName = deriveRowOrLineName(line, currentSectionName)
            val lineGroupKey = if (lineCandidates.size > 1 && (line.startsWith("|") || rowContextName != null)) {
                "line:$lineIndex"
            } else {
                null
            }

            for ((label, resolvedUrl) in lineCandidates) {
                val candidateName = resolveMarkdownCandidateName(
                    label = label,
                    rowContextName = rowContextName,
                    sectionName = currentSectionName,
                    resolvedUrl = resolvedUrl
                )
                val expandedUrls = buildList {
                    val unwrapped = unwrapProxyUrl(resolvedUrl)
                    if (unwrapped != resolvedUrl && isDirectJsUrl(unwrapped)) {
                        resolveScriptUrl(baseCatalogUrl, normalizeDirectScriptUrl(unwrapped))?.let { add(it) }
                    }
                    add(resolvedUrl)
                }.distinct()

                candidates.add(
                    RawSourceCandidate(
                        name = candidateName,
                        urls = expandedUrls,
                        groupKey = lineGroupKey
                    )
                )
            }
        }
        val (merged, dedupedCount) = deduplicateCandidates(candidates)
        return RemoteSourceHubCatalog(
            title = headingTitle,
            sources = merged,
            deduplicatedCount = dedupedCount
        )
    }

    private data class RawSourceCandidate(
        val name: String,
        val urls: List<String>,
        val version: String? = null,
        val author: String? = null,
        val description: String? = null,
        val platforms: List<String> = emptyList(),
        val groupKey: String? = null
    )

    private class MergedBucket(
        var name: String,
        var hasPreferredCleanName: Boolean,
        val urls: LinkedHashSet<String>,
        var version: String?,
        var author: String?,
        var description: String?,
        val platforms: LinkedHashSet<String>
    )

    private fun deduplicateCandidates(candidates: List<RawSourceCandidate>): Pair<List<RemoteLxSource>, Int> {
        if (candidates.isEmpty()) return emptyList<RemoteLxSource>() to 0

        val buckets = ArrayList<MergedBucket>()
        val byCanonicalUrl = HashMap<String, MergedBucket>()
        val byGroupKey = HashMap<String, MergedBucket>()
        val byCanonicalName = HashMap<String, MergedBucket>()
        var processedCandidates = 0

        for (candidate in candidates) {
            if (candidate.urls.isEmpty()) continue
            processedCandidates++

            val urlKeys = candidate.urls.map(::canonicalUrlKey).distinct()
            val cleanedName = cleanDisplayName(candidate.name)
            val nameKey = canonicalNameKey(cleanedName)

            val matched = urlKeys.firstNotNullOfOrNull { byCanonicalUrl[it] }
                ?: candidate.groupKey?.let { byGroupKey[it] }
                ?: nameKey?.let { byCanonicalName[it] }

            val candidateCleanPreferred = cleanedName.isNotBlank() &&
                !isGenericHeadingOrLabel(cleanedName) &&
                !looksLikeBackupLabel(candidate.name)

            if (matched == null) {
                val displayName = cleanedName.ifBlank { candidate.name.trim().ifBlank { deriveSourceNameFromUrl(candidate.urls.first()) } }
                val bucket = MergedBucket(
                    name = displayName,
                    hasPreferredCleanName = candidateCleanPreferred,
                    urls = LinkedHashSet(candidate.urls),
                    version = candidate.version,
                    author = candidate.author,
                    description = candidate.description,
                    platforms = LinkedHashSet(candidate.platforms)
                )
                buckets.add(bucket)
                urlKeys.forEach { byCanonicalUrl[it] = bucket }
                candidate.groupKey?.let { byGroupKey[it] = bucket }
                nameKey?.let { byCanonicalName[it] = bucket }
            } else {
                matched.urls.addAll(candidate.urls)
                if (!matched.hasPreferredCleanName && candidateCleanPreferred) {
                    matched.name = cleanedName
                    matched.hasPreferredCleanName = true
                }
                if (matched.version.isNullOrBlank() && !candidate.version.isNullOrBlank()) {
                    matched.version = candidate.version
                }
                if (matched.author.isNullOrBlank() && !candidate.author.isNullOrBlank()) {
                    matched.author = candidate.author
                }
                if (matched.description.isNullOrBlank() && !candidate.description.isNullOrBlank()) {
                    matched.description = candidate.description
                }
                matched.platforms.addAll(candidate.platforms)
                urlKeys.forEach { byCanonicalUrl.putIfAbsent(it, matched) }
                candidate.groupKey?.let { byGroupKey.putIfAbsent(it, matched) }
                nameKey?.let { byCanonicalName.putIfAbsent(it, matched) }
            }
        }

        val sources = buckets.map { b ->
            val all = b.urls.toList()
            RemoteLxSource(
                name = b.name,
                url = all.first(),
                version = b.version,
                author = b.author,
                description = b.description,
                platforms = b.platforms.toList(),
                backupUrls = if (all.size > 1) all.drop(1) else emptyList()
            )
        }
        val mergedDuplicates = (processedCandidates - sources.size).coerceAtLeast(0)
        return sources to mergedDuplicates
    }

    /**
     * Computes a mirror-invariant identity key for script URLs so GitHub raw links,
     * ghproxy mirrors, jsDelivr CDN mirrors, GitHub blob/raw links, and `refs/heads/`
     * variants all collapse into the same logical source.
     */
    internal fun canonicalUrlKey(url: String): String {
        val unwrapped = normalizeDirectScriptUrl(unwrapProxyUrl(url.trim()))
        val noQuery = unwrapped.substringBefore('?').substringBefore('#')
        val uri = runCatching { URI(noQuery) }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        val pathSegs = uri?.path?.trim('/')?.split('/')?.filter { it.isNotEmpty() }.orEmpty()

        // 1. raw.githubusercontent.com / raw.gitmirror.com / raw.kkgithub.com / raw.fastgit.org
        if (host in GITHUB_RAW_HOSTS && pathSegs.size >= 4) {
            val owner = pathSegs[0].lowercase()
            val repo = pathSegs[1].lowercase().removeSuffix(".git")
            val filePath = stripGitRefPrefix(pathSegs.drop(2)).joinToString("/").lowercase()
            if (filePath.isNotEmpty()) return "gh:$owner/$repo/$filePath"
        }

        // 2. github.com/{owner}/{repo}/(raw|blob)/{branch}/{path}
        if ((host == "github.com" || host == "www.github.com") && pathSegs.size >= 5 &&
            (pathSegs[2].equals("raw", ignoreCase = true) || pathSegs[2].equals("blob", ignoreCase = true))
        ) {
            val owner = pathSegs[0].lowercase()
            val repo = pathSegs[1].lowercase().removeSuffix(".git")
            val filePath = stripGitRefPrefix(pathSegs.drop(3)).joinToString("/").lowercase()
            if (filePath.isNotEmpty()) return "gh:$owner/$repo/$filePath"
        }

        // 3. *.jsdelivr.net/gh/{owner}/{repo}[@ref]/{path}
        if (host.endsWith("jsdelivr.net") && pathSegs.size >= 4 && pathSegs[0].equals("gh", ignoreCase = true)) {
            val owner = pathSegs[1].lowercase()
            val repo = pathSegs[2].substringBefore('@').lowercase()
            val filePath = pathSegs.drop(3).joinToString("/").lowercase()
            if (filePath.isNotEmpty()) return "gh:$owner/$repo/$filePath"
        }

        return if (host.isNotEmpty()) {
            val significantQuery = extractSignificantQuery(unwrapped)
            if (significantQuery.isNotEmpty()) {
                "url:$host/${pathSegs.joinToString("/").lowercase()}?$significantQuery"
            } else {
                "url:$host/${pathSegs.joinToString("/").lowercase()}"
            }
        } else {
            "url:${noQuery.lowercase()}"
        }
    }

    private fun extractSignificantQuery(url: String): String {
        val rawQuery = url.substringAfter('?', "").substringBefore('#')
        if (rawQuery.isBlank()) return ""
        return rawQuery.split('&')
            .mapNotNull { pair ->
                val trimmed = pair.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                val key = trimmed.substringBefore('=').lowercase()
                if (key in CACHE_BUST_QUERY_PARAMS || key.startsWith("utm_")) return@mapNotNull null
                trimmed.lowercase()
            }
            .sorted()
            .joinToString("&")
    }

    internal fun canonicalNameKey(rawName: String): String? {
        val cleaned = cleanDisplayName(rawName)
        if (cleaned.isEmpty() || isGenericHeadingOrLabel(cleaned)) return null
        val normalized = cleaned.lowercase()
            .replace(Regex("""[\s_\-·•./\\()（）\[\]【】]+"""), "")
        if (normalized.length < 2 || normalized in GENERIC_NAME_KEYS) return null
        return normalized
    }

    internal fun cleanDisplayName(rawName: String): String {
        var name = rawName
            .replace("`", "")
            .replace("**", "")
            .replace("__", "")
            .trim()
        // Repeatedly strip trailing mirror/backup annotations such as "（备用1）", "[jsDelivr]", "- 线路2"
        repeat(3) {
            val next = name
                .replace(BACKUP_PARENS_SUFFIX_REGEX, "")
                .replace(BACKUP_SEPARATOR_SUFFIX_REGEX, "")
                .trim()
            if (next == name) return@repeat
            name = next
        }
        return name.trim('-', '_', ':', '：', '|', '/', ' ')
    }

    private fun normalizeDirectScriptUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val host = uri.host?.lowercase().orEmpty()
        if (host == "github.com" || host == "www.github.com") {
            val segments = uri.path.trim('/').split('/').filter { it.isNotEmpty() }
            if (segments.size >= 5 && (segments[2] == "blob" || segments[2] == "raw")) {
                val owner = segments[0]
                val repo = segments[1].removeSuffix(".git")
                val rest = segments.drop(3).joinToString("/")
                return "https://raw.githubusercontent.com/$owner/$repo/$rest"
            }
        }
        return trimmed
    }

    private fun stripGitRefPrefix(afterRepo: List<String>): List<String> {
        if (afterRepo.size >= 4 &&
            afterRepo[0].equals("refs", ignoreCase = true) &&
            (afterRepo[1].equals("heads", ignoreCase = true) || afterRepo[1].equals("tags", ignoreCase = true))
        ) {
            return afterRepo.drop(3)
        }
        return if (afterRepo.size >= 2) afterRepo.drop(1) else afterRepo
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

    internal fun unwrapProxyUrl(url: String): String {
        val lower = url.lowercase()
        for (marker in PROXY_INNER_URL_MARKERS) {
            val idx = lower.indexOf(marker)
            if (idx > 0) return url.substring(idx)
        }
        val schemeIdx = lower.indexOf("://")
        val pathStart = if (schemeIdx >= 0) lower.indexOf('/', schemeIdx + 3) else -1
        if (pathStart > 0) {
            for (marker in PROXY_SCHEMELESS_HOST_MARKERS) {
                val idx = lower.indexOf(marker, startIndex = pathStart)
                if (idx >= pathStart) {
                    return "https://" + url.substring(idx + 1)
                }
            }
        }
        return url
    }

    private fun resolveMarkdownCandidateName(
        label: String?,
        rowContextName: String?,
        sectionName: String?,
        resolvedUrl: String
    ): String {
        val rawLabel = label?.replace("`", "")?.trim().orEmpty()
        val cleanedLabel = cleanDisplayName(rawLabel)
        val labelIsGeneric = rawLabel.isEmpty() ||
            cleanedLabel.isEmpty() ||
            rawLabel.startsWith("http", ignoreCase = true) ||
            isGenericHeadingOrLabel(cleanedLabel) ||
            looksLikePureMirrorOrBackupLabel(rawLabel)

        if (!labelIsGeneric) return cleanedLabel
        if (!rowContextName.isNullOrBlank()) return rowContextName
        if (!sectionName.isNullOrBlank()) return sectionName
        return deriveSourceNameFromUrl(resolvedUrl)
    }

    private fun deriveRowOrLineName(line: String, sectionName: String?): String? {
        if (line.startsWith("|")) {
            val cells = line.split('|').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("---") }
            val candidate = cells.firstOrNull { cell ->
                !cell.contains("http", ignoreCase = true) &&
                    !cell.contains(".js", ignoreCase = true) &&
                    !cell.startsWith("[")
            }
            val cleaned = candidate?.let(::cleanDisplayName)?.take(48)
            if (!cleaned.isNullOrBlank() && !isGenericHeadingOrLabel(cleaned)) return cleaned
        }

        // Bullet/list item prefix before the first link or URL, e.g. "- 野花音源：[直链](...)"
        val strippedBullet = line.replace(LEADING_BULLET_REGEX, "").trim()
        val beforeLink = strippedBullet
            .substringBefore("http://")
            .substringBefore("https://")
            .substringBefore("[")
            .trim()
            .trimEnd(':', '：', '-', '—', '·', ' ')
        val cleanedPrefix = cleanDisplayName(beforeLink)
        if (cleanedPrefix.isNotBlank() &&
            !isGenericHeadingOrLabel(cleanedPrefix) &&
            !looksLikePureMirrorOrBackupLabel(beforeLink)
        ) {
            return cleanedPrefix.take(48)
        }
        return sectionName
    }

    private fun looksLikeBackupLabel(rawLabel: String): Boolean {
        return BACKUP_PARENS_SUFFIX_REGEX.containsMatchIn(rawLabel) ||
            BACKUP_SEPARATOR_SUFFIX_REGEX.containsMatchIn(rawLabel) ||
            looksLikePureMirrorOrBackupLabel(rawLabel)
    }

    private fun looksLikePureMirrorOrBackupLabel(rawLabel: String): Boolean {
        val compact = rawLabel.replace("`", "").trim().lowercase()
            .replace(Regex("""[\s_\-·•()（）\[\]【】]+"""), "")
        if (compact.isEmpty()) return true
        return PURE_MIRROR_OR_BACKUP_REGEX.matches(compact)
    }

    private fun isGenericHeadingOrLabel(cleaned: String): Boolean {
        val compact = cleaned.lowercase().replace(Regex("""[\s_\-·•./\\]+"""), "")
        return compact.isEmpty() ||
            compact in GENERIC_NAME_KEYS ||
            PURE_MIRROR_OR_BACKUP_REGEX.matches(compact)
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
    private val LEADING_BULLET_REGEX = Regex("""^(?:[-*+•]|\d+[.)、])\s+""")
    private val BACKUP_PARENS_SUFFIX_REGEX = Regex(
        """\s*[\(（\[【]\s*(?:备用|备选|镜像|代理|加速|线路|节点|直链|主链|主线路|高速|国内|国外|海外|cdn|mirror|backup|proxy|jsdelivr|github|ghproxy|raw|fastgit|gitmirror)[^\)）\]】]*[\)）\]】]\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val BACKUP_SEPARATOR_SUFFIX_REGEX = Regex(
        """\s*(?:[-–—_|/]|(?=\s))\s*(?:备用|备选|镜像|代理|加速|线路|节点|直链|主链|主线路|高速|国内|国外|海外|cdn|mirror|backup|proxy|jsdelivr|github|ghproxy|raw)\s*[\d一二三四五六七八九十a-z]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val PURE_MIRROR_OR_BACKUP_REGEX = Regex(
        """^(?:备用|备选|镜像|代理|加速|线路|节点|直链|主链|主线路|高速|国内|国外|海外|下载|点击下载|点此下载|脚本|源地址|链接|地址|cdn|mirror|backup|proxy|jsdelivr|fastly|gcore|github|ghproxy|raw|fastgit|gitmirror|latest\.js|index\.js)+[\d一二三四五六七八九十a-z]*$""",
        RegexOption.IGNORE_CASE
    )
    private val GITHUB_RAW_HOSTS = setOf(
        "raw.githubusercontent.com",
        "raw.gitmirror.com",
        "raw.kkgithub.com",
        "raw.fastgit.org",
        "raw.githubusercontents.com",
        "mirror.ghproxy.com"
    )
    private val PROXY_INNER_URL_MARKERS = listOf(
        "https://raw.githubusercontent.com/",
        "http://raw.githubusercontent.com/",
        "https://github.com/",
        "http://github.com/",
        "https://cdn.jsdelivr.net/",
        "https://fastly.jsdelivr.net/",
        "https://gcore.jsdelivr.net/"
    )
    private val PROXY_SCHEMELESS_HOST_MARKERS = listOf(
        "/raw.githubusercontent.com/",
        "/github.com/",
        "/cdn.jsdelivr.net/",
        "/fastly.jsdelivr.net/",
        "/gcore.jsdelivr.net/"
    )
    private val GENERIC_NAME_KEYS = setOf(
        "lx音源", "音源", "音乐源", "自定义音源", "音源列表", "汇总仓库", "使用说明", "更新日志",
        "注意事项", "免责声明", "简介", "目录", "latest", "index", "main", "source", "music",
        "script", "plugin", "js", "直链", "下载", "raw"
    )
    private val CACHE_BUST_QUERY_PARAMS = setOf("t", "ts", "timestamp", "_", "r", "rand", "random", "v", "ver")
}

/**
 * File-backed JSON cache for parsed [RemoteSourceHubCatalog] snapshots so reopening the
 * source hub sheet or switching repositories renders immediately and degrades gracefully offline.
 */
internal class SourceHubCatalogCache(
    private val cacheDir: File,
    private val freshTtlMs: Long = DEFAULT_FRESH_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    fun read(repoUrl: String): CachedSourceHubCatalog? {
        val normalized = normalizeKeyUrl(repoUrl)
        if (normalized.isEmpty()) return null
        val file = cacheFileFor(normalized)
        if (!file.isFile) return null
        val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val obj = runCatching { MiniJson.parseObject(raw) }.getOrNull() ?: return null
        if ((obj.long("schemaVersion") ?: 0L) != CACHE_SCHEMA_VERSION) return null
        val fetchedAtMs = obj.long("fetchedAtMs") ?: 0L
        if (fetchedAtMs <= 0L) return null
        val sourcesArr = obj.arr("sources") ?: return null
        val sources = ArrayList<RemoteLxSource>(sourcesArr.size)
        for (i in 0 until sourcesArr.size) {
            val item = sourcesArr.obj(i) ?: continue
            val name = item.str("name")?.takeIf { it.isNotBlank() } ?: continue
            val url = item.str("url")?.takeIf { it.isNotBlank() } ?: continue
            val platforms = parseStringList(item.arr("platforms"))
            val backupUrls = parseStringList(item.arr("backupUrls"))
            sources.add(
                RemoteLxSource(
                    name = name,
                    url = url,
                    version = item.str("version")?.takeIf { it.isNotBlank() },
                    author = item.str("author")?.takeIf { it.isNotBlank() },
                    description = item.str("description")?.takeIf { it.isNotBlank() },
                    platforms = platforms,
                    backupUrls = backupUrls
                )
            )
        }
        return CachedSourceHubCatalog(
            repoUrl = obj.str("repoUrl")?.ifBlank { repoUrl } ?: repoUrl,
            fetchedAtMs = fetchedAtMs,
            catalog = RemoteSourceHubCatalog(
                title = obj.str("title")?.takeIf { it.isNotBlank() },
                description = obj.str("description")?.takeIf { it.isNotBlank() },
                sources = sources,
                deduplicatedCount = (obj.long("deduplicatedCount") ?: 0L).toInt().coerceAtLeast(0)
            )
        )
    }

    fun write(repoUrl: String, catalog: RemoteSourceHubCatalog): CachedSourceHubCatalog {
        val normalized = normalizeKeyUrl(repoUrl)
        val now = clockMs()
        val entry = CachedSourceHubCatalog(repoUrl = repoUrl.trim(), fetchedAtMs = now, catalog = catalog)
        if (normalized.isEmpty()) return entry
        runCatching {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val payload = linkedMapOf<String, Any?>(
                "schemaVersion" to CACHE_SCHEMA_VERSION,
                "repoUrl" to entry.repoUrl,
                "fetchedAtMs" to entry.fetchedAtMs,
                "title" to catalog.title,
                "description" to catalog.description,
                "deduplicatedCount" to catalog.deduplicatedCount,
                "sources" to catalog.sources.map { src ->
                    linkedMapOf<String, Any?>(
                        "name" to src.name,
                        "url" to src.url,
                        "version" to src.version,
                        "author" to src.author,
                        "description" to src.description,
                        "platforms" to src.platforms,
                        "backupUrls" to src.backupUrls
                    )
                }
            )
            val target = cacheFileFor(normalized)
            val tmp = File(cacheDir, "${target.name}.tmp")
            tmp.writeText(MiniJson.encode(payload), StandardCharsets.UTF_8)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
                tmp.delete()
            }
            pruneOldEntries()
        }
        return entry
    }

    fun isFresh(cached: CachedSourceHubCatalog): Boolean {
        val age = clockMs() - cached.fetchedAtMs
        return age in 0L..freshTtlMs
    }

    fun delete(repoUrl: String) {
        val normalized = normalizeKeyUrl(repoUrl)
        if (normalized.isEmpty()) return
        runCatching {
            val file = cacheFileFor(normalized)
            if (file.isFile) file.delete()
        }
    }

    fun clear() {
        runCatching {
            if (cacheDir.isDirectory) {
                cacheDir.listFiles()?.forEach { runCatching { it.delete() } }
            }
        }
    }

    fun formatAge(fetchedAtMs: Long): String {
        val ageMs = (clockMs() - fetchedAtMs).coerceAtLeast(0L)
        val minutes = ageMs / 60_000L
        return when {
            minutes < 1L -> "刚刚"
            minutes < 60L -> "${minutes} 分钟前"
            minutes < 24L * 60L -> "${minutes / 60L} 小时前"
            else -> "${minutes / (24L * 60L)} 天前"
        }
    }

    private fun parseStringList(arr: MiniJson.JsonArr?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.size)
        for (i in 0 until arr.size) {
            arr.str(i)?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
        }
        return out
    }

    private fun pruneOldEntries() {
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (files.size <= MAX_CACHED_REPOS) return
        files.drop(MAX_CACHED_REPOS).forEach { stale -> runCatching { stale.delete() } }
    }

    private fun normalizeKeyUrl(repoUrl: String): String = repoUrl.trim().lowercase()

    private fun cacheFileFor(normalizedUrl: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(normalizedUrl.toByteArray(StandardCharsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
        return File(cacheDir, "$hex.json")
    }

    companion object {
        internal const val CACHE_SCHEMA_VERSION = 1L
        internal const val DEFAULT_FRESH_TTL_MS = 30L * 60L * 1000L
        internal const val MAX_CACHED_REPOS = 24
        private const val HEX_CHARS = "0123456789abcdef"
    }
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
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_HUB, Context.MODE_PRIVATE)
    private val catalogCache = SourceHubCatalogCache(File(appContext.cacheDir, CACHE_DIR_NAME))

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

    fun updateRepo(id: String, name: String, rawUrl: String): Result<SourceHubRepo> {
        val trimmedUrl = rawUrl.trim()
        return when (val check = NetworkUrlValidator.validateUrl(trimmedUrl)) {
            is NetworkUrlValidator.ValidationResult.Blocked -> {
                Result.failure(IllegalArgumentException("仓库地址不合法或被拦截：${check.reason}"))
            }
            is NetworkUrlValidator.ValidationResult.Allowed -> {
                val existing = getRepos().toMutableList()
                val idx = existing.indexOfFirst { it.id == id }
                if (idx < 0) {
                    return Result.failure(IllegalArgumentException("未找到该汇总仓库"))
                }
                val duplicateOther = existing.any { it.id != id && it.url.equals(check.url, ignoreCase = true) }
                if (duplicateOther) {
                    return Result.failure(IllegalArgumentException("已存在相同地址的汇总仓库"))
                }
                val oldRepo = existing[idx]
                val safeName = name.trim().ifBlank { deriveDefaultName(check.url) }
                val updated = SourceHubRepo(
                    id = oldRepo.id,
                    name = safeName,
                    url = check.url,
                    updatedAt = System.currentTimeMillis()
                )
                existing[idx] = updated
                persistRepos(existing)
                if (!oldRepo.url.equals(check.url, ignoreCase = true)) {
                    catalogCache.delete(oldRepo.url)
                }
                Result.success(updated)
            }
        }
    }

    fun deleteRepo(id: String) {
        val all = getRepos()
        val removed = all.firstOrNull { it.id == id }
        val remaining = all.filterNot { it.id == id }
        persistRepos(remaining)
        if (removed != null) {
            catalogCache.delete(removed.url)
        }
        if (getSelectedRepoId() == id) {
            setSelectedRepoId(remaining.firstOrNull()?.id)
        }
    }

    suspend fun getCachedCatalog(repoUrl: String): CachedSourceHubCatalog? = withContext(Dispatchers.IO) {
        catalogCache.read(repoUrl)
    }

    fun isCacheFresh(cached: CachedSourceHubCatalog): Boolean = catalogCache.isFresh(cached)

    fun formatCacheAge(fetchedAtMs: Long): String = catalogCache.formatAge(fetchedAtMs)

    suspend fun fetchCatalog(repoUrl: String): Result<RemoteSourceHubCatalog> = withContext(Dispatchers.IO) {
        runCatching {
            val candidates = SourceHubParser.normalizeRepoFetchUrls(repoUrl)
            require(candidates.isNotEmpty()) { "无效的仓库地址" }
            var lastError: Throwable? = null
            for (candidate in candidates) {
                try {
                    val body = downloadText(candidate, expectJs = false)
                    val parsed = SourceHubParser.parseCatalog(body, candidate)
                    catalogCache.write(repoUrl, parsed)
                    return@runCatching parsed
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            throw lastError ?: IllegalStateException("无法获取仓库内容")
        }
    }

    suspend fun installRemoteSource(remote: RemoteLxSource): Result<InstalledPlugin> =
        withContext(Dispatchers.IO) {
            val urls = remote.allUrls
            if (urls.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("音源链接为空"))
            }
            var downloadedScript: String? = null
            var winningUrl: String? = null
            var lastDownloadError: Throwable? = null
            for (candidateUrl in urls) {
                try {
                    val text = downloadText(candidateUrl, expectJs = true)
                    if (text.isBlank()) {
                        throw IllegalStateException("音源脚本内容为空")
                    }
                    downloadedScript = text
                    winningUrl = candidateUrl
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastDownloadError = t
                }
            }
            val scriptText = downloadedScript
            val resolvedUrl = winningUrl
            if (scriptText == null || resolvedUrl == null) {
                return@withContext Result.failure(
                    lastDownloadError ?: IllegalStateException("所有线路均无法下载音源脚本")
                )
            }
            val fileHint = resolvedUrl.substringAfterLast('/').substringBefore('?').ifBlank { "lx_source.js" }
            engine.installPluginScript(
                scriptContent = scriptText,
                fileNameHint = fileHint,
                sourceUrl = resolvedUrl
            )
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
        private const val CACHE_DIR_NAME = "cairn_source_hub_cache"
        private const val KEY_REPOS = "repos_json"
        private const val KEY_SELECTED_REPO_ID = "selected_repo_id"
        private const val MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024L
    }
}
