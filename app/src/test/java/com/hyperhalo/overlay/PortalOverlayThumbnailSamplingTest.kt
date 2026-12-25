package com.hyperhalo.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalOverlayThumbnailSamplingTest {

    @Test
    fun `normal screenshot fits within requested width and GPU texture bounds`() {
        val sample = PortalOverlayController.computeThumbnailSampleSize(
            outWidth = 1080,
            outHeight = 2400,
            reqWidth = 420
        )
        assertEquals(2, sample)
        assertTrue(1080 / sample <= 420 * 2)
        assertTrue(2400 / sample <= 3584)
    }

    @Test
    fun `hyperos long screenshot is downsampled by height and pixel budget`() {
        val sample = PortalOverlayController.computeThumbnailSampleSize(
            outWidth = 1080,
            outHeight = 25_000,
            reqWidth = 420
        )
        assertTrue("Expected sample >= 8 for 1080x25000 long screenshot, got $sample", sample >= 8)
        assertTrue(25_000 / sample <= 3584)
        assertTrue((1080L / sample) * (25_000L / sample) <= 2_000_000L)
    }

    @Test
    fun `extreme 60000px long screenshot stays below 4096 GPU texture limit`() {
        val sample = PortalOverlayController.computeThumbnailSampleSize(
            outWidth = 1200,
            outHeight = 60_000,
            reqWidth = 420
        )
        assertTrue("Expected sampled height <= 4096, got ${60_000 / sample}", 60_000 / sample <= 4096)
        assertTrue((1200L / sample) * (60_000L / sample) <= 2_000_000L)
    }

    @Test
    fun `invalid or non-positive dimensions safely return sample 1`() {
        assertEquals(1, PortalOverlayController.computeThumbnailSampleSize(0, 2400, 420))
        assertEquals(1, PortalOverlayController.computeThumbnailSampleSize(1080, 0, 420))
        assertEquals(1, PortalOverlayController.computeThumbnailSampleSize(-100, -200, 420))
    }
}
