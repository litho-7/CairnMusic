package com.litho.cairn.player

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType

/**
 * Lossless bidirectional mapping between Cairn's unified [Track] and Media3 [MediaItem].
 */
object CairnMediaItemMapper {
    private const val EXTRA_SOURCE_TYPE = "cairn.source_type"
    private const val EXTRA_PLUGIN_ID = "cairn.plugin_id"
    private const val EXTRA_SOURCE_TRACK_ID = "cairn.source_track_id"
    private const val EXTRA_ALBUM_ID = "cairn.album_id"
    private const val EXTRA_DURATION_MS = "cairn.duration_ms"
    private const val EXTRA_FILE_PATH = "cairn.file_path"
    private const val EXTRA_FOLDER_PATH = "cairn.folder_path"
    private const val EXTRA_CONTENT_URI = "cairn.content_uri"
    private const val EXTRA_ARTWORK_URI = "cairn.artwork_uri"
    private const val EXTRA_BITRATE = "cairn.bitrate"
    private const val EXTRA_MIME = "cairn.mime"
    private const val EXTRA_JSON = "cairn.extra_json"
    const val EXTRA_STREAM_QUALITY = "cairn.stream_quality"

    @OptIn(UnstableApi::class)
    fun toMediaItem(track: Track, streamQuality: String? = null): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_SOURCE_TYPE, track.sourceType.value)
            putString(EXTRA_PLUGIN_ID, track.pluginId)
            putString(EXTRA_SOURCE_TRACK_ID, track.sourceTrackId)
            putLong(EXTRA_ALBUM_ID, track.albumId)
            putLong(EXTRA_DURATION_MS, track.durationMs)
            putString(EXTRA_FILE_PATH, track.filePath)
            putString(EXTRA_FOLDER_PATH, track.folderPath)
            putString(EXTRA_CONTENT_URI, track.contentUri)
            putString(EXTRA_ARTWORK_URI, track.artworkUri)
            putInt(EXTRA_BITRATE, track.bitrateKbps)
            putString(EXTRA_MIME, track.mimeType)
            putString(EXTRA_JSON, track.extraJson)
            if (!streamQuality.isNullOrBlank()) {
                putString(EXTRA_STREAM_QUALITY, streamQuality)
            }
        }

        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setArtworkUri(track.artworkUri?.takeIf { it.isNotBlank() }?.toUri())
            .setExtras(extras)
            .build()

        val playbackUri = track.toPlaybackUri().takeIf { it.isNotBlank() }?.toUri()
        val builder = MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(playbackUri)
            .setRequestMetadata(
                MediaItem.RequestMetadata.Builder()
                    .setMediaUri(playbackUri)
                    .build()
            )
            .setMediaMetadata(metadata)
        if (track.isOnline && !streamQuality.isNullOrBlank()) {
            builder.setCustomCacheKey("${track.id}@$streamQuality")
        }
        return builder.build()
    }

    fun fromMediaItem(mediaItem: MediaItem): Track {
        val meta = mediaItem.mediaMetadata
        val extras = meta.extras
        val sourceType = TrackSourceType.fromValue(extras?.getInt(EXTRA_SOURCE_TYPE, 0) ?: 0)
        return Track(
            id = mediaItem.mediaId,
            sourceType = sourceType,
            pluginId = extras?.getString(EXTRA_PLUGIN_ID),
            sourceTrackId = extras?.getString(EXTRA_SOURCE_TRACK_ID).orEmpty(),
            title = meta.title?.toString().orEmpty().ifBlank { "未知歌曲" },
            artist = meta.artist?.toString().orEmpty().ifBlank { "未知艺术家" },
            album = meta.albumTitle?.toString().orEmpty().ifBlank { "未知专辑" },
            albumId = extras?.getLong(EXTRA_ALBUM_ID, 0L) ?: 0L,
            durationMs = extras?.getLong(EXTRA_DURATION_MS, 0L) ?: 0L,
            filePath = extras?.getString(EXTRA_FILE_PATH),
            folderPath = extras?.getString(EXTRA_FOLDER_PATH),
            contentUri = extras?.getString(EXTRA_CONTENT_URI),
            artworkUri = extras?.getString(EXTRA_ARTWORK_URI) ?: meta.artworkUri?.toString(),
            bitrateKbps = extras?.getInt(EXTRA_BITRATE, 0) ?: 0,
            mimeType = extras?.getString(EXTRA_MIME),
            extraJson = extras?.getString(EXTRA_JSON)
        )
    }
}
