package com.hyperhalo.xposed

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/**
 * Fast, zero-dependency pure-Kotlin GIF89a encoder.
 *
 * The core [encode] pipeline operates exclusively on plain JVM primitives and arrays so it can be
 * exercised in plain JVM JUnit4 tests without Android framework dependencies or Robolectric.
 * [encodeBitmaps] is a thin Android wrapper that scales and extracts ARGB pixels before delegating
 * to [encode].
 */
object Gif89Encoder {

    private const val TRANSPARENT_INDEX = 255
    private const val MAX_OPAQUE_COLORS = 255
    private const val PALETTE_ENTRIES = 256
    private const val RGB555_TABLE_SIZE = 32768
    private const val MIN_CODE_SIZE = 8
    private const val CLEAR_CODE = 1 shl MIN_CODE_SIZE // 256
    private const val EOI_CODE = CLEAR_CODE + 1        // 257
    private const val MAX_CODE_SIZE = 12
    private const val MAX_TABLE_SIZE = 1 shl MAX_CODE_SIZE // 4096
    private const val HASH_SIZE = 8192
    private const val HASH_MASK = HASH_SIZE - 1
    private const val MAX_BITMAP_PIXELS = 4_194_304L // 2048 x 2048 safe pixel ceiling

    data class Frame(
        val argbPixels: IntArray,
        val width: Int,
        val height: Int,
        val delayMs: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return width == other.width &&
                height == other.height &&
                delayMs == other.delayMs &&
                argbPixels.contentEquals(other.argbPixels)
        }

