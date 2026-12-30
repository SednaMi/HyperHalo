package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class AnimatedMediaExtractorTest {

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    @Test
    fun `detectAnimatedExt recognizes GIF89a GIF87a and animated WebP`() {
        val gif89a = "GIF89a0123456789abcdef".toByteArray(Charsets.US_ASCII)
        assertEquals("gif", AnimatedMediaExtractor.detectAnimatedExt(gif89a))
        assertEquals("gif", AnimatedMediaExtractor.detectContainerFormat(gif89a))

        val gif87a = "GIF87a0123456789abcdef".toByteArray(Charsets.US_ASCII)
        assertEquals("gif", AnimatedMediaExtractor.detectAnimatedExt(gif87a))
        assertEquals("gif", AnimatedMediaExtractor.detectContainerFormat(gif87a))

        val animWebp = "RIFF1234WEBPVP8X0000000000ANIM0000".toByteArray(Charsets.US_ASCII)
        assertEquals("webp", AnimatedMediaExtractor.detectAnimatedExt(animWebp))
        assertEquals("webp", AnimatedMediaExtractor.detectContainerFormat(animWebp))
    }

    @Test
    fun `detectAnimatedExt rejects static PNG JPEG and static WebP`() {
        val png = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
        )
        assertNull(AnimatedMediaExtractor.detectAnimatedExt(png))
        assertNull(AnimatedMediaExtractor.detectContainerFormat(png))

        val jpg = ByteArray(20).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte()
        }
        assertNull(AnimatedMediaExtractor.detectAnimatedExt(jpg))
        assertNull(AnimatedMediaExtractor.detectContainerFormat(jpg))

        val staticWebp = "RIFF1234WEBPVP8 0000000000".toByteArray(Charsets.US_ASCII)
        assertNull(AnimatedMediaExtractor.detectAnimatedExt(staticWebp))
        assertNull(AnimatedMediaExtractor.detectContainerFormat(staticWebp))
    }

    @Test
    fun `detectAnimatedExt recognizes VP8X animation bit even when ICCP precedes ANIM`() {
        val vp8xAnimated = ByteArray(40).apply {
            "RIFF\u0000\u0000\u0000\u0000WEBPVP8X".toByteArray(Charsets.US_ASCII).copyInto(this)
            this[20] = 0x02
            "ICCP".toByteArray(Charsets.US_ASCII).copyInto(this, destinationOffset = 30)
        }
        assertEquals("webp", AnimatedMediaExtractor.detectAnimatedExt(vp8xAnimated))
        assertEquals("webp", AnimatedMediaExtractor.detectContainerFormat(vp8xAnimated))
    }

    @Test
    fun `detectContainerFormat recognizes Douyin ftypmsf1 animated HEIF sequence`() {
        // Real ByteDance animated HEIF sequence header: ftyp(24B) msf1 + msf1/hevc + moov
        val douyinHeifSeq = hexToBytes(
            "00000018667479706d736631000000006d73663168657663000003c96d6f6f76"
        )
        assertEquals("heif-seq", AnimatedMediaExtractor.detectContainerFormat(douyinHeifSeq))
        assertEquals("heif", AnimatedMediaExtractor.detectAnimatedExt(douyinHeifSeq))

        // AVIF image sequence (avis)
        val avisSeq = hexToBytes(
            "00000018667479706176697300000000617669666d736631"
        )
        assertEquals("heif-seq", AnimatedMediaExtractor.detectContainerFormat(avisSeq))
    }

    @Test
    fun `detectContainerFormat rejects static ftypheic without msf1 avis or moov`() {
        val staticHeic = hexToBytes(
            "0000001c6674797068656963000000006d69663168656963000000006d657461"
        )
        assertNull(AnimatedMediaExtractor.detectContainerFormat(staticHeic))
        assertNull(AnimatedMediaExtractor.detectAnimatedExt(staticHeic))

        val shortStaticHeic = hexToBytes(
            "0000001c6674797068656963000000006d69663168656963"
        )
        assertNull(AnimatedMediaExtractor.detectContainerFormat(shortStaticHeic))
        assertNull(AnimatedMediaExtractor.detectAnimatedExt(shortStaticHeic))
    }

    @Test
    fun `frescoCacheRelativePath computes v2 ols100 cnt layout`() {
        val rel = AnimatedMediaExtractor.frescoCacheRelativePath("https://example.com/sticker.gif")
        assertTrue(rel.startsWith("v2.ols100.1/"))
        assertTrue(rel.endsWith(".cnt"))
        val resId = AnimatedMediaExtractor.frescoResourceId("https://example.com/sticker.gif")
        assertEquals(27, resId.length)
        assertTrue(rel.endsWith("/$resId.cnt"))
    }

    @Test
    fun `wechat cache paths animated class names and wxgf rejection`() {
        assertTrue(AnimatedMediaExtractor.isTrackedCachePath("/data/user/0/com.tencent.mm/MicroMsg/abc/image2/00/11/th_123"))
        assertTrue(AnimatedMediaExtractor.isTrackedCachePath("/data/user/0/com.tencent.mm/MicroMsg/abc/emoji/newemoji/sticker"))
        assertFalse(AnimatedMediaExtractor.isTrackedCachePath("/data/user/0/com.tencent.mm/databases/EnMicroMsg.db"))

        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedViewClassName("com.tencent.mm.plugin.gif.MMAnimateView"))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedViewClassName("com.tencent.mm.ui.chatting.viewitems.ChattingEmojiView"))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedViewClassName("com.tencent.mm.emoji.view.EmojiStatusView"))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedViewClassName("com.tencent.mm.emoji.view.BaseEmojiView"))
        assertFalse(AnimatedMediaExtractor.isLikelyAnimatedViewClassName("com.tencent.mm.magicbrush.plugin.emoji.ui.MEHolderView"))
        assertFalse(AnimatedMediaExtractor.isLikelyAnimatedViewClassName("android.widget.LinearLayout"))

        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedDrawableClassName("com.tencent.mm.plugin.gif.MMGIFDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedDrawableClassName("com.tencent.mm.plugin.gif.MMWXGFDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedDrawableClassName("com.tencent.mm.plugin.gif.k"))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedDrawableClassName("com.tencent.mm.plugin.gif.u"))
        assertTrue(AnimatedMediaExtractor.isOpaqueWeChatWxgfClassName("com.tencent.mm.plugin.gif.MMWXGFDrawable"))
        assertFalse(AnimatedMediaExtractor.isOpaqueWeChatWxgfClassName("com.tencent.mm.plugin.gif.MMGIFDrawable"))

        // Encrypted WeChat WXGF payload must be rejected in O(1) by magic-byte inspection
        val encryptedWxgf = "wxgf\u0000\u0001\u0002\u0003\u0004\u0005\u0006\u0007\u0008\u0009\u000a\u000b".toByteArray(Charsets.US_ASCII)
        assertNull(AnimatedMediaExtractor.detectContainerFormat(encryptedWxgf))
        assertNull(AnimatedMediaExtractor.detectAnimatedExt(encryptedWxgf))
    }

    @Test
    fun `loading and placeholder drawables are rejected`() {
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.facebook.drawee.drawable.AutoRotateDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.bytedance.ies.dmt.ui.widget.DoubleColorBallAnimationView"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("android.graphics.drawable.CircularProgressDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.ss.android.ugc.aweme.LoadingDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.airbnb.lottie.LottieDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("android.graphics.drawable.AnimatedVectorDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.ss.android.ugc.aweme.ShieldAnimationDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.facebook.shimmer.ShimmerDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.bytedance.ies.dmt.ui.widget.DmtLoadingLayout"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.bytedance.dux.loading.DuxLoadingView"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.bytedance.lottie.ByteLottieView"))
        assertFalse(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.facebook.fresco.animation.drawable.AnimatedDrawable2"))
        assertFalse(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName("com.tencent.mm.plugin.gif.MMGIFDrawable"))
    }

    @Test
    fun `isLikelyLoadingOrPlaceholderSource rejects loading paths and allows real stickers`() {
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderSource("https://cdn.example.com/assets/double_color_ball.gif"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderSource("/data/user/0/com.ss.android.ugc.aweme/cache/ic_loading.gif"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderSource("https://cdn.example.com/loading_anim.webp"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderSource("android.resource://com.ss.android.ugc.aweme/res/raw/loading.json"))
        assertTrue(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderSource("https://cdn.example.com/skeleton_placeholder.png"))
        assertFalse(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderSource("https://p3-sign.douyinpic.com/obj/tos-cn-i-0813/emoji_cat.webp"))
        assertFalse(AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderSource("/data/user/0/com.ss.android.ugc.aweme/cache/fresco/v2.ols100.1/42/abcDEF123.cnt"))
    }

    @Test
    fun `isLikelyAnimatedViewClass caches and classifies view classes accurately`() {
        class FakeEmojiView
        class FakePlainWidget

        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedViewClass(FakeEmojiView::class.java))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedViewClass(FakeEmojiView::class.java))
        assertFalse(AnimatedMediaExtractor.isLikelyAnimatedViewClass(FakePlainWidget::class.java))
        assertFalse(AnimatedMediaExtractor.isLikelyAnimatedViewClass(FakePlainWidget::class.java))
    }

    @Test
    fun `ByteBoundedLruCache enforces total byte cap entry cap and LRU order`() {
        val cache = AnimatedMediaExtractor.ByteBoundedLruCache<String>(maxEntries = 3, maxTotalBytes = 10)
        cache["a"] = ByteArray(4)
        cache["b"] = ByteArray(4)
        assertEquals(2, cache.size)
        assertEquals(8, cache.totalBytes)

        // Touch "a" so "b" becomes LRU
        assertTrue(cache["a"] != null)
        // Adding "c" (4 bytes) exceeds 10 bytes -> evicts "b"
        cache["c"] = ByteArray(4)
        assertTrue(cache.containsKey("a"))
        assertFalse(cache.containsKey("b"))
        assertTrue(cache.containsKey("c"))
        assertEquals(8, cache.totalBytes)

        // Oversized single entry is ignored without corrupting existing entries
        cache["huge"] = ByteArray(11)
        assertFalse(cache.containsKey("huge"))
        assertEquals(2, cache.size)
        assertEquals(8, cache.totalBytes)
    }

    @Test
    fun `isWeChatWxamMagic only accepts wxgf header`() {
        val wxam = "wxgf\u0000\u0001\u0002\u0003\u0004\u0005\u0006\u0007\u0008\u0009\u000a\u000b".toByteArray(Charsets.US_ASCII)
        val gif = "GIF89a001122334455".toByteArray(Charsets.US_ASCII)
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0, 0, 0, 0, 0)
        val shortBytes = "wxgf\u0000\u0001\u0002\u0003".toByteArray(Charsets.US_ASCII)

        assertTrue(AnimatedMediaExtractor.isWeChatWxamMagic(wxam))
        assertFalse(AnimatedMediaExtractor.isWeChatWxamMagic(gif))
        assertFalse(AnimatedMediaExtractor.isWeChatWxamMagic(png))
        assertFalse(AnimatedMediaExtractor.isWeChatWxamMagic(shortBytes))
    }

    @Test
    fun `hasPotentialAnimatedMagic fast-filters static headers before full buffer copy`() {
        val gif = "GIF89a0123456789".toByteArray(Charsets.US_ASCII)
        val webp = "RIFF1234WEBPVP8X0000".toByteArray(Charsets.US_ASCII)
        val heif = hexToBytes("00000018667479706d73663100000000")
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

        assertTrue(AnimatedMediaExtractor.hasPotentialAnimatedMagic(gif))
        assertTrue(AnimatedMediaExtractor.hasPotentialAnimatedMagic(webp))
        assertTrue(AnimatedMediaExtractor.hasPotentialAnimatedMagic(heif))
        assertFalse(AnimatedMediaExtractor.hasPotentialAnimatedMagic(png))
        assertFalse(AnimatedMediaExtractor.hasPotentialAnimatedMagic(jpg))
        assertFalse(AnimatedMediaExtractor.hasPotentialAnimatedMagic(ByteArray(4)))
    }

    @Test
    fun `isAnimatedControllerValueClassName recognizes animated fresco objects`() {
        assertTrue(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.facebook.imagepipeline.image.CloseableAnimatedImage"))
        assertTrue(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.facebook.fresco.animation.drawable.AnimatedDrawable2"))
        assertTrue(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.facebook.animated.webp.WebPImage"))
        assertFalse(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.facebook.imagepipeline.image.CloseableStaticBitmap"))
        assertFalse(AnimatedMediaExtractor.isAnimatedControllerValueClassName("android.graphics.drawable.BitmapDrawable"))
    }

    private fun buildPngChunk(type: String, data: ByteArray): ByteArray {
        val out = ByteArray(12 + data.size)
        out[0] = ((data.size ushr 24) and 0xFF).toByte()
        out[1] = ((data.size ushr 16) and 0xFF).toByte()
        out[2] = ((data.size ushr 8) and 0xFF).toByte()
        out[3] = (data.size and 0xFF).toByte()
        type.toByteArray(Charsets.US_ASCII).copyInto(out, destinationOffset = 4)
        data.copyInto(out, destinationOffset = 8)
        return out
    }

    @Test
    fun `detectContainerFormat distinguishes APNG with acTL before IDAT from static PNG`() {
        val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ihdr = buildPngChunk("IHDR", ByteArray(13))
        val actl = buildPngChunk("acTL", ByteArray(8))
        val idat = buildPngChunk("IDAT", ByteArray(16))
        val iend = buildPngChunk("IEND", ByteArray(0))

        val apng = pngSig + ihdr + actl + idat + iend
        assertEquals("apng", AnimatedMediaExtractor.detectContainerFormat(apng))
        assertEquals("apng", AnimatedMediaExtractor.detectAnimatedExt(apng))

        val staticPng = pngSig + ihdr + idat + iend
        assertNull(AnimatedMediaExtractor.detectContainerFormat(staticPng))
        assertNull(AnimatedMediaExtractor.detectAnimatedExt(staticPng))

        // acTL after IDAT must not be treated as APNG
        val actlAfterIdat = pngSig + ihdr + idat + actl + iend
        assertNull(AnimatedMediaExtractor.detectContainerFormat(actlAfterIdat))
    }

    @Test
    fun `isLikelyAnimatedViewClass walks superclass chain for Drawee subclasses`() {
        open class FakeSimpleDraweeWidget
        class ObfuscatedFeedImage : FakeSimpleDraweeWidget()

        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedViewClass(ObfuscatedFeedImage::class.java))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedViewClassName("com.example.ui.AnimatedImageView"))
    }

    @Test
    fun `scanDrawableForRawContainer extracts obfuscated Glide and WebpDrawable ByteBuffers`() {
        class ObfDecoder(val b: ByteBuffer)
        class ObfLoader(val a: ObfDecoder)
        class ObfState(val x: ObfLoader)
        class ObfDrawable(val a: ObfState)

        val gifBytes = "GIF89a0123456789abcdef".toByteArray(Charsets.US_ASCII)
        val gifDrawable = ObfDrawable(ObfState(ObfLoader(ObfDecoder(ByteBuffer.wrap(gifBytes)))))
        val gifHit = AnimatedMediaExtractor.scanDrawableForRawContainer(gifDrawable)
        assertNotNull(gifHit)
        assertEquals("gif", gifHit?.format)
        assertEquals(gifBytes.size, gifHit?.bytes?.size)

        val webpBytes = "RIFF1234WEBPVP8X0000000000ANIM0000".toByteArray(Charsets.US_ASCII)
        val webpDrawable = ObfDrawable(ObfState(ObfLoader(ObfDecoder(ByteBuffer.wrap(webpBytes)))))
        val webpHit = AnimatedMediaExtractor.scanDrawableForRawContainer(webpDrawable)
        assertNotNull(webpHit)
        assertEquals("webp", webpHit?.format)
        assertEquals(webpBytes.size, webpHit?.bytes?.size)
    }

    @Test
    fun `isLikelyAnimatedDrawableClassName recognizes WebpDrawable APNGDrawable FrameAnimationDrawable and MovieDrawable`() {
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedDrawableClassName("com.bumptech.glide.integration.webp.decoder.WebpDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedDrawableClassName("com.github.penfeizhou.animation.apng.APNGDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedDrawableClassName("com.github.penfeizhou.animation.FrameAnimationDrawable"))
        assertTrue(AnimatedMediaExtractor.isLikelyAnimatedDrawableClassName("com.example.MovieDrawable"))
    }

    @Test
    fun `isAnimatedControllerValueClassName rejects static Heif classes and accepts animated HEIF and AVIF`() {
        assertFalse(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.bytedance.fresco.heif.HeifBitmap"))
        assertFalse(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.facebook.imagepipeline.image.CloseableStaticHeif"))
        assertFalse(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.ss.android.ugc.aweme.HeifImage"))

        assertTrue(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.bytedance.fresco.heif.AnimatedHeifImage"))
        assertTrue(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.bytedance.fresco.heif.HeifSequenceDrawable"))
        assertTrue(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.bytedance.fresco.heif.HeisImage"))
        assertTrue(AnimatedMediaExtractor.isAnimatedControllerValueClassName("com.example.AnimatedAvifImage"))
    }

    @Test
    fun `isUnsupportedVvcStillImage and detectStaticOriginalImageExt reject Douyin ftypvvic and animated ftypmsf1`() {
        // Real Douyin VVC/H.266 still image header captured on device (ftypvvic)
        val douyinVvc = hexToBytes(
            "000000186674797076766963000000006d69663176766963000000206d657461"
        )
        assertTrue(AnimatedMediaExtractor.isUnsupportedVvcStillImage(douyinVvc))
        assertNull(AnimatedMediaExtractor.detectStaticOriginalImageExt(douyinVvc))

        // Compatible brand vvc1/vvi1 also rejected
        val vvcCompat = hexToBytes(
            "0000001c667479706d696631000000006d696631767669316865696300000010"
        )
        assertTrue(AnimatedMediaExtractor.isUnsupportedVvcStillImage(vvcCompat))
        assertNull(AnimatedMediaExtractor.detectStaticOriginalImageExt(vvcCompat))

        // Animated HEIF sequence (msf1) is not a static original image
        val douyinMsf1 = hexToBytes(
            "00000018667479706d736631000000006d73663168657663000003c96d6f6f76"
        )
        assertFalse(AnimatedMediaExtractor.isUnsupportedVvcStillImage(douyinMsf1))
        assertNull(AnimatedMediaExtractor.detectStaticOriginalImageExt(douyinMsf1))

        // Standard static HEIC, JPEG, PNG, static WebP remain accepted
        val staticHeic = hexToBytes(
            "0000001c6674797068656963000000006d69663168656963000000006d657461"
        )
        assertFalse(AnimatedMediaExtractor.isUnsupportedVvcStillImage(staticHeic))
        assertEquals("heic", AnimatedMediaExtractor.detectStaticOriginalImageExt(staticHeic))

        val jpg = ByteArray(20).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte()
            this[3] = 0xE0.toByte()
        }
        assertEquals("jpg", AnimatedMediaExtractor.detectStaticOriginalImageExt(jpg))

        val png = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
        )
        assertEquals("png", AnimatedMediaExtractor.detectStaticOriginalImageExt(png))

        val staticWebp = "RIFF1234WEBPVP8 0000000000".toByteArray(Charsets.US_ASCII)
        assertEquals("webp", AnimatedMediaExtractor.detectStaticOriginalImageExt(staticWebp))
    }

    @Test
    fun `selectFadeDrawableLayerIndices strictly picks actual image index 2 for Fresco FadeDrawable`() {
        // Standard 6-layer Fresco FadeDrawable: 0=bg, 1=placeholder, 2=actual, 3=progress, 4=retry, 5=failure
        assertEquals(
            listOf(2),
            AnimatedMediaExtractor.selectFadeDrawableLayerIndices(
                layerCount = 6,
                isFrescoFade = true,
                isLayerOn = booleanArrayOf(true, true, true, true, false, false),
                alphas = intArrayOf(255, 255, 255, 255, 0, 0)
            )
        )
        // When actual image layer 2 is off or alpha=0, do NOT fall back to placeholder/progress shield GIF layers!
        assertEquals(
            emptyList<Int>(),
            AnimatedMediaExtractor.selectFadeDrawableLayerIndices(
                layerCount = 6,
                isFrescoFade = true,
                isLayerOn = booleanArrayOf(false, true, false, true, false, false),
                alphas = intArrayOf(0, 255, 0, 255, 0, 0)
            )
        )
        assertEquals(
            emptyList<Int>(),
            AnimatedMediaExtractor.selectFadeDrawableLayerIndices(
                layerCount = 6,
                isFrescoFade = true,
                isLayerOn = booleanArrayOf(false, true, true, true, false, false),
                alphas = intArrayOf(0, 255, 0, 255, 0, 0)
            )
        )
        // Non-Fresco LayerDrawable keeps visible layers with index 2 prioritized
        assertEquals(
            listOf(2, 0),
            AnimatedMediaExtractor.selectFadeDrawableLayerIndices(
                layerCount = 3,
                isFrescoFade = false,
                isLayerOn = booleanArrayOf(true, false, true),
                alphas = intArrayOf(255, 0, 255)
            )
        )
    }

    @Test
    fun `parseAnimatedDimensions and isTinyIconGifForLargeView block Douyin 156x156 shield GIF on large views`() {
        // GIF89a with width=156 (0x009C LE) and height=156 (0x009C LE)
        val douyinShieldGif = byteArrayOf(
            'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
            '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte(),
            0x9C.toByte(), 0x00, 0x9C.toByte(), 0x00,
            0xF7.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00
        )
        assertEquals(156 to 156, AnimatedMediaExtractor.parseAnimatedDimensions(douyinShieldGif, "gif"))
        assertTrue(AnimatedMediaExtractor.isTinyIconGifForLargeView(156, 156, 1080, 1440))
        assertTrue(AnimatedMediaExtractor.isTinyIconGifForLargeView(156, 156, 300, 300))
        // Small emoji/sticker view itself (< 300px) should still allow 156x156
        assertFalse(AnimatedMediaExtractor.isTinyIconGifForLargeView(156, 156, 160, 160))
        // Normal animated sticker >= 200px is allowed on large views
        assertFalse(AnimatedMediaExtractor.isTinyIconGifForLargeView(240, 240, 1080, 1440))

        // Animated WebP VP8X with canvas 320x240 (stored as w-1=319=0x013F, h-1=239=0x00EF)
        val webpVp8x = ByteArray(32).apply {
            "RIFF\u0000\u0000\u0000\u0000WEBPVP8X".toByteArray(Charsets.US_ASCII).copyInto(this)
            this[20] = 0x02
            this[24] = 0x3F; this[25] = 0x01; this[26] = 0x00
            this[27] = 0xEF.toByte(); this[28] = 0x00; this[29] = 0x00
        }
        assertEquals(320 to 240, AnimatedMediaExtractor.parseAnimatedDimensions(webpVp8x, "webp"))

        // APNG IHDR 480x360
        val ihdrData = ByteArray(13).apply {
            this[2] = 0x01; this[3] = 0xE0.toByte() // 480
            this[6] = 0x01; this[7] = 0x68.toByte() // 360
        }
        val apng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            buildPngChunk("IHDR", ihdrData) + buildPngChunk("acTL", ByteArray(8))
        assertEquals(480 to 360, AnimatedMediaExtractor.parseAnimatedDimensions(apng, "apng"))
    }

    @Test
    fun `WeakIdentityByteCache enforces entry cap byte cap LRU eviction and removal`() {
        val cache = AnimatedMediaExtractor.WeakIdentityByteCache<Any>(maxEntries = 3, maxTotalBytes = 10)
        val k1 = Any()
        val k2 = Any()
        val k3 = Any()
        val kHuge = Any()

        cache[k1] = ByteArray(4) { 1 }
        cache[k2] = ByteArray(4) { 2 }
        assertEquals(2, cache.size())
        assertEquals(8, cache.totalBytes)
        assertTrue(k1 in cache)
        assertTrue(k2 in cache)

        // Touch k1 so k2 becomes eldest
        assertNotNull(cache[k1])
        cache[k3] = ByteArray(4) { 3 }
        assertTrue(k1 in cache)
        assertFalse(k2 in cache)
        assertTrue(k3 in cache)
        assertEquals(8, cache.totalBytes)

        // Oversized entry ignored without evicting valid items
        cache[kHuge] = ByteArray(11)
        assertFalse(kHuge in cache)
        assertEquals(2, cache.size())
        assertEquals(8, cache.totalBytes)

        // Explicit removal updates totalBytes
        assertNotNull(cache.remove(k1))
        assertFalse(k1 in cache)
        assertEquals(1, cache.size())
        assertEquals(4, cache.totalBytes)
    }

    @Test
    fun `isConfirmedAnimatedObjectForTest unwraps Fresco RootDrawable ForwardingDrawable and FadeDrawable`() {
        class FakeAnimatedDrawable2
        class FakeAutoRotateDrawable
        class FakeStaticBitmapDrawable

        class FakeForwardingDrawable(private val current: Any?) {
            @Suppress("unused")
            fun getCurrent(): Any? = current
        }

        class FakeRootDrawable(private val wrapped: Any?) {
            @Suppress("unused")
            fun getDrawable(): Any? = wrapped
        }

        class FakeFadeDrawable(
            private val layers: Array<Any?>,
            @Suppress("unused") private val mIsLayerOn: BooleanArray,
            @Suppress("unused") private val mAlphas: IntArray
        ) {
            @Suppress("unused")
            fun getNumberOfLayers(): Int = layers.size

            @Suppress("unused")
            fun getDrawable(index: Int): Any? = layers.getOrNull(index)
        }

        class FakeObfuscatedFadeDrawable(
            @Suppress("unused") private val a: Array<Any?>,
            @Suppress("unused") private val mIsLayerOn: BooleanArray,
            @Suppress("unused") private val mAlphas: IntArray
        )

        // Deep Fresco hierarchy: RootDrawable -> FadeDrawable(6 layers) -> ForwardingDrawable -> AnimatedDrawable2
        val animActual = FakeForwardingDrawable(FakeForwardingDrawable(FakeAnimatedDrawable2()))
        val fadeAnimated = FakeFadeDrawable(
            layers = arrayOf(null, null, animActual, FakeAutoRotateDrawable(), null, null),
            mIsLayerOn = booleanArrayOf(false, false, true, true, false, false),
            mAlphas = intArrayOf(0, 0, 255, 255, 0, 0)
        )
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedObjectForTest(FakeRootDrawable(fadeAnimated)))

        // Loading spinner on layer 3 must NOT falsely report animated when layer 2 is static or off
        val fadeStatic = FakeFadeDrawable(
            layers = arrayOf(null, null, FakeStaticBitmapDrawable(), FakeAnimatedDrawable2(), null, null),
            mIsLayerOn = booleanArrayOf(false, false, true, true, false, false),
            mAlphas = intArrayOf(0, 0, 255, 255, 0, 0)
        )
        assertFalse(AnimatedMediaExtractor.isConfirmedAnimatedObjectForTest(FakeRootDrawable(fadeStatic)))

        // Obfuscated FadeDrawable.mLayers array still picks index 2
        val obfFade = FakeObfuscatedFadeDrawable(
            a = arrayOf(null, null, FakeAnimatedDrawable2(), null, null, null),
            mIsLayerOn = booleanArrayOf(false, false, true, false, false, false),
            mAlphas = intArrayOf(0, 0, 255, 0, 0, 0)
        )
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedObjectForTest(obfFade))

        // Direct self-cycle ForwardingDrawable must terminate cleanly
        lateinit var cycle: FakeForwardingDrawable
        cycle = FakeForwardingDrawable(null)
        val selfCycleField = FakeForwardingDrawable::class.java.getDeclaredField("current").apply { isAccessible = true }
        selfCycleField.set(cycle, cycle)
        assertFalse(AnimatedMediaExtractor.isConfirmedAnimatedObjectForTest(cycle))
    }

    private interface Animatable2Compat
    private class FakeGifImpl : Animatable2Compat
    private class FakeCrossfade(
        @Suppress("unused") private val end: Any?
    )
    private class FakeWrapper(@Suppress("unused") private val current: Any?) {
        @Suppress("unused")
        fun getCurrent(): Any? = current
    }

    @Test
    fun `isConfirmedAnimatedObjectForTest detects Animatable2Compat and unwraps CrossfadeDrawable end`() {
        // Use nested classes so JVM class names do not inherit the test method's "Animatable2" substring.
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedObjectForTest(FakeGifImpl()))
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedObjectForTest(FakeWrapper(FakeGifImpl())))
        assertFalse(AnimatedMediaExtractor.isConfirmedAnimatedObjectForTest(FakeCrossfade(null)))
    }

    @Test
    fun `normalizeCoolapkGifUrlVariants strips thumbnail suffixes and swaps scheme`() {
        val variants = AnimatedMediaExtractor.normalizeCoolapkGifUrlVariants(
            "https://image.coolapk.com/feed/2026/1229/12/abc123.gif.s.jpg?sign=1"
        )
        assertTrue("https://image.coolapk.com/feed/2026/1229/12/abc123.gif.s.jpg" in variants)
        assertTrue("https://image.coolapk.com/feed/2026/1229/12/abc123.gif" in variants)
        assertTrue("http://image.coolapk.com/feed/2026/1229/12/abc123.gif" in variants)

        val mVariants = AnimatedMediaExtractor.normalizeCoolapkGifUrlVariants(
            "http://image.coolapk.com/feed/2026/1229/12/xyz789.gif.m.jpg"
        )
        assertTrue("http://image.coolapk.com/feed/2026/1229/12/xyz789.gif" in mVariants)
        assertTrue("https://image.coolapk.com/feed/2026/1229/12/xyz789.gif" in mVariants)
    }

    @Test
    fun `upgradeThumbnailUrlToOriginal upgrades major CDN thumbnails`() {
        assertEquals(
            "https://image.coolapk.com/feed/abc.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://image.coolapk.com/feed/abc.jpg.s.jpg")
        )
        assertEquals(
            "https://wx1.sinaimg.cn/large/abc123.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://wx1.sinaimg.cn/mw690/abc123.jpg")
        )
        assertEquals(
            "https://sns-webpic-qc.xhscdn.com/2026/12/abc",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://sns-webpic-qc.xhscdn.com/2026/12/abc!nd_dft_wlteh_jpg_3")
        )
        assertEquals(
            "https://i0.hdslb.com/bfs/archive/abc.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://i0.hdslb.com/bfs/archive/abc.jpg@672w_378h_1c.webp")
        )
        assertEquals(
            "https://pic1.zhimg.com/v2-abc_r.jpg",
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://pic1.zhimg.com/v2-abc_720w.jpg")
        )
        assertNull(
            AnimatedMediaExtractor.upgradeThumbnailUrlToOriginal("https://example.com/already-original.jpg")
        )
    }
}
