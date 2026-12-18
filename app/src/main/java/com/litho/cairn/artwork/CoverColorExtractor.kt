package com.litho.cairn.artwork

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import com.litho.cairn.theme.CairnColorMath
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Zero-dependency cover color extractor & ambient MD2-safe background builder.
 * Samples a compact 32x32 grid directly from the loaded album bitmap and picks the dominant
 * chromatic hue cluster in CIE-LAB rather than a single high-saturation outlier pixel.
 */
object CoverColorExtractor {

    private const val SAMPLE_GRID = 32
    private const val HUE_BUCKETS = 360
    private const val HUE_WINDOW_HALF_WIDTH = 15
    private const val MIN_ALPHA = 128
    private const val MIN_LIGHTNESS = 10.0
    private const val MAX_LIGHTNESS = 92.0
    // Aligns with PaletteGenerator's neutrality threshold.
    private const val MIN_CHROMA = 10.0
    // Prevents extreme-chroma primary blue (#0000FF, C~134) from drowning out adjacent hues.
    private const val MAX_CHROMA_WEIGHT = 64.0
    // Rejects near-monochrome covers whose only color is tiny chromatic-aberration or logo fringes.
    private const val MIN_CHROMATIC_RATIO = 0.03

    @ColorInt
    fun extractAccentColor(bitmap: Bitmap, @ColorInt fallbackColor: Int): Int {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return fallbackColor
        }
        val width = bitmap.width
        val height = bitmap.height
        val cols = width.coerceAtMost(SAMPLE_GRID)
        val rows = height.coerceAtMost(SAMPLE_GRID)
        val rowPixels = IntArray(width)
        val samples = IntArray(cols * rows)
        var sampleCount = 0

        for (row in 0 until rows) {
            val y = (((row + 0.5) * height) / rows).toInt().coerceIn(0, height - 1)
            bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
            for (col in 0 until cols) {
                val x = (((col + 0.5) * width) / cols).toInt().coerceIn(0, width - 1)
                samples[sampleCount++] = rowPixels[x]
            }
        }

        return extractAccentColorFromPixels(samples, sampleCount, fallbackColor)
    }

    /**
     * Pure-JVM CIE-LAB chroma-weighted hue-cluster selector.
     * Each chromatic pixel contributes its perceptual chroma to its hue degree bucket; circular
     * smoothing over +/-15 degrees aggregates dominant color regions (e.g. muted green borders)
     * so small saturated accents (e.g. lips or tiny logos) cannot hijack the theme color.
     */
    @ColorInt
    internal fun extractAccentColorFromPixels(
        pixels: IntArray,
        count: Int = pixels.size,
        @ColorInt fallbackColor: Int
    ): Int {
        if (count <= 0) return fallbackColor

        val bucketWeight = DoubleArray(HUE_BUCKETS)
        val bucketCount = IntArray(HUE_BUCKETS)
        val bucketSumL = DoubleArray(HUE_BUCKETS)
        val bucketSumA = DoubleArray(HUE_BUCKETS)
        val bucketSumB = DoubleArray(HUE_BUCKETS)
        val lab = DoubleArray(3)

        var totalOpaque = 0
        var totalChromatic = 0
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L

        for (i in 0 until count) {
            val pixel = pixels[i]
            if (CairnColorMath.alpha(pixel) < MIN_ALPHA) continue
            totalOpaque++
            sumR += CairnColorMath.red(pixel)
            sumG += CairnColorMath.green(pixel)
            sumB += CairnColorMath.blue(pixel)

            CairnColorMath.colorToLab(pixel, lab)
            val l = lab[0]
            val a = lab[1]
            val b = lab[2]
            val chroma = hypot(a, b)
            if (l in MIN_LIGHTNESS..MAX_LIGHTNESS && chroma >= MIN_CHROMA) {
                var hueDeg = Math.toDegrees(atan2(b, a)).roundToInt() % HUE_BUCKETS
                if (hueDeg < 0) hueDeg += HUE_BUCKETS
                val weight = chroma.coerceAtMost(MAX_CHROMA_WEIGHT)
                bucketWeight[hueDeg] += weight
                bucketCount[hueDeg]++
                bucketSumL[hueDeg] += l * weight
                bucketSumA[hueDeg] += a * weight
                bucketSumB[hueDeg] += b * weight
                totalChromatic++
            }
        }

        if (totalOpaque == 0) return fallbackColor
        if (totalChromatic == 0 || totalChromatic.toDouble() / totalOpaque < MIN_CHROMATIC_RATIO) {
            return CairnColorMath.argb(
                255,
                (sumR / totalOpaque).toInt(),
                (sumG / totalOpaque).toInt(),
                (sumB / totalOpaque).toInt()
            )
        }

        var bestHue = 0
        var bestWeight = -1.0
        for (h in 0 until HUE_BUCKETS) {
            if (bucketCount[h] == 0) continue
            var windowWeight = 0.0
            for (d in -HUE_WINDOW_HALF_WIDTH..HUE_WINDOW_HALF_WIDTH) {
                val idx = (h + d + HUE_BUCKETS) % HUE_BUCKETS
                windowWeight += bucketWeight[idx]
            }
            if (windowWeight > bestWeight) {
                bestWeight = windowWeight
                bestHue = h
            }
        }

        if (bestWeight <= 0.0) {
            return CairnColorMath.argb(
                255,
                (sumR / totalOpaque).toInt(),
                (sumG / totalOpaque).toInt(),
                (sumB / totalOpaque).toInt()
            )
        }

        var sumL = 0.0
        var sumA = 0.0
        var sumBWeighted = 0.0
        for (d in -HUE_WINDOW_HALF_WIDTH..HUE_WINDOW_HALF_WIDTH) {
            val idx = (bestHue + d + HUE_BUCKETS) % HUE_BUCKETS
            sumL += bucketSumL[idx]
            sumA += bucketSumA[idx]
            sumBWeighted += bucketSumB[idx]
        }
        return CairnColorMath.labToColor(sumL / bestWeight, sumA / bestWeight, sumBWeighted / bestWeight)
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
        val isNeutral = hsv[1] < 0.06f
        if (isNightMode) {
            hsv[1] = if (isNeutral) 0f else hsv[1].coerceIn(0.18f, 0.56f)
            hsv[2] = hsv[2].coerceIn(0.28f, 0.52f)
        } else {
            hsv[1] = if (isNeutral) 0f else hsv[1].coerceIn(0.16f, 0.48f)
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