        override fun hashCode(): Int {
            var result = argbPixels.contentHashCode()
            result = 31 * result + width
            result = 31 * result + height
            result = 31 * result + delayMs
            return result
        }
    }

    /**
     * Encodes [frames] into a spec-compliant GIF89a byte stream using an adaptive global 256-color
     * palette (up to 255 opaque colors via RGB555 median-cut, index 255 reserved for transparency)
     * and variable-width LSB-first LZW compression.
     *
     * @param frames Ordered list of ARGB frames. Empty or invalid frames are skipped.
     * @param loopCount NETSCAPE2.0 loop count (`0` = infinite loop; negative omits the extension).
     */
    fun encode(frames: List<Frame>, loopCount: Int = 0): ByteArray {
        if (frames.isEmpty()) return ByteArray(0)

        val validFrames = ArrayList<Frame>(frames.size)
        var canvasWidth = 0
        var canvasHeight = 0
        var maxFramePixels = 0

        for (frame in frames) {
            val w = frame.width
            val h = frame.height
            if (w <= 0 || h <= 0 || w > 65535 || h > 65535) continue
            val pixelCount = w.toLong() * h.toLong()
            if (pixelCount > frame.argbPixels.size.toLong()) continue
            validFrames.add(frame)
            if (w > canvasWidth) canvasWidth = w
            if (h > canvasHeight) canvasHeight = h
            if (pixelCount.toInt() > maxFramePixels) maxFramePixels = pixelCount.toInt()
        }

        if (validFrames.isEmpty()) return ByteArray(0)

        // 1. Build RGB555 histogram & detect transparency across all frames.
        val histogram = IntArray(RGB555_TABLE_SIZE)
        var hasTransparency = false
        for (frame in validFrames) {
            val pixels = frame.argbPixels
            val count = frame.width * frame.height
            var i = 0
            while (i < count) {
                val p = pixels[i]
                if ((p ushr 24) < 128) {
                    hasTransparency = true
                } else {
                    histogram[toRgb555(p)]++
                }
                i++
            }
        }

        // 2. Quantize histogram to <= 255 opaque palette colors + index 255 reserved.
        val palette = buildPalette(histogram)

        // 3. Emit GIF89a stream.
        val estimatedSize = (1024L + validFrames.size.toLong() * (maxFramePixels.toLong() / 4L).coerceAtLeast(256L))
            .coerceIn(1024L, 4L * 1024L * 1024L)
            .toInt()
        val out = ByteArrayOutputStream(estimatedSize)

        // Header: "GIF89a"
        out.write(0x47) // G
        out.write(0x49) // I
        out.write(0x46) // F
        out.write(0x38) // 8
        out.write(0x39) // 9
        out.write(0x61) // a

        // Logical Screen Descriptor (7 bytes)
        writeShortLE(out, canvasWidth)
        writeShortLE(out, canvasHeight)
        // Packed: GCT flag = 1, Color resolution = 7 (8-bit), Sort = 0, GCT size = 7 (256 colors)
        out.write(0xF7)
        out.write(if (hasTransparency) TRANSPARENT_INDEX else 0)
        out.write(0x00) // Pixel aspect ratio

        // Global Color Table (256 * 3 = 768 bytes)
        out.write(palette.rgbBytes)

        // NETSCAPE2.0 Application Extension for looping
        if (loopCount >= 0) {
            writeNetscapeLoopExtension(out, loopCount.coerceIn(0, 65535))
        }

        // Reusable per-frame buffers to keep allocations flat across multi-frame animations.
        val indexedPixels = ByteArray(maxFramePixels)
        val lzwEncoder = LzwEncoder()

        val hasVariedDimensions = validFrames.any { it.width != canvasWidth || it.height != canvasHeight }
        val gcePacked = when {
            hasTransparency -> {
                // Disposal = 2 (restore to background), User Input = 0, Transparent Flag = 1
                (2 shl 2) or 1
            }
            hasVariedDimensions -> {
                // Disposal = 2 (restore to background), User Input = 0, Transparent Flag = 0
                // Prevents smaller subsequent frames from smearing over larger previous frames.
                2 shl 2
            }
            else -> {
                // Disposal = 1 (do not dispose), User Input = 0, Transparent Flag = 0
                1 shl 2
            }
        }
        val transparentIdxByte = if (hasTransparency) TRANSPARENT_INDEX else 0

        for (frame in validFrames) {
            val w = frame.width
            val h = frame.height
            val count = w * h

            // Map ARGB pixels to palette indices via O(1) RGB555 lookup cache.
            mapFramePixels(frame.argbPixels, count, palette, indexedPixels)

            // Graphics Control Extension (8 bytes)
            val delayCs = (frame.delayMs / 10).coerceIn(2, 65535)
            out.write(0x21) // Extension Introducer
            out.write(0xF9) // Graphic Control Label
            out.write(0x04) // Block Size
            out.write(gcePacked)
            writeShortLE(out, delayCs)
            out.write(transparentIdxByte)
            out.write(0x00) // Block Terminator

            // Image Descriptor (10 bytes)
            out.write(0x2C) // Image Separator
            writeShortLE(out, 0) // Left
            writeShortLE(out, 0) // Top
            writeShortLE(out, w)
            writeShortLE(out, h)
            out.write(0x00) // Packed: no local color table, non-interlaced

            // LZW Image Data
            lzwEncoder.encode(indexedPixels, count, out)
        }

        // GIF Trailer
        out.write(0x3B)

        return out.toByteArray()
    }

    /**
     * Scales [frames] (each a `Pair<Bitmap, delayMs>`) uniformly so the longest side does not
     * exceed [maxSide], extracts ARGB pixels, recycles any temporary bitmaps, and delegates to
     * [encode].
     */
    fun encodeBitmaps(frames: List<Pair<Bitmap, Int>>, maxSide: Int = 360): ByteArray {
        if (frames.isEmpty()) return ByteArray(0)

        val valid = ArrayList<Pair<Bitmap, Int>>(frames.size)
        for (pair in frames) {
            val bmp = pair.first
            if (!bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                valid.add(pair)
            }
        }
        if (valid.isEmpty()) return ByteArray(0)

        val firstBmp = valid[0].first
        val (targetW, targetH) = computeSafeTargetDimensions(firstBmp.width, firstBmp.height, maxSide)
        val pixelCount = targetW * targetH
        val encodedFrames = ArrayList<Frame>(valid.size)

        for ((bmp, delayMs) in valid) {
            if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) continue

            var scaled: Bitmap? = null
            var softwareCopy: Bitmap? = null
            try {
                // Copy HARDWARE bitmaps to software ARGB_8888 BEFORE createScaledBitmap to avoid
                // "Software rendering doesn't support hardware bitmaps" crashes.
                val srcReadable = if (bmp.config == Bitmap.Config.HARDWARE) {
                    bmp.copy(Bitmap.Config.ARGB_8888, false)?.also {
                        softwareCopy = it
                    } ?: continue
                } else {
                    bmp
                }

                val sized = if (srcReadable.width != targetW || srcReadable.height != targetH) {
                    Bitmap.createScaledBitmap(srcReadable, targetW, targetH, true).also {
                        if (it !== srcReadable) scaled = it
                    }
                } else {
                    srcReadable
                }

                val pixels = IntArray(pixelCount)
                sized.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
                encodedFrames.add(Frame(pixels, targetW, targetH, delayMs))
            } finally {
                scaled?.let { if (!it.isRecycled) it.recycle() }
                softwareCopy?.let { if (!it.isRecycled) it.recycle() }
            }
        }

        if (encodedFrames.isEmpty()) return ByteArray(0)
        return encode(encodedFrames, loopCount = 0)
    }

    internal fun computeSafeTargetDimensions(srcW: Int, srcH: Int, maxSide: Int): Pair<Int, Int> {
        val limit = maxSide.coerceIn(1, 65535)
        val longest = maxOf(srcW, srcH).coerceAtLeast(1)
        var targetW: Int
        var targetH: Int
        if (longest > limit) {
            val scale = limit.toDouble() / longest.toDouble()
            targetW = (srcW * scale).toInt().coerceIn(1, 65535)
            targetH = (srcH * scale).toInt().coerceIn(1, 65535)
        } else {
            targetW = srcW.coerceIn(1, 65535)
            targetH = srcH.coerceIn(1, 65535)
        }
        val pixels = targetW.toLong() * targetH.toLong()
        if (pixels > MAX_BITMAP_PIXELS) {
            val downscale = kotlin.math.sqrt(MAX_BITMAP_PIXELS.toDouble() / pixels.toDouble())
            targetW = (targetW * downscale).toInt().coerceIn(1, 65535)
            targetH = (targetH * downscale).toInt().coerceIn(1, 65535)
        }
        return targetW to targetH
    }

    private class QuantizedPalette(
        val rgbBytes: ByteArray,
        val palR: IntArray,
        val palG: IntArray,
        val palB: IntArray,
        val activeCount: Int,
        val rgb555Cache: IntArray
    )

    private fun buildPalette(histogram: IntArray): QuantizedPalette {
        var uniqueCount = 0
        for (i in 0 until RGB555_TABLE_SIZE) {
            if (histogram[i] > 0) uniqueCount++
        }

        val palR = IntArray(PALETTE_ENTRIES)
        val palG = IntArray(PALETTE_ENTRIES)
        val palB = IntArray(PALETTE_ENTRIES)
        val rgb555Cache = IntArray(RGB555_TABLE_SIZE) { -1 }

        val activeCount: Int
        if (uniqueCount == 0) {
            activeCount = 0
        } else if (uniqueCount <= MAX_OPAQUE_COLORS) {
            // Exact palette: every unique RGB555 color gets its own entry and O(1) cache hit.
            var idx = 0
            for (key in 0 until RGB555_TABLE_SIZE) {
                if (histogram[key] > 0) {
                    palR[idx] = expand5To8((key ushr 10) and 0x1F)
                    palG[idx] = expand5To8((key ushr 5) and 0x1F)
                    palB[idx] = expand5To8(key and 0x1F)
                    rgb555Cache[key] = idx
                    idx++
                }
            }
            activeCount = idx
        } else {
            val colors = IntArray(uniqueCount)
            var pos = 0
            for (key in 0 until RGB555_TABLE_SIZE) {
                if (histogram[key] > 0) {
                    colors[pos++] = key
                }
            }
            activeCount = medianCut(colors, histogram, palR, palG, palB)
        }

        // Fill any unused opaque slots (activeCount..254) with a 6x6x6 cube + grayscale ramp.
        fillFallbackSlots(palR, palG, palB, activeCount)

        // Reserve index 255 as black (used for transparency when hasTransparency == true).
        palR[TRANSPARENT_INDEX] = 0
        palG[TRANSPARENT_INDEX] = 0
        palB[TRANSPARENT_INDEX] = 0

        val rgbBytes = ByteArray(PALETTE_ENTRIES * 3)
        var offset = 0
        for (i in 0 until PALETTE_ENTRIES) {
            rgbBytes[offset++] = palR[i].toByte()
            rgbBytes[offset++] = palG[i].toByte()
            rgbBytes[offset++] = palB[i].toByte()
        }

        return QuantizedPalette(rgbBytes, palR, palG, palB, activeCount, rgb555Cache)
    }

    /**
     * Adaptive median-cut over RGB555 histogram buckets using 32-bin counting sort per split.
     * Returns the number of generated palette entries (1..[MAX_OPAQUE_COLORS]).
     */
    private fun medianCut(
        colors: IntArray,
        histogram: IntArray,
        palR: IntArray,
        palG: IntArray,
        palB: IntArray
    ): Int {
        val boxStart = IntArray(MAX_OPAQUE_COLORS)
        val boxEnd = IntArray(MAX_OPAQUE_COLORS)
        val boxAxis = IntArray(MAX_OPAQUE_COLORS)
        val boxMinV = IntArray(MAX_OPAQUE_COLORS)
        val boxMaxV = IntArray(MAX_OPAQUE_COLORS)
        val boxPixels = LongArray(MAX_OPAQUE_COLORS)
        val boxScore = LongArray(MAX_OPAQUE_COLORS)

        fun computeBox(b: Int, start: Int, end: Int) {
            boxStart[b] = start
            boxEnd[b] = end
            var minR = 31
            var maxR = 0
            var minG = 31
            var maxG = 0
            var minB = 31
            var maxB = 0
            var totalPixels = 0L

            var i = start
            while (i < end) {
                val c = colors[i]
                val r = (c ushr 10) and 0x1F
                val g = (c ushr 5) and 0x1F
                val bl = c and 0x1F
                if (r < minR) minR = r
                if (r > maxR) maxR = r
                if (g < minG) minG = g
                if (g > maxG) maxG = g
                if (bl < minB) minB = bl
                if (bl > maxB) maxB = bl
                totalPixels += histogram[c].toLong()
                i++
            }

            boxPixels[b] = totalPixels
            val rangeR = maxR - minR
            val rangeG = maxG - minG
            val rangeB = maxB - minB

            val axis: Int
            val maxRange: Int
            if (rangeG >= rangeR && rangeG >= rangeB) {
                axis = 1
                maxRange = rangeG
                boxMinV[b] = minG
                boxMaxV[b] = maxG
            } else if (rangeR >= rangeB) {
                axis = 0
                maxRange = rangeR
                boxMinV[b] = minR
                boxMaxV[b] = maxR
            } else {
                axis = 2
                maxRange = rangeB
                boxMinV[b] = minB
                boxMaxV[b] = maxB
            }

            boxAxis[b] = axis
            boxScore[b] = if (end - start <= 1 || maxRange == 0) 0L else totalPixels * maxRange.toLong()
        }

        computeBox(0, 0, colors.size)
        var boxCount = 1

        val binColorCounts = IntArray(32)
        val binPixelCounts = LongArray(32)
        val binOffsets = IntArray(32)
        val scratch = IntArray(colors.size)

        while (boxCount < MAX_OPAQUE_COLORS) {
            var bestBox = -1
            var bestScore = 0L
            for (b in 0 until boxCount) {
                val s = boxScore[b]
                if (s > bestScore) {
                    bestScore = s
                    bestBox = b
                }
            }
            if (bestBox < 0) break

            val start = boxStart[bestBox]
            val end = boxEnd[bestBox]
            val shift = when (boxAxis[bestBox]) {
                0 -> 10
                1 -> 5
                else -> 0
            }
            val minV = boxMinV[bestBox]
            val maxV = boxMaxV[bestBox]

            binColorCounts.fill(0)
            binPixelCounts.fill(0L)

            var i = start
            while (i < end) {
                val c = colors[i]
                val v = (c ushr shift) and 0x1F
                binColorCounts[v]++
                binPixelCounts[v] += histogram[c].toLong()
                i++
            }

            // Counting-sort colors[start until end] by channel value (0..31).
            var accOffset = 0
            for (v in minV..maxV) {
                binOffsets[v] = accOffset
                accOffset += binColorCounts[v]
            }
            i = start
            while (i < end) {
                val c = colors[i]
                val v = (c ushr shift) and 0x1F
                scratch[binOffsets[v]++] = c
                i++
            }
            System.arraycopy(scratch, 0, colors, start, end - start)

            // Split on a channel-value boundary near median pixel weight.
            val halfPixels = boxPixels[bestBox] ushr 1
            var accPixels = 0L
            var accColors = 0
            var v = minV
            while (v < maxV) {
                accPixels += binPixelCounts[v]
                accColors += binColorCounts[v]
                if (accPixels >= halfPixels) break
                v++
            }

            val mid = (start + accColors).coerceIn(start + 1, end - 1)
            computeBox(bestBox, start, mid)
            computeBox(boxCount, mid, end)
            boxCount++
        }

        // Compute weighted RGB centroids for each box.
        for (b in 0 until boxCount) {
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var sumW = 0L
            var i = boxStart[b]
            val end = boxEnd[b]
            while (i < end) {
                val c = colors[i]
                val w = histogram[c].toLong()
                sumR += expand5To8((c ushr 10) and 0x1F).toLong() * w
                sumG += expand5To8((c ushr 5) and 0x1F).toLong() * w
                sumB += expand5To8(c and 0x1F).toLong() * w
                sumW += w
                i++
            }
            if (sumW > 0L) {
                val half = sumW ushr 1
                palR[b] = ((sumR + half) / sumW).toInt().coerceIn(0, 255)
                palG[b] = ((sumG + half) / sumW).toInt().coerceIn(0, 255)
                palB[b] = ((sumB + half) / sumW).toInt().coerceIn(0, 255)
            }
        }

        return boxCount
    }

    private fun fillFallbackSlots(
        palR: IntArray,
        palG: IntArray,
        palB: IntArray,
        startIndex: Int
    ) {
        var idx = startIndex
        if (idx >= MAX_OPAQUE_COLORS) return

        // 6x6x6 RGB color cube (216 colors)
        var r = 0
        while (r < 6 && idx < MAX_OPAQUE_COLORS) {
            val rv = r * 51
            var g = 0
            while (g < 6 && idx < MAX_OPAQUE_COLORS) {
                val gv = g * 51
                var b = 0
                while (b < 6 && idx < MAX_OPAQUE_COLORS) {
                    palR[idx] = rv
                    palG[idx] = gv
                    palB[idx] = b * 51
                    idx++
                    b++
                }
                g++
            }
            r++
        }

        // Grayscale ramp for any remaining slots up to index 254.
        val remaining = MAX_OPAQUE_COLORS - idx
        if (remaining > 0) {
            val denom = (remaining - 1).coerceAtLeast(1)
            for (step in 0 until remaining) {
                val v = (step * 255) / denom
                palR[idx] = v
                palG[idx] = v
                palB[idx] = v
                idx++
            }
        }
    }

    private fun mapFramePixels(
        argbPixels: IntArray,
        count: Int,
        palette: QuantizedPalette,
        outIndices: ByteArray
    ) {
        val cache = palette.rgb555Cache
        val palR = palette.palR
        val palG = palette.palG
        val palB = palette.palB
        val searchLimit = if (palette.activeCount > 0) palette.activeCount else MAX_OPAQUE_COLORS

        var i = 0
        while (i < count) {
            val p = argbPixels[i]
            if ((p ushr 24) < 128) {
                outIndices[i] = TRANSPARENT_INDEX.toByte()
            } else {
                val key = toRgb555(p)
                var idx = cache[key]
                if (idx < 0) {
                    val r = expand5To8((key ushr 10) and 0x1F)
                    val g = expand5To8((key ushr 5) and 0x1F)
                    val b = expand5To8(key and 0x1F)
                    idx = findNearestColor(r, g, b, palR, palG, palB, searchLimit)
                    cache[key] = idx
                }
                outIndices[i] = idx.toByte()
            }
            i++
        }
    }

    private fun findNearestColor(
        r: Int,
        g: Int,
        b: Int,
        palR: IntArray,
        palG: IntArray,
        palB: IntArray,
        limit: Int
    ): Int {
        var bestIdx = 0
        var bestDist = Int.MAX_VALUE
        var i = 0
        while (i < limit) {
            val dr = r - palR[i]
            val dg = g - palG[i]
            val db = b - palB[i]
            val dist = dr * dr + dg * dg + db * db
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
                if (dist == 0) break
            }
            i++
        }
        return bestIdx
    }

    private fun writeNetscapeLoopExtension(out: ByteArrayOutputStream, loopCount: Int) {
        out.write(0x21) // Extension Introducer
        out.write(0xFF) // Application Extension Label
        out.write(0x0B) // Block Size = 11
        // "NETSCAPE2.0"
        out.write(0x4E) // N
        out.write(0x45) // E
        out.write(0x54) // T
        out.write(0x53) // S
        out.write(0x43) // C
        out.write(0x41) // A
        out.write(0x50) // P
        out.write(0x45) // E
        out.write(0x32) // 2
        out.write(0x2E) // .
        out.write(0x30) // 0
        out.write(0x03) // Sub-block Size = 3
        out.write(0x01) // Sub-block ID = 1
        writeShortLE(out, loopCount)
        out.write(0x00) // Block Terminator
    }

    private fun writeShortLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    private fun toRgb555(argb: Int): Int {
        return ((argb ushr 9) and 0x7C00) or ((argb ushr 6) and 0x03E0) or ((argb ushr 3) and 0x001F)
    }

    private fun expand5To8(v5: Int): Int {
        return (v5 shl 3) or (v5 ushr 2)
    }

    /**
     * Reusable GIF89a LZW encoder with O(1) epoch-based hash table reset and LSB-first sub-block
     * bit packing (minCodeSize = 8, variable code width 9..12 bits).
     */
    private class LzwEncoder {
        private val hashKeys = IntArray(HASH_SIZE)
        private val hashVals = IntArray(HASH_SIZE)
        private val hashEpoch = IntArray(HASH_SIZE)
        private val subBlock = ByteArray(255)
        private var gen = 0

        private var bitBuffer = 0
        private var bitCount = 0
        private var subBlockLen = 0

        fun encode(indexedPixels: ByteArray, length: Int, out: ByteArrayOutputStream) {
            out.write(MIN_CODE_SIZE)

            bitBuffer = 0
            bitCount = 0
            subBlockLen = 0

            resetTable()
            var codeSize = MIN_CODE_SIZE + 1 // 9
            var codeLimit = 1 shl codeSize   // 512
            var nextCode = EOI_CODE + 1      // 258

            emitCode(CLEAR_CODE, codeSize, out)

            if (length == 0) {
                emitCode(EOI_CODE, codeSize, out)
                finishBlocks(out)
                return
            }

            var prefix = indexedPixels[0].toInt() and 0xFF
            var i = 1
            while (i < length) {
                val k = indexedPixels[i].toInt() and 0xFF
                val key = (prefix shl 8) or k

                var slot = ((key * -1640531527) ushr 19) and HASH_MASK
                var found = -1
                while (hashEpoch[slot] == gen) {
                    if (hashKeys[slot] == key) {
                        found = hashVals[slot]
                        break
                    }
                    slot = (slot + 1) and HASH_MASK
                }

                if (found >= 0) {
                    prefix = found
                } else {
                    emitCode(prefix, codeSize, out)
                    if (nextCode < MAX_TABLE_SIZE) {
                        hashEpoch[slot] = gen
                        hashKeys[slot] = key
                        hashVals[slot] = nextCode
                        if (nextCode == codeLimit) {
                            codeSize++
                            codeLimit = 1 shl codeSize
                        }
                        nextCode++
                    } else {
                        emitCode(CLEAR_CODE, codeSize, out)
                        resetTable()
                        codeSize = MIN_CODE_SIZE + 1
                        codeLimit = 1 shl codeSize
                        nextCode = EOI_CODE + 1
                    }
                    prefix = k
                }
                i++
            }

            emitCode(prefix, codeSize, out)
            if (nextCode == codeLimit && codeSize < MAX_CODE_SIZE) {
                codeSize++
            }
            emitCode(EOI_CODE, codeSize, out)
            finishBlocks(out)
        }

        private fun resetTable() {
            gen++
            if (gen == Int.MAX_VALUE) {
                hashEpoch.fill(0)
                gen = 1
            }
        }

        private fun emitCode(code: Int, codeSize: Int, out: ByteArrayOutputStream) {
            bitBuffer = bitBuffer or (code shl bitCount)
            bitCount += codeSize
            while (bitCount >= 8) {
                subBlock[subBlockLen++] = (bitBuffer and 0xFF).toByte()
                bitBuffer = bitBuffer ushr 8
                bitCount -= 8
                if (subBlockLen == 255) {
                    out.write(255)
                    out.write(subBlock, 0, 255)
                    subBlockLen = 0
                }
            }
        }

        private fun finishBlocks(out: ByteArrayOutputStream) {
            if (bitCount > 0) {
                subBlock[subBlockLen++] = (bitBuffer and 0xFF).toByte()
                bitBuffer = 0
                bitCount = 0
            }
            if (subBlockLen > 0) {
                out.write(subBlockLen)
                out.write(subBlock, 0, subBlockLen)
                subBlockLen = 0
            }
            out.write(0x00) // Sub-block terminator
        }
    }
}
