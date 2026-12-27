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
}
