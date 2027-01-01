package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LightweightGifCaptureTest {

    @Test
    fun simpleGifEncoder_encodesValidGif89aWithLoopAndTrailer() {
        val w = 16
        val h = 16
        val frame1 = SimpleGifEncoder.GifFrame(w, h, IntArray(w * h) { 0xFFFF0000.toInt() }, 100)
        val frame2 = SimpleGifEncoder.GifFrame(w, h, IntArray(w * h) { 0xFF00FF00.toInt() }, 120)
        val frame3 = SimpleGifEncoder.GifFrame(
            w, h,
            IntArray(w * h) { i -> if (i % 2 == 0) 0xFF0000FF.toInt() else 0xFFFFFF00.toInt() },
            80
        )

        val baos = ByteArrayOutputStream()
        val ok = SimpleGifEncoder.encode(listOf(frame1, frame2, frame3), baos, loopCount = 0)
        assertTrue(ok)

        val bytes = baos.toByteArray()
        assertTrue(bytes.size > 800)
        // Header: GIF89a
        assertEquals("GIF89a", String(bytes, 0, 6, Charsets.US_ASCII))
        // Logical screen dimensions (little-endian)
        assertEquals(w, (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8))
        assertEquals(h, (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8))
        // Trailer: 0x3B
        assertEquals(0x3B, bytes.last().toInt() and 0xFF)
        // Contains NETSCAPE2.0 loop extension
        val ascii = String(bytes, Charsets.ISO_8859_1)
        assertTrue(ascii.contains("NETSCAPE2.0"))
        assertEquals("gif", QqWeChatCacheGifResolver.detectAnimatedHeaderExt(bytes))
    }

    @Test
    fun regionGifRecorder_parsesAndroid17AndLegacyScreencapHeaders() {
        // Android 17 verified header: 1120x2436, format=1, dataspace=2
        val buf16 = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1120).putInt(2436).putInt(1).putInt(2)
            .array()
        val h16 = RegionGifRecorder.parseScreencapHeader(buf16, 1120L * 2436L * 4L + 16L)
        assertNotNull(h16)
        assertEquals(1120, h16!!.width)
        assertEquals(2436, h16.height)
        assertEquals(1, h16.format)
        assertEquals(16, h16.headerBytes)

        // Legacy 12-byte header
        val h12 = RegionGifRecorder.parseScreencapHeader(buf16, 1120L * 2436L * 4L + 12L)
        assertNotNull(h12)
        assertEquals(12, h12!!.headerBytes)

        // Invalid dimensions rejected
        val bad = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0).putInt(2436).putInt(1).putInt(0)
            .array()
        assertNull(RegionGifRecorder.parseScreencapHeader(bad))
    }

    @Test
    fun regionGifRecorder_computesAlignedScreenrecordSizeCropAndFrameIndices() {
        val (recW, recH) = RegionGifRecorder.computeScreenrecordSize(1120, 2436)
        assertEquals(560, recW)
        assertEquals(1216, recH)
        assertEquals(0, recW % 16)
        assertEquals(0, recH % 16)

        val crop = RegionGifRecorder.mapScreenRectToVideoCrop(
            screenRectLeft = 112,
            screenRectTop = 244,
            screenRectRight = 1008,
            screenRectBottom = 1462,
            screenW = 1120,
            screenH = 2436,
            videoW = 560,
            videoH = 1216
        )
        assertEquals(56, crop[0])
        assertTrue(crop[2] > crop[0])
        assertTrue(crop[3] > crop[1])
        assertTrue(crop[2] <= 560 && crop[3] <= 1216)

        val indices = RegionGifRecorder.selectFrameIndices(120, maxFrames = 32)
        assertEquals(32, indices.size)
        assertEquals(0, indices.first())
        assertEquals(119, indices.last())
        assertTrue(indices.toList().zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun regionGifRecorder_deduplicateAndCheckMotion_rejectsStaticAndMergesDuplicates() {
        val w = 18
        val h = 16
        val patternA = IntArray(w * h) { i -> if ((i % w) < 9) 0xFF101010.toInt() else 0xFFF0F0F0.toInt() }
        val patternB = IntArray(w * h) { i -> if ((i % w) < 9) 0xFFF0F0F0.toInt() else 0xFF101010.toInt() }

        // All static -> null
        val staticOnly = listOf(
            RegionGifRecorder.CapturedFrame(w, h, patternA, 100),
            RegionGifRecorder.CapturedFrame(w, h, patternA, 100),
            RegionGifRecorder.CapturedFrame(w, h, patternA, 100)
        )
        assertNull(RegionGifRecorder.deduplicateAndCheckMotion(staticOnly))

        // Moving with duplicate middle frame -> 2 merged frames
        val moving = listOf(
            RegionGifRecorder.CapturedFrame(w, h, patternA, 100),
            RegionGifRecorder.CapturedFrame(w, h, patternA, 100),
            RegionGifRecorder.CapturedFrame(w, h, patternB, 120)
        )
        val merged = RegionGifRecorder.deduplicateAndCheckMotion(moving)
        assertNotNull(merged)
        assertEquals(2, merged!!.size)
        assertEquals(200, merged[0].delayMs)
        assertEquals(120, merged[1].delayMs)
    }

    @Test
    fun qqCacheGifResolver_detectsHeadersUnmasksEmotionsmAndSelectsBestMatch() {
        // GIF89a
        val gifHdr = "GIF89a\u0010\u0000\u0010\u0000\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals("gif", QqWeChatCacheGifResolver.detectAnimatedHeaderExt(gifHdr))

        // Animated WebP (VP8X anim bit 0x02)
        val animWebp = ByteArray(24)
        "RIFF".toByteArray().copyInto(animWebp, 0)
        "WEBPVP8X".toByteArray().copyInto(animWebp, 8)
        animWebp[20] = 0x02
        assertEquals("webp", QqWeChatCacheGifResolver.detectAnimatedHeaderExt(animWebp))

        // Static WebP -> null
        val staticWebp = animWebp.copyOf()
        staticWebp[20] = 0x00
        assertNull(QqWeChatCacheGifResolver.detectAnimatedHeaderExt(staticWebp))

        // APNG (PNG signature + acTL)
        val apng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x08, 'a'.code.toByte(), 'c'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte(),
            0x00, 0x00, 0x00, 0x02
        )
        assertEquals("apng", QqWeChatCacheGifResolver.detectAnimatedHeaderExt(apng))

        // .emotionsm XOR mask {0,1,0,1}
        val mask = byteArrayOf(0, 1, 0, 1)
        val masked = ByteArray(gifHdr.size) { i ->
            if (i < 10) (gifHdr[i].toInt() xor mask[i and 3].toInt()).toByte() else gifHdr[i]
        }
        assertNull(QqWeChatCacheGifResolver.detectAnimatedHeaderExt(masked))
        val unmasked = QqWeChatCacheGifResolver.decodeQqMarketFaceHeader(masked)
        assertNotNull(unmasked)
        assertEquals("gif", QqWeChatCacheGifResolver.detectAnimatedHeaderExt(unmasked!!))

        // Aspect ratio compatibility
        assertTrue(QqWeChatCacheGifResolver.isAspectRatioCompatible(200, 200, 210, 200))
        assertEquals(false, QqWeChatCacheGifResolver.isAspectRatioCompatible(200, 200, 400, 100))

        // Best dHash match selection
        val targetHash = 0b1010101010101010L
        val candidates = listOf(
            QqWeChatCacheGifResolver.CandidateInfo("wrong_ratio", 400, 100, targetHash, 100),
            QqWeChatCacheGifResolver.CandidateInfo("far", 200, 200, targetHash.inv(), 200),
            QqWeChatCacheGifResolver.CandidateInfo("close_old", 200, 200, targetHash xor 0b11L, 10),
            QqWeChatCacheGifResolver.CandidateInfo("exact", 200, 200, targetHash, 5)
        )
        val winner = QqWeChatCacheGifResolver.selectBestDHashCandidate(targetHash, 200, 200, candidates)
        assertEquals("exact", winner?.path)

        // Multi-keyframe match: frame 0 far, frame 2 close -> matches mid-animation frame!
        val multiFrame = listOf(
            QqWeChatCacheGifResolver.CandidateInfo(
                path = "mid_anim.gif",
                width = 200,
                height = 200,
                dHash = targetHash.inv(),
                mtimeSec = 10,
                dHashes = listOf(targetHash.inv(), targetHash xor 0b1010L, targetHash xor 0b1L)
            )
        )
        val multiWinner = QqWeChatCacheGifResolver.selectBestDHashCandidate(targetHash, 200, 200, multiFrame)
        assertEquals("mid_anim.gif", multiWinner?.path)
    }

    @Test
    fun regionGifRecorder_isRecordingCancelledReflectsFlag() {
        val flag = java.util.concurrent.atomic.AtomicBoolean(false)
        assertEquals(false, RegionGifRecorder.isRecordingCancelled(flag))
        flag.set(true)
        assertEquals(true, RegionGifRecorder.isRecordingCancelled(flag))
    }
}
