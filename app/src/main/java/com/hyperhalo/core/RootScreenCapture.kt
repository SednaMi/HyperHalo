package com.hyperhalo.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Root-backed universal screen capture helper using `su -c screencap -p`.
 * Reads PNG bytes directly from stdout so no root-owned files are left in app cache.
 */
object RootScreenCapture {

    private const val MAX_DIMENSION = 1280
    private const val MAX_CAPTURE_BYTES = 32 * 1024 * 1024
    private const val MAX_STDERR_BYTES = 4 * 1024
    private val SAFE_PKG_REGEX = Regex("""^[A-Za-z0-9._]+$""")

    private val drainExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "HyperHalo-RootDrain").apply { isDaemon = true }
    }
    private val watchdogExecutor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "HyperHalo-RootWatchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            val remaining = maxBytes - total
            if (remaining <= 0) break
            val toWrite = minOf(n, remaining)
            out.write(buf, 0, toWrite)
            total += toWrite
        }
        return out.toByteArray()
    }

    private fun drainDiscard(input: InputStream) {
        val buf = ByteArray(1024)
        while (input.read(buf) > 0) {
            // discard
        }
    }

    suspend fun checkRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        var process: Process? = null
        try {
            val proc = ProcessBuilder("su", "-c", "id")
                .redirectErrorStream(true)
                .start()
            process = proc
            val timedOut = AtomicBoolean(false)
            val killTask = watchdogExecutor.schedule({
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }, 3, TimeUnit.SECONDS)
            try {
                val outBytes = proc.inputStream.use { readBoundedBytes(it, MAX_STDERR_BYTES) }
                val finished = proc.waitFor(500, TimeUnit.MILLISECONDS)
                if (timedOut.get() || !finished) return@withContext false
                proc.exitValue() == 0 && String(outBytes, Charsets.UTF_8).contains("uid=0")
            } finally {
                killTask.cancel(false)
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { process?.destroyForcibly() }
        }
    }

    suspend fun ensureMiuiAutoStartAllowed(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext false
        runSuAppOps("appops set $packageName 10008 allow")
    }

    suspend fun ensureUsageStatsAllowed(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext false
        runSuAppOps("appops set $packageName GET_USAGE_STATS allow")
    }

    fun ensureMiuiBackgroundPopupAllowedSync(packageName: String): Boolean {
        if (!SAFE_PKG_REGEX.matches(packageName)) return false
        return runSuAppOps("appops set $packageName 10021 allow")
    }

    suspend fun ensureMiuiBackgroundPopupAllowed(packageName: String): Boolean = withContext(Dispatchers.IO) {
        ensureMiuiBackgroundPopupAllowedSync(packageName)
    }

    private fun runSuAppOps(cmd: String): Boolean {
        var process: Process? = null
        return try {
            val proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            process = proc
            val timedOut = AtomicBoolean(false)
            val killTask = watchdogExecutor.schedule({
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }, 3, TimeUnit.SECONDS)
            try {
                proc.inputStream.use { drainDiscard(it) }
                val finished = proc.waitFor(500, TimeUnit.MILLISECONDS)
                if (timedOut.get() || !finished) return false
                proc.exitValue() == 0
            } finally {
                killTask.cancel(false)
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { process?.destroyForcibly() }
        }
    }

    suspend fun captureScreenToCache(context: Context): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            var process: Process? = null
            val pngBytes: ByteArray
            val errFuture = CompletableFuture<String>()
            try {
                val proc = ProcessBuilder("su", "-c", "screencap -p")
                    .redirectErrorStream(false)
                    .start()
                process = proc
                val timedOut = AtomicBoolean(false)
                val killTask = watchdogExecutor.schedule({
                    timedOut.set(true)
                    runCatching { proc.destroyForcibly() }
                }, 6, TimeUnit.SECONDS)
                drainExecutor.execute {
                    val errText = runCatching {
                        proc.errorStream.use { String(readBoundedBytes(it, MAX_STDERR_BYTES), Charsets.UTF_8).trim() }
                    }.getOrDefault("")
                    errFuture.complete(errText)
                }
                try {
                    pngBytes = proc.inputStream.use { readBoundedBytes(it, MAX_CAPTURE_BYTES) }
                    val finished = proc.waitFor(1000, TimeUnit.MILLISECONDS)
                    if (timedOut.get() || !finished) {
                        error("截屏命令超时，请检查 Root 授权弹窗")
                    }
                    if (proc.exitValue() != 0 || pngBytes.isEmpty()) {
                        val errMsg = runCatching { errFuture.get(500, TimeUnit.MILLISECONDS) }.getOrDefault("")
                        error(errMsg.ifBlank { "未获取到 Root 截屏数据（exit=${proc.exitValue()}）" })
                    }
                } finally {
                    killTask.cancel(false)
                }
            } finally {
                runCatching { process?.destroyForcibly() }
            }

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, bounds)
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (maxDim > 0 && maxDim / (sample * 2) >= MAX_DIMENSION) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, decodeOpts)
                ?: error("截屏图像解码失败")

            var scaled: Bitmap? = null
            try {
                scaled = scaleDownIfNeeded(decoded)
                val dir = PortalBridgeProvider.captureDir(context)
                PortalBridgeProvider.pruneOldCaptures(dir)
                val outFile = File(dir, "scr_${System.currentTimeMillis()}.jpg")
                FileOutputStream(outFile).use { fos ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 85, fos)
                }
                outFile
            } finally {
                if (scaled != null && scaled !== decoded && !scaled.isRecycled) {
                    scaled.recycle()
                }
                if (!decoded.isRecycled) {
                    decoded.recycle()
                }
            }
        }
    }

    private fun scaleDownIfNeeded(src: Bitmap): Bitmap {
        val maxSide = max(src.width, src.height)
        if (maxSide <= MAX_DIMENSION) return src
        val ratio = MAX_DIMENSION.toFloat() / maxSide.toFloat()
        val targetW = (src.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (src.height * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, targetW, targetH, true)
    }
}
