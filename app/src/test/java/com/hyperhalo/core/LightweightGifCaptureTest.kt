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

        // Repeat encode with larger noisy frames exercises lazy RGB555 cache + LZW epoch reuse across frames
        val noisyFrames = (0 until 5).map { idx ->
            SimpleGifEncoder.GifFrame(
                32,
                32,
                IntArray(32 * 32) { i ->
                    val r = ((i * 7 + idx * 31) and 0xFF)
                    val g = ((i * 13 + idx * 17) and 0xFF)
                    val b = ((i * 23 + idx * 43) and 0xFF)
                    (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                },
                60
            )
        }
        val noisyOut = ByteArrayOutputStream()
        assertTrue(SimpleGifEncoder.encode(noisyFrames, noisyOut, loopCount = 0))
        val noisyBytes = noisyOut.toByteArray()
        assertEquals("GIF89a", String(noisyBytes, 0, 6, Charsets.US_ASCII))
        assertEquals(0x3B, noisyBytes.last().toInt() and 0xFF)
        assertEquals("gif", QqWeChatCacheGifResolver.detectAnimatedHeaderExt(noisyBytes))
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

    @Test
    fun qqCacheGifResolver_parsesHead64OutputAndExtractsHeaderDimensions() {
        val base = "/data/media/0/Android/data/com.tencent.mobileqq/Tencent"
        val allowed = listOf(
            "/data/media/0/Android/data/com.tencent.mobileqq/",
            "/data/user/0/com.tencent.mobileqq/"
        )
        fun makeRecord(path: String, header64: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write("==> $path <==\n".toByteArray(Charsets.UTF_8))
            out.write(header64)
            out.write('\n'.code)
            return out.toByteArray()
        }

        val gif = ByteArray(64)
        "GIF89a".toByteArray().copyInto(gif, 0)
        gif[6] = 240.toByte(); gif[7] = 0
        gif[8] = 180.toByte(); gif[9] = 0

        val mask = byteArrayOf(0, 1, 0, 1)
        val xorGif = ByteArray(64)
        "GIF89a".toByteArray().copyInto(xorGif, 0)
        xorGif[6] = 128.toByte(); xorGif[7] = 0
        xorGif[8] = 128.toByte(); xorGif[9] = 0
        for (i in 0 until 10) xorGif[i] = (xorGif[i].toInt() xor mask[i and 3].toInt()).toByte()

        val animWebp = ByteArray(64)
        "RIFF".toByteArray().copyInto(animWebp, 0)
        "WEBPVP8X".toByteArray().copyInto(animWebp, 8)
        animWebp[20] = 0x02
        // width - 1 = 299 (0x2B, 0x01, 0x00), height - 1 = 199 (0xC7, 0x00, 0x00)
        animWebp[24] = 0x2B; animWebp[25] = 0x01; animWebp[26] = 0x00
        animWebp[27] = 0xC7.toByte(); animWebp[28] = 0x00; animWebp[29] = 0x00

        val staticWebp = animWebp.copyOf().apply { this[20] = 0x00 }

        val apng = ByteArray(64)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(apng, 0)
        // IHDR length = 13
        apng[11] = 13
        "IHDR".toByteArray().copyInto(apng, 12)
        apng[19] = 64 // width = 64
        apng[23] = 48 // height = 48
        // acTL chunk at offset 33 (8 + 12 + 13)
        apng[36] = 8
        "acTL".toByteArray().copyInto(apng, 37)

        val staticPng = ByteArray(64)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(staticPng, 0)
        staticPng[11] = 13
        "IHDR".toByteArray().copyInto(staticPng, 12)
        staticPng[36] = 4
        "IDAT".toByteArray().copyInto(staticPng, 37)

        val stream = ByteArrayOutputStream().apply {
            write(makeRecord("$base/QQ_Favorite/fav.bin", gif))
            write(makeRecord("$base/MobileQQ/.emotionsm/123/mf", xorGif))
            write(makeRecord("$base/MobileQQ/chatpic/chatraw/a/w.webp", animWebp))
            write(makeRecord("$base/MobileQQ/chatpic/chatraw/b/static.webp", staticWebp))
            write(makeRecord("$base/MobileQQ/.sticker_recommended_pics/a.png", apng))
            write(makeRecord("$base/MobileQQ/.sticker_recommended_pics/static.png", staticPng))
            write(makeRecord("/data/media/0/Android/data/com.other.app/bad.gif", gif))
        }.toByteArray()

        val parsed = QqWeChatCacheGifResolver.parseHeadOutput(stream, allowed, headerLen = 64)
        assertEquals(4, parsed.size)
        assertEquals("gif", parsed[0].ext)
        assertEquals(240, parsed[0].headerWidth)
        assertEquals(180, parsed[0].headerHeight)
        assertEquals("xor_gif", parsed[1].ext)
        assertEquals(128, parsed[1].headerWidth)
        assertEquals(128, parsed[1].headerHeight)
        assertEquals("webp", parsed[2].ext)
        assertEquals(300, parsed[2].headerWidth)
        assertEquals(200, parsed[2].headerHeight)
        assertEquals("apng", parsed[3].ext)
        assertEquals(64, parsed[3].headerWidth)
        assertEquals(48, parsed[3].headerHeight)
    }

    @Test
    fun qqCacheGifResolver_interleavesCandidatesAcrossDirectoryBuckets() {
        val base = "/data/media/0/Android/data/com.tencent.mobileqq/Tencent"
        val input = listOf(
            QqWeChatCacheGifResolver.HeaderCandidate("$base/MobileQQ/chatpic/1", "gif", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/MobileQQ/chatpic/2", "gif", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/QQ_Favorite/1", "gif", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/MobileQQ/.sticker_recommended_pics/1", "gif", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/MobileQQ/.emotionsm/1", "xor_gif", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/QQfile_recv/nt_data/nt_qq_x/Emoji/1", "gif", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/MobileQQ/diskcache/1", "gif", 100, 100)
        )
        val interleaved = QqWeChatCacheGifResolver.interleaveByDirectoryBucket(input, maxOut = 10)
        assertEquals(
            listOf(
                "$base/QQ_Favorite/1",
                "$base/MobileQQ/.sticker_recommended_pics/1",
                "$base/MobileQQ/.emotionsm/1",
                "$base/QQfile_recv/nt_data/nt_qq_x/Emoji/1",
                "$base/MobileQQ/chatpic/1",
                "$base/MobileQQ/diskcache/1",
                "$base/MobileQQ/chatpic/2"
            ),
            interleaved.map { it.path }
        )
    }

    @Test
    fun qqCacheGifResolver_visualSignatureDistinguishesSimilarBackgroundStickers() {
        fun makeSticker(blockColor: Int, x0: Int, y0: Int, x1: Int, y1: Int, noise: Int = 0): IntArray {
            val px = IntArray(256) { 0xFFFFFFFF.toInt() }
            for (y in y0..y1) {
                for (x in x0..x1) {
                    val r = (((blockColor ushr 16) and 0xFF) + if ((x + y) % 2 == 0) noise else -noise).coerceIn(0, 255)
                    val g = (((blockColor ushr 8) and 0xFF) + if ((x + y) % 2 == 0) -noise else noise).coerceIn(0, 255)
                    val b = ((blockColor and 0xFF) + noise).coerceIn(0, 255)
                    px[y * 16 + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            return px
        }

        val targetPx = makeSticker(0xFFE03030.toInt(), 4, 4, 11, 11)
        val sameNoisyPx = makeSticker(0xFFE03030.toInt(), 4, 4, 11, 11, noise = 6).apply {
            // Slight 1px border tint on outer edge
            this[0] = 0xFFF8F8F8.toInt()
            this[15] = 0xFFF6F6F6.toInt()
        }
        val diffColorPx = makeSticker(0xFF2060F0.toInt(), 4, 4, 11, 11)
        val diffShapePx = makeSticker(0xFF20C040.toInt(), 0, 0, 6, 6)

        val targetSig = QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(targetPx)
        val sameScore = QqWeChatCacheGifResolver.compareVisualFrames(
            targetSig,
            QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(sameNoisyPx)
        )
        val diffColorScore = QqWeChatCacheGifResolver.compareVisualFrames(
            targetSig,
            QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(diffColorPx)
        )
        val diffShapeScore = QqWeChatCacheGifResolver.compareVisualFrames(
            targetSig,
            QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(diffShapePx)
        )

        assertTrue("Expected strong match for sameNoisy, got $sameScore", QqWeChatCacheGifResolver.isStrongVisualMatch(sameScore))
        assertTrue(sameScore.ncc >= 0.90f && sameScore.meanRgbDiff <= 15f)
        assertEquals(false, QqWeChatCacheGifResolver.isStrongVisualMatch(diffColorScore))
        assertEquals(false, QqWeChatCacheGifResolver.isStrongVisualMatch(diffShapeScore))

        // Corner background color inference (transparent corners fall back to white)
        val lightBg = QqWeChatCacheGifResolver.inferCornerBackgroundColor(targetPx, 16, 16)
        assertTrue(((lightBg ushr 16) and 0xFF) >= 240)
        val darkPx = IntArray(256) { 0xFF121212.toInt() }
        val darkBg = QqWeChatCacheGifResolver.inferCornerBackgroundColor(darkPx, 16, 16)
        assertTrue(((darkBg ushr 16) and 0xFF) <= 24)
        val roundedCornerPx = IntArray(256) { 0xFF888888.toInt() }.apply {
            this[0] = 0x00000000
            this[15] = 0x00000000
            this[240] = 0x00000000
            this[255] = 0x00000000
        }
        val roundedBg = QqWeChatCacheGifResolver.inferCornerBackgroundColor(roundedCornerPx, 16, 16)
        assertEquals(0xFFFFFFFF.toInt(), roundedBg)
    }

    @Test
    fun qqCacheGifResolver_orderCandidatesRecentFirstDeprioritizesDiskcache() {
        val base = "/data/media/0/Android/data/com.tencent.mobileqq/Tencent"
        val input = listOf(
            QqWeChatCacheGifResolver.HeaderCandidate("$base/MobileQQ/diskcache/ui_icon", "apng", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/MobileQQ/hotpic/newest", "gif", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/MobileQQ/chatpic/chatraw/a/second", "gif", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/MobileQQ/diskcache/ui_icon_2", "apng", 100, 100),
            QqWeChatCacheGifResolver.HeaderCandidate("$base/QQ_Favorite/third", "gif", 100, 100)
        )
        val ordered = QqWeChatCacheGifResolver.orderCandidatesRecentFirst(input, maxOut = 10)
        assertEquals(
            listOf(
                "$base/MobileQQ/hotpic/newest",
                "$base/MobileQQ/chatpic/chatraw/a/second",
                "$base/QQ_Favorite/third",
                "$base/MobileQQ/diskcache/ui_icon",
                "$base/MobileQQ/diskcache/ui_icon_2"
            ),
            ordered.map { it.path }
        )
    }

    @Test
    fun qqCacheGifResolver_rescuesHorizontalTearBandCapture() {
        // Clean original sticker: warm yellow face on white background with red cheeks and dark brows
        val cleanPx = IntArray(256) { 0xFFFFFFFF.toInt() }
        for (y in 2..13) {
            for (x in 3..12) {
                cleanPx[y * 16 + x] = when {
                    y in 2..3 && (x in 4..6 || x in 9..11) -> 0xFF443322.toInt() // brows
                    y in 11..12 && (x in 3..5 || x in 10..12) -> 0xFFE8D050.toInt() // cheeks
                    y in 10..12 && x in 6..9 -> 0xFFCC6655.toInt() // mouth
                    else -> 0xFFF0E0A8.toInt() // face
                }
            }
        }
        // Torn Taplus capture: solid brown (#733408) horizontal band across rows 5..10
        val tornPx = cleanPx.copyOf()
        for (y in 5..10) {
            for (x in 0 until 16) {
                tornPx[y * 16 + x] = 0xFF733408.toInt()
            }
        }
        // Unrelated blue square sticker
        val unrelatedPx = IntArray(256) { 0xFFFFFFFF.toInt() }
        for (y in 2..13) {
            for (x in 3..12) {
                unrelatedPx[y * 16 + x] = 0xFF2050E0.toInt()
            }
        }

        val tornSig = QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(tornPx)
        val tearRows = QqWeChatCacheGifResolver.detectHorizontalTearRows(tornSig.rgb16x16)
        assertEquals(6, tearRows.count { it })
        for (y in 5..10) assertTrue("row $y should be marked torn", tearRows[y])

        val cleanSig = QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(cleanPx)
        val unrelatedSig = QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(unrelatedPx)

        val rescuedScore = QqWeChatCacheGifResolver.compareVisualFrames(tornSig, cleanSig)
        val unrelatedScore = QqWeChatCacheGifResolver.compareVisualFrames(tornSig, unrelatedSig)
        assertTrue("Expected rescued strong match, got $rescuedScore", QqWeChatCacheGifResolver.isStrongVisualMatch(rescuedScore))
        assertEquals(false, QqWeChatCacheGifResolver.isStrongVisualMatch(unrelatedScore))
    }

    @Test
    fun qqCacheGifResolver_visualIndexRoundTripsOnDisk() {
        val tmp = java.io.File.createTempFile("qq_vis_idx_test", ".bin")
        try {
            val px = IntArray(256) { i -> (0xFF shl 24) or ((i * 3 and 0xFF) shl 16) or ((i * 5 and 0xFF) shl 8) or (i and 0xFF) }
            val sig = QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(px)
            val entries = linkedMapOf(
                "/data/media/0/a.gif|15790320" to QqWeChatCacheGifResolver.CachedVisualEntry("gif", 300, 300, sig)
            )
            QqWeChatCacheGifResolver.saveVisualIndexToFile(tmp, entries)
            val loaded = QqWeChatCacheGifResolver.loadVisualIndexFromFile(tmp)
            assertEquals(1, loaded.size)
            val item = loaded["/data/media/0/a.gif|15790320"]
            assertNotNull(item)
            assertEquals("gif", item!!.resolvedExt)
            assertEquals(300, item.width)
            assertEquals(300, item.height)
            val score = QqWeChatCacheGifResolver.compareVisualFrames(sig, item.frame0Sig)
            assertTrue(score.ncc >= 0.999f && score.meanRgbDiff <= 0.01f && score.histSim >= 0.999f)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun qqCacheGifResolver_boxAveragePreservesThinLinesAndCompositesAlpha() {
        fun renderThinLineSticker(size: Int, transparentCorners: Boolean): IntArray {
            val px = IntArray(size * size) { 0x00000000 }
            for (y in 0 until size) {
                val fy = (y + 0.5f) / size.toFloat()
                for (x in 0 until size) {
                    val fx = (x + 0.5f) / size.toFloat()
                    val inside = fx in 0.125f..0.875f && fy in 0.125f..0.875f
                    if (inside) {
                        val onBorder = fx < 0.1875f || fx > 0.8125f || fy < 0.1875f || fy > 0.8125f
                        px[y * size + x] = when {
                            onBorder -> 0xFF222222.toInt()
                            fx in 0.375f..0.625f && fy in 0.375f..0.625f -> 0x80E03030.toInt() // semi-transparent alpha
                            else -> 0xFFFFE066.toInt()
                        }
                    } else if (!transparentCorners) {
                        px[y * size + x] = 0xFFFFFFFF.toInt()
                    }
                }
            }
            return px
        }

        val gif64 = renderThinLineSticker(64, transparentCorners = true)
        val captured96 = renderThinLineSticker(96, transparentCorners = false)
        val sigA = QqWeChatCacheGifResolver.boxAveragePixelsToSignature16x16(gif64, 64, 64)!!
        val sigB = QqWeChatCacheGifResolver.boxAveragePixelsToSignature16x16(captured96, 96, 96)!!
        val score = QqWeChatCacheGifResolver.compareVisualFrames(sigB, sigA)
        assertTrue("Expected near-exact BOX match, got $score", QqWeChatCacheGifResolver.isRamInstantMatch(score))
    }

    @Test
    fun qqCacheGifResolver_multiKeyframeIndexRoundTripsAndMatchesMidFrame() {
        val tmp = java.io.File.createTempFile("qq_vis_idx_v3_test", ".bin")
        try {
            val frame0Px = IntArray(256) { i ->
                val x = i % 16
                if (x < 8) 0xFF2050E0.toInt() else 0xFFFFFFFF.toInt()
            }
            val frameMidPx = IntArray(256) { i ->
                val y = i / 16
                if (y in 4..11) 0xFFE04020.toInt() else 0xFFFFFFFF.toInt()
            }
            val sig0 = QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(frame0Px)
            val sigMid = QqWeChatCacheGifResolver.computeVisualSignatureFromPixels(frameMidPx)
            val entries = linkedMapOf(
                "/data/media/0/Android/data/com.tencent.mobileqq/a.gif" to QqWeChatCacheGifResolver.CachedVisualEntry(
                    resolvedExt = "gif",
                    width = 220,
                    height = 220,
                    frame0Sig = sig0,
                    extraKeyframes = listOf(sigMid),
                    mtimeSec = 1798783265L,
                    sizeBytes = 205558L,
                    keyframesIndexed = true
                ),
                "/data/media/0/Android/data/com.tencent.mobileqq/bad.apng" to QqWeChatCacheGifResolver.CachedVisualEntry(
                    resolvedExt = QqWeChatCacheGifResolver.EXT_SKIP,
                    width = 0,
                    height = 0,
                    frame0Sig = sig0,
                    mtimeSec = 1798783200L,
                    sizeBytes = 4096L,
                    keyframesIndexed = true
                )
            )
            QqWeChatCacheGifResolver.saveVisualIndexToFile(tmp, entries)
            val loaded = QqWeChatCacheGifResolver.loadVisualIndexFromFile(tmp)
            assertEquals(2, loaded.size)
            val gifEntry = loaded["/data/media/0/Android/data/com.tencent.mobileqq/a.gif"]!!
            assertEquals(1798783265L, gifEntry.mtimeSec)
            assertEquals(205558L, gifEntry.sizeBytes)
            assertTrue(gifEntry.keyframesIndexed)
            assertEquals(1, gifEntry.extraKeyframes.size)

            val midScore = QqWeChatCacheGifResolver.compareAgainstEntry(sigMid, gifEntry)!!
            assertTrue("Expected instant mid-frame match, got $midScore", QqWeChatCacheGifResolver.isRamInstantMatch(midScore))

            val skipEntry = loaded["/data/media/0/Android/data/com.tencent.mobileqq/bad.apng"]!!
            assertTrue(skipEntry.isSkipped())
            assertNull(QqWeChatCacheGifResolver.compareAgainstEntry(sigMid, skipEntry))
        } finally {
            tmp.delete()
        }
    }
}
