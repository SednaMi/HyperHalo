package com.hyperportal.overlay

import com.hyperportal.core.PortalSide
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
}
