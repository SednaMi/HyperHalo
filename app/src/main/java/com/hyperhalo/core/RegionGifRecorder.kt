package com.hyperhalo.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * System-level, zero-App-hook region burst frame recorder that produces a looping GIF89a.
 * Streams raw `su -c screencap` rows directly for the selected crop rectangle to avoid
 * allocating full-screen bitmaps on every frame.
 */
object RegionGifRecorder {

    internal data class RawFrameHeader(
        val width: Int,
        val height: Int,
        val format: Int,
        val headerBytes: Int
    )

    internal data class CapturedFrame(
        val width: Int,
        val height: Int,
        val argbPixels: IntArray,
        val delayMs: Int
    )

    const val MAX_GIF_EDGE = 420
    private const val MAX_FRAMES = 20
    private const val MIN_FRAMES = 2
    private const val PIXEL_FORMAT_RGBA_8888 = 1
    private const val PIXEL_FORMAT_RGBX_8888 = 2
    private const val FRAME_TIMEOUT_SEC = 4L

    private val watchdogExecutor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "HyperHalo-GifRecWatchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    internal fun parseScreencapHeader(prefix16: ByteArray, totalBytes: Long = -1L): RawFrameHeader? {
        if (prefix16.size < 12) return null
        val w = readIntLE(prefix16, 0)
        val h = readIntLE(prefix16, 4)
        val fmt = readIntLE(prefix16, 8)
        if (w <= 0 || h <= 0 || w > 8192 || h > 8192) return null
        if (fmt !in 1..5) return null
        val pixelBytes = w.toLong() * h.toLong() * 4L
        val headerBytes = if (totalBytes > 0L && totalBytes == pixelBytes + 12L) 12 else 16
        return RawFrameHeader(width = w, height = h, format = fmt, headerBytes = headerBytes)
    }

    internal fun computeScaledDimensions(
        cropW: Int,
        cropH: Int,
        maxEdge: Int = MAX_GIF_EDGE
    ): Pair<Int, Int> {
        if (cropW <= 0 || cropH <= 0) return 1 to 1
        val maxSide = max(cropW, cropH)
        if (maxSide <= maxEdge) return cropW to cropH
        val scale = maxEdge.toFloat() / maxSide.toFloat()
        val outW = (cropW * scale).roundToInt().coerceIn(1, maxEdge)
        val outH = (cropH * scale).roundToInt().coerceIn(1, maxEdge)
        return outW to outH
    }

    /**
     * Merges near-identical consecutive frames (accumulating delay) and rejects completely static
     * recordings (< 2 visually distinct frames).
     */
    internal fun deduplicateAndCheckMotion(frames: List<CapturedFrame>): List<SimpleGifEncoder.GifFrame>? {
        if (frames.size < MIN_FRAMES) return null
        val merged = ArrayList<SimpleGifEncoder.GifFrame>(frames.size)
        var prevDHash = 0L
        for (frame in frames) {
            if (frame.width <= 0 || frame.height <= 0 || frame.argbPixels.size < frame.width * frame.height) {
                continue
            }
            val dHash = computeFrameDHash(frame)
            if (merged.isEmpty()) {
                merged += SimpleGifEncoder.GifFrame(
                    width = frame.width,
                    height = frame.height,
                    argbPixels = frame.argbPixels,
                    delayMs = frame.delayMs.coerceAtLeast(40)
                )
                prevDHash = dHash
            } else {
                val last = merged.last()
                val sameHash = ImageDeduplicator.hammingDistance(prevDHash, dHash) <= 1
                val samePixels = sameHash && computeMeanAbsChannelDiff(last.argbPixels, frame.argbPixels) < 2.2f
                if (samePixels) {
                    merged[merged.lastIndex] = last.copy(delayMs = (last.delayMs + frame.delayMs).coerceAtMost(2000))
                } else {
                    merged += SimpleGifEncoder.GifFrame(
                        width = frame.width,
                        height = frame.height,
                        argbPixels = frame.argbPixels,
                        delayMs = frame.delayMs.coerceAtLeast(40)
                    )
                    prevDHash = dHash
                }
            }
        }
        return if (merged.size >= MIN_FRAMES) merged else null
    }

    private fun computeFrameDHash(frame: CapturedFrame): Long {
        val luma = IntArray(72)
        val w = frame.width
        val h = frame.height
        val px = frame.argbPixels
        var idx = 0
        for (y in 0 until 8) {
            val sy = ((y + 0.5f) * h / 8f).toInt().coerceIn(0, h - 1)
            val rowOff = sy * w
            for (x in 0 until 9) {
                val sx = ((x + 0.5f) * w / 9f).toInt().coerceIn(0, w - 1)
                val c = px[rowOff + sx]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                luma[idx++] = (0.299f * r + 0.587f * g + 0.114f * b).roundToInt()
            }
        }
        return ImageDeduplicator.computeDHashFromLuma(luma)
    }

    private fun computeMeanAbsChannelDiff(a: IntArray, b: IntArray): Float {
        val len = minOf(a.size, b.size)
        if (len <= 0) return 255f
        val step = max(1, len / 256)
        var sum = 0L
        var count = 0
        var i = 0
        while (i < len) {
            val ca = a[i]
            val cb = b[i]
            sum += abs(((ca ushr 16) and 0xFF) - ((cb ushr 16) and 0xFF))
            sum += abs(((ca ushr 8) and 0xFF) - ((cb ushr 8) and 0xFF))
            sum += abs((ca and 0xFF) - (cb and 0xFF))
            count += 3
            i += step
        }
        return if (count == 0) 255f else sum.toFloat() / count.toFloat()
    }

    suspend fun recordRegionToGif(
        context: Context,
        screenRect: Rect,
        durationMs: Long = 1800L,
        targetFps: Int = 10,
        onProgress: (Float) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val safeDuration = durationMs.coerceIn(800L, 4000L)
            val intervalMs = (1000L / targetFps.coerceIn(4, 15)).coerceAtLeast(65L)
            val startAt = SystemClock.uptimeMillis()
            val endAt = startAt + safeDuration

            val rawTimestamps = ArrayList<Long>(MAX_FRAMES)
            val rawFrames = ArrayList<Pair<Pair<Int, Int>, IntArray>>(MAX_FRAMES)
            var usePngFallback = false

            while (rawFrames.size < MAX_FRAMES) {
                val frameStart = SystemClock.uptimeMillis()
                if (rawFrames.isNotEmpty() && frameStart >= endAt) break

                val captured = if (!usePngFallback) {
                    val raw = captureRawCroppedFrame(screenRect)
                    if (raw == RawCaptureResult.UnsupportedFormat) {
                        usePngFallback = true
                        capturePngCroppedFrame(screenRect)
                    } else if (raw is RawCaptureResult.Frame) {
                        raw.outW to raw.outH to raw.argbPixels
                    } else {
                        null
                    }
                } else {
                    capturePngCroppedFrame(screenRect)
                }

                if (captured != null) {
                    rawFrames += captured
                    rawTimestamps += frameStart
                }

                val elapsed = SystemClock.uptimeMillis() - startAt
                val progress = (elapsed.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
                onProgress(progress)

                val spent = SystemClock.uptimeMillis() - frameStart
                val remaining = intervalMs - spent
                if (remaining > 8L && SystemClock.uptimeMillis() + remaining < endAt + intervalMs / 2) {
                    delay(remaining)
                }
            }

            if (rawFrames.size < MIN_FRAMES) {
                error("捕获帧数不足（请确认 Root 权限正常）")
            }

            val frames = ArrayList<CapturedFrame>(rawFrames.size)
            for (i in rawFrames.indices) {
                val (dims, pixels) = rawFrames[i]
                val delayMs = if (i + 1 < rawTimestamps.size) {
                    (rawTimestamps[i + 1] - rawTimestamps[i]).toInt().coerceIn(50, 600)
                } else if (rawTimestamps.size >= 2) {
                    (rawTimestamps.last() - rawTimestamps[rawTimestamps.lastIndex - 1]).toInt().coerceIn(60, 400)
                } else {
                    intervalMs.toInt()
                }
                frames += CapturedFrame(
                    width = dims.first,
                    height = dims.second,
                    argbPixels = pixels,
                    delayMs = delayMs
                )
            }

            val gifFrames = deduplicateAndCheckMotion(frames)
                ?: error("选中区域未检测到动态画面")

            val outDir = PortalBridgeProvider.captureDir(context)
            PortalBridgeProvider.pruneOldCaptures(outDir)
            val outFile = File(outDir, "rec_gif_${System.currentTimeMillis()}.gif")
            val encoded = FileOutputStream(outFile).use { fos ->
                SimpleGifEncoder.encode(gifFrames, fos, loopCount = 0)
            }
            if (!encoded || !outFile.isFile || outFile.length() <= 0L) {
                runCatching { outFile.delete() }
                error("GIF 编码失败")
            }
            onProgress(1f)
            outFile
        }
    }

    private sealed interface RawCaptureResult {
        data class Frame(val outW: Int, val outH: Int, val argbPixels: IntArray) : RawCaptureResult
        data object UnsupportedFormat : RawCaptureResult
        data object Failed : RawCaptureResult
    }

    private fun captureRawCroppedFrame(screenRect: Rect): RawCaptureResult {
        var process: Process? = null
        return try {
            val proc = ProcessBuilder("su", "-c", "screencap")
                .redirectErrorStream(false)
                .start()
            process = proc
            val timedOut = AtomicBoolean(false)
            val killTask = watchdogExecutor.schedule({
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }, FRAME_TIMEOUT_SEC, TimeUnit.SECONDS)
            try {
                BufferedInputStream(proc.inputStream, 64 * 1024).use { input ->
                    val prefix = ByteArray(16)
                    if (!readFully(input, prefix, 0, 16)) return RawCaptureResult.Failed
                    val header = parseScreencapHeader(prefix) ?: return RawCaptureResult.UnsupportedFormat
                    if (header.format != PIXEL_FORMAT_RGBA_8888 && header.format != PIXEL_FORMAT_RGBX_8888) {
                        return RawCaptureResult.UnsupportedFormat
                    }
                    // Header is 16 bytes on Android 12-17; if 12-byte legacy format, first 4 bytes are row 0 pixel 0.
                    val stride = header.width * 4
                    val cropLeft = screenRect.left.coerceIn(0, header.width - 1)
                    val cropTop = screenRect.top.coerceIn(0, header.height - 1)
                    val cropRight = screenRect.right.coerceIn(cropLeft + 1, header.width)
                    val cropBottom = screenRect.bottom.coerceIn(cropTop + 1, header.height)
                    val cropW = cropRight - cropLeft
                    val cropH = cropBottom - cropTop
                    val (outW, outH) = computeScaledDimensions(cropW, cropH, MAX_GIF_EDGE)

                    val skipStart = cropTop.toLong() * stride.toLong()
                    if (!skipFully(input, skipStart)) return RawCaptureResult.Failed

                    val rowBuf = ByteArray(stride)
                    val outPixels = IntArray(outW * outH)
                    var currentSrcRow = 0
                    val sampleX = IntArray(outW) { ox ->
                        (cropLeft + ((ox + 0.5f) * cropW / outW).toInt().coerceIn(0, cropW - 1)) * 4
                    }

                    for (oy in 0 until outH) {
                        val targetSrcRow = ((oy + 0.5f) * cropH / outH).toInt().coerceIn(0, cropH - 1)
                        val rowsToSkip = targetSrcRow - currentSrcRow
                        if (rowsToSkip > 0) {
                            if (!skipFully(input, rowsToSkip.toLong() * stride.toLong())) {
                                return RawCaptureResult.Failed
                            }
                            currentSrcRow = targetSrcRow
                        }
                        if (!readFully(input, rowBuf, 0, stride)) return RawCaptureResult.Failed
                        currentSrcRow++

                        val dstOff = oy * outW
                        for (ox in 0 until outW) {
                            val srcOff = sampleX[ox]
                            val r = rowBuf[srcOff].toInt() and 0xFF
                            val g = rowBuf[srcOff + 1].toInt() and 0xFF
                            val b = rowBuf[srcOff + 2].toInt() and 0xFF
                            outPixels[dstOff + ox] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }

                    // Close stdout early and terminate screencap once our crop rows are read.
                    runCatching { proc.destroyForcibly() }
                    if (timedOut.get()) return RawCaptureResult.Failed
                    RawCaptureResult.Frame(outW, outH, outPixels)
                }
            } finally {
                killTask.cancel(false)
            }
        } catch (_: Throwable) {
            RawCaptureResult.Failed
        } finally {
            runCatching { process?.destroyForcibly() }
        }
    }

    @Suppress("DEPRECATION")
    private fun capturePngCroppedFrame(screenRect: Rect): Pair<Pair<Int, Int>, IntArray>? {
        var process: Process? = null
        return try {
            val proc = ProcessBuilder("su", "-c", "screencap -p")
                .redirectErrorStream(false)
                .start()
            process = proc
            val timedOut = AtomicBoolean(false)
            val killTask = watchdogExecutor.schedule({
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }, FRAME_TIMEOUT_SEC, TimeUnit.SECONDS)
            try {
                val pngBytes = proc.inputStream.use { readBoundedBytes(it, 24 * 1024 * 1024) }
                val finished = proc.waitFor(500, TimeUnit.MILLISECONDS)
                if (timedOut.get() || !finished || proc.exitValue() != 0 || pngBytes.isEmpty()) return null
                val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(pngBytes, 0, pngBytes.size)
                } else {
                    BitmapRegionDecoder.newInstance(pngBytes, 0, pngBytes.size, false)
                } ?: return null
                try {
                    val safeRect = Rect(
                        screenRect.left.coerceIn(0, decoder.width - 1),
                        screenRect.top.coerceIn(0, decoder.height - 1),
                        screenRect.right.coerceIn(1, decoder.width),
                        screenRect.bottom.coerceIn(1, decoder.height)
                    )
                    if (safeRect.isEmpty) return null
                    val cropped = decoder.decodeRegion(safeRect, null) ?: return null
                    val (outW, outH) = computeScaledDimensions(cropped.width, cropped.height, MAX_GIF_EDGE)
                    val scaled = if (outW != cropped.width || outH != cropped.height) {
                        Bitmap.createScaledBitmap(cropped, outW, outH, true)
                    } else {
                        cropped
                    }
                    try {
                        val pixels = IntArray(outW * outH)
                        scaled.getPixels(pixels, 0, outW, 0, 0, outW, outH)
                        (outW to outH) to pixels
                    } finally {
                        if (scaled !== cropped && !scaled.isRecycled) scaled.recycle()
                        if (!cropped.isRecycled) cropped.recycle()
                    }
                } finally {
                    decoder.recycle()
                }
            } finally {
                killTask.cancel(false)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { process?.destroyForcibly() }
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int): Boolean {
        var readTotal = 0
        while (readTotal < len) {
            val n = input.read(buf, off + readTotal, len - readTotal)
            if (n <= 0) return false
            readTotal += n
        }
        return true
    }

    private fun skipFully(input: InputStream, count: Long): Boolean {
        var remaining = count
        val scratch = ByteArray(16 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val n = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (n <= 0) return false
                remaining -= n
            }
        }
        return true
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            val rem = maxBytes - total
            if (rem <= 0) break
            val toWrite = minOf(n, rem)
            out.write(buf, 0, toWrite)
            total += toWrite
        }
        return out.toByteArray()
    }

    private fun readIntLE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
