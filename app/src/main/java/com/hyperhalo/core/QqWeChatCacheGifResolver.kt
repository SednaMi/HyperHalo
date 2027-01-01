package com.hyperhalo.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.Rect
import android.os.Build
import android.os.Process as AndroidProcess
import android.os.SystemClock
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Zero-hook, out-of-process animated media matcher for QQ/TIM external caches.
 * Uses a single-pass `mtime`-sorted `head -v -c 64` header scan across all sticker/chatpic caches,
 * 128 KB frame-0 prefix streaming, persistent disk visual index, horizontal tear-band rescue for
 * mid-blit Taplus `viewBitmap` captures, and 16x16 RGB NCC + color histogram verification.
 */
object QqWeChatCacheGifResolver {

    internal data class CandidateInfo(
        val path: String,
        val width: Int,
        val height: Int,
        val dHash: Long,
        val mtimeSec: Long = 0L,
        val dHashes: List<Long> = listOf(dHash)
    )

    internal data class HeaderCandidate(
        val path: String,
        val ext: String,
        val headerWidth: Int,
        val headerHeight: Int
    )

    internal data class VisualFrameSignature(
        val rgb16x16: IntArray,     // 256 packed 0xRRGGBB pixels (16x16)
        val colorHist64: FloatArray // 64 normalized bins (4x4x4 RGB)
    )

    internal data class FrameMatchScore(
        val ncc: Float,         // -1f..1f (Zero-mean Normalized Cross-Correlation on RGB)
        val meanRgbDiff: Float, // 0f..255f (Mean absolute per-channel RGB difference)
        val histSim: Float      // 0f..1f (Histogram intersection)
    )

    internal data class CachedVisualEntry(
        val resolvedExt: String,
        val width: Int,
        val height: Int,
        val frame0Sig: VisualFrameSignature
    )

    private data class ShortlistCandidate(
        val candidate: HeaderCandidate,
        val resolvedExt: String,
        val width: Int,
        val height: Int,
        val rank: Float,
        val localFile: File?
    )

    const val MAX_CACHE_MATCH_HAMMING = 15
    private const val MAX_BATCH_DECODE_CANDIDATES = 200
    private const val MAX_BATCH_FILE_BYTES = 4 * 1024 * 1024L
    private const val MAX_FRAME0_PREFIX_BYTES = 131_072L // 128 KB frame-0 prefix
    private const val MIN_DISKCACHE_APNG_BYTES = 8192L
    private val PROGRESSIVE_CHUNK_SIZES = intArrayOf(24, 36, 60, 80)
    private const val PASS2_SHORTLIST_MAX = 5
    private const val PASS2_HIST_THRESHOLD = 0.55f
    private const val HEADER_PROBE_BYTES = 64
    private const val MIN_FILE_BYTES = 512L
    private const val MAX_FILE_BYTES = 12 * 1024 * 1024L
    private const val SCAN_CACHE_TTL_MS = 4_000L
    private const val SCAN_TIMEOUT_SEC = 6L
    private const val BATCH_STREAM_TIMEOUT_SEC = 6L
    private const val READ_TIMEOUT_SEC = 4L
    private const val VISUAL_CACHE_MAX_ENTRIES = 512
    private const val MAX_HEAD_OUTPUT_BYTES = 2 * 1024 * 1024
    private const val VISUAL_INDEX_MAGIC = 0x48485131 // "HHQ1"
    private const val VISUAL_INDEX_FILE_NAME = "qq_visual_index_v1.bin"

    private val GIF_MASK = byteArrayOf(0, 1, 0, 1)
    private val SAFE_PKG_REGEX = Regex("""^[A-Za-z0-9._]+$""")
    private val HEAD_PREFIX = "==> ".toByteArray(Charsets.US_ASCII)
    private val HEAD_SUFFIX = " <==\n".toByteArray(Charsets.US_ASCII)
    private val BUCKET_PRIORITY = listOf(
        "qq_favorite",
        "sticker_rec",
        "emotionsm",
        "nt_emoji",
        "chatpic",
        "diskcache",
        "other"
    )

