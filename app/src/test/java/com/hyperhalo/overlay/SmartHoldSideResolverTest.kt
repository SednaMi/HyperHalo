package com.hyperhalo.overlay

import com.hyperhalo.core.PortalSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmartHoldSideResolverTest {

    @Test
    fun `stage 1 stays unexpanded within 20dp deadzone near center`() {
        val result = SmartHoldSideResolver.resolveNextSide(
            currentSide = null,
            rawX = 550f,
            anchorX = 540f,
            screenW = 1080,
            dragThresholdPx = 60f
        )
        assertNull(result)
    }

    @Test
    fun `stage 1 expands left or right when horizontal drag exceeds 20dp or 30 percent edge`() {
        assertEquals(
            PortalSide.LEFT,
            SmartHoldSideResolver.resolveNextSide(null, 470f, 540f, 1080, 60f)
        )
        assertEquals(
            PortalSide.RIGHT,
            SmartHoldSideResolver.resolveNextSide(null, 610f, 540f, 1080, 60f)
        )
        assertEquals(
            PortalSide.LEFT,
            SmartHoldSideResolver.resolveNextSide(null, 280f, 290f, 1080, 60f)
        )
        assertEquals(
            PortalSide.RIGHT,
            SmartHoldSideResolver.resolveNextSide(null, 790f, 780f, 1080, 60f)
        )
    }

    @Test
    fun `stage 1 conflicting signals are resolved symmetrically by drag direction`() {
        // Anchor deep in left zone, dragged right past threshold into center-right: follow the drag.
        assertEquals(
            PortalSide.RIGHT,
            SmartHoldSideResolver.resolveNextSide(null, 300f, 100f, 1080, 60f)
        )
        // Mirror: anchor deep in right zone, dragged left but still inside right zone (>=70%).
        assertEquals(
            PortalSide.LEFT,
            SmartHoldSideResolver.resolveNextSide(null, 780f, 980f, 1080, 60f)
        )
    }

    @Test
    fun `stage 1 is mirror symmetric around screen center`() {
        val w = 1000
        val xs = listOf(0f, 100f, 250f, 300f, 400f, 500f)
        for (x in xs) {
            for (anchor in listOf(0f, 200f, 500f)) {
                val left = SmartHoldSideResolver.resolveNextSide(null, x, anchor, w, 60f)
                val right = SmartHoldSideResolver.resolveNextSide(null, w - x, w - anchor, w, 60f)
                val mirrored = when (left) {
                    PortalSide.LEFT -> PortalSide.RIGHT
                    PortalSide.RIGHT -> PortalSide.LEFT
                    else -> null
                }
                assertEquals("x=$x anchor=$anchor", mirrored, right)
            }
        }
    }

    @Test
    fun `stage 2 applies 15 percent center hysteresis before switching sides`() {
        // Currently RIGHT: crossing center slightly (45% = 486px) stays RIGHT
        assertEquals(
            PortalSide.RIGHT,
            SmartHoldSideResolver.resolveNextSide(PortalSide.RIGHT, 486f, 540f, 1080, 60f)
        )
        // Crossing past 35% (<= 378px) switches to LEFT
        assertEquals(
            PortalSide.LEFT,
            SmartHoldSideResolver.resolveNextSide(PortalSide.RIGHT, 370f, 540f, 1080, 60f)
        )
        // Currently LEFT: staying below 65% (600px) stays LEFT
        assertEquals(
            PortalSide.LEFT,
            SmartHoldSideResolver.resolveNextSide(PortalSide.LEFT, 600f, 540f, 1080, 60f)
        )
        // Crossing past 65% (>= 702px) switches to RIGHT
        assertEquals(
            PortalSide.RIGHT,
            SmartHoldSideResolver.resolveNextSide(PortalSide.LEFT, 710f, 540f, 1080, 60f)
        )
    }

    @Test
    fun `multi-capture requires outer 14 percent edge and ignores central drag nudges`() {
        // Big horizontal drag near center (300px delta) still stays hidden while outside outer 14% (151px / 929px)
        assertNull(
            SmartHoldSideResolver.resolveNextSide(
                currentSide = null,
                rawX = 240f,
                anchorX = 540f,
                screenW = 1080,
                dragThresholdPx = 60f,
                isMultiCapture = true
            )
        )
        assertNull(
            SmartHoldSideResolver.resolveNextSide(
                currentSide = null,
                rawX = 840f,
                anchorX = 540f,
                screenW = 1080,
                dragThresholdPx = 60f,
                isMultiCapture = true
            )
        )
        // Entering outer 14% edge reveals the corresponding sidebar
        assertEquals(
            PortalSide.LEFT,
            SmartHoldSideResolver.resolveNextSide(null, 140f, 540f, 1080, 60f, isMultiCapture = true)
        )
        assertEquals(
            PortalSide.RIGHT,
            SmartHoldSideResolver.resolveNextSide(null, 940f, 540f, 1080, 60f, isMultiCapture = true)
        )
    }

    @Test
    fun `multi-capture collapses sidebar when pulling back past 30 percent toward center`() {
        // Staying within 30% keeps sidebar open (hysteresis band: 14%..30%)
        assertEquals(
            PortalSide.LEFT,
            SmartHoldSideResolver.resolveNextSide(PortalSide.LEFT, 260f, 100f, 1080, 60f, isMultiCapture = true)
        )
        assertEquals(
            PortalSide.RIGHT,
            SmartHoldSideResolver.resolveNextSide(PortalSide.RIGHT, 820f, 980f, 1080, 60f, isMultiCapture = true)
        )
        // Pulling back past 30% (324px / 756px) collapses sidebar back to null
        assertNull(
            SmartHoldSideResolver.resolveNextSide(PortalSide.LEFT, 350f, 100f, 1080, 60f, isMultiCapture = true)
        )
        assertNull(
            SmartHoldSideResolver.resolveNextSide(PortalSide.RIGHT, 730f, 980f, 1080, 60f, isMultiCapture = true)
        )
    }
}
