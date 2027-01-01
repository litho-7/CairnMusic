package com.litho.cairn.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class PaletteGeneratorTest {

    private val lightBase = CairnPalette.fromArray(
        intArrayOf(
            0xFF1C1F22.toInt(), // TEXT_PRIMARY
            0xFF616A72.toInt(), // TEXT_SECONDARY
            0xFFFFFFFF.toInt(), // ON_PRIMARY
            0xFFFFFFFF.toInt(), // ON_SECONDARY
            0xFFFFFFFF.toInt(), // ON_ERROR
            0xFFFAFAFA.toInt(), // BACKGROUND
            0xFFFFFFFF.toInt(), // SURFACE
            0xFFB00020.toInt(), // ERROR
            0xFFD84315.toInt(), // FAVORITE_ACTIVE
            0xFF264653.toInt(), // PRIMARY
            0xFF1A333D.toInt(), // PRIMARY_VARIANT
            0xFF2A9D8F.toInt(), // SECONDARY
            0xFF1F7A6F.toInt(), // SECONDARY_VARIANT
            0xFF1F7A6F.toInt(), // SECONDARY_TEXT
            0xFFF2F4F6.toInt(), // SURFACE_ELEVATED
            0xFFE3E7EB.toInt(), // DIVIDER
            0xFFE0F2F1.toInt(), // BADGE_ONLINE_BG
            0xFF00695C.toInt()  // BADGE_ONLINE_TEXT
        )
    )

    private val darkBase = CairnPalette.fromArray(
        intArrayOf(
            0xFFEEF1F4.toInt(), // TEXT_PRIMARY
            0xFF9AA3AC.toInt(), // TEXT_SECONDARY
            0xFF0E1D21.toInt(), // ON_PRIMARY
            0xFF0E1D21.toInt(), // ON_SECONDARY
            0xFF000000.toInt(), // ON_ERROR
            0xFF121416.toInt(), // BACKGROUND
            0xFF121416.toInt(), // SURFACE
            0xFFCF6679.toInt(), // ERROR
            0xFFFF7043.toInt(), // FAVORITE_ACTIVE
            0xFF8FB6C4.toInt(), // PRIMARY
            0xFF608694.toInt(), // PRIMARY_VARIANT
            0xFF80CBC4.toInt(), // SECONDARY
            0xFF4F9A94.toInt(), // SECONDARY_VARIANT
            0xFF80CBC4.toInt(), // SECONDARY_TEXT
            0xFF1E2226.toInt(), // SURFACE_ELEVATED
            0x1FFFFFFF.toInt(), // DIVIDER (MD2 12% white)
            0xFF1D3634.toInt(), // BADGE_ONLINE_BG
            0xFF80CBC4.toInt()  // BADGE_ONLINE_TEXT
        )
    )

    private val chromaticSeeds = listOf(
        0xFF2A9D8F.toInt(),
        0xFF1E88E5.toInt(),
        0xFF5C6BC0.toInt(),
        0xFF8E24AA.toInt(),
        0xFFD81B60.toInt(),
        0xFFE53935.toInt(),
        0xFFFB8C00.toInt(),
        0xFFFFB300.toInt(),
        0xFF43A047.toInt(),
        0xFF9E9D24.toInt(),
        0xFF6D4C41.toInt(),
        0xFF546E7A.toInt(),
        0xFFFF0000.toInt(),
        0xFFFFFF00.toInt(),
        0xFF00FF00.toInt(),
        0xFF0000FF.toInt()
    )

    private val neutralSeeds = listOf(
        0xFFFFFFFF.toInt(),
        0xFF000000.toInt(),
        0xFF808080.toInt()
    )

    @Test
    fun allSeedsMeetWcagContrastInLightAndDark() {
        val allSeeds = chromaticSeeds + neutralSeeds
        for (seed in allSeeds) {
            verifyPalette(PaletteGenerator.generate(lightBase, seed, night = false), night = false, seed = seed)
            verifyPalette(PaletteGenerator.generate(darkBase, seed, night = true), night = true, seed = seed)
        }
    }

    @Test
    fun chromaticSeedsTintBackgroundAndAmbientInLightAndDark() {
        for (seed in chromaticSeeds) {
            val light = PaletteGenerator.generate(lightBase, seed, night = false)
            assertNotEquals("Light background should tint for ${hex(seed)}", lightBase[Role.BACKGROUND], light[Role.BACKGROUND])
            assertNotEquals("Light ambientTop should differ from background for ${hex(seed)}", light[Role.BACKGROUND], light.ambientTop)
            assertTrue("Light palette should be marked tinted for ${hex(seed)}", light.isTinted)

            val dark = PaletteGenerator.generate(darkBase, seed, night = true)
            assertNotEquals("Dark background should tint for ${hex(seed)}", darkBase[Role.BACKGROUND], dark[Role.BACKGROUND])
            assertEquals("Dark 0dp surface must match background for ${hex(seed)}", dark[Role.BACKGROUND], dark[Role.SURFACE])
            assertNotEquals("Dark ambientTop should differ from background for ${hex(seed)}", dark[Role.BACKGROUND], dark.ambientTop)
            assertTrue("Dark palette should be marked tinted for ${hex(seed)}", dark.isTinted)
        }
    }

    @Test
    fun lightModeSurfacesStayHarmonizedAndDistinct() {
        for (seed in chromaticSeeds + neutralSeeds) {
            val light = PaletteGenerator.generate(lightBase, seed, night = false)
            val label = "light seed=${hex(seed)}"

            assertNotEquals("Light surface must stay distinct from background ($label)", light[Role.SURFACE], light[Role.BACKGROUND])
            assertTrue("Surface/background deltaE <= 2.5 ($label)", deltaE(light[Role.SURFACE], light[Role.BACKGROUND]) <= 2.5)
            assertTrue("Surface/ambientTop deltaE <= 4.0 ($label)", deltaE(light[Role.SURFACE], light.ambientTop) <= 4.0)
            assertTrue("Surface/miniSurface deltaE <= 3.5 ($label)", deltaE(light[Role.SURFACE], light.miniSurface) <= 3.5)
            assertTrue("Primary/secondary deltaE >= 18.0 ($label)", deltaE(light[Role.PRIMARY], light[Role.SECONDARY]) >= 18.0)
        }
    }

    @Test
    fun pureBlueSeedsStayBlueInsteadOfShiftingPurple() {
        val pureBlues = listOf(
            0xFF0000FF.toInt(),
            0xFF0033FF.toInt(),
            0xFF0066FF.toInt(),
            0xFF0088FF.toInt()
        )
        for (seed in pureBlues) {
            val dark = PaletteGenerator.generate(darkBase, seed, night = true)
            val secondary = dark[Role.SECONDARY]
            val primary = dark[Role.PRIMARY]
            val bg = dark[Role.BACKGROUND]
            assertTrue(
                "Dark secondary for ${hex(seed)} should stay blue, not lavender (got ${hex(secondary)})",
                CairnColorMath.blue(secondary) > CairnColorMath.red(secondary) &&
                    CairnColorMath.green(secondary) > CairnColorMath.red(secondary)
            )
            assertTrue(
                "Dark primary for ${hex(seed)} should stay cool blue (got ${hex(primary)})",
                CairnColorMath.blue(primary) > CairnColorMath.red(primary) &&
                    CairnColorMath.green(primary) > CairnColorMath.red(primary)
            )
            assertTrue(
                "Dark background for ${hex(seed)} should stay blue-tinted (got ${hex(bg)})",
                CairnColorMath.blue(bg) >= CairnColorMath.green(bg) &&
                    CairnColorMath.green(bg) >= CairnColorMath.red(bg)
            )
        }

        val purple = PaletteGenerator.generate(darkBase, 0xFF8E24AA.toInt(), night = true)[Role.SECONDARY]
        assertTrue(
            "True purple seed should remain purple (got ${hex(purple)})",
            CairnColorMath.red(purple) > CairnColorMath.green(purple) &&
                CairnColorMath.blue(purple) > CairnColorMath.green(purple)
        )
    }

    private fun deltaE(c1: Int, c2: Int): Double {
        val lab1 = DoubleArray(3)
        val lab2 = DoubleArray(3)
        CairnColorMath.colorToLab(c1, lab1)
        CairnColorMath.colorToLab(c2, lab2)
        val dl = lab1[0] - lab2[0]
        val da = lab1[1] - lab2[1]
        val db = lab1[2] - lab2[2]
        return sqrt(dl * dl + da * da + db * db)
    }

    private fun verifyPalette(p: CairnPalette, night: Boolean, seed: Int) {
        val label = "${if (night) "dark" else "light"} seed=${hex(seed)}"
        val surfaces = intArrayOf(p[Role.BACKGROUND], p[Role.SURFACE], p[Role.SURFACE_ELEVATED])
        val allSurfaces = surfaces + intArrayOf(p.ambientTop, p.miniSurface)

        if (night) {
            assertEquals("Dark surface must equal background ($label)", p[Role.BACKGROUND], p[Role.SURFACE])
            val divAlpha = (p[Role.DIVIDER] ushr 24) and 0xFF
            assertTrue("Dark divider should stay translucent ($label, alpha=$divAlpha)", divAlpha in 1..0x40)
            // Verify divider remains visibly lighter even on 16dp bottom sheets (~15% white overlay).
            val sheetBg = CairnColorMath.blend(p[Role.SURFACE], 0xFFFFFFFF.toInt(), 0.15f)
            val divOnSheet = CairnColorMath.blend(sheetBg, p[Role.DIVIDER] or 0xFF000000.toInt(), divAlpha / 255f)
            assertTrue(
                "Dark divider must contrast cleanly on 16dp sheet ($label)",
                CairnColorMath.contrast(divOnSheet, sheetBg) >= 1.3
            )
        }

        for (bg in surfaces) {
            val primaryMin = if (night) 4.5 else 7.0
            assertTrue(
                "PRIMARY contrast >= $primaryMin ($label)",
                CairnColorMath.contrast(p[Role.PRIMARY], bg) >= primaryMin
            )
            assertTrue(
                "SECONDARY_TEXT contrast >= 4.5 ($label)",
                CairnColorMath.contrast(p[Role.SECONDARY_TEXT], bg) >= 4.5
            )
        }

        for (bg in allSurfaces) {
            assertTrue(
                "TEXT_PRIMARY contrast >= 7.0 ($label)",
                CairnColorMath.contrast(p[Role.TEXT_PRIMARY], bg) >= 7.0
            )
            assertTrue(
                "TEXT_SECONDARY contrast >= 4.5 ($label)",
                CairnColorMath.contrast(p[Role.TEXT_SECONDARY], bg) >= 4.5
            )
        }

        assertTrue(
            "BADGE contrast >= 4.5 ($label)",
            CairnColorMath.contrast(p[Role.BADGE_ONLINE_TEXT], p[Role.BADGE_ONLINE_BG]) >= 4.5
        )
        assertTrue(
            "ON_PRIMARY contrast >= 3.0 ($label)",
            CairnColorMath.contrast(p[Role.ON_PRIMARY], p[Role.PRIMARY]) >= 3.0
        )
        assertTrue(
            "ON_SECONDARY contrast >= 3.0 ($label)",
            CairnColorMath.contrast(p[Role.ON_SECONDARY], p[Role.SECONDARY]) >= 3.0
        )
    }

    private fun hex(color: Int): String = "0x%08X".format(color)
}
