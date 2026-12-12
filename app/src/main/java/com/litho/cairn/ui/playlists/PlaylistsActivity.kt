package com.litho.cairn.ui.playlists

import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.databinding.ActivityPlaylistsBinding
import com.litho.cairn.ui.common.GroupAdapter
import com.litho.cairn.ui.common.GroupRow
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.me.MeFragment
import kotlinx.coroutines.launch

/**
 * Full playlists list screen opened from the Me tab, remembering its last scroll position.
 */
class PlaylistsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlaylistsBinding
    private lateinit var layoutManager: LinearLayoutManager
    private var currentPlaylists: List<Playlist> = emptyList()
    private var hasRestoredScroll = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        binding = ActivityPlaylistsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootPlaylists) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.recyclerView.updatePadding(bottom = bars.bottom + dpToPx(88))
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        val locator = CairnServiceLocator.get(this)

        val adapter = GroupAdapter(
            artworkLoader = locator.artworkLoader,
            onClick = { row ->
                val playlistId = row.id.toLongOrNull() ?: return@GroupAdapter
                lifecycleScope.launch {
                    val tracks = locator.repository.getTracksInPlaylist(playlistId)
                    TrackActionsHelper.showTrackListSheet(
                        context = this@PlaylistsActivity,
                        scope = lifecycleScope,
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

        layoutManager = LinearLayoutManager(this)
        binding.recyclerView.layoutManager = layoutManager
        binding.recyclerView.adapter = adapter

        binding.fabCreatePlaylist.setOnClickListener {
            TrackActionsHelper.showCreatePlaylistDialog(this, lifecycleScope)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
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
        if (!::layoutManager.isInitialized) return
        val firstPos = layoutManager.findFirstVisibleItemPosition()
        if (firstPos == RecyclerView.NO_POSITION) return
        val firstView = layoutManager.findViewByPosition(firstPos)
        val offset = firstView?.top ?: 0
        getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SCROLL_POS, firstPos)
            .putInt(KEY_SCROLL_OFFSET, offset)
            .apply()
    }

    private fun restoreScrollPosition() {
        val prefs = getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val pos = prefs.getInt(KEY_SCROLL_POS, 0)
        val offset = prefs.getInt(KEY_SCROLL_OFFSET, 0)
        if (pos > 0 || offset != 0) {
            binding.recyclerView.post {
                layoutManager.scrollToPositionWithOffset(pos, offset)
            }
        }
    }

    private fun showPlaylistMenu(anchor: View, playlist: Playlist, locator: CairnServiceLocator) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "重命名")
            menu.add(0, 2, 1, getString(R.string.action_delete))
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        val input = EditText(this@PlaylistsActivity).apply {
                            setText(playlist.name)
                            isSingleLine = true
                            val pad = dpToPx(16)
                            setPadding(pad, pad, pad, pad)
                        }
                        MaterialAlertDialogBuilder(this@PlaylistsActivity)
                            .setTitle("重命名歌单")
                            .setView(input)
                            .setPositiveButton(R.string.action_confirm) { _, _ ->
                                val next = input.text.toString().trim()
                                if (next.isNotEmpty()) {
                                    lifecycleScope.launch {
                                        locator.repository.renamePlaylist(playlist.id, next)
                                    }
                                }
                            }
                            .setNegativeButton(R.string.action_cancel, null)
                            .show()
                        true
                    }
                    2 -> {
                        MaterialAlertDialogBuilder(this@PlaylistsActivity)
                            .setTitle("删除歌单")
                            .setMessage("确定删除「${playlist.name}」吗？")
                            .setPositiveButton(R.string.action_delete) { _, _ ->
                                lifecycleScope.launch {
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

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    companion object {
        private const val KEY_SCROLL_POS = "playlists_scroll_pos"
        private const val KEY_SCROLL_OFFSET = "playlists_scroll_offset"
    }
}
