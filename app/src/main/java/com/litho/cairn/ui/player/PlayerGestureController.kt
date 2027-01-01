package com.litho.cairn.ui.player

import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import androidx.core.animation.doOnCancel
import androidx.core.animation.doOnEnd
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.player.PlayerPreferences
import com.litho.cairn.ui.common.CairnMotion
import kotlin.math.abs

/**
 * Intercepts vertical pull-to-dismiss gestures and interruptible cover <-> lyrics drag gestures,
 * coordinating with [PlayerHeroTransitionController], [PlayerCoverLyricsMorphController],
 * and [PlayerBottomChromeController].
 */
internal class PlayerGestureController(
    private val context: Context,
    private val binding: ActivityPlayerBinding,
    private val playerPreferences: PlayerPreferences,
    private val touchSlop: Int,
    private val heroController: PlayerHeroTransitionController,
    private val morphController: PlayerCoverLyricsMorphController,
    private val bottomChromeController: PlayerBottomChromeController,
    private val isClosing: () -> Boolean,
    private val setClosing: (Boolean) -> Unit,
    private val isShowingLyrics: () -> Boolean,
    private val isCarouselBusy: () -> Boolean,
    private val finishCarouselImmediately: () -> Unit,
    private val dispatchCancelToSuper: (MotionEvent) -> Unit
) {

    private var lyricsScrollOrTapDownX = 0f
    private var lyricsScrollOrTapDownY = 0f

    private var pullDownStartX = 0f
    private var pullDownStartY = 0f
    var isDraggingDismiss: Boolean = false
        private set
    private var pullVelocityTracker: VelocityTracker? = null
    private var pullResetAnimator: ValueAnimator? = null

    var isDraggingLyricsToggle: Boolean = false
        private set
    private var canStartLyricsDragOnMove = false
    private var lyricsDragStartX = 0f
    private var lyricsDragStartY = 0f
    private var lyricsDragBaseProgress = 0f
    private var lyricsDragVelocityTracker: VelocityTracker? = null

    fun onPreDispatch(ev: MotionEvent): Boolean {
        val touchInsideLyricsExpandBtn = isTouchInsideView(binding.btnToggleLyricsExpand, ev.rawX, ev.rawY)
        val shouldTrackLyricsIdle = isShowingLyrics() && !isClosing() && !touchInsideLyricsExpandBtn
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            lyricsScrollOrTapDownX = ev.rawX
            lyricsScrollOrTapDownY = ev.rawY
        }
        if (shouldTrackLyricsIdle &&
            (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE)
        ) {
            bottomChromeController.scheduleLyricsAutoCompact()
        }
        return shouldTrackLyricsIdle
    }

    fun onPostDispatch(ev: MotionEvent, shouldTrackLyricsIdle: Boolean) {
        if (!shouldTrackLyricsIdle) return
        if (ev.actionMasked == MotionEvent.ACTION_UP) {
            val isTap = abs(ev.rawX - lyricsScrollOrTapDownX) <= touchSlop * 1.5f &&
                abs(ev.rawY - lyricsScrollOrTapDownY) <= touchSlop * 1.5f
            if (bottomChromeController.isLyricsImmersiveActive && isTap) {
                bottomChromeController.applyLyricsBottomMode(compact = true, immersive = false, animate = true)
            } else if (bottomChromeController.isLyricsCompactActive &&
                !bottomChromeController.isLyricsImmersiveActive &&
                isTouchInsideBottomControls(ev.rawX, ev.rawY)
            ) {
                bottomChromeController.applyLyricsBottomMode(compact = false, immersive = false, animate = true)
            }
            bottomChromeController.scheduleLyricsAutoCompact()
        } else if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            bottomChromeController.scheduleLyricsAutoCompact()
        }
    }

    fun handlePullToDismissTouch(ev: MotionEvent): Boolean {
        if (!playerPreferences.pullToDismissEnabled.value ||
            isClosing() ||
            isCarouselBusy() ||
            isDraggingLyricsToggle ||
            heroController.isHeroAnimatorRunning ||
            morphController.isLyricsToggleAnimatorRunning ||
            morphController.lyricsToggleSession != null
        ) {
            return false
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pullResetAnimator?.cancel()
                pullResetAnimator = null
                pullDownStartX = ev.rawX
                pullDownStartY = ev.rawY
                if (heroController.pullDismissSession != null) {
                    isDraggingDismiss = true
                    val density = context.resources.displayMetrics.density
                    val rootH = binding.playerRoot.height.toFloat().coerceAtLeast(1f)
                    val dragDistance = (rootH * 0.56f).coerceIn(240f * density, 440f * density)
                    pullDownStartY = ev.rawY - touchSlop - heroController.pullDismissProgress * dragDistance
                } else {
                    isDraggingDismiss = false
                }
                pullVelocityTracker?.recycle()
                pullVelocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                pullVelocityTracker?.addMovement(ev)
                val dx = ev.rawX - pullDownStartX
                val dy = ev.rawY - pullDownStartY
                if (!isDraggingDismiss) {
                    if (dy > touchSlop * 1.4f &&
                        dy > abs(dx) * 1.35f &&
                        !isTouchInsideSeekBar(ev.rawX, ev.rawY) &&
                        (!isTouchInsideView(binding.lyricsPanel, pullDownStartX, pullDownStartY) ||
                            !binding.lyricsRecyclerView.canScrollVertically(-1) || isTouchOnTopBar(ev.rawY))
                    ) {
                        isDraggingDismiss = true
                        pullDownStartY = ev.rawY - touchSlop
                        val cancelEvent = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        dispatchCancelToSuper(cancelEvent)
                        cancelEvent.recycle()
                        if (heroController.pullDismissSession == null) {
                            finishCarouselImmediately()
                            heroController.pullDismissSession = heroController.beginInteractivePullDismissSession()
                        }
                    }
                }
                if (isDraggingDismiss) {
                    val density = context.resources.displayMetrics.density
                    val rootH = binding.playerRoot.height.toFloat().coerceAtLeast(1f)
                    val dragDistance = (rootH * 0.56f).coerceIn(240f * density, 440f * density)
                    val shift = (ev.rawY - pullDownStartY - touchSlop).coerceAtLeast(0f)
                    val session = heroController.pullDismissSession
                    if (session != null) {
                        heroController.pullDismissProgress = (shift / dragDistance).coerceIn(0f, 1f)
                        heroController.applyCollapseFrame(session, heroController.pullDismissProgress)
                    } else {
                        applyPullTranslation(shift)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDraggingDismiss) {
                    pullVelocityTracker?.addMovement(ev)
                    pullVelocityTracker?.computeCurrentVelocity(1000)
                    val velocityY = pullVelocityTracker?.yVelocity ?: 0f
                    isDraggingDismiss = false
                    pullVelocityTracker?.recycle()
                    pullVelocityTracker = null

                    val session = heroController.pullDismissSession
                    if (session != null) {
                        val shouldDismiss = ev.actionMasked == MotionEvent.ACTION_UP &&
                            (heroController.pullDismissProgress >= 0.22f || velocityY > 850f)
                        if (shouldDismiss) {
                            setClosing(true)
                            heroController.animateCollapseDismiss(
                                session = session,
                                startProgress = heroController.pullDismissProgress,
                                velocityY = velocityY
                            )
                        } else {
                            animatePullReset(heroController.pullDismissProgress)
                        }
                    } else {
                        val currentShift = binding.playerContentContainer.translationY
                        val thresholdPx = 120f * context.resources.displayMetrics.density
                        if (ev.actionMasked == MotionEvent.ACTION_UP &&
                            (currentShift > thresholdPx || velocityY > 1100f)
                        ) {
                            heroController.closePlayer()
                        } else {
                            animatePullReset(currentShift)
                        }
                    }
                    return true
                }
                pullVelocityTracker?.recycle()
                pullVelocityTracker = null
            }
        }
        return false
    }

    fun handleCoverLyricsDragTouch(ev: MotionEvent): Boolean {
        if (isClosing() ||
            isCarouselBusy() ||
            isDraggingDismiss ||
            heroController.isHeroAnimatorRunning
        ) {
            if (isDraggingLyricsToggle) {
                resetLyricsDragTracking()
            }
            return false
        }

        val hasActiveTransition = morphController.isLyricsToggleAnimatorRunning || morphController.lyricsToggleSession != null
        if (isShowingLyrics() && !hasActiveTransition && !isDraggingLyricsToggle) {
            return false
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lyricsDragStartX = ev.rawX
                lyricsDragStartY = ev.rawY
                isDraggingLyricsToggle = false
                canStartLyricsDragOnMove = !isTouchInsideSeekBar(ev.rawX, ev.rawY) &&
                    !isTouchInsideView(binding.bottomActionBar, ev.rawX, ev.rawY) &&
                    !isTouchOnTopBar(ev.rawY) &&
                    (!isShowingLyrics() || hasActiveTransition)
                lyricsDragVelocityTracker?.recycle()
                lyricsDragVelocityTracker = if (canStartLyricsDragOnMove) {
                    VelocityTracker.obtain().apply { addMovement(ev) }
                } else {
                    null
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!canStartLyricsDragOnMove && !isDraggingLyricsToggle) return false
                lyricsDragVelocityTracker?.addMovement(ev)
                val dx = ev.rawX - lyricsDragStartX
                val dy = ev.rawY - lyricsDragStartY
                if (!isDraggingLyricsToggle) {
                    val threshold = if (hasActiveTransition) touchSlop * 1.1f else touchSlop * 1.25f
                    val verticalEnough = if (hasActiveTransition) abs(dy) > threshold else dy < -threshold
                    if (verticalEnough && abs(dy) > abs(dx) * 1.25f && CairnMotion.areAnimatorsEnabled(context)) {
                        isDraggingLyricsToggle = true
                        morphController.cancelForDragStart()
                        lyricsDragBaseProgress = morphController.lyricsTransitionProgress
                        lyricsDragStartY = ev.rawY

                        val cancelEvent = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        dispatchCancelToSuper(cancelEvent)
                        cancelEvent.recycle()

                        morphController.ensureCoverLyricsSession { session ->
                            if (isDraggingLyricsToggle) {
                                morphController.applyCoverLyricsTransitionFrame(session, morphController.lyricsTransitionProgress)
                            }
                        }
                    }
                }
                if (isDraggingLyricsToggle) {
                    val dragDistancePx = (220f * context.resources.displayMetrics.density).coerceAtLeast(160f)
                    val targetProgress = (lyricsDragBaseProgress + (lyricsDragStartY - ev.rawY) / dragDistancePx)
                        .coerceIn(0f, 1f)
                    morphController.lyricsTransitionProgress = targetProgress
                    morphController.lyricsToggleSession?.let { session ->
                        morphController.applyCoverLyricsTransitionFrame(session, targetProgress)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDraggingLyricsToggle) {
                    lyricsDragVelocityTracker?.addMovement(ev)
                    lyricsDragVelocityTracker?.computeCurrentVelocity(1000)
                    val velocityY = lyricsDragVelocityTracker?.yVelocity ?: 0f
                    resetLyricsDragTracking()

                    val density = context.resources.displayMetrics.density
                    val flingUpThreshold = -520f * density
                    val flingDownThreshold = 520f * density
                    val goToLyrics = when {
                        ev.actionMasked == MotionEvent.ACTION_CANCEL -> isShowingLyrics()
                        velocityY < flingUpThreshold -> true
                        velocityY > flingDownThreshold -> false
                        else -> morphController.lyricsTransitionProgress >= 0.36f
                    }
                    morphController.animateLyricsTransitionTo(targetLyricsMode = goToLyrics, velocityY = velocityY)
                    return true
                }
                canStartLyricsDragOnMove = false
                lyricsDragVelocityTracker?.recycle()
                lyricsDragVelocityTracker = null
            }
        }
        return false
    }

    fun resetLyricsDragTracking() {
        isDraggingLyricsToggle = false
        canStartLyricsDragOnMove = false
        lyricsDragVelocityTracker?.recycle()
        lyricsDragVelocityTracker = null
    }

    fun cancelPullResetAnimator() {
        pullResetAnimator?.cancel()
        pullResetAnimator = null
    }

    fun recycle() {
        cancelPullResetAnimator()
        pullVelocityTracker?.recycle()
        pullVelocityTracker = null
        resetLyricsDragTracking()
    }

    private fun applyPullTranslation(shiftY: Float) {
        binding.playerSheet.translationY = shiftY
    }

    private fun animatePullReset(startProgressOrY: Float) {
        pullResetAnimator?.cancel()
        val session = heroController.pullDismissSession
        if (session != null) {
            val startP = startProgressOrY.coerceIn(0f, 1f)
            if (!CairnMotion.areAnimatorsEnabled(binding.root.context)) {
                heroController.pullDismissProgress = 0f
                heroController.pullDismissSession = null
                CairnMotion.isPlayerTransitionRunning = false
                CairnMotion.resetHostChrome()
                CairnMotion.revealHeroReturnTarget()
                heroController.resetCoverPresentation()
                morphController.applyModeRestState(isShowingLyrics())
                return
            }
            var cancelled = false
            pullResetAnimator = ValueAnimator.ofFloat(startP, 0f).apply {
                duration = (240L * startP.coerceAtLeast(0.35f)).toLong().coerceIn(130L, 240L)
                interpolator = CairnMotion.decelerateInterpolator
                addUpdateListener { anim ->
                    heroController.pullDismissProgress = anim.animatedValue as Float
                    heroController.applyCollapseFrame(session, heroController.pullDismissProgress)
                }
                doOnCancel { cancelled = true }
                doOnEnd {
                    if (!cancelled) {
                        heroController.pullDismissProgress = 0f
                        heroController.pullDismissSession = null
                        CairnMotion.isPlayerTransitionRunning = false
                        CairnMotion.resetHostChrome()
                        CairnMotion.revealHeroReturnTarget()
                        heroController.resetCoverPresentation()
                        morphController.applyModeRestState(isShowingLyrics())
                    }
                }
                start()
            }
            return
        }

        if (!CairnMotion.areAnimatorsEnabled(binding.root.context)) {
            applyPullTranslation(0f)
            return
        }
        pullResetAnimator = ValueAnimator.ofFloat(startProgressOrY, 0f).apply {
            duration = 220L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                applyPullTranslation(anim.animatedValue as Float)
            }
            start()
        }
    }

    private fun isTouchInsideSeekBar(rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        binding.playerSeekBar.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX <= loc[0] + binding.playerSeekBar.width &&
            rawY >= loc[1] && rawY <= loc[1] + binding.playerSeekBar.height
    }

    private fun isTouchOnTopBar(rawY: Float): Boolean {
        val loc = IntArray(2)
        binding.playerTopBar.getLocationOnScreen(loc)
        return rawY <= loc[1] + binding.playerTopBar.height
    }

    private fun isTouchInsideBottomControls(rawX: Float, rawY: Float): Boolean {
        return isTouchInsideView(binding.seekSection, rawX, rawY) ||
            isTouchInsideView(binding.transportSection, rawX, rawY) ||
            isTouchInsideView(binding.bottomActionBar, rawX, rawY)
    }

    private fun isTouchInsideView(view: View, rawX: Float, rawY: Float): Boolean {
        if (!view.isShown || view.width <= 0 || view.height <= 0) return false
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX <= loc[0] + view.width &&
            rawY >= loc[1] && rawY <= loc[1] + view.height
    }
}
