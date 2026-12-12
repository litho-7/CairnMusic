package com.litho.cairn.plugin

import com.litho.cairn.data.model.PluginAuthResult
import com.litho.cairn.data.model.PluginCapabilities
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLoginMethod
import com.litho.cairn.data.model.PluginLoginStatus
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.PluginQrCode
import com.litho.cairn.data.model.PluginQrStatus
import com.litho.cairn.data.model.PluginUserVariable
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.flavor.PluginExecutionException
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Normalizes MusicFree / CommonJS audio plugin payloads into Cairn unified models.
 * Pure Kotlin duration/ID/error helpers are separated so JVM unit tests work without Android `org.json`.
 */
object PluginResponseParser {

    fun parseDurationMs(raw: Any?): Long {
        return when (raw) {
            null -> 0L
            is Number -> normalizeNumericDuration(raw.toDouble())
            is String -> parseDurationString(raw)
            else -> 0L
        }
    }

    private fun parseDurationString(raw: String): Long {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0L

        trimmed.toDoubleOrNull()?.let { return normalizeNumericDuration(it) }

        val parts = trimmed.split(':')
        if (parts.size !in 2..3) return 0L

        val secPart = parts.last().toDoubleOrNull() ?: return 0L
        if (secPart < 0) return 0L

        return when (parts.size) {
            2 -> {
                val mins = parts[0].toLongOrNull() ?: return 0L
                if (mins < 0) return 0L
                ((mins * 60.0 + secPart) * 1000.0).toLong()
            }
            3 -> {
                val hours = parts[0].toLongOrNull() ?: return 0L
                val mins = parts[1].toLongOrNull() ?: return 0L
                if (hours < 0 || mins < 0) return 0L
                ((hours * 3600.0 + mins * 60.0 + secPart) * 1000.0).toLong()
            }
            else -> 0L
        }
    }

    private fun normalizeNumericDuration(value: Double): Long {
        if (value <= 0.0 || value.isNaN() || value.isInfinite()) return 0L
        return if (value <= 7200.0) (value * 1000.0).toLong() else value.toLong()
    }

    fun deriveSafePluginId(rawId: String, fileNameHint: String?): String {
        val trimmedRaw = rawId.trim()
        val sanitizedRaw = trimmedRaw.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        if (sanitizedRaw.any { it.isLetterOrDigit() }) {
            return sanitizedRaw.take(64)
        }

        val hintBase = fileNameHint
            ?.substringBeforeLast('.')
            ?.trim()
            .orEmpty()
        val sanitizedHint = hintBase.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        if (sanitizedHint.any { it.isLetterOrDigit() }) {
            return sanitizedHint.take(64)
        }

        val seed = trimmedRaw.ifEmpty { hintBase }
        return if (seed.isNotEmpty()) {
            "plugin_${sha256Short(seed)}"
        } else {
            "plugin_${System.currentTimeMillis()}"
        }
    }

    fun cleanJsErrorMessage(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "插件执行失败"
        val firstLine = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { line ->
                line.isNotEmpty() && !line.startsWith("at ") && !line.startsWith("    at ")
            }
            ?: text
        return firstLine
            .removePrefix("Error:")
            .removePrefix("TypeError:")
            .removePrefix("RangeError:")
            .trim()
            .ifEmpty { "插件执行失败" }
            .take(180)
    }

