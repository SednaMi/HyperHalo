package com.hyperhalo.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32
import kotlin.math.min

/**
 * Pure-Kotlin APNG chunk parser and standalone-PNG frame assembler.
 *
 * Android's `Movie` and `ImageDecoder` do not reliably animate disk APNG files (often decoding
 * only frame 0 as a static `BitmapDrawable`). By rewriting each `fcTL` + `IDAT`/`fdAT` sequence
 * into a standard standalone PNG byte buffer with valid CRC32 checksums, callers can decode each
 * frame cleanly with `BitmapFactory` and composite with full APNG `dispose_op` / `blend_op`
 * semantics before encoding to GIF89a.
 */
object ApngFrameExtractor {

    const val DISPOSE_OP_NONE = 0
    const val DISPOSE_OP_BACKGROUND = 1
    const val DISPOSE_OP_PREVIOUS = 2

    const val BLEND_OP_SOURCE = 0
    const val BLEND_OP_OVER = 1

    private const val MAX_CANVAS_SIDE = 4096
    private const val MAX_INPUT_BYTES = 16 * 1024 * 1024
    private const val MAX_HEADER_PROBE_BYTES = 64 * 1024
    private const val MAX_HEADER_PROBE_CHUNKS = 128
    private const val DEFAULT_DELAY_MS = 80

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val IEND_CHUNK = byteArrayOf(
        0x00, 0x00, 0x00, 0x00,
        'I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(),
        0xAE.toByte(), 0x42, 0x60, 0x82.toByte()
    )

    data class FrameSpec(
        val pngBytes: ByteArray,
        val width: Int,
        val height: Int,
        val xOffset: Int,
        val yOffset: Int,
        val delayMs: Int,
        val disposeOp: Int,
        val blendOp: Int
    )

    data class ParsedApng(
        val canvasWidth: Int,
        val canvasHeight: Int,
        val loopCount: Int,
        val frames: List<FrameSpec>
    )

    private data class FrameControl(
        val width: Int,
        val height: Int,
        val xOffset: Int,
        val yOffset: Int,
        val delayMs: Int,
        val disposeOp: Int,
        val blendOp: Int
    )

    private data class RawChunk(
        val type: String,
        val dataOffset: Int,
        val dataLength: Int
    )

    fun isPngSignature(bytes: ByteArray): Boolean =
        bytes.size >= PNG_SIGNATURE.size && PNG_SIGNATURE.indices.all { bytes[it] == PNG_SIGNATURE[it] }

    /**
     * Walks PNG chunk headers in [bytes] to check whether an `acTL` chunk appears before `IDAT`.
     * Returns `false` if truncated before `acTL` is seen.
     */
    fun isApngBytes(bytes: ByteArray): Boolean {
        if (!isPngSignature(bytes) || bytes.size < 20) return false
        var off = 8
        var chunks = 0
        while (chunks < MAX_HEADER_PROBE_CHUNKS && off + 8 <= bytes.size) {
            val len = readU32Be(bytes, off)
            if (len < 0L || len > Int.MAX_VALUE.toLong()) return false
            val t0 = bytes[off + 4]
            val t1 = bytes[off + 5]
            val t2 = bytes[off + 6]
            val t3 = bytes[off + 7]
            if (t0 == 'a'.code.toByte() && t1 == 'c'.code.toByte() &&
                t2 == 'T'.code.toByte() && t3 == 'L'.code.toByte()
            ) {
                if (len >= 8L && off + 12 <= bytes.size) {
                    val numFrames = readU32Be(bytes, off + 8)
                    return numFrames > 1L
                }
                return true
            }
            if ((t0 == 'I'.code.toByte() && t1 == 'D'.code.toByte() &&
                    t2 == 'A'.code.toByte() && t3 == 'T'.code.toByte()) ||
                (t0 == 'I'.code.toByte() && t1 == 'E'.code.toByte() &&
                    t2 == 'N'.code.toByte() && t3 == 'D'.code.toByte())
            ) {
                return false
            }
            val nextOff = off.toLong() + 12L + len
            if (nextOff <= off.toLong() || nextOff > bytes.size.toLong()) {
                return false
            }
            off = nextOff.toInt()
            chunks++
        }
        return false
    }

