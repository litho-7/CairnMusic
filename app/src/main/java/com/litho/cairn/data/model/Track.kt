package com.litho.cairn.data.model

enum class TrackSourceType(val value: Int) {
    LOCAL(0),
    PLUGIN(1);

    companion object {
        fun fromValue(value: Int): TrackSourceType =
            entries.firstOrNull { it.value == value } ?: LOCAL
    }
}

/**
 * Unified track entity shared across local library, online JS plugin search results,
 * playback queue, and mixed playlists.
 *
 * Online tracks never persist ephemeral stream URLs; instead they persist [pluginId],
 * [sourceTrackId], and opaque [extraJson] metadata so the playback resolver can fetch
 * a fresh stream URL on demand.
 */
data class Track(
    val id: String,
    val sourceType: TrackSourceType,
    val pluginId: String? = null,
    val sourceTrackId: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long = 0L,
    val durationMs: Long = 0L,
    val filePath: String? = null,
    val folderPath: String? = null,
    val contentUri: String? = null,
    val artworkUri: String? = null,
    val bitrateKbps: Int = 0,
    val mimeType: String? = null,
    val extraJson: String? = null,
    val dateAddedSec: Long = 0L
) {
    val isLocal: Boolean get() = sourceType == TrackSourceType.LOCAL
    val isOnline: Boolean get() = sourceType == TrackSourceType.PLUGIN

    /**
     * Playback URI passed to Media3. Local tracks use their MediaStore content URI directly;
     * online plugin tracks use a virtual scheme resolved lazily by [CairnResolvingDataSource].
     */
    fun toPlaybackUri(): String = when (sourceType) {
        TrackSourceType.LOCAL -> contentUri ?: filePath.orEmpty()
        TrackSourceType.PLUGIN -> buildPluginUri(pluginId.orEmpty(), sourceTrackId)
    }

    companion object {
        const val PLUGIN_URI_SCHEME = "cairn-plugin"

        fun localId(mediaStoreId: Long): String = "local:$mediaStoreId"

        fun pluginTrackId(pluginId: String, sourceTrackId: String): String =
            "plugin:$pluginId:$sourceTrackId"

        fun buildPluginUri(pluginId: String, sourceTrackId: String): String =
            "$PLUGIN_URI_SCHEME://$pluginId/$sourceTrackId"
    }
}
