package com.litho.cairn.data.model

/**
 * Standard LX Music platform codes shared between native metadata providers and LX 2.0 custom sources.
 */
object MusicPlatform {
    const val WY = "wy"
    const val TX = "tx"
    const val KW = "kw"
    const val KG = "kg"
    const val MG = "mg"

    val BUILTIN_PLATFORMS: List<String> = listOf(WY, TX, KW)

    fun displayName(code: String?): String = when (code?.lowercase()?.trim()) {
        WY -> "网易云"
        TX -> "QQ音乐"
        KW -> "酷我"
        KG -> "酷狗"
        MG -> "咪咕"
        else -> code?.uppercase()?.ifBlank { "在线" } ?: "在线"
    }

    fun shortBadge(code: String?): String = when (code?.lowercase()?.trim()) {
        WY -> "网易"
        TX -> "QQ"
        KW -> "酷我"
        KG -> "酷狗"
        MG -> "咪咕"
        else -> "在线"
    }

    fun normalizeCode(raw: String?, extraJson: String? = null): String? {
        val clean = raw?.lowercase()?.trim().orEmpty()
        if (clean in setOf(WY, TX, KW, KG, MG)) return clean

        val hint = "$clean ${extraJson?.lowercase().orEmpty()}"
        return when {
            hint.contains("netease") || hint.contains("wangyi") || hint.contains("163") ||
                hint.contains("网易") || hint.contains("\"source\":\"wy\"") -> WY
            hint.contains("qq") || hint.contains("tencent") ||
                hint.contains("\"source\":\"tx\"") -> TX
            hint.contains("kuwo") || hint.contains("酷我") ||
                hint.contains("\"source\":\"kw\"") -> KW
            hint.contains("kugou") || hint.contains("酷狗") ||
                hint.contains("\"source\":\"kg\"") -> KG
            hint.contains("migu") || hint.contains("咪咕") ||
                hint.contains("\"source\":\"mg\"") -> MG
            clean.isNotEmpty() -> clean
            else -> null
        }
    }
}

data class LxPlatformSupport(
    val platform: String,
    val name: String = "",
    val actions: List<String> = emptyList(),
    val qualities: List<String> = emptyList()
)

data class InstalledPlugin(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val enabled: Boolean,
    val scriptPath: String,
    val updatedAt: Long,
    val priority: Int = 0,
    val sourceUrl: String? = null,
    val supportedPlatforms: List<String> = emptyList(),
    val platformDetails: List<LxPlatformSupport> = emptyList()
)

data class ResolvedStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val quality: String? = null,
    val mimeType: String? = null,
    val sourceName: String? = null
)

data class PluginLyricResult(
    val lrc: String? = null,
    val tlyric: String? = null,
    val verbatim: String? = null
)

data class DownloadTrackResult(
    val filePath: String,
    val contentUri: String? = null,
    val quality: String,
    val alreadyExists: Boolean = false
)

data class PluginPlaylist(
    val id: String,
    val title: String,
    val platform: String,
    val platformName: String,
    val coverUrl: String? = null,
    val trackCount: Int = 0,
    val creator: String? = null,
    val description: String? = null,
    val tracks: List<Track> = emptyList(),
    val extraJson: String? = null
)

data class PluginChart(
    val id: String,
    val title: String,
    val platform: String,
    val platformName: String,
    val tracks: List<Track> = emptyList(),
    val coverUrl: String? = null,
    val description: String? = null,
    val extraJson: String? = null
)

data class PluginError(
    val sourceId: String,
    val sourceName: String,
    val message: String
)

data class PluginSearchResult(
    val tracks: List<Track>,
    val errors: List<PluginError> = emptyList()
)
