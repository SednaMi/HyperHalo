package com.hyperhalo.overlay

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure JVM-testable geometry and scroll/gesture tracking logic for secondary-finger swipes.
 */
object SecondarySwipeLogic {
    enum class Target {
        NONE,
        DOCK_SCROLL,
        EDGE_BACK,
        HOST_APP
    }

    enum class EdgeBackMoveResult {
        UNCHANGED,
        ARMED_NOW,
        DISARMED,
        CANCELLED
    }

    fun isPointInDockScrollZone(
        x: Float,
        y: Float,
        dockLeft: Float,
        dockTop: Float,
        dockRight: Float,
        dockBottom: Float,
        dockOnRight: Boolean,
        inwardPadPx: Float,
        outwardPadPx: Float,
        verticalPadPx: Float
    ): Boolean {
        if (dockRight <= dockLeft || dockBottom <= dockTop) return false
        val minX = if (dockOnRight) dockLeft - inwardPadPx else dockLeft - outwardPadPx
        val maxX = if (dockOnRight) dockRight + outwardPadPx else dockRight + inwardPadPx
        val minY = dockTop - verticalPadPx
        val maxY = dockBottom + verticalPadPx
        return x in minX..maxX && y in minY..maxY
    }

    fun isPointInEdgeBackZone(
        x: Float,
        y: Float,
        screenWidthPx: Int,
        screenHeightPx: Int,
        edgeZonePx: Float,
        verticalMarginPx: Float
    ): Boolean {
        if (screenWidthPx <= 0 || screenHeightPx <= 0) return false
        val inEdgeX = x <= edgeZonePx || x >= screenWidthPx - edgeZonePx
        val inValidY = y >= verticalMarginPx && y <= screenHeightPx - verticalMarginPx
        return inEdgeX && inValidY
    }

    /**
     * Single-stage edge Back gesture tracker.
     * Triggers strictly on release when armed — never on dwell/hold (no stage-2 app switching).
     */
    class EdgeBackTracker(
        private val triggerPx: Float,
        private val cancelPx: Float,
        private val maxVerticalDriftPx: Float
    ) {
        private var startX: Float = 0f
        private var startY: Float = 0f
        private var fromLeftEdge: Boolean = true
        private var active: Boolean = false

        var armed: Boolean = false
            private set
        var cancelled: Boolean = false
            private set

        fun reset(startX: Float, startY: Float, fromLeftEdge: Boolean) {
            this.startX = startX
            this.startY = startY
            this.fromLeftEdge = fromLeftEdge
            this.active = true
            this.armed = false
            this.cancelled = false
        }

        fun clear() {
            active = false
            armed = false
            cancelled = false
            startX = 0f
            startY = 0f
        }

        fun onMove(x: Float, y: Float): EdgeBackMoveResult {
            if (!active || cancelled) return EdgeBackMoveResult.UNCHANGED
            val inwardDx = if (fromLeftEdge) (x - startX) else (startX - x)
            val absDy = abs(y - startY)
            if (!armed && absDy > max(inwardDx * 1.25f, maxVerticalDriftPx)) {
                cancelled = true
                return EdgeBackMoveResult.CANCELLED
            }
            if (!armed && inwardDx >= triggerPx && inwardDx > absDy * 1.15f) {
                armed = true
                return EdgeBackMoveResult.ARMED_NOW
            }
            if (armed && inwardDx < cancelPx) {
                armed = false
                return EdgeBackMoveResult.DISARMED
            }
            return EdgeBackMoveResult.UNCHANGED
        }

        fun finishShouldTrigger(): Boolean {
            val shouldTrigger = active && armed && !cancelled
            clear()
            return shouldTrigger
        }
    }

