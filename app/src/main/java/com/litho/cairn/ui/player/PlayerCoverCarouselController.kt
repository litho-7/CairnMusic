package com.litho.cairn.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.Choreographer
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.ImageView
import com.google.android.material.card.MaterialCardView
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.player.PlaybackUiState
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnMotion
import kotlin.math.abs

internal class PlayerCoverCarouselController(
    private val context: Context,
    private val binding: ActivityPlayerBinding,
    private val locator: CairnServiceLocator,
    private val touchSlop: Int,
    private val coverArtworkSizePx: Int,
    private val isActive: () -> Boolean,
    private val canHandleGesture: () -> Boolean,
    private val getPlayPauseCoverScale: () -> Float,
    private val getRestCoverElevationPx: () -> Float,
    private val getLastLoadedTrackId: () -> String?,
    private val setLastLoadedTrackId: (String?) -> Unit,
    private val onCoverTap: () -> Unit,
    private val onMainCoverLoaded: (trackId: String?, bitmap: Bitmap?) -> Unit
) {

    private var isCoverDragging = false
    private var isCoverSettling = false
    private var coverSwipeOffsetPx = 0f
    private var pendingSwipeDirection = 0 // -1: next, +1: prev, 0: snap-back
    private var pendingSwipeTargetTrackId: String? = null
    private var boundPrevTrackId: String? = null
    private var boundNextTrackId: String? = null
    private var activeCoverSpring: CoverSwipePhysics.CriticallyDampedSpring? = null
    private var coverSpringStartNanos = 0L
    private var swipeVelocityTracker: VelocityTracker? = null
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var dragAnchorX = 0f
    private var dragAnchorOffsetPx = 0f
    private var hasMovedSinceDown = false
    private var caughtSettlingOnDown = false

    val isDragging: Boolean get() = isCoverDragging
    val isSettling: Boolean get() = isCoverSettling
    val pendingDirection: Int get() = pendingSwipeDirection
    val pendingTargetTrackId: String? get() = pendingSwipeTargetTrackId

    private val coverSpringFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val spring = activeCoverSpring ?: return
            if (!isActive()) {
                activeCoverSpring = null
                isCoverSettling = false
                return
            }
            val elapsedSec = ((frameTimeNanos - coverSpringStartNanos).coerceAtLeast(0L)) / 1_000_000_000f
            val sample = spring.sample(elapsedSec)
            coverSwipeOffsetPx = sample.position
            applyCarouselTransforms(sample.position)

            if (sample.settled) {
                activeCoverSpring = null
                isCoverSettling = false
                completeCoverSwipeSettle()
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun setupGestures() {
        val flingVelocityThreshold = 360f * context.resources.displayMetrics.density

        binding.coverFrame.onInterceptTouch = onIntercept@{ ev ->
            if (!canHandleGesture()) return@onIntercept false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipeDownX = ev.rawX
                    swipeDownY = ev.rawY
                    hasMovedSinceDown = false
                    caughtSettlingOnDown = false
                    swipeVelocityTracker?.recycle()
                    swipeVelocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }

                    if (isCoverSettling) {
                        catchRunningCoverSpringOnDown()
                        caughtSettlingOnDown = true
                        return@onIntercept true
                    }
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    swipeVelocityTracker?.addMovement(ev)
                    val dx = ev.rawX - swipeDownX
                    val dy = ev.rawY - swipeDownY
                    if (!isCoverDragging && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                        beginCoverHorizontalDrag(ev.rawX)
                        return@onIntercept true
                    }
                    isCoverDragging
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isCoverDragging && !caughtSettlingOnDown) {
                        recycleSwipeVelocityTracker()
                    }
                    false
                }
                else -> false
            }
        }

        binding.coverFrame.onTouch = onTouch@{ ev ->
            if (!canHandleGesture() && !isCoverDragging) return@onTouch false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> true
                MotionEvent.ACTION_MOVE -> {
                    swipeVelocityTracker?.addMovement(ev)
                    val dxFromDown = ev.rawX - swipeDownX
                    val dyFromDown = ev.rawY - swipeDownY
                    if (abs(dxFromDown) > touchSlop || abs(dyFromDown) > touchSlop) {
                        hasMovedSinceDown = true
                    }
                    if (!isCoverDragging) {
                        if (abs(dxFromDown) > touchSlop && abs(dxFromDown) > abs(dyFromDown) * 1.15f) {
                            beginCoverHorizontalDrag(ev.rawX)
                        } else {
                            return@onTouch caughtSettlingOnDown
                        }
                    }
                    val rawOffset = dragAnchorOffsetPx + (ev.rawX - dragAnchorX)
                    coverSwipeOffsetPx = applyCarouselResistanceIfNeeded(rawOffset)
                    applyCarouselTransforms(coverSwipeOffsetPx)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    swipeVelocityTracker?.addMovement(ev)
                    swipeVelocityTracker?.computeCurrentVelocity(1000)
                    val vx = swipeVelocityTracker?.xVelocity ?: 0f
                    recycleSwipeVelocityTracker()

                    val wasDragging = isCoverDragging
                    val wasCaught = caughtSettlingOnDown
                    isCoverDragging = false
                    caughtSettlingOnDown = false

                    if (!wasDragging && !wasCaught) return@onTouch false

                    if (ev.actionMasked == MotionEvent.ACTION_CANCEL || (wasCaught && !hasMovedSinceDown)) {
                        settleCoverSpring(targetDirection = 0, velocityPxPerSec = 0f, isProgrammatic = false)
                        return@onTouch true
                    }

                    val stride = computeCoverStridePx()
                    val state = locator.playbackController.state.value
                    val direction = CoverSwipePhysics.decideTargetDirection(
                        offsetPx = coverSwipeOffsetPx,
                        velocityPxPerSec = vx,
                        stridePx = stride,
                        flingVelocityThresholdPxPerSec = flingVelocityThreshold,
                        canGoPrev = state.previousTrack != null,
                        canGoNext = state.nextTrack != null
                    )
                    settleCoverSpring(
                        targetDirection = direction,
                        velocityPxPerSec = vx,
                        isProgrammatic = false
                    )
                    true
                }
                else -> false
            }
        }

        binding.coverCard.setOnClickListener {
            if (!isCoverDragging && !isCoverSettling) {
                onCoverTap()
            }
        }
    }

    fun triggerProgrammaticCoverSwipe(goNext: Boolean) {
        val state = locator.playbackController.state.value
        val targetTrack = if (goNext) state.nextTrack else state.previousTrack
        if (!canHandleGesture() || targetTrack == null || !CairnMotion.areAnimatorsEnabled(context)) {
            if (goNext) {
                locator.playbackController.skipToNext()
            } else {
                locator.playbackController.skipToPrevious()
            }
            return
        }
        if (isCoverDragging) return
        if (isCoverSettling) {
            finishImmediately()
        }
        syncAdjacentCovers(locator.playbackController.state.value)
        coverSwipeOffsetPx = 0f
        settleCoverSpring(
            targetDirection = if (goNext) -1 else 1,
            velocityPxPerSec = 0f,
            isProgrammatic = true
        )
    }

    fun resetCarouselToRest() {
        val scale = getPlayPauseCoverScale()
        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.scaleX = scale
        binding.coverCard.scaleY = scale
        binding.coverCard.cardElevation = getRestCoverElevationPx()
        binding.coverCard.alpha = 1f

        binding.coverPrevCard.visibility = View.INVISIBLE
        binding.coverPrevCard.translationX = 0f
        binding.coverPrevCard.scaleX = scale
        binding.coverPrevCard.scaleY = scale
        binding.coverPrevCard.alpha = 1f

        binding.coverNextCard.visibility = View.INVISIBLE
        binding.coverNextCard.translationX = 0f
        binding.coverNextCard.scaleX = scale
        binding.coverNextCard.scaleY = scale
        binding.coverNextCard.alpha = 1f
    }

    fun finishImmediately() {
        Choreographer.getInstance().removeFrameCallback(coverSpringFrameCallback)
        activeCoverSpring = null
        recycleSwipeVelocityTracker()
        val wasActive = isCoverDragging || isCoverSettling || pendingSwipeDirection != 0 || coverSwipeOffsetPx != 0f
        isCoverDragging = false
        isCoverSettling = false
        caughtSettlingOnDown = false
        hasMovedSinceDown = false
        if (!wasActive) {
            CairnTheme.setCoverTransitionsDeferred(false)
            return
        }
        finalizeSwipeState()
    }

    fun syncAdjacentCovers(state: PlaybackUiState) {
        if (pendingSwipeDirection != 0) {
            state.previousTrack?.let { locator.artworkLoader.preload(it, coverArtworkSizePx) }
            state.nextTrack?.let { locator.artworkLoader.preload(it, coverArtworkSizePx) }
            return
        }
        val prevTrack = state.previousTrack
        val nextTrack = state.nextTrack
        if (prevTrack?.id != boundPrevTrackId) {
            boundPrevTrackId = prevTrack?.id
            bindNeighborCover(binding.playerCoverPrev, prevTrack)
        }
        if (nextTrack?.id != boundNextTrackId) {
            boundNextTrackId = nextTrack?.id
            bindNeighborCover(binding.playerCoverNext, nextTrack)
        }
        prevTrack?.let { locator.artworkLoader.preload(it, coverArtworkSizePx) }
        nextTrack?.let { locator.artworkLoader.preload(it, coverArtworkSizePx) }
    }

    fun bindNeighborCover(imageView: ImageView, track: Track?) {
        if (track == null) {
            locator.artworkLoader.cancelLoad(imageView)
            imageView.setImageDrawable(null)
            return
        }
        locator.artworkLoader.loadInto(
            imageView = imageView,
            track = track,
            sizePx = coverArtworkSizePx
        )
    }

    fun clearAdjacentCoverViews() {
        boundPrevTrackId = null
        boundNextTrackId = null
        locator.artworkLoader.cancelLoad(binding.playerCoverPrev)
        locator.artworkLoader.cancelLoad(binding.playerCoverNext)
        binding.playerCoverPrev.setImageDrawable(null)
        binding.playerCoverNext.setImageDrawable(null)
    }

    fun destroy() {
        Choreographer.getInstance().removeFrameCallback(coverSpringFrameCallback)
        activeCoverSpring = null
        isCoverSettling = false
        recycleSwipeVelocityTracker()
    }

    private fun recycleSwipeVelocityTracker() {
        swipeVelocityTracker?.recycle()
        swipeVelocityTracker = null
    }

    private fun beginCoverHorizontalDrag(pointerRawX: Float) {
        isCoverDragging = true
        hasMovedSinceDown = true
        dragAnchorX = pointerRawX
        dragAnchorOffsetPx = coverSwipeOffsetPx
        binding.coverFrame.parent?.requestDisallowInterceptTouchEvent(true)
        CairnTheme.setCoverTransitionsDeferred(true)
        syncAdjacentCovers(locator.playbackController.state.value)
    }

    private fun catchRunningCoverSpringOnDown() {
        Choreographer.getInstance().removeFrameCallback(coverSpringFrameCallback)
        activeCoverSpring = null
        isCoverSettling = false

        if (pendingSwipeDirection != 0) {
            val stride = computeCoverStridePx()
            val promotedOffset = CoverSwipePhysics.promotedOffsetAfterSwap(
                currentOffsetPx = coverSwipeOffsetPx,
                committedDirection = pendingSwipeDirection,
                stridePx = stride
            )
            promoteIncomingCoverAtRestOrInterrupt(direction = pendingSwipeDirection, moveCurrentToOpposite = true)
            coverSwipeOffsetPx = promotedOffset
            pendingSwipeDirection = 0
            pendingSwipeTargetTrackId = null
            val state = locator.playbackController.state.value
            syncAdjacentCovers(state)
            applyCarouselTransforms(coverSwipeOffsetPx)
        }

        isCoverDragging = true
        dragAnchorX = swipeDownX
        dragAnchorOffsetPx = coverSwipeOffsetPx
        binding.coverFrame.parent?.requestDisallowInterceptTouchEvent(true)
        CairnTheme.setCoverTransitionsDeferred(true)
    }

    private fun computeCoverStridePx(): Float {
        val density = context.resources.displayMetrics.density
        val containerW = binding.coverFrame.width.toFloat()
            .takeIf { it > 0f }
            ?: binding.playerRoot.width.toFloat()
            .takeIf { it > 0f }
            ?: context.resources.displayMetrics.widthPixels.toFloat()
        val coverW = binding.coverCard.width.toFloat()
            .takeIf { it > 0f }
            ?: (280f * density)
        val shadowMargin = 16f * density
        return CoverSwipePhysics.computeStridePx(containerW, coverW, shadowMargin)
    }

    private fun applyCarouselResistanceIfNeeded(rawOffsetPx: Float): Float {
        val state = locator.playbackController.state.value
        val maxOverscroll = binding.coverCard.width.toFloat()
            .takeIf { it > 0f }
            ?.times(0.32f)
            ?: (96f * context.resources.displayMetrics.density)
        return when {
            rawOffsetPx < 0f && state.nextTrack == null ->
                CoverSwipePhysics.applyBoundaryResistance(rawOffsetPx, maxOverscroll)
            rawOffsetPx > 0f && state.previousTrack == null ->
                CoverSwipePhysics.applyBoundaryResistance(rawOffsetPx, maxOverscroll)
            else -> rawOffsetPx
        }
    }

    private fun applyCarouselTransforms(offsetPx: Float) {
        val state = locator.playbackController.state.value
        val hasPrev = state.previousTrack != null || (pendingSwipeDirection == 1 && offsetPx > 0f)
        val hasNext = state.nextTrack != null || (pendingSwipeDirection == -1 && offsetPx < 0f)
        val frame = CoverSwipePhysics.evaluateCarousel(
            offsetPx = offsetPx,
            stridePx = computeCoverStridePx(),
            hasPrev = hasPrev,
            hasNext = hasNext
        )
        applyCardTransform(binding.coverCard, frame.current)
        applyCardTransform(binding.coverPrevCard, frame.prev)
        applyCardTransform(binding.coverNextCard, frame.next)
    }

    private fun applyCardTransform(card: MaterialCardView, transform: CoverSwipePhysics.CardTransform) {
        val targetVis = if (transform.visible) View.VISIBLE else View.INVISIBLE
        if (card.visibility != targetVis) {
            card.visibility = targetVis
        }
        val baseScale = getPlayPauseCoverScale()
        val combinedScale = transform.scale * baseScale
        if (transform.visible) {
            card.translationX = transform.translationX
            card.scaleX = combinedScale
            card.scaleY = combinedScale
            card.alpha = transform.alpha
        } else {
            card.translationX = 0f
            card.scaleX = baseScale
            card.scaleY = baseScale
            card.alpha = 1f
        }
    }

    private fun settleCoverSpring(
        targetDirection: Int,
        velocityPxPerSec: Float,
        isProgrammatic: Boolean
    ) {
        Choreographer.getInstance().removeFrameCallback(coverSpringFrameCallback)
        val stride = computeCoverStridePx()
        val state = locator.playbackController.state.value
        val targetOffset = when (targetDirection) {
            -1 -> -stride
            1 -> stride
            else -> 0f
        }

        if (targetDirection != 0) {
            val targetTrack = if (targetDirection == -1) state.nextTrack else state.previousTrack
            if (targetTrack == null) {
                settleCoverSpring(0, velocityPxPerSec, isProgrammatic = false)
                return
            }
            pendingSwipeDirection = targetDirection
            pendingSwipeTargetTrackId = targetTrack.id
            CairnTheme.setCoverTransitionsDeferred(true)
            if (targetDirection == -1) {
                locator.playbackController.skipToNext()
            } else {
                locator.playbackController.skipToPreviousTrack()
            }
        } else {
            pendingSwipeDirection = 0
            pendingSwipeTargetTrackId = null
        }

        if (!CairnMotion.areAnimatorsEnabled(context)) {
            coverSwipeOffsetPx = targetOffset
            activeCoverSpring = null
            isCoverSettling = false
            completeCoverSwipeSettle()
            return
        }

        val omega = when {
            isProgrammatic -> CoverSwipePhysics.PROGRAMMATIC_OMEGA
            targetDirection == 0 -> CoverSwipePhysics.SNAP_BACK_OMEGA
            else -> CoverSwipePhysics.SETTLE_OMEGA
        }
        activeCoverSpring = CoverSwipePhysics.CriticallyDampedSpring(
            startX = coverSwipeOffsetPx,
            targetX = targetOffset,
            initialVelocityPxPerSec = velocityPxPerSec,
            baseAngularFrequency = omega
        )
        coverSpringStartNanos = System.nanoTime()
        isCoverSettling = true
        Choreographer.getInstance().postFrameCallback(coverSpringFrameCallback)
    }

    private fun completeCoverSwipeSettle() {
        finalizeSwipeState()
    }

    private fun finalizeSwipeState() {
        val direction = pendingSwipeDirection
        pendingSwipeDirection = 0
        pendingSwipeTargetTrackId = null
        coverSwipeOffsetPx = 0f

        if (direction != 0) {
            promoteIncomingCoverAtRestOrInterrupt(direction = direction, moveCurrentToOpposite = false)
        }
        resetCarouselToRest()

        val state = locator.playbackController.state.value
        val currentTrack = state.currentTrack
        setLastLoadedTrackId(currentTrack?.id)
        locator.artworkLoader.cancelLoad(binding.miniHeaderCover)
        locator.artworkLoader.loadInto(
            imageView = binding.playerCover,
            track = currentTrack,
            sizePx = coverArtworkSizePx,
            clearOnPendingLoad = false
        ) { bitmap ->
            onMainCoverLoaded(currentTrack?.id, bitmap)
        }
        syncAdjacentCovers(state)
        CairnTheme.setCoverTransitionsDeferred(false)
    }

    private fun promoteIncomingCoverAtRestOrInterrupt(direction: Int, moveCurrentToOpposite: Boolean) {
        val incomingView = if (direction == -1) binding.playerCoverNext else binding.playerCoverPrev
        val oppositeView = if (direction == -1) binding.playerCoverPrev else binding.playerCoverNext
        val currentDrawable = binding.playerCover.drawable
        val incomingDrawable = incomingView.drawable

        locator.artworkLoader.cancelLoad(binding.playerCover)
        if (incomingDrawable != null) {
            binding.playerCover.setImageDrawable(incomingDrawable)
        }
        if (moveCurrentToOpposite && currentDrawable != null) {
            locator.artworkLoader.cancelLoad(oppositeView)
            oppositeView.setImageDrawable(currentDrawable)
            if (direction == -1) {
                boundPrevTrackId = getLastLoadedTrackId()
            } else {
                boundNextTrackId = getLastLoadedTrackId()
            }
        }
        setLastLoadedTrackId(pendingSwipeTargetTrackId ?: locator.playbackController.state.value.currentTrack?.id)
    }
}
