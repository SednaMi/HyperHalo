package com.hyperhalo.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.os.Build
import kotlinx.coroutines.Dispatchers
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

/**
 * Zero-hook, out-of-process animated media matcher for QQ/TIM external caches.
 * Scans animated candidates in one single `find -exec head -v -c 64 {} +` pass,
 * filters by header aspect ratio, interleaves directory buckets, caches dHashes in memory,
 * and batch-streams uncached candidates in one `su` call.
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

    private data class CachedSignature(
        val resolvedExt: String,
        val width: Int,
        val height: Int,
        val dHashes: List<Long>
    )

    const val MAX_CACHE_MATCH_HAMMING = 15
    private const val EARLY_STOP_HAMMING = 5
    private const val MAX_BATCH_DECODE_CANDIDATES = 80
    private const val HEADER_PROBE_BYTES = 64
    private const val MIN_FILE_BYTES = 512L
    private const val MAX_FILE_BYTES = 12 * 1024 * 1024L
    private const val SCAN_TIMEOUT_SEC = 6L
    private const val BATCH_STREAM_TIMEOUT_SEC = 8L
    private const val READ_TIMEOUT_SEC = 4L
    private const val DHASH_CACHE_MAX_ENTRIES = 512
    private const val MAX_HEAD_OUTPUT_BYTES = 2 * 1024 * 1024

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

    private val dHashCacheLock = Any()
    private val dHashCache = object : LinkedHashMap<String, CachedSignature>(
        DHASH_CACHE_MAX_ENTRIES,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSignature>?): Boolean =
            size > DHASH_CACHE_MAX_ENTRIES
    }

    private val watchdogExecutor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "HyperHalo-QqCacheWatchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    internal fun isQqFamilyPackage(pkg: String): Boolean =
        pkg == "com.tencent.mobileqq" || pkg == "com.tencent.tim"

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
            var dataStart = sIdx + HEAD_SUFFIX.size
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
    ): File? = withContext(Dispatchers.IO) {
        if (!isQqFamilyPackage(sourcePkg) || !SAFE_PKG_REGEX.matches(sourcePkg)) return@withContext null
        if (!capturedStaticFile.isFile || capturedStaticFile.length() <= 0L) return@withContext null

        val targetBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(capturedStaticFile.absolutePath, targetBounds) }
        val targetW = targetBounds.outWidth
        val targetH = targetBounds.outHeight
        if (targetW <= 0 || targetH <= 0) return@withContext null

        val targetDHash = ImageDeduplicator.computeDHash(capturedStaticFile) ?: return@withContext null

        val scanned = scanAnimatedHeadersViaSu(sourcePkg)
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

        val ordered = interleaveByDirectoryBucket(compatibleHeaders, MAX_BATCH_DECODE_CANDIDATES * 2)
        val probeDir = File(context.cacheDir, "qq_gif_probe").apply { mkdirs() }
        val scratchToDelete = ArrayList<File>()
        try {
            var bestWinner: CandidateInfo? = null
            var bestDist = Int.MAX_VALUE
            var bestExt: String? = null
            var bestLocalFile: File? = null
            var scoredCount = 0

            val uncached = ArrayList<HeaderCandidate>(MAX_BATCH_DECODE_CANDIDATES)
            for (cand in ordered) {
                val cached = synchronized(dHashCacheLock) { dHashCache[cand.path] }
                if (cached != null) {
                    if (!isAspectRatioCompatible(targetW, targetH, cached.width, cached.height)) continue
                    scoredCount++
                    val dist = cached.dHashes.minOf { ImageDeduplicator.hammingDistance(targetDHash, it) }
                    if (dist < bestDist) {
                        bestDist = dist
                        bestWinner = CandidateInfo(cand.path, cached.width, cached.height, cached.dHashes.first(), 0L, cached.dHashes)
                        bestExt = cached.resolvedExt
                        bestLocalFile = null
                    }
                } else if (uncached.size < MAX_BATCH_DECODE_CANDIDATES) {
                    uncached += cand
                }
            }

            // Stream uncached candidates in one single su call unless LRU cache already hit strongly.
            if (bestDist > EARLY_STOP_HAMMING && uncached.isNotEmpty()) {
                val streamResult = batchStreamAndScore(
                    candidates = uncached,
                    probeDir = probeDir,
                    targetDHash = targetDHash,
                    targetW = targetW,
                    targetH = targetH,
                    currentBestDist = bestDist,
                    scratchToDelete = scratchToDelete
                )
                scoredCount += streamResult.scoredCount
                if (streamResult.bestDist < bestDist && streamResult.bestCandidate != null) {
                    bestDist = streamResult.bestDist
                    bestWinner = streamResult.bestCandidate
                    bestExt = streamResult.bestExt
                    bestLocalFile = streamResult.bestFile
                } else {
                    streamResult.bestFile?.let { scratchToDelete += it }
                }
            }

            if (bestWinner == null || bestDist > MAX_CACHE_MATCH_HAMMING || bestExt == null) {
                DiagnosticLogger.i(
                    "QqCacheGif",
                    "pkg=$sourcePkg scanned=${scanned.size} ratioOk=${compatibleHeaders.size} scored=$scoredCount bestDist=${if (bestDist == Int.MAX_VALUE) -1 else bestDist} match=none"
                )
                return@withContext null
            }

            val winnerFile = bestLocalFile ?: run {
                val fetched = File(probeDir, "win_${System.nanoTime()}.bin")
                scratchToDelete += fetched
                if (!streamFileViaSu(bestWinner.path, fetched, MAX_FILE_BYTES)) return@withContext null
                val head = readHeaderBytes(fetched, 512)
                if (detectAnimatedHeaderExt(head) == null && isXorMaskedGifHeader(head)) {
                    val decoded = runCatching { decodeQqMarketFaceHeader(fetched.readBytes()) }.getOrNull()
                        ?: return@withContext null
                    val decFile = File(probeDir, "win_dec_${System.nanoTime()}.gif")
                    scratchToDelete += decFile
                    FileOutputStream(decFile).use { it.write(decoded) }
                    decFile
                } else {
                    fetched
                }
            }

            if (!winnerFile.isFile || winnerFile.length() <= 0L) return@withContext null
            val outDir = PortalBridgeProvider.captureDir(context)
            PortalBridgeProvider.pruneOldCaptures(outDir)
            val outFile = File(outDir, "qq_gif_${System.currentTimeMillis()}.$bestExt")
            winnerFile.copyTo(outFile, overwrite = true)
            DiagnosticLogger.i(
                "QqCacheGif",
                "pkg=$sourcePkg scanned=${scanned.size} ratioOk=${compatibleHeaders.size} scored=$scoredCount bestDist=$bestDist match=$bestExt bytes=${outFile.length()}"
            )
            if (outFile.isFile && outFile.length() > 0L) outFile else null
        } catch (t: Throwable) {
            DiagnosticLogger.w("QqCacheGif", "pkg=$sourcePkg match error: ${t.message}")
            null
        } finally {
            for (f in scratchToDelete) {
                runCatching { f.delete() }
            }
        }
    }

    private data class BatchScoreResult(
        val scoredCount: Int,
        val bestDist: Int,
        val bestCandidate: CandidateInfo?,
        val bestExt: String?,
        val bestFile: File?
    )

    private fun batchStreamAndScore(
        candidates: List<HeaderCandidate>,
        probeDir: File,
        targetDHash: Long,
        targetW: Int,
        targetH: Int,
        currentBestDist: Int,
        scratchToDelete: MutableList<File>
    ): BatchScoreResult {
        val streamScript = buildString {
            append("i=0; ")
            append("while IFS= read -r p; do ")
            append("if [ -f \"\$p\" ] && [ -r \"\$p\" ]; then ")
            append("sz=\$(stat -c '%s' \"\$p\" 2>/dev/null); ")
            append("if [ -n \"\$sz\" ] && [ \"\$sz\" -ge $MIN_FILE_BYTES ] && [ \"\$sz\" -le $MAX_FILE_BYTES ]; then ")
            append("printf '===%d %s\\n' \"\$i\" \"\$sz\"; ")
            append("cat \"\$p\" 2>/dev/null; ")
            append("fi; ")
            append("fi; ")
            append("i=\$((i+1)); ")
            append("done")
        }
        val stdinText = candidates.joinToString("\n", postfix = "\n") { it.path }
        var process: Process? = null
        var bestDist = currentBestDist
        var bestCandidate: CandidateInfo? = null
        var bestExt: String? = null
        var bestFile: File? = null
        var scored = 0
        try {
            val proc = ProcessBuilder("su", "-c", streamScript)
                .redirectErrorStream(false)
                .start()
            process = proc
            val timedOut = AtomicBoolean(false)
            val killTask = watchdogExecutor.schedule({
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }, BATCH_STREAM_TIMEOUT_SEC, TimeUnit.SECONDS)
            try {
                // Feed paths on stdin in a daemon writer or synchronously (80 paths < 16KB pipe buffer).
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
                while (!timedOut.get()) {
                    val headerLine = readAsciiLine(bis) ?: break
                    if (!headerLine.startsWith("===")) continue
                    val spaceIdx = headerLine.indexOf(' ', 3)
                    if (spaceIdx <= 3) continue
                    val idx = headerLine.substring(3, spaceIdx).toIntOrNull() ?: continue
                    val expectedSize = headerLine.substring(spaceIdx + 1).trim().toLongOrNull() ?: continue
                    if (expectedSize < MIN_FILE_BYTES || expectedSize > MAX_FILE_BYTES) break

                    val rawScratch = File(probeDir, "batch_${idx}_${System.nanoTime()}.bin")
                    val copiedOk = copyExactBytes(bis, rawScratch, expectedSize, copyBuf, timedOut)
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
                            val decodedFile = File(probeDir, "batch_dec_${idx}_${System.nanoTime()}.gif")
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

                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    runCatching { BitmapFactory.decodeFile(activeFile.absolutePath, bounds) }
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                        runCatching { activeFile.delete() }
                        continue
                    }
                    val dHashes = computeCandidateDHashes(activeFile, ext)
                    if (dHashes.isEmpty()) {
                        runCatching { activeFile.delete() }
                        continue
                    }
                    synchronized(dHashCacheLock) {
                        dHashCache[cand.path] = CachedSignature(ext, bounds.outWidth, bounds.outHeight, dHashes)
                    }
                    if (!isAspectRatioCompatible(targetW, targetH, bounds.outWidth, bounds.outHeight)) {
                        runCatching { activeFile.delete() }
                        continue
                    }
                    scored++
                    val dist = dHashes.minOf { ImageDeduplicator.hammingDistance(targetDHash, it) }
                    if (dist < bestDist) {
                        bestFile?.let { scratchToDelete += it }
                        bestDist = dist
                        bestCandidate = CandidateInfo(cand.path, bounds.outWidth, bounds.outHeight, dHashes.first(), 0L, dHashes)
                        bestExt = ext
                        bestFile = activeFile
                        if (dist <= EARLY_STOP_HAMMING) {
                            runCatching { proc.destroyForcibly() }
                            break
                        }
                    } else {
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
            runCatching { process?.destroyForcibly() }
        }
        return BatchScoreResult(scored, bestDist, bestCandidate, bestExt, bestFile)
    }

    private fun scanAnimatedHeadersViaSu(pkg: String): List<HeaderCandidate> {
        val allowedPrefixes = listOf(
            "/data/media/0/Android/data/$pkg/",
            "/sdcard/Android/data/$pkg/",
            "/data/user/0/$pkg/"
        )
        val scanScript = buildString {
            append("ext=/data/media/0/Android/data/$pkg/Tencent; ")
            append("[ -d \"\$ext\" ] || ext=/sdcard/Android/data/$pkg/Tencent; ")
            append("extf=/data/media/0/Android/data/$pkg/files; ")
            append("[ -d \"\$extf\" ] || extf=/sdcard/Android/data/$pkg/files; ")
            append("intl=/data/user/0/$pkg; ")
            append("scan_dirs() { ")
            append("set -- \"\$@\" __END__; ")
            append("while [ \"\$1\" != \"__END__\" ]; do ")
            append("d=\$1; shift; ")
            append("[ -d \"\$d\" ] && set -- \"\$@\" \"\$d\"; ")
            append("done; ")
            append("shift; ")
            append("[ \"\$#\" -gt 0 ] || return 0; ")
            append("find \"\$@\" -maxdepth 6 -type f -size +511c -size -12M ")
            append("! -name '*.h264' ! -name '*.mp4' ! -name '*.m4a' ! -name '*.amr' ! -name '*.silk' ")
            append("! -name '*.log' ! -name '*.crc' ! -name '*_thu.png' ! -name '*_aio.png' ")
            append("! -path '*/pngframe/*' ! -path '*/sbig/*' ! -path '*/mmkv/*' ")
            append("-exec head -v -c $HEADER_PROBE_BYTES {} + 2>/dev/null; ")
            append("}; ")
            append("scan_dirs ")
            append("\$ext/QQ_Favorite ")
            append("\$ext/MobileQQ/QQ_Favorite ")
            append("\$ext/MobileQQ/.sticker_recommended_pics ")
            append("\$ext/MobileQQ/.emotionsm ")
            append("\$ext/MobileQQ/hotpic ")
            append("\$ext/MobileQQ/keyword_emotion ")
            append("\$ext/MobileQQ/emoji ")
            append("\$ext/MobileQQ/chatpic ")
            append("\$ext/MobileQQ/diskcache ")
            append("\$ext/QQfile_recv/nt_data/nt_qq_*/Emoji ")
            append("\$ext/QQfile_recv/nt_data/nt_qq_*/Pic ")
            append("\$ext/QQfile_recv/nt_qq_*/Emoji ")
            append("\$ext/QQfile_recv/nt_qq_*/Pic ")
            append("\$ext/MobileQQ/*/nt_qq/nt_data/Emoji ")
            append("\$ext/MobileQQ/*/nt_qq/nt_data/Pic ")
            append("\$ext/MobileQQ/nt_qq/nt_data/Emoji ")
            append("\$ext/MobileQQ/nt_qq/nt_data/Pic ")
            append("\$intl/files/QQEmoticon ")
            append("\$intl/files/nt_qq ")
            append("\$intl/cache/image_manager_disk_cache")
        }
        val raw = runSuReadBytes(scanScript, SCAN_TIMEOUT_SEC, MAX_HEAD_OUTPUT_BYTES) ?: return emptyList()
        return parseHeadOutput(raw, allowedPrefixes, HEADER_PROBE_BYTES)
    }

    private fun isXorMaskedGifHeader(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x47.toByte() &&
            bytes[1] == 0x48.toByte() &&
            bytes[2] == 0x46.toByte() &&
            bytes[3] == 0x39.toByte()

    private fun addCompositedDHashes(src: Bitmap, out: MutableList<Long>) {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return
        val scale = minOf(1f, 96f / max(src.width, src.height).toFloat())
        val bw = (src.width * scale).toInt().coerceIn(9, 96)
        val bh = (src.height * scale).toInt().coerceIn(8, 96)
        val scratch = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(scratch)
        val dstRect = android.graphics.Rect(0, 0, bw, bh)
        try {
            for (bg in intArrayOf(Color.WHITE, Color.BLACK)) {
                scratch.eraseColor(bg)
                canvas.drawBitmap(src, null, dstRect, null)
                ImageDeduplicator.computeDHash(scratch)?.let { out += it }
            }
        } finally {
            if (!scratch.isRecycled) scratch.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun computeCandidateDHashes(file: File, ext: String): List<Long> {
        val out = ArrayList<Long>(10)
        ImageDeduplicator.computeDHash(file)?.let { out += it }
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            if (maxDim > 0) {
                var sample = 1
                while (maxDim / sample > 144) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
                if (bmp != null) {
                    try {
                        addCompositedDHashes(bmp, out)
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }
            }
        }
        if (ext == "gif") {
            runCatching {
                val movie = Movie.decodeFile(file.absolutePath) ?: return@runCatching
                val durMs = movie.duration()
                val mw = movie.width()
                val mh = movie.height()
                if (durMs <= 0 || mw <= 0 || mh <= 0) return@runCatching
                val scale = minOf(1f, 96f / max(mw, mh).toFloat())
                val bw = (mw * scale).toInt().coerceIn(9, 96)
                val bh = (mh * scale).toInt().coerceIn(8, 96)
                val scratch = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(scratch)
                try {
                    val sx = bw.toFloat() / mw.toFloat()
                    val sy = bh.toFloat() / mh.toFloat()
                    for (pct in intArrayOf(0, 25, 50, 75)) {
                        val tMs = ((durMs.toLong() * pct) / 100L).toInt().coerceIn(0, max(0, durMs - 1))
                        movie.setTime(tMs)
                        for (bg in intArrayOf(Color.WHITE, Color.BLACK)) {
                            scratch.eraseColor(bg)
                            canvas.save()
                            canvas.scale(sx, sy)
                            movie.draw(canvas, 0f, 0f)
                            canvas.restore()
                            ImageDeduplicator.computeDHash(scratch)?.let { out += it }
                        }
                    }
                } finally {
                    if (!scratch.isRecycled) scratch.recycle()
                }
            }
        } else if ((ext == "webp" || ext == "apng") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))
                val iw = drawable.intrinsicWidth.takeIf { it > 0 } ?: 96
                val ih = drawable.intrinsicHeight.takeIf { it > 0 } ?: 96
                val scale = minOf(1f, 96f / max(iw, ih).toFloat())
                val bw = (iw * scale).toInt().coerceIn(9, 96)
                val bh = (ih * scale).toInt().coerceIn(8, 96)
                val scratch = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(scratch)
                try {
                    drawable.setBounds(0, 0, bw, bh)
                    for (bg in intArrayOf(Color.WHITE, Color.BLACK)) {
                        scratch.eraseColor(bg)
                        drawable.draw(canvas)
                        ImageDeduplicator.computeDHash(scratch)?.let { out += it }
                    }
                } finally {
                    if (!scratch.isRecycled) scratch.recycle()
                }
            }
        }
        return out.distinct()
    }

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
        timedOut: AtomicBoolean
    ): Boolean {
        var remaining = expectedSize
        FileOutputStream(dest).use { fos ->
            while (remaining > 0L && !timedOut.get()) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) return false
                fos.write(buf, 0, n)
                remaining -= n
            }
        }
        return remaining == 0L && !timedOut.get()
    }

    private fun streamFileViaSu(remotePath: String, dest: File, maxBytes: Long): Boolean {
        val escaped = remotePath.replace("'", "'\\''")
        var process: Process? = null
        return try {
            val proc = ProcessBuilder("su", "-c", "cat '$escaped'")
                .redirectErrorStream(false)
                .start()
            process = proc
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
                        while (!timedOut.get()) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) return false
                            fos.write(buf, 0, n)
                        }
                    }
                }
                val finished = proc.waitFor(500, TimeUnit.MILLISECONDS)
                !timedOut.get() && finished && proc.exitValue() == 0 && total > 0L
            } finally {
                killTask.cancel(false)
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { process?.destroyForcibly() }
        }
    }

    private fun runSuReadBytes(cmd: String, timeoutSec: Long, maxBytes: Int): ByteArray? {
        var process: Process? = null
        return try {
            val proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(false)
                .start()
            process = proc
            val timedOut = AtomicBoolean(false)
            val killTask = watchdogExecutor.schedule({
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }, timeoutSec, TimeUnit.SECONDS)
            try {
                runCatching { proc.outputStream.close() }
                val out = readBounded(proc.inputStream, maxBytes)
                val finished = proc.waitFor(500, TimeUnit.MILLISECONDS)
                if (timedOut.get() || !finished) return null
                out
            } finally {
                killTask.cancel(false)
            }
        } catch (_: Throwable) {
            null
        } finally {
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
