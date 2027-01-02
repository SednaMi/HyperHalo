package com.hyperhalo.overlay

import com.hyperhalo.core.IntentCategory
import com.hyperhalo.core.NativeSidebarGeometry
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.RouteRule
import com.hyperhalo.core.SecondaryActions
import com.hyperhalo.core.StashItem
import com.hyperhalo.core.StashItemKind
import com.hyperhalo.core.TargetKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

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
            !PortalOverlayController.shouldPreResolveQqBeforeReveal(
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
    fun `OverlayDesignTokens maintains Apple concentric corner radius hierarchy`() {
        assertEquals(22, OverlayDesignTokens.PANEL_RADIUS_DP)
        assertEquals(13, OverlayDesignTokens.DOCK_SLOT_RADIUS_DP)
        assertEquals(OverlayDesignTokens.DOCK_SLOT_RADIUS_DP, OverlayDesignTokens.PINNED_SLOT_RADIUS_DP)
        assertEquals(14, OverlayDesignTokens.ROW_RADIUS_DP)
        assertEquals(12, OverlayDesignTokens.CHIP_BLOCK_RADIUS_DP)
        assertEquals(18, OverlayDesignTokens.CARD_RADIUS_DP)
        assertEquals(10, OverlayDesignTokens.MINI_CARD_RADIUS_DP)
        assertEquals(8, OverlayDesignTokens.THUMB_RADIUS_DP)
        assertEquals(28, OverlayDesignTokens.FLOATING_STAGE_RADIUS_DP)
        // Strict concentric relations: R_inner = R_outer - padding
        assertEquals(OverlayDesignTokens.PANEL_RADIUS_DP - 9, OverlayDesignTokens.DOCK_SLOT_RADIUS_DP)
        assertEquals(OverlayDesignTokens.PANEL_RADIUS_DP - 8, OverlayDesignTokens.ROW_RADIUS_DP)
        assertEquals(OverlayDesignTokens.ROW_RADIUS_DP - 6, OverlayDesignTokens.THUMB_RADIUS_DP)
        assertEquals(OverlayDesignTokens.PANEL_RADIUS_DP - 10, OverlayDesignTokens.CHIP_BLOCK_RADIUS_DP)
        assertEquals(OverlayDesignTokens.PANEL_RADIUS_DP, SecondaryCapsuleLayout.OUTER_RADIUS_DP)
        assertEquals(
            SecondaryCapsuleLayout.OUTER_RADIUS_DP - SecondaryCapsuleLayout.PADDING_DP,
            SecondaryCapsuleLayout.INNER_RADIUS_DP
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

    @Test
    fun `classifyCaptureMorphMode distinguishes absorb shrink and fly modes`() {
        // Card-sized target under finger -> absorb in place (no ghost shrink!)
        assertEquals(
            PortalOverlayController.Companion.CaptureMorphMode.ABSORB_IN_PLACE,
            PortalOverlayController.classifyCaptureMorphMode(
                srcLeft = 200, srcTop = 550, srcRight = 400, srcBottom = 750,
                destCX = 300, destCY = 650,
                destW = 190, destH = 190
            )
        )
        // Larger target under finger -> shrink inward into finger/card
        assertEquals(
            PortalOverlayController.Companion.CaptureMorphMode.SHRINK_INTO_FINGER,
            PortalOverlayController.classifyCaptureMorphMode(
                srcLeft = 100, srcTop = 400, srcRight = 500, srcBottom = 900,
                destCX = 300, destCY = 650,
                destW = 200, destH = 200
            )
        )
        assertEquals(
            PortalOverlayController.Companion.CaptureMorphMode.SHRINK_INTO_FINGER,
            PortalOverlayController.classifyCaptureMorphMode(
                srcLeft = 100, srcTop = 400, srcRight = 500, srcBottom = 900,
                destCX = 530, destCY = 650,
                destW = 200, destH = 200
            )
        )
        // Distant target -> HyperOS Launcher decoupled-spring flight
        assertEquals(
            PortalOverlayController.Companion.CaptureMorphMode.FLY_TO_STACK,
            PortalOverlayController.classifyCaptureMorphMode(
                srcLeft = 100, srcTop = 400, srcRight = 500, srcBottom = 900,
                destCX = 900, destCY = 1500,
                destW = 200, destH = 200
            )
        )
    }

    @Test
    fun `evaluateHyperLauncherMorphFrame and decoupled spring curves match icon-zoom physics`() {
        val start = PortalOverlayController.evaluateHyperLauncherMorphFrame(
            srcLeft = 100f, srcTop = 200f, srcRight = 500f, srcBottom = 800f,
            destCX = 800f, destCY = 1200f, destW = 200f, destH = 200f,
            srcRadius = 24f, destRadius = 54f,
            tx = 0f, ty = 0f, ts = 0f
        )
        assertEquals(100f, start.left, 0.01f)
        assertEquals(200f, start.top, 0.01f)
        assertEquals(500f, start.right, 0.01f)
        assertEquals(800f, start.bottom, 0.01f)
        assertEquals(24f, start.cornerRadius, 0.01f)

        val end = PortalOverlayController.evaluateHyperLauncherMorphFrame(
            srcLeft = 100f, srcTop = 200f, srcRight = 500f, srcBottom = 800f,
            destCX = 800f, destCY = 1200f, destW = 200f, destH = 200f,
            srcRadius = 24f, destRadius = 54f,
            tx = 1f, ty = 1f, ts = 1f
        )
        assertEquals(700f, end.left, 0.01f)
        assertEquals(1100f, end.top, 0.01f)
        assertEquals(900f, end.right, 0.01f)
        assertEquals(1300f, end.bottom, 0.01f)
        assertEquals(54f, end.cornerRadius, 0.01f)

        // Decoupled X/Y produces an organic curve (x progresses faster than y)
        val springX = OverlayDesignTokens.AppleSpringInterpolator(dampingRatio = 0.89f, angularFreq = 13.5f)
        val springY = OverlayDesignTokens.AppleSpringInterpolator(dampingRatio = 0.89f, angularFreq = 10.8f)
        val springS = OverlayDesignTokens.AppleSpringInterpolator(dampingRatio = 0.90f, angularFreq = 12.2f)
        assertEquals(0f, springX.getInterpolation(0f), 0.001f)
        assertEquals(1f, springX.getInterpolation(1f), 0.001f)
        assertEquals(0f, springY.getInterpolation(0f), 0.001f)
        assertEquals(1f, springY.getInterpolation(1f), 0.001f)
        assertEquals(0f, springS.getInterpolation(0f), 0.001f)
        assertEquals(1f, springS.getInterpolation(1f), 0.001f)
        assertTrue(springX.getInterpolation(0.35f) > springY.getInterpolation(0.35f))
        val peakX = (1..40).maxOf { springX.getInterpolation(it / 40f) }
        val peakY = (1..40).maxOf { springY.getInterpolation(it / 40f) }
        val peakS = (1..40).maxOf { springS.getInterpolation(it / 40f) }
        assertTrue("Expected near-critically-damped spring X < 1.03, got $peakX", peakX < 1.03f)
        assertTrue("Expected near-critically-damped spring Y < 1.03, got $peakY", peakY < 1.03f)
        assertTrue("Expected near-critically-damped spring S < 1.03, got $peakS", peakS < 1.03f)

        // Corner radius must clamp to min(w, h) / 2
        val clamped = PortalOverlayController.evaluateHyperLauncherMorphFrame(
            srcLeft = 0f, srcTop = 0f, srcRight = 40f, srcBottom = 40f,
            destCX = 20f, destCY = 20f, destW = 20f, destH = 10f,
            srcRadius = 30f, destRadius = 40f,
            tx = 1f, ty = 1f, ts = 1f
        )
        assertEquals(5f, clamped.cornerRadius, 0.01f)
    }

    @Test
    fun `BigBang mode header palette preserves clear contrast on light and dark backdrops`() {
        val light = BigBangPanelController.resolveModeHeaderPalette(useLightInk = false)
        assertEquals(OverlayDesignTokens.LIGHT_PRIMARY_INK, light.selectedText)
        assertTrue((light.pillStroke ushr 24) > 0)
        assertTrue((light.unselectedText ushr 24) >= 0xA0)
        assertEquals(OverlayDesignTokens.LIGHT_DIVIDER, light.divider)

        val dark = BigBangPanelController.resolveModeHeaderPalette(useLightInk = true)
        assertEquals(OverlayDesignTokens.DARK_PRIMARY_INK, dark.selectedText)
        assertTrue((dark.pillStroke ushr 24) >= 0x60)
        assertEquals(OverlayDesignTokens.DARK_DIVIDER, dark.divider)
    }

    @Test
    fun `BigBang computeSweepAutoScrollStepPx scrolls near or beyond edges when scrollable`() {
        val top = 200
        val height = 800
        val edge = 132f
        val density = 3f
        // Middle zone -> no scroll
        assertEquals(
            0,
            BigBangPanelController.computeSweepAutoScrollStepPx(
                touchRawY = 600f, viewTopOnScreen = top, viewHeight = height,
                edgeZonePx = edge, canScrollUp = true, canScrollDown = true, density = density
            )
        )
        // Near top with room to scroll up -> negative step
        val upStep = BigBangPanelController.computeSweepAutoScrollStepPx(
            touchRawY = 230f, viewTopOnScreen = top, viewHeight = height,
            edgeZonePx = edge, canScrollUp = true, canScrollDown = true, density = density
        )
        assertTrue("Expected negative scroll step near top, got $upStep", upStep < 0)
        // Cannot scroll up -> 0
        assertEquals(
            0,
            BigBangPanelController.computeSweepAutoScrollStepPx(
                touchRawY = 230f, viewTopOnScreen = top, viewHeight = height,
                edgeZonePx = edge, canScrollUp = false, canScrollDown = true, density = density
            )
        )
        // Near bottom / pulled past bottom -> positive progressive step
        val nearBottom = BigBangPanelController.computeSweepAutoScrollStepPx(
            touchRawY = 950f, viewTopOnScreen = top, viewHeight = height,
            edgeZonePx = edge, canScrollUp = true, canScrollDown = true, density = density
        )
        val pastBottom = BigBangPanelController.computeSweepAutoScrollStepPx(
            touchRawY = 1090f, viewTopOnScreen = top, viewHeight = height,
            edgeZonePx = edge, canScrollUp = true, canScrollDown = true, density = density
        )
        assertTrue("Expected positive scroll step near bottom, got $nearBottom", nearBottom > 0)
        assertTrue("Expected faster scroll past bottom ($pastBottom > $nearBottom)", pastBottom > nearBottom)
        // Cannot scroll down -> 0
        assertEquals(
            0,
            BigBangPanelController.computeSweepAutoScrollStepPx(
                touchRawY = 1090f, viewTopOnScreen = top, viewHeight = height,
                edgeZonePx = edge, canScrollUp = true, canScrollDown = false, density = density
            )
        )
    }

    @Test
    fun `shouldAcceptBarometerPressFeedback guards stale cancelled generations and overlay blocking`() {
        // Fresh initial press accepted
        assertTrue(
            PortalOverlayController.shouldAcceptBarometerPressFeedback(
                incomingGen = 3,
                incomingIsRepress = false,
                activeGen = 0,
                activeIsRepress = false,
                hasActiveView = false,
                lastCancelledGen = -1,
                lastCancelledIsRepress = false,
                overlayBlocking = false
            )
        )
        // Blocked when overlay is blocking
        assertTrue(
            !PortalOverlayController.shouldAcceptBarometerPressFeedback(
                incomingGen = 3,
                incomingIsRepress = false,
                activeGen = 0,
                activeIsRepress = false,
                hasActiveView = false,
                lastCancelledGen = -1,
                lastCancelledIsRepress = false,
                overlayBlocking = true
            )
        )
        // Late IPC for an already-cancelled generation in the SAME namespace is rejected
        assertTrue(
            !PortalOverlayController.shouldAcceptBarometerPressFeedback(
                incomingGen = 3,
                incomingIsRepress = false,
                activeGen = 0,
                activeIsRepress = false,
                hasActiveView = false,
                lastCancelledGen = 3,
                lastCancelledIsRepress = false,
                overlayBlocking = false
            )
        )
        // Same numeric generation in a DIFFERENT namespace (initial vs repress) is accepted
        assertTrue(
            PortalOverlayController.shouldAcceptBarometerPressFeedback(
                incomingGen = 3,
                incomingIsRepress = true,
                activeGen = 0,
                activeIsRepress = false,
                hasActiveView = false,
                lastCancelledGen = 3,
                lastCancelledIsRepress = false,
                overlayBlocking = false
            )
        )
        // Older generation while a newer generation is active in the same namespace is rejected
        assertTrue(
            !PortalOverlayController.shouldAcceptBarometerPressFeedback(
                incomingGen = 4,
                incomingIsRepress = true,
                activeGen = 5,
                activeIsRepress = true,
                hasActiveView = true,
                lastCancelledGen = -1,
                lastCancelledIsRepress = false,
                overlayBlocking = false
            )
        )
    }

    @Test
    fun `isCrossHookSameGesturePortalDuplicate detects cross-hook races without false positives`() {
        // Long-press requireCharge=true racing barometer direct capture within 2.5s
        assertTrue(
            PortalOverlayController.isCrossHookSameGesturePortalDuplicate(
                elapsedSinceShownMs = 350L,
                activeSourcePkg = "com.tencent.mm",
                activeTouchX = 500f,
                activeTouchY = 900f,
                incomingSourcePkg = "com.tencent.mm",
                incomingTouchX = 504f,
                incomingTouchY = 906f,
                incomingRequireCharge = true,
                maxDistancePx = 144f
            )
        )
        // Taplus async open_portal (requireCharge=false) at same anchor within 1200ms
        assertTrue(
            PortalOverlayController.isCrossHookSameGesturePortalDuplicate(
                elapsedSinceShownMs = 420L,
                activeSourcePkg = "com.tencent.mm",
                activeTouchX = 500f,
                activeTouchY = 900f,
                incomingSourcePkg = "com.tencent.mm",
                incomingTouchX = 520f,
                incomingTouchY = 910f,
                incomingRequireCharge = false,
                maxDistancePx = 144f
            )
        )
        // Distant anchor after non-charge open is NOT treated as same-gesture race
        assertTrue(
            !PortalOverlayController.isCrossHookSameGesturePortalDuplicate(
                elapsedSinceShownMs = 420L,
                activeSourcePkg = "com.tencent.mm",
                activeTouchX = 200f,
                activeTouchY = 300f,
                incomingSourcePkg = "com.tencent.mm",
                incomingTouchX = 800f,
                incomingTouchY = 1400f,
                incomingRequireCharge = false,
                maxDistancePx = 144f
            )
        )
        // Different package or expired window is NOT a race
        assertTrue(
            !PortalOverlayController.isCrossHookSameGesturePortalDuplicate(
                elapsedSinceShownMs = 300L,
                activeSourcePkg = "com.tencent.mm",
                activeTouchX = 500f,
                activeTouchY = 900f,
                incomingSourcePkg = "com.ss.android.ugc.aweme",
                incomingTouchX = 500f,
                incomingTouchY = 900f,
                incomingRequireCharge = true,
                maxDistancePx = 144f
            )
        )
        assertTrue(
            !PortalOverlayController.isCrossHookSameGesturePortalDuplicate(
                elapsedSinceShownMs = 2600L,
                activeSourcePkg = "com.tencent.mm",
                activeTouchX = 500f,
                activeTouchY = 900f,
                incomingSourcePkg = "com.tencent.mm",
                incomingTouchX = 500f,
                incomingTouchY = 900f,
                incomingRequireCharge = true,
                maxDistancePx = 144f
            )
        )
    }

    @Test
    fun `isHigherPriorityMediaUpgrade and shouldShowDuplicateCollectToast enforce silent race guard`() {
        assertTrue(PortalOverlayController.isHigherPriorityMediaUpgrade(PayloadType.IMAGE, PayloadType.GIF))
        assertTrue(PortalOverlayController.isHigherPriorityMediaUpgrade(PayloadType.IMAGE, PayloadType.LIVE_PHOTO))
        assertTrue(PortalOverlayController.isHigherPriorityMediaUpgrade(PayloadType.GIF, PayloadType.LIVE_PHOTO))
        assertTrue(!PortalOverlayController.isHigherPriorityMediaUpgrade(PayloadType.GIF, PayloadType.IMAGE))
        assertTrue(!PortalOverlayController.isHigherPriorityMediaUpgrade(PayloadType.LIVE_PHOTO, PayloadType.GIF))
        assertTrue(!PortalOverlayController.isHigherPriorityMediaUpgrade(PayloadType.IMAGE, PayloadType.IMAGE))

        // Immediate same-anchor duplicate on single-item grab MUST stay silent
        assertTrue(
            !PortalOverlayController.shouldShowDuplicateCollectToast(
                elapsedSinceShownMs = 450L,
                sameAnchorAsInitialGrab = true,
                collectedCount = 1,
                sinceLastDuplicateToastMs = 5000L
            )
        )
        // Deliberate user re-collect after silent window shows toast
        assertTrue(
            PortalOverlayController.shouldShowDuplicateCollectToast(
                elapsedSinceShownMs = 1100L,
                sameAnchorAsInitialGrab = true,
                collectedCount = 1,
                sinceLastDuplicateToastMs = 5000L
            )
        )
        // Deliberate secondary tap at a distinct anchor shows toast even early
        assertTrue(
            PortalOverlayController.shouldShowDuplicateCollectToast(
                elapsedSinceShownMs = 350L,
                sameAnchorAsInitialGrab = false,
                collectedCount = 1,
                sinceLastDuplicateToastMs = 5000L
            )
        )
        // Cooldown prevents rapid duplicate toast spam
        assertTrue(
            !PortalOverlayController.shouldShowDuplicateCollectToast(
                elapsedSinceShownMs = 2000L,
                sameAnchorAsInitialGrab = false,
                collectedCount = 2,
                sinceLastDuplicateToastMs = 600L
            )
        )
    }

    @Test
    fun `computeMagneticPullOffset smoothly attracts toward target within strict bounds`() {
        val maxPull = 30f // 10dp @ 3x
        val radius = 360f // 120dp @ 3x

        // At exact center -> zero pull
        val atCenter = PortalOverlayController.computeMagneticPullOffset(500f, 800f, 500f, 800f, maxPull, radius)
        assertEquals(0f, atCenter.x, 1e-4f)
        assertEquals(0f, atCenter.y, 1e-4f)

        // Outside influence radius -> zero pull
        val far = PortalOverlayController.computeMagneticPullOffset(100f, 800f, 500f, 800f, maxPull, radius)
        assertEquals(0f, far.x, 1e-4f)
        assertEquals(0f, far.y, 1e-4f)

        // Invalid bounds -> zero pull
        val invalid = PortalOverlayController.computeMagneticPullOffset(450f, 800f, 500f, 800f, 0f, radius)
        assertEquals(0f, invalid.x, 1e-4f)
        assertEquals(0f, invalid.y, 1e-4f)

        // Inside active zone: pulls toward target, never exceeds maxPull or 0.35*dist
        val mid = PortalOverlayController.computeMagneticPullOffset(420f, 740f, 500f, 800f, maxPull, radius)
        assertTrue("Expected positive X pull toward 500, got ${mid.x}", mid.x > 0f)
        assertTrue("Expected positive Y pull toward 800, got ${mid.y}", mid.y > 0f)
        val midDist = hypot(80f, 60f)
        val midMag = hypot(mid.x, mid.y)
        assertTrue("Pull magnitude $midMag must be strictly bounded by maxPull=$maxPull", midMag > 0f && midMag <= maxPull)
        assertTrue("Pull magnitude $midMag must stay <= 0.35 * dist ($midDist)", midMag <= midDist * 0.35f + 1e-4f)

        // Symmetry in negative direction
        val neg = PortalOverlayController.computeMagneticPullOffset(580f, 860f, 500f, 800f, maxPull, radius)
        assertEquals(-mid.x, neg.x, 1e-3f)
        assertEquals(-mid.y, neg.y, 1e-3f)

        // Outer fade zone (u > 0.72) tapers smoothly downward toward 0 near boundary
        val innerEdge = PortalOverlayController.computeMagneticPullOffset(500f - 240f, 800f, 500f, 800f, maxPull, radius)
        val nearBoundary = PortalOverlayController.computeMagneticPullOffset(500f - 340f, 800f, 500f, 800f, maxPull, radius)
        assertTrue("Expected outer fade (${nearBoundary.x} < ${innerEdge.x})", nearBoundary.x in 0f..innerEdge.x)
    }

    @Test
    fun `computeFingerClearanceLiftPx stays zero before drag scales for tall cards and tapers near top`() {
        val density = 3f
        val topSafe = 120f

        // Before dragging starts -> strictly 0 so barometer repress / multi-capture stays under finger
        assertEquals(
            0f,
            PortalOverlayController.computeFingerClearanceLiftPx(
                isDragging = false,
                baseCardTopY = 900f,
                cardHeightPx = 240f,
                topSafeInsetPx = topSafe,
                density = density
            ),
            1e-4f
        )

        // Compact card (80dp) in middle of screen -> full 26dp lift (78px @ 3x)
        val compactLift = PortalOverlayController.computeFingerClearanceLiftPx(
            isDragging = true,
            baseCardTopY = 900f,
            cardHeightPx = 80f * density,
            topSafeInsetPx = topSafe,
            density = density
        )
        assertEquals(26f * density, compactLift, 0.01f)

        // Tall card (240dp+) -> gently scaled down to 55% of base lift
        val tallLift = PortalOverlayController.computeFingerClearanceLiftPx(
            isDragging = true,
            baseCardTopY = 900f,
            cardHeightPx = 260f * density,
            topSafeInsetPx = topSafe,
            density = density
        )
        assertEquals(26f * density * 0.55f, tallLift, 0.01f)
        assertTrue(tallLift < compactLift)

        // Mid-tall card (180dp) -> strictly between tall and compact
        val midTallLift = PortalOverlayController.computeFingerClearanceLiftPx(
            isDragging = true,
            baseCardTopY = 900f,
            cardHeightPx = 180f * density,
            topSafeInsetPx = topSafe,
            density = density
        )
        assertTrue(midTallLift > tallLift && midTallLift < compactLift)

        // Smooth taper near top safe inset -> never clips under status bar
        val nearTopBaseY = topSafe + 45f
        val nearTopLift = PortalOverlayController.computeFingerClearanceLiftPx(
            isDragging = true,
            baseCardTopY = nearTopBaseY,
            cardHeightPx = 80f * density,
            topSafeInsetPx = topSafe,
            density = density
        )
        assertTrue("Expected positive tapered lift near top, got $nearTopLift", nearTopLift > 0f && nearTopLift < compactLift)
        assertTrue("Card top after lift must stay >= topSafeInset", nearTopBaseY - nearTopLift >= topSafe - 1e-3f)

        // At or above top safe inset -> 0f
        assertEquals(
            0f,
            PortalOverlayController.computeFingerClearanceLiftPx(
                isDragging = true,
                baseCardTopY = topSafe,
                cardHeightPx = 80f * density,
                topSafeInsetPx = topSafe,
                density = density
            ),
            1e-4f
        )
    }

    @Test
    fun `formatDockTooltipLabel produces concise action and dwell-hint labels`() {
        val wechat = RouteRule("wechat", "微信", "com.tencent.mm", IntentCategory.SOCIAL, "action://share", supportsImage = true)
        val amap = RouteRule("amap", "高德地图", "com.autonavi.minimap", IntentCategory.NAVIGATION, "androidamap://...")
        val bigbang = RouteRule("bigbang", "大爆炸", "", IntentCategory.SEARCH, "action://big_bang")
        val copy = RouteRule("copy", "复制", "", IntentCategory.SOCIAL, "action://copy_text")
        val stash = RouteRule("stash", "中转站", "", IntentCategory.SOCIAL, SecondaryActions.SCHEME_STASH_TRANSFER)
        val gallery = RouteRule("gallery", "相册", "", IntentCategory.MEDIA, "action://save_gallery", supportsImage = true)
        val gemini = RouteRule("gemini", "Gemini", "com.google.android.apps.bard", IntentCategory.AI, "action://share", supportsImage = true)
        val taobao = RouteRule("taobao", "淘宝", "com.taobao.taobao", IntentCategory.SHOPPING, "taobao://...", supportsImage = true)
        val chrome = RouteRule("chrome", "Chrome", "com.android.chrome", IntentCategory.SEARCH, "https://...")

        assertEquals("微信 · 发送图片", PortalOverlayController.formatDockTooltipLabel(wechat, isImagePayload = true))
        assertEquals(
            "微信 · 停顿展开更多",
            PortalOverlayController.formatDockTooltipLabel(wechat, isImagePayload = true, willExpandSecondary = true)
        )
        assertEquals("高德地图 · 导航", PortalOverlayController.formatDockTooltipLabel(amap, isImagePayload = false))
        assertEquals("大爆炸 · 识字分词", PortalOverlayController.formatDockTooltipLabel(bigbang, isImagePayload = false))
        assertEquals("大爆炸 · 识图取字", PortalOverlayController.formatDockTooltipLabel(bigbang, isImagePayload = true))
        assertEquals("暂存中转站", PortalOverlayController.formatDockTooltipLabel(stash, isImagePayload = false))
        assertEquals("暂存中转站（3项）", PortalOverlayController.formatDockTooltipLabel(stash, isImagePayload = true, collectedCount = 3))
        assertEquals("复制文字", PortalOverlayController.formatDockTooltipLabel(copy, isImagePayload = false))
        assertEquals("复制 · 停顿暂存", PortalOverlayController.formatDockTooltipLabel(copy, isImagePayload = false, willMorphCopyToStash = true))
        assertEquals("暂存中转站", PortalOverlayController.formatDockTooltipLabel(copy, isImagePayload = false, copyMorphedToStash = true))
        assertEquals("存相册", PortalOverlayController.formatDockTooltipLabel(gallery, isImagePayload = true))
        assertEquals("存相册（2张）", PortalOverlayController.formatDockTooltipLabel(gallery, isImagePayload = true, collectedCount = 2))
        assertEquals("Gemini · 识图问答", PortalOverlayController.formatDockTooltipLabel(gemini, isImagePayload = true))
        assertEquals("淘宝 · 搜同款", PortalOverlayController.formatDockTooltipLabel(taobao, isImagePayload = true))
        assertEquals("Chrome · 打开链接", PortalOverlayController.formatDockTooltipLabel(chrome, isImagePayload = false, matchReason = "网页链接"))

        val regexExpress = RouteRule("express", "菜鸟", "com.cainiao.wireless", IntentCategory.SEARCH, "cainiao://{1}", kind = TargetKind.REGEX)
        assertEquals("菜鸟 · 查快递", PortalOverlayController.formatDockTooltipLabel(regexExpress, isImagePayload = false, matchReason = "查快递"))
    }

    @Test
    fun `computeDockTooltipPosition anchors on inner side and clamps inside safe bounds`() {
        // Right dock -> tooltip opens to the left of dock
        val (rx, ry) = PortalOverlayController.computeDockTooltipPosition(
            pillW = 300,
            pillH = 96,
            slotCenterY = 900,
            dockLeft = 880,
            dockRight = 1078,
            dockOnRight = true,
            screenW = 1080,
            screenH = 2400,
            leftSafePx = 36,
            rightSafePx = 36,
            topSafePx = 120,
            bottomSafePx = 96,
            gapPx = 30
        )
        assertEquals(880 - 30 - 300, rx)
        assertEquals(900 - 48, ry)

        // Left dock near bottom edge -> tooltip opens to the right and clamps within bottom safe area
        val (lx, ly) = PortalOverlayController.computeDockTooltipPosition(
            pillW = 300,
            pillH = 96,
            slotCenterY = 2380,
            dockLeft = 22,
            dockRight = 220,
            dockOnRight = false,
            screenW = 1080,
            screenH = 2400,
            leftSafePx = 36,
            rightSafePx = 36,
            topSafePx = 120,
            bottomSafePx = 96,
            gapPx = 30
        )
        assertEquals(220 + 30, lx)
        assertEquals(2400 - 96 - 96, ly)
    }

    @Test
    fun `OverlayDesignTokens dampFactor and dwell timing constants are valid`() {
        assertEquals(0f, OverlayDesignTokens.dampFactor(18f, 0f), 1e-5f)
        val f120 = OverlayDesignTokens.dampFactor(20f, 1f / 120f)
        val f60 = OverlayDesignTokens.dampFactor(20f, 1f / 60f)
        assertTrue("Expected 0 < f120 < f60 < 1, got f120=$f120 f60=$f60", f120 > 0f && f60 > f120 && f60 < 1f)
        assertTrue(OverlayDesignTokens.DWELL_RING_FADE_OUT_MS in 60L..150L)
        assertTrue(OverlayDesignTokens.STACK_KICK_OUT_MS > 0L && OverlayDesignTokens.STACK_KICK_SETTLE_MS > 0L)
    }

    @Test
    fun `shouldSkipRedundantTriggerUpdate dedups identical updates but allows bounds count theme or recovery`() {
        val expanded = NativeSidebarGeometry.ScreenRect(920, 600, 1080, 1500)
        val collapsed = NativeSidebarGeometry.ScreenRect(940, 900, 1080, 1060)

        // Identical active trigger -> skip redundant update
        assertTrue(
            PortalOverlayController.shouldSkipRedundantTriggerUpdate(
                isTriggerShowing = true,
                lastRect = expanded,
                lastCount = 3,
                lastDark = false,
                nextRect = expanded,
                nextCount = 3,
                nextDark = false
            )
        )
        // Collapsed <-> expanded bounds change -> MUST update smoothly
        assertTrue(
            !PortalOverlayController.shouldSkipRedundantTriggerUpdate(
                isTriggerShowing = true,
                lastRect = expanded,
                lastCount = 3,
                lastDark = false,
                nextRect = collapsed,
                nextCount = 3,
                nextDark = false
            )
        )
        // After hide cleared cache (lastRect == null) -> MUST recover even if isTriggerShowing is still true mid-hide
        assertTrue(
            !PortalOverlayController.shouldSkipRedundantTriggerUpdate(
                isTriggerShowing = true,
                lastRect = null,
                lastCount = 0,
                lastDark = null,
                nextRect = expanded,
                nextCount = 3,
                nextDark = false
            )
        )
        // Count or dark-mode change -> MUST update
        assertTrue(
            !PortalOverlayController.shouldSkipRedundantTriggerUpdate(
                isTriggerShowing = true,
                lastRect = expanded,
                lastCount = 3,
                lastDark = false,
                nextRect = expanded,
                nextCount = 4,
                nextDark = false
            )
        )
        assertTrue(
            !PortalOverlayController.shouldSkipRedundantTriggerUpdate(
                isTriggerShowing = true,
                lastRect = expanded,
                lastCount = 3,
                lastDark = false,
                nextRect = expanded,
                nextCount = 3,
                nextDark = true
            )
        )
        // Not showing -> MUST show
        assertTrue(
            !PortalOverlayController.shouldSkipRedundantTriggerUpdate(
                isTriggerShowing = false,
                lastRect = expanded,
                lastCount = 3,
                lastDark = false,
                nextRect = expanded,
                nextCount = 3,
                nextDark = false
            )
        )
    }

    @Test
    fun `resolveTransferPrimarySourcePackage prefers item source package and falls back to foreground`() {
        val itemsWithPkg = listOf(
            StashItem(id = 1L, kind = StashItemKind.TEXT, text = "a", sourcePackage = ""),
            StashItem(id = 2L, kind = StashItemKind.IMAGE, imagePath = "/tmp/1.jpg", sourcePackage = "com.xingin.xhs")
        )
        assertEquals(
            "com.xingin.xhs",
            PortalOverlayController.resolveTransferPrimarySourcePackage(itemsWithPkg, "com.tencent.mm")
        )

        val itemsWithoutPkg = listOf(
            StashItem(id = 3L, kind = StashItemKind.TEXT, text = "hello", sourcePackage = "  ")
        )
        assertEquals(
            "com.tencent.mm",
            PortalOverlayController.resolveTransferPrimarySourcePackage(itemsWithoutPkg, "com.tencent.mm")
        )
    }

    @Test
    fun `formatDockTooltipLabel covers Transfer Station multi-item drag labels`() {
        val wechat = RouteRule("wechat", "微信", "com.tencent.mm", IntentCategory.SOCIAL, "action://share", supportsImage = true)
        val copy = RouteRule("copy", "复制", "", IntentCategory.SOCIAL, "action://copy_text")
        assertEquals(
            "微信 · 发送 3 张图",
            PortalOverlayController.formatDockTooltipLabel(
                rule = wechat,
                isImagePayload = true,
                collectedCount = 3,
                copyMorphedToStash = false,
                willMorphCopyToStash = false,
                willExpandSecondary = false
            )
        )
        assertEquals(
            "合并复制（2条）",
            PortalOverlayController.formatDockTooltipLabel(
                rule = copy,
                isImagePayload = false,
                collectedCount = 2,
                copyMorphedToStash = false,
                willMorphCopyToStash = false,
                willExpandSecondary = false
            )
        )
    }
}
