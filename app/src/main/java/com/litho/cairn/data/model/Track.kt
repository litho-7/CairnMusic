package com.litho.cairn.data.model

enum class TrackSourceType(val value: Int) {
    LOCAL(0),
    PLUGIN(1);

    companion object {
        fun fromValue(value: Int): TrackSourceType = when (value) {
            0 -> LOCAL
            1 -> PLUGIN
            else -> LOCAL
        }
    }
}

/**
 * Unified track entity shared across local library, native online metadata results,
 * playback queue, and mixed playlists.
 *
 * Online tracks never persist ephemeral stream URLs; instead [pluginId] stores the
 * platform code (e.g. `"wy"`, `"tx"`, `"kw"`, `"kg"`, `"mg"`) alongside [sourceTrackId]
 * and standardized LX `musicInfo` in [extraJson] so any enabled LX 2.0 custom source
 * can resolve a fresh stream URL on demand.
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
    val platformCode: String? get() = pluginId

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

        fun parsePluginTrackId(trackId: String): Pair<String, String>? {
            val prefix = "plugin:"
            if (!trackId.startsWith(prefix)) return null
            val rest = trackId.substring(prefix.length)
            val colonIdx = rest.indexOf(':')
            if (colonIdx <= 0) return null
            val pluginId = rest.substring(0, colonIdx)
            val sourceTrackId = rest.substring(colonIdx + 1)
            if (pluginId.isBlank() || sourceTrackId.isEmpty()) return null
            return pluginId to sourceTrackId
        }

        fun buildPluginUri(pluginId: String, sourceTrackId: String): String =
            "$PLUGIN_URI_SCHEME://$pluginId/${encodePathSegment(sourceTrackId)}"

        fun parsePluginUri(uriString: String): Pair<String, String>? {
            val prefix = "$PLUGIN_URI_SCHEME://"
            if (!uriString.startsWith(prefix)) return null
            val rest = uriString.substring(prefix.length)
            val slashIdx = rest.indexOf('/')
            if (slashIdx <= 0) return null
            val pluginId = rest.substring(0, slashIdx)
            val encodedTrackId = rest.substring(slashIdx + 1)
            if (encodedTrackId.isEmpty()) return null
            return pluginId to decodePathSegment(encodedTrackId)
        }

        fun encodePathSegment(value: String): String {
            if (value.isEmpty()) return ""
            val sb = StringBuilder(value.length)
            val bytes = value.toByteArray(Charsets.UTF_8)
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val isSafe = (c in 'a'.code..'z'.code) ||
                    (c in 'A'.code..'Z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
                if (isSafe) {
                    sb.append(c.toChar())
                } else {
                    sb.append('%')
                    sb.append(HEX_CHARS[c ushr 4])
                    sb.append(HEX_CHARS[c and 0x0F])
                }
            }
            return sb.toString()
        }

        fun decodePathSegment(value: String): String {
            if (!value.contains('%')) return value
            val out = java.io.ByteArrayOutputStream(value.length)
            var i = 0
            while (i < value.length) {
                val ch = value[i]
                if (ch == '%' && i + 2 < value.length) {
                    val hi = value[i + 1].digitToIntOrNull(16)
                    val lo = value[i + 2].digitToIntOrNull(16)
                    if (hi != null && lo != null) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                if (ch.code < 0x80) {
                    out.write(ch.code)
                } else {
                    val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
                    out.write(utf8, 0, utf8.size)
                }
                i++
            }
            return out.toString(Charsets.UTF_8.name())
        }

        private const val HEX_CHARS = "0123456789ABCDEF"
    }
}