    fun parseUserVariables(jsonArrayStr: String?): List<PluginUserVariable> {
        if (jsonArrayStr.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(jsonArrayStr) }.getOrNull() ?: return emptyList()
        val out = ArrayList<PluginUserVariable>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val key = obj.optString("key").trim()
            if (key.isEmpty()) continue
            val name = obj.optString("name").ifBlank { key }
            val hint = obj.optString("hint")
            out.add(PluginUserVariable(key = key, name = name, hint = hint))
        }
        return out
    }

    fun parseCapabilities(obj: JSONObject?): PluginCapabilities {
        if (obj == null) return PluginCapabilities()
        val validMethods = setOf(
            PluginLoginMethod.COOKIE,
            PluginLoginMethod.PASSWORD,
            PluginLoginMethod.CAPTCHA,
            PluginLoginMethod.QR
        )
        val methods = LinkedHashSet<String>()
        val rawMethods = obj.optJSONArray("loginMethods")
        if (rawMethods != null) {
            for (i in 0 until rawMethods.length()) {
                val m = rawMethods.optString(i).trim().lowercase()
                if (m in validMethods) methods.add(m)
            }
        }
        val lxSources = ArrayList<String>()
        val rawLx = obj.optJSONArray("lxSources")
        if (rawLx != null) {
            for (i in 0 until rawLx.length()) {
                val s = rawLx.optString(i).trim()
                if (s.isNotEmpty()) lxSources.add(s)
            }
        }
        return PluginCapabilities(
            loginMethods = methods.toList(),
            supportsLoginStatus = obj.optBoolean("supportsLoginStatus", false),
            supportsCharts = obj.optBoolean("supportsCharts", false),
            supportsDailyRecommend = obj.optBoolean("supportsDailyRecommend", false),
            supportsUserPlaylists = obj.optBoolean("supportsUserPlaylists", false),
            supportsImportPlaylist = obj.optBoolean("supportsImportPlaylist", false),
            supportsLxSource = obj.optBoolean("supportsLxSource", false),
            lxSources = lxSources
        )
    }

    data class LxScriptHeader(
        val name: String = "",
        val description: String = "",
        val version: String = "",
        val author: String = "",
        val homepage: String = ""
    )

    fun parseLxScriptHeader(script: String): LxScriptHeader {
        val headerSlice = script.take(4096)
        fun extractTag(tag: String): String {
            val regex = Regex("""^\s*\*?\s*@$tag\s+(.+)$""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
            return regex.find(headerSlice)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        }
        return LxScriptHeader(
            name = extractTag("name"),
            description = extractTag("description"),
            version = extractTag("version"),
            author = extractTag("author"),
            homepage = extractTag("homepage")
        )
    }

    fun inferLxSourceCandidates(
        pluginId: String?,
        extraJson: String?,
        supportedSources: List<String>
    ): List<String> {
        if (supportedSources.isEmpty()) return emptyList()
        val hint = "${pluginId.orEmpty()} ${extraJson.orEmpty()}".lowercase()
        val preferred = when {
            hint.contains("netease") || hint.contains("wangyiyun") || hint.contains("网易") ||
                hint.contains("\"wy\"") || hint.contains("\"source\":\"wy\"") -> "wy"
            hint.contains("qq") || hint.contains("songmid") || hint.contains("\"tx\"") -> "tx"
            hint.contains("kugou") || hint.contains("酷狗") || hint.contains("\"kg\"") -> "kg"
            hint.contains("kuwo") || hint.contains("酷我") || hint.contains("\"kw\"") -> "kw"
            hint.contains("migu") || hint.contains("咪咕") || hint.contains("\"mg\"") -> "mg"
            else -> null
        }
        if (preferred != null && preferred in supportedSources) {
            return listOf(preferred)
        }
        // Fallback order when origin platform is unknown
        val defaultOrder = listOf("wy", "tx", "kw", "kg", "mg")
        val ordered = defaultOrder.filter { it in supportedSources }
        return if (ordered.isNotEmpty()) ordered else supportedSources
    }

    fun parseLoginStatus(json: String): PluginLoginStatus? {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        return parseLoginStatusObject(obj)
    }

    private fun parseLoginStatusObject(obj: JSONObject): PluginLoginStatus {
        val userId = firstNonBlank(obj.opt("userId"), obj.opt("uid"), obj.opt("id")).ifBlank { null }
        val nickname = firstNonBlank(obj.opt("nickname"), obj.opt("name"), obj.opt("username")).ifBlank { null }
        val loggedIn = if (obj.has("loggedIn") || obj.has("isLogin")) {
            obj.optBoolean("loggedIn", obj.optBoolean("isLogin", false))
        } else {
            userId != null || nickname != null
        }
        val rawAvatar = firstNonBlank(obj.opt("avatarUrl"), obj.opt("avatar"), obj.opt("pic"))
        val avatar = rawAvatar.takeIf {
            it.isNotBlank() && NetworkUrlValidator.validateUrl(it) is NetworkUrlValidator.ValidationResult.Allowed
        }
        val summary = firstNonBlank(obj.opt("summary"), obj.opt("vipLabel"), obj.opt("description")).ifBlank { null }
        return PluginLoginStatus(
            loggedIn = loggedIn,
            userId = userId,
            nickname = nickname,
            avatarUrl = avatar,
            summary = summary
        )
    }

    fun parseAuthResult(json: String): PluginAuthResult {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "null") {
            return PluginAuthResult(success = false, message = "插件未返回登录结果")
        }
        if (trimmed == "true" || trimmed == "false") {
            val ok = trimmed == "true"
            return PluginAuthResult(success = ok, message = if (ok) "成功" else "操作失败")
        }
        val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return PluginAuthResult(success = false, message = "无效的响应格式")
        val success = obj.optBoolean("success", obj.optBoolean("ok", obj.optBoolean("loggedIn", false)))
        val msg = firstNonBlank(obj.opt("message"), obj.opt("msg"), obj.opt("error")).ifBlank { null }
        val statusObj = obj.optJSONObject("status") ?: obj.optJSONObject("profile") ?: obj
        val parsedStatus = parseLoginStatusObject(statusObj).let {
            if (success && !it.loggedIn && (it.nickname != null || it.userId != null)) {
                it.copy(loggedIn = true)
            } else {
                it
            }
        }
        return PluginAuthResult(
            success = success,
            message = msg,
            status = if (parsedStatus.loggedIn || parsedStatus.nickname != null || parsedStatus.userId != null) {
                parsedStatus
            } else {
                null
            }
        )
    }

    fun parseQrCode(json: String): PluginQrCode? {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        val key = firstNonBlank(obj.opt("key"), obj.opt("unikey"), obj.opt("qrKey"), obj.opt("token"))
        val qrUrl = firstNonBlank(obj.opt("qrUrl"), obj.opt("url"), obj.opt("qrurl")).ifBlank { null }
        val qrImage = firstNonBlank(obj.opt("qrImageBase64"), obj.opt("qrimg"), obj.opt("image")).ifBlank { null }
        if (key.isBlank() && qrUrl == null && qrImage == null) return null
        return PluginQrCode(
            key = key.ifBlank { qrUrl.orEmpty() },
            qrUrl = qrUrl,
            qrImageBase64 = qrImage
        )
    }

    fun parseQrStatus(json: String): PluginQrStatus {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "null") {
            return PluginQrStatus(status = PluginQrStatus.ERROR, message = "未获取到扫码状态")
        }
        val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return PluginQrStatus(status = PluginQrStatus.ERROR, message = "扫码状态格式异常")
        val rawStatus = firstNonBlank(obj.opt("status"), obj.opt("state")).lowercase()
        val normalized = when (rawStatus) {
            "waiting", "wait", "pending", "801" -> PluginQrStatus.WAITING
            "scanned", "confirming", "802" -> PluginQrStatus.SCANNED
            "confirmed", "success", "ok", "803" -> PluginQrStatus.CONFIRMED
            "expired", "timeout", "800" -> PluginQrStatus.EXPIRED
            else -> if (obj.optBoolean("loggedIn", false) || obj.optBoolean("success", false)) {
                PluginQrStatus.CONFIRMED
            } else {
                PluginQrStatus.ERROR
            }
        }
        val msg = firstNonBlank(obj.opt("message"), obj.opt("msg"), obj.opt("error")).ifBlank { null }
        val statusObj = obj.optJSONObject("statusInfo") ?: obj.optJSONObject("profile") ?: obj
        val authStatus = if (normalized == PluginQrStatus.CONFIRMED) {
            parseLoginStatusObject(statusObj).copy(loggedIn = true)
        } else {
            null
        }
        return PluginQrStatus(status = normalized, message = msg, authStatus = authStatus)
    }

    fun parsePluginPlaylists(
        pluginId: String,
        pluginName: String,
        json: String
    ): List<PluginPlaylist> {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "null") return emptyList()
        val array: JSONArray = when {
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull() ?: return emptyList()
            trimmed.startsWith("{") -> {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
                obj.optJSONArray("data")
                    ?: obj.optJSONArray("playlists")
                    ?: obj.optJSONArray("playlist")
                    ?: obj.optJSONArray("sheets")
                    ?: obj.optJSONArray("list")
                    ?: return emptyList()
            }
            else -> return emptyList()
        }
        val out = ArrayList<PluginPlaylist>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            buildPlaylistItem(pluginId, pluginName, item, i)?.let(out::add)
        }
        return out
    }

    fun parseSinglePlaylist(
        pluginId: String,
        pluginName: String,
        json: String
    ): PluginPlaylist? {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        val target = root.optJSONObject("sheetItem")
            ?: root.optJSONObject("playlist")
            ?: root.optJSONObject("data")?.takeIf { it.has("title") || it.has("name") }
            ?: root
        val parsed = buildPlaylistItem(pluginId, pluginName, target, 0) ?: return null
        if (parsed.tracks.isEmpty()) {
            val fallbackArray = root.optJSONArray("musicList")
                ?: root.optJSONArray("tracks")
                ?: root.optJSONArray("songs")
                ?: root.optJSONArray("data")
            if (fallbackArray != null) {
                return parsed.copy(tracks = parseSearchTracks(pluginId, fallbackArray.toString()))
            }
        }
        return parsed
    }

    private fun buildPlaylistItem(
        pluginId: String,
        pluginName: String,
        obj: JSONObject,
        index: Int
    ): PluginPlaylist? {
        val title = firstNonBlank(obj.opt("title"), obj.opt("name"))
        if (title.isBlank()) return null
        val id = firstNonBlank(obj.opt("id"), obj.opt("sheetId"), obj.opt("playlistId"))
            .ifBlank { "${pluginId}_pl_$index" }
        val cover = firstNonBlank(
            obj.opt("coverImg"),
            obj.opt("coverImgUrl"),
            obj.opt("coverUrl"),
            obj.opt("cover"),
            obj.opt("artwork"),
            obj.opt("pic")
        ).takeIf {
            it.isNotBlank() && NetworkUrlValidator.validateUrl(it) is NetworkUrlValidator.ValidationResult.Allowed
        }
        val creator = when (val c = obj.opt("creator")) {
            is String -> c.trim()
            is JSONObject -> firstNonBlank(c.opt("nickname"), c.opt("name"))
            else -> firstNonBlank(obj.opt("author"), obj.opt("artist"))
        }.ifBlank { null }
        val desc = firstNonBlank(obj.opt("description"), obj.opt("desc")).ifBlank { null }
        val inlineTracksArray = obj.optJSONArray("musicList")
            ?: obj.optJSONArray("tracks")
            ?: obj.optJSONArray("songs")
        val tracks = if (inlineTracksArray != null) {
            parseSearchTracks(pluginId, inlineTracksArray.toString())
        } else {
            emptyList()
        }
        val rawCount = obj.optInt("trackCount", obj.optInt("worksNum", obj.optInt("count", tracks.size)))
        return PluginPlaylist(
            id = id,
            title = title,
            pluginId = pluginId,
            pluginName = pluginName,
            coverUrl = cover,
            trackCount = if (rawCount > 0) rawCount else tracks.size,
            creator = creator,
            description = desc,
            tracks = tracks,
            extraJson = obj.toString()
        )
    }

    fun parseSearchTracks(pluginId: String, json: String): List<Track> {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "null") return emptyList()

        val array: JSONArray = when {
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull() ?: return emptyList()
            trimmed.startsWith("{") -> {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
                extractTrackArray(obj) ?: return emptyList()
            }
            else -> return emptyList()
        }

        val result = ArrayList<Track>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val rawId = firstNonBlank(
                item.opt("id"),
                item.opt("songId"),
                item.opt("mid"),
                item.opt("songmid"),
                item.opt("hash"),
                item.opt("bvid")
            )
            if (rawId.isBlank()) continue

            val title = firstNonBlank(item.opt("title"), item.opt("name"), item.opt("songName"))
                .ifBlank { "未知歌曲" }
            val artist = extractArtist(item).ifBlank { "未知艺术家" }
            val album = extractAlbum(item).ifBlank { pluginId }
            val durationMs = parseDurationMs(
                item.opt("duration") ?: item.opt("dt") ?: item.opt("interval")
            )
            val rawArtwork = firstNonBlank(
                item.opt("artwork"),
                item.opt("pic"),
                item.opt("picUrl"),
                item.opt("cover"),
                item.opt("coverImgUrl"),
                item.opt("albumPic"),
                item.opt("img")
            )
            val artwork = rawArtwork.takeIf {
                it.isNotBlank() && NetworkUrlValidator.validateUrl(it) is NetworkUrlValidator.ValidationResult.Allowed
            }

            // Preserve the entire raw item JSON so getMediaSource/getLyric can read any platform fields.
            val extra = item.toString()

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

    fun parseCharts(
        pluginId: String,
        pluginName: String,
        json: String,
        maxCharts: Int = 12
    ): List<PluginChart> {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "null") return emptyList()

        val rootArray: JSONArray = when {
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull() ?: return emptyList()
            trimmed.startsWith("{") -> {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
                obj.optJSONArray("data")
                    ?: obj.optJSONArray("list")
                    ?: obj.optJSONArray("charts")
                    ?: return emptyList()
            }
            else -> return emptyList()
        }

        val charts = ArrayList<PluginChart>()
        for (i in 0 until rootArray.length()) {
            if (charts.size >= maxCharts) break
            val groupOrChart = rootArray.optJSONObject(i) ?: continue
            val nestedList = groupOrChart.optJSONArray("data")
            val hasNestedCharts = nestedList != null && nestedList.length() > 0 &&
                nestedList.optJSONObject(0)?.let { child ->
                    !child.has("songmid") && !child.has("url") &&
                        (child.has("title") || child.has("name")) &&
                        !child.has("artist") && !child.has("singer")
                } == true

            if (hasNestedCharts) {
                for (j in 0 until nestedList!!.length()) {
                    if (charts.size >= maxCharts) break
                    val child = nestedList.optJSONObject(j) ?: continue
                    buildChartItem(pluginId, pluginName, child, charts.size)?.let(charts::add)
                }
            } else {
                buildChartItem(pluginId, pluginName, groupOrChart, charts.size)?.let(charts::add)
            }
        }
        return charts
    }

    private fun buildChartItem(
        pluginId: String,
        pluginName: String,
        obj: JSONObject,
        index: Int
    ): PluginChart? {
        val title = firstNonBlank(obj.opt("title"), obj.opt("name"))
        if (title.isBlank()) return null
        val id = firstNonBlank(obj.opt("id"), obj.opt("topId")).ifBlank { "${pluginId}_chart_$index" }
        val cover = firstNonBlank(obj.opt("coverImg"), obj.opt("cover"), obj.opt("pic"), obj.opt("artwork"))
            .takeIf { it.isNotBlank() && NetworkUrlValidator.validateUrl(it) is NetworkUrlValidator.ValidationResult.Allowed }
        val desc = firstNonBlank(obj.opt("description"), obj.opt("desc")).ifBlank { null }

        val inlineTracksArray = obj.optJSONArray("tracks")
            ?: obj.optJSONArray("musicList")
            ?: obj.optJSONArray("data")
        val tracks = if (inlineTracksArray != null) {
            parseSearchTracks(pluginId, inlineTracksArray.toString())
        } else {
            emptyList()
        }

        return PluginChart(
            id = id,
            title = title,
            pluginId = pluginId,
            pluginName = pluginName,
            tracks = tracks,
            coverUrl = cover,
            description = desc,
            extraJson = obj.toString()
        )
    }

    fun parseResolvedStream(
        pluginId: String,
        pluginName: String,
        json: String
    ): ResolvedStream? {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null

        if (trimmed.startsWith("\"")) {
            val url = JSONArray("[$trimmed]").optString(0).trim()
            if (url.isEmpty()) return null
            return when (val check = NetworkUrlValidator.validateUrl(url)) {
                is NetworkUrlValidator.ValidationResult.Allowed -> ResolvedStream(url = check.url)
                is NetworkUrlValidator.ValidationResult.Blocked -> throw PluginExecutionException(
                    pluginId = pluginId,
                    pluginName = pluginName,
                    userMessage = "音源「$pluginName」返回了不安全的播放地址: ${check.reason}"
                )
            }
        }

        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        val url = firstNonBlank(obj.opt("url"), obj.opt("src")).trim()
        if (url.isEmpty()) {
            val errMsg = firstNonBlank(obj.opt("error"), obj.opt("message"), obj.opt("msg"))
            if (errMsg.isNotEmpty()) {
                throw PluginExecutionException(
                    pluginId = pluginId,
                    pluginName = pluginName,
                    userMessage = "$pluginName：$errMsg"
                )
            }
            return null
        }

        val validatedUrl = when (val check = NetworkUrlValidator.validateUrl(url)) {
            is NetworkUrlValidator.ValidationResult.Allowed -> check.url
            is NetworkUrlValidator.ValidationResult.Blocked -> throw PluginExecutionException(
                pluginId = pluginId,
                pluginName = pluginName,
                userMessage = "音源「$pluginName」返回了不安全的播放地址: ${check.reason}"
            )
        }

        val headers = LinkedHashMap<String, String>()
        obj.optJSONObject("headers")?.let { headerObj ->
            val keys = headerObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = headerObj.optString(key)
                if (value.isNotEmpty()) {
                    headers[key] = value
                }
            }
        }
        val userAgent = obj.optString("userAgent").trim()
        if (userAgent.isNotEmpty() && headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            headers["User-Agent"] = userAgent
        }

        return ResolvedStream(
            url = validatedUrl,
            headers = headers,
            quality = obj.optString("quality").ifBlank { null },
            mimeType = obj.optString("mimeType").ifBlank { null }
        )
    }

    fun buildPluginTrackJson(track: Track): String {
        val base = track.extraJson?.let { raw ->
            runCatching { JSONObject(raw) }.getOrNull()
        } ?: JSONObject()

        if (!base.has("id") || base.optString("id").isBlank()) {
            base.put("id", track.sourceTrackId)
        }
        if (!base.has("title") || base.optString("title").isBlank()) {
            base.put("title", track.title)
        }
        if (!base.has("name") || base.optString("name").isBlank()) {
            base.put("name", track.title)
        }
        if (!base.has("artist") || base.optString("artist").isBlank()) {
            base.put("artist", track.artist)
        }
        if (!base.has("singer") || base.optString("singer").isBlank()) {
            base.put("singer", track.artist)
        }
        if (!base.has("album") || base.optString("album").isBlank()) {
            base.put("album", track.album)
        }
        if (!base.has("duration")) {
            base.put("duration", track.durationMs)
        }
        if (!base.has("artwork") && !track.artworkUri.isNullOrBlank()) {
            base.put("artwork", track.artworkUri)
        }
        if (!base.has("platform") && !track.pluginId.isNullOrBlank()) {
            base.put("platform", track.pluginId)
        }
        return base.toString()
    }

    private fun extractTrackArray(obj: JSONObject): JSONArray? {
        obj.optJSONArray("data")?.let { return it }
        obj.optJSONArray("dailySongs")?.let { return it }
        obj.optJSONArray("recommend")?.let { return it }
        obj.optJSONObject("data")?.let { nested ->
            nested.optJSONArray("list")?.let { return it }
            nested.optJSONArray("songs")?.let { return it }
            nested.optJSONArray("dailySongs")?.let { return it }
            nested.optJSONArray("recommend")?.let { return it }
            nested.optJSONArray("tracks")?.let { return it }
            nested.optJSONArray("data")?.let { return it }
        }
        return obj.optJSONArray("list")
            ?: obj.optJSONArray("songs")
            ?: obj.optJSONArray("result")
            ?: obj.optJSONArray("tracks")
            ?: obj.optJSONArray("musicList")
    }

    private fun extractArtist(item: JSONObject): String {
        val direct = firstNonBlank(item.opt("artist"), item.opt("singer"))
        if (direct.isNotBlank()) return direct

        val array = item.optJSONArray("artists") ?: item.optJSONArray("singers") ?: return ""
        val names = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            when (val elem = array.opt(i)) {
                is String -> if (elem.isNotBlank()) names.add(elem.trim())
                is JSONObject -> {
                    val n = firstNonBlank(elem.opt("name"), elem.opt("title"))
                    if (n.isNotBlank()) names.add(n)
                }
            }
        }
        return names.joinToString(" / ")
    }

    private fun extractAlbum(item: JSONObject): String {
        return when (val albumVal = item.opt("album")) {
            is String -> albumVal.trim()
            is JSONObject -> firstNonBlank(albumVal.opt("name"), albumVal.opt("title"))
            else -> ""
        }.ifBlank { firstNonBlank(item.opt("albumName")) }
    }

    private fun firstNonBlank(vararg values: Any?): String {
        for (v in values) {
            if (v == null || v === JSONObject.NULL) continue
            val s = v.toString().trim()
            if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) {
                return s
            }
        }
        return ""
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }
}
