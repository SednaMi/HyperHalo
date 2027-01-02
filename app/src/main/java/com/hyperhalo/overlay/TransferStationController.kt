package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.graphics.BlurMaskFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Outline
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Choreographer
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.hyperhalo.core.AnimatedMediaConverter
import com.hyperhalo.core.BackdropContrastResolver
import com.hyperhalo.core.DiagnosticLogger
import com.hyperhalo.core.GallerySaver
import com.hyperhalo.core.HyperFreeformLauncher
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.LiveBackdropLumaClient
import com.hyperhalo.core.NativeSidebarGeometry
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.PortalBridgeProvider
import com.hyperhalo.core.PortalSide
import com.hyperhalo.core.StashItem
import com.hyperhalo.core.StashItemKind
import com.hyperhalo.core.TempMediaLeaseManager
import com.hyperhalo.core.TransferStationStore
import com.hyperhalo.HyperHaloApp
import com.hyperhalo.ui.BuiltInRuleIcons
import com.hyperhalo.xposed.SystemServerHook
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Manages the Transfer Station (中转站) floating UI:
 * 1. Dynamic soft-glass trigger button positioned directly below (or flipped above)
 *    the live Xiaomi native sidebar while the stash is non-empty.
 * 2. Secondary soft-glass mixed text/image selection panel with tap-to-select,
 *    swipe-to-delete, select-all/clear footer, and long-press convergence into
 *    Android native cross-app drag-and-drop (plus Dock forwarding).
 */
