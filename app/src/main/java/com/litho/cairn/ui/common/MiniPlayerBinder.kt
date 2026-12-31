package com.litho.cairn.ui.common

import android.content.Context
import android.view.View
import androidx.core.content.ContextCompat
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.isPairedOnlineLocal
import com.litho.cairn.data.local.resolvedOnlinePlatformCode
import com.litho.cairn.data.local.usesOnlinePlaybackStyle
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.databinding.ViewMiniPlayerBinding
import com.litho.cairn.player.PlaybackUiState

/**
 * Shared MD2 persistent mini-player controller for binding transport actions
 * and rendering [PlaybackUiState] across Activities.
 */
class MiniPlayerBinder(
    private val context: Context,
    private val binding: ViewMiniPlayerBinding,
    private val locator: CairnServiceLocator,
    private val onVisibilityCommitted: (() -> Unit)? = null
) {
    private var lastCoverTrackId: String? = null
    private var hasRenderedOnce = false
    private var isBarVisibleState: Boolean? = null

    private fun updateBarVisibility(visible: Boolean) {
        if (isBarVisibleState == visible) return
        isBarVisibleState = visible
        CairnMotion.setBottomBarVisible(
            binding.miniPlayerCard,
            visible = visible,
            animate = hasRenderedOnce,
            onVisibilityCommitted = onVisibilityCommitted
        )
    }

    fun bindControls() {
        binding.miniPlayerCard.setOnClickListener {
            val state = locator.playbackController.state.value
            if (state.displayTrack != null) {
                TrackActionsHelper.openPlayer(
                    context = context,
                    sharedCoverView = binding.miniCover
                )
            }
        }
        CairnMotion.attachPressScale(binding.btnMiniPlayPause, 0.90f)
        CairnMotion.attachPressScale(binding.btnMiniNext, 0.90f)
        binding.btnMiniPlayPause.setOnClickListener {
            locator.playbackController.togglePlayPause()
        }
        binding.btnMiniNext.setOnClickListener {
            locator.playbackController.skipToNext()
        }
        binding.btnMiniCancelResolve.setOnClickListener {
            locator.playbackController.cancelResolving()
        }
    }

    /**
     * Renders [state] into the mini-player view and returns true if visibility changed.
     */
    fun render(state: PlaybackUiState): Boolean {
        state.lastError?.let { error ->
            CairnFeedback.show(context, error, longDuration = true)
            locator.playbackController.clearError()
        }

        val resolving = state.resolvingTrack
        val wasVisible = isBarVisibleState == true
        if (resolving != null) {
            updateBarVisibility(visible = true)
            binding.miniTitle.text = resolving.title
            binding.miniSubtitle.text = if (state.resolvingPlayWhenReady) {
                "正在解析链接 · ${resolving.artist}"
            } else {
                "正在解析（加载后暂停） · ${resolving.artist}"
            }
            binding.miniSubtitle.setTextColor(CairnTheme.color(context, R.color.cairn_secondary_text))
            binding.miniResolvingProgress.visibility = View.VISIBLE
            binding.miniResolvingProgress.setIndicatorColor(CairnTheme.color(context, R.color.cairn_secondary))
            binding.btnMiniPlayPause.visibility = View.VISIBLE
            binding.btnMiniPlayPause.setImageResource(
                if (state.isPlayIntended) R.drawable.ic_pause else R.drawable.ic_play
            )
            binding.btnMiniNext.visibility = View.GONE
            binding.btnMiniCancelResolve.visibility = View.VISIBLE
            setProgressIndeterminate(true)

            if (resolving.id != lastCoverTrackId) {
                val animateSwap = lastCoverTrackId != null
                lastCoverTrackId = resolving.id
                locator.artworkLoader.loadInto(
                    imageView = binding.miniCover,
                    track = resolving,
                    sizePx = 128,
                    clearOnPendingLoad = false,
                    onBitmapLoaded = { CairnTheme.onCoverBitmap(it, trackId = resolving.id, fromPlayer = false) }
                )
                if (animateSwap) CairnMotion.pulseContentCrossfade(binding.miniCover)
            }
            hasRenderedOnce = true
            return !wasVisible
        }

        binding.btnMiniCancelResolve.visibility = View.GONE
        binding.btnMiniPlayPause.visibility = View.VISIBLE
        binding.btnMiniNext.visibility = View.VISIBLE
        binding.btnMiniNext.isEnabled = true
        binding.btnMiniNext.alpha = 1f

        val track = state.currentTrack
        if (track == null) {
            binding.miniResolvingProgress.visibility = View.GONE
            setProgressIndeterminate(false)
            updateBarVisibility(visible = false)
            hasRenderedOnce = true
            return wasVisible
        }

        updateBarVisibility(visible = true)
        binding.miniTitle.text = track.title
        if (state.isBuffering) {
            binding.miniResolvingProgress.visibility = View.VISIBLE
            binding.miniResolvingProgress.setIndicatorColor(CairnTheme.color(context, R.color.cairn_secondary))
            binding.miniSubtitle.text = if (state.playWhenReady) {
                "正在缓冲 · ${track.artist}"
            } else {
                "正在缓冲（加载后暂停） · ${track.artist}"
            }
            binding.miniSubtitle.setTextColor(CairnTheme.color(context, R.color.cairn_secondary_text))
            binding.btnMiniPlayPause.setImageResource(
                if (state.isPlayIntended) R.drawable.ic_pause else R.drawable.ic_play
            )
            setProgressIndeterminate(true)
        } else {
            binding.miniResolvingProgress.visibility = View.GONE
            val onlineEnabled = locator.flavorCapabilities.isOnlineEnabled
            val onlineStyle = track.usesOnlinePlaybackStyle(onlineEnabled)
            val platformName = if (onlineStyle) {
                MusicPlatform.displayName(track.resolvedOnlinePlatformCode())
            } else {
                null
            }
            binding.miniSubtitle.text = when {
                onlineStyle && track.isPairedOnlineLocal() ->
                    "${track.artist} · $platformName · 已下载"
                onlineStyle ->
                    "${track.artist} · $platformName"
                else ->
                    "${track.artist} · ${track.album}"
            }
            binding.miniSubtitle.setTextColor(CairnTheme.color(context, R.color.cairn_text_secondary))
            binding.btnMiniPlayPause.setImageResource(
                if (state.isPlayIntended) R.drawable.ic_pause else R.drawable.ic_play
            )
            setProgressIndeterminate(false)
        }

        if (!binding.miniProgressBar.isIndeterminate) {
            val progress = if (state.durationMs > 0L) {
                ((state.positionMs * 1000L) / state.durationMs).toInt().coerceIn(0, 1000)
            } else 0
            binding.miniProgressBar.setProgressCompat(progress, false)
        }

        if (track.id != lastCoverTrackId) {
            val animateSwap = lastCoverTrackId != null
            lastCoverTrackId = track.id
            locator.artworkLoader.loadInto(
                imageView = binding.miniCover,
                track = track,
                sizePx = 128,
                clearOnPendingLoad = false,
                onBitmapLoaded = { CairnTheme.onCoverBitmap(it, trackId = track.id, fromPlayer = false) }
            )
            if (animateSwap) CairnMotion.pulseContentCrossfade(binding.miniCover)
        }
        hasRenderedOnce = true
        return !wasVisible
    }

    fun release() {
        binding.miniPlayerCard.animate().cancel()
        binding.miniCover.animate().cancel()
        binding.btnMiniPlayPause.animate().cancel()
        binding.btnMiniNext.animate().cancel()
    }

    private fun setProgressIndeterminate(indeterminate: Boolean) {
        if (binding.miniProgressBar.isIndeterminate == indeterminate) return
        val wasVisible = binding.miniProgressBar.visibility == View.VISIBLE
        if (wasVisible) binding.miniProgressBar.visibility = View.INVISIBLE
        binding.miniProgressBar.isIndeterminate = indeterminate
        if (wasVisible) binding.miniProgressBar.visibility = View.VISIBLE
    }
}
