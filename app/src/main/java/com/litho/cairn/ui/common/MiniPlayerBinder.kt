package com.litho.cairn.ui.common

import android.content.Context
import android.view.View
import androidx.core.content.ContextCompat
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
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

    fun bindControls() {
        binding.miniPlayerCard.setOnClickListener {
            val state = locator.playbackController.state.value
            if (!state.isResolving) {
                TrackActionsHelper.openPlayer(
                    context = context,
                    sharedCoverView = binding.miniCover,
                    openedTrackId = state.currentTrack?.id,
                    alwaysReturnToOrigin = true,
                    allowHeroReturn = true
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
        val wasVisible = binding.miniPlayerCard.visibility == View.VISIBLE
        if (resolving != null) {
            CairnMotion.setBottomBarVisible(
                binding.miniPlayerCard,
                visible = true,
                animate = hasRenderedOnce,
                onVisibilityCommitted = onVisibilityCommitted
            )
            binding.miniTitle.text = resolving.title
            binding.miniSubtitle.text = "正在解析链接 · ${resolving.artist}"
            binding.miniSubtitle.setTextColor(ContextCompat.getColor(context, R.color.cairn_secondary_text))
            binding.miniResolvingProgress.visibility = View.VISIBLE
            binding.btnMiniPlayPause.visibility = View.GONE
            binding.btnMiniNext.visibility = View.GONE
            binding.btnMiniCancelResolve.visibility = View.VISIBLE
            setProgressIndeterminate(true)

            if (resolving.id != lastCoverTrackId) {
                val animateSwap = lastCoverTrackId != null
                lastCoverTrackId = resolving.id
                locator.artworkLoader.loadInto(binding.miniCover, resolving, sizePx = 128)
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
            CairnMotion.setBottomBarVisible(
                binding.miniPlayerCard,
                visible = false,
                animate = hasRenderedOnce,
                onVisibilityCommitted = onVisibilityCommitted
            )
            hasRenderedOnce = true
            return wasVisible
        }

        CairnMotion.setBottomBarVisible(
            binding.miniPlayerCard,
            visible = true,
            animate = hasRenderedOnce,
            onVisibilityCommitted = onVisibilityCommitted
        )
        binding.miniTitle.text = track.title
        if (state.isBuffering) {
            binding.miniResolvingProgress.visibility = View.VISIBLE
            binding.miniSubtitle.text = "正在缓冲 · ${track.artist}"
            binding.miniSubtitle.setTextColor(ContextCompat.getColor(context, R.color.cairn_secondary_text))
            binding.btnMiniPlayPause.setImageResource(R.drawable.ic_pause)
            setProgressIndeterminate(true)
        } else {
            binding.miniResolvingProgress.visibility = View.GONE
            binding.miniSubtitle.text = if (track.isOnline) {
                "${track.artist} · ${MusicPlatform.displayName(MusicPlatform.normalizeCode(track.platformCode, track.extraJson))}"
            } else {
                "${track.artist} · ${track.album}"
            }
            binding.miniSubtitle.setTextColor(ContextCompat.getColor(context, R.color.cairn_text_secondary))
            binding.btnMiniPlayPause.setImageResource(
                if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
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
            locator.artworkLoader.loadInto(binding.miniCover, track, sizePx = 128)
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
