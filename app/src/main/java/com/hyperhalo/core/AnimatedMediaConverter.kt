package com.hyperhalo.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.hyperhalo.xposed.Gif89Encoder
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Prepares animated media for sharing into target apps (notably WeChat and QQ),
 * ensuring genuine `.gif` filenames/MIME types and transcoding animated WebP to GIF89a when needed.
 */
object AnimatedMediaConverter {

    private const val TAG = "AnimatedMediaConverter"
    private const val MAX_TRANSCODE_SIDE = 360
    private const val MAX_TRANSCODE_FRAMES = 36
    private const val DEFAULT_FRAME_DELAY_MS = 80
    private val GIF_STRICT_PACKAGES = setOf("com.tencent.mm", "com.tencent.mobileqq", "com.tencent.tim")
    private val fileSeq = AtomicLong(0L)
    private val transcodedGifCache = ConcurrentHashMap<String, File>()
    private val preparedMotionPhotoCache = ConcurrentHashMap<String, File>()
    private val preparedGifAliasCache = ConcurrentHashMap<String, File>()

    internal fun clearCachesForTest() {
        transcodedGifCache.clear()
        preparedMotionPhotoCache.clear()
        preparedGifAliasCache.clear()
    }

    data class PreparedMedia(
        val file: File,
        val mimeType: String
    )

    private fun cacheKeyFor(sourceFile: File): String =
        "${sourceFile.absolutePath}:${sourceFile.length()}:${sourceFile.lastModified()}"

