package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.hyperhalo.core.HyperLightSoftGlassClient
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.SubAction
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Pure layout geometry, positioning, and bridge hit-zone classification for [SecondaryCapsule].
 */
internal object SecondaryCapsuleLayout {
    const val DEFAULT_WIDTH_DP = 176
    const val MAX_WIDTH_DP = 184
    const val MIN_WIDTH_DP = 124
    const val OUTER_RADIUS_DP = OverlayDesignTokens.PANEL_RADIUS_DP
    const val PADDING_DP = 8
    const val GAP_DP = 6
    const val INNER_RADIUS_DP = OverlayDesignTokens.ROW_RADIUS_DP // OUTER_RADIUS_DP - PADDING_DP (strict concentric corners: 22 - 8 = 14)
    const val SIDEBAR_GAP_DP = 10
    const val SCREEN_MARGIN_DP = 16
    const val SINGLE_BANNER_HEIGHT_DP = 48
    const val TOP_BANNER_HEIGHT_DP = 46
    const val GRID_CELL_HEIGHT_DP = 64

    data class RectBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)
    data class RowSpec(val isBanner: Boolean, val startIndex: Int, val count: Int, val heightPx: Int)
    data class LayoutSpec(
        val widthPx: Int,
        val rows: List<RowSpec>,
        val contentHeightPx: Int,
        val windowHeightPx: Int,
        val scrollable: Boolean
    )

    enum class PointerZone {
        INSIDE_BUBBLE,
        IN_BRIDGE,
        ON_TRIGGER,
        OUTSIDE
    }

    fun resolveLayoutSpec(
        actionCount: Int,
        availableSideSpacePx: Int,
        maxSafeHeightPx: Int,
        defaultWidthPx: Int,
        maxWidthPx: Int,
        minWidthPx: Int,
        sidebarGapPx: Int,
        screenMarginPx: Int,
        paddingPx: Int,
        cellGapPx: Int,
        singleBannerHeightPx: Int,
        topBannerHeightPx: Int,
        gridCellHeightPx: Int
    ): LayoutSpec {
        val count = actionCount.coerceAtLeast(0)
        if (count == 0) {
            return LayoutSpec(0, emptyList(), 0, 0, false)
        }
        val hardCap = minOf(
            maxWidthPx.coerceAtLeast(1),
            (availableSideSpacePx - sidebarGapPx - screenMarginPx).coerceAtLeast(1)
        )
        val widthPx = minOf(defaultWidthPx.coerceAtLeast(1), hardCap)
            .coerceAtLeast(minOf(minWidthPx.coerceAtLeast(1), hardCap))

        val rows = ArrayList<RowSpec>()
        when {
            count == 1 -> {
                rows += RowSpec(isBanner = true, startIndex = 0, count = 1, heightPx = singleBannerHeightPx)
            }
            count % 2 == 1 -> {
                rows += RowSpec(isBanner = true, startIndex = 0, count = 1, heightPx = topBannerHeightPx)
                var idx = 1
                while (idx < count) {
                    rows += RowSpec(
                        isBanner = false,
                        startIndex = idx,
                        count = minOf(2, count - idx),
                        heightPx = gridCellHeightPx
                    )
                    idx += 2
                }
            }
            else -> {
                var idx = 0
                while (idx < count) {
                    rows += RowSpec(
                        isBanner = false,
                        startIndex = idx,
                        count = minOf(2, count - idx),
                        heightPx = gridCellHeightPx
                    )
                    idx += 2
                }
            }
        }

        val contentHeightPx = paddingPx * 2 +
            rows.sumOf { it.heightPx } +
            (rows.size - 1).coerceAtLeast(0) * cellGapPx
        val safeMaxH = maxSafeHeightPx.coerceAtLeast(paddingPx * 2 + singleBannerHeightPx)
        val scrollable = contentHeightPx > safeMaxH
        val windowHeightPx = if (scrollable) safeMaxH else contentHeightPx
        return LayoutSpec(
            widthPx = widthPx,
            rows = rows,
            contentHeightPx = contentHeightPx,
            windowHeightPx = windowHeightPx,
            scrollable = scrollable
        )
    }

    fun computeWindowPosition(
        bubbleWidthPx: Int,
        bubbleHeightPx: Int,
        row0HeightPx: Int,
        paddingPx: Int,
        slotCenterY: Int,
        dockLeft: Int,
        dockRight: Int,
        capsuleOnLeft: Boolean,
        screenWidth: Int,
        screenHeight: Int,
        leftSafePx: Int,
        rightSafePx: Int,
        topSafePx: Int,
        bottomSafePx: Int,
        sidebarGapPx: Int
    ): Pair<Int, Int> {
        val maxX = (screenWidth - rightSafePx - bubbleWidthPx).coerceAtLeast(leftSafePx)
        val rawX = if (capsuleOnLeft) {
            dockLeft - sidebarGapPx - bubbleWidthPx
        } else {
            dockRight + sidebarGapPx
        }
        val x = rawX.coerceIn(leftSafePx, maxX)

        val row0CenterOffsetY = paddingPx + row0HeightPx / 2
        val minY = topSafePx
        val maxY = (screenHeight - bottomSafePx - bubbleHeightPx).coerceAtLeast(minY)
        val y = (slotCenterY - row0CenterOffsetY).coerceIn(minY, maxY)
        return x to y
    }

    fun classifyPointer(
        rawX: Float,
        rawY: Float,
        bubbleRect: RectBounds,
        triggerRect: RectBounds,
        capsuleOnLeft: Boolean,
        bubblePadPx: Int,
        triggerPadPx: Int
    ): PointerZone {
        val bubbleLeft = if (capsuleOnLeft) bubbleRect.left - bubblePadPx else bubbleRect.left
        val bubbleRight = if (capsuleOnLeft) bubbleRect.right else bubbleRect.right + bubblePadPx
        val inBubble = rawX >= bubbleLeft && rawX <= bubbleRight &&
            rawY >= bubbleRect.top - bubblePadPx && rawY <= bubbleRect.bottom + bubblePadPx
        if (inBubble) return PointerZone.INSIDE_BUBBLE

        val inTrigger = rawX >= triggerRect.left - triggerPadPx &&
            rawX <= triggerRect.right + triggerPadPx &&
            rawY >= triggerRect.top - triggerPadPx &&
            rawY <= triggerRect.bottom + triggerPadPx

        val verticalPad = maxOf(bubblePadPx, triggerPadPx)
        val bridgeTop = minOf(triggerRect.top, bubbleRect.top) - verticalPad
        val bridgeBottom = maxOf(triggerRect.bottom, bubbleRect.bottom) + verticalPad
        val inDirectBridge = if (capsuleOnLeft) {
            rawX >= bubbleRect.right && rawX <= triggerRect.left &&
                rawY >= bridgeTop && rawY <= bridgeBottom
        } else {
            rawX >= triggerRect.right && rawX <= bubbleRect.left &&
                rawY >= bridgeTop && rawY <= bridgeBottom
        }
        if (inDirectBridge) return PointerZone.IN_BRIDGE
        if (inTrigger) return PointerZone.ON_TRIGGER

        // Forgiving diagonal safe-corridor on the bubble-facing edge of the trigger icon:
        // prevents accidental dismissal when gliding diagonally from the dock icon toward a lower
        // or upper row of a tall bubble, without swallowing the center of adjacent dock icons.
        val triggerW = (triggerRect.right - triggerRect.left).coerceAtLeast(0)
        val diagonalInset = minOf(triggerPadPx.toFloat(), triggerW * 0.28f)
        val inDiagonalCorridor = if (diagonalInset > 0f && rawY >= bridgeTop && rawY <= bridgeBottom) {
            if (capsuleOnLeft) {
                rawX > triggerRect.left && rawX <= triggerRect.left + diagonalInset
            } else {
                rawX < triggerRect.right && rawX >= triggerRect.right - diagonalInset
            }
        } else {
            false
        }
        if (inDiagonalCorridor) return PointerZone.IN_BRIDGE

        return PointerZone.OUTSIDE
    }

    fun findNearestChipIndex(rawX: Float, rawY: Float, rects: List<RectBounds>): Int {
        if (rects.isEmpty()) return -1
        var bestIdx = 0
        var bestDistSq = Float.MAX_VALUE
        var bestCenterDistSq = Float.MAX_VALUE
        for (i in rects.indices) {
            val r = rects[i]
            val dx = when {
                rawX < r.left -> r.left - rawX
                rawX > r.right -> rawX - r.right
                else -> 0f
            }
            val dy = when {
                rawY < r.top -> r.top - rawY
                rawY > r.bottom -> rawY - r.bottom
                else -> 0f
            }
            val distSq = dx * dx + dy * dy
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            val cdx = rawX - cx
            val cdy = rawY - cy
            val centerDistSq = cdx * cdx + cdy * cdy
            if (distSq < bestDistSq || (distSq == bestDistSq && centerDistSq < bestCenterDistSq)) {
                bestDistSq = distSq
                bestCenterDistSq = centerDistSq
                bestIdx = i
            }
        }
        return bestIdx
    }
}

