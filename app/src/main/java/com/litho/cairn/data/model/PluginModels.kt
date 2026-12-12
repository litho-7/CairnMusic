package com.litho.cairn.data.model

data class PluginUserVariable(
    val key: String,
    val name: String,
    val hint: String = ""
)

object PluginLoginMethod {
    const val COOKIE = "cookie"
    const val PASSWORD = "password"
    const val CAPTCHA = "captcha"
    const val QR = "qr"
}

data class PluginCapabilities(
    val loginMethods: List<String> = emptyList(),
    val supportsLoginStatus: Boolean = false,
    val supportsCharts: Boolean = false,
    val supportsDailyRecommend: Boolean = false,
    val supportsUserPlaylists: Boolean = false,
    val supportsImportPlaylist: Boolean = false,
    val supportsLxSource: Boolean = false,
    val lxSources: List<String> = emptyList()
) {
    val supportsLogin: Boolean
        get() = loginMethods.isNotEmpty() || supportsLoginStatus
}

data class PluginLoginStatus(
    val loggedIn: Boolean,
    val userId: String? = null,
    val nickname: String? = null,
    val avatarUrl: String? = null,
    val summary: String? = null
)

data class PluginAuthResult(
    val success: Boolean,
    val message: String? = null,
    val status: PluginLoginStatus? = null
)

data class PluginQrCode(
    val key: String,
    val qrUrl: String? = null,
    val qrImageBase64: String? = null
)

data class PluginQrStatus(
    val status: String,
    val message: String? = null,
    val authStatus: PluginLoginStatus? = null
) {
    companion object {
        const val WAITING = "waiting"
        const val SCANNED = "scanned"
        const val CONFIRMED = "confirmed"
        const val EXPIRED = "expired"
        const val ERROR = "error"
    }
}

data class PluginPlaylist(
    val id: String,
    val title: String,
    val pluginId: String,
    val pluginName: String,
    val coverUrl: String? = null,
    val trackCount: Int = 0,
    val creator: String? = null,
    val description: String? = null,
    val tracks: List<Track> = emptyList(),
    val extraJson: String? = null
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
    val userVariables: List<PluginUserVariable> = emptyList(),
    val capabilities: PluginCapabilities = PluginCapabilities()
)

data class ResolvedStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val quality: String? = null,
    val mimeType: String? = null
)

data class PluginLyricResult(
    val lrc: String? = null,
    val tlyric: String? = null
)

data class PluginChart(
    val id: String,
    val title: String,
    val pluginId: String,
    val pluginName: String,
    val tracks: List<Track> = emptyList(),
    val coverUrl: String? = null,
    val description: String? = null,
    val extraJson: String? = null
)

data class PluginError(
    val pluginId: String,
    val pluginName: String,
    val message: String
)

data class PluginSearchResult(
    val tracks: List<Track>,
    val errors: List<PluginError> = emptyList()
)
