package com.litho.cairn.theme

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Turns a single seed color into a complete MD2-compatible [CairnPalette] (light or dark).
 *
 * Works in CIE-LAB via [CairnColorMath] (pure JVM, zero extra dependency) so tones are perceptually
 * even, gently tints background/surface/ambient/MiniPlayer roles for cohesive app-wide theming,
 * and enforces WCAG AA contrast for every text and icon role against the actual tinted surfaces.
 */
object PaletteGenerator {

    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val HUE_SHIFT = 0.42 // ~24 degrees: primary sits next to the seed hue like the brand palette

    fun generate(base: CairnPalette, seed: Int, night: Boolean): CairnPalette {
        val opaqueSeed = seed or 0xFF000000.toInt()
        val lab = DoubleArray(3)
        CairnColorMath.colorToLab(opaqueSeed, lab)
        val rawHue = atan2(lab[2], lab[1])
        val seedChroma = hypot(lab[1], lab[2])
        // Near-gray seeds stay neutral; everything else is lifted to a vivid, usable chroma.
        val isNeutral = seedChroma < 10.0
        val chroma = if (isNeutral) seedChroma else seedChroma.coerceIn(28.0, 72.0)
        val (hue, primaryHueShift) = adjustBlueHue(opaqueSeed, rawHue)

        return if (night) {
            dark(base, hue, primaryHueShift, chroma, isNeutral)
        } else {
            light(base, hue, chroma, isNeutral)
        }
    }

    /**
     * Compensates for CIE-LAB's blue-to-purple Abney shift when lightness is changed on saturated
     * sRGB blues (e.g. #0000FF has LAB hue ~306 deg, which lifts to lavender #D2B8FD).
     * True purples (sRGB HSV hue > 255 deg) are left untouched.
     */
    private fun adjustBlueHue(seed: Int, rawLabHueRad: Double): Pair<Double, Double> {
        val hsvHue = srgbHueDeg(seed)
        var labHueDeg = Math.toDegrees(rawLabHueRad)
        if (labHueDeg < 0.0) labHueDeg += 360.0

        var adjustedDeg = labHueDeg
        var shiftRad = HUE_SHIFT
        if (hsvHue in 195.0..255.0 && labHueDeg > 265.0 && labHueDeg < 316.0) {
            val weight = if (hsvHue <= 242.0) {
                ((hsvHue - 195.0) / 25.0).coerceIn(0.0, 1.0)
            } else {
                ((255.0 - hsvHue) / 13.0).coerceIn(0.0, 1.0)
            }
            val targetDeg = 262.0 + ((hsvHue - 195.0) / 45.0) * 10.0
            adjustedDeg = labHueDeg + (targetDeg - labHueDeg) * weight
            shiftRad = -HUE_SHIFT
        } else if (hsvHue in 190.0..250.0) {
            shiftRad = -HUE_SHIFT
        }
        return Math.toRadians(adjustedDeg) to shiftRad
    }

    private fun srgbHueDeg(color: Int): Double {
        val r = CairnColorMath.red(color) / 255.0
        val g = CairnColorMath.green(color) / 255.0
        val b = CairnColorMath.blue(color) / 255.0
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val d = mx - mn
        if (d == 0.0) return 0.0
        var h = when (mx) {
            r -> 60.0 * (((g - b) / d) % 6.0)
            g -> 60.0 * ((b - r) / d + 2.0)
            else -> 60.0 * ((r - g) / d + 4.0)
        }
        if (h < 0.0) h += 360.0
        return h
    }

