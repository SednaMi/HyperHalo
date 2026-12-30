package com.hyperhalo.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.math.roundToInt

/**
 * Computes fast exact + perceptual image fingerprints for capture deduplication.
 * Safe to invoke pure helpers (`computeDHashFromLuma`, `hammingDistance`, `isDuplicate`) on JVM tests.
 */
object ImageDeduplicator {

    data class ImageFingerprint(
        val byteHashHex: String?,
        val dHash: Long?
    )

    private const val FULL_HASH_MAX_BYTES = 4L * 1024L * 1024L
    private const val SAMPLE_CHUNK_BYTES = 64 * 1024
    private const val CACHE_MAX_ENTRIES = 64
    const val DEFAULT_MAX_HAMMING_DISTANCE = 4

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, ImageFingerprint>(CACHE_MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageFingerprint>?): Boolean =
            size > CACHE_MAX_ENTRIES
    }

    fun computeForFile(file: File): ImageFingerprint {
        if (!file.isFile || file.length() <= 0L) return ImageFingerprint(null, null)
        val key = "${file.absolutePath}:${file.length()}:${file.lastModified()}"
        synchronized(cacheLock) {
            cache[key]?.let { return it }
        }
        val fp = ImageFingerprint(
            byteHashHex = computeByteSha256(file),
            dHash = computeDHash(file)
        )
        synchronized(cacheLock) {
            cache[key] = fp
        }
        return fp
    }

    fun computeByteSha256(file: File): String? {
        if (!file.isFile) return null
        val len = file.length()
        if (len <= 0L) return null
        return runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            if (len <= FULL_HASH_MAX_BYTES) {
                val buf = ByteArray(16 * 1024)
                file.inputStream().use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        md.update(buf, 0, read)
                    }
                }
            } else {
                // Fast bounded sample hash for huge (>4MB) images / motion photos
                md.update(len.toString().toByteArray(Charsets.UTF_8))
                val buf = ByteArray(SAMPLE_CHUNK_BYTES)
                RandomAccessFile(file, "r").use { raf ->
                    fun feed(offset: Long) {
                        raf.seek(offset.coerceIn(0L, (len - 1L).coerceAtLeast(0L)))
                        val toRead = minOf(SAMPLE_CHUNK_BYTES.toLong(), (len - offset).coerceAtLeast(0L)).toInt()
                        if (toRead > 0) {
                            val n = raf.read(buf, 0, toRead)
                            if (n > 0) md.update(buf, 0, n)
                        }
                    }
                    feed(0L)
                    feed((len / 2L) - (SAMPLE_CHUNK_BYTES / 2L))
                    feed(len - SAMPLE_CHUNK_BYTES.toLong())
                }
            }
            bytesToHex(md.digest())
        }.getOrNull()
    }

    /**
     * Pure 64-bit horizontal difference hash (dHash) over a 9x8 row-major luminance array (72 items).
     */
    fun computeDHashFromLuma(luma9x8: IntArray): Long {
        if (luma9x8.size < 72) return 0L
        var hash = 0L
        var bitIndex = 0
        for (y in 0 until 8) {
            val rowOffset = y * 9
            for (x in 0 until 8) {
                if (luma9x8[rowOffset + x] > luma9x8[rowOffset + x + 1]) {
                    hash = hash or (1L shl bitIndex)
                }
                bitIndex++
            }
        }
        return hash
    }

    fun computeDHash(file: File): Long? {
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return@runCatching null

            var sample = 1
            val maxDim = maxOf(srcW, srcH)
            while (maxDim / sample > 144) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return@runCatching null
            val scaled = if (decoded.width == 9 && decoded.height == 8) {
                decoded
            } else {
                Bitmap.createScaledBitmap(decoded, 9, 8, true)
            }
            try {
                val pixels = IntArray(72)
                scaled.getPixels(pixels, 0, 9, 0, 0, 9, 8)
                val luma = IntArray(72) { i ->
                    val c = pixels[i]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    (0.299f * r + 0.587f * g + 0.114f * b).roundToInt()
                }
                computeDHashFromLuma(luma)
            } finally {
                if (scaled !== decoded && !scaled.isRecycled) scaled.recycle()
                if (!decoded.isRecycled) decoded.recycle()
            }
        }.getOrNull()
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun isDuplicate(
        a: ImageFingerprint,
        b: ImageFingerprint,
        maxHammingDistance: Int = DEFAULT_MAX_HAMMING_DISTANCE
    ): Boolean {
        if (!a.byteHashHex.isNullOrBlank() && a.byteHashHex == b.byteHashHex) {
            return true
        }
        val ha = a.dHash
        val hb = b.dHash
        if (ha != null && hb != null && hammingDistance(ha, hb) <= maxHammingDistance) {
            return true
        }
        return false
    }

    fun clearCache() {
        synchronized(cacheLock) { cache.clear() }
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        val chars = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = chars[v ushr 4]
            hex[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(hex)
    }
}
