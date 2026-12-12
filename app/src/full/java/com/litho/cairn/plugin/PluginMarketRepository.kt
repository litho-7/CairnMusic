package com.litho.cairn.plugin

import android.content.Context
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.flavor.OnlineSourceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

data class PluginSubscription(
    val id: String,
    val name: String,
    val url: String,
    val updatedAt: Long
)

data class RemoteMarketPlugin(
    val name: String,
    val url: String,
    val version: String,
    val author: String? = null,
    val description: String? = null,
    val id: String? = null
)

data class RemotePluginCatalog(
    val desc: String? = null,
    val plugins: List<RemoteMarketPlugin>
)

/**
 * Pure parser and URL resolver for MusicFree-compatible `plugins.json` subscription catalogs.
 * Kept free of Android framework calls where possible for JVM unit testing.
 */
object PluginMarketParser {

    fun parseCatalogJson(rawJson: String, baseCatalogUrl: String): RemotePluginCatalog {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return RemotePluginCatalog(plugins = emptyList())

        var desc: String? = null
        val rawArray: JSONArray? = when {
            trimmed.startsWith("{") -> {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return RemotePluginCatalog(plugins = emptyList())
                desc = obj.optString("desc").ifBlank { obj.optString("description") }.ifBlank { null }
                obj.optJSONArray("plugins")
                    ?: obj.optJSONArray("data")
                    ?: obj.optJSONArray("list")
            }
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
            else -> null
        }

        if (rawArray == null) return RemotePluginCatalog(desc = desc, plugins = emptyList())

        val items = ArrayList<RemoteMarketPlugin>(rawArray.length())
        for (i in 0 until rawArray.length()) {
            val obj = rawArray.optJSONObject(i) ?: continue
            val rawUrl = obj.optString("url").trim()
            if (rawUrl.isEmpty()) continue
            val resolvedUrl = resolveScriptUrl(baseCatalogUrl, rawUrl) ?: continue
            val name = obj.optString("name")
                .ifBlank { obj.optString("platform") }
                .ifBlank { obj.optString("title") }
                .ifBlank { "未命名插件 #${i + 1}" }
            val version = obj.optString("version").ifBlank { "1.0.0" }
            val author = obj.optString("author").ifBlank { null }
            val description = obj.optString("description")
                .ifBlank { obj.optString("desc") }
                .ifBlank { null }
            val id = obj.optString("id").ifBlank { null }

            items.add(
                RemoteMarketPlugin(
                    name = name,
                    url = resolvedUrl,
                    version = version,
                    author = author,
                    description = description,
                    id = id
                )
            )
        }
        return RemotePluginCatalog(desc = desc, plugins = items)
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

    fun formatVersionLabel(version: String): String {
        val clean = version.trim()
        if (clean.isEmpty()) return "v1.0.0"
        return if (clean.startsWith("v", ignoreCase = true)) clean else "v$clean"
    }

    fun normalizeVersionForCompare(version: String): String {
        return version.trim().removePrefix("v").removePrefix("V").trim()
    }
}

/**
 * Manages user-supplied MusicFree `plugins.json` subscription sources (`full` flavor only).
 * Ships with zero built-in subscription URLs by design.
 */
class PluginMarketRepository(
    context: Context,
    private val httpClient: OkHttpClient,
    private val engine: OnlineSourceEngine
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_MARKET, Context.MODE_PRIVATE)

    fun getSubscriptions(): List<PluginSubscription> {
        val raw = prefs.getString(KEY_SUBSCRIPTIONS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<PluginSubscription>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url").trim()
            if (url.isEmpty()) continue
            val id = obj.optString("id").ifBlank { url }
            val name = obj.optString("name").ifBlank { deriveDefaultName(url) }
            val updatedAt = obj.optLong("updatedAt", 0L)
            out.add(PluginSubscription(id = id, name = name, url = url, updatedAt = updatedAt))
        }
        return out
    }

