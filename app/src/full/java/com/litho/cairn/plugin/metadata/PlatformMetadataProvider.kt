package com.litho.cairn.plugin.metadata

import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.plugin.MiniJson
import com.litho.cairn.plugin.NetworkUrlValidator
import okhttp3.Response
import java.util.Locale

/**
 * Native Kotlin + OkHttp metadata provider for a specific music platform (`wy`, `tx`, `kw`, ...).
 * Produces standardized LX `musicInfo` payloads bound to [platformCode] rather than any specific JS script.
 */
interface PlatformMetadataProvider {
    val platformCode: String
    val displayName: String

    suspend fun search(keyword: String, page: Int = 1, limit: Int = 20): List<Track>
    suspend fun getLyrics(track: Track): PluginLyricResult?
    suspend fun getCharts(): List<PluginChart>
    suspend fun getChartDetail(chart: PluginChart): List<Track>
    fun matchPlaylistUrl(urlOrId: String): String?
    suspend fun importPlaylist(playlistId: String): PluginPlaylist?
}

object NativeMetadataUtils {

    private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024L
    private val HTML_DEC_ENTITY_REGEX = Regex("&#(\\d+);")
    private val HTML_HEX_ENTITY_REGEX = Regex("&#x([0-9a-fA-F]+);")
    private val BASE64_DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (c in 'A'..'Z') this[c.code] = c.code - 'A'.code
        for (c in 'a'..'z') this[c.code] = c.code - 'a'.code + 26
        for (c in '0'..'9') this[c.code] = c.code - '0'.code + 52
        this['+'.code] = 62
        this['-'.code] = 62
        this['/'.code] = 63
        this['_'.code] = 63
    }

    fun formatInterval(durationMs: Long): String {
        if (durationMs <= 0L) return "00:00"
        val totalSeconds = durationMs / 1000L
        val mins = totalSeconds / 60L
        val secs = totalSeconds % 60L
        return buildString(5) {
            if (mins < 10L) append('0')
            append(mins)
            append(':')
            if (secs < 10L) append('0')
            append(secs)
        }
    }

    fun formatLrcTimestamp(seconds: Double): String {
        if (seconds < 0.0 || seconds.isNaN() || seconds.isInfinite()) return "00:00.00"
        val totalCs = (seconds * 100.0).toLong()
        val mins = totalCs / 6000L
        val secs = (totalCs % 6000L) / 100L
        val cs = totalCs % 100L
        return buildString(8) {
            if (mins < 10L) append('0')
            append(mins)
            append(':')
            if (secs < 10L) append('0')
            append(secs)
            append('.')
            if (cs < 10L) append('0')
            append(cs)
        }
    }

    fun unescapeHtml(raw: String): String {
        if (!raw.contains('&')) return raw
        var text = raw
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
        if (text.contains("&#")) {
            text = HTML_DEC_ENTITY_REGEX.replace(text) { m ->
                val cp = m.groupValues[1].toIntOrNull()
                if (cp != null && cp in 1..0x10FFFF) String(Character.toChars(cp)) else m.value
            }
            if (text.contains("&#x", ignoreCase = true)) {
                text = HTML_HEX_ENTITY_REGEX.replace(text) { m ->
                    val cp = m.groupValues[1].toIntOrNull(16)
                    if (cp != null && cp in 1..0x10FFFF) String(Character.toChars(cp)) else m.value
                }
            }
        }
        return text
    }

    fun validateArtworkUrl(rawUrl: String?): String? {
        val clean = rawUrl?.trim()?.replace("http://", "https://") ?: return null
        if (clean.isEmpty()) return null
        return when (NetworkUrlValidator.validateUrl(clean)) {
            is NetworkUrlValidator.ValidationResult.Allowed -> clean
            is NetworkUrlValidator.ValidationResult.Blocked -> null
        }
    }

    fun readCappedBody(response: Response, maxBytes: Long = MAX_RESPONSE_BYTES): String {
        val body = response.body ?: return ""
        val source = body.source()
        source.request(maxBytes + 1L)
        val buffer = source.buffer
        val count = minOf(buffer.size, maxBytes)
        return String(buffer.readByteArray(count), Charsets.UTF_8)
    }

    fun decodeBase64Utf8(raw: String): String {
        if (raw.isEmpty()) return ""
        var nonWs = 0
        for (i in 0 until raw.length) {
            if (!raw[i].isWhitespace()) nonWs++
        }
        if (nonWs == 0) return ""
        val out = ByteArray((nonWs * 3) / 4 + 1)
        var outIdx = 0
        var buffer = 0
        var bitsLeft = 0
        for (i in 0 until raw.length) {
            val ch = raw[i]
            if (ch.isWhitespace()) continue
            if (ch == '=') break
            val code = ch.code
            if (code >= BASE64_DECODE_TABLE.size) continue
            val val6 = BASE64_DECODE_TABLE[code]
            if (val6 < 0) continue
            buffer = (buffer shl 6) or val6
            bitsLeft += 6
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out[outIdx++] = ((buffer ushr bitsLeft) and 0xFF).toByte()
            }
        }
        return String(out, 0, outIdx, Charsets.UTF_8)
    }

    /**
     * Builds a Cairn [Track] bound to [platform] (`wy`/`tx`/`kw`/...) with standardized
     * LX Music 2.0 `musicInfo` serialized in [Track.extraJson].
     */
    fun buildStandardLxTrack(
        platform: String,
        songmid: String,
        title: String,
        artist: String,
        album: String,
        albumId: String = "",
        durationMs: Long = 0L,
        artworkUrl: String? = null,
        songId: String = songmid,
        strMediaMid: String = "",
        hash: String = "",
        copyrightId: String = "",
        qualities: List<String> = listOf("128k", "320k", "flac"),
        isOriginal: Boolean? = null
    ): Track {
        val safeArtwork = validateArtworkUrl(artworkUrl)
        val cleanTitle = unescapeHtml(title.trim()).ifBlank { "未知歌曲" }
        val cleanArtist = unescapeHtml(artist.trim()).ifBlank { "未知艺术家" }
        val cleanAlbum = unescapeHtml(album.trim())
        val interval = formatInterval(durationMs)
        val qualityList = qualities.ifEmpty { listOf("128k", "320k") }

        val typesArray = qualityList.map { q -> linkedMapOf("type" to q, "size" to "") }
        val typesMap = LinkedHashMap<String, Map<String, String>>(qualityList.size)
        for (q in qualityList) {
            typesMap[q] = linkedMapOf("size" to "")
        }

        val metaObj = linkedMapOf<String, Any?>(
            "songId" to songId,
            "albumName" to cleanAlbum,
            "albumId" to albumId,
            "picUrl" to safeArtwork.orEmpty(),
            "strMediaMid" to strMediaMid,
            "hash" to hash,
            "copyrightId" to copyrightId,
            "qualitys" to typesArray,
            "_qualitys" to typesMap
        )

        val musicInfo = linkedMapOf<String, Any?>(
            "source" to platform,
            "id" to songmid,
            "songmid" to songmid,
            "songId" to songId,
            "strMediaMid" to strMediaMid,
            "hash" to hash,
            "copyrightId" to copyrightId,
            "name" to cleanTitle,
            "singer" to cleanArtist,
            "albumName" to cleanAlbum,
            "albumId" to albumId,
            "interval" to interval,
            "durationMs" to durationMs,
            "img" to safeArtwork.orEmpty(),
            "types" to typesArray,
            "_types" to typesMap,
            "meta" to metaObj
        )
        if (isOriginal != null) {
            musicInfo["isOriginal"] = isOriginal
        }

        return Track(
            id = Track.pluginTrackId(platform, songmid),
            sourceType = TrackSourceType.PLUGIN,
            pluginId = platform,
            sourceTrackId = songmid,
            title = cleanTitle,
            artist = cleanArtist,
            album = cleanAlbum,
            durationMs = durationMs,
            artworkUri = safeArtwork,
            extraJson = MiniJson.encode(musicInfo)
        )
    }
}
