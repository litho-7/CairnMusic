package com.litho.cairn.ui.playlists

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
import com.litho.cairn.databinding.FragmentPlaylistsBinding
import com.litho.cairn.ui.common.GroupAdapter
import com.litho.cairn.ui.common.GroupRow
import com.litho.cairn.ui.common.TrackActionsHelper
import kotlinx.coroutines.launch

/**
 * Unified Playlists screen: seamlessly stores & plays both local files and online plugin tracks.
 */
class PlaylistsFragment : Fragment() {

    private var _binding: FragmentPlaylistsBinding? = null
    private val binding get() = _binding!!

    private var currentPlaylists: List<Playlist> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPlaylistsBinding.inflate(inflater, container, false)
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

        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter

        binding.fabCreatePlaylist.setOnClickListener {
            TrackActionsHelper.showCreatePlaylistDialog(requireContext(), viewLifecycleOwner.lifecycleScope)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                locator.repository.playlists.collect { playlists ->
                    currentPlaylists = playlists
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
                }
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
                        viewLifecycleOwner.lifecycleScope.launch {
                            locator.repository.deletePlaylist(playlist.id)
                        }
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
