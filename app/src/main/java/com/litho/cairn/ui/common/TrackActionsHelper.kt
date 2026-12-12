package com.litho.cairn.ui.common

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.SheetTrackListBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Shared MD2 interaction helpers for tracks, playlist picker dialogs, and detail bottom sheets.
 */
object TrackActionsHelper {

    fun showTrackOverflowMenu(
        context: Context,
        anchor: View,
        scope: CoroutineScope,
        track: Track,
        removablePlaylistId: Long? = null,
        onRemovedFromPlaylist: (() -> Unit)? = null
    ) {
        val locator = CairnServiceLocator.get(context)
        val isFav = locator.repository.favoriteIds.value.contains(track.id)

        PopupMenu(context, anchor).apply {
            menu.add(0, 1, 0, context.getString(R.string.action_play_next))
            menu.add(0, 2, 1, if (isFav) "取消喜欢" else "加入我喜欢")
            menu.add(0, 3, 2, context.getString(R.string.action_add_to_playlist))
            if (removablePlaylistId != null) {
                menu.add(0, 4, 3, context.getString(R.string.action_remove_from_playlist))
            }
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        locator.playbackController.playNext(track)
                        Toast.makeText(context, "已加入下一首播放", Toast.LENGTH_SHORT).show()
                        true
                    }
                    2 -> {
                        scope.launch {
                            val nowFav = locator.repository.toggleFavorite(track)
                            Toast.makeText(
                                context,
                                if (nowFav) "已添加到我喜欢的音乐" else "已取消喜欢",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        true
                    }
                    3 -> {
                        showAddToPlaylistDialog(context, scope, track)
                        true
                    }
                    4 -> {
                        if (removablePlaylistId != null) {
                            scope.launch {
                                locator.repository.removeTrackFromPlaylist(removablePlaylistId, track.id)
                                onRemovedFromPlaylist?.invoke()
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    fun showAddToPlaylistDialog(context: Context, scope: CoroutineScope, track: Track) {
        val locator = CairnServiceLocator.get(context)
        val playlists = locator.repository.playlists.value
        val names = playlists.map { it.name }.toTypedArray()

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.action_add_to_playlist)
            .setItems(names) { _, which ->
                val target = playlists[which]
                scope.launch {
                    locator.repository.addTrackToPlaylist(target.id, track)
                    Toast.makeText(context, "已加入「${target.name}」", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton(R.string.action_create_playlist) { _, _ ->
                showCreatePlaylistDialog(context, scope) { newId ->
                    scope.launch {
                        locator.repository.addTrackToPlaylist(newId, track)
                        Toast.makeText(context, "已加入新歌单", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    fun showCreatePlaylistDialog(
        context: Context,
        scope: CoroutineScope,
        onCreated: ((Long) -> Unit)? = null
    ) {
        val locator = CairnServiceLocator.get(context)
        val input = EditText(context).apply {
            hint = "输入歌单名称"
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            isSingleLine = true
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.action_create_playlist)
            .setView(input)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    scope.launch {
                        val id = locator.repository.createPlaylist(name)
                        onCreated?.invoke(id)
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    fun showTrackListSheet(
        context: Context,
        scope: CoroutineScope,
        title: String,
        tracks: List<Track>,
        playlistId: Long? = null,
        allowSaveAsLocalPlaylist: Boolean = false,
        onPlayAll: ((List<Track>, Int) -> Unit)? = null
    ) {
        val locator = CairnServiceLocator.get(context)
        val dialog = BottomSheetDialog(context)
        val binding = SheetTrackListBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)

        var currentTracks = tracks
        binding.sheetTitle.text = "$title (${tracks.size})"

        lateinit var adapter: TrackAdapter
        adapter = TrackAdapter(
            artworkLoader = locator.artworkLoader,
            onTrackClick = { _, index ->
                if (onPlayAll != null) {
                    onPlayAll(currentTracks, index)
                } else {
                    locator.playbackController.playTracks(currentTracks, index)
                }
                dialog.dismiss()
            },
            onTrackMoreClick = { anchor, track ->
                showTrackOverflowMenu(
                    context = context,
                    anchor = anchor,
                    scope = scope,
                    track = track,
                    removablePlaylistId = playlistId,
                    onRemovedFromPlaylist = {
                        currentTracks = currentTracks.filterNot { it.id == track.id }
                        adapter.submitList(currentTracks)
                        binding.sheetTitle.text = "$title (${currentTracks.size})"
                        binding.sheetEmpty.visibility = if (currentTracks.isEmpty()) View.VISIBLE else View.GONE
                    }
                )
            }
        )
        adapter.setActiveTrackId(locator.playbackController.state.value.currentTrack?.id)

        binding.sheetRecyclerView.layoutManager = LinearLayoutManager(context)
        binding.sheetRecyclerView.adapter = adapter
        adapter.submitList(currentTracks)
        binding.sheetEmpty.visibility = if (currentTracks.isEmpty()) View.VISIBLE else View.GONE

        binding.btnSaveAsPlaylist.visibility =
            if (allowSaveAsLocalPlaylist && playlistId == null && currentTracks.isNotEmpty()) {
                View.VISIBLE
            } else {
                View.GONE
            }
        binding.btnSaveAsPlaylist.setOnClickListener {
            showSaveTracksAsPlaylistDialog(context, scope, title, currentTracks)
        }

        binding.btnPlayAll.visibility = if (currentTracks.isEmpty()) View.GONE else View.VISIBLE
        binding.btnPlayAll.setOnClickListener {
            if (currentTracks.isNotEmpty()) {
                if (onPlayAll != null) {
                    onPlayAll(currentTracks, 0)
                } else {
                    locator.playbackController.playTracks(currentTracks, 0)
                }
                dialog.dismiss()
            }
        }

        dialog.show()
    }

    fun showSaveTracksAsPlaylistDialog(
        context: Context,
        scope: CoroutineScope,
        defaultName: String,
        tracks: List<Track>
    ) {
        if (tracks.isEmpty()) return
        val locator = CairnServiceLocator.get(context)
        val input = EditText(context).apply {
            setText(defaultName)
            hint = "输入本地歌单名称"
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            isSingleLine = true
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("存为本地歌单")
            .setView(input)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val name = input.text.toString().trim().ifEmpty { defaultName }
                scope.launch {
                    locator.repository.saveAsLocalPlaylist(name, tracks)
                    Toast.makeText(context, "已保存「${name}」(${tracks.size} 首)", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }
}
