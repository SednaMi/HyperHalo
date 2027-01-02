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
    fun twoItemsReturnSingleCounterClockwiseTightLayer() {
        val layers = TransferStationController.computeDragStackLayers(
            itemCount = 2,
            frontW = 600,
            frontH = 240,
            density = density
        )
        assertEquals(1, layers.size)
        val layer = layers[0]
        assertEquals(1, layer.depthIndex)
        assertTrue(layer.rotationDeg < 0f)
        assertTrue(layer.translationXPx < 0f)
        assertTrue(layer.blurRadiusPx > 0f)
        assertTrue(layer.translationYPx < 0f)
        assertTrue(abs(layer.translationYPx) <= 14f * density)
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
        assertTrue(deepest.rotationDeg > 0f)
        assertTrue(middle.rotationDeg < 0f)
        assertTrue(deepest.translationXPx > 0f)
        assertTrue(middle.translationXPx < 0f)
        assertTrue(deepest.blurRadiusPx > middle.blurRadiusPx)
        assertTrue(middle.blurRadiusPx > 0f)
        assertTrue(deepest.translationYPx < middle.translationYPx)
        assertTrue(middle.translationYPx < 0f)
        assertTrue(abs(deepest.translationYPx) <= 14f * density)
        assertTrue(abs(middle.translationYPx) <= 14f * density)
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
    fun backStackWindowSizeExceedsRotatedFrontBoundingBox() {
        val frontW = 620
        val frontH = 240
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
        val maxRad = Math.toRadians(layers.maxOf { abs(it.rotationDeg) }.toDouble())
        val rotatedW = (frontW + blurPad * 2f) * cos(maxRad) + (frontH + blurPad * 2f) * sin(maxRad)
        val rotatedH = (frontW + blurPad * 2f) * sin(maxRad) + (frontH + blurPad * 2f) * cos(maxRad)
        val maxShiftX = layers.maxOf { abs(it.translationXPx) } * 2f
        val maxShiftY = layers.maxOf { abs(it.translationYPx) } * 2f
        assertTrue(winW > rotatedW + maxShiftX)
        assertTrue(winH > rotatedH + maxShiftY)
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
}
