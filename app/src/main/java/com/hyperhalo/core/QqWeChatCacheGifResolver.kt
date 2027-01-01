package com.hyperhalo.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
 * Matches a captured static frame against recently written unencrypted GIF/WebP/APNG files
 * using perceptual 64-bit dHash fingerprints from [ImageDeduplicator].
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

    const val MAX_CACHE_MATCH_HAMMING = 12
    private const val MAX_CANDIDATES = 20
    private const val MIN_FILE_BYTES = 1024L
    private const val MAX_FILE_BYTES = 12 * 1024 * 1024L
    private const val SCAN_TIMEOUT_SEC = 4L
    private const val READ_TIMEOUT_SEC = 4L

    private val GIF_MASK = byteArrayOf(0, 1, 0, 1)
    private val SAFE_PKG_REGEX = Regex("""^[A-Za-z0-9._]+$""")

    private val watchdogExecutor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "HyperHalo-QqCacheWatchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    internal fun isQqFamilyPackage(pkg: String): Boolean =
        pkg == "com.tencent.mobileqq" || pkg == "com.tencent.tim"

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
     * Unmasks QQ market-face `.emotionsm` files whose leading bytes are XOR-masked with `{0,1,0,1}`.
     * Returns a decoded copy only when unmasking reveals a valid `GIF87a`/`GIF89a` header.
     */
    internal fun decodeQqMarketFaceHeader(bytes: ByteArray): ByteArray? {
        if (bytes.size < 16) return null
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

    @Suppress("DEPRECATION")
    private fun computeCandidateDHashes(file: File, ext: String): List<Long> {
        val out = ArrayList<Long>(5)
        ImageDeduplicator.computeDHash(file)?.let { out += it }
        if (ext == "gif" || ext == "webp") {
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
                        scratch.eraseColor(Color.WHITE)
                        canvas.save()
                        canvas.scale(sx, sy)
                        movie.draw(canvas, 0f, 0f)
                        canvas.restore()
                        ImageDeduplicator.computeDHash(scratch)?.let { out += it }
                    }
                } finally {
                    if (!scratch.isRecycled) scratch.recycle()
                }
            }
        }
        return out.distinct()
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

        val listed = listRecentAnimatedCacheFiles(sourcePkg)
        if (listed.isEmpty()) {
            DiagnosticLogger.i("QqCacheGif", "pkg=$sourcePkg listed=0 (no animated cache files found)")
            return@withContext null
        }

        val probeDir = File(context.cacheDir, "qq_gif_probe").apply { mkdirs() }
        val tempFiles = ArrayList<File>(listed.size)
        try {
            val matchedCandidates = ArrayList<CandidateInfo>(listed.size)
            val resolvedMap = HashMap<String, Pair<File, String>>()

            for ((idx, entry) in listed.withIndex()) {
                val rawScratch = File(probeDir, "cand_${idx}_${System.nanoTime()}.bin")
                tempFiles += rawScratch
                val ok = streamFileViaSu(entry.path, rawScratch, MAX_FILE_BYTES)
                if (!ok || !rawScratch.isFile || rawScratch.length() < MIN_FILE_BYTES) continue

                val head = readHeaderBytes(rawScratch, 512)
                var ext = detectAnimatedHeaderExt(head)
                var activeFile = rawScratch
                if (ext == null && entry.path.contains("/.emotionsm/")) {
                    val decodedBytes = runCatching { decodeQqMarketFaceHeader(rawScratch.readBytes()) }.getOrNull()
                    if (decodedBytes != null) {
                        val decodedFile = File(probeDir, "dec_${idx}_${System.nanoTime()}.gif")
                        tempFiles += decodedFile
                        FileOutputStream(decodedFile).use { it.write(decodedBytes) }
                        activeFile = decodedFile
                        ext = "gif"
                    }
                }
                if (ext == null) continue

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                runCatching { BitmapFactory.decodeFile(activeFile.absolutePath, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) continue
                if (!isAspectRatioCompatible(targetW, targetH, bounds.outWidth, bounds.outHeight)) continue

                val dHashes = computeCandidateDHashes(activeFile, ext)
                if (dHashes.isEmpty()) continue
                matchedCandidates += CandidateInfo(
                    path = entry.path,
                    width = bounds.outWidth,
                    height = bounds.outHeight,
                    dHash = dHashes.first(),
                    mtimeSec = entry.mtimeSec,
                    dHashes = dHashes
                )
                resolvedMap[entry.path] = activeFile to ext
            }

            val winner = selectBestDHashCandidate(targetDHash, targetW, targetH, matchedCandidates)
            if (winner == null) {
                DiagnosticLogger.i(
                    "QqCacheGif",
                    "pkg=$sourcePkg listed=${listed.size} compatible=${matchedCandidates.size} match=none"
                )
                return@withContext null
            }
            val (winnerFile, winnerExt) = resolvedMap[winner.path] ?: return@withContext null
            if (!winnerFile.isFile || winnerFile.length() <= 0L) return@withContext null

            val outDir = PortalBridgeProvider.captureDir(context)
            PortalBridgeProvider.pruneOldCaptures(outDir)
            val outFile = File(outDir, "qq_gif_${System.currentTimeMillis()}.$winnerExt")
            winnerFile.copyTo(outFile, overwrite = true)
            DiagnosticLogger.i(
                "QqCacheGif",
                "pkg=$sourcePkg listed=${listed.size} compatible=${matchedCandidates.size} match=$winnerExt bytes=${outFile.length()}"
            )
            if (outFile.isFile && outFile.length() > 0L) outFile else null
        } catch (t: Throwable) {
            DiagnosticLogger.w("QqCacheGif", "pkg=$sourcePkg match error: ${t.message}")
            null
        } finally {
            for (f in tempFiles) {
                runCatching { f.delete() }
            }
        }
    }

    private data class ListedEntry(val mtimeSec: Long, val sizeBytes: Long, val path: String)

    private fun listRecentAnimatedCacheFiles(pkg: String): List<ListedEntry> {
        val allowedPrefixes = listOf(
            "/data/media/0/Android/data/$pkg/",
            "/sdcard/Android/data/$pkg/",
            "/data/user/0/$pkg/"
        )
        val script = buildString {
            append("ext=/data/media/0/Android/data/$pkg/Tencent; ")
            append("[ -d \"\$ext\" ] || ext=/sdcard/Android/data/$pkg/Tencent; ")
            append("intl=/data/user/0/$pkg; ")
            append("count=0; ")
            append("scan_group() { ")
            append("depth=\$1; shift; ")
            append("find \"\$@\" -maxdepth \"\$depth\" -type f -size +1023c -size -12M ")
            append("-exec stat -c '%X %Y %s %n' {} + 2>/dev/null ")
            append("| awk '{t=(\$1>\$2)?\$1:\$2; \$1=\"\"; \$2=\"\"; sz=\$3; \$3=\"\"; sub(/^ +/,\"\"); print t, sz, \$0}' ")
            append("| sort -rn | head -n 120 ")
            append("| while read -r mt sz p; do ")
            append("[ -n \"\$p\" ] || continue; ")
            append("hdr=\$(head -c 64 \"\$p\" 2>/dev/null | od -An -tx1 | tr -d ' \\n'); ")
            append("case \"\$hdr\" in ")
            append("47494638*) echo \"\$mt \$sz \$p\"; count=\$((count+1));; ")
            append("52494646*57454250*414e494d*|52494646*5745425056503858*) echo \"\$mt \$sz \$p\"; count=\$((count+1));; ")
            append("89504e47*6163544c*) echo \"\$mt \$sz \$p\"; count=\$((count+1));; ")
            append("*) case \"\$p\" in */.emotionsm/*) echo \"\$mt \$sz \$p\"; count=\$((count+1));; esac;; ")
            append("esac; ")
            append("[ \"\$count\" -ge $MAX_CANDIDATES ] && break; ")
            append("done; ")
            append("}; ")
            append("scan_group 5 ")
            append("\$ext/MobileQQ/*/nt_qq/nt_data/Emoji ")
            append("\$ext/QQfile_recv/nt_data/nt_qq_*/Emoji ")
            append("\$ext/MobileQQ/QQ_Favorite ")
            append("\$ext/QQ_Favorite ")
            append("\$ext/MobileQQ/.emotionsm ")
            append("\$intl/files/nt_qq; ")
            append("scan_group 4 ")
            append("\$ext/MobileQQ/*/nt_qq/nt_data/Pic ")
            append("\$ext/QQfile_recv/nt_data/nt_qq_*/Pic ")
            append("\$ext/nt_qq_*/Pic ")
            append("\$ext/MobileQQ/diskcache ")
            append("\$ext/MobileQQ/chatpic/chatimg ")
            append("\$intl/cache/image_manager_disk_cache")
        }
        val stdout = runSuReadText(script, SCAN_TIMEOUT_SEC, 32 * 1024) ?: return emptyList()
        val seen = HashSet<String>(MAX_CANDIDATES)
        val entries = ArrayList<ListedEntry>(MAX_CANDIDATES)
        for (line in stdout.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val firstSpace = trimmed.indexOf(' ')
            if (firstSpace <= 0) continue
            val secondSpace = trimmed.indexOf(' ', firstSpace + 1)
            if (secondSpace <= firstSpace + 1) continue
            val mt = trimmed.substring(0, firstSpace).toLongOrNull() ?: continue
            val sz = trimmed.substring(firstSpace + 1, secondSpace).toLongOrNull() ?: continue
            val path = trimmed.substring(secondSpace + 1).trim()
            if (sz !in MIN_FILE_BYTES..MAX_FILE_BYTES) continue
            if (allowedPrefixes.none { path.startsWith(it) }) continue
            if (!seen.add(path)) continue
            entries += ListedEntry(mt, sz, path)
            if (entries.size >= MAX_CANDIDATES) break
        }
        return entries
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

    private fun runSuReadText(cmd: String, timeoutSec: Long, maxBytes: Int): String? {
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
                val out = readBounded(proc.inputStream, maxBytes)
                val finished = proc.waitFor(500, TimeUnit.MILLISECONDS)
                if (timedOut.get() || !finished) return null
                String(out, Charsets.UTF_8)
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
        val buf = ByteArray(4096)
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
