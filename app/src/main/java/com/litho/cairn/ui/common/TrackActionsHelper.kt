package com.litho.cairn.ui.common

import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnBottomSheetDialog
import com.litho.cairn.theme.cairnThemed

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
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

object TrackActionsHelper {

    fun openPlayer(
        context: Context,
        sharedCoverView: View? = null
    ) {
        if (context is PlayerActivity) return
        openPlayerFromRect(context, CairnMotion.resolvePlayerOrigin(context, sharedCoverView))
    }

    fun openPlayerFromRect(
        context: Context,
        origin: Pair<Rect, View>? = null
    ) {
        if (context is PlayerActivity) return
        val intent = Intent(context, PlayerActivity::class.java)
        CairnMotion.startPlayerWithOrigin(
            context = context,
            intent = intent,
            origin = origin
        )
    }

    fun createOutlinedInputView(
        context: Context,
        hint: CharSequence,
        initialText: CharSequence? = null
    ): Pair<View, TextInputEditText> {
        val density = context.resources.displayMetrics.density
        val hPad = (24 * density).toInt()
        val topPad = (16 * density).toInt()
        val bottomPad = (8 * density).toInt()
        val container = FrameLayout(context).apply {
            setPadding(hPad, topPad, hPad, bottomPad)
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

    fun createOutlinedTextField(
        context: Context,
        hint: CharSequence,
        initialText: CharSequence? = null,
        singleLine: Boolean = true
    ): Pair<TextInputLayout, TextInputEditText> {
        val til = TextInputLayout(
            context,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            this.hint = hint
        }
        val editText = TextInputEditText(til.context).apply {
            isSingleLine = singleLine
            if (!singleLine) {
                filters = emptyArray()
            }
            if (!initialText.isNullOrEmpty()) {
                setText(initialText)
                setSelection(text?.length ?: 0)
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

    fun createOverflowMenu(context: Context, anchor: View): CairnOverflowMenu {
        return CairnOverflowMenu(context, anchor)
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

        createOverflowMenu(context, anchor).apply {
            addItem(R.string.action_play_next) {
                locator.playbackController.playNext(track)
                showScopedFeedback(context, feedbackHostView, "已加入下一首播放")
            }
            addItem(if (isFav) "取消喜欢" else "加入我喜欢") {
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
            }
            addItem(R.string.action_add_to_playlist) {
                showAddToPlaylistDialog(context, scope, track, feedbackHostView)
            }
            if (removablePlaylistId != null) {
                addItem(R.string.action_remove_from_playlist) {
                    scope.launch {
                        locator.repository.removeTrackFromPlaylist(removablePlaylistId, track.id)
                        onRemovedFromPlaylist?.invoke()
                        showScopedFeedback(context, feedbackHostView, "已从歌单移除")
                    }
                }
            }
            if (track.isLocal) {
                addItem(R.string.action_delete_track) {
                    showDeleteTrackConfirmDialog(
                        context = context,
                        scope = scope,
                        track = track,
                        feedbackHostView = feedbackHostView,
                        onDeleted = onRemovedFromPlaylist
                    )
                }
            }
            show()
        }
    }

    fun showDeleteTrackConfirmDialog(
        context: Context,
        scope: CoroutineScope,
        track: Track,
        feedbackHostView: View? = null,
        onDeleted: (() -> Unit)? = null
    ) {
        val locator = CairnServiceLocator.get(context)
        CairnAlertDialogBuilder(context)
            .setTitle(R.string.title_delete_track)
            .setMessage("将「${track.title}」移入回收站？歌曲会从曲库和当前队列中移除，可在「曲库扫描规则 → 回收站」中随时还原或彻底删除。")
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_move_to_trash) { _, _ ->
                locator.repository.moveTrackToTrash(track)
                locator.playbackController.removeTrackFromQueue(track.id)
                onDeleted?.invoke()
                showScopedFeedback(
                    context = context,
                    hostView = feedbackHostView,
                    message = "已将「${track.title}」移入回收站",
                    actionLabel = context.getString(R.string.action_undo),
                    onAction = {
                        scope.launch {
                            locator.repository.restoreTrackFromTrash(track.id)
                            locator.repository.scanLocalLibrary()
                        }
                    }
                )
            }
            .show()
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

        CairnAlertDialogBuilder(context)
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
        CairnAlertDialogBuilder(context)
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
        showPlayAll: Boolean = true,
        onPlayAll: ((List<Track>, Int) -> Unit)? = null
    ) {
        val locator = CairnServiceLocator.get(context)
        val dialog = CairnBottomSheetDialog(context).cairnThemed()
        val binding = SheetTrackListBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)

        var currentTracks = tracks
        binding.sheetTitle.text = "$title (${tracks.size})"

        lateinit var adapter: TrackAdapter
        adapter = TrackAdapter(
            artworkLoader = locator.artworkLoader,
            onTrackClick = { track, index, coverView ->
                val origin = CairnMotion.resolvePlayerOrigin(context, coverView)
                if (onPlayAll != null) {
                    onPlayAll(currentTracks, index)
                    if (context is PlayerActivity) {
                        dialog.dismiss()
                    } else {
                        openPlayerFromRect(context = context, origin = origin)
                        CairnMotion.registerOriginDialog(dialog)
                    }
                } else if (track.isLocal) {
                    locator.playbackController.playTracks(currentTracks, index)
                    openPlayerFromRect(context = context, origin = origin)
                    CairnMotion.registerOriginDialog(dialog)
                } else {
                    val alreadyResolving = locator.playbackController.state.value.resolvingTrack?.id == track.id
                    if (alreadyResolving) {
                        openPlayerFromRect(context = context, origin = origin)
                        CairnMotion.registerOriginDialog(dialog)
                    } else {
                        locator.playbackController.playTracks(currentTracks, index) {
                            if (dialog.isShowing) dialog.dismiss()
                        }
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
                    if (!showPlayAll || state.isResolving || currentTracks.isEmpty()) View.GONE else View.VISIBLE
                state.lastError?.let { error ->
                    CairnFeedback.showOnView(binding.root, error, longDuration = true)
                    locator.playbackController.clearError()
                }
            }
        }
        dialog.setOnDismissListener { observerJob.cancel() }

        binding.sheetRecyclerView.layoutManager = LinearLayoutManager(context)
        (binding.sheetRecyclerView.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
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
            if (!showPlayAll || currentTracks.isEmpty() || locator.playbackController.state.value.isResolving) {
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
        CairnAlertDialogBuilder(context)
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

    fun showTrashDialog(
        context: Context,
        scope: CoroutineScope,
        hasAudioPermission: () -> Boolean,
        onChanged: (() -> Unit)? = null
    ) {
        val locator = CairnServiceLocator.get(context)
        val items = locator.trashManager.items.value
        if (items.isEmpty()) {
            CairnAlertDialogBuilder(context)
                .setTitle(R.string.title_trash_bin)
                .setMessage("回收站是空的。")
                .setPositiveButton(R.string.action_confirm, null)
                .show()
            return
        }
        val labels = items.map { "${it.title}\n${it.artist} · ${it.album}" }.toTypedArray()
        CairnAlertDialogBuilder(context)
            .setTitle("${context.getString(R.string.title_trash_bin)}（${items.size}）")
            .setItems(labels) { _, which ->
                val target = items.getOrNull(which) ?: return@setItems
                val actions = arrayOf("还原到曲库", "彻底删除本地文件")
                CairnAlertDialogBuilder(context)
                    .setTitle(target.title)
                    .setItems(actions) { _, actIdx ->
                        if (actIdx == 0) {
                            scope.launch {
                                locator.repository.restoreTrackFromTrash(target.id)
                                if (hasAudioPermission()) locator.repository.scanLocalLibrary()
                                onChanged?.invoke()
                                CairnFeedback.show(context, "已还原「${target.title}」")
                            }
                        } else {
                            scope.launch {
                                val deletedFile = permanentlyDeleteLocalFile(context, target.contentUri, target.filePath)
                                locator.trashManager.removeRecord(target.id)
                                if (hasAudioPermission()) locator.repository.scanLocalLibrary()
                                onChanged?.invoke()
                                CairnFeedback.show(
                                    context,
                                    if (deletedFile) "已彻底删除「${target.title}」" else "已移除回收站记录（系统未允许直接删除文件）"
                                )
                            }
                        }
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            }
            .setNeutralButton("全部还原") { _, _ ->
                scope.launch {
                    val count = locator.repository.restoreAllFromTrash()
                    if (hasAudioPermission()) locator.repository.scanLocalLibrary()
                    onChanged?.invoke()
                    CairnFeedback.show(context, "已还原 $count 首歌曲")
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private suspend fun permanentlyDeleteLocalFile(
        context: Context,
        contentUri: String?,
        filePath: String?
    ): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (!contentUri.isNullOrBlank()) {
            val rows = runCatching {
                context.contentResolver.delete(android.net.Uri.parse(contentUri), null, null)
            }.getOrDefault(0)
            if (rows > 0) return@withContext true
        }
        if (!filePath.isNullOrBlank()) {
            val f = java.io.File(filePath)
            if (f.exists() && runCatching { f.delete() }.getOrDefault(false)) {
                return@withContext true
            }
        }
        false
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