    fun getSelectedSubscriptionId(): String? {
        return prefs.getString(KEY_SELECTED_SUB_ID, null)
    }

    fun setSelectedSubscriptionId(id: String?) {
        prefs.edit().putString(KEY_SELECTED_SUB_ID, id).apply()
    }

    fun saveSubscription(name: String, rawUrl: String): Result<PluginSubscription> {
        val trimmedUrl = rawUrl.trim()
        return when (val check = NetworkUrlValidator.validateUrl(trimmedUrl)) {
            is NetworkUrlValidator.ValidationResult.Blocked -> {
                Result.failure(IllegalArgumentException("订阅地址不合法或被拦截：${check.reason}"))
            }
            is NetworkUrlValidator.ValidationResult.Allowed -> {
                val safeName = name.trim().ifBlank { deriveDefaultName(check.url) }
                val existing = getSubscriptions().toMutableList()
                val idx = existing.indexOfFirst { it.url == check.url }
                val entry = PluginSubscription(
                    id = if (idx >= 0) existing[idx].id else "sub_${System.currentTimeMillis()}",
                    name = safeName,
                    url = check.url,
                    updatedAt = System.currentTimeMillis()
                )
                if (idx >= 0) {
                    existing[idx] = entry
                } else {
                    existing.add(0, entry)
                }
                persistSubscriptions(existing)
                setSelectedSubscriptionId(entry.id)
                Result.success(entry)
            }
        }
    }

    fun deleteSubscription(id: String) {
        val remaining = getSubscriptions().filterNot { it.id == id }
        persistSubscriptions(remaining)
        if (getSelectedSubscriptionId() == id) {
            setSelectedSubscriptionId(remaining.firstOrNull()?.id)
        }
    }

    suspend fun fetchCatalog(subscriptionUrl: String): Result<RemotePluginCatalog> = withContext(Dispatchers.IO) {
        runCatching {
            val body = downloadText(subscriptionUrl)
            PluginMarketParser.parseCatalogJson(body, subscriptionUrl)
        }
    }

    suspend fun installRemotePlugin(remote: RemoteMarketPlugin): Result<InstalledPlugin> = withContext(Dispatchers.IO) {
        runCatching {
            val script = downloadText(remote.url, expectJs = true)
            val fileHint = remote.url.substringAfterLast('/').substringBefore('?').ifBlank { "${remote.name}.js" }
            engine.installPluginScript(script, fileHint).getOrElse { err ->
                throw IllegalStateException(PluginResponseParser.cleanJsErrorMessage(err.message), err)
            }
        }
    }

    private fun downloadText(url: String, expectJs: Boolean = false): String {
        when (val check = NetworkUrlValidator.validateUrl(url)) {
            is NetworkUrlValidator.ValidationResult.Blocked -> throw IllegalArgumentException(check.reason)
            is NetworkUrlValidator.ValidationResult.Allowed -> Unit
        }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/javascript, text/plain, */*")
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
                val targetKind = if (expectJs) "JS 插件脚本" else "订阅 JSON"
                throw IllegalStateException("目标链接返回了 HTML 网页而非 $targetKind（可能是镜像防盗链或地址需要代理）")
            }
            return text
        }
    }

    private fun persistSubscriptions(list: List<PluginSubscription>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("name", item.name)
                    put("url", item.url)
                    put("updatedAt", item.updatedAt)
                }
            )
        }
        prefs.edit().putString(KEY_SUBSCRIPTIONS, arr.toString()).apply()
    }

    private fun deriveDefaultName(url: String): String {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        val last = url.substringAfterLast('/').substringBefore('?').ifBlank { "plugins.json" }
        return if (host.isNotBlank()) "$host · $last" else last
    }

    companion object {
        private const val PREFS_MARKET = "cairn_plugin_market"
        private const val KEY_SUBSCRIPTIONS = "subscriptions_json"
        private const val KEY_SELECTED_SUB_ID = "selected_subscription_id"
        private const val MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024L
    }
}
