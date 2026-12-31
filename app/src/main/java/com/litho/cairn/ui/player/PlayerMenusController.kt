package com.litho.cairn.ui.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.isManuallyLinkedLocal
import com.litho.cairn.data.local.isPairedOnlineLocal
import com.litho.cairn.data.local.pairedOnlineMarker
import com.litho.cairn.data.local.toOnlineTrackIdentity
import com.litho.cairn.data.local.usesOnlinePlaybackStyle
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.player.SleepTimerState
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
    private val onUpdateTimerOrDownloadButton: (Track?, SleepTimerState) -> Unit,
    private val onLaunchImportLyric: (trackId: String) -> Unit,
    private val onLaunchAuthorizeLyricFolder: (initialUri: Uri?) -> Unit
) {

    private var isDownloadingTrack = false

    fun handleDownloadTrack(track: Track) {
        if (isDownloadingTrack) {
            CairnFeedback.show(context, "正在下载中，请稍候…")
            return
        }
        val onlineIdentity = track.toOnlineTrackIdentity() ?: return
        val matchedLocal = if (track.isPairedOnlineLocal()) {
            track
        } else {
            locator.repository.findMatchedLocalTrack(onlineIdentity)
        }
        if (matchedLocal != null) {
            if (matchedLocal.isManuallyLinkedLocal()) {
                showLinkedTrackDownloadActionsDialog(onlineIdentity, matchedLocal)
            } else {
                showUpgradeDownloadQualityDialog(onlineIdentity, matchedLocal)
            }
            return
        }
        startTrackDownload(onlineIdentity, locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality())
    }

    fun showLinkLocalTrackForOnline(onlineTrack: Track) {
        TrackActionsHelper.showLinkLocalTrackSheet(
            context = context,
            scope = scope,
            onlineTrack = onlineTrack,
            onLinked = { updatedLocal ->
                val current = locator.playbackController.state.value.displayTrack
                if (current != null && (current.id == onlineTrack.id || current.id == updatedLocal.id)) {
                    locator.playbackController.replaceTrackInQueue(current.id, updatedLocal)
                }
            }
        )
    }

    private fun unlinkLocalTrackInPlayer(localTrack: Track) {
        scope.launch {
            val restored = locator.repository.unlinkLocalTrack(localTrack.id)
            if (restored != null) {
                locator.playbackController.replaceTrackInQueue(localTrack.id, restored)
            }
            CairnFeedback.show(context, "已解除「${localTrack.title}」的在线挂接")
        }
    }

    private fun showLinkedTrackDownloadActionsDialog(onlineTrack: Track, linkedLocal: Track) {
        val currentQuality = linkedLocal.pairedOnlineMarker()?.quality.orEmpty().ifBlank { "standard" }
        val options = arrayOf(
            "提升 / 重新下载音质（当前本地：${TrackInfoDialog.qualityDisplayName(currentQuality)}）",
            "更换挂接的本地歌曲",
            "解除在线挂接"
        )
        CairnAlertDialogBuilder(context)
            .setTitle("已挂接本地歌曲")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showUpgradeDownloadQualityDialog(onlineTrack, linkedLocal)
                    1 -> showLinkLocalTrackForOnline(onlineTrack)
                    2 -> unlinkLocalTrackInPlayer(linkedLocal)
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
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
                    onUpdateTimerOrDownloadButton(track, locator.playbackController.sleepTimerState.value)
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
        val track = locator.playbackController.state.value.displayTrack
        if (track != null && track.isPairedOnlineLocal() && locator.flavorCapabilities.isOnlineEnabled) {
            val onlineIdentity = track.toOnlineTrackIdentity()
            if (onlineIdentity != null) {
                val localQuality = track.pairedOnlineMarker()?.quality.orEmpty().ifBlank { "standard" }
                TrackActionsHelper.createDropdownMenu(
                    context = context,
                    anchor = binding.textQualitySwitch,
                    dropDownGravity = android.view.Gravity.CENTER_HORIZONTAL
                ).apply {
                    addItem(
                        title = "重新下载（${TrackInfoDialog.qualityDisplayName(localQuality)}）",
                        iconRes = R.drawable.ic_download
                    ) {
                        showUpgradeDownloadQualityDialog(onlineIdentity, track)
                    }
                    addItem(
                        title = "在线试听音质",
                        iconRes = R.drawable.ic_music_note
                    ) {
                        showStreamOnlineQualityPicker(track.id, onlineIdentity)
                    }
                    show()
                }
                return
            }
        }

        val qualities = listOf(
            OnlineSourceEngine.QUALITY_LOW,
            OnlineSourceEngine.QUALITY_STANDARD,
            OnlineSourceEngine.QUALITY_HIGH,
            OnlineSourceEngine.QUALITY_SUPER
        )
        val current = locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()

        TrackActionsHelper.createDropdownMenu(
            context = context,
            anchor = binding.textQualitySwitch,
            dropDownGravity = android.view.Gravity.CENTER_HORIZONTAL
        ).apply {
            for (q in qualities) {
                addItem(
                    title = TrackInfoDialog.qualityDisplayName(q),
                    checked = q == current
                ) {
                    locator.playbackController.switchOnlineQuality(q) { switched ->
                        audioBadgeController.clearForQualitySwitch()
                        val currentState = locator.playbackController.state.value
                        onUpdateQualityIndicator(currentState.currentTrack)
                        audioBadgeController.updateCoverAudioBadge(currentState)
                        if (switched) {
                            CairnFeedback.show(context, "已切换为${TrackInfoDialog.qualityDisplayName(q)}")
                        }
                    }
                }
            }
            show()
        }
    }

    private fun showStreamOnlineQualityPicker(localTrackId: String, onlineIdentity: Track) {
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
            .setTitle("选择在线试听音质")
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val chosen = qualities[which]
                dialog.dismiss()
                locator.playbackController.streamPairedTrackOnline(localTrackId, onlineIdentity, chosen) {
                    audioBadgeController.clearForQualitySwitch()
                    val currentState = locator.playbackController.state.value
                    onUpdateQualityIndicator(currentState.currentTrack)
                    audioBadgeController.updateCoverAudioBadge(currentState)
                    CairnFeedback.show(context, "已切换为在线${TrackInfoDialog.qualityDisplayName(chosen)}试听")
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    fun showMainMoreMenu() {
        val track = locator.playbackController.state.value.displayTrack
        val sleepTimerState = locator.playbackController.sleepTimerState.value
        val onlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        val isOnlineStyle = track?.usesOnlinePlaybackStyle(onlineEnabled) == true
        val localMarker = if (track != null && onlineEnabled) track.pairedOnlineMarker() else null
        val matchedLocalForOnline = if (track != null && track.isOnline && onlineEnabled) {
            locator.repository.findMatchedLocalTrack(track)
        } else {
            null
        }

        val menu = TrackActionsHelper.createOverflowMenu(context, binding.btnMore)
        menu.addItem(R.string.action_add_to_playlist, enabled = track != null, iconRes = R.drawable.ic_add_box) {
            track?.let { TrackActionsHelper.showAddToPlaylistDialog(context, scope, it) }
        }
        if (track != null && onlineEnabled) {
            if (track.isOnline && matchedLocalForOnline == null) {
                menu.addItem("挂接本地歌曲", iconRes = R.drawable.ic_link) {
                    showLinkLocalTrackForOnline(track)
                }
            } else if (track.isOnline && matchedLocalForOnline != null && matchedLocalForOnline.isManuallyLinkedLocal()) {
                menu.addItem("更换挂接本地歌曲", iconRes = R.drawable.ic_link) {
                    showLinkLocalTrackForOnline(track)
                }
            } else if (localMarker != null) {
                val onlineProxy = track.toOnlineTrackIdentity()
                if (onlineProxy != null) {
                    menu.addItem("提升下载音质", iconRes = R.drawable.ic_download) {
                        showUpgradeDownloadQualityDialog(onlineProxy, track)
                    }
                    if (localMarker.manualLink) {
                        menu.addItem("更换挂接本地歌曲", iconRes = R.drawable.ic_link) {
                            showLinkLocalTrackForOnline(onlineProxy)
                        }
                    }
                }
            }
        }
        if (isOnlineStyle) {
            menu.addItem(
                title = sleepTimerState.formatMenuLabel(context.getString(R.string.action_timer)),
                iconRes = R.drawable.ic_timer
            ) {
                SleepTimerDialog.show(context, locator.playbackController)
            }
        }
        menu.addItem(R.string.me_settings, iconRes = R.drawable.ic_settings) {
            CairnMotion.startSlidePage(
                context,
                PersonalizeSettingsActivity.createIntent(context, PersonalizeSettingsActivity.TAB_PLAYER)
            )
        }
        val canUnlinkOnline = track != null && onlineEnabled && (
            (track.isOnline && matchedLocalForOnline != null && matchedLocalForOnline.isManuallyLinkedLocal()) ||
                (localMarker != null && localMarker.manualLink && track.toOnlineTrackIdentity() != null)
            )
        val canDeleteLocal = track != null && track.isLocal
        if (canUnlinkOnline || canDeleteLocal) {
            menu.addDivider()
        }
        if (track != null && onlineEnabled && track.isOnline && matchedLocalForOnline != null && matchedLocalForOnline.isManuallyLinkedLocal()) {
            menu.addItem("解除在线挂接", iconRes = R.drawable.ic_link_off, destructive = true) {
                unlinkLocalTrackInPlayer(matchedLocalForOnline)
            }
        } else if (track != null && onlineEnabled && localMarker != null && localMarker.manualLink) {
            menu.addItem("解除在线挂接", iconRes = R.drawable.ic_link_off, destructive = true) {
                unlinkLocalTrackInPlayer(track)
            }
        }
        if (canDeleteLocal) {
            menu.addItem(R.string.action_delete_track, iconRes = R.drawable.ic_delete, destructive = true) {
                TrackActionsHelper.showDeleteTrackConfirmDialog(
                    context = context,
                    scope = scope,
                    track = track!!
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
        menu.addItem(
            title = if (showTrans) "歌词译文：开" else "歌词译文：关",
            iconRes = R.drawable.ic_translate
        ) {
            val show = prefs.toggleShowTranslation()
            CairnFeedback.show(context, if (show) "已显示歌词译文" else "已隐藏歌词译文")
        }
        menu.addItem("歌词提前 0.5s（当前 $offsetLabel）", iconRes = R.drawable.ic_timer) {
            val next = prefs.adjustLyricOffsetMs(500L)
            CairnFeedback.show(context, "歌词已提前（总偏移 ${formatOffsetLabel(next)}）")
        }
        menu.addItem("歌词延后 0.5s（当前 $offsetLabel）", iconRes = R.drawable.ic_timer) {
            val next = prefs.adjustLyricOffsetMs(-500L)
            CairnFeedback.show(context, "歌词已延后（总偏移 ${formatOffsetLabel(next)}）")
        }
        if (offsetMs != 0L) {
            menu.addItem("重置歌词时间偏移", iconRes = R.drawable.ic_refresh) {
                prefs.setLyricOffsetMs(0L)
                CairnFeedback.show(context, "已重置歌词时间偏移")
            }
        }
        menu.addItem(R.string.settings_action_lyric_settings, iconRes = R.drawable.ic_settings) {
            CairnMotion.startSlidePage(
                context,
                PersonalizeSettingsActivity.createIntent(context, PersonalizeSettingsActivity.TAB_LYRICS)
            )
        }
        val currentTrack = locator.playbackController.state.value.displayTrack
        if (currentTrack != null && currentTrack.isLocal) {
            menu.addDivider()
            menu.addItem("导入本地歌词 (.yrc / .lrc)", iconRes = R.drawable.ic_import) {
                onLaunchImportLyric(currentTrack.id)
            }
            menu.addItem("授权本地歌词目录", iconRes = R.drawable.ic_folder) {
                onLaunchAuthorizeLyricFolder(
                    locator.localLyricStorage.buildInitialTreeUriForTrack(currentTrack)
                )
            }
            if (locator.localLyricStorage.hasImportedLyric(currentTrack.id)) {
                menu.addItem("移除已导入歌词", iconRes = R.drawable.ic_delete, destructive = true) {
                    locator.localLyricStorage.clearImportedLyric(currentTrack.id)
                    locator.playbackController.reloadLyrics()
                    CairnFeedback.show(context, "已恢复自动匹配歌词")
                }
            }
        }
        menu.show()
    }

    fun showLocalLyricAccessDialog() {
        val track = locator.playbackController.state.value.displayTrack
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