    private fun light(base: CairnPalette, hue: Double, chroma: Double, isNeutral: Boolean): CairnPalette {
        val textSecondary = base[Role.TEXT_SECONDARY]
        val textChecks = intArrayOf(textSecondary)

        val background = if (isNeutral) {
            base[Role.BACKGROUND]
        } else {
            ensureContrast(tone(98.1, min(chroma * 0.075, 3.4), hue), textChecks, 4.5, lighter = true)
        }
        val surface = if (isNeutral) {
            base[Role.SURFACE]
        } else {
            ensureContrast(tone(99.0, min(chroma * 0.065, 3.0), hue), textChecks, 4.5, lighter = true)
        }
        val surfaceElevated = if (isNeutral) {
            base[Role.SURFACE_ELEVATED]
        } else {
            ensureContrast(tone(95.6, min(chroma * 0.11, 5.0), hue), textChecks, 4.5, lighter = true)
        }
        val divider = if (isNeutral) {
            base[Role.DIVIDER]
        } else {
            tone(90.6, min(chroma * 0.10, 4.6), hue)
        }

        val surfaces = intArrayOf(background, surface, surfaceElevated)

        val primary = ensureContrast(tone(34.5, min(chroma * 0.72, 46.0), hue), surfaces, 7.0, lighter = false)
        val primaryVariant = tone(max(lightness(primary) - 8.0, 8.0), min(chroma * 0.65, 42.0), hue)

        // Secondary must keep >= 3:1 against its white "on" color (FAB icons, filled buttons).
        var secondary = tone(56.0, min(chroma, 62.0), hue)
        secondary = ensureContrast(secondary, intArrayOf(WHITE), 3.0, lighter = false)
        val secondaryText = ensureContrast(
            tone(44.0, min(chroma, 56.0), hue), surfaces, 4.5, lighter = false
        )

        val badgeBg = tone(94.0, min(chroma * 0.4, 14.0), hue)
        val badgeText = ensureContrast(tone(34.0, min(chroma, 40.0), hue), intArrayOf(badgeBg), 4.5, lighter = false)

        val rawAmbientTop = if (isNeutral) {
            CairnColorMath.blend(background, tone(94.5, 0.0, hue), 0.18f)
        } else {
            CairnColorMath.blend(background, tone(94.4, min(chroma * 0.20, 9.5), hue), 0.22f)
        }
        val ambientTop = ensureReadableWash(rawAmbientTop, background, textSecondary, 4.5)
        val miniSurface = ensureReadableWash(
            CairnColorMath.blend(surface, secondary, 0.035f),
            surface,
            textSecondary,
            4.5
        )

        return base.copy(
            overrides = mapOf(
                Role.BACKGROUND to background,
                Role.SURFACE to surface,
                Role.PRIMARY to primary,
                Role.PRIMARY_VARIANT to primaryVariant,
                Role.ON_PRIMARY to WHITE,
                Role.SECONDARY to secondary,
                Role.SECONDARY_VARIANT to secondaryText,
                Role.SECONDARY_TEXT to secondaryText,
                Role.ON_SECONDARY to WHITE,
                Role.SURFACE_ELEVATED to surfaceElevated,
                Role.DIVIDER to divider,
                Role.BADGE_ONLINE_BG to badgeBg,
                Role.BADGE_ONLINE_TEXT to badgeText
            ),
            ambientTop = ambientTop,
            miniSurface = miniSurface
        )
    }

