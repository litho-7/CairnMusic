package com.litho.cairn.ui.player

import android.animation.ValueAnimator
import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.litho.cairn.R
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.player.PlayerPreferences
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnMotion
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Two-stage lyrics bottom chrome controller:
 * - 0f: expanded (full bottom bar, seek section, transport controls)
 * - 1f: compact (bottomActionBar collapsed, FAB slightly scaled down, tighter padding)
 * - 2f: immersive (seekSection, transportSection, and lyricQuickTools slid out of the bottom
 *       while collapsing their layout space so lyrics fill the entire vertical viewport)
 */
internal class PlayerBottomChromeController(
    private val context: Context,
    private val binding: ActivityPlayerBinding,
    private val playerPreferences: PlayerPreferences,
    private val scope: CoroutineScope,
    private val isActive: () -> Boolean,
    private val isClosing: () -> Boolean,
    private val isShowingLyrics: () -> Boolean,
    private val isInteractionBusy: () -> Boolean
) {

    private var compactControlsAnimator: ValueAnimator? = null
    private var lyricsAutoCompactJob: Job? = null
    private var cachedSeekSectionHeight = 0
    private var cachedTransportSectionHeight = 0
    private var cachedQuickToolsHeight = 0

    var isLyricsCompactActive: Boolean = false
        private set

    var isLyricsImmersiveActive: Boolean = false
        private set

    var currentCompactFraction: Float = 0f
        private set

    fun setupToggleButton() {
        binding.btnToggleLyricsExpand.setOnClickListener {
            val showingLyrics = isShowingLyrics()
            val enterCompact = !isLyricsCompactActive || isLyricsImmersiveActive
            applyLyricsBottomMode(compact = showingLyrics && enterCompact, immersive = false, animate = true)
            if (showingLyrics && enterCompact) {
                scheduleLyricsAutoCompact()
            } else {
                cancelLyricsAutoCompact()
            }
        }
    }

    fun scheduleLyricsAutoCompact() {
        cancelLyricsAutoCompact()
        // Never auto-compact or auto-immerse from the default expanded state.
        // Auto-immersion only arms after the user explicitly compacts the bottom controls.
        if (!isShowingLyrics() ||
            !isLyricsCompactActive ||
            isLyricsImmersiveActive ||
            !playerPreferences.lyricsCompactControls.value ||
            isClosing() ||
            !isActive()
        ) {
            return
        }
        lyricsAutoCompactJob = scope.launch {
            while (isShowingLyrics() &&
                isLyricsCompactActive &&
                !isLyricsImmersiveActive &&
                playerPreferences.lyricsCompactControls.value &&
                !isClosing() &&
                isActive()
            ) {
                delay(LYRICS_AUTO_IMMERSIVE_DELAY_MS)
                if (!isShowingLyrics() ||
                    !isLyricsCompactActive ||
                    isLyricsImmersiveActive ||
                    !playerPreferences.lyricsCompactControls.value ||
                    isClosing() ||
                    !isActive()
                ) {
                    return@launch
                }
                if (isInteractionBusy()) {
                    continue
                }
                applyLyricsBottomMode(compact = true, immersive = true, animate = true)
                return@launch
            }
        }
    }

    fun cancelLyricsAutoCompact() {
        lyricsAutoCompactJob?.cancel()
        lyricsAutoCompactJob = null
    }

    fun applyBottomCompactState(compact: Boolean, animate: Boolean) {
        applyLyricsBottomMode(compact = compact, immersive = false, animate = animate)
    }

    fun applyLyricsBottomMode(compact: Boolean, immersive: Boolean, animate: Boolean) {
        isLyricsCompactActive = compact || immersive
        isLyricsImmersiveActive = immersive
        val iconRes = if (isLyricsCompactActive) R.drawable.ic_unfold_more else R.drawable.ic_unfold_less
        binding.btnToggleLyricsExpand.setImageResource(iconRes)
        val tintRes = if (isLyricsCompactActive) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyricsExpand.imageTintList = CairnTheme.colorStateList(context, tintRes)

        val targetFraction = when {
            immersive -> 2f
            compact -> 1f
            else -> 0f
        }
        if (!animate || !CairnMotion.areAnimatorsEnabled(context)) {
            compactControlsAnimator?.cancel()
            compactControlsAnimator = null
            applyCompactFraction(targetFraction)
            return
        }

        if (abs(currentCompactFraction - targetFraction) < 0.01f) {
            applyCompactFraction(targetFraction)
            return
        }
        compactControlsAnimator?.cancel()
        val startFraction = currentCompactFraction
        val durationMs = when {
            targetFraction > startFraction && targetFraction >= 1.99f -> 340L
            targetFraction < startFraction && startFraction > 1.01f -> 300L
            else -> 260L
        }
        compactControlsAnimator = ValueAnimator.ofFloat(startFraction, targetFraction).apply {
            duration = durationMs
            interpolator = if (targetFraction > startFraction) {
                CairnMotion.standardInterpolator
            } else {
                CairnMotion.decelerateInterpolator
            }
            addUpdateListener { anim ->
                applyCompactFraction(anim.animatedValue as Float)
            }
            start()
        }
    }

    fun applyCompactFraction(fraction: Float) {
        if (binding.bottomActionBar.parent === binding.playerTopBar) return
        currentCompactFraction = fraction.coerceIn(0f, 2f)
        val compactP = currentCompactFraction.coerceIn(0f, 1f)
        val immersiveP = (currentCompactFraction - 1f).coerceIn(0f, 1f)
        val density = context.resources.displayMetrics.density

        // Stage 1: Compact bottom bar (0f -> 1f)
        val barFullHeight = (60f * density).toInt()
        val barHeight = (barFullHeight * (1f - compactP)).toInt()
        val barLp = binding.bottomActionBar.layoutParams
        if (barLp.height != barHeight) {
            barLp.height = barHeight
            binding.bottomActionBar.layoutParams = barLp
        }
        binding.bottomActionBar.alpha = (1f - compactP * 1.4f).coerceIn(0f, 1f)
        binding.bottomActionBar.visibility = if (barHeight <= 1 || immersiveP > 0.01f) View.GONE else View.VISIBLE

        val seekPadTop = lerp(4f * density, 0f, compactP).toInt()
        binding.seekSection.setPadding(
            binding.seekSection.paddingLeft,
            seekPadTop,
            binding.seekSection.paddingRight,
            0
        )
        val transportPadTop = lerp(8f * density, 4f * density, compactP).toInt()
        val transportPadBottom = lerp(16f * density, 8f * density, compactP).toInt()
        binding.transportSection.setPadding(
            binding.transportSection.paddingLeft,
            transportPadTop,
            binding.transportSection.paddingRight,
            transportPadBottom
        )
        val fabScale = lerp(1f, 0.84f, compactP)
        binding.fabPlayPauseContainer.scaleX = fabScale
        binding.fabPlayPauseContainer.scaleY = fabScale

        // Stage 2: Full lyrics immersion (1f -> 2f)
        if (immersiveP <= 0.001f) {
            if (binding.seekSection.height > 0) cachedSeekSectionHeight = binding.seekSection.height
            if (binding.transportSection.height > 0) cachedTransportSectionHeight = binding.transportSection.height
            if (binding.lyricQuickTools.height > 0) cachedQuickToolsHeight = binding.lyricQuickTools.height
        }
        val seekH = cachedSeekSectionHeight.takeIf { it > 0 } ?: (56f * density).toInt()
        val transportH = cachedTransportSectionHeight.takeIf { it > 0 } ?: (80f * density).toInt()
        val toolsH = cachedQuickToolsHeight.takeIf { it > 0 } ?: (48f * density).toInt()
        val slideOffset = (seekH + transportH + toolsH) * immersiveP
        val immersiveAlpha = (1f - immersiveP * 1.15f).coerceIn(0f, 1f)
        val hideControls = immersiveP >= 0.99f

        setNegativeBottomMargin(binding.seekSection, -(seekH * immersiveP).toInt())
        binding.seekSection.translationY = slideOffset
        binding.seekSection.alpha = immersiveAlpha
        binding.seekSection.visibility = if (hideControls) View.INVISIBLE else View.VISIBLE

        setNegativeBottomMargin(binding.transportSection, -(transportH * immersiveP).toInt())
        binding.transportSection.translationY = slideOffset
        binding.transportSection.alpha = immersiveAlpha
        binding.transportSection.visibility = if (hideControls) View.INVISIBLE else View.VISIBLE

        setNegativeBottomMargin(binding.lyricQuickTools, -(toolsH * immersiveP).toInt())
        binding.lyricQuickTools.translationY = slideOffset
        binding.lyricQuickTools.alpha = immersiveAlpha
        binding.lyricQuickTools.visibility = if (hideControls) View.INVISIBLE else View.VISIBLE

        binding.lyricsContainer.translationY = 0f
    }

    fun cancelAnimator() {
        compactControlsAnimator?.cancel()
        compactControlsAnimator = null
    }

    fun cancel() {
        cancelLyricsAutoCompact()
        cancelAnimator()
    }

    private fun setNegativeBottomMargin(view: View, bottomMarginPx: Int) {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (lp.bottomMargin != bottomMarginPx) {
            lp.bottomMargin = bottomMarginPx
            view.layoutParams = lp
        }
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    companion object {
        private const val LYRICS_AUTO_IMMERSIVE_DELAY_MS = 3500L
    }
}
