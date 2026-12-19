package com.litho.cairn.ui.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.SleepTimerDialog
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.settings.PersonalizeSettingsActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Handles player overflow menus, quality switching, track download/upgrade dialogs,
 * and local sidecar lyric permission dialogs for [PlayerActivity].
 */
internal class PlayerMenusController(
    private val context: Context,
    private val binding: ActivityPlayerBinding,
    private val locator: CairnServiceLocator,
    private val scope: CoroutineScope,
    private val audioBadgeController: PlayerAudioBadgeController,
    private val onUpdateQualityIndicator: (Track?) -> Unit,
    private val onUpdateTimerOrDownloadButton: (Track?, Int) -> Unit,
    private val onLaunchImportLyric: (trackId: String) -> Unit,
    private val onLaunchAuthorizeLyricFolder: (initialUri: Uri?) -> Unit
) {

    private var isDownloadingTrack = false

    fun handleDownloadTrack(track: Track) {
        if (isDownloadingTrack) {
            CairnFeedback.show(context, "正在下载中，请稍候…")
            return
        }
        val matchedLocal = locator.repository.findMatchedLocalTrack(track)
        if (matchedLocal != null) {
            showUpgradeDownloadQualityDialog(track, matchedLocal)
            return
        }
        startTrackDownload(track, locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality())
    }

    private fun showUpgradeDownloadQualityDialog(onlineTrack: Track, matchedLocal: Track) {
        val currentMarker = CairnOnlineMarker.parseExtraJson(matchedLocal.extraJson)
        val currentQuality = currentMarker?.quality.orEmpty()
        val allQualities = listOf(
            OnlineSourceEngine.QUALITY_LOW,
            OnlineSourceEngine.QUALITY_STANDARD,
            OnlineSourceEngine.QUALITY_HIGH,
            OnlineSourceEngine.QUALITY_SUPER
        )
        val currentIndex = allQualities.indexOf(currentQuality)
        val candidateQualities = if (currentIndex >= 0 && currentIndex < allQualities.lastIndex) {
            allQualities.subList(currentIndex + 1, allQualities.size)
        } else {
            allQualities
        }
        val labels = candidateQualities.map { q ->
            val label = TrackInfoDialog.qualityDisplayName(q)
            if (q == currentQuality) "$label（当前）" else label
        }.toTypedArray()

        val title = if (currentIndex >= 0 && currentIndex < allQualities.lastIndex) {
            "提升下载音质（当前：${TrackInfoDialog.qualityDisplayName(currentQuality)}）"
        } else {
            "已下载，选择音质重新下载"
        }
        CairnAlertDialogBuilder(context)
            .setTitle(title)
            .setItems(labels) { _, which ->
                startTrackDownload(onlineTrack, candidateQualities[which], isUpgrade = true)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun startTrackDownload(track: Track, quality: String, isUpgrade: Boolean = false) {
        isDownloadingTrack = true
        val prefix = if (isUpgrade) "开始升级音质" else "开始下载"
        CairnFeedback.show(context, "$prefix「${track.title}」（${TrackInfoDialog.qualityDisplayName(quality)}）")
        scope.launch {
            try {
                val res = locator.flavorCapabilities.onlineSourceEngine.downloadTrack(track, quality)
                res.onSuccess { result ->
                    locator.repository.scanLocalLibrary()
                    onUpdateTimerOrDownloadButton(track, locator.playbackController.sleepTimerMinutesRemaining.value)
                    val message = when {
                        result.alreadyExists -> "该音质文件已存在于 Music/Cairn"
                        isUpgrade -> "已升级至${TrackInfoDialog.qualityDisplayName(quality)}并保存至 Music/Cairn"
                        else -> "已保存至 Music/Cairn 并写入封面与在线配对备注"
                    }
                    CairnFeedback.show(context, message)
                }.onFailure { err ->
                    CairnFeedback.show(context, err.message ?: "下载失败")
                }
            } finally {
                isDownloadingTrack = false
            }
        }
    }

    fun showQualitySwitchDialog() {
        val qualities = listOf(
            OnlineSourceEngine.QUALITY_LOW,
            OnlineSourceEngine.QUALITY_STANDARD,
            OnlineSourceEngine.QUALITY_HIGH,
            OnlineSourceEngine.QUALITY_SUPER
        )
        val labels = qualities.map { TrackInfoDialog.qualityDisplayName(it) }.toTypedArray()
        val current = locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
        val checkedIndex = qualities.indexOf(current).takeIf { it >= 0 } ?: 1

        CairnAlertDialogBuilder(context)
            .setTitle(R.string.title_select_quality)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val chosen = qualities[which]
                dialog.dismiss()
                locator.playbackController.switchOnlineQuality(chosen) { switched ->
                    audioBadgeController.clearForQualitySwitch()
                    val currentState = locator.playbackController.state.value
                    onUpdateQualityIndicator(currentState.currentTrack)
                    audioBadgeController.updateCoverAudioBadge(currentState)
                    if (switched) {
                        CairnFeedback.show(context, "已切换为${TrackInfoDialog.qualityDisplayName(chosen)}")
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    fun showMainMoreMenu() {
        val track = locator.playbackController.state.value.currentTrack
        val sleepMinutes = locator.playbackController.sleepTimerMinutesRemaining.value
        val isOnlineTrack = track?.isOnline == true && locator.flavorCapabilities.isOnlineEnabled
        val localMarker = if (track != null && track.isLocal && locator.flavorCapabilities.isOnlineEnabled) {
            CairnOnlineMarker.parseExtraJson(track.extraJson)
        } else {
            null
        }

        val menu = TrackActionsHelper.createOverflowMenu(context, binding.btnMore)
        menu.addItem(R.string.action_add_to_playlist, enabled = track != null) {
            track?.let { TrackActionsHelper.showAddToPlaylistDialog(context, scope, it) }
        }
        if (localMarker != null && track != null) {
            val onlineProxy = Track(
                id = Track.pluginTrackId(localMarker.platform, localMarker.sourceId),
                sourceType = TrackSourceType.PLUGIN,
                pluginId = localMarker.platform,
                sourceTrackId = localMarker.sourceId,
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationMs = track.durationMs,
                artworkUri = track.artworkUri
            )
            menu.addItem("提升下载音质") {
                showUpgradeDownloadQualityDialog(onlineProxy, track)
            }
        }
        if (isOnlineTrack) {
            menu.addItem(
                if (sleepMinutes > 0) "定时关闭（剩余 ${sleepMinutes} 分钟）" else context.getString(R.string.action_timer)
            ) {
                SleepTimerDialog.show(context, locator.playbackController)
            }
        }
        menu.addItem(R.string.me_settings) {
            CairnMotion.startSlidePage(
                context,
                PersonalizeSettingsActivity.createIntent(context, PersonalizeSettingsActivity.TAB_PLAYER)
            )
        }
        if (track != null && track.isLocal) {
            menu.addItem(R.string.action_delete_track) {
                TrackActionsHelper.showDeleteTrackConfirmDialog(
                    context = context,
                    scope = scope,
                    track = track
                )
            }
        }
        menu.show()
    }

    fun showLyricsMoreMenu() {
        val prefs = locator.playerPreferences
        val showTrans = prefs.showTranslation.value
        val offsetMs = prefs.lyricOffsetMs.value
        val offsetLabel = when {
            offsetMs == 0L -> "标准"
            offsetMs > 0L -> "+${String.format("%.1f", offsetMs / 1000f)}s"
            else -> "${String.format("%.1f", offsetMs / 1000f)}s"
        }

        val menu = TrackActionsHelper.createOverflowMenu(context, binding.btnLyricsMore)
        menu.addItem(if (showTrans) "歌词译文：开" else "歌词译文：关") {
            val show = prefs.toggleShowTranslation()
            CairnFeedback.show(context, if (show) "已显示歌词译文" else "已隐藏歌词译文")
        }
        menu.addItem("歌词提前 0.5s（当前 $offsetLabel）") {
            val next = prefs.adjustLyricOffsetMs(500L)
            CairnFeedback.show(context, "歌词已提前（总偏移 ${formatOffsetLabel(next)}）")
        }
        menu.addItem("歌词延后 0.5s（当前 $offsetLabel）") {
            val next = prefs.adjustLyricOffsetMs(-500L)
            CairnFeedback.show(context, "歌词已延后（总偏移 ${formatOffsetLabel(next)}）")
        }
        if (offsetMs != 0L) {
            menu.addItem("重置歌词时间偏移") {
                prefs.setLyricOffsetMs(0L)
                CairnFeedback.show(context, "已重置歌词时间偏移")
            }
        }
        menu.addItem(R.string.settings_action_lyric_settings) {
            CairnMotion.startSlidePage(
                context,
                PersonalizeSettingsActivity.createIntent(context, PersonalizeSettingsActivity.TAB_LYRICS)
            )
        }
        val currentTrack = locator.playbackController.state.value.currentTrack
        if (currentTrack != null && currentTrack.isLocal) {
            menu.addItem("导入本地歌词 (.yrc / .lrc)") {
                onLaunchImportLyric(currentTrack.id)
            }
            if (locator.localLyricStorage.hasImportedLyric(currentTrack.id)) {
                menu.addItem("移除已导入歌词") {
                    locator.localLyricStorage.clearImportedLyric(currentTrack.id)
                    locator.playbackController.reloadLyrics()
                    CairnFeedback.show(context, "已恢复自动匹配歌词")
                }
            }
            menu.addItem("授权本地歌词目录") {
                onLaunchAuthorizeLyricFolder(
                    locator.localLyricStorage.buildInitialTreeUriForTrack(currentTrack)
                )
            }
        }
        menu.show()
    }

    fun showLocalLyricAccessDialog() {
        val track = locator.playbackController.state.value.currentTrack
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (locator.localLyricStorage.supportsAllFilesAccessRequest() &&
            !locator.localLyricStorage.hasAllFilesAccess()
        ) {
            items += "开启所有文件访问权限（自动读取全部目录 .yrc / .lrc）" to {
                openAllFilesAccessSettings()
            }
        }
        items += "授权本地歌词目录（选择音乐文件夹）" to {
            onLaunchAuthorizeLyricFolder(
                locator.localLyricStorage.buildInitialTreeUriForTrack(track)
            )
        }
        if (track != null && track.isLocal) {
            items += "手动导入本首歌词文件 (.yrc / .lrc)" to {
                onLaunchImportLyric(track.id)
            }
        }
        val labels = items.map { it.first }.toTypedArray()
        CairnAlertDialogBuilder(context)
            .setTitle("读取本地外挂歌词")
            .setItems(labels) { _, which ->
                items.getOrNull(which)?.second?.invoke()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val pkgIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        runCatching { context.startActivity(pkgIntent) }.onFailure {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }.onFailure {
                CairnFeedback.show(context, "无法打开系统权限设置，请改用目录授权")
            }
        }
    }

    private fun formatOffsetLabel(offsetMs: Long): String = when {
        offsetMs == 0L -> "0.0s"
        offsetMs > 0L -> "+${String.format("%.1f", offsetMs / 1000f)}s"
        else -> "${String.format("%.1f", offsetMs / 1000f)}s"
    }
}
