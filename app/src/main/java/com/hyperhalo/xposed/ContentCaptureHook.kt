package com.hyperhalo.xposed

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.hyperhalo.BuildConfig
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.PortalBridgeProvider
import com.hyperhalo.core.PortalContentFilter
import com.hyperhalo.core.PortalSide
import com.hyperhalo.overlay.PortalOverlayService
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Hooks View long-press + edge drag inside third-party apps (e.g. WeChat, Xiaohongshu, NetEase Music).
 * Uses per-View TouchState with configurable hold threshold, scroll cancellation guard,
 * per-view coordinates, Glide GIF preservation, and PortalBridgeProvider IPC.
 */
object ContentCaptureHook {

    private const val TAG = "HyperHalo.Capture"
    private const val DEFAULT_HOLD_THRESHOLD_MS = 680
    private const val MOVE_SLOP_DP = 16f
    private const val DRAG_THRESHOLD_DP = 28f
    private const val MAX_IMAGE_SIDE = 2048

    private data class TouchState(
        val downX: Float,
        val downY: Float,
        val downTime: Long,
        var triggered: Boolean = false,
        var cancelled: Boolean = false
    )

    private val touchStates: MutableMap<View, TouchState> =
        Collections.synchronizedMap(WeakHashMap())
    private var injectingCancel = false
    private val mediaSignalExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HyperHalo-MediaSignal").apply { isDaemon = true }
    }
    private val mediaRelayExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HyperHalo-MediaRelay").apply { isDaemon = true }
    }

    private val GIF_TARGET_PACKAGES = setOf(
        "com.ss.android.ugc.aweme",
        "com.tencent.mobileqq",
        "com.tencent.tim",
        "com.tencent.mm"
    )

    private val installedInProcess = AtomicBoolean(false)
    private val hasSentRecentMedia = AtomicBoolean(false)
    private val mediaTokenSeq = AtomicLong(0L)
    @Volatile
    private var lastPreExtractDownTimeMs: Long = -1L

    @Volatile
    private var xposedRef: XposedInterface? = null

    fun install(
        xposed: XposedInterface,
        pkgName: String,
        classLoader: ClassLoader? = null,
        prefs: SharedPreferences?
    ) {
        xposedRef = xposed
        if (prefs?.getBoolean("bypass_long_press", true) == false) return
        if (!installedInProcess.compareAndSet(false, true)) {
            XposedReflect.logInfo(xposed, TAG, "skip duplicate install for $pkgName")
            return
        }

        runCatching {
            runCatching {
                AnimatedMediaExtractor.installRuntimeHooks(xposed, pkgName, classLoader)
            }.onFailure {
                XposedReflect.logWarn(xposed, TAG, "runtime hooks skipped in $pkgName: ${it.message}")
            }
            hookWindowTouchPreExtract(xposed, pkgName)
            hookLongPressDrag(xposed, pkgName, prefs)
            XposedReflect.logInfo(xposed, TAG, "installed in $pkgName")
        }.onFailure {
            installedInProcess.set(false)
            XposedReflect.logWarn(xposed, TAG, "failed in $pkgName: ${it.message}")
        }
    }

    private fun hookWindowTouchPreExtract(xposed: XposedInterface, pkgName: String) {
        val decorHooked = runCatching {
            val decorClass = XposedReflect.findClass(
                "com.android.internal.policy.DecorView",
                Activity::class.java.classLoader
            )
            XposedReflect.hookMethod(
                xposed,
                decorClass,
                "dispatchTouchEvent",
                MotionEvent::class.java
            ) { chain ->
                val event = chain.getArg(0) as? MotionEvent
                val decor = chain.thisObject as? View
                if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN && decor != null) {
                    handleDownPreExtract(xposed, pkgName, decor, event)
                }
                chain.proceed()
            }
            true
        }.getOrDefault(false)

        if (decorHooked) return

        XposedReflect.hookMethod(
            xposed,
            Activity::class.java,
            "dispatchTouchEvent",
            MotionEvent::class.java
        ) { chain ->
            val event = chain.getArg(0) as? MotionEvent
            if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
                val activity = chain.thisObject as? Activity
                val decor = activity?.window?.decorView
                if (decor != null) {
                    handleDownPreExtract(xposed, pkgName, decor, event)
                }
            }
            chain.proceed()
        }
    }

    private fun handleDownPreExtract(
        xposed: XposedInterface,
        pkgName: String,
        decor: View,
        event: MotionEvent
    ) {
        val candidates = findHitImageCandidates(decor, event.rawX, event.rawY)
        val hasImageCandidate = candidates.isNotEmpty() &&
            candidates.any { it is ImageView || AnimatedMediaExtractor.isLikelyAnimatedView(it) }
        if (!hasImageCandidate) {
            if (hasSentRecentMedia.compareAndSet(true, false)) {
                mediaTokenSeq.incrementAndGet()
                val appCtx = decor.context?.applicationContext ?: decor.context ?: return
                mediaSignalExecutor.execute {
                    clearRecentMediaOnBridge(appCtx)
                }
            }
            return
        }
        lastPreExtractDownTimeMs = event.downTime

        val appCtx = decor.context?.applicationContext ?: decor.context ?: return
        val hostPkg = appCtx.packageName?.takeIf { it.isNotBlank() } ?: pkgName
        AnimatedMediaExtractor.ensureFileInputStreamHookInstalled(xposed, hostPkg)
        dispatchAsyncPreExtract(
            xposed = xposed,
            appCtx = appCtx,
            hostPkg = hostPkg,
            candidates = candidates,
            downX = event.rawX,
            downY = event.rawY
        )
    }

    private fun dispatchAsyncPreExtract(
        xposed: XposedInterface,
        appCtx: Context,
        hostPkg: String,
        candidates: List<View>,
        downX: Float,
        downY: Float
    ) {
        hasSentRecentMedia.set(true)
        val seq = mediaTokenSeq.incrementAndGet()
        val token = "$hostPkg:$seq"
        val candidateRefs = candidates.map { WeakReference(it) }

        mediaSignalExecutor.execute {
            if (mediaTokenSeq.get() == seq) {
                beginRecentMediaOnBridge(appCtx, hostPkg, downX, downY, token)
            }
        }

        mediaRelayExecutor.execute {
            if (mediaTokenSeq.get() != seq) return@execute

            var relayed = false
            val diags = ArrayList<String>(3)
            try {
                for (ref in candidateRefs) {
                    if (mediaTokenSeq.get() != seq) break
                    val view = ref.get() ?: continue
                    val res = runCatching {
                        AnimatedMediaExtractor.extractFromViewWithDiagnostics(view) {
                            mediaTokenSeq.get() != seq
                        }
                    }.getOrElse { err ->
                        if (diags.size < 3) diags += "err:${err.javaClass.simpleName}:${err.message}"
                        continue
                    }
                    if (diags.size < 3 && res.diagnostic.isNotEmpty()) {
                        diags += res.diagnostic
                    }
                    val media = res.media
                    if (media != null) {
                        if (mediaTokenSeq.get() != seq) break
                        relayed = relayAnimatedMediaToBridge(appCtx, media, hostPkg, downX, downY, token)
                        if (relayed && BuildConfig.DEBUG) {
                            XposedReflect.logInfo(
                                xposed,
                                TAG,
                                "relayed ${media.ext} (${media.bytes.size}B) via ${res.diagnostic} in $hostPkg"
                            )
                        }
                        break
                    }
                }
            } finally {
                if (!relayed) {
                    abortRecentMediaOnBridge(appCtx, hostPkg, token)
                }
            }
        }
    }

    private fun findHitImageCandidates(root: View, rawX: Float, rawY: Float): List<View> {
        val imageHits = ArrayList<View>(6)
        val leafHits = ArrayList<View>(3)
        val loc = IntArray(2)
        val minLeafPx = (48f * root.resources.displayMetrics.density).roundToInt()

        fun isLoadingOverlayView(view: View): Boolean {
            if (view is android.widget.ProgressBar) return true
            val cls = view.javaClass.name
            return cls.contains("Loading", ignoreCase = true) ||
                cls.contains("Progress", ignoreCase = true) ||
                cls.contains("Spinner", ignoreCase = true) ||
                cls.contains("DoubleColorBall", ignoreCase = true)
        }

        fun visit(view: View) {
            if (imageHits.size >= 6 || view.visibility != View.VISIBLE || view.alpha <= 0.01f) return
            view.getLocationOnScreen(loc)
            val left = loc[0].toFloat()
            val top = loc[1].toFloat()
            val right = left + view.width
            val bottom = top + view.height
            if (rawX < left || rawX > right || rawY < top || rawY > bottom) return

            if (view is ViewGroup) {
                for (i in view.childCount - 1 downTo 0) {
                    visit(view.getChildAt(i))
                    if (imageHits.size >= 6) return
                }
            }
            if (isLoadingOverlayView(view)) return
            if (view is ImageView || AnimatedMediaExtractor.isLikelyAnimatedView(view)) {
                imageHits += view
            } else if (leafHits.size < 3 && view !is ViewGroup && view.width >= minLeafPx && view.height >= minLeafPx) {
                leafHits += view
            }
        }

        visit(root)
        return imageHits + leafHits
    }

    private fun hookLongPressDrag(
        xposed: XposedInterface,
        pkgName: String,
        prefs: SharedPreferences?
    ) {
        XposedReflect.hookMethod(
            xposed,
            View::class.java,
            "dispatchTouchEvent",
            MotionEvent::class.java
        ) { chain ->
            if (injectingCancel) return@hookMethod chain.proceed()
            val view = chain.thisObject as? View ?: return@hookMethod chain.proceed()
            val isAnimatedCustomView = view !is TextView &&
                view !is ImageView &&
                AnimatedMediaExtractor.isLikelyAnimatedView(view)
            if (view !is TextView && view !is ImageView && !isAnimatedCustomView) {
                return@hookMethod chain.proceed()
            }
            val event = chain.getArg(0) as? MotionEvent ?: return@hookMethod chain.proceed()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchStates[view] = TouchState(
                        downX = event.rawX,
                        downY = event.rawY,
                        downTime = SystemClock.uptimeMillis()
                    )
                    if (event.downTime != lastPreExtractDownTimeMs &&
                        (view is ImageView || isAnimatedCustomView) &&
                        AnimatedMediaExtractor.isLikelyAnimatedView(view)
                    ) {
                        val appCtx = view.context?.applicationContext ?: view.context
                        if (appCtx != null) {
                            val hostPkg = appCtx.packageName?.takeIf { it.isNotBlank() } ?: pkgName
                            lastPreExtractDownTimeMs = event.downTime
                            dispatchAsyncPreExtract(
                                xposed = xposed,
                                appCtx = appCtx,
                                hostPkg = hostPkg,
                                candidates = listOf(view),
                                downX = event.rawX,
                                downY = event.rawY
                            )
                        }
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    val state = touchStates[view] ?: return@hookMethod chain.proceed()
                    if (state.cancelled) return@hookMethod chain.proceed()
                    if (state.triggered) {
                        return@hookMethod true
                    }

                    val density = view.resources.displayMetrics.density
                    val dx = event.rawX - state.downX
                    val dy = event.rawY - state.downY
                    val heldMs = SystemClock.uptimeMillis() - state.downTime

                    val holdThresholdMs = (prefs?.getInt("long_press_delay_ms", DEFAULT_HOLD_THRESHOLD_MS)
                        ?: DEFAULT_HOLD_THRESHOLD_MS)
                        .toLong()
                        .coerceIn(400L, 1500L)

                    // Cancel if user moved finger before reaching holdThresholdMs (normal scroll/swipe)
                    if (heldMs < holdThresholdMs) {
                        if (hypot(dx, dy) > MOVE_SLOP_DP * density) {
                            state.cancelled = true
                        }
                        return@hookMethod chain.proceed()
                    }

                    val thresholdPx = DRAG_THRESHOLD_DP * density
                    if (abs(dx) > thresholdPx && abs(dx) > abs(dy) * 1.3f) {
                        state.triggered = true
                        val screenW = view.resources.displayMetrics.widthPixels
                        val appCtx = view.context?.applicationContext ?: view.context
                        val hostPkg = appCtx?.packageName?.takeIf { it.isNotBlank() } ?: pkgName
                        if (!PortalContentFilter.isVideoEdgeSpeedZone(hostPkg, state.downX, screenW)) {
                            val side = when (prefs?.getString("default_dock_side", "RIGHT")) {
                                "LEFT" -> PortalSide.LEFT
                                "AUTO" -> if (dx < 0) PortalSide.LEFT else PortalSide.RIGHT
                                else -> PortalSide.RIGHT
                            }
                            dispatchCapturedView(
                                view = view,
                                pkgName = hostPkg,
                                side = side,
                                touchX = event.rawX,
                                touchY = event.rawY
                            )
                            cancelHostGesture(view, event)
                            return@hookMethod true
                        }
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touchStates.remove(view)
                }
            }
            chain.proceed()
        }
    }

    private fun cancelHostGesture(view: View, sourceEvent: MotionEvent) {
        runCatching {
            injectingCancel = true
            val cancelEvent = MotionEvent.obtain(sourceEvent).apply {
                action = MotionEvent.ACTION_CANCEL
            }
            view.dispatchTouchEvent(cancelEvent)
            cancelEvent.recycle()
        }.also {
            injectingCancel = false
        }
    }

    private fun dispatchCapturedView(
        view: View,
        pkgName: String,
        side: PortalSide,
        touchX: Float,
        touchY: Float
    ) {
        val ctx = view.context ?: return
        when (view) {
            is TextView -> {
                val raw = view.text?.toString().orEmpty()
                val selStart = view.selectionStart
                val selEnd = view.selectionEnd
                val hasExplicitSelection = selStart >= 0 && selEnd > selStart && selEnd <= raw.length
                val leadingTrim = if (hasExplicitSelection) {
                    0
                } else {
                    raw.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                }
                val selected = if (hasExplicitSelection) {
                    raw.substring(selStart, selEnd).trim()
                } else {
                    raw.trim()
                }
                if (selected.isNotBlank() && !PortalContentFilter.isNoisePlayerText(selected)) {
                    val loc = IntArray(2)
                    view.getLocationOnScreen(loc)
                    val rect = android.graphics.Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
                    val localX = (touchX - loc[0]).coerceIn(0f, view.width.toFloat().coerceAtLeast(1f))
                    val localY = (touchY - loc[1]).coerceIn(0f, view.height.toFloat().coerceAtLeast(1f))
                    val anchorOffset = if (!hasExplicitSelection && touchX >= 0f && touchY >= 0f) {
                        val rawOffset = runCatching { view.getOffsetForPosition(localX, localY) }.getOrDefault(-1)
                        if (rawOffset >= 0) (rawOffset - leadingTrim).coerceIn(0, selected.length) else -1
                    } else {
                        -1
                    }
                    val anchorRatio = if (view.height > 0 && touchY >= 0f) {
                        ((touchY - loc[1]) / view.height.toFloat()).coerceIn(0f, 1f)
                    } else {
                        -1f
                    }
                    sendToPortal(
                        context = ctx,
                        type = PayloadType.TEXT,
                        text = selected,
                        imagePath = null,
                        sourcePkg = pkgName,
                        side = side,
                        touchX = touchX,
                        touchY = touchY,
                        contentRect = rect,
                        anchorCharOffset = anchorOffset,
                        anchorParagraphRatio = anchorRatio
                    )
                }
            }

            is ImageView -> {
                val gifPath = tryWriteAnimatedMediaViaBridge(ctx, view)
                if (gifPath != null) {
                    sendToPortal(ctx, PayloadType.GIF, "", gifPath, pkgName, side, touchX, touchY)
                    return
                }
                val imgPath = writeBitmapViaBridge(ctx, view) ?: writeViewSnapshotViaBridge(ctx, view)
                if (imgPath != null) {
                    sendToPortal(ctx, PayloadType.IMAGE, "", imgPath, pkgName, side, touchX, touchY)
                }
            }

            else -> {
                if (AnimatedMediaExtractor.isLikelyAnimatedView(view)) {
                    val gifPath = tryWriteAnimatedMediaViaBridge(ctx, view)
                    if (gifPath != null) {
                        sendToPortal(ctx, PayloadType.GIF, "", gifPath, pkgName, side, touchX, touchY)
                        return
                    }
                    val imgPath = writeViewSnapshotViaBridge(ctx, view)
                    if (imgPath != null) {
                        sendToPortal(ctx, PayloadType.IMAGE, "", imgPath, pkgName, side, touchX, touchY)
                    }
                }
            }
        }
    }

    private fun tryWriteAnimatedMediaViaBridge(context: Context, view: View): String? {
        return runCatching {
            val media = AnimatedMediaExtractor.extractFromView(view) ?: return null
            writeBytesToBridge(context, media.ext, media.bytes)
        }.getOrNull()
    }

    private fun beginRecentMediaOnBridge(
        context: Context,
        pkgName: String,
        touchX: Float,
        touchY: Float,
        token: String
    ) {
        runCatching {
            val extras = Bundle().apply {
                putString(PortalOverlayService.EXTRA_SOURCE_PKG, pkgName)
                putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
                putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
                putString(PortalBridgeProvider.KEY_TOKEN, token)
            }
            context.contentResolver.call(
                PortalBridgeProvider.CONTENT_URI,
                PortalBridgeProvider.METHOD_BEGIN_RECENT_MEDIA,
                token,
                extras
            )
        }.onFailure { err ->
            XposedReflect.logWarn(xposedRef, TAG, "begin_recent_media error in $pkgName: ${err.message}")
        }
    }

    private fun abortRecentMediaOnBridge(
        context: Context,
        pkgName: String,
        token: String
    ) {
        runCatching {
            val extras = Bundle().apply {
                putString(PortalOverlayService.EXTRA_SOURCE_PKG, pkgName)
                putString(PortalBridgeProvider.KEY_TOKEN, token)
            }
            context.contentResolver.call(
                PortalBridgeProvider.CONTENT_URI,
                PortalBridgeProvider.METHOD_ABORT_RECENT_MEDIA,
                token,
                extras
            )
        }.onFailure { err ->
            XposedReflect.logWarn(xposedRef, TAG, "abort_recent_media error in $pkgName: ${err.message}")
        }
    }

    private fun clearRecentMediaOnBridge(context: Context) {
        runCatching {
            context.contentResolver.call(
                PortalBridgeProvider.CONTENT_URI,
                PortalBridgeProvider.METHOD_CLEAR_RECENT_MEDIA,
                null,
                null
            )
        }
    }

    private fun relayAnimatedMediaToBridge(
        context: Context,
        media: AnimatedMediaExtractor.ExtractedMedia,
        pkgName: String,
        touchX: Float,
        touchY: Float,
        token: String = ""
    ): Boolean {
        return runCatching {
            val path = writeBytesToBridge(context, media.ext, media.bytes)
            if (path == null) {
                XposedReflect.logWarn(xposedRef, TAG, "relay writeBytesToBridge null in $pkgName")
                return@runCatching false
            }
            val extras = Bundle().apply {
                putString(PortalOverlayService.EXTRA_SOURCE_PKG, pkgName)
                putString(PortalOverlayService.EXTRA_IMAGE_PATH, path)
                putString(PortalOverlayService.EXTRA_TYPE, PayloadType.GIF.name)
                putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
                putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
                if (token.isNotBlank()) {
                    putString(PortalBridgeProvider.KEY_TOKEN, token)
                }
            }
            val res = context.contentResolver.call(
                PortalBridgeProvider.CONTENT_URI,
                PortalBridgeProvider.METHOD_CACHE_RECENT_MEDIA,
                token.ifBlank { null },
                extras
            )
            val ok = res?.getBoolean("ok", false) == true
            if (!ok) {
                XposedReflect.logWarn(xposedRef, TAG, "relay cache_recent_media failed in $pkgName")
            }
            ok
        }.onFailure { err ->
            XposedReflect.logWarn(xposedRef, TAG, "relayAnimatedMediaToBridge error in $pkgName: ${err.message}")
        }.getOrDefault(false)
    }

    private fun writeViewSnapshotViaBridge(context: Context, view: View): String? {
        return runCatching {
            val w = view.width.coerceAtMost(MAX_IMAGE_SIDE)
            val h = view.height.coerceAtMost(MAX_IMAGE_SIDE)
            if (w <= 0 || h <= 0) return null
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                if (w != view.width || h != view.height) {
                    canvas.scale(w.toFloat() / view.width.toFloat(), h.toFloat() / view.height.toFloat())
                }
                view.draw(canvas)
                writeRawBitmapViaBridge(context, bmp)
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }.onFailure {
            XposedReflect.logWarn(xposedRef, TAG, "writeViewSnapshotViaBridge failed: ${it.message}")
        }.getOrNull()
    }

    private fun writeBitmapViaBridge(context: Context, imageView: ImageView): String? {
        return runCatching {
            val drawable = imageView.drawable ?: return null
            var tempBitmap: Bitmap? = null
            try {
                val rawBitmap = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                    drawable.bitmap
                } else {
                    val w = drawable.intrinsicWidth.coerceAtLeast(1).coerceAtMost(MAX_IMAGE_SIDE)
                    val h = drawable.intrinsicHeight.coerceAtLeast(1).coerceAtMost(MAX_IMAGE_SIDE)
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                        tempBitmap = bmp
                        val canvas = Canvas(bmp)
                        drawable.setBounds(0, 0, canvas.width, canvas.height)
                        drawable.draw(canvas)
                    }
                }
                writeRawBitmapViaBridge(context, rawBitmap)
            } finally {
                if (tempBitmap != null && !tempBitmap!!.isRecycled) {
                    tempBitmap!!.recycle()
                }
            }
        }.onFailure {
            XposedReflect.logWarn(xposedRef, TAG, "writeBitmapViaBridge failed: ${it.message}")
        }.getOrNull()
    }

    internal fun writeRawBitmapViaBridge(context: Context, rawBitmap: Bitmap): String? {
        return runCatching {
            val maxSide = max(rawBitmap.width, rawBitmap.height)
            val finalBitmap = if (maxSide > MAX_IMAGE_SIDE) {
                val ratio = MAX_IMAGE_SIDE.toFloat() / maxSide.toFloat()
                Bitmap.createScaledBitmap(
                    rawBitmap,
                    (rawBitmap.width * ratio).roundToInt().coerceAtLeast(1),
                    (rawBitmap.height * ratio).roundToInt().coerceAtLeast(1),
                    true
                )
            } else {
                rawBitmap
            }

            val hasAlpha = bitmapHasTransparency(finalBitmap)
            val ext = if (hasAlpha) "png" else "jpg"
            val compressFormat = if (hasAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val quality = if (hasAlpha) 100 else 92

            val alloc = context.contentResolver.call(
                PortalBridgeProvider.CONTENT_URI,
                PortalBridgeProvider.METHOD_ALLOC_CAPTURE,
                ext,
                null
            ) ?: return null

            val writeUri = alloc.getString(PortalBridgeProvider.KEY_WRITE_URI)?.let(Uri::parse) ?: return null
            val imagePath = alloc.getString(PortalBridgeProvider.KEY_IMAGE_PATH) ?: return null

            context.contentResolver.openOutputStream(writeUri, "wt")?.use { out ->
                finalBitmap.compress(compressFormat, quality, out)
            } ?: return null

            if (finalBitmap !== rawBitmap) {
                finalBitmap.recycle()
            }
            imagePath
        }.onFailure {
            XposedReflect.logWarn(xposedRef, TAG, "writeRawBitmapViaBridge failed: ${it.message}")
        }.getOrNull()
    }

    internal fun bitmapHasTransparency(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val corners = arrayOf(
            0 to 0,
            (w - 1) to 0,
            0 to (h - 1),
            (w - 1) to (h - 1)
        )
        for ((x, y) in corners) {
            if (android.graphics.Color.alpha(bitmap.getPixel(x, y)) < 250) {
                return true
            }
        }
        val stepX = max(1, w / 24)
        val stepY = max(1, h / 24)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                if (android.graphics.Color.alpha(bitmap.getPixel(x, y)) < 250) {
                    return true
                }
                x += stepX
            }
            y += stepY
        }
        return false
    }

    private fun writeBytesToBridge(context: Context, ext: String, bytes: ByteArray): String? {
        val alloc = context.contentResolver.call(
            PortalBridgeProvider.CONTENT_URI,
            PortalBridgeProvider.METHOD_ALLOC_CAPTURE,
            ext,
            null
        ) ?: return null

        val writeUri = alloc.getString(PortalBridgeProvider.KEY_WRITE_URI)?.let(Uri::parse) ?: return null
        val imagePath = alloc.getString(PortalBridgeProvider.KEY_IMAGE_PATH) ?: return null

        context.contentResolver.openOutputStream(writeUri, "wt")?.use { out ->
            out.write(bytes)
        } ?: return null
        return imagePath
    }

    internal fun sendToPortal(
        context: Context,
        type: PayloadType,
        text: String,
        imagePath: String?,
        sourcePkg: String,
        side: PortalSide,
        touchX: Float = -1f,
        touchY: Float = -1f,
        contentRect: android.graphics.Rect? = null,
        requireCharge: Boolean = false,
        anchorCharOffset: Int = -1,
        anchorParagraphRatio: Float = -1f
    ) {
        val extras = Bundle().apply {
            putString(PortalOverlayService.EXTRA_TYPE, type.name)
            putString(PortalOverlayService.EXTRA_TEXT, text)
            putString(PortalOverlayService.EXTRA_IMAGE_PATH, imagePath)
            putString(PortalOverlayService.EXTRA_SOURCE_PKG, sourcePkg)
            putString(PortalOverlayService.EXTRA_SIDE, side.name)
            putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
            putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
            if (contentRect != null && !contentRect.isEmpty) {
                putInt(PortalOverlayService.EXTRA_CONTENT_LEFT, contentRect.left)
                putInt(PortalOverlayService.EXTRA_CONTENT_TOP, contentRect.top)
                putInt(PortalOverlayService.EXTRA_CONTENT_RIGHT, contentRect.right)
                putInt(PortalOverlayService.EXTRA_CONTENT_BOTTOM, contentRect.bottom)
            }
            putBoolean(PortalOverlayService.EXTRA_REQUIRE_CHARGE, requireCharge)
            if (anchorCharOffset >= 0) {
                putInt(PortalOverlayService.EXTRA_ANCHOR_OFFSET, anchorCharOffset)
            }
            if (anchorParagraphRatio in 0f..1f) {
                putFloat(PortalOverlayService.EXTRA_ANCHOR_RATIO, anchorParagraphRatio)
            }
        }

        val bridged = runCatching {
            val res = context.contentResolver.call(
                PortalBridgeProvider.CONTENT_URI,
                PortalBridgeProvider.METHOD_OPEN_PORTAL,
                null,
                extras
            )
            res?.getBoolean("ok", false) == true
        }.getOrDefault(false)

        if (bridged) return

        // Fallback for text payloads when bridge is unreachable
        runCatching {
            val intent = Intent(PortalOverlayService.ACTION_OPEN_PORTAL).apply {
                component = ComponentName(BuildConfig.APPLICATION_ID, PortalOverlayService::class.java.name)
                putExtras(extras)
            }
            context.startService(intent)
        }.onFailure {
            XposedReflect.logWarn(xposedRef, TAG, "failed to invoke PortalOverlayService: ${it.message}")
        }
    }
}
