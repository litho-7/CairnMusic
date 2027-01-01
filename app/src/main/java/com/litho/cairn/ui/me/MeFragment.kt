package com.litho.cairn.ui.me

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.TooltipCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.ListeningStatsFormatter
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.databinding.FragmentMeBinding
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.common.GroupAdapter
import com.litho.cairn.ui.common.GroupRow
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.settings.SettingsActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Me tab: editorial listening-stats ledger, vertical playlists list (favorites pinned at top,
 * custom playlists below) with persisted scroll position, plus a Settings entry anchored at
 * the viewport bottom when content fits or following after playlists when scrollable.
 */
class MeFragment : Fragment() {

    private var _binding: FragmentMeBinding? = null
    private val binding get() = _binding!!

    private var currentPlaylists: List<Playlist> = emptyList()
    private var hasRestoredScroll = false
    private val themeListener = CairnTheme.Listener { applyThemeColors() }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentMeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val locator = CairnServiceLocator.get(requireContext())

        with(binding) {
            listOf(
                textMeMastheadTitle,
                tvMeStatOpens,
                tvMeStatCompleted,
                tvMeStatDuration,
                textPlaylistsHeader
            ).forEach {
                CairnTypography.markRole(it, CairnTypography.Role.SERIF_DISPLAY)
            }
            ViewCompat.setAccessibilityHeading(textMeMastheadTitle, true)
            ViewCompat.setAccessibilityHeading(textPlaylistsHeader, true)
            CairnTypography.markRole(btnImportOnlinePlaylist, CairnTypography.Role.SANS_MEDIUM)
            CairnTypography.applyToHierarchy(root)
        }
        CairnTheme.addListener(themeListener)
        applyThemeColors()

        val adapter = GroupAdapter(
            artworkLoader = locator.artworkLoader,
            onClick = { row ->
                val playlistId = row.id.toLongOrNull() ?: return@GroupAdapter
                viewLifecycleOwner.lifecycleScope.launch {
                    val tracks = locator.repository.getTracksInPlaylist(playlistId)
                    TrackActionsHelper.showTrackListSheet(
                        context = requireContext(),
                        scope = viewLifecycleOwner.lifecycleScope,
                        title = row.title,
                        tracks = tracks,
                        playlistId = playlistId
                    )
                }
            },
            onMoreClick = { anchor, row ->
                val playlist = currentPlaylists.firstOrNull { it.id.toString() == row.id } ?: return@GroupAdapter
                showPlaylistMenu(anchor, playlist, locator)
            }
        )

        binding.recyclerPlaylists.layoutManager = GridLayoutManager(
            requireContext(), resources.getInteger(R.integer.library_columns)
        )
        binding.recyclerPlaylists.adapter = adapter

        TooltipCompat.setTooltipText(binding.btnCreatePlaylist, getString(R.string.action_create_playlist))
        binding.btnCreatePlaylist.setOnClickListener {
            TrackActionsHelper.showCreatePlaylistDialog(requireContext(), viewLifecycleOwner.lifecycleScope)
        }

        binding.cardListeningStats.setOnClickListener {
            CairnMotion.startSlidePage(requireContext(), ListeningStatsActivity.createIntent(requireContext()))
        }

        binding.cardOpenSettings.setOnClickListener {
            CairnMotion.startSlidePage(requireContext(), Intent(requireContext(), SettingsActivity::class.java))
        }

