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
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.ColorDrawable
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
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.view.animation.OvershootInterpolator
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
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
import com.hyperhalo.core.IntentRouter
import com.hyperhalo.core.LiveBackdropLumaClient
import com.hyperhalo.core.NativeSidebarGeometry
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.PortalBridgeProvider
import com.hyperhalo.core.PortalPayload
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.PortalSide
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
import com.hyperhalo.core.TopHintKind
import com.hyperhalo.core.TransferStationStore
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
    private val pendingDismissDialogs = mutableSetOf<Dialog>()

    private var pendingDragDialog: Dialog? = null
    private var pendingDragX = 0
    private var pendingDragY = 0
    private var pendingHoverRawX = 0f
    private var pendingHoverRawY = 0f
    private var pendingDragHoverHandler: ((Float, Float) -> Unit)? = null
    private var hasPendingDragFrame = false
    private var dragFrameScheduled = false
    private val dragFrameCallback = Choreographer.FrameCallback {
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
        if (dlg != null && dlg.isShowing) {
            updateDialogWindowPosition(dlg, x, y)
        }
        hoverHandler?.invoke(hx, hy)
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
            activePointerCallback?.invoke(msg.what, msg.arg1.toFloat(), msg.arg2.toFloat())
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
            transferStationController.hideTriggerButton(animate = true)
        } else if (transferStationController.isTriggerShowing) {
            if (!isNativeToolBoxShowing()) {
                handleNativeSidebarHidden()
                return
            }
            val rect = lastObservedSidebarRect ?: return
            transferStationController.showOrUpdateTriggerButton(
                sidebarRect = rect,
                count = items.size,
                isDark = isSystemDarkMode()
            ) { side, sidebarRect ->
                openTransferStation(side, sidebarRect)
            }
        }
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
            handleNativeSidebarShown(existingRect)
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
            transferStationController.hideTriggerButton(animate = false)
            return
        }
        val count = TransferStationStore.count()
        if (count <= 0) {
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
        DiagnosticLogger.i(
            "NativeSidebar",
            "show trigger rect=$rect exact=$currentSessionHasExact wmsNarrow=$lastShownWmsNarrow"
        )
        transferStationController.showOrUpdateTriggerButton(
            sidebarRect = rect,
            count = count,
            isDark = isSystemDarkMode()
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
        transferStationController.hideTriggerButton(animate = false)
        openTransferStation(side, rect)
    }

    internal fun onCollectItemFromBridge(payload: PortalPayload) {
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

        dismissOverlayImmediate()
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
                target.view.animate()
                    .scaleX(0.88f)
                    .scaleY(0.88f)
                    .setDuration(75L)
                    .withEndAction {
                        target.view.animate().scaleX(1f).scaleY(1f).setDuration(85L).start()
                    }
                    .start()
                backdropView?.animate()?.cancel()
                backdropView?.animate()?.alpha(0f)?.setDuration(115L)?.start()
                if (dDialog.isShowing && (dDialog.window?.attributes?.alpha ?: 0f) > 0.01f) {
                    val curX = dDialog.window?.attributes?.x ?: dp(11)
                    val curAlpha = dDialog.window?.attributes?.alpha ?: 1f
                    animateDialogWindow(
                        dialog = dDialog,
                        fromX = curX,
                        toX = -dp(56),
                        fromAlpha = curAlpha,
                        toAlpha = 0f,
                        durationMs = 120L,
                        interpolator = AccelerateInterpolator()
                    )
                }
                transferStationController.animateLiveDragCardSuctionTo(targetCX, targetCY, 125L) {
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
                        v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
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
                    v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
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
        var dragHoverTarget: DockTarget? = null
        var transferHoverLastHapticMs = 0L
        val transferHoverElevationPx = dp(4).toFloat()
        val pinnedHoverColor = Color.parseColor(if (isDark) "#38FFFFFF" else "#7AFFFFFF")
        val pinnedHoverStroke = Color.parseColor(if (isDark) "#59FFFFFF" else "#B8FFFFFF")
        val setDragHover: (DockTarget?) -> Unit = { next ->
            if (next !== dragHoverTarget) {
                dragHoverTarget?.let { prev ->
                    prev.view.animate()
                        .setStartDelay(0L)
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationZ(0f)
                        .setDuration(OverlayDesignTokens.HOVER_MS)
                        .setInterpolator(OverlayDesignTokens.hoverInterpolator())
                        .start()
                    (prev.highlightView.background as? GradientDrawable)?.apply {
                        setColor(Color.TRANSPARENT)
                        setStroke(0, Color.TRANSPARENT)
                    }
                }
                dragHoverTarget = next
                next?.let { cur ->
                    val targetZ = if (cur.isPinned) 0f else transferHoverElevationPx
                    cur.view.animate()
                        .setStartDelay(0L)
                        .scaleX(1.12f)
                        .scaleY(1.12f)
                        .translationZ(targetZ)
                        .setDuration(OverlayDesignTokens.HOVER_MS)
                        .setInterpolator(OverlayDesignTokens.hoverInterpolator())
                        .start()
                    if (cur.isPinned) {
                        (cur.highlightView.background as? GradientDrawable)?.apply {
                            setColor(pinnedHoverColor)
                            setStroke(dp(1).coerceAtLeast(1), pinnedHoverStroke)
                        }
                    }
                    val nowMs = SystemClock.uptimeMillis()
                    if (nowMs - transferHoverLastHapticMs >= 55L) {
                        transferHoverLastHapticMs = nowMs
                        cur.view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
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
                    setDragHover(findDockTargetByLocalY(event.y))
                    true
                }
                DragEvent.ACTION_DRAG_EXITED -> {
                    setDragHover(null)
                    true
                }
                DragEvent.ACTION_DROP -> {
                    // Always read session from controller — event.localState is null across windows!
                    val session = transferStationController.activeNativeDragSession()
                        ?: (event.localState as? TransferStationController.NativeDragSession)
                    val chosen = dragHoverTarget ?: findDockTargetByLocalY(event.y)
                    setDragHover(null)
                    if (session != null && chosen != null) {
                        transferStationController.markDropConsumedByDock()
                        dockCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        mainHandler.post {
                            executeStashTarget(chosen, session.items, session.itemIds)
                        }
                        true
                    } else {
                        false
                    }
                }
                DragEvent.ACTION_DRAG_ENDED -> {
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
            val interp = DecelerateInterpolator(1.6f)
            dockTargets.forEachIndexed { idx, dt ->
                val animTarget = (dt.view as? ViewGroup)?.getChildAt(0) ?: dt.view
                animTarget.animate().cancel()
                animTarget.alpha = 0f
                animTarget.scaleX = 0.90f
                animTarget.scaleY = 0.90f
                animTarget.translationY = dp(8).toFloat()
                animTarget.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setStartDelay(idx.coerceAtMost(8) * 20L)
                    .setDuration(175L)
                    .setInterpolator(interp)
                    .start()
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
                    durationMs = 140L,
                    interpolator = AccelerateInterpolator()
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
                            .setInterpolator(enterInterpolator)
                            .start()
                        animateDialogWindow(
                            dialog = dDialog,
                            fromX = slideFromX,
                            toX = dp(11),
                            fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                            toAlpha = 1f,
                            durationMs = 165L,
                            interpolator = enterInterpolator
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

        val dockCardLoc = IntArray(2)
        val dockScrollLoc = IntArray(2)
        val density = appContext.resources.displayMetrics.density
        transferStationController.showPanel(
            side = side,
            isDark = isDark,
            anchorCenterY = nativeSidebarRect.centerY,
            anchorRefH = nativeSidebarRect.height,
            foregroundPackage = foregroundPkg,
            onPrepareBeforeNativeDrag = {
                // Anchor HyperHaloDock in Z-Slot 2 BEFORE TransferStationController adds the drag back-stack (Slot 3) and front card (Slot 4).
                preShowHiddenTransferDock()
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
                        setDragHover(updateTransferHoverState())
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
                    val hit = updateTransferHoverState()
                    setDragHover(hit)
                    choreographer.postFrameCallback(transferAutoScrollFrame)
                }
                activeAutoScrollStop = stopTransferAutoScroll
                val transferSwipeRouter = SecondarySwipeRouter(
                    dockViewProvider = {
                        if (activeDockSide != null && dDialog.isShowing && dockCard.width > 0) dockCard else null
                    },
                    dockScrollView = dockScroll,
                    isDockOnRight = { activeDockSide == PortalSide.RIGHT },
                    density = density,
                    onDockScrolled = {
                        setDragHover(updateTransferHoverState())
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
                            val nowMs = SystemClock.uptimeMillis()
                            if (dragFirstRawX < 0f) {
                                dragFirstRawX = rawX
                                startedInRightEdge = rawX >= screenW - edgeTriggerPx
                                startedInLeftEdge = rawX <= edgeTriggerPx
                            }
                            if (rawX < screenW - edgeTriggerPx) startedInRightEdge = false
                            if (rawX > edgeTriggerPx) startedInLeftEdge = false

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
                            transferStationController.updateLiveDragCardPosition(
                                rawX = rawX,
                                rawY = rawY,
                                hoveringDock = hit != null
                            )
                        }
                    }
                }
                setPointerSessionActive(active = true, pilfer = false, requireFingerDown = false, force = true)
            },
            onNativeDragFinished = {
                activeAutoScrollStop?.invoke()
                activeAutoScrollStop = null
                activeDockSide = null
                activePointerCallback = null
                setPointerSessionActive(false)
                dismissOverlayImmediate()
            },
            onResolvePendingDockDrop = { session ->
                activeAutoScrollStop?.invoke()
                activeAutoScrollStop = null
                val chosen = dragHoverTarget
                setDragHover(null)
                if (chosen != null) {
                    activeDockSide = null
                    activePointerCallback = null
                    setPointerSessionActive(false)
                    dockCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    executeStashTarget(chosen, session.items, session.itemIds)
                    true
                } else {
                    false
                }
            },
            onEmptyDropRestore = {
                activeAutoScrollStop?.invoke()
                activeAutoScrollStop = null
                activePointerCallback = null
                setPointerSessionActive(false)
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
        val effectiveForceSmartHold = forceSmartHold || flashBarometerTarget
        // Capture dedup: ignore redundant re-triggers of the same image while its portal is active.
        val incomingImgPath = payload.imagePath
        val existingImgPath = activePortalImagePath
        if (!openBigBangDirectly &&
            !dismissing &&
            dragDialog?.isShowing == true &&
            activePortalPayloadType != null &&
            activePortalPayloadType != PayloadType.TEXT &&
            activePortalPayloadType != PayloadType.LINK &&
            !payload.isTextLike &&
            !incomingImgPath.isNullOrBlank() &&
            !existingImgPath.isNullOrBlank() &&
            (SystemClock.uptimeMillis() - overlayShownAtUptimeMs) < 2500L
        ) {
            val incomingFile = File(incomingImgPath)
            val existingFile = File(existingImgPath)
            if (incomingFile.isFile && existingFile.isFile) {
                val decision = if (incomingImgPath == existingImgPath) {
                    TransferStationStore.ImageDedupDecision.DUPLICATE
                } else {
                    TransferStationStore.decideImageDedup(
                        existingType = activePortalPayloadType!!,
                        incomingType = payload.type,
                        existingFp = ImageDeduplicator.computeForFile(existingFile),
                        incomingFp = ImageDeduplicator.computeForFile(incomingFile),
                        existingBytes = existingFile.length(),
                        incomingBytes = incomingFile.length()
                    )
                }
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
                            return
                        }
                    }
                    TransferStationStore.ImageDedupDecision.DUPLICATE -> {
                        SystemToastHelper.show(appContext, "已抓取过该图片")
                        return
                    }
                    TransferStationStore.ImageDedupDecision.DISTINCT -> Unit
                }
            }
        }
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
                    return
                }
            }
            startChargingSequence(payload)
            return
        }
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
                return
            }
        }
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
            interpolator = DecelerateInterpolator(1.2f)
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
                                duration = 145L
                                interpolator = OverlayDesignTokens.enterInterpolator()
                                addUpdateListener { a ->
                                    val bf = a.animatedFraction
                                    val s = 1f + 0.12f * bf
                                    completedView.scaleX = s
                                    completedView.scaleY = s
                                    completedView.alpha = 1f - bf
                                    completedView.sweepAngle = startBurstAngle + bf * 55f
                                }
                                addListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        runCatching { windowManager?.removeView(completedView) }
                                    }
                                })
                            }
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
                .setInterpolator(OverlayDesignTokens.exitInterpolator())
                .start()
        }
        animateDialogWindow(
            dialog = dlg,
            fromX = null,
            toX = null,
            fromAlpha = curAlpha,
            toAlpha = 0f,
            durationMs = durationMs,
            interpolator = OverlayDesignTokens.exitInterpolator()
        ) {
            pendingDismissDialogs.remove(dlg)
            runCatching { dlg.dismiss() }
        }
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
            val copyVal = hint.copyValue
            val toastMsg = hint.copyToast
            fadeOutLingeringHint(95L)
            mainHandler.post {
                HyperFreeformLauncher.copyTextReliably(appContext, copyVal)
                SystemToastHelper.show(appContext, toastMsg)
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

        val lingerMs = if (hint.kind == TopHintKind.OTP_OR_PICKUP_CODE) 3200L else 2400L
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
                .setInterpolator(OverlayDesignTokens.exitInterpolator())
                .start()
        }
        animateDialogWindow(
            dialog = dlg,
            fromX = null,
            toX = null,
            fromAlpha = curAlpha,
            toAlpha = 0f,
            durationMs = durationMs,
            interpolator = OverlayDesignTokens.exitInterpolator()
        ) {
            pendingDismissDialogs.remove(dlg)
            runCatching { dlg.dismiss() }
        }
    }

    private fun fadeOutAndDismissDialog(
        dlg: Dialog,
        contentView: View?,
        isWindowGlass: Boolean,
        durationMs: Long = 120L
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
        scaleTarget?.animate()?.cancel()
        scaleTarget?.animate()
            ?.scaleX(if (isWindowGlass) 0.84f else 0.76f)
            ?.scaleY(if (isWindowGlass) 0.84f else 0.76f)
            ?.setDuration(durationMs)
            ?.setInterpolator(AccelerateInterpolator())
            ?.start()
        val curAlpha = dlg.window?.attributes?.alpha ?: 1f
        animateDialogWindow(
            dialog = dlg,
            fromX = null,
            toX = null,
            fromAlpha = curAlpha,
            toAlpha = 0f,
            durationMs = durationMs,
            interpolator = AccelerateInterpolator()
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
                    ?.setInterpolator(OverlayDesignTokens.exitInterpolator())
                    ?.start()
                animateDialogWindow(
                    dialog = prevDlg,
                    fromX = null,
                    toX = null,
                    fromAlpha = prevAlpha,
                    toAlpha = 0f,
                    durationMs = 90L,
                    interpolator = OverlayDesignTokens.exitInterpolator()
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
                            .setDuration(70L)
                            .setInterpolator(OverlayDesignTokens.appleSmoothInterpolator())
                            .start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().cancel()
                        v.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(190L)
                            .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.72f, 12f))
                            .start()
                    }
                }
                false
            }
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                val copyVal = hint.copyValue
                val toastMsg = hint.copyToast
                val dlgSnapshot = topHintDialog
                val clickSessionTok = overlaySessionToken
                if (dlgSnapshot != null && dlgSnapshot.isShowing) {
                    fadeOutTopHintDialog(95L)
                    mainHandler.postDelayed({
                        if (overlaySessionToken == clickSessionTok) {
                            dismissOverlayImmediate()
                        }
                        HyperFreeformLauncher.copyTextReliably(appContext, copyVal)
                        SystemToastHelper.show(appContext, toastMsg)
                    }, 95L)
                } else {
                    dismissOverlayImmediate()
                    mainHandler.post {
                        HyperFreeformLauncher.copyTextReliably(appContext, copyVal)
                        SystemToastHelper.show(appContext, toastMsg)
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
        pillText.translationY = if (placedAbove) dp(7).toFloat() else -dp(7).toFloat()
        pillText.scaleX = 0.94f
        pillText.scaleY = 0.94f
        runCatching { dlg.show() }
        HyperMaterialHelper.runWhenMaterialReady(dlg) {
            if (topHintDialog !== dlg || dismissing || !dlg.isShowing) return@runWhenMaterialReady
            startTopHintLumaWatch(px, py, pillW, pillH, stopTitle = "HyperHaloBackdrop")
            pillText.animate()
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(200L)
                .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.82f, 10f))
                .start()
            animateDialogWindow(
                dialog = dlg,
                fromX = null,
                toX = null,
                fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                toAlpha = 1f,
                durationMs = 165L,
                interpolator = OverlayDesignTokens.enterInterpolator()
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
                .alpha(0f)
                .scaleX(0.88f)
                .scaleY(0.88f)
                .setDuration(135L)
                .setInterpolator(OverlayDesignTokens.exitInterpolator())
                .withEndAction { runCatching { windowManager?.removeView(view) } }
                .start()
        } else {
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
        // Retain incoming capture path across dismissOverlayImmediate so background pruning cannot
        // delete the active card file during charging -> lifted card handoff.
        val incomingPinnedPath = payload.imagePath?.trim()?.takeIf { it.isNotEmpty() }
        if (incomingPinnedPath != null) {
            PortalBridgeProvider.retainActiveCapturePaths(listOf(incomingPinnedPath))
        }
        try {
            dismissOverlayImmediate(
                preservePointerSession = fromLiveCharge,
                preserveQqUpgradeJob = keepQqJob
            )
            pinPortalCapturePath(incomingPinnedPath)
        } finally {
            if (incomingPinnedPath != null) {
                PortalBridgeProvider.releaseActiveCapturePaths(listOf(incomingPinnedPath))
            }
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
        val matches = IntentRouter.matchLocal(
            activePayload,
            installedPkgs,
            onlyInstalled = true,
            discoveredShareApps = shareSnapshot.apps
        ).ifEmpty {
            IntentRouter.matchLocal(
                activePayload,
                installedPkgs,
                onlyInstalled = false,
                discoveredShareApps = shareSnapshot.apps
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
                if (lifted.isWindowGlass) {
                    alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
                }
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
                                .setDuration(160L)
                                .setInterpolator(OverlayDesignTokens.appleSmoothInterpolator())
                                .start()
                        } else if (thumbBitmap != null && !thumbBitmap.isRecycled) {
                            imgView.background = null
                            imgView.setImageBitmap(thumbBitmap)
                            imgView.alpha = 0.72f
                            imgView.animate()
                                .alpha(1f)
                                .setDuration(160L)
                                .setInterpolator(OverlayDesignTokens.appleSmoothInterpolator())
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
            val interp = OverlayDesignTokens.appleSpringInterpolator(
                dampingRatio = if (fromRefresh) 0.76f else 0.82f,
                angularFreq = 10.5f
            )
            val startScale = if (fromRefresh) 0.85f else 0.90f
            val startOffsetY = dp(if (fromRefresh) 6 else 10).toFloat()
            val duration = if (fromRefresh) 210L else 220L
            views.forEachIndexed { idx, slotView ->
                val animTarget = (slotView as? ViewGroup)?.getChildAt(0) ?: slotView
                animTarget.animate().cancel()
                animTarget.alpha = 0f
                animTarget.scaleX = startScale
                animTarget.scaleY = startScale
                animTarget.translationY = startOffsetY
                val delayMs = idx.coerceAtMost(8) * 20L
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
                    val merged = TransferStationStore.mergeTexts(textItems)
                    dismissOverlayImmediate()
                    if (merged.isNotBlank()) {
                        mainHandler.post {
                            HyperFreeformLauncher.copyTextReliably(appContext, merged)
                            val msg = if (textItems.size > 1) "已合并复制 ${textItems.size} 条文字" else "已复制到剪贴板"
                            SystemToastHelper.show(appContext, msg)
                        }
                    }
                } else {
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
                        target.view.animate().cancel()
                        target.view.scaleX = 1.12f
                        target.view.scaleY = 1.12f
                        target.view.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(220L)
                            .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.68f, 12f))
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
                                    val updatedMatches = IntentRouter.matchLocal(
                                        nextPayload,
                                        installedPkgs,
                                        onlyInstalled = true,
                                        discoveredShareApps = shareSnapshot.apps
                                    ).ifEmpty {
                                        IntentRouter.matchLocal(
                                            nextPayload,
                                            installedPkgs,
                                            onlyInstalled = false,
                                            discoveredShareApps = shareSnapshot.apps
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
                                bigBangController?.setTempDragHoveringDock(dragController.isHoveringAnyTarget)
                            },
                            onDragFinish = { isUp, selectedText ->
                                if (dismissing) {
                                    return@BigBangPanelController BigBangPanelController.DropOutcome.LAUNCHED_AND_DISMISSED
                                }
                                val (hovered, stashCopy) = dragController.consumeHoverResult()
                                if (isUp && hovered != null) {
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
                        runCatching { controller.show() }.onFailure { err ->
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
                        interpolator = OverlayDesignTokens.appleSmoothInterpolator()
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
                                val ocrMatches = IntentRouter.matchLocal(
                                    activePayload,
                                    installedPkgs,
                                    onlyInstalled = true,
                                    discoveredShareApps = shareSnapshot.apps
                                ).ifEmpty {
                                    IntentRouter.matchLocal(
                                        activePayload,
                                        installedPkgs,
                                        onlyInstalled = false,
                                        discoveredShareApps = shareSnapshot.apps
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
                        interpolator = OverlayDesignTokens.appleSmoothInterpolator()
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
                                val ocrMatches = IntentRouter.matchLocal(
                                    activePayload,
                                    installedPkgs,
                                    onlyInstalled = true,
                                    discoveredShareApps = shareSnapshot.apps
                                ).ifEmpty {
                                    IntentRouter.matchLocal(
                                        activePayload,
                                        installedPkgs,
                                        onlyInstalled = false,
                                        discoveredShareApps = shareSnapshot.apps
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
                    scaleTarget?.animate()?.cancel()
                    scaleTarget?.animate()
                        ?.scaleX(0.18f)
                        ?.scaleY(0.18f)
                        ?.setDuration(170L)
                        ?.setInterpolator(AccelerateInterpolator(1.3f))
                        ?.start()
                    transferStationController.animateMultiCollectBackStackSuctionTo(targetCX, targetCY, 170L)
                    backdrop.animate().alpha(0f).setDuration(165L).start()

                    val toastMsg = if (savedCount > 1) {
                        "已存入 $savedCount 条到中转站（共 ${totalCount} 条）"
                    } else {
                        "已存入中转站（已有 ${totalCount} 条）"
                    }
                    val suctionAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = 170L
                        interpolator = AccelerateInterpolator(1.3f)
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
                        val immediateCopyText = latestMatch.queryText.ifBlank { activePayload.text }.trim()
                        if (immediateCopyText.isNotEmpty()) {
                            HyperFreeformLauncher.copyTextReliably(appContext, immediateCopyText)
                        }
                    }

                    target.view.animate()
                        .scaleX(0.88f)
                        .scaleY(0.88f)
                        .setDuration(75)
                        .withEndAction {
                            target.view.animate().scaleX(1f).scaleY(1f).setDuration(85).start()
                        }
                        .start()

                    val dragAlpha = pDialog.window?.attributes?.alpha ?: 1f
                    var executed = false
                    val triggerDockExit = {
                        val curX = dDialog.window?.attributes?.x ?: dp(11)
                        val curAlpha = dDialog.window?.attributes?.alpha ?: 1f
                        backdrop.animate()
                            .alpha(0f)
                            .setDuration(110L)
                            .setInterpolator(OverlayDesignTokens.exitInterpolator())
                            .start()
                        animateDialogWindow(
                            dialog = dDialog,
                            fromX = curX,
                            toX = -dp(64),
                            fromAlpha = curAlpha,
                            toAlpha = 0f,
                            durationMs = 110L,
                            interpolator = OverlayDesignTokens.exitInterpolator()
                        ) {
                            if (!executed) {
                                executed = true
                                executeTarget(target)
                            }
                        }
                    }
                    val exitSessionTok = overlaySessionToken
                    mainHandler.postDelayed({
                        if (!executed && overlaySessionToken == exitSessionTok && dDialog.isShowing) {
                            triggerDockExit()
                        }
                    }, 30L)

                    if (lifted.isWindowGlass) {
                        val activeSide = currentDockSide ?: side
                        val curDragX = pDialog.window?.attributes?.x ?: 0
                        val insertShift = if (activeSide == PortalSide.RIGHT) dp(24) else -dp(24)
                        pDialog.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) }?.animate()
                            ?.setStartDelay(0L)
                            ?.scaleX(0.72f)
                            ?.scaleY(0.72f)
                            ?.setDuration(115L)
                            ?.setInterpolator(OverlayDesignTokens.exitInterpolator())
                            ?.start()
                        transferStationController.animateMultiCollectBackStackExit(
                            targetScale = 0.72f,
                            targetAlpha = 0f,
                            shiftX = insertShift,
                            durationMs = 115L
                        )
                        animateDialogWindow(
                            dialog = pDialog,
                            fromX = curDragX,
                            toX = curDragX + insertShift,
                            fromAlpha = dragAlpha,
                            toAlpha = 0f,
                            durationMs = 115L,
                            interpolator = OverlayDesignTokens.exitInterpolator()
                        )
                    } else {
                        dragCard.animate()
                            .setStartDelay(0L)
                            .scaleX(0.22f)
                            .scaleY(0.22f)
                            .setDuration(115L)
                            .setInterpolator(OverlayDesignTokens.exitInterpolator())
                            .start()
                        transferStationController.animateMultiCollectBackStackExit(
                            targetScale = 0.22f,
                            targetAlpha = 0f,
                            durationMs = 115L
                        )

                        animateDialogWindow(
                            dialog = pDialog,
                            fromX = null,
                            toX = null,
                            fromAlpha = dragAlpha,
                            toAlpha = 0f,
                            durationMs = 115L,
                            interpolator = OverlayDesignTokens.exitInterpolator()
                        )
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
                            .setDuration(75L)
                            .setInterpolator(OverlayDesignTokens.exitInterpolator())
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
                                        .setDuration(210L)
                                        .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.66f, 11.5f))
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
                                val flipInterp = OverlayDesignTokens.appleSpringInterpolator(0.84f, 10.5f)
                                for ((id, sf) in surviving) {
                                    val oldTop = oldTopById[id] ?: continue
                                    val dy = oldTop - sf.top
                                    if (abs(dy) > 1) {
                                        sf.translationY += dy.toFloat()
                                        sf.animate()
                                            .setStartDelay(0L)
                                            .translationY(0f)
                                            .setDuration(210L)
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
                animTarget.alpha = 0f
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
            if (!dismissing && dragDialog === pDialog && backdrop.isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()) {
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
                val srcRect = resolveCaptureSrcRect(incoming, isImageChip)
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
                if (!ValueAnimator.areAnimatorsEnabled() || morphMode == CaptureMorphMode.ABSORB_IN_PLACE) {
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
                                surfaceAlpha = if (isInitialLift) 1f else 0.94f,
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
                                morphMode == CaptureMorphMode.SHRINK_INTO_FINGER && !isInitialLift -> 195L
                                morphMode == CaptureMorphMode.SHRINK_INTO_FINGER -> OverlayDesignTokens.CAPTURE_MORPH_SHRINK_MS
                                else -> OverlayDesignTokens.CAPTURE_MORPH_FLY_MS
                            }
                            val contactFraction = if (isInitialLift) 0.84f else 0.82f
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
                                        if (raw <= contactFraction) 1f
                                        else (1f - (raw - contactFraction) / (1f - contactFraction))
                                    } else {
                                        when {
                                            raw < 0.08f -> 0.94f + 0.06f * (raw / 0.08f)
                                            raw <= contactFraction -> 1f
                                            else -> 1f - (raw - contactFraction) / (1f - contactFraction)
                                        }
                                    }.coerceIn(0f, 1f)
                                    val rimAlpha = (0.15f + 0.85f * (raw / 0.35f).coerceIn(0f, 1f)).coerceIn(0f, 1f)
                                    val contentAlpha = (0.35f + 0.65f * ((raw - 0.15f) / 0.45f).coerceIn(0f, 1f)).coerceIn(0f, 1f)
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
            if (collectedItems.size > 1 &&
                activeVisibleCardW > 0 &&
                activeVisibleCardH > 0 &&
                (activeVisibleCardW != prevVisW || activeVisibleCardH != prevVisH)
            ) {
                val rx = pDialog.window?.attributes?.x ?: 0
                val ry = pDialog.window?.attributes?.y ?: 0
                transferStationController.showMultiCollectBackStack(
                    backItems = collectedItems.drop(1).take(2),
                    totalItemCount = collectedItems.size,
                    frontCardW = activeVisibleCardW,
                    frontCardH = activeVisibleCardH,
                    frontX = rx + activeDragInsetX,
                    frontY = ry + activeDragInsetY,
                    isDark = effectiveStackDark(),
                    initialScale = currentCardRestScale(),
                    enableCenterCutout = lifted.isWindowGlass
                )
            }
        }

        activeCollectAppendHandler = { incoming ->
            pendingUnscopedTapHintRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingUnscopedTapHintRunnable = null
            if (!dismissing && bigBangController == null && collectedItems.size < TransferStationStore.MAX_ITEMS && dragDialog === pDialog) {
                val isIncomingImage = SecondaryActions.isImagePayload(incoming) && !incoming.imagePath.isNullOrBlank()
                val trimmedText = incoming.text.trim()
                var upgradedExisting = false
                val isDuplicate = if (isIncomingImage) {
                    val incomingPath = incoming.imagePath!!
                    val exactDup = collectedItems.any { it.kind == StashItemKind.IMAGE && it.imagePath == incomingPath }
                    if (exactDup) {
                        true
                    } else {
                        val incomingFile = File(incomingPath)
                        val incomingFp = if (incomingFile.isFile) ImageDeduplicator.computeForFile(incomingFile) else null
                        if (incomingFp != null && (incomingFp.byteHashHex != null || incomingFp.dHash != null)) {
                            var matchedIdx = -1
                            var matchedDecision = TransferStationStore.ImageDedupDecision.DISTINCT
                            for (i in collectedItems.indices) {
                                val existing = collectedItems[i]
                                if (existing.kind != StashItemKind.IMAGE) continue
                                val ef = existing.imagePath?.let { File(it) } ?: continue
                                if (!ef.isFile) continue
                                val dec = TransferStationStore.decideImageDedup(
                                    existingType = existing.payloadType,
                                    incomingType = incoming.type,
                                    existingFp = ImageDeduplicator.computeForFile(ef),
                                    incomingFp = incomingFp,
                                    existingBytes = ef.length(),
                                    incomingBytes = incomingFile.length()
                                )
                                if (dec != TransferStationStore.ImageDedupDecision.DISTINCT) {
                                    matchedIdx = i
                                    matchedDecision = dec
                                    break
                                }
                            }
                            if (matchedDecision == TransferStationStore.ImageDedupDecision.UPGRADE_EXISTING && matchedIdx >= 0) {
                                val old = collectedItems[matchedIdx]
                                pinPortalCapturePath(incomingPath)
                                if (matchedIdx == 0 && old.imagePath == activePayload.imagePath) {
                                    activePortalUpgradeHandler?.invoke(incoming.type, incomingPath)
                                } else {
                                    collectedItems[matchedIdx] = old.copy(
                                        text = trimmedText.ifBlank { old.text },
                                        imagePath = incomingPath,
                                        mimeType = inferMimeTypeWithoutIo(incoming.type, incomingPath),
                                        payloadType = incoming.type
                                    )
                                }
                                upgradedExisting = true
                                false
                            } else {
                                matchedDecision == TransferStationStore.ImageDedupDecision.DUPLICATE
                            }
                        } else {
                            false
                        }
                    }
                } else {
                    trimmedText.isBlank() || collectedItems.any { it.kind == StashItemKind.TEXT && it.text.trim() == trimmedText }
                }
                if (isDuplicate && isIncomingImage) {
                    SystemToastHelper.show(appContext, "已抓取过该图片")
                }
                if (!isDuplicate && !upgradedExisting) {
                    val hadBackStackBefore = collectedItems.size > 1
                    val hadTextBefore = collectedItems.any { it.kind == StashItemKind.TEXT && it.text.isNotBlank() }
                    val newItem = if (isIncomingImage) {
                        val path = incoming.imagePath!!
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

                    val applyStackArrivalFeedback: (CaptureMorphMode) -> Unit = { morphMode ->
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
                            val impactMs = if (isInPlaceAbsorb) 65L else 75L
                            val settleMs = if (isInPlaceAbsorb) 155L else 145L
                            val settleInterp = if (isInPlaceAbsorb) {
                                OverlayDesignTokens.appleSpringInterpolator(0.74f, 11.5f)
                            } else if (pulse.allowSettleOvershoot) {
                                OverlayDesignTokens.appleSpringInterpolator(0.72f, 12f)
                            } else {
                                DecelerateInterpolator(1.6f)
                            }
                            scaleTarget?.resetPivot()
                            scaleTarget?.animate()?.cancel()
                            scaleTarget?.animate()
                                ?.scaleX(impactScale)
                                ?.scaleY(impactScale)
                                ?.setDuration(impactMs)
                                ?.setInterpolator(OverlayDesignTokens.enterInterpolator())
                                ?.withEndAction {
                                    val settle = computeCollectPulseSpec(lifted.isWindowGlass, currentCardRestScale())
                                    scaleTarget.resetPivot()
                                    scaleTarget.animate()
                                        .scaleX(settle.settleScale)
                                        .scaleY(settle.settleScale)
                                        .setDuration(settleMs)
                                        .setInterpolator(settleInterp)
                                        .start()
                                }?.start()
                            pendingBackStackPulseRunnable?.let { mainHandler.removeCallbacks(it) }
                            pendingBackStackPulseRunnable = null
                            if (hadBackStackBefore) {
                                transferStationController.animateMultiCollectBackStackScale(
                                    targetScale = impactScale,
                                    durationMs = impactMs,
                                    interpolator = OverlayDesignTokens.enterInterpolator()
                                )
                                val settleRunnable = Runnable {
                                    pendingBackStackPulseRunnable = null
                                    if (!dismissing && dragDialog === pDialog) {
                                        val settle = computeCollectPulseSpec(lifted.isWindowGlass, currentCardRestScale())
                                        transferStationController.animateMultiCollectBackStackScale(
                                            targetScale = settle.settleScale,
                                            durationMs = settleMs,
                                            interpolator = settleInterp
                                        )
                                    }
                                }
                                pendingBackStackPulseRunnable = settleRunnable
                                mainHandler.postDelayed(settleRunnable, impactMs)
                            }
                            val badgeHost = (if (lifted.isWindowGlass) dragRoot else dragCard) as? FrameLayout
                            if (badgeHost != null) {
                                val existingBadge = collectBadgeView
                                if (existingBadge == null) {
                                    val badge = transferStationController.createGlassCountBadge(
                                        count = collectedItems.size,
                                        isDark = effectiveStackDark(),
                                        onImage = !lifted.isWindowGlass
                                    )
                                    badge.scaleX = 0.35f
                                    badge.scaleY = 0.35f
                                    badge.alpha = 0f
                                    collectBadgeView = badge
                                    activeCollectBadgeView = badge
                                    badgeHost.addView(badge)
                                    badge.animate()
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .alpha(1f)
                                        .setDuration(235L)
                                        .setInterpolator(OverlayDesignTokens.appleBouncySpringInterpolator())
                                        .start()
                                } else {
                                    existingBadge.text = collectedItems.size.toString()
                                    existingBadge.animate().cancel()
                                    existingBadge.animate()
                                        .scaleX(1.34f)
                                        .scaleY(1.34f)
                                        .translationY(-dp(2).toFloat())
                                        .setDuration(80L)
                                        .setInterpolator(DecelerateInterpolator(1.5f))
                                        .withEndAction {
                                            existingBadge.animate()
                                                .scaleX(1f)
                                                .scaleY(1f)
                                                .translationY(0f)
                                                .setDuration(200L)
                                                .setInterpolator(OverlayDesignTokens.appleBouncySpringInterpolator())
                                                .start()
                                        }
                                        .start()
                                }
                            }
                            syncDragCardGeometry()
                            val rx = pDialog.window?.attributes?.x ?: curX
                            val ry = pDialog.window?.attributes?.y ?: curY
                            transferStationController.showMultiCollectBackStack(
                                backItems = collectedItems.drop(1).take(2).ifEmpty { backItemsSnapshot },
                                totalItemCount = collectedItems.size.coerceAtLeast(targetCount),
                                frontCardW = activeVisibleCardW,
                                frontCardH = activeVisibleCardH,
                                frontX = rx + activeDragInsetX,
                                frontY = ry + activeDragInsetY,
                                isDark = effectiveStackDark(),
                                initialScale = currentCardRestScale(),
                                enableCenterCutout = lifted.isWindowGlass,
                                animateFanIn = !hadBackStackBefore
                            )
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
                    durationMs = 220L,
                    interpolator = OverlayDesignTokens.appleSpringInterpolator(0.82f, 10f)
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

        if (!directBigBangMode) {
            secondaryCapsule.prepareWindowSlot()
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
            dragCard.alpha = 0f
            dragCard.scaleX = 0.84f
            dragCard.scaleY = 0.84f
        }
        if (!directBigBangMode) {
            if (flashTargetBorder) {
                spawnStandaloneTargetHaloFlash(payload, screenW, screenH)
            }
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

            val canPlayBorderLiftMorph = !lifted.isWindowGlass &&
                hasContentRect &&
                !isOversizedContainerRect(
                    payload.contentRight - payload.contentLeft,
                    payload.contentBottom - payload.contentTop,
                    screenW,
                    screenH,
                    dp(2)
                ) &&
                !continuousDragging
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
                    val initialMorphMode = if (canPlayBorderLiftMorph && backdrop.isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()) {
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
                    if (lifted.isWindowGlass) {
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
                                ?.setDuration(200L)
                                ?.setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.84f, 10f))
                                ?.start()
                        }
                        animateDialogWindow(
                            dialog = pDialog,
                            fromX = null,
                            toX = null,
                            fromAlpha = pDialog.window?.attributes?.alpha ?: HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                            toAlpha = 1f,
                            durationMs = OverlayDesignTokens.CARD_ENTER_MS,
                            interpolator = enterInterpolator
                        )
                    } else if (initialMorphMode == CaptureMorphMode.SHRINK_INTO_FINGER ||
                        initialMorphMode == CaptureMorphMode.FLY_TO_STACK
                    ) {
                        val preloadedBmp = (activeDragImageView?.drawable as? android.graphics.drawable.BitmapDrawable)
                            ?.bitmap
                            ?.takeIf { !it.isRecycled }
                        dragCard.translationX = 0f
                        dragCard.translationY = 0f
                        dragCard.alpha = 0f
                        dragCard.scaleX = 1f
                        dragCard.scaleY = 1f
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
                                    dragCard.animate().cancel()
                                    dragCard.alpha = 1f
                                    dragCard.scaleX = restScale
                                    dragCard.scaleY = restScale
                                }
                            },
                            { cancelHandle -> cancelInitialMorph = cancelHandle }
                        )
                    } else if (!ValueAnimator.areAnimatorsEnabled()) {
                        dragCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        dragCard.animate().cancel()
                        dragCard.alpha = 1f
                        dragCard.scaleX = currentCardRestScale()
                        dragCard.scaleY = currentCardRestScale()
                        dragCard.translationX = 0f
                        dragCard.translationY = 0f
                    } else {
                        dragCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        dragCard.scaleX = 0.92f
                        dragCard.scaleY = 0.92f
                        dragCard.alpha = 0f
                        dragCard.animate()
                            .setStartDelay(0L)
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .translationX(0f)
                            .translationY(0f)
                            .setDuration(175L)
                            .setInterpolator(OverlayDesignTokens.hyperLauncherScaleSpring())
                            .start()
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
                    durationMs = 145L,
                    interpolator = OverlayDesignTokens.exitInterpolator()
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
                if (!dockExpanded) {
                    val switchGen = ++dockSwitchGeneration
                    dockExpanded = true
                    activeDockExpanded = true
                    currentDockSide = newSide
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
                            durationMs = 190L,
                            interpolator = OverlayDesignTokens.appleSpringInterpolator(0.84f, 10f)
                        ) {
                            if (!dismissing && dockDialog === dDialog && dockSwitchGeneration == switchGen) {
                                startDockPinnedLumaWatches(resetCache = true)
                            }
                        }
                    }
                } else if (currentDockSide != newSide) {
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
                        durationMs = 95L,
                        interpolator = AccelerateInterpolator()
                    ) {
                        if (dismissing || dockDialog !== dDialog || !dDialog.isShowing ||
                            dockSwitchGeneration != switchGen
                        ) {
                            return@animateDialogWindow
                        }
                        val targetSide = currentDockSide ?: PortalSide.RIGHT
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
                            animateSlotViewsEntrance(dockTargets.map { it.view }, false)
                            animateDialogWindow(
                                dialog = dDialog,
                                fromX = dockEnterStartX,
                                toX = dp(11),
                                fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                                toAlpha = 1f,
                                durationMs = 185L,
                                interpolator = OverlayDesignTokens.appleSpringInterpolator(0.84f, 10f)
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

        // Image payloads: decode a QR code in the background when WeChat is in the dock so hovering WeChat offers QR scan.
        var qrText: String? = null
        val qrImagePath = payload.imagePath
        val hasWeChatSlot = dockTargets.any { SecondaryActions.isWeChatRule(it.match.rule) }
        if (hasWeChatSlot && !payload.isTextLike && !qrImagePath.isNullOrBlank()) {
            val qrSessionTok = overlaySessionToken
            qrDecodeJob?.cancel()
            qrDecodeJob = controllerScope.launch {
                val decoded = withContext(Dispatchers.Default) { QrCodeDecoder.decodeFile(qrImagePath) }
                if (!dismissing && overlaySessionToken == qrSessionTok && decoded != null) {
                    qrText = decoded
                    dragController.onQrDecoded()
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
                    val curCardX = pDialog.window?.attributes?.x ?: 0
                    val curCardY = pDialog.window?.attributes?.y ?: 0
                    val cardW = dragRoot.width.takeIf { it > 0 } ?: activeDragCardW.coerceAtLeast(dp(64))
                    val cardH = dragRoot.height.takeIf { it > 0 } ?: activeDragCardH.coerceAtLeast(dp(48))
                    val destX = subDest?.let { it.first - cardW / 2 }
                    val destY = subDest?.let { it.second - cardH / 2 }
                    if (lifted.isWindowGlass) {
                        pDialog.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) }?.animate()
                            ?.scaleX(0.58f)
                            ?.scaleY(0.58f)
                            ?.setDuration(suctionDur)
                            ?.setInterpolator(OverlayDesignTokens.exitInterpolator())
                            ?.start()
                    } else {
                        dragCard.animate()
                            .scaleX(0.24f)
                            .scaleY(0.24f)
                            .rotation(0f)
                            .setDuration(suctionDur)
                            .setInterpolator(OverlayDesignTokens.exitInterpolator())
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
                        interpolator = OverlayDesignTokens.exitInterpolator()
                    )
                    if (destX != null && destY != null) {
                        val suctionAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                            duration = suctionDur
                            interpolator = OverlayDesignTokens.exitInterpolator()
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
                            interpolator = OverlayDesignTokens.exitInterpolator(),
                            onEnd = finishSubLaunch
                        )
                    }
                }
            }
        }

        val effectiveSecondaryPayload: () -> PortalPayload = {
            if (activePayload.hasImage) {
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
                    bigBangController == null &&
                    SecondaryActions.supportsDwell(
                        target.match.rule,
                        effectiveSecondaryPayload(),
                        shareSnapshot.activitiesByPackage
                    )
            },
            subActionsFor = { target ->
                if (dismissing || bigBangController != null) {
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
                        qrText = qrText,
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
        activeAutoScrollStop = { dragController.stopAutoScroll() }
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
                                cancelInitialMorph?.invoke()
                                cancelInitialMorph = null
                                if (!lifted.isWindowGlass) {
                                    dragCard.animate()
                                        .setStartDelay(0L)
                                        .scaleX(1.05f)
                                        .scaleY(1.05f)
                                        .setDuration(90L)
                                        .setInterpolator(OverlayDesignTokens.hoverInterpolator())
                                        .start()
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
                            // Beat 2 fires when the morphing card lands on the stack.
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
                                    dragCard.animate()
                                        .setStartDelay(0L)
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .rotation(0f)
                                        .setDuration(200L)
                                        .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.78f, 10f))
                                        .start()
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
        lastDragTiltX = Int.MIN_VALUE
        currentDragTiltDeg = 0f
        val card = activeDragCard ?: return
        if (dragIsWindowGlass) return
        if (abs(card.rotation) > 0.05f) {
            card.animate()
                .rotation(0f)
                .setDuration(190L)
                .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.76f, 10f))
                .start()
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
            if (!dragIsWindowGlass && activeDragCard != null && activeDragCardRevealed) {
                val dx = if (lastDragTiltX != Int.MIN_VALUE) (x - lastDragTiltX).toFloat() else (x - prevX).toFloat()
                lastDragTiltX = x
                if (abs(dx) > 1.5f) {
                    val targetTilt = (dx * 0.24f).coerceIn(-5.5f, 5.5f)
                    currentDragTiltDeg = currentDragTiltDeg * 0.62f + targetTilt * 0.38f
                    activeDragCard?.rotation = currentDragTiltDeg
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
            stopWindowTitle = "HyperHaloBackdrop"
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
            stopWindowTitle = stopTitle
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
                    v.animate().cancel()
                    v.animate()
                        .setStartDelay(0L)
                        .scaleX(0.88f)
                        .scaleY(0.88f)
                        .setDuration(75L)
                        .setInterpolator(OverlayDesignTokens.appleSmoothInterpolator())
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .setStartDelay(0L)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(200L)
                        .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.72f, 12f))
                        .start()
                }
            }
            false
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

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            this.interpolator = interpolator
            var cancelled = false
            addUpdateListener { anim ->
                val win = dialog.window ?: return@addUpdateListener
                if (!dialog.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                val f = anim.animatedValue as Float
                val rawFrac = anim.animatedFraction
                val lp = win.attributes
                if (fromX != null && toX != null) {
                    lp.x = (fromX + (toX - fromX) * f).roundToInt()
                }
                lp.alpha = (fromAlpha + (toAlpha - fromAlpha) * rawFrac).coerceIn(0f, 1f)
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
        private val rippledDockViews = mutableSetOf<View>()
        private val slotStyleAnims = HashMap<View, ValueAnimator>()
        private val slotFillColors = HashMap<View, Int>()
        private val slotStrokeColors = HashMap<View, Int>()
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
            onCopyStashMorphChanged(true, true)
            dockCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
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
        private var lastHapticMs = 0L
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

        fun consumeHoverResult(): Pair<DockTarget?, Boolean> {
            stopAutoScroll()
            val target = activeTarget
            clearActive()
            val stashCopy = releasedAsCopyStash
            releasedAsCopyStash = false
            return target to stashCopy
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
                activeTarget?.let { prev ->
                    prev.view.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(90).start()
                    applySlotRestingStyle(prev)
                }
                activeTarget = null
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
                    val hoverInterp = OverlayDesignTokens.hoverInterpolator()
                    if (isWindowGlass) {
                        dragDialog.window?.let { win ->
                            val targetScale = if (nowHovering) 0.88f else 1f
                            val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
                            scaleTarget.resetPivot()
                            scaleTarget.animate().cancel()
                            scaleTarget.animate()
                                .setStartDelay(0L)
                                .scaleX(targetScale)
                                .scaleY(targetScale)
                                .setDuration(OverlayDesignTokens.HOVER_MS)
                                .setInterpolator(hoverInterp)
                                .start()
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
                        dragContent.animate()
                            .setStartDelay(0L)
                            .scaleX(targetScale)
                            .scaleY(targetScale)
                            .setDuration(OverlayDesignTokens.HOVER_MS)
                            .setInterpolator(hoverInterp)
                            .start()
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
                    val nowMs = SystemClock.uptimeMillis()
                    if (nowMs - lastHapticMs >= 55L) {
                        lastHapticMs = nowMs
                        dockCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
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
                    mainHandler.postDelayed(copyMorphRunnable, CAPSULE_DWELL_MS)
                }
                return
            }
            if (target.isPinned) return
            if (!supportsDwellFor(target)) return
            dwellTarget = target
            dwellElapsed = false
            mainHandler.postDelayed(dwellRunnable, CAPSULE_DWELL_MS)
        }

        private fun showCapsuleForActive() {
            val target = dwellTarget ?: return
            if (dismissing || activeCapsule !== capsule || activeTarget !== target) return
            val actions = subActionsFor(target)
            if (actions.isEmpty()) return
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
                        dockCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
            )
        }

        private fun updateDockHoverRipple(active: DockTarget?) {
            val springInterp = OverlayDesignTokens.appleSpringInterpolator(0.80f, 11f)
            val inwardDir = if (side == PortalSide.LEFT) 1f else -1f
            val nextRippled = HashMap<View, Triple<Float, Float, Float>>(4)
            if (active != null) {
                val activeZ = if (active.isPinned) 0f else appHoverElevationPx
                val activeNudge = if (active.isPinned) 0f else dp(3).toFloat() * inwardDir
                nextRippled[active.view] = Triple(1.14f, activeNudge, activeZ)
                if (!active.isPinned) {
                    val idx = dockTargets.indexOf(active)
                    if (idx >= 0) {
                        val neighborNudge = dp(1).toFloat() * 1.4f * inwardDir
                        for (nIdx in intArrayOf(idx - 1, idx + 1)) {
                            val neighbor = dockTargets.getOrNull(nIdx)
                            if (neighbor != null && !neighbor.isPinned) {
                                nextRippled[neighbor.view] = Triple(1.05f, neighborNudge, appHoverElevationPx * 0.35f)
                            }
                        }
                    }
                }
            }
            for (v in rippledDockViews) {
                if (v !in nextRippled) {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationX(0f)
                        .translationZ(0f)
                        .setDuration(130L)
                        .setInterpolator(springInterp)
                        .start()
                }
            }
            rippledDockViews.clear()
            for ((v, spec) in nextRippled) {
                rippledDockViews.add(v)
                v.animate()
                    .scaleX(spec.first)
                    .scaleY(spec.first)
                    .translationX(spec.second)
                    .translationZ(spec.third)
                    .setDuration(135L)
                    .setInterpolator(springInterp)
                    .start()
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
                duration = 95L
                interpolator = OverlayDesignTokens.appleSmoothInterpolator()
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
            releasedSub = capsule.highlighted
            releasedSubCenter = capsule.highlightedChipScreenCenter()
            releasedAsCopyStash = copyArmedForStash
            cancelCapsuleDwell(animate = !releasedAsCopyStash, resetCopyMorph = !releasedAsCopyStash)
            activeTarget?.let { prev ->
                applySlotRestingStyle(prev)
            }
            updateDockHoverRipple(null)
            activeTarget = null
            isHoveringDock = false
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
                        dragContent.animate()
                            .setStartDelay(0L)
                            .scaleX(1.05f)
                            .scaleY(1.05f)
                            .setDuration(150L)
                            .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.80f, 11f))
                            .start()
                        transferStationController.animateMultiCollectBackStackScale(1.05f, 150L)
                    } else {
                        dragDialog.window?.let { win ->
                            val st = HyperMaterialHelper.resolveScaleTargetView(win)
                            st.resetPivot()
                            st.animate().cancel()
                            st.animate()
                                .setStartDelay(0L)
                                .scaleX(1.04f)
                                .scaleY(1.04f)
                                .setDuration(150L)
                                .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.80f, 11f))
                                .start()
                        }
                        transferStationController.animateMultiCollectBackStackScale(1.04f, 150L)
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    if (!movedDuringTouch && hypot(event.rawX - downRawX, event.rawY - downRawY) > touchSlop) {
                        movedDuringTouch = true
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
                            dragContent.animate()
                                .setStartDelay(0L)
                                .scaleX(1f)
                                .scaleY(1f)
                                .rotation(0f)
                                .setDuration(190L)
                                .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.78f, 10f))
                                .start()
                            transferStationController.animateMultiCollectBackStackScale(1f, 190L)
                        } else {
                            dragDialog.window?.let { win ->
                                val st = HyperMaterialHelper.resolveScaleTargetView(win)
                                st.animate().cancel()
                                st.animate()
                                    .setStartDelay(0L)
                                    .scaleX(1f)
                                    .scaleY(1f)
                                    .setDuration(190L)
                                    .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.78f, 10f))
                                    .start()
                            }
                            transferStationController.animateMultiCollectBackStackScale(1f, 190L)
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

        val exitInterp = OverlayDesignTokens.exitInterpolator()
        val driftY = dp(10).toFloat()
        if (dragIsWindowGlass) {
            dragDialog?.window?.let { HyperMaterialHelper.resolveScaleTargetView(it) }?.let { st ->
                st.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                st.animate()
                    .setStartDelay(0L)
                    .scaleX(0.78f)
                    .scaleY(0.78f)
                    .translationY(driftY)
                    .setDuration(150L)
                    .setInterpolator(exitInterp)
                    .start()
            }
            transferStationController.animateMultiCollectBackStackExit(
                targetScale = 0.78f,
                targetAlpha = 0f,
                durationMs = 150L
            )
        } else {
            dragContent?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            dragContent?.animate()
                ?.setStartDelay(0L)
                ?.scaleX(0.58f)
                ?.scaleY(0.58f)
                ?.translationY(driftY)
                ?.setDuration(150L)
                ?.setInterpolator(exitInterp)
                ?.start()
            transferStationController.animateMultiCollectBackStackExit(
                targetScale = 0.58f,
                targetAlpha = 0f,
                durationMs = 150L
            )
        }

        dragDialog?.let { dlg ->
            val curAlpha = dlg.window?.attributes?.alpha ?: 1f
            animateDialogWindow(dlg, null, null, curAlpha, 0f, 145L, exitInterp)
        }

        backdrop?.animate()
            ?.setStartDelay(0L)
            ?.alpha(0f)
            ?.setDuration(OverlayDesignTokens.PANEL_EXIT_MS)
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
                durationMs = OverlayDesignTokens.PANEL_EXIT_MS,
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
            mainHandler.postDelayed(fallbackRun, 160L)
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
        badge.scaleX = 0.72f
        badge.scaleY = 0.72f
        host.addView(badge)
        badge.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(200L)
            .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.74f, 10.5f))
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
            val pad = dp(18)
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
            enableAmbient(0.55f)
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
        val pad = dp(18)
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
            enableAmbient(0.55f)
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
        if (!isGestureBarTransitioning && gestureBarChargeView == null) return
        val isMain = Looper.myLooper() == Looper.getMainLooper()
        if (isMain) {
            cancelGestureBarEdgeTransition(animate = false)
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                cancelGestureBarEdgeTransition(animate = false)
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
            presentFrozenCanvas(imagePath)
        } else {
            captureJob?.cancel()
            captureJob = controllerScope.launch {
                val result = RootScreenCapture.captureScreenToCache(appContext)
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
        if (!animate) {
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
                duration = 155L
                interpolator = OverlayDesignTokens.exitInterpolator()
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
                .scaleX(0.90f)
                .scaleY(0.90f)
                .translationY(dp(6).toFloat())
                .setDuration(140L)
                .setInterpolator(OverlayDesignTokens.exitInterpolator())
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
                indicator.intensityFrac = 0f
                runCatching {
                    wm.addView(indicator, indicatorLp)
                    gifRecordIndicatorView = indicator
                }
                controlPill.alpha = 0f
                controlPill.scaleX = 0.88f
                controlPill.scaleY = 0.88f
                controlPill.translationY = dp(8).toFloat()
                runCatching {
                    wm.addView(controlPill, controlLp)
                    gifRecordControlView = controlPill
                }
                gifRecordFadeAnimator?.cancel()
                gifRecordFadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 240L
                    interpolator = OverlayDesignTokens.enterInterpolator()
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
                    .setDuration(210L)
                    .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.80f, 10f))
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
        val enterInterp = OverlayDesignTokens.enterInterpolator()
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                if (f <= 0.38f) {
                    val e = enterInterp.getInterpolation(f / 0.38f)
                    glow.progress = 0.25f + 0.75f * e
                    glow.sweepAngle = 110f * e
                    glow.whiteCoreBoost = 0.72f * e
                    glow.innerFillGlowAlpha = 0.10f * e
                    val s = 1.035f - 0.035f * e
                    glow.scaleX = s
                    glow.scaleY = s
                    glow.alpha = 1f
                } else {
                    val e = enterInterp.getInterpolation((f - 0.38f) / 0.62f)
                    glow.progress = 1f - 0.40f * e
                    glow.sweepAngle = 110f + 85f * e
                    glow.whiteCoreBoost = 0.72f * (1f - e)
                    glow.innerFillGlowAlpha = 0.10f * (1f - e)
                    val s = 1f - 0.015f * e
                    glow.scaleX = s
                    glow.scaleY = s
                    glow.alpha = (1f - e).coerceIn(0f, 1f)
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
        if (!ValueAnimator.areAnimatorsEnabled()) return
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

    fun triggerBarometerDirectCapture(sourcePkg: String, touchX: Float, touchY: Float) {
        pendingBarometerFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingBarometerFallbackRunnable = null
        barometerDirectCapturePendingUptimeMs = 0L
        barometerDirectCapturePendingPkg = ""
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
            barometerDirectCapturePendingUptimeMs = SystemClock.uptimeMillis()
            barometerDirectCapturePendingPkg = targetPkg
            val fallback = Runnable {
                pendingBarometerFallbackRunnable = null
                barometerDirectCapturePendingUptimeMs = 0L
                barometerDirectCapturePendingPkg = ""
                if (dragDialog?.isShowing != true && !isCharging && screenRegionCaptureController?.isShowing != true) {
                    openGestureBarScreenCapture(null, targetPkg, captured = false)
                }
            }
            pendingBarometerFallbackRunnable = fallback
            mainHandler.postDelayed(fallback, 320L)
        } else {
            openGestureBarScreenCapture(null, targetPkg, captured = false)
        }
    }

    fun dismissOverlayImmediate(
        preservePointerSession: Boolean = false,
        preserveLingeringHint: Boolean = false,
        preserveQqUpgradeJob: Boolean = false
    ) {
        overlaySessionToken++
        pendingDismissFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingDismissFallbackRunnable = null
        pendingBarometerFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingBarometerFallbackRunnable = null
        barometerDirectCapturePendingUptimeMs = 0L
        barometerDirectCapturePendingPkg = ""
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
        currentDragTiltDeg = 0f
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
        activeAutoScrollStop?.invoke()
        activeAutoScrollStop = null
        activeSecondarySwipeRouter?.let { router ->
            router.onCancel(0f, 0f)
            router.reset()
        }
        activeSecondarySwipeRouter = null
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
        transferStationController.hideTriggerButton(animate = false)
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
