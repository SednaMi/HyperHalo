package com.hyperportal.xposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.SparseArray
import android.view.View
import android.widget.ImageView
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.FileInputStream
import java.lang.ref.Reference
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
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

    private data class RecentFileEntry(
        val file: File,
        val path: String,
        val resourceId: String?,
        val timestampMs: Long
    )

    private data class DiskContainerHit(
        val format: String,
        val file: File?,
        val bytes: ByteArray?,
        val source: String
    )

    private const val TAG = "HyperPortal.Extractor"
    private const val PKG_DOUYIN = "com.ss.android.ugc.aweme"
    private const val PKG_QQ = "com.tencent.mobileqq"
    private const val MAX_MEDIA_BYTES = 20L * 1024L * 1024L
    private const val CACHE_ROOT_TTL_MS = 30_000L
    private const val RECENT_FILES_MAX = 64
    private const val RECENT_FILES_TTL_MS = 120_000L
    private const val SCAN_VISITED_LIMIT = 450
    private const val MAX_ENCODE_FRAMES = 36
    private const val MAX_ENCODE_SIDE = 360
    private const val DEFAULT_FRAME_DELAY_MS = 80

    private val frescoRootsCache = ConcurrentHashMap<String, CachedRoots>()
    private val runtimeHooksInstalled = AtomicBoolean(false)
    private val recentFilesLock = Any()
    private val recentOpenedFiles = ArrayDeque<RecentFileEntry>(RECENT_FILES_MAX)
    private val drawableSourceFiles: MutableMap<Any, File> =
        Collections.synchronizedMap(WeakHashMap<Any, File>())

    /**
     * Installs lightweight, fail-safe runtime hooks inside QQ and Douyin to track live disk cache
     * reads (`/v2.ols100.1/`, `/chatpic/`) and QQ Libra `GifDrawable(File, ...)` source files.
     */
    fun installRuntimeHooks(xposed: XposedInterface, pkgName: String, classLoader: ClassLoader?) {
        if (pkgName != PKG_DOUYIN && pkgName != PKG_QQ) return
        if (!runtimeHooksInstalled.compareAndSet(false, true)) return

        val fisHooked = runCatching {
            val ctor = FileInputStream::class.java.getDeclaredConstructor(File::class.java)
            xposed.hook(ctor).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val file = chain.getArg(0) as? File ?: return@runCatching
                    val path = file.path
                    if (isTrackedCachePath(path) && file.length() >= 16L) {
                        recordRecentOpenedFile(file, path)
                    }
                }
                result
            }
            true
        }.getOrDefault(false)

        val libraHooked = if (pkgName == PKG_QQ && classLoader != null) {
            runCatching {
                val gifCls = XposedReflect.findClass(
                    "com.tencent.libra.extension.gif.GifDrawable",
                    classLoader
                )
                val ctor = gifCls.getDeclaredConstructor(
                    File::class.java,
                    java.lang.Integer.TYPE,
                    java.lang.Integer.TYPE
                )
                xposed.hook(ctor).intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val self = chain.thisObject
                        val file = chain.getArg(0) as? File
                        if (self != null && file != null) {
                            drawableSourceFiles[self] = file
                        }
                    }
                    result
                }
                true
            }.getOrDefault(false)
        } else {
            false
        }

        XposedReflect.logInfo(
            xposed,
            TAG,
            "runtime hooks in $pkgName (fis=$fisHooked, libra=$libraHooked)"
        )
    }

    private fun isTrackedCachePath(path: String): Boolean {
        return path.contains("/v2.ols100.1/") ||
            path.contains("/chatpic/") ||
            path.contains("/marketface/") ||
            path.contains("/emoji")
    }

    private fun recordRecentOpenedFile(file: File, path: String) {
        val name = file.name
        val resId = if (name.endsWith(".cnt") && name.length > 4) {
            name.substring(0, name.length - 4)
        } else {
            null
        }
        val entry = RecentFileEntry(
            file = file,
            path = path,
            resourceId = resId,
            timestampMs = System.currentTimeMillis()
        )
        synchronized(recentFilesLock) {
            recentOpenedFiles.removeAll { it.path == path }
            while (recentOpenedFiles.size >= RECENT_FILES_MAX) {
                recentOpenedFiles.removeFirst()
            }
            recentOpenedFiles.addLast(entry)
        }
    }

    private fun snapshotRecentOpenedFiles(): List<RecentFileEntry> {
        val cutoff = System.currentTimeMillis() - RECENT_FILES_TTL_MS
        synchronized(recentFilesLock) {
            while (recentOpenedFiles.isNotEmpty() && recentOpenedFiles.first().timestampMs < cutoff) {
                recentOpenedFiles.removeFirst()
            }
            return recentOpenedFiles.toList().asReversed()
        }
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

        return null
    }

    fun detectAnimatedExt(bytes: ByteArray): String? {
        return when (detectContainerFormat(bytes)) {
            "gif" -> "gif"
            "webp" -> "webp"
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

    fun isLikelyAnimatedView(view: View): Boolean {
        val viewClass = view.javaClass.name
        if (viewClass.contains("Drawee") ||
            viewClass.contains("URLImageView") ||
            viewClass.contains("RemoteImageView") ||
            viewClass.contains("Gif", ignoreCase = true) ||
            viewClass.contains("Sticker", ignoreCase = true) ||
            viewClass.contains("Emoji", ignoreCase = true)
        ) {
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

        val clsName = drawable.javaClass.name
        if (clsName.contains("Gif", ignoreCase = true) ||
            clsName.contains("URLDrawable") ||
            clsName.contains("Animated", ignoreCase = true) ||
            clsName.contains("Webp", ignoreCase = true) ||
            clsName.contains("Apng", ignoreCase = true) ||
            clsName.contains("Drawee")
        ) {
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

    fun extractFromView(view: View): ExtractedMedia? =
        extractFromViewWithDiagnostics(view).media

    fun extractFromViewWithDiagnostics(view: View): ExtractionResult {
        val drawables = LinkedHashSet<Drawable>(12)
        drawables.addAll(collectUnwrappedDrawables((view as? ImageView)?.drawable))
        var fallbackContainer: DiskContainerHit? = null

        fun handleHit(hit: DiskContainerHit): ExtractionResult? {
            if (hit.format == "gif") {
                val raw = hit.bytes ?: hit.file?.let { runCatching { it.readBytes() }.getOrNull() }
                if (raw != null && raw.size >= 16) {
                    return ExtractionResult(ExtractedMedia("gif", raw), hit.source)
                }
            } else if (fallbackContainer == null) {
                fallbackContainer = hit
            }
            return null
        }

        // Fast O(1) direct drawable extractors (QQ Libra GifDrawable hook, URLDrawable, Glide/GifDrawable)
        for (d in drawables) {
            drawableSourceFiles[d]?.let { hookedFile ->
                inspectContainerFile(hookedFile, "hook-drawable:${d.javaClass.simpleName}")?.let { hit ->
                    handleHit(hit)?.let { return it }
                }
            }
            extractFromQqUrlDrawable(d)?.let { hit ->
                handleHit(hit)?.let { return it }
            }
            extractFromGlideOrGifDrawable(d)?.let { hit ->
                handleHit(hit)?.let { return it }
            }
        }

        val ownKeyedTags = collectKeyedTags(view)
        val controllerPair = findControllerInfo(view, ownKeyedTags)
        val controllers = controllerPair.controllers
        val holders = controllerPair.holders

        // Collect extra drawables attached to controllers (e.g. AbstractDraweeController.w / IMAbstractDraweeController.t)
        for (ctrl in controllers) {
            collectControllerDrawables(ctrl).forEach { extra ->
                drawables.addAll(collectUnwrappedDrawables(extra))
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

        // Phase 3: view subclass fields & unwrapped drawables
        run {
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
        }

        // Phase 4: match view-owned URLs & resourceIds against Fresco roots + live FileInputStream ring buffer
        val frescoRoots = findFrescoCacheRoots(view.context)
        val recentFiles = snapshotRecentOpenedFiles()
        lookupFrescoCandidates(ownUrls, ownResourceIds, frescoRoots, recentFiles)?.let { hit ->
            handleHit(hit)?.let { return it }
        }

        // Phase 5: only if own scan missed, inspect parent/grandparent tags with separate URL bucket
        val parentView = view.parent as? View
        val grandParentView = parentView?.parent as? View
        val parentKeyedTags = collectKeyedTags(parentView) + collectKeyedTags(grandParentView)
        if (fallbackContainer == null && (parentView?.tag != null || parentKeyedTags.isNotEmpty())) {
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
            lookupFrescoCandidates(parentUrls, parentResourceIds, frescoRoots, recentFiles)?.let { hit ->
                handleHit(hit)?.let { return it }
            }
        }

        // Tier 2: Real GIF89a Frame Encoding whenever:
        // (a) matched disk container is heif-seq or webp, OR
        // (b) drawables contains a live multi-frame animated drawable (AnimatedDrawable2, GifDrawable, etc.)
        val drawableList = drawables.toList()
        val hasAnimatedDrawable = drawableList.any { isAnimatedMultiFrameCandidate(it) }
        val diskHit = fallbackContainer

        if (diskHit != null || hasAnimatedDrawable) {
            // Tier 2a: Render live frames directly from animated drawable backend -> GIF89a
            extractGifFromLiveAnimatedDrawables(drawableList)?.let { (gifBytes, source) ->
                return ExtractionResult(ExtractedMedia("gif", gifBytes), source)
            }

            // Tier 2b: Decode frames from matched disk file (heif-seq via MediaMetadataRetriever) -> GIF89a
            if (diskHit != null) {
                transcodeContainerHitToGif(diskHit)?.let { (gifBytes, source) ->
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

        // Build concise diagnostic summary on miss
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
        val diag = "view=${view.javaClass.simpleName} ctrl=$ctrlName drawables=[$dNames] " +
            "urls=${ownUrls.size}/${allUrls.size}($firstUrl) resIds=${ownResourceIds.size} " +
            "roots=${frescoRoots.size} recent=${recentFiles.size}$d0Fields$ownKtagNames$diskInfo"
        return ExtractionResult(null, diag)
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

        // 1. Direct view.getController() and view.mDraweeHolder
        runCatching { XposedReflect.callMethod(view, "getController") }.getOrNull()?.let {
            registerCandidate(it)
        }
        runCatching { XposedReflect.getObjectField(view, "mDraweeHolder") }.getOrNull()?.let {
            registerCandidate(it)
        }

        // 2. Declared fields on view subclass hierarchy
        var cur: Class<*>? = view.javaClass
        var steps = 0
        while (cur != null && !cur.name.startsWith("android.") && steps < 8) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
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

        // 3. Douyin X.1GSd keyed tag holds a Lazy<X.1GMg> where X.1GMg extends DraweeHolder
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

    private fun findFrescoCacheRoots(context: Context?): List<File> {
        if (context == null) return emptyList()
        val pkg = context.packageName.orEmpty()
        val now = System.currentTimeMillis()
        frescoRootsCache[pkg]?.let { cached ->
            if (now - cached.timestampMs < CACHE_ROOT_TTL_MS) {
                return cached.roots
            }
        }

        val roots = LinkedHashSet<File>()
        val baseDirs = listOfNotNull(
            runCatching { context.cacheDir }.getOrNull(),
            runCatching { context.externalCacheDir }.getOrNull(),
            runCatching { context.filesDir }.getOrNull()
        )

        fun scanDir(dir: File?, depth: Int) {
            if (dir == null || !dir.isDirectory || depth > 2) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (!child.isDirectory) continue
                if (child.name == "v2.ols100.1") {
                    roots += dir
                } else if (depth < 2) {
                    scanDir(child, depth + 1)
                }
            }
        }

        for (base in baseDirs) {
            scanDir(base, 0)
        }
        val list = roots.toList()
        frescoRootsCache[pkg] = CachedRoots(now, list)
        return list
    }

    private fun lookupFrescoCandidates(
        urls: Set<String>,
        resourceIds: Set<String>,
        roots: List<File>,
        recentFiles: List<RecentFileEntry>
    ): DiskContainerHit? {
        val allResourceIds = LinkedHashSet<String>(resourceIds.size + urls.size * 2)
        allResourceIds.addAll(resourceIds)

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
                allResourceIds += resId
                val subdir = abs(resId.hashCode() % 100)
                val relPath = "v2.ols100.1/$subdir/$resId.cnt"
                for (root in roots) {
                    val candidate = File(root, relPath)
                    consider(inspectContainerFile(candidate, "fresco-url:${url.take(40)}"))?.let { return it }
                }
            }
        }

        // Also match explicit 27-char resourceIds against all frescoRoots
        for (resId in resourceIds) {
            val subdir = abs(resId.hashCode() % 100)
            val relPath = "v2.ols100.1/$subdir/$resId.cnt"
            for (root in roots) {
                val candidate = File(root, relPath)
                consider(inspectContainerFile(candidate, "fresco-resid:${resId.take(12)}"))?.let { return it }
            }
        }

        // Match any computed/discovered resourceId against live FileInputStream ring buffer
        if (allResourceIds.isNotEmpty() && recentFiles.isNotEmpty()) {
            for (entry in recentFiles) {
                val rId = entry.resourceId ?: continue
                if (rId in allResourceIds) {
                    consider(inspectContainerFile(entry.file, "recent-fis:${rId.take(12)}"))?.let { return it }
                }
            }
        }

        return fallback
    }

    private fun collectUnwrappedDrawables(root: Drawable?): List<Drawable> {
        if (root == null) return emptyList()
        val result = ArrayList<Drawable>(8)
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun visit(d: Drawable?, depth: Int) {
            if (d == null || depth > 6 || !seen.add(d)) return
            result += d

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

            runCatching { XposedReflect.callMethod(d, "getNumberOfLayers") as? Int }
                .getOrNull()?.let { count ->
                    for (i in 0 until min(count, 8)) {
                        runCatching { XposedReflect.callMethod(d, "getDrawable", i) as? Drawable }
                            .getOrNull()?.let { visit(it, depth + 1) }
                    }
                }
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
                        for (item in value.take(8)) {
                            if (item is Drawable) visit(item, depth + 1)
                        }
                    }
                }
                cls = cls.superclass
                steps++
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

    private fun extractFromGlideOrGifDrawable(drawable: Drawable): DiskContainerHit? {
        val tag = "glide-or-gif:${drawable.javaClass.simpleName}"
        runCatching {
            val buf = XposedReflect.callMethod(drawable, "getBuffer") as? ByteBuffer
            inspectContainerBuffer(buf, tag)?.let { return it }
        }
        val state = drawable.constantState ?: return null
        val mGif = runCatching { XposedReflect.getObjectField(state, "mGif") }.getOrNull()
        if (mGif != null) {
            for (fieldName in listOf("mFile", "mSrcGifFile", "mCacheFile")) {
                val f = runCatching { XposedReflect.getObjectField(mGif, fieldName) as? File }.getOrNull()
                inspectContainerFile(f, tag)?.let { return it }
            }
        }
        val frameLoader = runCatching { XposedReflect.getObjectField(state, "frameLoader") }.getOrNull() ?: return null
        val decoder = runCatching { XposedReflect.getObjectField(frameLoader, "gifDecoder") }.getOrNull() ?: return null
        for (fieldName in listOf("rawData", "data", "mData")) {
            val buf = runCatching { XposedReflect.getObjectField(decoder, fieldName) as? ByteBuffer }.getOrNull()
            inspectContainerBuffer(buf, tag)?.let { return it }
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
        for (fName in listOf("mFetchedImage", "v", "s", "k")) {
            val fetched = runCatching { XposedReflect.getObjectField(controller, fName) }.getOrNull() ?: continue
            if (fetched.javaClass.name.contains("CloseableReference")) {
                val closeable = runCatching { XposedReflect.callMethod(fetched, "get") }.getOrNull() ?: fetched
                extractFromFrescoCloseable(closeable, tag)?.let { return it }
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
        return null
    }

    // ---- Tier 2: Live Animated Drawable Frame Rendering -> GIF89a ----

    private fun isAnimatedMultiFrameCandidate(drawable: Drawable): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && drawable is AnimatedImageDrawable) {
            return true
        }
        val backend = getAnimationBackend(drawable)
        if (backend != null) {
            val count = callIntMethod(backend, "getFrameCount") ?: callIntMethod(drawable, "getFrameCount") ?: 0
            if (count >= 2) return true
        }
        val clsName = drawable.javaClass.name
        if (clsName.contains("AnimatedDrawable") || clsName.contains("GifDrawable")) {
            val count = callIntMethod(drawable, "getFrameCount") ?: 0
            if (count >= 2) return true
        }
        return false
    }

    private fun getAnimationBackend(drawable: Drawable): Any? {
        return runCatching { XposedReflect.callMethod(drawable, "getAnimationBackend") }.getOrNull()
            ?: runCatching { XposedReflect.getObjectField(drawable, "mAnimationBackend") }.getOrNull()
    }

    private fun extractGifFromLiveAnimatedDrawables(drawables: List<Drawable>): Pair<ByteArray, String>? {
        // Prefer AnimatedDrawable2 / Fresco AnimationBackend first (completely non-intrusive)
        for (d in drawables) {
            val backend = getAnimationBackend(d) ?: continue
            extractGifFromFrescoBackend(d, backend)?.let { gifBytes ->
                return gifBytes to "live-backend:${d.javaClass.simpleName}"
            }
        }

        // Fallback: QQ Libra GifDrawable (only when Tier 1 disk lookup missed)
        for (d in drawables) {
            if (d.javaClass.name.contains("GifDrawable")) {
                extractGifFromSeekableGifDrawable(d)?.let { gifBytes ->
                    return gifBytes to "live-gifdrawable:${d.javaClass.simpleName}"
                }
            }
        }
        return null
    }

    private fun extractGifFromFrescoBackend(drawable: Drawable, backend: Any): ByteArray? {
        val frameCount = callIntMethod(backend, "getFrameCount")
            ?: callIntMethod(drawable, "getFrameCount")
            ?: return null
        if (frameCount < 2) return null

        val bounds = Rect(drawable.bounds)
        val intrinsicW = callIntMethod(backend, "getIntrinsicWidth")?.takeIf { it > 0 }
            ?: drawable.intrinsicWidth.takeIf { it > 0 }
            ?: bounds.width().takeIf { it > 0 }
            ?: return null
        val intrinsicH = callIntMethod(backend, "getIntrinsicHeight")?.takeIf { it > 0 }
            ?: drawable.intrinsicHeight.takeIf { it > 0 }
            ?: bounds.height().takeIf { it > 0 }
            ?: return null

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

        val bitmaps = ArrayList<Pair<Bitmap, Int>>(sampledFrames.size)
        var nonEmptyFrames = 0
        try {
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

            for ((frameIdx, delayMs) in sampledFrames) {
                val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.TRANSPARENT)
                val canvas = Canvas(bmp)
                canvas.save()
                canvas.scale(scaleX, scaleY)
                if (hasBounds && (bounds.left != 0 || bounds.top != 0)) {
                    canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                }

                val drawn = runCatching {
                    val ok = if (drawMethod != null) {
                        drawMethod.invoke(backend, drawable, canvas, frameIdx) as? Boolean
                    } else {
                        XposedReflect.callMethod(backend, "drawFrame", drawable, canvas, frameIdx) as? Boolean
                    }
                    ok == true
                }.getOrDefault(false)
                canvas.restore()

                if (drawn && bitmapHasVisiblePixels(bmp)) {
                    nonEmptyFrames++
                    bitmaps += bmp to delayMs
                } else {
                    bmp.recycle()
                }
            }

            if (nonEmptyFrames < 2) return null
            val gifBytes = Gif89Encoder.encodeBitmaps(bitmaps, maxSide = MAX_ENCODE_SIDE)
            return gifBytes.takeIf { it.size >= 32 && detectContainerFormat(it) == "gif" }
        } finally {
            for ((bmp, _) in bitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    private fun extractGifFromSeekableGifDrawable(drawable: Drawable): ByteArray? {
        val frameCount = callIntMethod(drawable, "getFrameCount") ?: return null
        val durationMs = callIntMethod(drawable, "getDuration") ?: return null
        if (frameCount < 2 || durationMs <= 0) return null

        val bounds = Rect(drawable.bounds)
        val srcW = bounds.width().takeIf { it > 0 } ?: drawable.intrinsicWidth.takeIf { it > 0 } ?: return null
        val srcH = bounds.height().takeIf { it > 0 } ?: drawable.intrinsicHeight.takeIf { it > 0 } ?: return null
        val (outW, outH) = computeScaledDimensions(srcW, srcH, MAX_ENCODE_SIDE)

        val sampleCount = min(frameCount, MAX_ENCODE_FRAMES)
        val stepMs = (durationMs.toFloat() / sampleCount.toFloat()).coerceAtLeast(20f)
        val origPos = callIntMethod(drawable, "getCurrentPosition") ?: 0

        val bitmaps = ArrayList<Pair<Bitmap, Int>>(sampleCount)
        try {
            val scaleX = outW.toFloat() / srcW.toFloat()
            val scaleY = outH.toFloat() / srcH.toFloat()
            for (i in 0 until sampleCount) {
                val posMs = (i * stepMs).roundToInt().coerceIn(0, max(0, durationMs - 1))
                runCatching { XposedReflect.callMethod(drawable, "seekTo", posMs) }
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
            if (bitmaps.size < 2) return null
            val gifBytes = Gif89Encoder.encodeBitmaps(bitmaps, maxSide = MAX_ENCODE_SIDE)
            return gifBytes.takeIf { it.size >= 32 && detectContainerFormat(it) == "gif" }
        } finally {
            runCatching { XposedReflect.callMethod(drawable, "seekTo", origPos) }
            for ((bmp, _) in bitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    // ---- Tier 2b: Disk File Frame Decoding (ftypmsf1 HEIF Sequence via MediaMetadataRetriever) ----

    private fun transcodeContainerHitToGif(hit: DiskContainerHit): Pair<ByteArray, String>? {
        val file = hit.file ?: return null
        if (!file.exists() || !file.isFile) return null
        if (hit.format == "heif-seq") {
            decodeHeifSequenceWithMmr(file)?.let { gifBytes ->
                return gifBytes to "${hit.source}:mmr-gif"
            }
        }
        return null
    }

    private fun decodeHeifSequenceWithMmr(file: File): ByteArray? {
        val retriever = MediaMetadataRetriever()
        val bitmaps = ArrayList<Pair<Bitmap, Int>>(MAX_ENCODE_FRAMES)
        try {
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
                    val bmp = runCatching { retriever.getFrameAtIndex(frameIdx) }.getOrNull() ?: continue
                    if (!bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                        bitmaps += bmp to delayMs
                    }
                }
            }

            if (bitmaps.size < 2 && durationMs >= 100L) {
                for ((bmp, _) in bitmaps) {
                    if (!bmp.isRecycled) bmp.recycle()
                }
                bitmaps.clear()

                val sampleCount = min(24, max(2, (durationMs / 80L).toInt()))
                val stepMs = (durationMs.toFloat() / sampleCount.toFloat()).coerceAtLeast(40f)
                for (i in 0 until sampleCount) {
                    val timeUs = (i * stepMs * 1000f).toLong()
                    val bmp = runCatching {
                        retriever.getScaledFrameAtTime(
                            timeUs,
                            MediaMetadataRetriever.OPTION_CLOSEST,
                            MAX_ENCODE_SIDE,
                            MAX_ENCODE_SIDE
                        )
                    }.getOrNull() ?: continue
                    if (!bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                        bitmaps += bmp to stepMs.roundToInt().coerceIn(20, 2000)
                    }
                }
            }

            if (bitmaps.size < 2) return null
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
        if (skipDrawables && depth > 0 && obj is Drawable) {
            return true
        }
        val clsName = obj.javaClass.name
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
                candidateUrls += u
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
                            candidateUrls += u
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

    private fun inspectContainerPath(path: String?, source: String): DiskContainerHit? {
        if (path.isNullOrBlank() || !path.startsWith("/")) return null
        return inspectContainerFile(File(path), source)
    }

    private fun inspectContainerBytes(bytes: ByteArray, source: String): DiskContainerHit? {
        if (bytes.size < 16 || bytes.size.toLong() > MAX_MEDIA_BYTES) return null
        val format = detectContainerFormat(bytes) ?: return null
        return DiskContainerHit(format = format, file = null, bytes = bytes, source = source)
    }

    private fun inspectContainerFile(file: File?, source: String): DiskContainerHit? {
        if (file == null || !file.exists() || !file.isFile) return null
        val len = file.length()
        if (len < 16L || len > MAX_MEDIA_BYTES) return null
        return runCatching {
            val header = file.inputStream().use { input ->
                val buf = ByteArray(512)
                val n = input.read(buf)
                if (n <= 0) ByteArray(0) else buf.copyOf(n)
            }
            val format = detectContainerFormat(header) ?: return@runCatching null
            val bytes = if (format == "gif") file.readBytes() else null
            DiskContainerHit(format = format, file = file, bytes = bytes, source = source)
        }.getOrNull()
    }

    private fun inspectContainerBuffer(buffer: ByteBuffer?, source: String): DiskContainerHit? {
        if (buffer == null) return null
        return runCatching {
            val dup = buffer.asReadOnlyBuffer()
            dup.rewind()
            val remaining = dup.remaining()
            if (remaining < 16 || remaining > MAX_MEDIA_BYTES) return null
            val bytes = ByteArray(remaining)
            dup.get(bytes)
            val format = detectContainerFormat(bytes) ?: return@runCatching null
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
