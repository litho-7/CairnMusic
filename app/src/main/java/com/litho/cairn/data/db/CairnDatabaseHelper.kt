package com.litho.cairn.data.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.LxPlatformSupport
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.diagnostics.CairnLogger
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight, zero-reflection SQLite persistence layer using WAL mode.
 * Keeps APK size and cold-start overhead minimal while supporting unified
 * local + online plugin tracks and mixed playlists.
 */
class CairnDatabaseHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        CairnLogger.i("CairnDatabaseHelper", "Creating SQLite schema v$DB_VERSION")
        db.execSQL(
            """
            CREATE TABLE tracks (
                id TEXT PRIMARY KEY NOT NULL,
                source_type INTEGER NOT NULL,
                plugin_id TEXT,
                source_track_id TEXT NOT NULL,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                album TEXT NOT NULL,
                album_id INTEGER NOT NULL DEFAULT 0,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                file_path TEXT,
                folder_path TEXT,
                content_uri TEXT,
                artwork_uri TEXT,
                bitrate_kbps INTEGER NOT NULL DEFAULT 0,
                mime_type TEXT,
                extra_json TEXT,
                date_added_sec INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_tracks_source_type ON tracks(source_type)")
        db.execSQL("CREATE INDEX idx_tracks_album_id ON tracks(album_id)")
        db.execSQL("CREATE INDEX idx_tracks_artist ON tracks(artist)")
        db.execSQL("CREATE INDEX idx_tracks_folder ON tracks(folder_path)")

        db.execSQL(
            """
            CREATE TABLE playlists (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                is_system_favorites INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE playlist_tracks (
                playlist_id INTEGER NOT NULL,
                track_id TEXT NOT NULL,
                position INTEGER NOT NULL,
                added_at INTEGER NOT NULL,
                PRIMARY KEY (playlist_id, track_id),
                FOREIGN KEY (playlist_id) REFERENCES playlists(id) ON DELETE CASCADE,
                FOREIGN KEY (track_id) REFERENCES tracks(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_playlist_tracks_order ON playlist_tracks(playlist_id, position)")

        db.execSQL(
            """
            CREATE TABLE plugins (
                id TEXT PRIMARY KEY NOT NULL,
                name TEXT NOT NULL,
                version TEXT NOT NULL,
                author TEXT NOT NULL,
                description TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                script_path TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                priority INTEGER NOT NULL DEFAULT 0,
                source_url TEXT,
                user_variables_json TEXT NOT NULL DEFAULT '',
                capabilities_json TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE plugin_env (
                plugin_id TEXT NOT NULL,
                var_key TEXT NOT NULL,
                var_value TEXT NOT NULL,
                PRIMARY KEY (plugin_id, var_key),
                FOREIGN KEY (plugin_id) REFERENCES plugins(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE lyric_cache (
                track_id TEXT PRIMARY KEY NOT NULL,
                lrc TEXT,
                tlyric TEXT,
                verbatim TEXT,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_lyric_cache_updated ON lyric_cache(updated_at)")

        // Seed built-in Favorites playlist (id = 1)
        val favValues = ContentValues().apply {
            put("id", Playlist.FAVORITES_ID)
            put("name", "我喜欢的音乐")
            put("created_at", System.currentTimeMillis())
            put("is_system_favorites", 1)
        }
        db.insert("playlists", null, favValues)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        CairnLogger.i("CairnDatabaseHelper", "Upgrading SQLite schema from v$oldVersion to v$newVersion")
        if (oldVersion < 2) {
            runCatching {
                db.execSQL("ALTER TABLE plugins ADD COLUMN user_variables_json TEXT NOT NULL DEFAULT ''")
            }
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS plugin_env (
                    plugin_id TEXT NOT NULL,
                    var_key TEXT NOT NULL,
                    var_value TEXT NOT NULL,
                    PRIMARY KEY (plugin_id, var_key),
                    FOREIGN KEY (plugin_id) REFERENCES plugins(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS lyric_cache (
                    track_id TEXT PRIMARY KEY NOT NULL,
                    lrc TEXT,
                    tlyric TEXT,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_lyric_cache_updated ON lyric_cache(updated_at)")
        }
        if (oldVersion < 3) {
            runCatching {
                db.execSQL("ALTER TABLE plugins ADD COLUMN capabilities_json TEXT NOT NULL DEFAULT ''")
            }
        }
        if (oldVersion < 4) {
            runCatching {
                db.execSQL("ALTER TABLE plugins ADD COLUMN priority INTEGER NOT NULL DEFAULT 0")
            }
            runCatching {
                db.execSQL("ALTER TABLE plugins ADD COLUMN source_url TEXT")
            }
        }
        if (oldVersion < 5) {
            runCatching {
                db.execSQL("ALTER TABLE lyric_cache ADD COLUMN verbatim TEXT")
            }
        }
    }

    fun replaceLocalTracks(tracks: List<Track>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val newIds = tracks.mapTo(HashSet(tracks.size)) { it.id }

            // Upsert all current local tracks
            for (track in tracks) {
                db.insertWithOnConflict(
                    "tracks",
                    null,
                    track.toContentValues(),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }

            // Remove stale local tracks that are no longer on disk
            val existingLocalIds = mutableListOf<String>()
            db.rawQuery(
                "SELECT id FROM tracks WHERE source_type = ?",
                arrayOf(TrackSourceType.LOCAL.value.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    existingLocalIds.add(cursor.getString(0))
                }
            }
            for (oldId in existingLocalIds) {
                if (oldId !in newIds) {
                    db.delete("tracks", "id = ?", arrayOf(oldId))
                }
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsertTrack(track: Track) {
        writableDatabase.insertWithOnConflict(
            "tracks",
            null,
            track.toContentValues(),
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun upsertTracks(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (track in tracks) {
                db.insertWithOnConflict(
                    "tracks",
                    null,
                    track.toContentValues(),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getTrackById(trackId: String): Track? {
        return readableDatabase.rawQuery(
            "SELECT * FROM tracks WHERE id = ? LIMIT 1",
            arrayOf(trackId)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.toTrack() else null
        }
    }

    fun getLocalTracks(): List<Track> {
        val result = ArrayList<Track>(256)
        readableDatabase.rawQuery(
            "SELECT * FROM tracks WHERE source_type = ? ORDER BY title COLLATE NOCASE ASC",
            arrayOf(TrackSourceType.LOCAL.value.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursor.toTrack())
            }
        }
        return result
    }

    fun getPlaylists(): List<Playlist> {
        val result = ArrayList<Playlist>()
        readableDatabase.rawQuery(
            """
            SELECT p.id, p.name, p.created_at, p.is_system_favorites,
                   (SELECT COUNT(*) FROM playlist_tracks pt WHERE pt.playlist_id = p.id) AS track_count
            FROM playlists p
            ORDER BY p.is_system_favorites DESC, p.created_at DESC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    Playlist(
                        id = cursor.getLong(0),
                        name = cursor.getString(1),
                        createdAt = cursor.getLong(2),
                        isSystemFavorites = cursor.getInt(3) == 1,
                        trackCount = cursor.getInt(4)
                    )
                )
            }
        }
        return result
    }

    fun createPlaylist(name: String): Long {
        val values = ContentValues().apply {
            put("name", name.trim())
            put("created_at", System.currentTimeMillis())
            put("is_system_favorites", 0)
        }
        return writableDatabase.insert("playlists", null, values)
    }

    fun createPlaylistWithTracks(name: String, tracks: List<Track>): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val values = ContentValues().apply {
                put("name", name.trim())
                put("created_at", now)
                put("is_system_favorites", 0)
            }
            val playlistId = db.insert("playlists", null, values)
            if (playlistId > 0L) {
                var pos = 0
                for (track in tracks) {
                    db.insertWithOnConflict(
                        "tracks",
                        null,
                        track.toContentValues(),
                        SQLiteDatabase.CONFLICT_REPLACE
                    )
                    val link = ContentValues().apply {
                        put("playlist_id", playlistId)
                        put("track_id", track.id)
                        put("position", pos++)
                        put("added_at", now)
                    }
                    db.insertWithOnConflict("playlist_tracks", null, link, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
            db.setTransactionSuccessful()
            return playlistId
        } finally {
            db.endTransaction()
        }
    }

    fun deletePlaylist(playlistId: Long) {
        if (playlistId == Playlist.FAVORITES_ID) return
        writableDatabase.delete("playlists", "id = ?", arrayOf(playlistId.toString()))
    }

    fun renamePlaylist(playlistId: Long, newName: String) {
        if (playlistId == Playlist.FAVORITES_ID) return
        val values = ContentValues().apply { put("name", newName.trim()) }
        writableDatabase.update("playlists", values, "id = ?", arrayOf(playlistId.toString()))
    }

    fun addTrackToPlaylist(playlistId: Long, track: Track) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // Ensure track metadata snapshot exists in `tracks` (works identically for LOCAL & PLUGIN tracks)
            db.insertWithOnConflict(
                "tracks",
                null,
                track.toContentValues(),
                SQLiteDatabase.CONFLICT_REPLACE
            )
            val nextPosition = db.rawQuery(
                "SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_tracks WHERE playlist_id = ?",
                arrayOf(playlistId.toString())
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

            val link = ContentValues().apply {
                put("playlist_id", playlistId)
                put("track_id", track.id)
                put("position", nextPosition)
                put("added_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("playlist_tracks", null, link, SQLiteDatabase.CONFLICT_IGNORE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun removeTrackFromPlaylist(playlistId: Long, trackId: String) {
        writableDatabase.delete(
            "playlist_tracks",
            "playlist_id = ? AND track_id = ?",
            arrayOf(playlistId.toString(), trackId)
        )
    }

    fun getTracksInPlaylist(playlistId: Long): List<Track> {
        val result = ArrayList<Track>()
        readableDatabase.rawQuery(
            """
            SELECT t.*
            FROM tracks t
            INNER JOIN playlist_tracks pt ON t.id = pt.track_id
            WHERE pt.playlist_id = ?
            ORDER BY pt.position ASC, pt.added_at DESC
            """.trimIndent(),
            arrayOf(playlistId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursor.toTrack())
            }
        }
        return result
    }

    fun getFavoriteTrackIds(): Set<String> {
        val ids = HashSet<String>()
        readableDatabase.rawQuery(
            "SELECT track_id FROM playlist_tracks WHERE playlist_id = ?",
            arrayOf(Playlist.FAVORITES_ID.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                ids.add(cursor.getString(0))
            }
        }
        return ids
    }

    // --- Plugin metadata CRUD (used only by `full` flavor) ---

    fun getPlugins(): List<InstalledPlugin> {
        val result = ArrayList<InstalledPlugin>()
        readableDatabase.rawQuery(
            "SELECT * FROM plugins ORDER BY priority ASC, updated_at DESC",
            null
        ).use { cursor ->
            val priorityColIndex = cursor.getColumnIndex("priority")
            val sourceUrlColIndex = cursor.getColumnIndex("source_url")
            val capsColIndex = cursor.getColumnIndex("capabilities_json")
            while (cursor.moveToNext()) {
                val priority = if (priorityColIndex >= 0 && !cursor.isNull(priorityColIndex)) {
                    cursor.getInt(priorityColIndex)
                } else {
                    0
                }
                val sourceUrl = if (sourceUrlColIndex >= 0 && !cursor.isNull(sourceUrlColIndex)) {
                    cursor.getString(sourceUrlColIndex)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val capsJson = if (capsColIndex >= 0 && !cursor.isNull(capsColIndex)) {
                    cursor.getString(capsColIndex)
                } else {
                    ""
                }
                val details = parsePlatformDetailsJson(capsJson)
                result.add(
                    InstalledPlugin(
                        id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
                        name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
                        version = cursor.getString(cursor.getColumnIndexOrThrow("version")),
                        author = cursor.getString(cursor.getColumnIndexOrThrow("author")),
                        description = cursor.getString(cursor.getColumnIndexOrThrow("description")),
                        enabled = cursor.getInt(cursor.getColumnIndexOrThrow("enabled")) == 1,
                        scriptPath = cursor.getString(cursor.getColumnIndexOrThrow("script_path")),
                        updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at")),
                        priority = priority,
                        sourceUrl = sourceUrl,
                        supportedPlatforms = details.map { it.platform }.distinct(),
                        platformDetails = details
                    )
                )
            }
        }
        return result
    }

    fun upsertPlugin(plugin: InstalledPlugin) {
        val values = ContentValues().apply {
            put("id", plugin.id)
            put("name", plugin.name)
            put("version", plugin.version)
            put("author", plugin.author)
            put("description", plugin.description)
            put("enabled", if (plugin.enabled) 1 else 0)
            put("script_path", plugin.scriptPath)
            put("updated_at", plugin.updatedAt)
            put("priority", plugin.priority)
            put("source_url", plugin.sourceUrl)
            put("user_variables_json", "")
            put("capabilities_json", encodePlatformDetailsJson(plugin))
        }
        writableDatabase.insertWithOnConflict("plugins", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        val values = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        writableDatabase.update("plugins", values, "id = ?", arrayOf(pluginId))
    }

    fun updatePluginPriorities(orderedIds: List<String>) {
        if (orderedIds.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            orderedIds.forEachIndexed { index, id ->
                val values = ContentValues().apply { put("priority", index) }
                db.update("plugins", values, "id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deletePlugin(pluginId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("plugin_env", "plugin_id = ?", arrayOf(pluginId))
            db.delete("plugins", "id = ?", arrayOf(pluginId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getCachedLyric(trackId: String, maxAgeMs: Long): PluginLyricResult? {
        val now = System.currentTimeMillis()
        readableDatabase.rawQuery(
            "SELECT lrc, tlyric, verbatim, updated_at FROM lyric_cache WHERE track_id = ? LIMIT 1",
            arrayOf(trackId)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val updatedAt = cursor.getLong(3)
            if (maxAgeMs > 0L && now - updatedAt > maxAgeMs) {
                return null
            }
            val lrc = if (cursor.isNull(0)) null else cursor.getString(0)
            val tlyric = if (cursor.isNull(1)) null else cursor.getString(1)
            val verbatim = if (cursor.isNull(2)) null else cursor.getString(2)
            if (lrc.isNullOrBlank() && tlyric.isNullOrBlank() && verbatim.isNullOrBlank()) return null
            return PluginLyricResult(lrc = lrc, tlyric = tlyric, verbatim = verbatim)
        }
    }

    fun putCachedLyric(trackId: String, result: PluginLyricResult) {
        if (result.lrc.isNullOrBlank() && result.tlyric.isNullOrBlank() && result.verbatim.isNullOrBlank()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("track_id", trackId)
                put("lrc", result.lrc)
                put("tlyric", result.tlyric)
                put("verbatim", result.verbatim)
                put("updated_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("lyric_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

            val total = db.rawQuery("SELECT COUNT(*) FROM lyric_cache", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            if (total > MAX_LYRIC_CACHE_ROWS) {
                val excess = total - MAX_LYRIC_CACHE_ROWS
                db.execSQL(
                    """
                    DELETE FROM lyric_cache
                    WHERE track_id IN (
                        SELECT track_id FROM lyric_cache ORDER BY updated_at ASC LIMIT $excess
                    )
                    """.trimIndent()
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteCachedLyricsByPlugin(pluginId: String) {
        writableDatabase.delete("lyric_cache", "track_id LIKE ?", arrayOf("plugin:$pluginId:%"))
    }

    fun clearLyricCache() {
        writableDatabase.delete("lyric_cache", null, null)
    }

    private fun parsePlatformDetailsJson(raw: String): List<LxPlatformSupport> {
        if (raw.isBlank()) return emptyList()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val detailsArr = obj.optJSONArray("platformDetails")
        if (detailsArr != null) {
            val out = ArrayList<LxPlatformSupport>(detailsArr.length())
            for (i in 0 until detailsArr.length()) {
                val item = detailsArr.optJSONObject(i) ?: continue
                val platform = item.optString("platform").trim().lowercase()
                if (platform.isEmpty()) continue
                val name = item.optString("name")
                val actions = readStringArray(item.optJSONArray("actions"))
                val qualities = readStringArray(item.optJSONArray("qualities"))
                out.add(LxPlatformSupport(platform = platform, name = name, actions = actions, qualities = qualities))
            }
            return out
        }
        // Legacy fallback for existing DB rows migrated from v3
        val legacyArr = obj.optJSONArray("lxSources") ?: return emptyList()
        val out = ArrayList<LxPlatformSupport>(legacyArr.length())
        for (i in 0 until legacyArr.length()) {
            val code = legacyArr.optString(i).trim().lowercase()
            if (code.isNotEmpty()) {
                out.add(LxPlatformSupport(platform = code, actions = listOf("musicUrl")))
            }
        }
        return out
    }

    private fun readStringArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun encodePlatformDetailsJson(plugin: InstalledPlugin): String {
        val details = plugin.platformDetails.ifEmpty {
            plugin.supportedPlatforms.map { LxPlatformSupport(platform = it, actions = listOf("musicUrl")) }
        }
        val arr = JSONArray()
        for (d in details) {
            arr.put(
                JSONObject().apply {
                    put("platform", d.platform)
                    put("name", d.name)
                    put("actions", JSONArray(d.actions))
                    put("qualities", JSONArray(d.qualities))
                }
            )
        }
        return JSONObject().apply {
            put("platformDetails", arr)
        }.toString()
    }

    private fun Track.toContentValues(): ContentValues = ContentValues().apply {
        put("id", id)
        put("source_type", sourceType.value)
        put("plugin_id", pluginId)
        put("source_track_id", sourceTrackId)
        put("title", title)
        put("artist", artist)
        put("album", album)
        put("album_id", albumId)
        put("duration_ms", durationMs)
        put("file_path", filePath)
        put("folder_path", folderPath)
        put("content_uri", contentUri)
        put("artwork_uri", artworkUri)
        put("bitrate_kbps", bitrateKbps)
        put("mime_type", mimeType)
        put("extra_json", extraJson)
        put("date_added_sec", dateAddedSec)
    }

    private fun Cursor.toTrack(): Track = Track(
        id = getString(getColumnIndexOrThrow("id")),
        sourceType = TrackSourceType.fromValue(getInt(getColumnIndexOrThrow("source_type"))),
        pluginId = getStringOrNull("plugin_id"),
        sourceTrackId = getString(getColumnIndexOrThrow("source_track_id")),
        title = getString(getColumnIndexOrThrow("title")),
        artist = getString(getColumnIndexOrThrow("artist")),
        album = getString(getColumnIndexOrThrow("album")),
        albumId = getLong(getColumnIndexOrThrow("album_id")),
        durationMs = getLong(getColumnIndexOrThrow("duration_ms")),
        filePath = getStringOrNull("file_path"),
        folderPath = getStringOrNull("folder_path"),
        contentUri = getStringOrNull("content_uri"),
        artworkUri = getStringOrNull("artwork_uri"),
        bitrateKbps = getInt(getColumnIndexOrThrow("bitrate_kbps")),
        mimeType = getStringOrNull("mime_type"),
        extraJson = getStringOrNull("extra_json"),
        dateAddedSec = getLong(getColumnIndexOrThrow("date_added_sec"))
    )

    private fun Cursor.getStringOrNull(column: String): String? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getString(index)
    }

    companion object {
        private const val DB_NAME = "cairn_music.db"
        private const val DB_VERSION = 5
        private const val MAX_LYRIC_CACHE_ROWS = 500
    }
}
