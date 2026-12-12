package com.hyperportal.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GallerySaverTest {

    @Test
    fun `detects GIF89a and GIF87a headers`() {
        val gif89 = "GIF89a\u0001\u0000\u0001\u0000".toByteArray(Charsets.US_ASCII)
        val res89 = GallerySaver.detectImageFormat(gif89)
        assertEquals("gif", res89.ext)
        assertEquals("image/gif", res89.mimeType)
        assertTrue(res89.isAnimated)

        val gif87 = "GIF87a\u0001\u0000\u0001\u0000".toByteArray(Charsets.US_ASCII)
        val res87 = GallerySaver.detectImageFormat(gif87)
        assertEquals("gif", res87.ext)
        assertEquals("image/gif", res87.mimeType)
        assertTrue(res87.isAnimated)
    }

    @Test
    fun `detects PNG and JPEG headers`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val resPng = GallerySaver.detectImageFormat(png)
        assertEquals("png", resPng.ext)
        assertEquals("image/png", resPng.mimeType)
        assertFalse(resPng.isAnimated)

        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val resJpg = GallerySaver.detectImageFormat(jpg)
        assertEquals("jpg", resJpg.ext)
        assertEquals("image/jpeg", resJpg.mimeType)
        assertFalse(resJpg.isAnimated)
    }

    @Test
    fun `distinguishes animated webp from static webp`() {
        val staticWebp = "RIFF\u0020\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.US_ASCII)
        val resStatic = GallerySaver.detectImageFormat(staticWebp)
        assertEquals("webp", resStatic.ext)
        assertEquals("image/webp", resStatic.mimeType)
        assertFalse(resStatic.isAnimated)

        val animWebp = "RIFF\u0020\u0000\u0000\u0000WEBPVP8X\u0000\u0000\u0000\u0000ANIM".toByteArray(Charsets.US_ASCII)
        val resAnim = GallerySaver.detectImageFormat(animWebp)
        assertEquals("webp", resAnim.ext)
        assertEquals("image/webp", resAnim.mimeType)
        assertTrue(resAnim.isAnimated)

        // VP8X with animation flag bit (0x02) + large ICCP chunk before ANIM (like Xiaohongshu)
        val vp8xAnimated = ByteArray(40).apply {
            "RIFF\u0000\u0000\u0000\u0000WEBPVP8X".toByteArray(Charsets.US_ASCII).copyInto(this)
            this[20] = 0x02
            "ICCP".toByteArray(Charsets.US_ASCII).copyInto(this, destinationOffset = 30)
        }
        val resVp8x = GallerySaver.detectImageFormat(vp8xAnimated)
        assertEquals("webp", resVp8x.ext)
        assertTrue(resVp8x.isAnimated)
    }
}
