package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Dialog
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.DragEvent
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.RoundedCorner
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.hyperhalo.HyperHaloApp
import com.hyperhalo.core.AicrOcrClient
import com.hyperhalo.core.BackdropContrastResolver
import com.hyperhalo.core.CardTopHint
import com.hyperhalo.core.CardTopHintResolver
import com.hyperhalo.core.DiagnosticLogger
import com.hyperhalo.core.FxRateCache
import com.hyperhalo.core.GallerySaver
import com.hyperhalo.core.HyperFreeformLauncher
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.ImageDeduplicator
import com.hyperhalo.core.IntentCategory
import com.hyperhalo.core.IntentRouter
import com.hyperhalo.core.LiveBackdropLumaClient
import com.hyperhalo.core.NativeSidebarGeometry
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.PortalBridgeProvider
import com.hyperhalo.core.PortalPayload
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.PortalSide
import com.hyperhalo.core.PortalUsageMemory
import com.hyperhalo.core.QqWeChatCacheGifResolver
import com.hyperhalo.core.QuickTranslationEngine
import com.hyperhalo.core.RegionGifRecorder
import com.hyperhalo.core.RootScreenCapture
import com.hyperhalo.core.RouteMatch
import com.hyperhalo.core.QrCodeDecoder
import com.hyperhalo.core.RouteRule
import com.hyperhalo.core.ScreenBackdropSampler
import com.hyperhalo.core.SecondaryActions
import com.hyperhalo.core.ShareTargetScanner
import com.hyperhalo.core.StashItem
import com.hyperhalo.core.StashItemKind
import com.hyperhalo.core.SubAction
import com.hyperhalo.core.SystemToastHelper
import com.hyperhalo.core.TargetKind
import com.hyperhalo.core.TopHintKind
import com.hyperhalo.core.TransferStationStore
import com.hyperhalo.core.UrlExtractor
import com.hyperhalo.ui.BuiltInRuleIcons
import com.hyperhalo.xposed.ContentCaptureHook
import com.hyperhalo.xposed.SystemServerHook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Application-scoped floating portal controller using WindowManager + Dialog overlays directly
 * without any Foreground Service or persistent notification.
 */
class PortalOverlayController private constructor(private val appContext: Context) {

    private data class DockTarget(
        var match: RouteMatch,
        val view: View,
        val highlightView: View,
        val isPinned: Boolean = false
    ) {
        val label: String get() = match.rule.name
    }

    private data class HoverConsumeOutcome(
        val target: DockTarget?,
        val stashCopy: Boolean,
        val subAction: SubAction?,
        val subCenter: Pair<Int, Int>?
    )

    private data class LiftedPayloadViews(
        val rootView: View,
        val cardView: View,
        val isWindowGlass: Boolean,
        val haloView: GlowHaloView? = null,
        val textView: TextView? = null
    )

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager? =
        appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    private var backdropView: View? = null
    private var activeDragCard: View? = null
    private var dockDialog: Dialog? = null
    private var dragDialog: Dialog? = null
    private var topHintDialog: Dialog? = null
    private var topHintTextView: TextView? = null
    private var topHintUseLight: Boolean? = null
    private var topHintIsDarkTheme: Boolean = false
    private var topHintShadowColor: Int = BackdropContrastResolver.DARK_TEXT_SHADOW
    private var topHintColorAnimator: ValueAnimator? = null
    private var activeTopHint: CardTopHint? = null
    private var activeTopHintW: Int = 0
    private var activeTopHintH: Int = 0
    private var topHintJob: Job? = null
    private var qrDecodeJob: Job? = null
    private var overlaySessionToken: Int = 0
    private var pendingDismissFallbackRunnable: Runnable? = null
    private val reusableDockTargetLoc = IntArray(2)
    private var lingeringHintDialog: Dialog? = null
    private var lingeringHintRunnable: Runnable? = null
    private var activeDragCardW: Int = 0
    private var activeDragCardH: Int = 0
    private var activeVisibleCardW: Int = 0
    private var activeVisibleCardH: Int = 0
    private var activeDragInsetX: Int = 0
    private var activeDragInsetY: Int = 0
    private var bigBangController: BigBangPanelController? = null
    private val closingBigBangControllers = mutableSetOf<BigBangPanelController>()
    private var activeAnimatedDrawable: AnimatedImageDrawable? = null
    private var dragIsWindowGlass = false
    private var activeAutoScrollStop: (() -> Unit)? = null
    private var activeDragCleanup: (() -> Unit)? = null
    private var activeSecondarySwipeRouter: SecondarySwipeRouter? = null
    private var activeCapsule: SecondaryCapsule? = null
    private var observedSystemServerSignal = false
    private val transferStationControllerLazy = lazy {
        TransferStationController(
            appContext = appContext,
            windowManager = windowManager,
            isLiveDragCardAvailable = {
                HyperHaloApp.isModuleActivated() || observedSystemServerSignal || pointerSessionActive
            }
        ) { touchable, noLimits ->
            createOverlayDialog(touchable = touchable, noLimits = noLimits)
        }
    }
    private val transferStationController: TransferStationController
        get() = transferStationControllerLazy.value
    private var stashObserverRegistered = false
    private var sidebarBoundsObserver: ContentObserver? = null
    private var toolBoxStateObserver: ContentObserver? = null
    private var lastObservedSidebarRect: NativeSidebarGeometry.ScreenRect? = null
    private var lastObservedSidebarExactMs: Long = 0L
    private var lastShownTriggerRect: NativeSidebarGeometry.ScreenRect? = null
    private var lastShownTriggerCount: Int = 0
    private var lastShownTriggerDark: Boolean? = null
    private var pendingSidebarRect: NativeSidebarGeometry.ScreenRect? = null
    private var pendingSidebarRectUptimeMs: Long = 0L
    private var pendingSidebarRectExact: Boolean = false
    private var hasReceivedViewExactSidebar: Boolean = false
    private var currentSessionHasExact: Boolean = false
    private var pendingSidebarWmsNarrow: Boolean = false
    private var lastShownWmsNarrow: Boolean = false
    private var lastKnownSidebarRectForTap: NativeSidebarGeometry.ScreenRect? = null
    private var lastKnownSidebarSideForTap: PortalSide = PortalSide.RIGHT
    private var lastKnownSidebarTapExpireMs: Long = 0L
    private var lastOpenTransferStationUptimeMs: Long = 0L
    private var lastObservedTopAppPkg: String = ""
    private var pendingSettingsSidebarFallback: Runnable? = null
    private var pendingApproxSidebarRunnable: Runnable? = null
    private var pendingDismissPopupRunnable: Runnable? = null
    private val sidebarObserverHandler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            SystemServerHook.MSG_SIDEBAR_SHOWN -> {
                val data = msg.data
                val rect = NativeSidebarGeometry.ScreenRect(
                    left = data.getInt("left"),
                    top = data.getInt("top"),
                    right = data.getInt("right"),
                    bottom = data.getInt("bottom")
                )
                onNativeSidebarShownFromBridge(
                    rect = rect,
                    exact = data.getBoolean("exact", false),
                    topAppPackage = data.getString("top_app_pkg").orEmpty(),
                    wmsNarrow = data.getBoolean("wms_narrow", false)
                )
                true
            }
            SystemServerHook.MSG_SIDEBAR_HIDDEN -> {
                handleNativeSidebarHidden()
                true
            }
            SystemServerHook.MSG_OPEN_TRANSFER_STATION -> {
                onOpenTransferStationFromTriggerTap()
                true
            }
            else -> false
        }
    }
    private val sidebarObserverMessenger = Messenger(sidebarObserverHandler)
    private val stashListener: (List<StashItem>) -> Unit = { items ->
        mainHandler.post { onStashItemsChanged(items) }
    }

    private var captureJob: Job? = null
    private var ocrJob: Job? = null
    private var qqCacheUpgradeJob: Job? = null
    private var qqCacheUpgradeDeferred: Deferred<File?>? = null
    private var qqCacheUpgradePath: String? = null
    private var qqPreRevealJob: Job? = null
    private var gifRecordJob: Job? = null
    private var pendingBarometerFallbackRunnable: Runnable? = null
    private var barometerDirectCapturePendingUptimeMs: Long = 0L
    private var barometerDirectCapturePendingPkg: String = ""
    @Volatile
    private var barometerFallbackCaptureInFlight: Boolean = false
    @Volatile
    private var barometerPressGlowView: FingerPressGlowView? = null
    private var barometerPressGlowLp: WindowManager.LayoutParams? = null
    private var activeBarometerPressGen: Int = 0
    private var activeBarometerPressIsRepress: Boolean = false
    private var lastCancelledBarometerPressGen: Int = -1
    private var lastCancelledBarometerPressIsRepress: Boolean = false
    private var lastCancelledBarometerPressUptimeMs: Long = 0L
    private var pendingBarometerPressWatchdog: Runnable? = null
    private var portalDedupJob: Job? = null
    private var lastDuplicateCollectToastUptimeMs: Long = 0L
    private var lastMaxCollectToastUptimeMs: Long = 0L
    private val standaloneHaloFlashViews = mutableListOf<View>()
    private var gifRecordIndicatorView: GifRecordAuroraIndicatorView? = null
    private var gifRecordControlView: GifRecordControlPillView? = null
    private var gifRecordAuroraAnimator: ValueAnimator? = null
    private var screenRegionCaptureController: ScreenRegionCaptureController? = null
    private var lastOverlayBackInterceptActive: Boolean = false
    private var activePortalPayloadType: PayloadType? = null
    private var activePortalImagePath: String? = null
    private val activePortalPinnedPaths = LinkedHashSet<String>()

    private fun pinPortalCapturePath(path: String?) {
        val clean = path?.trim().orEmpty()
        if (clean.isEmpty()) return
        if (activePortalPinnedPaths.add(clean)) {
            PortalBridgeProvider.retainActiveCapturePaths(listOf(clean))
        }
    }

    private fun releaseAllPortalCapturePaths() {
        if (activePortalPinnedPaths.isNotEmpty()) {
            val snapshot = activePortalPinnedPaths.toList()
            activePortalPinnedPaths.clear()
            PortalBridgeProvider.releaseActiveCapturePaths(snapshot)
        }
    }
    @Volatile
    private var gestureBarChargeView: GestureBarChargeView? = null
    @Volatile
    private var isGestureBarTransitioning: Boolean = false
    private var lumaCaptureJob: Job? = null
    private var cachedBackdropLuma: BackdropContrastResolver.LumaGrid? = null
    private var cachedBackdropUptimeMs: Long = 0L
    private var activeDragTextView: TextView? = null
    private var activeCollectBadgeView: TextView? = null
    private var activeTextUseLight: Boolean? = null
    private var activeTextIsDarkTheme: Boolean = false
    private var activeTextShadowColor: Int = BackdropContrastResolver.DARK_TEXT_SHADOW
    private var liveCardLumaReceived: Boolean = false
    private var activeDragCardRevealed: Boolean = false
    private var pendingCardRevealFallback: Runnable? = null
    private var pendingBackStackPulseRunnable: Runnable? = null
    private var lastAdaptiveColorCheckMs: Long = 0L
    private var textColorAnimator: ValueAnimator? = null
    private var activeCollectAppendHandler: ((PortalPayload) -> Unit)? = null
    private var activeHoldingCardCheck: (() -> Boolean)? = null
    @Volatile
    private var activeDockExpanded: Boolean = false
    private var gifRecordFadeAnimator: ValueAnimator? = null
    private var lastDragTiltX: Int = Int.MIN_VALUE
    private var currentDragTiltDeg: Float = 0f
    private val dragTiltSettleRunnable = Runnable { settleDragCardTilt() }
    private val flyingCollectDialogs = mutableSetOf<Dialog>()
    private val flyingCollectViews = mutableSetOf<View>()
    private val pinnedSlotViews = mutableMapOf<String, View>()
    private val pinnedIconViews = mutableMapOf<String, ImageView>()
    private val pinnedSlotLumas = mutableMapOf<String, Float>()
    private var pinnedFooterUseLight: Boolean? = null
    private var pinnedLumaLocked: Boolean = false
    private var pinnedLumaSettleRunnable: Runnable? = null
    private var dockIsDarkTheme: Boolean = false
    private var pinnedFooterCurrentTint: Int = BackdropContrastResolver.DARK_ICON_COLOR
    private var pinnedDividerCurrentColor: Int = OverlayDesignTokens.LIGHT_DIVIDER
    private var pinnedFooterTintAnimator: ValueAnimator? = null
    private var pinnedDividerTopView: View? = null
    private val argbEvaluator = ArgbEvaluator()
    private var overlayGuardJob: Job? = null
    private var systemDismissReceiver: BroadcastReceiver? = null
    private var screenshotObserver: ContentObserver? = null
    private var overlayShownAtUptimeMs: Long = 0L
    private var dismissing = false
    private var pointerSessionActive = false
    private var pointerSessionPilfered = false
    private var lastHostPingPkg: String = ""
    private var lastHostPingMs: Long = 0L
    private var fallbackScrollActive = false
    private var fallbackScrollLastX = 0f
    private var fallbackScrollLastY = 0f
    private var fallbackScrollAccumX = 0f
    private var fallbackScrollAccumY = 0f
    private var fallbackScrollLastSendMs = 0L
    private var fallbackAxisLock: Int = 0
    private var secondaryTransferPending = false
    private var secondaryTransferDone = false
    private val unscopedTapHintShownPkgs = mutableSetOf<String>()
    private var pendingUnscopedTapHintRunnable: Runnable? = null
    private val activeAnimators = mutableListOf<ValueAnimator>()
    private val dialogAnimators = mutableMapOf<Dialog, ValueAnimator>()
    private val viewSprings = mutableMapOf<Pair<View, DynamicAnimation.ViewProperty>, SpringAnimation>()
    private var lastDragTiltTimeNs: Long = 0L
    private var currentDragTiltVelDegPerSec: Float = 0f
    private val pendingDismissDialogs = mutableSetOf<Dialog>()

    private var pendingDragDialog: Dialog? = null
    private var pendingDragX = 0
    private var pendingDragY = 0
    private var pendingHoverRawX = 0f
    private var pendingHoverRawY = 0f
    private var pendingDragHoverHandler: ((Float, Float) -> Unit)? = null
    private var hasPendingDragFrame = false
    private var dragFrameScheduled = false

    // Lightweight per-frame magnetic pull offset (only ticks during slot enter/leave convergence).
    private var dragBaseWindowX = 0
    private var dragBaseWindowY = 0
    private var hasDragBaseWindow = false
    private var dragCardActivelyDragging = false
    private var lastDragPointerRawX = 0f
    private var lastDragPointerRawY = 0f
    private var currentMagneticPullX = 0f
    private var currentMagneticPullY = 0f
    private var targetMagneticPullX = 0f
    private var targetMagneticPullY = 0f
    private var dragOffsetTickerActive = false
    private var dragOffsetLastFrameNanos = 0L
    private var dragMotionTargetCenterProvider: (() -> Pair<Float, Float>?)? = null

    private val dragOffsetTickerCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!dragOffsetTickerActive || dismissing || !hasDragBaseWindow || !dragCardActivelyDragging) {
                dragOffsetTickerActive = false
                dragOffsetLastFrameNanos = 0L
                return
            }
            if (hasPendingDragFrame) {
                dragOffsetTickerActive = false
                return
            }
            val dlg = dragDialog
            if (dlg == null || !dlg.isShowing) {
                dragOffsetTickerActive = false
                dragOffsetLastFrameNanos = 0L
                return
            }
            val stillAnimating = stepDragMotionOffsets(frameTimeNanos)
            val finalX = (dragBaseWindowX + currentMagneticPullX).roundToInt()
            val finalY = (dragBaseWindowY + currentMagneticPullY).roundToInt()
            updateDialogWindowPosition(dlg, finalX, finalY)
            if (stillAnimating) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                dragOffsetTickerActive = false
                dragOffsetLastFrameNanos = 0L
            }
        }
    }

    private fun updateDragMotionTargets(
        pointerX: Float,
        pointerY: Float
    ) {
        val magCenter = if (dragCardActivelyDragging) dragMotionTargetCenterProvider?.invoke() else null
        if (magCenter != null) {
            val pull = computeMagneticPullOffset(
                pointerX = pointerX,
                pointerY = pointerY,
                targetCenterX = magCenter.first,
                targetCenterY = magCenter.second,
                maxPullPx = dp(6).toFloat(),
                influenceRadiusPx = dp(104).toFloat()
            )
            targetMagneticPullX = pull.x
            targetMagneticPullY = pull.y
        } else {
            targetMagneticPullX = 0f
            targetMagneticPullY = 0f
        }
    }

    private fun stepDragMotionOffsets(frameTimeNanos: Long): Boolean {
        if (OverlayDesignTokens.isReducedMotion()) {
            currentMagneticPullX = targetMagneticPullX
            currentMagneticPullY = targetMagneticPullY
            dragOffsetLastFrameNanos = frameTimeNanos
            return false
        }
        // Fast idle short-circuit: zero Choreographer/Binder work when not hovering a slot.
        if (targetMagneticPullX == 0f &&
            targetMagneticPullY == 0f &&
            abs(currentMagneticPullX) <= 0.5f &&
            abs(currentMagneticPullY) <= 0.5f
        ) {
            currentMagneticPullX = 0f
            currentMagneticPullY = 0f
            dragOffsetLastFrameNanos = frameTimeNanos
            return false
        }
        val dtSec = if (dragOffsetLastFrameNanos <= 0L || frameTimeNanos <= dragOffsetLastFrameNanos) {
            1f / 120f
        } else {
            ((frameTimeNanos - dragOffsetLastFrameNanos).coerceIn(1_000_000L, 40_000_000L)) / 1_000_000_000f
        }
        dragOffsetLastFrameNanos = frameTimeNanos
        val pullBlend = OverlayDesignTokens.dampFactor(24f, dtSec)

        fun chase(cur: Float, target: Float, blend: Float): Pair<Float, Boolean> {
            val diff = target - cur
            return if (abs(diff) <= 0.5f) {
                target to false
            } else {
                (cur + diff * blend) to true
            }
        }

        val (nextPullX, pullXMoving) = chase(currentMagneticPullX, targetMagneticPullX, pullBlend)
        val (nextPullY, pullYMoving) = chase(currentMagneticPullY, targetMagneticPullY, pullBlend)
        currentMagneticPullX = nextPullX
        currentMagneticPullY = nextPullY
        return pullXMoving || pullYMoving
    }

    private fun ensureDragOffsetTickerRunning() {
        if (!dragOffsetTickerActive && !dismissing && hasDragBaseWindow && dragCardActivelyDragging) {
            dragOffsetTickerActive = true
            Choreographer.getInstance().postFrameCallback(dragOffsetTickerCallback)
        }
    }

    private fun refreshDragMotionOffsetsIfDragging() {
        if (!dragCardActivelyDragging || !hasDragBaseWindow || dismissing) return
        updateDragMotionTargets(
            pointerX = lastDragPointerRawX,
            pointerY = lastDragPointerRawY
        )
        if (abs(targetMagneticPullX - currentMagneticPullX) > 0.5f ||
            abs(targetMagneticPullY - currentMagneticPullY) > 0.5f
        ) {
            ensureDragOffsetTickerRunning()
        }
    }

    private fun stopDragOffsetTicker() {
        if (dragOffsetTickerActive) {
            dragOffsetTickerActive = false
            Choreographer.getInstance().removeFrameCallback(dragOffsetTickerCallback)
        }
        dragOffsetLastFrameNanos = 0L
    }

    private fun resetDragMotionOffsets() {
        stopDragOffsetTicker()
        dragCardActivelyDragging = false
        hasDragBaseWindow = false
        dragBaseWindowX = 0
        dragBaseWindowY = 0
        currentMagneticPullX = 0f
        currentMagneticPullY = 0f
        targetMagneticPullX = 0f
        targetMagneticPullY = 0f
    }

    private val dragFrameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        dragFrameScheduled = false
        if (!hasPendingDragFrame || dismissing) {
            hasPendingDragFrame = false
            pendingDragDialog = null
            pendingDragHoverHandler = null
            return@FrameCallback
        }
        val dlg = pendingDragDialog
        val x = pendingDragX
        val y = pendingDragY
        val hx = pendingHoverRawX
        val hy = pendingHoverRawY
        val hoverHandler = pendingDragHoverHandler
        hasPendingDragFrame = false
        lastDragPointerRawX = hx
        lastDragPointerRawY = hy
        // Update hover state FIRST so magnetic target reflects the newly entered slot on frame 0.
        hoverHandler?.invoke(hx, hy)
        if (dlg != null && dlg.isShowing) {
            if (dlg === dragDialog) {
                dragBaseWindowX = x
                dragBaseWindowY = y
                hasDragBaseWindow = true
                updateDragMotionTargets(pointerX = hx, pointerY = hy)
                val stillAnimating = stepDragMotionOffsets(frameTimeNanos)
                val finalX = (x + currentMagneticPullX).roundToInt()
                val finalY = (y + currentMagneticPullY).roundToInt()
                updateDialogWindowPosition(dlg, finalX, finalY)
                if (stillAnimating) {
                    ensureDragOffsetTickerRunning()
                }
            } else {
                updateDialogWindowPosition(dlg, x, y)
            }
        }
    }

    private fun scheduleDragFrame(
        dialog: Dialog,
        targetX: Int,
        targetY: Int,
        hoverRawX: Float,
        hoverRawY: Float,
        onHover: (Float, Float) -> Unit
    ) {
        pendingDragDialog = dialog
        pendingDragX = targetX
        pendingDragY = targetY
        pendingHoverRawX = hoverRawX
        pendingHoverRawY = hoverRawY
        pendingDragHoverHandler = onHover
        hasPendingDragFrame = true
        if (!dragFrameScheduled) {
            dragFrameScheduled = true
            Choreographer.getInstance().postFrameCallback(dragFrameCallback)
        }
    }

    private fun cancelPendingDragFrame() {
        if (dragFrameScheduled) {
            Choreographer.getInstance().removeFrameCallback(dragFrameCallback)
        }
        stopDragOffsetTicker()
        dragFrameScheduled = false
        hasPendingDragFrame = false
        pendingDragDialog = null
        pendingDragHoverHandler = null
    }

    private var chargingView: GlowHaloView? = null
    private var chargingAnimator: ValueAnimator? = null
    private var activeChargingPayload: PortalPayload? = null
    private var activeChargingHasLockedRect: Boolean = false
    private var isCharging = false
    private var activePortalUpgradeHandler: ((PayloadType, String) -> Unit)? = null
    private var activePortalSourcePkg: String = ""
    private var activePortalTouchX: Float = -1f
    private var activePortalTouchY: Float = -1f
    private var activeDragImageView: ImageView? = null

    private var cachedInstalledPkgs: Set<String> = emptySet()
    private var lastPkgScanMs: Long = 0L
    private val roundedIconCache = LinkedHashMap<String, Bitmap>()

    private var activePointerCallback: ((Int, Float, Float) -> Unit)? = null
    private val pointerMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg: Message ->
            observedSystemServerSignal = true
            when (msg.what) {
                SystemServerHook.MSG_BAROMETER_REPRESS_PROGRESS -> {
                    val data = msg.peekData()
                    val progress = data?.getFloat(PortalBridgeProvider.KEY_PRESS_PROGRESS, 0f) ?: 0f
                    val generation = data?.getInt(PortalBridgeProvider.KEY_PRESS_GENERATION, 0) ?: 0
                    updateBarometerPressFeedback(
                        progress = progress,
                        touchX = msg.arg1.toFloat(),
                        touchY = msg.arg2.toFloat(),
                        generation = generation,
                        isRepress = true
                    )
                }

                SystemServerHook.MSG_BAROMETER_REPRESS_CANCEL -> {
                    cancelBarometerPressFeedback(
                        generation = msg.arg1,
                        animate = msg.arg2 != 0,
                        isRepress = true
                    )
                }

                else -> {
                    activePointerCallback?.invoke(msg.what, msg.arg1.toFloat(), msg.arg2.toFloat())
                }
            }
            true
        }
    )

    private var lastNightModeMask: Int =
        appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    private var lastOrientation: Int = appContext.resources.configuration.orientation
    private var lastScreenWidthDp: Int = appContext.resources.configuration.screenWidthDp
    private var lastScreenHeightDp: Int = appContext.resources.configuration.screenHeightDp
    private var lastDensityDpi: Int = appContext.resources.configuration.densityDpi

    private val configObserver = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val nextMask = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val nextOrientation = newConfig.orientation
            val nextWidthDp = newConfig.screenWidthDp
            val nextHeightDp = newConfig.screenHeightDp
            val nextDensityDpi = newConfig.densityDpi
            val densityChanged = nextDensityDpi != lastDensityDpi
            val geometryOrThemeChanged = nextMask != lastNightModeMask ||
                nextOrientation != lastOrientation ||
                nextWidthDp != lastScreenWidthDp ||
                nextHeightDp != lastScreenHeightDp ||
                densityChanged
            if (geometryOrThemeChanged) {
                lastNightModeMask = nextMask
                lastOrientation = nextOrientation
                lastScreenWidthDp = nextWidthDp
                lastScreenHeightDp = nextHeightDp
                lastDensityDpi = nextDensityDpi
                if (densityChanged) {
                    roundedIconCache.clear()
                }
                if (dockDialog?.isShowing == true ||
                    dragDialog?.isShowing == true ||
                    bigBangController != null ||
                    transferStationController.isPanelOpen ||
                    backdropView != null ||
                    isCharging
                ) {
                    dismissOverlayImmediate()
                } else if (transferStationController.isTriggerShowing && lastShownTriggerRect != null) {
                    val screenBounds = realScreenBounds()
                    if (NativeSidebarGeometry.isCompactLandscape(
                            screenBounds.width(),
                            screenBounds.height(),
                            appContext.resources.displayMetrics.density
                        )
                    ) {
                        clearTriggerShownCache()
                        transferStationController.hideTriggerButton(animate = true)
                    } else {
                        val rect = lastObservedSidebarRect
                        if (rect != null && TransferStationStore.count() > 0) {
                            handleNativeSidebarShown(rect, trustExactSignal = currentSessionHasExact)
                        }
                    }
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() {
            roundedIconCache.clear()
            transferStationController.onLowMemory()
        }
    }

    init {
        PortalPrefs.init(appContext)
        TransferStationStore.init(appContext)
        ShareTargetScanner.warmUpAsync(appContext)
        appContext.registerComponentCallbacks(configObserver)
        TransferStationStore.addListener(stashListener)
        syncStashObserverRegistration(TransferStationStore.count() > 0)
        runCatching {
            val prefsIntent = Intent(SystemServerHook.ACTION_CAPTURE_PREFS).apply {
                setPackage(appContext.packageName)
                putExtra(
                    SystemServerHook.KEY_GESTURE_BAR_CAPTURE,
                    PortalPrefs.settings.value.gestureBarScreenCapture
                )
                putExtra(
                    SystemServerHook.KEY_BAROMETER_PRESS_CAPTURE,
                    PortalPrefs.settings.value.barometerPressScreenCapture
                )
                putExtra(
                    SystemServerHook.KEY_BAROMETER_THRESHOLD_HPA,
                    PortalPrefs.settings.value.barometerPressThresholdHpa
                )
                putExtra(
                    SystemServerHook.KEY_BAROMETER_ACTION_MODE,
                    PortalPrefs.settings.value.barometerPressActionMode
                )
            }
            appContext.sendBroadcast(prefsIntent)
        }
    }

    private fun isLivePointerFeedAvailable(): Boolean =
        HyperHaloApp.isModuleActivated() || observedSystemServerSignal

    private fun resolveForegroundPackageViaUsageStats(excludedFg: Set<String>): String {
        if (!hasUsageStatsPermission()) return ""
        val usm = appContext.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return ""
        val now = System.currentTimeMillis()
        val pkg = queryLatestResumedPackage(usm, now - 120_000L, now)
        return pkg?.takeIf { it.isNotBlank() && it !in excludedFg }.orEmpty()
    }

    private fun onStashItemsChanged(items: List<StashItem>) {
        syncStashObserverRegistration(items.isNotEmpty())
        transferStationController.pruneThumbCache(items)
        if (transferStationController.isPanelOpen) {
            transferStationController.syncItemsChanged(items)
            val hasText = items.any { it.text.isNotBlank() }
            if (!hasText) {
                pinnedSlotViews["copy"]?.let { copySlot ->
                    if (copySlot.visibility != View.GONE) {
                        copySlot.visibility = View.GONE
                        dockDialog?.window?.decorView?.invalidateOutline()
                    }
                }
            }
        }
        if (items.isEmpty()) {
            pendingSettingsSidebarFallback?.let { mainHandler.removeCallbacks(it) }
            pendingSettingsSidebarFallback = null
            pendingApproxSidebarRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingApproxSidebarRunnable = null
            lastObservedSidebarRect = null
            lastObservedSidebarExactMs = 0L
            pendingSidebarRect = null
            pendingSidebarRectUptimeMs = 0L
            pendingSidebarRectExact = false
            currentSessionHasExact = false
            pendingSidebarWmsNarrow = false
            lastShownWmsNarrow = false
            clearTriggerShownCache()
            transferStationController.hideTriggerButton(animate = true)
        } else if (transferStationController.isTriggerShowing &&
            lastShownTriggerRect != null &&
            !transferStationController.isPanelOpen &&
            !transferStationController.isNativeDragging &&
            dockDialog?.isShowing != true &&
            !isCharging
        ) {
            if (!currentSessionHasExact && !isNativeToolBoxShowing()) {
                handleNativeSidebarHidden()
                return
            }
            val rect = lastObservedSidebarRect ?: return
            val isDark = isSystemDarkMode()
            lastShownTriggerRect = rect
            lastShownTriggerCount = items.size
            lastShownTriggerDark = isDark
            transferStationController.showOrUpdateTriggerButton(
                sidebarRect = rect,
                count = items.size,
                isDark = isDark
            ) { side, sidebarRect ->
                openTransferStation(side, sidebarRect)
            }
        }
    }

    private fun clearTriggerShownCache() {
        lastShownTriggerRect = null
        lastShownTriggerCount = 0
        lastShownTriggerDark = null
    }

    private fun syncStashObserverRegistration(active: Boolean, force: Boolean = false) {
        if (!force && active == stashObserverRegistered) return
        stashObserverRegistered = active
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_STASH_OBSERVER).apply {
                setPackage(appContext.packageName)
                putExtra("active", active)
                if (active) {
                    putExtra("messenger", sidebarObserverMessenger)
                }
            }
            appContext.sendBroadcast(intent)
        }
        if (active) {
            if (sidebarBoundsObserver == null) {
                val obs = object : ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean) {
                        syncNativeSidebarFromSettings()
                    }
                }
                sidebarBoundsObserver = obs
                runCatching {
                    appContext.contentResolver.registerContentObserver(
                        Settings.Secure.getUriFor("sidebar_bounds"),
                        false,
                        obs
                    )
                }
            }
            if (toolBoxStateObserver == null) {
                val obs = object : ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean) {
                        syncNativeSidebarFromSettings()
                    }
                }
                toolBoxStateObserver = obs
                runCatching {
                    appContext.contentResolver.registerContentObserver(
                        Settings.Global.getUriFor("tool_box_show_state"),
                        false,
                        obs
                    )
                }
            }
            syncNativeSidebarFromSettings()
        } else {
            pendingSettingsSidebarFallback?.let { mainHandler.removeCallbacks(it) }
            pendingSettingsSidebarFallback = null
            pendingApproxSidebarRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingApproxSidebarRunnable = null
            sidebarBoundsObserver?.let { obs ->
                runCatching { appContext.contentResolver.unregisterContentObserver(obs) }
            }
            sidebarBoundsObserver = null
            toolBoxStateObserver?.let { obs ->
                runCatching { appContext.contentResolver.unregisterContentObserver(obs) }
            }
            toolBoxStateObserver = null
        }
    }

    private fun realScreenBounds(): Rect {
        val wmBounds = runCatching { windowManager?.maximumWindowMetrics?.bounds }.getOrNull()
        if (wmBounds != null && wmBounds.width() > 0 && wmBounds.height() > 0) {
            return wmBounds
        }
        val dm = appContext.resources.displayMetrics
        return Rect(0, 0, dm.widthPixels, dm.heightPixels)
    }

    private fun isNativeToolBoxShowing(): Boolean = runCatching {
        Settings.Global.getInt(appContext.contentResolver, "tool_box_show_state", 0) != 0
    }.getOrDefault(false)

    private fun syncNativeSidebarFromSettings() {
        val state = if (isNativeToolBoxShowing()) 1 else 0
        if (state == 0) {
            pendingSettingsSidebarFallback?.let { mainHandler.removeCallbacks(it) }
            pendingSettingsSidebarFallback = null
            handleNativeSidebarHidden()
            return
        }
        if (TransferStationStore.isEmpty() || dockDialog?.isShowing == true || transferStationController.isPanelOpen || isCharging) {
            return
        }
        // Request an immediate live window scan from SystemServerHook.
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_STASH_OBSERVER).apply {
                setPackage(appContext.packageName)
                putExtra("active", true)
                putExtra("rescan", true)
                putExtra("messenger", sidebarObserverMessenger)
            }
            appContext.sendBroadcast(intent)
        }
        val existingRect = lastObservedSidebarRect
        if (existingRect != null) {
            if (!transferStationController.isTriggerShowing) {
                handleNativeSidebarShown(existingRect)
            }
            return
        }
        val now = SystemClock.uptimeMillis()
        val freshPending = pendingSidebarRect
        if (pendingSidebarRectExact && freshPending != null && (now - pendingSidebarRectUptimeMs) <= 400L) {
            handleNativeSidebarShown(freshPending)
            return
        }
        pendingSettingsSidebarFallback?.let { mainHandler.removeCallbacks(it) }
        val fallback = Runnable {
            pendingSettingsSidebarFallback = null
            if (lastObservedSidebarRect != null ||
                pendingApproxSidebarRunnable != null ||
                currentSessionHasExact ||
                isCharging ||
                dockDialog?.isShowing == true ||
                transferStationController.isPanelOpen
            ) {
                return@Runnable
            }
            if (TransferStationStore.count() <= 0) return@Runnable
            if (!isNativeToolBoxShowing()) return@Runnable
            val bounds = realScreenBounds()
            val screenW = bounds.width()
            val screenH = bounds.height()
            val density = appContext.resources.displayMetrics.density
            if (NativeSidebarGeometry.isCompactLandscape(screenW, screenH, density)) return@Runnable
            val rawBounds = runCatching {
                Settings.Secure.getString(appContext.contentResolver, "sidebar_bounds")
            }.getOrNull()
            val dockLoc = runCatching {
                Settings.Global.getInt(appContext.contentResolver, "dock_line_location", 0)
            }.getOrDefault(0)
            val handleBounds = NativeSidebarGeometry.selectHandleBounds(
                raw = rawBounds,
                screenW = screenW,
                preferredSide = null,
                preferredY = null,
                dockLineLocation = dockLoc
            )
            if (handleBounds == null && HyperHaloApp.isModuleActivated()) {
                return@Runnable
            }
            val resolved = NativeSidebarGeometry.resolveVisualSidebarRect(
                windowFrame = null,
                windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
                windowGravity = 0,
                handleBounds = handleBounds,
                dockLineLocation = dockLoc,
                screenW = screenW,
                screenH = screenH,
                density = density
            )
            if (resolved != null) {
                handleNativeSidebarShown(resolved)
            }
        }
        pendingSettingsSidebarFallback = fallback
        mainHandler.postDelayed(fallback, 650L)
    }

    internal fun onNativeSidebarShownFromBridge(
        rect: NativeSidebarGeometry.ScreenRect,
        exact: Boolean = false,
        topAppPackage: String = "",
        wmsNarrow: Boolean = false
    ) {
        observedSystemServerSignal = true
        if (topAppPackage.isNotBlank() &&
            topAppPackage != NativeSidebarGeometry.SECURITY_CENTER_PKG &&
            topAppPackage != appContext.packageName &&
            topAppPackage != "com.android.systemui"
        ) {
            lastObservedTopAppPkg = topAppPackage
        }
        val now = SystemClock.uptimeMillis()
        if (exact) {
            hasReceivedViewExactSidebar = true
            currentSessionHasExact = true
            pendingSidebarWmsNarrow = false
            lastShownWmsNarrow = false
            pendingApproxSidebarRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingApproxSidebarRunnable = null
            pendingSettingsSidebarFallback?.let { mainHandler.removeCallbacks(it) }
            pendingSettingsSidebarFallback = null
            lastObservedSidebarExactMs = now
            pendingSidebarRect = rect
            pendingSidebarRectUptimeMs = now
            pendingSidebarRectExact = true
            if (TransferStationStore.count() > 0 && !stashObserverRegistered) {
                syncStashObserverRegistration(active = true, force = true)
            }
            handleNativeSidebarShown(rect, trustExactSignal = true)
            return
        }

        val currentIsNarrow = if (transferStationController.isTriggerShowing) {
            lastShownWmsNarrow
        } else {
            pendingSidebarWmsNarrow
        }
        val currentAgeMs = (now - pendingSidebarRectUptimeMs).coerceAtLeast(0L)
        if (!NativeSidebarGeometry.shouldAcceptApproxSidebarUpdate(
                currentSessionHasExact = currentSessionHasExact,
                lastExactMs = lastObservedSidebarExactMs,
                nowMs = now,
                currentIsNarrow = currentIsNarrow,
                incomingIsNarrow = wmsNarrow,
                currentAgeMs = currentAgeMs
            )
        ) {
            return
        }
        if (!isNativeToolBoxShowing()) {
            pendingApproxSidebarRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingApproxSidebarRunnable = null
            clearTriggerShownCache()
            transferStationController.hideTriggerButton(animate = true)
            return
        }
        pendingSidebarRect = rect
        pendingSidebarRectUptimeMs = now
        pendingSidebarRectExact = false
        pendingSidebarWmsNarrow = wmsNarrow
        // Always hold non-view-exact WMS bounds behind a one-shot grace timer so
        // SecurityCenterSidebarHook's exact bounds can arrive before the trigger first renders.
        if (!transferStationController.isTriggerShowing) {
            if (pendingApproxSidebarRunnable != null) {
                // One-shot grace timer already armed; pendingSidebarRect is updated above—never reset the timer.
                return
            }
            val graceMs = NativeSidebarGeometry.computeApproxSidebarGraceMs(
                hasReceivedViewExact = hasReceivedViewExactSidebar,
                wmsNarrow = wmsNarrow
            )
            val approxRect = rect
            val approxRunnable = Runnable {
                pendingApproxSidebarRunnable = null
                if (!isNativeToolBoxShowing()) return@Runnable
                val latestNow = SystemClock.uptimeMillis()
                if (currentSessionHasExact ||
                    (lastObservedSidebarExactMs > 0L && (latestNow - lastObservedSidebarExactMs) < 1500L)
                ) {
                    return@Runnable
                }
                lastShownWmsNarrow = pendingSidebarWmsNarrow
                handleNativeSidebarShown(pendingSidebarRect ?: approxRect)
            }
            pendingApproxSidebarRunnable = approxRunnable
            mainHandler.postDelayed(approxRunnable, graceMs)
            return
        }
        lastShownWmsNarrow = wmsNarrow
        handleNativeSidebarShown(rect)
    }

    internal fun onNativeSidebarHiddenFromBridge() {
        handleNativeSidebarHidden()
    }

    private fun handleNativeSidebarShown(
        rect: NativeSidebarGeometry.ScreenRect,
        trustExactSignal: Boolean = false
    ) {
        pendingSettingsSidebarFallback?.let { mainHandler.removeCallbacks(it) }
        pendingSettingsSidebarFallback = null
        pendingApproxSidebarRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingApproxSidebarRunnable = null
        if (!trustExactSignal && !isNativeToolBoxShowing()) {
            handleNativeSidebarHidden()
            return
        }
        val bounds = realScreenBounds()
        if (NativeSidebarGeometry.isCompactLandscape(
                bounds.width(),
                bounds.height(),
                appContext.resources.displayMetrics.density
            )
        ) {
            clearTriggerShownCache()
            transferStationController.hideTriggerButton(animate = true)
            return
        }
        val count = TransferStationStore.count()
        if (count <= 0) {
            clearTriggerShownCache()
            transferStationController.hideTriggerButton(animate = true)
            return
        }
        if (isCharging || dockDialog?.isShowing == true || transferStationController.isPanelOpen || transferStationController.isNativeDragging) {
            return
        }
        if (!Settings.canDrawOverlays(appContext)) return
        lastObservedSidebarRect = rect
        lastKnownSidebarRectForTap = rect
        lastKnownSidebarSideForTap = if (rect.centerX < bounds.width() / 2) PortalSide.LEFT else PortalSide.RIGHT
        lastKnownSidebarTapExpireMs = SystemClock.uptimeMillis() + 2500L
        val isDark = isSystemDarkMode()
        if (shouldSkipRedundantTriggerUpdate(
                isTriggerShowing = transferStationController.isTriggerShowing,
                lastRect = lastShownTriggerRect,
                lastCount = lastShownTriggerCount,
                lastDark = lastShownTriggerDark,
                nextRect = rect,
                nextCount = count,
                nextDark = isDark
            )
        ) {
            return
        }
        lastShownTriggerRect = rect
        lastShownTriggerCount = count
        lastShownTriggerDark = isDark
        DiagnosticLogger.i(
            "NativeSidebar",
            "show trigger rect=$rect exact=$currentSessionHasExact wmsNarrow=$lastShownWmsNarrow"
        )
        transferStationController.showOrUpdateTriggerButton(
            sidebarRect = rect,
            count = count,
            isDark = isDark
        ) { side, sidebarRect ->
            openTransferStation(side, sidebarRect)
        }
    }

    internal fun onOpenTransferStationFromTriggerTap() {
        if (TransferStationStore.isEmpty() || transferStationController.isPanelOpen || dockDialog?.isShowing == true) {
            return
        }
        val now = SystemClock.uptimeMillis()
        val rect = lastObservedSidebarRect
            ?: lastKnownSidebarRectForTap?.takeIf { now <= lastKnownSidebarTapExpireMs }
            ?: return
        val side = if (rect.centerX < realScreenBounds().width() / 2) PortalSide.LEFT else PortalSide.RIGHT
        openTransferStation(side, rect)
    }

    internal fun onCollectItemFromBridge(payload: PortalPayload) {
        dismissBarometerPressFeedback(burst = true, animate = true)
        activeCollectAppendHandler?.invoke(payload)
    }

    private fun resolveActiveCaptureTargetPackage(activeSourcePkg: String): String {
        val excluded = setOf(
            appContext.packageName,
            NativeSidebarGeometry.SECURITY_CENTER_PKG,
            "com.android.systemui",
            "com.miui.contentextension"
        )
        val (latestPkg, latestMs) = PortalBridgeProvider.getLatestResumedHost()
        if (latestPkg.isNotBlank() && latestPkg !in excluded && latestMs >= overlayShownAtUptimeMs) {
            return latestPkg
        }
        return activeSourcePkg.takeIf { it.isNotBlank() && it !in excluded }
            ?: lastObservedTopAppPkg.takeIf { it.isNotBlank() && it !in excluded }
            ?: latestPkg.takeIf { it.isNotBlank() && it !in excluded }
            .orEmpty()
    }

    private fun pingHostMessengerIfNeeded(targetPkg: String) {
        if (targetPkg.isBlank()) return
        if (PortalBridgeProvider.getHostMessenger(targetPkg) != null) return
        val now = SystemClock.uptimeMillis()
        if (lastHostPingPkg == targetPkg && now - lastHostPingMs < 2000L) return
        lastHostPingPkg = targetPkg
        lastHostPingMs = now
        runCatching {
            val intent = Intent(ContentCaptureHook.ACTION_PING_HOST_MESSENGER).apply {
                setPackage(targetPkg)
                putExtra("target_pkg", targetPkg)
            }
            appContext.sendBroadcast(intent)
        }
        runCatching {
            val replay = Intent(SystemServerHook.ACTION_REPLAY_HOST_MESSENGER).apply {
                setPackage(appContext.packageName)
                putExtra("target_pkg", targetPkg)
            }
            appContext.sendBroadcast(replay)
        }
    }

    private fun updateBackdropTouchable(touchable: Boolean) {
        val view = backdropView ?: return
        if (!view.isAttachedToWindow) return
        val lp = view.layoutParams as? WindowManager.LayoutParams ?: return
        val wantNotTouchable = !touchable
        val hasNotTouchable = (lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
        val hasNotFocusable = (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
        if (wantNotTouchable == hasNotTouchable && wantNotTouchable == hasNotFocusable) return
        lp.flags = if (wantNotTouchable) {
            lp.flags or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        } else {
            lp.flags and
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv() and
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        }
        runCatching { windowManager?.updateViewLayout(view, lp) }
        if (touchable) {
            (view as? BackDismissFrameLayout)?.rebindBackCallback()
            view.requestFocus()
        }
        syncOverlayBackInterceptState()
    }

    private fun sendHostCommand(targetPkg: String, what: Int, arg1: Int = 0, arg2: Int = 0): Boolean {
        if (targetPkg.isBlank()) return false
        val messenger = PortalBridgeProvider.getHostMessenger(targetPkg) ?: return false
        return runCatching {
            messenger.send(Message.obtain(null, what, arg1, arg2))
            true
        }.getOrDefault(false)
    }

    private fun forwardSecondaryTouchToHost(
        action: Int,
        rawX: Float,
        rawY: Float,
        fallbackSourcePkg: String = ""
    ) {
        val targetPkg = resolveActiveCaptureTargetPackage(fallbackSourcePkg)
        if (action == MotionEvent.ACTION_DOWN) {
            fallbackScrollActive = false
            fallbackScrollAccumX = 0f
            fallbackScrollAccumY = 0f
            fallbackScrollLastSendMs = 0L
            fallbackAxisLock = 0
            secondaryTransferPending = false
            secondaryTransferDone = false
            if (targetPkg.isNotBlank() &&
                sendHostCommand(
                    targetPkg,
                    ContentCaptureHook.MSG_HOST_FORWARD_TOUCH_DOWN,
                    rawX.roundToInt(),
                    rawY.roundToInt()
                )
            ) {
                return
            }
            if (targetPkg.isNotBlank()) {
                pingHostMessengerIfNeeded(targetPkg)
                DiagnosticLogger.w("PortalOverlayController", "forwardSecondaryTouchToHost fallback for $targetPkg (no messenger)")
            }
            val backdropTouchable = backdropView?.let { v ->
                val lp = v.layoutParams as? WindowManager.LayoutParams
                v.isAttachedToWindow && lp != null && (lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
            } == true
            if (backdropTouchable && isLivePointerFeedAvailable()) {
                secondaryTransferPending = true
                val sessionTok = overlaySessionToken
                val replyMessenger = Messenger(
                    Handler(Looper.getMainLooper()) { msg ->
                        if (dismissing || overlaySessionToken != sessionTok) return@Handler true
                        if (msg.what == SystemServerHook.MSG_TRANSFER_RESULT) {
                            secondaryTransferPending = false
                            if (msg.arg1 == 1) {
                                secondaryTransferDone = true
                                fallbackScrollActive = false
                            } else {
                                fallbackScrollActive = true
                            }
                        }
                        true
                    }
                )
                runCatching {
                    val intent = Intent(SystemServerHook.ACTION_TRANSFER_SECONDARY_TOUCH).apply {
                        setPackage(appContext.packageName)
                        putExtra("raw_x", rawX)
                        putExtra("raw_y", rawY)
                        putExtra("target_pkg", targetPkg)
                        putExtra("messenger", replyMessenger)
                    }
                    appContext.sendBroadcast(intent)
                }
                fallbackScrollLastX = rawX
                fallbackScrollLastY = rawY
                return
            }
            fallbackScrollActive = true
            fallbackScrollLastX = rawX
            fallbackScrollLastY = rawY
            return
        }

        if (secondaryTransferPending || secondaryTransferDone) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                secondaryTransferPending = false
                secondaryTransferDone = false
            }
            return
        }

        if (fallbackScrollActive) {
            if (action == MotionEvent.ACTION_MOVE) {
                val dx = rawX - fallbackScrollLastX
                val dy = rawY - fallbackScrollLastY
                fallbackScrollLastX = rawX
                fallbackScrollLastY = rawY
                fallbackScrollAccumX += dx
                fallbackScrollAccumY += dy
                val now = SystemClock.uptimeMillis()
                if (fallbackAxisLock == 0 && hypot(fallbackScrollAccumX, fallbackScrollAccumY) >= dp(6)) {
                    fallbackAxisLock = if (kotlin.math.abs(fallbackScrollAccumY) >= kotlin.math.abs(fallbackScrollAccumX)) 1 else 2
                }
                if (now - fallbackScrollLastSendMs >= 16L &&
                    hypot(fallbackScrollAccumX, fallbackScrollAccumY) >= dp(4)
                ) {
                    val stepPx = dp(64).toFloat().coerceAtLeast(120f)
                    val vscroll = if (fallbackAxisLock == 2) 0f else (fallbackScrollAccumY / stepPx).coerceIn(-3f, 3f)
                    val hscroll = if (fallbackAxisLock == 1) 0f else (-fallbackScrollAccumX / stepPx).coerceIn(-3f, 3f)
                    fallbackScrollAccumX = 0f
                    fallbackScrollAccumY = 0f
                    fallbackScrollLastSendMs = now
                    if (vscroll != 0f || hscroll != 0f) {
                        runCatching {
                            val intent = Intent(SystemServerHook.ACTION_INJECT_SCROLL).apply {
                                setPackage(appContext.packageName)
                                putExtra("x", rawX)
                                putExtra("y", rawY)
                                putExtra("vscroll", vscroll)
                                putExtra("hscroll", hscroll)
                            }
                            appContext.sendBroadcast(intent)
                        }
                    }
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                fallbackScrollActive = false
                fallbackScrollAccumX = 0f
                fallbackScrollAccumY = 0f
                fallbackAxisLock = 0
            }
            return
        }

        if (targetPkg.isBlank()) return
        val what = when (action) {
            MotionEvent.ACTION_MOVE -> ContentCaptureHook.MSG_HOST_FORWARD_TOUCH_MOVE
            MotionEvent.ACTION_UP -> ContentCaptureHook.MSG_HOST_FORWARD_TOUCH_UP
            MotionEvent.ACTION_CANCEL -> ContentCaptureHook.MSG_HOST_FORWARD_TOUCH_CANCEL
            else -> return
        }
        sendHostCommand(targetPkg, what, rawX.roundToInt(), rawY.roundToInt())
    }

    private fun sendBackPressToHost(fallbackSourcePkg: String = "") {
        val targetPkg = resolveActiveCaptureTargetPackage(fallbackSourcePkg)
        if (targetPkg.isNotBlank() && sendHostCommand(targetPkg, ContentCaptureHook.MSG_HOST_BACK_PRESS)) {
            return
        }
        if (targetPkg.isNotBlank()) {
            pingHostMessengerIfNeeded(targetPkg)
            DiagnosticLogger.w("PortalOverlayController", "sendBackPressToHost fallback ACTION_INJECT_BACK for $targetPkg")
        } else {
            DiagnosticLogger.w("PortalOverlayController", "sendBackPressToHost fallback ACTION_INJECT_BACK (empty targetPkg)")
        }
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_INJECT_BACK).apply {
                setPackage(appContext.packageName)
            }
            appContext.sendBroadcast(intent)
        }
    }

    private fun dismissRecentAppPopup(sourcePkg: String) {
        if (!PortalPrefs.settings.value.autoDismissNativePopup) return
        val targetPkg = resolveActiveCaptureTargetPackage(sourcePkg)
        if (targetPkg.isBlank()) return
        if (sendHostCommand(targetPkg, ContentCaptureHook.MSG_HOST_DISMISS_RECENT_POPUP)) return
        pingHostMessengerIfNeeded(targetPkg)
        if (isLivePointerFeedAvailable()) {
            runCatching {
                val intent = Intent(SystemServerHook.ACTION_DISMISS_RECENT_APP_POPUP).apply {
                    setPackage(appContext.packageName)
                    putExtra("target_pkg", targetPkg)
                }
                appContext.sendBroadcast(intent)
            }
        }
    }

    private fun handleNativeSidebarHidden() {
        observedSystemServerSignal = true
        pendingSettingsSidebarFallback?.let { mainHandler.removeCallbacks(it) }
        pendingSettingsSidebarFallback = null
        pendingApproxSidebarRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingApproxSidebarRunnable = null
        lastObservedSidebarRect = null
        lastObservedSidebarExactMs = 0L
        pendingSidebarRect = null
        pendingSidebarRectUptimeMs = 0L
        pendingSidebarRectExact = false
        currentSessionHasExact = false
        pendingSidebarWmsNarrow = false
        lastShownWmsNarrow = false
        clearTriggerShownCache()
        transferStationController.hideTriggerButton(animate = true)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun openTransferStation(
        side: PortalSide,
        nativeSidebarRect: NativeSidebarGeometry.ScreenRect
    ) {
        if (TransferStationStore.isEmpty()) return
        val openNow = SystemClock.uptimeMillis()
        if (openNow - lastOpenTransferStationUptimeMs < 500L) return
        lastOpenTransferStationUptimeMs = openNow
        val excludedFg = setOf(
            appContext.packageName,
            NativeSidebarGeometry.SECURITY_CENTER_PKG,
            "com.android.systemui",
            "com.miui.contentextension"
        )
        val foregroundPkg = lastObservedTopAppPkg.takeIf { it.isNotBlank() && it !in excludedFg }
            ?: PortalBridgeProvider.getLatestResumedHost().first
                .takeIf { it.isNotBlank() && it !in excludedFg }
            ?: resolveForegroundPackageViaUsageStats(excludedFg)
        if (isLivePointerFeedAvailable()) {
            runCatching {
                val dismissIntent = Intent(SystemServerHook.ACTION_DISMISS_NATIVE_SIDEBAR).apply {
                    setPackage(appContext.packageName)
                }
                appContext.sendBroadcast(dismissIntent)
            }
        }

        dismissOverlayImmediate(animateHideTrigger = true)
        dismissing = false
        overlayShownAtUptimeMs = SystemClock.uptimeMillis()
        installOverlaySystemGuards(foregroundPkg)

        val stashItems = TransferStationStore.items()
        val isDark = isSystemDarkMode()
        val screenBounds = realScreenBounds()
        val screenW = screenBounds.width()
        val screenH = screenBounds.height()

        val hasText = stashItems.any { it.text.isNotBlank() }
        val firstImg = stashItems.firstOrNull { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
        val representativePayload = PortalPayload(
            type = if (firstImg != null) firstImg.payloadType else PayloadType.TEXT,
            text = if (hasText) TransferStationStore.mergeTexts(stashItems) else "",
            imagePath = firstImg?.imagePath
        )
        val installedPkgs = getInstalledPackagesCached()
        val shareSnapshot = ShareTargetScanner.getSnapshotCached(appContext)
        val matches = IntentRouter.matchBatch(
            stashItems,
            installedPkgs,
            onlyInstalled = true,
            discoveredShareApps = shareSnapshot.apps
        ).ifEmpty {
            IntentRouter.matchBatch(
                stashItems,
                installedPkgs,
                onlyInstalled = false,
                discoveredShareApps = shareSnapshot.apps
            )
        }
        val pinnedMatches = IntentRouter.pinnedUtilityMatches(representativePayload)
            .filterNot { SecondaryActions.isStashRule(it.rule) }
            .let { list -> if (hasText) list else list.filterNot { SecondaryActions.isCopyRule(it.rule) } }
        val hasPinnedZone = pinnedMatches.isNotEmpty()

        // Transparent backdrop (tap outside or back gesture dismisses both dock and transfer station panel)
        val attachTransferBackdrop: () -> Unit = {
            val existing = backdropView
            if (existing != null && existing.isAttachedToWindow) {
                existing.animate().cancel()
                val lp = existing.layoutParams as? WindowManager.LayoutParams
                val clearFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                if (lp != null && (lp.flags and clearFlags) != 0) {
                    lp.flags = lp.flags and clearFlags.inv()
                    runCatching { windowManager?.updateViewLayout(existing, lp) }
                }
                existing.requestFocus()
                existing.animate().alpha(1f).setDuration(140L).start()
            } else {
                val backdrop = BackDismissFrameLayout(
                    context = appContext,
                    edgeZonePx = dp(32),
                    swipeThresholdPx = dp(28),
                    screenWidthPx = screenW,
                    onBackTriggered = { animateAndDismiss(null, backdropView) }
                ).apply {
                    setBackgroundColor(Color.parseColor(if (isDark) "#16000000" else "#0A000000"))
                    alpha = 0f
                    setOnClickListener { animateAndDismiss(null, this) }
                }
                val backdropParams = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    title = "HyperHaloBackdrop"
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        fitInsetsTypes = 0
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    }
                }
                backdropView = backdrop
                runCatching { windowManager?.addView(backdrop, backdropParams) }
                backdrop.animate().alpha(1f).setDuration(150L).start()
                syncOverlayBackInterceptState()
            }
        }
        attachTransferBackdrop()

        // Dock matching native sidebar's side and vertical center
        val dDialog = createOverlayDialog(touchable = true, noLimits = true)
        val dockTargets = mutableListOf<DockTarget>()
        val dockWidth = dp(66)
        val dockCard = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = true
            clipToPadding = true
            setPadding(dp(3), dp(4), dp(3), dp(4))
        }
        val iconListLayout = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }
        val dockVerticalPadPx = dp(18)
        val pinnedReservePx = if (hasPinnedZone) {
            pinnedMatches.size * dp(48) +
                (pinnedMatches.size - 1).coerceAtLeast(0) * dp(6) +
                dp(22) +
                dockVerticalPadPx
        } else {
            dockVerticalPadPx
        }
        val totalMaxDockH = (screenH * 0.58f).toInt()
        val scrollMaxH = (totalMaxDockH - pinnedReservePx).coerceAtLeast(dp(200))
        val dockScroll = MaxHeightScrollView(appContext, scrollMaxH).apply {
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = true
            clipToPadding = true
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BOUNDS
            layoutParams = LinearLayout.LayoutParams(
                dp(60),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(iconListLayout)
        }
        dockCard.addView(dockScroll)

        var activeDockSide: PortalSide? = null
        val executeStashTarget: (DockTarget, List<StashItem>, Set<Long>) -> Unit = handler@{ target, itemsToSend, idsToRemove ->
            if (dismissing || dockDialog !== dDialog) {
                return@handler
            }
            dismissing = true
            if (target.match.rule.id == "bigbang" || target.match.rule.schemeTemplate == "action://big_bang") {
                val textItems = itemsToSend.filter { it.kind == StashItemKind.TEXT && it.text.isNotBlank() }
                val imageItems = itemsToSend.filter { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
                if (imageItems.isEmpty()) {
                    val merged = TransferStationStore.mergeTexts(textItems)
                    dismissOverlayImmediate()
                    if (merged.isNotBlank()) {
                        TransferStationStore.removeByIds(appContext, idsToRemove)
                        val targetSide = activeDockSide ?: side
                        mainHandler.post {
                            showPortal(
                                PortalPayload(
                                    type = PayloadType.TEXT,
                                    text = merged,
                                    sourcePackage = textItems.firstOrNull()?.sourcePackage.orEmpty(),
                                    preferredSide = targetSide
                                ),
                                overrideSide = targetSide,
                                openBigBangDirectly = true
                            )
                        }
                    } else {
                        SystemToastHelper.show(appContext, "请先选择包含文字的条目")
                    }
                } else {
                    // Snapshot items and keep them in TransferStationStore until OCR finishes
                    // so images remain on disk during async AICR recognition (and stay safe if OCR fails).
                    val snapshotItems = itemsToSend.toList()
                    val progressMsg = when {
                        textItems.isNotEmpty() -> "正在识别图片文字并与文本合并…"
                        imageItems.size > 1 -> "正在识别 ${imageItems.size} 张图片中的文字…"
                        else -> "正在调用澎湃 AICR 识字…"
                    }
                    dismissOverlayImmediate()
                    val ocrToken = overlaySessionToken
                    SystemToastHelper.show(appContext, progressMsg)
                    ocrJob?.cancel()
                    ocrJob = controllerScope.launch {
                        val segments = mutableListOf<String>()
                        val succeededIds = linkedSetOf<Long>()
                        var failedImageCount = 0
                        var lastError = ""
                        for (item in snapshotItems) {
                            when {
                                item.kind == StashItemKind.TEXT && item.text.isNotBlank() -> {
                                    segments += item.text.trim()
                                    succeededIds += item.id
                                }
                                item.kind == StashItemKind.IMAGE && !item.imagePath.isNullOrBlank() -> {
                                    val res = AicrOcrClient.recognizeImageFile(appContext, item.imagePath)
                                    if (res.status == AicrOcrClient.Status.OK && res.text.isNotBlank()) {
                                        segments += res.text.trim()
                                        succeededIds += item.id
                                    } else {
                                        failedImageCount++
                                        if (res.diagnostic.isNotBlank()) {
                                            lastError = res.diagnostic
                                        }
                                    }
                                }
                            }
                        }
                        val combined = segments.joinToString("\n\n").trim()
                        if (combined.isNotBlank()) {
                            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                            val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                            val canPop = (pm == null || pm.isInteractive) &&
                                (km == null || !km.isKeyguardLocked) &&
                                overlaySessionToken == ocrToken &&
                                dockDialog == null &&
                                bigBangController == null &&
                                !transferStationController.isPanelOpen
                            if (canPop) {
                                if (succeededIds.isNotEmpty()) {
                                    TransferStationStore.removeByIds(appContext, succeededIds)
                                }
                                if (failedImageCount > 0) {
                                    SystemToastHelper.show(
                                        appContext,
                                        "另有 $failedImageCount 张图片未识别出文字，已保留在中转站"
                                    )
                                }
                                val targetSide = activeDockSide ?: side
                                showPortal(
                                    PortalPayload(
                                        type = PayloadType.TEXT,
                                        text = combined,
                                        sourcePackage = snapshotItems.firstOrNull()?.sourcePackage.orEmpty(),
                                        preferredSide = targetSide
                                    ),
                                    overrideSide = targetSide,
                                    openBigBangDirectly = true
                                )
                            } else {
                                TransferStationStore.addFromPayload(
                                    appContext,
                                    PortalPayload(
                                        type = PayloadType.TEXT,
                                        text = combined,
                                        sourcePackage = snapshotItems.firstOrNull()?.sourcePackage.orEmpty()
                                    )
                                )
                                SystemToastHelper.show(appContext, "文字已识别并存入中转站，请重新打开查看")
                            }
                        } else {
                            SystemToastHelper.show(
                                appContext,
                                lastError.ifBlank { "未在图片中识别到文字" },
                                Toast.LENGTH_SHORT
                            )
                        }
                    }
                }
            } else {
                val snapshotItems = itemsToSend.toList()
                val slotLoc = IntArray(2)
                target.view.getLocationOnScreen(slotLoc)
                val targetCX = if (target.view.width > 0) slotLoc[0] + target.view.width / 2 else screenW / 2
                val targetCY = if (target.view.height > 0) slotLoc[1] + target.view.height / 2 else screenH / 2
                target.view.animate().cancel()
                cancelViewSprings(target.view)
                target.view.animate()
                    .scaleX(0.88f)
                    .scaleY(0.88f)
                    .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                    .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                    .withEndAction {
                        target.view.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                            .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                            .start()
                    }
                    .start()
                backdropView?.animate()?.cancel()
                backdropView?.animate()?.alpha(0f)?.setDuration(OverlayDesignTokens.CARD_EXIT_MS)?.start()
                if (dDialog.isShowing && (dDialog.window?.attributes?.alpha ?: 0f) > 0.01f) {
                    val curX = dDialog.window?.attributes?.x ?: dp(11)
                    val curAlpha = dDialog.window?.attributes?.alpha ?: 1f
                    animateDialogWindow(
                        dialog = dDialog,
                        fromX = curX,
                        toX = -dp(56),
                        fromAlpha = curAlpha,
                        toAlpha = 0f,
                        durationMs = OverlayDesignTokens.CARD_EXIT_MS,
                        interpolator = OverlayDesignTokens.effectsExitInterpolator()
                    )
                }
                transferStationController.animateLiveDragCardSuctionTo(targetCX, targetCY, 125L) {
                    val primaryPkg = resolveTransferPrimarySourcePackage(snapshotItems, foregroundPkg)
                    val hasImageItem = snapshotItems.any { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
                    PortalUsageMemory.recordUsage(appContext, primaryPkg, hasImageItem, target.match.rule.id)
                    val ok = HyperFreeformLauncher.launchStashItems(
                        appContext,
                        target.match,
                        snapshotItems
                    ) { consumedIds ->
                        if (consumedIds.isNotEmpty()) {
                            TransferStationStore.removeByIds(appContext, consumedIds)
                        }
                    }
                    if (!ok) {
                        DiagnosticLogger.w(
                            "PortalOverlayController",
                            "TransferStation launchStashItems returned false for rule=${target.match.rule.id}"
                        )
                    }
                    dismissOverlayImmediate()
                }
            }
        }

        var currentTransferRuleIds = emptyList<String>()
        val rebuildTransferDockIcons: (List<RouteMatch>) -> Unit = { currentMatches ->
            val nextRuleIds = currentMatches.map { it.rule.id }
            if (nextRuleIds != currentTransferRuleIds) {
                currentTransferRuleIds = nextRuleIds
                iconListLayout.removeAllViews()
                dockTargets.removeAll { !it.isPinned }
                currentMatches.forEachIndexed { idx, match ->
                    val slotFrame = FrameLayout(appContext).apply {
                        val size = dp(48)
                        layoutParams = LinearLayout.LayoutParams(size, size).apply {
                            bottomMargin = if (idx == currentMatches.lastIndex) 0 else dp(8)
                        }
                        clipChildren = false
                        clipToPadding = false
                        background = GradientDrawable().apply {
                            setColor(Color.TRANSPARENT)
                            cornerRadius = dp(OverlayDesignTokens.DOCK_SLOT_RADIUS_DP).toFloat()
                        }
                        setPadding(dp(1), dp(1), dp(1), dp(1))
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(v: View, outline: Outline) {
                                val pad = dp(1)
                                val w = v.width - pad * 2
                                val h = v.height - pad * 2
                                if (w > 0 && h > 0) {
                                    val r = w * (12f / 46f)
                                    outline.setRoundRect(pad, pad, v.width - pad, v.height - pad, r)
                                    outline.alpha = 0.85f
                                }
                            }
                        }
                        outlineAmbientShadowColor = Color.parseColor(if (isDark) "#29000000" else "#16000000")
                        outlineSpotShadowColor = Color.parseColor(if (isDark) "#4D000000" else "#26000000")
                    }
                    val iconView = ImageView(appContext).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setImageBitmap(loadCachedRuleIconBitmap(match.rule))
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    }
                    slotFrame.addView(iconView)
                    attachSlotPressScale(slotFrame)
                    val target = DockTarget(match, slotFrame, slotFrame, isPinned = false)
                    slotFrame.setOnClickListener { v ->
                        OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                        val chosenItems = transferStationController.currentTargetItems()
                        if (chosenItems.isNotEmpty()) {
                            executeStashTarget(target, chosenItems, chosenItems.map { it.id }.toSet())
                        }
                    }
                    iconListLayout.addView(slotFrame)
                    dockTargets += target
                }
            }
        }
        rebuildTransferDockIcons(matches)

        if (hasPinnedZone) {
            clearPinnedIconState()
            val dividerThickness = dp(1).coerceAtLeast(1)
            val dividerGroup = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(dp(38), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                    bottomMargin = dp(4)
                }
            }
            val topEtch = View(appContext).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dividerThickness)
                background = GradientDrawable().apply {
                    setColor(if (isDark) OverlayDesignTokens.DARK_DIVIDER else OverlayDesignTokens.LIGHT_DIVIDER)
                    cornerRadius = dividerThickness / 2f
                }
            }
            pinnedDividerTopView = topEtch
            dividerGroup.addView(topEtch)
            dockCard.addView(dividerGroup)

            val pinnedLayout = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                clipChildren = false
                clipToPadding = false
                setPadding(dp(6), dp(4), dp(6), dp(5))
            }
            val glyphSizePx = dp(44).coerceAtLeast(1)
            val initialIconTint = if (isDark) BackdropContrastResolver.LIGHT_ICON_COLOR else BackdropContrastResolver.DARK_ICON_COLOR
            dockIsDarkTheme = isDark
            pinnedFooterUseLight = null
            pinnedFooterCurrentTint = initialIconTint
            pinnedDividerCurrentColor = if (isDark) OverlayDesignTokens.DARK_DIVIDER else OverlayDesignTokens.LIGHT_DIVIDER
            pinnedMatches.forEachIndexed { idx, match ->
                val slotFrame = FrameLayout(appContext).apply {
                    val size = dp(48)
                    layoutParams = LinearLayout.LayoutParams(size, size).apply {
                        bottomMargin = if (idx == pinnedMatches.lastIndex) 0 else dp(6)
                    }
                    clipChildren = false
                    clipToPadding = false
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = dp(OverlayDesignTokens.PINNED_SLOT_RADIUS_DP).toFloat()
                    }
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                }
                val iconView = ImageView(appContext).apply {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setImageBitmap(BuiltInRuleIcons.loadPinnedUtilityMask(match.rule.id, glyphSizePx))
                    colorFilter = PorterDuffColorFilter(initialIconTint, PorterDuff.Mode.SRC_IN)
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                slotFrame.addView(iconView)
                attachSlotPressScale(slotFrame)
                pinnedSlotViews[match.rule.id] = slotFrame
                pinnedIconViews[match.rule.id] = iconView
                val target = DockTarget(match, slotFrame, slotFrame, isPinned = true)
                slotFrame.setOnClickListener { v ->
                    OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                    val chosenItems = transferStationController.currentTargetItems()
                    if (chosenItems.isNotEmpty()) {
                        executeStashTarget(target, chosenItems, chosenItems.map { it.id }.toSet())
                    }
                }
                pinnedLayout.addView(slotFrame)
                dockTargets += target
            }
            dockCard.addView(pinnedLayout)
        }

        // Arm DockCard as native Drag & Drop receiver so converged stash items can drop onto any Dock icon!
        val dockCardLoc = IntArray(2)
        val dockScrollLoc = IntArray(2)
        val density = appContext.resources.displayMetrics.density
        var dragHoverTarget: DockTarget? = null
        var activeTransferHoverProbe: (() -> DockTarget?)? = null
        val transferHoverElevationPx = dp(4).toFloat()
        val executeStashSubAction: (SubAction, Pair<Int, Int>?, List<StashItem>, Set<Long>) -> Unit = handler@{ sub, subCenter, itemsToSend, idsToRemove ->
            if (dismissing || dockDialog !== dDialog) {
                return@handler
            }
            dismissing = true
            val snapshotItems = itemsToSend.toList()
            val targetCX = subCenter?.first ?: (screenW / 2)
            val targetCY = subCenter?.second ?: (screenH / 2)
            backdropView?.animate()?.cancel()
            backdropView?.animate()?.alpha(0f)?.setDuration(OverlayDesignTokens.CARD_EXIT_MS)?.start()
            if (dDialog.isShowing && (dDialog.window?.attributes?.alpha ?: 0f) > 0.01f) {
                val curX = dDialog.window?.attributes?.x ?: dp(11)
                val curAlpha = dDialog.window?.attributes?.alpha ?: 1f
                animateDialogWindow(
                    dialog = dDialog,
                    fromX = curX,
                    toX = -dp(56),
                    fromAlpha = curAlpha,
                    toAlpha = 0f,
                    durationMs = OverlayDesignTokens.CARD_EXIT_MS,
                    interpolator = OverlayDesignTokens.effectsExitInterpolator()
                )
            }
            sub.copyBeforeLaunch?.let { text ->
                HyperFreeformLauncher.copyTextReliably(appContext, text)
                val toast = sub.copyToast?.takeIf { it.isNotBlank() } ?: "内容已复制"
                SystemToastHelper.show(appContext, toast)
            }
            transferStationController.animateLiveDragCardSuctionTo(targetCX, targetCY, 125L) {
                val primaryPkg = resolveTransferPrimarySourcePackage(snapshotItems, foregroundPkg)
                val hasImageItem = snapshotItems.any { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
                val usageRuleId = if (SecondaryActions.isWeChatRule(sub.match.rule)) "wechat" else sub.match.rule.id
                PortalUsageMemory.recordUsage(appContext, primaryPkg, hasImageItem, usageRuleId)
                val ok = if (sub.preservePayloadType && (snapshotItems.size > 1 || hasImageItem)) {
                    HyperFreeformLauncher.launchStashItems(
                        appContext,
                        sub.match,
                        snapshotItems
                    ) { consumedIds ->
                        if (consumedIds.isNotEmpty()) {
                            TransferStationStore.removeByIds(appContext, consumedIds)
                        }
                    }
                } else {
                    val mergedText = TransferStationStore.mergeTexts(snapshotItems)
                    val payloadToRun = PortalPayload(
                        type = PayloadType.TEXT,
                        text = mergedText.ifBlank { sub.match.queryText },
                        sourcePackage = primaryPkg,
                        preferredSide = activeDockSide ?: side
                    )
                    val launched = HyperFreeformLauncher.launchMatch(appContext, sub.match, payloadToRun)
                    if (launched && idsToRemove.isNotEmpty()) {
                        TransferStationStore.removeByIds(appContext, idsToRemove)
                    }
                    launched
                }
                if (!ok) {
                    DiagnosticLogger.w(
                        "PortalOverlayController",
                        "TransferStation sub-action launch returned false for sub=${sub.id}"
                    )
                }
                dismissOverlayImmediate()
            }
        }

        val transferSecondaryCapsule = SecondaryCapsule(appContext, windowManager, isDark) {
            createOverlayDialog(touchable = false, noLimits = true)
        }
        activeCapsule = transferSecondaryCapsule
        val transferDwellRings = HashMap<View, SlotDwellRingDrawable>()
        var transferPendingDwellRingTarget: DockTarget? = null
        var transferPendingDwellRingRunnable: Runnable? = null
        var transferDwellTarget: DockTarget? = null
        var transferDwellElapsed = false
        var transferCapsuleOwnedTarget: DockTarget? = null
        var transferCapsuleExitDebounceScheduled = false
        var transferQrText: String? = null
        var transferQrJob: Job? = null
        var lastTransferRawX = -1f
        var lastTransferRawY = -1f
        val transferSlotLoc = IntArray(2)
        val transferDockLoc = IntArray(2)
        val transferCapsuleDwellMs = 500L
        val transferCapsuleExitDebounceMs = 150L
        val transferDwellRingShowDelayMs = 110L
        val transferOwnedHoverColor = Color.parseColor(if (isDark) "#29FFFFFF" else "#59FFFFFF")
        val transferOwnedHoverStroke = Color.parseColor(if (isDark) "#66FFFFFF" else "#B8FFFFFF")

        val effectiveTransferSecondaryPayload: () -> PortalPayload = {
            val items = transferStationController.activeNativeDragSession()?.items
                ?.takeIf { it.isNotEmpty() }
                ?: transferStationController.currentTargetItems()
            val mergedText = TransferStationStore.mergeTexts(items)
            val firstImg = items.firstOrNull { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
            if (firstImg != null) {
                PortalPayload(
                    type = firstImg.payloadType,
                    text = mergedText,
                    imagePath = firstImg.imagePath,
                    sourcePackage = firstImg.sourcePackage.ifBlank { foregroundPkg }
                )
            } else {
                PortalPayload(
                    type = PayloadType.TEXT,
                    text = mergedText,
                    sourcePackage = items.firstOrNull()?.sourcePackage.orEmpty().ifBlank { foregroundPkg }
                )
            }
        }

        val cancelTransferPendingDwellRing = {
            transferPendingDwellRingRunnable?.let { mainHandler.removeCallbacks(it) }
            transferPendingDwellRingRunnable = null
            transferPendingDwellRingTarget = null
        }

        val cancelTransferDwellRing: (DockTarget?, Boolean) -> Unit = { target, animate ->
            if (target != null && transferPendingDwellRingTarget === target) {
                cancelTransferPendingDwellRing()
            }
            val view = target?.view
            if (view != null) {
                val ring = transferDwellRings[view]
                if (ring != null) {
                    ring.cancelAndFadeOut(view, animate) {
                        if (transferDwellRings[view] === ring) {
                            transferDwellRings.remove(view)
                        }
                    }
                }
            }
        }

        val scheduleTransferDwellRing: (DockTarget, Long) -> Unit = { target, durationMs ->
            cancelTransferPendingDwellRing()
            val view = target.view
            val sweepDurationMs = computeDwellRingSweepDurationMs(durationMs, transferDwellRingShowDelayMs)
            val showDelayMs = (durationMs - sweepDurationMs).coerceAtLeast(0L)
            transferPendingDwellRingTarget = target
            val task = Runnable {
                transferPendingDwellRingRunnable = null
                if (dismissing || activeCapsule !== transferSecondaryCapsule || dragHoverTarget !== target || transferPendingDwellRingTarget !== target) {
                    transferPendingDwellRingTarget = null
                    return@Runnable
                }
                transferPendingDwellRingTarget = null
                transferDwellRings.remove(view)?.stopImmediate(view)
                val ring = SlotDwellRingDrawable(density = density, isDark = isDark)
                transferDwellRings[view] = ring
                view.foreground = ring
                ring.startDwell(sweepDurationMs)
            }
            transferPendingDwellRingRunnable = task
            if (showDelayMs <= 0L) {
                task.run()
            } else {
                mainHandler.postDelayed(task, showDelayMs)
            }
        }

        val completeTransferDwellRing: (DockTarget) -> Unit = { target ->
            if (transferPendingDwellRingTarget === target) {
                cancelTransferPendingDwellRing()
            }
            val view = target.view
            val ring = transferDwellRings[view]
            if (ring != null) {
                ring.completeWithPulse(view) {
                    if (transferDwellRings[view] === ring) {
                        transferDwellRings.remove(view)
                    }
                }
            }
        }

        lateinit var transferDwellRunnable: Runnable
        lateinit var transferCapsuleExitDebounceRunnable: Runnable

        val cancelTransferCapsuleDwell: (Boolean) -> Unit = { animate ->
            mainHandler.removeCallbacks(transferDwellRunnable)
            mainHandler.removeCallbacks(transferCapsuleExitDebounceRunnable)
            transferCapsuleExitDebounceScheduled = false
            cancelTransferPendingDwellRing()
            cancelTransferDwellRing(transferDwellTarget, animate)
            val prevOwned = transferCapsuleOwnedTarget
            transferCapsuleOwnedTarget = null
            if (prevOwned != null && !prevOwned.isPinned) {
                (prevOwned.highlightView.background as? GradientDrawable)?.apply {
                    setColor(Color.TRANSPARENT)
                    setStroke(0, Color.TRANSPARENT)
                }
            }
            transferDwellTarget = null
            transferDwellElapsed = false
            transferSecondaryCapsule.dismiss(animate = animate)
        }

        val showTransferCapsuleForActive: () -> Unit = {
            val target = transferDwellTarget
            val shownSide = activeDockSide
            if (target != null && shownSide != null && !dismissing &&
                activeCapsule === transferSecondaryCapsule && dragHoverTarget === target
            ) {
                val repPayload = effectiveTransferSecondaryPayload()
                val shareTargets = shareSnapshot.activitiesByPackage[target.match.rule.packageName]
                    ?.let { app ->
                        if (repPayload.hasImage) app.imageActivities else app.textActivities
                    }
                    .orEmpty()
                val actions = SecondaryActions.resolve(
                    parent = target.match,
                    payload = repPayload,
                    qrText = transferQrText,
                    installedPackages = installedPkgs,
                    shareTargets = shareTargets
                )
                if (actions.isEmpty()) {
                    cancelTransferDwellRing(target, true)
                } else {
                    completeTransferDwellRing(target)
                    dockCard.getLocationOnScreen(transferDockLoc)
                    target.view.getLocationOnScreen(transferSlotLoc)
                    val triggerBounds = SecondaryCapsuleLayout.RectBounds(
                        left = transferSlotLoc[0],
                        top = transferSlotLoc[1],
                        right = transferSlotLoc[0] + target.view.width,
                        bottom = transferSlotLoc[1] + target.view.height
                    )
                    transferCapsuleOwnedTarget = target
                    (target.highlightView.background as? GradientDrawable)?.apply {
                        setColor(transferOwnedHoverColor)
                        setStroke(dp(1).coerceAtLeast(1), transferOwnedHoverStroke)
                    }
                    transferSecondaryCapsule.show(
                        actions = actions,
                        slotCenterY = transferSlotLoc[1] + target.view.height / 2,
                        triggerRect = triggerBounds,
                        dockLeft = transferDockLoc[0],
                        dockRight = transferDockLoc[0] + dockCard.width,
                        capsuleOnLeft = shownSide == PortalSide.RIGHT,
                        defaultSelectFirst = false,
                        onRevealed = {
                            if (!dismissing && activeCapsule === transferSecondaryCapsule) {
                                OverlayDesignTokens.performHaptic(dockCard, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                            }
                        }
                    )
                }
            }
        }

        transferDwellRunnable = Runnable {
            transferDwellElapsed = true
            showTransferCapsuleForActive()
        }
        transferCapsuleExitDebounceRunnable = Runnable {
            transferCapsuleExitDebounceScheduled = false
            if (dismissing || activeCapsule !== transferSecondaryCapsule || !transferSecondaryCapsule.isShowing) {
                return@Runnable
            }
            cancelTransferCapsuleDwell(true)
        }

        val scheduleTransferCapsuleDwell: (DockTarget?) -> Unit = { target ->
            if (target != null && !target.isPinned && !dismissing) {
                val repPayload = effectiveTransferSecondaryPayload()
                if (SecondaryActions.supportsDwell(target.match.rule, repPayload, shareSnapshot.activitiesByPackage)) {
                    transferDwellTarget = target
                    transferDwellElapsed = false
                    scheduleTransferDwellRing(target, transferCapsuleDwellMs)
                    mainHandler.postDelayed(transferDwellRunnable, transferCapsuleDwellMs)
                }
            }
        }

        val releaseTransferDwellVisuals: () -> Unit = {
            transferQrJob?.cancel()
            transferQrJob = null
            transferQrText = null
            cancelTransferCapsuleDwell(false)
            for ((v, ring) in transferDwellRings.entries.toList()) {
                ring.stopImmediate(v)
            }
            transferDwellRings.clear()
        }
        activeDragCleanup = releaseTransferDwellVisuals

        val pinnedHoverColor = Color.parseColor(if (isDark) "#38FFFFFF" else "#7AFFFFFF")
        val pinnedHoverStroke = Color.parseColor(if (isDark) "#59FFFFFF" else "#B8FFFFFF")
        val computeTransferMagneticPull: (Float, Float, DockTarget?) -> Offset2F = { rawX, rawY, hit ->
            val subCenter = if (transferSecondaryCapsule.isShowing) {
                transferSecondaryCapsule.highlightedChipScreenCenter()
            } else {
                null
            }
            if (subCenter != null) {
                computeMagneticPullOffset(
                    pointerX = rawX,
                    pointerY = rawY,
                    targetCenterX = subCenter.first.toFloat(),
                    targetCenterY = subCenter.second.toFloat(),
                    maxPullPx = dp(6).toFloat(),
                    influenceRadiusPx = dp(104).toFloat()
                )
            } else if (hit != null && hit.view.isAttachedToWindow && hit.view.width > 0 && hit.view.height > 0) {
                hit.view.getLocationOnScreen(reusableDockTargetLoc)
                val targetCX = reusableDockTargetLoc[0] + hit.view.width * 0.5f
                val targetCY = reusableDockTargetLoc[1] + hit.view.height * 0.5f
                computeMagneticPullOffset(
                    pointerX = rawX,
                    pointerY = rawY,
                    targetCenterX = targetCX,
                    targetCenterY = targetCY,
                    maxPullPx = dp(6).toFloat(),
                    influenceRadiusPx = dp(104).toFloat()
                )
            } else {
                Offset2F(0f, 0f)
            }
        }
        val setDragHover: (DockTarget?) -> Unit = { next ->
            if (next !== dragHoverTarget) {
                cancelTransferCapsuleDwell(true)
                val reducedMotion = OverlayDesignTokens.isReducedMotion()
                dragHoverTarget?.let { prev ->
                    cancelViewSprings(prev.view)
                    prev.view.animate().cancel()
                    if (reducedMotion) {
                        prev.view.scaleX = 1f
                        prev.view.scaleY = 1f
                        prev.view.translationZ = 0f
                    } else {
                        prev.view.animate()
                            .setStartDelay(0L)
                            .scaleX(1f)
                            .scaleY(1f)
                            .translationZ(0f)
                            .setDuration(OverlayDesignTokens.HOVER_MS)
                            .setInterpolator(OverlayDesignTokens.effectsHoverInterpolator())
                            .start()
                    }
                    (prev.highlightView.background as? GradientDrawable)?.apply {
                        setColor(Color.TRANSPARENT)
                        setStroke(0, Color.TRANSPARENT)
                    }
                }
                dragHoverTarget = next
                scheduleTransferCapsuleDwell(next)
                next?.let { cur ->
                    val targetZ = if (cur.isPinned) 0f else transferHoverElevationPx
                    cancelViewSprings(cur.view)
                    cur.view.animate().cancel()
                    if (reducedMotion) {
                        cur.view.scaleX = 1.10f
                        cur.view.scaleY = 1.10f
                        cur.view.translationZ = targetZ
                    } else {
                        cur.view.animate()
                            .setStartDelay(0L)
                            .scaleX(1.10f)
                            .scaleY(1.10f)
                            .translationZ(targetZ)
                            .setDuration(OverlayDesignTokens.HOVER_MS)
                            .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                            .start()
                    }
                    if (cur.isPinned) {
                        (cur.highlightView.background as? GradientDrawable)?.apply {
                            setColor(pinnedHoverColor)
                            setStroke(dp(1).coerceAtLeast(1), pinnedHoverStroke)
                        }
                    }
                    OverlayDesignTokens.performHaptic(cur.view, OverlayDesignTokens.HapticTier.TICK)
                }
            }
        }
        val scrollClipLoc = IntArray(2)
        val findDockTargetByScreenY: (Float) -> DockTarget? = { screenY ->
            val loc = reusableDockTargetLoc
            val hasScrollClip = dockScroll.isAttachedToWindow && dockScroll.height > 0
            if (hasScrollClip) {
                dockScroll.getLocationOnScreen(scrollClipLoc)
            }
            val scrollTop = scrollClipLoc[1].toFloat()
            val scrollBottom = (scrollClipLoc[1] + dockScroll.height).toFloat()
            var best: DockTarget? = null
            var bestDist = Float.MAX_VALUE
            for (t in dockTargets) {
                if (t.view.visibility != View.VISIBLE || !t.view.isAttachedToWindow || t.view.height <= 0) {
                    continue
                }
                t.view.getLocationOnScreen(loc)
                val itemTop = loc[1].toFloat()
                val itemBottom = (loc[1] + t.view.height).toFloat()
                if (!t.isPinned && hasScrollClip) {
                    if (itemBottom <= scrollTop || itemTop >= scrollBottom) continue
                    if (screenY < scrollTop - dp(8) || screenY > scrollBottom + dp(8)) continue
                }
                val visibleTop = if (!t.isPinned && hasScrollClip) maxOf(itemTop, scrollTop) else itemTop
                val visibleBottom = if (!t.isPinned && hasScrollClip) minOf(itemBottom, scrollBottom) else itemBottom
                val cy = (visibleTop + visibleBottom) / 2f
                val halfH = (visibleBottom - visibleTop) / 2f
                val dist = abs(screenY - cy)
                if (dist < bestDist && dist <= halfH + dp(12)) {
                    bestDist = dist
                    best = t
                }
            }
            best
        }
        val findDockTargetByLocalY: (Float) -> DockTarget? = { localY ->
            dockCard.getLocationOnScreen(reusableDockTargetLoc)
            findDockTargetByScreenY(reusableDockTargetLoc[1] + localY)
        }
        dockCard.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENTERED, DragEvent.ACTION_DRAG_LOCATION -> {
                    if (!transferSecondaryCapsule.isShowing) {
                        setDragHover(findDockTargetByLocalY(event.y))
                    }
                    true
                }
                DragEvent.ACTION_DRAG_EXITED -> {
                    if (!transferSecondaryCapsule.isShowing) {
                        setDragHover(null)
                    }
                    true
                }
                DragEvent.ACTION_DROP -> {
                    // Always read session from controller — event.localState is null across windows!
                    val session = transferStationController.activeNativeDragSession()
                        ?: (event.localState as? TransferStationController.NativeDragSession)
                    val highlightedSub = if (transferSecondaryCapsule.isShowing) transferSecondaryCapsule.highlighted else null
                    val subCenter = if (highlightedSub != null) transferSecondaryCapsule.highlightedChipScreenCenter() else null
                    val chosen = dragHoverTarget ?: findDockTargetByLocalY(event.y)
                    cancelTransferCapsuleDwell(false)
                    setDragHover(null)
                    if (session != null && highlightedSub != null) {
                        transferStationController.markDropConsumedByDock()
                        OverlayDesignTokens.performHaptic(dockCard, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                        mainHandler.post {
                            executeStashSubAction(highlightedSub, subCenter, session.items, session.itemIds)
                        }
                        true
                    } else if (session != null && chosen != null) {
                        transferStationController.markDropConsumedByDock()
                        OverlayDesignTokens.performHaptic(dockCard, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                        mainHandler.post {
                            executeStashTarget(chosen, session.items, session.itemIds)
                        }
                        true
                    } else {
                        false
                    }
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    cancelTransferCapsuleDwell(false)
                    setDragHover(null)
                    true
                }
                else -> false
            }
        }

        dDialog.setContentView(dockCard, ViewGroup.LayoutParams(dockWidth, ViewGroup.LayoutParams.WRAP_CONTENT))
        val targetOffsetY = (nativeSidebarRect.centerY - screenH / 2)
            .coerceIn(-dp(180), dp(180))
        dDialog.window?.let { win ->
            win.setTitle("HyperHaloDock")
            HyperMaterialHelper.applyWindowGlassBlur(appContext, win, dp(OverlayDesignTokens.PANEL_RADIUS_DP).toFloat(), isDark)
            win.setLayout(dockWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                title = "HyperHaloDock"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = 0
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
                width = dockWidth
                height = WindowManager.LayoutParams.WRAP_CONTENT
                gravity = (if (side == PortalSide.LEFT) Gravity.START else Gravity.END) or Gravity.CENTER_VERTICAL
                x = dp(11)
                y = targetOffsetY
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        dockDialog = dDialog
        val animateTransferSlotEntrance: () -> Unit = {
            if (OverlayDesignTokens.isReducedMotion()) {
                dockTargets.forEach { dt ->
                    val animTarget = (dt.view as? ViewGroup)?.getChildAt(0) ?: dt.view
                    animTarget.animate().cancel()
                    cancelViewSprings(animTarget)
                    animTarget.alpha = 1f
                    animTarget.scaleX = 1f
                    animTarget.scaleY = 1f
                    animTarget.translationY = 0f
                }
            } else {
                val interp = OverlayDesignTokens.spatialStandardSpring()
                dockTargets.forEachIndexed { idx, dt ->
                    val animTarget = (dt.view as? ViewGroup)?.getChildAt(0) ?: dt.view
                    animTarget.animate().cancel()
                    cancelViewSprings(animTarget)
                    animTarget.alpha = 0f
                    animTarget.scaleX = 0.90f
                    animTarget.scaleY = 0.90f
                    animTarget.translationY = dp(8).toFloat()
                    animTarget.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationY(0f)
                        .setStartDelay(idx.coerceAtMost(OverlayDesignTokens.STAGGER_MAX_ITEMS) * OverlayDesignTokens.STAGGER_STEP_MS)
                        .setDuration(OverlayDesignTokens.CARD_ENTER_MS)
                        .setInterpolator(interp)
                        .withEndAction {
                            animTarget.animate().setStartDelay(0L)
                        }
                        .start()
                }
            }
        }
        val preShowHiddenTransferDock: () -> Unit = {
            if (!dismissing && dockDialog === dDialog && !dDialog.isShowing) {
                dDialog.window?.let { win ->
                    val lp = win.attributes
                    lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    lp.x = -(dockWidth + dp(80))
                    lp.alpha = 0f
                    win.attributes = lp
                }
                runCatching { dDialog.show() }.onFailure { err ->
                    DiagnosticLogger.w("PortalOverlayController", "Failed to pre-show hidden transfer dock: ${err.message}")
                }
            }
        }
        val hideTransferDockAnimated: () -> Unit = {
            cancelTransferCapsuleDwell(true)
            if (activeDockSide != null && dDialog.isShowing) {
                val curX = dDialog.window?.attributes?.x ?: dp(11)
                val curAlpha = dDialog.window?.attributes?.alpha ?: 1f
                activeDockSide = null
                animateDialogWindow(
                    dialog = dDialog,
                    fromX = curX,
                    toX = -dp(48),
                    fromAlpha = curAlpha,
                    toAlpha = 0f,
                    durationMs = OverlayDesignTokens.DOCK_COLLAPSE_MS,
                    interpolator = OverlayDesignTokens.effectsExitInterpolator()
                ) {
                    if (activeDockSide == null && dDialog.isShowing) {
                        dDialog.window?.let { win ->
                            val lp = win.attributes
                            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            lp.x = -(dockWidth + dp(80))
                            lp.alpha = 0f
                            if (win.decorView.isAttachedToWindow) {
                                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                            } else {
                                win.attributes = lp
                            }
                        }
                    }
                }
            } else {
                activeDockSide = null
            }
        }
        val ensureTransferDockShownOn: (PortalSide) -> Unit = { targetSide ->
            if (!dismissing && dockDialog === dDialog && !(activeDockSide == targetSide && dDialog.isShowing)) {
                activeDockSide = targetSide
                val slideFromX = -dp(28)
                dialogAnimators.remove(dDialog)?.cancel()
                dDialog.window?.let { win ->
                    val lp = win.attributes
                    lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    lp.gravity = (if (targetSide == PortalSide.LEFT) Gravity.START else Gravity.END) or
                        Gravity.CENTER_VERTICAL
                    lp.x = slideFromX
                    lp.y = targetOffsetY
                    lp.alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
                    if (dDialog.isShowing && win.decorView.isAttachedToWindow) {
                        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                            .onFailure { win.attributes = lp }
                    } else {
                        win.attributes = lp
                    }
                }
                val scaleTarget = dDialog.window?.let { win ->
                    HyperMaterialHelper.resolveScaleTargetView(win).also { st ->
                        if (win.decorView !== st) {
                            win.decorView.scaleX = 1f
                            win.decorView.scaleY = 1f
                        }
                    }
                } ?: dockCard
                scaleTarget.resetPivot()
                scaleTarget.scaleX = 0.94f
                scaleTarget.scaleY = 0.94f
                dockTargets.forEach { dt ->
                    val animTarget = (dt.view as? ViewGroup)?.getChildAt(0) ?: dt.view
                    animTarget.animate().cancel()
                    animTarget.alpha = 0f
                }
                val runSlideIn = {
                    if (!dismissing && dockDialog === dDialog && dDialog.isShowing && activeDockSide == targetSide) {
                        animateTransferSlotEntrance()
                        val st = dDialog.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) } ?: dockCard
                        st.resetPivot()
                        st.animate().cancel()
                        st.animate()
                            .setStartDelay(0L)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(165L)
                            .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                            .start()
                        animateDialogWindow(
                            dialog = dDialog,
                            fromX = slideFromX,
                            toX = dp(11),
                            fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                            toAlpha = 1f,
                            durationMs = 165L,
                            interpolator = OverlayDesignTokens.spatialSnappySpring()
                        ) {
                            if (!dismissing && dockDialog === dDialog) {
                                startDockPinnedLumaWatches(resetCache = true)
                            }
                        }
                    }
                }
                if (!dDialog.isShowing) {
                    runCatching { dDialog.show() }.onSuccess {
                        HyperMaterialHelper.runWhenMaterialReady(dDialog) {
                            runSlideIn()
                        }
                    }.onFailure { err ->
                        DiagnosticLogger.e("PortalOverlayController", "Failed to show lazy dock for TransferStation", err)
                    }
                } else {
                    runSlideIn()
                }
            }
        }

        transferStationController.showPanel(
            side = side,
            isDark = isDark,
            anchorCenterY = nativeSidebarRect.centerY,
            anchorRefH = nativeSidebarRect.height,
            foregroundPackage = foregroundPkg,
            onPrepareBeforeNativeDrag = {
                // Anchor HyperHaloDock (Slot 2) and SecondaryCapsule (Slot 2.5) BEFORE TransferStationController adds the drag back-stack (Slot 3) and front card (Slot 4).
                preShowHiddenTransferDock()
                transferSecondaryCapsule.prepareWindowSlot()
                // Immediately make backdrop untouchable BEFORE startDragAndDrop so it never blocks ACTION_DROP,
                // then fade it out smoothly instead of popping out abruptly.
                val bv = backdropView
                if (bv != null && bv.isAttachedToWindow) {
                    val lp = bv.layoutParams as? WindowManager.LayoutParams
                    if (lp != null) {
                        lp.flags = lp.flags or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        runCatching { windowManager?.updateViewLayout(bv, lp) }
                    }
                    bv.animate().cancel()
                    bv.animate()
                        .alpha(0f)
                        .setDuration(100L)
                        .withEndAction {
                            if (backdropView === bv && !transferStationController.isPanelOpen) {
                                runCatching { windowManager?.removeViewImmediate(bv) }
                                backdropView = null
                            }
                        }
                        .start()
                } else {
                    backdropView = null
                }
            },
            onNativeDragStarted = { session ->
                transferQrText = null
                transferQrJob?.cancel()
                transferQrJob = null
                val qrCandidatePath = session.items.firstOrNull {
                    it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank()
                }?.imagePath
                if (!qrCandidatePath.isNullOrBlank()) {
                    val qrTok = overlaySessionToken
                    transferQrJob = controllerScope.launch {
                        val decoded = withContext(Dispatchers.Default) { QrCodeDecoder.decodeFile(qrCandidatePath) }
                        if (!dismissing && overlaySessionToken == qrTok && decoded != null) {
                            transferQrText = decoded
                            if (transferDwellElapsed && transferDwellTarget != null && !transferSecondaryCapsule.isShowing) {
                                showTransferCapsuleForActive()
                            }
                        }
                    }
                }
                val choreographer = Choreographer.getInstance()
                var transferAutoScrollRunning = false
                var lastAutoScrollNanos = 0L
                var scrollRemainderPx = 0f
                val edgeTriggerPx = dp(52).toFloat()
                val startX = session.startRawX.takeIf { it >= 0f } ?: -1f
                var dragFirstRawX = startX
                var lastPrimaryRawX = startX
                var lastPrimaryRawY = -1f
                var edgeEnterMs = 0L
                var startedInRightEdge = startX >= 0f && startX >= screenW - edgeTriggerPx
                var startedInLeftEdge = startX >= 0f && startX <= edgeTriggerPx
                lateinit var transferAutoScrollFrame: Choreographer.FrameCallback
                val stopTransferAutoScroll = {
                    if (transferAutoScrollRunning) {
                        transferAutoScrollRunning = false
                        choreographer.removeFrameCallback(transferAutoScrollFrame)
                    }
                    lastAutoScrollNanos = 0L
                    scrollRemainderPx = 0f
                }
                val updateTransferHoverState: () -> DockTarget? = {
                    val shownSide = activeDockSide
                    if (shownSide != null && dDialog.isShowing && dockCard.width > 0 && lastPrimaryRawX >= 0f && lastPrimaryRawY >= 0f) {
                        dockCard.getLocationOnScreen(dockCardLoc)
                        val inwardPad = dp(44)
                        val outwardPad = dp(24)
                        val dockLeft = if (shownSide == PortalSide.RIGHT) dockCardLoc[0] - inwardPad else dockCardLoc[0] - outwardPad
                        val dockRight = if (shownSide == PortalSide.LEFT) {
                            dockCardLoc[0] + dockCard.width + inwardPad
                        } else {
                            dockCardLoc[0] + dockCard.width + outwardPad
                        }
                        if (lastPrimaryRawX in dockLeft.toFloat()..dockRight.toFloat()) {
                            findDockTargetByScreenY(lastPrimaryRawY)
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
                transferAutoScrollFrame = Choreographer.FrameCallback { frameTimeNanos ->
                    if (!transferAutoScrollRunning || !transferStationController.isNativeDragging || dismissing || !dDialog.isShowing) {
                        stopTransferAutoScroll()
                        return@FrameCallback
                    }
                    val shownSide = activeDockSide
                    if (shownSide == null || dockCard.width <= 0) {
                        stopTransferAutoScroll()
                        return@FrameCallback
                    }
                    dockCard.getLocationOnScreen(dockCardLoc)
                    dockScroll.getLocationOnScreen(dockScrollLoc)
                    val inwardPad = dp(44)
                    val outwardPad = dp(24)
                    val dockLeft = if (shownSide == PortalSide.RIGHT) dockCardLoc[0] - inwardPad else dockCardLoc[0] - outwardPad
                    val dockRight = if (shownSide == PortalSide.LEFT) dockCardLoc[0] + dockCard.width + inwardPad else dockCardLoc[0] + dockCard.width + outwardPad
                    val inCol = lastPrimaryRawX in dockLeft.toFloat()..dockRight.toFloat()
                    val stepDp = if (inCol) {
                        computeAutoScrollStepDp(
                            rawY = lastPrimaryRawY,
                            scrollTop = dockScrollLoc[1].toFloat(),
                            scrollBottom = (dockScrollLoc[1] + dockScroll.height).toFloat(),
                            dockBottom = (dockCardLoc[1] + dockCard.height).toFloat(),
                            hasPinnedZone = hasPinnedZone,
                            canScrollUp = dockScroll.canScrollVertically(-1),
                            canScrollDown = dockScroll.canScrollVertically(1),
                            density = density
                        )
                    } else {
                        0f
                    }
                    if (stepDp == 0f) {
                        stopTransferAutoScroll()
                        val settledHit = updateTransferHoverState()
                        setDragHover(settledHit)
                        if (lastPrimaryRawX >= 0f && lastPrimaryRawY >= 0f) {
                            val pull = computeTransferMagneticPull(lastPrimaryRawX, lastPrimaryRawY, settledHit)
                            transferStationController.updateLiveDragCardPosition(
                                rawX = lastPrimaryRawX,
                                rawY = lastPrimaryRawY,
                                hoveringDock = settledHit != null,
                                magneticPullX = pull.x,
                                magneticPullY = pull.y
                            )
                        }
                        return@FrameCallback
                    }
                    val dtSec = if (lastAutoScrollNanos == 0L) {
                        1f / 60f
                    } else {
                        ((frameTimeNanos - lastAutoScrollNanos).coerceIn(1_000_000L, 40_000_000L) / 1_000_000_000f)
                    }
                    lastAutoScrollNanos = frameTimeNanos
                    val velocityPxPerSec = stepDp * 60f * density
                    if (scrollRemainderPx * velocityPxPerSec < 0f) scrollRemainderPx = 0f
                    scrollRemainderPx += velocityPxPerSec * dtSec
                    val wholePx = scrollRemainderPx.toInt()
                    if (wholePx != 0) {
                        scrollRemainderPx -= wholePx
                        dockScroll.scrollBy(0, wholePx)
                    }
                    setDragHover(null)
                    choreographer.postFrameCallback(transferAutoScrollFrame)
                }
                activeTransferHoverProbe = updateTransferHoverState
                activeAutoScrollStop = stopTransferAutoScroll
                val transferSwipeRouter = SecondarySwipeRouter(
                    dockViewProvider = {
                        if (activeDockSide != null && dDialog.isShowing && dockCard.width > 0) dockCard else null
                    },
                    dockScrollView = dockScroll,
                    isDockOnRight = { activeDockSide == PortalSide.RIGHT },
                    density = density,
                    onDockScrolled = {
                        val hit = updateTransferHoverState()
                        setDragHover(hit)
                        if (lastPrimaryRawX >= 0f && lastPrimaryRawY >= 0f) {
                            val pull = computeTransferMagneticPull(lastPrimaryRawX, lastPrimaryRawY, hit)
                            transferStationController.updateLiveDragCardPosition(
                                rawX = lastPrimaryRawX,
                                rawY = lastPrimaryRawY,
                                hoveringDock = hit != null,
                                magneticPullX = pull.x,
                                magneticPullY = pull.y
                            )
                        }
                    },
                    forwardToHost = null
                )
                activeSecondarySwipeRouter = transferSwipeRouter
                activePointerCallback = { action, rawX, rawY ->
                    when (action) {
                        SystemServerHook.MSG_SECONDARY_SWIPE_START -> {
                            transferSwipeRouter.onStart(rawX, rawY)
                        }
                        SystemServerHook.MSG_SECONDARY_SWIPE_MOVE -> {
                            transferSwipeRouter.onMove(rawX, rawY)
                        }
                        SystemServerHook.MSG_SECONDARY_SWIPE_END -> {
                            transferSwipeRouter.onEnd(rawX, rawY)
                        }
                        SystemServerHook.MSG_SECONDARY_SWIPE_CANCEL -> {
                            transferSwipeRouter.onCancel(rawX, rawY)
                        }
                        MotionEvent.ACTION_MOVE -> if (transferStationController.isNativeDragging) {
                            lastPrimaryRawX = rawX
                            lastPrimaryRawY = rawY
                            lastTransferRawX = rawX
                            lastTransferRawY = rawY
                            val nowMs = SystemClock.uptimeMillis()
                            if (dragFirstRawX < 0f) {
                                dragFirstRawX = rawX
                                startedInRightEdge = rawX >= screenW - edgeTriggerPx
                                startedInLeftEdge = rawX <= edgeTriggerPx
                            }
                            if (rawX < screenW - edgeTriggerPx) startedInRightEdge = false
                            if (rawX > edgeTriggerPx) startedInLeftEdge = false

                            var handledByCapsule = false
                            if (transferSecondaryCapsule.isShowing) {
                                val zone = transferSecondaryCapsule.updatePointer(rawX, rawY)
                                when (zone) {
                                    SecondaryCapsuleLayout.PointerZone.INSIDE_BUBBLE,
                                    SecondaryCapsuleLayout.PointerZone.IN_BRIDGE,
                                    SecondaryCapsuleLayout.PointerZone.ON_TRIGGER -> {
                                        if (transferCapsuleExitDebounceScheduled) {
                                            mainHandler.removeCallbacks(transferCapsuleExitDebounceRunnable)
                                            transferCapsuleExitDebounceScheduled = false
                                        }
                                        val pull = computeTransferMagneticPull(rawX, rawY, dragHoverTarget)
                                        transferStationController.updateLiveDragCardPosition(
                                            rawX = rawX,
                                            rawY = rawY,
                                            hoveringDock = true,
                                            magneticPullX = pull.x,
                                            magneticPullY = pull.y
                                        )
                                        handledByCapsule = true
                                    }
                                    SecondaryCapsuleLayout.PointerZone.OUTSIDE -> {
                                        dockCard.getLocationOnScreen(dockCardLoc)
                                        val farFromDock = abs(rawX - (dockCardLoc[0] + dockCard.width / 2f)) > dp(260)
                                        if (farFromDock) {
                                            cancelTransferCapsuleDwell(true)
                                        } else {
                                            if (!transferCapsuleExitDebounceScheduled) {
                                                transferCapsuleExitDebounceScheduled = true
                                                mainHandler.postDelayed(transferCapsuleExitDebounceRunnable, transferCapsuleExitDebounceMs)
                                            }
                                            val pull = computeTransferMagneticPull(rawX, rawY, dragHoverTarget)
                                            transferStationController.updateLiveDragCardPosition(
                                                rawX = rawX,
                                                rawY = rawY,
                                                hoveringDock = true,
                                                magneticPullX = pull.x,
                                                magneticPullY = pull.y
                                            )
                                            handledByCapsule = true
                                        }
                                    }
                                }
                            }
                            if (!handledByCapsule) {
                            when {
                                rawX <= edgeTriggerPx -> {
                                    if (edgeEnterMs == 0L) edgeEnterMs = nowMs
                                    if (!startedInLeftEdge || rawX <= dragFirstRawX - dp(10) || (nowMs - edgeEnterMs) >= 180L) {
                                        ensureTransferDockShownOn(PortalSide.LEFT)
                                    }
                                }
                                rawX >= screenW - edgeTriggerPx -> {
                                    if (edgeEnterMs == 0L) edgeEnterMs = nowMs
                                    if (!startedInRightEdge || rawX >= dragFirstRawX + dp(10) || (nowMs - edgeEnterMs) >= 180L) {
                                        ensureTransferDockShownOn(PortalSide.RIGHT)
                                    }
                                }
                                else -> {
                                    edgeEnterMs = 0L
                                }
                            }

                            val shownSide = activeDockSide
                            val inCol = if (shownSide != null && dDialog.isShowing && dockCard.width > 0) {
                                dockCard.getLocationOnScreen(dockCardLoc)
                                val inwardPad = dp(44)
                                val outwardPad = dp(24)
                                val dockLeft = if (shownSide == PortalSide.RIGHT) dockCardLoc[0] - inwardPad else dockCardLoc[0] - outwardPad
                                val dockRight = if (shownSide == PortalSide.LEFT) {
                                    dockCardLoc[0] + dockCard.width + inwardPad
                                } else {
                                    dockCardLoc[0] + dockCard.width + outwardPad
                                }
                                rawX in dockLeft.toFloat()..dockRight.toFloat()
                            } else {
                                false
                            }
                            val shouldAutoScroll = if (inCol) {
                                dockScroll.getLocationOnScreen(dockScrollLoc)
                                computeAutoScrollStepDp(
                                    rawY = rawY,
                                    scrollTop = dockScrollLoc[1].toFloat(),
                                    scrollBottom = (dockScrollLoc[1] + dockScroll.height).toFloat(),
                                    dockBottom = (dockCardLoc[1] + dockCard.height).toFloat(),
                                    hasPinnedZone = hasPinnedZone,
                                    canScrollUp = dockScroll.canScrollVertically(-1),
                                    canScrollDown = dockScroll.canScrollVertically(1),
                                    density = density
                                ) != 0f
                            } else {
                                false
                            }
                            if (shouldAutoScroll && !transferAutoScrollRunning) {
                                transferAutoScrollRunning = true
                                lastAutoScrollNanos = 0L
                                choreographer.postFrameCallback(transferAutoScrollFrame)
                            } else if (!shouldAutoScroll && transferAutoScrollRunning) {
                                stopTransferAutoScroll()
                            }
                            val hit = if (inCol && !shouldAutoScroll) findDockTargetByScreenY(rawY) else null
                            setDragHover(hit)
                            val pull = computeTransferMagneticPull(rawX, rawY, hit)
                            transferStationController.updateLiveDragCardPosition(
                                rawX = rawX,
                                rawY = rawY,
                                hoveringDock = hit != null,
                                magneticPullX = pull.x,
                                magneticPullY = pull.y
                            )
                            }
                        }
                    }
                }
                setPointerSessionActive(active = true, pilfer = false, requireFingerDown = false, force = true)
            },
            onNativeDragFinished = {
                activeTransferHoverProbe = null
                activeAutoScrollStop?.invoke()
                activeAutoScrollStop = null
                releaseTransferDwellVisuals()
                setDragHover(null)
                activeDockSide = null
                activePointerCallback = null
                setPointerSessionActive(false)
                dismissOverlayImmediate()
            },
            onResolvePendingDockDrop = { session ->
                val hoverProbe = activeTransferHoverProbe
                activeTransferHoverProbe = null
                activeAutoScrollStop?.invoke()
                activeAutoScrollStop = null
                if (transferSecondaryCapsule.isShowing && lastTransferRawX >= 0f && lastTransferRawY >= 0f) {
                    transferSecondaryCapsule.updatePointer(lastTransferRawX, lastTransferRawY)
                }
                val highlightedSub = if (transferSecondaryCapsule.isShowing) transferSecondaryCapsule.highlighted else null
                val subCenter = if (highlightedSub != null) transferSecondaryCapsule.highlightedChipScreenCenter() else null
                val chosen = dragHoverTarget ?: hoverProbe?.invoke()
                releaseTransferDwellVisuals()
                setDragHover(null)
                if (highlightedSub != null) {
                    activeDockSide = null
                    activePointerCallback = null
                    setPointerSessionActive(false)
                    OverlayDesignTokens.performHaptic(dockCard, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                    executeStashSubAction(highlightedSub, subCenter, session.items, session.itemIds)
                    true
                } else if (chosen != null) {
                    activeDockSide = null
                    activePointerCallback = null
                    setPointerSessionActive(false)
                    OverlayDesignTokens.performHaptic(dockCard, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                    executeStashTarget(chosen, session.items, session.itemIds)
                    true
                } else {
                    false
                }
            },
            onEmptyDropRestore = {
                activeTransferHoverProbe = null
                activeAutoScrollStop?.invoke()
                activeAutoScrollStop = null
                activePointerCallback = null
                setPointerSessionActive(false)
                releaseTransferDwellVisuals()
                setDragHover(null)
                hideTransferDockAnimated()
                attachTransferBackdrop()
            },
            onRequestDismissAll = {
                animateAndDismiss(null, backdropView)
            },
            onSelectionChanged = { selectedItems ->
                if (!dismissing && dockDialog === dDialog && selectedItems.isNotEmpty()) {
                    val updatedMatches = IntentRouter.matchBatch(
                        selectedItems,
                        installedPkgs,
                        onlyInstalled = true,
                        discoveredShareApps = shareSnapshot.apps
                    ).ifEmpty {
                        IntentRouter.matchBatch(
                            selectedItems,
                            installedPkgs,
                            onlyInstalled = false,
                            discoveredShareApps = shareSnapshot.apps
                        )
                    }
                    rebuildTransferDockIcons(updatedMatches)
                    dockScroll.scrollTo(0, 0)
                    val selectedHasText = selectedItems.any { it.text.isNotBlank() }
                    pinnedSlotViews["copy"]?.let { copySlot ->
                        val desiredVis = if (selectedHasText) View.VISIBLE else View.GONE
                        if (copySlot.visibility != desiredVis) {
                            copySlot.visibility = desiredVis
                            dDialog.window?.decorView?.invalidateOutline()
                        }
                    }
                }
            }
        )
    }

    private val enterInterpolator = OverlayDesignTokens.enterInterpolator()

    fun triggerScreenCapture(side: PortalSide) {
        if (!Settings.canDrawOverlays(appContext)) {
            SystemToastHelper.show(appContext, "请先授予悬浮窗权限", Toast.LENGTH_SHORT)
            return
        }
        captureJob?.cancel()
        captureJob = controllerScope.launch {
            dismissOverlayImmediate()
            delay(130)
            val result = RootScreenCapture.captureScreenToCache(appContext)
            result.onSuccess { file ->
                showPortal(
                    PortalPayload(
                        type = PayloadType.SCREENSHOT,
                        text = "",
                        imagePath = file.absolutePath,
                        sourcePackage = appContext.packageName,
                        preferredSide = side
                    )
                )
            }.onFailure { err ->
                SystemToastHelper.show(
                    appContext,
                    "截屏失败：${err.message ?: "请检查 Root 权限"}",
                    Toast.LENGTH_LONG
                )
            }
        }
    }

    fun showPortal(
        payload: PortalPayload,
        overrideSide: PortalSide? = null,
        forceSmartHold: Boolean = false,
        openBigBangDirectly: Boolean = false,
        startPointerSession: Boolean = true,
        keepCardOnStationaryRelease: Boolean = false,
        suppressDismissPopup: Boolean = false
    ) {
        pendingBarometerFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingBarometerFallbackRunnable = null
        if (barometerFallbackCaptureInFlight) {
            barometerFallbackCaptureInFlight = false
            captureJob?.cancel()
            captureJob = null
        }
        if (!Settings.canDrawOverlays(appContext)) {
            SystemToastHelper.show(appContext, "请先在 HyperHalo 中授予悬浮窗权限", Toast.LENGTH_SHORT)
            return
        }
        if (payload.anchorCharOffset == PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY &&
            (payload.type == PayloadType.LIVE_PHOTO || payload.type == PayloadType.GIF || payload.type == PayloadType.IMAGE)
        ) {
            val path = payload.imagePath
            if (!path.isNullOrBlank()) {
                upgradeActivePayload(
                    sourcePkg = payload.sourcePackage,
                    touchX = payload.touchX,
                    touchY = payload.touchY,
                    payloadType = payload.type,
                    imagePath = path
                )
            }
            return
        }
        val flashBarometerTarget = shouldFlashBarometerTargetBorder(
            pendingUptimeMs = barometerDirectCapturePendingUptimeMs,
            nowUptimeMs = SystemClock.uptimeMillis(),
            pendingPkg = barometerDirectCapturePendingPkg,
            payloadSourcePkg = payload.sourcePackage,
            requireCharge = payload.requireCharge,
            openBigBangDirectly = openBigBangDirectly
        )
        barometerDirectCapturePendingUptimeMs = 0L
        barometerDirectCapturePendingPkg = ""
        if (flashBarometerTarget && screenRegionCaptureController?.isShowing == true) {
            screenRegionCaptureController?.dismissImmediate()
            screenRegionCaptureController = null
            syncOverlayBackInterceptState()
        }
        val effectiveForceSmartHold = forceSmartHold || flashBarometerTarget
        val continueShowPortal: () -> Unit = {
            if (!openBigBangDirectly && payload.requireCharge && overrideSide == null && !forceSmartHold) {
                val existingCharging = activeChargingPayload
                if (isCharging && existingCharging != null) {
                    val metrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
                    val incomingHasValidRect = hasValidNonOversizedContentRect(
                        contentLeft = payload.contentLeft,
                        contentTop = payload.contentTop,
                        contentRight = payload.contentRight,
                        contentBottom = payload.contentBottom,
                        screenW = metrics.width,
                        screenH = metrics.height,
                        minWidthPx = dp(24),
                        minHeightPx = dp(20),
                        edgeMarginPx = dp(2)
                    )
                    val sameSession = shouldUpgradeSessionMatch(
                        activeSourcePkg = existingCharging.sourcePackage,
                        activeTouchX = existingCharging.touchX,
                        activeTouchY = existingCharging.touchY,
                        upgradeSourcePkg = payload.sourcePackage,
                        upgradeTouchX = payload.touchX,
                        upgradeTouchY = payload.touchY,
                        maxDistancePx = dp(72).toFloat()
                    )
                    if (resolveChargingRestartDecision(
                            isCurrentlyCharging = isCharging,
                            activeHasLockedRect = activeChargingHasLockedRect,
                            isSameSession = sameSession,
                            incomingHasValidRect = incomingHasValidRect
                        ) == ChargingRestartDecision.KEEP_AND_MERGE_PAYLOAD
                    ) {
                        val incomingFile = payload.imagePath?.takeIf { it.isNotBlank() }?.let { File(it) }
                        val acceptIncomingImage = incomingFile != null && incomingFile.isFile && incomingFile.length() > 0L && (
                            existingCharging.imagePath.isNullOrBlank() ||
                                isStrictlyBetterImageFile(existingCharging.imagePath, incomingFile)
                            )
                        activeChargingPayload = mergeChargingPayload(
                            active = existingCharging,
                            incoming = payload,
                            activeHasLockedRect = activeChargingHasLockedRect,
                            incomingHasValidRect = incomingHasValidRect,
                            acceptIncomingImage = acceptIncomingImage
                        )
                        pinPortalCapturePath(activeChargingPayload?.imagePath)
                        DiagnosticLogger.i(
                            "PortalOverlay",
                            "kept locked charging halo and merged payload pkg=${payload.sourcePackage} type=${activeChargingPayload?.type}"
                        )
                    } else {
                        startChargingSequence(payload)
                    }
                } else {
                    startChargingSequence(payload)
                }
            } else {
                cancelChargingSequence(fadeOut = false)
                qqPreRevealJob?.cancel()
                qqPreRevealJob = null
                if (shouldPreResolveQqBeforeReveal(payload, openBigBangDirectly)) {
                    val deferred = startQqCacheUpgradeIfNeeded(payload)
                    if (deferred != null) {
                        qqPreRevealJob = controllerScope.launch {
                            val matched = withTimeoutOrNull(QQ_PRE_REVEAL_BUDGET_MS) { deferred.await() }
                            qqPreRevealJob = null
                            val resolvedPayload = if (matched != null && matched.isFile && matched.length() > 0L) {
                                payload.copy(type = PayloadType.GIF, imagePath = matched.absolutePath)
                            } else {
                                payload
                            }
                            showPortalNow(
                                payload = resolvedPayload,
                                overrideSide = overrideSide,
                                forceSmartHold = effectiveForceSmartHold,
                                openBigBangDirectly = openBigBangDirectly,
                                startPointerSession = startPointerSession,
                                keepCardOnStationaryRelease = keepCardOnStationaryRelease,
                                suppressDismissPopup = suppressDismissPopup,
                                flashTargetBorder = flashBarometerTarget,
                                barometerMultiCapture = flashBarometerTarget,
                                preserveExistingQqJob = matched == null && qqCacheUpgradeJob?.isActive == true
                            )
                        }
                    } else {
                        showPortalNow(
                            payload = payload,
                            overrideSide = overrideSide,
                            forceSmartHold = effectiveForceSmartHold,
                            openBigBangDirectly = openBigBangDirectly,
                            startPointerSession = startPointerSession,
                            keepCardOnStationaryRelease = keepCardOnStationaryRelease,
                            suppressDismissPopup = suppressDismissPopup,
                            flashTargetBorder = flashBarometerTarget,
                            barometerMultiCapture = flashBarometerTarget
                        )
                    }
                } else {
                    showPortalNow(
                        payload = payload,
                        overrideSide = overrideSide,
                        forceSmartHold = effectiveForceSmartHold,
                        openBigBangDirectly = openBigBangDirectly,
                        startPointerSession = startPointerSession,
                        keepCardOnStationaryRelease = keepCardOnStationaryRelease,
                        suppressDismissPopup = suppressDismissPopup,
                        flashTargetBorder = flashBarometerTarget,
                        barometerMultiCapture = flashBarometerTarget
                    )
                }
            }
        }

        // Cross-hook capture dedup: a redundant METHOD_OPEN_PORTAL within 2.5s while an image
        // portal is already active is ALWAYS an internal cross-hook race (e.g. barometer direct
        // capture + long-press/Taplus timer), NEVER an intentional multi-collect action.
        // Upgrade in place if richer media; otherwise drop silently with zero toast and
        // zero main-thread I/O freeze.
        val incomingImgPath = payload.imagePath
        val existingImgPath = activePortalImagePath
        val activeType = activePortalPayloadType
        val elapsedSinceShownMs = SystemClock.uptimeMillis() - overlayShownAtUptimeMs
        if (!openBigBangDirectly &&
            !dismissing &&
            dragDialog?.isShowing == true &&
            activeType != null &&
            activeType != PayloadType.TEXT &&
            activeType != PayloadType.LINK &&
            !payload.isTextLike &&
            !incomingImgPath.isNullOrBlank() &&
            !existingImgPath.isNullOrBlank() &&
            elapsedSinceShownMs < 2500L
        ) {
            val isSameGestureRace = incomingImgPath == existingImgPath ||
                isCrossHookSameGesturePortalDuplicate(
                    elapsedSinceShownMs = elapsedSinceShownMs,
                    activeSourcePkg = activePortalSourcePkg,
                    activeTouchX = activePortalTouchX,
                    activeTouchY = activePortalTouchY,
                    incomingSourcePkg = payload.sourcePackage,
                    incomingTouchX = payload.touchX,
                    incomingTouchY = payload.touchY,
                    incomingRequireCharge = payload.requireCharge,
                    maxDistancePx = dp(48).toFloat()
                )
            if (isSameGestureRace) {
                if (incomingImgPath != existingImgPath &&
                    (isHigherPriorityMediaUpgrade(activeType, payload.type) ||
                        (payload.type == PayloadType.IMAGE && activeType == PayloadType.IMAGE))
                ) {
                    upgradeActivePayload(
                        sourcePkg = payload.sourcePackage,
                        touchX = payload.touchX,
                        touchY = payload.touchY,
                        payloadType = payload.type,
                        imagePath = incomingImgPath
                    )
                }
                DiagnosticLogger.i(
                    "PortalOverlay",
                    "silently dropped cross-hook duplicate open_portal pkg=${payload.sourcePackage} dt=${elapsedSinceShownMs}ms"
                )
                return
            }

            val dedupSessionTok = overlaySessionToken
            portalDedupJob?.cancel()
            portalDedupJob = controllerScope.launch {
                val decision = withContext(Dispatchers.IO) {
                    val incomingFile = File(incomingImgPath)
                    val existingFile = File(existingImgPath)
                    if (incomingFile.isFile && existingFile.isFile) {
                        TransferStationStore.decideImageDedup(
                            existingType = activeType,
                            incomingType = payload.type,
                            existingFp = ImageDeduplicator.computeForFile(existingFile),
                            incomingFp = ImageDeduplicator.computeForFile(incomingFile),
                            existingBytes = existingFile.length(),
                            incomingBytes = incomingFile.length()
                        )
                    } else {
                        TransferStationStore.ImageDedupDecision.DISTINCT
                    }
                }
                if (dismissing || overlaySessionToken != dedupSessionTok) return@launch
                if (dragDialog?.isShowing == true) {
                    when (decision) {
                        TransferStationStore.ImageDedupDecision.UPGRADE_EXISTING -> {
                            if (upgradeActivePayload(
                                    sourcePkg = payload.sourcePackage,
                                    touchX = payload.touchX,
                                    touchY = payload.touchY,
                                    payloadType = payload.type,
                                    imagePath = incomingImgPath
                                )
                            ) {
                                return@launch
                            }
                        }
                        TransferStationStore.ImageDedupDecision.DUPLICATE -> {
                            DiagnosticLogger.i(
                                "PortalOverlay",
                                "silently dropped perceptual-duplicate open_portal pkg=${payload.sourcePackage}"
                            )
                            return@launch
                        }
                        TransferStationStore.ImageDedupDecision.DISTINCT -> Unit
                    }
                }
                continueShowPortal()
            }
            return
        }

        continueShowPortal()
    }

    private fun startChargingSequence(payload: PortalPayload) {
        dismissOverlayImmediate()
        pinPortalCapturePath(payload.imagePath)
        if (payload.isTextLike) {
            preCaptureBackdropLuma()
        }

        val metrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val screenW = metrics.width
        val screenH = metrics.height
        val hasLockedRect = hasValidNonOversizedContentRect(
            contentLeft = payload.contentLeft,
            contentTop = payload.contentTop,
            contentRight = payload.contentRight,
            contentBottom = payload.contentBottom,
            screenW = screenW,
            screenH = screenH,
            minWidthPx = dp(24),
            minHeightPx = dp(20),
            edgeMarginPx = dp(2)
        )

        val (rect, haloCornerRadius) = if (hasLockedRect) {
            val left = payload.contentLeft.coerceIn(dp(2), (screenW - dp(26)).coerceAtLeast(dp(2)))
            val top = payload.contentTop.coerceIn(dp(24), (screenH - dp(26)).coerceAtLeast(dp(24)))
            val right = payload.contentRight.coerceIn(left + dp(24), (screenW - dp(2)).coerceAtLeast(left + dp(24)))
            val bottom = payload.contentBottom.coerceIn(top + dp(20), (screenH - dp(24)).coerceAtLeast(top + dp(20)))
            val r = android.graphics.Rect(left, top, right, bottom)
            val radius = minOf(dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat(), minOf(r.width(), r.height()) / 2f)
            r to radius
        } else {
            val orbSize = dp(76)
            val cx = (if (payload.touchX >= 0f) payload.touchX else screenW / 2f).roundToInt()
            val cy = (if (payload.touchY >= 0f) payload.touchY else screenH / 2f).roundToInt()
            val left = (cx - orbSize / 2).coerceIn(dp(10), (screenW - dp(10) - orbSize).coerceAtLeast(dp(10)))
            val top = (cy - orbSize / 2).coerceIn(dp(36), (screenH - dp(36) - orbSize).coerceAtLeast(dp(36)))
            android.graphics.Rect(left, top, left + orbSize, top + orbSize) to dp(38).toFloat()
        }

        val haloPad = dp(22)
        val glowView = GlowHaloView(appContext).apply {
            cornerRadiusPx = haloCornerRadius
            haloInsetPx = dp(20).toFloat()
            progress = 0f
            sweepAngle = 0f
        }
        val lp = WindowManager.LayoutParams(
            rect.width() + haloPad * 2,
            rect.height() + haloPad * 2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            OverlayDesignTokens.configureEdgeToEdgeWindow(this)
            gravity = Gravity.TOP or Gravity.START
            x = rect.left - haloPad
            y = rect.top - haloPad
        }

        runCatching { windowManager?.addView(glowView, lp) }
            .onFailure {
                val finalPayload = (activeChargingPayload ?: payload).copy(requireCharge = false)
                activeChargingPayload = null
                showPortalNow(finalPayload, overrideSide = null, fromLiveCharge = true)
                return
            }

        chargingView = glowView
        activeChargingPayload = payload
        activeChargingHasLockedRect = hasLockedRect
        isCharging = true
        if (hasLockedRect) {
            glowView.post {
                if (isCharging && chargingView === glowView) {
                    glowView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
        }
        installOverlaySystemGuards(payload.sourcePackage)
        startQqCacheUpgradeIfNeeded(payload)

        var chargeStartX = payload.touchX
        var chargeStartY = payload.touchY
        val cancelSlop = dp(20).toFloat()

        activePointerCallback = { action, rawX, rawY ->
            if (isCharging) {
                when (action) {
                    MotionEvent.ACTION_MOVE -> {
                        if (chargeStartX < 0f && chargeStartY < 0f) {
                            chargeStartX = rawX
                            chargeStartY = rawY
                        } else if (hypot(rawX - chargeStartX, rawY - chargeStartY) > cancelSlop) {
                            cancelChargingSequence(fadeOut = true)
                        }
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        cancelChargingSequence(fadeOut = true)
                    }
                }
            }
        }
        setPointerSessionActive(active = true, pilfer = false, requireFingerDown = true)

        val chargeDuration = (PortalPrefs.settings.value.longPressDelayMs - 160)
            .coerceIn(360, 880)
            .toLong()

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            startDelay = 120L
            duration = chargeDuration
            interpolator = OverlayDesignTokens.effectsHoverInterpolator()
            var cancelled = false
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                glowView.progress = f
                glowView.sweepAngle = f * 260f
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    chargingAnimator = null
                    if (!cancelled && isCharging) {
                        isCharging = false
                        val completedView = chargingView
                        chargingView = null
                        if (completedView != null) {
                            val startBurstAngle = completedView.sweepAngle
                            val burstAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                                duration = OverlayDesignTokens.PRESS_GLOW_BURST_MS
                                interpolator = OverlayDesignTokens.effectsExitInterpolator()
                                addUpdateListener { a ->
                                    val bf = a.animatedFraction
                                    val inv = (1f - bf).coerceIn(0f, 1f)
                                    val s = 1f + 0.11f * bf
                                    completedView.scaleX = s
                                    completedView.scaleY = s
                                    completedView.alpha = inv
                                    completedView.whiteCoreBoost = 0.72f * inv
                                    completedView.sweepAngle = startBurstAngle + bf * 52f
                                }
                                addListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationCancel(animation: Animator) {
                                        activeAnimators.remove(animation)
                                        runCatching { windowManager?.removeView(completedView) }
                                    }

                                    override fun onAnimationEnd(animation: Animator) {
                                        activeAnimators.remove(animation)
                                        runCatching { windowManager?.removeView(completedView) }
                                    }
                                })
                            }
                            activeAnimators.add(burstAnim)
                            burstAnim.start()
                        }
                        val finalPayload = (activeChargingPayload ?: payload).copy(requireCharge = false)
                        activeChargingPayload = null
                        activeChargingHasLockedRect = false
                        showPortalNow(finalPayload, overrideSide = null, fromLiveCharge = true)
                    }
                }
            })
        }
        chargingAnimator = animator
        animator.start()
    }

    /**
     * Seamlessly upgrades an active charging halo or already-lifted card in place to a resolved
     * `LIVE_PHOTO` or `GIF` without restarting the halo or flickering the UI.
     */
    fun upgradeActivePayload(
        sourcePkg: String,
        touchX: Float,
        touchY: Float,
        payloadType: PayloadType,
        imagePath: String
    ): Boolean {
        if (payloadType != PayloadType.LIVE_PHOTO &&
            payloadType != PayloadType.GIF &&
            payloadType != PayloadType.IMAGE
        ) {
            return false
        }
        if (imagePath.isBlank()) return false
        val file = File(imagePath)
        if (!file.isFile || file.length() <= 0L) return false

        val maxDistPx = dp(72).toFloat()

        // 1. Charging halo active -> swap pending payload directly so showPortalNow launches upgraded.
        val charging = activeChargingPayload
        if (isCharging && charging != null) {
            if (payloadType == PayloadType.IMAGE && charging.type != PayloadType.IMAGE) return false
            if (!shouldUpgradeSessionMatch(
                    activeSourcePkg = charging.sourcePackage,
                    activeTouchX = charging.touchX,
                    activeTouchY = charging.touchY,
                    upgradeSourcePkg = sourcePkg,
                    upgradeTouchX = touchX,
                    upgradeTouchY = touchY,
                    maxDistancePx = maxDistPx
                )
            ) {
                return false
            }
            if (payloadType == PayloadType.IMAGE && !isStrictlyBetterImageFile(charging.imagePath, file)) {
                return false
            }
            activeChargingPayload = charging.copy(type = payloadType, imagePath = imagePath)
            pinPortalCapturePath(imagePath)
            DiagnosticLogger.i("PortalOverlay", "upgradeActivePayload(charging) pkg=$sourcePkg -> $payloadType")
            return true
        }

        // 2. Lifted card already visible -> swap payload, badge, and preview smoothly in place.
        val upgradeHandler = activePortalUpgradeHandler
        if (!dismissing && activeDragCard != null && bigBangController == null && upgradeHandler != null) {
            if (payloadType == PayloadType.IMAGE && activePortalPayloadType != PayloadType.IMAGE) return false
            if (!shouldUpgradeSessionMatch(
                    activeSourcePkg = activePortalSourcePkg,
                    activeTouchX = activePortalTouchX,
                    activeTouchY = activePortalTouchY,
                    upgradeSourcePkg = sourcePkg,
                    upgradeTouchX = touchX,
                    upgradeTouchY = touchY,
                    maxDistancePx = maxDistPx
                )
            ) {
                return false
            }
            if (payloadType == PayloadType.IMAGE && !isStrictlyBetterImageFile(activePortalImagePath, file)) {
                return false
            }
            upgradeHandler.invoke(payloadType, imagePath)
            DiagnosticLogger.i("PortalOverlay", "upgradeActivePayload(card) pkg=$sourcePkg -> $payloadType")
            return true
        }

        return false
    }

    private fun isStrictlyBetterImageFile(existingPath: String?, candidateFile: File): Boolean {
        val candBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(candidateFile.absolutePath, candBounds) }
        if (existingPath.isNullOrBlank()) {
            return shouldAcceptImageResolutionUpgrade(0, 0, 0L, candBounds.outWidth, candBounds.outHeight, candidateFile.length())
        }
        val existingFile = File(existingPath)
        if (!existingFile.isFile) {
            return shouldAcceptImageResolutionUpgrade(0, 0, 0L, candBounds.outWidth, candBounds.outHeight, candidateFile.length())
        }
        val exBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(existingFile.absolutePath, exBounds) }
        val resolutionBetter = shouldAcceptImageResolutionUpgrade(
            existingW = exBounds.outWidth,
            existingH = exBounds.outHeight,
            existingBytes = existingFile.length(),
            candidateW = candBounds.outWidth,
            candidateH = candBounds.outHeight,
            candidateBytes = candidateFile.length()
        )
        if (!resolutionBetter) return false
        return ImageDeduplicator.isVisuallyConsistentImageUpgrade(
            existingW = exBounds.outWidth,
            existingH = exBounds.outHeight,
            existingDHash = ImageDeduplicator.computeDHash(existingFile),
            candidateW = candBounds.outWidth,
            candidateH = candBounds.outHeight,
            candidateDHash = ImageDeduplicator.computeDHash(candidateFile),
            maxRatioDiff = 0.24f,
            maxHamming = 20
        )
    }

    private fun evaluateSyncTopHint(text: String): CardTopHint? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val (rates, updatedAt) = FxRateCache.getRatesSnapshot(appContext)
        return CardTopHintResolver.resolveSync(
            rawText = trimmed,
            targetCurrencies = PortalPrefs.settings.value.targetCurrencies,
            ratesPerUsd = rates,
            ratesUpdatedAtMs = updatedAt,
            customCleanRules = PortalPrefs.getUrlCleanRules()
        )
    }

    private suspend fun evaluateAsyncTranslation(text: String): CardTopHint? {
        val translated = QuickTranslationEngine.translateToZh(text) ?: return null
        return CardTopHintResolver.fromTranslation(translated)
    }

    private fun removeTopHintDialogImmediate(preserveLumaWatch: Boolean = false) {
        if (!preserveLumaWatch) {
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_TOP_HINT)
            topHintColorAnimator?.cancel()
            topHintColorAnimator = null
            topHintTextView = null
            topHintUseLight = null
        }
        topHintJob?.cancel()
        topHintJob = null
        activeTopHint = null
        topHintDialog?.let { dlg ->
            dialogAnimators.remove(dlg)?.cancel()
            runCatching { dlg.dismiss() }
        }
        topHintDialog = null
        activeTopHintW = 0
        activeTopHintH = 0
    }

    private fun removeLingeringHintImmediate() {
        if (topHintDialog == null) {
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_TOP_HINT)
            topHintColorAnimator?.cancel()
            topHintColorAnimator = null
            topHintTextView = null
            topHintUseLight = null
        }
        lingeringHintRunnable?.let { mainHandler.removeCallbacks(it) }
        lingeringHintRunnable = null
        lingeringHintDialog?.let { dlg ->
            dialogAnimators.remove(dlg)?.cancel()
            runCatching { dlg.dismiss() }
        }
        lingeringHintDialog = null
    }

    private fun fadeOutLingeringHint(durationMs: Long = 140L) {
        if (topHintDialog == null) {
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_TOP_HINT)
            topHintColorAnimator?.cancel()
            topHintColorAnimator = null
            topHintTextView = null
            topHintUseLight = null
        }
        lingeringHintRunnable?.let { mainHandler.removeCallbacks(it) }
        lingeringHintRunnable = null
        val dlg = lingeringHintDialog ?: return
        lingeringHintDialog = null
        if (!dlg.isShowing) {
            dialogAnimators.remove(dlg)?.cancel()
            runCatching { dlg.dismiss() }
            return
        }
        pendingDismissDialogs += dlg
        val curAlpha = dlg.window?.attributes?.alpha ?: 1f
        dlg.window?.findViewById<View>(android.R.id.content)?.let { content ->
            content.animate().cancel()
            content.animate()
                .scaleX(0.94f)
                .scaleY(0.94f)
                .translationY(-dp(4).toFloat())
                .setDuration(durationMs)
                .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                .start()
        }
        animateDialogWindow(
            dialog = dlg,
            fromX = null,
            toX = null,
            fromAlpha = curAlpha,
            toAlpha = 0f,
            durationMs = durationMs,
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
        ) {
            pendingDismissDialogs.remove(dlg)
            runCatching { dlg.dismiss() }
        }
    }

    private fun executeTopHintAction(hint: CardTopHint) {
        val actionUrl = hint.actionUrl?.trim().orEmpty()
        if (actionUrl.isNotEmpty()) {
            val launched = if (actionUrl.startsWith("weixin://", ignoreCase = true)) {
                val wechatMatch = RouteMatch(
                    rule = RouteRule(
                        id = "qr_wechat",
                        name = "微信",
                        packageName = "com.tencent.mm",
                        category = IntentCategory.SOCIAL,
                        schemeTemplate = "{1}",
                        kind = TargetKind.REGEX,
                        matchRegex = "(?s)(.+)",
                        extractGroup = 1
                    ),
                    queryText = actionUrl,
                    confidence = 1f,
                    reason = "二维码内容",
                    manualSelection = true
                )
                runCatching {
                    HyperFreeformLauncher.launchMatch(
                        appContext,
                        wechatMatch,
                        PortalPayload(type = PayloadType.TEXT, text = actionUrl)
                    )
                }.getOrDefault(false)
            } else {
                HyperFreeformLauncher.launchDirectUri(
                    context = appContext,
                    uriString = actionUrl,
                    targetPackage = null,
                    sourceText = hint.copyValue
                )
            }
            if (launched) return
        }
        HyperFreeformLauncher.copyTextReliably(appContext, hint.copyValue)
        SystemToastHelper.show(appContext, hint.copyToast)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun promoteTopHintToLingering() {
        val dlg = topHintDialog ?: return
        val hint = activeTopHint ?: return
        if (!dlg.isShowing) return

        removeLingeringHintImmediate()
        topHintJob?.cancel()
        topHintJob = null
        topHintDialog = null
        activeTopHint = null
        activeTopHintW = 0
        activeTopHintH = 0
        lingeringHintDialog = dlg

        dlg.window?.let { win ->
            val lp = win.attributes
            val w = win.decorView.width.takeIf { it > 0 } ?: lp.width
            val h = win.decorView.height.takeIf { it > 0 } ?: lp.height
            if (w > 0 && h > 0) {
                startTopHintLumaWatch(lp.x, lp.y, w, h, stopTitle = "HyperHaloTopHint")
            }
        }

        val copyOnTap = View.OnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            fadeOutLingeringHint(95L)
            mainHandler.post {
                executeTopHintAction(hint)
            }
        }
        dlg.window?.findViewById<View>(android.R.id.content)?.let { contentRoot ->
            if (contentRoot is ViewGroup && contentRoot.childCount > 0) {
                contentRoot.getChildAt(0).setOnClickListener(copyOnTap)
            } else {
                contentRoot.setOnClickListener(copyOnTap)
            }
        }
        dlg.window?.decorView?.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                fadeOutLingeringHint(120L)
                true
            } else {
                false
            }
        }

        val lingerMs = if (hint.kind == TopHintKind.OTP_OR_PICKUP_CODE || hint.kind == TopHintKind.QR_CODE) {
            3200L
        } else {
            2400L
        }
        val timeout = Runnable {
            if (lingeringHintDialog === dlg) {
                fadeOutLingeringHint(160L)
            }
        }
        lingeringHintRunnable = timeout
        mainHandler.postDelayed(timeout, lingerMs)
    }

    private fun fadeOutTopHintDialog(durationMs: Long = 130L) {
        if (lingeringHintDialog == null) {
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_TOP_HINT)
            topHintColorAnimator?.cancel()
            topHintColorAnimator = null
            topHintTextView = null
            topHintUseLight = null
        }
        topHintJob?.cancel()
        topHintJob = null
        activeTopHint = null
        val dlg = topHintDialog ?: return
        topHintDialog = null
        activeTopHintW = 0
        activeTopHintH = 0
        if (!dlg.isShowing) {
            dialogAnimators.remove(dlg)?.cancel()
            runCatching { dlg.dismiss() }
            return
        }
        pendingDismissDialogs += dlg
        val curAlpha = dlg.window?.attributes?.alpha ?: 1f
        dlg.window?.findViewById<View>(android.R.id.content)?.let { content ->
            content.animate().cancel()
            content.animate()
                .scaleX(0.94f)
                .scaleY(0.94f)
                .translationY(-dp(4).toFloat())
                .setDuration(durationMs)
                .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                .start()
        }
        animateDialogWindow(
            dialog = dlg,
            fromX = null,
            toX = null,
            fromAlpha = curAlpha,
            toAlpha = 0f,
            durationMs = durationMs,
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
        ) {
            pendingDismissDialogs.remove(dlg)
            runCatching { dlg.dismiss() }
        }
    }

    private fun fadeOutAndDismissDialog(
        dlg: Dialog,
        contentView: View?,
        isWindowGlass: Boolean,
        durationMs: Long = OverlayDesignTokens.CARD_EXIT_MS
    ) {
        if (dragDialog === dlg) {
            dragDialog = null
        }
        if (!dlg.isShowing) {
            dialogAnimators.remove(dlg)?.cancel()
            runCatching { dlg.dismiss() }
            return
        }
        pendingDismissDialogs += dlg
        val scaleTarget = if (isWindowGlass) {
            dlg.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) }
        } else {
            contentView
        }
        scaleTarget?.let { cancelViewSprings(it) }
        scaleTarget?.animate()?.cancel()
        scaleTarget?.animate()
            ?.scaleX(if (isWindowGlass) 0.84f else 0.76f)
            ?.scaleY(if (isWindowGlass) 0.84f else 0.76f)
            ?.setDuration(durationMs)
            ?.setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
            ?.start()
        val curAlpha = dlg.window?.attributes?.alpha ?: 1f
        animateDialogWindow(
            dialog = dlg,
            fromX = null,
            toX = null,
            fromAlpha = curAlpha,
            toAlpha = 0f,
            durationMs = durationMs,
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
        ) {
            pendingDismissDialogs.remove(dlg)
            runCatching { dlg.dismiss() }
        }
    }

    private fun updateTopHintPillPosition(cardX: Int, cardY: Int, cardW: Int, cardH: Int) {
        val dlg = topHintDialog ?: return
        val win = dlg.window ?: return
        if (!dlg.isShowing || !win.decorView.isAttachedToWindow) return
        val pillW = win.decorView.width.takeIf { it > 0 } ?: activeTopHintW.takeIf { it > 0 } ?: dp(160)
        val pillH = win.decorView.height.takeIf { it > 0 } ?: activeTopHintH.takeIf { it > 0 } ?: dp(32)
        val metrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val screenW = metrics.width
        val screenH = metrics.height
        val safeTop = metrics.topInset + dp(8)
        val safeBottom = metrics.bottomInset + dp(8)
        val px = (cardX + (cardW - pillW) / 2)
            .coerceIn(dp(12), (screenW - dp(12) - pillW).coerceAtLeast(dp(12)))
        val aboveY = cardY - pillH - dp(10)
        val belowY = cardY + cardH + dp(10)
        val py = if (aboveY >= safeTop) aboveY else belowY.coerceAtMost((screenH - safeBottom - pillH).coerceAtLeast(safeTop))
        val lp = win.attributes
        if (lp.x == px && lp.y == py) return
        lp.x = px
        lp.y = py
        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
        startTopHintLumaWatch(px, py, pillW, pillH, stopTitle = "HyperHaloBackdrop")
    }

    private fun showTopHintPillAboveCard(
        hint: CardTopHint,
        isDark: Boolean,
        cardX: Int,
        cardY: Int,
        cardW: Int,
        cardH: Int
    ) {
        if (!CardTopHintResolver.canReplace(activeTopHint, hint)) return
        val prevDlg = topHintDialog
        if (prevDlg != null) {
            topHintDialog = null
            if (prevDlg.isShowing) {
                pendingDismissDialogs += prevDlg
                val prevAlpha = prevDlg.window?.attributes?.alpha ?: 1f
                prevDlg.window?.findViewById<View>(android.R.id.content)?.animate()
                    ?.scaleX(0.95f)
                    ?.scaleY(0.95f)
                    ?.setDuration(90L)
                    ?.setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                    ?.start()
                animateDialogWindow(
                    dialog = prevDlg,
                    fromX = null,
                    toX = null,
                    fromAlpha = prevAlpha,
                    toAlpha = 0f,
                    durationMs = 90L,
                    interpolator = OverlayDesignTokens.effectsExitInterpolator()
                ) {
                    pendingDismissDialogs.remove(prevDlg)
                    runCatching { prevDlg.dismiss() }
                }
            } else {
                dialogAnimators.remove(prevDlg)?.cancel()
                runCatching { prevDlg.dismiss() }
            }
        }
        activeTopHintW = 0
        activeTopHintH = 0
        activeTopHint = hint

        val metrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val screenW = metrics.width
        val screenH = metrics.height
        val safeTop = metrics.topInset + dp(8)
        val safeBottom = metrics.bottomInset + dp(8)
        val isTranslation = hint.kind == TopHintKind.QUICK_TRANSLATION
        val maxPillW = if (isTranslation) {
            (screenW - dp(32)).coerceIn(dp(260), dp(340))
        } else {
            dp(280)
        }

        val dlg = createOverlayDialog(touchable = true, noLimits = true)
        val pillText = TextView(appContext).apply {
            text = hint.displayLine
            setTextColor(Color.parseColor(if (isDark) "#FFFFFFFF" else "#F2111827"))
            setShadowLayer(
                dp(2).toFloat(),
                0f,
                0f,
                Color.parseColor(if (isDark) "#73000000" else "#99FFFFFF")
            )
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            if (isTranslation) {
                gravity = Gravity.START
                maxLines = 10
                setLineSpacing(0f, 1.18f)
            } else {
                maxLines = 1
            }
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = maxPillW
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        v.animate()
                            .scaleX(0.94f)
                            .scaleY(0.94f)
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
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                val dlgSnapshot = topHintDialog
                val clickSessionTok = overlaySessionToken
                if (dlgSnapshot != null && dlgSnapshot.isShowing) {
                    fadeOutTopHintDialog(95L)
                    mainHandler.postDelayed({
                        if (overlaySessionToken == clickSessionTok) {
                            dismissOverlayImmediate()
                        }
                        executeTopHintAction(hint)
                    }, 95L)
                } else {
                    dismissOverlayImmediate()
                    mainHandler.post {
                        executeTopHintAction(hint)
                    }
                }
            }
        }
        val specW = View.MeasureSpec.makeMeasureSpec(maxPillW, View.MeasureSpec.AT_MOST)
        val specH = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        pillText.measure(specW, specH)
        val pillW = pillText.measuredWidth.coerceAtLeast(dp(64))
        val pillH = pillText.measuredHeight.coerceAtLeast(dp(32))
        activeTopHintW = pillW
        activeTopHintH = pillH

        val px = (cardX + (cardW - pillW) / 2)
            .coerceIn(dp(12), (screenW - dp(12) - pillW).coerceAtLeast(dp(12)))
        val aboveY = cardY - pillH - dp(10)
        val belowY = cardY + cardH + dp(10)
        val py = if (aboveY >= safeTop) aboveY else belowY.coerceAtMost((screenH - safeBottom - pillH).coerceAtLeast(safeTop))
        val placedAbove = py < cardY
        val cornerRadius = if (pillText.lineCount > 1 || pillH > dp(44)) {
            minOf(pillH / 2f, dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat())
        } else {
            pillH / 2f
        }

        dlg.setContentView(
            pillText,
            ViewGroup.LayoutParams(pillW, pillH)
        )
        dlg.window?.let { win ->
            win.setTitle("HyperHaloTopHint")
            win.addFlags(WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
            HyperMaterialHelper.applyWindowGlassBlur(
                appContext,
                win,
                cornerRadius,
                isDark,
                HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
            )
            win.setLayout(pillW, pillH)
            win.attributes = win.attributes.apply {
                title = "HyperHaloTopHint"
                OverlayDesignTokens.configureEdgeToEdgeWindow(this)
                width = pillW
                height = pillH
                gravity = Gravity.TOP or Gravity.START
                x = px
                y = py
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        topHintDialog = dlg
        topHintTextView = pillText
        topHintIsDarkTheme = isDark
        topHintUseLight = isDark
        topHintShadowColor = Color.parseColor(if (isDark) "#73000000" else "#99FFFFFF")
        val reducedMotion = OverlayDesignTokens.isReducedMotion()
        pillText.translationY = if (reducedMotion) 0f else if (placedAbove) dp(7).toFloat() else -dp(7).toFloat()
        pillText.scaleX = if (reducedMotion) 1f else 0.94f
        pillText.scaleY = if (reducedMotion) 1f else 0.94f
        runCatching { dlg.show() }
        HyperMaterialHelper.runWhenMaterialReady(dlg) {
            if (topHintDialog !== dlg || dismissing || !dlg.isShowing) return@runWhenMaterialReady
            startTopHintLumaWatch(px, py, pillW, pillH, stopTitle = "HyperHaloBackdrop")
            if (!reducedMotion) {
                pillText.animate()
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(OverlayDesignTokens.DOCK_EXPAND_MS)
                    .setInterpolator(OverlayDesignTokens.spatialStandardSpring())
                    .start()
            }
            animateDialogWindow(
                dialog = dlg,
                fromX = null,
                toX = null,
                fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                toAlpha = 1f,
                durationMs = OverlayDesignTokens.CARD_ENTER_MS,
                interpolator = OverlayDesignTokens.effectsEnterInterpolator()
            )
        }
    }

    private fun cancelChargingSequence(fadeOut: Boolean, preserveQqUpgradeJob: Boolean = false) {
        activeChargingPayload = null
        activeChargingHasLockedRect = false
        if (!isCharging && chargingView == null && chargingAnimator == null) return
        isCharging = false
        activePointerCallback = null
        setPointerSessionActive(false)
        chargingAnimator?.cancel()
        chargingAnimator = null
        if (!preserveQqUpgradeJob) {
            qqCacheUpgradeJob?.cancel()
            qqCacheUpgradeJob = null
            qqCacheUpgradeDeferred = null
            qqCacheUpgradePath = null
        }
        val view = chargingView
        chargingView = null
        if (dockDialog?.isShowing != true && !transferStationController.isPanelOpen) {
            uninstallOverlaySystemGuards()
        }
        if (view == null) return
        if (fadeOut) {
            view.animate().cancel()
            view.animate()
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(OverlayDesignTokens.CARD_EXIT_MS)
                .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                .start()
            view.stopAndFadeOut(OverlayDesignTokens.CARD_EXIT_MS) {
                runCatching { windowManager?.removeView(view) }
            }
        } else {
            view.stopAmbient()
            runCatching { windowManager?.removeView(view) }
        }
    }

    private fun startQqCacheUpgradeIfNeeded(payload: PortalPayload): Deferred<File?>? {
        val staticPathForQq = payload.imagePath
        val eligible = (payload.type == PayloadType.IMAGE || payload.type == PayloadType.SCREENSHOT) &&
            QqWeChatCacheGifResolver.isQqFamilyPackage(payload.sourcePackage) &&
            !staticPathForQq.isNullOrBlank()
        if (!eligible) {
            qqCacheUpgradeJob?.cancel()
            qqCacheUpgradeJob = null
            qqCacheUpgradeDeferred = null
            qqCacheUpgradePath = null
            return null
        }
        val existingDeferred = qqCacheUpgradeDeferred
        if (qqCacheUpgradeJob?.isActive == true && qqCacheUpgradePath == staticPathForQq && existingDeferred != null) {
            return existingDeferred
        }
        qqCacheUpgradeJob?.cancel()
        qqCacheUpgradePath = staticPathForQq
        val matchPkg = payload.sourcePackage
        val matchX = payload.touchX
        val matchY = payload.touchY
        val deferred = controllerScope.async {
            QqWeChatCacheGifResolver.findMatchingAnimatedFile(
                context = appContext,
                capturedStaticFile = File(staticPathForQq),
                sourcePkg = matchPkg
            )
        }
        qqCacheUpgradeDeferred = deferred
        qqCacheUpgradeJob = controllerScope.launch {
            val matchedGif = deferred.await()
            if (matchedGif != null &&
                !dismissing &&
                activePortalImagePath != matchedGif.absolutePath &&
                activeChargingPayload?.imagePath != matchedGif.absolutePath
            ) {
                val applied = upgradeActivePayload(
                    sourcePkg = matchPkg,
                    touchX = matchX,
                    touchY = matchY,
                    payloadType = PayloadType.GIF,
                    imagePath = matchedGif.absolutePath
                )
                DiagnosticLogger.i(
                    "PortalOverlay",
                    "qqCacheUpgrade applied=$applied dismissing=$dismissing isCharging=$isCharging"
                )
            }
        }
        return deferred
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showPortalNow(
        payload: PortalPayload,
        overrideSide: PortalSide? = null,
        forceSmartHold: Boolean = false,
        fromLiveCharge: Boolean = false,
        openBigBangDirectly: Boolean = false,
        startPointerSession: Boolean = true,
        keepCardOnStationaryRelease: Boolean = false,
        suppressDismissPopup: Boolean = false,
        flashTargetBorder: Boolean = false,
        barometerMultiCapture: Boolean = false,
        preserveExistingQqJob: Boolean = false
    ) {
        val keepQqJob = (fromLiveCharge || preserveExistingQqJob) &&
            !payload.imagePath.isNullOrBlank() &&
            payload.imagePath == qqCacheUpgradePath &&
            qqCacheUpgradeJob?.isActive == true
        val hadPressGlow = barometerPressGlowView != null
        // Retain incoming capture path across dismissOverlayImmediate so background pruning cannot
        // delete the active card file during charging -> lifted card handoff.
        val incomingPinnedPath = payload.imagePath?.trim()?.takeIf { it.isNotEmpty() }
        if (incomingPinnedPath != null) {
            PortalBridgeProvider.retainActiveCapturePaths(listOf(incomingPinnedPath))
        }
        try {
            dismissOverlayImmediate(
                preservePointerSession = fromLiveCharge,
                preserveQqUpgradeJob = keepQqJob,
                preservePressGlowForHandoff = hadPressGlow
            )
            pinPortalCapturePath(incomingPinnedPath)
        } finally {
            if (incomingPinnedPath != null) {
                PortalBridgeProvider.releaseActiveCapturePaths(listOf(incomingPinnedPath))
            }
        }
        if (hadPressGlow) {
            dismissBarometerPressFeedback(burst = true, animate = true)
        }
        dismissing = false
        overlayShownAtUptimeMs = SystemClock.uptimeMillis()
        installOverlaySystemGuards(payload.sourcePackage)
        if (payload.sourcePackage.isNotBlank()) {
            pingHostMessengerIfNeeded(payload.sourcePackage)
        }

        val settings = PortalPrefs.settings.value
        val smartHoldMode = forceSmartHold ||
            (overrideSide == null && (settings.defaultDockSide == "SMART" || settings.defaultDockSide == "AUTO"))
        val side = overrideSide ?: when {
            payload.preferredSide == PortalSide.LEFT -> PortalSide.LEFT
            settings.defaultDockSide == "LEFT" -> PortalSide.LEFT
            else -> payload.preferredSide
        }
        val isDark = isSystemDarkMode()

        val installedPkgs = getInstalledPackagesCached()
        val shareSnapshot = ShareTargetScanner.getSnapshotCached(appContext)
        var activePayload = payload
        val initialBoostedRuleIds = PortalUsageMemory.topBoostedRuleIds(
            appContext,
            activePayload.sourcePackage,
            SecondaryActions.isImagePayload(activePayload)
        )
        val matches = IntentRouter.matchLocal(
            activePayload,
            installedPkgs,
            onlyInstalled = true,
            discoveredShareApps = shareSnapshot.apps,
            boostedRuleIds = initialBoostedRuleIds
        ).ifEmpty {
            IntentRouter.matchLocal(
                activePayload,
                installedPkgs,
                onlyInstalled = false,
                discoveredShareApps = shareSnapshot.apps,
                boostedRuleIds = initialBoostedRuleIds
            )
        }
        val pinnedMatches = IntentRouter.pinnedUtilityMatches(activePayload)
        val hasPinnedZone = pinnedMatches.isNotEmpty()
        var latestMatchesById: Map<String, RouteMatch> = matches.associateBy { it.rule.id }

        val metrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val screenW = metrics.width
        val screenH = metrics.height

        // Window 1: Subtle transparent backdrop (tap outside or side-swipe back to dismiss)
        val backdrop = BackDismissFrameLayout(
            context = appContext,
            edgeZonePx = dp(32),
            swipeThresholdPx = dp(28),
            screenWidthPx = screenW,
            onBackTriggered = { animateAndDismiss(activeDragCard, backdropView) }
        ).apply {
            setBackgroundColor(Color.parseColor(if (isDark) "#16000000" else "#0A000000"))
            alpha = 0f
        }
        val initiallyUntouchable = fromLiveCharge || pointerSessionActive || startPointerSession
        val backdropFlags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
            if (initiallyUntouchable) {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                0
            }
        val backdropParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            backdropFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            title = "HyperHaloBackdrop"
            OverlayDesignTokens.configureEdgeToEdgeWindow(this)
        }
        backdropView = backdrop
        val backdropAdded = runCatching {
            windowManager?.addView(backdrop, backdropParams)
            true
        }.getOrDefault(false)
        if (!backdropAdded) {
            backdropView = null
            dismissOverlayImmediate()
            return
        }
        backdrop.animate().alpha(1f).setDuration(150).start()
        syncOverlayBackInterceptState()

        // Window 2: Side Icon Dock Dialog (Hardware Blur)
        val dDialog = createOverlayDialog(touchable = true, noLimits = true)
        val dockTargets = mutableListOf<DockTarget>()
        val dockWidth = dp(66)
        val dockCard = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = true
            clipToPadding = true
            setPadding(dp(3), dp(4), dp(3), dp(4))
        }

        // Window 3: Lifted Draggable Payload Dialog (Hardware Blur for text, padded rounded frame for image)
        val pDialog = createOverlayDialog(noLimits = true)
        val lifted = buildLiftedPayloadView(payload, isDark)
        val dragRoot = lifted.rootView
        val dragCard = lifted.cardView
        activeDragCard = dragCard
        dragIsWindowGlass = lifted.isWindowGlass
        activeDragTextView = lifted.textView
        activeTextIsDarkTheme = isDark
        activeTextUseLight = null
        liveCardLumaReceived = false
        activeDragCardRevealed = false
        pendingCardRevealFallback?.let { mainHandler.removeCallbacks(it) }
        pendingCardRevealFallback = null
        if (lifted.textView != null) {
            val cacheAgeMs = SystemClock.uptimeMillis() - cachedBackdropUptimeMs
            if ((cachedBackdropLuma == null || cacheAgeMs > 2500L) && lumaCaptureJob?.isActive != true) {
                preCaptureBackdropLuma()
            }
        }

        pDialog.setContentView(
            dragRoot,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        pDialog.window?.let { win ->
            win.setTitle("HyperHaloDragCard")
            if (lifted.isWindowGlass) {
                HyperMaterialHelper.applyWindowGlassBlur(
                    appContext,
                    win,
                    dp(18).toFloat(),
                    isDark,
                    smoothCorner = false
                )
            } else {
                win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            }
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                title = "HyperHaloDragCard"
                width = WindowManager.LayoutParams.WRAP_CONTENT
                height = WindowManager.LayoutParams.WRAP_CONTENT
                gravity = Gravity.TOP or Gravity.START
                x = if (side == PortalSide.RIGHT) (screenW * 0.35f).toInt() else (screenW * 0.30f).toInt()
                y = (screenH * 0.42f).toInt()
                alpha = if (lifted.isWindowGlass) HyperMaterialHelper.WARMUP_HIDDEN_ALPHA else 0f
            }
        }
        dragDialog = pDialog

        var currentDockSide: PortalSide? = if (smartHoldMode) null else side
        var dockExpanded = !smartHoldMode
        activeDockExpanded = dockExpanded
        var collapseDockRef: (() -> Unit)? = null
        var currentDockRuleIds: List<String> = emptyList()
        var nextCollectId = 1L
        val collectedItems = mutableListOf<StashItem>()
        run {
            val initIsImage = SecondaryActions.isImagePayload(payload)
            if (initIsImage && !payload.imagePath.isNullOrBlank()) {
                val initialMime = inferMimeTypeWithoutIo(payload.type, payload.imagePath)
                collectedItems += StashItem(
                    id = nextCollectId++,
                    kind = StashItemKind.IMAGE,
                    text = payload.text.trim(),
                    imagePath = payload.imagePath,
                    mimeType = initialMime,
                    payloadType = payload.type,
                    sourcePackage = payload.sourcePackage,
                    createdAtMs = System.currentTimeMillis()
                )
            } else if (payload.text.isNotBlank()) {
                collectedItems += StashItem(
                    id = nextCollectId++,
                    kind = StashItemKind.TEXT,
                    text = payload.text.trim(),
                    payloadType = if (payload.type == PayloadType.LINK) PayloadType.LINK else PayloadType.TEXT,
                    sourcePackage = payload.sourcePackage,
                    createdAtMs = System.currentTimeMillis()
                )
            }
        }
        activePortalSourcePkg = payload.sourcePackage
        activePortalPayloadType = payload.type
        activePortalImagePath = payload.imagePath
        activePortalTouchX = payload.touchX
        activePortalTouchY = payload.touchY
        startQqCacheUpgradeIfNeeded(payload)
        activePortalUpgradeHandler = { upgradedType, upgradedPath ->
            if (!dismissing && activeDragCard != null && bigBangController == null && dragDialog === pDialog) {
                val prevPath = activePayload.imagePath
                pinPortalCapturePath(upgradedPath)
                activePayload = activePayload.copy(type = upgradedType, imagePath = upgradedPath)
                activePortalPayloadType = upgradedType
                activePortalImagePath = upgradedPath
                val matchIdx = collectedItems.indexOfFirst {
                    it.kind == StashItemKind.IMAGE && it.imagePath == prevPath
                }
                if (matchIdx >= 0) {
                    collectedItems[matchIdx] = collectedItems[matchIdx].copy(
                        imagePath = upgradedPath,
                        mimeType = inferMimeTypeWithoutIo(upgradedType, upgradedPath),
                        payloadType = upgradedType
                    )
                }
                val imgView = activeDragImageView
                val sessionTok = overlaySessionToken
                val cardRef = activeDragCard
                if (imgView != null && cardRef != null) {
                    val reqDimPx = dp(140)
                    controllerScope.launch {
                        val decoded = withContext(Dispatchers.IO) {
                            val file = File(upgradedPath)
                            if (!file.isFile || file.length() <= 0L) return@withContext null
                            val isAnim = upgradedType == PayloadType.GIF ||
                                GallerySaver.detectFileFormat(file).isAnimated
                            val anim = if (isAnim) decodeAnimatedPreview(upgradedPath, reqDimPx) else null
                            val bmp = if (anim == null) decodeThumbnail(upgradedPath, reqDimPx) else null
                            anim to bmp
                        } ?: return@launch
                        val isStale = dismissing ||
                            overlaySessionToken != sessionTok ||
                            activeDragCard !== cardRef ||
                            bigBangController != null ||
                            activeDragImageView !== imgView
                        if (isStale) {
                            decoded.first?.first?.stop()
                            decoded.second?.let { if (!it.isRecycled) it.recycle() }
                            return@launch
                        }
                        if (upgradedType == PayloadType.LIVE_PHOTO) {
                            attachLivePhotoBadgeIfNeeded(cardRef)
                        } else if (upgradedType == PayloadType.GIF) {
                            attachGifBadgeIfNeeded(cardRef)
                        }
                        val (animPreview, thumbBitmap) = decoded
                        if (animPreview != null) {
                            val (animDrawable, _, _) = animPreview
                            activeAnimatedDrawable?.stop()
                            activeAnimatedDrawable = animDrawable
                            animDrawable.start()
                            imgView.background = null
                            imgView.setImageDrawable(animDrawable)
                            imgView.alpha = 0.72f
                            imgView.animate()
                                .alpha(1f)
                                .setDuration(OverlayDesignTokens.CARD_ENTER_MS)
                                .setInterpolator(OverlayDesignTokens.effectsEnterInterpolator())
                                .start()
                        } else if (thumbBitmap != null && !thumbBitmap.isRecycled) {
                            imgView.background = null
                            imgView.setImageBitmap(thumbBitmap)
                            imgView.alpha = 0.72f
                            imgView.animate()
                                .alpha(1f)
                                .setDuration(OverlayDesignTokens.CARD_ENTER_MS)
                                .setInterpolator(OverlayDesignTokens.effectsEnterInterpolator())
                                .start()
                        }
                    }
                } else {
                    activeDragCard?.let { card ->
                        if (upgradedType == PayloadType.LIVE_PHOTO) {
                            attachLivePhotoBadgeIfNeeded(card)
                        } else if (upgradedType == PayloadType.GIF) {
                            attachGifBadgeIfNeeded(card)
                        }
                    }
                }
            }
        }
        var collectBadgeView: TextView? = null
        var collectTextRightPadApplied = false
        var lastTapCaptureMs = 0L
        var lastTapCaptureX = -1f
        var lastTapCaptureY = -1f
        var lastBackdropTapX = -1f
        var lastBackdropTapY = -1f
        lateinit var dragController: DragController
        lateinit var stashActivePayloadToTransferStation: (DockTarget?, String?) -> Unit

        val isBigBangTarget: (DockTarget) -> Boolean = { target ->
            target.match.rule.id == "bigbang" || target.match.rule.schemeTemplate == "action://big_bang"
        }

        val iconListLayout = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }

        val dockVerticalPadPx = dp(16)
        val pinnedReservePx = if (hasPinnedZone) {
            pinnedMatches.size * dp(48) +
                (pinnedMatches.size - 1).coerceAtLeast(0) * dp(6) +
                dp(22) +
                dockVerticalPadPx
        } else {
            dockVerticalPadPx
        }
        val totalMaxDockH = (screenH * 0.58f).toInt()
        val scrollMaxH = (totalMaxDockH - pinnedReservePx).coerceAtLeast(dp(200))

        val dockScroll = MaxHeightScrollView(appContext, scrollMaxH).apply {
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = true
            clipToPadding = true
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BOUNDS
            layoutParams = LinearLayout.LayoutParams(
                dp(60),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(iconListLayout)
        }
        dockCard.addView(dockScroll)

        lateinit var rebuildDockTargets: (List<RouteMatch>, Boolean) -> Unit
        lateinit var rebuildPinnedTargets: (List<RouteMatch>, Boolean, Boolean) -> Unit

        val animateSlotViewsEntrance: (List<View>, Boolean) -> Unit = { views, fromRefresh ->
            if (OverlayDesignTokens.isReducedMotion()) {
                views.forEach { slotView ->
                    val animTarget = (slotView as? ViewGroup)?.getChildAt(0) ?: slotView
                    animTarget.animate().cancel()
                    cancelViewSprings(animTarget)
                    animTarget.alpha = 1f
                    animTarget.scaleX = 1f
                    animTarget.scaleY = 1f
                    animTarget.translationY = 0f
                }
            } else {
                val interp = OverlayDesignTokens.spatialStandardSpring()
                val startScale = if (fromRefresh) 0.94f else 0.96f
                val startOffsetY = dp(if (fromRefresh) 4 else 5).toFloat()
                val duration = OverlayDesignTokens.DOCK_EXPAND_MS
                views.forEachIndexed { idx, slotView ->
                    val animTarget = (slotView as? ViewGroup)?.getChildAt(0) ?: slotView
                    animTarget.animate().cancel()
                    cancelViewSprings(animTarget)
                    animTarget.alpha = if (fromRefresh) 0.6f else 1f
                    animTarget.scaleX = startScale
                    animTarget.scaleY = startScale
                    animTarget.translationY = startOffsetY
                    val delayMs = if (fromRefresh) {
                        0L
                    } else {
                        idx.coerceAtMost(OverlayDesignTokens.STAGGER_MAX_ITEMS) * OverlayDesignTokens.STAGGER_STEP_MS
                    }
                    animTarget.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationY(0f)
                        .setStartDelay(delayMs)
                        .setDuration(duration)
                        .setInterpolator(interp)
                        .withEndAction {
                            animTarget.animate().setStartDelay(0L)
                        }
                        .start()
                }
            }
        }

        val isCopyTarget: (DockTarget) -> Boolean = { target ->
            target.match.rule.id == "copy" || target.match.rule.schemeTemplate == "action://copy_text"
        }
        val isStashTarget: (DockTarget) -> Boolean = { target ->
            SecondaryActions.isStashRule(target.match.rule)
        }

        val executeTarget: (DockTarget) -> Unit = { target ->
            val latestMatch = latestMatchesById[target.match.rule.id] ?: target.match
            val snapshotCollected = collectedItems.toList()
            val payloadToRun = activePayload
            if (snapshotCollected.size > 1) {
                if (isCopyTarget(target)) {
                    val textItems = snapshotCollected.filter { it.kind == StashItemKind.TEXT && it.text.isNotBlank() }
                    val merged = UrlExtractor.cleanTextUrls(
                        TransferStationStore.mergeTexts(textItems),
                        PortalPrefs.getUrlCleanRules()
                    )
                    dismissOverlayImmediate()
                    if (merged.isNotBlank()) {
                        mainHandler.post {
                            HyperFreeformLauncher.copyTextReliably(appContext, merged)
                            val msg = if (textItems.size > 1) "已合并复制 ${textItems.size} 条文字" else "已复制到剪贴板"
                            SystemToastHelper.show(appContext, msg)
                        }
                    }
                } else {
                    val hasImageItem = snapshotCollected.any { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
                    PortalUsageMemory.recordUsage(appContext, payloadToRun.sourcePackage, hasImageItem, latestMatch.rule.id)
                    val launched = HyperFreeformLauncher.launchStashItems(appContext, latestMatch, snapshotCollected)
                    if (!launched) {
                        DiagnosticLogger.w(
                            "PortalOverlayController",
                            "Multi-collect launchStashItems returned false for rule=${latestMatch.rule.id}, count=${snapshotCollected.size}"
                        )
                    }
                    dismissOverlayImmediate()
                }
            } else if (isCopyTarget(target)) {
                dismissOverlayImmediate()
                // Defer 1 frame past overlay teardown so the focusable clipboard probe acquires focus cleanly.
                mainHandler.post {
                    HyperFreeformLauncher.launchMatch(appContext, latestMatch, payloadToRun)
                }
            } else {
                PortalUsageMemory.recordUsage(
                    appContext,
                    payloadToRun.sourcePackage,
                    SecondaryActions.isImagePayload(payloadToRun),
                    latestMatch.rule.id
                )
                HyperFreeformLauncher.launchMatch(appContext, latestMatch, payloadToRun)
                dismissOverlayImmediate()
            }
        }

        var morphCopySlotIconRef: ((Boolean, Boolean) -> Unit)? = null
        val showBigBangWithText: (DockTarget, String, Int, Float) -> Unit =
            { target, textToExplode, anchorOffset, anchorRatio ->
                if (!dismissing) {
                    val cleanText = textToExplode.trim()
                    if (cleanText.isBlank()) {
                        SystemToastHelper.show(appContext, "当前没有可拆分的文字", Toast.LENGTH_SHORT)
                    } else {
                        target.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        cancelViewSprings(target.view)
                        target.view.animate().cancel()
                        target.view.scaleX = 1.10f
                        target.view.scaleY = 1.10f
                        target.view.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                            .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                            .start()
                        activePointerCallback = null
                        setPointerSessionActive(false)
                        updateBackdropTouchable(touchable = true)

                        val activeSide = currentDockSide ?: side
                        currentDockSide = activeSide
                        dockExpanded = true

                        dialogAnimators.remove(dDialog)?.cancel()
                        dockTargets.forEach { dt ->
                            val animTarget = (dt.view as? ViewGroup)?.getChildAt(0) ?: dt.view
                            animTarget.animate().cancel()
                            animTarget.alpha = 1f
                            animTarget.scaleX = 1f
                            animTarget.scaleY = 1f
                            animTarget.translationY = 0f
                        }
                        dDialog.window?.let { win ->
                            val lp = win.attributes
                            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                            lp.gravity = (if (activeSide == PortalSide.LEFT) Gravity.START else Gravity.END) or
                                Gravity.CENTER_VERTICAL
                            lp.x = dp(11)
                            lp.alpha = 1f
                            if (dDialog.isShowing && win.decorView.isAttachedToWindow) {
                                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                                    .onFailure { win.attributes = lp }
                            } else {
                                win.attributes = lp
                            }
                        }
                        if (!dDialog.isShowing) {
                            runCatching { dDialog.show() }.onFailure { err ->
                                DiagnosticLogger.e("PortalOverlayController", "Failed to show dockDialog for BigBang", err)
                            }
                        }
                        startDockPinnedLumaWatches(resetCache = true)
                        dragController.lockDockSide(activeSide)

                        activeAnimatedDrawable?.stop()
                        activeAnimatedDrawable = null
                        fadeOutAndDismissDialog(pDialog, dragCard, lifted.isWindowGlass)

                        bigBangController?.dismissImmediate()
                        val controller = BigBangPanelController(
                            appContext = appContext,
                            windowManager = windowManager,
                            activeSide = activeSide,
                            isDark = isDark,
                            dockCard = dockCard,
                            initialText = cleanText,
                            anchorCharOffset = anchorOffset,
                            anchorParagraphRatio = anchorRatio,
                            syncHintProvider = { selected -> evaluateSyncTopHint(selected) },
                            asyncTranslationProvider = { selected -> evaluateAsyncTranslation(selected) },
                            coroutineScope = controllerScope,
                            onSelectionChanged = { selectedText, baseText ->
                                if (!dismissing) {
                                    val effectiveText = selectedText.ifBlank { baseText }
                                    val nextPayload = activePayload.copy(
                                        type = PayloadType.TEXT,
                                        text = effectiveText
                                    )
                                    val bbBoosted = PortalUsageMemory.topBoostedRuleIds(
                                        appContext,
                                        nextPayload.sourcePackage,
                                        isImage = false
                                    )
                                    val updatedMatches = IntentRouter.matchLocal(
                                        nextPayload,
                                        installedPkgs,
                                        onlyInstalled = true,
                                        discoveredShareApps = shareSnapshot.apps,
                                        boostedRuleIds = bbBoosted
                                    ).ifEmpty {
                                        IntentRouter.matchLocal(
                                            nextPayload,
                                            installedPkgs,
                                            onlyInstalled = false,
                                            discoveredShareApps = shareSnapshot.apps,
                                            boostedRuleIds = bbBoosted
                                        )
                                    }
                                    latestMatchesById = updatedMatches.associateBy { it.rule.id }
                                    val nextIds = updatedMatches.map { it.rule.id }
                                    if (nextIds != currentDockRuleIds) {
                                        currentDockRuleIds = nextIds
                                        rebuildDockTargets(updatedMatches, true)
                                        dockScroll.scrollTo(0, 0)
                                    } else {
                                        dockTargets.forEach { dt ->
                                            latestMatchesById[dt.match.rule.id]?.let { dt.match = it }
                                        }
                                    }
                                }
                            },
                            onDragHover = { rawX, rawY ->
                                dragController.updateHover(rawX, rawY)
                                bigBangController?.setTempDragHoveringDock(
                                    dragController.isHoveringAnyTarget || activeCapsule?.isShowing == true
                                )
                            },
                            onDragFinish = { isUp, selectedText ->
                                if (dismissing) {
                                    return@BigBangPanelController BigBangPanelController.DropOutcome.LAUNCHED_AND_DISMISSED
                                }
                                val outcome = dragController.consumeHoverOutcome()
                                val hovered = outcome.target
                                val stashCopy = outcome.stashCopy
                                val sub = outcome.subAction
                                if (isUp && sub != null) {
                                    if (sub.match.rule.schemeTemplate == SecondaryActions.SCHEME_STASH_TRANSFER) {
                                        stashActivePayloadToTransferStation(hovered, selectedText)
                                        BigBangPanelController.DropOutcome.STASHING_ANIMATED
                                    } else {
                                        dockCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                        val matchToRun = sub.match.copy(
                                            queryText = if (sub.match.queryText.isBlank()) selectedText else sub.match.queryText,
                                            manualSelection = true
                                        )
                                        val payloadToRun = activePayload.copy(
                                            type = PayloadType.TEXT,
                                            text = selectedText.ifBlank { activePayload.text },
                                            imagePath = null
                                        )
                                        val usageRuleId = if (SecondaryActions.isWeChatRule(sub.match.rule)) "wechat" else sub.match.rule.id
                                        sub.copyBeforeLaunch?.let { text ->
                                            HyperFreeformLauncher.copyTextReliably(appContext, text)
                                            val toast = sub.copyToast?.takeIf { it.isNotBlank() } ?: "内容已复制"
                                            SystemToastHelper.show(appContext, toast)
                                        }
                                        dismissing = true
                                        val outgoingBb = bigBangController
                                        bigBangController = null
                                        if (outgoingBb != null) {
                                            closingBigBangControllers += outgoingBb
                                            outgoingBb.animateOut(95L)
                                        }
                                        backdrop.animate().alpha(0f).setDuration(95L).start()
                                        val launchSessionTok = overlaySessionToken
                                        mainHandler.postDelayed({
                                            if (overlaySessionToken != launchSessionTok) return@postDelayed
                                            PortalUsageMemory.recordUsage(
                                                appContext,
                                                payloadToRun.sourcePackage,
                                                isImage = false,
                                                ruleId = usageRuleId
                                            )
                                            dismissOverlayImmediate()
                                            HyperFreeformLauncher.launchMatch(appContext, matchToRun, payloadToRun)
                                        }, 95L)
                                        BigBangPanelController.DropOutcome.LAUNCHED_AND_DISMISSED
                                    }
                                } else if (isUp && hovered != null) {
                                    if (isBigBangTarget(hovered)) {
                                        hovered.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                        BigBangPanelController.DropOutcome.RETOKENIZE_IN_PLACE
                                    } else if (isStashTarget(hovered) || (stashCopy && isCopyTarget(hovered))) {
                                        stashActivePayloadToTransferStation(hovered, selectedText)
                                        BigBangPanelController.DropOutcome.STASHING_ANIMATED
                                    } else {
                                        hovered.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                        val latestMatch = latestMatchesById[hovered.match.rule.id] ?: hovered.match
                                        val matchToRun = latestMatch.copy(
                                            queryText = selectedText,
                                            manualSelection = true
                                        )
                                        // Preserve original activePayload.text so share-code scanning still sees codes outside the selected URL chip.
                                        val payloadToRun = activePayload.copy(type = PayloadType.TEXT)
                                        dismissing = true
                                        val outgoingBb = bigBangController
                                        bigBangController = null
                                        if (outgoingBb != null) {
                                            closingBigBangControllers += outgoingBb
                                            outgoingBb.animateOut(95L)
                                        }
                                        backdrop.animate().alpha(0f).setDuration(95L).start()
                                        val launchSessionTok = overlaySessionToken
                                        mainHandler.postDelayed({
                                            if (overlaySessionToken != launchSessionTok) return@postDelayed
                                            PortalUsageMemory.recordUsage(
                                                appContext,
                                                payloadToRun.sourcePackage,
                                                isImage = false,
                                                ruleId = matchToRun.rule.id
                                            )
                                            dismissOverlayImmediate()
                                            HyperFreeformLauncher.launchMatch(appContext, matchToRun, payloadToRun)
                                        }, 95L)
                                        BigBangPanelController.DropOutcome.LAUNCHED_AND_DISMISSED
                                    }
                                } else {
                                    BigBangPanelController.DropOutcome.RELEASED_OFF_TARGET
                                }
                            }
                        )
                        bigBangController = controller
                        morphCopySlotIconRef?.invoke(false, false)
                        runCatching { controller.show() }.onSuccess {
                            // Re-anchor SecondaryCapsule strictly ABOVE BigBang's top/bottom panels
                            // (and below BigBang's on-demand tempDragDialog).
                            activeCapsule?.let { cap ->
                                cap.destroy()
                                cap.prepareWindowSlot()
                            }
                        }.onFailure { err ->
                            DiagnosticLogger.e("PortalOverlayController", "BigBang show crashed", err)
                            bigBangController = null
                            SystemToastHelper.show(appContext, "大爆炸展开失败，已自动恢复")
                            dismissOverlayImmediate()
                        }
                    }
                }
            }

        var ocrInProgress = false
        val openBigBangPanel: (DockTarget) -> Unit = { target ->
            val snapshotCollected = collectedItems.toList()
            if (snapshotCollected.size > 1) {
                val textItems = snapshotCollected.filter { it.kind == StashItemKind.TEXT && it.text.isNotBlank() }
                val imageItems = snapshotCollected.filter { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
                if (imageItems.isEmpty()) {
                    val merged = TransferStationStore.mergeTexts(textItems)
                    activePayload = activePayload.copy(
                        type = PayloadType.TEXT,
                        text = merged,
                        anchorCharOffset = -1,
                        anchorParagraphRatio = -1f
                    )
                    transferStationController.dismissMultiCollectBackStack()
                    showBigBangWithText(target, merged, -1, -1f)
                } else if (ocrInProgress) {
                    SystemToastHelper.show(appContext, "正在识字中，请稍候…")
                } else {
                    ocrInProgress = true
                    activePointerCallback = null
                    setPointerSessionActive(false)
                    dragRoot.setOnTouchListener(null)
                    lifted.haloView?.startAmbient(peak = 0.88f, periodMs = 1350L, fadeInMs = 160L)
                    dragCard.animate().cancel()
                    val ocrPulseAnim = ValueAnimator.ofFloat(0.91f, 0.955f).apply {
                        duration = 720L
                        repeatMode = ValueAnimator.REVERSE
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = OverlayDesignTokens.effectsHoverInterpolator()
                        addUpdateListener { a ->
                            val s = a.animatedValue as Float
                            dragCard.scaleX = s
                            dragCard.scaleY = s
                        }
                        start()
                    }
                    transferStationController.dismissMultiCollectBackStack()
                    val progressMsg = if (textItems.isNotEmpty()) "正在识别图片文字并与文本合并…" else "正在识别 ${imageItems.size} 张图片中的文字…"
                    val showProgressToast = Runnable {
                        if (!dismissing && ocrInProgress) SystemToastHelper.show(appContext, progressMsg)
                    }
                    mainHandler.postDelayed(showProgressToast, 350L)
                    ocrJob?.cancel()
                    ocrJob = controllerScope.launch {
                        try {
                            val segments = mutableListOf<String>()
                            var lastError = ""
                            for (item in snapshotCollected) {
                                when {
                                    item.kind == StashItemKind.TEXT && item.text.isNotBlank() -> segments += item.text.trim()
                                    item.kind == StashItemKind.IMAGE && !item.imagePath.isNullOrBlank() -> {
                                        val res = AicrOcrClient.recognizeImageFile(appContext, item.imagePath)
                                        if (res.status == AicrOcrClient.Status.OK && res.text.isNotBlank()) {
                                            segments += res.text.trim()
                                        } else if (res.diagnostic.isNotBlank()) {
                                            lastError = res.diagnostic
                                        }
                                    }
                                }
                            }
                            mainHandler.removeCallbacks(showProgressToast)
                            if (dismissing) return@launch
                            val combined = segments.joinToString("\n\n").trim()
                            if (combined.isNotBlank()) {
                                activePayload = activePayload.copy(
                                    type = PayloadType.TEXT,
                                    text = combined,
                                    anchorCharOffset = -1,
                                    anchorParagraphRatio = -1f
                                )
                                val ocrBoosted = PortalUsageMemory.topBoostedRuleIds(
                                    appContext,
                                    activePayload.sourcePackage,
                                    isImage = false
                                )
                                val ocrMatches = IntentRouter.matchLocal(
                                    activePayload,
                                    installedPkgs,
                                    onlyInstalled = true,
                                    discoveredShareApps = shareSnapshot.apps,
                                    boostedRuleIds = ocrBoosted
                                ).ifEmpty {
                                    IntentRouter.matchLocal(
                                        activePayload,
                                        installedPkgs,
                                        onlyInstalled = false,
                                        discoveredShareApps = shareSnapshot.apps,
                                        boostedRuleIds = ocrBoosted
                                    )
                                }
                                val ocrPinnedMatches = IntentRouter.pinnedTextMatches(activePayload)
                                latestMatchesById = (ocrMatches + ocrPinnedMatches).associateBy { it.rule.id }
                                currentDockRuleIds = ocrMatches.map { it.rule.id }
                                rebuildPinnedTargets(ocrPinnedMatches, true, true)
                                rebuildDockTargets(ocrMatches, true)
                                dockScroll.scrollTo(0, 0)
                                showBigBangWithText(target, combined, -1, -1f)
                            } else {
                                SystemToastHelper.show(appContext, lastError.ifBlank { "未在图片中识别到文字" }, Toast.LENGTH_SHORT)
                                dismissOverlayImmediate()
                            }
                        } finally {
                            ocrPulseAnim.cancel()
                            mainHandler.removeCallbacks(showProgressToast)
                            ocrInProgress = false
                        }
                    }
                }
            } else {
            val imgPath = activePayload.imagePath
            if (!activePayload.isTextLike && !imgPath.isNullOrBlank() && activePayload.text.isBlank()) {
                if (ocrInProgress) {
                    SystemToastHelper.show(appContext, "正在识字中，请稍候…")
                } else {
                    ocrInProgress = true
                    // Release pointer capture & lock card touch while AICR runs, keeping the card with an accelerated halo as feedback.
                    activePointerCallback = null
                    setPointerSessionActive(false)
                    dragRoot.setOnTouchListener(null)
                    lifted.haloView?.startAmbient(peak = 0.88f, periodMs = 1350L, fadeInMs = 160L)
                    dragCard.animate().cancel()
                    val ocrPulseAnim = ValueAnimator.ofFloat(0.91f, 0.955f).apply {
                        duration = 720L
                        repeatMode = ValueAnimator.REVERSE
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = OverlayDesignTokens.effectsHoverInterpolator()
                        addUpdateListener { a ->
                            val s = a.animatedValue as Float
                            dragCard.scaleX = s
                            dragCard.scaleY = s
                        }
                        start()
                    }
                    val showProgressToast = Runnable {
                        if (!dismissing && ocrInProgress) {
                            SystemToastHelper.show(appContext, "正在调用澎湃 AICR 识字…")
                        }
                    }
                    mainHandler.postDelayed(showProgressToast, 350L)
                    ocrJob?.cancel()
                    ocrJob = controllerScope.launch {
                        try {
                            val result = AicrOcrClient.recognizeImageFile(appContext, imgPath)
                            mainHandler.removeCallbacks(showProgressToast)
                            if (dismissing) return@launch
                            if (result.status == AicrOcrClient.Status.OK && result.text.isNotBlank()) {
                                activePayload = activePayload.copy(
                                    type = PayloadType.TEXT,
                                    text = result.text,
                                    anchorCharOffset = -1,
                                    anchorParagraphRatio = -1f
                                )
                                val ocrBoosted = PortalUsageMemory.topBoostedRuleIds(
                                    appContext,
                                    activePayload.sourcePackage,
                                    isImage = false
                                )
                                val ocrMatches = IntentRouter.matchLocal(
                                    activePayload,
                                    installedPkgs,
                                    onlyInstalled = true,
                                    discoveredShareApps = shareSnapshot.apps,
                                    boostedRuleIds = ocrBoosted
                                ).ifEmpty {
                                    IntentRouter.matchLocal(
                                        activePayload,
                                        installedPkgs,
                                        onlyInstalled = false,
                                        discoveredShareApps = shareSnapshot.apps,
                                        boostedRuleIds = ocrBoosted
                                    )
                                }
                                val ocrPinnedMatches = IntentRouter.pinnedTextMatches(activePayload)
                                latestMatchesById = (ocrMatches + ocrPinnedMatches).associateBy { it.rule.id }
                                currentDockRuleIds = ocrMatches.map { it.rule.id }
                                rebuildPinnedTargets(ocrPinnedMatches, true, true)
                                rebuildDockTargets(ocrMatches, true)
                                dockScroll.scrollTo(0, 0)
                                showBigBangWithText(target, result.text, -1, -1f)
                            } else {
                                val reason = result.diagnostic.ifBlank { "未在图片中识别到文字" }
                                DiagnosticLogger.w("PortalOverlayController", "AICR OCR failed: ${result.status} - $reason")
                                SystemToastHelper.show(appContext, reason, Toast.LENGTH_SHORT)
                                dismissOverlayImmediate()
                            }
                        } finally {
                            ocrPulseAnim.cancel()
                            mainHandler.removeCallbacks(showProgressToast)
                            ocrInProgress = false
                        }
                    }
                }
            } else {
                showBigBangWithText(
                    target,
                    activePayload.text,
                    activePayload.anchorCharOffset,
                    activePayload.anchorParagraphRatio
                )
            }
            }
        }

        stashActivePayloadToTransferStation = { copyTargetArg, overrideBigBangText ->
            activePointerCallback = null
            setPointerSessionActive(false)
            val activeBigBang = bigBangController
            if (activeBigBang != null) {
                val textToStash = overrideBigBangText?.trim().orEmpty().ifBlank { activeBigBang.activeDragText.trim() }
                val added = TransferStationStore.addText(textToStash, activePayload.sourcePackage)
                val totalCount = TransferStationStore.count()
                if (added == null) {
                    SystemToastHelper.show(appContext, "没有可存入中转站的内容")
                } else {
                    dockCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    fadeOutTopHintDialog(90L)
                    dismissing = true
                    val copyTarget = copyTargetArg
                        ?: dockTargets.firstOrNull { isStashTarget(it) }
                        ?: dockTargets.firstOrNull { isCopyTarget(it) }
                    val targetCX: Int
                    val targetCY: Int
                    if (copyTarget != null) {
                        val slotLoc = IntArray(2)
                        copyTarget.view.getLocationOnScreen(slotLoc)
                        targetCX = slotLoc[0] + copyTarget.view.width / 2
                        targetCY = slotLoc[1] + copyTarget.view.height / 2
                    } else {
                        targetCX = if ((currentDockSide ?: side) == PortalSide.RIGHT) screenW - dp(44) else dp(44)
                        targetCY = screenH / 2
                    }
                    backdrop.animate().alpha(0f).setDuration(165L).start()
                    activeBigBang.animateTempDragCardSuctionTo(targetCX, targetCY) {
                        dismissOverlayImmediate()
                        SystemToastHelper.show(appContext, "已存入中转站（已有 ${totalCount} 条）")
                    }
                }
            } else {
                dragCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                val snapshotItems = collectedItems.toList()
                var savedCount = 0
                var duplicateCount = 0
                if (snapshotItems.size > 1) {
                    for (item in snapshotItems) {
                        val ok = when {
                            item.kind == StashItemKind.TEXT && item.text.isNotBlank() -> {
                                val (stored, isDup) = TransferStationStore.addTextWithStatus(
                                    text = item.text,
                                    sourcePackage = item.sourcePackage,
                                    payloadType = item.payloadType
                                )
                                if (isDup) duplicateCount++
                                stored != null && !isDup
                            }
                            item.kind == StashItemKind.IMAGE && !item.imagePath.isNullOrBlank() -> {
                                val (stored, isDup) = TransferStationStore.addFromPayloadWithStatus(
                                    appContext,
                                    PortalPayload(
                                        type = item.payloadType,
                                        text = item.text,
                                        imagePath = item.imagePath,
                                        sourcePackage = item.sourcePackage
                                    )
                                )
                                if (isDup) duplicateCount++
                                stored != null && !isDup
                            }
                            else -> false
                        }
                        if (ok) savedCount++
                    }
                } else {
                    val (stored, isDup) = TransferStationStore.addFromPayloadWithStatus(appContext, activePayload)
                    if (isDup) {
                        duplicateCount = 1
                    } else if (stored != null) {
                        savedCount = 1
                    }
                }
                val totalCount = TransferStationStore.count()
                if (savedCount == 0 && duplicateCount > 0) {
                    val dupMsg = if (snapshotItems.any { it.kind == StashItemKind.IMAGE } || activePayload.hasImage) {
                        "中转站已存在相同图片"
                    } else {
                        "中转站已存在相同内容"
                    }
                    SystemToastHelper.show(appContext, dupMsg)
                    animateAndDismiss(dragCard, backdrop)
                } else if (savedCount == 0) {
                    SystemToastHelper.show(appContext, "没有可存入中转站的内容")
                    animateAndDismiss(dragCard, backdrop)
                } else {
                    fadeOutTopHintDialog(90L)
                    dismissing = true
                    val copyTarget = copyTargetArg
                        ?: dockTargets.firstOrNull { isStashTarget(it) }
                        ?: dockTargets.firstOrNull { isCopyTarget(it) }
                    val targetCX: Int
                    val targetCY: Int
                    if (copyTarget != null) {
                        val slotLoc = IntArray(2)
                        copyTarget.view.getLocationOnScreen(slotLoc)
                        targetCX = slotLoc[0] + copyTarget.view.width / 2
                        targetCY = slotLoc[1] + copyTarget.view.height / 2
                    } else {
                        targetCX = if ((currentDockSide ?: side) == PortalSide.RIGHT) screenW - dp(44) else dp(44)
                        targetCY = screenH / 2
                    }
                    val cardWin = pDialog.window
                    val startCX = (cardWin?.attributes?.x ?: 0) + dragRoot.width / 2
                    val startCY = (cardWin?.attributes?.y ?: 0) + dragRoot.height / 2
                    val startX = cardWin?.attributes?.x ?: 0
                    val startY = cardWin?.attributes?.y ?: 0
                    val dx = targetCX - startCX
                    val dy = targetCY - startCY
                    val startAlpha = cardWin?.attributes?.alpha ?: 1f

                    val scaleTarget = if (lifted.isWindowGlass) {
                        cardWin?.let { HyperMaterialHelper.resolveScaleTargetView(it) }
                    } else {
                        dragCard
                    }
                    scaleTarget?.let { cancelViewSprings(it) }
                    scaleTarget?.animate()?.cancel()
                    scaleTarget?.animate()
                        ?.scaleX(0.18f)
                        ?.scaleY(0.18f)
                        ?.setDuration(OverlayDesignTokens.SUCTION_EXIT_MS)
                        ?.setInterpolator(OverlayDesignTokens.effectsSuctionInterpolator())
                        ?.start()
                    transferStationController.animateMultiCollectBackStackSuctionTo(
                        targetCX,
                        targetCY,
                        OverlayDesignTokens.SUCTION_EXIT_MS
                    )
                    backdrop.animate().alpha(0f).setDuration(OverlayDesignTokens.PANEL_EXIT_MS).start()

                    val toastMsg = if (savedCount > 1) {
                        "已存入 $savedCount 条到中转站（共 ${totalCount} 条）"
                    } else {
                        "已存入中转站（已有 ${totalCount} 条）"
                    }
                    val suctionAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = OverlayDesignTokens.SUCTION_EXIT_MS
                        interpolator = OverlayDesignTokens.effectsSuctionInterpolator()
                        addUpdateListener { anim ->
                            val f = anim.animatedFraction
                            val w = pDialog.window ?: return@addUpdateListener
                            if (!pDialog.isShowing || !w.decorView.isAttachedToWindow) return@addUpdateListener
                            val lp = w.attributes
                            lp.x = (startX + dx * f).roundToInt()
                            lp.y = (startY + dy * f).roundToInt()
                            lp.alpha = startAlpha * (1f - f)
                            runCatching { windowManager?.updateViewLayout(w.decorView, lp) }
                        }
                        addListener(object : AnimatorListenerAdapter() {
                            private var cancelled = false
                            override fun onAnimationCancel(animation: Animator) {
                                cancelled = true
                            }
                            override fun onAnimationEnd(animation: Animator) {
                                activeAnimators.remove(animation)
                                if (cancelled) return
                                dismissOverlayImmediate()
                                SystemToastHelper.show(appContext, toastMsg)
                            }
                        })
                    }
                    activeAnimators.add(suctionAnim)
                    suctionAnim.start()
                }
            }
        }

        val insertAndExecute: (DockTarget) -> Unit = { target ->
            if (!dismissing) {
                if (isBigBangTarget(target)) {
                    fadeOutTopHintDialog()
                    // Defer past pDialog's onTouch(ACTION_UP) dispatch to avoid dismissing pDialog mid-event.
                    mainHandler.post {
                        if (!dismissing) {
                            openBigBangPanel(target)
                        }
                    }
                } else if (
                    isStashTarget(target) ||
                    (isCopyTarget(target) &&
                        SecondaryActions.shouldDirectStashForCollectedItems(
                            items = collectedItems,
                            fallbackPayload = activePayload,
                            inBigBangTextMode = bigBangController != null
                        ))
                ) {
                    stashActivePayloadToTransferStation(target, null)
                } else {
                    fadeOutTopHintDialog(110L)
                    dismissing = true
                    setPointerSessionActive(false)
                    target.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    if (isCopyTarget(target) && collectedItems.size <= 1) {
                        val latestMatch = latestMatchesById[target.match.rule.id] ?: target.match
                        val immediateCopyText = UrlExtractor.cleanTextUrls(
                            latestMatch.queryText.ifBlank { activePayload.text }.trim(),
                            PortalPrefs.getUrlCleanRules()
                        )
                        if (immediateCopyText.isNotEmpty()) {
                            HyperFreeformLauncher.copyTextReliably(appContext, immediateCopyText)
                        }
                    }

                    cancelViewSprings(target.view)
                    target.view.animate().cancel()
                    target.view.animate()
                        .scaleX(0.88f)
                        .scaleY(0.88f)
                        .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                        .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                        .withEndAction {
                            target.view.animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                                .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                                .start()
                        }
                        .start()

                    val dragAlpha = pDialog.window?.attributes?.alpha ?: 1f
                    var executed = false
                    val triggerDockExit = {
                        val curX = dDialog.window?.attributes?.x ?: dp(11)
                        val curAlpha = dDialog.window?.attributes?.alpha ?: 1f
                        val dropExitMs = OverlayDesignTokens.CARD_EXIT_MS
                        backdrop.animate()
                            .alpha(0f)
                            .setDuration(dropExitMs)
                            .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                            .start()
                        animateDialogWindow(
                            dialog = dDialog,
                            fromX = curX,
                            toX = -dp(64),
                            fromAlpha = curAlpha,
                            toAlpha = 0f,
                            durationMs = dropExitMs,
                            interpolator = OverlayDesignTokens.effectsExitInterpolator()
                        ) {
                            if (!executed) {
                                executed = true
                                executeTarget(target)
                            }
                        }
                    }
                    val exitSessionTok = overlaySessionToken
                    mainHandler.postDelayed({
                        if (!executed && overlaySessionToken == exitSessionTok) {
                            if (dDialog.isShowing) {
                                triggerDockExit()
                            } else {
                                executed = true
                                executeTarget(target)
                            }
                        }
                    }, 30L)

                    val dropCardExitMs = OverlayDesignTokens.CARD_EXIT_MS
                    if (lifted.isWindowGlass) {
                        val activeSide = currentDockSide ?: side
                        val curDragX = pDialog.window?.attributes?.x ?: 0
                        val insertShift = if (activeSide == PortalSide.RIGHT) dp(24) else -dp(24)
                        pDialog.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) }?.let { st ->
                            cancelViewSprings(st)
                            st.animate().cancel()
                            st.animate()
                                .setStartDelay(0L)
                                .scaleX(0.76f)
                                .scaleY(0.76f)
                                .setDuration(dropCardExitMs)
                                .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                                .start()
                        }
                        transferStationController.animateMultiCollectBackStackExit(
                            targetScale = 0.76f,
                            targetAlpha = 0f,
                            shiftX = insertShift,
                            durationMs = dropCardExitMs
                        )
                        animateDialogWindow(
                            dialog = pDialog,
                            fromX = curDragX,
                            toX = curDragX + insertShift,
                            fromAlpha = dragAlpha,
                            toAlpha = 0f,
                            durationMs = dropCardExitMs,
                            interpolator = OverlayDesignTokens.effectsExitInterpolator()
                        )
                    } else {
                        // Magnetic suction into the dropped dock slot while keeping dragCard.alpha = 1f
                        // (fading window alpha only) so GlowHaloView never clips.
                        val slotLoc = IntArray(2)
                        target.view.getLocationOnScreen(slotLoc)
                        val hasSlotPos = target.view.width > 0 && target.view.height > 0
                        val targetCX = slotLoc[0] + target.view.width / 2
                        val targetCY = slotLoc[1] + target.view.height / 2
                        val startX = pDialog.window?.attributes?.x ?: 0
                        val startY = pDialog.window?.attributes?.y ?: 0
                        val cardW = dragRoot.width.takeIf { it > 0 } ?: activeDragCardW.coerceAtLeast(dp(64))
                        val cardH = dragRoot.height.takeIf { it > 0 } ?: activeDragCardH.coerceAtLeast(dp(48))
                        val pullDx = if (hasSlotPos) ((targetCX - (startX + cardW / 2)) * 0.58f) else 0f
                        val pullDy = if (hasSlotPos) ((targetCY - (startY + cardH / 2)) * 0.58f) else 0f
                        val suctionInterp = OverlayDesignTokens.effectsSuctionInterpolator()

                        cancelViewSprings(dragCard)
                        dragCard.animate().cancel()
                        dragCard.alpha = 1f
                        if (!OverlayDesignTokens.isReducedMotion()) {
                            dragCard.animate()
                                .setStartDelay(0L)
                                .scaleX(0.32f)
                                .scaleY(0.32f)
                                .rotation(0f)
                                .setDuration(dropCardExitMs)
                                .setInterpolator(suctionInterp)
                                .start()
                        }
                        if (hasSlotPos) {
                            transferStationController.animateMultiCollectBackStackSuctionTo(
                                targetCX,
                                targetCY,
                                dropCardExitMs
                            )
                        } else {
                            transferStationController.animateMultiCollectBackStackExit(
                                targetScale = 0.32f,
                                targetAlpha = 0f,
                                durationMs = dropCardExitMs
                            )
                        }

                        if (!OverlayDesignTokens.isReducedMotion() && hasSlotPos) {
                            val dropSuctionAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                                duration = dropCardExitMs
                                interpolator = suctionInterp
                                addUpdateListener { anim ->
                                    val f = anim.animatedValue as Float
                                    val w = pDialog.window ?: return@addUpdateListener
                                    if (!pDialog.isShowing || !w.decorView.isAttachedToWindow) return@addUpdateListener
                                    val lp = w.attributes
                                    lp.x = (startX + pullDx * f).roundToInt()
                                    lp.y = (startY + pullDy * f).roundToInt()
                                    lp.alpha = (dragAlpha * (1f - f)).coerceIn(0f, 1f)
                                    runCatching { windowManager?.updateViewLayout(w.decorView, lp) }
                                }
                                addListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        activeAnimators.remove(animation)
                                    }

                                    override fun onAnimationCancel(animation: Animator) {
                                        activeAnimators.remove(animation)
                                    }
                                })
                            }
                            activeAnimators.add(dropSuctionAnim)
                            dropSuctionAnim.start()
                        } else {
                            animateDialogWindow(
                                dialog = pDialog,
                                fromX = null,
                                toX = null,
                                fromAlpha = dragAlpha,
                                toAlpha = 0f,
                                durationMs = dropCardExitMs,
                                interpolator = OverlayDesignTokens.effectsExitInterpolator()
                            )
                        }
                    }
                }
            }
        }

        val createSlotClickListener: (DockTarget) -> View.OnClickListener = { target ->
            View.OnClickListener {
                val activeBigBang = bigBangController
                if (activeBigBang != null) {
                    val selected = activeBigBang.currentSelectedText
                    if (isBigBangTarget(target)) {
                        if (selected.isNotBlank()) {
                            target.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                            activeBigBang.reTokenize(selected)
                        }
                    } else if (isStashTarget(target)) {
                        val effective = selected.ifBlank { activeBigBang.currentBaseText }
                        stashActivePayloadToTransferStation(target, effective)
                    } else {
                        val hasManualSelection = selected.isNotBlank()
                        val effective = selected.ifBlank { activeBigBang.currentBaseText }
                        val latestMatch = latestMatchesById[target.match.rule.id] ?: target.match
                        val matchToRun = latestMatch.copy(
                            queryText = effective,
                            manualSelection = hasManualSelection
                        )
                        // Preserve original activePayload.text so share-code scanning still sees codes outside the selected URL chip.
                        val payloadToRun = activePayload.copy(type = PayloadType.TEXT)
                        target.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        dismissing = true
                        closingBigBangControllers += activeBigBang
                        bigBangController = null
                        activeBigBang.animateOut(95L)
                        backdrop.animate().alpha(0f).setDuration(95L).start()
                        val clickLaunchTok = overlaySessionToken
                        mainHandler.postDelayed({
                            if (overlaySessionToken != clickLaunchTok) return@postDelayed
                            PortalUsageMemory.recordUsage(
                                appContext,
                                payloadToRun.sourcePackage,
                                isImage = false,
                                ruleId = matchToRun.rule.id
                            )
                            dismissOverlayImmediate()
                            HyperFreeformLauncher.launchMatch(appContext, matchToRun, payloadToRun)
                        }, 95L)
                    }
                } else {
                    insertAndExecute(target)
                }
            }
        }

        val pinnedTargets = ArrayList<DockTarget>(pinnedMatches.size)
        val dividerThickness = dp(1).coerceAtLeast(1)
        val dividerGroup = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(dp(38), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
            visibility = if (hasPinnedZone) View.VISIBLE else View.GONE
        }
        val topEtch = View(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dividerThickness)
            background = GradientDrawable().apply {
                setColor(if (isDark) OverlayDesignTokens.DARK_DIVIDER else OverlayDesignTokens.LIGHT_DIVIDER)
                cornerRadius = dividerThickness / 2f
            }
        }
        pinnedDividerTopView = topEtch
        dividerGroup.addView(topEtch)
        dockCard.addView(dividerGroup)

        val pinnedLayout = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(6), dp(4), dp(6), dp(5))
            visibility = if (hasPinnedZone) View.VISIBLE else View.GONE
        }
        dockCard.addView(pinnedLayout)

        val glyphSizePx = dp(44).coerceAtLeast(1)
        val initialPinnedTint = if (isDark) BackdropContrastResolver.LIGHT_ICON_COLOR else BackdropContrastResolver.DARK_ICON_COLOR
        val copyMaskBitmap by lazy { BuiltInRuleIcons.loadPinnedUtilityMask("copy", glyphSizePx) }
        val stashMaskBitmap by lazy { BuiltInRuleIcons.loadPinnedUtilityMask("stash", glyphSizePx) }
        val shouldDirectStashNow: () -> Boolean = {
            SecondaryActions.shouldDirectStashForCollectedItems(
                items = collectedItems,
                fallbackPayload = activePayload,
                inBigBangTextMode = bigBangController != null
            )
        }
        var copyMorphedToStash = false
        val morphCopySlotIcon: (Boolean, Boolean) -> Unit = { toStash, animate ->
            if (!toStash && shouldDirectStashNow()) {
                // Keep the Copy slot morphed to Transfer Station whenever images are held.
            } else {
                val iconView = pinnedIconViews["copy"]
                if (iconView != null && copyMorphedToStash != toStash) {
                    copyMorphedToStash = toStash
                    val nextBitmap = if (toStash) stashMaskBitmap else copyMaskBitmap
                    iconView.animate().cancel()
                    if (!animate) {
                        iconView.setImageBitmap(nextBitmap)
                        iconView.colorFilter = PorterDuffColorFilter(pinnedFooterCurrentTint, PorterDuff.Mode.SRC_IN)
                        iconView.scaleX = 1f
                        iconView.scaleY = 1f
                        iconView.rotation = 0f
                        iconView.alpha = 1f
                    } else {
                        iconView.animate()
                            .setStartDelay(0L)
                            .scaleX(0.52f)
                            .scaleY(0.52f)
                            .rotation(-22f)
                            .alpha(0f)
                            .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                            .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                            .withEndAction {
                                if (copyMorphedToStash == toStash && pinnedIconViews["copy"] === iconView) {
                                    iconView.setImageBitmap(nextBitmap)
                                    iconView.drawable?.mutate()?.setTint(pinnedFooterCurrentTint)
                                    iconView.colorFilter = PorterDuffColorFilter(pinnedFooterCurrentTint, PorterDuff.Mode.SRC_IN)
                                    iconView.rotation = 22f
                                    iconView.animate()
                                        .setStartDelay(0L)
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .rotation(0f)
                                        .alpha(1f)
                                        .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                                        .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                                        .start()
                                }
                            }
                            .start()
                    }
                }
            }
        }
        morphCopySlotIconRef = morphCopySlotIcon
        rebuildPinnedTargets = { targetPinned, animateEntrance, inBigBangOverride ->
            val wasVisible = pinnedLayout.visibility == View.VISIBLE
            val directStash = if (inBigBangOverride) false else shouldDirectStashNow()
            clearPinnedIconState()
            copyMorphedToStash = directStash
            pinnedDividerTopView = topEtch
            dockIsDarkTheme = isDark
            pinnedFooterUseLight = null
            pinnedFooterCurrentTint = initialPinnedTint
            pinnedDividerCurrentColor = if (isDark) OverlayDesignTokens.DARK_DIVIDER else OverlayDesignTokens.LIGHT_DIVIDER
            pinnedLayout.removeAllViews()
            pinnedTargets.clear()
            val showPinned = targetPinned.isNotEmpty()
            dividerGroup.visibility = if (showPinned) View.VISIBLE else View.GONE
            pinnedLayout.visibility = if (showPinned) View.VISIBLE else View.GONE
            if (animateEntrance && showPinned && !wasVisible) {
                dividerGroup.alpha = 0f
                dividerGroup.animate().alpha(1f).setDuration(160L).start()
            }
            targetPinned.forEachIndexed { idx, match ->
                val slotFrame = FrameLayout(appContext).apply {
                    val size = dp(48)
                    layoutParams = LinearLayout.LayoutParams(size, size).apply {
                        bottomMargin = if (idx == targetPinned.lastIndex) 0 else dp(6)
                    }
                    clipChildren = false
                    clipToPadding = false
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = dp(OverlayDesignTokens.PINNED_SLOT_RADIUS_DP).toFloat()
                    }
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                }
                val iconBitmap = when (match.rule.id) {
                    "copy" -> if (directStash) stashMaskBitmap else copyMaskBitmap
                    "stash" -> stashMaskBitmap
                    else -> BuiltInRuleIcons.loadPinnedUtilityMask(match.rule.id, glyphSizePx)
                }
                val iconView = ImageView(appContext).apply {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setImageBitmap(iconBitmap)
                    colorFilter = PorterDuffColorFilter(initialPinnedTint, PorterDuff.Mode.SRC_IN)
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                slotFrame.addView(iconView)
                attachSlotPressScale(slotFrame)
                pinnedSlotViews[match.rule.id] = slotFrame
                pinnedIconViews[match.rule.id] = iconView
                val target = DockTarget(match, slotFrame, slotFrame, isPinned = true)
                slotFrame.setOnClickListener(createSlotClickListener(target))
                pinnedLayout.addView(slotFrame)
                pinnedTargets += target
            }
            if (animateEntrance && pinnedTargets.isNotEmpty()) {
                animateSlotViewsEntrance(pinnedTargets.map { it.view }, true)
            }
            if (dockExpanded && dDialog.isShowing && showPinned) {
                dockCard.post {
                    if (!dismissing && dockDialog === dDialog) {
                        startDockPinnedLumaWatches(resetCache = true)
                    }
                }
            }
        }
        rebuildPinnedTargets(pinnedMatches, false, false)

        val slotFramesByRuleId = HashMap<String, FrameLayout>()
        rebuildDockTargets = { targetMatches, animateEntrance ->
            val oldTopById = HashMap<String, Int>(slotFramesByRuleId.size)
            if (animateEntrance) {
                for ((ruleId, sf) in slotFramesByRuleId) {
                    if (sf.parent === iconListLayout && sf.height > 0) {
                        oldTopById[ruleId] = sf.top
                    }
                }
            }
            val nextIds = targetMatches.map { it.rule.id }.toSet()
            slotFramesByRuleId.entries.removeAll { (id, _) -> id !in nextIds }
            iconListLayout.removeAllViews()
            dockTargets.clear()
            val newlyBuilt = ArrayList<View>(targetMatches.size)
            val surviving = ArrayList<Pair<String, FrameLayout>>(targetMatches.size)
            targetMatches.forEachIndexed { idx, match ->
                val desiredBottom = if (idx == targetMatches.lastIndex) 0 else dp(8)
                val reused = slotFramesByRuleId[match.rule.id]
                val slotFrame = if (reused != null) {
                    (reused.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                        lp.bottomMargin = desiredBottom
                        reused.layoutParams = lp
                    } ?: run {
                        reused.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                            bottomMargin = desiredBottom
                        }
                    }
                    surviving += (match.rule.id to reused)
                    reused
                } else {
                    val created = FrameLayout(appContext).apply {
                        val size = dp(48)
                        layoutParams = LinearLayout.LayoutParams(size, size).apply {
                            bottomMargin = desiredBottom
                        }
                        clipChildren = false
                        clipToPadding = false
                        background = GradientDrawable().apply {
                            setColor(Color.TRANSPARENT)
                            cornerRadius = dp(OverlayDesignTokens.DOCK_SLOT_RADIUS_DP).toFloat()
                        }
                        setPadding(dp(1), dp(1), dp(1), dp(1))
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(v: View, outline: Outline) {
                                val pad = dp(1)
                                val w = v.width - pad * 2
                                val h = v.height - pad * 2
                                if (w > 0 && h > 0) {
                                    val r = w * (12f / 46f)
                                    outline.setRoundRect(pad, pad, v.width - pad, v.height - pad, r)
                                    outline.alpha = 0.85f
                                }
                            }
                        }
                        outlineAmbientShadowColor = Color.parseColor(if (isDark) "#29000000" else "#16000000")
                        outlineSpotShadowColor = Color.parseColor(if (isDark) "#4D000000" else "#26000000")
                    }
                    val iconView = ImageView(appContext).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setImageBitmap(loadCachedRuleIconBitmap(match.rule))
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    }
                    created.addView(iconView)
                    attachSlotPressScale(created)
                    slotFramesByRuleId[match.rule.id] = created
                    newlyBuilt += created
                    created
                }

                val target = DockTarget(match, slotFrame, slotFrame, isPinned = false)
                slotFrame.setOnClickListener(createSlotClickListener(target))
                iconListLayout.addView(slotFrame)
                dockTargets += target
            }
            dockTargets += pinnedTargets
            if (animateEntrance) {
                if (surviving.isNotEmpty() && oldTopById.isNotEmpty()) {
                    val vto = iconListLayout.viewTreeObserver
                    if (vto.isAlive) {
                        vto.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                            override fun onPreDraw(): Boolean {
                                if (iconListLayout.viewTreeObserver.isAlive) {
                                    iconListLayout.viewTreeObserver.removeOnPreDrawListener(this)
                                }
                                val flipInterp = OverlayDesignTokens.spatialStandardSpring()
                                for ((id, sf) in surviving) {
                                    val oldTop = oldTopById[id] ?: continue
                                    val dy = oldTop - sf.top
                                    if (abs(dy) > 1) {
                                        sf.translationY += dy.toFloat()
                                        sf.animate()
                                            .setStartDelay(0L)
                                            .translationY(0f)
                                            .setDuration(OverlayDesignTokens.REFLOW_MS)
                                            .setInterpolator(flipInterp)
                                            .start()
                                    }
                                }
                                return true
                            }
                        })
                    }
                }
                if (newlyBuilt.isNotEmpty()) {
                    animateSlotViewsEntrance(newlyBuilt, true)
                }
            }
            if (dDialog.isShowing) {
                dDialog.window?.decorView?.post {
                    dDialog.window?.decorView?.invalidateOutline()
                }
            }
        }
        currentDockRuleIds = matches.map { it.rule.id }
        rebuildDockTargets(matches, false)

        val directBigBangMode = openBigBangDirectly && payload.isTextLike && payload.text.isNotBlank()
        val dockEnterStartX = -dp(16)
        val dockInitialX = if (directBigBangMode) dp(11) else dockEnterStartX
        val prepareSlotViewsForEntrance: (List<View>) -> Unit = { views ->
            views.forEach { slotView ->
                val animTarget = (slotView as? ViewGroup)?.getChildAt(0) ?: slotView
                animTarget.animate().cancel()
                cancelViewSprings(animTarget)
                animTarget.alpha = 1f
                animTarget.scaleX = 0.96f
                animTarget.scaleY = 0.96f
                animTarget.translationY = dp(5).toFloat()
            }
        }

        dDialog.setContentView(
            dockCard,
            ViewGroup.LayoutParams(dockWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        dDialog.window?.let { win ->
            win.setTitle("HyperHaloDock")
            HyperMaterialHelper.applyWindowGlassBlur(appContext, win, dp(OverlayDesignTokens.PANEL_RADIUS_DP).toFloat(), isDark)
            win.setLayout(dockWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                title = "HyperHaloDock"
                width = dockWidth
                height = WindowManager.LayoutParams.WRAP_CONTENT
                gravity = (if (side == PortalSide.LEFT) Gravity.START else Gravity.END) or Gravity.CENTER_VERTICAL
                x = dockInitialX
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        dockDialog = dDialog

        val requestTapCaptureAt: (Float, Float, String, Boolean) -> Boolean = { rawX, rawY, overridePkg, allowInsideCard ->
            var dispatched = false
            if (!dismissing && bigBangController == null && collectedItems.size < TransferStationStore.MAX_ITEMS && rawX >= 0f && rawY >= 0f) {
                val nowMs = SystemClock.uptimeMillis()
                val sameSpot = lastTapCaptureMs > 0L && (nowMs - lastTapCaptureMs) < 160L &&
                    hypot(rawX - lastTapCaptureX, rawY - lastTapCaptureY) < dp(24)
                val dockLoc = IntArray(2)
                val inDock = dockExpanded && dDialog.isShowing && dockCard.width > 0 && run {
                    dockCard.getLocationOnScreen(dockLoc)
                    rawX in dockLoc[0].toFloat()..(dockLoc[0] + dockCard.width).toFloat() &&
                        rawY in dockLoc[1].toFloat()..(dockLoc[1] + dockCard.height).toFloat()
                }
                val cardWin = pDialog.window
                val cardX = cardWin?.attributes?.x ?: -10000
                val cardY = cardWin?.attributes?.y ?: -10000
                val visX = cardX + activeDragInsetX
                val visY = cardY + activeDragInsetY
                val visW = if (activeVisibleCardW > 0) activeVisibleCardW else activeDragCardW
                val visH = if (activeVisibleCardH > 0) activeVisibleCardH else activeDragCardH
                val inCard = !allowInsideCard && pDialog.isShowing && visW > 0 &&
                    rawX in visX.toFloat()..(visX + visW).toFloat() &&
                    rawY in visY.toFloat()..(visY + visH).toFloat()
                if (!sameSpot && !inDock && !inCard) {
                    val targetPkg = overridePkg.ifBlank { resolveActiveCaptureTargetPackage(activePayload.sourcePackage) }
                    if (targetPkg.isNotBlank()) {
                        lastTapCaptureMs = nowMs
                        lastTapCaptureX = rawX
                        lastTapCaptureY = rawY
                        val sentViaBinder = sendHostCommand(
                            targetPkg,
                            ContentCaptureHook.MSG_HOST_TAP_CAPTURE,
                            rawX.roundToInt(),
                            rawY.roundToInt()
                        )
                        dispatched = sentViaBinder
                        if (!sentViaBinder) {
                            pingHostMessengerIfNeeded(targetPkg)
                            if (targetPkg !in unscopedTapHintShownPkgs) {
                                pendingUnscopedTapHintRunnable?.let { mainHandler.removeCallbacks(it) }
                                val hintPkg = targetPkg
                                val hintRunnable = Runnable {
                                    pendingUnscopedTapHintRunnable = null
                                    if (!dismissing &&
                                        PortalBridgeProvider.getHostMessenger(hintPkg) == null &&
                                        unscopedTapHintShownPkgs.add(hintPkg)
                                    ) {
                                        SystemToastHelper.show(
                                            appContext,
                                            "未连接应用内抓图，请在 LSPosed 作用域勾选当前应用以开启多抓",
                                            Toast.LENGTH_SHORT
                                        )
                                    }
                                }
                                pendingUnscopedTapHintRunnable = hintRunnable
                                mainHandler.postDelayed(hintRunnable, 280L)
                            }
                        }
                    }
                }
            }
            dispatched
        }

        val spawnTargetHaloFlash: (PortalPayload, Long) -> Unit = { incoming, durationMs ->
            if (!dismissing && dragDialog === pDialog && backdrop.isAttachedToWindow && !OverlayDesignTokens.isReducedMotion()) {
                val hasRawRect = incoming.contentLeft >= 0 && incoming.contentTop >= 0 &&
                    incoming.contentRight > incoming.contentLeft && incoming.contentBottom > incoming.contentTop
                val rawW = if (hasRawRect) incoming.contentRight - incoming.contentLeft else 0
                val rawH = if (hasRawRect) incoming.contentBottom - incoming.contentTop else 0
                val isFullScreenContainer = isOversizedContainerRect(rawW, rawH, screenW, screenH, dp(2))
                val (rect, haloCornerRadius) = if (
                    hasRawRect &&
                    !isFullScreenContainer &&
                    rawW >= dp(24) &&
                    rawH >= dp(20)
                ) {
                    val left = incoming.contentLeft.coerceIn(dp(2), (screenW - dp(26)).coerceAtLeast(dp(2)))
                    val top = incoming.contentTop.coerceIn(dp(24), (screenH - dp(26)).coerceAtLeast(dp(24)))
                    val right = incoming.contentRight.coerceIn(left + dp(24), (screenW - dp(2)).coerceAtLeast(left + dp(24)))
                    val bottom = incoming.contentBottom.coerceIn(top + dp(20), (screenH - dp(24)).coerceAtLeast(top + dp(20)))
                    val r = Rect(left, top, right, bottom)
                    val radius = minOf(dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat(), minOf(r.width(), r.height()) / 2f)
                    r to radius
                } else {
                    val orbSize = dp(72)
                    val cx = (if (incoming.touchX >= 0f) incoming.touchX else screenW * 0.5f).roundToInt()
                    val cy = (if (incoming.touchY >= 0f) incoming.touchY else screenH * 0.5f).roundToInt()
                    val left = (cx - orbSize / 2).coerceIn(dp(6), (screenW - dp(6) - orbSize).coerceAtLeast(dp(6)))
                    val top = (cy - orbSize / 2).coerceIn(dp(24), (screenH - dp(24) - orbSize).coerceAtLeast(dp(24)))
                    Rect(left, top, left + orbSize, top + orbSize) to dp(36).toFloat()
                }
                val haloPad = dp(18)
                val glow = GlowHaloView(appContext).apply {
                    cornerRadiusPx = haloCornerRadius
                    haloInsetPx = dp(16).toFloat()
                    progress = 0.25f
                    sweepAngle = 0f
                    whiteCoreBoost = 0f
                    innerFillGlowAlpha = 0f
                    alpha = 1f
                    translationX = (rect.left - haloPad).toFloat()
                    translationY = (rect.top - haloPad).toFloat()
                    elevation = dp(7).toFloat()
                }
                backdrop.addView(
                    glow,
                    FrameLayout.LayoutParams(
                        rect.width() + haloPad * 2,
                        rect.height() + haloPad * 2,
                        Gravity.TOP or Gravity.START
                    )
                )
                flyingCollectViews.add(glow)
                val haloAnim = buildTargetHaloFlashAnimator(glow, durationMs) {
                    flyingCollectViews.remove(glow)
                    runCatching { backdrop.removeView(glow) }
                }
                activeAnimators.add(haloAnim)
                haloAnim.start()
            }
        }
        val spawnCollectHaloFlash: (PortalPayload) -> Unit = { incoming ->
            spawnTargetHaloFlash(incoming, OverlayDesignTokens.CAPTURE_HALO_FLASH_MS)
        }

        val resolveCaptureSrcRect: (PortalPayload, Boolean) -> Rect = { incoming, isImageChip ->
            val hasRawRect = incoming.contentLeft >= 0 && incoming.contentTop >= 0 &&
                incoming.contentRight > incoming.contentLeft && incoming.contentBottom > incoming.contentTop
            val rawW = if (hasRawRect) incoming.contentRight - incoming.contentLeft else 0
            val rawH = if (hasRawRect) incoming.contentBottom - incoming.contentTop else 0
            val isFullScreenContainer = isOversizedContainerRect(rawW, rawH, screenW, screenH, dp(2))
            if (hasRawRect && !isFullScreenContainer && rawW >= dp(24) && rawH >= dp(20)) {
                val left = incoming.contentLeft.coerceIn(dp(2), (screenW - dp(26)).coerceAtLeast(dp(2)))
                val top = incoming.contentTop.coerceIn(dp(24), (screenH - dp(26)).coerceAtLeast(dp(24)))
                val right = incoming.contentRight.coerceIn(left + dp(24), (screenW - dp(2)).coerceAtLeast(left + dp(24)))
                val bottom = incoming.contentBottom.coerceIn(top + dp(20), (screenH - dp(24)).coerceAtLeast(top + dp(20)))
                Rect(left, top, right, bottom)
            } else {
                val fallbackW = dp(if (isImageChip) 116 else 136)
                val fallbackH = dp(if (isImageChip) 92 else 64)
                val sx = (if (incoming.touchX >= 0f) incoming.touchX else screenW * 0.5f).roundToInt()
                val sy = (if (incoming.touchY >= 0f) incoming.touchY else screenH * 0.5f).roundToInt()
                val left = (sx - fallbackW / 2).coerceIn(dp(4), (screenW - dp(4) - fallbackW).coerceAtLeast(dp(4)))
                val top = (sy - fallbackH / 2).coerceIn(dp(24), (screenH - dp(24) - fallbackH).coerceAtLeast(dp(24)))
                Rect(left, top, left + fallbackW, top + fallbackH)
            }
        }

        val spawnCaptureMorph: (PortalPayload, Int, Int, Int, Int, Boolean, android.graphics.Bitmap?, (CaptureMorphMode) -> Unit, ((() -> Unit)?) -> Unit) -> Unit =
            { incoming, destCX, destCY, destW, destH, isInitialLift, preloadedBitmap, onContact, onCancelRegister ->
                val isImageChip = SecondaryActions.isImagePayload(incoming) && !incoming.imagePath.isNullOrBlank()
                val rawSrcRect = resolveCaptureSrcRect(incoming, isImageChip)
                val srcRect = if (isInitialLift) {
                    val maxInitW = (screenW * 0.90f).roundToInt().coerceAtLeast(destW)
                    val maxInitH = (screenH * 0.76f).roundToInt().coerceAtLeast(destH)
                    if (rawSrcRect.width() > maxInitW || rawSrcRect.height() > maxInitH) {
                        val cw = rawSrcRect.width().coerceAtMost(maxInitW)
                        val ch = rawSrcRect.height().coerceAtMost(maxInitH)
                        val cx = if (incoming.touchX >= 0f) {
                            incoming.touchX.roundToInt().coerceIn(rawSrcRect.left, rawSrcRect.right)
                        } else {
                            rawSrcRect.centerX()
                        }
                        val cy = if (incoming.touchY >= 0f) {
                            incoming.touchY.roundToInt().coerceIn(rawSrcRect.top, rawSrcRect.bottom)
                        } else {
                            rawSrcRect.centerY()
                        }
                        val l = (cx - cw / 2).coerceIn(rawSrcRect.left, (rawSrcRect.right - cw).coerceAtLeast(rawSrcRect.left))
                        val t = (cy - ch / 2).coerceIn(rawSrcRect.top, (rawSrcRect.bottom - ch).coerceAtLeast(rawSrcRect.top))
                        Rect(l, t, l + cw, t + ch)
                    } else {
                        rawSrcRect
                    }
                } else {
                    val maxStartW = maxOf((destW * 2.4f).roundToInt(), dp(160))
                    val maxStartH = maxOf((destH * 2.4f).roundToInt(), dp(140))
                    val clampedW = rawSrcRect.width().coerceIn(dp(24), maxStartW)
                    val clampedH = rawSrcRect.height().coerceIn(dp(20), maxStartH)
                    val anchorCX = if (incoming.touchX >= 0f) {
                        incoming.touchX.roundToInt().coerceIn(rawSrcRect.left, rawSrcRect.right)
                    } else {
                        rawSrcRect.centerX()
                    }
                    val anchorCY = if (incoming.touchY >= 0f) {
                        incoming.touchY.roundToInt().coerceIn(rawSrcRect.top, rawSrcRect.bottom)
                    } else {
                        rawSrcRect.centerY()
                    }
                    val clampedLeft = (anchorCX - clampedW / 2)
                        .coerceIn(rawSrcRect.left, (rawSrcRect.right - clampedW).coerceAtLeast(rawSrcRect.left))
                    val clampedTop = (anchorCY - clampedH / 2)
                        .coerceIn(rawSrcRect.top, (rawSrcRect.bottom - clampedH).coerceAtLeast(rawSrcRect.top))
                    Rect(clampedLeft, clampedTop, clampedLeft + clampedW, clampedTop + clampedH)
                }
                val srcW = srcRect.width().coerceAtLeast(dp(24))
                val srcH = srcRect.height().coerceAtLeast(dp(20))
                val morphMode = classifyCaptureMorphMode(
                    srcLeft = srcRect.left,
                    srcTop = srcRect.top,
                    srcRight = srcRect.right,
                    srcBottom = srcRect.bottom,
                    destCX = destCX,
                    destCY = destCY,
                    destW = destW,
                    destH = destH
                )
                var contactFired = false
                val fireContactOnce = {
                    if (!contactFired) {
                        contactFired = true
                        onContact(morphMode)
                    }
                }
                if (OverlayDesignTokens.isReducedMotion() || morphMode == CaptureMorphMode.ABSORB_IN_PLACE) {
                    onCancelRegister(null)
                    fireContactOnce()
                } else {
                    val launchMorph: (android.graphics.Bitmap?, Boolean) -> Unit = { bmp, ownsImg ->
                        if (!dismissing && dragDialog === pDialog && backdrop.isAttachedToWindow) {
                            val textSnap = if (!isImageChip) {
                                CaptureMorphView.renderTextPreviewBitmap(
                                    context = appContext,
                                    text = incoming.text,
                                    widthPx = destW,
                                    heightPx = destH,
                                    isDark = isDark
                                )
                            } else {
                                null
                            }
                            val morphView = CaptureMorphView(
                                context = appContext,
                                isDark = isDark,
                                imageBitmap = if (isImageChip) bmp else null,
                                textSnapshot = textSnap,
                                ownsImageBitmap = ownsImg && isImageChip,
                                ownsTextSnapshot = textSnap != null
                            ).apply {
                                elevation = dp(8).toFloat()
                            }
                            val srcRadius = minOf(dp(12).toFloat(), minOf(srcW, srcH) * 0.22f)
                            val destRadius = dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat()
                            morphView.updateFrame(
                                left = srcRect.left.toFloat(),
                                top = srcRect.top.toFloat(),
                                right = srcRect.right.toFloat(),
                                bottom = srcRect.bottom.toFloat(),
                                cornerRadiusPx = srcRadius,
                                surfaceAlpha = 0f,
                                rimAlpha = 0.15f,
                                contentAlpha = 0.35f
                            )
                            backdrop.addView(
                                morphView,
                                FrameLayout.LayoutParams(
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                    Gravity.TOP or Gravity.START
                                )
                            )
                            flyingCollectViews.add(morphView)

                            val interpX = if (morphMode == CaptureMorphMode.FLY_TO_STACK) {
                                OverlayDesignTokens.hyperLauncherRectSpringX()
                            } else {
                                OverlayDesignTokens.hyperLauncherScaleSpring()
                            }
                            val interpY = if (morphMode == CaptureMorphMode.FLY_TO_STACK) {
                                OverlayDesignTokens.hyperLauncherRectSpringY()
                            } else {
                                OverlayDesignTokens.hyperLauncherScaleSpring()
                            }
                            val interpS = OverlayDesignTokens.hyperLauncherScaleSpring()
                            val morphDuration = when {
                                morphMode == CaptureMorphMode.SHRINK_INTO_FINGER -> OverlayDesignTokens.CAPTURE_MORPH_SHRINK_MS
                                else -> OverlayDesignTokens.CAPTURE_MORPH_FLY_MS
                            }
                            val contactFraction = if (isInitialLift) 0.78f else 0.85f
                            var cleanedUp = false
                            val cleanupMorph = {
                                if (!cleanedUp) {
                                    cleanedUp = true
                                    onCancelRegister(null)
                                    morphView.release()
                                    flyingCollectViews.remove(morphView)
                                    runCatching { backdrop.removeView(morphView) }
                                }
                            }
                            val effectsEnter = OverlayDesignTokens.effectsEnterInterpolator()
                            val morphAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                                duration = morphDuration
                                interpolator = android.view.animation.LinearInterpolator()
                                addUpdateListener { anim ->
                                    val raw = anim.animatedFraction
                                    val frame = evaluateHyperLauncherMorphFrame(
                                        srcLeft = srcRect.left.toFloat(),
                                        srcTop = srcRect.top.toFloat(),
                                        srcRight = srcRect.right.toFloat(),
                                        srcBottom = srcRect.bottom.toFloat(),
                                        destCX = destCX.toFloat(),
                                        destCY = destCY.toFloat(),
                                        destW = destW.toFloat(),
                                        destH = destH.toFloat(),
                                        srcRadius = srcRadius,
                                        destRadius = destRadius,
                                        tx = interpX.getInterpolation(raw),
                                        ty = interpY.getInterpolation(raw),
                                        ts = interpS.getInterpolation(raw)
                                    )
                                    val surfaceAlpha = if (isInitialLift) {
                                        when {
                                            raw < 0.08f -> 0.88f + 0.12f * (raw / 0.08f)
                                            raw <= contactFraction -> 1f
                                            else -> 1f - (raw - contactFraction) / (1f - contactFraction)
                                        }
                                    } else {
                                        when {
                                            raw < 0.14f -> effectsEnter.getInterpolation(raw / 0.14f)
                                            raw <= contactFraction -> 1f
                                            else -> 1f - (raw - contactFraction) / (1f - contactFraction)
                                        }
                                    }.coerceIn(0f, 1f)
                                    val rimAlpha = (0.15f + 0.85f * effectsEnter.getInterpolation((raw / 0.35f).coerceIn(0f, 1f))).coerceIn(0f, 1f)
                                    val contentAlpha = (0.35f + 0.65f * effectsEnter.getInterpolation(((raw - 0.15f) / 0.45f).coerceIn(0f, 1f))).coerceIn(0f, 1f)
                                    morphView.updateFrame(
                                        left = frame.left,
                                        top = frame.top,
                                        right = frame.right,
                                        bottom = frame.bottom,
                                        cornerRadiusPx = frame.cornerRadius,
                                        surfaceAlpha = surfaceAlpha,
                                        rimAlpha = rimAlpha,
                                        contentAlpha = contentAlpha
                                    )
                                    if (raw >= contactFraction && !dismissing) {
                                        fireContactOnce()
                                    }
                                }
                                addListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        activeAnimators.remove(animation)
                                        cleanupMorph()
                                        if (!dismissing) fireContactOnce()
                                    }

                                    override fun onAnimationCancel(animation: Animator) {
                                        activeAnimators.remove(animation)
                                        cleanupMorph()
                                        if (!dismissing) fireContactOnce()
                                    }
                                })
                            }
                            onCancelRegister {
                                if (morphAnim.isRunning || morphAnim.isStarted) {
                                    morphAnim.cancel()
                                } else {
                                    activeAnimators.remove(morphAnim)
                                    cleanupMorph()
                                    if (!dismissing) fireContactOnce()
                                }
                            }
                            activeAnimators.add(morphAnim)
                            morphAnim.start()
                        } else {
                            if (ownsImg && bmp != null && !bmp.isRecycled) {
                                runCatching { bmp.recycle() }
                            }
                            onCancelRegister(null)
                            if (!dismissing) fireContactOnce()
                        }
                    }
                    if (isImageChip) {
                        if (preloadedBitmap != null && !preloadedBitmap.isRecycled) {
                            launchMorph(preloadedBitmap, false)
                        } else {
                            val imgPath = incoming.imagePath!!
                            val sessionTok = overlaySessionToken
                            var asyncCancelled = false
                            onCancelRegister {
                                asyncCancelled = true
                                onCancelRegister(null)
                                if (!dismissing) fireContactOnce()
                            }
                            controllerScope.launch {
                                val bmp = withContext(Dispatchers.IO) {
                                    runCatching { decodeThumbnail(imgPath, maxOf(destW, dp(160))) }.getOrNull()
                                }
                                if (asyncCancelled) {
                                    if (bmp != null && !bmp.isRecycled) {
                                        runCatching { bmp.recycle() }
                                    }
                                } else if (overlaySessionToken == sessionTok) {
                                    launchMorph(bmp, bmp != null)
                                } else {
                                    if (bmp != null && !bmp.isRecycled) {
                                        runCatching { bmp.recycle() }
                                    }
                                    onCancelRegister(null)
                                    if (!dismissing) fireContactOnce()
                                }
                            }
                        }
                    } else {
                        launchMorph(null, false)
                    }
                }
            }

        var cancelInitialMorph: (() -> Unit)? = null
        var continuousDragging = false
        var revealedBackStackCount = 0
        var lastBackStackFanInUptimeMs = 0L
        var lastPrimaryPointerX = payload.touchX
        var lastPrimaryPointerY = payload.touchY
        var secondarySwipeRouter: SecondarySwipeRouter? = null

        val syncDragCardGeometry: () -> Unit = {
            val rw = dragRoot.width.takeIf { it > 0 } ?: activeDragCardW.coerceAtLeast(dp(108))
            val rh = dragRoot.height.takeIf { it > 0 } ?: activeDragCardH.coerceAtLeast(dp(64))
            val vw = if (lifted.isWindowGlass) rw else dragCard.width.takeIf { it > 0 } ?: rw
            val vh = if (lifted.isWindowGlass) rh else dragCard.height.takeIf { it > 0 } ?: rh
            val insetX = if (lifted.isWindowGlass) 0 else dragCard.left.takeIf { it > 0 } ?: dragRoot.paddingLeft
            val insetY = if (lifted.isWindowGlass) 0 else dragCard.top.takeIf { it > 0 } ?: dragRoot.paddingTop
            activeDragCardW = rw
            activeDragCardH = rh
            activeVisibleCardW = vw
            activeVisibleCardH = vh
            activeDragInsetX = insetX
            activeDragInsetY = insetY
        }

        val currentCardRestScale: () -> Float = {
            val hovering = dragController.hasActiveTarget()
            when {
                lifted.isWindowGlass -> if (hovering) 0.88f else 1f
                hovering -> 0.78f
                continuousDragging -> 1.05f
                else -> 1f
            }
        }

        val effectiveStackDark: () -> Boolean = {
            if (lifted.isWindowGlass) (activeTextUseLight ?: isDark) else isDark
        }

        dragCard.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (dismissing || dragDialog !== pDialog) return@addOnLayoutChangeListener
            val prevVisW = activeVisibleCardW
            val prevVisH = activeVisibleCardH
            syncDragCardGeometry()
            if (revealedBackStackCount > 1 &&
                collectedItems.size > 1 &&
                activeVisibleCardW > 0 &&
                activeVisibleCardH > 0 &&
                (activeVisibleCardW != prevVisW || activeVisibleCardH != prevVisH)
            ) {
                val rx = pDialog.window?.attributes?.x ?: 0
                val ry = pDialog.window?.attributes?.y ?: 0
                val withinFanIn = (SystemClock.uptimeMillis() - lastBackStackFanInUptimeMs) < (OverlayDesignTokens.STACK_FAN_IN_MS + 90L)
                val smallDelta = abs(activeVisibleCardW - prevVisW) <= dp(2) && abs(activeVisibleCardH - prevVisH) <= dp(2)
                if (withinFanIn || smallDelta) {
                    transferStationController.updateMultiCollectBackStackPosition(
                        rx + activeDragInsetX,
                        ry + activeDragInsetY,
                        activeVisibleCardW,
                        activeVisibleCardH
                    )
                } else {
                    transferStationController.showMultiCollectBackStack(
                        backItems = collectedItems.drop(1).take(2),
                        totalItemCount = revealedBackStackCount.coerceAtMost(collectedItems.size),
                        frontCardW = activeVisibleCardW,
                        frontCardH = activeVisibleCardH,
                        frontX = rx + activeDragInsetX,
                        frontY = ry + activeDragInsetY,
                        isDark = effectiveStackDark(),
                        initialScale = currentCardRestScale(),
                        enableCenterCutout = lifted.isWindowGlass,
                        animateFanIn = false
                    )
                }
            }
        }

        activeCollectAppendHandler = { incoming ->
            pendingUnscopedTapHintRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingUnscopedTapHintRunnable = null
            if (!dismissing && bigBangController == null && dragDialog === pDialog) {
                if (collectedItems.size >= TransferStationStore.MAX_ITEMS) {
                    val nowMs = SystemClock.uptimeMillis()
                    performRejectHaptic(dragCard)
                    shakeCardBriefly(if (lifted.isWindowGlass) dragRoot else dragCard)
                    if (nowMs - lastMaxCollectToastUptimeMs >= 1500L) {
                        lastMaxCollectToastUptimeMs = nowMs
                        SystemToastHelper.show(appContext, "已达到单次收集上限（${TransferStationStore.MAX_ITEMS}条）")
                    }
                } else {
                    val incomingImgPath = if (SecondaryActions.isImagePayload(incoming)) {
                        incoming.imagePath?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                    val isIncomingImage = incomingImgPath != null
                    val trimmedText = incoming.text.trim()

                    val upgradeExistingItem: (Int) -> Unit = { dupIndex ->
                        val existingItem = collectedItems.getOrNull(dupIndex)
                        if (existingItem != null && incomingImgPath != null) {
                            pinPortalCapturePath(incomingImgPath)
                            if (dupIndex == 0 && existingItem.imagePath == activePayload.imagePath) {
                                upgradeActivePayload(
                                    sourcePkg = incoming.sourcePackage.ifBlank { activePayload.sourcePackage },
                                    touchX = activePortalTouchX,
                                    touchY = activePortalTouchY,
                                    payloadType = incoming.type,
                                    imagePath = incomingImgPath
                                )
                            } else {
                                collectedItems[dupIndex] = existingItem.copy(
                                    text = trimmedText.ifBlank { existingItem.text },
                                    imagePath = incomingImgPath,
                                    mimeType = inferMimeTypeWithoutIo(incoming.type, incomingImgPath),
                                    payloadType = incoming.type
                                )
                            }
                        }
                    }

                    val handleDuplicateImage: (Int) -> Unit = { dupIndex ->
                        val existingItem = collectedItems.getOrNull(dupIndex)
                        if (existingItem != null &&
                            incomingImgPath != null &&
                            existingItem.imagePath != incomingImgPath &&
                            isHigherPriorityMediaUpgrade(existingItem.payloadType, incoming.type)
                        ) {
                            upgradeExistingItem(dupIndex)
                        } else {
                            val nowMs = SystemClock.uptimeMillis()
                            val elapsedSinceShownMs = nowMs - overlayShownAtUptimeMs
                            val sameAnchor = isSameTouchAnchor(
                                activeTouchX = activePortalTouchX,
                                activeTouchY = activePortalTouchY,
                                incomingTouchX = incoming.touchX,
                                incomingTouchY = incoming.touchY,
                                maxDistancePx = dp(48).toFloat()
                            )
                            val showToast = shouldShowDuplicateCollectToast(
                                elapsedSinceShownMs = elapsedSinceShownMs,
                                sameAnchorAsInitialGrab = sameAnchor,
                                collectedCount = collectedItems.size,
                                sinceLastDuplicateToastMs = nowMs - lastDuplicateCollectToastUptimeMs
                            )
                            if (showToast) {
                                lastDuplicateCollectToastUptimeMs = nowMs
                                performRejectHaptic(dragCard)
                                shakeCardBriefly(if (lifted.isWindowGlass) dragRoot else dragCard)
                                SystemToastHelper.show(appContext, "已抓取过该图片")
                            } else {
                                DiagnosticLogger.i(
                                    "PortalOverlay",
                                    "silently ignored duplicate collect dt=${elapsedSinceShownMs}ms sameAnchor=$sameAnchor"
                                )
                            }
                        }
                    }

                    val appendValidatedItem: () -> Unit = {
                        if (!dismissing && bigBangController == null && collectedItems.size < TransferStationStore.MAX_ITEMS && dragDialog === pDialog) {
                            val hadTextBefore = collectedItems.any { it.kind == StashItemKind.TEXT && it.text.isNotBlank() }
                            val newItem = if (incomingImgPath != null) {
                                val path = incomingImgPath
                                pinPortalCapturePath(path)
                                StashItem(
                                    id = nextCollectId++,
                                    kind = StashItemKind.IMAGE,
                                    text = trimmedText,
                                    imagePath = path,
                                    mimeType = inferMimeTypeWithoutIo(incoming.type, path),
                                    payloadType = incoming.type,
                                    sourcePackage = incoming.sourcePackage.ifBlank { activePayload.sourcePackage },
                                    createdAtMs = System.currentTimeMillis()
                                )
                            } else {
                                StashItem(
                                    id = nextCollectId++,
                                    kind = StashItemKind.TEXT,
                                    text = trimmedText,
                                    payloadType = if (incoming.type == PayloadType.LINK) PayloadType.LINK else PayloadType.TEXT,
                                    sourcePackage = incoming.sourcePackage.ifBlank { activePayload.sourcePackage },
                                    createdAtMs = System.currentTimeMillis()
                                )
                            }
                            collectedItems += newItem
                            fadeOutTopHintDialog(80L)

                            val cardWin = pDialog.window
                            val curX = cardWin?.attributes?.x ?: 0
                            val curY = cardWin?.attributes?.y ?: 0
                            val cw = dragRoot.width.takeIf { it > 0 } ?: activeDragCardW.coerceAtLeast(dp(96))
                            val ch = dragRoot.height.takeIf { it > 0 } ?: activeDragCardH.coerceAtLeast(dp(56))
                            val destVisW = activeVisibleCardW.takeIf { it > 0 } ?: cw
                            val destVisH = activeVisibleCardH.takeIf { it > 0 } ?: ch
                            val destCX = curX + activeDragInsetX + destVisW / 2
                            val destCY = curY + activeDragInsetY + destVisH / 2
                            val targetCount = collectedItems.size
                            val backItemsSnapshot = collectedItems.drop(1).take(2)
                            val isFirstTextAddition = !collectTextRightPadApplied && lifted.textView != null

                            if (isFirstTextAddition) {
                                collectTextRightPadApplied = true
                                lifted.textView!!.setPadding(dp(15), dp(11), dp(30), dp(11))
                                lifted.haloView?.requestLayout()
                                lifted.haloView?.invalidate()
                                pDialog.window?.let { win ->
                                    val st = HyperMaterialHelper.resolveScaleTargetView(win)
                                    st.invalidateOutline()
                                    st.resetPivot()
                                    win.decorView.invalidateOutline()
                                }
                            }

                            // Entering multi-capture: tuck expanded sidebar cleanly away unless hovering/near outer edge.
                            if (targetCount >= 2 &&
                                smartHoldMode &&
                                dockExpanded &&
                                !dragController.isHoveringAnyTarget &&
                                activeCapsule?.isShowing != true
                            ) {
                                val probeX = if (lastPrimaryPointerX >= 0f) lastPrimaryPointerX else (curX + cw / 2f)
                                val shouldKeep = SmartHoldSideResolver.resolveNextSide(
                                    currentSide = currentDockSide,
                                    rawX = probeX,
                                    anchorX = probeX,
                                    screenW = screenW,
                                    dragThresholdPx = dp(20).toFloat(),
                                    isMultiCapture = true
                                )
                                if (shouldKeep == null) {
                                    collapseDockRef?.invoke()
                                }
                            }

                            val runStackArrivalFeedbackNow: (CaptureMorphMode) -> Unit = { morphMode ->
                                if (!dismissing && dragDialog === pDialog) {
                                    val isInPlaceAbsorb = morphMode == CaptureMorphMode.ABSORB_IN_PLACE
                                    // Beat 2 haptic: crisp confirmation right as the item merges into the stack!
                                    dragCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                    val liveWin = pDialog.window
                                    val scaleTarget = if (lifted.isWindowGlass) {
                                        liveWin?.let { HyperMaterialHelper.resolveScaleTargetView(it) }
                                    } else {
                                        dragCard
                                    }
                                    val restScale = currentCardRestScale()
                                    val pulse = computeCollectPulseSpec(lifted.isWindowGlass, restScale)
                                    val impactScale = if (isInPlaceAbsorb) restScale * 0.955f else pulse.pulseScale
                                    val impactMs = OverlayDesignTokens.STACK_KICK_OUT_MS
                                    val settleMs = OverlayDesignTokens.STACK_KICK_SETTLE_MS
                                    val settleInterp = OverlayDesignTokens.spatialEmphasisSpring()
                                    // Update & fan/kick the fanned back-stack FIRST so every collected card (2nd, 3rd, 4th...) visibly animates.
                                    pendingBackStackPulseRunnable?.let { mainHandler.removeCallbacks(it) }
                                    pendingBackStackPulseRunnable = null
                                    syncDragCardGeometry()
                                    val rx = pDialog.window?.attributes?.x ?: curX
                                    val ry = pDialog.window?.attributes?.y ?: curY
                                    val nextTotalCount = collectedItems.size.coerceAtLeast(targetCount)
                                    revealedBackStackCount = nextTotalCount
                                    lastBackStackFanInUptimeMs = SystemClock.uptimeMillis()
                                    transferStationController.showMultiCollectBackStack(
                                        backItems = collectedItems.drop(1).take(2).ifEmpty { backItemsSnapshot },
                                        totalItemCount = nextTotalCount,
                                        frontCardW = activeVisibleCardW,
                                        frontCardH = activeVisibleCardH,
                                        frontX = rx + activeDragInsetX,
                                        frontY = ry + activeDragInsetY,
                                        isDark = effectiveStackDark(),
                                        initialScale = restScale,
                                        enableCenterCutout = lifted.isWindowGlass,
                                        animateFanIn = true
                                    )
                                    scaleTarget?.resetPivot()
                                    scaleTarget?.let { cancelViewSprings(it) }
                                    scaleTarget?.animate()?.cancel()
                                    scaleTarget?.animate()
                                        ?.setStartDelay(0L)
                                        ?.scaleX(impactScale)
                                        ?.scaleY(impactScale)
                                        ?.setDuration(impactMs)
                                        ?.setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                                        ?.withEndAction {
                                            val settle = computeCollectPulseSpec(lifted.isWindowGlass, currentCardRestScale())
                                            scaleTarget.resetPivot()
                                            scaleTarget.animate()
                                                .setStartDelay(0L)
                                                .scaleX(settle.settleScale)
                                                .scaleY(settle.settleScale)
                                                .setDuration(settleMs)
                                                .setInterpolator(settleInterp)
                                                .start()
                                        }?.start()
                                    val badgeHost = (if (lifted.isWindowGlass) dragRoot else dragCard) as? FrameLayout
                                    if (badgeHost != null) {
                                        val existingBadge = collectBadgeView
                                        if (existingBadge == null) {
                                            val badge = transferStationController.createGlassCountBadge(
                                                count = collectedItems.size,
                                                isDark = effectiveStackDark(),
                                                onImage = !lifted.isWindowGlass
                                            )
                                            badge.scaleX = 0.78f
                                            badge.scaleY = 0.78f
                                            badge.alpha = 0f
                                            collectBadgeView = badge
                                            activeCollectBadgeView = badge
                                            badgeHost.addView(badge)
                                            badge.animate()
                                                .scaleX(1f)
                                                .scaleY(1f)
                                                .alpha(1f)
                                                .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                                                .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                                                .start()
                                        } else {
                                            existingBadge.text = collectedItems.size.toString()
                                            existingBadge.animate().cancel()
                                            existingBadge.animate()
                                                .scaleX(1.18f)
                                                .scaleY(1.18f)
                                                .translationY(-dp(2).toFloat())
                                                .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                                                .setInterpolator(OverlayDesignTokens.effectsEnterInterpolator())
                                                .withEndAction {
                                                    existingBadge.animate()
                                                        .scaleX(1f)
                                                        .scaleY(1f)
                                                        .translationY(0f)
                                                        .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                                                        .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                                                        .start()
                                                }
                                                .start()
                                        }
                                    }
                                }
                            }
                            val applyStackArrivalFeedback: (CaptureMorphMode) -> Unit = { morphMode ->
                                if (isFirstTextAddition && morphMode == CaptureMorphMode.ABSORB_IN_PLACE && dragCard.isLayoutRequested) {
                                    dragCard.post { runStackArrivalFeedbackNow(morphMode) }
                                } else {
                                    runStackArrivalFeedbackNow(morphMode)
                                }
                            }

                            spawnCollectHaloFlash(incoming)
                            spawnCaptureMorph(
                                incoming,
                                destCX,
                                destCY,
                                destVisW,
                                destVisH,
                                false,
                                null,
                                applyStackArrivalFeedback
                            ) {}

                            val mergedText = TransferStationStore.mergeTexts(collectedItems)
                            if (mergedText.isNotBlank() && mergedText != activePayload.text) {
                                activePayload = activePayload.copy(text = mergedText)
                            }
                            val refreshedMatches = IntentRouter.matchBatch(
                                collectedItems,
                                installedPkgs,
                                onlyInstalled = true,
                                discoveredShareApps = shareSnapshot.apps
                            ).ifEmpty {
                                IntentRouter.matchBatch(
                                    collectedItems,
                                    installedPkgs,
                                    onlyInstalled = false,
                                    discoveredShareApps = shareSnapshot.apps
                                )
                            }
                            val refreshedPinned = if (!hadTextBefore && !isIncomingImage) {
                                IntentRouter.pinnedTextMatches(activePayload)
                            } else {
                                dockTargets.filter { it.isPinned }.map { it.match }
                            }
                            latestMatchesById = (refreshedMatches + refreshedPinned).associateBy { it.rule.id }
                            if (!hadTextBefore && !isIncomingImage) {
                                rebuildPinnedTargets(refreshedPinned, false, false)
                            }
                            val nextRuleIds = refreshedMatches.map { it.rule.id }
                            if (nextRuleIds != currentDockRuleIds) {
                                currentDockRuleIds = nextRuleIds
                                rebuildDockTargets(refreshedMatches, false)
                            }
                            if (shouldDirectStashNow()) {
                                morphCopySlotIcon(true, true)
                            }
                        }
                    }

                    if (incomingImgPath != null) {
                        val incomingPath = incomingImgPath
                        val exactDupIdx = collectedItems.indexOfFirst {
                            it.kind == StashItemKind.IMAGE && it.imagePath == incomingPath
                        }
                        if (exactDupIdx >= 0) {
                            handleDuplicateImage(exactDupIdx)
                        } else {
                            // Snapshot existing image entries and run richness-aware dedup off the main thread
                            // so 120Hz dragging/animation never drops a frame.
                            val existingSnapshots = collectedItems.mapIndexedNotNull { idx, item ->
                                if (item.kind == StashItemKind.IMAGE && !item.imagePath.isNullOrBlank()) {
                                    Triple(idx, item.imagePath, item.payloadType)
                                } else {
                                    null
                                }
                            }
                            if (existingSnapshots.isEmpty()) {
                                appendValidatedItem()
                            } else {
                                val collectSessionTok = overlaySessionToken
                                controllerScope.launch {
                                    val matchResult = withContext(Dispatchers.IO) {
                                        val incomingFile = File(incomingPath)
                                        val incomingFp = if (incomingFile.isFile) {
                                            ImageDeduplicator.computeForFile(incomingFile)
                                        } else {
                                            null
                                        }
                                        if (incomingFp == null || (incomingFp.byteHashHex == null && incomingFp.dHash == null)) {
                                            return@withContext -1 to TransferStationStore.ImageDedupDecision.DISTINCT
                                        }
                                        val incomingBytes = incomingFile.length()
                                        for ((idx, path, existingType) in existingSnapshots) {
                                            val ef = File(path)
                                            if (!ef.isFile) continue
                                            val dec = TransferStationStore.decideImageDedup(
                                                existingType = existingType,
                                                incomingType = incoming.type,
                                                existingFp = ImageDeduplicator.computeForFile(ef),
                                                incomingFp = incomingFp,
                                                existingBytes = ef.length(),
                                                incomingBytes = incomingBytes
                                            )
                                            if (dec != TransferStationStore.ImageDedupDecision.DISTINCT) {
                                                return@withContext idx to dec
                                            }
                                        }
                                        -1 to TransferStationStore.ImageDedupDecision.DISTINCT
                                    }
                                    if (dismissing || overlaySessionToken != collectSessionTok || dragDialog !== pDialog || bigBangController != null) {
                                        return@launch
                                    }
                                    // Re-check exact path in case another item landed while hashing.
                                    val lateExactIdx = collectedItems.indexOfFirst {
                                        it.kind == StashItemKind.IMAGE && it.imagePath == incomingPath
                                    }
                                    if (lateExactIdx >= 0) {
                                        handleDuplicateImage(lateExactIdx)
                                    } else {
                                        val (matchedIdx, decision) = matchResult
                                        when (decision) {
                                            TransferStationStore.ImageDedupDecision.UPGRADE_EXISTING -> {
                                                if (matchedIdx >= 0) {
                                                    upgradeExistingItem(matchedIdx)
                                                } else {
                                                    appendValidatedItem()
                                                }
                                            }
                                            TransferStationStore.ImageDedupDecision.DUPLICATE -> {
                                                if (matchedIdx >= 0) {
                                                    handleDuplicateImage(matchedIdx)
                                                } else {
                                                    appendValidatedItem()
                                                }
                                            }
                                            TransferStationStore.ImageDedupDecision.DISTINCT -> appendValidatedItem()
                                        }
                                    }
                                }
                            }
                        }
                    } else if (trimmedText.isNotBlank() &&
                        collectedItems.none { it.kind == StashItemKind.TEXT && it.text.trim() == trimmedText }
                    ) {
                        appendValidatedItem()
                    }
                }
            }
        }

        var secDownX = -1f
        var secDownY = -1f
        var secDownMs = 0L
        var secSwiping = false
        val secSwipeSlopPx = dp(10).toFloat()
        backdrop.setOnTouchListener { _, ev ->
            if (bigBangController == null && (dragController.isHoldingCard || pointerSessionActive)) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        secDownX = ev.rawX
                        secDownY = ev.rawY
                        lastBackdropTapX = ev.rawX
                        lastBackdropTapY = ev.rawY
                        secDownMs = SystemClock.uptimeMillis()
                        secSwiping = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (secDownX >= 0f) {
                            val dist = hypot(ev.rawX - secDownX, ev.rawY - secDownY)
                            if (!secSwiping && dist > secSwipeSlopPx) {
                                secSwiping = true
                                secondarySwipeRouter?.onStart(secDownX, secDownY)
                                secondarySwipeRouter?.onMove(ev.rawX, ev.rawY)
                            } else if (secSwiping) {
                                secondarySwipeRouter?.onMove(ev.rawX, ev.rawY)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (secSwiping) {
                            secondarySwipeRouter?.onEnd(ev.rawX, ev.rawY)
                        } else {
                            val dt = SystemClock.uptimeMillis() - secDownMs
                            val dist = if (secDownX >= 0f) hypot(ev.rawX - secDownX, ev.rawY - secDownY) else Float.MAX_VALUE
                            if (dt <= 450L && dist <= dp(24)) {
                                requestTapCaptureAt(ev.rawX, ev.rawY, "", false)
                            }
                        }
                        secDownX = -1f
                        secDownY = -1f
                        secSwiping = false
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (secSwiping) {
                            secondarySwipeRouter?.onCancel(ev.rawX, ev.rawY)
                        }
                        secDownX = -1f
                        secDownY = -1f
                        secSwiping = false
                    }
                }
                return@setOnTouchListener true
            }
            if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_UP) {
                lastBackdropTapX = ev.rawX
                lastBackdropTapY = ev.rawY
            }
            false
        }
        backdrop.setOnClickListener {
            if (bigBangController == null && (dragController.isHoldingCard || pointerSessionActive) && lastBackdropTapX >= 0f && lastBackdropTapY >= 0f) {
                requestTapCaptureAt(lastBackdropTapX, lastBackdropTapY, "", false)
            } else {
                animateAndDismiss(dragCard, backdrop)
            }
        }

        // Strict bottom-to-top Z-order: Backdrop (Slot 1) < Dock (Slot 2) < SecondaryCapsule (Slot 2.5) < Back Stack (Slot 3) < Front Card (Slot 4).
        val secondaryCapsule = SecondaryCapsule(appContext, windowManager, isDark) {
            createOverlayDialog(touchable = false, noLimits = true)
        }
        activeCapsule = secondaryCapsule
        if (!smartHoldMode) {
            val entranceViews = dockTargets.map { it.view }
            prepareSlotViewsForEntrance(entranceViews)
            val dockShown = runCatching {
                dDialog.show()
                true
            }.getOrDefault(false)
            if (!dockShown) {
                dismissOverlayImmediate()
                return
            }
            HyperMaterialHelper.runWhenMaterialReady(dDialog) {
                if (dismissing || dockDialog !== dDialog || !dDialog.isShowing) return@runWhenMaterialReady
                animateSlotViewsEntrance(dockTargets.map { it.view }, false)
                animateDialogWindow(
                    dialog = dDialog,
                    fromX = if (directBigBangMode) null else dockEnterStartX,
                    toX = if (directBigBangMode) null else dp(11),
                    fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                    toAlpha = 1f,
                    durationMs = OverlayDesignTokens.DOCK_EXPAND_MS,
                    interpolator = OverlayDesignTokens.spatialSnappySpring()
                ) {
                    if (!dismissing && dockDialog === dDialog) {
                        startDockPinnedLumaWatches(resetCache = true)
                    }
                }
                dockCard.post {
                    if (!dismissing && dockDialog === dDialog) {
                        if (directBigBangMode && bigBangController == null) {
                            val bbTarget = dockTargets.firstOrNull { isBigBangTarget(it) }
                                ?: pinnedMatches.firstOrNull { it.rule.id == "bigbang" }?.let {
                                    DockTarget(it, dockCard, dockCard, isPinned = true)
                                }
                            if (bbTarget != null) {
                                showBigBangWithText(
                                    bbTarget,
                                    payload.text,
                                    payload.anchorCharOffset,
                                    payload.anchorParagraphRatio
                                )
                            }
                        }
                    }
                }
            }
        } else if (!directBigBangMode) {
            dDialog.window?.let { win ->
                val lp = win.attributes
                lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                lp.x = -(dockWidth + dp(80))
                lp.alpha = 0f
                win.attributes = lp
            }
            runCatching { dDialog.show() }
        }

        secondaryCapsule.prepareWindowSlot()
        if (!directBigBangMode) {
            transferStationController.prepareMultiCollectBackStackWindow()
        }

        if (lifted.isWindowGlass) {
            dragCard.alpha = 1f
            dragCard.scaleX = 1f
            dragCard.scaleY = 1f
            pDialog.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) }?.apply {
                scaleX = 0.90f
                scaleY = 0.90f
            }
        } else {
            // Keep dragCard.alpha = 1f permanently so Android never allocates an offscreen layer
            // clipped to frame bounds (chopping GlowHaloView) and scale-spring cancels never freeze alpha.
            dragCard.alpha = 1f
            dragCard.scaleX = 0.88f
            dragCard.scaleY = 0.88f
        }
        if (!directBigBangMode) {
            val cardShown = runCatching {
                pDialog.show()
                true
            }.getOrDefault(false)
            if (!cardShown) {
                dismissOverlayImmediate()
                return
            }
        }

        val syncTopHint = if (payload.isTextLike) {
            evaluateSyncTopHint(payload.text)
        } else {
            null
        }

        // Position lifted item right under user's finger (touchX, touchY) once measured,
        // or calmly centered on contentRect when startPointerSession == false.
        val hasContentRect = payload.contentLeft >= 0 && payload.contentTop >= 0 &&
            payload.contentRight > payload.contentLeft && payload.contentBottom > payload.contentTop
        val defaultX = when {
            !startPointerSession && hasContentRect -> (payload.contentLeft + payload.contentRight) / 2f
            smartHoldMode -> screenW * 0.50f
            side == PortalSide.RIGHT -> screenW * 0.44f
            else -> screenW * 0.56f
        }
        val defaultY = if (!startPointerSession && hasContentRect) {
            (payload.contentTop + payload.contentBottom) / 2f
        } else {
            screenH * 0.46f
        }
        val rawAnchorX = if (payload.touchX >= 0f) payload.touchX else defaultX
        val rawAnchorY = if (payload.touchY >= 0f) payload.touchY else defaultY
        lastPrimaryPointerX = rawAnchorX
        lastPrimaryPointerY = rawAnchorY

        if (!directBigBangMode) {
            dragRoot.post {
                if (dismissing || dragDialog !== pDialog) return@post
            syncDragCardGeometry()
            val w = activeDragCardW
            val h = activeDragCardH
            val minX = if (!smartHoldMode && side == PortalSide.LEFT) dp(87) else dp(20)
            val maxX = if (!smartHoldMode && side == PortalSide.RIGHT) screenW - dp(87) - w else screenW - dp(20) - w
            val safeMaxX = maxX.coerceAtLeast(minX)
            val startX = (rawAnchorX - w / 2f).toInt().coerceIn(minX, safeMaxX)
            val startY = (rawAnchorY - h / 2f).toInt().coerceIn(dp(64), (screenH - dp(80) - h).coerceAtLeast(dp(64)))

            if (!continuousDragging) {
                updateDialogWindowPosition(pDialog, startX, startY)
            }

            // Subtle matched-geometry lift offset from real contentRect center into lifted position.
            val maxLiftShiftPx = dp(24).toFloat()
            val liftShiftX = if (hasContentRect && !continuousDragging) {
                ((payload.contentLeft + payload.contentRight) * 0.5f - (startX + w * 0.5f))
                    .coerceIn(-maxLiftShiftPx, maxLiftShiftPx) * 0.45f
            } else {
                0f
            }
            val liftShiftY = if (hasContentRect && !continuousDragging) {
                ((payload.contentTop + payload.contentBottom) * 0.5f - (startY + h * 0.5f))
                    .coerceIn(-maxLiftShiftPx, maxLiftShiftPx) * 0.45f
            } else {
                0f
            }
            if (!lifted.isWindowGlass && (abs(liftShiftX) > 1f || abs(liftShiftY) > 1f)) {
                dragCard.translationX = liftShiftX
                dragCard.translationY = liftShiftY
            }

            var materialReady = !lifted.isWindowGlass
            var lumaOrTimeoutReady = !(lifted.isWindowGlass && activeDragTextView != null)
            val revealDragCardOnce: () -> Unit = {
                if (materialReady && lumaOrTimeoutReady && !activeDragCardRevealed && !dismissing && dragDialog === pDialog) {
                    activeDragCardRevealed = true
                    pendingCardRevealFallback?.let { mainHandler.removeCallbacks(it) }
                    pendingCardRevealFallback = null
                    val destVisW = activeVisibleCardW.takeIf { it > 0 } ?: w
                    val destVisH = activeVisibleCardH.takeIf { it > 0 } ?: h
                    val destCX = startX + activeDragInsetX + destVisW * 0.5f
                    val destCY = startY + activeDragInsetY + destVisH * 0.5f
                    val isImageInitial = SecondaryActions.isImagePayload(payload) && !payload.imagePath.isNullOrBlank()
                    val canRunInitialMorph = !OverlayDesignTokens.isReducedMotion() &&
                        !continuousDragging &&
                        backdrop.isAttachedToWindow &&
                        hasContentRect
                    val initialMorphMode = if (canRunInitialMorph) {
                        val srcRect = resolveCaptureSrcRect(payload, isImageInitial)
                        classifyCaptureMorphMode(
                            srcLeft = srcRect.left,
                            srcTop = srcRect.top,
                            srcRight = srcRect.right,
                            srcBottom = srcRect.bottom,
                            destCX = destCX.roundToInt(),
                            destCY = destCY.roundToInt(),
                            destW = destVisW,
                            destH = destVisH
                        )
                    } else {
                        CaptureMorphMode.ABSORB_IN_PLACE
                    }
                    if (initialMorphMode == CaptureMorphMode.SHRINK_INTO_FINGER ||
                        initialMorphMode == CaptureMorphMode.FLY_TO_STACK
                    ) {
                        val preloadedBmp = if (isImageInitial) {
                            (activeDragImageView?.drawable as? android.graphics.drawable.BitmapDrawable)
                                ?.bitmap
                                ?.takeIf { !it.isRecycled }
                        } else {
                            null
                        }
                        dragCard.translationX = 0f
                        dragCard.translationY = 0f
                        dragCard.alpha = 1f
                        spawnCaptureMorph(
                            payload,
                            destCX.roundToInt(),
                            destCY.roundToInt(),
                            destVisW,
                            destVisH,
                            true,
                            preloadedBmp,
                            {
                                if (!dismissing && dragDialog === pDialog) {
                                    val restScale = currentCardRestScale()
                                    dragCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                    val revealWin = pDialog.window
                                    if (lifted.isWindowGlass) {
                                        revealWin?.let { win ->
                                            win.decorView.invalidateOutline()
                                            val st = HyperMaterialHelper.resolveScaleTargetView(win)
                                            if (win.decorView !== st) {
                                                win.decorView.scaleX = 1f
                                                win.decorView.scaleY = 1f
                                            }
                                            st.resetPivot()
                                            st.animate().cancel()
                                            st.scaleX = 0.95f * restScale
                                            st.scaleY = 0.95f * restScale
                                            st.animate()
                                                .setStartDelay(0L)
                                                .scaleX(restScale)
                                                .scaleY(restScale)
                                                .setDuration(145L)
                                                .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                                                .start()
                                        }
                                    } else {
                                        dragCard.animate().cancel()
                                        dragCard.alpha = 1f
                                        dragCard.scaleX = 0.95f * restScale
                                        dragCard.scaleY = 0.95f * restScale
                                        dragCard.animate()
                                            .setStartDelay(0L)
                                            .scaleX(restScale)
                                            .scaleY(restScale)
                                            .setDuration(145L)
                                            .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                                            .start()
                                    }
                                    if (continuousDragging) {
                                        revealWin?.let { win ->
                                            val lp = win.attributes
                                            lp.alpha = 1f
                                            if (win.decorView.isAttachedToWindow) {
                                                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                                            } else {
                                                win.attributes = lp
                                            }
                                        }
                                    } else {
                                        animateDialogWindow(
                                            dialog = pDialog,
                                            fromX = null,
                                            toX = null,
                                            fromAlpha = revealWin?.attributes?.alpha ?: 0f,
                                            toAlpha = 1f,
                                            durationMs = 120L,
                                            interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                                        )
                                    }
                                }
                            },
                            { cancelHandle -> cancelInitialMorph = cancelHandle }
                        )
                    } else if (lifted.isWindowGlass) {
                        if (flashTargetBorder) {
                            spawnStandaloneTargetHaloFlash(payload, screenW, screenH)
                        }
                        dragCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        pDialog.window?.let { win ->
                            win.decorView.invalidateOutline()
                            val st = HyperMaterialHelper.resolveScaleTargetView(win)
                            if (win.decorView !== st) {
                                win.decorView.scaleX = 1f
                                win.decorView.scaleY = 1f
                            }
                            st.resetPivot()
                            st.animate()
                                ?.setStartDelay(0L)
                                ?.scaleX(1f)
                                ?.scaleY(1f)
                                ?.setDuration(OverlayDesignTokens.CARD_ENTER_MS)
                                ?.setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                                ?.start()
                        }
                        animateDialogWindow(
                            dialog = pDialog,
                            fromX = null,
                            toX = null,
                            fromAlpha = pDialog.window?.attributes?.alpha ?: HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                            toAlpha = 1f,
                            durationMs = OverlayDesignTokens.CARD_ENTER_MS,
                            interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                        )
                    } else if (OverlayDesignTokens.isReducedMotion()) {
                        dragCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        dragCard.animate().cancel()
                        dragCard.alpha = 1f
                        dragCard.scaleX = currentCardRestScale()
                        dragCard.scaleY = currentCardRestScale()
                        dragCard.translationX = 0f
                        dragCard.translationY = 0f
                        pDialog.window?.let { win ->
                            val lp = win.attributes
                            lp.alpha = 1f
                            if (win.decorView.isAttachedToWindow) {
                                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                            } else {
                                win.attributes = lp
                            }
                        }
                    } else {
                        // Direct in-window lift fallback when contentRect is unavailable.
                        if (flashTargetBorder) {
                            spawnStandaloneTargetHaloFlash(payload, screenW, screenH)
                        }
                        dragCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        val targetScale = currentCardRestScale()
                        dragCard.alpha = 1f
                        dragCard.animate().cancel()
                        dragCard.scaleX = 0.84f * targetScale
                        dragCard.scaleY = 0.84f * targetScale
                        dragCard.animate()
                            .setStartDelay(0L)
                            .scaleX(targetScale)
                            .scaleY(targetScale)
                            .translationX(0f)
                            .translationY(0f)
                            .setDuration(OverlayDesignTokens.CARD_ENTER_MS)
                            .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                            .start()
                        animateDialogWindow(
                            dialog = pDialog,
                            fromX = null,
                            toX = null,
                            fromAlpha = pDialog.window?.attributes?.alpha ?: 0f,
                            toAlpha = 1f,
                            durationMs = OverlayDesignTokens.CARD_ENTER_MS,
                            interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                        )
                    }
                }
            }

            if (lifted.isWindowGlass) {
                HyperMaterialHelper.runWhenMaterialReady(pDialog) {
                    materialReady = true
                    revealDragCardOnce()
                }
            }
            if (lifted.isWindowGlass && activeDragTextView != null) {
                val cacheAgeMs = SystemClock.uptimeMillis() - cachedBackdropUptimeMs
                if (cachedBackdropLuma != null && cacheAgeMs <= 1200L) {
                    updateAdaptiveTextCardColor(startX, startY, w, h, animate = false, force = true)
                }
                startDragCardLumaWatch(startX, startY, w, h, onFirstSample = {
                    lumaOrTimeoutReady = true
                    revealDragCardOnce()
                })
                val fallback = Runnable {
                    lumaOrTimeoutReady = true
                    revealDragCardOnce()
                }
                pendingCardRevealFallback = fallback
                mainHandler.postDelayed(fallback, 55L)
            } else {
                revealDragCardOnce()
            }

            if (syncTopHint != null && !dismissing) {
                val curX = pDialog.window?.attributes?.x ?: startX
                val curY = pDialog.window?.attributes?.y ?: startY
                showTopHintPillAboveCard(syncTopHint, isDark, curX, curY, w, h)
            } else if (!dismissing && payload.isTextLike &&
                CardTopHintResolver.shouldAttemptTranslation(
                    syncWinner = syncTopHint,
                    rawText = payload.text,
                    customCleanRules = PortalPrefs.getUrlCleanRules()
                )
            ) {
                topHintJob?.cancel()
                topHintJob = controllerScope.launch {
                    val translatedHint = evaluateAsyncTranslation(payload.text) ?: return@launch
                    if (!dismissing && dragDialog === pDialog && bigBangController == null) {
                        val curX = pDialog.window?.attributes?.x ?: startX
                        val curY = pDialog.window?.attributes?.y ?: startY
                        val cw = activeDragCardW.takeIf { it > 0 } ?: w
                        val ch = activeDragCardH.takeIf { it > 0 } ?: h
                        showTopHintPillAboveCard(translatedHint, isDark, curX, curY, cw, ch)
                    }
                }
            }
            }
        }

        var dockSwitchGeneration = 0
        var lastCommittedDockSide: PortalSide? = currentDockSide
        val collapseDock: () -> Unit = {
            if (!dismissing && dockExpanded) {
                val switchGen = ++dockSwitchGeneration
                dockExpanded = false
                activeDockExpanded = false
                currentDockSide = null
                dragController.setDockSide(side, expanded = false)
                syncOverlayBackInterceptState()
                val curX = dDialog.window?.attributes?.x ?: dp(11)
                val curAlpha = dDialog.window?.attributes?.alpha ?: 1f
                animateDialogWindow(
                    dialog = dDialog,
                    fromX = curX,
                    toX = -dp(28),
                    fromAlpha = curAlpha,
                    toAlpha = 0f,
                    durationMs = OverlayDesignTokens.DOCK_COLLAPSE_MS,
                    interpolator = OverlayDesignTokens.effectsExitInterpolator()
                ) {
                    if (!dismissing && dockDialog === dDialog && dockSwitchGeneration == switchGen && !dockExpanded) {
                        dDialog.window?.let { win ->
                            val lp = win.attributes
                            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            lp.x = -(dockWidth + dp(80))
                            lp.alpha = 0f
                            if (dDialog.isShowing && win.decorView.isAttachedToWindow) {
                                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                                    .onFailure { win.attributes = lp }
                            } else {
                                win.attributes = lp
                            }
                        }
                    }
                }
            }
        }
        collapseDockRef = collapseDock

        val expandOrSwitchDock: (PortalSide) -> Unit = { newSide ->
            if (!dismissing) {
                val liveAlpha = dDialog.window?.attributes?.alpha ?: 0f
                if (!dockExpanded && dDialog.isShowing && lastCommittedDockSide == newSide && liveAlpha > 0.05f) {
                    // Case 1: Same-side mid-collapse interrupt — reverse seamlessly from live X and alpha.
                    val switchGen = ++dockSwitchGeneration
                    dockExpanded = true
                    activeDockExpanded = true
                    currentDockSide = newSide
                    syncOverlayBackInterceptState()
                    dialogAnimators.remove(dDialog)?.cancel()
                    dDialog.window?.let { win ->
                        val lp = win.attributes
                        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                        if (win.decorView.isAttachedToWindow) {
                            runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                                .onFailure { win.attributes = lp }
                        } else {
                            win.attributes = lp
                        }
                    }
                    dragController.setDockSide(newSide, expanded = true)
                    val liveX = dDialog.window?.attributes?.x ?: dockEnterStartX
                    animateDialogWindow(
                        dialog = dDialog,
                        fromX = liveX,
                        toX = dp(11),
                        fromAlpha = liveAlpha,
                        toAlpha = 1f,
                        durationMs = OverlayDesignTokens.DOCK_EXPAND_MS,
                        interpolator = OverlayDesignTokens.spatialSnappySpring()
                    ) {
                        if (!dismissing && dockDialog === dDialog && dockSwitchGeneration == switchGen) {
                            startDockPinnedLumaWatches(resetCache = true)
                        }
                    }
                } else if (!dockExpanded) {
                    // Case 2: Fresh expand.
                    val switchGen = ++dockSwitchGeneration
                    dockExpanded = true
                    activeDockExpanded = true
                    currentDockSide = newSide
                    lastCommittedDockSide = newSide
                    syncOverlayBackInterceptState()
                    dragCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    dDialog.window?.let { win ->
                        val lp = win.attributes
                        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                        lp.gravity = (if (newSide == PortalSide.LEFT) Gravity.START else Gravity.END) or
                            Gravity.CENTER_VERTICAL
                        lp.x = dockEnterStartX
                        lp.alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
                        if (dDialog.isShowing && win.decorView.isAttachedToWindow) {
                            runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                                .onFailure { win.attributes = lp }
                        } else {
                            win.attributes = lp
                        }
                    }
                    prepareSlotViewsForEntrance(dockTargets.map { it.view })
                    if (!dDialog.isShowing) {
                        runCatching { dDialog.show() }
                    }
                    dragController.setDockSide(newSide, expanded = true)
                    HyperMaterialHelper.runWhenMaterialReady(dDialog) {
                        if (dismissing || dockDialog !== dDialog || !dDialog.isShowing ||
                            dockSwitchGeneration != switchGen || currentDockSide != newSide
                        ) {
                            return@runWhenMaterialReady
                        }
                        animateSlotViewsEntrance(dockTargets.map { it.view }, false)
                        animateDialogWindow(
                            dialog = dDialog,
                            fromX = dockEnterStartX,
                            toX = dp(11),
                            fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                            toAlpha = 1f,
                            durationMs = OverlayDesignTokens.DOCK_EXPAND_MS,
                            interpolator = OverlayDesignTokens.spatialSnappySpring()
                        ) {
                            if (!dismissing && dockDialog === dDialog && dockSwitchGeneration == switchGen) {
                                startDockPinnedLumaWatches(resetCache = true)
                            }
                        }
                    }
                } else if (currentDockSide != newSide) {
                    // Case 3: Left <-> Right side switch.
                    val switchGen = ++dockSwitchGeneration
                    currentDockSide = newSide
                    dragController.setDockSide(newSide, expanded = false)
                    dragCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    val curX = dDialog.window?.attributes?.x ?: dp(11)
                    val curAlpha = dDialog.window?.attributes?.alpha ?: 1f
                    animateDialogWindow(
                        dialog = dDialog,
                        fromX = curX,
                        toX = -dp(24),
                        fromAlpha = curAlpha,
                        toAlpha = 0f,
                        durationMs = OverlayDesignTokens.DOCK_SWITCH_EXIT_MS,
                        interpolator = OverlayDesignTokens.effectsExitInterpolator()
                    ) {
                        if (dismissing || dockDialog !== dDialog || !dDialog.isShowing ||
                            dockSwitchGeneration != switchGen
                        ) {
                            return@animateDialogWindow
                        }
                        val targetSide = currentDockSide ?: PortalSide.RIGHT
                        lastCommittedDockSide = targetSide
                        dDialog.window?.let { win ->
                            val lp = win.attributes
                            lp.gravity = (if (targetSide == PortalSide.LEFT) Gravity.START else Gravity.END) or
                                Gravity.CENTER_VERTICAL
                            lp.x = dockEnterStartX
                            lp.alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
                            runCatching {
                                windowManager?.updateViewLayout(win.decorView, lp)
                            }.onFailure {
                                win.attributes = lp
                            }
                        }
                        dockScroll.scrollTo(0, 0)
                        prepareSlotViewsForEntrance(dockTargets.map { it.view })
                        dragController.setDockSide(targetSide, expanded = true)
                        HyperMaterialHelper.runWhenMaterialReady(dDialog) {
                            if (dismissing || dockDialog !== dDialog || !dDialog.isShowing ||
                                dockSwitchGeneration != switchGen || currentDockSide != targetSide
                            ) {
                                return@runWhenMaterialReady
                            }
                            animateSlotViewsEntrance(dockTargets.map { it.view }, true)
                            animateDialogWindow(
                                dialog = dDialog,
                                fromX = dockEnterStartX,
                                toX = dp(11),
                                fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                                toAlpha = 1f,
                                durationMs = OverlayDesignTokens.DOCK_EXPAND_MS,
                                interpolator = OverlayDesignTokens.spatialSnappySpring()
                            ) {
                                if (!dismissing && dockDialog === dDialog && dockSwitchGeneration == switchGen) {
                                    startDockPinnedLumaWatches(resetCache = true)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Image payloads: decode any QR code in the background for both the direct QR TopHint pill
        // and WeChat's hover secondary QR sub-action.
        var qrText: String? = null
        val qrImagePath = payload.imagePath
        if (!directBigBangMode && !payload.isTextLike && !qrImagePath.isNullOrBlank()) {
            val qrSessionTok = overlaySessionToken
            qrDecodeJob?.cancel()
            qrDecodeJob = controllerScope.launch {
                val decoded = withContext(Dispatchers.Default) { QrCodeDecoder.decodeFile(qrImagePath) }
                if (!dismissing && overlaySessionToken == qrSessionTok && decoded != null) {
                    qrText = decoded
                    dragController.onQrDecoded()
                    if (dragDialog === pDialog && bigBangController == null && collectedItems.size <= 1) {
                        val qrHint = CardTopHintResolver.fromQrCode(decoded, PortalPrefs.getUrlCleanRules())
                        if (qrHint != null) {
                            syncDragCardGeometry()
                            val curX = pDialog.window?.attributes?.x ?: 0
                            val curY = pDialog.window?.attributes?.y ?: 0
                            val cw = activeDragCardW.takeIf { it > 0 } ?: dp(108)
                            val ch = activeDragCardH.takeIf { it > 0 } ?: dp(108)
                            showTopHintPillAboveCard(qrHint, isDark, curX, curY, cw, ch)
                        }
                    }
                }
            }
        }
        val runSubAction: (SubAction, Pair<Int, Int>?) -> Unit = { sub, subDest ->
            if (!dismissing) {
                if (sub.match.rule.schemeTemplate == SecondaryActions.SCHEME_STASH_TRANSFER) {
                    stashActivePayloadToTransferStation(null, null)
                } else {
                    fadeOutTopHintDialog(110L)
                    dismissing = true
                    setPointerSessionActive(false)
                    dragCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    val snapshotCollected = collectedItems.toList()
                    val payloadToRun = if (sub.preservePayloadType) {
                        activePayload
                    } else {
                        activePayload.copy(type = PayloadType.TEXT)
                    }
                    val usageRuleId = if (SecondaryActions.isWeChatRule(sub.match.rule)) "wechat" else sub.match.rule.id
                    val usageIsImage = if (snapshotCollected.size > 1) {
                        snapshotCollected.any { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
                    } else {
                        SecondaryActions.isImagePayload(activePayload)
                    }
                    PortalUsageMemory.recordUsage(appContext, activePayload.sourcePackage, usageIsImage, usageRuleId)
                    sub.copyBeforeLaunch?.let { text ->
                        HyperFreeformLauncher.copyTextReliably(appContext, text)
                        val toast = sub.copyToast?.takeIf { it.isNotBlank() } ?: "内容已复制"
                        SystemToastHelper.show(appContext, toast)
                    }
                    val finishSubLaunch: () -> Unit = {
                        if (sub.preservePayloadType && snapshotCollected.size > 1) {
                            HyperFreeformLauncher.launchStashItems(appContext, sub.match, snapshotCollected)
                        } else {
                            HyperFreeformLauncher.launchMatch(appContext, sub.match, payloadToRun)
                        }
                        dismissOverlayImmediate()
                    }
                    val dragAlpha = pDialog.window?.attributes?.alpha ?: 1f
                    val suctionDur = 140L
                    val suctionInterp = OverlayDesignTokens.effectsSuctionInterpolator()
                    val curCardX = pDialog.window?.attributes?.x ?: 0
                    val curCardY = pDialog.window?.attributes?.y ?: 0
                    val cardW = dragRoot.width.takeIf { it > 0 } ?: activeDragCardW.coerceAtLeast(dp(64))
                    val cardH = dragRoot.height.takeIf { it > 0 } ?: activeDragCardH.coerceAtLeast(dp(48))
                    val destX = subDest?.let { it.first - cardW / 2 }
                    val destY = subDest?.let { it.second - cardH / 2 }
                    if (lifted.isWindowGlass) {
                        pDialog.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) }?.let { st ->
                            cancelViewSprings(st)
                            st.animate().cancel()
                            st.animate()
                                .scaleX(0.58f)
                                .scaleY(0.58f)
                                .setDuration(suctionDur)
                                .setInterpolator(if (subDest != null) suctionInterp else OverlayDesignTokens.effectsExitInterpolator())
                                .start()
                        }
                    } else {
                        cancelViewSprings(dragCard)
                        dragCard.animate().cancel()
                        dragCard.animate()
                            .scaleX(0.24f)
                            .scaleY(0.24f)
                            .rotation(0f)
                            .setDuration(suctionDur)
                            .setInterpolator(if (subDest != null) suctionInterp else OverlayDesignTokens.effectsExitInterpolator())
                            .start()
                    }
                    if (subDest != null) {
                        transferStationController.animateMultiCollectBackStackSuctionTo(
                            subDest.first,
                            subDest.second,
                            suctionDur
                        )
                    } else {
                        transferStationController.animateMultiCollectBackStackExit(
                            targetScale = if (lifted.isWindowGlass) 0.58f else 0.24f,
                            targetAlpha = 0f,
                            durationMs = suctionDur
                        )
                    }
                    backdrop.animate().alpha(0f).setDuration(suctionDur).start()
                    val curDockX = dDialog.window?.attributes?.x ?: dp(11)
                    val curDockAlpha = dDialog.window?.attributes?.alpha ?: 1f
                    animateDialogWindow(
                        dialog = dDialog,
                        fromX = curDockX,
                        toX = -dp(64),
                        fromAlpha = curDockAlpha,
                        toAlpha = 0f,
                        durationMs = suctionDur,
                        interpolator = OverlayDesignTokens.effectsExitInterpolator()
                    )
                    if (destX != null && destY != null) {
                        val suctionAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                            duration = suctionDur
                            interpolator = suctionInterp
                            addUpdateListener { anim ->
                                val f = anim.animatedValue as Float
                                pDialog.window?.let { win ->
                                    val lp = win.attributes
                                    lp.x = (curCardX + (destX - curCardX) * f).roundToInt()
                                    lp.y = (curCardY + (destY - curCardY) * f).roundToInt()
                                    lp.alpha = (dragAlpha * (1f - f)).coerceIn(0f, 1f)
                                    if (pDialog.isShowing && win.decorView.isAttachedToWindow) {
                                        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                                    }
                                }
                            }
                            addListener(object : AnimatorListenerAdapter() {
                                override fun onAnimationEnd(animation: Animator) {
                                    activeAnimators.remove(animation)
                                    finishSubLaunch()
                                }
                            })
                        }
                        activeAnimators.add(suctionAnim)
                        suctionAnim.start()
                    } else {
                        animateDialogWindow(
                            dialog = pDialog,
                            fromX = null,
                            toX = null,
                            fromAlpha = dragAlpha,
                            toAlpha = 0f,
                            durationMs = suctionDur,
                            interpolator = OverlayDesignTokens.effectsExitInterpolator(),
                            onEnd = finishSubLaunch
                        )
                    }
                }
            }
        }

        val effectiveSecondaryPayload: () -> PortalPayload = {
            val bb = bigBangController
            if (bb != null) {
                val bbText = bb.activeDragText.ifBlank { activePayload.text }
                activePayload.copy(
                    type = PayloadType.TEXT,
                    text = bbText,
                    imagePath = null
                )
            } else if (activePayload.hasImage) {
                activePayload
            } else {
                val firstCollectedImg = collectedItems.firstOrNull {
                    it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank()
                }
                if (firstCollectedImg != null) {
                    activePayload.copy(
                        type = firstCollectedImg.payloadType,
                        imagePath = firstCollectedImg.imagePath
                    )
                } else {
                    activePayload
                }
            }
        }

        dragController = DragController(
            dragDialog = pDialog,
            dragContent = dragCard,
            isWindowGlass = lifted.isWindowGlass,
            dockCard = dockCard,
            dockScroll = dockScroll,
            iconListLayout = iconListLayout,
            backdrop = backdrop,
            initialSide = side,
            initialDockExpanded = !smartHoldMode,
            smartHoldMode = smartHoldMode,
            initialAnchorX = rawAnchorX,
            screenWidthPx = screenW,
            isDark = isDark,
            hasPinnedZone = hasPinnedZone,
            dockTargets = dockTargets,
            capsule = secondaryCapsule,
            isMultiCaptureProvider = { collectedItems.size > 1 || barometerMultiCapture },
            onSmartSideChanged = expandOrSwitchDock,
            onSmartSideCollapsed = collapseDock,
            onDropTarget = insertAndExecute,
            supportsDwellFor = { target ->
                !dismissing &&
                    SecondaryActions.supportsDwell(
                        target.match.rule,
                        effectiveSecondaryPayload(),
                        shareSnapshot.activitiesByPackage
                    )
            },
            subActionsFor = { target ->
                if (dismissing) {
                    emptyList()
                } else {
                    val repPayload = effectiveSecondaryPayload()
                    val shareTargets = shareSnapshot.activitiesByPackage[target.match.rule.packageName]
                        ?.let { app ->
                            if (repPayload.hasImage) app.imageActivities else app.textActivities
                        }
                        .orEmpty()
                    SecondaryActions.resolve(
                        parent = target.match,
                        payload = repPayload,
                        qrText = if (bigBangController != null) null else qrText,
                        installedPackages = installedPkgs,
                        shareTargets = shareTargets
                    )
                }
            },
            onSubAction = runSubAction,
            canMorphCopyToStash = { target ->
                val bb = bigBangController
                !dismissing &&
                    isCopyTarget(target) &&
                    if (bb != null) {
                        bb.activeDragText.isNotBlank()
                    } else {
                        collectedItems.isNotEmpty() ||
                            SecondaryActions.isImagePayload(activePayload) ||
                            activePayload.text.isNotBlank()
                    }
            },
            isImmediateCopyStash = { target ->
                !dismissing &&
                    isCopyTarget(target) &&
                    shouldDirectStashNow()
            },
            onCopyStashMorphChanged = morphCopySlotIcon,
            onCopyStashDrop = { target -> stashActivePayloadToTransferStation(target, null) }
        )
        dragMotionTargetCenterProvider = { dragController.activeMagneticTargetCenter() }
        activeAutoScrollStop = { dragController.stopAutoScroll() }
        activeDragCleanup = { dragController.releaseAllVisuals() }
        activeHoldingCardCheck = { pointerSessionActive || dragController.isHoldingCard }
        dragRoot.setOnTouchListener(dragController)

        val portalSwipeRouter = SecondarySwipeRouter(
            dockViewProvider = {
                if (dockExpanded && dDialog.isShowing && dockCard.width > 0) dockCard else null
            },
            dockScrollView = dockScroll,
            isDockOnRight = { (currentDockSide ?: side) == PortalSide.RIGHT },
            density = appContext.resources.displayMetrics.density,
            onDockScrolled = {
                if (dragController.isHoldingCard && lastPrimaryPointerX >= 0f && lastPrimaryPointerY >= 0f) {
                    dragController.updateHover(lastPrimaryPointerX, lastPrimaryPointerY, fromAutoScroll = true)
                }
            },
            forwardToHost = { action, x, y -> forwardSecondaryTouchToHost(action, x, y, activePayload.sourcePackage) },
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            onEdgeBackArmed = {
                dragCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            },
            onEdgeBackTriggered = {
                dragCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                sendBackPressToHost(activePayload.sourcePackage)
            }
        )
        secondarySwipeRouter = portalSwipeRouter
        activeSecondarySwipeRouter = portalSwipeRouter

        // Start global continuous single-finger drag bridge when triggered from a live touch
        if (!directBigBangMode && startPointerSession && (payload.touchX >= 0f || payload.touchY >= 0f || fromLiveCharge)) {
            var continuousStartX = -1f
            var continuousStartY = -1f
            var lastContinuousRawX = rawAnchorX
            var lastContinuousRawY = rawAnchorY
            var continuousMoved = false
            val moveSlop = dp(6).toFloat()

            activePointerCallback = { action, rawX, rawY ->
                if (!dismissing) {
                    when (action) {
                        MotionEvent.ACTION_MOVE -> {
                            lastContinuousRawX = rawX
                            lastContinuousRawY = rawY
                            lastPrimaryPointerX = rawX
                            lastPrimaryPointerY = rawY
                            if (continuousStartX < 0f) {
                                continuousStartX = rawX
                                continuousStartY = rawY
                                dragController.resetSmartAnchor(rawX)
                            }
                            val totalDist = hypot(rawX - continuousStartX, rawY - continuousStartY)
                            if (!continuousMoved && totalDist > moveSlop) {
                                continuousMoved = true
                                continuousDragging = true
                                dragCardActivelyDragging = true
                                cancelInitialMorph?.invoke()
                                cancelInitialMorph = null
                                if (!lifted.isWindowGlass) {
                                    animateViewScaleSpring(
                                        dragCard,
                                        1.05f,
                                        OverlayDesignTokens.SPRING_PHYSICS_SPATIAL_SNAPPY
                                    )
                                    transferStationController.animateMultiCollectBackStackScale(1.05f, 90L)
                                }
                            }
                            if (continuousMoved) {
                                val w = dragRoot.width.coerceAtLeast(dp(108))
                                val h = dragRoot.height.coerceAtLeast(dp(64))
                                scheduleDragFrame(
                                    dialog = pDialog,
                                    targetX = (rawX - w / 2f).roundToInt(),
                                    targetY = (rawY - h / 2f).roundToInt(),
                                    hoverRawX = rawX,
                                    hoverRawY = rawY
                                ) { hx, hy ->
                                    dragController.updateHover(hx, hy)
                                }
                            }
                        }

                        SystemServerHook.MSG_SECONDARY_TAP -> {
                            requestTapCaptureAt(rawX, rawY, "", false)
                        }

                        SystemServerHook.MSG_BAROMETER_COLLECT -> {
                            // Beat 1 haptic already fired instantaneously in SystemServerHook on spike detection;
                            // hold pearl lock shimmer while host extracts, and Beat 2 fires when the card lands.
                            commitBarometerPressFeedback()
                            requestTapCaptureAt(rawX, rawY, "", true)
                        }

                        SystemServerHook.MSG_SECONDARY_SWIPE_START -> {
                            portalSwipeRouter.onStart(rawX, rawY)
                        }

                        SystemServerHook.MSG_SECONDARY_SWIPE_MOVE -> {
                            portalSwipeRouter.onMove(rawX, rawY)
                        }

                        SystemServerHook.MSG_SECONDARY_SWIPE_END -> {
                            portalSwipeRouter.onEnd(rawX, rawY)
                        }

                        SystemServerHook.MSG_SECONDARY_SWIPE_CANCEL -> {
                            portalSwipeRouter.onCancel(rawX, rawY)
                        }

                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            cancelPendingDragFrame()
                            resetDragMotionOffsets()
                            dragController.stopAutoScroll()
                            pointerSessionActive = false
                            pointerSessionPilfered = false
                            activePointerCallback = null
                            updateBackdropTouchable(touchable = true)
                            if (action == MotionEvent.ACTION_UP && continuousMoved) {
                                dragController.updateHover(lastContinuousRawX, lastContinuousRawY, fromAutoScroll = true)
                            }
                            if (action == MotionEvent.ACTION_UP &&
                                keepCardOnStationaryRelease &&
                                !continuousMoved &&
                                !dragController.hasActiveTarget()
                            ) {
                                settleDragCardTilt()
                                if (!lifted.isWindowGlass) {
                                    animateViewScaleSpring(
                                        dragCard,
                                        1f,
                                        OverlayDesignTokens.SPRING_PHYSICS_CRITICALLY_DAMPED
                                    )
                                }
                            } else {
                                if (action == MotionEvent.ACTION_UP &&
                                    !continuousMoved &&
                                    !dragController.hasActiveTarget() &&
                                    activeTopHint != null &&
                                    activeTopHint?.kind != TopHintKind.QUICK_TRANSLATION &&
                                    topHintDialog?.isShowing == true
                                ) {
                                    promoteTopHintToLingering()
                                }
                                dragController.finishDrag(action == MotionEvent.ACTION_UP)
                            }
                        }
                    }
                }
            }
            val targetPkgForSession = resolveActiveCaptureTargetPackage(activePayload.sourcePackage)
            val isLikelyUnscoped = targetPkgForSession.isNotBlank() &&
                PortalBridgeProvider.getHostMessenger(targetPkgForSession) == null
            if (isLikelyUnscoped) {
                pingHostMessengerIfNeeded(targetPkgForSession)
            }
            setPointerSessionActive(
                active = true,
                pilfer = true,
                requireFingerDown = true,
                force = true,
                preferTransferToCard = !suppressDismissPopup && isLikelyUnscoped,
                targetPkg = targetPkgForSession,
                touchX = rawAnchorX,
                touchY = rawAnchorY
            )
            if (!suppressDismissPopup && (fromLiveCharge || payload.touchX >= 0f || payload.touchY >= 0f)) {
                dismissRecentAppPopup(payload.sourcePackage)
                val dismissTok = overlaySessionToken
                val dismissPkg = payload.sourcePackage
                pendingDismissPopupRunnable?.let { mainHandler.removeCallbacks(it) }
                val followUp = Runnable {
                    pendingDismissPopupRunnable = null
                    if (!dismissing && overlaySessionToken == dismissTok) {
                        dismissRecentAppPopup(dismissPkg)
                    }
                }
                pendingDismissPopupRunnable = followUp
                mainHandler.postDelayed(followUp, 140L)
            }
        } else if (!suppressDismissPopup && (fromLiveCharge || payload.touchX >= 0f || payload.touchY >= 0f)) {
            dismissRecentAppPopup(payload.sourcePackage)
        }
    }

    private fun createOverlayDialog(
        touchable: Boolean = true,
        noLimits: Boolean = false
    ): Dialog {
        return Dialog(appContext, android.R.style.Theme_Translucent_NoTitleBar).apply {
            setCancelable(false)
            window?.let { win ->
                win.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_SPLIT_TOUCH
                if (!touchable) {
                    flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                }
                if (noLimits) {
                    flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                }
                win.addFlags(flags)
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                win.attributes = win.attributes.apply {
                    OverlayDesignTokens.configureEdgeToEdgeWindow(this)
                }
            }
        }
    }

    private fun settleDragCardTilt() {
        mainHandler.removeCallbacks(dragTiltSettleRunnable)
        val releaseVel = currentDragTiltVelDegPerSec
        lastDragTiltX = Int.MIN_VALUE
        lastDragTiltTimeNs = 0L
        currentDragTiltDeg = 0f
        currentDragTiltVelDegPerSec = 0f
        val card = activeDragCard ?: return
        if (dragIsWindowGlass) return
        if (abs(card.rotation) > 0.05f) {
            animateViewSpring(
                view = card,
                property = DynamicAnimation.ROTATION,
                target = 0f,
                spec = OverlayDesignTokens.SPRING_PHYSICS_CRITICALLY_DAMPED,
                startVelocity = releaseVel,
                minVisibleChange = DynamicAnimation.MIN_VISIBLE_CHANGE_ROTATION_DEGREES
            )
        }
    }

    private fun updateDialogWindowPosition(dialog: Dialog, x: Int, y: Int) {
        val win = dialog.window ?: return
        val lp = win.attributes
        if (lp.x == x && lp.y == y) return
        val prevX = lp.x
        lp.x = x
        lp.y = y
        runCatching {
            windowManager?.updateViewLayout(win.decorView, lp)
        }.onFailure {
            win.attributes = lp
        }
        if (dialog === dragDialog) {
            val card = activeDragCard
            if (!dragIsWindowGlass && card != null && activeDragCardRevealed && !OverlayDesignTokens.isReducedMotion()) {
                cancelViewSpring(card, DynamicAnimation.ROTATION)
                currentDragTiltDeg = card.rotation
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val dtMs = if (lastDragTiltTimeNs > 0L) {
                    ((nowNs - lastDragTiltTimeNs) / 1_000_000f).coerceIn(4f, 60f)
                } else {
                    16.67f
                }
                lastDragTiltTimeNs = nowNs
                val dx = if (lastDragTiltX != Int.MIN_VALUE) (x - lastDragTiltX).toFloat() else (x - prevX).toFloat()
                lastDragTiltX = x
                if (abs(dx) > 1.5f) {
                    val dxNorm = dx * (16.67f / dtMs)
                    val targetTilt = (dxNorm * 0.24f).coerceIn(-5.5f, 5.5f)
                    val nextTilt = currentDragTiltDeg * 0.62f + targetTilt * 0.38f
                    currentDragTiltVelDegPerSec = ((nextTilt - currentDragTiltDeg) / (dtMs / 1000f)).coerceIn(-180f, 180f)
                    currentDragTiltDeg = nextTilt
                    card.rotation = nextTilt
                    mainHandler.removeCallbacks(dragTiltSettleRunnable)
                    mainHandler.postDelayed(dragTiltSettleRunnable, 55L)
                }
            }
            val visW = activeVisibleCardW.takeIf { it > 0 } ?: activeDragCardW
            val visH = activeVisibleCardH.takeIf { it > 0 } ?: activeDragCardH
            transferStationController.updateMultiCollectBackStackPosition(
                x + activeDragInsetX,
                y + activeDragInsetY,
                visW,
                visH
            )
        }
        if (dialog === dragDialog && activeDragCardW > 0 && activeDragCardH > 0) {
            updateTopHintPillPosition(x, y, activeDragCardW, activeDragCardH)
            if (activeDragTextView != null) {
                startDragCardLumaWatch(x, y, activeDragCardW, activeDragCardH)
                if (!liveCardLumaReceived) {
                    updateAdaptiveTextCardColor(x, y, activeDragCardW, activeDragCardH, animate = true, force = false)
                }
            }
        }
    }

    private fun startDragCardLumaWatch(
        cardX: Int,
        cardY: Int,
        cardW: Int,
        cardH: Int,
        onFirstSample: (() -> Unit)? = null
    ) {
        LiveBackdropLumaClient.watch(
            context = appContext,
            watchId = LiveBackdropLumaClient.WATCH_DRAG_CARD,
            rect = Rect(cardX, cardY, cardX + cardW, cardY + cardH),
            stopWindowTitle = "HyperHaloBackdrop",
            minIntervalMs = 120L
        ) { luma ->
            val tv = activeDragTextView ?: return@watch
            liveCardLumaReceived = true
            val surface = HyperMaterialHelper.resolveSurfaceContrastMetrics(
                appContext,
                activeTextIsDarkTheme,
                HyperMaterialHelper.GlassSurfaceStyle.DEFAULT
            )
            val useLight = BackdropContrastResolver.resolveSurfaceUseLightText(
                backdropLuma = luma,
                isDarkTheme = activeTextIsDarkTheme,
                currentlyLightText = activeTextUseLight,
                surface = surface
            )
            val isFirstReveal = !activeDragCardRevealed
            if (!isFirstReveal && useLight == activeTextUseLight) return@watch
            activeTextUseLight = useLight
            activeCollectBadgeView?.let { badge ->
                transferStationController.updateGlassCountBadgeTheme(
                    badge = badge,
                    useLightForeground = useLight,
                    onImage = false
                )
            }
            transferStationController.updateMultiCollectBackStackTheme(isDark = useLight)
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
            textColorAnimator?.cancel()
            if (isFirstReveal) {
                activeTextShadowColor = targetShadow
                tv.setShadowLayer(dp(2).toFloat(), 0f, 0f, targetShadow)
                tv.setTextColor(targetColor)
                onFirstSample?.invoke()
            } else {
                val startColor = tv.currentTextColor
                val startShadow = activeTextShadowColor
                textColorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = OverlayDesignTokens.CONTRAST_FADE_MS
                    addUpdateListener { anim ->
                        val f = anim.animatedFraction
                        val c = argbEvaluator.evaluate(f, startColor, targetColor) as Int
                        val sh = argbEvaluator.evaluate(f, startShadow, targetShadow) as Int
                        activeTextShadowColor = sh
                        tv.setTextColor(c)
                        tv.setShadowLayer(dp(2).toFloat(), 0f, 0f, sh)
                    }
                    start()
                }
            }
        }
    }

    private fun startTopHintLumaWatch(
        pillX: Int,
        pillY: Int,
        pillW: Int,
        pillH: Int,
        stopTitle: String
    ) {
        LiveBackdropLumaClient.watch(
            context = appContext,
            watchId = LiveBackdropLumaClient.WATCH_TOP_HINT,
            rect = Rect(pillX, pillY, pillX + pillW, pillY + pillH),
            stopWindowTitle = stopTitle,
            minIntervalMs = 120L
        ) { luma ->
            val tv = topHintTextView ?: return@watch
            val surface = HyperMaterialHelper.resolveSurfaceContrastMetrics(
                appContext,
                topHintIsDarkTheme,
                HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
            )
            val useLight = BackdropContrastResolver.resolveSurfaceUseLightText(
                backdropLuma = luma,
                isDarkTheme = topHintIsDarkTheme,
                currentlyLightText = topHintUseLight,
                surface = surface
            )
            if (useLight == topHintUseLight) return@watch
            topHintUseLight = useLight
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
            val startColor = tv.currentTextColor
            val startShadow = topHintShadowColor
            topHintColorAnimator?.cancel()
            topHintColorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = OverlayDesignTokens.CONTRAST_FADE_MS
                addUpdateListener { anim ->
                    val f = anim.animatedFraction
                    val c = argbEvaluator.evaluate(f, startColor, targetColor) as Int
                    val sh = argbEvaluator.evaluate(f, startShadow, targetShadow) as Int
                    topHintShadowColor = sh
                    tv.setTextColor(c)
                    tv.setShadowLayer(dp(2).toFloat(), 0f, 0f, sh)
                }
                start()
            }
        }
    }

    private fun lockAndStopPinnedWatches() {
        pinnedLumaLocked = true
        pinnedLumaSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        pinnedLumaSettleRunnable = null
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DOCK_BIGBANG)
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DOCK_COPY)
    }

    private fun startDockPinnedLumaWatches(resetCache: Boolean = false) {
        if (resetCache) {
            pinnedLumaLocked = false
            pinnedSlotLumas.clear()
            pinnedLumaSettleRunnable?.let { mainHandler.removeCallbacks(it) }
            pinnedLumaSettleRunnable = null
        }
        if (pinnedLumaLocked) return
        val loc = IntArray(2)
        val watchedSlots = mutableListOf<Triple<String, Int, View>>()
        for ((ruleId, watchId) in listOf(
            "bigbang" to LiveBackdropLumaClient.WATCH_DOCK_BIGBANG,
            "copy" to LiveBackdropLumaClient.WATCH_DOCK_COPY
        )) {
            val slotView = pinnedSlotViews[ruleId] ?: run {
                LiveBackdropLumaClient.unwatch(appContext, watchId)
                continue
            }
            if (!slotView.isAttachedToWindow || slotView.width <= 0 || slotView.height <= 0) continue
            watchedSlots.add(Triple(ruleId, watchId, slotView))
        }
        val expectedCount = watchedSlots.size
        if (expectedCount == 0) return

        pinnedLumaSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        pinnedLumaSettleRunnable = Runnable {
            lockAndStopPinnedWatches()
        }.also { mainHandler.postDelayed(it, 220L) }

        for ((ruleId, watchId, slotView) in watchedSlots) {
            slotView.getLocationOnScreen(loc)
            val rect = Rect(loc[0], loc[1], loc[0] + slotView.width, loc[1] + slotView.height)
            LiveBackdropLumaClient.watch(
                context = appContext,
                watchId = watchId,
                rect = rect,
                stopWindowTitle = "HyperHaloBackdrop",
                minIntervalMs = 20L
            ) { luma ->
                if (pinnedLumaLocked || pinnedIconViews.isEmpty()) return@watch
                pinnedSlotLumas[ruleId] = luma
                val minLuma = pinnedSlotLumas.values.minOrNull() ?: return@watch
                if (pinnedFooterUseLight == null && pinnedSlotLumas.size < expectedCount && minLuma >= 0.55f) {
                    return@watch
                }
                val surface = HyperMaterialHelper.resolveSurfaceContrastMetrics(
                    appContext,
                    dockIsDarkTheme,
                    HyperMaterialHelper.GlassSurfaceStyle.DEFAULT
                )
                val useLight = BackdropContrastResolver.resolveGroupSurfaceUseLight(
                    slotLumas = pinnedSlotLumas.values,
                    isDarkTheme = dockIsDarkTheme,
                    currentlyLight = pinnedFooterUseLight,
                    surface = surface
                )
                if (useLight != pinnedFooterUseLight) {
                    pinnedFooterUseLight = useLight
                    val targetColor = if (useLight) {
                        BackdropContrastResolver.LIGHT_ICON_COLOR
                    } else {
                        BackdropContrastResolver.DARK_ICON_COLOR
                    }
                    val targetDivider = if (useLight) OverlayDesignTokens.DARK_DIVIDER else OverlayDesignTokens.LIGHT_DIVIDER
                    pinnedFooterTintAnimator?.cancel()
                    pinnedFooterTintAnimator = null
                    if (pinnedFooterCurrentTint == targetColor && pinnedDividerCurrentColor == targetDivider) {
                        pinnedIconViews.values.forEach {
                            it.drawable?.mutate()?.setTintList(null)
                            it.colorFilter = PorterDuffColorFilter(targetColor, PorterDuff.Mode.SRC_IN)
                        }
                        (pinnedDividerTopView?.background as? GradientDrawable)?.setColor(targetDivider)
                    } else {
                        val startColor = pinnedFooterCurrentTint
                        val startDivider = pinnedDividerCurrentColor
                        pinnedFooterTintAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                            duration = OverlayDesignTokens.CONTRAST_FADE_MS
                            addUpdateListener { a ->
                                val f = a.animatedFraction
                                val c = argbEvaluator.evaluate(f, startColor, targetColor) as Int
                                val div = argbEvaluator.evaluate(f, startDivider, targetDivider) as Int
                                pinnedFooterCurrentTint = c
                                pinnedDividerCurrentColor = div
                                pinnedIconViews.values.forEach {
                                    it.drawable?.mutate()?.setTintList(null)
                                    it.colorFilter = PorterDuffColorFilter(c, PorterDuff.Mode.SRC_IN)
                                }
                                (pinnedDividerTopView?.background as? GradientDrawable)?.setColor(div)
                            }
                            start()
                        }
                    }
                }
                if (pinnedSlotLumas.size >= expectedCount) {
                    lockAndStopPinnedWatches()
                }
            }
        }
    }

    private fun clearPinnedIconState() {
        pinnedFooterTintAnimator?.cancel()
        pinnedFooterTintAnimator = null
        pinnedLumaSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        pinnedLumaSettleRunnable = null
        pinnedLumaLocked = false
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DOCK_BIGBANG)
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DOCK_COPY)
        pinnedSlotLumas.clear()
        pinnedFooterUseLight = null
        pinnedSlotViews.clear()
        pinnedIconViews.clear()
        pinnedDividerTopView = null
    }

    private fun preCaptureBackdropLuma() {
        lumaCaptureJob?.cancel()
        lumaCaptureJob = controllerScope.launch {
            val grid = ScreenBackdropSampler.captureLumaGrid(appContext)
            if (grid != null) {
                cachedBackdropLuma = grid
                cachedBackdropUptimeMs = SystemClock.uptimeMillis()
                val dlg = dragDialog
                if (!dismissing && activeDragTextView != null && dlg != null && dlg.isShowing &&
                    activeDragCardW > 0 && activeDragCardH > 0
                ) {
                    val lp = dlg.window?.attributes
                    if (lp != null) {
                        updateAdaptiveTextCardColor(
                            cardX = lp.x,
                            cardY = lp.y,
                            cardW = activeDragCardW,
                            cardH = activeDragCardH,
                            animate = true,
                            force = true
                        )
                    }
                }
            }
        }
    }

    private fun updateAdaptiveTextCardColor(
        cardX: Int,
        cardY: Int,
        cardW: Int,
        cardH: Int,
        animate: Boolean,
        force: Boolean
    ) {
        if (liveCardLumaReceived) return
        val tv = activeDragTextView ?: return
        val grid = cachedBackdropLuma ?: return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastAdaptiveColorCheckMs < 45L) return
        lastAdaptiveColorCheckMs = now

        val luma = BackdropContrastResolver.sampleRegionLuma(grid, cardX, cardY, cardW, cardH) ?: return
        val surface = HyperMaterialHelper.resolveSurfaceContrastMetrics(
            appContext,
            activeTextIsDarkTheme,
            HyperMaterialHelper.GlassSurfaceStyle.DEFAULT
        )
        val useLight = BackdropContrastResolver.resolveSurfaceUseLightText(
            backdropLuma = luma,
            isDarkTheme = activeTextIsDarkTheme,
            currentlyLightText = activeTextUseLight,
            surface = surface
        )
        if (useLight == activeTextUseLight && !force) return
        activeTextUseLight = useLight
        activeCollectBadgeView?.let { badge ->
            transferStationController.updateGlassCountBadgeTheme(
                badge = badge,
                useLightForeground = useLight,
                onImage = false
            )
        }
        transferStationController.updateMultiCollectBackStackTheme(isDark = useLight)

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
        textColorAnimator?.cancel()
        textColorAnimator = null
        val shouldAnimate = animate && activeDragCardRevealed
        if (shouldAnimate) {
            val startColor = tv.currentTextColor
            val startShadow = activeTextShadowColor
            if (startColor != targetColor || startShadow != targetShadow) {
                textColorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = OverlayDesignTokens.CONTRAST_FADE_MS
                    addUpdateListener { anim ->
                        val f = anim.animatedFraction
                        val c = argbEvaluator.evaluate(f, startColor, targetColor) as Int
                        val sh = argbEvaluator.evaluate(f, startShadow, targetShadow) as Int
                        activeTextShadowColor = sh
                        tv.setTextColor(c)
                        tv.setShadowLayer(dp(2).toFloat(), 0f, 0f, sh)
                    }
                    start()
                }
            }
        } else {
            activeTextShadowColor = targetShadow
            tv.setShadowLayer(dp(2).toFloat(), 0f, 0f, targetShadow)
            tv.setTextColor(targetColor)
        }
    }

    private fun offsetDialogWindowPosition(dialog: Dialog, dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        val win = dialog.window ?: return
        val lp = win.attributes
        lp.x += dx
        lp.y += dy
        runCatching {
            windowManager?.updateViewLayout(win.decorView, lp)
        }.onFailure {
            win.attributes = lp
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachSlotPressScale(slotView: View) {
        slotView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    cancelViewSprings(v)
                    v.animate().cancel()
                    v.animate()
                        .setStartDelay(0L)
                        .scaleX(0.88f)
                        .scaleY(0.88f)
                        .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                        .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    animateViewScaleSpring(
                        v,
                        1f,
                        OverlayDesignTokens.SPRING_PHYSICS_SPATIAL_SNAPPY
                    )
                }
            }
            false
        }
    }

    private fun animateViewSpring(
        view: View,
        property: DynamicAnimation.ViewProperty,
        target: Float,
        spec: OverlayDesignTokens.SpringPhysicsSpec,
        startVelocity: Float = 0f,
        minVisibleChange: Float = DynamicAnimation.MIN_VISIBLE_CHANGE_SCALE
    ) {
        val key = view to property
        if (OverlayDesignTokens.isReducedMotion()) {
            viewSprings.remove(key)?.cancel()
            property.setValue(view, target)
            return
        }
        val existing = viewSprings[key]
        if (existing != null) {
            existing.spring.stiffness = spec.stiffness
            existing.spring.dampingRatio = spec.dampingRatio
            if (startVelocity != 0f) {
                existing.setStartVelocity(startVelocity)
            }
            existing.animateToFinalPosition(target)
            return
        }
        if (abs(property.getValue(view) - target) < minVisibleChange && abs(startVelocity) < 0.01f) {
            property.setValue(view, target)
            return
        }
        val anim = SpringAnimation(view, property).apply {
            spring = SpringForce(target)
                .setStiffness(spec.stiffness)
                .setDampingRatio(spec.dampingRatio)
            minimumVisibleChange = minVisibleChange
            if (startVelocity != 0f) {
                setStartVelocity(startVelocity)
            }
            addEndListener { a, _, _, _ ->
                if (viewSprings[key] === a) {
                    viewSprings.remove(key)
                }
            }
        }
        viewSprings[key] = anim
        anim.start()
    }

    private fun animateViewScaleSpring(
        view: View,
        targetScale: Float,
        spec: OverlayDesignTokens.SpringPhysicsSpec,
        startVelocity: Float = 0f
    ) {
        if ((view to DynamicAnimation.SCALE_X) !in viewSprings &&
            (view to DynamicAnimation.SCALE_Y) !in viewSprings
        ) {
            view.animate().cancel()
        }
        animateViewSpring(
            view = view,
            property = DynamicAnimation.SCALE_X,
            target = targetScale,
            spec = spec,
            startVelocity = startVelocity,
            minVisibleChange = DynamicAnimation.MIN_VISIBLE_CHANGE_SCALE
        )
        animateViewSpring(
            view = view,
            property = DynamicAnimation.SCALE_Y,
            target = targetScale,
            spec = spec,
            startVelocity = startVelocity,
            minVisibleChange = DynamicAnimation.MIN_VISIBLE_CHANGE_SCALE
        )
    }

    private fun cancelViewSpring(view: View, property: DynamicAnimation.ViewProperty) {
        viewSprings.remove(view to property)?.cancel()
    }

    private fun cancelViewSprings(view: View) {
        val keys = viewSprings.keys.filter { it.first === view }
        for (key in keys) {
            viewSprings.remove(key)?.cancel()
        }
    }

    private fun animateDialogWindow(
        dialog: Dialog?,
        fromX: Int?,
        toX: Int?,
        fromAlpha: Float,
        toAlpha: Float,
        durationMs: Long,
        interpolator: TimeInterpolator,
        onEnd: (() -> Unit)? = null
    ) {
        if (dialog == null) {
            onEnd?.invoke()
            return
        }
        dialogAnimators.remove(dialog)?.cancel()

        if (OverlayDesignTokens.isReducedMotion() || durationMs <= 0L) {
            val win = dialog.window
            if (win != null && dialog.isShowing && win.decorView.isAttachedToWindow) {
                val lp = win.attributes
                if (fromX != null && toX != null) {
                    lp.x = toX
                }
                lp.alpha = toAlpha.coerceIn(0f, 1f)
                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
            }
            onEnd?.invoke()
            return
        }

        val alphaEnterInterp = OverlayDesignTokens.effectsEnterInterpolator()
        val alphaExitInterp = OverlayDesignTokens.effectsExitInterpolator()
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            this.interpolator = interpolator
            var cancelled = false
            addUpdateListener { anim ->
                val win = dialog.window ?: return@addUpdateListener
                if (!dialog.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                val f = anim.animatedValue as Float
                val rawFrac = anim.animatedFraction
                val alphaFrac = if (toAlpha >= fromAlpha) {
                    alphaEnterInterp.getInterpolation(rawFrac)
                } else {
                    alphaExitInterp.getInterpolation(rawFrac)
                }
                val lp = win.attributes
                if (fromX != null && toX != null) {
                    lp.x = (fromX + (toX - fromX) * f).roundToInt()
                }
                lp.alpha = (fromAlpha + (toAlpha - fromAlpha) * alphaFrac).coerceIn(0f, 1f)
                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                    if (dialogAnimators[dialog] === animation) {
                        dialogAnimators.remove(dialog)
                    }
                }

                override fun onAnimationEnd(animation: Animator) {
                    activeAnimators.remove(animation)
                    if (dialogAnimators[dialog] === animation) {
                        dialogAnimators.remove(dialog)
                    }
                    if (!cancelled) {
                        onEnd?.invoke()
                    }
                }
            })
        }
        dialogAnimators[dialog] = animator
        activeAnimators.add(animator)
        animator.start()
    }

    /**
     * Lightweight hardware-accelerated rounded-rect border progress ring rendered on a hovered
     * dock slot's foreground while dwelling to open [SecondaryCapsule] or morph Copy -> Stash.
     */
    private class SlotDwellRingDrawable(
        private val density: Float,
        private val isDark: Boolean
    ) : Drawable() {
        private val cornerRadiusPx = OverlayDesignTokens.DOCK_SLOT_RADIUS_DP * density
        private val insetPx = 1.25f * density
        private val ringStrokePx = 2.0f * density
        private val glowStrokePx = 4.4f * density
        private val flashStrokePx = 1.45f * density

        private val ringPath = Path()
        private val segPath = Path()
        private val pathMeasure = PathMeasure()
        private val arcRect = RectF()
        private var pathLength = 0f
        private var cachedW = -1
        private var cachedH = -1

        private var sweepShader: SweepGradient? = null
        private val shaderMatrix = Matrix()
        private val dwellInterp = OverlayDesignTokens.effectsDwellProgressInterpolator()

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
            color = if (isDark) 0x29FFFFFF else 0x1F0F172A
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = glowStrokePx
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ringStrokePx
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = flashStrokePx
            strokeCap = Paint.Cap.ROUND
            color = if (isDark) Color.WHITE else 0xFFF8FAFC.toInt()
        }

        private var progress = 0f
        private var ringAlpha = 0f
        private var completionFlash = 0f
        private var sweepRotationDeg = -90f
        private var progressAnimator: ValueAnimator? = null
        private var fadeAnimator: ValueAnimator? = null

        fun startDwell(durationMs: Long) {
            progressAnimator?.cancel()
            progressAnimator = null
            fadeAnimator?.cancel()
            fadeAnimator = null
            completionFlash = 0f
            if (OverlayDesignTokens.isReducedMotion() || durationMs <= 0L) {
                progress = 1f
                ringAlpha = 0.62f
                sweepRotationDeg = -90f
                invalidateSelf()
                return
            }
            progress = 0f
            ringAlpha = 1f
            sweepRotationDeg = -90f
            invalidateSelf()
            progressAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
                interpolator = dwellInterp
                addUpdateListener { anim ->
                    progress = (anim.animatedValue as Float).coerceIn(0f, 1f)
                    sweepRotationDeg = -90f + 72f * anim.animatedFraction
                    invalidateSelf()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        if (progressAnimator === animation) progressAnimator = null
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (progressAnimator === animation) progressAnimator = null
                    }
                })
                start()
            }
        }

        fun completeWithPulse(hostView: View, onDetached: () -> Unit) {
            progressAnimator?.cancel()
            progressAnimator = null
            fadeAnimator?.cancel()
            fadeAnimator = null
            if (OverlayDesignTokens.isReducedMotion() || !hostView.isAttachedToWindow) {
                detachFrom(hostView, onDetached)
                return
            }
            progress = 1f
            ringAlpha = 1f
            completionFlash = 1f
            val startRot = sweepRotationDeg
            invalidateSelf()
            fadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 175L
                interpolator = OverlayDesignTokens.effectsExitInterpolator()
                var finished = false
                val finishOnce = {
                    if (!finished) {
                        finished = true
                        detachFrom(hostView, onDetached)
                    }
                }
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    completionFlash = (1f - f).coerceIn(0f, 1f)
                    ringAlpha = (1f - f * f).coerceIn(0f, 1f)
                    sweepRotationDeg = startRot + 34f * f
                    invalidateSelf()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        if (fadeAnimator === animation) fadeAnimator = null
                        finishOnce()
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (fadeAnimator === animation) fadeAnimator = null
                        finishOnce()
                    }
                })
                start()
            }
        }

        fun cancelAndFadeOut(hostView: View, animate: Boolean, onDetached: () -> Unit) {
            progressAnimator?.cancel()
            progressAnimator = null
            fadeAnimator?.cancel()
            fadeAnimator = null
            completionFlash = 0f
            if (!animate || OverlayDesignTokens.isReducedMotion() || ringAlpha <= 0.02f || !hostView.isAttachedToWindow) {
                detachFrom(hostView, onDetached)
                return
            }
            val startAlpha = ringAlpha
            fadeAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
                duration = OverlayDesignTokens.DWELL_RING_FADE_OUT_MS
                interpolator = OverlayDesignTokens.effectsExitInterpolator()
                var finished = false
                val finishOnce = {
                    if (!finished) {
                        finished = true
                        detachFrom(hostView, onDetached)
                    }
                }
                addUpdateListener { anim ->
                    ringAlpha = (startAlpha * (anim.animatedValue as Float)).coerceIn(0f, 1f)
                    invalidateSelf()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        if (fadeAnimator === animation) fadeAnimator = null
                        finishOnce()
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (fadeAnimator === animation) fadeAnimator = null
                        finishOnce()
                    }
                })
                start()
            }
        }

        fun stopImmediate(hostView: View?) {
            progressAnimator?.cancel()
            progressAnimator = null
            fadeAnimator?.cancel()
            fadeAnimator = null
            ringAlpha = 0f
            completionFlash = 0f
            if (hostView != null && hostView.foreground === this) {
                hostView.foreground = null
            }
        }

        private fun detachFrom(hostView: View, onDetached: () -> Unit) {
            ringAlpha = 0f
            completionFlash = 0f
            if (hostView.foreground === this) {
                hostView.foreground = null
            }
            onDetached()
        }

        private fun ensureGeometry(w: Int, h: Int) {
            if (cachedW == w && cachedH == h && sweepShader != null) return
            cachedW = w
            cachedH = h
            val cx = w * 0.5f
            val cy = h * 0.5f
            val shader = SweepGradient(
                cx,
                cy,
                HyperAuroraShaders.AURORA_COLORS,
                HyperAuroraShaders.AURORA_POSITIONS
            )
            sweepShader = shader
            glowPaint.shader = shader
            ringPaint.shader = shader

            val l = insetPx
            val t = insetPx
            val r = w - insetPx
            val b = h - insetPx
            if (r <= l || b <= t) {
                pathLength = 0f
                return
            }
            val rad = cornerRadiusPx.coerceIn(0f, minOf(r - l, b - t) * 0.5f)
            val d = rad * 2f
            ringPath.rewind()
            // Start cleanly at 12 o'clock and trace clockwise around the concentric rounded-rect.
            ringPath.moveTo(cx, t)
            ringPath.lineTo(r - rad, t)
            if (rad > 0f) {
                arcRect.set(r - d, t, r, t + d)
                ringPath.arcTo(arcRect, -90f, 90f, false)
            }
            ringPath.lineTo(r, b - rad)
            if (rad > 0f) {
                arcRect.set(r - d, b - d, r, b)
                ringPath.arcTo(arcRect, 0f, 90f, false)
            }
            ringPath.lineTo(l + rad, b)
            if (rad > 0f) {
                arcRect.set(l, b - d, l + d, b)
                ringPath.arcTo(arcRect, 90f, 90f, false)
            }
            ringPath.lineTo(l, t + rad)
            if (rad > 0f) {
                arcRect.set(l, t, l + d, t + d)
                ringPath.arcTo(arcRect, 180f, 90f, false)
            }
            ringPath.lineTo(cx, t)
            ringPath.close()
            pathMeasure.setPath(ringPath, false)
            pathLength = pathMeasure.length
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width()
            val h = b.height()
            if (w <= 0 || h <= 0 || (ringAlpha <= 0.01f && completionFlash <= 0.01f)) return
            ensureGeometry(w, h)
            if (pathLength <= 0.5f) return

            val shader = sweepShader ?: return
            shaderMatrix.setRotate(sweepRotationDeg, w * 0.5f, h * 0.5f)
            shader.setLocalMatrix(shaderMatrix)

            val saveCount = canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            trackPaint.alpha = (ringAlpha * (if (isDark) 42f else 32f)).toInt().coerceIn(0, 255)
            if (trackPaint.alpha > 1) {
                canvas.drawPath(ringPath, trackPaint)
            }
            val segLen = (pathLength * progress).coerceIn(0f, pathLength)
            if (segLen > 0.5f) {
                segPath.rewind()
                pathMeasure.getSegment(0f, segLen, segPath, true)
                segPath.rLineTo(0f, 0f)
                glowPaint.alpha = (ringAlpha * (if (isDark) 82f else 66f)).toInt().coerceIn(0, 255)
                ringPaint.alpha = (ringAlpha * (if (isDark) 242f else 232f)).toInt().coerceIn(0, 255)
                canvas.drawPath(segPath, glowPaint)
                canvas.drawPath(segPath, ringPaint)
            }
            if (completionFlash > 0.01f) {
                flashPaint.alpha = (completionFlash * 225f).toInt().coerceIn(0, 255)
                canvas.drawPath(ringPath, flashPaint)
            }
            canvas.restoreToCount(saveCount)
        }

        override fun setAlpha(alpha: Int) {
            ringAlpha = (alpha / 255f).coerceIn(0f, 1f)
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            ringPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private inner class DragController(
        private val dragDialog: Dialog,
        private val dragContent: View,
        private val isWindowGlass: Boolean,
        private val dockCard: View,
        private val dockScroll: ScrollView,
        private val iconListLayout: View,
        private val backdrop: View,
        initialSide: PortalSide,
        initialDockExpanded: Boolean,
        private val smartHoldMode: Boolean,
        initialAnchorX: Float,
        private val screenWidthPx: Int,
        private val isDark: Boolean,
        private val hasPinnedZone: Boolean,
        private val dockTargets: List<DockTarget>,
        private val capsule: SecondaryCapsule,
        private val isMultiCaptureProvider: () -> Boolean = { false },
        private val onSmartSideChanged: (PortalSide) -> Unit,
        private val onSmartSideCollapsed: () -> Unit = {},
        private val onDropTarget: (DockTarget) -> Unit,
        private val supportsDwellFor: (DockTarget) -> Boolean,
        private val subActionsFor: (DockTarget) -> List<SubAction>,
        private val onSubAction: (SubAction, Pair<Int, Int>?) -> Unit,
        private val canMorphCopyToStash: (DockTarget) -> Boolean = { false },
        private val isImmediateCopyStash: (DockTarget) -> Boolean = { false },
        private val onCopyStashMorphChanged: (Boolean, Boolean) -> Unit = { _, _ -> },
        private val onCopyStashDrop: (DockTarget) -> Unit = { _ -> }
    ) : View.OnTouchListener {

        private var side: PortalSide = initialSide
        private var dockExpanded: Boolean = initialDockExpanded
        private var allowSmartSideSwitch: Boolean = smartHoldMode
        private var smartAnchorX: Float = initialAnchorX

        private var lastRawX = 0f
        private var lastRawY = 0f
        private var downRawX = 0f
        private var downRawY = 0f
        private var downWindowX = 0
        private var downWindowY = 0
        private var movedDuringTouch = false
        var isHoldingCard = false
            private set
        private var activeTarget: DockTarget? = null
        private var isHoveringDock = false
        val isHoveringAnyTarget: Boolean get() = isHoveringDock
        private val dockLoc = IntArray(2)
        private val scrollLoc = IntArray(2)
        private val targetLoc = IntArray(2)
        private val pinnedHoverColor = Color.parseColor(if (isDark) "#38FFFFFF" else "#7AFFFFFF")
        private val pinnedHoverStrokeColor = Color.parseColor(if (isDark) "#59FFFFFF" else "#B8FFFFFF")
        private val slotStrokeWidthPx = dp(1).coerceAtLeast(1)
        private val appHoverElevationPx = dp(4).toFloat()
        private val touchSlop = dp(10).toFloat()
        private val density = appContext.resources.displayMetrics.density

        // Secondary bubble capsule: opens after hovering one dock slot for CAPSULE_DWELL_MS.
        private val CAPSULE_DWELL_MS = 500L
        private val CAPSULE_EXIT_DEBOUNCE_MS = 150L
        private var dwellTarget: DockTarget? = null
        private var dwellElapsed = false
        private var capsuleOwnedTarget: DockTarget? = null
        private var exitDebounceScheduled = false
        private var releasedSub: SubAction? = null
        private var releasedSubCenter: Pair<Int, Int>? = null
        private var copyMorphTarget: DockTarget? = null
        private var copyArmedForStash = false
        private var releasedAsCopyStash = false
        private var hoveredRippleView: View? = null
        private val slotStyleAnims = HashMap<View, ValueAnimator>()
        private val slotFillColors = HashMap<View, Int>()
        private val slotStrokeColors = HashMap<View, Int>()
        private val dwellRings = HashMap<View, SlotDwellRingDrawable>()
        private var pendingDwellRingTarget: DockTarget? = null
        private var pendingDwellRingRunnable: Runnable? = null
        private val slotArgbEvaluator = ArgbEvaluator()
        private val ownedHoverColor = Color.parseColor(if (isDark) "#29FFFFFF" else "#59FFFFFF")
        private val ownedHoverStrokeColor = Color.parseColor(if (isDark) "#66FFFFFF" else "#B8FFFFFF")
        private val dwellRunnable = Runnable {
            dwellElapsed = true
            showCapsuleForActive()
        }
        private val capsuleExitDebounceRunnable = Runnable {
            exitDebounceScheduled = false
            if (dismissing || activeCapsule !== capsule || !capsule.isShowing) return@Runnable
            cancelCapsuleDwell(animate = true)
            updateHover(lastHoverRawX, lastHoverRawY, fromAutoScroll = false)
        }
        private val copyMorphRunnable = Runnable {
            val target = copyMorphTarget ?: return@Runnable
            if (dismissing || activeCapsule !== capsule || activeTarget !== target || !canMorphCopyToStash(target)) {
                return@Runnable
            }
            copyArmedForStash = true
            completeDwellRing(target)
            onCopyStashMorphChanged(true, true)
            OverlayDesignTokens.performHaptic(dockCard, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
        }

        private fun cancelPendingDwellRing() {
            pendingDwellRingRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingDwellRingRunnable = null
            pendingDwellRingTarget = null
        }

        private fun scheduleDwellRing(target: DockTarget, totalDwellMs: Long) {
            cancelPendingDwellRing()
            pendingDwellRingTarget = target
            val sweepMs = computeDwellRingSweepDurationMs(totalDwellMs, DWELL_RING_SHOW_DELAY_MS)
            val delayRun = Runnable {
                pendingDwellRingRunnable = null
                if (dismissing || activeCapsule !== capsule || activeTarget !== target || pendingDwellRingTarget !== target) {
                    return@Runnable
                }
                pendingDwellRingTarget = null
                startDwellRing(target, sweepMs)
            }
            pendingDwellRingRunnable = delayRun
            mainHandler.postDelayed(delayRun, DWELL_RING_SHOW_DELAY_MS)
        }

        private fun startDwellRing(target: DockTarget, durationMs: Long) {
            val view = target.view
            dwellRings.remove(view)?.stopImmediate(view)
            val ring = SlotDwellRingDrawable(density = density, isDark = isDark)
            dwellRings[view] = ring
            view.foreground = ring
            ring.startDwell(durationMs)
        }

        private fun completeDwellRing(target: DockTarget) {
            if (pendingDwellRingTarget === target) {
                cancelPendingDwellRing()
            }
            val view = target.view
            val ring = dwellRings[view] ?: return
            ring.completeWithPulse(view) {
                if (dwellRings[view] === ring) {
                    dwellRings.remove(view)
                }
            }
        }

        private fun cancelDwellRing(target: DockTarget?, animate: Boolean) {
            if (target != null && pendingDwellRingTarget === target) {
                cancelPendingDwellRing()
            }
            val view = target?.view ?: return
            val ring = dwellRings[view] ?: return
            ring.cancelAndFadeOut(view, animate) {
                if (dwellRings[view] === ring) {
                    dwellRings.remove(view)
                }
            }
        }

        private fun clearAllDwellRings(animate: Boolean) {
            cancelPendingDwellRing()
            for ((view, ring) in dwellRings.entries.toList()) {
                if (animate) {
                    ring.cancelAndFadeOut(view, true) {
                        if (dwellRings[view] === ring) {
                            dwellRings.remove(view)
                        }
                    }
                } else {
                    ring.stopImmediate(view)
                    dwellRings.remove(view)
                }
            }
        }

        fun activeMagneticTargetCenter(): Pair<Float, Float>? {
            if (dismissing || !dockExpanded) return null
            if (capsule.isShowing) {
                val chipCenter = capsule.highlightedChipScreenCenter() ?: return null
                return chipCenter.first.toFloat() to chipCenter.second.toFloat()
            }
            val target = activeTarget ?: return null
            if (!target.view.isAttachedToWindow || target.view.width <= 0 || target.view.height <= 0) return null
            target.view.getLocationOnScreen(targetLoc)
            return (targetLoc[0] + target.view.width * 0.5f) to (targetLoc[1] + target.view.height * 0.5f)
        }

        fun releaseAllVisuals() {
            stopAutoScroll()
            mainHandler.removeCallbacks(dwellRunnable)
            mainHandler.removeCallbacks(copyMorphRunnable)
            mainHandler.removeCallbacks(capsuleExitDebounceRunnable)
            exitDebounceScheduled = false
            clearAllDwellRings(animate = false)
            hoveredRippleView?.let { v ->
                cancelViewSprings(v)
                v.animate().cancel()
                v.scaleX = 1f
                v.scaleY = 1f
                v.translationX = 0f
                v.translationZ = 0f
            }
            hoveredRippleView = null
            slotStyleAnims.values.toList().forEach { it.cancel() }
            slotStyleAnims.clear()
        }

        fun onQrDecoded() {
            if (!dismissing && dwellElapsed && dwellTarget != null && !capsule.isShowing) {
                showCapsuleForActive()
            }
        }

        private val choreographer = Choreographer.getInstance()
        private var lastHoverRawX = 0f
        private var lastHoverRawY = 0f
        private var lastAutoScrollFrameNanos = 0L
        private var scrollRemainderPx = 0f
        private var autoScrollRunning = false
        private val autoScrollFrameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!autoScrollRunning || dismissing || !isInDockColumn(lastHoverRawX)) {
                    autoScrollRunning = false
                    lastAutoScrollFrameNanos = 0L
                    scrollRemainderPx = 0f
                    return
                }
                val dtSec = if (lastAutoScrollFrameNanos == 0L) {
                    1f / 120f
                } else {
                    ((frameTimeNanos - lastAutoScrollFrameNanos).coerceIn(1_000_000L, 40_000_000L)) / 1_000_000_000f
                }
                lastAutoScrollFrameNanos = frameTimeNanos

                val velocityPxPerSec = computeAutoScrollVelocityPxPerSec(lastHoverRawY)
                if (velocityPxPerSec != 0f) {
                    if (scrollRemainderPx * velocityPxPerSec < 0f) {
                        scrollRemainderPx = 0f
                    }
                    scrollRemainderPx += velocityPxPerSec * dtSec
                    val wholePx = scrollRemainderPx.toInt()
                    if (wholePx != 0) {
                        scrollRemainderPx -= wholePx
                        dockScroll.scrollBy(0, wholePx)
                    }
                    choreographer.postFrameCallback(this)
                } else {
                    autoScrollRunning = false
                    lastAutoScrollFrameNanos = 0L
                    scrollRemainderPx = 0f
                    updateHover(lastHoverRawX, lastHoverRawY, fromAutoScroll = true)
                }
            }
        }

        fun stopAutoScroll() {
            if (autoScrollRunning) {
                autoScrollRunning = false
                choreographer.removeFrameCallback(autoScrollFrameCallback)
            }
            lastAutoScrollFrameNanos = 0L
            scrollRemainderPx = 0f
        }

        fun setDockSide(newSide: PortalSide, expanded: Boolean) {
            side = newSide
            dockExpanded = expanded
            if (!expanded) {
                clearActive()
            }
        }

        fun lockDockSide(lockedSide: PortalSide) {
            allowSmartSideSwitch = false
            side = lockedSide
            dockExpanded = true
            clearActive()
        }

        fun hasActiveTarget(): Boolean = activeTarget != null

        fun consumeHoverTarget(): DockTarget? = consumeHoverResult().first

        fun consumeHoverOutcome(): HoverConsumeOutcome {
            stopAutoScroll()
            val target = activeTarget
            val sub = if (capsule.isShowing) capsule.highlighted else null
            val subCenter = if (sub != null) capsule.highlightedChipScreenCenter() else null
            clearActive()
            val stashCopy = releasedAsCopyStash
            releasedAsCopyStash = false
            return HoverConsumeOutcome(target, stashCopy, sub, subCenter)
        }

        fun consumeHoverResult(): Pair<DockTarget?, Boolean> {
            val outcome = consumeHoverOutcome()
            return outcome.target to outcome.stashCopy
        }

        fun resetSmartAnchor(x: Float) {
            smartAnchorX = x
        }

        private fun isInDockColumn(rawX: Float): Boolean {
            if (dockTargets.isEmpty()) return false
            dockCard.getLocationOnScreen(dockLoc)
            val activeColumn = isHoveringDock || autoScrollRunning
            val inwardPad = if (activeColumn) dp(56) else dp(38)
            val outwardPad = dp(24)
            val dockLeft = if (side == PortalSide.RIGHT) dockLoc[0] - inwardPad else dockLoc[0] - outwardPad
            val dockRight = if (side == PortalSide.LEFT) {
                dockLoc[0] + dockCard.width + inwardPad
            } else {
                dockLoc[0] + dockCard.width + outwardPad
            }
            return rawX in dockLeft.toFloat()..dockRight.toFloat()
        }

        private fun computeAutoScrollVelocityPxPerSec(rawY: Float): Float {
            dockScroll.getLocationOnScreen(scrollLoc)
            dockCard.getLocationOnScreen(dockLoc)
            val stepDp = computeAutoScrollStepDp(
                rawY = rawY,
                scrollTop = scrollLoc[1].toFloat(),
                scrollBottom = (scrollLoc[1] + dockScroll.height).toFloat(),
                dockBottom = (dockLoc[1] + dockCard.height).toFloat(),
                hasPinnedZone = hasPinnedZone,
                canScrollUp = dockScroll.canScrollVertically(-1),
                canScrollDown = dockScroll.canScrollVertically(1),
                density = density
            )
            return stepDp * 60f * density
        }

        private fun ensureAutoScrollState(
            inColumn: Boolean = isInDockColumn(lastHoverRawX),
            canScroll: Boolean = computeAutoScrollVelocityPxPerSec(lastHoverRawY) != 0f
        ) {
            if (dismissing || !inColumn) {
                stopAutoScroll()
                return
            }
            if (canScroll && !autoScrollRunning) {
                autoScrollRunning = true
                lastAutoScrollFrameNanos = 0L
                scrollRemainderPx = 0f
                cancelCapsuleDwell(animate = false)
                updateDockHoverRipple(null)
                activeTarget?.let { prev ->
                    applySlotRestingStyle(prev)
                }
                activeTarget = null
                refreshDragMotionOffsetsIfDragging()
                choreographer.postFrameCallback(autoScrollFrameCallback)
            } else if (!canScroll) {
                stopAutoScroll()
            }
        }

        fun updateHover(rawX: Float, rawY: Float, fromAutoScroll: Boolean = false) {
            lastHoverRawX = rawX
            lastHoverRawY = rawY
            if (allowSmartSideSwitch && !fromAutoScroll) {
                val thresholdPx = dp(20).toFloat()
                val multiCapture = isMultiCaptureProvider()
                val nextSide = SmartHoldSideResolver.resolveNextSide(
                    currentSide = if (dockExpanded) side else null,
                    rawX = rawX,
                    anchorX = smartAnchorX,
                    screenW = screenWidthPx,
                    dragThresholdPx = thresholdPx,
                    isMultiCapture = multiCapture
                )
                if (nextSide != null && (!dockExpanded || nextSide != side)) {
                    onSmartSideChanged(nextSide)
                } else if (nextSide == null && dockExpanded && multiCapture && !capsule.isShowing && !isHoveringDock) {
                    onSmartSideCollapsed()
                }
            }
            if (!dockExpanded) {
                return
            }
            if (capsule.isShowing) {
                val zone = capsule.updatePointer(rawX, rawY)
                when (zone) {
                    SecondaryCapsuleLayout.PointerZone.INSIDE_BUBBLE,
                    SecondaryCapsuleLayout.PointerZone.IN_BRIDGE,
                    SecondaryCapsuleLayout.PointerZone.ON_TRIGGER -> {
                        if (exitDebounceScheduled) {
                            mainHandler.removeCallbacks(capsuleExitDebounceRunnable)
                            exitDebounceScheduled = false
                        }
                        return
                    }
                    SecondaryCapsuleLayout.PointerZone.OUTSIDE -> {
                        val farFromDock = !isInDockColumn(rawX) &&
                            kotlin.math.abs(rawX - (dockLoc[0] + dockCard.width / 2f)) > dp(260)
                        if (farFromDock) {
                            cancelCapsuleDwell(animate = true)
                        } else {
                            if (!exitDebounceScheduled) {
                                exitDebounceScheduled = true
                                mainHandler.postDelayed(capsuleExitDebounceRunnable, CAPSULE_EXIT_DEBOUNCE_MS)
                            }
                            return
                        }
                    }
                }
            }
            val inColumn = isInDockColumn(rawX)
            val willAutoScroll = inColumn && computeAutoScrollVelocityPxPerSec(rawY) != 0f
            val hit = if (inColumn && !(autoScrollRunning && willAutoScroll)) findHitTargetInColumn(rawY) else null
            val nowHovering = hit != null || willAutoScroll

            if (nowHovering != isHoveringDock) {
                isHoveringDock = nowHovering
                if (dragDialog.isShowing) {
                    val hoverInterp = OverlayDesignTokens.effectsHoverInterpolator()
                    if (isWindowGlass) {
                        dragDialog.window?.let { win ->
                            val targetScale = if (nowHovering) 0.88f else 1f
                            val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
                            scaleTarget.resetPivot()
                            animateViewScaleSpring(
                                scaleTarget,
                                targetScale,
                                OverlayDesignTokens.SPRING_PHYSICS_SPATIAL_SNAPPY
                            )
                            transferStationController.animateMultiCollectBackStackScale(targetScale, OverlayDesignTokens.HOVER_MS)
                            val curAlpha = win.attributes.alpha
                            val targetAlpha = if (nowHovering) 0.90f else 1f
                            if (abs(curAlpha - targetAlpha) > 0.01f) {
                                animateDialogWindow(
                                    dialog = dragDialog,
                                    fromX = null,
                                    toX = null,
                                    fromAlpha = curAlpha,
                                    toAlpha = targetAlpha,
                                    durationMs = OverlayDesignTokens.HOVER_MS,
                                    interpolator = hoverInterp
                                )
                            }
                        }
                    } else {
                        val targetScale = if (nowHovering) 0.78f else 1.05f
                        animateViewScaleSpring(
                            dragContent,
                            targetScale,
                            OverlayDesignTokens.SPRING_PHYSICS_SPATIAL_SNAPPY
                        )
                        transferStationController.animateMultiCollectBackStackScale(targetScale, OverlayDesignTokens.HOVER_MS)
                    }
                }
            }

            if (hit !== activeTarget) {
                cancelCapsuleDwell()
                activeTarget?.let { prev ->
                    applySlotRestingStyle(prev)
                }
                activeTarget = hit
                scheduleCapsuleDwell(hit)
                updateDockHoverRipple(hit)
                if (hit != null) {
                    applySlotHoverStyle(hit)
                    OverlayDesignTokens.performHaptic(dockCard, OverlayDesignTokens.HapticTier.TICK)
                }
            }

            if (!fromAutoScroll) {
                ensureAutoScrollState(inColumn = inColumn, canScroll = willAutoScroll)
            }
        }

        private fun cancelCapsuleDwell(animate: Boolean = true, resetCopyMorph: Boolean = true) {
            mainHandler.removeCallbacks(dwellRunnable)
            mainHandler.removeCallbacks(copyMorphRunnable)
            mainHandler.removeCallbacks(capsuleExitDebounceRunnable)
            exitDebounceScheduled = false
            cancelPendingDwellRing()
            cancelDwellRing(dwellTarget, animate = animate)
            cancelDwellRing(copyMorphTarget, animate = animate)
            val prevOwned = capsuleOwnedTarget
            capsuleOwnedTarget = null
            if (prevOwned != null) {
                if (prevOwned === activeTarget) {
                    applySlotHoverStyle(prevOwned, ownedByCapsule = false)
                } else {
                    applySlotRestingStyle(prevOwned)
                }
            }
            dwellTarget = null
            dwellElapsed = false
            copyMorphTarget = null
            if (copyArmedForStash) {
                copyArmedForStash = false
                if (resetCopyMorph) {
                    onCopyStashMorphChanged(false, animate)
                }
            }
            capsule.dismiss(animate = animate)
        }

        private fun scheduleCapsuleDwell(target: DockTarget?) {
            if (target == null) return
            if (SecondaryActions.isCopyRule(target.match.rule)) {
                if (isImmediateCopyStash(target)) {
                    copyMorphTarget = target
                    copyArmedForStash = true
                    onCopyStashMorphChanged(true, true)
                } else if (canMorphCopyToStash(target)) {
                    copyMorphTarget = target
                    copyArmedForStash = false
                    scheduleDwellRing(target, CAPSULE_DWELL_MS)
                    mainHandler.postDelayed(copyMorphRunnable, CAPSULE_DWELL_MS)
                }
                return
            }
            if (target.isPinned) return
            if (!supportsDwellFor(target)) return
            dwellTarget = target
            dwellElapsed = false
            scheduleDwellRing(target, CAPSULE_DWELL_MS)
            mainHandler.postDelayed(dwellRunnable, CAPSULE_DWELL_MS)
        }

        private fun showCapsuleForActive() {
            val target = dwellTarget ?: return
            if (dismissing || activeCapsule !== capsule || activeTarget !== target) return
            val actions = subActionsFor(target)
            if (actions.isEmpty()) {
                cancelDwellRing(target, animate = true)
                return
            }
            completeDwellRing(target)
            dockCard.getLocationOnScreen(dockLoc)
            target.view.getLocationOnScreen(targetLoc)
            val triggerBounds = SecondaryCapsuleLayout.RectBounds(
                left = targetLoc[0],
                top = targetLoc[1],
                right = targetLoc[0] + target.view.width,
                bottom = targetLoc[1] + target.view.height
            )
            capsuleOwnedTarget = target
            applySlotHoverStyle(target, ownedByCapsule = true)
            capsule.show(
                actions = actions,
                slotCenterY = targetLoc[1] + target.view.height / 2,
                triggerRect = triggerBounds,
                dockLeft = dockLoc[0],
                dockRight = dockLoc[0] + dockCard.width,
                capsuleOnLeft = side == PortalSide.RIGHT,
                defaultSelectFirst = SecondaryActions.isCopyRule(target.match.rule),
                onRevealed = {
                    if (!dismissing && activeCapsule === capsule) {
                        OverlayDesignTokens.performHaptic(dockCard, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                    }
                }
            )
            refreshDragMotionOffsetsIfDragging()
        }

        private fun updateDockHoverRipple(active: DockTarget?) {
            val nextView = active?.view
            val prevView = hoveredRippleView
            if (prevView === nextView) return
            val reducedMotion = OverlayDesignTokens.isReducedMotion()
            if (prevView != null) {
                cancelViewSprings(prevView)
                prevView.animate().cancel()
                if (reducedMotion) {
                    prevView.scaleX = 1f
                    prevView.scaleY = 1f
                    prevView.translationX = 0f
                    prevView.translationZ = 0f
                } else {
                    prevView.animate()
                        .setStartDelay(0L)
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationX(0f)
                        .translationZ(0f)
                        .setDuration(OverlayDesignTokens.HOVER_MS)
                        .setInterpolator(OverlayDesignTokens.effectsHoverInterpolator())
                        .start()
                }
            }
            hoveredRippleView = nextView
            if (active != null && nextView != null) {
                val inwardDir = if (side == PortalSide.LEFT) 1f else -1f
                val activeZ = if (active.isPinned) 0f else appHoverElevationPx
                val activeNudge = if (active.isPinned) 0f else dp(2).toFloat() * inwardDir
                cancelViewSprings(nextView)
                nextView.animate().cancel()
                if (reducedMotion) {
                    nextView.scaleX = 1.10f
                    nextView.scaleY = 1.10f
                    nextView.translationX = activeNudge
                    nextView.translationZ = activeZ
                } else {
                    nextView.animate()
                        .setStartDelay(0L)
                        .scaleX(1.10f)
                        .scaleY(1.10f)
                        .translationX(activeNudge)
                        .translationZ(activeZ)
                        .setDuration(OverlayDesignTokens.HOVER_MS)
                        .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                        .start()
                }
            }
        }

        private fun dropOnTarget(target: DockTarget) {
            val sub = releasedSub
            val subCenter = releasedSubCenter
            val stashCopy = releasedAsCopyStash || isImmediateCopyStash(target)
            releasedSub = null
            releasedSubCenter = null
            releasedAsCopyStash = false
            when {
                stashCopy && SecondaryActions.isCopyRule(target.match.rule) -> onCopyStashDrop(target)
                sub != null -> onSubAction(sub, subCenter)
                else -> onDropTarget(target)
            }
        }

        private fun animateSlotHighlightStyle(
            view: View,
            targetFill: Int,
            targetStroke: Int
        ) {
            val bg = view.background as? GradientDrawable ?: return
            val fromFill = slotFillColors[view] ?: Color.TRANSPARENT
            val fromStroke = slotStrokeColors[view] ?: Color.TRANSPARENT
            slotStyleAnims.remove(view)?.cancel()
            if (fromFill == targetFill && fromStroke == targetStroke) {
                bg.setColor(targetFill)
                bg.setStroke(if (Color.alpha(targetStroke) > 0) slotStrokeWidthPx else 0, targetStroke)
                return
            }
            if (!view.isAttachedToWindow) {
                slotFillColors[view] = targetFill
                slotStrokeColors[view] = targetStroke
                bg.setColor(targetFill)
                bg.setStroke(if (Color.alpha(targetStroke) > 0) slotStrokeWidthPx else 0, targetStroke)
                return
            }
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = OverlayDesignTokens.HOVER_MS
                interpolator = OverlayDesignTokens.effectsHoverInterpolator()
                addUpdateListener { a ->
                    val frac = a.animatedFraction
                    val curFill = slotArgbEvaluator.evaluate(frac, fromFill, targetFill) as Int
                    val curStroke = slotArgbEvaluator.evaluate(frac, fromStroke, targetStroke) as Int
                    slotFillColors[view] = curFill
                    slotStrokeColors[view] = curStroke
                    bg.setColor(curFill)
                    bg.setStroke(if (Color.alpha(curStroke) > 0) slotStrokeWidthPx else 0, curStroke)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (slotStyleAnims[view] === animation) {
                            slotStyleAnims.remove(view)
                        }
                    }
                })
                start()
            }
            slotStyleAnims[view] = anim
        }

        private fun applySlotRestingStyle(slot: DockTarget) {
            animateSlotHighlightStyle(slot.highlightView, Color.TRANSPARENT, Color.TRANSPARENT)
        }

        private fun applySlotHoverStyle(slot: DockTarget, ownedByCapsule: Boolean = false) {
            when {
                slot.isPinned -> animateSlotHighlightStyle(slot.highlightView, pinnedHoverColor, pinnedHoverStrokeColor)
                ownedByCapsule -> animateSlotHighlightStyle(slot.highlightView, ownedHoverColor, ownedHoverStrokeColor)
                else -> animateSlotHighlightStyle(slot.highlightView, Color.TRANSPARENT, Color.TRANSPARENT)
            }
        }

        fun finishDrag(isUp: Boolean) {
            stopAutoScroll()
            val target = activeTarget
            clearActive()
            if (target != null && isUp) {
                dropOnTarget(target)
            } else {
                animateAndDismiss(dragContent, backdrop)
            }
        }

        private fun clearActive() {
            stopAutoScroll()
            slotStyleAnims.values.toList().forEach { it.cancel() }
            slotStyleAnims.clear()
            releasedSub = capsule.highlighted
            releasedSubCenter = capsule.highlightedChipScreenCenter()
            releasedAsCopyStash = copyArmedForStash
            cancelCapsuleDwell(animate = !releasedAsCopyStash, resetCopyMorph = !releasedAsCopyStash)
            clearAllDwellRings(animate = false)
            activeTarget?.let { prev ->
                applySlotRestingStyle(prev)
            }
            updateDockHoverRipple(null)
            activeTarget = null
            isHoveringDock = false
            refreshDragMotionOffsetsIfDragging()
        }

        private fun findHitTargetInColumn(rawY: Float): DockTarget? {
            val bottomPad = if (hasPinnedZone) dp(12) else dp(10)
            if (rawY < dockLoc[1] - dp(10) || rawY > dockLoc[1] + dockCard.height + bottomPad) return null

            dockScroll.getLocationOnScreen(scrollLoc)
            val scrollTop = scrollLoc[1].toFloat()
            val scrollBottom = (scrollLoc[1] + dockScroll.height).toFloat()
            val baseOffsetY = scrollTop + iconListLayout.top - dockScroll.scrollY
            val visTop = scrollTop - dp(6)
            val visBottom = scrollBottom + dp(4)
            val inPinnedRegion = hasPinnedZone && rawY >= scrollBottom

            var bestTarget: DockTarget? = null
            var bestScore = Float.MAX_VALUE
            var bestRawDist = Float.MAX_VALUE
            for (target in dockTargets) {
                val visualCenterY = if (target.isPinned) {
                    if (!inPinnedRegion && rawY < scrollBottom - dp(4)) continue
                    target.view.getLocationOnScreen(targetLoc)
                    targetLoc[1] + target.view.height / 2f
                } else {
                    if (inPinnedRegion) continue
                    val cy = baseOffsetY + target.view.top + target.view.height / 2f
                    if (cy < visTop || cy > visBottom) continue
                    cy
                }
                val rawDist = kotlin.math.abs(rawY - visualCenterY)
                val score = if (target === activeTarget) rawDist - dp(4) else rawDist
                if (score < bestScore) {
                    bestScore = score
                    bestTarget = target
                    bestRawDist = rawDist
                }
            }
            val chosen = bestTarget ?: return null
            val maxDist = chosen.view.height / 2f + dp(10)
            return if (bestRawDist <= maxDist) chosen else null
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isHoldingCard = true
                    resetDragMotionOffsets()
                    activePointerCallback = null
                    setPointerSessionActive(false)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    downWindowX = dragDialog.window?.attributes?.x ?: 0
                    downWindowY = dragDialog.window?.attributes?.y ?: 0
                    if (!dockExpanded) {
                        resetSmartAnchor(event.rawX)
                    }
                    movedDuringTouch = false
                    if (!isWindowGlass) {
                        animateViewScaleSpring(
                            dragContent,
                            1.05f,
                            OverlayDesignTokens.SPRING_PHYSICS_SPATIAL_SNAPPY
                        )
                        transferStationController.animateMultiCollectBackStackScale(1.05f, OverlayDesignTokens.HOVER_MS)
                    } else {
                        dragDialog.window?.let { win ->
                            val st = HyperMaterialHelper.resolveScaleTargetView(win)
                            st.resetPivot()
                            animateViewScaleSpring(
                                st,
                                1.04f,
                                OverlayDesignTokens.SPRING_PHYSICS_SPATIAL_SNAPPY
                            )
                        }
                        transferStationController.animateMultiCollectBackStackScale(1.04f, OverlayDesignTokens.HOVER_MS)
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    if (!movedDuringTouch && hypot(event.rawX - downRawX, event.rawY - downRawY) > touchSlop) {
                        movedDuringTouch = true
                        dragCardActivelyDragging = true
                    }
                    val targetX = (downWindowX + (event.rawX - downRawX)).roundToInt()
                    val targetY = (downWindowY + (event.rawY - downRawY)).roundToInt()
                    scheduleDragFrame(
                        dialog = dragDialog,
                        targetX = targetX,
                        targetY = targetY,
                        hoverRawX = event.rawX,
                        hoverRawY = event.rawY
                    ) { hx, hy ->
                        updateHover(hx, hy)
                    }
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isHoldingCard = false
                    settleDragCardTilt()
                    cancelPendingDragFrame()
                    resetDragMotionOffsets()
                    stopAutoScroll()
                    if (event.actionMasked == MotionEvent.ACTION_UP && movedDuringTouch) {
                        updateHover(event.rawX, event.rawY, fromAutoScroll = true)
                    }
                    val target = activeTarget
                    clearActive()
                    if (target != null && event.actionMasked == MotionEvent.ACTION_UP) {
                        dropOnTarget(target)
                    } else if (movedDuringTouch) {
                        animateAndDismiss(dragContent, backdrop)
                    } else {
                        if (event.actionMasked == MotionEvent.ACTION_UP &&
                            !hasActiveTarget() &&
                            activeTopHint != null &&
                            activeTopHint?.kind != TopHintKind.QUICK_TRANSLATION &&
                            topHintDialog?.isShowing == true
                        ) {
                            promoteTopHintToLingering()
                        }
                        if (!isWindowGlass) {
                            animateViewScaleSpring(
                                dragContent,
                                1f,
                                OverlayDesignTokens.SPRING_PHYSICS_CRITICALLY_DAMPED
                            )
                            transferStationController.animateMultiCollectBackStackScale(1f, OverlayDesignTokens.REFLOW_MS)
                        } else {
                            dragDialog.window?.let { win ->
                                val st = HyperMaterialHelper.resolveScaleTargetView(win)
                                animateViewScaleSpring(
                                    st,
                                    1f,
                                    OverlayDesignTokens.SPRING_PHYSICS_CRITICALLY_DAMPED
                                )
                            }
                            transferStationController.animateMultiCollectBackStackScale(1f, OverlayDesignTokens.REFLOW_MS)
                        }
                    }
                    return true
                }
            }
            return false
        }
    }

    private fun animateAndDismiss(
        dragContent: View?,
        backdrop: View?
    ) {
        if (dismissing) return
        cancelPendingDragFrame()
        uninstallOverlaySystemGuards()
        dismissing = true
        activeAutoScrollStop?.invoke()
        activeAutoScrollStop = null
        setPointerSessionActive(false)
        activePointerCallback = null
        syncOverlayBackInterceptState(forceActive = false)

        activeCapsule?.dismiss(animate = true)
        bigBangController?.let { bb ->
            closingBigBangControllers += bb
            bb.animateOut(145L)
        }
        bigBangController = null
        transferStationController.animatePanelOut(OverlayDesignTokens.PANEL_EXIT_MS)
        fadeOutTopHintDialog(130L)

        val exitInterp = OverlayDesignTokens.effectsExitInterpolator()
        if (OverlayDesignTokens.isReducedMotion()) {
            dismissOverlayImmediate(preserveLingeringHint = lingeringHintDialog != null)
            return
        }
        val exitMs = OverlayDesignTokens.PANEL_EXIT_MS
        val driftY = dp(12).toFloat()
        if (dragIsWindowGlass) {
            dragDialog?.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) }?.let { st ->
                cancelViewSprings(st)
                st.animate().cancel()
                st.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                st.animate()
                    .setStartDelay(0L)
                    .scaleX(0.80f)
                    .scaleY(0.80f)
                    .translationY(driftY)
                    .setDuration(exitMs)
                    .setInterpolator(exitInterp)
                    .start()
            }
            transferStationController.animateMultiCollectBackStackExit(
                targetScale = 0.80f,
                targetAlpha = 0f,
                durationMs = exitMs
            )
        } else {
            dragContent?.let { cancelViewSprings(it) }
            dragContent?.animate()?.cancel()
            dragContent?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            dragContent?.animate()
                ?.setStartDelay(0L)
                ?.scaleX(0.76f)
                ?.scaleY(0.76f)
                ?.translationY(driftY)
                ?.setDuration(exitMs)
                ?.setInterpolator(exitInterp)
                ?.start()
            transferStationController.animateMultiCollectBackStackExit(
                targetScale = 0.76f,
                targetAlpha = 0f,
                durationMs = exitMs
            )
        }

        dragDialog?.let { dlg ->
            val curAlpha = dlg.window?.attributes?.alpha ?: 1f
            animateDialogWindow(dlg, null, null, curAlpha, 0f, exitMs, exitInterp)
        }

        backdrop?.animate()
            ?.setStartDelay(0L)
            ?.alpha(0f)
            ?.setDuration(exitMs)
            ?.setInterpolator(exitInterp)
            ?.start()

        val dDlg = dockDialog
        if (dDlg != null && dDlg.isShowing) {
            val curX = dDlg.window?.attributes?.x ?: dp(11)
            val curAlpha = dDlg.window?.attributes?.alpha ?: 1f
            animateDialogWindow(
                dialog = dDlg,
                fromX = curX,
                toX = -dp(80),
                fromAlpha = curAlpha,
                toAlpha = 0f,
                durationMs = exitMs,
                interpolator = exitInterp
            ) {
                dismissOverlayImmediate(preserveLingeringHint = lingeringHintDialog != null)
            }
        } else {
            val preserveHint = lingeringHintDialog != null
            pendingDismissFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
            val fallbackRun = Runnable {
                pendingDismissFallbackRunnable = null
                dismissOverlayImmediate(preserveLingeringHint = preserveHint)
            }
            pendingDismissFallbackRunnable = fallbackRun
            mainHandler.postDelayed(fallbackRun, exitMs + 20L)
        }
    }

    private fun setPointerSessionActive(
        active: Boolean,
        pilfer: Boolean = true,
        requireFingerDown: Boolean = false,
        force: Boolean = false,
        preferTransferToCard: Boolean = false,
        targetPkg: String = "",
        touchX: Float = -1f,
        touchY: Float = -1f
    ) {
        updateBackdropTouchable(touchable = !active)
        if (!force && active == pointerSessionActive && (!active || pilfer == pointerSessionPilfered)) return
        pointerSessionActive = active
        pointerSessionPilfered = active && pilfer
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_POINTER_SESSION).apply {
                setPackage(appContext.packageName)
                putExtra("active", active)
                putExtra("pilfer", pilfer)
                putExtra("require_finger_down", requireFingerDown)
                putExtra("prefer_transfer_to_card", preferTransferToCard)
                if (targetPkg.isNotBlank()) {
                    putExtra("target_pkg", targetPkg)
                }
                if (touchX >= 0f && touchY >= 0f) {
                    putExtra("touch_x", touchX)
                    putExtra("touch_y", touchY)
                }
                if (active) {
                    putExtra("messenger", pointerMessenger)
                }
            }
            appContext.sendBroadcast(intent)
        }
    }

    private fun computeImageFrameTargetSize(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
        val maxSide = dp(108)
        val safeW = srcWidth.coerceAtLeast(1)
        val safeH = srcHeight.coerceAtLeast(1)
        val ratio = safeW.toFloat() / safeH.toFloat()
        val targetW = if (ratio >= 1f) maxSide else (maxSide * ratio).toInt().coerceAtLeast(dp(64))
        val targetH = if (ratio >= 1f) (maxSide / ratio).toInt().coerceAtLeast(dp(64)) else maxSide
        return targetW to targetH
    }

    private fun attachMediaBadgeIfNeeded(
        cardView: View,
        label: String,
        badgeTag: String,
        isDark: Boolean = isSystemDarkMode()
    ) {
        val host = cardView as? ViewGroup ?: return
        val conflictingTag = when (badgeTag) {
            BADGE_TAG_LIVE_PHOTO -> BADGE_TAG_GIF
            BADGE_TAG_GIF -> BADGE_TAG_LIVE_PHOTO
            else -> null
        }
        if (conflictingTag != null) {
            host.findViewWithTag<View>(conflictingTag)?.let { host.removeView(it) }
        }
        val style = HyperMaterialHelper.createMediaBadgeStyle(appContext, dp(10).toFloat(), isDark)
        val existing = host.findViewWithTag<TextView>(badgeTag)
        if (existing != null) {
            existing.text = label
            existing.background = style.background
            existing.setTextColor(style.textColor)
            existing.setShadowLayer(dp(2).toFloat(), 0f, 0f, style.shadowColor)
            return
        }
        val badge = TextView(appContext).apply {
            tag = badgeTag
            text = label
            setTextColor(style.textColor)
            setShadowLayer(dp(2).toFloat(), 0f, 0f, style.shadowColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = style.background
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = dp(8)
                topMargin = dp(8)
            }
        }
        badge.alpha = 0f
        badge.scaleX = 0.85f
        badge.scaleY = 0.85f
        host.addView(badge)
        badge.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
            .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
            .start()
    }

    private fun attachLivePhotoBadgeIfNeeded(cardView: View, isDark: Boolean = isSystemDarkMode()) {
        attachMediaBadgeIfNeeded(cardView, label = "实况", badgeTag = BADGE_TAG_LIVE_PHOTO, isDark = isDark)
    }

    private fun attachGifBadgeIfNeeded(cardView: View, isDark: Boolean = isSystemDarkMode()) {
        attachMediaBadgeIfNeeded(cardView, label = "GIF", badgeTag = BADGE_TAG_GIF, isDark = isDark)
    }

    private fun buildLiftedPayloadView(payload: PortalPayload, isDark: Boolean): LiftedPayloadViews {
        val imagePath = payload.imagePath?.takeIf { it.isNotBlank() }
        if (imagePath != null) {
            val initW = if (payload.contentRight > payload.contentLeft) {
                payload.contentRight - payload.contentLeft
            } else {
                dp(108)
            }
            val initH = if (payload.contentBottom > payload.contentTop) {
                payload.contentBottom - payload.contentTop
            } else {
                dp(108)
            }
            val pad = dp(20)
            var imgViewRef: ImageView? = null
            val views = buildImageFramePayloadView(isDark, initW, initH) { img ->
                imgViewRef = img
                activeDragImageView = img
                img.setBackgroundColor(Color.parseColor(if (isDark) "#26FFFFFF" else "#14000000"))
            }
            val fileName = imagePath.substringAfterLast('/').substringAfterLast('\\')
            when (resolveMediaBadgeTag(payload.type, fileName)) {
                BADGE_TAG_LIVE_PHOTO -> attachLivePhotoBadgeIfNeeded(views.cardView, isDark = isDark)
                BADGE_TAG_GIF -> attachGifBadgeIfNeeded(views.cardView, isDark = isDark)
            }

            val sessionTok = overlaySessionToken
            val reqDimPx = dp(140)
            controllerScope.launch {
                val decoded = withContext(Dispatchers.IO) {
                    val file = File(imagePath)
                    if (!file.isFile || file.length() <= 0L) return@withContext null
                    val fmt = GallerySaver.detectFileFormat(file)
                    val isAnim = payload.type == PayloadType.GIF || fmt.isAnimated
                    val anim = if (isAnim) decodeAnimatedPreview(imagePath, reqDimPx) else null
                    val bmp = if (anim == null) decodeThumbnail(imagePath, reqDimPx) else null
                    Triple(fmt, anim, bmp)
                } ?: return@launch

                val isStale = dismissing ||
                    overlaySessionToken != sessionTok ||
                    activeDragCard !== views.cardView ||
                    bigBangController != null
                if (isStale) {
                    decoded.second?.first?.stop()
                    decoded.third?.let { if (!it.isRecycled) it.recycle() }
                    return@launch
                }
                val imgView = imgViewRef ?: run {
                    decoded.second?.first?.stop()
                    decoded.third?.let { if (!it.isRecycled) it.recycle() }
                    return@launch
                }
                val (fmt, animPreview, thumbBitmap) = decoded
                val decodedW: Int
                val decodedH: Int
                if (animPreview != null) {
                    val (animDrawable, rawW, rawH) = animPreview
                    activeAnimatedDrawable?.stop()
                    activeAnimatedDrawable = animDrawable
                    animDrawable.start()
                    imgView.background = null
                    imgView.setImageDrawable(animDrawable)
                    attachGifBadgeIfNeeded(views.cardView, isDark = isDark)
                    decodedW = rawW
                    decodedH = rawH
                } else if (thumbBitmap != null && !thumbBitmap.isRecycled) {
                    imgView.background = null
                    imgView.setImageBitmap(thumbBitmap)
                    if (!OverlayDesignTokens.isReducedMotion() && imgView.isAttachedToWindow) {
                        imgView.alpha = 0.25f
                        imgView.animate()
                            .alpha(1f)
                            .setDuration(110L)
                            .setInterpolator(OverlayDesignTokens.effectsEnterInterpolator())
                            .start()
                    }
                    decodedW = thumbBitmap.width
                    decodedH = thumbBitmap.height
                    when (
                        resolveMediaBadgeTag(
                            payloadType = payload.type,
                            fileName = fileName,
                            isLivePhotoFormat = fmt.isLivePhoto,
                            isAnimatedFormat = fmt.isAnimated
                        )
                    ) {
                        BADGE_TAG_LIVE_PHOTO -> attachLivePhotoBadgeIfNeeded(views.cardView, isDark = isDark)
                        BADGE_TAG_GIF -> attachGifBadgeIfNeeded(views.cardView, isDark = isDark)
                    }
                } else {
                    return@launch
                }

                val (targetW, targetH) = computeImageFrameTargetSize(decodedW, decodedH)
                val frameLp = views.cardView.layoutParams
                if (frameLp != null && (frameLp.width != targetW || frameLp.height != targetH)) {
                    frameLp.width = targetW
                    frameLp.height = targetH
                    views.cardView.layoutParams = frameLp
                    views.haloView?.layoutParams?.let { haloLp ->
                        haloLp.width = targetW + pad * 2
                        haloLp.height = targetH + pad * 2
                        (haloLp as? FrameLayout.LayoutParams)?.let { flp ->
                            flp.leftMargin = -pad
                            flp.topMargin = -pad
                        }
                        views.haloView.layoutParams = haloLp
                    }
                    activeVisibleCardW = targetW
                    activeVisibleCardH = targetH
                    activeDragCardW = targetW + pad * 2
                    activeDragCardH = targetH + pad * 2
                    views.rootView.requestLayout()
                }
            }
            return views
        }

        val textView = TextView(appContext).apply {
            text = payload.text.trim().ifBlank { "拖拽到侧边图标" }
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
            setPadding(dp(15), dp(11), dp(15), dp(11))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val textHalo = GlowHaloView(appContext).apply {
            compact = true
            cornerRadiusPx = dp(18).toFloat()
            haloInsetPx = 0.6f * appContext.resources.displayMetrics.density
            layoutParams = FrameLayout.LayoutParams(0, 0)
            enableAmbient(0.68f)
        }
        // Measure strictly from textView so Dialog WRAP_CONTENT never expands to full screen.
        val textCard = object : FrameLayout(appContext) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                measureChild(textView, widthMeasureSpec, heightMeasureSpec)
                val w = textView.measuredWidth
                val h = textView.measuredHeight
                textHalo.measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
                )
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    if (child !== textView && child !== textHalo && child.visibility != View.GONE) {
                        measureChildWithMargins(
                            child,
                            MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST),
                            0,
                            MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST),
                            0
                        )
                    }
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
        return LiftedPayloadViews(
            rootView = textCard,
            cardView = textCard,
            isWindowGlass = true,
            haloView = textHalo,
            textView = textView
        )
    }

    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, cappedSpec)
        }
    }

    private fun isSystemDarkMode(): Boolean {
        val mask = appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    private fun loadCachedRuleIconBitmap(rule: RouteRule): Bitmap {
        val key = BuiltInRuleIcons.cacheKey(appContext, rule)
        roundedIconCache[key]?.let { cached ->
            if (!cached.isRecycled) return cached
        }
        val sizePx = dp(48).coerceAtLeast(1)
        val out = BuiltInRuleIcons.loadRoundedIcon(appContext, rule, sizePx)
        if (roundedIconCache.size >= 64) {
            roundedIconCache.clear()
        }
        roundedIconCache[key] = out
        return out
    }

    private fun buildImageFramePayloadView(
        isDark: Boolean,
        srcWidth: Int,
        srcHeight: Int,
        bindImage: (ImageView) -> Unit
    ): LiftedPayloadViews {
        val pad = dp(20)
        val wrapper = FrameLayout(appContext).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(pad, pad, pad, pad)
        }
        val (targetW, targetH) = computeImageFrameTargetSize(srcWidth, srcHeight)

        val frameRadius = dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat()
        val frame = FrameLayout(appContext).apply {
            layoutParams = FrameLayout.LayoutParams(targetW, targetH)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = frameRadius
            }
            foreground = HyperMaterialHelper.createCardBorderDrawable(appContext, frameRadius, isDark)
            elevation = dp(7).toFloat()
            clipChildren = false
            clipToPadding = false
            outlineAmbientShadowColor = Color.parseColor(if (isDark) "#33000000" else "#1F000000")
            outlineSpotShadowColor = Color.parseColor(if (isDark) "#40000000" else "#2E000000")
        }
        val img = ImageView(appContext).apply {
            bindImage(this)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, frameRadius)
                }
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val halo = GlowHaloView(appContext).apply {
            cornerRadiusPx = dp(18).toFloat()
            haloInsetPx = pad.toFloat()
            layoutParams = FrameLayout.LayoutParams(targetW + pad * 2, targetH + pad * 2).apply {
                leftMargin = -pad
                topMargin = -pad
            }
            enableAmbient(0.75f)
        }
        frame.addView(halo)
        frame.addView(img)
        wrapper.addView(frame)
        return LiftedPayloadViews(rootView = wrapper, cardView = frame, isWindowGlass = false, haloView = halo)
    }

    private fun decodeAnimatedPreview(
        path: String,
        maxDimPx: Int
    ): Triple<AnimatedImageDrawable, Int, Int>? {
        return runCatching {
            val file = File(path)
            if (!file.exists()) return null
            var decodedW = maxDimPx
            var decodedH = maxDimPx
            val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
                val w = info.size.width.coerceAtLeast(1)
                val h = info.size.height.coerceAtLeast(1)
                val scale = minOf(1f, maxDimPx.toFloat() / maxOf(w, h).toFloat())
                decodedW = (w * scale).roundToInt().coerceAtLeast(1)
                decodedH = (h * scale).roundToInt().coerceAtLeast(1)
                decoder.setTargetSize(decodedW, decodedH)
            }
            if (drawable is AnimatedImageDrawable) {
                Triple(drawable, decodedW, decodedH)
            } else {
                null
            }
        }.getOrNull()
    }

    private fun decodeThumbnail(path: String, reqWidth: Int): Bitmap? {
        return runCatching {
            val file = File(path)
            if (!file.exists()) return null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            val sample = computeThumbnailSampleSize(opts.outWidth, opts.outHeight, reqWidth)
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeFile(path, decodeOpts) ?: return null
            val maxEdge = maxOf(decoded.width, decoded.height)
            if (maxEdge > THUMB_MAX_TEXTURE_DIM_PX) {
                val scale = THUMB_MAX_TEXTURE_DIM_PX.toFloat() / maxEdge.toFloat()
                val scaledW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
                val scaledH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, scaledW, scaledH, true)
                if (scaled !== decoded) decoded.recycle()
                scaled
            } else {
                decoded
            }
        }.getOrNull()
    }

    @Volatile
    private var pkgScanInFlight: Boolean = false

    private fun getInstalledPackagesCached(): Set<String> {
        val now = System.currentTimeMillis()
        val cached = cachedInstalledPkgs
        if (cached.isNotEmpty()) {
            if (now - lastPkgScanMs >= 60_000L && !pkgScanInFlight) {
                pkgScanInFlight = true
                controllerScope.launch(Dispatchers.IO) {
                    try {
                        val refreshed = runCatching {
                            appContext.packageManager.getInstalledApplications(0).map { it.packageName }.toSet()
                        }.getOrNull()
                        if (!refreshed.isNullOrEmpty()) {
                            cachedInstalledPkgs = refreshed
                            lastPkgScanMs = System.currentTimeMillis()
                        }
                    } finally {
                        pkgScanInFlight = false
                    }
                }
            }
            return cached
        }
        cachedInstalledPkgs = runCatching {
            appContext.packageManager.getInstalledApplications(0).map { it.packageName }.toSet()
        }.getOrDefault(emptySet())
        lastPkgScanMs = now
        return cachedInstalledPkgs
    }

    private fun installOverlaySystemGuards(sourcePackage: String) {
        uninstallOverlaySystemGuards()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == Intent.ACTION_SCREEN_OFF) {
                    dismissOverlayImmediate()
                } else if (action == Intent.ACTION_USER_PRESENT ||
                    action == Intent.ACTION_CLOSE_SYSTEM_DIALOGS ||
                    action == "miui.intent.action.SCREENSHOT_TAKEN" ||
                    action == "com.miui.screenshot.ACTION_SCREENSHOT"
                ) {
                    animateAndDismiss(activeDragCard, backdropView)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            @Suppress("DEPRECATION")
            addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            addAction("miui.intent.action.SCREENSHOT_TAKEN")
            addAction("com.miui.screenshot.ACTION_SCREENSHOT")
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(receiver, filter)
            }
            systemDismissReceiver = receiver
        }

        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (dismissing) return
                // Ignore media store noise right when the overlay was just summoned (e.g. screenshot capture).
                if (SystemClock.uptimeMillis() - overlayShownAtUptimeMs < 400L) return
                animateAndDismiss(activeDragCard, backdropView)
            }
        }
        runCatching {
            appContext.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            screenshotObserver = observer
        }

        overlayGuardJob = controllerScope.launch {
            val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val usageStatsManager = appContext.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            val canQueryUsage = usageStatsManager != null && hasUsageStatsPermission()
            var baselinePkg = sourcePackage.trim().takeIf { it.isNotEmpty() && it != appContext.packageName }
            var lastEventQueryMs = System.currentTimeMillis()

            while (!dismissing && (
                dockDialog != null ||
                    bigBangController != null ||
                    backdropView != null ||
                    transferStationController.isPanelOpen ||
                    isCharging ||
                    chargingView != null
                )
            ) {
                delay(280L)
                if (dismissing) break

                val screenOff = powerManager != null && !powerManager.isInteractive
                val locked = keyguardManager != null && keyguardManager.isKeyguardLocked
                if (screenOff) {
                    dismissOverlayImmediate()
                    break
                }
                if (locked) {
                    animateAndDismiss(activeDragCard, backdropView)
                    break
                }

                if (canQueryUsage && usageStatsManager != null) {
                    val now = System.currentTimeMillis()
                    val queryFrom = lastEventQueryMs - 50L
                    val resumedPkg = withContext(Dispatchers.IO) {
                        queryLatestResumedPackage(usageStatsManager, queryFrom, now)
                    }
                    lastEventQueryMs = now
                    if (!resumedPkg.isNullOrBlank() && resumedPkg != appContext.packageName) {
                        if (baselinePkg == null) {
                            baselinePkg = resumedPkg
                        } else if (resumedPkg != baselinePkg) {
                            if (activeHoldingCardCheck?.invoke() == true) {
                                baselinePkg = resumedPkg
                                lastObservedTopAppPkg = resumedPkg
                            } else {
                                animateAndDismiss(activeDragCard, backdropView)
                                break
                            }
                        }
                    }
                }
            }
        }
    }

    private fun uninstallOverlaySystemGuards() {
        overlayGuardJob?.cancel()
        overlayGuardJob = null
        systemDismissReceiver?.let { r ->
            runCatching { appContext.unregisterReceiver(r) }
        }
        systemDismissReceiver = null
        screenshotObserver?.let { obs ->
            runCatching { appContext.contentResolver.unregisterContentObserver(obs) }
        }
        screenshotObserver = null
    }

    private fun hasUsageStatsPermission(): Boolean {
        return runCatching {
            val appOps = appContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    appContext.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    appContext.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    private fun queryLatestResumedPackage(
        usageStatsManager: UsageStatsManager,
        startMs: Long,
        endMs: Long
    ): String? {
        if (endMs <= startMs) return null
        return runCatching {
            val events = usageStatsManager.queryEvents(startMs, endMs) ?: return null
            val event = UsageEvents.Event()
            var latestPkg: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                @Suppress("DEPRECATION")
                val isForeground = event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                if (isForeground && !event.packageName.isNullOrBlank()) {
                    latestPkg = event.packageName
                }
            }
            latestPkg
        }.getOrNull()
    }

    fun isAnyOverlayActive(): Boolean =
        isCharging ||
            dockDialog?.isShowing == true ||
            dragDialog?.isShowing == true ||
            bigBangController != null ||
            (transferStationControllerLazy.isInitialized() && transferStationControllerLazy.value.isPanelOpen) ||
            screenRegionCaptureController?.isShowing == true

    fun startGestureBarEdgeTransition(durationMs: Long) {
        if (!Settings.canDrawOverlays(appContext) || isAnyOverlayActive()) return
        val wm = windowManager ?: return
        cancelGestureBarEdgeTransition(animate = false)

        val cornerPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                wm.currentWindowMetrics.windowInsets
                    .getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                    ?.radius?.toFloat()
                    ?.takeIf { it > 0f }
            }.getOrNull() ?: dp(38).toFloat()
        } else {
            dp(38).toFloat()
        }
        val chargeView = GestureBarChargeView(appContext).apply {
            cornerRadiusPx = cornerPx
            chargeProgress = 0f
            glowIntensity = 0f
            alpha = 1f
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            title = "HyperHaloGestureBarCharge"
            OverlayDesignTokens.configureEdgeToEdgeWindow(this)
        }
        val added = runCatching {
            wm.addView(chargeView, lp)
            true
        }.getOrDefault(false)
        if (!added) return

        gestureBarChargeView = chargeView
        isGestureBarTransitioning = true
        chargeView.startCharging(durationMs)
    }

    fun hideChargingHaloForCaptureSync() {
        val hasBarometerGlow = barometerPressGlowView != null
        if (!isGestureBarTransitioning && gestureBarChargeView == null && !hasBarometerGlow) return
        val isMain = Looper.myLooper() == Looper.getMainLooper()
        if (isMain) {
            cancelGestureBarEdgeTransition(animate = false)
            dismissBarometerPressFeedback(burst = false, animate = false)
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                cancelGestureBarEdgeTransition(animate = false)
                dismissBarometerPressFeedback(burst = false, animate = false)
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(120L, java.util.concurrent.TimeUnit.MILLISECONDS) }
        // Let SurfaceFlinger flush clean frames without the transition aurora before captureDisplay.
        runCatching { Thread.sleep(38L) }
    }

    fun cancelGestureBarEdgeTransition(animate: Boolean = true) {
        isGestureBarTransitioning = false
        val chargeView = gestureBarChargeView ?: return
        gestureBarChargeView = null
        val wm = windowManager ?: return
        if (!animate) {
            chargeView.stopImmediate()
            runCatching { wm.removeView(chargeView) }
            return
        }
        chargeView.stopAndFadeOut {
            runCatching { wm.removeView(chargeView) }
        }
    }

    fun openGestureBarScreenCapture(
        imagePath: String?,
        sourcePkg: String,
        captured: Boolean
    ) {
        dismissBarometerPressFeedback(burst = false, animate = false)
        if (!Settings.canDrawOverlays(appContext) || isAnyOverlayActive()) {
            cancelGestureBarEdgeTransition(animate = false)
            return
        }
        val effectivePkg = sourcePkg.ifBlank { appContext.packageName }

        val presentFrozenCanvas: (String) -> Unit = { resolvedPath ->
            if (Settings.canDrawOverlays(appContext) && !isAnyOverlayActive()) {
                cancelGestureBarEdgeTransition(animate = false)
                val controller = ScreenRegionCaptureController(
                    appContext = appContext,
                    windowManager = windowManager,
                    imagePath = resolvedPath,
                    onRegionCropped = { croppedPath, screenRect, liveDrag, touchX, touchY ->
                        screenRegionCaptureController = null
                        syncOverlayBackInterceptState()
                        val preferredSide = when (PortalPrefs.settings.value.defaultDockSide) {
                            "LEFT" -> PortalSide.LEFT
                            else -> PortalSide.RIGHT
                        }
                        showPortal(
                            PortalPayload(
                                type = PayloadType.SCREENSHOT,
                                text = "",
                                imagePath = croppedPath,
                                sourcePackage = effectivePkg,
                                preferredSide = preferredSide,
                                touchX = if (liveDrag) touchX else -1f,
                                touchY = if (liveDrag) touchY else -1f,
                                contentLeft = screenRect.left,
                                contentTop = screenRect.top,
                                contentRight = screenRect.right,
                                contentBottom = screenRect.bottom,
                                requireCharge = false
                            ),
                            overrideSide = null,
                            startPointerSession = liveDrag,
                            keepCardOnStationaryRelease = liveDrag,
                            suppressDismissPopup = true
                        )
                    },
                    onDismissed = {
                        screenRegionCaptureController = null
                        syncOverlayBackInterceptState()
                    },
                    ambientEdgeHalo = true,
                    onRecordRegionGif = { screenRect ->
                        screenRegionCaptureController = null
                        syncOverlayBackInterceptState()
                        startRegionGifRecording(screenRect, effectivePkg)
                    }
                )
                screenRegionCaptureController = controller
                if (!controller.show()) {
                    screenRegionCaptureController = null
                    syncOverlayBackInterceptState()
                    SystemToastHelper.show(appContext, "当前画面无法截取（可能受隐私保护限制）")
                } else {
                    syncOverlayBackInterceptState(forceActive = true)
                }
            }
        }

        if (captured && !imagePath.isNullOrBlank() && File(imagePath).exists()) {
            barometerFallbackCaptureInFlight = false
            presentFrozenCanvas(imagePath)
        } else {
            captureJob?.cancel()
            captureJob = controllerScope.launch {
                val result = RootScreenCapture.captureScreenToCache(appContext)
                barometerFallbackCaptureInFlight = false
                if (isAnyOverlayActive() || dragDialog?.isShowing == true) {
                    return@launch
                }
                result.onSuccess { file ->
                    if (file.exists()) {
                        presentFrozenCanvas(file.absolutePath)
                    } else {
                        cancelGestureBarEdgeTransition(animate = true)
                        SystemToastHelper.show(appContext, "当前画面无法截取（可能受隐私保护限制）")
                    }
                }.onFailure { err ->
                    cancelGestureBarEdgeTransition(animate = true)
                    SystemToastHelper.show(appContext, resolveScreenCaptureFailureToast(err.message))
                }
            }
        }
    }

    private fun removeGifRecordIndicator(animate: Boolean = false) {
        gifRecordFadeAnimator?.cancel()
        gifRecordFadeAnimator = null
        gifRecordAuroraAnimator?.cancel()
        gifRecordAuroraAnimator = null
        val indicator = gifRecordIndicatorView
        gifRecordIndicatorView = null
        val control = gifRecordControlView
        gifRecordControlView = null
        if (!animate || OverlayDesignTokens.isReducedMotion()) {
            if (indicator != null) {
                runCatching { windowManager?.removeView(indicator) }
            }
            if (control != null) {
                control.animate().cancel()
                runCatching { windowManager?.removeView(control) }
            }
            return
        }
        if (indicator != null) {
            val startInt = indicator.intensityFrac
            gifRecordFadeAnimator = ValueAnimator.ofFloat(startInt, 0f).apply {
                duration = OverlayDesignTokens.PANEL_EXIT_MS
                interpolator = OverlayDesignTokens.effectsExitInterpolator()
                addUpdateListener { anim ->
                    indicator.intensityFrac = anim.animatedValue as Float
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (gifRecordFadeAnimator === animation) gifRecordFadeAnimator = null
                        runCatching { windowManager?.removeView(indicator) }
                    }
                })
                start()
            }
        }
        if (control != null) {
            control.animate().cancel()
            control.animate()
                .alpha(0f)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .translationY(dp(6).toFloat())
                .setDuration(OverlayDesignTokens.PANEL_EXIT_MS)
                .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                .withEndAction {
                    runCatching { windowManager?.removeView(control) }
                }
                .start()
        }
    }

    private fun cancelRegionGifRecording(userInitiated: Boolean) {
        val job = gifRecordJob
        gifRecordJob = null
        val hadActive = job?.isActive == true || gifRecordIndicatorView != null || gifRecordControlView != null
        job?.cancel()
        removeGifRecordIndicator(animate = userInitiated)
        if (hadActive) {
            syncOverlayBackInterceptState()
            if (userInitiated) {
                SystemToastHelper.show(appContext, "已取消动图录制")
            }
        }
    }

    private fun startRegionGifRecording(screenRect: Rect, sourcePkg: String) {
        val wm = windowManager ?: return
        cancelRegionGifRecording(userInitiated = false)

        val metrics = OverlayDesignTokens.getSafeScreenMetrics(wm, appContext.resources)
        val screenW = metrics.width
        val screenH = metrics.height
        val safeRect = Rect(
            screenRect.left.coerceIn(0, (screenW - 24).coerceAtLeast(0)),
            screenRect.top.coerceIn(0, (screenH - 24).coerceAtLeast(0)),
            screenRect.right.coerceIn(24, screenW),
            screenRect.bottom.coerceIn(24, screenH)
        )
        if (safeRect.width() < 24 || safeRect.height() < 24) {
            SystemToastHelper.show(appContext, "录制区域过小")
            return
        }

        val isDark = isSystemDarkMode()
        val indicator = GifRecordAuroraIndicatorView(appContext, safeRect)
        val indicatorLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            OverlayDesignTokens.configureEdgeToEdgeWindow(this)
            gravity = Gravity.TOP or Gravity.START
        }

        val controlPill = GifRecordControlPillView(
            context = appContext,
            isDark = isDark,
            onCancelClick = { cancelRegionGifRecording(userInitiated = true) }
        )
        val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        controlPill.measure(unspec, unspec)
        val estPillW = controlPill.measuredWidth.takeIf { it > 0 } ?: dp(144)
        val estPillH = controlPill.measuredHeight.takeIf { it > 0 } ?: dp(36)
        val pillBounds = computeGifRecordControlPillRect(
            safeLeft = safeRect.left,
            safeTop = safeRect.top,
            safeRight = safeRect.right,
            safeBottom = safeRect.bottom,
            screenW = screenW,
            screenH = screenH,
            pillW = estPillW,
            pillH = estPillH,
            bottomGlowGapPx = dp(18),
            topGapPx = dp(14),
            marginPx = dp(12)
        )
        val controlLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            OverlayDesignTokens.configureEdgeToEdgeWindow(this)
            gravity = Gravity.TOP or Gravity.START
            x = pillBounds[0]
            y = pillBounds[1]
        }

        val job = controllerScope.launch {
            try {
                delay(140)
                val reducedMotion = OverlayDesignTokens.isReducedMotion()
                if (reducedMotion) {
                    indicator.intensityFrac = 1f
                    indicator.auroraPhaseSec = 0f
                    runCatching {
                        wm.addView(indicator, indicatorLp)
                        gifRecordIndicatorView = indicator
                    }
                    controlPill.alpha = 1f
                    controlPill.scaleX = 1f
                    controlPill.scaleY = 1f
                    controlPill.translationY = 0f
                    runCatching {
                        wm.addView(controlPill, controlLp)
                        gifRecordControlView = controlPill
                    }
                } else {
                    indicator.intensityFrac = 0f
                    runCatching {
                        wm.addView(indicator, indicatorLp)
                        gifRecordIndicatorView = indicator
                    }
                    controlPill.alpha = 0f
                    controlPill.scaleX = 0.94f
                    controlPill.scaleY = 0.94f
                    controlPill.translationY = dp(6).toFloat()
                    runCatching {
                        wm.addView(controlPill, controlLp)
                        gifRecordControlView = controlPill
                    }
                    gifRecordFadeAnimator?.cancel()
                    gifRecordFadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = OverlayDesignTokens.PANEL_ENTER_MS
                        interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                        addUpdateListener { anim ->
                            indicator.intensityFrac = anim.animatedValue as Float
                        }
                        addListener(object : AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: Animator) {
                                if (gifRecordFadeAnimator === animation) gifRecordFadeAnimator = null
                            }
                        })
                        start()
                    }
                    controlPill.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationY(0f)
                        .setDuration(OverlayDesignTokens.PANEL_ENTER_MS)
                        .setInterpolator(OverlayDesignTokens.spatialStandardSpring())
                        .start()
                    gifRecordAuroraAnimator = ValueAnimator.ofFloat(0f, 100f).apply {
                        duration = 100_000L
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = android.view.animation.LinearInterpolator()
                        addUpdateListener { anim ->
                            val phase = anim.animatedValue as Float
                            indicator.auroraPhaseSec = phase
                            controlPill.onAuroraTick(phase)
                        }
                        start()
                    }
                }
                syncOverlayBackInterceptState(forceActive = true)

                val result = RegionGifRecorder.recordRegionToGif(
                    context = appContext,
                    screenRect = safeRect,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    onProgress = { p ->
                        mainHandler.post {
                            indicator.progressFrac = p
                            controlPill.setProgress(p)
                        }
                    }
                )
                if (result.isSuccess) {
                    controlPill.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                }
                removeGifRecordIndicator(animate = true)
                gifRecordJob = null
                syncOverlayBackInterceptState()
                result.onSuccess { gifFile ->
                    val preferredSide = when (PortalPrefs.settings.value.defaultDockSide) {
                        "LEFT" -> PortalSide.LEFT
                        else -> PortalSide.RIGHT
                    }
                    showPortal(
                        PortalPayload(
                            type = PayloadType.GIF,
                            text = "",
                            imagePath = gifFile.absolutePath,
                            sourcePackage = sourcePkg,
                            preferredSide = preferredSide,
                            contentLeft = safeRect.left,
                            contentTop = safeRect.top,
                            contentRight = safeRect.right,
                            contentBottom = safeRect.bottom,
                            requireCharge = false
                        ),
                        overrideSide = null,
                        startPointerSession = false,
                        suppressDismissPopup = true
                    )
                }.onFailure { err ->
                    SystemToastHelper.show(appContext, "录转动图失败：${err.message ?: "请检查 Root 权限"}")
                }
            } catch (_: CancellationException) {
                removeGifRecordIndicator(animate = true)
                gifRecordJob = null
                syncOverlayBackInterceptState()
            }
        }
        gifRecordJob = job
        syncOverlayBackInterceptState(forceActive = true)
    }

    fun handleSystemBackPress(): Boolean {
        if (gifRecordJob?.isActive == true) {
            cancelRegionGifRecording(userInitiated = true)
            return true
        }
        val region = screenRegionCaptureController
        if (region != null && region.isShowing) {
            region.dismissAnimatedFromBack()
            return true
        }
        val bb = bigBangController
        if (bb != null) {
            closingBigBangControllers += bb
            bigBangController = null
            bb.animateOut(145L)
            animateAndDismiss(activeDragCard, backdropView)
            return true
        }
        if (!dismissing && (
                backdropView != null ||
                    dockDialog != null ||
                    dragDialog != null ||
                    transferStationController.isPanelOpen
                )
        ) {
            animateAndDismiss(activeDragCard, backdropView)
            return true
        }
        return false
    }

    private fun syncOverlayBackInterceptState(forceActive: Boolean? = null) {
        val backdropTouchable = backdropView?.let { v ->
            val lp = v.layoutParams as? WindowManager.LayoutParams
            lp != null && (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        } == true
        val active = forceActive ?: (
            !dismissing && (
                gifRecordJob?.isActive == true ||
                    screenRegionCaptureController?.isShowing == true ||
                    backdropTouchable ||
                    bigBangController != null ||
                    transferStationController.isPanelOpen
                )
            )
        if (active == lastOverlayBackInterceptActive) return
        lastOverlayBackInterceptActive = active
        runCatching {
            val intent = Intent(PortalBridgeProvider.ACTION_OVERLAY_BACK_STATE).apply {
                setPackage(appContext.packageName)
                putExtra("active", active)
            }
            appContext.sendBroadcast(intent)
        }
    }

    fun dismissOverlay() {
        dismissOverlayImmediate()
    }

    private fun buildTargetHaloFlashAnimator(
        glow: GlowHaloView,
        durationMs: Long,
        onFinish: () -> Unit
    ): ValueAnimator {
        val enterInterp = OverlayDesignTokens.effectsEnterInterpolator()
        val exitInterp = OverlayDesignTokens.effectsExitInterpolator()
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                when {
                    f <= 0.30f -> {
                        val e = enterInterp.getInterpolation(f / 0.30f)
                        glow.progress = 0.28f + 0.72f * e
                        glow.sweepAngle = 130f * e
                        glow.whiteCoreBoost = 0.85f * e
                        glow.innerFillGlowAlpha = 0.14f * e
                        val s = 1.04f - 0.04f * e
                        glow.scaleX = s
                        glow.scaleY = s
                        glow.alpha = 1f
                    }
                    f <= 0.52f -> {
                        val h = (f - 0.30f) / 0.22f
                        glow.progress = 1f
                        glow.sweepAngle = 130f + 70f * h
                        glow.whiteCoreBoost = 0.85f - 0.20f * h
                        glow.innerFillGlowAlpha = 0.14f
                        glow.scaleX = 1f
                        glow.scaleY = 1f
                        glow.alpha = 1f
                    }
                    else -> {
                        val e = exitInterp.getInterpolation((f - 0.52f) / 0.48f)
                        glow.progress = (1f - 0.65f * e).coerceIn(0.35f, 1f)
                        glow.sweepAngle = 200f + 75f * e
                        glow.whiteCoreBoost = 0.65f * (1f - e)
                        glow.innerFillGlowAlpha = 0.14f * (1f - e)
                        val s = 1f - 0.015f * e
                        glow.scaleX = s
                        glow.scaleY = s
                        glow.alpha = (1f - e).coerceIn(0f, 1f)
                    }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    activeAnimators.remove(animation)
                    onFinish()
                }
            })
        }
    }

    private fun spawnStandaloneTargetHaloFlash(
        incoming: PortalPayload,
        screenW: Int,
        screenH: Int
    ) {
        if (OverlayDesignTokens.isReducedMotion()) return
        val hasRawRect = incoming.contentLeft >= 0 && incoming.contentTop >= 0 &&
            incoming.contentRight > incoming.contentLeft && incoming.contentBottom > incoming.contentTop
        val rawW = if (hasRawRect) incoming.contentRight - incoming.contentLeft else 0
        val rawH = if (hasRawRect) incoming.contentBottom - incoming.contentTop else 0
        val isFullScreenContainer = isOversizedContainerRect(rawW, rawH, screenW, screenH, dp(2))
        val (rect, haloCornerRadius) = if (
            hasRawRect &&
            !isFullScreenContainer &&
            rawW >= dp(24) &&
            rawH >= dp(20)
        ) {
            val left = incoming.contentLeft.coerceIn(dp(2), (screenW - dp(26)).coerceAtLeast(dp(2)))
            val top = incoming.contentTop.coerceIn(dp(24), (screenH - dp(26)).coerceAtLeast(dp(24)))
            val right = incoming.contentRight.coerceIn(left + dp(24), (screenW - dp(2)).coerceAtLeast(left + dp(24)))
            val bottom = incoming.contentBottom.coerceIn(top + dp(20), (screenH - dp(24)).coerceAtLeast(top + dp(20)))
            val r = Rect(left, top, right, bottom)
            val radius = minOf(dp(18).toFloat(), minOf(r.width(), r.height()) / 2f)
            r to radius
        } else {
            val orbSize = dp(72)
            val cx = (if (incoming.touchX >= 0f) incoming.touchX else screenW * 0.5f).roundToInt()
            val cy = (if (incoming.touchY >= 0f) incoming.touchY else screenH * 0.5f).roundToInt()
            val left = (cx - orbSize / 2).coerceIn(dp(6), (screenW - dp(6) - orbSize).coerceAtLeast(dp(6)))
            val top = (cy - orbSize / 2).coerceIn(dp(24), (screenH - dp(24) - orbSize).coerceAtLeast(dp(24)))
            Rect(left, top, left + orbSize, top + orbSize) to dp(36).toFloat()
        }
        val haloPad = dp(18)
        val glow = GlowHaloView(appContext).apply {
            cornerRadiusPx = haloCornerRadius
            haloInsetPx = dp(16).toFloat()
            progress = 0.25f
            sweepAngle = 0f
            whiteCoreBoost = 0f
            innerFillGlowAlpha = 0f
            alpha = 1f
        }
        val lp = WindowManager.LayoutParams(
            rect.width() + haloPad * 2,
            rect.height() + haloPad * 2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            OverlayDesignTokens.configureEdgeToEdgeWindow(this)
            gravity = Gravity.TOP or Gravity.START
            x = rect.left - haloPad
            y = rect.top - haloPad
            title = "HyperHaloBarometerFlash"
        }
        val added = runCatching {
            windowManager?.addView(glow, lp)
            true
        }.getOrDefault(false)
        if (!added) return
        DiagnosticLogger.i(
            "PortalOverlay",
            "barometerDirectFlash rect=(${incoming.contentLeft},${incoming.contentTop},${incoming.contentRight},${incoming.contentBottom})"
        )
        standaloneHaloFlashViews.add(glow)
        val haloAnim = buildTargetHaloFlashAnimator(glow, OverlayDesignTokens.CAPTURE_HALO_FLASH_MS) {
            standaloneHaloFlashViews.remove(glow)
            runCatching { windowManager?.removeView(glow) }
        }
        activeAnimators.add(haloAnim)
        glow.post {
            if (standaloneHaloFlashViews.contains(glow)) {
                haloAnim.start()
            } else {
                activeAnimators.remove(haloAnim)
            }
        }
    }

    private fun performRejectHaptic(view: View?) {
        if (view == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            OverlayDesignTokens.performHaptic(view, OverlayDesignTokens.HapticTier.REJECT)
        } else {
            OverlayDesignTokens.performHaptic(view, OverlayDesignTokens.HapticTier.TICK)
        }
    }

    private fun shakeCardBriefly(target: View?) {
        val v = target ?: return
        if (OverlayDesignTokens.isReducedMotion() || !v.isAttachedToWindow) return
        val shift = dp(4).toFloat()
        cancelViewSpring(v, DynamicAnimation.TRANSLATION_X)
        v.animate().cancel()
        v.animate()
            .translationX(-shift)
            .setDuration(42L)
            .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
            .withEndAction {
                v.animate()
                    .translationX(shift * 0.75f)
                    .setDuration(55L)
                    .setInterpolator(OverlayDesignTokens.effectsHoverInterpolator())
                    .withEndAction {
                        animateViewSpring(
                            view = v,
                            property = DynamicAnimation.TRANSLATION_X,
                            target = 0f,
                            spec = OverlayDesignTokens.SPRING_PHYSICS_SPATIAL_SNAPPY,
                            minVisibleChange = DynamicAnimation.MIN_VISIBLE_CHANGE_PIXELS
                        )
                    }
                    .start()
            }
            .start()
    }

    fun updateBarometerPressFeedback(
        progress: Float,
        touchX: Float,
        touchY: Float,
        generation: Int = 0,
        isRepress: Boolean = false
    ) {
        if (!Settings.canDrawOverlays(appContext)) return
        val wm = windowManager ?: return
        val overlayBlocking = if (isRepress) {
            dismissing || bigBangController != null || screenRegionCaptureController?.isShowing == true
        } else {
            isAnyOverlayActive()
        }
        val clampedProgress = progress.coerceIn(0f, 1f)
        val nowMs = SystemClock.uptimeMillis()
        val sinceLastCancelMs = if (lastCancelledBarometerPressUptimeMs > 0L) {
            (nowMs - lastCancelledBarometerPressUptimeMs).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        val accepted = shouldAcceptBarometerPressFeedback(
            incomingGen = generation,
            incomingIsRepress = isRepress,
            activeGen = activeBarometerPressGen,
            activeIsRepress = activeBarometerPressIsRepress,
            hasActiveView = barometerPressGlowView != null,
            lastCancelledGen = lastCancelledBarometerPressGen,
            lastCancelledIsRepress = lastCancelledBarometerPressIsRepress,
            overlayBlocking = overlayBlocking,
            incomingProgress = clampedProgress,
            sinceLastCancelMs = sinceLastCancelMs
        )
        if (!accepted) return

        val sizePx = dp(FingerPressGlowView.OVERLAY_SIZE_DP)
        val halfSize = sizePx / 2
        val metrics = OverlayDesignTokens.getSafeScreenMetrics(wm, appContext.resources)
        val cx = (if (touchX >= 0f) touchX else metrics.width * 0.5f).roundToInt()
        val cy = (if (touchY >= 0f) touchY else metrics.height * 0.5f).roundToInt()
        val winX = cx - halfSize
        val winY = cy - halfSize

        val existing = barometerPressGlowView
        val needNewWindow = existing == null || activeBarometerPressIsRepress != isRepress

        if (needNewWindow) {
            if (existing != null) {
                existing.stopImmediate()
                runCatching { wm.removeView(existing) }
                barometerPressGlowView = null
                barometerPressGlowLp = null
            }
            val glow = FingerPressGlowView(appContext)
            val lp = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                title = "HyperHaloBarometerPress"
                OverlayDesignTokens.configureEdgeToEdgeWindow(this)
                gravity = Gravity.TOP or Gravity.START
                x = winX
                y = winY
            }
            val added = runCatching {
                wm.addView(glow, lp)
                true
            }.getOrDefault(false)
            if (!added) return

            barometerPressGlowView = glow
            barometerPressGlowLp = lp
            activeBarometerPressGen = generation
            activeBarometerPressIsRepress = isRepress
            glow.updateProgress(clampedProgress)
            // Single onset micro-tick haptic owned exclusively here (zero double-tick with SystemServerHook).
            glow.post {
                if (barometerPressGlowView === glow && glow.isAttachedToWindow) {
                    glow.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
        } else {
            if (generation > 0) {
                activeBarometerPressGen = generation
            }
            existing.updateProgress(clampedProgress)
            val lp = barometerPressGlowLp
            if (lp != null && existing.isAttachedToWindow &&
                (abs(lp.x - winX) >= 2 || abs(lp.y - winY) >= 2)
            ) {
                lp.x = winX
                lp.y = winY
                runCatching { wm.updateViewLayout(existing, lp) }
            }
        }

        // Safety watchdog: never allow a press glow to linger if a cancel IPC is ever dropped.
        pendingBarometerPressWatchdog?.let { mainHandler.removeCallbacks(it) }
        val genSnapshot = generation
        val isRepressSnapshot = isRepress
        val watchdog = Runnable {
            pendingBarometerPressWatchdog = null
            cancelBarometerPressFeedback(
                generation = genSnapshot,
                animate = true,
                isRepress = isRepressSnapshot
            )
        }
        pendingBarometerPressWatchdog = watchdog
        mainHandler.postDelayed(watchdog, BAROMETER_PRESS_GLOW_WATCHDOG_MS)
    }

    fun cancelBarometerPressFeedback(
        generation: Int = -1,
        animate: Boolean = true,
        isRepress: Boolean? = null
    ) {
        if (isRepress != null && barometerPressGlowView != null && activeBarometerPressIsRepress != isRepress) {
            return
        }
        if (generation > 0) {
            if (barometerPressGlowView != null && activeBarometerPressGen > 0 && activeBarometerPressGen != generation) {
                return
            }
            lastCancelledBarometerPressGen = generation
            lastCancelledBarometerPressIsRepress = isRepress ?: activeBarometerPressIsRepress
            lastCancelledBarometerPressUptimeMs = SystemClock.uptimeMillis()
        } else if (barometerPressGlowView != null) {
            lastCancelledBarometerPressIsRepress = isRepress ?: activeBarometerPressIsRepress
            lastCancelledBarometerPressUptimeMs = SystemClock.uptimeMillis()
        }
        dismissBarometerPressFeedback(burst = false, animate = animate)
    }

    private fun commitBarometerPressFeedback() {
        val glow = barometerPressGlowView ?: return
        pendingBarometerPressWatchdog?.let { mainHandler.removeCallbacks(it) }
        pendingBarometerPressWatchdog = null
        glow.startCommitPulse(maxHoldMs = 480L) {
            if (barometerPressGlowView === glow) {
                dismissBarometerPressFeedback(burst = false, animate = true)
            }
        }
    }

    private fun dismissBarometerPressFeedback(burst: Boolean, animate: Boolean) {
        pendingBarometerPressWatchdog?.let { mainHandler.removeCallbacks(it) }
        pendingBarometerPressWatchdog = null
        val glow = barometerPressGlowView ?: return
        barometerPressGlowView = null
        barometerPressGlowLp = null
        activeBarometerPressGen = 0
        val wm = windowManager ?: return
        if (!animate || OverlayDesignTokens.isReducedMotion()) {
            glow.stopImmediate()
            runCatching { wm.removeView(glow) }
            return
        }
        if (burst) {
            glow.burstAndDismiss {
                runCatching { wm.removeView(glow) }
            }
        } else {
            glow.cancelAndDismiss(animate = true) {
                runCatching { wm.removeView(glow) }
            }
        }
    }

    fun onBarometerDirectCaptureMiss(
        sourcePkg: String,
        touchX: Float = -1f,
        touchY: Float = -1f
    ) {
        if (pendingBarometerFallbackRunnable == null) return
        if (sourcePkg.isNotBlank() &&
            barometerDirectCapturePendingPkg.isNotBlank() &&
            sourcePkg != barometerDirectCapturePendingPkg
        ) {
            return
        }
        pendingBarometerFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingBarometerFallbackRunnable = null
        val targetPkg = sourcePkg.ifBlank { barometerDirectCapturePendingPkg }
        barometerDirectCapturePendingUptimeMs = 0L
        barometerDirectCapturePendingPkg = ""
        dismissBarometerPressFeedback(burst = false, animate = false)
        if (dragDialog?.isShowing != true && !isCharging && screenRegionCaptureController?.isShowing != true) {
            barometerFallbackCaptureInFlight = true
            DiagnosticLogger.i(
                "PortalOverlay",
                "barometerDirectCapture fast miss pkg=$targetPkg pt=(${touchX.roundToInt()},${touchY.roundToInt()}) -> region capture"
            )
            openGestureBarScreenCapture(null, targetPkg, captured = false)
        }
    }

    fun triggerBarometerDirectCapture(sourcePkg: String, touchX: Float, touchY: Float) {
        pendingBarometerFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingBarometerFallbackRunnable = null
        barometerDirectCapturePendingUptimeMs = 0L
        barometerDirectCapturePendingPkg = ""
        barometerFallbackCaptureInFlight = false
        val targetPkg = sourcePkg.ifBlank { resolveActiveCaptureTargetPackage("") }
        val sent = targetPkg.isNotBlank() &&
            touchX >= 0f &&
            touchY >= 0f &&
            sendHostCommand(
                targetPkg,
                ContentCaptureHook.MSG_HOST_DIRECT_CAPTURE_AT_POINT,
                touchX.roundToInt(),
                touchY.roundToInt()
            )
        if (sent) {
            // Keep the finger glow at peak pearl bloom bridging the 40-150ms extraction window.
            commitBarometerPressFeedback()
            barometerDirectCapturePendingUptimeMs = SystemClock.uptimeMillis()
            barometerDirectCapturePendingPkg = targetPkg
            val fallback = Runnable {
                pendingBarometerFallbackRunnable = null
                barometerDirectCapturePendingUptimeMs = 0L
                barometerDirectCapturePendingPkg = ""
                dismissBarometerPressFeedback(burst = false, animate = false)
                if (dragDialog?.isShowing != true && !isCharging && screenRegionCaptureController?.isShowing != true) {
                    barometerFallbackCaptureInFlight = true
                    openGestureBarScreenCapture(null, targetPkg, captured = false)
                }
            }
            pendingBarometerFallbackRunnable = fallback
            mainHandler.postDelayed(fallback, BAROMETER_DIRECT_FALLBACK_TIMEOUT_MS)
        } else {
            dismissBarometerPressFeedback(burst = false, animate = false)
            barometerFallbackCaptureInFlight = true
            openGestureBarScreenCapture(null, targetPkg, captured = false)
        }
    }

    fun dismissOverlayImmediate(
        preservePointerSession: Boolean = false,
        preserveLingeringHint: Boolean = false,
        preserveQqUpgradeJob: Boolean = false,
        preservePressGlowForHandoff: Boolean = false,
        animateHideTrigger: Boolean = false
    ) {
        overlaySessionToken++
        portalDedupJob?.cancel()
        portalDedupJob = null
        if (!preservePressGlowForHandoff) {
            dismissBarometerPressFeedback(burst = false, animate = false)
        }
        pendingDismissFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingDismissFallbackRunnable = null
        pendingBarometerFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingBarometerFallbackRunnable = null
        barometerDirectCapturePendingUptimeMs = 0L
        barometerDirectCapturePendingPkg = ""
        barometerFallbackCaptureInFlight = false
        qrDecodeJob?.cancel()
        qrDecodeJob = null
        pendingSettingsSidebarFallback?.let { mainHandler.removeCallbacks(it) }
        pendingSettingsSidebarFallback = null
        pendingApproxSidebarRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingApproxSidebarRunnable = null
        pendingUnscopedTapHintRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingUnscopedTapHintRunnable = null
        pendingDismissPopupRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingDismissPopupRunnable = null
        unscopedTapHintShownPkgs.clear()
        fallbackScrollActive = false
        fallbackScrollAccumX = 0f
        fallbackScrollAccumY = 0f
        fallbackAxisLock = 0
        secondaryTransferPending = false
        secondaryTransferDone = false
        cancelPendingDragFrame()
        uninstallOverlaySystemGuards()
        ocrJob?.cancel()
        ocrJob = null
        qqPreRevealJob?.cancel()
        qqPreRevealJob = null
        if (!preserveQqUpgradeJob) {
            qqCacheUpgradeJob?.cancel()
            qqCacheUpgradeJob = null
            qqCacheUpgradeDeferred = null
            qqCacheUpgradePath = null
        }
        textColorAnimator?.cancel()
        textColorAnimator = null
        pendingCardRevealFallback?.let { mainHandler.removeCallbacks(it) }
        pendingCardRevealFallback = null
        pendingBackStackPulseRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingBackStackPulseRunnable = null
        activeDragCardRevealed = false
        activeCollectAppendHandler = null
        activeHoldingCardCheck = null
        activeDockExpanded = false
        mainHandler.removeCallbacks(dragTiltSettleRunnable)
        lastDragTiltX = Int.MIN_VALUE
        lastDragTiltTimeNs = 0L
        currentDragTiltDeg = 0f
        currentDragTiltVelDegPerSec = 0f
        flyingCollectDialogs.toList().forEach { runCatching { it.dismiss() } }
        flyingCollectDialogs.clear()
        standaloneHaloFlashViews.toList().forEach { runCatching { windowManager?.removeView(it) } }
        standaloneHaloFlashViews.clear()
        transferStationController.dismissMultiCollectBackStack()
        activeDragTextView = null
        activeDragImageView = null
        activeCollectBadgeView = null
        activePortalUpgradeHandler = null
        activePortalSourcePkg = ""
        activePortalPayloadType = null
        activePortalImagePath = null
        releaseAllPortalCapturePaths()
        activePortalTouchX = -1f
        activePortalTouchY = -1f
        activeTextUseLight = null
        liveCardLumaReceived = false
        lastAdaptiveColorCheckMs = 0L
        clearPinnedIconState()
        if (preserveLingeringHint && lingeringHintDialog != null) {
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DRAG_CARD)
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DOCK_BIGBANG)
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DOCK_COPY)
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_STASH_TRIGGER)
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_STASH_DRAG_CARD)
            LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DOCK_STASH)
        } else {
            LiveBackdropLumaClient.clearAll(appContext)
        }
        if (!preservePointerSession) {
            lumaCaptureJob?.cancel()
            lumaCaptureJob = null
            cachedBackdropLuma = null
            cachedBackdropUptimeMs = 0L
        }
        cancelChargingSequence(fadeOut = false, preserveQqUpgradeJob = preserveQqUpgradeJob)
        cancelRegionGifRecording(userInitiated = false)
        activeDragCleanup?.invoke()
        activeDragCleanup = null
        activeAutoScrollStop?.invoke()
        activeAutoScrollStop = null
        dragMotionTargetCenterProvider = null
        resetDragMotionOffsets()
        activeSecondarySwipeRouter?.let { router ->
            router.onCancel(0f, 0f)
            router.reset()
        }
        activeSecondarySwipeRouter = null
        viewSprings.values.toList().forEach { it.cancel() }
        viewSprings.clear()
        dialogAnimators.values.toList().forEach { it.cancel() }
        dialogAnimators.clear()
        activeAnimators.toList().forEach { it.cancel() }
        activeAnimators.clear()
        if (!preservePointerSession) {
            activePointerCallback = null
            setPointerSessionActive(false)
        }
        dismissing = false
        dragIsWindowGlass = false
        activeAnimatedDrawable?.stop()
        activeAnimatedDrawable = null
        flyingCollectViews.toList().forEach { v ->
            v.animate().cancel()
            (v as? CaptureMorphView)?.release()
            (v.parent as? ViewGroup)?.removeView(v)
        }
        flyingCollectViews.clear()
        bigBangController?.dismissImmediate()
        bigBangController = null
        cancelGestureBarEdgeTransition(animate = false)
        screenRegionCaptureController?.dismissImmediate()
        screenRegionCaptureController = null
        closingBigBangControllers.toList().forEach { it.dismissImmediate() }
        closingBigBangControllers.clear()
        transferStationController.dismissPanelImmediate()
        clearTriggerShownCache()
        transferStationController.hideTriggerButton(animate = animateHideTrigger)
        val keepLingeringHintLuma = preserveLingeringHint && lingeringHintDialog != null
        removeTopHintDialogImmediate(preserveLumaWatch = keepLingeringHintLuma)
        if (!preserveLingeringHint) {
            removeLingeringHintImmediate()
        }
        activeDragCardW = 0
        activeDragCardH = 0
        activeVisibleCardW = 0
        activeVisibleCardH = 0
        activeDragInsetX = 0
        activeDragInsetY = 0
        activeCapsule?.destroy()
        activeCapsule = null
        pendingDismissDialogs.toList().forEach { runCatching { it.dismiss() } }
        pendingDismissDialogs.clear()
        dragDialog?.let { runCatching { it.dismiss() } }
        dockDialog?.let { runCatching { it.dismiss() } }
        backdropView?.let { runCatching { windowManager?.removeView(it) } }
        dragDialog = null
        dockDialog = null
        backdropView = null
        activeDragCard = null
        syncOverlayBackInterceptState(forceActive = false)
    }

    private class BackDismissFrameLayout(
        context: Context,
        private val edgeZonePx: Int,
        private val swipeThresholdPx: Int,
        private val screenWidthPx: Int,
        private val onBackTriggered: () -> Unit
    ) : FrameLayout(context) {
        private var backInvokedCallback: Any? = null
        private var edgeDownSide: Int = 0
        private var downX: Float = 0f
        private var downY: Float = 0f
        private var edgeSwipeTriggered: Boolean = false

        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            requestFocus()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerBackCallbackApi33()
            }
        }

        override fun onDetachedFromWindow() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                unregisterBackCallbackApi33()
            }
            super.onDetachedFromWindow()
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        private fun registerBackCallbackApi33() {
            unregisterBackCallbackApi33()
            val cb = OnBackInvokedCallback { onBackTriggered() }
            backInvokedCallback = cb
            findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                cb
            )
        }

        fun rebindBackCallback() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerBackCallbackApi33()
            }
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        private fun unregisterBackCallbackApi33() {
            val cb = backInvokedCallback as? OnBackInvokedCallback ?: return
            backInvokedCallback = null
            findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    keyDispatcherState?.startTracking(event, this)
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                    onBackTriggered()
                    return true
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val rx = event.rawX
                    edgeDownSide = when {
                        rx <= edgeZonePx -> -1
                        rx >= screenWidthPx - edgeZonePx -> 1
                        else -> 0
                    }
                    downX = rx
                    downY = event.rawY
                    edgeSwipeTriggered = false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (edgeDownSide != 0 && !edgeSwipeTriggered) {
                        val inwardDx = if (edgeDownSide < 0) event.rawX - downX else downX - event.rawX
                        val dy = abs(event.rawY - downY)
                        if (inwardDx >= swipeThresholdPx && inwardDx > dy * 1.25f) {
                            edgeSwipeTriggered = true
                            onBackTriggered()
                            return true
                        }
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (edgeDownSide != 0 && !edgeSwipeTriggered) {
                        edgeSwipeTriggered = true
                        edgeDownSide = 0
                        onBackTriggered()
                        return true
                    }
                    edgeDownSide = 0
                }

                MotionEvent.ACTION_UP -> {
                    val wasTriggered = edgeSwipeTriggered
                    edgeDownSide = 0
                    edgeSwipeTriggered = false
                    if (wasTriggered) return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics
        ).toInt()

    companion object {
        internal const val BADGE_TAG_LIVE_PHOTO = "live_photo_badge"
        internal const val BADGE_TAG_GIF = "gif_badge"

        internal data class Offset2F(val x: Float, val y: Float)

        /**
         * Gentle, strictly bounded magnetic attraction pulling a dragged card slightly toward a
         * hovered dock slot or secondary capsule item without ever locking onto or fighting the finger.
         */
        internal fun computeMagneticPullOffset(
            pointerX: Float,
            pointerY: Float,
            targetCenterX: Float,
            targetCenterY: Float,
            maxPullPx: Float,
            influenceRadiusPx: Float
        ): Offset2F {
            if (maxPullPx <= 0f || influenceRadiusPx <= 0f) return Offset2F(0f, 0f)
            val dx = targetCenterX - pointerX
            val dy = targetCenterY - pointerY
            val dist = hypot(dx, dy)
            if (dist <= 0.001f || dist >= influenceRadiusPx) return Offset2F(0f, 0f)
            val u = (dist / influenceRadiusPx).coerceIn(0f, 1f)
            val edgeFade = if (u <= 0.72f) {
                1f
            } else {
                val t = ((u - 0.72f) / 0.28f).coerceIn(0f, 1f)
                1f - (t * t * (3f - 2f * t))
            }
            val linearPull = dist * 0.35f
            val pullMag = (maxPullPx * (linearPull / (linearPull + maxPullPx))) * edgeFade
            val scale = pullMag / dist
            return Offset2F(dx * scale, dy * scale)
        }

        internal const val DWELL_RING_SHOW_DELAY_MS = 110L

        internal fun computeDwellRingSweepDurationMs(
            totalDwellMs: Long,
            delayMs: Long = DWELL_RING_SHOW_DELAY_MS
        ): Long = (totalDwellMs - delayMs.coerceAtLeast(0L)).coerceAtLeast(100L)

        /**
         * Avoids redundant trigger button updates when the squircle trigger is already active
         * with identical sidebar bounds, item count, and theme, while always allowing genuine
         * collapsed <-> expanded bounds glides, count/theme updates, or mid-hide recoveries.
         */
        internal fun shouldSkipRedundantTriggerUpdate(
            isTriggerShowing: Boolean,
            lastRect: NativeSidebarGeometry.ScreenRect?,
            lastCount: Int,
            lastDark: Boolean?,
            nextRect: NativeSidebarGeometry.ScreenRect,
            nextCount: Int,
            nextDark: Boolean
        ): Boolean = isTriggerShowing &&
            lastRect != null &&
            lastRect == nextRect &&
            lastCount == nextCount &&
            lastDark == nextDark

        internal fun resolveTransferPrimarySourcePackage(
            items: List<StashItem>,
            fallbackForegroundPackage: String
        ): String = items.firstOrNull { it.sourcePackage.isNotBlank() }
            ?.sourcePackage
            ?.trim()
            .orEmpty()
            .ifBlank { fallbackForegroundPackage.trim() }

        internal enum class ChargingRestartDecision {
            START_NEW,
            KEEP_AND_MERGE_PAYLOAD
        }

        internal fun hasValidNonOversizedContentRect(
            contentLeft: Int,
            contentTop: Int,
            contentRight: Int,
            contentBottom: Int,
            screenW: Int,
            screenH: Int,
            minWidthPx: Int,
            minHeightPx: Int,
            edgeMarginPx: Int
        ): Boolean {
            if (contentLeft < 0 || contentTop < 0 || contentRight <= contentLeft || contentBottom <= contentTop) {
                return false
            }
            val rawW = contentRight - contentLeft
            val rawH = contentBottom - contentTop
            if (rawW < minWidthPx || rawH < minHeightPx) return false
            return !isOversizedContainerRect(rawW, rawH, screenW, screenH, edgeMarginPx)
        }

        internal fun resolveChargingRestartDecision(
            isCurrentlyCharging: Boolean,
            activeHasLockedRect: Boolean,
            isSameSession: Boolean,
            incomingHasValidRect: Boolean
        ): ChargingRestartDecision {
            if (!isCurrentlyCharging || !isSameSession) {
                return ChargingRestartDecision.START_NEW
            }
            if (activeHasLockedRect) {
                return ChargingRestartDecision.KEEP_AND_MERGE_PAYLOAD
            }
            return if (incomingHasValidRect) {
                ChargingRestartDecision.START_NEW
            } else {
                ChargingRestartDecision.KEEP_AND_MERGE_PAYLOAD
            }
        }

        private fun payloadTypePriority(type: PayloadType): Int = when (type) {
            PayloadType.LIVE_PHOTO -> 4
            PayloadType.GIF -> 3
            PayloadType.IMAGE, PayloadType.SCREENSHOT -> 2
            PayloadType.TEXT, PayloadType.LINK -> 1
        }

        internal fun mergeChargingPayload(
            active: PortalPayload,
            incoming: PortalPayload,
            activeHasLockedRect: Boolean,
            incomingHasValidRect: Boolean,
            acceptIncomingImage: Boolean
        ): PortalPayload {
            val activePrio = payloadTypePriority(active.type)
            val incomingPrio = payloadTypePriority(incoming.type)
            val incomingHasMedia = !incoming.imagePath.isNullOrBlank()
            val shouldUpgradeMedia = when {
                incomingPrio > activePrio && incomingHasMedia -> true
                incomingPrio == activePrio && incomingPrio >= 2 && incomingHasMedia &&
                    (active.imagePath.isNullOrBlank() || acceptIncomingImage) -> true
                else -> false
            }
            val keepActiveBounds = activeHasLockedRect || !incomingHasValidRect
            return active.copy(
                type = if (shouldUpgradeMedia) incoming.type else active.type,
                imagePath = if (shouldUpgradeMedia) incoming.imagePath else active.imagePath,
                text = if (active.text.isBlank() && incoming.text.isNotBlank()) incoming.text else active.text,
                contentLeft = if (keepActiveBounds) active.contentLeft else incoming.contentLeft,
                contentTop = if (keepActiveBounds) active.contentTop else incoming.contentTop,
                contentRight = if (keepActiveBounds) active.contentRight else incoming.contentRight,
                contentBottom = if (keepActiveBounds) active.contentBottom else incoming.contentBottom
            )
        }

        internal const val BAROMETER_DIRECT_FLASH_WINDOW_MS = 1800L

        internal fun resolveScreenCaptureFailureToast(errorMessage: String?): String {
            val msg = errorMessage?.lowercase().orEmpty()
            val isRootDenied = msg.contains("cannot run program \"su\"") ||
                msg.contains("inaccessible") ||
                msg.contains("not found") ||
                msg.contains("permission denied") ||
                msg.contains("root") ||
                msg.contains("exit=13") ||
                msg.contains("exit=126") ||
                msg.contains("exit=127")
            return if (isRootDenied) {
                "未获取 Root 权限，请在 Root 管理器中授权 HyperHalo"
            } else {
                "当前画面无法截取（可能受隐私保护限制）"
            }
        }

        internal const val QQ_PRE_REVEAL_BUDGET_MS = 240L

        internal fun shouldPreResolveQqBeforeReveal(
            payload: PortalPayload,
            openBigBangDirectly: Boolean
        ): Boolean =
            !openBigBangDirectly &&
                !payload.requireCharge &&
                (payload.type == PayloadType.IMAGE || payload.type == PayloadType.SCREENSHOT) &&
                QqWeChatCacheGifResolver.isQqFamilyPackage(payload.sourcePackage) &&
                !payload.imagePath.isNullOrBlank()

        internal fun shouldFlashBarometerTargetBorder(
            pendingUptimeMs: Long,
            nowUptimeMs: Long,
            pendingPkg: String,
            payloadSourcePkg: String,
            requireCharge: Boolean,
            openBigBangDirectly: Boolean
        ): Boolean {
            if (pendingUptimeMs <= 0L || requireCharge || openBigBangDirectly) return false
            val elapsed = nowUptimeMs - pendingUptimeMs
            if (elapsed < 0L || elapsed > BAROMETER_DIRECT_FLASH_WINDOW_MS) return false
            if (pendingPkg.isNotBlank() && payloadSourcePkg.isNotBlank() && pendingPkg != payloadSourcePkg) {
                return false
            }
            return true
        }

        internal fun computeGifRecordControlPillRect(
            safeLeft: Int,
            safeTop: Int,
            safeRight: Int,
            safeBottom: Int,
            screenW: Int,
            screenH: Int,
            pillW: Int,
            pillH: Int,
            bottomGlowGapPx: Int,
            topGapPx: Int,
            marginPx: Int
        ): IntArray {
            val maxLeft = (screenW - pillW - marginPx).coerceAtLeast(marginPx)
            val centeredLeft = ((safeLeft + safeRight) / 2) - (pillW / 2)
            val clampedLeft = centeredLeft.coerceIn(marginPx, maxLeft)
            val belowTop = safeBottom + bottomGlowGapPx
            val aboveTop = safeTop - topGapPx - pillH
            val top = when {
                belowTop + pillH <= screenH - marginPx -> belowTop
                aboveTop >= marginPx -> aboveTop
                else -> {
                    val spaceBelow = (screenH - marginPx) - safeBottom
                    val spaceAbove = safeTop - marginPx
                    if (spaceBelow >= spaceAbove) {
                        (screenH - marginPx - pillH).coerceAtLeast(marginPx)
                    } else {
                        marginPx
                    }
                }
            }
            return intArrayOf(clampedLeft, top, clampedLeft + pillW, top + pillH)
        }

        internal const val BAROMETER_DIRECT_FALLBACK_TIMEOUT_MS = 650L
        internal const val BAROMETER_PRESS_GLOW_WATCHDOG_MS = 2200L
        internal const val BAROMETER_PRESS_MIN_SHOW_PROGRESS = 0.24f
        internal const val BAROMETER_PRESS_REOPEN_COOLDOWN_MS = 320L
        internal const val BAROMETER_PRESS_REOPEN_BYPASS_PROGRESS = 0.72f
        internal const val DUPLICATE_COLLECT_SILENT_WINDOW_MS = 900L
        internal const val DUPLICATE_COLLECT_TOAST_COOLDOWN_MS = 1200L

        internal fun shouldAcceptBarometerPressFeedback(
            incomingGen: Int,
            incomingIsRepress: Boolean,
            activeGen: Int,
            activeIsRepress: Boolean,
            hasActiveView: Boolean,
            lastCancelledGen: Int,
            lastCancelledIsRepress: Boolean,
            overlayBlocking: Boolean,
            incomingProgress: Float = 1f,
            sinceLastCancelMs: Long = Long.MAX_VALUE
        ): Boolean {
            if (overlayBlocking) return false
            if (incomingGen > 0) {
                if (lastCancelledGen == incomingGen && lastCancelledIsRepress == incomingIsRepress) {
                    return false
                }
                if (hasActiveView && activeIsRepress == incomingIsRepress && activeGen > 0 && incomingGen < activeGen) {
                    return false
                }
            }
            val openingFresh = !hasActiveView || activeIsRepress != incomingIsRepress
            if (openingFresh) {
                if (incomingProgress < BAROMETER_PRESS_MIN_SHOW_PROGRESS) return false
                if (lastCancelledIsRepress == incomingIsRepress &&
                    sinceLastCancelMs in 0L until BAROMETER_PRESS_REOPEN_COOLDOWN_MS &&
                    incomingProgress < BAROMETER_PRESS_REOPEN_BYPASS_PROGRESS
                ) {
                    return false
                }
            }
            return true
        }

        internal fun isSameTouchAnchor(
            activeTouchX: Float,
            activeTouchY: Float,
            incomingTouchX: Float,
            incomingTouchY: Float,
            maxDistancePx: Float
        ): Boolean {
            if (activeTouchX < 0f || activeTouchY < 0f) return true
            if (incomingTouchX < 0f || incomingTouchY < 0f) return true
            return hypot(incomingTouchX - activeTouchX, incomingTouchY - activeTouchY) <= maxDistancePx
        }

        internal fun isCrossHookSameGesturePortalDuplicate(
            elapsedSinceShownMs: Long,
            activeSourcePkg: String,
            activeTouchX: Float,
            activeTouchY: Float,
            incomingSourcePkg: String,
            incomingTouchX: Float,
            incomingTouchY: Float,
            incomingRequireCharge: Boolean,
            maxDistancePx: Float
        ): Boolean {
            if (elapsedSinceShownMs < 0L || elapsedSinceShownMs >= 2500L) return false
            val samePkg = activeSourcePkg.isBlank() ||
                incomingSourcePkg.isBlank() ||
                activeSourcePkg == incomingSourcePkg
            if (!samePkg) return false
            if (incomingRequireCharge) return true
            return elapsedSinceShownMs < 1200L && isSameTouchAnchor(
                activeTouchX = activeTouchX,
                activeTouchY = activeTouchY,
                incomingTouchX = incomingTouchX,
                incomingTouchY = incomingTouchY,
                maxDistancePx = maxDistancePx
            )
        }

        internal fun isHigherPriorityMediaUpgrade(
            existingType: PayloadType?,
            incomingType: PayloadType
        ): Boolean {
            if (existingType == null || existingType == incomingType) return false
            fun rank(t: PayloadType): Int = when (t) {
                PayloadType.LIVE_PHOTO -> 4
                PayloadType.GIF -> 3
                PayloadType.IMAGE -> 2
                PayloadType.SCREENSHOT -> 1
                PayloadType.TEXT, PayloadType.LINK -> 0
            }
            return rank(incomingType) > rank(existingType)
        }

        internal fun shouldShowDuplicateCollectToast(
            elapsedSinceShownMs: Long,
            sameAnchorAsInitialGrab: Boolean,
            collectedCount: Int,
            sinceLastDuplicateToastMs: Long
        ): Boolean {
            if (sinceLastDuplicateToastMs in 0L until DUPLICATE_COLLECT_TOAST_COOLDOWN_MS) {
                return false
            }
            if (collectedCount <= 1 &&
                elapsedSinceShownMs in 0L until DUPLICATE_COLLECT_SILENT_WINDOW_MS &&
                sameAnchorAsInitialGrab
            ) {
                return false
            }
            return true
        }

        internal fun resolveMediaBadgeTag(
            payloadType: PayloadType,
            fileName: String,
            isLivePhotoFormat: Boolean = false,
            isAnimatedFormat: Boolean = false
        ): String? = when {
            payloadType == PayloadType.LIVE_PHOTO ||
                isLivePhotoFormat ||
                fileName.startsWith("MVIMG_", ignoreCase = true) -> BADGE_TAG_LIVE_PHOTO
            payloadType == PayloadType.GIF ||
                isAnimatedFormat ||
                fileName.endsWith(".gif", ignoreCase = true) -> BADGE_TAG_GIF
            else -> null
        }

        internal enum class CaptureMorphMode {
            ABSORB_IN_PLACE,
            SHRINK_INTO_FINGER,
            FLY_TO_STACK
        }

        internal data class MorphFrameRect(
            val left: Float,
            val top: Float,
            val right: Float,
            val bottom: Float,
            val cornerRadius: Float
        )

        internal fun classifyCaptureMorphMode(
            srcLeft: Int,
            srcTop: Int,
            srcRight: Int,
            srcBottom: Int,
            destCX: Int,
            destCY: Int,
            destW: Int,
            destH: Int
        ): CaptureMorphMode {
            val w = (srcRight - srcLeft).coerceAtLeast(1)
            val h = (srcBottom - srcTop).coerceAtLeast(1)
            val cx = (srcLeft + srcRight) * 0.5f
            val cy = (srcTop + srcBottom) * 0.5f
            val dist = hypot(destCX - cx, destCY - cy)
            val isOverTarget = (destCX in srcLeft..srcRight && destCY in srcTop..srcBottom) ||
                dist < maxOf(w, h) * 0.48f
            if (!isOverTarget) {
                return CaptureMorphMode.FLY_TO_STACK
            }
            return if (w > destW * 1.25f || h > destH * 1.25f) {
                CaptureMorphMode.SHRINK_INTO_FINGER
            } else {
                CaptureMorphMode.ABSORB_IN_PLACE
            }
        }

        internal fun evaluateHyperLauncherMorphFrame(
            srcLeft: Float,
            srcTop: Float,
            srcRight: Float,
            srcBottom: Float,
            destCX: Float,
            destCY: Float,
            destW: Float,
            destH: Float,
            srcRadius: Float,
            destRadius: Float,
            tx: Float,
            ty: Float,
            ts: Float
        ): MorphFrameRect {
            val srcW = (srcRight - srcLeft).coerceAtLeast(1f)
            val srcH = (srcBottom - srcTop).coerceAtLeast(1f)
            val srcCX = (srcLeft + srcRight) * 0.5f
            val srcCY = (srcTop + srcBottom) * 0.5f
            val cx = srcCX + (destCX - srcCX) * tx
            val cy = srcCY + (destCY - srcCY) * ty
            val w = (srcW + (destW - srcW) * ts).coerceAtLeast(1f)
            val h = (srcH + (destH - srcH) * ts).coerceAtLeast(1f)
            val r = (srcRadius + (destRadius - srcRadius) * ts).coerceIn(0f, minOf(w, h) * 0.5f)
            return MorphFrameRect(
                left = cx - w * 0.5f,
                top = cy - h * 0.5f,
                right = cx + w * 0.5f,
                bottom = cy + h * 0.5f,
                cornerRadius = r
            )
        }

        @Volatile
        private var instance: PortalOverlayController? = null

        fun getInstance(context: Context): PortalOverlayController {
            val appCtx = context.applicationContext ?: context
            return instance ?: synchronized(this) {
                instance ?: PortalOverlayController(appCtx).also { instance = it }
            }
        }

        fun isAnyOverlayActiveNonCreating(): Boolean =
            runCatching { instance?.isAnyOverlayActive() == true }.getOrDefault(false)

        fun hideChargingHaloForCaptureIfInitialized() {
            val inst = instance ?: return
            runCatching { inst.hideChargingHaloForCaptureSync() }
        }

        internal fun computeProgressiveScrollStepDp(depthDp: Float, edgeZoneDp: Float = 48f): Float {
            if (depthDp <= 0f) return 0f
            val edgeProgress = (depthDp / edgeZoneDp).coerceIn(0f, 1f)
            val outsideProgress = ((depthDp - edgeZoneDp) / 140f).coerceIn(0f, 1.4f)
            return (1.5f + 4.0f * edgeProgress * edgeProgress + 24.0f * outsideProgress * outsideProgress)
                .coerceAtMost(38f)
        }

        internal fun computeAutoScrollStepDp(
            rawY: Float,
            scrollTop: Float,
            scrollBottom: Float,
            dockBottom: Float,
            hasPinnedZone: Boolean,
            canScrollUp: Boolean,
            canScrollDown: Boolean,
            density: Float
        ): Float {
            if (density <= 0f) return 0f
            val edgeZoneDp = 48f
            val edgeZonePx = edgeZoneDp * density

            if (rawY < scrollTop + edgeZonePx && canScrollUp) {
                val depthDp = ((scrollTop + edgeZonePx) - rawY) / density
                return -computeProgressiveScrollStepDp(depthDp, edgeZoneDp)
            }

            if (hasPinnedZone) {
                val pinnedGuardBottom = dockBottom + 12f * density
                // Never scroll while the dragged card/finger is hovering over the fixed bottom utility zone.
                if (rawY >= scrollBottom && rawY <= pinnedGuardBottom) {
                    return 0f
                }
                if (rawY > pinnedGuardBottom && canScrollDown) {
                    val depthDp = edgeZoneDp + (rawY - pinnedGuardBottom) / density
                    return computeProgressiveScrollStepDp(depthDp, edgeZoneDp)
                }
                if (rawY > scrollBottom - edgeZonePx && rawY < scrollBottom && canScrollDown) {
                    val depthDp = (rawY - (scrollBottom - edgeZonePx)) / density
                    return computeProgressiveScrollStepDp(depthDp, edgeZoneDp)
                }
            } else {
                if (rawY > scrollBottom - edgeZonePx && canScrollDown) {
                    val depthDp = (rawY - (scrollBottom - edgeZonePx)) / density
                    return computeProgressiveScrollStepDp(depthDp, edgeZoneDp)
                }
            }
            return 0f
        }

        internal data class CollectPulseSpec(
            val pulseScale: Float,
            val settleScale: Float,
            val allowSettleOvershoot: Boolean
        )

        internal fun computeCollectPulseSpec(
            isWindowGlass: Boolean,
            restScale: Float
        ): CollectPulseSpec {
            return if (isWindowGlass) {
                val clampedRest = restScale.coerceIn(0.5f, 1f)
                CollectPulseSpec(
                    pulseScale = (clampedRest * 0.94f).coerceAtMost(1f),
                    settleScale = clampedRest,
                    allowSettleOvershoot = false
                )
            } else {
                CollectPulseSpec(
                    pulseScale = restScale * 1.06f,
                    settleScale = restScale,
                    allowSettleOvershoot = true
                )
            }
        }

        private const val THUMB_MAX_TEXTURE_DIM_PX = 4096
        private const val THUMB_MAX_SAFE_HEIGHT_PX = 3584
        private const val THUMB_MAX_PIXELS = 2_000_000L

        internal fun shouldAcceptImageResolutionUpgrade(
            existingW: Int,
            existingH: Int,
            existingBytes: Long,
            candidateW: Int,
            candidateH: Int,
            candidateBytes: Long
        ): Boolean {
            if (candidateW <= 0 || candidateH <= 0) return false
            if (existingW <= 0 || existingH <= 0) return true
            val existingArea = existingW.toLong() * existingH.toLong()
            val candidateArea = candidateW.toLong() * candidateH.toLong()
            if (candidateArea > existingArea) return true
            return candidateArea == existingArea && candidateBytes > (existingBytes * 1.15).toLong()
        }

        internal fun shouldUpgradeSessionMatch(
            activeSourcePkg: String,
            activeTouchX: Float,
            activeTouchY: Float,
            upgradeSourcePkg: String,
            upgradeTouchX: Float,
            upgradeTouchY: Float,
            maxDistancePx: Float
        ): Boolean {
            if (activeSourcePkg.isBlank() || activeSourcePkg != upgradeSourcePkg) return false
            if (upgradeTouchX < 0f || upgradeTouchY < 0f) return true
            if (activeTouchX < 0f || activeTouchY < 0f) return true
            return hypot(upgradeTouchX - activeTouchX, upgradeTouchY - activeTouchY) <= maxDistancePx
        }

        internal fun isOversizedContainerRect(
            rawW: Int,
            rawH: Int,
            screenW: Int,
            screenH: Int,
            edgeMarginPx: Int
        ): Boolean {
            if (screenW <= 0 || screenH <= 0) return false
            val nearFullWidth = rawW >= (screenW * 0.90f).roundToInt() || rawW >= screenW - edgeMarginPx
            val nearFullHeight = rawH >= (screenH * 0.68f).roundToInt()
            return nearFullWidth && nearFullHeight
        }

        internal fun inferMimeTypeWithoutIo(
            payloadType: PayloadType,
            imagePath: String?
        ): String {
            if (payloadType == PayloadType.LIVE_PHOTO) return "image/jpeg"
            val name = imagePath?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
            if (name.startsWith("MVIMG_", ignoreCase = true)) return "image/jpeg"
            if (payloadType == PayloadType.GIF) return "image/gif"
            return when (name.substringAfterLast('.', "").lowercase()) {
                "gif" -> "image/gif"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "heic" -> "image/heic"
                "heif" -> "image/heif"
                "avif" -> "image/avif"
                "bmp" -> "image/bmp"
                else -> "image/jpeg"
            }
        }

        internal fun computeThumbnailSampleSize(
            outWidth: Int,
            outHeight: Int,
            reqWidth: Int,
            maxHeightPx: Int = THUMB_MAX_SAFE_HEIGHT_PX,
            maxPixels: Long = THUMB_MAX_PIXELS
        ): Int {
            if (outWidth <= 0 || outHeight <= 0) return 1
            val safeReqW = reqWidth.coerceAtLeast(1)
            val safeMaxH = maxHeightPx.coerceIn(1, THUMB_MAX_TEXTURE_DIM_PX)
            val safeMaxPixels = maxPixels.coerceAtLeast(1L)
            var sample = 1
            while (sample < 1024) {
                val sampledW = (outWidth / sample).coerceAtLeast(1)
                val sampledH = (outHeight / sample).coerceAtLeast(1)
                val pixels = sampledW.toLong() * sampledH.toLong()
                if (sampledW <= safeReqW * 2 &&
                    sampledH <= safeMaxH &&
                    sampledW <= THUMB_MAX_TEXTURE_DIM_PX &&
                    pixels <= safeMaxPixels
                ) {
                    break
                }
                sample *= 2
            }
            return sample
        }
    }
}
