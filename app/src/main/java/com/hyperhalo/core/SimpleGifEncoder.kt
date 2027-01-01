package com.hyperhalo.core

import java.io.BufferedOutputStream
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure Kotlin, zero-dependency GIF89a multi-frame encoder.
 * Uses a shared 256-color median-cut Global Color Table + 5-bit RGB lookup table for fast O(1)
 * pixel mapping and spec-compliant variable-width LZW compression.
 */
object SimpleGifEncoder {

    data class GifFrame(
        val width: Int,
        val height: Int,
        val argbPixels: IntArray,
        val delayMs: Int
    )

    private const val MAX_SAMPLE_PIXELS = 16_384
    private const val MIN_CODE_SIZE = 8
    private const val CLEAR_CODE = 256
    private const val EOI_CODE = 257
    private const val MAX_TABLE_SIZE = 4096

    fun encode(
        frames: List<GifFrame>,
        output: OutputStream,
        loopCount: Int = 0
    ): Boolean {
        if (frames.isEmpty()) return false
        val width = frames[0].width
        val height = frames[0].height
        if (width <= 0 || height <= 0 || width > 65535 || height > 65535) return false
        if (frames.any { it.width != width || it.height != height || it.argbPixels.size < width * height }) {
            return false
        }

        val palette = buildSharedMedianCutPalette(frames)
        val palR = IntArray(palette.size) { (palette[it] ushr 16) and 0xFF }
        val palG = IntArray(palette.size) { (palette[it] ushr 8) and 0xFF }
        val palB = IntArray(palette.size) { palette[it] and 0xFF }
        val lut = IntArray(32 * 32 * 32) { -1 }

        val out: OutputStream = if (output is BufferedOutputStream) {
            output
        } else {
            BufferedOutputStream(output, 16 * 1024)
        }

        // Header: GIF89a
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))

        // Logical Screen Descriptor (with 256-color Global Color Table: 0xF7 = 1 111 0 111)
        writeShortLE(out, width)
        writeShortLE(out, height)
        out.write(0xF7)
        out.write(0x00) // Background color index
        out.write(0x00) // Pixel aspect ratio

        // Global Color Table (256 * 3 bytes)
        for (i in 0 until 256) {
            val rgb = if (i < palette.size) palette[i] else 0
            out.write((rgb ushr 16) and 0xFF)
            out.write((rgb ushr 8) and 0xFF)
            out.write(rgb and 0xFF)
        }

        // NETSCAPE2.0 looping extension
        out.write(0x21)
        out.write(0xFF)
        out.write(0x0B)
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(0x03)
        out.write(0x01)
        writeShortLE(out, loopCount.coerceIn(0, 65535))
        out.write(0x00)

        val lzwScratch = LzwScratch()
        val indices = ByteArray(width * height)
        for (frame in frames) {
            val delayCs = max(2, (frame.delayMs + 5) / 10).coerceAtMost(65535)

            // Graphic Control Extension
            out.write(0x21)
            out.write(0xF9)
            out.write(0x04)
            out.write(0x00)
            writeShortLE(out, delayCs)
            out.write(0x00) // Transparent index (unused)
            out.write(0x00)

            // Image Descriptor
            out.write(0x2C)
            writeShortLE(out, 0)
            writeShortLE(out, 0)
            writeShortLE(out, width)
            writeShortLE(out, height)
            out.write(0x00) // No local color table

            // Quantize frame via lazy on-demand O(1) 5-bit RGB LUT
            val pixels = frame.argbPixels
            for (i in indices.indices) {
                val c = pixels[i]
                val r5 = (c ushr 19) and 0x1F
                val g5 = (c ushr 11) and 0x1F
                val b5 = (c ushr 3) and 0x1F
                val key = (r5 shl 10) or (g5 shl 5) or b5
                var palIdx = lut[key]
                if (palIdx < 0) {
                    palIdx = findNearestPaletteIndex(r5, g5, b5, palR, palG, palB)
                    lut[key] = palIdx
                }
                indices[i] = palIdx.toByte()
            }

            // Image Data (LZW)
            out.write(MIN_CODE_SIZE)
            encodeLzw(indices, out, lzwScratch)
            out.write(0x00) // Block terminator
        }

        // Trailer
        out.write(0x3B)
        out.flush()
        return true
    }

    private class ColorBox(val samples: IntArray, val start: Int, val end: Int) {
        var rMin = 255
        var rMax = 0
        var gMin = 255
        var gMax = 0
        var bMin = 255
        var bMax = 0

        init {
            for (i in start until end) {
                val c = samples[i]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                if (r < rMin) rMin = r
                if (r > rMax) rMax = r
                if (g < gMin) gMin = g
                if (g > gMax) gMax = g
                if (b < bMin) bMin = b
                if (b > bMax) bMax = b
            }
        }

        val rRange: Int get() = rMax - rMin
        val gRange: Int get() = gMax - gMin
        val bRange: Int get() = bMax - bMin
        val largestRange: Int get() = max(rRange, max(gRange, bRange))
        val count: Int get() = end - start

        fun averageColor(): Int {
            if (count <= 0) return 0
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            for (i in start until end) {
                val c = samples[i]
                rSum += (c ushr 16) and 0xFF
                gSum += (c ushr 8) and 0xFF
                bSum += c and 0xFF
            }
            val r = (rSum.toDouble() / count).roundToInt().coerceIn(0, 255)
            val g = (gSum.toDouble() / count).roundToInt().coerceIn(0, 255)
            val b = (bSum.toDouble() / count).roundToInt().coerceIn(0, 255)
            return (r shl 16) or (g shl 8) or b
        }

        fun split(): Pair<ColorBox, ColorBox>? {
            if (count < 2) return null
            val channel = when (largestRange) {
                rRange -> 16
                gRange -> 8
                else -> 0
            }
            // Fast 256-bin counting sort on the dominant channel
            val hist = IntArray(256)
            for (i in start until end) {
                hist[(samples[i] ushr channel) and 0xFF]++
            }
            val half = count / 2
            var acc = 0
            var splitBin = 0
            for (bin in 0 until 256) {
                acc += hist[bin]
                if (acc >= half) {
                    splitBin = bin
                    break
                }
            }
            // Partition in-place around splitBin
            var left = start
            var right = end - 1
            while (left <= right) {
                while (left <= right && ((samples[left] ushr channel) and 0xFF) <= splitBin) left++
                while (left <= right && ((samples[right] ushr channel) and 0xFF) > splitBin) right--
                if (left < right) {
                    val tmp = samples[left]
                    samples[left] = samples[right]
                    samples[right] = tmp
                    left++
                    right--
                }
            }
            var mid = left
            if (mid <= start || mid >= end) {
                mid = start + count / 2
            }
            return ColorBox(samples, start, mid) to ColorBox(samples, mid, end)
        }
    }

    private fun buildSharedMedianCutPalette(frames: List<GifFrame>): IntArray {
        val totalPixels = frames.sumOf { (it.width * it.height).toLong() }
        val step = max(1L, totalPixels / MAX_SAMPLE_PIXELS).toInt()
        val sampleList = ArrayList<Int>(minOf(MAX_SAMPLE_PIXELS, totalPixels.toInt()))
        var cursor = 0
        for (frame in frames) {
            val len = frame.width * frame.height
            var i = cursor
            while (i < len) {
                sampleList.add(frame.argbPixels[i] and 0x00FFFFFF)
                i += step
            }
            cursor = i - len
        }
        if (sampleList.isEmpty()) return IntArray(256)

        val samples = sampleList.toIntArray()
        val boxes = ArrayList<ColorBox>(256)
        boxes.add(ColorBox(samples, 0, samples.size))

        while (boxes.size < 256) {
            var bestIdx = -1
            var bestScore = -1
            for (i in boxes.indices) {
                val b = boxes[i]
                if (b.count < 2 || b.largestRange <= 0) continue
                val score = b.largestRange * (if (b.count > 16) 2 else 1)
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            if (bestIdx < 0) break
            val split = boxes[bestIdx].split() ?: break
            boxes[bestIdx] = split.first
            boxes.add(split.second)
        }

        val palette = IntArray(256)
        for (i in boxes.indices) {
            if (i >= 256) break
            palette[i] = boxes[i].averageColor()
        }
        return palette
    }

    private fun findNearestPaletteIndex(
        r5: Int,
        g5: Int,
        b5: Int,
        palR: IntArray,
        palG: IntArray,
        palB: IntArray
    ): Int {
        val r = (r5 shl 3) or (r5 ushr 2)
        val g = (g5 shl 3) or (g5 ushr 2)
        val b = (b5 shl 3) or (b5 ushr 2)
        var bestI = 0
        var bestDist = Int.MAX_VALUE
        for (p in palR.indices) {
            val dr = r - palR[p]
            val dg = g - palG[p]
            val db = b - palB[p]
            val dist = dr * dr * 3 + dg * dg * 4 + db * db * 2
            if (dist < bestDist) {
                bestDist = dist
                bestI = p
                if (dist == 0) break
            }
        }
        return bestI
    }

    private class LzwScratch {
        val hashSize = 8192
        val hashKeys = IntArray(hashSize)
        val hashVals = IntArray(hashSize)
        val hashEpochs = IntArray(hashSize)
        var epoch = 0

        fun nextEpoch() {
            if (epoch == Int.MAX_VALUE) {
                hashEpochs.fill(0)
                epoch = 1
            } else {
                epoch++
            }
        }
    }

    private class LzwBitWriter(private val out: OutputStream) {
        private val subBlock = ByteArray(255)
        private var blockLen = 0
        private var curAccum = 0
        private var curBits = 0

        fun writeCode(code: Int, codeSize: Int) {
            curAccum = curAccum or (code shl curBits)
            curBits += codeSize
            while (curBits >= 8) {
                emitByte((curAccum and 0xFF).toByte())
                curAccum = curAccum ushr 8
                curBits -= 8
            }
        }

        fun finish() {
            if (curBits > 0) {
                emitByte((curAccum and 0xFF).toByte())
                curAccum = 0
                curBits = 0
            }
            flushBlock()
        }

        private fun emitByte(b: Byte) {
            subBlock[blockLen++] = b
            if (blockLen == 255) {
                flushBlock()
            }
        }

        private fun flushBlock() {
            if (blockLen > 0) {
                out.write(blockLen)
                out.write(subBlock, 0, blockLen)
                blockLen = 0
            }
        }
    }

    private fun encodeLzw(indices: ByteArray, out: OutputStream, scratch: LzwScratch) {
        val writer = LzwBitWriter(out)
        val hashSize = scratch.hashSize
        val hashKeys = scratch.hashKeys
        val hashVals = scratch.hashVals
        val hashEpochs = scratch.hashEpochs
        scratch.nextEpoch()

        var codeSize = MIN_CODE_SIZE + 1 // 9
        var maxCode = (1 shl codeSize) - 1 // 511
        var nextCode = EOI_CODE + 1 // 258

        fun resetTable() {
            scratch.nextEpoch()
            codeSize = MIN_CODE_SIZE + 1
            maxCode = (1 shl codeSize) - 1
            nextCode = EOI_CODE + 1
        }

        writer.writeCode(CLEAR_CODE, codeSize)
        if (indices.isEmpty()) {
            writer.writeCode(EOI_CODE, codeSize)
            writer.finish()
            return
        }

        var prefix = indices[0].toInt() and 0xFF
        for (i in 1 until indices.size) {
            val k = indices[i].toInt() and 0xFF
            val key = (prefix shl 8) or k
            var slot = ((key * 2654435761L).toInt() ushr 19) and (hashSize - 1)
            val curEpoch = scratch.epoch
            var found = -1
            while (true) {
                if (hashEpochs[slot] != curEpoch) break
                if (hashKeys[slot] == key) {
                    found = hashVals[slot]
                    break
                }
                slot = (slot + 1) and (hashSize - 1)
            }
            if (found >= 0) {
                prefix = found
            } else {
                writer.writeCode(prefix, codeSize)
                if (nextCode < MAX_TABLE_SIZE) {
                    if (nextCode > maxCode && codeSize < 12) {
                        codeSize++
                        maxCode = (1 shl codeSize) - 1
                    }
                    hashEpochs[slot] = curEpoch
                    hashKeys[slot] = key
                    hashVals[slot] = nextCode++
                } else {
                    writer.writeCode(CLEAR_CODE, codeSize)
                    resetTable()
                }
                prefix = k
            }
        }

        writer.writeCode(prefix, codeSize)
        writer.writeCode(EOI_CODE, codeSize)
        writer.finish()
    }

    private fun writeShortLE(out: OutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }
}
