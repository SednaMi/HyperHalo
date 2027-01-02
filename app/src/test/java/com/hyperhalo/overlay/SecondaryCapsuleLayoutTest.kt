package com.hyperhalo.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryCapsuleLayoutTest {

    private fun spec(
        count: Int,
        availableSideSpacePx: Int = 900,
        maxSafeHeightPx: Int = 2000
    ) = SecondaryCapsuleLayout.resolveLayoutSpec(
        actionCount = count,
        availableSideSpacePx = availableSideSpacePx,
        maxSafeHeightPx = maxSafeHeightPx,
        defaultWidthPx = 528, // 176dp @ 3x
        maxWidthPx = 552,     // 184dp @ 3x
        minWidthPx = 372,     // 124dp @ 3x
        sidebarGapPx = 30,    // 10dp @ 3x
        screenMarginPx = 48,  // 16dp @ 3x
        paddingPx = 24,       // 8dp @ 3x
        cellGapPx = 18,       // 6dp @ 3x
        singleBannerHeightPx = 144, // 48dp @ 3x
        topBannerHeightPx = 138,    // 46dp @ 3x
        gridCellHeightPx = 192      // 64dp @ 3x
    )

    @Test
    fun resolveLayoutSpec_singleItemUsesCompactFullWidthBanner() {
        val s = spec(1)
        assertEquals(528, s.widthPx)
        assertEquals(1, s.rows.size)
        assertTrue(s.rows[0].isBanner)
        assertEquals(0, s.rows[0].startIndex)
        assertEquals(1, s.rows[0].count)
        assertEquals(144, s.rows[0].heightPx)
        assertFalse(s.scrollable)
    }

    @Test
    fun resolveLayoutSpec_evenCountsUsePureTwoColumnGrid() {
        for (count in listOf(2, 4, 6)) {
            val s = spec(count)
            assertEquals(528, s.widthPx)
            assertEquals(count / 2, s.rows.size)
            assertTrue(s.rows.none { it.isBanner })
            assertTrue(s.rows.all { it.count == 2 && it.heightPx == 192 })
            assertFalse(s.scrollable)
        }
    }

    @Test
    fun resolveLayoutSpec_oddCountsAtLeastThreeUseTopBannerPlusEvenGrid() {
        val s5 = spec(5) // WeChat
        assertEquals(3, s5.rows.size)
        assertTrue(s5.rows[0].isBanner)
        assertEquals(0, s5.rows[0].startIndex)
        assertEquals(1, s5.rows[0].count)
        assertEquals(138, s5.rows[0].heightPx)
        assertFalse(s5.rows[1].isBanner)
        assertEquals(1, s5.rows[1].startIndex)
        assertEquals(2, s5.rows[1].count)
        assertFalse(s5.rows[2].isBanner)
        assertEquals(3, s5.rows[2].startIndex)
        assertEquals(2, s5.rows[2].count)

        val s7 = spec(7) // QQ
        assertEquals(4, s7.rows.size)
        assertTrue(s7.rows[0].isBanner)
        assertEquals(1, s7.rows[1].startIndex)
        assertEquals(3, s7.rows[2].startIndex)
        assertEquals(5, s7.rows[3].startIndex)
        assertTrue(s7.rows.drop(1).all { !it.isBanner && it.count == 2 })
    }

    @Test
    fun resolveLayoutSpec_hardCapsWidthAndEnablesScrollOnOverflow() {
        // Tight side space: available(450) - gap(30) - margin(48) = 372
        val narrow = spec(count = 7, availableSideSpacePx = 450)
        assertEquals(372, narrow.widthPx)

        // Very tight side space: clamps cleanly below minWidthPx without overflowing
        val tiny = spec(count = 2, availableSideSpacePx = 300)
        assertEquals(222, tiny.widthPx)

        // Overflow height activates scrolling
        val tall = spec(count = 15, maxSafeHeightPx = 900)
        assertTrue(tall.scrollable)
        assertEquals(900, tall.windowHeightPx)
        assertTrue(tall.contentHeightPx > 900)
    }

    @Test
    fun computeWindowPosition_alignsSymmetricallyAndClampsSafely() {
        // Right sidebar -> bubble opens left with exact 10dp (30px) gap
        val (rx, ry) = SecondaryCapsuleLayout.computeWindowPosition(
            bubbleWidthPx = 528,
            bubbleHeightPx = 700,
            row0HeightPx = 138,
            paddingPx = 24,
            slotCenterY = 800,
            dockLeft = 900,
            dockRight = 1098,
            capsuleOnLeft = true,
            screenWidth = 1120,
            screenHeight = 2436,
            leftSafePx = 48,
            rightSafePx = 48,
            topSafePx = 120,
            bottomSafePx = 96,
            sidebarGapPx = 30
        )
        assertEquals(900 - 30 - 528, rx)
        assertEquals(800 - (24 + 69), ry)

        // Left sidebar -> bubble opens right with exact 10dp (30px) gap
        val (lx, ly) = SecondaryCapsuleLayout.computeWindowPosition(
            bubbleWidthPx = 528,
            bubbleHeightPx = 700,
            row0HeightPx = 192,
            paddingPx = 24,
            slotCenterY = 2300, // near bottom -> clamps to bottom safe area
            dockLeft = 22,
            dockRight = 220,
            capsuleOnLeft = false,
            screenWidth = 1120,
            screenHeight = 2436,
            leftSafePx = 48,
            rightSafePx = 48,
            topSafePx = 120,
            bottomSafePx = 96,
            sidebarGapPx = 30
        )
        assertEquals(220 + 30, lx)
        assertEquals(2436 - 96 - 700, ly)
    }

    @Test
    fun classifyPointer_recognizesBubbleBridgeTriggerAndOutside() {
        val bubbleRightDock = SecondaryCapsuleLayout.RectBounds(342, 600, 870, 1200)
        val triggerRightDock = SecondaryCapsuleLayout.RectBounds(900, 620, 1080, 780)

        assertEquals(
            SecondaryCapsuleLayout.PointerZone.INSIDE_BUBBLE,
            SecondaryCapsuleLayout.classifyPointer(500f, 800f, bubbleRightDock, triggerRightDock, true, 42, 36)
        )
        assertEquals(
            SecondaryCapsuleLayout.PointerZone.IN_BRIDGE,
            SecondaryCapsuleLayout.classifyPointer(885f, 700f, bubbleRightDock, triggerRightDock, true, 42, 36)
        )
        assertEquals(
            SecondaryCapsuleLayout.PointerZone.ON_TRIGGER,
            SecondaryCapsuleLayout.classifyPointer(990f, 700f, bubbleRightDock, triggerRightDock, true, 42, 36)
        )
        assertEquals(
            SecondaryCapsuleLayout.PointerZone.OUTSIDE,
            SecondaryCapsuleLayout.classifyPointer(120f, 1500f, bubbleRightDock, triggerRightDock, true, 42, 36)
        )

        // Left dock symmetry
        val triggerLeftDock = SecondaryCapsuleLayout.RectBounds(40, 620, 220, 780)
        val bubbleLeftDock = SecondaryCapsuleLayout.RectBounds(250, 600, 778, 1200)
        assertEquals(
            SecondaryCapsuleLayout.PointerZone.IN_BRIDGE,
            SecondaryCapsuleLayout.classifyPointer(235f, 700f, bubbleLeftDock, triggerLeftDock, false, 42, 36)
        )

        // Exact seam & diagonal safe-corridor from dock icon toward lower row of a tall bubble
        assertEquals(
            SecondaryCapsuleLayout.PointerZone.IN_BRIDGE,
            SecondaryCapsuleLayout.classifyPointer(900f, 1020f, bubbleRightDock, triggerRightDock, true, 42, 36)
        )
        assertEquals(
            SecondaryCapsuleLayout.PointerZone.IN_BRIDGE,
            SecondaryCapsuleLayout.classifyPointer(920f, 1020f, bubbleRightDock, triggerRightDock, true, 42, 36)
        )
        // Center of an adjacent dock icon below trigger stays OUTSIDE so dock-slot switching stays crisp
        assertEquals(
            SecondaryCapsuleLayout.PointerZone.OUTSIDE,
            SecondaryCapsuleLayout.classifyPointer(990f, 1020f, bubbleRightDock, triggerRightDock, true, 42, 36)
        )
    }

    @Test
    fun findNearestChipIndex_handlesBannerPlusGridAndEmptyList() {
        assertEquals(-1, SecondaryCapsuleLayout.findNearestChipIndex(10f, 10f, emptyList()))

        val rects = listOf(
            SecondaryCapsuleLayout.RectBounds(24, 24, 504, 162),   // Banner row 0
            SecondaryCapsuleLayout.RectBounds(24, 180, 255, 372),  // Row 1 Col 0
            SecondaryCapsuleLayout.RectBounds(273, 180, 504, 372)  // Row 1 Col 1
        )

        assertEquals(0, SecondaryCapsuleLayout.findNearestChipIndex(400f, 90f, rects))
        assertEquals(1, SecondaryCapsuleLayout.findNearestChipIndex(100f, 280f, rects))
        assertEquals(2, SecondaryCapsuleLayout.findNearestChipIndex(450f, 300f, rects))
        // Gap between row 1 cols, closer to col 1
        assertEquals(2, SecondaryCapsuleLayout.findNearestChipIndex(268f, 260f, rects))
    }

    @Test
    fun capsuleAndDockTooltip_shareSameInnerAnchorGapAndConcentricCorners() {
        assertEquals(10, SecondaryCapsuleLayout.SIDEBAR_GAP_DP)
        assertEquals(
            SecondaryCapsuleLayout.OUTER_RADIUS_DP - SecondaryCapsuleLayout.PADDING_DP,
            SecondaryCapsuleLayout.INNER_RADIUS_DP
        )
        assertTrue(OverlayDesignTokens.CAPSULE_ENTER_MS in 120L..220L)
        assertTrue(OverlayDesignTokens.CAPSULE_EXIT_MS in 90L..180L)

        // Right dock: both capsule and dock tooltip align flush at dockLeft - gap
        val gapPx = 30
        val dockLeft = 900
        val dockRight = 1098
        val (capX, _) = SecondaryCapsuleLayout.computeWindowPosition(
            bubbleWidthPx = 528,
            bubbleHeightPx = 420,
            row0HeightPx = 138,
            paddingPx = 24,
            slotCenterY = 800,
            dockLeft = dockLeft,
            dockRight = dockRight,
            capsuleOnLeft = true,
            screenWidth = 1120,
            screenHeight = 2436,
            leftSafePx = 48,
            rightSafePx = 48,
            topSafePx = 120,
            bottomSafePx = 96,
            sidebarGapPx = gapPx
        )
        val (tipX, _) = PortalOverlayController.computeDockTooltipPosition(
            pillW = 300,
            pillH = 90,
            slotCenterY = 800,
            dockLeft = dockLeft,
            dockRight = dockRight,
            dockOnRight = true,
            screenW = 1120,
            screenH = 2436,
            leftSafePx = 48,
            rightSafePx = 48,
            topSafePx = 120,
            bottomSafePx = 96,
            gapPx = gapPx
        )
        assertEquals(dockLeft - gapPx, capX + 528)
        assertEquals(dockLeft - gapPx, tipX + 300)
    }
}
