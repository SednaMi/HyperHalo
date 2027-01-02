package com.hyperhalo.xposed

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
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
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun computeCaptureTargetSize(srcW: Int, srcH: Int): Pair<Int, Int> {
    if (srcW <= 0 || srcH <= 0) return srcW.coerceAtLeast(1) to srcH.coerceAtLeast(1)
    val longest = max(srcW, srcH)
    val shortest = min(srcW, srcH).coerceAtLeast(1)
    val aspect = longest.toFloat() / shortest.toFloat()
    val scale = if (aspect >= 2.5f) {
        val sideScale = 16384f / longest.toFloat()
        val pixels = srcW.toLong() * srcH.toLong()
        val pixelScale = if (pixels > 16_000_000L) {
            sqrt(16_000_000.0 / pixels.toDouble()).toFloat()
        } else {
            1f
        }
        min(1f, min(sideScale, pixelScale))
    } else if (longest > 4096) {
        4096f / longest.toFloat()
    } else {
        1f
    }
    val outW = (srcW * scale).roundToInt().coerceAtLeast(1)
    val outH = (srcH * scale).roundToInt().coerceAtLeast(1)
    return outW to outH
}

internal fun computeTextAnchorRatio(
    tapY: Float,
    viewTopOnScreen: Int,
    viewHeight: Int,
    contentScrollY: Int = 0,
    paddingTop: Int = 0,
    layoutHeight: Int = 0
): Float {
    if (tapY < 0f) return -1f
    if (layoutHeight > 0) {
        val contentY = (tapY - viewTopOnScreen) + contentScrollY - paddingTop
        return (contentY / layoutHeight.toFloat()).coerceIn(0f, 1f)
    }
    if (viewHeight > 0) {
        return ((tapY - viewTopOnScreen) / viewHeight.toFloat()).coerceIn(0f, 1f)
    }
    return -1f
}

/**
 * Hooks View long-press + edge drag inside third-party apps (e.g. WeChat, Xiaohongshu, NetEase Music).
 * Uses per-View TouchState with configurable hold threshold, scroll cancellation guard,
 * per-view coordinates, Glide GIF preservation, and PortalBridgeProvider IPC.
 */
internal const val X_STATIONARY_HOLD_MAX_MS = 260L

internal fun resolveXHoldTimeoutMs(holdThresholdMs: Long): Long =
    minOf(holdThresholdMs.coerceAtLeast(150L), X_STATIONARY_HOLD_MAX_MS)

internal fun resolveXRequireCharge(isXPkg: Boolean, isStationaryHold: Boolean): Boolean =
    isXPkg && isStationaryHold

internal fun resolveInflightPreExtractWaitMs(isLivePkg: Boolean, isXPkg: Boolean): Long =
    if (isLivePkg || isXPkg) 180L else 180L

internal fun shouldReusePreExtractedImageOnConfirmedCapture(
    isLivePkg: Boolean,
    payloadType: PayloadType,
    isConfirmedStatic: Boolean
): Boolean = when {
    payloadType == PayloadType.LIVE_PHOTO || payloadType == PayloadType.GIF -> true
    isLivePkg -> false
    else -> isConfirmedStatic
}

internal fun shouldBreakAfterIdx0StaticMiss(
    isLivePkg: Boolean,
    idx: Int,
    isLoadedStatic: Boolean,
    hasNextLiveCandidate: Boolean
): Boolean {
    if (idx != 0 || !isLoadedStatic) return false
    return !(isLivePkg && hasNextLiveCandidate)
}

internal fun shouldSkipAnimatedOnFallbackView(
    blockAnimatedAfterIdx0Static: Boolean,
    idx: Int
): Boolean = blockAnimatedAfterIdx0Static && idx >= 1

internal fun shouldPrioritizeAnimatedBeforeLive(
    isDedicatedEmoji: Boolean,
    isConfirmedAnimatedDrawable: Boolean
): Boolean = isDedicatedEmoji || isConfirmedAnimatedDrawable

internal fun isReusablePreExtractedMediaMatch(
    cachedHostPkg: String,
    cachedViewIdentity: Int,
    cachedEventDownTime: Long,
    cachedTouchX: Float,
    cachedTouchY: Float,
    cachedImagePath: String,
    cachedTimestampMs: Long,
    reqHostPkg: String,
    reqViewIdentity: Int,
    reqEventDownTime: Long,
    reqTouchX: Float,
    reqTouchY: Float,
    density: Float,
    nowMs: Long,
    ttlMs: Long = 4000L
): Boolean {
    if (cachedHostPkg != reqHostPkg || cachedImagePath.isBlank()) return false
    val ageMs = nowMs - cachedTimestampMs
    if (ageMs < 0L || ageMs > ttlMs) return false
    // Strictly require an active matching touch gesture — NEVER reuse across swipes or missing downTime!
    if (reqEventDownTime <= 0L || cachedEventDownTime <= 0L || cachedEventDownTime != reqEventDownTime) {
        return false
    }
    if (cachedViewIdentity == reqViewIdentity) return true
    val maxDistPx = 64f * density.coerceAtLeast(1f)
    val dist = hypot((reqTouchX - cachedTouchX).toDouble(), (reqTouchY - cachedTouchY).toDouble()).toFloat()
    return dist <= maxDistPx
}

internal fun shouldPreservePreExtractForHorizontalDrag(
    heldMs: Long,
    holdThresholdMs: Long,
    dx: Float,
    dy: Float,
    hasActiveLongPressTrack: Boolean
): Boolean {
    if (!hasActiveLongPressTrack) return false
    if (heldMs < holdThresholdMs) return false
    return abs(dx) > abs(dy) * 1.3f
}

internal fun shouldInvalidatePreExtractOnActionDown(
    cachedEventDownTime: Long,
    incomingEventDownTime: Long,
    hasSentBridgeMedia: Boolean,
    lastSentBridgeDownTime: Long
): Boolean {
    val cachedStale = cachedEventDownTime > 0L &&
        (incomingEventDownTime <= 0L || cachedEventDownTime != incomingEventDownTime)
    val bridgeStale = hasSentBridgeMedia &&
        (incomingEventDownTime <= 0L || lastSentBridgeDownTime != incomingEventDownTime)
    return cachedStale || bridgeStale
}

internal const val DOUYIN_SMALL_COMMENT_MAX_DP = 260f

internal fun isDouyinPackageName(pkgName: String): Boolean =
    pkgName == "com.ss.android.ugc.aweme" || pkgName == "com.ss.android.ugc.aweme.lite"

internal fun isDouyinCommentContainerClassOrResName(name: String?): Boolean {
    if (name.isNullOrBlank()) return false
    val lower = name.lowercase()
    return lower.contains("comment") ||
        lower.contains("reply") ||
        lower.contains("emoji") ||
        lower.contains("sticker") ||
        lower.contains("emoticon") ||
        lower.contains("chat") ||
        lower.contains("im_msg") ||
        lower.contains("msg_item") ||
        lower.contains("message") ||
        lower.contains("conversation") ||
        lower.contains("im_content") ||
        lower.contains("bottom_sheet") ||
        lower.contains("bottomsheet") ||
        lower.contains("sheetdialog")
}

internal fun shouldBlockDouyinFallbackToIdx1(
    hostPkg: String,
    idx: Int,
    viewWidth: Int,
    viewHeight: Int,
    density: Float,
    inCommentContainer: Boolean,
    nextViewWidth: Int = -1,
    nextViewHeight: Int = -1,
    nextInSameCommentContainer: Boolean = false,
    screenWidth: Int = 0,
    screenHeight: Int = 0
): Boolean {
    if (!isDouyinPackageName(hostPkg) || idx != 0) return false
    // Allow fallback when next candidate is a size-compatible player inside the same comment item.
    if (inCommentContainer && nextInSameCommentContainer && nextViewWidth > 0 && nextViewHeight > 0 && viewWidth > 0 && viewHeight > 0) {
        val targetArea = viewWidth.toLong() * viewHeight.toLong()
        val nextArea = nextViewWidth.toLong() * nextViewHeight.toLong()
        val screenArea = if (screenWidth > 0 && screenHeight > 0) screenWidth.toLong() * screenHeight.toLong() else 0L
        val oversizedForTarget = nextArea > (targetArea * 2.5).toLong()
        val fullScreenBg = screenArea > 0L && nextArea >= (screenArea * 0.70).toLong()
        if (!oversizedForTarget && !fullScreenBg) return false
    }
    if (inCommentContainer) return true
    if (viewWidth > 0 && viewHeight > 0) {
        val safeDensity = density.coerceAtLeast(1f)
        val maxDimDp = max(viewWidth, viewHeight).toFloat() / safeDensity
        if (maxDimDp < DOUYIN_SMALL_COMMENT_MAX_DP) return true
    }
    return false
}

internal fun resolveLongPressDockSide(dockSidePref: String?, dx: Float): PortalSide =
    when (dockSidePref) {
        "LEFT" -> PortalSide.LEFT
        "AUTO", "SMART" -> if (dx < 0f) PortalSide.LEFT else PortalSide.RIGHT
        else -> PortalSide.RIGHT
    }

internal const val DIRECT_CAPTURE_DEDUP_WINDOW_MS = 480L
internal const val DIRECT_CAPTURE_SUPPRESS_LONG_PRESS_MS = 650L

internal fun shouldSuppressDuplicateDirectCapture(
    lastOpenPortalAtMs: Long,
    lastOpenPortalX: Float,
    lastOpenPortalY: Float,
    nowMs: Long,
    tapX: Float,
    tapY: Float,
    maxDistPx: Float,
    windowMs: Long = DIRECT_CAPTURE_DEDUP_WINDOW_MS
): Boolean {
    if (lastOpenPortalAtMs <= 0L) return false
    val dt = nowMs - lastOpenPortalAtMs
    if (dt < 0L || dt > windowMs) return false
    if (lastOpenPortalX < 0f || lastOpenPortalY < 0f || tapX < 0f || tapY < 0f) {
        return true
    }
    return hypot((tapX - lastOpenPortalX).toDouble(), (tapY - lastOpenPortalY).toDouble()) <= maxDistPx
}

internal fun isWithinRecentDirectCaptureWindow(
    lastDirectCaptureAtMs: Long,
    nowMs: Long,
    windowMs: Long = DIRECT_CAPTURE_SUPPRESS_LONG_PRESS_MS
): Boolean {
    if (lastDirectCaptureAtMs <= 0L) return false
    val dt = nowMs - lastDirectCaptureAtMs
    return dt in 0L..windowMs
}

internal fun shouldFallbackAfterBridgeCall(ok: Boolean, rejectedByPolicy: Boolean): Boolean =
    !ok && !rejectedByPolicy

internal fun isAuthorityBlockedError(err: Throwable): Boolean {
    if (err is SecurityException) return true
    if (err is IllegalArgumentException) {
        val msg = err.message.orEmpty()
        if (msg.contains("Unknown authority", ignoreCase = true) ||
            msg.contains(PortalBridgeProvider.AUTHORITY, ignoreCase = true)
        ) {
            return true
        }
    }
    return false
}

private val CUSTOM_CONTENT_IMAGE_EXACT_CLASSES = setOf(
    "com.tencent.mm.ui.widget.QImageView",
    "com.tencent.mm.memory.ui.QPictureView",
    "com.tencent.mm.ui.widget.QFadeImageView",
    "com.tencent.mm.plugin.sns.ui.TagImageView",
    "com.tencent.mm.plugin.sns.ui.MaskImageView",
    "com.tencent.mm.plugin.sns.ui.CornerMaskImageView"
)

private val CUSTOM_CONTENT_IMAGE_SUFFIXES = arrayOf(
    ".QImageView",
    ".QPictureView",
    ".QFadeImageView",
    ".TagImageView",
    ".MaskImageView",
    ".CornerMaskImageView",
    ".SnsImageView",
    ".MMImageView"
)

private val ZOOM_IMAGE_VIEWER_NAMES = arrayOf(
    "SubsamplingScaleImageView",
    "PhotoView",
    "PhotoDraweeView",
    "ZoomageView",
    "CoolapkPhotoView",
    "PreviewImageView",
    "DragPhotoView",
    "BigImageViewer",
    "WxImageView",
    "MultiTouchImageView",
    "ZoomImageView",
    "ZoomableImageView",
    "BigImageView",
    "LargeImageView",
    "GestureImageView",
    "TouchImageView",
    "ScaleImageView",
    "PinchImageView",
    "BigPictureView",
    "ImageViewerView"
)

private val IMAGE_ACCESSIBILITY_DESC_REGEX = Regex(
    """^(?:图片(?:[，,\s]*第\s*\d+\s*张(?:[，,\s]*共\s*\d+\s*张)?)?|第\s*\d+\s*张[，,\s]*共\s*\d+\s*张|照片(?:[，,\s]*第\s*\d+\s*张(?:[，,\s]*共\s*\d+\s*张)?)?|image(?:\s+\d+\s+of\s+\d+)?|photo(?:\s+\d+\s+of\s+\d+)?)$""",
    RegexOption.IGNORE_CASE
)

internal fun isCoolApkBigImageActivityName(activityClassName: String): Boolean {
    val actName = activityClassName.lowercase(java.util.Locale.ROOT)
    return actName.contains("photopreview") ||
        actName.contains("photoview") ||
        actName.contains("imageviewer") ||
        actName.contains("imagepreview") ||
        actName.contains("picpreview") ||
        actName.contains("pictureview") ||
        actName.contains("gallery") ||
        actName.contains("bigimage") ||
        actName.contains("mediapreview") ||
        actName.contains("photoactivity")
}

internal fun isEffectivelyEmptyBitmapPixels(pixels: IntArray): Boolean {
    if (pixels.isEmpty()) return true
    var opaqueCount = 0
    var r0 = 0
    var g0 = 0
    var b0 = 0
    var hasRef = false
    var uniformCount = 0
    for (c in pixels) {
        val a = (c ushr 24) and 0xFF
        if (a < 12) continue
        opaqueCount++
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val b = c and 0xFF
        if (!hasRef) {
            r0 = r
            g0 = g
            b0 = b
            hasRef = true
            uniformCount++
        } else if (abs(r - r0) <= 4 && abs(g - g0) <= 4 && abs(b - b0) <= 4) {
            uniformCount++
        }
    }
    if (opaqueCount * 100 <= pixels.size * 4) return true
    return uniformCount * 1000L >= opaqueCount * 985L
}

internal fun isZoomImageViewerClassName(className: String): Boolean {
    val simple = className.substringAfterLast('.')
    return ZOOM_IMAGE_VIEWER_NAMES.any { simple.equals(it, ignoreCase = true) || simple.endsWith(it, ignoreCase = true) }
}

internal fun isLargeImageViewerBounds(
    viewW: Int,
    viewH: Int,
    screenW: Int,
    screenH: Int,
    isZoomViewerClass: Boolean
): Boolean {
    if (viewW <= 0 || viewH <= 0 || screenW <= 0 || screenH <= 0) return false
    return if (isZoomViewerClass) {
        viewW >= (screenW * 0.35f) && viewH >= (screenH * 0.25f)
    } else {
        viewW >= (screenW * 0.58f) && viewH >= (screenH * 0.36f)
    }
}

internal fun resolveBigImageHoldTimeoutMs(configuredHoldMs: Long): Long =
    configuredHoldMs.coerceIn(280L, 380L)

internal fun isCustomContentImageViewClassName(className: String): Boolean {
    if (className in CUSTOM_CONTENT_IMAGE_EXACT_CLASSES) return true
    if (className.contains("AssembleScaleView")) return true
    if (isZoomImageViewerClassName(className)) return true
    return className.startsWith("com.tencent.mm.") &&
        CUSTOM_CONTENT_IMAGE_SUFFIXES.any { className.endsWith(it) }
}

internal fun isDecorativeImageClassName(className: String): Boolean {
    if (isCustomContentImageViewClassName(className) ||
        (className.startsWith("com.tencent.mm.") && className.endsWith("MaskImageView"))
    ) {
        return false
    }
    return className.contains("Mask", ignoreCase = true) ||
        className.contains("Scrim", ignoreCase = true) ||
        className.contains("Shadow", ignoreCase = true) ||
        className.contains("Background", ignoreCase = true)
}

internal fun isImageAccessibilityDescription(desc: String?): Boolean {
    val clean = desc?.trim().orEmpty()
    if (clean.isEmpty()) return false
    return IMAGE_ACCESSIBILITY_DESC_REGEX.matches(clean)
}

internal fun isDecorativeImageResourceName(entryName: String?, allowMaskToken: Boolean = false): Boolean {
    val lower = entryName?.trim()?.lowercase().orEmpty()
    if (lower.isEmpty()) return false
    if (lower == "bg") return true
    return lower.contains("chatting_bg") ||
        lower.contains("wallpaper") ||
        lower.contains("background") ||
        lower.contains("_bg") ||
        lower.contains("bg_") ||
        (!allowMaskToken && lower.contains("mask")) ||
        lower.contains("scrim") ||
        lower.contains("shadow") ||
        lower.contains("divider") ||
        lower.contains("swipe_back") ||
        lower.contains("snapshot") ||
        lower.contains("blur_bg") ||
        lower.contains("gradient")
}

internal fun isLargeContainerBounds(width: Int, height: Int, screenW: Int, screenH: Int): Boolean =
    screenW > 0 && screenH > 0 &&
        width >= (screenW * 0.88f).roundToInt() &&
        height >= (screenH * 0.65f).roundToInt()

internal fun isAllowedLongPressViewGroupClassName(clsName: String, pkgName: String): Boolean {
    if (clsName.isBlank()) return false
    if (XMediaExtractor.isSupportedPackage(pkgName)) {
        return XMediaExtractor.isComposeHostClassName(clsName) ||
            XMediaExtractor.isXVideoOutputClassName(clsName)
    }
    return when (pkgName) {
        "com.coolapk.market" -> clsName.contains("AndroidComposeView") || clsName.contains("ComposeView")
        "com.xingin.xhs" -> clsName.contains("RedPlayerView") || clsName.contains("RedVideoView")
        "com.tencent.mm" -> clsName.contains("FlexibleLivePhotoView") ||
            clsName.contains("MMLivePhoto") ||
            clsName.contains("LivePhoto") ||
            clsName.contains("FlexibleVideoView")
        else -> false
    }
}

internal fun isDedicatedEmojiViewClassName(clsName: String): Boolean {
    return clsName.contains("MMAnimateView") ||
        clsName.contains("ChattingEmojiView") ||
        clsName.contains("EmojiStatusView") ||
        clsName.contains("BaseEmojiView") ||
        clsName.contains("EmojiView") ||
        clsName.contains("StickerView") ||
        clsName.contains("GifImageView") ||
        clsName.contains("ImEmoji") ||
        clsName.contains("BigEmoji") ||
        clsName.contains("AnimatedEmoji")
}

internal fun <T> mergeHitCandidates(
    imageHits: List<T>,
    liveHits: List<T>,
    smallImageHits: List<T>,
    leafHits: List<T>,
    prioritizeLiveSlot: Boolean
): List<T> {
    if (!prioritizeLiveSlot || liveHits.isEmpty() || imageHits.isEmpty()) {
        return imageHits + liveHits + smallImageHits + leafHits
    }
    val out = ArrayList<T>(imageHits.size + liveHits.size + smallImageHits.size + leafHits.size)
    // Always reserve slot 1 (right after the topmost cover view) for the primary live/video player view
    // so liveHits[0] is never pushed past the top-3 candidate cap by multiple overlapping imageHits.
    out += imageHits[0]
    out += liveHits[0]
    for (i in 1 until imageHits.size) out += imageHits[i]
    for (i in 1 until liveHits.size) out += liveHits[i]
    out += smallImageHits
    out += leafHits
    return out
}

object ContentCaptureHook {

    private const val TAG = "HyperHalo.Capture"
    private const val PKG_CONTENT_EXTENSION = "com.miui.contentextension"
    private const val TOUCH_STATE_STALE_TTL_MS = 15_000L
    private const val DEFAULT_HOLD_THRESHOLD_MS = 680
    private const val HOST_MESSENGER_RETRY_COOLDOWN_MS = 15_000L
    internal const val PRE_EXTRACT_DELAY_MS = 110L
    private const val PREFS_REFRESH_TTL_MS = 5000L
    private const val MOVE_SLOP_DP = 16f
    private const val DRAG_THRESHOLD_DP = 28f
    private const val MAX_IMAGE_SIDE = 2048
    const val ACTION_TAP_CAPTURE_AT_POINT = "com.hyperhalo.action.TAP_CAPTURE_AT_POINT"
    const val ACTION_DISMISS_RECENT_POPUP = "com.hyperhalo.ACTION_DISMISS_RECENT_POPUP"
    const val ACTION_PING_HOST_MESSENGER = "com.hyperhalo.action.PING_HOST_MESSENGER"
    const val MSG_HOST_TAP_CAPTURE = 2001
    const val MSG_HOST_DISMISS_RECENT_POPUP = 2002
    const val MSG_HOST_FORWARD_TOUCH_DOWN = 2003
    const val MSG_HOST_FORWARD_TOUCH_MOVE = 2004
    const val MSG_HOST_FORWARD_TOUCH_UP = 2005
    const val MSG_HOST_FORWARD_TOUCH_CANCEL = 2006
    const val MSG_HOST_EXTRACT_ANIMATED_AT_POINT = 2007
    const val MSG_HOST_BACK_PRESS = 2008
    const val MSG_HOST_DIRECT_CAPTURE_AT_POINT = 2009

    private val ZERO_HOOK_PKGS = setOf("com.tencent.mobileqq")

    private enum class TapCaptureOutcome {
        CAPTURED,
        DISMISSED_SCRIM,
        NOT_FOUND
    }

    private data class TouchState(
        val downX: Float,
        val downY: Float,
        val downTime: Long,
        val eventDownTime: Long,
        val holdThresholdMs: Long,
        val moveSlopSqPx: Float,
        val dragThresholdPx: Float,
        var triggered: Boolean = false,
        var bigImageHoldRunnable: Runnable? = null
    )

    private val touchStatesLock = Any()
    private val overflowTouchStates: MutableMap<View, TouchState> = WeakHashMap()
    @Volatile
    private var activeViewRef: WeakReference<View>? = null
    @Volatile
    private var activeTouchState: TouchState? = null
    @Volatile
    private var activeTrackedCount: Int = 0
    @Volatile
    private var hasOverflowTouchStates: Boolean = false
    private val allowedLongPressViewGroupCache = ConcurrentHashMap<Class<*>, Boolean>()
    private val hitLeafLocScratch = IntArray(2)

    private var injectingCancel = false
    @Volatile
    private var injectingForwardTouch = false
    @Volatile
    private var baselineWindowHashes: Set<Int> = emptySet()
    @Volatile
    private var baselineCapturedAtMs: Long = 0L
    @Volatile
    private var lastDismissedBaselineAtMs: Long = 0L
    private var forwardTargetRootRef: WeakReference<View>? = null
    private var forwardDownTimeMs: Long = 0L
    private var forwardLastEventTimeMs: Long = 0L
    private var latestResumedActivityRef: WeakReference<Activity>? = null
    private var hostCommandMessenger: Messenger? = null
    @Volatile
    private var hostMessengerAppCtx: Context? = null
    @Volatile
    private var hostMessengerRegisteredPkg: String = ""
    @Volatile
    private var hostMessengerRegistered: Boolean = false
    @Volatile
    private var lastHostMessengerPingMs: Long = 0L
    @Volatile
    private var lastHostMessengerAttemptMs: Long = 0L
    private data class XDecorTouchState(
        val decorRef: WeakReference<View>,
        val downX: Float,
        val downY: Float,
        val downTime: Long,
        val eventDownTime: Long,
        val eventSource: Int,
        val holdThresholdMs: Long,
        val moveSlopSqPx: Float,
        val dragThresholdPx: Float,
        var lastX: Float,
        var lastY: Float,
        var lastRawX: Float,
        var lastRawY: Float,
        var triggered: Boolean = false,
        var holdRunnable: Runnable? = null
    )
    private var xDecorTouchState: XDecorTouchState? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingPreExtractRunnable: Runnable? = null
    private var pendingDownX: Float = 0f
    private var pendingDownY: Float = 0f
    @Volatile
    private var pendingDownTimeMs: Long = -1L
    private var pendingDownUptimeMs: Long = 0L
    private var pendingGestureMovedBeyondSlop: Boolean = false
    private var pendingMoveSlopSqPx: Float = 0f
    @Volatile
    private var lastSentRecentMediaDownTimeMs: Long = -1L
    @Volatile
    private var lastDirectCaptureDispatchedAtMs: Long = 0L
    @Volatile
    private var lastOpenPortalAtMs: Long = 0L
    @Volatile
    private var lastOpenPortalX: Float = -1f
    @Volatile
    private var lastOpenPortalY: Float = -1f

    private data class LastPreExtractedMedia(
        val hostPkg: String,
        val viewIdentity: Int,
        val eventDownTime: Long,
        val touchX: Float,
        val touchY: Float,
        val payloadType: PayloadType,
        val imagePath: String,
        val timestampMs: Long,
        val reusableOnConfirmedCapture: Boolean
    )

