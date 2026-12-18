package com.litho.cairn.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CoverSwipePhysicsTest {

    @Test
    fun `computeStridePx accounts for container, cover, and shadow margin across aspect ratios`() {
        val portraitStride = CoverSwipePhysics.computeStridePx(1080f, 936f, 48f)
        assertEquals(1056f, portraitStride, 0.01f)

        val squareTabletStride = CoverSwipePhysics.computeStridePx(1600f, 700f, 48f)
        assertEquals(1198f, squareTabletStride, 0.01f)
        assertTrue(squareTabletStride > (1600f + 700f) / 2f)
    }

    @Test
    fun `applyBoundaryResistance is symmetric, monotonic, and asymptotically capped`() {
        val maxOverscroll = 240f
        var prevRight = 0f
        var prevLeft = 0f
        for (raw in listOf(40f, 120f, 300f, 800f, 2400f)) {
            val right = CoverSwipePhysics.applyBoundaryResistance(raw, maxOverscroll)
            val left = CoverSwipePhysics.applyBoundaryResistance(-raw, maxOverscroll)
            assertEquals(-right, left, 0.01f)
            assertTrue(right > prevRight)
            assertTrue(left < prevLeft)
            assertTrue(right < maxOverscroll)
            assertTrue(abs(left) < maxOverscroll)
            prevRight = right
            prevLeft = left
        }
        assertEquals(0f, CoverSwipePhysics.applyBoundaryResistance(0f, maxOverscroll), 0.001f)
    }

    @Test
    fun `decideTargetDirection handles distance, short fast flick, flick-back cancel, and boundaries`() {
        val stride = 1000f
        val flingThreshold = 1080f

        // Past 28% distance threshold even with zero velocity -> commit
        assertEquals(
            -1,
            CoverSwipePhysics.decideTargetDirection(-300f, 0f, stride, flingThreshold, canGoPrev = true, canGoNext = true)
        )
        assertEquals(
            1,
            CoverSwipePhysics.decideTargetDirection(300f, 0f, stride, flingThreshold, canGoPrev = true, canGoNext = true)
        )

        // Short fast flick -> commit
        assertEquals(
            -1,
            CoverSwipePhysics.decideTargetDirection(-40f, -1500f, stride, flingThreshold, canGoPrev = true, canGoNext = true)
        )
        assertEquals(
            1,
            CoverSwipePhysics.decideTargetDirection(40f, 1500f, stride, flingThreshold, canGoPrev = true, canGoNext = true)
        )

        // Flick-back opposite to drag direction -> cancel (0), never trigger opposite track
        assertEquals(
            0,
            CoverSwipePhysics.decideTargetDirection(360f, -1600f, stride, flingThreshold, canGoPrev = true, canGoNext = true)
        )
        assertEquals(
            0,
            CoverSwipePhysics.decideTargetDirection(-360f, 1600f, stride, flingThreshold, canGoPrev = true, canGoNext = true)
        )

        // Boundary guards: missing next or prev snaps back
        assertEquals(
            0,
            CoverSwipePhysics.decideTargetDirection(-450f, -1800f, stride, flingThreshold, canGoPrev = true, canGoNext = false)
        )
        assertEquals(
            0,
            CoverSwipePhysics.decideTargetDirection(450f, 1800f, stride, flingThreshold, canGoPrev = false, canGoNext = true)
        )
    }

    @Test
    fun `CriticallyDampedSpring preserves initial state, avoids overshoot, and settles monotonically`() {
        val cases = listOf(
            // Fast left fling toward -1000 from -180
            Triple(-180f, -1000f, -4500f),
            // Fast fling near target (must boost omega cleanly without overshooting past -1000)
            Triple(-900f, -1000f, -4800f),
            // Snap back to 0 from +220 with gentle velocity
            Triple(220f, 0f, -200f),
            // Programmatic swipe from 0 to -1000
            Triple(0f, -1000f, 0f)
        )

        for ((startX, targetX, initialV) in cases) {
            val spring = CoverSwipePhysics.CriticallyDampedSpring(
                startX = startX,
                targetX = targetX,
                initialVelocityPxPerSec = initialV,
                baseAngularFrequency = CoverSwipePhysics.SETTLE_OMEGA
            )
            val s0 = spring.sample(0f)
            assertEquals(startX, s0.position, 0.01f)

            val minBound = minOf(startX, targetX) - 0.5f
            val maxBound = maxOf(startX, targetX) + 0.5f
            var prevDist = abs(startX - targetX)
            var settledAt = -1f
            for (ms in 16..700 step 16) {
                val t = ms / 1000f
                val sample = spring.sample(t)
                assertTrue(
                    "Position ${sample.position} overshot [$minBound, $maxBound] at t=$t",
                    sample.position in minBound..maxBound
                )
                val dist = abs(sample.position - targetX)
                assertTrue("Distance increased ($dist > $prevDist) at t=$t", dist <= prevDist + 0.5f)
                prevDist = dist
                if (sample.settled && settledAt < 0f) {
                    settledAt = t
                }
            }
            assertTrue("Spring failed to settle within 0.7s", settledAt > 0f)
            val finalSample = spring.sample(CoverSwipePhysics.MAX_SETTLE_SEC)
            assertTrue(finalSample.settled)
            assertEquals(targetX, finalSample.position, 0.001f)
            assertEquals(0f, finalSample.velocity, 0.001f)
        }
    }

    @Test
    fun `evaluateCarousel and promotedOffsetAfterSwap keep exact visual continuity on interruption`() {
        val stride = 1000f
        val midOffset = -420f
        val beforeInterrupt = CoverSwipePhysics.evaluateCarousel(
            offsetPx = midOffset,
            stridePx = stride,
            hasPrev = true,
            hasNext = true
        )
        assertTrue(beforeInterrupt.next.visible)
        assertFalse(beforeInterrupt.prev.visible)

        val promotedOffset = CoverSwipePhysics.promotedOffsetAfterSwap(
            currentOffsetPx = midOffset,
            committedDirection = -1,
            stridePx = stride
        )
        assertEquals(580f, promotedOffset, 0.01f)

        val afterInterrupt = CoverSwipePhysics.evaluateCarousel(
            offsetPx = promotedOffset,
            stridePx = stride,
            hasPrev = true,
            hasNext = true
        )
        // Old next card becomes current card with identical translationX, scale, and alpha
        assertEquals(beforeInterrupt.next.translationX, afterInterrupt.current.translationX, 0.01f)
        assertEquals(beforeInterrupt.next.scale, afterInterrupt.current.scale, 0.001f)
        assertEquals(beforeInterrupt.next.alpha, afterInterrupt.current.alpha, 0.001f)
        // Old current card becomes prev card with identical translationX, scale, and alpha
        assertEquals(beforeInterrupt.current.translationX, afterInterrupt.prev.translationX, 0.01f)
        assertEquals(beforeInterrupt.current.scale, afterInterrupt.prev.scale, 0.001f)
        assertEquals(beforeInterrupt.current.alpha, afterInterrupt.prev.alpha, 0.001f)
    }
}
