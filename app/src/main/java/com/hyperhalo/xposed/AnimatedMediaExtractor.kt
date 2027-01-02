package com.hyperhalo.xposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.View
import android.widget.ImageView
import com.hyperhalo.BuildConfig
import com.hyperhalo.core.AnimatedMediaConverter
import com.hyperhalo.core.ImageDeduplicator
import io.github.libxposed.api.XposedInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.Reference
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Extracts animated media from common Android image frameworks (Glide, Fresco/Drawee used by
 * Douyin, QQ URLDrawable/GifDrawable/Libra, Android AnimatedImageDrawable) using a two-tier
 * pipeline:
 * - Tier 1 (Lossless Raw GIF): returns raw GIF87a/GIF89a bytes directly from disk/memory.
 * - Tier 2 (GIF89a Frame Encoding): renders live animated drawable frames (e.g. Fresco
 *   AnimatedDrawable2 AnimationBackend) or decodes animated HEIF sequence (`ftypmsf1` + `moov`)
 *   / animated WebP containers into real GIF89a bytes via [Gif89Encoder.encodeBitmaps].
 */
object AnimatedMediaExtractor {

    data class ExtractedMedia(
        val ext: String,
        val bytes: ByteArray
    )

    data class ExtractionResult(
        val media: ExtractedMedia?,
        val diagnostic: String
    )

    private data class CachedRoots(
        val timestampMs: Long,
        val roots: List<File>
    )

    internal data class DiskContainerHit(
        val format: String,
        val file: File?,
        val bytes: ByteArray?,
        val source: String
    )

    private const val TAG = "HyperHalo.Extractor"
    private const val PKG_DOUYIN = "com.ss.android.ugc.aweme"
    private const val PKG_DOUYIN_LITE = "com.ss.android.ugc.aweme.lite"
    private const val PKG_XIAOHONGSHU = "com.xingin.xhs"
    private const val PKG_COOLAPK = "com.coolapk.market"
    private const val PKG_QQ = "com.tencent.mobileqq"
    private const val PKG_TIM = "com.tencent.tim"
    private const val PKG_WECHAT = "com.tencent.mm"

    private fun isQqFamilyPackage(pkgName: String): Boolean =
        pkgName == PKG_QQ
    internal class ByteBoundedLruCache<K>(
        private val maxEntries: Int,
        private val maxTotalBytes: Int
    ) {
        private val map = LinkedHashMap<K, ByteArray>(maxEntries + 4, 0.75f, true)
        var totalBytes: Int = 0
            private set

        val size: Int
            get() = map.size

        operator fun get(key: K): ByteArray? = map[key]

        fun containsKey(key: K): Boolean = map.containsKey(key)

        operator fun set(key: K, value: ByteArray) {
            if (value.size > maxTotalBytes) return
            val prev = map.put(key, value)
            if (prev != null) {
                totalBytes -= prev.size
            }
            totalBytes += value.size
            evictIfNeeded()
        }

        fun remove(key: K): ByteArray? {
            val removed = map.remove(key)
            if (removed != null) {
                totalBytes -= removed.size
            }
            return removed
        }

        private fun evictIfNeeded() {
            val iter = map.entries.iterator()
            while (iter.hasNext() && (map.size > maxEntries || totalBytes > maxTotalBytes)) {
                val eldest = iter.next()
                totalBytes -= eldest.value.size
                iter.remove()
            }
        }
    }

