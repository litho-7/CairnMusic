package com.litho.cairn.ui.common

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.widget.PopupMenu
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.SheetTrackListBinding
import com.litho.cairn.ui.player.PlayerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Shared MD2 interaction helpers for tracks, playlist picker dialogs, outlined text inputs,
 * and detail bottom sheets.
 */
object TrackActionsHelper {

    fun openPlayer(
        context: Context,
        sharedCoverView: View? = null,
        openedTrackId: String? = null,
        alwaysReturnToOrigin: Boolean = false,
        allowHeroReturn: Boolean = true
    ) {
        if (context is PlayerActivity) return
        val rect = CairnMotion.captureScreenRect(sharedCoverView)
        openPlayerFromRect(
            context = context,
            originRect = rect,
            openedTrackId = openedTrackId,
            alwaysReturnToOrigin = alwaysReturnToOrigin,
            allowHeroReturn = allowHeroReturn
        )
    }

    fun openPlayerFromRect(
        context: Context,
        originRect: Rect? = null,
        openedTrackId: String? = null,
        alwaysReturnToOrigin: Boolean = false,
        allowHeroReturn: Boolean = true
    ) {
        if (context is PlayerActivity) return
        val intent = Intent(context, PlayerActivity::class.java)
        CairnMotion.startPlayerWithOrigin(
            context = context,
            intent = intent,
            originRect = originRect,
            openedTrackId = openedTrackId,
            alwaysReturnToOrigin = alwaysReturnToOrigin,
            allowHeroReturn = allowHeroReturn
        )
    }

