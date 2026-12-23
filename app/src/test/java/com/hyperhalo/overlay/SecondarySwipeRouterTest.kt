package com.hyperhalo.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondarySwipeRouterTest {

    @Test
    fun `isPointInDockScrollZone respects inward and outward pads on right dock`() {
        val inInward = SecondarySwipeLogic.isPointInDockScrollZone(
            x = 975f,
            y = 1000f,
            dockLeft = 1000f,
            dockTop = 600f,
            dockRight = 1066f,
            dockBottom = 1400f,
            dockOnRight = true,
            inwardPadPx = 32f,
            outwardPadPx = 24f,
            verticalPadPx = 24f
        )
        assertTrue(inInward)

        val tooFarLeft = SecondarySwipeLogic.isPointInDockScrollZone(
            x = 960f,
            y = 1000f,
            dockLeft = 1000f,
            dockTop = 600f,
            dockRight = 1066f,
            dockBottom = 1400f,
            dockOnRight = true,
            inwardPadPx = 32f,
            outwardPadPx = 24f,
            verticalPadPx = 24f
        )
        assertFalse(tooFarLeft)

        val inOutward = SecondarySwipeLogic.isPointInDockScrollZone(
            x = 1085f,
            y = 1420f,
            dockLeft = 1000f,
            dockTop = 600f,
            dockRight = 1066f,
            dockBottom = 1400f,
            dockOnRight = true,
            inwardPadPx = 32f,
            outwardPadPx = 24f,
            verticalPadPx = 24f
        )
        assertTrue(inOutward)
    }

    @Test
    fun `isPointInDockScrollZone respects inward and outward pads on left dock`() {
        val inInward = SecondarySwipeLogic.isPointInDockScrollZone(
            x = 105f,
            y = 580f,
            dockLeft = 12f,
            dockTop = 600f,
            dockRight = 78f,
            dockBottom = 1400f,
            dockOnRight = false,
            inwardPadPx = 32f,
            outwardPadPx = 24f,
            verticalPadPx = 24f
        )
        assertTrue(inInward)

        val tooFarRight = SecondarySwipeLogic.isPointInDockScrollZone(
            x = 120f,
            y = 1000f,
            dockLeft = 12f,
            dockTop = 600f,
            dockRight = 78f,
            dockBottom = 1400f,
            dockOnRight = false,
            inwardPadPx = 32f,
            outwardPadPx = 24f,
            verticalPadPx = 24f
        )
        assertFalse(tooFarRight)

        val tooHigh = SecondarySwipeLogic.isPointInDockScrollZone(
            x = 40f,
            y = 570f,
            dockLeft = 12f,
            dockTop = 600f,
            dockRight = 78f,
            dockBottom = 1400f,
            dockOnRight = false,
            inwardPadPx = 32f,
            outwardPadPx = 24f,
            verticalPadPx = 24f
        )
        assertFalse(tooHigh)
    }

    @Test
    fun `scrollTracker returns natural delta and accumulates subpixel remainders`() {
        val tracker = SecondarySwipeLogic.ScrollTracker(
            minFlingVelocityPxPerSec = 100f,
            maxFlingVelocityPxPerSec = 2000f
        )
        tracker.reset(startY = 500f, nowMs = 0L)

        // Small upward moves accumulate to a full positive scrollBy pixel
        assertEquals(0, tracker.onMove(499.4f, 16L))
        assertEquals(1, tracker.onMove(498.8f, 32L))

        // Larger upward move scrolls content down (positive dy)
        assertEquals(20, tracker.onMove(478.8f, 48L))
        // Downward move scrolls content up (negative dy)
        assertEquals(-10, tracker.onMove(488.8f, 64L))
    }

    @Test
    fun `scrollTracker computes clamped fling velocity and suppresses tiny drifts`() {
        val fast = SecondarySwipeLogic.ScrollTracker(
            minFlingVelocityPxPerSec = 200f,
            maxFlingVelocityPxPerSec = 1500f
        )
        fast.reset(startY = 1000f, nowMs = 0L)
        fast.onMove(900f, 16L)
        assertEquals(1500, fast.finishFlingVelocityY())

        val slow = SecondarySwipeLogic.ScrollTracker(
            minFlingVelocityPxPerSec = 200f,
            maxFlingVelocityPxPerSec = 1500f
        )
        slow.reset(startY = 1000f, nowMs = 0L)
        slow.onMove(999f, 50L)
        assertEquals(0, slow.finishFlingVelocityY())
    }

    @Test
    fun `isPointInEdgeBackZone detects left and right edges while respecting vertical margins`() {
        val w = 1080
        val h = 2400
        val edge = 60f // 20dp at 3x density
        val vMargin = 144f

        assertTrue(SecondarySwipeLogic.isPointInEdgeBackZone(10f, 1200f, w, h, edge, vMargin))
        assertTrue(SecondarySwipeLogic.isPointInEdgeBackZone(1065f, 1200f, w, h, edge, vMargin))
        assertFalse(SecondarySwipeLogic.isPointInEdgeBackZone(80f, 1200f, w, h, edge, vMargin))
        assertFalse(SecondarySwipeLogic.isPointInEdgeBackZone(540f, 1200f, w, h, edge, vMargin))
        assertFalse(SecondarySwipeLogic.isPointInEdgeBackZone(10f, 100f, w, h, edge, vMargin))
        assertFalse(SecondarySwipeLogic.isPointInEdgeBackZone(1065f, 2320f, w, h, edge, vMargin))
    }

    @Test
    fun `edgeBackTracker supports single-stage inward trigger, disarm, and tight vertical cancel`() {
        val tracker = SecondarySwipeLogic.EdgeBackTracker(
            triggerPx = 114f, // 38dp at 3x density
            cancelPx = 54f,   // 18dp at 3x density
            maxVerticalDriftPx = 66f // 22dp at 3x density
        )

        // Left edge inward swipe arms and triggers on release
        tracker.reset(startX = 12f, startY = 1000f, fromLeftEdge = true)
        assertEquals(SecondarySwipeLogic.EdgeBackMoveResult.UNCHANGED, tracker.onMove(90f, 1010f))
        assertEquals(SecondarySwipeLogic.EdgeBackMoveResult.ARMED_NOW, tracker.onMove(140f, 1020f))
        assertTrue(tracker.armed)
        assertTrue(tracker.finishShouldTrigger())

        // Right edge inward swipe then pull back disarms
        tracker.reset(startX = 1068f, startY = 1000f, fromLeftEdge = false)
        assertEquals(SecondarySwipeLogic.EdgeBackMoveResult.ARMED_NOW, tracker.onMove(930f, 1000f))
        assertEquals(SecondarySwipeLogic.EdgeBackMoveResult.DISARMED, tracker.onMove(1030f, 1000f))
        assertFalse(tracker.armed)
        assertFalse(tracker.finishShouldTrigger())

        // Moderate vertical drift (~25dp) near the edge cancels quickly so host scrolling feels immediate
        tracker.reset(startX = 12f, startY = 1000f, fromLeftEdge = true)
        assertEquals(SecondarySwipeLogic.EdgeBackMoveResult.CANCELLED, tracker.onMove(24f, 1075f))
        assertTrue(tracker.cancelled)
        assertFalse(tracker.finishShouldTrigger())

        // Diagonal scroll favoring vertical cancels at absDy > inwardDx * 1.25f
        tracker.reset(startX = 12f, startY = 1000f, fromLeftEdge = true)
        assertEquals(SecondarySwipeLogic.EdgeBackMoveResult.CANCELLED, tracker.onMove(72f, 1080f))
        assertTrue(tracker.cancelled)
        assertFalse(tracker.finishShouldTrigger())
    }
}
