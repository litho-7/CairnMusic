package com.litho.cairn.ui.player

import android.animation.ValueAnimator
import android.content.Context
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.core.animation.doOnCancel
import androidx.core.animation.doOnEnd
import com.litho.cairn.R
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.HeroCoverTransitionMath
import com.litho.cairn.ui.common.HeroCoverTransitionMath.HeroRect
import kotlin.math.abs

/**
 * Manages the cover <-> lyrics shared-element morph transition, Bezier text anchors,
 * resting cover geometry cache, and play/pause cover scale & elevation animation.
 */
internal class PlayerCoverLyricsMorphController(
    private val context: Context,
    private val binding: ActivityPlayerBinding,
    private val audioBadgeController: PlayerAudioBadgeController,
    private val bottomChromeController: PlayerBottomChromeController,
    private val lyricsController: PlayerLyricsController,
    private val isActive: () -> Boolean,
    private val isClosing: () -> Boolean,
    private val isShowingLyrics: () -> Boolean,
    private val setShowingLyrics: (Boolean) -> Unit,
    private val isCarouselBusy: () -> Boolean,
    private val isDraggingLyricsToggle: () -> Boolean,
    private val isHeroAnimatorRunning: () -> Boolean,
    private val finishCarouselImmediately: () -> Unit,
    private val cancelPlayerAnimatorsAndResetCover: () -> Unit,
    private val resetLyricsDragTracking: () -> Unit,
    private val syncWaveformVisibilityAndObserver: () -> Unit,
    private val heroTransitionControllerProvider: () -> PlayerHeroTransitionController
) {

    data class TextAnchor(
        val centerX: Float,
        val centerY: Float,
        val textSizePx: Float
    )

    class CoverLyricsTransitionSession(
        val fromCoverRect: HeroRect,
        val toCoverRect: HeroRect,
        val baseW: Float,
        val baseH: Float,
        val fromRadiusPx: Float,
        val toRadiusPx: Float,
        val fromElevationPx: Float,
        val titleFrom: TextAnchor?,
        val titleTo: TextAnchor?,
        val artistFrom: TextAnchor?,
        val artistTo: TextAnchor?,
        val compactControlsEnabled: Boolean
    )

    private var lyricsToggleAnimator: ValueAnimator? = null
    private var coverPlayStateAnimator: ValueAnimator? = null
    private var pendingLyricsSessionCallback: ((CoverLyricsTransitionSession) -> Unit)? = null
    private var lyricsTogglePreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var cachedRestCoverUnscaledRect: HeroRect? = null
    private var cachedRestTitleAnchor: TextAnchor? = null
    private var cachedRestArtistAnchor: TextAnchor? = null

    var lyricsTransitionProgress: Float = 0f
    var lyricsToggleSession: CoverLyricsTransitionSession? = null
        private set

    var playPauseCoverScale: Float = PLAYING_COVER_SCALE
        private set

    val isLyricsToggleAnimatorRunning: Boolean
        get() = lyricsToggleAnimator?.isRunning == true

    fun currentRestCoverElevationPx(): Float {
        val density = context.resources.displayMetrics.density
        val fraction = ((playPauseCoverScale - PAUSED_COVER_SCALE) /
            (PLAYING_COVER_SCALE - PAUSED_COVER_SCALE)).coerceIn(0f, 1f)
        return lerp(PAUSED_COVER_ELEVATION_DP, PLAYING_COVER_ELEVATION_DP, fraction) * density
    }

    fun unscaledLayoutRectInRoot(view: View): HeroRect? {
        if (view.width <= 0 || view.height <= 0 || !view.isAttachedToWindow) return null
        var left = 0f
        var top = 0f
        var current: View? = view
        while (current != null && current !== binding.playerRoot) {
            left += current.left.toFloat()
            top += current.top.toFloat()
            current = current.parent as? View
        }
        if (current !== binding.playerRoot) return null
        return HeroRect(left, top, left + view.width.toFloat(), top + view.height.toFloat())
    }

    fun captureRestCoverGeometryIfAtRest() {
        if (isShowingLyrics() ||
            bottomChromeController.currentCompactFraction >= 0.01f ||
            isCarouselBusy() ||
            isDraggingLyricsToggle() ||
            lyricsToggleSession != null ||
            lyricsToggleAnimator?.isRunning == true ||
            isHeroAnimatorRunning() ||
            isClosing() ||
            binding.coverPanel.visibility != View.VISIBLE
        ) {
            return
        }
        unscaledLayoutRectInRoot(binding.coverCard)?.let {
            cachedRestCoverUnscaledRect = it
        }
        captureTextAnchor(binding.playerTitle)?.let { cachedRestTitleAnchor = it }
        captureTextAnchor(binding.playerArtist)?.let { cachedRestArtistAnchor = it }
    }

    fun restingCoverUnscaledRectInRoot(): HeroRect {
        if (binding.coverPanel.visibility != View.GONE && bottomChromeController.currentCompactFraction < 0.01f) {
            unscaledLayoutRectInRoot(binding.coverCard)?.let {
                cachedRestCoverUnscaledRect = it
                return it
            }
        }
        cachedRestCoverUnscaledRect?.let { return it }
        return unscaledLayoutRectInRoot(binding.coverCard)
            ?: heroTransitionControllerProvider().viewRectInRoot(binding.coverCard)
    }

    fun restingCoverRectInRoot(scale: Float = playPauseCoverScale): HeroRect {
        return heroTransitionControllerProvider().scaledRectAroundCenter(restingCoverUnscaledRectInRoot(), scale)
    }

    fun updateCoverPlayStateScale(isPlayingUi: Boolean, animate: Boolean) {
        val targetScale = if (isPlayingUi) PLAYING_COVER_SCALE else PAUSED_COVER_SCALE
        coverPlayStateAnimator?.cancel()
        coverPlayStateAnimator = null

        val canApplyDirect = {
            !isCarouselBusy() &&
                !isDraggingLyricsToggle() &&
                lyricsToggleSession == null &&
                lyricsToggleAnimator?.isRunning != true &&
                !isHeroAnimatorRunning() &&
                !isClosing()
        }

        if (!animate || !CairnMotion.areAnimatorsEnabled(context)) {
            playPauseCoverScale = targetScale
            if (canApplyDirect()) {
                binding.coverCard.scaleX = playPauseCoverScale
                binding.coverCard.scaleY = playPauseCoverScale
                binding.coverCard.cardElevation = currentRestCoverElevationPx()
            }
            return
        }

        val startScale = playPauseCoverScale
        if (abs(startScale - targetScale) < 0.001f) {
            playPauseCoverScale = targetScale
            if (canApplyDirect()) {
                binding.coverCard.scaleX = targetScale
                binding.coverCard.scaleY = targetScale
                binding.coverCard.cardElevation = currentRestCoverElevationPx()
            }
            return
        }

        coverPlayStateAnimator = ValueAnimator.ofFloat(startScale, targetScale).apply {
            duration = 240L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                playPauseCoverScale = anim.animatedValue as Float
                if (canApplyDirect()) {
                    binding.coverCard.scaleX = playPauseCoverScale
                    binding.coverCard.scaleY = playPauseCoverScale
                    binding.coverCard.cardElevation = currentRestCoverElevationPx()
                }
            }
            start()
        }
    }

    fun toggleLyricsPanel() {
        finishCarouselImmediately()
        if (isHeroAnimatorRunning()) {
            cancelPlayerAnimatorsAndResetCover()
        }
        resetLyricsDragTracking()
        animateLyricsTransitionTo(targetLyricsMode = !isShowingLyrics(), velocityY = 0f)
    }

    fun cancelForDragStart() {
        lyricsToggleAnimator?.cancel()
        lyricsToggleAnimator = null
        bottomChromeController.cancelAnimator()
        pendingLyricsSessionCallback = null
    }

    fun animateLyricsTransitionTo(targetLyricsMode: Boolean, velocityY: Float = 0f) {
        lyricsToggleAnimator?.cancel()
        lyricsToggleAnimator = null
        bottomChromeController.cancelAnimator()

        setShowingLyrics(targetLyricsMode)
        lyricsController.clearManualLyricScroll()
        if (!targetLyricsMode && bottomChromeController.currentCompactFraction > 0.01f) {
            bottomChromeController.applyLyricsBottomMode(compact = false, immersive = false, animate = true)
        }

        val tintRes = if (targetLyricsMode) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyrics.imageTintList = CairnTheme.colorStateList(context, tintRes)
        syncWaveformVisibilityAndObserver()
        lyricsController.syncVerbatimFrameLoop()

        if (!CairnMotion.areAnimatorsEnabled(context) ||
            binding.coverCard.width <= 0 ||
            binding.coverCard.height <= 0
        ) {
            finishCoverLyricsTransition(targetLyricsMode)
            if (targetLyricsMode) lyricsController.scrollToCurrentLyric(immediate = true)
            return
        }

        ensureCoverLyricsSession { session ->
            if (isClosing() || !isActive() || isDraggingLyricsToggle()) return@ensureCoverLyricsSession
            val startP = lyricsTransitionProgress.coerceIn(0f, 1f)
            val endP = if (targetLyricsMode) 1f else 0f
            val distance = abs(endP - startP)
            if (distance < 0.005f) {
                finishCoverLyricsTransition(targetLyricsMode)
                return@ensureCoverLyricsSession
            }

            val baseDuration = 320f * distance
            val speedFactor = (1f - (abs(velocityY) / (3600f * context.resources.displayMetrics.density)))
                .coerceIn(0.65f, 1f)
            val animDuration = (baseDuration * speedFactor).toLong().coerceIn(130L, 320L)

            var cancelled = false
            lyricsToggleAnimator = ValueAnimator.ofFloat(startP, endP).apply {
                duration = animDuration
                interpolator = CairnMotion.standardInterpolator
                addUpdateListener { anim ->
                    applyCoverLyricsTransitionFrame(session, anim.animatedValue as Float)
                }
                doOnCancel { cancelled = true }
                doOnEnd {
                    if (!cancelled && isActive() && !isDraggingLyricsToggle()) {
                        finishCoverLyricsTransition(targetLyricsMode)
                    }
                }
                start()
            }
        }
    }

    fun ensureCoverLyricsSession(onReady: (CoverLyricsTransitionSession) -> Unit) {
        lyricsToggleSession?.let {
            onReady(it)
            return
        }
        pendingLyricsSessionCallback = onReady
        if (lyricsTogglePreDrawListener != null) return

        val density = context.resources.displayMetrics.density
        val initialP = lyricsTransitionProgress.coerceIn(0f, 1f)

        binding.coverPanel.visibility = View.VISIBLE
        binding.coverPanel.alpha = (1f - initialP * 2.4f).coerceIn(0f, 1f)
        binding.coverPanel.translationY = -18f * density * initialP

        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.scaleX = playPauseCoverScale
        binding.coverCard.scaleY = playPauseCoverScale

        binding.textSourceLabel.visibility = View.VISIBLE
        binding.textSourceLabel.alpha = (1f - initialP * 2.6f).coerceIn(0f, 1f)

        binding.headerLyricsMode.visibility = View.VISIBLE
        binding.headerLyricsMode.alpha = ((initialP - 0.06f) / 0.48f).coerceIn(0f, 1f)
        binding.miniHeaderCover.visibility = View.VISIBLE
        binding.miniHeaderCover.translationX = 0f
        binding.miniHeaderCover.translationY = 0f
        binding.miniHeaderCover.scaleX = 1f
        binding.miniHeaderCover.scaleY = 1f
        resetTextViewTransform(binding.miniHeaderTitle)
        resetTextViewTransform(binding.miniHeaderArtist)
        resetTextViewTransform(binding.playerTitle)
        resetTextViewTransform(binding.playerArtist)

        binding.lyricsPanel.visibility = View.VISIBLE
        binding.lyricsPanel.alpha = ((initialP - 0.16f) / 0.84f).coerceIn(0f, 1f)
        binding.lyricsPanel.translationY = lerp(32f * density, 0f, initialP)

        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (isClosing() || !isActive()) {
                    clearLyricsTogglePreDrawListener()
                    return true
                }
                val pendingLayout = binding.playerRoot.isLayoutRequested ||
                    binding.coverPanel.isLayoutRequested ||
                    binding.coverCard.isLayoutRequested ||
                    binding.headerLyricsMode.isLayoutRequested ||
                    binding.miniHeaderCover.isLayoutRequested ||
                    (targetNeedsLyricsMeasure() && (
                        binding.lyricsPanel.isLayoutRequested ||
                            binding.lyricsRecyclerView.height <= 0
                        ))
                if (pendingLayout ||
                    binding.headerLyricsMode.width <= 0 ||
                    binding.miniHeaderCover.width <= 0 ||
                    binding.coverCard.width <= 0
                ) {
                    return false
                }
                clearLyricsTogglePreDrawListener()

                if (initialP <= 0.01f && isShowingLyrics()) {
                    lyricsController.scrollLyricsToActiveSync()
                }

                val hero = heroTransitionControllerProvider()
                val unscaledCoverRect = restingCoverUnscaledRectInRoot()
                val fromCoverRect = hero.scaledRectAroundCenter(unscaledCoverRect, playPauseCoverScale)
                val toCoverRect = unscaledLayoutRectInRoot(binding.miniHeaderCover)
                    ?: hero.viewRectInRoot(binding.miniHeaderCover)
                val baseW = unscaledCoverRect.width.coerceAtLeast(1f)
                val baseH = unscaledCoverRect.height.coerceAtLeast(1f)

                val titleFrom = cachedRestTitleAnchor?.takeIf { initialP > 0.05f }
                    ?: captureTextAnchor(binding.playerTitle)
                val titleTo = captureTextAnchor(binding.miniHeaderTitle)
                val artistFrom = cachedRestArtistAnchor?.takeIf { initialP > 0.05f }
                    ?: captureTextAnchor(binding.playerArtist)
                val artistTo = captureTextAnchor(binding.miniHeaderArtist)
                configureLeftPivot(binding.miniHeaderTitle)
                configureLeftPivot(binding.miniHeaderArtist)

                val coverDrawable = binding.playerCover.drawable ?: binding.miniHeaderCover.drawable
                binding.heroTransitionImage.setImageDrawable(coverDrawable)
                audioBadgeController.syncHeroAudioBadge(visible = true)
                hero.prepareHeroCard(baseW, baseH)
                binding.coverCard.visibility = View.INVISIBLE
                binding.miniHeaderCover.visibility = View.INVISIBLE
                binding.heroTransitionLayer.visibility = View.VISIBLE

                val session = CoverLyricsTransitionSession(
                    fromCoverRect = fromCoverRect,
                    toCoverRect = toCoverRect,
                    baseW = baseW,
                    baseH = baseH,
                    fromRadiusPx = 8f * density * playPauseCoverScale,
                    toRadiusPx = 4f * density,
                    fromElevationPx = currentRestCoverElevationPx(),
                    titleFrom = titleFrom,
                    titleTo = titleTo,
                    artistFrom = artistFrom,
                    artistTo = artistTo,
                    compactControlsEnabled = false
                )
                lyricsToggleSession = session
                applyCoverLyricsTransitionFrame(session, lyricsTransitionProgress)
                val callback = pendingLyricsSessionCallback
                pendingLyricsSessionCallback = null
                callback?.invoke(session)
                return true
            }
        }
        lyricsTogglePreDrawListener = listener
        binding.playerRoot.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun clearLyricsTogglePreDrawListener() {
        val listener = lyricsTogglePreDrawListener ?: return
        lyricsTogglePreDrawListener = null
        val vto = binding.playerRoot.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(listener)
        }
    }

    fun applyCoverLyricsTransitionFrame(session: CoverLyricsTransitionSession, progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        lyricsTransitionProgress = p
        val density = context.resources.displayMetrics.density
        binding.playerTopBar.translationZ = if (p > 0f) 8f * density else 0f

        val frame = HeroCoverTransitionMath.evaluateArcFrame(
            from = session.fromCoverRect,
            to = session.toCoverRect,
            baseWidth = session.baseW,
            baseHeight = session.baseH,
            fromRadiusPx = session.fromRadiusPx,
            toRadiusPx = session.toRadiusPx,
            t = p
        )
        val shadowProgress = HeroCoverTransitionMath.smoothstep(0f, 0.78f, p)
        val elevation = lerp(session.fromElevationPx, 0f, shadowProgress)
        val explicitShadowAlpha = ((1f - shadowProgress) * 255f + 0.5f).toInt().coerceIn(0, 255)
        heroTransitionControllerProvider().applyHeroFrame(
            frame = frame,
            elevationPx = elevation,
            maxElevationPx = PLAYING_COVER_ELEVATION_DP * density,
            shadowAlphaOverride = explicitShadowAlpha
        )
        binding.heroTransitionAudioBadge.alpha = (1f - p * 2.3f).coerceIn(0f, 1f)

        applyTextMorphArc(binding.miniHeaderTitle, session.titleFrom, session.titleTo, p)
        applyTextMorphArc(binding.miniHeaderArtist, session.artistFrom, session.artistTo, p)

        val outAlpha = (1f - p * 2.4f).coerceIn(0f, 1f)
        binding.coverPanel.alpha = outAlpha
        binding.coverPanel.translationY = -18f * density * p
        binding.textSourceLabel.alpha = (1f - p * 2.6f).coerceIn(0f, 1f)

        binding.headerLyricsMode.alpha = ((p - 0.06f) / 0.48f).coerceIn(0f, 1f)

        binding.lyricsPanel.alpha = ((p - 0.16f) / 0.84f).coerceIn(0f, 1f)
        binding.lyricsPanel.translationY = lerp(32f * density, 0f, p)

        if (session.compactControlsEnabled) {
            bottomChromeController.applyCompactFraction(p)
        }
    }

    private fun applyTextMorphArc(
        target: TextView,
        from: TextAnchor?,
        to: TextAnchor?,
        t: Float
    ) {
        if (from == null || to == null) return
        val point = HeroCoverTransitionMath.evaluateQuadBezier(
            fromX = from.centerX,
            fromY = from.centerY,
            toX = to.centerX,
            toY = to.centerY,
            t = t
        )
        val startScale = (from.textSizePx / to.textSizePx.coerceAtLeast(1f)).coerceIn(0.4f, 2.5f)
        val scale = lerp(startScale, 1f, t)
        target.translationX = point.x - to.centerX
        target.translationY = point.y - to.centerY
        target.scaleX = scale
        target.scaleY = scale
    }

    private fun configureLeftPivot(tv: TextView) {
        val contentW = (tv.width - tv.paddingLeft - tv.paddingRight).coerceAtLeast(0).toFloat()
        val measuredW = tv.paint.measureText(tv.text?.toString().orEmpty()).coerceAtMost(contentW)
        tv.pivotX = tv.paddingLeft + measuredW / 2f
        tv.pivotY = tv.height / 2f
    }

    private fun captureTextAnchor(tv: TextView): TextAnchor? {
        val layoutRect = unscaledLayoutRectInRoot(tv) ?: return null
        val contentW = (tv.width - tv.paddingLeft - tv.paddingRight).coerceAtLeast(0).toFloat()
        val measuredW = tv.paint.measureText(tv.text?.toString().orEmpty()).coerceAtMost(contentW)
        val cx = layoutRect.left + tv.paddingLeft + measuredW / 2f
        val cy = layoutRect.centerY
        return TextAnchor(cx, cy, tv.textSize)
    }

    private fun targetNeedsLyricsMeasure(): Boolean {
        return isShowingLyrics() &&
            lyricsTransitionProgress <= 0.05f &&
            !lyricsController.displayLyrics.isEmpty
    }

    private fun finishCoverLyricsTransition(inLyricsMode: Boolean) {
        clearLyricsTogglePreDrawListener()
        pendingLyricsSessionCallback = null
        lyricsToggleSession = null
        lyricsToggleAnimator = null
        applyModeRestState(inLyricsMode)
        if (inLyricsMode) {
            bottomChromeController.scheduleLyricsAutoCompact()
        } else {
            bottomChromeController.cancelLyricsAutoCompact()
            if (bottomChromeController.currentCompactFraction > 0.01f) {
                bottomChromeController.applyLyricsBottomMode(compact = false, immersive = false, animate = true)
            }
        }
        lyricsController.onTransitionFinished(inLyricsMode)
    }

    fun cancelCoverPlayStateAnimator() {
        coverPlayStateAnimator?.cancel()
        coverPlayStateAnimator = null
    }

    fun cancelLyricsToggleAnimator(resetState: Boolean = true) {
        clearLyricsTogglePreDrawListener()
        pendingLyricsSessionCallback = null
        lyricsToggleAnimator?.cancel()
        lyricsToggleAnimator = null
        resetLyricsDragTracking()
        lyricsToggleSession = null
        if (resetState) {
            applyModeRestState(isShowingLyrics())
        }
    }

    fun applyModeRestState(inLyricsMode: Boolean) {
        val density = context.resources.displayMetrics.density
        val hero = heroTransitionControllerProvider()
        lyricsToggleAnimator = null
        lyricsToggleSession = null
        lyricsTransitionProgress = if (inLyricsMode) 1f else 0f
        binding.playerTopBar.translationZ = 0f

        hero.clearActiveHeroState()

        binding.textSourceLabel.visibility = if (inLyricsMode) View.GONE else View.VISIBLE
        binding.textSourceLabel.alpha = 1f
        binding.headerLyricsMode.visibility = if (inLyricsMode) View.VISIBLE else View.GONE
        binding.headerLyricsMode.alpha = 1f

        binding.coverPanel.visibility = if (inLyricsMode) View.GONE else View.VISIBLE
        binding.coverPanel.alpha = 1f
        binding.coverPanel.translationY = 0f

        binding.lyricsPanel.visibility = if (inLyricsMode || context.resources.getBoolean(R.bool.player_two_panes)) View.VISIBLE else View.GONE
        binding.lyricsPanel.alpha = 1f
        binding.lyricsPanel.translationY = 0f

        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.scaleX = playPauseCoverScale
        binding.coverCard.scaleY = playPauseCoverScale
        binding.coverCard.translationZ = 0f
        binding.coverCard.radius = 8f * density
        binding.coverCard.cardElevation = currentRestCoverElevationPx()
        hero.resetShadowColors(binding.coverCard)

        binding.miniHeaderCover.visibility = View.VISIBLE
        binding.miniHeaderCover.translationX = 0f
        binding.miniHeaderCover.translationY = 0f
        binding.miniHeaderCover.scaleX = 1f
        binding.miniHeaderCover.scaleY = 1f
        binding.miniHeaderCover.translationZ = 0f
        binding.miniHeaderCover.elevation = 0f
        hero.resetShadowColors(binding.miniHeaderCover)

        resetTextViewTransform(binding.playerTitle)
        resetTextViewTransform(binding.playerArtist)
        resetTextViewTransform(binding.miniHeaderTitle)
        resetTextViewTransform(binding.miniHeaderArtist)

        binding.playerOnlineBadge.alpha = 1f
        binding.btnFavorite.alpha = 1f
        binding.btnToggleLyrics.alpha = 1f
        if (!inLyricsMode) {
            binding.coverCard.post { captureRestCoverGeometryIfAtRest() }
        }
    }

    private fun resetTextViewTransform(tv: TextView) {
        tv.visibility = View.VISIBLE
        tv.translationX = 0f
        tv.translationY = 0f
        tv.scaleX = 1f
        tv.scaleY = 1f
        tv.alpha = 1f
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    companion object {
        const val PLAYING_COVER_SCALE = 1.0f
        const val PAUSED_COVER_SCALE = 0.93f
        private const val PLAYING_COVER_ELEVATION_DP = 8f
        private const val PAUSED_COVER_ELEVATION_DP = 5f
    }
}
