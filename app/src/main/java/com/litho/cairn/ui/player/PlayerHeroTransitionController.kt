package com.litho.cairn.ui.player

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.core.animation.doOnCancel
import androidx.core.animation.doOnEnd
import com.google.android.material.card.MaterialCardView
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.HeroCoverTransitionMath
import com.litho.cairn.ui.common.HeroCoverTransitionMath.HeroFrame
import com.litho.cairn.ui.common.HeroCoverTransitionMath.HeroRect
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round

/**
 * Manages shared-element hero enter/exit arc transitions, sheet bounds clipping,
 * hardware shadow alpha synchronization, and interactive pull-dismiss collapse frames.
 */
internal class PlayerHeroTransitionController(
    private val context: Context,
    private val binding: ActivityPlayerBinding,
    private val audioBadgeController: PlayerAudioBadgeController,
    private val isActive: () -> Boolean,
    private val isClosing: () -> Boolean,
    private val setClosing: (Boolean) -> Unit,
    private val isShowingLyrics: () -> Boolean,
    private val getPlayPauseCoverScale: () -> Float,
    private val getRestCoverElevationPx: () -> Float,
    private val restingCoverUnscaledRectInRoot: () -> HeroRect,
    private val restingCoverRectInRoot: () -> HeroRect,
    private val unscaledLayoutRectInRoot: (View) -> HeroRect?,
    private val onCancelOtherAnimators: (resetLyricsState: Boolean) -> Unit,
    private val onEnterFinishedCaptureRestGeometry: () -> Unit,
    private val onFinishActivity: () -> Unit
) {

    class CollapseTransitionSession(
        val heroView: View,
        val fromCoverRect: HeroRect,
        val toCoverRect: HeroRect,
        val baseW: Float,
        val baseH: Float,
        val fromRadiusPx: Float,
        val toRadiusPx: Float,
        val fromElevationPx: Float,
        val startSheetRect: HeroRect,
        val endSheetRect: HeroRect,
        val startBadgeAlpha: Float,
        val showAudioBadge: Boolean,
        val maxElevationPx: Float
    )

    private class DynamicRoundRectOutlineProvider(
        var cornerRadiusPx: Float = 0f
    ) : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return
            val clamped = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
            outline.setRoundRect(0, 0, w, h, clamped)
            outline.alpha = 1f
        }
    }

    private class SheetRectOutlineProvider : ViewOutlineProvider() {
        var isCustomClip: Boolean = false
        var leftPx: Float = 0f
        var topPx: Float = 0f
        var rightPx: Float = 0f
        var bottomPx: Float = 0f
        var cornerRadiusPx: Float = 0f

        override fun getOutline(view: View, outline: Outline) {
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return
            if (!isCustomClip) {
                outline.setRect(0, 0, w, h)
                outline.alpha = 1f
                return
            }
            val l = leftPx.toInt().coerceIn(0, w - 1)
            val t = round(topPx).toInt().coerceIn(0, h - 1)
            val r = ceil(rightPx.toDouble()).toInt().coerceIn(l + 1, w)
            val b = ceil(bottomPx.toDouble()).toInt().coerceIn(t + 1, h)
            val rad = cornerRadiusPx.coerceIn(0f, minOf(r - l, b - t) / 2f)
            if (rad <= 0.5f) {
                outline.setRect(l, t, r, b)
            } else {
                outline.setRoundRect(l, t, r, b, rad)
            }
            outline.alpha = 1f
        }
    }

    private data class InterruptedHeroSnapshot(
        val rect: HeroRect,
        val visualRadiusPx: Float,
        val elevationPx: Float,
        val drawable: Drawable?
    )

    private val heroOutlineProvider = DynamicRoundRectOutlineProvider()
    private val sheetOutlineProvider = SheetRectOutlineProvider()

    private var heroAnimator: ValueAnimator? = null
    private var enterPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var activeHeroRect: HeroRect? = null
    private var activeHeroVisualRadiusPx: Float = 0f
    private var activeHeroElevationPx: Float = 0f

    var originRect: Rect? = null
    var originCardRect: Rect? = null
    var pullDismissSession: CollapseTransitionSession? = null
    var pullDismissProgress: Float = 0f

    val isHeroAnimatorRunning: Boolean
        get() = heroAnimator?.isRunning == true

    fun setupOutlines() {
        binding.heroTransitionCard.outlineProvider = heroOutlineProvider
        binding.heroTransitionCard.clipToOutline = true
        binding.heroTransitionLayer.translationZ = 24f * context.resources.displayMetrics.density
        binding.playerSheet.outlineProvider = sheetOutlineProvider
        binding.playerSheet.clipToOutline = true
    }

    fun startEnterAnimation() {
        if (!CairnMotion.areAnimatorsEnabled(context)) {
            CairnMotion.dismissOriginDialogSilently()
            return
        }
        val origin = originRect
        clearEnterPreDrawListener()
        var deferredFrames = 0
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (isClosing() || !isActive()) {
                    clearEnterPreDrawListener()
                    return true
                }
                val needsLayout = binding.playerRoot.isLayoutRequested ||
                    binding.coverCard.isLayoutRequested ||
                    binding.coverCard.width <= 0 ||
                    binding.coverCard.height <= 0
                if (needsLayout && deferredFrames < 2) {
                    deferredFrames++
                    return false
                }
                clearEnterPreDrawListener()
                if (origin != null && !isShowingLyrics() && binding.coverCard.width > 0 && binding.coverCard.height > 0) {
                    animateHeroEnter(origin)
                } else {
                    val startY = binding.playerRoot.height.toFloat()
                        .takeIf { it > 0f } ?: context.resources.displayMetrics.heightPixels.toFloat()
                    val sheet = binding.playerSheet
                    sheet.translationY = startY
                    heroAnimator?.cancel()
                    var cancelled = false
                    heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = CairnMotion.DURATION_PLAYER_ENTER
                        interpolator = CairnMotion.pageInterpolator
                        addUpdateListener { anim ->
                            sheet.translationY = lerp(startY, 0f, anim.animatedValue as Float)
                        }
                        doOnCancel { cancelled = true }
                        doOnEnd {
                            if (!cancelled) {
                                CairnMotion.dismissOriginDialogSilently()
                                resetCoverPresentation()
                            }
                        }
                        start()
                    }
                }
                return true
            }
        }
        enterPreDrawListener = listener
        binding.playerRoot.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun clearEnterPreDrawListener() {
        val listener = enterPreDrawListener ?: return
        enterPreDrawListener = null
        val vto = binding.playerRoot.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(listener)
        }
    }

    private fun animateHeroEnter(origin: Rect) {
        val density = context.resources.displayMetrics.density
        val startRadiusPx = 4f * density
        val endElevationPx = getRestCoverElevationPx()

        val fromRect = screenRectToRoot(origin)
        val unscaledToRect = restingCoverUnscaledRectInRoot()
        val baseW = unscaledToRect.width.coerceAtLeast(1f)
        val baseH = unscaledToRect.height.coerceAtLeast(1f)

        seedHeroImageForEnter()
        audioBadgeController.syncHeroAudioBadge(visible = true)
        binding.heroTransitionAudioBadge.alpha = 0f
        prepareHeroCard(baseW, baseH)

        binding.coverCard.visibility = View.INVISIBLE
        binding.heroTransitionLayer.visibility = View.VISIBLE
        CairnMotion.isPlayerTransitionRunning = true
        CairnMotion.hideHeroOrigin()

        val rootW = binding.playerRoot.width.toFloat()
            .takeIf { it > 0f } ?: context.resources.displayMetrics.widthPixels.toFloat()
        val rootH = binding.playerRoot.height.toFloat()
            .takeIf { it > 0f } ?: context.resources.displayMetrics.heightPixels.toFloat()
        val canLiftMiniPlayer = originCardRect != null
        val startSheetRect = originCardRect?.let(::screenRectToRoot) ?: HeroRect(
            left = 0f,
            top = (fromRect.top - 16f * density).coerceIn(rootH * 0.64f, rootH * 0.86f),
            right = rootW,
            bottom = (fromRect.bottom + 16f * density).coerceIn(rootH * 0.78f, rootH)
        )
        val endSheetRect = HeroRect(0f, 0f, rootW, rootH)
        val maxMiniLiftPx = MAX_MINI_LIFT_DP * density
        val travelToTopPx = (startSheetRect.top - endSheetRect.top).coerceAtLeast(1f)
        val dockFadeOpenP = (maxMiniLiftPx / travelToTopPx).coerceIn(0.02f, 0.12f)
        CairnMotion.hostMiniPlayerSurfaceColor()?.let { color ->
            binding.sheetSurfaceOverlay.setBackgroundColor(color)
        }

        fun applyEnterProgress(openP: Float, elapsedFraction: Float) {
            val p = openP.coerceIn(0f, 1f)
            val currentTargetScale = getPlayPauseCoverScale()
            val toRect = scaledRectAroundCenter(unscaledToRect, currentTargetScale)
            val endRadiusPx = 8f * density * currentTargetScale
            val targetElevationPx = getRestCoverElevationPx()

            val frame = HeroCoverTransitionMath.evaluateArcFrame(
                from = fromRect,
                to = toRect,
                baseWidth = baseW,
                baseHeight = baseH,
                fromRadiusPx = startRadiusPx,
                toRadiusPx = endRadiusPx,
                t = p,
                ctrlBiasX = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_X,
                ctrlBiasY = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_Y
            )

            val l = lerp(startSheetRect.left, endSheetRect.left, p)
            val top = lerp(startSheetRect.top, endSheetRect.top, p)
            val r = lerp(startSheetRect.right, endSheetRect.right, p)
            val navDockFrac = p.coerceIn(0f, 1f)
            val bottom = lerp(startSheetRect.bottom, endSheetRect.bottom, navDockFrac)
            val miniLiftPx = if (canLiftMiniPlayer) {
                (startSheetRect.top - top).coerceIn(0f, maxMiniLiftPx)
            } else {
                0f
            }
            CairnMotion.updateHostChromeForPlayerProgress(navDockFrac, miniLiftPx)
            val sheetAlpha = HeroCoverTransitionMath.smoothstep(0f, dockFadeOpenP, p)
            val surfaceBlendAlpha = 1f - HeroCoverTransitionMath.smoothstep(0f, SURFACE_BLEND_END_FRACTION, elapsedFraction)
            val scrimAlpha = 0.32f * HeroCoverTransitionMath.smoothstep(0.05f, 0.85f, p)
            applySheetBoundsFrame(l, top, r, bottom, 0f, sheetAlpha, scrimAlpha, 0f, surfaceBlendAlpha)

            val contentY = top * 0.85f
            val contentAlpha = HeroCoverTransitionMath.smoothstep(0.42f, 0.88f, p)
            binding.playerContentContainer.translationY = contentY
            binding.playerContentContainer.alpha = contentAlpha
            binding.waveformView.translationY = contentY
            binding.waveformView.alpha = contentAlpha

            val elevation = HeroCoverTransitionMath.enterElevation(0f, targetElevationPx, p)
            applyHeroFrame(frame, elevation, endElevationPx.coerceAtLeast(targetElevationPx))
            if (binding.heroTransitionAudioBadge.visibility == View.VISIBLE) {
                binding.heroTransitionAudioBadge.alpha = HeroCoverTransitionMath.smoothstep(0.45f, 0.92f, p)
            }
        }
        applyEnterProgress(0f, 0f)

        heroAnimator?.cancel()
        var cancelled = false
        heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CairnMotion.DURATION_PLAYER_ENTER
            interpolator = CairnMotion.pageInterpolator
            addUpdateListener { anim ->
                val elapsedFrac = if (anim.duration > 0L) {
                    (anim.currentPlayTime.toFloat() / anim.duration.toFloat()).coerceIn(0f, 1f)
                } else {
                    1f
                }
                applyEnterProgress(anim.animatedValue as Float, elapsedFrac)
            }
            doOnCancel { cancelled = true }
            doOnEnd {
                if (!cancelled) {
                    CairnMotion.isPlayerTransitionRunning = false
                    CairnMotion.resetHostChrome()
                    CairnMotion.revealHeroOrigin()
                    CairnMotion.dismissOriginDialogSilently()
                    resetCoverPresentation()
                    onEnterFinishedCaptureRestGeometry()
                }
            }
            start()
        }
    }

    fun closePlayer() {
        if (isClosing()) return
        setClosing(true)

        val interruptedHero = if (binding.heroTransitionLayer.visibility == View.VISIBLE && activeHeroRect != null) {
            InterruptedHeroSnapshot(
                rect = activeHeroRect!!,
                visualRadiusPx = activeHeroVisualRadiusPx,
                elevationPx = activeHeroElevationPx,
                drawable = binding.heroTransitionImage.drawable
            )
        } else {
            null
        }

        onCancelOtherAnimators(false)
        CairnMotion.revealHeroOrigin()
        CairnMotion.dismissOriginDialogSilently()

        if (!CairnMotion.areAnimatorsEnabled(context)) {
            CairnMotion.isPlayerTransitionRunning = false
            CairnMotion.revealHeroReturnTarget()
            onFinishActivity()
            return
        }

        val session = createCollapseSession(interruptedHero = interruptedHero)
        if (session != null) {
            prepareCollapseSessionViews(session)
            animateCollapseDismiss(session, startProgress = 0f, velocityY = 0f)
        } else {
            val startY = binding.playerSheet.translationY
            val endY = binding.playerRoot.height.toFloat()
                .takeIf { it > 0f } ?: context.resources.displayMetrics.heightPixels.toFloat()
            var cancelled = false
            heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = CairnMotion.DURATION_PLAYER_EXIT
                interpolator = CairnMotion.playerExitInterpolator
                addUpdateListener { anim ->
                    binding.playerSheet.translationY = lerp(startY, endY, anim.animatedValue as Float)
                }
                doOnCancel { cancelled = true }
                doOnEnd {
                    if (!cancelled && isActive()) {
                        CairnMotion.isPlayerTransitionRunning = false
                        CairnMotion.revealHeroReturnTarget()
                        onFinishActivity()
                    }
                }
                start()
            }
        }
    }

    fun beginInteractivePullDismissSession(): CollapseTransitionSession? {
        if (!CairnMotion.areAnimatorsEnabled(context)) return null
        val session = createCollapseSession(interruptedHero = null) ?: return null
        prepareCollapseSessionViews(session)
        applyCollapseFrame(session, 0f)
        return session
    }

    private fun createCollapseSession(
        interruptedHero: InterruptedHeroSnapshot?
    ): CollapseTransitionSession? {
        val density = context.resources.displayMetrics.density
        val showingLyrics = isShowingLyrics()
        val playPauseCoverScale = getPlayPauseCoverScale()
        val heroView = if (showingLyrics) binding.miniHeaderCover else binding.coverCard
        val canUseHero = interruptedHero != null ||
            (heroView.visibility == View.VISIBLE && heroView.width > 0 && heroView.height > 0)
        if (!canUseHero) return null

        val returnRect = CairnMotion.captureHeroReturnRect() ?: return null
        val returnCardRect = CairnMotion.captureHeroReturnCardRect()
        val toRect = screenRectToRoot(returnRect)
        val rootW = binding.playerRoot.width.toFloat()
            .takeIf { it > 0f } ?: context.resources.displayMetrics.widthPixels.toFloat()
        val rootH = binding.playerRoot.height.toFloat()
            .takeIf { it > 0f } ?: context.resources.displayMetrics.heightPixels.toFloat()

        val fromRect = interruptedHero?.rect ?: if (showingLyrics) {
            unscaledLayoutRectInRoot(binding.miniHeaderCover) ?: viewRectInRoot(heroView)
        } else {
            restingCoverRectInRoot()
        }
        val baseSizeRect = if (showingLyrics) fromRect else restingCoverUnscaledRectInRoot()
        val baseW = maxOf(baseSizeRect.width, toRect.width).coerceAtLeast(1f)
        val baseH = maxOf(baseSizeRect.height, toRect.height).coerceAtLeast(1f)

        val endSheetRect = returnCardRect?.let(::screenRectToRoot) ?: HeroRect(
            left = 0f,
            top = (toRect.top - 12f * density).coerceIn(rootH * 0.64f, rootH * 0.88f),
            right = rootW,
            bottom = (toRect.bottom + 12f * density).coerceIn(rootH * 0.78f, rootH)
        )

        return CollapseTransitionSession(
            heroView = heroView,
            fromCoverRect = fromRect,
            toCoverRect = toRect,
            baseW = baseW,
            baseH = baseH,
            fromRadiusPx = interruptedHero?.visualRadiusPx
                ?: if (showingLyrics) 4f * density else 8f * density * playPauseCoverScale,
            toRadiusPx = 4f * density,
            fromElevationPx = interruptedHero?.elevationPx
                ?: if (showingLyrics) 0f else binding.coverCard.cardElevation,
            startSheetRect = HeroRect(0f, 0f, rootW, rootH),
            endSheetRect = endSheetRect,
            startBadgeAlpha = if (!showingLyrics) binding.coverAudioBadge.alpha else 0f,
            showAudioBadge = !showingLyrics,
            maxElevationPx = 8f * density
        )
    }

    private fun prepareCollapseSessionViews(session: CollapseTransitionSession) {
        val drawable = if (isShowingLyrics()) binding.miniHeaderCover.drawable else binding.playerCover.drawable
        if (binding.heroTransitionImage.drawable == null || drawable != null) {
            binding.heroTransitionImage.setImageDrawable(drawable)
        }
        CairnMotion.hostMiniPlayerSurfaceColor()?.let { color ->
            binding.sheetSurfaceOverlay.setBackgroundColor(color)
        }
        audioBadgeController.syncHeroAudioBadge(visible = session.showAudioBadge)
        prepareHeroCard(session.baseW, session.baseH)
        session.heroView.visibility = View.INVISIBLE
        binding.heroTransitionLayer.visibility = View.VISIBLE
        CairnMotion.isPlayerTransitionRunning = true
        CairnMotion.hideHeroReturnTarget()
    }

    fun applyCollapseFrame(
        session: CollapseTransitionSession,
        collapseProgress: Float,
        surfaceBlendProgress: Float = collapseProgress
    ) {
        val openP = (1f - collapseProgress).coerceIn(0f, 1f)
        val closeP = 1f - openP
        val density = context.resources.displayMetrics.density
        val maxMiniLiftPx = MAX_MINI_LIFT_DP * density
        val travelToTopPx = (session.endSheetRect.top - session.startSheetRect.top).coerceAtLeast(1f)
        val dockFadeOpenP = (maxMiniLiftPx / travelToTopPx).coerceIn(0.02f, 0.12f)

        val frame = HeroCoverTransitionMath.evaluateArcFrame(
            from = session.toCoverRect,
            to = session.fromCoverRect,
            baseWidth = session.baseW,
            baseHeight = session.baseH,
            fromRadiusPx = session.toRadiusPx,
            toRadiusPx = session.fromRadiusPx,
            t = openP,
            ctrlBiasX = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_X,
            ctrlBiasY = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_Y
        )

        val l = lerp(session.endSheetRect.left, session.startSheetRect.left, openP)
        val top = lerp(session.endSheetRect.top, session.startSheetRect.top, openP)
        val r = lerp(session.endSheetRect.right, session.startSheetRect.right, openP)
        val navDockFrac = openP.coerceIn(0f, 1f)
        val bottom = lerp(session.endSheetRect.bottom, session.startSheetRect.bottom, navDockFrac)
        val miniLiftPx = (session.endSheetRect.top - top).coerceIn(0f, maxMiniLiftPx)
        CairnMotion.updateHostChromeForPlayerProgress(navDockFrac, miniLiftPx, collapseRevealProgress = surfaceBlendProgress)

        val sheetAlpha = HeroCoverTransitionMath.smoothstep(0f, dockFadeOpenP, openP)
        val surfaceBlendAlpha = HeroCoverTransitionMath.smoothstep(0f, SURFACE_BLEND_END_FRACTION, surfaceBlendProgress)
        val scrimAlpha = 0.32f * HeroCoverTransitionMath.smoothstep(0.05f, 0.85f, openP)
        applySheetBoundsFrame(l, top, r, bottom, 0f, sheetAlpha, scrimAlpha, 0f, surfaceBlendAlpha)

        val contentY = (top - session.startSheetRect.top) * 0.85f
        val contentAlpha = HeroCoverTransitionMath.smoothstep(0.42f, 0.88f, openP)
        binding.playerContentContainer.translationY = contentY
        binding.playerContentContainer.alpha = contentAlpha
        binding.waveformView.translationY = contentY
        binding.waveformView.alpha = contentAlpha

        val elevation = HeroCoverTransitionMath.exitElevation(session.fromElevationPx, 0f, closeP)
        applyHeroFrame(frame, elevation, session.maxElevationPx)
        if (session.showAudioBadge && binding.heroTransitionAudioBadge.visibility == View.VISIBLE) {
            binding.heroTransitionAudioBadge.alpha =
                (session.startBadgeAlpha * HeroCoverTransitionMath.smoothstep(0.45f, 0.92f, openP)).coerceIn(0f, 1f)
        }
    }

    fun animateCollapseDismiss(
        session: CollapseTransitionSession,
        startProgress: Float,
        velocityY: Float
    ) {
        val startP = startProgress.coerceIn(0f, 1f)
        applyCollapseFrame(session, startP)

        val remaining = (1f - startP).coerceAtLeast(0.01f)
        val speedFactor = (1f - (abs(velocityY) / (3600f * context.resources.displayMetrics.density)))
            .coerceIn(0.60f, 1f)
        val animDuration = (CairnMotion.DURATION_PLAYER_EXIT * remaining * speedFactor)
            .toLong()
            .coerceIn(150L, CairnMotion.DURATION_PLAYER_EXIT)

        pullDismissSession = null
        pullDismissProgress = 0f
        var cancelled = false
        heroAnimator = ValueAnimator.ofFloat(startP, 1f).apply {
            duration = animDuration
            interpolator = if (startP > 0.05f) CairnMotion.decelerateInterpolator else CairnMotion.playerExitInterpolator
            addUpdateListener { anim ->
                val elapsedFrac = if (anim.duration > 0L) {
                    (anim.currentPlayTime.toFloat() / anim.duration.toFloat()).coerceIn(0f, 1f)
                } else {
                    1f
                }
                val blendProgress = lerp(startP, 1f, elapsedFrac)
                applyCollapseFrame(session, anim.animatedValue as Float, surfaceBlendProgress = blendProgress)
            }
            doOnCancel { cancelled = true }
            doOnEnd {
                if (!cancelled && isActive()) {
                    CairnMotion.isPlayerTransitionRunning = false
                    CairnMotion.resetHostChrome()
                    CairnMotion.revealHeroOrigin()
                    CairnMotion.revealHeroReturnTarget()
                    binding.playerRoot.postOnAnimation {
                        if (isActive()) {
                            onFinishActivity()
                        }
                    }
                }
            }
            start()
        }
    }

    private fun seedHeroImageForEnter() {
        val current = binding.playerCover.drawable
        val seeded = if (current is BitmapDrawable) {
            current
        } else {
            CairnMotion.peekHeroOriginDrawable(context) ?: current
        }
        binding.heroTransitionImage.setImageDrawable(seeded)
    }

    fun screenRectToRoot(rect: Rect): HeroRect {
        val rootLoc = IntArray(2)
        binding.playerRoot.getLocationOnScreen(rootLoc)
        return HeroRect(
            left = (rect.left - rootLoc[0]).toFloat(),
            top = (rect.top - rootLoc[1]).toFloat(),
            right = (rect.right - rootLoc[0]).toFloat(),
            bottom = (rect.bottom - rootLoc[1]).toFloat()
        )
    }

    fun viewRectInRoot(view: View): HeroRect {
        val rootLoc = IntArray(2)
        val viewLoc = IntArray(2)
        binding.playerRoot.getLocationOnScreen(rootLoc)
        view.getLocationOnScreen(viewLoc)
        val left = (viewLoc[0] - rootLoc[0]).toFloat()
        val top = (viewLoc[1] - rootLoc[1]).toFloat()
        val w = view.width * view.scaleX
        val h = view.height * view.scaleY
        return HeroRect(
            left = left,
            top = top,
            right = left + w,
            bottom = top + h
        )
    }

    fun scaledRectAroundCenter(rect: HeroRect, scale: Float): HeroRect {
        val cx = rect.centerX
        val cy = rect.centerY
        val halfW = (rect.width * scale) / 2f
        val halfH = (rect.height * scale) / 2f
        return HeroRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
    }

    fun prepareHeroCard(baseW: Float, baseH: Float) {
        val w = baseW.toInt().coerceAtLeast(1)
        val h = baseH.toInt().coerceAtLeast(1)
        val lp = binding.heroTransitionCard.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.START
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            binding.heroTransitionCard.layoutParams = lp
        }
        binding.heroTransitionCard.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        binding.heroTransitionCard.layout(0, 0, w, h)
        binding.heroTransitionCard.pivotX = w / 2f
        binding.heroTransitionCard.pivotY = h / 2f
    }

    fun applyHeroFrame(
        frame: HeroFrame,
        elevationPx: Float,
        maxElevationPx: Float,
        shadowAlphaOverride: Int? = null
    ) {
        val card = binding.heroTransitionCard
        card.translationX = frame.translationX
        card.translationY = frame.translationY
        card.scaleX = frame.scaleX
        card.scaleY = frame.scaleY
        heroOutlineProvider.cornerRadiusPx = frame.unscaledCornerRadiusPx
        card.invalidateOutline()
        applyHardwareShadow(card, elevationPx, maxElevationPx, shadowAlphaOverride)

        activeHeroRect = frame.rect
        activeHeroVisualRadiusPx = frame.visualRadiusPx
        activeHeroElevationPx = elevationPx
    }

    fun clearActiveHeroState() {
        binding.heroTransitionLayer.visibility = View.INVISIBLE
        binding.heroTransitionImage.setImageDrawable(null)
        binding.heroTransitionAudioBadge.visibility = View.GONE
        binding.heroTransitionAudioBadge.alpha = 1f
        activeHeroRect = null
        activeHeroVisualRadiusPx = 0f
        activeHeroElevationPx = 0f
    }

    private fun applyHardwareShadow(
        view: View,
        elevationPx: Float,
        maxElevationPx: Float,
        shadowAlphaOverride: Int? = null
    ) {
        val clampedElevation = elevationPx.coerceAtLeast(0f)
        view.translationZ = 0f
        if (view is MaterialCardView) {
            view.cardElevation = clampedElevation
        } else {
            view.elevation = clampedElevation
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val alpha = shadowAlphaOverride?.coerceIn(0, 255)
                ?: HeroCoverTransitionMath.shadowAlpha(clampedElevation, maxElevationPx)
            val shadowColor = alpha shl 24
            view.outlineAmbientShadowColor = shadowColor
            view.outlineSpotShadowColor = shadowColor
        }
    }

    fun resetShadowColors(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            view.outlineAmbientShadowColor = Color.BLACK
            view.outlineSpotShadowColor = Color.BLACK
        }
    }

    fun resetCoverPresentation() {
        val density = context.resources.displayMetrics.density
        val playPauseCoverScale = getPlayPauseCoverScale()
        clearActiveHeroState()

        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.translationZ = 0f
        binding.coverCard.scaleX = playPauseCoverScale
        binding.coverCard.scaleY = playPauseCoverScale
        binding.coverCard.alpha = 1f
        binding.coverCard.radius = 8f * density
        binding.coverCard.cardElevation = getRestCoverElevationPx()
        resetShadowColors(binding.coverCard)

        binding.coverPrevCard.visibility = View.INVISIBLE
        binding.coverPrevCard.translationX = 0f
        binding.coverPrevCard.scaleX = playPauseCoverScale
        binding.coverPrevCard.scaleY = playPauseCoverScale
        binding.coverPrevCard.alpha = 1f

        binding.coverNextCard.visibility = View.INVISIBLE
        binding.coverNextCard.translationX = 0f
        binding.coverNextCard.scaleX = playPauseCoverScale
        binding.coverNextCard.scaleY = playPauseCoverScale
        binding.coverNextCard.alpha = 1f

        binding.miniHeaderCover.visibility = View.VISIBLE
        binding.miniHeaderCover.translationZ = 0f
        binding.miniHeaderCover.elevation = 0f
        resetShadowColors(binding.miniHeaderCover)

        binding.playerBackdrop.translationY = 0f
        binding.playerBackdrop.alpha = 1f
        binding.dynamicBackgroundView.translationY = 0f
        binding.dynamicBackgroundView.alpha = 1f
        binding.waveformView.translationY = 0f
        binding.waveformView.alpha = 1f
        binding.playerContentContainer.translationY = 0f
        binding.playerContentContainer.alpha = 1f
        resetSheetBounds()
        for (v in secondaryEnterFadeViews()) {
            v.alpha = 1f
        }
        binding.coverAudioBadge.animate().cancel()
        binding.coverAudioBadge.alpha = 1f
    }

    private fun applySheetBoundsFrame(
        leftPx: Float,
        topPx: Float,
        rightPx: Float,
        bottomPx: Float,
        cornerRadiusPx: Float,
        alpha: Float,
        scrimAlpha: Float = 0f,
        elevationPx: Float = 0f,
        surfaceBlendAlpha: Float = 0f
    ) {
        sheetOutlineProvider.isCustomClip = true
        sheetOutlineProvider.leftPx = leftPx
        sheetOutlineProvider.topPx = topPx
        sheetOutlineProvider.rightPx = rightPx
        sheetOutlineProvider.bottomPx = bottomPx
        sheetOutlineProvider.cornerRadiusPx = cornerRadiusPx
        binding.playerSheet.alpha = alpha.coerceIn(0f, 1f)
        binding.playerSheet.elevation = elevationPx.coerceAtLeast(0f)
        binding.playerSheet.invalidateOutline()
        binding.sheetSurfaceOverlay.alpha = surfaceBlendAlpha.coerceIn(0f, 1f)
        binding.playerScrim.alpha = scrimAlpha.coerceIn(0f, 1f)
    }

    private fun resetSheetBounds() {
        sheetOutlineProvider.isCustomClip = false
        sheetOutlineProvider.cornerRadiusPx = 0f
        binding.playerSheet.translationY = 0f
        binding.playerSheet.alpha = 1f
        binding.playerSheet.elevation = 0f
        binding.playerSheet.invalidateOutline()
        binding.sheetSurfaceOverlay.alpha = 0f
        binding.playerScrim.alpha = 0f
    }

    private fun secondaryEnterFadeViews(): List<View> = listOf(
        binding.playerTopBar,
        binding.coverMetaGroup,
        binding.waveformView,
        binding.seekSection,
        binding.transportSection,
        binding.bottomActionBar
    )

    fun cancelAnimators() {
        clearEnterPreDrawListener()
        heroAnimator?.cancel()
        heroAnimator = null
        clearActiveHeroState()
        pullDismissSession = null
        pullDismissProgress = 0f
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    companion object {
        private const val MAX_MINI_LIFT_DP = 24f
        private const val SURFACE_BLEND_END_FRACTION = 0.45f
    }
}