    /**
     * Builds an MD2 Outlined TextInputLayout + TextInputEditText wrapped with standard 24dp
     * dialog horizontal padding.
     */
    fun createOutlinedInputView(
        context: Context,
        hint: CharSequence,
        initialText: CharSequence? = null
    ): Pair<View, TextInputEditText> {
        val density = context.resources.displayMetrics.density
        val hPad = (24 * density).toInt()
        val topPad = (12 * density).toInt()
        val container = FrameLayout(context).apply {
            setPadding(hPad, topPad, hPad, 0)
        }
        val (til, editText) = createOutlinedTextField(context, hint, initialText)
        container.addView(
            til,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        return container to editText
    }

    /**
     * Builds a standalone MD2 Outlined TextInputLayout + TextInputEditText for multi-field dialogs.
     */
    fun createOutlinedTextField(
        context: Context,
        hint: CharSequence,
        initialText: CharSequence? = null
    ): Pair<TextInputLayout, TextInputEditText> {
        val themed = ContextThemeWrapper(
            context,
            com.google.android.material.R.style.Widget_MaterialComponents_TextInputLayout_OutlinedBox
        )
        val til = TextInputLayout(themed).apply {
            this.hint = hint
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        }
        val editText = TextInputEditText(til.context).apply {
            isSingleLine = true
            if (!initialText.isNullOrEmpty()) {
                setText(initialText)
                setSelection(initialText.length)
            }
        }
        til.addView(
            editText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        return til to editText
    }

    fun showTrackOverflowMenu(
        context: Context,
        anchor: View,
        scope: CoroutineScope,
        track: Track,
        removablePlaylistId: Long? = null,
        feedbackHostView: View? = null,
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
                        showScopedFeedback(context, feedbackHostView, "已加入下一首播放")
                        true
                    }
                    2 -> {
                        scope.launch {
                            val nowFav = locator.repository.toggleFavorite(track)
                            showScopedFeedback(
                                context = context,
                                hostView = feedbackHostView,
                                message = if (nowFav) "已添加到我喜欢的音乐" else "已取消喜欢",
                                actionLabel = if (!nowFav) context.getString(R.string.action_undo) else null,
                                onAction = if (!nowFav) {
                                    {
                                        scope.launch { locator.repository.toggleFavorite(track) }
                                    }
                                } else null
                            )
                        }
                        true
                    }
                    3 -> {
                        showAddToPlaylistDialog(context, scope, track, feedbackHostView)
                        true
                    }
                    4 -> {
                        if (removablePlaylistId != null) {
                            scope.launch {
                                locator.repository.removeTrackFromPlaylist(removablePlaylistId, track.id)
                                onRemovedFromPlaylist?.invoke()
                                showScopedFeedback(context, feedbackHostView, "已从歌单移除")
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

    fun showAddToPlaylistDialog(
        context: Context,
        scope: CoroutineScope,
        track: Track,
        feedbackHostView: View? = null
    ) {
        val locator = CairnServiceLocator.get(context)
        val playlists = locator.repository.playlists.value
        val names = playlists.map { it.name }.toTypedArray()

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.action_add_to_playlist)
            .setItems(names) { _, which ->
                val target = playlists[which]
                scope.launch {
                    locator.repository.addTrackToPlaylist(target.id, track)
                    showScopedFeedback(context, feedbackHostView, "已加入「${target.name}」")
                }
            }
            .setNeutralButton(R.string.action_create_playlist) { _, _ ->
                showCreatePlaylistDialog(context, scope) { newId ->
                    scope.launch {
                        locator.repository.addTrackToPlaylist(newId, track)
                        showScopedFeedback(context, feedbackHostView, "已加入新歌单")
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
        val (container, input) = createOutlinedInputView(context, "输入歌单名称")
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.action_create_playlist)
            .setView(container)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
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
            onTrackClick = { track, index, coverView ->
                val originRect = CairnMotion.captureScreenRect(coverView)
                if (onPlayAll != null) {
                    onPlayAll(currentTracks, index)
                    dialog.dismiss()
                    openPlayerFromRect(
                        context = context,
                        originRect = originRect,
                        openedTrackId = track.id,
                        allowHeroReturn = false
                    )
                } else if (track.isLocal) {
                    locator.playbackController.playTracks(currentTracks, index)
                    dialog.dismiss()
                    openPlayerFromRect(
                        context = context,
                        originRect = originRect,
                        openedTrackId = track.id,
                        allowHeroReturn = false
                    )
                } else {
                    locator.playbackController.playTracks(currentTracks, index) {
                        if (dialog.isShowing) dialog.dismiss()
                    }
                }
            },
            onTrackMoreClick = { anchor, track ->
                showTrackOverflowMenu(
                    context = context,
                    anchor = anchor,
                    scope = scope,
                    track = track,
                    removablePlaylistId = playlistId,
                    feedbackHostView = binding.root,
                    onRemovedFromPlaylist = {
                        currentTracks = currentTracks.filterNot { it.id == track.id }
                        adapter.submitList(currentTracks)
                        binding.sheetTitle.text = "$title (${currentTracks.size})"
                        binding.sheetEmpty.visibility = if (currentTracks.isEmpty()) View.VISIBLE else View.GONE
                    }
                )
            },
            onCancelResolving = {
                locator.playbackController.cancelResolving()
            }
        )
        adapter.setActiveTrackId(locator.playbackController.state.value.currentTrack?.id)
        adapter.setResolvingTrackId(locator.playbackController.state.value.resolvingTrack?.id)

        binding.btnCancelResolve.setOnClickListener {
            locator.playbackController.cancelResolving()
        }

        val observerJob = scope.launch {
            locator.playbackController.state.collect { state ->
                adapter.setActiveTrackId(state.currentTrack?.id)
                adapter.setResolvingTrackId(state.resolvingTrack?.id)
                binding.sheetResolvingProgress.visibility =
                    if (state.isResolving) View.VISIBLE else View.GONE
                binding.btnCancelResolve.visibility =
                    if (state.isResolving) View.VISIBLE else View.GONE
                binding.btnPlayAll.visibility =
                    if (state.isResolving || currentTracks.isEmpty()) View.GONE else View.VISIBLE
                state.lastError?.let { error ->
                    CairnFeedback.showOnView(binding.root, error, longDuration = true)
                    locator.playbackController.clearError()
                }
            }
        }
        dialog.setOnDismissListener { observerJob.cancel() }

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
            showSaveTracksAsPlaylistDialog(context, scope, title, currentTracks, binding.root)
        }

        binding.btnPlayAll.visibility =
            if (currentTracks.isEmpty() || locator.playbackController.state.value.isResolving) {
                View.GONE
            } else {
                View.VISIBLE
            }
        binding.btnPlayAll.setOnClickListener {
            if (currentTracks.isNotEmpty()) {
                val first = currentTracks.first()
                if (onPlayAll != null) {
                    onPlayAll(currentTracks, 0)
                    dialog.dismiss()
                    openPlayer(context)
                } else if (first.isLocal) {
                    locator.playbackController.playTracks(currentTracks, 0)
                    dialog.dismiss()
                    openPlayer(context)
                } else {
                    locator.playbackController.playTracks(currentTracks, 0) {
                        if (dialog.isShowing) dialog.dismiss()
                    }
                }
            }
        }

        dialog.show()
    }

    fun showSaveTracksAsPlaylistDialog(
        context: Context,
        scope: CoroutineScope,
        defaultName: String,
        tracks: List<Track>,
        feedbackHostView: View? = null
    ) {
        if (tracks.isEmpty()) return
        val locator = CairnServiceLocator.get(context)
        val (container, input) = createOutlinedInputView(
            context = context,
            hint = "输入本地歌单名称",
            initialText = defaultName
        )
        MaterialAlertDialogBuilder(context)
            .setTitle("存为本地歌单")
            .setView(container)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty().ifEmpty { defaultName }
                scope.launch {
                    locator.repository.saveAsLocalPlaylist(name, tracks)
                    showScopedFeedback(context, feedbackHostView, "已保存「${name}」(${tracks.size} 首)")
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showScopedFeedback(
        context: Context,
        hostView: View?,
        message: CharSequence,
        actionLabel: CharSequence? = null,
        onAction: (() -> Unit)? = null
    ) {
        if (hostView != null && hostView.isAttachedToWindow) {
            CairnFeedback.showOnView(
                hostView = hostView,
                message = message,
                actionLabel = actionLabel,
                onAction = onAction
            )
        } else {
            CairnFeedback.show(
                context = context,
                message = message,
                actionLabel = actionLabel,
                onAction = onAction
            )
        }
    }
}
