package com.litho.cairn.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KaraokeLyricMathTest {

    @Test
    fun depthState_pureAlphaHierarchyMonotonicallyRecedesWithDistance() {
        val active = KaraokeLyricMath.computeDepthState(
            position = 5,
            activeIndex = 5,
            previewIndex = -1,
            depthEnabled = true,
            isManualScrolling = false,
            isDarkSurface = true,
            inactiveScaleRatio = 0.75f
        )
        val next1 = KaraokeLyricMath.computeDepthState(
            position = 6,
            activeIndex = 5,
            previewIndex = -1,
            depthEnabled = true,
            isManualScrolling = false,
            isDarkSurface = true,
            inactiveScaleRatio = 0.75f
        )
        val prev1 = KaraokeLyricMath.computeDepthState(
            position = 4,
            activeIndex = 5,
            previewIndex = -1,
            depthEnabled = true,
            isManualScrolling = false,
            isDarkSurface = true,
            inactiveScaleRatio = 0.75f
        )
        val next2 = KaraokeLyricMath.computeDepthState(
            position = 7,
            activeIndex = 5,
            previewIndex = -1,
            depthEnabled = true,
            isManualScrolling = false,
            isDarkSurface = true,
            inactiveScaleRatio = 0.75f
        )
        val far = KaraokeLyricMath.computeDepthState(
            position = 12,
            activeIndex = 5,
            previewIndex = -1,
            depthEnabled = true,
            isManualScrolling = false,
            isDarkSurface = true,
            inactiveScaleRatio = 0.75f
        )

        assertEquals(1.0f, active.alpha, 0.001f)
        assertEquals(1.0f, active.scale, 0.001f)

        // Active unlit text stays strictly brighter than adjacent rows so active focus never dims.
        val unlitDark = KaraokeLyricMath.activeUnlitAlpha(isDarkSurface = true)
        assertTrue(unlitDark > next1.alpha)

        // Upcoming adjacent line stays easier to read ahead than already-sung previous line.
        assertTrue(next1.alpha > prev1.alpha)

        // Alpha and scale recede monotonically with distance from active line.
        assertTrue(active.alpha > next1.alpha)
        assertTrue(next1.alpha > next2.alpha)
        assertTrue(next2.alpha > far.alpha)
        assertTrue(active.scale > next1.scale)
        assertTrue(next1.scale > next2.scale)
        assertTrue(next2.scale > far.scale)
    }

    @Test
    fun depthState_manualScrollingRestoresComfortableReadability() {
        val farWhileScrolling = KaraokeLyricMath.computeDepthState(
            position = 20,
            activeIndex = 5,
            previewIndex = 18,
            depthEnabled = true,
            isManualScrolling = true,
            isDarkSurface = false,
            inactiveScaleRatio = 0.75f
        )
        val previewWhileScrolling = KaraokeLyricMath.computeDepthState(
            position = 18,
            activeIndex = 5,
            previewIndex = 18,
            depthEnabled = true,
            isManualScrolling = true,
            isDarkSurface = false,
            inactiveScaleRatio = 0.75f
        )

        assertTrue(farWhileScrolling.alpha >= 0.50f)
        assertTrue(previewWhileScrolling.alpha > farWhileScrolling.alpha)
    }

    @Test
    fun depthState_disabledDepthUsesUniformSubtleOpacityBelowActiveUnlit() {
        val row1 = KaraokeLyricMath.computeDepthState(
            position = 6,
            activeIndex = 5,
            previewIndex = -1,
            depthEnabled = false,
            isManualScrolling = false,
            isDarkSurface = false,
            inactiveScaleRatio = 0.75f
        )
        val row8 = KaraokeLyricMath.computeDepthState(
            position = 13,
            activeIndex = 5,
            previewIndex = -1,
            depthEnabled = false,
            isManualScrolling = false,
            isDarkSurface = false,
            inactiveScaleRatio = 0.75f
        )

        assertEquals(row1.alpha, row8.alpha, 0.001f)
        assertTrue(KaraokeLyricMath.activeUnlitAlpha(isDarkSurface = false) > row1.alpha)
    }

    @Test
    fun silkWaveField_isContinuousAcrossPositionsWithZeroStepDiscontinuities() {
        val timings = listOf(
            KaraokeLyricMath.FlowWordTiming(1000L, 1500L, 0f, 100f),
            KaraokeLyricMath.FlowWordTiming(1500L, 2000L, 100f, 200f),
            KaraokeLyricMath.FlowWordTiming(2000L, 2500L, 200f, 300f)
        )
        val totalW = 300f
        val halfWave = 40f

        // Before pre-roll window, entire line sits flat at 0.
        val wfBefore = KaraokeLyricMath.computeSilkWavefrontFlowX(timings, totalW, halfWave, 800L)
        assertEquals(0f, KaraokeLyricMath.evaluateSilkWaveLift(0f, wfBefore, halfWave, 1f), 0.001f)

        // Mid-line at t=1750ms -> sweepFlowX = 150px.
        val wfMid = KaraokeLyricMath.computeSilkWavefrontFlowX(timings, totalW, halfWave, 1750L)
        assertEquals(150f, wfMid, 0.01f)

        // Trailing sung span is flat at 1.0, wavefront center is 0.5, leading un-sung span is flat at 0.0.
        assertEquals(1f, KaraokeLyricMath.evaluateSilkWaveLift(80f, wfMid, halfWave, 1f), 0.001f)
        assertEquals(0.5f, KaraokeLyricMath.evaluateSilkWaveLift(150f, wfMid, halfWave, 1f), 0.001f)
        assertEquals(0f, KaraokeLyricMath.evaluateSilkWaveLift(220f, wfMid, halfWave, 1f), 0.001f)

        // Adjacent sample points inside the wave slope vary smoothly and monotonically.
        var prevLift = 1f
        for (x in 110..190 step 5) {
            val lift = KaraokeLyricMath.evaluateSilkWaveLift(x.toFloat(), wfMid, halfWave, 1f)
            assertTrue("Wave lift must decrease monotonically along X", lift <= prevLift + 0.0001f)
            assertTrue("Adjacent steps must be smooth", (prevLift - lift) < 0.16f)
            prevLift = lift
        }

        // After tail window, even the final pixel settles completely at 1.0.
        val wfDone = KaraokeLyricMath.computeSilkWavefrontFlowX(
            timings, totalW, halfWave, 2500L + KaraokeLyricMath.WAVE_TAIL_SETTLE_MS + 50L
        )
        assertEquals(1f, KaraokeLyricMath.evaluateSilkWaveLift(300f, wfDone, halfWave, 1f), 0.001f)

        // Line exit envelope returns lifted text smoothly to baseline.
        assertEquals(0f, KaraokeLyricMath.evaluateSilkWaveLift(100f, wfDone, halfWave, 0f), 0.001f)
    }

    @Test
    fun criticallyDampedSpring_calmsFastVocalsWithZeroOvershootAndFrameRateParity() {
        // Simulate an instantaneous 0 -> 1 step (extreme rapid rap sweep).
        fun simulate(dtSec: Float, totalSec: Float): Pair<Float, Float> {
            var value = 0f
            var vel = 0f
            var peak = 0f
            val steps = (totalSec / dtSec).toInt()
            repeat(steps) {
                val next = KaraokeLyricMath.stepCriticallyDampedSpring(
                    current = value,
                    velocity = vel,
                    target = 1f,
                    smoothTimeSec = KaraokeLyricMath.SILK_SPRING_SMOOTH_TIME_SEC,
                    dtSec = dtSec
                )
                value = next.value
                vel = next.velocity
                if (value > peak) peak = value
            }
            return value to peak
        }

        // After 50ms of an instantaneous jump, rise stays gentle (well under 25%).
        val (after50ms, _) = simulate(dtSec = 1f / 60f, totalSec = 0.05f)
        assertTrue("Initial rise at 50ms ($after50ms) should be calm and non-abrupt", after50ms in 0.03f..0.22f)

        // Frame-rate parity: 60Hz and 120Hz reach nearly identical height at 250ms.
        val (at250ms60Hz, _) = simulate(dtSec = 1f / 60f, totalSec = 0.25f)
        val (at250ms120Hz, _) = simulate(dtSec = 1f / 120f, totalSec = 0.25f)
        assertEquals(at250ms60Hz, at250ms120Hz, 0.02f)

        // Settles cleanly without overshoot.
        val (settled, peak) = simulate(dtSec = 1f / 60f, totalSec = 0.90f)
        assertTrue("Critically damped spring should settle near 1.0 (got $settled)", settled > 0.97f)
        assertTrue("Critically damped spring must not overshoot (peak $peak)", peak <= 1.005f)
    }
}
