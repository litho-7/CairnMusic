package com.litho.cairn.ui.player

import kotlin.math.abs

/**
 * Pure math helpers for:
 * 1. Clean Material Design 2 alpha-based lyric depth hierarchy (no blur / glow).
 * 2. Continuous silk-wave Y-axis lift driven by horizontal karaoke playback progress.
 */
internal object KaraokeLyricMath {

    /** Pre-roll window before the first word so the silk wavefront glides smoothly in from lift = 0. */
    const val WAVE_PRE_ROLL_MS: Long = 140L

    /** Tail window after the last word so trailing glyphs finish rising smoothly to full lift = 1. */
    const val WAVE_TAIL_SETTLE_MS: Long = 360L

    /** Critically-damped spring smooth time (seconds) preventing abrupt jumps during fast vocals. */
    const val SILK_SPRING_SMOOTH_TIME_SEC: Float = 0.24f

    data class SpringStep(
        val value: Float,
        val velocity: Float
    )

    data class DepthVisualState(
        /** Opacity multiplier in [0f, 1f] applied relative to primary lyric color. */
        val alpha: Float,
        /** Target view scale relative to active full size (1f). */
        val scale: Float,
        /** Translation / speaker alpha multiplier in [0f, 1f] relative to primary lyric color. */
        val translationAlpha: Float
    )

