package com.litho.cairn.ui.common

/**
 * Pure math helpers for continuous hero cover rect morphing, scale-compensated visual corner
 * radius, and smooth elevation / hardware shadow dissolution.
 */
object HeroCoverTransitionMath {

    data class HeroRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
    }

    data class HeroFrame(
        val rect: HeroRect,
        val translationX: Float,
        val translationY: Float,
        val scaleX: Float,
        val scaleY: Float,
        val visualRadiusPx: Float,
        val unscaledCornerRadiusPx: Float
    )

    fun lerp(start: Float, end: Float, fraction: Float): Float = start + (end - start) * fraction

    fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
        val u = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return u * u * (3f - 2f * u)
    }

    fun evaluateFrame(
        from: HeroRect,
        to: HeroRect,
        baseWidth: Float,
        baseHeight: Float,
        fromRadiusPx: Float,
        toRadiusPx: Float,
        t: Float
    ): HeroFrame {
        val fraction = t.coerceIn(0f, 1f)
        val left = lerp(from.left, to.left, fraction)
        val top = lerp(from.top, to.top, fraction)
        val right = lerp(from.right, to.right, fraction)
        val bottom = lerp(from.bottom, to.bottom, fraction)
        val rect = HeroRect(left, top, right, bottom)

        val w = (right - left).coerceAtLeast(1f)
        val h = (bottom - top).coerceAtLeast(1f)
        val safeBaseW = baseWidth.coerceAtLeast(1f)
        val safeBaseH = baseHeight.coerceAtLeast(1f)

        val sx = (w / safeBaseW).coerceAtLeast(0.01f)
        val sy = (h / safeBaseH).coerceAtLeast(0.01f)
        val tx = (left + right) / 2f - safeBaseW / 2f
        val ty = (top + bottom) / 2f - safeBaseH / 2f

        val visualRadius = lerp(fromRadiusPx, toRadiusPx, fraction).coerceAtLeast(0f)
        val unscaledCorner = (visualRadius / minOf(sx, sy)).coerceIn(0f, minOf(safeBaseW, safeBaseH) / 2f)

        return HeroFrame(
            rect = rect,
            translationX = tx,
            translationY = ty,
            scaleX = sx,
            scaleY = sy,
            visualRadiusPx = visualRadius,
            unscaledCornerRadiusPx = unscaledCorner
        )
    }

    fun enterElevation(fromElevationPx: Float, toElevationPx: Float, t: Float): Float =
        lerp(fromElevationPx, toElevationPx, smoothstep(0.08f, 1.0f, t))

    fun exitElevation(fromElevationPx: Float, toElevationPx: Float, t: Float): Float =
        lerp(fromElevationPx, toElevationPx, smoothstep(0.0f, 0.85f, t))

    fun shadowAlpha(elevationPx: Float, maxElevationPx: Float): Int {
        if (maxElevationPx <= 0f || elevationPx <= 0f) return 0
        val ratio = (elevationPx / maxElevationPx).coerceIn(0f, 1f)
        return (smoothstep(0f, 0.35f, ratio) * 255f + 0.5f).toInt().coerceIn(0, 255)
    }
}
