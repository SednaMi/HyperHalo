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
}
