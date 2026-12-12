package com.litho.cairn.ui.me

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.data.model.PluginPlaylist
import com.litho.cairn.databinding.FragmentMeBinding
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.ui.common.GroupAdapter
import com.litho.cairn.ui.common.GroupRow
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.settings.SettingsActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Me tab: vertical playlists list (favorites pinned at top, custom playlists below)
 * with persisted scroll position, plus a Settings entry anchored at the bottom when
 * content fits the screen or following after playlists when scrollable.
 */
class MeFragment : Fragment() {

    private var _binding: FragmentMeBinding? = null
    private val binding get() = _binding!!

    private var currentPlaylists: List<Playlist> = emptyList()
    private var currentOnlinePlaylists: List<PluginPlaylist> = emptyList()
    private var hasRestoredScroll = false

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

        binding.recyclerPlaylists.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerPlaylists.adapter = adapter

        binding.btnCreatePlaylist.setOnClickListener {
            TrackActionsHelper.showCreatePlaylistDialog(requireContext(), viewLifecycleOwner.lifecycleScope)
        }

        binding.cardOpenSettings.setOnClickListener {
            startActivity(Intent(requireContext(), SettingsActivity::class.java))
        }

        val onlineAdapter = GroupAdapter(
            artworkLoader = locator.artworkLoader,
            onClick = { row ->
                val pl = currentOnlinePlaylists.getOrNull(row.id.toIntOrNull() ?: -1) ?: return@GroupAdapter
                openOnlinePlaylist(pl, locator)
            },
            onMoreClick = { anchor, row ->
                val pl = currentOnlinePlaylists.getOrNull(row.id.toIntOrNull() ?: -1) ?: return@GroupAdapter
                showOnlinePlaylistMenu(anchor, pl, locator)
            }
        )
        binding.recyclerOnlinePlaylists.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerOnlinePlaylists.adapter = onlineAdapter

        binding.btnRefreshOnlinePlaylists.setOnClickListener {
            refreshOnlinePlaylists(locator, onlineAdapter, forceRefresh = true)
        }
        binding.btnImportOnlinePlaylist.setOnClickListener {
            showImportOnlinePlaylistDialog(locator)
        }

