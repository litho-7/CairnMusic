package com.litho.cairn.theme

import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-JVM sRGB / CIE-LAB / WCAG contrast color math (mirrors `androidx.core.graphics.ColorUtils`
 * without touching Android framework classes so unit tests run directly on the JVM).
 */
internal object CairnColorMath {

    private const val XYZ_WHITE_REFERENCE_X = 95.047
    private const val XYZ_WHITE_REFERENCE_Y = 100.000
    private const val XYZ_WHITE_REFERENCE_Z = 108.883
    private const val XYZ_EPSILON = 0.008856
    private const val XYZ_KAPPA = 903.3

    fun argb(a: Int, r: Int, g: Int, b: Int): Int =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    fun alpha(color: Int): Int = (color ushr 24) and 0xFF
    fun red(color: Int): Int = (color ushr 16) and 0xFF
    fun green(color: Int): Int = (color ushr 8) and 0xFF
    fun blue(color: Int): Int = color and 0xFF

    fun blend(color1: Int, color2: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        val a = (alpha(color1) * inv + alpha(color2) * t).roundToInt()
        val r = (red(color1) * inv + red(color2) * t).roundToInt()
        val g = (green(color1) * inv + green(color2) * t).roundToInt()
        val b = (blue(color1) * inv + blue(color2) * t).roundToInt()
        return argb(a, r, g, b)
    }

    private val SRGB_TO_LINEAR = DoubleArray(256) { i ->
        val component = i / 255.0
        if (component < 0.04045) component / 12.92 else ((component + 0.055) / 1.055).pow(2.4)
    }

    fun colorToLab(color: Int, outLab: DoubleArray) {
        val sr = SRGB_TO_LINEAR[red(color)]
        val sg = SRGB_TO_LINEAR[green(color)]
        val sb = SRGB_TO_LINEAR[blue(color)]

        val x = 100.0 * (sr * 0.4124 + sg * 0.3576 + sb * 0.1805)
        val y = 100.0 * (sr * 0.2126 + sg * 0.7152 + sb * 0.0722)
        val z = 100.0 * (sr * 0.0193 + sg * 0.1192 + sb * 0.9505)

        val fx = pivotXyzComponent(x / XYZ_WHITE_REFERENCE_X)
        val fy = pivotXyzComponent(y / XYZ_WHITE_REFERENCE_Y)
        val fz = pivotXyzComponent(z / XYZ_WHITE_REFERENCE_Z)

        outLab[0] = max(0.0, 116.0 * fy - 16.0)
        outLab[1] = 500.0 * (fx - fy)
        outLab[2] = 200.0 * (fy - fz)
    }

    fun labToColor(l: Double, a: Double, b: Double): Int {
        val fy = (l + 16.0) / 116.0
        val fx = a / 500.0 + fy
        val fz = fy - b / 200.0

        val fx3 = fx * fx * fx
        val xr = if (fx3 > XYZ_EPSILON) fx3 else (116.0 * fx - 16.0) / XYZ_KAPPA
        val yr = if (l > XYZ_KAPPA * XYZ_EPSILON) fy * fy * fy else l / XYZ_KAPPA
        val fz3 = fz * fz * fz
        val zr = if (fz3 > XYZ_EPSILON) fz3 else (116.0 * fz - 16.0) / XYZ_KAPPA

        val x = xr * XYZ_WHITE_REFERENCE_X
        val y = yr * XYZ_WHITE_REFERENCE_Y
        val z = zr * XYZ_WHITE_REFERENCE_Z

        val rLin = (x * 3.2406 + y * -1.5372 + z * -0.4986) / 100.0
        val gLin = (x * -0.9689 + y * 1.8758 + z * 0.0415) / 100.0
        val bLin = (x * 0.0557 + y * -0.2040 + z * 1.0570) / 100.0

        return argb(
            255,
            delinearize(rLin),
            delinearize(gLin),
            delinearize(bLin)
        )
    }

    fun relativeLuminance(color: Int): Double {
        val r = SRGB_TO_LINEAR[red(color)]
        val g = SRGB_TO_LINEAR[green(color)]
        val b = SRGB_TO_LINEAR[blue(color)]
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    fun contrast(foreground: Int, background: Int): Double {
        val bgOpaque = background or 0xFF000000.toInt()
        val fgAlpha = alpha(foreground)
        val fg = if (fgAlpha < 255) composite(foreground, bgOpaque) else foreground
        val l1 = relativeLuminance(fg) + 0.05
        val l2 = relativeLuminance(bgOpaque) + 0.05
        return max(l1, l2) / min(l1, l2)
    }

    private fun composite(fg: Int, bg: Int): Int {
        val fa = alpha(fg) / 255.0
        val inv = 1.0 - fa
        val r = (red(fg) * fa + red(bg) * inv).roundToInt()
        val g = (green(fg) * fa + green(bg) * inv).roundToInt()
        val b = (blue(fg) * fa + blue(bg) * inv).roundToInt()
        return argb(255, r, g, b)
    }

    private fun delinearize(component: Double): Int {
        val srgb = if (component > 0.0031308) {
            1.055 * component.pow(1.0 / 2.4) - 0.055
        } else {
            12.92 * component
        }
        return (srgb * 255.0).roundToInt().coerceIn(0, 255)
    }

    private fun pivotXyzComponent(component: Double): Double =
        if (component > XYZ_EPSILON) cbrt(component) else (XYZ_KAPPA * component + 16.0) / 116.0
}