/**
 * Lightweight 22dp monochrome stroke wireframe icon matching HyperOS native secondary popup glyphs.
 */
private class WireframeIconView(
    context: Context,
    private val kind: SubActionIconKind,
    initialColor: Int
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.75f * density
        color = initialColor
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = initialColor
    }
    private val path = Path()
    private val rect = RectF()

    var tintColor: Int = initialColor
        set(value) {
            if (field != value) {
                field = value
                strokePaint.color = value
                fillPaint.color = value
                invalidate()
            }
        }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = minOf(w, h)
        val ox = (w - s) / 2f
        val oy = (h - s) / 2f
        fun px(f: Float): Float = ox + s * f
        fun py(f: Float): Float = oy + s * f

        path.reset()
        when (kind) {
            SubActionIconKind.CHAT -> {
                // Rounded chat bubble with bottom-left tail
                path.moveTo(px(0.24f), py(0.20f))
                path.lineTo(px(0.76f), py(0.20f))
                path.quadTo(px(0.86f), py(0.20f), px(0.86f), py(0.30f))
                path.lineTo(px(0.86f), py(0.60f))
                path.quadTo(px(0.86f), py(0.70f), px(0.76f), py(0.70f))
                path.lineTo(px(0.42f), py(0.70f))
                path.lineTo(px(0.22f), py(0.84f))
                path.lineTo(px(0.24f), py(0.70f))
                path.quadTo(px(0.14f), py(0.70f), px(0.14f), py(0.60f))
                path.lineTo(px(0.14f), py(0.30f))
                path.quadTo(px(0.14f), py(0.20f), px(0.24f), py(0.20f))
                path.close()
                canvas.drawPath(path, strokePaint)
                val dotR = s * 0.042f
                canvas.drawCircle(px(0.36f), py(0.45f), dotR, fillPaint)
                canvas.drawCircle(px(0.50f), py(0.45f), dotR, fillPaint)
                canvas.drawCircle(px(0.64f), py(0.45f), dotR, fillPaint)
            }

            SubActionIconKind.FILE -> {
                // Clean folder outline
                path.moveTo(px(0.15f), py(0.32f))
                path.lineTo(px(0.15f), py(0.72f))
                path.quadTo(px(0.15f), py(0.80f), px(0.23f), py(0.80f))
                path.lineTo(px(0.77f), py(0.80f))
                path.quadTo(px(0.85f), py(0.80f), px(0.85f), py(0.72f))
                path.lineTo(px(0.85f), py(0.38f))
                path.quadTo(px(0.85f), py(0.30f), px(0.77f), py(0.30f))
                path.lineTo(px(0.50f), py(0.30f))
                path.lineTo(px(0.42f), py(0.22f))
                path.lineTo(px(0.23f), py(0.22f))
                path.quadTo(px(0.15f), py(0.22f), px(0.15f), py(0.30f))
                path.close()
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(0.32f), py(0.56f), px(0.68f), py(0.56f), strokePaint)
            }

            SubActionIconKind.FAVORITE -> {
                // Crisp 5-point star outline
                val cx = px(0.50f)
                val cy = py(0.52f)
                val outer = s * 0.36f
                val inner = s * 0.16f
                for (i in 0 until 10) {
                    val angle = Math.toRadians((-90 + i * 36).toDouble())
                    val r = if (i % 2 == 0) outer else inner
                    val x = (cx + kotlin.math.cos(angle) * r).toFloat()
                    val y = (cy + kotlin.math.sin(angle) * r).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                canvas.drawPath(path, strokePaint)
            }

            SubActionIconKind.FLASH_TRANSFER -> {
                // Minimal lightning bolt outline
                path.moveTo(px(0.56f), py(0.14f))
                path.lineTo(px(0.23f), py(0.54f))
                path.lineTo(px(0.48f), py(0.54f))
                path.lineTo(px(0.42f), py(0.86f))
                path.lineTo(px(0.77f), py(0.44f))
                path.lineTo(px(0.52f), py(0.44f))
                path.close()
                canvas.drawPath(path, strokePaint)
            }

            SubActionIconKind.MOMENTS -> {
                // Concentric moments / dynamic orbit ring
                canvas.drawCircle(px(0.50f), py(0.50f), s * 0.34f, strokePaint)
                canvas.drawCircle(px(0.50f), py(0.50f), s * 0.14f, strokePaint)
                canvas.drawLine(px(0.50f), py(0.16f), px(0.50f), py(0.36f), strokePaint)
                canvas.drawLine(px(0.64f), py(0.50f), px(0.84f), py(0.50f), strokePaint)
                canvas.drawLine(px(0.26f), py(0.74f), px(0.40f), py(0.60f), strokePaint)
            }

            SubActionIconKind.ALBUM -> {
                // Rounded photo frame with sun & mountain line
                rect.set(px(0.16f), py(0.20f), px(0.84f), py(0.80f))
                canvas.drawRoundRect(rect, s * 0.12f, s * 0.12f, strokePaint)
                canvas.drawCircle(px(0.64f), py(0.38f), s * 0.065f, strokePaint)
                path.moveTo(px(0.20f), py(0.69f))
                path.lineTo(px(0.42f), py(0.48f))
                path.lineTo(px(0.60f), py(0.66f))
                path.lineTo(px(0.70f), py(0.56f))
                path.lineTo(px(0.81f), py(0.68f))
                canvas.drawPath(path, strokePaint)
            }

            SubActionIconKind.PUBLISH_VIDEO -> {
                // Rounded square with play triangle inside
                rect.set(px(0.16f), py(0.18f), px(0.84f), py(0.82f))
                canvas.drawRoundRect(rect, s * 0.16f, s * 0.16f, strokePaint)
                path.moveTo(px(0.43f), py(0.35f))
                path.lineTo(px(0.67f), py(0.50f))
                path.lineTo(px(0.43f), py(0.65f))
                path.close()
                canvas.drawPath(path, strokePaint)
            }

            SubActionIconKind.QR_SCAN -> {
                // Four scan corner brackets + horizontal laser line
                val l = px(0.18f); val r = px(0.82f)
                val t = py(0.18f); val b = py(0.82f)
                val arm = s * 0.18f
                path.moveTo(l, t + arm); path.lineTo(l, t); path.lineTo(l + arm, t)
                path.moveTo(r - arm, t); path.lineTo(r, t); path.lineTo(r, t + arm)
                path.moveTo(l, b - arm); path.lineTo(l, b); path.lineTo(l + arm, b)
                path.moveTo(r - arm, b); path.lineTo(r, b); path.lineTo(r, b - arm)
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(0.24f), py(0.50f), px(0.76f), py(0.50f), strokePaint)
            }

            SubActionIconKind.CONTACT -> {
                // Person head + shoulder arc
                canvas.drawCircle(px(0.44f), py(0.34f), s * 0.14f, strokePaint)
                rect.set(px(0.18f), py(0.56f), px(0.70f), py(0.96f))
                canvas.drawArc(rect, 195f, 150f, false, strokePaint)
                canvas.drawLine(px(0.70f), py(0.44f), px(0.88f), py(0.44f), strokePaint)
                canvas.drawLine(px(0.79f), py(0.35f), px(0.79f), py(0.53f), strokePaint)
            }

            SubActionIconKind.COPY -> {
                // Two overlapping rounded sheets
                rect.set(px(0.34f), py(0.34f), px(0.80f), py(0.82f))
                canvas.drawRoundRect(rect, s * 0.10f, s * 0.10f, strokePaint)
                path.moveTo(px(0.66f), py(0.34f))
                path.lineTo(px(0.66f), py(0.24f))
                path.quadTo(px(0.66f), py(0.18f), px(0.58f), py(0.18f))
                path.lineTo(px(0.26f), py(0.18f))
                path.quadTo(px(0.18f), py(0.18f), px(0.18f), py(0.26f))
                path.lineTo(px(0.18f), py(0.58f))
                path.quadTo(px(0.18f), py(0.66f), px(0.26f), py(0.66f))
                path.lineTo(px(0.34f), py(0.66f))
                canvas.drawPath(path, strokePaint)
            }

            SubActionIconKind.SHARE_DEFAULT -> {
                // Paper plane share outline
                path.moveTo(px(0.84f), py(0.18f))
                path.lineTo(px(0.16f), py(0.46f))
                path.lineTo(px(0.44f), py(0.56f))
                path.lineTo(px(0.54f), py(0.84f))
                path.close()
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(0.84f), py(0.18f), px(0.44f), py(0.56f), strokePaint)
            }
        }
    }
}

