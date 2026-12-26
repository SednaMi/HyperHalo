package com.hyperhalo.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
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

    private fun box(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val out = ByteArray(total)
        out[0] = ((total ushr 24) and 0xFF).toByte()
        out[1] = ((total ushr 16) and 0xFF).toByte()
        out[2] = ((total ushr 8) and 0xFF).toByte()
        out[3] = (total and 0xFF).toByte()
        type.toByteArray(Charsets.US_ASCII).copyInto(out, 4)
        payload.copyInto(out, 8)
        return out
    }

    private fun buildMinimalMp4(
        handler: String = "vide",
        codecFourcc: String = "hvc1",
        sampleCount: Int = 45,
        mdatSize: Int = 4096,
        zeroFillMdat: Boolean = false,
        includeMvex: Boolean = false,
        trailingZeroPad: Int = 0
    ): ByteArray {
        val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000isommp41".toByteArray(Charsets.ISO_8859_1))

        val hdlrPayload = ByteArray(24)
        handler.toByteArray(Charsets.US_ASCII).copyInto(hdlrPayload, 8)
        val hdlr = box("hdlr", hdlrPayload)

        val stsdPayload = ByteArray(24)
        stsdPayload[7] = 1 // entry_count = 1
        stsdPayload[11] = 16 // sample entry size = 16
        codecFourcc.toByteArray(Charsets.US_ASCII).copyInto(stsdPayload, 12)
        val stsd = box("stsd", stsdPayload)

        val stszPayload = ByteArray(12)
        stszPayload[8] = ((sampleCount ushr 24) and 0xFF).toByte()
        stszPayload[9] = ((sampleCount ushr 16) and 0xFF).toByte()
        stszPayload[10] = ((sampleCount ushr 8) and 0xFF).toByte()
        stszPayload[11] = (sampleCount and 0xFF).toByte()
        val stsz = box("stsz", stszPayload)

        val stbl = box("stbl", stsd + stsz)
        val minf = box("minf", stbl)
        val mdia = box("mdia", hdlr + minf)
        val trak = box("trak", mdia)
        val moovInner = if (includeMvex) trak + box("mvex", ByteArray(8)) else trak
        val moov = box("moov", moovInner)

        val mdatPayload = ByteArray(mdatSize)
        if (!zeroFillMdat) {
            for (i in mdatPayload.indices) mdatPayload[i] = ((i % 251) + 1).toByte()
        }
        val mdat = box("mdat", mdatPayload)

        val out = ByteArrayOutputStream()
        out.write(ftyp)
        out.write(moov)
        out.write(mdat)
        if (trailingZeroPad > 0) {
            out.write(ByteArray(trailingZeroPad))
        }
        return out.toByteArray()
    }

    @Test
    fun `inspectMp4 accepts avc1 and hvc1 and trims preallocated zero tail`() {
        val rawHvc1 = buildMinimalMp4(codecFourcc = "hvc1", trailingZeroPad = 4096)
        val info = MotionPhotoMuxer.inspectMp4(rawHvc1)
        assertTrue(info.isPlayableMotionPhotoMp4)
        assertEquals("hvc1", info.videoCodecFourcc)
        assertEquals((rawHvc1.size - 4096).toLong(), info.validByteLength)

        val trimmed = MotionPhotoMuxer.trimMp4TrailingPadding(rawHvc1)
        assertEquals(rawHvc1.size - 4096, trimmed.size)

        val rawAvc1 = buildMinimalMp4(codecFourcc = "avc1")
        val tmp = File.createTempFile("mp4_avc1_", ".mp4")
        try {
            tmp.writeBytes(rawAvc1)
            val fileInfo = MotionPhotoMuxer.inspectMp4File(tmp)
            assertTrue(fileInfo.isPlayableMotionPhotoMp4)
            assertEquals("avc1", fileInfo.videoCodecFourcc)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `inspectMp4 rejects Douyin bvc2 and rvc1 proprietary codecs, audio-only, sparse mdat, and fragmented fmp4`() {
        for (badCodec in listOf("bvc2", "vvc1", "rvc1", "av01")) {
            val bad = buildMinimalMp4(codecFourcc = badCodec)
            val info = MotionPhotoMuxer.inspectMp4(bad)
            assertTrue(info.hasVideoTrack)
            assertEquals(badCodec, info.videoCodecFourcc)
            assertFalse("Expected $badCodec to be rejected", info.isGalleryPlayableCodec)
            assertFalse("Expected $badCodec to fail playable check", info.isPlayableMotionPhotoMp4)
        }

        // Audio-only MP4 (e.g. Douyin BGM .mdl with only mp4a)
        val audioOnly = buildMinimalMp4(handler = "soun", codecFourcc = "mp4a")
        val audioInfo = MotionPhotoMuxer.inspectMp4(audioOnly)
        assertFalse(audioInfo.hasVideoTrack)
        assertFalse(audioInfo.isPlayableMotionPhotoMp4)

        // Sparse pre-allocated cache with unwritten all-zero mdat tail
        val sparse = buildMinimalMp4(codecFourcc = "hvc1", zeroFillMdat = true)
        val sparseInfo = MotionPhotoMuxer.inspectMp4(sparse)
        assertTrue(sparseInfo.isTruncated)
        assertFalse(sparseInfo.isPlayableMotionPhotoMp4)

        // Fragmented DASH fMP4 segment (mvex)
        val fragmented = buildMinimalMp4(codecFourcc = "avc1", includeMvex = true)
        val fragInfo = MotionPhotoMuxer.inspectMp4(fragmented)
        assertTrue(fragInfo.isFragmented)
        assertFalse(fragInfo.isPlayableMotionPhotoMp4)
    }
}
