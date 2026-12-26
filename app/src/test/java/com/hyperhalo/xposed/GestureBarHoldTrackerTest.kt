package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureBarHoldTrackerTest {

    private val screenW = 1080
    private val screenH = 2400
    private val barHeightPx = 144f // 48dp @ 3x
    private val slopPx = 42f       // 14dp @ 3x

    @Test
    fun `hold inside bottom bar progresses from grace to transition`() {
        val tracker = GestureBarHoldTracker(graceMs = 55L, transitionDurationMs = 320L)
        val down = tracker.onTouch(
            GestureBarHoldTracker.ACTION_DOWN, 1,
            x = 540f, y = 2360f,
            screenW = screenW, screenH = screenH,
            barHeightPx = barHeightPx, slopPx = slopPx
        )
        assertTrue(down is GestureBarHoldTracker.Action.ScheduleGrace)
        val gen = (down as GestureBarHoldTracker.Action.ScheduleGrace).generation
        assertEquals(55L, down.delayMs)
        assertTrue(tracker.isTracking())
        assertFalse(tracker.isTransitioning())

        val start = tracker.onGraceTimeout(gen)
        assertEquals(GestureBarHoldTracker.Action.StartTransition(gen, 320L), start)
        assertTrue(tracker.isTracking())
        assertTrue(tracker.isTransitioning())

        // Tiny jitter keeps transition active.
        assertEquals(
            GestureBarHoldTracker.Action.None,
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_MOVE, 1,
                x = 550f, y = 2350f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            )
        )
        assertTrue(tracker.isTransitioning())
    }

    @Test
    fun `upward home swipe cancels before and after grace`() {
        val tracker = GestureBarHoldTracker()
        tracker.onTouch(
            GestureBarHoldTracker.ACTION_DOWN, 1,
            x = 540f, y = 2360f,
            screenW = screenW, screenH = screenH,
            barHeightPx = barHeightPx, slopPx = slopPx
        )
        assertEquals(
            GestureBarHoldTracker.Action.Cancel(wasTransitioning = false),
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_MOVE, 1,
                x = 540f, y = 2280f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            )
        )
        assertFalse(tracker.isTracking())
        assertFalse(tracker.isTransitioning())

        val g2 = (tracker.onTouch(
            GestureBarHoldTracker.ACTION_DOWN, 1,
            x = 540f, y = 2360f,
            screenW = screenW, screenH = screenH,
            barHeightPx = barHeightPx, slopPx = slopPx
        ) as GestureBarHoldTracker.Action.ScheduleGrace).generation
        tracker.onGraceTimeout(g2)
        assertTrue(tracker.isTransitioning())
        assertEquals(
            GestureBarHoldTracker.Action.Cancel(wasTransitioning = true),
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_MOVE, 1,
                x = 540f, y = 2250f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            )
        )
        assertFalse(tracker.isTracking())
        assertFalse(tracker.isTransitioning())
    }

    @Test
    fun `touch outside bottom gesture bar returns None`() {
        val tracker = GestureBarHoldTracker()
        // Above bar
        assertEquals(
            GestureBarHoldTracker.Action.None,
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_DOWN, 1,
                x = 540f, y = 1800f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            )
        )
        // Inside widened 0.10..0.90 horizontal strip
        assertTrue(
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_DOWN, 1,
                x = 120f, y = 2360f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            ) is GestureBarHoldTracker.Action.ScheduleGrace
        )
        tracker.reset()
        assertTrue(
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_DOWN, 1,
                x = 960f, y = 2360f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            ) is GestureBarHoldTracker.Action.ScheduleGrace
        )
        tracker.reset()
        // Too far left (< 0.10 * 1080 = 108)
        assertEquals(
            GestureBarHoldTracker.Action.None,
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_DOWN, 1,
                x = 90f, y = 2360f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            )
        )
        // Too far right (> 0.90 * 1080 = 972)
        assertEquals(
            GestureBarHoldTracker.Action.None,
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_DOWN, 1,
                x = 990f, y = 2360f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            )
        )
        assertFalse(tracker.isTracking())
    }

    @Test
    fun `multi finger cancels active hold and transition`() {
        val tracker = GestureBarHoldTracker()
        val gen = (tracker.onTouch(
            GestureBarHoldTracker.ACTION_DOWN, 1,
            x = 540f, y = 2360f,
            screenW = screenW, screenH = screenH,
            barHeightPx = barHeightPx, slopPx = slopPx
        ) as GestureBarHoldTracker.Action.ScheduleGrace).generation
        tracker.onGraceTimeout(gen)

        assertEquals(
            GestureBarHoldTracker.Action.Cancel(wasTransitioning = true),
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_POINTER_DOWN, 2,
                x = 540f, y = 2360f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            )
        )
        assertFalse(tracker.isTracking())
        assertFalse(tracker.isTransitioning())
    }

    @Test
    fun `onTriggerIntercepted resets state cleanly without cancel`() {
        val tracker = GestureBarHoldTracker()
        val gen = (tracker.onTouch(
            GestureBarHoldTracker.ACTION_DOWN, 1,
            x = 540f, y = 2360f,
            screenW = screenW, screenH = screenH,
            barHeightPx = barHeightPx, slopPx = slopPx
        ) as GestureBarHoldTracker.Action.ScheduleGrace).generation
        tracker.onGraceTimeout(gen)
        assertTrue(tracker.isTransitioning())

        tracker.onTriggerIntercepted()
        assertFalse(tracker.isTracking())
        assertFalse(tracker.isTransitioning())
        assertEquals(
            GestureBarHoldTracker.Action.None,
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_UP, 1,
                x = 540f, y = 2360f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            )
        )
    }

    @Test
    fun `onHoldTimeout fires trigger once and suppresses subsequent cancel from pilfer`() {
        val tracker = GestureBarHoldTracker(graceMs = 55L, transitionDurationMs = 340L)
        val gen = (tracker.onTouch(
            GestureBarHoldTracker.ACTION_DOWN, 1,
            x = 540f, y = 2360f,
            screenW = screenW, screenH = screenH,
            barHeightPx = barHeightPx, slopPx = slopPx
        ) as GestureBarHoldTracker.Action.ScheduleGrace).generation

        // Cannot fire before grace has transitioned
        assertEquals(GestureBarHoldTracker.Action.None, tracker.onHoldTimeout(gen))

        tracker.onGraceTimeout(gen)
        assertTrue(tracker.isTransitioning())

        // Stale generation is ignored
        assertEquals(GestureBarHoldTracker.Action.None, tracker.onHoldTimeout(gen + 1))

        // Matching generation fires trigger and clears state
        assertEquals(GestureBarHoldTracker.Action.FireTrigger(gen), tracker.onHoldTimeout(gen))
        assertFalse(tracker.isTracking())
        assertFalse(tracker.isTransitioning())

        // Follow-up ACTION_CANCEL emitted by pilferActiveGesture must not cancel capture
        assertEquals(
            GestureBarHoldTracker.Action.None,
            tracker.onTouch(
                GestureBarHoldTracker.ACTION_CANCEL, 1,
                x = 540f, y = 2360f,
                screenW = screenW, screenH = screenH,
                barHeightPx = barHeightPx, slopPx = slopPx
            )
        )
    }
}
