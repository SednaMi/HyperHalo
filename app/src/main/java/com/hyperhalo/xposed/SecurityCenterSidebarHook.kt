package com.hyperhalo.xposed

import android.content.Context
import android.database.ContentObserver
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import com.hyperhalo.core.NativeSidebarGeometry
import com.hyperhalo.core.PortalBridgeProvider
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Optional precision booster inside `com.miui.securitycenter`.
 * Watches native sidebar root views via WindowManagerGlobal and reports the exact visible
 * pill bounds (`exact = true`) to HyperHalo's PortalBridgeProvider without touching UI behavior.
 */
object SecurityCenterSidebarHook {

    private const val TAG = "HyperHalo.SecSidebar"
    private const val INITIAL_PROBE_DELAY_MS = 32L
    private const val STABILITY_POLL_MS = 36L
    private const val STABILITY_TOLERANCE_PX = 2
    private const val MAX_STABILITY_WAIT_MS = 450L
    private const val MAX_EMPTY_POLL_MS = 700L
    private const val SETTLE_RECHECK_MS = 160L
    private const val SETTLE_DRIFT_THRESHOLD_PX = 4
    private const val EMPTY_STASH_BACKOFF_MS = 800L

    private data class SidebarScanResult(
        val rect: NativeSidebarGeometry.ScreenRect,
        val tx: Int,
        val ty: Int,
        val sx: Float,
        val sy: Float
    )

    private data class CandidateMeta(
        val rect: NativeSidebarGeometry.ScreenRect,
        val tx: Int,
        val ty: Int,
        val sx: Float,
        val sy: Float
    )

