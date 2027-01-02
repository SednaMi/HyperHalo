package com.hyperhalo.xposed

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaPlayer
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.SparseArray
import android.view.Surface
import android.view.SurfaceHolder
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
import java.io.RandomAccessFile
import java.lang.ref.Reference
import java.lang.ref.SoftReference
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Extracts gallery-playable Live Photos (Motion Photo JPEG+MP4, `MVIMG_*.jpg`) from:
 * - Xiaohongshu (`com.xingin.xhs`): RedPlayerCore/RedPlayerView/RedVideoView hooks +
 *   `files/rescache/live_photo_netcache/preload` + `-map` completeness check + JSON stream URLs.
 * - CoolApk (`com.coolapk.market`): lazy unpacked ClassLoader hooks (`VideoUrlCacheHelper`,
 *   `VideoUrlResolver`, `LivePhotoPlaybackSession`, Media3), local `video_url_db` lookup,
 *   Jetpack Compose `PhotoPreviewActivity` ViewModel/session scan, Media3 `.v3.exo` assembly,
 *   and `image_cache` cover lookup.
 * - WeChat (`com.tencent.mm`): `TPPlayer` / `FlexibleLivePhotoView` hooks + direct `<path>_lp`
 *   / `.jpg_lp` sibling discovery (Chat & Moments) + `WxImageView`/`MultiTouchImageView` covers.
 * - Douyin / Douyin Lite (`com.ss.android.ugc.aweme*`): `TTVideoEngine` + `VideoInfo` / `VideoModel`
 *   hooks indexing playable H.264/HEVC URLs by video ID, strict rejection of unplayable proprietary
 *   codecs (`bvc2`/`vvc1`/`rvc1`), pre-allocated zero-tail trimming, and non-black cover resolution.
 */
object LivePhotoExtractor {

    data class LivePhotoResult(
        val jpegMotionPhotoBytes: ByteArray,
        val source: String
    )

    internal enum class CodecHint {
        PLAYABLE_H264,
        PLAYABLE_HEVC,
        UNKNOWN,
        UNPLAYABLE
    }

    internal data class XhsCacheMapInfo(
        val totalFileSize: Long,
        val cacheFileSize: Long
    ) {
        val isComplete: Boolean
            get() = totalFileSize <= 0L || cacheFileSize >= totalFileSize
    }

    internal data class DouyinMdlConfInfo(
        val totalSize: Long,
        val cachedBytes: Long
    ) {
        val isComplete: Boolean
            get() = totalSize > 0L && cachedBytes >= totalSize
    }

    private data class RecordedVideoSource(
        val pathOrUrl: String,
        val cacheKey: String = "",
        val videoId: String = "",
        val codecHint: CodecHint = CodecHint.UNKNOWN,
        val timestampMs: Long
    )

    private data class CandidateUrl(
        val url: String,
        val codecHint: CodecHint = CodecHint.UNKNOWN,
        val priority: Int = 0
    )

    private const val TAG = "HyperHalo.LivePhoto"
    private const val PKG_COOLAPK = "com.coolapk.market"
    private const val PKG_XIAOHONGSHU = "com.xingin.xhs"
    private const val PKG_DOUYIN = "com.ss.android.ugc.aweme"
    private const val PKG_DOUYIN_LITE = "com.ss.android.ugc.aweme.lite"
    private const val PKG_WECHAT = "com.tencent.mm"

    private val SUPPORTED_PACKAGES = setOf(
        PKG_COOLAPK,
        PKG_XIAOHONGSHU,
        PKG_DOUYIN,
        PKG_DOUYIN_LITE,
        PKG_WECHAT
    )

    private const val MAX_RECENT_SOURCES = 28
    private const val RECORD_TTL_MS = 60_000L
    private const val MATCH_TTL_MS = 45_000L
    private const val CACHE_RECENT_WINDOW_MS = 120_000L
    private const val EXO_RECENT_WINDOW_MS = 30_000L
    private const val MIN_MP4_BYTES = 24L * 1024L
    private const val MAX_MP4_BYTES = 22L * 1024L * 1024L
    private const val MAX_DOWNLOAD_BYTES = 20L * 1024L * 1024L
    private const val DL_CACHE_MAX_ENTRIES = 6
    private const val DL_CACHE_MAX_TOTAL_BYTES = 6 * 1024 * 1024
    private const val XHS_PREFETCH_MAX_BYTES = (2.5 * 1024 * 1024).toLong()
    private const val DOUYIN_SAFE_FALLBACK_TTL_MS = 3_000L
    private const val MIN_DURATION_MS = 300L
    private const val MAX_DURATION_MS = 12_000L
    private const val MAX_EXACT_BOUND_DURATION_MS = 15_000L
    private const val MAX_REL_ASPECT_DIFF = 0.40
    private const val MAX_PLAYABLE_VIDEO_SIDE = 4096
    private const val MAX_PLAYABLE_FPS = 125
    private const val SCAN_VISITED_LIMIT = 160
    private const val SNAPSHOT_MAX_SIDE = 1440
    private const val MIN_COVER_JPEG_BYTES = 2048
    private const val UNIFORM_CHECK_MAX_JPEG_BYTES = 24 * 1024
    private const val UNIFORM_CHANNEL_TOLERANCE = 12
    private const val UNIFORM_ALPHA_TRANSPARENT_MAX = 16
    private const val UNIFORM_SAMPLE_GRID = 12
    private const val MAX_DOUYIN_VID_MAP = 160
    private const val MAX_DOUYIN_COVER_MAP = 256
    private const val MAX_DOUYIN_SEEN_MODELS = 512
    private const val MAX_COOLAPK_URL_MAP = 48
    private const val COOLAPK_DB_CACHE_TTL_MS = 5_000L
    private const val XHS_RECENT_FALLBACK_TTL_MS = 8_000L
    private const val WECHAT_RECENT_FALLBACK_TTL_MS = 10_000L
    private const val RESULT_CACHE_TTL_MS = 10_000L

    private val URL_EXTRACT_REGEX = Regex("""https?://[^\s"'<>\\)\]]{10,1500}""")
    private val DOUYIN_VID_REGEX = Regex("""(?<![0-9a-z])(v[0-9a-z]{20,40})(?![0-9a-z])""", RegexOption.IGNORE_CASE)
    private val COOLAPK_LIVEPIC_STATIC_REGEX = Regex(
        """https?://[^\s"'<>\\]+livepic[^\s"'<>\\]*@\d+x\d+\.(?:jpg|jpeg|png|webp)(?:\.[a-z]+)?(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val COOLAPK_LIVEPIC_DIM_REGEX = Regex("""@(\d{2,5})x(\d{2,5})\.""")
    private val COOLAPK_THUMB_SUFFIX_REGEX = Regex("""\.(?:s|m|xs|t|n)\.(?:jpg|jpeg|png|webp)$|\.thumbnail$""", RegexOption.IGNORE_CASE)
    private val EXO_CHUNK_NAME_REGEX = Regex("""^(\d+)\.(\d+)\.(\d+)\.v3\.exo$""")
    private val XHS_HEX_STREAM_ID_REGEX = Regex("""(?<![0-9a-fA-F])([0-9a-fA-F]{24,36})(?:_(\d+))?(?![0-9a-fA-F])""")
    private val DOUYIN_IMAGE_HOST_REGEX = Regex("""(?:douyinpic\.com|byteimg\.com|p\d+-sign\.|tplv-)""", RegexOption.IGNORE_CASE)
    private val DOUYIN_TOS_STEM_REGEX = Regex("""(tos-[a-z0-9-]+/[A-Za-z0-9_-]{8,})""", RegexOption.IGNORE_CASE)
    private val XHS_COVER_ID_SKIP_SEGMENTS = setOf(
        "spectrum", "notes_pre_post", "format", "image", "default", "thumbnail", "origin", "preview"
    )
    private val WECHAT_REF_CHAR = '\u2316' // ⌖

    private val frameworkHooksInstalled = AtomicBoolean(false)
    private val hookLock = Any()
    private val hookedClassLoaders = ConcurrentHashMap<ClassLoader, Boolean>()
    private val hookedClasses = Collections.newSetFromMap(IdentityHashMap<Class<*>, Boolean>())
    private val liveViewClassCache = ConcurrentHashMap<Class<*>, Boolean>()

    @Volatile
    private var xposedRef: XposedInterface? = null

    @Volatile
    private var appContextRef: Context? = null

    private val recentSourcesLock = Any()
    private val recentVideoSources = ArrayDeque<RecordedVideoSource>(MAX_RECENT_SOURCES + 4)

    private data class DouyinBoundLiveVideo(
        val vids: Set<String>,
        val playableUrls: List<Pair<String, CodecHint>>,
        val isComment: Boolean,
        val timestampMs: Long
    )

    internal data class RecordedDouyinPlayer(
        val engineRef: WeakReference<Any>?,
        val vids: Set<String>,
        val playableUrls: List<Pair<String, CodecHint>>,
        val timestampMs: Long
    )

    private val douyinVidMapLock = Any()
    private val douyinPlayableUrlsByVid = LinkedHashMap<String, LinkedHashSet<String>>(MAX_DOUYIN_VID_MAP + 2, 0.75f, true)
    private val douyinVidLastUpdateMs = LinkedHashMap<String, Long>(MAX_DOUYIN_VID_MAP + 2, 0.75f, true)
    private val douyinCoverTokenMap = LinkedHashMap<String, DouyinBoundLiveVideo>(MAX_DOUYIN_COVER_MAP + 2, 0.75f, true)
    // Bounded LRU bitmask per model identity: bit 1 = urlList processed, bit 2 = bitRate processed.
    private val seenDouyinModelState = LinkedHashMap<Int, Int>(MAX_DOUYIN_SEEN_MODELS + 2, 0.75f, true)
    @Volatile
    private var lastDouyinVidMapUpdateMs = 0L
    private val lastDouyinSkipLogMs = AtomicLong(0L)

    // Per-instance Douyin TTVideoEngine <-> Surface / SurfaceTexture / SurfaceHolder bindings
    private val douyinSurfaceLock = Any()
    private val douyinSurfaceMap: MutableMap<Any, RecordedDouyinPlayer> = WeakHashMap()
    private val douyinEngineStateMap: MutableMap<Any, RecordedDouyinPlayer> = WeakHashMap()
    private val douyinEngineActiveSurfaces: MutableMap<Any, MutableList<WeakReference<Any>>> = WeakHashMap()
    private val surfaceToTextureMap: MutableMap<Any, WeakReference<Any>> = WeakHashMap()

    // Per-instance XHS player binding (RedPlayerCore / RedPlayerView / RedVideoView / RedVideoData -> ordered URLs)
    private val xhsPlayerUrlsLock = Any()
    private val xhsPlayerUrls: MutableMap<Any, List<String>> = WeakHashMap()

    // Bounded O(1) XHS cover token -> live-photo URLs cache (avoids repeated 544-object reflection walks)
    private data class XhsCoverTokenCacheEntry(val urls: Set<String>, val savedAtMs: Long)
    private val xhsCoverTokenCacheLock = Any()
    private val xhsCoverTokenCache = LinkedHashMap<String, XhsCoverTokenCacheEntry>(130, 0.75f, true)

    // Per-instance WeChat player / FlexibleLivePhotoView source binding
    private val wechatBoundSourcesLock = Any()
    private val wechatBoundSourcesByObj: MutableMap<Any, MutableSet<String>> = WeakHashMap()
    @Volatile private var wechatTpHooked = false
    @Volatile private var wechatFlexibleHooked = false

    // Short-TTL snapshot cache for video cache directories (prevents FUSE re-walking 4,096 files per tap)
    private data class CachedVideoSnapshot(val key: String, val savedAtMs: Long, val files: List<File>)
    private val videoSnapshotCacheLock = Any()
    private var videoSnapshotCache: CachedVideoSnapshot? = null

    private val coolapkMapLock = Any()
    private val coolapkStaticToDynamic = LinkedHashMap<String, String>(MAX_COOLAPK_URL_MAP + 2, 0.75f, true)

    private data class CoolapkDbEntry(
        val staticUrl: String,
        val dynamicUrl: String,
        val expirationTimestamp: Long
    )
    private val coolapkDbCacheLock = Any()
    private var coolapkDbCacheTimeMs = 0L
    private var coolapkDbEntries: List<CoolapkDbEntry> = emptyList()

    private val downloadCacheLock = Any()
    private val downloadedVideoCache = AnimatedMediaExtractor.ByteBoundedLruCache<String>(
        maxEntries = DL_CACHE_MAX_ENTRIES,
        maxTotalBytes = DL_CACHE_MAX_TOTAL_BYTES
    )
    internal data class CachedMp4Meta(
        val fourcc: String,
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val rotation: Int
    )
    private val validatedDownloadMeta = LinkedHashMap<String, CachedMp4Meta>(32, 0.75f, true)
    private val inFlightDownloads = ConcurrentHashMap<String, CompletableFuture<Pair<ByteArray?, String>>>()
    private val dlExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "hh-lp-dl").apply { isDaemon = true }
    }
    // Single-threaded debounced latest-only XHS prefetch worker (zero temp files, zero IPC, <= 2.5 MB).
    private val pendingXhsPrefetchUrl = AtomicReference<String?>(null)
    private val xhsPrefetchRunning = AtomicBoolean(false)
    private val xhsPrefetchSkipLock = Any()
    private val xhsPrefetchSkipKeys = LinkedHashMap<String, Boolean>(16, 0.75f, true)
    private val xhsPrefetchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hh-xhs-prefetch").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 2
        }
    }
    // Lightweight bounded background executor for offloading UI-thread Douyin hook metadata parsing.
    private val metaHookExecutor = ThreadPoolExecutor(
        0,
        1,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(32),
        { r ->
            Thread(r, "hh-lp-meta").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    private val recentResultLock = Any()
    private data class CachedLivePhotoResult(
        val pkg: String,
        val sourceKey: String,
        val timestampMs: Long,
        val result: LivePhotoResult
    )
    private var lastLivePhotoResultRef: SoftReference<CachedLivePhotoResult>? = null

    fun isSupportedPackage(pkgName: String): Boolean = pkgName in SUPPORTED_PACKAGES

    fun initAppContext(context: Context?) {
        val appCtx = context?.applicationContext ?: context ?: return
        if (appContextRef == null) {
            appContextRef = appCtx
        }
    }

    fun isLikelyLivePhotoView(view: View, pkgName: String = ""): Boolean {
        if (view is TextureView || view is SurfaceView) return true
        val cls = view.javaClass
        val cached = liveViewClassCache[cls]
        if (cached != null) {
            if (!cached) return false
            if (pkgName == PKG_COOLAPK && (cls.name.contains("ComposeView"))) {
                val actName = unwrapActivity(view.context)?.javaClass?.name.orEmpty()
                return actName.contains("PhotoPreview", ignoreCase = true) ||
                    actName.contains("ImagePreview", ignoreCase = true) ||
                    actName.contains("PhotoView", ignoreCase = true) ||
                    actName.contains("LivePhoto", ignoreCase = true)
            }
            return true
        }
        val clsName = cls.name
        val matched = when {
            isPlayerLikeClassName(clsName) -> true
            pkgName == PKG_WECHAT && (
                clsName.contains("WxImageView") ||
                    clsName.contains("SubsamplingScaleImageView") ||
                    clsName.contains("MultiTouchImageView") ||
                    clsName.contains("MMLivePhoto") ||
                    clsName.contains("FlexibleLivePhoto")
                ) -> true
            pkgName == PKG_COOLAPK && (
                clsName.contains("AndroidComposeView") || clsName.contains("ComposeView")
                ) -> true
            else -> false
        }
        if (liveViewClassCache.size < 512) {
            liveViewClassCache[cls] = matched
        }
        if (!matched) return false
        if (pkgName == PKG_COOLAPK && clsName.contains("ComposeView")) {
            val actName = unwrapActivity(view.context)?.javaClass?.name.orEmpty()
            return actName.contains("PhotoPreview", ignoreCase = true) ||
                actName.contains("ImagePreview", ignoreCase = true) ||
                actName.contains("PhotoView", ignoreCase = true) ||
                actName.contains("LivePhoto", ignoreCase = true)
        }
        return true
    }

    fun installRuntimeHooks(xposed: XposedInterface, pkgName: String, classLoader: ClassLoader?) {
        if (pkgName !in SUPPORTED_PACKAGES) return
        xposedRef = xposed
        var frameworkCount = 0
        if (frameworkHooksInstalled.compareAndSet(false, true)) {
            frameworkCount = installFrameworkPlayerHooks(xposed)
        }
        val appCount = if (classLoader != null) {
            installClassLoaderHooksInternal(xposed, pkgName, classLoader)
        } else {
            0
        }
        XposedReflect.logInfo(xposed, TAG, "live photo hooks in $pkgName (hooked=${frameworkCount + appCount})")
    }

    /**
     * Installs app-specific hooks lazily into dynamically loaded / unpacked ClassLoaders
     * (crucial for packed APKs such as CoolApk and dynamic loaders such as WeChat).
     */
    fun ensureRuntimeHooks(xposed: XposedInterface?, pkgName: String, classLoader: ClassLoader?) {
        val xp = xposed ?: xposedRef ?: return
        if (pkgName !in SUPPORTED_PACKAGES || classLoader == null) return
        val added = installClassLoaderHooksInternal(xp, pkgName, classLoader)
        if (added > 0) {
            XposedReflect.logInfo(
                xp,
                TAG,
                "lazy live photo hooks in $pkgName (added=$added, loader=${classLoader.javaClass.simpleName})"
            )
        }
    }

    private fun shouldHookClassOnce(cls: Class<*>): Boolean = synchronized(hookLock) {
        hookedClasses.add(cls)
    }

    private fun installFrameworkPlayerHooks(xposed: XposedInterface): Int {
        var count = 0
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
        runCatching {
            val m = MediaPlayer::class.java.getDeclaredMethod(
                "setDataSource",
                Context::class.java,
                Uri::class.java,
                Map::class.java
            )
            xposed.hook(m).intercept { chain ->
                runCatching { recordVideoSource((chain.getArg(1) as? Uri)?.toString()) }
                chain.proceed()
            }
            count++
        }
        runCatching {
            val m = MediaExtractor::class.java.getDeclaredMethod("setDataSource", String::class.java)
            xposed.hook(m).intercept { chain ->
                runCatching { recordVideoSource(chain.getArg(0) as? String) }
                chain.proceed()
            }
            count++
        }
        runCatching {
            val m = MediaExtractor::class.java.getDeclaredMethod("setDataSource", String::class.java, Map::class.java)
            xposed.hook(m).intercept { chain ->
                runCatching { recordVideoSource(chain.getArg(0) as? String) }
                chain.proceed()
            }
            count++
        }
        runCatching {
            val m = MediaExtractor::class.java.getDeclaredMethod(
                "setDataSource",
                Context::class.java,
                Uri::class.java,
                Map::class.java
            )
            xposed.hook(m).intercept { chain ->
                runCatching { recordVideoSource((chain.getArg(1) as? Uri)?.toString()) }
                chain.proceed()
            }
            count++
        }
        return count
    }

    private fun installClassLoaderHooksInternal(
        xposed: XposedInterface,
        pkgName: String,
        classLoader: ClassLoader
    ): Int {
        // Lock-free fast path for repeated Activity.onResume checks once app hooks succeeded
        if (hookedClassLoaders.containsKey(classLoader)) return 0

        var count = 0

        // Media3 / ExoPlayer hooks (CoolApk & others)
        count += installMedia3Hooks(xposed, classLoader)

        val appCount = when (pkgName) {
            PKG_COOLAPK -> installCoolApkHooks(xposed, classLoader)
            PKG_XIAOHONGSHU -> installXiaohongshuHooks(xposed, classLoader)
            PKG_WECHAT -> installWeChatHooks(xposed, classLoader)
            PKG_DOUYIN, PKG_DOUYIN_LITE -> installDouyinHooks(xposed, classLoader)
            else -> 0
        }
        count += appCount

        // Only lock out future lazy retries once app-specific hooks actually resolved & installed,
        // so packed APKs (CoolApk) and dynamic Tinker loaders (WeChat) retry cleanly in Activity.onResume.
        val shouldLockLoader = when (pkgName) {
            PKG_WECHAT -> wechatTpHooked && wechatFlexibleHooked
            else -> appCount > 0
        }
        if (shouldLockLoader) {
            hookedClassLoaders[classLoader] = java.lang.Boolean.TRUE
        }

        // Generic Ijk / TXVod fallback
        val altPlayerClasses = listOf(
            "tv.danmaku.ijk.media.player.IjkMediaPlayer",
            "com.tencent.rtmp.TXVodPlayer"
        )
        for (clsName in altPlayerClasses) {
            val cls = runCatching { XposedReflect.findClass(clsName, classLoader) }.getOrNull() ?: continue
            if (!shouldHookClassOnce(cls)) continue
            for (method in cls.declaredMethods) {
                if (method.name != "setDataSource" && method.name != "startVodPlay") continue
                val pt = method.parameterTypes
                if (pt.isNotEmpty() && pt[0] == String::class.java) {
                    runCatching {
                        xposed.hook(method).intercept { chain ->
                            runCatching { recordVideoSource(chain.getArg(0) as? String) }
                            chain.proceed()
                        }
                        count++
                    }
                } else if (pt.size >= 2 && pt[0] == Context::class.java && pt[1] == Uri::class.java) {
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

        return count
    }

    private fun installMedia3Hooks(xposed: XposedInterface, classLoader: ClassLoader): Int {
        var count = 0
        val mediaItemClasses = listOf(
            "androidx.media3.common.MediaItem",
            "com.google.android.exoplayer2.MediaItem"
        )
        for (clsName in mediaItemClasses) {
            val cls = runCatching { XposedReflect.findClass(clsName, classLoader) }.getOrNull() ?: continue
            if (!shouldHookClassOnce(cls)) continue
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

        val mediaItemBuilderClasses = listOf(
            "androidx.media3.common.MediaItem\$Builder",
            "com.google.android.exoplayer2.MediaItem\$Builder"
        )
        for (clsName in mediaItemBuilderClasses) {
            val cls = runCatching { XposedReflect.findClass(clsName, classLoader) }.getOrNull() ?: continue
            if (!shouldHookClassOnce(cls)) continue
            for (method in cls.declaredMethods) {
                if (method.name != "setUri") continue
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
            if (!shouldHookClassOnce(cls)) continue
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

        val cacheDataSourceClasses = listOf(
            "androidx.media3.datasource.cache.CacheDataSource",
            "com.google.android.exoplayer2.upstream.cache.CacheDataSource"
        )
        for (clsName in cacheDataSourceClasses) {
            val cls = runCatching { XposedReflect.findClass(clsName, classLoader) }.getOrNull() ?: continue
            if (!shouldHookClassOnce(cls)) continue
            for (method in cls.declaredMethods) {
                if (method.name != "open" || method.parameterTypes.size != 1) continue
                runCatching {
                    xposed.hook(method).intercept { chain ->
                        runCatching {
                            val spec = chain.getArg(0)
                            if (spec != null) {
                                val uri = XposedReflect.getObjectFieldOrNull(spec, "uri")
                                val key = XposedReflect.getObjectFieldOrNull(spec, "key") as? String
                                recordVideoSource(uri?.toString(), cacheKey = key.orEmpty())
                            }
                        }
                        chain.proceed()
                    }
                    count++
                }
            }
        }
        return count
    }

    private fun installCoolApkHooks(xposed: XposedInterface, classLoader: ClassLoader): Int {
        var count = 0

        // Hook VideoUrlCacheHelper (staticUrl -> dynamicUrl caching)
        runCatching {
            val cls = XposedReflect.findClass("com.coolapk.market.media3.VideoUrlCacheHelper", classLoader)
            if (shouldHookClassOnce(cls)) {
                for (method in cls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    val pt = method.parameterTypes
                    val stringArgCount = pt.count { it == String::class.java }
                    if (stringArgCount >= 2 || method.name.contains("save", ignoreCase = true)) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching { recordCoolapkStringsFromArgs(chain.args) }
                                chain.proceed()
                            }
                            count++
                        }
                    }
                }
            }
        }

        // Hook VideoUrlResolver (network resolution of livepic staticUrl -> signed mp4 dynamicUrl)
        runCatching {
            val cls = XposedReflect.findClass("com.coolapk.market.media3.VideoUrlResolver", classLoader)
            if (shouldHookClassOnce(cls)) {
                for (method in cls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    if (method.parameterTypes.any { it == String::class.java }) {
                        runCatching {
                        xposed.hook(method).intercept { chain ->
                            val res = chain.proceed()
                            runCatching {
                                val combined = ArrayList<Any?>(chain.args.size + 1)
                                combined.addAll(chain.args)
                                if (res is String) combined.add(res)
                                recordCoolapkStringsFromArgs(combined)
                            }
                            res
                        }
                            count++
                        }
                    }
                }
            }
        }

        // Hook LivePhotoPlaybackSession constructors (Compose full-screen live photo preview)
        runCatching {
            val cls = XposedReflect.findClass(
                "com.coolapk.market.view.photo.preview.LivePhotoPlaybackSession",
                classLoader
            )
            if (shouldHookClassOnce(cls)) {
                for (ctor in cls.declaredConstructors) {
                    if (ctor.isSynthetic) continue
                    runCatching {
                        xposed.hook(ctor).intercept { chain ->
                            val res = chain.proceed()
                            runCatching {
                                recordCoolapkStringsFromArgs(chain.args)
                                chain.thisObject?.let { recordStringsFromShallowObject(it, isCoolapk = true) }
                            }
                            res
                        }
                        count++
                    }
                }
            }
        }

        return count
    }

    private fun installXiaohongshuHooks(xposed: XposedInterface, classLoader: ClassLoader): Int {
        var count = 0

        // Real XHS player engine: com.xingin.redplayercore.RedPlayerCore
        runCatching {
            val cls = XposedReflect.findClass("com.xingin.redplayercore.RedPlayerCore", classLoader)
            if (shouldHookClassOnce(cls)) {
                for (method in cls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    val name = method.name
                    val pt = method.parameterTypes
                    when {
                        name == "setDataSource" && pt.isNotEmpty() && pt[0] == String::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching {
                                        recordVideoSourceOrJson(chain.getArg(0) as? String, xhsOwner = chain.thisObject)
                                    }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name == "setDataSource" && pt.size >= 2 && pt[0] == Context::class.java && pt[1] == Uri::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching {
                                        val u = (chain.getArg(1) as? Uri)?.toString()
                                        recordVideoSource(u)
                                        if (!u.isNullOrBlank()) {
                                            recordXhsPlayerUrls(chain.thisObject, listOf(u))
                                            enqueueXhsPrefetchIfEligible(u)
                                        }
                                    }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name == "setDataSourceJson" && pt.size >= 2 && pt[1] == String::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching {
                                        recordVideoSourceOrJson(chain.getArg(1) as? String, xhsOwner = chain.thisObject)
                                    }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name == "_setDataSource" && pt.isNotEmpty() && pt[0] == String::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching {
                                        recordVideoSourceOrJson(chain.getArg(0) as? String, xhsOwner = chain.thisObject)
                                    }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                    }
                }
            }
        }

        // RedPlayerView.setRedPlayerDataSource(...)
        runCatching {
            val cls = XposedReflect.findClass("com.xingin.redplayer.ui.RedPlayerView", classLoader)
            if (shouldHookClassOnce(cls)) {
                for (method in cls.declaredMethods) {
                    if (method.name != "setRedPlayerDataSource" || method.parameterTypes.size != 1) continue
                    runCatching {
                        xposed.hook(method).intercept { chain ->
                            runCatching {
                                val arg0 = chain.getArg(0)
                                if (arg0 == null) {
                                    recordXhsPlayerUrls(chain.thisObject, emptyList(), clearIfEmpty = true)
                                } else {
                                    val urls = recordStringsFromShallowObject(arg0, isCoolapk = false)
                                    recordXhsPlayerUrls(chain.thisObject, urls, clearIfEmpty = false)
                                    recordXhsPlayerUrls(arg0, urls, clearIfEmpty = false)
                                }
                            }
                            chain.proceed()
                        }
                        count++
                    }
                }
            }
        }

        // RedVideoView.b(RedVideoData) or any method taking RedVideoData
        runCatching {
            val cls = XposedReflect.findClass("com.xingin.redplayer.manager.RedVideoView", classLoader)
            if (shouldHookClassOnce(cls)) {
                for (method in cls.declaredMethods) {
                    if (method.parameterTypes.size == 1 &&
                        method.parameterTypes[0].name == "com.xingin.redplayer.model.RedVideoData"
                    ) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching {
                                    val arg0 = chain.getArg(0)
                                    if (arg0 == null) {
                                        recordXhsPlayerUrls(chain.thisObject, emptyList(), clearIfEmpty = true)
                                    } else {
                                        val urls = recordStringsFromShallowObject(arg0, isCoolapk = false)
                                        recordXhsPlayerUrls(chain.thisObject, urls, clearIfEmpty = false)
                                        recordXhsPlayerUrls(arg0, urls, clearIfEmpty = false)
                                    }
                                }
                                chain.proceed()
                            }
                            count++
                        }
                    }
                }
            }
        }

        return count
    }

    private fun recordWeChatBoundSource(owner: Any?, raw: String?) {
        val value = raw?.trim()?.takeIf { it.length >= 6 && it.length < 2048 } ?: return
        val lower = value.lowercase(Locale.ROOT)
        if (!lower.startsWith("/") && !lower.startsWith("file://") && !lower.startsWith("http://") && !lower.startsWith("https://")) {
            return
        }
        recordVideoSource(value)
        if (owner == null) return
        synchronized(wechatBoundSourcesLock) {
            val set = wechatBoundSourcesByObj.getOrPut(owner) { LinkedHashSet(4) }
            if (set.size < 8) set += value
        }
    }

    private fun lookupWeChatBoundSources(owner: Any?): Set<String> {
        if (owner == null) return emptySet()
        return synchronized(wechatBoundSourcesLock) {
            wechatBoundSourcesByObj[owner]?.toSet().orEmpty()
        }
    }

    private fun installWeChatHooks(xposed: XposedInterface, classLoader: ClassLoader): Int {
        var count = 0

        // WeChat Tencent ThumbPlayer (TP1 / TP2 / MMTPPlayer) used for Chat & Moments Live Photo playback
        val tpClasses = listOf(
            "com.tencent.thumbplayer.tplayer.TPPlayer",
            "com.tencent.thumbplayer.tpplayer.TPPlayer",
            "com.tencent.mm.plugin.thumbplayer.player.MMTPPlayer"
        )
        for (tpClsName in tpClasses) {
            runCatching {
                val cls = XposedReflect.findClass(tpClsName, classLoader)
                if (shouldHookClassOnce(cls)) {
                    for (method in cls.declaredMethods) {
                        if (method.name != "setDataSource" || method.isSynthetic || Modifier.isAbstract(method.modifiers)) {
                            continue
                        }
                        val pt = method.parameterTypes
                        if (pt.isNotEmpty() && pt[0] == String::class.java) {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching { recordWeChatBoundSource(chain.thisObject, chain.getArg(0) as? String) }
                                    chain.proceed()
                                }
                                count++
                                wechatTpHooked = true
                            }
                        } else if (pt.size == 1 && pt[0].name.contains("ITPMediaAsset")) {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching {
                                        val asset = chain.getArg(0)
                                        if (asset != null) {
                                            val url = XposedReflect.callMethodOrNull(asset, "getUrl") as? String
                                            if (!url.isNullOrBlank()) {
                                                recordWeChatBoundSource(chain.thisObject, url)
                                            } else {
                                                recordStringsFromShallowObject(asset, isCoolapk = false)
                                            }
                                        }
                                    }
                                    chain.proceed()
                                }
                                count++
                                wechatTpHooked = true
                            }
                        }
                    }
                }
            }
        }

        // WeChat VideoPlayerTextureView.setVideoPath(String)
        runCatching {
            val cls = XposedReflect.findClass("com.tencent.mm.pluginsdk.ui.tools.VideoPlayerTextureView", classLoader)
            if (shouldHookClassOnce(cls)) {
                for (method in cls.declaredMethods) {
                    if (method.name == "setVideoPath" && method.parameterTypes.size == 1 &&
                        method.parameterTypes[0] == String::class.java &&
                        !method.isSynthetic && !Modifier.isAbstract(method.modifiers)
                    ) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching { recordWeChatBoundSource(chain.thisObject, chain.getArg(0) as? String) }
                                chain.proceed()
                            }
                            count++
                            wechatTpHooked = true
                        }
                    }
                }
            }
        }

        // WeChat Moments FlexibleLivePhotoView (bind source path/URL directly to view instance)
        runCatching {
            val cls = XposedReflect.findClass(
                "com.tencent.mm.plugin.sns.ui.improve.view.flexible.FlexibleLivePhotoView",
                classLoader
            )
            if (shouldHookClassOnce(cls)) {
                for (method in cls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    val pt = method.parameterTypes
                    if (pt.isNotEmpty() && pt[0] == String::class.java) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching {
                                    val s = chain.getArg(0) as? String
                                    if (!s.isNullOrBlank() && (s.startsWith("/") || s.startsWith("http"))) {
                                        recordWeChatBoundSource(chain.thisObject, s)
                                    }
                                }
                                chain.proceed()
                            }
                            count++
                            wechatFlexibleHooked = true
                        }
                    }
                }
            }
        }

        return count
    }

    private fun installDouyinHooks(xposed: XposedInterface, classLoader: ClassLoader): Int {
        var count = 0

        // Bridge Surface(SurfaceTexture) so TTVideoEngine.setSurface(Surface) resolves back to TextureView.surfaceTexture
        runCatching {
            val surfCls = Surface::class.java
            if (shouldHookClassOnce(surfCls)) {
                val ctor = surfCls.getDeclaredConstructor(SurfaceTexture::class.java)
                xposed.hook(ctor).intercept { chain ->
                    val res = chain.proceed()
                    val self = chain.thisObject
                    val st = chain.getArg(0)
                    if (self != null && st != null) {
                        recordSurfaceToTexture(self, st)
                    }
                    res
                }
                count++
            }
        }

        // Douyin / ByteDance TTVideoEngine (all direct URL, model, strategy, and surface APIs)
        runCatching {
            val ttCls = XposedReflect.findClass("com.ss.ttvideoengine.TTVideoEngine", classLoader)
            if (shouldHookClassOnce(ttCls)) {
                for (method in ttCls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    val name = method.name
                    val pt = method.parameterTypes
                    when {
                        name == "setSurface" && pt.size == 1 && Surface::class.java.isAssignableFrom(pt[0]) -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    val engine = chain.thisObject
                                    val surface = chain.getArg(0)
                                    if (engine != null) {
                                        if (surface != null) {
                                            bindDouyinEngineSurface(engine, surface, replacePrevious = true)
                                        } else {
                                            unbindDouyinEngineSurface(engine)
                                        }
                                    }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name == "setSurfaceHolder" && pt.size == 1 && SurfaceHolder::class.java.isAssignableFrom(pt[0]) -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    val engine = chain.thisObject
                                    val holder = chain.getArg(0) as? SurfaceHolder
                                    if (engine != null) {
                                        if (holder != null) {
                                            bindDouyinEngineSurface(engine, holder, replacePrevious = true)
                                            runCatching { holder.surface }.getOrNull()?.let { surf ->
                                                bindDouyinEngineSurface(engine, surf, replacePrevious = false)
                                            }
                                        } else {
                                            unbindDouyinEngineSurface(engine)
                                        }
                                    }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name in setOf("release", "releaseAsync", "reset") && pt.isEmpty() -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    chain.thisObject?.let { releaseDouyinEngine(it) }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name in setOf("setDirectURL", "setDirectUrlUseDataLoader", "setLocalURL") -> {
                            if (pt.isNotEmpty() && pt[0] == String::class.java) {
                                runCatching {
                                    xposed.hook(method).intercept { chain ->
                                        runCatching {
                                            val engine = chain.thisObject
                                            val url = chain.getArg(0) as? String
                                            val key = if (chain.args.size >= 2) chain.getArg(1) as? String else null
                                            val vid = if (chain.args.size >= 3) chain.getArg(2) as? String else null
                                            val vids = LinkedHashSet<String>(2)
                                            val playable = ArrayList<Pair<String, CodecHint>>(2)
                                            recordDouyinDirectUrl(url, key, vid, vids, playable)
                                            if (engine != null && (vids.isNotEmpty() || playable.isNotEmpty())) {
                                                recordDouyinEngineMedia(engine, vids, playable)
                                            }
                                        }
                                        chain.proceed()
                                    }
                                    count++
                                }
                            } else if (pt.isNotEmpty() && pt[0] == Array<String>::class.java) {
                                runCatching {
                                    xposed.hook(method).intercept { chain ->
                                        runCatching {
                                            val engine = chain.thisObject
                                            val urls = chain.getArg(0) as? Array<*>
                                            val key = if (chain.args.size >= 2) chain.getArg(1) as? String else null
                                            val vid = if (chain.args.size >= 3) chain.getArg(2) as? String else null
                                            val vids = LinkedHashSet<String>(2)
                                            val playable = ArrayList<Pair<String, CodecHint>>(4)
                                            urls?.forEach { u ->
                                                if (u is String) recordDouyinDirectUrl(u, key, vid, vids, playable)
                                            }
                                            if (engine != null && (vids.isNotEmpty() || playable.isNotEmpty())) {
                                                recordDouyinEngineMedia(engine, vids, playable)
                                            }
                                        }
                                        chain.proceed()
                                    }
                                    count++
                                }
                            } else if (pt.size == 1 && pt[0].name.endsWith("DirectUrlItem")) {
                                runCatching {
                                    xposed.hook(method).intercept { chain ->
                                        runCatching {
                                            val engine = chain.thisObject
                                            chain.getArg(0)?.let { item ->
                                                val vids = LinkedHashSet<String>(2)
                                                val playable = ArrayList<Pair<String, CodecHint>>(4)
                                                extractFromDouyinDirectUrlItem(item, vids, playable)
                                                if (engine != null && (vids.isNotEmpty() || playable.isNotEmpty())) {
                                                    recordDouyinEngineMedia(engine, vids, playable)
                                                }
                                            }
                                        }
                                        chain.proceed()
                                    }
                                    count++
                                }
                            }
                        }
                        name == "setVideoModel" && pt.size == 1 -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    val engineRef = chain.thisObject?.let { WeakReference(it) }
                                    val arg = chain.getArg(0)
                                    if (arg != null) {
                                        runOffMainThread {
                                            val vids = LinkedHashSet<String>(4)
                                            val playable = ArrayList<Pair<String, CodecHint>>(6)
                                            extractUrlsFromTTVideoModel(arg, outVids = vids, outPlayable = playable)
                                            val eng = engineRef?.get()
                                            if (eng != null && (vids.isNotEmpty() || playable.isNotEmpty())) {
                                                recordDouyinEngineMedia(eng, vids, playable)
                                            }
                                        }
                                    }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name == "setStrategySource" && pt.size == 1 -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    val engineRef = chain.thisObject?.let { WeakReference(it) }
                                    val arg = chain.getArg(0)
                                    if (arg != null) {
                                        runOffMainThread {
                                            val vids = LinkedHashSet<String>(4)
                                            val playable = ArrayList<Pair<String, CodecHint>>(6)
                                            extractUrlsFromStrategySource(arg, vids, playable)
                                            val eng = engineRef?.get()
                                            if (eng != null && (vids.isNotEmpty() || playable.isNotEmpty())) {
                                                recordDouyinEngineMedia(eng, vids, playable)
                                            }
                                        }
                                    }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                    }
                }
            }
        }

        // Hook VideoInfo JSON parser (captures every H.264 / ByteVC1 stream even if ByteVC2 is played!)
        runCatching {
            val viCls = XposedReflect.findClass("com.ss.ttvideoengine.model.VideoInfo", classLoader)
            if (shouldHookClassOnce(viCls)) {
                for (method in viCls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    if (method.parameterTypes.size == 1 &&
                        method.parameterTypes[0].name == "org.json.JSONObject" &&
                        method.returnType == Void.TYPE
                    ) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                val self = chain.thisObject
                                if (self != null) {
                                    runOffMainThread { recordDouyinVideoInfoObject(self) }
                                }
                                res
                            }
                            count++
                        }
                    }
                }
            }
        }

        // Hook ONLY List setters (one-time deserialization/bind, NEVER hot getters) on VideoUrlModel / SimVideoUrlModel
        for (modelClsName in listOf(
            "com.ss.android.ugc.aweme.feed.model.VideoUrlModel",
            "com.ss.android.ugc.playerkit.simapicommon.model.SimVideoUrlModel"
        )) {
            runCatching {
                val mCls = XposedReflect.findClass(modelClsName, classLoader)
                if (shouldHookClassOnce(mCls)) {
                    for (method in mCls.declaredMethods) {
                        if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                        val pt = method.parameterTypes
                        if (pt.size == 1 && pt[0] == List::class.java) {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    val res = chain.proceed()
                                    val self = chain.thisObject
                                    if (self != null) {
                                        runOffMainThread { recordDouyinUrlModelOnce(self) }
                                    }
                                    res
                                }
                                count++
                            }
                        }
                    }
                }
            }
        }

        // Exact 1-to-1 binding for Douyin Comment Live Photos (`CommentImageStruct` -> `CommentImageLiveVideoStruct`):
        // Hook deserialization constructors & live-video setters ONLY (dispatched off UI thread) — NEVER getters!
        runCatching {
            val cisCls = XposedReflect.findClass("com.ss.android.ugc.aweme.comment.model.CommentImageStruct", classLoader)
            if (shouldHookClassOnce(cisCls)) {
                val liveVideoField = cisCls.declaredFields.firstOrNull {
                    !Modifier.isStatic(it.modifiers) &&
                        it.type.name.endsWith("CommentImageLiveVideoStruct")
                }?.apply { isAccessible = true }

                for (ctor in cisCls.declaredConstructors) {
                    if (ctor.isSynthetic) continue
                    val pt = ctor.parameterTypes
                    val hasLiveParam = pt.any { it.name.endsWith("CommentImageLiveVideoStruct") }
                    val isWireCtor = pt.size >= 4
                    val isParcelCtor = pt.size == 1 && pt[0] == android.os.Parcel::class.java
                    if (hasLiveParam || isWireCtor || isParcelCtor) {
                        runCatching {
                            xposed.hook(ctor).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                if (inst != null && liveVideoField != null) {
                                    val lv = runCatching { liveVideoField.get(inst) }.getOrNull()
                                    if (lv != null) {
                                        runOffMainThread { recordDouyinCommentImageStruct(inst, lv) }
                                    }
                                }
                                res
                            }
                            count++
                        }
                    }
                }
                for (method in cisCls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    val pt = method.parameterTypes
                    if (pt.size == 1 && pt[0].name.endsWith("CommentImageLiveVideoStruct")) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                val lv = chain.getArg(0)
                                if (inst != null && lv != null) {
                                    runOffMainThread { recordDouyinCommentImageStruct(inst, lv) }
                                }
                                res
                            }
                            count++
                        }
                    } else if (pt.isEmpty() && method.returnType.name.endsWith("CommentImageLiveVideoStruct")) {
                        // Gson-proof getter hook: O(1) mask guard skips already-recorded models cleanly
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                if (inst != null && res != null && !isDouyinModelMaskSet(inst, 3)) {
                                    runOffMainThread { recordDouyinCommentImageStruct(inst, res) }
                                }
                                res
                            }
                            count++
                        }
                    }
                }
            }
        }

        // Gson-proof batch capture for Douyin Comment.setImageList(List<CommentImageStruct>)
        runCatching {
            val cmtCls = XposedReflect.findClass("com.ss.android.ugc.aweme.comment.model.Comment", classLoader)
            if (shouldHookClassOnce(cmtCls)) {
                for (method in cmtCls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    val pt = method.parameterTypes
                    if (pt.size == 1 && pt[0] == List::class.java) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                val list = chain.getArg(0) as? List<*>
                                val first = list?.firstOrNull { it != null }
                                if (first != null && first.javaClass.name.endsWith("CommentImageStruct")) {
                                    runOffMainThread {
                                        for (item in list.take(24)) {
                                            if (item == null || isDouyinModelMaskSet(item, 3)) continue
                                            val lv = findDouyinCommentLiveVideoField(item) ?: continue
                                            recordDouyinCommentImageStruct(item, lv)
                                        }
                                    }
                                }
                                res
                            }
                            count++
                        }
                    } else if (pt.isEmpty() && method.name == "getImageList" && method.returnType == List::class.java) {
                        // Gson-proof getter hook: O(1) mask guard avoids re-scanning already recorded Comment objects
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                val list = res as? List<*>
                                if (inst != null && !list.isNullOrEmpty() && !isDouyinModelMaskSet(inst, 3)) {
                                    val first = list.firstOrNull { it != null }
                                    if (first != null && first.javaClass.name.endsWith("CommentImageStruct")) {
                                        markDouyinModelMask(inst, 3)
                                        runOffMainThread {
                                            for (item in list.take(24)) {
                                                if (item == null || isDouyinModelMaskSet(item, 3)) continue
                                                val lv = findDouyinCommentLiveVideoField(item) ?: continue
                                                recordDouyinCommentImageStruct(item, lv)
                                            }
                                        }
                                    }
                                }
                                res
                            }
                            count++
                        }
                    }
                }
            }
        }

        // Exact 1-to-1 binding for Douyin Post / Photo-Note Live Photos (`ImageUrlStruct` -> `Video`)
        runCatching {
            val iusCls = XposedReflect.findClass("com.ss.ugc.aweme.ImageUrlStruct", classLoader)
            if (shouldHookClassOnce(iusCls)) {
                for (ctor in iusCls.declaredConstructors) {
                    if (ctor.isSynthetic) continue
                    val pt = ctor.parameterTypes
                    val isWireCtor = pt.size >= 4
                    val isParcelCtor = pt.size == 1 && pt[0] == android.os.Parcel::class.java
                    if (isWireCtor || isParcelCtor) {
                        runCatching {
                            xposed.hook(ctor).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                if (inst != null) {
                                    val vidObj = XposedReflect.getObjectFieldOrNull(inst, "video")
                                    if (vidObj != null) {
                                        runOffMainThread { recordDouyinImageUrlStruct(inst, vidObj) }
                                    }
                                }
                                res
                            }
                            count++
                        }
                    }
                }
                // Wire deserialization: ImageUrlStruct.ADAPTER.decode(...)
                // (ImageUrlStruct extends com.squareup.wire.Message and has NO setVideo() setter.)
                runCatching {
                    val adapterField = iusCls.declaredFields.firstOrNull {
                        Modifier.isStatic(it.modifiers) && it.name == "ADAPTER"
                    } ?: iusCls.fields.firstOrNull {
                        Modifier.isStatic(it.modifiers) && it.name == "ADAPTER"
                    }
                    val adapter = adapterField?.apply { isAccessible = true }?.get(null)
                    if (adapter != null && shouldHookClassOnce(adapter.javaClass)) {
                        for (method in adapter.javaClass.declaredMethods) {
                            if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                            val pt = method.parameterTypes
                            if (pt.isEmpty()) continue
                            val returnsIus = iusCls.isAssignableFrom(method.returnType)
                            val isDecode = method.name == "decode"
                            if (returnsIus || isDecode) {
                                runCatching {
                                    xposed.hook(method).intercept { chain ->
                                        val res = chain.proceed()
                                        if (res != null && iusCls.isInstance(res)) {
                                            val vidObj = XposedReflect.getObjectFieldOrNull(res, "video")
                                            if (vidObj != null) {
                                                runOffMainThread { recordDouyinImageUrlStruct(res, vidObj) }
                                            }
                                        }
                                        res
                                    }
                                    count++
                                }
                            }
                        }
                    }
                }
                // Wire Builder deserialization: ImageUrlStruct$Builder.build()
                runCatching {
                    val builderCls = XposedReflect.findClass("com.ss.ugc.aweme.ImageUrlStruct\$Builder", classLoader)
                    if (shouldHookClassOnce(builderCls)) {
                        for (method in builderCls.declaredMethods) {
                            if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                            if (method.parameterTypes.isEmpty() &&
                                (method.name == "build" || iusCls.isAssignableFrom(method.returnType))
                            ) {
                                runCatching {
                                    xposed.hook(method).intercept { chain ->
                                        val res = chain.proceed()
                                        if (res != null && iusCls.isInstance(res)) {
                                            val vidObj = XposedReflect.getObjectFieldOrNull(res, "video")
                                            if (vidObj != null) {
                                                runOffMainThread { recordDouyinImageUrlStruct(res, vidObj) }
                                            }
                                        }
                                        res
                                    }
                                    count++
                                }
                            }
                        }
                    }
                }
                // Also cover setter-based deserialization and Gson-proof video getter (O(1) mask guard)
                for (method in iusCls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    val pt = method.parameterTypes
                    if (method.name == "setVideo" && pt.size == 1) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                val vidObj = chain.getArg(0)
                                if (inst != null && vidObj != null) {
                                    runOffMainThread { recordDouyinImageUrlStruct(inst, vidObj) }
                                }
                                res
                            }
                            count++
                        }
                    } else if (pt.isEmpty() && method.returnType.name == "com.ss.android.ugc.aweme.feed.model.Video") {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                if (inst != null && res != null && !isDouyinModelMaskSet(inst, 3)) {
                                    runOffMainThread { recordDouyinImageUrlStruct(inst, res) }
                                }
                                res
                            }
                            count++
                        }
                    }
                }
            }
        }

        // Gson-proof batch capture for Douyin Aweme.setImages(List<ImageUrlStruct>) / getImages()
        runCatching {
            val awemeCls = XposedReflect.findClass("com.ss.android.ugc.aweme.feed.model.Aweme", classLoader)
            if (shouldHookClassOnce(awemeCls)) {
                fun dispatchImageList(awemeObj: Any, list: List<*>) {
                    val first = list.firstOrNull { it != null } ?: return
                    if (!first.javaClass.name.endsWith("ImageUrlStruct")) return
                    if (!markDouyinModelMask(awemeObj, 1)) return
                    runOffMainThread {
                        for (item in list.take(32)) {
                            if (item == null || isDouyinModelMaskSet(item, 3)) continue
                            val vidObj = XposedReflect.getObjectFieldOrNull(item, "video") ?: continue
                            recordDouyinImageUrlStruct(item, vidObj)
                        }
                    }
                }
                for (method in awemeCls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    val pt = method.parameterTypes
                    if (method.name == "setImages" && pt.size == 1 && pt[0] == List::class.java) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                val list = chain.getArg(0) as? List<*>
                                if (inst != null && !list.isNullOrEmpty()) {
                                    dispatchImageList(inst, list)
                                }
                                res
                            }
                            count++
                        }
                    } else if (method.name == "getImages" && pt.isEmpty() && method.returnType == List::class.java) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                val list = res as? List<*>
                                if (inst != null && !list.isNullOrEmpty() && !isDouyinModelMaskSet(inst, 1)) {
                                    dispatchImageList(inst, list)
                                }
                                res
                            }
                            count++
                        }
                    }
                }
            }
        }

        return count
    }

    private fun runOffMainThread(block: () -> Unit) {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() === mainLooper) {
            runCatching {
                metaHookExecutor.execute { runCatching(block) }
            }
        } else {
            runCatching(block)
        }
    }

    internal fun findDouyinCommentLiveVideoField(commentImgStruct: Any): Any? {
        var cur: Class<*>? = commentImgStruct.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 3) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val tName = field.type.name
                if (tName.endsWith("CommentImageLiveVideoStruct") ||
                    tName.endsWith("CommentVideoStruct") ||
                    tName.endsWith("LivePhotoStruct") ||
                    tName.endsWith(".feed.model.Video")
                ) {
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(commentImgStruct)
                    }.getOrNull()
                    if (v != null) return v
                }
            }
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val v = runCatching {
                    field.isAccessible = true
                    field.get(commentImgStruct)
                }.getOrNull() ?: continue
                val cn = v.javaClass.name
                if (cn.endsWith("CommentImageLiveVideoStruct") ||
                    cn.endsWith("CommentVideoStruct") ||
                    cn.endsWith("LivePhotoStruct") ||
                    cn.endsWith(".feed.model.Video")
                ) {
                    return v
                }
            }
            cur = cur.superclass
            steps++
        }
        for (fallbackName in listOf("liveVideo", "livePhoto", "video")) {
            XposedReflect.getObjectFieldOrNull(commentImgStruct, fallbackName)?.let { return it }
        }
        XposedReflect.getObjectFieldOrNull(commentImgStruct, "g")?.let { v ->
            val cn = v.javaClass.name
            if (cn.contains("Live", ignoreCase = true) ||
                cn.contains("Video", ignoreCase = true) ||
                cn.endsWith("UrlModel")
            ) {
                return v
            }
        }
        return null
    }

    internal fun collectDouyinCommentImageCoverTokens(commentImgStruct: Any): Set<String> {
        val coverTokens = LinkedHashSet<String>(8)
        var cur: Class<*>? = commentImgStruct.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 3) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                if (field.type.name.endsWith("CommentImageLiveVideoStruct")) continue
                val v = runCatching {
                    field.isAccessible = true
                    field.get(commentImgStruct)
                }.getOrNull() ?: continue
                when (v) {
                    is String -> coverTokens.addAll(extractDouyinCoverTokens(v))
                    is Collection<*> -> {
                        for (item in v.take(12)) {
                            if (item is String) coverTokens.addAll(extractDouyinCoverTokens(item))
                        }
                    }
                    else -> {
                        if (!v.javaClass.name.endsWith("CommentImageLiveVideoStruct")) {
                            collectDouyinCoverTokensFromUrlModel(v, coverTokens)
                        }
                    }
                }
            }
            cur = cur.superclass
            steps++
        }
        return coverTokens
    }

    private fun recordDouyinCommentImageStruct(commentImgStruct: Any, liveVideoStruct: Any) {
        val vids = LinkedHashSet<String>(4)
        val playable = ArrayList<Pair<String, CodecHint>>(6)
        extractFromDouyinCommentLiveVideoStruct(liveVideoStruct, vids, playable)
        if (vids.isEmpty() && playable.isEmpty()) return

        val coverTokens = collectDouyinCommentImageCoverTokens(commentImgStruct)
        val mask = if (coverTokens.isNotEmpty()) 3 else 1
        if (!markDouyinModelMask(commentImgStruct, mask)) return
        bindDouyinCoverAndVids(coverTokens, vids, playable, isComment = true)
    }

    internal fun extractDouyinImageUrlStructCoverTokens(imgStruct: Any): Set<String> {
        val coverTokens = LinkedHashSet<String>(8)
        (XposedReflect.getObjectFieldOrNull(imgStruct, "uri") as? String)
            ?.let { coverTokens.addAll(extractDouyinCoverTokens(it)) }
        for (listField in listOf(
            "urlList",
            "downloadUrlList",
            "watermarkFreeDownloadUrlList",
            "compressedUrlList"
        )) {
            val list = XposedReflect.getObjectFieldOrNull(imgStruct, listField) as? Collection<*>
                ?: continue
            for (u in list) {
                if (u is String) coverTokens.addAll(extractDouyinCoverTokens(u))
            }
        }
        return coverTokens
    }

    internal fun recordDouyinImageUrlStruct(imgStruct: Any, videoObj: Any) {
        val coverTokens = extractDouyinImageUrlStructCoverTokens(imgStruct)
        val vids = LinkedHashSet<String>(4)
        val playable = ArrayList<Pair<String, CodecHint>>(8)
        extractFromDouyinVideoObject(videoObj, vids, playable)
        if (vids.isEmpty() && playable.isEmpty()) return
        val mask = if (coverTokens.isNotEmpty()) 3 else 1
        if (!markDouyinModelMask(imgStruct, mask)) return
        bindDouyinCoverAndVids(coverTokens, vids, playable, isComment = false)
    }

    private fun extractFromDouyinCommentLiveVideoStruct(
        liveVideo: Any,
        outVids: MutableSet<String>,
        outPlayable: MutableList<Pair<String, CodecHint>>
    ) {
        val selfCn = liveVideo.javaClass.name
        if (selfCn.endsWith(".Video")) {
            extractFromDouyinVideoObject(liveVideo, outVids, outPlayable)
            if (outPlayable.isNotEmpty() || outVids.isNotEmpty()) return
        } else if (selfCn.endsWith("UrlModel")) {
            extractFromDouyinUrlModelFields(liveVideo, outVids, outPlayable)
            if (outPlayable.isNotEmpty() || outVids.isNotEmpty()) return
        }
        val vid = (XposedReflect.getObjectFieldOrNull(liveVideo, "a") as? String)?.takeIf { it.isNotBlank() }
            ?: (XposedReflect.callMethodOrNull(liveVideo, "getVid") as? String)
            ?: ""
        extractDouyinVideoId(vid)?.let { outVids += it }
        if (vid.length >= 12 && outVids.isEmpty()) {
            outVids += vid.lowercase(Locale.ROOT)
        }

        val urlList = (XposedReflect.getObjectFieldOrNull(liveVideo, "b") as? Collection<*>)
            ?: (XposedReflect.callMethodOrNull(liveVideo, "LIZJ") as? Collection<*>)
        if (urlList != null) {
            for (item in urlList) {
                val u = item as? String ?: continue
                extractDouyinVideoId(u)?.let { outVids += it }
                if (!u.startsWith("http")) continue
                val hint = classifyCodecHint(u)
                if (hint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(u)) {
                    outPlayable += u to hint
                }
            }
        }

        // Obfuscation-proof type-based scan when hardcoded "a"/"b" fields miss
        if (outPlayable.isEmpty()) {
            var cur: Class<*>? = liveVideo.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && steps < 3) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(liveVideo)
                    }.getOrNull() ?: continue
                    when (v) {
                        is String -> {
                            extractDouyinVideoId(v)?.let { outVids += it }
                            if (v.startsWith("http")) {
                                val hint = classifyCodecHint(v)
                                if (hint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(v)) {
                                    outPlayable += v to hint
                                }
                            } else if (v.length >= 12 && outVids.isEmpty() && v.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
                                outVids += v.lowercase(Locale.ROOT)
                            }
                        }
                        is Collection<*> -> {
                            for (item in v.take(16)) {
                                when (item) {
                                    is String -> {
                                        extractDouyinVideoId(item)?.let { outVids += it }
                                        if (item.startsWith("http")) {
                                            val hint = classifyCodecHint(item)
                                            if (hint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(item)) {
                                                outPlayable += item to hint
                                            }
                                        }
                                    }
                                    else -> if (item != null && item.javaClass.name.contains("BitRate")) {
                                        extractFromDouyinBitRateObject(item, outVids, outPlayable)
                                    }
                                }
                            }
                        }
                        is Array<*> -> {
                            for (item in v.take(16)) {
                                if (item is String) {
                                    extractDouyinVideoId(item)?.let { outVids += it }
                                    if (item.startsWith("http")) {
                                        val hint = classifyCodecHint(item)
                                        if (hint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(item)) {
                                            outPlayable += item to hint
                                        }
                                    }
                                }
                            }
                        }
                        else -> {
                            val cn = v.javaClass.name
                            when {
                                cn.endsWith(".Video") -> extractFromDouyinVideoObject(v, outVids, outPlayable)
                                cn.endsWith("UrlModel") -> extractFromDouyinUrlModelFields(v, outVids, outPlayable)
                                cn.contains("BitRate") -> extractFromDouyinBitRateObject(v, outVids, outPlayable)
                            }
                        }
                    }
                }
                cur = cur.superclass
                steps++
            }
        }
    }

    private fun extractFromDouyinVideoObject(
        videoObj: Any,
        outVids: MutableSet<String>,
        outPlayable: MutableList<Pair<String, CodecHint>>
    ) {
        var cur: Class<*>? = videoObj.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 3) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val ft = field.type.name
                if (ft.endsWith("UrlModel") || ft == "java.util.List") {
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(videoObj)
                    }.getOrNull() ?: continue
                    if (v is Collection<*>) {
                        for (elem in v.take(12)) {
                            if (elem != null && elem.javaClass.name.contains("BitRate")) {
                                extractFromDouyinBitRateObject(elem, outVids, outPlayable)
                            }
                        }
                    } else {
                        extractFromDouyinUrlModelFields(v, outVids, outPlayable)
                    }
                }
            }
            cur = cur.superclass
            steps++
        }
    }

    private fun extractFromDouyinUrlModelFields(
        modelObj: Any,
        outVids: MutableSet<String>,
        outPlayable: MutableList<Pair<String, CodecHint>>
    ) {
        for (fname in listOf("uri", "urlKey", "fileKey", "ratioUri", "dashVideoId", "mDashVideoId")) {
            val s = XposedReflect.getObjectFieldOrNull(modelObj, fname) as? String
            if (!s.isNullOrBlank()) extractDouyinVideoId(s)?.let { outVids += it }
        }
        val modelCodecType = XposedReflect.getIntFieldOrNull(modelObj, "_codecType")
            ?: XposedReflect.getIntFieldOrNull(modelObj, "codecType")
        val urlKey = (XposedReflect.getObjectFieldOrNull(modelObj, "urlKey") as? String).orEmpty()
        val modelHint = when (modelCodecType) {
            2 -> CodecHint.UNPLAYABLE
            1 -> CodecHint.PLAYABLE_HEVC
            0 -> CodecHint.PLAYABLE_H264
            else -> classifyCodecHint(urlKey)
        }
        val urlList = XposedReflect.getObjectFieldOrNull(modelObj, "urlList") as? Collection<*>
        if (!urlList.isNullOrEmpty()) {
            for (uObj in urlList) {
                val u = uObj as? String ?: continue
                extractDouyinVideoId(u)?.let { outVids += it }
                if (!u.startsWith("http")) continue
                val hint = if (modelHint != CodecHint.UNKNOWN) modelHint else classifyCodecHint(u)
                if (hint != CodecHint.UNPLAYABLE && classifyCodecHint(u) != CodecHint.UNPLAYABLE &&
                    isLikelyLivePhotoVideoUrl(u)
                ) {
                    outPlayable += u to hint
                }
            }
        }
        val bitRates = XposedReflect.getObjectFieldOrNull(modelObj, "bitRate") as? Collection<*>
        if (!bitRates.isNullOrEmpty()) {
            for (br in bitRates) {
                if (br != null) extractFromDouyinBitRateObject(br, outVids, outPlayable)
            }
        }
        // Obfuscated-field fallback when Gson/R8 renames uri/urlKey/urlList
        if (outPlayable.isEmpty()) {
            var cur: Class<*>? = modelObj.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("java.") && steps < 3) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching { field.isAccessible = true; field.get(modelObj) }.getOrNull() ?: continue
                    when (v) {
                        is String -> {
                            extractDouyinVideoId(v)?.let { outVids += it }
                            if (v.startsWith("http")) {
                                val hint = if (modelHint != CodecHint.UNKNOWN) modelHint else classifyCodecHint(v)
                                if (hint != CodecHint.UNPLAYABLE && classifyCodecHint(v) != CodecHint.UNPLAYABLE &&
                                    isLikelyLivePhotoVideoUrl(v)
                                ) {
                                    outPlayable += v to hint
                                }
                            }
                        }
                        is Collection<*> -> {
                            for (item in v.take(12)) {
                                val u = item as? String ?: continue
                                extractDouyinVideoId(u)?.let { outVids += it }
                                if (u.startsWith("http")) {
                                    val hint = if (modelHint != CodecHint.UNKNOWN) modelHint else classifyCodecHint(u)
                                    if (hint != CodecHint.UNPLAYABLE && classifyCodecHint(u) != CodecHint.UNPLAYABLE &&
                                        isLikelyLivePhotoVideoUrl(u)
                                    ) {
                                        outPlayable += u to hint
                                    }
                                }
                            }
                        }
                    }
                }
                cur = cur.superclass
                steps++
            }
        }
    }

    private fun collectDouyinCoverTokensFromUrlModel(urlModel: Any, outTokens: MutableSet<String>) {
        val before = outTokens.size
        (XposedReflect.getObjectFieldOrNull(urlModel, "uri") as? String)
            ?.let { outTokens.addAll(extractDouyinCoverTokens(it)) }
        for (listField in listOf("urlList", "downUrlList")) {
            val list = XposedReflect.getObjectFieldOrNull(urlModel, listField) as? Collection<*>
                ?: continue
            for (item in list) {
                if (item is String) outTokens.addAll(extractDouyinCoverTokens(item))
            }
        }
        if (outTokens.size == before) {
            var cls: Class<*>? = urlModel.javaClass
            var depth = 0
            while (cls != null && cls != Any::class.java && depth <= 2) {
                val fields = runCatching { cls.declaredFields }.getOrNull().orEmpty()
                for (field in fields) {
                    if (java.lang.reflect.Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(urlModel)
                    }.getOrNull() ?: continue
                    when (value) {
                        is String -> outTokens.addAll(extractDouyinCoverTokens(value))
                        is Collection<*> -> {
                            var seen = 0
                            for (item in value) {
                                if (item is String) {
                                    outTokens.addAll(extractDouyinCoverTokens(item))
                                    seen++
                                    if (seen >= 12) break
                                }
                            }
                        }
                    }
                }
                cls = cls.superclass
                depth++
            }
        }
    }

    private fun bindDouyinCoverAndVids(
        coverTokens: Set<String>,
        vids: Set<String>,
        playable: List<Pair<String, CodecHint>>,
        isComment: Boolean
    ) {
        val sortedPlayable = playable.distinctBy { it.first }.sortedBy { codecDownloadRank(it.second) }
        for (vid in vids) {
            for ((url, hint) in sortedPlayable) {
                registerDouyinPlayableUrl(
                    vid,
                    url,
                    preferFront = hint == CodecHint.PLAYABLE_H264 || hint == CodecHint.PLAYABLE_HEVC
                )
            }
        }
        if (coverTokens.isEmpty()) return
        val bound = DouyinBoundLiveVideo(
            vids = vids.toSet(),
            playableUrls = sortedPlayable,
            isComment = isComment,
            timestampMs = safeUptimeMillis()
        )
        synchronized(douyinVidMapLock) {
            for (tok in coverTokens) {
                while (douyinCoverTokenMap.size >= MAX_DOUYIN_COVER_MAP) {
                    val eldest = douyinCoverTokenMap.entries.iterator().next().key
                    douyinCoverTokenMap.remove(eldest)
                }
                douyinCoverTokenMap[tok] = bound
            }
        }
    }

    private fun lookupDouyinBoundByCoverTokens(tokens: Set<String>): DouyinBoundLiveVideo? {
        if (tokens.isEmpty()) return null
        synchronized(douyinVidMapLock) {
            for (tok in tokens) {
                douyinCoverTokenMap[tok]?.let { return it }
            }
        }
        return null
    }

    internal fun recordSurfaceToTexture(surface: Any?, surfaceTexture: Any?) {
        if (surface == null || surfaceTexture == null) return
        synchronized(douyinSurfaceLock) {
            surfaceToTextureMap[surface] = WeakReference(surfaceTexture)
        }
    }

    internal fun recordDouyinEngineMedia(
        engine: Any?,
        vids: Set<String>,
        playable: List<Pair<String, CodecHint>>
    ) {
        if (engine == null || (vids.isEmpty() && playable.isEmpty())) return
        val sortedPlayable = playable.distinctBy { it.first }.sortedBy { codecDownloadRank(it.second) }
        val now = safeUptimeMillis()
        synchronized(douyinSurfaceLock) {
            val prev = douyinEngineStateMap[engine]
            val sameVid = prev != null && prev.vids.isNotEmpty() && vids.isNotEmpty() &&
                prev.vids.any { it in vids }
            val mergedVids = if (sameVid && prev != null) prev.vids + vids else vids.toSet()
            val mergedPlayable = if (sameVid && prev != null) {
                (sortedPlayable + prev.playableUrls).distinctBy { it.first }
                    .sortedBy { codecDownloadRank(it.second) }
            } else {
                sortedPlayable
            }
            douyinEngineStateMap[engine] = RecordedDouyinPlayer(
                engineRef = WeakReference(engine),
                vids = mergedVids,
                playableUrls = mergedPlayable,
                timestampMs = now
            )
        }
    }

    private fun unbindDouyinEngineSurfaceLocked(engine: Any) {
        val prevRefs = douyinEngineActiveSurfaces.remove(engine) ?: return
        for (ref in prevRefs) {
            val surf = ref.get() ?: continue
            val bound = douyinSurfaceMap[surf]
            if (bound != null && bound.engineRef?.get() === engine) {
                douyinSurfaceMap.remove(surf)
            }
        }
    }

    internal fun unbindDouyinEngineSurface(engine: Any?) {
        if (engine == null) return
        synchronized(douyinSurfaceLock) {
            unbindDouyinEngineSurfaceLocked(engine)
        }
    }

    internal fun releaseDouyinEngine(engine: Any?) {
        if (engine == null) return
        synchronized(douyinSurfaceLock) {
            unbindDouyinEngineSurfaceLocked(engine)
            douyinEngineStateMap.remove(engine)
        }
    }

    private fun isSurfaceActivelyBoundToEngineLocked(engine: Any, surfaceOrHolder: Any): Boolean {
        val active = douyinEngineActiveSurfaces[engine] ?: return false
        return active.any { it.get() === surfaceOrHolder }
    }

    internal fun bindDouyinEngineSurface(
        engine: Any?,
        surfaceOrHolder: Any?,
        replacePrevious: Boolean = true
    ) {
        if (engine == null || surfaceOrHolder == null) return
        val now = safeUptimeMillis()
        synchronized(douyinSurfaceLock) {
            if (replacePrevious) {
                unbindDouyinEngineSurfaceLocked(engine)
            }
            val state = douyinEngineStateMap[engine]
            val entry = if (state != null) {
                state.copy(engineRef = WeakReference(engine), timestampMs = now)
            } else {
                RecordedDouyinPlayer(
                    engineRef = WeakReference(engine),
                    vids = emptySet(),
                    playableUrls = emptyList(),
                    timestampMs = now
                )
            }
            val activeList = douyinEngineActiveSurfaces.getOrPut(engine) { ArrayList(3) }
            activeList.removeAll { it.get() == null }
            douyinSurfaceMap[surfaceOrHolder] = entry
            if (activeList.none { it.get() === surfaceOrHolder }) {
                activeList += WeakReference(surfaceOrHolder)
            }
            val st = surfaceToTextureMap[surfaceOrHolder]?.get()
            if (st != null) {
                douyinSurfaceMap[st] = entry
                if (activeList.none { it.get() === st }) {
                    activeList += WeakReference(st)
                }
            }
        }
    }

    internal fun lookupDouyinPlayerBySurface(surfaceOrHolder: Any?): RecordedDouyinPlayer? {
        if (surfaceOrHolder == null) return null
        val now = safeUptimeMillis()
        synchronized(douyinSurfaceLock) {
            val bound = douyinSurfaceMap[surfaceOrHolder] ?: return null
            val engine = bound.engineRef?.get()
            if (engine != null && !isSurfaceActivelyBoundToEngineLocked(engine, surfaceOrHolder)) {
                return null
            }
            val live = engine?.let { douyinEngineStateMap[it] } ?: bound
            if (live.vids.isEmpty() && live.playableUrls.isEmpty()) return null
            if (now - live.timestampMs > RECORD_TTL_MS) return null
            return live
        }
    }

    internal fun lookupDouyinPlayerByEngine(engineOrView: Any?): RecordedDouyinPlayer? {
        if (engineOrView == null) return null
        val now = safeUptimeMillis()
        synchronized(douyinSurfaceLock) {
            val direct = douyinEngineStateMap[engineOrView]
            if (direct != null && (direct.vids.isNotEmpty() || direct.playableUrls.isNotEmpty()) &&
                now - direct.timestampMs <= RECORD_TTL_MS
            ) {
                return direct
            }
            if (douyinEngineStateMap.isEmpty()) return null
        }
        val expectedSurfaces = ArrayList<Any>(2)
        if (engineOrView is TextureView) {
            runCatching { engineOrView.surfaceTexture }.getOrNull()?.let { expectedSurfaces += it }
        } else if (engineOrView is SurfaceView) {
            runCatching { engineOrView.holder }.getOrNull()?.let { h ->
                expectedSurfaces += h
                runCatching { h.surface }.getOrNull()?.let { expectedSurfaces += it }
            }
        }
        // Shallow 2-hop field scan to locate a TTVideoEngine inside a player view/holder
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        fun scan(obj: Any, depth: Int): RecordedDouyinPlayer? {
            if (depth > 2 || !seen.add(obj)) return null
            var cur: Class<*>? = obj.javaClass
            var hops = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && !cur.name.startsWith("java.") && hops < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val raw = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    val v = when (raw) {
                        is Reference<*> -> raw.get() ?: continue
                        is AtomicReference<*> -> raw.get() ?: continue
                        is Lazy<*> -> if (raw.isInitialized()) runCatching { raw.value }.getOrNull() ?: continue else continue
                        else -> raw
                    }
                    synchronized(douyinSurfaceLock) {
                        val hit = douyinEngineStateMap[v]
                        if (hit != null && (hit.vids.isNotEmpty() || hit.playableUrls.isNotEmpty()) &&
                            now - hit.timestampMs <= RECORD_TTL_MS
                        ) {
                            // Never steal a pooled engine that is currently bound to a DIFFERENT active surface!
                            val activeRefs = douyinEngineActiveSurfaces[v]?.mapNotNull { it.get() }.orEmpty()
                            val boundElsewhere = expectedSurfaces.isNotEmpty() && activeRefs.isNotEmpty() &&
                                activeRefs.none { s -> expectedSurfaces.any { it === s } }
                            if (!boundElsewhere) {
                                return hit
                            }
                        }
                    }
                    if (depth < 2 && v !is String && v !is Number && v !is Drawable && v !is Context && v !is View) {
                        val sub = scan(v, depth + 1)
                        if (sub != null) return sub
                    }
                }
                cur = cur.superclass
                hops++
            }
            return null
        }
        return scan(engineOrView, 0)
    }

    internal fun isDouyinCoverUriCandidate(raw: String): Boolean {
        if (raw.length < 16) return false
        val lower = raw.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://") && !lower.startsWith("tos-")) {
            return false
        }
        return DOUYIN_IMAGE_HOST_REGEX.containsMatchIn(raw) || lower.contains("tos-cn-i-")
    }

    internal fun extractDouyinImageUrisFromObject(
        root: Any?,
        maxDepth: Int = 2,
        out: MutableList<String> = ArrayList(4)
    ): List<String> {
        if (root == null) return out
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        fun addIfCandidate(s: String?) {
            if (!s.isNullOrBlank() && s !in out && (isDouyinCoverUriCandidate(s) || out.size < 4 && (s.startsWith("http://") || s.startsWith("https://")) && !isLikelyLivePhotoVideoUrl(s))) {
                if (isDouyinCoverUriCandidate(s)) out += s
            }
        }
        fun walk(raw: Any?, depth: Int) {
            if (raw == null || depth > maxDepth || seen.size >= 40 || out.size >= 8) return
            val obj = when (raw) {
                is Reference<*> -> raw.get() ?: return
                is AtomicReference<*> -> raw.get() ?: return
                is Lazy<*> -> if (raw.isInitialized()) runCatching { raw.value }.getOrNull() ?: return else return
                else -> raw
            }
            if (!seen.add(obj)) return
            when (obj) {
                is String -> {
                    addIfCandidate(obj)
                    return
                }
                is Uri -> {
                    val s = runCatching { obj.toString() }.getOrNull()
                    if (!s.isNullOrBlank() && s !in out) out += s
                    return
                }
                is Collection<*> -> {
                    for (item in obj.take(12)) {
                        when (item) {
                            is String -> addIfCandidate(item)
                            is Uri -> runCatching { item.toString() }.getOrNull()?.let { if (it.isNotBlank() && it !in out) out += it }
                            else -> if (depth < maxDepth) walk(item, depth + 1)
                        }
                    }
                    return
                }
                is Array<*> -> {
                    for (item in obj.take(12)) {
                        when (item) {
                            is String -> addIfCandidate(item)
                            is Uri -> runCatching { item.toString() }.getOrNull()?.let { if (it.isNotBlank() && it !in out) out += it }
                            else -> if (depth < maxDepth) walk(item, depth + 1)
                        }
                    }
                    return
                }
            }
            if (obj is View || obj is Context || obj is Drawable) return
            val cn = obj.javaClass.name
            if (cn.startsWith("java.lang.") || cn.startsWith("android.graphics.") || cn.startsWith("android.content.")) return
            if (cn.endsWith("ImageRequest")) {
                (XposedReflect.callMethodOrNull(obj, "getSourceUri") as? Uri)
                    ?.toString()?.let { if (it.isNotBlank() && it !in out) out += it }
            }
            var cur: Class<*>? = obj.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && steps < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    val ft = field.type
                    val vn = v.javaClass.name
                    when {
                        v is Uri -> {
                            val s = runCatching { v.toString() }.getOrNull()
                            if (!s.isNullOrBlank() && s !in out) out += s
                        }
                        v is String -> addIfCandidate(v)
                        v is Collection<*> || v is Array<*> -> walk(v, depth + 1)
                        vn.endsWith("ImageRequest") -> walk(v, depth + 1)
                        depth < maxDepth && !ft.name.startsWith("android.") && !ft.name.startsWith("java.") ->
                            walk(v, depth + 1)
                    }
                    if (out.size >= 8 || seen.size >= 40) return
                }
                cur = cur.superclass
                steps++
            }
        }
        walk(root, 0)
        return out
    }

    private fun isDraweeHolderSubclass(clazz: Class<*>): Boolean {
        var cur: Class<*>? = clazz
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 6) {
            if (cur.name.contains("DraweeHolder")) return true
            cur = cur.superclass
            steps++
        }
        return false
    }

    private fun unwrapDouyinDraweeHolder(holder: Any): Any? {
        XposedReflect.callMethodOrNull(holder, "getController")?.let { return it }
        // Douyin obfuscated DraweeHolder.LJ: DraweeController
        XposedReflect.getObjectFieldOrNull(holder, "LJ")?.let { cand ->
            val name = cand.javaClass.name
            if (cand !is Drawable && cand !is View && cand !is Context &&
                !name.contains("Hierarchy") && !name.contains("EventTracker")
            ) {
                return cand
            }
        }
        var cur: Class<*>? = holder.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 5) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val tName = field.type.name
                if (tName.contains("DraweeHierarchy") || tName.contains("EventTracker") || tName.startsWith("android.")) {
                    continue
                }
                val v = runCatching {
                    field.isAccessible = true
                    field.get(holder)
                }.getOrNull() ?: continue
                if (v is Drawable || v is View || v is Context) continue
                val cName = v.javaClass.name
                if (tName.contains("DraweeController") || cName.contains("DraweeController") || cName.contains("Controller")) {
                    return v
                }
            }
            cur = cur.superclass
            steps++
        }
        return null
    }

    private fun extractFrescoSourceUrisFast(view: View): List<String> {
        val out = ArrayList<String>(4)
        val controllers = ArrayList<Any>(2)
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun addController(obj: Any?) {
            if (obj == null || !seen.add(obj)) return
            if (obj.javaClass.name.contains("DraweeHolder") || isDraweeHolderSubclass(obj.javaClass)) {
                unwrapDouyinDraweeHolder(obj)?.let { c -> if (seen.add(c)) controllers += c }
            } else {
                controllers += obj
            }
        }

        addController(XposedReflect.callMethodOrNull(view, "getController"))
        addController(XposedReflect.getObjectFieldOrNull(view, "mDraweeHolder"))
        addController(XposedReflect.callMethodOrNull(view, "getDraweeHolder"))

        // View-subclass field scan for obfuscated DraweeHolder / DraweeController (XHS R8 builds)
        if (controllers.isEmpty()) {
            var cur: Class<*>? = view.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val ft = field.type.name
                    if (ft.contains("DraweeHolder") || ft.contains("DraweeController") ||
                        isDraweeHolderSubclass(field.type)
                    ) {
                        val v = runCatching { field.isAccessible = true; field.get(view) }.getOrNull()
                        if (v != null) addController(v)
                    }
                }
                cur = cur.superclass
                steps++
            }
        }

        // Douyin `mKeyedTags` stores `X.1GSd` holding an initialized `Lazy<X.1GMg>` where `X.1GMg` extends `DraweeHolder`
        if (controllers.isEmpty()) {
            for (tag in collectKeyedTags(view)) {
                if (isDraweeHolderSubclass(tag.javaClass)) {
                    addController(tag)
                    continue
                }
                for (field in tag.javaClass.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(tag)
                    }.getOrNull() ?: continue
                    if (v is Lazy<*>) {
                        if (v.isInitialized()) {
                            val lv = runCatching { v.value }.getOrNull()
                            if (lv != null && (isDraweeHolderSubclass(lv.javaClass) ||
                                    lv.javaClass.name.contains("Drawee", ignoreCase = true))
                            ) {
                                addController(lv)
                            }
                        }
                    } else if (isDraweeHolderSubclass(v.javaClass)) {
                        addController(v)
                    }
                }
            }
        }

        for (controller in controllers) {
            val requests = ArrayList<Any>(2)
            XposedReflect.callMethodOrNull(controller, "getImageRequest")?.let { requests += it }
            for (fname in listOf("mImageRequest", "y", "v", "n")) {
                val v = XposedReflect.getObjectFieldOrNull(controller, fname) ?: continue
                if (v.javaClass.name.endsWith("ImageRequest") && v !in requests) requests += v
            }
            // Type-based fallback on ImageRequest & Controller when obfuscated field names shift
            if (requests.isEmpty()) {
                var cur: Class<*>? = controller.javaClass
                var steps = 0
                while (cur != null && cur != Any::class.java && steps < 4) {
                    for (field in cur.declaredFields) {
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                        val v = runCatching {
                            field.isAccessible = true
                            field.get(controller)
                        }.getOrNull() ?: continue
                        when {
                            v.javaClass.name.endsWith("ImageRequest") && v !in requests -> requests += v
                            v is Uri -> v.toString().let { if (it.isNotBlank() && it !in out) out += it }
                            v is String && isDouyinCoverUriCandidate(v) && v !in out -> out += v
                            v is Collection<*> -> v.take(10).forEach { item ->
                                val s = when (item) {
                                    is Uri -> runCatching { item.toString() }.getOrNull()
                                    is String -> item.takeIf { isDouyinCoverUriCandidate(it) }
                                    else -> null
                                }
                                if (!s.isNullOrBlank() && s !in out) out += s
                            }
                        }
                    }
                    cur = cur.superclass
                    steps++
                }
            }
            for (req in requests) {
                (XposedReflect.callMethodOrNull(req, "getSourceUri") as? Uri)
                    ?.toString()?.let { if (it.isNotBlank() && it !in out) out += it }
                for (uField in listOf("mSourceUri", "LIZIZ", "LIZJ")) {
                    (XposedReflect.getObjectFieldOrNull(req, uField) as? Uri)
                        ?.toString()?.let { if (it.isNotBlank() && it !in out) out += it }
                }
                (XposedReflect.getObjectFieldOrNull(req, "LIZLLL") as? List<*>)
                    ?.forEach { item ->
                        val s = when (item) {
                            is Uri -> item.toString()
                            is String -> item
                            else -> null
                        }
                        if (!s.isNullOrBlank() && s !in out) out += s
                    }
                if (out.isEmpty()) {
                    extractDouyinImageUrisFromObject(req, maxDepth = 1, out = out)
                }
            }
            // Also check CacheKey URI string when ImageRequest is obfuscated
            if (out.isEmpty()) {
                var cur: Class<*>? = controller.javaClass
                var steps = 0
                while (cur != null && cur != Any::class.java && steps < 4) {
                    for (field in cur.declaredFields) {
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                        if (!field.type.name.contains("CacheKey")) continue
                        val ck = runCatching {
                            field.isAccessible = true
                            field.get(controller)
                        }.getOrNull() ?: continue
                        val uriStr = XposedReflect.callMethodOrNull(ck, "getUriString") as? String
                        if (!uriStr.isNullOrBlank() && uriStr !in out) out += uriStr
                    }
                    cur = cur.superclass
                    steps++
                }
            }
        }
        // Final type-based fallback across mKeyedTags (handles R8-renamed DraweeHolder / direct Uri / List<String>)
        if (out.isEmpty()) {
            for (tag in collectKeyedTags(view)) {
                extractDouyinImageUrisFromObject(tag, maxDepth = 2, out = out)
                if (out.size >= 8) break
            }
        }
        return out
    }

    internal fun isDouyinCommentIdentifier(name: String): Boolean {
        if (name.isBlank()) return false
        val lower = name.lowercase(Locale.ROOT)
        return lower.contains("comment") ||
            lower.contains("reply") ||
            lower.contains("emoji") ||
            lower.contains("sticker") ||
            lower.contains("emoticon") ||
            lower.contains("bottom_sheet") ||
            lower.contains("sheet") ||
            lower.contains("cmt_")
    }

    internal fun isDouyinSmallView(
        widthPx: Int,
        heightPx: Int,
        density: Float,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): Boolean {
        val maxSidePx = max(widthPx, heightPx)
        val under260Dp = maxSidePx > 0 && density > 0f && maxSidePx < (260f * density)
        val area = widthPx.toLong() * heightPx.toLong()
        val screenArea = screenWidthPx.toLong() * screenHeightPx.toLong()
        val under15Pct = area > 0L && screenArea > 0L && area * 100L < screenArea * 15L
        return under260Dp || under15Pct
    }

    internal fun isConfirmedDouyinStickerOrEmojiUri(raw: String): Boolean {
        if (raw.isBlank()) return false
        val lower = raw.lowercase(Locale.ROOT)
        val path = lower.substringBefore('?').substringBefore('#')
        return lower.contains("p14lwwcsbr") ||
            lower.contains("/emoji") ||
            lower.contains("/sticker") ||
            lower.contains("/emoticon") ||
            lower.contains("im_emoji") ||
            lower.contains("comment_sticker") ||
            lower.contains("emoticon_") ||
            path.endsWith(".gif")
    }

    internal fun isDouyinStickerOrEmojiUri(raw: String, isSmallView: Boolean): Boolean {
        if (isConfirmedDouyinStickerOrEmojiUri(raw)) return true
        val path = raw.lowercase(Locale.ROOT).substringBefore('?').substringBefore('#')
        return isSmallView && path.endsWith(".webp")
    }

    private fun isDouyinCommentContext(view: View, activity: Activity?): Boolean {
        val actName = activity?.javaClass?.name.orEmpty()
        if (isDouyinCommentIdentifier(actName)) return true
        val dm = view.resources?.displayMetrics
        val isSmall = isDouyinSmallView(
            view.width,
            view.height,
            dm?.density ?: 0f,
            dm?.widthPixels ?: 0,
            dm?.heightPixels ?: 0
        )
        var cur: View? = view
        var up = 0
        while (cur != null && up < 16) {
            val cn = cur.javaClass.name
            if (isDouyinCommentIdentifier(cn)) return true
            if (isSmall && (cn.contains("RecyclerView") || cn.endsWith("ListView"))) return true
            if (cur.id != View.NO_ID) {
                val entry = runCatching { cur.resources?.getResourceEntryName(cur.id) }.getOrNull()
                if (!entry.isNullOrBlank() && isDouyinCommentIdentifier(entry)) return true
            }
            cur = cur.parent as? View
            up++
        }
        return false
    }

    /**
     * Marks [mask] bits as processed for [obj] in a bounded LRU table (never bulk-cleared).
     * Returns `true` if at least one new bit in [mask] was set (caller should process), `false` if already seen.
     */
    private fun isDouyinModelMaskSet(obj: Any, mask: Int): Boolean {
        val id = System.identityHashCode(obj)
        synchronized(douyinVidMapLock) {
            val prev = seenDouyinModelState[id] ?: return false
            return (prev and mask) == mask
        }
    }

    internal fun markDouyinModelMask(obj: Any, mask: Int): Boolean {
        val id = System.identityHashCode(obj)
        synchronized(douyinVidMapLock) {
            val prev = seenDouyinModelState[id] ?: 0
            if ((prev and mask) == mask) return false
            val next = prev or mask
            while (seenDouyinModelState.size >= MAX_DOUYIN_SEEN_MODELS && !seenDouyinModelState.containsKey(id)) {
                val eldest = seenDouyinModelState.entries.iterator().next().key
                seenDouyinModelState.remove(eldest)
            }
            seenDouyinModelState[id] = next
            return true
        }
    }

    internal fun recordDouyinUrlModelOnce(modelObj: Any) {
        val bitRates = XposedReflect.getObjectFieldOrNull(modelObj, "bitRate") as? Collection<*>
        val urlList = XposedReflect.getObjectFieldOrNull(modelObj, "urlList") as? Collection<*>
        val hasUrlList = !urlList.isNullOrEmpty()
        val hasBitRates = !bitRates.isNullOrEmpty()
        if (!hasUrlList && !hasBitRates) return
        // Track urlList (bit 1) and bitRate (bit 2) separately so calling setUrlList first
        // NEVER suppresses processing playable H.264/HEVC streams arriving in setBitRate right after!
        val mask = (if (hasUrlList) 1 else 0) or (if (hasBitRates) 2 else 0)
        if (!markDouyinModelMask(modelObj, mask)) return

        val allVids = LinkedHashSet<String>(6)
        val playable = ArrayList<Pair<String, CodecHint>>(8)

        fun collectVid(raw: String?) {
            if (raw.isNullOrBlank()) return
            extractDouyinVideoId(raw)?.let { allVids += it }
        }

        val uri = XposedReflect.getObjectFieldOrNull(modelObj, "uri") as? String
        val urlKey = XposedReflect.getObjectFieldOrNull(modelObj, "urlKey") as? String
        val fileKey = XposedReflect.getObjectFieldOrNull(modelObj, "fileKey") as? String
        val ratioUri = XposedReflect.getObjectFieldOrNull(modelObj, "ratioUri") as? String
        val dashVid = (XposedReflect.getObjectFieldOrNull(modelObj, "dashVideoId") as? String)
            ?: (XposedReflect.getObjectFieldOrNull(modelObj, "mDashVideoId") as? String)
        collectVid(uri)
        collectVid(urlKey)
        collectVid(fileKey)
        collectVid(ratioUri)
        collectVid(dashVid)

        val modelCodecType = XposedReflect.getIntFieldOrNull(modelObj, "_codecType")
            ?: XposedReflect.getIntFieldOrNull(modelObj, "codecType")
        val modelHint = when (modelCodecType) {
            2 -> CodecHint.UNPLAYABLE
            1 -> CodecHint.PLAYABLE_HEVC
            0 -> CodecHint.PLAYABLE_H264
            else -> classifyCodecHint("${urlKey.orEmpty()} ${fileKey.orEmpty()}")
        }
        if (urlList != null) {
            for (uObj in urlList) {
                val u = uObj as? String ?: continue
                collectVid(u)
                if (!u.startsWith("http")) continue
                val hint = if (modelHint != CodecHint.UNKNOWN) modelHint else classifyCodecHint(u)
                if (hint != CodecHint.UNPLAYABLE && classifyCodecHint(u) != CodecHint.UNPLAYABLE &&
                    isLikelyLivePhotoVideoUrl(u)
                ) {
                    playable += u to hint
                }
            }
        }

        if (bitRates != null) {
            for (br in bitRates) {
                if (br != null) {
                    extractFromDouyinBitRateObject(br, allVids, playable)
                }
            }
        }

        // Cross-index EVERY discovered vid on this VideoUrlModel (including bytevc2 vids!)
        // to every playable H.264 / ByteVC1 URL from the same model.
        if (allVids.isNotEmpty() && playable.isNotEmpty()) {
            val sorted = playable.sortedBy { codecDownloadRank(it.second) }
            for (vid in allVids) {
                for ((url, hint) in sorted) {
                    registerDouyinPlayableUrl(
                        vid,
                        url,
                        preferFront = hint == CodecHint.PLAYABLE_H264 || hint == CodecHint.PLAYABLE_HEVC
                    )
                }
            }
        }
    }

    private fun extractFromDouyinBitRateObject(
        brObj: Any,
        outVids: MutableSet<String>,
        outPlayable: MutableList<Pair<String, CodecHint>>
    ) {
        val isBytevc1 = XposedReflect.getIntFieldOrNull(brObj, "isBytevc1")
            ?: XposedReflect.getIntFieldOrNull(brObj, "codecType")
        val isH265 = XposedReflect.getIntFieldOrNull(brObj, "isH265")
        val gearName = (XposedReflect.getObjectFieldOrNull(brObj, "gearName") as? String).orEmpty()
        val directUrlKey = ((XposedReflect.getObjectFieldOrNull(brObj, "urlKey") as? String)
            ?: (XposedReflect.callMethodOrNull(brObj, "getUrlKey") as? String)).orEmpty()

        extractDouyinVideoId(directUrlKey)?.let { outVids += it }

        val fieldHint = when {
            isBytevc1 == 2 -> CodecHint.UNPLAYABLE
            classifyCodecHint("$gearName $directUrlKey") == CodecHint.UNPLAYABLE -> CodecHint.UNPLAYABLE
            isBytevc1 == 1 || isH265 == 1 -> CodecHint.PLAYABLE_HEVC
            isBytevc1 == 0 -> CodecHint.PLAYABLE_H264
            else -> classifyCodecHint("$gearName $directUrlKey")
        }

        fun inspectUrlContainer(container: Any?, containerHint: CodecHint) {
            if (container == null) return
            val cUri = (XposedReflect.getObjectFieldOrNull(container, "uri") as? String).orEmpty()
            val cKey = (XposedReflect.getObjectFieldOrNull(container, "urlKey") as? String).orEmpty()
            val cGear = (XposedReflect.getObjectFieldOrNull(container, "gearName") as? String).orEmpty()
            extractDouyinVideoId(cUri)?.let { outVids += it }
            extractDouyinVideoId(cKey)?.let { outVids += it }

            val combinedHint = when {
                containerHint == CodecHint.UNPLAYABLE || classifyCodecHint("$cKey $cGear") == CodecHint.UNPLAYABLE ->
                    CodecHint.UNPLAYABLE
                containerHint != CodecHint.UNKNOWN -> containerHint
                else -> classifyCodecHint("$cKey $cGear")
            }

            for (listField in listOf("urlList", "downUrlList")) {
                val list = XposedReflect.getObjectFieldOrNull(container, listField) as? Collection<*>
                    ?: continue
                for (item in list) {
                    val u = item as? String ?: continue
                    extractDouyinVideoId(u)?.let { outVids += it }
                    if (combinedHint == CodecHint.UNPLAYABLE) continue
                    if (!u.startsWith("http")) continue
                    if (classifyCodecHint(u) == CodecHint.UNPLAYABLE) continue
                    if (isLikelyLivePhotoVideoUrl(u)) {
                        val finalHint = if (combinedHint != CodecHint.UNKNOWN) combinedHint else classifyCodecHint(u)
                        outPlayable += u to finalHint
                    }
                }
            }
        }

        inspectUrlContainer(XposedReflect.getObjectFieldOrNull(brObj, "playAddr"), fieldHint)
        inspectUrlContainer(
            XposedReflect.getObjectFieldOrNull(brObj, "playAddrBytevc1"),
            if (fieldHint == CodecHint.UNPLAYABLE) CodecHint.UNPLAYABLE else CodecHint.PLAYABLE_HEVC
        )
        inspectUrlContainer(
            XposedReflect.getObjectFieldOrNull(brObj, "playAddr265"),
            if (fieldHint == CodecHint.UNPLAYABLE) CodecHint.UNPLAYABLE else CodecHint.PLAYABLE_HEVC
        )
        inspectUrlContainer(brObj, fieldHint)
    }

    private fun recordDouyinDirectUrl(
        url: String?,
        cacheKey: String?,
        vidArg: String?,
        outVids: MutableSet<String>? = null,
        outPlayable: MutableList<Pair<String, CodecHint>>? = null
    ) {
        val raw = url?.trim()?.takeIf { it.length >= 6 } ?: return
        val combined = "$raw ${cacheKey.orEmpty()} ${vidArg.orEmpty()}"
        val codecHint = classifyCodecHint(combined)
        val vid = vidArg?.takeIf { it.length >= 12 }
            ?: extractDouyinVideoId(cacheKey.orEmpty())
            ?: extractDouyinVideoId(raw)
            ?: ""
        if (vid.isNotEmpty()) outVids?.add(vid)
        recordVideoSource(raw, cacheKey = cacheKey.orEmpty(), videoId = vid, codecHint = codecHint)
        if (codecHint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(raw)) {
            outPlayable?.add(raw to codecHint)
            if (vid.isNotEmpty()) {
                registerDouyinPlayableUrl(vid, raw, preferFront = codecHint == CodecHint.PLAYABLE_H264 || codecHint == CodecHint.PLAYABLE_HEVC)
            }
        }
    }

    private fun extractFromDouyinDirectUrlItem(
        item: Any,
        outVids: MutableSet<String>? = null,
        outPlayable: MutableList<Pair<String, CodecHint>>? = null
    ) {
        val cacheKey = (XposedReflect.getObjectFieldOrNull(item, "mFileKey") as? String)
            ?: (XposedReflect.getObjectFieldOrNull(item, "mKey") as? String)
            ?: (XposedReflect.getObjectFieldOrNull(item, "fileKey") as? String)
        val vid = (XposedReflect.getObjectFieldOrNull(item, "mVid") as? String)
            ?: (XposedReflect.getObjectFieldOrNull(item, "vid") as? String)
        val urls = ArrayList<String>(4)
        for (field in item.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            val v = runCatching {
                field.isAccessible = true
                field.get(item)
            }.getOrNull() ?: continue
            when (v) {
                is String -> if (v.startsWith("http")) urls += v
                is Array<*> -> v.forEach { if (it is String && it.startsWith("http")) urls += it }
                is Iterable<*> -> v.forEach { if (it is String && it.startsWith("http")) urls += it }
            }
        }
        for (u in urls) {
            recordDouyinDirectUrl(u, cacheKey, vid, outVids, outPlayable)
        }
    }

    private fun extractUrlsFromStrategySource(
        source: Any,
        outVids: MutableSet<String>? = null,
        outPlayable: MutableList<Pair<String, CodecHint>>? = null
    ) {
        val vid = ((XposedReflect.callMethodOrNull(source, "vid") as? String)
            ?: (XposedReflect.getObjectFieldOrNull(source, "mVid") as? String)
            ?: (XposedReflect.getObjectFieldOrNull(source, "vid") as? String)).orEmpty()
        if (vid.length >= 12) outVids?.add(vid)
        XposedReflect.callMethodOrNull(source, "videoModel")?.let {
            extractUrlsFromTTVideoModel(it, fallbackVid = vid, outVids = outVids, outPlayable = outPlayable)
        }
        var cur: Class<*>? = source.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 3) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val v = runCatching {
                    field.isAccessible = true
                    field.get(source)
                }.getOrNull() ?: continue
                val clsName = v.javaClass.name
                when {
                    clsName.endsWith("VideoModel") || clsName.endsWith("BareVideoModel") ->
                        extractUrlsFromTTVideoModel(v, fallbackVid = vid, outVids = outVids, outPlayable = outPlayable)
                    clsName.endsWith("VideoInfo") ->
                        recordDouyinVideoInfoObject(v, fallbackVid = vid, outVids = outVids, outPlayable = outPlayable)
                    v is String && v.startsWith("http") ->
                        recordDouyinDirectUrl(v, null, vid, outVids, outPlayable)
                    v is Array<*> ->
                        v.forEach { if (it is String && it.startsWith("http")) recordDouyinDirectUrl(it, null, vid, outVids, outPlayable) }
                    v is Iterable<*> ->
                        v.take(12).forEach { item ->
                            when {
                                item is String && item.startsWith("http") -> recordDouyinDirectUrl(item, null, vid, outVids, outPlayable)
                                item != null && item.javaClass.name.endsWith("VideoInfo") ->
                                    recordDouyinVideoInfoObject(item, fallbackVid = vid, outVids = outVids, outPlayable = outPlayable)
                            }
                        }
                }
            }
            cur = cur.superclass
            steps++
        }
    }

    private fun extractUrlsFromTTVideoModel(
        model: Any,
        fallbackVid: String = "",
        outVids: MutableSet<String>? = null,
        outPlayable: MutableList<Pair<String, CodecHint>>? = null
    ) {
        val list = XposedReflect.callMethodOrNull(model, "getVideoInfoList") as? Iterable<*>
        if (list != null) {
            for (vi in list) {
                if (vi != null) recordDouyinVideoInfoObject(vi, fallbackVid = fallbackVid, outVids = outVids, outPlayable = outPlayable)
            }
        }
        val jsonStr = XposedReflect.getObjectFieldOrNull(model, "mJsonInfo")?.toString()
        if (!jsonStr.isNullOrBlank()) {
            val urls = recordVideoSourceOrJson(jsonStr)
            for (u in urls) {
                extractDouyinVideoId(u)?.let { outVids?.add(it) }
                val h = classifyCodecHint(u)
                if (h != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(u)) {
                    outPlayable?.add(u to h)
                }
            }
        }
    }

    private fun recordDouyinVideoInfoObject(
        videoInfo: Any,
        fallbackVid: String = "",
        outVids: MutableSet<String>? = null,
        outPlayable: MutableList<Pair<String, CodecHint>>? = null
    ) {
        val codec1 = (XposedReflect.getObjectFieldOrNull(videoInfo, "mCodecType") as? String).orEmpty()
        val codec2 = (XposedReflect.getObjectFieldOrNull(videoInfo, "mCodecTypeVer2") as? String).orEmpty()
        val fileHash = ((XposedReflect.getObjectFieldOrNull(videoInfo, "mFileHash") as? String)?.takeIf { it.isNotBlank() }
            ?: (XposedReflect.getObjectFieldOrNull(videoInfo, "mFileHashVer2") as? String)).orEmpty()
        val fileId = (XposedReflect.getObjectFieldOrNull(videoInfo, "mFileId") as? String).orEmpty()
        val mediaType = XposedReflect.getIntFieldOrNull(videoInfo, "mMediaType")
        // In TTVideoEngine, mMediaType == 1 is audio-only; 0 is video
        if (mediaType == 1) return

        val codecHint = classifyCodecHint("$codec1 $codec2 $fileHash $fileId")
        val vid = extractDouyinVideoId(fileId)
            ?: extractDouyinVideoId(fileHash)
            ?: extractDouyinVideoId(fallbackVid)
            ?: ""
        if (vid.isNotEmpty()) outVids?.add(vid)

        val urls = LinkedHashSet<String>(4)
        for (fname in listOf("mMainUrl", "mMainUrlVer2", "mBackupUrl1", "mBackupUrl1Ver2", "mBackupUrl2")) {
            val u = XposedReflect.getObjectFieldOrNull(videoInfo, fname) as? String
            if (!u.isNullOrBlank() && u.startsWith("http")) urls += u
        }
        for (fname in listOf("mURLs", "mURLsVer2")) {
            val arr = XposedReflect.getObjectFieldOrNull(videoInfo, fname) as? Array<*>
            arr?.forEach { if (it is String && it.startsWith("http")) urls += it }
        }
        for (u in urls) {
            val urlCodec = if (codecHint != CodecHint.UNKNOWN) codecHint else classifyCodecHint(u)
            val resolvedVid = vid.ifEmpty { extractDouyinVideoId(u).orEmpty() }
            if (urlCodec != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(u)) {
                if (resolvedVid.isNotEmpty()) outVids?.add(resolvedVid)
                outPlayable?.add(u to urlCodec)
                recordVideoSource(u, cacheKey = fileHash, videoId = resolvedVid, codecHint = urlCodec)
                if (resolvedVid.isNotEmpty()) {
                    registerDouyinPlayableUrl(
                        resolvedVid,
                        u,
                        preferFront = urlCodec == CodecHint.PLAYABLE_H264 || urlCodec == CodecHint.PLAYABLE_HEVC
                    )
                }
            }
        }
    }

    private fun safeUptimeMillis(): Long = try {
        SystemClock.uptimeMillis()
    } catch (_: Throwable) {
        System.nanoTime() / 1_000_000L
    }

    private fun registerDouyinPlayableUrl(vid: String, url: String, preferFront: Boolean) {
        if (vid.isBlank() || url.isBlank() || isAudioOnlyUrl(url)) return
        val nowMs = safeUptimeMillis()
        synchronized(douyinVidMapLock) {
            lastDouyinVidMapUpdateMs = nowMs
            val existing = douyinPlayableUrlsByVid[vid]
            if (existing != null) {
                if (preferFront && !existing.contains(url)) {
                    val rebuilt = LinkedHashSet<String>(existing.size + 1)
                    rebuilt += url
                    rebuilt.addAll(existing)
                    douyinPlayableUrlsByVid[vid] = rebuilt
                } else {
                    existing += url
                }
            } else {
                while (douyinPlayableUrlsByVid.size >= MAX_DOUYIN_VID_MAP) {
                    val eldest = douyinPlayableUrlsByVid.entries.iterator().next().key
                    douyinPlayableUrlsByVid.remove(eldest)
                    douyinVidLastUpdateMs.remove(eldest)
                }
                douyinPlayableUrlsByVid[vid] = LinkedHashSet<String>(4).apply { add(url) }
            }
            while (douyinVidLastUpdateMs.size >= MAX_DOUYIN_VID_MAP) {
                val eldest = douyinVidLastUpdateMs.entries.iterator().next().key
                douyinVidLastUpdateMs.remove(eldest)
            }
            douyinVidLastUpdateMs[vid] = nowMs
        }
    }

    internal fun lookupDouyinPlayableUrls(vid: String): List<String> {
        if (vid.isBlank()) return emptyList()
        synchronized(douyinVidMapLock) {
            return douyinPlayableUrlsByVid[vid]?.toList().orEmpty()
        }
    }

    private fun recordCoolapkStringsFromArgs(args: Iterable<Any?>) {
        var staticUrl: String? = null
        var dynamicUrl: String? = null
        for (arg in args) {
            val s = arg as? String ?: continue
            if (isCoolapkLivePicStaticUrl(s)) {
                staticUrl = s
            } else if (isLikelyLivePhotoVideoUrl(s) && s.contains("coolapk", ignoreCase = true)) {
                dynamicUrl = s
            }
        }
        recordCoolapkUrlPairOrSingle(staticUrl, dynamicUrl)
    }

    internal fun normalizeCoolapkLivePicKey(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        if (!lower.contains("coolapk") || !lower.contains("livepic")) return null
        val noScheme = lower.substringAfter("://")
        val noQuery = noScheme.substringBefore('?').substringBefore('#')
        val withoutVideoExt = when {
            noQuery.endsWith(".mp4") -> noQuery.removeSuffix(".mp4")
            noQuery.endsWith(".mov") -> noQuery.removeSuffix(".mov")
            else -> noQuery
        }
        val stripped = COOLAPK_THUMB_SUFFIX_REGEX.replace(withoutVideoExt, "")
        return stripped.takeIf { it.contains("livepic") && it.length >= 16 }
    }

    internal fun parseCoolapkLivePicDimensions(url: String): Pair<Int, Int>? {
        val m = COOLAPK_LIVEPIC_DIM_REGEX.find(url) ?: return null
        val w = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val h = m.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return w to h
    }

    private fun recordCoolapkUrlPairOrSingle(staticUrl: String?, dynamicUrl: String?) {
        val dyn = dynamicUrl?.trim()?.takeIf { isLikelyLivePhotoVideoUrl(it) }
        var stat = staticUrl?.trim()?.takeIf { isCoolapkLivePicStaticUrl(it) }
        if (stat == null && dyn != null) {
            val derived = dyn.substringBefore('?').substringBefore('#').let { base ->
                when {
                    base.endsWith(".mp4", ignoreCase = true) -> base.dropLast(4)
                    base.endsWith(".mov", ignoreCase = true) -> base.dropLast(4)
                    else -> base
                }
            }
            if (isCoolapkLivePicStaticUrl(derived)) stat = derived
        }
        if (dyn != null) {
            recordVideoSource(dyn, cacheKey = stat.orEmpty())
        }
        if (stat != null && dyn != null) {
            val normKey = normalizeCoolapkLivePicKey(stat)
            synchronized(coolapkMapLock) {
                while (coolapkStaticToDynamic.size >= MAX_COOLAPK_URL_MAP) {
                    val eldest = coolapkStaticToDynamic.entries.iterator().next().key
                    coolapkStaticToDynamic.remove(eldest)
                }
                coolapkStaticToDynamic[stat] = dyn
                coolapkStaticToDynamic[stat.substringBefore('?')] = dyn
                if (normKey != null) {
                    coolapkStaticToDynamic[normKey] = dyn
                }
            }
        }
    }

    private fun recordStringsFromShallowObject(obj: Any, isCoolapk: Boolean): List<String> {
        var staticUrl: String? = null
        var dynamicUrl: String? = null
        val collectedUrls = ArrayList<String>(4)
        var cur: Class<*>? = obj.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 3) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val v = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                when (v) {
                    is String -> {
                        if (isCoolapk) {
                            if (isCoolapkLivePicStaticUrl(v)) staticUrl = v
                            else if (isLikelyLivePhotoVideoUrl(v)) dynamicUrl = v
                        } else {
                            collectedUrls.addAll(recordVideoSourceOrJson(v))
                        }
                    }
                    is Uri -> {
                        val s = v.toString()
                        recordVideoSource(s)
                        if (isLikelyLivePhotoVideoUrl(s)) collectedUrls += s
                    }
                    is Array<*> -> v.take(6).forEach { if (it is String) collectedUrls.addAll(recordVideoSourceOrJson(it)) }
                    is Iterable<*> -> v.take(6).forEach { if (it is String) collectedUrls.addAll(recordVideoSourceOrJson(it)) }
                }
            }
            cur = cur.superclass
            steps++
        }
        if (isCoolapk) {
            recordCoolapkUrlPairOrSingle(staticUrl, dynamicUrl)
            if (dynamicUrl != null) collectedUrls += dynamicUrl
        }
        return collectedUrls
    }

    internal fun isLocalLivePhotoCachePath(raw: String): Boolean {
        val lower = raw.lowercase(Locale.ROOT)
        if (!lower.startsWith("/") && !lower.startsWith("file://")) return false
        if (lower.contains("/hh_lp_") || lower.contains("/hh_exo_")) return false
        val name = raw.substringAfterLast('/')
        return isVideoCacheFileName(name) ||
            lower.contains("/live_photo") ||
            lower.contains("/livephoto") ||
            lower.contains("/preload/") ||
            lower.contains("/video") ||
            lower.contains("/sns/") ||
            lower.contains("snslp") ||
            lower.contains("sns_lp") ||
            lower.contains("sns_tmp") ||
            lower.contains("sight_") ||
            lower.contains("_lp")
    }

    internal fun recordXhsPlayerUrls(owner: Any?, rawUrls: List<String>, clearIfEmpty: Boolean = false) {
        if (owner == null) return
        val trimmed = rawUrls.asSequence().map { it.trim() }.filter { it.length >= 6 }.toList()
        val httpUrls = trimmed
            .asSequence()
            .filter {
                (it.startsWith("http://") || it.startsWith("https://")) &&
                    isLikelyLivePhotoVideoUrl(it) &&
                    classifyCodecHint(it) != CodecHint.UNPLAYABLE
            }
            .distinct()
            .sortedBy { codecDownloadRank(classifyCodecHint(it)) }
            .take(6)
            .toList()
        val localPaths = trimmed
            .asSequence()
            .filter { isLocalLivePhotoCachePath(it) }
            .distinct()
            .take(2)
            .toList()

        synchronized(xhsPlayerUrlsLock) {
            when {
                httpUrls.isNotEmpty() -> {
                    // New slide HTTP URLs cleanly replace any previous slide's bound sources.
                    xhsPlayerUrls[owner] = (localPaths + httpUrls).distinct().take(6)
                }
                localPaths.isNotEmpty() -> {
                    // Follow-up `_setDataSource("/sdcard/.../stream_...")` enriches existing HTTP URLs
                    // without wiping them so HTTPS fallback remains available if the local file is partial.
                    val existingHttp = xhsPlayerUrls[owner]
                        ?.filter { it.startsWith("http://") || it.startsWith("https://") }
                        .orEmpty()
                    xhsPlayerUrls[owner] = (localPaths + existingHttp).distinct().take(6)
                }
                clearIfEmpty -> {
                    // Only clear on explicit null/reset; never wipe on empty shallow scans or local proxy URLs.
                    xhsPlayerUrls.remove(owner)
                }
            }
        }
    }

    private fun addXhsBoundSource(
        raw: String,
        foundFiles: MutableSet<File>,
        foundUrls: MutableSet<CandidateUrl>
    ) {
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            foundUrls += CandidateUrl(raw, classifyCodecHint(raw), priority = 95)
        } else if (isLocalLivePhotoCachePath(raw)) {
            val f = File(raw.removePrefix("file://"))
            if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                foundFiles += f
            }
        }
    }

    internal fun lookupXhsPlayerBoundUrls(playerObj: Any?): List<String> {
        if (playerObj == null) return emptyList()
        synchronized(xhsPlayerUrlsLock) {
            xhsPlayerUrls[playerObj]?.let { if (it.isNotEmpty()) return it }
            if (xhsPlayerUrls.isEmpty()) return emptyList()
        }
        // R8-proof 2-hop field scan to find child RedPlayerCore / RedVideoView / RedVideoData keys in WeakHashMap
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        fun scanFields(obj: Any, depth: Int): List<String> {
            if (depth > 2 || !seen.add(obj)) return emptyList()
            var cur: Class<*>? = obj.javaClass
            var hops = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && !cur.name.startsWith("java.") && hops < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    val unwrapped = when (v) {
                        is Reference<*> -> v.get() ?: continue
                        is AtomicReference<*> -> v.get() ?: continue
                        is Lazy<*> -> if (v.isInitialized()) runCatching { v.value }.getOrNull() ?: continue else continue
                        else -> v
                    }
                    synchronized(xhsPlayerUrlsLock) {
                        xhsPlayerUrls[unwrapped]?.let { if (it.isNotEmpty()) return it }
                    }
                    if (depth < 2 && unwrapped !is String && unwrapped !is Number && unwrapped !is Drawable && unwrapped !is Context) {
                        val sub = scanFields(unwrapped, depth + 1)
                        if (sub.isNotEmpty()) return sub
                    }
                }
                cur = cur.superclass
                hops++
            }
            return emptyList()
        }
        return scanFields(playerObj, 0)
    }

    internal fun isXhsWarmableVideoUrl(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (!isLikelyLivePhotoVideoUrl(url)) return false
        if (classifyCodecHint(url) == CodecHint.UNPLAYABLE) return false
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("xhscdn.com/stream") ||
            (lower.contains("xhscdn.com") && lower.contains("sns-video"))
    }

    private fun isVideoCachedInMemory(cacheKey: String): Boolean =
        synchronized(downloadCacheLock) { downloadedVideoCache[cacheKey] != null }

    /**
     * Ultra-lightweight single-active-note background pre-fetch for XHS Live Photos.
     * Single-threaded, latest-only debounced (newer URL cancels/skips older queued URL),
     * capped at 2.5 MB, ZERO temp files, ZERO dir walks, ZERO MMR/MediaExtractor IPC.
     */
    internal fun enqueueXhsPrefetchIfEligible(rawUrl: String?) {
        val url = rawUrl?.trim() ?: return
        if (!isXhsWarmableVideoUrl(url)) return
        val cacheKey = canonicalMediaCacheKey(PKG_XIAOHONGSHU, url)
        if (isVideoCachedInMemory(cacheKey) || inFlightDownloads.containsKey(cacheKey)) return
        val skipped = synchronized(xhsPrefetchSkipLock) { xhsPrefetchSkipKeys.containsKey(cacheKey) }
        if (skipped) return
        // Latest-only debounce: overwriting atomically skips any stale queued URL.
        pendingXhsPrefetchUrl.set(url)
        if (!xhsPrefetchRunning.compareAndSet(false, true)) return
        runCatching {
            xhsPrefetchExecutor.execute {
                try {
                    while (true) {
                        val targetUrl = pendingXhsPrefetchUrl.getAndSet(null) ?: break
                        val key = canonicalMediaCacheKey(PKG_XIAOHONGSHU, targetUrl)
                        if (isVideoCachedInMemory(key) || inFlightDownloads.containsKey(key)) continue
                        val alreadySkipped = synchronized(xhsPrefetchSkipLock) { xhsPrefetchSkipKeys.containsKey(key) }
                        if (alreadySkipped) continue
                        val downloaded = httpGetMp4Bytes(
                            url = targetUrl,
                            referer = null,
                            isCancelled = { pendingXhsPrefetchUrl.get() != null },
                            maxBytes = XHS_PREFETCH_MAX_BYTES
                        )
                        if (downloaded == null) {
                            // Don't poison skip list on cancellation (user just swiped to next slide)
                            if (pendingXhsPrefetchUrl.get() == null) {
                                synchronized(xhsPrefetchSkipLock) {
                                    while (xhsPrefetchSkipKeys.size >= 16) {
                                        val eldest = xhsPrefetchSkipKeys.entries.iterator().next().key
                                        xhsPrefetchSkipKeys.remove(eldest)
                                    }
                                    xhsPrefetchSkipKeys[key] = true
                                }
                            }
                            continue
                        }
                        val inspection = MotionPhotoMuxer.inspectMp4(downloaded)
                        if (!inspection.isPlayableMotionPhotoMp4) {
                            synchronized(xhsPrefetchSkipLock) {
                                while (xhsPrefetchSkipKeys.size >= 16) {
                                    val eldest = xhsPrefetchSkipKeys.entries.iterator().next().key
                                    xhsPrefetchSkipKeys.remove(eldest)
                                }
                                xhsPrefetchSkipKeys[key] = true
                            }
                            continue
                        }
                        val trimmed = if (inspection.validByteLength in 16L until downloaded.size.toLong()) {
                            downloaded.copyOf(inspection.validByteLength.toInt())
                        } else {
                            downloaded
                        }
                        val meta = validateInspectionMetadataInMemory(inspection, 0, 0)
                        if (meta == null && inspection.durationMs > 0L) {
                            synchronized(xhsPrefetchSkipLock) {
                                while (xhsPrefetchSkipKeys.size >= 16) {
                                    val eldest = xhsPrefetchSkipKeys.entries.iterator().next().key
                                    xhsPrefetchSkipKeys.remove(eldest)
                                }
                                xhsPrefetchSkipKeys[key] = true
                            }
                            continue
                        }
                        synchronized(downloadCacheLock) {
                            downloadedVideoCache[key] = trimmed
                            if (meta != null) {
                                while (validatedDownloadMeta.size >= 32) {
                                    val eldest = validatedDownloadMeta.entries.iterator().next().key
                                    validatedDownloadMeta.remove(eldest)
                                }
                                validatedDownloadMeta[key] = meta
                            }
                        }
                    }
                } finally {
                    xhsPrefetchRunning.set(false)
                    // Close race where a new URL arrived right between getAndSet(null) and set(false)
                    val retryUrl = pendingXhsPrefetchUrl.getAndSet(null)
                    if (retryUrl != null) {
                        enqueueXhsPrefetchIfEligible(retryUrl)
                    }
                }
            }
        }.onFailure {
            xhsPrefetchRunning.set(false)
        }
    }

    /**
     * Records lightweight video URL metadata from player hooks.
     * Intentionally performs ZERO disk scans and ZERO Stagefright IPC.
     * For XHS Live Photos (`xhsOwner != null`), enqueues a single-threaded debounced
     * <= 2.5 MB RAM-only prefetch for the active note URL.
     */
    private fun recordVideoSourceOrJson(raw: String?, xhsOwner: Any? = null): List<String> {
        val value = raw?.trim() ?: return emptyList()
        if (value.length < 6) return emptyList()
        val matchedUrls = ArrayList<String>(4)
        if (value.startsWith("{") || value.startsWith("[") || value.contains("\"http")) {
            if (!value.contains("http")) return emptyList()
            val urls = extractUrlsFromText(value)
            for (u in urls.take(12)) {
                if (isLikelyLivePhotoVideoUrl(u)) {
                    val codec = classifyCodecHint(u)
                    val vid = extractDouyinVideoId(u).orEmpty()
                    recordVideoSource(u, videoId = vid, codecHint = codec)
                    if (vid.isNotEmpty() && codec != CodecHint.UNPLAYABLE) {
                        registerDouyinPlayableUrl(vid, u, preferFront = codec != CodecHint.UNKNOWN)
                    }
                    if (codec != CodecHint.UNPLAYABLE) {
                        matchedUrls += u
                    }
                }
            }
            if (xhsOwner != null) {
                recordXhsPlayerUrls(xhsOwner, matchedUrls)
                matchedUrls.sortedBy { codecDownloadRank(classifyCodecHint(it)) }
                    .firstOrNull { isXhsWarmableVideoUrl(it) }
                    ?.let { enqueueXhsPrefetchIfEligible(it) }
            }
        } else {
            recordVideoSource(value)
            if ((isLikelyLivePhotoVideoUrl(value) && classifyCodecHint(value) != CodecHint.UNPLAYABLE) ||
                isLocalLivePhotoCachePath(value)
            ) {
                matchedUrls += value
            }
            if (xhsOwner != null && matchedUrls.isNotEmpty()) {
                recordXhsPlayerUrls(xhsOwner, matchedUrls, clearIfEmpty = false)
                matchedUrls.firstOrNull { isXhsWarmableVideoUrl(it) }
                    ?.let { enqueueXhsPrefetchIfEligible(it) }
            }
        }
        return matchedUrls
    }

    private fun recordVideoSource(
        raw: String?,
        cacheKey: String = "",
        videoId: String = "",
        codecHint: CodecHint = CodecHint.UNKNOWN
    ) {
        val value = raw?.trim()?.takeIf { it.length >= 6 && it.length < 2048 } ?: return
        val lower = value.lowercase(Locale.ROOT)
        // Ignore our own temporary validation files
        if (lower.contains("/hh_lp_") || lower.contains("/hh_exo_")) return
        val isLocal = lower.startsWith("file://") || lower.startsWith("/")
        val isHttp = lower.startsWith("http://") || lower.startsWith("https://")
        if (!isLocal && !isHttp) return
        if (isHttp && !isLikelyLivePhotoVideoUrl(value)) return
        if (isLocal && !isVideoCacheFileName(value.substringAfterLast('/')) &&
            !lower.contains("/video") &&
            !lower.contains("/live") &&
            !lower.contains("/preload") &&
            !lower.contains("/cachev2") &&
            !lower.contains("/sns/") &&
            !lower.contains("snslp") &&
            !lower.contains("sns_lp") &&
            !lower.contains("sns_tmp") &&
            !lower.contains("sight_") &&
            !lower.contains("_lp")
        ) {
            return
        }
        val effectiveCodec = if (codecHint != CodecHint.UNKNOWN) codecHint else classifyCodecHint("$value $cacheKey")
        val effectiveVid = videoId.ifEmpty {
            extractDouyinVideoId(cacheKey) ?: extractDouyinVideoId(value).orEmpty()
        }
        if (isHttp && lower.contains("coolapk") && lower.contains("livepic") &&
            (lower.substringBefore('?').endsWith(".mp4") || lower.substringBefore('?').endsWith(".mov"))
        ) {
            val derivedStat = value.substringBefore('?').substringBefore('#').dropLast(4)
            if (isCoolapkLivePicStaticUrl(derivedStat)) {
                val normKey = normalizeCoolapkLivePicKey(derivedStat)
                synchronized(coolapkMapLock) {
                    while (coolapkStaticToDynamic.size >= MAX_COOLAPK_URL_MAP) {
                        val eldest = coolapkStaticToDynamic.entries.iterator().next().key
                        coolapkStaticToDynamic.remove(eldest)
                    }
                    coolapkStaticToDynamic[derivedStat] = value
                    if (normKey != null) coolapkStaticToDynamic[normKey] = value
                }
            }
        }
        val now = safeUptimeMillis()
        synchronized(recentSourcesLock) {
            pruneRecentLocked(now)
            recentVideoSources.removeAll { it.pathOrUrl == value }
            recentVideoSources.addLast(
                RecordedVideoSource(
                    pathOrUrl = value,
                    cacheKey = cacheKey,
                    videoId = effectiveVid,
                    codecHint = effectiveCodec,
                    timestampMs = now
                )
            )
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

    private val pagerOrListClassCache = ConcurrentHashMap<String, Boolean>(64)

    internal fun isPagerOrListClass(clazz: Class<*>): Boolean {
        val key = clazz.name
        pagerOrListClassCache[key]?.let { return it }
        var isContainer = false
        var cur: Class<*>? = clazz
        var hops = 0
        while (cur != null &&
            cur != Any::class.java &&
            cur != View::class.java &&
            cur != ViewGroup::class.java &&
            hops < 8
        ) {
            val name = cur.name
            if (name.contains("ViewPager", ignoreCase = true) ||
                name.contains("RecyclerView", ignoreCase = true) ||
                name.contains("ListView", ignoreCase = true) ||
                name.contains("GridView", ignoreCase = true)
            ) {
                isContainer = true
                break
            }
            cur = cur.superclass
            hops++
        }
        if (pagerOrListClassCache.size >= 512) pagerOrListClassCache.clear()
        pagerOrListClassCache[key] = isContainer
        return isContainer
    }

    private fun isPagerOrListContainer(view: View): Boolean = isPagerOrListClass(view.javaClass)

    internal fun buildDouyinLivePhotoCacheKey(
        vids: Collection<String>,
        ownCoverTokens: Collection<String>
    ): String {
        val cleanVids = vids.asSequence()
            .map { it.trim() }
            .filter { it.length >= 6 }
            .distinct()
            .sorted()
            .toList()
        val cleanTokens = ownCoverTokens.asSequence()
            .map { it.trim() }
            .filter { it.length >= 12 }
            .distinct()
            .sorted()
            .toList()
        val vidPart = cleanVids.joinToString(",")
        val covPart = cleanTokens.joinToString(",")
        return when {
            vidPart.isNotEmpty() && covPart.isNotEmpty() -> "dy:$vidPart|cov:$covPart"
            vidPart.isNotEmpty() -> "dy:$vidPart"
            covPart.isNotEmpty() -> "dy:cov:$covPart"
            else -> ""
        }
    }

    internal fun shouldAllowDouyinGlobalSafeFallback(
        evidence: Boolean,
        isDouyinComment: Boolean,
        isSmallDouyinView: Boolean,
        douyinExactBound: Boolean,
        hasOwnCoverTokens: Boolean,
        hasActivePlayerSurface: Boolean,
        hasSiblingCoverTokens: Boolean = false,
        hasDouyinHookData: Boolean = false
    ): Boolean {
        if (!evidence || isDouyinComment || isSmallDouyinView || douyinExactBound) return false
        // If the touched view or a visible sibling cover on this slide has its own Fresco URI
        // and neither cover-token hooks, slide/adapter ImageUrlStruct scan, nor active
        // TTVideoEngine surface binding matched it, NEVER fall back to global recent videos/MDLs!
        if (hasOwnCoverTokens || hasSiblingCoverTokens) return false
        // When Douyin runtime hooks are already populated, an unbound player surface without
        // surface binding or slide struct match is a recycled/background ViewPager player.
        if (hasDouyinHookData) return false
        return hasActivePlayerSurface
    }

    private fun lookupCachedLivePhotoResult(pkg: String, key: String): LivePhotoResult? {
        if (key.isBlank() || key.length < 6) return null
        val now = safeUptimeMillis()
        return synchronized(recentResultLock) {
            val prev = lastLivePhotoResultRef?.get()
            if (prev != null && prev.pkg == pkg && prev.sourceKey == key &&
                now - prev.timestampMs <= RESULT_CACHE_TTL_MS
            ) {
                prev.result
            } else {
                null
            }
        }
    }

    private fun storeCachedLivePhotoResult(pkg: String, key: String, result: LivePhotoResult) {
        if (key.isBlank() || key.length < 6) return
        synchronized(recentResultLock) {
            lastLivePhotoResultRef = SoftReference(
                CachedLivePhotoResult(pkg, key, safeUptimeMillis(), result)
            )
        }
    }

    internal fun isAnimatedGifDrawableClassName(className: String): Boolean {
        val simple = className.substringAfterLast('.')
        return simple == "GifDrawable" ||
            simple == "AnimatedImageDrawable" ||
            simple == "MovieDrawable" ||
            simple == "AnimatedDrawable2" ||
            className.contains("GifDrawable") ||
            className.contains("MovieDrawable") ||
            className.contains("AnimatedDrawable2") ||
            className == "android.graphics.drawable.AnimatedImageDrawable"
    }

    internal fun isGifUrlOrPath(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.length < 4) return false
        val path = trimmed.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return path.endsWith(".gif")
    }

    internal fun collectFrescoChildDrawables(drawable: Any): List<Drawable> {
        val out = ArrayList<Drawable>(4)
        val cls = drawable.javaClass

        fun invokeNoArg(methodName: String): Any? {
            var cur: Class<*>? = cls
            while (cur != null && cur != Any::class.java) {
                val m = runCatching { cur.getDeclaredMethod(methodName) }.getOrNull()
                if (m != null) {
                    return runCatching {
                        m.isAccessible = true
                        m.invoke(drawable)
                    }.getOrNull()
                }
                cur = cur.superclass
            }
            return null
        }

        fun invokeIntArg(methodName: String, index: Int): Any? {
            var cur: Class<*>? = cls
            while (cur != null && cur != Any::class.java) {
                val m = runCatching { cur.getDeclaredMethod(methodName, Int::class.javaPrimitiveType) }.getOrNull()
                if (m != null) {
                    return runCatching {
                        m.isAccessible = true
                        m.invoke(drawable, index)
                    }.getOrNull()
                }
                cur = cur.superclass
            }
            return null
        }

        fun readField(fieldName: String): Any? {
            var cur: Class<*>? = cls
            while (cur != null && cur != Any::class.java) {
                val f = runCatching { cur.getDeclaredField(fieldName) }.getOrNull()
                if (f != null) {
                    return runCatching {
                        f.isAccessible = true
                        f.get(drawable)
                    }.getOrNull()
                }
                cur = cur.superclass
            }
            return null
        }

        // Fresco ForwardingDrawable / RootDrawable / ScaleTypeDrawable / OrientedDrawable
        (invokeNoArg("getCurrent") as? Drawable)?.let { out += it }
        (invokeNoArg("getDrawable") as? Drawable)?.let { if (it !in out) out += it }
        (readField("mCurrentDrawable") as? Drawable)?.let { if (it !in out) out += it }

        // Fresco ArrayDrawable / FadeDrawable (layer index 2 is typically the actual image in Drawee hierarchies)
        val layerCount = (invokeNoArg("getNumberOfLayers") as? Int) ?: 0
        if (layerCount > 0) {
            val capped = min(layerCount, 8)
            if (capped > 2) {
                (invokeIntArg("getDrawable", 2) as? Drawable)?.let { if (it !in out) out += it }
            }
            for (i in 0 until capped) {
                if (i == 2) continue
                (invokeIntArg("getDrawable", i) as? Drawable)?.let { if (it !in out) out += it }
            }
        } else {
            val layers = readField("mLayers") as? Array<*>
            if (layers != null && layers.isNotEmpty()) {
                val capped = min(layers.size, 8)
                if (capped > 2) {
                    (layers[2] as? Drawable)?.let { if (it !in out) out += it }
                }
                for (i in 0 until capped) {
                    if (i == 2) continue
                    (layers[i] as? Drawable)?.let { if (it !in out) out += it }
                }
            }
        }
        return out
    }

    internal fun isConfirmedAnimatedGifDrawable(
        drawable: Drawable?,
        depth: Int = 0,
        visited: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
    ): Boolean {
        if (drawable == null || depth > 6 || !visited.add(drawable)) return false
        if (isAnimatedGifDrawableClassName(drawable.javaClass.name)) return true
        return when (drawable) {
            is DrawableWrapper -> isConfirmedAnimatedGifDrawable(drawable.drawable, depth + 1, visited)
            is DrawableContainer -> isConfirmedAnimatedGifDrawable(drawable.current, depth + 1, visited)
            is LayerDrawable -> {
                val count = min(drawable.numberOfLayers, 6)
                (0 until count).any { isConfirmedAnimatedGifDrawable(drawable.getDrawable(it), depth + 1, visited) }
            }
            else -> collectFrescoChildDrawables(drawable).any {
                isConfirmedAnimatedGifDrawable(it, depth + 1, visited)
            }
        }
    }

    private fun isConfirmedAnimatedGifView(view: View): Boolean {
        if (isAnimatedGifDrawableClassName(view.javaClass.name)) return true
        if (view is ImageView && isConfirmedAnimatedGifDrawable(view.drawable)) return true
        if (runCatching { AnimatedMediaExtractor.isConfirmedAnimatedDrawable(view) }.getOrDefault(false)) return true
        return false
    }

    private fun hasDirectGifUriOnView(view: View, pkg: String): Boolean {
        val strings = ArrayList<String>(6)
        view.tag?.let { tag ->
            when (tag) {
                is String -> strings += tag
                is Uri -> strings += tag.toString()
            }
        }
        for (tag in collectKeyedTags(view)) {
            when (tag) {
                is String -> strings += tag
                is Uri -> strings += tag.toString()
            }
        }
        if (pkg == PKG_DOUYIN || pkg == PKG_DOUYIN_LITE) {
            strings.addAll(extractFrescoSourceUrisFast(view))
        }
        val hasGif = strings.any { isGifUrlOrPath(it) }
        if (!hasGif) return false
        if (pkg == PKG_COOLAPK) {
            return strings.none { isCoolapkLivePicStaticUrl(it) }
        }
        return true
    }

    internal fun hasCoolapkDistinctNonLiveImageMeta(
        isConfirmedAnimatedGif: Boolean,
        tagStrings: Iterable<String>
    ): Boolean {
        if (isConfirmedAnimatedGif) return true
        var hasOwnLivePic = false
        var hasOwnNonLiveImage = false
        for (s in tagStrings) {
            val lower = s.lowercase(Locale.ROOT)
            if (isCoolapkLivePicStaticUrl(s) || lower.contains("-livepic")) {
                hasOwnLivePic = true
            } else if (lower.startsWith("http://") || lower.startsWith("https://")) {
                val path = lower.substringBefore('?').substringBefore('#')
                if (path.endsWith(".gif") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                    path.endsWith(".png") || path.endsWith(".webp") || path.endsWith(".heic")
                ) {
                    hasOwnNonLiveImage = true
                }
            }
        }
        return hasOwnNonLiveImage && !hasOwnLivePic
    }

    internal fun hasCoolapkDistinctNonLiveImageOnView(view: View): Boolean {
        val isGif = isConfirmedAnimatedGifView(view)
        val tagStrings = ArrayList<String>(8)
        view.tag?.let { tag ->
            when (tag) {
                is String -> tagStrings += tag
                is Uri -> runCatching { tag.toString() }.getOrNull()?.let { tagStrings += it }
            }
        }
        for (tag in collectKeyedTags(view)) {
            when (tag) {
                is String -> tagStrings += tag
                is Uri -> runCatching { tag.toString() }.getOrNull()?.let { tagStrings += it }
            }
        }
        return hasCoolapkDistinctNonLiveImageMeta(isGif, tagStrings)
    }

    internal fun resolveDouyinSurfaceBinding(
        douyinExactBound: Boolean,
        surfaceCandidates: List<Any>,
        lookupSurface: (Any) -> RecordedDouyinPlayer? = { lookupDouyinPlayerBySurface(it) },
        lookupEngine: (Any) -> RecordedDouyinPlayer? = { lookupDouyinPlayerByEngine(it) }
    ): RecordedDouyinPlayer? {
        if (douyinExactBound) return null
        for (candidate in surfaceCandidates) {
            val hit = lookupSurface(candidate) ?: lookupEngine(candidate)
            if (hit != null) return hit
        }
        return null
    }

    private fun collectDouyinVisibleSiblingSurfaces(target: View, out: MutableList<View>) {
        val targetRect = Rect()
        if (!target.getGlobalVisibleRect(targetRect) || targetRect.isEmpty) return
        val targetArea = targetRect.width().toLong() * targetRect.height().toLong()
        if (targetArea <= 0L) return
        val seen = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        seen += target

        fun search(node: View, depth: Int) {
            if (depth > 2 || !seen.add(node)) return
            if (depth > 0 && isPagerOrListContainer(node)) return
            val isVisible = node.visibility == View.VISIBLE && node.alpha > 0.05f
            if (isVisible &&
                (node is TextureView || node is SurfaceView || isPlayerLikeView(node)) &&
                node.width >= 64 && node.height >= 64
            ) {
                val nr = Rect()
                if (node.getGlobalVisibleRect(nr) && !nr.isEmpty) {
                    val ix = max(0, min(targetRect.right, nr.right) - max(targetRect.left, nr.left))
                    val iy = max(0, min(targetRect.bottom, nr.bottom) - max(targetRect.top, nr.top))
                    val interArea = ix.toLong() * iy.toLong()
                    if (interArea * 100L >= targetArea * 30L && node !in out) {
                        out += node
                    }
                }
            }
            if (node is ViewGroup && depth < 2) {
                val count = min(node.childCount, 24)
                for (i in 0 until count) {
                    val child = node.getChildAt(i) ?: continue
                    search(child, depth + 1)
                }
            }
        }

        var cur: ViewGroup? = target.parent as? ViewGroup
        var prev: View = target
        var up = 0
        while (cur != null && up < 3) {
            if (isPagerOrListContainer(cur)) break
            val count = min(cur.childCount, 24)
            for (i in 0 until count) {
                val child = cur.getChildAt(i) ?: continue
                if (child === prev || child === target) continue
                search(child, 0)
            }
            prev = cur
            cur = cur.parent as? ViewGroup
            up++
        }
    }

    private fun isBloatScanClassName(clsName: String): Boolean =
        clsName.startsWith("java.lang.") ||
            clsName.startsWith("java.util.concurrent.") ||
            clsName.startsWith("kotlin.coroutines.") ||
            clsName.startsWith("kotlinx.coroutines.") ||
            clsName.startsWith("okhttp3.") ||
            clsName.startsWith("androidx.lifecycle.") ||
            clsName.startsWith("android.graphics.") ||
            clsName.startsWith("android.content.") ||
            clsName.startsWith("android.os.")

    private fun extractRecyclerViewHolder(view: View?): Any? {
        val lp = view?.layoutParams ?: return null
        val direct = XposedReflect.getObjectFieldOrNull(lp, "mViewHolder")
        if (direct != null) return direct
        var cur: Class<*>? = lp.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.view.") && steps < 3) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                if (field.type.name.contains("ViewHolder")) {
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(lp)
                    }.getOrNull()
                    if (v != null) return v
                }
            }
            cur = cur.superclass
            steps++
        }
        return null
    }

    private fun extractContainerAdapter(container: View?): Any? {
        if (container == null) return null
        XposedReflect.callMethodOrNull(container, "getAdapter")?.let { return it }
        for (fname in listOf("mAdapter", "adapter")) {
            XposedReflect.getObjectFieldOrNull(container, fname)?.let { return it }
        }
        return null
    }

    internal fun isCoolapkCommentIdentifier(name: String): Boolean {
        if (name.isBlank()) return false
        val lower = name.lowercase(Locale.ROOT)
        return lower.contains("reply") ||
            lower.contains("comment") ||
            lower.contains("feed_reply") ||
            lower.contains("sub_reply") ||
            lower.contains("reply_list")
    }

    private fun isCoolapkCommentContext(view: View, activity: Activity?): Boolean {
        if (isCoolapkCommentIdentifier(activity?.javaClass?.name.orEmpty())) return true
        var cur: View? = view
        var up = 0
        while (cur != null && up < 16) {
            if (isCoolapkCommentIdentifier(cur.javaClass.name)) return true
            if (cur.id != View.NO_ID) {
                val entry = runCatching { cur.resources?.getResourceEntryName(cur.id) }.getOrNull()
                if (!entry.isNullOrBlank() && isCoolapkCommentIdentifier(entry)) return true
            }
            cur = cur.parent as? View
            up++
        }
        return false
    }

    private fun isCoolapkOwnImageUrlCandidate(s: String): Boolean {
        if (s.length < 12 || s.length > 2048) return false
        val lower = s.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (isCoolapkLivePicStaticUrl(s)) return true
        val path = lower.substringBefore('?').substringBefore('#')
        return path.endsWith(".gif") ||
            path.endsWith(".jpg") ||
            path.endsWith(".jpeg") ||
            path.endsWith(".png") ||
            path.endsWith(".webp") ||
            path.endsWith(".heic")
    }

    internal fun extractCoolapkOwnImageUrls(
        view: View,
        maxVisited: Int = 64
    ): List<String> {
        val out = ArrayList<String>(6)
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun addUrl(raw: String) {
            val trimmed = raw.trim()
            if (isCoolapkOwnImageUrlCandidate(trimmed) && trimmed !in out) {
                out += trimmed
            }
        }

        fun walk(raw: Any?, depth: Int, skipListModels: Boolean) {
            if (raw == null || depth > 4 || visited.size >= maxVisited || out.size >= 8) return
            val obj = when (raw) {
                is Reference<*> -> raw.get() ?: return
                is AtomicReference<*> -> raw.get() ?: return
                is Lazy<*> -> if (raw.isInitialized()) runCatching { raw.value }.getOrNull() ?: return else return
                else -> raw
            }
            if (!visited.add(obj)) return
            when (obj) {
                is String -> {
                    addUrl(obj)
                    return
                }
                is Uri -> {
                    runCatching { obj.toString() }.getOrNull()?.let { addUrl(it) }
                    return
                }
                is Number, is Boolean, is File, is Drawable, is Context -> return
                is View -> {
                    if (depth > 0) return
                }
                is Collection<*> -> {
                    // Skip list collections of URLs when inspecting view tags (avoids Feed.picArr leakage)
                    if (skipListModels && obj.size > 1) return
                    for (item in obj.take(4)) {
                        walk(item, depth + 1, skipListModels)
                        if (visited.size >= maxVisited || out.size >= 8) return
                    }
                    return
                }
                is Array<*> -> return
            }
            val cn = obj.javaClass.name
            if (isBloatScanClassName(cn)) return
            if (depth > 0 && cn.startsWith("android.view.")) return
            val lowerCn = cn.lowercase(Locale.ROOT)
            // Never descend into Feed / FeedReply / Entity list models from a view's own URL probe
            if (lowerCn.contains("feedreply") ||
                lowerCn.endsWith(".feed") ||
                lowerCn.endsWith(".entity") ||
                lowerCn.contains("model.feed")
            ) {
                return
            }

            // Explicit fast-paths for Coil 3 ImageRequest.data and Glide SingleRequest.model
            for (fname in listOf("data", "model", "mSourceUri", "sourceUri", "currentRequest", "request")) {
                val fv = XposedReflect.getObjectFieldOrNull(obj, fname) ?: continue
                when (fv) {
                    is String -> addUrl(fv)
                    is Uri -> runCatching { fv.toString() }.getOrNull()?.let { addUrl(it) }
                    else -> if (!isBloatScanClassName(fv.javaClass.name)) {
                        walk(fv, depth + 1, skipListModels = true)
                    }
                }
            }
            if (out.isNotEmpty() || depth >= 4) return

            var cur: Class<*>? = obj.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.view.") && steps < 3) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val fn = field.name
                    if (fn == "picArr" || fn == "replyRows" || fn == "entities" || fn == "mBackground" || fn == "mForeground") {
                        continue
                    }
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    walk(v, depth + 1, skipListModels = true)
                    if (visited.size >= maxVisited || out.size >= 8) return
                }
                cur = cur.superclass
                steps++
            }
        }

        view.tag?.let { walk(it, 0, skipListModels = true) }
        for (tag in collectKeyedTags(view)) {
            walk(tag, 0, skipListModels = true)
            if (out.size >= 8) break
        }
        if (out.isEmpty()) {
            walk(view, 0, skipListModels = true)
        }
        return out
    }

    internal data class SlideImageUrlMatch(
        val vids: Set<String>,
        val playableUrls: List<Pair<String, CodecHint>>,
        val coverTokens: Set<String>,
        val exactTokenMatch: Boolean
    )

    internal fun findDouyinImageUrlStructInObject(
        roots: List<Any>,
        ownCoverTokens: Set<String>,
        maxVisited: Int = 96,
        requireExactToken: Boolean = false
    ): SlideImageUrlMatch? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val exactVids = LinkedHashSet<String>(4)
        val exactPlayable = ArrayList<Pair<String, CodecHint>>(8)
        val exactTokens = LinkedHashSet<String>(6)
        var singleFallback: SlideImageUrlMatch? = null
        var liveStructCount = 0

        fun handleStruct(obj: Any) {
            val vidObj = XposedReflect.getObjectFieldOrNull(obj, "video") ?: return
            val coverTokens = extractDouyinImageUrlStructCoverTokens(obj)
            val vids = LinkedHashSet<String>(4)
            val playable = ArrayList<Pair<String, CodecHint>>(8)
            extractFromDouyinVideoObject(vidObj, vids, playable)
            if (vids.isEmpty() && playable.isEmpty()) return
            // Always populate global cover->vid map for future fast-path hits
            recordDouyinImageUrlStruct(obj, vidObj)
            liveStructCount++
            if (ownCoverTokens.isNotEmpty() && coverTokens.any { it in ownCoverTokens }) {
                exactVids.addAll(vids)
                exactPlayable.addAll(playable)
                exactTokens.addAll(coverTokens)
            } else if (singleFallback == null) {
                singleFallback = SlideImageUrlMatch(
                    vids = vids.toSet(),
                    playableUrls = playable.distinctBy { it.first }.sortedBy { codecDownloadRank(it.second) },
                    coverTokens = coverTokens,
                    exactTokenMatch = false
                )
            }
        }

        fun walk(raw: Any?, depth: Int) {
            if (raw == null || depth > 5 || visited.size >= maxVisited) return
            val obj = when (raw) {
                is Reference<*> -> raw.get() ?: return
                is AtomicReference<*> -> raw.get() ?: return
                is Lazy<*> -> if (raw.isInitialized()) runCatching { raw.value }.getOrNull() ?: return else return
                else -> raw
            }
            if (!visited.add(obj)) return
            when (obj) {
                is String, is Number, is Boolean, is Uri, is File, is Drawable, is Context -> return
                is Array<*> -> {
                    for (i in 0 until min(obj.size, 24)) {
                        walk(obj[i], depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
                is SparseArray<*> -> {
                    for (i in 0 until min(obj.size(), 20)) {
                        walk(obj.valueAt(i), depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
                is Map<*, *> -> {
                    for (v in obj.values.take(20)) {
                        walk(v, depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
                is Iterable<*> -> {
                    for (item in obj.take(24)) {
                        walk(item, depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
            }
            val cn = obj.javaClass.name
            if (cn.endsWith("ImageUrlStruct")) {
                handleStruct(obj)
                return
            }
            if (isBloatScanClassName(cn)) {
                return
            }
            if (depth > 0 && cn.startsWith("android.view.")) return
            if (depth > 0 && isPagerOrListClass(obj.javaClass)) return

            var cur: Class<*>? = obj.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.view.") && steps < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    walk(v, depth + 1)
                    if (visited.size >= maxVisited) return
                }
                cur = cur.superclass
                steps++
            }
        }

        for (r in roots) {
            walk(r, 0)
            if (exactVids.isNotEmpty() || exactPlayable.isNotEmpty()) break
        }
        if (exactVids.isNotEmpty() || exactPlayable.isNotEmpty()) {
            return SlideImageUrlMatch(
                vids = exactVids,
                playableUrls = exactPlayable.distinctBy { it.first }.sortedBy { codecDownloadRank(it.second) },
                coverTokens = exactTokens,
                exactTokenMatch = true
            )
        }
        if (requireExactToken) return null
        // Only accept fallback when there is unambiguously 1 live ImageUrlStruct inside the slide
        // and the touched view had no distinct own cover tokens.
        return if (ownCoverTokens.isEmpty() && liveStructCount == 1) singleFallback else null
    }

    internal fun findDouyinCommentLivePhotoInObject(
        roots: List<Any>,
        ownCoverTokens: Set<String>,
        maxVisited: Int = 96,
        requireExactToken: Boolean = false
    ): SlideImageUrlMatch? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val exactVids = LinkedHashSet<String>(4)
        val exactPlayable = ArrayList<Pair<String, CodecHint>>(8)
        val exactTokens = LinkedHashSet<String>(6)
        var singleFallback: SlideImageUrlMatch? = null
        var singleFallbackFromAweme = false
        var liveStructCount = 0

        fun handleCommentStruct(obj: Any) {
            val liveVid = findDouyinCommentLiveVideoField(obj) ?: return
            val vids = LinkedHashSet<String>(4)
            val playable = ArrayList<Pair<String, CodecHint>>(6)
            extractFromDouyinCommentLiveVideoStruct(liveVid, vids, playable)
            if (vids.isEmpty() && playable.isEmpty()) return
            val coverTokens = collectDouyinCommentImageCoverTokens(obj)
            recordDouyinCommentImageStruct(obj, liveVid)
            liveStructCount++
            if (ownCoverTokens.isNotEmpty() && coverTokens.any { it in ownCoverTokens }) {
                exactVids.addAll(vids)
                exactPlayable.addAll(playable)
                exactTokens.addAll(coverTokens)
            } else if (singleFallback == null) {
                singleFallback = SlideImageUrlMatch(
                    vids = vids.toSet(),
                    playableUrls = playable.distinctBy { it.first }
                        .sortedWith(compareBy<Pair<String, CodecHint>> { codecDownloadRank(it.second) }.thenBy { douyinResolutionDownloadRank(it.first) }),
                    coverTokens = coverTokens,
                    exactTokenMatch = false
                )
            }
        }

        fun handleLiveVideoStruct(obj: Any, fromAweme: Boolean = false) {
            val vids = LinkedHashSet<String>(4)
            val playable = ArrayList<Pair<String, CodecHint>>(6)
            extractFromDouyinCommentLiveVideoStruct(obj, vids, playable)
            if (vids.isEmpty() && playable.isEmpty()) return
            liveStructCount++
            if (singleFallback == null) {
                singleFallbackFromAweme = fromAweme
                singleFallback = SlideImageUrlMatch(
                    vids = vids.toSet(),
                    playableUrls = playable.distinctBy { it.first }
                        .sortedWith(compareBy<Pair<String, CodecHint>> { codecDownloadRank(it.second) }.thenBy { douyinResolutionDownloadRank(it.first) }),
                    coverTokens = emptySet(),
                    exactTokenMatch = false
                )
            }
        }

        fun walk(raw: Any?, depth: Int) {
            if (raw == null || depth > 5 || visited.size >= maxVisited) return
            val obj = when (raw) {
                is Reference<*> -> raw.get() ?: return
                is AtomicReference<*> -> raw.get() ?: return
                is Lazy<*> -> if (raw.isInitialized()) runCatching { raw.value }.getOrNull() ?: return else return
                else -> raw
            }
            if (!visited.add(obj)) return
            when (obj) {
                is String, is Number, is Boolean, is Uri, is File, is Drawable, is Context -> return
                is Array<*> -> {
                    for (i in 0 until min(obj.size, 24)) {
                        walk(obj[i], depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
                is SparseArray<*> -> {
                    for (i in 0 until min(obj.size(), 20)) {
                        walk(obj.valueAt(i), depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
                is Map<*, *> -> {
                    for (v in obj.values.take(20)) {
                        walk(v, depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
                is Iterable<*> -> {
                    for (item in obj.take(24)) {
                        walk(item, depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
            }
            val cn = obj.javaClass.name
            if (cn.endsWith("CommentImageStruct")) {
                handleCommentStruct(obj)
                return
            }
            if (cn.endsWith("CommentImageLiveVideoStruct") ||
                cn.endsWith("CommentVideoStruct") ||
                cn.endsWith("LivePhotoStruct")
            ) {
                handleLiveVideoStruct(obj)
                return
            }
            if (cn.endsWith(".Aweme") || cn.endsWith("\$Aweme")) {
                val imgs = XposedReflect.getObjectFieldOrNull(obj, "images") as? Collection<*>
                if (imgs.isNullOrEmpty()) {
                    val video = XposedReflect.getObjectFieldOrNull(obj, "video")
                    if (video != null) {
                        handleLiveVideoStruct(video, fromAweme = true)
                        return
                    }
                }
                if (ownCoverTokens.isNotEmpty()) return
            }
            if (isBloatScanClassName(cn)) {
                return
            }
            if (depth > 0 && cn.startsWith("android.view.")) return
            if (depth > 0 && isPagerOrListClass(obj.javaClass)) return

            var cur: Class<*>? = obj.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.view.") && steps < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    walk(v, depth + 1)
                    if (visited.size >= maxVisited) return
                }
                cur = cur.superclass
                steps++
            }
        }

        for (r in roots) {
            walk(r, 0)
            if (exactVids.isNotEmpty() || exactPlayable.isNotEmpty()) break
        }
        if (exactVids.isNotEmpty() || exactPlayable.isNotEmpty()) {
            return SlideImageUrlMatch(
                vids = exactVids,
                playableUrls = exactPlayable.distinctBy { it.first }
                    .sortedWith(compareBy<Pair<String, CodecHint>> { codecDownloadRank(it.second) }.thenBy { douyinResolutionDownloadRank(it.first) }),
                coverTokens = exactTokens,
                exactTokenMatch = true
            )
        }
        if (requireExactToken) return null
        if (liveStructCount != 1) return null
        val fallback = singleFallback ?: return null
        // When the touched image has its own cover tokens, NEVER accept a mismatched CommentImageStruct
        // (different coverTokens) or an unrelated main-post Aweme.video fallback!
        if (ownCoverTokens.isNotEmpty() && (fallback.coverTokens.isNotEmpty() || singleFallbackFromAweme)) {
            return null
        }
        return fallback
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

        // Early exit: if touchedView itself directly holds a confirmed animated GIF drawable,
        // hand it straight to AnimatedMediaExtractor instead of hijacking into a Live Photo.
        if (isConfirmedAnimatedGifView(view)) {
            return null
        }

        // Ensure dynamic/unpacked ClassLoader hooks are active (e.g. CoolApk, WeChat)
        ensureRuntimeHooks(xposedRef, pkg, view.javaClass.classLoader)
        val activity = unwrapActivity(context)
        appContextRef = appCtx
        if (activity != null) {
            ensureRuntimeHooks(xposedRef, pkg, activity.javaClass.classLoader)
        }

        // CoolApk comment GIF / own-URL early isolation BEFORE any Activity/DB/cache scan
        val isCoolapkComment = pkg == PKG_COOLAPK && isCoolapkCommentContext(view, activity)
        val coolapkOwnUrls = if (pkg == PKG_COOLAPK) extractCoolapkOwnImageUrls(view) else emptyList()
        val ownCoolapkStaticUrls = LinkedHashSet<String>(4)
        if (pkg == PKG_COOLAPK) {
            if (hasDirectGifUriOnView(view, pkg)) return null
            val ownHasLivePic = coolapkOwnUrls.any { isCoolapkLivePicStaticUrl(it) || it.contains("-livepic", ignoreCase = true) }
            val ownHasGif = coolapkOwnUrls.any { isGifUrlOrPath(it) }
            val ownHasNonLiveImg = coolapkOwnUrls.any {
                !isCoolapkLivePicStaticUrl(it) && !it.contains("-livepic", ignoreCase = true)
            }
            if ((ownHasGif && !ownHasLivePic) || (ownHasNonLiveImg && !ownHasLivePic)) {
                return null
            }
            for (u in coolapkOwnUrls) {
                if (isCoolapkLivePicStaticUrl(u)) ownCoolapkStaticUrls += u
            }
        }

        val foundFiles = LinkedHashSet<File>(10)
        val foundUrls = LinkedHashSet<CandidateUrl>(16)
        val viewOwnCoverFiles = LinkedHashSet<File>(4)
        val coverJpegCandidates = LinkedHashSet<File>(8)
        val coolapkStaticUrls = LinkedHashSet<String>(6).apply { addAll(ownCoolapkStaticUrls) }
        val wechatImagePaths = LinkedHashSet<String>(6)
        val discoveredDouyinVids = LinkedHashSet<String>(6)

        val overlappingPlayers = ArrayList<View>(4)
        val siblingCoverImages = ArrayList<View>(4)
        var evidence = hasLivePhotoEvidence(view, pkg, overlappingPlayers, siblingCoverImages)
        if (ownCoolapkStaticUrls.isNotEmpty()) {
            evidence = true
        }

        if (!evidence && hasDirectGifUriOnView(view, pkg)) {
            return null
        }

        // Douyin fast-path: match touchedView's own cover tokens SEPARATELY from siblingCoverImages
        // so a recycled/hidden sibling cover NEVER overrides a non-live static slide!
        val isDouyinPkg = pkg == PKG_DOUYIN || pkg == PKG_DOUYIN_LITE
        val viewDm = view.resources?.displayMetrics
        val isSmallDouyinView = isDouyinPkg && isDouyinSmallView(
            view.width,
            view.height,
            viewDm?.density ?: 0f,
            viewDm?.widthPixels ?: 0,
            viewDm?.heightPixels ?: 0
        )
        val isDouyinComment = isDouyinPkg && isDouyinCommentContext(view, activity)
        var douyinExactBound = false
        var earlyIdentityKey = ""
        val douyinOwnCoverTokens = LinkedHashSet<String>(6)
        var hasDouyinSiblingCoverTokens = false
        var dyFrescoUriCount = 0
        var dySurfHit = false
        var dySlideIusHit = false
        var dyTagCount = 0
        if (isDouyinPkg && !isCancelled()) {
            dyTagCount = collectKeyedTags(view).size
            val frescoUris = extractFrescoSourceUrisFast(view)
            dyFrescoUriCount = frescoUris.size
            for (u in frescoUris) {
                douyinOwnCoverTokens.addAll(extractDouyinCoverTokens(u))
            }
            var bound = lookupDouyinBoundByCoverTokens(douyinOwnCoverTokens)
            val hasConfirmedStickerUri = frescoUris.any { isConfirmedDouyinStickerOrEmojiUri(it) }
            val hasAmbiguousSmallWebp = isSmallDouyinView && frescoUris.any {
                it.lowercase(Locale.ROOT).substringBefore('?').substringBefore('#').endsWith(".webp")
            }
            if (hasConfirmedStickerUri && bound?.isComment != true) {
                return null
            }
            val isTouchedImageWithOwnUri = douyinOwnCoverTokens.isNotEmpty() &&
                (view is ImageView || view.javaClass.name.contains("Drawee"))
            // Only consult siblingCoverImages tokens when touchedView has NO own Fresco URI
            // (e.g. touchedView is a TextureView/player surface rather than an ImageView).
            // In comment context, allow siblingCoverImages ONLY when touchedView is a player/surface
            // (overlappingPlayers / siblingCoverImages are already bounded by >=40% overlap & same item).
            val touchedIsPlayerSurface = view is TextureView || view is SurfaceView || isPlayerLikeView(view)
            val matchedTokens = LinkedHashSet<String>(douyinOwnCoverTokens)
            if (siblingCoverImages.isNotEmpty()) {
                val siblingTokens = LinkedHashSet<String>(6)
                for (cv in siblingCoverImages) {
                    for (u in extractFrescoSourceUrisFast(cv)) {
                        siblingTokens.addAll(extractDouyinCoverTokens(u))
                    }
                }
                hasDouyinSiblingCoverTokens = siblingTokens.isNotEmpty()
                if (bound == null && !isTouchedImageWithOwnUri && (touchedIsPlayerSurface || (!isDouyinComment && !isSmallDouyinView))) {
                    bound = lookupDouyinBoundByCoverTokens(siblingTokens)
                    if (bound != null) {
                        matchedTokens.addAll(siblingTokens)
                    }
                }
            }
            val matchedExactOwnToken = bound != null && douyinOwnCoverTokens.isNotEmpty() && isTouchedImageWithOwnUri
            if (bound != null && (!isDouyinComment || bound.isComment || matchedExactOwnToken)) {
                douyinExactBound = true
                evidence = true
                discoveredDouyinVids.addAll(bound.vids)
                for ((u, hint) in bound.playableUrls) {
                    if (!isAudioOnlyUrl(u)) {
                        foundUrls += CandidateUrl(u, hint, priority = 100)
                    }
                }
                earlyIdentityKey = buildDouyinLivePhotoCacheKey(
                    vids = bound.vids,
                    ownCoverTokens = if (douyinOwnCoverTokens.isNotEmpty()) douyinOwnCoverTokens else matchedTokens
                )
            }
            // Fallback 1b: direct TTVideoEngine <-> Surface / SurfaceTexture / SurfaceHolder binding.
            // In comments, only inspect `view` itself (if player/surface) or vetted non-oversized `overlappingPlayers`
            // (already filtered by `!isPlayerAreaOversizedForTarget` & same container) so background feed never leaks.
            if (!douyinExactBound) {
                val surfaceCandidates = ArrayList<View>(overlappingPlayers.size + 4)
                if (view is TextureView || view is SurfaceView || isPlayerLikeView(view)) {
                    surfaceCandidates += view
                }
                for (p in overlappingPlayers) {
                    if (p !in surfaceCandidates) surfaceCandidates += p
                }
                if (!isDouyinComment && !isSmallDouyinView) {
                    collectDouyinVisibleSiblingSurfaces(view, surfaceCandidates)
                }
                val playerHit = if (surfaceCandidates.isNotEmpty()) {
                    resolveDouyinSurfaceBinding(
                        douyinExactBound = douyinExactBound,
                        surfaceCandidates = surfaceCandidates,
                        lookupSurface = { p ->
                            if (p is TextureView) {
                                runCatching { p.surfaceTexture }.getOrNull()?.let { lookupDouyinPlayerBySurface(it) }
                            } else if (p is SurfaceView) {
                                runCatching { p.holder }.getOrNull()?.let { h ->
                                    lookupDouyinPlayerBySurface(h)
                                        ?: runCatching { h.surface }.getOrNull()?.let { lookupDouyinPlayerBySurface(it) }
                                }
                            } else {
                                null
                            }
                        },
                        lookupEngine = { p -> lookupDouyinPlayerByEngine(p) }
                    )
                } else {
                    null
                }
                if (playerHit != null) {
                    dySurfHit = true
                    douyinExactBound = true
                    evidence = true
                    discoveredDouyinVids.addAll(playerHit.vids)
                    for ((u, hint) in playerHit.playableUrls) {
                        if (!isAudioOnlyUrl(u)) {
                            foundUrls += CandidateUrl(u, hint, priority = 100)
                        }
                    }
                    earlyIdentityKey = buildDouyinLivePhotoCacheKey(playerHit.vids, douyinOwnCoverTokens)
                }
            }
        }

        // XHS fast-path: per-instance WeakHashMap player binding (0-reflection O(1) lookup!)
        if (pkg == PKG_XIAOHONGSHU && !isCancelled()) {
            val xhsBoundUrls = LinkedHashSet<String>(6)
            xhsBoundUrls.addAll(lookupXhsPlayerBoundUrls(view))
            for (player in overlappingPlayers) {
                xhsBoundUrls.addAll(lookupXhsPlayerBoundUrls(player))
            }
            if (xhsBoundUrls.isNotEmpty()) {
                evidence = true
                for (u in xhsBoundUrls) {
                    addXhsBoundSource(u, foundFiles, foundUrls)
                }
                val keySource = xhsBoundUrls.firstOrNull {
                    it.startsWith("http://") || it.startsWith("https://")
                } ?: xhsBoundUrls.first()
                earlyIdentityKey = "xhs:${canonicalMediaCacheKey(pkg, keySource)}"
            }
        }

        // WeChat fast-path: per-instance WeakHashMap player / FlexibleLivePhotoView binding
        if (pkg == PKG_WECHAT && !isCancelled()) {
            val wcBound = LinkedHashSet<String>(4)
            wcBound.addAll(lookupWeChatBoundSources(view))
            for (player in overlappingPlayers) {
                wcBound.addAll(lookupWeChatBoundSources(player))
            }
            for (bs in wcBound) {
                if (bs.startsWith("/")) {
                    val bf = File(bs)
                    if (bf.isFile && bf.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                        foundFiles += bf
                        evidence = true
                    }
                } else if (bs.startsWith("file://")) {
                    runCatching { Uri.parse(bs).path }.getOrNull()?.let { p ->
                        val bf = File(p)
                        if (bf.isFile && bf.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                            foundFiles += bf
                            evidence = true
                        }
                    }
                } else if (bs.startsWith("http://") || bs.startsWith("https://")) {
                    foundUrls += CandidateUrl(bs, classifyCodecHint(bs), priority = 95)
                    evidence = true
                }
            }
        }

        // TOP-OF-FUNCTION fast-path result cache (keyed by bound media identity, NEVER bare view hash!)
        if (earlyIdentityKey.isNotEmpty()) {
            lookupCachedLivePhotoResult(pkg, earlyIdentityKey)?.let { return it }
        }

        // Bounded scan over view + view.mKeyedTags + overlapping players + sibling covers + immediate slide ancestors
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val ownSink = ScanSink(
            pkg = pkg,
            foundFiles = foundFiles,
            foundUrls = foundUrls,
            coverJpegCandidates = viewOwnCoverFiles,
            coolapkStaticUrls = coolapkStaticUrls,
            wechatImagePaths = wechatImagePaths,
            discoveredDouyinVids = discoveredDouyinVids,
            douyinCoverTokens = douyinOwnCoverTokens
        )
        collectKeyedTags(view).forEach { scanObjectForMedia(it, 0, visited, ownSink) }
        scanObjectForMedia(view, 0, visited, ownSink)
        coverJpegCandidates.addAll(viewOwnCoverFiles)

        val sink = ScanSink(
            pkg = pkg,
            foundFiles = foundFiles,
            foundUrls = foundUrls,
            coverJpegCandidates = coverJpegCandidates,
            coolapkStaticUrls = coolapkStaticUrls,
            wechatImagePaths = wechatImagePaths,
            discoveredDouyinVids = discoveredDouyinVids,
            douyinCoverTokens = douyinOwnCoverTokens
        )
        // For Douyin views with their own cover tokens, ancestor & sibling scans MUST match the
        // touched image's cover tokens so neighboring slides / parent Aweme videos never bleed in!
        val isolatedAncestorSink = if (isDouyinPkg && douyinOwnCoverTokens.isNotEmpty()) {
            sink.copy(requireDouyinCoverTokenMatch = true)
        } else {
            sink
        }

        for (player in overlappingPlayers) {
            if (isCancelled()) return null
            collectKeyedTags(player).forEach { scanObjectForMedia(it, 0, visited, sink) }
            scanObjectForMedia(player, 0, visited, sink)
            if (pkg == PKG_XIAOHONGSHU) {
                inspectXhsRedPlayerView(player, siblingCoverImages, visited, sink)
            }
        }
        for (coverView in siblingCoverImages) {
            if (isCancelled()) return null
            scanObjectForMedia(coverView, 0, visited, isolatedAncestorSink)
        }

        // Walk ancestors strictly within the current slide/item container; stop at ViewPager / RecyclerView
        val maxAncestorHops = when {
            isCoolapkComment -> 1
            pkg == PKG_XIAOHONGSHU || pkg == PKG_WECHAT -> 12
            else -> 6
        }
        val ancestorVisited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        var stoppedContainer: ViewGroup? = null
        var ancestor = view.parent as? ViewGroup
        var up = 0
        while (ancestor != null && up < maxAncestorHops && !isCancelled()) {
            if (isPagerOrListContainer(ancestor)) {
                stoppedContainer = ancestor
                break
            }
            if (pkg == PKG_XIAOHONGSHU && ancestor.javaClass.name.contains("RedPlayerView")) {
                evidence = true
                inspectXhsRedPlayerView(ancestor, siblingCoverImages, ancestorVisited, sink)
            }
            if (pkg == PKG_WECHAT) {
                for (bs in lookupWeChatBoundSources(ancestor)) {
                    if (bs.startsWith("/")) {
                        val bf = File(bs)
                        if (bf.isFile && bf.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                            foundFiles += bf
                            evidence = true
                        }
                    } else if (bs.startsWith("file://")) {
                        runCatching { Uri.parse(bs).path }.getOrNull()?.let { p ->
                            val bf = File(p)
                            if (bf.isFile && bf.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                                foundFiles += bf
                                evidence = true
                            }
                        }
                    } else if (bs.startsWith("http://") || bs.startsWith("https://")) {
                        foundUrls += CandidateUrl(bs, classifyCodecHint(bs), priority = 95)
                        evidence = true
                    }
                }
                if (ancestor.javaClass.name.contains("LivePhoto") ||
                    ancestor.javaClass.name.contains("FlexibleLivePhoto")
                ) {
                    evidence = true
                    (XposedReflect.callMethodOrNull(ancestor, "getThumbImageView") as? View)?.let { thumb ->
                        if (thumb !in siblingCoverImages) siblingCoverImages += thumb
                    }
                }
            }
            ancestor.tag?.let { scanObjectForMedia(it, 1, ancestorVisited, isolatedAncestorSink) }
            collectKeyedTags(ancestor).forEach { scanObjectForMedia(it, 1, ancestorVisited, isolatedAncestorSink) }
            if (pkg == PKG_COOLAPK && !isCoolapkComment && coolapkStaticUrls.isEmpty()) {
                extractRecyclerViewHolder(ancestor)?.let { vh ->
                    scanObjectForMedia(vh, 1, ancestorVisited, sink)
                }
            }
            scanObjectFieldsNonAndroid(ancestor, 1, ancestorVisited, isolatedAncestorSink)
            ancestor = ancestor.parent as? ViewGroup
            up++
        }

        // Douyin fallback 1c: capture-time slide-scoped ImageUrlStruct / CommentImageStruct scan
        // (works even when Wire/Gson skipped hooks), including RecyclerView ViewHolder & exact-token adapter lookup.
        if (isDouyinPkg && !douyinExactBound && !isCancelled()) {
            val slideRoots = ArrayList<Any>(20)
            slideRoots.addAll(collectKeyedTags(view))
            view.tag?.let { slideRoots += it }
            extractRecyclerViewHolder(view)?.let { slideRoots += it }
            slideRoots.addAll(overlappingPlayers)
            var anc = view.parent as? ViewGroup
            var hops = 0
            while (anc != null && hops < maxAncestorHops) {
                extractRecyclerViewHolder(anc)?.let { slideRoots += it }
                if (isPagerOrListContainer(anc)) break
                anc.tag?.let { slideRoots += it }
                slideRoots.addAll(collectKeyedTags(anc))
                slideRoots += anc
                anc = anc.parent as? ViewGroup
                hops++
            }
            var iusMatch = if (isDouyinComment) {
                findDouyinCommentLivePhotoInObject(slideRoots, douyinOwnCoverTokens)
                    ?: findDouyinImageUrlStructInObject(
                        roots = slideRoots,
                        ownCoverTokens = douyinOwnCoverTokens,
                        requireExactToken = douyinOwnCoverTokens.isNotEmpty()
                    )
            } else {
                (if (!isSmallDouyinView) findDouyinImageUrlStructInObject(slideRoots, douyinOwnCoverTokens) else null)
                    ?: findDouyinCommentLivePhotoInObject(slideRoots, douyinOwnCoverTokens)
            }
            // Exact-token adapter scan across ViewPager / RecyclerView adapter & ViewHolder
            if (iusMatch == null && douyinOwnCoverTokens.isNotEmpty() && stoppedContainer != null) {
                val adapterRoots = ArrayList<Any>(6)
                extractContainerAdapter(stoppedContainer)?.let { adapterRoots += it }
                extractRecyclerViewHolder(stoppedContainer)?.let { adapterRoots += it }
                (stoppedContainer.parent as? View)?.let { p ->
                    extractRecyclerViewHolder(p)?.let { adapterRoots += it }
                }
                if (adapterRoots.isNotEmpty()) {
                    iusMatch = findDouyinImageUrlStructInObject(
                        roots = adapterRoots,
                        ownCoverTokens = douyinOwnCoverTokens,
                        maxVisited = 192,
                        requireExactToken = true
                    ) ?: findDouyinCommentLivePhotoInObject(
                        roots = adapterRoots,
                        ownCoverTokens = douyinOwnCoverTokens,
                        maxVisited = 192,
                        requireExactToken = true
                    )
                }
            }
            if (iusMatch != null && (iusMatch.vids.isNotEmpty() || iusMatch.playableUrls.isNotEmpty())) {
                dySlideIusHit = true
                douyinExactBound = iusMatch.exactTokenMatch
                evidence = true
                discoveredDouyinVids.addAll(iusMatch.vids)
                for ((u, hint) in iusMatch.playableUrls) {
                    if (!isAudioOnlyUrl(u)) {
                        foundUrls += CandidateUrl(u, hint, priority = if (iusMatch.exactTokenMatch) 100 else 80)
                    }
                }
                if (earlyIdentityKey.isEmpty() && iusMatch.vids.isNotEmpty()) {
                    earlyIdentityKey = buildDouyinLivePhotoCacheKey(iusMatch.vids, douyinOwnCoverTokens)
                }
            } else if (isSmallDouyinView && !isDouyinComment) {
                // Defer generic small .webp rejection until AFTER comment live-photo discovery missed
                val hasSmallWebp = extractFrescoSourceUrisFast(view).any {
                    it.lowercase(Locale.ROOT).substringBefore('?').substringBefore('#').endsWith(".webp")
                }
                if (hasSmallWebp) return null
            }
        }

        // Snapshot URLs explicitly bound to the touched view / overlapping player / immediate slide
        // BEFORE any Activity scan or global recent merge!
        val viewBoundUrls = LinkedHashSet<CandidateUrl>(foundUrls)

        // XHS first-press path: when touchedView hasn't played in RedPlayerCore yet (foundUrls empty),
        // extract touchedView's exact Fresco cover token and scan Activity/Note image-list objects
        // ONLY accepting an object whose own cover URL/ID matches touchedView's exact cover token.
        if (pkg == PKG_XIAOHONGSHU && foundUrls.isEmpty() && foundFiles.isEmpty() && !isCancelled()) {
            val xhsOwnCoverTokens = LinkedHashSet<String>(6)
            for (u in extractFrescoSourceUrisFast(view)) {
                xhsOwnCoverTokens.addAll(extractXhsCoverTokens(u))
            }
            if (xhsOwnCoverTokens.isEmpty()) {
                val tagCandidates = ArrayList<Any>(6)
                view.tag?.let { tagCandidates += it }
                tagCandidates.addAll(collectKeyedTags(view))
                for (t in tagCandidates) {
                    when (t) {
                        is String -> xhsOwnCoverTokens.addAll(extractXhsCoverTokens(t))
                        is Uri -> runCatching { t.toString() }.getOrNull()?.let {
                            xhsOwnCoverTokens.addAll(extractXhsCoverTokens(it))
                        }
                    }
                }
            }
            if (xhsOwnCoverTokens.isNotEmpty()) {
                val nowTokMs = safeUptimeMillis()
                val cachedXhsUrls = synchronized(xhsCoverTokenCacheLock) {
                    xhsOwnCoverTokens.firstNotNullOfOrNull { tok ->
                        val e = xhsCoverTokenCache[tok]
                        if (e != null && (nowTokMs - e.savedAtMs) <= 60_000L) e.urls else null
                    }
                }
                val xhsCoverMatchedUrls = if (!cachedXhsUrls.isNullOrEmpty()) {
                    cachedXhsUrls
                } else {
                    // Prioritize ViewHolder -> Adapter -> keyed tags BEFORE ViewGroups to avoid burning maxVisited
                    val holderRoots = ArrayList<Any>(8)
                    val tagRoots = ArrayList<Any>(8)
                    val viewGroupRoots = ArrayList<Any>(8)
                    extractRecyclerViewHolder(view)?.let { holderRoots += it }
                    var anc = view.parent as? ViewGroup
                    var hops = 0
                    while (anc != null && hops < maxAncestorHops) {
                        extractRecyclerViewHolder(anc)?.let { if (it !in holderRoots) holderRoots += it }
                        anc.tag?.let { tagRoots += it }
                        tagRoots.addAll(collectKeyedTags(anc))
                        viewGroupRoots += anc
                        if (isPagerOrListContainer(anc)) break
                        anc = anc.parent as? ViewGroup
                        hops++
                    }
                    extractContainerAdapter(stoppedContainer)?.let { holderRoots += it }
                    val roots = ArrayList<Any>(holderRoots.size + tagRoots.size + viewGroupRoots.size + 1).apply {
                        addAll(holderRoots)
                        addAll(tagRoots)
                        addAll(viewGroupRoots)
                        activity?.let { add(it) }
                    }
                    findXhsImageInfoLivePhotoByCoverToken(roots, xhsOwnCoverTokens).also { found ->
                        if (found.isNotEmpty()) {
                            synchronized(xhsCoverTokenCacheLock) {
                                for (tok in xhsOwnCoverTokens) {
                                    while (xhsCoverTokenCache.size >= 128) {
                                        val oldest = xhsCoverTokenCache.entries.iterator().next().key
                                        xhsCoverTokenCache.remove(oldest)
                                    }
                                    xhsCoverTokenCache[tok] = XhsCoverTokenCacheEntry(found, nowTokMs)
                                }
                            }
                        }
                    }
                }
                if (xhsCoverMatchedUrls.isNotEmpty()) {
                    evidence = true
                    for (u in xhsCoverMatchedUrls) {
                        val cu = CandidateUrl(u, classifyCodecHint(u), priority = 95)
                        foundUrls += cu
                        viewBoundUrls += cu
                    }
                    if (earlyIdentityKey.isEmpty()) {
                        earlyIdentityKey = "xhs:${canonicalMediaCacheKey(pkg, xhsCoverMatchedUrls.first())}"
                    }
                }
            }
        }

        // Bounded Activity inspection ONLY for CoolApk PhotoPreview/PhotoView/ImageViewer (when NOT in comment & view has NO distinct own image) & WeChat Gallery.
        // NEVER scan Douyin Feed Activity, XHS NoteDetailActivity, or CoolApk Feed/Detail/Comment Activity!
        if (activity != null && !isCancelled() && !douyinExactBound) {
            val actName = activity.javaClass.name
            val coolapkViewer = isCoolapkViewerActivity(actName)
            val coolapkViewHasDistinctImage = pkg == PKG_COOLAPK &&
                coolapkStaticUrls.isEmpty() &&
                hasCoolapkDistinctNonLiveImageOnView(view)
            val shouldScanActivity = when (pkg) {
                PKG_COOLAPK -> coolapkViewer &&
                    !isCoolapkComment &&
                    coolapkStaticUrls.isEmpty() &&
                    !coolapkViewHasDistinctImage
                PKG_WECHAT -> wechatImagePaths.isEmpty() && foundFiles.isEmpty() && evidence
                else -> false
            }
            if (shouldScanActivity) {
                val actVisited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                scanObjectFieldsNonAndroid(activity, 1, actVisited, sink)
            }
        }

        // WeChat: derive `<path>_lp` / `<base>.jpg_lp` sibling files directly AND probe `/sns/` bucket siblings
        val wechatImageStems = LinkedHashSet<String>(6)
        if (pkg == PKG_WECHAT && !isCancelled()) {
            val allWeChatPaths = LinkedHashSet<String>(wechatImagePaths.size + coverJpegCandidates.size)
            allWeChatPaths.addAll(wechatImagePaths)
            coverJpegCandidates.forEach { allWeChatPaths += it.absolutePath }
            for (imgPath in allWeChatPaths) {
                val stem = extractWeChatFileStem(imgPath)
                if (stem != null) wechatImageStems += stem
                for (lpCandidate in deriveWeChatLivePhotoVideoPaths(imgPath)) {
                    val f = File(lpCandidate)
                    if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                        foundFiles += f
                        evidence = true
                    }
                }
                // Moments SNS bucket sibling discovery (bounded <= 64 entries)
                if (stem != null && imgPath.contains("/sns/", ignoreCase = true)) {
                    val parentDir = File(imgPath).parentFile
                    if (parentDir != null && parentDir.isDirectory) {
                        val entries = parentDir.listFiles()
                        if (entries != null) {
                            var scanned = 0
                            for (sib in entries) {
                                if (scanned++ >= 64) break
                                if (!sib.isFile || sib.absolutePath == imgPath) continue
                                if (sib.length() !in MIN_MP4_BYTES..MAX_MP4_BYTES) continue
                                if (sib.name.contains(stem, ignoreCase = true) && hasMp4HeaderOnDisk(sib)) {
                                    foundFiles += sib
                                    evidence = true
                                }
                            }
                        }
                    }
                }
            }
        }

        // CoolApk: resolve staticUrl (`-livepic@...jpg`) -> signed dynamicUrl (`.jpg.mp4?...`)
        if (pkg == PKG_COOLAPK && !isCancelled() && coolapkStaticUrls.isNotEmpty()) {
            val preFilterRecent = synchronized(recentSourcesLock) {
                pruneRecentLocked(safeUptimeMillis())
                recentVideoSources.toList().asReversed()
            }
            val effectiveStatics = selectCoolapkLivePicCandidates(
                appCtx = appCtx,
                staticUrls = coolapkStaticUrls,
                ownStaticUrls = ownCoolapkStaticUrls,
                viewW = view.width,
                viewH = view.height
            )
            if (effectiveStatics.isNotEmpty()) {
                evidence = true
                resolveCoolapkDynamicUrls(
                    appCtx = appCtx,
                    staticUrls = effectiveStatics,
                    ownStaticUrls = ownCoolapkStaticUrls,
                    recentSnapshot = preFilterRecent,
                    outUrls = foundUrls
                )
                // Only exact own-view CoolApk staticUrl matches are view-bound
                for (cu in foundUrls) {
                    if (cu.priority >= 80) viewBoundUrls += cu
                }
            }
        }

        // Secondary top-level cache check once view-bound identity (e.g. WeChat path / CoolApk staticUrl / Douyin vid) is known
        if (earlyIdentityKey.isEmpty()) {
            val secondaryKey = when {
                isDouyinPkg && discoveredDouyinVids.isNotEmpty() ->
                    buildDouyinLivePhotoCacheKey(discoveredDouyinVids, douyinOwnCoverTokens)
                pkg == PKG_XIAOHONGSHU && viewBoundUrls.isNotEmpty() ->
                    "xhs:${canonicalMediaCacheKey(pkg, viewBoundUrls.first().url)}"
                pkg == PKG_WECHAT && foundFiles.isNotEmpty() ->
                    "wc:${foundFiles.first().name}"
                pkg == PKG_COOLAPK && coolapkStaticUrls.isNotEmpty() ->
                    "cool:${coolapkStaticUrls.first().substringBefore('?')}"
                else -> ""
            }
            if (secondaryKey.isNotEmpty()) {
                earlyIdentityKey = secondaryKey
                lookupCachedLivePhotoResult(pkg, earlyIdentityKey)?.let { return it }
            }
        }

        // Layer 0: already-muxed Motion Photo JPEG on disk (prefer viewOwnCoverFiles first)
        val layer0Covers = LinkedHashSet<File>(viewOwnCoverFiles.size + coverJpegCandidates.size).apply {
            addAll(viewOwnCoverFiles)
            addAll(coverJpegCandidates)
        }
        for (jpg in layer0Covers) {
            if (isCancelled()) return null
            if (MotionPhotoMuxer.isMotionPhotoFile(jpg)) {
                val bytes = runCatching { jpg.readBytes() }.getOrNull()
                if (bytes != null && bytes.size > 8192) {
                    val res = LivePhotoResult(bytes, "layer0-existing-mvimg:${jpg.name}")
                    storeCachedLivePhotoResult(pkg, earlyIdentityKey.ifEmpty { "l0:${jpg.name}" }, res)
                    xposedRef?.let {
                        XposedReflect.logInfo(it, TAG, "hit layer0 pkg=$pkg file=${jpg.name} size=${bytes.size}")
                    }
                    return res
                }
            }
        }

        if (isCancelled()) return null

        val viewBoundTokens = viewBoundUrls.flatMapTo(LinkedHashSet()) { extractVideoTokensFromUrl(it.url) }

        // Match recent player hook ring buffer
        val now = safeUptimeMillis()
        val recentSnapshot = synchronized(recentSourcesLock) {
            pruneRecentLocked(now)
            recentVideoSources.filter { now - it.timestampMs <= MATCH_TTL_MS }.asReversed()
        }

        // Fast exit for plain static photos: NEVER bypass via unrelated global WeChat _lp or Douyin feed!
        if (!evidence && foundFiles.isEmpty() && foundUrls.isEmpty() && discoveredDouyinVids.isEmpty()) {
            if (isDouyinPkg && view.width >= 200 && view.height >= 200) {
                val prevLog = lastDouyinSkipLogMs.get()
                if (now - prevLog >= 1_000L && lastDouyinSkipLogMs.compareAndSet(prevLog, now)) {
                    val dyCovSize = synchronized(douyinVidMapLock) { douyinCoverTokenMap.size }
                    xposedRef?.let {
                        XposedReflect.logInfo(
                            it,
                            TAG,
                            "dy-skip cls=${view.javaClass.simpleName} ev=false dyCov=$dyCovSize dySurf=$dySurfHit tok=${douyinOwnCoverTokens.size} fresco=$dyFrescoUriCount tags=$dyTagCount tok0=${douyinOwnCoverTokens.firstOrNull()?.take(24) ?: "-"}"
                        )
                    }
                }
            }
            return null
        }

        val coverViewForHint = selectPrimaryCoverView(view, siblingCoverImages)
        val rawViewW = coverViewForHint.width.takeIf { it > 0 } ?: view.width.takeIf { it > 0 } ?: coverBitmapHint?.width ?: 0
        val rawViewH = coverViewForHint.height.takeIf { it > 0 } ?: view.height.takeIf { it > 0 } ?: coverBitmapHint?.height ?: 0
        val dm = view.resources?.displayMetrics
        val isFullscreenCanvas = dm != null && dm.widthPixels > 0 && dm.heightPixels > 0 &&
            rawViewW >= (dm.widthPixels * 0.90f).roundToInt() &&
            rawViewH >= (dm.heightPixels * 0.72f).roundToInt()
        val intrinsicBmp = extractBitmapFromView(coverViewForHint)
        val viewW = when {
            intrinsicBmp != null -> intrinsicBmp.width
            isFullscreenCanvas -> 0
            else -> rawViewW
        }
        val viewH = when {
            intrinsicBmp != null -> intrinsicBmp.height
            isFullscreenCanvas -> 0
            else -> rawViewH
        }

        var matchedMp4Bytes: ByteArray? = null
        var matchedMp4File: File? = null
        var matchedMp4ValidLen = 0L
        var matchedSource: String? = null
        var matchedCanonicalKey = ""
        var isMp4ViewBound = false
        var skippedUnplayableCodecs = 0
        var lastDlErr = ""
        var lastCacheRej = ""

        // Zero-disk-I/O RAM fast path for already-downloaded & validated streams
        fun tryRamFastHit(url: String, isExactBound: Boolean): Boolean {
            if (!isLikelyLivePhotoVideoUrl(url)) return false
            val key = canonicalMediaCacheKey(pkg, url)
            val pair = synchronized(downloadCacheLock) {
                val b = downloadedVideoCache[key]
                val m = validatedDownloadMeta[key]
                if (b != null && m != null) b to m else null
            } ?: return false
            val (bytes, meta) = pair
            if (!isLivePhotoDurationValid(meta.durationMs)) return false
            if (!isExactBound && viewW > 0 && viewH > 0 && meta.width > 0 && meta.height > 0 &&
                !isAspectRatioCompatible(viewW, viewH, meta.width, meta.height, meta.rotation)
            ) {
                return false
            }
            matchedMp4Bytes = bytes
            matchedCanonicalKey = key
            matchedSource = "ram:${key.takeLast(12)}(${meta.fourcc})"
            isMp4ViewBound = isExactBound
            return true
        }

        if (viewBoundUrls.isNotEmpty()) {
            val orderedBound = viewBoundUrls
                .filter { it.codecHint != CodecHint.UNPLAYABLE }
                .sortedWith(
                    compareByDescending<CandidateUrl> { it.priority }
                        .thenBy { codecDownloadRank(it.codecHint) }
                )
            for (cu in orderedBound) {
                if (tryRamFastHit(cu.url, isExactBound = true)) break
            }
        } else if (pkg == PKG_XIAOHONGSHU && evidence) {
            val newestHttp = recentSnapshot.firstOrNull {
                (now - it.timestampMs <= XHS_RECENT_FALLBACK_TTL_MS) &&
                    (it.pathOrUrl.startsWith("http://") || it.pathOrUrl.startsWith("https://")) &&
                    it.codecHint != CodecHint.UNPLAYABLE &&
                    isLikelyLivePhotoVideoUrl(it.pathOrUrl)
            }
            if (newestHttp != null) {
                tryRamFastHit(newestHttp.pathOrUrl, isExactBound = false)
            }
        }

        val mp4Candidates = LinkedHashSet<File>(16)
        val viewBoundFiles = LinkedHashSet<File>(8)
        val cacheDirs = if (matchedMp4Bytes == null) collectVideoCacheDirs(appCtx, pkg) else emptyList()
        if (matchedMp4Bytes == null) {
            for (f in foundFiles) {
                if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                    mp4Candidates += f
                    viewBoundFiles += f
                }
            }

            // Full unsorted-truncation-free cache snapshot (ordered by lastModified descending)
            val cacheSnapshot = snapshotVideoCacheFiles(cacheDirs)
            val viewBoundUrlStrings = viewBoundUrls.mapTo(HashSet(viewBoundUrls.size)) { it.url }
            val resolvedCacheByUrl = HashMap<String, File?>(foundUrls.size)
            for (cu in foundUrls) {
                val hit = resolveUrlInCacheSnapshot(
                    cu.url,
                    cacheDirs,
                    cacheSnapshot,
                    requireCompleteXhs = (pkg == PKG_XIAOHONGSHU)
                )
                resolvedCacheByUrl[cu.url] = hit
                if (hit != null) {
                    mp4Candidates += hit
                    if (cu.url in viewBoundUrlStrings || cu.priority >= 80) {
                        viewBoundFiles += hit
                    }
                }
            }

            val urlTokens = viewBoundTokens

            // XHS priority path: ALWAYS try matching complete local disk files FIRST before any HTTP download!
            val xhsPlayerBoundUrls = if (pkg == PKG_XIAOHONGSHU) {
                viewBoundUrls.filter { it.priority >= 95 && it.codecHint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(it.url) }
            } else {
                emptyList()
            }
            val xhsPriorityDownloadUrls = ArrayList<Pair<String, Boolean>>(6)
            if (pkg == PKG_XIAOHONGSHU) {
                val viewBoundUrlSet = LinkedHashSet<String>(6)
                val preferredSourceUrls = if (xhsPlayerBoundUrls.isNotEmpty()) {
                    xhsPlayerBoundUrls
                } else {
                    viewBoundUrls.filter { it.codecHint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(it.url) }
                }
                for (cu in preferredSourceUrls) {
                    val cached = if (cu.url in resolvedCacheByUrl) {
                        resolvedCacheByUrl[cu.url]
                    } else {
                        resolveUrlInCacheSnapshot(cu.url, cacheDirs, cacheSnapshot, requireCompleteXhs = true)
                    }
                    val diskPlayable = cached != null && isXhsDiskFilePlayable(cached)
                    if (diskPlayable && cached != null) {
                        mp4Candidates += cached
                        viewBoundFiles += cached
                    } else if (viewBoundUrlSet.add(cu.url)) {
                        xhsPriorityDownloadUrls += cu.url to (cu.priority >= 95)
                    }
                }
                if (evidence && viewBoundUrls.isEmpty()) {
                    val newestHttp = recentSnapshot.firstOrNull {
                        (now - it.timestampMs <= XHS_RECENT_FALLBACK_TTL_MS) &&
                            (it.pathOrUrl.startsWith("http://") || it.pathOrUrl.startsWith("https://")) &&
                            it.codecHint != CodecHint.UNPLAYABLE &&
                            isLikelyLivePhotoVideoUrl(it.pathOrUrl)
                    }
                    if (newestHttp != null) {
                        val cached = resolveUrlInCacheSnapshot(newestHttp.pathOrUrl, cacheDirs, cacheSnapshot, requireCompleteXhs = true)
                        val diskPlayable = cached != null && isXhsDiskFilePlayable(cached)
                        if (diskPlayable && cached != null) {
                            mp4Candidates += cached
                        } else {
                            xhsPriorityDownloadUrls += newestHttp.pathOrUrl to false
                        }
                    }
                }
            }

            // Strictly scoped recent-source matching (NEVER dump unrelated Douyin/WeChat/XHS/CoolApk posts!)
            val allowGlobalRecent = when {
                isDouyinPkg -> !isDouyinComment && !isSmallDouyinView && !douyinExactBound &&
                    (discoveredDouyinVids.isNotEmpty() || viewBoundTokens.isNotEmpty())
                pkg == PKG_WECHAT -> evidence || wechatImageStems.isNotEmpty()
                pkg == PKG_XIAOHONGSHU -> evidence && viewBoundUrls.isEmpty()
                pkg == PKG_COOLAPK -> viewBoundTokens.isNotEmpty()
                else -> evidence || viewBoundTokens.isNotEmpty()
            }
            if (allowGlobalRecent) {
                for (rec in recentSnapshot) {
                    val s = rec.pathOrUrl
                    if (isDouyinPkg) {
                        // Douyin: ONLY accept recent records matching a vid/token already bound to the touched view!
                        val recVid = rec.videoId
                        val matchesBoundVid = recVid.isNotEmpty() && recVid in discoveredDouyinVids
                        val matchesBoundTok = viewBoundTokens.isNotEmpty() && viewBoundTokens.any { s.contains(it) }
                        if (!matchesBoundVid && !matchesBoundTok) continue
                    }
                    if (s.startsWith("/")) {
                        val f = File(s)
                        if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                            if (pkg == PKG_WECHAT) {
                                val sLower = s.lowercase(Locale.ROOT)
                                val isWeChatLp = sLower.endsWith("_lp") ||
                                    sLower.endsWith(".mp4") ||
                                    sLower.contains("/sns/") ||
                                    sLower.contains("/livephoto") ||
                                    sLower.contains("/live_photo") ||
                                    sLower.contains("/video/") ||
                                    sLower.contains("sight_") ||
                                    sLower.contains("snslp")
                                val stemMatches = wechatImageStems.isNotEmpty() &&
                                    wechatImageStems.any { stem -> s.contains(stem, ignoreCase = true) }
                                val freshWithEvidence = evidence && isWeChatLp &&
                                    (now - rec.timestampMs <= WECHAT_RECENT_FALLBACK_TTL_MS)
                                if ((stemMatches || freshWithEvidence) && hasMp4HeaderOnDisk(f)) {
                                    mp4Candidates += f
                                    if (stemMatches) {
                                        viewBoundFiles += f
                                        deriveWeChatCoverFromLpPath(s)?.let { coverJpegCandidates += it }
                                    }
                                }
                            } else {
                                val tokenMatches = urlTokens.isEmpty() || urlTokens.any { s.contains(it) }
                                if (tokenMatches && evidence) {
                                    mp4Candidates += f
                                }
                            }
                        }
                    } else if (s.startsWith("file://")) {
                        val path = runCatching { Uri.parse(s).path }.getOrNull()
                        if (!path.isNullOrBlank()) {
                            val f = File(path)
                            if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                                if ((evidence || urlTokens.isNotEmpty()) && (urlTokens.isEmpty() || urlTokens.any { path.contains(it) })) {
                                    mp4Candidates += f
                                }
                            }
                        }
                    } else if (s.startsWith("http://") || s.startsWith("https://")) {
                        if (pkg == PKG_XIAOHONGSHU && now - rec.timestampMs > XHS_RECENT_FALLBACK_TTL_MS) {
                            continue
                        }
                        val tokenMatches = urlTokens.isEmpty() || urlTokens.any { s.contains(it) }
                        if (tokenMatches && (evidence || urlTokens.isNotEmpty())) {
                            if (evidence && isLikelyLivePhotoVideoUrl(s) && rec.codecHint != CodecHint.UNPLAYABLE) {
                                foundUrls += CandidateUrl(s, rec.codecHint, priority = 10)
                            }
                            if (rec.cacheKey.isNotEmpty() && isDouyinPkg) {
                                resolveDouyinCacheKey(rec.cacheKey, cacheDirs)?.let { mp4Candidates += it }
                            }
                            resolveUrlInCacheSnapshot(s, cacheDirs, cacheSnapshot)?.let { mp4Candidates += it }
                        }
                    }
                }
            }

            // Douyin: resolve vids already bound to this view/slide -> sibling playable .mdl or hooked URLs.
            // Tight 10s safe fallback ONLY when evidence == true && !isDouyinComment && exact binding missed!
            if (isDouyinPkg && discoveredDouyinVids.isNotEmpty()) {
                val playableSiblingFiles = ArrayList<File>(4)
                discoveredDouyinVids.forEachIndexed { idx, vid ->
                    val vidPriority = (if (douyinExactBound) 95 else 75 - idx * 5).coerceAtLeast(25)
                    findDouyinPlayableCacheFileInSnapshot(vid, cacheSnapshot)?.let {
                        playableSiblingFiles += it
                        viewBoundFiles += it
                    }
                    for (playableUrl in lookupDouyinPlayableUrls(vid)) {
                        foundUrls += CandidateUrl(playableUrl, classifyCodecHint(playableUrl), priority = vidPriority)
                    }
                }
                if (playableSiblingFiles.isNotEmpty()) {
                    val prioritized = LinkedHashSet<File>(playableSiblingFiles.size + mp4Candidates.size)
                    prioritized.addAll(playableSiblingFiles)
                    prioritized.addAll(mp4Candidates)
                    mp4Candidates.clear()
                    mp4Candidates.addAll(prioritized)
                }
            }
            val hasActiveDouyinPlayerSurface = (view is TextureView || view is SurfaceView || isPlayerLikeView(view)) ||
                overlappingPlayers.any { p ->
                    p.visibility == View.VISIBLE && p.alpha > 0.05f &&
                        (p is TextureView || p is SurfaceView || isPlayerLikeView(p))
                }
            val hasDouyinHookData = if (isDouyinPkg) {
                synchronized(douyinVidMapLock) {
                    douyinCoverTokenMap.isNotEmpty() || douyinPlayableUrlsByVid.isNotEmpty()
                }
            } else {
                false
            }
            if (isDouyinPkg && mp4Candidates.isEmpty() && foundUrls.isEmpty() &&
                shouldAllowDouyinGlobalSafeFallback(
                    evidence = evidence,
                    isDouyinComment = isDouyinComment,
                    isSmallDouyinView = isSmallDouyinView,
                    douyinExactBound = douyinExactBound,
                    hasOwnCoverTokens = douyinOwnCoverTokens.isNotEmpty(),
                    hasActivePlayerSurface = hasActiveDouyinPlayerSurface,
                    hasSiblingCoverTokens = hasDouyinSiblingCoverTokens,
                    hasDouyinHookData = hasDouyinHookData
                )
            ) {
                val wallNow = System.currentTimeMillis()
                val safeFreshMdls = filterDouyinSafeFallbackMdlFiles(
                    snapshot = cacheSnapshot,
                    wallNowMs = wallNow,
                    ttlMs = DOUYIN_SAFE_FALLBACK_TTL_MS
                )
                mp4Candidates.addAll(safeFreshMdls)
                val fallbackVids = LinkedHashSet<String>(4)
                collectDouyinRecentFallbackCandidates(
                    nowUptimeMs = now,
                    recentSnapshot = recentSnapshot,
                    outUrls = foundUrls,
                    outVids = fallbackVids
                )
                for (vid in fallbackVids) {
                    findDouyinPlayableCacheFileInSnapshot(vid, cacheSnapshot)?.let { f ->
                        if (wallNow - f.lastModified() <= DOUYIN_SAFE_FALLBACK_TTL_MS) {
                            mp4Candidates += f
                        }
                    }
                }
            }

            // For XHS, check complete local disk files FIRST (live_photo_netcache/preload/stream_*)
            // BEFORE starting any HTTP download in xhsPriorityDownloadUrls!
            val rejectedContentKeys = HashSet<String>(4)
            if (pkg == PKG_XIAOHONGSHU && mp4Candidates.isNotEmpty() && !isCancelled()) {
                for (candidate in mp4Candidates) {
                    if (isCancelled()) return null
                    val mapInfo = readXhsCacheMapInfo(candidate)
                    var logicalMaxLen = -1L
                    if (mapInfo != null) {
                        if (!mapInfo.isComplete) {
                            lastCacheRej = "xhsMap"
                            continue
                        }
                        if (mapInfo.totalFileSize > 0L) {
                            logicalMaxLen = mapInfo.totalFileSize
                        }
                    }
                    val inspection = MotionPhotoMuxer.inspectMp4File(candidate, logicalMaxLen)
                    if (!inspection.isPlayableMotionPhotoMp4) {
                        lastCacheRej = "box:${MotionPhotoMuxer.describePlayabilityFailure(inspection)}"
                        continue
                    }
                    val isDirectExactFile = candidate in viewBoundFiles || candidate in foundFiles
                    val checkW = if (isDirectExactFile) 0 else viewW
                    val checkH = if (isDirectExactFile) 0 else viewH
                    if (!validateInspectionMetadata(candidate, inspection, checkW, checkH)) {
                        lastCacheRej = describeMetadataValidationFailure(inspection, checkW, checkH)
                            ?: "meta(${checkW}x${checkH},dur=${inspection.durationMs})"
                        continue
                    }
                    val validLen = inspection.validByteLength.takeIf { it in MIN_MP4_BYTES..candidate.length() }
                        ?: candidate.length()
                    if (validLen in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                        matchedMp4File = candidate
                        matchedMp4ValidLen = validLen
                        matchedSource = "cache:${candidate.name}(${inspection.videoCodecFourcc})"
                        isMp4ViewBound = isDirectExactFile
                        break
                    }
                }
            }

            // XHS priority download path: ONLY when no complete local disk file matched above
            if (matchedMp4Bytes == null && matchedMp4File == null && xhsPriorityDownloadUrls.isNotEmpty() && !isCancelled()) {
                val priorityDeadlineMs = safeUptimeMillis() + 2400L
                val orderedPriority = xhsPriorityDownloadUrls
                    .sortedWith(
                        compareByDescending<Pair<String, Boolean>> { isVideoCachedInMemory(canonicalMediaCacheKey(pkg, it.first)) }
                            .thenByDescending { it.second }
                            .thenBy { codecDownloadRank(classifyCodecHint(it.first)) }
                    )
                    .distinctBy { it.first }
                    .take(3)
                for ((url, isExactBound) in orderedPriority) {
                    if (isCancelled() || safeUptimeMillis() > priorityDeadlineMs) break
                    val key = canonicalMediaCacheKey(pkg, url)
                    if (key in rejectedContentKeys) continue
                    val checkW = if (isExactBound) 0 else viewW
                    val checkH = if (isExactBound) 0 else viewH
                    val maxDur = if (isExactBound) MAX_EXACT_BOUND_DURATION_MS else MAX_DURATION_MS
                    var err = ""
                    val downloaded = downloadAndValidateVideoUrl(appCtx, pkg, url, checkW, checkH, isCancelled, maxDurationMs = maxDur) {
                        err = it
                        lastDlErr = it
                    }
                    if (downloaded != null) {
                        matchedMp4Bytes = downloaded.first
                        matchedCanonicalKey = key
                        matchedSource = "dl-exact:${matchedCanonicalKey.takeLast(12)}(${downloaded.second})"
                        isMp4ViewBound = isExactBound
                        break
                    } else if (err.startsWith("codec:") || err.startsWith("meta") || err.startsWith("cachedMeta")) {
                        rejectedContentKeys += key
                    }
                }
            }

            for (candidate in mp4Candidates) {
                if (matchedMp4Bytes != null || matchedMp4File != null) break
                if (isCancelled()) return null
                var logicalMaxLen = -1L
                // Fast-skip incomplete preloads & unplayable codecs BEFORE full box parsing
                if (pkg == PKG_XIAOHONGSHU) {
                    val mapInfo = readXhsCacheMapInfo(candidate)
                    if (mapInfo != null) {
                        if (!mapInfo.isComplete) {
                            lastCacheRej = "xhsMap"
                            continue
                        }
                        if (mapInfo.totalFileSize > 0L) {
                            logicalMaxLen = mapInfo.totalFileSize
                        }
                    }
                } else if (isDouyinPkg) {
                    if (classifyCodecHint(candidate.name) == CodecHint.UNPLAYABLE) {
                        skippedUnplayableCodecs++
                        extractDouyinVideoId(candidate.name)?.let { vid ->
                            if (vid in discoveredDouyinVids || (!isDouyinComment && !isSmallDouyinView)) {
                                discoveredDouyinVids += vid
                                for (playableUrl in lookupDouyinPlayableUrls(vid)) {
                                    foundUrls += CandidateUrl(playableUrl, classifyCodecHint(playableUrl), priority = 70)
                                }
                            }
                        }
                        lastCacheRej = "dyCodecName"
                        continue
                    }
                    val confInfo = readDouyinMdlConfInfo(candidate)
                    if (confInfo != null) {
                        if (!confInfo.isComplete) {
                            lastCacheRej = "dyConf"
                            continue
                        }
                        if (confInfo.totalSize > 0L) {
                            logicalMaxLen = confInfo.totalSize
                        }
                    }
                    if (!hasMp4HeaderOnDisk(candidate)) {
                        lastCacheRej = "dyHdr"
                        continue
                    }
                }

                val inspection = MotionPhotoMuxer.inspectMp4File(candidate, logicalMaxLen)
                if (!inspection.isPlayableMotionPhotoMp4) {
                    lastCacheRej = "box:${MotionPhotoMuxer.describePlayabilityFailure(inspection)}"
                    if (inspection.hasVideoTrack && !inspection.isGalleryPlayableCodec) {
                        skippedUnplayableCodecs++
                        if (isDouyinPkg) {
                            extractDouyinVideoId(candidate.name)?.let { vid ->
                                if (vid in discoveredDouyinVids || (!isDouyinComment && !isSmallDouyinView)) {
                                    discoveredDouyinVids += vid
                                    for (playableUrl in lookupDouyinPlayableUrls(vid)) {
                                        foundUrls += CandidateUrl(playableUrl, classifyCodecHint(playableUrl), priority = 70)
                                    }
                                }
                            }
                        }
                    }
                    continue
                }
                val isDirectExactFile = candidate in viewBoundFiles || candidate in foundFiles
                val checkW = if (isDirectExactFile) 0 else viewW
                val checkH = if (isDirectExactFile) 0 else viewH
                val maxDur = if (isDirectExactFile || douyinExactBound) MAX_EXACT_BOUND_DURATION_MS else MAX_DURATION_MS
                val metadataValid = validateInspectionMetadata(candidate, inspection, checkW, checkH, maxDurationMs = maxDur)
                if (!metadataValid) {
                    lastCacheRej = describeMetadataValidationFailure(inspection, checkW, checkH, maxDurationMs = maxDur)
                        ?: "meta(${checkW}x${checkH},dur=${inspection.durationMs})"
                    continue
                }
                val validLen = inspection.validByteLength.takeIf { it in MIN_MP4_BYTES..candidate.length() }
                    ?: candidate.length()
                if (validLen in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                    matchedMp4File = candidate
                    matchedMp4ValidLen = validLen
                    matchedSource = "cache:${candidate.name}(${inspection.videoCodecFourcc})"
                    isMp4ViewBound = isDirectExactFile
                    if (pkg == PKG_WECHAT && candidate.name.lowercase(Locale.ROOT).endsWith("_lp")) {
                        deriveWeChatCoverFromLpPath(candidate.absolutePath)?.let { coverJpegCandidates += it }
                    }
                    break
                }
            }

            // CoolApk fallback: assemble fresh Media3 `.v3.exo` ONLY when an active visible player is inside the same container
            val hasActiveVisibleCoolapkPlayer = pkg == PKG_COOLAPK && overlappingPlayers.any { p ->
                p.visibility == View.VISIBLE && p.alpha > 0.05f &&
                    (p is TextureView || p is SurfaceView || isPlayerLikeView(p))
            }
            if (matchedMp4Bytes == null && matchedMp4File == null && pkg == PKG_COOLAPK &&
                evidence && hasActiveVisibleCoolapkPlayer && !isCancelled()
            ) {
                for (exoDir in listOf(File(appCtx.cacheDir, "exoplayer_video_cache"), File(appCtx.cacheDir, "video_cache"))) {
                    if (!exoDir.isDirectory) continue
                    val assembled = tryAssembleRecentExoCacheMp4(appCtx, exoDir, viewW, viewH, isCancelled)
                    if (assembled != null) {
                        matchedMp4Bytes = assembled.first
                        matchedSource = assembled.second
                        isMp4ViewBound = coolapkStaticUrls.isNotEmpty()
                        break
                    }
                }
            }

            // Bounded HTTPS download fallback when evidence is true (or explicit playable video URL found)
            if (matchedMp4Bytes == null && matchedMp4File == null && (evidence || foundUrls.isNotEmpty()) && !isCancelled()) {
                val maxAttempts = 3
                val maxSkips = 8
                val dlDeadlineMs = safeUptimeMillis() + 1600L
                val baseCandidates = if (pkg == PKG_XIAOHONGSHU && xhsPlayerBoundUrls.isNotEmpty()) {
                    // Strictly prioritize view-bound XHS RedPlayerView URLs over unrelated feed/note URLs
                    xhsPlayerBoundUrls
                } else {
                    foundUrls.filter {
                        it.codecHint != CodecHint.UNPLAYABLE &&
                            isLikelyLivePhotoVideoUrl(it.url)
                    }
                }
                val orderedCandidates = baseCandidates
                    .sortedWith(
                        compareByDescending<CandidateUrl> { isVideoCachedInMemory(canonicalMediaCacheKey(pkg, it.url)) }
                            .thenByDescending { it.priority }
                            .thenBy { codecDownloadRank(it.codecHint) }
                            .thenBy { if (isDouyinPkg) douyinResolutionDownloadRank(it.url) else 0 }
                    )
                    .distinctBy { it.url }

                var attemptsUsed = 0
                var skippedCount = 0
                for (cu in orderedCandidates) {
                    if (attemptsUsed >= maxAttempts || skippedCount >= maxSkips) break
                    if (isCancelled() || safeUptimeMillis() > dlDeadlineMs) break
                    val key = canonicalMediaCacheKey(pkg, cu.url)
                    if (key in rejectedContentKeys) continue
                    val isExactBound = douyinExactBound || cu.priority >= 80 || cu.url in viewBoundUrlStrings
                    val checkW = if (isExactBound) 0 else viewW
                    val checkH = if (isExactBound) 0 else viewH
                    val maxDur = if (isExactBound) MAX_EXACT_BOUND_DURATION_MS else MAX_DURATION_MS
                    var err = ""
                    val downloaded = downloadAndValidateVideoUrl(appCtx, pkg, cu.url, checkW, checkH, isCancelled, maxDurationMs = maxDur) {
                        err = it
                        lastDlErr = it
                    }
                    if (downloaded != null) {
                        matchedMp4Bytes = downloaded.first
                        matchedCanonicalKey = key
                        matchedSource = "dl:${matchedCanonicalKey.takeLast(12)}(${downloaded.second})"
                        isMp4ViewBound = isExactBound
                        break
                    } else if (err == "tooBig" || err == "notMp4" || err.startsWith("codec:")) {
                        if (err.startsWith("codec:")) rejectedContentKeys += key
                        skippedCount++
                    } else {
                        if (err.startsWith("meta") || err.startsWith("cachedMeta")) {
                            rejectedContentKeys += key
                        }
                        attemptsUsed++
                    }
                }
            }
        }

        if (matchedMp4Bytes == null && matchedMp4File == null) {
            if (evidence) {
                val dyMapSize = synchronized(douyinVidMapLock) { douyinPlayableUrlsByVid.size }
                val dyCovSize = synchronized(douyinVidMapLock) { douyinCoverTokenMap.size }
                val dyDbgSuffix = if (isDouyinPkg && dyCovSize == 0) {
                    " dyDbg=tok:${douyinOwnCoverTokens.size},fresco:$dyFrescoUriCount,surf:$dySurfHit,ius:$dySlideIusHit,tags:$dyTagCount"
                } else {
                    ""
                }
                val caDbgSuffix = if (pkg == PKG_COOLAPK) {
                    " caDbg=cls:${view.javaClass.simpleName},act:${activity?.javaClass?.simpleName ?: "-"},cmt:$isCoolapkComment,own:${coolapkOwnUrls.size}"
                } else {
                    ""
                }
                xposedRef?.let {
                    XposedReflect.logInfo(
                        it,
                        TAG,
                        "miss pkg=$pkg ev=true cands=${mp4Candidates.size} skipCodec=$skippedUnplayableCodecs " +
                            "urls=${foundUrls.size} vUrls=${viewBoundUrls.size} recent=${recentSnapshot.size} " +
                            "dirs=${cacheDirs.size} vids=${discoveredDouyinVids.size} dyMap=$dyMapSize " +
                            "dyCov=$dyCovSize cmt=$isDouyinComment exact=$douyinExactBound " +
                            "lpStatic=${coolapkStaticUrls.size} dlErr=$lastDlErr cacheRej=$lastCacheRej$dyDbgSuffix$caDbgSuffix"
                    )
                }
            }
            return null
        }

        // CoolApk: try locating cover JPEG from image_cache via staticUrl
        if (pkg == PKG_COOLAPK && coolapkStaticUrls.isNotEmpty()) {
            findCoolapkCoverInImageCache(appCtx, coolapkStaticUrls)?.let { viewOwnCoverFiles += it }
        }

        // Layer 3: resolve crisp non-uniform cover JPEG bytes (ALWAYS prefer touchedView FIRST!)
        val hasMatchedMp4 = matchedMp4Bytes != null || matchedMp4File != null
        val resolvedCover = resolveCoverWithSource(
            appCtx = appCtx,
            pkg = pkg,
            primaryView = coverViewForHint,
            touchedView = view,
            overlappingPlayers = overlappingPlayers,
            siblingCoverImages = siblingCoverImages,
            viewOwnCoverFiles = viewOwnCoverFiles,
            coverJpegCandidates = coverJpegCandidates,
            coverBitmapHint = coverBitmapHint,
            mp4Bytes = matchedMp4Bytes,
            mp4File = matchedMp4File,
            mp4ValidLen = matchedMp4ValidLen,
            allowMp4KeyframeFallback = shouldAllowMp4KeyframeFallback(isMp4ViewBound, hasMatchedMp4) &&
                !(isDouyinPkg && !isMp4ViewBound),
            isMp4ViewBound = isMp4ViewBound,
            isCancelled = isCancelled
        ) ?: run {
            xposedRef?.let {
                XposedReflect.logInfo(
                    it,
                    TAG,
                    "miss-cover pkg=$pkg src=$matchedSource mp4=${matchedMp4Bytes?.size ?: matchedMp4ValidLen} covers=${coverJpegCandidates.size}"
                )
            }
            return null
        }
        val coverJpeg = resolvedCover.bytes

        val muxed = if (matchedMp4File != null) {
            MotionPhotoMuxer.muxFromFile(coverJpeg, matchedMp4File, matchedMp4ValidLen)
        } else {
            MotionPhotoMuxer.mux(coverJpeg, matchedMp4Bytes!!)
        } ?: return null

        val finalResult = LivePhotoResult(muxed, "mux:$matchedSource")
        val storeKey = when {
            earlyIdentityKey.isNotEmpty() -> earlyIdentityKey
            isDouyinPkg && douyinOwnCoverTokens.isNotEmpty() && matchedCanonicalKey.isNotEmpty() ->
                "$matchedCanonicalKey|cov:${douyinOwnCoverTokens.sorted().joinToString(",")}"
            else -> matchedCanonicalKey
        }
        if (storeKey.isNotEmpty()) {
            storeCachedLivePhotoResult(pkg, storeKey, finalResult)
        }
        xposedRef?.let {
            XposedReflect.logInfo(
                it,
                TAG,
                "hit pkg=$pkg src=$matchedSource cover=${coverJpeg.size} covSrc=${resolvedCover.source} mp4=${matchedMp4Bytes?.size ?: matchedMp4ValidLen} out=${muxed.size}"
            )
        }
        return finalResult
    }

    internal fun extractWeChatFileStem(path: String): String? {
        val clean = path.trim().trimEnd(WECHAT_REF_CHAR)
        val name = clean.substringAfterLast('/')
        if (name.length < 10) return null
        val snsPrefixes = arrayOf(
            "snstblur_src_", "sns_tmpb_", "sns_tmps_", "sns_tmpt_",
            "snsblurt_", "snsblurb_", "sns_live_", "sns_lp_",
            "sighttmp_", "snslp_", "sight_", "snst_", "snsb_", "snsu_", "th_"
        )
        var stem = name.substringBefore('.')
        for (p in snsPrefixes) {
            if (stem.startsWith(p, ignoreCase = true)) {
                stem = stem.substring(p.length)
                break
            }
        }
        stem = stem.removeSuffix("hd").removeSuffix("_lp")
        val minLen = if (clean.contains("/sns/", ignoreCase = true)) 10 else 16
        return stem.takeIf { it.length >= minLen }
    }

    private fun codecDownloadRank(hint: CodecHint): Int = when (hint) {
        CodecHint.PLAYABLE_H264 -> 0
        CodecHint.PLAYABLE_HEVC -> 1
        CodecHint.UNKNOWN -> 2
        CodecHint.UNPLAYABLE -> 9
    }

    internal fun douyinResolutionDownloadRank(url: String): Int {
        val lower = url.lowercase(Locale.ROOT)
        return when {
            lower.contains("540p") || lower.contains("480p") || lower.contains("lower_") ||
                lower.contains("ratio=540") || lower.contains("ratio=480") -> 0
            lower.contains("720p") || lower.contains("normal_") || lower.contains("ratio=720") -> 1
            lower.contains("1080p") || lower.contains("ratio=1080") || lower.contains("2k") ||
                lower.contains("4k") || lower.contains("adapt_lowest_1080") -> 3
            else -> 2
        }
    }

    internal fun isCoolapkViewerActivity(actName: String): Boolean =
        actName.contains("PhotoPreview", ignoreCase = true) ||
            actName.contains("ImageViewer", ignoreCase = true) ||
            actName.contains("PhotoView", ignoreCase = true)

    internal fun isPlayerAreaOversizedForTarget(
        targetArea: Long,
        playerArea: Long,
        screenArea: Long
    ): Boolean {
        if (targetArea <= 0L || playerArea <= 0L) return false
        val isSmallTarget = screenArea > 0L && targetArea * 100L < screenArea * 25L
        return isSmallTarget && playerArea > targetArea * 4L
    }

    private fun selectPrimaryCoverView(touchedView: View, siblingCoverImages: List<View>): View {
        if (touchedView is ImageView || isCustomCoverImageView(touchedView)) return touchedView
        val bestSibling = siblingCoverImages.firstOrNull { iv ->
            (iv is ImageView && iv.drawable != null) || isCustomCoverImageView(iv)
        }
        return bestSibling ?: siblingCoverImages.firstOrNull() ?: touchedView
    }

    private fun isCustomCoverImageView(view: View): Boolean {
        val name = view.javaClass.name
        return name.contains("Drawee") ||
            name.contains("WxImageView") ||
            name.contains("AssembleScaleView") ||
            name.contains("ScaleImageView") ||
            name.contains("ZoomImageView") ||
            name.contains("SubsamplingScaleImageView") ||
            name.contains("MultiTouchImageView") ||
            name.endsWith(".QImageView") ||
            name.endsWith(".QPictureView") ||
            name.endsWith(".QFadeImageView") ||
            name.endsWith(".MaskImageView") ||
            name.endsWith(".TagImageView")
    }

    internal fun scanXhsPlayerStreamUrlsShallow(
        root: Any?,
        maxDepth: Int = 2,
        maxVisited: Int = 48,
        outUrls: MutableSet<String> = LinkedHashSet(4)
    ): Set<String> {
        if (root == null) return outUrls
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun collectFromString(s: String) {
            if (s.length < 16 || s.length > 8192) return
            val lower = s.lowercase(Locale.ROOT)
            if (!lower.contains("xhscdn.com/stream") && !lower.contains("sns-video")) return
            val trimmed = s.trim()
            if (isXhsWarmableVideoUrl(trimmed)) {
                outUrls += trimmed
                return
            }
            for (u in extractUrlsFromText(trimmed)) {
                if (isXhsWarmableVideoUrl(u)) {
                    outUrls += u
                }
            }
        }

        fun walk(raw: Any?, depth: Int) {
            if (raw == null || depth > maxDepth || visited.size >= maxVisited) return
            val obj = when (raw) {
                is Reference<*> -> raw.get() ?: return
                is AtomicReference<*> -> raw.get() ?: return
                is Lazy<*> -> if (raw.isInitialized()) runCatching { raw.value }.getOrNull() ?: return else return
                else -> raw
            }
            if (!visited.add(obj)) return
            when (obj) {
                is String -> {
                    collectFromString(obj)
                    return
                }
                is Uri -> {
                    runCatching { obj.toString() }.getOrNull()?.let { collectFromString(it) }
                    return
                }
                is Number, is Boolean, is File, is Drawable, is Context -> return
                is Array<*> -> {
                    for (i in 0 until min(obj.size, 12)) {
                        walk(obj[i], depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
                is Map<*, *> -> {
                    for (v in obj.values.take(12)) {
                        walk(v, depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
                is Iterable<*> -> {
                    for (item in obj.take(12)) {
                        walk(item, depth + 1)
                        if (visited.size >= maxVisited) return
                    }
                    return
                }
            }
            val cn = obj.javaClass.name
            if (cn.startsWith("java.lang.") || cn.startsWith("android.graphics.") || cn.startsWith("android.content.")) {
                return
            }
            if (depth > 0 && cn.startsWith("android.view.")) return

            var cur: Class<*>? = obj.javaClass
            var hops = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.view.") && hops < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    walk(v, depth + 1)
                    if (visited.size >= maxVisited) return
                }
                cur = cur.superclass
                hops++
            }
        }

        walk(root, 0)
        return outUrls
    }

    private fun inspectXhsRedPlayerView(
        playerView: View,
        outSiblingCovers: MutableList<View>,
        visited: MutableSet<Any>,
        sink: ScanSink
    ) {
        // 1. Direct per-instance WeakHashMap lookup (R8-proof, exact 1-to-1 binding!)
        var foundBound = false
        for (u in lookupXhsPlayerBoundUrls(playerView)) {
            addXhsBoundSource(u, sink.foundFiles, sink.foundUrls)
            foundBound = true
        }
        val cover = (XposedReflect.callMethodOrNull(playerView, "getCoverView") as? View)
            ?: (XposedReflect.getObjectFieldOrNull(playerView, "coverView") as? View)
        if (cover != null && cover !in outSiblingCovers) {
            outSiblingCovers += cover
        }
        val ds = XposedReflect.callMethodOrNull(playerView, "getRedPlayerDataSource")
            ?: XposedReflect.getObjectFieldOrNull(playerView, "redPlayerDataSource")
        if (ds != null) {
            for (u in lookupXhsPlayerBoundUrls(ds)) {
                addXhsBoundSource(u, sink.foundFiles, sink.foundUrls)
                foundBound = true
            }
            scanObjectForMedia(ds, 1, visited, sink)
        }
        val rp = XposedReflect.callMethodOrNull(playerView, "getPlayer")
            ?: XposedReflect.getObjectFieldOrNull(playerView, "redPlayer")
        if (rp != null) {
            for (u in lookupXhsPlayerBoundUrls(rp)) {
                addXhsBoundSource(u, sink.foundFiles, sink.foundUrls)
                foundBound = true
            }
            (XposedReflect.callMethodOrNull(rp, "getPlayUrl") as? String)
                ?.let { inspectStringForMedia(it, sink) }
            (XposedReflect.callMethodOrNull(rp, "getDataSource") as? String)
                ?.let { inspectStringForMedia(it, sink) }
            scanObjectForMedia(rp, 1, visited, sink)
        }
        // 2. Cold-start fallback: when xhsPlayerUrls has no entry for the player/core
        // (e.g. player set data source before hooks attached), run a bounded shallow field scan
        // (depth <= 2) on RedPlayerView/RedVideoView/RedPlayerCore for xhscdn.com/stream / sns-video URLs.
        if (!foundBound) {
            val fallbackUrls = LinkedHashSet<String>(4)
            scanXhsPlayerStreamUrlsShallow(playerView, maxDepth = 2, outUrls = fallbackUrls)
            if (rp != null) {
                scanXhsPlayerStreamUrlsShallow(rp, maxDepth = 2, outUrls = fallbackUrls)
            }
            if (ds != null) {
                scanXhsPlayerStreamUrlsShallow(ds, maxDepth = 2, outUrls = fallbackUrls)
            }
            for (u in fallbackUrls) {
                addXhsBoundSource(u, sink.foundFiles, sink.foundUrls)
            }
        }
    }

    private fun loadCoolapkDbEntriesCached(appCtx: Context): List<CoolapkDbEntry> {
        val nowUptime = safeUptimeMillis()
        synchronized(coolapkDbCacheLock) {
            if (coolapkDbCacheTimeMs > 0L && nowUptime - coolapkDbCacheTimeMs <= COOLAPK_DB_CACHE_TTL_MS) {
                return coolapkDbEntries
            }
        }
        val dbFile = runCatching { appCtx.getDatabasePath("video_url_db") }.getOrNull()
        if (dbFile == null || !dbFile.isFile) return emptyList()

        val loaded = ArrayList<CoolapkDbEntry>(16)
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            db.rawQuery(
                "SELECT staticUrl, dynamicUrl, expirationTimestamp FROM video_url_cache ORDER BY expirationTimestamp DESC LIMIT 32",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val stat = c.getString(0).orEmpty()
                    val dyn = c.getString(1).orEmpty()
                    val exp = c.getLong(2)
                    if (dyn.isNotBlank() && isLikelyLivePhotoVideoUrl(dyn)) {
                        loaded += CoolapkDbEntry(stat, dyn, exp)
                    }
                }
            }
        } catch (_: Throwable) {
            // DB may be busy or schema changed; safely ignore
        } finally {
            runCatching { db?.close() }
        }
        synchronized(coolapkDbCacheLock) {
            coolapkDbCacheTimeMs = nowUptime
            coolapkDbEntries = loaded
        }
        return loaded
    }

    private fun sha256HexLocal(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    internal fun selectCoolapkLivePicCandidates(
        appCtx: Context,
        staticUrls: Set<String>,
        ownStaticUrls: Set<String>,
        viewW: Int,
        viewH: Int
    ): Set<String> {
        if (ownStaticUrls.isNotEmpty()) return ownStaticUrls
        if (staticUrls.size <= 1) return staticUrls
        // Multi-photo container (e.g. Feed.picArr): prefer entries whose image_cache SHA-256 exists or @WxH matches view aspect ratio
        val imgCache = File(appCtx.cacheDir, "image_cache")
        if (imgCache.isDirectory) {
            val cacheMatched = staticUrls.filterTo(LinkedHashSet()) { url ->
                File(imgCache, "${sha256HexLocal(url)}.1").isFile
            }
            if (cacheMatched.size == 1) return cacheMatched
        }
        if (viewW > 0 && viewH > 0) {
            val arMatched = staticUrls.filterTo(LinkedHashSet()) { url ->
                val dims = parseCoolapkLivePicDimensions(url) ?: return@filterTo false
                isAspectRatioCompatible(viewW, viewH, dims.first, dims.second, 0)
            }
            if (arMatched.isNotEmpty()) return arMatched
        }
        return staticUrls
    }

    private fun resolveCoolapkDynamicUrls(
        appCtx: Context,
        staticUrls: Set<String>,
        ownStaticUrls: Set<String>,
        recentSnapshot: List<RecordedVideoSource>,
        outUrls: MutableSet<CandidateUrl>
    ) {
        val exactTargets = HashSet<String>(staticUrls.size * 2)
        val normTargets = HashSet<String>(staticUrls.size * 2)
        val ownExact = HashSet<String>(ownStaticUrls.size * 2)
        val ownNorm = HashSet<String>(ownStaticUrls.size * 2)
        for (s in staticUrls) {
            val base = s.substringBefore('?')
            exactTargets += s
            exactTargets += base
            normalizeCoolapkLivePicKey(s)?.let { normTargets += it }
        }
        for (s in ownStaticUrls) {
            ownExact += s
            ownExact += s.substringBefore('?')
            normalizeCoolapkLivePicKey(s)?.let { ownNorm += it }
        }

        // 1. Check in-memory hooked map first (exact + normalized key)
        synchronized(coolapkMapLock) {
            for (s in staticUrls) {
                val base = s.substringBefore('?')
                val norm = normalizeCoolapkLivePicKey(s)
                val isOwn = s in ownExact || base in ownExact || (norm != null && norm in ownNorm)
                val prio = if (isOwn) 90 else 60
                coolapkStaticToDynamic[s]?.let {
                    outUrls += CandidateUrl(it, CodecHint.UNKNOWN, priority = prio)
                }
                coolapkStaticToDynamic[base]?.let {
                    outUrls += CandidateUrl(it, CodecHint.UNKNOWN, priority = prio)
                }
                if (norm != null) {
                    coolapkStaticToDynamic[norm]?.let {
                        outUrls += CandidateUrl(it, CodecHint.UNKNOWN, priority = prio)
                    }
                }
            }
        }

        // 2. Check recent hooked CoolApk .mp4 URLs via normalized key
        for (rec in recentSnapshot) {
            val dyn = rec.pathOrUrl
            if (!dyn.startsWith("http", ignoreCase = true) || !dyn.contains("coolapk", ignoreCase = true)) continue
            val normDyn = normalizeCoolapkLivePicKey(dyn) ?: continue
            if (normDyn in normTargets) {
                val prio = if (normDyn in ownNorm) 88 else 60
                outUrls += CandidateUrl(dyn, CodecHint.UNKNOWN, priority = prio)
            }
        }

        // 3. Query cached CoolApk SQLite `video_url_db` (`video_url_cache` table)
        // Strictly require explicit staticUrl / normalized-key match — NEVER fall back to an arbitrary top DB row!
        if (staticUrls.isEmpty()) return
        val entries = loadCoolapkDbEntriesCached(appCtx)
        if (entries.isEmpty()) return

        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L

        for (entry in entries) {
            val eBase = entry.staticUrl.substringBefore('?')
            val eNorm = normalizeCoolapkLivePicKey(entry.staticUrl)
            val matched = entry.staticUrl in exactTargets ||
                eBase in exactTargets ||
                (eNorm != null && eNorm in normTargets)
            if (matched) {
                val isOwn = entry.staticUrl in ownExact ||
                    eBase in ownExact ||
                    (eNorm != null && eNorm in ownNorm)
                val notExpired = isCoolapkTimestampFresh(entry.expirationTimestamp, nowSec, nowMs)
                val prio = when {
                    isOwn && notExpired -> 85
                    !isOwn && notExpired -> 60
                    else -> 25
                }
                outUrls += CandidateUrl(entry.dynamicUrl, CodecHint.UNKNOWN, priority = prio)
            }
        }
    }

    private fun isCoolapkTimestampFresh(exp: Long, nowSec: Long, nowMs: Long): Boolean {
        if (exp <= 0L) return true
        return if (exp > 10_000_000_000L) exp > nowMs else exp > nowSec
    }

    private fun findCoolapkCoverInImageCache(appCtx: Context, staticUrls: Set<String>): File? {
        val imgCache = File(appCtx.cacheDir, "image_cache")
        if (!imgCache.isDirectory) return null
        val needles = staticUrls.map { it.substringAfterLast('/').substringBefore('?') }.filter { it.length >= 12 }
        if (needles.isEmpty()) return null
        val files = imgCache.listFiles { f -> f.isFile && f.name.endsWith(".0") && f.length() in 64L..8192L }
            ?: return null
        val recent = files.sortedByDescending { it.lastModified() }.take(30)
        for (meta in recent) {
            val headText = runCatching {
                meta.inputStream().use { inp ->
                    val buf = ByteArray(min(meta.length().toInt(), 512))
                    val n = inp.read(buf)
                    if (n > 0) String(buf, 0, n, Charsets.ISO_8859_1) else ""
                }
            }.getOrDefault("")
            if (needles.any { headText.contains(it) }) {
                val body = File(imgCache, meta.name.removeSuffix(".0") + ".1")
                if (body.isFile && body.length() in MIN_COVER_JPEG_BYTES.toLong()..(12L * 1024L * 1024L)) {
                    return body
                }
            }
        }
        return null
    }

    private fun hasLivePhotoEvidence(
        target: View,
        pkg: String,
        outOverlappingPlayers: MutableList<View>,
        outSiblingCovers: MutableList<View>
    ): Boolean {
        val targetRect = Rect()
        val hasTargetRect = target.getGlobalVisibleRect(targetRect) && !targetRect.isEmpty
        var foundEvidence = hasLivePhotoKeywordInView(target)
        val targetIsPlayer = target is TextureView || target is SurfaceView || isPlayerLikeView(target)
        if (targetIsPlayer) {
            outOverlappingPlayers += target
            foundEvidence = true
        }
        if (!hasTargetRect) return foundEvidence

        val targetArea = targetRect.width().toLong() * targetRect.height().toLong()
        val dm = target.resources?.displayMetrics
        val screenArea = if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
            dm.widthPixels.toLong() * dm.heightPixels.toLong()
        } else {
            0L
        }
        val seenViews = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        seenViews += target
        val goneXhsPlayers = ArrayList<View>(2)
        val isDouyinPkg = pkg == PKG_DOUYIN || pkg == PKG_DOUYIN_LITE

        fun searchSubtree(node: View, depth: Int, parentUp: Int) {
            if (depth > 4 || !seenViews.add(node)) return
            // Never cross into another pager/list item container
            if (depth > 0 && isPagerOrListContainer(node)) return
            val isVisible = node.visibility == View.VISIBLE && node.alpha > 0.05f
            if (isVisible && hasLivePhotoKeywordInView(node)) {
                foundEvidence = true
            }
            val isPlayer = node is TextureView || node is SurfaceView || isPlayerLikeView(node)
            val isCoverImg = node is ImageView || isCustomCoverImageView(node)

            // Require View.VISIBLE + alpha > 0.05f + visible on-screen overlap >= 40% for players
            // (eliminates false evidence from INVISIBLE/recycled feed players in Douyin/XHS!).
            // Reject fullscreen background feed players overlapping small comment stickers (`playerArea > targetArea * 4`).
            if (isPlayer && isVisible) {
                val nr = Rect()
                if (node.getGlobalVisibleRect(nr) && !nr.isEmpty && node.width >= 64 && node.height >= 64) {
                    val ix = max(0, min(targetRect.right, nr.right) - max(targetRect.left, nr.left))
                    val iy = max(0, min(targetRect.bottom, nr.bottom) - max(targetRect.top, nr.top))
                    val interArea = ix.toLong() * iy.toLong()
                    val playerArea = nr.width().toLong() * nr.height().toLong()
                    if (targetArea > 0L &&
                        interArea * 100L >= targetArea * 40L &&
                        !isPlayerAreaOversizedForTarget(targetArea, playerArea, screenArea)
                    ) {
                        outOverlappingPlayers += node
                        foundEvidence = true
                    }
                }
            } else if ((pkg == PKG_XIAOHONGSHU || pkg == PKG_WECHAT) &&
                (node.visibility == View.GONE || (pkg == PKG_WECHAT && node.visibility == View.INVISIBLE)) &&
                parentUp <= 1 &&
                goneXhsPlayers.size < 2 &&
                isPlayerLikeView(node)
            ) {
                // XHS marks RedPlayerView GONE after autoplay completes; only accept if direct sibling (up <= 1)
                // overlapping >= 60% of the slide (or collapsed 0x0 inside the same slide container) AND later
                // confirmed by per-instance WeakHashMap URL binding or a visible Live badge.
                if (node.width >= 64 && node.height >= 64) {
                    val loc = IntArray(2)
                    node.getLocationOnScreen(loc)
                    val nr = Rect(loc[0], loc[1], loc[0] + node.width, loc[1] + node.height)
                    val ix = max(0, min(targetRect.right, nr.right) - max(targetRect.left, nr.left))
                    val iy = max(0, min(targetRect.bottom, nr.bottom) - max(targetRect.top, nr.top))
                    val interArea = ix.toLong() * iy.toLong()
                    if (targetArea > 0L && interArea * 100L >= targetArea * 60L) {
                        goneXhsPlayers += node
                    }
                } else if (node.width == 0 && node.height == 0) {
                    goneXhsPlayers += node
                }
            } else if (isCoverImg && outSiblingCovers.size < 4 && node.width >= 64 && node.height >= 64) {
                // Require VISIBLE + alpha > 0.05f when target is not a player (prevents recycled GONE/INVISIBLE
                // sibling covers from hijacking static slides); allow INVISIBLE cover ONLY in direct sibling
                // container (parentUp <= 1) when target itself is an active playing player surface.
                val coverEligible = if (targetIsPlayer && parentUp <= 1) {
                    node.visibility != View.GONE
                } else {
                    isVisible
                }
                if (coverEligible) {
                    val nr = Rect()
                    val hasRect = if (isVisible) {
                        node.getGlobalVisibleRect(nr) && !nr.isEmpty
                    } else {
                        val loc = IntArray(2)
                        node.getLocationOnScreen(loc)
                        nr.set(loc[0], loc[1], loc[0] + node.width, loc[1] + node.height)
                        !nr.isEmpty
                    }
                    if (hasRect) {
                        val ix = max(0, min(targetRect.right, nr.right) - max(targetRect.left, nr.left))
                        val iy = max(0, min(targetRect.bottom, nr.bottom) - max(targetRect.top, nr.top))
                        val interArea = ix.toLong() * iy.toLong()
                        if (targetArea > 0L && interArea * 100L >= targetArea * 40L) {
                            outSiblingCovers += node
                        }
                    }
                }
            }

            if (node is ViewGroup && depth < 4) {
                val count = min(node.childCount, 24)
                for (i in 0 until count) {
                    val child = node.getChildAt(i) ?: continue
                    searchSubtree(child, depth + 1, parentUp)
                }
            }
        }

        val maxUp = if (isDouyinPkg || pkg == PKG_XIAOHONGSHU) 3 else 4
        var cur: ViewGroup? = target.parent as? ViewGroup
        var prev: View = target
        var up = 0
        while (cur != null && up < maxUp) {
            // Stop BEFORE crossing into ViewPager / RecyclerView so we never inspect adjacent slides/posts!
            if (isPagerOrListContainer(cur)) break
            if (cur.visibility == View.VISIBLE && hasLivePhotoKeywordInView(cur)) {
                foundEvidence = true
            }
            val count = min(cur.childCount, 24)
            for (i in 0 until count) {
                val child = cur.getChildAt(i) ?: continue
                if (child === prev || child === target) continue
                searchSubtree(child, 0, up)
            }
            val curArea = cur.width.toLong() * cur.height.toLong()
            if (screenArea > 0L && curArea >= screenArea && up >= 1) {
                break
            }
            prev = cur
            cur = cur.parent as? ViewGroup
            up++
        }
        if (outOverlappingPlayers.isEmpty() && goneXhsPlayers.isNotEmpty()) {
            val boundGonePlayers = goneXhsPlayers.filter { lookupXhsPlayerBoundUrls(it).isNotEmpty() }
            if (boundGonePlayers.isNotEmpty()) {
                outOverlappingPlayers.addAll(boundGonePlayers)
                foundEvidence = true
            } else if (foundEvidence) {
                outOverlappingPlayers.addAll(goneXhsPlayers)
            }
        }
        return foundEvidence
    }

    private fun isPlayerLikeView(view: View): Boolean = isPlayerLikeClassName(view.javaClass.name)

    private fun isPlayerLikeClassName(clsName: String): Boolean {
        val name = clsName.lowercase(Locale.ROOT)
        return name.contains("playerview") ||
            name.contains("videoview") ||
            name.contains("livephoto") ||
            name.contains("redplayer") ||
            name.contains("redvideo") ||
            name.contains("flexiblevideo") ||
            name.contains("mmlivephoto")
    }

    private fun hasLivePhotoKeywordInView(view: View): Boolean {
        if (containsLivePhotoKeyword(view.javaClass.name)) return true
        val desc = view.contentDescription?.toString()
        if (!desc.isNullOrBlank() && containsLivePhotoKeyword(desc)) return true
        if (view is TextView) {
            val txt = view.text?.toString()?.trim()
            if (!txt.isNullOrBlank() && txt.length <= 24 &&
                (containsLivePhotoKeyword(txt) || txt.equals("live", ignoreCase = true))
            ) {
                return true
            }
        }
        val tagStr = view.tag?.toString()
        if (!tagStr.isNullOrBlank() && tagStr.length <= 96 && containsLivePhotoKeyword(tagStr)) return true
        if (view.id != View.NO_ID) {
            val entry = runCatching { view.resources?.getResourceEntryName(view.id) }.getOrNull()
            if (!entry.isNullOrBlank()) {
                val lower = entry.lowercase(Locale.ROOT)
                if (containsLivePhotoKeyword(lower) ||
                    ((lower.contains("live_badge") || lower.contains("live_tag") || lower.contains("live_icon")) &&
                        !lower.contains("live_room") && !lower.contains("live_stream"))
                ) {
                    return true
                }
            }
        }
        return false
    }

    internal fun containsLivePhotoKeyword(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return lower.contains("livephoto") ||
            lower.contains("live_photo") ||
            lower.contains("livepic") ||
            lower.contains("motionphoto") ||
            lower.contains("motion_photo") ||
            text.contains("实况")
    }

    internal fun isVideoCacheFileName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (lower.endsWith("-map") || lower.endsWith(".mdlnodeconf") || lower.endsWith(".mp3") || lower.endsWith(".m4a")) {
            return false
        }
        return lower.endsWith(".mp4") ||
            lower.endsWith(".mdl") ||
            lower.endsWith(".exo") ||
            lower.endsWith(".v3.exo") ||
            lower.endsWith(".jpg_lp") ||
            lower.endsWith("_lp") ||
            lower.startsWith("stream_")
    }

    internal fun isJpegSoiBytes(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()

    internal fun isCoolapkLivePicStaticUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        val path = lower.substringBefore('?').substringBefore('#')
        if (path.endsWith(".mp4") || path.endsWith(".mov")) return false
        val cleanPath = COOLAPK_THUMB_SUFFIX_REGEX.replace(path, "")
        return lower.contains("coolapk") && lower.contains("livepic") &&
            (cleanPath.endsWith(".jpg") || cleanPath.endsWith(".jpeg") || cleanPath.endsWith(".png") || cleanPath.endsWith(".webp"))
    }

    internal fun extractCoolapkLivePicStaticUrl(text: String): String? =
        COOLAPK_LIVEPIC_STATIC_REGEX.find(text)?.value

    internal fun isAudioOnlyUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase(Locale.ROOT)
        val path = lower.substringBefore('?').substringBefore('#')
        if (path.endsWith(".m4a") || path.endsWith(".mp3") || path.endsWith(".aac") ||
            path.endsWith(".ogg") || path.endsWith(".flac") || path.endsWith(".wav") ||
            path.endsWith(".m4s")
        ) {
            return true
        }
        return lower.contains(".m4a") ||
            lower.contains(".mp3") ||
            lower.contains("/audio") ||
            lower.contains("bgm") ||
            lower.contains("music") ||
            lower.contains("audio_only") ||
            lower.contains("only_audio=1") ||
            lower.contains("mime_type=audio") ||
            lower.contains("content_type=audio") ||
            lower.contains("media_type=audio") ||
            lower.contains("type=audio") ||
            lower.contains("ftype=audio")
    }

    internal fun isLikelyLivePhotoVideoUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (isAudioOnlyUrl(lower)) return false
        val path = lower.substringBefore('?').substringBefore('#')

        // Explicitly reject non-video image / audio / manifest assets
        if (lower.contains("sns-webpic") ||
            lower.contains("sns-img") ||
            lower.contains("sns-avatar") ||
            lower.contains("ci.xiaohongshu.com") ||
            lower.contains("picasso-static") ||
            lower.contains("avatar.coolapk.com") ||
            lower.contains("douyinpic.com") ||
            lower.contains("byteimg.com") ||
            lower.contains("tplv-")
        ) {
            return false
        }
        if (path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") ||
            path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".heic") ||
            path.endsWith(".heif") || path.endsWith(".avif") || path.endsWith(".svg") ||
            path.endsWith(".image") ||
            path.endsWith(".ico") || path.endsWith(".css") || path.endsWith(".js") ||
            path.endsWith(".html") || path.endsWith(".json") || path.endsWith(".m3u8") ||
            path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".m4s")
        ) {
            return false
        }

        return path.endsWith(".mp4") ||
            path.endsWith(".mov") ||
            path.endsWith(".m4v") ||
            lower.contains(".mp4?") ||
            lower.contains("sns-video") ||
            lower.contains("xhscdn.com/stream") ||
            lower.contains("douyinvod") ||
            lower.contains("ixigua") ||
            lower.contains("zjcdn") ||
            lower.contains("bytevcloud") ||
            lower.contains("video") ||
            lower.contains("livephoto") ||
            lower.contains("live_photo") ||
            lower.contains("stream_") ||
            lower.contains("mmsns.qpic.cn") ||
            lower.contains("shmmsns.qpic.cn") ||
            lower.contains("szmmsns.qpic.cn") ||
            lower.contains("vweixinf.tc.qq.com")
    }

    internal fun classifyCodecHint(text: String): CodecHint {
        if (text.isBlank()) return CodecHint.UNKNOWN
        val lower = text.lowercase(Locale.ROOT)
        if (lower.contains("bytevc2") ||
            lower.contains("bvc2") ||
            lower.contains("vvc1") ||
            lower.contains("vvi1") ||
            lower.contains("h266") ||
            lower.contains("_vvc_") ||
            lower.contains("rvc1") ||
            lower.contains("codec_type=2") ||
            lower.contains("is_bytevc1=2")
        ) {
            return CodecHint.UNPLAYABLE
        }
        if (lower.contains("bytevc1") ||
            lower.contains("hvc1") ||
            lower.contains("hev1") ||
            lower.contains("h265") ||
            lower.contains("hevc") ||
            lower.contains("is_bytevc1=1")
        ) {
            return CodecHint.PLAYABLE_HEVC
        }
        if (lower.contains("h264") ||
            lower.contains("avc1") ||
            lower.contains("avc3") ||
            lower.contains("_avc_")
        ) {
            return CodecHint.PLAYABLE_H264
        }
        return CodecHint.UNKNOWN
    }

    internal fun extractDouyinVideoId(text: String): String? {
        if (text.length < 20) return null
        return DOUYIN_VID_REGEX.find(text)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)
    }

    internal fun extractUrlsFromText(text: String): List<String> {
        if (text.length < 10) return emptyList()
        val normalized = if (text.contains("\\/")) text.replace("\\/", "/") else text
        val out = LinkedHashSet<String>(8)
        for (m in URL_EXTRACT_REGEX.findAll(normalized)) {
            val u = m.value.trimEnd(',', ';', '"', '\'', '}', ']')
            if (u.length >= 12) out += u
            if (out.size >= 16) break
        }
        return out.toList()
    }

    internal fun parseXhsCacheMap(text: String): XhsCacheMapInfo? {
        if (text.isBlank()) return null
        var total = -1L
        var cached = -1L
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("total_file_size:")) {
                total = t.substringAfter(':').trim().toLongOrNull() ?: total
            } else if (t.startsWith("cache_file_size:")) {
                cached = t.substringAfter(':').trim().toLongOrNull() ?: cached
            }
        }
        if (total <= 0L && cached <= 0L) return null
        return XhsCacheMapInfo(totalFileSize = total, cacheFileSize = cached)
    }

    internal fun deriveWeChatLivePhotoVideoPaths(imagePath: String): List<String> {
        val clean = imagePath.trim().trimEnd(WECHAT_REF_CHAR)
        if (clean.isBlank() || !clean.startsWith("/")) return emptyList()
        val out = LinkedHashSet<String>(4)
        if (clean.endsWith("_lp", ignoreCase = true)) {
            out += clean
            return out.toList()
        }
        out += "${clean}_lp"
        val parent = clean.substringBeforeLast('/', "")
        val name = clean.substringAfterLast('/')
        if (name.startsWith("th_") && name.length > 6) {
            val stem = name.removePrefix("th_").removeSuffix("hd").substringBefore('.')
            if (parent.isNotEmpty() && stem.length >= 16) {
                out += "$parent/$stem.jpg_lp"
            }
        } else if (!name.endsWith(".jpg", ignoreCase = true) && !name.contains('.')) {
            out += "$clean.jpg_lp"
        }
        return out.toList()
    }

    private fun deriveWeChatCoverFromLpPath(lpPath: String): File? {
        if (!lpPath.endsWith("_lp", ignoreCase = true)) return null
        val base = lpPath.dropLast(3)
        val direct = File(base)
        if (direct.isFile && hasJpegSoiOnDisk(direct)) return direct
        // Handle WeChat WFS `.jpg⌖` ref pointer -> `image2/.ref/<uuid[0]>/<uuid>`
        val refPointer = File("$base$WECHAT_REF_CHAR")
        if (refPointer.isFile && refPointer.length() in 16L..128L) {
            val uuid = runCatching { refPointer.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
            if (uuid.length >= 16) {
                val image2Dir = findAncestorNamed(refPointer, "image2")
                if (image2Dir != null) {
                    val refTarget = File(File(File(image2Dir, ".ref"), uuid.substring(0, 1)), uuid)
                    if (refTarget.isFile && hasJpegSoiOnDisk(refTarget)) {
                        return refTarget
                    }
                }
            }
        }
        return null
    }

    private fun findAncestorNamed(file: File, dirName: String): File? {
        var cur = file.parentFile
        var steps = 0
        while (cur != null && steps < 6) {
            if (cur.name == dirName) return cur
            cur = cur.parentFile
            steps++
        }
        return null
    }

    internal fun parseDouyinMdlNodeConf(bytes: ByteArray): DouyinMdlConfInfo? {
        if (bytes.size < 0x40) return null
        // Verify `ttmd` magic at offset 0x00..0x03
        if (bytes[0] != 't'.code.toByte() ||
            bytes[1] != 't'.code.toByte() ||
            bytes[2] != 'm'.code.toByte() ||
            bytes[3] != 'd'.code.toByte()
        ) {
            return null
        }
        val totalSize = readU64Le(bytes, 0x10)
        if (totalSize <= 0L || totalSize > 512L * 1024L * 1024L) return null
        val cachedAt38 = readU64Le(bytes, 0x38)
        val cachedAt40 = if (bytes.size >= 0x48) readU64Le(bytes, 0x40) else cachedAt38
        val cachedBytes = when {
            cachedAt38 in 0L..totalSize -> cachedAt38
            cachedAt40 in 0L..totalSize -> cachedAt40
            cachedAt38 > totalSize && cachedAt40 in 0L..totalSize -> cachedAt40
            else -> max(0L, min(cachedAt38, cachedAt40))
        }
        return DouyinMdlConfInfo(totalSize = totalSize, cachedBytes = cachedBytes)
    }

    private fun readU64Le(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24) or
            ((buf[off + 4].toLong() and 0xFFL) shl 32) or
            ((buf[off + 5].toLong() and 0xFFL) shl 40) or
            ((buf[off + 6].toLong() and 0xFFL) shl 48) or
            ((buf[off + 7].toLong() and 0xFFL) shl 56)

    private fun readDouyinMdlConfInfo(mdlFile: File): DouyinMdlConfInfo? {
        val absPath = mdlFile.absolutePath
        val basePath = if (absPath.endsWith(".mdl", ignoreCase = true)) {
            absPath.dropLast(4)
        } else {
            absPath
        }
        val confFile = File("$basePath.mdlnodeconf").takeIf { it.isFile }
            ?: File("$absPath.mdlnodeconf").takeIf { it.isFile }
            ?: return null
        if (confFile.length() !in 64L..16384L) return null
        val header = runCatching {
            confFile.inputStream().use { inp ->
                val buf = ByteArray(80)
                val n = inp.read(buf)
                if (n > 0) buf.copyOf(n) else ByteArray(0)
            }
        }.getOrNull() ?: return null
        return parseDouyinMdlNodeConf(header)
    }

    private fun readXhsCacheMapInfo(file: File): XhsCacheMapInfo? {
        val mapFile = File("${file.absolutePath}-map")
        if (!mapFile.isFile || mapFile.length() !in 8L..16384L) return null
        return runCatching { parseXhsCacheMap(mapFile.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun isXhsCacheFileComplete(file: File): Boolean {
        val info = readXhsCacheMapInfo(file) ?: return true
        return info.isComplete
    }

    private fun isXhsDiskFilePlayable(file: File): Boolean {
        val mapInfo = readXhsCacheMapInfo(file)
        if (mapInfo != null && !mapInfo.isComplete) return false
        val logicalMax = mapInfo?.totalFileSize?.takeIf { it > 0L } ?: -1L
        return MotionPhotoMuxer.inspectMp4File(file, logicalMax).isPlayableMotionPhotoMp4
    }

    private fun collectVideoCacheDirs(context: Context, pkg: String): List<File> {
        val dirs = LinkedHashSet<File>(10)
        val cache = runCatching { context.cacheDir }.getOrNull()
        val extCache = runCatching { context.externalCacheDir }.getOrNull()
        val filesDir = runCatching { context.filesDir }.getOrNull()
        val extFiles = runCatching { context.getExternalFilesDir(null) }.getOrNull()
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
                // Primary Live Photo cache on XHS 9.x: external Android/data/com.xingin.xhs/files/rescache/live_photo_netcache/preload
                // Avoid adding both parent `live_photo_netcache` and child `preload` (prevents triple FUSE walks).
                var hasXhsPreload = false
                extFiles?.let {
                    val preload = File(it, "rescache/live_photo_netcache/preload")
                    if (preload.isDirectory) {
                        dirs += preload
                        hasXhsPreload = true
                    } else {
                        dirs += File(it, "rescache/live_photo_netcache")
                    }
                }
                if (!hasXhsPreload) {
                    runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { extRoot ->
                        dirs += File(extRoot, "Android/data/$PKG_XIAOHONGSHU/files/rescache/live_photo_netcache/preload")
                    }
                }
                extCache?.let {
                    dirs += File(it, "preload")
                    dirs += File(it, "wk_inner_video/preload")
                    dirs += File(it, "wk_preload/wk_video/preload")
                }
                filesDir?.let {
                    dirs += File(it, "rescache/live_photo_netcache/preload")
                }
                cache?.let {
                    dirs += File(it, "preload")
                }
            }
            PKG_DOUYIN, PKG_DOUYIN_LITE -> {
                cache?.let { dirs += File(it, "cachev2") }
                extCache?.let { dirs += File(it, "cachev2") }
            }
            PKG_WECHAT -> {
                // WeChat uses direct `<path>_lp` & TPPlayer hooks; also include Moments `/sns/` & `/video/` dirs
                // on both internal and external Android/data storage.
                val mmRoots = ArrayList<File>(4)
                filesDir?.parentFile?.let { mmRoots += File(it, "MicroMsg") }
                extFiles?.parentFile?.let { mmRoots += File(it, "MicroMsg") }
                extCache?.let { mmRoots += it }
                for (microMsg in mmRoots) {
                    if (!microMsg.isDirectory) continue
                    microMsg.listFiles()?.forEach { acct ->
                        if (acct.isDirectory && acct.name.length == 32) {
                            File(acct, "sns").takeIf { it.isDirectory }?.let { dirs += it }
                            File(acct, "video").takeIf { it.isDirectory }?.let { dirs += it }
                            File(acct, "livephoto").takeIf { it.isDirectory }?.let { dirs += it }
                            File(acct, "live_photo").takeIf { it.isDirectory }?.let { dirs += it }
                        }
                    }
                }
            }
        }
        val seenCanonical = HashSet<String>(dirs.size)
        return dirs.filter { dir ->
            if (!dir.isDirectory) return@filter false
            val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            seenCanonical.add(canon)
        }
    }

    private fun resolveDouyinCacheKey(cacheKey: String, cacheDirs: List<File>): File? {
        if (cacheKey.length < 8) return null
        for (dir in cacheDirs) {
            val direct = File(dir, "$cacheKey.mdl")
            if (direct.isFile && direct.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) return direct
        }
        return null
    }

    /**
     * Collects video cache files across [cacheDirs] WITHOUT truncating early in arbitrary filesystem order,
     * then returns them sorted newest-first by `lastModified()`. Never opens/reads file contents here.
     */
    internal fun snapshotVideoCacheFiles(cacheDirs: List<File>): List<File> {
        if (cacheDirs.isEmpty()) return emptyList()
        val cacheKey = cacheDirs.joinToString("|") { it.absolutePath }
        val nowMs = safeUptimeMillis()
        synchronized(videoSnapshotCacheLock) {
            val cached = videoSnapshotCache
            if (cached != null && cached.key == cacheKey && (nowMs - cached.savedAtMs) in 0L..1500L) {
                return cached.files
            }
        }
        val out = ArrayList<Pair<File, Long>>(128)
        val maxEntries = 4096
        fun walk(dir: File, depth: Int) {
            if (depth > 2 || !dir.isDirectory || out.size >= maxEntries) return
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (out.size >= maxEntries) return
                if (f.isDirectory) {
                    walk(f, depth + 1)
                } else {
                    val name = f.name
                    if (isVideoCacheFileName(name) && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                        out += f to f.lastModified()
                    }
                }
            }
        }
        for (dir in cacheDirs) {
            walk(dir, 0)
        }
        if (out.size > 1) {
            out.sortByDescending { it.second }
        }
        val sortedFiles = out.map { it.first }
        synchronized(videoSnapshotCacheLock) {
            videoSnapshotCache = CachedVideoSnapshot(cacheKey, nowMs, sortedFiles)
        }
        return sortedFiles
    }

    private fun findDouyinPlayableCacheFileInSnapshot(vid: String, snapshot: List<File>): File? {
        if (vid.length < 16) return null
        var best: File? = null
        var bestRank = 99
        for (f in snapshot) {
            val name = f.name
            if (!name.startsWith(vid, ignoreCase = true) || !name.endsWith(".mdl", ignoreCase = true)) continue
            val hint = classifyCodecHint(name)
            if (hint == CodecHint.UNPLAYABLE) continue
            val conf = readDouyinMdlConfInfo(f)
            if (conf != null && !conf.isComplete) continue
            val rank = codecDownloadRank(hint)
            if (rank < bestRank) {
                best = f
                bestRank = rank
                if (rank == 0) break
            }
        }
        return best
    }

    internal fun resolveUrlInCacheSnapshot(
        url: String,
        cacheDirs: List<File>,
        snapshot: List<File>,
        requireCompleteXhs: Boolean = false
    ): File? {
        val md5 = md5Hex(url)
        val md5NoQuery = if ('?' in url) md5Hex(url.substringBefore('?')) else md5
        for (dir in cacheDirs) {
            for (h in listOf(md5, md5NoQuery)) {
                for (ext in listOf(".mp4", ".mdl", ".exo")) {
                    val f = File(dir, "$h$ext")
                    if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) return f
                }
            }
        }
        val tokens = extractVideoTokensFromUrl(url)
            .map { it.lowercase(Locale.ROOT) }
            .filter { it.length >= 8 }
            .distinct()
        if (tokens.isEmpty()) return null
        val noQueryStem = url.substringBefore('?').substringAfterLast('/').substringBefore('.').lowercase(Locale.ROOT)
        // snapshot is already sorted newest-first. Prefer exact stem match (<hex>_<profile>) and complete XHS -map files
        // before falling back to a bare hex stream ID or incomplete file.
        var bestMatch: File? = null
        var bestScore = -1
        for (f in snapshot) {
            val name = f.name
            if (classifyCodecHint(name) == CodecHint.UNPLAYABLE) continue
            val nameLower = name.lowercase(Locale.ROOT)
            val matchedToken = tokens.firstOrNull { nameLower.contains(it) } ?: continue
            val mapInfo = readXhsCacheMapInfo(f)
            if (requireCompleteXhs && mapInfo != null && !mapInfo.isComplete) continue
            if (!hasMp4HeaderOnDisk(f)) continue
            val isStemMatch = noQueryStem.length >= 8 && nameLower.contains(noQueryStem)
            val hasProfileSuffix = matchedToken.contains('_')
            val isXhsComplete = mapInfo?.isComplete != false
            val score = (if (isXhsComplete) 10 else 0) + (if (isStemMatch) 4 else 0) + (if (hasProfileSuffix) 2 else 0)
            if (score > bestScore) {
                bestScore = score
                bestMatch = f
                if (score >= 16) break
            }
        }
        return bestMatch
    }

    internal data class ExoChunk(
        val id: String,
        val offset: Long,
        val timestamp: Long,
        val file: File
    )

    internal fun groupContiguousExoChunks(files: List<File>): Map<String, List<ExoChunk>> {
        val grouped = LinkedHashMap<String, MutableList<ExoChunk>>()
        for (f in files) {
            val m = EXO_CHUNK_NAME_REGEX.matchEntire(f.name) ?: continue
            val id = m.groupValues[1]
            val offset = m.groupValues[2].toLongOrNull() ?: continue
            val ts = m.groupValues[3].toLongOrNull() ?: 0L
            grouped.getOrPut(id) { ArrayList(3) } += ExoChunk(id, offset, ts, f)
        }
        val result = LinkedHashMap<String, List<ExoChunk>>()
        for ((id, list) in grouped) {
            val sorted = list.sortedWith(compareBy<ExoChunk> { it.offset }.thenByDescending { it.file.length() })
            if (sorted.isNotEmpty() && sorted.first().offset == 0L) {
                result[id] = sorted
            }
        }
        return result
    }

    /**
     * Assembles contiguous (including overlapping) ExoPlayer chunks starting at offset 0 into [outFile].
     * Returns total assembled byte length, or 0L if chunks don't start at 0 or have gaps before [MIN_MP4_BYTES].
     */
    internal fun assembleExoChunksToFile(chunks: List<ExoChunk>, outFile: File): Long {
        if (chunks.isEmpty() || chunks.first().offset != 0L) return 0L
        var expectedOffset = 0L
        val plan = ArrayList<Pair<File, Long>>(chunks.size) // (file, skipBytes)
        for (ch in chunks) {
            val len = ch.file.length()
            if (len <= 0L) continue
            if (ch.offset > expectedOffset) break // gap
            val skip = expectedOffset - ch.offset
            if (skip >= len) continue // completely covered by earlier chunk
            plan += ch.file to skip
            expectedOffset = ch.offset + len
            if (expectedOffset > MAX_MP4_BYTES) return 0L
        }
        if (plan.isEmpty() || expectedOffset !in MIN_MP4_BYTES..MAX_MP4_BYTES) return 0L
        outFile.outputStream().use { out ->
            val buf = ByteArray(16 * 1024)
            for ((file, skip) in plan) {
                RandomAccessFile(file, "r").use { raf ->
                    if (skip > 0L) raf.seek(skip)
                    while (true) {
                        val n = raf.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
        }
        return expectedOffset
    }

    internal fun isExoChunkGroupFresh(
        chunks: List<ExoChunk>,
        nowMs: Long,
        maxAgeMs: Long = EXO_RECENT_WINDOW_MS
    ): Boolean {
        if (chunks.isEmpty()) return false
        for (ch in chunks) {
            val mtime = ch.file.lastModified()
            if (mtime <= 0L || nowMs - mtime > maxAgeMs || mtime > nowMs + 60_000L) {
                return false
            }
            if (ch.timestamp > 0L) {
                val tsMs = if (ch.timestamp < 10_000_000_000L) ch.timestamp * 1000L else ch.timestamp
                if (nowMs - tsMs > maxAgeMs || tsMs > nowMs + 60_000L) {
                    return false
                }
            }
        }
        return true
    }

    private fun tryAssembleRecentExoCacheMp4(
        appCtx: Context,
        exoDir: File,
        viewW: Int,
        viewH: Int,
        isCancelled: () -> Boolean
    ): Pair<ByteArray, String>? {
        val nowMs = System.currentTimeMillis()
        // Collect ALL `.v3.exo` chunks BEFORE filtering by timestamp/mtime
        val allChunks = ArrayList<File>(64)
        val buckets = exoDir.listFiles { it.isDirectory } ?: return null
        for (b in buckets) {
            b.listFiles { f -> f.isFile && f.name.endsWith(".v3.exo") }?.forEach { allChunks += it }
        }
        exoDir.listFiles { f -> f.isFile && f.name.endsWith(".v3.exo") }?.forEach { allChunks += it }
        if (allChunks.isEmpty()) return null
        val groups = groupContiguousExoChunks(allChunks)
            .entries
            .filter { entry -> isExoChunkGroupFresh(entry.value, nowMs, EXO_RECENT_WINDOW_MS) }
            .sortedByDescending { entry -> entry.value.maxOf { it.file.lastModified() } }
            .take(4)

        for ((id, chunks) in groups) {
            if (isCancelled()) return null
            if (!hasMp4HeaderOnDisk(chunks.first().file)) continue
            val tmpFile = runCatching { File.createTempFile("hh_lp_exo_", ".mp4", appCtx.cacheDir) }.getOrNull()
                ?: continue
            try {
                val assembledLen = assembleExoChunksToFile(chunks, tmpFile)
                if (assembledLen !in MIN_MP4_BYTES..MAX_MP4_BYTES) continue
                val inspection = MotionPhotoMuxer.inspectMp4File(tmpFile, assembledLen)
                if (inspection.isPlayableMotionPhotoMp4 &&
                    validateInspectionMetadata(tmpFile, inspection, viewW, viewH)
                ) {
                    val bytes = readExactPrefix(tmpFile, inspection.validByteLength)
                    if (bytes != null) {
                        return bytes to "exo:$id(${inspection.videoCodecFourcc})"
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { tmpFile.delete() }
            }
        }
        return null
    }

    internal fun isAudioOnlyFtypHeader(header: ByteArray): Boolean {
        if (header.size < 12) return false
        if (header[4] != 'f'.code.toByte() ||
            header[5] != 't'.code.toByte() ||
            header[6] != 'y'.code.toByte() ||
            header[7] != 'p'.code.toByte()
        ) {
            return false
        }
        // Reject M4A / M4B / M4P BGM audio containers (common in Douyin 图文 cachev2/)
        return header[8] == 'M'.code.toByte() &&
            header[9] == '4'.code.toByte() &&
            (header[10] == 'A'.code.toByte() || header[10] == 'B'.code.toByte() || header[10] == 'P'.code.toByte())
    }

    private fun hasMp4HeaderOnDisk(file: File): Boolean {
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(16)
                val n = input.read(buf)
                n >= 16 && MotionPhotoMuxer.hasValidMp4Header(buf) && !isAudioOnlyFtypHeader(buf)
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

    private fun readExactPrefix(file: File, validByteLength: Long): ByteArray? {
        val totalLen = file.length()
        val targetLen = if (validByteLength in 16L..totalLen) validByteLength else totalLen
        if (targetLen !in MIN_MP4_BYTES..MAX_MP4_BYTES) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val out = ByteArray(targetLen.toInt())
                raf.readFully(out, 0, out.size)
                out
            }
        }.getOrNull()
    }

    /**
     * Pure-Kotlin MP4 metadata validation using parsed `moov` boxes (`mvhd`/`mdhd`/`tkhd`/`stts`/`stsd`),
     * eliminating temp-file writes and dual `MediaMetadataRetriever` + `MediaExtractor` IPC.
     * Falls back to a single `MediaMetadataRetriever` probe ONLY when `moov` reported `durationMs == 0`.
     */
    internal fun describeMetadataValidationFailure(
        inspection: MotionPhotoMuxer.Mp4Inspection,
        viewW: Int,
        viewH: Int,
        maxDurationMs: Long = MAX_DURATION_MS
    ): String? {
        if (!inspection.isPlayableMotionPhotoMp4) return "unplayable"
        if (inspection.videoWidth > MAX_PLAYABLE_VIDEO_SIDE || inspection.videoHeight > MAX_PLAYABLE_VIDEO_SIDE) {
            return "meta:dim=${inspection.videoWidth}x${inspection.videoHeight}"
        }
        if (inspection.videoFps > 0f && inspection.videoFps > MAX_PLAYABLE_FPS.toFloat()) {
            return "meta:fps=${inspection.videoFps.roundToInt()}"
        }
        if (inspection.durationMs > 0L) {
            if (!isLivePhotoDurationValid(inspection.durationMs, maxDurationMs)) {
                return "meta:dur=${inspection.durationMs}"
            }
            if (viewW > 0 && viewH > 0 && inspection.videoWidth > 0 && inspection.videoHeight > 0) {
                if (!isAspectRatioCompatible(viewW, viewH, inspection.videoWidth, inspection.videoHeight, inspection.rotationDeg)) {
                    val normRot = ((inspection.rotationDeg % 360) + 360) % 360
                    val effW = if (normRot == 90 || normRot == 270) inspection.videoHeight else inspection.videoWidth
                    val effH = if (normRot == 90 || normRot == 270) inspection.videoWidth else inspection.videoHeight
                    return "meta:ar=${viewW}x${viewH}/${effW}x${effH}"
                }
            }
        }
        return null
    }

    internal fun validateInspectionMetadataInMemory(
        inspection: MotionPhotoMuxer.Mp4Inspection,
        viewW: Int,
        viewH: Int,
        maxDurationMs: Long = MAX_DURATION_MS
    ): CachedMp4Meta? {
        if (describeMetadataValidationFailure(inspection, viewW, viewH, maxDurationMs) != null) return null
        if (inspection.durationMs > 0L) {
            return CachedMp4Meta(
                fourcc = inspection.videoCodecFourcc ?: "mp4",
                durationMs = inspection.durationMs,
                width = inspection.videoWidth,
                height = inspection.videoHeight,
                rotation = inspection.rotationDeg
            )
        }
        return null
    }

    private fun validateInspectionMetadata(
        file: File,
        inspection: MotionPhotoMuxer.Mp4Inspection,
        viewW: Int,
        viewH: Int,
        maxDurationMs: Long = MAX_DURATION_MS
    ): Boolean {
        if (!inspection.isPlayableMotionPhotoMp4) return false
        if (inspection.durationMs > 0L) {
            return validateInspectionMetadataInMemory(inspection, viewW, viewH, maxDurationMs) != null
        }
        // Rare fallback when `moov` lacked duration fields: single MMR check directly on disk file (no temp copy!)
        return inspectWithMmrFallback(file, viewW, viewH, inspection.videoCodecFourcc ?: "mp4", maxDurationMs) != null
    }

    private fun downloadAndValidateVideoUrl(
        appCtx: Context,
        pkg: String,
        url: String,
        viewW: Int,
        viewH: Int,
        isCancelled: () -> Boolean,
        maxDurationMs: Long = MAX_DURATION_MS,
        onError: ((String) -> Unit)? = null
    ): Pair<ByteArray, String>? {
        val cacheKey = canonicalMediaCacheKey(pkg, url)
        val cachedBytes = synchronized(downloadCacheLock) { downloadedVideoCache[cacheKey] }
        val cachedMeta = synchronized(downloadCacheLock) { validatedDownloadMeta[cacheKey] }
        if (cachedBytes != null && cachedMeta != null) {
            val cachedReason = when {
                !isLivePhotoDurationValid(cachedMeta.durationMs, maxDurationMs) -> "cachedMeta:dur=${cachedMeta.durationMs}"
                viewW > 0 && viewH > 0 && cachedMeta.width > 0 && cachedMeta.height > 0 &&
                    !isAspectRatioCompatible(viewW, viewH, cachedMeta.width, cachedMeta.height, cachedMeta.rotation) -> {
                    val normRot = ((cachedMeta.rotation % 360) + 360) % 360
                    val effW = if (normRot == 90 || normRot == 270) cachedMeta.height else cachedMeta.width
                    val effH = if (normRot == 90 || normRot == 270) cachedMeta.width else cachedMeta.height
                    "cachedMeta:ar=${viewW}x${viewH}/${effW}x${effH}"
                }
                else -> null
            }
            if (cachedReason == null) {
                return cachedBytes to cachedMeta.fourcc
            }
            onError?.invoke(cachedReason)
            return null
        }

        val bytes = cachedBytes ?: run {
            if (isCancelled()) {
                onError?.invoke("cancel")
                return null
            }
            val waitDeadline = safeUptimeMillis() + 1500L

            fun awaitFuture(target: CompletableFuture<Pair<ByteArray?, String>>): Pair<ByteArray?, String>? {
                while (safeUptimeMillis() < waitDeadline) {
                    if (isCancelled()) {
                        onError?.invoke("cancel")
                        return null
                    }
                    val rem = (waitDeadline - safeUptimeMillis()).coerceIn(1L, 25L)
                    val got = try {
                        target.get(rem, TimeUnit.MILLISECONDS)
                    } catch (_: java.util.concurrent.TimeoutException) {
                        null
                    } catch (_: Throwable) {
                        onError?.invoke("waitEx")
                        return null
                    }
                    if (got != null) return got
                }
                onError?.invoke("waitTimeout")
                return null
            }

            fun startFullDownload(): CompletableFuture<Pair<ByteArray?, String>> {
                val created = CompletableFuture<Pair<ByteArray?, String>>()
                val raced = inFlightDownloads.putIfAbsent(cacheKey, created)
                if (raced != null) return raced
                runCatching {
                    dlExecutor.execute {
                        var trimmedResult: ByteArray? = null
                        var errTag = ""
                        try {
                            val referer = when (pkg) {
                                PKG_COOLAPK -> "https://www.coolapk.com/"
                                else -> null
                            }
                            var downloaded = httpGetMp4Bytes(url, referer, { false }) { errTag = it }
                            if (downloaded == null && referer != null) {
                                downloaded = httpGetMp4Bytes(url, null, { false }) { errTag = it }
                            }
                            if (downloaded != null) {
                                var effectiveBytes: ByteArray = downloaded
                                var inspection = MotionPhotoMuxer.inspectMp4(effectiveBytes)
                                if (!inspection.isPlayableMotionPhotoMp4 &&
                                    inspection.isGalleryPlayableCodec &&
                                    (inspection.isFragmented || inspection.videoSampleCount == 0) &&
                                    effectiveBytes.size <= MAX_DOWNLOAD_BYTES.toInt()
                                ) {
                                    remuxFragmentedMp4Bytes(appCtx, effectiveBytes)?.let { remuxed ->
                                        val remuxedInsp = MotionPhotoMuxer.inspectMp4(remuxed)
                                        if (remuxedInsp.isPlayableMotionPhotoMp4) {
                                            effectiveBytes = remuxed
                                            inspection = remuxedInsp
                                        }
                                    }
                                }
                                if (inspection.isPlayableMotionPhotoMp4) {
                                    val trimmed = if (inspection.validByteLength in 16L until effectiveBytes.size.toLong()) {
                                        effectiveBytes.copyOf(inspection.validByteLength.toInt())
                                    } else {
                                        effectiveBytes
                                    }
                                    val parsedMeta = validateInspectionMetadataInMemory(inspection, 0, 0)
                                    synchronized(downloadCacheLock) {
                                        downloadedVideoCache[cacheKey] = trimmed
                                        if (parsedMeta != null) {
                                            while (validatedDownloadMeta.size >= 32) {
                                                val eldest = validatedDownloadMeta.entries.iterator().next().key
                                                validatedDownloadMeta.remove(eldest)
                                            }
                                            validatedDownloadMeta[cacheKey] = parsedMeta
                                        }
                                    }
                                    trimmedResult = trimmed
                                } else {
                                    errTag = "codec:${MotionPhotoMuxer.describePlayabilityFailure(inspection)}"
                                }
                            }
                        } catch (t: Throwable) {
                            errTag = t.javaClass.simpleName.take(16)
                        } finally {
                            created.complete(trimmedResult to errTag)
                            inFlightDownloads.remove(cacheKey, created)
                        }
                    }
                }.onFailure {
                    created.complete(null to "exec")
                    inFlightDownloads.remove(cacheKey, created)
                }
                return created
            }

            val existing = inFlightDownloads[cacheKey]
            val pair = if (existing != null) {
                val joined = awaitFuture(existing) ?: return null
                if (joined.first == null &&
                    !isCancelled() &&
                    safeUptimeMillis() + 120L < waitDeadline &&
                    (joined.second == "tooBig" || joined.second == "cancel" ||
                        joined.second.startsWith("http") || joined.second.isEmpty())
                ) {
                    awaitFuture(startFullDownload()) ?: return null
                } else {
                    joined
                }
            } else {
                awaitFuture(startFullDownload()) ?: return null
            }

            pair.first ?: run {
                onError?.invoke(pair.second.ifEmpty { "http" })
                return null
            }
        }

        // Fast pure-RAM check from moov-parsed metadata populated during download
        val postMeta = synchronized(downloadCacheLock) { validatedDownloadMeta[cacheKey] }
        if (postMeta != null) {
            val postReason = when {
                !isLivePhotoDurationValid(postMeta.durationMs, maxDurationMs) -> "cachedMeta:dur=${postMeta.durationMs}"
                viewW > 0 && viewH > 0 && postMeta.width > 0 && postMeta.height > 0 &&
                    !isAspectRatioCompatible(viewW, viewH, postMeta.width, postMeta.height, postMeta.rotation) -> {
                    val normRot = ((postMeta.rotation % 360) + 360) % 360
                    val effW = if (normRot == 90 || normRot == 270) postMeta.height else postMeta.width
                    val effH = if (normRot == 90 || normRot == 270) postMeta.width else postMeta.height
                    "cachedMeta:ar=${viewW}x${viewH}/${effW}x${effH}"
                }
                else -> null
            }
            if (postReason == null) {
                return bytes to postMeta.fourcc
            }
            onError?.invoke(postReason)
            return null
        }

        var effectiveBytes = bytes
        var inspection = MotionPhotoMuxer.inspectMp4(effectiveBytes)
        if (!inspection.isPlayableMotionPhotoMp4 &&
            inspection.isGalleryPlayableCodec &&
            (inspection.isFragmented || inspection.videoSampleCount == 0) &&
            effectiveBytes.size <= MAX_DOWNLOAD_BYTES.toInt()
        ) {
            remuxFragmentedMp4Bytes(appCtx, effectiveBytes)?.let { remuxed ->
                val remuxedInsp = MotionPhotoMuxer.inspectMp4(remuxed)
                if (remuxedInsp.isPlayableMotionPhotoMp4) {
                    effectiveBytes = remuxed
                    inspection = remuxedInsp
                    synchronized(downloadCacheLock) {
                        downloadedVideoCache[cacheKey] = effectiveBytes
                    }
                }
            }
        }
        if (!inspection.isPlayableMotionPhotoMp4) {
            onError?.invoke("codec:${MotionPhotoMuxer.describePlayabilityFailure(inspection)}")
            return null
        }
        validateInspectionMetadataInMemory(inspection, viewW, viewH, maxDurationMs)?.let { meta ->
            synchronized(downloadCacheLock) {
                while (validatedDownloadMeta.size >= 32) {
                    val eldest = validatedDownloadMeta.entries.iterator().next().key
                    validatedDownloadMeta.remove(eldest)
                }
                validatedDownloadMeta[cacheKey] = meta
            }
            return effectiveBytes to meta.fourcc
        }
        if (inspection.durationMs > 0L) {
            // `moov` had duration/dims and explicitly failed duration/aspect/fps rules
            onError?.invoke(describeMetadataValidationFailure(inspection, viewW, viewH, maxDurationMs) ?: "meta")
            return null
        }

        // Rare fallback: moov had no duration, run single MMR check
        val tmpFile = runCatching { File.createTempFile("hh_lp_", ".mp4", appCtx.cacheDir) }.getOrNull()
            ?: return null
        return try {
            tmpFile.writeBytes(bytes)
            val meta = inspectWithMmrFallback(tmpFile, viewW, viewH, inspection.videoCodecFourcc ?: "mp4", maxDurationMs)
            if (meta != null) {
                synchronized(downloadCacheLock) {
                    while (validatedDownloadMeta.size >= 32) {
                        val eldest = validatedDownloadMeta.entries.iterator().next().key
                        validatedDownloadMeta.remove(eldest)
                    }
                    validatedDownloadMeta[cacheKey] = meta
                }
                bytes to meta.fourcc
            } else {
                onError?.invoke("meta")
                null
            }
        } catch (_: Throwable) {
            onError?.invoke("metaEx")
            null
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    private fun inspectWithMmrFallback(
        file: File,
        viewW: Int,
        viewH: Int,
        fourcc: String,
        maxDurationMs: Long = MAX_DURATION_MS
    ): CachedMp4Meta? {
        if (!file.isFile || file.length() !in MIN_MP4_BYTES..MAX_MP4_BYTES) return null
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: return null
            if (!isLivePhotoDurationValid(durationMs, maxDurationMs)) return null
            val vidW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val vidH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            if (vidW > MAX_PLAYABLE_VIDEO_SIDE || vidH > MAX_PLAYABLE_VIDEO_SIDE) return null
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            if (viewW > 0 && viewH > 0 && vidW > 0 && vidH > 0) {
                if (!isAspectRatioCompatible(viewW, viewH, vidW, vidH, rot)) {
                    return null
                }
            }
            CachedMp4Meta(fourcc, durationMs, vidW, vidH, rot)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun httpGetMp4Bytes(
        url: String,
        referer: String?,
        isCancelled: () -> Boolean,
        maxBytes: Long = MAX_DOWNLOAD_BYTES,
        onError: ((String) -> Unit)? = null
    ): ByteArray? {
        return runCatching {
            val conn = (URL(url).openConnection() as? HttpURLConnection) ?: return@runCatching null
            conn.connectTimeout = 1200
            conn.readTimeout = 2000
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Connection", "close")
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            )
            if (!referer.isNullOrBlank()) {
                conn.setRequestProperty("Referer", referer)
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    onError?.invoke("http$code")
                    return@runCatching null
                }
                val contentLen = conn.contentLengthLong
                if (contentLen > maxBytes) {
                    onError?.invoke("tooBig")
                    return@runCatching null
                }
                val out = ByteArrayOutputStream(
                    if (contentLen in 1024L..maxBytes) contentLen.toInt() else 64 * 1024
                )
                conn.inputStream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        if (isCancelled()) {
                            onError?.invoke("cancel")
                            return@runCatching null
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            onError?.invoke("tooBig")
                            return@runCatching null
                        }
                        out.write(buf, 0, n)
                    }
                }
                val data = out.toByteArray()
                if (data.size.toLong() !in MIN_MP4_BYTES..maxBytes) {
                    onError?.invoke("size:${data.size}")
                    return@runCatching null
                }
                if (!MotionPhotoMuxer.hasValidMp4Header(data) || isAudioOnlyFtypHeader(data)) {
                    onError?.invoke("notMp4")
                    return@runCatching null
                }
                data
            } finally {
                runCatching { conn.disconnect() }
            }
        }.onFailure { t ->
            onError?.invoke(t.javaClass.simpleName.take(16))
        }.getOrNull()
    }

    internal data class ResolvedCover(
        val bytes: ByteArray,
        val source: String
    )

    internal data class CoverCandidate(
        val source: String,
        val provider: () -> ByteArray?
    )

    internal fun selectFirstValidCover(
        candidates: List<CoverCandidate>,
        isUniformJpeg: (ByteArray) -> Boolean = ::isNearlyUniformJpegBytes
    ): ResolvedCover? {
        for (cand in candidates) {
            val bytes = cand.provider() ?: continue
            if (bytes.size < MIN_COVER_JPEG_BYTES || !isJpegSoiBytes(bytes)) continue
            if (isUniformJpeg(bytes)) continue
            return ResolvedCover(bytes, cand.source)
        }
        return null
    }

    private fun tryExtractCoverFromImageView(view: View, isCancelled: () -> Boolean): ByteArray? =
        tryExtractCoverFromImageViewWithSource(view, isCancelled)?.bytes

    private fun tryExtractCoverFromImageViewWithSource(view: View, isCancelled: () -> Boolean): ResolvedCover? {
        if (isCancelled()) return null
        if (view is ImageView || isCustomCoverImageView(view)) {
            val staticMedia = runCatching {
                AnimatedMediaExtractor.extractOriginalStaticImageFromView(view, isCancelled)
            }.getOrNull()
            if (staticMedia != null && staticMedia.bytes.size >= MIN_COVER_JPEG_BYTES) {
                if (isJpegSoiBytes(staticMedia.bytes)) {
                    if (!isNearlyUniformJpegBytes(staticMedia.bytes)) {
                        return ResolvedCover(staticMedia.bytes, "ownBytes")
                    }
                } else {
                    val bmp = runCatching {
                        BitmapFactory.decodeByteArray(staticMedia.bytes, 0, staticMedia.bytes.size)
                    }.getOrNull()
                    if (bmp != null) {
                        try {
                            compressNonBlackBitmapToJpeg(bmp)?.let {
                                return ResolvedCover(it, "ownBytes")
                            }
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }
                }
            }
            extractBitmapFromView(view)?.let { bmp ->
                compressNonBlackBitmapToJpeg(bmp)?.let {
                    return ResolvedCover(it, "ownBmp")
                }
            }
        }
        return null
    }

    private fun tryReadJpegCoverFiles(files: Iterable<File>, isCancelled: () -> Boolean): ByteArray? {
        for (f in files) {
            if (isCancelled()) return null
            if (f.isFile && f.length() in MIN_COVER_JPEG_BYTES.toLong()..(12L * 1024L * 1024L) && hasJpegSoiOnDisk(f)) {
                val bytes = runCatching { f.readBytes() }.getOrNull()
                if (bytes != null && bytes.size >= MIN_COVER_JPEG_BYTES && isJpegSoiBytes(bytes) &&
                    !isNearlyUniformJpegBytes(bytes)
                ) {
                    return bytes
                }
            }
        }
        return null
    }

    /**
     * Fast, zero-reencode remux of a fragmented gallery-playable (`hvc1`/`avc1`) MP4 into a
     * standard non-fragmented MP4 using Android `MediaExtractor` + `MediaMuxer`.
     * All temp files are strictly created in app cache and deleted in `finally`.
     */
    internal fun remuxFragmentedMp4Bytes(appCtx: Context, mp4Bytes: ByteArray): ByteArray? {
        if (mp4Bytes.size.toLong() !in MIN_MP4_BYTES..MAX_DOWNLOAD_BYTES) return null
        val cacheDir = runCatching { appCtx.cacheDir }.getOrNull() ?: return null
        var inFile: File? = null
        var outFile: File? = null
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            inFile = File.createTempFile("hh_fmp4_in_", ".mp4", cacheDir)
            outFile = File.createTempFile("hh_fmp4_out_", ".mp4", cacheDir)
            inFile.writeBytes(mp4Bytes)

            val ext = MediaExtractor()
            extractor = ext
            ext.setDataSource(inFile.absolutePath)
            val trackCount = ext.trackCount
            if (trackCount <= 0) return null

            var videoTrackSrc = -1
            var audioTrackSrc = -1
            var videoMaxInputSize = 0
            var audioMaxInputSize = 0
            var rotationDeg = 0
            for (i in 0 until trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoTrackSrc < 0) {
                    videoTrackSrc = i
                    videoMaxInputSize = if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        runCatching { fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
                    } else 0
                    if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotationDeg = runCatching { fmt.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
                    }
                } else if (mime.startsWith("audio/") && audioTrackSrc < 0) {
                    audioTrackSrc = i
                    audioMaxInputSize = if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        runCatching { fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
                    } else 0
                }
            }
            if (videoTrackSrc < 0) return null

            val mx = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mx
            if (rotationDeg != 0) {
                runCatching { mx.setOrientationHint(((rotationDeg % 360) + 360) % 360) }
            }
            val videoTrackDst = mx.addTrack(ext.getTrackFormat(videoTrackSrc))
            val audioTrackDst = if (audioTrackSrc >= 0) {
                runCatching { mx.addTrack(ext.getTrackFormat(audioTrackSrc)) }.getOrDefault(-1)
            } else -1

            mx.start()
            muxerStarted = true

            val bufSize = maxOf(videoMaxInputSize, audioMaxInputSize, 256 * 1024).coerceAtMost(2 * 1024 * 1024)
            val buffer = ByteBuffer.allocateDirect(bufSize)
            val info = MediaCodec.BufferInfo()

            ext.selectTrack(videoTrackSrc)
            if (audioTrackDst >= 0) ext.selectTrack(audioTrackSrc)

            var videoSamples = 0
            while (true) {
                val trackIdx = ext.sampleTrackIndex
                if (trackIdx < 0) break
                buffer.clear()
                val size = ext.readSampleData(buffer, 0)
                if (size < 0) break
                val dstIdx = when (trackIdx) {
                    videoTrackSrc -> {
                        videoSamples++
                        videoTrackDst
                    }
                    audioTrackSrc -> audioTrackDst
                    else -> -1
                }
                if (dstIdx >= 0) {
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = ext.sampleTime.coerceAtLeast(0L)
                    info.flags = ext.sampleFlags
                    mx.writeSampleData(dstIdx, buffer, info)
                }
                ext.advance()
            }
            if (videoSamples <= 0) return null
            mx.stop()
            muxerStarted = false
            val outLen = outFile.length()
            if (outLen in MIN_MP4_BYTES..MAX_DOWNLOAD_BYTES) {
                outFile.readBytes()
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
            runCatching { inFile?.delete() }
            runCatching { outFile?.delete() }
        }
    }

    internal fun shouldAllowMp4KeyframeFallback(
        isMp4ViewBound: Boolean,
        hasMatchedMp4: Boolean
    ): Boolean = isMp4ViewBound || hasMatchedMp4

    private fun resolveCoverJpegBytes(
        appCtx: Context,
        pkg: String,
        primaryView: View,
        touchedView: View,
        overlappingPlayers: List<View>,
        siblingCoverImages: List<View>,
        viewOwnCoverFiles: Set<File>,
        coverJpegCandidates: Set<File>,
        coverBitmapHint: Bitmap?,
        mp4Bytes: ByteArray?,
        mp4File: File?,
        mp4ValidLen: Long,
        allowMp4KeyframeFallback: Boolean,
        isMp4ViewBound: Boolean = allowMp4KeyframeFallback,
        isCancelled: () -> Boolean
    ): ByteArray? = resolveCoverWithSource(
        appCtx = appCtx,
        pkg = pkg,
        primaryView = primaryView,
        touchedView = touchedView,
        overlappingPlayers = overlappingPlayers,
        siblingCoverImages = siblingCoverImages,
        viewOwnCoverFiles = viewOwnCoverFiles,
        coverJpegCandidates = coverJpegCandidates,
        coverBitmapHint = coverBitmapHint,
        mp4Bytes = mp4Bytes,
        mp4File = mp4File,
        mp4ValidLen = mp4ValidLen,
        allowMp4KeyframeFallback = allowMp4KeyframeFallback,
        isMp4ViewBound = isMp4ViewBound,
        isCancelled = isCancelled
    )?.bytes

    private fun resolveCoverWithSource(
        appCtx: Context,
        pkg: String,
        primaryView: View,
        touchedView: View,
        overlappingPlayers: List<View>,
        siblingCoverImages: List<View>,
        viewOwnCoverFiles: Set<File>,
        coverJpegCandidates: Set<File>,
        coverBitmapHint: Bitmap?,
        mp4Bytes: ByteArray?,
        mp4File: File?,
        mp4ValidLen: Long,
        allowMp4KeyframeFallback: Boolean,
        isMp4ViewBound: Boolean = allowMp4KeyframeFallback,
        isCancelled: () -> Boolean
    ): ResolvedCover? {
        // 1. ALWAYS prefer touchedView's own image/drawable FIRST (prevents ancestor/recycled cover hijack!)
        // If XHS view only holds a low-res preview thumbnail compared to a matched HD MP4,
        // upgrade to higher-res cover candidate or crisp native HD keyframe from the MP4!
        val ownCover = tryExtractCoverFromImageViewWithSource(touchedView, isCancelled)
        if (ownCover != null) {
            val shouldUpgradeLowRes = pkg == PKG_XIAOHONGSHU && allowMp4KeyframeFallback &&
                isCoverSignificantlyLowerResThanMp4(appCtx, ownCover.bytes, mp4Bytes, mp4File, mp4ValidLen)
            if (!shouldUpgradeLowRes) return ownCover
            val ownLong = decodeJpegLongSide(ownCover.bytes)
            // Try disk cover candidates first
            tryReadJpegCoverFiles(viewOwnCoverFiles + coverJpegCandidates, isCancelled)?.let { candBytes ->
                if (decodeJpegLongSide(candBytes) > ownLong + 160) {
                    return ResolvedCover(candBytes, "ownBytesHd")
                }
            }
            // Fall back to crisp native HD frame extracted directly from the matched MP4
            extractKeyframeJpegFromMp4(appCtx, mp4Bytes, mp4File, mp4ValidLen, isCancelled)?.let { kfBytes ->
                if (decodeJpegLongSide(kfBytes) > ownLong + 80) {
                    return ResolvedCover(kfBytes, "kfHd")
                }
            }
            return ownCover
        }

        // 2. Cover files discovered directly on touchedView (e.g. WeChat WxImageView / CoolApk staticUrl image_cache)
        tryReadJpegCoverFiles(viewOwnCoverFiles, isCancelled)?.let { return ResolvedCover(it, "ownBytes") }

        // 3. Primary cover view & visible sibling cover views (e.g. when touchedView is a playing TextureView)
        val secondaryViews = LinkedHashSet<View>(4).apply {
            if (primaryView !== touchedView) add(primaryView)
            for (sv in siblingCoverImages) {
                if (sv !== touchedView) add(sv)
            }
        }
        for (cv in secondaryViews) {
            tryExtractCoverFromImageViewWithSource(cv, isCancelled)?.let {
                return ResolvedCover(it.bytes, "sib")
            }
        }

        // 4. Ancestor-collected JPEG cover candidates
        tryReadJpegCoverFiles(coverJpegCandidates, isCancelled)?.let { return ResolvedCover(it, "cand") }

        // 5. Keyframe from the validated MP4 before lossy/letterboxed UI snapshots!
        if (allowMp4KeyframeFallback) {
            extractKeyframeJpegFromMp4(appCtx, mp4Bytes, mp4File, mp4ValidLen, isCancelled)?.let {
                return ResolvedCover(it, "kf")
            }
        }

        // 6. Last-resort UI snapshot fallbacks
        coverBitmapHint?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }?.let { bmp ->
            compressNonBlackBitmapToJpeg(bmp)?.let { return ResolvedCover(it, "draw") }
        }

        val textureViews = LinkedHashSet<TextureView>(2).apply {
            if (touchedView is TextureView) add(touchedView)
            overlappingPlayers.filterIsInstanceTo(this)
        }
        for (tv in textureViews) {
            if (isCancelled()) return null
            captureTextureViewJpeg(tv, isCancelled)?.let { return ResolvedCover(it, "tex") }
        }

        val snapshotTarget = when {
            primaryView !is TextureView && primaryView !is SurfaceView -> primaryView
            touchedView !is TextureView && touchedView !is SurfaceView -> touchedView
            else -> null
        }
        if (snapshotTarget != null && !snapshotTarget.javaClass.name.contains("AndroidComposeView")) {
            captureViewSnapshotJpeg(snapshotTarget, isCancelled)?.let { return ResolvedCover(it, "draw") }
        }

        return null
    }

    internal fun shouldUpgradeCoverForMp4(coverLongSide: Int, mp4LongSide: Int): Boolean {
        if (coverLongSide <= 0 || mp4LongSide < 720) return false
        return coverLongSide < (mp4LongSide * 0.65f).toInt()
    }

    private fun decodeJpegLongSide(bytes: ByteArray): Int {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }
        return max(opts.outWidth, opts.outHeight)
    }

    private fun isCoverSignificantlyLowerResThanMp4(
        appCtx: Context,
        coverBytes: ByteArray,
        mp4Bytes: ByteArray?,
        mp4File: File?,
        mp4ValidLen: Long
    ): Boolean {
        val coverLong = decodeJpegLongSide(coverBytes)
        if (coverLong <= 0 || coverLong >= 960) return false
        val mmr = android.media.MediaMetadataRetriever()
        var tempFile: File? = null
        return try {
            val fileToProbe = when {
                mp4File != null && mp4File.isFile -> mp4File
                mp4Bytes != null && mp4Bytes.size >= MIN_MP4_BYTES -> {
                    File.createTempFile("hh_probe_", ".mp4", appCtx.cacheDir).also {
                        it.writeBytes(mp4Bytes)
                        tempFile = it
                    }
                }
                else -> return false
            }
            mmr.setDataSource(fileToProbe.absolutePath)
            val vw = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val vh = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            shouldUpgradeCoverForMp4(coverLong, max(vw, vh))
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { mmr.release() }
            runCatching { tempFile?.delete() }
        }
    }

    private fun extractKeyframeJpegFromMp4(
        appCtx: Context,
        mp4Bytes: ByteArray?,
        mp4File: File?,
        mp4ValidLen: Long,
        isCancelled: () -> Boolean
    ): ByteArray? {
        if (isCancelled()) return null
        var tmpFile: File? = null
        val targetPath = when {
            mp4File != null && mp4File.isFile && (mp4ValidLen <= 0L || mp4ValidLen == mp4File.length()) ->
                mp4File.absolutePath
            mp4File != null && mp4File.isFile && mp4ValidLen in MIN_MP4_BYTES until mp4File.length() -> {
                val prefix = readExactPrefix(mp4File, mp4ValidLen) ?: return null
                val f = runCatching { File.createTempFile("hh_lp_kf_", ".mp4", appCtx.cacheDir) }.getOrNull()
                    ?: return null
                tmpFile = f
                runCatching { f.writeBytes(prefix) }.onFailure { return null }
                f.absolutePath
            }
            mp4Bytes != null -> {
                val f = runCatching { File.createTempFile("hh_lp_kf_", ".mp4", appCtx.cacheDir) }.getOrNull()
                    ?: return null
                tmpFile = f
                runCatching { f.writeBytes(mp4Bytes) }.onFailure { return null }
                f.absolutePath
            }
            else -> return null
        }
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(targetPath)
            val frame = mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(-1L)
                ?: return null
            try {
                if (frame.width <= 0 || frame.height <= 0) return null
                compressNonBlackBitmapToJpeg(frame)
            } finally {
                if (!frame.isRecycled) frame.recycle()
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
            tmpFile?.let { runCatching { it.delete() } }
        }
    }

    private fun captureTextureViewJpeg(tv: TextureView, isCancelled: () -> Boolean): ByteArray? {
        if (isCancelled() || !tv.isAvailable) return null
        val vw = tv.width
        val vh = tv.height
        if (vw <= 0 || vh <= 0) return null
        val longest = max(vw, vh)
        val scale = if (longest > SNAPSHOT_MAX_SIDE) SNAPSHOT_MAX_SIDE.toFloat() / longest.toFloat() else 1f
        val outW = (vw * scale).roundToInt().coerceAtLeast(1)
        val outH = (vh * scale).roundToInt().coerceAtLeast(1)

        var bmp: Bitmap? = null
        val grab: () -> Unit = {
            if (!isCancelled() && tv.isAvailable) {
                runCatching { bmp = tv.getBitmap(outW, outH) }
            }
        }
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() === mainLooper) {
            grab()
        } else if (mainLooper != null) {
            val latch = CountDownLatch(1)
            Handler(mainLooper).post {
                try {
                    grab()
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await(250L, TimeUnit.MILLISECONDS) }
        }
        val captured = bmp ?: return null
        return try {
            compressNonBlackBitmapToJpeg(captured)
        } finally {
            if (!captured.isRecycled) captured.recycle()
        }
    }

    private fun extractBitmapFromView(view: View): Bitmap? {
        if (view is ImageView) {
            findFirstBitmapFromDrawable(view.drawable, 0)?.let { return it }
        } else if (isCustomCoverImageView(view) || (view !is TextureView && view !is SurfaceView)) {
            (XposedReflect.callMethodOrNull(view, "getDrawable") as? Drawable)?.let { d ->
                findFirstBitmapFromDrawable(d, 0)?.let { return it }
            }
            for (fname in listOf("mBitmap", "bitmap", "sBitmap", "mCurrentBitmap", "mOriginBitmap")) {
                (XposedReflect.getObjectFieldOrNull(view, fname) as? Bitmap)
                    ?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
                    ?.let { return it }
            }
        }
        return null
    }

    private fun findFirstBitmapFromDrawable(drawable: Drawable?, depth: Int): Bitmap? {
        if (drawable == null || depth > 7) return null
        if (depth > 0 && (!drawable.isVisible || drawable.alpha <= 0)) return null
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
                val child = drawable.getDrawable(i) ?: continue
                if (!child.isVisible || child.alpha <= 0) continue
                findFirstBitmapFromDrawable(child, depth + 1)?.let { return it }
            }
        }
        // Unwrap Fresco ForwardingDrawable / FadeDrawable / ArrayDrawable / RoundedBitmapDrawable
        val clsName = drawable.javaClass.name
        if (!clsName.startsWith("android.graphics.drawable.")) {
            (XposedReflect.getObjectFieldOrNull(drawable, "mBitmap") as? Bitmap)
                ?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }?.let { return it }
            for (fname in listOf("mCurrentDelegate", "mDrawable", "mWrappedDrawable", "drawable")) {
                val child = XposedReflect.getObjectFieldOrNull(drawable, fname) as? Drawable
                if (child != null && child !== drawable) {
                    findFirstBitmapFromDrawable(child, depth + 1)?.let { return it }
                }
            }
            val layers = XposedReflect.getObjectFieldOrNull(drawable, "mLayers") as? Array<*>
            if (layers != null && layers.isNotEmpty()) {
                val isLayerOn = XposedReflect.getObjectFieldOrNull(drawable, "mIsLayerOn") as? BooleanArray
                val alphas = XposedReflect.getObjectFieldOrNull(drawable, "mAlphas") as? IntArray
                fun tryLayerIndex(idx: Int): Bitmap? {
                    if (idx !in layers.indices) return null
                    if (isLayerOn != null && idx < isLayerOn.size && !isLayerOn[idx]) return null
                    if (alphas != null && idx < alphas.size && alphas[idx] <= 0) return null
                    val layer = layers[idx] as? Drawable ?: return null
                    if (layer === drawable || !layer.isVisible || layer.alpha <= 0) return null
                    return findFirstBitmapFromDrawable(layer, depth + 1)
                }
                // Prefer Fresco ACTUAL_IMAGE_INDEX (2) FIRST so failure/overlay layers never override the cover!
                if (layers.size >= 4) {
                    tryLayerIndex(2)?.let { return it }
                    // Only fall back to other layers if index 2 was absent; skip placeholder(1)/progress(3)/retry(4)/failure(5)
                    return null
                }
                for (i in layers.indices.reversed()) {
                    tryLayerIndex(i)?.let { return it }
                }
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
            compressNonBlackBitmapToJpeg(captured)
        } finally {
            if (!captured.isRecycled) captured.recycle()
        }
    }

    /**
     * Combines uniform/blank/black-frame detection + JPEG compression into a SINGLE
     * `HARDWARE -> ARGB_8888` copy (avoids double GPU readback on hardware bitmaps).
     */
    private fun compressNonBlackBitmapToJpeg(bitmap: Bitmap): ByteArray? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        var swCopy: Bitmap? = null
        val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
            swCopy = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
            swCopy ?: return null
        } else {
            bitmap
        }
        return try {
            if (isNearlyUniformCoverBitmap(readable)) return null
            val out = ByteArrayOutputStream()
            val ok = readable.compress(Bitmap.CompressFormat.JPEG, 95, out)
            if (ok) out.toByteArray() else null
        } catch (_: Throwable) {
            null
        } finally {
            val copied = swCopy
            if (copied != null && !copied.isRecycled) copied.recycle()
        }
    }

    internal fun isNearlyUniformCoverBitmap(readable: Bitmap): Boolean {
        if (readable.isRecycled || readable.width <= 0 || readable.height <= 0) return true
        val w = readable.width
        val h = readable.height
        val cols = min(UNIFORM_SAMPLE_GRID, w)
        val rows = min(UNIFORM_SAMPLE_GRID, h)
        val samples = IntArray(cols * rows)
        var idx = 0
        for (r in 0 until rows) {
            val y = ((r + 0.5f) * h / rows).toInt().coerceIn(0, h - 1)
            for (c in 0 until cols) {
                val x = ((c + 0.5f) * w / cols).toInt().coerceIn(0, w - 1)
                samples[idx++] = readable.getPixel(x, y)
            }
        }
        return isNearlyUniformPixels(samples)
    }

    private fun isNearlyUniformJpegBytes(jpegBytes: ByteArray): Boolean {
        if (jpegBytes.size > UNIFORM_CHECK_MAX_JPEG_BYTES) return false
        val opts = BitmapFactory.Options().apply {
            inSampleSize = 4
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
        }.getOrNull() ?: return false
        return try {
            isNearlyUniformCoverBitmap(bmp)
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * Rejects blank/transparent or solid/placeholder fills (black, white, gray, flat color)
     * when strictly more than 98% of sampled pixels are transparent or within ±12 per RGB
     * channel of a reference pixel.
     */
    internal fun isNearlyUniformPixels(argbPixels: IntArray): Boolean {
        val total = argbPixels.size
        if (total == 0) return true
        var transparentCount = 0
        for (px in argbPixels) {
            val a = (px ushr 24) and 0xFF
            if (a <= UNIFORM_ALPHA_TRANSPARENT_MAX) transparentCount++
        }
        if (transparentCount * 100 > total * 98) return true

        val anchorIndices = intArrayOf(0, total / 3, total / 2)
        for (anchorIdx in anchorIndices) {
            val anchor = argbPixels[anchorIdx]
            val ar = (anchor ushr 16) and 0xFF
            val ag = (anchor ushr 8) and 0xFF
            val ab = anchor and 0xFF
            var matchCount = 0
            for (px in argbPixels) {
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (abs(r - ar) <= UNIFORM_CHANNEL_TOLERANCE &&
                    abs(g - ag) <= UNIFORM_CHANNEL_TOLERANCE &&
                    abs(b - ab) <= UNIFORM_CHANNEL_TOLERANCE
                ) {
                    matchCount++
                }
            }
            if (matchCount * 100 > total * 98) return true
        }
        return false
    }

    internal fun isNearlyUniformBlackPixels(argbPixels: IntArray): Boolean {
        if (argbPixels.isEmpty()) return true
        for (px in argbPixels) {
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            if (r >= 10 || g >= 10 || b >= 10) {
                return false
            }
        }
        return true
    }

    private fun unwrapActivity(context: Context?): Activity? {
        var ctx = context
        var hops = 0
        while (ctx != null && hops < 8) {
            if (ctx is Activity) return ctx
            ctx = (ctx as? ContextWrapper)?.baseContext
            hops++
        }
        return null
    }

    private fun collectKeyedTags(view: View?): List<Any> {
        if (view == null) return emptyList()
        val sparse = XposedReflect.getObjectFieldOrNull(view, "mKeyedTags") as? SparseArray<*>
            ?: return emptyList()
        val list = ArrayList<Any>(sparse.size())
        for (i in 0 until sparse.size()) {
            sparse.valueAt(i)?.let { list += it }
        }
        return list
    }

    private data class ScanSink(
        val pkg: String,
        val foundFiles: MutableSet<File>,
        val foundUrls: MutableSet<CandidateUrl>,
        val coverJpegCandidates: MutableSet<File>,
        val coolapkStaticUrls: MutableSet<String>,
        val wechatImagePaths: MutableSet<String>,
        val discoveredDouyinVids: MutableSet<String>,
        val douyinCoverTokens: Set<String> = emptySet(),
        val requireDouyinCoverTokenMatch: Boolean = false
    )

    private fun scanObjectFieldsNonAndroid(
        obj: Any,
        depth: Int,
        visited: MutableSet<Any>,
        sink: ScanSink
    ) {
        if (!visited.add(obj) || visited.size >= SCAN_VISITED_LIMIT) return
        var cur: Class<*>? = obj.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 4) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val valObj = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                scanObjectForMedia(valObj, depth + 1, visited, sink)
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
        sink: ScanSink
    ) {
        if (rawObj == null || depth > 5 || visited.size >= SCAN_VISITED_LIMIT) return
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
                    sink.foundFiles += obj
                } else if (sink.pkg == PKG_WECHAT &&
                    obj.absolutePath.contains("/sns/", ignoreCase = true) &&
                    obj.isFile &&
                    obj.length() in MIN_MP4_BYTES..MAX_MP4_BYTES &&
                    hasMp4HeaderOnDisk(obj)
                ) {
                    sink.foundFiles += obj
                } else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".cnt") || lower.endsWith(".1")) {
                    sink.coverJpegCandidates += obj
                    if (sink.pkg == PKG_WECHAT) {
                        sink.wechatImagePaths += obj.absolutePath
                    }
                }
                return
            }
            is String -> {
                inspectStringForMedia(obj, sink)
                return
            }
            is Uri -> {
                inspectStringForMedia(obj.toString(), sink)
                return
            }
            is Array<*> -> {
                for (i in 0 until min(obj.size, 12)) {
                    scanObjectForMedia(obj[i], depth + 1, visited, sink)
                    if (visited.size >= SCAN_VISITED_LIMIT) return
                }
                return
            }
            is SparseArray<*> -> {
                for (i in 0 until min(obj.size(), 16)) {
                    scanObjectForMedia(obj.valueAt(i), depth + 1, visited, sink)
                    if (visited.size >= SCAN_VISITED_LIMIT) return
                }
                return
            }
            is Map<*, *> -> {
                for (v in obj.values.take(16)) {
                    scanObjectForMedia(v, depth + 1, visited, sink)
                    if (visited.size >= SCAN_VISITED_LIMIT) return
                }
                return
            }
            is Iterable<*> -> {
                for (item in obj.take(14)) {
                    scanObjectForMedia(item, depth + 1, visited, sink)
                    if (visited.size >= SCAN_VISITED_LIMIT) return
                }
                return
            }
        }
        val clsName = obj.javaClass.name
        if (isBloatScanClassName(clsName) ||
            (depth > 0 && clsName.startsWith("android.view."))
        ) {
            return
        }

        // Special-case Douyin VideoInfo / VideoModel / VideoUrlModel / Video / Aweme / CommentImageStruct / ImageUrlStruct
        if (sink.pkg == PKG_DOUYIN || sink.pkg == PKG_DOUYIN_LITE) {
            if (clsName == "com.ss.android.ugc.aweme.feed.model.Aweme") {
                // On photo-notes, NEVER descend into Aweme.video (16s–106s slideshow BGM track!).
                // When cover-token isolation is active, ONLY inspect `images` (each verified by cover token).
                val images = XposedReflect.getObjectFieldOrNull(obj, "images") as? Collection<*>
                if (!images.isNullOrEmpty()) {
                    for (img in images.take(32)) {
                        if (img != null) scanObjectForMedia(img, depth + 1, visited, sink)
                    }
                    return
                }
                if (sink.requireDouyinCoverTokenMatch) {
                    return
                }
            }
            if (clsName.endsWith("CommentImageStruct")) {
                val liveVid = findDouyinCommentLiveVideoField(obj)
                if (liveVid != null) {
                    recordDouyinCommentImageStruct(obj, liveVid)
                    val coverTokens = collectDouyinCommentImageCoverTokens(obj)
                    val tokenOk = sink.douyinCoverTokens.isEmpty() ||
                        coverTokens.any { it in sink.douyinCoverTokens }
                    if (tokenOk) {
                        val vids = LinkedHashSet<String>(4)
                        val playable = ArrayList<Pair<String, CodecHint>>(6)
                        extractFromDouyinCommentLiveVideoStruct(liveVid, vids, playable)
                        sink.discoveredDouyinVids.addAll(vids)
                        for ((u, h) in playable) {
                            sink.foundUrls += CandidateUrl(u, h, priority = 90)
                        }
                    }
                }
                return
            } else if (clsName.endsWith("CommentImageLiveVideoStruct")) {
                if (!sink.requireDouyinCoverTokenMatch) {
                    val vids = LinkedHashSet<String>(4)
                    val playable = ArrayList<Pair<String, CodecHint>>(6)
                    extractFromDouyinCommentLiveVideoStruct(obj, vids, playable)
                    sink.discoveredDouyinVids.addAll(vids)
                    for ((u, h) in playable) {
                        sink.foundUrls += CandidateUrl(u, h, priority = 90)
                    }
                }
                return
            } else if (clsName.endsWith("ImageUrlStruct")) {
                val vidObj = XposedReflect.getObjectFieldOrNull(obj, "video")
                if (vidObj != null) {
                    recordDouyinImageUrlStruct(obj, vidObj)
                    val coverTokens = extractDouyinImageUrlStructCoverTokens(obj)
                    val tokenOk = sink.douyinCoverTokens.isEmpty() ||
                        coverTokens.any { it in sink.douyinCoverTokens }
                    if (tokenOk) {
                        val vids = LinkedHashSet<String>(4)
                        val playable = ArrayList<Pair<String, CodecHint>>(6)
                        extractFromDouyinVideoObject(vidObj, vids, playable)
                        sink.discoveredDouyinVids.addAll(vids)
                        for ((u, h) in playable) {
                            sink.foundUrls += CandidateUrl(u, h, priority = 80)
                        }
                    }
                }
                return
            } else if (clsName.endsWith("VideoModel") || clsName.endsWith("BareVideoModel")) {
                extractUrlsFromTTVideoModel(obj)
            } else if (clsName.endsWith("VideoInfo")) {
                recordDouyinVideoInfoObject(obj)
            } else if (clsName.endsWith("VideoUrlModel") || clsName.endsWith("SimVideoUrlModel")) {
                recordDouyinUrlModelOnce(obj)
                if (!sink.requireDouyinCoverTokenMatch) {
                    val vids = LinkedHashSet<String>(4)
                    val playable = ArrayList<Pair<String, CodecHint>>(6)
                    val bitRates = XposedReflect.getObjectFieldOrNull(obj, "bitRate") as? Collection<*>
                    bitRates?.forEach { if (it != null) extractFromDouyinBitRateObject(it, vids, playable) }
                    val uri = (XposedReflect.getObjectFieldOrNull(obj, "uri") as? String).orEmpty()
                    val uk = (XposedReflect.getObjectFieldOrNull(obj, "urlKey") as? String).orEmpty()
                    extractDouyinVideoId(uri)?.let { vids += it }
                    extractDouyinVideoId(uk)?.let { vids += it }
                    sink.discoveredDouyinVids.addAll(vids)
                    for ((u, h) in playable) {
                        sink.foundUrls += CandidateUrl(u, h, priority = 50)
                    }
                }
                return
            } else if (clsName == "com.ss.android.ugc.aweme.feed.model.Video") {
                if (!sink.requireDouyinCoverTokenMatch) {
                    for (field in obj.javaClass.declaredFields) {
                        if (Modifier.isStatic(field.modifiers)) continue
                        val ft = field.type.name
                        if (ft.endsWith("VideoUrlModel") || ft == "java.util.List") {
                            val v = runCatching {
                                field.isAccessible = true
                                field.get(obj)
                            }.getOrNull() ?: continue
                            if (v is Collection<*>) {
                                val vids = LinkedHashSet<String>(4)
                                val playable = ArrayList<Pair<String, CodecHint>>(6)
                                for (elem in v.take(12)) {
                                    if (elem != null && elem.javaClass.name.contains("BitRate")) {
                                        extractFromDouyinBitRateObject(elem, vids, playable)
                                    }
                                }
                                sink.discoveredDouyinVids.addAll(vids)
                                for ((u, h) in playable) {
                                    sink.foundUrls += CandidateUrl(u, h, priority = 50)
                                }
                            } else {
                                scanObjectForMedia(v, depth, visited, sink)
                            }
                        }
                    }
                }
                return
            } else if (clsName.endsWith("TTVideoEngine")) {
                XposedReflect.callMethodOrNull(obj, "getIVideoModel")?.let {
                    extractUrlsFromTTVideoModel(it)
                }
                XposedReflect.callMethodOrNull(obj, "getStrategySource")?.let {
                    extractUrlsFromStrategySource(it)
                }
            }
        }

        // Detect Douyin BitRate objects (`isBytevc1 == 2` means ByteVC2 -> skip its URLs!)
        if ((sink.pkg == PKG_DOUYIN || sink.pkg == PKG_DOUYIN_LITE) &&
            clsName.contains("BitRate", ignoreCase = true)
        ) {
            val isBytevc1 = XposedReflect.getIntFieldOrNull(obj, "isBytevc1")
            if (isBytevc1 == 2) {
                return
            }
        }

        var cur: Class<*>? = obj.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 4) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val valObj = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                scanObjectForMedia(valObj, depth + 1, visited, sink)
                if (visited.size >= SCAN_VISITED_LIMIT) return
            }
            cur = cur.superclass
            steps++
        }
    }

    private fun inspectStringForMedia(raw: String, sink: ScanSink) {
        if (raw.length < 6 || raw.length > 32_768) return
        val trimmed = raw.trim()
        if (trimmed.startsWith("/")) {
            if (trimmed.length > 1024) return
            val lower = trimmed.lowercase(Locale.ROOT)
            val fileName = lower.substringAfterLast('/')
            if (isVideoCacheFileName(fileName)) {
                sink.foundFiles += File(trimmed)
            } else if (lower.endsWith(".jpg") ||
                lower.endsWith(".jpeg") ||
                lower.endsWith(".cnt") ||
                lower.endsWith(".1") ||
                trimmed.endsWith(WECHAT_REF_CHAR)
            ) {
                val clean = trimmed.trimEnd(WECHAT_REF_CHAR)
                sink.coverJpegCandidates += File(clean)
                if (sink.pkg == PKG_WECHAT) {
                    sink.wechatImagePaths += trimmed
                }
            } else if (sink.pkg == PKG_WECHAT && (lower.contains("/image2/") || lower.contains("/sns/"))) {
                val f = File(trimmed)
                if (lower.contains("/sns/") && f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES && hasMp4HeaderOnDisk(f)) {
                    sink.foundFiles += f
                } else {
                    sink.wechatImagePaths += trimmed
                }
            }
            return
        }

        if (sink.pkg == PKG_DOUYIN || sink.pkg == PKG_DOUYIN_LITE) {
            if (sink.requireDouyinCoverTokenMatch) return
            extractDouyinVideoId(trimmed)?.let { sink.discoveredDouyinVids += it }
        }

        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            if (trimmed.length <= 2048) {
                if (sink.pkg == PKG_COOLAPK && isCoolapkLivePicStaticUrl(trimmed)) {
                    sink.coolapkStaticUrls += trimmed
                } else if (isLikelyLivePhotoVideoUrl(trimmed)) {
                    val hint = classifyCodecHint(trimmed)
                    if (hint != CodecHint.UNPLAYABLE) {
                        sink.foundUrls += CandidateUrl(trimmed, hint, priority = 20)
                    }
                }
            }
            return
        }

        // Handle JSON / serialized payloads containing embedded video or CoolApk livepic URLs
        if (trimmed.contains("http://") || trimmed.contains("https://") || trimmed.contains("http:\\/\\/") || trimmed.contains("https:\\/\\/")) {
            for (u in extractUrlsFromText(trimmed)) {
                if (sink.pkg == PKG_COOLAPK && isCoolapkLivePicStaticUrl(u)) {
                    sink.coolapkStaticUrls += u
                } else if (isLikelyLivePhotoVideoUrl(u)) {
                    val hint = classifyCodecHint(u)
                    if (hint != CodecHint.UNPLAYABLE) {
                        sink.foundUrls += CandidateUrl(u, hint, priority = 15)
                    }
                }
            }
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

    internal fun isLivePhotoDurationValid(durationMs: Long, maxDurationMs: Long = MAX_DURATION_MS): Boolean =
        durationMs in MIN_DURATION_MS..maxDurationMs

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

    internal fun canonicalMediaCacheKey(pkg: String, url: String): String {
        val noQuery = url.substringBefore('?').substringBefore('#')
        val lower = noQuery.lowercase(Locale.ROOT)
        if (pkg == PKG_XIAOHONGSHU || lower.contains("xhscdn.com/stream") || lower.contains("sns-video")) {
            val stem = noQuery.substringAfterLast('/').substringBefore('.')
            if (stem.length >= 12) return "xhs:$stem"
        }
        if (pkg == PKG_DOUYIN || pkg == PKG_DOUYIN_LITE) {
            val vid = extractDouyinVideoId(url)
            if (vid != null) {
                val hint = classifyCodecHint(url)
                return "dy:$vid:${hint.name}"
            }
            val stem = noQuery.substringAfterLast('/').substringBefore('.')
            if (stem.length >= 12) return "dy:$stem"
        }
        if (pkg == PKG_COOLAPK || lower.contains("coolapk")) {
            val lastSeg = noQuery.substringAfterLast('/')
            if (lastSeg.length >= 10) return "cool:$lastSeg"
        }
        return md5Hex(noQuery)
    }

    internal fun filterDouyinSafeFallbackMdlFiles(
        snapshot: List<File>,
        wallNowMs: Long,
        ttlMs: Long = DOUYIN_SAFE_FALLBACK_TTL_MS
    ): List<File> {
        val out = ArrayList<File>(4)
        for (f in snapshot) {
            val name = f.name
            if (!name.endsWith(".mdl", ignoreCase = true)) continue
            val age = wallNowMs - f.lastModified()
            if (age > ttlMs) continue
            if (classifyCodecHint(name) == CodecHint.UNPLAYABLE) continue
            val conf = readDouyinMdlConfInfo(f)
            if (conf == null || !conf.isComplete) continue
            if (!hasMp4HeaderOnDisk(f)) continue
            out += f
            if (out.size >= 4) break
        }
        return out
    }

    private fun collectDouyinRecentFallbackCandidates(
        nowUptimeMs: Long,
        recentSnapshot: List<RecordedVideoSource>,
        outUrls: MutableSet<CandidateUrl>,
        outVids: MutableSet<String>
    ) {
        for (rec in recentSnapshot) {
            if (nowUptimeMs - rec.timestampMs > DOUYIN_SAFE_FALLBACK_TTL_MS) continue
            if (rec.codecHint == CodecHint.UNPLAYABLE) continue
            if (rec.videoId.isNotEmpty()) {
                outVids += rec.videoId
                for (u in lookupDouyinPlayableUrls(rec.videoId)) {
                    outUrls += CandidateUrl(u, classifyCodecHint(u), priority = 5)
                }
            }
            val s = rec.pathOrUrl
            if ((s.startsWith("http://") || s.startsWith("https://")) && isLikelyLivePhotoVideoUrl(s)) {
                outUrls += CandidateUrl(s, rec.codecHint, priority = 5)
            }
        }
        val freshVidEntries = synchronized(douyinVidMapLock) {
            douyinVidLastUpdateMs.entries
                .asSequence()
                .filter { nowUptimeMs - it.value <= DOUYIN_SAFE_FALLBACK_TTL_MS }
                .toList()
                .asReversed()
                .take(4)
                .mapNotNull { (vid, _) ->
                    val urls = douyinPlayableUrlsByVid[vid]?.toList().orEmpty()
                    if (urls.isNotEmpty()) vid to urls else null
                }
        }
        for ((vid, urls) in freshVidEntries) {
            outVids += vid
            for (u in urls) {
                if (classifyCodecHint(u) != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(u)) {
                    outUrls += CandidateUrl(u, classifyCodecHint(u), priority = 5)
                }
            }
        }
    }

    internal fun extractDouyinCoverTokens(raw: String): Set<String> {
        if (raw.length < 12) return emptySet()
        val normalized = raw.trim()
            .replace("%7E", "~", ignoreCase = true)
            .replace("%2F", "/", ignoreCase = true)
        val noQuery = normalized.substringBefore('?').substringBefore('#')
        val out = LinkedHashSet<String>(3)

        fun collectFromCandidate(candidate: String) {
            val clean = candidate.substringBefore('~').substringBefore('!')
            DOUYIN_TOS_STEM_REGEX.find(clean)?.groupValues?.getOrNull(1)?.let { tosStem ->
                val trimmedStem = tosStem.trimEnd('/', '.')
                if (trimmedStem.length >= 12) {
                    out += trimmedStem
                }
                val assetId = trimmedStem.substringAfterLast('/').substringBefore('.').substringBefore(':')
                val lowerId = assetId.lowercase(Locale.ROOT)
                if (assetId.length >= 12 && !lowerId.startsWith("http") && lowerId != "image" && lowerId != "default") {
                    out += assetId
                }
            }
            val lastSeg = clean.substringAfterLast('/')
            val stem = lastSeg.substringBefore('.').substringBefore(':')
            if (stem.length >= 12) {
                val lower = stem.lowercase(Locale.ROOT)
                if (!lower.startsWith("http") && lower != "image" && lower != "default") {
                    out += stem
                }
            }
        }

        collectFromCandidate(noQuery)
        if ('?' in normalized) {
            val query = normalized.substringAfter('?')
            for (part in query.split('&')) {
                if (part.startsWith("uri=", ignoreCase = true)) {
                    collectFromCandidate(part.substringAfter('='))
                }
            }
        }
        return out
    }

    internal fun extractXhsCoverTokens(raw: String): Set<String> {
        if (raw.length < 12) return emptySet()
        val normalized = raw.trim()
            .replace("%2F", "/", ignoreCase = true)
            .replace("%21", "!", ignoreCase = true)
        val noQuery = normalized.substringBefore('?').substringBefore('#').substringBefore('!')
        val lastSeg = noQuery.substringAfterLast('/').substringBefore('.')
        val lower = lastSeg.lowercase(Locale.ROOT)
        if (lastSeg.length < 12 || lower.startsWith("http") || lower in XHS_COVER_ID_SKIP_SEGMENTS) {
            return emptySet()
        }
        val out = LinkedHashSet<String>(2)
        if (noQuery.contains("/spectrum/", ignoreCase = true)) {
            out += "spectrum/$lastSeg"
        }
        out += lastSeg
        return out
    }

    /**
     * Scans Note / ImageInfo objects for XHS live-photo video URLs strictly isolating matches
     * to objects whose OWN cover URL/ID contains one of [ownCoverTokens].
     * Prevents slide-1 leakage onto slide N or static slides.
     */
    internal fun findXhsImageInfoLivePhotoByCoverToken(
        roots: List<Any>,
        ownCoverTokens: Set<String>,
        maxVisited: Int = 384
    ): Set<String> {
        if (roots.isEmpty() || ownCoverTokens.isEmpty()) return emptySet()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val matchedUrls = LinkedHashSet<String>(6)

        fun collectDirectStringsAndTokens(
            obj: Any,
            outCoverTokens: MutableSet<String>,
            outVideoUrls: MutableSet<String>,
            allowNestedCoverStructs: Boolean = true
        ) {
            fun addStr(s: String) {
                if (s.length < 12 || s.length > 4096) return
                val lower = s.lowercase(Locale.ROOT)
                if (isXhsWarmableVideoUrl(s)) {
                    outVideoUrls += s
                    return
                }
                if (lower.contains("xhscdn.com/stream") || lower.contains("sns-video")) {
                    for (u in extractUrlsFromText(s)) {
                        if (isXhsWarmableVideoUrl(u)) outVideoUrls += u
                    }
                    return
                }
                if (lower.contains("xhscdn.com") || lower.contains("xiaohongshu.com") ||
                    (lower.startsWith("spectrum/") || lower.startsWith("1040g"))
                ) {
                    outCoverTokens.addAll(extractXhsCoverTokens(s))
                }
            }

            var cur: Class<*>? = obj.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("java.") && !cur.name.startsWith("android.") && steps < 3) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    val fnLower = field.name.lowercase(Locale.ROOT)
                    when (v) {
                        is String -> addStr(v)
                        is Uri -> runCatching { v.toString() }.getOrNull()?.let { addStr(it) }
                        is Collection<*> -> {
                            for (item in v.take(12)) {
                                when (item) {
                                    is String -> addStr(item)
                                    is Uri -> runCatching { item.toString() }.getOrNull()?.let { addStr(it) }
                                    else -> if (allowNestedCoverStructs && item != null &&
                                        (fnLower.contains("scene") || fnLower.contains("info") || fnLower.contains("url"))
                                    ) {
                                        val childCov = LinkedHashSet<String>(2)
                                        val childVid = LinkedHashSet<String>(2)
                                        collectDirectStringsAndTokens(item, childCov, childVid, allowNestedCoverStructs = false)
                                        outCoverTokens.addAll(childCov)
                                        outVideoUrls.addAll(childVid)
                                    }
                                }
                            }
                        }
                    }
                }
                cur = cur.superclass
                steps++
            }
        }

        fun scanOwnStreamFieldsOnly(obj: Any, outVideoUrls: MutableSet<String>) {
            var cur: Class<*>? = obj.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("java.") && !cur.name.startsWith("android.") && steps < 3) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    val fn = field.name.lowercase(Locale.ROOT)
                    val tn = field.type.name.lowercase(Locale.ROOT)
                    val looksLikeMediaField = fn.contains("live") || fn.contains("stream") ||
                        fn.contains("video") || fn.contains("media") ||
                        tn.contains("live") || tn.contains("stream") ||
                        tn.contains("video") || tn.contains("media")
                    // Never descend into sibling image collections/arrays to prevent slide-1 leakage
                    if (!looksLikeMediaField && (v is Collection<*> || v is Array<*> || v is Map<*, *> || v is SparseArray<*>)) {
                        continue
                    }
                    if (looksLikeMediaField) {
                        outVideoUrls.addAll(scanXhsPlayerStreamUrlsShallow(v, maxDepth = 3, maxVisited = 48))
                    } else if (v !is String && v !is Number && v !is Boolean && v !is Uri && v !is File && v !is Drawable && v !is Context) {
                        // For R8-obfuscated child structs on a matched ImageInfo, allow shallow scan ONLY
                        // if the child does not carry a foreign cover token (strict isolation).
                        val childCovers = LinkedHashSet<String>(2)
                        val childVideos = LinkedHashSet<String>(2)
                        collectDirectStringsAndTokens(v, childCovers, childVideos)
                        if (childCovers.isEmpty() || childCovers.any { it in ownCoverTokens }) {
                            outVideoUrls.addAll(childVideos)
                            if (outVideoUrls.isEmpty()) {
                                outVideoUrls.addAll(scanXhsPlayerStreamUrlsShallow(v, maxDepth = 2, maxVisited = 24))
                            }
                        }
                    }
                }
                cur = cur.superclass
                steps++
            }
        }

        fun checkCandidateImageInfo(obj: Any): Boolean {
            val coverTokens = LinkedHashSet<String>(6)
            val videoUrls = LinkedHashSet<String>(4)
            collectDirectStringsAndTokens(obj, coverTokens, videoUrls)
            if (coverTokens.isEmpty() || coverTokens.none { it in ownCoverTokens }) return false
            if (videoUrls.isEmpty()) {
                scanOwnStreamFieldsOnly(obj, videoUrls)
            }
            if (videoUrls.isNotEmpty()) {
                matchedUrls.addAll(videoUrls.sortedBy { codecDownloadRank(classifyCodecHint(it)) })
                return true
            }
            return false
        }

        fun walk(raw: Any?, depth: Int) {
            if (raw == null || depth > 6 || visited.size >= maxVisited || matchedUrls.isNotEmpty()) return
            val obj = when (raw) {
                is Reference<*> -> raw.get() ?: return
                is AtomicReference<*> -> raw.get() ?: return
                is Lazy<*> -> if (raw.isInitialized()) runCatching { raw.value }.getOrNull() ?: return else return
                else -> raw
            }
            if (!visited.add(obj)) return
            when (obj) {
                is String, is Number, is Boolean, is Uri, is File, is Drawable, is Context -> return
                is Array<*> -> {
                    for (i in 0 until min(obj.size, 32)) {
                        walk(obj[i], depth + 1)
                        if (visited.size >= maxVisited || matchedUrls.isNotEmpty()) return
                    }
                    return
                }
                is SparseArray<*> -> {
                    for (i in 0 until min(obj.size(), 24)) {
                        walk(obj.valueAt(i), depth + 1)
                        if (visited.size >= maxVisited || matchedUrls.isNotEmpty()) return
                    }
                    return
                }
                is Map<*, *> -> {
                    for (v in obj.values.take(24)) {
                        walk(v, depth + 1)
                        if (visited.size >= maxVisited || matchedUrls.isNotEmpty()) return
                    }
                    return
                }
                is Iterable<*> -> {
                    for (item in obj.take(32)) {
                        walk(item, depth + 1)
                        if (visited.size >= maxVisited || matchedUrls.isNotEmpty()) return
                    }
                    return
                }
            }
            val cn = obj.javaClass.name
            if (isBloatScanClassName(cn)) {
                return
            }
            if (depth > 0 && cn.startsWith("android.view.")) return

            if (checkCandidateImageInfo(obj)) return

            var cur: Class<*>? = obj.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.view.") && steps < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val v = runCatching {
                        field.isAccessible = true
                        field.get(obj)
                    }.getOrNull() ?: continue
                    walk(v, depth + 1)
                    if (visited.size >= maxVisited || matchedUrls.isNotEmpty()) return
                }
                cur = cur.superclass
                steps++
            }
        }

        for (root in roots) {
            walk(root, 0)
            if (matchedUrls.isNotEmpty() || visited.size >= maxVisited) break
        }
        return matchedUrls
    }

    internal fun extractVideoTokensFromUrl(url: String): Set<String> {
        val tokens = LinkedHashSet<String>()
        val noQuery = url.substringBefore('?')
        val lastSeg = noQuery.substringAfterLast('/').substringBefore('.')
        if (lastSeg.length >= 6) {
            tokens += lastSeg
        }
        // Extract 24-36 char hex stream IDs (and optional `_profile` suffix) so XHS URLs
        // match `stream_1_12_16_<hex>_<profile>` local cache filenames even across profile variants.
        for (m in XHS_HEX_STREAM_ID_REGEX.findAll(noQuery)) {
            val hexId = m.groupValues[1].lowercase(Locale.ROOT)
            val profile = m.groupValues.getOrNull(2).orEmpty()
            if (profile.isNotEmpty()) {
                tokens += "${hexId}_$profile"
            }
            tokens += hexId
        }
        tokens += md5Hex(url)
        if ('?' in url) {
            tokens += md5Hex(noQuery)
        }
        extractDouyinVideoId(url)?.let { tokens += it }
        return tokens
    }
}