/**
 * Compact HyperOS-native frosted secondary share menu bubble anchored next to a hovered dock slot.
 *
 * Uses a pre-slotted non-touchable overlay window strictly ordered:
 *   Backdrop (1) < Dock (2) < SecondaryCapsule (2.5) < BackStack (3) < Front Dragged Card (4).
 */
internal class SecondaryCapsule(
    private val context: Context,
    private val windowManager: WindowManager?,
    private val isDark: Boolean,
    private val dialogFactory: () -> Dialog
) {
    private class Chip(
        val action: SubAction,
        val container: View,
        val iconView: WireframeIconView,
        val labelView: TextView,
        val rowView: View,
        val localRect: Rect
    )

    private val density = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())

    private var slotDialog: Dialog? = null
    private var slotHost: FrameLayout? = null
    private var scrollView: ScrollView? = null
    private var contentContainer: LinearLayout? = null
    private var activeBubbleShowing: Boolean = false
    private var windowAnimator: ValueAnimator? = null
    private var showGeneration: Int = 0
    private var pendingReadyCleanup: (() -> Unit)? = null

    private val chips = mutableListOf<Chip>()
    private val scratchScreenRects = ArrayList<SecondaryCapsuleLayout.RectBounds>(16)
    private val chipColorAnimators = WeakHashMap<View, ValueAnimator>()
    private val bubbleScreenBounds = Rect()
    private var activeBubbleFrame: View? = null
    private var highlightPillView: HighlightPillView? = null
    private var highlightPillAnimator: ValueAnimator? = null
    private val highlightPillRect = RectF()
    private var highlightPillVisible: Boolean = false

    private class HighlightPillView(
        context: Context,
        fillColor: Int,
        strokeColor: Int,
        strokeWidthPx: Float,
        private val cornerRadiusPx: Float
    ) : View(context) {
        private val rect = RectF()
        private val strokeRect = RectF()
        private val halfStroke = strokeWidthPx * 0.5f
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            color = strokeColor
        }

        init {
            setWillNotDraw(false)
            isClickable = false
            isFocusable = false
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(
                resolveSize(0, widthMeasureSpec),
                resolveSize(0, heightMeasureSpec)
            )
        }

        fun setPillBounds(left: Float, top: Float, right: Float, bottom: Float) {
            rect.set(left, top, right, bottom)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (rect.width() <= 0.5f || rect.height() <= 0.5f) return
            val r = cornerRadiusPx.coerceAtMost(minOf(rect.width(), rect.height()) * 0.5f)
            canvas.drawRoundRect(rect, r, r, fillPaint)
            if (Color.alpha(strokePaint.color) > 0 &&
                rect.width() > strokePaint.strokeWidth &&
                rect.height() > strokePaint.strokeWidth
            ) {
                strokeRect.set(
                    rect.left + halfStroke,
                    rect.top + halfStroke,
                    rect.right - halfStroke,
                    rect.bottom - halfStroke
                )
                val sr = (r - halfStroke).coerceAtLeast(0f)
                canvas.drawRoundRect(strokeRect, sr, sr, strokePaint)
            }
        }
    }
    private var activeTriggerBounds: SecondaryCapsuleLayout.RectBounds =
        SecondaryCapsuleLayout.RectBounds(0, 0, 0, 0)
    private var activeCapsuleOnLeft: Boolean = true
    private var highlightedChip: Chip? = null
    private var keepDefaultSelected: Boolean = false
    private var lastEdgeScrollMs: Long = 0L
    private var isScrollable: Boolean = false
    private var currentWindowX: Int = 0
    private var currentWindowY: Int = 0
    private var currentWindowW: Int = 0
    private var currentWindowH: Int = 0

    private val idleInkColor = Color.parseColor(if (isDark) "#E6FFFFFF" else "#E614171F")
    private val activeInkColor = if (isDark) Color.WHITE else OverlayDesignTokens.LIGHT_PRIMARY_INK
    private val activeFill = Color.parseColor(if (isDark) "#40FFFFFF" else "#E0FFFFFF")
    private val activeStroke = Color.parseColor(if (isDark) "#66FFFFFF" else "#B8FFFFFF")

    val isShowing: Boolean get() = activeBubbleShowing && slotDialog?.isShowing == true
    val highlighted: SubAction? get() = highlightedChip?.action

    fun highlightedChipScreenCenter(): Pair<Int, Int>? {
        val chip = highlightedChip ?: return null
        if (!activeBubbleShowing || bubbleScreenBounds.isEmpty) return null
        val scrollY = scrollView?.scrollY ?: 0
        val cx = bubbleScreenBounds.left + chip.localRect.centerX()
        val cy = bubbleScreenBounds.top + chip.localRect.centerY() - scrollY
        return cx to cy
    }

    private fun dp(v: Int): Int = (v * density).roundToInt()

    /**
     * Anchors the overlay window in SurfaceFlinger Z-order (strictly above Dock, below BackStack
     * and the dragged thumbnail) while staying 1x1 invisible offscreen.
     */
    fun prepareWindowSlot() {
        val existing = slotDialog
        if (existing != null && existing.isShowing && slotHost != null) {
            return
        }
        destroy()
        val host = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
        }
        val dlg = dialogFactory()
        dlg.setContentView(
            host,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        dlg.window?.let { win ->
            win.setTitle("HyperHaloSecondaryCapsule")
            win.setLayout(1, 1)
            win.attributes = win.attributes.apply {
                title = "HyperHaloSecondaryCapsule"
                OverlayDesignTokens.configureEdgeToEdgeWindow(this)
                width = 1
                height = 1
                gravity = Gravity.TOP or Gravity.START
                x = -1000
                y = -1000
                alpha = 0f
            }
        }
        slotDialog = dlg
        slotHost = host
        activeBubbleShowing = false
        runCatching { dlg.show() }.onFailure {
            slotDialog = null
            slotHost = null
        }
    }

    /**
     * @param triggerRect screen bounds of the hovered dock icon (for bridge hotzone & vertical alignment).
     * @param dockLeft / dockRight screen X edges of the dock card.
     * @param capsuleOnLeft true when the dock sits on the right edge, so the capsule opens left.
     */
    fun show(
        actions: List<SubAction>,
        slotCenterY: Int,
        triggerRect: SecondaryCapsuleLayout.RectBounds,
        dockLeft: Int,
        dockRight: Int,
        capsuleOnLeft: Boolean,
        defaultSelectFirst: Boolean = false,
        onRevealed: (() -> Unit)? = null
    ) {
        if (actions.isEmpty()) {
            dismiss(animate = false)
            return
        }
        if (slotDialog?.isShowing != true || slotHost == null) {
            prepareWindowSlot()
        }
        val dlg = slotDialog ?: return
        val host = slotHost ?: return

        clearPendingAnimationsAndChips()
        val gen = ++showGeneration

        val metrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, context.resources)
        val sidebarGapPx = dp(SecondaryCapsuleLayout.SIDEBAR_GAP_DP)
        val screenMarginPx = dp(SecondaryCapsuleLayout.SCREEN_MARGIN_DP)
        val leftSafePx = maxOf(screenMarginPx, metrics.leftInset)
        val rightSafePx = maxOf(screenMarginPx, metrics.rightInset)
        val topSafePx = maxOf(screenMarginPx, metrics.topInset + dp(8))
        val bottomSafePx = maxOf(screenMarginPx, metrics.bottomInset + dp(8))
        val paddingPx = dp(SecondaryCapsuleLayout.PADDING_DP)
        val cellGapPx = dp(SecondaryCapsuleLayout.GAP_DP)
        val innerRadiusPx = dp(SecondaryCapsuleLayout.INNER_RADIUS_DP).toFloat()
        val outerRadiusPx = dp(SecondaryCapsuleLayout.OUTER_RADIUS_DP).toFloat()
        val outerSafeMarginPx = if (capsuleOnLeft) leftSafePx else rightSafePx
        val availableSideSpacePx = if (capsuleOnLeft) dockLeft else (metrics.width - dockRight)
        val maxSafeHeightPx = (metrics.height - topSafePx - bottomSafePx)
            .coerceAtLeast(paddingPx * 2 + dp(SecondaryCapsuleLayout.SINGLE_BANNER_HEIGHT_DP))

        val spec = SecondaryCapsuleLayout.resolveLayoutSpec(
            actionCount = actions.size,
            availableSideSpacePx = availableSideSpacePx,
            maxSafeHeightPx = maxSafeHeightPx,
            defaultWidthPx = dp(SecondaryCapsuleLayout.DEFAULT_WIDTH_DP),
            maxWidthPx = dp(SecondaryCapsuleLayout.MAX_WIDTH_DP),
            minWidthPx = dp(SecondaryCapsuleLayout.MIN_WIDTH_DP),
            sidebarGapPx = sidebarGapPx,
            screenMarginPx = outerSafeMarginPx,
            paddingPx = paddingPx,
            cellGapPx = cellGapPx,
            singleBannerHeightPx = dp(SecondaryCapsuleLayout.SINGLE_BANNER_HEIGHT_DP),
            topBannerHeightPx = dp(SecondaryCapsuleLayout.TOP_BANNER_HEIGHT_DP),
            gridCellHeightPx = dp(SecondaryCapsuleLayout.GRID_CELL_HEIGHT_DP)
        )
        if (spec.rows.isEmpty()) return

        val (finalX, finalY) = SecondaryCapsuleLayout.computeWindowPosition(
            bubbleWidthPx = spec.widthPx,
            bubbleHeightPx = spec.windowHeightPx,
            row0HeightPx = spec.rows.first().heightPx,
            paddingPx = paddingPx,
            slotCenterY = slotCenterY,
            dockLeft = dockLeft,
            dockRight = dockRight,
            capsuleOnLeft = capsuleOnLeft,
            screenWidth = metrics.width,
            screenHeight = metrics.height,
            leftSafePx = leftSafePx,
            rightSafePx = rightSafePx,
            topSafePx = topSafePx,
            bottomSafePx = bottomSafePx,
            sidebarGapPx = sidebarGapPx
        )

        val innerList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(paddingPx, paddingPx, paddingPx, paddingPx)
        }
        val newChips = ArrayList<Chip>(actions.size)
        val iconSizePx = dp(22)

        spec.rows.forEachIndexed { rowIdx, rowSpec ->
            val rowView = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val rowLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                rowSpec.heightPx
            ).apply {
                if (rowIdx > 0) topMargin = cellGapPx
            }

            if (rowSpec.isBanner) {
                val action = actions[rowSpec.startIndex]
                val displayLabel = SecondaryCapsulePresentation.formatDisplayLabel(
                    rawLabel = action.label,
                    packageName = action.match.rule.packageName,
                    activityName = action.match.rule.activityName,
                    isBanner = true
                )
                val iconKind = SecondaryCapsulePresentation.resolveIconKind(
                    rawLabel = action.label,
                    activityName = action.match.rule.activityName,
                    actionId = action.id
                )
                val cell = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    setPadding(dp(12), 0, dp(12), 0)
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = innerRadiusPx
                    }
                }
                val iconView = WireframeIconView(context, iconKind, idleInkColor)
                val tv = TextView(context).apply {
                    text = displayLabel
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(idleInkColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                cell.addView(iconView, LinearLayout.LayoutParams(iconSizePx, iconSizePx))
                cell.addView(
                    tv,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(10)
                    }
                )
                rowView.addView(cell, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowSpec.heightPx))
                newChips += Chip(action, cell, iconView, tv, rowView, Rect())
            } else {
                for (col in 0 until rowSpec.count) {
                    val action = actions[rowSpec.startIndex + col]
                    val displayLabel = SecondaryCapsulePresentation.formatDisplayLabel(
                        rawLabel = action.label,
                        packageName = action.match.rule.packageName,
                        activityName = action.match.rule.activityName,
                        isBanner = false
                    )
                    val iconKind = SecondaryCapsulePresentation.resolveIconKind(
                        rawLabel = action.label,
                        activityName = action.match.rule.activityName,
                        actionId = action.id
                    )
                    val cell = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        setPadding(dp(4), dp(6), dp(4), dp(6))
                        background = GradientDrawable().apply {
                            setColor(Color.TRANSPARENT)
                            cornerRadius = innerRadiusPx
                        }
                    }
                    val iconView = WireframeIconView(context, iconKind, idleInkColor)
                    val tv = TextView(context).apply {
                        text = displayLabel
                        gravity = Gravity.CENTER
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setTextColor(idleInkColor)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setLineSpacing(0f, 0.96f)
                    }
                    cell.addView(iconView, LinearLayout.LayoutParams(iconSizePx, iconSizePx))
                    cell.addView(
                        tv,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = dp(5)
                        }
                    )
                    val cellLp = LinearLayout.LayoutParams(0, rowSpec.heightPx, 1f).apply {
                        if (col > 0) leftMargin = cellGapPx
                    }
                    rowView.addView(cell, cellLp)
                    newChips += Chip(action, cell, iconView, tv, rowView, Rect())
                }
            }
            innerList.addView(rowView, rowLp)
        }

        val bubbleFrame = FrameLayout(context)
        val pillView = HighlightPillView(
            context = context,
            fillColor = activeFill,
            strokeColor = activeStroke,
            strokeWidthPx = (0.75f * density).coerceAtLeast(1f),
            cornerRadiusPx = innerRadiusPx
        ).apply {
            alpha = 0f
        }
        val listLayer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            addView(pillView, FrameLayout.LayoutParams(spec.widthPx, spec.contentHeightPx, Gravity.TOP or Gravity.START))
            addView(
                innerList,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        highlightPillView = pillView
        highlightPillVisible = false
        val activeScroll: ScrollView?
        if (spec.scrollable) {
            activeScroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(
                    listLayer,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
            }
            bubbleFrame.addView(
                activeScroll,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        } else {
            activeScroll = null
            bubbleFrame.addView(
                listLayer,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }

        // Pre-measure synchronously so local chip rects are exact before frame 1.
        val exactW = View.MeasureSpec.makeMeasureSpec(spec.widthPx, View.MeasureSpec.EXACTLY)
        val exactH = View.MeasureSpec.makeMeasureSpec(spec.contentHeightPx, View.MeasureSpec.EXACTLY)
        innerList.measure(exactW, exactH)
        innerList.layout(0, 0, spec.widthPx, spec.contentHeightPx)

        newChips.forEach { chip ->
            val rp = chip.rowView
            val cv = chip.container
            chip.localRect.set(
                rp.left + cv.left,
                rp.top + cv.top,
                rp.left + cv.right,
                rp.top + cv.bottom
            )
        }

        chips += newChips
        contentContainer = innerList
        scrollView = activeScroll
        isScrollable = spec.scrollable
        bubbleScreenBounds.set(finalX, finalY, finalX + spec.widthPx, finalY + spec.windowHeightPx)
        activeTriggerBounds = triggerRect
        activeCapsuleOnLeft = capsuleOnLeft
        currentWindowX = finalX
        currentWindowY = finalY
        currentWindowW = spec.widthPx
        currentWindowH = spec.windowHeightPx
        keepDefaultSelected = defaultSelectFirst && newChips.size == 1
        if (keepDefaultSelected) {
            setHighlight(newChips[0], playHaptic = false, animateColor = false)
        }

        host.removeAllViews()
        host.layoutParams = (host.layoutParams ?: ViewGroup.LayoutParams(spec.widthPx, spec.windowHeightPx)).apply {
            width = spec.widthPx
            height = spec.windowHeightPx
        }
        host.requestLayout()
        bubbleFrame.alpha = 0f
        host.addView(bubbleFrame, FrameLayout.LayoutParams(spec.widthPx, spec.windowHeightPx))
        activeBubbleFrame = bubbleFrame

        dlg.window?.let { win ->
            // Always detach any previous PassBlur surface before resizing/reopening mid-dismiss
            // so HyperOS PassBlur never stretches or squishes across old window dimensions.
            val targetView = win.findViewById<View>(android.R.id.content) ?: win.decorView
            runCatching { HyperLightSoftGlassClient.clearSystemGlass(targetView) }
            win.setLayout(spec.widthPx, spec.windowHeightPx)
            val lp = win.attributes
            lp.width = spec.widthPx
            lp.height = spec.windowHeightPx
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = finalX
            lp.y = finalY
            lp.alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                .onFailure { win.attributes = lp }
        }
        activeBubbleShowing = true

        waitForMeasuredSizeAndMaterialReady(dlg, spec.widthPx, spec.windowHeightPx) {
            if (gen != showGeneration || !activeBubbleShowing || slotDialog !== dlg || !dlg.isShowing) {
                return@waitForMeasuredSizeAndMaterialReady
            }
            val win = dlg.window ?: return@waitForMeasuredSizeAndMaterialReady
            // Apply hardware frosted glass ONCE at final attached size BEFORE revealing alpha.
            runCatching {
                HyperMaterialHelper.applyWindowGlassBlur(
                    context = context,
                    window = win,
                    cornerRadiusPx = outerRadiusPx,
                    isDark = isDark,
                    surfaceStyle = HyperMaterialHelper.GlassSurfaceStyle.DEFAULT
                )
            }
            val contentView = win.findViewById<View>(android.R.id.content) ?: win.decorView
            contentView.invalidateOutline()
            contentView.invalidate()
            // Refresh rects from actual laid-out views in case font metrics shifted anything.
            newChips.forEach { chip ->
                val rp = chip.rowView
                val cv = chip.container
                if (cv.width > 0 && cv.height > 0) {
                    chip.localRect.set(
                        rp.left + cv.left,
                        rp.top + cv.top,
                        rp.left + cv.right,
                        rp.top + cv.bottom
                    )
                }
            }
            if (keepDefaultSelected) {
                highlightedChip?.localRect?.let { r ->
                    if (!r.isEmpty) {
                        applyHighlightPillRect(r.left.toFloat(), r.top.toFloat(), r.width().toFloat(), r.height().toFloat())
                    }
                }
            }
            onRevealed?.invoke()

            val frame = activeBubbleFrame
            if (OverlayDesignTokens.isReducedMotion()) {
                frame?.let {
                    it.animate().cancel()
                    it.alpha = 1f
                    it.scaleX = 1f
                    it.scaleY = 1f
                    it.translationX = 0f
                }
                windowAnimator?.cancel()
                windowAnimator = null
                updateWindowFrame(dlg, finalX, finalY, 1f)
            } else {
                if (frame != null) {
                    val pivotXVal = if (capsuleOnLeft) spec.widthPx.toFloat() else 0f
                    val pivotYVal = (((triggerRect.top + triggerRect.bottom) * 0.5f) - finalY)
                        .coerceIn(dp(16).toFloat(), (spec.windowHeightPx - dp(16)).coerceAtLeast(dp(16)).toFloat())
                    frame.pivotX = pivotXVal
                    frame.pivotY = pivotYVal
                    frame.animate().cancel()
                    frame.alpha = 0f
                    frame.scaleX = 0.90f
                    frame.scaleY = 0.90f
                    frame.translationX = if (capsuleOnLeft) dp(6).toFloat() else -dp(6).toFloat()
                    frame.animate()
                        .setStartDelay(0L)
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationX(0f)
                        .setDuration(OverlayDesignTokens.CAPSULE_ENTER_MS)
                        .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                        .start()
                }
                windowAnimator?.cancel()
                windowAnimator = ValueAnimator.ofFloat(HyperMaterialHelper.WARMUP_HIDDEN_ALPHA, 1f).apply {
                    duration = OverlayDesignTokens.CAPSULE_ENTER_MS
                    interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                    addUpdateListener { anim ->
                        if (gen != showGeneration || !activeBubbleShowing || slotDialog !== dlg || !dlg.isShowing) {
                            anim.cancel()
                            return@addUpdateListener
                        }
                        updateWindowFrame(dlg, finalX, finalY, anim.animatedValue as Float)
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationCancel(animation: Animator) {
                            if (windowAnimator === animation) windowAnimator = null
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (windowAnimator === animation) windowAnimator = null
                        }
                    })
                    start()
                }
            }
        }
    }

    private fun waitForMeasuredSizeAndMaterialReady(
        dlg: Dialog,
        expectedW: Int,
        expectedH: Int,
        onReady: () -> Unit
    ) {
        val win = dlg.window ?: return
        val targetView = win.findViewById<View>(android.R.id.content) ?: win.decorView
        val dlgRef = WeakReference(dlg)
        var fired = false
        var checks = 0
        var layoutListener: View.OnLayoutChangeListener? = null
        var watchdog: Runnable? = null

        fun cleanup() {
            layoutListener?.let { targetView.removeOnLayoutChangeListener(it) }
            layoutListener = null
            watchdog?.let { mainHandler.removeCallbacks(it) }
            watchdog = null
            pendingReadyCleanup = null
        }

        fun fireOnce() {
            if (fired) return
            fired = true
            cleanup()
            targetView.invalidateOutline()
            targetView.invalidate()
            targetView.postOnAnimation {
                val d = dlgRef.get()
                if (d != null && d.isShowing && win.decorView.isAttachedToWindow) {
                    onReady()
                }
            }
        }

        pendingReadyCleanup = ::cleanup
        if (targetView.isAttachedToWindow && targetView.width == expectedW && targetView.height == expectedH) {
            fireOnce()
            return
        }

        layoutListener = View.OnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            if (v.isAttachedToWindow && (right - left) == expectedW && (bottom - top) == expectedH) {
                fireOnce()
            }
        }
        targetView.addOnLayoutChangeListener(layoutListener)
        watchdog = object : Runnable {
            override fun run() {
                if (fired) return
                val d = dlgRef.get()
                if (d == null || !d.isShowing) {
                    cleanup()
                    return
                }
                checks++
                if (targetView.isAttachedToWindow && targetView.width > 0 && targetView.height > 0 && checks >= 2) {
                    fireOnce()
                    return
                }
                if (checks >= 8) {
                    fireOnce()
                    return
                }
                mainHandler.postDelayed(this, 16L)
            }
        }
        mainHandler.postDelayed(watchdog!!, 16L)
    }

    /**
     * Classifies pointer position against the continuous union hotzone (bubble + bridge + trigger)
     * and highlights the nearest item when inside the bubble.
     */
    fun updatePointer(rawX: Float, rawY: Float): SecondaryCapsuleLayout.PointerZone {
        if (!isShowing) return SecondaryCapsuleLayout.PointerZone.OUTSIDE

        val bubbleRect = SecondaryCapsuleLayout.RectBounds(
            bubbleScreenBounds.left,
            bubbleScreenBounds.top,
            bubbleScreenBounds.right,
            bubbleScreenBounds.bottom
        )
        val zone = SecondaryCapsuleLayout.classifyPointer(
            rawX = rawX,
            rawY = rawY,
            bubbleRect = bubbleRect,
            triggerRect = activeTriggerBounds,
            capsuleOnLeft = activeCapsuleOnLeft,
            bubblePadPx = dp(14),
            triggerPadPx = dp(12)
        )

        if (zone != SecondaryCapsuleLayout.PointerZone.INSIDE_BUBBLE) {
            if (!keepDefaultSelected) {
                setHighlight(null)
            } else {
                setHighlight(chips.firstOrNull(), playHaptic = false)
            }
            return zone
        }

        if (isScrollable) {
            scrollView?.let { sv ->
                val edgeBand = dp(24)
                val nowMs = SystemClock.uptimeMillis()
                val dtMs = if (lastEdgeScrollMs > 0L) (nowMs - lastEdgeScrollMs).coerceIn(4L, 32L) else 12L
                val step = ((260f * density) * (dtMs / 1000f)).roundToInt().coerceAtLeast(1)
                if (rawY < bubbleScreenBounds.top + edgeBand && sv.canScrollVertically(-1)) {
                    lastEdgeScrollMs = nowMs
                    sv.scrollBy(0, -step)
                } else if (rawY > bubbleScreenBounds.bottom - edgeBand && sv.canScrollVertically(1)) {
                    lastEdgeScrollMs = nowMs
                    sv.scrollBy(0, step)
                } else {
                    lastEdgeScrollMs = 0L
                }
            }
        }

        val scrollY = scrollView?.scrollY ?: 0
        scratchScreenRects.clear()
        for (i in chips.indices) {
            val c = chips[i]
            scratchScreenRects.add(
                SecondaryCapsuleLayout.RectBounds(
                    bubbleScreenBounds.left + c.localRect.left,
                    bubbleScreenBounds.top + c.localRect.top - scrollY,
                    bubbleScreenBounds.left + c.localRect.right,
                    bubbleScreenBounds.top + c.localRect.bottom - scrollY
                )
            )
        }
        val nearestIdx = SecondaryCapsuleLayout.findNearestChipIndex(rawX, rawY, scratchScreenRects)
        setHighlight(chips.getOrNull(nearestIdx))
        return SecondaryCapsuleLayout.PointerZone.INSIDE_BUBBLE
    }

    private fun animateChipColors(chip: Chip, targetColor: Int, animate: Boolean) {
        chipColorAnimators.remove(chip.container)?.cancel()
        if (!animate || OverlayDesignTokens.isReducedMotion() || chip.labelView.currentTextColor == targetColor) {
            chip.labelView.setTextColor(targetColor)
            chip.iconView.tintColor = targetColor
            return
        }
        val anim = ValueAnimator.ofArgb(chip.labelView.currentTextColor, targetColor).apply {
            duration = OverlayDesignTokens.HOVER_MS
            interpolator = OverlayDesignTokens.effectsHoverInterpolator()
            addUpdateListener { a ->
                val c = a.animatedValue as Int
                chip.labelView.setTextColor(c)
                chip.iconView.tintColor = c
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    if (chipColorAnimators[chip.container] === animation) {
                        chipColorAnimators.remove(chip.container)
                    }
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (chipColorAnimators[chip.container] === animation) {
                        chipColorAnimators.remove(chip.container)
                    }
                }
            })
            start()
        }
        chipColorAnimators[chip.container] = anim
    }

    private fun applyHighlightPillRect(left: Float, top: Float, width: Float, height: Float) {
        val pill = highlightPillView ?: return
        pill.setPillBounds(left, top, left + width, top + height)
        highlightPillRect.set(left, top, left + width, top + height)
    }

    private fun animateHighlightPillTo(target: Rect?, animate: Boolean) {
        val pill = highlightPillView ?: return
        highlightPillAnimator?.cancel()
        highlightPillAnimator = null
        pill.animate().cancel()
        val reducedMotion = OverlayDesignTokens.isReducedMotion()
        if (target == null || target.isEmpty) {
            if (highlightPillVisible) {
                highlightPillVisible = false
                if (animate && !reducedMotion) {
                    pill.pivotX = highlightPillRect.centerX()
                    pill.pivotY = highlightPillRect.centerY()
                    pill.animate()
                        .alpha(0f)
                        .scaleX(0.92f)
                        .scaleY(0.92f)
                        .setDuration(OverlayDesignTokens.CAPSULE_EXIT_MS)
                        .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                        .start()
                } else {
                    pill.alpha = 0f
                }
            }
            return
        }
        val dstL = target.left.toFloat()
        val dstT = target.top.toFloat()
        val dstW = target.width().toFloat().coerceAtLeast(1f)
        val dstH = target.height().toFloat().coerceAtLeast(1f)
        if (!highlightPillVisible || !animate || reducedMotion) {
            highlightPillVisible = true
            applyHighlightPillRect(dstL, dstT, dstW, dstH)
            if (animate && !reducedMotion) {
                pill.pivotX = dstL + dstW * 0.5f
                pill.pivotY = dstT + dstH * 0.5f
                pill.alpha = 0f
                pill.scaleX = 0.92f
                pill.scaleY = 0.92f
                pill.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(OverlayDesignTokens.CAPSULE_ENTER_MS)
                    .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                    .start()
            } else {
                pill.alpha = 1f
                pill.scaleX = 1f
                pill.scaleY = 1f
            }
            return
        }
        val startL = highlightPillRect.left
        val startT = highlightPillRect.top
        val startW = highlightPillRect.width().coerceAtLeast(1f)
        val startH = highlightPillRect.height().coerceAtLeast(1f)
        pill.alpha = 1f
        pill.scaleX = 1f
        pill.scaleY = 1f
        highlightPillAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OverlayDesignTokens.CAPSULE_ENTER_MS
            interpolator = OverlayDesignTokens.spatialSnappySpring()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                applyHighlightPillRect(
                    startL + (dstL - startL) * f,
                    startT + (dstT - startT) * f,
                    startW + (dstW - startW) * f,
                    startH + (dstH - startH) * f
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    if (highlightPillAnimator === animation) highlightPillAnimator = null
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (highlightPillAnimator === animation) highlightPillAnimator = null
                }
            })
            start()
        }
    }

    private fun setHighlight(
        chip: Chip?,
        playHaptic: Boolean = true,
        animateColor: Boolean = true
    ) {
        if (chip === highlightedChip) return
        val reducedMotion = OverlayDesignTokens.isReducedMotion()
        val hoverInterp = OverlayDesignTokens.spatialSnappySpring()
        highlightedChip?.let { prev ->
            animateChipColors(prev, idleInkColor, animateColor)
            prev.container.animate().cancel()
            prev.iconView.animate().cancel()
            if (reducedMotion) {
                prev.container.scaleX = 1f
                prev.container.scaleY = 1f
                prev.iconView.scaleX = 1f
                prev.iconView.scaleY = 1f
            } else {
                prev.container.animate()
                    .setStartDelay(0L)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(OverlayDesignTokens.HOVER_MS)
                    .setInterpolator(hoverInterp)
                    .start()
                prev.iconView.animate()
                    .setStartDelay(0L)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(OverlayDesignTokens.HOVER_MS)
                    .setInterpolator(hoverInterp)
                    .start()
            }
        }
        highlightedChip = chip
        animateHighlightPillTo(chip?.localRect, animate = animateColor)
        chip?.let { cur ->
            animateChipColors(cur, activeInkColor, animateColor)
            cur.container.animate().cancel()
            cur.iconView.animate().cancel()
            if (reducedMotion) {
                cur.container.scaleX = 1f
                cur.container.scaleY = 1f
                cur.iconView.scaleX = 1f
                cur.iconView.scaleY = 1f
            } else {
                cur.container.animate()
                    .setStartDelay(0L)
                    .scaleX(1.035f)
                    .scaleY(1.035f)
                    .setDuration(OverlayDesignTokens.HOVER_MS)
                    .setInterpolator(hoverInterp)
                    .start()
                cur.iconView.animate()
                    .setStartDelay(0L)
                    .scaleX(1.06f)
                    .scaleY(1.06f)
                    .setDuration(OverlayDesignTokens.HOVER_MS)
                    .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                    .start()
            }
            if (playHaptic) {
                OverlayDesignTokens.performHaptic(cur.container, OverlayDesignTokens.HapticTier.TICK)
            }
        }
    }

    /**
     * Hides the bubble back to its offscreen 1x1 standby window while preserving Z-order slot.
     */
    fun dismiss(animate: Boolean = false) {
        if (!activeBubbleShowing && windowAnimator == null) return
        val gen = ++showGeneration
        pendingReadyCleanup?.invoke()
        highlightedChip = null
        keepDefaultSelected = false
        chips.forEach {
            chipColorAnimators.remove(it.container)?.cancel()
            runCatching {
                it.container.animate().cancel()
                it.iconView.animate().cancel()
            }
        }
        chips.clear()
        highlightPillAnimator?.cancel()
        highlightPillAnimator = null
        highlightPillView?.animate()?.cancel()
        highlightPillVisible = false
        lastEdgeScrollMs = 0L
        windowAnimator?.cancel()
        windowAnimator = null
        activeBubbleShowing = false

        val dlg = slotDialog ?: return
        val frame = activeBubbleFrame
        if (!animate || OverlayDesignTokens.isReducedMotion() || !dlg.isShowing || frame == null) {
            parkStandbyOffscreen(dlg)
            return
        }

        val slideEndX = if (activeCapsuleOnLeft) dp(6).toFloat() else -dp(6).toFloat()
        val startWinAlpha = dlg.window?.attributes?.alpha ?: 1f
        val endX = currentWindowX
        val endY = currentWindowY
        frame.animate().cancel()
        frame.animate()
            .alpha(0f)
            .scaleX(0.90f)
            .scaleY(0.90f)
            .translationX(slideEndX)
            .setDuration(OverlayDesignTokens.CAPSULE_EXIT_MS)
            .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
            .start()
        windowAnimator = ValueAnimator.ofFloat(startWinAlpha, 0f).apply {
            duration = OverlayDesignTokens.CAPSULE_EXIT_MS
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
            addUpdateListener { anim ->
                if (gen == showGeneration && slotDialog === dlg && dlg.isShowing) {
                    updateWindowFrame(dlg, endX, endY, anim.animatedValue as Float)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                    if (windowAnimator === animation) windowAnimator = null
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (windowAnimator === animation) windowAnimator = null
                    if (!cancelled && gen == showGeneration && slotDialog === dlg) {
                        parkStandbyOffscreen(dlg)
                    }
                }
            })
            start()
        }
    }

    fun destroy() {
        showGeneration++
        clearPendingAnimationsAndChips()
        activeBubbleShowing = false
        val dlg = slotDialog
        slotDialog = null
        slotHost = null
        if (dlg != null) {
            dlg.window?.let { win ->
                val targetView = win.findViewById<View>(android.R.id.content) ?: win.decorView
                runCatching { HyperLightSoftGlassClient.clearSystemGlass(targetView) }
            }
            runCatching { dlg.dismiss() }
        }
    }

    private fun clearPendingAnimationsAndChips() {
        pendingReadyCleanup?.invoke()
        highlightedChip = null
        keepDefaultSelected = false
        chips.forEach {
            chipColorAnimators.remove(it.container)?.cancel()
            runCatching {
                it.container.animate().cancel()
                it.iconView.animate().cancel()
            }
        }
        chips.clear()
        lastEdgeScrollMs = 0L
        windowAnimator?.cancel()
        windowAnimator = null
        highlightPillAnimator?.cancel()
        highlightPillAnimator = null
        highlightPillView?.animate()?.cancel()
        highlightPillView = null
        highlightPillVisible = false
        activeBubbleFrame?.animate()?.cancel()
        activeBubbleFrame = null
        contentContainer = null
        scrollView = null
        isScrollable = false
    }

    private fun parkStandbyOffscreen(dlg: Dialog) {
        activeBubbleFrame?.animate()?.cancel()
        activeBubbleFrame = null
        contentContainer = null
        scrollView = null
        isScrollable = false
        slotHost?.removeAllViews()
        val win = dlg.window ?: return
        val targetView = win.findViewById<View>(android.R.id.content) ?: win.decorView
        runCatching { HyperLightSoftGlassClient.clearSystemGlass(targetView) }
        if (!dlg.isShowing || !win.decorView.isAttachedToWindow) return
        val lp = win.attributes
        lp.width = 1
        lp.height = 1
        lp.x = -1000
        lp.y = -1000
        lp.alpha = 0f
        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
    }

    private fun updateWindowFrame(dlg: Dialog, x: Int, y: Int, alpha: Float) {
        val win = dlg.window ?: return
        if (!dlg.isShowing || !win.decorView.isAttachedToWindow) return
        val lp = win.attributes
        lp.x = x
        lp.y = y
        lp.alpha = alpha.coerceIn(0f, 1f)
        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
    }
}
