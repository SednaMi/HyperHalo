package com.hyperhalo.xposed

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import com.hyperhalo.core.MotionPhotoMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.lang.ref.Reference
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Extracts original-quality Images (`pbs.twimg.com/media/<id>`) and GIFs
 * (`video.twimg.com/tweet_video/<token>.mp4` -> real `GIF89a`) from X (`com.twitter.android` v12.x+).
 *
 * Verified against X 12.53.0-prod.01 architecture:
 * - Single-Activity 100% Jetpack Compose UI (`com.x.android.main.MainActivity`, `ComposeView`).
 * - Coil 3 disk cache at `cache/image_cache/<sha256(url)>.1` (JPEG/PNG/GIF).
 * - AndroidX Media3 `SimpleCache` at `cache/<userId>/video-cache/{0..9}/<id>.0.<ts>.v3.exo`,
 *   indexed by `databases/exoplayer_internal.db` (`ExoPlayerCacheIndex<uid>`).
 * - Unobfuscated player/output views: `androidx.media3.ui.PlayerView`,
 *   `androidx.media3.exoplayer.ExoPlayer`, `com.x.media.playback.videooutput.VideoOutputSurfaceHost`,
 *   `AsyncSurfaceTextureView`, `VideoOutputSurfaceView`.
 * - R8-proof: avoids relying on minified Coil 3 / Media3 method or field names.
 */
object XMediaExtractor {

    const val PKG_X = "com.twitter.android"

    sealed class XMediaResult {
        data class Gif(val bytes: ByteArray, val source: String) : XMediaResult()
        data class Image(
            val ext: String,
            val bytes: ByteArray,
            val source: String,
            val isLowRes: Boolean = false
        ) : XMediaResult()
    }

    private const val MIN_IMAGE_BYTES = 512L
    private const val MAX_IMAGE_BYTES = 20L * 1024L * 1024L
    private const val MIN_GIF_MP4_BYTES = 4L * 1024L
    private const val MAX_GIF_MP4_BYTES = 8L * 1024L * 1024L
    private const val MAX_GIF_DURATION_MS = 30_000L
    private const val MAX_GIF_FRAMES = 32
    private const val MAX_GIF_SIDE = 360
    private const val DEFAULT_GIF_DELAY_MS = 80
    private const val MIN_COMPOSE_NODE_PX = 48f
    private const val COMPOSE_VISIT_LIMIT = 600
    private const val OBJECT_SCAN_LIMIT = 140
    private const val IMAGE_CONNECT_TIMEOUT_MS = 1000
    private const val IMAGE_READ_TIMEOUT_MS = 1500
    private const val GIF_CONNECT_TIMEOUT_MS = 2500
    private const val GIF_READ_TIMEOUT_MS = 3500
    internal const val TWEET_VIDEO_CACHE_TTL_MS = 15_000L
    private const val MAIN_THREAD_PLAYER_LOOKUP_TIMEOUT_MS = 80L

