package com.litho.cairn.data.settings

import com.litho.cairn.data.local.LocalOnlineLink
import com.litho.cairn.data.model.AppUsageStats
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import java.util.Locale

data class PlayStatsBackupEntry(
    val trackId: String,
    val completeCount: Int,
    val skipCount: Int,
    val lastPlayedAt: Long,
    val playCount: Int = 0,
    val totalListenMs: Long = 0L,
    val firstListenAt: Long = 0L
)

data class PlaylistTrackBackupEntry(
    val trackId: String,
    val position: Int,
    val addedAt: Long
)

data class PlaylistBackupItem(
    val name: String,
    val createdAt: Long,
    val isSystemFavorites: Boolean,
    val entries: List<PlaylistTrackBackupEntry>
)

data class UserDataBackup(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val playStats: List<PlayStatsBackupEntry> = emptyList(),
    val playlists: List<PlaylistBackupItem> = emptyList(),
    val tracks: List<Track> = emptyList(),
    val localOnlineLinks: List<LocalOnlineLink> = emptyList(),
    val appUsage: AppUsageStats? = null
) {
    val hasAppUsage: Boolean
        get() = appUsage != null && (appUsage.appOpenCount > 0 || appUsage.totalListenMs > 0L)

    val isEmpty: Boolean
        get() = playStats.isEmpty() &&
            playlists.isEmpty() &&
            tracks.isEmpty() &&
            localOnlineLinks.isEmpty() &&
            !hasAppUsage

    companion object {
        const val CURRENT_FORMAT_VERSION = 3
    }
}

data class UserDataImportSummary(
    val mergedStatsCount: Int = 0,
    val mergedPlaylistCount: Int = 0,
    val mergedTrackLinkCount: Int = 0,
    val mergedOnlineLinkCount: Int = 0
)

/**
 * Dependency-free JSON codec for Cairn listening stats, app usage, favorites, playlists, and local-online links.
 */
object UserDataBackupCodec {

