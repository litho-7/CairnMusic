package com.litho.cairn.data.local

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.diagnostics.CairnLogger
import java.io.File

/**
 * Fast, low-allocation MediaStore audio scanner.
 * Filters out short system/notification audio and extracts folder hierarchy and album artwork URIs.
 */
class LocalMediaScanner(private val context: Context) {

    fun scan(minDurationMs: Long = DEFAULT_MIN_DURATION_MS): List<Track> {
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

        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} >= ?"
        val selectionArgs = arrayOf(minDurationMs.toString())
        val sortOrder = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"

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
                val rawArtist = cursor.getString(artistCol)
                val artist = if (rawArtist.isNullOrBlank() || rawArtist == "<unknown>") "未知艺术家" else rawArtist
                val rawAlbum = cursor.getString(albumCol)
                val album = if (rawAlbum.isNullOrBlank() || rawAlbum == "<unknown>") "未知专辑" else rawAlbum
                val albumId = cursor.getLong(albumIdCol)
                val durationMs = cursor.getLong(durationCol)
                val mimeType = cursor.getString(mimeCol)
                val dateAddedSec = cursor.getLong(dateAddedCol)
                val filePath = if (dataCol >= 0) cursor.getString(dataCol) else null
                val relPath = if (relPathCol >= 0) cursor.getString(relPathCol) else null
                val folderPath = resolveFolderPath(filePath, relPath)
                val bitrateKbps = if (bitrateCol >= 0 && !cursor.isNull(bitrateCol)) {
                    (cursor.getInt(bitrateCol) / 1000).coerceAtLeast(0)
                } else 0

                val contentUri = ContentUris.withAppendedId(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    mediaId
                ).toString()

                val artworkUri = if (albumId > 0L) {
                    ContentUris.withAppendedId(ALBUM_ART_URI, albumId).toString()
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
        private val ALBUM_ART_URI: Uri = Uri.parse("content://media/external/audio/albumart")
    }
}