internal class TransferStationController(
    private val appContext: Context,
    private val windowManager: WindowManager?,
    private val isLiveDragCardAvailable: () -> Boolean = { HyperHaloApp.isModuleActivated() },
    private val dialogFactory: (touchable: Boolean, noLimits: Boolean) -> Dialog
) {

    data class NativeDragSession(
        val items: List<StashItem>,
        val itemIds: Set<Long>,
        val startRawX: Float = -1f
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val enterInterpolator = OverlayDesignTokens.effectsEnterInterpolator()

    // --- Dynamic Trigger Button state ---
    private var triggerDialog: Dialog? = null
    private val closingTriggerDialogs = mutableSetOf<Dialog>()
    private var triggerRoot: View? = null
    private var triggerIconView: ImageView? = null
    private var triggerIconUseLight: Boolean? = null
    private var triggerIsDark: Boolean = false
    private var triggerCurrentTint: Int = BackdropContrastResolver.DARK_ICON_COLOR
    private var triggerTintAnimator: ValueAnimator? = null
    private var triggerBadgeView: TextView? = null
    private var triggerAnimator: ValueAnimator? = null
    private var triggerCornerRadiusPx: Float = 0f
    private var triggerExiting: Boolean = false
    private var lastTriggerCount: Int = 0
    private var pendingTriggerShowRunnable: Runnable? = null
    private var currentTriggerPlacement: NativeSidebarGeometry.TriggerPlacement? = null
    private var lastTriggerRect: NativeSidebarGeometry.ScreenRect? = null
    private var currentTriggerSide: PortalSide = PortalSide.RIGHT
    private var triggerEntranceStarted: Boolean = false
    private var triggerEntranceCompleted: Boolean = false
    private var triggerAnimTargetX: Int = 0
    private var triggerAnimTargetY: Int = 0
    private var triggerAnimTargetW: Int = 0
    private var triggerAnimTargetH: Int = 0
    private var triggerOnTapOpen: ((PortalSide, NativeSidebarGeometry.ScreenRect) -> Unit)? = null

    // --- Secondary Panel state ---
    private var panelDialog: Dialog? = null
    private val closingPanelDialogs = mutableSetOf<Dialog>()
    private var panelRoot: LinearLayout? = null
    private var panelCountView: TextView? = null
    private var panelListLayout: LinearLayout? = null
    private var panelSelectAllBtn: TextView? = null
    private var panelClearBtn: TextView? = null
    private var clearConfirmArmed: Boolean = false
    private var clearConfirmRevertRunnable: Runnable? = null
    private var panelScrollView: ScrollView? = null
    private var panelWindowAnimator: ValueAnimator? = null
    private var pendingPanelGlassBlurRunnable: Runnable? = null
    private var pendingPrestageRunnable: Runnable? = null
    private var clearInProgress: Boolean = false
    private var panelIsDark: Boolean = false
    private var panelSide: PortalSide = PortalSide.RIGHT
    private var panelDockRefH: Int = 0
    private var panelDockCenterY: Int = 0
    private var panelTargetX: Int = 0
    private var panelTargetY: Int = 0
    private var panelTargetW: Int = 0
    private var panelTargetH: Int = 0
    private var panelOpen: Boolean = false
    private var nativeDragInFlight: Boolean = false
    private var dropConsumedByDock: Boolean = false
    private var activeDragSession: NativeDragSession? = null
    private var activeDragLeaseTokens: List<TempMediaLeaseManager.LeaseToken> = emptyList()
    private var activeDragPinnedPaths: List<String> = emptyList()

    private fun releaseActiveDragPinnedPaths() {
        val pinned = activeDragPinnedPaths
        if (pinned.isNotEmpty()) {
            activeDragPinnedPaths = emptyList()
            PortalBridgeProvider.releaseActiveCapturePaths(pinned)
        }
    }
    private var activeDragForegroundPkg: String = ""
    private var onPanelDismissAll: (() -> Unit)? = null
    private var onPrepareBeforeDrag: (() -> Unit)? = null
    private var onNativeDragBegin: ((NativeDragSession) -> Unit)? = null
    private var onNativeDragComplete: (() -> Unit)? = null
    private var onResolvePendingDockDrop: ((NativeDragSession) -> Boolean)? = null
    private var onEmptyDropRestore: (() -> Unit)? = null
    private var onSelectionChanged: ((List<StashItem>) -> Unit)? = null

    // --- Live real-glass drag card (aligned with normal HyperHalo drag cards) ---
    private var stashDragDialog: Dialog? = null
    private var stashDragCardView: View? = null
    private var stashDragTextView: TextView? = null
    private var stashDragBadgeView: TextView? = null
    private var stashDragTextUseLight: Boolean? = null
    private var stashDragTextColorAnim: ValueAnimator? = null
    private var stashDragIsWindowGlass: Boolean = false
    private var stashDragW: Int = 0
    private var stashDragH: Int = 0
    private var lastLiveDragRawX: Float = -1f
    private var lastLiveDragRawY: Float = -1f
    private var stashDragStartRawX: Float = Float.NaN
    private var stashDragStartRawY: Float = Float.NaN
    private var stashDragMovedPastSlop: Boolean = false
    private var stashDragCurrentPullX: Float = 0f
    private var stashDragCurrentPullY: Float = 0f
    private var stashDragTargetPullX: Float = 0f
    private var stashDragTargetPullY: Float = 0f
    private var stashDragMotionLastFrameNanos: Long = 0L
    private var stashDragLastTiltX: Int = Int.MIN_VALUE
    private var stashDragLastTiltNanos: Long = 0L
    private var stashDragTiltDeg: Float = 0f
    private var stashDragTiltAnimator: ObjectAnimator? = null
    private val stashDragTiltSettleRunnable = Runnable { settleLiveDragCardTilt() }
    private var stashDragHoveringDock: Boolean = false
    private val stashDragFannedStack = FannedBackStack("HyperHaloStashDragCardBack")
    private var stashDragRevealed: Boolean = false
    private var liveDragCardExiting: Boolean = false
    private var pendingStashDragRevealRunnable: Runnable? = null
    private var pendingNativeDragWatchdog: Runnable? = null
    private val nativeDragWatchdogMs: Long = 60_000L
    private var pendingClearRunnable: Runnable? = null
    private var pendingFirstSampleCallback: (() -> Unit)? = null
    private var liveDragExitAnimator: ValueAnimator? = null

    // --- Reusable fanned back-stack window for live multi-finger tap-to-collect ---
    private val multiCollectFannedStack = FannedBackStack("HyperHaloMultiCollectBack")
    private val choreographer = Choreographer.getInstance()
    private var dragFrameScheduled = false
    private var pendingDragRawX = 0f
    private var pendingDragRawY = 0f
    private var pendingDragHoverDock = false
    private var pendingDragMagPullX = 0f
    private var pendingDragMagPullY = 0f
    private val dragFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            dragFrameScheduled = false
            val needsNextFrame = applyLiveDragCardPosition(
                rawX = pendingDragRawX,
                rawY = pendingDragRawY,
                hoveringDock = pendingDragHoverDock,
                magneticPullX = pendingDragMagPullX,
                magneticPullY = pendingDragMagPullY,
                frameTimeNanos = frameTimeNanos
            )
            if (needsNextFrame && !liveDragCardExiting && stashDragDialog?.isShowing == true) {
                dragFrameScheduled = true
                choreographer.postFrameCallback(this)
            }
        }
    }

    private val selectedIds = linkedSetOf<Long>()
    private val pendingRemovingIds = mutableSetOf<Long>()
    private val itemRowViews = linkedMapOf<Long, View>()
    private val itemRowCheckViews = linkedMapOf<Long, SelectionCheckView>()
    private val itemRowColorAnims = linkedMapOf<Long, ValueAnimator>()
    private val itemRowRemoveAnims = linkedMapOf<Long, ValueAnimator>()
    private val itemRowSignatures = linkedMapOf<Long, String>()
    private val thumbBucketsByPath = java.util.concurrent.ConcurrentHashMap<String, MutableSet<Int>>()
    private val thumbCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            if (newValue == null) {
                val sep = key.lastIndexOf('@')
                if (sep > 0) {
                    val path = key.substring(0, sep)
                    val bucket = key.substring(sep + 1).toIntOrNull()
                    if (bucket != null) {
                        val buckets = thumbBucketsByPath[path]
                        if (buckets != null) {
                            buckets.remove(bucket)
                            if (buckets.isEmpty()) thumbBucketsByPath.remove(path, buckets)
                        }
                    }
                }
            }
        }
    }
    private val blurredBackThumbCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    private val blurShadowCache = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    private val stagedDragFiles = ConcurrentHashMap<String, File>()
    private val cachedFileFormats = ConcurrentHashMap<String, GallerySaver.ImageFormat>()
    private val workerExecutor = ThreadPoolExecutor(
        2,
        2,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { runnable ->
        Thread(runnable, "HyperHaloStashWorker").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    val isTriggerShowing: Boolean get() = !triggerExiting && triggerDialog?.isShowing == true
    val isPanelOpen: Boolean get() = panelOpen
    val isNativeDragging: Boolean get() = nativeDragInFlight
    fun activeNativeDragSession(): NativeDragSession? = if (nativeDragInFlight) activeDragSession else null
    fun currentTargetItems(): List<StashItem> =
        resolveTargetItemsForClick(TransferStationStore.items(), selectedIds)
    fun onLowMemory() {
        thumbCache.evictAll()
        blurredBackThumbCache.evictAll()
        blurShadowCache.evictAll()
    }

    fun pruneThumbCache(activeItems: List<StashItem>) {
        if (activeItems.isEmpty()) {
            thumbCache.evictAll()
            blurredBackThumbCache.evictAll()
            blurShadowCache.evictAll()
            stagedDragFiles.clear()
            cachedFileFormats.clear()
            return
        }
        val activePaths = activeItems.mapNotNull { it.imagePath }.toSet()
        for (key in thumbCache.snapshot().keys) {
            if (key.substringBefore('@') !in activePaths) thumbCache.remove(key)
        }
        for (key in blurredBackThumbCache.snapshot().keys) {
            if (key.substringBefore('@') !in activePaths) blurredBackThumbCache.remove(key)
        }
        stagedDragFiles.keys.retainAll(activePaths)
        val validFormatKeys = HashSet<String>(activePaths.size * 2 + 4).apply {
            addAll(activePaths)
            stagedDragFiles.values.forEach { add(it.absolutePath) }
        }
        cachedFileFormats.keys.retainAll(validFormatKeys)
    }

    private fun realScreenBounds(): Rect {
        val wmBounds = runCatching { windowManager?.maximumWindowMetrics?.bounds }.getOrNull()
        if (wmBounds != null && wmBounds.width() > 0 && wmBounds.height() > 0) {
            return wmBounds
        }
        val dm = appContext.resources.displayMetrics
        return Rect(0, 0, dm.widthPixels, dm.heightPixels)
    }

    private fun configureEdgeToEdgeOverlay(lp: WindowManager.LayoutParams) {
        OverlayDesignTokens.configureEdgeToEdgeWindow(lp)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            appContext.resources.displayMetrics
        ).roundToInt()

    // =========================================================================
    // 1. Dynamic Trigger Button (anchored below/above Xiaomi native sidebar)
    // =========================================================================

    private fun broadcastTriggerBounds(
        active: Boolean,
        placement: NativeSidebarGeometry.TriggerPlacement? = null
    ) {
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_STASH_TRIGGER_BOUNDS).apply {
                setPackage(appContext.packageName)
                putExtra("active", active)
                if (active && placement != null) {
                    putExtra("left", placement.x)
                    putExtra("top", placement.y)
                    putExtra("right", placement.x + placement.width)
                    putExtra("bottom", placement.y + placement.height)
                }
            }
            appContext.sendBroadcast(intent)
        }
    }

    private fun buildTriggerBorderDrawable(cornerRadiusPx: Float, isDark: Boolean): android.graphics.drawable.Drawable {
        val strokeColor = if (isDark) 0x47FFFFFF else 0x260F172A
        val strokeDrawable = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = cornerRadiusPx
            setStroke((0.85f * appContext.resources.displayMetrics.density).roundToInt().coerceAtLeast(1), strokeColor)
        }
        return LayerDrawable(
            arrayOf(
                HyperMaterialHelper.createCardBorderDrawable(appContext, cornerRadiusPx, isDark),
                strokeDrawable
            )
        )
    }

    fun showOrUpdateTriggerButton(
        sidebarRect: NativeSidebarGeometry.ScreenRect,
        count: Int,
        isDark: Boolean,
        onTapOpen: (PortalSide, NativeSidebarGeometry.ScreenRect) -> Unit
    ) {
        if (count <= 0) {
            hideTriggerButton(animate = true)
            return
        }
        val bounds = realScreenBounds()
        val screenW = bounds.width()
        val screenH = bounds.height()
        val density = appContext.resources.displayMetrics.density
        // Compact phone landscape game/video mode: avoid showing trigger over game/video toolbox.
        // Unfolded foldables and landscape tablets remain enabled.
        if (NativeSidebarGeometry.isCompactLandscape(screenW, screenH, density)) {
            hideTriggerButton(animate = false)
            return
        }
        val safeMetrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val visualSpec = NativeSidebarGeometry.resolveTriggerButtonVisualSpec(
            sidebarWidthPx = sidebarRect.width,
            density = density
        )
        val placement = NativeSidebarGeometry.computeTriggerPlacement(
            sidebarRect = sidebarRect,
            screenW = screenW,
            screenH = screenH,
            buttonWidthPx = visualSpec.widthPx,
            buttonHeightPx = visualSpec.heightPx,
            gapPx = visualSpec.gapBelowPx,
            topSafePx = safeMetrics.topInset + dp(8),
            bottomSafePx = safeMetrics.bottomInset + dp(10),
            edgeMarginPx = dp(8),
            aboveGapPx = visualSpec.gapAbovePx
        )
        lastTriggerRect = sidebarRect
        currentTriggerSide = placement.side
        triggerOnTapOpen = onTapOpen

        val existing = triggerDialog
        if (existing != null && existing.isShowing && triggerBadgeView != null && triggerRoot != null) {
            val prev = currentTriggerPlacement
            if (prev != null && prev.side != placement.side) {
                // Switching left <-> right: recreate on the target edge instead of teleporting across the screen.
                hideTriggerButton(animate = false)
            } else {
                val wasExiting = triggerExiting
                if (wasExiting) {
                    // Interrupt-safe mid-hide recovery: cancel exit cleanly and re-activate the live window.
                    triggerExiting = false
                    triggerAnimator?.cancel()
                    triggerAnimator = null
                    closingTriggerDialogs.remove(existing)
                    triggerRoot?.isEnabled = true
                }
                val themeChanged = triggerIsDark != isDark
                triggerIsDark = isDark
                val badge = triggerBadgeView
                val prevCount = lastTriggerCount
                lastTriggerCount = count
                val nextText = count.toString()
                if (badge != null && badge.text?.toString() != nextText) {
                    badge.text = nextText
                    if (!OverlayDesignTokens.isReducedMotion()) {
                        badge.resetPivot()
                        badge.animate().cancel()
                        badge.scaleX = 1.24f
                        badge.scaleY = 1.24f
                        badge.animate()
                            .setStartDelay(0L)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                            .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                            .start()
                        if (count > prevCount) {
                            triggerIconView?.let { iv ->
                                iv.resetPivot()
                                iv.animate().cancel()
                                iv.animate()
                                    .scaleX(1.12f)
                                    .scaleY(1.12f)
                                    .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                                    .setInterpolator(OverlayDesignTokens.effectsEnterInterpolator())
                                    .withEndAction {
                                        iv.animate()
                                            .scaleX(1f)
                                            .scaleY(1f)
                                            .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                                            .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                                            .start()
                                    }
                                    .start()
                            }
                            playTriggerStashPulseRing(isDark)
                        }
                    }
                }
                val sizeChanged = prev?.width != placement.width || prev?.height != placement.height
                if (themeChanged) {
                    triggerIconUseLight = null
                    val initTint = if (isDark) BackdropContrastResolver.LIGHT_ICON_COLOR else BackdropContrastResolver.DARK_ICON_COLOR
                    triggerCurrentTint = initTint
                    triggerIconView?.colorFilter = PorterDuffColorFilter(initTint, PorterDuff.Mode.SRC_IN)
                    badge?.let { applyGlassBadgeStyle(it, useLightForeground = isDark) }
                }
                if (themeChanged || sizeChanged) {
                    triggerCornerRadiusPx = visualSpec.cornerRadiusPx
                    (triggerRoot as? FrameLayout)?.foreground =
                        buildTriggerBorderDrawable(visualSpec.cornerRadiusPx, isDark)
                }
                currentTriggerPlacement = placement
                val slideOffsetX = if (placement.side == PortalSide.RIGHT) dp(18) else -dp(18)
                val posNearSame = !wasExiting &&
                    prev != null &&
                    abs(prev.x - placement.x) <= 2 &&
                    abs(prev.y - placement.y) <= 2 &&
                    !sizeChanged
                if (!posNearSame || themeChanged || wasExiting) {
                    if (sizeChanged) {
                        triggerIconView?.let { iv ->
                            val ilp = iv.layoutParams
                            if (ilp != null && (ilp.width != visualSpec.iconSizePx || ilp.height != visualSpec.iconSizePx)) {
                                ilp.width = visualSpec.iconSizePx
                                ilp.height = visualSpec.iconSizePx
                                iv.layoutParams = ilp
                                iv.setImageBitmap(BuiltInRuleIcons.loadTriggerStashIcon(visualSpec.iconSizePx))
                            }
                        }
                        (badge?.layoutParams as? FrameLayout.LayoutParams)?.let { blp ->
                            if (blp.topMargin != visualSpec.badgeInsetTopPx || blp.marginEnd != visualSpec.badgeInsetEndPx) {
                                blp.topMargin = visualSpec.badgeInsetTopPx
                                blp.marginEnd = visualSpec.badgeInsetEndPx
                                badge.layoutParams = blp
                            }
                        }
                        triggerRoot?.layoutParams = ViewGroup.LayoutParams(placement.width, placement.height)
                    }
                    existing.window?.let { win ->
                        if (themeChanged || sizeChanged) {
                            HyperMaterialHelper.applyWindowGlassBlur(
                                appContext,
                                win,
                                visualSpec.cornerRadiusPx,
                                isDark,
                                HyperMaterialHelper.GlassSurfaceStyle.DEFAULT
                            )
                        }
                        val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
                        if (wasExiting) {
                            // Smoothly spring back from live mid-exit presentation state (zero blink/stall).
                            // Apply final window size ONCE (never resize PassBlur frame-by-frame!).
                            val startX = win.attributes.x
                            val startY = win.attributes.y
                            val startAlpha = win.attributes.alpha.coerceIn(HyperMaterialHelper.WARMUP_HIDDEN_ALPHA, 1f)
                            triggerAnimTargetX = placement.x
                            triggerAnimTargetY = placement.y
                            triggerAnimTargetW = placement.width
                            triggerAnimTargetH = placement.height
                            triggerEntranceStarted = true
                            triggerEntranceCompleted = false
                            if (OverlayDesignTokens.isReducedMotion()) {
                                scaleTarget.animate().cancel()
                                scaleTarget.scaleX = 1f
                                scaleTarget.scaleY = 1f
                                scaleTarget.resetPivot()
                                val lp = win.attributes
                                configureEdgeToEdgeOverlay(lp)
                                lp.x = placement.x
                                lp.y = placement.y
                                lp.width = placement.width
                                lp.height = placement.height
                                lp.alpha = 1f
                                runCatching {
                                    windowManager?.updateViewLayout(win.decorView, lp)
                                    win.decorView.invalidateOutline()
                                }
                                triggerEntranceCompleted = true
                            } else {
                                if (sizeChanged) {
                                    val lp = win.attributes
                                    configureEdgeToEdgeOverlay(lp)
                                    lp.width = placement.width
                                    lp.height = placement.height
                                    runCatching {
                                        windowManager?.updateViewLayout(win.decorView, lp)
                                        win.decorView.invalidateOutline()
                                    }
                                }
                                val springInterp = OverlayDesignTokens.spatialSnappySpring()
                                val alphaInterp = OverlayDesignTokens.effectsEnterInterpolator()
                                applyEdgeHingePivot(scaleTarget, placement.side, placement.width, placement.height)
                                scaleTarget.animate().cancel()
                                scaleTarget.animate()
                                    .setStartDelay(0L)
                                    .scaleX(1f)
                                    .scaleY(1f)
                                    .setDuration(OverlayDesignTokens.DOCK_EXPAND_MS)
                                    .setInterpolator(springInterp)
                                    .withEndAction {
                                        if (triggerDialog === existing && !triggerExiting) {
                                            scaleTarget.resetPivot()
                                        }
                                    }
                                    .start()
                                triggerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                                    duration = OverlayDesignTokens.DOCK_EXPAND_MS
                                    interpolator = springInterp
                                    var cancelled = false
                                    addUpdateListener { anim ->
                                        if (triggerDialog !== existing || !existing.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                                        val f = anim.animatedValue as Float
                                        val rawFrac = (anim.currentPlayTime.toFloat() / anim.duration.coerceAtLeast(1L)).coerceIn(0f, 1f)
                                        val alphaFrac = alphaInterp.getInterpolation(rawFrac)
                                        val lp = win.attributes
                                        configureEdgeToEdgeOverlay(lp)
                                        lp.x = (startX + (triggerAnimTargetX - startX) * f).roundToInt()
                                        lp.y = (startY + (triggerAnimTargetY - startY) * f).roundToInt()
                                        lp.alpha = (startAlpha + (1f - startAlpha) * alphaFrac).coerceIn(0f, 1f)
                                        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                                    }
                                    addListener(object : AnimatorListenerAdapter() {
                                        override fun onAnimationCancel(animation: Animator) {
                                            cancelled = true
                                        }
                                        override fun onAnimationEnd(animation: Animator) {
                                            if (!cancelled && triggerDialog === existing && !triggerExiting) {
                                                triggerEntranceCompleted = true
                                                scaleTarget.resetPivot()
                                            }
                                        }
                                    })
                                    start()
                                }
                            }
                        } else if (!triggerEntranceStarted) {
                            // Still warming up: keep WARMUP_HIDDEN_ALPHA and update target origin.
                            val lp = win.attributes
                            configureEdgeToEdgeOverlay(lp)
                            lp.x = placement.x + slideOffsetX
                            lp.y = placement.y
                            lp.width = placement.width
                            lp.height = placement.height
                            runCatching {
                                windowManager?.updateViewLayout(win.decorView, lp)
                                win.decorView.invalidateOutline()
                            }
                        } else if (!triggerEntranceCompleted) {
                            // Mid-entrance: redirect the running animation smoothly instead of cancelling/slamming alpha.
                            triggerAnimTargetX = placement.x
                            triggerAnimTargetY = placement.y
                            triggerAnimTargetW = placement.width
                            triggerAnimTargetH = placement.height
                            if (sizeChanged || themeChanged) {
                                val lp = win.attributes
                                configureEdgeToEdgeOverlay(lp)
                                lp.width = placement.width
                                lp.height = placement.height
                                runCatching {
                                    windowManager?.updateViewLayout(win.decorView, lp)
                                    win.decorView.invalidateOutline()
                                }
                            }
                        } else {
                            // Settled: commit size change ONCE immediately (never animate lp.width/height on PassBlur!),
                            // then smoothly spring-glide position + subtle GPU scale.
                            triggerAnimator?.cancel()
                            triggerAnimator = null
                            val startX = win.attributes.x
                            val startY = win.attributes.y
                            val startW = win.attributes.width.takeIf { it > 0 } ?: placement.width
                            val startH = win.attributes.height.takeIf { it > 0 } ?: placement.height
                            triggerAnimTargetX = placement.x
                            triggerAnimTargetY = placement.y
                            triggerAnimTargetW = placement.width
                            triggerAnimTargetH = placement.height
                            val needsResize = startW != placement.width || startH != placement.height
                            val needsMove = startX != placement.x || startY != placement.y
                            if (needsResize || needsMove) {
                                if (OverlayDesignTokens.isReducedMotion()) {
                                    val lp = win.attributes
                                    configureEdgeToEdgeOverlay(lp)
                                    lp.x = placement.x
                                    lp.y = placement.y
                                    lp.width = placement.width
                                    lp.height = placement.height
                                    lp.alpha = 1f
                                    runCatching {
                                        windowManager?.updateViewLayout(win.decorView, lp)
                                        win.decorView.invalidateOutline()
                                    }
                                } else {
                                    if (needsResize) {
                                        val lp = win.attributes
                                        configureEdgeToEdgeOverlay(lp)
                                        lp.width = placement.width
                                        lp.height = placement.height
                                        lp.alpha = 1f
                                        runCatching {
                                            windowManager?.updateViewLayout(win.decorView, lp)
                                            win.decorView.invalidateOutline()
                                        }
                                        val initScaleX = (startW.toFloat() / placement.width.coerceAtLeast(1)).coerceIn(0.82f, 1.18f)
                                        val initScaleY = (startH.toFloat() / placement.height.coerceAtLeast(1)).coerceIn(0.82f, 1.18f)
                                        applyEdgeHingePivot(scaleTarget, placement.side, placement.width, placement.height)
                                        scaleTarget.animate().cancel()
                                        scaleTarget.scaleX = initScaleX
                                        scaleTarget.scaleY = initScaleY
                                        scaleTarget.animate()
                                            .setStartDelay(0L)
                                            .scaleX(1f)
                                            .scaleY(1f)
                                            .setDuration(OverlayDesignTokens.DOCK_EXPAND_MS)
                                            .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                                            .withEndAction {
                                                if (triggerDialog === existing && !triggerExiting) {
                                                    scaleTarget.resetPivot()
                                                }
                                            }
                                            .start()
                                    }
                                    if (needsMove) {
                                        triggerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                                            duration = OverlayDesignTokens.DOCK_EXPAND_MS
                                            interpolator = OverlayDesignTokens.spatialSnappySpring()
                                            addUpdateListener { anim ->
                                                if (triggerDialog !== existing || !existing.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                                                val f = anim.animatedValue as Float
                                                val lp = win.attributes
                                                configureEdgeToEdgeOverlay(lp)
                                                lp.x = (startX + (triggerAnimTargetX - startX) * f).roundToInt()
                                                lp.y = (startY + (triggerAnimTargetY - startY) * f).roundToInt()
                                                lp.alpha = 1f
                                                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                                            }
                                            start()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    startTriggerLumaWatch(placement)
                    broadcastTriggerBounds(true, placement)
                }
                return
            }
        }

        hideTriggerButton(animate = false)
        triggerIsDark = isDark
        triggerExiting = false
        triggerCornerRadiusPx = visualSpec.cornerRadiusPx
        lastTriggerCount = count
        currentTriggerPlacement = placement
        triggerEntranceStarted = false
        triggerEntranceCompleted = false
        triggerAnimTargetX = placement.x
        triggerAnimTargetY = placement.y
        triggerAnimTargetW = placement.width
        triggerAnimTargetH = placement.height

        val dlg = dialogFactory(true, true)
        val root = FrameLayout(appContext).apply {
            clipChildren = false
            clipToPadding = false
            foreground = buildTriggerBorderDrawable(visualSpec.cornerRadiusPx, isDark)
            layoutParams = ViewGroup.LayoutParams(placement.width, placement.height)
        }

        val initialTint = if (isDark) BackdropContrastResolver.LIGHT_ICON_COLOR else BackdropContrastResolver.DARK_ICON_COLOR
        triggerCurrentTint = initialTint
        triggerIconUseLight = isDark
        val iconSize = visualSpec.iconSizePx
        val iconView = ImageView(appContext).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setImageBitmap(BuiltInRuleIcons.loadTriggerStashIcon(iconSize))
            colorFilter = PorterDuffColorFilter(initialTint, PorterDuff.Mode.SRC_IN)
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
        }
        val badgeView = TextView(appContext).apply {
            text = count.toString()
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            minWidth = dp(15)
            setPadding(dp(4), 0, dp(4), 0)
            applyGlassBadgeStyle(this, useLightForeground = isDark)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(15),
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = visualSpec.badgeInsetTopPx
                marginEnd = visualSpec.badgeInsetEndPx
            }
        }
        root.addView(iconView)
        root.addView(badgeView)

        root.setOnTouchListener { v, event ->
            val st = dlg.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) } ?: v
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.TICK)
                    if (!OverlayDesignTokens.isReducedMotion()) {
                        st.resetPivot()
                        st.animate().cancel()
                        st.animate()
                            .setStartDelay(0L)
                            .scaleX(0.91f)
                            .scaleY(0.91f)
                            .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                            .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                            .start()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!OverlayDesignTokens.isReducedMotion()) {
                        st.resetPivot()
                        st.animate().cancel()
                        st.animate()
                            .setStartDelay(0L)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                            .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                            .start()
                    }
                }
            }
            false
        }
        root.setOnClickListener { v ->
            if (triggerDialog !== dlg || triggerExiting) {
                return@setOnClickListener
            }
            v.isEnabled = false
            OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
            val rectSnapshot = lastTriggerRect ?: sidebarRect
            val sideSnapshot = currentTriggerSide
            val tapCallback = triggerOnTapOpen ?: onTapOpen
            hideTriggerButton(animate = true, exitDurationMs = 95L)
            tapCallback(sideSnapshot, rectSnapshot)
        }

        val slideOffsetX = if (placement.side == PortalSide.RIGHT) dp(18) else -dp(18)
        dlg.setContentView(root, ViewGroup.LayoutParams(placement.width, placement.height))
        dlg.window?.let { win ->
            win.setTitle("HyperHaloStashTrigger")
            HyperMaterialHelper.applyWindowGlassBlur(
                appContext,
                win,
                visualSpec.cornerRadiusPx,
                isDark,
                HyperMaterialHelper.GlassSurfaceStyle.DEFAULT
            )
            win.setLayout(placement.width, placement.height)
            win.attributes = win.attributes.apply {
                title = "HyperHaloStashTrigger"
                windowAnimations = 0
                configureEdgeToEdgeOverlay(this)
                width = placement.width
                height = placement.height
                gravity = Gravity.TOP or Gravity.START
                x = placement.x + slideOffsetX
                y = placement.y
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }

        triggerDialog = dlg
        triggerRoot = root
        triggerIconView = iconView
        triggerBadgeView = badgeView

        runCatching { dlg.show() }.onFailure { err ->
            DiagnosticLogger.w("TransferStation", "Failed to show trigger button: ${err.message}")
            hideTriggerButton(animate = false)
            return
        }

        HyperMaterialHelper.runWhenMaterialReady(dlg) {
            if (triggerDialog !== dlg || triggerExiting || !dlg.isShowing) return@runWhenMaterialReady
            val activePlacement = currentTriggerPlacement ?: placement
            val win = dlg.window ?: return@runWhenMaterialReady
            val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
            if (win.decorView !== scaleTarget) {
                win.decorView.scaleX = 1f
                win.decorView.scaleY = 1f
            }
            // Pin scale pivot to the screen edge to match Xiaomi HyperOS native sidebar zoom-in.
            applyEdgeHingePivot(scaleTarget, activePlacement.side, activePlacement.width, activePlacement.height)
            scaleTarget.scaleX = 0.78f
            scaleTarget.scaleY = 0.78f
            broadcastTriggerBounds(true, activePlacement)
            startTriggerLumaWatch(activePlacement)
            triggerAnimator?.cancel()
            val startX = win.attributes.x
            val startY = win.attributes.y
            triggerAnimTargetX = activePlacement.x
            triggerAnimTargetY = activePlacement.y
            triggerEntranceStarted = true
            triggerEntranceCompleted = false
            if (OverlayDesignTokens.isReducedMotion()) {
                scaleTarget.scaleX = 1f
                scaleTarget.scaleY = 1f
                val lp = win.attributes
                lp.x = triggerAnimTargetX
                lp.y = triggerAnimTargetY
                lp.alpha = 1f
                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                triggerEntranceCompleted = true
                scaleTarget.resetPivot()
            } else {
                val springInterp = OverlayDesignTokens.spatialSnappySpring()
                val alphaInterp = OverlayDesignTokens.effectsEnterInterpolator()
                scaleTarget.animate()
                    .setStartDelay(0L)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(OverlayDesignTokens.DOCK_EXPAND_MS)
                    .setInterpolator(springInterp)
                    .start()
                triggerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = OverlayDesignTokens.DOCK_EXPAND_MS
                    interpolator = springInterp
                    var cancelled = false
                    addUpdateListener { anim ->
                        if (triggerDialog !== dlg || !dlg.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                        val f = anim.animatedValue as Float
                        val rawFrac = (anim.currentPlayTime.toFloat() / anim.duration.coerceAtLeast(1L)).coerceIn(0f, 1f)
                        val alphaFrac = alphaInterp.getInterpolation(rawFrac)
                        val lp = win.attributes
                        lp.x = (startX + (triggerAnimTargetX - startX) * f).roundToInt()
                        lp.y = (startY + (triggerAnimTargetY - startY) * f).roundToInt()
                        lp.alpha = (HyperMaterialHelper.WARMUP_HIDDEN_ALPHA +
                            (1f - HyperMaterialHelper.WARMUP_HIDDEN_ALPHA) * alphaFrac).coerceIn(0f, 1f)
                        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (!cancelled && triggerDialog === dlg && !triggerExiting) {
                                triggerEntranceCompleted = true
                                scaleTarget.resetPivot()
                            }
                        }
                    })
                    start()
                }
            }
        }
    }

    private fun applyEdgeHingePivot(view: View, side: PortalSide, widthPx: Int, heightPx: Int, pivotYOverride: Float? = null) {
        val w = view.width.takeIf { it > 0 } ?: widthPx
        val h = view.height.takeIf { it > 0 } ?: heightPx
        view.pivotX = if (side == PortalSide.RIGHT) w.toFloat() else 0f
        view.pivotY = pivotYOverride ?: (h * 0.5f)
    }

    private fun playTriggerStashPulseRing(isDark: Boolean) {
        if (OverlayDesignTokens.isReducedMotion()) return
        val host = triggerRoot as? FrameLayout ?: return
        val hostW = host.width.takeIf { it > 0 } ?: currentTriggerPlacement?.width ?: dp(56)
        val hostH = host.height.takeIf { it > 0 } ?: currentTriggerPlacement?.height ?: dp(52)
        val radiusPx = triggerCornerRadiusPx.takeIf { it > 0f }
            ?: NativeSidebarGeometry.computeTriggerCornerRadiusPx(
                hostW,
                hostH,
                appContext.resources.displayMetrics.density
            )
        val ring = View(appContext).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(Color.TRANSPARENT)
                setStroke(
                    (1.35f * appContext.resources.displayMetrics.density).roundToInt().coerceAtLeast(1),
                    if (isDark) 0xB3FFFFFF.toInt() else 0x8014171F.toInt()
                )
            }
            scaleX = 0.72f
            scaleY = 0.72f
            alpha = 0.9f
            layoutParams = FrameLayout.LayoutParams(hostW, hostH, Gravity.CENTER)
        }
        host.addView(ring)
        ring.animate()
            .scaleX(1.12f)
            .scaleY(1.12f)
            .alpha(0f)
            .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
            .setInterpolator(OverlayDesignTokens.effectsEnterInterpolator())
            .withEndAction { host.removeView(ring) }
            .start()
    }

    private fun startTriggerLumaWatch(placement: NativeSidebarGeometry.TriggerPlacement) {
        val rect = Rect(
            placement.x,
            placement.y,
            placement.x + placement.width,
            placement.y + placement.height
        )
        LiveBackdropLumaClient.watch(
            context = appContext,
            watchId = LiveBackdropLumaClient.WATCH_STASH_TRIGGER,
            rect = rect,
            stopWindowTitle = "HyperHaloStashTrigger"
        ) { luma ->
            val iv = triggerIconView ?: return@watch
            val surface = HyperMaterialHelper.resolveSurfaceContrastMetrics(
                appContext,
                triggerIsDark,
                HyperMaterialHelper.GlassSurfaceStyle.DEFAULT
            )
            val useLight = BackdropContrastResolver.resolveSurfaceUseLightText(
                backdropLuma = luma,
                isDarkTheme = triggerIsDark,
                currentlyLightText = triggerIconUseLight,
                surface = surface
            )
            if (useLight == triggerIconUseLight) return@watch
            triggerIconUseLight = useLight
            triggerBadgeView?.let { applyGlassBadgeStyle(it, useLightForeground = useLight) }
            val targetColor = if (useLight) {
                BackdropContrastResolver.LIGHT_ICON_COLOR
            } else {
                BackdropContrastResolver.DARK_ICON_COLOR
            }
            val startColor = triggerCurrentTint
            triggerTintAnimator?.cancel()
            triggerTintAnimator = ValueAnimator.ofArgb(startColor, targetColor).apply {
                duration = OverlayDesignTokens.CONTRAST_FADE_MS
                interpolator = OverlayDesignTokens.effectsHoverInterpolator()
                addUpdateListener { anim ->
                    val c = anim.animatedValue as Int
                    triggerCurrentTint = c
                    iv.colorFilter = PorterDuffColorFilter(c, PorterDuff.Mode.SRC_IN)
                }
                start()
            }
        }
    }

    private fun clearTriggerRefsIfMatching(dlg: Dialog) {
        if (triggerDialog !== dlg) return
        triggerDialog = null
        triggerRoot = null
        triggerIconView = null
        triggerIconUseLight = null
        triggerBadgeView = null
        currentTriggerPlacement = null
        triggerExiting = false
        triggerEntranceStarted = false
        triggerEntranceCompleted = false
        triggerAnimTargetX = 0
        triggerAnimTargetY = 0
        triggerAnimTargetW = 0
        triggerAnimTargetH = 0
        triggerCornerRadiusPx = 0f
        triggerOnTapOpen = null
    }

    fun hideTriggerButton(animate: Boolean = true, exitDurationMs: Long = OverlayDesignTokens.DOCK_COLLAPSE_MS) {
        pendingTriggerShowRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingTriggerShowRunnable = null
        broadcastTriggerBounds(false)
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_STASH_TRIGGER)
        triggerTintAnimator?.cancel()
        triggerTintAnimator = null
        val dlg = triggerDialog
        if (dlg == null) {
            triggerAnimator?.cancel()
            triggerAnimator = null
            closingTriggerDialogs.toList().forEach { runCatching { it.dismiss() } }
            closingTriggerDialogs.clear()
            triggerExiting = false
            return
        }
        if (triggerExiting && animate) {
            // Already running an animated exit on this trigger window; let it finish smoothly.
            return
        }
        triggerAnimator?.cancel()
        triggerAnimator = null
        closingTriggerDialogs.filter { it !== dlg }.forEach {
            closingTriggerDialogs.remove(it)
            runCatching { it.dismiss() }
        }
        val root = triggerRoot
        val lastPlacement = currentTriggerPlacement
        val startAlpha = dlg.window?.attributes?.alpha ?: 1f
        if (!animate || OverlayDesignTokens.isReducedMotion() || !dlg.isShowing || startAlpha <= HyperMaterialHelper.WARMUP_HIDDEN_ALPHA * 2f) {
            root?.setOnClickListener(null)
            closingTriggerDialogs.remove(dlg)
            clearTriggerRefsIfMatching(dlg)
            runCatching { dlg.dismiss() }
            return
        }
        // Keep triggerDialog/refs alive during animated exit so a mid-hide showOrUpdateTriggerButton
        // can seamlessly cancel and spring back without blinking or recreating the window.
        triggerExiting = true
        root?.isEnabled = false
        closingTriggerDialogs.add(dlg)
        val win = dlg.window
        val scaleTarget = win?.let { HyperMaterialHelper.resolveScaleTargetView(it) } ?: root
        val startX = win?.attributes?.x ?: 0
        val outShift = if (currentTriggerSide == PortalSide.RIGHT) dp(18) else -dp(18)
        if (scaleTarget != null) {
            applyEdgeHingePivot(
                scaleTarget,
                currentTriggerSide,
                lastPlacement?.width ?: dp(56),
                lastPlacement?.height ?: dp(52)
            )
            scaleTarget.animate().cancel()
            scaleTarget.animate()
                .setStartDelay(0L)
                .scaleX(0.78f)
                .scaleY(0.78f)
                .setDuration(exitDurationMs)
                .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                .start()
        }
        triggerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = exitDurationMs
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
            var cancelled = false
            addUpdateListener { anim ->
                val w = dlg.window ?: return@addUpdateListener
                if (!dlg.isShowing || !w.decorView.isAttachedToWindow) return@addUpdateListener
                val f = (anim.animatedValue as Float).coerceIn(0f, 1f)
                val lp = w.attributes
                lp.x = (startX + outShift * f).roundToInt()
                lp.alpha = (startAlpha * (1f - f)).coerceIn(0f, 1f)
                runCatching { windowManager?.updateViewLayout(w.decorView, lp) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    closingTriggerDialogs.remove(dlg)
                    root?.setOnClickListener(null)
                    clearTriggerRefsIfMatching(dlg)
                    runCatching { dlg.dismiss() }
                }
            })
            start()
        }
    }

    // =========================================================================
    // 2. Secondary Soft-Glass Mixed Content Panel + Native Drag Convergence
    // =========================================================================

    fun showPanel(
        side: PortalSide,
        isDark: Boolean,
        anchorCenterY: Int,
        anchorRefH: Int,
        foregroundPackage: String,
        onPrepareBeforeNativeDrag: () -> Unit,
        onNativeDragStarted: (NativeDragSession) -> Unit,
        onNativeDragFinished: () -> Unit,
        onResolvePendingDockDrop: (NativeDragSession) -> Boolean,
        onEmptyDropRestore: () -> Unit,
        onRequestDismissAll: () -> Unit,
        onSelectionChanged: ((List<StashItem>) -> Unit)? = null
    ) {
        val currentItems = TransferStationStore.items()
        if (currentItems.isEmpty()) {
            onRequestDismissAll()
            return
        }
        dismissPanelImmediate()

        panelOpen = true
        nativeDragInFlight = false
        dropConsumedByDock = false
        panelSide = side
        panelIsDark = isDark
        activeDragForegroundPkg = foregroundPackage
        onPrepareBeforeDrag = onPrepareBeforeNativeDrag
        onNativeDragBegin = onNativeDragStarted
        onNativeDragComplete = onNativeDragFinished
        this.onResolvePendingDockDrop = onResolvePendingDockDrop
        this.onEmptyDropRestore = onEmptyDropRestore
        onPanelDismissAll = onRequestDismissAll
        this.onSelectionChanged = onSelectionChanged
        selectedIds.clear()

        val bounds = realScreenBounds()
        val screenW = bounds.width()
        val screenH = bounds.height()
        panelDockRefH = if (anchorRefH > 0) anchorRefH else (screenH * 0.50f).toInt()
        panelDockCenterY = if (anchorCenterY > 0) anchorCenterY else screenH / 2

        val maxPanelW = (screenW - dp(28)).coerceIn(dp(232), dp(308))

        val dlg = dialogFactory(true, false)
        val root = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = true
        }

        // Header
        val header = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val titleTv = TextView(appContext).apply {
            text = "中转站"
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.parseColor(if (isDark) "#FFFFFFFF" else "#F2111827"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val countTv = TextView(appContext).apply {
            text = formatHeaderCountLabel(currentItems.size, selectedCount = 0)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor(if (isDark) "#D9FFFFFF" else "#B8111827"))
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isDark) "#26FFFFFF" else "#14000000"))
                cornerRadius = dp(999).toFloat()
            }
        }
        header.addView(titleTv)
        header.addView(countTv)
        panelCountView = countTv

        val topDivider = makeHairlineDivider(isDark)

        // Clipped scrollable items container (8dp inset -> 22dp - 8dp = 14dp concentric row radius)
        val listLayout = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        panelListLayout = listLayout

        val scroll = ScrollView(appContext).apply {
            clipChildren = true
            clipToPadding = true
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BOUNDS
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(20))
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(listLayout)
        }
        panelScrollView = scroll

        val bottomDivider = makeHairlineDivider(isDark)

        // Footer ("全选" / "清空")
        val footer = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val selectAllBtn = makeFooterButton("全选", isDark, isDestructive = false) { v ->
            OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.TICK)
            val all = TransferStationStore.items()
            if (selectedIds.size == all.size && all.isNotEmpty()) {
                selectedIds.clear()
            } else {
                selectedIds.clear()
                all.forEach { selectedIds.add(it.id) }
            }
            refreshSelectionVisuals()
        }
        val spacer = View(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val clearBtn = makeFooterButton("清空", isDark, isDestructive = true) { v ->
            if (clearInProgress) return@makeFooterButton
            val all = TransferStationStore.items()
            val selectedSubset = selectedIds.filter { id -> all.any { it.id == id } }.toSet()
            if (selectedSubset.isNotEmpty() && selectedSubset.size < all.size) {
                // Batch-delete only the selected subset while keeping unselected items intact.
                disarmClearConfirm()
                OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                removeSelectedBatchAnimated(selectedSubset)
                return@makeFooterButton
            }
            if (!clearConfirmArmed) {
                // Two-tap inline confirmation protects collected items from accidental single-tap wipes.
                (v as? TextView)?.let { armClearConfirm(it) }
                return@makeFooterButton
            }
            disarmClearConfirm()
            v.isEnabled = false
            clearInProgress = true
            OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
            val rows = itemRowViews.values.toList()
            if (rows.isEmpty()) {
                TransferStationStore.clearAll(appContext)
                onPanelDismissAll?.invoke()
                return@makeFooterButton
            }
            val shiftDir = if (panelSide == PortalSide.RIGHT) 1f else -1f
            if (OverlayDesignTokens.isReducedMotion()) {
                TransferStationStore.clearAll(appContext)
                onPanelDismissAll?.invoke()
                return@makeFooterButton
            }
            val exitInterp = OverlayDesignTokens.effectsExitInterpolator()
            rows.forEach { rowView ->
                rowView.isEnabled = false
                rowView.setOnTouchListener(null)
                rowView.animate().cancel()
                rowView.animate()
                    .setStartDelay(0L)
                    .translationX(shiftDir * dp(64).toFloat())
                    .alpha(0f)
                    .setDuration(OverlayDesignTokens.CARD_EXIT_MS)
                    .setInterpolator(exitInterp)
                    .start()
            }
            pendingClearRunnable?.let { mainHandler.removeCallbacks(it) }
            val clearTask = Runnable {
                pendingClearRunnable = null
                TransferStationStore.clearAll(appContext)
                onPanelDismissAll?.invoke()
            }
            pendingClearRunnable = clearTask
            mainHandler.postDelayed(clearTask, OverlayDesignTokens.CARD_EXIT_MS)
        }
        panelSelectAllBtn = selectAllBtn
        panelClearBtn = clearBtn
        footer.addView(selectAllBtn)
        footer.addView(spacer)
        footer.addView(clearBtn)

        root.addView(header)
        root.addView(topDivider)
        root.addView(scroll)
        root.addView(bottomDivider)
        root.addView(footer)
        panelRoot = root

        populateItems(currentItems)
        prestageImagesAsync(currentItems)

        val safeMetrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val (panelW, panelH) = measurePanelSize(maxPanelW, screenH)
        val targetX = if (side == PortalSide.RIGHT) {
            screenW - dp(14) - panelW
        } else {
            dp(14)
        }
        val minTopY = safeMetrics.topInset + dp(8)
        val maxTopY = (screenH - safeMetrics.bottomInset - dp(8) - panelH).coerceAtLeast(minTopY)
        val targetY = (panelDockCenterY - panelH / 2).coerceIn(minTopY, maxTopY)
        panelTargetX = targetX
        panelTargetY = targetY
        panelTargetW = panelW
        panelTargetH = panelH
        val enterOffsetX = if (side == PortalSide.RIGHT) dp(18) else -dp(18)

        dlg.setContentView(root, ViewGroup.LayoutParams(panelW, panelH))
        dlg.window?.let { win ->
            HyperMaterialHelper.applyWindowGlassBlur(
                appContext,
                win,
                dp(OverlayDesignTokens.PANEL_RADIUS_DP).toFloat(),
                isDark,
                HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
            )
            win.setLayout(panelW, panelH)
            win.attributes = win.attributes.apply {
                title = "HyperHaloStashPanel"
                configureEdgeToEdgeOverlay(this)
                width = panelW
                height = panelH
                gravity = Gravity.TOP or Gravity.START
                x = targetX + enterOffsetX
                y = targetY
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        panelDialog = dlg
        root.translationX = 0f
        root.alpha = 1f

        runCatching { dlg.show() }.onFailure { err ->
            DiagnosticLogger.e("TransferStation", "Failed to show panel dialog", err)
            dismissPanelImmediate()
            return
        }

        // Attach ACTION_DRAG_ENDED listener on root so native cross-app drag lifecycle is tracked safely.
        // Always return false for ACTION_DROP so the hidden panel never swallows drops meant for other windows.
        root.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENDED -> {
                    handleNativeDragEnded(event.result)
                    true
                }
                else -> false
            }
        }

        HyperMaterialHelper.runWhenMaterialReady(dlg) {
            if (panelDialog !== dlg || !dlg.isShowing || !panelOpen) return@runWhenMaterialReady
            val win = dlg.window ?: return@runWhenMaterialReady
            val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
            if (win.decorView !== scaleTarget) {
                win.decorView.scaleX = 1f
                win.decorView.scaleY = 1f
            }
            val pivotYVal = (panelDockCenterY - targetY).toFloat()
                .coerceIn(dp(24).toFloat(), (panelH - dp(24)).coerceAtLeast(dp(24)).toFloat())
            applyEdgeHingePivot(scaleTarget, side, panelW, panelH, pivotYOverride = pivotYVal)
            scaleTarget.scaleX = 0.88f
            scaleTarget.scaleY = 0.88f
            scaleTarget.animate().cancel()
            if (OverlayDesignTokens.isReducedMotion()) {
                scaleTarget.scaleX = 1f
                scaleTarget.scaleY = 1f
                val lp = win.attributes
                lp.x = targetX
                lp.alpha = 1f
                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
            } else {
                val panelSpring = OverlayDesignTokens.spatialStandardSpring()
                val alphaInterp = OverlayDesignTokens.effectsEnterInterpolator()
                scaleTarget.animate()
                    .setStartDelay(0L)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(OverlayDesignTokens.PANEL_ENTER_MS)
                    .setInterpolator(panelSpring)
                    .withEndAction {
                        if (panelDialog === dlg) {
                            scaleTarget.resetPivot()
                        }
                    }
                    .start()

                panelWindowAnimator?.cancel()
                val startX = win.attributes.x
                panelWindowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = OverlayDesignTokens.PANEL_ENTER_MS
                    interpolator = panelSpring
                    addUpdateListener { anim ->
                        if (panelDialog !== dlg || !dlg.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                        val f = anim.animatedValue as Float
                        val rawFrac = (anim.currentPlayTime.toFloat() / anim.duration.coerceAtLeast(1L)).coerceIn(0f, 1f)
                        val alphaFrac = alphaInterp.getInterpolation(rawFrac)
                        val lp = win.attributes
                        lp.x = (startX + (targetX - startX) * f).roundToInt()
                        lp.alpha = (HyperMaterialHelper.WARMUP_HIDDEN_ALPHA +
                            (1f - HyperMaterialHelper.WARMUP_HIDDEN_ALPHA) * alphaFrac).coerceIn(0f, 1f)
                        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                    }
                    start()
                }
            }
        }
    }

    fun markDropConsumedByDock() {
        dropConsumedByDock = true
    }

    fun syncItemsChanged(items: List<StashItem>) {
        if (!panelOpen || nativeDragInFlight) return
        if (items.isEmpty()) {
            onPanelDismissAll?.invoke()
            return
        }
        val validIds = items.map { it.id }.toSet()
        selectedIds.retainAll(validIds)
        updateHeaderCountBadge(items.size, selectedIds.size)
        val list = panelListLayout
        if (list != null) {
            val oldTopById = HashMap<Long, Int>(itemRowViews.size)
            for ((id, v) in itemRowViews) {
                if (v.parent === list && v.height > 0) {
                    oldTopById[id] = v.top
                }
            }
            val iterator = itemRowViews.entries.iterator()
            while (iterator.hasNext()) {
                val (id, view) = iterator.next()
                if (id !in validIds && id !in pendingRemovingIds) {
                    view.animate().cancel()
                    list.removeView(view)
                    iterator.remove()
                    itemRowCheckViews.remove(id)
                    itemRowColorAnims.remove(id)?.cancel()
                    itemRowSignatures.remove(id)
                }
            }
            val newlyAddedViews = mutableListOf<View>()
            items.forEachIndexed { idx, item ->
                if (item.id in pendingRemovingIds) return@forEachIndexed
                val desiredBottom = if (idx == items.lastIndex) 0 else dp(8)
                val sig = buildRowContentSignature(item)
                val existing = itemRowViews[item.id]
                if (existing != null && itemRowSignatures[item.id] == sig) {
                    val curIdx = list.indexOfChild(existing)
                    if (curIdx != idx) {
                        list.removeView(existing)
                        val lp = (existing.layoutParams as? LinearLayout.LayoutParams)
                            ?: LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            )
                        lp.bottomMargin = desiredBottom
                        list.addView(existing, idx.coerceAtMost(list.childCount), lp)
                    } else {
                        val lp = existing.layoutParams as? LinearLayout.LayoutParams
                        if (lp != null && lp.bottomMargin != desiredBottom) {
                            lp.bottomMargin = desiredBottom
                            existing.layoutParams = lp
                        }
                    }
                } else {
                    if (existing != null) {
                        existing.animate().cancel()
                        list.removeView(existing)
                    }
                    val row = buildItemRow(item)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = desiredBottom
                    }
                    list.addView(row, idx.coerceAtMost(list.childCount), lp)
                    itemRowViews[item.id] = row
                    itemRowSignatures[item.id] = sig
                    newlyAddedViews += row
                }
            }
            // FLIP spring reflow for surviving rows + spring bloom for newly inserted rows
            val survivingViews = itemRowViews.entries.filter { (id, v) ->
                id in oldTopById && v !in newlyAddedViews
            }
            if ((survivingViews.isNotEmpty() || newlyAddedViews.isNotEmpty()) && !OverlayDesignTokens.isReducedMotion()) {
                val vto = list.viewTreeObserver
                if (vto.isAlive) {
                    vto.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            if (list.viewTreeObserver.isAlive) {
                                list.viewTreeObserver.removeOnPreDrawListener(this)
                            }
                            val reflowInterp = OverlayDesignTokens.spatialStandardSpring()
                            for ((id, v) in survivingViews) {
                                val oldTop = oldTopById[id] ?: continue
                                val dy = oldTop - v.top
                                if (abs(dy) > 1) {
                                    v.translationY += dy.toFloat()
                                    v.animate()
                                        .setStartDelay(0L)
                                        .translationY(0f)
                                        .setDuration(OverlayDesignTokens.REFLOW_MS)
                                        .setInterpolator(reflowInterp)
                                        .start()
                                }
                            }
                            val addInterp = OverlayDesignTokens.spatialSnappySpring()
                            for (v in newlyAddedViews) {
                                v.alpha = 0f
                                v.scaleX = 0.94f
                                v.scaleY = 0.94f
                                v.animate()
                                    .setStartDelay(0L)
                                    .alpha(1f)
                                    .scaleX(1f)
                                    .scaleY(1f)
                                    .setDuration(OverlayDesignTokens.REFLOW_MS)
                                    .setInterpolator(addInterp)
                                    .start()
                            }
                            return true
                        }
                    })
                }
            }
            refreshSelectionVisuals()
        } else {
            populateItems(items)
        }
        schedulePrestageImagesDebounced(items)
        relayoutOpenPanel(animate = true)
    }

    private fun schedulePrestageImagesDebounced(items: List<StashItem>) {
        pendingPrestageRunnable?.let { mainHandler.removeCallbacks(it) }
        val snapshot = items.toList()
        val task = Runnable {
            pendingPrestageRunnable = null
            if (panelOpen && !nativeDragInFlight) {
                prestageImagesAsync(snapshot)
            }
        }
        pendingPrestageRunnable = task
        mainHandler.postDelayed(task, 250L)
    }

    fun animatePanelOut(durationMs: Long = OverlayDesignTokens.PANEL_EXIT_MS, onEnd: (() -> Unit)? = null) {
        if (!panelOpen) {
            onEnd?.invoke()
            return
        }
        if (nativeDragInFlight) {
            // Keep invisible drag host alive until ACTION_DRAG_ENDED arrives.
            onEnd?.invoke()
            return
        }
        panelOpen = false
        panelWindowAnimator?.cancel()
        panelWindowAnimator = null
        pendingPanelGlassBlurRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPanelGlassBlurRunnable = null
        pendingPrestageRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPrestageRunnable = null
        val dlg = panelDialog
        val win = dlg?.window
        if (dlg == null || win == null || !dlg.isShowing || OverlayDesignTokens.isReducedMotion()) {
            dismissPanelImmediate()
            onEnd?.invoke()
            return
        }
        val shift = if (panelSide == PortalSide.RIGHT) dp(18) else -dp(18)
        closingPanelDialogs.add(dlg)
        val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
        val exitInterp = OverlayDesignTokens.effectsExitInterpolator()
        val pivotYVal = (panelDockCenterY - panelTargetY).toFloat()
            .coerceIn(dp(24).toFloat(), (panelTargetH - dp(24)).coerceAtLeast(dp(24)).toFloat())
        applyEdgeHingePivot(scaleTarget, panelSide, panelTargetW, panelTargetH, pivotYOverride = pivotYVal)
        scaleTarget.animate().cancel()
        scaleTarget.animate()
            .setStartDelay(0L)
            .scaleX(0.88f)
            .scaleY(0.88f)
            .setDuration(durationMs)
            .setInterpolator(exitInterp)
            .start()
        val startX = win.attributes.x
        val startAlpha = win.attributes.alpha
        panelWindowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = exitInterp
            var cancelled = false
            addUpdateListener { anim ->
                if (!dlg.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                val f = anim.animatedFraction
                val lp = win.attributes
                lp.x = (startX + shift * f).roundToInt()
                lp.alpha = (startAlpha * (1f - f)).coerceIn(0f, 1f)
                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    closingPanelDialogs.remove(dlg)
                    if (cancelled) return
                    if (!panelOpen) {
                        dismissPanelImmediate()
                        onEnd?.invoke()
                    } else {
                        runCatching { dlg.dismiss() }
                    }
                }
            })
            start()
        }
    }

    fun dismissPanelImmediate() {
        cancelNativeDragWatchdog()
        disarmClearConfirm()
        releaseActiveDragPinnedPaths()
        pendingClearRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClearRunnable = null
        pendingPrestageRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPrestageRunnable = null
        pendingPanelGlassBlurRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPanelGlassBlurRunnable = null
        clearInProgress = false
        dismissLiveGlassDragCard()
        panelOpen = false
        nativeDragInFlight = false
        dropConsumedByDock = false
        activeDragSession = null
        if (activeDragLeaseTokens.isNotEmpty()) {
            HyperFreeformLauncher.releaseTempMediaLeases(
                appContext,
                activeDragLeaseTokens,
                extendTtlMs = TempMediaLeaseManager.CANCELED_DROP_TTL_MS
            )
            activeDragLeaseTokens = emptyList()
        }
        onPanelDismissAll = null
        onPrepareBeforeDrag = null
        onNativeDragBegin = null
        onNativeDragComplete = null
        this.onResolvePendingDockDrop = null
        this.onEmptyDropRestore = null
        this.onSelectionChanged = null
        panelRoot?.animate()?.cancel()
        itemRowViews.values.forEach { it.animate().cancel() }
        panelWindowAnimator?.cancel()
        panelWindowAnimator = null
        closingPanelDialogs.toList().forEach { runCatching { it.dismiss() } }
        closingPanelDialogs.clear()
        panelDialog?.let { runCatching { it.dismiss() } }
        panelDialog = null
        panelRoot = null
        panelCountView = null
        panelListLayout = null
        panelSelectAllBtn = null
        panelClearBtn = null
        panelScrollView = null
        selectedIds.clear()
        pendingRemovingIds.clear()
        itemRowViews.clear()
        itemRowCheckViews.clear()
        itemRowColorAnims.values.forEach { it.cancel() }
        itemRowColorAnims.clear()
        itemRowRemoveAnims.values.forEach { it.cancel() }
        itemRowRemoveAnims.clear()
        itemRowSignatures.clear()
    }

    private fun populateItems(items: List<StashItem>) {
        val list = panelListLayout ?: return
        list.removeAllViews()
        itemRowViews.clear()
        itemRowCheckViews.clear()
        itemRowColorAnims.values.forEach { it.cancel() }
        itemRowColorAnims.clear()
        pendingRemovingIds.clear()
        itemRowRemoveAnims.values.forEach { it.cancel() }
        itemRowRemoveAnims.clear()
        itemRowSignatures.clear()
        items.forEachIndexed { idx, item ->
            val row = buildItemRow(item)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = if (idx == items.lastIndex) 0 else dp(8)
            }
            list.addView(row, lp)
            itemRowViews[item.id] = row
            itemRowSignatures[item.id] = buildRowContentSignature(item)
        }
        refreshSelectionVisuals()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildItemRow(item: StashItem): View {
        val isImageRow = item.kind == StashItemKind.IMAGE && !item.imagePath.isNullOrBlank()
        // Double-concentric geometry: 22dp panel - 8dp list pad = 14dp row; 14dp row - 6dp image pad = 8dp thumb.
        val row = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (isImageRow) {
                setPadding(dp(6), dp(6), dp(4), dp(6))
            } else {
                setPadding(dp(12), dp(10), dp(4), dp(10))
            }
        }

        if (isImageRow) {
            val thumbView = ImageView(appContext).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor(if (panelIsDark) "#26FFFFFF" else "#14000000"))
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, dp(OverlayDesignTokens.THUMB_RADIUS_DP).toFloat())
                    }
                }
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                    marginEnd = dp(10)
                }
            }
            loadThumbnailAsync(item.imagePath!!, unifiedThumbPx(), thumbView)
            row.addView(thumbView)

            val labelCol = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(appContext).apply {
                text = when (item.payloadType) {
                    com.hyperhalo.core.PayloadType.GIF -> "GIF 动图"
                    com.hyperhalo.core.PayloadType.LIVE_PHOTO -> "实况图"
                    else -> "图片"
                }
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(if (panelIsDark) OverlayDesignTokens.DARK_PRIMARY_INK else OverlayDesignTokens.LIGHT_PRIMARY_INK)
                maxLines = 1
            }
            val captionText = item.text.trim().replace('\n', ' ')
            val sub = TextView(appContext).apply {
                text = if (captionText.isNotBlank()) captionText else item.mimeType.substringAfter('/').uppercase()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(if (panelIsDark) OverlayDesignTokens.DARK_SECONDARY_INK else OverlayDesignTokens.LIGHT_SECONDARY_INK)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            labelCol.addView(title)
            labelCol.addView(sub)
            row.addView(labelCol)
        } else {
            val tv = TextView(appContext).apply {
                text = item.text
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setLineSpacing(0f, 1.18f)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(if (panelIsDark) OverlayDesignTokens.DARK_PRIMARY_INK else OverlayDesignTokens.LIGHT_PRIMARY_INK)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(tv)
        }

        // Apple-style circular multi-select checkmark indicator (springs in cleanly with zero layout shift)
        val checkBadge = SelectionCheckView(appContext, isDark = panelIsDark).apply {
            alpha = 0f
            scaleX = 0.45f
            scaleY = 0.45f
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                marginStart = dp(4)
            }
        }
        itemRowCheckViews[item.id] = checkBadge
        row.addView(checkBadge)

        // Single-item vector delete button with generous 36x36dp hit target and optical centering
        val deleteBtn = FrameLayout(appContext).apply {
            isClickable = true
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            addView(
                OverlayDesignTokens.CloseGlyphView(
                    context = appContext,
                    initialColor = Color.parseColor(if (panelIsDark) "#A6FFFFFF" else "#8C14171F"),
                    strokeDp = 1.6f,
                    insetFraction = 0.24f
                ),
                FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER)
            )
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        v.animate()
                            .setStartDelay(0L)
                            .scaleX(0.86f)
                            .scaleY(0.86f)
                            .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                            .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                            .start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().cancel()
                        v.animate()
                            .setStartDelay(0L)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                            .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                            .start()
                    }
                }
                false
            }
            setOnClickListener { v ->
                if (clearInProgress || item.id in pendingRemovingIds) return@setOnClickListener
                v.isEnabled = false
                OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.TICK)
                val slideDir = if (panelSide == PortalSide.RIGHT) 1f else -1f
                removeSingleItemAnimated(item.id, row, slideDir)
            }
        }
        row.addView(deleteBtn)

        // Gesture handling:
        // - Tap toggles selection.
        // - Pull INWARD (away from screen edge) or brief hold (220ms) converges & starts native drag.
        // - Swipe OUTWARD (toward screen edge) tracks 1:1 with rubberband resistance & threshold haptic to delete.
        val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop.toFloat().coerceAtLeast(dp(8).toFloat())
        val outwardSign = if (panelSide == PortalSide.RIGHT) 1f else -1f
        var downX = 0f
        var downY = 0f
        var downRawX = 0f
        var downRawY = 0f
        var scrolling = false
        var swipingToDelete = false
        var swipeDeleteArmed = false
        var longPressTriggered = false
        var velocityTracker: VelocityTracker? = null
        val longPressRunnable = Runnable {
            if (!panelOpen || clearInProgress || nativeDragInFlight || scrolling || swipingToDelete || longPressTriggered || !row.isAttachedToWindow) {
                return@Runnable
            }
            longPressTriggered = true
            velocityTracker?.recycle()
            velocityTracker = null
            OverlayDesignTokens.performHaptic(row, OverlayDesignTokens.HapticTier.LIFT, force = true)
            beginConvergeAndNativeDrag(item, row, downRawX, downRawY)
        }
        val resetSwipeVisuals: (Float) -> Unit = { releaseVelocityPxPerSec ->
            val snapMs = OverlayDesignTokens.computeVelocityAdjustedDurationMs(
                baseDurationMs = OverlayDesignTokens.REFLOW_MS,
                velocityPxPerSec = releaseVelocityPxPerSec,
                minDurationMs = 145L
            )
            deleteBtn.animate().cancel()
            deleteBtn.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                .setInterpolator(OverlayDesignTokens.spatialCriticallyDampedSpring())
                .start()
            val targetScale = if (item.id in selectedIds) 1.015f else 1f
            row.animate().cancel()
            if (OverlayDesignTokens.isReducedMotion()) {
                row.translationX = 0f
                row.alpha = 1f
                row.scaleX = targetScale
                row.scaleY = targetScale
            } else {
                row.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .setDuration(snapMs)
                    .setInterpolator(OverlayDesignTokens.spatialCriticallyDampedSpring())
                    .start()
            }
        }

        row.setOnTouchListener { v, event ->
            if (clearInProgress || nativeDragInFlight || item.id in pendingRemovingIds) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    scrolling = false
                    swipingToDelete = false
                    swipeDeleteArmed = false
                    longPressTriggered = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    if (!OverlayDesignTokens.isReducedMotion()) {
                        v.animate().cancel()
                        v.animate()
                            .scaleX(0.965f)
                            .scaleY(0.965f)
                            .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                            .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                            .start()
                    }
                    mainHandler.postDelayed(longPressRunnable, 220L)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (longPressTriggered) return@setOnTouchListener true
                    velocityTracker?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val outwardDx = dx * outwardSign
                    if (swipingToDelete) {
                        val rowW = v.width.takeIf { it > 0 }?.toFloat() ?: dp(240).toFloat()
                        val thresholdPx = (rowW * 0.34f).coerceIn(dp(64).toFloat(), dp(104).toFloat())
                        val clampedOutward = outwardDx.coerceAtLeast(0f)
                        val displayOffset = computeSwipeDeleteDisplayOffset(clampedOutward, rowW, thresholdPx)
                        v.translationX = outwardSign * displayOffset
                        val progress = (clampedOutward / thresholdPx).coerceIn(0f, 1.35f)
                        v.alpha = (1f - 0.28f * progress).coerceIn(0.62f, 1f)
                        val nowArmed = clampedOutward >= thresholdPx
                        if (nowArmed && !swipeDeleteArmed) {
                            swipeDeleteArmed = true
                            OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.TICK)
                            if (!OverlayDesignTokens.isReducedMotion()) {
                                deleteBtn.animate().cancel()
                                deleteBtn.animate()
                                    .scaleX(1.20f)
                                    .scaleY(1.20f)
                                    .setDuration(OverlayDesignTokens.HOVER_MS)
                                    .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                                    .start()
                            }
                        } else if (!nowArmed && swipeDeleteArmed && clampedOutward < thresholdPx * 0.85f) {
                            swipeDeleteArmed = false
                            OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.TICK)
                            if (!OverlayDesignTokens.isReducedMotion()) {
                                deleteBtn.animate().cancel()
                                deleteBtn.animate()
                                    .scaleX(1f)
                                    .scaleY(1f)
                                    .setDuration(OverlayDesignTokens.HOVER_MS)
                                    .setInterpolator(OverlayDesignTokens.spatialCriticallyDampedSpring())
                                    .start()
                            }
                        }
                        return@setOnTouchListener true
                    }
                    if (!scrolling) {
                        if (outwardDx < -touchSlop && abs(dx) > abs(dy) * 1.2f) {
                            mainHandler.removeCallbacks(longPressRunnable)
                            longPressTriggered = true
                            velocityTracker?.recycle()
                            velocityTracker = null
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                            OverlayDesignTokens.performHaptic(row, OverlayDesignTokens.HapticTier.LIFT, force = true)
                            beginConvergeAndNativeDrag(item, row, event.rawX, event.rawY)
                            return@setOnTouchListener true
                        } else if (outwardDx > touchSlop && abs(dx) > abs(dy) * 1.25f) {
                            mainHandler.removeCallbacks(longPressRunnable)
                            swipingToDelete = true
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                            v.animate().cancel()
                            v.scaleX = 1f
                            v.scaleY = 1f
                            return@setOnTouchListener true
                        } else if (abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.15f) {
                            mainHandler.removeCallbacks(longPressRunnable)
                            scrolling = true
                            velocityTracker?.recycle()
                            velocityTracker = null
                            val targetScale = if (item.id in selectedIds) 1.015f else 1f
                            v.animate().cancel()
                            v.animate()
                                .scaleX(targetScale)
                                .scaleY(targetScale)
                                .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                                .setInterpolator(OverlayDesignTokens.spatialCriticallyDampedSpring())
                                .start()
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                            return@setOnTouchListener false
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    val vt = velocityTracker
                    velocityTracker = null
                    if (longPressTriggered) {
                        vt?.recycle()
                        return@setOnTouchListener true
                    }
                    if (swipingToDelete) {
                        swipingToDelete = false
                        var outwardVel = 0f
                        if (vt != null) {
                            vt.addMovement(event)
                            vt.computeCurrentVelocity(1000)
                            outwardVel = vt.xVelocity * outwardSign
                            vt.recycle()
                        }
                        val outwardDx = (event.rawX - downRawX) * outwardSign
                        val rowW = v.width.takeIf { it > 0 }?.toFloat() ?: dp(240).toFloat()
                        val thresholdPx = (rowW * 0.34f).coerceIn(dp(64).toFloat(), dp(104).toFloat())
                        if (shouldCommitSwipeDelete(outwardDx, outwardVel, thresholdPx)) {
                            OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                            removeSingleItemAnimated(item.id, row, outwardSign)
                        } else {
                            resetSwipeVisuals(outwardVel)
                        }
                        return@setOnTouchListener true
                    }
                    vt?.recycle()
                    if (!scrolling) {
                        // Tap: toggle selection
                        OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.TICK)
                        val prevSelected = item.id in selectedIds
                        if (!selectedIds.add(item.id)) {
                            selectedIds.remove(item.id)
                        }
                        if (prevSelected == (item.id in selectedIds)) {
                            val targetScale = if (item.id in selectedIds) 1.015f else 1f
                            v.animate().cancel()
                            v.animate()
                                .scaleX(targetScale)
                                .scaleY(targetScale)
                                .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                                .setInterpolator(OverlayDesignTokens.spatialCriticallyDampedSpring())
                                .start()
                        }
                        refreshSelectionVisuals()
                    } else {
                        val targetScale = if (item.id in selectedIds) 1.015f else 1f
                        v.animate().cancel()
                        v.animate()
                            .scaleX(targetScale)
                            .scaleY(targetScale)
                            .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                            .setInterpolator(OverlayDesignTokens.spatialCriticallyDampedSpring())
                            .start()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    velocityTracker?.recycle()
                    velocityTracker = null
                    if (swipingToDelete) {
                        swipingToDelete = false
                        swipeDeleteArmed = false
                        resetSwipeVisuals(0f)
                    } else {
                        val targetScale = if (item.id in selectedIds) 1.015f else 1f
                        v.animate().cancel()
                        v.animate()
                            .scaleX(targetScale)
                            .scaleY(targetScale)
                            .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                            .setInterpolator(OverlayDesignTokens.spatialCriticallyDampedSpring())
                            .start()
                    }
                    true
                }

                else -> false
            }
        }

        return row
    }

    private fun removeSingleItemAnimated(itemId: Long, row: View, swipeDir: Float = 1f) {
        if (!pendingRemovingIds.add(itemId)) return
        row.isEnabled = false
        row.setOnTouchListener(null)
        row.animate().cancel()
        selectedIds.remove(itemId)

        val commitRemoval = {
            pendingRemovingIds.remove(itemId)
            TransferStationStore.removeByIds(appContext, setOf(itemId))
        }
        if (OverlayDesignTokens.isReducedMotion() || row.parent == null) {
            commitRemoval()
            return
        }
        // GPU-composited slide + fade + subtle scaleY; starts smoothly from current swipe translationX/alpha.
        itemRowRemoveAnims.remove(itemId)?.cancel()
        val startTransX = row.translationX
        val startAlpha = row.alpha.coerceIn(0.05f, 1f)
        val minEndX = swipeDir * max(dp(96).toFloat(), abs(startTransX) + dp(56).toFloat())
        itemRowRemoveAnims[itemId] = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 110L
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
            addUpdateListener { anim ->
                val f = (anim.animatedValue as Float).coerceIn(0f, 1f)
                row.translationX = startTransX + (minEndX - startTransX) * f
                row.alpha = (startAlpha * (1f - f)).coerceIn(0f, 1f)
                row.scaleY = 1f - 0.08f * f
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                    if (itemRowRemoveAnims[itemId] === animation) {
                        itemRowRemoveAnims.remove(itemId)
                    }
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (itemRowRemoveAnims[itemId] === animation) {
                        itemRowRemoveAnims.remove(itemId)
                    }
                    if (!cancelled) {
                        commitRemoval()
                    }
                }
            })
            start()
        }
    }

    private fun armClearConfirm(btn: TextView) {
        clearConfirmArmed = true
        OverlayDesignTokens.performHaptic(btn, OverlayDesignTokens.HapticTier.TICK)
        btn.text = "确认清空?"
        if (!OverlayDesignTokens.isReducedMotion()) {
            btn.animate().cancel()
            btn.scaleX = 1.09f
            btn.scaleY = 1.09f
            btn.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                .start()
        }
        clearConfirmRevertRunnable?.let { mainHandler.removeCallbacks(it) }
        val revertTask = Runnable {
            clearConfirmRevertRunnable = null
            if (clearConfirmArmed && panelOpen && !clearInProgress) {
                clearConfirmArmed = false
                updateClearButtonLabel(TransferStationStore.count(), selectedIds.size)
            }
        }
        clearConfirmRevertRunnable = revertTask
        mainHandler.postDelayed(revertTask, 2_500L)
    }

    private fun disarmClearConfirm() {
        clearConfirmArmed = false
        clearConfirmRevertRunnable?.let { mainHandler.removeCallbacks(it) }
        clearConfirmRevertRunnable = null
    }

    private fun removeSelectedBatchAnimated(idsToRemove: Set<Long>) {
        if (idsToRemove.isEmpty()) return
        val targets = idsToRemove.mapNotNull { id ->
            if (!pendingRemovingIds.add(id)) return@mapNotNull null
            id to itemRowViews[id]
        }
        if (targets.isEmpty()) return
        selectedIds.removeAll(idsToRemove)
        val commitBatch = {
            idsToRemove.forEach { pendingRemovingIds.remove(it) }
            TransferStationStore.removeByIds(appContext, idsToRemove)
        }
        if (OverlayDesignTokens.isReducedMotion()) {
            commitBatch()
            return
        }
        val shiftDir = if (panelSide == PortalSide.RIGHT) 1f else -1f
        val slideShift = shiftDir * dp(96).toFloat()
        val exitInterp = OverlayDesignTokens.effectsExitInterpolator()
        var animatedAny = false
        targets.forEach { (id, row) ->
            if (row == null || row.parent == null) return@forEach
            animatedAny = true
            row.isEnabled = false
            row.setOnTouchListener(null)
            row.animate().cancel()
            itemRowRemoveAnims.remove(id)?.cancel()
            row.animate()
                .translationX(slideShift)
                .alpha(0f)
                .scaleY(0.92f)
                .setDuration(OverlayDesignTokens.CARD_EXIT_MS)
                .setInterpolator(exitInterp)
                .start()
        }
        if (!animatedAny) {
            commitBatch()
            return
        }
        pendingClearRunnable?.let { mainHandler.removeCallbacks(it) }
        val batchTask = Runnable {
            pendingClearRunnable = null
            commitBatch()
        }
        pendingClearRunnable = batchTask
        mainHandler.postDelayed(batchTask, OverlayDesignTokens.CARD_EXIT_MS)
    }

    private fun updateHeaderCountBadge(total: Int, selectedCount: Int) {
        panelCountView?.let { tv ->
            val nextText = formatHeaderCountLabel(total, selectedCount)
            if (tv.text?.toString() != nextText) {
                tv.text = nextText
                if (!OverlayDesignTokens.isReducedMotion()) {
                    tv.animate().cancel()
                    tv.scaleX = 1.16f
                    tv.scaleY = 1.16f
                    tv.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                        .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                        .start()
                }
            }
        }
    }

    private fun updateClearButtonLabel(total: Int, selectedCount: Int) {
        val btn = panelClearBtn ?: return
        val nextLabel = when {
            selectedCount in 1 until total -> "删除 ($selectedCount)"
            clearConfirmArmed -> "确认清空?"
            else -> "清空"
        }
        if (btn.text?.toString() != nextLabel) {
            btn.text = nextLabel
            if (!OverlayDesignTokens.isReducedMotion()) {
                btn.animate().cancel()
                btn.scaleX = 1.07f
                btn.scaleY = 1.07f
                btn.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                    .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                    .start()
            }
        }
    }

    private fun refreshSelectionVisuals() {
        val total = TransferStationStore.count()
        disarmClearConfirm()
        updateHeaderCountBadge(total, selectedIds.size)
        updateClearButtonLabel(total, selectedIds.size)
        panelSelectAllBtn?.let { btn ->
            val nextLabel = if (total > 0 && selectedIds.size == total) "取消全选" else "全选"
            if (btn.text?.toString() != nextLabel) {
                btn.text = nextLabel
                if (!OverlayDesignTokens.isReducedMotion()) {
                    btn.animate().cancel()
                    btn.scaleX = 1.08f
                    btn.scaleY = 1.08f
                    btn.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                        .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                        .start()
                }
            }
        }

        for ((id, view) in itemRowViews) {
            val selected = id in selectedIds
            val prevSelected = view.tag as? Boolean
            if (prevSelected == selected) continue
            view.tag = selected
            applyItemCardStyle(id, view, selected, animate = prevSelected != null)
            itemRowCheckViews[id]?.let { badge ->
                badge.animate().cancel()
                if (prevSelected == null) {
                    badge.alpha = if (selected) 1f else 0f
                    badge.scaleX = if (selected) 1f else 0.78f
                    badge.scaleY = if (selected) 1f else 0.78f
                } else if (selected) {
                    badge.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                        .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                        .start()
                } else {
                    badge.animate()
                        .alpha(0f)
                        .scaleX(0.78f)
                        .scaleY(0.78f)
                        .setDuration(OverlayDesignTokens.CARD_EXIT_MS)
                        .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                        .start()
                }
            }
            view.animate().cancel()
            val targetScale = if (selected) 1.015f else 1f
            if (prevSelected == null) {
                view.scaleX = targetScale
                view.scaleY = targetScale
            } else {
                view.animate()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .setDuration(OverlayDesignTokens.CHIP_TOGGLE_MS)
                    .setInterpolator(
                        if (selected) OverlayDesignTokens.spatialSnappySpring()
                        else OverlayDesignTokens.spatialCriticallyDampedSpring()
                    )
                    .start()
            }
        }
        onSelectionChanged?.invoke(currentTargetItems())
    }

    private fun applyItemCardStyle(id: Long, view: View, selected: Boolean, animate: Boolean) {
        val density = appContext.resources.displayMetrics.density
        val strokePx = (0.75f * density).roundToInt().coerceAtLeast(1)
        val selFill = Color.parseColor(if (panelIsDark) "#45FFFFFF" else "#EBFFFFFF")
        val idleFill = Color.parseColor(if (panelIsDark) "#1AFFFFFF" else "#12000000")
        val selStroke = Color.parseColor(if (panelIsDark) "#66FFFFFF" else "#B8FFFFFF")
        val idleStroke = Color.TRANSPARENT

        view.elevation = if (selected && !panelIsDark) dp(2).toFloat() else 0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val shadowColor = if (selected && !panelIsDark) Color.parseColor("#1F000000") else Color.TRANSPARENT
            view.outlineAmbientShadowColor = shadowColor
            view.outlineSpotShadowColor = shadowColor
        }
        val bg = (view.background as? GradientDrawable) ?: GradientDrawable().also {
            it.cornerRadius = dp(OverlayDesignTokens.ROW_RADIUS_DP).toFloat()
            view.background = it
        }
        itemRowColorAnims.remove(id)?.cancel()
        if (!animate) {
            bg.setColor(if (selected) selFill else idleFill)
            bg.setStroke(if (selected) strokePx else 0, if (selected) selStroke else idleStroke)
            return
        }
        val fromFill = if (selected) idleFill else selFill
        val toFill = if (selected) selFill else idleFill
        val fromStroke = if (selected) idleStroke else selStroke
        val toStroke = if (selected) selStroke else idleStroke
        val evaluator = android.animation.ArgbEvaluator()
        itemRowColorAnims[id] = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OverlayDesignTokens.CONTRAST_FADE_MS
            interpolator = OverlayDesignTokens.effectsHoverInterpolator()
            addUpdateListener { anim ->
                val frac = anim.animatedFraction
                val curFill = evaluator.evaluate(frac, fromFill, toFill) as Int
                val curStroke = evaluator.evaluate(frac, fromStroke, toStroke) as Int
                bg.setColor(curFill)
                bg.setStroke(if (Color.alpha(curStroke) > 0) strokePx else 0, curStroke)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (itemRowColorAnims[id] === animation) itemRowColorAnims.remove(id)
                }
            })
            start()
        }
    }

    private class SelectionCheckView(context: Context, isDark: Boolean) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDark) 0xFF0A84FF.toInt() else 0xFF007AFF.toInt()
        }
        private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.85f * density
            color = Color.WHITE
        }
        private val checkPath = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = min(w, h) * 0.5f
            val cx = w * 0.5f
            val cy = h * 0.5f
            canvas.drawCircle(cx, cy, r, circlePaint)
            checkPath.rewind()
            checkPath.moveTo(cx - r * 0.42f, cy + r * 0.02f)
            checkPath.lineTo(cx - r * 0.10f, cy + r * 0.34f)
            checkPath.lineTo(cx + r * 0.44f, cy - r * 0.28f)
            canvas.drawPath(checkPath, checkPaint)
        }
    }

    private fun beginConvergeAndNativeDrag(
        pressedItem: StashItem,
        pressedRow: View,
        rawX: Float,
        rawY: Float
    ) {
        val all = TransferStationStore.items()
        val freshPressed = all.firstOrNull { it.id == pressedItem.id } ?: pressedItem
        val itemsToDrag = if (selectedIds.isNotEmpty()) {
            all.filter { it.id in selectedIds }.ifEmpty { listOf(freshPressed) }
        } else {
            listOf(freshPressed)
        }
        if (itemsToDrag.isEmpty()) return

        val dragIds = itemsToDrag.map { it.id }.toSet()
        val clipData = buildDragClipData(itemsToDrag, activeDragForegroundPkg)
        if (clipData == null) {
            return
        }

        val session = NativeDragSession(items = itemsToDrag, itemIds = dragIds, startRawX = rawX)
        activeDragSession = session
        nativeDragInFlight = true
        dropConsumedByDock = false

        // Prepare underlying app BEFORE starting native drag so backdropView never blocks ACTION_DROP.
        onPrepareBeforeDrag?.invoke()

        val useLiveGlassCard = isLiveDragCardAvailable()
        val shadowBuilder: View.DragShadowBuilder = if (useLiveGlassCard) {
            TransparentDragShadow()
        } else {
            val previewThumb = itemsToDrag
                .firstOrNull { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
                ?.imagePath
                ?.let { lookupCachedThumbnail(it, unifiedThumbPx()) }
            val labelText = when {
                itemsToDrag.size == 1 && itemsToDrag[0].kind == StashItemKind.TEXT -> itemsToDrag[0].text
                itemsToDrag.any { it.kind == StashItemKind.TEXT } ->
                    TransferStationStore.mergeTexts(itemsToDrag, " ")
                else -> "图片"
            }
            StackedCardDragShadow(
                count = itemsToDrag.size,
                label = labelText,
                thumbnail = previewThumb,
                isDark = panelIsDark,
                density = appContext.resources.displayMetrics.density
            )
        }

        val hostView = panelRoot ?: pressedRow
        val flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
        val started = runCatching {
            hostView.startDragAndDrop(clipData, shadowBuilder, session, flags)
        }.getOrDefault(false)

        if (!started) {
            cancelNativeDragWatchdog()
            nativeDragInFlight = false
            activeDragSession = null
            releaseActiveDragPinnedPaths()
            if (activeDragLeaseTokens.isNotEmpty()) {
                HyperFreeformLauncher.releaseTempMediaLeases(
                    appContext,
                    activeDragLeaseTokens,
                    extendTtlMs = TempMediaLeaseManager.CANCELED_DROP_TTL_MS
                )
                activeDragLeaseTokens = emptyList()
            }
            for (rowView in itemRowViews.values) {
                rowView.animate().cancel()
                rowView.translationX = 0f
                rowView.translationY = 0f
                rowView.scaleX = 1f
                rowView.scaleY = 1f
                rowView.alpha = 1f
            }
            val restoreCb = onEmptyDropRestore
            if (restoreCb != null) {
                restoreCb.invoke()
            } else {
                val dismissAllCb = onPanelDismissAll
                dismissPanelImmediate()
                dismissAllCb?.invoke()
            }
            return
        }
        armNativeDragWatchdog()

        // Shrink the panel host to 1x1 off-screen while keeping it attached as the ACTION_DRAG_ENDED receiver.
        pendingPanelGlassBlurRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPanelGlassBlurRunnable = null
        pendingPrestageRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPrestageRunnable = null
        panelDialog?.window?.let { win ->
            val lp = win.attributes
            lp.width = 1
            lp.height = 1
            lp.x = -100
            lp.y = -100
            lp.alpha = 0f
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
        }

        if (useLiveGlassCard) {
            showLiveGlassDragCard(itemsToDrag, rawX, rawY)
        }

        // Arm global pointer feed in controller (pilfer=false) while keeping HyperHalo Side Dock armed.
        onNativeDragBegin?.invoke(session)
    }

    private fun showLiveGlassDragCard(items: List<StashItem>, rawX: Float, rawY: Float) {
        dismissLiveGlassDragCard()
        val textItems = items.filter { it.kind == StashItemKind.TEXT && it.text.isNotBlank() }
        val leadItem = items.firstOrNull()
        val leadIsImage = leadItem?.kind == StashItemKind.IMAGE && !leadItem.imagePath.isNullOrBlank()
        val isDark = panelIsDark
        val dlg = dialogFactory(false, true)
        stashDragHoveringDock = false
        stashDragTextUseLight = null
        stashDragRevealed = false
        stashDragStartRawX = rawX
        stashDragStartRawY = rawY
        stashDragMovedPastSlop = false
        stashDragCurrentPullX = 0f
        stashDragCurrentPullY = 0f
        stashDragTargetPullX = 0f
        stashDragTargetPullY = 0f
        stashDragMotionLastFrameNanos = 0L
        stashDragLastTiltX = Int.MIN_VALUE
        stashDragLastTiltNanos = 0L
        stashDragTiltDeg = 0f
        pendingDragRawX = rawX
        pendingDragRawY = rawY
        pendingDragHoverDock = false
        pendingDragMagPullX = 0f
        pendingDragMagPullY = 0f

        val rootView: View
        val cardView: View
        var tvRef: TextView? = null
        val isWindowGlass: Boolean

        if (leadIsImage) {
            isWindowGlass = false
            val firstPath = leadItem!!.imagePath!!
            val targetBucketPx = unifiedThumbPx()
            val thumb = lookupCachedThumbnail(firstPath, targetBucketPx)
            val pad = dp(18)
            val wrapper = FrameLayout(appContext).apply {
                clipChildren = false
                clipToPadding = false
                setPadding(pad, pad, pad, pad)
            }
            val maxSide = dp(108)
            val srcW = (thumb?.width ?: maxSide).coerceAtLeast(1)
            val srcH = (thumb?.height ?: maxSide).coerceAtLeast(1)
            val ratio = srcW.toFloat() / srcH.toFloat()
            val targetW = if (ratio >= 1f) maxSide else (maxSide * ratio).toInt().coerceAtLeast(dp(64))
            val targetH = if (ratio >= 1f) (maxSide / ratio).toInt().coerceAtLeast(dp(64)) else maxSide

            val cardRadiusPx = dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat()
            val frame = FrameLayout(appContext).apply {
                layoutParams = FrameLayout.LayoutParams(targetW, targetH)
                foreground = HyperMaterialHelper.createCardBorderDrawable(appContext, cardRadiusPx, isDark)
                elevation = dp(if (items.size > 1) 4 else 7).toFloat()
                clipChildren = false
                clipToPadding = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    outlineAmbientShadowColor = Color.parseColor(if (isDark) "#33000000" else "#1F000000")
                    outlineSpotShadowColor = Color.parseColor(if (isDark) "#40000000" else "#2E000000")
                }
            }
            if (items.size > 1) {
                // Real-glass back stack windows are created just before dlg.show() for Z-order parity.
            }
            val img = ImageView(appContext).apply {
                if (thumb != null) {
                    setImageBitmap(thumb)
                } else {
                    setBackgroundColor(Color.parseColor(if (isDark) "#26FFFFFF" else "#14000000"))
                    loadThumbnailAsync(firstPath, targetBucketPx, this)
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, cardRadiusPx)
                    }
                }
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val halo = GlowHaloView(appContext).apply {
                cornerRadiusPx = cardRadiusPx
                haloInsetPx = pad.toFloat()
                layoutParams = FrameLayout.LayoutParams(targetW + pad * 2, targetH + pad * 2).apply {
                    leftMargin = -pad
                    topMargin = -pad
                }
                enableAmbient(0.55f)
            }
            frame.addView(halo)
            frame.addView(img)
            if (items.size > 1) {
                frame.addView(buildInlineDragCountBadge(items.size, isDark, onImage = true))
            }
            wrapper.addView(frame)
            rootView = wrapper
            cardView = frame
        } else {
            isWindowGlass = true
            val merged = TransferStationStore.mergeTexts(textItems).ifBlank { "拖拽到目标应用" }
            val leadText = leadItem?.text?.trim().orEmpty().ifBlank { merged }
            val textView = TextView(appContext).apply {
                text = leadText
                setTextColor(
                    if (isDark) BackdropContrastResolver.LIGHT_TEXT_COLOR
                    else BackdropContrastResolver.DARK_TEXT_COLOR
                )
                setShadowLayer(
                    dp(2).toFloat(),
                    0f,
                    0f,
                    if (isDark) BackdropContrastResolver.LIGHT_TEXT_SHADOW
                    else BackdropContrastResolver.DARK_TEXT_SHADOW
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(176)
                setPadding(dp(15), dp(11), dp(if (items.size > 1) 30 else 15), dp(11))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            }
            tvRef = textView

            val textHalo = GlowHaloView(appContext).apply {
                compact = true
                cornerRadiusPx = dp(18).toFloat()
                haloInsetPx = 0.6f * appContext.resources.displayMetrics.density
                layoutParams = FrameLayout.LayoutParams(0, 0)
                enableAmbient(0.55f)
            }
            val badgeView = if (items.size > 1) {
                buildInlineDragCountBadge(items.size, isDark, onImage = false)
            } else {
                null
            }
            stashDragBadgeView = badgeView

            val textCard = object : FrameLayout(appContext) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    measureChild(textView, widthMeasureSpec, heightMeasureSpec)
                    val w = textView.measuredWidth
                    val h = textView.measuredHeight
                    textHalo.measure(
                        MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
                    )
                    if (badgeView != null && badgeView.visibility != View.GONE) {
                        measureChildWithMargins(
                            badgeView,
                            MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST),
                            0,
                            MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST),
                            0
                        )
                    }
                    setMeasuredDimension(w, h)
                }
            }.apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
                background = null
                elevation = 0f
            }
            textCard.addView(textView)
            textCard.addView(textHalo)
            if (badgeView != null) {
                textCard.addView(badgeView)
            }
            rootView = textCard
            cardView = textCard
        }

        dlg.setContentView(
            rootView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        rootView.measure(
            View.MeasureSpec.makeMeasureSpec(dp(320), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(dp(220), View.MeasureSpec.AT_MOST)
        )
        val estW = rootView.measuredWidth.coerceAtLeast(dp(96))
        val estH = rootView.measuredHeight.coerceAtLeast(dp(56))
        stashDragW = estW
        stashDragH = estH
        stashDragIsWindowGlass = isWindowGlass
        stashDragCardView = cardView
        stashDragTextView = tvRef

        if (items.size > 1) {
            val visibleW = if (isWindowGlass) estW else (estW - dp(36)).coerceAtLeast(dp(56))
            val visibleH = if (isWindowGlass) estH else (estH - dp(36)).coerceAtLeast(dp(44))
            val initFrontX = (rawX - visibleW / 2f).roundToInt()
            val initFrontY = (rawY - visibleH / 2f).roundToInt()
            stashDragFannedStack.show(
                backItems = items.drop(1).take(MAX_VISIBLE_STACK_CARDS - 1),
                totalItemCount = items.size,
                frontCardW = visibleW,
                frontCardH = visibleH,
                frontX = initFrontX,
                frontY = initFrontY,
                isDark = if (isWindowGlass) (stashDragTextUseLight ?: isDark) else isDark,
                initialScale = if (isWindowGlass) 1f else 1.05f,
                animateFanIn = true,
                startHiddenForWarmup = isWindowGlass,
                enableCenterCutout = isWindowGlass
            )
        }

        dlg.window?.let { win ->
            win.setTitle("HyperHaloStashDragCard")
            if (isWindowGlass) {
                HyperMaterialHelper.applyWindowGlassBlur(
                    appContext,
                    win,
                    dp(18).toFloat(),
                    isDark,
                    HyperMaterialHelper.GlassSurfaceStyle.DEFAULT,
                    smoothCorner = false
                )
            } else {
                win.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            }
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                title = "HyperHaloStashDragCard"
                configureEdgeToEdgeOverlay(this)
                width = WindowManager.LayoutParams.WRAP_CONTENT
                height = WindowManager.LayoutParams.WRAP_CONTENT
                gravity = Gravity.TOP or Gravity.START
                x = (rawX - estW / 2f).roundToInt()
                y = (rawY - estH / 2f).roundToInt()
                alpha = if (isWindowGlass) HyperMaterialHelper.WARMUP_HIDDEN_ALPHA else 1f
            }
        }
        stashDragDialog = dlg
        runCatching { dlg.show() }.onFailure {
            dismissLiveGlassDragCard()
            return
        }

        if (isWindowGlass) {
            HyperMaterialHelper.runWhenMaterialReady(dlg) {
                if (stashDragDialog !== dlg || !dlg.isShowing || liveDragCardExiting) return@runWhenMaterialReady
                val win = dlg.window ?: return@runWhenMaterialReady
                val actualW = rootView.width.takeIf { it > 0 } ?: estW
                val actualH = rootView.height.takeIf { it > 0 } ?: estH
                stashDragW = actualW
                stashDragH = actualH
                val lp = win.attributes
                val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
                scaleTarget.scaleX = 0.86f
                scaleTarget.scaleY = 0.86f
                val revealFrontAndBack = {
                    if (stashDragDialog === dlg && dlg.isShowing && !stashDragRevealed && !liveDragCardExiting) {
                        stashDragRevealed = true
                        pendingStashDragRevealRunnable?.let { mainHandler.removeCallbacks(it) }
                        pendingStashDragRevealRunnable = null
                        val curLp = win.attributes
                        val startA = curLp.alpha
                        win.decorView.invalidateOutline()
                        val st = HyperMaterialHelper.resolveScaleTargetView(win)
                        st.resetPivot()
                        st.animate().cancel()
                        st.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(OverlayDesignTokens.CARD_ENTER_MS)
                            .setInterpolator(OverlayDesignTokens.spatialStandardSpring())
                            .start()
                        liveDragExitAnimator?.cancel()
                        liveDragExitAnimator = ValueAnimator.ofFloat(startA, 1f).apply {
                            duration = OverlayDesignTokens.CONTRAST_FADE_MS
                            interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                            addUpdateListener { anim ->
                                if (stashDragDialog !== dlg || !dlg.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                                val ulp = win.attributes
                                ulp.alpha = anim.animatedValue as Float
                                runCatching { windowManager?.updateViewLayout(win.decorView, ulp) }
                            }
                            start()
                        }
                        val targetBackScale = if (stashDragHoveringDock) 0.88f else 1f
                        stashDragFannedStack.revealAndFanOut(curLp.x, curLp.y, actualW, actualH, targetBackScale)
                    }
                }
                if (stashDragTextView != null) {
                    startStashDragCardLumaWatch(lp.x, lp.y, actualW, actualH, onFirstSample = revealFrontAndBack)
                    val fallback = Runnable { revealFrontAndBack() }
                    pendingStashDragRevealRunnable = fallback
                    mainHandler.postDelayed(fallback, 55L)
                } else {
                    revealFrontAndBack()
                }
            }
        } else {
            stashDragRevealed = true
            cardView.scaleX = 0.88f
            cardView.scaleY = 0.88f
            cardView.animate()
                .scaleX(1.05f)
                .scaleY(1.05f)
                .setDuration(OverlayDesignTokens.CARD_ENTER_MS)
                .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                .start()
            val pad = dp(18)
            val visW = (estW - pad * 2).coerceAtLeast(dp(56))
            val visH = (estH - pad * 2).coerceAtLeast(dp(44))
            val liveLp = dlg.window?.attributes
            val initX = if (liveLp != null) liveLp.x + pad else (rawX - visW / 2f).roundToInt()
            val initY = if (liveLp != null) liveLp.y + pad else (rawY - visH / 2f).roundToInt()
            val targetBackScale = if (stashDragHoveringDock) 0.78f else 1.05f
            stashDragFannedStack.revealAndFanOut(initX, initY, visW, visH, targetBackScale)
        }
    }

    private inner class FannedBackStack(private val title: String) {
        private inner class LayerEntry(
            val lagHost: FrameLayout,
            val fanBody: FrameLayout,
            val spec: DragStackLayerSpec,
            val isAlreadyVisible: Boolean,
            var fanAnimator: Animator? = null,
            var lagAnimator: Animator? = null
        )

        private var backDialog: Dialog? = null
        private var backRoot: CutoutStackRootLayout? = null
        private var backW: Int = 0
        private var backH: Int = 0
        private var frontW: Int = 0
        private var frontH: Int = 0
        private var itemCount: Int = 0
        private var contentKey: String = ""
        private var activeIsDark: Boolean = false
        private var currentScale: Float = 1f
        private var lastBackItems: List<StashItem> = emptyList()
        private var lastTotalCount: Int = 0
        private val layerEntries = mutableListOf<LayerEntry>()
        private var enterAlphaAnimator: ObjectAnimator? = null
        private var scaleAnimator: ObjectAnimator? = null
        private var exitAnimator: Animator? = null
        private var latestFrontX: Int = 0
        private var latestFrontY: Int = 0
        private var latestFrontW: Int = 0
        private var latestFrontH: Int = 0
        private var hasPendingPosition: Boolean = false
        private var isVisible: Boolean = false
        private var isExiting: Boolean = false
        private var activeCutoutEnabled: Boolean = true
        private var pendingFanOutScale: Float? = null
        private var isFanInRunning: Boolean = false
        private var runningFanAnimators: Int = 0
        private var lastFanInUptimeMs: Long = 0L

        private var lastLagFrontX: Int = Int.MIN_VALUE
        private var lastLagFrontY: Int = Int.MIN_VALUE
        private var lastLagEventNanos: Long = 0L
        private var currentLagX: Float = 0f
        private var currentLagY: Float = 0f
        private var lagSettling: Boolean = false
        private val lagSettleRunnable = Runnable { settleDragLag() }

        private fun resetDragLagState() {
            mainHandler.removeCallbacks(lagSettleRunnable)
            lastLagFrontX = Int.MIN_VALUE
            lastLagFrontY = Int.MIN_VALUE
            lastLagEventNanos = 0L
            currentLagX = 0f
            currentLagY = 0f
            lagSettling = false
            for (entry in layerEntries) {
                entry.lagAnimator?.cancel()
                entry.lagAnimator = null
                entry.lagHost.translationX = 0f
                entry.lagHost.translationY = 0f
                entry.lagHost.rotation = 0f
            }
        }

        private fun cancelAllLayerAnimators() {
            mainHandler.removeCallbacks(lagSettleRunnable)
            isFanInRunning = false
            runningFanAnimators = 0
            pendingFanOutScale = null
            lagSettling = false
            for (entry in layerEntries) {
                entry.fanAnimator?.cancel()
                entry.fanAnimator = null
                entry.lagAnimator?.cancel()
                entry.lagAnimator = null
                entry.fanBody.animate().cancel()
                entry.lagHost.animate().cancel()
            }
        }

        fun prepareWindowSlot() {
            val existing = backDialog
            if (existing != null && existing.isShowing && backRoot != null) {
                if (isExiting || exitAnimator != null || isVisible) {
                    hideStandby()
                }
                return
            }
            dismiss()
            val stackRoot = CutoutStackRootLayout(appContext, 0, 0, dp(17).toFloat()).apply {
                clipChildren = false
                clipToPadding = false
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val dlg = dialogFactory(false, true)
            dlg.setContentView(
                stackRoot,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            dlg.window?.let { win ->
                win.setTitle(title)
                win.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                win.setLayout(1, 1)
                win.attributes = win.attributes.apply {
                    this.title = this@FannedBackStack.title
                    configureEdgeToEdgeOverlay(this)
                    width = 1
                    height = 1
                    gravity = Gravity.TOP or Gravity.START
                    x = -100
                    y = -100
                    alpha = 0f
                }
            }
            backDialog = dlg
            backRoot = stackRoot
            backW = 1
            backH = 1
            frontW = 0
            frontH = 0
            isVisible = false
            activeCutoutEnabled = true
            hasPendingPosition = false
            stackRoot.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (backDialog === dlg && isVisible) {
                        val pendingScale = pendingFanOutScale
                        if (pendingScale != null) {
                            startFanOutLayers(pendingScale)
                        }
                        if (hasPendingPosition) {
                            updatePosition(latestFrontX, latestFrontY, latestFrontW, latestFrontH)
                        }
                    }
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
            runCatching { dlg.show() }.onFailure { dismiss() }
        }

        private fun hideStandby() {
            cancelAllLayerAnimators()
            resetDragLagState()
            isExiting = false
            enterAlphaAnimator?.cancel()
            enterAlphaAnimator = null
            scaleAnimator?.cancel()
            scaleAnimator = null
            val prevExit = exitAnimator
            exitAnimator = null
            prevExit?.cancel()
            layerEntries.clear()
            backRoot?.let { root ->
                root.animate().cancel()
                root.translationX = 0f
                root.scaleX = 1f
                root.scaleY = 1f
                root.alpha = 1f
                root.removeAllViews()
            }
            isVisible = false
            itemCount = 0
            contentKey = ""
            hasPendingPosition = false
            backW = 1
            backH = 1
            val dlg = backDialog ?: return
            val win = dlg.window ?: return
            val lp = win.attributes
            lp.width = 1
            lp.height = 1
            lp.x = -100
            lp.y = -100
            lp.alpha = 0f
            runCatching { win.setLayout(1, 1) }
            runCatching { win.attributes = lp }
            if (dlg.isShowing && win.decorView.isAttachedToWindow) {
                runCatching { windowManager?.updateViewLayout(win.decorView, win.attributes) }
            }
        }

        private fun buildKey(backItems: List<StashItem>): String =
            backItems.joinToString("|") { "${it.id}:${it.kind}:${it.imagePath.orEmpty()}:${it.text.take(16)}" }

        private fun settleDragLag() {
            lastLagEventNanos = 0L
            if (layerEntries.isEmpty()) {
                currentLagX = 0f
                currentLagY = 0f
                lagSettling = false
                return
            }
            lagSettling = true
            val springInterp = OverlayDesignTokens.spatialCriticallyDampedSpring()
            var remaining = layerEntries.size
            for (entry in layerEntries) {
                entry.lagAnimator?.cancel()
                val host = entry.lagHost
                entry.lagAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    host,
                    PropertyValuesHolder.ofFloat(View.TRANSLATION_X, 0f),
                    PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, 0f),
                    PropertyValuesHolder.ofFloat(View.ROTATION, 0f)
                ).apply {
                    duration = OverlayDesignTokens.REFLOW_MS
                    interpolator = springInterp
                    addListener(object : AnimatorListenerAdapter() {
                        private var cancelled = false
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (entry.lagAnimator === animation) entry.lagAnimator = null
                            if (!cancelled) {
                                remaining--
                                if (remaining <= 0) {
                                    currentLagX = 0f
                                    currentLagY = 0f
                                    lagSettling = false
                                }
                            }
                        }
                    })
                    start()
                }
            }
        }

        private fun populateLayers(
            stackRoot: CutoutStackRootLayout,
            backItems: List<StashItem>,
            totalItemCount: Int,
            frontCardW: Int,
            frontCardH: Int,
            isDark: Boolean,
            animateFanIn: Boolean,
            existingVisibleDepths: Int = 0
        ) {
            cancelAllLayerAnimators()
            resetDragLagState()
            stackRoot.removeAllViews()
            layerEntries.clear()
            val density = appContext.resources.displayMetrics.density
            val layers = computeDragStackLayers(totalItemCount, frontCardW, frontCardH, density)
            val blurPad = dp(20)
            for (layer in layers) {
                val item = if (layer.depthIndex == 2) {
                    backItems.getOrNull(1) ?: backItems.lastOrNull()
                } else {
                    backItems.firstOrNull()
                }
                val visualSpec = resolveBackStackCardVisualSpec(isDark, layer.depthIndex)
                val cardW = (frontCardW * layer.scale).roundToInt().coerceAtLeast(dp(56))
                val cardH = (frontCardH * layer.scale).roundToInt().coerceAtLeast(dp(44))
                val hostW = cardW + blurPad * 2
                val hostH = cardH + blurPad * 2
                val isAlreadyVisibleDepth = animateFanIn && layer.depthIndex <= existingVisibleDepths

                val layerShadow = buildBlurShadowLayer(
                    width = cardW,
                    height = cardH,
                    blurPx = 5.5f * density,
                    color = visualSpec.dropShadowColor,
                    pad = blurPad
                )

                val cardBody = buildBackStackCardBody(
                    item = item,
                    cardW = cardW,
                    cardH = cardH,
                    isDark = isDark,
                    depthIndex = layer.depthIndex,
                    contentBlurPx = layer.blurRadiusPx
                )

                // Inner fanBody owns fan-in / arrival-kick transform, scale, and alpha.
                val fanBody = FrameLayout(appContext).apply {
                    clipChildren = false
                    clipToPadding = false
                    pivotX = hostW / 2f
                    pivotY = hostH / 2f
                    when {
                        isAlreadyVisibleDepth -> {
                            rotation = layer.rotationDeg
                            translationX = layer.translationXPx
                            translationY = layer.translationYPx
                            scaleX = 1f
                            scaleY = 1f
                            alpha = layer.alpha
                        }
                        animateFanIn -> {
                            rotation = 0f
                            translationX = 0f
                            translationY = 0f
                            scaleX = 0.88f
                            scaleY = 0.88f
                            alpha = 0f
                        }
                        else -> {
                            rotation = layer.rotationDeg
                            translationX = layer.translationXPx
                            translationY = layer.translationYPx
                            scaleX = 1f
                            scaleY = 1f
                            alpha = layer.alpha
                        }
                    }
                }
                fanBody.addView(
                    layerShadow,
                    FrameLayout.LayoutParams(hostW, hostH, Gravity.CENTER)
                )
                fanBody.addView(
                    cardBody,
                    FrameLayout.LayoutParams(cardW, cardH, Gravity.CENTER)
                )

                // Outer lagHost owns ONLY drag-lag inertia translation & tilt (never alpha/scale).
                val lagHost = FrameLayout(appContext).apply {
                    clipChildren = false
                    clipToPadding = false
                    pivotX = hostW / 2f
                    pivotY = hostH / 2f
                    translationX = 0f
                    translationY = 0f
                    rotation = 0f
                    scaleX = 1f
                    scaleY = 1f
                    alpha = 1f
                }
                lagHost.addView(
                    fanBody,
                    FrameLayout.LayoutParams(hostW, hostH, Gravity.CENTER)
                )
                stackRoot.addView(
                    lagHost,
                    FrameLayout.LayoutParams(hostW, hostH, Gravity.CENTER)
                )
                layerEntries.add(
                    LayerEntry(
                        lagHost = lagHost,
                        fanBody = fanBody,
                        spec = layer,
                        isAlreadyVisible = isAlreadyVisibleDepth
                    )
                )
            }

            val frontVisual = resolveBackStackCardVisualSpec(isDark, depthIndex = 1)
            val frontShadowW = (frontCardW - dp(4)).coerceAtLeast(dp(20))
            val frontShadowH = (frontCardH - dp(4)).coerceAtLeast(dp(20))
            val frontContactShadow = buildBlurShadowLayer(
                width = frontShadowW,
                height = frontShadowH,
                blurPx = 5.5f * density,
                color = frontVisual.frontContactShadowColor,
                pad = blurPad
            ).apply {
                translationY = dp(2).toFloat()
            }
            stackRoot.addView(
                frontContactShadow,
                FrameLayout.LayoutParams(frontShadowW + blurPad * 2, frontShadowH + blurPad * 2, Gravity.CENTER)
            )
        }

        fun updateTheme(isDark: Boolean) {
            if (activeIsDark == isDark) return
            activeIsDark = isDark
            val root = backRoot ?: return
            val dlg = backDialog ?: return
            if (!dlg.isShowing || lastBackItems.isEmpty() || frontW <= 0 || frontH <= 0) return
            populateLayers(root, lastBackItems, lastTotalCount, frontW, frontH, isDark, animateFanIn = false)
            if (isVisible && !isExiting && exitAnimator == null && enterAlphaAnimator?.isRunning != true && root.alpha < 0.999f) {
                root.alpha = 1f
            }
        }

        fun show(
            backItems: List<StashItem>,
            totalItemCount: Int,
            frontCardW: Int,
            frontCardH: Int,
            frontX: Int,
            frontY: Int,
            isDark: Boolean,
            initialScale: Float? = null,
            animateFanIn: Boolean = false,
            startHiddenForWarmup: Boolean = false,
            enableCenterCutout: Boolean = true
        ) {
            if (totalItemCount <= 1 || backItems.isEmpty() || frontCardW <= 0 || frontCardH <= 0) {
                if (backDialog != null) {
                    hideStandby()
                } else {
                    dismiss()
                }
                return
            }
            val cappedCount = totalItemCount.coerceAtMost(MAX_VISIBLE_STACK_CARDS)
            val prevVisibleDepths = if (isVisible && !isExiting && exitAnimator == null) {
                (itemCount - 1).coerceAtLeast(0)
            } else {
                0
            }
            val key = buildKey(backItems)
            val existing = backDialog
            val existingRoot = backRoot
            val sameContentAndTheme = existing != null &&
                existing.isShowing &&
                existingRoot != null &&
                isVisible &&
                !isExiting &&
                exitAnimator == null &&
                !(animateFanIn && !startHiddenForWarmup) &&
                itemCount == cappedCount &&
                activeIsDark == isDark &&
                activeCutoutEnabled == enableCenterCutout &&
                contentKey == key
            if (sameContentAndTheme) {
                val dw = abs(frontW - frontCardW)
                val dh = abs(frontH - frontCardH)
                val recentFanIn = isFanInRunning ||
                    (SystemClock.uptimeMillis() - lastFanInUptimeMs) < (OverlayDesignTokens.STACK_FAN_IN_MS + 90L)
                // Guard against OnLayoutChangeListener firing right after animateFanIn=true
                // (e.g., right-padding added for count badge) so an active fan-in is never snap-killed.
                if ((dw == 0 && dh == 0) || (recentFanIn && dw <= dp(24) && dh <= dp(18))) {
                    if (dw > 0 || dh > 0) {
                        frontW = frontCardW
                        frontH = frontCardH
                        existingRoot!!.updateCutout(frontCardW, frontCardH, enableCenterCutout)
                    }
                    if (initialScale != null && abs(initialScale - currentScale) > 0.001f) {
                        animateScale(initialScale, 90L, OverlayDesignTokens.spatialSnappySpring())
                    }
                    if (!isExiting && exitAnimator == null && enterAlphaAnimator?.isRunning != true && existingRoot!!.alpha < 0.999f) {
                        existingRoot.alpha = 1f
                    }
                    updatePosition(frontX, frontY, frontCardW, frontCardH)
                    return
                }
            }

            val density = appContext.resources.displayMetrics.density
            val layers = computeDragStackLayers(totalItemCount, frontCardW, frontCardH, density)
            if (layers.isEmpty()) {
                if (backDialog != null) {
                    hideStandby()
                } else {
                    dismiss()
                }
                return
            }

            val (backWinW, backWinH) = computeBackStackWindowSize(frontCardW, frontCardH, layers, density)
            val reuseExisting = existing != null && existing.isShowing && existingRoot != null
            if (reuseExisting) {
                val wasVisible = isVisible && !isExiting && exitAnimator == null
                isExiting = false
                val prevExit = exitAnimator
                exitAnimator = null
                prevExit?.cancel()
                existingRoot.animate().cancel()
                existingRoot.translationX = 0f
                if (initialScale != null) {
                    currentScale = initialScale
                }
                existingRoot.updateCutout(frontCardW, frontCardH, enableCenterCutout)
                existingRoot.layoutParams = (existingRoot.layoutParams ?: ViewGroup.LayoutParams(backWinW, backWinH)).apply {
                    width = backWinW
                    height = backWinH
                }
                existingRoot.requestLayout()
                lastBackItems = backItems.toList()
                lastTotalCount = totalItemCount
                populateLayers(
                    existingRoot,
                    backItems,
                    totalItemCount,
                    frontCardW,
                    frontCardH,
                    isDark,
                    animateFanIn,
                    existingVisibleDepths = if (wasVisible) prevVisibleDepths else 0
                )
                existing.window?.let { win ->
                    val lp = win.attributes
                    configureEdgeToEdgeOverlay(lp)
                    lp.width = backWinW
                    lp.height = backWinH
                    lp.gravity = Gravity.TOP or Gravity.START
                    lp.x = frontX + (frontCardW - backWinW) / 2
                    lp.y = frontY + (frontCardH - backWinH) / 2
                    lp.alpha = if (startHiddenForWarmup) HyperMaterialHelper.WARMUP_HIDDEN_ALPHA else 1f
                    runCatching { win.setLayout(backWinW, backWinH) }
                    runCatching { win.attributes = lp }
                    if (win.decorView.isAttachedToWindow) {
                        runCatching { windowManager?.updateViewLayout(win.decorView, win.attributes) }
                    }
                }
                backW = backWinW
                backH = backWinH
                frontW = frontCardW
                frontH = frontCardH
                latestFrontX = frontX
                latestFrontY = frontY
                latestFrontW = frontCardW
                latestFrontH = frontCardH
                hasPendingPosition = false
                itemCount = cappedCount
                contentKey = key
                activeIsDark = isDark
                activeCutoutEnabled = enableCenterCutout
                isVisible = true
                existingRoot.pivotX = backWinW / 2f
                existingRoot.pivotY = backWinH / 2f
                when {
                    animateFanIn && startHiddenForWarmup -> {
                        existingRoot.scaleX = 0.90f * currentScale
                        existingRoot.scaleY = 0.90f * currentScale
                        existingRoot.alpha = 1f
                        pendingFanOutScale = currentScale
                    }
                    animateFanIn -> {
                        val startScale = if (wasVisible) currentScale * 0.96f else 0.90f * currentScale
                        existingRoot.scaleX = startScale
                        existingRoot.scaleY = startScale
                        existingRoot.alpha = 1f
                        pendingFanOutScale = currentScale
                        val decor = existing.window?.decorView
                        if (decor != null && decor.isAttachedToWindow) {
                            startFanOutLayers(currentScale)
                        } else {
                            decor?.post {
                                if (backDialog === existing && isVisible && pendingFanOutScale != null) {
                                    startFanOutLayers(pendingFanOutScale!!)
                                }
                            }
                        }
                    }
                    !wasVisible -> {
                        existingRoot.scaleX = 0.90f * currentScale
                        existingRoot.scaleY = 0.90f * currentScale
                        existingRoot.alpha = 0f
                        enterAlphaAnimator?.cancel()
                        scaleAnimator?.cancel()
                        enterAlphaAnimator = ObjectAnimator.ofFloat(existingRoot, View.ALPHA, 0f, 1f).apply {
                            duration = OverlayDesignTokens.CARD_ENTER_MS
                            interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                            start()
                        }
                        animateScale(currentScale, OverlayDesignTokens.CARD_ENTER_MS, OverlayDesignTokens.spatialEmphasisSpring())
                    }
                    else -> {
                        if (enterAlphaAnimator?.isRunning != true && existingRoot.alpha < 0.999f) {
                            existingRoot.alpha = 1f
                        }
                        if (scaleAnimator?.isRunning != true) {
                            existingRoot.scaleX = currentScale
                            existingRoot.scaleY = currentScale
                        }
                    }
                }
                return
            }

            dismiss()
            if (initialScale != null) {
                currentScale = initialScale
            }

            val stackRoot = CutoutStackRootLayout(appContext, frontCardW, frontCardH, dp(17).toFloat()).apply {
                clipChildren = false
                clipToPadding = false
                updateCutout(frontCardW, frontCardH, enableCenterCutout)
                pivotX = backWinW / 2f
                pivotY = backWinH / 2f
                layoutParams = ViewGroup.LayoutParams(backWinW, backWinH)
            }
            lastBackItems = backItems.toList()
            lastTotalCount = totalItemCount
            populateLayers(
                stackRoot,
                backItems,
                totalItemCount,
                frontCardW,
                frontCardH,
                isDark,
                animateFanIn,
                existingVisibleDepths = 0
            )

            val dlg = dialogFactory(false, true)
            dlg.setContentView(stackRoot, ViewGroup.LayoutParams(backWinW, backWinH))
            dlg.window?.let { win ->
                win.setTitle(title)
                win.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                win.setLayout(backWinW, backWinH)
                win.attributes = win.attributes.apply {
                    this.title = this@FannedBackStack.title
                    configureEdgeToEdgeOverlay(this)
                    width = backWinW
                    height = backWinH
                    gravity = Gravity.TOP or Gravity.START
                    x = frontX + (frontCardW - backWinW) / 2
                    y = frontY + (frontCardH - backWinH) / 2
                    alpha = if (startHiddenForWarmup) HyperMaterialHelper.WARMUP_HIDDEN_ALPHA else 1f
                }
            }
            backDialog = dlg
            backRoot = stackRoot
            backW = backWinW
            backH = backWinH
            frontW = frontCardW
            frontH = frontCardH
            latestFrontX = frontX
            latestFrontY = frontY
            latestFrontW = frontCardW
            latestFrontH = frontCardH
            hasPendingPosition = false
            itemCount = cappedCount
            contentKey = key
            activeIsDark = isDark
            activeCutoutEnabled = enableCenterCutout
            isVisible = true
            stackRoot.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (backDialog === dlg && isVisible) {
                        val pendingScale = pendingFanOutScale
                        if (pendingScale != null) {
                            startFanOutLayers(pendingScale)
                        }
                        if (hasPendingPosition) {
                            updatePosition(latestFrontX, latestFrontY, latestFrontW, latestFrontH)
                        }
                    }
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
            stackRoot.pivotX = backWinW / 2f
            stackRoot.pivotY = backWinH / 2f
            if (animateFanIn) {
                stackRoot.scaleX = 0.90f * currentScale
                stackRoot.scaleY = 0.90f * currentScale
                stackRoot.alpha = 1f
                pendingFanOutScale = currentScale
                runCatching { dlg.show() }.onSuccess {
                    if (!startHiddenForWarmup) {
                        val decor = dlg.window?.decorView
                        if (decor != null && decor.isAttachedToWindow) {
                            startFanOutLayers(currentScale)
                        } else {
                            decor?.post {
                                if (backDialog === dlg && isVisible && pendingFanOutScale != null) {
                                    startFanOutLayers(pendingFanOutScale!!)
                                }
                            }
                        }
                    }
                }.onFailure { dismiss() }
            } else {
                stackRoot.scaleX = 0.90f * currentScale
                stackRoot.scaleY = 0.90f * currentScale
                stackRoot.alpha = 0f
                runCatching { dlg.show() }.onSuccess {
                    enterAlphaAnimator?.cancel()
                    scaleAnimator?.cancel()
                    enterAlphaAnimator = ObjectAnimator.ofFloat(stackRoot, View.ALPHA, 0f, 1f).apply {
                        duration = OverlayDesignTokens.CARD_ENTER_MS
                        interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                        start()
                    }
                    animateScale(currentScale, OverlayDesignTokens.CARD_ENTER_MS, OverlayDesignTokens.spatialEmphasisSpring())
                }.onFailure {
                    dismiss()
                }
            }
        }

        private fun startFanOutLayers(targetScale: Float) {
            pendingFanOutScale = null
            val root = backRoot ?: return
            if (OverlayDesignTokens.isReducedMotion()) {
                isFanInRunning = false
                runningFanAnimators = 0
                root.scaleX = targetScale
                root.scaleY = targetScale
                root.alpha = 1f
                for (entry in layerEntries) {
                    entry.fanAnimator?.cancel()
                    entry.fanAnimator = null
                    val spec = entry.spec
                    entry.fanBody.rotation = spec.rotationDeg
                    entry.fanBody.translationX = spec.translationXPx
                    entry.fanBody.translationY = spec.translationYPx
                    entry.fanBody.scaleX = 1f
                    entry.fanBody.scaleY = 1f
                    entry.fanBody.alpha = spec.alpha
                }
                return
            }
            enterAlphaAnimator?.cancel()
            enterAlphaAnimator = null
            scaleAnimator?.cancel()
            scaleAnimator = null
            root.alpha = 1f
            root.animate().cancel()
            animateScale(targetScale, OverlayDesignTokens.CARD_ENTER_MS, OverlayDesignTokens.spatialEmphasisSpring())

            val fanInterp = OverlayDesignTokens.spatialEmphasisSpring()
            val alphaInterp = OverlayDesignTokens.effectsEnterInterpolator()
            isFanInRunning = layerEntries.isNotEmpty()
            runningFanAnimators = 0
            lastFanInUptimeMs = SystemClock.uptimeMillis()

            for (entry in layerEntries) {
                entry.fanAnimator?.cancel()
                entry.fanAnimator = null
                val spec = entry.spec
                val body = entry.fanBody
                val lpW = body.layoutParams?.width?.takeIf { it > 0 } ?: body.width
                val lpH = body.layoutParams?.height?.takeIf { it > 0 } ?: body.height
                if (lpW > 0 && lpH > 0) {
                    body.pivotX = lpW / 2f
                    body.pivotY = lpH / 2f
                }

                val set = if (entry.isAlreadyVisible) {
                    // Already-visible back card stays fully opaque and gets a brisk outward spring kick
                    // ("压入卡底并把后卡轻轻顶开"), then settles back cleanly to rest.
                    body.alpha = spec.alpha
                    val kick = computeArrivalKickTarget(spec)
                    val kickOut = ObjectAnimator.ofPropertyValuesHolder(
                        body,
                        PropertyValuesHolder.ofFloat(View.TRANSLATION_X, kick.translationXPx),
                        PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, kick.translationYPx),
                        PropertyValuesHolder.ofFloat(View.ROTATION, kick.rotationDeg),
                        PropertyValuesHolder.ofFloat(View.SCALE_X, kick.scale),
                        PropertyValuesHolder.ofFloat(View.SCALE_Y, kick.scale)
                    ).apply {
                        duration = OverlayDesignTokens.STACK_KICK_OUT_MS
                        interpolator = alphaInterp
                    }
                    val settleBack = ObjectAnimator.ofPropertyValuesHolder(
                        body,
                        PropertyValuesHolder.ofFloat(View.TRANSLATION_X, spec.translationXPx),
                        PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, spec.translationYPx),
                        PropertyValuesHolder.ofFloat(View.ROTATION, spec.rotationDeg),
                        PropertyValuesHolder.ofFloat(View.SCALE_X, 1f),
                        PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f)
                    ).apply {
                        duration = OverlayDesignTokens.STACK_KICK_SETTLE_MS
                        interpolator = fanInterp
                    }
                    AnimatorSet().apply {
                        playSequentially(kickOut, settleBack)
                        startDelay = ((spec.depthIndex - 1).coerceAtLeast(0) * 20L)
                    }
                } else {
                    // Newly revealed back card fans briskly out from behind the upright front card.
                    val spatialAnim = ObjectAnimator.ofPropertyValuesHolder(
                        body,
                        PropertyValuesHolder.ofFloat(View.TRANSLATION_X, spec.translationXPx),
                        PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, spec.translationYPx),
                        PropertyValuesHolder.ofFloat(View.ROTATION, spec.rotationDeg),
                        PropertyValuesHolder.ofFloat(View.SCALE_X, 1f),
                        PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f)
                    ).apply {
                        duration = OverlayDesignTokens.STACK_FAN_IN_MS
                        interpolator = fanInterp
                    }
                    val alphaAnim = ObjectAnimator.ofFloat(
                        body,
                        View.ALPHA,
                        body.alpha.coerceAtLeast(0.15f),
                        spec.alpha
                    ).apply {
                        duration = 115L
                        interpolator = alphaInterp
                    }
                    AnimatorSet().apply {
                        playTogether(spatialAnim, alphaAnim)
                        startDelay = ((spec.depthIndex - 1).coerceAtLeast(0) * 24L)
                    }
                }

                runningFanAnimators++
                set.addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (entry.fanAnimator === animation) {
                            entry.fanAnimator = null
                        }
                        if (isVisible && !isExiting && exitAnimator == null) {
                            body.translationX = spec.translationXPx
                            body.translationY = spec.translationYPx
                            body.rotation = spec.rotationDeg
                            body.alpha = spec.alpha
                            body.scaleX = 1f
                            body.scaleY = 1f
                        }
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (entry.fanAnimator === animation) {
                            entry.fanAnimator = null
                        }
                        if (!cancelled) {
                            body.translationX = spec.translationXPx
                            body.translationY = spec.translationYPx
                            body.rotation = spec.rotationDeg
                            body.alpha = spec.alpha
                            body.scaleX = 1f
                            body.scaleY = 1f
                        }
                        runningFanAnimators = (runningFanAnimators - 1).coerceAtLeast(0)
                        if (runningFanAnimators == 0) {
                            isFanInRunning = false
                        }
                    }
                })
                entry.fanAnimator = set
                set.start()
            }
        }

        fun revealAndFanOut(frontX: Int, frontY: Int, frontCardW: Int, frontCardH: Int, targetScale: Float) {
            currentScale = targetScale
            val dlg = backDialog ?: return
            val root = backRoot ?: return
            val win = dlg.window ?: return
            pendingFanOutScale = targetScale
            val runReveal = {
                if (backDialog === dlg && dlg.isShowing && win.decorView.isAttachedToWindow && !isExiting) {
                    resetDragLagState()
                    if (frontCardW > 0 && frontCardH > 0) {
                        root.updateCutoutSize(frontCardW, frontCardH)
                    }
                    val bw = backW.takeIf { it > 0 } ?: win.decorView.width
                    val bh = backH.takeIf { it > 0 } ?: win.decorView.height
                    val lp = win.attributes
                    lp.width = bw
                    lp.height = bh
                    lp.x = frontX + (frontCardW - bw) / 2
                    lp.y = frontY + (frontCardH - bh) / 2
                    lp.alpha = 1f
                    runCatching { win.setLayout(bw, bh) }
                    runCatching { win.attributes = lp }
                    runCatching { windowManager?.updateViewLayout(win.decorView, win.attributes) }
                    root.pivotX = bw / 2f
                    root.pivotY = bh / 2f
                    if (pendingFanOutScale != null) {
                        startFanOutLayers(pendingFanOutScale!!)
                    }
                }
            }
            if (win.decorView.isAttachedToWindow) {
                runReveal()
            } else {
                win.decorView.post { runReveal() }
            }
        }

        fun updatePosition(frontX: Int, frontY: Int, frontCardW: Int, frontCardH: Int) {
            latestFrontX = frontX
            latestFrontY = frontY
            latestFrontW = frontCardW
            latestFrontH = frontCardH
            hasPendingPosition = true
            if (!isVisible) return
            val dlg = backDialog ?: return
            val win = dlg.window ?: return
            if (!dlg.isShowing || !win.decorView.isAttachedToWindow) return
            if (frontCardW > 0 && frontCardH > 0) {
                backRoot?.updateCutoutSize(frontCardW, frontCardH)
            }
            val bw = backW.takeIf { it > 0 } ?: win.decorView.width
            val bh = backH.takeIf { it > 0 } ?: win.decorView.height
            val nx = frontX + (frontCardW - bw) / 2
            val ny = frontY + (frontCardH - bh) / 2
            val lp = win.attributes
            if (lp.x != nx || lp.y != ny) {
                val dx = if (lastLagFrontX != Int.MIN_VALUE) (frontX - lastLagFrontX).toFloat() else 0f
                val dy = if (lastLagFrontY != Int.MIN_VALUE) (frontY - lastLagFrontY).toFloat() else 0f
                lastLagFrontX = frontX
                lastLagFrontY = frontY
                lp.x = nx
                lp.y = ny
                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                if (!OverlayDesignTokens.isReducedMotion() &&
                    layerEntries.isNotEmpty() &&
                    (abs(dx) > 0.5f || abs(dy) > 0.5f)
                ) {
                    val nowNanos = System.nanoTime()
                    val dtSec = if (lastLagEventNanos > 0L) {
                        ((nowNanos - lastLagEventNanos) / 1_000_000_000f).coerceIn(0.004f, 0.045f)
                    } else {
                        0.0083f
                    }
                    lastLagEventNanos = nowNanos
                    val maxLagPx = dp(9).toFloat()
                    if (lagSettling) {
                        val lead = layerEntries.last()
                        val leadFactor = 0.68f + lead.spec.depthIndex * 0.32f
                        currentLagX = (lead.lagHost.translationX / leadFactor).coerceIn(-maxLagPx, maxLagPx)
                        currentLagY = (lead.lagHost.translationY / leadFactor).coerceIn(-maxLagPx, maxLagPx)
                        lagSettling = false
                    }
                    val vx = dx / dtSec
                    val vy = dy / dtSec
                    val targetLagX = (-vx * 0.011f).coerceIn(-maxLagPx, maxLagPx)
                    val targetLagY = (-vy * 0.009f).coerceIn(-maxLagPx, maxLagPx)
                    val smooth = OverlayDesignTokens.dampFactor(lambda = 26f, dtSeconds = dtSec)
                    currentLagX += (targetLagX - currentLagX) * smooth
                    currentLagY += (targetLagY - currentLagY) * smooth
                    val tiltNudge = (currentLagX / maxLagPx) * 2.8f
                    // Apply drag-lag ONLY to outer lagHost so inner fanBody alpha/scale/kick is NEVER interrupted.
                    for (entry in layerEntries) {
                        val depthFactor = 0.68f + entry.spec.depthIndex * 0.32f
                        entry.lagAnimator?.cancel()
                        entry.lagAnimator = null
                        entry.lagHost.translationX = currentLagX * depthFactor
                        entry.lagHost.translationY = currentLagY * depthFactor
                        entry.lagHost.rotation = tiltNudge * depthFactor
                    }
                    mainHandler.removeCallbacks(lagSettleRunnable)
                    mainHandler.postDelayed(lagSettleRunnable, 32L)
                }
            }
            hasPendingPosition = false
        }

        fun animateScale(
            targetScale: Float,
            durationMs: Long = 110L,
            interpolator: TimeInterpolator? = null
        ) {
            currentScale = targetScale
            val root = backRoot ?: return
            val pw = backW.takeIf { it > 0 } ?: root.width
            val ph = backH.takeIf { it > 0 } ?: root.height
            if (pw > 0 && ph > 0) {
                root.pivotX = pw / 2f
                root.pivotY = ph / 2f
            }
            if (!isExiting && exitAnimator == null && enterAlphaAnimator?.isRunning != true && root.alpha < 0.999f) {
                root.alpha = 1f
            }
            scaleAnimator?.cancel()
            scaleAnimator = ObjectAnimator.ofPropertyValuesHolder(
                root,
                PropertyValuesHolder.ofFloat(View.SCALE_X, targetScale),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, targetScale)
            ).apply {
                duration = durationMs
                if (interpolator != null) this.interpolator = interpolator
                start()
            }
        }

        fun animateExit(
            targetScale: Float,
            targetAlpha: Float = 0f,
            shiftX: Int = 0,
            durationMs: Long = OverlayDesignTokens.CARD_EXIT_MS,
            interpolator: TimeInterpolator = OverlayDesignTokens.effectsExitInterpolator()
        ) {
            val dlg = backDialog ?: return
            val root = backRoot
            val win = dlg.window ?: return
            if (!dlg.isShowing || !win.decorView.isAttachedToWindow || OverlayDesignTokens.isReducedMotion()) {
                dismiss()
                return
            }
            mainHandler.removeCallbacks(lagSettleRunnable)
            enterAlphaAnimator?.cancel()
            enterAlphaAnimator = null
            scaleAnimator?.cancel()
            scaleAnimator = null
            val prevExit = exitAnimator
            exitAnimator = null
            prevExit?.cancel()
            isExiting = true
            if (root != null) {
                val pw = backW.takeIf { it > 0 } ?: root.width
                val ph = backH.takeIf { it > 0 } ?: root.height
                if (pw > 0 && ph > 0) {
                    root.pivotX = pw / 2f
                    root.pivotY = ph / 2f
                }
                root.animate().cancel()
                exitAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    root,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, targetScale),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, targetScale),
                    PropertyValuesHolder.ofFloat(View.TRANSLATION_X, shiftX.toFloat()),
                    PropertyValuesHolder.ofFloat(View.ALPHA, targetAlpha)
                ).apply {
                    duration = durationMs
                    this.interpolator = interpolator
                    addListener(object : AnimatorListenerAdapter() {
                        private var cancelled = false
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                            if (exitAnimator === animation) {
                                exitAnimator = null
                            }
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (exitAnimator === animation) {
                                exitAnimator = null
                            }
                            if (cancelled) return
                            if (targetAlpha <= 0.01f && backDialog === dlg) {
                                dismiss()
                            } else {
                                isExiting = false
                            }
                        }
                    })
                    start()
                }
            } else if (targetAlpha <= 0.01f && backDialog === dlg) {
                dismiss()
            } else {
                isExiting = false
            }
        }

        fun animateSuctionTo(
            targetCX: Int,
            targetCY: Int,
            targetScale: Float = 0.22f,
            durationMs: Long = OverlayDesignTokens.SUCTION_EXIT_MS,
            interpolator: TimeInterpolator = OverlayDesignTokens.effectsSuctionInterpolator()
        ) {
            val dlg = backDialog ?: return
            val root = backRoot
            val win = dlg.window ?: return
            if (!dlg.isShowing || !win.decorView.isAttachedToWindow || OverlayDesignTokens.isReducedMotion()) {
                dismiss()
                return
            }
            mainHandler.removeCallbacks(lagSettleRunnable)
            enterAlphaAnimator?.cancel()
            enterAlphaAnimator = null
            scaleAnimator?.cancel()
            scaleAnimator = null
            val prevExit = exitAnimator
            exitAnimator = null
            prevExit?.cancel()
            isExiting = true
            var startScaleX = 1f
            var startScaleY = 1f
            if (root != null) {
                val pw = backW.takeIf { it > 0 } ?: root.width
                val ph = backH.takeIf { it > 0 } ?: root.height
                if (pw > 0 && ph > 0) {
                    root.pivotX = pw / 2f
                    root.pivotY = ph / 2f
                }
                root.animate().cancel()
                startScaleX = root.scaleX
                startScaleY = root.scaleY
            }
            val startX = win.attributes.x
            val startY = win.attributes.y
            val startAlpha = win.attributes.alpha
            val bw = backW.takeIf { it > 0 } ?: win.decorView.width
            val bh = backH.takeIf { it > 0 } ?: win.decorView.height
            val endX = targetCX - bw / 2
            val endY = targetCY - bh / 2
            exitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
                this.interpolator = interpolator
                addUpdateListener { a ->
                    if (backDialog !== dlg || !dlg.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                    val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                    if (root != null) {
                        root.scaleX = startScaleX + (targetScale - startScaleX) * f
                        root.scaleY = startScaleY + (targetScale - startScaleY) * f
                    }
                    val lp = win.attributes
                    lp.x = (startX + (endX - startX) * f).roundToInt()
                    lp.y = (startY + (endY - startY) * f).roundToInt()
                    lp.alpha = (startAlpha * (1f - f * f)).coerceIn(0f, 1f)
                    runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (exitAnimator === animation) {
                            exitAnimator = null
                        }
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (exitAnimator === animation) {
                            exitAnimator = null
                        }
                        if (cancelled) return
                        if (backDialog === dlg) {
                            dismiss()
                        }
                    }
                })
                start()
            }
        }

        fun dismiss() {
            cancelAllLayerAnimators()
            resetDragLagState()
            isExiting = false
            val prevEnter = enterAlphaAnimator
            enterAlphaAnimator = null
            prevEnter?.cancel()
            val prevScale = scaleAnimator
            scaleAnimator = null
            prevScale?.cancel()
            val prevExit = exitAnimator
            exitAnimator = null
            prevExit?.cancel()
            hasPendingPosition = false
            isVisible = false
            activeCutoutEnabled = true
            layerEntries.clear()
            backRoot?.let { root ->
                root.animate().cancel()
                root.translationX = 0f
            }
            backDialog?.let { runCatching { it.dismiss() } }
            backDialog = null
            backRoot = null
            backW = 0
            backH = 0
            frontW = 0
            frontH = 0
            itemCount = 0
            contentKey = ""
            currentScale = 1f
        }
    }

    private inner class CutoutStackRootLayout(
        context: Context,
        initCutoutW: Int,
        initCutoutH: Int,
        private val cutoutRadiusPx: Float
    ) : FrameLayout(context) {
        private var cutoutW = initCutoutW
        private var cutoutH = initCutoutH
        private var cutoutEnabled = true
        private val cutoutPath = Path()
        private val cutoutRect = RectF()

        fun updateCutout(w: Int, h: Int, enabled: Boolean) {
            if ((w > 0 && h > 0 && (cutoutW != w || cutoutH != h)) || cutoutEnabled != enabled) {
                if (w > 0 && h > 0) {
                    cutoutW = w
                    cutoutH = h
                }
                cutoutEnabled = enabled
                invalidate()
            }
        }

        fun updateCutoutSize(w: Int, h: Int) {
            updateCutout(w, h, cutoutEnabled)
        }

        override fun dispatchDraw(canvas: Canvas) {
            val cw = (cutoutW - dp(2)).coerceAtLeast(0)
            val ch = (cutoutH - dp(2)).coerceAtLeast(0)
            if (cutoutEnabled && cw > 0 && ch > 0 && width > 0 && height > 0) {
                val left = (width - cw) / 2f
                val top = (height - ch) / 2f
                cutoutRect.set(left, top, left + cw, top + ch)
                cutoutPath.reset()
                cutoutPath.addRoundRect(cutoutRect, cutoutRadiusPx, cutoutRadiusPx, Path.Direction.CW)
                val save = canvas.save()
                canvas.clipOutPath(cutoutPath)
                super.dispatchDraw(canvas)
                canvas.restoreToCount(save)
            } else {
                super.dispatchDraw(canvas)
            }
        }
    }

    private fun lookupBlurredBackCardBitmap(
        path: String,
        blurRadiusPx: Float
    ): Bitmap? {
        val density = appContext.resources.displayMetrics.density
        val bucketKey = "$path@${(blurRadiusPx / density).roundToInt()}"
        return blurredBackThumbCache.get(bucketKey)?.takeIf { !it.isRecycled }
    }

    private fun loadBlurredBackThumbAsync(
        path: String,
        blurRadiusPx: Float,
        imageView: ImageView
    ) {
        val density = appContext.resources.displayMetrics.density
        val blurDp = (blurRadiusPx / density).roundToInt()
        val tagKey = "blur:$path@$blurDp"
        imageView.tag = tagKey
        val targetBucketPx = unifiedThumbPx()
        runCatching {
            workerExecutor.execute {
                val src = lookupCachedThumbnail(path, targetBucketPx)
                    ?: decodeThumbnailBitmap(path, targetBucketPx)?.also {
                        putCachedThumbnail("$path@$targetBucketPx", it)
                    }
                    ?: return@execute
                val outBmp = if (blurRadiusPx > 0f) {
                    createBlurredBackCardBitmap(path, src, blurRadiusPx)
                } else {
                    src
                }
                mainHandler.post {
                    if (imageView.tag == tagKey && !outBmp.isRecycled) {
                        imageView.setImageBitmap(outBmp)
                    }
                }
            }
        }
    }

    private fun createBlurredBackCardBitmap(
        path: String,
        src: Bitmap,
        blurRadiusPx: Float
    ): Bitmap {
        val density = appContext.resources.displayMetrics.density
        val bucketKey = "$path@${(blurRadiusPx / density).roundToInt()}"
        blurredBackThumbCache.get(bucketKey)?.takeIf { !it.isRecycled }?.let { return it }
        val maxSide = if (blurRadiusPx >= dp(3)) 42 else 56
        val srcW = src.width.coerceAtLeast(1)
        val srcH = src.height.coerceAtLeast(1)
        val ratio = srcW.toFloat() / srcH.toFloat()
        val dstW = (if (ratio >= 1f) maxSide else (maxSide * ratio).roundToInt()).coerceAtLeast(12)
        val dstH = (if (ratio >= 1f) (maxSide / ratio).roundToInt() else maxSide).coerceAtLeast(12)
        val scaled = runCatching {
            val argbSrc = if (src.config == Bitmap.Config.ARGB_8888) {
                src
            } else {
                src.copy(Bitmap.Config.ARGB_8888, false)
            }
            val s = Bitmap.createScaledBitmap(argbSrc, dstW, dstH, true)
            if (argbSrc !== src && argbSrc !== s) argbSrc.recycle()
            if (s.config == Bitmap.Config.ARGB_8888 && s.isMutable) {
                s
            } else {
                val copy = s.copy(Bitmap.Config.ARGB_8888, true)
                if (copy !== s) s.recycle()
                copy
            }
        }.getOrNull() ?: return src
        val w = scaled.width
        val h = scaled.height
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        val radius = if (blurRadiusPx >= dp(3)) 3 else 2
        boxBlurArgbPixels(pixels, w, h, radius)
        boxBlurArgbPixels(pixels, w, h, radius)
        scaled.setPixels(pixels, 0, w, 0, 0, w, h)
        blurredBackThumbCache.put(bucketKey, scaled)
        return scaled
    }

    private fun buildBackStackCardBody(
        item: StashItem?,
        cardW: Int,
        cardH: Int,
        isDark: Boolean,
        depthIndex: Int,
        contentBlurPx: Float = 0f
    ): View {
        val radiusPx = dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat()
        val visualSpec = resolveBackStackCardVisualSpec(isDark, depthIndex)
        val frame = FrameLayout(appContext).apply {
            clipChildren = true
            clipToPadding = true
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
                }
            }
        }
        val crispStrokeBorder = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = radiusPx
            setStroke(dp(1).coerceAtLeast(1), visualSpec.borderStrokeColor)
        }
        val combinedBorder = LayerDrawable(
            arrayOf(
                HyperMaterialHelper.createCardBorderDrawable(appContext, radiusPx, isDark),
                crispStrokeBorder
            )
        )
        if (item?.kind == StashItemKind.IMAGE && !item.imagePath.isNullOrBlank()) {
            val targetBucketPx = unifiedThumbPx()
            val backThumb = lookupCachedThumbnail(item.imagePath, targetBucketPx)
            val imgView = ImageView(appContext).apply {
                if (backThumb != null && !backThumb.isRecycled) {
                    setImageBitmap(backThumb)
                } else {
                    loadBlurredBackThumbAsync(item.imagePath, 0f, this)
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(cardW, cardH)
            }
            frame.background = GradientDrawable().apply {
                setColor(visualSpec.imageBaseFillColor)
                cornerRadius = radiusPx
            }
            frame.addView(imgView)

            frame.addView(
                View(appContext).apply {
                    background = GradientDrawable().apply {
                        setColor(visualSpec.imageDimScrimColor)
                        cornerRadius = radiusPx
                    }
                    layoutParams = FrameLayout.LayoutParams(cardW, cardH)
                }
            )
            frame.foreground = combinedBorder
        } else {
            frame.background = GradientDrawable().apply {
                setColor(visualSpec.textFillColor)
                cornerRadius = radiusPx
            }
            val labelText = when {
                item?.kind == StashItemKind.TEXT && item.text.isNotBlank() -> item.text.trim()
                item?.kind == StashItemKind.IMAGE -> "图片"
                else -> ""
            }
            if (labelText.isNotEmpty()) {
                val textView = TextView(appContext).apply {
                    text = labelText
                    setTextColor(
                        if (isDark) BackdropContrastResolver.LIGHT_TEXT_COLOR
                        else BackdropContrastResolver.DARK_TEXT_COLOR
                    )
                    alpha = visualSpec.textAlpha
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 4
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(15), dp(11), dp(15), dp(11))
                    layoutParams = FrameLayout.LayoutParams(cardW, cardH)
                }
                frame.addView(textView)
            }
            frame.foreground = combinedBorder
        }
        return frame
    }

    private fun buildBlurShadowLayer(
        width: Int,
        height: Int,
        blurPx: Float,
        color: Int,
        pad: Int
    ): ImageView {
        val totalW = width + pad * 2
        val totalH = height + pad * 2
        val cacheKey = "$width:$height:${blurPx.roundToInt()}:$color:$pad"
        val shadowBmp = blurShadowCache.get(cacheKey)?.takeIf { !it.isRecycled } ?: run {
            val scale = 0.5f
            val bmpW = (totalW * scale).roundToInt().coerceAtLeast(1)
            val bmpH = (totalH * scale).roundToInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                maskFilter = BlurMaskFilter((blurPx * scale).coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL)
            }
            val rect = RectF(
                pad * scale,
                pad * scale,
                (pad + width) * scale,
                (pad + height) * scale
            )
            val corner = dp(18) * scale
            canvas.drawRoundRect(rect, corner, corner, paint)
            blurShadowCache.put(cacheKey, bmp)
            bmp
        }
        return ImageView(appContext).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            setImageBitmap(shadowBmp)
            layoutParams = FrameLayout.LayoutParams(totalW, totalH, Gravity.CENTER)
        }
    }

    private fun applyGlassBadgeStyle(
        badge: TextView,
        useLightForeground: Boolean,
        onImage: Boolean = false
    ) {
        val fillColor: Int
        val strokeColor: Int
        val textColor: Int
        when {
            onImage -> {
                fillColor = Color.parseColor("#AD111827")
                strokeColor = Color.parseColor("#66FFFFFF")
                textColor = Color.parseColor("#FFFFFFFF")
            }
            useLightForeground -> {
                fillColor = Color.parseColor("#47FFFFFF")
                strokeColor = Color.parseColor("#66FFFFFF")
                textColor = Color.parseColor("#F5FFFFFF")
            }
            else -> {
                fillColor = Color.parseColor("#30111827")
                strokeColor = Color.parseColor("#38111827")
                textColor = Color.parseColor("#F2111827")
            }
        }
        badge.setTextColor(textColor)
        badge.background = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(999).toFloat()
            setStroke((0.75f * appContext.resources.displayMetrics.density).roundToInt().coerceAtLeast(1), strokeColor)
        }
    }

    private fun buildDragCountBadge(count: Int, isDark: Boolean, frameW: Int, pad: Int): TextView =
        TextView(appContext).apply {
            text = count.toString()
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            minWidth = dp(18)
            setPadding(dp(4), 0, dp(4), 0)
            applyGlassBadgeStyle(this, useLightForeground = isDark)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(18),
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = (pad + frameW - dp(12)).coerceAtLeast(0)
                topMargin = (pad - dp(5)).coerceAtLeast(0)
            }
        }

    private fun buildInlineDragCountBadge(
        count: Int,
        isDark: Boolean,
        onImage: Boolean = false
    ): TextView =
        TextView(appContext).apply {
            text = count.toString()
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            minWidth = dp(18)
            setPadding(dp(5), 0, dp(5), 0)
            applyGlassBadgeStyle(this, useLightForeground = isDark, onImage = onImage)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(18),
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(8)
                marginEnd = dp(8)
            }
        }

    fun createGlassCountBadge(count: Int, isDark: Boolean, onImage: Boolean = false): TextView =
        buildInlineDragCountBadge(count, isDark, onImage = onImage)

    fun updateGlassCountBadgeTheme(
        badge: TextView,
        useLightForeground: Boolean,
        onImage: Boolean = false
    ) {
        applyGlassBadgeStyle(badge, useLightForeground = useLightForeground, onImage = onImage)
    }

    fun prepareMultiCollectBackStackWindow() {
        multiCollectFannedStack.prepareWindowSlot()
    }

    fun showMultiCollectBackStack(
        backItems: List<StashItem>,
        totalItemCount: Int,
        frontCardW: Int,
        frontCardH: Int,
        frontX: Int,
        frontY: Int,
        isDark: Boolean,
        initialScale: Float? = null,
        enableCenterCutout: Boolean = true,
        animateFanIn: Boolean = false
    ) {
        multiCollectFannedStack.show(
            backItems = backItems,
            totalItemCount = totalItemCount,
            frontCardW = frontCardW,
            frontCardH = frontCardH,
            frontX = frontX,
            frontY = frontY,
            isDark = isDark,
            initialScale = initialScale,
            animateFanIn = animateFanIn,
            startHiddenForWarmup = false,
            enableCenterCutout = enableCenterCutout
        )
    }

    fun animateMultiCollectBackStackScale(
        targetScale: Float,
        durationMs: Long = 110L,
        interpolator: TimeInterpolator? = null
    ) {
        multiCollectFannedStack.animateScale(targetScale, durationMs, interpolator)
    }

    fun animateMultiCollectBackStackExit(
        targetScale: Float,
        targetAlpha: Float = 0f,
        shiftX: Int = 0,
        durationMs: Long = OverlayDesignTokens.CARD_EXIT_MS,
        interpolator: TimeInterpolator = OverlayDesignTokens.effectsExitInterpolator()
    ) {
        multiCollectFannedStack.animateExit(targetScale, targetAlpha, shiftX, durationMs, interpolator)
    }

    fun animateMultiCollectBackStackSuctionTo(
        targetCX: Int,
        targetCY: Int,
        durationMs: Long = OverlayDesignTokens.SUCTION_EXIT_MS
    ) {
        multiCollectFannedStack.animateSuctionTo(targetCX, targetCY, 0.18f, durationMs)
    }

    fun updateMultiCollectBackStackPosition(frontX: Int, frontY: Int, frontW: Int, frontH: Int) {
        multiCollectFannedStack.updatePosition(frontX, frontY, frontW, frontH)
    }

    fun updateMultiCollectBackStackTheme(isDark: Boolean) {
        multiCollectFannedStack.updateTheme(isDark)
    }

    fun dismissMultiCollectBackStack() {
        multiCollectFannedStack.dismiss()
    }

    private fun startStashDragCardLumaWatch(
        cardX: Int,
        cardY: Int,
        cardW: Int,
        cardH: Int,
        onFirstSample: (() -> Unit)? = null
    ) {
        if (onFirstSample != null) {
            pendingFirstSampleCallback = onFirstSample
        }
        LiveBackdropLumaClient.watch(
            context = appContext,
            watchId = LiveBackdropLumaClient.WATCH_STASH_DRAG_CARD,
            rect = Rect(cardX, cardY, cardX + cardW, cardY + cardH),
            stopWindowTitle = "HyperHaloStashDragCard",
            minIntervalMs = 120L
        ) { luma ->
            val tv = stashDragTextView ?: return@watch
            val useLight = BackdropContrastResolver.resolveUseLightText(
                backdropLuma = luma,
                isDarkTheme = panelIsDark,
                currentlyLightText = stashDragTextUseLight
            )
            val isFirstReveal = !stashDragRevealed
            if (!isFirstReveal && useLight == stashDragTextUseLight) return@watch
            stashDragTextUseLight = useLight
            stashDragBadgeView?.let { badge ->
                applyGlassBadgeStyle(badge, useLightForeground = useLight, onImage = false)
            }
            stashDragFannedStack.updateTheme(isDark = useLight)
            val targetColor = if (useLight) {
                BackdropContrastResolver.LIGHT_TEXT_COLOR
            } else {
                BackdropContrastResolver.DARK_TEXT_COLOR
            }
            val targetShadow = if (useLight) {
                BackdropContrastResolver.LIGHT_TEXT_SHADOW
            } else {
                BackdropContrastResolver.DARK_TEXT_SHADOW
            }
            tv.setShadowLayer(dp(2).toFloat(), 0f, 0f, targetShadow)
            stashDragTextColorAnim?.cancel()
            if (isFirstReveal) {
                tv.setTextColor(targetColor)
                val cb = pendingFirstSampleCallback
                pendingFirstSampleCallback = null
                cb?.invoke()
            } else {
                stashDragTextColorAnim = ValueAnimator.ofArgb(tv.currentTextColor, targetColor).apply {
                    duration = OverlayDesignTokens.CONTRAST_FADE_MS
                    interpolator = OverlayDesignTokens.effectsHoverInterpolator()
                    addUpdateListener { anim -> tv.setTextColor(anim.animatedValue as Int) }
                    start()
                }
            }
        }
    }

    private fun settleLiveDragCardTilt() {
        mainHandler.removeCallbacks(stashDragTiltSettleRunnable)
        stashDragLastTiltX = Int.MIN_VALUE
        stashDragLastTiltNanos = 0L
        stashDragTiltDeg = 0f
        if (stashDragIsWindowGlass) return
        val card = stashDragCardView ?: return
        if (abs(card.rotation) <= 0.05f) {
            card.rotation = 0f
            return
        }
        stashDragTiltAnimator?.cancel()
        if (OverlayDesignTokens.isReducedMotion()) {
            card.rotation = 0f
            return
        }
        stashDragTiltAnimator = ObjectAnimator.ofFloat(card, View.ROTATION, 0f).apply {
            duration = OverlayDesignTokens.REFLOW_MS
            interpolator = OverlayDesignTokens.spatialCriticallyDampedSpring()
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (stashDragTiltAnimator === animation) stashDragTiltAnimator = null
                }
            })
            start()
        }
    }

    fun updateLiveDragCardPosition(
        rawX: Float,
        rawY: Float,
        hoveringDock: Boolean,
        magneticPullX: Float = 0f,
        magneticPullY: Float = 0f
    ) {
        if (nativeDragInFlight) {
            armNativeDragWatchdog()
        }
        pendingDragRawX = rawX
        pendingDragRawY = rawY
        pendingDragHoverDock = hoveringDock
        pendingDragMagPullX = magneticPullX
        pendingDragMagPullY = magneticPullY
        if (!dragFrameScheduled) {
            dragFrameScheduled = true
            choreographer.postFrameCallback(dragFrameCallback)
        }
    }

    private fun applyLiveDragCardPosition(
        rawX: Float,
        rawY: Float,
        hoveringDock: Boolean,
        magneticPullX: Float,
        magneticPullY: Float,
        frameTimeNanos: Long
    ): Boolean {
        if (liveDragCardExiting) return false
        lastLiveDragRawX = rawX
        lastLiveDragRawY = rawY
        val dlg = stashDragDialog ?: return false
        val win = dlg.window ?: return false
        if (!dlg.isShowing || !win.decorView.isAttachedToWindow) return false
        val w = win.decorView.width.takeIf { it > 0 } ?: stashDragW
        val h = win.decorView.height.takeIf { it > 0 } ?: stashDragH
        stashDragW = w
        stashDragH = h

        val pad = if (stashDragIsWindowGlass) 0 else dp(18)
        val visW = (w - pad * 2).coerceAtLeast(dp(56))
        val visH = (h - pad * 2).coerceAtLeast(dp(44))

        if (!stashDragMovedPastSlop) {
            if (stashDragStartRawX.isNaN() || stashDragStartRawY.isNaN()) {
                stashDragStartRawX = rawX
                stashDragStartRawY = rawY
            } else {
                val slop = ViewConfiguration.get(appContext).scaledTouchSlop.toFloat().coerceAtLeast(dp(8).toFloat())
                if (hypot(rawX - stashDragStartRawX, rawY - stashDragStartRawY) >= slop) {
                    stashDragMovedPastSlop = true
                }
            }
        }

        val baseX = rawX - w / 2f
        val baseY = rawY - h / 2f
        stashDragTargetPullX = if (stashDragMovedPastSlop && hoveringDock) magneticPullX else 0f
        stashDragTargetPullY = if (stashDragMovedPastSlop && hoveringDock) magneticPullY else 0f

        var offsetsAnimating = false
        val pullDeltaX = abs(stashDragTargetPullX - stashDragCurrentPullX)
        val pullDeltaY = abs(stashDragTargetPullY - stashDragCurrentPullY)
        if (OverlayDesignTokens.isReducedMotion() || (pullDeltaX <= 0.5f && pullDeltaY <= 0.5f)) {
            stashDragCurrentPullX = stashDragTargetPullX
            stashDragCurrentPullY = stashDragTargetPullY
            stashDragMotionLastFrameNanos = 0L
        } else {
            val dtSec = if (stashDragMotionLastFrameNanos <= 0L || frameTimeNanos <= stashDragMotionLastFrameNanos) {
                1f / 120f
            } else {
                ((frameTimeNanos - stashDragMotionLastFrameNanos).coerceIn(1_000_000L, 40_000_000L)) / 1_000_000_000f
            }
            stashDragMotionLastFrameNanos = frameTimeNanos
            val pullBlend = OverlayDesignTokens.dampFactor(22f, dtSec)
            fun chase(cur: Float, target: Float, blend: Float): Pair<Float, Boolean> {
                val diff = target - cur
                return if (abs(diff) <= 0.5f) target to false else (cur + diff * blend) to true
            }
            val (nextPullX, pullXMoving) = chase(stashDragCurrentPullX, stashDragTargetPullX, pullBlend)
            val (nextPullY, pullYMoving) = chase(stashDragCurrentPullY, stashDragTargetPullY, pullBlend)
            stashDragCurrentPullX = nextPullX
            stashDragCurrentPullY = nextPullY
            offsetsAnimating = pullXMoving || pullYMoving
            if (!offsetsAnimating) {
                stashDragMotionLastFrameNanos = 0L
            }
        }

        val nx = (baseX + stashDragCurrentPullX).roundToInt()
        val ny = (baseY + stashDragCurrentPullY).roundToInt()
        val lp = win.attributes
        if (lp.x != nx || lp.y != ny) {
            val prevX = lp.x
            lp.x = nx
            lp.y = ny
            runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
            if (!stashDragIsWindowGlass && !OverlayDesignTokens.isReducedMotion()) {
                stashDragCardView?.let { card ->
                    stashDragTiltAnimator?.cancel()
                    stashDragTiltAnimator = null
                    val dtSec = if (stashDragLastTiltNanos > 0L && frameTimeNanos > stashDragLastTiltNanos) {
                        ((frameTimeNanos - stashDragLastTiltNanos) / 1_000_000_000f).coerceIn(0.004f, 0.05f)
                    } else {
                        1f / 120f
                    }
                    stashDragLastTiltNanos = frameTimeNanos
                    val dx = if (stashDragLastTiltX != Int.MIN_VALUE) (nx - stashDragLastTiltX).toFloat() else (nx - prevX).toFloat()
                    stashDragLastTiltX = nx
                    if (abs(dx) > 1.0f) {
                        val vx = dx / dtSec
                        val targetTilt = (vx * 0.0040f).coerceIn(-5.5f, 5.5f)
                        val blend = OverlayDesignTokens.dampFactor(24f, dtSec)
                        stashDragTiltDeg = card.rotation + (targetTilt - card.rotation) * blend
                        card.rotation = stashDragTiltDeg
                        mainHandler.removeCallbacks(stashDragTiltSettleRunnable)
                        mainHandler.postDelayed(stashDragTiltSettleRunnable, 48L)
                    }
                }
            }
            if (stashDragTextView != null) {
                startStashDragCardLumaWatch(nx, ny, w, h)
            }
            stashDragFannedStack.updatePosition(nx + pad, ny + pad, visW, visH)
        }
        if (hoveringDock != stashDragHoveringDock) {
            stashDragHoveringDock = hoveringDock
            val scaleTarget = if (stashDragIsWindowGlass) {
                HyperMaterialHelper.resolveScaleTargetView(win)
            } else {
                stashDragCardView
            }
            val interp = OverlayDesignTokens.spatialSnappySpring()
            val s = if (stashDragIsWindowGlass) {
                if (hoveringDock) 0.88f else 1f
            } else {
                if (hoveringDock) 0.78f else 1.05f
            }
            if (scaleTarget != null) {
                scaleTarget.resetPivot()
                scaleTarget.animate().cancel()
                scaleTarget.animate()
                    .scaleX(s)
                    .scaleY(s)
                    .setDuration(OverlayDesignTokens.HOVER_MS)
                    .setInterpolator(interp)
                    .start()
            }
            stashDragFannedStack.animateScale(s, OverlayDesignTokens.HOVER_MS, interp)
        }
        return offsetsAnimating
    }

    fun animateLiveDragCardSuctionTo(
        targetCX: Int,
        targetCY: Int,
        durationMs: Long = 125L,
        onEnd: () -> Unit
    ) {
        liveDragCardExiting = true
        stashDragRevealed = true
        pendingStashDragRevealRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStashDragRevealRunnable = null
        pendingFirstSampleCallback = null
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_STASH_DRAG_CARD)
        val dlg = stashDragDialog
        val win = dlg?.window
        if (dlg == null || win == null || !dlg.isShowing || !win.decorView.isAttachedToWindow) {
            animatePanelOut(durationMs) { onEnd() }
            return
        }
        if (dragFrameScheduled) {
            choreographer.removeFrameCallback(dragFrameCallback)
            dragFrameScheduled = false
        }
        mainHandler.removeCallbacks(stashDragTiltSettleRunnable)
        stashDragTiltAnimator?.cancel()
        stashDragTiltAnimator = null
        liveDragExitAnimator?.cancel()

        val frontW = win.decorView.width.takeIf { it > 0 } ?: stashDragW
        val frontH = win.decorView.height.takeIf { it > 0 } ?: stashDragH
        val startX = win.attributes.x
        val startY = win.attributes.y
        val startAlpha = win.attributes.alpha
        val endX = targetCX - frontW / 2
        val endY = targetCY - frontH / 2
        val interp = OverlayDesignTokens.effectsSuctionInterpolator()

        val scaleTarget = if (stashDragIsWindowGlass) {
            HyperMaterialHelper.resolveScaleTargetView(win)
        } else {
            stashDragCardView
        }
        scaleTarget?.let { st ->
            st.resetPivot()
            st.animate().cancel()
            st.animate()
                .scaleX(0.22f)
                .scaleY(0.22f)
                .setDuration(durationMs)
                .setInterpolator(interp)
                .start()
        }
        stashDragFannedStack.animateSuctionTo(targetCX, targetCY, 0.22f, durationMs, interp)
        liveDragExitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = interp
            addUpdateListener { anim ->
                val f = (anim.animatedValue as Float).coerceIn(0f, 1f)
                if (stashDragDialog === dlg && dlg.isShowing && win.decorView.isAttachedToWindow) {
                    val lp = win.attributes
                    lp.x = (startX + (endX - startX) * f).roundToInt()
                    lp.y = (startY + (endY - startY) * f).roundToInt()
                    lp.alpha = (startAlpha * (1f - f * f)).coerceIn(0f, 1f)
                    runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    dismissPanelImmediate()
                    onEnd()
                }
            })
            start()
        }
    }

    private fun animateLiveDragCardAcceptedExit(onEnd: () -> Unit) {
        liveDragCardExiting = true
        stashDragRevealed = true
        if (dragFrameScheduled) {
            choreographer.removeFrameCallback(dragFrameCallback)
            dragFrameScheduled = false
        }
        mainHandler.removeCallbacks(stashDragTiltSettleRunnable)
        stashDragTiltAnimator?.cancel()
        stashDragTiltAnimator = null
        pendingStashDragRevealRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStashDragRevealRunnable = null
        pendingFirstSampleCallback = null
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_STASH_DRAG_CARD)
        val dlg = stashDragDialog
        val win = dlg?.window
        if (dlg == null || win == null || !dlg.isShowing || !win.decorView.isAttachedToWindow) {
            dismissPanelImmediate()
            onEnd()
            return
        }
        val prevExit = liveDragExitAnimator
        liveDragExitAnimator = null
        prevExit?.cancel()
        val durationMs = OverlayDesignTokens.CARD_EXIT_MS
        val interp = OverlayDesignTokens.effectsExitInterpolator()
        if (stashDragDialog != null) {
            val scaleTarget = if (stashDragIsWindowGlass) {
                HyperMaterialHelper.resolveScaleTargetView(win)
            } else {
                stashDragCardView
            }
            scaleTarget?.animate()?.cancel()
            scaleTarget?.animate()
                ?.setStartDelay(0L)
                ?.scaleX(0.74f)
                ?.scaleY(0.74f)
                ?.setDuration(durationMs)
                ?.setInterpolator(interp)
                ?.start()
        }
        stashDragFannedStack.animateExit(0.74f, 0f, 0, durationMs, interp)
        val startAlpha = win.attributes.alpha
        liveDragExitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = interp
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                if (stashDragDialog === dlg && dlg.isShowing && win.decorView.isAttachedToWindow) {
                    val lp = win.attributes
                    lp.alpha = startAlpha * (1f - f)
                    runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    dismissPanelImmediate()
                    onEnd()
                }
            })
            start()
        }
    }

    private fun restorePanelAfterEmptyDrop(session: NativeDragSession) {
        nativeDragInFlight = false
        activeDragSession = null
        dropConsumedByDock = false
        onEmptyDropRestore?.invoke()

        val dlg = panelDialog
        val root = panelRoot
        val win = dlg?.window
        if (dlg != null && root != null && win != null && dlg.isShowing) {
            panelOpen = true
            val lp = win.attributes
            configureEdgeToEdgeOverlay(lp)
            lp.width = panelTargetW
            lp.height = panelTargetH
            lp.x = panelTargetX
            lp.y = panelTargetY
            lp.alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            runCatching {
                windowManager?.updateViewLayout(win.decorView, lp)
                win.decorView.invalidateOutline()
            }
            root.scaleX = 0.94f
            root.scaleY = 0.94f
            root.animate().cancel()
            root.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(OverlayDesignTokens.REFLOW_MS)
                .setInterpolator(OverlayDesignTokens.spatialStandardSpring())
                .start()
            panelWindowAnimator?.cancel()
            panelWindowAnimator = ValueAnimator.ofFloat(HyperMaterialHelper.WARMUP_HIDDEN_ALPHA, 1f).apply {
                duration = OverlayDesignTokens.REFLOW_MS
                interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                addUpdateListener { anim ->
                    if (panelDialog !== dlg || !dlg.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                    val ulp = win.attributes
                    ulp.alpha = anim.animatedValue as Float
                    runCatching { windowManager?.updateViewLayout(win.decorView, ulp) }
                }
                start()
            }
            val rowInterp = OverlayDesignTokens.spatialStandardSpring()
            for ((id, rowView) in itemRowViews) {
                val targetScale = if (id in selectedIds) 1.02f else 1f
                rowView.animate().cancel()
                rowView.animate()
                    .translationX(0f)
                    .translationY(0f)
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .alpha(1f)
                    .setDuration(OverlayDesignTokens.REFLOW_MS)
                    .setInterpolator(rowInterp)
                    .start()
            }
        } else {
            onPanelDismissAll?.invoke()
            dismissLiveGlassDragCard()
            return
        }

        // Fly the live drag card + collapsed back stack smoothly back into the restored panel center.
        liveDragCardExiting = true
        stashDragRevealed = true
        pendingStashDragRevealRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStashDragRevealRunnable = null
        pendingFirstSampleCallback = null
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_STASH_DRAG_CARD)
        val dragDlg = stashDragDialog
        val dragWin = dragDlg?.window
        if (dragDlg == null || dragWin == null || !dragDlg.isShowing || !dragWin.decorView.isAttachedToWindow) {
            dismissLiveGlassDragCard()
            return
        }
        if (dragFrameScheduled) {
            choreographer.removeFrameCallback(dragFrameCallback)
            dragFrameScheduled = false
        }
        mainHandler.removeCallbacks(stashDragTiltSettleRunnable)
        stashDragTiltAnimator?.cancel()
        stashDragTiltAnimator = null
        liveDragExitAnimator?.cancel()

        val destCX = panelTargetX + panelTargetW / 2
        val destCY = panelTargetY + panelTargetH / 2
        val frontW = dragWin.decorView.width.takeIf { it > 0 } ?: stashDragW
        val frontH = dragWin.decorView.height.takeIf { it > 0 } ?: stashDragH
        val startX = dragWin.attributes.x
        val startY = dragWin.attributes.y
        val startAlpha = dragWin.attributes.alpha
        val endX = destCX - frontW / 2
        val endY = destCY - frontH / 2

        val durationMs = 210L
        val scaleTarget = if (stashDragIsWindowGlass) {
            HyperMaterialHelper.resolveScaleTargetView(dragWin)
        } else {
            stashDragCardView
        }
        scaleTarget?.animate()?.cancel()
        scaleTarget?.animate()
            ?.scaleX(0.65f)
            ?.scaleY(0.65f)
            ?.setDuration(durationMs)
            ?.setInterpolator(enterInterpolator)
            ?.start()
        stashDragFannedStack.animateSuctionTo(destCX, destCY, 0.65f, 180L, enterInterpolator)
        liveDragExitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = enterInterpolator
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                if (stashDragDialog === dragDlg && dragDlg.isShowing && dragWin.decorView.isAttachedToWindow) {
                    val lp = dragWin.attributes
                    lp.x = (startX + (endX - startX) * f).roundToInt()
                    lp.y = (startY + (endY - startY) * f).roundToInt()
                    lp.alpha = startAlpha * (1f - f)
                    runCatching { windowManager?.updateViewLayout(dragWin.decorView, lp) }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    dismissLiveGlassDragCard()
                }
            })
            start()
        }
    }

    private fun dismissLiveGlassDragCard() {
        mainHandler.removeCallbacks(stashDragTiltSettleRunnable)
        stashDragTiltAnimator?.cancel()
        stashDragTiltAnimator = null
        stashDragLastTiltX = Int.MIN_VALUE
        stashDragLastTiltNanos = 0L
        stashDragTiltDeg = 0f
        stashDragStartRawX = Float.NaN
        stashDragStartRawY = Float.NaN
        stashDragMovedPastSlop = false
        stashDragCurrentPullX = 0f
        stashDragCurrentPullY = 0f
        stashDragTargetPullX = 0f
        stashDragTargetPullY = 0f
        stashDragMotionLastFrameNanos = 0L
        pendingDragMagPullX = 0f
        pendingDragMagPullY = 0f
        pendingStashDragRevealRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStashDragRevealRunnable = null
        pendingFirstSampleCallback = null
        val prevExit = liveDragExitAnimator
        liveDragExitAnimator = null
        prevExit?.cancel()
        stashDragRevealed = false
        liveDragCardExiting = false
        if (dragFrameScheduled) {
            choreographer.removeFrameCallback(dragFrameCallback)
            dragFrameScheduled = false
        }
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_STASH_DRAG_CARD)
        stashDragTextColorAnim?.cancel()
        stashDragTextColorAnim = null
        stashDragCardView?.animate()?.cancel()
        stashDragFannedStack.dismiss()
        stashDragDialog?.let { runCatching { it.dismiss() } }
        stashDragDialog = null
        stashDragCardView = null
        stashDragTextView = null
        stashDragBadgeView = null
        stashDragTextUseLight = null
        stashDragIsWindowGlass = false
        stashDragW = 0
        stashDragH = 0
        lastLiveDragRawX = -1f
        lastLiveDragRawY = -1f
        stashDragHoveringDock = false
    }

    private fun armNativeDragWatchdog() {
        cancelNativeDragWatchdog()
        val watchdog = Runnable {
            pendingNativeDragWatchdog = null
            if (nativeDragInFlight) {
                DiagnosticLogger.w("TransferStation", "nativeDragInFlight watchdog timeout; forcing drag end recovery")
                handleNativeDragEnded(nativeResultAccepted = false)
            }
        }
        pendingNativeDragWatchdog = watchdog
        mainHandler.postDelayed(watchdog, nativeDragWatchdogMs)
    }

    private fun cancelNativeDragWatchdog() {
        pendingNativeDragWatchdog?.let { mainHandler.removeCallbacks(it) }
        pendingNativeDragWatchdog = null
    }

    private fun handleNativeDragEnded(nativeResultAccepted: Boolean) {
        cancelNativeDragWatchdog()
        releaseActiveDragPinnedPaths()
        val session = activeDragSession
        val consumedByDock = dropConsumedByDock
        val completeCallback = onNativeDragComplete
        val pendingDockResolver = onResolvePendingDockDrop
        val dragTokens = activeDragLeaseTokens
        activeDragLeaseTokens = emptyList()

        // If already dropped on a Dock icon, let the Dock drop suction animation own teardown.
        if (consumedByDock) {
            if (dragTokens.isNotEmpty()) {
                HyperFreeformLauncher.releaseTempMediaLeases(
                    appContext,
                    dragTokens,
                    extendTtlMs = TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS
                )
            }
            return
        }

        if (session != null) {
            val handledByPendingDock = pendingDockResolver?.invoke(session) == true
            if (handledByPendingDock) {
                if (dragTokens.isNotEmpty()) {
                    HyperFreeformLauncher.releaseTempMediaLeases(
                        appContext,
                        dragTokens,
                        extendTtlMs = TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS
                    )
                }
                return
            }
            if (nativeResultAccepted) {
                if (dragTokens.isNotEmpty()) {
                    HyperFreeformLauncher.releaseTempMediaLeases(
                        appContext,
                        dragTokens,
                        extendTtlMs = TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS
                    )
                }
                TransferStationStore.removeByIds(appContext, session.itemIds)
                animateLiveDragCardAcceptedExit {
                    completeCallback?.invoke()
                }
                return
            }
            // Empty drop: keep items in Transfer Station with a distinct settle-back fade & light tick
            if (dragTokens.isNotEmpty()) {
                HyperFreeformLauncher.releaseTempMediaLeases(
                    appContext,
                    dragTokens,
                    extendTtlMs = TempMediaLeaseManager.CANCELED_DROP_TTL_MS
                )
            }
            nativeDragInFlight = false
            activeDragSession = null
            dropConsumedByDock = false
            animateLiveDragCardCanceledExit {
                completeCallback?.invoke()
            }
            return
        }

        if (dragTokens.isNotEmpty()) {
            HyperFreeformLauncher.releaseTempMediaLeases(
                appContext,
                dragTokens,
                extendTtlMs = TempMediaLeaseManager.CANCELED_DROP_TTL_MS
            )
        }
        dismissPanelImmediate()
        completeCallback?.invoke()
    }

    private fun buildDragClipData(items: List<StashItem>, targetPkg: String): ClipData? {
        val imageItems = items.filter { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
        val mergedText = TransferStationStore.mergeTexts(items)

        if (imageItems.isEmpty()) {
            if (mergedText.isBlank()) return null
            return ClipData.newPlainText("HyperHaloStash", mergedText)
        }

        val uris = mutableListOf<Pair<Uri, String>>()
        val tokens = mutableListOf<TempMediaLeaseManager.LeaseToken>()
        val pinnedFiles = mutableListOf<String>()
        for (img in imageItems) {
            val originalPath = img.imagePath!!
            val staged = stagedDragFiles[originalPath]?.takeIf { it.exists() && it.length() > 0L }
            val file = staged ?: File(originalPath)
            if (!file.exists() || file.length() <= 0L) continue
            val fmt = cachedFileFormats[file.absolutePath]
                ?: cachedFileFormats[originalPath]
                ?: inferFormatWithoutDiskIo(img, file)
            val triple = HyperFreeformLauncher.prepareShareableUriWithLease(
                context = appContext,
                file = file,
                format = fmt,
                targetPkg = targetPkg,
                payloadType = img.payloadType,
                leasePurpose = TempMediaLeaseManager.LeasePurpose.DRAG_ACTIVE,
                preferFileProviderOnly = true,
                allowBlockingTranscode = false
            ) ?: continue
            uris += (triple.first to triple.second)
            triple.third?.let { tokens += it }
            pinnedFiles += file.absolutePath
            triple.first.lastPathSegment?.takeIf { it.isNotBlank() }?.let { pinnedFiles += it }
        }
        if (uris.isEmpty()) {
            return if (mergedText.isNotBlank()) ClipData.newPlainText("HyperHaloStash", mergedText) else null
        }
        releaseActiveDragPinnedPaths()
        if (pinnedFiles.isNotEmpty()) {
            activeDragPinnedPaths = pinnedFiles
            PortalBridgeProvider.retainActiveCapturePaths(pinnedFiles)
        }

        val grantPkgs = resolveDragGrantPackages(targetPkg)
        if (grantPkgs.isNotEmpty()) {
            for ((uri, _) in uris) {
                for (pkg in grantPkgs) {
                    runCatching {
                        appContext.grantUriPermission(
                            pkg,
                            uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }.onFailure { err ->
                        DiagnosticLogger.w(
                            "TransferStation",
                            "grantUriPermission failed pkg=$pkg uri=$uri err=${err.message}"
                        )
                    }
                }
            }
        }

        val mimeTypes = buildDragMimeTypes(
            hasText = mergedText.isNotBlank(),
            imageMimes = uris.map { it.second }
        )
        val desc = ClipDescription("HyperHaloStash", mimeTypes)
        val entries = buildDragClipEntries(
            uris = uris.map { it.first },
            mergedText = mergedText
        )
        val clipItems = entries.map { entry ->
            if (entry.uri != null) {
                ClipData.Item(entry.uri)
            } else {
                ClipData.Item(entry.text)
            }
        }
        val clip = ClipData(desc, clipItems.first())
        for (i in 1 until clipItems.size) {
            clip.addItem(clipItems[i])
        }
        val authorities = uris.mapNotNull { it.first.authority }.distinct().joinToString(",")
        activeDragLeaseTokens = tokens
        DiagnosticLogger.i(
            "TransferStation",
            "drag ClipData built items=${clip.itemCount} target=$targetPkg grants=${grantPkgs.joinToString(",")} mimes=${mimeTypes.joinToString(",")} uriAuthorities=$authorities leases=${tokens.size}"
        )
        return clip
    }

    private fun measurePanelSize(maxPanelW: Int, screenH: Int): Pair<Int, Int> {
        val list = panelListLayout ?: return maxPanelW to dp(240)
        list.measure(
            View.MeasureSpec.makeMeasureSpec(maxPanelW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val headerAndFooterReserve = dp(92)
        val maxH = max(panelDockRefH.coerceAtLeast((screenH * 0.44f).toInt()), dp(220))
            .coerceAtMost((screenH * 0.62f).toInt())
        val targetH = (list.measuredHeight + headerAndFooterReserve).coerceIn(dp(156), maxH)
        return maxPanelW to targetH
    }

    private fun relayoutOpenPanel(animate: Boolean = true) {
        val dlg = panelDialog ?: return
        val win = dlg.window ?: return
        if (!dlg.isShowing) return
        val bounds = realScreenBounds()
        val maxPanelW = (bounds.width() - dp(28)).coerceIn(dp(232), dp(308))
        val (panelW, panelH) = measurePanelSize(maxPanelW, bounds.height())
        val targetX = if (panelSide == PortalSide.RIGHT) {
            bounds.width() - dp(14) - panelW
        } else {
            dp(14)
        }
        val safeMetrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val minTopY = safeMetrics.topInset + dp(8)
        val maxTopY = (bounds.height() - safeMetrics.bottomInset - dp(8) - panelH).coerceAtLeast(minTopY)
        val targetY = (panelDockCenterY - panelH / 2).coerceIn(minTopY, maxTopY)
        panelTargetX = targetX
        panelTargetY = targetY
        panelTargetW = panelW
        panelTargetH = panelH

        val lp = win.attributes
        configureEdgeToEdgeOverlay(lp)
        val prevW = lp.width
        val prevH = lp.height
        val sizeChanged = prevW != panelW || prevH != panelH
        if (lp.x == targetX && lp.y == targetY && !sizeChanged) {
            return
        }
        panelWindowAnimator?.cancel()
        panelWindowAnimator = null
        if (sizeChanged) {
            // NEVER animate lp.width/lp.height frame-by-frame on a HyperOS PassBlur glass window!
            // Commit final size+position in ONE atomic updateViewLayout so BufferQueue/PassBlur
            // does not tear down every frame; surviving rows get buttery 120Hz GPU FLIP reflow.
            lp.x = targetX
            lp.y = targetY
            lp.width = panelW
            lp.height = panelH
            runCatching {
                windowManager?.updateViewLayout(win.decorView, lp)
                win.decorView.invalidateOutline()
            }.onFailure {
                win.setLayout(panelW, panelH)
            }
            // Coalesce PassBlur re-application so rapid consecutive deletes only refresh glass ONCE.
            pendingPanelGlassBlurRunnable?.let { mainHandler.removeCallbacks(it) }
            val blurTask = Runnable {
                pendingPanelGlassBlurRunnable = null
                if (panelOpen && panelDialog === dlg && dlg.isShowing) {
                    runCatching {
                        HyperMaterialHelper.applyWindowGlassBlur(
                            appContext,
                            win,
                            dp(OverlayDesignTokens.PANEL_RADIUS_DP).toFloat(),
                            panelIsDark,
                            HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
                        )
                    }
                }
            }
            pendingPanelGlassBlurRunnable = blurTask
            mainHandler.postDelayed(blurTask, 120L)
        } else if (animate && !OverlayDesignTokens.isReducedMotion()) {
            // Position-only slide (same width/height) does not reallocate PassBlur buffers.
            val startX = lp.x
            val startY = lp.y
            panelWindowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = OverlayDesignTokens.REFLOW_MS
                interpolator = OverlayDesignTokens.spatialStandardSpring()
                addUpdateListener { anim ->
                    if (!panelOpen || panelDialog !== dlg || !dlg.isShowing || !win.decorView.isAttachedToWindow) {
                        return@addUpdateListener
                    }
                    val f = anim.animatedValue as Float
                    val cur = win.attributes
                    cur.x = (startX + (targetX - startX) * f).roundToInt()
                    cur.y = (startY + (targetY - startY) * f).roundToInt()
                    runCatching { windowManager?.updateViewLayout(win.decorView, cur) }
                }
                start()
            }
        } else {
            lp.x = targetX
            lp.y = targetY
            runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
        }
    }

    private fun animateLiveDragCardCanceledExit(onEnd: () -> Unit) {
        liveDragCardExiting = true
        stashDragRevealed = true
        if (dragFrameScheduled) {
            choreographer.removeFrameCallback(dragFrameCallback)
            dragFrameScheduled = false
        }
        mainHandler.removeCallbacks(stashDragTiltSettleRunnable)
        stashDragTiltAnimator?.cancel()
        stashDragTiltAnimator = null
        pendingStashDragRevealRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStashDragRevealRunnable = null
        pendingFirstSampleCallback = null
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_STASH_DRAG_CARD)
        val dlg = stashDragDialog
        val win = dlg?.window
        if (dlg == null || win == null || !dlg.isShowing || !win.decorView.isAttachedToWindow) {
            dismissPanelImmediate()
            onEnd()
            return
        }
        val prevExit = liveDragExitAnimator
        liveDragExitAnimator = null
        prevExit?.cancel()
        val durationMs = OverlayDesignTokens.PANEL_EXIT_MS
        val interp = OverlayDesignTokens.effectsExitInterpolator()
        val shiftX = if (panelSide == PortalSide.RIGHT) dp(24) else -dp(24)
        val scaleTarget = if (stashDragIsWindowGlass) {
            HyperMaterialHelper.resolveScaleTargetView(win)
        } else {
            stashDragCardView
        }
        scaleTarget?.resetPivot()
        scaleTarget?.animate()?.cancel()
        scaleTarget?.animate()
            ?.setStartDelay(0L)
            ?.scaleX(0.95f)
            ?.scaleY(0.95f)
            ?.setDuration(durationMs)
            ?.setInterpolator(interp)
            ?.start()
        scaleTarget?.let { OverlayDesignTokens.performHaptic(it, OverlayDesignTokens.HapticTier.TICK) }
        stashDragFannedStack.animateExit(0.95f, 0f, shiftX, durationMs, interp)
        val startX = win.attributes.x
        val startAlpha = win.attributes.alpha
        liveDragExitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = interp
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                if (stashDragDialog === dlg && dlg.isShowing && win.decorView.isAttachedToWindow) {
                    val lp = win.attributes
                    lp.x = (startX + shiftX * f).roundToInt()
                    lp.alpha = startAlpha * (1f - f)
                    runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    dismissPanelImmediate()
                    onEnd()
                }
            })
            start()
        }
    }

    private fun makeHairlineDivider(isDark: Boolean): View =
        View(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
            setBackgroundColor(if (isDark) OverlayDesignTokens.DARK_DIVIDER else OverlayDesignTokens.LIGHT_DIVIDER)
        }

    private fun makeFooterButton(
        label: String,
        isDark: Boolean,
        isDestructive: Boolean,
        onClick: (View) -> Unit
    ): TextView = TextView(appContext).apply {
        text = label
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(
            Color.parseColor(
                when {
                    isDestructive && isDark -> "#FFFF8A80"
                    isDestructive && !isDark -> "#FFDC2626"
                    isDark -> "#E6FFFFFF"
                    else -> "#D9111827"
                }
            )
        )
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = GradientDrawable().apply {
            setColor(Color.parseColor(if (isDark) "#1FFFFFFF" else "#12000000"))
            cornerRadius = dp(999).toFloat()
        }
        setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(0.92f)
                        .scaleY(0.92f)
                        .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                        .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                        .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                        .start()
                }
            }
            false
        }
        setOnClickListener(onClick)
    }

    private fun unifiedThumbPx(): Int =
        resolveThumbBucketPx(dp(UNIFIED_THUMB_BUCKET_DP), appContext.resources.displayMetrics.density)

    private fun prestageImagesAsync(items: List<StashItem>) {
        val targetBucketPx = unifiedThumbPx()
        val toStage = items.mapNotNull { item ->
            if (item.kind != StashItemKind.IMAGE) return@mapNotNull null
            val path = item.imagePath?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val hasStaged = stagedDragFiles.containsKey(path)
            val hasThumb = lookupCachedThumbnail(path, targetBucketPx) != null
            if (hasStaged && hasThumb && cachedFileFormats.containsKey(path)) {
                return@mapNotNull null
            }
            path to item.payloadType
        }
        if (toStage.isEmpty()) return
        runCatching {
            workerExecutor.execute {
                for ((path, payloadType) in toStage) {
                    runCatching {
                        val src = File(path)
                        if (!src.exists() || src.length() <= 0L) return@runCatching
                        val isManagedStash = src.absolutePath.contains(TransferStationStore.STASH_DIR_NAME)
                        val isManagedPortal = src.absolutePath.contains("portal_images")
                        if (isManagedStash || isManagedPortal) {
                            val cur = stagedDragFiles[path]
                            val detectedFmt = cachedFileFormats[path] ?: GallerySaver.detectFileFormat(src)
                            val isLive = payloadType == PayloadType.LIVE_PHOTO ||
                                detectedFmt.isLivePhoto ||
                                src.name.startsWith("MVIMG_", ignoreCase = true)
                            val effectiveFmt = if (isLive && !detectedFmt.isLivePhoto) {
                                detectedFmt.copy(isLivePhoto = true)
                            } else {
                                detectedFmt
                            }
                            val effectiveFile = if (cur != null && cur.exists() && cur.length() > 0L) {
                                cur
                            } else {
                                val staged = if (isManagedStash) {
                                    HyperFreeformLauncher.prestageStashFile(
                                        context = appContext,
                                        src = src,
                                        fallbackExt = effectiveFmt.ext,
                                        isLivePhoto = isLive
                                    )
                                } else {
                                    src
                                }
                                if (staged != null && staged.exists() && staged.length() > 0L) staged else src
                            }
                            val prepared = AnimatedMediaConverter.prewarmForShare(
                                context = appContext,
                                sourceFile = effectiveFile,
                                format = effectiveFmt,
                                payloadType = payloadType
                            )
                            val finalFile = prepared.file.takeIf { it.exists() && it.length() > 0L } ?: effectiveFile
                            val preparedFmt = resolvePreparedImageFormat(effectiveFmt, prepared)
                            stagedDragFiles[path] = finalFile
                            cachedFileFormats[path] = effectiveFmt
                            cachedFileFormats[finalFile.absolutePath] = preparedFmt
                        }

                        if (lookupCachedThumbnail(path, targetBucketPx) == null) {
                            decodeThumbnailBitmap(path, targetBucketPx)?.also { bmp ->
                                putCachedThumbnail("$path@$targetBucketPx", bmp)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun lookupCachedThumbnail(path: String, minBucketPx: Int): Bitmap? {
        val exactKey = "$path@$minBucketPx"
        thumbCache.get(exactKey)?.takeIf { !it.isRecycled }?.let { return it }
        val buckets = thumbBucketsByPath[path] ?: return null
        for (bucket in buckets) {
            if (bucket >= minBucketPx) {
                val bmp = thumbCache.get("$path@$bucket")
                if (bmp != null && !bmp.isRecycled) return bmp
            }
        }
        return null
    }

    private fun putCachedThumbnail(key: String, bmp: Bitmap) {
        val sep = key.lastIndexOf('@')
        if (sep > 0) {
            val path = key.substring(0, sep)
            val bucket = key.substring(sep + 1).toIntOrNull()
            if (bucket != null) {
                thumbBucketsByPath.computeIfAbsent(path) {
                    java.util.concurrent.ConcurrentHashMap.newKeySet()
                }.add(bucket)
            }
        }
        thumbCache.put(key, bmp)
    }

    private fun loadThumbnailAsync(path: String, targetPx: Int, imageView: ImageView) {
        val bucketPx = resolveThumbBucketPx(targetPx, appContext.resources.displayMetrics.density)
        val key = "$path@$bucketPx"
        lookupCachedThumbnail(path, bucketPx)?.let { cached ->
            imageView.tag = key
            imageView.setImageBitmap(cached)
            return
        }
        imageView.tag = key
        runCatching {
            workerExecutor.execute {
                val bmp = lookupCachedThumbnail(path, bucketPx)
                    ?: decodeThumbnailBitmap(path, bucketPx)?.also { putCachedThumbnail(key, it) }
                    ?: return@execute
                mainHandler.post {
                    if (imageView.tag == key && !bmp.isRecycled) {
                        imageView.setImageBitmap(bmp)
                        if (imageView.isAttachedToWindow) {
                            imageView.alpha = 0.2f
                            imageView.animate().alpha(1f).setDuration(90L).start()
                        }
                    }
                }
            }
        }
    }

    private fun loadThumbnail(path: String, maxSidePx: Int): Bitmap? {
        val bucketPx = resolveThumbBucketPx(maxSidePx, appContext.resources.displayMetrics.density)
        lookupCachedThumbnail(path, bucketPx)?.let { return it }
        val bmp = decodeThumbnailBitmap(path, bucketPx) ?: return null
        putCachedThumbnail("$path@$bucketPx", bmp)
        return bmp
    }

    private fun decodeThumbnailBitmap(path: String, maxSidePx: Int): Bitmap? {
        val effectiveMaxSide = maxSidePx.coerceAtLeast(1)
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) return@runCatching null
            var sample = 1
            while (maxDim / (sample * 2) >= effectiveMaxSide) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            })
        }.getOrNull() ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val srcFile = File(path)
                if (!srcFile.exists() || srcFile.length() <= 0L) return null
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(srcFile)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val maxDim = max(info.size.width, info.size.height)
                    if (maxDim > effectiveMaxSide * 2) {
                        val ratio = (effectiveMaxSide * 2).toFloat() / maxDim.toFloat()
                        decoder.setTargetSize(
                            (info.size.width * ratio).roundToInt().coerceAtLeast(1),
                            (info.size.height * ratio).roundToInt().coerceAtLeast(1)
                        )
                    }
                }
            }.getOrNull()
        } else {
            null
        }
    }

    companion object {
        internal const val MAX_VISIBLE_STACK_CARDS = 3
        internal const val UNIFIED_THUMB_BUCKET_DP = 160
        internal const val PKG_GEMINI_BARD = "com.google.android.apps.bard"
        internal const val PKG_GEMINI_GSA = "com.google.android.googlequicksearchbox"
        internal const val PKG_GEMINI_REAR = "com.dennis.geminirear"
        private val GEMINI_FAMILY_PACKAGES = setOf(PKG_GEMINI_BARD, PKG_GEMINI_GSA, PKG_GEMINI_REAR)

        internal data class DragClipEntry<T>(
            val uri: T? = null,
            val text: String? = null
        )

        internal fun buildDragMimeTypes(
            hasText: Boolean,
            imageMimes: List<String>
        ): Array<String> {
            val mimeTypes = mutableListOf<String>()
            if (imageMimes.isNotEmpty()) {
                mimeTypes += "image/*"
                imageMimes.forEach { rawMime ->
                    val mime = rawMime.trim().takeIf { it.startsWith("image/", ignoreCase = true) } ?: "image/jpeg"
                    if (mime !in mimeTypes) mimeTypes += mime
                }
            }
            if (hasText) {
                mimeTypes += ClipDescription.MIMETYPE_TEXT_PLAIN
            }
            return mimeTypes.toTypedArray()
        }

        internal fun <T> buildDragClipEntries(
            uris: List<T>,
            mergedText: String
        ): List<DragClipEntry<T>> {
            val entries = ArrayList<DragClipEntry<T>>(uris.size + if (mergedText.isNotBlank()) 1 else 0)
            for (uri in uris) {
                entries += DragClipEntry(uri = uri)
            }
            if (mergedText.isNotBlank()) {
                entries += DragClipEntry(text = mergedText)
            }
            return entries
        }

        internal fun resolveDragGrantPackages(targetPkg: String): List<String> {
            val trimmed = targetPkg.trim()
            val pkgs = LinkedHashSet<String>()
            if (trimmed.isNotBlank()) {
                pkgs += trimmed
            }
            if (trimmed in GEMINI_FAMILY_PACKAGES) {
                pkgs += PKG_GEMINI_GSA
                pkgs += PKG_GEMINI_BARD
            }
            return pkgs.toList()
        }

        internal fun resolveThumbBucketPx(requestedPx: Int, density: Float): Int {
            val safeDensity = density.takeIf { it > 0f } ?: 1f
            val floorPx = (UNIFIED_THUMB_BUCKET_DP * safeDensity).roundToInt().coerceAtLeast(1)
            return max(requestedPx, floorPx)
        }

        internal fun buildThumbCacheKey(path: String, requestedPx: Int, density: Float): String =
            "$path@${resolveThumbBucketPx(requestedPx, density)}"

        internal fun buildRowContentSignature(item: StashItem): String =
            "${item.kind}:${item.payloadType}:${item.mimeType}:${item.imagePath.orEmpty()}:${item.text.hashCode()}"

        internal fun resolvePreparedImageFormat(
            originalFormat: GallerySaver.ImageFormat,
            prepared: AnimatedMediaConverter.PreparedMedia
        ): GallerySaver.ImageFormat {
            if (prepared.mimeType.equals("image/gif", ignoreCase = true) ||
                prepared.file.extension.equals("gif", ignoreCase = true)
            ) {
                return GallerySaver.ImageFormat(
                    ext = "gif",
                    mimeType = "image/gif",
                    isAnimated = true,
                    isLivePhoto = false
                )
            }
            if (originalFormat.isLivePhoto || prepared.file.name.startsWith("MVIMG_", ignoreCase = true)) {
                return GallerySaver.ImageFormat(
                    ext = "jpg",
                    mimeType = "image/jpeg",
                    isAnimated = false,
                    isLivePhoto = true
                )
            }
            val safeMime = prepared.mimeType.takeIf { it.startsWith("image/", ignoreCase = true) }
                ?: originalFormat.mimeType
            val safeExt = prepared.file.extension.lowercase().ifBlank { originalFormat.ext }
            return originalFormat.copy(ext = safeExt, mimeType = safeMime)
        }

        internal fun inferFormatWithoutDiskIo(
            item: StashItem,
            file: File
        ): GallerySaver.ImageFormat {
            val ext = file.extension.lowercase()
            val isLive = item.payloadType == PayloadType.LIVE_PHOTO ||
                file.name.startsWith("MVIMG_", ignoreCase = true)
            if (isLive) {
                return GallerySaver.ImageFormat(
                    ext = "jpg",
                    mimeType = "image/jpeg",
                    isAnimated = false,
                    isLivePhoto = true
                )
            }
            if (item.payloadType == PayloadType.GIF || ext == "gif" || item.mimeType == "image/gif") {
                val animExt = when (ext) {
                    "webp", "png", "apng", "gif" -> if (ext == "apng") "png" else ext
                    else -> "gif"
                }
                val animMime = when (animExt) {
                    "webp" -> "image/webp"
                    "png" -> "image/png"
                    else -> "image/gif"
                }
                return GallerySaver.ImageFormat(
                    ext = animExt,
                    mimeType = animMime,
                    isAnimated = true
                )
            }
            val mime = item.mimeType.takeIf { it.startsWith("image/", ignoreCase = true) }
            return when (ext) {
                "png" -> GallerySaver.ImageFormat("png", mime ?: "image/png", false)
                "webp" -> GallerySaver.ImageFormat("webp", mime ?: "image/webp", false)
                "heic" -> GallerySaver.ImageFormat("heic", mime ?: "image/heic", false)
                "heif" -> GallerySaver.ImageFormat("heif", mime ?: "image/heif", false)
                "avif" -> GallerySaver.ImageFormat("avif", mime ?: "image/avif", false)
                "bmp" -> GallerySaver.ImageFormat("bmp", mime ?: "image/bmp", false)
                else -> GallerySaver.ImageFormat("jpg", mime ?: "image/jpeg", false)
            }
        }

        internal fun boxBlurArgbPixels(pixels: IntArray, width: Int, height: Int, radius: Int) {
            if (width <= 0 || height <= 0 || radius <= 0 || pixels.size < width * height) return
            val temp = IntArray(width * height)
            val div = radius * 2 + 1
            for (y in 0 until height) {
                val rowOff = y * width
                var sumA = 0
                var sumR = 0
                var sumG = 0
                var sumB = 0
                for (i in -radius..radius) {
                    val c = pixels[rowOff + i.coerceIn(0, width - 1)]
                    sumA += (c ushr 24) and 0xFF
                    sumR += (c ushr 16) and 0xFF
                    sumG += (c ushr 8) and 0xFF
                    sumB += c and 0xFF
                }
                for (x in 0 until width) {
                    temp[rowOff + x] = ((sumA / div) shl 24) or
                        ((sumR / div) shl 16) or
                        ((sumG / div) shl 8) or
                        (sumB / div)
                    val outC = pixels[rowOff + (x - radius).coerceIn(0, width - 1)]
                    val inC = pixels[rowOff + (x + radius + 1).coerceIn(0, width - 1)]
                    sumA += ((inC ushr 24) and 0xFF) - ((outC ushr 24) and 0xFF)
                    sumR += ((inC ushr 16) and 0xFF) - ((outC ushr 16) and 0xFF)
                    sumG += ((inC ushr 8) and 0xFF) - ((outC ushr 8) and 0xFF)
                    sumB += (inC and 0xFF) - (outC and 0xFF)
                }
            }
            for (x in 0 until width) {
                var sumA = 0
                var sumR = 0
                var sumG = 0
                var sumB = 0
                for (i in -radius..radius) {
                    val c = temp[i.coerceIn(0, height - 1) * width + x]
                    sumA += (c ushr 24) and 0xFF
                    sumR += (c ushr 16) and 0xFF
                    sumG += (c ushr 8) and 0xFF
                    sumB += c and 0xFF
                }
                for (y in 0 until height) {
                    pixels[y * width + x] = ((sumA / div) shl 24) or
                        ((sumR / div) shl 16) or
                        ((sumG / div) shl 8) or
                        (sumB / div)
                    val outC = temp[(y - radius).coerceIn(0, height - 1) * width + x]
                    val inC = temp[(y + radius + 1).coerceIn(0, height - 1) * width + x]
                    sumA += ((inC ushr 24) and 0xFF) - ((outC ushr 24) and 0xFF)
                    sumR += ((inC ushr 16) and 0xFF) - ((outC ushr 16) and 0xFF)
                    sumG += ((inC ushr 8) and 0xFF) - ((outC ushr 8) and 0xFF)
                    sumB += (inC and 0xFF) - (outC and 0xFF)
                }
            }
        }

        internal fun resolveTargetItemsForClick(
            allItems: List<StashItem>,
            selectedIds: Set<Long>
        ): List<StashItem> {
            if (allItems.isEmpty()) return emptyList()
            if (selectedIds.isEmpty()) return allItems
            return allItems.filter { it.id in selectedIds }.ifEmpty { allItems }
        }

        internal fun formatHeaderCountLabel(
            total: Int,
            selectedCount: Int,
            maxItems: Int = TransferStationStore.MAX_ITEMS
        ): String {
            val safeTotal = total.coerceAtLeast(0)
            val safeSel = selectedCount.coerceIn(0, safeTotal)
            val isFull = safeTotal >= maxItems
            return when {
                safeSel > 0 && isFull -> "已选 $safeSel · 已满"
                safeSel > 0 -> "已选 $safeSel/$safeTotal"
                isFull -> "已满 $safeTotal/$maxItems"
                else -> "$safeTotal 项"
            }
        }

        internal fun computeSwipeDeleteDisplayOffset(
            outwardDxPx: Float,
            rowWidthPx: Float,
            thresholdPx: Float
        ): Float {
            if (outwardDxPx <= 0f) return 0f
            val safeThreshold = thresholdPx.coerceAtLeast(1f)
            if (outwardDxPx <= safeThreshold) return outwardDxPx
            val overshoot = outwardDxPx - safeThreshold
            return safeThreshold + OverlayDesignTokens.rubberband(
                overshootPx = overshoot,
                dimensionPx = rowWidthPx.coerceAtLeast(safeThreshold),
                constant = 0.55f
            )
        }

        internal fun shouldCommitSwipeDelete(
            outwardDxPx: Float,
            outwardVelocityPxPerSec: Float,
            thresholdPx: Float
        ): Boolean {
            val safeThreshold = thresholdPx.coerceAtLeast(1f)
            if (outwardDxPx >= safeThreshold) return true
            return outwardVelocityPxPerSec >= 650f && outwardDxPx >= safeThreshold * 0.45f
        }

        /**
         * Kept for binary/test compatibility; upward finger-clearance lift is intentionally
         * disabled (`0f`) so Transfer Station drag cards stay centered directly under the finger.
         */
        internal fun computeStashDragFingerClearanceLiftPx(
            isDragging: Boolean,
            baseCardTopY: Float,
            cardHeightPx: Float,
            topSafeInsetPx: Float,
            density: Float
        ): Float = 0f

        internal data class DragStackLayerSpec(
            val depthIndex: Int,
            val scale: Float,
            val rotationDeg: Float,
            val translationXPx: Float,
            val translationYPx: Float,
            val blurRadiusPx: Float,
            val alpha: Float
        )

        internal data class BackStackCardVisualSpec(
            val textFillColor: Int,
            val imageBaseFillColor: Int,
            val imageDimScrimColor: Int,
            val borderStrokeColor: Int,
            val dropShadowColor: Int,
            val frontContactShadowColor: Int,
            val textAlpha: Float
        )

        internal data class ArrivalKickTarget(
            val translationXPx: Float,
            val translationYPx: Float,
            val rotationDeg: Float,
            val scale: Float
        )

        /**
         * Resolves elevated cool-tinted glass/paper tones, crisp 1dp border strokes, and layered
         * drop/contact shadows so fanned back cards remain unmistakably visible on pure-white apps
         * behind GlowHaloView's outer aura as well as dark backdrops.
         */
        internal fun resolveBackStackCardVisualSpec(
            isDark: Boolean,
            depthIndex: Int
        ): BackStackCardVisualSpec {
            val isDeep = depthIndex >= 2
            return BackStackCardVisualSpec(
                textFillColor = when {
                    isDark && isDeep -> 0xE8222631.toInt()
                    isDark -> 0xF02E3340.toInt()
                    isDeep -> 0xF2E2E7F0.toInt()
                    else -> 0xF7EEF1F7.toInt()
                },
                imageBaseFillColor = if (isDark) 0xE8222631.toInt() else 0xF2E6EBF3.toInt(),
                imageDimScrimColor = when {
                    isDark && isDeep -> 0x3B000000
                    isDark -> 0x22000000
                    isDeep -> 0x28000000
                    else -> 0x14000000
                },
                borderStrokeColor = if (isDark) 0x59FFFFFF.toInt() else 0x300F172A,
                dropShadowColor = if (isDark) 0x7A000000.toInt() else 0x47000000,
                frontContactShadowColor = if (isDark) 0x8C000000.toInt() else 0x4D000000,
                textAlpha = if (isDeep) 0.54f else 0.72f
            )
        }

        /**
         * Computes the subtle outward spring-kick target (~1.16x offset, +2.5 deg outward bump)
         * applied to already-visible back cards when another item is tucked underneath the stack.
         */
        internal fun computeArrivalKickTarget(spec: DragStackLayerSpec): ArrivalKickTarget {
            val rotSign = if (spec.rotationDeg < 0f) -1f else 1f
            return ArrivalKickTarget(
                translationXPx = spec.translationXPx * 1.16f,
                translationYPx = spec.translationYPx * 1.16f,
                rotationDeg = spec.rotationDeg + rotSign * 2.5f,
                scale = 1.02f
            )
        }

        /**
         * Computes bottom-to-top back-card transforms for a fanned drag stack capped at
         * [MAX_VISIBLE_STACK_CARDS] visible cards (front upright card #1 on top + up to 2 clearly
         * fanned back cards behind it).
         */
        internal fun computeDragStackLayers(
            itemCount: Int,
            frontW: Int,
            frontH: Int,
            density: Float
        ): List<DragStackLayerSpec> {
            if (itemCount <= 1) return emptyList()
            val aspect = (frontW.toFloat() / frontH.coerceAtLeast(1)).coerceIn(0.75f, 3.4f)
            val t = ((2.6f - aspect).coerceIn(0f, 1.6f) / 1.6f)
            val angle2 = -(9.5f + t * 4.2f) // CCW: -9.5 deg (wide) to -13.7 deg (square/portrait)
            val angle3 = +(10.8f + t * 4.5f) // CW: +10.8 deg (wide) to +15.3 deg (square/portrait)
            val tx2 = -(12.0f - t * 1.5f) * density
            val tx3 = +(12.5f - t * 1.5f) * density
            val layers = ArrayList<DragStackLayerSpec>(2)
            if (itemCount >= MAX_VISIBLE_STACK_CARDS) {
                layers.add(
                    DragStackLayerSpec(
                        depthIndex = 2,
                        scale = 0.92f,
                        rotationDeg = angle3,
                        translationXPx = tx3,
                        translationYPx = -18.5f * density,
                        blurRadiusPx = 3.4f * density,
                        alpha = 0.98f
                    )
                )
            }
            layers.add(
                DragStackLayerSpec(
                    depthIndex = 1,
                    scale = 0.96f,
                    rotationDeg = angle2,
                    translationXPx = tx2,
                    translationYPx = -12.5f * density,
                    blurRadiusPx = 2.0f * density,
                    alpha = 1.0f
                )
            )
            return layers
        }

        internal fun computeBackStackWindowSize(
            frontW: Int,
            frontH: Int,
            layers: List<DragStackLayerSpec>,
            density: Float
        ): Pair<Int, Int> {
            val blurPadPx = 20f * density
            val paddedW = frontW + blurPadPx * 2f
            val paddedH = frontH + blurPadPx * 2f
            // Reserve +4.0 deg angular headroom for arrival kick (+2.5 deg) and drag-lag tilt (+3.8 deg).
            val maxAngleRad = Math.toRadians(
                (layers.maxOfOrNull { abs(it.rotationDeg) } ?: 15.3f).toDouble() + 4.0
            )
            val rotW = ceil(paddedW * cos(maxAngleRad) + paddedH * sin(maxAngleRad)).toInt()
            val rotH = ceil(paddedW * sin(maxAngleRad) + paddedH * cos(maxAngleRad)).toInt()
            // Reserve 1.18x shift headroom for 1.16x arrival kick + 18dp safety for drag-lag inertia.
            val maxShiftX = ceil((layers.maxOfOrNull { abs(it.translationXPx) } ?: (12.5f * density)) * 2f * 1.18f).toInt()
            val maxShiftY = ceil((layers.maxOfOrNull { abs(it.translationYPx) } ?: (18.5f * density)) * 2f * 1.18f).toInt()
            val extraSafety = ceil(18f * density).toInt()
            return (rotW + maxShiftX + extraSafety) to (rotH + maxShiftY + extraSafety)
        }

        // Note/doc apps that support receiving mixed text + image URIs directly via native ACTION_DROP.
        private val RICH_MIXED_DROP_PACKAGES = setOf(
            "com.miui.notes",
            "com.google.android.keep",
            "md.obsidian",
            "notion.id",
            "com.evernote",
            "com.microsoft.office.onenote",
            "com.wps.moffice_eng",
            "com.tencent.docs"
        )
    }

    /**
     * Nearly-invisible drag shadow used when our real-glass overlay drag card follows the pointer.
     */
    private class TransparentDragShadow : View.DragShadowBuilder() {
        override fun onProvideShadowMetrics(outShadowSize: Point, outShadowTouchPoint: Point) {
            outShadowSize.set(2, 2)
            outShadowTouchPoint.set(1, 1)
        }

        override fun onDrawShadow(canvas: Canvas) = Unit
    }

    /**
     * Custom stacked soft-glass DragShadowBuilder fallback when system_server hook is inactive.
     */
    private class StackedCardDragShadow(
        private val count: Int,
        private val label: String,
        private val thumbnail: Bitmap?,
        private val isDark: Boolean,
        private val density: Float
    ) : View.DragShadowBuilder() {

        private val cardW = (156f * density).roundToInt()
        private val cardH = (64f * density).roundToInt()
        private val totalW = cardW + (54f * density).roundToInt()
        private val totalH = cardH + (58f * density).roundToInt()

        override fun onProvideShadowMetrics(outShadowSize: Point, outShadowTouchPoint: Point) {
            outShadowSize.set(totalW, totalH)
            outShadowTouchPoint.set(totalW / 2, totalH / 2)
        }

        override fun onDrawShadow(canvas: Canvas) {
            val radius = 16f * density
            val left = (totalW - cardW) / 2f
            val top = (totalH - cardH) / 2f
            val frontRect = RectF(left, top, left + cardW, top + cardH)
            val backBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (isDark) 0x59FFFFFF.toInt() else 0x300F172A
                style = Paint.Style.STROKE
                strokeWidth = 1f * density
            }

            if (count >= 3) {
                val spec3 = resolveBackStackCardVisualSpec(isDark, depthIndex = 2)
                val back3Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = spec3.textFillColor
                }
                canvas.save()
                canvas.translate(10.5f * density, -15f * density)
                canvas.rotate(10.8f, frontRect.centerX(), frontRect.centerY())
                canvas.drawRoundRect(frontRect, radius, radius, back3Paint)
                canvas.drawRoundRect(frontRect, radius, radius, backBorderPaint)
                canvas.restore()
            }

            if (count >= 2) {
                val spec2 = resolveBackStackCardVisualSpec(isDark, depthIndex = 1)
                val back2Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = spec2.textFillColor
                }
                canvas.save()
                canvas.translate(-10f * density, -10.5f * density)
                canvas.rotate(-9.5f, frontRect.centerX(), frontRect.centerY())
                canvas.drawRoundRect(frontRect, radius, radius, back2Paint)
                canvas.drawRoundRect(frontRect, radius, radius, backBorderPaint)
                canvas.restore()
            }

            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (isDark) "#E61E222D" else "#F2F7F9FC")
            }
            val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (isDark) "#66FFFFFF" else "#FFFFFFFF")
                style = Paint.Style.STROKE
                strokeWidth = 1f * density
            }
            canvas.drawRoundRect(frontRect, radius, radius, fillPaint)
            canvas.drawRoundRect(frontRect, radius, radius, rimPaint)

            var textLeft = frontRect.left + 12f * density
            if (thumbnail != null && !thumbnail.isRecycled) {
                val thumbSize = 42f * density
                val thumbRect = RectF(
                    frontRect.left + 11f * density,
                    frontRect.centerY() - thumbSize / 2f,
                    frontRect.left + 11f * density + thumbSize,
                    frontRect.centerY() + thumbSize / 2f
                )
                val clip = Path().apply {
                    addRoundRect(thumbRect, 8f * density, 8f * density, Path.Direction.CW)
                }
                canvas.save()
                canvas.clipPath(clip)
                canvas.drawBitmap(thumbnail, null, thumbRect, Paint(Paint.FILTER_BITMAP_FLAG))
                canvas.restore()
                textLeft = thumbRect.right + 10f * density
            }

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (isDark) "#FFFFFFFF" else "#FF111827")
                textSize = 13f * density
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            val maxTextW = (frontRect.right - textLeft - 14f * density).coerceAtLeast(10f)
            val truncated = TextUtils.ellipsize(
                label.replace('\n', ' ').trim(),
                android.text.TextPaint(textPaint),
                maxTextW,
                TextUtils.TruncateAt.END
            ).toString()
            val fm = textPaint.fontMetrics
            val baseline = frontRect.centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(truncated, textLeft, baseline, textPaint)

            if (count > 1) {
                val badgeCx = frontRect.right - 2f * density
                val badgeCy = frontRect.top + 2f * density
                val badgeR = 11f * density
                val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor(if (isDark) "#59FFFFFF" else "#2B111827")
                }
                val badgeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor(if (isDark) "#80FFFFFF" else "#3D111827")
                    style = Paint.Style.STROKE
                    strokeWidth = 0.8f * density
                }
                canvas.drawCircle(badgeCx, badgeCy, badgeR, badgeBg)
                canvas.drawCircle(badgeCx, badgeCy, badgeR, badgeStroke)

                val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor(if (isDark) "#F5FFFFFF" else "#EB111827")
                    textSize = 10.5f * density
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    textAlign = Paint.Align.CENTER
                }
                val bfm = badgeText.fontMetrics
                canvas.drawText(
                    count.toString(),
                    badgeCx,
                    badgeCy - (bfm.ascent + bfm.descent) / 2f,
                    badgeText
                )
            }
        }
    }
}
