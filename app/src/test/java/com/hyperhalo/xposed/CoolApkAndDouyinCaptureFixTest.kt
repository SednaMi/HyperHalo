package com.hyperhalo.xposed

import com.hyperhalo.core.PortalContentFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoolApkAndDouyinCaptureFixTest {

    @Test
    fun upgradeThumbnailUrlToOriginal_stripsCoolapkThumbSuffixesAndQuery() {
        assertEquals(
            "https://image.coolapk.com/feed/2026/1230/abc.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://image.coolapk.com/feed/2026/1230/abc.jpg.s.jpg"
            )
        )
        assertEquals(
            "https://image.coolapk.com/feed/2026/1230/abc.png",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://image.coolapk.com/feed/2026/1230/abc.png.m.jpg"
            )
        )
        assertEquals(
            "https://image.coolapk.com/feed/2026/1230/abc.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://image.coolapk.com/feed/2026/1230/abc.jpg.xs.webp"
            )
        )
        assertEquals(
            "https://image.coolapk.com/feed/2026/1230/abc.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://image.coolapk.com/feed/2026/1230/abc.jpg.s.jpg?x-oss-process=image/resize,w_720"
            )
        )
        assertEquals(
            "https://pic.coolapk.com/picture/xyz.webp",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://pic.coolapk.com/picture/xyz.webp?t=123"
            )
        )
        assertNull(
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://image.coolapk.com/feed/2026/1230/original.jpg"
            )
        )
    }

    @Test
    fun isCoolApkBigImageActivityName_matchesExpectedViewers() {
        assertTrue(isCoolApkBigImageActivityName("com.coolapk.market.view.photo.PhotoPreviewActivity"))
        assertTrue(isCoolApkBigImageActivityName("com.coolapk.market.view.photo.ImageViewerActivity"))
        assertTrue(isCoolApkBigImageActivityName("com.coolapk.market.view.GalleryActivity"))
        assertTrue(isCoolApkBigImageActivityName("com.coolapk.market.view.BigImageActivity"))
        assertTrue(isCoolApkBigImageActivityName("com.coolapk.market.view.MediaPreviewActivity"))
        assertFalse(isCoolApkBigImageActivityName("com.coolapk.market.view.main.MainActivity"))
        assertFalse(isCoolApkBigImageActivityName("com.coolapk.market.view.feed.FeedDetailActivity"))
    }

    @Test
    fun isDouyinFullscreenEdgeSpeedZone_blocksEdgesOnlyOnDouyinFullscreen() {
        val screenW = 1120
        val screenH = 2436

        // Left and right 22% edges on fullscreen view in Douyin -> blocked
        assertTrue(
            PortalContentFilter.isDouyinFullscreenEdgeSpeedZone(
                "com.ss.android.ugc.aweme", 100f, screenW, screenW, screenH, screenH
            )
        )
        assertTrue(
            PortalContentFilter.isDouyinFullscreenEdgeSpeedZone(
                "com.ss.android.ugc.aweme.lite", 1050f, screenW, 1080, 2200, screenH
            )
        )

        // Center touch -> allowed
        assertFalse(
            PortalContentFilter.isDouyinFullscreenEdgeSpeedZone(
                "com.ss.android.ugc.aweme", 560f, screenW, screenW, screenH, screenH
            )
        )

        // Non-fullscreen comment image / thumbnail -> allowed even near edge
        assertFalse(
            PortalContentFilter.isDouyinFullscreenEdgeSpeedZone(
                "com.ss.android.ugc.aweme", 100f, screenW, 320, 320, screenH
            )
        )

        // Non-Douyin app -> allowed
        assertFalse(
            PortalContentFilter.isDouyinFullscreenEdgeSpeedZone(
                "com.coolapk.market", 80f, screenW, screenW, screenH, screenH
            )
        )
    }

    @Test
    fun isEffectivelyEmptyBitmapPixels_rejectsTransparentAndUniformAcceptsRealContent() {
        // Empty array
        assertTrue(isEffectivelyEmptyBitmapPixels(IntArray(0)))

        // Fully transparent
        assertTrue(isEffectivelyEmptyBitmapPixels(IntArray(256) { 0x00000000 }))

        // Solid black
        assertTrue(isEffectivelyEmptyBitmapPixels(IntArray(256) { 0xFF000000.toInt() }))

        // Solid white with tiny noise
        val nearlyWhite = IntArray(256) { i ->
            if (i == 0) 0xFFFEFEFE.toInt() else 0xFFFFFFFF.toInt()
        }
        assertTrue(isEffectivelyEmptyBitmapPixels(nearlyWhite))

        // Multi-tone content (e.g. photo/card)
        val realImage = IntArray(256) { i ->
            if (i < 128) 0xFF204080.toInt() else 0xFFE0A060.toInt()
        }
        assertFalse(isEffectivelyEmptyBitmapPixels(realImage))
    }
}
