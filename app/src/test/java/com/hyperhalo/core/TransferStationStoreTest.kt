package com.hyperhalo.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TransferStationStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        TransferStationStore.clearAll(null)
    }

    @Test
    fun addText_dedupesRapidDuplicatesAndAllowsLaterRepeat() {
        val first = TransferStationStore.addText("第一条评论", nowMs = 1_000L)
        assertNotNull(first)
        assertEquals(1, TransferStationStore.count())

        // Rapid duplicate within 800ms ignored
        assertNull(TransferStationStore.addText("第一条评论", nowMs = 1_400L))
        assertEquals(1, TransferStationStore.count())

        // Same text after window allowed
        assertNotNull(TransferStationStore.addText("第一条评论", nowMs = 2_000L))
        assertEquals(2, TransferStationStore.count())
    }

    @Test
    fun addText_evictsOldestWhenExceedingMaxItems() {
        for (i in 1..(TransferStationStore.MAX_ITEMS + 3)) {
            TransferStationStore.addText("item-$i", nowMs = i * 1_000L)
        }
        val items = TransferStationStore.items()
        assertEquals(TransferStationStore.MAX_ITEMS, items.size)
        assertEquals("item-4", items.first().text)
        assertEquals("item-23", items.last().text)
    }

    @Test
    fun removeByIds_keepsUnselectedItemsAndMergeTextsPreservesOrder() {
        val a = TransferStationStore.addText("第一段", nowMs = 1_000L)!!
        val b = TransferStationStore.addText("第二段", nowMs = 2_000L)!!
        val c = TransferStationStore.addText("第三段", nowMs = 3_000L)!!

        assertEquals("第一段\n第三段", TransferStationStore.mergeTexts(listOf(a, c)))

        TransferStationStore.removeByIds(null, setOf(a.id, c.id))
        val remaining = TransferStationStore.items()
        assertEquals(listOf(b.id), remaining.map { it.id })
        assertEquals("第二段", remaining.first().text)

        TransferStationStore.clearAll(null)
        assertTrue(TransferStationStore.isEmpty())
    }

    @Test
    fun sessionIndex_roundTripsItemsAndRejectsCorruptInput() {
        val items = listOf(
            StashItem(
                id = 3L,
                kind = StashItemKind.TEXT,
                text = "第一行\t带制表符\n第二行 🚀",
                imagePath = null,
                payloadType = PayloadType.TEXT,
                mimeType = "text/plain",
                sourcePackage = "com.ss.android.ugc.aweme",
                createdAtMs = 1_700_000_000_000L
            ),
            StashItem(
                id = 7L,
                kind = StashItemKind.IMAGE,
                text = "",
                imagePath = "/data/user/0/io.github.sednami.hyperhalo/cache/transfer_stash/stash_7_123.jpg",
                payloadType = PayloadType.IMAGE,
                mimeType = "image/jpeg",
                sourcePackage = "com.tencent.mm",
                createdAtMs = 1_700_000_005_000L
            )
        )
        val encoded = TransferStationStore.encodeSessionIndex(
            bootCount = 42,
            nextSeq = 8L,
            items = items
        )
        val decoded = TransferStationStore.decodeSessionIndex(encoded)
        assertNotNull(decoded)
        assertEquals(42, decoded!!.bootCount)
        assertEquals(8L, decoded.nextSeq)
        assertEquals(items, decoded.items)

        assertNull(TransferStationStore.decodeSessionIndex(""))
        assertNull(TransferStationStore.decodeSessionIndex("v2\t42\t8\n"))
        assertNull(TransferStationStore.decodeSessionIndex("v1\tnotanint\t8\n"))
        assertNull(TransferStationStore.decodeSessionIndex("v1\t42\t8\n3\tTEXT\tbadcol\n"))
        assertNull(TransferStationStore.decodeSessionIndex("v1\t42\t8\n3\tTEXT\tTEXT\t100\t!!!\ta\t\tb\n"))
    }

    @Test
    fun mergeTexts_preservesCaptionsOnImageItemsInOrder() {
        val items = listOf(
            StashItem(
                id = 1L,
                kind = StashItemKind.TEXT,
                text = "开场白",
                imagePath = null,
                payloadType = PayloadType.TEXT,
                mimeType = "text/plain",
                sourcePackage = "pkg",
                createdAtMs = 1_000L
            ),
            StashItem(
                id = 2L,
                kind = StashItemKind.IMAGE,
                text = "图片附带配文",
                imagePath = "/tmp/a.jpg",
                payloadType = PayloadType.IMAGE,
                mimeType = "image/jpeg",
                sourcePackage = "pkg",
                createdAtMs = 2_000L
            ),
            StashItem(
                id = 3L,
                kind = StashItemKind.IMAGE,
                text = "   ",
                imagePath = "/tmp/b.jpg",
                payloadType = PayloadType.IMAGE,
                mimeType = "image/jpeg",
                sourcePackage = "pkg",
                createdAtMs = 3_000L
            )
        )
        assertEquals("开场白\n图片附带配文", TransferStationStore.mergeTexts(items))
    }

    @Test
    fun buildStashImageFileName_preservesMvimgPrefixForLivePhotos() {
        val liveName = TransferStationStore.buildStashImageFileName(
            id = 12L,
            nowMs = 1_700_000_123L,
            ext = "jpg",
            isLivePhoto = true
        )
        assertTrue(liveName.startsWith("MVIMG_stash_"))
        assertTrue(liveName.endsWith(".jpg"))

        val staticName = TransferStationStore.buildStashImageFileName(
            id = 12L,
            nowMs = 1_700_000_123L,
            ext = "PNG",
            isLivePhoto = false
        )
        assertEquals("stash_12_1700000123.png", staticName)

        val stagedLive = HyperFreeformLauncher.buildStagedPortalFileName(
            nowMs = 1_700_000_456L,
            seq = 3L,
            ext = "jpg",
            isLivePhoto = true
        )
        assertEquals("MVIMG_1700000456_3.jpg", stagedLive)
        val stagedGif = HyperFreeformLauncher.buildStagedPortalFileName(
            nowMs = 1_700_000_456L,
            seq = 4L,
            ext = "GIF",
            isLivePhoto = false
        )
        assertEquals("share_1700000456_4.gif", stagedGif)
    }

    @Test
    fun inferInitialImageFormat_infersWithoutDiskIo() {
        val liveByType = TransferStationStore.inferInitialImageFormat(
            PayloadType.LIVE_PHOTO,
            "cap_1.jpg",
            "jpg"
        )
        assertTrue(liveByType.isLivePhoto)
        assertEquals("image/jpeg", liveByType.mimeType)

        val liveByName = TransferStationStore.inferInitialImageFormat(
            PayloadType.IMAGE,
            "MVIMG_123_1.jpg",
            "jpg"
        )
        assertTrue(liveByName.isLivePhoto)

        val gifFmt = TransferStationStore.inferInitialImageFormat(
            PayloadType.GIF,
            "cap_2.webp",
            "webp"
        )
        assertTrue(gifFmt.isAnimated)
        assertEquals("image/gif", gifFmt.mimeType)

        val pngFmt = TransferStationStore.inferInitialImageFormat(
            PayloadType.IMAGE,
            "cap_3.png",
            "png"
        )
        assertFalse(pngFmt.isLivePhoto)
        assertFalse(pngFmt.isAnimated)
        assertEquals("image/png", pngFmt.mimeType)
    }

    @Test
    fun linkOrCopyFile_hardlinkSurvivesSourceDeletionAndCopyFallbackWorks() {
        val dir = tempFolder.newFolder("stash_link_test")
        val payload = ByteArray(4096) { (it % 251).toByte() }

        val src1 = File(dir, "MVIMG_src.jpg").apply { writeBytes(payload) }
        val dst1 = File(dir, "MVIMG_stash_1.jpg")
        assertTrue(TransferStationStore.linkOrCopyFile(src1, dst1, preferHardLink = true))
        assertTrue(dst1.isFile)
        assertArrayEquals(payload, dst1.readBytes())
        // Deleting the original portal_images file must NOT break the hardlinked stash file.
        assertTrue(src1.delete())
        assertTrue(dst1.isFile)
        assertArrayEquals(payload, dst1.readBytes())

        // Stream-copy fallback path also preserves identical bytes.
        val src2 = File(dir, "static_src.png").apply { writeBytes(payload) }
        val dst2 = File(dir, "stash_2.png")
        assertTrue(TransferStationStore.linkOrCopyFile(src2, dst2, preferHardLink = false))
        assertArrayEquals(payload, dst2.readBytes())

        // Missing source fails cleanly.
        assertFalse(TransferStationStore.linkOrCopyFile(File(dir, "missing.jpg"), File(dir, "out.jpg")))
    }

    @Test
    fun linkOrCopyFile_refreshesStaleMtimeAndProtectsSameCanonicalPath() {
        val dir = tempFolder.newFolder("stash_mtime_test")
        val payload = ByteArray(1024) { 0x5A }
        val staleMs = System.currentTimeMillis() - 120_000L
        val src = File(dir, "MVIMG_old.jpg").apply {
            writeBytes(payload)
            setLastModified(staleMs)
        }

        // Same canonical path must NOT delete src.
        assertTrue(TransferStationStore.linkOrCopyFile(src, File(dir, "./MVIMG_old.jpg")))
        assertTrue(src.isFile)
        assertArrayEquals(payload, src.readBytes())

        // Reset src to stale mtime and link to a staged destination; destination mtime must be fresh
        // so pruneOldCapturesSync cannot delete it mid-drag.
        src.setLastModified(staleMs)
        val outDir = tempFolder.newFolder("portal_prune_guard")
        // Create 2 slightly older files and link src as the 3rd file with maxFiles = 1.
        val newer1 = File(outDir, "cap_1.jpg").apply {
            writeBytes(byteArrayOf(1))
            setLastModified(System.currentTimeMillis() - 30_000L)
        }
        val newer2 = File(outDir, "cap_2.jpg").apply {
            writeBytes(byteArrayOf(2))
            setLastModified(System.currentTimeMillis() - 20_000L)
        }
        val staged = File(outDir, "MVIMG_staged.jpg")
        val beforeLinkMs = System.currentTimeMillis() - 2_000L
        assertTrue(TransferStationStore.linkOrCopyFile(src, staged, preferHardLink = true))
        assertTrue("Expected refreshed mtime on hardlink", staged.lastModified() >= beforeLinkMs)

        PortalBridgeProvider.pruneOldCapturesSync(outDir, maxFiles = 1)
        assertTrue("Newly staged hardlink must survive prune", staged.exists())
        assertFalse(newer1.exists())
        assertFalse(newer2.exists())
    }

    @Test
    fun decideImageDedup_upgradesStaticToAnimatedOrLiveAndNeverCollapsesTwoAnimatedMedia() {
        val fpA = ImageDeduplicator.ImageFingerprint(byteHashHex = "aaaa", dHash = 0x12345678L)
        val fpB = ImageDeduplicator.ImageFingerprint(byteHashHex = "bbbb", dHash = 0x12345678L) // same frame-0 dHash, different bytes
        val fpFar = ImageDeduplicator.ImageFingerprint(byteHashHex = "cccc", dHash = 0x7FFF_0000_FFFFL)

        // Exact same bytes -> always DUPLICATE
        assertEquals(
            TransferStationStore.ImageDedupDecision.DUPLICATE,
            TransferStationStore.decideImageDedup(PayloadType.GIF, PayloadType.GIF, fpA, fpA)
        )
        // Static -> GIF / LIVE_PHOTO with matching frame-0 -> UPGRADE_EXISTING
        assertEquals(
            TransferStationStore.ImageDedupDecision.UPGRADE_EXISTING,
            TransferStationStore.decideImageDedup(PayloadType.IMAGE, PayloadType.GIF, fpA, fpB)
        )
        assertEquals(
            TransferStationStore.ImageDedupDecision.UPGRADE_EXISTING,
            TransferStationStore.decideImageDedup(PayloadType.IMAGE, PayloadType.LIVE_PHOTO, fpA, fpB)
        )
        // Two different GIFs or Live Photos sharing a frame-0 -> DISTINCT (do not drop)
        assertEquals(
            TransferStationStore.ImageDedupDecision.DISTINCT,
            TransferStationStore.decideImageDedup(PayloadType.GIF, PayloadType.GIF, fpA, fpB)
        )
        assertEquals(
            TransferStationStore.ImageDedupDecision.DISTINCT,
            TransferStationStore.decideImageDedup(PayloadType.LIVE_PHOTO, PayloadType.LIVE_PHOTO, fpA, fpB)
        )
        // Thumbnail -> sharper original static (>= 1.35x size) -> UPGRADE_EXISTING
        assertEquals(
            TransferStationStore.ImageDedupDecision.UPGRADE_EXISTING,
            TransferStationStore.decideImageDedup(
                PayloadType.IMAGE,
                PayloadType.IMAGE,
                fpA,
                fpB,
                existingBytes = 50_000L,
                incomingBytes = 120_000L
            )
        )
        // Comparable static image -> DUPLICATE
        assertEquals(
            TransferStationStore.ImageDedupDecision.DUPLICATE,
            TransferStationStore.decideImageDedup(
                PayloadType.IMAGE,
                PayloadType.IMAGE,
                fpA,
                fpB,
                existingBytes = 100_000L,
                incomingBytes = 105_000L
            )
        )
        // Unrelated image -> DISTINCT
        assertEquals(
            TransferStationStore.ImageDedupDecision.DISTINCT,
            TransferStationStore.decideImageDedup(PayloadType.IMAGE, PayloadType.IMAGE, fpA, fpFar)
        )
    }

    @Test
    fun addTextWithStatus_preservesLinkPayloadTypeAndReportsRapidDuplicate() {
        val (first, firstDup) = TransferStationStore.addTextWithStatus(
            text = "https://github.com/SednaMi/HyperHalo",
            sourcePackage = "com.android.chrome",
            nowMs = 1_000L,
            payloadType = PayloadType.LINK
        )
        assertNotNull(first)
        assertFalse(firstDup)
        assertEquals(PayloadType.LINK, first!!.payloadType)

        val (second, secondDup) = TransferStationStore.addTextWithStatus(
            text = "https://github.com/SednaMi/HyperHalo",
            sourcePackage = "com.android.chrome",
            nowMs = 1_200L,
            payloadType = PayloadType.LINK
        )
        assertEquals(first.id, second?.id)
        assertTrue(secondDup)
    }
}
