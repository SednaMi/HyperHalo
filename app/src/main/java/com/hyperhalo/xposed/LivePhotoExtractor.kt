package com.hyperhalo.xposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.SparseArray
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.hyperhalo.core.MotionPhotoMuxer
import io.github.libxposed.api.XposedInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.Reference
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Extracts real Live Photos (Motion Photo JPEG+MP4, `MVIMG_*.jpg`) from CoolApk, Xiaohongshu,
 * Douyin, and Douyin Lite using:
 * - Layer 0: already-muxed Motion Photo JPEG on disk (any extension).
 * - Layer 1: recursive Live Photo evidence (overlapping nested player view >=45% or keyword/badge hints).
 * - Layer 2: object-graph + mKeyedTags + ancestor scan + player hook ring buffer + expanded video cache
 *   dirs (`.mp4`/`.mdl`/`.exo`/`.v3.exo`) + bounded HTTPS download fallback.
 * - Layer 3: strict MP4 validation (ftyp, duration 0.3s..12s, aspect ratio) + cover JPEG resolution
 *   (any SOI JPEG file -> BitmapHint -> BitmapDrawable -> UI snapshot) + MotionPhotoMuxer.
 */
object LivePhotoExtractor {

    data class LivePhotoResult(
        val jpegMotionPhotoBytes: ByteArray,
        val source: String
    )

    private data class RecordedVideoSource(
        val pathOrUrl: String,
        val timestampMs: Long
    )

    private const val TAG = "HyperHalo.LivePhoto"
    private const val PKG_COOLAPK = "com.coolapk.market"
    private const val PKG_XIAOHONGSHU = "com.xingin.xhs"
    private const val PKG_DOUYIN = "com.ss.android.ugc.aweme"
    private const val PKG_DOUYIN_LITE = "com.ss.android.ugc.aweme.lite"

    private val SUPPORTED_PACKAGES = setOf(
        PKG_COOLAPK,
        PKG_XIAOHONGSHU,
        PKG_DOUYIN,
        PKG_DOUYIN_LITE
    )

    private const val MAX_RECENT_SOURCES = 16
    private const val RECORD_TTL_MS = 45_000L
    private const val MATCH_TTL_MS = 35_000L
    private const val CACHE_RECENT_WINDOW_MS = 90_000L
    private const val MIN_MP4_BYTES = 30L * 1024L
    private const val MAX_MP4_BYTES = 18L * 1024L * 1024L
    private const val MAX_DOWNLOAD_BYTES = 12L * 1024L * 1024L
    private const val DL_CACHE_MAX_ENTRIES = 4
    private const val DL_CACHE_MAX_TOTAL_BYTES = 16 * 1024 * 1024
    private const val MIN_DURATION_MS = 300L
    private const val MAX_DURATION_MS = 12_000L
    private const val MAX_REL_ASPECT_DIFF = 0.40
    private const val SCAN_VISITED_LIMIT = 360
    private const val SNAPSHOT_MAX_SIDE = 1440

    private val hooksInstalled = AtomicBoolean(false)
    @Volatile
    private var xposedRef: XposedInterface? = null
    private val recentSourcesLock = Any()
    private val recentVideoSources = ArrayDeque<RecordedVideoSource>(MAX_RECENT_SOURCES + 2)
    private val downloadCacheLock = Any()
    private val downloadedVideoCache = AnimatedMediaExtractor.ByteBoundedLruCache<String>(
        maxEntries = DL_CACHE_MAX_ENTRIES,
        maxTotalBytes = DL_CACHE_MAX_TOTAL_BYTES
    )

