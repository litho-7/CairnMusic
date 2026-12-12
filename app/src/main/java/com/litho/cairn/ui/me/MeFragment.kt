package com.litho.cairn.ui.me

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.databinding.FragmentMeBinding
import com.litho.cairn.ui.common.GroupAdapter
import com.litho.cairn.ui.common.GroupRow
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.settings.SettingsActivity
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

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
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
        }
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