    private fun isMainThread(): Boolean =
        runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)

    /**
     * Background pre-warmer: transcodes animated WebP to GIF89a off the main thread and caches the
     * result so drag/share paths consume it instantaneously without main-thread blocking.
     */
    fun prewarmForShare(
        context: Context,
        sourceFile: File,
        format: GallerySaver.ImageFormat,
        payloadType: PayloadType
    ): PreparedMedia {
        if (isMainThread()) {
            return prepareForShare(
                context = context,
                sourceFile = sourceFile,
                format = format,
                targetPkg = "",
                payloadType = payloadType,
                allowBlockingTranscode = false
            )
        }
        return prepareForShare(
            context = context,
            sourceFile = sourceFile,
            format = format,
            targetPkg = "com.tencent.mm",
            payloadType = payloadType,
            allowBlockingTranscode = true
        )
    }

    internal fun prepareMotionPhotoInDir(
        sourceFile: File,
        targetDir: File,
        format: GallerySaver.ImageFormat,
        payloadType: PayloadType,
        allowBlockingTranscode: Boolean,
        onMainThread: Boolean,
        isMotionPhotoProbe: (File) -> Boolean = MotionPhotoMuxer::isMotionPhotoFile,
        onPruneDir: (File) -> Unit = { PortalBridgeProvider.pruneOldCapturesAsync(it) }
    ): PreparedMedia? {
        val isKnownMotionPhoto = payloadType == PayloadType.LIVE_PHOTO ||
            format.isLivePhoto ||
            sourceFile.name.startsWith("MVIMG_", ignoreCase = true)
        val isMotionPhoto = isKnownMotionPhoto || (
            allowBlockingTranscode &&
                !onMainThread &&
                format.ext.equals("jpg", ignoreCase = true) &&
                isMotionPhotoProbe(sourceFile)
            )
        if (!isMotionPhoto) return null

        if (sourceFile.name.startsWith("MVIMG_", ignoreCase = true)) {
            return PreparedMedia(file = sourceFile, mimeType = "image/jpeg")
        }

        val key = cacheKeyFor(sourceFile)
        preparedMotionPhotoCache[key]?.takeIf { it.exists() && it.length() > 0L }?.let { cached ->
            return PreparedMedia(file = cached, mimeType = "image/jpeg")
        }

        val targetFile = if (allowBlockingTranscode && !onMainThread) {
            linkOrCopyAsMotionPhotoFile(sourceFile, targetDir, onPruneDir)?.also { created ->
                if (preparedMotionPhotoCache.size >= 32) preparedMotionPhotoCache.clear()
                // Re-read cacheKey after hardlink mtime refresh so the shared inode mtime matches subsequent lookups.
                val postKey = cacheKeyFor(sourceFile)
                preparedMotionPhotoCache[postKey] = created
                if (postKey != key) preparedMotionPhotoCache[key] = created
            } ?: sourceFile
        } else {
            sourceFile
        }
        return PreparedMedia(file = targetFile, mimeType = "image/jpeg")
    }

    fun prepareForShare(
        context: Context,
        sourceFile: File,
        format: GallerySaver.ImageFormat,
        targetPkg: String,
        payloadType: PayloadType,
        allowBlockingTranscode: Boolean = true
    ): PreparedMedia {
        val onMainThread = isMainThread()
        val motionPrepared = prepareMotionPhotoInDir(
            sourceFile = sourceFile,
            targetDir = PortalBridgeProvider.captureDir(context),
            format = format,
            payloadType = payloadType,
            allowBlockingTranscode = allowBlockingTranscode,
            onMainThread = onMainThread
        )
        if (motionPrepared != null) {
            return motionPrepared
        }

        if (format.ext == "gif") {
            if (sourceFile.name.endsWith(".gif", ignoreCase = true)) {
                return PreparedMedia(file = sourceFile, mimeType = "image/gif")
            }
            val key = cacheKeyFor(sourceFile)
            preparedGifAliasCache[key]?.takeIf { it.exists() && it.length() > 0L }?.let { cached ->
                return PreparedMedia(file = cached, mimeType = "image/gif")
            }
            val targetFile = if (allowBlockingTranscode && !onMainThread) {
                copyAsGifFile(context, sourceFile)?.also { created ->
                    if (preparedGifAliasCache.size >= 32) preparedGifAliasCache.clear()
                    val postKey = cacheKeyFor(sourceFile)
                    preparedGifAliasCache[postKey] = created
                    if (postKey != key) preparedGifAliasCache[key] = created
                } ?: sourceFile
            } else {
                sourceFile
            }
            return PreparedMedia(file = targetFile, mimeType = "image/gif")
        }

        val effectiveAnimated = format.isAnimated || (
            !onMainThread &&
                allowBlockingTranscode &&
                format.ext == "png" &&
                (payloadType == PayloadType.GIF || targetPkg in GIF_STRICT_PACKAGES) &&
                ApngFrameExtractor.isApngFile(sourceFile)
            )
        val needsGifTranscode = effectiveAnimated &&
            (format.ext == "webp" || format.ext == "apng" || format.ext == "png") &&
            (targetPkg in GIF_STRICT_PACKAGES || payloadType == PayloadType.GIF)

        if (needsGifTranscode) {
            val key = cacheKeyFor(sourceFile)
            transcodedGifCache[key]?.takeIf { it.exists() && it.length() >= 32L }?.let { cached ->
                return PreparedMedia(file = cached, mimeType = "image/gif")
            }
            if (!allowBlockingTranscode || onMainThread) {
                return PreparedMedia(file = sourceFile, mimeType = format.mimeType)
            }
            val transcoded = runCatching {
                val gifBytes = transcodeAnimatedWebpToGif(sourceFile)
                if (gifBytes != null && gifBytes.size >= 32) {
                    writeGifBytes(context, gifBytes)
                } else {
                    null
                }
            }.onFailure { err ->
                Log.w(TAG, "Animated media -> GIF transcode failed: ${err.message}")
            }.getOrNull()

            if (transcoded != null) {
                if (transcodedGifCache.size > 32) transcodedGifCache.clear()
                transcodedGifCache[key] = transcoded
                return PreparedMedia(file = transcoded, mimeType = "image/gif")
            }
            return PreparedMedia(file = sourceFile, mimeType = format.mimeType)
        }

        return PreparedMedia(file = sourceFile, mimeType = format.mimeType)
    }

    private fun linkOrCopyAsMotionPhotoFile(
        sourceFile: File,
        dir: File,
        onPruneDir: (File) -> Unit
    ): File? {
        return runCatching {
            dir.mkdirs()
            onPruneDir(dir)
            val dst = File(dir, "MVIMG_${System.currentTimeMillis()}_${fileSeq.incrementAndGet()}.jpg")
            if (!TransferStationStore.linkOrCopyFile(sourceFile, dst)) {
                runCatching { dst.delete() }
                return@runCatching null
            }
            dst.takeIf { it.exists() && it.length() > 0L }
        }.onFailure { err ->
            Log.w(TAG, "linkOrCopyAsMotionPhotoFile failed: ${err.message}")
        }.getOrNull()
    }

    private fun copyAsGifFile(context: Context, sourceFile: File): File? {
        return runCatching {
            val dir = PortalBridgeProvider.captureDir(context)
            PortalBridgeProvider.pruneOldCapturesAsync(dir)
            val dst = File(dir, "cap_${System.currentTimeMillis()}_${fileSeq.incrementAndGet()}.gif")
            if (!TransferStationStore.linkOrCopyFile(sourceFile, dst)) {
                runCatching { dst.delete() }
                return@runCatching null
            }
            dst.takeIf { it.exists() && it.length() > 0L }
        }.onFailure { err ->
            Log.w(TAG, "copyAsGifFile failed: ${err.message}")
        }.getOrNull()
    }

    private fun writeGifBytes(context: Context, gifBytes: ByteArray): File? {
        return runCatching {
            val dir = PortalBridgeProvider.captureDir(context)
            PortalBridgeProvider.pruneOldCapturesAsync(dir)
            val dst = File(dir, "cap_${System.currentTimeMillis()}_${fileSeq.incrementAndGet()}.gif")
            dst.writeBytes(gifBytes)
            dst.takeIf { it.exists() && it.length() >= 32L }
        }.onFailure { err ->
            Log.w(TAG, "writeGifBytes failed: ${err.message}")
        }.getOrNull()
    }

    private fun transcodeAnimatedWebpToGif(sourceFile: File): ByteArray? {
        if (!sourceFile.exists() || sourceFile.length() < 16L) return null
        // 0. Deterministic APNG chunk decoder (Android Movie & ImageDecoder do not animate APNG files)
        if (ApngFrameExtractor.isApngFile(sourceFile)) {
            decodeViaApng(sourceFile)?.let { return it }
        }
        // 1. Try Movie frame sampling first (deterministic timestamps, zero wall-clock wait)
        decodeViaMovie(sourceFile)?.let { return it }
        // 2. Fallback to API 28+ ImageDecoder AnimatedImageDrawable frame sampling
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            decodeViaAnimatedImageDrawable(sourceFile)?.let { return it }
        }
        return null
    }

    private fun decodeViaApng(sourceFile: File): ByteArray? {
        val rawBytes = runCatching { sourceFile.readBytes() }.getOrNull() ?: return null
        val parsed = ApngFrameExtractor.parseFrames(rawBytes, maxFrames = MAX_TRANSCODE_FRAMES) ?: return null
        val canvasW = parsed.canvasWidth
        val canvasH = parsed.canvasHeight
        val (outW, outH) = computeScaledDimensions(canvasW, canvasH, MAX_TRANSCODE_SIDE)
        val scaleNeeded = outW != canvasW || outH != canvasH
        val pixelCount = outW * outH

        val compositeBmp = Bitmap.createBitmap(canvasW, canvasH, Bitmap.Config.ARGB_8888)
        val compositeCanvas = Canvas(compositeBmp)
        val scaledBmp = if (scaleNeeded) Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888) else null
        val scaledCanvas = scaledBmp?.let { Canvas(it) }
        val scaledDstRect = Rect(0, 0, outW, outH)
        val srcPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
        val clearPaint = Paint().apply {
            color = Color.TRANSPARENT
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        val frames = ArrayList<Gif89Encoder.Frame>(parsed.frames.size)
        var prevSnapshot: IntArray? = null

        try {
            for (spec in parsed.frames) {
                val frameBmp = BitmapFactory.decodeByteArray(spec.pngBytes, 0, spec.pngBytes.size)
                    ?: continue
                val restoreRect = Rect(
                    spec.xOffset,
                    spec.yOffset,
                    spec.xOffset + spec.width,
                    spec.yOffset + spec.height
                )
                val savedBeforeDraw: IntArray? = if (spec.disposeOp == ApngFrameExtractor.DISPOSE_OP_PREVIOUS) {
                    val buf = prevSnapshot ?: IntArray(canvasW * canvasH).also { prevSnapshot = it }
                    compositeBmp.getPixels(buf, 0, canvasW, 0, 0, canvasW, canvasH)
                    buf.copyOf()
                } else {
                    null
                }
                try {
                    if (spec.blendOp == ApngFrameExtractor.BLEND_OP_SOURCE) {
                        compositeCanvas.drawBitmap(frameBmp, spec.xOffset.toFloat(), spec.yOffset.toFloat(), srcPaint)
                    } else {
                        compositeCanvas.drawBitmap(frameBmp, spec.xOffset.toFloat(), spec.yOffset.toFloat(), null)
                    }
                } finally {
                    if (!frameBmp.isRecycled) frameBmp.recycle()
                }

                val pixels = IntArray(pixelCount)
                if (scaledBmp != null && scaledCanvas != null) {
                    scaledBmp.eraseColor(Color.TRANSPARENT)
                    scaledCanvas.drawBitmap(compositeBmp, null, scaledDstRect, filterPaint)
                    scaledBmp.getPixels(pixels, 0, outW, 0, 0, outW, outH)
                } else {
                    compositeBmp.getPixels(pixels, 0, outW, 0, 0, outW, outH)
                }
                frames += Gif89Encoder.Frame(pixels, outW, outH, spec.delayMs)

                when (spec.disposeOp) {
                    ApngFrameExtractor.DISPOSE_OP_BACKGROUND -> {
                        compositeCanvas.drawRect(restoreRect, clearPaint)
                    }
                    ApngFrameExtractor.DISPOSE_OP_PREVIOUS -> {
                        if (savedBeforeDraw != null) {
                            compositeBmp.setPixels(savedBeforeDraw, 0, canvasW, 0, 0, canvasW, canvasH)
                        }
                    }
                }
            }
            if (frames.size < 2) return null
            val encoded = Gif89Encoder.encode(frames, loopCount = parsed.loopCount)
            return encoded.takeIf { it.size >= 32 }
        } finally {
            if (!compositeBmp.isRecycled) compositeBmp.recycle()
            if (scaledBmp != null && !scaledBmp.isRecycled) scaledBmp.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun decodeViaMovie(sourceFile: File): ByteArray? {
        val movie = runCatching { Movie.decodeFile(sourceFile.absolutePath) }.getOrNull() ?: return null
        val durationMs = movie.duration()
        val srcW = movie.width()
        val srcH = movie.height()
        if (durationMs <= 0 || srcW <= 0 || srcH <= 0) return null

        val (outW, outH) = computeScaledDimensions(srcW, srcH, MAX_TRANSCODE_SIDE)
        val sampleCount = min(MAX_TRANSCODE_FRAMES, max(2, (durationMs / DEFAULT_FRAME_DELAY_MS)))
        val stepMs = (durationMs.toFloat() / sampleCount.toFloat()).coerceAtLeast(20f)
        val scaleX = outW.toFloat() / srcW.toFloat()
        val scaleY = outH.toFloat() / srcH.toFloat()

        val frames = ArrayList<Gif89Encoder.Frame>(sampleCount)
        val scratch = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(scratch)
        val pixelCount = outW * outH
        val frameDelay = stepMs.roundToInt().coerceIn(20, 2000)
        try {
            for (i in 0 until sampleCount) {
                val timeMs = (i * stepMs).roundToInt().coerceIn(0, max(0, durationMs - 1))
                movie.setTime(timeMs)
                scratch.eraseColor(Color.TRANSPARENT)
                canvas.save()
                canvas.scale(scaleX, scaleY)
                movie.draw(canvas, 0f, 0f)
                canvas.restore()
                val pixels = IntArray(pixelCount)
                scratch.getPixels(pixels, 0, outW, 0, 0, outW, outH)
                frames += Gif89Encoder.Frame(pixels, outW, outH, frameDelay)
            }
            if (frames.size < 2) return null
            val encoded = Gif89Encoder.encode(frames, loopCount = 0)
            return encoded.takeIf { it.size >= 32 }
        } finally {
            if (!scratch.isRecycled) scratch.recycle()
        }
    }

    internal fun transcodeAnimatedSourceToGif(
        sourceFile: File? = null,
        sourceBytes: ByteArray? = null,
        maxSide: Int = MAX_TRANSCODE_SIDE,
        maxFrames: Int = MAX_TRANSCODE_FRAMES,
        isCancelled: () -> Boolean = { false }
    ): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        if (isMainThread() || isCancelled()) return null
        val source = when {
            sourceFile != null && sourceFile.isFile && sourceFile.length() >= 16L ->
                runCatching { ImageDecoder.createSource(sourceFile) }.getOrNull()
            sourceBytes != null && sourceBytes.size >= 16 ->
                runCatching { ImageDecoder.createSource(ByteBuffer.wrap(sourceBytes)) }.getOrNull()
            else -> null
        } ?: return null
        return decodeSourceViaAnimatedImageDrawable(source, maxSide, maxFrames, isCancelled)
    }

    private fun decodeViaAnimatedImageDrawable(sourceFile: File): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        if (isMainThread()) return null
        val source = runCatching { ImageDecoder.createSource(sourceFile) }.getOrNull() ?: return null
        return decodeSourceViaAnimatedImageDrawable(source, MAX_TRANSCODE_SIDE, MAX_TRANSCODE_FRAMES)
    }

    private fun decodeSourceViaAnimatedImageDrawable(
        source: ImageDecoder.Source,
        maxSide: Int,
        maxFrames: Int,
        isCancelled: () -> Boolean = { false }
    ): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        if (isMainThread() || isCancelled()) return null
        val drawable = runCatching {
            ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }.getOrNull() as? AnimatedImageDrawable ?: return null

        val srcW = drawable.intrinsicWidth
        val srcH = drawable.intrinsicHeight
        if (srcW <= 0 || srcH <= 0) return null

        val (outW, outH) = computeScaledDimensions(srcW, srcH, maxSide)
        drawable.setBounds(0, 0, outW, outH)
        drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE

        val maxSampleFrames = min(maxFrames, 20)
        val fallbackStepDelayMs = 45L
        val deadlineMs = SystemClock.uptimeMillis() + 1200L
        val frames = ArrayList<Gif89Encoder.Frame>(maxSampleFrames)
        val scratch = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(scratch)
        val pixelCount = outW * outH
        var firstHash = 0
        var lastHash = 0

        val waitLock = ReentrantLock()
        val frameReadyCond = waitLock.newCondition()
        var frameInvalidated = false
        var scheduledUptimeMs = 0L
        drawable.callback = object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) {
                waitLock.withLock {
                    frameInvalidated = true
                    frameReadyCond.signalAll()
                }
            }

            override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
                waitLock.withLock {
                    scheduledUptimeMs = `when`
                    frameReadyCond.signalAll()
                }
            }

            override fun unscheduleDrawable(who: Drawable, what: Runnable) = Unit
        }

        fun waitUntilNextFrame(prevDrawUptimeMs: Long): Int {
            waitLock.withLock {
                val fallbackTarget = min(SystemClock.uptimeMillis() + fallbackStepDelayMs, deadlineMs)
                while (!isCancelled() && !frameInvalidated) {
                    val now = SystemClock.uptimeMillis()
                    val sched = scheduledUptimeMs
                    val targetUptime = if (sched > 0L) {
                        min(min(sched, prevDrawUptimeMs + 120L), deadlineMs)
                    } else {
                        fallbackTarget
                    }
                    val rem = targetUptime - now
                    if (rem <= 0L) break
                    val slice = min(rem, 20L)
                    runCatching { frameReadyCond.await(slice, TimeUnit.MILLISECONDS) }
                }
                frameInvalidated = false
                scheduledUptimeMs = 0L
            }
            return (SystemClock.uptimeMillis() - prevDrawUptimeMs).toInt().coerceIn(20, 2000)
        }

        try {
            drawable.start()
            var lastDrawUptimeMs = SystemClock.uptimeMillis()
            for (i in 0 until maxSampleFrames) {
                if (isCancelled()) return null
                val elapsedStepMs = if (i > 0) {
                    if (SystemClock.uptimeMillis() >= deadlineMs) break
                    waitUntilNextFrame(lastDrawUptimeMs)
                } else {
                    fallbackStepDelayMs.toInt()
                }
                if (isCancelled()) return null
                waitLock.withLock {
                    frameInvalidated = false
                    scheduledUptimeMs = 0L
                }
                lastDrawUptimeMs = SystemClock.uptimeMillis()
                scratch.eraseColor(Color.TRANSPARENT)
                drawable.draw(canvas)

                val hash = quickSampleHash(scratch)
                if (i == 0) {
                    firstHash = hash
                    lastHash = hash
                    val pixels = IntArray(pixelCount)
                    scratch.getPixels(pixels, 0, outW, 0, 0, outW, outH)
                    frames += Gif89Encoder.Frame(pixels, outW, outH, elapsedStepMs)
                } else if (hash == lastHash) {
                    val prev = frames.last()
                    frames[frames.lastIndex] = prev.copy(
                        delayMs = (prev.delayMs + elapsedStepMs).coerceAtMost(2000)
                    )
                } else if (frames.size >= 3 && hash == firstHash) {
                    break
                } else {
                    lastHash = hash
                    val pixels = IntArray(pixelCount)
                    scratch.getPixels(pixels, 0, outW, 0, 0, outW, outH)
                    frames += Gif89Encoder.Frame(pixels, outW, outH, elapsedStepMs)
                }
            }
            if (frames.size < 2 || isCancelled()) return null
            val encoded = Gif89Encoder.encode(frames, loopCount = 0)
            return encoded.takeIf { it.size >= 32 }
        } finally {
            runCatching { drawable.callback = null }
            runCatching { drawable.stop() }
            if (!scratch.isRecycled) scratch.recycle()
        }
    }

    private fun computeScaledDimensions(srcW: Int, srcH: Int, maxSide: Int): Pair<Int, Int> {
        val longest = max(srcW, srcH)
        if (longest <= maxSide) return srcW.coerceAtLeast(1) to srcH.coerceAtLeast(1)
        val scale = maxSide.toFloat() / longest.toFloat()
        val w = (srcW * scale).roundToInt().coerceIn(1, maxSide)
        val h = (srcH * scale).roundToInt().coerceIn(1, maxSide)
        return w to h
    }

    private fun quickSampleHash(bitmap: Bitmap): Int {
        val w = bitmap.width
        val h = bitmap.height
        val stepX = max(1, w / 8)
        val stepY = max(1, h / 8)
        var hash = 17
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                hash = 31 * hash + bitmap.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return hash
    }
}
