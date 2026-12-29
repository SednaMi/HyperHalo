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
            setOf("tos-cn-i-0813/oA1b2c3d4e5f6g7h8i9j0", "oA1b2c3d4e5f6g7h8i9j0"),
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

    // --- Douyin fixes tests ---

    private class FakeVideoUrlModel(
        @Suppress("unused") @JvmField var uri: String? = null,
        @Suppress("unused") @JvmField var urlList: List<String>? = null,
        @Suppress("unused") @JvmField var bitRate: List<Any>? = null
    )

    private class FakeDouyinVideo(
        @Suppress("unused") @JvmField var playAddr: FakeVideoUrlModel? = null
    )

    private class FakeImageUrlStruct {
        @JvmField var uri: String? = null
        @JvmField var urlList: List<String>? = null
        @JvmField var compressedUrlList: List<String>? = null
        @JvmField var video: FakeDouyinVideo? = null
    }

    @Test
    fun `Douyin ImageUrlStruct slide scan binds matching live slide and ignores static slide`() {
        val vidLive = "v0d00fg10000slidescanlive000001"
        val urlLive = "https://v3-dy-o.zjcdn.com/douyinvod/${vidLive}_h264_720p.mp4"
        val liveStruct = FakeImageUrlStruct().apply {
            uri = "tos-cn-i-0813/oLiveSlideToken123456"
            compressedUrlList = listOf("https://p3-sign.douyinpic.com/tos-cn-i-0813/oLiveSlideCompressed99~tplv-dy-resize-w:1080.image?x=1")
            video = FakeDouyinVideo(
                playAddr = FakeVideoUrlModel(uri = vidLive, urlList = listOf(urlLive))
            )
        }
        val staticStruct = FakeImageUrlStruct().apply {
            uri = "tos-cn-i-0813/oStaticSlideToken999999"
            urlList = listOf("https://p3-sign.douyinpic.com/tos-cn-i-0813/oStaticSlideToken999999~tplv-dy-resize-w:1080.image?x=1")
            video = null
        }

        val slides = listOf(staticStruct, liveStruct)

        // Exact token match on live slide (via compressedUrlList token)
        val matched = LivePhotoExtractor.findDouyinImageUrlStructInObject(
            roots = listOf(slides),
            ownCoverTokens = setOf("oLiveSlideCompressed99")
        )
        assertNotNull(matched)
        assertTrue(matched!!.exactTokenMatch)
        assertTrue(matched.vids.contains(vidLive))
        assertTrue(matched.playableUrls.any { it.first == urlLive })
        assertTrue(LivePhotoExtractor.lookupDouyinPlayableUrls(vidLive).contains(urlLive))

        // Static slide token MUST NOT hijack the live slide's video
        val staticRes = LivePhotoExtractor.findDouyinImageUrlStructInObject(
            roots = listOf(slides),
            ownCoverTokens = setOf("oStaticSlideToken999999")
        )
        assertNull(staticRes)
    }

    @Test
    fun `Douyin TTVideoEngine surface binding bridges SurfaceTexture and replaces on recycle`() {
        val engine = Any()
        val surface = Any()
        val surfaceTexture = Any()
        val vid1 = "v0d00fg10000surfacetest0000001"
        val url1 = "https://v3-dy-o.zjcdn.com/douyinvod/${vid1}_h264_720p.mp4"
        val vid2 = "v0d00fg10000surfacetest0000002"
        val url2 = "https://v3-dy-o.zjcdn.com/douyinvod/${vid2}_h264_720p.mp4"

        // Order A: Surface(SurfaceTexture) -> setSurface -> setDirectURL
        LivePhotoExtractor.recordSurfaceToTexture(surface, surfaceTexture)
        LivePhotoExtractor.bindDouyinEngineSurface(engine, surface)
        assertNull(LivePhotoExtractor.lookupDouyinPlayerBySurface(surfaceTexture))

        LivePhotoExtractor.recordDouyinEngineMedia(
            engine,
            setOf(vid1),
            listOf(url1 to LivePhotoExtractor.CodecHint.PLAYABLE_H264)
        )
        val hit1 = LivePhotoExtractor.lookupDouyinPlayerBySurface(surfaceTexture)
        assertNotNull(hit1)
        assertEquals(setOf(vid1), hit1!!.vids)
        assertEquals(listOf(url1), hit1.playableUrls.map { it.first })

        // Recycling the same engine to slide 2 replaces slide 1 URLs cleanly
        LivePhotoExtractor.recordDouyinEngineMedia(
            engine,
            setOf(vid2),
            listOf(url2 to LivePhotoExtractor.CodecHint.PLAYABLE_H264)
        )
        val hit2 = LivePhotoExtractor.lookupDouyinPlayerBySurface(surfaceTexture)
        assertNotNull(hit2)
        assertEquals(setOf(vid2), hit2!!.vids)
        assertEquals(listOf(url2), hit2.playableUrls.map { it.first })
    }

    @Test
    fun `Douyin type-based Fresco URI extraction ignores obfuscated field names`() {
        class ObfuscatedReq(
            @Suppress("unused") val z9: List<String>
        )
        class ObfuscatedHolder(
            @Suppress("unused") val q1: ObfuscatedReq
        )
        val coverUrl = "https://p3-sign.douyinpic.com/tos-cn-i-0813/oTypedFallbackToken8888~tplv-dy-resize-w:1080.image?x-expires=9"
        assertTrue(LivePhotoExtractor.isDouyinCoverUriCandidate(coverUrl))
        assertFalse(LivePhotoExtractor.isDouyinCoverUriCandidate("https://v3-dy-o.zjcdn.com/douyinvod/v0300fg10000.mp4"))

        val extracted = LivePhotoExtractor.extractDouyinImageUrisFromObject(
            ObfuscatedHolder(ObfuscatedReq(listOf(coverUrl)))
        )
        assertEquals(listOf(coverUrl), extracted)
        assertEquals(
            setOf("tos-cn-i-0813/oTypedFallbackToken8888", "oTypedFallbackToken8888"),
            LivePhotoExtractor.extractDouyinCoverTokens(extracted.first())
        )
    }

    // --- XHS fixes tests ---

    @Test
    fun `XHS token extraction and cache snapshot prefer complete stream file over newer partial file`() {
        val hexId = "01eb2c79c46e74df01006003a2a5bbd312"
        val url = "https://sns-video-bd.xhscdn.com/stream/1/12/16/${hexId}_16.mp4?sign=abc"
        val tokens = LivePhotoExtractor.extractVideoTokensFromUrl(url)
        assertTrue(tokens.contains("${hexId}_16"))
        assertTrue(tokens.contains(hexId))

        val dir = java.nio.file.Files.createTempDirectory("hh_xhs_snap_").toFile()
        try {
            val mp4Bytes = ByteArray(32 * 1024).apply {
                this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 24
                "ftypisom".toByteArray(Charsets.US_ASCII).copyInto(this, 4)
            }
            val now = System.currentTimeMillis()

            // Older COMPLETE stream file (different profile suffix but same hex ID)
            val completeFile = File(dir, "stream_79_10_281_${hexId}_281")
            completeFile.writeBytes(mp4Bytes)
            completeFile.setLastModified(now - 5_000L)
            File("${completeFile.absolutePath}-map").writeText(
                "total_file_size:${mp4Bytes.size}\ncache_file_size:${mp4Bytes.size}\n"
            )

            // Newer INCOMPLETE stream file (exact profile suffix)
            val partialFile = File(dir, "stream_1_12_16_${hexId}_16")
            partialFile.writeBytes(mp4Bytes)
            partialFile.setLastModified(now)
            File("${partialFile.absolutePath}-map").writeText(
                "total_file_size:722785\ncache_file_size:114688\n"
            )

            val snap = LivePhotoExtractor.snapshotVideoCacheFiles(listOf(dir))
            assertEquals(partialFile.name, snap.first().name)

            val resolved = LivePhotoExtractor.resolveUrlInCacheSnapshot(
                url = url,
                cacheDirs = listOf(dir),
                snapshot = snap,
                requireCompleteXhs = true
            )
            assertNotNull(resolved)
            assertEquals(completeFile.name, resolved!!.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    // --- CoolApk fixes tests ---

    @Test
    fun `CoolApk GIF guard and stale exo chunk timestamp rejection work accurately`() {
        assertTrue(LivePhotoExtractor.isAnimatedGifDrawableClassName("com.bumptech.glide.load.resource.gif.GifDrawable"))
        assertTrue(LivePhotoExtractor.isAnimatedGifDrawableClassName("android.graphics.drawable.AnimatedImageDrawable"))
        assertTrue(LivePhotoExtractor.isAnimatedGifDrawableClassName("com.example.MovieDrawable"))
        assertFalse(LivePhotoExtractor.isAnimatedGifDrawableClassName("android.graphics.drawable.BitmapDrawable"))

        assertTrue(LivePhotoExtractor.isGifUrlOrPath("https://image.coolapk.com/comment/abc.gif?t=1"))
        assertTrue(LivePhotoExtractor.isGifUrlOrPath("https://image.coolapk.com/comment/abc.GIF"))
        assertFalse(LivePhotoExtractor.isGifUrlOrPath("https://image.coolapk.com/feed/abc-livepic@1080x1920.jpg"))
        assertFalse(LivePhotoExtractor.isGifUrlOrPath("https://image.coolapk.com/feed/abc.jpg.mp4"))

        val dir = java.nio.file.Files.createTempDirectory("hh_exo_fresh_").toFile()
        try {
            val now = System.currentTimeMillis()
            val payload = ByteArray(25 * 1024)

            // 26-hour-old embedded chunk timestamp, even with freshly touched mtime -> MUST REJECT!
            val oldTsFile = File(dir, "38.0.${now - 26L * 3600L * 1000L}.v3.exo").apply {
                writeBytes(payload)
                setLastModified(now - 1_000L)
            }
            val oldTsGroups = LivePhotoExtractor.groupContiguousExoChunks(listOf(oldTsFile))
            assertFalse(LivePhotoExtractor.isExoChunkGroupFresh(oldTsGroups["38"]!!, now))

            // Fresh embedded timestamp, stale file mtime (60s old) -> MUST REJECT!
            val oldMtimeFile = File(dir, "39.0.${now - 2_000L}.v3.exo").apply {
                writeBytes(payload)
                setLastModified(now - 60_000L)
            }
            val oldMtimeGroups = LivePhotoExtractor.groupContiguousExoChunks(listOf(oldMtimeFile))
            assertFalse(LivePhotoExtractor.isExoChunkGroupFresh(oldMtimeGroups["39"]!!, now))

            // Both embedded timestamp AND mtime genuinely fresh (5s old) -> ACCEPT!
            val freshFile = File(dir, "40.0.${now - 5_000L}.v3.exo").apply {
                writeBytes(payload)
                setLastModified(now - 4_000L)
            }
            val freshGroups = LivePhotoExtractor.groupContiguousExoChunks(listOf(freshFile))
            assertTrue(LivePhotoExtractor.isExoChunkGroupFresh(freshGroups["40"]!!, now))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `CoolApk distinct non-live image guard allows static cover drawable while rejecting non-live URLs and GIFs`() {
        // Live Photo PhotoView (ImageView with static cover drawable, no non-live URL tag) -> MUST NOT reject
        assertFalse(
            LivePhotoExtractor.hasCoolapkDistinctNonLiveImageMeta(
                isConfirmedAnimatedGif = false,
                tagStrings = emptyList()
            )
        )
        // Explicit CoolApk livepic static URL -> MUST NOT reject
        assertFalse(
            LivePhotoExtractor.hasCoolapkDistinctNonLiveImageMeta(
                isConfirmedAnimatedGif = false,
                tagStrings = listOf("http://image.coolapk.com/feed/2026/1225/20/26386257_a407a7a0-livepic@1120x2436.jpg")
            )
        )
        // Livepic HEIC variant with -livepic -> MUST NOT reject
        assertFalse(
            LivePhotoExtractor.hasCoolapkDistinctNonLiveImageMeta(
                isConfirmedAnimatedGif = false,
                tagStrings = listOf("https://cdn.example.com/photo/abc-livepic@1080x1920.heic")
            )
        )
        // Non-live explicit image URLs without -livepic -> MUST reject
        assertTrue(
            LivePhotoExtractor.hasCoolapkDistinctNonLiveImageMeta(
                isConfirmedAnimatedGif = false,
                tagStrings = listOf("https://image.coolapk.com/comment/static_photo.jpg")
            )
        )
        assertTrue(
            LivePhotoExtractor.hasCoolapkDistinctNonLiveImageMeta(
                isConfirmedAnimatedGif = false,
                tagStrings = listOf("https://image.coolapk.com/comment/anim.gif?t=1")
            )
        )
        assertTrue(
            LivePhotoExtractor.hasCoolapkDistinctNonLiveImageMeta(
                isConfirmedAnimatedGif = false,
                tagStrings = listOf("https://image.coolapk.com/comment/static.webp")
            )
        )
        assertTrue(
            LivePhotoExtractor.hasCoolapkDistinctNonLiveImageMeta(
                isConfirmedAnimatedGif = false,
                tagStrings = listOf("https://image.coolapk.com/comment/static.heic")
            )
        )
        // Confirmed animated GIF drawable -> MUST reject even if tag has livepic
        assertTrue(
            LivePhotoExtractor.hasCoolapkDistinctNonLiveImageMeta(
                isConfirmedAnimatedGif = true,
                tagStrings = listOf("http://image.coolapk.com/feed/2026/abc-livepic@1120x2436.jpg")
            )
        )
        // Verify Douyin Fresco drawable class names never false-positive as animated GIF
        assertFalse(LivePhotoExtractor.isAnimatedGifDrawableClassName("com.facebook.drawee.drawable.FadeDrawable"))
        assertFalse(LivePhotoExtractor.isAnimatedGifDrawableClassName("com.facebook.drawee.drawable.ScaleTypeDrawable"))
        assertFalse(LivePhotoExtractor.isAnimatedGifDrawableClassName("androidx.core.graphics.drawable.RoundedBitmapDrawable"))
        assertFalse(LivePhotoExtractor.isAnimatedGifDrawableClassName("com.facebook.drawee.view.SimpleDraweeView"))
    }

    @Test
    fun `Douyin surface binding fallback runs without prior evidence and skips when already exact-bound`() {
        val engine = Any()
        val surface = Any()
        val surfaceTexture = Any()
        val unboundView = Any()
        val vid = "v0d00fg10000noevidencesurf00001"
        val url = "https://v3-dy-o.zjcdn.com/douyinvod/${vid}_h264_720p.mp4"

        LivePhotoExtractor.recordSurfaceToTexture(surface, surfaceTexture)
        LivePhotoExtractor.bindDouyinEngineSurface(engine, surface)
        LivePhotoExtractor.recordDouyinEngineMedia(
            engine,
            setOf(vid),
            listOf(url to LivePhotoExtractor.CodecHint.PLAYABLE_H264)
        )

        // Even with no prior `evidence` flag, Fallback 1b resolves the bound surface
        val hit = LivePhotoExtractor.resolveDouyinSurfaceBinding(
            douyinExactBound = false,
            surfaceCandidates = listOf(unboundView, surfaceTexture)
        )
        assertNotNull(hit)
        assertEquals(setOf(vid), hit!!.vids)
        assertEquals(listOf(url), hit.playableUrls.map { it.first })

        // Already exact-bound skips Fallback 1b
        val skipped = LivePhotoExtractor.resolveDouyinSurfaceBinding(
            douyinExactBound = true,
            surfaceCandidates = listOf(surfaceTexture)
        )
        assertNull(skipped)
    }

    @Test
    fun `XHS cold-start shallow player scan finds stream URLs within depth 2 and ignores images or deeper fields`() {
        class Level3(@Suppress("unused") val deepUrl: String)
        class Level2(
            @Suppress("unused") val streamJson: String,
            @Suppress("unused") val coverUrl: String,
            @Suppress("unused") val unplayableUrl: String,
            @Suppress("unused") val deeper: Level3
        )
        class FakeRedPlayerCore(@Suppress("unused") val data: Level2)

        val goodUrl = "https://sns-video-bd.xhscdn.com/stream/1/12/16/01eb2fbb_coldstart_16.mp4?sign=ok"
        val deepUrl = "https://sns-video-bd.xhscdn.com/stream/1/12/16/01eb2fbb_toodeep_16.mp4"
        val core = FakeRedPlayerCore(
            data = Level2(
                streamJson = """{"master_url":"${goodUrl.replace("/", "\\/")}"}""",
                coverUrl = "https://sns-webpic-qc.xhscdn.com/20261226/cover!nd_dft_webp_3",
                unplayableUrl = "https://sns-video-bd.xhscdn.com/stream/1/12/16/bad_bytevc2.mp4",
                deeper = Level3(deepUrl)
            )
        )

        val found = LivePhotoExtractor.scanXhsPlayerStreamUrlsShallow(core, maxDepth = 2)
        assertEquals(setOf(goodUrl), found)
    }

    @Test
    fun `Douyin tos-cn-i cover token normalization matches encoded tplv heic URLs with ImageUrlStruct uri`() {
        val uri = "tos-cn-i-0813c001/o8ABCDefgh123456"
        val frescoHeic = "https://p3-sign.douyinpic.com/tos-cn-i-0813c001/o8ABCDefgh123456~tplv-dy-resize-origshort-autoq-75:330:q75.heic?x-expires=999"
        val encodedTplv = "https://p9-sign.douyinpic.com/obj/tos-cn-i-0813c001/o8ABCDefgh123456%7Etplv-dy-resize-w:1080.webp?from=feed"

        val expected = setOf("tos-cn-i-0813c001/o8ABCDefgh123456", "o8ABCDefgh123456")
        assertEquals(expected, LivePhotoExtractor.extractDouyinCoverTokens(uri))
        assertEquals(expected, LivePhotoExtractor.extractDouyinCoverTokens(frescoHeic))
        assertEquals(expected, LivePhotoExtractor.extractDouyinCoverTokens(encodedTplv))
        assertTrue(
            LivePhotoExtractor.extractDouyinCoverTokens(frescoHeic)
                .any { it in LivePhotoExtractor.extractDouyinCoverTokens(uri) }
        )
    }

    @Test
    fun `miss-cover fallback allows keyframe extraction whenever a valid matched MP4 exists`() {
        assertTrue(LivePhotoExtractor.shouldAllowMp4KeyframeFallback(isMp4ViewBound = true, hasMatchedMp4 = false))
        assertTrue(LivePhotoExtractor.shouldAllowMp4KeyframeFallback(isMp4ViewBound = false, hasMatchedMp4 = true))
        assertTrue(LivePhotoExtractor.shouldAllowMp4KeyframeFallback(isMp4ViewBound = true, hasMatchedMp4 = true))
        assertFalse(LivePhotoExtractor.shouldAllowMp4KeyframeFallback(isMp4ViewBound = false, hasMatchedMp4 = false))
    }

    @Test
    fun `XHS cover-matched ImageInfo scan isolates slide N from slide 1 and ignores static slides`() {
        class FakeStream(@Suppress("unused") val h265: String)
        class FakeImageInfo(
            @Suppress("unused") val urlDefault: String,
            @Suppress("unused") val stream: FakeStream? = null
        )
        class FakeNoteDetail(@Suppress("unused") val imageInfoList: List<FakeImageInfo>)

        val slide1Cover = "https://sns-webpic-qc.xhscdn.com/20261228/aaa/1040g008slide1token0001!nd_dft_wlteh_webp_3"
        val slide1Video = "https://sns-video-bd.xhscdn.com/stream/1/12/16/01eb2fbb_slide1_16.mp4?sign=1"
        val slide2Cover = "https://sns-webpic-qc.xhscdn.com/20261228/bbb/1040g008slide2token0002!nd_dft_wlteh_webp_3"
        val slide2Video = "https://sns-video-qc.xhscdn.com/stream/1/12/16/01eb2fbb_slide2_16.mp4?sign=2"
        val slide3StaticCover = "https://sns-webpic-qc.xhscdn.com/20261228/ccc/1040g008slide3static003!nd_dft_wlteh_webp_3"

        val note = FakeNoteDetail(
            listOf(
                FakeImageInfo(slide1Cover, FakeStream(slide1Video)),
                FakeImageInfo(slide2Cover, FakeStream(slide2Video)),
                FakeImageInfo(slide3StaticCover, null)
            )
        )

        val slide2Tokens = LivePhotoExtractor.extractXhsCoverTokens(slide2Cover)
        assertTrue("1040g008slide2token0002" in slide2Tokens)
        assertEquals(
            setOf(slide2Video),
            LivePhotoExtractor.findXhsImageInfoLivePhotoByCoverToken(listOf(note), slide2Tokens)
        )

        val slide3Tokens = LivePhotoExtractor.extractXhsCoverTokens(slide3StaticCover)
        assertTrue(
            LivePhotoExtractor.findXhsImageInfoLivePhotoByCoverToken(listOf(note), slide3Tokens).isEmpty()
        )

        // Empty tokens must NEVER leak slide 1
        assertTrue(
            LivePhotoExtractor.findXhsImageInfoLivePhotoByCoverToken(listOf(note), emptySet()).isEmpty()
        )
    }

    @Test
    fun `Douyin safe fallback MDL filter strictly enforces 10s window and complete mdlnodeconf`() {
        fun writeU64Le(buf: ByteArray, off: Int, value: Long) {
            for (i in 0 until 8) {
                buf[off + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
            }
        }
        fun writeConf(mdl: File, total: Long, cached: Long) {
            val conf = File(mdl.absolutePath.removeSuffix(".mdl") + ".mdlnodeconf")
            conf.writeBytes(ByteArray(0x48).apply {
                "ttmd".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
                writeU64Le(this, 0x10, total)
                writeU64Le(this, 0x38, cached)
                writeU64Le(this, 0x40, cached)
            })
        }
        val mp4Payload = ByteArray(32 * 1024).apply {
            this[3] = 24
            "ftypisom".toByteArray(Charsets.US_ASCII).copyInto(this, 4)
        }
        val dir = java.nio.file.Files.createTempDirectory("hh_dy_safe_fb_").toFile()
        try {
            val now = System.currentTimeMillis()
            val good = File(dir, "v0300fg1_good_h264_540p.mdl").apply {
                writeBytes(mp4Payload)
                setLastModified(now - 3_000L)
            }
            writeConf(good, mp4Payload.size.toLong(), mp4Payload.size.toLong())

            val stale = File(dir, "v0300fg1_stale_h264_540p.mdl").apply {
                writeBytes(mp4Payload)
                setLastModified(now - 15_000L)
            }
            writeConf(stale, mp4Payload.size.toLong(), mp4Payload.size.toLong())

            val partial = File(dir, "v0300fg1_partial_h264_540p.mdl").apply {
                writeBytes(mp4Payload)
                setLastModified(now - 1_000L)
            }
            writeConf(partial, 900_000L, mp4Payload.size.toLong())

            val noConf = File(dir, "v0300fg1_noconf_h264_540p.mdl").apply {
                writeBytes(mp4Payload)
                setLastModified(now - 1_000L)
            }

            val bvc2 = File(dir, "v0300fg1_bad_bytevc2_540p.mdl").apply {
                writeBytes(mp4Payload)
                setLastModified(now - 1_000L)
            }
            writeConf(bvc2, mp4Payload.size.toLong(), mp4Payload.size.toLong())

            val result = LivePhotoExtractor.filterDouyinSafeFallbackMdlFiles(
                snapshot = listOf(good, stale, partial, noConf, bvc2),
                wallNowMs = now
            )
            assertEquals(listOf(good), result)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `isCoolapkViewerActivity accepts PhotoViewV16Activity and excludes FeedDetailActivity`() {
        assertTrue(LivePhotoExtractor.isCoolapkViewerActivity("com.coolapk.market.view.photo.PhotoViewV16Activity"))
        assertTrue(LivePhotoExtractor.isCoolapkViewerActivity("com.coolapk.market.view.photo.PhotoPreviewActivity"))
        assertTrue(LivePhotoExtractor.isCoolapkViewerActivity("com.coolapk.market.view.photo.ImageViewerActivity"))
        assertFalse(LivePhotoExtractor.isCoolapkViewerActivity("com.coolapk.market.view.feed.FeedDetailActivity"))
        assertFalse(LivePhotoExtractor.isCoolapkViewerActivity("com.coolapk.market.view.main.MainActivity"))
    }

    @Test
    fun `fresco wrappers unwrap forwarding and fade drawables for animated stickers`() {
        open class BaseFakeDrawable : android.graphics.drawable.Drawable() {
            override fun draw(canvas: android.graphics.Canvas) {}
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }

        class FakeGifDrawable : BaseFakeDrawable()
        class FakeAnimatedDrawable2 : BaseFakeDrawable()
        class FakeStaticBitmapDrawable : BaseFakeDrawable()

        class FakeForwardingDrawable(private val inner: android.graphics.drawable.Drawable?) : BaseFakeDrawable() {
            override fun getCurrent(): android.graphics.drawable.Drawable = inner ?: this
        }

        class FakeFadeDrawable(private val mLayers: Array<android.graphics.drawable.Drawable?>) : BaseFakeDrawable()

        class FakeArrayDrawable(private val layers: List<android.graphics.drawable.Drawable?>) : BaseFakeDrawable() {
            @Suppress("unused")
            fun getNumberOfLayers(): Int = layers.size
            @Suppress("unused")
            fun getDrawable(index: Int): android.graphics.drawable.Drawable? = layers.getOrNull(index)
        }

        // Direct ForwardingDrawable -> FadeDrawable (mLayers[2]) -> GifDrawable
        val nestedGif = FakeForwardingDrawable(
            FakeFadeDrawable(arrayOf(FakeStaticBitmapDrawable(), null, FakeGifDrawable()))
        )
        assertTrue(LivePhotoExtractor.isConfirmedAnimatedGifDrawable(nestedGif))

        // ArrayDrawable API (getNumberOfLayers / getDrawable) -> AnimatedDrawable2
        val arrayAnim = FakeForwardingDrawable(
            FakeArrayDrawable(listOf(null, FakeStaticBitmapDrawable(), FakeAnimatedDrawable2()))
        )
        assertTrue(LivePhotoExtractor.isConfirmedAnimatedGifDrawable(arrayAnim))

        // Static image wrapped in Fresco hierarchy stays false
        val nestedStatic = FakeForwardingDrawable(
            FakeFadeDrawable(arrayOf(null, null, FakeStaticBitmapDrawable()))
        )
        assertFalse(LivePhotoExtractor.isConfirmedAnimatedGifDrawable(nestedStatic))

        // Cycle safety: self-referencing ForwardingDrawable terminates cleanly
        class CyclicDrawable : BaseFakeDrawable() {
            override fun getCurrent(): android.graphics.drawable.Drawable = this
        }
        assertFalse(LivePhotoExtractor.isConfirmedAnimatedGifDrawable(CyclicDrawable()))
    }

    @Test
    fun `Douyin comment context, sticker URI, small view and oversized player ratio guards work`() {
        assertTrue(LivePhotoExtractor.isDouyinCommentIdentifier("com.ss.android.ugc.aweme.comment.ui.CommentInputView"))
        assertTrue(LivePhotoExtractor.isDouyinCommentIdentifier("emoji_panel_container"))
        assertTrue(LivePhotoExtractor.isDouyinCommentIdentifier("sticker_bottom_sheet"))
        assertTrue(LivePhotoExtractor.isDouyinCommentIdentifier("cmt_reply_holder"))
        assertTrue(LivePhotoExtractor.isDouyinCommentIdentifier("emoticon_grid"))
        assertFalse(LivePhotoExtractor.isDouyinCommentIdentifier("com.ss.android.ugc.aweme.feed.widget.AssembleScaleView"))

        // 150x150dp sticker on 1080x2400 @ 3x screen -> small
        assertTrue(LivePhotoExtractor.isDouyinSmallView(450, 450, 3.0f, 1080, 2400))
        // Fullscreen feed photo -> not small
        assertFalse(LivePhotoExtractor.isDouyinSmallView(1080, 1440, 3.0f, 1080, 2400))

        // Sticker URIs
        assertTrue(LivePhotoExtractor.isDouyinStickerOrEmojiUri("https://p3-sign.douyinpic.com/tos-cn-i-p14lwwcsbr/abc123.image", false))
        assertTrue(LivePhotoExtractor.isDouyinStickerOrEmojiUri("https://cdn.example.com/emoji/smile.png", false))
        assertTrue(LivePhotoExtractor.isDouyinStickerOrEmojiUri("https://cdn.example.com/sticker/123.png", false))
        assertTrue(LivePhotoExtractor.isDouyinStickerOrEmojiUri("https://cdn.example.com/a.gif", false))
        assertTrue(LivePhotoExtractor.isDouyinStickerOrEmojiUri("https://cdn.example.com/a.webp", isSmallView = true))
        assertFalse(LivePhotoExtractor.isDouyinStickerOrEmojiUri("https://p3-sign.douyinpic.com/tos-cn-i-0813/photo.webp", isSmallView = false))

        // Oversized background feed player over small comment sticker (target < 25% screen AND playerArea > targetArea * 4)
        val screenArea = 1080L * 2400L
        val stickerArea = 300L * 300L // ~3.5% of screen
        assertTrue(LivePhotoExtractor.isPlayerAreaOversizedForTarget(stickerArea, screenArea, screenArea))
        // Same-size live photo player over fullscreen photo -> allowed
        val fullPhotoArea = 1080L * 1440L
        assertFalse(LivePhotoExtractor.isPlayerAreaOversizedForTarget(fullPhotoArea, screenArea, screenArea))
        // Modest player over small view (<= 4x) -> allowed
        assertFalse(LivePhotoExtractor.isPlayerAreaOversizedForTarget(stickerArea, stickerArea * 4L, screenArea))
    }

    @Test
    fun `isAudioOnlyUrl filters BGM and M4A while preserving playable MP4 URLs`() {
        assertTrue(LivePhotoExtractor.isAudioOnlyUrl("https://v3-dy-o.zjcdn.com/obj/tos/bgm_track.m4a?sign=1"))
        assertTrue(LivePhotoExtractor.isAudioOnlyUrl("https://sf3-cdn.douyin.com/obj/music/12345.mp3"))
        assertTrue(LivePhotoExtractor.isAudioOnlyUrl("https://v3-dy-o.zjcdn.com/audio/v0300fg10000"))
        assertTrue(LivePhotoExtractor.isAudioOnlyUrl("https://v3-dy-o.zjcdn.com/video/tos/abc?mime_type=audio_mp4"))
        assertFalse(LivePhotoExtractor.isAudioOnlyUrl("https://v3-dy-o.zjcdn.com/video/tos/v0300fg10000.mp4?mime_type=video_mp4"))

        assertFalse(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://v3-dy-o.zjcdn.com/video/tos/bgm_123.mp4"))
        assertFalse(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://v3-dy-o.zjcdn.com/audio/v0300fg10000.mp4"))
        assertTrue(LivePhotoExtractor.isLikelyLivePhotoVideoUrl("https://v3-dy-o.zjcdn.com/video/tos/v0300fg10000_540p.mp4?mime_type=video_mp4"))

        // Resolution ranking prefers 540p < 720p < unknown < 1080p
        assertEquals(0, LivePhotoExtractor.douyinResolutionDownloadRank("https://v3.zjcdn.com/live_540p.mp4"))
        assertEquals(1, LivePhotoExtractor.douyinResolutionDownloadRank("https://v3.zjcdn.com/live_720p.mp4"))
        assertEquals(2, LivePhotoExtractor.douyinResolutionDownloadRank("https://v3.zjcdn.com/live.mp4"))
        assertEquals(3, LivePhotoExtractor.douyinResolutionDownloadRank("https://v3.zjcdn.com/live_1080p.mp4"))
    }

    @Test
    fun `describeMetadataValidationFailure returns exact meta failure tags`() {
        fun insp(
            durationMs: Long = 2000L,
            width: Int = 1080,
            height: Int = 1920,
            rotationDeg: Int = 0,
            fps: Float = 30f
        ) = com.hyperhalo.core.MotionPhotoMuxer.Mp4Inspection(
            hasFtyp = true,
            hasMoov = true,
            hasMdat = true,
            hasVideoTrack = true,
            videoCodecFourcc = "avc1",
            isGalleryPlayableCodec = true,
            isFragmented = false,
            videoSampleCount = 60,
            validByteLength = 128_000L,
            isTruncated = false,
            durationMs = durationMs,
            videoWidth = width,
            videoHeight = height,
            rotationDeg = rotationDeg,
            videoFps = fps
        )

        assertNull(LivePhotoExtractor.describeMetadataValidationFailure(insp(), 1080, 1920))
        assertEquals("meta:dur=15200", LivePhotoExtractor.describeMetadataValidationFailure(insp(durationMs = 15_200L), 0, 0))
        assertEquals("meta:dim=5000x1080", LivePhotoExtractor.describeMetadataValidationFailure(insp(width = 5000, height = 1080), 0, 0))
        assertEquals("meta:fps=240", LivePhotoExtractor.describeMetadataValidationFailure(insp(fps = 240f), 0, 0))
        assertEquals(
            "meta:ar=1080x1920/1920x1080",
            LivePhotoExtractor.describeMetadataValidationFailure(insp(width = 1920, height = 1080, rotationDeg = 0), 1080, 1920)
        )
    }

    @Test
    fun `findDouyinCommentLivePhotoInObject binds matching CommentImageStruct and ignores ambiguous fallback`() {
        class FakeUrlModel(@Suppress("unused") val urlList: List<String>)
        class CommentImageLiveVideoStruct(
            @Suppress("unused") val a: String,
            @Suppress("unused") val b: List<String>
        )
        class CommentImageStruct(
            @Suppress("unused") val a: FakeUrlModel,
            @Suppress("unused") val g: CommentImageLiveVideoStruct?
        )

        val tok1 = "tos-cn-i-0813/cmtcover111111111"
        val vid1 = "v0300fg10000cmt11111111111111"
        val url1 = "https://v3-dy-o.zjcdn.com/video/tos/${vid1}_540p.mp4"
        val tok2 = "tos-cn-i-0813/cmtcover222222222"
        val vid2 = "v0300fg10000cmt22222222222222"
        val url2 = "https://v3-dy-o.zjcdn.com/video/tos/${vid2}_540p.mp4"

        val c1 = CommentImageStruct(FakeUrlModel(listOf("https://p3-sign.douyinpic.com/$tok1.image")), CommentImageLiveVideoStruct(vid1, listOf(url1)))
        val c2 = CommentImageStruct(FakeUrlModel(listOf("https://p3-sign.douyinpic.com/$tok2.image")), CommentImageLiveVideoStruct(vid2, listOf(url2)))

        val matched = LivePhotoExtractor.findDouyinCommentLivePhotoInObject(
            roots = listOf(listOf(c1, c2)),
            ownCoverTokens = LivePhotoExtractor.extractDouyinCoverTokens("https://p3-sign.douyinpic.com/$tok2.image")
        )
        assertNotNull(matched)
        assertTrue(matched!!.exactTokenMatch)
        assertTrue(vid2 in matched.vids)
        assertTrue(matched.playableUrls.any { it.first == url2 })
        assertFalse(vid1 in matched.vids)

        val ambiguous = LivePhotoExtractor.findDouyinCommentLivePhotoInObject(
            roots = listOf(listOf(c1, c2)),
            ownCoverTokens = emptySet()
        )
        assertNull(ambiguous)
    }

    @Test
    fun `isNearlyUniformPixels rejects solid black white gray transparent and 99pct flat placeholders`() {
        // Empty
        assertTrue(LivePhotoExtractor.isNearlyUniformPixels(IntArray(0)))

        // Solid black, white, gray, and Douyin dark placeholder
        assertTrue(LivePhotoExtractor.isNearlyUniformPixels(IntArray(144) { 0xFF000000.toInt() }))
        assertTrue(LivePhotoExtractor.isNearlyUniformPixels(IntArray(144) { 0xFFFFFFFF.toInt() }))
        assertTrue(LivePhotoExtractor.isNearlyUniformPixels(IntArray(144) { 0xFF808080.toInt() }))
        assertTrue(LivePhotoExtractor.isNearlyUniformPixels(IntArray(144) { 0xFF161823.toInt() }))

        // Near-uniform gray within ±12 channel tolerance
        val jitteredGray = IntArray(144) { idx ->
            val v = 0x80 + (idx % 5) - 2
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        assertTrue(LivePhotoExtractor.isNearlyUniformPixels(jitteredGray))

        // Mostly transparent (alpha <= 16)
        assertTrue(LivePhotoExtractor.isNearlyUniformPixels(IntArray(144) { 0x00FFFFFF }))
        assertTrue(LivePhotoExtractor.isNearlyUniformPixels(IntArray(144) { 0x08000000 }))

        // 99% flat white with 1 stray dark pixel -> rejected as uniform (> 98%)
        val almostWhite = IntArray(100) { 0xFFFFFFFF.toInt() }
        almostWhite[0] = 0xFF000000.toInt()
        assertTrue(LivePhotoExtractor.isNearlyUniformPixels(almostWhite))

        // 95% white with 5% subject -> accepted (<= 98%)
        val minimalReal = IntArray(100) { if (it < 5) 0xFF103050.toInt() else 0xFFFFFFFF.toInt() }
        assertFalse(LivePhotoExtractor.isNearlyUniformPixels(minimalReal))

        // Textured gradient image -> accepted
        val textured = IntArray(144) { idx ->
            val r = (idx * 7) and 0xFF
            val g = (idx * 13) and 0xFF
            val b = (idx * 19) and 0xFF
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        assertFalse(LivePhotoExtractor.isNearlyUniformPixels(textured))
    }

    @Test
    fun `selectFirstValidCover skips uniform placeholder and returns winning covSrc`() {
        fun fakeJpeg(size: Int, marker: Byte): ByteArray = ByteArray(size) { marker }.apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte()
            this[3] = 0xE0.toByte()
        }

        val placeholderBytes = fakeJpeg(6431, 0x11)
        val realBytes = fakeJpeg(48_000, 0x55)

        val resolved = LivePhotoExtractor.selectFirstValidCover(
            candidates = listOf(
                LivePhotoExtractor.CoverCandidate("ownBytes") { placeholderBytes },
                LivePhotoExtractor.CoverCandidate("ownBmp") { null },
                LivePhotoExtractor.CoverCandidate("kf") { realBytes },
                LivePhotoExtractor.CoverCandidate("draw") { fakeJpeg(23_104, 0x33) }
            ),
            isUniformJpeg = { it === placeholderBytes }
        )
        assertNotNull(resolved)
        assertEquals("kf", resolved!!.source)
        assertTrue(resolved.bytes === realBytes)

        // All uniform / missing -> null
        val none = LivePhotoExtractor.selectFirstValidCover(
            candidates = listOf(
                LivePhotoExtractor.CoverCandidate("ownBytes") { placeholderBytes },
                LivePhotoExtractor.CoverCandidate("cand") { fakeJpeg(1024, 0x22) } // too small
            ),
            isUniformJpeg = { it === placeholderBytes }
        )
        assertNull(none)
    }

    @Test
    fun `normalizeCoolapkLivePicKey unifies scheme thumbnail suffix and mp4 dynamic urls`() {
        val base = "coolapk.com/feed/2026/1225/20/26386257_0d1fd6ca_1363_1361_515-livepic@1120x2436.jpg"
        assertEquals(
            "image.$base",
            LivePhotoExtractor.normalizeCoolapkLivePicKey("http://image.$base")
        )
        assertEquals(
            "image.$base",
            LivePhotoExtractor.normalizeCoolapkLivePicKey("https://image.$base")
        )
        assertEquals(
            "image.$base",
            LivePhotoExtractor.normalizeCoolapkLivePicKey("http://image.$base.s.jpg")
        )
        assertEquals(
            "image.$base",
            LivePhotoExtractor.normalizeCoolapkLivePicKey("https://image.$base.m.webp?from=feed")
        )
        assertEquals(
            "image.$base",
            LivePhotoExtractor.normalizeCoolapkLivePicKey("http://image.$base.mp4?t=1798397177&sign=d7eabf85")
        )
        assertEquals(1120 to 2436, LivePhotoExtractor.parseCoolapkLivePicDimensions("http://image.$base"))
        assertTrue(LivePhotoExtractor.isCoolapkLivePicStaticUrl("http://image.$base.s.jpg"))
        assertFalse(LivePhotoExtractor.isCoolapkLivePicStaticUrl("http://image.$base.mp4?t=1"))
    }

    @Test
    fun `findDouyinCommentLivePhotoInObject works with obfuscated field names`() {
        class ObfUrlModel(@Suppress("unused") val z: List<String>)
        class CommentImageLiveVideoStruct(
            @Suppress("unused") val xVid: String,
            @Suppress("unused") val yUrls: List<String>
        )
        class CommentImageStruct(
            @Suppress("unused") val img: ObfUrlModel,
            @Suppress("unused") val renamedLive: CommentImageLiveVideoStruct?
        )

        val tok = "tos-cn-i-0813/obfcmtcover99999999"
        val vid = "v0300fg10000obfcmt999999999999"
        val url = "https://v3-dy-o.zjcdn.com/video/tos/${vid}_540p.mp4"
        val c = CommentImageStruct(
            img = ObfUrlModel(listOf("https://p3-sign.douyinpic.com/$tok.webp")),
            renamedLive = CommentImageLiveVideoStruct(vid, listOf(url))
        )
        // Confirmed sticker check must NOT reject comment .webp thumbnails!
        assertFalse(LivePhotoExtractor.isConfirmedDouyinStickerOrEmojiUri("https://p3-sign.douyinpic.com/$tok.webp"))
        assertTrue(LivePhotoExtractor.isConfirmedDouyinStickerOrEmojiUri("https://p3-sign.douyinpic.com/emoji/smile.webp"))
        assertTrue(LivePhotoExtractor.isConfirmedDouyinStickerOrEmojiUri("https://p3-sign.douyinpic.com/cmt.gif"))

        val matched = LivePhotoExtractor.findDouyinCommentLivePhotoInObject(
            roots = listOf(c),
            ownCoverTokens = LivePhotoExtractor.extractDouyinCoverTokens("https://p3-sign.douyinpic.com/$tok.webp"),
            requireExactToken = true
        )
        assertNotNull(matched)
        assertTrue(matched!!.exactTokenMatch)
        assertTrue(vid in matched.vids)
        assertTrue(matched.playableUrls.any { it.first == url })
    }

    @Test
    fun `findDouyinImageUrlStructInObject with requireExactToken isolates slide N in multi-image list`() {
        class VideoUrlModel(
            @Suppress("unused") val uri: String,
            @Suppress("unused") val urlList: List<String>,
            @Suppress("unused") val codecType: Int = 0
        )
        class FakeVideo(@Suppress("unused") val playAddr: VideoUrlModel)
        class ImageUrlStruct(
            @Suppress("unused") val uri: String,
            @Suppress("unused") val urlList: List<String>,
            @Suppress("unused") val video: FakeVideo?
        )

        val tok1 = "tos-cn-i-0813/slide111111111111"
        val tok2 = "tos-cn-i-0813/slide222222222222"
        val vid1 = "v0300fg10000sld111111111111111"
        val vid2 = "v0300fg10000sld222222222222222"
        val url1 = "https://v3-dy-o.zjcdn.com/video/tos/${vid1}_h264_540p.mp4"
        val url2 = "https://v3-dy-o.zjcdn.com/video/tos/${vid2}_h264_540p.mp4"

        val s1 = ImageUrlStruct(tok1, listOf("https://p3-sign.douyinpic.com/$tok1.image"), FakeVideo(VideoUrlModel(vid1, listOf(url1))))
        val s2 = ImageUrlStruct(tok2, listOf("https://p3-sign.douyinpic.com/$tok2.image"), FakeVideo(VideoUrlModel(vid2, listOf(url2))))

        val exact = LivePhotoExtractor.findDouyinImageUrlStructInObject(
            roots = listOf(listOf(s1, s2)),
            ownCoverTokens = LivePhotoExtractor.extractDouyinCoverTokens("https://p3-sign.douyinpic.com/$tok2.image"),
            requireExactToken = true
        )
        assertNotNull(exact)
        assertTrue(exact!!.exactTokenMatch)
        assertTrue(vid2 in exact.vids)
        assertFalse(vid1 in exact.vids)

        val miss = LivePhotoExtractor.findDouyinImageUrlStructInObject(
            roots = listOf(listOf(s1, s2)),
            ownCoverTokens = LivePhotoExtractor.extractDouyinCoverTokens("https://p3-sign.douyinpic.com/tos-cn-i-0813/static9999999999.image"),
            requireExactToken = true
        )
        assertNull(miss)
    }

    @Test
    fun `exact bound duration allows 12_2s Douyin photo note while rejecting 16_2s BGM`() {
        fun insp(durationMs: Long) = com.hyperhalo.core.MotionPhotoMuxer.Mp4Inspection(
            hasFtyp = true,
            hasMoov = true,
            hasMdat = true,
            hasVideoTrack = true,
            videoCodecFourcc = "avc1",
            isGalleryPlayableCodec = true,
            isFragmented = false,
            videoSampleCount = 60,
            validByteLength = 128_000L,
            isTruncated = false,
            durationMs = durationMs,
            videoWidth = 1080,
            videoHeight = 1920,
            rotationDeg = 0,
            videoFps = 30f
        )

        // Default heuristic cap stays 12_000ms
        assertEquals("meta:dur=12233", LivePhotoExtractor.describeMetadataValidationFailure(insp(12_233L), 0, 0))
        // Exact-bound allows up to 15_000ms
        assertNull(LivePhotoExtractor.describeMetadataValidationFailure(insp(12_233L), 0, 0, maxDurationMs = 15_000L))
        // 16.2s BGM is still rejected even when exact-bound
        assertEquals("meta:dur=16200", LivePhotoExtractor.describeMetadataValidationFailure(insp(16_200L), 0, 0, maxDurationMs = 15_000L))
    }

    @Test
    fun `findXhsImageInfoLivePhotoByCoverToken matches exact cover token while skipping unrelated slides`() {
        class FakeImageInfo(
            @Suppress("unused") val urlDefault: String,
            @Suppress("unused") val livePhotoUrl: String
        )
        val i1 = FakeImageInfo(
            "https://sns-webpic-qc.xhscdn.com/spectrum/1040g00831aaaaaaaaaaaa!nd_dft",
            "https://sns-video-bd.xhscdn.com/stream/1/12/16/01eb1111111111111111111111_16.mp4"
        )
        val i2 = FakeImageInfo(
            "https://sns-webpic-qc.xhscdn.com/spectrum/1040g00831bbbbbbbbbbbb!nd_dft",
            "https://sns-video-bd.xhscdn.com/stream/1/12/16/01eb2222222222222222222222_16.mp4"
        )
        val tokens = LivePhotoExtractor.extractXhsCoverTokens("https://sns-webpic-qc.xhscdn.com/spectrum/1040g00831bbbbbbbbbbbb!nd_prev")
        val urls = LivePhotoExtractor.findXhsImageInfoLivePhotoByCoverToken(listOf(listOf(i1, i2)), tokens)
        assertEquals(1, urls.size)
        assertTrue(urls.first().contains("01eb2222222222222222222222"))
    }

    @Test
    fun `WeChat Moments SNS stem stripping and local path acceptance cover non-_lp files`() {
        assertEquals("9876543210abc", LivePhotoExtractor.extractWeChatFileStem("/data/user/0/com.tencent.mm/MicroMsg/abcd/sns/12/34/snst_9876543210abc"))
        assertEquals("9876543210abc", LivePhotoExtractor.extractWeChatFileStem("/data/user/0/com.tencent.mm/MicroMsg/abcd/sns/12/34/snsb_9876543210abc"))
        assertEquals("9876543210abc", LivePhotoExtractor.extractWeChatFileStem("/data/user/0/com.tencent.mm/MicroMsg/abcd/sns/12/34/snslp_9876543210abc"))
        assertEquals("9876543210abc", LivePhotoExtractor.extractWeChatFileStem("/data/user/0/com.tencent.mm/MicroMsg/abcd/sns/12/34/sight_9876543210abc.mp4"))
        assertTrue(LivePhotoExtractor.isLocalLivePhotoCachePath("/data/user/0/com.tencent.mm/MicroMsg/abcd/sns/12/34/snslp_9876543210abc"))
        assertTrue(LivePhotoExtractor.isLocalLivePhotoCachePath("/data/user/0/com.tencent.mm/MicroMsg/abcd/sns/12/34/sight_9876543210abc"))
    }

    @Test
    fun `shouldUpgradeCoverForMp4 flags low-res preview thumbnails paired with HD video`() {
        assertTrue(LivePhotoExtractor.shouldUpgradeCoverForMp4(coverLongSide = 480, mp4LongSide = 1440))
        assertTrue(LivePhotoExtractor.shouldUpgradeCoverForMp4(coverLongSide = 600, mp4LongSide = 1080))
        assertFalse(LivePhotoExtractor.shouldUpgradeCoverForMp4(coverLongSide = 1280, mp4LongSide = 1440))
        assertFalse(LivePhotoExtractor.shouldUpgradeCoverForMp4(coverLongSide = 480, mp4LongSide = 640))
    }

    @Test
    fun `findDouyinCommentLiveVideoField recognizes CommentVideoStruct and Video fields`() {
        class CommentVideoStruct(@Suppress("unused") val url: String)
        class CommentImageWithVideo(@Suppress("unused") val media: CommentVideoStruct)
        val vid = CommentVideoStruct("https://v.douyinvod.com/video/tos/test.mp4")
        val found = LivePhotoExtractor.findDouyinCommentLiveVideoField(CommentImageWithVideo(vid))
        assertTrue(found === vid)
    }

    @Test
    fun `findXhsImageInfoLivePhotoByCoverToken matches nested ImageScene cover URLs`() {
        class ImageScene(@Suppress("unused") val url: String)
        class FakeNestedImageInfo(
            @Suppress("unused") val infoList: List<ImageScene>,
            @Suppress("unused") val livePhotoUrl: String
        )
        val nested = FakeNestedImageInfo(
            infoList = listOf(ImageScene("https://sns-webpic-qc.xhscdn.com/spectrum/1040g00831nestedtok123!nd_dft")),
            livePhotoUrl = "https://sns-video-qc.xhscdn.com/stream/1/12/16/01eb9999999999999999999999_16.mp4"
        )
        val tokens = LivePhotoExtractor.extractXhsCoverTokens("https://sns-webpic-qc.xhscdn.com/spectrum/1040g00831nestedtok123!nd_prev")
        val urls = LivePhotoExtractor.findXhsImageInfoLivePhotoByCoverToken(listOf(listOf(nested)), tokens)
        assertEquals(1, urls.size)
        assertTrue(urls.first().contains("01eb9999999999999999999999"))
    }
}