    data class FlowWordTiming(
        val startMs: Long,
        val endMs: Long,
        val flowStart: Float,
        val flowEnd: Float
    ) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)
    }

    /**
     * Computes clean MD2 alpha & scale depth hierarchy for a lyric row (zero blur).
     *
     * Focal row (distance == 0) is always 100% opaque at full scale.
     * When [depthEnabled] is true and not manually browsing, rows recede smoothly via stepped opacity.
     */
    fun computeDepthState(
        position: Int,
        activeIndex: Int,
        previewIndex: Int,
        depthEnabled: Boolean,
        isManualScrolling: Boolean,
        isDarkSurface: Boolean,
        inactiveScaleRatio: Float
    ): DepthVisualState {
        val isActive = position == activeIndex
        val isPreview = previewIndex >= 0 && position == previewIndex
        val baseInactiveScale = inactiveScaleRatio.coerceIn(0.68f, 0.92f)

        if (isActive && !isManualScrolling) {
            return DepthVisualState(
                alpha = 1.0f,
                scale = 1.0f,
                translationAlpha = if (isDarkSurface) 0.78f else 0.74f
            )
        }

        // Manual browsing lifts all rows to comfortable reading opacity.
        if (isManualScrolling) {
            return when {
                isPreview -> DepthVisualState(
                    alpha = 0.96f,
                    scale = (baseInactiveScale + 1.0f) * 0.5f,
                    translationAlpha = 0.72f
                )
                isActive -> DepthVisualState(
                    alpha = 0.92f,
                    scale = 1.0f,
                    translationAlpha = 0.68f
                )
                else -> DepthVisualState(
                    alpha = if (isDarkSurface) 0.50f else 0.54f,
                    scale = baseInactiveScale,
                    translationAlpha = if (isDarkSurface) 0.40f else 0.44f
                )
            }
        }

        if (!depthEnabled || activeIndex < 0) {
            val flatAlpha = if (isDarkSurface) 0.34f else 0.38f
            return DepthVisualState(
                alpha = flatAlpha,
                scale = baseInactiveScale,
                translationAlpha = flatAlpha * 0.80f
            )
        }

        val delta = position - activeIndex
        val distance = abs(delta)
        val isUpcoming = delta > 0
        val lightBoost = if (isDarkSurface) 0f else 0.03f

        val rawAlpha: Float
        val scaleFactor: Float
        when (distance) {
            0 -> {
                rawAlpha = 1.0f
                scaleFactor = 1.0f
            }
            1 -> {
                rawAlpha = (if (isUpcoming) 0.38f else 0.30f) + lightBoost
                scaleFactor = baseInactiveScale * 0.96f
            }
            2 -> {
                rawAlpha = (if (isUpcoming) 0.24f else 0.19f) + lightBoost
                scaleFactor = baseInactiveScale * 0.92f
            }
            3 -> {
                rawAlpha = (if (isUpcoming) 0.15f else 0.12f) + lightBoost
                scaleFactor = baseInactiveScale * 0.88f
            }
            else -> {
                rawAlpha = 0.09f + lightBoost * 0.7f
                scaleFactor = baseInactiveScale * 0.84f
            }
        }

        val clampedAlpha = rawAlpha.coerceIn(0.08f, 1.0f)
        return DepthVisualState(
            alpha = clampedAlpha,
            scale = scaleFactor.coerceIn(0.62f, 1.0f),
            translationAlpha = (clampedAlpha * 0.80f).coerceIn(0.08f, 0.80f)
        )
    }

    /**
     * Opacity for un-sung text on the active verbatim line.
     * Strictly higher than any unfocused row so active focus never dims on switch,
     * while giving crisp contrast when swept to 100% opacity.
     */
    fun activeUnlitAlpha(isDarkSurface: Boolean): Float = if (isDarkSurface) 0.42f else 0.45f

    /**
     * Computes continuous horizontal sweep progress in flattened flow-X coordinates [0f, totalFlowWidth].
     */
    fun computeSweepFlowX(
        timings: List<FlowWordTiming>,
        totalFlowWidth: Float,
        positionMs: Long
    ): Float {
        if (timings.isEmpty() || totalFlowWidth <= 0f) return 0f
        if (positionMs <= timings.first().startMs) return 0f
        if (positionMs >= timings.last().endMs) return totalFlowWidth

        for (i in timings.indices) {
            val t = timings[i]
            if (positionMs < t.startMs) {
                return t.flowStart.coerceIn(0f, totalFlowWidth)
            }
            if (positionMs < t.endMs) {
                val frac = ((positionMs - t.startMs).toFloat() / t.durationMs.toFloat()).coerceIn(0f, 1f)
                return (t.flowStart + (t.flowEnd - t.flowStart) * frac).coerceIn(0f, totalFlowWidth)
            }
        }
        return totalFlowWidth
    }

    /**
     * Computes the continuous silk wavefront position in flow-X coordinates, extending smoothly
     * across [-waveHalfWidthPx, totalFlowWidth + waveHalfWidthPx] so start and finish have zero jumps.
     */
    fun computeSilkWavefrontFlowX(
        timings: List<FlowWordTiming>,
        totalFlowWidth: Float,
        waveHalfWidthPx: Float,
        positionMs: Long
    ): Float {
        if (timings.isEmpty() || totalFlowWidth <= 0f) return -waveHalfWidthPx
        val halfW = waveHalfWidthPx.coerceAtLeast(1f)
        val firstStart = timings.first().startMs
        val lastEnd = timings.last().endMs

        if (positionMs < firstStart) {
            val preRoll = ((positionMs - (firstStart - WAVE_PRE_ROLL_MS)).toFloat() / WAVE_PRE_ROLL_MS.toFloat())
                .coerceIn(0f, 1f)
            return -halfW + halfW * smootherstep(preRoll)
        }
        if (positionMs >= lastEnd) {
            val tail = ((positionMs - lastEnd).toFloat() / WAVE_TAIL_SETTLE_MS.toFloat()).coerceIn(0f, 1f)
            return totalFlowWidth + halfW * smootherstep(tail)
        }
        return computeSweepFlowX(timings, totalFlowWidth, positionMs)
    }

    /**
     * Evaluates the C2-continuous silk-wave lift factor in [0f, 1f] at [sampleFlowX].
     *
     * Everything trailing behind the wavefront by more than [waveHalfWidthPx] rests smoothly at 1.0,
     * everything ahead rests at 0.0, and the band around [wavefrontFlowX] forms a seamless S-curve slope.
     */
    fun evaluateSilkWaveLift(
        sampleFlowX: Float,
        wavefrontFlowX: Float,
        waveHalfWidthPx: Float,
        activeLiftFactor: Float
    ): Float {
        val env = activeLiftFactor.coerceIn(0f, 1f)
        if (env <= 0f) return 0f
        val halfW = waveHalfWidthPx.coerceAtLeast(1f)
        val u = ((wavefrontFlowX - sampleFlowX) / (2f * halfW) + 0.5f).coerceIn(0f, 1f)
        return smootherstep(u) * env
    }

    /**
     * Perlin C2 smootherstep: zero first and second derivatives at both endpoints (0 and 1).
     */
    fun smootherstep(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * x * (x * (x * 6f - 15f) + 10f)
    }

    /**
     * Unconditionally stable critically-damped spring integrator (zero overshoot, zero initial velocity jerk).
     * Ensures fast vocal passages still rise as a calm, fluid silk wave rather than snapping abruptly.
     */
    fun stepCriticallyDampedSpring(
        current: Float,
        velocity: Float,
        target: Float,
        smoothTimeSec: Float,
        dtSec: Float
    ): SpringStep {
        val dt = dtSec.coerceIn(0.0005f, 0.05f)
        val smooth = smoothTimeSec.coerceAtLeast(0.01f)
        val omega = 2f / smooth
        val x = omega * dt
        val expFactor = 1f / (1f + x + 0.48f * x * x + 0.235f * x * x * x)
        val delta = current - target
        val temp = (velocity + omega * delta) * dt
        val nextVelocity = (velocity - omega * temp) * expFactor
        val nextValue = target + (delta + temp) * expFactor
        return SpringStep(nextValue, nextVelocity)
    }
}
