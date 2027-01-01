package com.litho.cairn.data.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.LocalOnlineLink
import com.litho.cairn.data.model.AppUsageStats
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.ListeningStatsOverview
import com.litho.cairn.data.model.LxPlatformSupport
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackPlayStats
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.data.settings.PlayStatsBackupEntry
import com.litho.cairn.data.settings.PlaylistBackupItem
import com.litho.cairn.data.settings.PlaylistTrackBackupEntry
import com.litho.cairn.data.settings.UserDataBackup
import com.litho.cairn.data.settings.UserDataImportSummary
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
                date_added_sec INTEGER NOT NULL DEFAULT 0,
                is_missing INTEGER NOT NULL DEFAULT 0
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
        db.execSQL(CREATE_PLAYLIST_TRACK_INDEX)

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

        db.execSQL(
            """
            CREATE TABLE track_play_stats (
                track_id TEXT PRIMARY KEY NOT NULL,
                complete_count INTEGER NOT NULL DEFAULT 0,
                skip_count INTEGER NOT NULL DEFAULT 0,
                last_played_at INTEGER NOT NULL DEFAULT 0,
                play_count INTEGER NOT NULL DEFAULT 0,
                total_listen_ms INTEGER NOT NULL DEFAULT 0,
                first_listen_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_track_play_stats_last_played ON track_play_stats(last_played_at)")

        createAppUsageStatsTable(db)
        createLocalOnlineLinksTable(db)
        createTrackLoudnessCacheTable(db)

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
        try {
            if (oldVersion < 2) {
                addColumnIfMissing(db, "plugins", "user_variables_json", "TEXT NOT NULL DEFAULT ''")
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
                addColumnIfMissing(db, "plugins", "capabilities_json", "TEXT NOT NULL DEFAULT ''")
            }
            if (oldVersion < 4) {
                addColumnIfMissing(db, "plugins", "priority", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "plugins", "source_url", "TEXT")
            }
            if (oldVersion < 5) {
                addColumnIfMissing(db, "lyric_cache", "verbatim", "TEXT")
            }
            if (oldVersion < 6) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS track_play_stats (
                        track_id TEXT PRIMARY KEY NOT NULL,
                        complete_count INTEGER NOT NULL DEFAULT 0,
                        skip_count INTEGER NOT NULL DEFAULT 0,
                        last_played_at INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_track_play_stats_last_played ON track_play_stats(last_played_at)")
            }
            if (oldVersion < 7) {
                createLocalOnlineLinksTable(db)
            }
            if (oldVersion < 8) {
                addColumnIfMissing(db, "track_play_stats", "play_count", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "track_play_stats", "total_listen_ms", "INTEGER NOT NULL DEFAULT 0")
                createAppUsageStatsTable(db)
            }
            if (oldVersion < 9) {
                createTrackLoudnessCacheTable(db)
            }
            if (oldVersion < 11) {
                addColumnIfMissing(db, "track_play_stats", "first_listen_at", "INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion < 12) {
                addColumnIfMissing(db, "tracks", "is_missing", "INTEGER NOT NULL DEFAULT 0")
                db.execSQL(CREATE_PLAYLIST_TRACK_INDEX)
            }
        } catch (e: Exception) {
            CairnLogger.e(
                "CairnDatabaseHelper",
                "Failed to upgrade SQLite schema from v$oldVersion to v$newVersion",
                e
            )
            throw e
        }
    }

    private fun addColumnIfMissing(
        db: SQLiteDatabase,
        table: String,
        column: String,
        columnDefinition: String
    ) {
        if (hasColumn(db, table, column)) return
        try {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $columnDefinition")
        } catch (e: Exception) {
            CairnLogger.e(
                "CairnDatabaseHelper",
                "Failed to add column '$column' ($columnDefinition) to table '$table'",
                e
            )
            throw e
        }
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean {
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            if (nameIdx < 0) return false
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIdx).equals(column, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }

    fun replaceLocalTracks(tracks: List<Track>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            writeTracks(db, tracks, scanned = true)
            val newIds = tracks.mapTo(HashSet(tracks.size * 2 + 1)) { it.id }

            // An exclusion rule or a temporarily unavailable volume can hide a playlist song.
            // Keep its snapshot and original position until the same MediaStore ID returns.
            val staleIds = ArrayList<String>()
            db.rawQuery(
                "SELECT id FROM tracks WHERE source_type = ?",
                arrayOf(TrackSourceType.LOCAL.value.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val existingId = cursor.getString(0)
                    if (existingId !in newIds) {
                        staleIds.add(existingId)
                    }
                }
            }
            val missing = ContentValues(1).apply { put("is_missing", 1) }
            for (chunk in staleIds.chunked(DELETE_CHUNK_SIZE)) {
                val selection = "id IN (${buildPlaceholders(chunk.size)})"
                val ids = chunk.toTypedArray()
                db.delete("tracks", "$selection AND NOT EXISTS " +
                    "(SELECT 1 FROM playlist_tracks WHERE track_id = tracks.id)", ids)
                db.update("tracks", missing, "$selection AND is_missing = 0", ids)
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsertTrack(track: Track) = upsertTracks(listOf(track))

    fun upsertTracks(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            writeTracks(db, tracks)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // Call inside a write transaction. REPLACE deletes the parent row and cascades to all
    // playlist memberships. UPDATE followed by INSERT also works on pre-UPSERT SQLite.
    private fun writeTracks(db: SQLiteDatabase, tracks: List<Track>, scanned: Boolean = false) {
        if (tracks.isEmpty()) return
        val updateSql = UPDATE_TRACK_SQL + (if (scanned) ", is_missing = 0" else "") + " WHERE id = ?1"
        db.compileStatement(updateSql).use { update ->
            db.compileStatement(INSERT_TRACK_SQL).use { insert ->
                for (track in tracks) {
                    bindTrackStatement(update, track)
                    if (update.executeUpdateDelete() == 0) {
                        bindTrackStatement(insert, track)
                        insert.executeInsert()
                    }
                }
            }
        }
    }

    fun getTrackById(trackId: String): Track? {
        return readableDatabase.rawQuery(
            "SELECT * FROM tracks WHERE id = ? AND is_missing = 0 LIMIT 1",
            arrayOf(trackId)
        ).use { cursor ->
            if (cursor.moveToFirst()) TrackColumns(cursor).readTrack(cursor) else null
        }
    }

    fun getLocalTracks(): List<Track> {
        val result = ArrayList<Track>(256)
        readableDatabase.rawQuery(
            "SELECT * FROM tracks WHERE source_type = ? AND is_missing = 0 ORDER BY title COLLATE NOCASE ASC",
            arrayOf(TrackSourceType.LOCAL.value.toString())
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                val cols = TrackColumns(cursor)
                do {
                    result.add(cols.readTrack(cursor))
                } while (cursor.moveToNext())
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
            if (playlistId > 0L && tracks.isNotEmpty()) {
                writeTracks(db, tracks)
                db.compileStatement(INSERT_PLAYLIST_TRACK_SQL).use { linkStmt ->
                    var pos = 0L
                    for (track in tracks) {
                        linkStmt.clearBindings()
                        linkStmt.bindLong(1, playlistId)
                        linkStmt.bindString(2, track.id)
                        linkStmt.bindLong(3, pos++)
                        linkStmt.bindLong(4, now)
                        linkStmt.executeInsert()
                    }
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
            writeTracks(db, listOf(track))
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
            if (cursor.moveToFirst()) {
                val cols = TrackColumns(cursor)
                do {
                    result.add(cols.readTrack(cursor))
                } while (cursor.moveToNext())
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

    // --- Track play statistics for personalized shuffle ---

    fun exportUserDataBackup(): UserDataBackup {
        val db = readableDatabase
        val playStats = ArrayList<PlayStatsBackupEntry>()
        db.rawQuery(
            "SELECT track_id, complete_count, skip_count, last_played_at, play_count, total_listen_ms, first_listen_at FROM track_play_stats",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                playStats.add(
                    PlayStatsBackupEntry(
                        trackId = cursor.getString(0),
                        completeCount = cursor.getInt(1),
                        skipCount = cursor.getInt(2),
                        lastPlayedAt = cursor.getLong(3),
                        playCount = cursor.getInt(4),
                        totalListenMs = cursor.getLong(5),
                        firstListenAt = cursor.getLong(6)
                    )
                )
            }
        }

        val playlists = ArrayList<PlaylistBackupItem>()
        val referencedTrackIds = LinkedHashSet<String>()
        val rawPlaylists = ArrayList<Triple<Long, String, Pair<Long, Boolean>>>()
        db.rawQuery(
            "SELECT id, name, created_at, is_system_favorites FROM playlists ORDER BY is_system_favorites DESC, created_at ASC, id ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rawPlaylists.add(
                    Triple(
                        cursor.getLong(0),
                        cursor.getString(1),
                        cursor.getLong(2) to (cursor.getInt(3) == 1)
                    )
                )
            }
        }

        for ((id, name, meta) in rawPlaylists) {
            val entries = ArrayList<PlaylistTrackBackupEntry>()
            db.rawQuery(
                "SELECT track_id, position, added_at FROM playlist_tracks WHERE playlist_id = ? ORDER BY position ASC, added_at DESC",
                arrayOf(id.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val trackId = cursor.getString(0)
                    referencedTrackIds.add(trackId)
                    entries.add(
                        PlaylistTrackBackupEntry(
                            trackId = trackId,
                            position = cursor.getInt(1),
                            addedAt = cursor.getLong(2)
                        )
                    )
                }
            }
            if (meta.second || entries.isNotEmpty() || name.isNotBlank()) {
                playlists.add(
                    PlaylistBackupItem(
                        name = name,
                        createdAt = meta.first,
                        isSystemFavorites = meta.second,
                        entries = entries
                    )
                )
            }
        }

        val tracks = ArrayList<Track>(referencedTrackIds.size)
        if (referencedTrackIds.isNotEmpty()) {
            for (chunk in referencedTrackIds.chunked(DELETE_CHUNK_SIZE)) {
                val placeholders = buildPlaceholders(chunk.size)
                db.rawQuery(
                    "SELECT * FROM tracks WHERE id IN ($placeholders)",
                    chunk.toTypedArray()
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        val cols = TrackColumns(cursor)
                        do {
                            tracks.add(cols.readTrack(cursor))
                        } while (cursor.moveToNext())
                    }
                }
            }
        }

        val localOnlineLinks = runCatching { getLocalOnlineLinks() }.getOrDefault(emptyList())
        val appUsage = runCatching { getAppUsageStats() }.getOrNull()
            ?.takeIf { it.appOpenCount > 0 || it.totalListenMs > 0L }

        return UserDataBackup(
            formatVersion = UserDataBackup.CURRENT_FORMAT_VERSION,
            playStats = playStats,
            playlists = playlists,
            tracks = tracks,
            localOnlineLinks = localOnlineLinks,
            appUsage = appUsage
        )
    }

    fun importUserDataBackup(backup: UserDataBackup): UserDataImportSummary {
        if (backup.isEmpty) return UserDataImportSummary()
        val db = writableDatabase
        var mergedStats = 0
        var mergedPlaylists = 0
        var mergedLinks = 0
        var mergedOnlineLinks = 0

        db.beginTransaction()
        try {
            // 1. Seed referenced tracks without overwriting newer local metadata.
            for (track in backup.tracks) {
                db.insertWithOnConflict(
                    "tracks",
                    null,
                    track.toContentValues().apply {
                        // A backup carries metadata, not the local file. Existing rows win.
                        if (track.isLocal) put("is_missing", 1)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE
                )
            }

            // 2. Merge listening statistics using max() to avoid losing plays, completions, or skips.
            for (stat in backup.playStats) {
                if (stat.trackId.isBlank()) continue
                db.execSQL(
                    """
                    INSERT INTO track_play_stats (track_id, complete_count, skip_count, last_played_at, play_count, total_listen_ms, first_listen_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(track_id) DO UPDATE SET
                        complete_count = MAX(complete_count, excluded.complete_count),
                        skip_count = MAX(skip_count, excluded.skip_count),
                        last_played_at = MAX(last_played_at, excluded.last_played_at),
                        play_count = MAX(play_count, excluded.play_count),
                        first_listen_at = CASE
                            WHEN first_listen_at <= 0 THEN excluded.first_listen_at
                            WHEN excluded.first_listen_at <= 0 THEN first_listen_at
                            ELSE MIN(first_listen_at, excluded.first_listen_at)
                        END,
                        total_listen_ms = MAX(total_listen_ms, excluded.total_listen_ms)
                    """.trimIndent(),
                    arrayOf<Any>(
                        stat.trackId,
                        stat.completeCount,
                        stat.skipCount,
                        stat.lastPlayedAt,
                        stat.playCount,
                        stat.totalListenMs,
                        stat.firstListenAt
                    )
                )
                mergedStats++
            }

            backup.appUsage?.takeIf { it.appOpenCount > 0 || it.totalListenMs > 0L }?.let { usage ->
                db.execSQL(
                    """
                    INSERT INTO app_usage_stats (id, app_open_count, total_listen_ms, first_open_at, last_open_at)
                    VALUES (1, ?, ?, ?, ?)
                    ON CONFLICT(id) DO UPDATE SET
                        app_open_count = MAX(app_open_count, excluded.app_open_count),
                        total_listen_ms = MAX(total_listen_ms, excluded.total_listen_ms),
                        first_open_at = CASE
                            WHEN first_open_at <= 0 THEN excluded.first_open_at
                            WHEN excluded.first_open_at <= 0 THEN first_open_at
                            ELSE MIN(first_open_at, excluded.first_open_at)
                        END,
                        last_open_at = MAX(last_open_at, excluded.last_open_at)
                    """.trimIndent(),
                    arrayOf<Any>(usage.appOpenCount, usage.totalListenMs, usage.firstOpenAtMs, usage.lastOpenAtMs)
                )
            }

            // 3. Build existing track ID lookup so foreign key constraints are always satisfied.
            val existingTrackIds = HashSet<String>()
            db.rawQuery("SELECT id FROM tracks", null).use { cursor ->
                while (cursor.moveToNext()) {
                    existingTrackIds.add(cursor.getString(0))
                }
            }

            val existingPlaylistIdsByName = HashMap<String, Long>()
            db.rawQuery("SELECT id, name FROM playlists WHERE is_system_favorites = 0", null).use { cursor ->
                while (cursor.moveToNext()) {
                    existingPlaylistIdsByName[cursor.getString(1).trim().lowercase()] = cursor.getLong(0)
                }
            }

            // 4. Restore favorites and custom playlists by merging track links.
            for (playlist in backup.playlists) {
                val targetPlaylistId = if (playlist.isSystemFavorites) {
                    Playlist.FAVORITES_ID
                } else {
                    val key = playlist.name.trim().lowercase()
                    if (key.isEmpty()) continue
                    existingPlaylistIdsByName[key] ?: run {
                        val values = ContentValues().apply {
                            put("name", playlist.name.trim())
                            put("created_at", if (playlist.createdAt > 0L) playlist.createdAt else System.currentTimeMillis())
                            put("is_system_favorites", 0)
                        }
                        val createdId = db.insert("playlists", null, values)
                        existingPlaylistIdsByName[key] = createdId
                        createdId
                    }
                }
                if (playlist.entries.isNotEmpty() || !playlist.isSystemFavorites) {
                    mergedPlaylists++
                }
                var nextPos = db.rawQuery(
                    "SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_tracks WHERE playlist_id = ?",
                    arrayOf(targetPlaylistId.toString())
                ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

                for (entry in playlist.entries.sortedBy { it.position }) {
                    if (entry.trackId !in existingTrackIds) continue
                    val link = ContentValues().apply {
                        put("playlist_id", targetPlaylistId)
                        put("track_id", entry.trackId)
                        put("position", nextPos++)
                        put("added_at", if (entry.addedAt > 0L) entry.addedAt else System.currentTimeMillis())
                    }
                    val inserted = db.insertWithOnConflict("playlist_tracks", null, link, SQLiteDatabase.CONFLICT_IGNORE)
                    if (inserted != -1L) mergedLinks++
                }
            }

            // 5. Restore manual local-to-online track pairings.
            for (link in backup.localOnlineLinks) {
                if (link.localTrackId.isBlank() || link.onlineTrackId.isBlank()) continue
                upsertLocalOnlineLinkLocked(db, link)
                mergedOnlineLinks++
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        return UserDataImportSummary(
            mergedStatsCount = mergedStats,
            mergedPlaylistCount = mergedPlaylists,
            mergedTrackLinkCount = mergedLinks,
            mergedOnlineLinkCount = mergedOnlineLinks
        )
    }

    fun getTrackPlayStats(trackIds: Collection<String>): Map<String, TrackPlayStats> {
        if (trackIds.isEmpty()) return emptyMap()
        val result = HashMap<String, TrackPlayStats>(trackIds.size)
        val idList = trackIds.toList()
        var offset = 0
        while (offset < idList.size) {
            val end = minOf(offset + DELETE_CHUNK_SIZE, idList.size)
            val chunk = idList.subList(offset, end)
            val placeholders = chunk.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT track_id, complete_count, skip_count, last_played_at, play_count, total_listen_ms, first_listen_at FROM track_play_stats WHERE track_id IN ($placeholders)",
                chunk.toTypedArray()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    result[id] = TrackPlayStats(
                        trackId = id,
                        completeCount = cursor.getInt(1),
                        skipCount = cursor.getInt(2),
                        lastPlayedAtMs = cursor.getLong(3),
                        playCount = cursor.getInt(4),
                        totalListenMs = cursor.getLong(5),
                        firstListenAtMs = cursor.getLong(6)
                    )
                }
            }
            offset = end
        }
        return result
    }

    fun getAllTrackPlayStats(): List<TrackPlayStats> {
        val result = ArrayList<TrackPlayStats>()
        readableDatabase.rawQuery(
            "SELECT track_id, complete_count, skip_count, last_played_at, play_count, total_listen_ms, first_listen_at FROM track_play_stats",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    TrackPlayStats(
                        trackId = cursor.getString(0),
                        completeCount = cursor.getInt(1),
                        skipCount = cursor.getInt(2),
                        lastPlayedAtMs = cursor.getLong(3),
                        playCount = cursor.getInt(4),
                        totalListenMs = cursor.getLong(5),
                        firstListenAtMs = cursor.getLong(6)
                    )
                )
            }
        }
        return result
    }

    fun getTracksByIds(trackIds: Collection<String>): Map<String, Track> {
        if (trackIds.isEmpty()) return emptyMap()
        val result = HashMap<String, Track>(trackIds.size)
        for (chunk in trackIds.distinct().chunked(DELETE_CHUNK_SIZE)) {
            val placeholders = buildPlaceholders(chunk.size)
            readableDatabase.rawQuery(
                "SELECT * FROM tracks WHERE is_missing = 0 AND id IN ($placeholders)",
                chunk.toTypedArray()
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val cols = TrackColumns(cursor)
                    do {
                        val track = cols.readTrack(cursor)
                        result[track.id] = track
                    } while (cursor.moveToNext())
                }
            }
        }
        return result
    }

    fun getAllPlaylistTrackIds(): Set<String> {
        val ids = HashSet<String>()
        readableDatabase.rawQuery("SELECT DISTINCT track_id FROM playlist_tracks", null).use { cursor ->
            while (cursor.moveToNext()) {
                ids.add(cursor.getString(0))
            }
        }
        return ids
    }

    fun getCachedOnlineRecommendationTracks(limit: Int = 200): List<Track> {
        val result = ArrayList<Track>()
        readableDatabase.rawQuery(
            """
            SELECT DISTINCT t.*
            FROM tracks t
            LEFT JOIN playlist_tracks pt ON pt.track_id = t.id
            LEFT JOIN track_play_stats s ON s.track_id = t.id
            WHERE t.source_type = ?
              AND (pt.track_id IS NOT NULL OR s.complete_count > 0 OR s.play_count > 0)
            ORDER BY COALESCE(s.complete_count, 0) DESC, COALESCE(s.last_played_at, 0) DESC, t.date_added_sec DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(TrackSourceType.PLUGIN.value.toString(), limit.toString())
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                val cols = TrackColumns(cursor)
                do {
                    result.add(cols.readTrack(cursor))
                } while (cursor.moveToNext())
            }
        }
        return result
    }

    fun recordAppOpen(nowMs: Long = System.currentTimeMillis()) {
        writableDatabase.execSQL(
            """
            INSERT INTO app_usage_stats (id, app_open_count, total_listen_ms, first_open_at, last_open_at)
            VALUES (1, 1, 0, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                app_open_count = app_open_count + 1,
                first_open_at = CASE WHEN first_open_at <= 0 THEN excluded.first_open_at ELSE first_open_at END,
                last_open_at = MAX(last_open_at, excluded.last_open_at)
            """.trimIndent(),
            arrayOf<Any>(nowMs, nowMs)
        )
    }

    fun getAppUsageStats(): AppUsageStats {
        readableDatabase.rawQuery(
            "SELECT app_open_count, total_listen_ms, first_open_at, last_open_at FROM app_usage_stats WHERE id = 1",
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return AppUsageStats(
                    appOpenCount = cursor.getInt(0),
                    totalListenMs = cursor.getLong(1),
                    firstOpenAtMs = cursor.getLong(2),
                    lastOpenAtMs = cursor.getLong(3)
                )
            }
        }
        return AppUsageStats()
    }

    fun getListeningStatsOverview(): ListeningStatsOverview {
        val usage = getAppUsageStats()
        var totalComplete = 0
        var totalPlay = 0
        var sumTrackListenMs = 0L
        var uniquePlayed = 0
        readableDatabase.rawQuery(
            """
            SELECT
                COALESCE(SUM(complete_count), 0),
                COALESCE(SUM(MAX(play_count, complete_count)), 0),
                COALESCE(SUM(total_listen_ms), 0),
                COUNT(CASE WHEN complete_count > 0 OR play_count > 0 OR total_listen_ms > 0 THEN 1 END)
            FROM track_play_stats
            """.trimIndent(),
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                totalComplete = cursor.getInt(0)
                totalPlay = cursor.getInt(1)
                sumTrackListenMs = cursor.getLong(2)
                uniquePlayed = cursor.getInt(3)
            }
        }
        return ListeningStatsOverview(
            appOpenCount = usage.appOpenCount,
            totalCompleteCount = totalComplete,
            totalPlayCount = totalPlay,
            totalListenMs = maxOf(usage.totalListenMs, sumTrackListenMs),
            uniqueTracksPlayed = uniquePlayed,
            firstOpenAtMs = usage.firstOpenAtMs,
            lastOpenAtMs = usage.lastOpenAtMs
        )
    }

    fun recordFirstListen(trackId: String, startedAtMs: Long) {
        if (trackId.isBlank() || startedAtMs <= 0L) return
        writableDatabase.execSQL(
            """
            INSERT INTO track_play_stats (track_id, first_listen_at) VALUES (?, ?)
            ON CONFLICT(track_id) DO UPDATE SET first_listen_at = excluded.first_listen_at
            WHERE first_listen_at = 0 OR excluded.first_listen_at < first_listen_at
            """.trimIndent(),
            arrayOf<Any>(trackId, startedAtMs)
        )
    }

    fun recordTrackPlayed(trackId: String, playedAtMs: Long = System.currentTimeMillis()) {
        if (trackId.isBlank()) return
        writableDatabase.execSQL(
            """
            INSERT INTO track_play_stats (track_id, complete_count, skip_count, last_played_at, play_count, total_listen_ms)
            VALUES (?, 0, 0, ?, 1, 0)
            ON CONFLICT(track_id) DO UPDATE SET
                play_count = play_count + 1,
                last_played_at = MAX(last_played_at, excluded.last_played_at)
            """.trimIndent(),
            arrayOf<Any>(trackId, playedAtMs)
        )
    }

    fun addTrackListenDuration(trackId: String, deltaMs: Long, nowMs: Long = System.currentTimeMillis()) {
        val safeDelta = deltaMs.coerceIn(0L, MAX_LISTEN_DELTA_MS)
        if (safeDelta <= 0L) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (trackId.isNotBlank()) {
                db.execSQL(
                    """
                    INSERT INTO track_play_stats (track_id, complete_count, skip_count, last_played_at, play_count, total_listen_ms)
                    VALUES (?, 0, 0, ?, 0, ?)
                    ON CONFLICT(track_id) DO UPDATE SET
                        total_listen_ms = total_listen_ms + excluded.total_listen_ms,
                        last_played_at = MAX(last_played_at, excluded.last_played_at)
                    """.trimIndent(),
                    arrayOf<Any>(trackId, nowMs, safeDelta)
                )
            }
            db.execSQL(
                """
                INSERT INTO app_usage_stats (id, app_open_count, total_listen_ms, first_open_at, last_open_at)
                VALUES (1, 0, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    total_listen_ms = total_listen_ms + excluded.total_listen_ms,
                    last_open_at = MAX(last_open_at, excluded.last_open_at)
                """.trimIndent(),
                arrayOf<Any>(safeDelta, nowMs, nowMs)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun incrementTrackComplete(trackId: String, playedAtMs: Long = System.currentTimeMillis()) {
        if (trackId.isBlank()) return
        writableDatabase.execSQL(
            """
            INSERT INTO track_play_stats (track_id, complete_count, skip_count, last_played_at, play_count, total_listen_ms)
            VALUES (?, 1, 0, ?, 1, 0)
            ON CONFLICT(track_id) DO UPDATE SET
                complete_count = complete_count + 1,
                play_count = MAX(play_count, complete_count + 1),
                last_played_at = MAX(last_played_at, excluded.last_played_at)
            """.trimIndent(),
            arrayOf<Any>(trackId, playedAtMs)
        )
    }

    fun incrementTrackSkip(trackId: String, playedAtMs: Long = System.currentTimeMillis()) {
        if (trackId.isBlank()) return
        writableDatabase.execSQL(
            """
            INSERT INTO track_play_stats (track_id, complete_count, skip_count, last_played_at, play_count, total_listen_ms)
            VALUES (?, 0, 1, ?, 0, 0)
            ON CONFLICT(track_id) DO UPDATE SET
                skip_count = skip_count + 1,
                last_played_at = MAX(last_played_at, excluded.last_played_at)
            """.trimIndent(),
            arrayOf<Any>(trackId, playedAtMs)
        )
    }

    fun resetListeningStats() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("track_play_stats", null, null)
            db.delete("app_usage_stats", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun createAppUsageStatsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_usage_stats (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                app_open_count INTEGER NOT NULL DEFAULT 0,
                total_listen_ms INTEGER NOT NULL DEFAULT 0,
                first_open_at INTEGER NOT NULL DEFAULT 0,
                last_open_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    private fun createTrackLoudnessCacheTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS track_loudness_cache (
                track_id TEXT PRIMARY KEY NOT NULL,
                integrated_lufs REAL NOT NULL,
                observed_peak REAL NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    fun getCachedTrackLoudness(trackId: String): Pair<Float, Float>? {
        if (trackId.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT integrated_lufs, observed_peak FROM track_loudness_cache WHERE track_id = ?",
            arrayOf(trackId)
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return cursor.getFloat(0) to cursor.getFloat(1)
            }
        }
        return null
    }

    fun upsertTrackLoudness(trackId: String, integratedLufs: Float, observedPeak: Float, nowMs: Long = System.currentTimeMillis()) {
        if (trackId.isBlank()) return
        val cv = ContentValues().apply {
            put("track_id", trackId)
            put("integrated_lufs", integratedLufs)
            put("observed_peak", observedPeak)
            put("updated_at", nowMs)
        }
        writableDatabase.insertWithOnConflict("track_loudness_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // --- Plugin metadata CRUD (used only by `full` flavor) ---

    fun getPlugins(): List<InstalledPlugin> {
        val result = ArrayList<InstalledPlugin>()
        readableDatabase.rawQuery(
            "SELECT * FROM plugins ORDER BY priority ASC, updated_at DESC",
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                val idCol = cursor.getColumnIndexOrThrow("id")
                val nameCol = cursor.getColumnIndexOrThrow("name")
                val versionCol = cursor.getColumnIndexOrThrow("version")
                val authorCol = cursor.getColumnIndexOrThrow("author")
                val descCol = cursor.getColumnIndexOrThrow("description")
                val enabledCol = cursor.getColumnIndexOrThrow("enabled")
                val scriptPathCol = cursor.getColumnIndexOrThrow("script_path")
                val updatedAtCol = cursor.getColumnIndexOrThrow("updated_at")
                val priorityColIndex = cursor.getColumnIndex("priority")
                val sourceUrlColIndex = cursor.getColumnIndex("source_url")
                val capsColIndex = cursor.getColumnIndex("capabilities_json")
                do {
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
                            id = cursor.getString(idCol),
                            name = cursor.getString(nameCol),
                            version = cursor.getString(versionCol),
                            author = cursor.getString(authorCol),
                            description = cursor.getString(descCol),
                            enabled = cursor.getInt(enabledCol) == 1,
                            scriptPath = cursor.getString(scriptPathCol),
                            updatedAt = cursor.getLong(updatedAtCol),
                            priority = priority,
                            sourceUrl = sourceUrl,
                            supportedPlatforms = details.map { it.platform }.distinct(),
                            platformDetails = details
                        )
                    )
                } while (cursor.moveToNext())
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
            val stmt = db.compileStatement("UPDATE plugins SET priority = ? WHERE id = ?")
            try {
                orderedIds.forEachIndexed { index, id ->
                    stmt.clearBindings()
                    stmt.bindLong(1, index.toLong())
                    stmt.bindString(2, id)
                    stmt.executeUpdateDelete()
                }
            } finally {
                stmt.close()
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

    private fun createLocalOnlineLinksTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS local_online_links (
                local_track_id TEXT PRIMARY KEY NOT NULL,
                file_path TEXT,
                online_track_id TEXT NOT NULL,
                platform TEXT NOT NULL,
                source_track_id TEXT NOT NULL,
                quality TEXT NOT NULL DEFAULT 'standard',
                title TEXT NOT NULL DEFAULT '',
                artist TEXT NOT NULL DEFAULT '',
                album TEXT NOT NULL DEFAULT '',
                artwork_uri TEXT,
                linked_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_local_online_links_online_id ON local_online_links(online_track_id)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_local_online_links_platform_source ON local_online_links(platform, source_track_id)"
        )
    }

    fun getLocalOnlineLinks(): List<LocalOnlineLink> {
        val result = ArrayList<LocalOnlineLink>()
        readableDatabase.rawQuery(
            """
            SELECT l.local_track_id, l.file_path, l.online_track_id, l.platform, l.source_track_id,
                   l.quality, l.title, l.artist, l.album, l.artwork_uri, l.linked_at, t.extra_json
            FROM local_online_links l
            LEFT JOIN tracks t ON t.id = l.online_track_id
            ORDER BY l.linked_at DESC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    LocalOnlineLink(
                        localTrackId = cursor.getString(0),
                        filePath = if (cursor.isNull(1)) null else cursor.getString(1),
                        onlineTrackId = cursor.getString(2),
                        platform = cursor.getString(3),
                        sourceTrackId = cursor.getString(4),
                        quality = cursor.getString(5),
                        title = cursor.getString(6),
                        artist = cursor.getString(7),
                        album = cursor.getString(8),
                        artworkUri = if (cursor.isNull(9)) null else cursor.getString(9),
                        linkedAt = cursor.getLong(10),
                        isOriginal = CairnOnlineMarker.parseOriginalFlagFromExtraJson(cursor.getString(11))
                    )
                )
            }
        }
        return result
    }

    fun upsertLocalOnlineLink(link: LocalOnlineLink) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            upsertLocalOnlineLinkLocked(db, link)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun upsertLocalOnlineLinkLocked(db: SQLiteDatabase, link: LocalOnlineLink) {
        if (link.onlineTrackId.isNotBlank()) {
            db.delete(
                "local_online_links",
                "online_track_id = ? AND local_track_id != ?",
                arrayOf(link.onlineTrackId, link.localTrackId)
            )
        }
        if (link.platform.isNotBlank() && link.sourceTrackId.isNotBlank()) {
            db.delete(
                "local_online_links",
                "platform = ? AND source_track_id = ? AND local_track_id != ?",
                arrayOf(link.platform, link.sourceTrackId, link.localTrackId)
            )
        }
        val cv = ContentValues().apply {
            put("local_track_id", link.localTrackId)
            put("file_path", link.filePath)
            put("online_track_id", link.onlineTrackId)
            put("platform", link.platform)
            put("source_track_id", link.sourceTrackId)
            put("quality", link.quality)
            put("title", link.title)
            put("artist", link.artist)
            put("album", link.album)
            put("artwork_uri", link.artworkUri)
            put("linked_at", link.linkedAt)
        }
        db.insertWithOnConflict("local_online_links", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteLocalOnlineLink(localTrackId: String) {
        writableDatabase.delete("local_online_links", "local_track_id = ?", arrayOf(localTrackId))
    }

    fun migrateLocalOnlineLinkId(oldLocalTrackId: String, newLocalTrackId: String) {
        if (oldLocalTrackId == newLocalTrackId) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("local_online_links", "local_track_id = ?", arrayOf(newLocalTrackId))
            val cv = ContentValues().apply { put("local_track_id", newLocalTrackId) }
            db.update("local_online_links", cv, "local_track_id = ?", arrayOf(oldLocalTrackId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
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

    private fun bindTrackStatement(stmt: SQLiteStatement, track: Track) {
        stmt.clearBindings()
        stmt.bindString(1, track.id)
        stmt.bindLong(2, track.sourceType.value.toLong())
        bindNullableString(stmt, 3, track.pluginId)
        stmt.bindString(4, track.sourceTrackId)
        stmt.bindString(5, track.title)
        stmt.bindString(6, track.artist)
        stmt.bindString(7, track.album)
        stmt.bindLong(8, track.albumId)
        stmt.bindLong(9, track.durationMs)
        bindNullableString(stmt, 10, track.filePath)
        bindNullableString(stmt, 11, track.folderPath)
        bindNullableString(stmt, 12, track.contentUri)
        bindNullableString(stmt, 13, track.artworkUri)
        stmt.bindLong(14, track.bitrateKbps.toLong())
        bindNullableString(stmt, 15, track.mimeType)
        bindNullableString(stmt, 16, track.extraJson)
        stmt.bindLong(17, track.dateAddedSec)
    }

    private fun bindNullableString(stmt: SQLiteStatement, index: Int, value: String?) {
        if (value == null) stmt.bindNull(index) else stmt.bindString(index, value)
    }

    private fun buildPlaceholders(count: Int): String = buildString(count * 2) {
        for (i in 0 until count) {
            if (i > 0) append(',')
            append('?')
        }
    }

    private class TrackColumns(cursor: Cursor) {
        private val idCol = cursor.getColumnIndexOrThrow("id")
        private val sourceTypeCol = cursor.getColumnIndexOrThrow("source_type")
        private val pluginIdCol = cursor.getColumnIndexOrThrow("plugin_id")
        private val sourceTrackIdCol = cursor.getColumnIndexOrThrow("source_track_id")
        private val titleCol = cursor.getColumnIndexOrThrow("title")
        private val artistCol = cursor.getColumnIndexOrThrow("artist")
        private val albumCol = cursor.getColumnIndexOrThrow("album")
        private val albumIdCol = cursor.getColumnIndexOrThrow("album_id")
        private val durationMsCol = cursor.getColumnIndexOrThrow("duration_ms")
        private val filePathCol = cursor.getColumnIndexOrThrow("file_path")
        private val folderPathCol = cursor.getColumnIndexOrThrow("folder_path")
        private val contentUriCol = cursor.getColumnIndexOrThrow("content_uri")
        private val artworkUriCol = cursor.getColumnIndexOrThrow("artwork_uri")
        private val bitrateKbpsCol = cursor.getColumnIndexOrThrow("bitrate_kbps")
        private val mimeTypeCol = cursor.getColumnIndexOrThrow("mime_type")
        private val extraJsonCol = cursor.getColumnIndexOrThrow("extra_json")
        private val dateAddedSecCol = cursor.getColumnIndexOrThrow("date_added_sec")
        private val missingCol = cursor.getColumnIndexOrThrow("is_missing")

        fun readTrack(cursor: Cursor): Track = Track(
            id = cursor.getString(idCol),
            sourceType = TrackSourceType.fromValue(cursor.getInt(sourceTypeCol)),
            pluginId = if (cursor.isNull(pluginIdCol)) null else cursor.getString(pluginIdCol),
            sourceTrackId = cursor.getString(sourceTrackIdCol),
            title = cursor.getString(titleCol),
            artist = cursor.getString(artistCol),
            album = cursor.getString(albumCol),
            albumId = cursor.getLong(albumIdCol),
            durationMs = cursor.getLong(durationMsCol),
            filePath = if (cursor.isNull(filePathCol)) null else cursor.getString(filePathCol),
            folderPath = if (cursor.isNull(folderPathCol)) null else cursor.getString(folderPathCol),
            contentUri = if (cursor.isNull(contentUriCol)) null else cursor.getString(contentUriCol),
            artworkUri = if (cursor.isNull(artworkUriCol)) null else cursor.getString(artworkUriCol),
            bitrateKbps = cursor.getInt(bitrateKbpsCol),
            mimeType = if (cursor.isNull(mimeTypeCol)) null else cursor.getString(mimeTypeCol),
            extraJson = if (cursor.isNull(extraJsonCol)) null else cursor.getString(extraJsonCol),
            dateAddedSec = cursor.getLong(dateAddedSecCol),
            isUnavailable = cursor.getInt(missingCol) != 0
        )
    }

    companion object {
        private const val DB_NAME = "cairn_music.db"
        private const val DB_VERSION = 12
        private const val MAX_LYRIC_CACHE_ROWS = 500
        private const val MAX_LISTEN_DELTA_MS = 30L * 60L * 1000L
        private const val DELETE_CHUNK_SIZE = 500
        private const val CREATE_PLAYLIST_TRACK_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_playlist_tracks_track ON playlist_tracks(track_id)"
        // Numbered parameters share the same binding order as INSERT_TRACK_SQL (id = ?1).
        private const val UPDATE_TRACK_SQL =
            "UPDATE tracks SET source_type = ?2, plugin_id = ?3, source_track_id = ?4, title = ?5, " +
                "artist = ?6, album = ?7, album_id = ?8, duration_ms = ?9, file_path = ?10, " +
                "folder_path = ?11, content_uri = ?12, artwork_uri = ?13, bitrate_kbps = ?14, " +
                "mime_type = ?15, extra_json = ?16, date_added_sec = ?17"
        private const val INSERT_TRACK_SQL =
            "INSERT INTO tracks (id, source_type, plugin_id, source_track_id, title, artist, album, album_id, duration_ms, file_path, folder_path, content_uri, artwork_uri, bitrate_kbps, mime_type, extra_json, date_added_sec) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        private const val INSERT_PLAYLIST_TRACK_SQL =
            "INSERT OR IGNORE INTO playlist_tracks (playlist_id, track_id, position, added_at) VALUES (?, ?, ?, ?)"
    }
}
