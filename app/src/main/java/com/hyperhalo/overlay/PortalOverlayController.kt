package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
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
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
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
import com.hyperhalo.core.AicrOcrClient
import com.hyperhalo.core.BackdropContrastResolver
import com.hyperhalo.core.DiagnosticLogger
import com.hyperhalo.core.FxRateCache
import com.hyperhalo.core.GallerySaver
import com.hyperhalo.core.HyperFreeformLauncher
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.IntentRouter
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.PortalPayload
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.PortalSide
import com.hyperhalo.core.QuickConversionEngine
import com.hyperhalo.core.RootScreenCapture
import com.hyperhalo.core.RouteMatch
import com.hyperhalo.core.QrCodeDecoder
import com.hyperhalo.core.RouteRule
import com.hyperhalo.core.ScreenBackdropSampler
import com.hyperhalo.core.SecondaryActions
import com.hyperhalo.core.SubAction
import com.hyperhalo.core.SystemToastHelper
import com.hyperhalo.ui.BuiltInRuleIcons
import com.hyperhalo.xposed.SystemServerHook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private var conversionDialog: Dialog? = null
    private var activeConversionW: Int = 0
    private var activeConversionH: Int = 0
    private var activeDragCardW: Int = 0
    private var activeDragCardH: Int = 0
    private var bigBangController: BigBangPanelController? = null
    private var activeAnimatedDrawable: AnimatedImageDrawable? = null
    private var dragIsWindowGlass = false
    private var activeAutoScrollStop: (() -> Unit)? = null
    private var activeCapsule: SecondaryCapsule? = null

    private var captureJob: Job? = null
    private var ocrJob: Job? = null
    private var lumaCaptureJob: Job? = null
    private var cachedBackdropLuma: BackdropContrastResolver.LumaGrid? = null
    private var cachedBackdropUptimeMs: Long = 0L
    private var activeDragTextView: TextView? = null
    private var activeTextUseLight: Boolean? = null
    private var activeTextIsDarkTheme: Boolean = false
    private var lastAdaptiveColorCheckMs: Long = 0L
    private var textColorAnimator: ValueAnimator? = null
    private var overlayGuardJob: Job? = null
    private var systemDismissReceiver: BroadcastReceiver? = null
    private var screenshotObserver: ContentObserver? = null
    private var overlayShownAtUptimeMs: Long = 0L
    private var dismissing = false
    private var pointerSessionActive = false
    private var pointerSessionPilfered = false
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
            dialogAnimators.remove(dlg)?.let { anim ->
                anim.cancel()
                dlg.window?.let { win ->
                    val lp = win.attributes
                    if (lp.alpha < 0.99f && !lp.alpha.isNaN()) {
                        lp.alpha = 1f
                    }
                }
            }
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
    private var isCharging = false

    private var cachedInstalledPkgs: Set<String> = emptySet()
    private var lastPkgScanMs: Long = 0L
    private val roundedIconCache = LinkedHashMap<String, Bitmap>()

    private var activePointerCallback: ((Int, Float, Float) -> Unit)? = null
    private val pointerMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg: Message ->
            activePointerCallback?.invoke(msg.what, msg.arg1.toFloat(), msg.arg2.toFloat())
            true
        }
    )

    private var lastNightModeMask: Int =
        appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK

    private val configObserver = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val nextMask = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
            if (nextMask != lastNightModeMask) {
                lastNightModeMask = nextMask
                if (dockDialog?.isShowing == true) {
                    dismissOverlayImmediate()
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    init {
        PortalPrefs.init(appContext)
        appContext.registerComponentCallbacks(configObserver)
    }

    fun triggerScreenCapture(side: PortalSide) {
        if (!Settings.canDrawOverlays(appContext)) {
            Toast.makeText(appContext, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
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
                Toast.makeText(
                    appContext,
                    "截屏失败：${err.message ?: "请检查 Root 权限"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun showPortal(
        payload: PortalPayload,
        overrideSide: PortalSide? = null,
        forceSmartHold: Boolean = false
    ) {
        if (!Settings.canDrawOverlays(appContext)) {
            Toast.makeText(appContext, "请先在 HyperHalo 中授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (payload.requireCharge && overrideSide == null && !forceSmartHold) {
            startChargingSequence(payload)
            return
        }
        cancelChargingSequence(fadeOut = false)
        showPortalNow(payload, overrideSide, forceSmartHold)
    }

    private fun startChargingSequence(payload: PortalPayload) {
        dismissOverlayImmediate()
        if (payload.type == PayloadType.TEXT) {
            preCaptureBackdropLuma()
        }

        val dm = appContext.resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val hasRawRect = payload.contentLeft >= 0 && payload.contentTop >= 0 &&
            payload.contentRight > payload.contentLeft && payload.contentBottom > payload.contentTop
        val rawW = if (hasRawRect) payload.contentRight - payload.contentLeft else 0
        val rawH = if (hasRawRect) payload.contentBottom - payload.contentTop else 0

        val isFullScreenContainer = rawW >= screenW - dp(2) && rawH >= screenH * 0.88f

        val (rect, haloCornerRadius) = if (
            hasRawRect &&
            !isFullScreenContainer &&
            rawW >= dp(24) &&
            rawH >= dp(20)
        ) {
            val left = payload.contentLeft.coerceIn(dp(2), (screenW - dp(26)).coerceAtLeast(dp(2)))
            val top = payload.contentTop.coerceIn(dp(24), (screenH - dp(26)).coerceAtLeast(dp(24)))
            val right = payload.contentRight.coerceIn(left + dp(24), (screenW - dp(2)).coerceAtLeast(left + dp(24)))
            val bottom = payload.contentBottom.coerceIn(top + dp(20), (screenH - dp(24)).coerceAtLeast(top + dp(20)))
            val r = android.graphics.Rect(left, top, right, bottom)
            val radius = minOf(dp(20).toFloat(), minOf(r.width(), r.height()) / 2f)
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
            gravity = Gravity.TOP or Gravity.START
            x = rect.left - haloPad
            y = rect.top - haloPad
        }

        runCatching { windowManager?.addView(glowView, lp) }
            .onFailure {
                showPortalNow(payload.copy(requireCharge = false), overrideSide = null, fromLiveCharge = true)
                return
            }

        chargingView = glowView
        isCharging = true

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
                        completedView?.animate()
                            ?.scaleX(1.12f)
                            ?.scaleY(1.12f)
                            ?.alpha(0f)
                            ?.setDuration(145L)
                            ?.setInterpolator(DecelerateInterpolator(1.5f))
                            ?.withEndAction { runCatching { windowManager?.removeView(completedView) } }
                            ?.start()
                        showPortalNow(payload.copy(requireCharge = false), overrideSide = null, fromLiveCharge = true)
                    }
                }
            })
        }
        chargingAnimator = animator
        animator.start()
    }

    private fun evaluateQuickConversion(text: String): QuickConversionEngine.ConversionResult? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val (rates, updatedAt) = FxRateCache.getRatesSnapshot(appContext)
        return QuickConversionEngine.convert(
            rawText = trimmed,
            targetCurrencies = PortalPrefs.settings.value.targetCurrencies,
            ratesPerUsd = rates,
            ratesUpdatedAtMs = updatedAt
        )
    }

    private fun removeConversionDialogImmediate() {
        conversionDialog?.let { dlg ->
            dialogAnimators.remove(dlg)?.cancel()
            runCatching { dlg.dismiss() }
        }
        conversionDialog = null
        activeConversionW = 0
        activeConversionH = 0
    }

    private fun fadeOutConversionDialog(durationMs: Long = 130L) {
        val dlg = conversionDialog ?: return
        conversionDialog = null
        activeConversionW = 0
        activeConversionH = 0
        if (!dlg.isShowing) {
            dialogAnimators.remove(dlg)?.cancel()
            runCatching { dlg.dismiss() }
            return
        }
        pendingDismissDialogs += dlg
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
            dlg.window?.findViewById<View>(android.R.id.content)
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

    private fun updateConversionPillPosition(cardX: Int, cardY: Int, cardW: Int, cardH: Int) {
        val dlg = conversionDialog ?: return
        val win = dlg.window ?: return
        if (!dlg.isShowing || !win.decorView.isAttachedToWindow) return
        val pillW = win.decorView.width.takeIf { it > 0 } ?: activeConversionW.takeIf { it > 0 } ?: dp(160)
        val pillH = win.decorView.height.takeIf { it > 0 } ?: activeConversionH.takeIf { it > 0 } ?: dp(32)
        val screenW = appContext.resources.displayMetrics.widthPixels
        val screenH = appContext.resources.displayMetrics.heightPixels
        val px = (cardX + (cardW - pillW) / 2)
            .coerceIn(dp(12), (screenW - dp(12) - pillW).coerceAtLeast(dp(12)))
        val aboveY = cardY - pillH - dp(10)
        val belowY = cardY + cardH + dp(10)
        val py = if (aboveY >= dp(44)) aboveY else belowY.coerceAtMost((screenH - dp(44) - pillH).coerceAtLeast(dp(44)))
        val lp = win.attributes
        if (lp.x == px && lp.y == py) return
        lp.x = px
        lp.y = py
        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
    }

    private fun showConversionPillAboveCard(
        conversion: QuickConversionEngine.ConversionResult,
        isDark: Boolean,
        cardX: Int,
        cardY: Int,
        cardW: Int,
        cardH: Int
    ) {
        removeConversionDialogImmediate()
        val dlg = createOverlayDialog(touchable = false, noLimits = true)
        val pillText = TextView(appContext).apply {
            text = conversion.displayLine
            setTextColor(Color.parseColor(if (isDark) "#FFFFFFFF" else "#F2111827"))
            setShadowLayer(
                dp(2).toFloat(),
                0f,
                0f,
                Color.parseColor(if (isDark) "#73000000" else "#99FFFFFF")
            )
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(260)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        dlg.setContentView(
            pillText,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        dlg.window?.let { win ->
            HyperMaterialHelper.applyWindowGlassBlur(
                appContext,
                win,
                dp(16).toFloat(),
                isDark,
                HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
            )
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                gravity = Gravity.TOP or Gravity.START
                x = cardX
                y = (cardY - dp(42)).coerceAtLeast(dp(44))
                alpha = 0f
            }
        }
        conversionDialog = dlg
        runCatching { dlg.show() }
        pillText.post {
            if (conversionDialog !== dlg || dismissing) return@post
            activeConversionW = pillText.width
            activeConversionH = pillText.height
            updateConversionPillPosition(cardX, cardY, cardW, cardH)
            val placedAbove = (dlg.window?.attributes?.y ?: 0) < cardY
            pillText.translationY = if (placedAbove) dp(6).toFloat() else -dp(6).toFloat()
            pillText.animate()
                .translationY(0f)
                .setDuration(165L)
                .setInterpolator(DecelerateInterpolator(1.5f))
                .start()
            animateDialogWindow(
                dialog = dlg,
                fromX = null,
                toX = null,
                fromAlpha = 0f,
                toAlpha = 1f,
                durationMs = 165L,
                interpolator = DecelerateInterpolator(1.5f)
            )
        }
    }

    private fun cancelChargingSequence(fadeOut: Boolean) {
        if (!isCharging && chargingView == null && chargingAnimator == null) return
        isCharging = false
        activePointerCallback = null
        setPointerSessionActive(false)
        chargingAnimator?.cancel()
        chargingAnimator = null
        val view = chargingView ?: return
        chargingView = null
        if (fadeOut) {
            view.animate()
                .alpha(0f)
                .setDuration(110)
                .withEndAction { runCatching { windowManager?.removeView(view) } }
                .start()
        } else {
            runCatching { windowManager?.removeView(view) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showPortalNow(
        payload: PortalPayload,
        overrideSide: PortalSide? = null,
        forceSmartHold: Boolean = false,
        fromLiveCharge: Boolean = false
    ) {
        dismissOverlayImmediate(preservePointerSession = fromLiveCharge)
        dismissing = false
        overlayShownAtUptimeMs = SystemClock.uptimeMillis()
        installOverlaySystemGuards(payload.sourcePackage)

        val settings = PortalPrefs.settings.value
        val smartHoldMode = forceSmartHold ||
            (overrideSide == null && (settings.defaultDockSide == "SMART" || settings.defaultDockSide == "AUTO"))
        val side = overrideSide ?: when (settings.defaultDockSide) {
            "LEFT" -> PortalSide.LEFT
            else -> PortalSide.RIGHT
        }
        val isDark = isSystemDarkMode()

        val installedPkgs = getInstalledPackagesCached()
        var activePayload = payload
        val matches = IntentRouter.matchLocal(activePayload, installedPkgs, onlyInstalled = true)
            .ifEmpty { IntentRouter.matchLocal(activePayload, installedPkgs, onlyInstalled = false) }
        val pinnedMatches = IntentRouter.pinnedUtilityMatches(activePayload)
        val hasPinnedZone = pinnedMatches.isNotEmpty()
        var latestMatchesById: Map<String, RouteMatch> = matches.associateBy { it.rule.id }

        val dm = appContext.resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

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
        val backdropParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            PixelFormat.TRANSLUCENT
        )
        backdropView = backdrop
        windowManager?.addView(backdrop, backdropParams)
        backdrop.animate().alpha(1f).setDuration(150).start()

        // Window 2: Side Icon Dock Dialog (Hardware Blur)
        val dDialog = createOverlayDialog(touchable = true, noLimits = true)
        val dockTargets = mutableListOf<DockTarget>()
        val dockWidth = dp(66)
        val dockCard = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = true
            clipToPadding = true
            setPadding(dp(3), dp(8), dp(3), dp(8))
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
        activeTextUseLight = isDark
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
                width = WindowManager.LayoutParams.WRAP_CONTENT
                height = WindowManager.LayoutParams.WRAP_CONTENT
                gravity = Gravity.TOP or Gravity.START
                x = if (side == PortalSide.RIGHT) (screenW * 0.35f).toInt() else (screenW * 0.30f).toInt()
                y = (screenH * 0.42f).toInt()
                if (lifted.isWindowGlass) {
                    alpha = 0f
                }
            }
        }
        dragDialog = pDialog

        var currentDockSide: PortalSide? = if (smartHoldMode) null else side
        var dockExpanded = !smartHoldMode
        var currentDockRuleIds: List<String> = emptyList()
        lateinit var dragController: DragController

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
        lateinit var rebuildPinnedTargets: (List<RouteMatch>, Boolean) -> Unit

        val animateSlotViewsEntrance: (List<View>, Boolean) -> Unit = { views, fromRefresh ->
            val interp = if (fromRefresh) OvershootInterpolator(1.08f) else DecelerateInterpolator(1.6f)
            val startScale = if (fromRefresh) 0.86f else 0.92f
            val startOffsetY = dp(if (fromRefresh) 6 else 10).toFloat()
            val duration = if (fromRefresh) 175L else 185L
            views.forEachIndexed { idx, slotView ->
                val animTarget = (slotView as? ViewGroup)?.getChildAt(0) ?: slotView
                animTarget.animate().cancel()
                animTarget.alpha = 0f
                animTarget.scaleX = startScale
                animTarget.scaleY = startScale
                animTarget.translationY = startOffsetY
                val delayMs = idx.coerceAtMost(8) * 24L
                animTarget.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setStartDelay(delayMs)
                    .setDuration(duration)
                    .setInterpolator(interp)
                    .start()
            }
        }

        val isCopyTarget: (DockTarget) -> Boolean = { target ->
            target.match.rule.id == "copy" || target.match.rule.schemeTemplate == "action://copy_text"
        }

        val executeTarget: (DockTarget) -> Unit = { target ->
            val latestMatch = latestMatchesById[target.match.rule.id] ?: target.match
            val payloadToRun = activePayload
            if (isCopyTarget(target)) {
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

        val showBigBangWithText: (DockTarget, String, Int, Float) -> Unit =
            { target, textToExplode, anchorOffset, anchorRatio ->
                if (!dismissing) {
                    val cleanText = textToExplode.trim()
                    if (cleanText.isBlank()) {
                        Toast.makeText(appContext, "当前没有可拆分的文字", Toast.LENGTH_SHORT).show()
                    } else {
                        target.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        activePointerCallback = null
                        setPointerSessionActive(false)

                        val activeSide = currentDockSide ?: side
                        currentDockSide = activeSide
                        dockExpanded = true

                        dialogAnimators.remove(dDialog)?.cancel()
                        dDialog.window?.let { win ->
                            val lp = win.attributes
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
                        dragController.lockDockSide(activeSide)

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
                            conversionProvider = { selected -> evaluateQuickConversion(selected) },
                            onSelectionChanged = { selectedText, baseText ->
                                if (!dismissing) {
                                    val effectiveText = selectedText.ifBlank { baseText }
                                    val nextPayload = activePayload.copy(
                                        type = PayloadType.TEXT,
                                        text = effectiveText
                                    )
                                    val updatedMatches = IntentRouter.matchLocal(nextPayload, installedPkgs, onlyInstalled = true)
                                        .ifEmpty { IntentRouter.matchLocal(nextPayload, installedPkgs, onlyInstalled = false) }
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
                            },
                            onDragFinish = { isUp, selectedText ->
                                val hovered = dragController.consumeHoverTarget()
                                if (isUp && hovered != null) {
                                    hovered.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                    if (isBigBangTarget(hovered)) {
                                        BigBangPanelController.DropOutcome.RETOKENIZE_IN_PLACE
                                    } else {
                                        val latestMatch = latestMatchesById[hovered.match.rule.id] ?: hovered.match
                                        val matchToRun = latestMatch.copy(
                                            queryText = selectedText,
                                            manualSelection = true
                                        )
                                        // Preserve original activePayload.text so share-code scanning still sees codes outside the selected URL chip.
                                        val payloadToRun = activePayload.copy(type = PayloadType.TEXT)
                                        dismissOverlayImmediate()
                                        if (matchToRun.rule.id == "copy" || matchToRun.rule.schemeTemplate == "action://copy_text") {
                                            // Defer 1 frame past 5-dialog teardown so focusable clipboard probe acquires focus cleanly.
                                            mainHandler.post {
                                                HyperFreeformLauncher.launchMatch(appContext, matchToRun, payloadToRun)
                                            }
                                        } else {
                                            HyperFreeformLauncher.launchMatch(appContext, matchToRun, payloadToRun)
                                        }
                                        BigBangPanelController.DropOutcome.LAUNCHED_AND_DISMISSED
                                    }
                                } else {
                                    BigBangPanelController.DropOutcome.RELEASED_OFF_TARGET
                                }
                            }
                        )
                        bigBangController = controller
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
            val imgPath = activePayload.imagePath
            if (activePayload.type != PayloadType.TEXT && !imgPath.isNullOrBlank() && activePayload.text.isBlank()) {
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
                    dragCard.animate()
                        .scaleX(0.92f)
                        .scaleY(0.92f)
                        .setDuration(160L)
                        .setInterpolator(DecelerateInterpolator(1.5f))
                        .start()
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
                                val ocrMatches = IntentRouter.matchLocal(activePayload, installedPkgs, onlyInstalled = true)
                                    .ifEmpty { IntentRouter.matchLocal(activePayload, installedPkgs, onlyInstalled = false) }
                                val ocrPinnedMatches = IntentRouter.pinnedTextMatches(activePayload)
                                latestMatchesById = (ocrMatches + ocrPinnedMatches).associateBy { it.rule.id }
                                currentDockRuleIds = ocrMatches.map { it.rule.id }
                                rebuildPinnedTargets(ocrPinnedMatches, true)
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

        val insertAndExecute: (DockTarget) -> Unit = { target ->
            if (!dismissing) {
                if (isBigBangTarget(target)) {
                    fadeOutConversionDialog()
                    // Defer past pDialog's onTouch(ACTION_UP) dispatch to avoid dismissing pDialog mid-event.
                    mainHandler.post {
                        if (!dismissing) {
                            openBigBangPanel(target)
                        }
                    }
                } else {
                    fadeOutConversionDialog(110L)
                    dismissing = true
                    setPointerSessionActive(false)
                    target.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    if (isCopyTarget(target)) {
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
                    val onDragFinished = {
                        val curX = dDialog.window?.attributes?.x ?: dp(11)
                        val curAlpha = dDialog.window?.attributes?.alpha ?: 1f
                        backdrop.animate().alpha(0f).setDuration(105).start()
                        animateDialogWindow(
                            dialog = dDialog,
                            fromX = curX,
                            toX = -dp(64),
                            fromAlpha = curAlpha,
                            toAlpha = 0f,
                            durationMs = 105L,
                            interpolator = AccelerateInterpolator()
                        ) {
                            executeTarget(target)
                        }
                    }

                    if (lifted.isWindowGlass) {
                        val activeSide = currentDockSide ?: side
                        val curDragX = pDialog.window?.attributes?.x ?: 0
                        val insertShift = if (activeSide == PortalSide.RIGHT) dp(24) else -dp(24)
                        pDialog.window?.findViewById<View>(android.R.id.content)?.animate()
                            ?.scaleX(0.72f)
                            ?.scaleY(0.72f)
                            ?.setDuration(115L)
                            ?.setInterpolator(AccelerateInterpolator())
                            ?.start()
                        animateDialogWindow(
                            dialog = pDialog,
                            fromX = curDragX,
                            toX = curDragX + insertShift,
                            fromAlpha = dragAlpha,
                            toAlpha = 0f,
                            durationMs = 115L,
                            interpolator = AccelerateInterpolator(),
                            onEnd = onDragFinished
                        )
                    } else {
                        dragCard.animate()
                            .scaleX(0.22f)
                            .scaleY(0.22f)
                            .setDuration(115)
                            .setInterpolator(AccelerateInterpolator())
                            .start()

                        animateDialogWindow(
                            dialog = pDialog,
                            fromX = null,
                            toX = null,
                            fromAlpha = dragAlpha,
                            toAlpha = 0f,
                            durationMs = 115L,
                            interpolator = AccelerateInterpolator(),
                            onEnd = onDragFinished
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
                        dismissOverlayImmediate()
                        if (matchToRun.rule.id == "copy" || matchToRun.rule.schemeTemplate == "action://copy_text") {
                            mainHandler.post {
                                HyperFreeformLauncher.launchMatch(appContext, matchToRun, payloadToRun)
                            }
                        } else {
                            HyperFreeformLauncher.launchMatch(appContext, matchToRun, payloadToRun)
                        }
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
                setColor(Color.parseColor(if (isDark) "#59FFFFFF" else "#42000000"))
                cornerRadius = dividerThickness / 2f
            }
        }
        val bottomHighlight = View(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isDark) "#52000000" else "#7AFFFFFF"))
                cornerRadius = 0.5f
            }
        }
        dividerGroup.addView(topEtch)
        dividerGroup.addView(bottomHighlight)
        dockCard.addView(dividerGroup)

        val pinnedLayout = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(6), dp(4), dp(6), dp(4))
            visibility = if (hasPinnedZone) View.VISIBLE else View.GONE
        }
        dockCard.addView(pinnedLayout)

        val glyphSizePx = dp(44).coerceAtLeast(1)
        rebuildPinnedTargets = { targetPinned, animateEntrance ->
            val wasVisible = pinnedLayout.visibility == View.VISIBLE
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
                        cornerRadius = dp(13).toFloat()
                    }
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                }
                val iconView = ImageView(appContext).apply {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setImageBitmap(BuiltInRuleIcons.loadPinnedUtilityIcon(match.rule.id, glyphSizePx, isDark))
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                slotFrame.addView(iconView)
                val target = DockTarget(match, slotFrame, slotFrame, isPinned = true)
                slotFrame.setOnClickListener(createSlotClickListener(target))
                pinnedLayout.addView(slotFrame)
                pinnedTargets += target
            }
            if (animateEntrance && pinnedTargets.isNotEmpty()) {
                animateSlotViewsEntrance(pinnedTargets.map { it.view }, true)
            }
        }
        rebuildPinnedTargets(pinnedMatches, false)

        rebuildDockTargets = { targetMatches, animateEntrance ->
            iconListLayout.removeAllViews()
            dockTargets.clear()
            val newlyBuilt = ArrayList<View>(targetMatches.size)
            targetMatches.forEachIndexed { idx, match ->
                val slotFrame = FrameLayout(appContext).apply {
                    val size = dp(48)
                    layoutParams = LinearLayout.LayoutParams(size, size).apply {
                        bottomMargin = if (idx == targetMatches.lastIndex) 0 else dp(8)
                    }
                    clipChildren = false
                    clipToPadding = false
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = dp(12).toFloat()
                    }
                    setPadding(dp(1), dp(1), dp(1), dp(1))
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(v: View, outline: Outline) {
                            val pad = dp(1)
                            val w = v.width - pad * 2
                            val h = v.height - pad * 2
                            if (w > 0 && h > 0) {
                                val r = w * (11f / 46f)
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

                val target = DockTarget(match, slotFrame, slotFrame, isPinned = false)
                slotFrame.setOnClickListener(createSlotClickListener(target))
                iconListLayout.addView(slotFrame)
                dockTargets += target
                newlyBuilt += slotFrame
            }
            dockTargets += pinnedTargets
            if (animateEntrance && newlyBuilt.isNotEmpty()) {
                animateSlotViewsEntrance(newlyBuilt, true)
            }
            if (dDialog.isShowing) {
                dDialog.window?.decorView?.post {
                    dDialog.window?.decorView?.invalidateOutline()
                }
            }
        }
        currentDockRuleIds = matches.map { it.rule.id }
        rebuildDockTargets(matches, false)

        val dockEnterStartX = -dp(16)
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
            HyperMaterialHelper.applyWindowGlassBlur(appContext, win, dp(20).toFloat(), isDark)
            win.setLayout(dockWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                width = dockWidth
                height = WindowManager.LayoutParams.WRAP_CONTENT
                gravity = (if (side == PortalSide.LEFT) Gravity.START else Gravity.END) or Gravity.CENTER_VERTICAL
                x = dockEnterStartX
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        dockDialog = dDialog

        backdrop.setOnClickListener {
            animateAndDismiss(dragCard, backdrop)
        }

        // Show Dock immediately in fixed mode; in Smart Hold mode it expands on first horizontal drag
        if (!smartHoldMode) {
            val entranceViews = dockTargets.map { it.view }
            prepareSlotViewsForEntrance(entranceViews)
            dDialog.show()
            HyperMaterialHelper.runWhenMaterialReady(dDialog) {
                if (dismissing || dockDialog !== dDialog || !dDialog.isShowing) return@runWhenMaterialReady
                animateSlotViewsEntrance(dockTargets.map { it.view }, false)
                animateDialogWindow(
                    dialog = dDialog,
                    fromX = dockEnterStartX,
                    toX = dp(11),
                    fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                    toAlpha = 1f,
                    durationMs = 175L,
                    interpolator = DecelerateInterpolator(1.6f)
                )
            }
        }

        if (lifted.isWindowGlass) {
            dragCard.alpha = 1f
            dragCard.scaleX = 1f
            dragCard.scaleY = 1f
            pDialog.window?.findViewById<View>(android.R.id.content)?.apply {
                scaleX = 0.90f
                scaleY = 0.90f
            }
        } else {
            dragCard.alpha = 0f
            dragCard.scaleX = 0.84f
            dragCard.scaleY = 0.84f
        }
        pDialog.show()

        val quickConversion = if (payload.type == PayloadType.TEXT) {
            evaluateQuickConversion(payload.text)
        } else {
            null
        }

        // Position lifted item right under user's finger (touchX, touchY) once measured
        var continuousDragging = false
        val defaultX = when {
            smartHoldMode -> screenW * 0.50f
            side == PortalSide.RIGHT -> screenW * 0.44f
            else -> screenW * 0.56f
        }
        val defaultY = screenH * 0.46f
        val rawAnchorX = if (payload.touchX >= 0f) payload.touchX else defaultX
        val rawAnchorY = if (payload.touchY >= 0f) payload.touchY else defaultY

        dragRoot.post {
            if (dismissing || dragDialog !== pDialog) return@post
            val w = dragRoot.width.coerceAtLeast(dp(108))
            val h = dragRoot.height.coerceAtLeast(dp(64))
            activeDragCardW = w
            activeDragCardH = h
            val minX = if (!smartHoldMode && side == PortalSide.LEFT) dp(87) else dp(20)
            val maxX = if (!smartHoldMode && side == PortalSide.RIGHT) screenW - dp(87) - w else screenW - dp(20) - w
            val safeMaxX = maxX.coerceAtLeast(minX)
            val startX = (rawAnchorX - w / 2f).toInt().coerceIn(minX, safeMaxX)
            val startY = (rawAnchorY - h / 2f).toInt().coerceIn(dp(64), (screenH - dp(80) - h).coerceAtLeast(dp(64)))

            if (!continuousDragging) {
                updateDialogWindowPosition(pDialog, startX, startY)
            }
            updateAdaptiveTextCardColor(startX, startY, w, h, animate = false, force = true)
            if (quickConversion != null && !dismissing) {
                val curX = pDialog.window?.attributes?.x ?: startX
                val curY = pDialog.window?.attributes?.y ?: startY
                showConversionPillAboveCard(quickConversion, isDark, curX, curY, w, h)
            }

            dragCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (lifted.isWindowGlass) {
                pDialog.window?.decorView?.invalidateOutline()
                pDialog.window?.findViewById<View>(android.R.id.content)?.animate()
                    ?.scaleX(1f)
                    ?.scaleY(1f)
                    ?.setDuration(170L)
                    ?.setInterpolator(OvershootInterpolator(1.08f))
                    ?.start()
                animateDialogWindow(
                    dialog = pDialog,
                    fromX = null,
                    toX = null,
                    fromAlpha = pDialog.window?.attributes?.alpha ?: 0f,
                    toAlpha = 1f,
                    durationMs = 155L,
                    interpolator = DecelerateInterpolator(1.5f)
                )
            } else {
                dragCard.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(175)
                    .setInterpolator(OvershootInterpolator(1.15f))
                    .start()
            }
        }

        val expandOrSwitchDock: (PortalSide) -> Unit = { newSide ->
            if (!dismissing) {
                if (!dockExpanded) {
                    dockExpanded = true
                    currentDockSide = newSide
                    dragCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    dDialog.window?.let { win ->
                        win.attributes = win.attributes.apply {
                            gravity = (if (newSide == PortalSide.LEFT) Gravity.START else Gravity.END) or
                                Gravity.CENTER_VERTICAL
                            x = dockEnterStartX
                            alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
                        }
                    }
                    prepareSlotViewsForEntrance(dockTargets.map { it.view })
                    if (!dDialog.isShowing) {
                        dDialog.show()
                    }
                    dragController.setDockSide(newSide, expanded = true)
                    HyperMaterialHelper.runWhenMaterialReady(dDialog) {
                        if (dismissing || dockDialog !== dDialog || !dDialog.isShowing || currentDockSide != newSide) {
                            return@runWhenMaterialReady
                        }
                        animateSlotViewsEntrance(dockTargets.map { it.view }, false)
                        animateDialogWindow(
                            dialog = dDialog,
                            fromX = dockEnterStartX,
                            toX = dp(11),
                            fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                            toAlpha = 1f,
                            durationMs = 170L,
                            interpolator = DecelerateInterpolator(1.6f)
                        )
                    }
                } else if (currentDockSide != newSide) {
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
                        if (dismissing) return@animateDialogWindow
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
                            if (dismissing || dockDialog !== dDialog || !dDialog.isShowing || currentDockSide != targetSide) {
                                return@runWhenMaterialReady
                            }
                            animateSlotViewsEntrance(dockTargets.map { it.view }, false)
                            animateDialogWindow(
                                dialog = dDialog,
                                fromX = dockEnterStartX,
                                toX = dp(11),
                                fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                                toAlpha = 1f,
                                durationMs = 165L,
                                interpolator = DecelerateInterpolator(1.6f)
                            )
                        }
                    }
                }
            }
        }

        // Image payloads: decode a QR code in the background when WeChat is in the dock so hovering WeChat offers QR scan.
        var qrText: String? = null
        val qrImagePath = payload.imagePath
        val hasWeChatSlot = dockTargets.any { SecondaryActions.isWeChatRule(it.match.rule) }
        if (hasWeChatSlot && payload.type != PayloadType.TEXT && !qrImagePath.isNullOrBlank()) {
            controllerScope.launch {
                val decoded = withContext(Dispatchers.Default) { QrCodeDecoder.decodeFile(qrImagePath) }
                if (!dismissing && decoded != null) {
                    qrText = decoded
                    dragController.onQrDecoded()
                }
            }
        }
        val runSubAction: (SubAction) -> Unit = { sub ->
            if (!dismissing) {
                fadeOutConversionDialog(110L)
                dismissing = true
                setPointerSessionActive(false)
                dragCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                val payloadToRun = activePayload.copy(type = PayloadType.TEXT)
                sub.copyBeforeLaunch?.let { text ->
                    HyperFreeformLauncher.copyTextReliably(appContext, text)
                    val toast = sub.copyToast?.takeIf { it.isNotBlank() } ?: "内容已复制"
                    SystemToastHelper.show(appContext, toast)
                }
                val finishSubLaunch: () -> Unit = {
                    HyperFreeformLauncher.launchMatch(appContext, sub.match, payloadToRun)
                    dismissOverlayImmediate()
                }
                val dragAlpha = pDialog.window?.attributes?.alpha ?: 1f
                if (lifted.isWindowGlass) {
                    pDialog.window?.findViewById<View>(android.R.id.content)?.animate()
                        ?.scaleX(0.76f)
                        ?.scaleY(0.76f)
                        ?.setDuration(105L)
                        ?.setInterpolator(AccelerateInterpolator())
                        ?.start()
                } else {
                    dragCard.animate()
                        .scaleX(0.32f)
                        .scaleY(0.32f)
                        .setDuration(105L)
                        .setInterpolator(AccelerateInterpolator())
                        .start()
                }
                backdrop.animate().alpha(0f).setDuration(105L).start()
                val curDockX = dDialog.window?.attributes?.x ?: dp(11)
                val curDockAlpha = dDialog.window?.attributes?.alpha ?: 1f
                animateDialogWindow(
                    dialog = dDialog,
                    fromX = curDockX,
                    toX = -dp(64),
                    fromAlpha = curDockAlpha,
                    toAlpha = 0f,
                    durationMs = 105L,
                    interpolator = AccelerateInterpolator()
                )
                animateDialogWindow(
                    dialog = pDialog,
                    fromX = null,
                    toX = null,
                    fromAlpha = dragAlpha,
                    toAlpha = 0f,
                    durationMs = 105L,
                    interpolator = AccelerateInterpolator(),
                    onEnd = finishSubLaunch
                )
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
            onSmartSideChanged = expandOrSwitchDock,
            onDropTarget = insertAndExecute,
            subActionsFor = { target ->
                if (dismissing || bigBangController != null) {
                    emptyList()
                } else {
                    SecondaryActions.resolve(target.match, activePayload, qrText, installedPkgs)
                }
            },
            onSubAction = runSubAction
        )
        activeAutoScrollStop = { dragController.stopAutoScroll() }
        dragRoot.setOnTouchListener(dragController)

        // Start global continuous single-finger drag bridge when triggered from a live touch
        if (payload.touchX >= 0f || payload.touchY >= 0f || fromLiveCharge) {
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
                            if (continuousStartX < 0f) {
                                continuousStartX = rawX
                                continuousStartY = rawY
                                dragController.resetSmartAnchor(rawX)
                            }
                            val totalDist = hypot(rawX - continuousStartX, rawY - continuousStartY)
                            if (!continuousMoved && totalDist > moveSlop) {
                                continuousMoved = true
                                continuousDragging = true
                                if (!lifted.isWindowGlass) {
                                    dragCard.animate().scaleX(1.05f).scaleY(1.05f).setDuration(90).start()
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

                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            cancelPendingDragFrame()
                            dragController.stopAutoScroll()
                            pointerSessionActive = false
                            pointerSessionPilfered = false
                            activePointerCallback = null
                            if (action == MotionEvent.ACTION_UP && continuousMoved) {
                                dragController.updateHover(lastContinuousRawX, lastContinuousRawY, fromAutoScroll = true)
                            }
                            dragController.finishDrag(action == MotionEvent.ACTION_UP)
                        }
                    }
                }
            }
            setPointerSessionActive(active = true, pilfer = true, requireFingerDown = true, force = true)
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
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                if (!touchable) {
                    flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                }
                if (noLimits) {
                    flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                }
                win.addFlags(flags)
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            }
        }
    }

    private fun updateDialogWindowPosition(dialog: Dialog, x: Int, y: Int) {
        val win = dialog.window ?: return
        val lp = win.attributes
        if (lp.x == x && lp.y == y) return
        lp.x = x
        lp.y = y
        runCatching {
            windowManager?.updateViewLayout(win.decorView, lp)
        }.onFailure {
            win.attributes = lp
        }
        if (dialog === dragDialog && activeDragCardW > 0 && activeDragCardH > 0) {
            updateConversionPillPosition(x, y, activeDragCardW, activeDragCardH)
            if (activeDragTextView != null) {
                updateAdaptiveTextCardColor(x, y, activeDragCardW, activeDragCardH, animate = true, force = false)
            }
        }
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
        val tv = activeDragTextView ?: return
        val grid = cachedBackdropLuma ?: return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastAdaptiveColorCheckMs < 45L) return
        lastAdaptiveColorCheckMs = now

        val luma = BackdropContrastResolver.sampleRegionLuma(grid, cardX, cardY, cardW, cardH) ?: return
        val useLight = BackdropContrastResolver.resolveUseLightText(
            backdropLuma = luma,
            isDarkTheme = activeTextIsDarkTheme,
            currentlyLightText = activeTextUseLight
        )
        if (useLight == activeTextUseLight && !force) return
        activeTextUseLight = useLight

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
        textColorAnimator?.cancel()
        textColorAnimator = null
        if (animate) {
            val startColor = tv.currentTextColor
            if (startColor != targetColor) {
                textColorAnimator = ValueAnimator.ofArgb(startColor, targetColor).apply {
                    duration = 130L
                    addUpdateListener { anim ->
                        tv.setTextColor(anim.animatedValue as Int)
                    }
                    start()
                }
            }
        } else {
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
                val f = anim.animatedFraction
                val lp = win.attributes
                if (fromX != null && toX != null) {
                    lp.x = (fromX + (toX - fromX) * f).roundToInt()
                }
                lp.alpha = fromAlpha + (toAlpha - fromAlpha) * f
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
        private val onSmartSideChanged: (PortalSide) -> Unit,
        private val onDropTarget: (DockTarget) -> Unit,
        private val subActionsFor: (DockTarget) -> List<SubAction>,
        private val onSubAction: (SubAction) -> Unit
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
        private var activeTarget: DockTarget? = null
        private var isHoveringDock = false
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
        private val capsule = SecondaryCapsule(appContext, windowManager, isDark) {
            createOverlayDialog(touchable = false, noLimits = true)
        }
        private var dwellTarget: DockTarget? = null
        private var dwellElapsed = false
        private var releasedSub: SubAction? = null
        private val dwellRunnable = Runnable {
            dwellElapsed = true
            showCapsuleForActive()
        }

        fun onQrDecoded() {
            if (!dismissing && dwellElapsed && dwellTarget != null && !capsule.isShowing) {
                showCapsuleForActive()
            }
        }

        init {
            activeCapsule = capsule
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

        fun consumeHoverTarget(): DockTarget? {
            stopAutoScroll()
            val target = activeTarget
            clearActive()
            return target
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
                val nextSide = SmartHoldSideResolver.resolveNextSide(
                    currentSide = if (dockExpanded) side else null,
                    rawX = rawX,
                    anchorX = smartAnchorX,
                    screenW = screenWidthPx,
                    dragThresholdPx = thresholdPx
                )
                if (nextSide != null && (!dockExpanded || nextSide != side)) {
                    onSmartSideChanged(nextSide)
                }
            }
            if (!dockExpanded) {
                return
            }
            if (capsule.isShowing && capsule.updatePointer(rawX, rawY)) {
                return
            }
            val inColumn = isInDockColumn(rawX)
            val willAutoScroll = inColumn && computeAutoScrollVelocityPxPerSec(rawY) != 0f
            val hit = if (inColumn && !(autoScrollRunning && willAutoScroll)) findHitTargetInColumn(rawY) else null
            val nowHovering = hit != null || willAutoScroll

            if (nowHovering != isHoveringDock) {
                isHoveringDock = nowHovering
                if (dragDialog.isShowing) {
                    if (isWindowGlass) {
                        dialogAnimators.remove(dragDialog)?.cancel()
                        dragDialog.window?.let { win ->
                            val targetScale = if (nowHovering) 0.88f else 1f
                            win.findViewById<View>(android.R.id.content)?.animate()
                                ?.scaleX(targetScale)
                                ?.scaleY(targetScale)
                                ?.setDuration(110L)
                                ?.start()
                            val lp = win.attributes
                            val targetAlpha = if (nowHovering) 0.88f else 1f
                            if (lp.alpha != targetAlpha) {
                                lp.alpha = targetAlpha
                                if (!dragFrameScheduled && win.decorView.isAttachedToWindow) {
                                    runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                                }
                            }
                        }
                    } else {
                        val targetScale = if (nowHovering) 0.78f else 1.05f
                        dragContent.animate()
                            .scaleX(targetScale)
                            .scaleY(targetScale)
                            .setDuration(110)
                            .start()
                    }
                }
            }

            if (hit !== activeTarget) {
                cancelCapsuleDwell()
                activeTarget?.let { prev ->
                    prev.view.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(110).start()
                    applySlotRestingStyle(prev)
                }
                activeTarget = hit
                scheduleCapsuleDwell(hit)
                if (hit != null) {
                    val targetZ = if (hit.isPinned) 0f else appHoverElevationPx
                    hit.view.animate().scaleX(1.12f).scaleY(1.12f).translationZ(targetZ).setDuration(110).start()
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

        private fun cancelCapsuleDwell(animate: Boolean = true) {
            mainHandler.removeCallbacks(dwellRunnable)
            dwellTarget = null
            dwellElapsed = false
            capsule.dismiss(animate = animate)
        }

        private fun scheduleCapsuleDwell(target: DockTarget?) {
            if (target == null || target.isPinned || !SecondaryActions.isWeChatRule(target.match.rule)) return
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
            capsule.show(
                actions = actions,
                slotCenterY = targetLoc[1] + target.view.height / 2,
                dockLeft = dockLoc[0],
                dockRight = dockLoc[0] + dockCard.width,
                capsuleOnLeft = side == PortalSide.RIGHT
            )
            if (capsule.isShowing) {
                dockCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }

        private fun dropOnTarget(target: DockTarget) {
            val sub = releasedSub
            releasedSub = null
            if (sub != null) onSubAction(sub) else onDropTarget(target)
        }

        private fun applySlotRestingStyle(slot: DockTarget) {
            val bg = slot.highlightView.background as? GradientDrawable ?: return
            bg.setColor(Color.TRANSPARENT)
            bg.setStroke(0, Color.TRANSPARENT)
        }

        private fun applySlotHoverStyle(slot: DockTarget) {
            val bg = slot.highlightView.background as? GradientDrawable ?: return
            if (slot.isPinned) {
                bg.setColor(pinnedHoverColor)
                bg.setStroke(slotStrokeWidthPx, pinnedHoverStrokeColor)
            } else {
                bg.setColor(Color.TRANSPARENT)
                bg.setStroke(0, Color.TRANSPARENT)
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
            cancelCapsuleDwell()
            activeTarget?.let { prev ->
                prev.view.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(110).start()
                applySlotRestingStyle(prev)
            }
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
                        dragContent.animate().scaleX(1.05f).scaleY(1.05f).setDuration(90).start()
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
                    } else if (!isWindowGlass) {
                        dragContent.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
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

        activeCapsule?.dismiss(animate = true)
        bigBangController?.animateOut(145L)
        bigBangController = null
        fadeOutConversionDialog(130L)

        if (dragIsWindowGlass) {
            dragDialog?.window?.findViewById<View>(android.R.id.content)?.animate()
                ?.scaleX(0.76f)
                ?.scaleY(0.76f)
                ?.setDuration(145L)
                ?.setInterpolator(AccelerateInterpolator())
                ?.start()
        } else {
            dragContent?.animate()
                ?.scaleX(0.55f)
                ?.scaleY(0.55f)
                ?.setDuration(145)
                ?.setInterpolator(AccelerateInterpolator())
                ?.start()
        }

        dragDialog?.let { dlg ->
            val curAlpha = dlg.window?.attributes?.alpha ?: 1f
            animateDialogWindow(dlg, null, null, curAlpha, 0f, 145L, AccelerateInterpolator())
        }

        backdrop?.animate()
            ?.alpha(0f)
            ?.setDuration(160)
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
                durationMs = 165L,
                interpolator = AccelerateInterpolator(1.4f)
            ) {
                dismissOverlayImmediate()
            }
        } else {
            backdrop?.postDelayed({ dismissOverlayImmediate() }, 160L) ?: dismissOverlayImmediate()
        }
    }

    private fun setPointerSessionActive(
        active: Boolean,
        pilfer: Boolean = true,
        requireFingerDown: Boolean = false,
        force: Boolean = false
    ) {
        if (!force && active == pointerSessionActive && (!active || pilfer == pointerSessionPilfered)) return
        pointerSessionActive = active
        pointerSessionPilfered = active && pilfer
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_POINTER_SESSION).apply {
                setPackage(appContext.packageName)
                putExtra("active", active)
                putExtra("pilfer", pilfer)
                putExtra("require_finger_down", requireFingerDown)
                if (active) {
                    putExtra("messenger", pointerMessenger)
                }
            }
            appContext.sendBroadcast(intent)
        }
    }

    private fun buildLiftedPayloadView(payload: PortalPayload, isDark: Boolean): LiftedPayloadViews {
        val animatedPreview = payload.imagePath?.let { path ->
            val file = File(path)
            val isAnim = payload.type == PayloadType.GIF ||
                (file.exists() && GallerySaver.detectImageFormat(
                    GallerySaver.readFileHeader(file),
                    file.extension
                ).isAnimated)
            if (isAnim) decodeAnimatedPreview(path, dp(140)) else null
        }

        if (animatedPreview != null) {
            val (animDrawable, rawW, rawH) = animatedPreview
            activeAnimatedDrawable = animDrawable
            animDrawable.start()
            return buildImageFramePayloadView(isDark, rawW, rawH) { img ->
                img.setImageDrawable(animDrawable)
            }
        }

        val thumbBitmap = payload.imagePath?.let { decodeThumbnail(it, dp(140)) }
        if (thumbBitmap != null) {
            return buildImageFramePayloadView(isDark, thumbBitmap.width, thumbBitmap.height) { img ->
                img.setImageBitmap(thumbBitmap)
            }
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
        val maxSide = dp(108)
        val safeW = srcWidth.coerceAtLeast(1)
        val safeH = srcHeight.coerceAtLeast(1)
        val ratio = safeW.toFloat() / safeH.toFloat()
        val targetW = if (ratio >= 1f) maxSide else (maxSide * ratio).toInt().coerceAtLeast(dp(64))
        val targetH = if (ratio >= 1f) (maxSide / ratio).toInt().coerceAtLeast(dp(64)) else maxSide

        val frame = FrameLayout(appContext).apply {
            layoutParams = FrameLayout.LayoutParams(targetW, targetH)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(2), Color.parseColor(if (isDark) "#66FFFFFF" else "#CCFFFFFF"))
            }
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
                    outline.setRoundRect(0, 0, view.width, view.height, dp(17).toFloat())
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
            var sample = 1
            while (opts.outWidth / sample > reqWidth * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(path, decodeOpts)
        }.getOrNull()
    }

    private fun getInstalledPackagesCached(): Set<String> {
        val now = System.currentTimeMillis()
        if (cachedInstalledPkgs.isNotEmpty() && now - lastPkgScanMs < 10_000L) {
            return cachedInstalledPkgs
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

            while (!dismissing && (dockDialog != null || bigBangController != null || backdropView != null)) {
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
                    val resumedPkg = queryLatestResumedPackage(usageStatsManager, lastEventQueryMs - 50L, now)
                    lastEventQueryMs = now
                    if (!resumedPkg.isNullOrBlank() && resumedPkg != appContext.packageName) {
                        if (baselinePkg == null) {
                            baselinePkg = resumedPkg
                        } else if (resumedPkg != baselinePkg) {
                            animateAndDismiss(activeDragCard, backdropView)
                            break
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

    fun dismissOverlay() {
        dismissOverlayImmediate()
    }

    fun dismissOverlayImmediate(preservePointerSession: Boolean = false) {
        cancelPendingDragFrame()
        uninstallOverlaySystemGuards()
        ocrJob?.cancel()
        ocrJob = null
        textColorAnimator?.cancel()
        textColorAnimator = null
        activeDragTextView = null
        activeTextUseLight = null
        lastAdaptiveColorCheckMs = 0L
        if (!preservePointerSession) {
            lumaCaptureJob?.cancel()
            lumaCaptureJob = null
            cachedBackdropLuma = null
            cachedBackdropUptimeMs = 0L
        }
        cancelChargingSequence(fadeOut = false)
        activeAutoScrollStop?.invoke()
        activeAutoScrollStop = null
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
        bigBangController?.dismissImmediate()
        bigBangController = null
        removeConversionDialogImmediate()
        activeDragCardW = 0
        activeDragCardH = 0
        activeCapsule?.dismiss(animate = false)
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
            val cb = OnBackInvokedCallback { onBackTriggered() }
            backInvokedCallback = cb
            findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb
            )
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
        @Volatile
        private var instance: PortalOverlayController? = null

        fun getInstance(context: Context): PortalOverlayController {
            val appCtx = context.applicationContext ?: context
            return instance ?: synchronized(this) {
                instance ?: PortalOverlayController(appCtx).also { instance = it }
            }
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
    }
}
