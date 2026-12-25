package com.hyperhalo.xposed

import android.content.Context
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

/**
 * Optional precision booster inside `com.miui.securitycenter`.
 * Watches native sidebar root views via WindowManagerGlobal and reports the exact visible
 * pill bounds (`exact = true`) to HyperHalo's PortalBridgeProvider without touching UI behavior.
 */
object SecurityCenterSidebarHook {

    private const val TAG = "HyperHalo.SecSidebar"
    private const val DEBOUNCE_MS = 20L
    private const val SETTLE_MS = 180L
    private const val EMPTY_STASH_BACKOFF_MS = 3_000L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val ipcExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HyperHalo-SecSidebar").apply { isDaemon = true }
    }

    private class TrackedRoot(
        val viewRef: WeakReference<View>,
        val title: String,
        val layoutListener: View.OnLayoutChangeListener,
        val attachListener: View.OnAttachStateChangeListener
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
    private val pendingReportRunnables: MutableMap<View, Runnable> =
        Collections.synchronizedMap(WeakHashMap())
    private val pendingSettleRunnables: MutableMap<View, Runnable> =
        Collections.synchronizedMap(WeakHashMap())

    @Volatile
    private var activeRootRef: WeakReference<View>? = null

    fun install(xposed: XposedInterface, classLoader: ClassLoader) {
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

        XposedReflect.logInfo(xposed, TAG, "SecurityCenterSidebarHook installed (add=$addHooked, remove=$removeHooked)")
    }

    private fun trackSidebarRoot(root: View, title: String) {
        if (trackedRoots.containsKey(root)) return
        val layoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            scheduleReport(v)
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                scheduleReport(v)
            }

            override fun onViewDetachedFromWindow(v: View) {
                if (activeRootRef?.get() === v) {
                    reportHidden(v.context)
                }
            }
        }
        trackedRoots[root] = TrackedRoot(WeakReference(root), title, layoutListener, attachListener)
        root.addOnLayoutChangeListener(layoutListener)
        root.addOnAttachStateChangeListener(attachListener)
        scheduleReport(root)
    }

    private fun untrackSidebarRoot(root: View) {
        val tracked = trackedRoots.remove(root) ?: return
        runCatching { root.removeOnLayoutChangeListener(tracked.layoutListener) }
        runCatching { root.removeOnAttachStateChangeListener(tracked.attachListener) }
        pendingReportRunnables.remove(root)?.let { mainHandler.removeCallbacks(it) }
        pendingSettleRunnables.remove(root)?.let { mainHandler.removeCallbacks(it) }
        if (activeRootRef?.get() === root) {
            reportHidden(root.context)
        }
    }

    private fun scheduleReport(root: View) {
        pendingReportRunnables.remove(root)?.let { mainHandler.removeCallbacks(it) }
        pendingSettleRunnables.remove(root)?.let { mainHandler.removeCallbacks(it) }
        val rootRef = WeakReference(root)
        val r = Runnable {
            val v = rootRef.get() ?: return@Runnable
            pendingReportRunnables.remove(v)
            inspectAndReport(v)
        }
        val settle = Runnable {
            val v = rootRef.get() ?: return@Runnable
            pendingSettleRunnables.remove(v)
            inspectAndReport(v)
        }
        pendingReportRunnables[root] = r
        pendingSettleRunnables[root] = settle
        mainHandler.postDelayed(r, DEBOUNCE_MS)
        mainHandler.postDelayed(settle, SETTLE_MS)
    }

    private fun isNativeToolBoxShowing(ctx: Context): Boolean = runCatching {
        Settings.Global.getInt(ctx.contentResolver, "tool_box_show_state", 0) != 0
    }.getOrDefault(false)

    private fun inspectAndReport(root: View) {
        val ctx = root.context?.applicationContext ?: root.context ?: return
        if (!root.isAttachedToWindow || root.visibility != View.VISIBLE || !root.isShown) {
            if (activeRootRef?.get() === root) {
                reportHidden(ctx)
            }
            return
        }
        val (screenW, screenH, density) = readRealScreenMetrics(root, ctx)
        if (screenW <= 0 || screenH <= 0 || NativeSidebarGeometry.isCompactLandscape(screenW, screenH, density)) {
            if (activeRootRef?.get() === root) {
                reportHidden(ctx)
            }
            return
        }

        val tracked = trackedRoots[root]
        val pillRect = findSidebarPillRect(root, screenW, screenH, density) ?: run {
            if (activeRootRef?.get() === root) {
                reportHidden(ctx)
            }
            return
        }
        activeRootRef = WeakReference(root)
        val now = SystemClock.uptimeMillis()
        if (!lastReportedVisible && now < stashEmptyUntilMs) {
            return
        }
        val prevReported = lastReportedRect
        if (lastReportedVisible && prevReported != null &&
            kotlin.math.abs(prevReported.left - pillRect.left) <= 2 &&
            kotlin.math.abs(prevReported.top - pillRect.top) <= 2 &&
            kotlin.math.abs(prevReported.right - pillRect.right) <= 2 &&
            kotlin.math.abs(prevReported.bottom - pillRect.bottom) <= 2
        ) {
            return
        }
        val trackedTitle = tracked?.title.orEmpty()
        desiredVisible = true
        val seq = reportSeq.incrementAndGet()
        ipcExecutor.execute {
            runCatching {
                if (reportSeq.get() != seq) return@runCatching
                if (!isNativeToolBoxShowing(ctx)) {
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
        val density = ctx.resources.displayMetrics.density
        val wm = runCatching { ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()
        val bounds: Rect? = runCatching { wm?.maximumWindowMetrics?.bounds }.getOrNull()
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            return Triple(bounds.width(), bounds.height(), density)
        }
        val dm = ctx.resources.displayMetrics
        return Triple(dm.widthPixels, dm.heightPixels, density)
    }

    private fun findSidebarPillRect(
        root: View,
        screenW: Int,
        screenH: Int,
        density: Float
    ): NativeSidebarGeometry.ScreenRect? {
        val rootW = root.width
        val rootH = root.height
        if (rootW <= 0 || rootH <= 0) return null
        val rootScreenLoc = IntArray(2)
        val rootWinLoc = IntArray(2)
        root.getLocationOnScreen(rootScreenLoc)
        root.getLocationInWindow(rootWinLoc)
        val rootScreenX = rootScreenLoc[0] - rootWinLoc[0]
        val rootScreenY = rootScreenLoc[1] - rootWinLoc[1]
        val winClipL = maxOf(0, rootScreenX)
        val winClipT = maxOf(0, rootScreenY)
        val winClipR = minOf(screenW, rootScreenX + rootW)
        val winClipB = minOf(screenH, rootScreenY + rootH)
        if (winClipR <= winClipL || winClipB <= winClipT) return null

        val minW = (44f * density).toInt()
        val maxW = minOf((220f * density).toInt(), (screenW * 0.55f).toInt())
        val minH = (120f * density).toInt()
        val maxH = (screenH * 0.88f).toInt()
        val maxEdgeDist = (40f * density).toInt()
        val rootLp = root.layoutParams as? WindowManager.LayoutParams
        val rootForcesRight = rootLp != null &&
            (((rootLp.gravity and 0x07) == 0x05) || rootLp.x > screenW / 2)

        val candidates = ArrayList<NativeSidebarGeometry.ScreenRect>()
        val extraParts = ArrayList<NativeSidebarGeometry.ScreenRect>()
        val minPartW = (36f * density).toInt()

        fun visit(
            v: View,
            originX: Int,
            originY: Int,
            clipL: Int,
            clipT: Int,
            clipR: Int,
            clipB: Int
        ): Boolean {
            if (!v.isShown || v.alpha <= 0.05f) return false
            val w = v.width
            val h = v.height
            if (w <= 0 || h <= 0) return false
            var childHasContent = false
            if (v is ViewGroup) {
                val childClipL = if (v.clipChildren) maxOf(clipL, originX) else clipL
                val childClipT = if (v.clipChildren) maxOf(clipT, originY) else clipT
                val childClipR = if (v.clipChildren) minOf(clipR, originX + w) else clipR
                val childClipB = if (v.clipChildren) minOf(clipB, originY + h) else clipB
                val sx = v.scrollX
                val sy = v.scrollY
                for (i in 0 until v.childCount) {
                    val child = v.getChildAt(i) ?: continue
                    val childX = originX + child.left - sx
                    val childY = originY + child.top - sy
                    if (visit(child, childX, childY, childClipL, childClipT, childClipR, childClipB)) {
                        childHasContent = true
                    }
                }
            }
            val selfHasContent = v.background != null || v !is ViewGroup || childHasContent
            if (selfHasContent && w in minPartW..maxW) {
                val visL = maxOf(originX, clipL)
                val visT = maxOf(originY, clipT)
                val visR = minOf(originX + w, clipR)
                val visB = minOf(originY + h, clipB)
                val visW = visR - visL
                val visH = visB - visT
                val hasVisible = visW >= (w * 0.72f).toInt().coerceAtLeast(minPartW / 2) && visH > 0
                if (hasVisible) {
                    val left = originX
                    var top = originY
                    val right = left + w
                    var bottom = top + h
                    // Inset transparent outer padding so the trigger hugs the real glass edge closely.
                    if (v.background == null && (v.paddingTop > 0 || v.paddingBottom > 0)) {
                        val insetTop = top + v.paddingTop
                        val insetBottom = bottom - v.paddingBottom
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
                            if (w in minW..maxW && h in minH..maxH) {
                                candidates.add(clamped)
                            } else if (h < minH) {
                                extraParts.add(clamped)
                            }
                        }
                    }
                }
            }
            return selfHasContent
        }

        visit(root, rootScreenX, rootScreenY, winClipL, winClipT, winClipR, winClipB)
        if (candidates.isEmpty()) return null

        // Pick the tallest enclosing pill container (breaking ties by largest area)
        // so an inner RecyclerView never shadows the outer capsule or bottom "更多应用" footer.
        val anchor = candidates.maxWithOrNull(
            compareBy<NativeSidebarGeometry.ScreenRect> { it.height }
                .thenBy { it.width.toLong() * it.height.toLong() }
        ) ?: return null

        var uLeft = anchor.left
        var uTop = anchor.top
        var uRight = anchor.right
        var uBottom = anchor.bottom
        val maxCenterDx = (28f * density).toInt()
        val maxVertGap = (28f * density).toInt()
        val anchorCx = anchor.centerX

        val allParts = candidates + extraParts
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

        return NativeSidebarGeometry.ScreenRect(uLeft, uTop, uRight, uBottom)
            .takeIf { it.width > 0 && it.height > 0 }
    }
}
