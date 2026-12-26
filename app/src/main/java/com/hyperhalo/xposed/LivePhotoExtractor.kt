package com.hyperhalo.xposed

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.media.MediaExtractor
import android.media.MediaFormat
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
import java.io.RandomAccessFile
import java.lang.ref.Reference
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
    private const val MIN_MP4_BYTES = 24L * 1024L
    private const val MAX_MP4_BYTES = 18L * 1024L * 1024L
    private const val MAX_DOWNLOAD_BYTES = 12L * 1024L * 1024L
    private const val DL_CACHE_MAX_ENTRIES = 10
    private const val DL_CACHE_MAX_TOTAL_BYTES = 28 * 1024 * 1024
    private const val MIN_DURATION_MS = 300L
    private const val MAX_DURATION_MS = 12_000L
    private const val MAX_REL_ASPECT_DIFF = 0.40
    private const val MAX_PLAYABLE_VIDEO_SIDE = 4096
    private const val MAX_PLAYABLE_FPS = 125
    private const val SCAN_VISITED_LIMIT = 160
    private const val SNAPSHOT_MAX_SIDE = 1440
    private const val MIN_COVER_JPEG_BYTES = 2048
    private const val MAX_DOUYIN_VID_MAP = 160
    private const val MAX_DOUYIN_COVER_MAP = 256
    private const val MAX_DOUYIN_SEEN_MODELS = 512
    private const val MAX_COOLAPK_URL_MAP = 48

    private val URL_EXTRACT_REGEX = Regex("""https?://[^\s"'<>\\)\]]{10,1500}""")
    private val DOUYIN_VID_REGEX = Regex("""(?<![0-9a-z])(v[0-9a-z]{20,40})(?![0-9a-z])""", RegexOption.IGNORE_CASE)
    private val COOLAPK_LIVEPIC_STATIC_REGEX = Regex(
        """https?://[^\s"'<>\\]+livepic[^\s"'<>\\]*@\d+x\d+\.(?:jpg|jpeg|png|webp)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val EXO_CHUNK_NAME_REGEX = Regex("""^(\d+)\.(\d+)\.(\d+)\.v3\.exo$""")
    private val WECHAT_REF_CHAR = '\u2316' // ⌖

    private val PLAYABLE_MEDIA_MIMES = setOf("video/avc", "video/hevc", "video/mp4v-es")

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

    private val douyinVidMapLock = Any()
    private val douyinPlayableUrlsByVid = LinkedHashMap<String, LinkedHashSet<String>>(MAX_DOUYIN_VID_MAP + 2, 0.75f, true)
    private val douyinCoverTokenMap = LinkedHashMap<String, DouyinBoundLiveVideo>(MAX_DOUYIN_COVER_MAP + 2, 0.75f, true)
    private val seenDouyinModelIds = ConcurrentHashMap<Int, Boolean>(MAX_DOUYIN_SEEN_MODELS)
    @Volatile
    private var lastDouyinVidMapUpdateMs = 0L

    private val coolapkMapLock = Any()
    private val coolapkStaticToDynamic = LinkedHashMap<String, String>(MAX_COOLAPK_URL_MAP + 2, 0.75f, true)

    private val downloadCacheLock = Any()
    private val downloadedVideoCache = AnimatedMediaExtractor.ByteBoundedLruCache<String>(
        maxEntries = DL_CACHE_MAX_ENTRIES,
        maxTotalBytes = DL_CACHE_MAX_TOTAL_BYTES
    )
    private data class CachedMp4Meta(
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
    private val warmExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hh-lp-warm").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private data class WarmTask(
        val cacheKey: String,
        val pkg: String,
        val urls: List<String>
    )
    private val warmQueueLock = Any()
    private val pendingWarmQueue = ArrayDeque<WarmTask>(4)
    private var warmDrainScheduled = false
    private const val MAX_WARM_QUEUE_SIZE = 3
    private const val MAX_WARM_DOWNLOAD_BYTES = 4_500_000L

    private val recentResultLock = Any()
    private data class CachedLivePhotoResult(
        val pkg: String,
        val sourceKey: String,
        val timestampMs: Long,
        val result: LivePhotoResult
    )
    private var lastLivePhotoResult: CachedLivePhotoResult? = null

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
        // Lock-free fast path for repeated Activity.onResume checks
        if (hookedClassLoaders.containsKey(classLoader)) return 0
        if (hookedClassLoaders.putIfAbsent(classLoader, java.lang.Boolean.TRUE) != null) return 0

        var count = 0

        // Media3 / ExoPlayer hooks (CoolApk & others)
        count += installMedia3Hooks(xposed, classLoader)

        when (pkgName) {
            PKG_COOLAPK -> count += installCoolApkHooks(xposed, classLoader)
            PKG_XIAOHONGSHU -> count += installXiaohongshuHooks(xposed, classLoader)
            PKG_WECHAT -> count += installWeChatHooks(xposed, classLoader)
            PKG_DOUYIN, PKG_DOUYIN_LITE -> count += installDouyinHooks(xposed, classLoader)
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
                                val uri = runCatching { XposedReflect.getObjectField(spec, "uri") }.getOrNull()
                                val key = runCatching { XposedReflect.getObjectField(spec, "key") as? String }.getOrNull()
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
                                    recordCoolapkStringsFromArgs(chain.args)
                                    if (res is String) recordCoolapkUrlPairOrSingle(null, res)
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
                                    runCatching { recordVideoSourceOrJson(chain.getArg(0) as? String) }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name == "setDataSource" && pt.size >= 2 && pt[0] == Context::class.java && pt[1] == Uri::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching { recordVideoSource((chain.getArg(1) as? Uri)?.toString()) }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name == "setDataSourceJson" && pt.size >= 2 && pt[1] == String::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching { recordVideoSourceOrJson(chain.getArg(1) as? String) }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name == "_setDataSource" && pt.isNotEmpty() && pt[0] == String::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching { recordVideoSourceOrJson(chain.getArg(0) as? String) }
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
                                chain.getArg(0)?.let { recordStringsFromShallowObject(it, isCoolapk = false) }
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
                                    chain.getArg(0)?.let { recordStringsFromShallowObject(it, isCoolapk = false) }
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

    private fun installWeChatHooks(xposed: XposedInterface, classLoader: ClassLoader): Int {
        var count = 0

        // WeChat Tencent ThumbPlayer (used for Chat & Moments Live Photo playback)
        runCatching {
            val cls = XposedReflect.findClass("com.tencent.thumbplayer.tplayer.TPPlayer", classLoader)
            if (shouldHookClassOnce(cls)) {
                for (method in cls.declaredMethods) {
                    if (method.name != "setDataSource" || method.isSynthetic || Modifier.isAbstract(method.modifiers)) {
                        continue
                    }
                    val pt = method.parameterTypes
                    if (pt.isNotEmpty() && pt[0] == String::class.java) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching { recordVideoSource(chain.getArg(0) as? String) }
                                chain.proceed()
                            }
                            count++
                        }
                    } else if (pt.size == 1 && pt[0].name.contains("ITPMediaAsset")) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching {
                                    val asset = chain.getArg(0)
                                    if (asset != null) {
                                        val url = runCatching { XposedReflect.callMethod(asset, "getUrl") as? String }.getOrNull()
                                        if (!url.isNullOrBlank()) {
                                            recordVideoSource(url)
                                        } else {
                                            recordStringsFromShallowObject(asset, isCoolapk = false)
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

        // WeChat Moments FlexibleLivePhotoView.l(String)
        runCatching {
            val cls = XposedReflect.findClass(
                "com.tencent.mm.plugin.sns.ui.improve.view.flexible.FlexibleLivePhotoView",
                classLoader
            )
            if (shouldHookClassOnce(cls)) {
                for (method in cls.declaredMethods) {
                    if (method.parameterTypes.size == 1 && method.parameterTypes[0] == String::class.java &&
                        !method.isSynthetic && !Modifier.isAbstract(method.modifiers)
                    ) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching {
                                    val s = chain.getArg(0) as? String
                                    if (!s.isNullOrBlank() && (s.startsWith("/") || s.startsWith("http"))) {
                                        recordVideoSource(s)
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

    private fun installDouyinHooks(xposed: XposedInterface, classLoader: ClassLoader): Int {
        var count = 0

        // Douyin / ByteDance TTVideoEngine (all direct URL, model, strategy, and preloader APIs)
        runCatching {
            val ttCls = XposedReflect.findClass("com.ss.ttvideoengine.TTVideoEngine", classLoader)
            if (shouldHookClassOnce(ttCls)) {
                for (method in ttCls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    val name = method.name
                    val pt = method.parameterTypes
                    when {
                        name in setOf("setDirectURL", "setDirectUrlUseDataLoader", "setLocalURL") -> {
                            if (pt.isNotEmpty() && pt[0] == String::class.java) {
                                runCatching {
                                    xposed.hook(method).intercept { chain ->
                                        runCatching {
                                            val url = chain.getArg(0) as? String
                                            val key = if (chain.args.size >= 2) chain.getArg(1) as? String else null
                                            val vid = if (chain.args.size >= 3) chain.getArg(2) as? String else null
                                            recordDouyinDirectUrl(url, key, vid)
                                        }
                                        chain.proceed()
                                    }
                                    count++
                                }
                            } else if (pt.isNotEmpty() && pt[0] == Array<String>::class.java) {
                                runCatching {
                                    xposed.hook(method).intercept { chain ->
                                        runCatching {
                                            val urls = chain.getArg(0) as? Array<*>
                                            val key = if (chain.args.size >= 2) chain.getArg(1) as? String else null
                                            val vid = if (chain.args.size >= 3) chain.getArg(2) as? String else null
                                            urls?.forEach { u ->
                                                if (u is String) recordDouyinDirectUrl(u, key, vid)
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
                                            chain.getArg(0)?.let { extractFromDouyinDirectUrlItem(it) }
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
                                    runCatching {
                                        chain.getArg(0)?.let { extractUrlsFromTTVideoModel(it) }
                                    }
                                    chain.proceed()
                                }
                                count++
                            }
                        }
                        name == "setStrategySource" && pt.size == 1 -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching {
                                        chain.getArg(0)?.let { extractUrlsFromStrategySource(it) }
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
                                runCatching {
                                    chain.thisObject?.let { recordDouyinVideoInfoObject(it) }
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
                                    runCatching {
                                        chain.thisObject?.let { recordDouyinUrlModelOnce(it) }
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

        // Exact 1-to-1 binding for Douyin Comment Live Photos (`CommentImageStruct` -> `CommentImageLiveVideoStruct`)
        runCatching {
            val cisCls = XposedReflect.findClass("com.ss.android.ugc.aweme.comment.model.CommentImageStruct", classLoader)
            if (shouldHookClassOnce(cisCls)) {
                for (method in cisCls.declaredMethods) {
                    if (method.isSynthetic || Modifier.isAbstract(method.modifiers)) continue
                    if (method.parameterTypes.isEmpty() &&
                        method.returnType.name.endsWith("CommentImageLiveVideoStruct")
                    ) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                if (res != null) {
                                    runCatching {
                                        chain.thisObject?.let { recordDouyinCommentImageStruct(it, res) }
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
                    val isWireCtor = pt.size >= 10
                    val isParcelCtor = pt.size == 1 && pt[0] == android.os.Parcel::class.java
                    if (isWireCtor || isParcelCtor) {
                        runCatching {
                            xposed.hook(ctor).intercept { chain ->
                                val res = chain.proceed()
                                val inst = chain.thisObject
                                if (inst != null) {
                                    runCatching {
                                        val vidObj = XposedReflect.getObjectField(inst, "video")
                                        if (vidObj != null) {
                                            recordDouyinImageUrlStruct(inst, vidObj)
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

        return count
    }

    private fun recordDouyinCommentImageStruct(commentImgStruct: Any, liveVideoStruct: Any) {
        if (!markDouyinModelSeen(commentImgStruct)) return
        val vids = LinkedHashSet<String>(4)
        val playable = ArrayList<Pair<String, CodecHint>>(6)
        extractFromDouyinCommentLiveVideoStruct(liveVideoStruct, vids, playable)
        if (vids.isEmpty() && playable.isEmpty()) return

        val coverTokens = LinkedHashSet<String>(8)
        for (fname in listOf("a", "b", "d", "e", "f", "i", "localUrl")) {
            val um = runCatching { XposedReflect.getObjectField(commentImgStruct, fname) }.getOrNull() ?: continue
            collectDouyinCoverTokensFromUrlModel(um, coverTokens)
        }
        bindDouyinCoverAndVids(coverTokens, vids, playable, isComment = true)
    }

    private fun recordDouyinImageUrlStruct(imgStruct: Any, videoObj: Any) {
        if (!markDouyinModelSeen(imgStruct)) return
        val vids = LinkedHashSet<String>(4)
        val playable = ArrayList<Pair<String, CodecHint>>(8)
        extractFromDouyinVideoObject(videoObj, vids, playable)
        if (vids.isEmpty() && playable.isEmpty()) return

        val coverTokens = LinkedHashSet<String>(8)
        runCatching { XposedReflect.getObjectField(imgStruct, "uri") as? String }
            .getOrNull()?.let { coverTokens.addAll(extractDouyinCoverTokens(it)) }
        for (listField in listOf("urlList", "downloadUrlList", "watermarkFreeDownloadUrlList")) {
            val list = runCatching { XposedReflect.getObjectField(imgStruct, listField) as? Collection<*> }.getOrNull()
                ?: continue
            for (u in list) {
                if (u is String) coverTokens.addAll(extractDouyinCoverTokens(u))
            }
        }
        bindDouyinCoverAndVids(coverTokens, vids, playable, isComment = false)
    }

    private fun extractFromDouyinCommentLiveVideoStruct(
        liveVideo: Any,
        outVids: MutableSet<String>,
        outPlayable: MutableList<Pair<String, CodecHint>>
    ) {
        val vid = runCatching {
            (XposedReflect.getObjectField(liveVideo, "a") as? String)?.takeIf { it.isNotBlank() }
                ?: (XposedReflect.callMethod(liveVideo, "getVid") as? String)
        }.getOrNull().orEmpty()
        extractDouyinVideoId(vid)?.let { outVids += it }
        if (vid.length >= 12 && outVids.isEmpty()) {
            outVids += vid.lowercase(Locale.ROOT)
        }

        val urlList = runCatching {
            (XposedReflect.getObjectField(liveVideo, "b") as? Collection<*>)
                ?: (XposedReflect.callMethod(liveVideo, "LIZJ") as? Collection<*>)
        }.getOrNull() ?: return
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

    private fun extractFromDouyinVideoObject(
        videoObj: Any,
        outVids: MutableSet<String>,
        outPlayable: MutableList<Pair<String, CodecHint>>
    ) {
        for (field in videoObj.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            val ft = field.type.name
            if (ft.endsWith("VideoUrlModel") || ft == "java.util.List") {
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
    }

    private fun extractFromDouyinUrlModelFields(
        modelObj: Any,
        outVids: MutableSet<String>,
        outPlayable: MutableList<Pair<String, CodecHint>>
    ) {
        for (fname in listOf("uri", "urlKey", "fileKey", "ratioUri", "dashVideoId", "mDashVideoId")) {
            val s = runCatching { XposedReflect.getObjectField(modelObj, fname) as? String }.getOrNull()
            if (!s.isNullOrBlank()) extractDouyinVideoId(s)?.let { outVids += it }
        }
        val modelCodecType = runCatching {
            (XposedReflect.getObjectField(modelObj, "_codecType") as? Number)?.toInt()
                ?: (XposedReflect.getObjectField(modelObj, "codecType") as? Number)?.toInt()
        }.getOrNull()
        val urlKey = runCatching { XposedReflect.getObjectField(modelObj, "urlKey") as? String }.getOrNull().orEmpty()
        val modelHint = when (modelCodecType) {
            2 -> CodecHint.UNPLAYABLE
            1 -> CodecHint.PLAYABLE_HEVC
            0 -> CodecHint.PLAYABLE_H264
            else -> classifyCodecHint(urlKey)
        }
        val urlList = runCatching { XposedReflect.getObjectField(modelObj, "urlList") as? Collection<*> }.getOrNull()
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
        val bitRates = runCatching { XposedReflect.getObjectField(modelObj, "bitRate") as? Collection<*> }.getOrNull()
        if (!bitRates.isNullOrEmpty()) {
            for (br in bitRates) {
                if (br != null) extractFromDouyinBitRateObject(br, outVids, outPlayable)
            }
        }
    }

    private fun collectDouyinCoverTokensFromUrlModel(urlModel: Any, outTokens: MutableSet<String>) {
        runCatching { XposedReflect.getObjectField(urlModel, "uri") as? String }
            .getOrNull()?.let { outTokens.addAll(extractDouyinCoverTokens(it)) }
        for (listField in listOf("urlList", "downUrlList")) {
            val list = runCatching { XposedReflect.getObjectField(urlModel, listField) as? Collection<*> }.getOrNull()
                ?: continue
            for (item in list) {
                if (item is String) outTokens.addAll(extractDouyinCoverTokens(item))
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
            timestampMs = SystemClock.uptimeMillis()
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

    private fun extractFrescoSourceUrisFast(view: View): List<String> {
        val out = ArrayList<String>(4)
        val controller = runCatching { XposedReflect.callMethod(view, "getController") }.getOrNull()
            ?: runCatching {
                val holder = XposedReflect.getObjectField(view, "mDraweeHolder")
                    ?: XposedReflect.callMethod(view, "getDraweeHolder")
                holder?.let { XposedReflect.callMethod(it, "getController") }
            }.getOrNull()
            ?: return out

        val requests = ArrayList<Any>(2)
        runCatching { XposedReflect.callMethod(controller, "getImageRequest") }.getOrNull()?.let { requests += it }
        for (fname in listOf("mImageRequest", "y", "v", "n")) {
            val v = runCatching { XposedReflect.getObjectField(controller, fname) }.getOrNull() ?: continue
            if (v.javaClass.name.endsWith("ImageRequest") && v !in requests) requests += v
        }
        for (req in requests) {
            runCatching { XposedReflect.callMethod(req, "getSourceUri") as? Uri }
                .getOrNull()?.toString()?.let { if (it.isNotBlank()) out += it }
            for (uField in listOf("mSourceUri", "LIZIZ", "LIZJ")) {
                runCatching { XposedReflect.getObjectField(req, uField) as? Uri }
                    .getOrNull()?.toString()?.let { if (it.isNotBlank() && it !in out) out += it }
            }
            runCatching { XposedReflect.getObjectField(req, "LIZLLL") as? List<*> }
                .getOrNull()?.forEach { item ->
                    val s = when (item) {
                        is Uri -> item.toString()
                        is String -> item
                        else -> null
                    }
                    if (!s.isNullOrBlank() && s !in out) out += s
                }
        }
        return out
    }

    private fun isDouyinCommentContext(view: View, activity: Activity?): Boolean {
        val actName = activity?.javaClass?.name.orEmpty()
        if (actName.contains("Comment", ignoreCase = true)) return true
        var cur: View? = view
        var up = 0
        while (cur != null && up < 8) {
            if (cur.javaClass.name.contains("Comment", ignoreCase = true)) return true
            if (cur.id != View.NO_ID) {
                val entry = runCatching { cur.resources?.getResourceEntryName(cur.id) }.getOrNull()
                if (!entry.isNullOrBlank() && entry.contains("comment", ignoreCase = true)) return true
            }
            cur = cur.parent as? View
            up++
        }
        return false
    }

    private fun isDouyinModelSeen(obj: Any): Boolean =
        seenDouyinModelIds.containsKey(System.identityHashCode(obj))

    private fun markDouyinModelSeen(obj: Any): Boolean {
        val id = System.identityHashCode(obj)
        if (seenDouyinModelIds.size >= MAX_DOUYIN_SEEN_MODELS) {
            seenDouyinModelIds.clear()
        }
        return seenDouyinModelIds.putIfAbsent(id, java.lang.Boolean.TRUE) == null
    }

    private fun recordDouyinUrlModelOnce(modelObj: Any) {
        if (isDouyinModelSeen(modelObj)) return
        val bitRates = runCatching {
            XposedReflect.getObjectField(modelObj, "bitRate") as? Collection<*>
        }.getOrNull()
        val urlList = runCatching {
            XposedReflect.getObjectField(modelObj, "urlList") as? Collection<*>
        }.getOrNull()
        if (bitRates.isNullOrEmpty() && urlList.isNullOrEmpty()) return
        if (!markDouyinModelSeen(modelObj)) return

        val allVids = LinkedHashSet<String>(6)
        val playable = ArrayList<Pair<String, CodecHint>>(8)

        fun collectVid(raw: String?) {
            if (raw.isNullOrBlank()) return
            extractDouyinVideoId(raw)?.let { allVids += it }
        }

        val uri = runCatching { XposedReflect.getObjectField(modelObj, "uri") as? String }.getOrNull()
        val urlKey = runCatching { XposedReflect.getObjectField(modelObj, "urlKey") as? String }.getOrNull()
        val fileKey = runCatching { XposedReflect.getObjectField(modelObj, "fileKey") as? String }.getOrNull()
        val ratioUri = runCatching { XposedReflect.getObjectField(modelObj, "ratioUri") as? String }.getOrNull()
        val dashVid = runCatching {
            (XposedReflect.getObjectField(modelObj, "dashVideoId") as? String)
                ?: (XposedReflect.getObjectField(modelObj, "mDashVideoId") as? String)
        }.getOrNull()
        collectVid(uri)
        collectVid(urlKey)
        collectVid(fileKey)
        collectVid(ratioUri)
        collectVid(dashVid)

        val modelCodecType = runCatching {
            (XposedReflect.getObjectField(modelObj, "_codecType") as? Number)?.toInt()
                ?: (XposedReflect.getObjectField(modelObj, "codecType") as? Number)?.toInt()
        }.getOrNull()
        val modelHint = when (modelCodecType) {
            2 -> CodecHint.UNPLAYABLE
            1 -> CodecHint.PLAYABLE_HEVC
            0 -> CodecHint.PLAYABLE_H264
            else -> classifyCodecHint("${urlKey.orEmpty()} ${fileKey.orEmpty()}")
        }
        if (!urlList.isNullOrEmpty()) {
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

        if (!bitRates.isNullOrEmpty()) {
            for (br in bitRates) {
                if (br != null) {
                    extractFromDouyinBitRateObject(br, allVids, playable)
                }
            }
        }

        // Cross-index EVERY discovered vid on this VideoUrlModel (including bytevc2 vids!)
        // to every playable H.264 / ByteVC1 URL from the same model.
        if (allVids.isNotEmpty() && playable.isNotEmpty()) {
            // Prefer H.264 / ByteVC1 ahead of unknown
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
        val isBytevc1 = runCatching {
            (XposedReflect.getObjectField(brObj, "isBytevc1") as? Number)?.toInt()
                ?: (XposedReflect.getObjectField(brObj, "codecType") as? Number)?.toInt()
        }.getOrNull()
        val isH265 = runCatching {
            (XposedReflect.getObjectField(brObj, "isH265") as? Number)?.toInt()
        }.getOrNull()
        val gearName = runCatching { XposedReflect.getObjectField(brObj, "gearName") as? String }.getOrNull().orEmpty()
        val directUrlKey = runCatching {
            (XposedReflect.getObjectField(brObj, "urlKey") as? String)
                ?: (XposedReflect.callMethod(brObj, "getUrlKey") as? String)
        }.getOrNull().orEmpty()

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
            val cUri = runCatching { XposedReflect.getObjectField(container, "uri") as? String }.getOrNull().orEmpty()
            val cKey = runCatching { XposedReflect.getObjectField(container, "urlKey") as? String }.getOrNull().orEmpty()
            val cGear = runCatching { XposedReflect.getObjectField(container, "gearName") as? String }.getOrNull().orEmpty()
            extractDouyinVideoId(cUri)?.let { outVids += it }
            extractDouyinVideoId(cKey)?.let { outVids += it }

            val combinedHint = when {
                containerHint == CodecHint.UNPLAYABLE || classifyCodecHint("$cKey $cGear") == CodecHint.UNPLAYABLE ->
                    CodecHint.UNPLAYABLE
                containerHint != CodecHint.UNKNOWN -> containerHint
                else -> classifyCodecHint("$cKey $cGear")
            }

            for (listField in listOf("urlList", "downUrlList")) {
                val list = runCatching { XposedReflect.getObjectField(container, listField) as? Collection<*> }.getOrNull()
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

        // Standard BitRate fields: playAddr, playAddrBytevc1, playAddr265
        inspectUrlContainer(runCatching { XposedReflect.getObjectField(brObj, "playAddr") }.getOrNull(), fieldHint)
        inspectUrlContainer(
            runCatching { XposedReflect.getObjectField(brObj, "playAddrBytevc1") }.getOrNull(),
            if (fieldHint == CodecHint.UNPLAYABLE) CodecHint.UNPLAYABLE else CodecHint.PLAYABLE_HEVC
        )
        inspectUrlContainer(
            runCatching { XposedReflect.getObjectField(brObj, "playAddr265") }.getOrNull(),
            if (fieldHint == CodecHint.UNPLAYABLE) CodecHint.UNPLAYABLE else CodecHint.PLAYABLE_HEVC
        )
        // SimBitRate may store urlList directly on the bitrate object
        inspectUrlContainer(brObj, fieldHint)
    }

    private fun recordDouyinDirectUrl(url: String?, cacheKey: String?, vidArg: String?) {
        val raw = url?.trim()?.takeIf { it.length >= 6 } ?: return
        val combined = "$raw ${cacheKey.orEmpty()} ${vidArg.orEmpty()}"
        val codecHint = classifyCodecHint(combined)
        val vid = vidArg?.takeIf { it.length >= 12 }
            ?: extractDouyinVideoId(cacheKey.orEmpty())
            ?: extractDouyinVideoId(raw)
            ?: ""
        recordVideoSource(raw, cacheKey = cacheKey.orEmpty(), videoId = vid, codecHint = codecHint)
        if (vid.isNotEmpty() && codecHint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(raw)) {
            registerDouyinPlayableUrl(vid, raw, preferFront = codecHint == CodecHint.PLAYABLE_H264 || codecHint == CodecHint.PLAYABLE_HEVC)
        }
    }

    private fun extractFromDouyinDirectUrlItem(item: Any) {
        val cacheKey = runCatching {
            (XposedReflect.getObjectField(item, "mFileKey") as? String)
                ?: (XposedReflect.getObjectField(item, "mKey") as? String)
                ?: (XposedReflect.getObjectField(item, "fileKey") as? String)
        }.getOrNull()
        val vid = runCatching {
            (XposedReflect.getObjectField(item, "mVid") as? String)
                ?: (XposedReflect.getObjectField(item, "vid") as? String)
        }.getOrNull()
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
            recordDouyinDirectUrl(u, cacheKey, vid)
        }
    }

    private fun extractUrlsFromStrategySource(source: Any) {
        // StrategySource / PreloaderVideoModelItem / PreloaderURLItem may hold VideoModel, VideoInfo list, or URLs
        val vid = runCatching {
            (XposedReflect.callMethod(source, "vid") as? String)
                ?: (XposedReflect.getObjectField(source, "mVid") as? String)
                ?: (XposedReflect.getObjectField(source, "vid") as? String)
        }.getOrNull().orEmpty()
        runCatching { XposedReflect.callMethod(source, "videoModel") }.getOrNull()?.let {
            extractUrlsFromTTVideoModel(it, fallbackVid = vid)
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
                        extractUrlsFromTTVideoModel(v, fallbackVid = vid)
                    clsName.endsWith("VideoInfo") ->
                        recordDouyinVideoInfoObject(v, fallbackVid = vid)
                    v is String && v.startsWith("http") ->
                        recordDouyinDirectUrl(v, null, vid)
                    v is Array<*> ->
                        v.forEach { if (it is String && it.startsWith("http")) recordDouyinDirectUrl(it, null, vid) }
                    v is Iterable<*> ->
                        v.take(12).forEach { item ->
                            when {
                                item is String && item.startsWith("http") -> recordDouyinDirectUrl(item, null, vid)
                                item != null && item.javaClass.name.endsWith("VideoInfo") ->
                                    recordDouyinVideoInfoObject(item, fallbackVid = vid)
                            }
                        }
                }
            }
            cur = cur.superclass
            steps++
        }
    }

    private fun extractUrlsFromTTVideoModel(model: Any, fallbackVid: String = "") {
        val list = runCatching { XposedReflect.callMethod(model, "getVideoInfoList") as? Iterable<*> }.getOrNull()
        if (list != null) {
            for (vi in list) {
                if (vi != null) recordDouyinVideoInfoObject(vi, fallbackVid = fallbackVid)
            }
        }
        // Fallback: inspect mJsonInfo if present
        val jsonStr = runCatching {
            XposedReflect.getObjectField(model, "mJsonInfo")?.toString()
        }.getOrNull()
        if (!jsonStr.isNullOrBlank()) {
            recordVideoSourceOrJson(jsonStr)
        }
    }

    private fun recordDouyinVideoInfoObject(videoInfo: Any, fallbackVid: String = "") {
        val codec1 = runCatching { XposedReflect.getObjectField(videoInfo, "mCodecType") as? String }.getOrNull().orEmpty()
        val codec2 = runCatching { XposedReflect.getObjectField(videoInfo, "mCodecTypeVer2") as? String }.getOrNull().orEmpty()
        val fileHash = runCatching {
            (XposedReflect.getObjectField(videoInfo, "mFileHash") as? String)?.takeIf { it.isNotBlank() }
                ?: (XposedReflect.getObjectField(videoInfo, "mFileHashVer2") as? String)
        }.getOrNull().orEmpty()
        val fileId = runCatching { XposedReflect.getObjectField(videoInfo, "mFileId") as? String }.getOrNull().orEmpty()
        val mediaType = runCatching {
            (XposedReflect.getObjectField(videoInfo, "mMediaType") as? Number)?.toInt()
        }.getOrNull()
        // In TTVideoEngine, mMediaType == 1 is audio-only; 0 is video
        if (mediaType == 1) return

        val codecHint = classifyCodecHint("$codec1 $codec2 $fileHash $fileId")
        val vid = extractDouyinVideoId(fileId)
            ?: extractDouyinVideoId(fileHash)
            ?: extractDouyinVideoId(fallbackVid)
            ?: ""

        val urls = LinkedHashSet<String>(4)
        for (fname in listOf("mMainUrl", "mMainUrlVer2", "mBackupUrl1", "mBackupUrl1Ver2", "mBackupUrl2")) {
            val u = runCatching { XposedReflect.getObjectField(videoInfo, fname) as? String }.getOrNull()
            if (!u.isNullOrBlank() && u.startsWith("http")) urls += u
        }
        for (fname in listOf("mURLs", "mURLsVer2")) {
            val arr = runCatching { XposedReflect.getObjectField(videoInfo, fname) as? Array<*> }.getOrNull()
            arr?.forEach { if (it is String && it.startsWith("http")) urls += it }
        }
        for (u in urls) {
            val urlCodec = if (codecHint != CodecHint.UNKNOWN) codecHint else classifyCodecHint(u)
            val resolvedVid = vid.ifEmpty { extractDouyinVideoId(u).orEmpty() }
            if (urlCodec != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(u)) {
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

    private fun registerDouyinPlayableUrl(vid: String, url: String, preferFront: Boolean) {
        if (vid.isBlank() || url.isBlank()) return
        synchronized(douyinVidMapLock) {
            lastDouyinVidMapUpdateMs = SystemClock.uptimeMillis()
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
                }
                douyinPlayableUrlsByVid[vid] = LinkedHashSet<String>(4).apply { add(url) }
            }
        }
    }

    private fun lookupDouyinPlayableUrls(vid: String): List<String> {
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

    private fun recordCoolapkUrlPairOrSingle(staticUrl: String?, dynamicUrl: String?) {
        val dyn = dynamicUrl?.trim()?.takeIf { isLikelyLivePhotoVideoUrl(it) }
        val stat = staticUrl?.trim()?.takeIf { isCoolapkLivePicStaticUrl(it) }
        if (dyn != null) {
            recordVideoSource(dyn, cacheKey = stat.orEmpty())
        }
        if (stat != null && dyn != null) {
            synchronized(coolapkMapLock) {
                while (coolapkStaticToDynamic.size >= MAX_COOLAPK_URL_MAP) {
                    val eldest = coolapkStaticToDynamic.entries.iterator().next().key
                    coolapkStaticToDynamic.remove(eldest)
                }
                coolapkStaticToDynamic[stat] = dyn
                coolapkStaticToDynamic[stat.substringBefore('?')] = dyn
            }
        }
    }

    private fun recordStringsFromShallowObject(obj: Any, isCoolapk: Boolean) {
        var staticUrl: String? = null
        var dynamicUrl: String? = null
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
                            recordVideoSourceOrJson(v)
                        }
                    }
                    is Uri -> recordVideoSource(v.toString())
                    is Array<*> -> v.take(6).forEach { if (it is String) recordVideoSourceOrJson(it) }
                    is Iterable<*> -> v.take(6).forEach { if (it is String) recordVideoSourceOrJson(it) }
                }
            }
            cur = cur.superclass
            steps++
        }
        if (isCoolapk) {
            recordCoolapkUrlPairOrSingle(staticUrl, dynamicUrl)
        }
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

    private fun recordVideoSourceOrJson(raw: String?) {
        val value = raw?.trim() ?: return
        if (value.length < 6) return
        if (value.startsWith("{") || value.startsWith("[") || value.contains("\"http")) {
            val urls = extractUrlsFromText(value)
            val xhsWarmCandidates = ArrayList<Pair<String, CodecHint>>(4)
            for (u in urls.take(12)) {
                if (isLikelyLivePhotoVideoUrl(u)) {
                    val codec = classifyCodecHint(u)
                    val vid = extractDouyinVideoId(u).orEmpty()
                    recordVideoSource(u, videoId = vid, codecHint = codec, autoWarm = false)
                    if (vid.isNotEmpty() && codec != CodecHint.UNPLAYABLE) {
                        registerDouyinPlayableUrl(vid, u, preferFront = codec != CodecHint.UNKNOWN)
                    }
                    if (isXhsWarmableVideoUrl(u)) {
                        xhsWarmCandidates += u to codec
                    }
                }
            }
            if (xhsWarmCandidates.isNotEmpty()) {
                val sorted = xhsWarmCandidates.sortedBy { codecDownloadRank(it.second) }
                val primaryUrl = sorted.first().first
                val primaryKey = canonicalMediaCacheKey(PKG_XIAOHONGSHU, primaryUrl)
                val mirrorUrls = sorted.map { it.first }
                    .distinct()
                    .filter { canonicalMediaCacheKey(PKG_XIAOHONGSHU, it) == primaryKey }
                    .take(3)
                warmLivePhotoUrlInBackground(primaryUrl, PKG_XIAOHONGSHU, mirrorUrls)
            }
        } else {
            recordVideoSource(value)
        }
    }

    private fun warmLivePhotoUrlInBackground(
        url: String,
        pkg: String,
        mirrorUrls: List<String> = listOf(url)
    ) {
        if (pkg != PKG_XIAOHONGSHU) return
        if (!isXhsWarmableVideoUrl(url)) return
        val cacheKey = canonicalMediaCacheKey(pkg, url)
        val alreadyReady = synchronized(downloadCacheLock) {
            downloadedVideoCache[cacheKey] != null && validatedDownloadMeta[cacheKey] != null
        }
        if (alreadyReady || inFlightDownloads.containsKey(cacheKey)) return
        val urlsToTry = (listOf(url) + mirrorUrls).distinct().take(3)
        val shouldSubmit: Boolean
        synchronized(warmQueueLock) {
            pendingWarmQueue.removeAll { it.cacheKey == cacheKey }
            while (pendingWarmQueue.size >= MAX_WARM_QUEUE_SIZE) {
                pendingWarmQueue.removeFirst()
            }
            pendingWarmQueue.addLast(WarmTask(cacheKey, pkg, urlsToTry))
            if (!warmDrainScheduled) {
                warmDrainScheduled = true
                shouldSubmit = true
            } else {
                shouldSubmit = false
            }
        }
        if (shouldSubmit) {
            runCatching {
                warmExecutor.execute { drainWarmQueue() }
            }.onFailure {
                synchronized(warmQueueLock) { warmDrainScheduled = false }
            }
        }
    }

    private fun drainWarmQueue() {
        while (true) {
            val task = synchronized(warmQueueLock) {
                val next = pendingWarmQueue.pollFirst()
                if (next == null) {
                    warmDrainScheduled = false
                }
                next
            } ?: return
            executeWarmTask(task)
        }
    }

    private fun executeWarmTask(task: WarmTask) {
        val cacheKey = task.cacheKey
        val cachedNow = synchronized(downloadCacheLock) {
            downloadedVideoCache[cacheKey] != null && validatedDownloadMeta[cacheKey] != null
        }
        if (cachedNow || inFlightDownloads.containsKey(cacheKey)) return
        val future = CompletableFuture<Pair<ByteArray?, String>>()
        if (inFlightDownloads.putIfAbsent(cacheKey, future) != null) return
        var result: ByteArray? = null
        var errTag = ""
        try {
            // Check if XHS already finished caching this stream on disk (0 network traffic!)
            val ctx = appContextRef
            var raw: ByteArray? = null
            if (ctx != null) {
                val dirs = collectVideoCacheDirs(ctx, task.pkg)
                for (u in task.urls) {
                    val diskFile = resolveUrlInCaches(u, dirs)
                    if (diskFile != null && isXhsCacheFileComplete(diskFile)) {
                        val insp = MotionPhotoMuxer.inspectMp4File(diskFile)
                        if (insp.isPlayableMotionPhotoMp4) {
                            raw = readExactPrefix(diskFile, insp.validByteLength)
                            if (raw != null) break
                        }
                    }
                }
            }
            if (raw == null) {
                for (u in task.urls) {
                    raw = httpGetMp4Bytes(
                        url = u,
                        referer = null,
                        isCancelled = { false },
                        maxBytes = MAX_WARM_DOWNLOAD_BYTES
                    ) { errTag = it }
                    if (raw != null || errTag == "tooBig") break
                }
            }
            if (raw != null) {
                val inspection = MotionPhotoMuxer.inspectMp4(raw)
                if (inspection.isPlayableMotionPhotoMp4) {
                    val trimmed = if (inspection.validByteLength in 16L until raw.size.toLong()) {
                        raw.copyOf(inspection.validByteLength.toInt())
                    } else {
                        raw
                    }
                    synchronized(downloadCacheLock) {
                        downloadedVideoCache[cacheKey] = trimmed
                    }
                    // Pre-validate metadata on this background thread so long-press takes ~0ms!
                    if (ctx != null) {
                        preValidateDownloadedBytes(ctx, cacheKey, trimmed, inspection.videoCodecFourcc ?: "mp4")
                    }
                    result = trimmed
                } else {
                    errTag = "codec:${inspection.videoCodecFourcc ?: "none"}"
                }
            }
        } catch (_: Throwable) {
        } finally {
            future.complete(result to errTag)
            inFlightDownloads.remove(cacheKey, future)
        }
    }

    private fun preValidateDownloadedBytes(appCtx: Context, cacheKey: String, bytes: ByteArray, fourcc: String) {
        val already = synchronized(downloadCacheLock) { validatedDownloadMeta.containsKey(cacheKey) }
        if (already) return
        val tmpFile = runCatching { File.createTempFile("hh_lp_v_", ".mp4", appCtx.cacheDir) }.getOrNull() ?: return
        try {
            tmpFile.writeBytes(bytes)
            val meta = inspectAndValidatePlayableMp4Meta(tmpFile, 0, 0, fourcc)
            if (meta != null) {
                synchronized(downloadCacheLock) {
                    while (validatedDownloadMeta.size >= 32) {
                        val eldest = validatedDownloadMeta.entries.iterator().next().key
                        validatedDownloadMeta.remove(eldest)
                    }
                    validatedDownloadMeta[cacheKey] = meta
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    private fun recordVideoSource(
        raw: String?,
        cacheKey: String = "",
        videoId: String = "",
        codecHint: CodecHint = CodecHint.UNKNOWN,
        autoWarm: Boolean = true
    ) {
        val value = raw?.trim()?.takeIf { it.length >= 6 && it.length < 2048 } ?: return
        val lower = value.lowercase(Locale.ROOT)
        // Ignore our own temporary MediaExtractor/MediaMetadataRetriever validation files!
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
            !lower.contains("_lp")
        ) {
            return
        }
        val effectiveCodec = if (codecHint != CodecHint.UNKNOWN) codecHint else classifyCodecHint("$value $cacheKey")
        val effectiveVid = videoId.ifEmpty {
            extractDouyinVideoId(cacheKey) ?: extractDouyinVideoId(value).orEmpty()
        }
        val now = SystemClock.uptimeMillis()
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
        // Proactively warm XHS live photo streams in the background so first long-press is instant
        if (autoWarm && isHttp && isXhsWarmableVideoUrl(value)) {
            warmLivePhotoUrlInBackground(value, PKG_XIAOHONGSHU)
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

        // Ensure dynamic/unpacked ClassLoader hooks are active (e.g. CoolApk, WeChat)
        ensureRuntimeHooks(xposedRef, pkg, view.javaClass.classLoader)
        val activity = unwrapActivity(context)
        appContextRef = appCtx
        if (activity != null) {
            ensureRuntimeHooks(xposedRef, pkg, activity.javaClass.classLoader)
        }

        val foundFiles = LinkedHashSet<File>(10)
        val foundUrls = LinkedHashSet<CandidateUrl>(16)
        val coverJpegCandidates = LinkedHashSet<File>(8)
        val coolapkStaticUrls = LinkedHashSet<String>(6)
        val wechatImagePaths = LinkedHashSet<String>(6)
        val discoveredDouyinVids = LinkedHashSet<String>(6)

        val overlappingPlayers = ArrayList<View>(4)
        val siblingCoverImages = ArrayList<View>(4)
        var evidence = hasLivePhotoEvidence(view, pkg, overlappingPlayers, siblingCoverImages)

        // Douyin fast-path: exact 1-to-1 match by cover image Fresco URI (`CommentImageStruct` / `ImageUrlStruct`)
        val isDouyinPkg = pkg == PKG_DOUYIN || pkg == PKG_DOUYIN_LITE
        val isDouyinComment = isDouyinPkg && isDouyinCommentContext(view, activity)
        var douyinExactBound = false
        if (isDouyinPkg && !isCancelled()) {
            val coverTokens = LinkedHashSet<String>(6)
            for (cv in listOf(view) + siblingCoverImages) {
                for (u in extractFrescoSourceUrisFast(cv)) {
                    coverTokens.addAll(extractDouyinCoverTokens(u))
                }
            }
            val bound = lookupDouyinBoundByCoverTokens(coverTokens)
            if (bound != null) {
                douyinExactBound = true
                evidence = true
                discoveredDouyinVids.addAll(bound.vids)
                for ((u, hint) in bound.playableUrls) {
                    foundUrls += CandidateUrl(u, hint, priority = 100)
                }
            }
        }

        // Bounded scan over view + view.mKeyedTags + overlapping players + sibling covers + up to 6 ancestors
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val sink = ScanSink(
            pkg = pkg,
            foundFiles = foundFiles,
            foundUrls = foundUrls,
            coverJpegCandidates = coverJpegCandidates,
            coolapkStaticUrls = coolapkStaticUrls,
            wechatImagePaths = wechatImagePaths,
            discoveredDouyinVids = discoveredDouyinVids
        )

        collectKeyedTags(view).forEach { scanObjectForMedia(it, 0, visited, sink) }
        scanObjectForMedia(view, 0, visited, sink)
        for (player in overlappingPlayers) {
            if (isCancelled()) return null
            collectKeyedTags(player).forEach { scanObjectForMedia(it, 0, visited, sink) }
            scanObjectForMedia(player, 0, visited, sink)
            // Extract coverView/redPlayer directly from XHS RedPlayerView if present
            if (pkg == PKG_XIAOHONGSHU) {
                inspectXhsRedPlayerView(player, siblingCoverImages, visited, sink)
            }
        }
        for (coverView in siblingCoverImages) {
            if (isCancelled()) return null
            scanObjectForMedia(coverView, 0, visited, sink)
        }

        var ancestor = view.parent as? ViewGroup
        var up = 0
        while (ancestor != null && up < 6 && !isCancelled()) {
            if (pkg == PKG_XIAOHONGSHU && ancestor.javaClass.name.contains("RedPlayerView")) {
                evidence = true
                inspectXhsRedPlayerView(ancestor, siblingCoverImages, visited, sink)
            }
            if (pkg == PKG_WECHAT && (
                    ancestor.javaClass.name.contains("LivePhoto") ||
                        ancestor.javaClass.name.contains("FlexibleLivePhoto")
                    )
            ) {
                evidence = true
                runCatching {
                    XposedReflect.callMethod(ancestor, "getThumbImageView") as? View
                }.getOrNull()?.let { thumb ->
                    if (thumb !in siblingCoverImages) siblingCoverImages += thumb
                }
            }
            ancestor.tag?.let { scanObjectForMedia(it, 1, visited, sink) }
            collectKeyedTags(ancestor).forEach { scanObjectForMedia(it, 1, visited, sink) }
            scanObjectFieldsNonAndroid(ancestor, 1, visited, sink)
            ancestor = ancestor.parent as? ViewGroup
            up++
        }

        // Bounded Activity inspection for Compose (CoolApk PhotoPreviewActivity) / WeChat gallery / XHS / Douyin
        if (activity != null && !isCancelled() && !douyinExactBound) {
            val actName = activity.javaClass.name
            val shouldScanActivity = when (pkg) {
                PKG_COOLAPK -> actName.contains("PhotoPreview", ignoreCase = true) ||
                    actName.contains("Image", ignoreCase = true) ||
                    evidence
                PKG_WECHAT -> actName.contains("Gallery", ignoreCase = true) ||
                    actName.contains("SnsBrowse", ignoreCase = true) ||
                    actName.contains("Browse", ignoreCase = true) ||
                    evidence
                PKG_XIAOHONGSHU -> foundUrls.isEmpty()
                PKG_DOUYIN, PKG_DOUYIN_LITE -> evidence && foundUrls.isEmpty() && !isDouyinComment
                else -> false
            }
            if (shouldScanActivity) {
                scanObjectFieldsNonAndroid(activity, 1, visited, sink)
            }
        }

        // WeChat: derive `<path>_lp` / `<base>.jpg_lp` sibling files directly from discovered image paths
        if (pkg == PKG_WECHAT && !isCancelled()) {
            for (imgPath in wechatImagePaths) {
                for (lpCandidate in deriveWeChatLivePhotoVideoPaths(imgPath)) {
                    val f = File(lpCandidate)
                    if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                        foundFiles += f
                        evidence = true
                    }
                }
            }
            // Also check cover files inside coverJpegCandidates for sibling `_lp`
            for (coverFile in coverJpegCandidates.toList()) {
                for (lpCandidate in deriveWeChatLivePhotoVideoPaths(coverFile.absolutePath)) {
                    val f = File(lpCandidate)
                    if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                        foundFiles += f
                        evidence = true
                    }
                }
            }
        }

        // CoolApk: resolve staticUrl (`-livepic@...jpg`) -> signed dynamicUrl (`.jpg.mp4?...`)
        if (pkg == PKG_COOLAPK && !isCancelled()) {
            if (coolapkStaticUrls.isNotEmpty()) {
                evidence = true
            }
            resolveCoolapkDynamicUrls(appCtx, coolapkStaticUrls, evidence, activity, foundUrls)
        }

        // Layer 0: already-muxed Motion Photo JPEG on disk (any extension)
        for (jpg in coverJpegCandidates) {
            if (isCancelled()) return null
            if (MotionPhotoMuxer.isMotionPhotoFile(jpg)) {
                val bytes = runCatching { jpg.readBytes() }.getOrNull()
                if (bytes != null && bytes.size > 8192) {
                    xposedRef?.let {
                        XposedReflect.logInfo(it, TAG, "hit layer0 pkg=$pkg file=${jpg.name} size=${bytes.size}")
                    }
                    return LivePhotoResult(bytes, "layer0-existing-mvimg:${jpg.name}")
                }
            }
        }

        if (isCancelled()) return null

        // Snapshot URLs explicitly bound to the touched view / overlapping player before merging global recents
        val viewBoundUrls = LinkedHashSet<CandidateUrl>(foundUrls)
        val viewBoundTokens = viewBoundUrls.flatMapTo(LinkedHashSet()) { extractVideoTokensFromUrl(it.url) }

        // Match recent player hook ring buffer
        val now = SystemClock.uptimeMillis()
        val recentSnapshot = synchronized(recentSourcesLock) {
            pruneRecentLocked(now)
            recentVideoSources.filter { now - it.timestampMs <= MATCH_TTL_MS }.asReversed()
        }

        // Fast exit for plain static photos: avoid walking cache directories when no live-photo signal exists.
        val hasWeChatRecentLp = pkg == PKG_WECHAT && recentSnapshot.any {
            it.pathOrUrl.startsWith("/") && it.pathOrUrl.endsWith("_lp", ignoreCase = true)
        }
        if (!evidence && foundFiles.isEmpty() && foundUrls.isEmpty() && discoveredDouyinVids.isEmpty() && !hasWeChatRecentLp) {
            return null
        }

        val coverViewForHint = selectPrimaryCoverView(view, siblingCoverImages)
        val rawViewW = coverViewForHint.width.takeIf { it > 0 } ?: view.width.takeIf { it > 0 } ?: coverBitmapHint?.width ?: 0
        val rawViewH = coverViewForHint.height.takeIf { it > 0 } ?: view.height.takeIf { it > 0 } ?: coverBitmapHint?.height ?: 0
        val dm = view.resources?.displayMetrics
        val isFullscreenCanvas = dm != null && dm.widthPixels > 0 && dm.heightPixels > 0 &&
            rawViewW >= (dm.widthPixels * 0.90f).roundToInt() &&
            rawViewH >= (dm.heightPixels * 0.72f).roundToInt()
        // Always prefer the unwrapped drawable's intrinsic bitmap aspect ratio over the View's box
        // (avoids rejecting 9:16/16:9 Live Photos shown inside 1:1 comment thumbnails, fixed-ratio
        // XHS note pagers, or 20:9 fullscreen letterboxed canvases).
        val intrinsicBmp = if (coverViewForHint is ImageView) {
            findFirstBitmapFromDrawable(coverViewForHint.drawable, 0)
        } else {
            null
        }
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
        var matchedSource: String? = null
        var matchedCanonicalKey = ""
        var skippedUnplayableCodecs = 0
        var lastDlErr = ""
        var lastCacheRej = ""

        // Zero-disk-I/O RAM fast path: if a view-bound (or newest XHS) stream is already warmed + validated in RAM,
        // skip cache directory scanning completely (~0ms MP4 lookup!).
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
                (it.pathOrUrl.startsWith("http://") || it.pathOrUrl.startsWith("https://")) &&
                    it.codecHint != CodecHint.UNPLAYABLE &&
                    isLikelyLivePhotoVideoUrl(it.pathOrUrl)
            }
            if (newestHttp != null) {
                tryRamFastHit(newestHttp.pathOrUrl, isExactBound = false)
            }
        }

        val mp4Candidates = LinkedHashSet<File>(16)
        val cacheDirs = if (matchedMp4Bytes == null) collectVideoCacheDirs(appCtx, pkg) else emptyList()
        if (matchedMp4Bytes == null) {
            // Build ordered MP4 candidates (Layer 2)
            for (f in foundFiles) {
                if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                    mp4Candidates += f
                }
            }

            // Pre-list cache directories ONCE per extraction (avoids dozens of redundant listFiles + open syscalls!)
            val cacheSnapshot = snapshotVideoCacheFiles(cacheDirs)
            for (cu in foundUrls) {
                resolveUrlInCacheSnapshot(cu.url, cacheDirs, cacheSnapshot)?.let { mp4Candidates += it }
            }

            val urlTokens = viewBoundTokens

            // XHS comment guard: if the touched view or newest player event already points to a specific
            // XHS stream URL that is not yet completely/validly cached on disk, download (or hit RAM cache for)
            // that exact URL first instead of falling back to an older post's completed `stream_*` cache file.
            val xhsPriorityDownloadUrls = ArrayList<Pair<String, Boolean>>(6)
            if (pkg == PKG_XIAOHONGSHU) {
                val viewBoundUrlSet = LinkedHashSet<String>(6)
                for (cu in viewBoundUrls) {
                    if (cu.codecHint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(cu.url)) {
                        val cached = resolveUrlInCacheSnapshot(cu.url, cacheDirs, cacheSnapshot)
                        val diskPlayable = cached != null && isXhsCacheFileComplete(cached) &&
                            MotionPhotoMuxer.inspectMp4File(cached).isPlayableMotionPhotoMp4
                        val key = canonicalMediaCacheKey(pkg, cu.url)
                        if (!diskPlayable || isVideoCachedInMemory(key)) {
                            if (viewBoundUrlSet.add(cu.url)) {
                                xhsPriorityDownloadUrls += cu.url to true
                            }
                        }
                    }
                }
                if (evidence && viewBoundUrls.isEmpty()) {
                    val newestHttp = recentSnapshot.firstOrNull {
                        (it.pathOrUrl.startsWith("http://") || it.pathOrUrl.startsWith("https://")) &&
                            it.codecHint != CodecHint.UNPLAYABLE &&
                            isLikelyLivePhotoVideoUrl(it.pathOrUrl)
                    }
                    if (newestHttp != null) {
                        val cached = resolveUrlInCacheSnapshot(newestHttp.pathOrUrl, cacheDirs, cacheSnapshot)
                        val diskPlayable = cached != null && isXhsCacheFileComplete(cached) &&
                            MotionPhotoMuxer.inspectMp4File(cached).isPlayableMotionPhotoMp4
                        val key = canonicalMediaCacheKey(pkg, newestHttp.pathOrUrl)
                        if (!diskPlayable || isVideoCachedInMemory(key)) {
                            xhsPriorityDownloadUrls += newestHttp.pathOrUrl to false
                        }
                    }
                }
            }

            // Douyin comment isolation: if this is an exact-bound cover OR a Douyin comment image,
            // NEVER merge global recent player sources (which belong to the main post!).
            val allowGlobalRecent = !douyinExactBound && !(isDouyinComment && foundUrls.isEmpty() && discoveredDouyinVids.isEmpty())
            if (allowGlobalRecent) {
                for (rec in recentSnapshot) {
                    val s = rec.pathOrUrl
                    if (rec.videoId.isNotEmpty() && !isDouyinComment) {
                        discoveredDouyinVids += rec.videoId
                    }
                    if (s.startsWith("/")) {
                        val f = File(s)
                        if (f.isFile && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                            val isWeChatLp = pkg == PKG_WECHAT && s.lowercase(Locale.ROOT).endsWith("_lp")
                            val tokenMatches = urlTokens.isEmpty() || urlTokens.any { s.contains(it) }
                            if (tokenMatches && (evidence || isWeChatLp)) {
                                mp4Candidates += f
                                if (isWeChatLp) {
                                    evidence = true
                                    deriveWeChatCoverFromLpPath(s)?.let { coverJpegCandidates += it }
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

            // If evidence is true and still no direct hit, check recently modified cache videos
            // (skip guessing random cache files for Douyin comments / exact-bound covers / XHS priority URLs)
            val deferRecentCacheScan = (pkg == PKG_XIAOHONGSHU && xhsPriorityDownloadUrls.isNotEmpty()) ||
                douyinExactBound || isDouyinComment
            if (mp4Candidates.isEmpty() && evidence && !deferRecentCacheScan && !isCancelled()) {
                val wallNow = System.currentTimeMillis()
                val recentCacheFiles = cacheSnapshot.filter { f ->
                    wallNow - f.lastModified() <= CACHE_RECENT_WINDOW_MS &&
                        classifyCodecHint(f.name) != CodecHint.UNPLAYABLE &&
                        hasMp4HeaderOnDisk(f)
                }
                val sorted = recentCacheFiles.sortedByDescending { it.lastModified() }
                mp4Candidates.addAll(sorted.take(8))
            }

            // For Douyin: collect video IDs from cached candidates too (e.g. bytevc2 .mdl) so we can
            // immediately find sibling playable h264/bytevc1 cache files or hooked playable URLs.
            if (isDouyinPkg) {
                if (!douyinExactBound && !isDouyinComment) {
                    for (cand in mp4Candidates) {
                        extractDouyinVideoId(cand.name)?.let { discoveredDouyinVids += it }
                    }
                }
                if (discoveredDouyinVids.isNotEmpty()) {
                    val playableSiblingFiles = ArrayList<File>(4)
                    discoveredDouyinVids.forEachIndexed { idx, vid ->
                        val vidPriority = (if (douyinExactBound) 95 else 60 - idx * 5).coerceAtLeast(15)
                        findDouyinPlayableCacheFileInSnapshot(vid, cacheSnapshot)?.let { playableSiblingFiles += it }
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
            }

            // XHS priority path: prefer RAM-warmed & view-bound streams before falling back to disk cache
            val rejectedContentKeys = HashSet<String>(4)
            if (xhsPriorityDownloadUrls.isNotEmpty() && !isCancelled()) {
                val priorityDeadlineMs = SystemClock.uptimeMillis() + 950L
                val orderedPriority = xhsPriorityDownloadUrls
                    .sortedWith(
                        compareByDescending<Pair<String, Boolean>> { isVideoCachedInMemory(canonicalMediaCacheKey(pkg, it.first)) }
                            .thenByDescending { it.second }
                            .thenBy { codecDownloadRank(classifyCodecHint(it.first)) }
                    )
                    .distinctBy { it.first }
                    .take(3)
                for ((url, isExactBound) in orderedPriority) {
                    if (isCancelled() || SystemClock.uptimeMillis() > priorityDeadlineMs) break
                    val key = canonicalMediaCacheKey(pkg, url)
                    if (key in rejectedContentKeys) continue
                    val checkW = if (isExactBound) 0 else viewW
                    val checkH = if (isExactBound) 0 else viewH
                    var err = ""
                    val downloaded = downloadAndValidateVideoUrl(appCtx, pkg, url, checkW, checkH, isCancelled) {
                        err = it
                        lastDlErr = it
                    }
                    if (downloaded != null) {
                        matchedMp4Bytes = downloaded.first
                        matchedCanonicalKey = key
                        matchedSource = "dl-exact:${matchedCanonicalKey.takeLast(12)}(${downloaded.second})"
                        break
                    } else if (err.startsWith("codec:") || err == "meta" || err == "cachedMeta") {
                        rejectedContentKeys += key
                    }
                }
            }

            for (candidate in mp4Candidates) {
                if (matchedMp4Bytes != null) break
                if (isCancelled()) return null
                // Check XHS -map completeness before wasting time
                if (pkg == PKG_XIAOHONGSHU && !isXhsCacheFileComplete(candidate)) {
                    lastCacheRej = "xhsMap"
                    continue
                }
                val inspection = MotionPhotoMuxer.inspectMp4File(candidate)
                if (!inspection.isPlayableMotionPhotoMp4) {
                    lastCacheRej = "box:${inspection.videoCodecFourcc ?: "none"}${if (inspection.isTruncated) ":trunc" else ""}${if (inspection.isFragmented) ":frag" else ""}"
                    if (inspection.hasVideoTrack && !inspection.isGalleryPlayableCodec) {
                        skippedUnplayableCodecs++
                        if (pkg == PKG_DOUYIN || pkg == PKG_DOUYIN_LITE) {
                            extractDouyinVideoId(candidate.name)?.let { vid ->
                                discoveredDouyinVids += vid
                                for (playableUrl in lookupDouyinPlayableUrls(vid)) {
                                    foundUrls += CandidateUrl(playableUrl, classifyCodecHint(playableUrl), priority = 40)
                                }
                            }
                        }
                    }
                    continue
                }
                // Direct exact file matches (e.g. WeChat `<md5>.jpg_lp` derived from `<md5>.jpg`) bypass view-bounds aspect check.
                val isDirectExactFile = candidate in foundFiles
                val checkW = if (isDirectExactFile) 0 else viewW
                val checkH = if (isDirectExactFile) 0 else viewH
                var metadataValid = validatePlayableMp4Metadata(candidate, checkW, checkH)
                var trimmedBytes: ByteArray? = null
                if (!metadataValid && inspection.validByteLength in MIN_MP4_BYTES until candidate.length()) {
                    trimmedBytes = readExactPrefix(candidate, inspection.validByteLength)
                    if (trimmedBytes != null && MotionPhotoMuxer.hasValidMp4Header(trimmedBytes)) {
                        val tmpFile = runCatching { File.createTempFile("hh_lp_trim_", ".mp4", appCtx.cacheDir) }.getOrNull()
                        if (tmpFile != null) {
                            try {
                                tmpFile.writeBytes(trimmedBytes)
                                metadataValid = validatePlayableMp4Metadata(tmpFile, checkW, checkH)
                            } catch (_: Throwable) {
                                metadataValid = false
                            } finally {
                                runCatching { tmpFile.delete() }
                            }
                        }
                    }
                }
                if (!metadataValid) {
                    lastCacheRej = "meta(${checkW}x${checkH})"
                }
                if (metadataValid) {
                    val bytes = trimmedBytes ?: readExactPrefix(candidate, inspection.validByteLength)
                    if (bytes != null && MotionPhotoMuxer.hasValidMp4Header(bytes)) {
                        matchedMp4Bytes = bytes
                        matchedSource = "cache:${candidate.name}(${inspection.videoCodecFourcc})"
                        break
                    }
                }
            }

            // CoolApk fallback: try assembling recent multi-chunk Media3 `.v3.exo` cache if single files missed
            if (matchedMp4Bytes == null && pkg == PKG_COOLAPK && evidence && !isCancelled()) {
                val exoDir = File(appCtx.cacheDir, "exoplayer_video_cache")
                if (exoDir.isDirectory) {
                    val assembled = tryAssembleRecentExoCacheMp4(appCtx, exoDir, viewW, viewH, isCancelled)
                    if (assembled != null) {
                        matchedMp4Bytes = assembled.first
                        matchedSource = assembled.second
                    }
                }
            }

            // Douyin paused live-photo fallback: ONLY for main post (NEVER for comment images!)
            if (matchedMp4Bytes == null && isDouyinPkg && evidence && !isDouyinComment && !douyinExactBound && foundUrls.isEmpty()) {
                val freshNow = SystemClock.uptimeMillis()
                if (freshNow - lastDouyinVidMapUpdateMs <= 15_000L) {
                    val freshest = synchronized(douyinVidMapLock) {
                        douyinPlayableUrlsByVid.entries.lastOrNull()?.value?.firstOrNull()
                    }
                    if (freshest != null) {
                        foundUrls += CandidateUrl(freshest, classifyCodecHint(freshest), priority = 10)
                    }
                }
            }

            // Bounded HTTPS download fallback when evidence is true (or explicit playable video URL found)
            if (matchedMp4Bytes == null && (evidence || foundUrls.isNotEmpty()) && !isCancelled()) {
                // Order download targets: RAM-warmed hits first, then highest priority + playable codec hints, never UNPLAYABLE
                val maxAttempts = 3
                val dlDeadlineMs = SystemClock.uptimeMillis() + 950L
                val viewBoundUrlStrings = viewBoundUrls.mapTo(HashSet(viewBoundUrls.size)) { it.url }
                val orderedCandidates = foundUrls
                    .filter { it.codecHint != CodecHint.UNPLAYABLE && isLikelyLivePhotoVideoUrl(it.url) }
                    .sortedWith(
                        compareByDescending<CandidateUrl> { isVideoCachedInMemory(canonicalMediaCacheKey(pkg, it.url)) }
                            .thenByDescending { it.priority }
                            .thenBy { codecDownloadRank(it.codecHint) }
                    )
                    .distinctBy { it.url }
                    .take(maxAttempts)

                for (cu in orderedCandidates) {
                    if (isCancelled() || SystemClock.uptimeMillis() > dlDeadlineMs) break
                    val key = canonicalMediaCacheKey(pkg, cu.url)
                    if (key in rejectedContentKeys) continue
                    val isExactBound = douyinExactBound || cu.priority >= 80 || cu.url in viewBoundUrlStrings
                    val checkW = if (isExactBound) 0 else viewW
                    val checkH = if (isExactBound) 0 else viewH
                    var err = ""
                    val downloaded = downloadAndValidateVideoUrl(appCtx, pkg, cu.url, checkW, checkH, isCancelled) {
                        err = it
                        lastDlErr = it
                    }
                    if (downloaded != null) {
                        matchedMp4Bytes = downloaded.first
                        matchedCanonicalKey = key
                        matchedSource = "dl:${matchedCanonicalKey.takeLast(12)}(${downloaded.second})"
                        break
                    } else if (err.startsWith("codec:") || err == "meta" || err == "cachedMeta") {
                        rejectedContentKeys += key
                    }
                }
            }
        }

        val mp4Bytes = matchedMp4Bytes ?: run {
            if (evidence) {
                val dyMapSize = synchronized(douyinVidMapLock) { douyinPlayableUrlsByVid.size }
                val dyCovSize = synchronized(douyinVidMapLock) { douyinCoverTokenMap.size }
                xposedRef?.let {
                    XposedReflect.logInfo(
                        it,
                        TAG,
                        "miss pkg=$pkg ev=true cands=${mp4Candidates.size} skipCodec=$skippedUnplayableCodecs " +
                            "urls=${foundUrls.size} vUrls=${viewBoundUrls.size} recent=${recentSnapshot.size} " +
                            "dirs=${cacheDirs.size} vids=${discoveredDouyinVids.size} dyMap=$dyMapSize " +
                            "dyCov=$dyCovSize cmt=$isDouyinComment exact=$douyinExactBound " +
                            "lpStatic=${coolapkStaticUrls.size} dlErr=$lastDlErr cacheRej=$lastCacheRej"
                    )
                }
            }
            return null
        }

        // Fast-path: if pre-extract just built the exact same live photo within 10 seconds, reuse it (0ms!)
        val resultKey = "${matchedCanonicalKey.ifEmpty { matchedSource.orEmpty() }}@${System.identityHashCode(coverViewForHint)}"
        if (resultKey.isNotEmpty()) {
            val cachedNow = SystemClock.uptimeMillis()
            val hitCached = synchronized(recentResultLock) {
                val prev = lastLivePhotoResult
                if (prev != null && prev.pkg == pkg && prev.sourceKey == resultKey &&
                    cachedNow - prev.timestampMs <= 10_000L
                ) {
                    prev.result
                } else {
                    null
                }
            }
            if (hitCached != null) {
                return hitCached
            }
        }

        // CoolApk: try locating cover JPEG from image_cache via staticUrl
        if (pkg == PKG_COOLAPK && coolapkStaticUrls.isNotEmpty()) {
            findCoolapkCoverInImageCache(appCtx, coolapkStaticUrls)?.let { coverJpegCandidates += it }
        }

        // Layer 3: resolve crisp non-black cover JPEG bytes (never accept solid-black surface snapshot!)
        val coverJpeg = resolveCoverJpegBytes(
            appCtx = appCtx,
            pkg = pkg,
            primaryView = coverViewForHint,
            touchedView = view,
            overlappingPlayers = overlappingPlayers,
            siblingCoverImages = siblingCoverImages,
            coverJpegCandidates = coverJpegCandidates,
            coverBitmapHint = coverBitmapHint,
            mp4Bytes = mp4Bytes,
            isCancelled = isCancelled
        ) ?: run {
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
        val finalResult = LivePhotoResult(muxed, "mux:$matchedSource")
        if (resultKey.isNotEmpty()) {
            synchronized(recentResultLock) {
                lastLivePhotoResult = CachedLivePhotoResult(pkg, resultKey, SystemClock.uptimeMillis(), finalResult)
            }
        }
        xposedRef?.let {
            XposedReflect.logInfo(
                it,
                TAG,
                "hit pkg=$pkg src=$matchedSource cover=${coverJpeg.size} mp4=${mp4Bytes.size} out=${muxed.size}"
            )
        }
        return finalResult
    }

    private fun codecDownloadRank(hint: CodecHint): Int = when (hint) {
        CodecHint.PLAYABLE_H264 -> 0
        CodecHint.PLAYABLE_HEVC -> 1
        CodecHint.UNKNOWN -> 2
        CodecHint.UNPLAYABLE -> 9
    }

    private fun selectPrimaryCoverView(touchedView: View, siblingCoverImages: List<View>): View {
        if (touchedView is ImageView) return touchedView
        val bestSibling = siblingCoverImages.firstOrNull { iv ->
            (iv is ImageView && iv.drawable != null) || iv.javaClass.name.contains("Drawee")
        }
        return bestSibling ?: siblingCoverImages.firstOrNull() ?: touchedView
    }

    private fun inspectXhsRedPlayerView(
        playerView: View,
        outSiblingCovers: MutableList<View>,
        visited: MutableSet<Any>,
        sink: ScanSink
    ) {
        runCatching {
            val cover = (XposedReflect.callMethod(playerView, "getCoverView") as? View)
                ?: (XposedReflect.getObjectField(playerView, "coverView") as? View)
            if (cover != null && cover !in outSiblingCovers) {
                outSiblingCovers += cover
            }
        }
        runCatching {
            val ds = XposedReflect.callMethod(playerView, "getRedPlayerDataSource")
                ?: XposedReflect.getObjectField(playerView, "redPlayerDataSource")
            if (ds != null) scanObjectForMedia(ds, 1, visited, sink)
        }
        runCatching {
            val rp = XposedReflect.callMethod(playerView, "getPlayer")
                ?: XposedReflect.getObjectField(playerView, "redPlayer")
            if (rp != null) {
                runCatching { XposedReflect.callMethod(rp, "getPlayUrl") as? String }
                    .getOrNull()?.let { inspectStringForMedia(it, sink) }
                runCatching { XposedReflect.callMethod(rp, "getDataSource") as? String }
                    .getOrNull()?.let { inspectStringForMedia(it, sink) }
                scanObjectForMedia(rp, 1, visited, sink)
            }
        }
    }

    private fun resolveCoolapkDynamicUrls(
        appCtx: Context,
        staticUrls: Set<String>,
        evidence: Boolean,
        activity: Activity?,
        outUrls: MutableSet<CandidateUrl>
    ) {
        // 1. Check in-memory hooked map first
        synchronized(coolapkMapLock) {
            for (s in staticUrls) {
                coolapkStaticToDynamic[s]?.let {
                    outUrls += CandidateUrl(it, CodecHint.UNKNOWN, priority = 35)
                }
                coolapkStaticToDynamic[s.substringBefore('?')]?.let {
                    outUrls += CandidateUrl(it, CodecHint.UNKNOWN, priority = 35)
                }
            }
        }

        // 2. Query CoolApk's local SQLite `video_url_db` (`video_url_cache` table)
        val isPreviewAct = activity?.javaClass?.name?.contains("PhotoPreview", ignoreCase = true) == true
        if (staticUrls.isEmpty() && !evidence && !isPreviewAct) return
        val dbFile = runCatching { appCtx.getDatabasePath("video_url_db") }.getOrNull()
        if (dbFile == null || !dbFile.isFile) return

        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            val nowMs = System.currentTimeMillis()
            val nowSec = nowMs / 1000L

            if (staticUrls.isNotEmpty()) {
                for (s in staticUrls) {
                    val base = s.substringBefore('?')
                    db.rawQuery(
                        "SELECT dynamicUrl, expirationTimestamp FROM video_url_cache WHERE staticUrl = ? OR staticUrl = ? LIMIT 2",
                        arrayOf(s, base)
                    ).use { c ->
                        while (c.moveToNext()) {
                            val dyn = c.getString(0).orEmpty()
                            val exp = c.getLong(1)
                            val notExpired = isCoolapkTimestampFresh(exp, nowSec, nowMs)
                            if (dyn.isNotBlank() && isLikelyLivePhotoVideoUrl(dyn)) {
                                outUrls += CandidateUrl(dyn, CodecHint.UNKNOWN, priority = if (notExpired) 40 else 15)
                            }
                        }
                    }
                }
            } else if (isPreviewAct || evidence) {
                // Compose PhotoPreviewActivity fallback: grab the freshest non-expired entries
                db.rawQuery(
                    "SELECT staticUrl, dynamicUrl, expirationTimestamp FROM video_url_cache ORDER BY expirationTimestamp DESC LIMIT 6",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        val dyn = c.getString(1).orEmpty()
                        val exp = c.getLong(2)
                        if (isCoolapkTimestampFresh(exp, nowSec, nowMs) && isLikelyLivePhotoVideoUrl(dyn)) {
                            outUrls += CandidateUrl(dyn, CodecHint.UNKNOWN, priority = 20)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // DB may be busy or schema changed; safely ignore
        } finally {
            runCatching { db?.close() }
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
        if (target is TextureView || target is SurfaceView || isPlayerLikeView(target)) {
            outOverlappingPlayers += target
            foundEvidence = true
        }
        if (!hasTargetRect) return foundEvidence

        val targetArea = targetRect.width().toLong() * targetRect.height().toLong()
        val seenViews = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        seenViews += target
        val goneXhsPlayers = ArrayList<View>(2)

        fun searchSubtree(node: View, depth: Int, parentUp: Int) {
            if (depth > 5 || !seenViews.add(node)) return
            val isVisible = node.visibility == View.VISIBLE
            if (isVisible && hasLivePhotoKeywordInView(node)) {
                foundEvidence = true
            }
            val isPlayer = node is TextureView || node is SurfaceView || isPlayerLikeView(node)
            val isCoverImg = node is ImageView || node.javaClass.name.contains("Drawee") ||
                (pkg == PKG_WECHAT && (node.javaClass.name.contains("WxImageView") || node.javaClass.name.contains("MultiTouchImageView")))

            // Note: cover ImageViews are often hidden (INVISIBLE/alpha=0) while video plays in Douyin/XHS,
            // and paused LivePhoto player views in Douyin comments can be INVISIBLE (not GONE) behind the cover!
            val playerEligible = isPlayer && (
                isVisible ||
                    (node.visibility != View.GONE && (isPlayerLikeView(node) || pkg == PKG_DOUYIN || pkg == PKG_DOUYIN_LITE || pkg == PKG_XIAOHONGSHU))
                )
            if (playerEligible) {
                val loc = IntArray(2)
                node.getLocationOnScreen(loc)
                val nr = Rect(loc[0], loc[1], loc[0] + node.width, loc[1] + node.height)
                if (!nr.isEmpty && node.width >= 64 && node.height >= 64) {
                    val ix = max(0, min(targetRect.right, nr.right) - max(targetRect.left, nr.left))
                    val iy = max(0, min(targetRect.bottom, nr.bottom) - max(targetRect.top, nr.top))
                    val interArea = ix.toLong() * iy.toLong()
                    if (targetArea > 0L && interArea * 100L >= targetArea * 40L) {
                        outOverlappingPlayers += node
                        foundEvidence = true
                    }
                }
            } else if (pkg == PKG_XIAOHONGSHU &&
                node.visibility == View.GONE &&
                parentUp <= 2 &&
                goneXhsPlayers.size < 2 &&
                isPlayerLikeView(node)
            ) {
                // XHS may mark RedPlayerView GONE after autoplay finishes or on swipe-back;
                // never trigger evidence from a GONE view, only inspect it if a visible Live badge confirms evidence.
                if (node.width >= 64 && node.height >= 64) {
                    val loc = IntArray(2)
                    node.getLocationOnScreen(loc)
                    val nr = Rect(loc[0], loc[1], loc[0] + node.width, loc[1] + node.height)
                    val ix = max(0, min(targetRect.right, nr.right) - max(targetRect.left, nr.left))
                    val iy = max(0, min(targetRect.bottom, nr.bottom) - max(targetRect.top, nr.top))
                    val interArea = ix.toLong() * iy.toLong()
                    if (targetArea > 0L && interArea * 100L >= targetArea * 40L) {
                        goneXhsPlayers += node
                    }
                } else if (node.width == 0 && node.height == 0) {
                    goneXhsPlayers += node
                }
            } else if (isCoverImg && outSiblingCovers.size < 4 && node.width >= 64 && node.height >= 64) {
                val loc = IntArray(2)
                node.getLocationOnScreen(loc)
                val nr = Rect(loc[0], loc[1], loc[0] + node.width, loc[1] + node.height)
                val ix = max(0, min(targetRect.right, nr.right) - max(targetRect.left, nr.left))
                val iy = max(0, min(targetRect.bottom, nr.bottom) - max(targetRect.top, nr.top))
                val interArea = ix.toLong() * iy.toLong()
                if (targetArea > 0L && interArea * 100L >= targetArea * 40L) {
                    outSiblingCovers += node
                }
            }

            if (node is ViewGroup && depth < 5) {
                val count = min(node.childCount, 24)
                for (i in 0 until count) {
                    val child = node.getChildAt(i) ?: continue
                    searchSubtree(child, depth + 1, parentUp)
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
        while (cur != null && up < 5) {
            if (hasLivePhotoKeywordInView(cur)) {
                foundEvidence = true
            }
            val count = min(cur.childCount, 24)
            for (i in 0 until count) {
                val child = cur.getChildAt(i) ?: continue
                if (child === target) continue
                searchSubtree(child, 0, up)
            }
            val curArea = cur.width.toLong() * cur.height.toLong()
            if (screenArea > 0L && curArea >= screenArea && up >= 2) {
                break
            }
            cur = cur.parent as? ViewGroup
            up++
        }
        if (foundEvidence && outOverlappingPlayers.isEmpty() && goneXhsPlayers.isNotEmpty()) {
            outOverlappingPlayers.addAll(goneXhsPlayers)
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
        return lower.contains("coolapk") && lower.contains("livepic") &&
            (path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") || path.endsWith(".webp"))
    }

    internal fun extractCoolapkLivePicStaticUrl(text: String): String? =
        COOLAPK_LIVEPIC_STATIC_REGEX.find(text)?.value

    internal fun isLikelyLivePhotoVideoUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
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
            lower.contains("stream_")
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

    private fun isXhsCacheFileComplete(file: File): Boolean {
        val mapFile = File("${file.absolutePath}-map")
        if (!mapFile.isFile || mapFile.length() !in 8L..16384L) return true
        val info = runCatching { parseXhsCacheMap(mapFile.readText(Charsets.UTF_8)) }.getOrNull() ?: return true
        return info.isComplete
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
                // Primary Live Photo cache on XHS 9.x: files/rescache/live_photo_netcache/preload
                extFiles?.let {
                    dirs += File(it, "rescache/live_photo_netcache/preload")
                    dirs += File(it, "rescache/live_photo_netcache")
                }
                filesDir?.let {
                    dirs += File(it, "rescache/live_photo_netcache/preload")
                }
                extCache?.let {
                    dirs += File(it, "preload")
                    dirs += File(it, "wk_inner_video/preload")
                    dirs += File(it, "wk_preload/wk_video/preload")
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
                // WeChat uses direct `<path>_lp` & TPPlayer hooks; avoid brute-walking 65k image2 buckets.
                val dataRoot = filesDir?.parentFile
                val microMsg = dataRoot?.let { File(it, "MicroMsg") }
                if (microMsg != null && microMsg.isDirectory) {
                    microMsg.listFiles()?.forEach { acct ->
                        if (acct.isDirectory && acct.name.length == 32) {
                            File(acct, "sns").takeIf { it.isDirectory }?.let { dirs += it }
                            File(acct, "video").takeIf { it.isDirectory }?.let { dirs += it }
                        }
                    }
                }
            }
        }
        return dirs.filter { it.isDirectory }
    }

    private fun resolveDouyinCacheKey(cacheKey: String, cacheDirs: List<File>): File? {
        if (cacheKey.length < 8) return null
        for (dir in cacheDirs) {
            val direct = File(dir, "$cacheKey.mdl")
            if (direct.isFile && direct.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) return direct
        }
        return null
    }

    private fun snapshotVideoCacheFiles(cacheDirs: List<File>): List<File> {
        val out = ArrayList<File>(64)
        fun walk(dir: File, depth: Int) {
            if (depth > 2 || !dir.isDirectory || out.size >= 320) return
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (out.size >= 320) return
                if (f.isDirectory) {
                    walk(f, depth + 1)
                } else {
                    val name = f.name
                    if (isVideoCacheFileName(name) && f.length() in MIN_MP4_BYTES..MAX_MP4_BYTES) {
                        out += f
                    }
                }
            }
        }
        for (dir in cacheDirs) {
            walk(dir, 0)
        }
        return out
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
            val rank = codecDownloadRank(hint)
            if (rank < bestRank) {
                best = f
                bestRank = rank
            }
        }
        return best
    }

    private fun resolveUrlInCacheSnapshot(url: String, cacheDirs: List<File>, snapshot: List<File>): File? {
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
        if (tokens.isEmpty()) return null
        for (f in snapshot) {
            val name = f.name
            if (classifyCodecHint(name) == CodecHint.UNPLAYABLE) continue
            if (tokens.any { it.length >= 8 && name.contains(it) } && hasMp4HeaderOnDisk(f)) {
                return f
            }
        }
        return null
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
            if (inspected++ > 160) break
            if (f.isDirectory) {
                findFileMatchingTokens(f, tokens, depth + 1)?.let { return it }
                continue
            }
            if (f.length() !in MIN_MP4_BYTES..MAX_MP4_BYTES) continue
            val name = f.name
            if (!isVideoCacheFileName(name)) continue
            if (classifyCodecHint(name) == CodecHint.UNPLAYABLE) continue
            if (tokens.any { it.length >= 8 && name.contains(it) } && hasMp4HeaderOnDisk(f)) {
                return f
            }
        }
        return null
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
            val sorted = list.sortedBy { it.offset }
            if (sorted.isNotEmpty() && sorted.first().offset == 0L) {
                result[id] = sorted
            }
        }
        return result
    }

    private fun tryAssembleRecentExoCacheMp4(
        appCtx: Context,
        exoDir: File,
        viewW: Int,
        viewH: Int,
        isCancelled: () -> Boolean
    ): Pair<ByteArray, String>? {
        val nowMs = System.currentTimeMillis()
        val recentChunks = ArrayList<File>(24)
        val buckets = exoDir.listFiles { it.isDirectory } ?: return null
        for (b in buckets) {
            b.listFiles { f ->
                f.isFile &&
                    f.name.endsWith(".v3.exo") &&
                    nowMs - f.lastModified() <= CACHE_RECENT_WINDOW_MS
            }?.forEach { recentChunks += it }
        }
        if (recentChunks.isEmpty()) return null
        val groups = groupContiguousExoChunks(recentChunks)
            .entries
            .sortedByDescending { entry -> entry.value.maxOf { it.file.lastModified() } }
            .take(4)

        for ((id, chunks) in groups) {
            if (isCancelled()) return null
            var expectedOffset = 0L
            val contiguous = ArrayList<ExoChunk>(chunks.size)
            for (ch in chunks) {
                if (ch.offset != expectedOffset) break
                contiguous += ch
                expectedOffset += ch.file.length()
            }
            if (expectedOffset !in MIN_MP4_BYTES..MAX_MP4_BYTES) continue
            if (!hasMp4HeaderOnDisk(contiguous.first().file)) continue
            val tmpFile = runCatching { File.createTempFile("hh_lp_exo_", ".mp4", appCtx.cacheDir) }.getOrNull()
                ?: continue
            try {
                tmpFile.outputStream().use { out ->
                    for (ch in contiguous) {
                        ch.file.inputStream().use { inp -> inp.copyTo(out) }
                    }
                }
                val inspection = MotionPhotoMuxer.inspectMp4File(tmpFile)
                if (inspection.isPlayableMotionPhotoMp4 && validatePlayableMp4Metadata(tmpFile, viewW, viewH)) {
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

    private fun validatePlayableMp4Metadata(file: File, viewW: Int, viewH: Int): Boolean =
        inspectAndValidatePlayableMp4Meta(file, viewW, viewH, "mp4") != null

    private fun downloadAndValidateVideoUrl(
        appCtx: Context,
        pkg: String,
        url: String,
        viewW: Int,
        viewH: Int,
        isCancelled: () -> Boolean,
        onError: ((String) -> Unit)? = null
    ): Pair<ByteArray, String>? {
        val cacheKey = canonicalMediaCacheKey(pkg, url)
        val cachedBytes = synchronized(downloadCacheLock) { downloadedVideoCache[cacheKey] }
        val cachedMeta = synchronized(downloadCacheLock) { validatedDownloadMeta[cacheKey] }
        if (cachedBytes != null && cachedMeta != null) {
            if (isLivePhotoDurationValid(cachedMeta.durationMs) &&
                (viewW <= 0 || viewH <= 0 || cachedMeta.width <= 0 || cachedMeta.height <= 0 ||
                    isAspectRatioCompatible(viewW, viewH, cachedMeta.width, cachedMeta.height, cachedMeta.rotation))
            ) {
                return cachedBytes to cachedMeta.fourcc
            }
            onError?.invoke("cachedMeta")
            return null
        }

        val bytes = cachedBytes ?: run {
            if (isCancelled()) {
                onError?.invoke("cancel")
                return null
            }
            val waitDeadline = SystemClock.uptimeMillis() + 850L

            fun awaitFuture(target: CompletableFuture<Pair<ByteArray?, String>>): Pair<ByteArray?, String>? {
                while (SystemClock.uptimeMillis() < waitDeadline) {
                    if (isCancelled()) {
                        onError?.invoke("cancel")
                        return null
                    }
                    val rem = (waitDeadline - SystemClock.uptimeMillis()).coerceIn(1L, 35L)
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
                                val inspection = MotionPhotoMuxer.inspectMp4(downloaded)
                                if (inspection.isPlayableMotionPhotoMp4) {
                                    val trimmed = if (inspection.validByteLength in 16L until downloaded.size.toLong()) {
                                        downloaded.copyOf(inspection.validByteLength.toInt())
                                    } else {
                                        downloaded
                                    }
                                    synchronized(downloadCacheLock) {
                                        downloadedVideoCache[cacheKey] = trimmed
                                    }
                                    preValidateDownloadedBytes(appCtx, cacheKey, trimmed, inspection.videoCodecFourcc ?: "mp4")
                                    trimmedResult = trimmed
                                } else {
                                    errTag = "codec:${inspection.videoCodecFourcc ?: "none"}"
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

            // Join an in-flight download/warm if present; if a low-cap warm aborted with tooBig/cancel/network err,
            // retry cleanly on dlExecutor at full MAX_DOWNLOAD_BYTES within the remaining budget.
            val existing = inFlightDownloads[cacheKey]
            val pair = if (existing != null) {
                val joined = awaitFuture(existing) ?: return null
                if (joined.first == null &&
                    !isCancelled() &&
                    SystemClock.uptimeMillis() + 80L < waitDeadline &&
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

        // Fast check: background worker may already have populated validatedDownloadMeta!
        val postMeta = synchronized(downloadCacheLock) { validatedDownloadMeta[cacheKey] }
        if (postMeta != null) {
            if (isLivePhotoDurationValid(postMeta.durationMs) &&
                (viewW <= 0 || viewH <= 0 || postMeta.width <= 0 || postMeta.height <= 0 ||
                    isAspectRatioCompatible(viewW, viewH, postMeta.width, postMeta.height, postMeta.rotation))
            ) {
                return bytes to postMeta.fourcc
            }
            onError?.invoke("cachedMeta")
            return null
        }

        val inspection = MotionPhotoMuxer.inspectMp4(bytes)
        if (!inspection.isPlayableMotionPhotoMp4) {
            onError?.invoke("codec:${inspection.videoCodecFourcc ?: "none"}")
            return null
        }

        val tmpFile = runCatching { File.createTempFile("hh_lp_", ".mp4", appCtx.cacheDir) }.getOrNull()
            ?: return null
        return try {
            tmpFile.writeBytes(bytes)
            val meta = inspectAndValidatePlayableMp4Meta(tmpFile, viewW, viewH, inspection.videoCodecFourcc ?: "mp4")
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

    private fun inspectAndValidatePlayableMp4Meta(
        file: File,
        viewW: Int,
        viewH: Int,
        fourcc: String
    ): CachedMp4Meta? {
        if (!file.isFile || file.length() !in MIN_MP4_BYTES..MAX_MP4_BYTES) return null
        val mmr = MediaMetadataRetriever()
        var durationMs = 0L
        var vidW = 0
        var vidH = 0
        var rot = 0
        val mmrOk = try {
            mmr.setDataSource(file.absolutePath)
            durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: return null
            if (!isLivePhotoDurationValid(durationMs)) return null
            vidW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            vidH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            if (vidW > MAX_PLAYABLE_VIDEO_SIDE || vidH > MAX_PLAYABLE_VIDEO_SIDE) return null
            rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            if (viewW > 0 && viewH > 0 && vidW > 0 && vidH > 0) {
                if (!isAspectRatioCompatible(viewW, viewH, vidW, vidH, rot)) {
                    return null
                }
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { mmr.release() }
        }
        if (!mmrOk) return null

        val extractor = MediaExtractor()
        val extOk = try {
            extractor.setDataSource(file.absolutePath)
            var foundPlayableVideoTrack = false
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.ROOT) ?: continue
                if (!mime.startsWith("video/")) continue
                if (mime !in PLAYABLE_MEDIA_MIMES) return null
                if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    val fps = runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(0)
                    if (fps > MAX_PLAYABLE_FPS) return null
                }
                foundPlayableVideoTrack = true
                break
            }
            foundPlayableVideoTrack
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { extractor.release() }
        }
        return if (extOk) CachedMp4Meta(fourcc, durationMs, vidW, vidH, rot) else null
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
            conn.connectTimeout = 900
            conn.readTimeout = 1500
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
                if (!MotionPhotoMuxer.hasValidMp4Header(data)) {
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

    private fun resolveCoverJpegBytes(
        appCtx: Context,
        pkg: String,
        primaryView: View,
        touchedView: View,
        overlappingPlayers: List<View>,
        siblingCoverImages: List<View>,
        coverJpegCandidates: Set<File>,
        coverBitmapHint: Bitmap?,
        mp4Bytes: ByteArray,
        isCancelled: () -> Boolean
    ): ByteArray? {
        // 1. Accept any candidate file starting with JPEG SOI (including .cnt, .1, .0, extensionless)
        for (f in coverJpegCandidates) {
            if (isCancelled()) return null
            if (f.isFile && f.length() in MIN_COVER_JPEG_BYTES.toLong()..(12L * 1024L * 1024L) && hasJpegSoiOnDisk(f)) {
                val bytes = runCatching { f.readBytes() }.getOrNull()
                if (bytes != null && bytes.size >= MIN_COVER_JPEG_BYTES && isJpegSoiBytes(bytes)) {
                    return bytes
                }
            }
        }

        // 2. Reuse AnimatedMediaExtractor full-res original static extraction (Fresco/ImageDecoder/Glide disk cache)
        val coverViews = LinkedHashSet<View>(4).apply {
            add(primaryView)
            addAll(siblingCoverImages)
            if (touchedView is ImageView) add(touchedView)
        }
        for (cv in coverViews) {
            if (isCancelled()) return null
            if (cv !is ImageView && !cv.javaClass.name.contains("Drawee")) continue
            val staticMedia = runCatching {
                AnimatedMediaExtractor.extractOriginalStaticImageFromView(cv, isCancelled)
            }.getOrNull()
            if (staticMedia != null && staticMedia.bytes.size >= MIN_COVER_JPEG_BYTES) {
                if (isJpegSoiBytes(staticMedia.bytes)) {
                    return staticMedia.bytes
                }
                // Transcode WebP/PNG original cover to crisp JPEG
                val bmp = runCatching {
                    BitmapFactory.decodeByteArray(staticMedia.bytes, 0, staticMedia.bytes.size)
                }.getOrNull()
                if (bmp != null) {
                    try {
                        if (!isNearlyUniformBlack(bmp)) {
                            compressBitmapToJpeg(bmp)?.let { return it }
                        }
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }
            }
        }

        // 3. Unwrap ImageView drawable -> raw underlying Bitmap (BEFORE view.draw letterboxing/rounded corners!)
        for (cv in coverViews) {
            val iv = cv as? ImageView ?: continue
            findFirstBitmapFromDrawable(iv.drawable, 0)?.let { bmp ->
                if (!isNearlyUniformBlack(bmp)) {
                    compressBitmapToJpeg(bmp)?.let { return it }
                }
            }
        }

        // 4. Full-res keyframe directly from the validated MP4 itself: crisp, exact aspect ratio,
        //    ZERO black letterbox bars, ZERO rounded corners, ZERO UI badges!
        extractKeyframeJpegFromMp4(appCtx, mp4Bytes, isCancelled)?.let { return it }

        // 5. Last-resort UI snapshot fallbacks (only if original image, raw drawable, AND MP4 keyframe all failed)
        coverBitmapHint?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }?.let { bmp ->
            if (!isNearlyUniformBlack(bmp)) {
                compressBitmapToJpeg(bmp)?.let { return it }
            }
        }

        val textureViews = LinkedHashSet<TextureView>(2).apply {
            if (touchedView is TextureView) add(touchedView)
            overlappingPlayers.filterIsInstanceTo(this)
        }
        for (tv in textureViews) {
            if (isCancelled()) return null
            captureTextureViewJpeg(tv, isCancelled)?.let { return it }
        }

        val snapshotTarget = when {
            primaryView !is TextureView && primaryView !is SurfaceView -> primaryView
            touchedView !is TextureView && touchedView !is SurfaceView -> touchedView
            else -> null
        }
        if (snapshotTarget != null && !snapshotTarget.javaClass.name.contains("AndroidComposeView")) {
            captureViewSnapshotJpeg(snapshotTarget, isCancelled)?.let { return it }
        }

        return null
    }

    private fun extractKeyframeJpegFromMp4(
        appCtx: Context,
        mp4Bytes: ByteArray,
        isCancelled: () -> Boolean
    ): ByteArray? {
        if (isCancelled()) return null
        val tmpFile = runCatching { File.createTempFile("hh_lp_kf_", ".mp4", appCtx.cacheDir) }.getOrNull()
            ?: return null
        val mmr = MediaMetadataRetriever()
        return try {
            tmpFile.writeBytes(mp4Bytes)
            mmr.setDataSource(tmpFile.absolutePath)
            val frame = mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(-1L)
                ?: return null
            try {
                if (frame.width <= 0 || frame.height <= 0) return null
                compressBitmapToJpeg(frame)
            } finally {
                if (!frame.isRecycled) frame.recycle()
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
            runCatching { tmpFile.delete() }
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
            if (isNearlyUniformBlack(captured)) null else compressBitmapToJpeg(captured)
        } finally {
            if (!captured.isRecycled) captured.recycle()
        }
    }

    private fun findFirstBitmapFromDrawable(drawable: Drawable?, depth: Int): Bitmap? {
        if (drawable == null || depth > 7) return null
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
        // Unwrap Fresco ForwardingDrawable / FadeDrawable / ArrayDrawable / RoundedBitmapDrawable
        val clsName = drawable.javaClass.name
        if (!clsName.startsWith("android.graphics.drawable.")) {
            runCatching { XposedReflect.getObjectField(drawable, "mBitmap") as? Bitmap }
                .getOrNull()?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }?.let { return it }
            for (fname in listOf("mCurrentDelegate", "mDrawable", "mWrappedDrawable", "drawable")) {
                val child = runCatching { XposedReflect.getObjectField(drawable, fname) as? Drawable }.getOrNull()
                if (child != null && child !== drawable) {
                    findFirstBitmapFromDrawable(child, depth + 1)?.let { return it }
                }
            }
            val layers = runCatching { XposedReflect.getObjectField(drawable, "mLayers") as? Array<*> }.getOrNull()
            if (layers != null) {
                for (i in layers.indices.reversed()) {
                    val layer = layers[i] as? Drawable ?: continue
                    if (layer !== drawable) {
                        findFirstBitmapFromDrawable(layer, depth + 1)?.let { return it }
                    }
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
            if (isNearlyUniformBlack(captured)) null else compressBitmapToJpeg(captured)
        } finally {
            if (!captured.isRecycled) captured.recycle()
        }
    }

    private fun isNearlyUniformBlack(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return true
        var sw: Bitmap? = null
        val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
            sw = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
            sw ?: return false
        } else {
            bitmap
        }
        return try {
            val w = readable.width
            val h = readable.height
            val cols = min(8, w)
            val rows = min(8, h)
            val samples = IntArray(cols * rows)
            var idx = 0
            for (r in 0 until rows) {
                val y = ((r + 0.5f) * h / rows).toInt().coerceIn(0, h - 1)
                for (c in 0 until cols) {
                    val x = ((c + 0.5f) * w / cols).toInt().coerceIn(0, w - 1)
                    samples[idx++] = readable.getPixel(x, y)
                }
            }
            isNearlyUniformBlackPixels(samples)
        } catch (_: Throwable) {
            false
        } finally {
            if (sw != null && !sw.isRecycled) sw.recycle()
        }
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

    private fun compressBitmapToJpeg(bmp: Bitmap): ByteArray? {
        var sw: Bitmap? = null
        return runCatching {
            val target = if (bmp.config == Bitmap.Config.HARDWARE) {
                val copied = bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return@runCatching null
                sw = copied
                copied
            } else {
                bmp
            }
            val out = ByteArrayOutputStream()
            val ok = target.compress(Bitmap.CompressFormat.JPEG, 95, out)
            if (ok) out.toByteArray() else null
        }.getOrNull().also {
            val copied = sw
            if (copied != null && !copied.isRecycled) copied.recycle()
        }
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
        val sparse = runCatching {
            XposedReflect.getObjectField(view, "mKeyedTags") as? SparseArray<*>
        }.getOrNull() ?: return emptyList()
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
        val discoveredDouyinVids: MutableSet<String>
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
        if (clsName.startsWith("java.lang.") ||
            clsName.startsWith("android.graphics.") ||
            clsName.startsWith("android.content.") ||
            (depth > 0 && clsName.startsWith("android.view."))
        ) {
            return
        }

        // Special-case Douyin VideoInfo / VideoModel / VideoUrlModel / Video / CommentImageStruct / ImageUrlStruct
        if (sink.pkg == PKG_DOUYIN || sink.pkg == PKG_DOUYIN_LITE) {
            if (clsName.endsWith("CommentImageStruct")) {
                val liveVid = runCatching { XposedReflect.getObjectField(obj, "g") }.getOrNull()
                if (liveVid != null) {
                    recordDouyinCommentImageStruct(obj, liveVid)
                    val vids = LinkedHashSet<String>(4)
                    val playable = ArrayList<Pair<String, CodecHint>>(6)
                    extractFromDouyinCommentLiveVideoStruct(liveVid, vids, playable)
                    sink.discoveredDouyinVids.addAll(vids)
                    for ((u, h) in playable) {
                        sink.foundUrls += CandidateUrl(u, h, priority = 90)
                    }
                }
                return
            } else if (clsName.endsWith("CommentImageLiveVideoStruct")) {
                val vids = LinkedHashSet<String>(4)
                val playable = ArrayList<Pair<String, CodecHint>>(6)
                extractFromDouyinCommentLiveVideoStruct(obj, vids, playable)
                sink.discoveredDouyinVids.addAll(vids)
                for ((u, h) in playable) {
                    sink.foundUrls += CandidateUrl(u, h, priority = 90)
                }
                return
            } else if (clsName.endsWith("ImageUrlStruct")) {
                val vidObj = runCatching { XposedReflect.getObjectField(obj, "video") }.getOrNull()
                if (vidObj != null) {
                    recordDouyinImageUrlStruct(obj, vidObj)
                    val vids = LinkedHashSet<String>(4)
                    val playable = ArrayList<Pair<String, CodecHint>>(6)
                    extractFromDouyinVideoObject(vidObj, vids, playable)
                    sink.discoveredDouyinVids.addAll(vids)
                    for ((u, h) in playable) {
                        sink.foundUrls += CandidateUrl(u, h, priority = 80)
                    }
                }
                return
            } else if (clsName.endsWith("VideoModel") || clsName.endsWith("BareVideoModel")) {
                extractUrlsFromTTVideoModel(obj)
            } else if (clsName.endsWith("VideoInfo")) {
                recordDouyinVideoInfoObject(obj)
            } else if (clsName.endsWith("VideoUrlModel") || clsName.endsWith("SimVideoUrlModel")) {
                recordDouyinUrlModelOnce(obj)
                val vids = LinkedHashSet<String>(4)
                val playable = ArrayList<Pair<String, CodecHint>>(6)
                val bitRates = runCatching { XposedReflect.getObjectField(obj, "bitRate") as? Collection<*> }.getOrNull()
                bitRates?.forEach { if (it != null) extractFromDouyinBitRateObject(it, vids, playable) }
                val uri = runCatching { XposedReflect.getObjectField(obj, "uri") as? String }.getOrNull().orEmpty()
                val uk = runCatching { XposedReflect.getObjectField(obj, "urlKey") as? String }.getOrNull().orEmpty()
                extractDouyinVideoId(uri)?.let { vids += it }
                extractDouyinVideoId(uk)?.let { vids += it }
                sink.discoveredDouyinVids.addAll(vids)
                for ((u, h) in playable) {
                    sink.foundUrls += CandidateUrl(u, h, priority = 50)
                }
                return
            } else if (clsName == "com.ss.android.ugc.aweme.feed.model.Video") {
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
                return
            } else if (clsName.endsWith("TTVideoEngine")) {
                runCatching { XposedReflect.callMethod(obj, "getIVideoModel") }.getOrNull()?.let {
                    extractUrlsFromTTVideoModel(it)
                }
                runCatching { XposedReflect.callMethod(obj, "getStrategySource") }.getOrNull()?.let {
                    extractUrlsFromStrategySource(it)
                }
            }
        }

        // Detect Douyin BitRate objects (`isBytevc1 == 2` means ByteVC2 -> skip its URLs!)
        if ((sink.pkg == PKG_DOUYIN || sink.pkg == PKG_DOUYIN_LITE) &&
            clsName.contains("BitRate", ignoreCase = true)
        ) {
            val isBytevc1 = runCatching {
                (XposedReflect.getObjectField(obj, "isBytevc1") as? Number)?.toInt()
            }.getOrNull()
            if (isBytevc1 == 2) {
                return
            }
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
                sink.wechatImagePaths += trimmed
            }
            return
        }

        if (sink.pkg == PKG_DOUYIN || sink.pkg == PKG_DOUYIN_LITE) {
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

    internal fun extractDouyinCoverTokens(raw: String): Set<String> {
        if (raw.length < 12) return emptySet()
        val trimmed = raw.trim()
        val noQuery = trimmed.substringBefore('?').substringBefore('#').substringBefore('~')
        val lastSeg = noQuery.substringAfterLast('/')
        val stem = lastSeg.substringBefore('.')
        if (stem.length < 12) return emptySet()
        val lower = stem.lowercase(Locale.ROOT)
        if (lower.startsWith("http") || lower == "image" || lower == "default") return emptySet()
        return setOf(stem)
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
        extractDouyinVideoId(url)?.let { tokens += it }
        return tokens
    }
}
