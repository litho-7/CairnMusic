package com.litho.cairn.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class CairnOverflowMenuTest {

    @Test
    fun sanitizeDividersStripsLeadingTrailingAndConsecutiveDividers() {
        val raw = listOf("---", "A", "---", "---", "B", "---")
        val cleaned = CairnMenuLayoutMath.sanitizeDividers(raw) { it == "---" }
        assertEquals(listOf("A", "---", "B"), cleaned)

        val onlyDividers = listOf("---", "---")
        assertEquals(emptyList<String>(), CairnMenuLayoutMath.sanitizeDividers(onlyDividers) { it == "---" })
    }

    @Test
    fun computePlacementCoversAnchorOrOpensAboveBelowWithoutOverflowingViewport() {
        // Standard overflow near top: covers anchor downward
        val topCover = CairnMenuLayoutMath.computePlacement(
            anchorMode = CairnMenuLayoutMath.AnchorMode.COVER_ANCHOR,
            anchorTop = 100,
            anchorBottom = 148,
            displayTop = 0,
            displayBottom = 1000,
            totalHeightPx = 240,
            minRowHeightPx = 48,
            gapPx = 4
        )
        assertEquals(240, topCover.heightPx)
        assertEquals(-48, topCover.verticalOffsetPx)

        // Standard overflow near bottom: covers anchor upward
        val bottomCover = CairnMenuLayoutMath.computePlacement(
            anchorMode = CairnMenuLayoutMath.AnchorMode.COVER_ANCHOR,
            anchorTop = 900,
            anchorBottom = 948,
            displayTop = 0,
            displayBottom = 1000,
            totalHeightPx = 240,
            minRowHeightPx = 48,
            gapPx = 4
        )
        assertEquals(240, bottomCover.heightPx)
        assertEquals(-240, bottomCover.verticalOffsetPx)

        // Dropdown label near bottom (e.g. player quality switcher): opens cleanly ABOVE anchor
        val bottomDropdown = CairnMenuLayoutMath.computePlacement(
            anchorMode = CairnMenuLayoutMath.AnchorMode.BELOW_OR_ABOVE,
            anchorTop = 860,
            anchorBottom = 884,
            displayTop = 0,
            displayBottom = 1000,
            totalHeightPx = 210,
            minRowHeightPx = 48,
            gapPx = 4
        )
        assertEquals(210, bottomDropdown.heightPx)
        assertEquals(-(24 + 210 + 4), bottomDropdown.verticalOffsetPx)

        // Dropdown trigger in top toolbar (e.g. sort button): opens cleanly BELOW anchor
        val topDropdown = CairnMenuLayoutMath.computePlacement(
            anchorMode = CairnMenuLayoutMath.AnchorMode.BELOW_OR_ABOVE,
            anchorTop = 80,
            anchorBottom = 128,
            displayTop = 0,
            displayBottom = 1000,
            totalHeightPx = 210,
            minRowHeightPx = 48,
            gapPx = 4
        )
        assertEquals(210, topDropdown.heightPx)
        assertEquals(4, topDropdown.verticalOffsetPx)
    }
}
