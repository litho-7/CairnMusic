package com.litho.cairn.ui.player

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign

/**
 * Pure physics and layout math for the player's 3-card horizontal cover carousel:
 * - Stride calculation so neighboring cards and their elevation shadows sit cleanly off-screen.
 * - Hyperbolic boundary damping when dragging past the start/end of a queue.
 * - Velocity-aware commit/cancel decisions including flick-back cancellation.
 * - Critically damped analytical spring with zero-overshoot velocity continuity.
 */
object CoverSwipePhysics {

    const val INACTIVE_SCALE = 0.94f
    const val INACTIVE_ALPHA = 0.88f
    const val COMMIT_DISTANCE_RATIO = 0.28f
    const val PROJECTED_MIN_RATIO = 0.12f
    const val FLING_LOOKAHEAD_SEC = 0.14f

    const val SETTLE_OMEGA = 17.5f
    const val SNAP_BACK_OMEGA = 19.0f
    const val PROGRAMMATIC_OMEGA = 16.5f
    const val MAX_OMEGA = 55f

    const val POSITION_EPSILON_PX = 0.5f
    const val VELOCITY_EPSILON_PX_PER_SEC = 10f
    const val MAX_SETTLE_SEC = 0.65f

    data class CardTransform(
        val translationX: Float,
        val scale: Float,
        val alpha: Float,
        val visible: Boolean
    )

    data class CarouselFrame(
        val current: CardTransform,
        val prev: CardTransform,
        val next: CardTransform
    )

    data class SpringSample(
        val position: Float,
        val velocity: Float,
        val settled: Boolean
    )

    fun computeStridePx(
        containerWidthPx: Float,
        coverWidthPx: Float,
        shadowMarginPx: Float
    ): Float {
        val safeContainer = containerWidthPx.coerceAtLeast(1f)
        val safeCover = coverWidthPx.coerceAtLeast(1f)
        return (safeContainer + safeCover) / 2f + shadowMarginPx.coerceAtLeast(0f)
    }

    fun applyBoundaryResistance(rawOffsetPx: Float, maxOverscrollPx: Float): Float {
        if (rawOffsetPx == 0f || maxOverscrollPx <= 0f) return 0f
        val absX = abs(rawOffsetPx)
        val damped = (maxOverscrollPx * absX) / (maxOverscrollPx / 0.45f + absX)
        return sign(rawOffsetPx) * damped
    }

    /**
     * Decides swipe outcome on release:
     * - `-1` -> commit next track (card slides left)
     * - `+1` -> commit previous track (card slides right)
     * - `0` -> snap back to current track
     */
    fun decideTargetDirection(
        offsetPx: Float,
        velocityPxPerSec: Float,
        stridePx: Float,
        flingVelocityThresholdPxPerSec: Float,
        canGoPrev: Boolean,
        canGoNext: Boolean
    ): Int {
        val safeStride = stridePx.coerceAtLeast(1f)
        val flingThreshold = flingVelocityThresholdPxPerSec.coerceAtLeast(1f)

        // Flick-back opposite to drag direction cancels the switch cleanly.
        if (offsetPx > 0f && velocityPxPerSec < -flingThreshold) return 0
        if (offsetPx < 0f && velocityPxPerSec > flingThreshold) return 0

        if (velocityPxPerSec <= -flingThreshold &&
            abs(offsetPx + velocityPxPerSec * FLING_LOOKAHEAD_SEC) > safeStride * PROJECTED_MIN_RATIO
        ) {
            return if (canGoNext) -1 else 0
        }
        if (velocityPxPerSec >= flingThreshold &&
            abs(offsetPx + velocityPxPerSec * FLING_LOOKAHEAD_SEC) > safeStride * PROJECTED_MIN_RATIO
        ) {
            return if (canGoPrev) 1 else 0
        }

        val distanceThreshold = safeStride * COMMIT_DISTANCE_RATIO
        if (offsetPx <= -distanceThreshold) {
            return if (canGoNext) -1 else 0
        }
        if (offsetPx >= distanceThreshold) {
            return if (canGoPrev) 1 else 0
        }
        return 0
    }

    fun evaluateCarousel(
        offsetPx: Float,
        stridePx: Float,
        hasPrev: Boolean,
        hasNext: Boolean
    ): CarouselFrame {
        val safeStride = stridePx.coerceAtLeast(1f)
        val progress = (abs(offsetPx) / safeStride).coerceIn(0f, 1f)
        val current = CardTransform(
            translationX = offsetPx,
            scale = lerp(1f, INACTIVE_SCALE, progress),
            alpha = lerp(1f, INACTIVE_ALPHA, progress),
            visible = true
        )

        val nextProgress = (-offsetPx / safeStride).coerceIn(0f, 1f)
        val next = CardTransform(
            translationX = offsetPx + safeStride,
            scale = lerp(INACTIVE_SCALE, 1f, nextProgress),
            alpha = lerp(INACTIVE_ALPHA, 1f, nextProgress),
            visible = hasNext && offsetPx < -0.5f
        )

        val prevProgress = (offsetPx / safeStride).coerceIn(0f, 1f)
        val prev = CardTransform(
            translationX = offsetPx - safeStride,
            scale = lerp(INACTIVE_SCALE, 1f, prevProgress),
            alpha = lerp(INACTIVE_ALPHA, 1f, prevProgress),
            visible = hasPrev && offsetPx > 0.5f
        )

        return CarouselFrame(current = current, prev = prev, next = next)
    }

    fun promotedOffsetAfterSwap(
        currentOffsetPx: Float,
        committedDirection: Int,
        stridePx: Float
    ): Float = when (committedDirection) {
        -1 -> currentOffsetPx + stridePx
        1 -> currentOffsetPx - stridePx
        else -> currentOffsetPx
    }

    class CriticallyDampedSpring(
        val startX: Float,
        val targetX: Float,
        initialVelocityPxPerSec: Float,
        baseAngularFrequency: Float
    ) {
        private val d0: Float = startX - targetX
        private val omega: Float
        private val v0: Float

        init {
            val baseOmega = baseAngularFrequency.coerceIn(1f, MAX_OMEGA)
            if (d0 != 0f && d0 * initialVelocityPxPerSec < 0f &&
                abs(initialVelocityPxPerSec) > baseOmega * abs(d0)
            ) {
                val boostedOmega = (abs(initialVelocityPxPerSec) / abs(d0).coerceAtLeast(1f))
                    .coerceIn(baseOmega, MAX_OMEGA)
                omega = boostedOmega
                v0 = -sign(d0) * boostedOmega * abs(d0)
            } else {
                omega = baseOmega
                v0 = initialVelocityPxPerSec
            }
        }

        fun sample(elapsedSec: Float): SpringSample {
            val t = elapsedSec.coerceAtLeast(0f)
            if (t >= MAX_SETTLE_SEC) {
                return SpringSample(position = targetX, velocity = 0f, settled = true)
            }
            val decay = exp((-omega * t).toDouble()).toFloat()
            val c2 = v0 + omega * d0
            val displacement = decay * (d0 + c2 * t)
            val velocity = decay * (v0 - omega * c2 * t)
            val position = targetX + displacement
            val settled = abs(displacement) <= POSITION_EPSILON_PX &&
                abs(velocity) <= VELOCITY_EPSILON_PX_PER_SEC
            return if (settled) {
                SpringSample(position = targetX, velocity = 0f, settled = true)
            } else {
                SpringSample(position = position, velocity = velocity, settled = false)
            }
        }
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction
}