    /**
     * Streams PNG chunk headers sequentially from [file] (skipping over large ancillary chunks
     * such as `iCCP` or `eXIf` without reading the entire file) to detect APNG accurately.
     */
    fun isApngFile(file: File): Boolean {
        if (!file.isFile || file.length() < 32L) return false
        return runCatching {
            val fileLen = file.length()
            RandomAccessFile(file, "r").use { raf ->
                val sig = ByteArray(8)
                if (raf.read(sig) != 8 || !isPngSignature(sig)) return@use false
                val hdr = ByteArray(8)
                var pos = 8L
                var chunks = 0
                val maxWalkPos = min(fileLen, MAX_HEADER_PROBE_BYTES.toLong())
                while (chunks < MAX_HEADER_PROBE_CHUNKS && pos + 8L <= maxWalkPos) {
                    raf.seek(pos)
                    if (raf.read(hdr) != 8) return@use false
                    val len = readU32Be(hdr, 0)
                    if (len < 0L || len > fileLen) return@use false
                    val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
                    when (type) {
                        "acTL" -> {
                            if (len >= 8L && pos + 12L <= fileLen) {
                                val numFramesBuf = ByteArray(4)
                                if (raf.read(numFramesBuf) == 4) {
                                    return@use readU32Be(numFramesBuf, 0) > 1L
                                }
                            }
                            return@use true
                        }
                        "IDAT", "IEND" -> return@use false
                    }
                    val nextPos = pos + 12L + len
                    if (nextPos <= pos || nextPos > fileLen) return@use false
                    pos = nextPos
                    chunks++
                }
                false
            }
        }.getOrDefault(false)
    }

    fun parseFrames(
        bytes: ByteArray,
        maxFrames: Int = 64
    ): ParsedApng? {
        if (!isPngSignature(bytes) || bytes.size < 33 || bytes.size > MAX_INPUT_BYTES) return null

        var ihdrData: ByteArray? = null
        var canvasW = 0
        var canvasH = 0
        var hasActl = false
        var loopCount = 0
        val sharedAncillary = ArrayList<RawChunk>(4)

        var currentControl: FrameControl? = null
        val currentFrameDataChunks = ArrayList<ByteArray>(2)
        val rawFrames = ArrayList<Pair<FrameControl, List<ByteArray>>>()
        var sawIdat = false

        fun flushCurrentFrame() {
            val ctrl = currentControl ?: return
            if (currentFrameDataChunks.isNotEmpty()) {
                rawFrames.add(ctrl to currentFrameDataChunks.toList())
            }
            currentControl = null
            currentFrameDataChunks.clear()
        }

        var off = 8
        while (off + 12 <= bytes.size) {
            val lenLong = readU32Be(bytes, off)
            if (lenLong < 0L || lenLong > (bytes.size - off - 12).toLong()) break
            val len = lenLong.toInt()
            val dataOff = off + 8
            val type = String(bytes, off + 4, 4, Charsets.ISO_8859_1)

            when (type) {
                "IHDR" -> {
                    if (len != 13) return null
                    ihdrData = bytes.copyOfRange(dataOff, dataOff + 13)
                    canvasW = readU32Be(bytes, dataOff).toInt()
                    canvasH = readU32Be(bytes, dataOff + 4).toInt()
                    if (canvasW !in 1..MAX_CANVAS_SIDE || canvasH !in 1..MAX_CANVAS_SIDE) return null
                }

                "PLTE", "tRNS", "sRGB", "gAMA", "cHRM" -> {
                    if (!sawIdat && len <= 65536) {
                        sharedAncillary.add(RawChunk(type, dataOff, len))
                    }
                }

                "acTL" -> {
                    if (len < 8) return null
                    val numFrames = readU32Be(bytes, dataOff)
                    if (numFrames <= 1L) return null
                    hasActl = true
                    loopCount = readU32Be(bytes, dataOff + 4).toInt().coerceAtLeast(0)
                }

                "fcTL" -> {
                    if (len < 26 || !hasActl || ihdrData == null) {
                        off += 12 + len
                        continue
                    }
                    flushCurrentFrame()
                    val fw = readU32Be(bytes, dataOff + 4).toInt()
                    val fh = readU32Be(bytes, dataOff + 8).toInt()
                    val fx = readU32Be(bytes, dataOff + 12).toInt()
                    val fy = readU32Be(bytes, dataOff + 16).toInt()
                    if (fw <= 0 || fh <= 0 || fx < 0 || fy < 0 ||
                        fx.toLong() + fw.toLong() > canvasW.toLong() ||
                        fy.toLong() + fh.toLong() > canvasH.toLong()
                    ) {
                        return null
                    }
                    val delayNum = readU16Be(bytes, dataOff + 20)
                    val delayDenRaw = readU16Be(bytes, dataOff + 22)
                    val delayDen = if (delayDenRaw == 0) 100 else delayDenRaw
                    val delayMs = if (delayNum <= 0) {
                        DEFAULT_DELAY_MS
                    } else {
                        ((delayNum.toLong() * 1000L) / delayDen.toLong()).toInt().coerceIn(20, 2000)
                    }
                    val disposeOp = bytes[dataOff + 24].toInt() and 0xFF
                    val blendOp = bytes[dataOff + 25].toInt() and 0xFF
                    currentControl = FrameControl(
                        width = fw,
                        height = fh,
                        xOffset = fx,
                        yOffset = fy,
                        delayMs = delayMs,
                        disposeOp = disposeOp,
                        blendOp = blendOp
                    )
                }

                "IDAT" -> {
                    sawIdat = true
                    if (currentControl != null && len > 0) {
                        currentFrameDataChunks.add(bytes.copyOfRange(dataOff, dataOff + len))
                    }
                }

                "fdAT" -> {
                    if (currentControl != null && len > 4) {
                        // Strip 4-byte sequence_number prefix so payload becomes standard IDAT data.
                        currentFrameDataChunks.add(bytes.copyOfRange(dataOff + 4, dataOff + len))
                    }
                }

                "IEND" -> {
                    flushCurrentFrame()
                    break
                }
            }
            off += 12 + len
        }
        flushCurrentFrame()

        val baseIhdr = ihdrData ?: return null
        if (!hasActl || rawFrames.size < 2) return null

        val effectiveMax = maxFrames.coerceAtLeast(2)
        val selectedIndices = selectFrameIndices(rawFrames.size, effectiveMax)
        val frameSpecs = ArrayList<FrameSpec>(selectedIndices.size)

        for (i in selectedIndices.indices) {
            val idx = selectedIndices[i]
            val (ctrl, dataChunks) = rawFrames[idx]
            // When frames are downsampled, accumulate skipped frame delays onto the kept frame
            // so animation speed stays faithful.
            val nextIdx = if (i + 1 < selectedIndices.size) selectedIndices[i + 1] else rawFrames.size
            var totalDelay = 0
            for (k in idx until nextIdx) {
                totalDelay += rawFrames[k].first.delayMs
            }
            val pngBytes = assembleStandalonePng(
                baseIhdr = baseIhdr,
                width = ctrl.width,
                height = ctrl.height,
                sourceBytes = bytes,
                ancillary = sharedAncillary,
                idatPayloads = dataChunks
            )
            frameSpecs.add(
                FrameSpec(
                    pngBytes = pngBytes,
                    width = ctrl.width,
                    height = ctrl.height,
                    xOffset = ctrl.xOffset,
                    yOffset = ctrl.yOffset,
                    delayMs = totalDelay.coerceIn(20, 2000),
                    disposeOp = ctrl.disposeOp,
                    blendOp = ctrl.blendOp
                )
            )
        }

        return ParsedApng(
            canvasWidth = canvasW,
            canvasHeight = canvasH,
            loopCount = loopCount,
            frames = frameSpecs
        )
    }

