package com.hyperhalo.overlay

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferStationStackGeometryTest {

    private val density = 3f

    @Test
    fun singleItemReturnsNoBackLayers() {
        val layers = TransferStationController.computeDragStackLayers(
            itemCount = 1,
            frontW = 600,
            frontH = 240,
            density = density
        )
        assertTrue(layers.isEmpty())
    }

    @Test
    fun twoItemsReturnSingleCounterClockwiseProminentLayer() {
        val layers = TransferStationController.computeDragStackLayers(
            itemCount = 2,
            frontW = 600,
            frontH = 240,
            density = density
        )
        assertEquals(1, layers.size)
        val layer = layers[0]
        assertEquals(1, layer.depthIndex)
        assertEquals(0.96f, layer.scale, 0.001f)
        assertTrue("Expected prominent CCW angle <= -9.5 deg, got ${layer.rotationDeg}", layer.rotationDeg <= -9.5f)
        assertTrue("Expected clear leftward peek <= -10.5dp, got ${layer.translationXPx / density}dp", layer.translationXPx <= -10.5f * density)
        assertEquals(-12.5f * density, layer.translationYPx, 0.01f)
        assertEquals(1.0f, layer.alpha, 0.001f)
        assertTrue(layer.blurRadiusPx > 0f)
    }

    @Test
    fun threeAndMoreItemsCapAtTwoBackLayersWithOppositeAnglesAndProgressiveBlur() {
        val threeLayers = TransferStationController.computeDragStackLayers(
            itemCount = 3,
            frontW = 600,
            frontH = 240,
            density = density
        )
        val sevenLayers = TransferStationController.computeDragStackLayers(
            itemCount = 7,
            frontW = 600,
            frontH = 240,
            density = density
        )

        assertEquals(2, threeLayers.size)
        assertEquals(threeLayers, sevenLayers)

        val deepest = threeLayers[0]
        val middle = threeLayers[1]

        // Bottom-to-top Z-order: depthIndex 2 (CW, right) then depthIndex 1 (CCW, left)
        assertEquals(2, deepest.depthIndex)
        assertEquals(1, middle.depthIndex)
        assertEquals(0.92f, deepest.scale, 0.001f)
        assertEquals(0.96f, middle.scale, 0.001f)
        assertTrue("Expected prominent CW angle >= 10.8 deg, got ${deepest.rotationDeg}", deepest.rotationDeg >= 10.8f)
        assertTrue("Expected prominent CCW angle <= -9.5 deg, got ${middle.rotationDeg}", middle.rotationDeg <= -9.5f)
        assertTrue("Expected clear rightward peek >= 11dp, got ${deepest.translationXPx / density}dp", deepest.translationXPx >= 11.0f * density)
        assertTrue("Expected clear leftward peek <= -10.5dp, got ${middle.translationXPx / density}dp", middle.translationXPx <= -10.5f * density)
        assertTrue(deepest.blurRadiusPx > middle.blurRadiusPx)
        assertTrue(middle.blurRadiusPx > 0f)
        assertTrue(deepest.translationYPx < middle.translationYPx)
        assertEquals(-18.5f * density, deepest.translationYPx, 0.01f)
        assertEquals(-12.5f * density, middle.translationYPx, 0.01f)
        assertEquals(0.98f, deepest.alpha, 0.001f)
        assertEquals(1.0f, middle.alpha, 0.001f)
    }

    @Test
    fun squareCardsUseLargerAnglesThanWideCards() {
        val wide = TransferStationController.computeDragStackLayers(
            itemCount = 3,
            frontW = 720,
            frontH = 240,
            density = density
        )
        val square = TransferStationController.computeDragStackLayers(
            itemCount = 3,
            frontW = 320,
            frontH = 320,
            density = density
        )
        assertTrue(abs(square[0].rotationDeg) > abs(wide[0].rotationDeg))
        assertTrue(abs(square[1].rotationDeg) > abs(wide[1].rotationDeg))
    }

    @Test
    fun wideMixedCardBackCornerPeeksClearlyBeyondFrontBounds() {
        val frontW = (268f * density).toInt()
        val frontH = (78f * density).toInt()
        val layers = TransferStationController.computeDragStackLayers(
            itemCount = 2,
            frontW = frontW,
            frontH = frontH,
            density = density
        )
        val layer = layers.single()
        val halfW = (frontW * layer.scale) / 2.0
        val halfH = (frontH * layer.scale) / 2.0
        val rad = Math.toRadians(layer.rotationDeg.toDouble())
        // Top-right corner (+halfW, -halfH) rises upward when rotated CCW (negative angle)
        val cornerY = halfW * sin(rad) - halfH * cos(rad) + layer.translationYPx
        val frontTopY = -frontH / 2.0
        val peekAbovePx = frontTopY - cornerY
        assertTrue("Expected back card corner to peek >= 16dp above front, got ${peekAbovePx / density}dp", peekAbovePx >= 16f * density)
    }

    @Test
    fun backStackWindowSizeExceedsRotatedFrontBoundingBoxEvenAtPeakKick() {
        val cases = listOf(
            620 to 240,
            (268f * density).toInt() to (78f * density).toInt(),
            324 to 324,
            240 to 360
        )
        for ((frontW, frontH) in cases) {
            val layers = TransferStationController.computeDragStackLayers(
                itemCount = 3,
                frontW = frontW,
                frontH = frontH,
                density = density
            )
            val (winW, winH) = TransferStationController.computeBackStackWindowSize(
                frontW = frontW,
                frontH = frontH,
                layers = layers,
                density = density
            )
            val blurPad = 20f * density
            val kicks = layers.map { TransferStationController.computeArrivalKickTarget(it) }
            val maxPeakAngle = kicks.maxOf { abs(it.rotationDeg) }
            val maxRad = Math.toRadians(maxPeakAngle.toDouble())
            val rotatedW = (frontW + blurPad * 2f) * cos(maxRad) + (frontH + blurPad * 2f) * sin(maxRad)
            val rotatedH = (frontW + blurPad * 2f) * sin(maxRad) + (frontH + blurPad * 2f) * cos(maxRad)
            val maxKickShiftX = kicks.maxOf { abs(it.translationXPx) } * 2f
            val maxKickShiftY = kicks.maxOf { abs(it.translationYPx) } * 2f
            assertTrue(
                "Window width $winW must exceed peak kick rotated width ${rotatedW + maxKickShiftX} for ${frontW}x$frontH",
                winW > rotatedW + maxKickShiftX
            )
            assertTrue(
                "Window height $winH must exceed peak kick rotated height ${rotatedH + maxKickShiftY} for ${frontW}x$frontH",
                winH > rotatedH + maxKickShiftY
            )
        }
    }

    @Test
    fun backStackCardVisualSpecProvidesDistinctContrastOnWhiteAndDarkBackdrops() {
        val light1 = TransferStationController.resolveBackStackCardVisualSpec(isDark = false, depthIndex = 1)
        val light2 = TransferStationController.resolveBackStackCardVisualSpec(isDark = false, depthIndex = 2)
        val dark1 = TransferStationController.resolveBackStackCardVisualSpec(isDark = true, depthIndex = 1)
        val dark2 = TransferStationController.resolveBackStackCardVisualSpec(isDark = true, depthIndex = 2)

        // Light mode back cards must NOT blend into pure white (#FFFFFF), and depth 2 steps down darker than depth 1
        fun luma(argb: Int): Int {
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return (r * 299 + g * 587 + b * 114) / 1000
        }
        assertTrue("Light depth 1 fill must be clearly tinted below pure white", luma(light1.textFillColor) <= 244)
        assertTrue("Light depth 2 fill must step down below depth 1", luma(light2.textFillColor) < luma(light1.textFillColor))
        assertTrue("Light depth 1 fill must stay nearly opaque", ((light1.textFillColor ushr 24) and 0xFF) >= 0xF0)
        assertTrue("Light depth 2 fill must stay nearly opaque", ((light2.textFillColor ushr 24) and 0xFF) >= 0xEE)

        // Dark mode depth 2 steps down darker than depth 1
        assertTrue("Dark depth 2 fill must step down below depth 1", luma(dark2.textFillColor) < luma(dark1.textFillColor))

        // Crisp 1dp borders and elevated drop/contact shadows must have clear alpha in both themes
        assertTrue(((light1.borderStrokeColor ushr 24) and 0xFF) >= 0x2E)
        assertTrue(((dark1.borderStrokeColor ushr 24) and 0xFF) >= 0x55)
        assertTrue(((light1.dropShadowColor ushr 24) and 0xFF) >= 0x45)
        assertTrue(((dark1.dropShadowColor ushr 24) and 0xFF) >= 0x75)
        assertTrue(((light1.frontContactShadowColor ushr 24) and 0xFF) >= 0x4A)
        assertTrue(((dark1.frontContactShadowColor ushr 24) and 0xFF) >= 0x85)
    }

    @Test
    fun arrivalKickTargetExpandsOutwardPreservingRotationSign() {
        val layers = TransferStationController.computeDragStackLayers(
            itemCount = 3,
            frontW = 600,
            frontH = 240,
            density = density
        )
        for (layer in layers) {
            val kick = TransferStationController.computeArrivalKickTarget(layer)
            assertEquals(layer.translationXPx * 1.16f, kick.translationXPx, 0.01f)
            assertEquals(layer.translationYPx * 1.16f, kick.translationYPx, 0.01f)
            assertTrue(abs(kick.rotationDeg) > abs(layer.rotationDeg))
            assertTrue(kick.rotationDeg * layer.rotationDeg > 0f)
            assertEquals(abs(layer.rotationDeg) + 2.5f, abs(kick.rotationDeg), 0.001f)
            assertTrue(kick.scale >= 1.0f && kick.scale <= 1.05f)
        }
    }

    @Test
    fun overlayDesignTokensSpringsAndDampHelpersPreservePhysicsInvariants() {
        val standard = OverlayDesignTokens.spatialStandardSpring()
        val snappy = OverlayDesignTokens.spatialSnappySpring()
        val critical = OverlayDesignTokens.spatialCriticallyDampedSpring()
        val emphasis = OverlayDesignTokens.spatialEmphasisSpring()

        for (interp in listOf(standard, snappy, critical, emphasis)) {
            assertEquals(0f, interp.getInterpolation(0f), 1e-5f)
            assertEquals(1f, interp.getInterpolation(1f), 1e-5f)
        }
        // Critically damped spring must NEVER overshoot 1.0
        for (i in 1..50) {
            val v = critical.getInterpolation(i / 50f)
            assertTrue("Critically damped spring overshot at step $i: $v", v <= 1.0001f)
        }
        // Emphasis spring gives controlled physical bounce (~2-6%)
        val emphasisPeak = (1..50).maxOf { emphasis.getInterpolation(it / 50f) }
        assertTrue("Expected controlled emphasis overshoot in 1.01..1.08, got $emphasisPeak", emphasisPeak in 1.01f..1.08f)
        // Snappy spring accelerates faster than standard early in the curve
        assertTrue(snappy.getInterpolation(0.25f) > standard.getInterpolation(0.25f))

        // Frame-rate invariance: two 120Hz steps equal one 60Hz step
        val dt60 = 1f / 60f
        val dt120 = 1f / 120f
        val afterOne60 = 1f - OverlayDesignTokens.dampFactor(26f, dt60)
        val step120 = 1f - OverlayDesignTokens.dampFactor(26f, dt120)
        val afterTwo120 = step120 * step120
        assertEquals(afterOne60, afterTwo120, 0.001f)

        // Higher release velocity shortens snapback duration smoothly without going below floor
        val slowDur = OverlayDesignTokens.computeVelocityAdjustedDurationMs(225L, 0f, minDurationMs = 145L)
        val fastDur = OverlayDesignTokens.computeVelocityAdjustedDurationMs(225L, 2600f, minDurationMs = 145L)
        assertEquals(225L, slowDur)
        assertTrue("Expected fast flick duration < slow duration and >= 145ms, got $fastDur", fastDur in 145L until slowDur)
    }

    @Test
    fun resolveTargetItemsForClickRespectsSelectionAndFallsBackToAll() {
        val a = com.hyperhalo.core.StashItem(id = 1L, kind = com.hyperhalo.core.StashItemKind.TEXT, text = "a")
        val b = com.hyperhalo.core.StashItem(id = 2L, kind = com.hyperhalo.core.StashItemKind.TEXT, text = "b")
        val c = com.hyperhalo.core.StashItem(id = 3L, kind = com.hyperhalo.core.StashItemKind.TEXT, text = "c")
        val all = listOf(a, b, c)

        assertEquals(all, TransferStationController.resolveTargetItemsForClick(all, emptySet()))
        assertEquals(listOf(a, c), TransferStationController.resolveTargetItemsForClick(all, setOf(3L, 1L)))
        assertEquals(all, TransferStationController.resolveTargetItemsForClick(all, setOf(99L)))
        assertTrue(TransferStationController.resolveTargetItemsForClick(emptyList(), setOf(1L)).isEmpty())
    }

    @Test
    fun collectPulseSpecNeverExceedsBoundsForWindowGlass() {
        val resting = PortalOverlayController.computeCollectPulseSpec(
            isWindowGlass = true,
            restScale = 1.0f
        )
        assertTrue(resting.pulseScale < 1.0f)
        assertEquals(1.0f, resting.settleScale, 0.0001f)
        assertEquals(false, resting.allowSettleOvershoot)

        val hovering = PortalOverlayController.computeCollectPulseSpec(
            isWindowGlass = true,
            restScale = 0.88f
        )
        assertTrue(hovering.pulseScale < 0.88f)
        assertTrue(hovering.pulseScale <= 1.0f)
        assertEquals(0.88f, hovering.settleScale, 0.0001f)
        assertEquals(false, hovering.allowSettleOvershoot)
    }

    @Test
    fun collectPulseSpecExpandsWithOvershootForImageCard() {
        val resting = PortalOverlayController.computeCollectPulseSpec(
            isWindowGlass = false,
            restScale = 1.0f
        )
        assertTrue(resting.pulseScale > resting.settleScale)
        assertEquals(1.0f, resting.settleScale, 0.0001f)
        assertEquals(true, resting.allowSettleOvershoot)

        val dragging = PortalOverlayController.computeCollectPulseSpec(
            isWindowGlass = false,
            restScale = 1.05f
        )
        assertTrue(dragging.pulseScale > dragging.settleScale)
        assertEquals(1.05f, dragging.settleScale, 0.0001f)
        assertEquals(true, dragging.allowSettleOvershoot)
    }

    @Test
    fun boxBlurPreservesUniformOpaqueColor() {
        val w = 16
        val h = 12
        val color = 0xFF336699.toInt()
        val pixels = IntArray(w * h) { color }
        TransferStationController.boxBlurArgbPixels(pixels, w, h, radius = 3)
        for (p in pixels) {
            assertEquals(color, p)
        }
    }

    @Test
    fun boxBlurSmoothsHighContrastEdgeWhileStayingOpaque() {
        val w = 12
        val h = 12
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            if (x < w / 2) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        TransferStationController.boxBlurArgbPixels(pixels, w, h, radius = 2)
        for (p in pixels) {
            assertEquals(0xFF, (p ushr 24) and 0xFF)
        }
        val boundaryLeft = pixels[6 * w + 5]
        val boundaryRight = pixels[6 * w + 6]
        val rLeft = (boundaryLeft ushr 16) and 0xFF
        val rRight = (boundaryRight ushr 16) and 0xFF
        assertTrue("Expected left edge pixel to brighten, got $rLeft", rLeft in 1..254)
        assertTrue("Expected right edge pixel to darken, got $rRight", rRight in 1..254)
    }

    @Test
    fun boxBlurHandlesEdgeCasesSafely() {
        val single = intArrayOf(0xFF123456.toInt())
        TransferStationController.boxBlurArgbPixels(single, 1, 1, radius = 3)
        assertEquals(0xFF123456.toInt(), single[0])

        val untouched = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
        TransferStationController.boxBlurArgbPixels(untouched, 2, 1, radius = 0)
        assertEquals(0xFF000000.toInt(), untouched[0])
        assertEquals(0xFFFFFFFF.toInt(), untouched[1])
    }

    @Test
    fun unifiedThumbCacheKeyMatchesAcrossRowPrestageAndDragCard() {
        val path = "/cache/transfer_stash/MVIMG_stash_1.jpg"
        val rowKey = TransferStationController.buildThumbCacheKey(path, (48f * density).toInt(), density)
        val shadowKey = TransferStationController.buildThumbCacheKey(path, (52f * density).toInt(), density)
        val dragKey = TransferStationController.buildThumbCacheKey(path, (140f * density).toInt(), density)
        val prestageKey = TransferStationController.buildThumbCacheKey(path, (160f * density).toInt(), density)

        assertEquals(prestageKey, rowKey)
        assertEquals(prestageKey, shadowKey)
        assertEquals(prestageKey, dragKey)
        assertEquals("$path@${(TransferStationController.UNIFIED_THUMB_BUCKET_DP * density).toInt()}", prestageKey)
    }

    @Test
    fun inferFormatAndMimeWithoutDiskIoMatchesLivePhotoGifAndStatic() {
        val liveItem = com.hyperhalo.core.StashItem(
            id = 1L,
            kind = com.hyperhalo.core.StashItemKind.IMAGE,
            imagePath = "/cache/MVIMG_stash_1.jpg",
            payloadType = com.hyperhalo.core.PayloadType.LIVE_PHOTO,
            mimeType = "image/jpeg"
        )
        val liveFmt = TransferStationController.inferFormatWithoutDiskIo(liveItem, java.io.File(liveItem.imagePath!!))
        assertTrue(liveFmt.isLivePhoto)
        assertEquals("image/jpeg", liveFmt.mimeType)

        val gifItem = com.hyperhalo.core.StashItem(
            id = 2L,
            kind = com.hyperhalo.core.StashItemKind.IMAGE,
            imagePath = "/cache/stash_2.gif",
            payloadType = com.hyperhalo.core.PayloadType.GIF,
            mimeType = "image/gif"
        )
        val gifFmt = TransferStationController.inferFormatWithoutDiskIo(gifItem, java.io.File(gifItem.imagePath!!))
        assertTrue(gifFmt.isAnimated)
        assertEquals("image/gif", gifFmt.mimeType)

        assertEquals(
            "image/jpeg",
            PortalOverlayController.inferMimeTypeWithoutIo(com.hyperhalo.core.PayloadType.LIVE_PHOTO, "/cache/cap_1.jpg")
        )
        assertEquals(
            "image/gif",
            PortalOverlayController.inferMimeTypeWithoutIo(com.hyperhalo.core.PayloadType.GIF, "/cache/cap_2.webp")
        )
        assertEquals(
            "image/png",
            PortalOverlayController.inferMimeTypeWithoutIo(com.hyperhalo.core.PayloadType.IMAGE, "/cache/cap_3.png")
        )
        assertEquals(
            "image/heic",
            PortalOverlayController.inferMimeTypeWithoutIo(com.hyperhalo.core.PayloadType.IMAGE, "/cache/cap_4.heic")
        )

        // Un-transcoded animated WebP keeps webp container info until transcoded
        val animWebpItem = com.hyperhalo.core.StashItem(
            id = 3L,
            kind = com.hyperhalo.core.StashItemKind.IMAGE,
            imagePath = "/cache/stash_3.webp",
            payloadType = com.hyperhalo.core.PayloadType.GIF,
            mimeType = "image/webp"
        )
        val animWebpFmt = TransferStationController.inferFormatWithoutDiskIo(animWebpItem, java.io.File(animWebpItem.imagePath!!))
        assertTrue(animWebpFmt.isAnimated)
        assertEquals("webp", animWebpFmt.ext)
        assertEquals("image/webp", animWebpFmt.mimeType)

        // After prewarm transcodes WebP -> GIF, resolved format switches cleanly to image/gif
        val preparedGif = com.hyperhalo.core.AnimatedMediaConverter.PreparedMedia(
            file = java.io.File("/cache/portal_images/cap_100.gif"),
            mimeType = "image/gif"
        )
        val resolvedFmt = TransferStationController.resolvePreparedImageFormat(animWebpFmt, preparedGif)
        assertTrue(resolvedFmt.isAnimated)
        assertEquals("gif", resolvedFmt.ext)
        assertEquals("image/gif", resolvedFmt.mimeType)
    }

    @Test
    fun buildRowContentSignatureChangesOnAsyncFormatRefinement() {
        val initial = com.hyperhalo.core.StashItem(
            id = 7L,
            kind = com.hyperhalo.core.StashItemKind.IMAGE,
            imagePath = "/cache/portal_images/cap_7.jpg",
            payloadType = com.hyperhalo.core.PayloadType.IMAGE,
            mimeType = "image/jpeg"
        )
        val refinedLive = initial.copy(
            imagePath = "/cache/transfer_stash/MVIMG_stash_7.jpg",
            payloadType = com.hyperhalo.core.PayloadType.LIVE_PHOTO
        )
        val refinedGif = initial.copy(
            payloadType = com.hyperhalo.core.PayloadType.GIF,
            mimeType = "image/gif"
        )
        val initialSig = TransferStationController.buildRowContentSignature(initial)
        assertTrue(initialSig != TransferStationController.buildRowContentSignature(refinedLive))
        assertTrue(initialSig != TransferStationController.buildRowContentSignature(refinedGif))
        assertEquals(initialSig, TransferStationController.buildRowContentSignature(initial.copy()))
    }

    @Test
    fun swipeDeleteOffsetTracksOneToOneThenRubberbandsBeyondThreshold() {
        val threshold = 90f
        val rowW = 260f
        assertEquals(0f, TransferStationController.computeSwipeDeleteDisplayOffset(-20f, rowW, threshold), 0.001f)
        assertEquals(45f, TransferStationController.computeSwipeDeleteDisplayOffset(45f, rowW, threshold), 0.001f)
        assertEquals(90f, TransferStationController.computeSwipeDeleteDisplayOffset(90f, rowW, threshold), 0.001f)

        val rawOver = 180f
        val damped = TransferStationController.computeSwipeDeleteDisplayOffset(rawOver, rowW, threshold)
        assertTrue("Expected rubberband offset > threshold ($threshold), got $damped", damped > threshold)
        assertTrue("Expected rubberband offset < raw ($rawOver), got $damped", damped < rawOver)
    }

    @Test
    fun shouldCommitSwipeDeleteHonorsDistanceAndFastFlickVelocity() {
        val threshold = 90f
        assertTrue(TransferStationController.shouldCommitSwipeDelete(90f, 0f, threshold))
        assertTrue(TransferStationController.shouldCommitSwipeDelete(120f, -100f, threshold))
        assertTrue(TransferStationController.shouldCommitSwipeDelete(45f, 800f, threshold))
        org.junit.Assert.assertFalse(TransferStationController.shouldCommitSwipeDelete(45f, 200f, threshold))
        org.junit.Assert.assertFalse(TransferStationController.shouldCommitSwipeDelete(20f, 1200f, threshold))
    }

    @Test
    fun formatHeaderCountLabelReflectsSelectionAndCapacity() {
        assertEquals("3 项", TransferStationController.formatHeaderCountLabel(3, 0, maxItems = 20))
        assertEquals("已选 2/5", TransferStationController.formatHeaderCountLabel(5, 2, maxItems = 20))
        assertEquals("已满 20/20", TransferStationController.formatHeaderCountLabel(20, 0, maxItems = 20))
        assertEquals("已选 4 · 已满", TransferStationController.formatHeaderCountLabel(20, 4, maxItems = 20))
    }

    @Test
    fun stashDragFingerClearanceLiftMatchesMainPortalCurveAndSafeTopTaper() {
        // Zero lift before active drag starts (preserves anchor on initial press/lift)
        assertEquals(
            0f,
            TransferStationController.computeStashDragFingerClearanceLiftPx(
                isDragging = false,
                baseCardTopY = 900f,
                cardHeightPx = 100f * density,
                topSafeInsetPx = 44f * density,
                density = density
            ),
            0.001f
        )

        // Compact card mid-screen gets full 26dp clearance lift
        val compactLift = TransferStationController.computeStashDragFingerClearanceLiftPx(
            isDragging = true,
            baseCardTopY = 900f,
            cardHeightPx = 80f * density,
            topSafeInsetPx = 44f * density,
            density = density
        )
        assertEquals(26f * density, compactLift, 0.01f)

        // Tall card scales lift gently down (~55% at >=240dp)
        val tallLift = TransferStationController.computeStashDragFingerClearanceLiftPx(
            isDragging = true,
            baseCardTopY = 900f,
            cardHeightPx = 260f * density,
            topSafeInsetPx = 44f * density,
            density = density
        )
        assertEquals(26f * 0.55f * density, tallLift, 0.01f)

        // Near top safe inset: smoothly tapers and never pushes card above topSafeInsetPx
        val topSafe = 44f * density
        val nearTopBaseY = topSafe + 10f * density
        val nearTopLift = TransferStationController.computeStashDragFingerClearanceLiftPx(
            isDragging = true,
            baseCardTopY = nearTopBaseY,
            cardHeightPx = 80f * density,
            topSafeInsetPx = topSafe,
            density = density
        )
        assertTrue("Expected positive tapered lift near top, got $nearTopLift", nearTopLift > 0f)
        assertTrue("Expected lift < full 26dp near top, got $nearTopLift", nearTopLift < compactLift)
        assertTrue("Expected card top after lift >= topSafeInset", nearTopBaseY - nearTopLift >= topSafe - 0.01f)

        // At or above top safe inset: clamps cleanly to 0f
        assertEquals(
            0f,
            TransferStationController.computeStashDragFingerClearanceLiftPx(
                isDragging = true,
                baseCardTopY = topSafe,
                cardHeightPx = 80f * density,
                topSafeInsetPx = topSafe,
                density = density
            ),
            0.001f
        )
    }
}