        if (locator.flavorCapabilities.isOnlineEnabled) {
            viewLifecycleOwner.lifecycleScope.launch {
                locator.flavorCapabilities.onlineSourceEngine.reloadPlugins()
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var lastOnlineSig: String? = null
                launch {
                    locator.repository.playlists.collect { playlists ->
                        currentPlaylists = playlists
                        binding.textPlaylistsHeader.text = "${getString(R.string.me_playlists)} (${playlists.size})"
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
                if (locator.flavorCapabilities.isOnlineEnabled) {
                    launch {
                        locator.flavorCapabilities.onlineSourceEngine.plugins.collect { plugins ->
                            val enabled = plugins.filter { it.enabled }
                            val hasPlaylists = enabled.any { it.capabilities.supportsUserPlaylists }
                            val hasImport = enabled.any { it.capabilities.supportsImportPlaylist }
                            binding.onlinePlaylistsSection.visibility =
                                if (hasPlaylists || hasImport) View.VISIBLE else View.GONE
                            binding.btnImportOnlinePlaylist.visibility =
                                if (hasImport) View.VISIBLE else View.GONE

                            val sig = enabled.joinToString("|") { "${it.id}:${it.updatedAt}" }
                            if (hasPlaylists) {
                                if (sig != lastOnlineSig) {
                                    lastOnlineSig = sig
                                    refreshOnlinePlaylists(locator, onlineAdapter, forceRefresh = false)
                                }
                            } else {
                                lastOnlineSig = sig
                                currentOnlinePlaylists = emptyList()
                                onlineAdapter.submitList(emptyList())
                                binding.textEmptyOnlinePlaylists.visibility = View.GONE
                            }
                        }
                    }
                }
            }
        }
    }

    private fun refreshOnlinePlaylists(
        locator: CairnServiceLocator,
        adapter: GroupAdapter,
        forceRefresh: Boolean
    ) {
        viewLifecycleOwner.lifecycleScope.launch {
            val playlists = runCatching {
                locator.flavorCapabilities.onlineSourceEngine.getUserPlaylists(forceRefresh = forceRefresh)
            }.getOrDefault(emptyList())
            if (_binding == null) return@launch
            currentOnlinePlaylists = playlists
            binding.textOnlinePlaylistsHeader.text = "在线歌单 (${playlists.size})"
            val rows = playlists.mapIndexed { idx, pl ->
                val countLabel = if (pl.trackCount > 0) "${pl.trackCount} 首" else "在线"
                val creatorPart = pl.creator?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                GroupRow(
                    id = idx.toString(),
                    title = pl.title,
                    subtitle = "${pl.pluginName} · $countLabel$creatorPart",
                    artworkUri = pl.coverUrl,
                    iconRes = R.drawable.ic_queue_music,
                    showMore = true
                )
            }
            adapter.submitList(rows)
            binding.textEmptyOnlinePlaylists.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        }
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
                    Toast.makeText(requireContext(), "该在线歌单暂无可加载曲目", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(requireContext(), pe.userMessage, Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                if (_binding != null) {
                    Toast.makeText(requireContext(), "加载歌单失败：${t.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showOnlinePlaylistMenu(anchor: View, playlist: PluginPlaylist, locator: CairnServiceLocator) {
        PopupMenu(requireContext(), anchor).apply {
            menu.add(0, 1, 0, "存为本地歌单")
            setOnMenuItemClickListener { item ->
                if (item.itemId == 1) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        val tracks = if (playlist.tracks.isNotEmpty()) {
                            playlist.tracks
                        } else {
                            runCatching {
                                locator.flavorCapabilities.onlineSourceEngine.getPlaylistDetail(playlist)
                            }.getOrDefault(emptyList())
                        }
                        if (_binding == null) return@launch
                        if (tracks.isEmpty()) {
                            Toast.makeText(requireContext(), "歌单内暂无可保存曲目", Toast.LENGTH_SHORT).show()
                        } else {
                            TrackActionsHelper.showSaveTracksAsPlaylistDialog(
                                context = requireContext(),
                                scope = viewLifecycleOwner.lifecycleScope,
                                defaultName = playlist.title,
                                tracks = tracks
                            )
                        }
                    }
                    true
                } else false
            }
            show()
        }
    }

    private fun showImportOnlinePlaylistDialog(locator: CairnServiceLocator) {
        val input = EditText(requireContext()).apply {
            hint = "粘贴在线歌单链接或歌单 ID"
            isSingleLine = true
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("导入在线歌单")
            .setView(input)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) return@setPositiveButton
                viewLifecycleOwner.lifecycleScope.launch {
                    val imported = locator.flavorCapabilities.onlineSourceEngine.importPlaylist(raw)
                    if (_binding == null) return@launch
                    if (imported == null) {
                        Toast.makeText(requireContext(), "未识别或无法导入该歌单", Toast.LENGTH_SHORT).show()
                    } else {
                        openOnlinePlaylist(imported, locator)
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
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
        PopupMenu(requireContext(), anchor).apply {
            menu.add(0, 1, 0, "重命名")
            menu.add(0, 2, 1, getString(R.string.action_delete))
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        val input = EditText(requireContext()).apply {
                            setText(playlist.name)
                            isSingleLine = true
                            val pad = (16 * resources.displayMetrics.density).toInt()
                            setPadding(pad, pad, pad, pad)
                        }
                        MaterialAlertDialogBuilder(requireContext())
                            .setTitle("重命名歌单")
                            .setView(input)
                            .setPositiveButton(R.string.action_confirm) { _, _ ->
                                val next = input.text.toString().trim()
                                if (next.isNotEmpty()) {
                                    viewLifecycleOwner.lifecycleScope.launch {
                                        locator.repository.renamePlaylist(playlist.id, next)
                                    }
                                }
                            }
                            .setNegativeButton(R.string.action_cancel, null)
                            .show()
                        true
                    }
                    2 -> {
                        MaterialAlertDialogBuilder(requireContext())
                            .setTitle("删除歌单")
                            .setMessage("确定删除「${playlist.name}」吗？")
                            .setPositiveButton(R.string.action_delete) { _, _ ->
                                viewLifecycleOwner.lifecycleScope.launch {
                                    locator.repository.deletePlaylist(playlist.id)
                                }
                            }
                            .setNegativeButton(R.string.action_cancel, null)
                            .show()
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val PREFS_NAME = "cairn_prefs"
        const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_SCROLL_Y = "me_scroll_y"
    }
}
