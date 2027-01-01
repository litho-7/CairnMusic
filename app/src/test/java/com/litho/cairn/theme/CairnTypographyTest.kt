package com.litho.cairn.theme

import org.junit.Assert.assertEquals
import org.junit.Test

class CairnTypographyTest {

    @Test
    fun resolveRoleMapsMd2WeightsAndDisplaySizesAccurately() {
        assertEquals(
            CairnTypography.Role.SANS_REGULAR,
            CairnTypography.resolveRole(explicitRole = null, origWeight = 400, textSizeSp = 14f)
        )
        assertEquals(
            CairnTypography.Role.SANS_MEDIUM,
            CairnTypography.resolveRole(explicitRole = null, origWeight = 500, textSizeSp = 14f)
        )
        assertEquals(
            CairnTypography.Role.SANS_BOLD,
            CairnTypography.resolveRole(explicitRole = null, origWeight = 700, textSizeSp = 16f)
        )
        assertEquals(
            CairnTypography.Role.SERIF_DISPLAY,
            CairnTypography.resolveRole(explicitRole = null, origWeight = 500, textSizeSp = 20f)
        )
        assertEquals(
            CairnTypography.Role.SERIF_DISPLAY,
            CairnTypography.resolveRole(explicitRole = null, origWeight = 400, textSizeSp = 24f)
        )
    }

    @Test
    fun resolveRoleHonorsExplicitOverrideRegardlessOfSizeOrWeight() {
        assertEquals(
            CairnTypography.Role.SANS_MEDIUM,
            CairnTypography.resolveRole(
                explicitRole = CairnTypography.Role.SANS_MEDIUM,
                origWeight = 400,
                textSizeSp = 22f
            )
        )
        assertEquals(
            CairnTypography.Role.SERIF_DISPLAY,
            CairnTypography.resolveRole(
                explicitRole = CairnTypography.Role.SERIF_DISPLAY,
                origWeight = 400,
                textSizeSp = 15f
            )
        )
    }
}
