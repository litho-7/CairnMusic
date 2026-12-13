package com.litho.cairn.ui.player

import com.litho.cairn.theme.CairnAlertDialogBuilder

import android.content.Context
import android.text.format.Formatter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.data.local.AudioTechnicalInfo
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.ui.common.formatDurationMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Displays detailed metadata and technical audio specs for the active track,
 * including Cairn online pairing marker tags stored inside downloaded local files.
 */
object TrackInfoDialog {

    fun show(
        context: Context,
        scope: CoroutineScope,
        track: Track,
        preferredQuality: String
    ) {
        scope.launch {
            val techInfo = withContext(Dispatchers.IO) {
                val path = track.filePath
                if (track.isLocal && !path.isNullOrBlank()) {
                    CairnTrackMetadataTag.readTechnicalInfo(File(path))
                } else {
                    AudioTechnicalInfo()
                }
            }

            val marker = CairnOnlineMarker.parseExtraJson(track.extraJson) ?: techInfo.marker
            val lines = buildList {
                add("歌名：${track.title}")
                add("歌手：${track.artist}")
                if (track.album.isNotBlank()) add("专辑：${track.album}")
                if (track.durationMs > 0L) add("时长：${formatDurationMs(track.durationMs)}")

                if (track.isOnline) {
                    val platformName = MusicPlatform.displayName(
                        MusicPlatform.normalizeCode(track.platformCode, track.extraJson)
                    )
                    add("来源：在线 · $platformName")
                    add("歌曲 ID：${track.sourceTrackId}")
                    add("当前音质：${qualityDisplayName(preferredQuality)}")
                } else {
                    add("来源：本地曲库")
                    val mime = techInfo.mimeType ?: track.mimeType
                    if (!mime.isNullOrBlank()) add("格式：$mime")
                    val bitrate = techInfo.bitrateKbps.takeIf { it > 0 } ?: track.bitrateKbps
                    if (bitrate > 0) add("码率：${bitrate} kbps")
                    if (techInfo.sampleRateHz > 0) add("采样率：${techInfo.sampleRateHz} Hz")
                    if (techInfo.channelCount > 0) add("声道：${techInfo.channelCount} ch")
                    if (techInfo.fileSizeBytes > 0L) {
                        add("大小：${Formatter.formatShortFileSize(context, techInfo.fileSizeBytes)}")
                    }
                    if (!track.filePath.isNullOrBlank()) add("路径：${track.filePath}")
                    if (marker != null) {
                        val pName = MusicPlatform.displayName(marker.platform)
                        add("在线配对：$pName · ID ${marker.sourceId}（${qualityDisplayName(marker.quality)}）")
                    }
                }
            }

            CairnAlertDialogBuilder(context)
                .setTitle(R.string.title_track_info)
                .setMessage(lines.joinToString("\n"))
                .setPositiveButton(R.string.action_confirm, null)
                .show()
        }
    }

    fun qualityDisplayName(quality: String): String = when (quality) {
        OnlineSourceEngine.QUALITY_LOW -> "流畅音质"
        OnlineSourceEngine.QUALITY_STANDARD -> "标准音质"
        OnlineSourceEngine.QUALITY_HIGH -> "高品音质"
        OnlineSourceEngine.QUALITY_SUPER -> "无损音质"
        else -> quality
    }
}
