package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageDeduplicatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun computeDHashFromLuma_andHammingDistanceDetectNearDuplicates() {
        val gradient = IntArray(72) { i -> (i % 9) * 20 }
        val slightlyNoisy = gradient.clone().also { it[0] = it[0] + 1 }
        val inverted = IntArray(72) { i -> (8 - (i % 9)) * 20 }

        val h1 = ImageDeduplicator.computeDHashFromLuma(gradient)
        val h2 = ImageDeduplicator.computeDHashFromLuma(slightlyNoisy)
        val h3 = ImageDeduplicator.computeDHashFromLuma(inverted)

        assertTrue(ImageDeduplicator.hammingDistance(h1, h2) <= 2)
        assertTrue(ImageDeduplicator.isDuplicate(
            ImageDeduplicator.ImageFingerprint(null, h1),
            ImageDeduplicator.ImageFingerprint(null, h2)
        ))
        assertFalse(ImageDeduplicator.isDuplicate(
            ImageDeduplicator.ImageFingerprint(null, h1),
            ImageDeduplicator.ImageFingerprint(null, h3)
        ))
    }

    @Test
    fun computeByteSha256_matchesIdenticalBytesAndRejectsDifferent() {
        val a = tempFolder.newFile("a.jpg").apply { writeBytes(ByteArray(128) { it.toByte() }) }
        val b = tempFolder.newFile("b.jpg").apply { writeBytes(ByteArray(128) { it.toByte() }) }
        val c = tempFolder.newFile("c.jpg").apply { writeBytes(ByteArray(128) { (255 - it).toByte() }) }

        val ha = ImageDeduplicator.computeByteSha256(a)
        val hb = ImageDeduplicator.computeByteSha256(b)
        val hc = ImageDeduplicator.computeByteSha256(c)

        assertNotNull(ha)
        assertEquals(ha, hb)
        assertTrue(ImageDeduplicator.isDuplicate(
            ImageDeduplicator.ImageFingerprint(ha, null),
            ImageDeduplicator.ImageFingerprint(hb, null)
        ))
        assertFalse(ImageDeduplicator.isDuplicate(
            ImageDeduplicator.ImageFingerprint(ha, null),
            ImageDeduplicator.ImageFingerprint(hc, null)
        ))
    }
}
