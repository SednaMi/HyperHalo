package com.hyperhalo.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Root-backed universal screen capture helper using `su -c screencap -p`.
 * Reads PNG bytes directly from stdout so no root-owned files are left in app cache.
 */
object RootScreenCapture {

    private const val MAX_DIMENSION = 1280

    suspend fun checkRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val process = ProcessBuilder("su", "-c", "id")
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@runCatching false
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.exitValue() == 0 && output.contains("uid=0")
        }.getOrDefault(false)
    }

    suspend fun ensureMiuiAutoStartAllowed(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext false
        runCatching {
            val process = ProcessBuilder("su", "-c", "appops set $packageName 10008 allow")
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@withContext false
            }
            process.exitValue() == 0
        }.getOrDefault(false)
    }

    suspend fun ensureUsageStatsAllowed(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext false
        runCatching {
            val process = ProcessBuilder("su", "-c", "appops set $packageName GET_USAGE_STATS allow")
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@withContext false
            }
            process.exitValue() == 0
        }.getOrDefault(false)
    }

    suspend fun captureScreenToCache(context: Context): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val process = ProcessBuilder("su", "-c", "screencap -p")
                .redirectErrorStream(false)
                .start()

            val pngBytes = process.inputStream.use { it.readBytes() }
            val finished = process.waitFor(6, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                error("截屏命令超时，请检查 Root 授权弹窗")
            }
            if (process.exitValue() != 0 || pngBytes.isEmpty()) {
                val errMsg = process.errorStream.bufferedReader().use { it.readText() }.trim()
                error(errMsg.ifBlank { "未获取到 Root 截屏数据（exit=${process.exitValue()}）" })
            }

            val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
                ?: error("截屏图像解码失败")

            val scaled = scaleDownIfNeeded(decoded)
            if (scaled !== decoded) {
                decoded.recycle()
            }

            val dir = PortalBridgeProvider.captureDir(context)
            PortalBridgeProvider.pruneOldCaptures(dir)
            val outFile = File(dir, "scr_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, fos)
            }
            scaled.recycle()
            outFile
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
