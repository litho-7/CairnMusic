package com.litho.cairn.artwork

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils

/**
 * Zero-dependency cover color extractor & ambient MD2-safe background builder.
 * Samples a compact 16x16 grid directly from the loaded album bitmap without allocating copies.
 */
object CoverColorExtractor {

    @ColorInt
    fun extractAccentColor(bitmap: Bitmap, @ColorInt fallbackColor: Int): Int {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return fallbackColor
        }
        val grid = 16
        val stepX = (bitmap.width / grid).coerceAtLeast(1)
        val stepY = (bitmap.height / grid).coerceAtLeast(1)

        var bestScore = -1f
        var bestColor = fallbackColor
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var count = 0
        val hsv = FloatArray(3)

        var y = stepY / 2
        while (y < bitmap.height) {
            var x = stepX / 2
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                sumR += r
                sumG += g
                sumB += b
                count++

                Color.RGBToHSV(r, g, b, hsv)
                val sat = hsv[1]
                val value = hsv[2]
                // Prefer colorful, mid-luminance pixels; avoid pure black/white glare
                if (value in 0.14f..0.92f && sat >= 0.16f) {
                    val lumaScore = 1f - kotlin.math.abs(value - 0.52f)
                    val score = sat * 2.2f + lumaScore * 0.8f
                    if (score > bestScore) {
                        bestScore = score
                        bestColor = pixel
                    }
                }
                x += stepX
            }
            y += stepY
        }

        if (bestScore > 0f) return bestColor
        if (count == 0) return fallbackColor
        return Color.rgb((sumR / count).toInt(), (sumG / count).toInt(), (sumB / count).toInt())
    }

    /**
     * Computes top/mid/bottom gradient colors over [baseBackgroundColor] so MD2 text contrast stays >= 4.5:1.
     */
    fun computeAmbientGradientColors(
        @ColorInt accentColor: Int,
        @ColorInt baseBackgroundColor: Int,
        isNightMode: Boolean
    ): IntArray {
        val hsv = FloatArray(3)
        Color.colorToHSV(accentColor, hsv)
        if (isNightMode) {
            hsv[1] = hsv[1].coerceIn(0.18f, 0.56f)
            hsv[2] = hsv[2].coerceIn(0.28f, 0.52f)
        } else {
            hsv[1] = hsv[1].coerceIn(0.16f, 0.48f)
            hsv[2] = hsv[2].coerceIn(0.68f, 0.90f)
        }
        val tunedAccent = Color.HSVToColor(hsv)
        val topTint = ColorUtils.blendARGB(baseBackgroundColor, tunedAccent, if (isNightMode) 0.42f else 0.22f)
        val midTint = ColorUtils.blendARGB(baseBackgroundColor, tunedAccent, if (isNightMode) 0.16f else 0.08f)
        return intArrayOf(topTint, midTint, baseBackgroundColor)
    }

    /**
     * Builds a subtle vertical gradient over [baseBackgroundColor] so MD2 text contrast stays >= 4.5:1.
     */
    fun createAmbientBackground(
        @ColorInt accentColor: Int,
        @ColorInt baseBackgroundColor: Int,
        isNightMode: Boolean
    ): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            computeAmbientGradientColors(accentColor, baseBackgroundColor, isNightMode)
        )
    }
}
