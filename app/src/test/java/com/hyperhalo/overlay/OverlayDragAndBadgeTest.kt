package com.hyperhalo.overlay

import com.hyperhalo.core.PayloadType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayDragAndBadgeTest {

    @Test
    fun `buildDragMimeTypes puts image wildcard and concrete image mimes before text plain`() {
        val mimes = TransferStationController.buildDragMimeTypes(
            hasText = true,
            imageMimes = listOf("image/jpeg", "image/png", "image/jpeg")
        )
        assertArrayEquals(
            arrayOf("image/*", "image/jpeg", "image/png", "text/plain"),
            mimes
        )
    }

    @Test
    fun `buildDragMimeTypes handles images only and normalizes invalid mime`() {
        val mimes = TransferStationController.buildDragMimeTypes(
            hasText = false,
            imageMimes = listOf("application/octet-stream", " image/webp ", "")
        )
        assertArrayEquals(
            arrayOf("image/*", "image/jpeg", "image/webp"),
            mimes
        )
    }

    @Test
    fun `buildDragMimeTypes handles text only and empty`() {
        assertArrayEquals(
            arrayOf("text/plain"),
            TransferStationController.buildDragMimeTypes(hasText = true, imageMimes = emptyList())
        )
        assertArrayEquals(
            emptyArray<String>(),
            TransferStationController.buildDragMimeTypes(hasText = false, imageMimes = emptyList())
        )
    }

    @Test
    fun `buildDragClipEntries separates each image URI and appends text as its own item`() {
        val entries = TransferStationController.buildDragClipEntries(
            uris = listOf("content://auth/img1.jpg", "content://auth/img2.png"),
            mergedText = "hello gemini"
        )
        assertEquals(3, entries.size)
        assertEquals("content://auth/img1.jpg", entries[0].uri)
        assertNull(entries[0].text)
        assertEquals("content://auth/img2.png", entries[1].uri)
        assertNull(entries[1].text)
        assertNull(entries[2].uri)
        assertEquals("hello gemini", entries[2].text)
    }

    @Test
    fun `buildDragClipEntries handles single text, images only, and blank text`() {
        val textOnly = TransferStationController.buildDragClipEntries(
            uris = emptyList<String>(),
            mergedText = "only text"
        )
        assertEquals(1, textOnly.size)
        assertNull(textOnly[0].uri)
        assertEquals("only text", textOnly[0].text)

        val imagesOnly = TransferStationController.buildDragClipEntries(
            uris = listOf("content://auth/a.jpg"),
            mergedText = "   "
        )
        assertEquals(1, imagesOnly.size)
        assertEquals("content://auth/a.jpg", imagesOnly[0].uri)
        assertNull(imagesOnly[0].text)
    }

    @Test
    fun `resolveDragGrantPackages includes both Gemini host and Bard for all Gemini family targets`() {
        val fromBard = TransferStationController.resolveDragGrantPackages("com.google.android.apps.bard")
        assertTrue(fromBard.contains("com.google.android.apps.bard"))
        assertTrue(fromBard.contains("com.google.android.googlequicksearchbox"))
        assertEquals(2, fromBard.size)

        val fromGsa = TransferStationController.resolveDragGrantPackages("com.google.android.googlequicksearchbox")
        assertTrue(fromGsa.contains("com.google.android.googlequicksearchbox"))
        assertTrue(fromGsa.contains("com.google.android.apps.bard"))
        assertEquals(2, fromGsa.size)

        val fromRear = TransferStationController.resolveDragGrantPackages("com.dennis.geminirear")
        assertTrue(fromRear.contains("com.dennis.geminirear"))
        assertTrue(fromRear.contains("com.google.android.googlequicksearchbox"))
        assertTrue(fromRear.contains("com.google.android.apps.bard"))
        assertEquals(3, fromRear.size)
    }

    @Test
    fun `resolveDragGrantPackages keeps non-Gemini target isolated and ignores blank`() {
        assertEquals(
            listOf("com.tencent.mm"),
            TransferStationController.resolveDragGrantPackages("com.tencent.mm")
        )
        assertTrue(TransferStationController.resolveDragGrantPackages("  ").isEmpty())
    }

    @Test
    fun `resolveMediaBadgeTag distinguishes LIVE_PHOTO, GIF, and static IMAGE`() {
        assertEquals(
            PortalOverlayController.BADGE_TAG_LIVE_PHOTO,
            PortalOverlayController.resolveMediaBadgeTag(PayloadType.LIVE_PHOTO, "foo.jpg")
        )
        assertEquals(
            PortalOverlayController.BADGE_TAG_LIVE_PHOTO,
            PortalOverlayController.resolveMediaBadgeTag(PayloadType.IMAGE, "MVIMG_20261228.jpg")
        )
        assertEquals(
            PortalOverlayController.BADGE_TAG_LIVE_PHOTO,
            PortalOverlayController.resolveMediaBadgeTag(PayloadType.IMAGE, "foo.jpg", isLivePhotoFormat = true)
        )
        assertEquals(
            PortalOverlayController.BADGE_TAG_GIF,
            PortalOverlayController.resolveMediaBadgeTag(PayloadType.GIF, "anim.webp")
        )
        assertEquals(
            PortalOverlayController.BADGE_TAG_GIF,
            PortalOverlayController.resolveMediaBadgeTag(PayloadType.IMAGE, "sticker.GIF")
        )
        assertEquals(
            PortalOverlayController.BADGE_TAG_GIF,
            PortalOverlayController.resolveMediaBadgeTag(PayloadType.IMAGE, "anim.webp", isAnimatedFormat = true)
        )
        assertEquals(
            PortalOverlayController.BADGE_TAG_LIVE_PHOTO,
            PortalOverlayController.resolveMediaBadgeTag(PayloadType.LIVE_PHOTO, "motion.gif", isAnimatedFormat = true)
        )
        assertNull(
            PortalOverlayController.resolveMediaBadgeTag(PayloadType.IMAGE, "photo.jpg")
        )
    }

    @Test
    fun `hasValidNonOversizedContentRect filters invalid tiny and fullscreen rects`() {
        assertTrue(
            PortalOverlayController.hasValidNonOversizedContentRect(
                contentLeft = 80, contentTop = 300, contentRight = 520, contentBottom = 760,
                screenW = 1080, screenH = 2400, minWidthPx = 48, minHeightPx = 40, edgeMarginPx = 6
            )
        )
        assertTrue(
            !PortalOverlayController.hasValidNonOversizedContentRect(
                contentLeft = -1, contentTop = 300, contentRight = 520, contentBottom = 760,
                screenW = 1080, screenH = 2400, minWidthPx = 48, minHeightPx = 40, edgeMarginPx = 6
            )
        )
        assertTrue(
            !PortalOverlayController.hasValidNonOversizedContentRect(
                contentLeft = 0, contentTop = 0, contentRight = 1080, contentBottom = 2300,
                screenW = 1080, screenH = 2400, minWidthPx = 48, minHeightPx = 40, edgeMarginPx = 6
            )
        )
        assertTrue(
            !PortalOverlayController.hasValidNonOversizedContentRect(
                contentLeft = 100, contentTop = 100, contentRight = 120, contentBottom = 120,
                screenW = 1080, screenH = 2400, minWidthPx = 48, minHeightPx = 40, edgeMarginPx = 6
            )
        )
    }

    @Test
    fun `resolveChargingRestartDecision locks recognized border and upgrades fallback orb`() {
        // Not charging or different session -> start new
        assertEquals(
            PortalOverlayController.Companion.ChargingRestartDecision.START_NEW,
            PortalOverlayController.resolveChargingRestartDecision(
                isCurrentlyCharging = false, activeHasLockedRect = false, isSameSession = true, incomingHasValidRect = false
            )
        )
        assertEquals(
            PortalOverlayController.Companion.ChargingRestartDecision.START_NEW,
            PortalOverlayController.resolveChargingRestartDecision(
                isCurrentlyCharging = true, activeHasLockedRect = true, isSameSession = false, incomingHasValidRect = false
            )
        )
        // Locked border NEVER downgrades to fallback circle or restarts on same session
        assertEquals(
            PortalOverlayController.Companion.ChargingRestartDecision.KEEP_AND_MERGE_PAYLOAD,
            PortalOverlayController.resolveChargingRestartDecision(
                isCurrentlyCharging = true, activeHasLockedRect = true, isSameSession = true, incomingHasValidRect = false
            )
        )
        assertEquals(
            PortalOverlayController.Companion.ChargingRestartDecision.KEEP_AND_MERGE_PAYLOAD,
            PortalOverlayController.resolveChargingRestartDecision(
                isCurrentlyCharging = true, activeHasLockedRect = true, isSameSession = true, incomingHasValidRect = true
            )
        )
        // Fallback circle upgrades when a valid border arrives, and does not flicker on another circle
        assertEquals(
            PortalOverlayController.Companion.ChargingRestartDecision.START_NEW,
            PortalOverlayController.resolveChargingRestartDecision(
                isCurrentlyCharging = true, activeHasLockedRect = false, isSameSession = true, incomingHasValidRect = true
            )
        )
        assertEquals(
            PortalOverlayController.Companion.ChargingRestartDecision.KEEP_AND_MERGE_PAYLOAD,
            PortalOverlayController.resolveChargingRestartDecision(
                isCurrentlyCharging = true, activeHasLockedRect = false, isSameSession = true, incomingHasValidRect = false
            )
        )
    }

    @Test
    fun `mergeChargingPayload preserves locked bounds while upgrading media priority`() {
        val active = com.hyperhalo.core.PortalPayload(
            type = PayloadType.IMAGE,
            text = "",
            imagePath = "/cache/thumb.jpg",
            sourcePackage = "com.ss.android.ugc.aweme",
            contentLeft = 100, contentTop = 200, contentRight = 500, contentBottom = 600,
            requireCharge = true
        )
        val incomingGif = com.hyperhalo.core.PortalPayload(
            type = PayloadType.GIF,
            text = "",
            imagePath = "/cache/orig.gif",
            sourcePackage = "com.ss.android.ugc.aweme",
            contentLeft = -1, contentTop = -1, contentRight = -1, contentBottom = -1,
            requireCharge = true
        )
        val merged = PortalOverlayController.mergeChargingPayload(
            active = active,
            incoming = incomingGif,
            activeHasLockedRect = true,
            incomingHasValidRect = false,
            acceptIncomingImage = false
        )
        assertEquals(PayloadType.GIF, merged.type)
        assertEquals("/cache/orig.gif", merged.imagePath)
        assertEquals(100, merged.contentLeft)
        assertEquals(200, merged.contentTop)
        assertEquals(500, merged.contentRight)
        assertEquals(600, merged.contentBottom)

        // Incoming lower-priority IMAGE must not downgrade GIF
        val downgraded = PortalOverlayController.mergeChargingPayload(
            active = merged,
            incoming = active,
            activeHasLockedRect = true,
            incomingHasValidRect = true,
            acceptIncomingImage = true
        )
        assertEquals(PayloadType.GIF, downgraded.type)
        assertEquals("/cache/orig.gif", downgraded.imagePath)
    }

    @Test
    fun `computeGifRecordControlPillRect stays outside safeRect and flips above near bottom`() {
        val below = PortalOverlayController.computeGifRecordControlPillRect(
            safeLeft = 200, safeTop = 400, safeRight = 800, safeBottom = 900,
            screenW = 1080, screenH = 2400,
            pillW = 300, pillH = 80,
            bottomGlowGapPx = 30, topGapPx = 24, marginPx = 24
        )
        assertTrue(below[1] >= 900 + 30)
        assertEquals(350, below[0])

        val above = PortalOverlayController.computeGifRecordControlPillRect(
            safeLeft = 200, safeTop = 1800, safeRight = 800, safeBottom = 2350,
            screenW = 1080, screenH = 2400,
            pillW = 300, pillH = 80,
            bottomGlowGapPx = 30, topGapPx = 24, marginPx = 24
        )
        assertTrue(above[3] <= 1800 - 24)
        assertEquals(350, above[0])
    }

    @Test
    fun `shouldFlashBarometerTargetBorder matches active direct capture window only`() {
        val t0 = 10_000L
        assertTrue(
            PortalOverlayController.shouldFlashBarometerTargetBorder(
                pendingUptimeMs = t0,
                nowUptimeMs = t0 + 400L,
                pendingPkg = "com.tencent.mm",
                payloadSourcePkg = "com.tencent.mm",
                requireCharge = false,
                openBigBangDirectly = false
            )
        )
        // Expired window
        assertTrue(
            !PortalOverlayController.shouldFlashBarometerTargetBorder(
                pendingUptimeMs = t0,
                nowUptimeMs = t0 + PortalOverlayController.BAROMETER_DIRECT_FLASH_WINDOW_MS + 1L,
                pendingPkg = "com.tencent.mm",
                payloadSourcePkg = "com.tencent.mm",
                requireCharge = false,
                openBigBangDirectly = false
            )
        )
        // Charging trigger or direct BigBang should not flash target border
        assertTrue(
            !PortalOverlayController.shouldFlashBarometerTargetBorder(
                pendingUptimeMs = t0,
                nowUptimeMs = t0 + 200L,
                pendingPkg = "com.tencent.mm",
                payloadSourcePkg = "com.tencent.mm",
                requireCharge = true,
                openBigBangDirectly = false
            )
        )
        assertTrue(
            !PortalOverlayController.shouldFlashBarometerTargetBorder(
                pendingUptimeMs = t0,
                nowUptimeMs = t0 + 200L,
                pendingPkg = "com.tencent.mm",
                payloadSourcePkg = "com.tencent.mm",
                requireCharge = false,
                openBigBangDirectly = true
            )
        )
        // Mismatched source package
        assertTrue(
            !PortalOverlayController.shouldFlashBarometerTargetBorder(
                pendingUptimeMs = t0,
                nowUptimeMs = t0 + 200L,
                pendingPkg = "com.tencent.mm",
                payloadSourcePkg = "com.ss.android.ugc.aweme",
                requireCharge = false,
                openBigBangDirectly = false
            )
        )
        // Cleared timestamp
        assertTrue(
            !PortalOverlayController.shouldFlashBarometerTargetBorder(
                pendingUptimeMs = 0L,
                nowUptimeMs = t0 + 200L,
                pendingPkg = "com.tencent.mm",
                payloadSourcePkg = "com.tencent.mm",
                requireCharge = false,
                openBigBangDirectly = false
            )
        )
    }

    @Test
    fun `resolveScreenCaptureFailureToast distinguishes missing root from protected screen`() {
        val rootToast = "未获取 Root 权限，请在 Root 管理器中授权 HyperHalo"
        val protectedToast = "当前画面无法截取（可能受隐私保护限制）"
        assertEquals(
            rootToast,
            PortalOverlayController.resolveScreenCaptureFailureToast("Cannot run program \"su\": error=13, Permission denied")
        )
        assertEquals(
            rootToast,
            PortalOverlayController.resolveScreenCaptureFailureToast("未获取到 Root 截屏数据（exit=127）")
        )
        assertEquals(
            protectedToast,
            PortalOverlayController.resolveScreenCaptureFailureToast("截屏图像解码失败")
        )
        assertEquals(
            protectedToast,
            PortalOverlayController.resolveScreenCaptureFailureToast(null)
        )
    }

    @Test
    fun `shouldPreResolveQqBeforeReveal gates non-charging QQ image payloads only`() {
        val qqImg = com.hyperhalo.core.PortalPayload(
            type = PayloadType.IMAGE,
            text = "",
            imagePath = "/cache/cap_1.png",
            sourcePackage = "com.tencent.mobileqq",
            requireCharge = false
        )
        assertTrue(PortalOverlayController.shouldPreResolveQqBeforeReveal(qqImg, openBigBangDirectly = false))
        assertTrue(
            PortalOverlayController.shouldPreResolveQqBeforeReveal(
                qqImg.copy(sourcePackage = "com.tencent.tim", type = PayloadType.SCREENSHOT),
                openBigBangDirectly = false
            )
        )
        assertTrue(!PortalOverlayController.shouldPreResolveQqBeforeReveal(qqImg.copy(requireCharge = true), openBigBangDirectly = false))
        assertTrue(!PortalOverlayController.shouldPreResolveQqBeforeReveal(qqImg, openBigBangDirectly = true))
        assertTrue(!PortalOverlayController.shouldPreResolveQqBeforeReveal(qqImg.copy(type = PayloadType.GIF), openBigBangDirectly = false))
        assertTrue(!PortalOverlayController.shouldPreResolveQqBeforeReveal(qqImg.copy(sourcePackage = "com.tencent.mm"), openBigBangDirectly = false))
        assertTrue(!PortalOverlayController.shouldPreResolveQqBeforeReveal(qqImg.copy(imagePath = null), openBigBangDirectly = false))
    }

    @Test
    fun `shouldKeepPinnedBarometerCardOnRelease re-pins on gentle reposition and dismisses on fast flick or open dock`() {
        assertTrue(
            PortalOverlayController.shouldKeepPinnedBarometerCardOnRelease(
                barometerMultiCapture = true,
                dockExpanded = false,
                hasActiveTarget = false,
                flickSpeedPxPerSec = 320f,
                flickDismissThresholdPxPerSec = 3000f
            )
        )
        // Fast flick dismisses
        assertTrue(
            !PortalOverlayController.shouldKeepPinnedBarometerCardOnRelease(
                barometerMultiCapture = true,
                dockExpanded = false,
                hasActiveTarget = false,
                flickSpeedPxPerSec = 3500f,
                flickDismissThresholdPxPerSec = 3000f
            )
        )
        // Open dock or non-barometer mode does not re-pin
        assertTrue(
            !PortalOverlayController.shouldKeepPinnedBarometerCardOnRelease(
                barometerMultiCapture = true,
                dockExpanded = true,
                hasActiveTarget = false,
                flickSpeedPxPerSec = 0f,
                flickDismissThresholdPxPerSec = 3000f
            )
        )
        assertTrue(
            !PortalOverlayController.shouldKeepPinnedBarometerCardOnRelease(
                barometerMultiCapture = false,
                dockExpanded = false,
                hasActiveTarget = false,
                flickSpeedPxPerSec = 0f,
                flickDismissThresholdPxPerSec = 3000f
            )
        )
    }

    @Test
    fun `AppleSpringInterpolator satisfies boundary conditions and smooth overshoot`() {
        val snappy = OverlayDesignTokens.AppleSpringInterpolator(dampingRatio = 0.82f, angularFreq = 9.5f)
        assertEquals(0f, snappy.getInterpolation(0f), 1e-5f)
        assertEquals(1f, snappy.getInterpolation(1f), 1e-5f)
        val mid = snappy.getInterpolation(0.4f)
        assertTrue("Expected smooth forward progress at t=0.4, got $mid", mid in 0.5f..1.15f)

        val bouncy = OverlayDesignTokens.AppleSpringInterpolator(dampingRatio = 0.66f, angularFreq = 10.5f)
        val peak = (1..40).maxOf { i -> bouncy.getInterpolation(i / 40f) }
        assertTrue("Expected subtle spring overshoot > 1.0, got $peak", peak > 1.01f && peak < 1.15f)
    }
}
