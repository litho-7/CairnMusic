package com.litho.cairn.data.local

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.diagnostics.CairnLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale

data class ScanConfig(
    val minDurationSec: Int = ScanPreferences.DEFAULT_MIN_DURATION_SEC,
    val excludedFolders: Set<String> = emptySet(),
    val excludedKeywords: Set<String> = emptySet()
) {
    val minDurationMs: Long get() = minDurationSec.coerceAtLeast(0) * 1000L
    val excludedRuleCount: Int get() = excludedFolders.size + excludedKeywords.size
}

/**
 * SharedPreferences-backed configuration for local library scanning filters.
 */
class ScanPreferences(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<ScanConfig> = _config.asStateFlow()

    private fun loadConfig(): ScanConfig {
        val minSec = prefs.getInt(KEY_MIN_DURATION_SEC, DEFAULT_MIN_DURATION_SEC)
            .coerceIn(0, MAX_MIN_DURATION_SEC)
        val folders = prefs.getStringSet(KEY_EXCLUDED_FOLDERS, emptySet())
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val keywords = prefs.getStringSet(KEY_EXCLUDED_KEYWORDS, emptySet())
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        return ScanConfig(
            minDurationSec = minSec,
            excludedFolders = folders,
            excludedKeywords = keywords
        )
    }

    fun setMinDurationSec(seconds: Int) {
        val clamped = seconds.coerceIn(0, MAX_MIN_DURATION_SEC)
        if (_config.value.minDurationSec == clamped) return
        prefs.edit().putInt(KEY_MIN_DURATION_SEC, clamped).apply()
        _config.value = _config.value.copy(minDurationSec = clamped)
    }

    fun setExcludedFolders(folders: Set<String>) {
        val cleaned = folders.map { normalizeFolderPath(it) }.filter { it.isNotEmpty() }.toSet()
        if (_config.value.excludedFolders == cleaned) return
        prefs.edit().putStringSet(KEY_EXCLUDED_FOLDERS, cleaned).apply()
        _config.value = _config.value.copy(excludedFolders = cleaned)
    }

    fun addExcludedFolder(folder: String): Boolean {
        val normalized = normalizeFolderPath(folder)
        if (normalized.isEmpty()) return false
        val current = _config.value.excludedFolders
        if (current.any { it.equals(normalized, ignoreCase = true) }) return false
        setExcludedFolders(current + normalized)
        return true
    }

    fun removeExcludedFolder(folder: String) {
        val target = normalizeFolderPath(folder)
        setExcludedFolders(_config.value.excludedFolders.filterNot { it.equals(target, ignoreCase = true) }.toSet())
    }

    fun setExcludedKeywords(keywords: Set<String>) {
        val cleaned = keywords.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (_config.value.excludedKeywords == cleaned) return
        prefs.edit().putStringSet(KEY_EXCLUDED_KEYWORDS, cleaned).apply()
        _config.value = _config.value.copy(excludedKeywords = cleaned)
    }

    fun addExcludedKeyword(keyword: String): Boolean {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return false
        val current = _config.value.excludedKeywords
        if (current.any { it.equals(trimmed, ignoreCase = true) }) return false
        setExcludedKeywords(current + trimmed)
        return true
    }

    fun removeExcludedKeyword(keyword: String) {
        val target = keyword.trim()
        setExcludedKeywords(_config.value.excludedKeywords.filterNot { it.equals(target, ignoreCase = true) }.toSet())
    }

    companion object {
        private const val PREFS_NAME = "cairn_scan_prefs"
        private const val KEY_MIN_DURATION_SEC = "min_duration_sec"
        private const val KEY_EXCLUDED_FOLDERS = "excluded_folders"
        private const val KEY_EXCLUDED_KEYWORDS = "excluded_keywords"
        const val DEFAULT_MIN_DURATION_SEC = 10
        const val MAX_MIN_DURATION_SEC = 3600

        val RECORDING_KEYWORD_PRESETS = listOf(
            "录音",
            "CallRecord",
            "Recordings",
            "Voice",
            "SoundRecorder"
        )

        fun normalizeFolderPath(path: String): String {
            return path.trim().replace('\\', '/').trimEnd('/')
        }
    }
}

