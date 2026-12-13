package com.hyperhalo.overlay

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

    @Test
    fun `pinned zone stops scrolling over fixed buttons while preserving wide downward hotzone`() {
        val density = 3f
        val scrollTop = 300f
        val scrollBottom = 1200f
        val dockBottom = 1560f

        // Middle of app list: no scroll
        assertEquals(
            0f,
            PortalOverlayController.computeAutoScrollStepDp(
                rawY = 800f,
                scrollTop = scrollTop,
                scrollBottom = scrollBottom,
                dockBottom = dockBottom,
                hasPinnedZone = true,
                canScrollUp = true,
                canScrollDown = true,
                density = density
            ),
            0.0001f
        )

        // Upper hotzone: negative (upward) scroll
        val upStep = PortalOverlayController.computeAutoScrollStepDp(
            rawY = scrollTop + 20f * density,
            scrollTop = scrollTop,
            scrollBottom = scrollBottom,
            dockBottom = dockBottom,
            hasPinnedZone = true,
            canScrollUp = true,
            canScrollDown = true,
            density = density
        )
        assertTrue("Expected negative upward step, got $upStep", upStep < 0f)

        // Inside 48dp lower edge of app list: positive downward scroll
        val edgeStep = PortalOverlayController.computeAutoScrollStepDp(
            rawY = scrollBottom - 20f * density,
            scrollTop = scrollTop,
            scrollBottom = scrollBottom,
            dockBottom = dockBottom,
            hasPinnedZone = true,
            canScrollUp = true,
            canScrollDown = true,
            density = density
        )
        assertTrue("Expected positive edge step, got $edgeStep", edgeStep > 0f)

        // Anywhere over the fixed bottom utility zone: strictly 0f
        listOf(scrollBottom, 1380f, dockBottom, dockBottom + 4f * density).forEach { y ->
            assertEquals(
                "Expected 0f inside fixed zone at y=$y",
                0f,
                PortalOverlayController.computeAutoScrollStepDp(
                    rawY = y,
                    scrollTop = scrollTop,
                    scrollBottom = scrollBottom,
                    dockBottom = dockBottom,
                    hasPinnedZone = true,
                    canScrollUp = true,
                    canScrollDown = true,
                    density = density
                ),
                0.0001f
            )
        }

        // Below the capsule: resumes progressive downward scroll faster than the inner edge
        val belowCapsuleStep = PortalOverlayController.computeAutoScrollStepDp(
            rawY = dockBottom + 60f * density,
            scrollTop = scrollTop,
            scrollBottom = scrollBottom,
            dockBottom = dockBottom,
            hasPinnedZone = true,
            canScrollUp = true,
            canScrollDown = true,
            density = density
        )
        assertTrue(
            "Expected below-capsule step ($belowCapsuleStep) > inner edge step ($edgeStep)",
            belowCapsuleStep > edgeStep
        )
    }

    @Test
    fun `without pinned zone downward scroll continues smoothly past scrollBottom`() {
        val density = 3f
        val scrollTop = 300f
        val scrollBottom = 1200f
        val dockBottom = 1220f

        val insideEdge = PortalOverlayController.computeAutoScrollStepDp(
            rawY = scrollBottom - 20f * density,
            scrollTop = scrollTop,
            scrollBottom = scrollBottom,
            dockBottom = dockBottom,
            hasPinnedZone = false,
            canScrollUp = true,
            canScrollDown = true,
            density = density
        )
        val pastBottom = PortalOverlayController.computeAutoScrollStepDp(
            rawY = scrollBottom + 40f * density,
            scrollTop = scrollTop,
            scrollBottom = scrollBottom,
            dockBottom = dockBottom,
            hasPinnedZone = false,
            canScrollUp = true,
            canScrollDown = true,
            density = density
        )
        assertTrue("Expected insideEdge ($insideEdge) > 0", insideEdge > 0f)
        assertTrue("Expected pastBottom ($pastBottom) > insideEdge ($insideEdge)", pastBottom > insideEdge)
    }
}
