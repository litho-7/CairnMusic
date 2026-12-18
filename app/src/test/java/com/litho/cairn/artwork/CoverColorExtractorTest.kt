package com.litho.cairn.artwork

import com.litho.cairn.theme.CairnColorMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

class CoverColorExtractorTest {

    private val fallback = 0xFF2A9D8F.toInt()

    @Test
    fun `dominant muted green beats skin tones and tiny saturated pink accent`() {
        val pixels = buildPixels(
            0xFF516C48.toInt() to 280, // olive green border
            0xFF3E5634.toInt() to 45,  // dark green handset
            0xFFF0C6B4.toInt() to 70,  // skin tone
            0xFFD9A896.toInt() to 28,  // shaded skin
            0xFFDE8C99.toInt() to 6,   // pink lips (higher single-pixel chroma)
            0xFF555059.toInt() to 90,  // dark hair (near neutral)
            0xFFEDE9E8.toInt() to 57   // off-white background (neutral)
        )
        val result = CoverColorExtractor.extractAccentColorFromPixels(pixels, fallbackColor = fallback)
        assertTrue(
            "Expected green channel to dominate (got ${hex(result)})",
            CairnColorMath.green(result) > CairnColorMath.red(result) &&
                CairnColorMath.green(result) > CairnColorMath.blue(result)
        )
        val hue = labHueDeg(result)
        assertTrue("Expected green LAB hue in 115..155 deg (got $hue)", hue in 115.0..155.0)
    }

    @Test
    fun `hue window wraps smoothly around 0 and 360 degrees for red covers`() {
        val pixels = buildPixels(
            0xFFC62838.toInt() to 120,
            0xFFC93026.toInt() to 120,
            0xFF42A5F5.toInt() to 90
        )
        val result = CoverColorExtractor.extractAccentColorFromPixels(pixels, fallbackColor = fallback)
        assertTrue(
            "Expected red channel to dominate (got ${hex(result)})",
            CairnColorMath.red(result) > CairnColorMath.green(result) &&
                CairnColorMath.red(result) > CairnColorMath.blue(result)
        )
    }

    @Test
    fun `vivid subject wins over larger near-neutral tinted background`() {
        val pixels = buildPixels(
            0xFFE5DFD5.toInt() to 280, // muted cream paper
            0xFF1E88E5.toInt() to 140  // vivid blue subject
        )
        val result = CoverColorExtractor.extractAccentColorFromPixels(pixels, fallbackColor = fallback)
        assertTrue(
            "Expected blue channel to dominate (got ${hex(result)})",
            CairnColorMath.blue(result) > CairnColorMath.red(result)
        )
    }

    @Test
    fun `monochrome cover ignores single stray colored pixel`() {
        val pixels = buildPixels(
            0xFF303030.toInt() to 300,
            0xFFD0D0D0.toInt() to 275,
            0xFFFF0000.toInt() to 1
        )
        val result = CoverColorExtractor.extractAccentColorFromPixels(pixels, fallbackColor = fallback)
        val r = CairnColorMath.red(result)
        val g = CairnColorMath.green(result)
        val b = CairnColorMath.blue(result)
        assertTrue("Expected near-neutral fallback (got ${hex(result)})", abs(r - g) <= 2 && abs(g - b) <= 2)
    }

    @Test
    fun `mostly white cover with tiny rgb glitch fringe falls back to neutral`() {
        val pixels = buildPixels(
            0xFFFFFFFF.toInt() to 990,
            0xFF100CF6.toInt() to 6,   // electric blue glitch edge
            0xFFAB6BF3.toInt() to 6,   // purple chromatic-aberration edge
            0xFF6FF9FF.toInt() to 6,   // cyan edge
            0xFFDF5D39.toInt() to 4,   // orange edge
            0xFF111111.toInt() to 12   // dark glyph strokes
        )
        val result = CoverColorExtractor.extractAccentColorFromPixels(pixels, fallbackColor = fallback)
        val lab = DoubleArray(3)
        CairnColorMath.colorToLab(result, lab)
        assertTrue(
            "Expected neutral fallback for 98% white cover (got ${hex(result)}, C=${hypot(lab[1], lab[2])})",
            hypot(lab[1], lab[2]) < 10.0
        )
    }

    @Test
    fun `empty or fully transparent input returns fallback color`() {
        assertEquals(fallback, CoverColorExtractor.extractAccentColorFromPixels(IntArray(0), fallbackColor = fallback))
        val transparent = IntArray(64) { 0x00FF0000 }
        assertEquals(fallback, CoverColorExtractor.extractAccentColorFromPixels(transparent, fallbackColor = fallback))
    }

    private fun buildPixels(vararg entries: Pair<Int, Int>): IntArray {
        val total = entries.sumOf { it.second }
        val arr = IntArray(total)
        var idx = 0
        for ((color, count) in entries) {
            repeat(count) { arr[idx++] = color }
        }
        return arr
    }

    private fun labHueDeg(color: Int): Double {
        val lab = DoubleArray(3)
        CairnColorMath.colorToLab(color, lab)
        assertTrue("Expected chromatic result", hypot(lab[1], lab[2]) >= 10.0)
        var deg = Math.toDegrees(atan2(lab[2], lab[1]))
        if (deg < 0.0) deg += 360.0
        return deg
    }

    private fun hex(color: Int): String = "0x%08X".format(color)
}