/**
 * Fast, low-allocation MediaStore audio scanner.
 * Filters out short system/notification audio and user-excluded folders or keywords.
 */
class LocalMediaScanner(private val context: Context) {

    fun scan(config: ScanConfig): List<Track> = scan(
        minDurationMs = config.minDurationMs,
        excludedFolders = config.excludedFolders,
        excludedKeywords = config.excludedKeywords
    )

    fun scan(
        minDurationMs: Long = DEFAULT_MIN_DURATION_MS,
        excludedFolders: Set<String> = emptySet(),
        excludedKeywords: Set<String> = emptySet()
    ): List<Track> {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.TITLE)
            add(MediaStore.Audio.Media.ARTIST)
            add(MediaStore.Audio.Media.ALBUM)
            add(MediaStore.Audio.Media.ALBUM_ID)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.MIME_TYPE)
            add(MediaStore.Audio.Media.DATE_ADDED)
            @Suppress("DEPRECATION")
            add(MediaStore.Audio.Media.DATA)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.Audio.Media.BITRATE)
            }
        }.toTypedArray()

        val selection = if (minDurationMs > 0L) {
            "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} >= ?"
        } else {
            "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        }
        val selectionArgs = if (minDurationMs > 0L) arrayOf(minDurationMs.toString()) else null
        val sortOrder = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"

        val normalizedExcludedFolders = excludedFolders
            .map { ScanPreferences.normalizeFolderPath(it).lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        val normalizedExcludedKeywords = excludedKeywords
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }

        val tracks = ArrayList<Track>(256)
        try {
            context.contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val dateAddedCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                @Suppress("DEPRECATION")
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                } else -1
                val bitrateCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.BITRATE)
                } else -1

                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLong(idCol)
                    val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() } ?: "未知歌曲"
                    val filePath = if (dataCol >= 0) cursor.getString(dataCol) else null
                    val relPath = if (relPathCol >= 0) cursor.getString(relPathCol) else null
                    val folderPath = resolveFolderPath(filePath, relPath)

                    if (shouldExcludeAudio(
                            filePath = filePath,
                            folderPath = folderPath,
                            title = title,
                            excludedFoldersLower = normalizedExcludedFolders,
                            excludedKeywordsLower = normalizedExcludedKeywords
                        )
                    ) {
                        continue
                    }

                    val rawArtist = cursor.getString(artistCol)
                    val artist = if (rawArtist.isNullOrBlank() || rawArtist == "<unknown>") "未知艺术家" else rawArtist
                    val rawAlbum = cursor.getString(albumCol)
                    val album = if (rawAlbum.isNullOrBlank() || rawAlbum == "<unknown>") "未知专辑" else rawAlbum
                    val albumId = cursor.getLong(albumIdCol)
                    val durationMs = cursor.getLong(durationCol)
                    val mimeType = cursor.getString(mimeCol)
                    val dateAddedSec = cursor.getLong(dateAddedCol)
                    val bitrateKbps = if (bitrateCol >= 0 && !cursor.isNull(bitrateCol)) {
                        (cursor.getInt(bitrateCol) / 1000).coerceAtLeast(0)
                    } else 0

                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        mediaId
                    ).toString()

                    val artworkUri = if (albumId > 0L) {
                        ContentUris.withAppendedId(Uri.parse(ALBUM_ART_URI_STR), albumId).toString()
                    } else {
                        null
                    }

                    // Fast header-only check for Cairn downloaded tracks so local songs stay paired with online IDs
                    val pairingExtra = if (!filePath.isNullOrBlank() &&
                        (filePath.contains("/Cairn/", ignoreCase = true) ||
                            filePath.contains("\\Cairn\\", ignoreCase = true))
                    ) {
                        CairnTrackMetadataTag.readCairnMarker(File(filePath))?.toExtraJsonWrapper()
                    } else {
                        null
                    }

                    tracks.add(
                        Track(
                            id = Track.localId(mediaId),
                            sourceType = TrackSourceType.LOCAL,
                            pluginId = null,
                            sourceTrackId = mediaId.toString(),
                            title = title,
                            artist = artist,
                            album = album,
                            albumId = albumId,
                            durationMs = durationMs,
                            filePath = filePath,
                            folderPath = folderPath,
                            contentUri = contentUri,
                            artworkUri = artworkUri,
                            bitrateKbps = bitrateKbps,
                            mimeType = mimeType,
                            extraJson = pairingExtra,
                            dateAddedSec = dateAddedSec
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            CairnLogger.e("LocalMediaScanner", "MediaStore query failed", t)
            throw t
        }
        return tracks
    }

    /**
     * Queries MediaStore for all distinct folders containing audio files (ignoring user exclusions),
     * ordered alphabetically, so users can easily pick folders such as recordings to exclude.
     */
    fun discoverAllFolders(): List<String> {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val projection = buildList {
            @Suppress("DEPRECATION")
            add(MediaStore.Audio.Media.DATA)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            }
        }.toTypedArray()

        val folders = LinkedHashSet<String>()
        runCatching {
            context.contentResolver.query(
                collection,
                projection,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0",
                null,
                null
            )?.use { cursor ->
                @Suppress("DEPRECATION")
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                } else -1
                while (cursor.moveToNext()) {
                    val filePath = if (dataCol >= 0) cursor.getString(dataCol) else null
                    val relPath = if (relPathCol >= 0) cursor.getString(relPathCol) else null
                    val folder = ScanPreferences.normalizeFolderPath(resolveFolderPath(filePath, relPath))
                    if (folder.isNotEmpty() && folder != "内部存储") {
                        folders.add(folder)
                    }
                }
            }
        }.onFailure {
            CairnLogger.w("LocalMediaScanner", "Failed to discover audio folders", it)
        }
        return folders.sortedWith { a, b -> a.compareTo(b, ignoreCase = true) }
    }

    private fun resolveFolderPath(filePath: String?, relativePath: String?): String {
        if (!filePath.isNullOrBlank()) {
            val parent = File(filePath).parent
            if (!parent.isNullOrBlank()) return parent
        }
        if (!relativePath.isNullOrBlank()) {
            return relativePath.trimEnd('/')
        }
        return "内部存储"
    }

    companion object {
        private const val DEFAULT_MIN_DURATION_MS = 10_000L
        private const val ALBUM_ART_URI_STR = "content://media/external/audio/albumart"

        internal fun shouldExcludeAudio(
            filePath: String?,
            folderPath: String,
            title: String,
            excludedFoldersLower: List<String>,
            excludedKeywordsLower: List<String>
        ): Boolean {
            if (excludedFoldersLower.isEmpty() && excludedKeywordsLower.isEmpty()) return false

            val normFolder = ScanPreferences.normalizeFolderPath(folderPath).lowercase(Locale.ROOT)
            val normPath = filePath?.let { ScanPreferences.normalizeFolderPath(it).lowercase(Locale.ROOT) }.orEmpty()

            if (excludedFoldersLower.isNotEmpty()) {
                for (excluded in excludedFoldersLower) {
                    if (excluded.isEmpty()) continue
                    if (normFolder == excluded || normFolder.startsWith("$excluded/")) return true
                    if (normPath.startsWith("$excluded/")) return true
                    // Also allow matching by single relative folder name when no slash is provided
                    if (!excluded.contains('/')) {
                        val segments = normFolder.split('/')
                        if (segments.any { it == excluded }) return true
                    }
                }
            }

            if (excludedKeywordsLower.isNotEmpty()) {
                val lowerTitle = title.lowercase(Locale.ROOT)
                val fileName = normPath.substringAfterLast('/')
                for (keyword in excludedKeywordsLower) {
                    if (keyword.isEmpty()) continue
                    if (lowerTitle.contains(keyword) ||
                        fileName.contains(keyword) ||
                        normFolder.contains(keyword)
                    ) {
                        return true
                    }
                }
            }
            return false
        }
    }
}
