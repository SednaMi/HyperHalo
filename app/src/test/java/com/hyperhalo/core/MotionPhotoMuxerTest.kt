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

    private fun writeU32Be(dst: ByteArray, off: Int, value: Long) {
        dst[off] = ((value ushr 24) and 0xFFL).toByte()
        dst[off + 1] = ((value ushr 16) and 0xFFL).toByte()
        dst[off + 2] = ((value ushr 8) and 0xFFL).toByte()
        dst[off + 3] = (value and 0xFFL).toByte()
    }

    private fun buildRichTrack(
        handler: String = "vide",
        codecFourcc: String = "avc1",
        sampleCount: Int = 60,
        timescale: Long = 30_000L,
        sampleDelta: Long = 1_000L,
        width: Int = 1080,
        height: Int = 1920,
        rotationDeg: Int = 0
    ): ByteArray {
        val tkhdPayload = ByteArray(84)
        // Matrix at offset 40: [a, b, 0, c, d, 0, 0, 0, 1<<30]
        val fixedOne = 0x00010000L
        val fixedNegOne = 0xFFFF0000L
        val (a, b, c, d) = when (rotationDeg) {
            90 -> arrayOf(0L, fixedOne, fixedNegOne, 0L)
            180 -> arrayOf(fixedNegOne, 0L, 0L, fixedNegOne)
            270 -> arrayOf(0L, fixedNegOne, fixedOne, 0L)
            else -> arrayOf(fixedOne, 0L, 0L, fixedOne)
        }
        writeU32Be(tkhdPayload, 40, a)
        writeU32Be(tkhdPayload, 44, b)
        writeU32Be(tkhdPayload, 52, c)
        writeU32Be(tkhdPayload, 56, d)
        writeU32Be(tkhdPayload, 76, width.toLong() shl 16)
        writeU32Be(tkhdPayload, 80, height.toLong() shl 16)
        val tkhd = box("tkhd", tkhdPayload)

        val mdhdPayload = ByteArray(24)
        writeU32Be(mdhdPayload, 12, timescale)
        writeU32Be(mdhdPayload, 16, sampleCount.toLong() * sampleDelta)
        val mdhd = box("mdhd", mdhdPayload)

        val hdlrPayload = ByteArray(24)
        handler.toByteArray(Charsets.US_ASCII).copyInto(hdlrPayload, 8)
        val hdlr = box("hdlr", hdlrPayload)

        val stsdPayload = ByteArray(48)
        writeU32Be(stsdPayload, 4, 1L) // entry_count = 1
        writeU32Be(stsdPayload, 8, 40L) // VisualSampleEntry size
        codecFourcc.toByteArray(Charsets.US_ASCII).copyInto(stsdPayload, 12)
        stsdPayload[40] = ((width ushr 8) and 0xFF).toByte()
        stsdPayload[41] = (width and 0xFF).toByte()
        stsdPayload[42] = ((height ushr 8) and 0xFF).toByte()
        stsdPayload[43] = (height and 0xFF).toByte()
        val stsd = box("stsd", stsdPayload)

        val sttsPayload = ByteArray(16)
        writeU32Be(sttsPayload, 4, 1L)
        writeU32Be(sttsPayload, 8, sampleCount.toLong())
        writeU32Be(sttsPayload, 12, sampleDelta)
        val stts = box("stts", sttsPayload)

        val stszPayload = ByteArray(12)
        writeU32Be(stszPayload, 8, sampleCount.toLong())
        val stsz = box("stsz", stszPayload)

        val stbl = box("stbl", stsd + stts + stsz)
        val minf = box("minf", stbl)
        val mdia = box("mdia", mdhd + hdlr + minf)
        return box("trak", tkhd + mdia)
    }

    @Test
    fun `inspectMp4 parses mvhd mdhd tkhd dimensions rotation matrix and stts fps`() {
        val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000isommp41".toByteArray(Charsets.ISO_8859_1))
        val mvhdPayload = ByteArray(24)
        writeU32Be(mvhdPayload, 12, 1000L)
        writeU32Be(mvhdPayload, 16, 2500L)
        val mvhd = box("mvhd", mvhdPayload)

        // 75 samples at 30 fps => 2500ms, 1920x1080 rotated 90 degrees
        val trak = buildRichTrack(
            codecFourcc = "hvc1",
            sampleCount = 75,
            timescale = 30_000L,
            sampleDelta = 1_000L,
            width = 1920,
            height = 1080,
            rotationDeg = 90
        )
        val moov = box("moov", mvhd + trak)
        val mdatPayload = ByteArray(4096) { ((it % 251) + 1).toByte() }
        val mp4 = ftyp + moov + box("mdat", mdatPayload)

        val info = MotionPhotoMuxer.inspectMp4(mp4)
        assertTrue(info.isPlayableMotionPhotoMp4)
        assertEquals("hvc1", info.videoCodecFourcc)
        assertEquals(75, info.videoSampleCount)
        assertEquals(2500L, info.durationMs)
        assertEquals(1920, info.videoWidth)
        assertEquals(1080, info.videoHeight)
        assertEquals(90, info.rotationDeg)
        assertEquals(30f, info.videoFps, 0.5f)
    }

    @Test
    fun `inspectMp4 prefers playable multi-frame video track over preceding 1-frame thumbnail track`() {
        val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000isommp41".toByteArray(Charsets.ISO_8859_1))
        val thumbTrack = buildRichTrack(
            codecFourcc = "jpeg",
            sampleCount = 1,
            timescale = 1000L,
            sampleDelta = 100L,
            width = 320,
            height = 240
        )
        val mainTrack = buildRichTrack(
            codecFourcc = "avc1",
            sampleCount = 60,
            timescale = 30_000L,
            sampleDelta = 1_000L,
            width = 1080,
            height = 1440,
            rotationDeg = 270
        )
        val moov = box("moov", thumbTrack + mainTrack)
        val mdatPayload = ByteArray(4096) { ((it % 251) + 1).toByte() }
        val mp4 = ftyp + moov + box("mdat", mdatPayload)

        val info = MotionPhotoMuxer.inspectMp4(mp4)
        assertTrue(info.isPlayableMotionPhotoMp4)
        assertEquals("avc1", info.videoCodecFourcc)
        assertEquals(60, info.videoSampleCount)
        assertEquals(1080, info.videoWidth)
        assertEquals(1440, info.videoHeight)
        assertEquals(270, info.rotationDeg)
        assertEquals(2000L, info.durationMs)
    }

    @Test
    fun `inspectMp4File with maxLength cleanly handles 1MB preallocated XHS slot with size-0 mdat`() {
        val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000isommp41".toByteArray(Charsets.ISO_8859_1))
        val trak = buildRichTrack(codecFourcc = "hvc1", sampleCount = 45, width = 720, height = 960)
        val moov = box("moov", trak)
        val mdatPayload = ByteArray(8192) { ((it % 251) + 1).toByte() }
        // size32 == 0 means mdat extends to logical EOF
        val openEndedMdat = ByteArray(8 + mdatPayload.size).apply {
            "mdat".toByteArray(Charsets.US_ASCII).copyInto(this, 4)
            mdatPayload.copyInto(this, 8)
        }
        val logicalMp4 = ftyp + moov + openEndedMdat
        val preallocated = ByteArray(1_048_576).also { logicalMp4.copyInto(it) }

        val tmp = File.createTempFile("xhs_1mb_slot_", ".mp4")
        try {
            tmp.writeBytes(preallocated)
            // Without maxLength, size32==0 mdat swallows trailing zeros -> rejected as truncated
            assertTrue(MotionPhotoMuxer.inspectMp4File(tmp).isTruncated)
            // With declared logical total_file_size from XHS -map -> accepted cleanly!
            val bounded = MotionPhotoMuxer.inspectMp4File(tmp, logicalMp4.size.toLong())
            assertTrue(bounded.isPlayableMotionPhotoMp4)
            assertEquals("hvc1", bounded.videoCodecFourcc)
            assertEquals(logicalMp4.size.toLong(), bounded.validByteLength)
            assertEquals(1500L, bounded.durationMs)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `muxFromFile and muxToStream match mux byte-for-byte with trailing zero trim`() {
        val jpg = makeFakeJpeg(512)
        val mp4Clean = buildMinimalMp4(codecFourcc = "hvc1", mdatSize = 8192, trailingZeroPad = 0)
        val mp4Padded = mp4Clean + ByteArray(65536)

        val expected = MotionPhotoMuxer.mux(jpg, mp4Clean, presentationTimestampUs = 42_000L)
        assertNotNull(expected)

        val tmpMp4 = File.createTempFile("mux_file_src_", ".mp4")
        try {
            tmpMp4.writeBytes(mp4Padded)
            val fromFile = MotionPhotoMuxer.muxFromFile(
                coverJpegBytes = jpg,
                mp4File = tmpMp4,
                mp4ValidLength = mp4Clean.size.toLong(),
                presentationTimestampUs = 42_000L
            )
            assertNotNull(fromFile)
            assertArrayEquals(expected, fromFile)

            val streamed = ByteArrayOutputStream()
            assertTrue(
                MotionPhotoMuxer.muxToStream(
                    coverJpegBytes = jpg,
                    mp4File = tmpMp4,
                    mp4ValidLength = mp4Clean.size.toLong(),
                    out = streamed,
                    presentationTimestampUs = 42_000L
                )
            )
            assertArrayEquals(expected, streamed.toByteArray())
        } finally {
            tmpMp4.delete()
        }
    }

    @Test
    fun `describePlayabilityFailure reports exact failing reason tags for hvc1`() {
        val fragHvc1 = buildMinimalMp4(codecFourcc = "hvc1", sampleCount = 30, includeMvex = true)
        val fragInfo = MotionPhotoMuxer.inspectMp4(fragHvc1)
        assertFalse(fragInfo.isPlayableMotionPhotoMp4)
        assertEquals("hvc1:frag", MotionPhotoMuxer.describePlayabilityFailure(fragInfo))

        val zeroSamplesHvc1 = buildMinimalMp4(codecFourcc = "hvc1", sampleCount = 0, includeMvex = true)
        val zeroInfo = MotionPhotoMuxer.inspectMp4(zeroSamplesHvc1)
        assertEquals("hvc1:frag:samples0", MotionPhotoMuxer.describePlayabilityFailure(zeroInfo))

        val sparseHvc1 = buildMinimalMp4(codecFourcc = "hvc1", zeroFillMdat = true)
        val sparseInfo = MotionPhotoMuxer.inspectMp4(sparseHvc1)
        assertEquals("hvc1:trunc", MotionPhotoMuxer.describePlayabilityFailure(sparseInfo))

        val noMdatInfo = MotionPhotoMuxer.Mp4Inspection(
            hasFtyp = true,
            hasMoov = true,
            hasMdat = false,
            hasVideoTrack = true,
            videoCodecFourcc = "hvc1",
            isGalleryPlayableCodec = true,
            videoSampleCount = 10,
            validByteLength = 100L
        )
        assertEquals("hvc1:noMdat", MotionPhotoMuxer.describePlayabilityFailure(noMdatInfo))

        val noMoovInfo = noMdatInfo.copy(hasMoov = false, hasMdat = true)
        assertEquals("hvc1:noMoov", MotionPhotoMuxer.describePlayabilityFailure(noMoovInfo))
    }
}
