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

    @Test
    fun `XposedReflect non-throwing helpers return null on missing fields and methods`() {
        class SampleTarget {
            @Suppress("unused")
            private val count: Int = 7

            @Suppress("unused")
            private val label: String = "ok"

            @Suppress("unused")
            private fun greet(name: String): String = "hi:$name"
        }

        val target = SampleTarget()
        assertEquals("ok", XposedReflect.getObjectFieldOrNull(target, "label"))
        assertEquals(7, XposedReflect.getIntFieldOrNull(target, "count"))
        assertEquals("hi:halo", XposedReflect.callMethodOrNull(target, "greet", "halo"))

        // Repeated missing probes hit cached MISSING_SENTINEL without throwing
        repeat(3) {
            assertNull(XposedReflect.getObjectFieldOrNull(target, "nonExistentField"))
            assertNull(XposedReflect.getIntFieldOrNull(target, "nonExistentInt"))
            assertNull(XposedReflect.callMethodOrNull(target, "nonExistentMethod"))
            assertNull(XposedReflect.findMethodExactOrNull(SampleTarget::class.java, "missing", String::class.java))
        }
    }

    @Test
    fun `parseDouyinMdlNodeConf detects complete and partial ttmd headers`() {
        fun writeU64Le(buf: ByteArray, off: Int, value: Long) {
            for (i in 0 until 8) {
                buf[off + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
            }
        }

        val completeBytes = ByteArray(0x48).apply {
            "ttmd".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
            writeU64Le(this, 0x10, 533_568L)
            writeU64Le(this, 0x38, 533_568L)
            writeU64Le(this, 0x40, 533_568L)
        }
        val complete = LivePhotoExtractor.parseDouyinMdlNodeConf(completeBytes)
        assertNotNull(complete)
        assertEquals(533_568L, complete!!.totalSize)
        assertTrue(complete.isComplete)

        val partialBytes = ByteArray(0x48).apply {
            "ttmd".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
            writeU64Le(this, 0x10, 900_000L)
            writeU64Le(this, 0x38, 102_400L)
            writeU64Le(this, 0x40, 102_400L)
        }
        val partial = LivePhotoExtractor.parseDouyinMdlNodeConf(partialBytes)
        assertNotNull(partial)
        assertFalse(partial!!.isComplete)

        val bogus = ByteArray(0x48).apply { "xxxx".toByteArray(Charsets.US_ASCII).copyInto(this, 0) }
        assertNull(LivePhotoExtractor.parseDouyinMdlNodeConf(bogus))
    }

    @Test
    fun `isAudioOnlyFtypHeader rejects Douyin M4A BGM while accepting video ftyp`() {
        val m4a = ByteArray(16).apply {
            "ftypM4A ".toByteArray(Charsets.US_ASCII).copyInto(this, 4)
        }
        val mp42 = ByteArray(16).apply {
            "ftypmp42".toByteArray(Charsets.US_ASCII).copyInto(this, 4)
        }
        val isom = ByteArray(16).apply {
            "ftypisom".toByteArray(Charsets.US_ASCII).copyInto(this, 4)
        }
        assertTrue(LivePhotoExtractor.isAudioOnlyFtypHeader(m4a))
        assertFalse(LivePhotoExtractor.isAudioOnlyFtypHeader(mp42))
        assertFalse(LivePhotoExtractor.isAudioOnlyFtypHeader(isom))
    }

    @Test
    fun `recordDouyinUrlModelOnce processes setBitRate after setUrlList without dropping playable streams`() {
        class FakeBitRate(
            @Suppress("unused") val isBytevc1: Int,
            @Suppress("unused") val gearName: String,
            @Suppress("unused") val urlList: List<String>
        )
        class FakeVideoUrlModel(
            @Suppress("unused") val uri: String,
            @Suppress("unused") var urlList: List<String>?,
            @Suppress("unused") var bitRate: List<FakeBitRate>?
        )

        val testVid = "v0d00fg10000unitbitratetest99999"
        val bytevc2Url = "https://v3-dy-o.zjcdn.com/douyinvod/${testVid}_bytevc2_720p.mp4"
        val h264Url = "https://v3-dy-o.zjcdn.com/douyinvod/${testVid}_h264_720p.mp4"

        // Step 1: setUrlList runs first with unplayable ByteVC2 URL (bitRate still null)
        val model = FakeVideoUrlModel(uri = testVid, urlList = listOf(bytevc2Url), bitRate = null)
        LivePhotoExtractor.recordDouyinUrlModelOnce(model)
        assertTrue(LivePhotoExtractor.lookupDouyinPlayableUrls(testVid).isEmpty())

        // Step 2: setBitRate runs next on the SAME model instance with playable H.264 stream
        model.bitRate = listOf(FakeBitRate(isBytevc1 = 0, gearName = "normal_720", urlList = listOf(h264Url)))
        LivePhotoExtractor.recordDouyinUrlModelOnce(model)
        val resolved = LivePhotoExtractor.lookupDouyinPlayableUrls(testVid)
        assertTrue("Expected playable H.264 URL after setBitRate", resolved.contains(h264Url))
    }

    @Test
    fun `XHS per-instance player WeakHashMap binds nested R8 child preserves across local calls and clears on reset`() {
        class ObfuscatedCore
        class ObfuscatedPlayerView(@Suppress("unused") val a: ObfuscatedCore)

        val core = ObfuscatedCore()
        val view = ObfuscatedPlayerView(core)
        val urlSlide1 = "https://sns-video-bd.xhscdn.com/stream/1/12/16/01eb2fbb_slide1.mp4"
        val localCache = "/sdcard/Android/data/com.xingin.xhs/files/rescache/live_photo_netcache/preload/stream_slide1"
        val urlSlide2 = "https://sns-video-bd.xhscdn.com/stream/1/12/16/01eb2fbb_slide2.mp4"

        LivePhotoExtractor.recordXhsPlayerUrls(core, listOf(urlSlide1))
        assertEquals(listOf(urlSlide1), LivePhotoExtractor.lookupXhsPlayerBoundUrls(view))

        // Empty shallow scan or non-HTTP proxy must NOT wipe bound slide-1 HTTPS URLs
        LivePhotoExtractor.recordXhsPlayerUrls(core, emptyList())
        assertEquals(listOf(urlSlide1), LivePhotoExtractor.lookupXhsPlayerBoundUrls(view))

        // Follow-up _setDataSource(localCache) prepends local file while retaining HTTPS fallback
        LivePhotoExtractor.recordXhsPlayerUrls(core, listOf(localCache))
        assertEquals(listOf(localCache, urlSlide1), LivePhotoExtractor.lookupXhsPlayerBoundUrls(view))

        // Overwrite cleanly when recycled to slide 2's HTTPS URL
        LivePhotoExtractor.recordXhsPlayerUrls(core, listOf(urlSlide2))
        assertEquals(listOf(urlSlide2), LivePhotoExtractor.lookupXhsPlayerBoundUrls(view))

        // Explicit reset (e.g. setRedPlayerDataSource(null)) clears bound URLs
        LivePhotoExtractor.recordXhsPlayerUrls(core, emptyList(), clearIfEmpty = true)
        assertTrue(LivePhotoExtractor.lookupXhsPlayerBoundUrls(view).isEmpty())
    }

    private open class FakeBaseViewPager
    private open class IntermediatePager : FakeBaseViewPager()
    private class ObscuredX123 : IntermediatePager()
    private open class FakeBaseRecyclerView
    private class ObscuredFeedList : FakeBaseRecyclerView()
    private class NormalSlideFrame

    @Test
    fun `isPagerOrListClass walks superclass hierarchy to detect R8-obfuscated ViewPager and RecyclerView`() {
        assertTrue(LivePhotoExtractor.isPagerOrListClass(ObscuredX123::class.java))
        assertTrue(LivePhotoExtractor.isPagerOrListClass(ObscuredFeedList::class.java))
        assertFalse(LivePhotoExtractor.isPagerOrListClass(NormalSlideFrame::class.java))
    }

    @Test
    fun `snapshotVideoCacheFiles does not drop newest file past 320 entries and sorts newest first`() {
        val dir = java.nio.file.Files.createTempDirectory("hh_snap_test_").toFile()
        try {
            val payload = ByteArray(25 * 1024)
            val baseTime = System.currentTimeMillis() - 600_000L
            for (i in 0 until 360) {
                val f = File(dir, "v0300fg10000file_${"%04d".format(i)}.mdl")
                f.writeBytes(payload)
                f.setLastModified(baseTime + i * 100L)
            }
            val newest = File(dir, "zzz_newest_livephoto.mdl")
            newest.writeBytes(payload)
            newest.setLastModified(System.currentTimeMillis())

            val snap = LivePhotoExtractor.snapshotVideoCacheFiles(listOf(dir))
            assertEquals(361, snap.size)
            assertEquals(newest.name, snap.first().name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `assembleExoChunksToFile handles overlapping chunks and rejects gaps`() {
        val dir = java.nio.file.Files.createTempDirectory("hh_exo_test_").toFile()
        try {
            val c0 = File(dir, "10.0.1000.v3.exo").apply {
                writeBytes(ByteArray(20_000) { 1 })
            }
            // Overlaps c0 by 4000 bytes (starts at 16000, ends at 36000)
            val c1 = File(dir, "10.16000.2000.v3.exo").apply {
                writeBytes(ByteArray(20_000) { 2 })
            }
            val groups = LivePhotoExtractor.groupContiguousExoChunks(listOf(c1, c0))
            val outFile = File(dir, "assembled.mp4")
            val total = LivePhotoExtractor.assembleExoChunksToFile(groups["10"]!!, outFile)
            assertEquals(36_000L, total)
            assertEquals(36_000L, outFile.length())
            val outBytes = outFile.readBytes()
            assertEquals(1.toByte(), outBytes[0])
            assertEquals(1.toByte(), outBytes[19_999])
            assertEquals(2.toByte(), outBytes[20_000])
            assertEquals(2.toByte(), outBytes[35_999])

            // Gap test: chunk starts at 25000 > 20000 -> stops at 20000 (< MIN_MP4_BYTES 24KB -> returns 0)
            val cGap = File(dir, "11.25000.2000.v3.exo").apply { writeBytes(ByteArray(20_000) { 3 }) }
            val c0b = File(dir, "11.0.1000.v3.exo").apply { writeBytes(ByteArray(20_000) { 1 }) }
            val gapGroups = LivePhotoExtractor.groupContiguousExoChunks(listOf(c0b, cGap))
            val gapOut = File(dir, "gap.mp4")
            assertEquals(0L, LivePhotoExtractor.assembleExoChunksToFile(gapGroups["11"]!!, gapOut))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `validateInspectionMetadataInMemory enforces duration aspect ratio and fps`() {
        val valid = com.hyperhalo.core.MotionPhotoMuxer.Mp4Inspection(
            hasFtyp = true,
            hasMoov = true,
            hasMdat = true,
            hasVideoTrack = true,
            videoCodecFourcc = "hvc1",
            isGalleryPlayableCodec = true,
            isFragmented = false,
            videoSampleCount = 60,
            validByteLength = 500_000L,
            isTruncated = false,
            durationMs = 2_000L,
            videoWidth = 1920,
            videoHeight = 1080,
            rotationDeg = 90,
            videoFps = 30f
        )
        assertNotNull(LivePhotoExtractor.validateInspectionMetadataInMemory(valid, 1080, 1920))
        // Incompatible aspect ratio (landscape video vs portrait view without rotation)
        assertNull(LivePhotoExtractor.validateInspectionMetadataInMemory(valid.copy(rotationDeg = 0), 1080, 1920))
        // Duration too long (>12s)
        assertNull(LivePhotoExtractor.validateInspectionMetadataInMemory(valid.copy(durationMs = 15_000L), 0, 0))
        // FPS too high (>125)
        assertNull(LivePhotoExtractor.validateInspectionMetadataInMemory(valid.copy(videoFps = 240f), 0, 0))
    }
}