    @Volatile
    private var xposedRef: XposedInterface? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val ipcExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HyperHalo-SecSidebar").apply { isDaemon = true }
    }

    private class TrackedRoot(
        val viewRef: WeakReference<View>,
        val title: String,
        val layoutListener: View.OnLayoutChangeListener,
        val attachListener: View.OnAttachStateChangeListener,
        var watchStartedMs: Long = 0L,
        var firstCandidateMs: Long = 0L,
        var lastCandidateRect: NativeSidebarGeometry.ScreenRect? = null,
        var pendingPollRunnable: Runnable? = null,
        var pendingSettleRunnable: Runnable? = null
    )

    private val trackedRoots: MutableMap<View, TrackedRoot> =
        Collections.synchronizedMap(WeakHashMap())

    @Volatile
    private var lastReportedRect: NativeSidebarGeometry.ScreenRect? = null

    @Volatile
    private var lastReportedVisible: Boolean = false

    @Volatile
    private var desiredVisible: Boolean = false

    @Volatile
    private var stashEmptyUntilMs: Long = 0L

    private val reportSeq = AtomicLong(0L)

    private val installed = AtomicBoolean(false)
    private val toolBoxObserverRegistered = AtomicBoolean(false)
    @Volatile
    private var cachedToolBoxShowing: Boolean? = null
    @Volatile
    private var cachedScreenW: Int = 0
    @Volatile
    private var cachedScreenH: Int = 0
    @Volatile
    private var cachedScreenDensity: Float = 0f
    @Volatile
    private var cachedScreenMetricsAtMs: Long = 0L
    private val rootScreenLocScratch = IntArray(2)
    private val rootWinLocScratch = IntArray(2)

    @Volatile
    private var activeRootRef: WeakReference<View>? = null

    fun install(xposed: XposedInterface, classLoader: ClassLoader) {
        xposedRef = xposed
        if (!installed.compareAndSet(false, true)) return
        val wmgClass = runCatching {
            XposedReflect.findClass("android.view.WindowManagerGlobal", classLoader)
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "WindowManagerGlobal lookup failed: ${err.message}")
        }.getOrNull() ?: return

        val addHooked = runCatching {
            XposedReflect.hookAllMethods(xposed, wmgClass, "addView") { chain ->
                val result = chain.proceed()
                runCatching {
                    val view = chain.args.firstOrNull() as? View ?: return@runCatching
                    val params = chain.args.getOrNull(1) as? WindowManager.LayoutParams ?: return@runCatching
                    val title = params.title?.toString()
                    if (!NativeSidebarGeometry.isNativeSidebarWindow(
                            NativeSidebarGeometry.SECURITY_CENTER_PKG,
                            title,
                            params.type
                        )
                    ) {
                        return@runCatching
                    }
                    trackSidebarRoot(view, title.orEmpty())
                }
                result
            }
            true
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "WindowManagerGlobal.addView hook failed: ${err.message}")
        }.getOrDefault(false)

        val updateHooked = runCatching {
            XposedReflect.hookAllMethods(xposed, wmgClass, "updateViewLayout") { chain ->
                val result = chain.proceed()
                runCatching {
                    val view = chain.args.firstOrNull() as? View ?: return@runCatching
                    val params = chain.args.getOrNull(1) as? WindowManager.LayoutParams
                    if (trackedRoots.containsKey(view)) {
                        scheduleStabilityWatch(view)
                    } else if (params != null) {
                        val title = params.title?.toString()
                        if (NativeSidebarGeometry.isNativeSidebarWindow(
                                NativeSidebarGeometry.SECURITY_CENTER_PKG,
                                title,
                                params.type
                            )
                        ) {
                            trackSidebarRoot(view, title.orEmpty())
                        }
                    }
                }
                result
            }
            true
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "WindowManagerGlobal.updateViewLayout hook failed: ${err.message}")
        }.getOrDefault(false)

        val removeHandler: (io.github.libxposed.api.XposedInterface.Chain) -> Any? = { chain ->
            runCatching {
                val view = chain.args.firstOrNull() as? View
                if (view != null) {
                    untrackSidebarRoot(view)
                }
            }
            chain.proceed()
        }
        val removeViewHooked = runCatching {
            XposedReflect.hookAllMethods(xposed, wmgClass, "removeView", removeHandler)
            true
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "WindowManagerGlobal.removeView hook failed: ${err.message}")
        }.getOrDefault(false)
        val removeImmediateHooked = runCatching {
            XposedReflect.hookAllMethods(xposed, wmgClass, "removeViewImmediate", removeHandler)
            true
        }.getOrDefault(false)
        val removeHooked = removeViewHooked || removeImmediateHooked

        XposedReflect.logInfo(xposed, TAG, "SecurityCenterSidebarHook installed (add=$addHooked, update=$updateHooked, remove=$removeHooked)")
    }

    private fun ensureToolBoxObserverRegistered(ctx: Context) {
        if (!toolBoxObserverRegistered.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext ?: ctx
        val registered = runCatching {
            val uri = Settings.Global.getUriFor("tool_box_show_state") ?: return@runCatching false
            val observer = object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean) {
                    val showing = readToolBoxShowingFromSettings(appCtx)
                    cachedToolBoxShowing = showing
                    if (!showing) {
                        val snapshot = synchronized(trackedRoots) { trackedRoots.values.toList() }
                        for (tracked in snapshot) {
                            cancelRootWatchers(tracked)
                        }
                        stashEmptyUntilMs = 0L
                        reportHidden(appCtx)
                    } else {
                        stashEmptyUntilMs = 0L
                        val roots = synchronized(trackedRoots) {
                            trackedRoots.keys.filter { it.isAttachedToWindow }
                        }
                        for (v in roots) {
                            scheduleStabilityWatch(v)
                        }
                    }
                }
            }
            appCtx.contentResolver.registerContentObserver(uri, false, observer)
            cachedToolBoxShowing = readToolBoxShowingFromSettings(appCtx)
            true
        }.getOrDefault(false)
        if (!registered) {
            toolBoxObserverRegistered.set(false)
            cachedToolBoxShowing = null
        }
    }

    private fun cancelRootWatchers(tracked: TrackedRoot) {
        tracked.pendingPollRunnable?.let { mainHandler.removeCallbacks(it) }
        tracked.pendingPollRunnable = null
        tracked.pendingSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        tracked.pendingSettleRunnable = null
        tracked.watchStartedMs = 0L
        tracked.firstCandidateMs = 0L
        tracked.lastCandidateRect = null
    }

    private fun trackSidebarRoot(root: View, title: String) {
        root.context?.let { ensureToolBoxObserverRegistered(it) }
        if (trackedRoots.containsKey(root)) {
            scheduleStabilityWatch(root)
            return
        }
        val layoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            scheduleStabilityWatch(v)
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                stashEmptyUntilMs = 0L
                scheduleStabilityWatch(v)
            }

            override fun onViewDetachedFromWindow(v: View) {
                trackedRoots[v]?.let { cancelRootWatchers(it) }
                stashEmptyUntilMs = 0L
                if (activeRootRef?.get() === v) {
                    reportHidden(v.context)
                }
            }
        }
        trackedRoots[root] = TrackedRoot(WeakReference(root), title, layoutListener, attachListener)
        stashEmptyUntilMs = 0L
        root.addOnLayoutChangeListener(layoutListener)
        root.addOnAttachStateChangeListener(attachListener)
        scheduleStabilityWatch(root)
    }

    private fun untrackSidebarRoot(root: View) {
        val tracked = trackedRoots.remove(root) ?: return
        runCatching { root.removeOnLayoutChangeListener(tracked.layoutListener) }
        runCatching { root.removeOnAttachStateChangeListener(tracked.attachListener) }
        mainHandler.post { cancelRootWatchers(tracked) }
        stashEmptyUntilMs = 0L
        if (activeRootRef?.get() === root) {
            reportHidden(root.context)
        }
    }

    private fun scheduleStabilityWatch(root: View) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val rootRef = WeakReference(root)
            mainHandler.post {
                val v = rootRef.get() ?: return@post
                scheduleStabilityWatch(v)
            }
            return
        }
        val tracked = trackedRoots[root] ?: return
        if (tracked.pendingPollRunnable != null) {
            return
        }
        tracked.pendingSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        tracked.pendingSettleRunnable = null
        tracked.watchStartedMs = SystemClock.uptimeMillis()
        tracked.firstCandidateMs = 0L
        tracked.lastCandidateRect = null
        val rootRef = WeakReference(root)
        val poll = Runnable {
            val v = rootRef.get() ?: return@Runnable
            pollStabilityStep(v)
        }
        tracked.pendingPollRunnable = poll
        mainHandler.postDelayed(poll, INITIAL_PROBE_DELAY_MS)
    }

    private fun scheduleNextPoll(root: View, tracked: TrackedRoot, delayMs: Long) {
        val rootRef = WeakReference(root)
        val poll = Runnable {
            val v = rootRef.get() ?: return@Runnable
            pollStabilityStep(v)
        }
        tracked.pendingPollRunnable = poll
        mainHandler.postDelayed(poll, delayMs)
    }

    internal fun shouldAllowWithoutToolBoxState(
        rootTouchable: Boolean,
        rect: NativeSidebarGeometry.ScreenRect?,
        screenW: Int,
        screenH: Int,
        density: Float
    ): Boolean = rootTouchable && rect != null &&
        NativeSidebarGeometry.isVisibleSidebarOrCollapsedToolboxRect(rect, screenW, screenH, density)

    private fun readToolBoxShowingFromSettings(ctx: Context): Boolean = runCatching {
        Settings.Global.getInt(ctx.contentResolver, "tool_box_show_state", 0) != 0
    }.getOrDefault(false)

    private fun isNativeToolBoxShowing(ctx: Context): Boolean {
        val cached = cachedToolBoxShowing
        if (toolBoxObserverRegistered.get() && cached != null) {
            return cached
        }
        return readToolBoxShowingFromSettings(ctx)
    }

    private fun isRootWindowTouchable(root: View): Boolean {
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return true
        return (lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
    }

    private fun pollStabilityStep(root: View) {
        val tracked = trackedRoots[root] ?: return
        tracked.pendingPollRunnable = null
        val ctx = root.context?.applicationContext ?: root.context ?: return
        if (!root.isAttachedToWindow || root.visibility != View.VISIBLE || !root.isShown) {
            cancelRootWatchers(tracked)
            if (activeRootRef?.get() === root) {
                reportHidden(ctx)
            }
            return
        }
        val (screenW, screenH, density) = readRealScreenMetrics(root, ctx)
        if (screenW <= 0 || screenH <= 0 || NativeSidebarGeometry.isCompactLandscape(screenW, screenH, density)) {
            cancelRootWatchers(tracked)
            if (activeRootRef?.get() === root) {
                reportHidden(ctx)
            }
            return
        }
        val now = SystemClock.uptimeMillis()
        if (!lastReportedVisible && now < stashEmptyUntilMs) {
            cancelRootWatchers(tracked)
            return
        }
        val toolBoxShowing = isNativeToolBoxShowing(ctx)
        val rootTouchable = isRootWindowTouchable(root)
        val scan = findSidebarPillRect(root, screenW, screenH, density)
        val pillRect = scan?.rect
        val allowWithoutFlag = shouldAllowWithoutToolBoxState(rootTouchable, pillRect, screenW, screenH, density)
        if (!toolBoxShowing && !allowWithoutFlag) {
            if (lastReportedVisible) {
                cancelRootWatchers(tracked)
                reportHidden(ctx)
            } else if ((now - tracked.watchStartedMs) < MAX_EMPTY_POLL_MS) {
                scheduleNextPoll(root, tracked, STABILITY_POLL_MS)
            } else {
                cancelRootWatchers(tracked)
            }
            return
        }
        if (scan == null || pillRect == null) {
            tracked.lastCandidateRect = null
            tracked.firstCandidateMs = 0L
            if (lastReportedVisible && activeRootRef?.get() === root) {
                cancelRootWatchers(tracked)
                reportHidden(ctx)
            } else if (!lastReportedVisible && (now - tracked.watchStartedMs) < MAX_EMPTY_POLL_MS) {
                scheduleNextPoll(root, tracked, STABILITY_POLL_MS)
            } else {
                cancelRootWatchers(tracked)
            }
            return
        }

        if (lastReportedVisible && NativeSidebarGeometry.isRectNearSame(lastReportedRect, pillRect, tolerancePx = 2)) {
            tracked.lastCandidateRect = pillRect
            return
        }
        if (tracked.firstCandidateMs == 0L) {
            tracked.firstCandidateMs = now
        }
        val isStable = tracked.lastCandidateRect != null &&
            NativeSidebarGeometry.isRectNearSame(tracked.lastCandidateRect, pillRect, STABILITY_TOLERANCE_PX)
        val waitedEnough = (now - tracked.firstCandidateMs) >= MAX_STABILITY_WAIT_MS
        if (!isStable && !waitedEnough) {
            tracked.lastCandidateRect = pillRect
            scheduleNextPoll(root, tracked, STABILITY_POLL_MS)
            return
        }

        tracked.lastCandidateRect = pillRect
        activeRootRef = WeakReference(root)
        xposedRef?.let { xp ->
            XposedReflect.logInfo(
                xp,
                TAG,
                "exact rect=$pillRect stable=$isStable waitMs=${now - tracked.firstCandidateMs} totalMs=${now - tracked.watchStartedMs} tx=${scan.tx} ty=${scan.ty} sx=${"%.2f".format(scan.sx)} sy=${"%.2f".format(scan.sy)}"
            )
        }
        dispatchExactRect(root, ctx, tracked.title, pillRect, allowWithoutToolBoxFlag = allowWithoutFlag)

        tracked.pendingSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        val rootRef = WeakReference(root)
        val settle = Runnable {
            val v = rootRef.get() ?: return@Runnable
            val curTracked = trackedRoots[v] ?: return@Runnable
            curTracked.pendingSettleRunnable = null
            if (!v.isAttachedToWindow || v.visibility != View.VISIBLE || !v.isShown) {
                if (activeRootRef?.get() === v) reportHidden(ctx)
                return@Runnable
            }
            val (sw, sh, d) = readRealScreenMetrics(v, ctx)
            if (sw <= 0 || sh <= 0 || NativeSidebarGeometry.isCompactLandscape(sw, sh, d)) return@Runnable
            val recheck = findSidebarPillRect(v, sw, sh, d)
            val recheckAllowed = isNativeToolBoxShowing(ctx) ||
                shouldAllowWithoutToolBoxState(isRootWindowTouchable(v), recheck?.rect, sw, sh, d)
            if (!recheckAllowed || recheck == null) {
                if (lastReportedVisible && activeRootRef?.get() === v) reportHidden(ctx)
            } else if (!NativeSidebarGeometry.isRectNearSame(lastReportedRect, recheck.rect, tolerancePx = SETTLE_DRIFT_THRESHOLD_PX)) {
                scheduleStabilityWatch(v)
            }
        }
        tracked.pendingSettleRunnable = settle
        mainHandler.postDelayed(settle, SETTLE_RECHECK_MS)
    }

    private fun dispatchExactRect(
        root: View,
        ctx: Context,
        trackedTitle: String,
        pillRect: NativeSidebarGeometry.ScreenRect,
        allowWithoutToolBoxFlag: Boolean = false
    ) {
        desiredVisible = true
        val seq = reportSeq.incrementAndGet()
        ipcExecutor.execute {
            runCatching {
                if (reportSeq.get() != seq) return@runCatching
                if (!allowWithoutToolBoxFlag && !isNativeToolBoxShowing(ctx)) {
                    desiredVisible = false
                    lastReportedRect = null
                    if (activeRootRef?.get() === root) {
                        activeRootRef = null
                    }
                    if (lastReportedVisible) {
                        lastReportedVisible = false
                        ctx.contentResolver.call(
                            PortalBridgeProvider.CONTENT_URI,
                            PortalBridgeProvider.METHOD_NATIVE_SIDEBAR_HIDDEN,
                            null,
                            null
                        )
                    }
                    return@runCatching
                }
                if (lastReportedVisible && lastReportedRect == pillRect) {
                    return@runCatching
                }
                val extras = Bundle().apply {
                    putInt("left", pillRect.left)
                    putInt("top", pillRect.top)
                    putInt("right", pillRect.right)
                    putInt("bottom", pillRect.bottom)
                    putString("title", trackedTitle)
                    putBoolean("exact", true)
                }
                val reply = ctx.contentResolver.call(
                    PortalBridgeProvider.CONTENT_URI,
                    PortalBridgeProvider.METHOD_NATIVE_SIDEBAR_SHOWN,
                    null,
                    extras
                )
                if (reply != null && !reply.getBoolean(PortalBridgeProvider.KEY_HAS_STASH, true)) {
                    stashEmptyUntilMs = SystemClock.uptimeMillis() + EMPTY_STASH_BACKOFF_MS
                    desiredVisible = false
                    lastReportedVisible = false
                    lastReportedRect = null
                    if (activeRootRef?.get() === root) activeRootRef = null
                    return@runCatching
                }
                val ok = reply?.getBoolean("ok", false) ?: false
                if (!ok) {
                    if (!lastReportedVisible) {
                        desiredVisible = false
                        lastReportedRect = null
                    }
                    return@runCatching
                }
                stashEmptyUntilMs = 0L
                if (reportSeq.get() != seq) {
                    // Only send compensating HIDDEN if superseded by a hide; a newer Show supersedes directly.
                    if (!desiredVisible) {
                        ctx.contentResolver.call(
                            PortalBridgeProvider.CONTENT_URI,
                            PortalBridgeProvider.METHOD_NATIVE_SIDEBAR_HIDDEN,
                            null,
                            null
                        )
                        lastReportedVisible = false
                        lastReportedRect = null
                    }
                    return@runCatching
                }
                lastReportedVisible = true
                lastReportedRect = pillRect
            }
        }
    }

    private fun reportHidden(context: Context) {
        activeRootRef = null
        stashEmptyUntilMs = 0L
        desiredVisible = false
        val seq = reportSeq.incrementAndGet()
        val appCtx = context.applicationContext ?: context
        ipcExecutor.execute {
            runCatching {
                if (reportSeq.get() != seq) return@runCatching
                if (!lastReportedVisible) {
                    lastReportedRect = null
                    return@runCatching
                }
                lastReportedVisible = false
                lastReportedRect = null
                appCtx.contentResolver.call(
                    PortalBridgeProvider.CONTENT_URI,
                    PortalBridgeProvider.METHOD_NATIVE_SIDEBAR_HIDDEN,
                    null,
                    null
                )
            }
        }
    }

    private fun readRealScreenMetrics(root: View, ctx: Context): Triple<Int, Int, Float> {
        val now = SystemClock.uptimeMillis()
        val prevW = cachedScreenW
        val prevH = cachedScreenH
        val prevD = cachedScreenDensity
        if (prevW > 0 && prevH > 0 && prevD > 0f && (now - cachedScreenMetricsAtMs) in 0L..500L) {
            return Triple(prevW, prevH, prevD)
        }
        val density = ctx.resources.displayMetrics.density
        val wm = runCatching { ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()
        val bounds: Rect? = runCatching { wm?.maximumWindowMetrics?.bounds }.getOrNull()
        val result = if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            Triple(bounds.width(), bounds.height(), density)
        } else {
            val dm = ctx.resources.displayMetrics
            Triple(dm.widthPixels, dm.heightPixels, density)
        }
        cachedScreenW = result.first
        cachedScreenH = result.second
        cachedScreenDensity = result.third
        cachedScreenMetricsAtMs = now
        return result
    }

    private fun findSidebarPillRect(
        root: View,
        screenW: Int,
        screenH: Int,
        density: Float
    ): SidebarScanResult? {
        val rootW = root.width
        val rootH = root.height
        if (rootW <= 0 || rootH <= 0) return null

        val rootScreenLoc = rootScreenLocScratch
        val rootWinLoc = rootWinLocScratch
        root.getLocationOnScreen(rootScreenLoc)
        root.getLocationInWindow(rootWinLoc)
        val rootWinScreenX = (rootScreenLoc[0] - rootWinLoc[0]).toFloat()
        val rootWinScreenY = (rootScreenLoc[1] - rootWinLoc[1]).toFloat()

        val minW = (36f * density).toInt()
        val maxW = minOf((220f * density).toInt(), (screenW * 0.55f).toInt())
        val minH = (120f * density).toInt()
        val maxH = (screenH * 0.88f).toInt()
        val maxEdgeDist = (48f * density).toInt()
        val visRect = Rect()
        val rootLp = root.layoutParams as? WindowManager.LayoutParams
        val rootForcesRight = rootLp != null &&
            (((rootLp.gravity and 0x07) == 0x05) || rootLp.x > screenW / 2)

        val candidates = ArrayList<CandidateMeta>()
        val compactCandidates = ArrayList<CandidateMeta>()
        val extraParts = ArrayList<NativeSidebarGeometry.ScreenRect>()
        val minPartW = (36f * density).toInt()

        fun maybeRecordCandidate(
            rawLeft: Int,
            rawTop: Int,
            rawRight: Int,
            rawBottom: Int,
            insetPaddingView: View?,
            accTx: Float,
            accTy: Float,
            accSx: Float,
            accSy: Float
        ) {
            val left = rawLeft
            var top = rawTop
            val right = rawRight
            var bottom = rawBottom
            // Inset transparent outer padding so the trigger hugs the real glass edge closely.
            if (insetPaddingView != null && insetPaddingView.background == null &&
                (insetPaddingView.paddingTop > 0 || insetPaddingView.paddingBottom > 0)
            ) {
                val insetTop = top + insetPaddingView.paddingTop
                val insetBottom = bottom - insetPaddingView.paddingBottom
                if (insetBottom > insetTop) {
                    top = insetTop
                    bottom = insetBottom
                }
            }
            val nearLeft = left in -maxEdgeDist..maxEdgeDist
            val nearRight = (screenW - right) in -maxEdgeDist..maxEdgeDist
            val skipTransientLeft = rootForcesRight && left < screenW / 2
            if (!skipTransientLeft && (nearLeft || nearRight) && top >= 0 && bottom <= screenH + maxEdgeDist) {
                val clamped = NativeSidebarGeometry.ScreenRect(
                    left = left.coerceIn(0, screenW),
                    top = top.coerceIn(0, screenH),
                    right = right.coerceIn(0, screenW),
                    bottom = bottom.coerceIn(0, screenH)
                )
                if (clamped.width > 0 && clamped.height > 0) {
                    if (clamped.width in minW..maxW && clamped.height in minH..maxH) {
                        candidates.add(
                            CandidateMeta(
                                rect = clamped,
                                tx = accTx.roundToInt(),
                                ty = accTy.roundToInt(),
                                sx = accSx,
                                sy = accSy
                            )
                        )
                    } else if (NativeSidebarGeometry.isCollapsedToolboxButtonRect(clamped, screenW, screenH, density)) {
                        compactCandidates.add(
                            CandidateMeta(
                                rect = clamped,
                                tx = accTx.roundToInt(),
                                ty = accTy.roundToInt(),
                                sx = accSx,
                                sy = accSy
                            )
                        )
                    } else if (clamped.width in minPartW..maxW && clamped.height < minH) {
                        extraParts.add(clamped)
                    }
                }
            }
        }

        fun visit(
            v: View,
            originX: Float,
            originY: Float,
            accTx: Float,
            accTy: Float,
            accSx: Float,
            accSy: Float
        ): NativeSidebarGeometry.ScreenRect? {
            if (!v.isShown || v.alpha <= 0.15f) return null
            val w = v.width
            val h = v.height
            if (w <= 0 || h <= 0) return null
            var childrenUnion: NativeSidebarGeometry.ScreenRect? = null
            if (v is ViewGroup) {
                val sx = v.scrollX.toFloat()
                val sy = v.scrollY.toFloat()
                for (i in 0 until v.childCount) {
                    val child = v.getChildAt(i) ?: continue
                    val childTx = child.translationX
                    val childTy = child.translationY
                    val childX = originX + child.left - sx + childTx
                    val childY = originY + child.top - sy + childTy
                    val childBounds = visit(
                        child,
                        childX,
                        childY,
                        accTx + childTx,
                        accTy + childTy,
                        accSx * child.scaleX,
                        accSy * child.scaleY
                    )
                    if (childBounds != null) {
                        childrenUnion = NativeSidebarGeometry.unionRects(childrenUnion, childBounds)
                    }
                }
            }
            val paintsSelf = v !is ViewGroup || v.background != null || v.foreground != null || v.clipToOutline
            if (paintsSelf) {
                if (!v.getGlobalVisibleRect(visRect) || visRect.width() <= 0 || visRect.height() <= 0) {
                    return childrenUnion
                }
                val left = originX.roundToInt()
                val top = originY.roundToInt()
                val right = left + w
                val bottom = top + h
                val screenVisW = minOf(right, screenW) - maxOf(left, 0)
                val screenVisH = minOf(bottom, screenH) - maxOf(top, 0)
                if (screenVisW <= 0 || screenVisH <= 0) {
                    return childrenUnion
                }
                val selfClamped = NativeSidebarGeometry.ScreenRect(
                    left = left.coerceIn(0, screenW),
                    top = top.coerceIn(0, screenH),
                    right = right.coerceIn(0, screenW),
                    bottom = bottom.coerceIn(0, screenH)
                )
                if (w in minPartW..maxW) {
                    val minVisW = (w * 0.72f).toInt().coerceAtLeast(minPartW / 2)
                    if (screenVisW >= minVisW && visRect.width() >= (minPartW / 2)) {
                        maybeRecordCandidate(left, top, right, bottom, v, accTx, accTy, accSx, accSy)
                    }
                }
                return if (selfClamped.width <= maxW && selfClamped.height <= maxH) {
                    NativeSidebarGeometry.unionRects(childrenUnion, selfClamped)
                } else {
                    childrenUnion
                }
            }
            if (childrenUnion != null && childrenUnion.width in minW..maxW && childrenUnion.height in minH..maxH) {
                maybeRecordCandidate(
                    childrenUnion.left,
                    childrenUnion.top,
                    childrenUnion.right,
                    childrenUnion.bottom,
                    null,
                    accTx,
                    accTy,
                    accSx,
                    accSy
                )
            }
            return childrenUnion
        }

        visit(
            root,
            rootWinScreenX + root.translationX,
            rootWinScreenY + root.translationY,
            root.translationX,
            root.translationY,
            root.scaleX,
            root.scaleY
        )
        if (candidates.isEmpty()) {
            val compactAnchor = compactCandidates.maxByOrNull {
                it.rect.width.toLong() * it.rect.height.toLong()
            } ?: return null
            return SidebarScanResult(
                rect = compactAnchor.rect,
                tx = compactAnchor.tx,
                ty = compactAnchor.ty,
                sx = compactAnchor.sx,
                sy = compactAnchor.sy
            )
        }

        // Pick the tallest enclosing pill container (breaking ties by largest area)
        // so an inner RecyclerView never shadows the outer capsule or bottom "更多应用" footer.
        val anchorMeta = candidates.maxWithOrNull(
            compareBy<CandidateMeta> { it.rect.height }
                .thenBy { it.rect.width.toLong() * it.rect.height.toLong() }
        ) ?: return null
        val anchor = anchorMeta.rect

        var uLeft = anchor.left
        var uTop = anchor.top
        var uRight = anchor.right
        var uBottom = anchor.bottom
        val maxCenterDx = (28f * density).toInt()
        val maxVertGap = (28f * density).toInt()
        val anchorCx = anchor.centerX

        val allParts = candidates.map { it.rect } + extraParts
        var changed = true
        while (changed) {
            changed = false
            for (part in allParts) {
                if (kotlin.math.abs(part.centerX - anchorCx) > maxCenterDx) continue
                val withinBand = part.top <= uBottom + maxVertGap && part.bottom >= uTop - maxVertGap
                if (!withinBand) continue
                val nextLeft = minOf(uLeft, part.left)
                val nextTop = minOf(uTop, part.top)
                val nextRight = maxOf(uRight, part.right)
                val nextBottom = maxOf(uBottom, part.bottom)
                if ((nextBottom - nextTop) > maxH) continue
                if (nextLeft != uLeft || nextTop != uTop || nextRight != uRight || nextBottom != uBottom) {
                    uLeft = nextLeft
                    uTop = nextTop
                    uRight = nextRight
                    uBottom = nextBottom
                    changed = true
                }
            }
        }

        val finalRect = NativeSidebarGeometry.ScreenRect(uLeft, uTop, uRight, uBottom)
            .takeIf { it.width > 0 && it.height > 0 } ?: return null
        return SidebarScanResult(
            rect = finalRect,
            tx = anchorMeta.tx,
            ty = anchorMeta.ty,
            sx = anchorMeta.sx,
            sy = anchorMeta.sy
        )
    }
}