    private val mediaSignalExecutor = ThreadPoolExecutor(
        0,
        1,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { runnable ->
        Thread(runnable, "pool-media-sig").apply { isDaemon = true }
    }
    // Strictly serialized 1-thread executor for passive pre-extract BEGIN -> CACHE/ABORT ordering.
    private val preExtractExecutor = ThreadPoolExecutor(
        1,
        1,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { runnable ->
        Thread(runnable, "pool-media-pre").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    // Separate executor for confirmed user captures so they never queue behind a slow pre-extract.
    private val captureExecutor = ThreadPoolExecutor(
        2,
        2,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { runnable ->
        Thread(runnable, "pool-media-cap").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    @Volatile
    private var lastPreExtractedMedia: LastPreExtractedMedia? = null
    @Volatile
    private var activePreExtractLatch: CountDownLatch? = null
    @Volatile
    private var activePreExtractDownTimeMs: Long = -1L
    @Volatile
    private var lastPreExtractHitDownTimeMs: Long = -1L
    @Volatile
    private var lastPreExtractMissDownTimeMs: Long = -1L

    private val decorativeResIdCache = ConcurrentHashMap<Long, Boolean>()
    private val loadingResIdCache = ConcurrentHashMap<Int, Boolean>()
    private val getDrawableMethodCacheLock = Any()
    private val getDrawableMethodCache = WeakHashMap<Class<*>, Method?>()

    @Volatile
    private var cachedHoldThresholdMs: Long = DEFAULT_HOLD_THRESHOLD_MS.toLong()
    @Volatile
    private var cachedDockSide: String = "RIGHT"
    @Volatile
    private var lastPrefsRefreshUptimeMs: Long = 0L

    private val installedInProcess = AtomicBoolean(false)
    private val tapCaptureReceiverRegistered = AtomicBoolean(false)
    private val hasSentRecentMedia = AtomicBoolean(false)
    private val mediaTokenSeq = AtomicLong(0L)
    private val recentDecorLock = Any()
    private val recentDecorRefs = ArrayDeque<WeakReference<View>>()

    @Volatile
    private var useSystemBridgeRelay = false
    private val loggedBridgeRelaySwitch = AtomicBoolean(false)
    private val bridgeReplyHandler: Handler by lazy {
        val ht = HandlerThread("HyperHalo-BridgeReply").apply { isDaemon = true }
        ht.start()
        Handler(ht.looper)
    }

    private fun relayHostBridgeCall(
        context: Context,
        method: String,
        arg: String? = null,
        extras: Bundle? = null,
        withPfd: Boolean = false,
        awaitReply: Boolean = false,
        timeoutMs: Long = 1500L
    ): Bundle? {
        val intent = Intent(SystemServerHook.ACTION_HOST_BRIDGE_CALL).apply {
            setPackage("android")
            putExtra(SystemServerHook.KEY_RELAY_METHOD, method)
            if (arg != null) putExtra(SystemServerHook.KEY_RELAY_ARG, arg)
            if (extras != null) putExtra(SystemServerHook.KEY_RELAY_EXTRAS, extras)
            if (withPfd) putExtra(SystemServerHook.KEY_RELAY_WITH_PFD, true)
        }
        val canAwait = awaitReply && Looper.myLooper() != Looper.getMainLooper()
        if (!canAwait) {
            return runCatching {
                context.sendBroadcast(intent)
                Bundle().apply { putBoolean("ok", true) }
            }.getOrNull()
        }
        val latch = CountDownLatch(1)
        var replyData: Bundle? = null
        val replyMessenger = Messenger(object : Handler(bridgeReplyHandler.looper) {
            override fun handleMessage(msg: Message) {
                if (msg.what == SystemServerHook.MSG_BRIDGE_CALL_REPLY) {
                    replyData = msg.data?.also { it.classLoader = ContentCaptureHook::class.java.classLoader }
                    latch.countDown()
                }
            }
        })
        intent.putExtra("messenger", replyMessenger)
        val sent = runCatching {
            context.sendBroadcast(intent)
            true
        }.getOrDefault(false)
        if (!sent) return null
        val completed = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        return if (completed) replyData else null
    }

    private fun callPortalBridge(
        context: Context,
        method: String,
        arg: String? = null,
        extras: Bundle? = null,
        awaitReply: Boolean = false,
        timeoutMs: Long = 1500L
    ): Bundle? {
        if (!useSystemBridgeRelay) {
            try {
                val res = context.contentResolver.call(
                    PortalBridgeProvider.CONTENT_URI,
                    method,
                    arg,
                    extras
                )
                return res
            } catch (err: Throwable) {
                if (!isAuthorityBlockedError(err)) {
                    throw err
                }
                useSystemBridgeRelay = true
                if (loggedBridgeRelaySwitch.compareAndSet(false, true)) {
                    XposedReflect.logInfo(
                        xposedRef,
                        TAG,
                        "bridge authority hidden in ${context.packageName}; switching to system_server relay"
                    )
                }
            }
        }
        val reply = relayHostBridgeCall(
            context = context,
            method = method,
            arg = arg,
            extras = extras,
            withPfd = false,
            awaitReply = awaitReply,
            timeoutMs = timeoutMs
        ) ?: return null
        return if (awaitReply && Looper.myLooper() != Looper.getMainLooper()) {
            reply.getBundle(SystemServerHook.KEY_RELAY_REPLY_BUNDLE)
        } else {
            reply
        }
    }

    private fun openCaptureWriter(context: Context, ext: String): Pair<String, java.io.OutputStream>? {
        if (!useSystemBridgeRelay) {
            try {
                val alloc = context.contentResolver.call(
                    PortalBridgeProvider.CONTENT_URI,
                    PortalBridgeProvider.METHOD_ALLOC_CAPTURE,
                    ext,
                    null
                ) ?: return null
                val writeUri = alloc.getString(PortalBridgeProvider.KEY_WRITE_URI)?.let(Uri::parse) ?: return null
                val imagePath = alloc.getString(PortalBridgeProvider.KEY_IMAGE_PATH) ?: return null
                val out = context.contentResolver.openOutputStream(writeUri, "wt") ?: return null
                return imagePath to out
            } catch (err: Throwable) {
                if (!isAuthorityBlockedError(err)) {
                    throw err
                }
                useSystemBridgeRelay = true
                if (loggedBridgeRelaySwitch.compareAndSet(false, true)) {
                    XposedReflect.logInfo(
                        xposedRef,
                        TAG,
                        "bridge authority hidden in ${context.packageName}; switching to system_server relay"
                    )
                }
            }
        }
        val reply = relayHostBridgeCall(
            context = context,
            method = PortalBridgeProvider.METHOD_ALLOC_CAPTURE,
            arg = ext,
            extras = null,
            withPfd = true,
            awaitReply = true,
            timeoutMs = 2000L
        ) ?: return null
        val alloc = reply.getBundle(SystemServerHook.KEY_RELAY_REPLY_BUNDLE) ?: return null
        val imagePath = alloc.getString(PortalBridgeProvider.KEY_IMAGE_PATH) ?: return null
        @Suppress("DEPRECATION")
        val pfd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            reply.getParcelable(SystemServerHook.KEY_RELAY_PFD, ParcelFileDescriptor::class.java)
        } else {
            reply.getParcelable(SystemServerHook.KEY_RELAY_PFD) as? ParcelFileDescriptor
        } ?: return null
        return imagePath to ParcelFileDescriptor.AutoCloseOutputStream(pfd)
    }

    @Volatile
    private var xposedRef: XposedInterface? = null

    private fun refreshPrefsIfStale(prefs: SharedPreferences?, force: Boolean = false) {
        if (prefs == null) return
        val now = SystemClock.uptimeMillis()
        if (!force && lastPrefsRefreshUptimeMs != 0L && now - lastPrefsRefreshUptimeMs < PREFS_REFRESH_TTL_MS) {
            return
        }
        lastPrefsRefreshUptimeMs = now
        cachedHoldThresholdMs = runCatching {
            prefs.getInt("long_press_delay_ms", DEFAULT_HOLD_THRESHOLD_MS)
        }.getOrDefault(DEFAULT_HOLD_THRESHOLD_MS)
            .toLong()
            .coerceIn(400L, 1500L)
        cachedDockSide = runCatching {
            prefs.getString("default_dock_side", "RIGHT")
        }.getOrNull() ?: "RIGHT"
    }

    private fun pruneStaleTouchStatesLocked(nowUptime: Long) {
        val currentView = activeViewRef?.get()
        val currentState = activeTouchState
        if (currentView == null || currentState == null || nowUptime - currentState.downTime > TOUCH_STATE_STALE_TTL_MS) {
            activeViewRef = null
            activeTouchState = null
        }
        if (overflowTouchStates.isNotEmpty()) {
            val iter = overflowTouchStates.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (nowUptime - entry.value.downTime > TOUCH_STATE_STALE_TTL_MS) {
                    iter.remove()
                }
            }
        }
        hasOverflowTouchStates = overflowTouchStates.isNotEmpty()
        activeTrackedCount = (if (activeTouchState != null) 1 else 0) + overflowTouchStates.size
    }

    private fun putTouchState(view: View, state: TouchState) {
        synchronized(touchStatesLock) {
            pruneStaleTouchStatesLocked(state.downTime)
            val currentView = activeViewRef?.get()
            if (currentView == null || currentView === view) {
                activeViewRef = WeakReference(view)
                activeTouchState = state
            } else {
                overflowTouchStates[view] = state
            }
            hasOverflowTouchStates = overflowTouchStates.isNotEmpty()
            activeTrackedCount = (if (activeTouchState != null) 1 else 0) + overflowTouchStates.size
        }
    }

    private fun getTouchState(view: View): TouchState? {
        val active = activeTouchState
        if (active != null && activeViewRef?.get() === view) return active
        if (!hasOverflowTouchStates) return null
        return synchronized(touchStatesLock) {
            pruneStaleTouchStatesLocked(SystemClock.uptimeMillis())
            if (activeViewRef?.get() === view) {
                activeTouchState
            } else {
                overflowTouchStates[view]
            }
        }
    }

    private fun removeTouchState(view: View) {
        synchronized(touchStatesLock) {
            if (activeViewRef?.get() === view) {
                activeViewRef = null
                activeTouchState = null
            } else {
                overflowTouchStates.remove(view)
            }
            pruneStaleTouchStatesLocked(SystemClock.uptimeMillis())
        }
    }

    private fun cancelAllActiveTouchStates() {
        val runnablesToCancel = ArrayList<Runnable>(2)
        synchronized(touchStatesLock) {
            activeTouchState?.bigImageHoldRunnable?.let { runnablesToCancel.add(it) }
            activeTouchState?.bigImageHoldRunnable = null
            activeViewRef = null
            activeTouchState = null
            if (overflowTouchStates.isNotEmpty()) {
                for (st in overflowTouchStates.values) {
                    st.bigImageHoldRunnable?.let { runnablesToCancel.add(it) }
                    st.bigImageHoldRunnable = null
                }
                overflowTouchStates.clear()
            }
            hasOverflowTouchStates = false
            activeTrackedCount = 0
        }
        for (r in runnablesToCancel) {
            mainHandler.removeCallbacks(r)
        }
    }

    private fun cancelPendingPreExtract() {
        val runnable = pendingPreExtractRunnable ?: return
        mainHandler.removeCallbacks(runnable)
        pendingPreExtractRunnable = null
    }

    fun install(
        xposed: XposedInterface,
        pkgName: String,
        classLoader: ClassLoader? = null,
        prefs: SharedPreferences?
    ) {
        xposedRef = xposed
        if (!installedInProcess.compareAndSet(false, true)) {
            XposedReflect.logInfo(xposed, TAG, "skip duplicate install for $pkgName")
            return
        }

        refreshPrefsIfStale(prefs, force = true)
        if (pkgName in ZERO_HOOK_PKGS) {
            XposedReflect.logInfo(xposed, TAG, "zero-hook mode: skipped all in-process hooks for $pkgName")
            return
        }
        val enableLongPressDrag = runCatching {
            prefs?.getBoolean("bypass_long_press", true) != false
        }.getOrDefault(true)
        runCatching {
            runCatching {
                AnimatedMediaExtractor.installRuntimeHooks(xposed, pkgName, classLoader)
            }.onFailure {
                XposedReflect.logWarn(xposed, TAG, "runtime hooks skipped in $pkgName: ${it.message}")
            }
            runCatching {
                LivePhotoExtractor.installRuntimeHooks(xposed, pkgName, classLoader)
            }.onFailure {
                XposedReflect.logWarn(xposed, TAG, "live photo hooks skipped in $pkgName: ${it.message}")
            }
            if (LivePhotoExtractor.isSupportedPackage(pkgName)) {
                hookApplicationCreateForLazyLivePhotoHooks(xposed, pkgName)
            }
            hookWindowTouchPreExtract(xposed, pkgName, prefs, enableLongPressDrag)
            hookActivityResumeForTapCapture(xposed, pkgName)
            if (enableLongPressDrag) {
                hookLongPressDrag(xposed, pkgName, prefs)
            }
            XposedReflect.logInfo(xposed, TAG, "installed in $pkgName (longPressDrag=$enableLongPressDrag)")
        }.onFailure {
            installedInProcess.set(false)
            XposedReflect.logWarn(xposed, TAG, "failed in $pkgName: ${it.message}")
        }
    }

    private fun cancelXDecorTouchState() {
        val state = xDecorTouchState ?: return
        xDecorTouchState = null
        state.holdRunnable?.let { mainHandler.removeCallbacks(it) }
        state.holdRunnable = null
    }

    private fun resolveXMediaTrigger(
        xposed: XposedInterface,
        pkgName: String,
        decor: View,
        downX: Float,
        downY: Float,
        eventDownTime: Long
    ): View? {
        val appCtx = decor.context?.applicationContext ?: decor.context ?: return null
        val hostPkg = appCtx.packageName?.takeIf { it.isNotBlank() } ?: pkgName
        val candidates = findHitImageCandidates(decor, downX, downY, hostPkg)
        val cachedMedia = lastPreExtractedMedia
        val preHit = eventDownTime > 0L && (
            lastPreExtractHitDownTimeMs == eventDownTime ||
                (cachedMedia != null &&
                    cachedMedia.hostPkg == hostPkg &&
                    cachedMedia.eventDownTime == eventDownTime)
            )
        val preMiss = eventDownTime > 0L && lastPreExtractMissDownTimeMs == eventDownTime

        var target: View? = null
        var hitSource = "none"
        var probeSummary = "skipped"

        // 1. Pre-extract already succeeded for this touch
        if (preHit) {
            target = candidates.firstOrNull { XMediaExtractor.isXCaptureTargetView(it) }
                ?: candidates.firstOrNull()
                ?: decor
            hitSource = "pre-hit"
        }

        // 2. X GIF player surface (AsyncSurfaceTextureView / TextureView / SurfaceView / VideoOutputSurfaceHost / PlayerView)
        // Search ALL visible hit video output views across `decor`, even when `composeHost == null`.
        if (target == null) {
            val videoCandidates = ArrayList<View>(candidates.filter { XMediaExtractor.isXVideoOutputView(it) })
            if (videoCandidates.isEmpty()) {
                videoCandidates.addAll(XMediaExtractor.findVideoOutputViewsAtPoint(decor, downX, downY))
            }
            if (videoCandidates.isNotEmpty()) {
                val gifView = videoCandidates.firstOrNull { XMediaExtractor.extractTweetVideoUrlOnUiThread(it) != null }
                if (gifView != null) {
                    target = gifView
                    hitSource = "gif-surface"
                } else {
                    probeSummary = "videoCands=${videoCandidates.size},gifUrl=false"
                }
            }
        }

        // 3. Fast zero-disk-I/O Compose media probe (Semantics/LayoutNode + in-memory hints)
        if (target == null) {
            val composeHost = candidates.firstOrNull { XMediaExtractor.isXComposeHostView(it) }
                ?: findXComposeHostInDecor(decor)
            if (composeHost != null) {
                val probe = XMediaExtractor.probeComposeMediaAtPoint(composeHost, downX, downY)
                probeSummary = probe.summary
                if (probe.hit) {
                    target = composeHost
                    hitSource = "compose-${probe.strategy}"
                }
            } else {
                probeSummary = "composeHost=null"
            }
        }

        XposedReflect.logInfo(
            xposed,
            TAG,
            "x-hold pkg=$hostPkg hit=${target != null} src=$hitSource cands=${candidates.size} " +
                "preHit=$preHit preMiss=$preMiss down=(${downX.toInt()},${downY.toInt()}) $probeSummary"
        )
        return target
    }

    private fun findXComposeHostInDecor(root: View): View? {
        if (XMediaExtractor.isXComposeHostView(root)) return root
        if (root !is ViewGroup) return null
        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val v = queue.removeFirst()
            visited++
            if (v.visibility != View.VISIBLE) continue
            if (XMediaExtractor.isXComposeHostView(v)) return v
            if (v is ViewGroup) {
                for (i in v.childCount - 1 downTo 0) {
                    v.getChildAt(i)?.let { queue.addLast(it) }
                }
            }
        }
        return null
    }

    private fun cancelHostGestureAt(
        decor: View,
        downTime: Long,
        x: Float,
        y: Float,
        source: Int
    ) {
        var cancelEvent: MotionEvent? = null
        injectingCancel = true
        try {
            cancelEvent = MotionEvent.obtain(
                downTime,
                SystemClock.uptimeMillis(),
                MotionEvent.ACTION_CANCEL,
                x,
                y,
                0
            ).apply {
                this.source = source
            }
            decor.dispatchTouchEvent(cancelEvent)
        } catch (_: Throwable) {
        } finally {
            cancelEvent?.recycle()
            injectingCancel = false
        }
    }

    private fun hookWindowTouchPreExtract(
        xposed: XposedInterface,
        pkgName: String,
        prefs: SharedPreferences? = null,
        enableLongPressDrag: Boolean = true
    ) {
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
                val consumed = if (event != null && decor != null) {
                    onWindowTouchEvent(xposed, pkgName, decor, event, prefs, enableLongPressDrag)
                } else {
                    false
                }
                if (consumed) return@hookMethod true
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
            var consumed = false
            if (event != null) {
                val activity = chain.thisObject as? Activity
                val decor = activity?.window?.decorView
                if (decor != null) {
                    consumed = onWindowTouchEvent(xposed, pkgName, decor, event, prefs, enableLongPressDrag)
                }
            }
            if (consumed) return@hookMethod true
            chain.proceed()
        }
    }

    private fun onWindowTouchEvent(
        xposed: XposedInterface,
        pkgName: String,
        decor: View,
        event: MotionEvent,
        prefs: SharedPreferences? = null,
        enableLongPressDrag: Boolean = true
    ): Boolean {
        if (injectingCancel || injectingForwardTouch) return false
        val isXPkg = XMediaExtractor.isSupportedPackage(pkgName)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                trackDecorView(decor, pkgName)
                decor.context?.let { maybeRetryHostMessenger(it, pkgName) }
                // Capture window baseline lazily on hold/pre-extract trigger instead of every ACTION_DOWN
                // to avoid WindowManagerGlobal lock contention on normal taps and scrolls.
                baselineCapturedAtMs = 0L
                cancelPendingPreExtract()
                cancelXDecorTouchState()
                invalidatePreExtractedMediaState(decor.context, currentDownTime = event.downTime)
                pendingGestureMovedBeyondSlop = false
                if (event.pointerCount > 1) return false
                val downX = event.rawX
                val downY = event.rawY
                val downTime = event.downTime
                val density = decor.resources.displayMetrics.density
                val slopPx = MOVE_SLOP_DP * density
                val slopSqPx = slopPx * slopPx
                pendingDownX = downX
                pendingDownY = downY
                pendingDownTimeMs = downTime
                pendingDownUptimeMs = SystemClock.uptimeMillis()
                pendingMoveSlopSqPx = slopSqPx

                val decorRef = WeakReference(decor)
                var selfRunnable: Runnable? = null
                val runnable = Runnable {
                    if (pendingPreExtractRunnable !== selfRunnable || pendingDownTimeMs != downTime) {
                        return@Runnable
                    }
                    pendingPreExtractRunnable = null
                    val d = decorRef.get() ?: return@Runnable
                    if (!d.isAttachedToWindow) return@Runnable
                    captureBaselineWindowsIfNeeded()
                    runDelayedDecorPreExtract(xposed, pkgName, d, downX, downY, downTime)
                }
                selfRunnable = runnable
                pendingPreExtractRunnable = runnable
                mainHandler.postDelayed(runnable, PRE_EXTRACT_DELAY_MS)

                if (isXPkg && enableLongPressDrag) {
                    refreshPrefsIfStale(prefs)
                    val xHoldMs = resolveXHoldTimeoutMs(cachedHoldThresholdMs)
                    val dragPx = DRAG_THRESHOLD_DP * density
                    val state = XDecorTouchState(
                        decorRef = decorRef,
                        downX = downX,
                        downY = downY,
                        downTime = SystemClock.uptimeMillis(),
                        eventDownTime = downTime,
                        eventSource = event.source,
                        holdThresholdMs = xHoldMs,
                        moveSlopSqPx = slopSqPx,
                        dragThresholdPx = dragPx,
                        lastX = event.x,
                        lastY = event.y,
                        lastRawX = downX,
                        lastRawY = downY
                    )
                    val holdRunnable = Runnable {
                        if (xDecorTouchState !== state || state.triggered) return@Runnable
                        if (isWithinRecentDirectCaptureWindow(lastDirectCaptureDispatchedAtMs, SystemClock.uptimeMillis())) {
                            cancelXDecorTouchState()
                            return@Runnable
                        }
                        state.holdRunnable = null
                        val d = state.decorRef.get() ?: run {
                            cancelXDecorTouchState()
                            return@Runnable
                        }
                        if (!d.isAttachedToWindow) {
                            cancelXDecorTouchState()
                            return@Runnable
                        }
                        val targetView = resolveXMediaTrigger(
                            xposed = xposed,
                            pkgName = pkgName,
                            decor = d,
                            downX = state.downX,
                            downY = state.downY,
                            eventDownTime = state.eventDownTime
                        )
                        if (targetView == null) {
                            cancelXDecorTouchState()
                            return@Runnable
                        }
                        val appCtx = d.context?.applicationContext ?: d.context
                        val hostPkg = appCtx?.packageName?.takeIf { it.isNotBlank() } ?: pkgName
                        captureBaselineWindowsIfNeeded()
                        val side = resolveLongPressDockSide(cachedDockSide, state.lastRawX - state.downX)
                        val dispatched = dispatchCapturedView(
                            view = targetView,
                            pkgName = hostPkg,
                            side = side,
                            touchX = state.downX,
                            touchY = state.downY,
                            eventDownTime = state.eventDownTime,
                            hitX = state.downX,
                            hitY = state.downY,
                            preVerifiedXMedia = true,
                            requireCharge = resolveXRequireCharge(isXPkg = true, isStationaryHold = true)
                        )
                        if (dispatched) {
                            state.triggered = true
                            cancelHostGestureAt(
                                decor = d,
                                downTime = state.eventDownTime,
                                x = state.lastX,
                                y = state.lastY,
                                source = state.eventSource
                            )
                        } else {
                            cancelXDecorTouchState()
                        }
                    }
                    state.holdRunnable = holdRunnable
                    xDecorTouchState = state
                    mainHandler.postDelayed(holdRunnable, xHoldMs)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val isSamePendingGesture = pendingDownTimeMs > 0L && event.downTime == pendingDownTimeMs
                if (event.pointerCount > 1) {
                    if (pendingPreExtractRunnable != null) {
                        cancelPendingPreExtract()
                    }
                    if (isSamePendingGesture) {
                        pendingGestureMovedBeyondSlop = true
                        pendingDownTimeMs = -1L
                    }
                    invalidatePreExtractedMediaState(decor.context)
                } else if (isSamePendingGesture) {
                    val dx = event.rawX - pendingDownX
                    val dy = event.rawY - pendingDownY
                    if (dx * dx + dy * dy > pendingMoveSlopSqPx) {
                        pendingGestureMovedBeyondSlop = true
                        if (pendingPreExtractRunnable != null) {
                            cancelPendingPreExtract()
                        }
                        val heldMs = SystemClock.uptimeMillis() - pendingDownUptimeMs
                        val effectiveHoldMs = if (isXPkg) {
                            resolveXHoldTimeoutMs(cachedHoldThresholdMs)
                        } else {
                            cachedHoldThresholdMs
                        }
                        val preserveForHorizontalDrag = shouldPreservePreExtractForHorizontalDrag(
                            heldMs = heldMs,
                            holdThresholdMs = effectiveHoldMs,
                            dx = dx,
                            dy = dy,
                            hasActiveLongPressTrack = (activeTrackedCount > 0 || xDecorTouchState != null)
                        )
                        if (!preserveForHorizontalDrag) {
                            pendingDownTimeMs = -1L
                            invalidatePreExtractedMediaState(decor.context)
                        }
                    }
                } else if (pendingPreExtractRunnable != null) {
                    val dx = event.rawX - pendingDownX
                    val dy = event.rawY - pendingDownY
                    if (dx * dx + dy * dy > pendingMoveSlopSqPx) {
                        cancelPendingPreExtract()
                    }
                }
                if (isXPkg) {
                    val state = xDecorTouchState
                    if (state != null && state.eventDownTime == event.downTime) {
                        if (state.triggered) return true
                        if (event.pointerCount > 1) {
                            cancelXDecorTouchState()
                            return false
                        }
                        state.lastX = event.x
                        state.lastY = event.y
                        state.lastRawX = event.rawX
                        state.lastRawY = event.rawY
                        val dx = event.rawX - state.downX
                        val dy = event.rawY - state.downY
                        val heldMs = SystemClock.uptimeMillis() - state.downTime
                        if (heldMs < state.holdThresholdMs) {
                            if (dx * dx + dy * dy > state.moveSlopSqPx) {
                                cancelXDecorTouchState()
                            }
                        } else if (abs(dx) > state.dragThresholdPx && abs(dx) > abs(dy) * 1.3f) {
                            state.holdRunnable?.let { mainHandler.removeCallbacks(it) }
                            state.holdRunnable = null
                            val targetView = resolveXMediaTrigger(
                                xposed = xposed,
                                pkgName = pkgName,
                                decor = decor,
                                downX = state.downX,
                                downY = state.downY,
                                eventDownTime = state.eventDownTime
                            )
                            if (targetView != null) {
                                val appCtx = decor.context?.applicationContext ?: decor.context
                                val hostPkg = appCtx?.packageName?.takeIf { it.isNotBlank() } ?: pkgName
                                captureBaselineWindowsIfNeeded()
                                val side = resolveLongPressDockSide(cachedDockSide, dx)
                                val dispatched = dispatchCapturedView(
                                    view = targetView,
                                    pkgName = hostPkg,
                                    side = side,
                                    touchX = event.rawX,
                                    touchY = event.rawY,
                                    eventDownTime = state.eventDownTime,
                                    hitX = state.downX,
                                    hitY = state.downY,
                                    preVerifiedXMedia = true,
                                    requireCharge = resolveXRequireCharge(isXPkg = true, isStationaryHold = true)
                                )
                                if (dispatched) {
                                    state.triggered = true
                                    cancelHostGesture(decor, event)
                                    return true
                                }
                            }
                            cancelXDecorTouchState()
                        }
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                if (pendingPreExtractRunnable != null) {
                    cancelPendingPreExtract()
                }
                if (pendingGestureMovedBeyondSlop) {
                    pendingGestureMovedBeyondSlop = false
                    pendingDownTimeMs = -1L
                    invalidatePreExtractedMediaState(decor.context)
                }
                if (isXPkg) {
                    val state = xDecorTouchState
                    if (state != null && state.eventDownTime == event.downTime) {
                        val wasTriggered = state.triggered
                        cancelXDecorTouchState()
                        if (wasTriggered) return true
                    } else {
                        cancelXDecorTouchState()
                    }
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (pendingPreExtractRunnable != null) {
                    cancelPendingPreExtract()
                }
                pendingGestureMovedBeyondSlop = true
                pendingDownTimeMs = -1L
                invalidatePreExtractedMediaState(decor.context)
                if (isXPkg) {
                    cancelXDecorTouchState()
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                if (pendingPreExtractRunnable != null) {
                    cancelPendingPreExtract()
                }
                if (isXPkg) {
                    cancelXDecorTouchState()
                }
            }
        }
        return false
    }

    private fun scheduleDelayedSingleViewPreExtract(
        xposed: XposedInterface,
        pkgName: String,
        view: View,
        event: MotionEvent
    ) {
        cancelPendingPreExtract()
        invalidatePreExtractedMediaState(view.context, currentDownTime = event.downTime)
        pendingGestureMovedBeyondSlop = false
        if (event.pointerCount > 1) return
        val downX = event.rawX
        val downY = event.rawY
        val downTime = event.downTime
        val slopPx = MOVE_SLOP_DP * view.resources.displayMetrics.density
        pendingDownX = downX
        pendingDownY = downY
        pendingDownTimeMs = downTime
        pendingDownUptimeMs = SystemClock.uptimeMillis()
        pendingMoveSlopSqPx = slopPx * slopPx

        val viewRef = WeakReference(view)
        var selfRunnable: Runnable? = null
        val runnable = Runnable {
            if (pendingPreExtractRunnable !== selfRunnable || pendingDownTimeMs != downTime) {
                return@Runnable
            }
            pendingPreExtractRunnable = null
            val v = viewRef.get() ?: return@Runnable
            if (!v.isAttachedToWindow) return@Runnable
            val appCtx = v.context?.applicationContext ?: v.context ?: return@Runnable
            val hostPkg = appCtx.packageName?.takeIf { it.isNotBlank() } ?: pkgName
            captureBaselineWindowsIfNeeded()
            dispatchAsyncPreExtract(
                xposed = xposed,
                appCtx = appCtx,
                hostPkg = hostPkg,
                candidates = listOf(v),
                downX = downX,
                downY = downY,
                eventDownTime = downTime
            )
        }
        selfRunnable = runnable
        pendingPreExtractRunnable = runnable
        mainHandler.postDelayed(runnable, PRE_EXTRACT_DELAY_MS)
    }

    private val customImageViewClassCacheLock = Any()
    private val customImageViewClassCache = WeakHashMap<Class<*>, Boolean>()

    private sealed class DrawableProbe {
        data class Found(val drawable: Drawable) : DrawableProbe()
        data object NullReturned : DrawableProbe()
        data object NoMethod : DrawableProbe()
    }

    private fun isInsideDouyinCommentContainer(view: View): Boolean {
        var cur: View? = view
        var up = 0
        while (cur != null && up < 16) {
            if (isDouyinCommentContainerClassOrResName(cur.javaClass.name)) return true
            val id = cur.id
            if (id != View.NO_ID) {
                val entryName = runCatching { cur.resources.getResourceEntryName(id) }.getOrNull()
                if (isDouyinCommentContainerClassOrResName(entryName)) return true
            }
            cur = cur.parent as? View
            up++
        }
        return false
    }

    private fun isCustomContentImageView(view: View): Boolean {
        if (view is ViewGroup) return false
        val cls = view.javaClass
        synchronized(customImageViewClassCacheLock) {
            customImageViewClassCache[cls]?.let { return it }
        }
        var matched = false
        var cur: Class<*>? = cls
        var hops = 0
        while (cur != null && hops < 8) {
            val name = cur.name
            if (name == "android.view.View" || name == "android.widget.ImageView" || name == "java.lang.Object") {
                break
            }
            if (isCustomContentImageViewClassName(name)) {
                matched = true
                break
            }
            cur = cur.superclass
            hops++
        }
        synchronized(customImageViewClassCacheLock) {
            if (customImageViewClassCache.size >= 512) customImageViewClassCache.clear()
            customImageViewClassCache[cls] = matched
        }
        return matched
    }

    private fun isWeChatMaskImageWidget(view: View): Boolean =
        isCustomContentImageView(view) ||
            (view.javaClass.name.startsWith("com.tencent.mm.") && view.javaClass.name.endsWith("MaskImageView"))

    private fun captureBaselineWindowsIfNeeded() {
        if (baselineCapturedAtMs != 0L) return
        baselineWindowHashes = collectVisibleWindowRoots().map { System.identityHashCode(it) }.toSet()
        baselineCapturedAtMs = SystemClock.uptimeMillis()
    }

    private fun isAllowedLongPressViewGroup(view: View, pkgName: String, isXPkg: Boolean = XMediaExtractor.isSupportedPackage(pkgName)): Boolean {
        if (view !is ViewGroup) return false
        val cls = view.javaClass
        val classMatched = allowedLongPressViewGroupCache[cls] ?: isAllowedLongPressViewGroupClassName(cls.name, pkgName).also {
            if (allowedLongPressViewGroupCache.size >= 512) allowedLongPressViewGroupCache.clear()
            allowedLongPressViewGroupCache[cls] = it
        }
        if (classMatched) return true
        if (isXPkg && XMediaExtractor.isXComposeHostView(view)) {
            return true
        }
        return false
    }

    private fun hasHitInteractiveLeafChild(
        group: ViewGroup,
        rawX: Float,
        rawY: Float,
        pkgName: String,
        isLivePkg: Boolean = LivePhotoExtractor.isSupportedPackage(pkgName),
        isXPkg: Boolean = XMediaExtractor.isSupportedPackage(pkgName)
    ): Boolean {
        val loc = hitLeafLocScratch
        fun visit(parent: ViewGroup, depth: Int): Boolean {
            if (depth > 6) return false
            for (i in parent.childCount - 1 downTo 0) {
                val child = parent.getChildAt(i) ?: continue
                if (child.visibility != View.VISIBLE || child.alpha <= 0.01f) continue
                child.getLocationOnScreen(loc)
                if (rawX < loc[0] || rawX > loc[0] + child.width || rawY < loc[1] || rawY > loc[1] + child.height) {
                    continue
                }
                if (child is ViewGroup) {
                    if (visit(child, depth + 1)) return true
                } else {
                    val isLeafTarget = child is TextView ||
                        child is ImageView ||
                        isCustomContentImageView(child) ||
                        AnimatedMediaExtractor.isLikelyAnimatedViewClass(child.javaClass) ||
                        (isLivePkg && LivePhotoExtractor.isLikelyLivePhotoView(child, pkgName)) ||
                        (isXPkg && XMediaExtractor.isXVideoOutputView(child))
                    if (isLeafTarget) return true
                }
            }
            return false
        }
        return visit(group, 0)
    }

    private fun isDecorativeImageResourceId(view: View, allowMaskToken: Boolean): Boolean {
        val id = view.id
        if (id == View.NO_ID) return false
        val cacheKey = (id.toLong() shl 1) or (if (allowMaskToken) 1L else 0L)
        decorativeResIdCache[cacheKey]?.let { return it }
        val entryName = runCatching { view.resources.getResourceEntryName(id) }.getOrNull()
        val matched = isDecorativeImageResourceName(entryName, allowMaskToken = allowMaskToken)
        if (decorativeResIdCache.size >= 512) decorativeResIdCache.clear()
        decorativeResIdCache[cacheKey] = matched
        return matched
    }

    private fun probeViewDrawable(view: View): DrawableProbe {
        if (view is ImageView) {
            return view.drawable?.let { DrawableProbe.Found(it) } ?: DrawableProbe.NullReturned
        }
        val cls = view.javaClass
        val method: Method? = synchronized(getDrawableMethodCacheLock) {
            if (getDrawableMethodCache.containsKey(cls)) {
                getDrawableMethodCache[cls]
            } else {
                val resolved = runCatching { cls.getMethod("getDrawable") }.getOrNull()
                if (getDrawableMethodCache.size >= 512) getDrawableMethodCache.clear()
                getDrawableMethodCache[cls] = resolved
                resolved
            }
        }
        if (method == null) return DrawableProbe.NoMethod
        val res = runCatching { method.invoke(view) as? Drawable }.getOrNull()
        return if (res != null) DrawableProbe.Found(res) else DrawableProbe.NullReturned
    }

    private fun hasNonEmptyDrawableOrBitmapField(view: View): Boolean {
        var cur: Class<*>? = view.javaClass
        var hops = 0
        while (cur != null && hops < 5) {
            val name = cur.name
            if (name == "android.view.View" || name == "java.lang.Object") break
            for (field in cur.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                val fieldName = field.name
                if (fieldName == "mBackground" || fieldName == "mForeground") continue
                val type = field.type
                if (Bitmap::class.java.isAssignableFrom(type)) {
                    val bmp = runCatching {
                        field.isAccessible = true
                        field.get(view) as? Bitmap
                    }.getOrNull()
                    if (bmp != null && !bmp.isRecycled && bmp.width > 1 && bmp.height > 1) {
                        return true
                    }
                } else if (Drawable::class.java.isAssignableFrom(type)) {
                    val d = runCatching {
                        field.isAccessible = true
                        field.get(view) as? Drawable
                    }.getOrNull()
                    if (d != null && d !is ColorDrawable) {
                        return true
                    }
                }
            }
            cur = cur.superclass
            hops++
        }
        return false
    }

    private fun runDelayedDecorPreExtract(
        xposed: XposedInterface,
        pkgName: String,
        decor: View,
        downX: Float,
        downY: Float,
        eventDownTime: Long = -1L
    ) {
        val appCtx = decor.context?.applicationContext ?: decor.context ?: return
        val hostPkg = appCtx.packageName?.takeIf { it.isNotBlank() } ?: pkgName
        val isLivePkg = LivePhotoExtractor.isSupportedPackage(hostPkg)
        val isXPkg = XMediaExtractor.isSupportedPackage(hostPkg)
        val candidates = findHitImageCandidates(decor, downX, downY, hostPkg)
        val hasImageCandidate = candidates.isNotEmpty() &&
            candidates.any {
                it is ImageView ||
                    isCustomContentImageView(it) ||
                    AnimatedMediaExtractor.isLikelyAnimatedView(it) ||
                    (isLivePkg && LivePhotoExtractor.isLikelyLivePhotoView(it, hostPkg)) ||
                    (isXPkg && XMediaExtractor.isXCaptureTargetView(it))
            }
        if (!hasImageCandidate) {
            invalidatePreExtractedMediaState(appCtx)
            return
        }

        dispatchAsyncPreExtract(
            xposed = xposed,
            appCtx = appCtx,
            hostPkg = hostPkg,
            candidates = candidates,
            downX = downX,
            downY = downY,
            eventDownTime = eventDownTime
        )
    }

    private fun invalidatePreExtractedMediaState(context: Context?, currentDownTime: Long = -1L) {
        val cached = lastPreExtractedMedia
        val cachedIsStale = cached != null && (currentDownTime <= 0L || cached.eventDownTime != currentDownTime)
        if (cachedIsStale) {
            lastPreExtractedMedia = null
        }
        val inflightIsStale = activePreExtractLatch != null &&
            (currentDownTime <= 0L || activePreExtractDownTimeMs != currentDownTime)
        val bridgeIsStale = hasSentRecentMedia.get() &&
            (currentDownTime <= 0L || lastSentRecentMediaDownTimeMs != currentDownTime)
        val clearedBridge = bridgeIsStale && hasSentRecentMedia.compareAndSet(true, false)
        if (cachedIsStale || inflightIsStale || clearedBridge) {
            mediaTokenSeq.incrementAndGet()
        }
        if (clearedBridge) {
            lastSentRecentMediaDownTimeMs = -1L
            val appCtx = context?.applicationContext ?: context
            if (appCtx != null) {
                preExtractExecutor.execute {
                    clearRecentMediaOnBridge(appCtx)
                }
            }
        }
    }

    private fun recordPreExtractedMedia(
        hostPkg: String,
        view: View,
        eventDownTime: Long,
        touchX: Float,
        touchY: Float,
        payloadType: PayloadType,
        imagePath: String?,
        reusableOnConfirmedCapture: Boolean,
        expectedSeq: Long = -1L
    ) {
        if (imagePath.isNullOrBlank()) return
        if (expectedSeq > 0L && mediaTokenSeq.get() != expectedSeq) return
        lastPreExtractedMedia = LastPreExtractedMedia(
            hostPkg = hostPkg,
            viewIdentity = System.identityHashCode(view),
            eventDownTime = eventDownTime,
            touchX = touchX,
            touchY = touchY,
            payloadType = payloadType,
            imagePath = imagePath,
            timestampMs = SystemClock.uptimeMillis(),
            reusableOnConfirmedCapture = reusableOnConfirmedCapture
        )
    }

    private fun findReusablePreExtractedMedia(
        pkgName: String,
        view: View,
        eventDownTime: Long,
        touchX: Float,
        touchY: Float,
        density: Float
    ): LastPreExtractedMedia? {
        val cached = lastPreExtractedMedia ?: return null
        if (!cached.reusableOnConfirmedCapture) return null
        val matched = isReusablePreExtractedMediaMatch(
            cachedHostPkg = cached.hostPkg,
            cachedViewIdentity = cached.viewIdentity,
            cachedEventDownTime = cached.eventDownTime,
            cachedTouchX = cached.touchX,
            cachedTouchY = cached.touchY,
            cachedImagePath = cached.imagePath,
            cachedTimestampMs = cached.timestampMs,
            reqHostPkg = pkgName,
            reqViewIdentity = System.identityHashCode(view),
            reqEventDownTime = eventDownTime,
            reqTouchX = touchX,
            reqTouchY = touchY,
            density = density,
            nowMs = SystemClock.uptimeMillis()
        )
        return if (matched) cached else null
    }

    private fun findPreExtractedStaticFallback(
        pkgName: String,
        view: View,
        eventDownTime: Long,
        touchX: Float,
        touchY: Float,
        density: Float
    ): LastPreExtractedMedia? {
        val cached = lastPreExtractedMedia ?: return null
        if (cached.payloadType != PayloadType.IMAGE) return null
        val matched = isReusablePreExtractedMediaMatch(
            cachedHostPkg = cached.hostPkg,
            cachedViewIdentity = cached.viewIdentity,
            cachedEventDownTime = cached.eventDownTime,
            cachedTouchX = cached.touchX,
            cachedTouchY = cached.touchY,
            cachedImagePath = cached.imagePath,
            cachedTimestampMs = cached.timestampMs,
            reqHostPkg = pkgName,
            reqViewIdentity = System.identityHashCode(view),
            reqEventDownTime = eventDownTime,
            reqTouchX = touchX,
            reqTouchY = touchY,
            density = density,
            nowMs = SystemClock.uptimeMillis()
        )
        return if (matched) cached else null
    }

    private fun dispatchAsyncPreExtract(
        xposed: XposedInterface,
        appCtx: Context,
        hostPkg: String,
        candidates: List<View>,
        downX: Float,
        downY: Float,
        eventDownTime: Long = -1L
    ) {
        lastSentRecentMediaDownTimeMs = eventDownTime
        hasSentRecentMedia.set(true)
        val seq = mediaTokenSeq.incrementAndGet()
        val token = "$hostPkg:$seq"
        val candidateRefs = candidates.map { WeakReference(it) }
        val preExtractLatch = CountDownLatch(1)
        activePreExtractLatch = preExtractLatch
        activePreExtractDownTimeMs = eventDownTime

        preExtractExecutor.execute {
            if (mediaTokenSeq.get() != seq) {
                preExtractLatch.countDown()
                return@execute
            }

            beginRecentMediaOnBridge(appCtx, hostPkg, downX, downY, token)
            if (mediaTokenSeq.get() != seq) {
                runCatching { abortRecentMediaOnBridge(appCtx, hostPkg, token) }
                preExtractLatch.countDown()
                return@execute
            }

            var relayed = false
            val diags = ArrayList<String>(3)
            val isLivePkg = LivePhotoExtractor.isSupportedPackage(hostPkg)
            val isXPkg = XMediaExtractor.isSupportedPackage(hostPkg)
            var deferredStaticView: View? = null
            var livePhotoAttempts = 0
            var firstLiveElapsedMs = 0L
            var blockAnimatedAfterIdx0Static = false
            val isCancelled: () -> Boolean = { mediaTokenSeq.get() != seq }
            try {
                for ((idx, ref) in candidateRefs.withIndex()) {
                    if (isCancelled()) break
                    val view = ref.get() ?: continue

                    // X (com.twitter.android): Compose Coil3 images + Media3 tweet_video GIFs
                    if (isXPkg && XMediaExtractor.isXCaptureTargetView(view)) {
                        val xRes = runCatching {
                            XMediaExtractor.extractAtPoint(
                                view = view,
                                appCtx = appCtx,
                                touchX = downX,
                                touchY = downY,
                                allowNetworkUpgrade = false,
                                isCancelled = isCancelled
                            )
                        }.getOrNull()
                        if (xRes != null && !isCancelled()) {
                            when (xRes) {
                                is XMediaExtractor.XMediaResult.Gif -> {
                                    val path = relayAnimatedMediaToBridgeReturningPath(
                                        appCtx,
                                        AnimatedMediaExtractor.ExtractedMedia("gif", xRes.bytes),
                                        hostPkg,
                                        downX,
                                        downY,
                                        token
                                    )
                                    if (path != null) {
                                        relayed = true
                                        recordPreExtractedMedia(
                                            hostPkg, view, eventDownTime, downX, downY,
                                            PayloadType.GIF, path, reusableOnConfirmedCapture = true,
                                            expectedSeq = seq
                                        )
                                        break
                                    }
                                }
                                is XMediaExtractor.XMediaResult.Image -> {
                                    val path = relayStaticImageToBridgeReturningPath(
                                        appCtx,
                                        AnimatedMediaExtractor.ExtractedMedia(xRes.ext, xRes.bytes),
                                        hostPkg,
                                        downX,
                                        downY,
                                        token
                                    )
                                    if (path != null) {
                                        relayed = true
                                        // Only reuse on confirmed drag if already full/high-res (not low-res thumb needing orig upgrade)
                                        recordPreExtractedMedia(
                                            hostPkg, view, eventDownTime, downX, downY,
                                            PayloadType.IMAGE, path, reusableOnConfirmedCapture = !xRes.isLowRes,
                                            expectedSeq = seq
                                        )
                                        break
                                    }
                                }
                            }
                        }
                        if (idx >= 2) break
                        continue
                    }

                    val isCoolApkComposePreview = hostPkg == "com.coolapk.market" &&
                        isCoolApkComposePreviewView(view)
                    val canExtractImage = view is ImageView ||
                        isCustomContentImageView(view) ||
                        AnimatedMediaExtractor.isLikelyAnimatedView(view) ||
                        isCoolApkComposePreview
                    val isDedicatedEmoji = isDedicatedEmojiViewClassName(view.javaClass.name)
                    val isConfirmedAnimated = isLivePkg && canExtractImage && !isDedicatedEmoji &&
                        runCatching { AnimatedMediaExtractor.isConfirmedAnimatedDrawable(view) }.getOrDefault(false)
                    val nextCandidateView = if (isDouyinPackageName(hostPkg) && idx == 0) candidateRefs.getOrNull(idx + 1)?.get() else null
                    val inComment = isDouyinPackageName(hostPkg) && idx == 0 && isInsideDouyinCommentContainer(view)
                    val nextInSameComment = inComment && nextCandidateView != null && isInsideDouyinCommentContainer(nextCandidateView)
                    val blockDouyinIdx1 = isDouyinPackageName(hostPkg) && idx == 0 &&
                        shouldBlockDouyinFallbackToIdx1(
                            hostPkg = hostPkg,
                            idx = idx,
                            viewWidth = view.width,
                            viewHeight = view.height,
                            density = view.resources.displayMetrics.density,
                            inCommentContainer = inComment,
                            nextViewWidth = nextCandidateView?.width ?: -1,
                            nextViewHeight = nextCandidateView?.height ?: -1,
                            nextInSameCommentContainer = nextInSameComment,
                            screenWidth = view.resources.displayMetrics.widthPixels,
                            screenHeight = view.resources.displayMetrics.heightPixels
                        )

                    if (isLivePkg && !shouldPrioritizeAnimatedBeforeLive(isDedicatedEmoji, isConfirmedAnimated)) {
                        // Priority 1 for live-photo apps: try LivePhoto BEFORE AnimatedMediaExtractor
                        val shouldTryLive = !isCancelled() && (
                            livePhotoAttempts == 0 ||
                                (livePhotoAttempts == 1 && (LivePhotoExtractor.isLikelyLivePhotoView(view, hostPkg) || firstLiveElapsedMs < 80L))
                            )
                        if (shouldTryLive) {
                            livePhotoAttempts++
                            val liveStartMs = SystemClock.uptimeMillis()
                            val live = runCatching {
                                LivePhotoExtractor.extractFromView(view, coverBitmapHint = null, isCancelled = isCancelled)
                            }.getOrNull()
                            if (livePhotoAttempts == 1) {
                                firstLiveElapsedMs = SystemClock.uptimeMillis() - liveStartMs
                            }
                            if (live != null && !isCancelled()) {
                                val path = relayLivePhotoToBridgeReturningPath(appCtx, live, hostPkg, downX, downY, token)
                                if (path != null) {
                                    relayed = true
                                    recordPreExtractedMedia(
                                        hostPkg, view, eventDownTime, downX, downY,
                                        PayloadType.LIVE_PHOTO, path, reusableOnConfirmedCapture = true,
                                        expectedSeq = seq
                                    )
                                    if (BuildConfig.DEBUG) {
                                        XposedReflect.logInfo(
                                            xposed,
                                            TAG,
                                            "relayed live photo (${live.jpegMotionPhotoBytes.size}B) via ${live.source} in $hostPkg"
                                        )
                                    }
                                    break
                                }
                            }
                        }

                        if (canExtractImage && deferredStaticView == null) {
                            deferredStaticView = view
                        }

                        // If idx == 0 is a loaded static photo and LivePhoto missed:
                        // - If idx == 1 is a live-photo candidate (e.g. Douyin TTVideoEngine / LivePhoto player view),
                        //   keep going so LivePhotoExtractor runs on idx == 1, while strictly blocking
                        //   AnimatedMediaExtractor on idx >= 1 (prevents Douyin 156x156 shield GIF leaks).
                        // - Otherwise break immediately.
                        val isLoadedStatic = canExtractImage && runCatching {
                            AnimatedMediaExtractor.isLoadedStaticImageView(view)
                        }.getOrDefault(false)
                        if (idx == 0 && isLoadedStatic && hostPkg != "com.coolapk.market") {
                            val nextView = candidateRefs.getOrNull(idx + 1)?.get()
                            // In Douyin, LivePhotoExtractor.extractFromView(idx0) already inspects
                            // overlappingPlayers, visible sibling surfaces, cover-token hooks, and
                            // slide ImageUrlStruct. Falling through to idx1 after idx0 static miss
                            // strips idx0's Fresco cover tokens and can bleed a background player.
                            val hasNextLiveCandidate = !isDouyinPackageName(hostPkg) &&
                                isLivePkg && !blockDouyinIdx1 && nextView != null &&
                                runCatching { LivePhotoExtractor.isLikelyLivePhotoView(nextView, hostPkg) }.getOrDefault(false)
                            if (shouldBreakAfterIdx0StaticMiss(isLivePkg, idx, isLoadedStatic, hasNextLiveCandidate)) {
                                break
                            }
                            blockAnimatedAfterIdx0Static = true
                            continue
                        }

                        // Priority 2: AnimatedMedia (passive pre-extract skips UI-thread 28-frame sampling!)
                        if (canExtractImage && !isCancelled() && !shouldSkipAnimatedOnFallbackView(blockAnimatedAfterIdx0Static, idx)) {
                            val res = runCatching {
                                AnimatedMediaExtractor.extractFromViewWithDiagnostics(
                                    view = view,
                                    allowUiFrameSampling = false,
                                    isCancelled = isCancelled
                                )
                            }.onFailure { err ->
                                if (diags.size < 3) diags += "err:${err.javaClass.simpleName}:${err.message}"
                            }.getOrNull()
                            if (res != null) {
                                if (diags.size < 3 && res.diagnostic.isNotEmpty()) diags += res.diagnostic
                                val media = res.media
                                if (media != null && !isCancelled()) {
                                    val path = relayAnimatedMediaToBridgeReturningPath(appCtx, media, hostPkg, downX, downY, token)
                                    if (path != null) {
                                        relayed = true
                                        recordPreExtractedMedia(
                                            hostPkg, view, eventDownTime, downX, downY,
                                            PayloadType.GIF, path, reusableOnConfirmedCapture = true,
                                            expectedSeq = seq
                                        )
                                        if (BuildConfig.DEBUG) {
                                            XposedReflect.logInfo(
                                                xposed,
                                                TAG,
                                                "relayed ${media.ext} (${media.bytes.size}B) via ${res.diagnostic} in $hostPkg"
                                            )
                                        }
                                        break
                                    }
                                }
                            }
                        }
                        if (blockDouyinIdx1 || blockAnimatedAfterIdx0Static || idx >= 2) break
                    } else {
                        // Dedicated emoji views or non-live-photo apps: AnimatedMedia -> StaticOriginal
                        if (canExtractImage && !isCancelled()) {
                            val res = runCatching {
                                AnimatedMediaExtractor.extractFromViewWithDiagnostics(
                                    view = view,
                                    allowUiFrameSampling = false,
                                    isCancelled = isCancelled
                                )
                            }.onFailure { err ->
                                if (diags.size < 3) diags += "err:${err.javaClass.simpleName}:${err.message}"
                            }.getOrNull()
                            if (res != null) {
                                if (diags.size < 3 && res.diagnostic.isNotEmpty()) diags += res.diagnostic
                                val media = res.media
                                if (media != null && !isCancelled()) {
                                    val path = relayAnimatedMediaToBridgeReturningPath(appCtx, media, hostPkg, downX, downY, token)
                                    if (path != null) {
                                        relayed = true
                                        recordPreExtractedMedia(
                                            hostPkg, view, eventDownTime, downX, downY,
                                            PayloadType.GIF, path, reusableOnConfirmedCapture = true,
                                            expectedSeq = seq
                                        )
                                        break
                                    }
                                }
                            }
                        }
                        if (canExtractImage && deferredStaticView == null) {
                            deferredStaticView = view
                        }
                        if (!isLivePkg && canExtractImage && !isCancelled()) {
                            val staticMedia = runCatching {
                                AnimatedMediaExtractor.extractOriginalStaticImageFromView(view, isCancelled)
                            }.getOrNull()
                            if (staticMedia != null && !isCancelled()) {
                                val path = relayStaticImageToBridgeReturningPath(appCtx, staticMedia, hostPkg, downX, downY, token)
                                if (path != null) {
                                    relayed = true
                                    val isConfirmedStatic = hostPkg != "com.coolapk.market" &&
                                        !AnimatedMediaExtractor.isLikelyAnimatedView(view) &&
                                        runCatching { AnimatedMediaExtractor.isLoadedStaticImageView(view) }.getOrDefault(false)
                                    recordPreExtractedMedia(
                                        hostPkg, view, eventDownTime, downX, downY,
                                        PayloadType.IMAGE, path,
                                        reusableOnConfirmedCapture = shouldReusePreExtractedImageOnConfirmedCapture(
                                            isLivePkg = isLivePkg,
                                            payloadType = PayloadType.IMAGE,
                                            isConfirmedStatic = isConfirmedStatic
                                        ),
                                        expectedSeq = seq
                                    )
                                    break
                                }
                            }
                            val isStatic = runCatching {
                                AnimatedMediaExtractor.isLoadedStaticImageView(view)
                            }.getOrDefault(false)
                            if (idx == 0 && isStatic) break
                        } else if (isLivePkg && (blockDouyinIdx1 || idx >= 2)) {
                            break
                        }
                    }
                }
                // Stationary-hold fallback for live animated stickers (e.g. Douyin chat/sent GIFs)
                // when Tier 1 cache/controller lookup missed. Wait until 240ms after ACTION_DOWN so
                // quick taps/scrolls never pay UI-thread frame sampling cost.
                if (!relayed && !isCancelled() && eventDownTime > 0L) {
                    val liveAnimCandidate = candidateRefs.asSequence()
                        .mapNotNull { it.get() }
                        .take(2)
                        .firstOrNull { v ->
                            !isCancelled() && (
                                AnimatedMediaExtractor.isConfirmedAnimatedDrawable(v) ||
                                    runCatching { AnimatedMediaExtractor.hasLiveAnimatedDrawable(v) }.getOrDefault(false)
                                )
                        }
                    if (liveAnimCandidate != null) {
                        val readyAtMs = eventDownTime + 240L
                        while (!isCancelled() && SystemClock.uptimeMillis() < readyAtMs) {
                            val rem = readyAtMs - SystemClock.uptimeMillis()
                            if (rem <= 0L) break
                            runCatching { Thread.sleep(minOf(rem, 25L)) }
                        }
                        if (!isCancelled()) {
                            val res = runCatching {
                                AnimatedMediaExtractor.extractFromViewWithDiagnostics(
                                    view = liveAnimCandidate,
                                    allowUiFrameSampling = true,
                                    isCancelled = isCancelled
                                )
                            }.getOrNull()
                            val media = res?.media
                            if (media != null && !isCancelled()) {
                                val path = relayAnimatedMediaToBridgeReturningPath(
                                    appCtx, media, hostPkg, downX, downY, token
                                )
                                if (path != null) {
                                    relayed = true
                                    recordPreExtractedMedia(
                                        hostPkg, liveAnimCandidate, eventDownTime, downX, downY,
                                        PayloadType.GIF, path, reusableOnConfirmedCapture = true,
                                        expectedSeq = seq
                                    )
                                }
                            }
                        }
                    }
                }
                // Fall back to original full-resolution static image after live-photo candidates miss.
                if (!relayed && isLivePkg && deferredStaticView != null && !isCancelled()) {
                    val staticMedia = runCatching {
                        AnimatedMediaExtractor.extractOriginalStaticImageFromView(deferredStaticView, isCancelled)
                    }.getOrNull()
                    if (staticMedia != null && !isCancelled()) {
                        val path = relayStaticImageToBridgeReturningPath(appCtx, staticMedia, hostPkg, downX, downY, token)
                        if (path != null) {
                            relayed = true
                            val isConfirmedStatic = hostPkg != "com.coolapk.market" &&
                                !AnimatedMediaExtractor.isLikelyAnimatedView(deferredStaticView) &&
                                runCatching { AnimatedMediaExtractor.isLoadedStaticImageView(deferredStaticView) }.getOrDefault(false)
                            recordPreExtractedMedia(
                                hostPkg, deferredStaticView, eventDownTime, downX, downY,
                                PayloadType.IMAGE, path,
                                reusableOnConfirmedCapture = shouldReusePreExtractedImageOnConfirmedCapture(
                                    isLivePkg = isLivePkg,
                                    payloadType = PayloadType.IMAGE,
                                    isConfirmedStatic = isConfirmedStatic
                                ),
                                expectedSeq = seq
                            )
                            if (BuildConfig.DEBUG) {
                                XposedReflect.logInfo(
                                    xposed,
                                    TAG,
                                    "relayed static ${staticMedia.ext} (${staticMedia.bytes.size}B) in $hostPkg"
                                )
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                XposedReflect.logWarn(xposed, TAG, "pre-extract failed in $hostPkg: ${t.message}")
            } finally {
                if (eventDownTime > 0L) {
                    if (relayed && !isCancelled()) {
                        lastPreExtractHitDownTimeMs = eventDownTime
                    } else if (!isCancelled()) {
                        lastPreExtractMissDownTimeMs = eventDownTime
                    }
                }
                if (!relayed || isCancelled()) {
                    runCatching { abortRecentMediaOnBridge(appCtx, hostPkg, token) }
                }
                preExtractLatch.countDown()
                if (activePreExtractLatch === preExtractLatch) {
                    activePreExtractLatch = null
                }
            }
        }
    }

    private fun areViewsInSameSlideContainer(a: View, b: View): Boolean {
        if (a === b) return true
        val ancestorsA = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<View, Boolean>())
        var cur: View? = a
        var hops = 0
        while (cur != null && hops <= 5) {
            ancestorsA.add(cur)
            if (hops > 0 && isPagerOrListContainerView(cur)) break
            cur = cur.parent as? View
            hops++
        }
        cur = b
        hops = 0
        while (cur != null && hops <= 5) {
            if (cur in ancestorsA) return true
            if (hops > 0 && isPagerOrListContainerView(cur)) break
            cur = cur.parent as? View
            hops++
        }
        return false
    }

    private fun isPagerOrListContainerView(view: View): Boolean {
        var cur: Class<*>? = view.javaClass
        var steps = 0
        while (cur != null && cur != View::class.java && cur != ViewGroup::class.java && cur != Any::class.java && steps < 6) {
            val name = cur.name
            if (name.contains("ViewPager", ignoreCase = true) ||
                name.contains("RecyclerView", ignoreCase = true) ||
                name.contains("ListView", ignoreCase = true) ||
                name.contains("GridView", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.superclass
            steps++
        }
        return false
    }

    private fun isLoadingOrOverlayView(view: View, includeSocialOverlays: Boolean = false): Boolean {
        if (view is android.widget.ProgressBar) return true
        val cls = view.javaClass.name
        if (AnimatedMediaExtractor.isLikelyLoadingOrPlaceholderClassName(cls)) return true
        if (includeSocialOverlays && (
                cls.contains("LikeView", ignoreCase = true) ||
                    cls.contains("Digg", ignoreCase = true)
                )
        ) {
            return true
        }
        val id = view.id
        if (id != View.NO_ID) {
            loadingResIdCache[id]?.let { return it }
            val entryName = runCatching { view.resources.getResourceEntryName(id) }.getOrNull()
            val matched = if (!entryName.isNullOrBlank()) {
                val lower = entryName.lowercase()
                lower.contains("loading") ||
                    lower.contains("progress") ||
                    lower.contains("placeholder") ||
                    lower.contains("skeleton") ||
                    lower.contains("spinner") ||
                    lower.contains("double_color_ball") ||
                    lower.contains("lottie")
            } else {
                false
            }
            if (loadingResIdCache.size >= 512) loadingResIdCache.clear()
            loadingResIdCache[id] = matched
            if (matched) return true
        }
        return false
    }

    private fun findHitImageCandidates(root: View, rawX: Float, rawY: Float, hostPkg: String = ""): List<View> {
        val imageHits = ArrayList<View>(6)
        val liveHits = ArrayList<View>(4)
        val smallImageHits = ArrayList<View>(4)
        val leafHits = ArrayList<View>(3)
        val xComposeHits = ArrayList<View>(2)
        val loc = IntArray(2)
        val minLeafPx = (48f * root.resources.displayMetrics.density).roundToInt()
        val isLivePkg = LivePhotoExtractor.isSupportedPackage(hostPkg)
        val isXPkg = XMediaExtractor.isSupportedPackage(hostPkg)

        fun isDecorativeImageOverlay(view: View): Boolean {
            val d = (probeViewDrawable(view) as? DrawableProbe.Found)?.drawable
            if (d is ColorDrawable) return true
            if (isDecorativeImageClassName(view.javaClass.name)) return true
            if (isDecorativeImageResourceId(view, allowMaskToken = isWeChatMaskImageWidget(view))) {
                return true
            }
            return false
        }

        fun visit(view: View) {
            if (imageHits.size >= 6 || view.visibility != View.VISIBLE || view.alpha <= 0.01f) return
            if (isLoadingOrOverlayView(view, includeSocialOverlays = true)) return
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

            val isAnimated = AnimatedMediaExtractor.isLikelyAnimatedView(view)
            val isImageOrCustom = view is ImageView || isCustomContentImageView(view)
            if (isImageOrCustom || isAnimated) {
                // Enforce decorative & size filters BEFORE accepting Drawee/animated views!
                if (isDecorativeImageOverlay(view)) {
                    return
                }
                if (view.width >= minLeafPx && view.height >= minLeafPx) {
                    imageHits += view
                } else if (smallImageHits.size < 4) {
                    smallImageHits += view
                }
            } else if (isXPkg &&
                liveHits.size < 4 &&
                view.width >= minLeafPx && view.height >= minLeafPx &&
                XMediaExtractor.isXVideoOutputView(view)
            ) {
                liveHits += view
            } else if (isXPkg &&
                xComposeHits.size < 2 &&
                view.width >= minLeafPx && view.height >= minLeafPx &&
                XMediaExtractor.isXComposeHostView(view)
            ) {
                xComposeHits += view
            } else if (isLivePkg &&
                liveHits.size < 4 &&
                view.width >= minLeafPx && view.height >= minLeafPx &&
                LivePhotoExtractor.isLikelyLivePhotoView(view, hostPkg)
            ) {
                liveHits += view
            } else if (imageHits.isEmpty() &&
                liveHits.isEmpty() &&
                leafHits.size < 3 &&
                (view is android.view.TextureView || view is android.view.SurfaceView) &&
                view.width >= minLeafPx && view.height >= minLeafPx
            ) {
                leafHits += view
            } else if (leafHits.size < 3 && view !is ViewGroup && view.width >= minLeafPx && view.height >= minLeafPx) {
                leafHits += view
            }
        }

        visit(root)
        return mergeHitCandidates(
            imageHits = imageHits,
            liveHits = liveHits,
            smallImageHits = smallImageHits,
            leafHits = leafHits + xComposeHits,
            prioritizeLiveSlot = isLivePkg || isXPkg
        )
    }

    private fun hookLongPressDrag(
        xposed: XposedInterface,
        pkgName: String,
        prefs: SharedPreferences?
    ) {
        val isLivePkg = LivePhotoExtractor.isSupportedPackage(pkgName)
        val isXPkg = XMediaExtractor.isSupportedPackage(pkgName)
        XposedReflect.hookMethod(
            xposed,
            View::class.java,
            "dispatchTouchEvent",
            MotionEvent::class.java
        ) { chain ->
            if (injectingCancel || injectingForwardTouch) return@hookMethod chain.proceed()
            val event = chain.getArg(0) as? MotionEvent ?: return@hookMethod chain.proceed()

            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (activeTrackedCount == 0) return@hookMethod chain.proceed()
                    val view = chain.thisObject as? View ?: return@hookMethod chain.proceed()
                    val state = getTouchState(view) ?: return@hookMethod chain.proceed()
                    if (view is ViewGroup && !isAllowedLongPressViewGroup(view, pkgName, isXPkg)) {
                        return@hookMethod chain.proceed()
                    }
                    if (event.pointerCount > 1) {
                        removeTouchState(view)
                        return@hookMethod chain.proceed()
                    }
                    if (state.triggered) {
                        return@hookMethod true
                    }

                    val dx = event.rawX - state.downX
                    val dy = event.rawY - state.downY
                    val heldMs = SystemClock.uptimeMillis() - state.downTime

                    // Cancel if user moved finger before reaching holdThresholdMs (normal scroll/swipe)
                    if (heldMs < state.holdThresholdMs) {
                        if (dx * dx + dy * dy > state.moveSlopSqPx) {
                            state.bigImageHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                            state.bigImageHoldRunnable = null
                            removeTouchState(view)
                            if (pendingDownTimeMs == state.eventDownTime) {
                                pendingGestureMovedBeyondSlop = true
                                pendingDownTimeMs = -1L
                                if (pendingPreExtractRunnable != null) {
                                    cancelPendingPreExtract()
                                }
                            }
                            invalidatePreExtractedMediaState(view.context)
                        }
                        return@hookMethod chain.proceed()
                    }

                    if (abs(dx) > state.dragThresholdPx && abs(dx) > abs(dy) * 1.3f) {
                        if (isWithinRecentDirectCaptureWindow(lastDirectCaptureDispatchedAtMs, SystemClock.uptimeMillis())) {
                            state.bigImageHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                            state.bigImageHoldRunnable = null
                            removeTouchState(view)
                            return@hookMethod chain.proceed()
                        }
                        val dm = view.resources.displayMetrics
                        val screenW = dm.widthPixels
                        val screenH = dm.heightPixels
                        val appCtx = view.context?.applicationContext ?: view.context
                        val hostPkg = appCtx?.packageName?.takeIf { it.isNotBlank() } ?: pkgName
                        val isVideoOrFeedSurface = view is android.view.TextureView ||
                            view is android.view.SurfaceView ||
                            hasSiblingOrAncestorVideoSurface(view) ||
                            (view !is ImageView && !isCustomContentImageView(view) && view !is TextView &&
                                !AnimatedMediaExtractor.isLikelyAnimatedView(view))
                        val blockedByEdgeZone = PortalContentFilter.isVideoEdgeSpeedZone(
                            sourcePkg = hostPkg,
                            touchX = state.downX,
                            screenWidth = screenW,
                            viewWidth = view.width,
                            viewHeight = view.height,
                            screenHeight = screenH,
                            isVideoOrFeedSurface = isVideoOrFeedSurface
                        ) || (isVideoOrFeedSurface && PortalContentFilter.isDouyinFullscreenEdgeSpeedZone(
                            sourcePkg = hostPkg,
                            touchX = state.downX,
                            screenWidth = screenW,
                            viewWidth = view.width,
                            viewHeight = view.height,
                            screenHeight = screenH
                        ))
                        if (!blockedByEdgeZone) {
                            captureBaselineWindowsIfNeeded()
                            val side = resolveLongPressDockSide(cachedDockSide, dx)
                            val dispatched = dispatchCapturedView(
                                view = view,
                                pkgName = hostPkg,
                                side = side,
                                touchX = event.rawX,
                                touchY = event.rawY,
                                eventDownTime = state.eventDownTime,
                                hitX = state.downX,
                                hitY = state.downY
                            )
                            if (dispatched) {
                                state.triggered = true
                                cancelHostGesture(view, event)
                                return@hookMethod true
                            } else {
                                removeTouchState(view)
                                return@hookMethod chain.proceed()
                            }
                        } else {
                            state.triggered = true
                        }
                    }
                }

                MotionEvent.ACTION_DOWN -> {
                    if (event.pointerCount > 1) return@hookMethod chain.proceed()
                    val view = chain.thisObject as? View ?: return@hookMethod chain.proceed()
                    val isAllowedGroup = view is ViewGroup && isAllowedLongPressViewGroup(view, pkgName, isXPkg)
                    if (view is ViewGroup) {
                        if (!isAllowedGroup) return@hookMethod chain.proceed()
                        if (hasHitInteractiveLeafChild(view, event.rawX, event.rawY, pkgName, isLivePkg, isXPkg)) {
                            return@hookMethod chain.proceed()
                        }
                    }
                    val isText = view is TextView
                    val isImage = !isText && (view is ImageView || isCustomContentImageView(view))
                    val isAnimatedCustom = !isText && !isImage &&
                        AnimatedMediaExtractor.isLikelyAnimatedViewClass(view.javaClass)
                    val isLiveCustom = !isText && !isImage && !isAnimatedCustom &&
                        isLivePkg &&
                        LivePhotoExtractor.isLikelyLivePhotoView(view, pkgName)
                    val isXTarget = !isText && !isImage && !isAnimatedCustom &&
                        isXPkg &&
                        XMediaExtractor.isXCaptureTargetView(view)
                    if (!isText && !isImage && !isAnimatedCustom && !isLiveCustom && !isXTarget && !isAllowedGroup) {
                        return@hookMethod chain.proceed()
                    }
                    if (view is TextView) {
                        val rawText = view.text
                        val rawDesc = view.contentDescription
                        val isNoise = !rawText.isNullOrEmpty() && PortalContentFilter.isNoisePlayerText(rawText.toString())
                        val isVoiceHold = !isNoise && !rawDesc.isNullOrEmpty() && PortalContentFilter.isVoiceHoldButtonText(rawDesc.toString())
                        if (isNoise || isVoiceHold) {
                            return@hookMethod chain.proceed()
                        }
                    }

                    refreshPrefsIfStale(prefs)
                    val density = view.resources.displayMetrics.density
                    val slopPx = MOVE_SLOP_DP * density
                    val dragPx = DRAG_THRESHOLD_DP * density
                    val state = TouchState(
                        downX = event.rawX,
                        downY = event.rawY,
                        downTime = SystemClock.uptimeMillis(),
                        eventDownTime = event.downTime,
                        holdThresholdMs = cachedHoldThresholdMs,
                        moveSlopSqPx = slopPx * slopPx,
                        dragThresholdPx = dragPx
                    )
                    putTouchState(view, state)

                    // Big-image viewer fast stationary takeover: beats host apps' 400-500ms secondary popup menus.
                    val dmDown = view.resources.displayMetrics
                    val isCoolApkComposePreview = pkgName == "com.coolapk.market" &&
                        isCoolApkComposePreviewView(view)
                    val blockedDouyinEdgeDown = PortalContentFilter.isDouyinFullscreenEdgeSpeedZone(
                        sourcePkg = pkgName,
                        touchX = event.rawX,
                        screenWidth = dmDown.widthPixels,
                        viewWidth = view.width,
                        viewHeight = view.height,
                        screenHeight = dmDown.heightPixels
                    )
                    val isBigImageCandidate = !isText &&
                        !blockedDouyinEdgeDown &&
                        !XMediaExtractor.isSupportedPackage(pkgName) &&
                        (isImage || isAnimatedCustom || isLiveCustom || isCoolApkComposePreview) &&
                        isLargeImageViewerBounds(
                            viewW = view.width,
                            viewH = view.height,
                            screenW = dmDown.widthPixels,
                            screenH = dmDown.heightPixels,
                            isZoomViewerClass = isCoolApkComposePreview || isZoomImageViewerClassName(view.javaClass.name)
                        )
                    if (isBigImageCandidate) {
                        val viewRef = WeakReference(view)
                        val downEventTime = event.downTime
                        val downEventSource = event.source
                        val localDownX = event.x
                        val localDownY = event.y
                        val bigHoldMs = resolveBigImageHoldTimeoutMs(cachedHoldThresholdMs)
                        val holdRunnable = Runnable {
                            val targetView = viewRef.get() ?: return@Runnable
                            if (getTouchState(targetView) !== state || state.triggered || !targetView.isAttachedToWindow) {
                                return@Runnable
                            }
                            if (isWithinRecentDirectCaptureWindow(lastDirectCaptureDispatchedAtMs, SystemClock.uptimeMillis())) {
                                state.bigImageHoldRunnable = null
                                removeTouchState(targetView)
                                return@Runnable
                            }
                            state.bigImageHoldRunnable = null
                            val dm = targetView.resources.displayMetrics
                            val appCtx = targetView.context?.applicationContext ?: targetView.context
                            val hostPkg = appCtx?.packageName?.takeIf { it.isNotBlank() } ?: pkgName
                            val isVideoOrFeed = targetView is android.view.TextureView ||
                                targetView is android.view.SurfaceView ||
                                hasSiblingOrAncestorVideoSurface(targetView)
                            val blockedByEdgeZone = PortalContentFilter.isDouyinFullscreenEdgeSpeedZone(
                                sourcePkg = hostPkg,
                                touchX = state.downX,
                                screenWidth = dm.widthPixels,
                                viewWidth = targetView.width,
                                viewHeight = targetView.height,
                                screenHeight = dm.heightPixels
                            ) || PortalContentFilter.isVideoEdgeSpeedZone(
                                sourcePkg = hostPkg,
                                touchX = state.downX,
                                screenWidth = dm.widthPixels,
                                viewWidth = targetView.width,
                                viewHeight = targetView.height,
                                screenHeight = dm.heightPixels,
                                isVideoOrFeedSurface = isVideoOrFeed
                            )
                            if (blockedByEdgeZone) return@Runnable
                            captureBaselineWindowsIfNeeded()
                            val side = resolveLongPressDockSide(cachedDockSide, 0f)
                            val dispatched = dispatchCapturedView(
                                view = targetView,
                                pkgName = hostPkg,
                                side = side,
                                touchX = state.downX,
                                touchY = state.downY,
                                eventDownTime = downEventTime,
                                hitX = state.downX,
                                hitY = state.downY,
                                requireCharge = true
                            )
                            if (dispatched) {
                                state.triggered = true
                                val rootDecor = targetView.rootView
                                if (rootDecor != null && rootDecor !== targetView) {
                                    cancelHostGestureAt(rootDecor, downEventTime, state.downX, state.downY, downEventSource)
                                }
                                cancelHostGestureAt(targetView, downEventTime, localDownX, localDownY, downEventSource)
                            }
                        }
                        state.bigImageHoldRunnable = holdRunnable
                        mainHandler.postDelayed(holdRunnable, bigHoldMs)
                    }
                    // Fallback for PopupWindows where DecorView did not observe ACTION_DOWN
                    if (pendingDownTimeMs != event.downTime &&
                        (isImage || isAnimatedCustom || isLiveCustom || isXTarget || isAllowedGroup)
                    ) {
                        scheduleDelayedSingleViewPreExtract(xposed, pkgName, view, event)
                    }
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    val view = chain.thisObject as? View
                    if (activeTrackedCount > 0 && view != null && (view !is ViewGroup || isAllowedLongPressViewGroup(view, pkgName))) {
                        getTouchState(view)?.bigImageHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                        removeTouchState(view)
                    }
                    if (pendingDownTimeMs == event.downTime) {
                        pendingGestureMovedBeyondSlop = true
                        pendingDownTimeMs = -1L
                        if (pendingPreExtractRunnable != null) {
                            cancelPendingPreExtract()
                        }
                    }
                    if (view != null) {
                        invalidatePreExtractedMediaState(view.context)
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (activeTrackedCount == 0 && pendingPreExtractRunnable == null) {
                        return@hookMethod chain.proceed()
                    }
                    val view = chain.thisObject as? View
                    if (view != null && (view !is ViewGroup || isAllowedLongPressViewGroup(view, pkgName))) {
                        getTouchState(view)?.bigImageHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                        removeTouchState(view)
                    }
                    if (pendingPreExtractRunnable != null && pendingDownTimeMs == event.downTime) {
                        cancelPendingPreExtract()
                    }
                }
            }
            chain.proceed()
        }
    }

    private fun cancelHostGesture(view: View, sourceEvent: MotionEvent) {
        var cancelEvent: MotionEvent? = null
        injectingCancel = true
        try {
            cancelEvent = MotionEvent.obtain(sourceEvent).apply {
                action = MotionEvent.ACTION_CANCEL
            }
            view.dispatchTouchEvent(cancelEvent)
        } catch (_: Throwable) {
        } finally {
            cancelEvent?.recycle()
            injectingCancel = false
        }
    }

    private fun captureViewScreenRect(view: View): android.graphics.Rect? {
        if (view.width <= 0 || view.height <= 0) return null
        val dm = view.resources?.displayMetrics ?: return null
        if (view is ViewGroup && isLargeContainerBounds(view.width, view.height, dm.widthPixels, dm.heightPixels)) {
            return null
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val rect = android.graphics.Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
        return rect.takeIf { !it.isEmpty }
    }

    private fun dispatchCapturedView(
        view: View,
        pkgName: String,
        side: PortalSide,
        touchX: Float,
        touchY: Float,
        eventDownTime: Long = -1L,
        hitX: Float = touchX,
        hitY: Float = touchY,
        preVerifiedXMedia: Boolean = false,
        requireCharge: Boolean = false
    ): Boolean {
        val ctx = view.context ?: return false
        val appCtx = ctx.applicationContext ?: ctx
        val isLivePkg = LivePhotoExtractor.isSupportedPackage(pkgName)
        val isXPkg = XMediaExtractor.isSupportedPackage(pkgName)
        return when {
            view is TextView -> {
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
                    val anchorRatio = computeTextAnchorRatio(
                        tapY = touchY,
                        viewTopOnScreen = loc[1],
                        viewHeight = view.height,
                        contentScrollY = if ((view.layout?.height ?: 0) > 0) view.scrollY else 0,
                        paddingTop = if ((view.layout?.height ?: 0) > 0) view.totalPaddingTop else 0,
                        layoutHeight = view.layout?.height ?: 0
                    )
                    mediaSignalExecutor.execute {
                        sendToPortal(
                            context = appCtx,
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
                    true
                } else {
                    false
                }
            }

            view is ImageView || isCustomContentImageView(view) || AnimatedMediaExtractor.isLikelyAnimatedView(view) ||
                (isLivePkg && LivePhotoExtractor.isLikelyLivePhotoView(view, pkgName)) ||
                (isXPkg && XMediaExtractor.isXCaptureTargetView(view)) ||
                isAllowedLongPressViewGroup(view, pkgName) -> {
                val density = view.resources.displayMetrics.density
                val viewContentRect = captureViewScreenRect(view)
                // Fast-path: reuse fresh pre-extracted bridge media (0ms) instead of re-extracting!
                val alreadyReady = findReusablePreExtractedMedia(pkgName, view, eventDownTime, hitX, hitY, density)
                if (alreadyReady != null) {
                    val upgradeViewRef = if (alreadyReady.payloadType == PayloadType.IMAGE && !isXPkg) {
                        WeakReference(view)
                    } else {
                        null
                    }
                    val preReadyPath = alreadyReady.imagePath
                    val captureSeq = mediaTokenSeq.incrementAndGet()
                    val isCancelled: () -> Boolean = { mediaTokenSeq.get() != captureSeq }
                    mediaSignalExecutor.execute {
                        if (isCancelled() || isWithinRecentDirectCaptureWindow(lastDirectCaptureDispatchedAtMs, SystemClock.uptimeMillis())) {
                            return@execute
                        }
                        if (isXPkg) {
                            XposedReflect.logInfo(
                                xposedRef,
                                TAG,
                                "x-extract pkg=$pkgName type=${alreadyReady.payloadType.name} src=pre-ready " +
                                    "bytes=${runCatching { java.io.File(alreadyReady.imagePath).length() }.getOrDefault(-1L)} " +
                                    "url=${XMediaExtractor.lastResolvedMediaUrl()}"
                            )
                        }
                        sendToPortal(
                            context = appCtx,
                            type = alreadyReady.payloadType,
                            text = "",
                            imagePath = alreadyReady.imagePath,
                            sourcePkg = pkgName,
                            side = side,
                            touchX = touchX,
                            touchY = touchY,
                            contentRect = viewContentRect,
                            requireCharge = requireCharge
                        )
                        // Upgrade pre-extracted offline thumbnail in place to full-res original if available.
                        val uv = upgradeViewRef?.get()
                        if (uv != null && !isCancelled()) {
                            val origPath = tryWriteStaticOriginalViaBridge(appCtx, uv, isCancelled)
                            if (origPath != null && origPath != preReadyPath && !isCancelled()) {
                                sendToPortal(
                                    context = appCtx,
                                    type = PayloadType.IMAGE,
                                    text = "",
                                    imagePath = origPath,
                                    sourcePkg = pkgName,
                                    side = side,
                                    touchX = touchX,
                                    touchY = touchY,
                                    contentRect = viewContentRect,
                                    requireCharge = requireCharge,
                                    anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                )
                            }
                        }
                    }
                    return true
                }

                val isVideoSurface = view is android.view.TextureView || view is android.view.SurfaceView
                val isXVideoTarget = isXPkg && XMediaExtractor.isXVideoOutputView(view)
                // For X gif-surface (TextureView / AsyncSurfaceTextureView), grab an instant preview
                // bitmap synchronously on the UI thread BEFORE spawning captureExecutor so the charging
                // halo animation starts immediately at 0ms while GIF89a encodes in parallel.
                val uiXPreviewSnap: Pair<Bitmap, Boolean>? = if (isXVideoTarget) {
                    val tv = (view as? android.view.TextureView) ?: findFirstTextureViewInHierarchy(view)
                    tv?.let { captureTextureViewBitmapSync(it) }
                } else {
                    null
                }
                if (isXVideoTarget && uiXPreviewSnap == null && XMediaExtractor.getCachedTweetVideoUrl(view) == null) {
                    return false
                }
                val viewRef = WeakReference(view)
                val inflightLatch = if (eventDownTime > 0L && activePreExtractDownTimeMs == eventDownTime) {
                    activePreExtractLatch
                } else {
                    null
                }

                // For X Compose host (entire screen is one AndroidComposeView), NEVER consume/cancel
                // non-media drags on blank timeline areas, text, or buttons!
                val isXComposeOnlyHost = isXPkg &&
                    XMediaExtractor.isXComposeHostView(view) &&
                    !XMediaExtractor.isXVideoOutputView(view)
                if (isXComposeOnlyHost && !preVerifiedXMedia) {
                    val confirmedPreHit = eventDownTime > 0L && lastPreExtractHitDownTimeMs == eventDownTime
                    if (!confirmedPreHit && inflightLatch == null &&
                        !XMediaExtractor.hasComposeMediaAtPoint(view, hitX, hitY)
                    ) {
                        return false
                    }
                }

                captureExecutor.execute {
                    var deferredSnapshot: Pair<Bitmap, Boolean>? = uiXPreviewSnap
                    var sentInstantXPreview = false
                    try {
                        // 0ms X charging halo: emit TextureView preview immediately and upgrade to GIF89a in place.
                        if (isXVideoTarget && deferredSnapshot != null && !deferredSnapshot.first.isRecycled) {
                            val snap = deferredSnapshot
                            val previewPath = try {
                                writeRawBitmapViaBridge(appCtx, snap.first)
                            } finally {
                                if (snap.second && !snap.first.isRecycled) {
                                    snap.first.recycle()
                                }
                                deferredSnapshot = null
                            }
                            if (previewPath != null) {
                                sendToPortal(
                                    context = appCtx,
                                    type = PayloadType.IMAGE,
                                    text = "",
                                    imagePath = previewPath,
                                    sourcePkg = pkgName,
                                    side = side,
                                    touchX = touchX,
                                    touchY = touchY,
                                    contentRect = viewContentRect,
                                    requireCharge = requireCharge
                                )
                                sentInstantXPreview = true
                            }
                        }

                        // If a pre-extract for this exact touch is already running, cap wait at 180ms so the
                        // lifted card pops immediately. If still in flight after 180ms, show an instant static
                        // snapshot and seamlessly upgrade in place when Live Photo / GIF completes.
                        if (inflightLatch != null && !sentInstantXPreview) {
                            val completed = runCatching {
                                inflightLatch.await(
                                    resolveInflightPreExtractWaitMs(isLivePkg, isXPkg),
                                    TimeUnit.MILLISECONDS
                                )
                            }.getOrDefault(false)
                            val vCheck = viewRef.get()
                            if (vCheck != null) {
                                findReusablePreExtractedMedia(pkgName, vCheck, eventDownTime, hitX, hitY, density)?.let { reused ->
                                    if (isXPkg) {
                                        XposedReflect.logInfo(
                                            xposedRef,
                                            TAG,
                                            "x-extract pkg=$pkgName type=${reused.payloadType.name} src=inflight-reuse " +
                                                "bytes=${runCatching { java.io.File(reused.imagePath).length() }.getOrDefault(-1L)} " +
                                                "url=${XMediaExtractor.lastResolvedMediaUrl()}"
                                        )
                                    }
                                    sendToPortal(
                                        context = appCtx,
                                        type = reused.payloadType,
                                        text = "",
                                        imagePath = reused.imagePath,
                                        sourcePkg = pkgName,
                                        side = side,
                                        touchX = touchX,
                                        touchY = touchY,
                                        contentRect = viewContentRect,
                                        requireCharge = requireCharge
                                    )
                                    if (reused.payloadType == PayloadType.IMAGE && !isXPkg) {
                                        val seq = mediaTokenSeq.incrementAndGet()
                                        val isCancelled: () -> Boolean = { mediaTokenSeq.get() != seq }
                                        val origPath = tryWriteStaticOriginalViaBridge(appCtx, vCheck, isCancelled)
                                        if (origPath != null && origPath != reused.imagePath) {
                                            sendToPortal(
                                                context = appCtx,
                                                type = PayloadType.IMAGE,
                                                text = "",
                                                imagePath = origPath,
                                                sourcePkg = pkgName,
                                                side = side,
                                                touchX = touchX,
                                                touchY = touchY,
                                                contentRect = viewContentRect,
                                                requireCharge = requireCharge,
                                                anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                            )
                                        }
                                    }
                                    return@execute
                                }
                                if (!completed && (isLivePkg || isXPkg)) {
                                    val instantSnap = if (isVideoSurface) {
                                        captureTextureViewBitmapSync(vCheck)
                                    } else if (vCheck !is ViewGroup) {
                                        captureStaticBitmapSync(vCheck)
                                    } else {
                                        null
                                    }
                                    val instantPath = if (instantSnap != null && !instantSnap.first.isRecycled) {
                                        try {
                                            writeRawBitmapViaBridge(appCtx, instantSnap.first)
                                        } finally {
                                            if (instantSnap.second && !instantSnap.first.isRecycled) {
                                                instantSnap.first.recycle()
                                            }
                                        }
                                    } else {
                                        null
                                    }
                                    if (instantPath != null) {
                                        sendToPortal(
                                            context = appCtx,
                                            type = PayloadType.IMAGE,
                                            text = "",
                                            imagePath = instantPath,
                                            sourcePkg = pkgName,
                                            side = side,
                                            touchX = touchX,
                                            touchY = touchY,
                                            contentRect = viewContentRect,
                                            requireCharge = requireCharge
                                        )
                                        // Keep waiting on pre-extract without cancelling it; upgrade in place on hit.
                                        runCatching { inflightLatch.await(3000L, TimeUnit.MILLISECONDS) }
                                        val vAfter = viewRef.get()
                                        if (vAfter != null) {
                                            val upgraded = findReusablePreExtractedMedia(pkgName, vAfter, eventDownTime, hitX, hitY, density)
                                            if (upgraded != null && (
                                                    upgraded.payloadType == PayloadType.LIVE_PHOTO ||
                                                        upgraded.payloadType == PayloadType.GIF ||
                                                        (upgraded.payloadType == PayloadType.IMAGE && upgraded.imagePath != instantPath)
                                                    )
                                            ) {
                                                sendToPortal(
                                                    context = appCtx,
                                                    type = upgraded.payloadType,
                                                    text = "",
                                                    imagePath = upgraded.imagePath,
                                                    sourcePkg = pkgName,
                                                    side = side,
                                                    touchX = touchX,
                                                    touchY = touchY,
                                                    contentRect = viewContentRect,
                                                    requireCharge = requireCharge,
                                                    anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                                )
                                            } else if (isLivePkg) {
                                                val livePath = tryWriteLivePhotoViaBridge(appCtx, vAfter, null) { false }
                                                if (livePath != null) {
                                                    sendToPortal(
                                                        context = appCtx,
                                                        type = PayloadType.LIVE_PHOTO,
                                                        text = "",
                                                        imagePath = livePath,
                                                        sourcePkg = pkgName,
                                                        side = side,
                                                        touchX = touchX,
                                                        touchY = touchY,
                                                        contentRect = viewContentRect,
                                                        requireCharge = requireCharge,
                                                        anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                                    )
                                                } else if (!isVideoSurface) {
                                                    val gifPath = runCatching {
                                                        tryWriteAnimatedMediaViaBridge(appCtx, vAfter) { false }
                                                    }.getOrNull()
                                                    if (gifPath != null) {
                                                        sendToPortal(
                                                            context = appCtx,
                                                            type = PayloadType.GIF,
                                                            text = "",
                                                            imagePath = gifPath,
                                                            sourcePkg = pkgName,
                                                            side = side,
                                                            touchX = touchX,
                                                            touchY = touchY,
                                                            contentRect = viewContentRect,
                                                            requireCharge = requireCharge,
                                                            anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                                        )
                                                    } else {
                                                        val staticPath = runCatching {
                                                            tryWriteStaticOriginalViaBridge(appCtx, vAfter, isCancelled = { false })
                                                        }.getOrNull()
                                                        if (staticPath != null && staticPath != instantPath) {
                                                            sendToPortal(
                                                                context = appCtx,
                                                                type = PayloadType.IMAGE,
                                                                text = "",
                                                                imagePath = staticPath,
                                                                sourcePkg = pkgName,
                                                                side = side,
                                                                touchX = touchX,
                                                                touchY = touchY,
                                                                contentRect = viewContentRect,
                                                                requireCharge = requireCharge,
                                                                anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        return@execute
                                    }
                                }
                            }
                        } else if (inflightLatch != null && sentInstantXPreview) {
                            // If the in-flight pre-extract already produced a GIF, upgrade immediately!
                            val vCheck = viewRef.get()
                            if (vCheck != null) {
                                findReusablePreExtractedMedia(pkgName, vCheck, eventDownTime, hitX, hitY, density)?.let { reused ->
                                    if (reused.payloadType == PayloadType.GIF) {
                                        XposedReflect.logInfo(
                                            xposedRef,
                                            TAG,
                                            "x-extract pkg=$pkgName type=GIF src=inflight-upgrade " +
                                                "bytes=${runCatching { java.io.File(reused.imagePath).length() }.getOrDefault(-1L)} " +
                                                "url=${XMediaExtractor.lastResolvedMediaUrl()}"
                                        )
                                        sendToPortal(
                                            context = appCtx,
                                            type = reused.payloadType,
                                            text = "",
                                            imagePath = reused.imagePath,
                                            sourcePkg = pkgName,
                                            side = side,
                                            touchX = touchX,
                                            touchY = touchY,
                                            contentRect = viewContentRect,
                                            requireCharge = requireCharge,
                                            anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                        )
                                        return@execute
                                    }
                                }
                            }
                        }

                        val captureSeq = mediaTokenSeq.incrementAndGet()
                        val isCancelled: () -> Boolean = { mediaTokenSeq.get() != captureSeq }
                        val v = viewRef.get()
                        if (v != null) {
                            if (isXPkg && XMediaExtractor.isXCaptureTargetView(v)) {
                                var xFallbackErr = ""
                                val xRes = runCatching {
                                    XMediaExtractor.extractAtPoint(
                                        view = v,
                                        appCtx = appCtx,
                                        touchX = hitX,
                                        touchY = hitY,
                                        allowNetworkUpgrade = true,
                                        isCancelled = isCancelled
                                    )
                                }.onFailure { err ->
                                    xFallbackErr = "ex:${err.javaClass.simpleName}"
                                }.getOrNull()
                                if (xRes != null) {
                                    when (xRes) {
                                        is XMediaExtractor.XMediaResult.Gif -> {
                                            val path = writeBytesToBridge(appCtx, "gif", xRes.bytes)
                                            if (path != null) {
                                                XposedReflect.logInfo(
                                                    xposedRef,
                                                    TAG,
                                                    "x-extract pkg=$pkgName type=GIF src=${xRes.source} " +
                                                        "bytes=${xRes.bytes.size} url=${XMediaExtractor.lastResolvedMediaUrl()}"
                                                )
                                                sendToPortal(
                                                    context = appCtx,
                                                    type = PayloadType.GIF,
                                                    text = "",
                                                    imagePath = path,
                                                    sourcePkg = pkgName,
                                                    side = side,
                                                    touchX = touchX,
                                                    touchY = touchY,
                                                    contentRect = viewContentRect,
                                                    requireCharge = requireCharge,
                                                    anchorCharOffset = if (sentInstantXPreview) {
                                                        PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                                    } else {
                                                        -1
                                                    }
                                                )
                                                return@execute
                                            } else {
                                                xFallbackErr = "bridgeNull"
                                            }
                                        }
                                        is XMediaExtractor.XMediaResult.Image -> {
                                            if (!sentInstantXPreview) {
                                                val path = writeBytesToBridge(appCtx, xRes.ext, xRes.bytes)
                                                if (path != null) {
                                                    XposedReflect.logInfo(
                                                        xposedRef,
                                                        TAG,
                                                        "x-extract pkg=$pkgName type=IMAGE src=${xRes.source} " +
                                                            "bytes=${xRes.bytes.size} url=${XMediaExtractor.lastResolvedMediaUrl()}"
                                                    )
                                                    sendToPortal(
                                                        context = appCtx,
                                                        type = PayloadType.IMAGE,
                                                        text = "",
                                                        imagePath = path,
                                                        sourcePkg = pkgName,
                                                        side = side,
                                                        touchX = touchX,
                                                        touchY = touchY,
                                                        contentRect = viewContentRect,
                                                        requireCharge = requireCharge
                                                    )
                                                    return@execute
                                                } else {
                                                    xFallbackErr = "bridgeNull"
                                                }
                                            } else {
                                                xFallbackErr = "imageOnly"
                                            }
                                        }
                                    }
                                }
                                if (sentInstantXPreview) {
                                    val gifErr = xFallbackErr.ifBlank {
                                        XMediaExtractor.lastGifError().ifBlank { "nullResult" }
                                    }
                                    XposedReflect.logInfo(
                                        xposedRef,
                                        TAG,
                                        "x-extract pkg=$pkgName type=IMAGE src=preview-fallback bytes=-1 " +
                                            "gifErr=$gifErr url=${XMediaExtractor.lastResolvedMediaUrl()}"
                                    )
                                    return@execute
                                }
                            } else if (isLivePkg && !shouldPrioritizeAnimatedBeforeLive(
                                    isDedicatedEmoji = isDedicatedEmojiViewClassName(v.javaClass.name),
                                    isConfirmedAnimatedDrawable = runCatching {
                                        AnimatedMediaExtractor.isConfirmedAnimatedDrawable(v)
                                    }.getOrDefault(false)
                                )
                            ) {
                                // LivePhoto BEFORE AnimatedMedia for live-photo apps (unless confirmed GIF/emoji)
                                val livePath = tryWriteLivePhotoViaBridge(appCtx, v, null, isCancelled)
                                if (livePath != null && !isCancelled()) {
                                    sendToPortal(appCtx, PayloadType.LIVE_PHOTO, "", livePath, pkgName, side, touchX, touchY, contentRect = viewContentRect, requireCharge = requireCharge)
                                    return@execute
                                }
                                if (!isVideoSurface && !isCancelled()) {
                                    val gifPath = tryWriteAnimatedMediaViaBridge(appCtx, v, isCancelled)
                                    if (gifPath != null && !isCancelled()) {
                                        sendToPortal(appCtx, PayloadType.GIF, "", gifPath, pkgName, side, touchX, touchY, contentRect = viewContentRect, requireCharge = requireCharge)
                                        return@execute
                                    }
                                    findPreExtractedStaticFallback(pkgName, v, eventDownTime, hitX, hitY, density)?.let { cachedStatic ->
                                        if (!isCancelled() && java.io.File(cachedStatic.imagePath).isFile) {
                                            sendToPortal(appCtx, PayloadType.IMAGE, "", cachedStatic.imagePath, pkgName, side, touchX, touchY, contentRect = viewContentRect, requireCharge = requireCharge)
                                            return@execute
                                        }
                                    }
                                    val staticPath = tryWriteStaticOriginalViaBridge(appCtx, v, isCancelled)
                                    if (staticPath != null && !isCancelled()) {
                                        sendToPortal(appCtx, PayloadType.IMAGE, "", staticPath, pkgName, side, touchX, touchY, contentRect = viewContentRect, requireCharge = requireCharge)
                                        return@execute
                                    }
                                }
                            } else {
                                if (!isVideoSurface && !isCancelled()) {
                                    val gifPath = tryWriteAnimatedMediaViaBridge(appCtx, v, isCancelled)
                                    if (gifPath != null && !isCancelled()) {
                                        sendToPortal(appCtx, PayloadType.GIF, "", gifPath, pkgName, side, touchX, touchY, contentRect = viewContentRect, requireCharge = requireCharge)
                                        return@execute
                                    }
                                }
                                if (isLivePkg && !isCancelled()) {
                                    val livePath = tryWriteLivePhotoViaBridge(appCtx, v, null, isCancelled)
                                    if (livePath != null && !isCancelled()) {
                                        sendToPortal(appCtx, PayloadType.LIVE_PHOTO, "", livePath, pkgName, side, touchX, touchY, contentRect = viewContentRect, requireCharge = requireCharge)
                                        return@execute
                                    }
                                }
                                if (!isVideoSurface && !isCancelled()) {
                                    val staticPath = tryWriteStaticOriginalViaBridge(appCtx, v, isCancelled)
                                    if (staticPath != null && !isCancelled()) {
                                        sendToPortal(appCtx, PayloadType.IMAGE, "", staticPath, pkgName, side, touchX, touchY, contentRect = viewContentRect, requireCharge = requireCharge)
                                        return@execute
                                    }
                                }
                            }

                            if (isCancelled()) return@execute

                            // Deferred UI-thread bitmap fallback (only when all higher-fidelity extractors miss!)
                            if (v is ViewGroup && pkgName == "com.coolapk.market" && isCoolApkComposePreviewView(v)) {
                                val composeSnapPath = writeViewSnapshotViaBridge(appCtx, v)
                                if (composeSnapPath != null && !isCancelled()) {
                                    sendToPortal(appCtx, PayloadType.IMAGE, "", composeSnapPath, pkgName, side, touchX, touchY, contentRect = viewContentRect, requireCharge = requireCharge)
                                    return@execute
                                }
                            }
                            deferredSnapshot = if (isVideoSurface) {
                                captureTextureViewBitmapSync(v)
                            } else if (v !is ViewGroup) {
                                captureStaticBitmapSync(v)
                            } else {
                                null
                            }
                            if (!isCancelled()) {
                                val snap = deferredSnapshot
                                if (snap != null && !snap.first.isRecycled && !isCancelled()) {
                                    val imgPath = writeRawBitmapViaBridge(appCtx, snap.first)
                                    if (imgPath != null && !isCancelled()) {
                                        if (isXPkg) {
                                            XposedReflect.logInfo(
                                                xposedRef,
                                                TAG,
                                                "x-extract pkg=$pkgName type=IMAGE src=deferred-snap " +
                                                    "bytes=${runCatching { java.io.File(imgPath).length() }.getOrDefault(-1L)} " +
                                                    "url=${XMediaExtractor.lastResolvedMediaUrl()}"
                                            )
                                        }
                                        sendToPortal(appCtx, PayloadType.IMAGE, "", imgPath, pkgName, side, touchX, touchY, contentRect = viewContentRect, requireCharge = requireCharge)
                                    }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        XposedReflect.logWarn(xposedRef, TAG, "dispatchCapturedView async failed: ${t.message}")
                    } finally {
                        if (deferredSnapshot != null && deferredSnapshot.second && !deferredSnapshot.first.isRecycled) {
                            deferredSnapshot.first.recycle()
                        }
                    }
                }
                true
            }

            else -> false
        }
    }

    private fun tryWriteAnimatedMediaViaBridge(
        context: Context,
        view: View,
        isCancelled: () -> Boolean = { false }
    ): String? {
        return runCatching {
            val media = AnimatedMediaExtractor.extractFromView(view, allowUiFrameSampling = true, isCancelled = isCancelled)
                ?: return null
            writeBytesToBridge(context, media.ext, media.bytes)
        }.getOrNull()
    }

    private fun tryWriteStaticOriginalViaBridge(
        context: Context,
        view: View,
        isCancelled: () -> Boolean = { false },
        allowNetworkUpgrade: Boolean = true
    ): String? {
        return runCatching {
            val media = AnimatedMediaExtractor.extractOriginalStaticImageFromView(
                view = view,
                isCancelled = isCancelled,
                allowNetworkUpgrade = allowNetworkUpgrade
            ) ?: return null
            writeBytesToBridge(context, media.ext, media.bytes)
        }.getOrNull()
    }

    private fun tryWriteLivePhotoViaBridge(
        context: Context,
        view: View,
        coverHint: Bitmap?,
        isCancelled: () -> Boolean = { false }
    ): String? {
        return runCatching {
            val live = LivePhotoExtractor.extractFromView(view, coverHint, isCancelled) ?: return null
            writeBytesToBridge(context, "mvimg", live.jpegMotionPhotoBytes)
        }.getOrNull()
    }

    private fun captureStaticBitmapSync(view: View): Pair<Bitmap, Boolean>? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return captureStaticBitmapOnUiThread(view)
        }
        val latch = CountDownLatch(1)
        var result: Pair<Bitmap, Boolean>? = null
        mainHandler.post {
            try {
                if (view.isAttachedToWindow) {
                    result = captureStaticBitmapOnUiThread(view)
                }
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(250L, TimeUnit.MILLISECONDS) }
        return result
    }

    private fun findFirstTextureViewInHierarchy(root: View): android.view.TextureView? {
        if (root is android.view.TextureView) return root
        if (root !is ViewGroup) return null
        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 40) {
            val v = queue.removeFirst()
            visited++
            if (v is android.view.TextureView && v.visibility == View.VISIBLE) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    v.getChildAt(i)?.let { queue.addLast(it) }
                }
            }
        }
        return null
    }

    private fun captureTextureViewBitmapSync(view: View): Pair<Bitmap, Boolean>? {
        val tv = view as? android.view.TextureView ?: return null
        fun grab(): Pair<Bitmap, Boolean>? {
            if (!tv.isAvailable || tv.width <= 1 || tv.height <= 1) return null
            val (outW, outH) = computeCaptureTargetSize(tv.width, tv.height)
            val bmp = runCatching { tv.getBitmap(outW, outH) }.getOrNull() ?: return null
            return if (!bmp.isRecycled && bmp.width > 1 && bmp.height > 1) bmp to true else null
        }
        if (Looper.myLooper() == Looper.getMainLooper()) return grab()
        val latch = CountDownLatch(1)
        var result: Pair<Bitmap, Boolean>? = null
        mainHandler.post {
            try {
                if (tv.isAttachedToWindow) {
                    result = grab()
                }
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(180L, TimeUnit.MILLISECONDS) }
        return result
    }

    private fun relayLivePhotoToBridge(
        context: Context,
        live: LivePhotoExtractor.LivePhotoResult,
        pkgName: String,
        touchX: Float,
        touchY: Float,
        token: String = ""
    ): Boolean = relayLivePhotoToBridgeReturningPath(context, live, pkgName, touchX, touchY, token) != null

    private fun relayLivePhotoToBridgeReturningPath(
        context: Context,
        live: LivePhotoExtractor.LivePhotoResult,
        pkgName: String,
        touchX: Float,
        touchY: Float,
        token: String = ""
    ): String? {
        return runCatching {
            val path = writeBytesToBridge(context, "mvimg", live.jpegMotionPhotoBytes)
            if (path == null) {
                XposedReflect.logWarn(xposedRef, TAG, "relay live photo writeBytesToBridge null in $pkgName")
                return@runCatching null
            }
            val extras = Bundle().apply {
                putString(PortalOverlayService.EXTRA_SOURCE_PKG, pkgName)
                putString(PortalOverlayService.EXTRA_IMAGE_PATH, path)
                putString(PortalOverlayService.EXTRA_TYPE, PayloadType.LIVE_PHOTO.name)
                putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
                putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
                if (token.isNotBlank()) {
                    putString(PortalBridgeProvider.KEY_TOKEN, token)
                }
            }
            val res = callPortalBridge(
                context = context,
                method = PortalBridgeProvider.METHOD_CACHE_RECENT_MEDIA,
                arg = token.ifBlank { null },
                extras = extras,
                awaitReply = true
            )
            val ok = res?.getBoolean("ok", false) == true
            if (!ok) {
                XposedReflect.logWarn(xposedRef, TAG, "relay live photo cache_recent_media failed in $pkgName")
                null
            } else {
                path
            }
        }.onFailure { err ->
            XposedReflect.logWarn(xposedRef, TAG, "relayLivePhotoToBridge error in $pkgName: ${err.message}")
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
            callPortalBridge(
                context = context,
                method = PortalBridgeProvider.METHOD_BEGIN_RECENT_MEDIA,
                arg = token,
                extras = extras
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
            callPortalBridge(
                context = context,
                method = PortalBridgeProvider.METHOD_ABORT_RECENT_MEDIA,
                arg = token,
                extras = extras
            )
        }.onFailure { err ->
            XposedReflect.logWarn(xposedRef, TAG, "abort_recent_media error in $pkgName: ${err.message}")
        }
    }

    private fun clearRecentMediaOnBridge(context: Context) {
        runCatching {
            callPortalBridge(
                context = context,
                method = PortalBridgeProvider.METHOD_CLEAR_RECENT_MEDIA
            )
        }
    }

    private fun relayStaticImageToBridge(
        context: Context,
        media: AnimatedMediaExtractor.ExtractedMedia,
        pkgName: String,
        touchX: Float,
        touchY: Float,
        token: String = ""
    ): Boolean = relayStaticImageToBridgeReturningPath(context, media, pkgName, touchX, touchY, token) != null

    private fun relayStaticImageToBridgeReturningPath(
        context: Context,
        media: AnimatedMediaExtractor.ExtractedMedia,
        pkgName: String,
        touchX: Float,
        touchY: Float,
        token: String = ""
    ): String? {
        return runCatching {
            val path = writeBytesToBridge(context, media.ext, media.bytes)
            if (path == null) {
                XposedReflect.logWarn(xposedRef, TAG, "relay static writeBytesToBridge null in $pkgName")
                return@runCatching null
            }
            val extras = Bundle().apply {
                putString(PortalOverlayService.EXTRA_SOURCE_PKG, pkgName)
                putString(PortalOverlayService.EXTRA_IMAGE_PATH, path)
                putString(PortalOverlayService.EXTRA_TYPE, PayloadType.IMAGE.name)
                putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
                putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
                if (token.isNotBlank()) {
                    putString(PortalBridgeProvider.KEY_TOKEN, token)
                }
            }
            val res = callPortalBridge(
                context = context,
                method = PortalBridgeProvider.METHOD_CACHE_RECENT_MEDIA,
                arg = token.ifBlank { null },
                extras = extras,
                awaitReply = true
            )
            if (res?.getBoolean("ok", false) == true) path else null
        }.onFailure { err ->
            XposedReflect.logWarn(xposedRef, TAG, "relayStaticImageToBridge error in $pkgName: ${err.message}")
        }.getOrNull()
    }

    private fun relayAnimatedMediaToBridge(
        context: Context,
        media: AnimatedMediaExtractor.ExtractedMedia,
        pkgName: String,
        touchX: Float,
        touchY: Float,
        token: String = ""
    ): Boolean = relayAnimatedMediaToBridgeReturningPath(context, media, pkgName, touchX, touchY, token) != null

    private fun relayAnimatedMediaToBridgeReturningPath(
        context: Context,
        media: AnimatedMediaExtractor.ExtractedMedia,
        pkgName: String,
        touchX: Float,
        touchY: Float,
        token: String = ""
    ): String? {
        return runCatching {
            val path = writeBytesToBridge(context, media.ext, media.bytes)
            if (path == null) {
                XposedReflect.logWarn(xposedRef, TAG, "relay writeBytesToBridge null in $pkgName")
                return@runCatching null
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
            val res = callPortalBridge(
                context = context,
                method = PortalBridgeProvider.METHOD_CACHE_RECENT_MEDIA,
                arg = token.ifBlank { null },
                extras = extras,
                awaitReply = true
            )
            val ok = res?.getBoolean("ok", false) == true
            if (!ok) {
                XposedReflect.logWarn(xposedRef, TAG, "relay cache_recent_media failed in $pkgName")
                null
            } else {
                path
            }
        }.onFailure { err ->
            XposedReflect.logWarn(xposedRef, TAG, "relayAnimatedMediaToBridge error in $pkgName: ${err.message}")
        }.getOrNull()
    }

    private fun writeViewSnapshotViaBridge(context: Context, view: View): String? {
        return runCatching {
            val vw = view.width
            val vh = view.height
            if (vw <= 0 || vh <= 0) return null
            val (w, h) = computeCaptureTargetSize(vw, vh)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                if (w != vw || h != vh) {
                    canvas.scale(w.toFloat() / vw.toFloat(), h.toFloat() / vh.toFloat())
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

    private fun hasSiblingOrAncestorVideoSurface(view: View): Boolean {
        var cur: View? = view
        var hops = 0
        while (cur != null && hops < 3) {
            val parent = cur.parent as? ViewGroup ?: break
            val pName = parent.javaClass.name
            if (pName.contains("VideoView", ignoreCase = true) ||
                pName.contains("TTVideo", ignoreCase = true) ||
                pName.contains("PlayerView", ignoreCase = true)
            ) {
                return true
            }
            for (i in 0 until parent.childCount) {
                val child = parent.getChildAt(i) ?: continue
                if (child === cur || child.visibility != View.VISIBLE || child.width < 120 || child.height < 120) continue
                if (child is android.view.TextureView || child is android.view.SurfaceView) return true
                val cName = child.javaClass.name
                if (cName.contains("VideoView", ignoreCase = true) ||
                    cName.contains("TTVideo", ignoreCase = true) ||
                    cName.contains("PlayerView", ignoreCase = true)
                ) {
                    return true
                }
            }
            cur = parent
            hops++
        }
        return false
    }

    private fun isEffectivelyEmptyBitmap(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return true
        return runCatching {
            val sampleW = minOf(16, bitmap.width)
            val sampleH = minOf(16, bitmap.height)
            val sw = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return@runCatching false
            } else {
                bitmap
            }
            val scaled = if (sw.width == sampleW && sw.height == sampleH) {
                sw
            } else {
                Bitmap.createScaledBitmap(sw, sampleW, sampleH, false)
            }
            try {
                val pixels = IntArray(sampleW * sampleH)
                scaled.getPixels(pixels, 0, sampleW, 0, 0, sampleW, sampleH)
                isEffectivelyEmptyBitmapPixels(pixels)
            } finally {
                if (scaled !== sw && scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
                if (sw !== bitmap && !sw.isRecycled) sw.recycle()
            }
        }.getOrDefault(false)
    }

    private fun isCoolApkComposePreviewView(view: View): Boolean {
        val cn = view.javaClass.name
        if (!cn.contains("AndroidComposeView") && !cn.contains("ComposeView")) return false
        var ctx: Context? = view.context
        var hops = 0
        while (ctx is android.content.ContextWrapper && hops < 8) {
            if (ctx is Activity) {
                return isCoolApkBigImageActivityName(ctx.javaClass.name)
            }
            ctx = ctx.baseContext
            hops++
        }
        return false
    }

    private fun unwrapBitmapDrawable(drawable: Drawable?, depth: Int = 0): Bitmap? {
        if (drawable == null || depth > 8) return null
        if (drawable is BitmapDrawable) {
            val bmp = drawable.bitmap
            return if (bmp != null && !bmp.isRecycled && bmp.width > 1 && bmp.height > 1) bmp else null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && drawable is DrawableWrapper) {
            return unwrapBitmapDrawable(drawable.drawable, depth + 1)
        }
        if (drawable is LayerDrawable) {
            for (i in drawable.numberOfLayers - 1 downTo 0) {
                val layer = drawable.getDrawable(i) ?: continue
                if (!layer.isVisible || layer.alpha <= 0) continue
                unwrapBitmapDrawable(layer, depth + 1)?.let { return it }
            }
            return null
        }
        if (drawable is DrawableContainer) {
            return unwrapBitmapDrawable(drawable.current, depth + 1)
        }
        if (!drawable.javaClass.name.startsWith("android.graphics.drawable.")) {
            val reflected = runCatching {
                drawable.javaClass.getMethod("getBitmap").invoke(drawable) as? Bitmap
            }.getOrNull() ?: runCatching {
                var c: Class<*>? = drawable.javaClass
                var found: Bitmap? = null
                while (c != null && c != Any::class.java) {
                    try {
                        val f = c.getDeclaredField("mBitmap")
                        f.isAccessible = true
                        found = f.get(drawable) as? Bitmap
                        break
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    }
                }
                found
            }.getOrNull()
            if (reflected != null && !reflected.isRecycled && reflected.width > 1 && reflected.height > 1) {
                return reflected
            }
            // Fresco GenericDraweeHierarchy (RootDrawable -> ForwardingDrawable -> FadeDrawable -> ScaleTypeDrawable -> BitmapDrawable)
            // and Coil/custom wrapper drawables.
            val delegateDrawable = runCatching {
                drawable.javaClass.getMethod("getCurrent").invoke(drawable) as? Drawable
            }.getOrNull() ?: runCatching {
                drawable.javaClass.getMethod("getDrawable").invoke(drawable) as? Drawable
            }.getOrNull()
            if (delegateDrawable != null && delegateDrawable !== drawable) {
                unwrapBitmapDrawable(delegateDrawable, depth + 1)?.let { return it }
            }
            val fieldNames = arrayOf("mCurrentDelegate", "mDrawable", "drawable", "delegate", "end")
            for (fname in fieldNames) {
                var c: Class<*>? = drawable.javaClass
                while (c != null && c != Any::class.java && !c.name.startsWith("android.")) {
                    try {
                        val f = c.getDeclaredField(fname)
                        f.isAccessible = true
                        val inner = f.get(drawable) as? Drawable
                        if (inner != null && inner !== drawable) {
                            unwrapBitmapDrawable(inner, depth + 1)?.let { return it }
                        }
                        break
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    } catch (_: Throwable) {
                        break
                    }
                }
            }
            // Fresco FadeDrawable stores active image layer in mLayers (typically index 2).
            var fc: Class<*>? = drawable.javaClass
            while (fc != null && fc != Any::class.java && !fc.name.startsWith("android.")) {
                try {
                    val f = fc.getDeclaredField("mLayers")
                    f.isAccessible = true
                    val layers = f.get(drawable) as? Array<*>
                    if (layers != null) {
                        if (layers.size > 2) {
                            (layers[2] as? Drawable)?.let { l2 ->
                                unwrapBitmapDrawable(l2, depth + 1)?.let { return it }
                            }
                        }
                        for (i in layers.indices.reversed()) {
                            if (i == 2) continue
                            (layers[i] as? Drawable)?.let { l ->
                                if (l.isVisible && l.alpha > 0) {
                                    unwrapBitmapDrawable(l, depth + 1)?.let { return it }
                                }
                            }
                        }
                    }
                    break
                } catch (_: NoSuchFieldException) {
                    fc = fc.superclass
                } catch (_: Throwable) {
                    break
                }
            }
        }
        return null
    }

    /**
     * Captures a static bitmap strictly on the UI thread without mutating live drawable bounds.
     * Returns (bitmap, shouldRecycle) where shouldRecycle is false for live BitmapDrawable bitmaps.
     */
    private fun captureStaticBitmapOnUiThread(view: View): Pair<Bitmap, Boolean>? {
        return runCatching {
            val drawable = (probeViewDrawable(view) as? DrawableProbe.Found)?.drawable
            if (drawable != null) {
                unwrapBitmapDrawable(drawable)?.let { raw ->
                    if (raw.isRecycled) return@let
                    val (outW, outH) = computeCaptureTargetSize(raw.width, raw.height)
                    val safeCopy = if (raw.config == Bitmap.Config.HARDWARE) {
                        val sw = raw.copy(Bitmap.Config.ARGB_8888, false) ?: return@let
                        if (outW != sw.width || outH != sw.height) {
                            val scaled = Bitmap.createScaledBitmap(sw, outW, outH, true)
                            if (scaled !== sw && !sw.isRecycled) sw.recycle()
                            scaled
                        } else {
                            sw
                        }
                    } else if (outW != raw.width || outH != raw.height) {
                        Bitmap.createScaledBitmap(raw, outW, outH, true)
                    } else {
                        raw.copy(raw.config ?: Bitmap.Config.ARGB_8888, false) ?: return@let
                    }
                    return@runCatching safeCopy to true
                }
            }
            val vw = view.width
            val vh = view.height
            if (vw <= 1 || vh <= 1) return@runCatching null
            val (outW, outH) = computeCaptureTargetSize(vw, vh)
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                if (outW != vw || outH != vh) {
                    canvas.scale(outW.toFloat() / vw.toFloat(), outH.toFloat() / vh.toFloat())
                }
                view.draw(canvas)
                bmp to true
            } catch (err: Throwable) {
                if (!bmp.isRecycled) bmp.recycle()
                throw err
            }
        }.onFailure {
            XposedReflect.logWarn(xposedRef, TAG, "captureStaticBitmapOnUiThread failed: ${it.message}")
        }.getOrNull()
    }

    private fun writeBitmapViaBridge(context: Context, imageView: ImageView): String? {
        return runCatching {
            val drawable = imageView.drawable ?: return null
            var tempBitmap: Bitmap? = null
            val savedBounds = Rect(drawable.bounds)
            var mutatedBounds = false
            try {
                val unwrapped = unwrapBitmapDrawable(drawable)
                val rawBitmap = if (unwrapped != null) {
                    unwrapped
                } else {
                    val intrinsicW = drawable.intrinsicWidth
                    val intrinsicH = drawable.intrinsicHeight
                    if (intrinsicW <= 1 || intrinsicH <= 1) return null
                    val (w, h) = computeCaptureTargetSize(intrinsicW, intrinsicH)
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                        tempBitmap = bmp
                        val canvas = Canvas(bmp)
                        mutatedBounds = true
                        drawable.setBounds(0, 0, canvas.width, canvas.height)
                        drawable.draw(canvas)
                    }
                }
                writeRawBitmapViaBridge(context, rawBitmap)
            } finally {
                if (mutatedBounds) {
                    drawable.bounds = savedBounds
                }
                if (tempBitmap != null && !tempBitmap!!.isRecycled) {
                    tempBitmap!!.recycle()
                }
            }
        }.onFailure {
            XposedReflect.logWarn(xposedRef, TAG, "writeBitmapViaBridge failed: ${it.message}")
        }.getOrNull()
    }

    internal fun writeRawBitmapViaBridge(context: Context, rawBitmap: Bitmap): String? {
        if (rawBitmap.isRecycled) return null
        return runCatching {
            val (outW, outH) = computeCaptureTargetSize(rawBitmap.width, rawBitmap.height)
            val finalBitmap = if (outW != rawBitmap.width || outH != rawBitmap.height) {
                Bitmap.createScaledBitmap(rawBitmap, outW, outH, true)
            } else {
                rawBitmap
            }
            try {
                if (isEffectivelyEmptyBitmap(finalBitmap)) {
                    XposedReflect.logInfo(xposedRef, TAG, "skip effectively empty bitmap (${finalBitmap.width}x${finalBitmap.height})")
                    return@runCatching null
                }
                val hasAlpha = bitmapHasTransparency(finalBitmap)
                val ext = if (hasAlpha) "png" else "jpg"
                val compressFormat = if (hasAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val quality = if (hasAlpha) 100 else 96

                val (imagePath, outStream) = openCaptureWriter(context, ext) ?: return@runCatching null
                val wrote = outStream.use { out ->
                    finalBitmap.compress(compressFormat, quality, out)
                }
                if (!wrote) null else imagePath
            } finally {
                if (finalBitmap !== rawBitmap && !finalBitmap.isRecycled) {
                    finalBitmap.recycle()
                }
            }
        }.onFailure {
            XposedReflect.logWarn(xposedRef, TAG, "writeRawBitmapViaBridge failed: ${it.message}")
        }.getOrNull()
    }

    internal fun bitmapHasTransparency(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE) return false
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
        val (imagePath, outStream) = openCaptureWriter(context, ext) ?: return null
        outStream.use { out ->
            out.write(bytes)
        }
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

        if (anchorCharOffset != PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY) {
            lastOpenPortalAtMs = SystemClock.uptimeMillis()
            lastOpenPortalX = touchX
            lastOpenPortalY = touchY
        }

        val ctx = context.applicationContext ?: context
        val callerPkg = ctx.packageName?.takeIf { it.isNotBlank() } ?: context.packageName.orEmpty()
        if (sourcePkg.isNotBlank() &&
            callerPkg != PKG_CONTENT_EXTENSION &&
            sourcePkg != PKG_CONTENT_EXTENSION
        ) {
            registerHostCommandMessenger(ctx, sourcePkg, isResumed = true, force = true)
        }

        val bridgeRes = runCatching {
            callPortalBridge(
                context = context,
                method = PortalBridgeProvider.METHOD_OPEN_PORTAL,
                extras = extras,
                awaitReply = true
            )
        }.getOrNull()

        val ok = bridgeRes?.getBoolean("ok", false) == true
        val rejectedByPolicy = bridgeRes?.getBoolean(PortalBridgeProvider.KEY_REJECTED_BY_POLICY, false) == true
        if (!shouldFallbackAfterBridgeCall(ok = ok, rejectedByPolicy = rejectedByPolicy)) {
            return
        }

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

    private fun hookApplicationCreateForLazyLivePhotoHooks(xposed: XposedInterface, pkgName: String) {
        runCatching {
            XposedReflect.hookMethod(xposed, Application::class.java, "onCreate") { chain ->
                val res = chain.proceed()
                val app = chain.thisObject as? Application
                if (app != null) {
                    LivePhotoExtractor.initAppContext(app)
                    runCatching {
                        LivePhotoExtractor.ensureRuntimeHooks(xposed, pkgName, app.javaClass.classLoader)
                    }
                    runCatching {
                        LivePhotoExtractor.ensureRuntimeHooks(xposed, pkgName, app.classLoader)
                    }
                }
                res
            }
        }
    }

    private fun hookActivityResumeForTapCapture(xposed: XposedInterface, pkgName: String) {
        runCatching {
            XposedReflect.hookMethod(xposed, Activity::class.java, "onResume") { chain ->
                val res = chain.proceed()
                val activity = chain.thisObject as? Activity
                if (activity != null) {
                    latestResumedActivityRef = WeakReference(activity)
                    if (LivePhotoExtractor.isSupportedPackage(pkgName)) {
                        LivePhotoExtractor.initAppContext(activity)
                        runCatching {
                            LivePhotoExtractor.ensureRuntimeHooks(xposed, pkgName, activity.javaClass.classLoader)
                        }
                    }
                }
                val decor = activity?.window?.decorView
                if (decor != null) {
                    trackDecorView(decor, pkgName, isResumed = true, registerReceiver = true)
                }
                res
            }
        }
    }

    private fun trackDecorView(
        decor: View,
        pkgName: String,
        isResumed: Boolean = false,
        registerReceiver: Boolean = true
    ) {
        val appCtx = decor.context?.applicationContext ?: decor.context
        if (appCtx != null) {
            if (isResumed) {
                AnimatedMediaExtractor.warmCacheRootsAsync(appCtx)
            }
            if (registerReceiver) {
                ensureTapCaptureReceiver(appCtx, pkgName)
            }
            registerHostCommandMessenger(appCtx, pkgName, isResumed)
        }
        synchronized(recentDecorLock) {
            recentDecorRefs.removeAll { it.get() == null || it.get() === decor }
            recentDecorRefs.addFirst(WeakReference(decor))
            while (recentDecorRefs.size > 4) {
                recentDecorRefs.removeLast()
            }
        }
    }

    private fun maybeRetryHostMessenger(context: Context, pkgName: String) {
        val hostPkg = context.applicationContext?.packageName?.takeIf { it.isNotBlank() } ?: pkgName
        if (hostPkg == PKG_CONTENT_EXTENSION || pkgName == PKG_CONTENT_EXTENSION) return
        if (hostMessengerRegistered && hostMessengerRegisteredPkg == hostPkg && hostCommandMessenger != null) {
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastHostMessengerAttemptMs < HOST_MESSENGER_RETRY_COOLDOWN_MS) return
        val appCtx = context.applicationContext ?: context
        registerHostCommandMessenger(appCtx, hostPkg, isResumed = true, force = true, allowRetry = false)
    }

    private fun registerHostCommandMessenger(
        appCtx: Context,
        pkgName: String,
        isResumed: Boolean,
        force: Boolean = false,
        allowRetry: Boolean = true
    ) {
        val hostPkg = appCtx.packageName?.takeIf { it.isNotBlank() } ?: pkgName
        if (hostPkg == PKG_CONTENT_EXTENSION || pkgName == PKG_CONTENT_EXTENSION) {
            return
        }
        val now = SystemClock.uptimeMillis()
        val cooldownMs = if (isResumed) 15_000L else 60_000L
        val registeredFresh = hostMessengerRegistered &&
            hostMessengerRegisteredPkg == hostPkg &&
            hostCommandMessenger != null &&
            now - lastHostMessengerPingMs < cooldownMs
        val retryCoolingDown = !hostMessengerRegistered &&
            now - lastHostMessengerAttemptMs < HOST_MESSENGER_RETRY_COOLDOWN_MS
        if (!force && (registeredFresh || retryCoolingDown)) {
            return
        }
        hostMessengerAppCtx = appCtx
        hostMessengerRegisteredPkg = hostPkg
        lastHostMessengerAttemptMs = now
        lastHostMessengerPingMs = now
        val messenger = hostCommandMessenger ?: Messenger(
            Handler(Looper.getMainLooper()) { msg ->
                val ctx = hostMessengerAppCtx ?: return@Handler false
                val activePkg = hostMessengerRegisteredPkg.ifBlank { pkgName }
                when (msg.what) {
                    MSG_HOST_TAP_CAPTURE -> {
                        handleTapCaptureAtPoint(ctx, activePkg, msg.arg1.toFloat(), msg.arg2.toFloat())
                        true
                    }
                    MSG_HOST_DISMISS_RECENT_POPUP -> {
                        handleDismissRecentPopup()
                        true
                    }
                    MSG_HOST_FORWARD_TOUCH_DOWN -> {
                        handleForwardTouch(MotionEvent.ACTION_DOWN, msg.arg1.toFloat(), msg.arg2.toFloat())
                        true
                    }
                    MSG_HOST_FORWARD_TOUCH_MOVE -> {
                        handleForwardTouch(MotionEvent.ACTION_MOVE, msg.arg1.toFloat(), msg.arg2.toFloat())
                        true
                    }
                    MSG_HOST_FORWARD_TOUCH_UP -> {
                        handleForwardTouch(MotionEvent.ACTION_UP, msg.arg1.toFloat(), msg.arg2.toFloat())
                        true
                    }
                    MSG_HOST_FORWARD_TOUCH_CANCEL -> {
                        handleForwardTouch(MotionEvent.ACTION_CANCEL, msg.arg1.toFloat(), msg.arg2.toFloat())
                        true
                    }
                    MSG_HOST_EXTRACT_ANIMATED_AT_POINT -> {
                        val token = msg.data?.getString(PortalBridgeProvider.KEY_TOKEN).orEmpty()
                        handleOnDemandAnimatedExtract(ctx, activePkg, msg.arg1.toFloat(), msg.arg2.toFloat(), token)
                        true
                    }
                    MSG_HOST_BACK_PRESS -> {
                        handleHostBackPress()
                        true
                    }
                    MSG_HOST_DIRECT_CAPTURE_AT_POINT -> {
                        handleDirectCaptureAtPoint(ctx, activePkg, msg.arg1.toFloat(), msg.arg2.toFloat())
                        true
                    }
                    else -> false
                }
            }
        ).also { hostCommandMessenger = it }

        mediaSignalExecutor.execute {
            var ok = false
            runCatching {
                val extras = Bundle().apply {
                    putString(PortalBridgeProvider.KEY_HOST_PKG, hostPkg)
                    putParcelable(PortalBridgeProvider.KEY_HOST_MESSENGER, messenger)
                    putBoolean(PortalBridgeProvider.KEY_RESUMED, isResumed)
                }
                val res = callPortalBridge(
                    context = appCtx,
                    method = PortalBridgeProvider.METHOD_REGISTER_HOST_MESSENGER,
                    extras = extras,
                    awaitReply = true
                )
                ok = res?.getBoolean("ok", false) == true
                if (ok) {
                    hostMessengerRegistered = true
                } else {
                    hostMessengerRegistered = false
                    lastHostMessengerPingMs = 0L
                    XposedReflect.logWarn(xposedRef, TAG, "registerHostCommandMessenger returned ok=false in $hostPkg")
                }
            }.onFailure { err ->
                hostMessengerRegistered = false
                lastHostMessengerPingMs = 0L
                XposedReflect.logWarn(xposedRef, TAG, "registerHostCommandMessenger failed in $hostPkg: ${err.message}")
            }
            if (!ok && allowRetry) {
                mainHandler.postDelayed({
                    registerHostCommandMessenger(
                        appCtx = appCtx,
                        pkgName = hostPkg,
                        isResumed = isResumed,
                        force = true,
                        allowRetry = false
                    )
                }, 300L)
            }
        }
    }

    @Volatile
    private var wmgLookupInitialized = false
    private var cachedWmgInstance: Any? = null
    private var cachedWmgLockField: java.lang.reflect.Field? = null
    private var cachedWmgViewsField: java.lang.reflect.Field? = null

    private fun ensureTapCaptureReceiver(appCtx: Context, pkgName: String) {
        if (!tapCaptureReceiverRegistered.compareAndSet(false, true)) return
        val hostPkg = appCtx.packageName?.takeIf { it.isNotBlank() } ?: pkgName
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                val targetPkg = intent.getStringExtra("target_pkg").orEmpty()
                if (targetPkg.isNotBlank() && targetPkg != hostPkg) return
                when (action) {
                    ACTION_PING_HOST_MESSENGER -> {
                        mainHandler.post {
                            registerHostCommandMessenger(appCtx, hostPkg, isResumed = true, force = true)
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_PING_HOST_MESSENGER)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appCtx.registerReceiver(receiver, filter)
            }
        }.onFailure {
            tapCaptureReceiverRegistered.set(false)
        }
    }

    private fun initWmgCacheIfNeeded() {
        if (wmgLookupInitialized) return
        synchronized(this) {
            if (wmgLookupInitialized) return
            runCatching {
                val wmgClass = Class.forName("android.view.WindowManagerGlobal")
                cachedWmgInstance = wmgClass.getMethod("getInstance").invoke(null)
                cachedWmgLockField = runCatching {
                    wmgClass.getDeclaredField("mLock").apply { isAccessible = true }
                }.getOrNull()
                cachedWmgViewsField = wmgClass.getDeclaredField("mViews").apply { isAccessible = true }
            }
            wmgLookupInitialized = true
        }
    }

    private fun collectVisibleWindowRoots(): List<View> {
        val roots = ArrayList<View>()
        val seen = HashSet<View>()
        fun addUnique(v: View?) {
            if (v != null && v.isAttachedToWindow && v.visibility == View.VISIBLE && seen.add(v)) {
                roots += v
            }
        }
        initWmgCacheIfNeeded()
        val wmg = cachedWmgInstance
        val viewsField = cachedWmgViewsField
        if (wmg != null && viewsField != null) {
            runCatching {
                val lock = cachedWmgLockField?.get(wmg)
                val snapshot: List<Any?> = if (lock != null) {
                    synchronized(lock) {
                        (viewsField.get(wmg) as? List<*>)?.toList().orEmpty()
                    }
                } else {
                    (viewsField.get(wmg) as? List<*>)?.toList().orEmpty()
                }
                for (i in snapshot.size - 1 downTo 0) {
                    addUnique(snapshot[i] as? View)
                }
            }
        }
        synchronized(recentDecorLock) {
            recentDecorRefs.forEach { addUnique(it.get()) }
        }
        return roots
    }

    private fun obtainFingerMotionEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float
    ): MotionEvent {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        )
        val isRelease = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = if (isRelease) 0f else 1f
                size = 1f
                touchMajor = 24f
                touchMinor = 24f
            }
        )
        return MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    private fun dispatchSyntheticTap(target: View, localX: Float, localY: Float) {
        val now = SystemClock.uptimeMillis()
        val down = obtainFingerMotionEvent(now, now, MotionEvent.ACTION_DOWN, localX, localY)
        val up = obtainFingerMotionEvent(now, now + 24L, MotionEvent.ACTION_UP, localX, localY)
        injectingForwardTouch = true
        try {
            target.dispatchTouchEvent(down)
            target.dispatchTouchEvent(up)
        } finally {
            injectingForwardTouch = false
            down.recycle()
            up.recycle()
        }
    }

    private fun unwrapWindowCallbackDialog(callback: Any?): android.app.Dialog? {
        var cur = callback
        var hops = 0
        while (cur != null && hops < 4) {
            if (cur is android.app.Dialog) return cur
            val next = runCatching {
                cur?.javaClass?.getMethod("getWrapped")?.invoke(cur)
            }.getOrNull() ?: runCatching {
                var c: Class<*>? = cur?.javaClass
                var found: Any? = null
                while (c != null && c != Any::class.java) {
                    try {
                        val f = c.getDeclaredField("mWrapped")
                        f.isAccessible = true
                        found = f.get(cur)
                        break
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    }
                }
                found
            }.getOrNull()
            if (next === cur) break
            cur = next
            hops++
        }
        return null
    }

    private fun tryDismissDialogFromDecor(popupRoot: View): Boolean {
        val window = runCatching {
            val f = popupRoot.javaClass.getDeclaredField("mWindow")
            f.isAccessible = true
            f.get(popupRoot) as? android.view.Window
        }.getOrNull() ?: return false
        val dialog = unwrapWindowCallbackDialog(window.callback) ?: return false
        return runCatching {
            if (dialog.isShowing) {
                dialog.cancel()
            }
            if (dialog.isShowing) {
                dialog.dismiss()
            }
            !dialog.isShowing
        }.getOrDefault(false)
    }

    private fun tryDismissPopupWindowFromDecor(popupRoot: View): Boolean {
        val cls = popupRoot.javaClass
        val popup: android.widget.PopupWindow = runCatching {
            val f = cls.getDeclaredField("this$0")
            f.isAccessible = true
            f.get(popupRoot) as? android.widget.PopupWindow
        }.getOrNull() ?: runCatching {
            var found: android.widget.PopupWindow? = null
            for (f in cls.declaredFields) {
                if (android.widget.PopupWindow::class.java.isAssignableFrom(f.type)) {
                    f.isAccessible = true
                    found = f.get(popupRoot) as? android.widget.PopupWindow
                    if (found != null) break
                }
            }
            found
        }.getOrNull() ?: return false
        return runCatching {
            if (popup.isShowing) {
                popup.dismiss()
            }
            !popup.isShowing
        }.getOrDefault(false)
    }

    private fun tryFinishActionModeOnDecor(decor: View) {
        for (fieldName in listOf("mFloatingActionMode", "mPrimaryActionMode")) {
            val mode = runCatching {
                var c: Class<*>? = decor.javaClass
                var found: Any? = null
                while (c != null && c != Any::class.java) {
                    try {
                        val f = c.getDeclaredField(fieldName)
                        f.isAccessible = true
                        found = f.get(decor)
                        break
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    }
                }
                found
            }.getOrNull() ?: continue
            if (mode is android.view.ActionMode) {
                runCatching { mode.finish() }
            }
        }
    }

    private fun handleDismissRecentPopup() {
        val roots = collectVisibleWindowRoots()
        if (roots.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val hasFreshBaseline = baselineCapturedAtMs > 0L &&
            (now - baselineCapturedAtMs) <= 4500L &&
            roots.any { System.identityHashCode(it) in baselineWindowHashes }
        if (hasFreshBaseline) {
            if (lastDismissedBaselineAtMs == baselineCapturedAtMs) return
            lastDismissedBaselineAtMs = baselineCapturedAtMs
            val targets = LinkedHashSet<View>()
            roots.filterTo(targets) { System.identityHashCode(it) !in baselineWindowHashes }
            for (popupRoot in targets) {
                val dismissedDirect = tryDismissDialogFromDecor(popupRoot) || tryDismissPopupWindowFromDecor(popupRoot)
                if (!dismissedDirect && popupRoot.isAttachedToWindow && popupRoot.visibility == View.VISIBLE) {
                    val lp = popupRoot.layoutParams as? WindowManager.LayoutParams
                    val lpType = lp?.type ?: 0
                    val flags = lp?.flags ?: 0
                    val isSafePopupType = lpType == WindowManager.LayoutParams.TYPE_APPLICATION_PANEL ||
                        lpType == WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL ||
                        lpType == WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG ||
                        popupRoot.javaClass.name.contains("PopupDecorView")
                    val isFocusableTouchable = (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0 &&
                        (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
                    if (popupRoot.context !is Activity && isSafePopupType && isFocusableTouchable) {
                        runCatching {
                            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)
                            val up = KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0)
                            popupRoot.dispatchKeyEvent(down)
                            popupRoot.dispatchKeyEvent(up)
                        }
                    }
                }
            }
            for (r in roots) {
                if (r !in targets) {
                    tryFinishActionModeOnDecor(r)
                }
            }
        } else {
            // Without a fresh touch-down baseline (e.g. QQ/TIM minimal-footprint mode),
            // never dispatch KEYCODE_BACK to any window; only dismiss explicit Dialog/PopupWindow overlays.
            for (r in roots) {
                val lpType = (r.layoutParams as? WindowManager.LayoutParams)?.type ?: 0
                if (lpType != WindowManager.LayoutParams.TYPE_BASE_APPLICATION && r.context !is Activity) {
                    if (!tryDismissDialogFromDecor(r)) {
                        tryDismissPopupWindowFromDecor(r)
                    }
                }
                tryFinishActionModeOnDecor(r)
            }
        }
    }

    private fun handleHostBackPress() {
        val roots = collectVisibleWindowRoots()
        val targetRoot = roots.firstOrNull { root ->
            val flags = (root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
            (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
        }
        val now = SystemClock.uptimeMillis()
        var handled = false
        if (targetRoot != null) {
            handled = runCatching {
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)
                val up = KeyEvent(now, now + 12L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0)
                targetRoot.dispatchKeyEvent(down)
                targetRoot.dispatchKeyEvent(up)
            }.getOrDefault(false)
        }
        if (!handled && roots.size <= 1) {
            latestResumedActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { act ->
                runCatching {
                    @Suppress("DEPRECATION")
                    act.onBackPressed()
                }
            }
        }
    }

    private fun handleForwardTouch(action: Int, rawX: Float, rawY: Float) {
        val now = SystemClock.uptimeMillis()
        val targetRoot: View? = if (action == MotionEvent.ACTION_DOWN) {
            val loc = IntArray(2)
            val chosen = collectVisibleWindowRoots().firstOrNull { root ->
                val flags = (root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
                if ((flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) return@firstOrNull false
                root.getLocationOnScreen(loc)
                rawX >= loc[0] && rawX <= loc[0] + root.width && rawY >= loc[1] && rawY <= loc[1] + root.height
            }
            forwardTargetRootRef = chosen?.let { WeakReference(it) }
            forwardDownTimeMs = now
            forwardLastEventTimeMs = now
            chosen
        } else {
            forwardTargetRootRef?.get()?.takeIf { it.isAttachedToWindow }
        }
        val eventTime = if (action == MotionEvent.ACTION_DOWN) {
            now
        } else {
            max(now, forwardLastEventTimeMs + 1L).also { forwardLastEventTimeMs = it }
        }
        val downTime = forwardDownTimeMs.takeIf { it > 0L } ?: now
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            forwardTargetRootRef = null
            forwardLastEventTimeMs = 0L
        }
        val root = targetRoot ?: return
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val localX = rawX - loc[0]
        val localY = rawY - loc[1]
        val ev = obtainFingerMotionEvent(downTime, eventTime, action, localX, localY)
        injectingForwardTouch = true
        try {
            root.dispatchTouchEvent(ev)
        } finally {
            injectingForwardTouch = false
            ev.recycle()
        }
    }

    private fun handleOnDemandAnimatedExtract(
        appCtx: Context,
        hostPkg: String,
        touchX: Float,
        touchY: Float,
        token: String
    ) {
        if (token.isBlank()) return
        val loc = IntArray(2)
        val root = collectVisibleWindowRoots().firstOrNull { r ->
            r.getLocationOnScreen(loc)
            touchX >= loc[0] && touchX <= loc[0] + r.width && touchY >= loc[1] && touchY <= loc[1] + r.height
        }
        val isLivePkg = LivePhotoExtractor.isSupportedPackage(hostPkg)
        val isXPkg = XMediaExtractor.isSupportedPackage(hostPkg)
        val candidates = if (root != null) findHitImageCandidates(root, touchX, touchY, hostPkg) else emptyList()
        val hasImageCandidate = candidates.isNotEmpty() &&
            candidates.any {
                it is ImageView ||
                    isCustomContentImageView(it) ||
                    AnimatedMediaExtractor.isLikelyAnimatedView(it) ||
                    (isLivePkg && LivePhotoExtractor.isLikelyLivePhotoView(it, hostPkg)) ||
                    (isXPkg && XMediaExtractor.isXCaptureTargetView(it))
            }
        if (!hasImageCandidate) {
            captureExecutor.execute {
                abortRecentMediaOnBridge(appCtx, hostPkg, token)
            }
            return
        }
        val candidateRefs = candidates.map { WeakReference(it) }
        val seq = mediaTokenSeq.incrementAndGet()
        val deadlineMs = SystemClock.uptimeMillis() + 1800L
        val isCancelled: () -> Boolean = {
            mediaTokenSeq.get() != seq || SystemClock.uptimeMillis() > deadlineMs
        }
        captureExecutor.execute {
            var relayed = false
            var deferredStaticView: View? = null
            var livePhotoAttempts = 0
            var firstLiveElapsedMs = 0L
            try {
                for ((idx, ref) in candidateRefs.withIndex()) {
                    if (isCancelled()) break
                    val view = ref.get() ?: continue

                    if (isXPkg && XMediaExtractor.isXCaptureTargetView(view)) {
                        val xRes = runCatching {
                            XMediaExtractor.extractAtPoint(
                                view = view,
                                appCtx = appCtx,
                                touchX = touchX,
                                touchY = touchY,
                                allowNetworkUpgrade = true,
                                isCancelled = isCancelled
                            )
                        }.getOrNull()
                        if (xRes != null && !isCancelled()) {
                            relayed = when (xRes) {
                                is XMediaExtractor.XMediaResult.Gif -> relayAnimatedMediaToBridge(
                                    appCtx,
                                    AnimatedMediaExtractor.ExtractedMedia("gif", xRes.bytes),
                                    hostPkg,
                                    touchX,
                                    touchY,
                                    token
                                )
                                is XMediaExtractor.XMediaResult.Image -> relayStaticImageToBridge(
                                    appCtx,
                                    AnimatedMediaExtractor.ExtractedMedia(xRes.ext, xRes.bytes),
                                    hostPkg,
                                    touchX,
                                    touchY,
                                    token
                                )
                            }
                            if (relayed) break
                        }
                        if (idx >= 2) break
                        continue
                    }

                    val isCoolApkComposePreview = hostPkg == "com.coolapk.market" &&
                        isCoolApkComposePreviewView(view)
                    val canExtractImage = view is ImageView ||
                        isCustomContentImageView(view) ||
                        AnimatedMediaExtractor.isLikelyAnimatedView(view) ||
                        isCoolApkComposePreview
                    val isDedicatedEmoji = isDedicatedEmojiViewClassName(view.javaClass.name)
                    val isConfirmedAnimated = isLivePkg && canExtractImage && !isDedicatedEmoji &&
                        runCatching { AnimatedMediaExtractor.isConfirmedAnimatedDrawable(view) }.getOrDefault(false)
                    val nextCandidateView = if (isDouyinPackageName(hostPkg) && idx == 0) candidateRefs.getOrNull(idx + 1)?.get() else null
                    val inComment = isDouyinPackageName(hostPkg) && idx == 0 && isInsideDouyinCommentContainer(view)
                    val nextInSameComment = inComment && nextCandidateView != null && isInsideDouyinCommentContainer(nextCandidateView)
                    val blockDouyinIdx1 = isDouyinPackageName(hostPkg) && idx == 0 &&
                        shouldBlockDouyinFallbackToIdx1(
                            hostPkg = hostPkg,
                            idx = idx,
                            viewWidth = view.width,
                            viewHeight = view.height,
                            density = view.resources.displayMetrics.density,
                            inCommentContainer = inComment,
                            nextViewWidth = nextCandidateView?.width ?: -1,
                            nextViewHeight = nextCandidateView?.height ?: -1,
                            nextInSameCommentContainer = nextInSameComment,
                            screenWidth = view.resources.displayMetrics.widthPixels,
                            screenHeight = view.resources.displayMetrics.heightPixels
                        )

                    if (isLivePkg && !shouldPrioritizeAnimatedBeforeLive(isDedicatedEmoji, isConfirmedAnimated)) {
                        val shouldTryLive = !isCancelled() && (
                            livePhotoAttempts == 0 ||
                                (livePhotoAttempts == 1 && (LivePhotoExtractor.isLikelyLivePhotoView(view, hostPkg) || firstLiveElapsedMs < 80L))
                            )
                        if (shouldTryLive) {
                            livePhotoAttempts++
                            val liveStartMs = SystemClock.uptimeMillis()
                            val live = runCatching {
                                LivePhotoExtractor.extractFromView(view, coverBitmapHint = null, isCancelled = isCancelled)
                            }.getOrNull()
                            if (livePhotoAttempts == 1) {
                                firstLiveElapsedMs = SystemClock.uptimeMillis() - liveStartMs
                            }
                            if (live != null && !isCancelled()) {
                                relayed = runCatching {
                                    relayLivePhotoToBridge(appCtx, live, hostPkg, touchX, touchY, token)
                                }.getOrDefault(false)
                                break
                            }
                        }
                        if (canExtractImage && deferredStaticView == null) {
                            deferredStaticView = view
                        }
                        val isLoadedStatic = canExtractImage && runCatching {
                            AnimatedMediaExtractor.isLoadedStaticImageView(view)
                        }.getOrDefault(false)
                        if (idx == 0 && isLoadedStatic && hostPkg != "com.coolapk.market") {
                            break
                        }
                        if (canExtractImage && !isCancelled()) {
                            val res = runCatching {
                                AnimatedMediaExtractor.extractFromViewWithDiagnostics(
                                    view = view,
                                    allowUiFrameSampling = true,
                                    isCancelled = isCancelled
                                )
                            }.getOrNull()
                            val media = res?.media
                            if (media != null && !isCancelled()) {
                                relayed = runCatching {
                                    relayAnimatedMediaToBridge(appCtx, media, hostPkg, touchX, touchY, token)
                                }.getOrDefault(false)
                                break
                            }
                        }
                        if (blockDouyinIdx1 || idx >= 2) break
                    } else {
                        if (canExtractImage && !isCancelled()) {
                            val res = runCatching {
                                AnimatedMediaExtractor.extractFromViewWithDiagnostics(
                                    view = view,
                                    allowUiFrameSampling = true,
                                    isCancelled = isCancelled
                                )
                            }.getOrNull()
                            val media = res?.media
                            if (media != null && !isCancelled()) {
                                relayed = runCatching {
                                    relayAnimatedMediaToBridge(appCtx, media, hostPkg, touchX, touchY, token)
                                }.getOrDefault(false)
                                break
                            }
                        }
                        if (canExtractImage && deferredStaticView == null) {
                            deferredStaticView = view
                        }
                        val isStatic = canExtractImage && runCatching {
                            AnimatedMediaExtractor.isLoadedStaticImageView(view)
                        }.getOrDefault(false)
                        if (!isLivePkg && idx == 0 && isStatic) {
                            break
                        } else if (isLivePkg && (blockDouyinIdx1 || idx >= 2)) {
                            break
                        }
                    }
                }
                if (!relayed && deferredStaticView != null && !isCancelled()) {
                    val staticMedia = runCatching {
                        AnimatedMediaExtractor.extractOriginalStaticImageFromView(
                            view = deferredStaticView,
                            isCancelled = isCancelled,
                            allowNetworkUpgrade = true
                        )
                    }.getOrNull()
                    if (staticMedia != null && !isCancelled()) {
                        relayed = runCatching {
                            relayStaticImageToBridge(appCtx, staticMedia, hostPkg, touchX, touchY, token)
                        }.getOrDefault(false)
                    }
                }
            } catch (t: Throwable) {
                XposedReflect.logWarn(xposedRef, TAG, "onDemandAnimatedExtract failed: ${t.message}")
            } finally {
                if (!relayed) {
                    runCatching { abortRecentMediaOnBridge(appCtx, hostPkg, token) }
                }
            }
        }
    }

    private fun handleTapCaptureAtPoint(appCtx: Context, hostPkg: String, tapX: Float, tapY: Float) {
        registerHostCommandMessenger(appCtx, hostPkg, isResumed = true, force = false)
        val roots = collectVisibleWindowRoots()
        val loc = IntArray(2)
        for (root in roots) {
            root.getLocationOnScreen(loc)
            if (tapX < loc[0] || tapX > loc[0] + root.width || tapY < loc[1] || tapY > loc[1] + root.height) {
                continue
            }
            when (captureContentAtPoint(appCtx, hostPkg, root, tapX, tapY)) {
                TapCaptureOutcome.CAPTURED, TapCaptureOutcome.DISMISSED_SCRIM -> return
                TapCaptureOutcome.NOT_FOUND -> {
                    val flags = (root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
                    if ((flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0) {
                        dispatchSyntheticTap(root, tapX - loc[0], tapY - loc[1])
                        return
                    }
                }
            }
        }
    }

    private fun handleDirectCaptureAtPoint(appCtx: Context, hostPkg: String, tapX: Float, tapY: Float) {
        registerHostCommandMessenger(appCtx, hostPkg, isResumed = true, force = false)
        val nowMs = SystemClock.uptimeMillis()
        val density = appCtx.resources?.displayMetrics?.density?.coerceAtLeast(1f) ?: 3f
        if (shouldSuppressDuplicateDirectCapture(
                lastOpenPortalAtMs = lastOpenPortalAtMs,
                lastOpenPortalX = lastOpenPortalX,
                lastOpenPortalY = lastOpenPortalY,
                nowMs = nowMs,
                tapX = tapX,
                tapY = tapY,
                maxDistPx = 64f * density
            )
        ) {
            return
        }
        lastDirectCaptureDispatchedAtMs = nowMs
        // Cancel any racing long-press / big-image-hold / X-hold timers and in-flight captureExecutor jobs
        // so a single firm press can NEVER emit two competing open_portal IPCs.
        mediaTokenSeq.incrementAndGet()
        cancelPendingPreExtract()
        cancelXDecorTouchState()
        cancelAllActiveTouchStates()

        val roots = collectVisibleWindowRoots()
        val loc = IntArray(2)
        for (root in roots) {
            root.getLocationOnScreen(loc)
            if (tapX < loc[0] || tapX > loc[0] + root.width || tapY < loc[1] || tapY > loc[1] + root.height) {
                continue
            }
            if (captureContentAtPoint(appCtx, hostPkg, root, tapX, tapY, openPortalDirectly = true) ==
                TapCaptureOutcome.CAPTURED
            ) {
                return
            }
        }
        // Fast explicit miss so PortalOverlayController immediately transitions to region capture
        // instead of stalling on the fallback timeout.
        mediaSignalExecutor.execute {
            sendBarometerDirectCaptureMissToBridge(appCtx, hostPkg, tapX, tapY)
        }
    }

    private fun captureContentAtPoint(
        appCtx: Context,
        hostPkg: String,
        root: View,
        tapX: Float,
        tapY: Float,
        openPortalDirectly: Boolean = false
    ): TapCaptureOutcome {
        val dm = root.resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val minImgPx = (36f * dm.density).roundToInt()
        val maxControlIconPx = (56f * dm.density).roundToInt()
        val loc = IntArray(2)

        fun isLoadingOverlayView(view: View): Boolean = isLoadingOrOverlayView(view, includeSocialOverlays = false)

        fun isScrollOrContentContainer(view: View): Boolean {
            val cls = view.javaClass.name
            return cls.contains("ScrollView") ||
                cls.contains("RecyclerView") ||
                cls.contains("ListView") ||
                cls.contains("ViewPager") ||
                cls.contains("WebView")
        }

        fun isDarkTranslucentScrim(view: View): Boolean {
            if (!view.isClickable) return false
            if (isScrollOrContentContainer(view)) return false
            if (view.width < screenW * 0.70f || view.height < screenH * 0.50f) return false
            val bg = view.background as? ColorDrawable ?: return false
            val color = bg.color
            val alpha = Color.alpha(color)
            if (alpha !in 30..235) return false
            return Color.red(color) < 45 && Color.green(color) < 45 && Color.blue(color) < 45
        }

        fun isRenderableContentImageView(view: View): Boolean {
            if (view is ImageView) {
                if (isDecorativeImageResourceId(view, allowMaskToken = isWeChatMaskImageWidget(view))) {
                    return false
                }
                if (isDecorativeImageClassName(view.javaClass.name)) {
                    return false
                }
                val d = view.drawable
                if (d is ColorDrawable) return false
                if (AnimatedMediaExtractor.isLikelyAnimatedView(view)) {
                    return d != null || hasNonEmptyDrawableOrBitmapField(view)
                }
                return d != null
            }
            if (isCustomContentImageView(view)) {
                if (isDecorativeImageResourceId(view, allowMaskToken = true)) {
                    return false
                }
                return when (val probe = probeViewDrawable(view)) {
                    is DrawableProbe.Found -> probe.drawable !is ColorDrawable
                    DrawableProbe.NoMethod -> true
                    DrawableProbe.NullReturned -> hasNonEmptyDrawableOrBitmapField(view)
                }
            }
            return false
        }

        fun computeTightViewRect(view: View, l: Int, t: Int, r: Int, b: Int): Rect {
            val rect = Rect(l, t, r, b)
            val vis = Rect()
            if (view.getGlobalVisibleRect(vis) && !vis.isEmpty) {
                rect.intersect(vis)
            }
            if (view is ImageView) {
                val d = view.drawable
                val dw = d?.intrinsicWidth ?: 0
                val dh = d?.intrinsicHeight ?: 0
                if (d != null && dw > 0 && dh > 0) {
                    val matrix = view.imageMatrix
                    if (!matrix.isIdentity || view.scaleType != ImageView.ScaleType.FIT_XY) {
                        val mapped = RectF(0f, 0f, dw.toFloat(), dh.toFloat())
                        if (matrix.mapRect(mapped)) {
                            val offsetX = (l + view.paddingLeft).toFloat()
                            val offsetY = (t + view.paddingTop).toFloat()
                            val imgRect = Rect(
                                (mapped.left + offsetX).roundToInt(),
                                (mapped.top + offsetY).roundToInt(),
                                (mapped.right + offsetX).roundToInt(),
                                (mapped.bottom + offsetY).roundToInt()
                            )
                            if (imgRect.intersect(rect) && imgRect.width() >= 24 && imgRect.height() >= 24) {
                                val imgArea = imgRect.width().toLong() * imgRect.height().toLong()
                                val rectArea = rect.width().toLong() * rect.height().toLong()
                                if (imgArea < rectArea) {
                                    return imgRect
                                }
                            }
                        }
                    }
                }
            }
            return rect
        }

        fun extractViewText(view: View): String? {
            if (view is ImageView || isCustomContentImageView(view)) return null
            val raw: String? = when {
                view is TextView -> view.text?.toString()
                view !is ViewGroup || view.javaClass.simpleName.let {
                    it.contains("Text", ignoreCase = true) ||
                        it.contains("Neat", ignoreCase = true) ||
                        it.contains("Comment", ignoreCase = true) ||
                        it.contains("Rich", ignoreCase = true) ||
                        it.contains("Span", ignoreCase = true)
                } -> {
                    val reflected = runCatching {
                        val m = view.javaClass.getMethod("getText")
                        (m.invoke(view) as? CharSequence)?.toString()
                    }.getOrNull()
                    if (!reflected.isNullOrBlank()) {
                        reflected
                    } else {
                        val wrappedText = runCatching {
                            val m = view.javaClass.getMethod("getWrappedTextView")
                            (m.invoke(view) as? TextView)?.text?.toString()
                        }.getOrNull()
                        if (!wrappedText.isNullOrBlank()) {
                            wrappedText
                        } else if (!view.contentDescription.isNullOrBlank() &&
                            view.height < screenH * 0.55f &&
                            !isImageAccessibilityDescription(view.contentDescription?.toString())
                        ) {
                            view.contentDescription.toString()
                        } else if (view.height < screenH * 0.55f && view.width < screenW * 0.98f) {
                            runCatching {
                                view.createAccessibilityNodeInfo()?.text?.toString()
                            }.getOrNull()
                        } else {
                            null
                        }
                    }
                }
                else -> null
            }
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isBlank() || PortalContentFilter.isNoisePlayerText(trimmed)) return null
            return trimmed
        }

        data class HitCandidate(val view: View, val isImage: Boolean, val text: String?, val rect: Rect)
        var dismissedScrim = false
        var largeImageFallback: HitCandidate? = null

        val isXPkg = XMediaExtractor.isSupportedPackage(hostPkg)
        val isLivePkg = LivePhotoExtractor.isSupportedPackage(hostPkg)

        fun findTopmost(view: View): HitCandidate? {
            if (view.visibility != View.VISIBLE || view.alpha <= 0.01f) return null
            view.getLocationOnScreen(loc)
            val l = loc[0]
            val t = loc[1]
            val r = l + view.width
            val b = t + view.height
            if (tapX < l || tapX > r || tapY < t || tapY > b) return null
            if (isLoadingOverlayView(view)) return null

            if (view is ViewGroup) {
                for (i in view.childCount - 1 downTo 0) {
                    val child = view.getChildAt(i)
                    val hadLargeBefore = largeImageFallback != null
                    val hit = findTopmost(child)
                    if (hit != null) return hit
                    if (dismissedScrim) return null
                    // Once a higher-Z child records a fullscreen content image fallback, stop visiting
                    // lower-Z siblings behind it so occluded background views never override it.
                    if (!hadLargeBefore && largeImageFallback != null) {
                        break
                    }
                    if (!openPortalDirectly && i > 0 && child.visibility == View.VISIBLE && child.alpha > 0.01f) {
                        child.getLocationOnScreen(loc)
                        val cl = loc[0]
                        val ct = loc[1]
                        val cr = cl + child.width
                        val cb = ct + child.height
                        if (tapX >= cl && tapX <= cr && tapY >= ct && tapY <= cb && isDarkTranslucentScrim(child)) {
                            dismissedScrim = true
                            dispatchSyntheticTap(child, tapX - cl, tapY - ct)
                            return null
                        }
                    }
                }
            }

            if ((view is ImageView || isCustomContentImageView(view)) && view.width >= minImgPx && view.height >= minImgPx) {
                val isChromeControl = view.width <= maxControlIconPx && view.height <= maxControlIconPx && (
                    view is android.widget.ImageButton ||
                        PortalContentFilter.isInTopOrBottomChromeBar(t, b, screenH, dm.density) ||
                        PortalContentFilter.isNavigationActionDescription(view.contentDescription?.toString())
                    )
                if (!isChromeControl && isRenderableContentImageView(view)) {
                    val tightRect = computeTightViewRect(view, l, t, r, b)
                    if (isLargeContainerBounds(tightRect.width(), tightRect.height(), screenW, screenH)) {
                        if (largeImageFallback == null) {
                            largeImageFallback = HitCandidate(view, isImage = true, text = null, rect = tightRect)
                        }
                    } else {
                        return HitCandidate(view, isImage = true, text = null, rect = tightRect)
                    }
                }
            } else if (isXPkg && XMediaExtractor.isXVideoOutputView(view) && view.width >= minImgPx && view.height >= minImgPx) {
                val tightRect = computeTightViewRect(view, l, t, r, b)
                if (isLargeContainerBounds(tightRect.width(), tightRect.height(), screenW, screenH)) {
                    if (largeImageFallback == null) {
                        largeImageFallback = HitCandidate(view, isImage = true, text = null, rect = tightRect)
                    }
                } else {
                    return HitCandidate(view, isImage = true, text = null, rect = tightRect)
                }
            } else if (isXPkg && XMediaExtractor.isXComposeHostView(view) && view.width >= minImgPx && view.height >= minImgPx) {
                val tightRect = computeTightViewRect(view, l, t, r, b)
                if (largeImageFallback == null) {
                    largeImageFallback = HitCandidate(view, isImage = true, text = null, rect = tightRect)
                }
            } else if ((AnimatedMediaExtractor.isLikelyAnimatedView(view) ||
                    (isLivePkg && LivePhotoExtractor.isLikelyLivePhotoView(view, hostPkg))) &&
                view.width >= minImgPx && view.height >= minImgPx
            ) {
                val tightRect = computeTightViewRect(view, l, t, r, b)
                if (isLargeContainerBounds(tightRect.width(), tightRect.height(), screenW, screenH)) {
                    if (largeImageFallback == null) {
                        largeImageFallback = HitCandidate(view, isImage = true, text = null, rect = tightRect)
                    }
                } else {
                    return HitCandidate(view, isImage = true, text = null, rect = tightRect)
                }
            }
            val text = extractViewText(view)
            if (text != null) {
                val isChromeTabLabel = text.length <= 4 &&
                    view.height <= maxControlIconPx &&
                    PortalContentFilter.isInTopOrBottomChromeBar(t, b, screenH, dm.density)
                if (!isChromeTabLabel) {
                    val tightRect = computeTightViewRect(view, l, t, r, b)
                    return HitCandidate(view, isImage = false, text = text, rect = tightRect)
                }
            }
            return null
        }

        fun resolveTextAnchorForView(
            view: View,
            capturedText: String,
            tapX: Float,
            tapY: Float
        ): Pair<Int, Float> {
            val tv: TextView? = (view as? TextView) ?: runCatching {
                view.javaClass.getMethod("getWrappedTextView").invoke(view) as? TextView
            }.getOrNull()
            val viewLoc = IntArray(2)
            view.getLocationOnScreen(viewLoc)
            val anchorOffset = if (tv != null && tapX >= 0f && tapY >= 0f) {
                val tvLoc = IntArray(2)
                tv.getLocationOnScreen(tvLoc)
                val useTvBounds = tv.width > 0 && tv.height > 0
                val refX = if (useTvBounds) tvLoc[0] else viewLoc[0]
                val refY = if (useTvBounds) tvLoc[1] else viewLoc[1]
                val refW = if (useTvBounds) tv.width else view.width
                val refH = if (useTvBounds) tv.height else view.height
                val raw = tv.text?.toString().orEmpty()
                val leadingTrim = raw.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                val localX = (tapX - refX).coerceIn(0f, refW.toFloat().coerceAtLeast(1f))
                val localY = (tapY - refY).coerceIn(0f, refH.toFloat().coerceAtLeast(1f))
                val rawOffset = runCatching { tv.getOffsetForPosition(localX, localY) }.getOrDefault(-1)
                if (rawOffset >= 0) (rawOffset - leadingTrim).coerceIn(0, capturedText.length) else -1
            } else {
                -1
            }
            val tvLayoutH = tv?.layout?.height ?: 0
            val anchorRatio = computeTextAnchorRatio(
                tapY = tapY,
                viewTopOnScreen = viewLoc[1],
                viewHeight = view.height,
                contentScrollY = if (tvLayoutH > 0) tv!!.scrollY else 0,
                paddingTop = if (tvLayoutH > 0) tv!!.totalPaddingTop else 0,
                layoutHeight = tvLayoutH
            )
            return anchorOffset to anchorRatio
        }

        fun emitHit(
            type: PayloadType,
            text: String,
            imagePath: String?,
            rect: Rect?,
            anchorCharOffset: Int = -1,
            anchorParagraphRatio: Float = -1f
        ) {
            if (openPortalDirectly) {
                val side = resolveLongPressDockSide(cachedDockSide, if (tapX < screenW * 0.42f) -1f else 1f)
                sendToPortal(
                    context = appCtx,
                    type = type,
                    text = text,
                    imagePath = imagePath,
                    sourcePkg = hostPkg,
                    side = side,
                    touchX = tapX,
                    touchY = tapY,
                    contentRect = rect,
                    requireCharge = false,
                    anchorCharOffset = anchorCharOffset,
                    anchorParagraphRatio = anchorParagraphRatio
                )
            } else {
                sendCollectedItemToBridge(
                    context = appCtx,
                    type = type,
                    text = text,
                    imagePath = imagePath,
                    sourcePkg = hostPkg,
                    touchX = tapX,
                    touchY = tapY,
                    contentRect = rect
                )
            }
        }

        val hit = findTopmost(root) ?: largeImageFallback
        if (dismissedScrim) return TapCaptureOutcome.DISMISSED_SCRIM
        if (hit == null) return TapCaptureOutcome.NOT_FOUND
        if (!hit.isImage && !hit.text.isNullOrBlank()) {
            val capturedText = hit.text
            val capturedRect = hit.rect
            val (anchorOffset, anchorRatio) = resolveTextAnchorForView(hit.view, capturedText, tapX, tapY)
            mediaSignalExecutor.execute {
                emitHit(
                    PayloadType.TEXT,
                    capturedText,
                    null,
                    capturedRect,
                    anchorCharOffset = anchorOffset,
                    anchorParagraphRatio = anchorRatio
                )
            }
            return TapCaptureOutcome.CAPTURED
        }

        val targetView = hit.view
        val capturedRect = hit.rect
        val isVideoSurface = targetView is android.view.TextureView || targetView is android.view.SurfaceView
        val viewRef = WeakReference(targetView)
        val downTimeSnapshot = pendingDownTimeMs
        val density = dm.density.coerceAtLeast(1f)

        // 0ms fast-path for barometer direct capture: reuse fresh pre-extracted media immediately!
        if (openPortalDirectly) {
            val alreadyReady = findReusablePreExtractedMedia(hostPkg, targetView, downTimeSnapshot, tapX, tapY, density)
            if (alreadyReady != null && java.io.File(alreadyReady.imagePath).isFile) {
                val preReadyPath = alreadyReady.imagePath
                val upgradeViewRef = if (alreadyReady.payloadType == PayloadType.IMAGE && !isXPkg) {
                    WeakReference(targetView)
                } else {
                    null
                }
                mediaSignalExecutor.execute {
                    emitHit(alreadyReady.payloadType, "", preReadyPath, capturedRect)
                    val uv = upgradeViewRef?.get()
                    if (uv != null) {
                        val deadline = SystemClock.uptimeMillis() + 2500L
                        val origPath = tryWriteStaticOriginalViaBridge(appCtx, uv, isCancelled = { SystemClock.uptimeMillis() > deadline })
                        if (origPath != null && origPath != preReadyPath) {
                            emitHit(
                                PayloadType.IMAGE,
                                "",
                                origPath,
                                capturedRect,
                                anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                            )
                        }
                    }
                }
                return TapCaptureOutcome.CAPTURED
            }
        }

        val inflightLatch = if (openPortalDirectly && downTimeSnapshot > 0L && activePreExtractDownTimeMs == downTimeSnapshot) {
            activePreExtractLatch
        } else {
            null
        }
        // Independent per-tap deadline so tapping photo #3 never cancels photo #2's live-photo extraction.
        val tapDeadlineMs = SystemClock.uptimeMillis() + 3500L
        val isCancelled: () -> Boolean = { SystemClock.uptimeMillis() > tapDeadlineMs }
        captureExecutor.execute {
            var deferredSnapshot: Pair<Bitmap, Boolean>? = null
            var emitted = false
            fun emitTracked(
                type: PayloadType,
                text: String,
                imagePath: String?,
                rect: Rect?,
                anchorCharOffset: Int = -1
            ) {
                emitted = true
                emitHit(type, text, imagePath, rect, anchorCharOffset = anchorCharOffset)
            }
            try {
                if (openPortalDirectly && inflightLatch != null) {
                    runCatching {
                        inflightLatch.await(160L, TimeUnit.MILLISECONDS)
                    }
                    val vCheck = viewRef.get()
                    if (vCheck != null) {
                        val reused = findReusablePreExtractedMedia(hostPkg, vCheck, downTimeSnapshot, tapX, tapY, density)
                        if (reused != null && java.io.File(reused.imagePath).isFile) {
                            emitTracked(reused.payloadType, "", reused.imagePath, capturedRect)
                            if (reused.payloadType == PayloadType.IMAGE && !isXPkg && !isCancelled()) {
                                val origPath = tryWriteStaticOriginalViaBridge(appCtx, vCheck, isCancelled)
                                if (origPath != null && origPath != reused.imagePath) {
                                    emitTracked(
                                        PayloadType.IMAGE,
                                        "",
                                        origPath,
                                        capturedRect,
                                        anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                    )
                                }
                            }
                            return@execute
                        }
                    }
                }
                val v = viewRef.get()
                if (v != null) {
                    if (isXPkg && XMediaExtractor.isXCaptureTargetView(v)) {
                        val xRes = runCatching {
                            XMediaExtractor.extractAtPoint(
                                view = v,
                                appCtx = appCtx,
                                touchX = tapX,
                                touchY = tapY,
                                allowNetworkUpgrade = true,
                                isCancelled = isCancelled
                            )
                        }.getOrNull()
                        if (xRes != null) {
                            when (xRes) {
                                is XMediaExtractor.XMediaResult.Gif -> {
                                    val path = writeBytesToBridge(appCtx, "gif", xRes.bytes)
                                    if (path != null) {
                                        emitTracked(PayloadType.GIF, "", path, capturedRect)
                                        return@execute
                                    }
                                }
                                is XMediaExtractor.XMediaResult.Image -> {
                                    val path = writeBytesToBridge(appCtx, xRes.ext, xRes.bytes)
                                    if (path != null) {
                                        emitTracked(PayloadType.IMAGE, "", path, capturedRect)
                                        return@execute
                                    }
                                }
                            }
                        }
                    } else if (isLivePkg && !shouldPrioritizeAnimatedBeforeLive(
                            isDedicatedEmoji = isDedicatedEmojiViewClassName(v.javaClass.name),
                            isConfirmedAnimatedDrawable = runCatching {
                                AnimatedMediaExtractor.isConfirmedAnimatedDrawable(v)
                            }.getOrDefault(false)
                        )
                    ) {
                        val livePath = runCatching { tryWriteLivePhotoViaBridge(appCtx, v, null, isCancelled) }.getOrNull()
                        if (livePath != null) {
                            emitTracked(PayloadType.LIVE_PHOTO, "", livePath, capturedRect)
                            return@execute
                        }
                        if (!isVideoSurface) {
                            val gifPath = runCatching { tryWriteAnimatedMediaViaBridge(appCtx, v, isCancelled) }.getOrNull()
                            if (gifPath != null) {
                                emitTracked(PayloadType.GIF, "", gifPath, capturedRect)
                                return@execute
                            }
                            val staticPath = runCatching {
                                tryWriteStaticOriginalViaBridge(
                                    appCtx,
                                    v,
                                    isCancelled,
                                    allowNetworkUpgrade = !openPortalDirectly
                                )
                            }.getOrNull()
                            if (staticPath != null) {
                                emitTracked(PayloadType.IMAGE, "", staticPath, capturedRect)
                                if (openPortalDirectly && !isCancelled()) {
                                    val origPath = runCatching {
                                        tryWriteStaticOriginalViaBridge(appCtx, v, isCancelled, allowNetworkUpgrade = true)
                                    }.getOrNull()
                                    if (origPath != null && origPath != staticPath) {
                                        emitTracked(
                                            PayloadType.IMAGE,
                                            "",
                                            origPath,
                                            capturedRect,
                                            anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                        )
                                    }
                                }
                                return@execute
                            }
                        }
                    } else {
                        if (!isVideoSurface) {
                            val gifPath = runCatching { tryWriteAnimatedMediaViaBridge(appCtx, v, isCancelled) }.getOrNull()
                            if (gifPath != null) {
                                emitTracked(PayloadType.GIF, "", gifPath, capturedRect)
                                return@execute
                            }
                        }
                        if (isLivePkg) {
                            val livePath = runCatching { tryWriteLivePhotoViaBridge(appCtx, v, null, isCancelled) }.getOrNull()
                            if (livePath != null) {
                                emitTracked(PayloadType.LIVE_PHOTO, "", livePath, capturedRect)
                                return@execute
                            }
                        }
                        if (!isVideoSurface) {
                            val staticPath = runCatching {
                                tryWriteStaticOriginalViaBridge(
                                    appCtx,
                                    v,
                                    isCancelled,
                                    allowNetworkUpgrade = !openPortalDirectly
                                )
                            }.getOrNull()
                            if (staticPath != null) {
                                emitTracked(PayloadType.IMAGE, "", staticPath, capturedRect)
                                if (openPortalDirectly && !isCancelled()) {
                                    val origPath = runCatching {
                                        tryWriteStaticOriginalViaBridge(appCtx, v, isCancelled, allowNetworkUpgrade = true)
                                    }.getOrNull()
                                    if (origPath != null && origPath != staticPath) {
                                        emitTracked(
                                            PayloadType.IMAGE,
                                            "",
                                            origPath,
                                            capturedRect,
                                            anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                        )
                                    }
                                }
                                return@execute
                            }
                        }
                    }

                    // Deferred UI-thread snapshot fallback (including TextureView.getBitmap for video surfaces)
                    deferredSnapshot = if (isVideoSurface) {
                        captureTextureViewBitmapSync(v)
                    } else if (v !is ViewGroup) {
                        captureStaticBitmapSync(v)
                    } else {
                        null
                    }
                    val snap = deferredSnapshot
                    if (snap != null && !snap.first.isRecycled) {
                        val imgPath = writeRawBitmapViaBridge(appCtx, snap.first)
                        if (imgPath != null) {
                            emitTracked(PayloadType.IMAGE, "", imgPath, capturedRect)
                            if (openPortalDirectly && !isVideoSurface && !isCancelled()) {
                                val origPath = runCatching {
                                    tryWriteStaticOriginalViaBridge(appCtx, v, isCancelled, allowNetworkUpgrade = true)
                                }.getOrNull()
                                if (origPath != null && origPath != imgPath) {
                                    emitTracked(
                                        PayloadType.IMAGE,
                                        "",
                                        origPath,
                                        capturedRect,
                                        anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                XposedReflect.logWarn(xposedRef, TAG, "captureContentAtPoint async failed: ${t.message}")
            } finally {
                if (deferredSnapshot != null && deferredSnapshot.second && !deferredSnapshot.first.isRecycled) {
                    deferredSnapshot.first.recycle()
                }
                if (openPortalDirectly && !emitted) {
                    sendBarometerDirectCaptureMissToBridge(appCtx, hostPkg, tapX, tapY)
                }
            }
        }
        return TapCaptureOutcome.CAPTURED
    }

    private fun sendBarometerDirectCaptureMissToBridge(
        context: Context,
        sourcePkg: String,
        touchX: Float,
        touchY: Float
    ) {
        val extras = Bundle().apply {
            putString(PortalOverlayService.EXTRA_SOURCE_PKG, sourcePkg)
            putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
            putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
        }
        runCatching {
            callPortalBridge(
                context = context,
                method = PortalBridgeProvider.METHOD_BAROMETER_DIRECT_CAPTURE_MISS,
                extras = extras
            )
        }
    }

    private fun sendCollectedItemToBridge(
        context: Context,
        type: PayloadType,
        text: String,
        imagePath: String?,
        sourcePkg: String,
        touchX: Float,
        touchY: Float,
        contentRect: Rect?
    ) {
        val extras = Bundle().apply {
            putString(PortalOverlayService.EXTRA_TYPE, type.name)
            putString(PortalOverlayService.EXTRA_TEXT, text)
            putString(PortalOverlayService.EXTRA_IMAGE_PATH, imagePath)
            putString(PortalOverlayService.EXTRA_SOURCE_PKG, sourcePkg)
            putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
            putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
            if (contentRect != null && !contentRect.isEmpty) {
                putInt(PortalOverlayService.EXTRA_CONTENT_LEFT, contentRect.left)
                putInt(PortalOverlayService.EXTRA_CONTENT_TOP, contentRect.top)
                putInt(PortalOverlayService.EXTRA_CONTENT_RIGHT, contentRect.right)
                putInt(PortalOverlayService.EXTRA_CONTENT_BOTTOM, contentRect.bottom)
            }
        }
        runCatching {
            callPortalBridge(
                context = context,
                method = PortalBridgeProvider.METHOD_COLLECT_ITEM,
                extras = extras
            )
        }
    }
}