    class ScrollTracker(
        private val minFlingVelocityPxPerSec: Float = 180f,
        private val maxFlingVelocityPxPerSec: Float = 7200f
    ) {
        private var lastY: Float = 0f
        private var lastTimeMs: Long = 0L
        private var scrollRemainderPx: Float = 0f
        private var velocityY: Float = 0f
        private var active: Boolean = false

        fun reset(startY: Float, nowMs: Long) {
            lastY = startY
            lastTimeMs = nowMs
            scrollRemainderPx = 0f
            velocityY = 0f
            active = true
        }

        fun clear() {
            lastY = 0f
            lastTimeMs = 0L
            scrollRemainderPx = 0f
            velocityY = 0f
            active = false
        }

        /**
         * Returns the whole-pixel vertical scroll delta for [ScrollView.scrollBy].
         * Finger moving up (y < lastY) yields a positive delta (scroll content down).
         */
        fun onMove(y: Float, nowMs: Long): Int {
            if (!active) {
                reset(y, nowMs)
                return 0
            }
            val rawDeltaY = lastY - y
            val dtMs = (nowMs - lastTimeMs).coerceAtLeast(1L)
            lastY = y
            lastTimeMs = nowMs

            if (dtMs in 1L..160L) {
                val sampleVelocity = rawDeltaY * 1000f / dtMs.toFloat()
                velocityY = if (velocityY == 0f) {
                    sampleVelocity
                } else {
                    velocityY * 0.45f + sampleVelocity * 0.55f
                }
            } else {
                velocityY = 0f
            }

            if (scrollRemainderPx * rawDeltaY < 0f) {
                scrollRemainderPx = 0f
            }
            scrollRemainderPx += rawDeltaY
            val wholePx = scrollRemainderPx.toInt()
            if (wholePx != 0) {
                scrollRemainderPx -= wholePx
            }
            return wholePx
        }

        /**
         * Returns the signed fling velocity for [ScrollView.fling], or 0 if below threshold.
         */
        fun finishFlingVelocityY(nowMs: Long = lastTimeMs): Int {
            val v = velocityY
            val idleMs = nowMs - lastTimeMs
            clear()
            if (idleMs > 120L || abs(v) < minFlingVelocityPxPerSec) return 0
            return v.coerceIn(-maxFlingVelocityPxPerSec, maxFlingVelocityPxPerSec).roundToInt()
        }
    }
}

/**
 * Unified router for secondary-finger swipes during an active drag session:
 * - Swipes starting over the scrollable dock column scroll the dock 1:1 with momentum fling.
 * - Swipes starting at the left/right screen edge trigger a single-stage Back press on release.
 * - Swipes starting elsewhere are optionally forwarded to the underlying host app.
 */