    private val workerDispatcher = Executors.newFixedThreadPool(2) { r ->
        Thread({
            runCatching { AndroidProcess.setThreadPriority(AndroidProcess.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "HyperHalo-QqCacheWorker").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private val watchdogExecutor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "HyperHalo-QqCacheWatchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    private val activeSearchGen = AtomicLong(0L)
    private val globalActiveProcess = AtomicReference<Process?>(null)

    private val scanCacheLock = Any()
    private var cachedScanPkg: String = ""
    private var cachedScanAtMs: Long = 0L
    private var cachedScanHeaders: List<HeaderCandidate> = emptyList()

    private val visualCacheLock = Any()
    private var visualCacheDiskLoaded = false
    private val visualCache = object : LinkedHashMap<String, CachedVisualEntry>(
        VISUAL_CACHE_MAX_ENTRIES,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedVisualEntry>?): Boolean =
            size > VISUAL_CACHE_MAX_ENTRIES
    }

    internal fun isQqFamilyPackage(pkg: String): Boolean =
        pkg == "com.tencent.mobileqq" || pkg == "com.tencent.tim"

    internal fun inferCornerBackgroundColor(pixels: IntArray, width: Int, height: Int): Int {
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return 0xFFFFFFFF.toInt()
        }
        val c0 = pixels[0]
        val c1 = pixels[width - 1]
        val c2 = pixels[(height - 1) * width]
        val c3 = pixels[(height - 1) * width + (width - 1)]
        val r = (((c0 ushr 16) and 0xFF) + ((c1 ushr 16) and 0xFF) + ((c2 ushr 16) and 0xFF) + ((c3 ushr 16) and 0xFF)) / 4
        val g = (((c0 ushr 8) and 0xFF) + ((c1 ushr 8) and 0xFF) + ((c2 ushr 8) and 0xFF) + ((c3 ushr 8) and 0xFF)) / 4
        val b = ((c0 and 0xFF) + (c1 and 0xFF) + (c2 and 0xFF) + (c3 and 0xFF)) / 4
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    internal fun computeVisualSignatureFromPixels(pixels16x16: IntArray): VisualFrameSignature {
        val rgb = IntArray(256)
        val hist = FloatArray(64)
        val count = minOf(256, pixels16x16.size)
        for (i in 0 until count) {
            val px = pixels16x16[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            rgb[i] = (r shl 16) or (g shl 8) or b
            val bin = ((r ushr 6) shl 4) or ((g ushr 6) shl 2) or (b ushr 6)
            hist[bin] += 1f
        }
        if (count > 0) {
            val inv = 1f / count.toFloat()
            for (i in 0 until 64) {
                hist[i] *= inv
            }
        }
        return VisualFrameSignature(rgb, hist)
    }

    /**
     * Detects horizontal solid-color tear bands (3..9 contiguous flat non-background rows)
     * caused by MIUI Taplus `viewBitmap` capturing QQ's `GifDrawable` mid-blit.
     */
    internal fun detectHorizontalTearRows(rgb16x16: IntArray): BooleanArray {
        val tear = BooleanArray(16)
        if (rgb16x16.size < 256) return tear
        val corners = intArrayOf(rgb16x16[0], rgb16x16[15], rgb16x16[240], rgb16x16[255])
        var bgR = 0f
        var bgG = 0f
        var bgB = 0f
        for (c in corners) {
            bgR += (c ushr 16) and 0xFF
            bgG += (c ushr 8) and 0xFF
            bgB += c and 0xFF
        }
        bgR *= 0.25f
        bgG *= 0.25f
        bgB *= 0.25f

        val flatNonBg = BooleanArray(16)
        for (y in 0 until 16) {
            val rowOff = y * 16
            var rMin = 255
            var rMax = 0
            var gMin = 255
            var gMax = 0
            var bMin = 255
            var bMax = 0
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (x in 0 until 16) {
                val p = rgb16x16[rowOff + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                if (r < rMin) rMin = r
                if (r > rMax) rMax = r
                if (g < gMin) gMin = g
                if (g > gMax) gMax = g
                if (b < bMin) bMin = b
                if (b > bMax) bMax = b
                rSum += r
                gSum += g
                bSum += b
            }
            val spread = maxOf(rMax - rMin, gMax - gMin, bMax - bMin)
            val bgDiff = (abs(rSum / 16f - bgR) + abs(gSum / 16f - bgG) + abs(bSum / 16f - bgB)) / 3f
            flatNonBg[y] = spread <= 18 && bgDiff >= 35f
        }

        var totalMarked = 0
        var y = 0
        while (y < 16) {
            if (flatNonBg[y]) {
                var end = y
                while (end < 16 && flatNonBg[end]) end++
                if (end - y >= 3) {
                    for (k in y until end) {
                        tear[k] = true
                        totalMarked++
                    }
                }
                y = end
            } else {
                y++
            }
        }
        return if (totalMarked in 3..9) tear else BooleanArray(16)
    }

    internal fun compareVisualFrames(
        target: VisualFrameSignature,
        candidate: VisualFrameSignature
    ): FrameMatchScore {
        val full = computeRegionNccAndDiff(target.rgb16x16, candidate.rgb16x16, 0, 15, 0, 15)
        val inner = computeRegionNccAndDiff(target.rgb16x16, candidate.rgb16x16, 2, 13, 2, 13)
        val (bestNcc, bestDiff) = if (inner.first > full.first || (inner.first == full.first && inner.second < full.second)) {
            inner
        } else {
            full
        }
        var histSim = 0f
        val th = target.colorHist64
        val ch = candidate.colorHist64
        for (i in 0 until 64) {
            histSim += minOf(th[i], ch[i])
        }
        val normal = FrameMatchScore(ncc = bestNcc, meanRgbDiff = bestDiff, histSim = histSim)

        val tearRows = detectHorizontalTearRows(target.rgb16x16)
        if (tearRows.any { it }) {
            val masked = computeMaskedRowsScore(target.rgb16x16, candidate.rgb16x16, tearRows)
            if (isBetterScore(masked, normal)) {
                return masked
            }
        }
        return normal
    }

    private fun computeMaskedRowsScore(
        a: IntArray,
        b: IntArray,
        tearRows: BooleanArray
    ): FrameMatchScore {
        if (a.size < 256 || b.size < 256) return FrameMatchScore(0f, 255f, 0f)
        var nPixels = 0
        var sumA = 0.0
        var sumB = 0.0
        var absDiffSum = 0.0
        val histA = FloatArray(64)
        val histB = FloatArray(64)
        for (y in 0 until 16) {
            if (tearRows[y]) continue
            val row = y * 16
            for (x in 0 until 16) {
                val pa = a[row + x]
                val pb = b[row + x]
                val ar = (pa ushr 16) and 0xFF
                val ag = (pa ushr 8) and 0xFF
                val ab = pa and 0xFF
                val br = (pb ushr 16) and 0xFF
                val bg = (pb ushr 8) and 0xFF
                val bb = pb and 0xFF
                sumA += ar + ag + ab
                sumB += br + bg + bb
                absDiffSum += abs(ar - br) + abs(ag - bg) + abs(ab - bb)
                histA[((ar ushr 6) shl 4) or ((ag ushr 6) shl 2) or (ab ushr 6)] += 1f
                histB[((br ushr 6) shl 4) or ((bg ushr 6) shl 2) or (bb ushr 6)] += 1f
                nPixels++
            }
        }
        val nChan = nPixels * 3
        if (nChan <= 0) return FrameMatchScore(0f, 255f, 0f)
        val meanA = sumA / nChan
        val meanB = sumB / nChan
        val meanDiff = (absDiffSum / nChan).toFloat()
        var num = 0.0
        var denA = 0.0
        var denB = 0.0
        for (y in 0 until 16) {
            if (tearRows[y]) continue
            val row = y * 16
            for (x in 0 until 16) {
                val pa = a[row + x]
                val pb = b[row + x]
                val dar = ((pa ushr 16) and 0xFF) - meanA
                val dag = ((pa ushr 8) and 0xFF) - meanA
                val dab = (pa and 0xFF) - meanA
                val dbr = ((pb ushr 16) and 0xFF) - meanB
                val dbg = ((pb ushr 8) and 0xFF) - meanB
                val dbb = (pb and 0xFF) - meanB
                num += dar * dbr + dag * dbg + dab * dbb
                denA += dar * dar + dag * dag + dab * dab
                denB += dbr * dbr + dbg * dbg + dbb * dbb
            }
        }
        val ncc = when {
            denA < 1e-3 && denB < 1e-3 -> if (meanDiff < 12f) 1f else 0f
            denA < 1e-3 || denB < 1e-3 -> 0f
            else -> (num / sqrt(denA * denB)).toFloat().coerceIn(-1f, 1f)
        }
        val inv = 1f / nPixels.toFloat()
        var histSim = 0f
        for (i in 0 until 64) {
            histSim += minOf(histA[i] * inv, histB[i] * inv)
        }
        return FrameMatchScore(ncc = ncc, meanRgbDiff = meanDiff, histSim = histSim)
    }

    private fun computeRegionNccAndDiff(
        a: IntArray,
        b: IntArray,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int
    ): Pair<Float, Float> {
        val nPixels = (x1 - x0 + 1) * (y1 - y0 + 1)
        val nChan = nPixels * 3
        if (nChan <= 0 || a.size < 256 || b.size < 256) return 0f to 255f
        var sumA = 0.0
        var sumB = 0.0
        var absDiffSum = 0.0
        for (y in y0..y1) {
            val row = y * 16
            for (x in x0..x1) {
                val pa = a[row + x]
                val pb = b[row + x]
                val ar = (pa ushr 16) and 0xFF
                val ag = (pa ushr 8) and 0xFF
                val ab = pa and 0xFF
                val br = (pb ushr 16) and 0xFF
                val bg = (pb ushr 8) and 0xFF
                val bb = pb and 0xFF
                sumA += ar + ag + ab
                sumB += br + bg + bb
                absDiffSum += abs(ar - br) + abs(ag - bg) + abs(ab - bb)
            }
        }
        val meanA = sumA / nChan
        val meanB = sumB / nChan
        val meanDiff = (absDiffSum / nChan).toFloat()
        var num = 0.0
        var denA = 0.0
        var denB = 0.0
        for (y in y0..y1) {
            val row = y * 16
            for (x in x0..x1) {
                val pa = a[row + x]
                val pb = b[row + x]
                val dar = ((pa ushr 16) and 0xFF) - meanA
                val dag = ((pa ushr 8) and 0xFF) - meanA
                val dab = (pa and 0xFF) - meanA
                val dbr = ((pb ushr 16) and 0xFF) - meanB
                val dbg = ((pb ushr 8) and 0xFF) - meanB
                val dbb = (pb and 0xFF) - meanB
                num += dar * dbr + dag * dbg + dab * dbb
                denA += dar * dar + dag * dag + dab * dab
                denB += dbr * dbr + dbg * dbg + dbb * dbb
            }
        }
        val ncc = when {
            denA < 1e-3 && denB < 1e-3 -> if (meanDiff < 12f) 1f else 0f
            denA < 1e-3 || denB < 1e-3 -> 0f
            else -> (num / sqrt(denA * denB)).toFloat().coerceIn(-1f, 1f)
        }
        return ncc to meanDiff
    }

    internal fun isStrongVisualMatch(score: FrameMatchScore): Boolean =
        score.histSim >= 0.50f && (
            (score.ncc >= 0.84f && score.meanRgbDiff <= 26f) ||
                (score.ncc >= 0.90f && score.meanRgbDiff <= 35f)
            )

    internal fun isExactEarlyStopMatch(score: FrameMatchScore): Boolean =
        score.ncc >= 0.96f && score.meanRgbDiff <= 11f && score.histSim >= 0.65f

    private fun isBetterScore(candidate: FrameMatchScore, current: FrameMatchScore?): Boolean {
        if (current == null) return true
        if (candidate.ncc != current.ncc) return candidate.ncc > current.ncc
        return candidate.meanRgbDiff < current.meanRgbDiff
    }

    internal fun saveVisualIndexToFile(file: File, entries: Map<String, CachedVisualEntry>) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        runCatching {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 16 * 1024)).use { dos ->
                dos.writeInt(VISUAL_INDEX_MAGIC)
                val list = entries.entries.toList().takeLast(VISUAL_CACHE_MAX_ENTRIES)
                dos.writeInt(list.size)
                val rgbBuf = ByteArray(768)
                for ((key, entry) in list) {
                    dos.writeUTF(key)
                    dos.writeUTF(entry.resolvedExt)
                    dos.writeInt(entry.width)
                    dos.writeInt(entry.height)
                    val pixels = entry.frame0Sig.rgb16x16
                    for (i in 0 until 256) {
                        val px = if (i < pixels.size) pixels[i] else 0
                        rgbBuf[i * 3] = ((px ushr 16) and 0xFF).toByte()
                        rgbBuf[i * 3 + 1] = ((px ushr 8) and 0xFF).toByte()
                        rgbBuf[i * 3 + 2] = (px and 0xFF).toByte()
                    }
                    dos.write(rgbBuf)
                }
            }
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }.onFailure {
            runCatching { tmp.delete() }
        }
    }

    internal fun loadVisualIndexFromFile(file: File): LinkedHashMap<String, CachedVisualEntry> {
        val out = LinkedHashMap<String, CachedVisualEntry>()
        if (!file.isFile || file.length() < 8L) return out
        runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file), 16 * 1024)).use { dis ->
                val magic = dis.readInt()
                if (magic != VISUAL_INDEX_MAGIC) return out
                val count = dis.readInt().coerceIn(0, VISUAL_CACHE_MAX_ENTRIES)
                val rgbBuf = ByteArray(768)
                for (n in 0 until count) {
                    val key = dis.readUTF()
                    val ext = dis.readUTF()
                    val w = dis.readInt()
                    val h = dis.readInt()
                    dis.readFully(rgbBuf)
                    val pixels = IntArray(256) { i ->
                        val r = rgbBuf[i * 3].toInt() and 0xFF
                        val g = rgbBuf[i * 3 + 1].toInt() and 0xFF
                        val b = rgbBuf[i * 3 + 2].toInt() and 0xFF
                        (r shl 16) or (g shl 8) or b
                    }
                    out[key] = CachedVisualEntry(ext, w, h, computeVisualSignatureFromPixels(pixels))
                }
            }
        }
        return out
    }

    private fun ensureVisualCacheLoaded(context: Context) {
        synchronized(visualCacheLock) {
            if (visualCacheDiskLoaded) return
            visualCacheDiskLoaded = true
        }
        val indexFile = File(context.cacheDir, VISUAL_INDEX_FILE_NAME)
        val loaded = loadVisualIndexFromFile(indexFile)
        if (loaded.isNotEmpty()) {
            synchronized(visualCacheLock) {
                for ((k, v) in loaded) {
                    visualCache.putIfAbsent(k, v)
                }
            }
        }
    }

    private fun persistVisualCacheSnapshot(context: Context) {
        val snapshot = synchronized(visualCacheLock) { LinkedHashMap(visualCache) }
        if (snapshot.isEmpty()) return
        saveVisualIndexToFile(File(context.cacheDir, VISUAL_INDEX_FILE_NAME), snapshot)
    }

    internal fun directoryBucket(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.contains("qq_favorite") -> "qq_favorite"
            lower.contains(".sticker_recommended_pics") -> "sticker_rec"
            lower.contains(".emotionsm") || lower.contains("marketface") -> "emotionsm"
            lower.contains("/emoji") || lower.contains("hotpic") || lower.contains("keyword_emotion") || lower.contains("qqemoticon") -> "nt_emoji"
            lower.contains("/chatpic") || lower.contains("/pic/") -> "chatpic"
            lower.contains("/diskcache") || lower.contains("image_manager_disk_cache") -> "diskcache"
            else -> "other"
        }
    }

    /**
     * Preserves `mtime`-descending order from Stage-1 scan while pushing `diskcache` entries
     * behind real sticker and chatpic directories so UI icons never starve real stickers.
     */
    internal fun orderCandidatesRecentFirst(
        candidates: List<HeaderCandidate>,
        maxOut: Int
    ): List<HeaderCandidate> {
        if (maxOut <= 0 || candidates.isEmpty()) return emptyList()
        val primary = ArrayList<HeaderCandidate>(candidates.size)
        val secondary = ArrayList<HeaderCandidate>()
        for (cand in candidates) {
            if (directoryBucket(cand.path) == "diskcache") {
                secondary += cand
            } else {
                primary += cand
            }
        }
        val out = ArrayList<HeaderCandidate>(minOf(maxOut, candidates.size))
        for (cand in primary) {
            if (out.size >= maxOut) break
            out += cand
        }
        for (cand in secondary) {
            if (out.size >= maxOut) break
            out += cand
        }
        return out
    }

    internal fun interleaveByDirectoryBucket(
        candidates: List<HeaderCandidate>,
        maxOut: Int
    ): List<HeaderCandidate> {
        if (maxOut <= 0 || candidates.isEmpty()) return emptyList()
        val buckets = LinkedHashMap<String, ArrayDeque<HeaderCandidate>>()
        for (key in BUCKET_PRIORITY) {
            buckets[key] = ArrayDeque()
        }
        for (cand in candidates) {
            buckets.getOrPut(directoryBucket(cand.path)) { ArrayDeque() }.addLast(cand)
        }
        val active = buckets.values.filter { it.isNotEmpty() }.toMutableList()
        val out = ArrayList<HeaderCandidate>(minOf(maxOut, candidates.size))
        while (out.size < maxOut && active.isNotEmpty()) {
            val it = active.iterator()
            while (it.hasNext() && out.size < maxOut) {
                val q = it.next()
                out += q.removeFirst()
                if (q.isEmpty()) it.remove()
            }
        }
        return out
    }

    internal fun extractHeaderDimensions(header: ByteArray, ext: String): Pair<Int, Int> {
        return when (ext) {
            "gif" -> {
                if (header.size >= 10) u16le(header, 6) to u16le(header, 8) else 0 to 0
            }
            "xor_gif" -> {
                val decoded = decodeQqMarketFaceHeader(header) ?: return 0 to 0
                if (decoded.size >= 10) u16le(decoded, 6) to u16le(decoded, 8) else 0 to 0
            }
            "webp" -> {
                if (header.size >= 30 && matchesAscii4(header, 12, 'V', 'P', '8', 'X')) {
                    (u24le(header, 24) + 1) to (u24le(header, 27) + 1)
                } else {
                    0 to 0
                }
            }
            "apng" -> {
                if (header.size >= 24 && matchesAscii4(header, 12, 'I', 'H', 'D', 'R')) {
                    u32be(header, 16) to u32be(header, 20)
                } else {
                    0 to 0
                }
            }
            else -> 0 to 0
        }
    }

    internal fun parseHeadOutput(
        raw: ByteArray,
        allowedPrefixes: List<String>,
        headerLen: Int = HEADER_PROBE_BYTES
    ): List<HeaderCandidate> {
        if (raw.isEmpty() || headerLen <= 0) return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<HeaderCandidate>()
        var pos = 0
        val total = raw.size
        while (pos < total) {
            while (pos < total && raw[pos] == 0x0A.toByte()) pos++
            if (pos >= total) break
            val pIdx = indexOfBytes(raw, HEAD_PREFIX, pos, total)
            if (pIdx < 0) break
            val pathStart = pIdx + HEAD_PREFIX.size
            val sIdx = indexOfBytes(raw, HEAD_SUFFIX, pathStart, total)
            if (sIdx < 0) break
            val path = String(raw, pathStart, sIdx - pathStart, Charsets.UTF_8)
            val dataStart = sIdx + HEAD_SUFFIX.size
            if (path == "/dev/null") {
                pos = dataStart
                continue
            }
            val avail = total - dataStart
            if (avail <= 0) break
            val take = minOf(headerLen, avail)
            val hdr = raw.copyOfRange(dataStart, dataStart + take)
            pos = dataStart + take
            if (allowedPrefixes.none { path.startsWith(it) }) continue
            if (!seen.add(path)) continue
            val animExt = detectAnimatedHeaderExt(hdr)
            val ext = when {
                animExt != null -> animExt
                decodeQqMarketFaceHeader(hdr) != null -> "xor_gif"
                else -> continue
            }
            val (w, h) = extractHeaderDimensions(hdr, ext)
            out += HeaderCandidate(path = path, ext = ext, headerWidth = w, headerHeight = h)
        }
        return out
    }

    internal fun detectAnimatedHeaderExt(header: ByteArray): String? {
        if (header.size >= 6 &&
            header[0] == 'G'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == '8'.code.toByte() &&
            (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
            header[5] == 'a'.code.toByte()
        ) {
            return "gif"
        }
        if (header.size >= 16 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() &&
            header[11] == 'P'.code.toByte()
        ) {
            val isVp8xAnim = header.size >= 21 &&
                header[12] == 'V'.code.toByte() &&
                header[13] == 'P'.code.toByte() &&
                header[14] == '8'.code.toByte() &&
                header[15] == 'X'.code.toByte() &&
                (header[20].toInt() and 0x02) != 0
            if (isVp8xAnim) return "webp"
            val limit = minOf(header.size, 512)
            if (containsAscii(header, limit, "ANIM")) return "webp"
            return null
        }
        if (header.size >= 16 && isPngSignature(header)) {
            var off = 8
            var chunks = 0
            while (chunks < 64 && off + 8 <= header.size) {
                val len = ((header[off].toLong() and 0xFFL) shl 24) or
                    ((header[off + 1].toLong() and 0xFFL) shl 16) or
                    ((header[off + 2].toLong() and 0xFFL) shl 8) or
                    (header[off + 3].toLong() and 0xFFL)
                if (matchesAscii4(header, off + 4, 'a', 'c', 'T', 'L')) return "apng"
                if (matchesAscii4(header, off + 4, 'I', 'D', 'A', 'T') ||
                    matchesAscii4(header, off + 4, 'I', 'E', 'N', 'D')
                ) {
                    return null
                }
                val nextOff = off.toLong() + 12L + len
                if (nextOff <= off.toLong() || nextOff > header.size.toLong()) return null
                off = nextOff.toInt()
                chunks++
            }
        }
        return null
    }

    /**
     * Unmasks QQ market-face files whose leading bytes are XOR-masked with `{0,1,0,1}`.
     * Returns a decoded copy only when unmasking reveals a valid `GIF87a`/`GIF89a` header.
     */
    internal fun decodeQqMarketFaceHeader(bytes: ByteArray): ByteArray? {
        if (bytes.size < 10) return null
        if (detectAnimatedHeaderExt(bytes) != null) return null
        val testHeader = ByteArray(10) { i ->
            (bytes[i].toInt() xor GIF_MASK[i and 3].toInt()).toByte()
        }
        if (detectAnimatedHeaderExt(testHeader) != "gif") return null
        val copy = bytes.copyOf()
        val maskLen = minOf(copy.size, 10)
        for (i in 0 until maskLen) {
            copy[i] = (copy[i].toInt() xor GIF_MASK[i and 3].toInt()).toByte()
        }
        return copy
    }

    internal fun isAspectRatioCompatible(
        w1: Int,
        h1: Int,
        w2: Int,
        h2: Int,
        maxRatioDiff: Float = 0.28f
    ): Boolean {
        if (w1 <= 0 || h1 <= 0 || w2 <= 0 || h2 <= 0) return false
        val r1 = w1.toFloat() / h1.toFloat()
        val r2 = w2.toFloat() / h2.toFloat()
        val denom = max(r1, r2).coerceAtLeast(1e-4f)
        return abs(r1 - r2) / denom <= maxRatioDiff
    }

    internal fun selectBestDHashCandidate(
        targetDHash: Long,
        targetW: Int,
        targetH: Int,
        candidates: List<CandidateInfo>,
        maxHamming: Int = MAX_CACHE_MATCH_HAMMING
    ): CandidateInfo? {
        var best: CandidateInfo? = null
        var bestDist = maxHamming + 1
        for (cand in candidates) {
            if (!isAspectRatioCompatible(targetW, targetH, cand.width, cand.height)) continue
            val hashes = if (cand.dHashes.isNotEmpty()) cand.dHashes else listOf(cand.dHash)
            val dist = hashes.minOf { ImageDeduplicator.hammingDistance(targetDHash, it) }
            if (dist < bestDist || (dist == bestDist && best != null && cand.mtimeSec > best.mtimeSec)) {
                best = cand
                bestDist = dist
            }
        }
        return if (bestDist <= maxHamming) best else null
    }

    suspend fun findMatchingAnimatedFile(
        context: Context,
        capturedStaticFile: File,
        sourcePkg: String
    ): File? {
        if (!isQqFamilyPackage(sourcePkg) || !SAFE_PKG_REGEX.matches(sourcePkg)) return null
        if (!capturedStaticFile.isFile || capturedStaticFile.length() <= 0L) return null

        // Preempt any stale scan immediately before switching onto worker pool.
        val myGen = activeSearchGen.incrementAndGet()
        runCatching { globalActiveProcess.get()?.destroyForcibly() }

        return withContext(workerDispatcher) {
            val cancelled = AtomicBoolean(false)
            val isAborted: () -> Boolean = { cancelled.get() || activeSearchGen.get() != myGen }
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                cancelled.set(true)
                if (activeSearchGen.get() == myGen) {
                    runCatching { globalActiveProcess.get()?.destroyForcibly() }
                }
            }
            var cacheDirty = false
            try {
                ensureVisualCacheLoaded(context)
                if (isAborted()) return@withContext null

                val targetInfo = decodeTargetSignature(capturedStaticFile) ?: return@withContext null
                val targetW = targetInfo.width
                val targetH = targetInfo.height
                val targetBgColor = targetInfo.bgColor
                val targetSig = targetInfo.signature
                val bgKey = targetBgColor and 0xF0F0F0

                if (isAborted()) return@withContext null
                val scanned = scanAnimatedHeadersCached(sourcePkg, isAborted)
                if (isAborted()) return@withContext null
                if (scanned.isEmpty()) {
                    DiagnosticLogger.i("QqCacheGif", "pkg=$sourcePkg scanned=0")
                    return@withContext null
                }

                val compatibleHeaders = scanned.filter { cand ->
                    cand.headerWidth <= 0 ||
                        cand.headerHeight <= 0 ||
                        isAspectRatioCompatible(targetW, targetH, cand.headerWidth, cand.headerHeight)
                }
                if (compatibleHeaders.isEmpty()) {
                    DiagnosticLogger.i("QqCacheGif", "pkg=$sourcePkg scanned=${scanned.size} ratioOk=0")
                    return@withContext null
                }

                val ordered = orderCandidatesRecentFirst(compatibleHeaders, VISUAL_CACHE_MAX_ENTRIES)
                val probeDir = File(context.cacheDir, "qq_gif_probe").apply { mkdirs() }
                val cleanupFiles = HashSet<File>()
                try {
                    var bestPath: String? = null
                    var bestExt: String? = null
                    var bestScore: FrameMatchScore? = null
                    var bestStrongScore: FrameMatchScore? = null
                    var bestStrongPath: String? = null
                    var bestStrongExt: String? = null
                    var bestLocalFile: File? = null
                    var scoredCount = 0
                    val shortlist = ArrayList<ShortlistCandidate>(PASS2_SHORTLIST_MAX + 1)

                    fun considerShortlist(entry: ShortlistCandidate) {
                        shortlist += entry
                        shortlist.sortByDescending { it.rank }
                        while (shortlist.size > PASS2_SHORTLIST_MAX) {
                            val evicted = shortlist.removeAt(shortlist.lastIndex)
                            val ef = evicted.localFile
                            if (ef != null && ef != bestLocalFile) {
                                cleanupFiles += ef
                            }
                        }
                    }

                    // Pass 1a: check persistent + in-memory visual cache first (0 disk/su I/O).
                    val uncached = ArrayList<HeaderCandidate>(MAX_BATCH_DECODE_CANDIDATES)
                    for (cand in ordered) {
                        val cacheKey = "${cand.path}|$bgKey"
                        val cached = synchronized(visualCacheLock) { visualCache[cacheKey] }
                        if (cached != null) {
                            if (!isAspectRatioCompatible(targetW, targetH, cached.width, cached.height)) continue
                            scoredCount++
                            val score = compareVisualFrames(targetSig, cached.frame0Sig)
                            if (isBetterScore(score, bestScore)) {
                                bestScore = score
                                bestPath = cand.path
                                bestExt = cached.resolvedExt
                            }
                            if (isStrongVisualMatch(score) && isBetterScore(score, bestStrongScore)) {
                                bestStrongScore = score
                                bestStrongPath = cand.path
                                bestStrongExt = cached.resolvedExt
                                bestLocalFile = null
                            }
                            if (isExactEarlyStopMatch(score)) {
                                break
                            }
                            if (cached.resolvedExt == "gif" && score.histSim >= PASS2_HIST_THRESHOLD) {
                                val rank = 0.5f * max(0f, score.ncc) + 0.5f * score.histSim
                                considerShortlist(ShortlistCandidate(cand, cached.resolvedExt, cached.width, cached.height, rank, null))
                            }
                        } else if (uncached.size < MAX_BATCH_DECODE_CANDIDATES) {
                            uncached += cand
                        }
                    }

                    // Pass 1b: progressive 128KB prefix streaming (newest 24 -> 36 -> 60 -> 80).
                    var hitExact = bestStrongScore?.let { isExactEarlyStopMatch(it) } == true
                    if (!hitExact && bestStrongScore == null && uncached.isNotEmpty() && !isAborted()) {
                        var offset = 0
                        for (chunkSize in PROGRESSIVE_CHUNK_SIZES) {
                            if (isAborted() || offset >= uncached.size) break
                            val end = minOf(offset + chunkSize, uncached.size)
                            val chunk = uncached.subList(offset, end)
                            offset = end
                            val streamResult = batchStreamAndScoreFrame0(
                                candidates = chunk,
                                probeDir = probeDir,
                                targetSig = targetSig,
                                targetW = targetW,
                                targetH = targetH,
                                targetBgColor = targetBgColor,
                                bgKey = bgKey,
                                initialBestScore = bestScore,
                                initialBestStrongScore = bestStrongScore,
                                shortlist = shortlist,
                                cleanupFiles = cleanupFiles,
                                isAborted = isAborted
                            )
                            scoredCount += streamResult.scoredCount
                            if (streamResult.addedToCache > 0) cacheDirty = true
                            if (streamResult.bestScore != null && isBetterScore(streamResult.bestScore, bestScore)) {
                                bestScore = streamResult.bestScore
                                bestPath = streamResult.bestPath
                                bestExt = streamResult.bestExt
                            }
                            if (streamResult.bestStrongScore != null && isBetterScore(streamResult.bestStrongScore, bestStrongScore)) {
                                bestLocalFile?.let { f -> if (shortlist.none { it.localFile == f }) cleanupFiles += f }
                                bestStrongScore = streamResult.bestStrongScore
                                bestStrongPath = streamResult.bestStrongPath
                                bestStrongExt = streamResult.bestStrongExt
                                bestLocalFile = streamResult.bestStrongFile
                            } else {
                                streamResult.bestStrongFile?.let { f -> if (shortlist.none { it.localFile == f }) cleanupFiles += f }
                            }
                            hitExact = bestStrongScore?.let { isExactEarlyStopMatch(it) } == true
                            if (bestStrongScore != null) break
                        }
                    }

                    // Pass 2: run Movie multi-frame check ONLY on top <= 5 palette-compatible GIFs.
                    if (!hitExact && bestStrongScore == null && shortlist.isNotEmpty() && !isAborted()) {
                        for (entry in shortlist.toList()) {
                            if (isAborted()) break
                            var activeFile = entry.localFile
                            if (activeFile == null || !activeFile.isFile) {
                                val fetched = File(probeDir, "p2_${System.nanoTime()}.bin")
                                cleanupFiles += fetched
                                if (!streamFileViaSu(entry.candidate.path, fetched, MAX_BATCH_FILE_BYTES, isAborted)) continue
                                activeFile = unmaskIfNeeded(fetched, probeDir, cleanupFiles) ?: continue
                            }
                            val frameScore = scoreMovieKeyframes(activeFile, targetSig, targetBgColor) ?: continue
                            if (isBetterScore(frameScore, bestScore)) {
                                bestScore = frameScore
                                bestPath = entry.candidate.path
                                bestExt = entry.resolvedExt
                            }
                            if (isStrongVisualMatch(frameScore) && isBetterScore(frameScore, bestStrongScore)) {
                                bestStrongScore = frameScore
                                bestStrongPath = entry.candidate.path
                                bestStrongExt = entry.resolvedExt
                                bestLocalFile = activeFile
                                if (isExactEarlyStopMatch(frameScore)) break
                            }
                        }
                    }

                    if (cacheDirty) {
                        persistVisualCacheSnapshot(context)
                        cacheDirty = false
                    }

                    if (isAborted()) return@withContext null

                    for (entry in shortlist) {
                        val f = entry.localFile
                        if (f != null && f != bestLocalFile) cleanupFiles += f
                    }

                    val logNcc = String.format(Locale.US, "%.3f", bestScore?.ncc ?: -1f)
                    val logDiff = String.format(Locale.US, "%.1f", bestScore?.meanRgbDiff ?: -1f)
                    if (bestStrongPath == null || bestStrongExt == null || bestStrongScore == null) {
                        DiagnosticLogger.i(
                            "QqCacheGif",
                            "pkg=$sourcePkg scanned=${scanned.size} ratioOk=${compatibleHeaders.size} scored=$scoredCount bestNcc=$logNcc rgbDiff=$logDiff match=none"
                        )
                        return@withContext null
                    }

                    val existingLocal = bestLocalFile
                    val winnerFile = if (existingLocal != null && existingLocal.isFile) {
                        cleanupFiles += existingLocal
                        existingLocal
                    } else {
                        val fetched = File(probeDir, "win_${System.nanoTime()}.bin")
                        cleanupFiles += fetched
                        if (!streamFileViaSu(bestStrongPath, fetched, MAX_FILE_BYTES, isAborted)) return@withContext null
                        unmaskIfNeeded(fetched, probeDir, cleanupFiles) ?: return@withContext null
                    }

                    if (!winnerFile.isFile || winnerFile.length() <= 0L) return@withContext null
                    val outDir = PortalBridgeProvider.captureDir(context)
                    PortalBridgeProvider.pruneOldCaptures(outDir)
                    val outFile = File(outDir, "qq_gif_${System.currentTimeMillis()}.$bestStrongExt")
                    winnerFile.copyTo(outFile, overwrite = true)
                    val winNcc = String.format(Locale.US, "%.3f", bestStrongScore.ncc)
                    val winDiff = String.format(Locale.US, "%.1f", bestStrongScore.meanRgbDiff)
                    DiagnosticLogger.i(
                        "QqCacheGif",
                        "pkg=$sourcePkg scanned=${scanned.size} ratioOk=${compatibleHeaders.size} scored=$scoredCount bestNcc=$winNcc rgbDiff=$winDiff match=$bestStrongExt bytes=${outFile.length()}"
                    )
                    if (outFile.isFile && outFile.length() > 0L) outFile else null
                } catch (t: Throwable) {
                    DiagnosticLogger.w("QqCacheGif", "pkg=$sourcePkg match error: ${t.message}")
                    null
                } finally {
                    for (f in cleanupFiles) {
                        runCatching { f.delete() }
                    }
                }
            } finally {
                if (cacheDirty) {
                    runCatching { persistVisualCacheSnapshot(context) }
                }
                cancelHandle?.dispose()
            }
        }
    }

    private data class TargetSignatureInfo(
        val width: Int,
        val height: Int,
        val bgColor: Int,
        val signature: VisualFrameSignature
    )

    private fun decodeTargetSignature(file: File): TargetSignatureInfo? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }
        val targetW = bounds.outWidth
        val targetH = bounds.outHeight
        if (targetW <= 0 || targetH <= 0) return null
        var sample = 1
        val maxDim = max(targetW, targetH)
        while (maxDim / sample > 64) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
            ?: return null
        return try {
            val w = decoded.width
            val h = decoded.height
            val fullPixels = IntArray(w * h)
            decoded.getPixels(fullPixels, 0, w, 0, 0, w, h)
            val bgColor = inferCornerBackgroundColor(fullPixels, w, h)
            val sig = renderBitmapToSignature16x16(decoded, bgColor) ?: return null
            TargetSignatureInfo(targetW, targetH, bgColor, sig)
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    private fun renderBitmapToSignature16x16(src: Bitmap, bgColor: Int): VisualFrameSignature? {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
        val scratch = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        return try {
            scratch.eraseColor(bgColor)
            val canvas = Canvas(scratch)
            canvas.drawBitmap(src, null, Rect(0, 0, 16, 16), null)
            val px = IntArray(256)
            scratch.getPixels(px, 0, 16, 0, 0, 16, 16)
            computeVisualSignatureFromPixels(px)
        } finally {
            if (!scratch.isRecycled) scratch.recycle()
        }
    }

    private fun decodeFrame0Signature(
        file: File,
        ext: String,
        bgColor: Int
    ): Pair<Pair<Int, Int>, VisualFrameSignature>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }
        val origW = bounds.outWidth
        val origH = bounds.outHeight
        if (origW > 0 && origH > 0) {
            var sample = 1
            val maxDim = max(origW, origH)
            while (maxDim / sample > 64) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
            if (bmp != null) {
                try {
                    val sig = renderBitmapToSignature16x16(bmp, bgColor) ?: return null
                    return (origW to origH) to sig
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
        }
        if ((ext == "webp" || ext == "apng") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return runCatching {
                val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))
                val iw = drawable.intrinsicWidth.takeIf { it > 0 } ?: 64
                val ih = drawable.intrinsicHeight.takeIf { it > 0 } ?: 64
                val scratch = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                try {
                    scratch.eraseColor(bgColor)
                    val canvas = Canvas(scratch)
                    drawable.setBounds(0, 0, 16, 16)
                    drawable.draw(canvas)
                    val px = IntArray(256)
                    scratch.getPixels(px, 0, 16, 0, 0, 16, 16)
                    (iw to ih) to computeVisualSignatureFromPixels(px)
                } finally {
                    if (!scratch.isRecycled) scratch.recycle()
                }
            }.getOrNull()
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun scoreMovieKeyframes(
        file: File,
        targetSig: VisualFrameSignature,
        bgColor: Int
    ): FrameMatchScore? {
        return runCatching {
            val movie = Movie.decodeFile(file.absolutePath) ?: return@runCatching null
            val durMs = movie.duration()
            val mw = movie.width()
            val mh = movie.height()
            if (durMs <= 0 || mw <= 0 || mh <= 0) return@runCatching null
            val scratch = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(scratch)
            val sx = 32f / mw.toFloat()
            val sy = 32f / mh.toFloat()
            var best: FrameMatchScore? = null
            try {
                for (pct in intArrayOf(20, 45, 70)) {
                    val tMs = ((durMs.toLong() * pct) / 100L).toInt().coerceIn(0, max(0, durMs - 1))
                    movie.setTime(tMs)
                    scratch.eraseColor(bgColor)
                    canvas.save()
                    canvas.scale(sx, sy)
                    movie.draw(canvas, 0f, 0f)
                    canvas.restore()
                    val sig = renderBitmapToSignature16x16(scratch, bgColor) ?: continue
                    val score = compareVisualFrames(targetSig, sig)
                    if (isBetterScore(score, best)) {
                        best = score
                    }
                    if (isExactEarlyStopMatch(score)) break
                }
            } finally {
                if (!scratch.isRecycled) scratch.recycle()
            }
            best
        }.getOrNull()
    }

    private fun unmaskIfNeeded(file: File, probeDir: File, cleanupFiles: MutableSet<File>): File? {
        val head = readHeaderBytes(file, 512)
        if (detectAnimatedHeaderExt(head) != null) return file
        if (!isXorMaskedGifHeader(head)) return null
        val decodedBytes = runCatching { decodeQqMarketFaceHeader(file.readBytes()) }.getOrNull()
            ?: return null
        val decFile = File(probeDir, "dec_${System.nanoTime()}.gif")
        cleanupFiles += decFile
        FileOutputStream(decFile).use { it.write(decodedBytes) }
        return decFile
    }

    private data class BatchFrame0Result(
        val scoredCount: Int,
        val addedToCache: Int,
        val bestScore: FrameMatchScore?,
        val bestPath: String?,
        val bestExt: String?,
        val bestStrongScore: FrameMatchScore?,
        val bestStrongPath: String?,
        val bestStrongExt: String?,
        val bestStrongFile: File?
    )

    private fun batchStreamAndScoreFrame0(
        candidates: List<HeaderCandidate>,
        probeDir: File,
        targetSig: VisualFrameSignature,
        targetW: Int,
        targetH: Int,
        targetBgColor: Int,
        bgKey: Int,
        initialBestScore: FrameMatchScore?,
        initialBestStrongScore: FrameMatchScore?,
        shortlist: MutableList<ShortlistCandidate>,
        cleanupFiles: MutableSet<File>,
        isAborted: () -> Boolean
    ): BatchFrame0Result {
        val streamScript = buildString {
            append("i=0; ")
            append("while IFS= read -r p; do ")
            append("if [ -f \"\$p\" ] && [ -r \"\$p\" ]; then ")
            append("sz=\$(stat -c '%s' \"\$p\" 2>/dev/null); ")
            append("if [ -n \"\$sz\" ] && [ \"\$sz\" -ge $MIN_FILE_BYTES ] && [ \"\$sz\" -le $MAX_BATCH_FILE_BYTES ]; then ")
            append("if [ \"\$sz\" -le $MAX_FRAME0_PREFIX_BYTES ]; then ")
            append("printf '===%d %s %s\\n' \"\$i\" \"\$sz\" \"\$sz\"; ")
            append("cat \"\$p\" 2>/dev/null; ")
            append("else ")
            append("printf '===%d %s $MAX_FRAME0_PREFIX_BYTES\\n' \"\$i\" \"\$sz\"; ")
            append("head -c $MAX_FRAME0_PREFIX_BYTES \"\$p\" 2>/dev/null; ")
            append("fi; ")
            append("fi; ")
            append("fi; ")
            append("i=\$((i+1)); ")
            append("done")
        }
        val stdinText = candidates.joinToString("\n", postfix = "\n") { it.path }
        var process: Process? = null
        var bestScore = initialBestScore
        var bestPath: String? = null
        var bestExt: String? = null
        var bestStrongScore = initialBestStrongScore
        var bestStrongPath: String? = null
        var bestStrongExt: String? = null
        var bestStrongFile: File? = null
        var scored = 0
        var added = 0

        try {
            if (isAborted()) return BatchFrame0Result(0, 0, bestScore, null, null, bestStrongScore, null, null, null)
            val proc = ProcessBuilder("su", "-c", streamScript)
                .redirectErrorStream(false)
                .start()
            process = proc
            globalActiveProcess.set(proc)
            if (isAborted()) {
                runCatching { proc.destroyForcibly() }
                return BatchFrame0Result(0, 0, bestScore, null, null, bestStrongScore, null, null, null)
            }
            val timedOut = AtomicBoolean(false)
            val killTask = watchdogExecutor.schedule({
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }, BATCH_STREAM_TIMEOUT_SEC, TimeUnit.SECONDS)
            try {
                val writerThread = Thread {
                    runCatching {
                        proc.outputStream.use { os ->
                            os.write(stdinText.toByteArray(Charsets.UTF_8))
                            os.flush()
                        }
                    }
                }.apply { isDaemon = true; start() }

                val bis = BufferedInputStream(proc.inputStream, 16 * 1024)
                val copyBuf = ByteArray(16 * 1024)
                while (!timedOut.get() && !isAborted()) {
                    val headerLine = readAsciiLine(bis) ?: break
                    if (!headerLine.startsWith("===")) continue
                    val parts = headerLine.substring(3).trim().split(' ')
                    if (parts.size < 3) continue
                    val idx = parts[0].toIntOrNull() ?: continue
                    val origSize = parts[1].toLongOrNull() ?: continue
                    val readSize = parts[2].toLongOrNull() ?: continue
                    if (readSize < MIN_FILE_BYTES || readSize > MAX_FRAME0_PREFIX_BYTES) break
                    val isCompleteFile = readSize == origSize

                    val rawScratch = File(probeDir, "b_${idx}_${System.nanoTime()}.bin")
                    val copiedOk = copyExactBytes(bis, rawScratch, readSize, copyBuf, timedOut, isAborted)
                    if (!copiedOk) {
                        runCatching { rawScratch.delete() }
                        break
                    }
                    val cand = candidates.getOrNull(idx)
                    if (cand == null) {
                        runCatching { rawScratch.delete() }
                        continue
                    }

                    val head = readHeaderBytes(rawScratch, 512)
                    var ext = detectAnimatedHeaderExt(head)
                    var activeFile = rawScratch
                    if (ext == null && isXorMaskedGifHeader(head)) {
                        val decodedBytes = runCatching { decodeQqMarketFaceHeader(rawScratch.readBytes()) }.getOrNull()
                        if (decodedBytes != null) {
                            val decodedFile = File(probeDir, "b_dec_${idx}_${System.nanoTime()}.gif")
                            FileOutputStream(decodedFile).use { it.write(decodedBytes) }
                            runCatching { rawScratch.delete() }
                            activeFile = decodedFile
                            ext = "gif"
                        }
                    }
                    if (ext == null) {
                        runCatching { activeFile.delete() }
                        continue
                    }
                    if (ext == "apng" && directoryBucket(cand.path) == "diskcache" && origSize < MIN_DISKCACHE_APNG_BYTES) {
                        runCatching { activeFile.delete() }
                        continue
                    }

                    val decoded = decodeFrame0Signature(activeFile, ext, targetBgColor)
                    if (decoded == null) {
                        runCatching { activeFile.delete() }
                        continue
                    }
                    val (dims, sig) = decoded
                    val (w, h) = dims
                    synchronized(visualCacheLock) {
                        visualCache["${cand.path}|$bgKey"] = CachedVisualEntry(ext, w, h, sig)
                    }
                    added++
                    if (!isAspectRatioCompatible(targetW, targetH, w, h)) {
                        runCatching { activeFile.delete() }
                        continue
                    }

                    scored++
                    val score = compareVisualFrames(targetSig, sig)
                    var kept = false
                    if (isBetterScore(score, bestScore)) {
                        bestScore = score
                        bestPath = cand.path
                        bestExt = ext
                    }
                    if (isStrongVisualMatch(score) && isBetterScore(score, bestStrongScore)) {
                        bestStrongFile?.let { prev ->
                            if (shortlist.none { it.localFile == prev }) {
                                runCatching { prev.delete() }
                            }
                        }
                        bestStrongScore = score
                        bestStrongPath = cand.path
                        bestStrongExt = ext
                        bestStrongFile = if (isCompleteFile) activeFile else null
                        if (isCompleteFile) kept = true
                        if (isExactEarlyStopMatch(score)) {
                            runCatching { proc.destroyForcibly() }
                            break
                        }
                    }
                    if (ext == "gif" && score.histSim >= PASS2_HIST_THRESHOLD) {
                        val rank = 0.5f * max(0f, score.ncc) + 0.5f * score.histSim
                        val qualifies = shortlist.size < PASS2_SHORTLIST_MAX ||
                            rank > shortlist.minOf { it.rank }
                        if (qualifies) {
                            val shortlistLocal = if (isCompleteFile) activeFile else null
                            shortlist += ShortlistCandidate(cand, ext, w, h, rank, shortlistLocal)
                            shortlist.sortByDescending { it.rank }
                            if (shortlistLocal != null) kept = true
                            while (shortlist.size > PASS2_SHORTLIST_MAX) {
                                val evicted = shortlist.removeAt(shortlist.lastIndex)
                                val ef = evicted.localFile
                                if (ef != null && ef != bestStrongFile) {
                                    cleanupFiles += ef
                                }
                            }
                        }
                    }
                    if (!kept) {
                        runCatching { activeFile.delete() }
                    }
                }
                runCatching { writerThread.join(150) }
            } finally {
                killTask.cancel(false)
            }
        } catch (_: Throwable) {
            // Return best candidate found so far.
        } finally {
            globalActiveProcess.compareAndSet(process, null)
            runCatching { process?.destroyForcibly() }
        }
        return BatchFrame0Result(
            scoredCount = scored,
            addedToCache = added,
            bestScore = bestScore,
            bestPath = bestPath,
            bestExt = bestExt,
            bestStrongScore = bestStrongScore,
            bestStrongPath = bestStrongPath,
            bestStrongExt = bestStrongExt,
            bestStrongFile = bestStrongFile
        )
    }

    private fun scanAnimatedHeadersCached(
        pkg: String,
        isAborted: () -> Boolean
    ): List<HeaderCandidate> {
        val now = SystemClock.uptimeMillis()
        synchronized(scanCacheLock) {
            if (cachedScanPkg == pkg &&
                cachedScanHeaders.isNotEmpty() &&
                (now - cachedScanAtMs) in 0L..SCAN_CACHE_TTL_MS
            ) {
                return cachedScanHeaders
            }
        }
        val scanned = scanAnimatedHeadersViaSu(pkg, isAborted)
        synchronized(scanCacheLock) {
            if (scanned.isNotEmpty()) {
                cachedScanPkg = pkg
                cachedScanAtMs = SystemClock.uptimeMillis()
                cachedScanHeaders = scanned
            }
        }
        return scanned
    }

    private fun scanAnimatedHeadersViaSu(
        pkg: String,
        isAborted: () -> Boolean
    ): List<HeaderCandidate> {
        val allowedPrefixes = listOf(
            "/data/media/0/Android/data/$pkg/",
            "/sdcard/Android/data/$pkg/",
            "/data/user/0/$pkg/"
        )
        val scanScript = buildString {
            append("ext=/data/media/0/Android/data/$pkg/Tencent; ")
            append("[ -d \"\$ext\" ] || ext=/sdcard/Android/data/$pkg/Tencent; ")
            append("intl=/data/user/0/$pkg; ")
            append("scan_all() { ")
            append("set -- \"\$@\" __END__; ")
            append("while [ \"\$1\" != \"__END__\" ]; do ")
            append("d=\$1; shift; ")
            append("[ -d \"\$d\" ] && set -- \"\$@\" \"\$d\"; ")
            append("done; ")
            append("shift; ")
            append("[ \"\$#\" -gt 0 ] || return 0; ")
            append("find \"\$@\" -maxdepth 6 -type f -size +511c -size -6M ")
            append("! -name '*.h264' ! -name '*.mp4' ! -name '*.m4a' ! -name '*.amr' ! -name '*.silk' ")
            append("! -name '*.log' ! -name '*.crc' ! -name '*_thu.png' ! -name '*_aio.png' ")
            append("! -path '*/pngframe/*' ! -path '*/sbig/*' ! -path '*/mmkv/*' ")
            append("-exec stat -c '%Y %n' {} + 2>/dev/null ")
            append("| sort -rn | cut -d' ' -f2- | tr '\\n' '\\0' ")
            append("| xargs -0 head -v -c $HEADER_PROBE_BYTES 2>/dev/null; ")
            append("}; ")
            append("scan_all ")
            append("\$ext/MobileQQ/hotpic ")
            append("\$ext/MobileQQ/chatpic/chatraw ")
            append("\$ext/MobileQQ/chatpic/chatimg ")
            append("\$ext/MobileQQ/.emotionsm ")
            append("\$ext/MobileQQ/.sticker_recommended_pics ")
            append("\$ext/QQ_Favorite ")
            append("\$ext/MobileQQ/QQ_Favorite ")
            append("\$ext/MobileQQ/keyword_emotion ")
            append("\$ext/MobileQQ/emoji ")
            append("\$ext/QQfile_recv/nt_data/nt_qq_*/Emoji ")
            append("\$ext/QQfile_recv/nt_data/nt_qq_*/Pic ")
            append("\$ext/QQfile_recv/nt_qq_*/Emoji ")
            append("\$ext/QQfile_recv/nt_qq_*/Pic ")
            append("\$ext/MobileQQ/*/nt_qq/nt_data/Emoji ")
            append("\$ext/MobileQQ/*/nt_qq/nt_data/Pic ")
            append("\$ext/MobileQQ/nt_qq/nt_data/Emoji ")
            append("\$ext/MobileQQ/nt_qq/nt_data/Pic ")
            append("\$ext/MobileQQ/diskcache ")
            append("\$intl/files/QQEmoticon ")
            append("\$intl/files/nt_qq ")
            append("\$intl/cache/image_manager_disk_cache")
        }
        val raw = runSuReadBytes(scanScript, SCAN_TIMEOUT_SEC, MAX_HEAD_OUTPUT_BYTES, isAborted)
            ?: return emptyList()
        return parseHeadOutput(raw, allowedPrefixes, HEADER_PROBE_BYTES)
    }

    private fun isXorMaskedGifHeader(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x47.toByte() &&
            bytes[1] == 0x48.toByte() &&
            bytes[2] == 0x46.toByte() &&
            bytes[3] == 0x39.toByte()

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(64)
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (b == '\n'.code) return sb.toString()
            if (sb.length < 128) sb.append(b.toChar())
        }
    }

    private fun copyExactBytes(
        input: InputStream,
        dest: File,
        expectedSize: Long,
        buf: ByteArray,
        timedOut: AtomicBoolean,
        isAborted: () -> Boolean
    ): Boolean {
        var remaining = expectedSize
        FileOutputStream(dest).use { fos ->
            while (remaining > 0L && !timedOut.get() && !isAborted()) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) return false
                fos.write(buf, 0, n)
                remaining -= n
            }
        }
        return remaining == 0L && !timedOut.get() && !isAborted()
    }

    private fun streamFileViaSu(
        remotePath: String,
        dest: File,
        maxBytes: Long,
        isAborted: () -> Boolean
    ): Boolean {
        if (isAborted()) return false
        val escaped = remotePath.replace("'", "'\\''")
        var process: Process? = null
        return try {
            val proc = ProcessBuilder("su", "-c", "cat '$escaped'")
                .redirectErrorStream(false)
                .start()
            process = proc
            globalActiveProcess.set(proc)
            if (isAborted()) {
                runCatching { proc.destroyForcibly() }
                return false
            }
            val timedOut = AtomicBoolean(false)
            val killTask = watchdogExecutor.schedule({
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }, READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            try {
                var total = 0L
                val buf = ByteArray(16 * 1024)
                FileOutputStream(dest).use { fos ->
                    proc.inputStream.use { input ->
                        while (!timedOut.get() && !isAborted()) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) return false
                            fos.write(buf, 0, n)
                        }
                    }
                }
                val finished = proc.waitFor(500, TimeUnit.MILLISECONDS)
                !timedOut.get() && !isAborted() && finished && proc.exitValue() == 0 && total > 0L
            } finally {
                killTask.cancel(false)
            }
        } catch (_: Throwable) {
            false
        } finally {
            globalActiveProcess.compareAndSet(process, null)
            runCatching { process?.destroyForcibly() }
        }
    }

    private fun runSuReadBytes(
        cmd: String,
        timeoutSec: Long,
        maxBytes: Int,
        isAborted: () -> Boolean
    ): ByteArray? {
        if (isAborted()) return null
        var process: Process? = null
        return try {
            val proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(false)
                .start()
            process = proc
            globalActiveProcess.set(proc)
            if (isAborted()) {
                runCatching { proc.destroyForcibly() }
                return null
            }
            val timedOut = AtomicBoolean(false)
            val killTask = watchdogExecutor.schedule({
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }, timeoutSec, TimeUnit.SECONDS)
            try {
                runCatching { proc.outputStream.close() }
                val out = readBounded(proc.inputStream, maxBytes)
                val finished = proc.waitFor(500, TimeUnit.MILLISECONDS)
                if (timedOut.get() || isAborted() || !finished) return null
                out
            } finally {
                killTask.cancel(false)
            }
        } catch (_: Throwable) {
            null
        } finally {
            globalActiveProcess.compareAndSet(process, null)
            runCatching { process?.destroyForcibly() }
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            val rem = maxBytes - total
            if (rem <= 0) break
            val count = minOf(n, rem)
            out.write(buf, 0, count)
            total += count
        }
        return out.toByteArray()
    }

    private fun readHeaderBytes(file: File, maxBytes: Int): ByteArray {
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(maxBytes)
                val n = input.read(buf)
                if (n <= 0) ByteArray(0) else buf.copyOf(n)
            }
        }.getOrDefault(ByteArray(0))
    }

    private fun u16le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u24le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16)

    private fun u32be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int, limit: Int): Int {
        if (needle.isEmpty()) return from
        val last = limit - needle.size
        if (from > last) return -1
        outer@ for (i in from..last) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun isPngSignature(bytes: ByteArray): Boolean =
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()

    private fun matchesAscii4(bytes: ByteArray, offset: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean =
        offset >= 0 && offset + 4 <= bytes.size &&
            bytes[offset] == c0.code.toByte() &&
            bytes[offset + 1] == c1.code.toByte() &&
            bytes[offset + 2] == c2.code.toByte() &&
            bytes[offset + 3] == c3.code.toByte()

    private fun containsAscii(bytes: ByteArray, limit: Int, needle: String): Boolean {
        val target = needle.toByteArray(Charsets.US_ASCII)
        if (target.isEmpty() || limit < target.size) return false
        outer@ for (i in 0..(limit - target.size)) {
            for (j in target.indices) {
                if (bytes[i + j] != target[j]) continue@outer
            }
            return true
        }
        return false
    }
}