    fun encode(data: UserDataBackup): String = buildString(2048) {
        append("{\n")
        append("  \"formatVersion\": ").append(data.formatVersion).append(",\n")

        append("  \"playStats\": [\n")
        append(
            data.playStats.joinToString(",\n") { s ->
                "    {\"trackId\": ${quote(s.trackId)}, \"playCount\": ${s.playCount}, \"completeCount\": ${s.completeCount}, \"skipCount\": ${s.skipCount}, \"totalListenMs\": ${s.totalListenMs}, \"firstListenAt\": ${s.firstListenAt}, \"lastPlayedAt\": ${s.lastPlayedAt}}"
            }
        )
        append("\n  ],\n")

        append("  \"playlists\": [\n")
        append(
            data.playlists.joinToString(",\n") { p ->
                val entriesJson = p.entries.joinToString(", ") { e ->
                    "{\"trackId\": ${quote(e.trackId)}, \"position\": ${e.position}, \"addedAt\": ${e.addedAt}}"
                }
                "    {\"name\": ${quote(p.name)}, \"createdAt\": ${p.createdAt}, \"isSystemFavorites\": ${p.isSystemFavorites}, \"entries\": [$entriesJson]}"
            }
        )
        append("\n  ],\n")

        append("  \"tracks\": [\n")
        append(
            data.tracks.joinToString(",\n") { t ->
                val fields = listOfNotNull(
                    "\"id\": ${quote(t.id)}",
                    "\"sourceType\": ${t.sourceType.value}",
                    t.pluginId?.let { "\"pluginId\": ${quote(it)}" },
                    "\"sourceTrackId\": ${quote(t.sourceTrackId)}",
                    "\"title\": ${quote(t.title)}",
                    "\"artist\": ${quote(t.artist)}",
                    "\"album\": ${quote(t.album)}",
                    "\"albumId\": ${t.albumId}",
                    "\"durationMs\": ${t.durationMs}",
                    t.filePath?.let { "\"filePath\": ${quote(it)}" },
                    t.folderPath?.let { "\"folderPath\": ${quote(it)}" },
                    t.contentUri?.let { "\"contentUri\": ${quote(it)}" },
                    t.artworkUri?.let { "\"artworkUri\": ${quote(it)}" },
                    "\"bitrateKbps\": ${t.bitrateKbps}",
                    t.mimeType?.let { "\"mimeType\": ${quote(it)}" },
                    t.extraJson?.let { "\"extraJson\": ${quote(it)}" },
                    "\"dateAddedSec\": ${t.dateAddedSec}"
                )
                "    {${fields.joinToString(", ")}}"
            }
        )
        append("\n  ]")

        if (data.localOnlineLinks.isNotEmpty()) {
            append(",\n  \"localOnlineLinks\": [\n")
            append(
                data.localOnlineLinks.joinToString(",\n") { link ->
                    val fields = listOfNotNull(
                        "\"localTrackId\": ${quote(link.localTrackId)}",
                        link.filePath?.let { "\"filePath\": ${quote(it)}" },
                        "\"onlineTrackId\": ${quote(link.onlineTrackId)}",
                        "\"platform\": ${quote(link.platform)}",
                        "\"sourceTrackId\": ${quote(link.sourceTrackId)}",
                        "\"quality\": ${quote(link.quality)}",
                        "\"title\": ${quote(link.title)}",
                        "\"artist\": ${quote(link.artist)}",
                        "\"album\": ${quote(link.album)}",
                        link.artworkUri?.let { "\"artworkUri\": ${quote(it)}" },
                        "\"linkedAt\": ${link.linkedAt}"
                    )
                    "    {${fields.joinToString(", ")}}"
                }
            )
            append("\n  ]")
        }

        if (data.hasAppUsage) {
            val u = data.appUsage!!
            append(",\n  \"appUsage\": {")
            append("\"appOpenCount\": ${u.appOpenCount}, ")
            append("\"totalListenMs\": ${u.totalListenMs}, ")
            append("\"firstOpenAt\": ${u.firstOpenAtMs}, ")
            append("\"lastOpenAt\": ${u.lastOpenAtMs}")
            append("}")
        }
        append("\n}\n")
    }