class SecondarySwipeRouter(
    private val dockViewProvider: () -> View?,
    private val dockScrollView: ScrollView,
    private val isDockOnRight: () -> Boolean,
    private val density: Float,
    private val onDockScrolled: () -> Unit = {},
    private val forwardToHost: ((action: Int, rawX: Float, rawY: Float) -> Unit)? = null,
    private val screenWidthPx: Int = 0,
    private val screenHeightPx: Int = 0,
    private val onEdgeBackArmed: (() -> Unit)? = null,
    private val onEdgeBackDisarmed: (() -> Unit)? = null,
    private val onEdgeBackTriggered: (() -> Unit)? = null
) {
    private val inwardPadPx = 32f * density
    private val outwardPadPx = 24f * density
    private val verticalPadPx = 24f * density
    private val edgeZonePx = 20f * density
    private val edgeVerticalMarginPx = 48f * density
    private val tracker = SecondarySwipeLogic.ScrollTracker(
        minFlingVelocityPxPerSec = 180f * density.coerceAtLeast(1f),
        maxFlingVelocityPxPerSec = 4200f * density.coerceAtLeast(1f)
    )
    private val edgeBackTracker = SecondarySwipeLogic.EdgeBackTracker(
        triggerPx = 38f * density.coerceAtLeast(1f),
        cancelPx = 18f * density.coerceAtLeast(1f),
        maxVerticalDriftPx = 22f * density.coerceAtLeast(1f)
    )
    private val dockLoc = IntArray(2)
    private var activeTarget: SecondarySwipeLogic.Target = SecondarySwipeLogic.Target.NONE
    private var edgeStartX: Float = 0f
    private var edgeStartY: Float = 0f
    private var lastEdgeBackTriggerMs: Long = 0L
    private var pendingScrollDy: Int = 0
    private var scrollFrameScheduled: Boolean = false
    private val scrollFrameCallback = android.view.Choreographer.FrameCallback {
        scrollFrameScheduled = false
        val dy = pendingScrollDy
        pendingScrollDy = 0
        if (dy != 0 && dockScrollView.isAttachedToWindow) {
            dockScrollView.scrollBy(0, dy)
            onDockScrolled()
        }
    }

    private fun cancelScheduledScroll() {
        pendingScrollDy = 0
        if (scrollFrameScheduled) {
            scrollFrameScheduled = false
            android.view.Choreographer.getInstance().removeFrameCallback(scrollFrameCallback)
        }
    }

    fun onStart(rawX: Float, rawY: Float) {
        if (activeTarget != SecondarySwipeLogic.Target.NONE) {
            onCancel(rawX, rawY)
        }
        val dockView = dockViewProvider()
        val dockAttached = dockView != null && dockView.isAttachedToWindow && dockScrollView.isAttachedToWindow
        val canScrollDock = dockAttached && (dockScrollView.canScrollVertically(-1) || dockScrollView.canScrollVertically(1))
        val hitDock = if (dockAttached && dockView != null && dockView.width > 0 && dockView.height > 0 && canScrollDock) {
            dockView.getLocationOnScreen(dockLoc)
            SecondarySwipeLogic.isPointInDockScrollZone(
                x = rawX,
                y = rawY,
                dockLeft = dockLoc[0].toFloat(),
                dockTop = dockLoc[1].toFloat(),
                dockRight = (dockLoc[0] + dockView.width).toFloat(),
                dockBottom = (dockLoc[1] + dockView.height).toFloat(),
                dockOnRight = isDockOnRight(),
                inwardPadPx = inwardPadPx,
                outwardPadPx = outwardPadPx,
                verticalPadPx = verticalPadPx
            )
        } else {
            false
        }

        if (hitDock) {
            activeTarget = SecondarySwipeLogic.Target.DOCK_SCROLL
            dockScrollView.fling(0)
            tracker.reset(rawY, SystemClock.uptimeMillis())
        } else if (onEdgeBackTriggered != null &&
            SecondarySwipeLogic.isPointInEdgeBackZone(
                x = rawX,
                y = rawY,
                screenWidthPx = screenWidthPx,
                screenHeightPx = screenHeightPx,
                edgeZonePx = edgeZonePx,
                verticalMarginPx = edgeVerticalMarginPx
            )
        ) {
            activeTarget = SecondarySwipeLogic.Target.EDGE_BACK
            edgeStartX = rawX
            edgeStartY = rawY
            edgeBackTracker.reset(rawX, rawY, fromLeftEdge = rawX <= edgeZonePx)
        } else if (forwardToHost != null) {
            activeTarget = SecondarySwipeLogic.Target.HOST_APP
            forwardToHost.invoke(MotionEvent.ACTION_DOWN, rawX, rawY)
        } else {
            activeTarget = SecondarySwipeLogic.Target.NONE
        }
    }

    fun onMove(rawX: Float, rawY: Float) {
        when (activeTarget) {
            SecondarySwipeLogic.Target.DOCK_SCROLL -> {
                if (!dockScrollView.isAttachedToWindow) {
                    cancelScheduledScroll()
                    tracker.clear()
                    activeTarget = SecondarySwipeLogic.Target.NONE
                    return
                }
                val dy = tracker.onMove(rawY, SystemClock.uptimeMillis())
                if (dy != 0) {
                    pendingScrollDy += dy
                    if (!scrollFrameScheduled) {
                        scrollFrameScheduled = true
                        android.view.Choreographer.getInstance().postFrameCallback(scrollFrameCallback)
                    }
                }
            }
            SecondarySwipeLogic.Target.EDGE_BACK -> {
                when (edgeBackTracker.onMove(rawX, rawY)) {
                    SecondarySwipeLogic.EdgeBackMoveResult.ARMED_NOW -> {
                        onEdgeBackArmed?.invoke()
                    }
                    SecondarySwipeLogic.EdgeBackMoveResult.CANCELLED -> {
                        edgeBackTracker.clear()
                        if (forwardToHost != null) {
                            activeTarget = SecondarySwipeLogic.Target.HOST_APP
                            forwardToHost.invoke(MotionEvent.ACTION_DOWN, edgeStartX, edgeStartY)
                            forwardToHost.invoke(MotionEvent.ACTION_MOVE, rawX, rawY)
                        } else {
                            activeTarget = SecondarySwipeLogic.Target.NONE
                        }
                    }
                    SecondarySwipeLogic.EdgeBackMoveResult.DISARMED -> {
                        onEdgeBackDisarmed?.invoke()
                    }
                    SecondarySwipeLogic.EdgeBackMoveResult.UNCHANGED -> Unit
                }
            }
            SecondarySwipeLogic.Target.HOST_APP -> {
                forwardToHost?.invoke(MotionEvent.ACTION_MOVE, rawX, rawY)
            }
            SecondarySwipeLogic.Target.NONE -> Unit
        }
    }

    fun onEnd(rawX: Float, rawY: Float) {
        when (activeTarget) {
            SecondarySwipeLogic.Target.DOCK_SCROLL -> {
                if (pendingScrollDy != 0 && dockScrollView.isAttachedToWindow) {
                    val dy = pendingScrollDy
                    cancelScheduledScroll()
                    dockScrollView.scrollBy(0, dy)
                    onDockScrolled()
                } else {
                    cancelScheduledScroll()
                }
                val flingVy = tracker.finishFlingVelocityY(SystemClock.uptimeMillis())
                if (flingVy != 0 && dockScrollView.isAttachedToWindow) {
                    dockScrollView.fling(flingVy)
                }
            }
            SecondarySwipeLogic.Target.EDGE_BACK -> {
                val shouldTrigger = edgeBackTracker.finishShouldTrigger()
                val now = SystemClock.uptimeMillis()
                if (shouldTrigger && now - lastEdgeBackTriggerMs >= 400L) {
                    lastEdgeBackTriggerMs = now
                    onEdgeBackTriggered?.invoke()
                }
            }
            SecondarySwipeLogic.Target.HOST_APP -> {
                forwardToHost?.invoke(MotionEvent.ACTION_UP, rawX, rawY)
            }
            SecondarySwipeLogic.Target.NONE -> Unit
        }
        activeTarget = SecondarySwipeLogic.Target.NONE
    }

    fun onCancel(rawX: Float, rawY: Float) {
        when (activeTarget) {
            SecondarySwipeLogic.Target.DOCK_SCROLL -> {
                cancelScheduledScroll()
                tracker.clear()
            }
            SecondarySwipeLogic.Target.EDGE_BACK -> {
                edgeBackTracker.clear()
            }
            SecondarySwipeLogic.Target.HOST_APP -> {
                forwardToHost?.invoke(MotionEvent.ACTION_CANCEL, rawX, rawY)
            }
            SecondarySwipeLogic.Target.NONE -> Unit
        }
        activeTarget = SecondarySwipeLogic.Target.NONE
    }

    fun reset() {
        cancelScheduledScroll()
        tracker.clear()
        edgeBackTracker.clear()
        activeTarget = SecondarySwipeLogic.Target.NONE
    }
}