        if (locator.flavorCapabilities.isOnlineEnabled) {
            binding.btnImportOnlinePlaylist.visibility = View.VISIBLE
            TooltipCompat.setTooltipText(binding.btnImportOnlinePlaylist, "导入平台歌单")
            binding.btnImportOnlinePlaylist.setOnClickListener {
                showImportOnlinePlaylistDialog(locator)
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.repository.refreshStatsOverview()
                }
                launch {
                    locator.repository.statsOverview.collect { overview ->
                        val compactDuration = ListeningStatsFormatter.formatCompactDuration(overview.totalListenMs)
                        binding.tvMeStatOpens.text = overview.appOpenCount.toString()
                        binding.tvMeStatCompleted.text = overview.totalCompleteCount.toString()
                        binding.tvMeStatDuration.text = compactDuration
                        binding.cardListeningStats.contentDescription =
                            "${getString(R.string.stats_title)}，" +
                                "${getString(R.string.stats_short_opens)} ${overview.appOpenCount}，" +
                                "${getString(R.string.stats_short_completed)} ${overview.totalCompleteCount}，" +
                                "${getString(R.string.stats_short_duration)} $compactDuration"
                    }
                }
                launch {
                    locator.repository.playlists.collect { playlists ->
                        currentPlaylists = playlists
                        binding.textPlaylistsHeader.setText(R.string.me_playlists)
                        binding.textPlaylistsHeader.contentDescription =
                            "${getString(R.string.me_playlists)}，${playlists.size}"
                        binding.textPlaylistsCount.text = playlists.size.toString()
                        binding.textPlaylistsCount.visibility =
                            if (playlists.isNotEmpty()) View.VISIBLE else View.GONE
                        val rows = playlists.map { pl ->
                            GroupRow(
                                id = pl.id.toString(),
                                title = pl.name,
                                subtitle = "${pl.trackCount} 首歌曲" + if (pl.isSystemFavorites) " · 系统歌单" else "",
                                iconRes = if (pl.isSystemFavorites) R.drawable.ic_favorite else R.drawable.ic_queue_music,
                                showMore = !pl.isSystemFavorites
                            )
                        }
                        adapter.submitList(rows)
                        binding.emptyText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE

                        if (!hasRestoredScroll && rows.isNotEmpty()) {
                            hasRestoredScroll = true
                            restoreScrollPosition()
                        }
                    }
                }
            }
        }
    }

    private fun applyThemeColors() {
        val b = _binding ?: return
        val ctx = b.root.context
        val primary = CairnTheme.color(ctx, R.color.cairn_primary)
        val primaryCsl = CairnTheme.colorStateList(ctx, R.color.cairn_primary)
        val accentCsl = CairnTheme.colorStateList(ctx, R.color.cairn_secondary_text)
        val textPrimary = CairnTheme.color(ctx, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(ctx, R.color.cairn_text_secondary)
        val textSecondaryCsl = CairnTheme.colorStateList(ctx, R.color.cairn_text_secondary)
        val divider = CairnTheme.color(ctx, R.color.cairn_divider)
        val ripple = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 0x24))

        b.textMeMastheadTitle.setTextColor(textPrimary)
        b.tvMeStatOpens.setTextColor(primary)
        b.tvMeStatCompleted.setTextColor(primary)
        b.tvMeStatDuration.setTextColor(textPrimary)
        b.tvMeStatOpensLabel.setTextColor(textSecondary)
        b.tvMeStatCompletedLabel.setTextColor(textSecondary)
        b.tvMeStatDurationLabel.setTextColor(textSecondary)
        b.dividerStat1.setBackgroundColor(divider)
        b.dividerStat2.setBackgroundColor(divider)
        b.dividerStatsBottom.setBackgroundColor(divider)
        b.ivStatsChevron.imageTintList = textSecondaryCsl
        b.statsRuleThick.setBackgroundColor(primary)
        b.statsRuleThin.setBackgroundColor(primary)

        b.textPlaylistsHeader.setTextColor(textPrimary)
        b.textPlaylistsCount.setTextColor(textSecondary)
        b.btnImportOnlinePlaylist.setTextColor(accentCsl)
        b.btnImportOnlinePlaylist.iconTint = accentCsl
        b.btnImportOnlinePlaylist.rippleColor = ripple
        b.btnCreatePlaylist.imageTintList = accentCsl

        b.emptyText.setTextColor(textSecondary)
        b.dividerSettings.setBackgroundColor(divider)
        b.ivSettingsIcon.imageTintList = primaryCsl
        b.tvSettingsTitle.setTextColor(textPrimary)
        b.tvSettingsSummary.setTextColor(textSecondary)
        b.ivSettingsChevron.imageTintList = textSecondaryCsl
    }

    private fun openOnlinePlaylist(playlist: PluginPlaylist, locator: CairnServiceLocator) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val tracks = if (playlist.tracks.isNotEmpty()) {
                    playlist.tracks
                } else {
                    locator.flavorCapabilities.onlineSourceEngine.getPlaylistDetail(playlist)
                }
                if (_binding == null) return@launch
                if (tracks.isEmpty()) {
                    CairnFeedback.show(requireContext(), "该在线歌单暂无可加载曲目")
                } else {
                    TrackActionsHelper.showTrackListSheet(
                        context = requireContext(),
                        scope = viewLifecycleOwner.lifecycleScope,
                        title = playlist.title,
                        tracks = tracks,
                        allowSaveAsLocalPlaylist = true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (pe: PluginExecutionException) {
                if (_binding != null) {
                    CairnFeedback.show(requireContext(), pe.userMessage, longDuration = true)
                }
            } catch (t: Throwable) {
                if (_binding != null) {
                    CairnFeedback.show(requireContext(), "加载歌单失败：${t.message}")
                }
            }
        }
    }

    private fun showImportOnlinePlaylistDialog(locator: CairnServiceLocator) {
        val (container, input, inputLayout) = TrackActionsHelper.createOutlinedInputView(
            context = requireContext(),
            hint = "粘贴歌单链接或 ID",
            singleLine = false,
            helperText = "支持网易云 / QQ音乐 / 酷我歌单链接，或 wy:ID / qq:ID / kw:ID"
        )
        val dialog = CairnAlertDialogBuilder(requireContext())
            .setTitle("导入平台歌单")
            .setView(container)
            .setPositiveButton(R.string.action_confirm, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(inputLayout, input, requireContext())
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) {
                    inputLayout.error = "请输入歌单链接或 ID"
                    return@setOnClickListener
                }
                inputLayout.error = null
                CairnFeedback.show(requireContext(), "正在解析歌单…")
                viewLifecycleOwner.lifecycleScope.launch {
                    val imported = locator.flavorCapabilities.onlineSourceEngine.importPlaylist(raw)
                    if (_binding == null) return@launch
                    if (imported == null) {
                        CairnFeedback.show(requireContext(), "未识别或无法导入该歌单")
                    } else {
                        dialog.dismiss()
                        openOnlinePlaylist(imported, locator)
                    }
                }
            }
        }
        dialog.show()
    }

    override fun onPause() {
        super.onPause()
        saveScrollPosition()
    }

    private fun saveScrollPosition() {
        if (_binding == null) return
        requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SCROLL_Y, binding.scrollViewMe.scrollY)
            .apply()
    }

    private fun restoreScrollPosition() {
        val scrollY = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_SCROLL_Y, 0)
        if (scrollY > 0) {
            binding.scrollViewMe.post {
                _binding?.scrollViewMe?.scrollTo(0, scrollY)
            }
        }
    }

    private fun showPlaylistMenu(anchor: View, playlist: Playlist, locator: CairnServiceLocator) {
        TrackActionsHelper.createOverflowMenu(requireContext(), anchor)
            .addItem("重命名", iconRes = R.drawable.ic_edit) {
                val (container, input, inputLayout) = TrackActionsHelper.createOutlinedInputView(
                    context = requireContext(),
                    hint = "输入歌单名称",
                    initialText = playlist.name
                )
                val dialog = CairnAlertDialogBuilder(requireContext())
                    .setTitle("重命名歌单")
                    .setView(container)
                    .setPositiveButton(R.string.action_confirm, null)
                    .setNegativeButton(R.string.action_cancel, null)
                    .create()
                dialog.setOnShowListener {
                    CairnThemeControls.applyTextInputStyle(inputLayout, input, requireContext())
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val next = input.text?.toString()?.trim().orEmpty()
                        if (next.isEmpty()) {
                            inputLayout.error = "请输入歌单名称"
                            return@setOnClickListener
                        }
                        viewLifecycleOwner.lifecycleScope.launch {
                            locator.repository.renamePlaylist(playlist.id, next)
                        }
                        dialog.dismiss()
                    }
                }
                dialog.show()
            }
            .addDivider()
            .addItem(R.string.action_delete, iconRes = R.drawable.ic_delete, destructive = true) {
                CairnAlertDialogBuilder(requireContext())
                    .setTitle("删除歌单")
                    .setMessage("确定删除「${playlist.name}」吗？")
                    .setPositiveButton(R.string.action_delete) { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch {
                            locator.repository.deletePlaylist(playlist.id)
                        }
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            }
            .show()
    }

    override fun onDestroyView() {
        CairnTheme.removeListener(themeListener)
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val PREFS_NAME = "cairn_prefs"
        const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_SCROLL_Y = "me_scroll_y"
    }
}
