package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.hyperhalo.core.PortalBridgeProvider
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Xiaomi HyperOS Super-XiaoAi inspired frozen screen capture & circle-to-card canvas.
 *
 * Visual & motion choreography:
 * 1. Confirmation: Zero-blink full-screen freeze -> real GPU water-ripple refraction wave +
 *    full-screen Super-XiaoAi iridescent bezel aura -> smooth float-back into a rounded
 *    floating screen card over a deep obsidian-aurora backdrop with frosted glass bottom pills.
 * 2. Circling (`IDLE` -> `DRAWING`): 120Hz tapered pastel-iridescent comet ribbon trail with
 *    organic liquid morph into the snapped element box (`ScreenRegionSnapper`).
 * 3. Adjusting (`ADJUSTING`): Dimmed cool scrim outside, 100% crisp unobstructed interior,
 *    outward-only multi-color optical aura, sleek white corner L-brackets.
 *    - Corner / edge drag: smooth clamped resize.
 *    - Center drag: smoothly translates the entire selection box within the floating card.
 *    - Center long-press (340ms): organic press-charge anticipation -> lifts cropped card
 *      directly under the user's finger for continuous 1-finger drag or calm inspection.
 */
internal class ScreenRegionCaptureController(
    private val appContext: Context,
    private val windowManager: WindowManager?,
    private val imagePath: String,
    private val onRegionCropped: (
        croppedPath: String,
        contentRect: Rect,
        liveDrag: Boolean,
        touchX: Float,
        touchY: Float
    ) -> Unit,
    private val onDismissed: () -> Unit,
    private val ambientEdgeHalo: Boolean = true,
    private val onRegionOcr: ((croppedPath: String, contentRect: Rect) -> Unit)? = null
) {

    internal data class IntBounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    )

    internal data class FloatRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
    }

    internal enum class SelectionHandle {
        TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT,
        LEFT, TOP, RIGHT, BOTTOM,
        CENTER, OUTSIDE
    }

    private enum class CanvasState {
        IDLE,
        DRAWING,
        ADJUSTING
    }

    companion object {
        private const val MIN_STROKE_TRAVEL_DP = 14f
        private const val MIN_SELECTION_DP = 44f
        private const val HANDLE_SLOP_DP = 24f
        private const val CENTER_MOVE_SLOP_DP = 8.5f
        private const val OUTSIDE_REDRAW_SLOP_DP = 12f
        private const val MAX_STROKE_POINTS = 512
        private const val SELECTION_CORNER_DP = 18f
        private const val FLOATING_CARD_CORNER_DP = 28f
        private const val HOLD_VISUAL_DELAY_MS = 85L
        private const val LONG_PRESS_LIFT_MS = 340L

        internal fun computeCropBounds(
            selLeft: Float,
            selTop: Float,
            selRight: Float,
            selBottom: Float,
            viewWidth: Int,
            viewHeight: Int,
            bitmapWidth: Int,
            bitmapHeight: Int,
            minCropPx: Int = 16
        ): IntBounds? {
            if (viewWidth <= 0 || viewHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) {
                return null
            }
            val nLeft = min(selLeft, selRight)
            val nRight = max(selLeft, selRight)
            val nTop = min(selTop, selBottom)
            val nBottom = max(selTop, selBottom)

            val scaleX = bitmapWidth.toFloat() / viewWidth.toFloat()
            val scaleY = bitmapHeight.toFloat() / viewHeight.toFloat()

            val left = (nLeft * scaleX).roundToInt().coerceIn(0, bitmapWidth)
            val top = (nTop * scaleY).roundToInt().coerceIn(0, bitmapHeight)
            val right = (nRight * scaleX).roundToInt().coerceIn(0, bitmapWidth)
            val bottom = (nBottom * scaleY).roundToInt().coerceIn(0, bitmapHeight)

            if (right - left < minCropPx || bottom - top < minCropPx) {
                return null
            }
            return IntBounds(left, top, right, bottom)
        }

        internal fun computeCropRect(
            selection: RectF,
            viewWidth: Int,
            viewHeight: Int,
            bitmapWidth: Int,
            bitmapHeight: Int,
            minCropPx: Int = 16
        ): Rect? {
            val bounds = computeCropBounds(
                selLeft = selection.left,
                selTop = selection.top,
                selRight = selection.right,
                selBottom = selection.bottom,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                bitmapWidth = bitmapWidth,
                bitmapHeight = bitmapHeight,
                minCropPx = minCropPx
            ) ?: return null
            return Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
        }

        /**
         * Computes the floating Xiaomi HyperOS screen-card rectangle inside the full-screen canvas,
         * preserving exact bitmap aspect ratio while leaving dark ambient margins and bottom bar room.
         */
        internal fun computeCanvasRect(
            viewW: Int,
            viewH: Int,
            topInset: Int,
            bottomInset: Int,
            bitmapW: Int,
            bitmapH: Int,
            density: Float
        ): FloatRect {
            if (viewW <= 0 || viewH <= 0) return FloatRect(0f, 0f, 0f, 0f)
            val d = density.coerceAtLeast(1f)
            val aspect = if (bitmapW > 0 && bitmapH > 0) {
                bitmapW.toFloat() / bitmapH.toFloat()
            } else {
                viewW.toFloat() / viewH.toFloat()
            }
            val sideMargin = max(18f * d, viewW * 0.068f)
            val topMargin = max(topInset.toFloat() + 12f * d, 42f * d)
            val bottomReserve = bottomInset.toFloat() + 94f * d
            val availW = (viewW - sideMargin * 2f).coerceAtLeast(viewW * 0.55f)
            val availH = (viewH - topMargin - bottomReserve).coerceAtLeast(viewH * 0.45f)

            val fitW: Float
            val fitH: Float
            if (availW / availH > aspect) {
                fitH = availH
                fitW = fitH * aspect
            } else {
                fitW = availW
                fitH = fitW / aspect
            }
            val left = (viewW - fitW) * 0.5f
            val top = topMargin + (availH - fitH) * 0.44f
            return FloatRect(left, top, left + fitW, top + fitH)
        }

        internal fun mapCanvasToFullScreenPoint(
            x: Float,
            y: Float,
            canvasRect: FloatRect,
            viewW: Int,
            viewH: Int
        ): Pair<Float, Float> {
            val cw = canvasRect.width.coerceAtLeast(1f)
            val ch = canvasRect.height.coerceAtLeast(1f)
            val nx = ((x - canvasRect.left) / cw).coerceIn(0f, 1f)
            val ny = ((y - canvasRect.top) / ch).coerceIn(0f, 1f)
            return (nx * viewW) to (ny * viewH)
        }

        internal fun mapFullScreenToCanvasRect(
            fsLeft: Float,
            fsTop: Float,
            fsRight: Float,
            fsBottom: Float,
            canvasRect: FloatRect,
            viewW: Int,
            viewH: Int
        ): FloatRect {
            val vw = viewW.coerceAtLeast(1).toFloat()
            val vh = viewH.coerceAtLeast(1).toFloat()
            val cw = canvasRect.width
            val ch = canvasRect.height
            return FloatRect(
                left = canvasRect.left + (fsLeft / vw).coerceIn(0f, 1f) * cw,
                top = canvasRect.top + (fsTop / vh).coerceIn(0f, 1f) * ch,
                right = canvasRect.left + (fsRight / vw).coerceIn(0f, 1f) * cw,
                bottom = canvasRect.top + (fsBottom / vh).coerceIn(0f, 1f) * ch
            )
        }

        internal fun computeCropBoundsFromCanvas(
            selLeft: Float,
            selTop: Float,
            selRight: Float,
            selBottom: Float,
            canvasRect: FloatRect,
            bitmapWidth: Int,
            bitmapHeight: Int,
            minCropPx: Int = 16
        ): IntBounds? {
            val cw = canvasRect.width
            val ch = canvasRect.height
            if (cw <= 1f || ch <= 1f || bitmapWidth <= 0 || bitmapHeight <= 0) return null
            val nLeft = min(selLeft, selRight)
            val nRight = max(selLeft, selRight)
            val nTop = min(selTop, selBottom)
            val nBottom = max(selTop, selBottom)

            val uLeft = ((nLeft - canvasRect.left) / cw).coerceIn(0f, 1f)
            val uTop = ((nTop - canvasRect.top) / ch).coerceIn(0f, 1f)
            val uRight = ((nRight - canvasRect.left) / cw).coerceIn(0f, 1f)
            val uBottom = ((nBottom - canvasRect.top) / ch).coerceIn(0f, 1f)

            val left = (uLeft * bitmapWidth).roundToInt().coerceIn(0, bitmapWidth)
            val top = (uTop * bitmapHeight).roundToInt().coerceIn(0, bitmapHeight)
            val right = (uRight * bitmapWidth).roundToInt().coerceIn(0, bitmapWidth)
            val bottom = (uBottom * bitmapHeight).roundToInt().coerceIn(0, bitmapHeight)

            if (right - left < minCropPx || bottom - top < minCropPx) return null
            return IntBounds(left, top, right, bottom)
        }

        /**
         * Translates a selection rectangle by `(dx, dy)` while preserving its exact dimensions
         * and clamping smoothly inside `[boundsLeft..boundsRight, boundsTop..boundsBottom]`.
         */
        internal fun translateSelectionClamped(
            selLeft: Float,
            selTop: Float,
            selRight: Float,
            selBottom: Float,
            dx: Float,
            dy: Float,
            boundsLeft: Float,
            boundsTop: Float,
            boundsRight: Float,
            boundsBottom: Float
        ): FloatRect {
            val maxW = (boundsRight - boundsLeft).coerceAtLeast(0f)
            val maxH = (boundsBottom - boundsTop).coerceAtLeast(0f)
            val w = (max(selLeft, selRight) - min(selLeft, selRight)).coerceIn(0f, maxW)
            val h = (max(selTop, selBottom) - min(selTop, selBottom)).coerceIn(0f, maxH)
            val minL = min(selLeft, selRight)
            val minT = min(selTop, selBottom)
            val newLeft = (minL + dx).coerceIn(boundsLeft, (boundsRight - w).coerceAtLeast(boundsLeft))
            val newTop = (minT + dy).coerceIn(boundsTop, (boundsBottom - h).coerceAtLeast(boundsTop))
            return FloatRect(newLeft, newTop, newLeft + w, newTop + h)
        }

        internal fun hitTestSelectionHandle(
            x: Float,
            y: Float,
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            slopPx: Float
        ): SelectionHandle {
            val s = slopPx.coerceAtLeast(1f)
            // Priority 1: 4 corners
            if (hypot(x - left, y - top) <= s) return SelectionHandle.TOP_LEFT
            if (hypot(x - right, y - top) <= s) return SelectionHandle.TOP_RIGHT
            if (hypot(x - left, y - bottom) <= s) return SelectionHandle.BOTTOM_LEFT
            if (hypot(x - right, y - bottom) <= s) return SelectionHandle.BOTTOM_RIGHT
            // Priority 2: 4 edges
            val inY = y >= top - s && y <= bottom + s
            val inX = x >= left - s && x <= right + s
            if (inY && abs(x - left) <= s) return SelectionHandle.LEFT
            if (inY && abs(x - right) <= s) return SelectionHandle.RIGHT
            if (inX && abs(y - top) <= s) return SelectionHandle.TOP
            if (inX && abs(y - bottom) <= s) return SelectionHandle.BOTTOM
            // Priority 3: inside rect
            if (x in left..right && y in top..bottom) return SelectionHandle.CENTER
            return SelectionHandle.OUTSIDE
        }

        /**
         * Builds a smooth tapered closed ribbon polygon (left edge forward, rounded head arc,
         * right edge backward) as a Pair of `(xs, ys)` arrays for single-pass GPU `drawPath` fill.
         */
        internal fun buildSmoothRibbonPolygon(
            points: List<Pair<Float, Float>>,
            tailHalfW: Float,
            headHalfW: Float,
            stepPx: Float = 6f
        ): Pair<FloatArray, FloatArray>? {
            if (points.size < 2) return null
            val safeStep = stepPx.coerceAtLeast(1f)
            val spineX = ArrayList<Float>(points.size * 2)
            val spineY = ArrayList<Float>(points.size * 2)

            // Quadratic Bezier midpoint subdivision for silky smooth curvature.
            spineX.add(points[0].first)
            spineY.add(points[0].second)
            for (i in 1 until points.size - 1) {
                val p0x = if (i == 1) points[0].first else (points[i - 1].first + points[i].first) * 0.5f
                val p0y = if (i == 1) points[0].second else (points[i - 1].second + points[i].second) * 0.5f
                val cx = points[i].first
                val cy = points[i].second
                val p2x = (points[i].first + points[i + 1].first) * 0.5f
                val p2y = (points[i].second + points[i + 1].second) * 0.5f
                val approxLen = hypot(cx - p0x, cy - p0y) + hypot(p2x - cx, p2y - cy)
                val segs = (approxLen / safeStep).roundToInt().coerceIn(2, 10)
                for (k in 1..segs) {
                    val t = k.toFloat() / segs.toFloat()
                    val omt = 1f - t
                    val sx = omt * omt * p0x + 2f * omt * t * cx + t * t * p2x
                    val sy = omt * omt * p0y + 2f * omt * t * cy + t * t * p2y
                    spineX.add(sx)
                    spineY.add(sy)
                }
            }
            val last = points[points.size - 1]
            spineX.add(last.first)
            spineY.add(last.second)

            val n = spineX.size
            if (n < 2) return null
            val leftX = FloatArray(n)
            val leftY = FloatArray(n)
            val rightX = FloatArray(n)
            val rightY = FloatArray(n)
            var lastNx = 0f
            var lastNy = -1f
            var headTx = 1f
            var headTy = 0f
            val denom = (n - 1).toFloat()

            for (i in 0 until n) {
                val prev = (i - 1).coerceAtLeast(0)
                val next = (i + 1).coerceAtMost(n - 1)
                val dx = spineX[next] - spineX[prev]
                val dy = spineY[next] - spineY[prev]
                val len = hypot(dx, dy)
                val nx: Float
                val ny: Float
                if (len > 0.001f) {
                    val tx = dx / len
                    val ty = dy / len
                    nx = -ty
                    ny = tx
                    lastNx = nx
                    lastNy = ny
                    if (i == n - 1) {
                        headTx = tx
                        headTy = ty
                    }
                } else {
                    nx = lastNx
                    ny = lastNy
                }
                val t = i / denom
                // Organic eased teardrop taper (fuller lush brush body like Super-XiaoAi trail)
                val eased = t.toDouble().pow(0.68).toFloat()
                val halfW = (tailHalfW + (headHalfW - tailHalfW) * eased).coerceAtLeast(0.5f)
                leftX[i] = spineX[i] + nx * halfW
                leftY[i] = spineY[i] + ny * halfW
                rightX[i] = spineX[i] - nx * halfW
                rightY[i] = spineY[i] - ny * halfW
            }

            val capSteps = 6
            val totalVerts = n + capSteps + n
            val outX = FloatArray(totalVerts)
            val outY = FloatArray(totalVerts)
            var idx = 0
            for (i in 0 until n) {
                outX[idx] = leftX[i]
                outY[idx] = leftY[i]
                idx++
            }
            // Rounded teardrop fingertip head arc from +normal through +tangent to -normal.
            val hx = spineX[n - 1]
            val hy = spineY[n - 1]
            val hr = headHalfW.coerceAtLeast(0.5f)
            val baseAngle = Math.atan2(lastNy.toDouble(), lastNx.toDouble())
            val headCross = lastNx * headTy - lastNy * headTx
            val dir = if (headCross >= 0f) 1.0 else -1.0
            for (k in 1..capSteps) {
                val frac = k.toDouble() / (capSteps + 1).toDouble()
                val ang = baseAngle + dir * Math.PI * frac
                outX[idx] = (hx + cos(ang) * hr).toFloat()
                outY[idx] = (hy + sin(ang) * hr).toFloat()
                idx++
            }
            for (i in n - 1 downTo 0) {
                outX[idx] = rightX[i]
                outY[idx] = rightY[i]
                idx++
            }
            return outX to outY
        }
    }

    private val density = appContext.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private var dialog: Dialog? = null
    private var rootLayout: FrameLayout? = null
    private var sourceBitmap: Bitmap? = null
    private var cropView: HaloCropOverlayView? = null
    private var bottomBarContainer: FrameLayout? = null
    private var hintLabel: TextView? = null
    private var ocrPillButton: View? = null
    private var primaryPillButton: View? = null
    private var primaryPillText: TextView? = null
    private var primaryPillBg: FrostedDarkGlassDrawable? = null
    private var backInvokedCallback: Any? = null
    private var dismissing: Boolean = false

    val isShowing: Boolean
        get() = dialog?.isShowing == true

    private fun dpF(v: Float): Float = v * density
    private fun dp(v: Int): Int = (v * density).roundToInt()

    private fun resolveCornerRadiusPx(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val r = runCatching {
                windowManager?.currentWindowMetrics?.windowInsets
                    ?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                    ?.radius?.toFloat()
            }.getOrNull()
            if (r != null && r > 0f) return r
        }
        return dpF(38f)
    }

    private fun triggerStrongHaptic(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                    ?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib != null && vib.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
                } else {
                    vib.vibrate(VibrationEffect.createOneShot(22L, VibrationEffect.DEFAULT_AMPLITUDE))
                }
            }
        }
    }

    fun show(): Boolean {
        if (isShowing) return true
        dismissing = false
        val file = File(imagePath)
        if (!file.isFile || file.length() <= 0L) return false
        val bmp = runCatching { BitmapFactory.decodeFile(imagePath) }.getOrNull() ?: return false
        sourceBitmap = bmp

        val safeMetrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val physicalCornerPx = resolveCornerRadiusPx()

        val root = FrameLayout(appContext).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            alpha = 1f
        }
        rootLayout = root

        val view = HaloCropOverlayView(
            context = appContext,
            bitmap = bmp,
            topInsetPx = safeMetrics.topInset,
            bottomInsetPx = safeMetrics.bottomInset,
            physicalCornerPx = physicalCornerPx,
            showAmbientEdgeBezel = ambientEdgeHalo
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        cropView = view
        root.addView(view)

        val controls = buildBottomControls(safeMetrics.bottomInset)
        bottomBarContainer = controls
        root.addView(controls)

        // Focusable so Back key and gesture Back cancel cleanly with smooth reverse-zoom exit.
        val dlg = object : Dialog(appContext, android.R.style.Theme_Translucent_NoTitleBar) {
            @Deprecated("Deprecated in Java")
            override fun onBackPressed() {
                dismissAnimated(notifyDismissed = true)
            }
        }.apply {
            setCancelable(false)
            setCanceledOnTouchOutside(false)
            setContentView(root)
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismissAnimated(notifyDismissed = true)
                    true
                } else {
                    false
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback {
                dismissAnimated(notifyDismissed = true)
            }
            backInvokedCallback = cb
            runCatching {
                dlg.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb
                )
            }
        }
        dlg.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            win.addFlags(
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            )
            win.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            win.attributes = win.attributes.apply {
                title = "HyperHaloRegionCrop"
                OverlayDesignTokens.configureEdgeToEdgeWindow(this)
                width = WindowManager.LayoutParams.MATCH_PARENT
                height = WindowManager.LayoutParams.MATCH_PARENT
            }
        }

        val shown = runCatching {
            dlg.show()
            true
        }.getOrDefault(false)
        if (!shown) {
            cropView = null
            bottomBarContainer = null
            hintLabel = null
            ocrPillButton = null
            primaryPillButton = null
            primaryPillText = null
            primaryPillBg = null
            rootLayout = null
            if (!bmp.isRecycled) bmp.recycle()
            sourceBitmap = null
            return false
        }
        dialog = dlg
        view.post {
            triggerStrongHaptic(view)
            view.startEntranceChoreography()
        }
        return true
    }

    private fun buildBottomControls(bottomInsetPx: Int): FrameLayout {
        val barBottomPad = bottomInsetPx + dp(18)
        val container = FrameLayout(appContext).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            setPadding(dp(24), dp(4), dp(24), barBottomPad)
            alpha = 0f
            translationY = dpF(20f)
            clipChildren = false
            clipToPadding = false
        }

        val verticalStack = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            clipChildren = false
            clipToPadding = false
        }

        // Whisper gesture hint above the bottom controls
        val hint = TextView(appContext).apply {
            text = "圈选或涂画屏幕内容"
            setTextColor(0xB8FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setShadowLayer(dpF(4f), 0f, dpF(1f), 0x66000000)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
        }
        hintLabel = hint
        verticalStack.addView(hint)

        val actionRow = FrameLayout(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            )
            clipChildren = false
            clipToPadding = false
        }

        // Bottom-left Xiaomi frosted circular close button (Screenshot 2 & 3)
        val closeSize = dp(48)
        val closeBtn = FrameLayout(appContext).apply {
            layoutParams = FrameLayout.LayoutParams(closeSize, closeSize, Gravity.START or Gravity.CENTER_VERTICAL)
            background = FrostedDarkGlassDrawable(
                cornerRadiusPx = closeSize * 0.5f,
                density = density,
                iridescentAccent = false
            )
            elevation = dpF(6f)
            contentDescription = "关闭"
            addView(
                CloseCrossIconView(appContext).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                }
            )
        }
        attachSpringPress(closeBtn) {
            dismissAnimated(notifyDismissed = true)
        }
        actionRow.addView(closeBtn)

        // Bottom-right Xiaomi frosted glass capsule action cluster
        val rightCluster = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(48),
                Gravity.END or Gravity.CENTER_VERTICAL
            )
            clipChildren = false
            clipToPadding = false
        }

        // Secondary compact OCR pill (glides in cleanly when a region is selected)
        if (onRegionOcr != null) {
            val ocrPill = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(15), 0, dp(16), 0)
                background = FrostedDarkGlassDrawable(
                    cornerRadiusPx = dpF(24f),
                    density = density,
                    iridescentAccent = false
                )
                elevation = dpF(6f)
                visibility = View.GONE
                alpha = 0f
                translationX = dpF(14f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(46)
                ).apply {
                    marginEnd = dp(10)
                }
                addView(
                    OcrScanIconView(appContext).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                            marginEnd = dp(6)
                        }
                    }
                )
                addView(
                    TextView(appContext).apply {
                        text = "识字"
                        setTextColor(0xEBFFFFFF.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    }
                )
            }
            attachSpringPress(ocrPill) {
                cropView?.triggerOcrAction()
            }
            ocrPillButton = ocrPill
            rightCluster.addView(ocrPill)
        }

        // Primary frosted glass pill (mirrors Xiaomi's bottom-right pill in Screenshots 2 & 3)
        val primaryBg = FrostedDarkGlassDrawable(
            cornerRadiusPx = dpF(24f),
            density = density,
            iridescentAccent = false
        )
        primaryPillBg = primaryBg
        val primaryLabel = TextView(appContext).apply {
            text = "全屏卡片"
            setTextColor(0xF5FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        primaryPillText = primaryLabel

        val primaryPill = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(18), 0)
            background = primaryBg
            elevation = dpF(7f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(48)
            )
            addView(
                HaloRingIconView(appContext).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                        marginEnd = dp(7)
                    }
                }
            )
            addView(primaryLabel)
        }
        attachSpringPress(primaryPill) {
            cropView?.triggerPrimaryPillAction()
        }
        primaryPillButton = primaryPill
        rightCluster.addView(primaryPill)

        actionRow.addView(rightCluster)
        verticalStack.addView(actionRow)
        container.addView(verticalStack)
        return container
    }

    private fun attachSpringPress(target: View, onClick: () -> Unit) {
        target.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(0.92f)
                        .scaleY(0.92f)
                        .setDuration(95L)
                        .setInterpolator(DecelerateInterpolator(1.5f))
                        .start()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(145L)
                        .setInterpolator(PathInterpolator(0.2f, 1.15f, 0.35f, 1f))
                        .start()
                    if (ev.x in 0f..v.width.toFloat() && ev.y in 0f..v.height.toFloat()) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(120L)
                        .start()
                    true
                }
                else -> true
            }
        }
    }

    private fun updateBottomControlsForState(state: CanvasState, interacting: Boolean) {
        val bar = bottomBarContainer ?: return
        val hint = hintLabel
        val ocr = ocrPillButton
        val primaryText = primaryPillText
        val primaryBg = primaryPillBg

        val targetBarAlpha = when {
            state == CanvasState.DRAWING -> 0.24f
            interacting -> 0.42f
            else -> 1f
        }
        bar.animate().cancel()
        bar.animate()
            .alpha(targetBarAlpha)
            .setDuration(150L)
            .setInterpolator(DecelerateInterpolator(1.3f))
            .start()

        when (state) {
            CanvasState.IDLE -> {
                primaryText?.text = "全屏卡片"
                primaryBg?.setIridescentAccent(false)
                hint?.let {
                    it.text = "圈选或涂画屏幕内容"
                    it.animate().cancel()
                    it.animate().alpha(1f).setDuration(160L).start()
                }
                ocr?.let { btn ->
                    if (btn.visibility == View.VISIBLE) {
                        btn.animate().cancel()
                        btn.animate()
                            .alpha(0f)
                            .translationX(dpF(14f))
                            .setDuration(140L)
                            .withEndAction { btn.visibility = View.GONE }
                            .start()
                    }
                }
            }
            CanvasState.DRAWING -> {
                hint?.animate()?.alpha(0f)?.setDuration(110L)?.start()
            }
            CanvasState.ADJUSTING -> {
                primaryText?.text = "浮起卡片"
                primaryBg?.setIridescentAccent(true)
                hint?.let {
                    it.text = "拖动挪动边框 · 长按浮起卡片"
                    it.animate().cancel()
                    it.animate().alpha(if (interacting) 0f else 1f).setDuration(150L).start()
                }
                ocr?.let { btn ->
                    if (btn.visibility != View.VISIBLE) {
                        btn.visibility = View.VISIBLE
                        btn.alpha = 0f
                        btn.translationX = dpF(14f)
                    }
                    btn.animate().cancel()
                    btn.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(210L)
                        .setInterpolator(PathInterpolator(0.18f, 0.96f, 0.28f, 1.0f))
                        .start()
                }
            }
        }
    }

    private fun pulseHintForTapDiscovery() {
        val hint = hintLabel ?: return
        hint.animate().cancel()
        hint.text = "长按选区浮起卡片 · 拖动可挪动边框"
        hint.alpha = 1f
        hint.animate()
            .scaleX(1.06f)
            .scaleY(1.06f)
            .setDuration(110L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                hint.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(170L)
                    .setInterpolator(DecelerateInterpolator(1.4f))
                    .start()
            }
            .start()
    }

    private fun dismissAnimated(notifyDismissed: Boolean) {
        if (dismissing) return
        dismissing = true
        cropView?.stopAnimators()
        val view = cropView
        val bar = bottomBarContainer
        val root = rootLayout
        if (root == null || view == null) {
            dismissImmediate()
            if (notifyDismissed) onDismissed()
            return
        }
        bar?.animate()?.cancel()
        bar?.animate()
            ?.alpha(0f)
            ?.translationY(dpF(18f))
            ?.setDuration(140L)
            ?.setInterpolator(DecelerateInterpolator(1.4f))
            ?.start()

        view.animateExitToFullscreen {
            dismissImmediate()
            if (notifyDismissed) onDismissed()
        }
    }

    fun dismissImmediate() {
        dismissing = true
        cropView?.stopAnimators()
        rootLayout?.animate()?.cancel()
        bottomBarContainer?.animate()?.cancel()
        val dlg = dialog
        dialog = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && dlg != null) {
            val cb = backInvokedCallback as? OnBackInvokedCallback
            backInvokedCallback = null
            if (cb != null) {
                runCatching { dlg.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) }
            }
        } else {
            backInvokedCallback = null
        }
        cropView = null
        bottomBarContainer = null
        hintLabel = null
        ocrPillButton = null
        primaryPillButton = null
        primaryPillText = null
        primaryPillBg = null
        rootLayout = null
        if (dlg != null) {
            runCatching { dlg.dismiss() }
        }
        val bmp = sourceBitmap
        sourceBitmap = null
        if (bmp != null && !bmp.isRecycled) {
            runCatching { bmp.recycle() }
        }
    }

    private fun saveCroppedBitmap(
        selection: RectF,
        canvasRect: FloatRect,
        viewW: Int,
        viewH: Int
    ): Pair<String, Rect>? {
        val bmp = sourceBitmap
        if (bmp == null || bmp.isRecycled) return null
        val cropBounds = computeCropBoundsFromCanvas(
            selLeft = selection.left,
            selTop = selection.top,
            selRight = selection.right,
            selBottom = selection.bottom,
            canvasRect = canvasRect,
            bitmapWidth = bmp.width,
            bitmapHeight = bmp.height
        ) ?: return null

        val cw = canvasRect.width.coerceAtLeast(1f)
        val ch = canvasRect.height.coerceAtLeast(1f)
        val screenRect = Rect(
            (((min(selection.left, selection.right) - canvasRect.left) / cw).coerceIn(0f, 1f) * viewW).roundToInt(),
            (((min(selection.top, selection.bottom) - canvasRect.top) / ch).coerceIn(0f, 1f) * viewH).roundToInt(),
            (((max(selection.left, selection.right) - canvasRect.left) / cw).coerceIn(0f, 1f) * viewW).roundToInt(),
            (((max(selection.top, selection.bottom) - canvasRect.top) / ch).coerceIn(0f, 1f) * viewH).roundToInt()
        )
        val dir = PortalBridgeProvider.captureDir(appContext).apply { mkdirs() }
        val dst = File(dir, "crop_${System.currentTimeMillis()}.jpg")
        var cropped: Bitmap? = null
        val saved = try {
            cropped = Bitmap.createBitmap(
                bmp,
                cropBounds.left,
                cropBounds.top,
                cropBounds.right - cropBounds.left,
                cropBounds.bottom - cropBounds.top
            )
            FileOutputStream(dst).use { fos ->
                cropped.compress(Bitmap.CompressFormat.JPEG, 96, fos)
                fos.flush()
            }
            dst.isFile && dst.length() > 0L
        } catch (_: Throwable) {
            false
        } finally {
            if (cropped != null && !cropped.isRecycled && cropped !== bmp) {
                runCatching { cropped.recycle() }
            }
        }
        return if (saved) dst.absolutePath to screenRect else null
    }

    private fun finalizeCropWithCrossfade(
        selection: RectF,
        canvasRect: FloatRect,
        viewW: Int,
        viewH: Int,
        liveDrag: Boolean,
        touchX: Float,
        touchY: Float
    ) {
        if (dismissing) return
        dismissing = true
        cropView?.stopInteractionTimers()
        val result = saveCroppedBitmap(selection, canvasRect, viewW, viewH)
        if (result == null) {
            dismissImmediate()
            onDismissed()
            return
        }
        val (croppedPath, screenRect) = result
        dialog?.window?.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        )
        onRegionCropped(croppedPath, screenRect, liveDrag, touchX, touchY)
        val root = rootLayout
        if (root != null) {
            root.animate().cancel()
            root.animate()
                .alpha(0f)
                .setDuration(135L)
                .setInterpolator(DecelerateInterpolator(1.3f))
                .withEndAction { dismissImmediate() }
                .start()
        } else {
            dismissImmediate()
        }
    }

    private fun finalizeOcrWithCrossfade(
        selection: RectF,
        canvasRect: FloatRect,
        viewW: Int,
        viewH: Int
    ) {
        val ocrCb = onRegionOcr ?: return
        if (dismissing) return
        dismissing = true
        cropView?.stopInteractionTimers()
        val result = saveCroppedBitmap(selection, canvasRect, viewW, viewH)
        if (result == null) {
            dismissImmediate()
            onDismissed()
            return
        }
        val (croppedPath, screenRect) = result
        dialog?.window?.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        )
        ocrCb(croppedPath, screenRect)
        val root = rootLayout
        if (root != null) {
            root.animate().cancel()
            root.animate()
                .alpha(0f)
                .setDuration(135L)
                .setInterpolator(DecelerateInterpolator(1.3f))
                .withEndAction { dismissImmediate() }
                .start()
        } else {
            dismissImmediate()
        }
    }

    private inner class HaloCropOverlayView(
        context: Context,
        private val bitmap: Bitmap,
        private val topInsetPx: Int,
        private val bottomInsetPx: Int,
        private val physicalCornerPx: Float,
        private val showAmbientEdgeBezel: Boolean
    ) : View(context) {

        private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rippleBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val cardShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x52000000
        }
        private val cardRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(1f)
            color = 0x2EFFFFFF
        }
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x7A080B14
            style = Paint.Style.FILL
        }

        // Silky pastel-iridescent ribbon paints (3 optical passes, zero detached tip bead)
        private val ribbonWidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ribbonMidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ribbonCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ribbonPearlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xE6FFFDF8.toInt()
        }

        // Selection box paints (outward-only glow + crisp white Xiaomi corner L-brackets)
        private val selectionHairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(0.95f)
            color = 0x72FFFFFF
        }
        private val cornerShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x2E000000
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = dpF(5.2f)
        }
        private val cornerHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFAFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = dpF(3.7f)
        }
        private val activeEdgeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = dpF(3.2f)
        }
        private val holdRipplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(2.2f)
        }

        // API 31-32 fallback paints
        private val fallbackBackdropPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fallbackAuraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val fallbackRippleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val fallbackBezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        // AGSL GPU Shaders (API 33+)
        private var backdropShader: Any? = null
        private var waterRippleShader: Any? = null
        private var selectionAuraShader: Any? = null
        private var bezelAuroraShader: Any? = null
        private var bitmapShader: BitmapShader? = null
        private val bitmapMatrix = Matrix()
        private val bitmapSrcRect = RectF()

        private val cardClipPath = Path()
        private val scrimPath = Path().apply { fillType = Path.FillType.EVEN_ODD }
        private val selectionClipPath = Path()
        private val ribbonPath = Path()
        private val handlePath = Path()

        private var targetCanvasRect = FloatRect(0f, 0f, 0f, 0f)
        private val displayCardRect = RectF()
        private val selectionRect = RectF()
        private val morphStartRect = RectF()
        private val activeSelRect = RectF()
        private val strokePoints = ArrayList<Pair<Float, Float>>(64)
        private var smoothedX = 0f
        private var smoothedY = 0f

        private var state = CanvasState.IDLE
        private var trackingFreshDown = false
        private var activeHandle = SelectionHandle.OUTSIDE
        private var downX = 0f
        private var downY = 0f
        private var lastMoveX = 0f
        private var lastMoveY = 0f
        private var lastRawX = 0f
        private var lastRawY = 0f
        private var centerDraggingMove = false
        private var centerLongPressFired = false
        private var outsideSwitchedToDraw = false

        // Choreography & animation state
        private var floatProgress = 0f          // 0 = full screen, 1 = floating Xiaomi card
        private var rippleProgress = 0f         // 0..1 confirmation water ripple
        private var rippleActive = false
        private var bezelAuraIntensity = 0f     // Screenshot 1 full-screen confirmation aura
        private var shaderTimeSec = 0f
        private var morphFrac = 1f              // 0..1 stroke-to-box liquid morph
        private var selectionAlpha = 0f         // 0..1 selection scrim & box opacity
        private var trailFadeAlpha = 1f
        private var holdChargeFrac = 0f         // 0..1 long-press lift anticipation
        private var moveBoostFrac = 0f          // 0..1 subtle aura lift when dragging box
        private var tapPulseFrac = 0f           // 0..1 gentle discovery pulse on brief center tap

        private val morphOvershoot = PathInterpolator(0.20f, 1.07f, 0.30f, 1.0f)
        private var ambientTimeAnimator: ValueAnimator? = null
        private var entranceFloatAnimator: ValueAnimator? = null
        private var entranceRippleAnimator: ValueAnimator? = null
        private var bezelFadeAnimator: ValueAnimator? = null
        private var exitAnimator: ValueAnimator? = null
        private var missFadeAnimator: ValueAnimator? = null
        private var trailFadeOutAnimator: ValueAnimator? = null
        private var morphAnimator: ValueAnimator? = null
        private var clearSelectionAnimator: ValueAnimator? = null
        private var holdChargeAnimator: ValueAnimator? = null
        private var moveBoostAnimator: ValueAnimator? = null
        private var tapPulseAnimator: ValueAnimator? = null

        private var holdVisualRunnable: Runnable? = null
        private var holdConfirmRunnable: Runnable? = null

        private var ribbonShader: SweepGradient? = null
        private val shaderMatrix = Matrix()
        private var ribbonShaderKey = 0L

        init {
            setLayerType(LAYER_TYPE_NONE, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                backdropShader = HyperAuroraShaders.createAmbientBackdropShader()
                waterRippleShader = HyperAuroraShaders.createWaterRippleShader()
                selectionAuraShader = HyperAuroraShaders.createSelectionOuterAuraShader()
                bezelAuroraShader = HyperAuroraShaders.createBezelAuroraShader()
            }
            if (!bitmap.isRecycled) {
                bitmapShader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                bitmapSrcRect.set(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                targetCanvasRect = computeCanvasRect(
                    viewW = w,
                    viewH = h,
                    topInset = topInsetPx,
                    bottomInset = bottomInsetPx,
                    bitmapW = bitmap.width,
                    bitmapH = bitmap.height,
                    density = density
                )
                updateDisplayCardRect()
            }
        }

        private fun updateDisplayCardRect() {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val f = floatProgress.coerceIn(0f, 1f)
            displayCardRect.set(
                lerp(0f, targetCanvasRect.left, f),
                lerp(0f, targetCanvasRect.top, f),
                lerp(w, targetCanvasRect.right, f),
                lerp(h, targetCanvasRect.bottom, f)
            )
        }

        private fun currentCardCornerRadius(): Float {
            val f = floatProgress.coerceIn(0f, 1f)
            return lerp(physicalCornerPx, dpF(FLOATING_CARD_CORNER_DP), f)
        }

        private fun ensureAmbientClock() {
            if (ambientTimeAnimator != null) return
            ambientTimeAnimator = ValueAnimator.ofFloat(shaderTimeSec, shaderTimeSec + 100f).apply {
                duration = 100_000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { a ->
                    shaderTimeSec = a.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun startEntranceChoreography() {
            ensureAmbientClock()

            // 1. Water-ripple confirmation wave immediately from bottom gesture bar!
            rippleActive = true
            rippleProgress = 0f
            entranceRippleAnimator?.cancel()
            entranceRippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 560L
                interpolator = PathInterpolator(0.14f, 0.86f, 0.24f, 1.0f)
                addUpdateListener { a ->
                    rippleProgress = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        rippleActive = false
                        rippleProgress = 1f
                        invalidate()
                    }
                })
                start()
            }

            // 2. Super-XiaoAi Screenshot-1 full-screen bezel aura flare -> soft dissolve
            if (showAmbientEdgeBezel) {
                bezelAuraIntensity = 0.62f
                bezelFadeAnimator?.cancel()
                bezelFadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 720L
                    interpolator = LinearInterpolator()
                    addUpdateListener { a ->
                        val t = a.animatedValue as Float
                        bezelAuraIntensity = when {
                            t < 0.22f -> lerp(0.62f, 1.0f, t / 0.22f)
                            t < 0.48f -> lerp(1.0f, 0.72f, (t - 0.22f) / 0.26f)
                            else -> lerp(0.72f, 0f, (t - 0.48f) / 0.52f)
                        }
                        invalidate()
                    }
                    start()
                }
            }

            // 3. Smooth float-back into Xiaomi floating rounded screen card + bottom glass bar
            entranceFloatAnimator?.cancel()
            entranceFloatAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = 95L
                duration = 410L
                interpolator = PathInterpolator(0.16f, 1.0f, 0.30f, 1.0f)
                addUpdateListener { a ->
                    floatProgress = a.animatedValue as Float
                    updateDisplayCardRect()
                    bottomBarContainer?.let { bar ->
                        val barT = ((floatProgress - 0.25f) / 0.75f).coerceIn(0f, 1f)
                        bar.alpha = barT
                        bar.translationY = (1f - barT) * dpF(20f)
                    }
                    invalidate()
                }
                start()
            }
        }

        fun animateExitToFullscreen(onEnd: () -> Unit) {
            stopAnimators()
            val startFloat = floatProgress
            val startSel = selectionAlpha
            exitAnimator?.cancel()
            exitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 195L
                interpolator = PathInterpolator(0.4f, 0f, 1f, 1f)
                addUpdateListener { a ->
                    val t = a.animatedValue as Float
                    floatProgress = lerp(startFloat, 0.35f, t)
                    selectionAlpha = startSel * (1f - t)
                    alpha = 1f - t
                    updateDisplayCardRect()
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        onEnd()
                    }
                })
                start()
            }
        }

        fun triggerPrimaryPillAction() {
            if (dismissing || width <= 0 || height <= 0) return
            val targetRect = if (state == CanvasState.ADJUSTING &&
                selectionRect.width() > 2f &&
                selectionRect.height() > 2f
            ) {
                RectF(selectionRect)
            } else {
                // Full-screen card grab from IDLE
                RectF(
                    targetCanvasRect.left,
                    targetCanvasRect.top,
                    targetCanvasRect.right,
                    targetCanvasRect.bottom
                )
            }
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            finalizeCropWithCrossfade(
                selection = targetRect,
                canvasRect = targetCanvasRect,
                viewW = width,
                viewH = height,
                liveDrag = false,
                touchX = -1f,
                touchY = -1f
            )
        }

        fun triggerOcrAction() {
            if (dismissing || width <= 0 || height <= 0) return
            if (state != CanvasState.ADJUSTING || selectionRect.width() <= 2f || selectionRect.height() <= 2f) {
                return
            }
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            finalizeOcrWithCrossfade(
                selection = RectF(selectionRect),
                canvasRect = targetCanvasRect,
                viewW = width,
                viewH = height
            )
        }

        fun stopInteractionTimers() {
            holdVisualRunnable?.let { mainHandler.removeCallbacks(it) }
            holdVisualRunnable = null
            holdConfirmRunnable?.let { mainHandler.removeCallbacks(it) }
            holdConfirmRunnable = null
        }

        fun stopAnimators() {
            stopInteractionTimers()
            ambientTimeAnimator?.cancel()
            ambientTimeAnimator = null
            entranceFloatAnimator?.cancel()
            entranceFloatAnimator = null
            entranceRippleAnimator?.cancel()
            entranceRippleAnimator = null
            bezelFadeAnimator?.cancel()
            bezelFadeAnimator = null
            exitAnimator?.cancel()
            exitAnimator = null
            missFadeAnimator?.cancel()
            missFadeAnimator = null
            trailFadeOutAnimator?.cancel()
            trailFadeOutAnimator = null
            morphAnimator?.cancel()
            morphAnimator = null
            clearSelectionAnimator?.cancel()
            clearSelectionAnimator = null
            holdChargeAnimator?.cancel()
            holdChargeAnimator = null
            moveBoostAnimator?.cancel()
            moveBoostAnimator = null
            tapPulseAnimator?.cancel()
            tapPulseAnimator = null
        }

        override fun onDetachedFromWindow() {
            stopAnimators()
            super.onDetachedFromWindow()
        }

        private fun computeStrokeTravelPx(): Float {
            var total = 0f
            for (i in 1 until strokePoints.size) {
                val a = strokePoints[i - 1]
                val b = strokePoints[i]
                total += hypot(b.first - a.first, b.second - a.second)
            }
            return total
        }

        private fun computeStrokeBoundsRect(): RectF {
            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for (pt in strokePoints) {
                if (pt.first < minX) minX = pt.first
                if (pt.second < minY) minY = pt.second
                if (pt.first > maxX) maxX = pt.first
                if (pt.second > maxY) maxY = pt.second
            }
            val l = minX.coerceIn(targetCanvasRect.left, targetCanvasRect.right)
            val t = minY.coerceIn(targetCanvasRect.top, targetCanvasRect.bottom)
            val r = maxX.coerceIn(l + dpF(16f), targetCanvasRect.right)
            val b = maxY.coerceIn(t + dpF(16f), targetCanvasRect.bottom)
            return RectF(l, t, r, b)
        }

        private fun updateRibbonShader(cx: Float, cy: Float, angle: Float): SweepGradient {
            val qx = (cx / 8f).roundToInt()
            val qy = (cy / 8f).roundToInt()
            val key = (qx.toLong() shl 32) or (qy.toLong() and 0xFFFFFFFFL)
            val s = if (ribbonShader == null || key != ribbonShaderKey) {
                ribbonShaderKey = key
                SweepGradient(
                    cx,
                    cy,
                    HyperAuroraShaders.RIBBON_COLORS,
                    HyperAuroraShaders.RIBBON_POSITIONS
                ).also { ribbonShader = it }
            } else {
                ribbonShader!!
            }
            shaderMatrix.setRotate(angle, cx, cy)
            s.setLocalMatrix(shaderMatrix)
            return s
        }

        private fun fillPolygonPath(poly: Pair<FloatArray, FloatArray>) {
            val xs = poly.first
            val ys = poly.second
            ribbonPath.rewind()
            if (xs.isEmpty()) return
            ribbonPath.moveTo(xs[0], ys[0])
            for (i in 1 until xs.size) {
                ribbonPath.lineTo(xs[i], ys[i])
            }
            ribbonPath.close()
        }

        private fun drawXiaomiLiquidRibbon(canvas: Canvas, alphaScale: Float) {
            if (strokePoints.isEmpty() || alphaScale <= 0.02f) return
            // Center shader dynamically on stroke bounds so every circle spans full pastel spectrum!
            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for (pt in strokePoints) {
                if (pt.first < minX) minX = pt.first
                if (pt.second < minY) minY = pt.second
                if (pt.first > maxX) maxX = pt.first
                if (pt.second > maxY) maxY = pt.second
            }
            val cx = (minX + maxX) * 0.5f
            val cy = (minY + maxY) * 0.5f
            val s = updateRibbonShader(cx, cy, shaderTimeSec * 42f - 45f)
            ribbonWidePaint.shader = s
            ribbonMidPaint.shader = s
            ribbonCorePaint.shader = s

            val stepPx = dpF(3f).coerceAtLeast(3f)
            val tailW = dpF(2.2f)
            val headW = dpF(7.0f)
            if (strokePoints.size >= 2) {
                val widePoly = buildSmoothRibbonPolygon(strokePoints, tailW * 2.35f, headW * 2.15f, stepPx)
                if (widePoly != null) {
                    fillPolygonPath(widePoly)
                    ribbonWidePaint.alpha = (54 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonPath, ribbonWidePaint)
                }
                val midPoly = buildSmoothRibbonPolygon(strokePoints, tailW * 1.28f, headW * 1.18f, stepPx)
                if (midPoly != null) {
                    fillPolygonPath(midPoly)
                    ribbonMidPaint.alpha = (182 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonPath, ribbonMidPaint)
                }
                val corePoly = buildSmoothRibbonPolygon(strokePoints, tailW * 0.56f, headW * 0.58f, stepPx)
                if (corePoly != null) {
                    fillPolygonPath(corePoly)
                    ribbonCorePaint.alpha = (232 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonPath, ribbonCorePaint)
                    ribbonPearlPaint.alpha = (118 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonPath, ribbonPearlPaint)
                }
            } else {
                val head = strokePoints[0]
                ribbonWidePaint.alpha = (85 * alphaScale).roundToInt().coerceIn(0, 255)
                ribbonMidPaint.alpha = (195 * alphaScale).roundToInt().coerceIn(0, 255)
                canvas.drawCircle(head.first, head.second, headW * 1.6f, ribbonWidePaint)
                canvas.drawCircle(head.first, head.second, headW * 0.85f, ribbonMidPaint)
            }
        }

        private fun drawAmbientBackdrop(canvas: Canvas, w: Float, h: Float, backdropAlpha: Float) {
            if (backdropAlpha <= 0.004f) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val rs = backdropShader as? RuntimeShader
                if (rs != null) {
                    rs.setFloatUniform("uResolution", w, h)
                    rs.setFloatUniform("uTime", shaderTimeSec)
                    rs.setFloatUniform("uAlpha", backdropAlpha)
                    shaderPaint.shader = rs
                    canvas.drawRect(0f, 0f, w, h, shaderPaint)
                    return
                }
            }
            // API 31-32 fallback: deep obsidian slate + soft ambient radial aurora pools
            val baseA = (255 * backdropAlpha).roundToInt().coerceIn(0, 255)
            canvas.drawColor(Color.argb(baseA, 12, 15, 25))
            val r1 = max(w, h) * 0.45f
            fallbackBackdropPaint.shader = RadialGradient(
                w * 0.10f, h * 0.14f, r1,
                intArrayOf(Color.argb((90 * backdropAlpha).roundToInt(), 36, 76, 178), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, fallbackBackdropPaint)

            fallbackBackdropPaint.shader = RadialGradient(
                w * 0.92f, h * 0.50f, r1 * 0.9f,
                intArrayOf(Color.argb((84 * backdropAlpha).roundToInt(), 116, 44, 112), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, fallbackBackdropPaint)

            fallbackBackdropPaint.shader = RadialGradient(
                w * 0.52f, h * 1.02f, w * 0.72f,
                intArrayOf(
                    Color.argb((115 * backdropAlpha).roundToInt(), 112, 68, 156),
                    Color.argb((68 * backdropAlpha).roundToInt(), 164, 78, 86),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, fallbackBackdropPaint)
        }

        private fun drawSelectionOutwardAura(
            canvas: Canvas,
            rect: RectF,
            cornerR: Float,
            intensity: Float
        ) {
            if (intensity <= 0.01f) return
            val spread = dpF(28f + 8f * holdChargeFrac)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val rs = selectionAuraShader as? RuntimeShader
                if (rs != null) {
                    rs.setFloatUniform("uRect", rect.left, rect.top, rect.right, rect.bottom)
                    rs.setFloatUniform("uCornerRadius", cornerR)
                    rs.setFloatUniform("uSpread", spread)
                    rs.setFloatUniform("uTime", shaderTimeSec)
                    rs.setFloatUniform("uIntensity", intensity)
                    shaderPaint.shader = rs
                    val pad = spread * 1.85f
                    canvas.drawRect(
                        rect.left - pad,
                        rect.top - pad,
                        rect.right + pad,
                        rect.bottom + pad,
                        shaderPaint
                    )
                    return
                }
            }

            // API 31-32 fallback: clipOutPath keeps interior 100% pure while blooming outward
            val s = updateRibbonShader(rect.centerX(), rect.centerY(), shaderTimeSec * 28f + 15f)
            fallbackAuraPaint.shader = s
            selectionClipPath.rewind()
            selectionClipPath.addRoundRect(rect, cornerR, cornerR, Path.Direction.CW)
            canvas.save()
            canvas.clipOutPath(selectionClipPath)
            val widths = floatArrayOf(dpF(34f), dpF(22f), dpF(13f), dpF(6f))
            val alphas = floatArrayOf(30f, 60f, 108f, 165f)
            for (i in widths.indices) {
                fallbackAuraPaint.strokeWidth = widths[i]
                fallbackAuraPaint.alpha = (alphas[i] * intensity).roundToInt().coerceIn(0, 255)
                canvas.drawRoundRect(rect, cornerR, cornerR, fallbackAuraPaint)
            }
            canvas.restore()
        }

        private fun drawXiaomiCornerBrackets(
            canvas: Canvas,
            rect: RectF,
            radius: Float,
            alphaFrac: Float
        ) {
            val l = rect.left
            val t = rect.top
            val r = rect.right
            val b = rect.bottom
            val arm = min(dpF(18f), min(rect.width(), rect.height()) * 0.28f)
            val cornerR = min(radius, arm * 0.92f)

            val baseAlpha = (250 * alphaFrac).roundToInt().coerceIn(0, 255)
            cornerShadowPaint.alpha = (54 * alphaFrac).roundToInt().coerceIn(0, 255)
            cornerHandlePaint.alpha = baseAlpha
            cornerHandlePaint.strokeWidth = dpF(3.7f)

            fun drawCorner(which: SelectionHandle, drawPathFn: (Path) -> Unit) {
                val highlighted = activeHandle == which
                handlePath.rewind()
                drawPathFn(handlePath)
                cornerShadowPaint.strokeWidth = dpF(if (highlighted) 6.6f else 5.2f)
                cornerHandlePaint.strokeWidth = dpF(if (highlighted) 4.9f else 3.7f)
                canvas.drawPath(handlePath, cornerShadowPaint)
                canvas.drawPath(handlePath, cornerHandlePaint)
            }

            drawCorner(SelectionHandle.TOP_LEFT) { p ->
                p.moveTo(l, t + arm)
                p.lineTo(l, t + cornerR)
                p.quadTo(l, t, l + cornerR, t)
                p.lineTo(l + arm, t)
            }
            drawCorner(SelectionHandle.TOP_RIGHT) { p ->
                p.moveTo(r - arm, t)
                p.lineTo(r - cornerR, t)
                p.quadTo(r, t, r, t + cornerR)
                p.lineTo(r, t + arm)
            }
            drawCorner(SelectionHandle.BOTTOM_RIGHT) { p ->
                p.moveTo(r, b - arm)
                p.lineTo(r, b - cornerR)
                p.quadTo(r, b, r - cornerR, b)
                p.lineTo(r - arm, b)
            }
            drawCorner(SelectionHandle.BOTTOM_LEFT) { p ->
                p.moveTo(l + arm, b)
                p.lineTo(l + cornerR, b)
                p.quadTo(l, b, l, b - cornerR)
                p.lineTo(l, b - arm)
            }

            // Show subtle edge bar ONLY while actively dragging an edge (keeps resting box super clean!)
            if (activeHandle == SelectionHandle.LEFT ||
                activeHandle == SelectionHandle.RIGHT ||
                activeHandle == SelectionHandle.TOP ||
                activeHandle == SelectionHandle.BOTTOM
            ) {
                val halfBar = dpF(16f)
                activeEdgeGlowPaint.alpha = (225 * alphaFrac).roundToInt().coerceIn(0, 255)
                when (activeHandle) {
                    SelectionHandle.LEFT -> canvas.drawLine(l, rect.centerY() - halfBar, l, rect.centerY() + halfBar, activeEdgeGlowPaint)
                    SelectionHandle.RIGHT -> canvas.drawLine(r, rect.centerY() - halfBar, r, rect.centerY() + halfBar, activeEdgeGlowPaint)
                    SelectionHandle.TOP -> canvas.drawLine(rect.centerX() - halfBar, t, rect.centerX() + halfBar, t, activeEdgeGlowPaint)
                    SelectionHandle.BOTTOM -> canvas.drawLine(rect.centerX() - halfBar, b, rect.centerX() + halfBar, b, activeEdgeGlowPaint)
                    else -> Unit
                }
            }
        }

        private fun drawBezelConfirmationAura(canvas: Canvas, w: Float, h: Float) {
            if (!showAmbientEdgeBezel || bezelAuraIntensity <= 0.005f) return
            val rippleY = if (rippleActive) (1f - rippleProgress * 1.15f).coerceIn(-0.2f, 1.05f) else -1f
            val rippleBoost = if (rippleActive) (1f - rippleProgress * 0.7f).coerceIn(0f, 1f) else 0f

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val rs = bezelAuroraShader as? RuntimeShader
                if (rs != null) {
                    rs.setFloatUniform("uResolution", w, h)
                    rs.setFloatUniform("uCornerRadius", physicalCornerPx)
                    rs.setFloatUniform("uTime", shaderTimeSec)
                    rs.setFloatUniform("uIntensity", bezelAuraIntensity)
                    rs.setFloatUniform("uBottomMode", 0f)
                    rs.setFloatUniform("uChargeProgress", 1f)
                    rs.setFloatUniform("uRippleY", rippleY)
                    rs.setFloatUniform("uRippleBoost", rippleBoost)
                    shaderPaint.shader = rs
                    canvas.drawRect(0f, 0f, w, h, shaderPaint)
                    return
                }
            }

            // API 31-32 fallback: soft feathered perimeter strokes hugging physical screen radius
            val s = updateRibbonShader(w * 0.5f, h * 0.5f, shaderTimeSec * 60f)
            fallbackBezelPaint.shader = s
            val inset = dpF(1.5f)
            val bezelRect = RectF(inset, inset, w - inset, h - inset)
            val r = physicalCornerPx.coerceIn(0f, min(w, h) * 0.5f)
            val widths = floatArrayOf(dpF(34f), dpF(20f), dpF(10f), dpF(3.5f))
            val alphas = floatArrayOf(34f, 76f, 145f, 225f)
            for (i in widths.indices) {
                fallbackBezelPaint.strokeWidth = widths[i]
                fallbackBezelPaint.alpha = (alphas[i] * bezelAuraIntensity).roundToInt().coerceIn(0, 255)
                canvas.drawRoundRect(bezelRect, r, r, fallbackBezelPaint)
            }
        }

        private fun drawFallbackWaterRipple(canvas: Canvas, cardRect: RectF) {
            val ox = cardRect.centerX()
            val oy = cardRect.bottom - dpF(8f)
            val maxR = hypot(cardRect.width() * 0.55f, cardRect.height()) * 1.1f
            val r = rippleProgress * maxR
            val env = sin(rippleProgress * Math.PI).toFloat().coerceIn(0f, 1f)
            val s = updateRibbonShader(ox, oy, shaderTimeSec * 55f)
            fallbackRippleRingPaint.shader = s
            fallbackRippleRingPaint.strokeWidth = dpF(34f)
            fallbackRippleRingPaint.alpha = (72 * env).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(ox, oy, r, fallbackRippleRingPaint)
            fallbackRippleRingPaint.strokeWidth = dpF(12f)
            fallbackRippleRingPaint.alpha = (135 * env).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(ox, oy, r, fallbackRippleRingPaint)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            if (displayCardRect.width() <= 1f) updateDisplayCardRect()

            // 1. Midnight ambient aurora backdrop
            val backdropAlpha = (floatProgress * 1.18f).coerceIn(0f, 1f)
            drawAmbientBackdrop(canvas, w, h, backdropAlpha)

            val cardR = currentCardCornerRadius()

            // 2. Floating card elevation shadow
            if (floatProgress > 0.05f) {
                val shadowSpread = dpF(10f) * floatProgress
                cardShadowPaint.alpha = (88 * floatProgress).roundToInt().coerceIn(0, 255)
                canvas.drawRoundRect(
                    displayCardRect.left - shadowSpread * 0.35f,
                    displayCardRect.top + shadowSpread * 0.45f,
                    displayCardRect.right + shadowSpread * 0.35f,
                    displayCardRect.bottom + shadowSpread * 0.95f,
                    cardR + dpF(4f),
                    cardR + dpF(4f),
                    cardShadowPaint
                )
            }

            // 3. Frozen screenshot clipped cleanly into the floating rounded screen card
            cardClipPath.rewind()
            cardClipPath.addRoundRect(displayCardRect, cardR, cardR, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(cardClipPath)

            if (!bitmap.isRecycled) {
                var drewWithRippleShader = false
                if (rippleActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val rs = waterRippleShader as? RuntimeShader
                    val bs = bitmapShader
                    if (rs != null && bs != null) {
                        bitmapMatrix.setRectToRect(bitmapSrcRect, displayCardRect, Matrix.ScaleToFit.FILL)
                        bs.setLocalMatrix(bitmapMatrix)
                        rs.setInputShader("uContent", bs)
                        rs.setFloatUniform("uResolution", w, h)
                        rs.setFloatUniform("uOrigin", displayCardRect.centerX(), displayCardRect.bottom - dpF(6f))
                        rs.setFloatUniform("uProgress", rippleProgress)
                        rs.setFloatUniform("uAmplitude", dpF(13f))
                        rs.setFloatUniform("uTime", shaderTimeSec)
                        rippleBitmapPaint.shader = rs
                        canvas.drawRect(displayCardRect, rippleBitmapPaint)
                        drewWithRippleShader = true
                    }
                }
                if (!drewWithRippleShader) {
                    canvas.drawBitmap(bitmap, null, displayCardRect, imgPaint)
                    if (rippleActive) {
                        drawFallbackWaterRipple(canvas, displayCardRect)
                    }
                }
            }

            // 3a-e. Selection Scrim, Outward-Only Xiaomi Aura, White Corner Brackets & Hold Charge
            if (selectionAlpha > 0.01f && selectionRect.width() > 2f && selectionRect.height() > 2f) {
                val mf = morphOvershoot.getInterpolation(morphFrac.coerceIn(0f, 1f))
                val rawL = lerp(morphStartRect.left, selectionRect.left, mf)
                val rawT = lerp(morphStartRect.top, selectionRect.top, mf)
                val rawR = lerp(morphStartRect.right, selectionRect.right, mf)
                val rawB = lerp(morphStartRect.bottom, selectionRect.bottom, mf)

                // Organic breathing scale during center long-press lift anticipation
                val pressScale = 1f - 0.038f * holdChargeFrac + 0.014f * sin(tapPulseFrac * Math.PI).toFloat()
                val cx = (rawL + rawR) * 0.5f
                val cy = (rawT + rawB) * 0.5f
                val hw = (rawR - rawL) * 0.5f * pressScale
                val hh = (rawB - rawT) * 0.5f * pressScale
                activeSelRect.set(cx - hw, cy - hh, cx + hw, cy + hh)

                val corner = dpF(SELECTION_CORNER_DP)
                val r = min(corner, min(activeSelRect.width(), activeSelRect.height()) * 0.5f)

                // Dimmed cool scrim strictly outside the clear selection cutout
                scrimPaint.alpha = (0x78 * selectionAlpha).roundToInt().coerceIn(0, 255)
                scrimPath.rewind()
                scrimPath.addRect(displayCardRect, Path.Direction.CW)
                scrimPath.addRoundRect(activeSelRect, r, r, Path.Direction.CW)
                canvas.drawPath(scrimPath, scrimPaint)

                // Outward-only iridescent Xiaomi aura (Screenshot 3!)
                val auraIntensity = selectionAlpha * (
                    0.96f +
                        0.26f * moveBoostFrac +
                        0.62f * holdChargeFrac +
                        0.32f * sin(tapPulseFrac * Math.PI).toFloat()
                    )
                drawSelectionOutwardAura(canvas, activeSelRect, r, auraIntensity)

                // Crisp whisper hairline around cutout edge
                selectionHairlinePaint.alpha = (118 * selectionAlpha).roundToInt().coerceIn(0, 255)
                canvas.drawRoundRect(activeSelRect, r, r, selectionHairlinePaint)

                // Four clean white Xiaomi rounded corner L-brackets
                drawXiaomiCornerBrackets(canvas, activeSelRect, r, selectionAlpha)

                // Subtle converging luminous ring around fingertip while long-pressing to lift card
                if (holdChargeFrac > 0.02f) {
                    val ringR = lerp(dpF(34f), dpF(13f), holdChargeFrac)
                    val ringAlpha = (sin(holdChargeFrac * Math.PI).toFloat().coerceIn(0f, 1f) * 215f)
                        .roundToInt().coerceIn(0, 255)
                    holdRipplePaint.shader = updateRibbonShader(lastMoveX, lastMoveY, shaderTimeSec * 90f)
                    holdRipplePaint.alpha = ringAlpha
                    canvas.drawCircle(lastMoveX, lastMoveY, ringR, holdRipplePaint)
                }
            }

            // 3f. Silky Xiaomi pastel-iridescent circling ribbon trail
            drawXiaomiLiquidRibbon(canvas, trailFadeAlpha)

            canvas.restore()

            // 4. Subtle glass rim around floated screen card
            if (floatProgress > 0.1f) {
                cardRimPaint.alpha = (46 * floatProgress).roundToInt().coerceIn(0, 255)
                canvas.drawRoundRect(displayCardRect, cardR, cardR, cardRimPaint)
            }

            // 5. Full-screen Super-XiaoAi confirmation bezel aura (Screenshot 1)
            drawBezelConfirmationAura(canvas, w, h)
        }

        private fun fadeOutMissedStroke() {
            missFadeAnimator?.cancel()
            val startAlpha = trailFadeAlpha
            missFadeAnimator = ValueAnimator.ofFloat(startAlpha, 0f).apply {
                duration = 160L
                interpolator = DecelerateInterpolator(1.3f)
                addUpdateListener { a ->
                    trailFadeAlpha = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        strokePoints.clear()
                        trailFadeAlpha = 1f
                        invalidate()
                    }
                })
                start()
            }
        }

        private fun clearSelectionToIdle() {
            if (state != CanvasState.ADJUSTING) return
            stopInteractionTimers()
            state = CanvasState.IDLE
            activeHandle = SelectionHandle.OUTSIDE
            updateBottomControlsForState(CanvasState.IDLE, interacting = false)
            val startA = selectionAlpha
            clearSelectionAnimator?.cancel()
            clearSelectionAnimator = ValueAnimator.ofFloat(startA, 0f).apply {
                duration = 175L
                interpolator = DecelerateInterpolator(1.3f)
                addUpdateListener { a ->
                    selectionAlpha = a.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun enterAdjustingState(snapped: RectF, fromBounds: RectF) {
            clearSelectionAnimator?.cancel()
            state = CanvasState.ADJUSTING
            morphStartRect.set(fromBounds)
            selectionRect.set(snapped)
            morphFrac = 0f
            selectionAlpha = 0f
            holdChargeFrac = 0f
            moveBoostFrac = 0f
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            updateBottomControlsForState(CanvasState.ADJUSTING, interacting = false)

            trailFadeOutAnimator?.cancel()
            val startTrail = trailFadeAlpha
            trailFadeOutAnimator = ValueAnimator.ofFloat(startTrail, 0f).apply {
                duration = 185L
                interpolator = DecelerateInterpolator(1.3f)
                addUpdateListener { a ->
                    trailFadeAlpha = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        strokePoints.clear()
                        trailFadeAlpha = 1f
                    }
                })
                start()
            }

            morphAnimator?.cancel()
            morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 265L
                interpolator = DecelerateInterpolator(1.2f)
                addUpdateListener { a ->
                    val f = a.animatedValue as Float
                    morphFrac = f
                    selectionAlpha = (f * 1.25f).coerceIn(0f, 1f)
                    invalidate()
                }
                start()
            }
        }

        private fun startCenterLongPressTimers() {
            stopInteractionTimers()
            val visualRunnable = Runnable {
                if (!trackingFreshDown || centerDraggingMove || centerLongPressFired || dismissing) return@Runnable
                holdChargeAnimator?.cancel()
                val remaining = (LONG_PRESS_LIFT_MS - HOLD_VISUAL_DELAY_MS).coerceAtLeast(120L)
                holdChargeAnimator = ValueAnimator.ofFloat(holdChargeFrac, 1f).apply {
                    duration = remaining
                    interpolator = PathInterpolator(0.25f, 0.85f, 0.35f, 1.0f)
                    addUpdateListener { a ->
                        holdChargeFrac = a.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
            val confirmRunnable = Runnable {
                if (!trackingFreshDown || centerDraggingMove || centerLongPressFired || dismissing) return@Runnable
                centerLongPressFired = true
                trackingFreshDown = false
                triggerStrongHaptic(this)
                finalizeCropWithCrossfade(
                    selection = RectF(selectionRect),
                    canvasRect = targetCanvasRect,
                    viewW = width,
                    viewH = height,
                    liveDrag = true,
                    touchX = lastRawX,
                    touchY = lastRawY
                )
            }
            holdVisualRunnable = visualRunnable
            holdConfirmRunnable = confirmRunnable
            mainHandler.postDelayed(visualRunnable, HOLD_VISUAL_DELAY_MS)
            mainHandler.postDelayed(confirmRunnable, LONG_PRESS_LIFT_MS)
        }

        private fun cancelCenterLongPressTimers() {
            stopInteractionTimers()
            if (holdChargeFrac > 0.005f) {
                holdChargeAnimator?.cancel()
                holdChargeAnimator = ValueAnimator.ofFloat(holdChargeFrac, 0f).apply {
                    duration = 120L
                    interpolator = DecelerateInterpolator(1.4f)
                    addUpdateListener { a ->
                        holdChargeFrac = a.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        }

        private fun animateMoveBoost(active: Boolean) {
            moveBoostAnimator?.cancel()
            moveBoostAnimator = ValueAnimator.ofFloat(moveBoostFrac, if (active) 1f else 0f).apply {
                duration = if (active) 130L else 170L
                interpolator = DecelerateInterpolator(1.3f)
                addUpdateListener { a ->
                    moveBoostFrac = a.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun triggerTapDiscoveryPulse() {
            pulseHintForTapDiscovery()
            tapPulseAnimator?.cancel()
            tapPulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280L
                interpolator = DecelerateInterpolator(1.2f)
                addUpdateListener { a ->
                    tapPulseFrac = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        tapPulseFrac = 0f
                        invalidate()
                    }
                })
                start()
            }
        }

        private fun applySmoothedPoint(rawX: Float, rawY: Float) {
            val cx = rawX.coerceIn(targetCanvasRect.left, targetCanvasRect.right)
            val cy = rawY.coerceIn(targetCanvasRect.top, targetCanvasRect.bottom)
            if (strokePoints.isEmpty()) {
                smoothedX = cx
                smoothedY = cy
                strokePoints.add(cx to cy)
                return
            }
            smoothedX = smoothedX * 0.42f + cx * 0.58f
            smoothedY = smoothedY * 0.42f + cy * 0.58f
            val last = strokePoints[strokePoints.size - 1]
            if (hypot(smoothedX - last.first, smoothedY - last.second) >= dpF(1.6f)) {
                if (strokePoints.size < MAX_STROKE_POINTS) {
                    strokePoints.add(smoothedX to smoothedY)
                }
            }
        }

        private fun resizeSelection(handle: SelectionHandle, x: Float, y: Float) {
            val minSz = dpF(MIN_SELECTION_DP)
            val cx = x.coerceIn(targetCanvasRect.left, targetCanvasRect.right)
            val cy = y.coerceIn(targetCanvasRect.top, targetCanvasRect.bottom)
            when (handle) {
                SelectionHandle.TOP_LEFT -> {
                    selectionRect.left = cx.coerceAtMost(selectionRect.right - minSz)
                    selectionRect.top = cy.coerceAtMost(selectionRect.bottom - minSz)
                }
                SelectionHandle.TOP_RIGHT -> {
                    selectionRect.right = cx.coerceAtLeast(selectionRect.left + minSz)
                    selectionRect.top = cy.coerceAtMost(selectionRect.bottom - minSz)
                }
                SelectionHandle.BOTTOM_LEFT -> {
                    selectionRect.left = cx.coerceAtMost(selectionRect.right - minSz)
                    selectionRect.bottom = cy.coerceAtLeast(selectionRect.top + minSz)
                }
                SelectionHandle.BOTTOM_RIGHT -> {
                    selectionRect.right = cx.coerceAtLeast(selectionRect.left + minSz)
                    selectionRect.bottom = cy.coerceAtLeast(selectionRect.top + minSz)
                }
                SelectionHandle.LEFT -> {
                    selectionRect.left = cx.coerceAtMost(selectionRect.right - minSz)
                }
                SelectionHandle.RIGHT -> {
                    selectionRect.right = cx.coerceAtLeast(selectionRect.left + minSz)
                }
                SelectionHandle.TOP -> {
                    selectionRect.top = cy.coerceAtMost(selectionRect.bottom - minSz)
                }
                SelectionHandle.BOTTOM -> {
                    selectionRect.bottom = cy.coerceAtLeast(selectionRect.top + minSz)
                }
                else -> Unit
            }
            invalidate()
        }

        private fun isInsideFloatingCard(x: Float, y: Float, marginPx: Float = dpF(14f)): Boolean =
            x >= targetCanvasRect.left - marginPx &&
                x <= targetCanvasRect.right + marginPx &&
                y >= targetCanvasRect.top - marginPx &&
                y <= targetCanvasRect.bottom + marginPx

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (dismissing) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.pointerCount != 1) return true
                    downX = event.x
                    downY = event.y
                    lastMoveX = event.x
                    lastMoveY = event.y
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    trackingFreshDown = true
                    centerDraggingMove = false
                    centerLongPressFired = false
                    outsideSwitchedToDraw = false

                    if (state == CanvasState.ADJUSTING) {
                        val effectiveSlop = min(
                            dpF(HANDLE_SLOP_DP),
                            min(selectionRect.width(), selectionRect.height()) * 0.28f
                        ).coerceAtLeast(dpF(12f))
                        activeHandle = hitTestSelectionHandle(
                            x = event.x,
                            y = event.y,
                            left = selectionRect.left,
                            top = selectionRect.top,
                            right = selectionRect.right,
                            bottom = selectionRect.bottom,
                            slopPx = effectiveSlop
                        )
                        when (activeHandle) {
                            SelectionHandle.CENTER -> {
                                // Hold still -> lift card under finger; drag -> translate box position!
                                startCenterLongPressTimers()
                            }
                            SelectionHandle.OUTSIDE -> Unit
                            else -> {
                                morphAnimator?.cancel()
                                morphAnimator = null
                                morphFrac = 1f
                                selectionAlpha = 1f
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                updateBottomControlsForState(CanvasState.ADJUSTING, interacting = true)
                                invalidate()
                            }
                        }
                        return true
                    }

                    // IDLE: tap outside floating card in dark margin will exit on UP
                    if (!isInsideFloatingCard(event.x, event.y)) {
                        activeHandle = SelectionHandle.OUTSIDE
                        return true
                    }

                    // IDLE -> start DRAWING smoothly on the floating card
                    clearSelectionAnimator?.cancel()
                    clearSelectionAnimator = null
                    morphAnimator?.cancel()
                    morphAnimator = null
                    selectionAlpha = 0f
                    missFadeAnimator?.cancel()
                    missFadeAnimator = null
                    trailFadeOutAnimator?.cancel()
                    trailFadeOutAnimator = null
                    trailFadeAlpha = 1f
                    state = CanvasState.DRAWING
                    updateBottomControlsForState(CanvasState.DRAWING, interacting = true)
                    strokePoints.clear()
                    applySmoothedPoint(event.x, event.y)
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    trackingFreshDown = false
                    cancelCenterLongPressTimers()
                    if (centerDraggingMove) {
                        centerDraggingMove = false
                        animateMoveBoost(false)
                    }
                    if (state == CanvasState.DRAWING) {
                        state = CanvasState.IDLE
                        strokePoints.clear()
                        updateBottomControlsForState(CanvasState.IDLE, interacting = false)
                        invalidate()
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!trackingFreshDown || event.pointerCount != 1) return true
                    lastRawX = event.rawX
                    lastRawY = event.rawY

                    if (state == CanvasState.ADJUSTING) {
                        when (activeHandle) {
                            SelectionHandle.CENTER -> {
                                val totalDist = hypot(event.x - downX, event.y - downY)
                                if (!centerDraggingMove && totalDist >= dpF(CENTER_MOVE_SLOP_DP)) {
                                    // Transition cleanly into box-translation mode & cancel lift hold!
                                    centerDraggingMove = true
                                    morphAnimator?.cancel()
                                    morphAnimator = null
                                    morphFrac = 1f
                                    selectionAlpha = 1f
                                    cancelCenterLongPressTimers()
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    animateMoveBoost(true)
                                    updateBottomControlsForState(CanvasState.ADJUSTING, interacting = true)
                                }
                                if (centerDraggingMove) {
                                    val dx = event.x - lastMoveX
                                    val dy = event.y - lastMoveY
                                    val moved = translateSelectionClamped(
                                        selLeft = selectionRect.left,
                                        selTop = selectionRect.top,
                                        selRight = selectionRect.right,
                                        selBottom = selectionRect.bottom,
                                        dx = dx,
                                        dy = dy,
                                        boundsLeft = targetCanvasRect.left,
                                        boundsTop = targetCanvasRect.top,
                                        boundsRight = targetCanvasRect.right,
                                        boundsBottom = targetCanvasRect.bottom
                                    )
                                    selectionRect.set(moved.left, moved.top, moved.right, moved.bottom)
                                    invalidate()
                                }
                                lastMoveX = event.x
                                lastMoveY = event.y
                            }
                            SelectionHandle.OUTSIDE -> {
                                val dist = hypot(event.x - downX, event.y - downY)
                                if (dist >= dpF(OUTSIDE_REDRAW_SLOP_DP) && isInsideFloatingCard(downX, downY)) {
                                    outsideSwitchedToDraw = true
                                    clearSelectionAnimator?.cancel()
                                    clearSelectionAnimator = null
                                    morphAnimator?.cancel()
                                    morphAnimator = null
                                    state = CanvasState.DRAWING
                                    selectionAlpha = 0f
                                    updateBottomControlsForState(CanvasState.DRAWING, interacting = true)
                                    trailFadeAlpha = 1f
                                    strokePoints.clear()
                                    applySmoothedPoint(downX, downY)
                                    for (h in 0 until event.historySize) {
                                        applySmoothedPoint(event.getHistoricalX(h), event.getHistoricalY(h))
                                    }
                                    applySmoothedPoint(event.x, event.y)
                                    invalidate()
                                }
                            }
                            else -> resizeSelection(activeHandle, event.x, event.y)
                        }
                        return true
                    }

                    if (state == CanvasState.DRAWING) {
                        for (h in 0 until event.historySize) {
                            applySmoothedPoint(event.getHistoricalX(h), event.getHistoricalY(h))
                        }
                        applySmoothedPoint(event.x, event.y)
                        invalidate()
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (!trackingFreshDown) return true
                    trackingFreshDown = false

                    if (state == CanvasState.ADJUSTING) {
                        when (activeHandle) {
                            SelectionHandle.CENTER -> {
                                cancelCenterLongPressTimers()
                                if (centerDraggingMove) {
                                    centerDraggingMove = false
                                    animateMoveBoost(false)
                                    updateBottomControlsForState(CanvasState.ADJUSTING, interacting = false)
                                } else if (!centerLongPressFired) {
                                    // Brief tap inside center: keep box intact & subtly nudge long-press discovery!
                                    triggerTapDiscoveryPulse()
                                }
                                activeHandle = SelectionHandle.OUTSIDE
                            }
                            SelectionHandle.OUTSIDE -> {
                                val dist = hypot(event.x - downX, event.y - downY)
                                if (!outsideSwitchedToDraw && dist < dpF(OUTSIDE_REDRAW_SLOP_DP)) {
                                    if (isInsideFloatingCard(downX, downY, marginPx = 0f)) {
                                        clearSelectionToIdle()
                                    } else {
                                        dismissAnimated(notifyDismissed = true)
                                    }
                                }
                            }
                            else -> {
                                activeHandle = SelectionHandle.OUTSIDE
                                updateBottomControlsForState(CanvasState.ADJUSTING, interacting = false)
                                invalidate()
                            }
                        }
                        return true
                    }

                    if (state == CanvasState.IDLE) {
                        val dist = hypot(event.x - downX, event.y - downY)
                        if (dist < dpF(MIN_STROKE_TRAVEL_DP)) {
                            dismissAnimated(notifyDismissed = true)
                        }
                        return true
                    }

                    if (state == CanvasState.DRAWING) {
                        applySmoothedPoint(event.x, event.y)
                        val travel = computeStrokeTravelPx()
                        if (travel < dpF(MIN_STROKE_TRAVEL_DP)) {
                            dismissAnimated(notifyDismissed = true)
                            return true
                        }
                        val mappedPoints = strokePoints.map { (sx, sy) ->
                            mapCanvasToFullScreenPoint(sx, sy, targetCanvasRect, width, height)
                        }
                        val snappedFull = if (!bitmap.isRecycled && width > 0 && height > 0) {
                            runCatching {
                                ScreenRegionSnapper.snapRegion(
                                    bitmap = bitmap,
                                    strokePoints = mappedPoints,
                                    viewW = width,
                                    viewH = height,
                                    density = density
                                )
                            }.getOrNull()
                        } else {
                            null
                        }
                        if (snappedFull == null) {
                            state = CanvasState.IDLE
                            updateBottomControlsForState(CanvasState.IDLE, interacting = false)
                            fadeOutMissedStroke()
                        } else {
                            val mappedCanvas = mapFullScreenToCanvasRect(
                                fsLeft = snappedFull.left,
                                fsTop = snappedFull.top,
                                fsRight = snappedFull.right,
                                fsBottom = snappedFull.bottom,
                                canvasRect = targetCanvasRect,
                                viewW = width,
                                viewH = height
                            )
                            val snappedCanvasRect = RectF(
                                mappedCanvas.left,
                                mappedCanvas.top,
                                mappedCanvas.right,
                                mappedCanvas.bottom
                            )
                            enterAdjustingState(snappedCanvasRect, computeStrokeBoundsRect())
                        }
                    }
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    trackingFreshDown = false
                    cancelCenterLongPressTimers()
                    if (centerDraggingMove) {
                        centerDraggingMove = false
                        animateMoveBoost(false)
                    }
                    if (state == CanvasState.DRAWING) {
                        state = CanvasState.IDLE
                        strokePoints.clear()
                        updateBottomControlsForState(CanvasState.IDLE, interacting = false)
                        invalidate()
                    } else if (state == CanvasState.ADJUSTING) {
                        updateBottomControlsForState(CanvasState.ADJUSTING, interacting = false)
                    }
                    activeHandle = SelectionHandle.OUTSIDE
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    /** Xiaomi HyperOS dark translucent glass pill / circle drawable with optional iridescent accent rim. */
    private class FrostedDarkGlassDrawable(
        private val cornerRadiusPx: Float,
        private val density: Float,
        private var iridescentAccent: Boolean
    ) : Drawable() {

        private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x99202534.toInt()
            style = Paint.Style.FILL
        }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.0f * density).coerceAtLeast(1.5f)
        }
        private val bodyRect = RectF()
        private val rimRect = RectF()

        fun setIridescentAccent(enabled: Boolean) {
            if (iridescentAccent == enabled) return
            iridescentAccent = enabled
            bodyPaint.color = if (enabled) 0xB8252B3D.toInt() else 0x99202534.toInt()
            updateRimShader(bounds)
            invalidateSelf()
        }

        private fun updateRimShader(b: Rect) {
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            rimPaint.shader = if (iridescentAccent) {
                LinearGradient(
                    0f, 0f, w, h,
                    intArrayOf(0xB8FF9E70.toInt(), 0xA8C084FC.toInt(), 0xB860B4FF.toInt()),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
            } else {
                LinearGradient(
                    0f, 0f, w, h,
                    intArrayOf(0x4CFFFFFF, 0x1AFFFFFF, 0x30FFFFFF),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            bodyRect.set(0f, 0f, w, h)
            val inset = 0.6f * density
            rimRect.set(inset, inset, w - inset, h - inset)
            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0x26FFFFFF, Color.TRANSPARENT, 0x0EFFFFFF),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            updateRimShader(bounds)
        }

        override fun getOutline(outline: Outline) {
            val w = bounds.width()
            val h = bounds.height()
            if (w > 0 && h > 0) {
                val r = cornerRadiusPx.coerceIn(0f, min(w, h) * 0.5f)
                outline.setRoundRect(bounds, r)
            } else {
                outline.setRoundRect(0, 0, 1, 1, cornerRadiusPx.coerceAtLeast(0f))
            }
            outline.alpha = 0.85f
        }

        override fun draw(canvas: Canvas) {
            val w = bodyRect.width()
            val h = bodyRect.height()
            if (w <= 0f || h <= 0f) return
            val r = cornerRadiusPx.coerceIn(0f, min(w, h) * 0.5f)
            canvas.drawRoundRect(bodyRect, r, r, bodyPaint)
            canvas.drawRoundRect(bodyRect, r, r, sheenPaint)
            val rimR = (r - 0.6f * density).coerceAtLeast(0f)
            canvas.drawRoundRect(rimRect, rimR, rimR, rimPaint)
        }

        override fun setAlpha(alpha: Int) {
            bodyPaint.alpha = alpha
            sheenPaint.alpha = alpha
            rimPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bodyPaint.colorFilter = colorFilter
            sheenPaint.colorFilter = colorFilter
            rimPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** Crisp vector close '×' icon matching Xiaomi HyperOS circular glass close button. */
    private class CloseCrossIconView(context: Context) : View(context) {
        private val d = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF2FFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.0f * d
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val pad = 2.6f * d
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawLine(pad, pad, w - pad, h - pad, paint)
            canvas.drawLine(w - pad, pad, pad, h - pad, paint)
        }
    }

    /** Minimalist iridescent HyperHalo ring icon for the bottom-right primary glass pill. */
    private class HaloRingIconView(context: Context) : View(context) {
        private val d = context.resources.displayMetrics.density
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.3f * d
            strokeCap = Paint.Cap.ROUND
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xE6FFFFFF.toInt()
        }
        private var ringShader: SweepGradient? = null

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                ringShader = SweepGradient(
                    w * 0.5f, h * 0.5f,
                    HyperAuroraShaders.AURORA_COLORS,
                    HyperAuroraShaders.AURORA_POSITIONS
                )
                ringPaint.shader = ringShader
            }
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = min(cx, cy) - 2.2f * d
            if (r <= 1f) return
            canvas.drawCircle(cx, cy, r, ringPaint)
            canvas.drawCircle(cx, cy, 2.2f * d, corePaint)
        }
    }

    /** Clean minimalist scan-text icon for the compact OCR glass pill. */
    private class OcrScanIconView(context: Context) : View(context) {
        private val d = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xEBFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * d
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val p = 1.5f * d
            val c = 3.5f * d
            // 4 tiny scan frame corners
            canvas.drawLine(p, p + c, p, p, paint)
            canvas.drawLine(p, p, p + c, p, paint)
            canvas.drawLine(w - p - c, p, w - p, p, paint)
            canvas.drawLine(w - p, p, w - p, p + c, paint)
            canvas.drawLine(p, h - p - c, p, h - p, paint)
            canvas.drawLine(p, h - p, p + c, h - p, paint)
            canvas.drawLine(w - p - c, h - p, w - p, h - p, paint)
            canvas.drawLine(w - p, h - p - c, w - p, h - p, paint)
            // Two minimalist text lines inside
            val tx1 = w * 0.30f
            val tx2 = w * 0.70f
            canvas.drawLine(tx1, h * 0.40f, tx2, h * 0.40f, paint)
            canvas.drawLine(tx1, h * 0.62f, w * 0.58f, h * 0.62f, paint)
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
