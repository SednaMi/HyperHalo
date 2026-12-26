package com.hyperhalo.core

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Detects true image/animation formats from magic bytes and saves directly to MediaStore Gallery.
 */
object GallerySaver {

    data class ImageFormat(
        val ext: String,
        val mimeType: String,
        val isAnimated: Boolean,
        val isLivePhoto: Boolean = false
    )

    private val PNG_SIG = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val saveSeq = AtomicInteger(0)
    private val saveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperHalo-GallerySave").apply { isDaemon = true }
    }

    fun detectImageFormat(header: ByteArray, fallbackExt: String = "jpg"): ImageFormat {
        if (header.size >= 6) {
            val isGif87a = header[0] == 'G'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == '8'.code.toByte() &&
                header[4] == '7'.code.toByte() &&
                header[5] == 'a'.code.toByte()
            val isGif89a = header[0] == 'G'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == '8'.code.toByte() &&
                header[4] == '9'.code.toByte() &&
                header[5] == 'a'.code.toByte()
            if (isGif87a || isGif89a) {
                return ImageFormat(ext = "gif", mimeType = "image/gif", isAnimated = true)
            }
        }

        if (header.size >= PNG_SIG.size && PNG_SIG.indices.all { header[it] == PNG_SIG[it] }) {
            return ImageFormat(ext = "png", mimeType = "image/png", isAnimated = false)
        }

        if (header.size >= 12 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() &&
            header[11] == 'P'.code.toByte()
        ) {
            val isVp8xAnimated = header.size >= 21 &&
                header[12] == 'V'.code.toByte() &&
                header[13] == 'P'.code.toByte() &&
                header[14] == '8'.code.toByte() &&
                header[15] == 'X'.code.toByte() &&
                (header[20].toInt() and 0x02) != 0
            val hasAnim = isVp8xAnimated || containsAscii(header, "ANIM")
            return ImageFormat(ext = "webp", mimeType = "image/webp", isAnimated = hasAnim)
        }

        if (header.size >= 3 &&
            header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()
        ) {
            return ImageFormat(ext = "jpg", mimeType = "image/jpeg", isAnimated = false)
        }

        return when (fallbackExt.lowercase(Locale.ROOT)) {
            "gif" -> ImageFormat(ext = "gif", mimeType = "image/gif", isAnimated = true)
            "png" -> ImageFormat(ext = "png", mimeType = "image/png", isAnimated = false)
            "webp" -> ImageFormat(ext = "webp", mimeType = "image/webp", isAnimated = false)
            else -> ImageFormat(ext = "jpg", mimeType = "image/jpeg", isAnimated = false)
        }
    }

    fun readFileHeader(file: File, maxBytes: Int = 128): ByteArray {
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(maxBytes)
                val read = input.read(buf)
                if (read <= 0) ByteArray(0) else buf.copyOf(read)
            }
        }.getOrDefault(ByteArray(0))
    }

    fun detectFileFormat(file: File, fallbackExt: String = file.extension): ImageFormat {
        val base = detectImageFormat(readFileHeader(file), fallbackExt)
        return if (base.ext == "jpg" && MotionPhotoMuxer.isMotionPhotoFile(file)) {
            base.copy(isLivePhoto = true)
        } else {
            base
        }
    }

    fun saveToGallery(
        context: Context,
        imagePath: String?,
        onComplete: ((Boolean) -> Unit)? = null
    ): Boolean {
        val appCtx = context.applicationContext ?: context
        if (imagePath.isNullOrBlank()) {
            showToast(appCtx, "未找到可保存的图片")
            onComplete?.let { cb -> mainHandler.post { cb(false) } }
            return false
        }
        if (!PortalBridgeProvider.isAllowedImagePath(appCtx, imagePath)) {
            showToast(appCtx, "图片路径受限，无法保存")
            onComplete?.let { cb -> mainHandler.post { cb(false) } }
            return false
        }
        val originalFile = File(imagePath)
        if (!originalFile.exists() || originalFile.length() <= 0L) {
            showToast(appCtx, "图片文件已失效，请重新抓取")
            onComplete?.let { cb -> mainHandler.post { cb(false) } }
            return false
        }
        // Snapshot cache files (transfer_stash and portal_images) via an instant hardlink so
        // concurrent removeByIds or pruneOldCaptures cannot unlink the file before async MediaStore copy.
        val isManagedCache = originalFile.absolutePath.contains(TransferStationStore.STASH_DIR_NAME) ||
            originalFile.absolutePath.contains("portal_images")
        val stagedSnapshot: File? = if (isManagedCache) {
            runCatching {
                val stageDir = File(appCtx.cacheDir, "gallery_stage").apply { mkdirs() }
                val ext = originalFile.extension.ifBlank { "bin" }
                val linkFile = File(stageDir, "save_${System.currentTimeMillis()}_${saveSeq.incrementAndGet()}.$ext")
                java.nio.file.Files.createLink(linkFile.toPath(), originalFile.toPath())
                linkFile
            }.getOrNull()
        } else {
            null
        }
        val sourceFile = stagedSnapshot ?: originalFile
        saveExecutor.execute {
            var succeeded = false
            try {
                if (!sourceFile.exists() || sourceFile.length() <= 0L) {
                    showToast(appCtx, "图片文件已失效，请重新抓取")
                    return@execute
                }
                val format = detectFileFormat(sourceFile, originalFile.extension)
                runCatching {
                    val resolver = appCtx.contentResolver
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
                    val displayName = if (format.isLivePhoto) {
                        "MVIMG_${stamp}_${saveSeq.incrementAndGet()}.jpg"
                    } else {
                        "HyperHalo_${stamp}_${saveSeq.incrementAndGet()}.${format.ext}"
                    }
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                        put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/HyperHalo")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }

                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: error("无法创建相册媒体记录")

                    try {
                        resolver.openOutputStream(uri)?.use { out ->
                            sourceFile.inputStream().use { input ->
                                input.copyTo(out)
                            }
                        } ?: error("无法写入相册输出流")

                        val doneValues = ContentValues().apply {
                            put(MediaStore.Images.Media.IS_PENDING, 0)
                        }
                        resolver.update(uri, doneValues, null, null)
                    } catch (t: Throwable) {
                        runCatching { resolver.delete(uri, null, null) }
                        throw t
                    }
                }.onSuccess {
                    succeeded = true
                    val toastMsg = when {
                        format.isLivePhoto -> "实况图已保存到相册"
                        format.isAnimated -> "动图已保存到相册"
                        else -> "图片已保存到相册"
                    }
                    showToast(appCtx, toastMsg)
                }.onFailure { err ->
                    showToast(appCtx, "保存相册失败：${err.message ?: "未知错误"}")
                }
            } finally {
                if (stagedSnapshot != null) {
                    runCatching { stagedSnapshot.delete() }
                }
                onComplete?.let { cb -> mainHandler.post { cb(succeeded) } }
            }
        }

        return true
    }

    private fun containsAscii(bytes: ByteArray, needle: String): Boolean {
        val target = needle.toByteArray(Charsets.US_ASCII)
        if (bytes.size < target.size) return false
        val limit = bytes.size - target.size
        for (i in 0..limit) {
            var matched = true
            for (j in target.indices) {
                if (bytes[i + j] != target[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return true
        }
        return false
    }

    private fun showToast(context: Context, message: String) {
        SystemToastHelper.show(context, message)
    }
}
