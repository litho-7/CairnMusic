package com.litho.cairn.ui.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.player.LyricAlignment
import com.litho.cairn.player.LyricFontSize
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.ui.common.CairnFeedback
import kotlinx.coroutines.launch

/**
 * Lyrics settings tab using standard MD2 list rows and single-choice radio dialogs.
 */
class LyricSettingsTabFragment : Fragment() {

    private val host: PersonalizeSettingsActivity
        get() = requireActivity() as PersonalizeSettingsActivity

    private lateinit var locator: CairnServiceLocator
    private lateinit var sizeHandle: SettingsRowHandle
    private lateinit var alignHandle: SettingsRowHandle
    private lateinit var translationHandle: SettingsRowHandle
    private lateinit var tapSeekHandle: SettingsRowHandle
    private lateinit var compactHandle: SettingsRowHandle
    private lateinit var statusLyricHandle: SettingsRowHandle
    private lateinit var foldersHandle: SettingsRowHandle
    private lateinit var offsetHandle: SettingsRowHandle

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            locator.statusBarLyricController.setEnabled(true)
            statusLyricHandle.setChecked(true)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.LYRIC_STATUS_BAR)
        } else {
            locator.statusBarLyricController.setEnabled(false)
            statusLyricHandle.setChecked(false)
            host.previewController.onPlayerOrLyricChanged()
            CairnFeedback.show(requireContext(), getString(R.string.settings_lyric_status_perm_denied))
        }
    }

    private val lyricFolderTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val ok = locator.localLyricStorage.addAuthorizedTreeUri(uri)
        updateFoldersSummary()
        if (ok) {
            locator.playbackController.reloadLyrics()
            val name = locator.localLyricStorage.describeAuthorizedTree(uri)
            CairnFeedback.show(requireContext(), "已授权歌词目录：$name")
        } else {
            CairnFeedback.show(requireContext(), "未能获取目录读取权限")
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_settings_list, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        locator = CairnServiceLocator.get(requireContext())
        val prefs = locator.playerPreferences
        val list = view.findViewById<LinearLayout>(R.id.tabOptionsContainer)

        SettingsUi.addHeader(list, R.string.settings_lyric_group_style)

        sizeHandle = SettingsUi.addRow(
            container = list,
            iconRes = R.drawable.ic_text_fields,
            title = getString(R.string.settings_lyric_size_title),
            summary = prefs.lyricFontSize.value.label,
            showChevron = true
        ) {
            showFontSizeDialog()
        }

        alignHandle = SettingsUi.addRow(
            container = list,
            iconRes = R.drawable.ic_sort,
            title = getString(R.string.settings_lyric_align_title),
            summary = prefs.lyricAlignment.value.label,
            showChevron = true
        ) {
            showAlignmentDialog()
        }

        val depthHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_layers,
            title = getString(R.string.lyric_depth),
            summary = getString(R.string.lyric_depth_summary),
            initialChecked = prefs.lyricDepth.value
        ) { _, checked, handle ->
            prefs.setLyricDepth(checked)
            handle.setChecked(checked)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.LYRIC_STYLE)
        }

        val karaokeLiftHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_graphic_eq,
            title = getString(R.string.lyric_karaoke_lift),
            summary = getString(R.string.lyric_karaoke_lift_summary),
            initialChecked = prefs.lyricKaraokeLift.value
        ) { _, checked, handle ->
            prefs.setLyricKaraokeLift(checked)
            handle.setChecked(checked)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.LYRIC_STYLE)
        }

        val verbatimGradientHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_brightness_medium,
            title = getString(R.string.lyric_verbatim_gradient),
            summary = getString(R.string.lyric_verbatim_gradient_summary),
            initialChecked = prefs.lyricVerbatimGradient.value
        ) { _, checked, handle ->
            prefs.setLyricVerbatimGradient(checked)
            handle.setChecked(checked)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.LYRIC_STYLE)
        }

        translationHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_translate,
            title = getString(R.string.settings_lyric_translation_title),
            summary = getString(R.string.settings_lyric_translation_summary),
            initialChecked = prefs.showTranslation.value
        ) { _, nextChecked, handle ->
            prefs.setShowTranslation(nextChecked)
            handle.setChecked(nextChecked)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.LYRIC_STYLE)
        }

        SettingsUi.addDivider(list)
        SettingsUi.addHeader(list, R.string.settings_lyric_group_system)

        tapSeekHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_my_location,
            title = getString(R.string.player_tap_lyric_seek_title),
            summary = getString(R.string.player_tap_lyric_seek_summary),
            initialChecked = prefs.tapLyricToSeek.value
        ) { _, nextChecked, handle ->
            prefs.setTapLyricToSeek(nextChecked)
            handle.setChecked(nextChecked)
            host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.LYRIC_STYLE)
        }

        compactHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_unfold_less,
            title = getString(R.string.settings_player_compact_title),
            summary = getString(R.string.settings_player_compact_summary),
            initialChecked = prefs.lyricsCompactControls.value
        ) { _, nextChecked, handle ->
            prefs.setLyricsCompactControls(nextChecked)
            handle.setChecked(nextChecked)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.focusTemporarily(
                PhonePreviewController.FocusTarget.PLAYER_COMPACT,
                modeOverride = PhonePreviewController.Mode.PLAYER_LYRICS
            )
        }

        statusLyricHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_lyrics,
            title = getString(R.string.action_status_bar_lyric),
            summary = getString(R.string.settings_lyric_status_summary),
            initialChecked = locator.statusBarLyricController.isEnabled
        ) { _, nextChecked, handle ->
            if (nextChecked && needsNotificationPermission()) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return@addSwitchRow
            }
            locator.statusBarLyricController.setEnabled(nextChecked)
            handle.setChecked(nextChecked)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.LYRIC_STATUS_BAR)
        }

        SettingsUi.addDivider(list)
        SettingsUi.addHeader(list, R.string.settings_lyric_group_local)

        foldersHandle = SettingsUi.addRow(
            container = list,
            iconRes = R.drawable.ic_folder,
            title = getString(R.string.settings_lyric_folders_title),
            summary = getString(R.string.settings_lyric_folders_empty),
            showChevron = true
        ) {
            showLyricFoldersDialog()
        }

        offsetHandle = SettingsUi.addRow(
            container = list,
            iconRes = R.drawable.ic_timer,
            title = getString(R.string.settings_lyric_offset_title),
            summary = formatOffsetSummary(prefs.lyricOffsetMs.value),
            showChevron = true
        ) {
            showOffsetDialog()
        }

        updateFoldersSummary()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    prefs.lyricFontSize.collect {
                        sizeHandle.setSummary(it.label)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.lyricDepth.collect {
                        depthHandle.setChecked(it)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.lyricKaraokeLift.collect {
                        karaokeLiftHandle.setChecked(it)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.lyricVerbatimGradient.collect {
                        verbatimGradientHandle.setChecked(it)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.lyricAlignment.collect {
                        alignHandle.setSummary(it.label)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.showTranslation.collect {
                        translationHandle.setChecked(it)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.tapLyricToSeek.collect {
                        tapSeekHandle.setChecked(it)
                    }
                }
                launch {
                    prefs.lyricsCompactControls.collect {
                        compactHandle.setChecked(it)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.lyricOffsetMs.collect {
                        offsetHandle.setSummary(formatOffsetSummary(it))
                    }
                }
                launch {
                    locator.statusBarLyricController.enabledFlow.collect {
                        statusLyricHandle.setChecked(it)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (view != null) {
            updateFoldersSummary()
            statusLyricHandle.setChecked(locator.statusBarLyricController.isEnabled)
        }
    }

    private fun showFontSizeDialog() {
        val ctx = requireContext()
        val prefs = locator.playerPreferences
        val sizes = LyricFontSize.entries
        val labels = sizes.map { it.label }.toTypedArray()
        val checked = sizes.indexOf(prefs.lyricFontSize.value).coerceAtLeast(0)

        CairnAlertDialogBuilder(ctx)
            .setTitle(R.string.settings_lyric_size_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val selected = sizes[which]
                prefs.setLyricFontSize(selected)
                sizeHandle.setSummary(selected.label)
                host.previewController.onPlayerOrLyricChanged()
                host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.LYRIC_STYLE)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showAlignmentDialog() {
        val ctx = requireContext()
        val prefs = locator.playerPreferences
        val aligns = LyricAlignment.entries
        val labels = aligns.map { it.label }.toTypedArray()
        val checked = aligns.indexOf(prefs.lyricAlignment.value).coerceAtLeast(0)

        CairnAlertDialogBuilder(ctx)
            .setTitle(R.string.settings_lyric_align_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val selected = aligns[which]
                prefs.setLyricAlignment(selected)
                alignHandle.setSummary(selected.label)
                host.previewController.onPlayerOrLyricChanged()
                host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.LYRIC_STYLE)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showOffsetDialog() {
        val ctx = requireContext()
        val prefs = locator.playerPreferences
        val labels = arrayOf(
            getString(R.string.settings_lyric_offset_minus),
            getString(R.string.settings_lyric_offset_reset),
            getString(R.string.settings_lyric_offset_plus)
        )
        CairnAlertDialogBuilder(ctx)
            .setTitle("${getString(R.string.settings_lyric_offset_title)}（${formatOffsetSummary(prefs.lyricOffsetMs.value)}）")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> prefs.adjustLyricOffsetMs(-500L)
                    1 -> prefs.setLyricOffsetMs(0L)
                    2 -> prefs.adjustLyricOffsetMs(500L)
                }
                CairnFeedback.show(ctx, formatOffsetSummary(prefs.lyricOffsetMs.value))
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showLyricFoldersDialog() {
        val ctx = requireContext()
        val trees = locator.localLyricStorage.getAuthorizedTreeUris()
        val canRequestAllFiles = locator.localLyricStorage.supportsAllFilesAccessRequest() &&
            !locator.localLyricStorage.hasAllFilesAccess()

        if (trees.isEmpty()) {
            val message = when {
                canRequestAllFiles ->
                    "受 Android 存储权限限制，读取同目录 .yrc / .qrc / .krc / .lrc 外挂歌词需要开启「所有文件访问权限」或授权指定音乐文件夹。"
                locator.localLyricStorage.hasAllFilesAccess() ->
                    "当前已拥有所有文件访问权限，软件会自动读取音频同目录下的 .yrc / .qrc / .krc / .lrc 文件。你也可以额外指定目录："
                else ->
                    "受 Android 存储权限限制，读取同目录 .yrc / .qrc / .krc / .lrc 歌词文件需要授权对应的音乐或歌词文件夹。"
            }
            val builder = CairnAlertDialogBuilder(ctx)
                .setTitle(R.string.settings_lyric_folders_title)
                .setMessage(message)
                .setNegativeButton(R.string.action_cancel, null)
            if (canRequestAllFiles) {
                builder.setNeutralButton("授权指定目录") { _, _ -> lyricFolderTreeLauncher.launch(null) }
                builder.setPositiveButton("开启所有文件权限") { _, _ -> openAllFilesAccessSettings() }
            } else {
                builder.setPositiveButton("选择目录") { _, _ -> lyricFolderTreeLauncher.launch(null) }
            }
            builder.show()
            return
        }

        val listContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val padTop = (8 * resources.displayMetrics.density).toInt()
            setPadding(0, padTop, 0, 0)
        }
        val scroll = ScrollView(ctx).apply { addView(listContainer) }
        val dialog = CairnAlertDialogBuilder(ctx)
            .setTitle(R.string.settings_lyric_folders_title)
            .setView(scroll)
            .setPositiveButton("添加目录") { _, _ -> lyricFolderTreeLauncher.launch(null) }
            .setNegativeButton(R.string.action_cancel, null)
            .apply {
                if (canRequestAllFiles) {
                    setNeutralButton("开启所有文件权限") { _, _ -> openAllFilesAccessSettings() }
                } else {
                    setNeutralButton("清空授权") { _, _ ->
                        locator.localLyricStorage.clearAuthorizedTreeUris()
                        updateFoldersSummary()
                        locator.playbackController.reloadLyrics()
                        CairnFeedback.show(ctx, "已清空本地歌词目录授权")
                    }
                }
            }
            .create()

        for (uri in trees) {
            val row = LayoutInflater.from(ctx).inflate(R.layout.item_lyric_folder, listContainer, false)
            row.findViewById<TextView>(R.id.textFolderName).text =
                locator.localLyricStorage.describeAuthorizedTree(uri)
            row.findViewById<ImageButton>(R.id.btnRemoveFolder).setOnClickListener {
                locator.localLyricStorage.removeAuthorizedTreeUri(uri)
                listContainer.removeView(row)
                updateFoldersSummary()
                locator.playbackController.reloadLyrics()
                if (listContainer.childCount == 0) dialog.dismiss()
            }
            listContainer.addView(row)
        }
        dialog.show()
    }

    private fun needsNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.POST_NOTIFICATIONS
        ) != PackageManager.PERMISSION_GRANTED
    }

    private fun updateFoldersSummary() {
        val trees = locator.localLyricStorage.getAuthorizedTreeUris()
        val hasAllFiles = locator.localLyricStorage.hasAllFilesAccess()
        val summary = when {
            hasAllFiles && trees.isEmpty() -> "已开启所有文件访问权限（自动读取全部目录 .yrc / .lrc）"
            hasAllFiles -> "已开启所有文件权限 · 另授权 ${trees.size} 个目录"
            trees.isEmpty() -> getString(R.string.settings_lyric_folders_empty)
            else -> {
                val preview = trees.joinToString("、") { locator.localLyricStorage.describeAuthorizedTree(it) }
                "已授权 ${trees.size} 个目录：$preview"
            }
        }
        foldersHandle.setSummary(summary)
    }

    private fun formatOffsetSummary(offsetMs: Long): String = when {
        offsetMs == 0L -> "标准 0.0s"
        offsetMs > 0L -> "提前 +${String.format("%.1f", offsetMs / 1000f)}s"
        else -> "延后 ${String.format("%.1f", offsetMs / 1000f)}s"
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val pkgIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${requireContext().packageName}")
        )
        runCatching { startActivity(pkgIntent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }
}
