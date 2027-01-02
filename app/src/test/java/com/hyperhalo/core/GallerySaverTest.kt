package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    @Test
    fun `detectFileFormat identifies MotionPhoto JPEG as Live Photo`() {
        val plainJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x04, 0x00, 0x00,
            0xFF.toByte(), 0xD9.toByte()
        )
        val mp4Bytes = ByteArray(10_000).apply {
            this[4] = 'f'.code.toByte()
            this[5] = 't'.code.toByte()
            this[6] = 'y'.code.toByte()
            this[7] = 'p'.code.toByte()
            this[8] = 'i'.code.toByte()
            this[9] = 's'.code.toByte()
            this[10] = 'o'.code.toByte()
            this[11] = 'm'.code.toByte()
        }
        val muxed = MotionPhotoMuxer.mux(plainJpeg, mp4Bytes, presentationTimestampUs = 500_000L)
        assertNotNull(muxed)

        val liveFile = File.createTempFile("mvimg_test_", ".jpg")
        val plainFile = File.createTempFile("plain_test_", ".jpg")
        try {
            liveFile.writeBytes(muxed!!)
            plainFile.writeBytes(plainJpeg)

            val liveFormat = GallerySaver.detectFileFormat(liveFile)
            assertEquals("jpg", liveFormat.ext)
            assertEquals("image/jpeg", liveFormat.mimeType)
            assertTrue(liveFormat.isLivePhoto)

            val plainFormat = GallerySaver.detectFileFormat(plainFile)
            assertEquals("jpg", plainFormat.ext)
            assertEquals("image/jpeg", plainFormat.mimeType)
            assertFalse(plainFormat.isLivePhoto)
        } finally {
            liveFile.delete()
            plainFile.delete()
        }
    }

    @Test
    fun `detects HEIC AVIF BMP and APNG formats and ignores VVC`() {
        fun ftypHeader(brand: String): ByteArray {
            val out = ByteArray(24)
            out[3] = 24
            "ftyp$brand\u0000\u0000\u0000\u0000$brand".toByteArray(Charsets.US_ASCII).copyInto(out, 4)
            return out
        }

        val heic = GallerySaver.detectImageFormat(ftypHeader("heic"))
        assertEquals("heic", heic.ext)
        assertEquals("image/heic", heic.mimeType)
        assertFalse(heic.isAnimated)

        val avif = GallerySaver.detectImageFormat(ftypHeader("avif"))
        assertEquals("avif", avif.ext)
        assertEquals("image/avif", avif.mimeType)
        assertFalse(avif.isAnimated)

        val avis = GallerySaver.detectImageFormat(ftypHeader("avis"))
        assertEquals("avif", avis.ext)
        assertEquals("image/avif", avis.mimeType)
        assertTrue(avis.isAnimated)

        val msf1 = GallerySaver.detectImageFormat(ftypHeader("msf1"))
        assertEquals("heic", msf1.ext)
        assertEquals("image/heif", msf1.mimeType)
        assertTrue(msf1.isAnimated)

        val vvcFallback = GallerySaver.detectImageFormat(ftypHeader("vvic"), fallbackExt = "jpg")
        assertEquals("jpg", vvcFallback.ext)
        assertFalse(vvcFallback.isAnimated)

        val bmp = GallerySaver.detectImageFormat(byteArrayOf('B'.code.toByte(), 'M'.code.toByte(), 0, 0))
        assertEquals("bmp", bmp.ext)
        assertEquals("image/bmp", bmp.mimeType)
        assertFalse(bmp.isAnimated)

        // APNG with >512B leading iCCP chunk still detected by detectFileFormat
        val apngOut = java.io.ByteArrayOutputStream()
        apngOut.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        ApngFrameExtractor.writeChunk(apngOut, "IHDR", ByteArray(13), 0, 13)
        ApngFrameExtractor.writeChunk(apngOut, "iCCP", ByteArray(1024) { 1 }, 0, 1024)
        ApngFrameExtractor.writeChunk(apngOut, "acTL", byteArrayOf(0, 0, 0, 2, 0, 0, 0, 0), 0, 8)
        ApngFrameExtractor.writeChunk(apngOut, "IDAT", byteArrayOf(1, 2), 0, 2)
        ApngFrameExtractor.writeChunk(apngOut, "IEND", ByteArray(0), 0, 0)
        val apngFile = File.createTempFile("apng_test_", ".png")
        try {
            apngFile.writeBytes(apngOut.toByteArray())
            val fmt = GallerySaver.detectFileFormat(apngFile)
            assertEquals("png", fmt.ext)
            assertEquals("image/png", fmt.mimeType)
            assertTrue(fmt.isAnimated)
        } finally {
            apngFile.delete()
        }
    }

    @Test
    fun `formatBatchSaveToast summarizes single batch and partial failures cleanly`() {
        assertEquals("实况图已保存到相册", GallerySaver.formatBatchSaveToast(1, 1, 1, 0, 0))
        assertEquals("动图已保存到相册", GallerySaver.formatBatchSaveToast(1, 1, 0, 1, 0))
        assertEquals("图片已保存到相册", GallerySaver.formatBatchSaveToast(1, 1, 0, 0, 0))
        assertEquals("已保存 3 张图片到相册", GallerySaver.formatBatchSaveToast(3, 3, 0, 0, 0))
        assertEquals("已保存 2 张实况图到相册", GallerySaver.formatBatchSaveToast(2, 2, 2, 0, 0))
        assertEquals("已保存 2 张动图到相册", GallerySaver.formatBatchSaveToast(2, 2, 0, 2, 0))
        assertEquals(
            "已保存 4 张图片到相册（含 1 张实况图、1 张动图）",
            GallerySaver.formatBatchSaveToast(4, 4, 1, 1, 0)
        )
        assertEquals("已保存 2 张到相册，1 张失败", GallerySaver.formatBatchSaveToast(3, 2, 0, 0, 1))
        assertEquals("保存相册失败：IO", GallerySaver.formatBatchSaveToast(2, 0, 0, 0, 2, "IO"))
    }
}
