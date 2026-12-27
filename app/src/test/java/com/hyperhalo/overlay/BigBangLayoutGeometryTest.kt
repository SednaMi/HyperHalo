package com.hyperhalo.overlay

import com.hyperhalo.core.PortalSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BigBangLayoutGeometryTest {

    private val screenW = 1080
    private val dockWidth = 198 // 66dp @ 3x
    private val restingDockMarginPx = 33 // 11dp @ 3x
    private val fallbackDockWidthPx = 198
    private val dockGapPx = 30 // 10dp @ 3x
    private val outerMarginPx = 42 // 14dp @ 3x
    private val minCardWidthPx = 540 // 180dp @ 3x

    @Test
    fun rightDockWithStaleOffscreenLeftNeverOverlapsRestingDock() {
        val settledDockLeft = screenW - restingDockMarginPx - dockWidth
        val staleLeftOnScreen = screenW + 48 - dockWidth // simulates x = -16dp animation start

        val (baseX, cardMaxW) = BigBangPanelController.computeHorizontalBounds(
            activeSide = PortalSide.RIGHT,
            screenW = screenW,
            dockLeftOnScreen = staleLeftOnScreen,
            dockWidth = dockWidth,
            restingDockMarginPx = restingDockMarginPx,
            fallbackDockWidthPx = fallbackDockWidthPx,
            dockGapPx = dockGapPx,
            outerMarginPx = outerMarginPx,
            minCardWidthPx = minCardWidthPx
        )

        assertEquals(outerMarginPx, baseX)
        assertTrue(
            "Expected baseX ($baseX) + cardMaxW ($cardMaxW) <= settledDockLeft ($settledDockLeft) - gap ($dockGapPx)",
            baseX + cardMaxW <= settledDockLeft - dockGapPx
        )
    }

    @Test
    fun rightDockWithInwardPositionUsesTighterBound() {
        val inwardDockLeft = screenW - restingDockMarginPx - dockWidth - 60

        val (baseX, cardMaxW) = BigBangPanelController.computeHorizontalBounds(
            activeSide = PortalSide.RIGHT,
            screenW = screenW,
            dockLeftOnScreen = inwardDockLeft,
            dockWidth = dockWidth,
            restingDockMarginPx = restingDockMarginPx,
            fallbackDockWidthPx = fallbackDockWidthPx,
            dockGapPx = dockGapPx,
            outerMarginPx = outerMarginPx,
            minCardWidthPx = minCardWidthPx
        )

        assertEquals(outerMarginPx, baseX)
        assertTrue(baseX + cardMaxW <= inwardDockLeft - dockGapPx)
    }

    @Test
    fun rightDockWithZeroWidthUsesFallbackRestingDock() {
        val settledDockLeft = screenW - restingDockMarginPx - fallbackDockWidthPx

        val (baseX, cardMaxW) = BigBangPanelController.computeHorizontalBounds(
            activeSide = PortalSide.RIGHT,
            screenW = screenW,
            dockLeftOnScreen = 0,
            dockWidth = 0,
            restingDockMarginPx = restingDockMarginPx,
            fallbackDockWidthPx = fallbackDockWidthPx,
            dockGapPx = dockGapPx,
            outerMarginPx = outerMarginPx,
            minCardWidthPx = minCardWidthPx
        )

        assertEquals(outerMarginPx, baseX)
        assertTrue(baseX + cardMaxW <= settledDockLeft - dockGapPx)
    }

    @Test
    fun leftDockWithStaleOffscreenLeftNeverOverlapsRestingDock() {
        val settledDockRight = restingDockMarginPx + dockWidth
        val staleLeftOnScreen = -48 // simulates x = -16dp animation start

        val (baseX, cardMaxW) = BigBangPanelController.computeHorizontalBounds(
            activeSide = PortalSide.LEFT,
            screenW = screenW,
            dockLeftOnScreen = staleLeftOnScreen,
            dockWidth = dockWidth,
            restingDockMarginPx = restingDockMarginPx,
            fallbackDockWidthPx = fallbackDockWidthPx,
            dockGapPx = dockGapPx,
            outerMarginPx = outerMarginPx,
            minCardWidthPx = minCardWidthPx
        )

        assertTrue(
            "Expected baseX ($baseX) >= settledDockRight ($settledDockRight) + gap ($dockGapPx)",
            baseX >= settledDockRight + dockGapPx
        )
        assertTrue(baseX + cardMaxW <= screenW - outerMarginPx)
    }

    @Test
    fun leftDockWithInwardPositionUsesFurtherRightBound() {
        val inwardDockLeft = restingDockMarginPx + 60
        val inwardDockRight = inwardDockLeft + dockWidth

        val (baseX, cardMaxW) = BigBangPanelController.computeHorizontalBounds(
            activeSide = PortalSide.LEFT,
            screenW = screenW,
            dockLeftOnScreen = inwardDockLeft,
            dockWidth = dockWidth,
            restingDockMarginPx = restingDockMarginPx,
            fallbackDockWidthPx = fallbackDockWidthPx,
            dockGapPx = dockGapPx,
            outerMarginPx = outerMarginPx,
            minCardWidthPx = minCardWidthPx
        )

        assertTrue(baseX >= inwardDockRight + dockGapPx)
        assertTrue(baseX + cardMaxW <= screenW - outerMarginPx)
    }

    @Test
    fun leftDockWithZeroWidthUsesFallbackRestingDock() {
        val settledDockRight = restingDockMarginPx + fallbackDockWidthPx

        val (baseX, cardMaxW) = BigBangPanelController.computeHorizontalBounds(
            activeSide = PortalSide.LEFT,
            screenW = screenW,
            dockLeftOnScreen = -48,
            dockWidth = 0,
            restingDockMarginPx = restingDockMarginPx,
            fallbackDockWidthPx = fallbackDockWidthPx,
            dockGapPx = dockGapPx,
            outerMarginPx = outerMarginPx,
            minCardWidthPx = minCardWidthPx
        )

        assertTrue(baseX >= settledDockRight + dockGapPx)
        assertTrue(baseX + cardMaxW <= screenW - outerMarginPx)
    }

    @Test
    fun rightDockIgnoresOppositeSideStaleDockLeft() {
        val settledDockLeft = screenW - restingDockMarginPx - dockWidth
        val (baseX, cardMaxW) = BigBangPanelController.computeHorizontalBounds(
            activeSide = PortalSide.RIGHT,
            screenW = screenW,
            dockLeftOnScreen = restingDockMarginPx,
            dockWidth = dockWidth,
            restingDockMarginPx = restingDockMarginPx,
            fallbackDockWidthPx = fallbackDockWidthPx,
            dockGapPx = dockGapPx,
            outerMarginPx = outerMarginPx,
            minCardWidthPx = minCardWidthPx
        )

        assertEquals(outerMarginPx, baseX)
        assertEquals(settledDockLeft - dockGapPx - outerMarginPx, cardMaxW)
    }

    @Test
    fun leftDockIgnoresOppositeSideStaleDockLeft() {
        val settledDockRight = restingDockMarginPx + dockWidth
        val (baseX, cardMaxW) = BigBangPanelController.computeHorizontalBounds(
            activeSide = PortalSide.LEFT,
            screenW = screenW,
            dockLeftOnScreen = screenW - restingDockMarginPx - dockWidth,
            dockWidth = dockWidth,
            restingDockMarginPx = restingDockMarginPx,
            fallbackDockWidthPx = fallbackDockWidthPx,
            dockGapPx = dockGapPx,
            outerMarginPx = outerMarginPx,
            minCardWidthPx = minCardWidthPx
        )

        assertEquals(settledDockRight + dockGapPx, baseX)
        assertEquals(screenW - baseX - outerMarginPx, cardMaxW)
    }

    @Test
    fun shouldRelayoutTopCardDetectsWidthOrHeightChange() {
        assertTrue(BigBangPanelController.shouldRelayoutTopCard(600, 300, 620, 300))
        assertTrue(BigBangPanelController.shouldRelayoutTopCard(600, 300, 600, 360))
        assertTrue(BigBangPanelController.shouldRelayoutTopCard(600, 300, 620, 360))
        org.junit.Assert.assertFalse(BigBangPanelController.shouldRelayoutTopCard(600, 300, 600, 300))
    }
}