    internal class WeakIdentityByteCache<K : Any>(
        private val maxEntries: Int,
        private val maxTotalBytes: Int
    ) {
        private class KeyRef<K : Any>(referent: K) : java.lang.ref.WeakReference<K>(referent) {
            val identityHash: Int = System.identityHashCode(referent)

            override fun hashCode(): Int = identityHash

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is KeyRef<*>) return false
                val a = get() ?: return false
                val b = other.get() ?: return false
                return a === b
            }
        }

        private val map = LinkedHashMap<KeyRef<K>, ByteArray>(maxEntries + 4, 0.75f, true)
        var totalBytes: Int = 0
            private set

        @Synchronized
        fun size(): Int {
            pruneCollected()
            return map.size
        }

        @Synchronized
        operator fun get(key: K): ByteArray? {
            pruneCollected()
            return map[KeyRef(key)]
        }

        @Synchronized
        operator fun contains(key: K): Boolean {
            pruneCollected()
            return map.containsKey(KeyRef(key))
        }

        @Synchronized
        operator fun set(key: K, value: ByteArray) {
            if (value.size > maxTotalBytes) return
            pruneCollected()
            val ref = KeyRef(key)
            val prev = map.put(ref, value)
            if (prev != null) {
                totalBytes -= prev.size
            }
            totalBytes += value.size
            evictIfNeeded()
        }

        @Synchronized
        fun remove(key: K): ByteArray? {
            pruneCollected()
            val removed = map.remove(KeyRef(key))
            if (removed != null) {
                totalBytes -= removed.size
            }
            return removed
        }

        private fun pruneCollected() {
            val iter = map.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.get() == null) {
                    totalBytes -= entry.value.size
                    iter.remove()
                }
            }
        }

        private fun evictIfNeeded() {
            val iter = map.entries.iterator()
            while (iter.hasNext() && (map.size > maxEntries || totalBytes > maxTotalBytes)) {
                val eldest = iter.next()
                totalBytes -= eldest.value.size
                iter.remove()
            }
        }
    }

    private data class ImageDecoderSourceFields(
        val fileFields: List<java.lang.reflect.Field>,
        val bufferFields: List<java.lang.reflect.Field>,
        val byteArrayFields: List<java.lang.reflect.Field> = emptyList()
    )

    private const val MAX_MEDIA_BYTES = 20L * 1024L * 1024L
    private const val MAX_STATIC_ORIGINAL_BYTES = 20L * 1024L * 1024L
    private const val MIN_STATIC_ORIGINAL_BYTES = 1024L
    private const val MIN_STATIC_LONG_SIDE = 240
    private const val MIN_STATIC_SHORT_SIDE = 80
    private const val MAX_CACHED_BYTES = 10 * 1024 * 1024
    private const val DRAWABLE_BYTE_CACHE_MAX_ENTRIES = 10
    private const val DRAWABLE_BYTE_CACHE_TOTAL_BYTES = 16 * 1024 * 1024
    private const val WECHAT_SINGLE_CACHE_TOTAL_BYTES = 4 * 1024 * 1024
    private const val CACHE_ROOT_EMPTY_RETRY_MS = 30_000L
    private const val CLASS_CACHE_MAX = 512
    private const val SCAN_VISITED_LIMIT = 450
    private const val MAX_ENCODE_FRAMES = 24
    private const val MAX_ENCODE_SIDE = 300
    private const val MAX_DECODE_SIDE = 512
    private const val DEFAULT_FRAME_DELAY_MS = 80
    private const val WECHAT_CACHE_MAX = 12
    private const val TINY_ICON_MAX_SIDE_PX = 200
    private const val LARGE_VIEW_MIN_SIDE_PX = 300

    private val frescoRootsCache = ConcurrentHashMap<String, CachedRoots>()
    private val imageDecoderSourceFieldCache = ConcurrentHashMap<Class<*>, ImageDecoderSourceFields>()
    private val warmRootsStarted = AtomicBoolean(false)
    private val runtimeHooksInstalled = AtomicBoolean(false)
    private val imageDecoderHookInstalled = AtomicBoolean(false)
    private val classCacheLock = Any()
    private val animatedViewClassCache = WeakHashMap<Class<*>, Boolean>()
    private val animatedDrawableClassCache = WeakHashMap<Class<*>, Boolean>()
    private val loadingOrPlaceholderClassCache = WeakHashMap<Class<*>, Boolean>()
    private val drawableSourceFiles: MutableMap<Any, File> =
        Collections.synchronizedMap(WeakHashMap<Any, File>())
    private val drawableSourceBytes = WeakIdentityByteCache<Any>(
        maxEntries = DRAWABLE_BYTE_CACHE_MAX_ENTRIES,
        maxTotalBytes = DRAWABLE_BYTE_CACHE_TOTAL_BYTES
    )
    private val encodedDrawableGifCache = WeakIdentityByteCache<Drawable>(
        maxEntries = DRAWABLE_BYTE_CACHE_MAX_ENTRIES,
        maxTotalBytes = DRAWABLE_BYTE_CACHE_TOTAL_BYTES
    )
    private val wechatDrawableBytes = WeakIdentityByteCache<Any>(
        maxEntries = WECHAT_CACHE_MAX,
        maxTotalBytes = WECHAT_SINGLE_CACHE_TOTAL_BYTES
    )
    private val wechatDrawablePaths: MutableMap<Any, String> =
        Collections.synchronizedMap(WeakHashMap<Any, String>())
    private val wechatViewBytes = WeakIdentityByteCache<View>(
        maxEntries = WECHAT_CACHE_MAX,
        maxTotalBytes = WECHAT_SINGLE_CACHE_TOTAL_BYTES
    )
    private val wechatViewFiles: MutableMap<View, File> =
        Collections.synchronizedMap(WeakHashMap<View, File>())
    private val wechatCacheKeyLock = Any()
    private val wechatCacheKeyBytes = ByteBoundedLruCache<String>(WECHAT_CACHE_MAX, WECHAT_SINGLE_CACHE_TOTAL_BYTES)
    private val wechatHandleBytesLock = Any()
    private val wechatHandleBytes = ByteBoundedLruCache<Long>(WECHAT_CACHE_MAX, WECHAT_SINGLE_CACHE_TOTAL_BYTES)
    private val wechatHandleFiles = object : LinkedHashMap<Long, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>?): Boolean {
            return size > WECHAT_CACHE_MAX
        }
    }
    private val wechatDecFileBytes = ByteBoundedLruCache<String>(WECHAT_CACHE_MAX, WECHAT_SINGLE_CACHE_TOTAL_BYTES)
    @Volatile
    private var xposedRef: XposedInterface? = null
    private val hookedWeChatClassesLock = Any()
    private val hookedWeChatClasses: MutableSet<Class<*>> =
        Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val hookedWeChatLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())

    private fun shouldHookClassOnce(cls: Class<*>): Boolean =
        synchronized(hookedWeChatClassesLock) { hookedWeChatClasses.add(cls) }

    private fun installWeChatHooksForClassLoader(
        xposed: XposedInterface,
        classLoader: ClassLoader,
        stage: String
    ) {
        val alreadyFullyHooked = synchronized(hookedWeChatClassesLock) { classLoader in hookedWeChatLoaders }
        if (alreadyFullyHooked) return
        val wcK = hookWeChatAnimatedDrawableConstructors(xposed, classLoader, "com.tencent.mm.plugin.gif.k")
        val wcU = hookWeChatAnimatedDrawableConstructors(xposed, classLoader, "com.tencent.mm.plugin.gif.u")
        val wcD = hookWeChatGifFactory(xposed, classLoader)
        val wcJni = hookWeChatGifJni(xposed, classLoader)
        val wcView = hookWeChatAnimateView(xposed, classLoader)
        // Only mark the ClassLoader as fully hooked once all core classes are resolved so
        // cold-start attempts before WeChat Tinker mounts patched DEXes can retry on onCreate.
        if (wcK && wcU && wcD && wcJni && wcView) {
            synchronized(hookedWeChatClassesLock) { hookedWeChatLoaders.add(classLoader) }
        }
        XposedReflect.logInfo(
            xposed,
            TAG,
            "wechat hooks [$stage] cl=${classLoader.javaClass.simpleName} (wcK=$wcK, wcU=$wcU, wcD=$wcD, wcJni=$wcJni, wcView=$wcView)"
        )
    }

    /**
     * Installs lightweight, fail-safe runtime hooks inside QQ and WeChat during startup.
     * Intentionally avoids installing a global FileInputStream(File) hook to eliminate
     * permanent I/O interception overhead and third-party risk-control exposure.
     */
    fun installRuntimeHooks(xposed: XposedInterface, pkgName: String, classLoader: ClassLoader?) {
        xposedRef = xposed
        val imgDecHooked = installImageDecoderHook(xposed)
        if (!runtimeHooksInstalled.compareAndSet(false, true)) return

        val libraHooked = false

        var appOnCreateHooked = false
        if (pkgName == PKG_WECHAT) {
            if (classLoader != null) {
                installWeChatHooksForClassLoader(xposed, classLoader, "init")
            }
            appOnCreateHooked = runCatching {
                val appOnCreate = android.app.Application::class.java.getDeclaredMethod("onCreate")
                xposed.hook(appOnCreate).intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val app = chain.thisObject as? android.app.Application
                        val appCl = app?.classLoader
                        val ctxCl = Thread.currentThread().contextClassLoader
                        if (appCl != null) {
                            installWeChatHooksForClassLoader(xposed, appCl, "app-onCreate")
                        }
                        if (ctxCl != null && ctxCl !== appCl) {
                            installWeChatHooksForClassLoader(xposed, ctxCl, "app-onCreate-ctx")
                        }
                    }
                    res
                }
                true
            }.getOrDefault(false)
        }

        XposedReflect.logInfo(
            xposed,
            TAG,
            "runtime hooks in $pkgName (imgDec=$imgDecHooked, libra=$libraHooked, wechatAppHook=$appOnCreateHooked)"
        )
    }

    private fun installImageDecoderHook(xposed: XposedInterface): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        if (!imageDecoderHookInstalled.compareAndSet(false, true)) return true
        var hookedAny = false
        val overloads = listOf(
            arrayOf<Class<*>>(ImageDecoder.Source::class.java),
            arrayOf<Class<*>>(ImageDecoder.Source::class.java, ImageDecoder.OnHeaderDecodedListener::class.java)
        )
        for (paramTypes in overloads) {
            runCatching {
                val method = ImageDecoder::class.java.getDeclaredMethod("decodeDrawable", *paramTypes)
                xposed.hook(method).intercept { chain ->
                    val res = chain.proceed()
                    if (res is AnimatedImageDrawable) {
                        runCatching {
                            val source = chain.getArg(0) ?: return@runCatching
                            recordAnimatedImageDecoderSource(res, source)
                        }
                    } else if (res is Drawable) {
                        runCatching {
                            val source = chain.getArg(0) ?: return@runCatching
                            recordStaticImageDecoderFile(res, source)
                        }
                    }
                    res
                }
                hookedAny = true
            }
        }
        return hookedAny
    }

    private fun getImageDecoderSourceFields(sourceClass: Class<*>): ImageDecoderSourceFields {
        imageDecoderSourceFieldCache[sourceClass]?.let { return it }
        val fileFields = ArrayList<java.lang.reflect.Field>(2)
        val bufferFields = ArrayList<java.lang.reflect.Field>(2)
        val byteArrayFields = ArrayList<java.lang.reflect.Field>(2)
        var cur: Class<*>? = sourceClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 4) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val fType = field.type
                when {
                    File::class.java.isAssignableFrom(fType) -> {
                        runCatching { field.isAccessible = true }
                        if (field.name == "mFile") fileFields.add(0, field) else fileFields.add(field)
                    }
                    ByteBuffer::class.java.isAssignableFrom(fType) -> {
                        runCatching { field.isAccessible = true }
                        if (field.name == "mBuffer") bufferFields.add(0, field) else bufferFields.add(field)
                    }
                    fType == ByteArray::class.java -> {
                        runCatching { field.isAccessible = true }
                        if (field.name == "mData") byteArrayFields.add(0, field) else byteArrayFields.add(field)
                    }
                }
            }
            cur = cur.superclass
            steps++
        }
        val cached = ImageDecoderSourceFields(fileFields, bufferFields, byteArrayFields)
        if (imageDecoderSourceFieldCache.size < 64) {
            imageDecoderSourceFieldCache[sourceClass] = cached
        }
        return cached
    }

    private fun recordAnimatedImageDecoderSource(drawable: AnimatedImageDrawable, source: Any) {
        val cachedFields = getImageDecoderSourceFields(source.javaClass)
        for (field in cachedFields.fileFields) {
            val value = runCatching { field.get(source) as? File }.getOrNull() ?: continue
            drawableSourceFiles[drawable] = value
            return
        }
        for (field in cachedFields.bufferFields) {
            val buf = runCatching { field.get(source) as? ByteBuffer }.getOrNull() ?: continue
            val dup = buf.asReadOnlyBuffer()
            dup.rewind()
            val remaining = dup.remaining()
            if (remaining in 16..MAX_CACHED_BYTES) {
                val bytes = ByteArray(remaining)
                dup.get(bytes)
                drawableSourceBytes[drawable] = bytes
                return
            }
        }
        for (field in cachedFields.byteArrayFields) {
            val arr = runCatching { field.get(source) as? ByteArray }.getOrNull() ?: continue
            if (arr.size in 16..MAX_CACHED_BYTES) {
                drawableSourceBytes[drawable] = arr.copyOf()
                return
            }
        }
    }

    private fun recordStaticImageDecoderFile(drawable: Drawable, source: Any) {
        val cachedFields = getImageDecoderSourceFields(source.javaClass)
        for (field in cachedFields.fileFields) {
            val value = runCatching { field.get(source) as? File }.getOrNull() ?: continue
            // Defer File.isFile()/length() stat() checks until capture time to keep decode hot-path zero-I/O.
            drawableSourceFiles[drawable] = value
            return
        }
    }

    /**
     * Detects VVC/H.266 still images (`ftypvvic` / `vvi1` / `vvc1` / `vvs1`) served by Douyin's
     * Fresco CDN. Android's `BitmapFactory` / `ImageDecoder` cannot decode `ftypvvic` from raw
     * disk bytes, so callers must reject the raw cache file and fall back to the decoded `Bitmap`.
     */
    internal fun isUnsupportedVvcStillImage(bytes: ByteArray): Boolean {
        if (bytes.size < 16 || !matchesAscii4(bytes, 4, 'f', 't', 'y', 'p')) return false
        val boxSize = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val ftypEnd = if (boxSize in 16..128) min(boxSize, bytes.size) else min(bytes.size, 64)
        fun isVvcBrand(offset: Int): Boolean {
            if (offset + 4 > ftypEnd) return false
            return matchesAscii4(bytes, offset, 'v', 'v', 'i', 'c') ||
                matchesAscii4(bytes, offset, 'v', 'v', 'i', '1') ||
                matchesAscii4(bytes, offset, 'v', 'v', 'c', '1') ||
                matchesAscii4(bytes, offset, 'v', 'v', 's', '1')
        }
        if (isVvcBrand(8)) return true
        var off = 16
        while (off + 4 <= ftypEnd) {
            if (isVvcBrand(off)) return true
            off += 4
        }
        return false
    }

    internal fun detectStaticOriginalImageExt(bytes: ByteArray): String? {
        if (bytes.size < 12) return null
        // Reject GIF and other animated containers immediately.
        if (bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte()
        ) {
            return null
        }
        // Reject VVC/H.266 still images (ftypvvic) which Android cannot natively decode from disk.
        if (isUnsupportedVvcStillImage(bytes)) return null
        // JPEG
        if (bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }
        // Static PNG (reject APNG with acTL before IDAT)
        if (isPngSignature(bytes)) {
            return if (detectContainerFormat(bytes) == "apng") null else "png"
        }
        // Static WebP (reject ANIM / VP8X animation flag / ANMF)
        if (bytes.size >= 16 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) {
            if (detectContainerFormat(bytes) == "webp") return null
            if (containsAscii(bytes, min(bytes.size, 512), "ANMF")) return null
            return "webp"
        }
        // Static HEIF / HEIC (reject animated msf1/avis sequences & VVC still images)
        if (bytes.size >= 16 &&
            bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
        ) {
            if (detectContainerFormat(bytes) == "heif-seq") return null
            if (matchesAscii4(bytes, 8, 'h', 'e', 'i', 'c') ||
                matchesAscii4(bytes, 8, 'h', 'e', 'i', 'x') ||
                matchesAscii4(bytes, 8, 'm', 'i', 'f', '1')
            ) {
                return "heic"
            }
        }
        return null
    }

    internal fun shouldAcceptStaticFileForDisplayedBitmap(
        displayedW: Int,
        displayedH: Int,
        displayedDHash: Long?,
        candidateW: Int,
        candidateH: Int,
        candidateDHash: Long?
    ): Boolean {
        if (displayedW < 48 || displayedH < 48 || displayedDHash == null || displayedDHash == 0L) {
            return true
        }
        return ImageDeduplicator.isVisuallyConsistentImageUpgrade(
            existingW = displayedW,
            existingH = displayedH,
            existingDHash = displayedDHash,
            candidateW = candidateW,
            candidateH = candidateH,
            candidateDHash = candidateDHash
        )
    }

    fun extractOriginalStaticImageFromView(
        view: View,
        isCancelled: () -> Boolean = { false },
        allowNetworkUpgrade: Boolean = false
    ): ExtractedMedia? {
        if (isCancelled()) return null
        val ownKeyedTags = collectKeyedTags(view)
        val controllerPair = findControllerInfo(view, ownKeyedTags)
        val isFresco = controllerPair.controllers.isNotEmpty() || controllerPair.holders.isNotEmpty()
        val viewDrawables = collectUnwrappedDrawables((view as? ImageView)?.drawable, isFrescoHierarchy = isFresco)
        val drawables = LinkedHashSet<Drawable>(8)
        for (ctrl in controllerPair.controllers) {
            collectControllerDrawables(ctrl).forEach { extra ->
                drawables.addAll(collectUnwrappedDrawables(extra, isFrescoHierarchy = true))
            }
        }
        drawables.addAll(viewDrawables)

        // Compute displayed bitmap visual anchor (preferring the actual visible ImageView drawable)
        // so stale recycled drawableSourceFiles / Fresco .cnt / File fields from another slide are rejected!
        val displayedBmp = viewDrawables
            .mapNotNull { (it as? BitmapDrawable)?.bitmap?.takeIf { b -> !b.isRecycled && b.width > 0 && b.height > 0 } }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: drawables
                .mapNotNull { (it as? BitmapDrawable)?.bitmap?.takeIf { b -> !b.isRecycled && b.width > 0 && b.height > 0 } }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
        val displayedW = displayedBmp?.width ?: 0
        val displayedH = displayedBmp?.height ?: 0
        var displayedDHashComputed = false
        var displayedDHashCache: Long? = null
        fun resolveDisplayedDHash(): Long? {
            if (!displayedDHashComputed) {
                displayedDHashComputed = true
                displayedDHashCache = if (displayedBmp != null && displayedW >= 48 && displayedH >= 48) {
                    ImageDeduplicator.computeDHash(displayedBmp)
                } else {
                    null
                }
            }
            return displayedDHashCache
        }
        fun isFileConsistentWithDisplayed(file: File, candW: Int, candH: Int): Boolean {
            val dHash = resolveDisplayedDHash() ?: return true
            if (dHash == 0L) return true
            val candDHash = ImageDeduplicator.computeDHash(file)
            return shouldAcceptStaticFileForDisplayedBitmap(
                displayedW = displayedW,
                displayedH = displayedH,
                displayedDHash = dHash,
                candidateW = candW,
                candidateH = candH,
                candidateDHash = candDHash
            )
        }

        // 0. Universal original-image upgrade BEFORE cached thumbnail drawableSourceFiles so
        // feed/comment thumbnails (CoolApk/Weibo/XHS/Bilibili/Zhihu/Douyin/X) upgrade cleanly to full-res originals.
        val hostPkg = view.context?.applicationContext?.packageName?.takeIf { it.isNotBlank() }
            ?: view.context?.packageName.orEmpty()
        if (!isQqFamilyPackage(hostPkg)) {
            extractUpgradedOriginalStaticFromView(
                view = view,
                controllers = controllerPair.controllers,
                drawables = drawables,
                ownKeyedTags = ownKeyedTags,
                hostPkg = hostPkg,
                isCancelled = isCancelled,
                allowNetworkUpgrade = allowNetworkUpgrade
            )?.let { return it }
        }

        // 1. Direct ImageDecoder source file on drawables (verified against displayed bitmap to block recycle bleed)
        for (d in drawables) {
            if (isCancelled()) return null
            drawableSourceFiles[d]?.let { file ->
                inspectStaticOriginalFile(file, ::isFileConsistentWithDisplayed)?.let { return it }
            }
        }

        // 2. Fresco DraweeController -> ImageRequest -> source file / file URI / disk cache (incl. R8 v2.ols100.1 .cnt)
        val frescoRoots = if (isFresco) findFrescoCacheRoots(view.context) else emptyList()
        for (ctrl in controllerPair.controllers) {
            if (isCancelled()) return null
            extractStaticFromFrescoController(
                cl = view.javaClass.classLoader,
                controller = ctrl,
                frescoRoots = frescoRoots,
                visualValidator = ::isFileConsistentWithDisplayed
            )?.let { return it }
        }

        // 3. Fast bounded object scan (depth <= 2) on view & drawables for local File / file:// Uri
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        for (d in drawables) {
            if (isCancelled()) return null
            scanObjectForStaticFile(d, depth = 0, visited = visited, visualValidator = ::isFileConsistentWithDisplayed)?.let { return it }
        }
        if (!isCancelled()) {
            scanObjectForStaticFile(view, depth = 0, visited = visited, visualValidator = ::isFileConsistentWithDisplayed)?.let { return it }
        }

        // 4. High-res in-memory Bitmap fallback (also covers Douyin ftypvvic slides whose disk bytes are un-decodable)
        if (!isCancelled()) {
            val bestBmp = displayedBmp
            if (bestBmp != null) {
                val w = bestBmp.width
                val h = bestBmp.height
                val sharperThanView = max(w, h) >= max(view.width, view.height) && max(view.width, view.height) > 0
                val minLong = when {
                    isFresco -> 320
                    sharperThanView -> 480
                    else -> 900
                }
                val minPixels = when {
                    isFresco -> 100_000L
                    sharperThanView -> 160_000L
                    else -> 480_000L
                }
                if (max(w, h) >= minLong && w.toLong() * h.toLong() >= minPixels) {
                    val (outW, outH) = computeCaptureTargetSize(w, h)
                    val safeBmp = runCatching {
                        val sw = if (bestBmp.config == Bitmap.Config.HARDWARE) {
                            bestBmp.copy(Bitmap.Config.ARGB_8888, false) ?: return@runCatching null
                        } else {
                            bestBmp
                        }
                        val scaled = if (outW != sw.width || outH != sw.height) {
                            Bitmap.createScaledBitmap(sw, outW, outH, true).also {
                                if (sw !== bestBmp && it !== sw && !sw.isRecycled) sw.recycle()
                            }
                        } else {
                            sw
                        }
                        val baos = ByteArrayOutputStream()
                        val ok = scaled.compress(Bitmap.CompressFormat.JPEG, 96, baos)
                        if (scaled !== bestBmp && !scaled.isRecycled) scaled.recycle()
                        if (ok) baos.toByteArray() else null
                    }.getOrNull()
                    if (safeBmp != null && safeBmp.size >= MIN_STATIC_ORIGINAL_BYTES) {
                        return ExtractedMedia("jpg", safeBmp)
                    }
                }
            }
        }
        return null
    }

    private fun inspectStaticOriginalFile(
        file: File?,
        visualValidator: ((File, Int, Int) -> Boolean)? = null
    ): ExtractedMedia? {
        if (file == null || !file.isFile) return null
        if (isLikelyLoadingOrPlaceholderSource(file.path)) return null
        val len = file.length()
        if (len !in MIN_STATIC_ORIGINAL_BYTES..MAX_STATIC_ORIGINAL_BYTES) return null
        return runCatching {
            val header = file.inputStream().use { input ->
                val buf = ByteArray(512)
                val n = input.read(buf)
                if (n <= 0) ByteArray(0) else buf.copyOf(n)
            }
            if (isUnsupportedVvcStillImage(header)) return@runCatching null
            val ext = detectStaticOriginalImageExt(header) ?: return@runCatching null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            val maxSide = max(opts.outWidth, opts.outHeight)
            val minSide = min(opts.outWidth, opts.outHeight)
            if (maxSide < MIN_STATIC_LONG_SIDE || minSide < MIN_STATIC_SHORT_SIDE) return@runCatching null
            if (visualValidator != null && !visualValidator(file, opts.outWidth, opts.outHeight)) {
                return@runCatching null
            }
            val bytes = file.readBytes()
            if (bytes.size.toLong() !in MIN_STATIC_ORIGINAL_BYTES..MAX_STATIC_ORIGINAL_BYTES) return@runCatching null
            ExtractedMedia(ext, bytes)
        }.getOrNull()
    }

    private fun extractStaticFromFrescoController(
        cl: ClassLoader?,
        controller: Any,
        frescoRoots: List<File> = emptyList(),
        visualValidator: ((File, Int, Int) -> Boolean)? = null
    ): ExtractedMedia? {
        val imageRequests = ArrayList<Any>(4)
        runCatching { XposedReflect.callMethod(controller, "getImageRequest") }.getOrNull()?.let { imageRequests += it }
        for (fname in listOf("mImageRequest", "y", "v", "n")) {
            val v = runCatching { XposedReflect.getObjectField(controller, fname) }.getOrNull() ?: continue
            if (v.javaClass.name.endsWith("ImageRequest") && v !in imageRequests) {
                imageRequests += v
            }
        }
        // R8-safe type-based scan for ImageRequest / first-available ImageRequest[] on obfuscated controllers
        if (imageRequests.isEmpty()) {
            var cur: Class<*>? = controller.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && steps < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers)) continue
                    val tName = field.type.name
                    if (tName.endsWith("ImageRequest")) {
                        val v = runCatching { field.isAccessible = true; field.get(controller) }.getOrNull()
                        if (v != null && v !in imageRequests) imageRequests += v
                    } else if (field.type.isArray && field.type.componentType?.name?.endsWith("ImageRequest") == true) {
                        val arr = runCatching { field.isAccessible = true; field.get(controller) as? Array<*> }.getOrNull()
                        arr?.forEach { item ->
                            if (item != null && item !in imageRequests) imageRequests += item
                        }
                    }
                }
                cur = cur.superclass
                steps++
            }
        }

        val candidateUrls = LinkedHashSet<String>(8)
        val candidateResourceIds = LinkedHashSet<String>(4)
        var directReqHit: ExtractedMedia? = null
        var directReqArea = 0L
        fun considerDirectHit(file: File?) {
            if (file == null || !file.isFile) return
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }
            val area = opts.outWidth.toLong() * opts.outHeight.toLong()
            if (area > directReqArea) {
                inspectStaticOriginalFile(file, visualValidator)?.let { media ->
                    directReqHit = media
                    directReqArea = area
                }
            }
        }
        for (req in imageRequests) {
            runCatching { XposedReflect.callMethod(req, "getSourceFile") as? File }
                .getOrNull()?.let { considerDirectHit(it) }
            runCatching { XposedReflect.getObjectField(req, "LJFF") as? File }
                .getOrNull()?.let { considerDirectHit(it) }
            val uris = ArrayList<Uri>(4)
            runCatching { XposedReflect.callMethod(req, "getSourceUri") as? Uri }
                .getOrNull()?.let { uris += it }
            for (uField in listOf("LIZIZ", "LIZJ")) {
                runCatching { XposedReflect.getObjectField(req, uField) as? Uri }
                    .getOrNull()?.let { if (it !in uris) uris += it }
            }
            runCatching { XposedReflect.getObjectField(req, "LIZLLL") as? List<*> }
                .getOrNull()?.forEach { item ->
                    when (item) {
                        is Uri -> if (item !in uris) uris += item
                        is String -> recordUrlOrResourceId(item, candidateUrls, candidateResourceIds)
                    }
                }
            for (uri in uris) {
                if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                    considerDirectHit(File(uri.path!!))
                } else {
                    recordUrlOrResourceId(uri.toString(), candidateUrls, candidateResourceIds)
                }
            }
            if (cl != null) {
                queryFrescoDiskCacheForStaticFile(cl, req)?.let { considerDirectHit(it) }
            }
        }

        // Also scan CacheKey fields directly on controller (R8-safe)
        var cur: Class<*>? = controller.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 4) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                if (field.type.name.contains("CacheKey")) {
                    val ck = runCatching { field.isAccessible = true; field.get(controller) }.getOrNull() ?: continue
                    runCatching { XposedReflect.callMethod(ck, "getUriString") as? String }
                        .getOrNull()?.let { recordUrlOrResourceId(it, candidateUrls, candidateResourceIds) }
                    runCatching { ck.toString() }
                        .getOrNull()?.let { recordUrlOrResourceId(it, candidateUrls, candidateResourceIds) }
                }
            }
            cur = cur.superclass
            steps++
        }

        // Direct Fresco v2.ols100.1/<hash%100>/<resId>.cnt disk lookup bypasses ResizeOptions RAM downscaling!
        // Probe upgraded original URLs (Weibo/CoolApk/XHS/Bilibili/Zhihu) ahead of thumbnail URLs.
        if (frescoRoots.isNotEmpty() && (candidateUrls.isNotEmpty() || candidateResourceIds.isNotEmpty())) {
            val allResIds = LinkedHashSet<String>(candidateResourceIds)
            val expandedUrls = LinkedHashSet<String>(candidateUrls.size * 2)
            for (url in candidateUrls) {
                upgradeThumbnailUrlToOriginal(url)?.let { expandedUrls += it }
            }
            for (url in candidateUrls) {
                expandedUrls += url
            }
            for (url in expandedUrls) {
                val baseVariants = if ('?' in url) listOf(url, url.substringBefore('?')) else listOf(url)
                for (variant in baseVariants) {
                    runCatching { frescoResourceId(variant) }.getOrNull()?.let { allResIds += it }
                }
            }
            var bestStatic: ExtractedMedia? = directReqHit
            var bestArea = directReqArea
            for (resId in allResIds) {
                val subdir = abs(resId.hashCode() % 100)
                val relPath = "v2.ols100.1/$subdir/$resId.cnt"
                for (root in frescoRoots) {
                    val candidate = File(root, relPath)
                    if (!candidate.isFile) continue
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    runCatching { BitmapFactory.decodeFile(candidate.absolutePath, opts) }
                    val area = opts.outWidth.toLong() * opts.outHeight.toLong()
                    if (area > bestArea) {
                        inspectStaticOriginalFile(candidate, visualValidator)?.let { media ->
                            bestStatic = media
                            bestArea = area
                        }
                    }
                }
            }
            if (bestStatic != null) return bestStatic
        }
        return directReqHit
    }

    private fun queryFrescoDiskCacheForStaticFile(cl: ClassLoader, imageRequest: Any): File? {
        return runCatching {
            val factoryClass = XposedReflect.findClass("com.facebook.imagepipeline.core.ImagePipelineFactory", cl)
            val factory = XposedReflect.callStaticMethod(factoryClass, "getInstance") ?: return null
            val keyFactoryClass = XposedReflect.findClass("com.facebook.imagepipeline.cache.DefaultCacheKeyFactory", cl)
            val keyFactory = XposedReflect.callStaticMethod(keyFactoryClass, "getInstance") ?: return null
            val cacheKey = XposedReflect.callMethod(keyFactory, "getEncodedCacheKey", imageRequest, null)
                ?: return null
            for (cacheMethod in listOf("getMainFileCache", "getSmallImageFileCache")) {
                val diskCache = runCatching { XposedReflect.callMethod(factory, cacheMethod) }.getOrNull() ?: continue
                val resource = runCatching { XposedReflect.callMethod(diskCache, "getResource", cacheKey) }.getOrNull()
                    ?: continue
                val file = runCatching { XposedReflect.callMethod(resource, "getFile") as? File }.getOrNull()
                if (file != null && file.isFile && file.length() in MIN_STATIC_ORIGINAL_BYTES..MAX_STATIC_ORIGINAL_BYTES) {
                    return file
                }
            }
            null
        }.getOrNull()
    }

    private fun scanObjectForStaticFile(
        rawObj: Any?,
        depth: Int,
        visited: MutableSet<Any>,
        visualValidator: ((File, Int, Int) -> Boolean)? = null
    ): ExtractedMedia? {
        if (rawObj == null || depth > 2 || visited.size >= 48) return null
        val obj = when (rawObj) {
            is Reference<*> -> rawObj.get() ?: return null
            is AtomicReference<*> -> rawObj.get() ?: return null
            is Lazy<*> -> if (rawObj.isInitialized()) runCatching { rawObj.value }.getOrNull() ?: return null else return null
            else -> rawObj
        }
        if (!visited.add(obj)) return null
        if (obj is File) return inspectStaticOriginalFile(obj, visualValidator)
        if (obj is Uri && obj.scheme == "file" && !obj.path.isNullOrBlank()) {
            return inspectStaticOriginalFile(File(obj.path!!), visualValidator)
        }
        if (depth > 0 && shouldSkipDrawableContainerScan(obj)) return null
        var cur: Class<*>? = obj.javaClass
        var steps = 0
        while (cur != null &&
            cur != Any::class.java &&
            !cur.name.startsWith("android.") &&
            !cur.name.startsWith("java.lang.") &&
            steps < 3
        ) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val v = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                when (v) {
                    is File -> inspectStaticOriginalFile(v, visualValidator)?.let { return it }
                    is Uri -> if (v.scheme == "file" && !v.path.isNullOrBlank()) {
                        inspectStaticOriginalFile(File(v.path!!), visualValidator)?.let { return it }
                    }
                    else -> if (depth < 2 && !shouldSkipDrawableContainerScan(v)) {
                        scanObjectForStaticFile(v, depth + 1, visited, visualValidator)?.let { return it }
                    }
                }
            }
            cur = cur.superclass
            steps++
        }
        return null
    }

    private fun recordWeChatCacheKeyBytes(key: String?, bytes: ByteArray) {
        if (key.isNullOrBlank() || bytes.size !in 16..MAX_CACHED_BYTES) return
        synchronized(wechatCacheKeyLock) {
            wechatCacheKeyBytes[key] = bytes
        }
    }

    private fun hookWeChatAnimatedDrawableConstructors(
        xposed: XposedInterface,
        classLoader: ClassLoader,
        className: String
    ): Boolean {
        val cls = runCatching { XposedReflect.findClass(className, classLoader) }.getOrNull() ?: return false
        if (!shouldHookClassOnce(cls)) return true
        var hookedAny = false
        for (ctor in cls.declaredConstructors) {
            if (ctor.isSynthetic) continue
            val pTypes = ctor.parameterTypes
            val hasBytes = pTypes.any { it == ByteArray::class.java }
            val hasString = pTypes.any { it == String::class.java }
            if (!hasBytes && !hasString) continue
            runCatching {
                xposed.hook(ctor).intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val self = chain.thisObject ?: res ?: return@runCatching
                        var bytesArg: ByteArray? = null
                        val stringArgs = ArrayList<String>(2)
                        for (arg in chain.args) {
                            when (arg) {
                                is ByteArray -> if (arg.size in 16..MAX_MEDIA_BYTES.toInt()) bytesArg = arg
                                is String -> if (arg.isNotBlank()) stringArgs += arg
                            }
                        }
                        if (bytesArg != null) {
                            wechatDrawableBytes[self] = bytesArg
                            for (str in stringArgs) {
                                recordWeChatCacheKeyBytes(str, bytesArg)
                            }
                        } else {
                            for (str in stringArgs) {
                                wechatDrawablePaths[self] = str
                                val f = File(str)
                                if (f.isFile && f.length() in 16L..MAX_MEDIA_BYTES) {
                                    drawableSourceFiles[self] = f
                                    break
                                }
                            }
                        }
                    }
                    res
                }
                hookedAny = true
            }
        }
        return hookedAny
    }

    private fun hookWeChatAnimateView(xposed: XposedInterface, classLoader: ClassLoader): Boolean {
        val viewCls = runCatching {
            XposedReflect.findClass("com.tencent.mm.plugin.gif.MMAnimateView", classLoader)
        }.getOrNull() ?: return false
        if (!shouldHookClassOnce(viewCls)) return true
        var hookedAny = false
        for (method in viewCls.declaredMethods) {
            if (Modifier.isAbstract(method.modifiers) || method.isSynthetic || method.isBridge) continue
            val pTypes = method.parameterTypes
            val isBytesSetter = pTypes.size == 2 &&
                pTypes[0] == ByteArray::class.java &&
                pTypes[1] == String::class.java
            val isFileSetter = (method.name == "setImageFilePath" && pTypes.size == 1 && pTypes[0] == String::class.java) ||
                (pTypes.size == 3 &&
                    pTypes[0] == String::class.java &&
                    pTypes[1] == java.lang.Boolean.TYPE &&
                    pTypes[2] == String::class.java)
            val isBitmapOrResReset = (method.name == "setImageBitmap" && pTypes.size == 1) ||
                (method.name == "setImageResource" && pTypes.size == 1 && pTypes[0] == java.lang.Integer.TYPE)
            val isDrawableReset = method.name == "setImageDrawable" && pTypes.size == 1 &&
                Drawable::class.java.isAssignableFrom(pTypes[0])
            if (!isBytesSetter && !isFileSetter && !isBitmapOrResReset && !isDrawableReset) continue

            runCatching {
                xposed.hook(method).intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val view = chain.thisObject as? View ?: return@runCatching
                        if (isBitmapOrResReset) {
                            wechatViewBytes.remove(view)
                            wechatViewFiles.remove(view)
                        } else if (isDrawableReset) {
                            val d = chain.getArg(0) as? Drawable
                            if (d == null || !isLikelyAnimatedDrawable(d, 0)) {
                                wechatViewBytes.remove(view)
                                wechatViewFiles.remove(view)
                            }
                        } else if (isBytesSetter) {
                            val bytes = chain.getArg(0) as? ByteArray ?: return@runCatching
                            if (bytes.size in 16..MAX_MEDIA_BYTES.toInt()) {
                                wechatViewFiles.remove(view)
                                wechatViewBytes[view] = bytes
                                val key = chain.getArg(1) as? String
                                recordWeChatCacheKeyBytes(key, bytes)
                            }
                        } else {
                            val path = chain.getArg(0) as? String ?: return@runCatching
                            val f = File(path)
                            if (f.isFile && f.length() in 16L..MAX_MEDIA_BYTES) {
                                wechatViewBytes.remove(view)
                                wechatViewFiles[view] = f
                            }
                        }
                    }
                    res
                }
                hookedAny = true
            }
        }
        return hookedAny
    }

    private fun hookWeChatGifFactory(xposed: XposedInterface, classLoader: ClassLoader): Boolean {
        val dCls = runCatching {
            XposedReflect.findClass("com.tencent.mm.plugin.gif.d", classLoader)
        }.getOrNull() ?: return false
        if (!shouldHookClassOnce(dCls)) return true
        var hookedAny = false
        for (method in dCls.declaredMethods) {
            if (Modifier.isAbstract(method.modifiers) || method.isSynthetic || method.isBridge) continue
            val pTypes = method.parameterTypes
            if (pTypes.size == 2 && pTypes[0] == String::class.java && pTypes[1] == ByteArray::class.java) {
                runCatching {
                    xposed.hook(method).intercept { chain ->
                        val res = chain.proceed()
                        runCatching {
                            val bytes = chain.getArg(1) as? ByteArray ?: return@runCatching
                            if (bytes.size in 16..MAX_MEDIA_BYTES.toInt()) {
                                val key = chain.getArg(0) as? String
                                recordWeChatCacheKeyBytes(key, bytes)
                                if (res != null) {
                                    wechatDrawableBytes[res] = bytes
                                }
                            }
                        }
                        res
                    }
                    hookedAny = true
                }
            } else if (pTypes.size == 2 && pTypes[0] == String::class.java && pTypes[1] == String::class.java) {
                runCatching {
                    xposed.hook(method).intercept { chain ->
                        val res = chain.proceed()
                        runCatching {
                            val path = chain.getArg(1) as? String
                            if (!path.isNullOrBlank() && res != null) {
                                wechatDrawablePaths[res] = path
                                val f = File(path)
                                if (f.isFile && f.length() in 16L..MAX_MEDIA_BYTES) {
                                    drawableSourceFiles[res] = f
                                }
                            }
                        }
                        res
                    }
                    hookedAny = true
                }
            }
        }
        return hookedAny
    }

    private fun hookWeChatGifJni(xposed: XposedInterface, classLoader: ClassLoader): Boolean {
        var anyHooked = false
        val gifJni = runCatching {
            XposedReflect.findClass("com.tencent.mm.plugin.gif.MMGIFJNI", classLoader)
        }.getOrNull()
        if (gifJni != null) {
            if (!shouldHookClassOnce(gifJni)) {
                anyHooked = true
            } else {
                for (method in gifJni.declaredMethods) {
                    if (Modifier.isAbstract(method.modifiers) || method.isSynthetic || method.isBridge) continue
                    val pTypes = method.parameterTypes
                    when {
                        method.name == "openByByteArray" &&
                            pTypes.size == 2 &&
                            pTypes[0] == ByteArray::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    val res = chain.proceed()
                                    runCatching {
                                        val handle = (res as? Number)?.toLong() ?: 0L
                                        val bytes = chain.getArg(0) as? ByteArray
                                        if (handle != 0L && bytes != null && bytes.size in 16..MAX_CACHED_BYTES) {
                                            synchronized(wechatHandleBytesLock) {
                                                wechatHandleBytes[handle] = bytes
                                            }
                                        }
                                    }
                                    res
                                }
                                anyHooked = true
                            }
                        }

                        method.name == "openByFilePath" &&
                            pTypes.size == 2 &&
                            pTypes[0] == String::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    val res = chain.proceed()
                                    runCatching {
                                        val handle = (res as? Number)?.toLong() ?: 0L
                                        val path = chain.getArg(0) as? String
                                        if (handle != 0L && !path.isNullOrBlank()) {
                                            synchronized(wechatHandleBytesLock) {
                                                wechatHandleFiles[handle] = path
                                            }
                                        }
                                    }
                                    res
                                }
                                anyHooked = true
                            }
                        }

                        method.name == "decFile" &&
                            pTypes.size == 2 &&
                            pTypes[0] == String::class.java -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    val res = chain.proceed()
                                    runCatching {
                                        val path = chain.getArg(0) as? String
                                        val bytes = res as? ByteArray
                                        if (!path.isNullOrBlank() && bytes != null && bytes.size in 16..MAX_CACHED_BYTES) {
                                            synchronized(wechatHandleBytesLock) {
                                                wechatDecFileBytes[path] = bytes
                                            }
                                        }
                                    }
                                    res
                                }
                                anyHooked = true
                            }
                        }

                        (method.name == "free" || method.name == "recycle" || method.name == "release") &&
                            pTypes.size == 1 &&
                            pTypes[0] == java.lang.Long.TYPE -> {
                            runCatching {
                                xposed.hook(method).intercept { chain ->
                                    runCatching {
                                        val handle = (chain.getArg(0) as? Number)?.toLong() ?: 0L
                                        if (handle != 0L) {
                                            synchronized(wechatHandleBytesLock) {
                                                wechatHandleBytes.remove(handle)
                                                wechatHandleFiles.remove(handle)
                                            }
                                        }
                                    }
                                    chain.proceed()
                                }
                                anyHooked = true
                            }
                        }
                    }
                }
            }
        }

        val wxgfJni = runCatching {
            XposedReflect.findClass("com.tencent.mm.plugin.gif.MMWXGFJNI", classLoader)
        }.getOrNull()
        if (wxgfJni != null) {
            if (!shouldHookClassOnce(wxgfJni)) {
                anyHooked = true
            } else {
                for (method in wxgfJni.declaredMethods) {
                    if (Modifier.isAbstract(method.modifiers) || method.isSynthetic || method.isBridge) continue
                    val pTypes = method.parameterTypes
                    if (method.name == "nativeDecodeBufferHeader" &&
                        pTypes.size >= 2 &&
                        pTypes[0] == java.lang.Long.TYPE &&
                        pTypes[1] == ByteArray::class.java
                    ) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                val res = chain.proceed()
                                runCatching {
                                    val handle = (chain.getArg(0) as? Number)?.toLong() ?: 0L
                                    val bytes = chain.getArg(1) as? ByteArray
                                    if (handle != 0L && bytes != null && bytes.size in 16..MAX_CACHED_BYTES) {
                                        synchronized(wechatHandleBytesLock) {
                                            wechatHandleBytes[handle] = bytes
                                        }
                                    }
                                }
                                res
                            }
                            anyHooked = true
                        }
                    } else if (method.name == "nativeUninit" &&
                        pTypes.size == 1 &&
                        pTypes[0] == java.lang.Long.TYPE
                    ) {
                        runCatching {
                            xposed.hook(method).intercept { chain ->
                                runCatching {
                                    val handle = (chain.getArg(0) as? Number)?.toLong() ?: 0L
                                    if (handle != 0L) {
                                        synchronized(wechatHandleBytesLock) {
                                            wechatHandleBytes.remove(handle)
                                            wechatHandleFiles.remove(handle)
                                        }
                                    }
                                }
                                chain.proceed()
                            }
                            anyHooked = true
                        }
                    }
                }
            }
        }
        return anyHooked
    }

    internal fun isTrackedCachePath(path: String): Boolean {
        return path.contains("/v2.ols100.1/") ||
            path.contains("/chatpic/") ||
            path.contains("/marketface/") ||
            path.contains("/emoji") ||
            path.contains("/image2/") ||
            path.contains("/nt_qq/") ||
            path.contains("/diskcache/")
    }

    /**
     * Detects the animated container format from file/buffer header bytes:
     * - `"gif"` for `GIF87a` / `GIF89a`
     * - `"webp"` for animated WebP (`RIFF....WEBP` with `VP8X` animation bit `0x02` or `ANIM`)
     * - `"heif-seq"` for ISO BMFF `ftyp` animated HEIF image sequences (`msf1`, `avis`, or
     *   HEIF brands `hevc`/`hevx`/`heic`/`mif1` accompanied by a `moov` box in the first 512 bytes)
     *
     * Static images (PNG, JPEG, static WebP, static `ftypheic`/`mif1heic`) return `null`.
     */
    fun detectContainerFormat(bytes: ByteArray): String? {
        if (bytes.size >= 6) {
            val isGif87a = bytes[0] == 'G'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == '8'.code.toByte() &&
                bytes[4] == '7'.code.toByte() &&
                bytes[5] == 'a'.code.toByte()
            val isGif89a = bytes[0] == 'G'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == '8'.code.toByte() &&
                bytes[4] == '9'.code.toByte() &&
                bytes[5] == 'a'.code.toByte()
            if (isGif87a || isGif89a) return "gif"
        }

        if (bytes.size >= 16 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) {
            val isVp8xAnimated = bytes.size >= 21 &&
                bytes[12] == 'V'.code.toByte() &&
                bytes[13] == 'P'.code.toByte() &&
                bytes[14] == '8'.code.toByte() &&
                bytes[15] == 'X'.code.toByte() &&
                (bytes[20].toInt() and 0x02) != 0
            if (isVp8xAnimated) return "webp"

            val searchLen = min(bytes.size, 512)
            if (containsAscii(bytes, searchLen, "ANIM")) {
                return "webp"
            }
            return null
        }

        if (bytes.size >= 16 &&
            bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
        ) {
            val boxSize = ((bytes[0].toInt() and 0xFF) shl 24) or
                ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)
            val ftypEnd = if (boxSize in 16..128) {
                min(boxSize, bytes.size)
            } else {
                min(bytes.size, 64)
            }

            var hasHeifBrand = false
            fun checkBrandAt(offset: Int): Boolean {
                if (offset + 4 > ftypEnd) return false
                if (matchesAscii4(bytes, offset, 'm', 's', 'f', '1') ||
                    matchesAscii4(bytes, offset, 'a', 'v', 'i', 's')
                ) {
                    return true
                }
                if (matchesAscii4(bytes, offset, 'h', 'e', 'v', 'c') ||
                    matchesAscii4(bytes, offset, 'h', 'e', 'v', 'x') ||
                    matchesAscii4(bytes, offset, 'h', 'e', 'i', 'c') ||
                    matchesAscii4(bytes, offset, 'm', 'i', 'f', '1')
                ) {
                    hasHeifBrand = true
                }
                return false
            }

            if (checkBrandAt(8)) return "heif-seq"
            var off = 16
            while (off + 4 <= ftypEnd) {
                if (checkBrandAt(off)) return "heif-seq"
                off += 4
            }

            if (hasHeifBrand) {
                val searchLen = min(bytes.size, 512)
                if (containsAscii(bytes, searchLen, "moov", startOffset = 12)) {
                    return "heif-seq"
                }
            }
        }

        if (bytes.size >= 16 && isPngSignature(bytes)) {
            var off = 8
            var chunks = 0
            while (chunks < 64 && off + 8 <= bytes.size) {
                val len = ((bytes[off].toLong() and 0xFFL) shl 24) or
                    ((bytes[off + 1].toLong() and 0xFFL) shl 16) or
                    ((bytes[off + 2].toLong() and 0xFFL) shl 8) or
                    (bytes[off + 3].toLong() and 0xFFL)
                if (matchesAscii4(bytes, off + 4, 'a', 'c', 'T', 'L')) {
                    return "apng"
                }
                if (matchesAscii4(bytes, off + 4, 'I', 'D', 'A', 'T') ||
                    matchesAscii4(bytes, off + 4, 'I', 'E', 'N', 'D')
                ) {
                    return null
                }
                val nextOff = off.toLong() + 12L + len
                if (nextOff <= off.toLong() || nextOff > bytes.size.toLong()) {
                    return null
                }
                off = nextOff.toInt()
                chunks++
            }
            return null
        }

        return null
    }

    private fun isPngSignature(bytes: ByteArray, length: Int = bytes.size): Boolean {
        return length >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
    }

    fun detectAnimatedExt(bytes: ByteArray): String? {
        return when (detectContainerFormat(bytes)) {
            "gif" -> "gif"
            "webp" -> "webp"
            "apng" -> "apng"
            "heif-seq" -> "heif"
            else -> null
        }
    }

    internal fun frescoResourceId(url: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1").digest(url.toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sha1)
    }

    internal fun frescoCacheRelativePath(url: String): String {
        val resourceId = frescoResourceId(url)
        val subdir = abs(resourceId.hashCode() % 100)
        return "v2.ols100.1/$subdir/$resourceId.cnt"
    }

    internal fun isLikelyAnimatedViewClassName(viewClass: String): Boolean {
        if (viewClass.contains("MEHolderView") || viewClass.contains(".magicbrush.")) {
            return false
        }
        return viewClass.contains("Drawee") ||
            viewClass.contains("URLImageView") ||
            viewClass.contains("RemoteImageView") ||
            viewClass.contains("AnimatedImageView") ||
            viewClass.contains("MMAnimateView") ||
            viewClass.contains("ChattingEmojiView") ||
            viewClass.contains("EmojiStatusView") ||
            viewClass.contains("BaseEmojiView") ||
            viewClass.contains("Gif", ignoreCase = true) ||
            viewClass.contains("Sticker", ignoreCase = true) ||
            viewClass.contains("Emoji", ignoreCase = true)
    }

    internal fun isLikelyAnimatedDrawableClassName(clsName: String): Boolean {
        return clsName.startsWith("com.tencent.mm.plugin.gif.") ||
            clsName.contains("Gif", ignoreCase = true) ||
            clsName.contains("URLDrawable") ||
            clsName.contains("Animated", ignoreCase = true) ||
            clsName.contains("Webp", ignoreCase = true) ||
            clsName.contains("WebpDrawable") ||
            clsName.contains("Apng", ignoreCase = true) ||
            clsName.contains("APNGDrawable") ||
            clsName.contains("FrameAnimationDrawable") ||
            clsName.contains("MovieDrawable") ||
            clsName.contains("Drawee") ||
            clsName.contains("MMGIFDrawable") ||
            clsName.contains("MMWXGFDrawable")
    }

    internal fun isLikelyLoadingOrPlaceholderClassName(clsName: String): Boolean {
        return clsName.contains("AutoRotateDrawable", ignoreCase = true) ||
            clsName.contains("ProgressBar", ignoreCase = true) ||
            clsName.contains("ProgressDrawable", ignoreCase = true) ||
            clsName.contains("Loading", ignoreCase = true) ||
            clsName.contains("LoadingView", ignoreCase = true) ||
            clsName.contains("DmtLoading", ignoreCase = true) ||
            clsName.contains("DuxLoading", ignoreCase = true) ||
            clsName.contains("TuxLoading", ignoreCase = true) ||
            clsName.contains("DmtStatusView", ignoreCase = true) ||
            clsName.contains("FadeProgress", ignoreCase = true) ||
            clsName.contains("ByteLottie", ignoreCase = true) ||
            clsName.contains("Spinner", ignoreCase = true) ||
            clsName.contains("Placeholder", ignoreCase = true) ||
            clsName.contains("DoubleColorBall", ignoreCase = true) ||
            clsName.contains("CircularProgress", ignoreCase = true) ||
            clsName.contains("Lottie", ignoreCase = true) ||
            clsName.contains("AnimatedVectorDrawable", ignoreCase = true) ||
            clsName.contains("Shimmer", ignoreCase = true) ||
            clsName.contains("Skeleton", ignoreCase = true) ||
            clsName.contains("Shield", ignoreCase = true) ||
            clsName.contains("Watermark", ignoreCase = true) ||
            clsName.contains("Guide", ignoreCase = true) ||
            clsName.contains("Ripple", ignoreCase = true) ||
            clsName.contains("Pulse", ignoreCase = true) ||
            clsName.contains("Breath", ignoreCase = true)
    }

    internal fun isLikelyLoadingOrPlaceholderSource(pathOrUrl: String): Boolean {
        if (pathOrUrl.isBlank()) return false
        val lower = pathOrUrl.lowercase()
        return lower.contains("double_color_ball") ||
            lower.contains("ic_loading") ||
            lower.contains("loading_gif") ||
            lower.contains("/loading.") ||
            lower.contains("/loading_") ||
            lower.contains("loading_anim") ||
            lower.contains("placeholder") ||
            lower.contains("skeleton") ||
            lower.contains("lottie") ||
            lower.contains("spinner") ||
            lower.contains("/res/raw/") ||
            lower.contains("/res/drawable")
    }

    internal fun isOpaqueWeChatWxgfClassName(clsName: String): Boolean {
        return clsName.contains("MMWXGFDrawable", ignoreCase = true) ||
            clsName.contains("WXGF", ignoreCase = true)
    }

    internal fun isLikelyAnimatedViewClass(clazz: Class<*>): Boolean {
        synchronized(classCacheLock) { animatedViewClassCache[clazz] }?.let { return it }
        var result = false
        var cur: Class<*>? = clazz
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 6) {
            val name = cur.name
            if (name == "android.widget.ImageView" || name == "android.view.View") {
                break
            }
            if (isLikelyAnimatedViewClassName(name)) {
                result = true
                break
            }
            cur = cur.superclass
            steps++
        }
        synchronized(classCacheLock) {
            if (animatedViewClassCache.size >= CLASS_CACHE_MAX) animatedViewClassCache.clear()
            animatedViewClassCache[clazz] = result
        }
        return result
    }

    private fun isLikelyAnimatedDrawableClass(clazz: Class<*>): Boolean {
        synchronized(classCacheLock) { animatedDrawableClassCache[clazz] }?.let { return it }
        val result = isLikelyAnimatedDrawableClassName(clazz.name)
        synchronized(classCacheLock) {
            if (animatedDrawableClassCache.size >= CLASS_CACHE_MAX) animatedDrawableClassCache.clear()
            animatedDrawableClassCache[clazz] = result
        }
        return result
    }

    private fun isLikelyLoadingOrPlaceholderClass(clazz: Class<*>): Boolean {
        synchronized(classCacheLock) { loadingOrPlaceholderClassCache[clazz] }?.let { return it }
        val result = isLikelyLoadingOrPlaceholderClassName(clazz.name)
        synchronized(classCacheLock) {
            if (loadingOrPlaceholderClassCache.size >= CLASS_CACHE_MAX) loadingOrPlaceholderClassCache.clear()
            loadingOrPlaceholderClassCache[clazz] = result
        }
        return result
    }

    internal fun isConfirmedAnimatedDrawableClassName(clsName: String): Boolean {
        if (clsName.isBlank()) return false
        if (isLikelyLoadingOrPlaceholderClassName(clsName)) return false
        return clsName.contains("GifDrawable") ||
            clsName.contains("AnimatedImageDrawable") ||
            clsName.contains("MovieDrawable") ||
            clsName.contains("AnimatedDrawable2") ||
            clsName.contains("MMGIFDrawable") ||
            clsName.contains("Animatable2")
    }

    /**
     * Fast, zero-reflection, zero-UI-frame-sampling check for whether [view] holds a confirmed
     * animated drawable (e.g. a real comment GIF) so live-photo apps never hijack it with a main
     * post's Live Photo.
     */
    fun isConfirmedAnimatedDrawable(view: View): Boolean {
        if (view is android.view.ViewGroup) return false
        val iv = view as? ImageView ?: return false
        val drawable = iv.drawable ?: return false
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        return isConfirmedAnimatedDrawableInternal(drawable, 0, seen)
    }

    internal fun isConfirmedAnimatedObjectForTest(obj: Any): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        return isConfirmedAnimatedObjectInternal(obj, 0, seen)
    }

    private fun isConfirmedAnimatedDrawableInternal(
        drawable: Drawable,
        depth: Int,
        seen: MutableSet<Any>
    ): Boolean = isConfirmedAnimatedObjectInternal(drawable, depth, seen)

    private fun implementsAnimatable2Compat(clazz: Class<*>): Boolean {
        var cur: Class<*>? = clazz
        var hops = 0
        while (cur != null && cur != Any::class.java && hops < 6) {
            for (iface in cur.interfaces) {
                if (iface.name.endsWith("Animatable2Compat")) return true
                if (iface.interfaces.any { it.name.endsWith("Animatable2Compat") }) return true
            }
            cur = cur.superclass
            hops++
        }
        return false
    }

    private fun isExcludedVectorOrRippleClassName(clsName: String): Boolean =
        clsName.contains("AnimatedVectorDrawable") ||
            clsName.contains("AnimatedStateListDrawable") ||
            clsName.contains("RippleDrawable") ||
            clsName.contains("ScaleDrawable") ||
            clsName.contains("ColorDrawable")

    private fun hasAnimatedGifBackingHints(obj: Any): Boolean {
        if (obj is Drawable) {
            val iw = obj.intrinsicWidth
            val ih = obj.intrinsicHeight
            if ((iw in 1..47) && (ih in 1..47)) return false
            if (extractFromGlideOrGifDrawable(obj) != null) return true
        }
        var cur: Class<*>? = obj.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 3) {
            if (cur.declaredMethods.any {
                    it.parameterTypes.isEmpty() && (it.name == "getBuffer" || it.name == "getFrameCount")
                }
            ) {
                return true
            }
            if (cur.declaredFields.any { f ->
                    !Modifier.isStatic(f.modifiers) && (
                        ByteBuffer::class.java.isAssignableFrom(f.type) ||
                            f.type.name.contains("GifDecoder") ||
                            f.type.name.endsWith(".Movie") ||
                            f.type.name.contains("FrameLoader") ||
                            f.type.name.contains("FrameSeqDecoder")
                        )
                }
            ) {
                return true
            }
            cur = cur.superclass
            steps++
        }
        return false
    }

    private fun isConfirmedAnimatedObjectInternal(
        obj: Any,
        depth: Int,
        seen: MutableSet<Any>
    ): Boolean {
        if (depth > 8 || !seen.add(obj)) return false
        val clsName = obj.javaClass.name
        if (isLikelyLoadingOrPlaceholderClassName(clsName)) return false
        if (obj is Drawable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && obj is AnimatedImageDrawable) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && obj is android.graphics.drawable.Animatable2) {
                return true
            }
        }
        if (isConfirmedAnimatedDrawableClassName(clsName)) {
            return true
        }
        if (!isExcludedVectorOrRippleClassName(clsName)) {
            if (implementsAnimatable2Compat(obj.javaClass)) {
                return true
            }
            if (obj is Drawable && obj is Animatable && hasAnimatedGifBackingHints(obj)) {
                return true
            }
        }
        if (obj in drawableSourceBytes) {
            return true
        }
        drawableSourceFiles[obj]?.let { cachedFile ->
            if (cachedFile.name.endsWith(".gif", ignoreCase = true)) {
                return true
            }
        }
        if (obj is DrawableWrapper) {
            obj.drawable?.let { if (isConfirmedAnimatedObjectInternal(it, depth + 1, seen)) return true }
        }
        if (obj is DrawableContainer) {
            val curr = obj.current
            if (curr !== obj && isConfirmedAnimatedObjectInternal(curr, depth + 1, seen)) return true
        }
        if (obj is LayerDrawable) {
            for (i in 0 until obj.numberOfLayers) {
                val child = obj.getDrawable(i)
                if (child != null && isConfirmedAnimatedObjectInternal(child, depth + 1, seen)) return true
            }
        }

        // Unwrap Fresco ArrayDrawable / FadeDrawable / RootDrawable / ForwardingDrawable
        // which extend raw Drawable rather than DrawableWrapper / LayerDrawable.
        val isFrescoFade = clsName.contains("fresco", ignoreCase = true) ||
            clsName.contains("drawee", ignoreCase = true) ||
            clsName.contains("FadeDrawable", ignoreCase = true)
        val layerCount = runCatching { XposedReflect.callMethodOrNull(obj, "getNumberOfLayers") as? Int }
            .getOrNull() ?: 0
        if (layerCount > 0) {
            val (isLayerOn, alphas) = extractFadeLayerVisibility(obj, layerCount)
            val selected = selectFadeDrawableLayerIndices(layerCount, isFrescoFade, isLayerOn, alphas)
            for (i in selected) {
                val child = runCatching { XposedReflect.callMethodOrNull(obj, "getDrawable", i) }.getOrNull()
                if (child != null && child !== obj && isConfirmedAnimatedObjectInternal(child, depth + 1, seen)) {
                    return true
                }
            }
            return false
        }

        val current = runCatching { XposedReflect.callMethodOrNull(obj, "getCurrent") }.getOrNull()
        if (current != null && current !== obj && isConfirmedAnimatedObjectInternal(current, depth + 1, seen)) {
            return true
        }
        val wrapped = runCatching { XposedReflect.callMethodOrNull(obj, "getDrawable") }.getOrNull()
        if (wrapped != null && wrapped !== obj && isConfirmedAnimatedObjectInternal(wrapped, depth + 1, seen)) {
            return true
        }
        val currDrawable = runCatching { XposedReflect.callMethodOrNull(obj, "getCurrDrawable") }.getOrNull()
        if (currDrawable != null && currDrawable !== obj && isConfirmedAnimatedObjectInternal(currDrawable, depth + 1, seen)) {
            return true
        }

        // Fallback for obfuscated Fresco FadeDrawable.mLayers (e.g. index 2 = actual image layer)
        var cls: Class<*>? = obj.javaClass
        var steps = 0
        while (cls != null && cls != Any::class.java && !cls.name.startsWith("android.") && steps < 3) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                if (value is Array<*> && value.any { it != null && (it is Drawable || isConfirmedAnimatedDrawableClassName(it.javaClass.name)) }) {
                    val (isLayerOn, alphas) = extractFadeLayerVisibility(obj, value.size)
                    val selected = selectFadeDrawableLayerIndices(
                        layerCount = value.size,
                        isFrescoFade = isFrescoFade,
                        isLayerOn = isLayerOn,
                        alphas = alphas
                    )
                    for (idx in selected) {
                        val child = value.getOrNull(idx) ?: continue
                        if (child !== obj && isConfirmedAnimatedObjectInternal(child, depth + 1, seen)) {
                            return true
                        }
                    }
                } else if (value is Drawable && value !== obj) {
                    val fLower = field.name.lowercase(java.util.Locale.ROOT)
                    val isExcludedWrapperField = fLower.contains("placeholder") ||
                        fLower.contains("loading") ||
                        fLower.contains("progress") ||
                        fLower.contains("error") ||
                        fLower == "start" ||
                        fLower == "mstart"
                    if (!isExcludedWrapperField && isConfirmedAnimatedObjectInternal(value, depth + 1, seen)) {
                        return true
                    }
                }
            }
            cls = cls.superclass
            steps++
        }
        return false
    }

    fun isLikelyAnimatedView(view: View): Boolean {
        if (view is android.view.ViewGroup) {
            return false
        }
        if (isLikelyAnimatedViewClass(view.javaClass)) {
            return true
        }
        val iv = view as? ImageView ?: return false
        val drawable = iv.drawable ?: return false
        return isLikelyAnimatedDrawable(drawable, 0)
    }

    private fun isLikelyAnimatedDrawable(drawable: Drawable, depth: Int): Boolean {
        if (depth > 4) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && drawable is AnimatedImageDrawable) {
            return true
        }
        if (drawable is Animatable) return true

        if (isLikelyAnimatedDrawableClass(drawable.javaClass)) {
            return true
        }

        if (drawable is DrawableWrapper) {
            drawable.drawable?.let { if (isLikelyAnimatedDrawable(it, depth + 1)) return true }
        }
        if (drawable is DrawableContainer) {
            val curr = drawable.current
            if (curr !== drawable && isLikelyAnimatedDrawable(curr, depth + 1)) return true
        }
        if (drawable is LayerDrawable) {
            for (i in 0 until drawable.numberOfLayers) {
                val child = drawable.getDrawable(i)
                if (child != null && isLikelyAnimatedDrawable(child, depth + 1)) return true
            }
        }
        return false
    }

    internal fun shouldSkipParentScan(
        hostPkg: String,
        hasAnimatedDrawable: Boolean,
        viewW: Int,
        viewH: Int,
        screenW: Int,
        screenH: Int
    ): Boolean {
        if (hasAnimatedDrawable) return false
        if (hostPkg == PKG_DOUYIN || hostPkg == PKG_DOUYIN_LITE) {
            val isSmallOrChatView = viewW > 0 && viewH > 0 && screenW > 0 && screenH > 0 &&
                viewW < (screenW * 0.75f) && viewH < (screenH * 0.55f)
            return !isSmallOrChatView
        }
        if (hostPkg == PKG_XIAOHONGSHU) return true
        return false
    }

    internal fun shouldSkipParentScanWithOwnUrls(
        hostPkg: String,
        hasAnimatedDrawable: Boolean,
        hasOwnUrls: Boolean,
        viewW: Int,
        viewH: Int,
        screenW: Int,
        screenH: Int
    ): Boolean {
        if (shouldSkipParentScan(hostPkg, hasAnimatedDrawable, viewW, viewH, screenW, screenH)) {
            return true
        }
        // On Douyin, if the hit view already has its own resolved URLs and no live animated drawable,
        // never climb to parent ViewHolders (prevents neighboring comment/feed thumbnails from leaking!).
        if (!hasAnimatedDrawable && hasOwnUrls && (hostPkg == PKG_DOUYIN || hostPkg == PKG_DOUYIN_LITE)) {
            return true
        }
        return false
    }

    /**
     * Lightweight check for whether [view] holds a live multi-frame animated drawable
     * (including Fresco controller-owned drawables and API 28+ AnimatedImageDrawable).
     */
    fun hasLiveAnimatedDrawable(view: View): Boolean {
        if (view is android.view.ViewGroup) return false
        val ownKeyedTags = collectKeyedTags(view)
        val controllerPair = findControllerInfo(view, ownKeyedTags)
        for (ctrl in controllerPair.controllers) {
            for (extra in collectControllerDrawables(ctrl)) {
                if (collectUnwrappedDrawables(extra, isFrescoHierarchy = true).any { isAnimatedMultiFrameCandidate(it) }) {
                    return true
                }
            }
        }
        val ivDrawable = (view as? ImageView)?.drawable ?: return false
        val isFresco = controllerPair.controllers.isNotEmpty() || controllerPair.holders.isNotEmpty()
        return collectUnwrappedDrawables(ivDrawable, isFrescoHierarchy = isFresco).any { isAnimatedMultiFrameCandidate(it) }
    }

    fun extractFromView(
        view: View,
        allowUiFrameSampling: Boolean = true,
        isCancelled: () -> Boolean = { false }
    ): ExtractedMedia? =
        extractFromViewWithDiagnostics(
            view = view,
            allowUiFrameSampling = allowUiFrameSampling,
            isCancelled = isCancelled
        ).media

    fun extractFromViewWithDiagnostics(
        view: View,
        isCancelled: () -> Boolean = { false }
    ): ExtractionResult = extractFromViewWithDiagnostics(
        view = view,
        allowUiFrameSampling = true,
        isCancelled = isCancelled
    )

    fun extractFromViewWithDiagnostics(
        view: View,
        allowUiFrameSampling: Boolean,
        isCancelled: () -> Boolean = { false }
    ): ExtractionResult {
        val viewW = view.width
        val viewH = view.height
        val hostPkg = runCatching {
            view.context?.applicationContext?.packageName ?: view.context?.packageName
        }.getOrNull().orEmpty()
        val ownKeyedTags = collectKeyedTags(view)
        val controllerPair = findControllerInfo(view, ownKeyedTags)
        val controllers = controllerPair.controllers
        val holders = controllerPair.holders

        // Collect controller-owned actual image drawables FIRST so Fresco's fetched sticker
        // takes strict priority over hierarchy placeholder/progress layers (e.g. Douyin comment loading).
        val isFrescoHierarchy = controllers.isNotEmpty() || holders.isNotEmpty()
        val controllerDrawables = ArrayList<Drawable>(4)
        val drawables = LinkedHashSet<Drawable>(12)
        for (ctrl in controllers) {
            collectControllerDrawables(ctrl).forEach { extra ->
                val unwrapped = collectUnwrappedDrawables(extra, isFrescoHierarchy = true)
                controllerDrawables.addAll(unwrapped)
                drawables.addAll(unwrapped)
            }
        }
        drawables.addAll(collectUnwrappedDrawables((view as? ImageView)?.drawable, isFrescoHierarchy = isFrescoHierarchy))
        var fallbackContainer: DiskContainerHit? = null
        val wcDiagBuilder = StringBuilder()

        fun shouldBypassTinyIconFilter(source: String): Boolean =
            source.startsWith("hook-drawable") ||
                source.startsWith("glide-or-gif") ||
                source.startsWith("qq-url") ||
                source.startsWith("coil-cache")

        fun handleHit(hit: DiskContainerHit): ExtractionResult? {
            val bypassTinyFilter = shouldBypassTinyIconFilter(hit.source)
            if (hit.format == "gif") {
                val raw = hit.bytes ?: hit.file?.let { runCatching { it.readBytes() }.getOrNull() }
                if (raw != null && raw.size >= 16) {
                    val dims = parseAnimatedDimensions(raw, "gif")
                    if (!bypassTinyFilter && dims != null && isTinyIconGifForLargeView(dims.first, dims.second, viewW, viewH)) {
                        return null
                    }
                    return ExtractionResult(ExtractedMedia("gif", raw), hit.source)
                }
            } else if (fallbackContainer == null) {
                val headerBytes = hit.bytes ?: hit.file?.let { readHeaderPrefix(it, 64) }
                val dims = headerBytes?.let { parseAnimatedDimensions(it, hit.format) }
                if (bypassTinyFilter || dims == null || !isTinyIconGifForLargeView(dims.first, dims.second, viewW, viewH)) {
                    fallbackContainer = hit
                }
            }
            return null
        }

        // Fast O(1) direct WeChat & drawable extractors
        extractFromWeChatMedia(view, drawables, wcDiagBuilder, isCancelled)?.let { hit ->
            handleHit(hit)?.let { return it }
        }
        if (isCancelled()) return ExtractionResult(null, "cancelled")

        if (isFrescoControllerHoldingStaticImage(controllers, controllerDrawables, drawables)) {
            return ExtractionResult(null, "fresco-static-actual")
        }

        // Fast O(1) direct drawable extractors (QQ Libra GifDrawable hook, URLDrawable, Glide/GifDrawable)
        for (d in drawables) {
            if (d !is BitmapDrawable) {
                drawableSourceFiles[d]?.let { hookedFile ->
                    inspectContainerFile(hookedFile, "hook-drawable:${d.javaClass.simpleName}")?.let { hit ->
                        handleHit(hit)?.let { return it }
                    }
                }
                drawableSourceBytes[d]?.let { hookedBytes ->
                    inspectContainerBytes(hookedBytes, "hook-drawable-bytes:${d.javaClass.simpleName}")?.let { hit ->
                        handleHit(hit)?.let { return it }
                    }
                }
            }
            extractFromQqUrlDrawable(d)?.let { hit ->
                handleHit(hit)?.let { return it }
            }
            extractFromGlideOrGifDrawable(d)?.let { hit ->
                handleHit(hit)?.let { return it }
            }
        }

        val ownUrls = LinkedHashSet<String>(12)
        val ownResourceIds = LinkedHashSet<String>(8)
        val parentUrls = LinkedHashSet<String>(12)
        val parentResourceIds = LinkedHashSet<String>(8)

        // Direct Fresco controller extraction (DEX-verified ImageRequest/CacheKey/CloseableReference fields)
        for (ctrl in controllers) {
            extractFromFrescoController(view, ctrl, drawables, ownUrls, ownResourceIds)?.let { hit ->
                handleHit(hit)?.let { return it }
            }
        }

        if (isCancelled()) return ExtractionResult(null, "cancelled")

        // Phase 1: view's own mKeyedTags (QQ Libra SingleRequest / Douyin 1GSd) and view.tag FIRST
        // with a fresh visited budget (450), before touching parent/grandparent views.
        run {
            val visitedOwnTags = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            val ownRoots = ArrayList<Any>(ownKeyedTags.size + 2).apply {
                addAll(ownKeyedTags)
                view.tag?.let { add(it) }
            }
            for (root in ownRoots) {
                scanObjectForContainerOrUrls(
                    rawObj = root,
                    depth = 0,
                    visited = visitedOwnTags,
                    candidateUrls = ownUrls,
                    candidateResourceIds = ownResourceIds,
                    skipDrawables = true
                )?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
            }
        }

        if (isCancelled()) return ExtractionResult(null, "cancelled")

        // Phase 2: unwrapped Fresco controller(s) and holder(s) (skipping Drawables so Hierarchy
        // does not exhaust the visited budget)
        if (controllers.isNotEmpty() || holders.isNotEmpty()) {
            val visitedCtrl = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            for (target in controllers + holders) {
                scanObjectForContainerOrUrls(
                    rawObj = target,
                    depth = 0,
                    visited = visitedCtrl,
                    candidateUrls = ownUrls,
                    candidateResourceIds = ownResourceIds,
                    skipDrawables = true
                )?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
            }
        }

        if (isCancelled()) return ExtractionResult(null, "cancelled")

        // Phase 2b: lookup controller/own-tag URLs BEFORE scanning view/drawable fields so an
        // already-matched real Fresco sticker (e.g. webp/heif-seq) cannot be overwritten by a stray GIF.
        val frescoRoots = findFrescoCacheRoots(view.context)
        if (ownUrls.isNotEmpty() || ownResourceIds.isNotEmpty()) {
            lookupFrescoCandidates(ownUrls, ownResourceIds, frescoRoots, viewW, viewH)?.let { hit ->
                handleHit(hit)?.let { return it }
            }
            if (fallbackContainer == null && hostPkg == PKG_COOLAPK) {
                lookupCoilImageCacheByUrls(view.context, ownUrls, hostPkg, viewW, viewH)?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
            }
        }

        if (isCancelled()) return ExtractionResult(null, "cancelled")

        // Phase 3: view subclass fields & unwrapped drawables (skipped when controller already hit)
        if (fallbackContainer == null) {
            val visitedView = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            scanObjectForContainerOrUrls(
                rawObj = view,
                depth = 0,
                visited = visitedView,
                candidateUrls = ownUrls,
                candidateResourceIds = ownResourceIds,
                skipDrawables = true
            )?.let { hit ->
                handleHit(hit)?.let { return it }
            }

            val visitedDrawables = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            for (d in drawables) {
                scanObjectForContainerOrUrls(
                    rawObj = d,
                    depth = 0,
                    visited = visitedDrawables,
                    candidateUrls = ownUrls,
                    candidateResourceIds = ownResourceIds,
                    skipDrawables = false
                )?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
            }

            if (isCancelled()) return ExtractionResult(null, "cancelled")

            // Phase 4: match any newly discovered view-owned URLs & resourceIds
            lookupFrescoCandidates(ownUrls, ownResourceIds, frescoRoots, viewW, viewH)?.let { hit ->
                handleHit(hit)?.let { return it }
            }
            if (fallbackContainer == null && hostPkg == PKG_COOLAPK && ownUrls.isNotEmpty()) {
                lookupCoilImageCacheByUrls(view.context, ownUrls, hostPkg, viewW, viewH)?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
            }
        }

        // CoolApk PhotoPreviewActivity uses AndroidComposeView (no ImageView drawable).
        // Scan viewer Activity fields for GIF URLs / DrawablePainter AnimatedImageDrawables and check Coil image_cache.
        if (fallbackContainer == null && hostPkg == PKG_COOLAPK && view is android.view.ViewGroup) {
            val previewAct = unwrapHostActivity(view.context)
            val actName = previewAct?.javaClass?.name.orEmpty().lowercase(java.util.Locale.ROOT)
            if (previewAct != null && (actName.contains("photopreview") || actName.contains("photoview") || actName.contains("imageviewer"))) {
                val previewUrls = LinkedHashSet<String>(12)
                val previewResIds = LinkedHashSet<String>(4)
                val visitedAct = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                scanObjectForContainerOrUrls(
                    rawObj = previewAct,
                    depth = 0,
                    visited = visitedAct,
                    candidateUrls = previewUrls,
                    candidateResourceIds = previewResIds,
                    skipDrawables = false
                )?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
                if (previewUrls.isNotEmpty()) {
                    lookupCoilImageCacheByUrls(view.context, previewUrls, hostPkg, viewW, viewH)?.let { hit ->
                        handleHit(hit)?.let { return it }
                    }
                }
                // Fallback: pick most-recent GIF/animated entry directly from CoolApk Coil cache when activity holds no plain URL
                lookupRecentCoolapkCoilGif(view.context, viewW, viewH)?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
            }
        }

        if (isCancelled()) return ExtractionResult(null, "cancelled")

        val drawableList = if (isFrescoHierarchy && controllerDrawables.isNotEmpty()) {
            controllerDrawables
        } else {
            drawables.toList()
        }
        val hasAnimatedDrawable = drawableList.any { isAnimatedMultiFrameCandidate(it) }

        // Phase 5: only if own scan missed, inspect parent/grandparent tags with separate URL bucket.
        // Skip Phase 5 on fullscreen Douyin/XHS static photo slides so feed/Aweme ViewHolder metadata
        // (e.g. shield/badge/watermark icons) cannot leak onto static photo slides, while allowing
        // small Douyin chat/comment stickers to discover parent ViewHolder URLs/metadata.
        val dm = runCatching { view.resources?.displayMetrics }.getOrNull()
        val skipParentScan = shouldSkipParentScanWithOwnUrls(
            hostPkg = hostPkg,
            hasAnimatedDrawable = hasAnimatedDrawable,
            hasOwnUrls = ownUrls.isNotEmpty() || ownResourceIds.isNotEmpty(),
            viewW = viewW,
            viewH = viewH,
            screenW = dm?.widthPixels ?: 0,
            screenH = dm?.heightPixels ?: 0
        )
        val parentView = if (skipParentScan) null else view.parent as? View
        val grandParentView = if (skipParentScan) null else parentView?.parent as? View
        val parentKeyedTags = if (skipParentScan) emptyList() else collectKeyedTags(parentView) + collectKeyedTags(grandParentView)
        if (!skipParentScan && fallbackContainer == null && (parentView?.tag != null || parentKeyedTags.isNotEmpty())) {
            val visitedParent = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            val parentRoots = ArrayList<Any>(parentKeyedTags.size + 1).apply {
                parentView?.tag?.let { add(it) }
                addAll(parentKeyedTags)
            }
            for (root in parentRoots) {
                scanObjectForContainerOrUrls(
                    rawObj = root,
                    depth = 0,
                    visited = visitedParent,
                    candidateUrls = parentUrls,
                    candidateResourceIds = parentResourceIds,
                    skipDrawables = true
                )?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
            }
            lookupFrescoCandidates(parentUrls, parentResourceIds, frescoRoots, viewW, viewH)?.let { hit ->
                handleHit(hit)?.let { return it }
            }
            if (fallbackContainer == null && hostPkg == PKG_COOLAPK && parentUrls.isNotEmpty()) {
                lookupCoilImageCacheByUrls(view.context, parentUrls, hostPkg, viewW, viewH)?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
            }
        }

        // Tier 2: Real GIF89a Frame Encoding whenever:
        // (a) matched disk container is heif-seq or webp, OR
        // (b) drawables contains a live multi-frame animated drawable (AnimatedDrawable2, GifDrawable, etc.)
        val diskHit = fallbackContainer

        if (diskHit != null || hasAnimatedDrawable) {
            if (isCancelled()) return ExtractionResult(null, "cancelled")
            // Tier 2a: Render live frames directly from animated drawable backend -> GIF89a
            // (skipped during passive 110ms pre-extract to avoid UI-thread frame drops)
            extractGifFromLiveAnimatedDrawables(
                drawables = drawableList,
                allowUiFrameSampling = allowUiFrameSampling,
                viewW = viewW,
                viewH = viewH,
                isCancelled = isCancelled
            )?.let { (gifBytes, source) ->
                return ExtractionResult(ExtractedMedia("gif", gifBytes), source)
            }

            // Tier 2b: Decode frames from matched disk file (heif-seq via MediaMetadataRetriever) -> GIF89a
            if (diskHit != null && !isCancelled()) {
                transcodeContainerHitToGif(diskHit, isCancelled)?.let { (gifBytes, source) ->
                    return ExtractionResult(ExtractedMedia("gif", gifBytes), source)
                }
                // If animated WebP transcode failed, fall back to returning raw WebP bytes
                if (diskHit.format == "webp") {
                    val raw = diskHit.bytes ?: diskHit.file?.let { runCatching { it.readBytes() }.getOrNull() }
                    if (raw != null && raw.size >= 16) {
                        return ExtractionResult(ExtractedMedia("webp", raw), "${diskHit.source}:raw-webp")
                    }
                }
            }
        }

        if (!BuildConfig.DEBUG) {
            return ExtractionResult(null, "")
        }
        // Build concise diagnostic summary on miss (debug only)
        val dNames = drawableList.joinToString(",") { it.javaClass.simpleName }.ifBlank { "none" }
        val ctrlName = when {
            controllers.isNotEmpty() -> controllers.joinToString(",") { it.javaClass.simpleName }
            holders.isNotEmpty() -> "holder:${holders.first().javaClass.simpleName}"
            else -> "none"
        }
        val allUrls = ownUrls + parentUrls
        val firstUrl = ownUrls.firstOrNull()?.take(48)
            ?: parentUrls.firstOrNull()?.take(48)
            ?: "none"
        val d0Fields = drawableList.firstOrNull()?.let { d ->
            val fields = d.javaClass.declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .take(8)
                .joinToString(",") { it.name }
            " d0=${d.javaClass.name}{$fields}"
        }.orEmpty()
        val ownKtagNames = if (ownKeyedTags.isNotEmpty()) {
            " ktags=[${ownKeyedTags.joinToString(",") { it.javaClass.simpleName }}]"
        } else {
            ""
        }
        val diskInfo = diskHit?.let { " disk=${it.format}(${it.source})" }.orEmpty()
        val wcInfo = if (wcDiagBuilder.isNotEmpty()) " wc($wcDiagBuilder)" else ""
        val diag = "view=${view.javaClass.simpleName} ctrl=$ctrlName drawables=[$dNames] " +
            "urls=${ownUrls.size}/${allUrls.size}($firstUrl) resIds=${ownResourceIds.size} " +
            "roots=${frescoRoots.size}$d0Fields$ownKtagNames$diskInfo$wcInfo"
        return ExtractionResult(null, diag)
    }

    private fun extractFromWeChatMedia(
        view: View,
        drawables: Set<Drawable>,
        diagOut: StringBuilder,
        isCancelled: () -> Boolean = { false }
    ): DiskContainerHit? {
        if (isCancelled()) return null
        val isWeChatView = view.javaClass.name.contains("Emoji", ignoreCase = true) ||
            view.javaClass.name.contains("MMAnimateView") ||
            drawables.any { it.javaClass.name.startsWith("com.tencent.mm.plugin.gif.") }
        val xp = xposedRef
        if (xp != null && isWeChatView) {
            view.javaClass.classLoader?.let { installWeChatHooksForClassLoader(xp, it, "lazy-view") }
            drawables.firstOrNull()?.javaClass?.classLoader?.let {
                installWeChatHooksForClassLoader(xp, it, "lazy-drawable")
            }
        }
        val cl = drawables.firstOrNull()?.javaClass?.classLoader ?: view.javaClass.classLoader

        for (d in drawables) {
            if (isCancelled()) return null
            wechatDrawableBytes[d]?.let { bytes ->
                tryResolveWeChatBytes(bytes, cl, "wc-drawable:${d.javaClass.simpleName}", d, diagOut, isCancelled)?.let { return it }
            }
        }

        // Check native handle field `f: Long` on com.tencent.mm.plugin.gif.k / u
        for (d in drawables) {
            if (isCancelled()) return null
            if (!d.javaClass.name.startsWith("com.tencent.mm.plugin.gif.")) continue
            val handle = runCatching {
                (XposedReflect.getObjectField(d, "f") as? Number)?.toLong()
            }.getOrNull() ?: 0L
            if (handle != 0L) {
                val hBytes = synchronized(wechatHandleBytesLock) { wechatHandleBytes[handle] }
                if (hBytes != null) {
                    tryResolveWeChatBytes(hBytes, cl, "wc-handlebytes:${d.javaClass.simpleName}", d, diagOut, isCancelled)?.let { return it }
                }
                val hFile = synchronized(wechatHandleBytesLock) { wechatHandleFiles[handle] }
                if (!hFile.isNullOrBlank()) {
                    tryResolveWeChatPath(hFile, cl, "wc-handlefile", d, diagOut = diagOut, isCancelled = isCancelled)?.let { return it }
                }
            }
        }

        val directDrawable = (view as? ImageView)?.drawable
        val isStaleRecycledWeChatView = directDrawable == null || !isLikelyAnimatedDrawable(directDrawable, 0)
        if (isStaleRecycledWeChatView) {
            wechatViewBytes.remove(view)
            wechatViewFiles.remove(view)
        } else {
            wechatViewBytes[view]?.let { bytes ->
                tryResolveWeChatBytes(bytes, cl, "wc-view:${view.javaClass.simpleName}", drawables.firstOrNull(), diagOut, isCancelled)?.let {
                    return it
                }
            }
        }

        val cacheKey = runCatching { XposedReflect.callMethod(view, "getCacheKey") as? String }.getOrNull()
        if (!cacheKey.isNullOrBlank()) {
            val cachedBytes = synchronized(wechatCacheKeyLock) { wechatCacheKeyBytes[cacheKey] }
            if (cachedBytes != null) {
                tryResolveWeChatBytes(cachedBytes, cl, "wc-cachekey", drawables.firstOrNull(), diagOut, isCancelled)?.let { return it }
            }
        }

        if (!isStaleRecycledWeChatView) {
            wechatViewFiles[view]?.let { file ->
                tryResolveWeChatPath(file.path, cl, "wc-viewfile", drawables.firstOrNull(), diagOut = diagOut, isCancelled = isCancelled)?.let { return it }
            }
        }

        for (d in drawables) {
            if (isCancelled()) return null
            wechatDrawablePaths[d]?.let { path ->
                tryResolveWeChatPath(path, cl, "wc-dpath:${d.javaClass.simpleName}", d, diagOut = diagOut, isCancelled = isCancelled)?.let { return it }
            }
            val hookedFile = drawableSourceFiles[d]
            if (hookedFile != null && d.javaClass.name.startsWith("com.tencent.mm.plugin.gif.")) {
                tryResolveWeChatPath(hookedFile.path, cl, "wc-drawablefile:${d.javaClass.simpleName}", d, diagOut = diagOut, isCancelled = isCancelled)?.let {
                    return it
                }
            }
        }

        // AbsEmojiView.getEmojiInfo() path + aesKey fallback
        val emojiInfo = runCatching { XposedReflect.callMethod(view, "getEmojiInfo") }.getOrNull()
        if (emojiInfo != null) {
            val emojiPath = runCatching { XposedReflect.callMethod(emojiInfo, "convertToPath") as? String }.getOrNull()
                ?: runCatching { XposedReflect.callMethod(emojiInfo, "getPath") as? String }.getOrNull()
                ?: runCatching { XposedReflect.getObjectField(emojiInfo, "field_path") as? String }.getOrNull()
            val aesKey = runCatching { XposedReflect.callMethod(emojiInfo, "getAesKey") as? String }.getOrNull()
                ?: runCatching { XposedReflect.getObjectField(emojiInfo, "field_aeskey") as? String }.getOrNull()
            val md5 = runCatching { XposedReflect.callMethod(emojiInfo, "getMd5") as? String }.getOrNull()
                ?: runCatching { XposedReflect.getObjectField(emojiInfo, "field_md5") as? String }.getOrNull()
            if (!emojiPath.isNullOrBlank()) {
                tryResolveWeChatPath(emojiPath, cl, "wc-emojiinfo", drawables.firstOrNull(), aesKey, md5, diagOut, isCancelled)?.let {
                    return it
                }
            }
            if (isWeChatView) {
                diagOut.append("eiPath=${emojiPath?.takeLast(24) ?: "null"},")
            }
        }

        for (d in drawables) {
            if (isCancelled()) return null
            if (!d.javaClass.name.startsWith("com.tencent.mm.plugin.gif.")) continue
            var cur: Class<*>? = d.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && steps < 3) {
                for (field in cur.declaredFields) {
                    if (isCancelled()) return null
                    if (Modifier.isStatic(field.modifiers) || field.type != ByteArray::class.java) continue
                    val bytes = runCatching {
                        field.isAccessible = true
                        field.get(d) as? ByteArray
                    }.getOrNull() ?: continue
                    tryResolveWeChatBytes(bytes, cl, "wc-field:${d.javaClass.simpleName}.${field.name}", d, diagOut, isCancelled)?.let {
                        return it
                    }
                }
                cur = cur.superclass
                steps++
            }
        }

        if (isWeChatView) {
            val dbCnt = drawables.count { it in wechatDrawableBytes }
            val hbCnt = synchronized(wechatHandleBytesLock) { "${wechatHandleBytes.size}/${wechatHandleFiles.size}" }
            val ckHit = if (!cacheKey.isNullOrBlank()) {
                synchronized(wechatCacheKeyLock) { wechatCacheKeyBytes.containsKey(cacheKey) }
            } else {
                false
            }
            val clName = cl?.javaClass?.simpleName ?: "null"
            diagOut.append("cl=$clName,db=$dbCnt,hb=$hbCnt,ck=${!cacheKey.isNullOrBlank()}:$ckHit,vb=${view in wechatViewBytes}")
        }
        return null
    }

    private fun tryResolveWeChatPath(
        path: String,
        classLoader: ClassLoader?,
        sourceTag: String,
        drawableHint: Drawable? = null,
        aesKey: String? = null,
        md5: String? = null,
        diagOut: StringBuilder? = null,
        isCancelled: () -> Boolean = { false }
    ): DiskContainerHit? {
        if (isCancelled()) return null
        synchronized(wechatHandleBytesLock) { wechatDecFileBytes[path] }?.let { decBytes ->
            tryResolveWeChatBytes(decBytes, classLoader, "$sourceTag:dec", drawableHint, diagOut, isCancelled)?.let { return it }
        }
        val file = File(path)
        if (!file.isFile || file.length() !in 16L..MAX_MEDIA_BYTES) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        tryResolveWeChatBytes(bytes, classLoader, "$sourceTag:file", drawableHint, diagOut, isCancelled)?.let { return it }

        if (classLoader != null && !isCancelled()) {
            val keyCandidates = listOfNotNull(aesKey?.takeIf { it.isNotBlank() }, md5?.takeIf { it.isNotBlank() }, "")
            for (k in keyCandidates) {
                if (isCancelled()) return null
                val dec = runCatching {
                    val gifJni = XposedReflect.findClass("com.tencent.mm.plugin.gif.MMGIFJNI", classLoader)
                    XposedReflect.callStaticMethod(gifJni, "decFile", path, k) as? ByteArray
                }.getOrNull()
                if (dec != null && dec.size >= 16) {
                    tryResolveWeChatBytes(dec, classLoader, "$sourceTag:decfile", drawableHint, diagOut, isCancelled)?.let { return it }
                }
            }
        }
        return null
    }

    internal fun isWeChatWxamMagic(bytes: ByteArray): Boolean =
        bytes.size >= 16 && matchesAscii4(bytes, 0, 'w', 'x', 'g', 'f')

    private fun tryResolveWeChatBytes(
        bytes: ByteArray,
        classLoader: ClassLoader?,
        sourceTag: String,
        drawableHint: Drawable? = null,
        diagOut: StringBuilder? = null,
        isCancelled: () -> Boolean = { false }
    ): DiskContainerHit? {
        if (isCancelled()) return null
        if (bytes.size < 16 || bytes.size > MAX_MEDIA_BYTES) return null
        val format = detectContainerFormat(bytes)
        if (format == "gif") {
            return DiskContainerHit("gif", null, bytes, "$sourceTag:gif")
        }
        if (format == "webp") {
            return DiskContainerHit("webp", null, bytes, "$sourceTag:webp")
        }
        if (!isWeChatWxamMagic(bytes)) {
            return null
        }
        val gifBytes = convertWeChatWxamToGif(classLoader, bytes)
        if (gifBytes != null && detectContainerFormat(gifBytes) == "gif") {
            return DiskContainerHit("gif", null, gifBytes, "$sourceTag:wxam2gif")
        }
        val decodedGif = decodeWeChatWxamFramesToGif(classLoader, bytes, drawableHint, isCancelled)
        if (decodedGif != null && detectContainerFormat(decodedGif) == "gif") {
            return DiskContainerHit("gif", null, decodedGif, "$sourceTag:wxamframes")
        }
        diagOut?.append("wxamFail(len=${bytes.size},hdr=${bytes.take(4).joinToString("") { "%02x".format(it) }}),")
        return null
    }

    private fun convertWeChatWxamToGif(classLoader: ClassLoader?, wxamBytes: ByteArray): ByteArray? {
        if (classLoader == null || !isWeChatWxamMagic(wxamBytes)) return null
        return runCatching {
            val jniCls = XposedReflect.findClass("com.tencent.mm.plugin.gif.MMWXGFJNI", classLoader)
            val result = XposedReflect.callStaticMethod(jniCls, "nativeWxamToGif", wxamBytes) as? ByteArray
            if (result != null && result.size >= 16) result else null
        }.getOrNull()
    }

    private fun scaleBitmapAndRecycleSource(src: Bitmap, maxSide: Int): Bitmap? {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) {
            if (!src.isRecycled) src.recycle()
            return null
        }
        val (outW, outH) = computeScaledDimensions(src.width, src.height, maxSide)
        if (outW == src.width && outH == src.height) {
            return src
        }
        return try {
            val scaled = Bitmap.createScaledBitmap(src, outW, outH, true)
            if (scaled !== src && !src.isRecycled) {
                src.recycle()
            }
            scaled
        } catch (_: Throwable) {
            if (!src.isRecycled) src.recycle()
            null
        }
    }

    private fun decodeWeChatWxamFramesToGif(
        classLoader: ClassLoader?,
        wxamBytes: ByteArray,
        drawableHint: Drawable?,
        isCancelled: () -> Boolean = { false }
    ): ByteArray? {
        if (classLoader == null || !isWeChatWxamMagic(wxamBytes) || isCancelled()) return null
        return runCatching {
            val jniCls = XposedReflect.findClass("com.tencent.mm.plugin.gif.MMWXGFJNI", classLoader)
            val handle = (XposedReflect.callStaticMethod(jniCls, "nativeInitWxAMDecoder") as? Number)?.toLong()
                ?: return@runCatching null
            if (handle == 0L) return@runCatching null

            val frames = ArrayList<Pair<Bitmap, Int>>(MAX_ENCODE_FRAMES)
            try {
                XposedReflect.callStaticMethod(jniCls, "nativeDecodeBufferHeader", handle, wxamBytes, wxamBytes.size)
                val opts = IntArray(6)
                XposedReflect.callStaticMethod(jniCls, "nativeGetOption", handle, wxamBytes, wxamBytes.size, opts)
                val rawW = opts.getOrNull(1)?.takeIf { it > 0 } ?: drawableHint?.intrinsicWidth ?: 0
                val rawH = opts.getOrNull(2)?.takeIf { it > 0 } ?: drawableHint?.intrinsicHeight ?: 0
                if (rawW <= 0 || rawH <= 0) return@runCatching null
                // MMWXGFJNI.nativeDecodeBufferFrame writes raw bitstream dimensions directly into
                // the target Bitmap; never pass a smaller Bitmap (breaks >512px WXAM or SIGSEGV).
                // Enforce a hard ceiling instead, then scale each decoded frame down immediately.
                if (rawW > 1024 || rawH > 1024 || rawW.toLong() * rawH.toLong() > 1_048_576L) {
                    return@runCatching null
                }

                val total = (opts.getOrNull(0)?.takeIf { it > 1 } ?: MAX_ENCODE_FRAMES).coerceAtMost(MAX_ENCODE_FRAMES)
                val meta = IntArray(4)
                for (i in 0 until total) {
                    if (isCancelled()) return@runCatching null
                    val rawBmp = Bitmap.createBitmap(rawW, rawH, Bitmap.Config.ARGB_8888)
                    var retained: Bitmap? = null
                    try {
                        val rc = (XposedReflect.callStaticMethod(
                            jniCls,
                            "nativeDecodeBufferFrame",
                            handle,
                            wxamBytes,
                            wxamBytes.size,
                            rawBmp,
                            meta
                        ) as? Number)?.toInt() ?: -1
                        if (rc < 0 || !bitmapHasVisiblePixels(rawBmp)) {
                            break
                        }
                        val scaled = scaleBitmapAndRecycleSource(rawBmp, MAX_ENCODE_SIDE) ?: continue
                        retained = scaled
                        val delayMs = meta[0].takeIf { it in 20..2000 } ?: DEFAULT_FRAME_DELAY_MS
                        frames += scaled to delayMs
                    } finally {
                        if (retained !== rawBmp && !rawBmp.isRecycled) {
                            rawBmp.recycle()
                        }
                    }
                }
                if (frames.size < 2 || isCancelled()) return@runCatching null
                val gifBytes = Gif89Encoder.encodeBitmaps(frames, maxSide = MAX_ENCODE_SIDE)
                gifBytes.takeIf { it.size >= 32 && detectContainerFormat(it) == "gif" }
            } finally {
                runCatching { XposedReflect.callStaticMethod(jniCls, "nativeUninit", handle) }
                for ((bmp, _) in frames) {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
        }.getOrNull()
    }

    private data class ControllerInfo(
        val controllers: List<Any>,
        val holders: List<Any>
    )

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

    private fun findControllerInfo(view: View, ownKeyedTags: List<Any>): ControllerInfo {
        val controllers = ArrayList<Any>(4)
        val holders = ArrayList<Any>(4)
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun registerCandidate(obj: Any?) {
            if (obj == null || !seen.add(obj)) return
            val clsName = obj.javaClass.name
            if (clsName.contains("DraweeHolder") || isDraweeHolderSubclass(obj.javaClass)) {
                holders += obj
                unwrapDraweeHolder(obj)?.let { ctrl ->
                    if (seen.add(ctrl)) controllers += ctrl
                }
            } else {
                controllers += obj
            }
        }

        // 1. Direct view.getController() and view.mDraweeHolder (authoritative active controller!)
        runCatching { XposedReflect.callMethod(view, "getController") }.getOrNull()?.let {
            registerCandidate(it)
        }
        runCatching { XposedReflect.getObjectField(view, "mDraweeHolder") }.getOrNull()?.let {
            registerCandidate(it)
        }

        // 2. Declared fields on view subclass hierarchy (ONLY when primary controller wasn't found,
        // so recycled/old/blur/overlay secondary controllers on Douyin SmartImageView never bleed in!)
        if (controllers.isEmpty()) {
            var cur: Class<*>? = view.javaClass
            var steps = 0
            while (cur != null && !cur.name.startsWith("android.") && steps < 8) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val fLower = field.name.lowercase()
                    if ("old" in fLower || "prev" in fLower || "last" in fLower ||
                        "blur" in fLower || "placeholder" in fLower || "backup" in fLower ||
                        "background" in fLower
                    ) {
                        continue
                    }
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(view)
                    }.getOrNull() ?: continue
                    val clsName = value.javaClass.name
                    if (clsName.contains("Drawee", ignoreCase = true) ||
                        clsName.contains("Controller", ignoreCase = true)
                    ) {
                        registerCandidate(value)
                    }
                }
                cur = cur.superclass
                steps++
            }
        }

        // 3. Douyin X.1GSd keyed tag holds a Lazy<X.1GMg> where X.1GMg extends DraweeHolder
        if (controllers.isEmpty()) {
            for (tag in ownKeyedTags) {
                if (isDraweeHolderSubclass(tag.javaClass)) {
                    registerCandidate(tag)
                    continue
                }
                for (field in tag.javaClass.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(tag)
                    }.getOrNull() ?: continue
                    if (value is Lazy<*>) {
                        if (value.isInitialized()) {
                            val lazyVal = runCatching { value.value }.getOrNull()
                            if (lazyVal != null && (isDraweeHolderSubclass(lazyVal.javaClass) ||
                                    lazyVal.javaClass.name.contains("Drawee", ignoreCase = true))
                            ) {
                                registerCandidate(lazyVal)
                            }
                        }
                    } else if (isDraweeHolderSubclass(value.javaClass)) {
                        registerCandidate(value)
                    }
                }
            }
        }

        return ControllerInfo(controllers, holders)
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

    /**
     * Unwraps the obfuscated `DraweeController` from a `DraweeHolder` (e.g. Douyin's `DraweeHolder.LJ`).
     * Skips Drawables, Views, Contexts, DraweeHierarchy, and DraweeEventTracker fields.
     */
    private fun unwrapDraweeHolder(holder: Any): Any? {
        runCatching { XposedReflect.callMethod(holder, "getController") }.getOrNull()?.let { return it }

        // Known Douyin obfuscated DraweeHolder field (`LJ: DraweeController`)
        runCatching { XposedReflect.getObjectField(holder, "LJ") }.getOrNull()?.let { candidate ->
            if (!isIgnoredHolderField(candidate)) return candidate
        }

        var cur: Class<*>? = holder.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 5) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val typeName = field.type.name
                if (typeName.contains("DraweeHierarchy") ||
                    typeName.contains("EventTracker") ||
                    typeName.startsWith("android.")
                ) {
                    continue
                }
                val value = runCatching {
                    field.isAccessible = true
                    field.get(holder)
                }.getOrNull() ?: continue
                if (isIgnoredHolderField(value)) continue

                val clsName = value.javaClass.name
                if (typeName.contains("DraweeController") ||
                    clsName.contains("DraweeController") ||
                    clsName.contains("Controller")
                ) {
                    return value
                }
                if (looksLikeFrescoController(value)) {
                    return value
                }
            }
            cur = cur.superclass
            steps++
        }
        return null
    }

    private fun isIgnoredHolderField(obj: Any): Boolean {
        if (obj is Drawable || obj is View || obj is Context) return true
        val clsName = obj.javaClass.name
        return clsName.contains("Hierarchy") ||
            clsName.contains("EventTracker") ||
            clsName.startsWith("java.lang.") ||
            clsName.startsWith("android.")
    }

    private fun looksLikeFrescoController(obj: Any): Boolean {
        var cur: Class<*>? = obj.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 3) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val t = field.type.name
                if (t.endsWith("ImageRequest") ||
                    t.endsWith("CacheKey") ||
                    t.endsWith("DataSource")
                ) {
                    return true
                }
            }
            cur = cur.superclass
            steps++
        }
        return false
    }

    private fun collectControllerDrawables(controller: Any): List<Drawable> {
        val result = ArrayList<Drawable>(2)
        var cur: Class<*>? = controller.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 4) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!Drawable::class.java.isAssignableFrom(field.type)) continue
                val d = runCatching {
                    field.isAccessible = true
                    field.get(controller) as? Drawable
                }.getOrNull()
                if (d != null) result += d
            }
            cur = cur.superclass
            steps++
        }
        return result
    }

    /**
     * Populates [frescoRootsCache] off the main thread once per process lifetime so
     * Douyin/Xiaohongshu cold-start GIF extraction does not pay repeated directory scans on resume.
     */
    fun warmCacheRootsAsync(context: Context) {
        val appCtx = context.applicationContext ?: context
        val pkg = appCtx.packageName.orEmpty()
        val now = System.currentTimeMillis()
        frescoRootsCache[pkg]?.let { cached ->
            if (cached.roots.isNotEmpty() || now - cached.timestampMs < CACHE_ROOT_EMPTY_RETRY_MS) return
        }
        if (!warmRootsStarted.compareAndSet(false, true)) return
        Thread({
            try {
                runCatching { findFrescoCacheRoots(appCtx) }
            } finally {
                warmRootsStarted.set(false)
            }
        }, "HyperHalo-WarmRoots").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    private fun findFrescoCacheRoots(context: Context?): List<File> {
        if (context == null) return emptyList()
        val pkg = context.packageName.orEmpty()
        val now = System.currentTimeMillis()
        frescoRootsCache[pkg]?.let { cached ->
            if (cached.roots.isNotEmpty() || now - cached.timestampMs < CACHE_ROOT_EMPTY_RETRY_MS) {
                return cached.roots
            }
        }

        val roots = LinkedHashSet<File>()
        val baseDirs = listOfNotNull(
            runCatching { context.externalCacheDir }.getOrNull(),
            runCatching { context.cacheDir }.getOrNull(),
            runCatching { context.getExternalFilesDir(null) }.getOrNull(),
            runCatching { context.filesDir }.getOrNull()
        )

        // Probe known active Fresco disk cache roots first so unsorted dir budgets never drop them.
        val knownSubpaths = listOf(
            "picture/fresco_cache",
            "picture/im_fresco_cache",
            "picture/im_image_cache",
            "picture/im_emoji_cache",
            "picture/im_gif_cache",
            "picture/fresco_im_cache",
            "picture/chat_fresco_cache",
            "picture/fresco_small_cache",
            "im/fresco_cache",
            "im_fresco_cache",
            "im_emoji",
            "emoji_cache",
            "image_manager_disk_cache",
            "image_manager_disk_cache_small",
            "image_manager_disk_cache_static",
            "fresco_cache",
            "fresco",
            "image_cache"
        )
        for (base in baseDirs) {
            if (!base.isDirectory) continue
            for (sub in knownSubpaths) {
                val candidate = File(base, sub)
                if (File(candidate, "v2.ols100.1").isDirectory) {
                    roots += candidate
                }
            }
        }

        val isDouyinPkg = pkg == PKG_DOUYIN || pkg == PKG_DOUYIN_LITE
        if (roots.isEmpty() || isDouyinPkg) {
            val maxDepth = if (roots.isEmpty()) 4 else 3
            val maxDirs = if (roots.isEmpty()) 384 else 200
            var scannedDirs = 0
            fun dirPriority(name: String): Int {
                val lower = name.lowercase()
                return when {
                    "fresco" in lower || "emoji" in lower || "im_" in lower -> 0
                    "image" in lower || "picture" in lower || "pic" in lower || "img" in lower -> 1
                    else -> 2
                }
            }
            fun scanDir(dir: File?, depth: Int) {
                if (dir == null || !dir.isDirectory || depth > maxDepth || scannedDirs >= maxDirs) return
                scannedDirs++
                val children = dir.listFiles()?.filter { it.isDirectory } ?: return
                val ordered = children.sortedBy { dirPriority(it.name) }
                for (child in ordered) {
                    if (child.name == "v2.ols100.1") {
                        roots += dir
                    } else if (depth < maxDepth && scannedDirs < maxDirs) {
                        scanDir(child, depth + 1)
                    }
                }
            }

            for (base in baseDirs) {
                scanDir(base, 0)
            }
        }
        val list = roots.toList()
        frescoRootsCache[pkg] = CachedRoots(now, list)
        return list
    }

    private val staticThumbSuffixRegex = Regex("""(\.(?:jpe?g|png|webp))\.(?:xs|s|m|n|t|l)\.(?:jpe?g|webp)$""", RegexOption.IGNORE_CASE)
    private val weiboSizePathRegex = Regex("""/(?:orj360|orj480|orj1080|mw690|mw1024|mw2000|bmiddle|thumbnail|thumb150|thumb180|wap360|wap720)/""", RegexOption.IGNORE_CASE)
    private val bilibiliResizeSuffixRegex = Regex("""@\d+w(?:_\d+h)?[^/]*\.(?:webp|jpe?g|png|avif)$""", RegexOption.IGNORE_CASE)
    private val zhihuThumbSuffixRegex = Regex("""_(?:720w|1080w|b|l|m|s|xs|hd|qhd)\.(jpe?g|png|webp)$""", RegexOption.IGNORE_CASE)
    private val xhsStyleBangRegex = Regex("""![a-z0-9_]+$""", RegexOption.IGNORE_CASE)
    private val twitterNameParamRegex = Regex("""([?&]name=)(?:small|medium|large|thumb|\d+x\d+)""", RegexOption.IGNORE_CASE)

    /**
     * Rewrites known CDN thumbnail URLs to their full-resolution original URL variants so disk
     * cache probing and confirmed network fetch prefer crisp originals over feed thumbnails.
     * Returns null if unchanged.
     */
    internal fun upgradeThumbnailUrlToOriginal(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        var candidate = trimmed

        // Strip OSS / Qiniu / COS image resizing query params
        if (lower.contains("?imageview2/") ||
            lower.contains("?imagemogr2/") ||
            lower.contains("?x-oss-process=") ||
            lower.contains("?image_process=")
        ) {
            candidate = candidate.substringBefore('?')
        }

        // CoolApk static thumbnail suffix: .jpg.s.jpg / .png.m.jpg / .jpg.s.webp -> .jpg / .png
        val coolapkStripped = candidate.replace(staticThumbSuffixRegex, "$1")
        if (coolapkStripped != candidate) {
            candidate = coolapkStripped
        }
        if ("coolapk.com/" in lower && '?' in candidate) {
            candidate = candidate.substringBefore('?')
        }

        // Weibo CDN sizes -> /large/
        if ("sinaimg.cn/" in lower) {
            candidate = weiboSizePathRegex.replace(candidate, "/large/")
        }

        // Xiaohongshu style bang suffix (!nd_dft_wlteh_jpg_3 / !nc_n_webp_mw_1)
        if ("xhscdn.com/" in lower) {
            candidate = xhsStyleBangRegex.replace(candidate, "")
        }

        // Bilibili hdslb resize suffix (@672w_378h_1c.webp / @1192w.avif)
        if ("hdslb.com/" in lower && "@" in candidate) {
            candidate = bilibiliResizeSuffixRegex.replace(candidate, "")
        }

        // Zhihu thumbnail suffix (_720w.jpg / _b.jpg / _l.jpg -> _r.jpg)
        if ("zhimg.com/" in lower) {
            candidate = zhihuThumbSuffixRegex.replace(candidate, "_r.$1")
        }

        // X / Twitter media name parameter -> name=orig
        if ("pbs.twimg.com/media/" in lower) {
            candidate = twitterNameParamRegex.replace(candidate, "$1orig")
        }

        return if (candidate != trimmed && candidate.isNotBlank()) candidate else null
    }

    internal fun resolveOriginalFetchReferer(url: String): String? {
        val lower = url.lowercase()
        return when {
            "coolapk.com/" in lower -> "https://www.coolapk.com/"
            "sinaimg.cn/" in lower -> "https://weibo.com/"
            "hdslb.com/" in lower -> "https://www.bilibili.com/"
            "xhscdn.com/" in lower -> "https://www.xiaohongshu.com/"
            "zhimg.com/" in lower -> "https://www.zhihu.com/"
            "douyinpic.com/" in lower || "byteimg.com/" in lower -> "https://www.douyin.com/"
            else -> null
        }
    }

    internal fun isLikelyStaticOriginalCandidateUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (isLikelyLoadingOrPlaceholderSource(lower)) return false
        if ("/avatar/" in lower || "/head/" in lower || "/face/" in lower ||
            "/icon/" in lower || "/logo/" in lower
        ) {
            return false
        }
        val pathOnly = lower.substringBefore('?')
        if (pathOnly.endsWith(".gif") || ".gif." in pathOnly ||
            pathOnly.endsWith(".mp4") || pathOnly.endsWith(".webm") ||
            pathOnly.endsWith(".m3u8") || pathOnly.endsWith(".mp3") ||
            pathOnly.endsWith(".json") || pathOnly.endsWith(".js") ||
            pathOnly.endsWith(".css")
        ) {
            return false
        }
        if (upgradeThumbnailUrlToOriginal(url) != null) return true
        return pathOnly.endsWith(".jpg") || pathOnly.endsWith(".jpeg") ||
            pathOnly.endsWith(".png") || pathOnly.endsWith(".webp") ||
            pathOnly.endsWith(".heic") || pathOnly.endsWith(".avif") ||
            "image.coolapk.com/" in lower || "pic.coolapk.com/" in lower ||
            "sinaimg.cn/" in lower || "xhscdn.com/" in lower ||
            "hdslb.com/" in lower || "zhimg.com/" in lower ||
            "pbs.twimg.com/media/" in lower || "douyinpic.com/" in lower
    }

    internal fun normalizeCoolapkGifUrlVariants(rawUrl: String): List<String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>(8)
        out += trimmed
        val noQuery = trimmed.substringBefore('?')
        out += noQuery
        // Strip CoolApk thumbnail suffixes (.gif.s.jpg / .gif.m.jpg / .gif.xs.jpg / .gif.t.jpg / .gif.n.jpg -> .gif)
        val thumbRegex = Regex("""(\.gif)\.(?:xs|s|m|n|t|l)\.jpe?g$""", RegexOption.IGNORE_CASE)
        val stripped = noQuery.replace(thumbRegex, "$1")
        if (stripped != noQuery) out += stripped
        val snapshot = out.toList()
        for (u in snapshot) {
            when {
                u.startsWith("https://") -> out += "http://" + u.removePrefix("https://")
                u.startsWith("http://") -> out += "https://" + u.removePrefix("http://")
            }
        }
        return out.toList()
    }

    private fun sha256Hex(input: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    private fun unwrapHostActivity(ctx: Context?): android.app.Activity? {
        var cur = ctx
        var hops = 0
        while (cur is android.content.ContextWrapper && hops < 8) {
            if (cur is android.app.Activity) return cur
            cur = cur.baseContext
            hops++
        }
        return null
    }

    private fun collectUrlsFromFrescoControllers(
        controllers: List<Any>,
        candidateUrls: MutableSet<String>,
        candidateResIds: MutableSet<String>,
        hostPkg: String = ""
    ) {
        val isDouyinOrXhs = hostPkg == PKG_DOUYIN || hostPkg == PKG_DOUYIN_LITE || hostPkg == PKG_XIAOHONGSHU
        for (ctrl in controllers) {
            val beforeCount = candidateUrls.size + candidateResIds.size
            // Extract strictly from ImageRequest & CacheKey fields FIRST so mCallerContext /
            // mControllerListener (which hold parent Aweme / ViewHolder / other slides!) never bleed in!
            val imageRequests = ArrayList<Any>(2)
            runCatching { XposedReflect.callMethod(ctrl, "getImageRequest") }.getOrNull()?.let {
                imageRequests += it
            }
            for (fname in listOf("mImageRequest", "y", "v", "n")) {
                val v = runCatching { XposedReflect.getObjectField(ctrl, fname) }.getOrNull() ?: continue
                if (v.javaClass.name.endsWith("ImageRequest") && v !in imageRequests) {
                    imageRequests += v
                }
            }
            if (imageRequests.isEmpty()) {
                var rCur: Class<*>? = ctrl.javaClass
                var rSteps = 0
                while (rCur != null && rCur != Any::class.java && rSteps < 4) {
                    for (field in rCur.declaredFields) {
                        if (Modifier.isStatic(field.modifiers)) continue
                        val tName = field.type.name
                        if (tName.endsWith("ImageRequest")) {
                            val v = runCatching { field.isAccessible = true; field.get(ctrl) }.getOrNull()
                            if (v != null && v !in imageRequests) imageRequests += v
                        } else if (field.type.isArray && field.type.componentType?.name?.endsWith("ImageRequest") == true) {
                            val arr = runCatching { field.isAccessible = true; field.get(ctrl) as? Array<*> }.getOrNull()
                            arr?.forEach { item ->
                                if (item != null && item !in imageRequests) imageRequests += item
                            }
                        }
                    }
                    rCur = rCur.superclass
                    rSteps++
                }
            }
            for (req in imageRequests) {
                runCatching { XposedReflect.callMethod(req, "getSourceUri") as? Uri }
                    .getOrNull()?.toString()?.let { recordUrlOrResourceId(it, candidateUrls, candidateResIds) }
                for (uField in listOf("mSourceUri", "LIZIZ", "LIZJ")) {
                    runCatching { XposedReflect.getObjectField(req, uField) as? Uri }
                        .getOrNull()?.toString()?.let { recordUrlOrResourceId(it, candidateUrls, candidateResIds) }
                }
                runCatching { XposedReflect.getObjectField(req, "LIZLLL") as? List<*> }
                    .getOrNull()?.forEach { item ->
                        when (item) {
                            is Uri -> recordUrlOrResourceId(item.toString(), candidateUrls, candidateResIds)
                            is String -> recordUrlOrResourceId(item, candidateUrls, candidateResIds)
                        }
                    }
            }
            var cur: Class<*>? = ctrl.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && steps < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    if (field.type.name.contains("CacheKey")) {
                        val ck = runCatching { field.isAccessible = true; field.get(ctrl) }.getOrNull() ?: continue
                        runCatching { XposedReflect.callMethod(ck, "getUriString") as? String }
                            .getOrNull()?.let { recordUrlOrResourceId(it, candidateUrls, candidateResIds) }
                        runCatching { ck.toString() }
                            .getOrNull()?.let { recordUrlOrResourceId(it, candidateUrls, candidateResIds) }
                    }
                }
                cur = cur.superclass
                steps++
            }
            if (!isDouyinOrXhs && candidateUrls.size + candidateResIds.size == beforeCount) {
                val visitedCtrl = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                scanObjectForContainerOrUrls(ctrl, 0, visitedCtrl, candidateUrls, candidateResIds, skipDrawables = true)
            }
        }
    }

    private fun extractUpgradedOriginalStaticFromView(
        view: View,
        controllers: List<Any>,
        drawables: Collection<Drawable>,
        ownKeyedTags: List<Any>,
        hostPkg: String,
        isCancelled: () -> Boolean,
        allowNetworkUpgrade: Boolean
    ): ExtractedMedia? {
        val candidateUrls = LinkedHashSet<String>(16)
        val candidateResIds = LinkedHashSet<String>(6)
        // Prioritize the view's own Fresco DraweeController URLs first so parent/sibling
        // ViewHolder models (e.g. Douyin main post cover or neighboring comment photos) cannot leak in.
        if (controllers.isNotEmpty()) {
            collectUrlsFromFrescoControllers(controllers, candidateUrls, candidateResIds, hostPkg)
        }
        if (controllers.isEmpty() || candidateUrls.none { isLikelyStaticOriginalCandidateUrl(it) }) {
            for (tag in ownKeyedTags) {
                if (isCancelled()) return null
                if (tag is String) {
                    if (isLikelyStaticOriginalCandidateUrl(tag)) candidateUrls += tag
                } else {
                    val visitedTag = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                    scanObjectForContainerOrUrls(tag, 0, visitedTag, candidateUrls, candidateResIds, skipDrawables = true)
                }
            }
            val visitedView = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            scanObjectForContainerOrUrls(view, 0, visitedView, candidateUrls, candidateResIds, skipDrawables = true)
            val visitedDrawables = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            for (d in drawables) {
                if (isCancelled()) return null
                scanObjectForContainerOrUrls(d, 0, visitedDrawables, candidateUrls, candidateResIds, skipDrawables = false)
            }
        }
        if (hostPkg == PKG_COOLAPK && view is android.view.ViewGroup) {
            val previewAct = unwrapHostActivity(view.context)
            val actName = previewAct?.javaClass?.name.orEmpty()
            if (previewAct != null && isCoolApkBigImageActivityName(actName)) {
                val visitedAct = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                scanObjectForContainerOrUrls(previewAct, 0, visitedAct, candidateUrls, candidateResIds, skipDrawables = false)
            }
        }
        // Depth-1 immediate parent keyed-tag fallback for CoolApk/Weibo/Bilibili grid cells (skip Douyin/XHS feed leakage).
        if (candidateUrls.none { isLikelyStaticOriginalCandidateUrl(it) } &&
            hostPkg != PKG_DOUYIN && hostPkg != PKG_DOUYIN_LITE && hostPkg != PKG_XIAOHONGSHU
        ) {
            val parent = view.parent as? View
            if (parent != null) {
                for (tag in collectKeyedTags(parent)) {
                    if (isCancelled()) return null
                    if (tag is String) {
                        if (isLikelyStaticOriginalCandidateUrl(tag)) candidateUrls += tag
                    } else {
                        val visitedParent = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                        scanObjectForContainerOrUrls(tag, 1, visitedParent, candidateUrls, candidateResIds, skipDrawables = true)
                    }
                }
            }
        }

        val upgradedSet = LinkedHashSet<String>(8)
        val prioritizedUpgraded = LinkedHashSet<String>(8)
        val originalUnchanged = LinkedHashSet<String>(8)
        for (raw in candidateUrls) {
            if (!isLikelyStaticOriginalCandidateUrl(raw)) continue
            val upgraded = upgradeThumbnailUrlToOriginal(raw)
            if (upgraded != null) {
                prioritizedUpgraded += upgraded
                upgradedSet += upgraded
            } else if (!staticThumbSuffixRegex.containsMatchIn(raw.substringBefore('?'))) {
                originalUnchanged += raw
            }
        }
        val probeUrls = LinkedHashSet<String>(prioritizedUpgraded.size + originalUnchanged.size)
        probeUrls.addAll(prioritizedUpgraded)
        probeUrls.addAll(originalUnchanged)
        if (probeUrls.isEmpty()) return null

        val localThumbBmp = drawables
            .mapNotNull { (it as? BitmapDrawable)?.bitmap?.takeIf { b -> !b.isRecycled && b.width > 0 && b.height > 0 } }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
        val localThumbW = localThumbBmp?.width ?: 0
        val localThumbH = localThumbBmp?.height ?: 0
        val localThumbArea = localThumbW.toLong() * localThumbH.toLong()
        val localThumbDHash = localThumbBmp?.let { ImageDeduplicator.computeDHash(it) }

        var bestCached: ExtractedMedia? = null
        var bestArea = 0L

        // 0a. Check Coil/Glide disk cache first
        val cacheDirs = collectCoilCacheDirs(view.context)
        if (cacheDirs.isNotEmpty()) {
            for (url in probeUrls) {
                if (isCancelled()) return null
                val isUpgraded = url in upgradedSet
                val variants = when {
                    url.startsWith("https://") -> listOf(url, "http://" + url.removePrefix("https://"))
                    url.startsWith("http://") -> listOf(url, "https://" + url.removePrefix("http://"))
                    else -> listOf(url)
                }
                for (variant in variants) {
                    val hash = runCatching { sha256Hex(variant) }.getOrNull() ?: continue
                    for (dir in cacheDirs) {
                        val body = File(dir, "$hash.1")
                        if (!body.isFile) continue
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        runCatching { BitmapFactory.decodeFile(body.absolutePath, opts) }
                        val area = opts.outWidth.toLong() * opts.outHeight.toLong()
                        val qualifies = area > localThumbArea || (isUpgraded && area >= localThumbArea && area > 0L)
                        if (qualifies && area > bestArea) {
                            val candDHash = ImageDeduplicator.computeDHash(body)
                            if (!ImageDeduplicator.isVisuallyConsistentImageUpgrade(
                                    existingW = localThumbW,
                                    existingH = localThumbH,
                                    existingDHash = localThumbDHash,
                                    candidateW = opts.outWidth,
                                    candidateH = opts.outHeight,
                                    candidateDHash = candDHash
                                )
                            ) {
                                continue
                            }
                            inspectStaticOriginalFile(body)?.let { media ->
                                bestCached = media
                                bestArea = area
                            }
                        }
                    }
                }
            }
        }

        // 0a (cont.). Check Fresco v2.ols100.1 disk cache for upgraded original URLs
        val frescoRoots = if (controllers.isNotEmpty()) findFrescoCacheRoots(view.context) else emptyList()
        if (frescoRoots.isNotEmpty()) {
            for (url in probeUrls) {
                if (isCancelled()) return null
                val isUpgraded = url in upgradedSet
                val baseVariants = if ('?' in url) listOf(url, url.substringBefore('?')) else listOf(url)
                for (variant in baseVariants) {
                    val resId = runCatching { frescoResourceId(variant) }.getOrNull() ?: continue
                    val subdir = abs(resId.hashCode() % 100)
                    val relPath = "v2.ols100.1/$subdir/$resId.cnt"
                    for (root in frescoRoots) {
                        val candidate = File(root, relPath)
                        if (!candidate.isFile) continue
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        runCatching { BitmapFactory.decodeFile(candidate.absolutePath, opts) }
                        val area = opts.outWidth.toLong() * opts.outHeight.toLong()
                        val qualifies = area > localThumbArea || (isUpgraded && area >= localThumbArea && area > 0L)
                        if (qualifies && area > bestArea) {
                            val candDHash = ImageDeduplicator.computeDHash(candidate)
                            if (!ImageDeduplicator.isVisuallyConsistentImageUpgrade(
                                    existingW = localThumbW,
                                    existingH = localThumbH,
                                    existingDHash = localThumbDHash,
                                    candidateW = opts.outWidth,
                                    candidateH = opts.outHeight,
                                    candidateDHash = candDHash
                                )
                            ) {
                                continue
                            }
                            inspectStaticOriginalFile(candidate)?.let { media ->
                                bestCached = media
                                bestArea = area
                            }
                        }
                    }
                }
            }
        }

        if (bestCached != null && bestArea > localThumbArea) return bestCached

        // 0b. Confirmed capture network original fetch (up to 3 unique URLs; zero recompression).
        if (!allowNetworkUpgrade || isCancelled()) return bestCached
        var attempts = 0
        for (url in probeUrls) {
            if (isCancelled() || attempts >= 3) break
            attempts++
            val bytes = downloadOriginalStaticBytes(url, isCancelled) ?: continue
            val ext = detectStaticOriginalImageExt(bytes) ?: continue
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }
            val maxSide = max(opts.outWidth, opts.outHeight)
            val minSide = min(opts.outWidth, opts.outHeight)
            val area = opts.outWidth.toLong() * opts.outHeight.toLong()
            val isBetter = area > localThumbArea ||
                localThumbArea == 0L ||
                (url in upgradedSet && bytes.isNotEmpty() && area >= localThumbArea)
            if (maxSide >= MIN_STATIC_LONG_SIDE && minSide >= MIN_STATIC_SHORT_SIDE && isBetter) {
                val candDHash = ImageDeduplicator.computeDHash(bytes)
                if (!ImageDeduplicator.isVisuallyConsistentImageUpgrade(
                        existingW = localThumbW,
                        existingH = localThumbH,
                        existingDHash = localThumbDHash,
                        candidateW = opts.outWidth,
                        candidateH = opts.outHeight,
                        candidateDHash = candDHash
                    )
                ) {
                    continue
                }
                return ExtractedMedia(ext, bytes)
            }
        }
        return bestCached
    }

    private fun downloadOriginalStaticBytes(url: String, isCancelled: () -> Boolean): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as? HttpURLConnection) ?: return null
            conn.connectTimeout = 2500
            conn.readTimeout = 4000
            conn.instanceFollowRedirects = true
            resolveOriginalFetchReferer(url)?.let { ref ->
                conn.setRequestProperty("Referer", ref)
            }
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Mobile Safari/537.36")
            if (conn.responseCode !in 200..299) return null
            val declaredLen = conn.contentLengthLong
            if (declaredLen > MAX_STATIC_ORIGINAL_BYTES) return null
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (!isCancelled()) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_STATIC_ORIGINAL_BYTES) return null
                    out.write(buf, 0, n)
                }
                if (isCancelled() || total < MIN_STATIC_ORIGINAL_BYTES) null else out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun collectCoilCacheDirs(ctx: Context?): List<File> {
        if (ctx == null) return emptyList()
        val appCtx = ctx.applicationContext ?: ctx
        val candidates = ArrayList<File>(4)
        appCtx.cacheDir?.let { candidates += File(it, "image_cache") }
        appCtx.externalCacheDir?.let { candidates += File(it, "image_cache") }
        appCtx.cacheDir?.let { candidates += File(it, "image_manager_disk_cache") }
        return candidates.filter { it.isDirectory }
    }

    private fun lookupCoilImageCacheByUrls(
        ctx: Context?,
        urls: Set<String>,
        hostPkg: String,
        viewW: Int = 0,
        viewH: Int = 0
    ): DiskContainerHit? {
        if (urls.isEmpty()) return null
        val cacheDirs = collectCoilCacheDirs(ctx)
        if (cacheDirs.isEmpty()) return null
        var fallback: DiskContainerHit? = null
        val gifStems = LinkedHashSet<String>(4)
        for (url in urls) {
            val variants = if (hostPkg == PKG_COOLAPK) normalizeCoolapkGifUrlVariants(url) else listOf(url)
            for (v in variants) {
                if (v.contains(".gif", ignoreCase = true)) {
                    val stem = v.substringBefore('?').substringAfterLast('/').substringBefore(".gif")
                    if (stem.length >= 6) gifStems += stem
                }
                val hash = runCatching { sha256Hex(v) }.getOrNull() ?: continue
                for (dir in cacheDirs) {
                    val body = File(dir, "$hash.1")
                    if (!body.isFile) continue
                    val hit = inspectContainerFile(body, "coil-cache:${v.take(40)}", viewW, viewH) ?: continue
                    if (hit.format == "gif") return hit
                    if (fallback == null) fallback = hit
                }
            }
        }
        // Fallback: scan up to 120 most-recent Coil .0 metadata headers for matching CoolApk GIF filename stem
        if (hostPkg == PKG_COOLAPK && gifStems.isNotEmpty()) {
            for (dir in cacheDirs) {
                if (dir.name != "image_cache") continue
                val metas = dir.listFiles { f -> f.isFile && f.name.endsWith(".0") && f.length() in 1..4096L }
                    ?.sortedByDescending { it.lastModified() }
                    ?.take(120) ?: continue
                for (meta in metas) {
                    val headerText = runCatching { meta.readText(Charsets.UTF_8) }.getOrNull() ?: continue
                    if (gifStems.none { headerText.contains(it, ignoreCase = true) }) continue
                    val body = File(dir, meta.name.removeSuffix(".0") + ".1")
                    if (!body.isFile) continue
                    val hit = inspectContainerFile(body, "coil-cache-meta:${meta.name.take(12)}", viewW, viewH) ?: continue
                    if (hit.format == "gif") return hit
                    if (fallback == null) fallback = hit
                }
            }
        }
        return fallback
    }

    private fun lookupRecentCoolapkCoilGif(ctx: Context?, viewW: Int, viewH: Int): DiskContainerHit? {
        val now = System.currentTimeMillis()
        for (dir in collectCoilCacheDirs(ctx)) {
            if (dir.name != "image_cache") continue
            val bodies = dir.listFiles { f ->
                f.isFile && f.name.endsWith(".1") && f.length() in 1024L..MAX_MEDIA_BYTES &&
                    (now - f.lastModified()) <= 60_000L
            }?.sortedByDescending { it.lastModified() }?.take(24) ?: continue
            for (body in bodies) {
                val hit = inspectContainerFile(body, "coil-cache-recent:${body.name.take(12)}", viewW, viewH) ?: continue
                if (hit.format == "gif") return hit
            }
        }
        return null
    }

    private fun lookupFrescoCandidates(
        urls: Set<String>,
        resourceIds: Set<String>,
        roots: List<File>,
        viewW: Int = 0,
        viewH: Int = 0
    ): DiskContainerHit? {
        var fallback: DiskContainerHit? = null
        fun consider(hit: DiskContainerHit?): DiskContainerHit? {
            if (hit == null) return null
            if (hit.format == "gif") return hit
            if (fallback == null) fallback = hit
            return null
        }

        for (url in urls) {
            val variants = if ('?' in url) {
                listOf(url, url.substringBefore('?'))
            } else {
                listOf(url)
            }
            for (variant in variants) {
                val resId = runCatching { frescoResourceId(variant) }.getOrNull() ?: continue
                val subdir = abs(resId.hashCode() % 100)
                val relPath = "v2.ols100.1/$subdir/$resId.cnt"
                for (root in roots) {
                    val candidate = File(root, relPath)
                    consider(inspectContainerFile(candidate, "fresco-url:${url.take(40)}", viewW, viewH))?.let { return it }
                }
            }
        }

        // Also match explicit 27-char resourceIds against all frescoRoots
        for (resId in resourceIds) {
            val subdir = abs(resId.hashCode() % 100)
            val relPath = "v2.ols100.1/$subdir/$resId.cnt"
            for (root in roots) {
                val candidate = File(root, relPath)
                consider(inspectContainerFile(candidate, "fresco-resid:${resId.take(12)}", viewW, viewH))?.let { return it }
            }
        }

        return fallback
    }

    private fun extractFadeLayerVisibility(
        drawable: Any,
        layerCount: Int
    ): Pair<BooleanArray?, IntArray?> {
        if (layerCount <= 0) return null to null
        var isLayerOn: BooleanArray? = null
        var alphas: IntArray? = null
        var cur: Class<*>? = drawable.javaClass
        var steps = 0
        while (cur != null && !cur.name.startsWith("android.") && steps < 4) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                when (field.type) {
                    BooleanArray::class.java -> if (isLayerOn == null) {
                        val arr = runCatching {
                            field.isAccessible = true
                            field.get(drawable) as? BooleanArray
                        }.getOrNull()
                        if (arr != null && arr.size == layerCount) {
                            isLayerOn = arr
                        }
                    }

                    IntArray::class.java -> if (alphas == null) {
                        val arr = runCatching {
                            field.isAccessible = true
                            field.get(drawable) as? IntArray
                        }.getOrNull()
                        if (arr != null && arr.size == layerCount && arr.all { it in 0..255 }) {
                            // Prefer mAlphas (or arrays with at least one visible layer) over mStartAlphas
                            val fName = field.name
                            if (fName == "mAlphas" || (fName != "mStartAlphas" && arr.any { it > 0 })) {
                                alphas = arr
                            }
                        }
                    }
                }
            }
            cur = cur.superclass
            steps++
        }
        return isLayerOn to alphas
    }

    fun isLoadedStaticImageView(view: View): Boolean {
        if (view is android.view.ViewGroup) return false
        if (isLikelyAnimatedViewClass(view.javaClass)) return false
        val iv = view as? ImageView ?: return false
        val rootDrawable = iv.drawable ?: return false
        val ownKeyedTags = collectKeyedTags(view)
        val controllerPair = findControllerInfo(view, ownKeyedTags)
        val isFresco = controllerPair.controllers.isNotEmpty() || controllerPair.holders.isNotEmpty()
        val controllerDrawables = ArrayList<Drawable>(4)
        for (ctrl in controllerPair.controllers) {
            collectControllerDrawables(ctrl).forEach { extra ->
                controllerDrawables.addAll(collectUnwrappedDrawables(extra, isFrescoHierarchy = true))
            }
        }
        val unwrapped = collectUnwrappedDrawables(rootDrawable, isFrescoHierarchy = isFresco)
        if (unwrapped.any { isAnimatedMultiFrameCandidate(it) || (it is Animatable && !isLikelyLoadingOrPlaceholderClass(it.javaClass)) }) {
            return false
        }
        if (isFrescoControllerHoldingStaticImage(controllerPair.controllers, controllerDrawables, unwrapped)) {
            return true
        }
        if (unwrapped.isEmpty()) return false
        return unwrapped.any { d ->
            d is BitmapDrawable && d.bitmap != null && !d.bitmap.isRecycled && d.alpha > 0 && d.isVisible
        }
    }

    private fun isFrescoControllerHoldingStaticImage(
        controllers: List<Any>,
        controllerDrawables: List<Drawable>,
        viewDrawables: Collection<Drawable> = emptyList()
    ): Boolean {
        val hasAnimatedDrawable = controllerDrawables.any {
            isAnimatedMultiFrameCandidate(it) || (it is Animatable && !isLikelyLoadingOrPlaceholderClass(it.javaClass))
        } || viewDrawables.any {
            isAnimatedMultiFrameCandidate(it) || (it is Animatable && !isLikelyLoadingOrPlaceholderClass(it.javaClass))
        }
        if (hasAnimatedDrawable) return false

        var foundStaticBitmapField = false
        for (ctrl in controllers) {
            var cur: Class<*>? = ctrl.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(ctrl)
                    }.getOrNull() ?: continue
                    val clsName = value.javaClass.name
                    if (isAnimatedControllerValueClassName(clsName)) {
                        return false
                    }
                    if (clsName.contains("StaticBitmap")) {
                        foundStaticBitmapField = true
                    }
                    if (clsName.contains("CloseableReference")) {
                        val refTarget = runCatching {
                            XposedReflect.callMethod(value, "get")
                        }.getOrNull()
                        val targetClsName = refTarget?.javaClass?.name.orEmpty()
                        if (isAnimatedControllerValueClassName(targetClsName)) {
                            return false
                        }
                        if (targetClsName.contains("StaticBitmap")) {
                            foundStaticBitmapField = true
                        }
                    }
                }
                cur = cur.superclass
                steps++
            }
        }
        if (foundStaticBitmapField) return true
        val hasStaticControllerBitmap = controllerDrawables.any { d ->
            d is BitmapDrawable && d !is Animatable && d.bitmap != null && !d.bitmap.isRecycled
        }
        if (hasStaticControllerBitmap) return true
        if (controllers.isNotEmpty()) {
            val hasStaticViewBitmap = viewDrawables.any { d ->
                d is BitmapDrawable && d !is Animatable && d.bitmap != null && !d.bitmap.isRecycled &&
                    d.alpha > 0 && d.isVisible
            }
            if (hasStaticViewBitmap) return true
        }
        return false
    }

    internal fun isAnimatedControllerValueClassName(clsName: String): Boolean {
        if (clsName.isBlank()) return false
        return clsName.contains("AnimatedImage", ignoreCase = true) ||
            clsName.contains("AnimatedDrawable", ignoreCase = true) ||
            clsName.contains("GifDrawable", ignoreCase = true) ||
            clsName.contains("WebPImage", ignoreCase = true) ||
            clsName.contains("AnimatedHeif", ignoreCase = true) ||
            clsName.contains("HeifSequence", ignoreCase = true) ||
            clsName.contains("HeisImage", ignoreCase = true) ||
            clsName.contains("AnimatedAvif", ignoreCase = true)
    }

    internal fun selectFadeDrawableLayerIndices(
        layerCount: Int,
        isFrescoFade: Boolean,
        isLayerOn: BooleanArray?,
        alphas: IntArray?
    ): List<Int> {
        if (layerCount <= 0) return emptyList()
        val capped = min(layerCount, 8)
        if (isFrescoFade && layerCount >= 4) {
            val actualIdx = 2
            val on = isLayerOn == null || (actualIdx < isLayerOn.size && isLayerOn[actualIdx])
            val alphaOk = alphas == null || (actualIdx < alphas.size && alphas[actualIdx] > 0)
            return if (on && alphaOk) listOf(actualIdx) else emptyList()
        }
        val order = ArrayList<Int>(capped)
        if (capped > 2) order += 2
        for (i in 0 until capped) {
            if (i != 2) order += i
        }
        return order.filter { idx ->
            val on = isLayerOn == null || idx >= isLayerOn.size || isLayerOn[idx]
            val alphaOk = alphas == null || idx >= alphas.size || alphas[idx] > 0
            on && alphaOk
        }
    }

    private fun collectUnwrappedDrawables(
        root: Drawable?,
        isFrescoHierarchy: Boolean = false
    ): List<Drawable> {
        if (root == null) return emptyList()
        val result = ArrayList<Drawable>(8)
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun visit(d: Drawable?, depth: Int) {
            if (d == null || depth > 6 || !seen.add(d)) return
            if (isLikelyLoadingOrPlaceholderClass(d.javaClass)) return

            val dClsName = d.javaClass.name
            val isFrescoFade = isFrescoHierarchy ||
                dClsName.contains("fresco", ignoreCase = true) ||
                dClsName.contains("FadeDrawable", ignoreCase = true)
            val layerCount = runCatching { XposedReflect.callMethod(d, "getNumberOfLayers") as? Int }
                .getOrNull() ?: 0
            val isFrescoMultiLayerFade = isFrescoFade && layerCount >= 4
            if (!isFrescoMultiLayerFade) {
                result += d
            }

            if (d is DrawableWrapper) {
                visit(d.drawable, depth + 1)
            }
            if (d is DrawableContainer) {
                visit(d.current, depth + 1)
            }
            if (d is LayerDrawable) {
                for (i in 0 until d.numberOfLayers) {
                    visit(d.getDrawable(i), depth + 1)
                }
            }

            var handledMultiLayer = false
            if (layerCount > 0) {
                handledMultiLayer = true
                val (isLayerOn, alphas) = extractFadeLayerVisibility(d, layerCount)
                val selected = selectFadeDrawableLayerIndices(layerCount, isFrescoFade, isLayerOn, alphas)
                for (i in selected) {
                    runCatching { XposedReflect.callMethod(d, "getDrawable", i) as? Drawable }
                        .getOrNull()?.let { child ->
                            if (child.alpha > 0 && (!isFrescoMultiLayerFade || child.isVisible)) {
                                visit(child, depth + 1)
                            }
                        }
                }
            }

            if (!handledMultiLayer) {
                runCatching { XposedReflect.callMethod(d, "getCurrent") as? Drawable }
                    .getOrNull()?.let { visit(it, depth + 1) }
                runCatching { XposedReflect.callMethod(d, "getDrawable") as? Drawable }
                    .getOrNull()?.let { visit(it, depth + 1) }
                runCatching { XposedReflect.callMethod(d, "getCurrDrawable") as? Drawable }
                    .getOrNull()?.let { visit(it, depth + 1) }
                var cls: Class<*>? = d.javaClass
                var steps = 0
                while (cls != null && !cls.name.startsWith("android.") && steps < 3) {
                    for (field in cls.declaredFields) {
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                        val value = runCatching {
                            field.isAccessible = true
                            field.get(d)
                        }.getOrNull() ?: continue
                        if (value is Drawable) {
                            visit(value, depth + 1)
                        } else if (value is Array<*>) {
                            // Obfuscated FadeDrawable.mLayers: respect Fresco actual-image index 2 & mIsLayerOn/mAlphas
                            val isDrawableArray = value.any { it is Drawable }
                            if (!isDrawableArray) continue
                            if (value.size >= 4) {
                                val (isLayerOn, alphas) = extractFadeLayerVisibility(d, value.size)
                                val selected = selectFadeDrawableLayerIndices(
                                    layerCount = value.size,
                                    isFrescoFade = isFrescoFade,
                                    isLayerOn = isLayerOn,
                                    alphas = alphas
                                )
                                for (idx in selected) {
                                    val child = value.getOrNull(idx) as? Drawable ?: continue
                                    if (child.alpha > 0 && (!isFrescoFade || child.isVisible)) {
                                        visit(child, depth + 1)
                                    }
                                }
                            } else {
                                for (item in value.take(8)) {
                                    if (item is Drawable && item.alpha > 0) visit(item, depth + 1)
                                }
                            }
                        }
                    }
                    cls = cls.superclass
                    steps++
                }
            }
        }

        visit(root, 0)
        return result
    }

    private fun extractFromQqUrlDrawable(drawable: Drawable): DiskContainerHit? {
        val tag = "qq-drawable:${drawable.javaClass.simpleName}"
        runCatching {
            val file = XposedReflect.callMethod(drawable, "getFileInLocal") as? File
            inspectContainerFile(file, tag)?.let { return it }
        }
        val curr = runCatching {
            XposedReflect.callMethod(drawable, "getCurrDrawable")
        }.getOrNull() ?: drawable

        for (fieldName in listOf("mFile", "mSrcGifFile", "mCacheFile")) {
            val f = runCatching { XposedReflect.getObjectField(curr, fieldName) as? File }.getOrNull()
            inspectContainerFile(f, tag)?.let { return it }
        }
        runCatching { XposedReflect.callMethod(curr, "getImage") }
            .getOrNull()?.let { img ->
                for (fieldName in listOf("mFile", "mSrcGifFile", "mCacheFile")) {
                    val f = runCatching { XposedReflect.getObjectField(img, fieldName) as? File }.getOrNull()
                    inspectContainerFile(f, tag)?.let { return it }
                }
            }
        for (holderName in listOf("mImage", "mGifImage", "mAbstractGifImage")) {
            val holder = runCatching { XposedReflect.getObjectField(curr, holderName) }.getOrNull() ?: continue
            for (fieldName in listOf("mFile", "mSrcGifFile", "mCacheFile")) {
                val f = runCatching { XposedReflect.getObjectField(holder, fieldName) as? File }.getOrNull()
                inspectContainerFile(f, tag)?.let { return it }
            }
            val path = runCatching { XposedReflect.getObjectField(holder, "mPath") as? String }.getOrNull()
            inspectContainerPath(path, tag)?.let { return it }
        }
        return null
    }

    internal fun extractFromGlideOrGifDrawable(drawable: Drawable): DiskContainerHit? {
        val tag = "glide-or-gif:${drawable.javaClass.simpleName}"
        runCatching {
            val buf = XposedReflect.callMethod(drawable, "getBuffer") as? ByteBuffer
            inspectContainerBuffer(buf, tag)?.let { return it }
        }
        // penfeizhou FrameAnimationDrawable / APNGDrawable / WebPDrawable / GifDrawable
        extractFromPenfeizhouDrawable(drawable, tag)?.let { return it }

        val state = drawable.constantState
        if (state != null) {
            val mGif = runCatching { XposedReflect.getObjectField(state, "mGif") }.getOrNull()
            if (mGif != null) {
                for (fieldName in listOf("mFile", "mSrcGifFile", "mCacheFile")) {
                    val f = runCatching { XposedReflect.getObjectField(mGif, fieldName) as? File }.getOrNull()
                    inspectContainerFile(f, tag)?.let { return it }
                }
            }
            val frameLoader = runCatching { XposedReflect.getObjectField(state, "frameLoader") }.getOrNull()
            if (frameLoader != null) {
                for (decoderName in listOf("gifDecoder", "webpDecoder")) {
                    val decoder = runCatching { XposedReflect.getObjectField(frameLoader, decoderName) }.getOrNull()
                        ?: continue
                    for (fieldName in listOf("rawData", "data", "mData")) {
                        val buf = runCatching { XposedReflect.getObjectField(decoder, fieldName) as? ByteBuffer }.getOrNull()
                        inspectContainerBuffer(buf, tag)?.let { return it }
                    }
                }
            }
        }

        // Obfuscation-resilient bounded type-based scan over drawable & drawable.constantState
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        scanDrawableForRawContainer(drawable, depth = 0, visited = visited, tag = "$tag:scan")?.let { return it }
        if (state != null) {
            scanDrawableForRawContainer(state, depth = 0, visited = visited, tag = "$tag:state-scan")?.let { return it }
        }
        return null
    }

    private fun extractFromPenfeizhouDrawable(drawable: Drawable, tag: String): DiskContainerHit? {
        val decoder = runCatching {
            XposedReflect.getObjectField(drawable, "frameSeqDecoder")
        }.getOrNull() ?: return null
        val loader = runCatching {
            XposedReflect.getObjectField(decoder, "mLoader")
        }.getOrNull() ?: return null
        val pTag = "$tag:penfeizhou"
        for (fieldName in listOf("mFile", "file")) {
            val f = runCatching { XposedReflect.getObjectField(loader, fieldName) as? File }.getOrNull()
            inspectContainerFile(f, pTag)?.let { return it }
        }
        for (fieldName in listOf("mBuffer", "mByteBuffer", "buffer")) {
            val b = runCatching { XposedReflect.getObjectField(loader, fieldName) as? ByteBuffer }.getOrNull()
            inspectContainerBuffer(b, pTag)?.let { return it }
        }
        for (fieldName in listOf("mBytes", "bytes", "mData")) {
            val arr = runCatching { XposedReflect.getObjectField(loader, fieldName) as? ByteArray }.getOrNull()
            inspectContainerBytes(arr ?: continue, pTag)?.let { return it }
        }
        // Fallback: bounded scan on mLoader for obfuscated File/ByteBuffer/ByteArray fields
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        return scanDrawableForRawContainer(loader, depth = 2, visited = visited, tag = pTag)
    }

    private fun shouldSkipDrawableContainerScan(obj: Any): Boolean {
        if (obj is View || obj is Context || obj is Paint || obj is Bitmap ||
            obj is Matrix || obj is Rect || obj is RectF || obj is Path ||
            obj is ColorFilter || obj is Region
        ) {
            return true
        }
        val clsName = obj.javaClass.name
        return clsName.startsWith("android.") || clsName.startsWith("java.lang.")
    }

    internal fun scanDrawableForRawContainer(
        rawObj: Any?,
        depth: Int = 0,
        visited: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()),
        tag: String = "test"
    ): DiskContainerHit? {
        if (rawObj == null || depth > 3 || visited.size >= 64) return null
        val obj = when (rawObj) {
            is Reference<*> -> rawObj.get() ?: return null
            is AtomicReference<*> -> rawObj.get() ?: return null
            is Lazy<*> -> if (rawObj.isInitialized()) runCatching { rawObj.value }.getOrNull() ?: return null else return null
            else -> rawObj
        }
        if (!visited.add(obj)) return null
        if (obj is File) return inspectContainerFile(obj, tag)
        if (obj is ByteBuffer) return inspectContainerBuffer(obj, tag)
        if (obj is ByteArray) return inspectContainerBytes(obj, tag)
        if (depth > 0 && shouldSkipDrawableContainerScan(obj)) return null

        // Check zero-arg getBuffer() / getData() methods returning ByteBuffer or ByteArray
        for (methodName in listOf("getBuffer", "getData")) {
            val res = runCatching { XposedReflect.callMethod(obj, methodName) }.getOrNull()
            when (res) {
                is ByteBuffer -> inspectContainerBuffer(res, "$tag:$methodName")?.let { return it }
                is ByteArray -> inspectContainerBytes(res, "$tag:$methodName")?.let { return it }
            }
        }

        var cur: Class<*>? = obj.javaClass
        var steps = 0
        while (cur != null &&
            cur != Any::class.java &&
            !cur.name.startsWith("android.") &&
            !cur.name.startsWith("java.lang.") &&
            steps < 4
        ) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val valObj = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                when (valObj) {
                    is File -> inspectContainerFile(valObj, "$tag:${field.name}")?.let { return it }
                    is ByteBuffer -> inspectContainerBuffer(valObj, "$tag:${field.name}")?.let { return it }
                    is ByteArray -> inspectContainerBytes(valObj, "$tag:${field.name}")?.let { return it }
                    else -> {
                        if (depth < 3 && !shouldSkipDrawableContainerScan(valObj)) {
                            scanDrawableForRawContainer(valObj, depth + 1, visited, tag)?.let { return it }
                        }
                    }
                }
            }
            cur = cur.superclass
            steps++
        }
        return null
    }

    private fun extractFromFrescoController(
        view: View,
        controller: Any,
        drawables: Collection<Drawable>,
        candidateUrls: MutableSet<String>,
        candidateResourceIds: MutableSet<String>
    ): DiskContainerHit? {
        val tag = "fresco-ctrl:${controller.javaClass.simpleName}"

        // 1. Collect ImageRequest(s): unobfuscated + DEX-verified obfuscated fields (y/v/n)
        val imageRequests = ArrayList<Any>(2)
        runCatching { XposedReflect.callMethod(controller, "getImageRequest") }.getOrNull()?.let {
            imageRequests += it
        }
        for (fname in listOf("mImageRequest", "y", "v", "n")) {
            val v = runCatching { XposedReflect.getObjectField(controller, fname) }.getOrNull() ?: continue
            if (v.javaClass.name.endsWith("ImageRequest") && v !in imageRequests) {
                imageRequests += v
            }
        }
        if (imageRequests.isEmpty()) {
            var cur: Class<*>? = controller.javaClass
            var steps = 0
            while (cur != null && cur != Any::class.java && steps < 4) {
                for (field in cur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers)) continue
                    if (field.type.name.endsWith("ImageRequest")) {
                        val v = runCatching {
                            field.isAccessible = true
                            field.get(controller)
                        }.getOrNull()
                        if (v != null && v !in imageRequests) imageRequests += v
                    }
                }
                cur = cur.superclass
                steps++
            }
        }

        for (imageRequest in imageRequests) {
            // Source file (getSourceFile or Douyin obfuscated ImageRequest.LJFF)
            runCatching { XposedReflect.callMethod(imageRequest, "getSourceFile") as? File }
                .getOrNull()?.let { f -> inspectContainerFile(f, tag)?.let { return it } }
            runCatching { XposedReflect.getObjectField(imageRequest, "LJFF") as? File }
                .getOrNull()?.let { f -> inspectContainerFile(f, tag)?.let { return it } }

            // Source URI(s): getSourceUri(), LIZIZ, LIZJ, LIZLLL (multi-URL list)
            val uris = ArrayList<Uri>(4)
            runCatching { XposedReflect.callMethod(imageRequest, "getSourceUri") as? Uri }
                .getOrNull()?.let { uris += it }
            for (uField in listOf("LIZIZ", "LIZJ")) {
                runCatching { XposedReflect.getObjectField(imageRequest, uField) as? Uri }
                    .getOrNull()?.let { if (it !in uris) uris += it }
            }
            runCatching { XposedReflect.getObjectField(imageRequest, "LIZLLL") as? List<*> }
                .getOrNull()?.forEach { item ->
                    when (item) {
                        is Uri -> if (item !in uris) uris += item
                        is String -> recordUrlOrResourceId(item, candidateUrls, candidateResourceIds)
                    }
                }
            for (uri in uris) {
                if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                    inspectContainerPath(uri.path, tag)?.let { return it }
                } else {
                    recordUrlOrResourceId(uri.toString(), candidateUrls, candidateResourceIds)
                }
            }

            queryFrescoDiskCache(view.javaClass.classLoader, imageRequest, tag)?.let { return it }
        }

        // 2. Collect CacheKey URI strings (PipelineDraweeController.M / IMPipelineDraweeController.H)
        var cur: Class<*>? = controller.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && steps < 4) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val tName = field.type.name
                if (tName.contains("CacheKey")) {
                    val ck = runCatching {
                        field.isAccessible = true
                        field.get(controller)
                    }.getOrNull() ?: continue
                    runCatching { XposedReflect.callMethod(ck, "getUriString") as? String }
                        .getOrNull()?.let { recordUrlOrResourceId(it, candidateUrls, candidateResourceIds) }
                    runCatching { ck.toString() }
                        .getOrNull()?.let { recordUrlOrResourceId(it, candidateUrls, candidateResourceIds) }
                }
            }
            cur = cur.superclass
            steps++
        }

        // 3. Fetched CloseableReference (mFetchedImage / AbstractDraweeController.v / IMAbstractDraweeController.s / Slc.k)
        val checkedCloseables = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        for (fName in listOf("mFetchedImage", "v", "s", "k")) {
            val fetched = runCatching { XposedReflect.getObjectField(controller, fName) }.getOrNull() ?: continue
            if (fetched.javaClass.name.contains("CloseableReference") && checkedCloseables.add(fetched)) {
                val closeable = runCatching { XposedReflect.callMethod(fetched, "get") }.getOrNull() ?: fetched
                extractFromFrescoCloseable(closeable, tag)?.let { return it }
            }
        }
        // Fallback: scan up to 4 superclasses for obfuscated CloseableReference fields (e.g. newer Douyin IM).
        run {
            var refCur: Class<*>? = controller.javaClass
            var refSteps = 0
            while (refCur != null && refCur != Any::class.java && refSteps < 4) {
                for (field in refCur.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(controller)
                    }.getOrNull() ?: continue
                    if (value.javaClass.name.contains("CloseableReference") && checkedCloseables.add(value)) {
                        val closeable = runCatching { XposedReflect.callMethod(value, "get") }.getOrNull() ?: value
                        extractFromFrescoCloseable(closeable, "$tag:${field.name}")?.let { return it }
                    }
                }
                refCur = refCur.superclass
                refSteps++
            }
        }

        // 4. AnimationBackend closeable raw bytes (if present)
        for (d in drawables) {
            val backend = getAnimationBackend(d) ?: continue
            extractFromFrescoCloseable(backend, "fresco-backend:${d.javaClass.simpleName}")?.let { return it }
        }
        return null
    }

    private fun queryFrescoDiskCache(cl: ClassLoader?, imageRequest: Any, tag: String): DiskContainerHit? {
        if (cl == null) return null
        return runCatching {
            val factoryClass = XposedReflect.findClass("com.facebook.imagepipeline.core.ImagePipelineFactory", cl)
            val factory = XposedReflect.callStaticMethod(factoryClass, "getInstance") ?: return null
            val keyFactoryClass = XposedReflect.findClass("com.facebook.imagepipeline.cache.DefaultCacheKeyFactory", cl)
            val keyFactory = XposedReflect.callStaticMethod(keyFactoryClass, "getInstance") ?: return null
            val cacheKey = XposedReflect.callMethod(keyFactory, "getEncodedCacheKey", imageRequest, null)
                ?: return null

            for (cacheMethod in listOf("getMainFileCache", "getSmallImageFileCache")) {
                val diskCache = runCatching { XposedReflect.callMethod(factory, cacheMethod) }.getOrNull() ?: continue
                val resource = runCatching { XposedReflect.callMethod(diskCache, "getResource", cacheKey) }.getOrNull()
                    ?: continue
                val file = runCatching { XposedReflect.callMethod(resource, "getFile") as? File }.getOrNull()
                inspectContainerFile(file, "$tag:$cacheMethod")?.let { return it }
            }
            // Also probe custom Fresco disk caches (used by Douyin IM / emoji caches).
            val customCacheMaps = ArrayList<Map<*, *>>(2)
            (runCatching { XposedReflect.callMethod(factory, "getCustomImageDiskCacheMap") }.getOrNull() as? Map<*, *>)
                ?.let { customCacheMaps += it }
            if (customCacheMaps.isEmpty()) {
                for (field in factory.javaClass.declaredFields) {
                    if (Modifier.isStatic(field.modifiers)) continue
                    if (!Map::class.java.isAssignableFrom(field.type)) continue
                    val m = runCatching {
                        field.isAccessible = true
                        field.get(factory) as? Map<*, *>
                    }.getOrNull() ?: continue
                    if (m.values.any { it != null && it.javaClass.name.contains("FileCache") }) {
                        customCacheMaps += m
                    }
                }
            }
            for (cacheMap in customCacheMaps) {
                for ((k, diskCache) in cacheMap) {
                    if (diskCache == null) continue
                    val resource = runCatching { XposedReflect.callMethod(diskCache, "getResource", cacheKey) }.getOrNull()
                        ?: continue
                    val file = runCatching { XposedReflect.callMethod(resource, "getFile") as? File }.getOrNull()
                    inspectContainerFile(file, "$tag:custom:$k")?.let { return it }
                }
            }
            null
        }.getOrNull()
    }

    private fun extractFromFrescoCloseable(target: Any, tag: String): DiskContainerHit? {
        val animResult = runCatching { XposedReflect.callMethod(target, "getImageResult") }.getOrNull() ?: target
        val animImage = runCatching { XposedReflect.callMethod(animResult, "getImage") }.getOrNull() ?: animResult
        for (fieldName in listOf("mNativePtr", "mEncodedBytes", "mData")) {
            val value = runCatching { XposedReflect.getObjectField(animImage, fieldName) }.getOrNull()
            if (value is ByteBuffer) {
                inspectContainerBuffer(value, tag)?.let { return it }
            } else if (value is ByteArray) {
                inspectContainerBytes(value, tag)?.let { return it }
            }
        }
        // Fallback: scan up to 2 superclasses of animImage for raw encoded ByteBuffer/ByteArray fields.
        var cur: Class<*>? = animImage.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 2) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val t = field.type
                if (t != ByteBuffer::class.java && t != ByteArray::class.java) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(animImage)
                }.getOrNull() ?: continue
                if (value is ByteBuffer) {
                    inspectContainerBuffer(value, "$tag:${field.name}")?.let { return it }
                } else if (value is ByteArray) {
                    inspectContainerBytes(value, "$tag:${field.name}")?.let { return it }
                }
            }
            cur = cur.superclass
            steps++
        }
        return null
    }

    // ---- Tier 2: Live Animated Drawable Frame Rendering -> GIF89a ----

    private fun isAnimatedMultiFrameCandidate(drawable: Drawable): Boolean {
        val cls = drawable.javaClass
        val clsName = cls.name
        if (isOpaqueWeChatWxgfClassName(clsName) || isLikelyLoadingOrPlaceholderClass(cls)) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && drawable is AnimatedImageDrawable) {
            return true
        }
        val backend = getAnimationBackend(drawable)
        if (backend != null) {
            val count = callIntMethod(backend, "getFrameCount") ?: callIntMethod(drawable, "getFrameCount") ?: 0
            if (count >= 2) return true
        }
        if (clsName.contains("AnimatedDrawable") ||
            clsName.contains("GifDrawable") ||
            clsName.contains("WebpDrawable") ||
            clsName.contains("APNGDrawable") ||
            clsName.contains("FrameAnimationDrawable") ||
            clsName.contains("MovieDrawable") ||
            clsName.contains("MMGIFDrawable")
        ) {
            val count = callIntMethod(drawable, "getFrameCount") ?: 0
            if (count >= 2) return true
        }
        return false
    }

    private fun getAnimationBackend(drawable: Drawable): Any? {
        val direct = runCatching { XposedReflect.callMethod(drawable, "getAnimationBackend") }.getOrNull()
            ?: runCatching { XposedReflect.getObjectField(drawable, "mAnimationBackend") }.getOrNull()
        if (direct != null) return direct
        if (drawable !is Animatable && !drawable.javaClass.name.contains("AnimatedDrawable")) return null
        var cur: Class<*>? = drawable.javaClass
        var steps = 0
        while (cur != null && cur != Any::class.java && !cur.name.startsWith("android.") && steps < 2) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val candidate = runCatching {
                    field.isAccessible = true
                    field.get(drawable)
                }.getOrNull() ?: continue
                val cls = candidate.javaClass
                if (cls.name.startsWith("java.") || cls.name.startsWith("android.")) continue
                val hasGetFrameCount = runCatching {
                    cls.getMethod("getFrameCount").returnType == java.lang.Integer.TYPE
                }.getOrDefault(false)
                if (!hasGetFrameCount) continue
                val hasDrawFrame = runCatching {
                    cls.getMethod("drawFrame", Drawable::class.java, Canvas::class.java, java.lang.Integer.TYPE)
                    true
                }.getOrDefault(false)
                if (hasDrawFrame) return candidate
            }
            cur = cur.superclass
            steps++
        }
        return null
    }

    private fun isRunningOnMainThread(): Boolean {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return false
        return Looper.myLooper() === mainLooper
    }

    private fun extractGifFromLiveAnimatedDrawables(
        drawables: List<Drawable>,
        allowUiFrameSampling: Boolean = true,
        viewW: Int = 0,
        viewH: Int = 0,
        isCancelled: () -> Boolean = { false }
    ): Pair<ByteArray, String>? {
        // Prefer AnimatedDrawable2 / Fresco AnimationBackend first (completely non-intrusive)
        for (d in drawables) {
            if (isCancelled()) return null
            if (!d.isVisible || d.alpha <= 0) continue
            val cls = d.javaClass
            val clsName = cls.name
            if (isOpaqueWeChatWxgfClassName(clsName) || isLikelyLoadingOrPlaceholderClass(cls)) continue
            val backend = getAnimationBackend(d) ?: continue
            if (isLikelyLoadingOrPlaceholderClass(backend.javaClass)) continue
            encodedDrawableGifCache[d]?.let { cached ->
                if (cached.size >= 32) {
                    return cached to "live-cache:${d.javaClass.simpleName}"
                }
            }
            if (!allowUiFrameSampling) continue
            extractGifFromFrescoBackend(d, backend, viewW, viewH, isCancelled)?.let { gifBytes ->
                encodedDrawableGifCache[d] = gifBytes
                return gifBytes to "live-backend:${d.javaClass.simpleName}"
            }
        }

        // Fallback: QQ Libra GifDrawable & WeChat MMGIFDrawable (fail fast on opaque encrypted wxgf)
        for (d in drawables) {
            if (isCancelled()) return null
            if (!d.isVisible || d.alpha <= 0) continue
            val cls = d.javaClass
            val clsName = cls.name
            if (isOpaqueWeChatWxgfClassName(clsName) || isLikelyLoadingOrPlaceholderClass(cls)) continue
            if (clsName.contains("GifDrawable") || clsName.contains("MMGIFDrawable")) {
                encodedDrawableGifCache[d]?.let { cached ->
                    if (cached.size >= 32) {
                        return cached to "live-cache:${d.javaClass.simpleName}"
                    }
                }
                if (!allowUiFrameSampling) continue
                extractGifFromSeekableGifDrawable(d, viewW, viewH, isCancelled)?.let { gifBytes ->
                    encodedDrawableGifCache[d] = gifBytes
                    return gifBytes to "live-gifdrawable:${d.javaClass.simpleName}"
                }
            }
        }

        // Fallback 3: API 28+ AnimatedImageDrawable / WebpDrawable / APNGDrawable live frame sampling
        // (off-main-thread timed slices with short <2ms draws on main thread, bounded & cancellable).
        if (allowUiFrameSampling && !isRunningOnMainThread()) {
            for (d in drawables) {
                if (isCancelled()) return null
                if (!d.isVisible || d.alpha <= 0) continue
                val cls = d.javaClass
                val clsName = cls.name
                if (isOpaqueWeChatWxgfClassName(clsName) || isLikelyLoadingOrPlaceholderClass(cls)) continue
                val isSupported = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && d is AnimatedImageDrawable) ||
                    clsName.contains("WebpDrawable") ||
                    clsName.contains("APNGDrawable")
                if (!isSupported) continue
                encodedDrawableGifCache[d]?.let { cached ->
                    if (cached.size >= 32) {
                        return cached to "live-cache:${d.javaClass.simpleName}"
                    }
                }
                extractGifFromTimedAnimatedDrawable(d, viewW, viewH, isCancelled)?.let { gifBytes ->
                    encodedDrawableGifCache[d] = gifBytes
                    return gifBytes to "live-timed:${d.javaClass.simpleName}"
                }
            }
        }
        return null
    }

    private fun extractGifFromTimedAnimatedDrawable(
        drawable: Drawable,
        viewW: Int = 0,
        viewH: Int = 0,
        isCancelled: () -> Boolean = { false }
    ): ByteArray? {
        if (isRunningOnMainThread() || isCancelled()) return null
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return null
        val mainHandler = Handler(mainLooper)
        val bounds = Rect(drawable.bounds)
        val intrinsicW = drawable.intrinsicWidth.takeIf { it > 0 } ?: bounds.width().takeIf { it > 0 } ?: 0
        val intrinsicH = drawable.intrinsicHeight.takeIf { it > 0 } ?: bounds.height().takeIf { it > 0 } ?: 0
        val srcW = bounds.width().takeIf { it > 0 } ?: intrinsicW
        val srcH = bounds.height().takeIf { it > 0 } ?: intrinsicH
        if (srcW <= 0 || srcH <= 0 || isTinyIconGifForLargeView(intrinsicW, intrinsicH, viewW, viewH)) {
            return null
        }
        val (outW, outH) = computeScaledDimensions(srcW, srcH, MAX_ENCODE_SIDE)
        val scaleX = outW.toFloat() / srcW.toFloat()
        val scaleY = outH.toFloat() / srcH.toFloat()

        fun sampleHash(bmp: Bitmap): Int {
            val w = bmp.width
            val h = bmp.height
            val stepX = max(1, w / 8)
            val stepY = max(1, h / 8)
            var hash = 17
            var y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    hash = 31 * hash + bmp.getPixel(x, y)
                    x += stepX
                }
                y += stepY
            }
            return hash
        }

        val bitmaps = ArrayList<Pair<Bitmap, Int>>(16)
        var firstHash = 0
        var lastHash = 0
        var distinctCount = 0
        val startMs = android.os.SystemClock.uptimeMillis()
        val deadlineMs = startMs + 420L
        var prevFrameMs = startMs
        val maxSamples = 8
        val stepSleepMs = 60L

        try {
            val wasRunning = (drawable as? Animatable)?.let { runCatching { it.isRunning }.getOrDefault(false) } ?: false
            if (!wasRunning && drawable is Animatable) {
                val startLatch = CountDownLatch(1)
                mainHandler.post {
                    runCatching { drawable.start() }
                    startLatch.countDown()
                }
                runCatching { startLatch.await(80L, TimeUnit.MILLISECONDS) }
            }
            for (i in 0 until maxSamples) {
                if (isCancelled() || android.os.SystemClock.uptimeMillis() >= deadlineMs) break
                if (i > 0) {
                    runCatching { Thread.sleep(stepSleepMs) }
                    if (isCancelled()) break
                }
                val nowMs = android.os.SystemClock.uptimeMillis()
                val elapsedMs = (nowMs - prevFrameMs).toInt().coerceIn(40, 400)
                val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                val latch = CountDownLatch(1)
                val okFlag = AtomicBoolean(false)
                mainHandler.post {
                    try {
                        if (!isCancelled()) {
                            bmp.eraseColor(Color.TRANSPARENT)
                            val canvas = Canvas(bmp)
                            canvas.save()
                            canvas.scale(scaleX, scaleY)
                            if (bounds.left != 0 || bounds.top != 0) {
                                canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                            }
                            drawable.draw(canvas)
                            canvas.restore()
                            okFlag.set(bitmapHasVisiblePixels(bmp))
                        }
                    } catch (_: Throwable) {
                    } finally {
                        latch.countDown()
                    }
                }
                val finished = runCatching { latch.await(100L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                if (!finished || !okFlag.get() || isCancelled()) {
                    bmp.recycle()
                    if (!finished || isCancelled()) break
                    continue
                }
                prevFrameMs = nowMs
                val h = sampleHash(bmp)
                if (bitmaps.isEmpty()) {
                    firstHash = h
                    lastHash = h
                    distinctCount = 1
                    bitmaps += bmp to stepSleepMs.toInt()
                } else if (h == lastHash) {
                    bmp.recycle()
                    val last = bitmaps.last()
                    bitmaps[bitmaps.lastIndex] = last.first to (last.second + elapsedMs).coerceAtMost(2000)
                } else if (distinctCount >= 3 && h == firstHash) {
                    bmp.recycle()
                    break
                } else {
                    lastHash = h
                    distinctCount++
                    bitmaps += bmp to elapsedMs
                }
            }
            if (distinctCount < 2 || bitmaps.size < 2 || isCancelled()) return null
            val gifBytes = Gif89Encoder.encodeBitmaps(bitmaps, maxSide = MAX_ENCODE_SIDE)
            return gifBytes.takeIf { it.size >= 32 && detectContainerFormat(it) == "gif" }
        } finally {
            for ((bmp, _) in bitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    private fun extractGifFromFrescoBackend(
        drawable: Drawable,
        backend: Any,
        viewW: Int = 0,
        viewH: Int = 0,
        isCancelled: () -> Boolean = { false }
    ): ByteArray? {
        if (isLikelyLoadingOrPlaceholderClass(backend.javaClass)) return null
        val bitmaps = ArrayList<Pair<Bitmap, Int>>(MAX_ENCODE_FRAMES)
        val captureFrames: () -> Boolean = {
            var ok = false
            val frameCount = callIntMethod(backend, "getFrameCount")
                ?: callIntMethod(drawable, "getFrameCount")
                ?: 0
            if (frameCount >= 2) {
                val bounds = Rect(drawable.bounds)
                val intrinsicW = callIntMethod(backend, "getIntrinsicWidth")?.takeIf { it > 0 }
                    ?: drawable.intrinsicWidth.takeIf { it > 0 }
                    ?: bounds.width().takeIf { it > 0 }
                    ?: 0
                val intrinsicH = callIntMethod(backend, "getIntrinsicHeight")?.takeIf { it > 0 }
                    ?: drawable.intrinsicHeight.takeIf { it > 0 }
                    ?: bounds.height().takeIf { it > 0 }
                    ?: 0
                if (intrinsicW > 0 && intrinsicH > 0 && !isTinyIconGifForLargeView(intrinsicW, intrinsicH, viewW, viewH)) {
                    val hasBounds = bounds.width() > 0 && bounds.height() > 0
                    val srcW = if (hasBounds) bounds.width() else intrinsicW
                    val srcH = if (hasBounds) bounds.height() else intrinsicH
                    val (outW, outH) = computeScaledDimensions(srcW, srcH, MAX_ENCODE_SIDE)

                    val loopDurationMs = callLongMethod(drawable, "getLoopDurationMs")?.takeIf { it > 0L } ?: 0L
                    val fallbackDelayMs = if (loopDurationMs > 0L) {
                        (loopDurationMs / frameCount).toInt().coerceIn(20, 1000)
                    } else {
                        DEFAULT_FRAME_DELAY_MS
                    }

                    val sampledFrames = buildSampledFrameSchedule(frameCount, MAX_ENCODE_FRAMES) { idx ->
                        callIntMethod(backend, "getFrameDurationMs", idx)?.takeIf { it > 0 } ?: fallbackDelayMs
                    }
                    var nonEmptyFrames = 0
                    val scaleX = outW.toFloat() / srcW.toFloat()
                    val scaleY = outH.toFloat() / srcH.toFloat()
                    val drawMethod = runCatching {
                        XposedReflect.findMethodExact(
                            backend.javaClass,
                            "drawFrame",
                            Drawable::class.java,
                            Canvas::class.java,
                            java.lang.Integer.TYPE
                        )
                    }.getOrNull()
                    val frameDeadlineMs = android.os.SystemClock.uptimeMillis() + 220L

                    for ((frameIdx, delayMs) in sampledFrames) {
                        if (isCancelled() || android.os.SystemClock.uptimeMillis() > frameDeadlineMs) break
                        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.TRANSPARENT)
                        val canvas = Canvas(bmp)
                        canvas.save()
                        canvas.scale(scaleX, scaleY)
                        if (hasBounds && (bounds.left != 0 || bounds.top != 0)) {
                            canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                        }
                        val drawn = runCatching {
                            val res = if (drawMethod != null) {
                                drawMethod.invoke(backend, drawable, canvas, frameIdx) as? Boolean
                            } else {
                                XposedReflect.callMethod(backend, "drawFrame", drawable, canvas, frameIdx) as? Boolean
                            }
                            res == true
                        }.getOrDefault(false)
                        canvas.restore()
                        if (drawn && bitmapHasVisiblePixels(bmp)) {
                            nonEmptyFrames++
                            bitmaps += bmp to delayMs
                        } else {
                            bmp.recycle()
                        }
                    }
                    ok = nonEmptyFrames >= 2 && !isCancelled()
                }
            }
            ok
        }

        try {
            val captured = if (isRunningOnMainThread()) {
                captureFrames()
            } else {
                val latch = CountDownLatch(1)
                val okFlag = AtomicBoolean(false)
                val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return null
                Handler(mainLooper).post {
                    try {
                        if (!isCancelled()) {
                            okFlag.set(captureFrames())
                        }
                    } finally {
                        latch.countDown()
                    }
                }
                val finished = runCatching { latch.await(350L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                finished && okFlag.get()
            }
            if (!captured || isCancelled()) return null
            val gifBytes = Gif89Encoder.encodeBitmaps(bitmaps, maxSide = MAX_ENCODE_SIDE)
            return gifBytes.takeIf { it.size >= 32 && detectContainerFormat(it) == "gif" }
        } finally {
            for ((bmp, _) in bitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    private fun extractGifFromSeekableGifDrawable(
        drawable: Drawable,
        viewW: Int = 0,
        viewH: Int = 0,
        isCancelled: () -> Boolean = { false }
    ): ByteArray? {
        if (isOpaqueWeChatWxgfClassName(drawable.javaClass.name)) return null
        val bitmaps = ArrayList<Pair<Bitmap, Int>>(MAX_ENCODE_FRAMES)
        val captureFrames: () -> Boolean = {
            val seekMethod = runCatching {
                XposedReflect.findMethodExact(drawable.javaClass, "seekTo", java.lang.Integer.TYPE)
            }.getOrNull()
            val frameCount = callIntMethod(drawable, "getFrameCount") ?: 0
            if (seekMethod == null || frameCount < 2) {
                false
            } else {
                val durationMs = callIntMethod(drawable, "getDuration")?.takeIf { it > 0 }
                    ?: (frameCount * DEFAULT_FRAME_DELAY_MS)
                val bounds = Rect(drawable.bounds)
                val intrinsicW = drawable.intrinsicWidth.takeIf { it > 0 } ?: bounds.width().takeIf { it > 0 } ?: 0
                val intrinsicH = drawable.intrinsicHeight.takeIf { it > 0 } ?: bounds.height().takeIf { it > 0 } ?: 0
                val srcW = bounds.width().takeIf { it > 0 } ?: intrinsicW
                val srcH = bounds.height().takeIf { it > 0 } ?: intrinsicH
                if (srcW <= 0 || srcH <= 0 || isTinyIconGifForLargeView(intrinsicW, intrinsicH, viewW, viewH)) {
                    false
                } else {
                    val (outW, outH) = computeScaledDimensions(srcW, srcH, MAX_ENCODE_SIDE)
                    val sampleCount = min(frameCount, MAX_ENCODE_FRAMES)
                    val stepMs = (durationMs.toFloat() / sampleCount.toFloat()).coerceAtLeast(20f)
                    val origPos = callIntMethod(drawable, "getCurrentPosition") ?: 0
                    val frameDeadlineMs = android.os.SystemClock.uptimeMillis() + 220L
                    try {
                        val scaleX = outW.toFloat() / srcW.toFloat()
                        val scaleY = outH.toFloat() / srcH.toFloat()
                        for (i in 0 until sampleCount) {
                            if (isCancelled() || android.os.SystemClock.uptimeMillis() > frameDeadlineMs) break
                            val posMs = (i * stepMs).roundToInt().coerceIn(0, max(0, durationMs - 1))
                            runCatching { seekMethod.invoke(drawable, posMs) }
                            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(Color.TRANSPARENT)
                            val canvas = Canvas(bmp)
                            canvas.save()
                            canvas.scale(scaleX, scaleY)
                            if (bounds.left != 0 || bounds.top != 0) {
                                canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                            }
                            val ok = runCatching {
                                drawable.draw(canvas)
                                true
                            }.getOrDefault(false)
                            canvas.restore()
                            if (ok && bitmapHasVisiblePixels(bmp)) {
                                bitmaps += bmp to stepMs.roundToInt().coerceIn(20, 2000)
                            } else {
                                bmp.recycle()
                            }
                        }
                    } finally {
                        runCatching { seekMethod.invoke(drawable, origPos) }
                    }
                    bitmaps.size >= 2 && !isCancelled()
                }
            }
        }
        try {
            val captured = if (isRunningOnMainThread()) {
                captureFrames()
            } else {
                val latch = CountDownLatch(1)
                val okFlag = AtomicBoolean(false)
                val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return null
                Handler(mainLooper).post {
                    try {
                        if (!isCancelled()) {
                            okFlag.set(captureFrames())
                        }
                    } finally {
                        latch.countDown()
                    }
                }
                val finished = runCatching { latch.await(350L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                finished && okFlag.get()
            }
            if (!captured || isCancelled()) return null
            val gifBytes = Gif89Encoder.encodeBitmaps(bitmaps, maxSide = MAX_ENCODE_SIDE)
            return gifBytes.takeIf { it.size >= 32 && detectContainerFormat(it) == "gif" }
        } finally {
            for ((bmp, _) in bitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    // ---- Tier 2b: Disk File Frame Decoding (ftypmsf1 HEIF Sequence via MediaMetadataRetriever) ----

    private fun transcodeContainerHitToGif(
        hit: DiskContainerHit,
        isCancelled: () -> Boolean = { false }
    ): Pair<ByteArray, String>? {
        if (isCancelled()) return null
        val file = hit.file
        if (hit.format == "heif-seq" && file != null && file.exists() && file.isFile) {
            decodeHeifSequenceWithMmr(file, isCancelled)?.let { gifBytes ->
                return gifBytes to "${hit.source}:mmr-gif"
            }
        }
        if (hit.format == "apng" || hit.format == "webp") {
            AnimatedMediaConverter.transcodeAnimatedSourceToGif(
                sourceFile = file,
                sourceBytes = hit.bytes,
                maxSide = MAX_ENCODE_SIDE,
                maxFrames = MAX_ENCODE_FRAMES,
                isCancelled = isCancelled
            )?.let { gifBytes ->
                if (gifBytes.size >= 32 && detectContainerFormat(gifBytes) == "gif") {
                    return gifBytes to "${hit.source}:imgdec-gif"
                }
            }
        }
        return null
    }

    private fun decodeHeifSequenceWithMmr(
        file: File,
        isCancelled: () -> Boolean = { false }
    ): ByteArray? {
        val retriever = MediaMetadataRetriever()
        val bitmaps = ArrayList<Pair<Bitmap, Int>>(MAX_ENCODE_FRAMES)
        try {
            if (isCancelled()) return null
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { it > 0L } ?: 0L
            val frameCount = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                ?.toIntOrNull()
                ?.takeIf { it > 0 } ?: 0

            if (frameCount >= 2) {
                val perFrameMs = if (durationMs > 0L) {
                    (durationMs / frameCount).toInt().coerceIn(20, 1000)
                } else {
                    DEFAULT_FRAME_DELAY_MS
                }
                val schedule = buildSampledFrameSchedule(frameCount, MAX_ENCODE_FRAMES) { perFrameMs }
                for ((frameIdx, delayMs) in schedule) {
                    if (isCancelled()) return null
                    val rawBmp = runCatching { retriever.getFrameAtIndex(frameIdx) }.getOrNull() ?: continue
                    val scaled = scaleBitmapAndRecycleSource(rawBmp, MAX_ENCODE_SIDE) ?: continue
                    bitmaps += scaled to delayMs
                }
            }

            if (bitmaps.size < 2 && durationMs >= 100L && !isCancelled()) {
                for ((bmp, _) in bitmaps) {
                    if (!bmp.isRecycled) bmp.recycle()
                }
                bitmaps.clear()

                val sampleCount = min(24, max(2, (durationMs / 80L).toInt()))
                val stepMs = (durationMs.toFloat() / sampleCount.toFloat()).coerceAtLeast(40f)
                for (i in 0 until sampleCount) {
                    if (isCancelled()) return null
                    val timeUs = (i * stepMs * 1000f).toLong()
                    val rawBmp = runCatching {
                        retriever.getScaledFrameAtTime(
                            timeUs,
                            MediaMetadataRetriever.OPTION_CLOSEST,
                            MAX_ENCODE_SIDE,
                            MAX_ENCODE_SIDE
                        )
                    }.getOrNull() ?: continue
                    val scaled = scaleBitmapAndRecycleSource(rawBmp, MAX_ENCODE_SIDE) ?: continue
                    bitmaps += scaled to stepMs.roundToInt().coerceIn(20, 2000)
                }
            }

            if (bitmaps.size < 2 || isCancelled()) return null
            val gifBytes = Gif89Encoder.encodeBitmaps(bitmaps, maxSide = MAX_ENCODE_SIDE)
            return gifBytes.takeIf { it.size >= 32 && detectContainerFormat(it) == "gif" }
        } catch (_: Throwable) {
            return null
        } finally {
            for ((bmp, _) in bitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
            runCatching { retriever.release() }
        }
    }

    private fun buildSampledFrameSchedule(
        totalFrames: Int,
        maxFrames: Int,
        frameDurationProvider: (Int) -> Int
    ): List<Pair<Int, Int>> {
        if (totalFrames <= 0) return emptyList()
        if (totalFrames <= maxFrames) {
            return (0 until totalFrames).map { i ->
                i to frameDurationProvider(i).coerceIn(20, 2000)
            }
        }
        val selectedIndices = IntArray(maxFrames) { slot ->
            ((slot.toLong() * totalFrames.toLong()) / maxFrames.toLong()).toInt()
                .coerceIn(0, totalFrames - 1)
        }
        val result = ArrayList<Pair<Int, Int>>(maxFrames)
        for (slot in 0 until maxFrames) {
            val startIdx = selectedIndices[slot]
            val endIdx = if (slot + 1 < maxFrames) selectedIndices[slot + 1] else totalFrames
            var accMs = 0
            for (k in startIdx until max(startIdx + 1, endIdx)) {
                accMs += frameDurationProvider(k).coerceIn(20, 1000)
            }
            result += startIdx to accMs.coerceIn(20, 2000)
        }
        return result
    }

    private fun computeScaledDimensions(srcW: Int, srcH: Int, maxSide: Int): Pair<Int, Int> {
        val longest = max(srcW, srcH)
        if (longest <= maxSide) return srcW.coerceAtLeast(1) to srcH.coerceAtLeast(1)
        val scale = maxSide.toFloat() / longest.toFloat()
        val w = (srcW * scale).roundToInt().coerceIn(1, maxSide)
        val h = (srcH * scale).roundToInt().coerceIn(1, maxSide)
        return w to h
    }

    private fun bitmapHasVisiblePixels(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val stepX = max(1, w / 8)
        val stepY = max(1, h / 8)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                if (Color.alpha(bitmap.getPixel(x, y)) > 16) return true
                x += stepX
            }
            y += stepY
        }
        return false
    }

    private fun callIntMethod(target: Any, methodName: String, vararg args: Any?): Int? {
        return runCatching {
            (XposedReflect.callMethod(target, methodName, *args) as? Number)?.toInt()
        }.getOrNull()
    }

    private fun callLongMethod(target: Any, methodName: String, vararg args: Any?): Long? {
        return runCatching {
            (XposedReflect.callMethod(target, methodName, *args) as? Number)?.toLong()
        }.getOrNull()
    }

    // ---- Reflection Object Graph Scanner ----

    private fun shouldSkipScanObject(obj: Any, depth: Int, skipDrawables: Boolean): Boolean {
        if (obj is Paint ||
            obj is Matrix ||
            obj is Rect ||
            obj is RectF ||
            obj is Path ||
            obj is ColorFilter ||
            obj is Region
        ) {
            return true
        }
        val cls = obj.javaClass
        if (isLikelyLoadingOrPlaceholderClass(cls)) {
            return true
        }
        val clsName = cls.name
        if (clsName.contains("FadeDrawable") ||
            clsName.contains("ArrayDrawable") ||
            clsName.contains("RootDrawable") ||
            clsName.contains("GenericDraweeHierarchy")
        ) {
            return true
        }
        if (skipDrawables && depth > 0 && obj is Drawable) {
            return true
        }
        if (skipDrawables && depth > 0 && clsName.contains("DraweeHierarchy")) {
            return true
        }
        if (clsName.startsWith("java.lang.") ||
            clsName.startsWith("android.content.") ||
            clsName.startsWith("android.app.") ||
            clsName.startsWith("android.os.") ||
            clsName.startsWith("android.graphics.") ||
            (depth > 0 && clsName.startsWith("android.view.")) ||
            (depth > 0 && obj is View)
        ) {
            return true
        }
        return false
    }

    private fun recordUrlOrResourceId(
        raw: String,
        candidateUrls: MutableSet<String>,
        candidateResourceIds: MutableSet<String>
    ) {
        if (isLikelyLoadingOrPlaceholderSource(raw)) return
        if ((raw.startsWith("http://") || raw.startsWith("https://")) && raw.length < 2048) {
            candidateUrls += raw
        } else if (isFrescoResourceId(raw)) {
            candidateResourceIds += raw
        }
    }

    private fun isFrescoResourceId(s: String): Boolean {
        if (s.length != 27) return false
        for (i in 0 until 27) {
            val c = s[i]
            val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '-' || c == '_'
            if (!ok) return false
        }
        return true
    }

    private fun scanObjectForContainerOrUrls(
        rawObj: Any?,
        depth: Int,
        visited: MutableSet<Any>,
        candidateUrls: MutableSet<String>,
        candidateResourceIds: MutableSet<String>,
        skipDrawables: Boolean
    ): DiskContainerHit? {
        if (rawObj == null || depth > 6 || visited.size >= SCAN_VISITED_LIMIT) return null
        val obj = when (rawObj) {
            is Reference<*> -> rawObj.get() ?: return null
            is AtomicReference<*> -> rawObj.get() ?: return null
            is Lazy<*> -> if (rawObj.isInitialized()) runCatching { rawObj.value }.getOrNull() ?: return null else return null
            else -> rawObj
        }
        if (!visited.add(obj)) return null
        if (shouldSkipScanObject(obj, depth, skipDrawables)) return null

        val srcTag = "scan:${obj.javaClass.simpleName}"
        if (obj is File) return inspectContainerFile(obj, srcTag)
        if (obj is ByteBuffer) return inspectContainerBuffer(obj, srcTag)
        if (obj is ByteArray) return inspectContainerBytes(obj, srcTag)
        if (obj is Uri) {
            val u = obj.toString()
            if (u.startsWith("http://") || u.startsWith("https://")) {
                recordUrlOrResourceId(u, candidateUrls, candidateResourceIds)
            } else if (obj.scheme == "file") {
                inspectContainerPath(obj.path, srcTag)?.let { return it }
            }
            return null
        }
        if (obj is String) {
            if (obj.startsWith("/")) return inspectContainerPath(obj, srcTag)
            recordUrlOrResourceId(obj, candidateUrls, candidateResourceIds)
            return null
        }

        var fallback: DiskContainerHit? = null
        fun consider(hit: DiskContainerHit?): DiskContainerHit? {
            if (hit == null) return null
            if (hit.format == "gif") return hit
            if (fallback == null) fallback = hit
            return null
        }

        if (obj is SparseArray<*>) {
            for (i in 0 until min(obj.size(), 16)) {
                consider(
                    scanObjectForContainerOrUrls(
                        obj.valueAt(i), depth + 1, visited, candidateUrls, candidateResourceIds, skipDrawables
                    )
                )?.let { return it }
            }
            return fallback
        }
        if (obj is Map<*, *>) {
            for (v in obj.values.take(16)) {
                consider(
                    scanObjectForContainerOrUrls(
                        v, depth + 1, visited, candidateUrls, candidateResourceIds, skipDrawables
                    )
                )?.let { return it }
            }
            return fallback
        }
        if (obj is Iterable<*>) {
            for (item in obj.take(12)) {
                consider(
                    scanObjectForContainerOrUrls(
                        item, depth + 1, visited, candidateUrls, candidateResourceIds, skipDrawables
                    )
                )?.let { return it }
            }
            return fallback
        }
        if (obj is Array<*>) {
            for (item in obj.take(12)) {
                consider(
                    scanObjectForContainerOrUrls(
                        item, depth + 1, visited, candidateUrls, candidateResourceIds, skipDrawables
                    )
                )?.let { return it }
            }
            return fallback
        }

        var curClass: Class<*>? = obj.javaClass
        var fieldDepth = 0
        while (curClass != null &&
            curClass != Any::class.java &&
            !(obj is View && curClass.name.startsWith("android.")) &&
            fieldDepth < 8
        ) {
            for (field in curClass.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val fNameLower = field.name.lowercase()
                if (fNameLower.contains("placeholder") ||
                    fNameLower.contains("progress") ||
                    fNameLower.contains("loading") ||
                    fNameLower.contains("failure") ||
                    fNameLower.contains("retry")
                ) {
                    continue
                }
                val rawFieldVal = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue

                val valObj = when (rawFieldVal) {
                    is Reference<*> -> rawFieldVal.get() ?: continue
                    is AtomicReference<*> -> rawFieldVal.get() ?: continue
                    is Lazy<*> -> if (rawFieldVal.isInitialized()) runCatching { rawFieldVal.value }.getOrNull() ?: continue else continue
                    else -> rawFieldVal
                }

                when (valObj) {
                    is File -> consider(inspectContainerFile(valObj, srcTag))?.let { return it }
                    is ByteBuffer -> consider(inspectContainerBuffer(valObj, srcTag))?.let { return it }
                    is ByteArray -> consider(inspectContainerBytes(valObj, srcTag))?.let { return it }
                    is Uri -> {
                        val u = valObj.toString()
                        if (u.startsWith("http://") || u.startsWith("https://")) {
                            recordUrlOrResourceId(u, candidateUrls, candidateResourceIds)
                        } else if (valObj.scheme == "file") {
                            consider(inspectContainerPath(valObj.path, srcTag))?.let { return it }
                        }
                    }
                    is String -> {
                        if (valObj.startsWith("/") && valObj.length < 512) {
                            consider(inspectContainerPath(valObj, srcTag))?.let { return it }
                        } else {
                            recordUrlOrResourceId(valObj, candidateUrls, candidateResourceIds)
                        }
                    }
                    else -> {
                        if (!shouldSkipScanObject(valObj, depth + 1, skipDrawables)) {
                            consider(
                                scanObjectForContainerOrUrls(
                                    valObj, depth + 1, visited, candidateUrls, candidateResourceIds, skipDrawables
                                )
                            )?.let { return it }
                        }
                    }
                }
            }
            curClass = curClass.superclass
            fieldDepth++
        }
        return fallback
    }

    // ---- Low-level Container Inspection Helpers ----

    internal fun parseAnimatedDimensions(bytes: ByteArray, format: String): Pair<Int, Int>? {
        return when (format) {
            "gif" -> {
                if (bytes.size < 10) return null
                val w = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
                val h = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
                if (w > 0 && h > 0) w to h else null
            }
            "webp" -> {
                if (bytes.size >= 30 && matchesAscii4(bytes, 12, 'V', 'P', '8', 'X')) {
                    val w = 1 + ((bytes[24].toInt() and 0xFF) or
                        ((bytes[25].toInt() and 0xFF) shl 8) or
                        ((bytes[26].toInt() and 0xFF) shl 16))
                    val h = 1 + ((bytes[27].toInt() and 0xFF) or
                        ((bytes[28].toInt() and 0xFF) shl 8) or
                        ((bytes[29].toInt() and 0xFF) shl 16))
                    if (w > 0 && h > 0) w to h else null
                } else {
                    null
                }
            }
            "apng" -> {
                if (bytes.size >= 24 && isPngSignature(bytes) && matchesAscii4(bytes, 12, 'I', 'H', 'D', 'R')) {
                    val w = ((bytes[16].toInt() and 0xFF) shl 24) or
                        ((bytes[17].toInt() and 0xFF) shl 16) or
                        ((bytes[18].toInt() and 0xFF) shl 8) or
                        (bytes[19].toInt() and 0xFF)
                    val h = ((bytes[20].toInt() and 0xFF) shl 24) or
                        ((bytes[21].toInt() and 0xFF) shl 16) or
                        ((bytes[22].toInt() and 0xFF) shl 8) or
                        (bytes[23].toInt() and 0xFF)
                    if (w > 0 && h > 0) w to h else null
                } else {
                    null
                }
            }
            else -> null
        }
    }

    /**
     * Rejects tiny UI/badge/shield icon animations (e.g. Douyin's 156x156 shield GIF)
     * when the user actually touched a large content view (>= 300px).
     */
    internal fun isTinyIconGifForLargeView(mediaW: Int, mediaH: Int, viewW: Int, viewH: Int): Boolean {
        if (mediaW <= 0 || mediaH <= 0 || viewW <= 0 || viewH <= 0) return false
        return max(viewW, viewH) >= LARGE_VIEW_MIN_SIDE_PX && max(mediaW, mediaH) < TINY_ICON_MAX_SIDE_PX
    }

    private fun readHeaderPrefix(file: File, maxBytes: Int): ByteArray? = runCatching {
        file.inputStream().use { input ->
            val buf = ByteArray(maxBytes)
            val n = input.read(buf)
            if (n <= 0) null else buf.copyOf(n)
        }
    }.getOrNull()

    private fun inspectContainerPath(path: String?, source: String): DiskContainerHit? {
        if (path.isNullOrBlank() || !path.startsWith("/")) return null
        if (isLikelyLoadingOrPlaceholderSource(path)) return null
        return inspectContainerFile(File(path), source)
    }

    private fun inspectContainerBytes(bytes: ByteArray, source: String): DiskContainerHit? {
        if (bytes.size < 16 || bytes.size.toLong() > MAX_MEDIA_BYTES) return null
        val format = detectContainerFormat(bytes) ?: return null
        return DiskContainerHit(format = format, file = null, bytes = bytes, source = source)
    }

    private fun inspectContainerFile(
        file: File?,
        source: String,
        viewW: Int = 0,
        viewH: Int = 0
    ): DiskContainerHit? {
        if (file == null || !file.exists() || !file.isFile) return null
        if (isLikelyLoadingOrPlaceholderSource(file.path)) return null
        val len = file.length()
        if (len < 16L || len > MAX_MEDIA_BYTES) return null
        return runCatching {
            val header = file.inputStream().use { input ->
                val buf = ByteArray(512)
                val n = input.read(buf)
                if (n <= 0) ByteArray(0) else buf.copyOf(n)
            }
            val format = detectContainerFormat(header) ?: return@runCatching null
            val dims = parseAnimatedDimensions(header, format)
            if (dims != null && isTinyIconGifForLargeView(dims.first, dims.second, viewW, viewH)) {
                return@runCatching null
            }
            val bytes = if (format == "gif") file.readBytes() else null
            DiskContainerHit(format = format, file = file, bytes = bytes, source = source)
        }.getOrNull()
    }

    internal fun hasPotentialAnimatedMagic(header: ByteArray, length: Int = header.size): Boolean {
        if (length < 12) return false
        if (matchesAscii4(header, 0, 'G', 'I', 'F', '8')) return true
        if (matchesAscii4(header, 0, 'R', 'I', 'F', 'F') && matchesAscii4(header, 8, 'W', 'E', 'B', 'P')) return true
        if (matchesAscii4(header, 4, 'f', 't', 'y', 'p')) return true
        return false
    }

    private fun inspectContainerBuffer(buffer: ByteBuffer?, source: String): DiskContainerHit? {
        if (buffer == null) return null
        return runCatching {
            val dup = buffer.asReadOnlyBuffer()
            dup.rewind()
            val remaining = dup.remaining()
            if (remaining < 16 || remaining > MAX_MEDIA_BYTES) return null

            // Peek only the first 32 bytes for magic pre-check before allocating larger buffers
            val peekLen = min(remaining, 32)
            val peek = ByteArray(peekLen)
            dup.get(peek)
            if (!hasPotentialAnimatedMagic(peek, peekLen) && !isPngSignature(peek, peekLen)) {
                return@runCatching null
            }

            val headerLen = min(remaining, 512)
            val header = if (headerLen <= peekLen) {
                peek
            } else {
                ByteArray(headerLen).also {
                    peek.copyInto(it, 0, 0, peekLen)
                    dup.get(it, peekLen, headerLen - peekLen)
                }
            }
            val format = detectContainerFormat(header) ?: return@runCatching null

            dup.rewind()
            val bytes = ByteArray(remaining)
            dup.get(bytes)
            DiskContainerHit(format = format, file = null, bytes = bytes, source = source)
        }.getOrNull()
    }

    private fun matchesAscii4(bytes: ByteArray, offset: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean {
        return bytes[offset] == c0.code.toByte() &&
            bytes[offset + 1] == c1.code.toByte() &&
            bytes[offset + 2] == c2.code.toByte() &&
            bytes[offset + 3] == c3.code.toByte()
    }

    private fun containsAscii(
        bytes: ByteArray,
        limitLen: Int,
        needle: String,
        startOffset: Int = 0
    ): Boolean {
        val target = needle.toByteArray(Charsets.US_ASCII)
        if (limitLen - startOffset < target.size) return false
        val end = limitLen - target.size
        for (i in startOffset..end) {
            var ok = true
            for (j in target.indices) {
                if (bytes[i + j] != target[j]) {
                    ok = false
                    break
                }
            }
            if (ok) return true
        }
        return false
    }
}
