package com.hyperhalo.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32

class ApngFrameExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun u32(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte()
    )

    private fun u16(v: Int): ByteArray = byteArrayOf(
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte()
    )

    private fun makeIhdr(w: Int, h: Int): ByteArray {
        val out = ByteArrayOutputStream(13)
        out.write(u32(w))
        out.write(u32(h))
        out.write(byteArrayOf(8, 6, 0, 0, 0)) // 8-bit RGBA
        return out.toByteArray()
    }

    private fun makeActl(numFrames: Int, numPlays: Int = 0): ByteArray {
        val out = ByteArrayOutputStream(8)
        out.write(u32(numFrames))
        out.write(u32(numPlays))
        return out.toByteArray()
    }

    private fun makeFctl(
        seq: Int,
        w: Int,
        h: Int,
        xOff: Int,
        yOff: Int,
        delayNum: Int,
        delayDen: Int,
        disposeOp: Int = ApngFrameExtractor.DISPOSE_OP_NONE,
        blendOp: Int = ApngFrameExtractor.BLEND_OP_OVER
    ): ByteArray {
        val out = ByteArrayOutputStream(26)
        out.write(u32(seq))
        out.write(u32(w))
        out.write(u32(h))
        out.write(u32(xOff))
        out.write(u32(yOff))
        out.write(u16(delayNum))
        out.write(u16(delayDen))
        out.write(disposeOp)
        out.write(blendOp)
        return out.toByteArray()
    }

    private fun makeFdat(seq: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(4 + payload.size)
        out.write(u32(seq))
        out.write(payload)
        return out.toByteArray()
    }

    private fun buildSyntheticApng(
        canvasW: Int = 16,
        canvasH: Int = 16,
        frameCount: Int = 2,
        leadingIccpSize: Int = 0
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        ApngFrameExtractor.writeChunk(out, "IHDR", makeIhdr(canvasW, canvasH), 0, 13)
        if (leadingIccpSize > 0) {
            val iccp = ByteArray(leadingIccpSize) { 0x42 }
            ApngFrameExtractor.writeChunk(out, "iCCP", iccp, 0, iccp.size)
        }
        ApngFrameExtractor.writeChunk(out, "acTL", makeActl(frameCount, 0), 0, 8)
        var seq = 0
        for (i in 0 until frameCount) {
            val fw = if (i == 0) canvasW else canvasW - 2
            val fh = if (i == 0) canvasH else canvasH - 4
            val fx = if (i == 0) 0 else 1
            val fy = if (i == 0) 0 else 2
            val fctl = makeFctl(
                seq = seq++,
                w = fw,
                h = fh,
                xOff = fx,
                yOff = fy,
                delayNum = 5 + i,
                delayDen = 100,
                disposeOp = if (i == 1) ApngFrameExtractor.DISPOSE_OP_BACKGROUND else ApngFrameExtractor.DISPOSE_OP_NONE,
                blendOp = if (i == 1) ApngFrameExtractor.BLEND_OP_SOURCE else ApngFrameExtractor.BLEND_OP_OVER
            )
            ApngFrameExtractor.writeChunk(out, "fcTL", fctl, 0, fctl.size)
            val data = byteArrayOf(0x78, 0x01, i.toByte(), 0x00, 0x01)
            if (i == 0) {
                ApngFrameExtractor.writeChunk(out, "IDAT", data, 0, data.size)
            } else {
                val fdat = makeFdat(seq++, data)
                ApngFrameExtractor.writeChunk(out, "fdAT", fdat, 0, fdat.size)
            }
        }
        ApngFrameExtractor.writeChunk(out, "IEND", ByteArray(0), 0, 0)
        return out.toByteArray()
    }

    private fun verifyPngChunkCrcs(pngBytes: ByteArray): List<Pair<String, ByteArray>> {
        assertTrue(ApngFrameExtractor.isPngSignature(pngBytes))
        val chunks = mutableListOf<Pair<String, ByteArray>>()
        var off = 8
        while (off + 12 <= pngBytes.size) {
            val len = ((pngBytes[off].toInt() and 0xFF) shl 24) or
                ((pngBytes[off + 1].toInt() and 0xFF) shl 16) or
                ((pngBytes[off + 2].toInt() and 0xFF) shl 8) or
                (pngBytes[off + 3].toInt() and 0xFF)
            val type = String(pngBytes, off + 4, 4, Charsets.ISO_8859_1)
            val data = pngBytes.copyOfRange(off + 8, off + 8 + len)
            val storedCrc = ((pngBytes[off + 8 + len].toInt() and 0xFF) shl 24) or
                ((pngBytes[off + 9 + len].toInt() and 0xFF) shl 16) or
                ((pngBytes[off + 10 + len].toInt() and 0xFF) shl 8) or
                (pngBytes[off + 11 + len].toInt() and 0xFF)
            val crc = CRC32()
            crc.update(pngBytes, off + 4, 4 + len)
            assertEquals("CRC mismatch on chunk $type", crc.value.toInt(), storedCrc)
            chunks += (type to data)
            off += 12 + len
        }
        return chunks
    }

    @Test
    fun detectsApngWithAndWithoutLargeLeadingIccpAndRejectsStaticOrSingleFramePng() {
        val apng = buildSyntheticApng(frameCount = 3)
        assertTrue(ApngFrameExtractor.isApngBytes(apng))

        val apngWithIccp = buildSyntheticApng(frameCount = 2, leadingIccpSize = 2048)
        assertTrue(ApngFrameExtractor.isApngBytes(apngWithIccp))
        val file = File(tempFolder.root, "anim_iccp.png").apply { writeBytes(apngWithIccp) }
        assertTrue(ApngFrameExtractor.isApngFile(file))

        val singleFrame = buildSyntheticApng(frameCount = 1)
        assertFalse(ApngFrameExtractor.isApngBytes(singleFrame))
        assertNull(ApngFrameExtractor.parseFrames(singleFrame))

        val staticOut = ByteArrayOutputStream()
        staticOut.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        ApngFrameExtractor.writeChunk(staticOut, "IHDR", makeIhdr(8, 8), 0, 13)
        ApngFrameExtractor.writeChunk(staticOut, "IDAT", byteArrayOf(1, 2, 3), 0, 3)
        ApngFrameExtractor.writeChunk(staticOut, "IEND", ByteArray(0), 0, 0)
        val staticBytes = staticOut.toByteArray()
        assertFalse(ApngFrameExtractor.isApngBytes(staticBytes))
        val staticFile = File(tempFolder.root, "static.png").apply { writeBytes(staticBytes) }
        assertFalse(ApngFrameExtractor.isApngFile(staticFile))
    }

    @Test
    fun parseFrames_rewritesFdatToValidStandalonePngsWithCrcAndMetadata() {
        val apng = buildSyntheticApng(canvasW = 20, canvasH = 18, frameCount = 2)
        val parsed = ApngFrameExtractor.parseFrames(apng)
        assertNotNull(parsed)
        assertEquals(20, parsed!!.canvasWidth)
        assertEquals(18, parsed.canvasHeight)
        assertEquals(2, parsed.frames.size)

        val f0 = parsed.frames[0]
        assertEquals(20, f0.width)
        assertEquals(18, f0.height)
        assertEquals(0, f0.xOffset)
        assertEquals(0, f0.yOffset)
        assertEquals(50, f0.delayMs)
        assertEquals(ApngFrameExtractor.DISPOSE_OP_NONE, f0.disposeOp)
        assertEquals(ApngFrameExtractor.BLEND_OP_OVER, f0.blendOp)
        val f0Chunks = verifyPngChunkCrcs(f0.pngBytes)
        assertEquals(listOf("IHDR", "IDAT", "IEND"), f0Chunks.map { it.first })
        assertArrayEquals(byteArrayOf(0x78, 0x01, 0, 0x00, 0x01), f0Chunks[1].second)

        val f1 = parsed.frames[1]
        assertEquals(18, f1.width)
        assertEquals(14, f1.height)
        assertEquals(1, f1.xOffset)
        assertEquals(2, f1.yOffset)
        assertEquals(60, f1.delayMs)
        assertEquals(ApngFrameExtractor.DISPOSE_OP_BACKGROUND, f1.disposeOp)
        assertEquals(ApngFrameExtractor.BLEND_OP_SOURCE, f1.blendOp)
        val f1Chunks = verifyPngChunkCrcs(f1.pngBytes)
        assertEquals(listOf("IHDR", "IDAT", "IEND"), f1Chunks.map { it.first })
        // fdAT sequence number stripped cleanly
        assertArrayEquals(byteArrayOf(0x78, 0x01, 1, 0x00, 0x01), f1Chunks[1].second)
        // Rewritten IHDR width/height matches sub-frame dimensions (18x14)
        val ihdr1 = f1Chunks[0].second
        assertEquals(18, ((ihdr1[0].toInt() and 0xFF) shl 24) or ((ihdr1[1].toInt() and 0xFF) shl 16) or ((ihdr1[2].toInt() and 0xFF) shl 8) or (ihdr1[3].toInt() and 0xFF))
        assertEquals(14, ((ihdr1[4].toInt() and 0xFF) shl 24) or ((ihdr1[5].toInt() and 0xFF) shl 16) or ((ihdr1[6].toInt() and 0xFF) shl 8) or (ihdr1[7].toInt() and 0xFF))
    }

    @Test
    fun parseFrames_downsamplingPreservesTotalPlaybackDuration() {
        val apng = buildSyntheticApng(frameCount = 4) // delays: 50, 60, 70, 80 -> total 260ms
        val parsed = ApngFrameExtractor.parseFrames(apng, maxFrames = 2)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.frames.size)
        assertEquals(110, parsed.frames[0].delayMs)
        assertEquals(150, parsed.frames[1].delayMs)
    }
}
