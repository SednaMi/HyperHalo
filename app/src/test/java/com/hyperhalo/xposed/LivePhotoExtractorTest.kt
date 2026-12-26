package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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
        assertTrue(LivePhotoExtractor.isVideoCacheFileName("5de82b90f6979e39f0ab44d51a042988.jpg_lp"))
        assertFalse(LivePhotoExtractor.isVideoCacheFileName("stream_987654-map"))
        assertFalse(LivePhotoExtractor.isVideoCacheFileName("v1e00fgi.mdlnodeconf"))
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
    fun `isLikelyLivePhotoVideoUrl accepts known CDN and live video urls while rejecting images`() {
        assertTrue(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://sns-video-bd.xhscdn.com/stream/110/abc.mp4"))
        assertTrue(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://v3-dy-o.zjcdn.com/douyinvod/v0300fg10000"))
        assertTrue(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://image.coolapk.com/live/12345.mp4"))
        assertTrue(
            LivePhotoExtractor.isLikelyLivePhotoVideoUrl(
                "http://image.coolapk.com/feed/2026/1225/20/26386257_a407a7a0-livepic@1120x2436.jpg.mp4?t=1&sign=abc"
            )
        )
        assertFalse(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("file:///data/local/tmp/a.mp4"))
        assertFalse(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://example.com/avatar.png"))
        assertFalse(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://sns-webpic-qc.xhscdn.com/20261226/abc!nd_dft_webp_3"))
        assertFalse(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://p3-sign.douyinpic.com/tos-cn-i-0813/abc~tplv-dy-resize-w:1080.image?x-expires=1"))
        assertFalse(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://v3-dy-o.zjcdn.com/tos-cn-i-0813/abc.image?sign=1"))
        assertFalse(
            LivePhotoExtractor.isLikelyLivePhotoVideoUrl(
                "http://image.coolapk.com/feed/2026/1225/20/26386257_a407a7a0-livepic@1120x2436.jpg"
            )
        )
    }

    @Test
    fun `supported packages include WeChat, XHS, CoolApk, and Douyin`() {
        assertTrue(LivePhotoExtractor.isSupportedPackage("com.tencent.mm"))
        assertTrue(LivePhotoExtractor.isSupportedPackage("com.xingin.xhs"))
        assertTrue(LivePhotoExtractor.isSupportedPackage("com.coolapk.market"))
        assertTrue(LivePhotoExtractor.isSupportedPackage("com.ss.android.ugc.aweme"))
        assertTrue(LivePhotoExtractor.isSupportedPackage("com.ss.android.ugc.aweme.lite"))
        assertFalse(LivePhotoExtractor.isSupportedPackage("com.android.settings"))
    }

    @Test
    fun `classifyCodecHint and extractDouyinVideoId handle Douyin streams accurately`() {
        assertEquals(
            LivePhotoExtractor.CodecHint.UNPLAYABLE,
            LivePhotoExtractor.classifyCodecHint("v1e00fgi0000dcj692fog65h1827hff0_bytevc2_720p_216873.mdl")
        )
        assertEquals(
            LivePhotoExtractor.CodecHint.PLAYABLE_HEVC,
            LivePhotoExtractor.classifyCodecHint("v0300fg10000dcns3svog65i3i7qn2vg_bytevc1_720p_321390.mdl")
        )
        assertEquals(
            LivePhotoExtractor.CodecHint.PLAYABLE_H264,
            LivePhotoExtractor.classifyCodecHint("v0300fg10000dcn8e6nog65r00snrq00_h264_720p_755629.mdl")
        )
        assertEquals(
            "v1e00fgi0000dcj692fog65h1827hff0",
            LivePhotoExtractor.extractDouyinVideoId("v1e00fgi0000dcj692fog65h1827hff0_bytevc2_720p_216873.mdl")
        )
    }

    @Test
    fun `XHS cache map parser and JSON URL extractor work cleanly`() {
        val complete = LivePhotoExtractor.parseXhsCacheMap(
            "total_file_size:891368\ncache_file_size:891368\ncache_period_size:1048576\n"
        )
        assertNotNull(complete)
        assertTrue(complete!!.isComplete)

        val partial = LivePhotoExtractor.parseXhsCacheMap(
            "total_file_size:891368\ncache_file_size:262144\n"
        )
        assertNotNull(partial)
        assertFalse(partial!!.isComplete)

        val json = """{"master_url":"https:\/\/sns-video-bd.xhscdn.com\/stream\/79\/10\/280\/abc.mp4?sign=1"}"""
        val urls = LivePhotoExtractor.extractUrlsFromText(json)
        assertEquals(listOf("https://sns-video-bd.xhscdn.com/stream/79/10/280/abc.mp4?sign=1"), urls)
    }

    @Test
    fun `CoolApk livepic static url and WeChat _lp path derivation work`() {
        val stat = "http://image.coolapk.com/feed/2026/1225/20/26386257_a407a7a0-livepic@1120x2436.jpg"
        assertTrue(LivePhotoExtractor.isCoolapkLivePicStaticUrl(stat))
        assertEquals(stat, LivePhotoExtractor.extractCoolapkLivePicStaticUrl("img=$stat end"))
        assertFalse(LivePhotoExtractor.isCoolapkLivePicStaticUrl("$stat.mp4?t=1&sign=2"))

        val lpFromJpg = LivePhotoExtractor.deriveWeChatLivePhotoVideoPaths("/data/user/0/com.tencent.mm/MicroMsg/abc/image2/5d/e8/5de82b90f6979e39f0ab44d51a042988.jpg\u2316")
        assertTrue(lpFromJpg.contains("/data/user/0/com.tencent.mm/MicroMsg/abc/image2/5d/e8/5de82b90f6979e39f0ab44d51a042988.jpg_lp"))

        val lpFromThumb = LivePhotoExtractor.deriveWeChatLivePhotoVideoPaths("/data/user/0/com.tencent.mm/MicroMsg/abc/image2/86/43/th_8643f77c541f49e084c41cb766395a9fhd")
        assertTrue(lpFromThumb.contains("/data/user/0/com.tencent.mm/MicroMsg/abc/image2/86/43/8643f77c541f49e084c41cb766395a9f.jpg_lp"))
    }

    @Test
    fun `Media3 exo chunk grouping and black frame guard behave as expected`() {
        val chunks = LivePhotoExtractor.groupContiguousExoChunks(
            listOf(
                File("30.46200.1797419482372.v3.exo"),
                File("30.0.1797419478291.v3.exo"),
                File("99.500.1797419478291.v3.exo")
            )
        )
        assertEquals(1, chunks.size)
        assertEquals(listOf(0L, 46200L), chunks["30"]?.map { it.offset })
        assertNull(chunks["99"])

        assertTrue(LivePhotoExtractor.isNearlyUniformBlackPixels(intArrayOf(0xFF000000.toInt(), 0xFF020304.toInt())))
        assertFalse(LivePhotoExtractor.isNearlyUniformBlackPixels(intArrayOf(0xFF000000.toInt(), 0xFF4080C0.toInt())))
    }

    @Test
    fun `canonicalMediaCacheKey deduplicates signed XHS and Douyin mirror URLs`() {
        val xhs1 = "https://sns-video-bd.xhscdn.com/stream/1/12/16/01eb2fbb28186f0801006003a2b2733873_16.mp4?sign=aaa&t=111"
        val xhs2 = "https://sns-video-qc.xhscdn.com/stream/1/12/16/01eb2fbb28186f0801006003a2b2733873_16.mp4?sign=bbb&t=222"
        assertEquals(
            "xhs:01eb2fbb28186f0801006003a2b2733873_16",
            LivePhotoExtractor.canonicalMediaCacheKey("com.xingin.xhs", xhs1)
        )
        assertEquals(
            LivePhotoExtractor.canonicalMediaCacheKey("com.xingin.xhs", xhs1),
            LivePhotoExtractor.canonicalMediaCacheKey("com.xingin.xhs", xhs2)
        )

        val dyUri = "tos-cn-i-0813/oA1b2c3d4e5f6g7h8i9j0"
        val dyUrl = "https://p3-sign.douyinpic.com/tos-cn-i-0813/oA1b2c3d4e5f6g7h8i9j0~tplv-dy-resize-w:1080.image?x-expires=999"
        assertEquals(
            setOf("oA1b2c3d4e5f6g7h8i9j0"),
            LivePhotoExtractor.extractDouyinCoverTokens(dyUri)
        )
        assertEquals(
            LivePhotoExtractor.extractDouyinCoverTokens(dyUri),
            LivePhotoExtractor.extractDouyinCoverTokens(dyUrl)
        )
    }

    @Test
    fun `isXhsWarmableVideoUrl covers stream and sns-video CDN URLs while rejecting images and unplayable codecs`() {
        assertTrue(
            LivePhotoExtractor.isXhsWarmableVideoUrl(
                "https://sns-video-bd.xhscdn.com/stream/1/12/16/01eb2fbb28186f0801006003a2b2733873_16.mp4?sign=aaa"
            )
        )
        assertTrue(
            LivePhotoExtractor.isXhsWarmableVideoUrl(
                "https://sns-video-qc.xhscdn.com/spectrum/01eb2fbb28186f0801006003a2b2733873.mp4?sign=bbb"
            )
        )
        assertFalse(
            LivePhotoExtractor.isXhsWarmableVideoUrl(
                "https://sns-webpic-qc.xhscdn.com/20261226/abc!nd_dft_webp_3"
            )
        )
        assertFalse(
            LivePhotoExtractor.isXhsWarmableVideoUrl(
                "https://sns-video-bd.xhscdn.com/stream/1/12/16/foo_bytevc2.mp4"
            )
        )
        assertFalse(
            LivePhotoExtractor.isXhsWarmableVideoUrl(
                "https://v3-dy-o.zjcdn.com/douyinvod/v0300fg10000.mp4"
            )
        )
    }
}
