package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePhotoExtractorTest {

    @Test
    fun `md5Hex matches standard lowercase MD5 digest`() {
        assertEquals("900150983cd24fb0d6963f7d28e17f72", LivePhotoExtractor.md5Hex("abc"))
        assertEquals(32, LivePhotoExtractor.md5Hex("https://example.com/live.mp4").length)
    }

    @Test
    fun `isLivePhotoDurationValid enforces 300ms to 12000ms window`() {
        assertFalse(LivePhotoExtractor.isLivePhotoDurationValid(0L))
        assertFalse(LivePhotoExtractor.isLivePhotoDurationValid(299L))
        assertTrue(LivePhotoExtractor.isLivePhotoDurationValid(300L))
        assertTrue(LivePhotoExtractor.isLivePhotoDurationValid(2500L))
        assertTrue(LivePhotoExtractor.isLivePhotoDurationValid(12_000L))
        assertFalse(LivePhotoExtractor.isLivePhotoDurationValid(12_001L))
    }

    @Test
    fun `isAspectRatioCompatible handles rotation and tolerance`() {
        // Matching portrait
        assertTrue(LivePhotoExtractor.isAspectRatioCompatible(1080, 1440, 1080, 1440))
        // 90-degree rotated video matching portrait view
        assertTrue(LivePhotoExtractor.isAspectRatioCompatible(1080, 1920, 1920, 1080, rotationDeg = 90))
        // 270-degree rotated video matching portrait view
        assertTrue(LivePhotoExtractor.isAspectRatioCompatible(1080, 1920, 1920, 1080, rotationDeg = 270))
        // Incompatible landscape vs portrait without rotation
        assertFalse(LivePhotoExtractor.isAspectRatioCompatible(1080, 1920, 1920, 1080, rotationDeg = 0))
    }

    @Test
    fun `extractVideoTokensFromUrl includes filename stem and queryless md5`() {
        val url = "https://cdn.example.com/media/live_clip_12345.mp4?token=xyz"
        val tokens = LivePhotoExtractor.extractVideoTokensFromUrl(url)
        assertTrue(tokens.contains("live_clip_12345"))
        assertTrue(tokens.contains(LivePhotoExtractor.md5Hex(url)))
        assertTrue(tokens.contains(LivePhotoExtractor.md5Hex("https://cdn.example.com/media/live_clip_12345.mp4")))
    }

    @Test
    fun `containsLivePhotoKeyword recognizes English and Chinese hints`() {
        assertTrue(LivePhotoExtractor.containsLivePhotoKeyword("LivePhotoBadge"))
        assertTrue(LivePhotoExtractor.containsLivePhotoKeyword("ic_live_photo_tag"))
        assertTrue(LivePhotoExtractor.containsLivePhotoKeyword("MotionPhotoView"))
        assertTrue(LivePhotoExtractor.containsLivePhotoKeyword("实况"))
        assertFalse(LivePhotoExtractor.containsLivePhotoKeyword("ImageView"))
    }

    @Test
    fun `isVideoCacheFileName recognizes mp4 mdl exo and stream files`() {
        assertTrue(LivePhotoExtractor.isVideoCacheFileName("abc123.mp4"))
        assertTrue(LivePhotoExtractor.isVideoCacheFileName("v0300g123.mdl"))
        assertTrue(LivePhotoExtractor.isVideoCacheFileName("0.0.170000000.v3.exo"))
        assertTrue(LivePhotoExtractor.isVideoCacheFileName("chunk.exo"))
        assertTrue(LivePhotoExtractor.isVideoCacheFileName("stream_987654"))
        assertFalse(LivePhotoExtractor.isVideoCacheFileName("cover.jpg"))
        assertFalse(LivePhotoExtractor.isVideoCacheFileName("thumb.png"))
    }

    @Test
    fun `isJpegSoiBytes validates JPEG magic header`() {
        assertTrue(LivePhotoExtractor.isJpegSoiBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertFalse(LivePhotoExtractor.isJpegSoiBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        assertFalse(LivePhotoExtractor.isJpegSoiBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
    }

    @Test
    fun `isLikelyLivePhotoVideoUrl accepts known CDN and live video urls`() {
        assertTrue(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://sns-video-bd.xhscdn.com/stream/110/abc.mp4"))
        assertTrue(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://v3-dy-o.zjcdn.com/douyinvod/v0300fg10000"))
        assertTrue(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://image.coolapk.com/live/12345.mp4"))
        assertFalse(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("file:///data/local/tmp/a.mp4"))
        assertFalse(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://example.com/avatar.png"))
    }
}
