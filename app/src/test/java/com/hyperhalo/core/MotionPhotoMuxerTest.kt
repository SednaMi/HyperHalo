package com.hyperhalo.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MotionPhotoMuxerTest {

    private fun makeFakeJpeg(bodySize: Int = 256): ByteArray {
        val out = ByteArray(bodySize + 4)
        out[0] = 0xFF.toByte()
        out[1] = 0xD8.toByte()
        out[2] = 0xFF.toByte()
        out[3] = 0xE0.toByte()
        for (i in 4 until out.size - 2) {
            out[i] = (i and 0x7F).toByte()
        }
        out[out.size - 2] = 0xFF.toByte()
        out[out.size - 1] = 0xD9.toByte()
        return out
    }

    private fun makeFakeMp4(size: Int = 9000): ByteArray {
        val mp4 = ByteArray(size)
        mp4[0] = 0x00
        mp4[1] = 0x00
        mp4[2] = 0x00
        mp4[3] = 0x18
        "ftypmp42".toByteArray(Charsets.US_ASCII).copyInto(mp4, destinationOffset = 4)
        return mp4
    }

    @Test
    fun `mux produces valid MotionPhoto bytes and file detected by O1 check`() {
        val jpg = makeFakeJpeg(512)
        val mp4 = makeFakeMp4(9500)
        val muxed = MotionPhotoMuxer.mux(jpg, mp4, presentationTimestampUs = 123456L)
        assertNotNull(muxed)
        assertTrue(MotionPhotoMuxer.isMotionPhotoBytes(muxed!!))
        assertTrue(muxed.size > 8192)

        // Trailing bytes must exactly equal the raw MP4 payload
        val trailing = muxed.copyOfRange(muxed.size - mp4.size, muxed.size)
        assertArrayEquals(mp4, trailing)

        val tmpFile = File.createTempFile("mvimg_test_", ".jpg")
        try {
            tmpFile.writeBytes(muxed)
            assertTrue(MotionPhotoMuxer.isMotionPhotoFile(tmpFile))
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun `rejects plain JPEG and MP3 ID3 header`() {
        val plainJpeg = makeFakeJpeg(1024)
        assertFalse(MotionPhotoMuxer.isMotionPhotoBytes(plainJpeg))

        val id3 = ByteArray(32).apply {
            "ID3\u0003\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII).copyInto(this)
        }
        assertFalse(MotionPhotoMuxer.hasValidMp4Header(id3))
        assertNull(MotionPhotoMuxer.mux(plainJpeg, id3))

        val tmpPlain = File.createTempFile("plain_test_", ".jpg")
        try {
            tmpPlain.writeBytes(ByteArray(10000).also { plainJpeg.copyInto(it) })
            assertFalse(MotionPhotoMuxer.isMotionPhotoFile(tmpPlain))
        } finally {
            tmpPlain.delete()
        }
    }

    @Test
    fun `mux trims trailing junk after JPEG EOI and preserves XMP markers`() {
        val cleanJpeg = makeFakeJpeg(128)
        val dirtyJpeg = cleanJpeg + byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val mp4 = makeFakeMp4(9000)

        val muxed = MotionPhotoMuxer.mux(dirtyJpeg, mp4)!!
        assertTrue(MotionPhotoMuxer.isMotionPhotoBytes(muxed))
        val header = String(muxed, 0, minOf(muxed.size, 4096), Charsets.ISO_8859_1)
        assertTrue(header.contains("""GCamera:MotionPhoto="1""""))
        assertTrue(header.contains("""GCamera:MicroVideoOffset="${mp4.size}""""))
        assertTrue(header.contains("""Item:Length="${mp4.size}""""))
        assertArrayEquals(mp4, muxed.copyOfRange(muxed.size - mp4.size, muxed.size))
    }
}