    fun decode(jsonText: String): Result<UserDataBackup> = runCatching {
        val root = CairnConfigBackupManager.parseJsonObject(jsonText)
            ?: throw IllegalArgumentException("无法解析 user_data.json")
        val formatVersion = root.intVal("formatVersion") ?: UserDataBackup.CURRENT_FORMAT_VERSION

        val stats = (root["playStats"] as? List<*>).orEmpty().mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val trackId = (m["trackId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            PlayStatsBackupEntry(
                trackId = trackId,
                completeCount = (m.intVal("completeCount") ?: 0).coerceAtLeast(0),
                skipCount = (m.intVal("skipCount") ?: 0).coerceAtLeast(0),
                firstListenAt = (m.longVal("firstListenAt") ?: 0L).coerceAtLeast(0L),
                lastPlayedAt = (m.longVal("lastPlayedAt") ?: 0L).coerceAtLeast(0L),
                playCount = (m.intVal("playCount") ?: 0).coerceAtLeast(0),
                totalListenMs = (m.longVal("totalListenMs") ?: 0L).coerceAtLeast(0L)
            )
        }

        val playlists = (root["playlists"] as? List<*>).orEmpty().mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val name = (m["name"] as? String)?.trim().orEmpty()
            val isFav = m.boolVal("isSystemFavorites") ?: false
            if (name.isEmpty() && !isFav) return@mapNotNull null
            val entries = (m["entries"] as? List<*>).orEmpty().mapNotNull { entry ->
                val em = entry as? Map<*, *> ?: return@mapNotNull null
                val trackId = (em["trackId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                PlaylistTrackBackupEntry(
                    trackId = trackId,
                    position = (em.intVal("position") ?: 0).coerceAtLeast(0),
                    addedAt = (em.longVal("addedAt") ?: 0L).coerceAtLeast(0L)
                )
            }
            PlaylistBackupItem(
                name = if (isFav && name.isEmpty()) "我喜欢的音乐" else name,
                createdAt = (m.longVal("createdAt") ?: 0L).coerceAtLeast(0L),
                isSystemFavorites = isFav,
                entries = entries
            )
        }

        val tracks = (root["tracks"] as? List<*>).orEmpty().mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val id = (m["id"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val sourceTrackId = (m["sourceTrackId"] as? String) ?: return@mapNotNull null
            val title = (m["title"] as? String).orEmpty()
            Track(
                id = id,
                sourceType = TrackSourceType.fromValue(m.intVal("sourceType") ?: 0),
                pluginId = m["pluginId"] as? String,
                sourceTrackId = sourceTrackId,
                title = title,
                artist = (m["artist"] as? String).orEmpty(),
                album = (m["album"] as? String).orEmpty(),
                albumId = m.longVal("albumId") ?: 0L,
                durationMs = (m.longVal("durationMs") ?: 0L).coerceAtLeast(0L),
                filePath = m["filePath"] as? String,
                folderPath = m["folderPath"] as? String,
                contentUri = m["contentUri"] as? String,
                artworkUri = m["artworkUri"] as? String,
                bitrateKbps = (m.intVal("bitrateKbps") ?: 0).coerceAtLeast(0),
                mimeType = m["mimeType"] as? String,
                extraJson = m["extraJson"] as? String,
                dateAddedSec = (m.longVal("dateAddedSec") ?: 0L).coerceAtLeast(0L)
            )
        }

        val localOnlineLinks = (root["localOnlineLinks"] as? List<*>).orEmpty().mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val localTrackId = (m["localTrackId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val onlineTrackId = (m["onlineTrackId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            LocalOnlineLink(
                localTrackId = localTrackId,
                filePath = m["filePath"] as? String,
                onlineTrackId = onlineTrackId,
                platform = (m["platform"] as? String).orEmpty(),
                sourceTrackId = (m["sourceTrackId"] as? String).orEmpty(),
                quality = (m["quality"] as? String)?.takeIf { it.isNotBlank() } ?: "standard",
                title = (m["title"] as? String).orEmpty(),
                artist = (m["artist"] as? String).orEmpty(),
                album = (m["album"] as? String).orEmpty(),
                artworkUri = m["artworkUri"] as? String,
                linkedAt = (m.longVal("linkedAt") ?: 0L).coerceAtLeast(0L)
            )
        }

        val appUsage = (root["appUsage"] as? Map<*, *>)?.let { m ->
            AppUsageStats(
                appOpenCount = (m.intVal("appOpenCount") ?: 0).coerceAtLeast(0),
                totalListenMs = (m.longVal("totalListenMs") ?: 0L).coerceAtLeast(0L),
                firstOpenAtMs = (m.longVal("firstOpenAt") ?: 0L).coerceAtLeast(0L),
                lastOpenAtMs = (m.longVal("lastOpenAt") ?: 0L).coerceAtLeast(0L)
            )
        }

        UserDataBackup(
            formatVersion = formatVersion,
            playStats = stats,
            playlists = playlists,
            tracks = tracks,
            localOnlineLinks = localOnlineLinks,
            appUsage = appUsage
        )
    }

    private fun Map<*, *>.intVal(key: String): Int? = when (val v = this[key]) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun Map<*, *>.longVal(key: String): Long? = when (val v = this[key]) {
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull()
        else -> null
    }

    private fun Map<*, *>.boolVal(key: String): Boolean? = when (val v = this[key]) {
        is Boolean -> v
        is String -> when {
            v.equals("true", ignoreCase = true) -> true
            v.equals("false", ignoreCase = true) -> false
            else -> null
        }
        else -> null
    }

    private fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }
}