    private fun selectFrameIndices(total: Int, maxFrames: Int): IntArray {
        if (total <= maxFrames) {
            return IntArray(total) { it }
        }
        return IntArray(maxFrames) { i ->
            ((i.toLong() * total.toLong()) / maxFrames.toLong()).toInt().coerceIn(0, total - 1)
        }
    }

    private fun assembleStandalonePng(
        baseIhdr: ByteArray,
        width: Int,
        height: Int,
        sourceBytes: ByteArray,
        ancillary: List<RawChunk>,
        idatPayloads: List<ByteArray>
    ): ByteArray {
        val out = ByteArrayOutputStream(1024 + idatPayloads.sumOf { it.size + 12 })
        out.write(PNG_SIGNATURE)

        val frameIhdr = baseIhdr.copyOf()
        writeU32Be(frameIhdr, 0, width)
        writeU32Be(frameIhdr, 4, height)
        writeChunk(out, "IHDR", frameIhdr, 0, frameIhdr.size)

        for (chunk in ancillary) {
            writeChunk(out, chunk.type, sourceBytes, chunk.dataOffset, chunk.dataLength)
        }
        for (payload in idatPayloads) {
            writeChunk(out, "IDAT", payload, 0, payload.size)
        }
        out.write(IEND_CHUNK)
        return out.toByteArray()
    }

    internal fun writeChunk(
        out: ByteArrayOutputStream,
        type: String,
        data: ByteArray,
        offset: Int,
        length: Int
    ) {
        val header = ByteArray(8)
        writeU32Be(header, 0, length)
        header[4] = type[0].code.toByte()
        header[5] = type[1].code.toByte()
        header[6] = type[2].code.toByte()
        header[7] = type[3].code.toByte()
        out.write(header)
        if (length > 0) {
            out.write(data, offset, length)
        }
        val crc = CRC32()
        crc.update(header, 4, 4)
        if (length > 0) {
            crc.update(data, offset, length)
        }
        val crcBytes = ByteArray(4)
        writeU32Be(crcBytes, 0, crc.value.toInt())
        out.write(crcBytes)
    }

    private fun readU32Be(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 3].toLong() and 0xFFL)

    private fun readU16Be(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or
            (bytes[offset + 1].toInt() and 0xFF)

    private fun writeU32Be(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = ((value ushr 24) and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 3] = (value and 0xFF).toByte()
    }
}
