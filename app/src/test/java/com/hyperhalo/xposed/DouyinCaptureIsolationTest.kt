package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DouyinCaptureIsolationTest {

    @Test
    fun isReusablePreExtractedMediaMatch_strictlyRequiresMatchingPositiveEventDownTime() {
        val pkg = "com.ss.android.ugc.aweme"
        val sameViewId = 123456
        val now = 10_000L

        // Exact same active touch gesture -> reusable
        assertTrue(
            isReusablePreExtractedMediaMatch(
                cachedHostPkg = pkg,
                cachedViewIdentity = sameViewId,
                cachedEventDownTime = 8_500L,
                cachedTouchX = 540f,
                cachedTouchY = 1200f,
                cachedImagePath = "/cache/portal_images/cap_slideA.jpg",
                cachedTimestampMs = 9_000L,
                reqHostPkg = pkg,
                reqViewIdentity = sameViewId,
                reqEventDownTime = 8_500L,
                reqTouchX = 540f,
                reqTouchY = 1200f,
                density = 3f,
                nowMs = now
            )
        )

        // Barometer / on-demand missing downTime (<= 0) MUST NOT reuse previous slide even at same view & coords!
        assertFalse(
            isReusablePreExtractedMediaMatch(
                cachedHostPkg = pkg,
                cachedViewIdentity = sameViewId,
                cachedEventDownTime = 8_500L,
                cachedTouchX = 540f,
                cachedTouchY = 1200f,
                cachedImagePath = "/cache/portal_images/cap_slideA.jpg",
                cachedTimestampMs = 9_000L,
                reqHostPkg = pkg,
                reqViewIdentity = sameViewId,
                reqEventDownTime = -1L,
                reqTouchX = 540f,
                reqTouchY = 1200f,
                density = 3f,
                nowMs = now
            )
        )
        assertFalse(
            isReusablePreExtractedMediaMatch(
                cachedHostPkg = pkg,
                cachedViewIdentity = sameViewId,
                cachedEventDownTime = 8_500L,
                cachedTouchX = 540f,
                cachedTouchY = 1200f,
                cachedImagePath = "/cache/portal_images/cap_slideA.jpg",
                cachedTimestampMs = 9_000L,
                reqHostPkg = pkg,
                reqViewIdentity = sameViewId,
                reqEventDownTime = 0L,
                reqTouchX = 540f,
                reqTouchY = 1200f,
                density = 3f,
                nowMs = now
            )
        )
        // Cached entry with missing downTime (<= 0) MUST NOT match!
        assertFalse(
            isReusablePreExtractedMediaMatch(
                cachedHostPkg = pkg,
                cachedViewIdentity = sameViewId,
                cachedEventDownTime = -1L,
                cachedTouchX = 540f,
                cachedTouchY = 1200f,
                cachedImagePath = "/cache/portal_images/cap_slideA.jpg",
                cachedTimestampMs = 9_000L,
                reqHostPkg = pkg,
                reqViewIdentity = sameViewId,
                reqEventDownTime = 9_500L,
                reqTouchX = 540f,
                reqTouchY = 1200f,
                density = 3f,
                nowMs = now
            )
        )
        // Swiped to Slide B (different downTime) on recycled ImageView at exact same screen coordinates -> REJECTED!
        assertFalse(
            isReusablePreExtractedMediaMatch(
                cachedHostPkg = pkg,
                cachedViewIdentity = sameViewId,
                cachedEventDownTime = 8_500L,
                cachedTouchX = 540f,
                cachedTouchY = 1200f,
                cachedImagePath = "/cache/portal_images/cap_slideA.jpg",
                cachedTimestampMs = 9_000L,
                reqHostPkg = pkg,
                reqViewIdentity = sameViewId,
                reqEventDownTime = 9_800L,
                reqTouchX = 540f,
                reqTouchY = 1200f,
                density = 3f,
                nowMs = now
            )
        )
        // Expired TTL -> REJECTED!
        assertFalse(
            isReusablePreExtractedMediaMatch(
                cachedHostPkg = pkg,
                cachedViewIdentity = sameViewId,
                cachedEventDownTime = 8_500L,
                cachedTouchX = 540f,
                cachedTouchY = 1200f,
                cachedImagePath = "/cache/portal_images/cap_slideA.jpg",
                cachedTimestampMs = 5_000L,
                reqHostPkg = pkg,
                reqViewIdentity = sameViewId,
                reqEventDownTime = 8_500L,
                reqTouchX = 540f,
                reqTouchY = 1200f,
                density = 3f,
                nowMs = now
            )
        )
    }

    @Test
    fun shouldPreservePreExtractForHorizontalDrag_invalidatesSwipesAndPreservesLongPressEdgeDrag() {
        // Quick vertical swipe in Douyin feed -> invalidate!
        assertFalse(
            shouldPreservePreExtractForHorizontalDrag(
                heldMs = 150L,
                holdThresholdMs = 680L,
                dx = 10f,
                dy = -120f,
                hasActiveLongPressTrack = true
            )
        )
        // Vertical swipe even AFTER holding thumb for 1s on Douyin feed -> invalidate!
        assertFalse(
            shouldPreservePreExtractForHorizontalDrag(
                heldMs = 1000L,
                holdThresholdMs = 680L,
                dx = 15f,
                dy = -120f,
                hasActiveLongPressTrack = true
            )
        )
        // Quick horizontal swipe in photo carousel (< holdThresholdMs) -> invalidate!
        assertFalse(
            shouldPreservePreExtractForHorizontalDrag(
                heldMs = 180L,
                holdThresholdMs = 680L,
                dx = -110f,
                dy = 5f,
                hasActiveLongPressTrack = true
            )
        )
        // Horizontal drag with no active long-press track -> invalidate!
        assertFalse(
            shouldPreservePreExtractForHorizontalDrag(
                heldMs = 900L,
                holdThresholdMs = 680L,
                dx = 110f,
                dy = 5f,
                hasActiveLongPressTrack = false
            )
        )
        // Held >= holdThresholdMs + intentional horizontal drag with active long-press track -> preserve!
        assertTrue(
            shouldPreservePreExtractForHorizontalDrag(
                heldMs = 720L,
                holdThresholdMs = 680L,
                dx = 110f,
                dy = 10f,
                hasActiveLongPressTrack = true
            )
        )
    }

    @Test
    fun shouldInvalidatePreExtractOnActionDown_detectsFreshGestureVsSameGesture() {
        // Fresh ACTION_DOWN with cached media from previous gesture -> invalidate
        assertTrue(
            shouldInvalidatePreExtractOnActionDown(
                cachedEventDownTime = 1000L,
                incomingEventDownTime = 2500L,
                hasSentBridgeMedia = false,
                lastSentBridgeDownTime = -1L
            )
        )
        // Fresh ACTION_DOWN with bridge media from previous gesture -> invalidate
        assertTrue(
            shouldInvalidatePreExtractOnActionDown(
                cachedEventDownTime = -1L,
                incomingEventDownTime = 2500L,
                hasSentBridgeMedia = true,
                lastSentBridgeDownTime = 1000L
            )
        )
        // Same gesture downTime -> keep
        assertFalse(
            shouldInvalidatePreExtractOnActionDown(
                cachedEventDownTime = 2500L,
                incomingEventDownTime = 2500L,
                hasSentBridgeMedia = true,
                lastSentBridgeDownTime = 2500L
            )
        )
    }

    @Test
    fun buildDouyinLivePhotoCacheKey_isolatesDifferentCoversEvenWithSameVid() {
        val vid = "v0300fg10000cachekeytest000001"
        val slideACov = setOf("tos-cn-i-0813/slideACoverToken001")
        val slideBCov = setOf("tos-cn-i-0813/slideBCoverToken002")

        val keyA = LivePhotoExtractor.buildDouyinLivePhotoCacheKey(listOf(vid), slideACov)
        val keyB = LivePhotoExtractor.buildDouyinLivePhotoCacheKey(listOf(vid), slideBCov)
        assertTrue(keyA.startsWith("dy:$vid|cov:"))
        assertTrue(keyB.startsWith("dy:$vid|cov:"))
        assertNotEquals(keyA, keyB)

        // Blank / too-short keys are rejected
        assertEquals("", LivePhotoExtractor.buildDouyinLivePhotoCacheKey(listOf("v1", " "), listOf("short")))
    }

    @Test
    fun douyinEngineSurfaceLifecycle_unbindsOldSurfaceOnRebindNullAndRelease() {
        val engine = Any()
        val surface1 = Any()
        val st1 = Any()
        val surface2 = Any()
        val st2 = Any()
        val vid1 = "v0d00fg10000lifecycle00000001"
        val url1 = "https://v3-dy-o.zjcdn.com/douyinvod/${vid1}_h264_720p.mp4"
        val vid2 = "v0d00fg10000lifecycle00000002"
        val url2 = "https://v3-dy-o.zjcdn.com/douyinvod/${vid2}_h264_720p.mp4"

        LivePhotoExtractor.recordSurfaceToTexture(surface1, st1)
        LivePhotoExtractor.recordSurfaceToTexture(surface2, st2)
        LivePhotoExtractor.bindDouyinEngineSurface(engine, surface1)
        LivePhotoExtractor.recordDouyinEngineMedia(
            engine,
            setOf(vid1),
            listOf(url1 to LivePhotoExtractor.CodecHint.PLAYABLE_H264)
        )
        assertEquals(setOf(vid1), LivePhotoExtractor.lookupDouyinPlayerBySurface(st1)?.vids)

        // Rebinding pooled engine to slide 2's surface MUST immediately detach slide 1's surface!
        LivePhotoExtractor.bindDouyinEngineSurface(engine, surface2)
        LivePhotoExtractor.recordDouyinEngineMedia(
            engine,
            setOf(vid2),
            listOf(url2 to LivePhotoExtractor.CodecHint.PLAYABLE_H264)
        )
        assertNull("Old slide 1 SurfaceTexture must NEVER bleed pooled engine's slide 2 video", LivePhotoExtractor.lookupDouyinPlayerBySurface(st1))
        assertNull("Old slide 1 Surface must NEVER bleed pooled engine's slide 2 video", LivePhotoExtractor.lookupDouyinPlayerBySurface(surface1))
        assertEquals(setOf(vid2), LivePhotoExtractor.lookupDouyinPlayerBySurface(st2)?.vids)

        // setSurface(null) -> unbindDouyinEngineSurface clears surface binding immediately
        LivePhotoExtractor.unbindDouyinEngineSurface(engine)
        assertNull(LivePhotoExtractor.lookupDouyinPlayerBySurface(st2))
        assertNull(LivePhotoExtractor.lookupDouyinPlayerBySurface(surface2))

        // Re-bind and test releaseDouyinEngine (release() / releaseAsync() / reset())
        LivePhotoExtractor.bindDouyinEngineSurface(engine, surface2)
        assertNotNull(LivePhotoExtractor.lookupDouyinPlayerBySurface(st2))
        LivePhotoExtractor.releaseDouyinEngine(engine)
        assertNull(LivePhotoExtractor.lookupDouyinPlayerBySurface(st2))
        assertNull(LivePhotoExtractor.lookupDouyinPlayerByEngine(engine))
    }

    @Test
    fun shouldAllowDouyinGlobalSafeFallback_blocksWhenOwnCoverTokensPresentOrNoActivePlayer() {
        // Static photo with its own Fresco cover URI -> NEVER grab global 10s MDL / preloaded video!
        assertFalse(
            LivePhotoExtractor.shouldAllowDouyinGlobalSafeFallback(
                evidence = true,
                isDouyinComment = false,
                isSmallDouyinView = false,
                douyinExactBound = false,
                hasOwnCoverTokens = true,
                hasActivePlayerSurface = true
            )
        )
        // No visible overlapping player surface -> NEVER grab global 10s MDL!
        assertFalse(
            LivePhotoExtractor.shouldAllowDouyinGlobalSafeFallback(
                evidence = true,
                isDouyinComment = false,
                isSmallDouyinView = false,
                douyinExactBound = false,
                hasOwnCoverTokens = false,
                hasActivePlayerSurface = false
            )
        )
        // Visible sibling cover (e.g. AssembleScaleView on top of background TextureView) with
        // unmatched Fresco URI -> NEVER pull global recent video!
        assertFalse(
            LivePhotoExtractor.shouldAllowDouyinGlobalSafeFallback(
                evidence = true,
                isDouyinComment = false,
                isSmallDouyinView = false,
                douyinExactBound = false,
                hasOwnCoverTokens = false,
                hasActivePlayerSurface = true,
                hasSiblingCoverTokens = true,
                hasDouyinHookData = false
            )
        )
        // Douyin hooks already populated (cover map / vid map) yet no cover/surface/struct bound ->
        // background/recycled ViewPager player -> NEVER pull unrelated recent video!
        assertFalse(
            LivePhotoExtractor.shouldAllowDouyinGlobalSafeFallback(
                evidence = true,
                isDouyinComment = false,
                isSmallDouyinView = false,
                douyinExactBound = false,
                hasOwnCoverTokens = false,
                hasActivePlayerSurface = true,
                hasSiblingCoverTokens = false,
                hasDouyinHookData = true
            )
        )
        // Bare playing player surface with evidence, no cover tokens, and cold hooks -> allowed
        assertTrue(
            LivePhotoExtractor.shouldAllowDouyinGlobalSafeFallback(
                evidence = true,
                isDouyinComment = false,
                isSmallDouyinView = false,
                douyinExactBound = false,
                hasOwnCoverTokens = false,
                hasActivePlayerSurface = true,
                hasSiblingCoverTokens = false,
                hasDouyinHookData = false
            )
        )
    }

    @Test
    fun findDouyinCommentLivePhotoInObject_rejectsMismatchedSingleFallbackAndAwemeVideo() {
        class FakeUrlModel(@Suppress("unused") val urlList: List<String>)
        class CommentImageLiveVideoStruct(
            @Suppress("unused") val a: String,
            @Suppress("unused") val b: List<String>
        )
        class CommentImageStruct(
            @Suppress("unused") val a: FakeUrlModel,
            @Suppress("unused") val g: CommentImageLiveVideoStruct?
        )
        class Aweme(
            @Suppress("unused") val images: List<Any>?,
            @Suppress("unused") val video: CommentImageLiveVideoStruct?
        )

        val tokLive = "tos-cn-i-0813/cmtLivePhoto111111"
        val tokStatic = "tos-cn-i-0813/cmtStaticImg222222"
        val vidLive = "v0300fg10000cmtlive0000000001"
        val urlLive = "https://v3-dy-o.zjcdn.com/video/tos/${vidLive}_540p.mp4"

        val singleLiveComment = CommentImageStruct(
            FakeUrlModel(listOf("https://p3-sign.douyinpic.com/$tokLive.image")),
            CommentImageLiveVideoStruct(vidLive, listOf(urlLive))
        )

        // Touched a DIFFERENT static comment image with its own cover token -> MUST NOT bleed singleLiveComment!
        val bledComment = LivePhotoExtractor.findDouyinCommentLivePhotoInObject(
            roots = listOf(singleLiveComment),
            ownCoverTokens = LivePhotoExtractor.extractDouyinCoverTokens("https://p3-sign.douyinpic.com/$tokStatic.image")
        )
        assertNull("Static comment photo must not inherit sibling CommentImageStruct's live video", bledComment)

        // Parent Aweme video in comment sheet container -> MUST NOT bleed onto static comment image!
        val mainPostAweme = Aweme(
            images = emptyList(),
            video = CommentImageLiveVideoStruct(vidLive, listOf(urlLive))
        )
        val bledAweme = LivePhotoExtractor.findDouyinCommentLivePhotoInObject(
            roots = listOf(mainPostAweme),
            ownCoverTokens = LivePhotoExtractor.extractDouyinCoverTokens("https://p3-sign.douyinpic.com/$tokStatic.image")
        )
        assertNull("Static comment photo must not inherit main post Aweme.video", bledAweme)
    }

    @Test
    fun animatedMediaExtractor_visualValidationAndDouyinOwnUrlParentScanGuard() {
        val baseHash = 0x3C3C3C3C3C3C3C3CL
        // Visually consistent candidate for displayed bitmap -> accepted
        assertTrue(
            AnimatedMediaExtractor.shouldAcceptStaticFileForDisplayedBitmap(
                displayedW = 540,
                displayedH = 960,
                displayedDHash = baseHash,
                candidateW = 1080,
                candidateH = 1920,
                candidateDHash = baseHash xor 0b101L
            )
        )
        // Recycled drawable / mismatched Fresco .cnt with totally different dHash -> rejected!
        assertFalse(
            AnimatedMediaExtractor.shouldAcceptStaticFileForDisplayedBitmap(
                displayedW = 540,
                displayedH = 960,
                displayedDHash = baseHash,
                candidateW = 1080,
                candidateH = 1920,
                candidateDHash = baseHash.inv()
            )
        )
        // Uniform placeholder (dHash == 0L) or missing bitmap -> allowed so real file isn't blocked
        assertTrue(
            AnimatedMediaExtractor.shouldAcceptStaticFileForDisplayedBitmap(
                displayedW = 540,
                displayedH = 960,
                displayedDHash = 0L,
                candidateW = 1080,
                candidateH = 1920,
                candidateDHash = baseHash
            )
        )

        // Small Douyin view that ALREADY has its own resolved URLs and no animated drawable -> skip Phase 5 parent scan!
        assertTrue(
            AnimatedMediaExtractor.shouldSkipParentScanWithOwnUrls(
                hostPkg = "com.ss.android.ugc.aweme",
                hasAnimatedDrawable = false,
                hasOwnUrls = true,
                viewW = 280,
                viewH = 280,
                screenW = 1120,
                screenH = 2436
            )
        )
        // Small Douyin chat sticker with NO own URLs -> still allow Phase 5 parent scan
        assertFalse(
            AnimatedMediaExtractor.shouldSkipParentScanWithOwnUrls(
                hostPkg = "com.ss.android.ugc.aweme",
                hasAnimatedDrawable = false,
                hasOwnUrls = false,
                viewW = 280,
                viewH = 280,
                screenW = 1120,
                screenH = 2436
            )
        )
    }
}
