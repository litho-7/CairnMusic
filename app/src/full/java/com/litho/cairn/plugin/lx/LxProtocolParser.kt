package com.litho.cairn.plugin.lx

import com.litho.cairn.data.model.LxPlatformSupport
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.plugin.MiniJson
import com.litho.cairn.plugin.NetworkUrlValidator
import com.litho.cairn.plugin.metadata.NativeMetadataUtils
import java.security.MessageDigest

/**
 * Pure-Kotlin parser & formatter for the LX Music 2.0 custom source protocol.
 * Zero Android dependencies so every branch can be verified directly by JVM unit tests.
 */
object LxProtocolParser {

    data class LxScriptHeader(
        val name: String = "",
        val description: String = "",
        val version: String = "",
        val author: String = "",
        val homepage: String = ""
    )

    data class LxInitedResult(
        val status: Boolean,
        val message: String? = null,
        val platforms: List<LxPlatformSupport> = emptyList()
    )

    private const val HEX_DIGITS = "0123456789abcdef"
    private val HEADER_TAG_REGEX = Regex(
        """^\s*\*?\s*@(name|description|version|author|homepage)\s+(.+)$""",
        setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)
    )
    private val SAFE_ID_REGEX = Regex("[^a-zA-Z0-9._-]")

    fun parseScriptHeader(script: String): LxScriptHeader {
        val headerSlice = script.take(4096)
        var name = ""
        var description = ""
        var version = ""
        var author = ""
        var homepage = ""
        for (match in HEADER_TAG_REGEX.findAll(headerSlice)) {
            val tag = match.groupValues[1].lowercase()
            val value = match.groupValues[2].trim()
            when (tag) {
                "name" -> if (name.isEmpty()) name = value
                "description" -> if (description.isEmpty()) description = value
                "version" -> if (version.isEmpty()) version = value
                "author" -> if (author.isEmpty()) author = value
                "homepage" -> if (homepage.isEmpty()) homepage = value
            }
        }
        return LxScriptHeader(
            name = name,
            description = description,
            version = version,
            author = author,
            homepage = homepage
        )
    }

    fun parseInitedPayload(rawJson: String): LxInitedResult {
        val root = MiniJson.parseObject(rawJson)
            ?: return LxInitedResult(status = false, message = "无效的 inited 握手响应")
        val status = root.bool("status") ?: true
        val message = root.str("message")?.takeIf { it.isNotBlank() }
            ?: root.str("error")?.takeIf { it.isNotBlank() }

        val sourcesObj = root.obj("sources")
        val platforms = ArrayList<LxPlatformSupport>()
        if (sourcesObj != null) {
            for ((rawKey, value) in sourcesObj.map) {
                val platform = rawKey.trim().lowercase()
                if (platform.isEmpty()) continue
                val obj = value as? MiniJson.JsonObj ?: continue
                val name = obj.str("name")?.trim().orEmpty()
                val actions = readStringArray(obj.arr("actions")).ifEmpty { listOf("musicUrl") }
                val qualities = readStringArray(obj.arr("qualitys")).ifEmpty {
                    readStringArray(obj.arr("qualities"))
                }
                platforms.add(
                    LxPlatformSupport(
                        platform = platform,
                        name = name,
                        actions = actions,
                        qualities = qualities
                    )
                )
            }
        }
        return LxInitedResult(status = status, message = message, platforms = platforms)
    }

    fun resolveQualityPlan(
        preferredQuality: String,
        declaredQualities: List<String>
    ): List<String> {
        val desiredOrder = when (preferredQuality) {
            OnlineSourceEngine.QUALITY_SUPER -> listOf("flac24bit", "flac", "320k", "128k")
            OnlineSourceEngine.QUALITY_HIGH -> listOf("flac", "320k", "128k")
            OnlineSourceEngine.QUALITY_STANDARD -> listOf("320k", "128k")
            else -> listOf("128k")
        }
        if (declaredQualities.isEmpty()) return desiredOrder
        val normalizedDeclared = declaredQualities.map { it.trim().lowercase() }.toSet()
        val intersection = desiredOrder.filter { it in normalizedDeclared }
        if (intersection.isNotEmpty()) return intersection

        // Fallback to any known quality declared by the source in highest-to-lowest order
        val fallbackOrder = listOf("flac24bit", "flac", "320k", "128k")
        val fallback = fallbackOrder.filter { it in normalizedDeclared }
        return if (fallback.isNotEmpty()) fallback else declaredQualities
    }

    fun normalizeLxMusicInfoJson(track: Track, platform: String): String {
        val parsed = track.extraJson?.let(MiniJson::parseObject)
        val map = LinkedHashMap<String, Any?>()
        if (parsed != null) {
            for ((k, v) in parsed.map) {
                map[k] = v
            }
        }
        val prefix = "${platform}_"
        val rawSongmid = parsed?.str("songmid")?.takeIf { it.isNotBlank() }
            ?: parsed?.str("id")?.takeIf { it.isNotBlank() }
            ?: track.sourceTrackId
        val songmid = rawSongmid.removePrefix(prefix).ifBlank { track.sourceTrackId.removePrefix(prefix) }
        val parsedMeta = parsed?.obj("meta")
        val rawSongId = parsed?.str("songId")?.takeIf { it.isNotBlank() }
            ?: parsedMeta?.str("songId")?.takeIf { it.isNotBlank() }
            ?: songmid
        val songId = rawSongId.removePrefix(prefix).ifBlank { songmid }

        val title = parsed?.str("name")?.takeIf { it.isNotBlank() }
            ?: parsed?.str("title")?.takeIf { it.isNotBlank() }
            ?: track.title
        val singer = parsed?.str("singer")?.takeIf { it.isNotBlank() }
            ?: parsed?.str("artist")?.takeIf { it.isNotBlank() }
            ?: track.artist
        val albumName = parsed?.str("albumName")?.takeIf { it.isNotBlank() } ?: track.album
        val interval = parsed?.str("interval")?.takeIf { it.contains(':') }
            ?: NativeMetadataUtils.formatInterval(track.durationMs)
        val img = parsed?.str("img")?.takeIf { it.isNotBlank() } ?: track.artworkUri.orEmpty()

        map["source"] = platform
        map["id"] = songmid
        map["songmid"] = songmid
        map["songId"] = songId
        map["name"] = title
        map["singer"] = singer
        map["albumName"] = albumName
        map["interval"] = interval
        if (img.isNotEmpty()) map["img"] = img

        val strMediaMid = parsed?.str("strMediaMid")?.takeIf { it.isNotBlank() }
            ?: parsedMeta?.str("strMediaMid")?.takeIf { it.isNotBlank() }
        if (!strMediaMid.isNullOrBlank()) map["strMediaMid"] = strMediaMid

        val hash = parsed?.str("hash")?.takeIf { it.isNotBlank() }
            ?: parsedMeta?.str("hash")?.takeIf { it.isNotBlank() }
        if (!hash.isNullOrBlank()) map["hash"] = hash

        val copyrightId = parsed?.str("copyrightId")?.takeIf { it.isNotBlank() }
            ?: parsedMeta?.str("copyrightId")?.takeIf { it.isNotBlank() }
        if (!copyrightId.isNullOrBlank()) map["copyrightId"] = copyrightId

        if (parsedMeta != null) {
            val healedMeta = LinkedHashMap<String, Any?>()
            for ((k, v) in parsedMeta.map) {
                healedMeta[k] = v
            }
            healedMeta["songId"] = songId
            map["meta"] = healedMeta
        } else {
            map["meta"] = linkedMapOf(
                "songId" to songId,
                "albumName" to albumName,
                "picUrl" to img
            )
        }
        return MiniJson.encode(map)
    }

    fun parseMusicUrlResult(
        sourceId: String,
        sourceName: String,
        rawJson: String,
        requestedQuality: String
    ): ResolvedStream? {
        val parsed = MiniJson.parse(rawJson.trim()) ?: return null
        return when (parsed) {
            MiniJson.JsonNull -> null
            is MiniJson.JsonStr -> {
                val url = normalizeStreamUrlString(parsed.value)
                if (url.isEmpty()) return null
                val safeUrl = validateStreamUrl(sourceId, sourceName, url)
                ResolvedStream(url = safeUrl, quality = requestedQuality, sourceName = sourceName)
            }
            is MiniJson.JsonObj -> {
                val dataVal = parsed["data"]
                if (dataVal is MiniJson.JsonStr && parsed.str("url").isNullOrBlank() && parsed.str("src").isNullOrBlank()) {
                    val url = normalizeStreamUrlString(dataVal.value)
                    if (url.isNotEmpty()) {
                        val safeUrl = validateStreamUrl(sourceId, sourceName, url)
                        return ResolvedStream(url = safeUrl, quality = requestedQuality, sourceName = sourceName)
                    }
                }
                val targetObj = if (parsed.str("url").isNullOrBlank() && parsed.str("src").isNullOrBlank() && dataVal is MiniJson.JsonObj) {
                    dataVal
                } else {
                    parsed
                }
                val url = normalizeStreamUrlString((targetObj.str("url") ?: targetObj.str("src")).orEmpty())
                if (url.isEmpty()) {
                    val errMsg = (targetObj.str("error") ?: targetObj.str("message") ?: targetObj.str("msg")
                        ?: parsed.str("error") ?: parsed.str("message") ?: parsed.str("msg")).orEmpty().trim()
                    if (errMsg.isNotEmpty()) {
                        throw PluginExecutionException(
                            pluginId = sourceId,
                            pluginName = sourceName,
                            userMessage = "$sourceName：$errMsg"
                        )
                    }
                    return null
                }
                val safeUrl = validateStreamUrl(sourceId, sourceName, url)
                val headers = LinkedHashMap<String, String>()
                targetObj.obj("headers")?.map?.forEach { (k, v) ->
                    val valStr = when (v) {
                        is MiniJson.JsonStr -> v.value
                        is MiniJson.JsonNum -> v.raw
                        is MiniJson.JsonBool -> v.value.toString()
                        else -> ""
                    }
                    if (valStr.isNotEmpty()) headers[k] = valStr
                }
                val quality = targetObj.str("type")?.takeIf { it.isNotBlank() }
                    ?: targetObj.str("quality")?.takeIf { it.isNotBlank() }
                    ?: requestedQuality
                ResolvedStream(
                    url = safeUrl,
                    headers = headers,
                    quality = quality,
                    sourceName = sourceName
                )
            }
            else -> null
        }
    }

    private fun normalizeStreamUrlString(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    }

    fun parseLyricResult(rawJson: String): PluginLyricResult? {
        val parsed = MiniJson.parse(rawJson.trim()) ?: return null
        return when (parsed) {
            is MiniJson.JsonStr -> parsed.value.trim().takeIf { it.isNotEmpty() }?.let { PluginLyricResult(lrc = it) }
            is MiniJson.JsonObj -> {
                val lrc = (parsed.str("lyric") ?: parsed.str("lrc") ?: parsed.str("rawLrc"))
                    ?.takeIf { it.isNotBlank() }
                val tlyric = (parsed.str("tlyric") ?: parsed.str("translation") ?: parsed.str("trans"))
                    ?.takeIf { it.isNotBlank() }
                val verbatim = (
                    parsed.str("verbatim")
                        ?: parsed.str("yrc")
                        ?: parsed.str("qrc")
                        ?: parsed.str("krc")
                        ?: parsed.str("crlyric")
                    )?.takeIf { it.isNotBlank() }
                if (lrc == null && tlyric == null && verbatim == null) null
                else PluginLyricResult(lrc = lrc, tlyric = tlyric, verbatim = verbatim)
            }
            else -> null
        }
    }

    fun parsePicResult(rawJson: String): String? {
        val parsed = MiniJson.parse(rawJson.trim()) ?: return null
        val url = when (parsed) {
            is MiniJson.JsonStr -> parsed.value.trim()
            is MiniJson.JsonObj -> (parsed.str("url") ?: parsed.str("pic") ?: parsed.str("img")).orEmpty().trim()
            else -> ""
        }
        return NativeMetadataUtils.validateArtworkUrl(url)
    }

    private val GENERIC_PLUGIN_FILE_STEMS = setOf(
        "latest", "index", "main", "source", "lx_source", "lx-source", "lx-music-source", "music", "script", "plugin"
    )

    fun deriveSafePluginId(
        rawName: String,
        fileNameHint: String?,
        sourceUrl: String? = null
    ): String {
        val trimmedRaw = rawName.trim()
        if (trimmedRaw.isNotEmpty()) {
            val hasNonAscii = trimmedRaw.any { it.code > 0x7F }
            val sanitizedRaw = trimmedRaw.replace(SAFE_ID_REGEX, "_").trim('_')
            if (!hasNonAscii && sanitizedRaw.any { it.isLetterOrDigit() } &&
                sanitizedRaw.lowercase() !in GENERIC_PLUGIN_FILE_STEMS
            ) {
                return sanitizedRaw.take(64)
            }
            // Include a deterministic hash when the display name contains non-ASCII characters
            // (e.g. Chinese names with a shared suffix like "v1") or is a generic stem so distinct
            // sources never collide and silently overwrite each other in SQLite.
            val hash = sha256Short(trimmedRaw)
            val asciiPrefix = sanitizedRaw.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(24).trim('_')
            return if (asciiPrefix.isNotEmpty() && asciiPrefix.lowercase() !in GENERIC_PLUGIN_FILE_STEMS) {
                "lx_${asciiPrefix}_$hash"
            } else {
                "lx_$hash"
            }
        }

        val hintBase = fileNameHint?.substringBeforeLast('.')?.trim().orEmpty()
        if (hintBase.isNotEmpty()) {
            val hasNonAscii = hintBase.any { it.code > 0x7F }
            val sanitizedHint = hintBase.replace(SAFE_ID_REGEX, "_").trim('_')
            val isGenericStem = sanitizedHint.lowercase() in GENERIC_PLUGIN_FILE_STEMS
            if (!hasNonAscii && sanitizedHint.any { it.isLetterOrDigit() } && !isGenericStem) {
                return sanitizedHint.take(64)
            }
            val urlSeed = sourceUrl?.trim().orEmpty()
            val seed = if (isGenericStem && urlSeed.isNotEmpty()) "$hintBase|$urlSeed" else hintBase
            return "lx_${sha256Short(seed)}"
        }

        val urlSeed = sourceUrl?.trim().orEmpty()
        return if (urlSeed.isNotEmpty()) "lx_${sha256Short(urlSeed)}" else "lx_${System.currentTimeMillis()}"
    }

    fun cleanJsErrorMessage(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "音源脚本执行失败"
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
            .ifEmpty { "音源脚本执行失败" }
            .take(180)
    }

    private fun validateStreamUrl(sourceId: String, sourceName: String, url: String): String {
        return when (val check = NetworkUrlValidator.validateUrl(url)) {
            is NetworkUrlValidator.ValidationResult.Allowed -> check.url
            is NetworkUrlValidator.ValidationResult.Blocked -> throw PluginExecutionException(
                pluginId = sourceId,
                pluginName = sourceName,
                userMessage = "音源「$sourceName」返回了不安全的播放地址: ${check.reason}"
            )
        }
    }

    private fun readStringArray(arr: MiniJson.JsonArr?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.size)
        for (i in 0 until arr.size) {
            val s = arr.str(i)?.trim().orEmpty()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    internal fun shortHash(input: String): String = sha256Short(input)

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(12) {
            for (i in 0 until minOf(6, digest.size)) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_DIGITS[b ushr 4])
                append(HEX_DIGITS[b and 0x0F])
            }
        }
    }
}
