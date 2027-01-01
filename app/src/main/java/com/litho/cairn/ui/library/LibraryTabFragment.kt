package com.litho.cairn.ui.library

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.FragmentSimpleListBinding
import com.litho.cairn.ui.common.GroupAdapter
import com.litho.cairn.ui.common.GroupRow
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.TrackAdapter
import kotlinx.coroutines.launch

/**
 * Displays one of the four local library dimensions:
 * Songs (0), Albums (1), Artists (2), or Folders (3).
 */
class LibraryTabFragment : Fragment() {

    private var _binding: FragmentSimpleListBinding? = null
    private val binding get() = _binding!!

    private val tabType: Int by lazy { requireArguments().getInt(ARG_TAB_TYPE, TYPE_SONGS) }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSimpleListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val locator = CairnServiceLocator.get(requireContext())
        binding.recyclerView.layoutManager = GridLayoutManager(
            requireContext(), resources.getInteger(R.integer.library_columns)
        )
        (binding.recyclerView.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.recyclerView.setHasFixedSize(true)

        when (tabType) {
            TYPE_SONGS -> bindSongs(locator)
            TYPE_ALBUMS -> bindAlbums(locator)
            TYPE_ARTISTS -> bindArtists(locator)
            TYPE_FOLDERS -> bindFolders(locator)
        }
    }

    private fun bindSongs(locator: CairnServiceLocator) {
        val adapter = TrackAdapter(
            surface = TrackAdapter.Surface.LIBRARY,
            onlineEnabled = locator.flavorCapabilities.isOnlineEnabled,
            artworkLoader = locator.artworkLoader,
            onTrackClick = { _, index, coverView ->
                val tracks = locator.repository.localTracks.value
                locator.playbackController.playTracks(tracks, index)
                TrackActionsHelper.openPlayer(requireContext(), coverView)
            },
            onTrackMoreClick = { anchor, track ->
                TrackActionsHelper.showTrackOverflowMenu(
                    context = requireContext(),
                    anchor = anchor,
                    scope = viewLifecycleOwner.lifecycleScope,
                    track = track
                )
            }
        )
        binding.recyclerView.adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.repository.localTracks.collect { tracks ->
                        adapter.submitList(tracks)
                        binding.emptyText.visibility = if (tracks.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    locator.playbackController.state.collect { state ->
                        adapter.setActiveTrackId(state.currentTrack?.id)
                    }
                }
            }
        }
    }

    private fun bindAlbums(locator: CairnServiceLocator) {
        val adapter = GroupAdapter(
            artworkLoader = locator.artworkLoader,
            onClick = { row ->
                val albumId = row.id.toLongOrNull() ?: return@GroupAdapter
                val tracks = locator.repository.getTracksByAlbum(albumId)
                TrackActionsHelper.showTrackListSheet(
                    context = requireContext(),
                    scope = viewLifecycleOwner.lifecycleScope,
                    title = row.title,
                    tracks = tracks
                )
            }
        )
        binding.recyclerView.adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                locator.repository.albums.collect { albums ->
                    val rows = albums.map { album ->
                        GroupRow(
                            id = album.albumId.toString(),
                            title = album.name,
                            subtitle = "${album.artist} · ${album.trackCount} 首",
                            artworkUri = album.artworkUri,
                            iconRes = R.drawable.ic_album_placeholder,
                            tintIcon = false
                        )
                    }
                    adapter.submitList(rows)
                    binding.emptyText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun bindArtists(locator: CairnServiceLocator) {
        val adapter = GroupAdapter(
            artworkLoader = locator.artworkLoader,
            onClick = { row ->
                val tracks = locator.repository.getTracksByArtist(row.title)
                TrackActionsHelper.showTrackListSheet(
                    context = requireContext(),
                    scope = viewLifecycleOwner.lifecycleScope,
                    title = row.title,
                    tracks = tracks
                )
            }
        )
        binding.recyclerView.adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                locator.repository.artists.collect { artists ->
                    val rows = artists.map { artist ->
                        GroupRow(
                            id = artist.name,
                            title = artist.name,
                            subtitle = "${artist.albumCount} 张专辑 · ${artist.trackCount} 首歌曲",
                            iconRes = R.drawable.ic_person
                        )
                    }
                    adapter.submitList(rows)
                    binding.emptyText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun bindFolders(locator: CairnServiceLocator) {
        val adapter = GroupAdapter(
            artworkLoader = locator.artworkLoader,
            onClick = { row ->
                val tracks = locator.repository.getTracksByFolder(row.id)
                TrackActionsHelper.showTrackListSheet(
                    context = requireContext(),
                    scope = viewLifecycleOwner.lifecycleScope,
                    title = row.title,
                    tracks = tracks
                )
            }
        )
        binding.recyclerView.adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                locator.repository.folders.collect { folders ->
                    val rows = folders.map { folder ->
                        GroupRow(
                            id = folder.path,
                            title = folder.displayName,
                            subtitle = "${folder.trackCount} 首 · ${folder.path}",
                            iconRes = R.drawable.ic_folder
                        )
                    }
                    adapter.submitList(rows)
                    binding.emptyText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_TAB_TYPE = "tab_type"
        const val TYPE_SONGS = 0
        const val TYPE_ALBUMS = 1
        const val TYPE_ARTISTS = 2
        const val TYPE_FOLDERS = 3

        fun newInstance(type: Int): LibraryTabFragment = LibraryTabFragment().apply {
            arguments = bundleOf(ARG_TAB_TYPE to type)
        }
    }
}
