package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class TempMediaStoreUriTest {

    @Test
    fun matchesOnlyExternalImagesMediaRowUris() {
        assertTrue(isTempMediaStoreUri("content://media/external/images/media/12345"))
        assertTrue(isTempMediaStoreUri("content://media/external/images/media/1"))
        assertFalse(isTempMediaStoreUri("content://media/external/images/media/"))
        assertFalse(isTempMediaStoreUri("content://media/external/images/media/abc"))
        assertFalse(isTempMediaStoreUri("content://io.github.sednami.hyperhalo.fileprovider/portal_images/share_1.jpg"))
        assertFalse(isTempMediaStoreUri(null))
        assertFalse(isTempMediaStoreUri(""))
    }

    @Test
    fun fingerprintDeduplicatesIdenticalContentAcrossDifferentPaths() {
        val dir = createTempDirectory(prefix = "hh_fp_test_").toFile()
        try {
            val smallBytes = ByteArray(1024) { (it * 31 + 7).toByte() }
            val smallA = File(dir, "stash_1.jpg").apply { writeBytes(smallBytes) }
            val smallB = File(dir, "share_1.jpg").apply { writeBytes(smallBytes) }
            assertEquals(
                computeFileFingerprint(smallA, "image/jpeg"),
                computeFileFingerprint(smallB, "image/JPEG")
            )
            assertNotEquals(
                computeFileFingerprint(smallA, "image/jpeg"),
                computeFileFingerprint(smallA, "image/png")
            )

            val largeBytesA = ByteArray(40_000) { ((it * 17) xor 0x5A).toByte() }
            val largeBytesB = largeBytesA.copyOf()
            val largeA = File(dir, "stash_large.jpg").apply { writeBytes(largeBytesA) }
            val largeB = File(dir, "share_large.jpg").apply { writeBytes(largeBytesB) }
            assertEquals(
                computeFileFingerprint(largeA, "image/jpeg"),
                computeFileFingerprint(largeB, "image/jpeg")
            )

            largeBytesB[20_000] = (largeBytesB[20_000].toInt() xor 0xFF).toByte()
            val largeDiff = File(dir, "share_large_diff.jpg").apply { writeBytes(largeBytesB) }
            assertNotEquals(
                computeFileFingerprint(largeA, "image/jpeg"),
                computeFileFingerprint(largeDiff, "image/jpeg")
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pickPrimaryShareActivitySelectsMainEntryAndSkipsSecondaryReceivers() {
        val qqCandidates = listOf(
            "com.qzone.reborn.systemshare.QzoneMoodShareJumpActivity",
            "cooperation.qqfav.widget.QfavJumpActivity",
            "com.tencent.mobileqq.activity.qfileJumpActivity",
            "com.tencent.mobileqq.activity.JumpActivity",
            "cooperation.qlink.QlinkShareJumpActivity",
            "com.tencent.mobileqq.flashtransfer.activity.QQFlashTransferJumpActivity",
            "com.qzone.reborn.systemshare.QzoneAlbumUploadJumpActivity"
        )
        assertEquals(
            "com.tencent.mobileqq.activity.JumpActivity",
            pickPrimaryShareActivity("com.tencent.mobileqq", qqCandidates)
        )

        val timCandidates = listOf(
            "cooperation.qqfav.widget.QfavJumpActivity",
            "cooperation.qlink.QlinkShareJumpActivity",
            "com.tencent.mobileqq.activity.qfileJumpActivity",
            "com.tencent.mobileqq.activity.JumpActivity"
        )
        assertEquals(
            "com.tencent.mobileqq.activity.JumpActivity",
            pickPrimaryShareActivity("com.tencent.tim", timCandidates)
        )

        assertEquals(
            "com.example.ChatShareActivity",
            pickPrimaryShareActivity(
                "com.example.app",
                listOf("com.example.FavoriteShareActivity", "com.example.ChatShareActivity")
            )
        )

        assertEquals(
            "com.only.ShareActivity",
            pickPrimaryShareActivity("com.only", listOf("com.only.ShareActivity"))
        )
        assertNull(pickPrimaryShareActivity("com.empty", emptyList()))
    }
}
