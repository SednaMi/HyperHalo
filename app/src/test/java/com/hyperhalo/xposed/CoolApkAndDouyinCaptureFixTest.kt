package com.hyperhalo.xposed

import com.hyperhalo.core.PortalContentFilter
import com.hyperhalo.overlay.PortalOverlayController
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
        // Weibo /orj1080/ & /mw2000/ -> /large/
        assertEquals(
            "https://wx1.sinaimg.cn/large/abc123.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://wx1.sinaimg.cn/orj1080/abc123.jpg")
        )
        assertEquals(
            "https://wx1.sinaimg.cn/large/abc123.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://wx1.sinaimg.cn/mw2000/abc123.jpg")
        )
        // Xiaohongshu bang suffix
        assertEquals(
            "https://sns-webpic-qc.xhscdn.com/2026/1231/photo",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://sns-webpic-qc.xhscdn.com/2026/1231/photo!nd_dft_wlteh_jpg_3"
            )
        )
        // Bilibili resize suffix
        assertEquals(
            "https://i0.hdslb.com/bfs/archive/abc.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://i0.hdslb.com/bfs/archive/abc.jpg@672w_378h_1c.webp"
            )
        )
        // Zhihu thumbnail suffix -> _r
        assertEquals(
            "https://picx.zhimg.com/v2-abc_r.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://picx.zhimg.com/v2-abc_720w.jpg")
        )
        assertEquals(
            "https://picx.zhimg.com/v2-abc_r.png",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://picx.zhimg.com/v2-abc_b.png")
        )
        // X / Twitter name=medium -> name=orig
        assertEquals(
            "https://pbs.twimg.com/media/AbCdEf?format=jpg&name=orig",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://pbs.twimg.com/media/AbCdEf?format=jpg&name=medium"
            )
        )
        // Generic OSS process query
        assertEquals(
            "https://cdn.example.com/pic/foo.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal(
                "https://cdn.example.com/pic/foo.jpg?x-oss-process=image/resize,w_800"
            )
        )
    }

    @Test
    fun originalFetchHelpers_resolveRefererFilterCandidatesAndRejectDowngrades() {
        assertEquals(
            "https://www.coolapk.com/",
            AnimatedMediaExtractor.resolveOriginalFetchReferer("https://image.coolapk.com/feed/a.jpg")
        )
        assertEquals(
            "https://weibo.com/",
            AnimatedMediaExtractor.resolveOriginalFetchReferer("https://wx1.sinaimg.cn/large/a.jpg")
        )
        assertEquals(
            "https://www.bilibili.com/",
            AnimatedMediaExtractor.resolveOriginalFetchReferer("https://i0.hdslb.com/bfs/a.jpg")
        )
        assertTrue(AnimatedMediaExtractor.isLikelyStaticOriginalCandidateUrl("https://image.coolapk.com/feed/a.jpg.s.jpg"))
        assertFalse(AnimatedMediaExtractor.isLikelyStaticOriginalCandidateUrl("https://image.coolapk.com/avatar/u.jpg"))
        assertFalse(AnimatedMediaExtractor.isLikelyStaticOriginalCandidateUrl("https://image.coolapk.com/feed/a.gif"))

        // CoolApk 1080x1440 (203KB) -> 2494x3325 (854KB) accepted; reverse rejected
        assertTrue(
            PortalOverlayController.shouldAcceptImageResolutionUpgrade(
                existingW = 1080, existingH = 1440, existingBytes = 203_000L,
                candidateW = 2494, candidateH = 3325, candidateBytes = 854_000L
            )
        )
        assertFalse(
            PortalOverlayController.shouldAcceptImageResolutionUpgrade(
                existingW = 2494, existingH = 3325, existingBytes = 854_000L,
                candidateW = 1080, candidateH = 1440, candidateBytes = 203_000L
            )
        )
        // Same resolution with significantly higher quality (>15% larger) accepted
        assertTrue(
            PortalOverlayController.shouldAcceptImageResolutionUpgrade(
                existingW = 1080, existingH = 1440, existingBytes = 150_000L,
                candidateW = 1080, candidateH = 1440, candidateBytes = 320_000L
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

    @Test
    fun shouldBlockTaplusEdgeSpeedZone_allowsDouyinChatStickersAndBlocksFullscreenEdge() {
        val screenW = 1120
        val screenH = 2436

        // Small Douyin chat sticker on left/right edges -> allowed
        assertFalse(
            PortalContentFilter.shouldBlockTaplusEdgeSpeedZone(
                sourcePkg = "com.ss.android.ugc.aweme",
                touchX = 110f,
                screenWidth = screenW,
                contentWidth = 280,
                contentHeight = 280,
                screenHeight = screenH
            )
        )
        assertFalse(
            PortalContentFilter.shouldBlockTaplusEdgeSpeedZone(
                sourcePkg = "com.ss.android.ugc.aweme",
                touchX = 1010f,
                screenWidth = screenW,
                contentWidth = 0,
                contentHeight = 0,
                screenHeight = screenH,
                bitmapWidth = 240,
                bitmapHeight = 240
            )
        )
        // Fullscreen Douyin video edge -> blocked
        assertTrue(
            PortalContentFilter.shouldBlockTaplusEdgeSpeedZone(
                sourcePkg = "com.ss.android.ugc.aweme",
                touchX = 110f,
                screenWidth = screenW,
                contentWidth = screenW,
                contentHeight = screenH,
                screenHeight = screenH
            )
        )
        // Unknown bounds in Douyin edge -> preserve 2x speed protection
        assertTrue(
            PortalContentFilter.shouldBlockTaplusEdgeSpeedZone(
                sourcePkg = "com.ss.android.ugc.aweme",
                touchX = 110f,
                screenWidth = screenW,
                contentWidth = 0,
                contentHeight = 0,
                screenHeight = screenH
            )
        )
        // Non-Douyin small thumbnail near edge -> allowed
        assertFalse(
            PortalContentFilter.shouldBlockTaplusEdgeSpeedZone(
                sourcePkg = "tv.danmaku.bili",
                touchX = 90f,
                screenWidth = screenW,
                contentWidth = 300,
                contentHeight = 300,
                screenHeight = screenH
            )
        )
    }

    @Test
    fun shouldSkipParentScan_allowsDouyinSmallChatViewAndBlocksFullscreenFeed() {
        assertFalse(
            AnimatedMediaExtractor.shouldSkipParentScan(
                hostPkg = "com.ss.android.ugc.aweme",
                hasAnimatedDrawable = false,
                viewW = 280,
                viewH = 280,
                screenW = 1120,
                screenH = 2436
            )
        )
        assertTrue(
            AnimatedMediaExtractor.shouldSkipParentScan(
                hostPkg = "com.ss.android.ugc.aweme",
                hasAnimatedDrawable = false,
                viewW = 1120,
                viewH = 2000,
                screenW = 1120,
                screenH = 2436
            )
        )
        assertFalse(
            AnimatedMediaExtractor.shouldSkipParentScan(
                hostPkg = "com.ss.android.ugc.aweme",
                hasAnimatedDrawable = true,
                viewW = 1120,
                viewH = 2000,
                screenW = 1120,
                screenH = 2436
            )
        )
    }

    @Test
    fun douyinChatContainersAndEmojiViewNames_areRecognized() {
        assertTrue(isDouyinCommentContainerClassOrResName("com.ss.android.ugc.aweme.im.ChatMessageItemView"))
        assertTrue(isDouyinCommentContainerClassOrResName("im_msg_content_layout"))
        assertTrue(isDouyinCommentContainerClassOrResName("conversation_msg_item"))
        assertTrue(isDedicatedEmojiViewClassName("com.ss.android.ugc.aweme.im.widget.ImEmojiView"))
        assertTrue(isDedicatedEmojiViewClassName("com.example.StickerView"))
        assertTrue(isDedicatedEmojiViewClassName("com.example.GifImageView"))
    }

    @Test
    fun isVisuallyConsistentImageUpgrade_rejectsWrongAspectOrDifferentDHash() {
        val baseHash = 0x0F0F0F0F0F0F0F0FL
        // Same image upgraded to higher resolution -> accepted
        assertTrue(
            com.hyperhalo.core.ImageDeduplicator.isVisuallyConsistentImageUpgrade(
                existingW = 480, existingH = 640, existingDHash = baseHash,
                candidateW = 960, candidateH = 1280, candidateDHash = baseHash xor 0b111L
            )
        )
        // Different aspect ratio (e.g. post cover replacing comment photo) -> rejected
        assertFalse(
            com.hyperhalo.core.ImageDeduplicator.isVisuallyConsistentImageUpgrade(
                existingW = 480, existingH = 480, existingDHash = baseHash,
                candidateW = 1080, candidateH = 1920, candidateDHash = baseHash
            )
        )
        // Same aspect ratio but totally different image content -> rejected
        assertFalse(
            com.hyperhalo.core.ImageDeduplicator.isVisuallyConsistentImageUpgrade(
                existingW = 480, existingH = 640, existingDHash = baseHash,
                candidateW = 960, candidateH = 1280, candidateDHash = baseHash.inv()
            )
        )
    }
}