    private val PBS_MEDIA_REGEX = Regex(
        """https?://pbs\.twimg\.com/media/([A-Za-z0-9_-]+)(?:\.([a-zA-Z0-9]+))?(?::([a-zA-Z0-9]+))?(?:\?[^\s"'<>\\)\]]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val TWEET_VIDEO_URL_REGEX = Regex(
        """https?://video\.twimg\.com/tweet_video/([A-Za-z0-9_-]+)\.mp4(?:\?[^\s"'<>\\)\]]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val TWEET_VIDEO_THUMB_REGEX = Regex(
        """https?://pbs\.twimg\.com/tweet_video_thumb/([A-Za-z0-9_-]+)(?:\.(?:jpg|jpeg|png|webp))?(?:\?[^\s"'<>\\)\]]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val UID_HEX_REGEX = Regex("""^[0-9a-fA-F]{8,32}$""")
    private val EXO_TABLE_NAME_REGEX = Regex("""^ExoPlayerCacheIndex[A-Za-z0-9_]*$""")
    private val EXO_LEN_MARKER = "exo_len".toByteArray(Charsets.US_ASCII)

    private val gifCacheLock = Any()
    private val encodedGifCache = AnimatedMediaExtractor.ByteBoundedLruCache<String>(
        maxEntries = 6,
        maxTotalBytes = 6 * 1024 * 1024
    )
    private val tweetVideoCacheLock = Any()
    private val uiCachedTweetVideoUrls = WeakHashMap<View, Pair<String, Long>>()
    @Volatile
    private var lastUiTweetVideoUrl: Pair<String, Long>? = null
    @Volatile
    private var lastResolvedMediaUrlValue: String = ""
    @Volatile
    private var lastGifErrorValue: String = ""

    private fun safeUptimeMs(): Long =
        runCatching { SystemClock.uptimeMillis() }.getOrDefault(0L)

    internal fun cacheTweetVideoUrlForView(
        view: View,
        url: String,
        nowMs: Long = safeUptimeMs()
    ) {
        if (!isTweetVideoGifUrl(url)) return
        synchronized(tweetVideoCacheLock) {
            uiCachedTweetVideoUrls[view] = url to nowMs
            lastUiTweetVideoUrl = url to nowMs
        }
        lastResolvedMediaUrlValue = url
    }

    internal fun getCachedTweetVideoUrl(
        view: View,
        nowMs: Long = safeUptimeMs()
    ): String? {
        synchronized(tweetVideoCacheLock) {
            val entry = uiCachedTweetVideoUrls[view] ?: return null
            val ageMs = nowMs - entry.second
            if (ageMs in 0L..TWEET_VIDEO_CACHE_TTL_MS) {
                return entry.first
            }
            uiCachedTweetVideoUrls.remove(view)
            return null
        }
    }

    internal fun lastUiTweetVideoUrlOrNull(nowMs: Long = safeUptimeMs()): String? {
        val entry = lastUiTweetVideoUrl ?: return null
        val ageMs = nowMs - entry.second
        return if (ageMs in 0L..TWEET_VIDEO_CACHE_TTL_MS) entry.first else null
    }

    internal fun lastResolvedMediaUrl(): String = lastResolvedMediaUrlValue

    internal fun lastGifError(): String = lastGifErrorValue

    internal fun setGifErrorForTest(err: String) {
        lastGifErrorValue = err
    }

    internal fun clearTweetVideoUrlCacheForTest() {
        synchronized(tweetVideoCacheLock) {
            uiCachedTweetVideoUrls.clear()
            lastUiTweetVideoUrl = null
        }
        lastResolvedMediaUrlValue = ""
        lastGifErrorValue = ""
    }

    internal fun resolveTweetVideoUrlForExtract(
        view: View,
        nowMs: Long = safeUptimeMs(),
        mainThreadLookup: () -> String?
    ): String? {
        getCachedTweetVideoUrl(view, nowMs)?.let { cached ->
            lastResolvedMediaUrlValue = cached
            return cached
        }
        val lookedUp = mainThreadLookup()?.takeIf { isTweetVideoGifUrl(it) } ?: return null
        cacheTweetVideoUrlForView(view, lookedUp, nowMs)
        return lookedUp
    }

    fun isSupportedPackage(pkgName: String): Boolean = pkgName == PKG_X

    internal fun isXVideoOutputClassName(clsName: String): Boolean {
        return clsName == "com.x.media.playback.videooutput.AsyncSurfaceTextureView" ||
            clsName == "com.x.media.playback.videooutput.VideoOutputSurfaceView" ||
            clsName == "com.x.media.playback.videooutput.VideoOutputSurfaceHost" ||
            clsName == "androidx.media3.ui.PlayerView" ||
            clsName.startsWith("com.x.media.playback.videooutput.")
    }

    internal fun isComposeHostClassName(clsName: String): Boolean {
        return clsName == "androidx.compose.ui.platform.ComposeView" ||
            clsName.contains("AndroidComposeView")
    }

    fun isXVideoOutputView(view: View): Boolean {
        if (view is TextureView || view is SurfaceView) return true
        return isXVideoOutputClassName(view.javaClass.name)
    }

    fun isXComposeHostView(view: View): Boolean {
        val name = view.javaClass.name
        if (isComposeHostClassName(name)) return true
        val parentName = (view.parent as? View)?.javaClass?.name.orEmpty()
        return parentName == "androidx.compose.ui.platform.ComposeView"
    }

    fun isXCaptureTargetView(view: View): Boolean =
        isXVideoOutputView(view) || isXComposeHostView(view)

    internal data class MediaProbeResult(
        val hit: Boolean,
        val strategy: String,
        val summary: String
    )

    /**
     * Fast non-I/O probe returning whether an X Compose host has a placed media node at
     * `(touchX, touchY)` plus a compact single-line diagnostic summary.
     */
    internal fun probeComposeMediaAtPoint(view: View, touchX: Float, touchY: Float): MediaProbeResult {
        val composeHost = findComposeHostForView(view)
            ?: return MediaProbeResult(false, "none", "composeHost=null")
        return runCatching {
            val stats = ComposeProbeStats()
            val hints = hitTestComposeMedia(
                composeHost = composeHost,
                touchX = touchX,
                touchY = touchY,
                isCancelled = { false },
                checkDiskFiles = false,
                probeStats = stats
            )
            val summary = stats.toSummary(hints)
            MediaProbeResult(
                hit = hints != null,
                strategy = stats.hitStrategy,
                summary = summary
            )
        }.getOrElse { err ->
            MediaProbeResult(false, "error", "err=${err.javaClass.simpleName}")
        }
    }

    /**
     * Fast non-I/O UI-thread check returning the `tweet_video` GIF URL for an X video/GIF output
     * view hierarchy, caching `view -> (url, uptimeMs)` so background extraction never touches
     * `ExoPlayer` off the main thread.
     */
    fun extractTweetVideoUrlOnUiThread(view: View): String? {
        if (!isXVideoOutputView(view) && view !is ViewGroup) return null
        return runCatching {
            extractTweetVideoUrlFromPlayerHierarchy(view, checkDiskFiles = false)?.also { url ->
                cacheTweetVideoUrlForView(view, url)
            }
        }.getOrNull()
    }

    /**
     * Fast non-I/O check whether an X video/GIF output view hierarchy exposes a `tweet_video` GIF URL.
     */
    fun hasTweetVideoGifAtView(view: View): Boolean =
        extractTweetVideoUrlOnUiThread(view) != null

    /**
     * Recursively finds visible X video/GIF output views (`AsyncSurfaceTextureView`, `TextureView`,
     * `SurfaceView`, `PlayerView`, `VideoOutputSurfaceHost`) whose screen bounds contain `(touchX, touchY)`.
     */
    internal fun findVideoOutputViewsAtPoint(root: View, touchX: Float, touchY: Float): List<View> {
        val out = ArrayList<View>(4)
        val loc = IntArray(2)
        var visited = 0
        fun visit(v: View) {
            if (visited >= 300 || out.size >= 6) return
            visited++
            if (v.visibility != View.VISIBLE || v.alpha <= 0.01f) return
            v.getLocationOnScreen(loc)
            val l = loc[0].toFloat()
            val t = loc[1].toFloat()
            val r = l + v.width
            val b = t + v.height
            if (touchX < l || touchX > r || touchY < t || touchY > b) return
            if (v is ViewGroup) {
                for (i in v.childCount - 1 downTo 0) {
                    v.getChildAt(i)?.let { visit(it) }
                }
            }
            if (isXVideoOutputView(v) && v.width >= MIN_COMPOSE_NODE_PX && v.height >= MIN_COMPOSE_NODE_PX) {
                out += v
            }
        }
        visit(root)
        return out
    }

    /**
     * Fast non-I/O check whether an X Compose host has a placed media node at `(touchX, touchY)`.
     */
    fun hasComposeMediaAtPoint(view: View, touchX: Float, touchY: Float): Boolean =
        probeComposeMediaAtPoint(view, touchX, touchY).hit

    /**
     * Main entry point for X (`com.twitter.android`) extraction at screen coordinates `(touchX, touchY)`.
     * Never throws; returns `null` when the touched area is not an X image or X GIF (`tweet_video`).
     */
    fun extractAtPoint(
        view: View,
        appCtx: Context,
        touchX: Float,
        touchY: Float,
        allowNetworkUpgrade: Boolean = true,
        isCancelled: () -> Boolean = { false }
    ): XMediaResult? {
        if (isCancelled()) return null
        val ctx = appCtx.applicationContext ?: appCtx

        // 1. Video/GIF player view path (AsyncSurfaceTextureView / VideoOutputSurfaceView / PlayerView)
        if (isXVideoOutputView(view)) {
            val tweetVideoUrl = resolveTweetVideoUrlForExtract(view) {
                extractTweetVideoUrlFromPlayerHierarchyOnMainThread(view, checkDiskFiles = false)
            }
            if (tweetVideoUrl != null) {
                lastResolvedMediaUrlValue = tweetVideoUrl
                return extractGifFromTweetVideoUrl(
                    appCtx = ctx,
                    tweetVideoUrl = tweetVideoUrl,
                    allowNetwork = allowNetworkUpgrade,
                    isCancelled = isCancelled
                )
            }
            // Do not misclassify regular X videos (amplify_video / ext_tw_video) as GIFs.
            return null
        }

        // 2. Jetpack Compose host view hit-test path (timeline + fullscreen gallery + paused GIF thumb)
        val composeHost = findComposeHostForView(view)
        if (composeHost != null) {
            val hit = hitTestComposeMedia(composeHost, touchX, touchY, isCancelled = isCancelled)
            if (hit != null && !isCancelled()) {
                // 2a. Direct tweet_video URL or paused tweet_video_thumb -> X GIF pipeline
                val gifUrl = hit.tweetVideoUrls.firstOrNull()
                    ?: hit.thumbUrls.firstNotNullOfOrNull { deriveTweetVideoUrlFromThumb(it) }
                if (gifUrl != null) {
                    lastResolvedMediaUrlValue = gifUrl
                    extractGifFromTweetVideoUrl(
                        appCtx = ctx,
                        tweetVideoUrl = gifUrl,
                        allowNetwork = allowNetworkUpgrade,
                        isCancelled = isCancelled
                    )?.let { return it }
                }

                // 2b. Subsampling / direct cached image file
                for (file in hit.files) {
                    if (isCancelled()) return null
                    readCachedImageFile(file, "x-file")?.let {
                        lastResolvedMediaUrlValue = file.name
                        return it
                    }
                }

                // 2c. Coil 3 image_cache lookup + optional name=orig upgrade
                if (hit.imageUrls.isNotEmpty()) {
                    lastResolvedMediaUrlValue = hit.imageUrls.first()
                    extractImageFromPbsUrls(
                        appCtx = ctx,
                        urls = hit.imageUrls,
                        fallbackBitmap = hit.bitmap,
                        allowNetworkUpgrade = allowNetworkUpgrade,
                        isCancelled = isCancelled
                    )?.let { return it }
                }

                // 2d. In-memory Compose ImageBitmap fallback
                hit.bitmap?.let { bmp ->
                    encodeBitmapToImageResult(bmp, "x-compose-bitmap")?.let {
                        lastResolvedMediaUrlValue = "compose-bitmap"
                        return it
                    }
                }
            }
        }

        // 3. Fallback: scan view's own object graph (e.g. if an ImageView/interop view holds a pbs URL)
        val fallbackMedia = scanObjectForXMedia(view, maxDepth = 4)
        val fallbackGif = fallbackMedia.tweetVideoUrls.firstOrNull()
            ?: fallbackMedia.thumbUrls.firstNotNullOfOrNull { deriveTweetVideoUrlFromThumb(it) }
        if (fallbackGif != null && !isCancelled()) {
            lastResolvedMediaUrlValue = fallbackGif
            extractGifFromTweetVideoUrl(
                appCtx = ctx,
                tweetVideoUrl = fallbackGif,
                allowNetwork = allowNetworkUpgrade,
                isCancelled = isCancelled
            )?.let { return it }
        }
        if (fallbackMedia.imageUrls.isNotEmpty() && !isCancelled()) {
            lastResolvedMediaUrlValue = fallbackMedia.imageUrls.first()
            extractImageFromPbsUrls(
                appCtx = ctx,
                urls = fallbackMedia.imageUrls,
                fallbackBitmap = fallbackMedia.bitmap,
                allowNetworkUpgrade = allowNetworkUpgrade,
                isCancelled = isCancelled
            )?.let { return it }
        }
        return null
    }

    // ---- Pure URL, Hash, and Cache Key Utilities (JVM-testable) ----

    internal fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    internal fun isTweetVideoGifUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase(Locale.US)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if ("amplify_video" in lower || "ext_tw_video" in lower) return false
        if (".m3u8" in lower || ".m4s" in lower) return false
        return TWEET_VIDEO_URL_REGEX.matches(url.trim())
    }

    internal fun deriveTweetVideoUrlFromThumb(thumbUrl: String): String? {
        if (thumbUrl.isBlank()) return null
        val match = TWEET_VIDEO_THUMB_REGEX.matchEntire(thumbUrl.trim()) ?: return null
        val token = match.groupValues[1]
        if (token.isBlank()) return null
        return "https://video.twimg.com/tweet_video/$token.mp4"
    }

    internal fun isPbsImageUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase(Locale.US)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if ("pbs.twimg.com/tweet_video_thumb/" in lower) return false
        if ("pbs.twimg.com/profile_images/" in lower) return false
        if ("pbs.twimg.com/emoji/" in lower) return false
        return PBS_MEDIA_REGEX.matches(url.trim())
    }

    internal fun isLowResPbsVariant(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return "name=small" in lower ||
            "name=360x360" in lower ||
            "name=240x240" in lower ||
            "name=thumb" in lower ||
            "name=120x120" in lower ||
            lower.endsWith(":small") ||
            lower.endsWith(":thumb")
    }

    internal fun buildPbsOriginalUpgradeUrls(url: String): List<String> {
        val trimmed = url.trim()
        val match = PBS_MEDIA_REGEX.matchEntire(trimmed) ?: return listOf(trimmed)
        val mediaId = match.groupValues[1]
        val pathExt = match.groupValues[2].lowercase(Locale.US)
        val query = trimmed.substringAfter('?', "")
        val queryFormat = Regex("""(?:^|&)format=([a-zA-Z0-9]+)""")
            .find(query)?.groupValues?.getOrNull(1)?.lowercase(Locale.US).orEmpty()
        val fmt = when {
            queryFormat in setOf("jpg", "jpeg", "png", "webp") -> if (queryFormat == "jpeg") "jpg" else queryFormat
            pathExt in setOf("jpg", "jpeg", "png", "webp") -> if (pathExt == "jpeg") "jpg" else pathExt
            else -> "jpg"
        }
        val out = LinkedHashSet<String>(8)
        out += "https://pbs.twimg.com/media/$mediaId?format=$fmt&name=orig"
        out += "https://pbs.twimg.com/media/$mediaId?format=$fmt&name=4096x4096"
        out += "https://pbs.twimg.com/media/$mediaId?format=$fmt&name=large"
        out += "https://pbs.twimg.com/media/$mediaId?format=$fmt&name=900x900"
        out += "https://pbs.twimg.com/media/$mediaId?format=$fmt&name=medium"
        out += trimmed
        out += "https://pbs.twimg.com/media/$mediaId.$fmt"
        return out.toList()
    }

    internal fun resolveCoil3DiskCacheFile(cacheDir: File, url: String): File? {
        val imageCacheDir = File(cacheDir, "image_cache")
        if (!imageCacheDir.isDirectory) return null
        val file = File(imageCacheDir, "${sha256Hex(url)}.1")
        return if (file.isFile && file.length() in MIN_IMAGE_BYTES..MAX_IMAGE_BYTES) file else null
    }

    /**
     * Parses Media3 `DefaultContentMetadata` BLOB from `ExoPlayerCacheIndex<uid>.metadata`
     * to extract the 64-bit `exo_len` content length (big-endian int64 after `"exo_len"` + 4B len 8).
     */
    internal fun parseExoMetadataContentLength(metadataBlob: ByteArray?): Long {
        if (metadataBlob == null || metadataBlob.size < EXO_LEN_MARKER.size + 12) return -1L
        val limit = metadataBlob.size - (EXO_LEN_MARKER.size + 12)
        for (i in 0..limit) {
            var matched = true
            for (j in EXO_LEN_MARKER.indices) {
                if (metadataBlob[i + j] != EXO_LEN_MARKER[j]) {
                    matched = false
                    break
                }
            }
            if (!matched) continue
            val lenOff = i + EXO_LEN_MARKER.size
            val valLen = ((metadataBlob[lenOff].toInt() and 0xFF) shl 24) or
                ((metadataBlob[lenOff + 1].toInt() and 0xFF) shl 16) or
                ((metadataBlob[lenOff + 2].toInt() and 0xFF) shl 8) or
                (metadataBlob[lenOff + 3].toInt() and 0xFF)
            if (valLen != 8) continue
            val vOff = lenOff + 4
            var value = 0L
            for (b in 0 until 8) {
                value = (value shl 8) or (metadataBlob[vOff + b].toLong() and 0xFFL)
            }
            if (value > 0L) return value
        }
        return -1L
    }

    /**
     * Discovers all `<cacheDir>/<userId>/video-cache` directories and their Media3 cache `<uid>`
     * from `<uid>.uid` files, ordered by most recently modified first.
     */
    internal fun discoverVideoCacheDirsWithUid(cacheDir: File): List<Pair<File, String>> {
        if (!cacheDir.isDirectory) return emptyList()
        val found = ArrayList<Pair<File, String>>(4)
        val topChildren = cacheDir.listFiles() ?: return emptyList()
        for (child in topChildren) {
            if (!child.isDirectory) continue
            val videoCacheDir = if (child.name == "video-cache") {
                child
            } else {
                File(child, "video-cache").takeIf { it.isDirectory }
            } ?: continue
            val uidFile = videoCacheDir.listFiles { f ->
                f.isFile && f.name.endsWith(".uid")
            }?.firstOrNull() ?: continue
            val uid = uidFile.name.removeSuffix(".uid")
            if (UID_HEX_REGEX.matches(uid)) {
                found += videoCacheDir to uid
            }
        }
        return found.sortedByDescending { (dir, _) -> dir.lastModified() }
    }

    /**
     * Discovers all `<cacheDir>/<userId>/video-cache` directories even if a `.uid` marker file is absent,
     * ordered by most recently modified first.
     */
    internal fun discoverAllVideoCacheDirs(cacheDir: File): List<File> {
        if (!cacheDir.isDirectory) return emptyList()
        val found = ArrayList<File>(4)
        val topChildren = cacheDir.listFiles() ?: return emptyList()
        for (child in topChildren) {
            if (!child.isDirectory) continue
            val videoCacheDir = if (child.name == "video-cache") {
                child
            } else {
                File(child, "video-cache").takeIf { it.isDirectory }
            } ?: continue
            found += videoCacheDir
        }
        return found.sortedByDescending { it.lastModified() }
    }

    internal fun matchExoCacheIndexTableName(name: String?): Boolean =
        !name.isNullOrBlank() && EXO_TABLE_NAME_REGEX.matches(name)

    internal fun buildExoLookupKeys(tweetVideoUrl: String): Pair<List<String>, String?> {
        val trimmed = tweetVideoUrl.trim()
        val exact = if ('?' in trimmed) {
            listOf(trimmed, trimmed.substringBefore('?'))
        } else {
            listOf(trimmed)
        }
        val token = TWEET_VIDEO_URL_REGEX.matchEntire(trimmed)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
        val likePattern = token?.let { "%/tweet_video/$it.mp4%" }
        return exact to likePattern
    }

    internal fun isAcceptableGifMp4Inspection(inspection: MotionPhotoMuxer.Mp4Inspection): Boolean {
        if (!inspection.isPlayableMotionPhotoMp4) return false
        if (inspection.durationMs > MAX_GIF_DURATION_MS) return false
        return true
    }

    internal fun isValidGif89aBytes(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < 64) return false
        return bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            bytes[4] == '9'.code.toByte() &&
            bytes[5] == 'a'.code.toByte()
    }

    /**
     * Locates a complete single-file progressive `.v3.exo` MP4 for Media3 [contentId] starting at offset 0.
     */
    internal fun findExoCacheFileForId(
        videoCacheDir: File,
        contentId: Long,
        expectedLen: Long = -1L
    ): File? = findExoCacheFileForIdWithReason(videoCacheDir, contentId, expectedLen).first

    internal fun findExoCacheFileForIdWithReason(
        videoCacheDir: File,
        contentId: Long,
        expectedLen: Long = -1L
    ): Pair<File?, String> {
        if (!videoCacheDir.isDirectory || contentId < 0L) return null to "exoMiss:badDir"
        val prefix = "$contentId.0."
        val candidates = ArrayList<File>(4)
        fun scanDir(dir: File) {
            dir.listFiles { f ->
                f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".v3.exo")
            }?.forEach { candidates += it }
        }
        // Media3 SimpleCache shards into 0..9 subdirectories
        for (bucket in 0..9) {
            val sub = File(videoCacheDir, bucket.toString())
            if (sub.isDirectory) scanDir(sub)
        }
        scanDir(videoCacheDir)
        if (candidates.isEmpty()) return null to "exoMiss:$contentId"

        val ordered = candidates.sortedByDescending { it.lastModified() }
        var lastFail = "exoMiss:$contentId"
        for (file in ordered) {
            val len = file.length()
            if (len !in MIN_GIF_MP4_BYTES..MAX_GIF_MP4_BYTES) {
                lastFail = "inspectFail:len=$len"
                continue
            }
            if (expectedLen > 0L && len < expectedLen) {
                lastFail = "inspectFail:trunc=$len<$expectedLen"
                continue
            }
            val inspection = MotionPhotoMuxer.inspectMp4File(file)
            if (!inspection.isPlayableMotionPhotoMp4) {
                lastFail = "inspectFail:${MotionPhotoMuxer.describePlayabilityFailure(inspection)}"
                continue
            }
            if (inspection.durationMs > MAX_GIF_DURATION_MS) {
                lastFail = "inspectFail:dur=${inspection.durationMs}"
                continue
            }
            return file to ""
        }
        return null to lastFail
    }

    // ---- Image Extraction (Coil 3 Disk Cache + Optional orig Upgrade) ----

    private fun extractImageFromPbsUrls(
        appCtx: Context,
        urls: List<String>,
        fallbackBitmap: Bitmap?,
        allowNetworkUpgrade: Boolean,
        isCancelled: () -> Boolean
    ): XMediaResult? {
        val cacheDir = runCatching { appCtx.cacheDir }.getOrNull()
        var bestCachedFile: File? = null
        var bestCachedUrl = ""
        var bestCachedIsLowRes = true

        // Tier 1: 0ms local Coil 3 disk cache check across orig/large/900x900/medium/exact variants
        if (cacheDir != null) {
            for (rawUrl in urls) {
                if (isCancelled()) return null
                val variants = buildPbsOriginalUpgradeUrls(rawUrl)
                for (variant in variants) {
                    val cached = resolveCoil3DiskCacheFile(cacheDir, variant) ?: continue
                    val lowRes = isLowResPbsVariant(variant)
                    if (!lowRes) {
                        readCachedImageFile(cached, "x-coil-cache:${variant.substringAfter("name=", "orig")}")
                            ?.let { return it }
                    } else if (bestCachedFile == null || cached.length() > bestCachedFile.length()) {
                        bestCachedFile = cached
                        bestCachedUrl = variant
                        bestCachedIsLowRes = true
                    }
                }
            }
        }

        // Tier 2: Optional bounded HTTPS upgrade to name=orig when disk only has a small/360x360 variant
        if (allowNetworkUpgrade && !isCancelled() && (bestCachedFile == null || bestCachedIsLowRes)) {
            val origUrl = buildPbsOriginalUpgradeUrls(urls.first()).firstOrNull()
            if (origUrl != null) {
                val downloaded = downloadBoundedBytes(
                    url = origUrl,
                    maxBytes = MAX_IMAGE_BYTES,
                    connectTimeoutMs = IMAGE_CONNECT_TIMEOUT_MS,
                    readTimeoutMs = IMAGE_READ_TIMEOUT_MS,
                    isCancelled = isCancelled
                )
                if (downloaded != null && downloaded.size >= MIN_IMAGE_BYTES) {
                    parseImageOrGifBytes(downloaded, "x-pbs-orig")?.let { result ->
                        val cachedLen = bestCachedFile?.length() ?: 0L
                        val downloadedLen = when (result) {
                            is XMediaResult.Gif -> result.bytes.size.toLong()
                            is XMediaResult.Image -> result.bytes.size.toLong()
                        }
                        if (downloadedLen >= cachedLen) {
                            return result
                        }
                    }
                }
            }
        }

        // Fall back cleanly to local cached file (works offline / without proxy)
        if (bestCachedFile != null && !isCancelled()) {
            readCachedImageFile(
                bestCachedFile,
                "x-coil-cache:${bestCachedUrl.substringAfter("name=", "cached")}",
                isLowRes = bestCachedIsLowRes
            )?.let { return it }
        }

        // Final fallback: in-memory Compose Bitmap
        if (fallbackBitmap != null && !isCancelled()) {
            return encodeBitmapToImageResult(fallbackBitmap, "x-compose-bitmap", isLowRes = true)
        }
        return null
    }

    private fun readCachedImageFile(file: File, source: String, isLowRes: Boolean = false): XMediaResult? {
        if (!file.isFile || file.length() !in MIN_IMAGE_BYTES..MAX_IMAGE_BYTES) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        return parseImageOrGifBytes(bytes, source, isLowRes)
    }

    internal fun parseImageOrGifBytes(bytes: ByteArray, source: String, isLowRes: Boolean = false): XMediaResult? {
        if (bytes.size < 16) return null
        val animFmt = AnimatedMediaExtractor.detectContainerFormat(bytes)
        if (animFmt == "gif") {
            return XMediaResult.Gif(bytes, "$source:gif")
        }
        val staticExt = AnimatedMediaExtractor.detectStaticOriginalImageExt(bytes) ?: return null
        return XMediaResult.Image(staticExt, bytes, source, isLowRes = isLowRes)
    }

    private fun encodeBitmapToImageResult(
        bitmap: Bitmap,
        source: String,
        isLowRes: Boolean = false
    ): XMediaResult? {
        if (bitmap.isRecycled || bitmap.width <= 1 || bitmap.height <= 1) return null
        return runCatching {
            val (outW, outH) = computeCaptureTargetSize(bitmap.width, bitmap.height)
            var swCopy: Bitmap? = null
            var scaled: Bitmap? = null
            try {
                val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
                    bitmap.copy(Bitmap.Config.ARGB_8888, false)?.also { swCopy = it } ?: return@runCatching null
                } else {
                    bitmap
                }
                val sized = if (readable.width != outW || readable.height != outH) {
                    Bitmap.createScaledBitmap(readable, outW, outH, true).also {
                        if (it !== readable) scaled = it
                    }
                } else {
                    readable
                }
                val baos = ByteArrayOutputStream()
                val ok = sized.compress(Bitmap.CompressFormat.JPEG, 96, baos)
                if (!ok) return@runCatching null
                val bytes = baos.toByteArray()
                if (bytes.size < MIN_IMAGE_BYTES) return@runCatching null
                XMediaResult.Image("jpg", bytes, source, isLowRes = isLowRes)
            } finally {
                scaled?.let { if (!it.isRecycled) it.recycle() }
                swCopy?.let { if (!it.isRecycled) it.recycle() }
            }
        }.getOrNull()
    }

    // ---- GIF Extraction (Media3 exoplayer_internal.db + .v3.exo -> GIF89a) ----

    private fun extractGifFromTweetVideoUrl(
        appCtx: Context,
        tweetVideoUrl: String,
        allowNetwork: Boolean,
        isCancelled: () -> Boolean
    ): XMediaResult.Gif? {
        lastGifErrorValue = ""
        if (!isTweetVideoGifUrl(tweetVideoUrl)) {
            lastGifErrorValue = "invalidUrl"
            return null
        }
        if (isCancelled()) {
            lastGifErrorValue = "cancelled"
            return null
        }

        // O(1) RAM cache hit when dragging right after pre-extract
        synchronized(gifCacheLock) { encodedGifCache[tweetVideoUrl] }?.let { cached ->
            if (isValidGif89aBytes(cached)) {
                lastGifErrorValue = ""
                return XMediaResult.Gif(cached, "x-gif-ram")
            }
        }

        val errors = ArrayList<String>(2)

        // Tier 1: Zero-copy Media3 SimpleCache disk lookup via exoplayer_internal.db
        val (exoFile, exoErr) = lookupTweetVideoInExoDbWithReason(appCtx, tweetVideoUrl)
        if (exoFile != null && !isCancelled()) {
            val exoDurHint = MotionPhotoMuxer.inspectMp4File(exoFile).durationMs
            val (gifBytes, encErr) = encodeTweetVideoMp4ToGifWithReason(exoFile, isCancelled, exoDurHint, appCtx.cacheDir)
            if (gifBytes != null) {
                synchronized(gifCacheLock) { encodedGifCache[tweetVideoUrl] = gifBytes }
                lastGifErrorValue = ""
                return XMediaResult.Gif(gifBytes, "x-gif-exo:${exoFile.name}")
            }
            errors += encErr.ifBlank { "gifEnc:null" }
        } else if (exoFile != null && isCancelled()) {
            errors += "cancelled"
        } else if (exoErr.isNotBlank()) {
            errors += exoErr
        }

        // Tier 2: Bounded HTTPS fallback to public video.twimg.com/tweet_video/<token>.mp4
        if (allowNetwork && !isCancelled()) {
            val (mp4Bytes, dlErr) = downloadBoundedBytesWithReason(
                url = tweetVideoUrl,
                maxBytes = MAX_GIF_MP4_BYTES,
                connectTimeoutMs = GIF_CONNECT_TIMEOUT_MS,
                readTimeoutMs = GIF_READ_TIMEOUT_MS,
                isCancelled = isCancelled
            )
            if (mp4Bytes != null && mp4Bytes.size >= MIN_GIF_MP4_BYTES && !isCancelled()) {
                val tmp = runCatching { File.createTempFile("hh_x_gif_", ".mp4", appCtx.cacheDir) }.getOrNull()
                if (tmp != null) {
                    try {
                        tmp.writeBytes(mp4Bytes)
                        val inspection = MotionPhotoMuxer.inspectMp4File(tmp)
                        if (isAcceptableGifMp4Inspection(inspection) && !isCancelled()) {
                            val (gifBytes, encErr) = encodeTweetVideoMp4ToGifWithReason(
                                tmp,
                                isCancelled,
                                inspection.durationMs,
                                appCtx.cacheDir
                            )
                            if (gifBytes != null) {
                                synchronized(gifCacheLock) { encodedGifCache[tweetVideoUrl] = gifBytes }
                                lastGifErrorValue = ""
                                return XMediaResult.Gif(gifBytes, "x-gif-dl")
                            }
                            errors += encErr.ifBlank { "gifEnc:dl" }
                        } else if (isCancelled()) {
                            errors += "cancelled"
                        } else if (!inspection.isPlayableMotionPhotoMp4) {
                            errors += "inspectFail:${MotionPhotoMuxer.describePlayabilityFailure(inspection)}"
                        } else {
                            errors += "inspectFail:dur=${inspection.durationMs}"
                        }
                    } finally {
                        runCatching { tmp.delete() }
                    }
                } else {
                    errors += "dlFail:tmp"
                }
            } else if (isCancelled()) {
                errors += "cancelled"
            } else {
                errors += if (mp4Bytes == null) "dlFail:${dlErr.ifBlank { "null" }}" else "dlFail:len=${mp4Bytes.size}"
            }
        } else if (isCancelled()) {
            if ("cancelled" !in errors) errors += "cancelled"
        } else if (!allowNetwork) {
            errors += "dlFail:disabled"
        }

        lastGifErrorValue = errors.joinToString("|").ifBlank { "unknown" }
        return null
    }

    private fun lookupTweetVideoInExoDbWithReason(appCtx: Context, tweetVideoUrl: String): Pair<File?, String> {
        val cacheDir = runCatching { appCtx.cacheDir }.getOrNull() ?: return null to "dbMiss:noCache"
        val dbFile = runCatching { appCtx.getDatabasePath("exoplayer_internal.db") }.getOrNull()
        if (dbFile == null || !dbFile.isFile) return null to "dbMiss:noFile"
        val videoCacheDirs = discoverAllVideoCacheDirs(cacheDir)
        if (videoCacheDirs.isEmpty()) return null to "dbMiss:noDir"

        val (exactKeys, likePattern) = buildExoLookupKeys(tweetVideoUrl)

        fun queryDatabaseFile(targetDb: File): Pair<File?, String> {
            var db: SQLiteDatabase? = null
            return try {
                db = SQLiteDatabase.openDatabase(
                    targetDb.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                )
                val tableNames = ArrayList<String>(4)
                db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'ExoPlayerCacheIndex%'",
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0)
                        if (matchExoCacheIndexTableName(name)) {
                            tableNames += name
                        }
                    }
                }
                if (tableNames.isEmpty()) return null to "dbMiss:noTables"

                val matchedRows = ArrayList<Pair<Long, Long>>(4)
                for (tableName in tableNames) {
                    for (key in exactKeys) {
                        runCatching {
                            db.rawQuery(
                                "SELECT id, metadata FROM $tableName WHERE key = ? LIMIT 5",
                                arrayOf(key)
                            ).use { cursor ->
                                while (cursor.moveToNext()) {
                                    val id = cursor.getLong(0)
                                    val meta = if (!cursor.isNull(1)) cursor.getBlob(1) else null
                                    matchedRows += id to parseExoMetadataContentLength(meta)
                                }
                            }
                        }
                    }
                    if (likePattern != null) {
                        runCatching {
                            db.rawQuery(
                                "SELECT id, metadata FROM $tableName WHERE key LIKE ? LIMIT 5",
                                arrayOf(likePattern)
                            ).use { cursor ->
                                while (cursor.moveToNext()) {
                                    val id = cursor.getLong(0)
                                    val meta = if (!cursor.isNull(1)) cursor.getBlob(1) else null
                                    val pair = id to parseExoMetadataContentLength(meta)
                                    if (matchedRows.none { it.first == pair.first }) {
                                        matchedRows += pair
                                    }
                                }
                            }
                        }
                    }
                }

                if (matchedRows.isEmpty()) return null to "dbMiss:noRow"

                var lastExoFail = "exoMiss"
                for ((id, expectedLen) in matchedRows) {
                    for (videoCacheDir in videoCacheDirs) {
                        val (file, reason) = findExoCacheFileForIdWithReason(videoCacheDir, id, expectedLen)
                        if (file != null) return file to ""
                        if (reason.isNotBlank() && lastExoFail == "exoMiss") {
                            lastExoFail = reason
                        } else if (reason.startsWith("inspectFail:")) {
                            lastExoFail = reason
                        }
                    }
                }
                null to lastExoFail
            } catch (t: Throwable) {
                null to "dbMiss:open:${t.javaClass.simpleName}"
            } finally {
                runCatching { db?.close() }
            }
        }

        // First attempt direct read-only query against exoplayer_internal.db
        val directRes = queryDatabaseFile(dbFile)
        if (directRes.first != null) return directRes

        // Fallback: copy rollback-journal DB to a temp file in cacheDir to sidestep lock/busy/RO contention with X
        if (directRes.second.startsWith("dbMiss:open:") || directRes.second == "dbMiss:noTables") {
            val tmpDb = runCatching { File.createTempFile("hh_x_exo_", ".db", cacheDir) }.getOrNull()
            if (tmpDb != null) {
                try {
                    dbFile.inputStream().use { input ->
                        tmpDb.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    val copyRes = queryDatabaseFile(tmpDb)
                    if (copyRes.first != null) return copyRes
                    return null to copyRes.second
                } catch (_: Throwable) {
                    // Fall through to returning directRes
                } finally {
                    runCatching { tmpDb.delete() }
                    runCatching { File(tmpDb.absolutePath + "-journal").delete() }
                    runCatching { File(tmpDb.absolutePath + "-wal").delete() }
                    runCatching { File(tmpDb.absolutePath + "-shm").delete() }
                }
            }
        }

        return directRes
    }

    internal data class ArgbFrame(
        val pixels: IntArray,
        val width: Int,
        val height: Int
    )

    internal fun formatMmrFailureDiag(
        mmrFrames: Int,
        metaDurMs: Long,
        metaFrames: Int,
        rawNulls: Int,
        scaleNulls: Int,
        rawCfg: String = "",
        firstErr: String = "",
        mcDiag: String = ""
    ): String {
        val sb = StringBuilder(96)
        sb.append("mmrFrames:").append(mmrFrames)
        sb.append("(d=").append(metaDurMs)
        sb.append(",f=").append(metaFrames)
        sb.append(",rn=").append(rawNulls)
        sb.append(",sn=").append(scaleNulls)
        if (rawCfg.isNotBlank()) {
            sb.append(",cfg=").append(sanitizeDiagText(rawCfg, 24))
        }
        if (firstErr.isNotBlank()) {
            sb.append(",err=").append(sanitizeDiagText(firstErr, 60))
        }
        if (mcDiag.isNotBlank()) {
            sb.append(",mc=").append(sanitizeDiagText(mcDiag, 60))
        }
        sb.append(')')
        return sb.toString()
    }

    private fun sanitizeDiagText(text: String, maxLen: Int): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(min(text.length, maxLen))
        var lastWasSep = false
        for (ch in text) {
            if (sb.length >= maxLen) break
            val mapped = when (ch) {
                '\r', '\n', '\t', ' ', '|', ',', '(', ')' -> {
                    if (lastWasSep) continue
                    lastWasSep = true
                    '_'
                }
                else -> {
                    lastWasSep = false
                    ch
                }
            }
            sb.append(mapped)
        }
        return sb.toString().trim('_')
    }

    private fun formatThrowableDiag(t: Throwable): String {
        val name = t.javaClass.simpleName.ifBlank { "Throwable" }
        val msg = t.message?.trim().orEmpty()
        return if (msg.isNotEmpty()) "$name:$msg" else name
    }

    /**
     * Converts a YUV_420_888 frame (with arbitrary rowStride/pixelStride and optional crop/rotation)
     * into a downscaled `ARGB_8888` pixel buffer whose longest side is at most [maxSide].
     * Pure JVM function so it can be unit tested without Android framework dependencies.
     */
    internal fun yuv420ToScaledArgb(
        yPlane: ByteArray,
        yRowStride: Int,
        yPixelStride: Int,
        uPlane: ByteArray,
        uRowStride: Int,
        uPixelStride: Int,
        vPlane: ByteArray,
        vRowStride: Int,
        vPixelStride: Int,
        srcWidth: Int,
        srcHeight: Int,
        maxSide: Int,
        rotationDeg: Int = 0,
        cropLeft: Int = 0,
        cropTop: Int = 0
    ): ArgbFrame? {
        if (srcWidth <= 0 || srcHeight <= 0 || maxSide <= 0) return null
        if (yRowStride <= 0 || yPixelStride <= 0 ||
            uRowStride <= 0 || uPixelStride <= 0 ||
            vRowStride <= 0 || vPixelStride <= 0
        ) return null
        if (cropLeft < 0 || cropTop < 0) return null
        if (yPlane.isEmpty() || uPlane.isEmpty() || vPlane.isEmpty()) return null

        val maxPx = cropLeft + srcWidth - 1
        val maxPy = cropTop + srcHeight - 1
        val maxCx = maxPx ushr 1
        val maxCy = maxPy ushr 1
        val maxYIdx = maxPy * yRowStride + maxPx * yPixelStride
        val maxUIdx = maxCy * uRowStride + maxCx * uPixelStride
        val maxVIdx = maxCy * vRowStride + maxCx * vPixelStride
        if (maxYIdx < 0 || maxYIdx >= yPlane.size ||
            maxUIdx < 0 || maxUIdx >= uPlane.size ||
            maxVIdx < 0 || maxVIdx >= vPlane.size
        ) return null

        val normRot = when ((((rotationDeg % 360) + 360) % 360 + 45) / 90 * 90 % 360) {
            90 -> 90
            180 -> 180
            270 -> 270
            else -> 0
        }
        val rotW = if (normRot == 90 || normRot == 270) srcHeight else srcWidth
        val rotH = if (normRot == 90 || normRot == 270) srcWidth else srcHeight
        val longest = max(rotW, rotH)
        val outW: Int
        val outH: Int
        if (longest > maxSide) {
            val scale = maxSide.toFloat() / longest.toFloat()
            outW = (rotW * scale).roundToInt().coerceAtLeast(1)
            outH = (rotH * scale).roundToInt().coerceAtLeast(1)
        } else {
            outW = rotW
            outH = rotH
        }

        val out = IntArray(outW * outH)
        var outIdx = 0
        for (dy in 0 until outH) {
            val ry = (((dy + 0.5f) * rotH) / outH).toInt().coerceIn(0, rotH - 1)
            for (dx in 0 until outW) {
                val rx = (((dx + 0.5f) * rotW) / outW).toInt().coerceIn(0, rotW - 1)
                val sx: Int
                val sy: Int
                when (normRot) {
                    90 -> {
                        sx = ry
                        sy = srcHeight - 1 - rx
                    }
                    180 -> {
                        sx = srcWidth - 1 - rx
                        sy = srcHeight - 1 - ry
                    }
                    270 -> {
                        sx = srcWidth - 1 - ry
                        sy = rx
                    }
                    else -> {
                        sx = rx
                        sy = ry
                    }
                }
                val px = cropLeft + sx
                val py = cropTop + sy
                val yIdx = py * yRowStride + px * yPixelStride
                val cx = px ushr 1
                val cy = py ushr 1
                val uIdx = cy * uRowStride + cx * uPixelStride
                val vIdx = cy * vRowStride + cx * vPixelStride

                val y = (yPlane[yIdx].toInt() and 0xFF) - 16
                val u = (uPlane[uIdx].toInt() and 0xFF) - 128
                val v = (vPlane[vIdx].toInt() and 0xFF) - 128
                val y1192 = 1192 * (if (y < 0) 0 else y)
                var r = (y1192 + 1634 * v) shr 10
                var g = (y1192 - 833 * v - 400 * u) shr 10
                var b = (y1192 + 2066 * u) shr 10
                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255
                out[outIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return ArgbFrame(out, outW, outH)
    }

    internal data class ParsedMp4Sample(
        val offset: Int,
        val size: Int,
        val ptsUs: Long,
        val isSync: Boolean
    )

    internal data class ParsedMp4VideoTrack(
        val mime: String,
        val width: Int,
        val height: Int,
        val rotationDeg: Int,
        val durationMs: Long,
        val csd0: ByteArray,
        val csd1: ByteArray?,
        val nalLengthSize: Int,
        val samples: List<ParsedMp4Sample>
    )

    private val MP4_CONTAINER_BOXES = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf")
    private val MP4_ZERO_FLAG_FULLBOXES = setOf(
        "ctts", "stts", "stss", "stsc", "stsz", "stco", "co64",
        "elst", "mvhd", "mdhd", "hdlr", "dref", "stsd"
    )

    private fun readU32Be(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFFL) shl 24) or
            ((buf[off + 1].toLong() and 0xFFL) shl 16) or
            ((buf[off + 2].toLong() and 0xFFL) shl 8) or
            (buf[off + 3].toLong() and 0xFFL)

    private fun readS32Be(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)

    private fun readU16Be(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun readU64Be(buf: ByteArray, off: Int): Long =
        (readU32Be(buf, off) shl 32) or readU32Be(buf, off + 4)

    private fun readFourcc(buf: ByteArray, off: Int): String =
        String(buf, off, 4, Charsets.US_ASCII)

    private fun forEachMp4ChildBox(
        buf: ByteArray,
        start: Int,
        end: Int,
        onBox: (type: String, boxStart: Int, headerSize: Int, boxEnd: Int) -> Unit
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val size32 = readU32Be(buf, pos)
            val type = readFourcc(buf, pos + 4)
            val headerSize: Int
            val boxSize: Long
            when {
                size32 == 1L -> {
                    if (pos + 16 > end) return
                    headerSize = 16
                    boxSize = readU64Be(buf, pos + 8)
                }
                size32 == 0L -> {
                    headerSize = 8
                    boxSize = (end - pos).toLong()
                }
                else -> {
                    headerSize = 8
                    boxSize = size32
                }
            }
            if (boxSize < headerSize.toLong()) return
            val boxEndLong = pos.toLong() + boxSize
            if (boxEndLong > end.toLong()) return
            val boxEnd = boxEndLong.toInt()
            onBox(type, pos, headerSize, boxEnd)
            pos = boxEnd
        }
    }

    /**
     * Patches ISO-mandated zero-flag FullBoxes (`ctts`, `stts`, `stss`, `stsc`, `stsz`, `stco`,
     * `co64`, `elst`, `mvhd`, `mdhd`, `hdlr`, `dref`, `stsd`) whose flags are unexpectedly non-zero
     * (e.g. Twitter-vork muxer writes `ctts` with `flags=0x000001`, causing AOSP `libmp4extractor`
     * to reject the entire video track). Leaves `tkhd` (`0x000003`) and `vmhd` (`0x000001`) intact.
     */
    internal fun sanitizeProgressiveMp4ForAndroidExtractor(bytes: ByteArray): Pair<ByteArray, Int> {
        if (bytes.size < 16) return bytes to 0
        var out = bytes
        var copied = false
        var patchCount = 0

        fun walk(start: Int, end: Int) {
            forEachMp4ChildBox(out, start, end) { type, boxStart, headerSize, boxEnd ->
                if (type in MP4_CONTAINER_BOXES) {
                    walk(boxStart + headerSize, boxEnd)
                } else if (type in MP4_ZERO_FLAG_FULLBOXES) {
                    val flagsOff = boxStart + headerSize + 1
                    if (flagsOff + 3 <= boxEnd) {
                        if (out[flagsOff] != 0.toByte() ||
                            out[flagsOff + 1] != 0.toByte() ||
                            out[flagsOff + 2] != 0.toByte()
                        ) {
                            if (!copied) {
                                out = bytes.copyOf()
                                copied = true
                            }
                            out[flagsOff] = 0
                            out[flagsOff + 1] = 0
                            out[flagsOff + 2] = 0
                            patchCount++
                        }
                    }
                }
            }
        }

        walk(0, bytes.size)
        return out to patchCount
    }

    private fun createSanitizedMp4TempCopy(mp4File: File, tempDir: File?): File? {
        val fileLen = mp4File.length()
        if (!mp4File.isFile || fileLen !in MIN_GIF_MP4_BYTES..MAX_GIF_MP4_BYTES) return null
        val raw = runCatching { mp4File.readBytes() }.getOrNull() ?: return null
        val (patched, patchCount) = sanitizeProgressiveMp4ForAndroidExtractor(raw)
        if (patchCount <= 0) return null
        val dir = tempDir?.takeIf { it.isDirectory } ?: mp4File.parentFile
        val tmp = runCatching { File.createTempFile("hh_x_san_", ".mp4", dir) }.getOrNull() ?: return null
        return try {
            tmp.writeBytes(patched)
            tmp
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            null
        }
    }

    private fun parseRotationFromMp4Matrix(buf: ByteArray, matrixOff: Int): Int {
        if (matrixOff + 36 > buf.size) return 0
        val a = readS32Be(buf, matrixOff)
        val b = readS32Be(buf, matrixOff + 4)
        val c = readS32Be(buf, matrixOff + 12)
        val d = readS32Be(buf, matrixOff + 16)
        return when {
            a == 0 && b > 0 && c < 0 && d == 0 -> 90
            a < 0 && b == 0 && c == 0 && d < 0 -> 180
            a == 0 && b < 0 && c > 0 && d == 0 -> 270
            else -> 0
        }
    }

    internal fun avccSampleToAnnexB(
        src: ByteArray,
        offset: Int,
        size: Int,
        nalLengthSize: Int
    ): ByteArray? {
        if (nalLengthSize !in 1..4) return null
        if (offset < 0 || size <= nalLengthSize || offset.toLong() + size.toLong() > src.size.toLong()) {
            return null
        }
        val end = offset + size
        val out = ByteArrayOutputStream(size + 32)
        var pos = offset
        var nalCount = 0
        while (pos + nalLengthSize <= end) {
            var nalLen = 0
            for (i in 0 until nalLengthSize) {
                nalLen = (nalLen shl 8) or (src[pos + i].toInt() and 0xFF)
            }
            pos += nalLengthSize
            if (nalLen <= 0 || pos.toLong() + nalLen.toLong() > end.toLong()) return null
            out.write(0)
            out.write(0)
            out.write(0)
            out.write(1)
            out.write(src, pos, nalLen)
            pos += nalLen
            nalCount++
        }
        return if (nalCount > 0) out.toByteArray() else null
    }

    private fun parseAvccCsd(buf: ByteArray, start: Int, end: Int): Triple<ByteArray, ByteArray?, Int>? {
        if (start + 7 > end) return null
        val nalLengthSize = (buf[start + 4].toInt() and 0x03) + 1
        val numSps = buf[start + 5].toInt() and 0x1F
        var pos = start + 6
        val spsOut = ByteArrayOutputStream(64)
        repeat(numSps) {
            if (pos + 2 > end) return null
            val len = readU16Be(buf, pos)
            pos += 2
            if (len <= 0 || pos + len > end) return null
            spsOut.write(0)
            spsOut.write(0)
            spsOut.write(0)
            spsOut.write(1)
            spsOut.write(buf, pos, len)
            pos += len
        }
        if (pos + 1 > end) return null
        val numPps = buf[pos].toInt() and 0xFF
        pos += 1
        val ppsOut = ByteArrayOutputStream(32)
        repeat(numPps) {
            if (pos + 2 > end) return null
            val len = readU16Be(buf, pos)
            pos += 2
            if (len <= 0 || pos + len > end) return null
            ppsOut.write(0)
            ppsOut.write(0)
            ppsOut.write(0)
            ppsOut.write(1)
            ppsOut.write(buf, pos, len)
            pos += len
        }
        val csd0 = spsOut.toByteArray()
        if (csd0.isEmpty()) return null
        val csd1 = ppsOut.toByteArray().takeIf { it.isNotEmpty() }
        return Triple(csd0, csd1, nalLengthSize)
    }

    private fun parseHvccCsd(buf: ByteArray, start: Int, end: Int): Pair<ByteArray, Int>? {
        if (start + 23 > end) return null
        val nalLengthSize = (buf[start + 21].toInt() and 0x03) + 1
        val numArrays = buf[start + 22].toInt() and 0xFF
        var pos = start + 23
        val csdOut = ByteArrayOutputStream(128)
        repeat(numArrays) {
            if (pos + 3 > end) return null
            val numNalus = readU16Be(buf, pos + 1)
            pos += 3
            repeat(numNalus) {
                if (pos + 2 > end) return null
                val len = readU16Be(buf, pos)
                pos += 2
                if (len <= 0 || pos + len > end) return null
                csdOut.write(0)
                csdOut.write(0)
                csdOut.write(0)
                csdOut.write(1)
                csdOut.write(buf, pos, len)
                pos += len
            }
        }
        val csd0 = csdOut.toByteArray()
        return if (csd0.isNotEmpty()) csd0 to nalLengthSize else null
    }

    /**
     * Pure-Kotlin progressive MP4 video track parser used as a fallback when Android's
     * `MediaExtractor` rejects a file (e.g. non-zero `ctts` flags from `Twitter-vork muxer`).
     * Intentionally ignores `ctts` FullBox flags.
     */
    internal fun parseProgressiveMp4VideoTrack(bytes: ByteArray): ParsedMp4VideoTrack? {
        if (bytes.size < 32) return null
        var moovRange: Pair<Int, Int>? = null
        forEachMp4ChildBox(bytes, 0, bytes.size) { type, boxStart, headerSize, boxEnd ->
            if (type == "moov" && moovRange == null) {
                moovRange = (boxStart + headerSize) to boxEnd
            }
        }
        val (moovStart, moovEnd) = moovRange ?: return null

        var mvhdTimescale = 0L
        var mvhdDuration = 0L
        var result: ParsedMp4VideoTrack? = null

        forEachMp4ChildBox(bytes, moovStart, moovEnd) { type, boxStart, headerSize, boxEnd ->
            val pStart = boxStart + headerSize
            if (type == "mvhd") {
                if (pStart + 20 <= boxEnd) {
                    val ver = bytes[pStart].toInt() and 0xFF
                    if (ver == 0 && pStart + 20 <= boxEnd) {
                        mvhdTimescale = readU32Be(bytes, pStart + 12)
                        mvhdDuration = readU32Be(bytes, pStart + 16)
                    } else if (ver == 1 && pStart + 32 <= boxEnd) {
                        mvhdTimescale = readU32Be(bytes, pStart + 20)
                        mvhdDuration = readU64Be(bytes, pStart + 24)
                    }
                }
            } else if (type == "trak" && result == null) {
                var tkhdW = 0
                var tkhdH = 0
                var rotationDeg = 0
                var handler = ""
                var mdhdTimescale = 0L
                var mdhdDuration = 0L
                var stsdRange: Pair<Int, Int>? = null
                var sttsRange: Pair<Int, Int>? = null
                var cttsRange: Pair<Int, Int>? = null
                var stssRange: Pair<Int, Int>? = null
                var stscRange: Pair<Int, Int>? = null
                var stszRange: Pair<Int, Int>? = null
                var stcoRange: Pair<Int, Int>? = null
                var co64Range: Pair<Int, Int>? = null

                forEachMp4ChildBox(bytes, pStart, boxEnd) { tType, tStart, tHdr, tEnd ->
                    val tp = tStart + tHdr
                    when (tType) {
                        "tkhd" -> if (tp + 4 <= tEnd) {
                            val ver = bytes[tp].toInt() and 0xFF
                            val matrixOff = if (ver == 1) tp + 52 else tp + 40
                            val whOff = if (ver == 1) tp + 88 else tp + 76
                            if (whOff + 8 <= tEnd) {
                                rotationDeg = parseRotationFromMp4Matrix(bytes, matrixOff)
                                tkhdW = (readU32Be(bytes, whOff) ushr 16).toInt()
                                tkhdH = (readU32Be(bytes, whOff + 4) ushr 16).toInt()
                            }
                        }
                        "mdia" -> forEachMp4ChildBox(bytes, tp, tEnd) { mType, mStart, mHdr, mEnd ->
                            val mp = mStart + mHdr
                            when (mType) {
                                "hdlr" -> if (mp + 12 <= mEnd) {
                                    handler = readFourcc(bytes, mp + 8)
                                }
                                "mdhd" -> if (mp + 20 <= mEnd) {
                                    val ver = bytes[mp].toInt() and 0xFF
                                    if (ver == 0 && mp + 20 <= mEnd) {
                                        mdhdTimescale = readU32Be(bytes, mp + 12)
                                        mdhdDuration = readU32Be(bytes, mp + 16)
                                    } else if (ver == 1 && mp + 32 <= mEnd) {
                                        mdhdTimescale = readU32Be(bytes, mp + 20)
                                        mdhdDuration = readU64Be(bytes, mp + 24)
                                    }
                                }
                                "minf" -> forEachMp4ChildBox(bytes, mp, mEnd) { miType, miStart, miHdr, miEnd ->
                                    if (miType == "stbl") {
                                        forEachMp4ChildBox(bytes, miStart + miHdr, miEnd) { sType, sStart, sHdr, sEnd ->
                                            val sp = sStart + sHdr
                                            when (sType) {
                                                "stsd" -> stsdRange = sp to sEnd
                                                "stts" -> sttsRange = sp to sEnd
                                                "ctts" -> cttsRange = sp to sEnd
                                                "stss" -> stssRange = sp to sEnd
                                                "stsc" -> stscRange = sp to sEnd
                                                "stsz" -> stszRange = sp to sEnd
                                                "stco" -> stcoRange = sp to sEnd
                                                "co64" -> co64Range = sp to sEnd
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (handler != "vide") return@forEachMp4ChildBox
                val (stsdS, stsdE) = stsdRange ?: return@forEachMp4ChildBox
                if (stsdS + 8 > stsdE) return@forEachMp4ChildBox
                val entryCount = readU32Be(bytes, stsdS + 4)
                if (entryCount < 1L) return@forEachMp4ChildBox

                var mime = ""
                var entryW = 0
                var entryH = 0
                var csd0: ByteArray? = null
                var csd1: ByteArray? = null
                var nalLenSize = 4
                forEachMp4ChildBox(bytes, stsdS + 8, stsdE) { eType, eStart, eHdr, eEnd ->
                    if (mime.isNotEmpty()) return@forEachMp4ChildBox
                    val ep = eStart + eHdr
                    // VisualSampleEntry fixed fields are 78 bytes after box header
                    if (ep + 78 > eEnd) return@forEachMp4ChildBox
                    when (eType) {
                        "avc1", "avc3" -> {
                            entryW = readU16Be(bytes, ep + 24)
                            entryH = readU16Be(bytes, ep + 26)
                            forEachMp4ChildBox(bytes, ep + 78, eEnd) { cType, cStart, cHdr, cEnd ->
                                if (cType == "avcC" && csd0 == null) {
                                    parseAvccCsd(bytes, cStart + cHdr, cEnd)?.let { (s0, s1, nl) ->
                                        csd0 = s0
                                        csd1 = s1
                                        nalLenSize = nl
                                        mime = "video/avc"
                                    }
                                }
                            }
                        }
                        "hvc1", "hev1" -> {
                            entryW = readU16Be(bytes, ep + 24)
                            entryH = readU16Be(bytes, ep + 26)
                            forEachMp4ChildBox(bytes, ep + 78, eEnd) { cType, cStart, cHdr, cEnd ->
                                if (cType == "hvcC" && csd0 == null) {
                                    parseHvccCsd(bytes, cStart + cHdr, cEnd)?.let { (s0, nl) ->
                                        csd0 = s0
                                        nalLenSize = nl
                                        mime = "video/hevc"
                                    }
                                }
                            }
                        }
                    }
                }
                val finalCsd0 = csd0 ?: return@forEachMp4ChildBox
                val width = if (entryW > 0) entryW else tkhdW
                val height = if (entryH > 0) entryH else tkhdH
                if (mime.isEmpty() || width <= 0 || height <= 0) return@forEachMp4ChildBox

                // Parse stsz (sample sizes)
                val (stszS, stszE) = stszRange ?: return@forEachMp4ChildBox
                if (stszS + 12 > stszE) return@forEachMp4ChildBox
                val uniformSampleSize = readU32Be(bytes, stszS + 4).toInt()
                val sampleCount = readU32Be(bytes, stszS + 8).toInt()
                if (sampleCount <= 0 || sampleCount > 50_000) return@forEachMp4ChildBox
                val sampleSizes = IntArray(sampleCount)
                if (uniformSampleSize > 0) {
                    sampleSizes.fill(uniformSampleSize)
                } else {
                    if (stszS + 12 + sampleCount.toLong() * 4L > stszE.toLong()) return@forEachMp4ChildBox
                    for (i in 0 until sampleCount) {
                        sampleSizes[i] = readU32Be(bytes, stszS + 12 + i * 4).toInt()
                    }
                }

                // Parse stco / co64 (chunk offsets)
                val chunkOffsets: LongArray = when {
                    stcoRange != null -> {
                        val (cs, ce) = stcoRange!!
                        if (cs + 8 > ce) return@forEachMp4ChildBox
                        val cnt = readU32Be(bytes, cs + 4).toInt()
                        if (cnt <= 0 || cs + 8 + cnt.toLong() * 4L > ce.toLong()) return@forEachMp4ChildBox
                        LongArray(cnt) { idx -> readU32Be(bytes, cs + 8 + idx * 4) }
                    }
                    co64Range != null -> {
                        val (cs, ce) = co64Range!!
                        if (cs + 8 > ce) return@forEachMp4ChildBox
                        val cnt = readU32Be(bytes, cs + 4).toInt()
                        if (cnt <= 0 || cs + 8 + cnt.toLong() * 8L > ce.toLong()) return@forEachMp4ChildBox
                        LongArray(cnt) { idx -> readU64Be(bytes, cs + 8 + idx * 8) }
                    }
                    else -> return@forEachMp4ChildBox
                }

                // Parse stsc (sample-to-chunk)
                val (stscS, stscE) = stscRange ?: return@forEachMp4ChildBox
                if (stscS + 8 > stscE) return@forEachMp4ChildBox
                val stscCnt = readU32Be(bytes, stscS + 4).toInt()
                if (stscCnt <= 0 || stscS + 8 + stscCnt.toLong() * 12L > stscE.toLong()) return@forEachMp4ChildBox
                val firstChunks = IntArray(stscCnt)
                val samplesPerChunk = IntArray(stscCnt)
                for (i in 0 until stscCnt) {
                    val base = stscS + 8 + i * 12
                    firstChunks[i] = readU32Be(bytes, base).toInt()
                    samplesPerChunk[i] = readU32Be(bytes, base + 4).toInt()
                }

                // Build sample file offsets
                val sampleOffsets = IntArray(sampleCount)
                var sampleIdx = 0
                var stscIdx = 0
                for (chunkIdx in chunkOffsets.indices) {
                    val chunkNum = chunkIdx + 1
                    while (stscIdx + 1 < stscCnt && firstChunks[stscIdx + 1] <= chunkNum) {
                        stscIdx++
                    }
                    val spc = samplesPerChunk[stscIdx].coerceAtLeast(0)
                    var curOff = chunkOffsets[chunkIdx]
                    for (j in 0 until spc) {
                        if (sampleIdx >= sampleCount) break
                        val sz = sampleSizes[sampleIdx]
                        if (sz < 0 || curOff < 0L || curOff + sz.toLong() > bytes.size.toLong()) {
                            return@forEachMp4ChildBox
                        }
                        sampleOffsets[sampleIdx] = curOff.toInt()
                        curOff += sz.toLong()
                        sampleIdx++
                    }
                    if (sampleIdx >= sampleCount) break
                }
                if (sampleIdx < sampleCount) return@forEachMp4ChildBox

                // Parse stts (decoding durations)
                val dtsTicks = LongArray(sampleCount)
                val ts = if (mdhdTimescale > 0L) mdhdTimescale else 1000L
                sttsRange?.let { (s, e) ->
                    if (s + 8 <= e) {
                        val cnt = readU32Be(bytes, s + 4).toInt()
                        if (cnt >= 0 && s + 8 + cnt.toLong() * 8L <= e.toLong()) {
                            var accTicks = 0L
                            var idx = 0
                            for (i in 0 until cnt) {
                                val run = readU32Be(bytes, s + 8 + i * 8).toInt()
                                val delta = readU32Be(bytes, s + 12 + i * 8)
                                repeat(run) {
                                    if (idx < sampleCount) {
                                        dtsTicks[idx++] = accTicks
                                        accTicks += delta
                                    }
                                }
                            }
                        }
                    }
                }

                // Parse ctts (composition offsets; INTENTIONALLY ignores FullBox flags!)
                val ctoTicks = LongArray(sampleCount)
                cttsRange?.let { (s, e) ->
                    if (s + 8 <= e) {
                        val ver = bytes[s].toInt() and 0xFF
                        val cnt = readU32Be(bytes, s + 4).toInt()
                        if (cnt >= 0 && s + 8 + cnt.toLong() * 8L <= e.toLong()) {
                            var idx = 0
                            for (i in 0 until cnt) {
                                val run = readU32Be(bytes, s + 8 + i * 8).toInt()
                                val offsetVal = if (ver == 1) {
                                    readS32Be(bytes, s + 12 + i * 8).toLong()
                                } else {
                                    readU32Be(bytes, s + 12 + i * 8)
                                }
                                repeat(run) {
                                    if (idx < sampleCount) {
                                        ctoTicks[idx++] = offsetVal
                                    }
                                }
                            }
                        }
                    }
                }

                // Parse stss (sync samples; absent means all sync)
                val syncSet: HashSet<Int>? = stssRange?.let { (s, e) ->
                    if (s + 8 <= e) {
                        val cnt = readU32Be(bytes, s + 4).toInt()
                        if (cnt > 0 && s + 8 + cnt.toLong() * 4L <= e.toLong()) {
                            HashSet<Int>(cnt * 2).apply {
                                for (i in 0 until cnt) {
                                    add(readU32Be(bytes, s + 8 + i * 4).toInt() - 1)
                                }
                            }
                        } else null
                    } else null
                }

                val samples = ArrayList<ParsedMp4Sample>(sampleCount)
                for (i in 0 until sampleCount) {
                    val ptsTicks = (dtsTicks[i] + ctoTicks[i]).coerceAtLeast(0L)
                    val ptsUs = (ptsTicks * 1_000_000L) / ts
                    val isSync = syncSet == null || i in syncSet
                    samples += ParsedMp4Sample(sampleOffsets[i], sampleSizes[i], ptsUs, isSync)
                }

                val durationMs = when {
                    mdhdTimescale > 0L && mdhdDuration > 0L -> (mdhdDuration * 1000L) / mdhdTimescale
                    mvhdTimescale > 0L && mvhdDuration > 0L -> (mvhdDuration * 1000L) / mvhdTimescale
                    else -> 0L
                }

                result = ParsedMp4VideoTrack(
                    mime = mime,
                    width = width,
                    height = height,
                    rotationDeg = rotationDeg,
                    durationMs = durationMs,
                    csd0 = finalCsd0,
                    csd1 = csd1,
                    nalLengthSize = nalLenSize,
                    samples = samples
                )
            }
        }
        return result
    }

    /**
     * Decodes frames directly from a progressive MP4 file (e.g. `.v3.exo` starting at byte 0 with
     * `ftypiso5` + `moov` + `avc1`) via [MediaMetadataRetriever] (with an open `FileDescriptor`
     * kept alive until after `release()`, plus a `.mp4`-suffixed temp fallback) and falls back to
     * headless [MediaExtractor] + [MediaCodec] YUV_420_888 decoding when MMR yields `< 2` frames.
     */
    private fun encodeTweetVideoMp4ToGifWithReason(
        mp4File: File,
        isCancelled: () -> Boolean,
        fallbackDurationMs: Long = 0L,
        tempDir: File? = null
    ): Pair<ByteArray?, String> {
        val fileLen = mp4File.length()
        if (!mp4File.isFile || fileLen !in MIN_GIF_MP4_BYTES..MAX_GIF_MP4_BYTES) {
            return null to "inspectFail:len=$fileLen"
        }
        if (isCancelled()) return null to "cancelled"

        val sanitizedTemp = createSanitizedMp4TempCopy(mp4File, tempDir)
        val decodeFile = sanitizedTemp ?: mp4File
        val decodeFileLen = decodeFile.length()

        val retriever = MediaMetadataRetriever()
        var mmrFis: FileInputStream? = null
        var mmrTempMp4: File? = null
        val bitmaps = ArrayList<Pair<Bitmap, Int>>(MAX_GIF_FRAMES)

        var metaDurMs = 0L
        var metaFrames = 0
        var rawNulls = 0
        var scaleNulls = 0
        var rawCfg = ""
        var firstErr = ""

        fun recordErr(t: Throwable) {
            if (firstErr.isEmpty()) firstErr = formatThrowableDiag(t)
        }

        fun recordErrMsg(msg: String) {
            if (firstErr.isEmpty() && msg.isNotBlank()) firstErr = msg
        }

        fun recycleAndClear() {
            for ((bmp, _) in bitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
            bitmaps.clear()
        }

        fun ensureMp4TempCopy(): File? {
            if (decodeFile.name.lowercase(Locale.US).endsWith(".mp4")) return decodeFile
            mmrTempMp4?.takeIf { it.isFile }?.let { return it }
            val dir = tempDir?.takeIf { it.isDirectory } ?: mp4File.parentFile
            val created = runCatching { File.createTempFile("hh_x_mmr_", ".mp4", dir) }.getOrNull()
                ?: return null
            return try {
                decodeFile.inputStream().use { input ->
                    created.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                mmrTempMp4 = created
                created
            } catch (t: Throwable) {
                recordErr(t)
                runCatching { created.delete() }
                null
            }
        }

        var mmrOpened = false
        try {
            // Keep FileInputStream open until AFTER retriever.release()
            try {
                val fis = FileInputStream(decodeFile)
                mmrFis = fis
                retriever.setDataSource(fis.fd, 0L, decodeFileLen)
                mmrOpened = true
            } catch (t: Throwable) {
                recordErr(t)
                runCatching { mmrFis?.close() }
                mmrFis = null
                val fallbackPathFile = ensureMp4TempCopy()
                if (fallbackPathFile != null) {
                    try {
                        retriever.setDataSource(fallbackPathFile.absolutePath)
                        mmrOpened = true
                    } catch (t2: Throwable) {
                        recordErr(t2)
                    }
                }
            }

            if (mmrOpened) {
                metaDurMs = runCatching {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()
                        ?.takeIf { it > 0L } ?: 0L
                }.getOrElse {
                    recordErr(it)
                    0L
                }
                val durationMs = if (metaDurMs > 0L) metaDurMs else fallbackDurationMs.coerceAtLeast(0L)
                if (durationMs > MAX_GIF_DURATION_MS) return null to "mmrDur:$durationMs"
                metaFrames = runCatching {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                        ?.toIntOrNull()
                        ?.takeIf { it > 0 } ?: 0
                }.getOrElse {
                    recordErr(it)
                    0
                }

                val totalDeadlineMs = SystemClock.uptimeMillis() + 4500L
                val pass1DeadlineMs = SystemClock.uptimeMillis() + 2600L

                fun consumeRawFrame(raw: Bitmap?, delayMs: Int) {
                    if (raw == null) {
                        rawNulls++
                        return
                    }
                    if (rawCfg.isEmpty()) {
                        rawCfg = runCatching { raw.config?.name }.getOrNull().orEmpty().ifBlank { "null" }
                    }
                    val scaled = scaleAndRecycle(raw, MAX_GIF_SIDE) { err -> recordErrMsg(err) }
                    if (scaled == null) {
                        scaleNulls++
                        return
                    }
                    bitmaps += scaled to delayMs
                }

                // Pass 1: exact frame-index sampling when frame count is available
                if (metaFrames in 2..900 && !isCancelled()) {
                    val perFrameMs = if (durationMs > 0L) {
                        (durationMs / metaFrames).toInt().coerceIn(20, 1000)
                    } else {
                        DEFAULT_GIF_DELAY_MS
                    }
                    val schedule = buildUniformFrameSchedule(metaFrames, MAX_GIF_FRAMES, perFrameMs)
                    for ((idx, delayMs) in schedule) {
                        if (isCancelled() || SystemClock.uptimeMillis() > pass1DeadlineMs) break
                        val raw = try {
                            retriever.getFrameAtIndex(idx)
                        } catch (t: Throwable) {
                            recordErr(t)
                            null
                        }
                        consumeRawFrame(raw, delayMs)
                    }
                }

                // Pass 2: scaled timestamp sampling with OPTION_CLOSEST
                if (bitmaps.size < 2 && durationMs >= 100L && !isCancelled()) {
                    recycleAndClear()
                    val sampleCount = min(MAX_GIF_FRAMES, max(2, (durationMs / 100L).toInt()))
                    val stepMs = (durationMs.toFloat() / sampleCount.toFloat()).coerceAtLeast(40f)
                    for (i in 0 until sampleCount) {
                        if (isCancelled() || SystemClock.uptimeMillis() > totalDeadlineMs) break
                        val timeUs = (i * stepMs * 1000f).toLong()
                        val raw = try {
                            retriever.getScaledFrameAtTime(
                                timeUs,
                                MediaMetadataRetriever.OPTION_CLOSEST,
                                MAX_GIF_SIDE,
                                MAX_GIF_SIDE
                            )
                        } catch (t: Throwable) {
                            recordErr(t)
                            null
                        }
                        consumeRawFrame(raw, stepMs.roundToInt().coerceIn(20, 2000))
                    }
                }

                // Pass 3: keyframe fallback with OPTION_CLOSEST_SYNC (scaled -> full frame)
                if (bitmaps.size < 2 && durationMs >= 100L && !isCancelled()) {
                    recycleAndClear()
                    val sampleCount = min(MAX_GIF_FRAMES, max(2, (durationMs / 150L).toInt()))
                    val stepMs = (durationMs.toFloat() / sampleCount.toFloat()).coerceAtLeast(50f)
                    for (i in 0 until sampleCount) {
                        if (isCancelled() || SystemClock.uptimeMillis() > totalDeadlineMs) break
                        val timeUs = (i * stepMs * 1000f).toLong()
                        val raw = try {
                            retriever.getScaledFrameAtTime(
                                timeUs,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                MAX_GIF_SIDE,
                                MAX_GIF_SIDE
                            )
                        } catch (t: Throwable) {
                            recordErr(t)
                            null
                        } ?: try {
                            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        } catch (t: Throwable) {
                            recordErr(t)
                            null
                        }
                        consumeRawFrame(raw, stepMs.roundToInt().coerceIn(20, 2000))
                    }
                }
            }
        } catch (t: Throwable) {
            recordErr(t)
        } finally {
            runCatching { retriever.release() }
            runCatching { mmrFis?.close() }
        }

        val mmrFrameCount = bitmaps.size
        var mcDiag = ""

        try {
            if (isCancelled()) return null to "cancelled"

            // Fallback: headless MediaExtractor + MediaCodec YUV_420_888 decoding when MMR yields < 2 frames
            if (bitmaps.size < 2) {
                recycleAndClear()
                val effectiveDurMs = if (metaDurMs > 0L) metaDurMs else fallbackDurationMs.coerceAtLeast(0L)
                val (mcFrames, diag) = decodeFramesWithMediaCodec(
                    mp4File = decodeFile,
                    isCancelled = isCancelled,
                    fallbackDurationMs = effectiveDurMs,
                    tempDir = tempDir,
                    existingMp4Temp = mmrTempMp4 ?: sanitizedTemp
                )
                mcDiag = diag
                if (mcFrames.size >= 2) {
                    bitmaps.addAll(mcFrames)
                } else {
                    for ((bmp, _) in mcFrames) {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }
            }

            if (isCancelled()) return null to "cancelled"
            if (bitmaps.size < 2) {
                return null to formatMmrFailureDiag(
                    mmrFrames = mmrFrameCount,
                    metaDurMs = metaDurMs,
                    metaFrames = metaFrames,
                    rawNulls = rawNulls,
                    scaleNulls = scaleNulls,
                    rawCfg = rawCfg,
                    firstErr = firstErr,
                    mcDiag = mcDiag
                )
            }
            val gifBytes = Gif89Encoder.encodeBitmaps(bitmaps, maxSide = MAX_GIF_SIDE)
            if (!isValidGif89aBytes(gifBytes)) {
                return null to "gifEnc:len=${gifBytes.size}"
            }
            return gifBytes to ""
        } catch (t: Throwable) {
            return null to "gifEnc:${t.javaClass.simpleName}"
        } finally {
            recycleAndClear()
            mmrTempMp4?.let { runCatching { it.delete() } }
            sanitizedTemp?.let { runCatching { it.delete() } }
        }
    }

    /**
     * Headless `MediaExtractor` + `MediaCodec` (`COLOR_FormatYUV420Flexible`) decoder fallback.
     * Returns evenly spaced scaled `ARGB_8888` bitmaps (up to [MAX_GIF_FRAMES]) plus a compact
     * diagnostic string explaining the outcome if fewer than 2 frames were decoded.
     */
    private fun decodeFramesWithMediaCodec(
        mp4File: File,
        isCancelled: () -> Boolean,
        fallbackDurationMs: Long,
        tempDir: File? = null,
        existingMp4Temp: File? = null
    ): Pair<List<Pair<Bitmap, Int>>, String> {
        val fileLen = mp4File.length()
        if (!mp4File.isFile || fileLen !in MIN_GIF_MP4_BYTES..MAX_GIF_MP4_BYTES) {
            return emptyList<Pair<Bitmap, Int>>() to "badLen=$fileLen"
        }
        val extractor = MediaExtractor()
        var fis: FileInputStream? = null
        var ownedTempMp4: File? = null
        var codec: MediaCodec? = null
        var codecStarted = false
        val frames = ArrayList<Pair<Bitmap, Int>>(MAX_GIF_FRAMES)
        var outCount = 0
        var nullImgCount = 0
        var mcErr = ""

        fun recordMcErr(t: Throwable) {
            if (mcErr.isEmpty()) mcErr = formatThrowableDiag(t)
        }

        fun copyPlaneBytes(buf: ByteBuffer, reusable: ByteArray?): ByteArray {
            val dup = buf.duplicate()
            val rem = dup.remaining()
            val arr = if (reusable != null && reusable.size >= rem) reusable else ByteArray(rem)
            dup.get(arr, 0, rem)
            return arr
        }

        try {
            var opened = false
            try {
                val stream = FileInputStream(mp4File)
                fis = stream
                extractor.setDataSource(stream.fd, 0L, fileLen)
                opened = true
            } catch (t: Throwable) {
                recordMcErr(t)
                runCatching { fis?.close() }
                fis = null
                val pathFile = when {
                    mp4File.name.lowercase(Locale.US).endsWith(".mp4") -> mp4File
                    existingMp4Temp?.isFile == true -> existingMp4Temp
                    else -> {
                        val dir = tempDir?.takeIf { it.isDirectory } ?: mp4File.parentFile
                        runCatching { File.createTempFile("hh_x_mc_", ".mp4", dir) }.getOrNull()?.also { tmp ->
                            try {
                                mp4File.inputStream().use { input ->
                                    tmp.outputStream().use { output -> input.copyTo(output) }
                                }
                                ownedTempMp4 = tmp
                            } catch (ct: Throwable) {
                                recordMcErr(ct)
                                runCatching { tmp.delete() }
                            }
                        }
                    }
                }
                if (pathFile != null && pathFile.isFile) {
                    try {
                        extractor.setDataSource(pathFile.absolutePath)
                        opened = true
                    } catch (t2: Throwable) {
                        recordMcErr(t2)
                    }
                }
            }
            var videoTrack = -1
            var trackFormat: MediaFormat? = null
            var mime = ""
            if (opened) {
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val trackMime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (trackMime.startsWith("video/")) {
                        videoTrack = i
                        trackFormat = fmt
                        mime = trackMime
                        break
                    }
                }
            }

            // Pure-Kotlin MP4 sample parser fallback when MediaExtractor fails or drops track (e.g. Twitter-vork ctts flags)
            var manualBytes: ByteArray? = null
            var manualTrack: ParsedMp4VideoTrack? = null
            var manualSampleIdx = 0
            if (videoTrack < 0 || trackFormat == null || mime.isEmpty()) {
                val rawBytes = runCatching { mp4File.readBytes() }.getOrNull()
                val parsed = rawBytes?.let { parseProgressiveMp4VideoTrack(it) }
                if (parsed == null || parsed.samples.isEmpty()) {
                    return emptyList<Pair<Bitmap, Int>>() to (if (!opened) "open:$mcErr" else "noTrack")
                }
                manualBytes = rawBytes
                manualTrack = parsed
                mime = parsed.mime
                val fmt = MediaFormat.createVideoFormat(parsed.mime, parsed.width, parsed.height)
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(parsed.csd0))
                if (parsed.csd1 != null) {
                    fmt.setByteBuffer("csd-1", ByteBuffer.wrap(parsed.csd1))
                }
                if (parsed.durationMs > 0L) {
                    fmt.setLong(MediaFormat.KEY_DURATION, parsed.durationMs * 1000L)
                }
                if (parsed.rotationDeg != 0) {
                    fmt.setInteger(MediaFormat.KEY_ROTATION, parsed.rotationDeg)
                }
                trackFormat = fmt
            } else {
                extractor.selectTrack(videoTrack)
            }

            var curWidth = if (trackFormat.containsKey(MediaFormat.KEY_WIDTH)) {
                trackFormat.getInteger(MediaFormat.KEY_WIDTH)
            } else 0
            var curHeight = if (trackFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                trackFormat.getInteger(MediaFormat.KEY_HEIGHT)
            } else 0
            var curCropLeft = 0
            var curCropTop = 0
            var curCropWidth = curWidth
            var curCropHeight = curHeight
            val rotationDeg = if (trackFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                runCatching { trackFormat.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
            } else 0
            val trackDurMs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                (runCatching { trackFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L) / 1000L)
                    .coerceAtLeast(0L)
            } else 0L
            val durationMs = if (trackDurMs > 0L) trackDurMs else fallbackDurationMs.coerceAtLeast(0L)
            if (durationMs > MAX_GIF_DURATION_MS) {
                return emptyList<Pair<Bitmap, Int>>() to "dur=$durationMs"
            }

            trackFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()
            codecStarted = true

            val targetCount = if (durationMs >= 100L) {
                min(MAX_GIF_FRAMES, max(2, (durationMs / 100L).toInt()))
            } else {
                MAX_GIF_FRAMES
            }
            val stepMs = if (durationMs >= 100L) {
                (durationMs.toFloat() / targetCount.toFloat()).coerceAtLeast(40f)
            } else {
                DEFAULT_GIF_DELAY_MS.toFloat()
            }
            val targetTimesUs = if (durationMs >= 100L) {
                LongArray(targetCount) { idx -> (idx * stepMs * 1000f).toLong() }
            } else null
            val defaultDelayMs = stepMs.roundToInt().coerceIn(20, 2000)

            val deadlineMs = SystemClock.uptimeMillis() + 4500L
            val bufferInfo = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            var nextTargetIdx = 0
            var lastCapturedPtsUs = -1L
            var yBuf: ByteArray? = null
            var uBuf: ByteArray? = null
            var vBuf: ByteArray? = null
            var tryAgainLoops = 0

            while (!outputEos && !isCancelled() && SystemClock.uptimeMillis() <= deadlineMs &&
                frames.size < MAX_GIF_FRAMES
            ) {
                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            if (manualTrack != null && manualBytes != null) {
                                if (manualSampleIdx >= manualTrack.samples.size) {
                                    codec.queueInputBuffer(
                                        inIdx, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputEos = true
                                } else {
                                    val s = manualTrack.samples[manualSampleIdx++]
                                    val annexB = avccSampleToAnnexB(
                                        manualBytes,
                                        s.offset,
                                        s.size,
                                        manualTrack.nalLengthSize
                                    )
                                    if (annexB == null || annexB.size > inBuf.capacity()) {
                                        codec.queueInputBuffer(
                                            inIdx, 0, 0, 0L,
                                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                        )
                                        inputEos = true
                                    } else {
                                        inBuf.clear()
                                        inBuf.put(annexB)
                                        val flags = if (s.isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                        codec.queueInputBuffer(inIdx, 0, annexB.size, s.ptsUs, flags)
                                    }
                                }
                            } else {
                                val sampleSize = extractor.readSampleData(inBuf, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(
                                        inIdx, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputEos = true
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        } else {
                            codec.queueInputBuffer(
                                inIdx, 0, 0, 0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = runCatching { codec.outputFormat }.getOrNull()
                        if (fmt != null) {
                            if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                                curWidth = fmt.getInteger(MediaFormat.KEY_WIDTH)
                            }
                            if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                                curHeight = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                            }
                            if (fmt.containsKey("crop-left") && fmt.containsKey("crop-right") &&
                                fmt.containsKey("crop-top") && fmt.containsKey("crop-bottom")
                            ) {
                                val cl = fmt.getInteger("crop-left")
                                val cr = fmt.getInteger("crop-right")
                                val ct = fmt.getInteger("crop-top")
                                val cb = fmt.getInteger("crop-bottom")
                                if (cr >= cl && cb >= ct) {
                                    curCropLeft = cl
                                    curCropTop = ct
                                    curCropWidth = cr - cl + 1
                                    curCropHeight = cb - ct + 1
                                }
                            } else {
                                curCropLeft = 0
                                curCropTop = 0
                                curCropWidth = curWidth
                                curCropHeight = curHeight
                            }
                        }
                        tryAgainLoops = 0
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        tryAgainLoops++
                        if (inputEos && tryAgainLoops > 40) break
                    }
                    outIdx >= 0 -> {
                        tryAgainLoops = 0
                        val ptsUs = bufferInfo.presentationTimeUs
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (bufferInfo.size > 0) {
                            outCount++
                            val shouldCapture = if (targetTimesUs == null) {
                                frames.size < MAX_GIF_FRAMES
                            } else if (nextTargetIdx < targetTimesUs.size && ptsUs >= targetTimesUs[nextTargetIdx]) {
                                while (nextTargetIdx < targetTimesUs.size && ptsUs >= targetTimesUs[nextTargetIdx]) {
                                    nextTargetIdx++
                                }
                                true
                            } else {
                                frames.isEmpty()
                            }

                            if (shouldCapture) {
                                val image = runCatching { codec.getOutputImage(outIdx) }.getOrElse {
                                    recordMcErr(it)
                                    null
                                }
                                if (image == null) {
                                    nullImgCount++
                                } else {
                                    try {
                                        val planes = image.planes
                                        if (planes != null && planes.size >= 3) {
                                            yBuf = copyPlaneBytes(planes[0].buffer, yBuf)
                                            uBuf = copyPlaneBytes(planes[1].buffer, uBuf)
                                            vBuf = copyPlaneBytes(planes[2].buffer, vBuf)
                                            val crop = runCatching { image.cropRect }.getOrNull()
                                            val srcW = crop?.width()?.takeIf { it > 0 }
                                                ?: curCropWidth.takeIf { it > 0 }
                                                ?: image.width.takeIf { it > 0 }
                                                ?: curWidth
                                            val srcH = crop?.height()?.takeIf { it > 0 }
                                                ?: curCropHeight.takeIf { it > 0 }
                                                ?: image.height.takeIf { it > 0 }
                                                ?: curHeight
                                            val cropL = crop?.left?.coerceAtLeast(0) ?: curCropLeft.coerceAtLeast(0)
                                            val cropT = crop?.top?.coerceAtLeast(0) ?: curCropTop.coerceAtLeast(0)
                                            val argb = yuv420ToScaledArgb(
                                                yPlane = yBuf,
                                                yRowStride = planes[0].rowStride,
                                                yPixelStride = planes[0].pixelStride,
                                                uPlane = uBuf,
                                                uRowStride = planes[1].rowStride,
                                                uPixelStride = planes[1].pixelStride,
                                                vPlane = vBuf,
                                                vRowStride = planes[2].rowStride,
                                                vPixelStride = planes[2].pixelStride,
                                                srcWidth = srcW,
                                                srcHeight = srcH,
                                                maxSide = MAX_GIF_SIDE,
                                                rotationDeg = rotationDeg,
                                                cropLeft = cropL,
                                                cropTop = cropT
                                            )
                                            if (argb != null) {
                                                val bmp = Bitmap.createBitmap(
                                                    argb.pixels,
                                                    argb.width,
                                                    argb.height,
                                                    Bitmap.Config.ARGB_8888
                                                )
                                                if (frames.isNotEmpty() && lastCapturedPtsUs >= 0L && ptsUs > lastCapturedPtsUs) {
                                                    val prevIdx = frames.lastIndex
                                                    val prevDelay = ((ptsUs - lastCapturedPtsUs) / 1000L)
                                                        .toInt()
                                                        .coerceIn(20, 2000)
                                                    frames[prevIdx] = frames[prevIdx].first to prevDelay
                                                }
                                                frames += bmp to defaultDelayMs
                                                lastCapturedPtsUs = ptsUs
                                            }
                                        }
                                    } finally {
                                        runCatching { image.close() }
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (isEos) outputEos = true
                    }
                }
            }

            if (isCancelled()) {
                for ((bmp, _) in frames) if (!bmp.isRecycled) bmp.recycle()
                return emptyList<Pair<Bitmap, Int>>() to "cancelled"
            }

            val diag = if (frames.size >= 2) {
                ""
            } else {
                buildString {
                    append("f=").append(frames.size)
                    append("/out=").append(outCount)
                    if (nullImgCount > 0) append("/noImg=").append(nullImgCount)
                    if (mcErr.isNotEmpty()) append("/err=").append(sanitizeDiagText(mcErr, 40))
                }
            }
            return frames to diag
        } catch (t: Throwable) {
            recordMcErr(t)
            for ((bmp, _) in frames) if (!bmp.isRecycled) bmp.recycle()
            return emptyList<Pair<Bitmap, Int>>() to "err=${sanitizeDiagText(mcErr, 48)}"
        } finally {
            if (codecStarted) runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { fis?.close() }
            ownedTempMp4?.let { runCatching { it.delete() } }
        }
    }

    internal fun buildUniformFrameSchedule(
        totalFrames: Int,
        maxFrames: Int,
        perFrameMs: Int
    ): List<Pair<Int, Int>> {
        if (totalFrames <= 0 || maxFrames <= 0) return emptyList()
        val safePerFrame = perFrameMs.coerceIn(20, 1000)
        if (totalFrames <= maxFrames) {
            return (0 until totalFrames).map { it to safePerFrame }
        }
        val selected = IntArray(maxFrames) { slot ->
            ((slot.toLong() * totalFrames.toLong()) / maxFrames.toLong()).toInt()
                .coerceIn(0, totalFrames - 1)
        }
        val out = ArrayList<Pair<Int, Int>>(maxFrames)
        for (slot in 0 until maxFrames) {
            val start = selected[slot]
            val end = if (slot + 1 < maxFrames) selected[slot + 1] else totalFrames
            val span = max(1, end - start)
            out += start to (span * safePerFrame).coerceIn(20, 2000)
        }
        return out
    }

    private fun scaleAndRecycle(
        src: Bitmap,
        maxSide: Int,
        onError: ((String) -> Unit)? = null
    ): Bitmap? {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) {
            onError?.invoke("scale:invalidSrc")
            return null
        }
        val longest = max(src.width, src.height)
        val swSrc = if (src.config == Bitmap.Config.HARDWARE) {
            val copy = try {
                src.copy(Bitmap.Config.ARGB_8888, false)
            } catch (t: Throwable) {
                onError?.invoke("hwCopy:${formatThrowableDiag(t)}")
                null
            }
            val drawn = copy ?: try {
                val bmp = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(bmp).drawBitmap(src, 0f, 0f, null)
                    bmp
                } catch (dt: Throwable) {
                    if (!bmp.isRecycled) bmp.recycle()
                    throw dt
                }
            } catch (t: Throwable) {
                onError?.invoke("hwCanvas:${formatThrowableDiag(t)}")
                null
            }
            if (!src.isRecycled) src.recycle()
            if (drawn == null) {
                onError?.invoke("hwCopy:null")
                return null
            }
            drawn
        } else {
            src
        }
        if (longest <= maxSide) return swSrc
        val scale = maxSide.toFloat() / longest.toFloat()
        val w = (swSrc.width * scale).roundToInt().coerceAtLeast(1)
        val h = (swSrc.height * scale).roundToInt().coerceAtLeast(1)
        return try {
            val scaled = Bitmap.createScaledBitmap(swSrc, w, h, true)
            if (scaled !== swSrc && !swSrc.isRecycled) swSrc.recycle()
            scaled
        } catch (t: Throwable) {
            onError?.invoke("scale:${formatThrowableDiag(t)}")
            if (!swSrc.isRecycled) swSrc.recycle()
            null
        }
    }

    // ---- R8-Proof PlayerView / AsyncSurfaceTextureView / ExoPlayer Inspection ----

    private fun extractTweetVideoUrlFromPlayerHierarchyOnMainThread(
        view: View,
        checkDiskFiles: Boolean
    ): String? {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val myLooper = runCatching { Looper.myLooper() }.getOrNull()
        if (mainLooper == null || myLooper === mainLooper) {
            return runCatching {
                extractTweetVideoUrlFromPlayerHierarchy(view, checkDiskFiles = checkDiskFiles)
            }.getOrNull()
        }
        val latch = CountDownLatch(1)
        val holder = AtomicReference<String?>(null)
        val posted = runCatching {
            Handler(mainLooper).post {
                try {
                    holder.set(
                        runCatching {
                            extractTweetVideoUrlFromPlayerHierarchy(view, checkDiskFiles = checkDiskFiles)
                        }.getOrNull()
                    )
                } finally {
                    latch.countDown()
                }
            }
        }.getOrDefault(false)
        if (!posted) return null
        runCatching { latch.await(MAIN_THREAD_PLAYER_LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        return holder.get()
    }

    private fun extractTweetVideoUrlFromPlayerHierarchy(
        view: View,
        checkDiskFiles: Boolean = true
    ): String? {
        // Walk up to find AsyncSurfaceTextureView, PlayerView, or VideoOutputSurfaceHost
        val inspectedRoots = ArrayList<Any>(8)
        var cur: View? = view
        var up = 0
        while (cur != null && up <= 6) {
            val clsName = cur.javaClass.name
            if (clsName == "com.x.media.playback.videooutput.AsyncSurfaceTextureView" ||
                isAsyncSurfaceTextureViewLike(cur)
            ) {
                extractExoPlayerFromAsyncSurfaceView(cur)?.let { player ->
                    extractTweetVideoUrlFromExoPlayer(player)?.let { return it }
                    scanObjectForXMedia(player, maxDepth = 4, checkDiskFiles = checkDiskFiles)
                        .tweetVideoUrls.firstOrNull()?.let { return it }
                }
                inspectedRoots += cur
            }
            if (clsName == "androidx.media3.ui.PlayerView" || isPlayerViewLike(cur)) {
                findExoPlayerFieldValue(cur)?.let { player ->
                    extractTweetVideoUrlFromExoPlayer(player)?.let { return it }
                    scanObjectForXMedia(player, maxDepth = 4, checkDiskFiles = checkDiskFiles)
                        .tweetVideoUrls.firstOrNull()?.let { return it }
                }
                inspectedRoots += cur
                break
            }
            if (isXVideoOutputClassName(clsName)) {
                inspectedRoots += cur
            }
            cur = cur.parent as? View
            up++
        }
        // Also check descendant PlayerViews / AsyncSurfaceTextureViews if touched on a container/host
        if (view is ViewGroup) {
            val queue = ArrayDeque<View>()
            queue.add(view)
            var visited = 0
            while (queue.isNotEmpty() && visited < 40) {
                val child = queue.removeFirst()
                visited++
                if (child !== view) {
                    val cName = child.javaClass.name
                    if (cName == "com.x.media.playback.videooutput.AsyncSurfaceTextureView" ||
                        isAsyncSurfaceTextureViewLike(child)
                    ) {
                        extractExoPlayerFromAsyncSurfaceView(child)?.let { player ->
                            extractTweetVideoUrlFromExoPlayer(player)?.let { return it }
                            scanObjectForXMedia(player, maxDepth = 4, checkDiskFiles = checkDiskFiles)
                                .tweetVideoUrls.firstOrNull()?.let { return it }
                        }
                        inspectedRoots += child
                    } else if (cName == "androidx.media3.ui.PlayerView" || isPlayerViewLike(child)) {
                        findExoPlayerFieldValue(child)?.let { player ->
                            extractTweetVideoUrlFromExoPlayer(player)?.let { return it }
                            scanObjectForXMedia(player, maxDepth = 4, checkDiskFiles = checkDiskFiles)
                                .tweetVideoUrls.firstOrNull()?.let { return it }
                        }
                        inspectedRoots += child
                    }
                }
                if (child is ViewGroup) {
                    for (i in 0 until min(child.childCount, 8)) {
                        child.getChildAt(i)?.let { queue.addLast(it) }
                    }
                }
            }
        }
        for (root in inspectedRoots) {
            val res = scanObjectForXMedia(root, maxDepth = 4, checkDiskFiles = checkDiskFiles)
            res.tweetVideoUrls.firstOrNull()?.let { return it }
            res.thumbUrls.firstNotNullOfOrNull { deriveTweetVideoUrlFromThumb(it) }?.let { return it }
        }
        return null
    }

    private fun isAsyncSurfaceTextureViewLike(obj: Any): Boolean {
        val name = obj.javaClass.name
        if (name.endsWith(".AsyncSurfaceTextureView")) return true
        return obj is TextureView && name.startsWith("com.x.media.")
    }

    private fun isPlayerViewLike(obj: Any): Boolean {
        val name = obj.javaClass.name
        if (name == "androidx.media3.ui.PlayerView") return true
        var c: Class<*>? = obj.javaClass
        var steps = 0
        while (c != null && c != Any::class.java && steps < 4) {
            if (c.name == "androidx.media3.ui.PlayerView") return true
            c = c.superclass
            steps++
        }
        return false
    }

    private fun isExoPlayerLike(value: Any?): Boolean {
        if (value == null) return false
        val name = value.javaClass.name
        if (name.startsWith("androidx.media3.exoplayer.") && !name.contains("View")) return true
        // Check kept interface androidx.media3.exoplayer.ExoPlayer or androidx.media3.common.Player / R8 m1
        var cls: Class<*>? = value.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && steps < 5) {
            for (iface in cls.interfaces) {
                val iName = iface.name
                if (iName == "androidx.media3.exoplayer.ExoPlayer" ||
                    iName == "androidx.media3.common.Player" ||
                    iName == "androidx.media3.common.m1"
                ) {
                    return true
                }
            }
            cls = cls.superclass
            steps++
        }
        // Structural fallback: exposes getCurrentMediaItem() or X 12.53 i1() returning a MediaItem-like object
        for (mName in listOf("getCurrentMediaItem", "i1")) {
            val m = runCatching { value.javaClass.getMethod(mName) }.getOrNull() ?: continue
            if (m.parameterTypes.isEmpty()) {
                val rt = m.returnType
                if (rt.name.startsWith("androidx.media3.common.")) return true
                if (!rt.isPrimitive && rt != Void.TYPE && rt != String::class.java &&
                    !rt.name.startsWith("java.") && !rt.name.startsWith("android.")
                ) {
                    val hasLocalConfigShape = rt.declaredFields.any { f ->
                        !Modifier.isStatic(f.modifiers) && !f.isSynthetic && !f.type.isPrimitive &&
                            (f.name == "b" || f.name == "localConfiguration") &&
                            f.type != String::class.java
                    }
                    if (hasLocalConfigShape) return true
                }
            }
        }
        return false
    }

    /**
     * X 12.53 `AsyncSurfaceTextureView` (`com.x.media.playback.videooutput.AsyncSurfaceTextureView`):
     * `getVideoSurface()` or field `a` -> `videooutput/c` whose field `b` is `ExoPlayer`
     * (and `c.c` is `videooutput/b` whose field `c` is `ExoPlayer`).
     */
    internal fun extractExoPlayerFromAsyncSurfaceView(surfaceView: Any): Any? {
        val videoSurface = runCatching {
            val m = surfaceView.javaClass.getMethod("getVideoSurface")
            m.isAccessible = true
            m.invoke(surfaceView)
        }.getOrNull() ?: readDeclaredFieldValue(surfaceView, "a")
            ?: return null

        if (isExoPlayerLike(videoSurface)) return videoSurface

        // Exact X 12.53 videooutput/c.b -> ExoPlayer
        readDeclaredFieldValue(videoSurface, "b")?.let { bVal ->
            if (isExoPlayerLike(bVal)) return bVal
        }
        // Exact X 12.53 videooutput/c.c (videooutput/b) -> field c -> ExoPlayer
        readDeclaredFieldValue(videoSurface, "c")?.let { cVal ->
            if (isExoPlayerLike(cVal)) return cVal
            readDeclaredFieldValue(cVal, "c")?.let { innerC ->
                if (isExoPlayerLike(innerC)) return innerC
            }
            findFirstExoPlayerField(cVal, maxSuperSteps = 2)?.let { return it }
        }
        // Structural fallback across fields of videoSurface
        return findFirstExoPlayerField(videoSurface, maxSuperSteps = 3)
    }

    internal fun findExoPlayerFieldValue(playerView: Any): Any? {
        // 1. Try unobfuscated getPlayer() first if present
        runCatching {
            val m = playerView.javaClass.getMethod("getPlayer")
            m.isAccessible = true
            m.invoke(playerView)
        }.getOrNull()?.let { return it }

        // 2. X 12.53 kept PlayerView field `s: m1`
        readDeclaredFieldValue(playerView, "s")?.let { sVal ->
            if (isExoPlayerLike(sVal)) return sVal
        }

        // 3. R8-proof: scan declared fields of PlayerView for ExoPlayer / Player / m1
        val exoIface = runCatching {
            XposedReflect.findClass("androidx.media3.exoplayer.ExoPlayer", playerView.javaClass.classLoader)
        }.getOrNull()
        var cls: Class<*>? = playerView.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && !cls.name.startsWith("android.") && steps < 4) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(playerView)
                }.getOrNull() ?: continue
                if (exoIface != null && exoIface.isInstance(value)) {
                    return value
                }
                if (isExoPlayerLike(value)) {
                    return value
                }
            }
            cls = cls.superclass
            steps++
        }
        return null
    }

    private fun findFirstExoPlayerField(target: Any, maxSuperSteps: Int): Any? {
        var cls: Class<*>? = target.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && !cls.name.startsWith("android.") && steps < maxSuperSteps) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(target)
                }.getOrNull() ?: continue
                if (isExoPlayerLike(value)) return value
            }
            cls = cls.superclass
            steps++
        }
        return null
    }

    /**
     * Direct R8-proof Media3 `ExoPlayer` -> `MediaItem` (`x0`) -> `LocalConfiguration` (`s0`) -> `Uri`
     * extraction. Strictly accepts only `/tweet_video/` GIF URLs.
     */
    internal fun extractTweetVideoUrlFromExoPlayer(player: Any): String? {
        val mediaItem = findCurrentMediaItem(player) ?: return null
        return extractTweetVideoUrlFromMediaItem(mediaItem)
    }

    private fun findCurrentMediaItem(player: Any): Any? {
        for (mName in listOf("getCurrentMediaItem", "i1")) {
            val res = runCatching {
                val m = player.javaClass.getMethod(mName)
                m.isAccessible = true
                m.invoke(player)
            }.getOrNull()
            if (res != null && isMediaItemLike(res)) return res
        }
        // Structural fallback: any 0-arg method returning a MediaItem-like object
        for (method in player.javaClass.methods) {
            if (method.parameterTypes.isNotEmpty() || method.returnType.isPrimitive || method.returnType == Void.TYPE) continue
            val rtName = method.returnType.name
            if (!rtName.startsWith("androidx.media3.common.") && !rtName.contains("MediaItem")) continue
            val res = runCatching {
                method.isAccessible = true
                method.invoke(player)
            }.getOrNull() ?: continue
            if (isMediaItemLike(res)) return res
        }
        return null
    }

    private fun isMediaItemLike(obj: Any): Boolean {
        val name = obj.javaClass.name
        if (name.contains("MediaItem") || name == "androidx.media3.common.x0") return true
        // Structural check: has a field holding a LocalConfiguration-like object with a Uri/URL field
        return findLocalConfigurationFromMediaItem(obj) != null
    }

    private fun findLocalConfigurationFromMediaItem(mediaItem: Any): Any? {
        readDeclaredFieldValue(mediaItem, "localConfiguration")?.let { return it }
        readDeclaredFieldValue(mediaItem, "b")?.let { bVal ->
            if (hasUriLikeField(bVal)) return bVal
        }
        for (field in mediaItem.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val v = runCatching {
                field.isAccessible = true
                field.get(mediaItem)
            }.getOrNull() ?: continue
            if (v is String) continue
            if (hasUriLikeField(v)) return v
        }
        return null
    }

    private fun hasUriLikeField(obj: Any): Boolean {
        for (field in obj.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            if (field.type.name == "android.net.Uri" || field.name == "uri") return true
            val v = runCatching {
                field.isAccessible = true
                field.get(obj)
            }.getOrNull() ?: continue
            if (v is Uri) return true
            if (v is String && isTweetVideoGifUrl(v)) return true
        }
        return false
    }

    private fun extractTweetVideoUrlFromMediaItem(mediaItem: Any): String? {
        val localConfig = findLocalConfigurationFromMediaItem(mediaItem)
        if (localConfig != null) {
            readUriStringFromObject(localConfig)?.let { url ->
                if (isTweetVideoGifUrl(url)) return url
            }
        }
        readUriStringFromObject(mediaItem)?.let { url ->
            if (isTweetVideoGifUrl(url)) return url
        }
        return null
    }

    private fun readUriStringFromObject(obj: Any): String? {
        // Check named "uri" or X 12.53 "a" field first
        for (fName in listOf("uri", "a")) {
            val v = readDeclaredFieldValue(obj, fName) ?: continue
            val url = valueToUrlString(v)
            if (url != null && isTweetVideoGifUrl(url)) return url
        }
        for (field in obj.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val v = runCatching {
                field.isAccessible = true
                field.get(obj)
            }.getOrNull() ?: continue
            val url = valueToUrlString(v)
            if (url != null && isTweetVideoGifUrl(url)) return url
        }
        return null
    }

    private fun valueToUrlString(v: Any): String? = when (v) {
        is String -> v
        is Uri -> runCatching { v.toString() }.getOrNull()
        else -> if (v.javaClass.name == "android.net.Uri") runCatching { v.toString() }.getOrNull() else null
    }

    private fun readDeclaredFieldValue(target: Any, fieldName: String): Any? {
        var cls: Class<*>? = target.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && !cls.name.startsWith("android.") && steps < 4) {
            val field = runCatching { cls.getDeclaredField(fieldName) }.getOrNull()
            if (field != null && !Modifier.isStatic(field.modifiers)) {
                return runCatching {
                    field.isAccessible = true
                    field.get(target)
                }.getOrNull()
            }
            cls = cls.superclass
            steps++
        }
        return null
    }

    private fun readDeclaredBooleanField(target: Any, fieldName: String): Boolean? {
        var cls: Class<*>? = target.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && !cls.name.startsWith("android.") && steps < 4) {
            val field = runCatching { cls.getDeclaredField(fieldName) }.getOrNull()
            if (field != null && !Modifier.isStatic(field.modifiers) && field.type == java.lang.Boolean.TYPE) {
                return runCatching {
                    field.isAccessible = true
                    field.getBoolean(target)
                }.getOrNull()
            }
            cls = cls.superclass
            steps++
        }
        return null
    }

    // ---- R8-Proof Jetpack Compose LayoutNode Hit-Testing ----

    internal data class ExtractedXMediaHints(
        val tweetVideoUrls: MutableList<String> = ArrayList(2),
        val thumbUrls: MutableList<String> = ArrayList(2),
        val imageUrls: MutableList<String> = ArrayList(4),
        val files: MutableList<File> = ArrayList(2),
        var bitmap: Bitmap? = null
    ) {
        val hasAny: Boolean
            get() = tweetVideoUrls.isNotEmpty() ||
                thumbUrls.isNotEmpty() ||
                imageUrls.isNotEmpty() ||
                files.isNotEmpty() ||
                bitmap != null
    }

    private data class ComposeMediaHit(
        val area: Float,
        val hints: ExtractedXMediaHints
    )

    private class ComposeProbeStats {
        var semOwnerFound: Boolean = false
        var semRootFound: Boolean = false
        var semNodesVisited: Int = 0
        var semRectsOk: Int = 0
        var semContains: Int = 0
        var semPlaced: Int = 0
        var semHits: Int = 0
        var sampleRect: BoundsRect? = null
        var layRootFound: Boolean = false
        var layNodesVisited: Int = 0
        var layHits: Int = 0
        var hitStrategy: String = "none"

        fun recordSampleRect(rect: BoundsRect) {
            val cur = sampleRect
            if (cur == null) {
                sampleRect = rect
            } else if ((cur.width() < MIN_COMPOSE_NODE_PX || cur.height() < MIN_COMPOSE_NODE_PX) &&
                rect.width() >= MIN_COMPOSE_NODE_PX && rect.height() >= MIN_COMPOSE_NODE_PX
            ) {
                sampleRect = rect
            }
        }

        fun toSummary(hints: ExtractedXMediaHints?): String {
            val h = hints
            val semDetail = if (semNodesVisited > 0 && semHits == 0) {
                val sampleStr = sampleRect?.let {
                    " sample=(${it.left.toInt()},${it.top.toInt()},${it.right.toInt()},${it.bottom.toInt()})"
                }.orEmpty()
                "b=$semRectsOk,c=$semContains,p=$semPlaced$sampleStr"
            } else {
                ""
            }
            return "sem=$semOwnerFound/$semRootFound(n=$semNodesVisited,h=$semHits" +
                "${if (semDetail.isNotEmpty()) ",$semDetail" else ""}) " +
                "lay=$layRootFound(n=$layNodesVisited,h=$layHits) " +
                "strat=$hitStrategy gif=${h?.tweetVideoUrls?.size ?: 0} " +
                "th=${h?.thumbUrls?.size ?: 0} img=${h?.imageUrls?.size ?: 0} " +
                "file=${h?.files?.size ?: 0} bmp=${if (h?.bitmap != null) 1 else 0}"
        }
    }

    private fun findComposeHostForView(view: View): View? {
        if (view.javaClass.name.contains("AndroidComposeView")) return view
        if (view.javaClass.name == "androidx.compose.ui.platform.ComposeView" && view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                if (child is ViewGroup) return child
            }
        }
        val parent = view.parent as? View
        if (parent != null && parent.javaClass.name == "androidx.compose.ui.platform.ComposeView") {
            return view
        }
        return null
    }

    internal data class BoundsRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        fun width(): Float = right - left
        fun height(): Float = bottom - top
        fun contains(x: Float, y: Float): Boolean = x in left..right && y in top..bottom
        fun offsetContains(x: Float, y: Float, dx: Float, dy: Float): Boolean =
            x in (left + dx)..(right + dx) && y in (top + dy)..(bottom + dy)
    }

    internal data class ResolvedBounds(
        val rect: BoundsRect,
        val isConfirmedWindowSpace: Boolean
    )

    private fun hitTestComposeMedia(
        composeHost: View,
        touchX: Float,
        touchY: Float,
        checkDiskFiles: Boolean = true,
        probeStats: ComposeProbeStats? = null,
        isCancelled: () -> Boolean
    ): ExtractedXMediaHints? {
        if (isCancelled()) return null
        val loc = IntArray(2)
        composeHost.getLocationOnScreen(loc)
        val localX = touchX - loc[0]
        val localY = touchY - loc[1]
        if (localX < 0f || localY < 0f || localX > composeHost.width || localY > composeHost.height) {
            return null
        }

        // Strategy 1 (Primary): Compose SemanticsOwner -> SemanticsNode boundsInWindow
        // Already accounts for LazyColumn scroll offsets, clipping, and modifier transforms.
        hitTestComposeSemantics(
            composeHost = composeHost,
            touchX = touchX,
            touchY = touchY,
            hostScreenX = loc[0].toFloat(),
            hostScreenY = loc[1].toFloat(),
            checkDiskFiles = checkDiskFiles,
            probeStats = probeStats,
            isCancelled = isCancelled
        )?.let {
            probeStats?.hitStrategy = "semantics"
            return it
        }

        // Strategy 2 (Fallback): R8-proof LayoutNode tree walk with isPlaced filter + LayoutCoordinates/Placeable geometry
        val rootLayoutNode = findComposeRootLayoutNode(composeHost) ?: return null
        probeStats?.layRootFound = true
        val hits = ArrayList<ComposeMediaHit>(6)
        val visitedNodes = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun walkLayoutNode(node: Any, parentOffsetX: Float, parentOffsetY: Float, depth: Int) {
            if (depth > 40 || visitedNodes.size >= COMPOSE_VISIT_LIMIT || isCancelled()) return
            if (!visitedNodes.add(node)) return
            if (depth > 0 && !isLayoutNodePlaced(node)) return

            val bounds = readLayoutNodeBounds(node, parentOffsetX, parentOffsetY, loc[0].toFloat(), loc[1].toFloat())
            val nodeX = bounds?.left ?: parentOffsetX
            val nodeY = bounds?.top ?: parentOffsetY

            // Prune only when bounds are definitely known and completely outside the touch point
            val containsTouch = bounds == null || bounds.contains(localX, localY)

            val children = readLayoutNodeChildren(node)
            for (child in children) {
                walkLayoutNode(child, nodeX, nodeY, depth + 1)
            }

            if (containsTouch && bounds != null) {
                val w = bounds.width()
                val h = bounds.height()
                if (w >= MIN_COMPOSE_NODE_PX && h >= MIN_COMPOSE_NODE_PX) {
                    val hints = extractXMediaFromLayoutNode(node, checkDiskFiles = checkDiskFiles)
                    if (hints.hasAny) {
                        hits += ComposeMediaHit(area = w * h, hints = hints)
                    }
                }
            }
        }

        walkLayoutNode(rootLayoutNode, 0f, 0f, 0)
        probeStats?.layNodesVisited = visitedNodes.size
        probeStats?.layHits = hits.size
        if (hits.isEmpty()) return null
        probeStats?.hitStrategy = "layout"
        // Smallest bounding media node containing (touchX, touchY) wins (exact in multi-photo grids)
        return hits.minByOrNull { it.area }?.hints
    }

    internal fun hitTestComposeSemanticsForTest(
        composeHostOrOwner: Any,
        touchX: Float,
        touchY: Float,
        hostScreenX: Float = 0f,
        hostScreenY: Float = 0f,
        checkDiskFiles: Boolean = false
    ): ExtractedXMediaHints? {
        val owner = if (composeHostOrOwner is View) {
            findComposeSemanticsOwner(composeHostOrOwner) ?: return null
        } else {
            composeHostOrOwner
        }
        return hitTestComposeSemanticsOwner(
            owner = owner,
            touchX = touchX,
            touchY = touchY,
            hostScreenX = hostScreenX,
            hostScreenY = hostScreenY,
            checkDiskFiles = checkDiskFiles,
            probeStats = null,
            isCancelled = { false }
        )
    }

    private fun hitTestComposeSemantics(
        composeHost: View,
        touchX: Float,
        touchY: Float,
        hostScreenX: Float,
        hostScreenY: Float,
        checkDiskFiles: Boolean = true,
        probeStats: ComposeProbeStats? = null,
        isCancelled: () -> Boolean
    ): ExtractedXMediaHints? {
        val owner = findComposeSemanticsOwner(composeHost) ?: return null
        return hitTestComposeSemanticsOwner(
            owner = owner,
            touchX = touchX,
            touchY = touchY,
            hostScreenX = hostScreenX,
            hostScreenY = hostScreenY,
            checkDiskFiles = checkDiskFiles,
            probeStats = probeStats,
            isCancelled = isCancelled
        )
    }

    private fun hitTestComposeSemanticsOwner(
        owner: Any,
        touchX: Float,
        touchY: Float,
        hostScreenX: Float,
        hostScreenY: Float,
        checkDiskFiles: Boolean,
        probeStats: ComposeProbeStats?,
        isCancelled: () -> Boolean
    ): ExtractedXMediaHints? {
        probeStats?.semOwnerFound = true
        val rootLayoutNodeClass = extractRootLayoutNodeClassFromSemanticsOwner(owner)
        val rootNode = findRootSemanticsNode(owner, rootLayoutNodeClass) ?: return null
        probeStats?.semRootFound = true
        val hits = ArrayList<ComposeMediaHit>(6)
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun walkSemantics(semNode: Any, depth: Int) {
            if (depth > 40 || visited.size >= COMPOSE_VISIT_LIMIT || isCancelled()) return
            if (!visited.add(semNode)) return

            val layoutNode = findLayoutNodeFromSemanticsNode(semNode, rootLayoutNodeClass)
            val resolved = readSemanticsResolvedBounds(
                semNode = semNode,
                layoutNode = layoutNode,
                hostScreenX = hostScreenX,
                hostScreenY = hostScreenY
            )
            if (resolved != null) {
                val bounds = resolved.rect
                probeStats?.semRectsOk = (probeStats?.semRectsOk ?: 0) + 1
                probeStats?.recordSampleRect(bounds)
                val matchesPoint = bounds.contains(touchX, touchY) || (
                    !resolved.isConfirmedWindowSpace &&
                        (hostScreenX != 0f || hostScreenY != 0f) &&
                        bounds.offsetContains(touchX, touchY, hostScreenX, hostScreenY)
                    )
                if (bounds.width() >= MIN_COMPOSE_NODE_PX &&
                    bounds.height() >= MIN_COMPOSE_NODE_PX &&
                    matchesPoint
                ) {
                    probeStats?.semContains = (probeStats?.semContains ?: 0) + 1
                    if (layoutNode != null && isLayoutNodePlaced(layoutNode)) {
                        probeStats?.semPlaced = (probeStats?.semPlaced ?: 0) + 1
                        val hints = extractXMediaFromLayoutNode(layoutNode, checkDiskFiles = checkDiskFiles)
                        if (hints.hasAny) {
                            hits += ComposeMediaHit(area = bounds.width() * bounds.height(), hints = hints)
                        }
                    }
                }
            }

            val children = readSemanticsChildren(semNode)
            for (child in children) {
                walkSemantics(child, depth + 1)
            }
        }

        walkSemantics(rootNode, 0)
        probeStats?.semNodesVisited = visited.size
        probeStats?.semHits = hits.size
        return hits.minByOrNull { it.area }?.hints
    }

    private fun extractRootLayoutNodeClassFromSemanticsOwner(owner: Any): Class<*>? {
        // X 12.53 SemanticsOwner (androidx.compose.ui.semantics.w): field `a: androidx.compose.ui.node.i0` (LayoutNode)
        readDeclaredFieldValue(owner, "a")?.let { aVal ->
            if (isLayoutNodeLike(aVal)) return aVal.javaClass
        }
        for (field in owner.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val v = runCatching {
                field.isAccessible = true
                field.get(owner)
            }.getOrNull() ?: continue
            if (v.javaClass.name.contains("LayoutNode") || isLayoutNodeLike(v)) {
                return v.javaClass
            }
        }
        return null
    }

    private fun isSemanticsNodeLike(obj: Any?, layoutNodeClass: Class<*>?): Boolean {
        if (obj == null) return false
        val name = obj.javaClass.name
        if (name.contains("SemanticsNode") || name == "androidx.compose.ui.semantics.v") return true
        val hasChildrenMethod = obj.javaClass.declaredMethods.any { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.parameterTypes.size == 2 &&
                m.parameterTypes[0] == java.lang.Boolean.TYPE &&
                m.parameterTypes[1] == java.lang.Boolean.TYPE &&
                List::class.java.isAssignableFrom(m.returnType)
        }
        if (!hasChildrenMethod) return false
        if (layoutNodeClass != null) {
            val hasLayoutNodeField = obj.javaClass.declaredFields.any { f ->
                if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) return@any false
                val v = runCatching {
                    f.isAccessible = true
                    f.get(obj)
                }.getOrNull()
                v != null && layoutNodeClass.isInstance(v)
            }
            if (hasLayoutNodeField) return true
        }
        return name.startsWith("androidx.compose.ui.semantics.")
    }

    private fun isSemanticsOwnerLike(obj: Any?): Boolean {
        if (obj == null) return false
        val name = obj.javaClass.name
        if (name.contains("SemanticsOwner") || name == "androidx.compose.ui.semantics.w") return true
        if (!name.startsWith("androidx.compose.ui.semantics.")) return false
        return obj.javaClass.declaredMethods.any { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.parameterTypes.isEmpty() &&
                !m.returnType.isPrimitive &&
                m.returnType.name.startsWith("androidx.compose.ui.semantics.")
        }
    }

    private fun findComposeSemanticsOwner(composeHost: View): Any? {
        runCatching {
            composeHost.javaClass.getMethod("getSemanticsOwner").invoke(composeHost)
        }.getOrNull()?.let { return it }

        var cls: Class<*>? = composeHost.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && !cls.name.startsWith("android.") && steps < 4) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val v = runCatching {
                    field.isAccessible = true
                    field.get(composeHost)
                }.getOrNull() ?: continue
                if (isSemanticsOwnerLike(v)) return v
            }
            cls = cls.superclass
            steps++
        }
        return null
    }

    private fun findRootSemanticsNode(owner: Any, layoutNodeClass: Class<*>? = null): Any? {
        // 1. Standard unobfuscated getters
        for (mName in listOf("getUnmergedRootSemanticsNode", "getRootSemanticsNode")) {
            runCatching { owner.javaClass.getMethod(mName).invoke(owner) }.getOrNull()?.let { return it }
        }
        // 2. X 12.53 exact: SemanticsOwner (`w`).a() -> SemanticsNode (`v`)
        runCatching {
            val m = owner.javaClass.getMethod("a")
            m.isAccessible = true
            if (m.parameterTypes.isEmpty()) m.invoke(owner) else null
        }.getOrNull()?.let { res ->
            if (isSemanticsNodeLike(res, layoutNodeClass)) return res
        }
        // 3. Structural fallback: any 0-arg method returning a SemanticsNode-like object
        for (method in owner.javaClass.declaredMethods) {
            if (Modifier.isStatic(method.modifiers) || method.parameterTypes.isNotEmpty()) continue
            val rt = method.returnType
            if (rt.isPrimitive || rt == Void.TYPE || rt == String::class.java) continue
            if (!rt.name.startsWith("androidx.compose.ui.semantics.") && !rt.name.contains("SemanticsNode")) continue
            val res = runCatching {
                method.isAccessible = true
                method.invoke(owner)
            }.getOrNull() ?: continue
            if (isSemanticsNodeLike(res, layoutNodeClass)) return res
        }
        // 4. Field fallback
        for (field in owner.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val v = runCatching {
                field.isAccessible = true
                field.get(owner)
            }.getOrNull() ?: continue
            if (isSemanticsNodeLike(v, layoutNodeClass)) return v
        }
        return null
    }

    private fun isComposeRectClass(cls: Class<*>): Boolean {
        if (cls.isPrimitive || cls == Any::class.java) return false
        if (cls.name == "androidx.compose.ui.geometry.b" || cls.name.endsWith(".Rect")) return true
        var floatCount = 0
        for (f in cls.declaredFields) {
            if (Modifier.isStatic(f.modifiers) || f.isSynthetic) continue
            if (f.type == java.lang.Float.TYPE) floatCount++
            else return false
        }
        return floatCount == 4
    }

    private fun readSemanticsBoundsInWindow(
        semNode: Any,
        layoutNode: Any?,
        hostScreenX: Float,
        hostScreenY: Float
    ): BoundsRect? = readSemanticsResolvedBounds(semNode, layoutNode, hostScreenX, hostScreenY)?.rect

    private fun readSemanticsResolvedBounds(
        semNode: Any,
        layoutNode: Any?,
        hostScreenX: Float,
        hostScreenY: Float
    ): ResolvedBounds? {
        runCatching { semNode.javaClass.getMethod("getBoundsInWindow").invoke(semNode) }.getOrNull()?.let { rectObj ->
            extractComposeBoundsRect(rectObj)?.let { return ResolvedBounds(it, isConfirmedWindowSpace = true) }
        }
        runCatching { semNode.javaClass.getMethod("getBoundsInRoot").invoke(semNode) }.getOrNull()?.let { rectObj ->
            extractComposeBoundsRect(rectObj)?.let { r ->
                return ResolvedBounds(
                    BoundsRect(
                        r.left + hostScreenX,
                        r.top + hostScreenY,
                        r.right + hostScreenX,
                        r.bottom + hostScreenY
                    ),
                    isConfirmedWindowSpace = true
                )
            }
        }

        // X 12.53 R8-proof: SemanticsNode (`v`) has 0-arg methods `g()`, `h()`, `m()` returning
        // `androidx.compose.ui.geometry.b` (4-float Rect: a, b, c, d = left, top, right, bottom).
        val candidateMethods = ArrayList<java.lang.reflect.Method>(6)
        val seenNames = HashSet<String>(6)
        for (name in listOf("g", "h", "m")) {
            val m = runCatching { semNode.javaClass.getMethod(name) }.getOrNull() ?: continue
            if (m.parameterTypes.isEmpty() && isComposeRectClass(m.returnType)) {
                m.isAccessible = true
                candidateMethods += m
                seenNames += m.name
            }
        }
        for (m in semNode.javaClass.declaredMethods) {
            if (Modifier.isStatic(m.modifiers) || m.parameterTypes.isNotEmpty() || m.name in seenNames) continue
            if (isComposeRectClass(m.returnType)) {
                m.isAccessible = true
                candidateMethods += m
            }
        }

        val rects = ArrayList<BoundsRect>(4)
        for (m in candidateMethods) {
            val obj = runCatching { m.invoke(semNode) }.getOrNull() ?: continue
            val r = extractComposeBoundsRect(obj) ?: continue
            if (r.width() > 4f && r.height() > 4f &&
                r.left in -16384f..32768f && r.top in -16384f..32768f &&
                r.right in -16384f..32768f && r.bottom in -16384f..32768f
            ) {
                rects += r
            }
        }
        if (rects.isNotEmpty()) {
            // If host is offset from window origin (e.g. status bar), detect exact (window, root) pair
            if (hostScreenX != 0f || hostScreenY != 0f) {
                for (win in rects) {
                    val hasMatchingRoot = rects.any { root ->
                        root !== win &&
                            kotlin.math.abs((root.left + hostScreenX) - win.left) <= 4f &&
                            kotlin.math.abs((root.top + hostScreenY) - win.top) <= 4f &&
                            kotlin.math.abs(root.width() - win.width()) <= 4f &&
                            kotlin.math.abs(root.height() - win.height()) <= 4f
                    }
                    if (hasMatchingRoot) return ResolvedBounds(win, isConfirmedWindowSpace = true)
                }
            }
            // Prefer rect matching the attached LayoutNode coordinator's measured size (excludes boundsInParent/touchBounds)
            val coordSize = layoutNode?.let { findNodeCoordinator(it) }?.let { readCoordinatorSize(it) }
            if (coordSize != null) {
                val (cw, ch) = coordSize
                val sizeMatched = rects.filter {
                    kotlin.math.abs(it.width() - cw) <= 4f && kotlin.math.abs(it.height() - ch) <= 4f
                }
                if (sizeMatched.isNotEmpty()) {
                    // Among size-matched rects, window-space rect has the largest top/left (if host offset >= 0)
                    val best = sizeMatched.maxByOrNull { it.top + it.left }
                    if (best != null) return ResolvedBounds(best, isConfirmedWindowSpace = false)
                }
            }
            // Fallback: pick largest-offset valid rect (avoids parent-local (0,0) rect)
            val best = rects.maxByOrNull { if (it.left != 0f || it.top != 0f) it.top * 10000f + it.left else -1f }
            if (best != null) return ResolvedBounds(best, isConfirmedWindowSpace = false)
        }
        return null
    }

    internal fun extractComposeBoundsRect(rectObj: Any?): BoundsRect? {
        if (rectObj == null) return null
        if (rectObj is BoundsRect) return rectObj
        // Try standard Compose Rect getters first
        val l = runCatching { (rectObj.javaClass.getMethod("getLeft").invoke(rectObj) as? Number)?.toFloat() }.getOrNull()
        val t = runCatching { (rectObj.javaClass.getMethod("getTop").invoke(rectObj) as? Number)?.toFloat() }.getOrNull()
        val r = runCatching { (rectObj.javaClass.getMethod("getRight").invoke(rectObj) as? Number)?.toFloat() }.getOrNull()
        val b = runCatching { (rectObj.javaClass.getMethod("getBottom").invoke(rectObj) as? Number)?.toFloat() }.getOrNull()
        if (l != null && t != null && r != null && b != null && r > l && b > t) {
            return BoundsRect(l, t, r, b)
        }
        // R8-proof: androidx.compose.ui.geometry.b (Rect) has exactly 4 float fields.
        // Read deterministically by name (ART getDeclaredFields() does not guarantee order!).
        val floatFields = ArrayList<java.lang.reflect.Field>(4)
        for (field in rectObj.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.isSynthetic || field.type != java.lang.Float.TYPE) continue
            floatFields += field
        }
        if (floatFields.size != 4) return null
        val byName = floatFields.associateBy { it.name }
        val orderedFields = when {
            byName.keys.containsAll(listOf("left", "top", "right", "bottom")) ->
                listOf(byName.getValue("left"), byName.getValue("top"), byName.getValue("right"), byName.getValue("bottom"))
            byName.keys.containsAll(listOf("a", "b", "c", "d")) ->
                listOf(byName.getValue("a"), byName.getValue("b"), byName.getValue("c"), byName.getValue("d"))
            else -> floatFields.sortedBy { it.name }
        }
        val vals = FloatArray(4)
        for (i in 0 until 4) {
            val f = runCatching {
                orderedFields[i].isAccessible = true
                orderedFields[i].getFloat(rectObj)
            }.getOrNull() ?: return null
            if (!f.isFinite()) return null
            vals[i] = f
        }
        if (vals[2] > vals[0] && vals[3] > vals[1]) {
            return BoundsRect(vals[0], vals[1], vals[2], vals[3])
        }
        return null
    }

    internal fun extractComposeRect(rectObj: Any?): RectF? {
        if (rectObj is RectF) return rectObj
        val b = extractComposeBoundsRect(rectObj) ?: return null
        return RectF(b.left, b.top, b.right, b.bottom)
    }

    private fun readSemanticsChildren(semNode: Any): List<Any> {
        // 1. Standard unobfuscated getters
        for (mName in listOf("getChildren", "getReplacedChildren\$ui_release")) {
            val res = runCatching { semNode.javaClass.getMethod(mName).invoke(semNode) }.getOrNull() ?: continue
            if (res is List<*>) return res.filterNotNull()
        }
        // 2. X 12.53 exact: SemanticsNode (`v`).i(false, false) -> List
        runCatching {
            val m = semNode.javaClass.getMethod("i", java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)
            m.isAccessible = true
            if (List::class.java.isAssignableFrom(m.returnType)) m.invoke(semNode, false, false) else null
        }.getOrNull()?.let { res ->
            if (res is List<*>) return res.filterNotNull()
        }
        // 3. Structural fallback: any declared (Boolean, Boolean) -> List method
        for (method in semNode.javaClass.declaredMethods) {
            if (Modifier.isStatic(method.modifiers)) continue
            val params = method.parameterTypes
            if (params.size == 2 &&
                params[0] == java.lang.Boolean.TYPE &&
                params[1] == java.lang.Boolean.TYPE &&
                List::class.java.isAssignableFrom(method.returnType)
            ) {
                val res = runCatching {
                    method.isAccessible = true
                    method.invoke(semNode, false, false)
                }.getOrNull()
                if (res is List<*>) return res.filterNotNull()
            }
        }
        return emptyList()
    }

    private fun findLayoutNodeFromSemanticsNode(semNode: Any, expectedLayoutNodeClass: Class<*>? = null): Any? {
        runCatching { semNode.javaClass.getMethod("getLayoutNode\$ui_release").invoke(semNode) }.getOrNull()?.let { return it }
        // X 12.53 exact: field `c: androidx.compose.ui.node.i0` (LayoutNode)
        readDeclaredFieldValue(semNode, "c")?.let { cVal ->
            if (expectedLayoutNodeClass != null && expectedLayoutNodeClass.isInstance(cVal)) return cVal
            if (cVal.javaClass.name.contains("LayoutNode") || isLayoutNodeLike(cVal)) return cVal
        }
        for (field in semNode.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val v = runCatching {
                field.isAccessible = true
                field.get(semNode)
            }.getOrNull() ?: continue
            if (expectedLayoutNodeClass != null && expectedLayoutNodeClass.isInstance(v)) return v
            if (v.javaClass.name.contains("LayoutNode") || isLayoutNodeLike(v)) return v
        }
        return null
    }

    private fun isLayoutNodeLike(obj: Any?): Boolean {
        if (obj == null) return false
        val name = obj.javaClass.name
        if (name.contains("LayoutNode") || name == "androidx.compose.ui.node.i0") return true
        // X 12.53 structural: LayoutNode holds NodeChain (`H`) with Modifier.Node head (`f`) and outerCoordinator (`d`)
        val hVal = readDeclaredFieldValue(obj, "H")
        if (hVal != null && isNodeChainLike(hVal)) return true
        return false
    }

    private fun isNodeChainLike(obj: Any?): Boolean {
        if (obj == null) return false
        val name = obj.javaClass.name
        if (name.contains("NodeChain") || name == "androidx.compose.ui.node.j1") return true
        if (name.startsWith("android.") || name.startsWith("java.")) return false
        val hasOuter = readDeclaredFieldValue(obj, "d")?.let { isCoordinatorLike(it) } == true
        val hasHead = readDeclaredFieldValue(obj, "f") != null
        return hasOuter && hasHead
    }

    private fun isCoordinatorLike(obj: Any?): Boolean {
        if (obj == null) return false
        val name = obj.javaClass.name
        if (name.contains("Coordinator") || name == "androidx.compose.ui.node.n1") return true
        if (name.startsWith("android.") || name.startsWith("java.")) return false
        return readCoordinatorSize(obj) != null
    }

    internal fun isLayoutNodePlaced(node: Any): Boolean {
        runCatching {
            val m = node.javaClass.getMethod("isPlaced")
            m.isAccessible = true
            val res = m.invoke(node)
            if (res is Boolean) return res
        }
        val coordinator = findNodeCoordinator(node)
        if (coordinator != null) {
            runCatching {
                val m = coordinator.javaClass.getMethod("isAttached")
                m.isAccessible = true
                val res = m.invoke(coordinator)
                if (res is Boolean && !res) return false
            }
        }
        return true
    }

    private fun findComposeRootLayoutNode(composeHost: View): Any? {
        runCatching {
            composeHost.javaClass.getMethod("getRoot").invoke(composeHost)
        }.getOrNull()?.let { return it }

        // In Compose, SemanticsOwner.rootLayoutNode (field `a`) IS AndroidComposeView.root
        findComposeSemanticsOwner(composeHost)?.let { owner ->
            readDeclaredFieldValue(owner, "a")?.let { aVal ->
                if (isLayoutNodeLike(aVal)) return aVal
            }
        }

        var cls: Class<*>? = composeHost.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && !cls.name.startsWith("android.") && steps < 4) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(composeHost)
                }.getOrNull() ?: continue
                if (value.javaClass.name.contains("LayoutNode") || isLayoutNodeLike(value)) {
                    return value
                }
            }
            cls = cls.superclass
            steps++
        }
        return null
    }

    private fun readLayoutNodeChildren(node: Any): List<Any> {
        // Try standard Compose methods first
        for (methodName in listOf("getZSortedChildren", "get_children\$ui_release", "getChildren\$ui_release")) {
            val res = runCatching { node.javaClass.getMethod(methodName).invoke(node) }.getOrNull() ?: continue
            extractListFromComposeCollection(res)?.let { if (it.isNotEmpty()) return it }
        }
        // R8-proof: scan fields for MutableVector / List containing LayoutNode instances
        val nodeClass = node.javaClass
        for (field in nodeClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val v = runCatching {
                field.isAccessible = true
                field.get(node)
            }.getOrNull() ?: continue
            val list = extractListFromComposeCollection(v)
            if (list != null && list.isNotEmpty() && list.first().javaClass == nodeClass) {
                return list
            }
        }
        return emptyList()
    }

    internal fun extractListFromComposeCollection(obj: Any): List<Any>? {
        if (obj is List<*>) return obj.filterNotNull()
        if (obj is Array<*>) return obj.filterNotNull()
        // Compose MutableVector / MutableVectorWithMutationTracking wraps an Object[] + int size
        var cls: Class<*>? = obj.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && steps < 3) {
            var arr: Array<*>? = null
            var namedSize = -1
            val intValues = ArrayList<Int>(2)
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val v = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                when {
                    v is Array<*> && arr == null -> arr = v
                    v is Int -> {
                        if (field.name == "size") {
                            namedSize = v
                        } else {
                            intValues += v
                        }
                    }
                    v is List<*> -> return v.filterNotNull()
                    v.javaClass.name.contains("MutableVector") -> {
                        extractListFromComposeCollection(v)?.let { return it }
                    }
                }
            }
            if (arr != null) {
                // Avoid picking an unrelated Int field when multiple Int fields exist on a wrapper:
                // MutableVector packs non-null elements contiguously at [0..size).
                val limit = when {
                    namedSize in 0..arr.size -> namedSize
                    intValues.size == 1 && intValues[0] in 0..arr.size -> intValues[0]
                    else -> {
                        var count = 0
                        while (count < arr.size && arr[count] != null) count++
                        count
                    }
                }
                val out = ArrayList<Any>(limit)
                for (i in 0 until limit) {
                    arr[i]?.let { out += it }
                }
                return out
            }
            cls = cls.superclass
            steps++
        }
        return null
    }

    private fun readLayoutNodeBounds(
        node: Any,
        parentX: Float,
        parentY: Float,
        hostScreenX: Float,
        hostScreenY: Float
    ): BoundsRect? {
        // Look for outerCoordinator / NodeCoordinator holding LayoutCoordinates / Placeable geometry
        val coordinator = findNodeCoordinator(node) ?: return null
        val (w, h) = readCoordinatorSize(coordinator) ?: return null
        if (w <= 0 || h <= 0) return null

        // Prefer exact LayoutCoordinates.localToRoot / localToWindow when unobfuscated
        readCoordinatorLocalPositionInRoot(coordinator, hostScreenX, hostScreenY)?.let { (absX, absY) ->
            return BoundsRect(absX, absY, absX + w, absY + h)
        }

        val (relX, relY) = readCoordinatorPosition(coordinator, (w.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL))
        val left = parentX + relX
        val top = parentY + relY
        return BoundsRect(left, top, left + w, top + h)
    }

    private fun readCoordinatorLocalPositionInRoot(
        coordinator: Any,
        hostScreenX: Float,
        hostScreenY: Float
    ): Pair<Float, Float>? {
        val methods = coordinator.javaClass.methods
        for (m in methods) {
            if (m.parameterTypes.size != 1 || m.parameterTypes[0] != java.lang.Long.TYPE || m.returnType != java.lang.Long.TYPE) {
                continue
            }
            val name = m.name
            val isRoot = name.startsWith("localToRoot")
            val isWindow = !isRoot && name.startsWith("localToWindow")
            if (!isRoot && !isWindow) continue
            val packed = runCatching { m.invoke(coordinator, 0L) as? Long }.getOrNull() ?: continue
            val x = java.lang.Float.intBitsToFloat((packed shr 32).toInt())
            val y = java.lang.Float.intBitsToFloat((packed and 0xFFFFFFFFL).toInt())
            if (x.isFinite() && y.isFinite() && x in -16384f..16384f && y in -16384f..16384f) {
                return if (isWindow) {
                    (x - hostScreenX) to (y - hostScreenY)
                } else {
                    x to y
                }
            }
        }
        return null
    }

    private fun findNodeChain(node: Any): Any? {
        // X 12.53 exact: LayoutNode (`i0`).H -> NodeChain (`j1`)
        readDeclaredFieldValue(node, "H")?.let { hVal ->
            if (isNodeChainLike(hVal)) return hVal
        }
        for (field in node.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val v = runCatching {
                field.isAccessible = true
                field.get(node)
            }.getOrNull() ?: continue
            if (isNodeChainLike(v)) return v
        }
        return null
    }

    private fun findNodeCoordinator(node: Any): Any? {
        runCatching {
            node.javaClass.getMethod("getOuterCoordinator\$ui_release").invoke(node)
        }.getOrNull()?.let { return it }

        // X 12.53 exact: LayoutNode (`i0`).H (`j1` NodeChain).d (`n1` outerCoordinator)
        findNodeChain(node)?.let { chain ->
            readDeclaredFieldValue(chain, "d")?.let { dVal ->
                if (isCoordinatorLike(dVal)) return dVal
            }
            for (nf in chain.javaClass.declaredFields) {
                if (Modifier.isStatic(nf.modifiers) || nf.type.isPrimitive) continue
                val nv = runCatching {
                    nf.isAccessible = true
                    nf.get(chain)
                }.getOrNull() ?: continue
                if (isCoordinatorLike(nv)) return nv
            }
        }

        for (field in node.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val v = runCatching {
                field.isAccessible = true
                field.get(node)
            }.getOrNull() ?: continue
            val name = v.javaClass.name
            if (name.contains("Coordinator") || name == "androidx.compose.ui.node.n1") {
                return v
            }
        }
        return null
    }

    internal fun readCoordinatorSize(coordinator: Any): Pair<Int, Int>? {
        // 1. Try unobfuscated Placeable getters first
        val mw = runCatching { (coordinator.javaClass.getMethod("getWidth").invoke(coordinator) as? Number)?.toInt() }.getOrNull()
        val mh = runCatching { (coordinator.javaClass.getMethod("getHeight").invoke(coordinator) as? Number)?.toInt() }.getOrNull()
        if (mw != null && mh != null && mw in 1..16384 && mh in 1..16384) {
            return mw to mh
        }

        // 2. Field scan (handles both unminified names AND R8-minified Placeable fields!)
        // Placeable stores width: Int, height: Int, and measuredSize: Long == (width << 32) | height.
        var cls: Class<*>? = coordinator.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && steps < 6) {
            var widthFieldVal = -1
            var heightFieldVal = -1
            val ints = ArrayList<Int>(4)
            val longs = ArrayList<Long>(4)
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val fname = field.name.lowercase(Locale.US)
                if (field.type == java.lang.Integer.TYPE) {
                    val v = runCatching {
                        field.isAccessible = true
                        field.getInt(coordinator)
                    }.getOrDefault(-1)
                    if (fname == "width" || fname == "measuredwidth") widthFieldVal = v
                    else if (fname == "height" || fname == "measuredheight") heightFieldVal = v
                    if (v in 1..16384) ints += v
                } else if (field.type == java.lang.Long.TYPE) {
                    val packed = runCatching {
                        field.isAccessible = true
                        field.getLong(coordinator)
                    }.getOrDefault(0L)
                    if (fname.contains("size") || fname.contains("measured")) {
                        val w = (packed shr 32).toInt()
                        val h = (packed and 0xFFFFFFFFL).toInt()
                        if (w in 1..16384 && h in 1..16384) return w to h
                    }
                    longs += packed
                }
            }
            if (widthFieldVal in 1..16384 && heightFieldVal in 1..16384) {
                return widthFieldVal to heightFieldVal
            }
            // R8-minified Placeable invariant: packed Long measuredSize matches two Int fields (w, h)
            if (ints.size >= 2 && longs.isNotEmpty()) {
                for (packed in longs) {
                    val w = (packed shr 32).toInt()
                    val h = (packed and 0xFFFFFFFFL).toInt()
                    if (w in 1..16384 && h in 1..16384 && w in ints && h in ints) {
                        return w to h
                    }
                }
            }
            cls = cls.superclass
            steps++
        }
        return null
    }

    internal fun readCoordinatorPosition(coordinator: Any, measuredSizePacked: Long = 0L): Pair<Float, Float> {
        // 1. Named getters/fields first
        for (m in coordinator.javaClass.methods) {
            if (m.parameterTypes.isEmpty() && m.returnType == java.lang.Long.TYPE && m.name.startsWith("getPosition")) {
                val packed = runCatching { m.invoke(coordinator) as? Long }.getOrNull() ?: continue
                val x = (packed shr 32).toInt()
                val y = (packed and 0xFFFFFFFFL).toInt()
                if (x in -16384..16384 && y in -16384..16384) {
                    return x.toFloat() to y.toFloat()
                }
            }
        }
        var cls: Class<*>? = coordinator.javaClass
        var steps = 0
        var r8Fallback: Pair<Float, Float>? = null
        while (cls != null && cls != Any::class.java && steps < 5) {
            val isPlaceableClass = cls.name.endsWith(".Placeable") || cls.declaredFields.count {
                !Modifier.isStatic(it.modifiers) && it.type == java.lang.Integer.TYPE
            } >= 2 && cls.declaredFields.count {
                !Modifier.isStatic(it.modifiers) && it.type == java.lang.Long.TYPE
            } >= 2
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type != java.lang.Long.TYPE) continue
                val packed = runCatching {
                    field.isAccessible = true
                    field.getLong(coordinator)
                }.getOrDefault(0L)
                val x = (packed shr 32).toInt()
                val y = (packed and 0xFFFFFFFFL).toInt()
                val fname = field.name.lowercase(Locale.US)
                if (fname.contains("position") || fname.contains("offset")) {
                    if (x in -16384..16384 && y in -16384..16384) {
                        return x.toFloat() to y.toFloat()
                    }
                } else if (!isPlaceableClass && r8Fallback == null && packed != 0L && packed != measuredSizePacked) {
                    if (x in -16384..16384 && y in -16384..16384) {
                        r8Fallback = x.toFloat() to y.toFloat()
                    }
                }
            }
            cls = cls.superclass
            steps++
        }
        return r8Fallback ?: (0f to 0f)
    }

    private fun extractXMediaFromLayoutNode(node: Any, checkDiskFiles: Boolean = true): ExtractedXMediaHints {
        val hints = ExtractedXMediaHints()
        val chain = findNodeChain(node)
        if (chain != null) {
            // Walk Modifier.Node linked list: NodeChain (`j1`).f (head) -> follow `f` (child), checking `n: Boolean` (attached)
            val head = readDeclaredFieldValue(chain, "f") ?: run {
                chain.javaClass.declaredFields.firstNotNullOfOrNull { f ->
                    if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) return@firstNotNullOfOrNull null
                    val v = runCatching {
                        f.isAccessible = true
                        f.get(chain)
                    }.getOrNull() ?: return@firstNotNullOfOrNull null
                    val vName = v.javaClass.name
                    if (vName == "androidx.compose.ui.s" || vName.contains("Modifier")) v else null
                }
            }
            if (head != null) {
                val visitedChain = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                var modNode: Any? = head
                var hops = 0
                while (modNode != null && hops < 40 && visitedChain.add(modNode)) {
                    val isAttached = readDeclaredBooleanField(modNode, "n") ?: true
                    if (isAttached) {
                        val nodeVisited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                        // Scan this Modifier.Node's own fields without wandering into parent/child/coordinator boilerplate
                        scanModifierNodeFields(
                            modNode = modNode,
                            visited = nodeVisited,
                            hints = hints,
                            checkDiskFiles = checkDiskFiles
                        )
                    }
                    modNode = readDeclaredFieldValue(modNode, "f")
                    hops++
                }
                if (hints.hasAny) return hints
            }
        }

        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        // Fallback: inspect named Modifier / NodeChain / Painter fields (do not walk into child LayoutNodes)
        for (field in node.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(node)
            }.getOrNull() ?: continue
            val clsName = value.javaClass.name
            if (clsName.contains("LayoutNode") || clsName.contains("MutableVector")) continue
            if (clsName.contains("Modifier") || clsName.contains("NodeChain") || clsName.contains("Painter") ||
                clsName == "androidx.compose.ui.node.j1" || clsName == "androidx.compose.ui.s"
            ) {
                scanObjectIntoHints(value, depth = 0, maxDepth = 5, visited = visited, hints = hints, checkDiskFiles = checkDiskFiles)
            }
        }
        return hints
    }

    private fun scanModifierNodeFields(
        modNode: Any,
        visited: MutableSet<Any>,
        hints: ExtractedXMediaHints,
        checkDiskFiles: Boolean
    ) {
        visited.add(modNode)
        var cur: Class<*>? = modNode.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 5) {
            val isBaseModifierNode = cur.name == "androidx.compose.ui.s" || cur.name.endsWith(".Modifier\$Node")
            if (isBaseModifierNode) break
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.isSynthetic || field.type.isPrimitive) continue
                // Skip Modifier.Node tree/coordinator links (parent `e`, child `f`, coordinator `h`)
                // so the outer chain loop controls attachment filtering and avoids wasting scan budget.
                val fName = field.name
                if ((fName == "e" || fName == "f" || fName == "h") &&
                    field.type != String::class.java &&
                    field.type != Uri::class.java &&
                    field.type != File::class.java &&
                    field.type != Bitmap::class.java
                ) {
                    continue
                }
                val v = runCatching {
                    field.isAccessible = true
                    field.get(modNode)
                }.getOrNull() ?: continue
                scanObjectIntoHints(v, depth = 1, maxDepth = 6, visited = visited, hints = hints, checkDiskFiles = checkDiskFiles)
            }
            cur = cur.superclass
            steps++
        }
    }

    internal fun scanObjectForXMedia(
        root: Any?,
        maxDepth: Int = 4,
        checkDiskFiles: Boolean = true
    ): ExtractedXMediaHints {
        val hints = ExtractedXMediaHints()
        if (root == null) return hints
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        scanObjectIntoHints(root, depth = 0, maxDepth = maxDepth, visited = visited, hints = hints, checkDiskFiles = checkDiskFiles)
        return hints
    }

    private fun scanObjectIntoHints(
        rawObj: Any?,
        depth: Int,
        maxDepth: Int,
        visited: MutableSet<Any>,
        hints: ExtractedXMediaHints,
        checkDiskFiles: Boolean = true
    ) {
        if (rawObj == null || depth > maxDepth || visited.size >= OBJECT_SCAN_LIMIT) return
        val obj = when (rawObj) {
            is Reference<*> -> rawObj.get() ?: return
            is AtomicReference<*> -> rawObj.get() ?: return
            is Lazy<*> -> if (rawObj.isInitialized()) runCatching { rawObj.value }.getOrNull() ?: return else return
            else -> rawObj
        }
        if (!visited.add(obj)) return

        when (obj) {
            is String -> {
                recordStringHint(obj, hints, checkDiskFiles = checkDiskFiles)
                return
            }
            is Uri -> {
                recordStringHint(obj.toString(), hints, checkDiskFiles = checkDiskFiles)
                return
            }
            is File -> {
                val normalizedPath = obj.path.replace('\\', '/')
                if ("/image_cache/" in normalizedPath &&
                    (!checkDiskFiles || (obj.isFile && obj.length() in MIN_IMAGE_BYTES..MAX_IMAGE_BYTES))
                ) {
                    if (obj !in hints.files) hints.files += obj
                }
                return
            }
            is Bitmap -> {
                if (!obj.isRecycled && obj.width >= 64 && obj.height >= 64) {
                    val prev = hints.bitmap
                    if (prev == null || obj.width.toLong() * obj.height.toLong() > prev.width.toLong() * prev.height.toLong()) {
                        hints.bitmap = obj
                    }
                }
                return
            }
        }

        val clsName = obj.javaClass.name
        val shortName = clsName.substringAfterLast('$').substringAfterLast('.')
        if (depth > 0 && (
                obj is Context ||
                    obj is View ||
                    obj is ClassLoader ||
                    obj is Thread ||
                    shortName.contains("LayoutNode") ||
                    clsName == "androidx.compose.ui.node.i0" ||
                    clsName == "androidx.compose.ui.node.j1" ||
                    clsName == "androidx.compose.ui.node.n1" ||
                    shortName.contains("Coordinator") ||
                    shortName.contains("SemanticsOwner") ||
                    clsName == "androidx.compose.ui.semantics.w" ||
                    clsName.startsWith("android.os.") ||
                    clsName.startsWith("java.lang.reflect.")
                )
        ) {
            return
        }

        if (obj is Iterable<*>) {
            for (item in obj.take(10)) {
                scanObjectIntoHints(item, depth + 1, maxDepth, visited, hints, checkDiskFiles = checkDiskFiles)
            }
            return
        }
        if (obj is Array<*>) {
            for (item in obj.take(10)) {
                scanObjectIntoHints(item, depth + 1, maxDepth, visited, hints, checkDiskFiles = checkDiskFiles)
            }
            return
        }
        if (obj is Map<*, *>) {
            for (v in obj.values.take(10)) {
                scanObjectIntoHints(v, depth + 1, maxDepth, visited, hints, checkDiskFiles = checkDiskFiles)
            }
            return
        }

        var cur: Class<*>? = obj.javaClass
        var hops = 0
        while (cur != null &&
            cur != Any::class.java &&
            !(obj is View && cur.name.startsWith("android.")) &&
            hops < 6
        ) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.isSynthetic || field.type.isPrimitive) continue
                val v = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                scanObjectIntoHints(v, depth + 1, maxDepth, visited, hints, checkDiskFiles = checkDiskFiles)
            }
            cur = cur.superclass
            hops++
        }
    }

    private fun recordStringHint(
        raw: String,
        hints: ExtractedXMediaHints,
        checkDiskFiles: Boolean = true
    ) {
        if (raw.length < 18 || raw.length > 2048) return
        if ("twimg.com" !in raw && !raw.startsWith("/")) return
        if (raw.startsWith("/")) {
            if ("/image_cache/" in raw && raw.endsWith(".1")) {
                val f = File(raw)
                val valid = if (checkDiskFiles) {
                    f.isFile && f.length() in MIN_IMAGE_BYTES..MAX_IMAGE_BYTES
                } else {
                    true
                }
                if (valid && f !in hints.files) {
                    hints.files += f
                }
            }
            return
        }
        val trimmed = raw.trim()
        when {
            isTweetVideoGifUrl(trimmed) -> if (trimmed !in hints.tweetVideoUrls) hints.tweetVideoUrls += trimmed
            TWEET_VIDEO_THUMB_REGEX.matches(trimmed) -> if (trimmed !in hints.thumbUrls) hints.thumbUrls += trimmed
            isPbsImageUrl(trimmed) -> if (trimmed !in hints.imageUrls) hints.imageUrls += trimmed
        }
    }

    // ---- Bounded HTTPS Helper ----

    private fun downloadBoundedBytes(
        url: String,
        maxBytes: Long,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        isCancelled: () -> Boolean
    ): ByteArray? = downloadBoundedBytesWithReason(
        url = url,
        maxBytes = maxBytes,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        isCancelled = isCancelled
    ).first

    private fun downloadBoundedBytesWithReason(
        url: String,
        maxBytes: Long,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        isCancelled: () -> Boolean
    ): Pair<ByteArray?, String> {
        if (isCancelled()) return null to "cancelled"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as? HttpURLConnection) ?: return null to "badConn"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
            val code = conn.responseCode
            if (code !in 200..299) return null to "http$code"
            val contentLen = conn.contentLengthLong
            if (contentLen > maxBytes) return null to "tooBig"
            val out = ByteArrayOutputStream(contentLen.takeIf { it in 1024..maxBytes }?.toInt() ?: 65536)
            conn.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    if (isCancelled()) return null to "cancelled"
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) return null to "tooBig"
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray() to ""
        } catch (t: Throwable) {
            null to t.javaClass.simpleName.ifBlank { "ioErr" }
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