    private fun dark(base: CairnPalette, hue: Double, primaryHueShift: Double, chroma: Double, isNeutral: Boolean): CairnPalette {
        val textSecondary = base[Role.TEXT_SECONDARY]
        val textChecks = intArrayOf(textSecondary)

        // In MD2 dark theme, 0dp surface MUST equal background so elevation overlays layer cleanly once.
        val background = if (isNeutral) {
            base[Role.BACKGROUND]
        } else {
            ensureContrast(tone(7.4, min(chroma * 0.14, 6.8), hue), textChecks, 4.5, lighter = false)
        }
        val surface = background
        val surfaceElevated = if (isNeutral) {
            base[Role.SURFACE_ELEVATED]
        } else {
            ensureContrast(tone(12.6, min(chroma * 0.16, 8.2), hue), textChecks, 4.5, lighter = false)
        }
        val divider = if (isNeutral) {
            base[Role.DIVIDER]
        } else {
            tone(19.8, min(chroma * 0.14, 7.2), hue)
        }

        val surfaces = intArrayOf(background, surface, surfaceElevated)

        val primary = ensureContrast(tone(75.0, min(chroma * 0.45, 30.0), hue + primaryHueShift), surfaces, 4.5, lighter = true)
        val primaryVariant = tone(56.0, min(chroma * 0.4, 28.0), hue + primaryHueShift)
        val secondary = ensureContrast(tone(79.0, min(chroma * 0.55, 38.0), hue), surfaces, 4.5, lighter = true)
        val secondaryVariant = tone(61.0, min(chroma * 0.45, 32.0), hue)
        val onAccent = tone(10.0, 6.0, hue)

        val badgeBg = tone(18.0, min(chroma * 0.3, 12.0), hue)
        val badgeText = ensureContrast(secondary, intArrayOf(badgeBg), 4.5, lighter = true)

        val rawAmbientTop = if (isNeutral) {
            CairnColorMath.blend(background, tone(26.0, 4.0, hue), 0.22f)
        } else {
            CairnColorMath.blend(background, tone(28.0, min(chroma * 0.45, 28.0), hue), 0.32f)
        }
        val ambientTop = ensureReadableWash(rawAmbientTop, background, textSecondary, 4.5)
        val miniSurface = ensureReadableWash(
            CairnColorMath.blend(surface, secondary, 0.12f),
            surface,
            textSecondary,
            4.5
        )

        return base.copy(
            overrides = mapOf(
                Role.BACKGROUND to background,
                Role.SURFACE to surface,
                Role.PRIMARY to primary,
                Role.PRIMARY_VARIANT to primaryVariant,
                Role.ON_PRIMARY to onAccent,
                Role.SECONDARY to secondary,
                Role.SECONDARY_VARIANT to secondaryVariant,
                Role.SECONDARY_TEXT to secondary,
                Role.ON_SECONDARY to onAccent,
                Role.SURFACE_ELEVATED to surfaceElevated,
                Role.DIVIDER to divider,
                Role.BADGE_ONLINE_BG to badgeBg,
                Role.BADGE_ONLINE_TEXT to badgeText
            ),
            ambientTop = ambientTop,
            miniSurface = miniSurface
        )
    }

    /** Color at CIE lightness [l] (0..100), chroma [c] and hue angle [hue] (radians). */
    private fun tone(l: Double, c: Double, hue: Double): Int =
        CairnColorMath.labToColor(l, c * cos(hue), c * sin(hue))

    private fun lightness(color: Int): Double {
        val lab = DoubleArray(3)
        CairnColorMath.colorToLab(color, lab)
        return lab[0]
    }

    /** Nudges lightness until [color] reaches [minRatio] contrast against every color in [against]. */
    private fun ensureContrast(color: Int, against: IntArray, minRatio: Double, lighter: Boolean): Int {
        fun ok(c: Int) = against.all { CairnColorMath.contrast(c, it) >= minRatio }
        if (ok(color)) return color
        val lab = DoubleArray(3)
        CairnColorMath.colorToLab(color, lab)
        var l = lab[0]
        repeat(100) {
            l = if (lighter) l + 1.0 else l - 1.0
            if (l !in 0.0..100.0) return color
            val candidate = CairnColorMath.labToColor(l, lab[1], lab[2])
            if (ok(candidate)) return candidate
        }
        return color
    }

    /** Pulls a tinted surface [wash] toward [fallbackSurface] until [textColor] meets [minRatio]. */
    private fun ensureReadableWash(wash: Int, fallbackSurface: Int, textColor: Int, minRatio: Double): Int {
        if (CairnColorMath.contrast(textColor, wash) >= minRatio) return wash
        for (step in 1..20) {
            val candidate = CairnColorMath.blend(wash, fallbackSurface, step / 20f)
            if (CairnColorMath.contrast(textColor, candidate) >= minRatio) return candidate
        }
        return fallbackSurface
    }
}
