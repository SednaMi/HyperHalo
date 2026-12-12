package com.hyperportal.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalOverlayScrollSpeedTest {

    @Test
    fun `returns zero when depth is zero or negative`() {
        assertEquals(0f, PortalOverlayController.computeProgressiveScrollStepDp(0f), 0.0001f)
        assertEquals(0f, PortalOverlayController.computeProgressiveScrollStepDp(-12f), 0.0001f)
    }

    @Test
    fun `scroll speed increases monotonically across edge and outside zones`() {
        val depths = listOf(4f, 24f, 48f, 80f, 120f, 180f)
        val steps = depths.map { PortalOverlayController.computeProgressiveScrollStepDp(it) }
        for (i in 1 until steps.size) {
            assertTrue(
                "Expected step(${depths[i]})=${steps[i]} > step(${depths[i - 1]})=${steps[i - 1]}",
                steps[i] > steps[i - 1]
            )
        }
    }

    @Test
    fun `outside sidebar speed is more than double edge boundary speed`() {
        val nearStart = PortalOverlayController.computeProgressiveScrollStepDp(8f)
        val atEdge = PortalOverlayController.computeProgressiveScrollStepDp(48f)
        val outsideSidebar = PortalOverlayController.computeProgressiveScrollStepDp(120f)

        assertTrue("Expected atEdge ($atEdge) > nearStart ($nearStart)", atEdge > nearStart)
        assertTrue(
            "Expected outsideSidebar ($outsideSidebar) > 2 * atEdge ($atEdge)",
            outsideSidebar > atEdge * 2f
        )
    }

    @Test
    fun `caps maximum scroll step at 38dp`() {
        assertEquals(38f, PortalOverlayController.computeProgressiveScrollStepDp(500f), 0.0001f)
    }
}
