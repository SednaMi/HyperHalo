package com.hyperhalo.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenRegionCropGeometryTest {

    @Test
    fun `scales screen selection coordinates into bitmap coordinates`() {
        val b = ScreenRegionCaptureController.computeCropBounds(
            selLeft = 100f,
            selTop = 200f,
            selRight = 500f,
            selBottom = 600f,
            viewWidth = 1000,
            viewHeight = 2000,
            bitmapWidth = 2000,
            bitmapHeight = 4000
        )
        assertNotNull(b)
        assertEquals(200, b!!.left)
        assertEquals(400, b.top)
        assertEquals(1000, b.right)
        assertEquals(1200, b.bottom)
    }

    @Test
    fun `normalizes inverted drag from bottom-right to top-left`() {
        val b = ScreenRegionCaptureController.computeCropBounds(
            selLeft = 600f,
            selTop = 800f,
            selRight = 200f,
            selBottom = 300f,
            viewWidth = 1000,
            viewHeight = 2000,
            bitmapWidth = 1000,
            bitmapHeight = 2000
        )
        assertNotNull(b)
        assertEquals(200, b!!.left)
        assertEquals(300, b.top)
        assertEquals(600, b.right)
        assertEquals(800, b.bottom)
    }

    @Test
    fun `clamps out-of-bounds selection to bitmap bounds`() {
        val b = ScreenRegionCaptureController.computeCropBounds(
            selLeft = -50f,
            selTop = -100f,
            selRight = 1200f,
            selBottom = 2500f,
            viewWidth = 1000,
            viewHeight = 2000,
            bitmapWidth = 1080,
            bitmapHeight = 2400
        )
        assertNotNull(b)
        assertEquals(0, b!!.left)
        assertEquals(0, b.top)
        assertEquals(1080, b.right)
        assertEquals(2400, b.bottom)
    }

    @Test
    fun `rejects tiny selection below minCropPx`() {
        val b = ScreenRegionCaptureController.computeCropBounds(
            selLeft = 100f,
            selTop = 100f,
            selRight = 110f,
            selBottom = 112f,
            viewWidth = 1000,
            viewHeight = 2000,
            bitmapWidth = 1000,
            bitmapHeight = 2000,
            minCropPx = 16
        )
        assertNull(b)
    }

    @Test
    fun `rejects invalid zero view or bitmap dimensions`() {
        assertNull(
            ScreenRegionCaptureController.computeCropBounds(
                0f, 0f, 200f, 200f, 0, 2000, 1000, 2000
            )
        )
        assertNull(
            ScreenRegionCaptureController.computeCropBounds(
                0f, 0f, 200f, 200f, 1000, 2000, 0, 2000
            )
        )
    }

    @Test
    fun `hitTestSelectionHandle classifies corners edges center and outside`() {
        val l = 100f
        val t = 200f
        val r = 500f
        val b = 600f
        val s = 26f
        val h = ScreenRegionCaptureController.SelectionHandle.values()
        assertEquals(ScreenRegionCaptureController.SelectionHandle.TOP_LEFT, ScreenRegionCaptureController.hitTestSelectionHandle(105f, 208f, l, t, r, b, s))
        assertEquals(ScreenRegionCaptureController.SelectionHandle.TOP_RIGHT, ScreenRegionCaptureController.hitTestSelectionHandle(495f, 205f, l, t, r, b, s))
        assertEquals(ScreenRegionCaptureController.SelectionHandle.BOTTOM_LEFT, ScreenRegionCaptureController.hitTestSelectionHandle(108f, 595f, l, t, r, b, s))
        assertEquals(ScreenRegionCaptureController.SelectionHandle.BOTTOM_RIGHT, ScreenRegionCaptureController.hitTestSelectionHandle(505f, 604f, l, t, r, b, s))
        assertEquals(ScreenRegionCaptureController.SelectionHandle.LEFT, ScreenRegionCaptureController.hitTestSelectionHandle(104f, 400f, l, t, r, b, s))
        assertEquals(ScreenRegionCaptureController.SelectionHandle.RIGHT, ScreenRegionCaptureController.hitTestSelectionHandle(496f, 400f, l, t, r, b, s))
        assertEquals(ScreenRegionCaptureController.SelectionHandle.TOP, ScreenRegionCaptureController.hitTestSelectionHandle(300f, 204f, l, t, r, b, s))
        assertEquals(ScreenRegionCaptureController.SelectionHandle.BOTTOM, ScreenRegionCaptureController.hitTestSelectionHandle(300f, 596f, l, t, r, b, s))
        assertEquals(ScreenRegionCaptureController.SelectionHandle.CENTER, ScreenRegionCaptureController.hitTestSelectionHandle(300f, 400f, l, t, r, b, s))
        assertEquals(ScreenRegionCaptureController.SelectionHandle.OUTSIDE, ScreenRegionCaptureController.hitTestSelectionHandle(40f, 40f, l, t, r, b, s))
        assertEquals(10, h.size)
    }

    @Test
    fun `buildSmoothRibbonPolygon produces finite smooth tapered vertices wider at head than tail`() {
        assertNull(ScreenRegionCaptureController.buildSmoothRibbonPolygon(listOf(0f to 0f), 2f, 8f, 6f))
        val pts = listOf(10f to 100f, 60f to 100f, 110f to 100f, 160f to 100f)
        val poly = ScreenRegionCaptureController.buildSmoothRibbonPolygon(pts, tailHalfW = 2f, headHalfW = 10f, stepPx = 6f)
        assertNotNull(poly)
        val (xs, ys) = poly!!
        assertEquals(xs.size, ys.size)
        org.junit.Assert.assertTrue(xs.size > 20)
        for (i in xs.indices) {
            org.junit.Assert.assertTrue("non-finite x at $i", xs[i].isFinite())
            org.junit.Assert.assertTrue("non-finite y at $i", ys[i].isFinite())
        }
        val tailHalfSpan = kotlin.math.abs(ys[0] - ys[ys.lastIndex]) * 0.5f
        val headYRange = ys.filterIndexed { i, _ -> xs[i] in 150f..170f }
        val headHalfSpan = ((headYRange.maxOrNull() ?: 0f) - (headYRange.minOrNull() ?: 0f)) * 0.5f
        org.junit.Assert.assertTrue("Expected headHalfSpan ($headHalfSpan) > tailHalfSpan ($tailHalfSpan)", headHalfSpan > tailHalfSpan)
    }

    @Test
    fun `computeCanvasRect preserves bitmap aspect ratio and centers lifted giant card`() {
        val rect = ScreenRegionCaptureController.computeCanvasRect(
            viewW = 1080,
            viewH = 2400,
            topInset = 108,
            bottomInset = 72,
            bitmapW = 1080,
            bitmapH = 2400,
            density = 3f
        )
        org.junit.Assert.assertTrue(rect.left > 0f)
        org.junit.Assert.assertTrue(rect.right < 1080f)
        org.junit.Assert.assertTrue(rect.top >= 108f)
        org.junit.Assert.assertTrue(rect.bottom <= 2400f - 72f)
        // Symmetrically centered horizontally and balanced vertically inside safe insets
        assertEquals(rect.left, 1080f - rect.right, 0.5f)
        val expectedAspect = 1080f / 2400f
        val actualAspect = rect.width / rect.height
        assertEquals(expectedAspect, actualAspect, 0.002f)
    }

    @Test
    fun `canvas and full-screen coordinate mappings round-trip cleanly`() {
        val canvas = ScreenRegionCaptureController.computeCanvasRect(
            viewW = 1080,
            viewH = 2400,
            topInset = 96,
            bottomInset = 64,
            bitmapW = 1080,
            bitmapH = 2400,
            density = 3f
        )
        val canvasPtX = canvas.left + canvas.width * 0.35f
        val canvasPtY = canvas.top + canvas.height * 0.62f
        val (fsX, fsY) = ScreenRegionCaptureController.mapCanvasToFullScreenPoint(
            canvasPtX, canvasPtY, canvas, 1080, 2400
        )
        assertEquals(1080f * 0.35f, fsX, 0.5f)
        assertEquals(2400f * 0.62f, fsY, 0.5f)

        val mapped = ScreenRegionCaptureController.mapFullScreenToCanvasRect(
            fsLeft = 108f,
            fsTop = 480f,
            fsRight = 864f,
            fsBottom = 1680f,
            canvasRect = canvas,
            viewW = 1080,
            viewH = 2400
        )
        val crop = ScreenRegionCaptureController.computeCropBoundsFromCanvas(
            selLeft = mapped.left,
            selTop = mapped.top,
            selRight = mapped.right,
            selBottom = mapped.bottom,
            canvasRect = canvas,
            bitmapWidth = 1080,
            bitmapHeight = 2400
        )
        assertNotNull(crop)
        assertEquals(108, crop!!.left)
        assertEquals(480, crop.top)
        assertEquals(864, crop.right)
        assertEquals(1680, crop.bottom)
    }

    @Test
    fun `translateSelectionClamped moves box preserving exact size and clamps at all four edges`() {
        val moved = ScreenRegionCaptureController.translateSelectionClamped(
            selLeft = 200f,
            selTop = 300f,
            selRight = 500f,
            selBottom = 700f,
            dx = 40f,
            dy = -50f,
            boundsLeft = 80f,
            boundsTop = 120f,
            boundsRight = 1000f,
            boundsBottom = 2000f
        )
        assertEquals(240f, moved.left, 0.01f)
        assertEquals(250f, moved.top, 0.01f)
        assertEquals(540f, moved.right, 0.01f)
        assertEquals(650f, moved.bottom, 0.01f)

        // Pushing past top-left clamps without shrinking width/height
        val clampedTL = ScreenRegionCaptureController.translateSelectionClamped(
            selLeft = 200f,
            selTop = 300f,
            selRight = 500f,
            selBottom = 700f,
            dx = -500f,
            dy = -500f,
            boundsLeft = 80f,
            boundsTop = 120f,
            boundsRight = 1000f,
            boundsBottom = 2000f
        )
        assertEquals(80f, clampedTL.left, 0.01f)
        assertEquals(120f, clampedTL.top, 0.01f)
        assertEquals(300f, clampedTL.width, 0.01f)
        assertEquals(400f, clampedTL.height, 0.01f)

        // Pushing past bottom-right clamps without shrinking width/height
        val clampedBR = ScreenRegionCaptureController.translateSelectionClamped(
            selLeft = 200f,
            selTop = 300f,
            selRight = 500f,
            selBottom = 700f,
            dx = 900f,
            dy = 1800f,
            boundsLeft = 80f,
            boundsTop = 120f,
            boundsRight = 1000f,
            boundsBottom = 2000f
        )
        assertEquals(700f, clampedBR.left, 0.01f)
        assertEquals(1600f, clampedBR.top, 0.01f)
        assertEquals(1000f, clampedBR.right, 0.01f)
        assertEquals(2000f, clampedBR.bottom, 0.01f)
        assertEquals(300f, clampedBR.width, 0.01f)
        assertEquals(400f, clampedBR.height, 0.01f)
    }

    @Test
    fun `selection scrim alpha stays in airy translucent range`() {
        org.junit.Assert.assertTrue(
            "Expected SELECTION_SCRIM_MAX_ALPHA in 0x38..0x60, got ${ScreenRegionCaptureController.SELECTION_SCRIM_MAX_ALPHA}",
            ScreenRegionCaptureController.SELECTION_SCRIM_MAX_ALPHA in 0x38..0x60
        )
    }

    @Test
    fun `computeSelectionClampMask detects card edges and minimum dimension bounds`() {
        // Interior selection well away from edges and above min size -> 0
        assertEquals(
            0,
            ScreenRegionCaptureController.computeSelectionClampMask(
                selLeft = 200f, selTop = 300f, selRight = 500f, selBottom = 600f,
                boundsLeft = 80f, boundsTop = 120f, boundsRight = 1000f, boundsBottom = 2000f,
                minSizePx = 132f
            )
        )
        // Touching left + top edges
        assertEquals(
            ScreenRegionCaptureController.CLAMP_LEFT or ScreenRegionCaptureController.CLAMP_TOP,
            ScreenRegionCaptureController.computeSelectionClampMask(
                selLeft = 80f, selTop = 120.5f, selRight = 500f, selBottom = 600f,
                boundsLeft = 80f, boundsTop = 120f, boundsRight = 1000f, boundsBottom = 2000f,
                minSizePx = 132f
            )
        )
        // Hitting right + bottom edges and minimum width
        assertEquals(
            ScreenRegionCaptureController.CLAMP_RIGHT or
                ScreenRegionCaptureController.CLAMP_BOTTOM or
                ScreenRegionCaptureController.CLAMP_MIN_WIDTH,
            ScreenRegionCaptureController.computeSelectionClampMask(
                selLeft = 868f, selTop = 1500f, selRight = 1000f, selBottom = 2000f,
                boundsLeft = 80f, boundsTop = 120f, boundsRight = 1000f, boundsBottom = 2000f,
                minSizePx = 132f
            )
        )
    }

    @Test
    fun `computeRecordGifPillRect places pill below selection, flips above near bottom, and clamps horizontally`() {
        val density = 3f
        val below = ScreenRegionCaptureController.computeRecordGifPillRect(
            selLeft = 300f, selTop = 400f, selRight = 700f, selBottom = 800f,
            boundsTop = 100f, boundsBottom = 2200f, boundsLeft = 40f, boundsRight = 1040f,
            density = density
        )
        org.junit.Assert.assertTrue("Expected pill below selection", below.top >= 800f + 12f * density - 0.5f)
        assertEquals(500f, (below.left + below.right) * 0.5f, 0.5f)

        val above = ScreenRegionCaptureController.computeRecordGifPillRect(
            selLeft = 300f, selTop = 1500f, selRight = 700f, selBottom = 2160f,
            boundsTop = 100f, boundsBottom = 2200f, boundsLeft = 40f, boundsRight = 1040f,
            density = density
        )
        org.junit.Assert.assertTrue("Expected pill flipped above selection", above.bottom <= 1500f - 12f * density + 0.5f)
        org.junit.Assert.assertTrue("Expected pill within top bound", above.top >= 100f + 8f * density - 0.5f)

        val clampedLeft = ScreenRegionCaptureController.computeRecordGifPillRect(
            selLeft = 40f, selTop = 400f, selRight = 120f, selBottom = 700f,
            boundsTop = 100f, boundsBottom = 2200f, boundsLeft = 40f, boundsRight = 1040f,
            density = density
        )
        org.junit.Assert.assertTrue("Expected pill clamped inside left bound", clampedLeft.left >= 40f + 8f * density - 0.5f)

        val clampedRight = ScreenRegionCaptureController.computeRecordGifPillRect(
            selLeft = 960f, selTop = 400f, selRight = 1040f, selBottom = 700f,
            boundsTop = 100f, boundsBottom = 2200f, boundsLeft = 40f, boundsRight = 1040f,
            density = density
        )
        org.junit.Assert.assertTrue("Expected pill clamped inside right bound", clampedRight.right <= 1040f - 8f * density + 0.5f)
    }
}
