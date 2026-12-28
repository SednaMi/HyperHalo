package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

class XMediaExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun buildBox(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        val out = ByteArray(size)
        out[0] = ((size ushr 24) and 0xFF).toByte()
        out[1] = ((size ushr 16) and 0xFF).toByte()
        out[2] = ((size ushr 8) and 0xFF).toByte()
        out[3] = (size and 0xFF).toByte()
        type.toByteArray(Charsets.US_ASCII).copyInto(out, destinationOffset = 4)
        payload.copyInto(out, destinationOffset = 8)
        return out
    }

    private fun buildPlayableTweetVideoMp4(minSizeBytes: Int = 5 * 1024): ByteArray {
        val ftyp = buildBox("ftyp", "iso5\u0000\u0000\u0000\u0001iso5avc1mp41".toByteArray(Charsets.US_ASCII))
        // hdlr FullBox: version(1)+flags(3)+pre_defined(4)+"vide"(4)+reserved(12)
        val hdlrPayload = ByteArray(24).apply {
            "vide".toByteArray(Charsets.US_ASCII).copyInto(this, destinationOffset = 8)
        }
        val hdlr = buildBox("hdlr", hdlrPayload)
        val avc1 = buildBox("avc1", ByteArray(24))
        // stsd FullBox: version(1)+flags(3)+entry_count(4=1) + SampleEntry
        val stsdHeader = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1)
        val stsd = buildBox("stsd", stsdHeader + avc1)
        // stsz FullBox: version(1)+flags(3)+sample_size(4=0)+sample_count(4=12)
        val stsz = buildBox("stsz", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 12))
        val stbl = buildBox("stbl", stsd + stsz)
        val minf = buildBox("minf", stbl)
        val mdia = buildBox("mdia", hdlr + minf)
        val trak = buildBox("trak", mdia)
        val moov = buildBox("moov", trak)
        val mdatPayloadSize = maxOf(2560, minSizeBytes - ftyp.size - moov.size - 8)
        val mdat = buildBox("mdat", ByteArray(mdatPayloadSize) { 0x5A })
        return ftyp + moov + mdat
    }

    @Test
    fun `package and view class classifiers match X 12_53 architecture`() {
        assertTrue(XMediaExtractor.isSupportedPackage("com.twitter.android"))
        assertFalse(XMediaExtractor.isSupportedPackage("com.ss.android.ugc.aweme"))

        assertTrue(XMediaExtractor.isXVideoOutputClassName("com.x.media.playback.videooutput.AsyncSurfaceTextureView"))
        assertTrue(XMediaExtractor.isXVideoOutputClassName("com.x.media.playback.videooutput.VideoOutputSurfaceView"))
        assertTrue(XMediaExtractor.isXVideoOutputClassName("com.x.media.playback.videooutput.VideoOutputSurfaceHost"))
        assertTrue(XMediaExtractor.isXVideoOutputClassName("androidx.media3.ui.PlayerView"))
        assertFalse(XMediaExtractor.isXVideoOutputClassName("android.widget.FrameLayout"))

        assertTrue(XMediaExtractor.isComposeHostClassName("androidx.compose.ui.platform.ComposeView"))
        assertTrue(XMediaExtractor.isComposeHostClassName("androidx.compose.ui.platform.AndroidComposeView"))
        assertFalse(XMediaExtractor.isComposeHostClassName("android.widget.ImageView"))
    }

    @Test
    fun `sha256Hex and resolveCoil3DiskCacheFile match real-device X Coil 3 cache layout`() {
        val realUrl = "https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=900x900"
        val expectedHash = "11b211d1151e70c6bd6aede8adbe3a196c1e2d4d782f0b77e28595912b6373f9"
        assertEquals(expectedHash, XMediaExtractor.sha256Hex(realUrl))

        val cacheDir = tempFolder.newFolder("x_cache")
        val imageCache = File(cacheDir, "image_cache").apply { mkdirs() }
        val entry = File(imageCache, "$expectedHash.1")
        entry.writeBytes(ByteArray(2048) { 0x11 })

        val resolved = XMediaExtractor.resolveCoil3DiskCacheFile(cacheDir, realUrl)
        assertNotNull(resolved)
        assertEquals(entry.absolutePath, resolved?.absolutePath)

        // Too-small (<512B) or missing file returns null
        val tinyUrl = "https://pbs.twimg.com/media/TinyId?format=jpg&name=small"
        File(imageCache, "${XMediaExtractor.sha256Hex(tinyUrl)}.1").writeBytes(ByteArray(128))
        assertNull(XMediaExtractor.resolveCoil3DiskCacheFile(cacheDir, tinyUrl))
        assertNull(XMediaExtractor.resolveCoil3DiskCacheFile(cacheDir, "https://pbs.twimg.com/media/Missing?format=jpg&name=orig"))
    }

    @Test
    fun `isTweetVideoGifUrl strictly accepts tweet_video mp4 and rejects normal X videos`() {
        assertTrue(XMediaExtractor.isTweetVideoGifUrl("https://video.twimg.com/tweet_video/HacthP1aAAA7TKy.mp4"))
        assertTrue(XMediaExtractor.isTweetVideoGifUrl("https://video.twimg.com/tweet_video/HacXHzbbMAASp97.mp4?tag=1"))

        assertFalse(XMediaExtractor.isTweetVideoGifUrl("https://video.twimg.com/amplify_video/123456/vid/avc1/720x720/abc.mp4"))
        assertFalse(XMediaExtractor.isTweetVideoGifUrl("https://video.twimg.com/ext_tw_video/987654/pu/vid/720x1280/xyz.mp4"))
        assertFalse(XMediaExtractor.isTweetVideoGifUrl("https://video.twimg.com/tweet_video/HacthP1aAAA7TKy.m3u8"))
        assertFalse(XMediaExtractor.isTweetVideoGifUrl("https://video.twimg.com/tweet_video/HacthP1aAAA7TKy.m4s"))
        assertFalse(XMediaExtractor.isTweetVideoGifUrl("https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=orig"))
        assertFalse(XMediaExtractor.isTweetVideoGifUrl(""))
    }

    @Test
    fun `deriveTweetVideoUrlFromThumb maps paused GIF thumbnails to tweet_video mp4`() {
        assertEquals(
            "https://video.twimg.com/tweet_video/HYfzSNSaoAAFuCq.mp4",
            XMediaExtractor.deriveTweetVideoUrlFromThumb("https://pbs.twimg.com/tweet_video_thumb/HYfzSNSaoAAFuCq.jpg")
        )
        assertEquals(
            "https://video.twimg.com/tweet_video/HYfzSNSaoAAFuCq.mp4",
            XMediaExtractor.deriveTweetVideoUrlFromThumb("https://pbs.twimg.com/tweet_video_thumb/HYfzSNSaoAAFuCq?format=jpg&name=small")
        )
        assertNull(XMediaExtractor.deriveTweetVideoUrlFromThumb("https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=900x900"))
        assertNull(XMediaExtractor.deriveTweetVideoUrlFromThumb(""))
    }

    @Test
    fun `isPbsImageUrl isLowResPbsVariant and buildPbsOriginalUpgradeUrls prioritize name=orig`() {
        val url900 = "https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=900x900"
        val urlSmall = "https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=png&name=small"
        val urlLegacy = "https://pbs.twimg.com/media/HadWe_cbUAARDHe.jpg:small"

        assertTrue(XMediaExtractor.isPbsImageUrl(url900))
        assertTrue(XMediaExtractor.isPbsImageUrl(urlSmall))
        assertTrue(XMediaExtractor.isPbsImageUrl(urlLegacy))
        assertFalse(XMediaExtractor.isPbsImageUrl("https://pbs.twimg.com/profile_images/12345/avatar.jpg"))
        assertFalse(XMediaExtractor.isPbsImageUrl("https://pbs.twimg.com/tweet_video_thumb/HYfzSNSaoAAFuCq.jpg"))
        assertFalse(XMediaExtractor.isPbsImageUrl("https://pbs.twimg.com/emoji/v2/72x72/1f602.png"))

        assertFalse(XMediaExtractor.isLowResPbsVariant(url900))
        assertTrue(XMediaExtractor.isLowResPbsVariant(urlSmall))
        assertTrue(XMediaExtractor.isLowResPbsVariant(urlLegacy))

        val upgradesPng = XMediaExtractor.buildPbsOriginalUpgradeUrls(urlSmall)
        assertEquals("https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=png&name=orig", upgradesPng.first())
        assertTrue(urlSmall in upgradesPng)

        val upgradesLegacy = XMediaExtractor.buildPbsOriginalUpgradeUrls(urlLegacy)
        assertEquals("https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=orig", upgradesLegacy.first())
        assertTrue("https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=large" in upgradesLegacy)
    }

    @Test
    fun `parseExoMetadataContentLength parses real-device Media3 exo_len BLOBs`() {
        fun buildExoMeta(lenValue: Long): ByteArray {
            val baos = ByteArrayOutputStream()
            // 1 entry count + short prefix + "exo_len" + 4-byte length(8) + 8-byte BE int64
            baos.write(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x00, 0x07))
            baos.write("exo_len".toByteArray(Charsets.US_ASCII))
            baos.write(byteArrayOf(0x00, 0x00, 0x00, 0x08))
            baos.write(ByteBuffer.allocate(8).putLong(lenValue).array())
            return baos.toByteArray()
        }

        // Exact sizes observed on device (0x0004642d = 287789, 0x0000868a = 34442)
        assertEquals(287789L, XMediaExtractor.parseExoMetadataContentLength(buildExoMeta(287789L)))
        assertEquals(34442L, XMediaExtractor.parseExoMetadataContentLength(buildExoMeta(34442L)))
        assertEquals(-1L, XMediaExtractor.parseExoMetadataContentLength(null))
        assertEquals(-1L, XMediaExtractor.parseExoMetadataContentLength(ByteArray(8)))
        assertEquals(-1L, XMediaExtractor.parseExoMetadataContentLength("not_exo_metadata_blob".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun `discoverVideoCacheDirsWithUid and findExoCacheFileForId locate complete v3_exo MP4 and reject truncated files`() {
        val cacheDir = tempFolder.newFolder("x_app_cache")
        val userVideoCache = File(cacheDir, "1247488022746247169/video-cache").apply { mkdirs() }
        val uid = "1f7c6d2a46e7b81d"
        File(userVideoCache, "$uid.uid").writeBytes(ByteArray(0))

        val discovered = XMediaExtractor.discoverVideoCacheDirsWithUid(cacheDir)
        assertEquals(1, discovered.size)
        assertEquals(uid, discovered[0].second)
        assertEquals(userVideoCache.absolutePath, discovered[0].first.absolutePath)

        val bucket5 = File(userVideoCache, "5").apply { mkdirs() }
        val mp4Bytes = buildPlayableTweetVideoMp4(minSizeBytes = 6 * 1024)
        val exoFile = File(bucket5, "13911.0.1798304143770.v3.exo")
        exoFile.writeBytes(mp4Bytes)

        // Exact expectedLen succeeds
        val found = XMediaExtractor.findExoCacheFileForId(userVideoCache, 13911L, expectedLen = mp4Bytes.size.toLong())
        assertNotNull(found)
        assertEquals(exoFile.absolutePath, found?.absolutePath)

        // Truncated (expectedLen larger than file) is rejected
        val truncated = XMediaExtractor.findExoCacheFileForId(userVideoCache, 13911L, expectedLen = mp4Bytes.size.toLong() + 1024L)
        assertNull(truncated)

        // Non-MP4 garbage in another bucket is rejected
        val bucket2 = File(userVideoCache, "2").apply { mkdirs() }
        File(bucket2, "99999.0.1798304143771.v3.exo").writeBytes(ByteArray(8 * 1024) { 0x33 })
        assertNull(XMediaExtractor.findExoCacheFileForId(userVideoCache, 99999L))
    }

    @Test
    fun `parseImageOrGifBytes distinguishes GIF89a static JPEG and rejects unsupported ftypvvic`() {
        val gifBytes = "GIF89a\u0020\u0000\u0020\u0000\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        val gifRes = XMediaExtractor.parseImageOrGifBytes(gifBytes, "x-coil")
        assertTrue(gifRes is XMediaExtractor.XMediaResult.Gif)

        val jpgBytes = ByteArray(64).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte()
            this[3] = 0xE0.toByte()
        }
        val imgRes = XMediaExtractor.parseImageOrGifBytes(jpgBytes, "x-coil")
        assertTrue(imgRes is XMediaExtractor.XMediaResult.Image)
        assertEquals("jpg", (imgRes as XMediaExtractor.XMediaResult.Image).ext)

        val vvcBytes = hexToBytes("000000186674797076766963000000006d69663176766963000000206d657461")
        assertNull(XMediaExtractor.parseImageOrGifBytes(vvcBytes, "x-coil"))
    }

    @Test
    fun `buildUniformFrameSchedule preserves total timing when downsampling high-fps GIF MP4`() {
        val exact = XMediaExtractor.buildUniformFrameSchedule(totalFrames = 10, maxFrames = 32, perFrameMs = 40)
        assertEquals(10, exact.size)
        assertEquals(400, exact.sumOf { it.second })

        val sampled = XMediaExtractor.buildUniformFrameSchedule(totalFrames = 96, maxFrames = 32, perFrameMs = 33)
        assertEquals(32, sampled.size)
        assertEquals(0, sampled.first().first)
        assertTrue(sampled.last().first < 96)
        // Total duration preserved (~96 * 33 = 3168ms)
        assertEquals(96 * 33, sampled.sumOf { it.second })

        assertTrue(XMediaExtractor.buildUniformFrameSchedule(0, 32, 40).isEmpty())
    }

    @Test
    fun `scanObjectForXMedia extracts obfuscated tweet_video thumb and pbs image URLs`() {
        class ObfMediaItem(val a: String, val b: String)
        class ObfHolder(val x: List<Any>, val y: String)

        val graph = ObfHolder(
            x = listOf(
                ObfMediaItem(
                    a = "https://video.twimg.com/tweet_video/HacthP1aAAA7TKy.mp4",
                    b = "https://pbs.twimg.com/tweet_video_thumb/HYfzSNSaoAAFuCq.jpg"
                ),
                ObfMediaItem(
                    a = "https://video.twimg.com/amplify_video/111/vid/720x720/nope.mp4",
                    b = "https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=900x900"
                )
            ),
            y = "https://pbs.twimg.com/profile_images/999/avatar.jpg"
        )

        val hints = XMediaExtractor.scanObjectForXMedia(graph, maxDepth = 5)
        assertEquals(listOf("https://video.twimg.com/tweet_video/HacthP1aAAA7TKy.mp4"), hints.tweetVideoUrls)
        assertEquals(listOf("https://pbs.twimg.com/tweet_video_thumb/HYfzSNSaoAAFuCq.jpg"), hints.thumbUrls)
        assertEquals(listOf("https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=900x900"), hints.imageUrls)
    }

    @Test
    fun `R8-minified Compose Placeable size position Rect isPlaced and MutableVector helpers work without field names`() {
        // R8-minified Placeable subclass: fields renamed a, b, c, d, e
        open class ObfPlaceable(
            val a: Int,   // width
            val b: Int,   // height
            val c: Long,  // measuredSize = (width << 32) | height
            val d: Long   // constraints
        )
        class ObfCoordinator(
            w: Int,
            h: Int,
            val e: Long   // packed IntOffset position = (x << 32) | (y & 0xFFFFFFFF)
        ) : ObfPlaceable(
            a = w,
            b = h,
            c = (w.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL),
            d = 0x7FFF_0000_7FFF_0000L
        )

        val coord = ObfCoordinator(
            w = 1080,
            h = 720,
            e = (24L shl 32) or (480L and 0xFFFFFFFFL)
        )
        assertEquals(1080 to 720, XMediaExtractor.readCoordinatorSize(coord))
        val packedSize = (1080L shl 32) or (720L and 0xFFFFFFFFL)
        assertEquals(24f to 480f, XMediaExtractor.readCoordinatorPosition(coord, packedSize))

        // R8-minified Compose Rect with 4 float fields
        class ObfRect(val a: Float, val b: Float, val c: Float, val d: Float)
        // Note: on local JVM Android RectF constructor is mocked/default, so just verify non-null
        // return for valid bounds and null for inverted bounds.
        assertNotNull(XMediaExtractor.extractComposeRect(ObfRect(10f, 20f, 500f, 400f)))
        assertNull(XMediaExtractor.extractComposeRect(ObfRect(500f, 20f, 10f, 400f)))

        // isPlaced filter
        class UnplacedNode {
            @Suppress("unused")
            fun isPlaced(): Boolean = false
        }
        class PlacedNode {
            @Suppress("unused")
            fun isPlaced(): Boolean = true
        }
        assertFalse(XMediaExtractor.isLayoutNodePlaced(UnplacedNode()))
        assertTrue(XMediaExtractor.isLayoutNodePlaced(PlacedNode()))

        // MutableVector with multiple unrelated Int fields must NOT truncate using wrong Int field!
        class ObfMutableVectorWithExtraInts(
            val a: Int,        // unrelated mutation counter = 0
            val b: Array<Any?>,
            val c: Int         // actual size = 2
        )
        val vec = ObfMutableVectorWithExtraInts(
            a = 0,
            b = arrayOf("n1", "n2", null, null),
            c = 2
        )
        assertEquals(listOf("n1", "n2"), XMediaExtractor.extractListFromComposeCollection(vec))
    }

    @Test
    fun `scanObjectForXMedia with checkDiskFiles false performs zero File stat calls`() {
        class NoStatFile(path: String) : File(path) {
            override fun isFile(): Boolean {
                throw AssertionError("File.isFile() must not be called when checkDiskFiles=false")
            }
            override fun length(): Long {
                throw AssertionError("File.length() must not be called when checkDiskFiles=false")
            }
            override fun exists(): Boolean {
                throw AssertionError("File.exists() must not be called when checkDiskFiles=false")
            }
        }
        class Holder(
            val cacheFile: File,
            val cachePath: String,
            val pbsUrl: String
        )

        val holder = Holder(
            cacheFile = NoStatFile("/data/data/com.twitter.android/cache/image_cache/deadbeef.1"),
            cachePath = "/data/data/com.twitter.android/cache/image_cache/cafebabe.1",
            pbsUrl = "https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=900x900"
        )

        val hints = XMediaExtractor.scanObjectForXMedia(holder, maxDepth = 3, checkDiskFiles = false)
        assertTrue(hints.hasAny)
        assertEquals(listOf("https://pbs.twimg.com/media/HadWe_cbUAARDHe?format=jpg&name=900x900"), hints.imageUrls)
        assertEquals(2, hints.files.size)
    }

    @Test
    fun `X 12_53 R8 SemanticsOwner SemanticsNode Rect LayoutNode NodeChain ModifierNode hit-test extracts pbs URL`() {
        // Exact X 12.53 R8 shape:
        // Rect: 4 float fields a,b,c,d
        class R8Rect(val a: Float, val b: Float, val c: Float, val d: Float)

        // Coil painter payload inside an attached Modifier.Node
        class FakeCoilRequest(val url: String)
        class FakeImageModifierNode(
            @Suppress("unused") val n: Boolean,          // attached
            @Suppress("unused") val f: Any?,             // next Modifier.Node child
            @Suppress("unused") val request: Any?        // Coil ImageRequest / AsyncImagePainter
        )
        class R8Coordinator(
            val w: Int,
            val h: Int,
            val measuredSize: Long = (w.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL)
        )
        class R8NodeChain(
            val d: Any, // outerCoordinator (node/n1)
            val f: Any  // head Modifier.Node (ui/s)
        )
        class R8LayoutNode(
            val H: Any  // NodeChain (node/j1)
        ) {
            @Suppress("unused")
            fun isPlaced(): Boolean = true
        }
        class R8SemanticsNode(
            val c: Any,                     // LayoutNode (node/i0)
            private val parentRect: R8Rect, // boundsInParent (0,0)
            private val rootRect: R8Rect,   // boundsInRoot
            private val winRect: R8Rect,    // boundsInWindow
            private val children: List<Any>
        ) {
            @Suppress("unused")
            fun g(): R8Rect = winRect
            @Suppress("unused")
            fun h(): R8Rect = rootRect
            @Suppress("unused")
            fun m(): R8Rect = parentRect
            @Suppress("unused")
            fun i(includeReplaced: Boolean, includeFake: Boolean): List<Any> = children
        }
        class R8SemanticsOwner(
            val a: Any, // root LayoutNode (node/i0)
            private val rootSemNode: Any
        ) {
            @Suppress("unused")
            fun a(): Any = rootSemNode
        }

        val pbsUrl = "https://pbs.twimg.com/media/X1253RealTest?format=jpg&name=900x900"
        val detachedMod = FakeImageModifierNode(
            n = false,
            f = null,
            request = FakeCoilRequest("https://pbs.twimg.com/media/DetachedIgnore?format=jpg&name=900x900")
        )
        val attachedImgMod = FakeImageModifierNode(
            n = true,
            f = detachedMod,
            request = FakeCoilRequest(pbsUrl)
        )
        val headerMod = FakeImageModifierNode(
            n = true,
            f = attachedImgMod,
            request = null
        )
        val imgLayoutNode = R8LayoutNode(H = R8NodeChain(d = R8Coordinator(800, 600), f = headerMod))
        val rootLayoutNode = R8LayoutNode(H = R8NodeChain(d = R8Coordinator(1080, 2400), f = FakeImageModifierNode(true, null, null)))

        val imgSemNode = R8SemanticsNode(
            c = imgLayoutNode,
            parentRect = R8Rect(0f, 0f, 800f, 600f),
            rootRect = R8Rect(100f, 500f, 900f, 1100f),
            winRect = R8Rect(100f, 620f, 900f, 1220f),
            children = emptyList()
        )
        val rootSemNode = R8SemanticsNode(
            c = rootLayoutNode,
            parentRect = R8Rect(0f, 0f, 1080f, 2400f),
            rootRect = R8Rect(0f, 0f, 1080f, 2400f),
            winRect = R8Rect(0f, 120f, 1080f, 2520f),
            children = listOf(imgSemNode)
        )
        val owner = R8SemanticsOwner(a = rootLayoutNode, rootSemNode = rootSemNode)

        // Touch inside window-space rect (100,620)-(900,1220) hits the image node!
        val hit = XMediaExtractor.hitTestComposeSemanticsForTest(
            composeHostOrOwner = owner,
            touchX = 500f,
            touchY = 900f,
            hostScreenX = 0f,
            hostScreenY = 120f,
            checkDiskFiles = false
        )
        assertNotNull(hit)
        assertEquals(listOf(pbsUrl), hit?.imageUrls)

        // Touch outside window-space rect (e.g. y=540 is inside rootRect 500..1100 but above winRect 620..1220) misses!
        val miss = XMediaExtractor.hitTestComposeSemanticsForTest(
            composeHostOrOwner = owner,
            touchX = 500f,
            touchY = 540f,
            hostScreenX = 0f,
            hostScreenY = 120f,
            checkDiskFiles = false
        )
        assertNull(miss)
    }

    @Test
    fun `X 12_53 R8 AsyncSurfaceTextureView PlayerView ExoPlayer MediaItem LocalConfiguration extracts tweet_video GIF only`() {
        class R8LocalConfig(val a: String)
        class R8MediaItem(val b: R8LocalConfig)
        class FakeExoPlayer(private val item: R8MediaItem) {
            @Suppress("unused")
            fun i1(): R8MediaItem = item
        }
        class R8VideoOutputB(val c: Any)
        class R8VideoOutputC(val b: Any?, val c: Any?)
        class FakeAsyncSurfaceView(val a: Any)
        class FakePlayerView(val s: Any)

        val gifUrl = "https://video.twimg.com/tweet_video/HacthP1aAAA7TKy.mp4"
        val normalVideoUrl = "https://video.twimg.com/amplify_video/123456/vid/avc1/720x720/abc.mp4"

        // 1. AsyncSurfaceTextureView.a -> videooutput/c.b -> ExoPlayer.i1() -> x0.b -> s0.a
        val gifPlayer = FakeExoPlayer(R8MediaItem(R8LocalConfig(gifUrl)))
        val asyncViewDirect = FakeAsyncSurfaceView(R8VideoOutputC(b = gifPlayer, c = null))
        val extractedDirect = XMediaExtractor.extractExoPlayerFromAsyncSurfaceView(asyncViewDirect)
        assertNotNull(extractedDirect)
        assertEquals(gifUrl, XMediaExtractor.extractTweetVideoUrlFromExoPlayer(extractedDirect!!))

        // 2. AsyncSurfaceTextureView.a -> videooutput/c.c (videooutput/b).c -> ExoPlayer
        val asyncViewNested = FakeAsyncSurfaceView(R8VideoOutputC(b = null, c = R8VideoOutputB(c = gifPlayer)))
        val extractedNested = XMediaExtractor.extractExoPlayerFromAsyncSurfaceView(asyncViewNested)
        assertNotNull(extractedNested)
        assertEquals(gifUrl, XMediaExtractor.extractTweetVideoUrlFromExoPlayer(extractedNested!!))

        // 3. PlayerView.s -> ExoPlayer
        val playerView = FakePlayerView(s = gifPlayer)
        val fromPlayerView = XMediaExtractor.findExoPlayerFieldValue(playerView)
        assertNotNull(fromPlayerView)
        assertEquals(gifUrl, XMediaExtractor.extractTweetVideoUrlFromExoPlayer(fromPlayerView!!))

        // 4. Regular amplify_video must be strictly rejected (never misclassified as GIF!)
        val videoPlayer = FakeExoPlayer(R8MediaItem(R8LocalConfig(normalVideoUrl)))
        assertNull(XMediaExtractor.extractTweetVideoUrlFromExoPlayer(videoPlayer))
    }

    @Test
    fun `UI-thread cached tweet_video URL is reused off-main-thread without invoking player lookup and expires after TTL`() {
        XMediaExtractor.clearTweetVideoUrlCacheForTest()
        val view = android.view.View(null)
        val gifUrl = "https://video.twimg.com/tweet_video/CachedGif123.mp4"
        val normalVideoUrl = "https://video.twimg.com/amplify_video/111/vid/720x720/nope.mp4"

        // Non-tweet_video URLs must never be cached
        XMediaExtractor.cacheTweetVideoUrlForView(view, normalVideoUrl, nowMs = 1_000L)
        assertNull(XMediaExtractor.getCachedTweetVideoUrl(view, nowMs = 1_000L))

        // Cache valid tweet_video URL on UI thread
        XMediaExtractor.cacheTweetVideoUrlForView(view, gifUrl, nowMs = 1_000L)
        assertEquals(gifUrl, XMediaExtractor.getCachedTweetVideoUrl(view, nowMs = 10_000L))

        // Reusing on background thread must NOT invoke mainThreadLookup (no ExoPlayer off-thread touch!)
        var lookupCalls = 0
        val reused = XMediaExtractor.resolveTweetVideoUrlForExtract(view, nowMs = 12_000L) {
            lookupCalls++
            throw AssertionError("Player lookup must not run when UI-thread cache is fresh")
        }
        assertEquals(gifUrl, reused)
        assertEquals(0, lookupCalls)

        // After 15s TTL expires, stale URL is evicted and lookup runs cleanly
        val refreshedUrl = "https://video.twimg.com/tweet_video/RefreshedGif456.mp4"
        val refreshed = XMediaExtractor.resolveTweetVideoUrlForExtract(view, nowMs = 16_001L) {
            lookupCalls++
            refreshedUrl
        }
        assertEquals(refreshedUrl, refreshed)
        assertEquals(1, lookupCalls)
        assertEquals(refreshedUrl, XMediaExtractor.getCachedTweetVideoUrl(view, nowMs = 17_000L))
        XMediaExtractor.clearTweetVideoUrlCacheForTest()
    }

    @Test
    fun `extractComposeBoundsRect orders fields deterministically for a-b-c-d and left-top-right-bottom`() {
        // Deliberately declare fields out of LTRB order
        class ShuffledR8Rect(val d: Float, val b: Float, val c: Float, val a: Float)
        class ShuffledNamedRect(val bottom: Float, val right: Float, val top: Float, val left: Float)

        val r1 = XMediaExtractor.extractComposeBoundsRect(ShuffledR8Rect(d = 900f, b = 200f, c = 800f, a = 100f))
        assertEquals(XMediaExtractor.BoundsRect(100f, 200f, 800f, 900f), r1)

        val r2 = XMediaExtractor.extractComposeBoundsRect(ShuffledNamedRect(bottom = 1200f, right = 950f, top = 300f, left = 50f))
        assertEquals(XMediaExtractor.BoundsRect(50f, 300f, 950f, 1200f), r2)

        // Inverted bounds rejected
        assertNull(XMediaExtractor.extractComposeBoundsRect(ShuffledR8Rect(d = 100f, b = 200f, c = 80f, a = 100f)))
    }

    @Test
    fun `SemanticsNode unpaired root-relative 4-float Rect matches touch via host screen offset`() {
        class R8Rect(val a: Float, val b: Float, val c: Float, val d: Float)
        class FakeCoilRequest(val url: String)
        class FakeImgMod(
            @Suppress("unused") val n: Boolean,
            @Suppress("unused") val f: Any?,
            @Suppress("unused") val request: Any?
        )
        class R8NodeChain(val f: Any)
        class R8LayoutNode(val H: Any) {
            @Suppress("unused")
            fun isPlaced(): Boolean = true
        }
        // Only returns root-relative bounds (no matching winRect pair)
        class RootOnlySemNode(
            val c: Any,
            private val rootRect: R8Rect,
            private val children: List<Any>
        ) {
            @Suppress("unused")
            fun g(): R8Rect = rootRect
            @Suppress("unused")
            fun i(includeReplaced: Boolean, includeFake: Boolean): List<Any> = children
        }
        class R8Owner(val a: Any, private val rootSem: Any) {
            @Suppress("unused")
            fun a(): Any = rootSem
        }

        val pbsUrl = "https://pbs.twimg.com/media/RootOffsetTest?format=jpg&name=orig"
        val imgLayout = R8LayoutNode(H = R8NodeChain(f = FakeImgMod(true, null, FakeCoilRequest(pbsUrl))))
        val rootLayout = R8LayoutNode(H = R8NodeChain(f = FakeImgMod(true, null, null)))

        val imgSem = RootOnlySemNode(c = imgLayout, rootRect = R8Rect(100f, 500f, 900f, 1100f), children = emptyList())
        val rootSem = RootOnlySemNode(c = rootLayout, rootRect = R8Rect(0f, 0f, 1080f, 2400f), children = listOf(imgSem))
        val owner = R8Owner(a = rootLayout, rootSem = rootSem)

        // With hostScreenY = 120f, rootRect (100,500)-(900,1100) maps to screen (100,620)-(900,1220)
        val hit = XMediaExtractor.hitTestComposeSemanticsForTest(
            composeHostOrOwner = owner,
            touchX = 500f,
            touchY = 1150f,
            hostScreenX = 0f,
            hostScreenY = 120f,
            checkDiskFiles = false
        )
        assertNotNull(hit)
        assertEquals(listOf(pbsUrl), hit?.imageUrls)
    }

    @Test
    fun `ExoPlayerCacheIndex table matcher lookup keys and 15_6s GIF MP4 acceptance work cleanly`() {
        assertTrue(XMediaExtractor.matchExoCacheIndexTableName("ExoPlayerCacheIndex1f7c6d2a46e7b81d"))
        assertTrue(XMediaExtractor.matchExoCacheIndexTableName("ExoPlayerCacheIndex_abc_123"))
        assertTrue(XMediaExtractor.matchExoCacheIndexTableName("ExoPlayerCacheIndex"))
        assertFalse(XMediaExtractor.matchExoCacheIndexTableName("ExoPlayerVersions"))
        assertFalse(XMediaExtractor.matchExoCacheIndexTableName("ExoPlayerCacheIndex1; DROP TABLE x"))
        assertFalse(XMediaExtractor.matchExoCacheIndexTableName(null))

        val (exact, like) = XMediaExtractor.buildExoLookupKeys("https://video.twimg.com/tweet_video/Hai-r7Oa8AAq3Xv.mp4?tag=1")
        assertEquals(
            listOf(
                "https://video.twimg.com/tweet_video/Hai-r7Oa8AAq3Xv.mp4?tag=1",
                "https://video.twimg.com/tweet_video/Hai-r7Oa8AAq3Xv.mp4"
            ),
            exact
        )
        assertEquals("%/tweet_video/Hai-r7Oa8AAq3Xv.mp4%", like)

        // 15.59s X GIF MP4 (Hai-r7Oa8AAq3Xv.mp4) MUST be accepted (must NOT hit LivePhoto 12s limit!)
        val longGifInspection = com.hyperhalo.core.MotionPhotoMuxer.Mp4Inspection(
            hasFtyp = true,
            hasMoov = true,
            hasMdat = true,
            hasVideoTrack = true,
            videoCodecFourcc = "avc1",
            isGalleryPlayableCodec = true,
            isFragmented = false,
            videoSampleCount = 234,
            validByteLength = 337094L,
            isTruncated = false,
            durationMs = 15_590L
        )
        assertTrue(XMediaExtractor.isAcceptableGifMp4Inspection(longGifInspection))
        assertFalse(XMediaExtractor.isAcceptableGifMp4Inspection(longGifInspection.copy(durationMs = 31_000L)))
        assertFalse(XMediaExtractor.isAcceptableGifMp4Inspection(longGifInspection.copy(isTruncated = true)))

        // discoverAllVideoCacheDirs finds video-cache dirs even without a .uid file
        val cacheDir = tempFolder.newFolder("x_no_uid_cache")
        val noUidVideoCache = File(cacheDir, "1499020417755148291/video-cache").apply { mkdirs() }
        val dirs = XMediaExtractor.discoverAllVideoCacheDirs(cacheDir)
        assertEquals(1, dirs.size)
        assertEquals(noUidVideoCache.absolutePath, dirs[0].absolutePath)

        val bucket2 = File(noUidVideoCache, "2").apply { mkdirs() }
        val mp4Bytes = buildPlayableTweetVideoMp4(minSizeBytes = 6 * 1024)
        val exoFile = File(bucket2, "16650.0.1798391983969.v3.exo").apply { writeBytes(mp4Bytes) }
        val (found, reason) = XMediaExtractor.findExoCacheFileForIdWithReason(noUidVideoCache, 16650L, mp4Bytes.size.toLong())
        assertEquals(exoFile.absolutePath, found?.absolutePath)
        assertEquals("", reason)

        val (miss, missReason) = XMediaExtractor.findExoCacheFileForIdWithReason(noUidVideoCache, 16651L, -1L)
        assertNull(miss)
        assertEquals("exoMiss:16651", missReason)

        val (trunc, truncReason) = XMediaExtractor.findExoCacheFileForIdWithReason(noUidVideoCache, 16650L, mp4Bytes.size.toLong() + 1024L)
        assertNull(trunc)
        assertTrue(truncReason.startsWith("inspectFail:trunc="))

        // GIF89a validation requires header + >= 64 bytes
        val validGif = ByteArray(72).apply {
            "GIF89a".toByteArray(Charsets.US_ASCII).copyInto(this)
        }
        assertTrue(XMediaExtractor.isValidGif89aBytes(validGif))
        assertFalse(XMediaExtractor.isValidGif89aBytes(validGif.copyOf(32)))
        assertFalse(XMediaExtractor.isValidGif89aBytes(ByteArray(72).apply {
            "GIF87a".toByteArray(Charsets.US_ASCII).copyInto(this)
        }))

        // gifErr diagnostic accessor
        XMediaExtractor.clearTweetVideoUrlCacheForTest()
        assertEquals("", XMediaExtractor.lastGifError())
        XMediaExtractor.setGifErrorForTest("mmrOpen:RuntimeException|dlFail:null")
        assertEquals("mmrOpen:RuntimeException|dlFail:null", XMediaExtractor.lastGifError())
        XMediaExtractor.clearTweetVideoUrlCacheForTest()
        assertEquals("", XMediaExtractor.lastGifError())
    }

    private fun rgbToYuvBt601(r: Int, g: Int, b: Int): Triple<Int, Int, Int> {
        val y = (16 + ((66 * r + 129 * g + 25 * b + 128) shr 8)).coerceIn(0, 255)
        val u = (128 + ((-38 * r - 74 * g + 112 * b + 128) shr 8)).coerceIn(0, 255)
        val v = (128 + ((112 * r - 94 * g - 18 * b + 128) shr 8)).coerceIn(0, 255)
        return Triple(y, u, v)
    }

    private fun assertColorNear(expectedR: Int, expectedG: Int, expectedB: Int, argb: Int, tol: Int = 8) {
        val a = (argb ushr 24) and 0xFF
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        assertEquals("alpha", 0xFF, a)
        assertTrue("R expected $expectedR got $r", kotlin.math.abs(r - expectedR) <= tol)
        assertTrue("G expected $expectedG got $g", kotlin.math.abs(g - expectedG) <= tol)
        assertTrue("B expected $expectedB got $b", kotlin.math.abs(b - expectedB) <= tol)
    }

    @Test
    fun `yuv420ToScaledArgb converts solid colors accurately for planar I420`() {
        val solids = listOf(
            Triple(0, 0, 0),
            Triple(255, 255, 255),
            Triple(255, 0, 0),
            Triple(0, 255, 0),
            Triple(0, 0, 255)
        )
        val w = 4
        val h = 4
        for ((er, eg, eb) in solids) {
            val (y, u, v) = rgbToYuvBt601(er, eg, eb)
            val frame = XMediaExtractor.yuv420ToScaledArgb(
                yPlane = ByteArray(w * h) { y.toByte() },
                yRowStride = w,
                yPixelStride = 1,
                uPlane = ByteArray((w / 2) * (h / 2)) { u.toByte() },
                uRowStride = w / 2,
                uPixelStride = 1,
                vPlane = ByteArray((w / 2) * (h / 2)) { v.toByte() },
                vRowStride = w / 2,
                vPixelStride = 1,
                srcWidth = w,
                srcHeight = h,
                maxSide = 360
            )
            assertNotNull(frame)
            assertEquals(w, frame!!.width)
            assertEquals(h, frame.height)
            assertEquals(w * h, frame.pixels.size)
            for (px in frame.pixels) {
                assertColorNear(er, eg, eb, px)
            }
        }
    }

    @Test
    fun `yuv420ToScaledArgb honors NV12 pixelStride 2 rowStride padding and trimmed trailing byte`() {
        val w = 4
        val h = 4
        val yRowStride = 6 // 2 bytes padding per row
        val uvRowStride = 6 // 2 bytes padding per row (2 chroma samples * pixelStride 2 + 2 pad)
        val (yr, ur, vr) = rgbToYuvBt601(255, 0, 0) // left half red
        val (yb, ub, vb) = rgbToYuvBt601(0, 0, 255) // right half blue

        val yPlane = ByteArray(yRowStride * h) { 0x77 }
        for (row in 0 until h) {
            for (col in 0 until w) {
                yPlane[row * yRowStride + col] = (if (col < 2) yr else yb).toByte()
            }
        }
        // Interleaved NV12 UV buffer (trailing unused byte trimmed like Android Image.Plane)
        val uvSize = uvRowStride * (h / 2 - 1) + (w / 2 - 1) * 2 + 2
        val uPlane = ByteArray(uvSize - 1) { 0x55 }
        val vPlane = ByteArray(uvSize - 1) { 0x55 }
        for (cy in 0 until h / 2) {
            for (cx in 0 until w / 2) {
                val off = cy * uvRowStride + cx * 2
                uPlane[off] = (if (cx == 0) ur else ub).toByte()
                vPlane[off] = (if (cx == 0) vr else vb).toByte()
            }
        }

        val frame = XMediaExtractor.yuv420ToScaledArgb(
            yPlane = yPlane,
            yRowStride = yRowStride,
            yPixelStride = 1,
            uPlane = uPlane,
            uRowStride = uvRowStride,
            uPixelStride = 2,
            vPlane = vPlane,
            vRowStride = uvRowStride,
            vPixelStride = 2,
            srcWidth = w,
            srcHeight = h,
            maxSide = 360
        )
        assertNotNull(frame)
        assertEquals(w, frame!!.width)
        assertEquals(h, frame.height)
        for (row in 0 until h) {
            for (col in 0 until w) {
                val px = frame.pixels[row * w + col]
                if (col < 2) assertColorNear(255, 0, 0, px) else assertColorNear(0, 0, 255, px)
            }
        }
    }

    @Test
    fun `yuv420ToScaledArgb downscales gradients and rotates 0 90 180 270 and negative 90`() {
        // 1. Horizontal grayscale gradient downscale 8x6 -> maxSide=4 gives 4x3
        val gw = 8
        val gh = 6
        val gradY = ByteArray(gw * gh)
        for (row in 0 until gh) {
            for (col in 0 until gw) {
                val lum = 16 + (col * 219) / (gw - 1)
                gradY[row * gw + col] = lum.toByte()
            }
        }
        val gradFrame = XMediaExtractor.yuv420ToScaledArgb(
            yPlane = gradY,
            yRowStride = gw,
            yPixelStride = 1,
            uPlane = ByteArray((gw / 2) * (gh / 2)) { 128.toByte() },
            uRowStride = gw / 2,
            uPixelStride = 1,
            vPlane = ByteArray((gw / 2) * (gh / 2)) { 128.toByte() },
            vRowStride = gw / 2,
            vPixelStride = 1,
            srcWidth = gw,
            srcHeight = gh,
            maxSide = 4
        )
        assertNotNull(gradFrame)
        assertEquals(4, gradFrame!!.width)
        assertEquals(3, gradFrame.height)
        val r0 = (gradFrame.pixels[0] ushr 16) and 0xFF
        val r1 = (gradFrame.pixels[1] ushr 16) and 0xFF
        val r2 = (gradFrame.pixels[2] ushr 16) and 0xFF
        val r3 = (gradFrame.pixels[3] ushr 16) and 0xFF
        assertTrue("Expected strictly increasing gradient: $r0,$r1,$r2,$r3", r0 < r1 && r1 < r2 && r2 < r3)

        // 2. Asymmetric 4x4 quadrant frame: TL=Red, TR=Green, BL=Blue, BR=White
        val qw = 4
        val qh = 4
        val qY = ByteArray(qw * qh)
        val qU = ByteArray(4)
        val qV = ByteArray(4)
        val quadColors = arrayOf(
            Triple(255, 0, 0),     // (cx=0, cy=0) TL = Red
            Triple(0, 255, 0),     // (cx=1, cy=0) TR = Green
            Triple(0, 0, 255),     // (cx=0, cy=1) BL = Blue
            Triple(255, 255, 255)  // (cx=1, cy=1) BR = White
        )
        for (cy in 0..1) {
            for (cx in 0..1) {
                val (cr, cg, cb) = quadColors[cy * 2 + cx]
                val (yy, uu, vv) = rgbToYuvBt601(cr, cg, cb)
                qU[cy * 2 + cx] = uu.toByte()
                qV[cy * 2 + cx] = vv.toByte()
                for (dy in 0..1) {
                    for (dx in 0..1) {
                        qY[(cy * 2 + dy) * qw + (cx * 2 + dx)] = yy.toByte()
                    }
                }
            }
        }

        fun decodeRot(deg: Int): XMediaExtractor.ArgbFrame = XMediaExtractor.yuv420ToScaledArgb(
            yPlane = qY, yRowStride = qw, yPixelStride = 1,
            uPlane = qU, uRowStride = 2, uPixelStride = 1,
            vPlane = qV, vRowStride = 2, vPixelStride = 1,
            srcWidth = qw, srcHeight = qh, maxSide = 360, rotationDeg = deg
        )!!

        val rot0 = decodeRot(0)
        assertColorNear(255, 0, 0, rot0.pixels[0])       // TL = Red
        assertColorNear(0, 255, 0, rot0.pixels[3])       // TR = Green
        assertColorNear(0, 0, 255, rot0.pixels[12])      // BL = Blue
        assertColorNear(255, 255, 255, rot0.pixels[15])  // BR = White

        val rot90 = decodeRot(90)
        assertColorNear(0, 0, 255, rot90.pixels[0])      // TL = Blue (old BL)
        assertColorNear(255, 0, 0, rot90.pixels[3])      // TR = Red (old TL)
        assertColorNear(255, 255, 255, rot90.pixels[12]) // BL = White (old BR)
        assertColorNear(0, 255, 0, rot90.pixels[15])     // BR = Green (old TR)

        val rot180 = decodeRot(180)
        assertColorNear(255, 255, 255, rot180.pixels[0]) // TL = White
        assertColorNear(0, 0, 255, rot180.pixels[3])     // TR = Blue
        assertColorNear(0, 255, 0, rot180.pixels[12])    // BL = Green
        assertColorNear(255, 0, 0, rot180.pixels[15])    // BR = Red

        val rot270 = decodeRot(270)
        assertColorNear(0, 255, 0, rot270.pixels[0])     // TL = Green (old TR)
        assertColorNear(255, 255, 255, rot270.pixels[3]) // TR = White (old BR)
        assertColorNear(255, 0, 0, rot270.pixels[12])    // BL = Red (old TL)
        assertColorNear(0, 0, 255, rot270.pixels[15])    // BR = Blue (old BL)

        val rotNeg90 = decodeRot(-90)
        assertTrue(rot270.pixels.contentEquals(rotNeg90.pixels))

        // Invalid dimensions / undersized planes return null cleanly
        assertNull(
            XMediaExtractor.yuv420ToScaledArgb(
                yPlane = ByteArray(2), yRowStride = 4, yPixelStride = 1,
                uPlane = ByteArray(4), uRowStride = 2, uPixelStride = 1,
                vPlane = ByteArray(4), vRowStride = 2, vPixelStride = 1,
                srcWidth = 4, srcHeight = 4, maxSide = 360
            )
        )
        assertNull(
            XMediaExtractor.yuv420ToScaledArgb(
                yPlane = qY, yRowStride = 0, yPixelStride = 1,
                uPlane = qU, uRowStride = 2, uPixelStride = 1,
                vPlane = qV, vRowStride = 2, vPixelStride = 1,
                srcWidth = 4, srcHeight = 4, maxSide = 360
            )
        )
    }

    @Test
    fun `yuv420ToScaledArgb respects cropLeft and cropTop offsets`() {
        val bufW = 6
        val bufH = 6
        val (yBlack, uBlack, vBlack) = rgbToYuvBt601(0, 0, 0)
        val (yGreen, uGreen, vGreen) = rgbToYuvBt601(0, 255, 0)
        val yPlane = ByteArray(bufW * bufH) { yBlack.toByte() }
        val uPlane = ByteArray(3 * 3) { uBlack.toByte() }
        val vPlane = ByteArray(3 * 3) { vBlack.toByte() }
        // Paint bottom-right 4x4 region (offset 2,2) green
        for (row in 2 until 6) {
            for (col in 2 until 6) {
                yPlane[row * bufW + col] = yGreen.toByte()
            }
        }
        for (cy in 1 until 3) {
            for (cx in 1 until 3) {
                uPlane[cy * 3 + cx] = uGreen.toByte()
                vPlane[cy * 3 + cx] = vGreen.toByte()
            }
        }
        val frame = XMediaExtractor.yuv420ToScaledArgb(
            yPlane = yPlane, yRowStride = bufW, yPixelStride = 1,
            uPlane = uPlane, uRowStride = 3, uPixelStride = 1,
            vPlane = vPlane, vRowStride = 3, vPixelStride = 1,
            srcWidth = 4, srcHeight = 4, maxSide = 360,
            cropLeft = 2, cropTop = 2
        )
        assertNotNull(frame)
        assertEquals(4, frame!!.width)
        assertEquals(4, frame.height)
        for (px in frame.pixels) {
            assertColorNear(0, 255, 0, px)
        }
    }

    @Test
    fun `formatMmrFailureDiag includes exact metadata counts and sanitizes error text`() {
        val basic = XMediaExtractor.formatMmrFailureDiag(
            mmrFrames = 0,
            metaDurMs = 4720L,
            metaFrames = 59,
            rawNulls = 32,
            scaleNulls = 0
        )
        assertEquals("mmrFrames:0(d=4720,f=59,rn=32,sn=0)", basic)

        val full = XMediaExtractor.formatMmrFailureDiag(
            mmrFrames = 1,
            metaDurMs = 4720L,
            metaFrames = 59,
            rawNulls = 30,
            scaleNulls = 1,
            rawCfg = "HARDWARE",
            firstErr = "IllegalStateException: bad|state,\nline2",
            mcDiag = "f=0/out=3/noImg=3"
        )
        assertEquals(
            "mmrFrames:1(d=4720,f=59,rn=30,sn=1,cfg=HARDWARE,err=IllegalStateException:_bad_state_line2,mc=f=0/out=3/noImg=3)",
            full
        )
        assertFalse('\n' in full)
        assertFalse('|' in full)
    }

    private fun writeBe32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun buildTwitterVorkStyleMp4(cttsFlags: Int = 1): ByteArray {
        val ftyp = buildBox("ftyp", "iso5\u0000\u0000\u0002\u0000iso6mp41".toByteArray(Charsets.US_ASCII))

        // mvhd v0: timescale=100, duration=25
        val mvhdPayload = ByteArray(100).apply {
            this[12] = 0; this[13] = 0; this[14] = 0; this[15] = 100
            this[19] = 25
        }
        val mvhd = buildBox("mvhd", mvhdPayload)

        // tkhd v0 with flags=0x000003 (ISO-mandated track_enabled | track_in_movie), 240x426
        val tkhdPayload = ByteArray(84).apply {
            this[3] = 3
            // identity matrix at offset 40 (a=0x10000, d=0x10000)
            this[41] = 1
            this[57] = 1
            // width = 240 << 16 at offset 76, height = 426 << 16 at offset 80
            this[77] = 240.toByte()
            this[80] = ((426 ushr 8) and 0xFF).toByte()
            this[81] = (426 and 0xFF).toByte()
        }
        val tkhd = buildBox("tkhd", tkhdPayload)

        val mdhdPayload = ByteArray(24).apply {
            this[12] = 0; this[13] = 0; this[14] = 0; this[15] = 100
            this[19] = 25
        }
        val mdhd = buildBox("mdhd", mdhdPayload)

        val hdlrPayload = ByteArray(24).apply {
            "vide".toByteArray(Charsets.US_ASCII).copyInto(this, destinationOffset = 8)
        }
        val hdlr = buildBox("hdlr", hdlrPayload)

        // vmhd with flags=0x000001 (ISO-mandated)
        val vmhd = buildBox("vmhd", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0))

        // avcC with 1 SPS (0x67, 4 bytes) and 1 PPS (0x68, 3 bytes), nalLengthSize=4 (0xFF)
        val sps = byteArrayOf(0x67, 0x4D, 0x40, 0x15)
        val pps = byteArrayOf(0x68, 0xEB.toByte(), 0xE5.toByte())
        val avccPayload = ByteArrayOutputStream().apply {
            write(1); write(0x4D); write(0x40); write(0x15); write(0xFF)
            write(0xE1)
            write(0); write(sps.size); write(sps)
            write(1)
            write(0); write(pps.size); write(pps)
        }.toByteArray()
        val avcC = buildBox("avcC", avccPayload)

        val avc1Payload = ByteArray(78).apply {
            // width=240 at offset 24, height=426 at offset 26
            this[24] = 0; this[25] = 240.toByte()
            this[26] = ((426 ushr 8) and 0xFF).toByte(); this[27] = (426 and 0xFF).toByte()
        } + avcC
        val avc1 = buildBox("avc1", avc1Payload)
        val stsd = buildBox("stsd", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1) + avc1)

        // 2 samples: delta=12, delta=13
        val stts = buildBox("stts", ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0))
            writeBe32(this, 2)
            writeBe32(this, 1); writeBe32(this, 12)
            writeBe32(this, 1); writeBe32(this, 13)
        }.toByteArray())

        // stss: sample 1 (index 0) is sync
        val stss = buildBox("stss", ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0))
            writeBe32(this, 1)
            writeBe32(this, 1)
        }.toByteArray())

        // ctts with Twitter-vork invalid flags=0x000001
        val ctts = buildBox("ctts", ByteArrayOutputStream().apply {
            write(byteArrayOf(0, ((cttsFlags ushr 16) and 0xFF).toByte(), ((cttsFlags ushr 8) and 0xFF).toByte(), (cttsFlags and 0xFF).toByte()))
            writeBe32(this, 2)
            writeBe32(this, 1); writeBe32(this, 25)
            writeBe32(this, 1); writeBe32(this, 0)
        }.toByteArray())

        val stsc = buildBox("stsc", ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0))
            writeBe32(this, 1)
            writeBe32(this, 1); writeBe32(this, 2); writeBe32(this, 1)
        }.toByteArray())

        val sample0 = byteArrayOf(0, 0, 0, 4, 0x67, 0x4D, 0x40, 0x15, 0, 0, 0, 3, 0x68, 0xEB.toByte(), 0xE5.toByte())
        val sample1 = byteArrayOf(0, 0, 0, 4, 0x41, 0x9A.toByte(), 0x24, 0x63)
        val stsz = buildBox("stsz", ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0))
            writeBe32(this, 0)
            writeBe32(this, 2)
            writeBe32(this, sample0.size)
            writeBe32(this, sample1.size)
        }.toByteArray())

        val stcoPlaceholder = buildBox("stco", ByteArray(12))
        val stbl = buildBox("stbl", stsd + stts + stss + ctts + stsc + stsz + stcoPlaceholder)
        val minf = buildBox("minf", vmhd + stbl)
        val mdia = buildBox("mdia", mdhd + hdlr + minf)
        val trak = buildBox("trak", tkhd + mdia)
        val moov = buildBox("moov", mvhd + trak)
        val mdatDataOffset = ftyp.size + moov.size + 8

        val stcoFixed = buildBox("stco", ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0))
            writeBe32(this, 1)
            writeBe32(this, mdatDataOffset)
        }.toByteArray())
        val moovFixed = buildBox(
            "moov",
            mvhd + buildBox(
                "trak",
                tkhd + buildBox("mdia", mdhd + hdlr + buildBox("minf", vmhd + buildBox("stbl", stsd + stts + stss + ctts + stsc + stsz + stcoFixed)))
            )
        )
        val mdat = buildBox("mdat", sample0 + sample1)
        return ftyp + moovFixed + mdat
    }

    @Test
    fun `sanitizeProgressiveMp4ForAndroidExtractor zeroes ctts flags while keeping tkhd and vmhd`() {
        val dirty = buildTwitterVorkStyleMp4(cttsFlags = 0x000001)
        val (patched, count) = XMediaExtractor.sanitizeProgressiveMp4ForAndroidExtractor(dirty)
        assertEquals(1, count)

        fun boxFlags(buf: ByteArray, type: String): Int {
            val tag = type.toByteArray(Charsets.US_ASCII)
            for (i in 0..buf.size - 12) {
                if (buf[i] == tag[0] && buf[i + 1] == tag[1] && buf[i + 2] == tag[2] && buf[i + 3] == tag[3]) {
                    return ((buf[i + 5].toInt() and 0xFF) shl 16) or
                        ((buf[i + 6].toInt() and 0xFF) shl 8) or
                        (buf[i + 7].toInt() and 0xFF)
                }
            }
            return -1
        }
        assertEquals(0, boxFlags(patched, "ctts"))
        assertEquals(3, boxFlags(patched, "tkhd"))
        assertEquals(1, boxFlags(patched, "vmhd"))

        // Clean MP4 returns patchCount == 0
        val (_, cleanCount) = XMediaExtractor.sanitizeProgressiveMp4ForAndroidExtractor(patched)
        assertEquals(0, cleanCount)
    }

    @Test
    fun `parseProgressiveMp4VideoTrack and avccSampleToAnnexB decode Twitter-vork style MP4`() {
        val dirty = buildTwitterVorkStyleMp4(cttsFlags = 0x000001)
        val track = XMediaExtractor.parseProgressiveMp4VideoTrack(dirty)
        assertNotNull(track)
        track!!
        assertEquals("video/avc", track.mime)
        assertEquals(240, track.width)
        assertEquals(426, track.height)
        assertEquals(0, track.rotationDeg)
        assertEquals(250L, track.durationMs)
        assertEquals(4, track.nalLengthSize)
        assertEquals(2, track.samples.size)

        // csd-0 = Annex-B SPS, csd-1 = Annex-B PPS
        assertTrue(track.csd0.contentEquals(byteArrayOf(0, 0, 0, 1, 0x67, 0x4D, 0x40, 0x15)))
        assertNotNull(track.csd1)
        assertTrue(track.csd1!!.contentEquals(byteArrayOf(0, 0, 0, 1, 0x68, 0xEB.toByte(), 0xE5.toByte())))

        // Sample 0 has ctts=+25 => pts=250_000us, sync=true; Sample 1 has dts=12+cto=0 => pts=120_000us, sync=false
        assertEquals(250_000L, track.samples[0].ptsUs)
        assertTrue(track.samples[0].isSync)
        assertEquals(120_000L, track.samples[1].ptsUs)
        assertFalse(track.samples[1].isSync)

        val annexB0 = XMediaExtractor.avccSampleToAnnexB(
            dirty,
            track.samples[0].offset,
            track.samples[0].size,
            track.nalLengthSize
        )
        assertNotNull(annexB0)
        assertTrue(
            annexB0!!.contentEquals(
                byteArrayOf(
                    0, 0, 0, 1, 0x67, 0x4D, 0x40, 0x15,
                    0, 0, 0, 1, 0x68, 0xEB.toByte(), 0xE5.toByte()
                )
            )
        )
    }
}