    fun installRuntimeHooks(xposed: XposedInterface, pkgName: String, classLoader: ClassLoader?) {
        if (pkgName !in SUPPORTED_PACKAGES) return
        xposedRef = xposed
        if (!hooksInstalled.compareAndSet(false, true)) return

        var count = 0
        // MediaPlayer.setDataSource(String) & (Context, Uri)
        runCatching {
            val m = MediaPlayer::class.java.getDeclaredMethod("setDataSource", String::class.java)
            xposed.hook(m).intercept { chain ->
                runCatching { recordVideoSource(chain.getArg(0) as? String) }
                chain.proceed()
            }
            count++
        }
        runCatching {
            val m = MediaPlayer::class.java.getDeclaredMethod("setDataSource", Context::class.java, Uri::class.java)
            xposed.hook(m).intercept { chain ->
                runCatching { recordVideoSource((chain.getArg(1) as? Uri)?.toString()) }
                chain.proceed()
            }
            count++
        }

        // MediaExtractor.setDataSource(String) & (Context, Uri)
        runCatching {
            val m = MediaExtractor::class.java.getDeclaredMethod("setDataSource", String::class.java)
            xposed.hook(m).intercept { chain ->
                runCatching { recordVideoSource(chain.getArg(0) as? String) }
                chain.proceed()
            }
            count++
        }
        runCatching {
            val m = MediaExtractor::class.java.getDeclaredMethod("setDataSource", Context::class.java, Uri::class.java)
            xposed.hook(m).intercept { chain ->
                runCatching { recordVideoSource((chain.getArg(1) as? Uri)?.toString()) }
                chain.proceed()
            }
            count++
        }

        if (classLoader != null) {
            val mediaItemClasses = listOf(
                "androidx.media3.common.MediaItem",
                "com.google.android.exoplayer2.MediaItem"
            )
            for (clsName in mediaItemClasses) {
                val cls = runCatching { XposedReflect.findClass(clsName, classLoader) }.getOrNull() ?: continue
                for (method in cls.declaredMethods) {
                    if (method.name != "fromUri") continue
                    val pt = method.parameterTypes
                    if (pt.size == 1 && (pt[0] == String::class.java || pt[0] == Uri::class.java)) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching { recordVideoSource(chain.getArg(0)?.toString()) }
                                chain.proceed()
                            }
                            count++
                        }
                    }
                }
            }

            val dataSpecClasses = listOf(
                "androidx.media3.datasource.DataSpec",
                "com.google.android.exoplayer2.upstream.DataSpec"
            )
            for (clsName in dataSpecClasses) {
                val cls = runCatching { XposedReflect.findClass(clsName, classLoader) }.getOrNull() ?: continue
                for (ctor in cls.declaredConstructors) {
                    if (ctor.isSynthetic) continue
                    if (ctor.parameterTypes.isNotEmpty() && ctor.parameterTypes[0] == Uri::class.java) {
                        runCatching {
                            xposed.hook(ctor).intercept { chain ->
                                runCatching { recordVideoSource((chain.getArg(0) as? Uri)?.toString()) }
                                chain.proceed()
                            }
                            count++
                        }
                    }
                }
            }

            // Douyin / ByteDance TTVideoEngine
            runCatching {
                val ttCls = XposedReflect.findClass("com.ss.ttvideoengine.TTVideoEngine", classLoader)
                for (method in ttCls.declaredMethods) {
                    if (method.name !in setOf("setDirectURL", "setDirectUrlUseDataLoader", "setLocalURL")) continue
                    val pt = method.parameterTypes
                    if (pt.isNotEmpty() && pt[0] == String::class.java) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching { recordVideoSource(chain.getArg(0) as? String) }
                                chain.proceed()
                            }
                            count++
                        }
                    }
                }
            }

            // Common IJK / RedPlayer players (CoolApk / Xiaohongshu)
            val altPlayerClasses = listOf(
                "tv.danmaku.ijk.media.player.IjkMediaPlayer",
                "com.xingin.redplayer.RedMediaPlayer",
                "com.xingin.mediaplayer.MediaPlayer",
                "com.tencent.rtmp.TXVodPlayer"
            )
            for (clsName in altPlayerClasses) {
                val cls = runCatching { XposedReflect.findClass(clsName, classLoader) }.getOrNull() ?: continue
                for (method in cls.declaredMethods) {
                    if (method.name != "setDataSource" && method.name != "startVodPlay") continue
                    val pt = method.parameterTypes
                    if (pt.size == 1 && pt[0] == String::class.java) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching { recordVideoSource(chain.getArg(0) as? String) }
                                chain.proceed()
                            }
                            count++
                        }
                    } else if (pt.size == 2 && pt[0] == Context::class.java && pt[1] == Uri::class.java) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching { recordVideoSource((chain.getArg(1) as? Uri)?.toString()) }
                                chain.proceed()
                            }
                            count++
                        }
                    }
                }
            }
        }

        XposedReflect.logInfo(xposed, TAG, "live photo hooks in $pkgName (hooked=$count)")
    }

    private fun recordVideoSource(raw: String?) {
        val value = raw?.trim()?.takeIf { it.length >= 6 && it.length < 2048 } ?: return
        val lower = value.lowercase(Locale.ROOT)
        val looksLikeVideo = isVideoCacheFileName(lower) ||
            lower.contains(".mp4?") ||
            lower.contains("video") ||
            lower.contains("live") ||
            lower.contains("stream_") ||
            lower.contains("douyinvod") ||
            lower.contains("ixigua") ||
            lower.contains("xhscdn") ||
            lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("file://") ||
            lower.startsWith("/")
        if (!looksLikeVideo) return
        val now = SystemClock.uptimeMillis()
        synchronized(recentSourcesLock) {
            pruneRecentLocked(now)
            recentVideoSources.removeAll { it.pathOrUrl == value }
            recentVideoSources.addLast(RecordedVideoSource(value, now))
            while (recentVideoSources.size > MAX_RECENT_SOURCES) {
                recentVideoSources.removeFirst()
            }
        }
    }

    private fun pruneRecentLocked(nowMs: Long) {
        while (recentVideoSources.isNotEmpty() && nowMs - recentVideoSources.first().timestampMs > RECORD_TTL_MS) {
            recentVideoSources.removeFirst()
        }
    }

    fun extractFromView(
        view: View,
        coverBitmapHint: Bitmap? = null,
        isCancelled: () -> Boolean = { false }
    ): LivePhotoResult? {
        if (isCancelled()) return null
        val context = view.context ?: return null
        val appCtx = context.applicationContext ?: context
        val pkg = appCtx.packageName.orEmpty()
        if (pkg !in SUPPORTED_PACKAGES) return null

        val foundFiles = LinkedHashSet<File>(8)
        val foundUrls = LinkedHashSet<String>(12)
        val coverJpegCandidates = LinkedHashSet<File>(6)

        val overlappingPlayers = ArrayList<View>(4)
        val siblingCoverImages = ArrayList<View>(2)
        val evidence = hasLivePhotoEvidence(view, overlappingPlayers, siblingCoverImages)

        // Bounded scan over view + view.mKeyedTags + overlapping sibling player + up to 4 ancestors
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        collectKeyedTags(view).forEach {
            scanObjectForMedia(it, depth = 0, visited = visited, foundFiles, foundUrls, coverJpegCandidates)
        }
        scanObjectForMedia(view, depth = 0, visited = visited, foundFiles, foundUrls, coverJpegCandidates)
        for (player in overlappingPlayers) {
            if (isCancelled()) return null
            collectKeyedTags(player).forEach {
                scanObjectForMedia(it, depth = 0, visited = visited, foundFiles, foundUrls, coverJpegCandidates)
            }
            scanObjectForMedia(player, depth = 0, visited = visited, foundFiles, foundUrls, coverJpegCandidates)
        }
        for (coverView in siblingCoverImages) {
            if (isCancelled()) return null
            scanObjectForMedia(coverView, depth = 0, visited = visited, foundFiles, foundUrls, coverJpegCandidates)
        }
        var ancestor = view.parent as? ViewGroup
        var up = 0
        while (ancestor != null && up < 4 && !isCancelled()) {
            ancestor.tag?.let {
                scanObjectForMedia(it, depth = 1, visited = visited, foundFiles, foundUrls, coverJpegCandidates)
            }
            collectKeyedTags(ancestor).forEach {
                scanObjectForMedia(it, depth = 1, visited = visited, foundFiles, foundUrls, coverJpegCandidates)
            }
            scanObjectFieldsNonAndroid(ancestor, depth = 1, visited = visited, foundFiles, foundUrls, coverJpegCandidates)
            ancestor = ancestor.parent as? ViewGroup
            up++
        }

        // Layer 0: already-muxed Motion Photo JPEG on disk (any extension)
        for (jpg in coverJpegCandidates) {
            if (isCancelled()) return null
            if (MotionPhotoMuxer.isMotionPhotoFile(jpg)) {
                val bytes = runCatching { jpg.readBytes() }.getOrNull()
                if (bytes != null && bytes.size > 8192) {
                    xposedRef?.let { XposedReflect.logInfo(it, TAG, "hit layer0 pkg=$pkg file=${jpg.name} size=${bytes.size}") }
                    return LivePhotoResult(bytes, "layer0-existing-mvimg:${jpg.name}")
                }
            }
        }

        if (isCancelled()) return null

        // Build ordered MP4 candidates (Layer 2)
        val mp4Candidates = LinkedHashSet<File>(16)
        for (f in foundFiles) {
            if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                mp4Candidates += f
            }
        }

        // Match URLs against expanded app cache layouts (MD5, MD5-no-query, filename token substring)
        val cacheDirs = collectVideoCacheDirs(appCtx, pkg)
        for (url in foundUrls) {
            resolveUrlInCaches(url, cacheDirs)?.let { mp4Candidates += it }
        }

        // Match recent player hook ring buffer (TTL 35s)
        val now = SystemClock.uptimeMillis()
        val recentSnapshot = synchronized(recentSourcesLock) {
            pruneRecentLocked(now)
            recentVideoSources.filter { now - it.timestampMs <= MATCH_TTL_MS }.asReversed()
        }
        val urlTokens = foundUrls.flatMapTo(LinkedHashSet()) { extractVideoTokensFromUrl(it) }
        for (rec in recentSnapshot) {
            val s = rec.pathOrUrl
            if (s.startsWith("/")) {
                val f = File(s)
                if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                    if (evidence || urlTokens.isEmpty() || urlTokens.any { s.contains(it) }) {
                        mp4Candidates += f
                    }
                }
            } else if (s.startsWith("file://")) {
                val path = runCatching { Uri.parse(s).path }.getOrNull()
                if (!path.isNullOrBlank()) {
                    val f = File(path)
                    if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                        mp4Candidates += f
                    }
                }
            } else {
                if (s.startsWith("http://") || s.startsWith("https://")) {
                    if (evidence && s !in foundUrls && isLikelyLivePhotoVideoUrl(s)) {
                        foundUrls += s
                    }
                }
                resolveUrlInCaches(s, cacheDirs)?.let { mp4Candidates += it }
            }
        }

        // If Layer 1 evidence is true and still no direct hit, check recently modified cache videos (<= 90s)
        if (mp4Candidates.isEmpty() && evidence && !isCancelled()) {
            val wallNow = System.currentTimeMillis()
            val recentCacheFiles = ArrayList<File>(12)
            for (dir in cacheDirs) {
                collectRecentVideoFiles(dir, wallNow, CACHE_RECENT_WINDOW_MS, depth = 0, out = recentCacheFiles)
            }
            recentCacheFiles.sortByDescending { it.lastModified() }
            mp4Candidates.addAll(recentCacheFiles.take(8))
        }

        val coverViewForHint = if (view is ImageView) view else siblingCoverImages.firstOrNull() ?: view
        val viewW = coverViewForHint.width.takeIf { it > 0 } ?: coverBitmapHint?.width ?: 0
        val viewH = coverViewForHint.height.takeIf { it > 0 } ?: coverBitmapHint?.height ?: 0

        var matchedMp4Bytes: ByteArray? = null
        var matchedSource: String? = null
        for (candidate in mp4Candidates) {
            if (isCancelled()) return null
            if (validateLivePhotoMp4(candidate, viewW, viewH)) {
                val bytes = runCatching { candidate.readBytes() }.getOrNull()
                if (bytes != null && MotionPhotoMuxer.hasValidMp4Header(bytes)) {
                    matchedMp4Bytes = bytes
                    matchedSource = "cache:${candidate.name}"
                    break
                }
            }
        }

        // Bounded HTTPS download fallback when evidence is true (or explicit video/live URL found)
        if (matchedMp4Bytes == null && (evidence || foundUrls.isNotEmpty()) && !isCancelled()) {
            val downloadTargets = foundUrls.filter { isLikelyLivePhotoVideoUrl(it) }.take(3)
            for (url in downloadTargets) {
                if (isCancelled()) return null
                val downloaded = downloadAndValidateVideoUrl(appCtx, url, viewW, viewH, isCancelled)
                if (downloaded != null) {
                    matchedMp4Bytes = downloaded
                    matchedSource = "dl:${md5Hex(url).take(8)}"
                    break
                }
            }
        }

        val mp4Bytes = matchedMp4Bytes ?: run {
            if (evidence) {
                xposedRef?.let {
                    XposedReflect.logInfo(
                        it,
                        TAG,
                        "miss pkg=$pkg ev=true cands=${mp4Candidates.size} urls=${foundUrls.size} recent=${recentSnapshot.size} dirs=${cacheDirs.size}"
                    )
                }
            }
            return null
        }

        // Layer 3: resolve cover JPEG bytes (any SOI JPEG file -> hint -> BitmapDrawable -> UI snapshot)
        val coverJpeg = resolveCoverJpegBytes(coverViewForHint, coverJpegCandidates, coverBitmapHint, isCancelled)
            ?: run {
                xposedRef?.let {
                    XposedReflect.logInfo(
                        it,
                        TAG,
                        "miss-cover pkg=$pkg src=$matchedSource mp4=${mp4Bytes.size} covers=${coverJpegCandidates.size}"
                    )
                }
                return null
            }

        val muxed = MotionPhotoMuxer.mux(coverJpeg, mp4Bytes) ?: return null
        xposedRef?.let {
            XposedReflect.logInfo(
                it,
                TAG,
                "hit pkg=$pkg src=$matchedSource cover=${coverJpeg.size} mp4=${mp4Bytes.size} out=${muxed.size}"
            )
        }
        return LivePhotoResult(muxed, "mux:$matchedSource")
    }

    private fun hasLivePhotoEvidence(
        target: View,
        outOverlappingPlayers: MutableList<View>,
        outSiblingCovers: MutableList<View>
    ): Boolean {
        val targetRect = Rect()
        if (!target.getGlobalVisibleRect(targetRect) || targetRect.isEmpty) {
            return hasLivePhotoKeywordInView(target)
        }
        var foundEvidence = hasLivePhotoKeywordInView(target)
        if (target is TextureView || target is SurfaceView || isPlayerLikeView(target)) {
            outOverlappingPlayers += target
            foundEvidence = true
        }

        val targetArea = targetRect.width().toLong() * targetRect.height().toLong()
        val seenViews = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        seenViews += target

        fun searchSubtree(node: View, depth: Int) {
            if (depth > 4 || node.visibility != View.VISIBLE || !seenViews.add(node)) return
            if (hasLivePhotoKeywordInView(node)) {
                foundEvidence = true
            }
            val isPlayer = node is TextureView || node is SurfaceView || isPlayerLikeView(node)
            val isCoverImg = node is ImageView && (target is TextureView || target is SurfaceView || isPlayerLikeView(target))
            if (isPlayer || isCoverImg) {
                val nr = Rect()
                if (node.getGlobalVisibleRect(nr) && !nr.isEmpty) {
                    val ix = max(0, min(targetRect.right, nr.right) - max(targetRect.left, nr.left))
                    val iy = max(0, min(targetRect.bottom, nr.bottom) - max(targetRect.top, nr.top))
                    val interArea = ix.toLong() * iy.toLong()
                    if (targetArea > 0L && interArea * 100L >= targetArea * 45L) {
                        if (isPlayer) {
                            outOverlappingPlayers += node
                            foundEvidence = true
                        } else if (isCoverImg && outSiblingCovers.size < 2) {
                            outSiblingCovers += node
                        }
                    }
                }
            }
            if (node is ViewGroup && depth < 4) {
                val count = min(node.childCount, 24)
                for (i in 0 until count) {
                    val child = node.getChildAt(i) ?: continue
                    searchSubtree(child, depth + 1)
                }
            }
        }

        val dm = target.resources?.displayMetrics
        val screenArea = if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
            dm.widthPixels.toLong() * dm.heightPixels.toLong()
        } else {
            0L
        }
        var cur: ViewGroup? = target.parent as? ViewGroup
        var up = 0
        while (cur != null && up < 3) {
            if (hasLivePhotoKeywordInView(cur)) {
                foundEvidence = true
            }
            val count = min(cur.childCount, 24)
            for (i in 0 until count) {
                val child = cur.getChildAt(i) ?: continue
                if (child === target || child.visibility != View.VISIBLE) continue
                searchSubtree(child, 0)
            }
            val curArea = cur.width.toLong() * cur.height.toLong()
            if (screenArea > 0L && curArea >= screenArea && up >= 1) {
                break
            }
            cur = cur.parent as? ViewGroup
            up++
        }
        return foundEvidence
    }

    private fun isPlayerLikeView(view: View): Boolean {
        val name = view.javaClass.name.lowercase(Locale.ROOT)
        return name.contains("playerview") || name.contains("videoview") || name.contains("livephoto")
    }

    private fun hasLivePhotoKeywordInView(view: View): Boolean {
        if (containsLivePhotoKeyword(view.javaClass.name)) return true
        val desc = view.contentDescription?.toString()
        if (!desc.isNullOrBlank() && containsLivePhotoKeyword(desc)) return true
        if (view is TextView) {
            val txt = view.text?.toString()
            if (!txt.isNullOrBlank() && txt.length <= 24 && containsLivePhotoKeyword(txt)) return true
        }
        val tagStr = view.tag?.toString()
        if (!tagStr.isNullOrBlank() && tagStr.length <= 96 && containsLivePhotoKeyword(tagStr)) return true
        if (view.id != View.NO_ID) {
            val entry = runCatching { view.resources?.getResourceEntryName(view.id) }.getOrNull()
            if (!entry.isNullOrBlank() && containsLivePhotoKeyword(entry)) return true
        }
        return false
    }

    internal fun containsLivePhotoKeyword(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return lower.contains("livephoto") ||
            lower.contains("live_photo") ||
            lower.contains("motionphoto") ||
            lower.contains("motion_photo") ||
            text.contains("实况")
    }

    internal fun isVideoCacheFileName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".mp4") ||
            lower.endsWith(".mdl") ||
            lower.endsWith(".exo") ||
            lower.endsWith(".v3.exo") ||
            lower.startsWith("stream_")
    }

    internal fun isJpegSoiBytes(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()

    internal fun isLikelyLivePhotoVideoUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        return lower.contains(".mp4") ||
            lower.contains("live") ||
            lower.contains("video") ||
            lower.contains("xhscdn") ||
            lower.contains("douyinvod") ||
            lower.contains("ixigua") ||
            lower.contains("coolapk") ||
            lower.contains("stream")
    }

    private fun collectVideoCacheDirs(context: Context, pkg: String): List<File> {
        val dirs = ArrayList<File>(8)
        val cache = runCatching { context.cacheDir }.getOrNull()
        val extCache = runCatching { context.externalCacheDir }.getOrNull()
        when (pkg) {
            PKG_COOLAPK -> {
                cache?.let {
                    dirs += File(it, "video_cache")
                    dirs += File(it, "exoplayer_video_cache")
                }
                extCache?.let {
                    dirs += File(it, "video_cache")
                }
            }
            PKG_XIAOHONGSHU -> {
                extCache?.let {
                    dirs += File(it, "preload")
                    dirs += File(it, "preload-fmp4")
                    dirs += File(it, "wk_inner_video")
                    dirs += File(it, "wk_preload")
                }
                cache?.let {
                    dirs += File(it, "preload")
                    dirs += File(it, "preload-fmp4")
                }
            }
            PKG_DOUYIN, PKG_DOUYIN_LITE -> {
                cache?.let { dirs += File(it, "cachev2") }
                extCache?.let { dirs += File(it, "cachev2") }
            }
        }
        return dirs.filter { it.isDirectory }
    }

    private fun resolveUrlInCaches(url: String, cacheDirs: List<File>): File? {
        val md5 = md5Hex(url)
        val md5NoQuery = if ('?' in url) md5Hex(url.substringBefore('?')) else md5
        val tokens = extractVideoTokensFromUrl(url)
        for (dir in cacheDirs) {
            for (h in listOf(md5, md5NoQuery)) {
                for (ext in listOf(".mp4", ".mdl", ".exo")) {
                    val f = File(dir, "$h$ext")
                    if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) return f
                }
            }
            if (tokens.isNotEmpty()) {
                findFileMatchingTokens(dir, tokens, depth = 0)?.let { return it }
            }
        }
        return null
    }

    private fun findFileMatchingTokens(dir: File, tokens: Set<String>, depth: Int): File? {
        if (depth > 2 || !dir.isDirectory) return null
        val files = dir.listFiles() ?: return null
        var inspected = 0
        for (f in files) {
            if (inspected++ > 128) break
            if (f.isDirectory) {
                findFileMatchingTokens(f, tokens, depth + 1)?.let { return it }
                continue
            }
            if (f.length() !in MIN_MP4_BYTES..MAX_MP4_BYTES) continue
            val name = f.name
            if (tokens.any { it.length >= 8 && name.contains(it) } && hasMp4HeaderOnDisk(f)) {
                return f
            }
        }
        return null
    }

    private fun collectRecentVideoFiles(
        dir: File,
        nowMs: Long,
        windowMs: Long,
        depth: Int,
        out: MutableList<File>
    ) {
        if (depth > 3 || !dir.isDirectory || out.size >= 24) return
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (out.size >= 24) return
            if (f.isDirectory) {
                collectRecentVideoFiles(f, nowMs, windowMs, depth + 1, out)
                continue
            }
            if (nowMs - f.lastModified() > windowMs) continue
            if (f.length() !in MIN_MP4_BYTES..MAX_MP4_BYTES) continue
            if (isVideoCacheFileName(f.name) && hasMp4HeaderOnDisk(f)) {
                out += f
            }
        }
    }

    private fun hasMp4HeaderOnDisk(file: File): Boolean {
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(16)
                val n = input.read(buf)
                n >= 16 && MotionPhotoMuxer.hasValidMp4Header(buf)
            }
        }.getOrDefault(false)
    }

    private fun hasJpegSoiOnDisk(file: File): Boolean {
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(3)
                val n = input.read(buf)
                n == 3 && isJpegSoiBytes(buf)
            }
        }.getOrDefault(false)
    }

    private fun validateLivePhotoMp4(file: File, viewW: Int, viewH: Int): Boolean {
        if (!file.isFile || file.length() !in MIN_MP4_BYTES..MAX_MP4_BYTES) return false
        if (!hasMp4HeaderOnDisk(file)) return false
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: return false
            if (!isLivePhotoDurationValid(durationMs)) return false
            if (viewW > 0 && viewH > 0) {
                val vidW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
                val vidH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
                val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                if (vidW > 0 && vidH > 0 && !isAspectRatioCompatible(viewW, viewH, vidW, vidH, rot)) {
                    return false
                }
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun downloadAndValidateVideoUrl(
        appCtx: Context,
        url: String,
        viewW: Int,
        viewH: Int,
        isCancelled: () -> Boolean
    ): ByteArray? {
        val cacheKey = md5Hex(url)
        val cachedBytes = synchronized(downloadCacheLock) { downloadedVideoCache[cacheKey] }
        val bytes = cachedBytes ?: run {
            if (isCancelled()) return null
            val downloaded = runCatching {
                val conn = (URL(url).openConnection() as? HttpURLConnection) ?: return@runCatching null
                conn.connectTimeout = 1200
                conn.readTimeout = 1800
                conn.instanceFollowRedirects = true
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "Mozilla/5.0")
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) return@runCatching null
                    val contentLen = conn.contentLengthLong
                    if (contentLen > MAX_DOWNLOAD_BYTES) return@runCatching null
                    val out = ByteArrayOutputStream(if (contentLen in 1024L..MAX_DOWNLOAD_BYTES) contentLen.toInt() else 64 * 1024)
                    conn.inputStream.use { input ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            if (isCancelled()) return@runCatching null
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_DOWNLOAD_BYTES) return@runCatching null
                            out.write(buf, 0, n)
                        }
                    }
                    out.toByteArray()
                } finally {
                    runCatching { conn.disconnect() }
                }
            }.getOrNull() ?: return null
            if (downloaded.size.toLong() !in MIN_MP4_BYTES..MAX_DOWNLOAD_BYTES) return null
            if (!MotionPhotoMuxer.hasValidMp4Header(downloaded)) return null
            synchronized(downloadCacheLock) {
                downloadedVideoCache[cacheKey] = downloaded
            }
            downloaded
        }

        val tmpFile = runCatching { File.createTempFile("hh_lp_", ".mp4", appCtx.cacheDir) }.getOrNull()
            ?: return null
        return try {
            tmpFile.writeBytes(bytes)
            if (validateLivePhotoMp4(tmpFile, viewW, viewH)) bytes else null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    private fun resolveCoverJpegBytes(
        view: View,
        coverJpegCandidates: Set<File>,
        coverBitmapHint: Bitmap?,
        isCancelled: () -> Boolean
    ): ByteArray? {
        // 1. Accept any candidate file starting with JPEG SOI (including .cnt, .1, .0, extensionless)
        for (f in coverJpegCandidates) {
            if (isCancelled()) return null
            if (f.isFile && f.length() in 1024L..(12L * 1024L * 1024L) && hasJpegSoiOnDisk(f)) {
                val bytes = runCatching { f.readBytes() }.getOrNull()
                if (bytes != null && isJpegSoiBytes(bytes)) {
                    return bytes
                }
            }
        }
        // 2. Try caller-provided coverBitmapHint
        coverBitmapHint?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }?.let { bmp ->
            compressBitmapToJpeg(bmp)?.let { return it }
        }
        // 3. Unwrap ImageView drawable -> BitmapDrawable
        val iv = view as? ImageView
        if (iv != null) {
            findFirstBitmapFromDrawable(iv.drawable, 0)?.let { bmp ->
                compressBitmapToJpeg(bmp)?.let { return it }
            }
        }
        // 4. Safe UI-thread snapshot fallback (capped at 1440px max side)
        return captureViewSnapshotJpeg(view, isCancelled)
    }

    private fun findFirstBitmapFromDrawable(drawable: Drawable?, depth: Int): Bitmap? {
        if (drawable == null || depth > 5) return null
        if (drawable is BitmapDrawable) {
            val bmp = drawable.bitmap
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                return bmp
            }
        }
        if (drawable is DrawableWrapper) {
            findFirstBitmapFromDrawable(drawable.drawable, depth + 1)?.let { return it }
        }
        if (drawable is DrawableContainer) {
            val curr = drawable.current
            if (curr !== drawable) {
                findFirstBitmapFromDrawable(curr, depth + 1)?.let { return it }
            }
        }
        if (drawable is LayerDrawable) {
            for (i in drawable.numberOfLayers - 1 downTo 0) {
                findFirstBitmapFromDrawable(drawable.getDrawable(i), depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun captureViewSnapshotJpeg(view: View, isCancelled: () -> Boolean): ByteArray? {
        if (isCancelled()) return null
        val vw = view.width
        val vh = view.height
        if (vw <= 0 || vh <= 0) return null
        val longest = max(vw, vh)
        val scale = if (longest > SNAPSHOT_MAX_SIDE) SNAPSHOT_MAX_SIDE.toFloat() / longest.toFloat() else 1f
        val outW = (vw * scale).roundToInt().coerceAtLeast(1)
        val outH = (vh * scale).roundToInt().coerceAtLeast(1)

        var bmp: Bitmap? = null
        val drawBlock: () -> Unit = {
            if (!isCancelled()) {
                runCatching {
                    val created = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(created)
                    if (scale != 1f) canvas.scale(scale, scale)
                    view.draw(canvas)
                    bmp = created
                }
            }
        }
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() === mainLooper) {
            drawBlock()
        } else if (mainLooper != null) {
            val latch = CountDownLatch(1)
            Handler(mainLooper).post {
                try {
                    drawBlock()
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await(250L, TimeUnit.MILLISECONDS) }
        }
        val captured = bmp ?: return null
        return try {
            compressBitmapToJpeg(captured)
        } finally {
            if (!captured.isRecycled) captured.recycle()
        }
    }

    private fun compressBitmapToJpeg(bmp: Bitmap): ByteArray? {
        return runCatching {
            val out = ByteArrayOutputStream()
            val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
            if (ok) out.toByteArray() else null
        }.getOrNull()
    }

    private fun collectKeyedTags(view: View?): List<Any> {
        if (view == null) return emptyList()
        val sparse = runCatching {
            XposedReflect.getObjectField(view, "mKeyedTags") as? SparseArray<*>
        }.getOrNull() ?: return emptyList()
        val list = ArrayList<Any>(sparse.size())
        for (i in 0 until sparse.size()) {
            sparse.valueAt(i)?.let { list += it }
        }
        return list
    }

    private fun scanObjectFieldsNonAndroid(
        obj: Any,
        depth: Int,
        visited: MutableSet<Any>,
        foundFiles: MutableSet<File>,
        foundUrls: MutableSet<String>,
        coverJpegCandidates: MutableSet<File>
    ) {
        if (!visited.add(obj) || visited.size >= SCAN_VISITED_LIMIT) return
        var cur: Class<*>? = obj.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 3) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val valObj = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                scanObjectForMedia(valObj, depth + 1, visited, foundFiles, foundUrls, coverJpegCandidates)
                if (visited.size >= SCAN_VISITED_LIMIT) return
            }
            cur = cur.superclass
            steps++
        }
    }

    private fun scanObjectForMedia(
        rawObj: Any?,
        depth: Int,
        visited: MutableSet<Any>,
        foundFiles: MutableSet<File>,
        foundUrls: MutableSet<String>,
        coverJpegCandidates: MutableSet<File>
    ) {
        if (rawObj == null || depth > 4 || visited.size >= SCAN_VISITED_LIMIT) return
        val obj = when (rawObj) {
            is Reference<*> -> rawObj.get() ?: return
            is AtomicReference<*> -> rawObj.get() ?: return
            is Lazy<*> -> if (rawObj.isInitialized()) runCatching { rawObj.value }.getOrNull() ?: return else return
            else -> rawObj
        }
        if (!visited.add(obj)) return
        when (obj) {
            is File -> {
                val lower = obj.name.lowercase(Locale.ROOT)
                if (isVideoCacheFileName(lower)) {
                    foundFiles += obj
                } else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".cnt")) {
                    coverJpegCandidates += obj
                }
                return
            }
            is String -> {
                inspectStringForMedia(obj, foundFiles, foundUrls, coverJpegCandidates)
                return
            }
            is Uri -> {
                inspectStringForMedia(obj.toString(), foundFiles, foundUrls, coverJpegCandidates)
                return
            }
            is SparseArray<*> -> {
                for (i in 0 until min(obj.size(), 16)) {
                    scanObjectForMedia(obj.valueAt(i), depth + 1, visited, foundFiles, foundUrls, coverJpegCandidates)
                }
                return
            }
            is Map<*, *> -> {
                for (v in obj.values.take(16)) {
                    scanObjectForMedia(v, depth + 1, visited, foundFiles, foundUrls, coverJpegCandidates)
                }
                return
            }
            is Iterable<*> -> {
                for (item in obj.take(12)) {
                    scanObjectForMedia(item, depth + 1, visited, foundFiles, foundUrls, coverJpegCandidates)
                }
                return
            }
        }
        val clsName = obj.javaClass.name
        if (clsName.startsWith("java.lang.") ||
            clsName.startsWith("android.graphics.") ||
            clsName.startsWith("android.content.") ||
            (depth > 0 && clsName.startsWith("android.view."))
        ) {
            return
        }
        var cur: Class<*>? = obj.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 4) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val valObj = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                scanObjectForMedia(valObj, depth + 1, visited, foundFiles, foundUrls, coverJpegCandidates)
                if (visited.size >= SCAN_VISITED_LIMIT) return
            }
            cur = cur.superclass
            steps++
        }
    }

    private fun inspectStringForMedia(
        raw: String,
        foundFiles: MutableSet<File>,
        foundUrls: MutableSet<String>,
        coverJpegCandidates: MutableSet<File>
    ) {
        if (raw.length < 6 || raw.length > 2048) return
        val lower = raw.lowercase(Locale.ROOT)
        if (raw.startsWith("/")) {
            if (isVideoCacheFileName(lower)) {
                foundFiles += File(raw)
            } else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".cnt")) {
                coverJpegCandidates += File(raw)
            }
        } else if (isLikelyLivePhotoVideoUrl(raw)) {
            foundUrls += raw
        }
    }

    internal fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    internal fun isLivePhotoDurationValid(durationMs: Long): Boolean =
        durationMs in MIN_DURATION_MS..MAX_DURATION_MS

    internal fun isAspectRatioCompatible(
        viewW: Int,
        viewH: Int,
        videoW: Int,
        videoH: Int,
        rotationDeg: Int = 0,
        maxRelDiff: Double = MAX_REL_ASPECT_DIFF
    ): Boolean {
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return false
        val normRot = ((rotationDeg % 360) + 360) % 360
        val effW = if (normRot == 90 || normRot == 270) videoH else videoW
        val effH = if (normRot == 90 || normRot == 270) videoW else videoH
        val viewRatio = viewW.toDouble() / viewH.toDouble()
        val videoRatio = effW.toDouble() / effH.toDouble()
        val relDiff = abs(viewRatio - videoRatio) / max(viewRatio, videoRatio)
        return relDiff <= maxRelDiff
    }

    internal fun extractVideoTokensFromUrl(url: String): Set<String> {
        val tokens = LinkedHashSet<String>()
        val noQuery = url.substringBefore('?')
        val lastSeg = noQuery.substringAfterLast('/').substringBefore('.')
        if (lastSeg.length >= 6) {
            tokens += lastSeg
        }
        tokens += md5Hex(url)
        if ('?' in url) {
            tokens += md5Hex(noQuery)
        }
        return tokens
    }
}
