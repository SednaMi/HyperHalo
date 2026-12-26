package com.hyperhalo.overlay

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class ScreenRegionSnapperTest {

    private fun solidGrid(w: Int, h: Int, color: Int): IntArray = IntArray(w * h) { color }

    private fun fillRect(pixels: IntArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
        for (y in y0.coerceAtLeast(0)..y1.coerceAtMost(h - 1)) {
            val row = y * w
            for (x in x0.coerceAtLeast(0)..x1.coerceAtMost(w - 1)) {
                pixels[row + x] = color
            }
        }
    }

    private fun strokeRectBorder(pixels: IntArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, thickness: Int, color: Int) {
        fillRect(pixels, w, h, x0, y0, x1, y0 + thickness - 1, color)
        fillRect(pixels, w, h, x0, y1 - thickness + 1, x1, y1, color)
        fillRect(pixels, w, h, x0, y0, x0 + thickness - 1, y1, color)
        fillRect(pixels, w, h, x1 - thickness + 1, y0, x1, y1, color)
    }

    @Test
    fun `tiny tap returns null`() {
        val w = 280
        val h = 600
        val pixels = solidGrid(w, h, 0xFFFFFFFF.toInt())
        val tap = listOf(100f to 200f, 104f to 203f)
        assertNull(ScreenRegionSnapper.snapRegionFromPixels(pixels, w, h, tap, w, h, 1f))
    }

    @Test
    fun `diagonal slash across dark icon snaps tightly around the icon`() {
        val w = 280
        val h = 600
        val pixels = solidGrid(w, h, 0xFFFFFFFF.toInt())
        // Icon [110..165, 250..305]
        fillRect(pixels, w, h, 110, 250, 165, 305, 0xFF1F2937.toInt())

        val slash = listOf(115f to 255f, 138f to 278f, 160f to 300f)
        val res = ScreenRegionSnapper.snapRegionFromPixels(pixels, w, h, slash, w, h, 1f)
        assertNotNull(res)
        val r = res!!
        assertTrue("Expected left <= 112, got ${r.left}", r.left <= 112f)
        assertTrue("Expected right >= 163, got ${r.right}", r.right >= 163f)
        assertTrue("Expected top <= 252, got ${r.top}", r.top <= 252f)
        assertTrue("Expected bottom >= 303, got ${r.bottom}", r.bottom >= 303f)
        assertTrue("Expected width < 140, got ${r.right - r.left}", (r.right - r.left) < 140f)
        assertTrue("Expected height < 140, got ${r.bottom - r.top}", (r.bottom - r.top) < 140f)
    }

    @Test
    fun `short flick across bordered card snaps cleanly onto card borders`() {
        val w = 280
        val h = 600
        val pixels = solidGrid(w, h, 0xFFFFFFFF.toInt())
        // Card [40..240, 120..300] with subtle fill and distinct border
        fillRect(pixels, w, h, 40, 120, 240, 300, 0xFFF3F4F6.toInt())
        strokeRectBorder(pixels, w, h, 40, 120, 240, 300, 3, 0xFF6B7280.toInt())

        val flick = listOf(120f to 200f, 145f to 215f, 165f to 222f)
        val res = ScreenRegionSnapper.snapRegionFromPixels(pixels, w, h, flick, w, h, 1f)
        assertNotNull(res)
        val r = res!!
        assertTrue("Expected left near 40, got ${r.left}", r.left in 30f..50f)
        assertTrue("Expected right near 240, got ${r.right}", r.right in 230f..250f)
        assertTrue("Expected top near 120, got ${r.top}", r.top in 110f..130f)
        assertTrue("Expected bottom near 300, got ${r.bottom}", r.bottom in 290f..310f)
    }

    @Test
    fun `horizontal slash across text row snaps tightly around the text row`() {
        val w = 280
        val h = 600
        val pixels = solidGrid(w, h, 0xFFFFFFFF.toInt())
        // Text-like row of dark blocks spanning [60..216, 260..280] with 3px gaps
        var x = 60
        while (x < 210) {
            fillRect(pixels, w, h, x, 260, x + 10, 280, 0xFF111827.toInt())
            x += 13
        }

        val slash = listOf(75f to 270f, 130f to 270f, 185f to 270f)
        val res = ScreenRegionSnapper.snapRegionFromPixels(pixels, w, h, slash, w, h, 1f)
        assertNotNull(res)
        val r = res!!
        assertTrue("Expected left <= 62, got ${r.left}", r.left <= 62f)
        assertTrue("Expected right >= 210, got ${r.right}", r.right >= 210f)
        assertTrue("Expected top <= 262, got ${r.top}", r.top <= 262f)
        assertTrue("Expected bottom >= 278, got ${r.bottom}", r.bottom >= 278f)
        assertTrue("Expected tight height < 100, got ${r.bottom - r.top}", (r.bottom - r.top) < 100f)
    }

    @Test
    fun `large closed circle preserves circled bounding region`() {
        val w = 280
        val h = 600
        val pixels = solidGrid(w, h, 0xFFF9FAFB.toInt())
        val cx = 140f
        val cy = 300f
        val radius = 70f
        val circle = (0..24).map { i ->
            val ang = (2.0 * PI * i) / 24.0
            (cx + radius * cos(ang).toFloat()) to (cy + radius * sin(ang).toFloat())
        }

        val res = ScreenRegionSnapper.snapRegionFromPixels(pixels, w, h, circle, w, h, 1f)
        assertNotNull(res)
        val r = res!!
        assertTrue("Expected left near 70, got ${r.left}", r.left in 55f..85f)
        assertTrue("Expected right near 210, got ${r.right}", r.right in 195f..225f)
        assertTrue("Expected top near 230, got ${r.top}", r.top in 215f..245f)
        assertTrue("Expected bottom near 370, got ${r.bottom}", r.bottom in 355f..385f)
    }

    @Test
    fun `short slash on uniform solid screen returns bounded fallback rect`() {
        val w = 280
        val h = 600
        val pixels = solidGrid(w, h, 0xFF334155.toInt())
        val slash = listOf(110f to 280f, 140f to 290f)

        val res = ScreenRegionSnapper.snapRegionFromPixels(pixels, w, h, slash, w, h, 1f)
        assertNotNull(res)
        val r = res!!
        val rw = r.right - r.left
        val rh = r.bottom - r.top
        assertTrue("Expected width in 44..140, got $rw", rw in 44f..140f)
        assertTrue("Expected height in 44..140, got $rh", rh in 44f..140f)
        assertTrue("Expected rect inside bounds", r.left >= 0f && r.top >= 0f && r.right <= w && r.bottom <= h)
    }
}
