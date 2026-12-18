package com.litho.cairn.ui.common

import com.litho.cairn.ui.common.HeroCoverTransitionMath.HeroRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeroCoverTransitionMathTest {

    private val playerCoverRect = HeroRect(left = 72f, top = 280f, right = 1008f, bottom = 1216f)
    private val miniCoverRect = HeroRect(left = 48f, top = 2040f, right = 168f, bottom = 2160f)

    @Test
    fun `enter from top middle bottom list rows and mini cover has exact endpoints and monotonic edges`() {
        val origins = listOf(
            HeroRect(48f, 320f, 168f, 440f),   // top list row
            HeroRect(48f, 1080f, 168f, 1200f), // middle list row
            HeroRect(48f, 1760f, 168f, 1880f), // bottom list row
            miniCoverRect                       // mini-player cover
        )
        val startRadius = 12f
        val endRadius = 24f

        for (origin in origins) {
            val baseW = maxOf(origin.width, playerCoverRect.width)
            val baseH = maxOf(origin.height, playerCoverRect.height)

            val frameStart = HeroCoverTransitionMath.evaluateFrame(
                from = origin,
                to = playerCoverRect,
                baseWidth = baseW,
                baseHeight = baseH,
                fromRadiusPx = startRadius,
                toRadiusPx = endRadius,
                t = 0f
            )
            assertEquals(origin.left, frameStart.rect.left, 0.01f)
            assertEquals(origin.top, frameStart.rect.top, 0.01f)
            assertEquals(origin.right, frameStart.rect.right, 0.01f)
            assertEquals(origin.bottom, frameStart.rect.bottom, 0.01f)
            assertEquals(startRadius, frameStart.unscaledCornerRadiusPx * frameStart.scaleX, 0.05f)

            val frameEnd = HeroCoverTransitionMath.evaluateFrame(
                from = origin,
                to = playerCoverRect,
                baseWidth = baseW,
                baseHeight = baseH,
                fromRadiusPx = startRadius,
                toRadiusPx = endRadius,
                t = 1f
            )
            assertEquals(playerCoverRect.left, frameEnd.rect.left, 0.01f)
            assertEquals(playerCoverRect.top, frameEnd.rect.top, 0.01f)
            assertEquals(playerCoverRect.right, frameEnd.rect.right, 0.01f)
            assertEquals(playerCoverRect.bottom, frameEnd.rect.bottom, 0.01f)
            assertEquals(endRadius, frameEnd.unscaledCornerRadiusPx * frameEnd.scaleX, 0.05f)

            var prev = frameStart.rect
            for (step in 1..20) {
                val t = step / 20f
                val curr = HeroCoverTransitionMath.evaluateFrame(
                    from = origin,
                    to = playerCoverRect,
                    baseWidth = baseW,
                    baseHeight = baseH,
                    fromRadiusPx = startRadius,
                    toRadiusPx = endRadius,
                    t = t
                )
                assertMonotonicBetween(origin.left, playerCoverRect.left, prev.left, curr.rect.left)
                assertMonotonicBetween(origin.top, playerCoverRect.top, prev.top, curr.rect.top)
                assertMonotonicBetween(origin.right, playerCoverRect.right, prev.right, curr.rect.right)
                assertMonotonicBetween(origin.bottom, playerCoverRect.bottom, prev.bottom, curr.rect.bottom)
                assertEquals(
                    curr.visualRadiusPx,
                    curr.unscaledCornerRadiusPx * minOf(curr.scaleX, curr.scaleY),
                    0.05f
                )
                prev = curr.rect
            }
        }
    }

    @Test
    fun `exit to mini cover reaches exact endpoints and dissolves shadow smoothly`() {
        val baseW = maxOf(playerCoverRect.width, miniCoverRect.width)
        val baseH = maxOf(playerCoverRect.height, miniCoverRect.height)
        val maxElev = 24f // 8dp at xxhdpi

        val frameStart = HeroCoverTransitionMath.evaluateFrame(
            from = playerCoverRect,
            to = miniCoverRect,
            baseWidth = baseW,
            baseHeight = baseH,
            fromRadiusPx = 24f,
            toRadiusPx = 12f,
            t = 0f
        )
        assertEquals(playerCoverRect.left, frameStart.rect.left, 0.01f)
        assertEquals(playerCoverRect.bottom, frameStart.rect.bottom, 0.01f)

        val frameEnd = HeroCoverTransitionMath.evaluateFrame(
            from = playerCoverRect,
            to = miniCoverRect,
            baseWidth = baseW,
            baseHeight = baseH,
            fromRadiusPx = 24f,
            toRadiusPx = 12f,
            t = 1f
        )
        assertEquals(miniCoverRect.left, frameEnd.rect.left, 0.01f)
        assertEquals(miniCoverRect.top, frameEnd.rect.top, 0.01f)
        assertEquals(miniCoverRect.right, frameEnd.rect.right, 0.01f)
        assertEquals(miniCoverRect.bottom, frameEnd.rect.bottom, 0.01f)

        var prevElev = HeroCoverTransitionMath.exitElevation(maxElev, 0f, 0f)
        assertEquals(maxElev, prevElev, 0.001f)

        for (step in 1..20) {
            val t = step / 20f
            val elev = HeroCoverTransitionMath.exitElevation(maxElev, 0f, t)
            assertTrue("Elevation should never increase on exit (t=$t)", elev <= prevElev + 1e-5f)
            if (t >= 0.85f) {
                assertEquals(0f, elev, 0.001f)
            }
            prevElev = elev
        }

        assertEquals(0, HeroCoverTransitionMath.shadowAlpha(0f, maxElev))
        assertEquals(255, HeroCoverTransitionMath.shadowAlpha(maxElev * 0.35f, maxElev))
        assertEquals(255, HeroCoverTransitionMath.shadowAlpha(maxElev, maxElev))
        val midLowAlpha = HeroCoverTransitionMath.shadowAlpha(maxElev * 0.15f, maxElev)
        assertTrue("Shadow alpha should fade smoothly in low band ($midLowAlpha)", midLowAlpha in 1..254)
    }

    @Test
    fun `interrupted enter reversing mid-flight decreases elevation monotonically without upward spike`() {
        val enterMaxElev = 24f
        val midEnterElev = HeroCoverTransitionMath.enterElevation(0f, enterMaxElev, 0.45f)
        assertTrue(midEnterElev > 0f && midEnterElev < enterMaxElev)

        var prev = midEnterElev
        for (step in 1..20) {
            val t = step / 20f
            val curr = HeroCoverTransitionMath.exitElevation(midEnterElev, 0f, t)
            assertTrue("Interrupted exit elevation spiked at t=$t ($curr > $prev)", curr <= prev + 1e-5f)
            prev = curr
        }
        assertEquals(0f, prev, 0.001f)
    }

    @Test
    fun `arc cover to header morph hits exact endpoints bows smoothly and preserves corner compensation`() {
        val headerCoverRect = HeroRect(left = 180f, top = 80f, right = 300f, bottom = 200f)
        val baseW = playerCoverRect.width
        val baseH = playerCoverRect.height
        val startRadius = 24f
        val endRadius = 12f

        val startFrame = HeroCoverTransitionMath.evaluateArcFrame(
            from = playerCoverRect,
            to = headerCoverRect,
            baseWidth = baseW,
            baseHeight = baseH,
            fromRadiusPx = startRadius,
            toRadiusPx = endRadius,
            t = 0f
        )
        assertEquals(playerCoverRect.left, startFrame.rect.left, 0.01f)
        assertEquals(playerCoverRect.top, startFrame.rect.top, 0.01f)
        assertEquals(playerCoverRect.right, startFrame.rect.right, 0.01f)
        assertEquals(playerCoverRect.bottom, startFrame.rect.bottom, 0.01f)
        assertEquals(1f, startFrame.scaleX, 0.001f)

        val endFrame = HeroCoverTransitionMath.evaluateArcFrame(
            from = playerCoverRect,
            to = headerCoverRect,
            baseWidth = baseW,
            baseHeight = baseH,
            fromRadiusPx = startRadius,
            toRadiusPx = endRadius,
            t = 1f
        )
        assertEquals(headerCoverRect.left, endFrame.rect.left, 0.01f)
        assertEquals(headerCoverRect.top, endFrame.rect.top, 0.01f)
        assertEquals(headerCoverRect.right, endFrame.rect.right, 0.01f)
        assertEquals(headerCoverRect.bottom, endFrame.rect.bottom, 0.01f)

        // Midpoint should curve upward-first (not lie on the rigid straight chord)
        val midFrame = HeroCoverTransitionMath.evaluateArcFrame(
            from = playerCoverRect,
            to = headerCoverRect,
            baseWidth = baseW,
            baseHeight = baseH,
            fromRadiusPx = startRadius,
            toRadiusPx = endRadius,
            t = 0.5f
        )
        val linearMidX = (playerCoverRect.centerX + headerCoverRect.centerX) / 2f
        val linearMidY = (playerCoverRect.centerY + headerCoverRect.centerY) / 2f
        assertTrue(midFrame.rect.centerX > linearMidX)
        assertTrue(midFrame.rect.centerY < linearMidY)
        assertEquals(
            midFrame.visualRadiusPx,
            midFrame.unscaledCornerRadiusPx * minOf(midFrame.scaleX, midFrame.scaleY),
            0.05f
        )
    }

    @Test
    fun `player sheet arc bows left keeps y aligned stays on screen and reverses identically`() {
        val baseW = playerCoverRect.width
        val baseH = playerCoverRect.height
        val miniRadius = 12f
        val playerRadius = 24f

        val startFrame = HeroCoverTransitionMath.evaluateArcFrame(
            from = miniCoverRect,
            to = playerCoverRect,
            baseWidth = baseW,
            baseHeight = baseH,
            fromRadiusPx = miniRadius,
            toRadiusPx = playerRadius,
            t = 0f,
            ctrlBiasX = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_X,
            ctrlBiasY = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_Y
        )
        assertEquals(miniCoverRect.left, startFrame.rect.left, 0.01f)
        assertEquals(miniCoverRect.top, startFrame.rect.top, 0.01f)
        assertEquals(miniCoverRect.right, startFrame.rect.right, 0.01f)
        assertEquals(miniCoverRect.bottom, startFrame.rect.bottom, 0.01f)

        val endFrame = HeroCoverTransitionMath.evaluateArcFrame(
            from = miniCoverRect,
            to = playerCoverRect,
            baseWidth = baseW,
            baseHeight = baseH,
            fromRadiusPx = miniRadius,
            toRadiusPx = playerRadius,
            t = 1f,
            ctrlBiasX = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_X,
            ctrlBiasY = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_Y
        )
        assertEquals(playerCoverRect.left, endFrame.rect.left, 0.01f)
        assertEquals(playerCoverRect.top, endFrame.rect.top, 0.01f)
        assertEquals(playerCoverRect.right, endFrame.rect.right, 0.01f)
        assertEquals(playerCoverRect.bottom, endFrame.rect.bottom, 0.01f)

        for (step in 0..20) {
            val openP = step / 20f
            val collapseP = 1f - openP
            val enterFrame = HeroCoverTransitionMath.evaluateArcFrame(
                from = miniCoverRect,
                to = playerCoverRect,
                baseWidth = baseW,
                baseHeight = baseH,
                fromRadiusPx = miniRadius,
                toRadiusPx = playerRadius,
                t = openP,
                ctrlBiasX = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_X,
                ctrlBiasY = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_Y
            )
            val exitFrame = HeroCoverTransitionMath.evaluateArcFrame(
                from = miniCoverRect,
                to = playerCoverRect,
                baseWidth = baseW,
                baseHeight = baseH,
                fromRadiusPx = miniRadius,
                toRadiusPx = playerRadius,
                t = 1f - collapseP,
                ctrlBiasX = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_X,
                ctrlBiasY = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_Y
            )
            assertEquals(enterFrame.rect.centerX, exitFrame.rect.centerX, 0.001f)
            assertEquals(enterFrame.rect.centerY, exitFrame.rect.centerY, 0.001f)

            val linearY = HeroCoverTransitionMath.lerp(miniCoverRect.centerY, playerCoverRect.centerY, openP)
            assertEquals(linearY, enterFrame.rect.centerY, 0.01f)

            val linearX = HeroCoverTransitionMath.lerp(miniCoverRect.centerX, playerCoverRect.centerX, openP)
            if (step in 1..19) {
                assertTrue("Expected arc centerX < linearX at openP=$openP", enterFrame.rect.centerX < linearX)
            }
            assertTrue("Expected cover left edge >= 0 at openP=$openP (was ${enterFrame.rect.left})", enterFrame.rect.left >= 0f)
        }
    }

    private fun assertMonotonicBetween(start: Float, end: Float, prev: Float, curr: Float) {
        if (end >= start) {
            assertTrue("Expected $curr >= $prev", curr >= prev - 0.01f)
            assertTrue("Expected $curr in [$start, $end]", curr in (start - 0.01f)..(end + 0.01f))
        } else {
            assertTrue("Expected $curr <= $prev", curr <= prev + 0.01f)
            assertTrue("Expected $curr in [$end, $start]", curr in (end - 0.01f)..(start + 0.01f))
        }
    }
}
