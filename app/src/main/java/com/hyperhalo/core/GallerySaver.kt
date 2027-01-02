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
            val isApng = ApngFrameExtractor.isApngBytes(header)
            return ImageFormat(ext = "png", mimeType = "image/png", isAnimated = isApng)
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

        // ISO BMFF (HEIC / HEIF / AVIF)
        if (header.size >= 16 &&
            header[4] == 'f'.code.toByte() &&
            header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() &&
            header[7] == 'p'.code.toByte()
        ) {
            detectIsoBmffImageFormat(header)?.let { return it }
        }

        // BMP
        if (header.size >= 2 &&
            header[0] == 'B'.code.toByte() &&
            header[1] == 'M'.code.toByte()
        ) {
            return ImageFormat(ext = "bmp", mimeType = "image/bmp", isAnimated = false)
        }

        return when (fallbackExt.lowercase(Locale.ROOT)) {
            "gif" -> ImageFormat(ext = "gif", mimeType = "image/gif", isAnimated = true)
            "apng" -> ImageFormat(ext = "png", mimeType = "image/png", isAnimated = true)
            "png" -> ImageFormat(ext = "png", mimeType = "image/png", isAnimated = false)
            "webp" -> ImageFormat(ext = "webp", mimeType = "image/webp", isAnimated = false)
            "heic" -> ImageFormat(ext = "heic", mimeType = "image/heic", isAnimated = false)
            "heif" -> ImageFormat(ext = "heif", mimeType = "image/heif", isAnimated = false)
            "avif" -> ImageFormat(ext = "avif", mimeType = "image/avif", isAnimated = false)
            "bmp" -> ImageFormat(ext = "bmp", mimeType = "image/bmp", isAnimated = false)
            else -> ImageFormat(ext = "jpg", mimeType = "image/jpeg", isAnimated = false)
        }
    }

    private fun detectIsoBmffImageFormat(header: ByteArray): ImageFormat? {
        val boxSize = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        val ftypEnd = if (boxSize in 16..128) minOf(boxSize, header.size) else minOf(header.size, 64)

        var sawHeic = false
        var sawMif1 = false
        var sawHevc = false
        var sawAvif = false
        var sawAvis = false
        var sawMsf1 = false
        var sawVvc = false

        fun inspectBrand(off: Int) {
            if (off + 4 > ftypEnd) return
            when {
                matchesAscii4(header, off, 'v', 'v', 'i', 'c') ||
                    matchesAscii4(header, off, 'v', 'v', 'i', '1') ||
                    matchesAscii4(header, off, 'v', 'v', 'c', '1') ||
                    matchesAscii4(header, off, 'v', 'v', 's', '1') -> sawVvc = true
                matchesAscii4(header, off, 'a', 'v', 'i', 's') -> sawAvis = true
                matchesAscii4(header, off, 'a', 'v', 'i', 'f') -> sawAvif = true
                matchesAscii4(header, off, 'm', 's', 'f', '1') -> sawMsf1 = true
                matchesAscii4(header, off, 'h', 'e', 'i', 'c') ||
                    matchesAscii4(header, off, 'h', 'e', 'i', 'x') -> sawHeic = true
                matchesAscii4(header, off, 'h', 'e', 'v', 'c') ||
                    matchesAscii4(header, off, 'h', 'e', 'v', 'x') -> sawHevc = true
                matchesAscii4(header, off, 'm', 'i', 'f', '1') -> sawMif1 = true
            }
        }

        inspectBrand(8)
        var off = 16
        while (off + 4 <= ftypEnd) {
            inspectBrand(off)
            off += 4
        }

        if (sawVvc) return null
        if (sawAvis) return ImageFormat(ext = "avif", mimeType = "image/avif", isAnimated = true)
        if (sawAvif) return ImageFormat(ext = "avif", mimeType = "image/avif", isAnimated = false)
        if (sawMsf1) return ImageFormat(ext = "heic", mimeType = "image/heif", isAnimated = true)
        if (sawHeic || sawHevc || sawMif1) {
            val isHeifSeq = (sawHevc || sawMif1) && containsAscii(header, "moov", startOffset = 12)
            return ImageFormat(
                ext = "heic",
                mimeType = if (isHeifSeq) "image/heif" else "image/heic",
                isAnimated = isHeifSeq
            )
        }
        return null
    }

    fun readFileHeader(file: File, maxBytes: Int = 512): ByteArray {
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(maxBytes)
                val read = input.read(buf)
                if (read <= 0) ByteArray(0) else buf.copyOf(read)
            }
        }.getOrDefault(ByteArray(0))
    }

    fun detectFileFormat(file: File, fallbackExt: String = file.extension): ImageFormat {
        val header = readFileHeader(file)
        val base = detectImageFormat(header, fallbackExt)
        if (base.ext == "png" && !base.isAnimated && ApngFrameExtractor.isApngFile(file)) {
            return base.copy(isAnimated = true)
        }
        return if (base.ext == "jpg" && MotionPhotoMuxer.isMotionPhotoFile(file)) {
            base.copy(isLivePhoto = true)
        } else {
            base
        }
    }

    private fun stageSnapshotIfManagedCache(appCtx: Context, originalFile: File): File? {
        val isManagedCache = originalFile.absolutePath.contains(TransferStationStore.STASH_DIR_NAME) ||
            originalFile.absolutePath.contains("portal_images")
        if (!isManagedCache) return null
        return runCatching {
            val stageDir = File(appCtx.cacheDir, "gallery_stage").apply { mkdirs() }
            pruneStaleGalleryStage(stageDir)
            val ext = originalFile.extension.ifBlank { "bin" }
            val staged = File(stageDir, "save_${System.currentTimeMillis()}_${saveSeq.incrementAndGet()}.$ext")
            if (TransferStationStore.linkOrCopyFile(originalFile, staged, preferHardLink = true)) {
                staged
            } else {
                runCatching { staged.delete() }
                null
            }
        }.getOrNull()
    }

    private fun pruneStaleGalleryStage(stageDir: File) {
        val cutoff = System.currentTimeMillis() - 5 * 60_000L
        runCatching {
            stageDir.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    private fun writeSingleFileToMediaStore(
        appCtx: Context,
        sourceFile: File,
        fallbackExt: String
    ): Result<ImageFormat> = runCatching {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            error("图片文件已失效")
        }
        val format = detectFileFormat(sourceFile, fallbackExt)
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
        format
    }

    internal fun formatBatchSaveToast(
        totalRequested: Int,
        savedCount: Int,
        liveCount: Int,
        animatedCount: Int,
        failedCount: Int,
        lastError: String? = null
    ): String {
        if (totalRequested <= 1) {
            if (savedCount == 1) {
                return when {
                    liveCount > 0 -> "实况图已保存到相册"
                    animatedCount > 0 -> "动图已保存到相册"
                    else -> "图片已保存到相册"
                }
            }
            return if (!lastError.isNullOrBlank()) {
                "保存相册失败：$lastError"
            } else {
                "保存相册失败：未知错误"
            }
        }
        if (savedCount <= 0) {
            return if (!lastError.isNullOrBlank()) {
                "保存相册失败：$lastError"
            } else {
                "保存相册失败"
            }
        }
        if (failedCount > 0) {
            return "已保存 $savedCount 张到相册，$failedCount 张失败"
        }
        val notes = mutableListOf<String>()
        if (liveCount > 0) notes += "$liveCount 张实况图"
        if (animatedCount > 0) notes += "$animatedCount 张动图"
        return if (notes.isNotEmpty() && (liveCount + animatedCount) < savedCount) {
            "已保存 $savedCount 张图片到相册（含 ${notes.joinToString("、")}）"
        } else if (liveCount == savedCount) {
            "已保存 $savedCount 张实况图到相册"
        } else if (animatedCount == savedCount) {
            "已保存 $savedCount 张动图到相册"
        } else {
            "已保存 $savedCount 张图片到相册"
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
        val stagedSnapshot = stageSnapshotIfManagedCache(appCtx, originalFile)
        val sourceFile = stagedSnapshot ?: originalFile
        saveExecutor.execute {
            var succeeded = false
            try {
                writeSingleFileToMediaStore(appCtx, sourceFile, originalFile.extension)
                    .onSuccess { format ->
                        succeeded = true
                        showToast(
                            appCtx,
                            formatBatchSaveToast(
                                totalRequested = 1,
                                savedCount = 1,
                                liveCount = if (format.isLivePhoto) 1 else 0,
                                animatedCount = if (format.isAnimated) 1 else 0,
                                failedCount = 0
                            )
                        )
                    }
                    .onFailure { err ->
                        showToast(
                            appCtx,
                            formatBatchSaveToast(
                                totalRequested = 1,
                                savedCount = 0,
                                liveCount = 0,
                                animatedCount = 0,
                                failedCount = 1,
                                lastError = err.message
                            )
                        )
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

    /**
     * Saves a batch of images sequentially on the gallery worker and emits a single summary toast
     * instead of spamming N individual toasts. Invokes [onComplete] on the main thread with the
     * 0-based indices of all successfully saved entries.
     */
    fun saveBatchToGallery(
        context: Context,
        imagePaths: List<String?>,
        onComplete: ((Set<Int>) -> Unit)? = null
    ): Boolean {
        val appCtx = context.applicationContext ?: context
        if (imagePaths.isEmpty()) {
            showToast(appCtx, "未找到可保存的图片")
            onComplete?.let { cb -> mainHandler.post { cb(emptySet()) } }
            return false
        }
        if (imagePaths.size == 1) {
            return saveToGallery(appCtx, imagePaths.first()) { ok ->
                onComplete?.invoke(if (ok) setOf(0) else emptySet())
            }
        }

        data class PreparedEntry(
            val index: Int,
            val sourceFile: File,
            val stagedSnapshot: File?,
            val fallbackExt: String
        )

        val prepared = ArrayList<PreparedEntry>(imagePaths.size)
        var immediateFailures = 0
        for ((idx, rawPath) in imagePaths.withIndex()) {
            if (rawPath.isNullOrBlank() || !PortalBridgeProvider.isAllowedImagePath(appCtx, rawPath)) {
                immediateFailures++
                continue
            }
            val orig = File(rawPath)
            if (!orig.exists() || orig.length() <= 0L) {
                immediateFailures++
                continue
            }
            val staged = stageSnapshotIfManagedCache(appCtx, orig)
            prepared += PreparedEntry(
                index = idx,
                sourceFile = staged ?: orig,
                stagedSnapshot = staged,
                fallbackExt = orig.extension
            )
        }

        if (prepared.isEmpty()) {
            showToast(appCtx, "图片文件已失效，请重新抓取")
            onComplete?.let { cb -> mainHandler.post { cb(emptySet()) } }
            return false
        }

        val totalRequested = imagePaths.size
        saveExecutor.execute {
            val succeededIndices = LinkedHashSet<Int>(prepared.size)
            var liveCount = 0
            var animatedCount = 0
            var failedCount = immediateFailures
            var lastError: String? = null
            try {
                for (entry in prepared) {
                    try {
                        writeSingleFileToMediaStore(appCtx, entry.sourceFile, entry.fallbackExt)
                            .onSuccess { fmt ->
                                succeededIndices += entry.index
                                if (fmt.isLivePhoto) liveCount++
                                else if (fmt.isAnimated) animatedCount++
                            }
                            .onFailure { err ->
                                failedCount++
                                lastError = err.message
                            }
                    } finally {
                        entry.stagedSnapshot?.let { runCatching { it.delete() } }
                    }
                }
            } finally {
                val toast = formatBatchSaveToast(
                    totalRequested = totalRequested,
                    savedCount = succeededIndices.size,
                    liveCount = liveCount,
                    animatedCount = animatedCount,
                    failedCount = failedCount,
                    lastError = lastError
                )
                showToast(appCtx, toast)
                val snapshot = succeededIndices.toSet()
                onComplete?.let { cb -> mainHandler.post { cb(snapshot) } }
            }
        }
        return true
    }

    private fun matchesAscii4(bytes: ByteArray, offset: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean =
        offset + 4 <= bytes.size &&
            bytes[offset] == c0.code.toByte() &&
            bytes[offset + 1] == c1.code.toByte() &&
            bytes[offset + 2] == c2.code.toByte() &&
            bytes[offset + 3] == c3.code.toByte()

    private fun containsAscii(bytes: ByteArray, needle: String, startOffset: Int = 0): Boolean {
        val target = needle.toByteArray(Charsets.US_ASCII)
        if (bytes.size < target.size + startOffset) return false
        val limit = bytes.size - target.size
        for (i in startOffset.coerceAtLeast(0)..limit) {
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
