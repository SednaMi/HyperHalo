package com.hyperhalo.xposed

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Gif89EncoderTest {

    @Test
    fun `empty and invalid inputs return empty byte array`() {
        assertEquals(0, Gif89Encoder.encode(emptyList()).size)

        val invalidWidth = Gif89Encoder.Frame(IntArray(4), width = 0, height = 2, delayMs = 100)
        val invalidHeight = Gif89Encoder.Frame(IntArray(4), width = 2, height = -1, delayMs = 100)
        val shortBuffer = Gif89Encoder.Frame(IntArray(3), width = 2, height = 2, delayMs = 100)
        assertEquals(0, Gif89Encoder.encode(listOf(invalidWidth, invalidHeight, shortBuffer)).size)
    }

    @Test
    fun `single frame opaque GIF has valid header, loop extension, GCE, LZW data, and trailer`() {
        val w = 8
        val h = 6
        val red = 0xFFFF0000.toInt()
        val blue = 0xFF0000FF.toInt()
        val pixels = IntArray(w * h) { idx -> if ((idx / w + idx % w) % 2 == 0) red else blue }

        val gif = Gif89Encoder.encode(
            listOf(Gif89Encoder.Frame(pixels, w, h, delayMs = 120)),
            loopCount = 0
        )

        assertTrue("Encoded GIF should be non-empty", gif.size > 800)
        assertEquals("GIF89a", String(gif, 0, 6, Charsets.US_ASCII))
        assertEquals(0x3B.toByte(), gif.last())

        val parsed = parseGif89a(gif)
        assertEquals(w, parsed.width)
        assertEquals(h, parsed.height)
        assertTrue("Global Color Table flag should be set", parsed.hasGct)
        assertEquals(256, parsed.gctSize)
        assertEquals(0, parsed.netscapeLoopCount)
        assertEquals(1, parsed.frames.size)

        val frame = parsed.frames[0]
        assertEquals(12, frame.delayCs)
        assertEquals(1, frame.disposalMethod)
        assertFalse(frame.hasTransparency)
        assertEquals(0, frame.transparentIndex)
        assertEquals(w, frame.width)
        assertEquals(h, frame.height)
        assertEquals(w * h, frame.indices.size)

        // Verify exact RGB round-trip for every pixel.
        for (i in pixels.indices) {
            val idx = frame.indices[i].toInt() and 0xFF
            val r = parsed.gct[idx * 3].toInt() and 0xFF
            val g = parsed.gct[idx * 3 + 1].toInt() and 0xFF
            val b = parsed.gct[idx * 3 + 2].toInt() and 0xFF
            val expected = pixels[i]
            assertEquals((expected ushr 16) and 0xFF, r)
            assertEquals((expected ushr 8) and 0xFF, g)
            assertEquals(expected and 0xFF, b)
        }
    }

    @Test
    fun `multi-frame transparent GIF sets transparent flag, disposal 2, index 255, and clamps delay`() {
        val w = 16
        val h = 16
        val transparent = 0x00000000
        val semiTransparent = 0x7FFF0000
        val green = 0xFF00FF00.toInt()
        val yellow = 0xFFFFFF00.toInt()

        val f1Pixels = IntArray(w * h) { idx ->
            when {
                idx % 4 == 0 -> transparent
                idx % 4 == 1 -> semiTransparent
                else -> green
            }
        }
        val f2Pixels = IntArray(w * h) { idx ->
            if (idx < w * 4) transparent else yellow
        }

        val gif = Gif89Encoder.encode(
            listOf(
                Gif89Encoder.Frame(f1Pixels, w, h, delayMs = 0),   // clamps to 2 cs
                Gif89Encoder.Frame(f2Pixels, w, h, delayMs = 250)  // 25 cs
            ),
            loopCount = 3
        )

        assertEquals("GIF89a", String(gif, 0, 6, Charsets.US_ASCII))
        assertEquals(0x3B.toByte(), gif.last())

        val parsed = parseGif89a(gif)
        assertEquals(3, parsed.netscapeLoopCount)
        assertEquals(255, parsed.bgColorIndex)
        assertEquals(2, parsed.frames.size)

        val d1 = parsed.frames[0]
        assertEquals(2, d1.delayCs)
        assertEquals(2, d1.disposalMethod)
        assertTrue(d1.hasTransparency)
        assertEquals(255, d1.transparentIndex)
        for (i in f1Pixels.indices) {
            val decodedIdx = d1.indices[i].toInt() and 0xFF
            if ((f1Pixels[i] ushr 24) < 128) {
                assertEquals(255, decodedIdx)
            } else {
                assertTrue(decodedIdx in 0..254)
                assertEquals(0, parsed.gct[decodedIdx * 3].toInt() and 0xFF)
                assertEquals(255, parsed.gct[decodedIdx * 3 + 1].toInt() and 0xFF)
                assertEquals(0, parsed.gct[decodedIdx * 3 + 2].toInt() and 0xFF)
            }
        }

        val d2 = parsed.frames[1]
        assertEquals(25, d2.delayCs)
        assertEquals(2, d2.disposalMethod)
        assertTrue(d2.hasTransparency)
        assertEquals(255, d2.transparentIndex)
        for (i in f2Pixels.indices) {
            val decodedIdx = d2.indices[i].toInt() and 0xFF
            if (i < w * 4) {
                assertEquals(255, decodedIdx)
            } else {
                assertTrue(decodedIdx in 0..254)
                assertEquals(255, parsed.gct[decodedIdx * 3].toInt() and 0xFF)
                assertEquals(255, parsed.gct[decodedIdx * 3 + 1].toInt() and 0xFF)
                assertEquals(0, parsed.gct[decodedIdx * 3 + 2].toInt() and 0xFF)
            }
        }
    }

    @Test
    fun `high-entropy gradient triggers median-cut and LZW 12-bit table resets cleanly`() {
        val w = 128
        val h = 128
        // Deterministic pseudo-random + gradient pattern (> 5000 unique RGB555 colors)
        // to force median-cut quantization AND multiple 4096-entry LZW dictionary resets.
        val frames = (0 until 3).map { f ->
            var seed = 0x12345678L + f * 9973L
            val pixels = IntArray(w * h) { idx ->
                seed = (seed * 6364136223846793005L + 1442695040888963407L)
                val x = idx % w
                val y = idx / w
                val r = ((x * 2) xor ((seed ushr 32).toInt() and 0x3F)) and 0xFF
                val g = ((y * 2) xor ((seed ushr 40).toInt() and 0x3F)) and 0xFF
                val b = (((x + y + f * 40) and 0xFF) xor ((seed ushr 48).toInt() and 0x3F)) and 0xFF
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            Gif89Encoder.Frame(pixels, w, h, delayMs = 60)
        }

        val gif = Gif89Encoder.encode(frames)
        val parsed = parseGif89a(gif)
        assertEquals(3, parsed.frames.size)
        for (frame in parsed.frames) {
            assertEquals(w * h, frame.indices.size)
            assertTrue("Should have triggered at least one LZW clear/reset", frame.clearCount >= 2)
        }
    }

    @Test
    fun `fully transparent frame encodes cleanly`() {
        val w = 10
        val h = 10
        val pixels = IntArray(w * h) { 0x00000000 }
        val gif = Gif89Encoder.encode(listOf(Gif89Encoder.Frame(pixels, w, h, delayMs = 100)))
        val parsed = parseGif89a(gif)
        assertEquals(1, parsed.frames.size)
        assertTrue(parsed.frames[0].hasTransparency)
        assertEquals(255, parsed.frames[0].transparentIndex)
        val expected = ByteArray(w * h) { 255.toByte() }
        assertArrayEquals(expected, parsed.frames[0].indices)
    }

    @Test
    fun `encodes 16 frames of 240x240 well under 1000ms`() {
        val w = 240
        val h = 240
        val frameCount = 16
        val frames = (0 until frameCount).map { f ->
            val pixels = IntArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                val dx = x - (40 + f * 10)
                val dy = y - 120
                if (dx * dx + dy * dy < 900) {
                    0xFFFF4081.toInt()
                } else {
                    val r = (x * 255) / w
                    val g = (y * 255) / h
                    val b = ((f * 16) + ((x + y) / 4)) and 0xFF
                    (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            Gif89Encoder.Frame(pixels, w, h, delayMs = 50)
        }

        val startNs = System.nanoTime()
        val gif = Gif89Encoder.encode(frames)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertTrue("Expected < 1000ms, took ${elapsedMs}ms", elapsedMs < 1000L)
        assertTrue("Output should contain non-trivial compressed frame data", gif.size > 4096)
        assertEquals("GIF89a", String(gif, 0, 6, Charsets.US_ASCII))
        assertEquals(0x3B.toByte(), gif.last())

        val parsed = parseGif89a(gif)
        assertEquals(frameCount, parsed.frames.size)
        assertNotNull(parsed.netscapeLoopCount)
        for (frame in parsed.frames) {
            assertEquals(5, frame.delayCs)
            assertEquals(w * h, frame.indices.size)
        }
    }

    @Test
    fun `exact 512-code boundary before EOI decodes cleanly`() {
        // 15x17 = 255 pixels with 255 distinct colors -> 254 dictionary inserts (codes 258..511),
        // leaving nextCode == 512 right as the final prefix and EOI are emitted.
        val w = 15
        val h = 17
        val pixels = IntArray(w * h) { idx ->
            val r = (idx and 0x1F) shl 3
            val g = ((idx ushr 5) and 0x1F) shl 3
            (0xFF shl 24) or (r shl 16) or (g shl 8)
        }

        val gif = Gif89Encoder.encode(listOf(Gif89Encoder.Frame(pixels, w, h, delayMs = 80)))
        val parsed = parseGif89a(gif)
        assertEquals(1, parsed.frames.size)
        assertEquals(w * h, parsed.frames[0].indices.size)
    }

    @Test
    fun `varied opaque frame dimensions use disposal 2 and safe target dimensions prevent int overflow`() {
        val f1 = Gif89Encoder.Frame(IntArray(16 * 16) { 0xFFFF0000.toInt() }, 16, 16, 100)
        val f2 = Gif89Encoder.Frame(IntArray(8 * 8) { 0xFF00FF00.toInt() }, 8, 8, 100)
        val gif = Gif89Encoder.encode(listOf(f1, f2))
        val parsed = parseGif89a(gif)
        assertEquals(2, parsed.frames.size)
        assertEquals(2, parsed.frames[0].disposalMethod)
        assertEquals(2, parsed.frames[1].disposalMethod)

        val (tw, th) = Gif89Encoder.computeSafeTargetDimensions(50_000, 50_000, 65_535)
        assertTrue("Expected positive dims, got ${tw}x${th}", tw > 0 && th > 0)
        assertTrue("Expected safe pixel count, got ${tw.toLong() * th.toLong()}", tw.toLong() * th.toLong() <= 4_194_304L)
    }

    // ---- Minimal spec-compliant GIF89a parser + LZW decoder for round-trip verification ----

    private class DecodedFrame(
        val width: Int,
        val height: Int,
        val delayCs: Int,
        val disposalMethod: Int,
        val hasTransparency: Boolean,
        val transparentIndex: Int,
        val indices: ByteArray,
        val clearCount: Int
    )

    private class ParsedGif(
        val width: Int,
        val height: Int,
        val hasGct: Boolean,
        val gctSize: Int,
        val bgColorIndex: Int,
        val gct: ByteArray,
        val netscapeLoopCount: Int?,
        val frames: List<DecodedFrame>
    )

    private fun parseGif89a(data: ByteArray): ParsedGif {
        var pos = 0
        fun u8(): Int = data[pos++].toInt() and 0xFF
        fun u16(): Int {
            val lo = u8()
            val hi = u8()
            return lo or (hi shl 8)
        }

        val header = String(data, 0, 6, Charsets.US_ASCII)
        assertEquals("GIF89a", header)
        pos = 6

        val width = u16()
        val height = u16()
        val packed = u8()
        val hasGct = (packed and 0x80) != 0
        val gctSize = if (hasGct) 1 shl ((packed and 0x07) + 1) else 0
        val bgColorIndex = u8()
        u8() // aspect ratio

        val gct = if (hasGct) {
            val table = data.copyOfRange(pos, pos + gctSize * 3)
            pos += gctSize * 3
            table
        } else {
            ByteArray(0)
        }

        var netscapeLoopCount: Int? = null
        val frames = ArrayList<DecodedFrame>()

        var pendingDelay = 0
        var pendingDisposal = 0
        var pendingHasTrans = false
        var pendingTransIdx = 0

        loop@ while (pos < data.size) {
            when (val blockId = u8()) {
                0x3B -> break@loop // Trailer
                0x21 -> {
                    when (u8()) {
                        0xF9 -> {
                            assertEquals(4, u8())
                            val gcePacked = u8()
                            pendingDisposal = (gcePacked ushr 2) and 0x07
                            pendingHasTrans = (gcePacked and 0x01) != 0
                            pendingDelay = u16()
                            pendingTransIdx = u8()
                            assertEquals(0, u8())
                        }
                        0xFF -> {
                            val appBlockSize = u8()
                            val appId = String(data, pos, appBlockSize, Charsets.US_ASCII)
                            pos += appBlockSize
                            val subBlocks = readSubBlocks(data, pos)
                            pos = subBlocks.second
                            if (appId == "NETSCAPE2.0" && subBlocks.first.size >= 3) {
                                val sb = subBlocks.first
                                assertEquals(1, sb[0].toInt() and 0xFF)
                                netscapeLoopCount = (sb[1].toInt() and 0xFF) or
                                    ((sb[2].toInt() and 0xFF) shl 8)
                            }
                        }
                        else -> {
                            pos = readSubBlocks(data, pos).second
                        }
                    }
                }
                0x2C -> {
                    u16() // left
                    u16() // top
                    val fw = u16()
                    val fh = u16()
                    val imgPacked = u8()
                    if ((imgPacked and 0x80) != 0) {
                        val lctSize = 1 shl ((imgPacked and 0x07) + 1)
                        pos += lctSize * 3
                    }
                    val minCodeSize = u8()
                    val (compressed, nextPos) = readSubBlocks(data, pos)
                    pos = nextPos
                    val (pixels, clearCount) = decodeLzw(compressed, minCodeSize, fw * fh)
                    frames.add(
                        DecodedFrame(
                            width = fw,
                            height = fh,
                            delayCs = pendingDelay,
                            disposalMethod = pendingDisposal,
                            hasTransparency = pendingHasTrans,
                            transparentIndex = pendingTransIdx,
                            indices = pixels,
                            clearCount = clearCount
                        )
                    )
                    pendingDelay = 0
                    pendingDisposal = 0
                    pendingHasTrans = false
                    pendingTransIdx = 0
                }
                else -> throw AssertionError("Unexpected GIF block introducer 0x${blockId.toString(16)} at $pos")
            }
        }

        assertEquals("Trailer should be the final byte", data.size, pos)
        return ParsedGif(width, height, hasGct, gctSize, bgColorIndex, gct, netscapeLoopCount, frames)
    }

    private fun readSubBlocks(data: ByteArray, startPos: Int): Pair<ByteArray, Int> {
        var pos = startPos
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val len = data[pos++].toInt() and 0xFF
            if (len == 0) break
            out.write(data, pos, len)
            pos += len
        }
        return out.toByteArray() to pos
    }

    private fun decodeLzw(
        compressed: ByteArray,
        minCodeSize: Int,
        expectedPixels: Int
    ): Pair<ByteArray, Int> {
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1

        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1
        var codeLimit = 1 shl codeSize

        val prefixTable = IntArray(4096)
        val suffixTable = ByteArray(4096)
        val stack = ByteArray(4096)

        val output = ByteArray(expectedPixels)
        var outPos = 0

        var bitBuf = 0
        var bitCount = 0
        var bytePos = 0

        fun readCode(): Int {
            while (bitCount < codeSize) {
                assertTrue("Unexpected end of LZW stream", bytePos < compressed.size)
                bitBuf = bitBuf or ((compressed[bytePos++].toInt() and 0xFF) shl bitCount)
                bitCount += 8
            }
            val code = bitBuf and ((1 shl codeSize) - 1)
            bitBuf = bitBuf ushr codeSize
            bitCount -= codeSize
            return code
        }

        var prevCode = -1
        var firstChar = 0
        var clearCount = 0

        while (true) {
            val code = readCode()
            if (code == clearCode) {
                clearCount++
                codeSize = minCodeSize + 1
                nextCode = eoiCode + 1
                codeLimit = 1 shl codeSize
                prevCode = -1
                continue
            }
            if (code == eoiCode) {
                break
            }

            if (prevCode == -1) {
                assertTrue("First code after CLEAR must be literal", code < clearCode)
                output[outPos++] = code.toByte()
                prevCode = code
                firstChar = code
                continue
            }

            var inCode = code
            var top = 0
            if (code >= nextCode) {
                assertEquals("Invalid LZW KwKwK code", nextCode, code)
                stack[top++] = firstChar.toByte()
                inCode = prevCode
            }

            while (inCode >= clearCode) {
                stack[top++] = suffixTable[inCode]
                inCode = prefixTable[inCode]
            }
            firstChar = inCode
            stack[top++] = firstChar.toByte()

            while (top > 0) {
                output[outPos++] = stack[--top]
            }

            if (nextCode < 4096) {
                prefixTable[nextCode] = prevCode
                suffixTable[nextCode] = firstChar.toByte()
                nextCode++
                if (nextCode == codeLimit && codeSize < 12) {
                    codeSize++
                    codeLimit = 1 shl codeSize
                }
            }
            prevCode = code
        }

        assertEquals("Decoded pixel count mismatch", expectedPixels, outPos)
        return output to clearCount
    }
}
