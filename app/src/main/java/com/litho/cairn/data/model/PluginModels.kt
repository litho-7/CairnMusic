package com.litho.cairn.data.model

data class InstalledPlugin(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val enabled: Boolean,
    val scriptPath: String,
    val updatedAt: Long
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
    val tracks: List<Track> = emptyList()
)
