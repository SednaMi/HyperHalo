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
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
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
 * Frozen screen capture & circle-to-card canvas presented as a lifted borderless giant card
 * over a blurred and dimmed backdrop. All downstream actions route through the HyperHalo sidebar.
 *
 * Visual & motion choreography:
 * 1. Confirmation: Zero-blink full-screen freeze -> GPU water-ripple confirmation wave +
 *    brief physical bezel aura -> smooth float-back into a borderless rounded giant screen card
 *    over a hardware-blurred, dimmed backdrop.
 * 2. Giant card (`IDLE`):
 *    - Swipe/circle on the card -> 120Hz tapered pastel-iridescent ribbon trail morphing into a
 *      snapped selection box (`ScreenRegionSnapper`).
 *    - Long-press (320ms) on the giant card -> lifts the full-screen card directly under the
 *      user's finger into the sidebar (honoring the user's sidebar dock mode setting).
 *    - Tap outside on the blurred backdrop or Back gesture -> smooth exit.
 * 3. Adjusting (`ADJUSTING`): Dimmed scrim outside, 100% crisp unobstructed interior,
 *    outward-only optical aura, clean white corner L-brackets.
 *    - Corner / edge drag: smooth clamped resize.
 *    - Center drag: smoothly translates the entire selection box within the floating card.
 *    - Center long-press (320ms): organic press-charge anticipation -> lifts cropped card
 *      directly under the user's finger into the sidebar (honoring sidebar dock mode).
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
    private val onRecordRegionGif: ((screenRect: Rect) -> Unit)? = null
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
        private const val SELECTION_CORNER_DP = OverlayDesignTokens.CARD_RADIUS_DP.toFloat()
        private const val FLOATING_CARD_CORNER_DP = OverlayDesignTokens.FLOATING_STAGE_RADIUS_DP.toFloat()
        private const val BACKDROP_BLUR_RADIUS_DP = 28f
        private const val BACKDROP_DIM_MAX_ALPHA = 142
        internal const val SELECTION_SCRIM_MAX_ALPHA = 0x52
        private const val HOLD_VISUAL_DELAY_MS = 85L
        private const val LONG_PRESS_LIFT_MS = 320L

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
         * Computes the centered floating giant-card rectangle inside the full-screen canvas,
         * preserving exact bitmap aspect ratio with balanced blurred+dimmed margins on all sides.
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
            val sideMargin = max(22f * d, viewW * 0.098f)
            val topMargin = max(topInset.toFloat() + 14f * d, 42f * d)
            val bottomMargin = max(bottomInset.toFloat() + 18f * d, 32f * d)
            val availW = (viewW - sideMargin * 2f).coerceAtLeast(viewW * 0.55f)
            val availH = (viewH - topMargin - bottomMargin).coerceAtLeast(viewH * 0.45f)
            val maxCardH = min(availH, viewH * 0.805f)

            val fitW: Float
            val fitH: Float
            if (availW / maxCardH > aspect) {
                fitH = maxCardH
                fitW = fitH * aspect
            } else {
                fitW = availW
                fitH = fitW / aspect
            }
            val left = (viewW - fitW) * 0.5f
            val top = topMargin + (availH - fitH) * 0.5f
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
        internal const val CLAMP_LEFT = 1
        internal const val CLAMP_TOP = 2
        internal const val CLAMP_RIGHT = 4
        internal const val CLAMP_BOTTOM = 8
        internal const val CLAMP_MIN_WIDTH = 16
        internal const val CLAMP_MIN_HEIGHT = 32

        /**
         * Returns a bitmask of which card edges or minimum dimensions the selection currently touches,
         * enabling single-shot tactile boundary haptics during corner/edge resize and box translation.
         */
        internal fun computeSelectionClampMask(
            selLeft: Float,
            selTop: Float,
            selRight: Float,
            selBottom: Float,
            boundsLeft: Float,
            boundsTop: Float,
            boundsRight: Float,
            boundsBottom: Float,
            minSizePx: Float = 0f,
            eps: Float = 0.75f
        ): Int {
            var mask = 0
            if (selLeft <= boundsLeft + eps) mask = mask or CLAMP_LEFT
            if (selTop <= boundsTop + eps) mask = mask or CLAMP_TOP
            if (selRight >= boundsRight - eps) mask = mask or CLAMP_RIGHT
            if (selBottom >= boundsBottom - eps) mask = mask or CLAMP_BOTTOM
            if (minSizePx > 0f) {
                if ((selRight - selLeft) <= minSizePx + eps) mask = mask or CLAMP_MIN_WIDTH
                if ((selBottom - selTop) <= minSizePx + eps) mask = mask or CLAMP_MIN_HEIGHT
            }
            return mask
        }

        internal fun computeRecordGifPillRect(
            selLeft: Float,
            selTop: Float,
            selRight: Float,
            selBottom: Float,
            boundsTop: Float,
            boundsBottom: Float,
            boundsLeft: Float,
            boundsRight: Float,
            density: Float
        ): FloatRect {
            val d = density.coerceAtLeast(1f)
            val pillW = 88f * d
            val pillH = 32f * d
            val gap = 12f * d
            val pad = 8f * d
            val cx = (selLeft + selRight) * 0.5f
            val left = (cx - pillW * 0.5f).coerceIn(
                boundsLeft + pad,
                (boundsRight - pad - pillW).coerceAtLeast(boundsLeft + pad)
            )
            val preferTop = selBottom + gap
            val top = if (preferTop + pillH <= boundsBottom - pad) {
                preferTop
            } else {
                (selTop - gap - pillH).coerceAtLeast(boundsTop + pad)
            }
            return FloatRect(left, top, left + pillW, top + pillH)
        }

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
    private var backdropBlurView: ImageView? = null
    private var sourceBitmap: Bitmap? = null
    private var cropView: HaloCropOverlayView? = null
    private var backInvokedCallback: Any? = null
    private var dismissing: Boolean = false
    @Volatile
    private var loadingBitmap: Boolean = false
    private var savingCropInFlight: Boolean = false

    val isShowing: Boolean
        get() = loadingBitmap || dialog?.isShowing == true

    private fun dpF(v: Float): Float = v * density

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
        OverlayDesignTokens.performHaptic(view, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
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
        loadingBitmap = true
        Thread({
            val bmp = runCatching { BitmapFactory.decodeFile(imagePath) }.getOrNull()
            mainHandler.post {
                loadingBitmap = false
                if (dismissing) {
                    if (bmp != null && !bmp.isRecycled) runCatching { bmp.recycle() }
                    return@post
                }
                if (bmp == null) {
                    onDismissed()
                    return@post
                }
                if (!attachAndShowWithBitmap(bmp)) {
                    onDismissed()
                }
            }
        }, "HyperHalo-RegionDecode").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun attachAndShowWithBitmap(bmp: Bitmap): Boolean {
        sourceBitmap = bmp

        val safeMetrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val physicalCornerPx = resolveCornerRadiusPx()

        val root = BackAwareFrameLayout(appContext) {
            dismissAnimated(notifyDismissed = true)
        }.apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            alpha = 1f
        }
        rootLayout = root

        val blurView = ImageView(appContext).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_XY
            setImageBitmap(bmp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val radiusPx = dpF(BACKDROP_BLUR_RADIUS_DP)
                setRenderEffect(
                    RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
                )
            }
        }
        backdropBlurView = blurView
        root.addView(blurView)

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
            backdropBlurView?.setImageDrawable(null)
            backdropBlurView = null
            cropView = null
            rootLayout = null
            if (!bmp.isRecycled) bmp.recycle()
            sourceBitmap = null
            return false
        }
        dialog = dlg
        scheduleEntranceWhenLaidOut(view)
        return true
    }

    private fun scheduleEntranceWhenLaidOut(view: HaloCropOverlayView) {
        var started = false
        var layoutListener: View.OnLayoutChangeListener? = null
        val startOnce = {
            if (!started && !dismissing && cropView === view) {
                started = true
                layoutListener?.let { view.removeOnLayoutChangeListener(it) }
                layoutListener = null
                view.postOnAnimation {
                    if (!dismissing && cropView === view) {
                        triggerStrongHaptic(view)
                        view.startEntranceChoreography()
                    }
                }
            }
        }
        if (view.isAttachedToWindow && view.width > 0 && view.height > 0) {
            startOnce()
            return
        }
        layoutListener = View.OnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            if (v.isAttachedToWindow && (right - left) > 0 && (bottom - top) > 0) {
                startOnce()
            }
        }
        view.addOnLayoutChangeListener(layoutListener)
        view.postDelayed({ startOnce() }, 120L)
    }

    internal fun dismissAnimatedFromBack() {
        dismissAnimated(notifyDismissed = true)
    }

    private fun dismissAnimated(notifyDismissed: Boolean) {
        if (dismissing) return
        dismissing = true
        cropView?.stopAnimators()
        val view = cropView
        val root = rootLayout
        if (root == null || view == null) {
            dismissImmediate()
            if (notifyDismissed) onDismissed()
            return
        }
        view.animateExitToFullscreen {
            dismissImmediate()
            if (notifyDismissed) onDismissed()
        }
    }

    fun dismissImmediate() {
        dismissing = true
        loadingBitmap = false
        cropView?.stopAnimators()
        rootLayout?.animate()?.cancel()
        val dlg = dialog
        dialog = null
        (rootLayout as? BackAwareFrameLayout)?.unregisterBackCallback()
        backInvokedCallback = null
        backdropBlurView?.setImageDrawable(null)
        backdropBlurView = null
        cropView = null
        rootLayout = null
        if (dlg != null) {
            runCatching { dlg.dismiss() }
        }
        val bmp = sourceBitmap
        sourceBitmap = null
        if (!savingCropInFlight && bmp != null && !bmp.isRecycled) {
            runCatching { bmp.recycle() }
        }
    }

    private fun saveCroppedBitmap(
        bmp: Bitmap,
        selection: RectF,
        canvasRect: FloatRect,
        viewW: Int,
        viewH: Int
    ): Pair<String, Rect>? {
        if (bmp.isRecycled) return null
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
            val isFullBitmap = cropBounds.left == 0 &&
                cropBounds.top == 0 &&
                cropBounds.right == bmp.width &&
                cropBounds.bottom == bmp.height
            val toSave = if (isFullBitmap) {
                bmp
            } else {
                Bitmap.createBitmap(
                    bmp,
                    cropBounds.left,
                    cropBounds.top,
                    cropBounds.right - cropBounds.left,
                    cropBounds.bottom - cropBounds.top
                ).also { cropped = it }
            }
            FileOutputStream(dst).use { fos ->
                toSave.compress(Bitmap.CompressFormat.JPEG, 96, fos)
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
        cropView?.stopAnimators()
        val bmp = sourceBitmap
        if (bmp == null || bmp.isRecycled) {
            dismissImmediate()
            onDismissed()
            return
        }
        val selectionCopy = RectF(selection)
        val canvasCopy = canvasRect.copy()
        dialog?.window?.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        )
        savingCropInFlight = true
        Thread({
            val result = saveCroppedBitmap(bmp, selectionCopy, canvasCopy, viewW, viewH)
            mainHandler.post {
                savingCropInFlight = false
                if (sourceBitmap !== bmp) {
                    if (!bmp.isRecycled) runCatching { bmp.recycle() }
                    return@post
                }
                if (result == null) {
                    dismissImmediate()
                    onDismissed()
                    return@post
                }
                val (croppedPath, screenRect) = result
                onRegionCropped(croppedPath, screenRect, liveDrag, touchX, touchY)
                val root = rootLayout
                if (root != null && !OverlayDesignTokens.isReducedMotion()) {
                    root.animate().cancel()
                    root.animate()
                        .setStartDelay(0L)
                        .alpha(0f)
                        .setDuration(OverlayDesignTokens.CARD_EXIT_MS)
                        .setInterpolator(OverlayDesignTokens.effectsExitInterpolator())
                        .withEndAction { dismissImmediate() }
                        .start()
                } else {
                    dismissImmediate()
                }
            }
        }, "HyperHalo-RegionSave").apply {
            isDaemon = true
            start()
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
        private val gifPillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xD11B1D24.toInt()
        }
        private val gifPillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(0.75f)
            color = 0x55FFFFFF
        }
        private val gifPillDotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFFF453A.toInt()
        }
        private val gifPillDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFFF453A.toInt()
        }
        private val gifPillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF5FFFFFF.toInt()
            textSize = dpF(12.5f)
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val sizeBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xC814171F.toInt()
        }
        private val sizeBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(0.75f)
            color = 0x48FFFFFF
        }
        private val sizeBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF5FFFFFF.toInt()
            textSize = dpF(11f)
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
        }
        private val sizeBadgeRect = RectF()
        private var sizeBadgeAlpha = 0f
        private var sizeBadgeAnimator: ValueAnimator? = null
        private var cachedSizeBadgeW = -1
        private var cachedSizeBadgeH = -1
        private var cachedSizeBadgeLabel = ""
        private var cachedSizeBadgeTextW = 0f
        private var lastBoundaryClampMask = 0
        private val recordGifPillRect = RectF()
        private var recordGifPillVisible = false
        private var recordGifPillDown = false
        private var gifPillPressFrac = 0f
        private var gifPillPressAnimator: ValueAnimator? = null
        private var grabbedCornerHandle = SelectionHandle.OUTSIDE
        private var handleGrabFrac = 0f
        private var handleGrabAnimator: ValueAnimator? = null

        // API 31-32 fallback paints
        private val fallbackAuraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val fallbackRippleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val fallbackBezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        // AGSL GPU Shaders (API 33+)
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
        private val ribbonWidePath = Path()
        private val ribbonMidPath = Path()
        private val ribbonCorePath = Path()
        private val handlePath = Path()
        private val bezelRect = RectF()
        private val fallbackAuraWidths = floatArrayOf(dpF(34f), dpF(22f), dpF(13f), dpF(6f))
        private val fallbackAuraAlphas = floatArrayOf(30f, 60f, 108f, 165f)
        private val fallbackBezelWidths = floatArrayOf(dpF(34f), dpF(20f), dpF(10f), dpF(3.5f))
        private val fallbackBezelAlphas = floatArrayOf(34f, 76f, 145f, 225f)
        private var spineXBuf = FloatArray(128)
        private var spineYBuf = FloatArray(128)
        private var spineNxBuf = FloatArray(128)
        private var spineNyBuf = FloatArray(128)
        private var spineHeadTx = 1f
        private var spineHeadTy = 0f
        private var cachedRibbonCount = -1
        private var cachedRibbonFirstX = Float.NaN
        private var cachedRibbonFirstY = Float.NaN
        private var cachedRibbonLastX = Float.NaN
        private var cachedRibbonLastY = Float.NaN
        private var cachedRibbonTailW = -1f
        private var cachedRibbonHeadW = -1f
        private var cachedPillSelL = Float.NaN
        private var cachedPillSelT = Float.NaN
        private var cachedPillSelR = Float.NaN
        private var cachedPillSelB = Float.NaN
        private var cachedPillBoundsT = Float.NaN
        private var cachedPillBoundsB = Float.NaN
        private var cachedPillBoundsL = Float.NaN
        private var cachedPillBoundsR = Float.NaN

        private var targetCanvasRect = FloatRect(0f, 0f, 0f, 0f)
        private val displayCardRect = RectF()
        private val effectiveCardRect = RectF()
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
        private var idlePendingDraw = false
        private var idleHoldFired = false
        private var edgeDownSide: Int = 0
        private var edgeSwipeTriggered: Boolean = false
        private val edgeZonePx: Float = dpF(32f)
        private val edgeSwipeThresholdPx: Float = dpF(28f)
        private val cardEdgeMarginPx: Float = dpF(20f)
        private val fallbackWavePath = Path()

        // Choreography & animation state
        private var floatProgress = 0f          // 0 = full screen, 1 = floating giant card
        private var rippleProgress = 0f         // 0..1 confirmation water ripple
        private var rippleActive = false
        private var bezelAuraIntensity = 0f     // Brief entrance confirmation bezel flare
        private var shaderTimeSec = 0f
        private var morphFrac = 1f              // 0..1 stroke-to-box liquid morph
        private var selectionAlpha = 0f         // 0..1 selection scrim & box opacity
        private var trailFadeAlpha = 1f
        private var holdChargeFrac = 0f         // 0..1 selection long-press lift anticipation
        private var idleHoldChargeFrac = 0f     // 0..1 giant-card long-press lift anticipation
        private var moveBoostFrac = 0f          // 0..1 subtle aura lift when dragging box
        private var tapPulseFrac = 0f           // 0..1 gentle pulse on brief center tap
        private var idleTapPulseFrac = 0f       // 0..1 gentle pulse on brief giant-card tap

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
        private var idleHoldChargeAnimator: ValueAnimator? = null
        private var moveBoostAnimator: ValueAnimator? = null
        private var tapPulseAnimator: ValueAnimator? = null
        private var idleTapPulseAnimator: ValueAnimator? = null

        private var holdVisualRunnable: Runnable? = null
        private var holdConfirmRunnable: Runnable? = null

        private var ribbonShader: SweepGradient? = null
        private val shaderMatrix = Matrix()
        private var ribbonShaderKey = 0L

        init {
            setLayerType(LAYER_TYPE_NONE, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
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

        private fun stopAmbientClockIfIdle() {
            if (!rippleActive &&
                bezelAuraIntensity <= 0.005f &&
                state == CanvasState.IDLE &&
                strokePoints.isEmpty() &&
                selectionAlpha <= 0.01f &&
                idleHoldChargeFrac <= 0.005f
            ) {
                ambientTimeAnimator?.cancel()
                ambientTimeAnimator = null
            }
        }

        fun startEntranceChoreography() {
            if (OverlayDesignTokens.isReducedMotion()) {
                stopAnimators()
                rippleActive = false
                rippleProgress = 1f
                bezelAuraIntensity = 0f
                floatProgress = 1f
                updateDisplayCardRect()
                invalidate()
                return
            }
            ensureAmbientClock()

            // 1. Water-ripple confirmation wave sweeping bottom-to-top across full screen
            rippleActive = true
            rippleProgress = 0f
            entranceRippleAnimator?.cancel()
            entranceRippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 520L
                interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                addUpdateListener { a ->
                    rippleProgress = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (entranceRippleAnimator === animation) entranceRippleAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (entranceRippleAnimator === animation) entranceRippleAnimator = null
                        if (cancelled) return
                        rippleActive = false
                        rippleProgress = 1f
                        invalidate()
                        stopAmbientClockIfIdle()
                    }
                })
                start()
            }

            // 2. Brief full-screen confirmation bezel flare -> soft dissolve
            if (showAmbientEdgeBezel) {
                bezelAuraIntensity = 0.62f
                bezelFadeAnimator?.cancel()
                bezelFadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 660L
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
                    addListener(object : AnimatorListenerAdapter() {
                        private var cancelled = false
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                            if (bezelFadeAnimator === animation) bezelFadeAnimator = null
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (bezelFadeAnimator === animation) bezelFadeAnimator = null
                            if (cancelled) return
                            bezelAuraIntensity = 0f
                            invalidate()
                            stopAmbientClockIfIdle()
                        }
                    })
                    start()
                }
            }

            // 3. Smooth float-back into the centered borderless giant card over blurred+dimmed backdrop
            entranceFloatAnimator?.cancel()
            entranceFloatAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = 130L
                duration = 310L
                interpolator = OverlayDesignTokens.spatialStandardSpring()
                addUpdateListener { a ->
                    floatProgress = a.animatedValue as Float
                    updateDisplayCardRect()
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        if (entranceFloatAnimator === animation) entranceFloatAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (entranceFloatAnimator === animation) entranceFloatAnimator = null
                    }
                })
                start()
            }
        }

        fun animateExitToFullscreen(onEnd: () -> Unit) {
            stopAnimators()
            if (OverlayDesignTokens.isReducedMotion()) {
                onEnd()
                return
            }
            val startFloat = floatProgress
            val startSel = selectionAlpha
            val root = rootLayout
            exitAnimator?.cancel()
            exitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = OverlayDesignTokens.PANEL_EXIT_MS
                interpolator = OverlayDesignTokens.effectsExitInterpolator()
                addUpdateListener { a ->
                    val t = a.animatedValue as Float
                    floatProgress = lerp(startFloat, 0f, t)
                    selectionAlpha = startSel * (1f - t)
                    val fadeT = ((t - 0.40f) / 0.60f).coerceIn(0f, 1f)
                    root?.alpha = 1f - fadeT
                    updateDisplayCardRect()
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (exitAnimator === animation) exitAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (exitAnimator === animation) exitAnimator = null
                        if (!cancelled) onEnd()
                    }
                })
                start()
            }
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
            idleHoldChargeAnimator?.cancel()
            idleHoldChargeAnimator = null
            moveBoostAnimator?.cancel()
            moveBoostAnimator = null
            gifPillPressAnimator?.cancel()
            gifPillPressAnimator = null
            handleGrabAnimator?.cancel()
            handleGrabAnimator = null
            sizeBadgeAnimator?.cancel()
            sizeBadgeAnimator = null
            sizeBadgeAlpha = 0f
            lastBoundaryClampMask = 0
            tapPulseAnimator?.cancel()
            tapPulseAnimator = null
            idleTapPulseAnimator?.cancel()
            idleTapPulseAnimator = null
            rippleActive = false
            bezelAuraIntensity = 0f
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

        private fun ensureSpineCapacity(required: Int) {
            if (required <= spineXBuf.size) return
            var nextCap = spineXBuf.size
            while (nextCap < required) nextCap *= 2
            spineXBuf = spineXBuf.copyOf(nextCap)
            spineYBuf = spineYBuf.copyOf(nextCap)
            spineNxBuf = FloatArray(nextCap)
            spineNyBuf = FloatArray(nextCap)
        }

        private fun rebuildRibbonPathsIfNeeded(
            points: List<Pair<Float, Float>>,
            tailW: Float,
            headW: Float,
            stepPx: Float
        ) {
            val count = points.size
            val first = points[0]
            val last = points[count - 1]
            if (count == cachedRibbonCount &&
                first.first == cachedRibbonFirstX &&
                first.second == cachedRibbonFirstY &&
                last.first == cachedRibbonLastX &&
                last.second == cachedRibbonLastY &&
                tailW == cachedRibbonTailW &&
                headW == cachedRibbonHeadW
            ) {
                return
            }
            cachedRibbonCount = count
            cachedRibbonFirstX = first.first
            cachedRibbonFirstY = first.second
            cachedRibbonLastX = last.first
            cachedRibbonLastY = last.second
            cachedRibbonTailW = tailW
            cachedRibbonHeadW = headW

            val safeStep = stepPx.coerceAtLeast(1f)
            var n = 0
            ensureSpineCapacity(count * 4 + 8)
            spineXBuf[n] = first.first
            spineYBuf[n] = first.second
            n++
            for (i in 1 until count - 1) {
                val p0x = if (i == 1) points[0].first else (points[i - 1].first + points[i].first) * 0.5f
                val p0y = if (i == 1) points[0].second else (points[i - 1].second + points[i].second) * 0.5f
                val cx = points[i].first
                val cy = points[i].second
                val p2x = (points[i].first + points[i + 1].first) * 0.5f
                val p2y = (points[i].second + points[i + 1].second) * 0.5f
                val approxLen = hypot(cx - p0x, cy - p0y) + hypot(p2x - cx, p2y - cy)
                val segs = (approxLen / safeStep).roundToInt().coerceIn(2, 10)
                ensureSpineCapacity(n + segs + 2)
                for (k in 1..segs) {
                    val t = k.toFloat() / segs.toFloat()
                    val omt = 1f - t
                    spineXBuf[n] = omt * omt * p0x + 2f * omt * t * cx + t * t * p2x
                    spineYBuf[n] = omt * omt * p0y + 2f * omt * t * cy + t * t * p2y
                    n++
                }
            }
            ensureSpineCapacity(n + 1)
            spineXBuf[n] = last.first
            spineYBuf[n] = last.second
            n++
            if (n < 2) {
                ribbonWidePath.rewind()
                ribbonMidPath.rewind()
                ribbonCorePath.rewind()
                return
            }

            var lastNx = 0f
            var lastNy = -1f
            var headTx = 1f
            var headTy = 0f
            for (i in 0 until n) {
                val prev = (i - 1).coerceAtLeast(0)
                val next = (i + 1).coerceAtMost(n - 1)
                val dx = spineXBuf[next] - spineXBuf[prev]
                val dy = spineYBuf[next] - spineYBuf[prev]
                val len = hypot(dx, dy)
                if (len > 0.001f) {
                    val tx = dx / len
                    val ty = dy / len
                    lastNx = -ty
                    lastNy = tx
                    if (i == n - 1) {
                        headTx = tx
                        headTy = ty
                    }
                }
                spineNxBuf[i] = lastNx
                spineNyBuf[i] = lastNy
            }
            spineHeadTx = headTx
            spineHeadTy = headTy

            fillRibbonPath(ribbonWidePath, n, tailW * 2.35f, headW * 2.15f)
            fillRibbonPath(ribbonMidPath, n, tailW * 1.28f, headW * 1.18f)
            fillRibbonPath(ribbonCorePath, n, tailW * 0.56f, headW * 0.58f)
        }

        private fun fillRibbonPath(target: Path, n: Int, tailHalfW: Float, headHalfW: Float) {
            target.rewind()
            val denom = (n - 1).toFloat()
            val lastIdx = n - 1
            for (i in 0 until n) {
                val eased = (i / denom).toDouble().pow(0.68).toFloat()
                val halfW = (tailHalfW + (headHalfW - tailHalfW) * eased).coerceAtLeast(0.5f)
                val px = spineXBuf[i] + spineNxBuf[i] * halfW
                val py = spineYBuf[i] + spineNyBuf[i] * halfW
                if (i == 0) target.moveTo(px, py) else target.lineTo(px, py)
            }
            val hx = spineXBuf[lastIdx]
            val hy = spineYBuf[lastIdx]
            val hr = headHalfW.coerceAtLeast(0.5f)
            val lastNx = spineNxBuf[lastIdx]
            val lastNy = spineNyBuf[lastIdx]
            val baseAngle = Math.atan2(lastNy.toDouble(), lastNx.toDouble())
            val headCross = lastNx * spineHeadTy - lastNy * spineHeadTx
            val dir = if (headCross >= 0f) 1.0 else -1.0
            val capSteps = 6
            for (k in 1..capSteps) {
                val frac = k.toDouble() / (capSteps + 1).toDouble()
                val ang = baseAngle + dir * Math.PI * frac
                target.lineTo(
                    (hx + cos(ang) * hr).toFloat(),
                    (hy + sin(ang) * hr).toFloat()
                )
            }
            for (i in lastIdx downTo 0) {
                val eased = (i / denom).toDouble().pow(0.68).toFloat()
                val halfW = (tailHalfW + (headHalfW - tailHalfW) * eased).coerceAtLeast(0.5f)
                target.lineTo(
                    spineXBuf[i] - spineNxBuf[i] * halfW,
                    spineYBuf[i] - spineNyBuf[i] * halfW
                )
            }
            target.close()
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
                rebuildRibbonPathsIfNeeded(strokePoints, tailW, headW, stepPx)
                if (!ribbonWidePath.isEmpty) {
                    ribbonWidePaint.alpha = (54 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonWidePath, ribbonWidePaint)
                }
                if (!ribbonMidPath.isEmpty) {
                    ribbonMidPaint.alpha = (182 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonMidPath, ribbonMidPaint)
                }
                if (!ribbonCorePath.isEmpty) {
                    ribbonCorePaint.alpha = (232 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonCorePath, ribbonCorePaint)
                    ribbonPearlPaint.alpha = (118 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonCorePath, ribbonPearlPaint)
                }
            } else {
                val head = strokePoints[0]
                ribbonWidePaint.alpha = (85 * alphaScale).roundToInt().coerceIn(0, 255)
                ribbonMidPaint.alpha = (195 * alphaScale).roundToInt().coerceIn(0, 255)
                canvas.drawCircle(head.first, head.second, headW * 1.6f, ribbonWidePaint)
                canvas.drawCircle(head.first, head.second, headW * 0.85f, ribbonMidPaint)
            }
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
            val widths = fallbackAuraWidths
            val alphas = fallbackAuraAlphas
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
                val boost = if (grabbedCornerHandle == which) handleGrabFrac else 0f
                val localArm = min(dpF(18f + 3f * boost), min(rect.width(), rect.height()) * 0.30f)
                val localCornerR = min(radius, localArm * 0.92f)
                handlePath.rewind()
                when (which) {
                    SelectionHandle.TOP_LEFT -> {
                        handlePath.moveTo(l, t + localArm)
                        handlePath.lineTo(l, t + localCornerR)
                        handlePath.quadTo(l, t, l + localCornerR, t)
                        handlePath.lineTo(l + localArm, t)
                    }
                    SelectionHandle.TOP_RIGHT -> {
                        handlePath.moveTo(r - localArm, t)
                        handlePath.lineTo(r - localCornerR, t)
                        handlePath.quadTo(r, t, r, t + localCornerR)
                        handlePath.lineTo(r, t + localArm)
                    }
                    SelectionHandle.BOTTOM_RIGHT -> {
                        handlePath.moveTo(r, b - localArm)
                        handlePath.lineTo(r, b - localCornerR)
                        handlePath.quadTo(r, b, r - localCornerR, b)
                        handlePath.lineTo(r - localArm, b)
                    }
                    SelectionHandle.BOTTOM_LEFT -> {
                        handlePath.moveTo(l + localArm, b)
                        handlePath.lineTo(l + localCornerR, b)
                        handlePath.quadTo(l, b, l, b - localCornerR)
                        handlePath.lineTo(l, b - localArm)
                    }
                    else -> drawPathFn(handlePath)
                }
                cornerShadowPaint.strokeWidth = dpF(5.2f + 1.6f * boost)
                cornerHandlePaint.strokeWidth = dpF(3.7f + 1.4f * boost)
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
            val rippleY = if (rippleActive) (1.08f - rippleProgress * 1.26f).coerceIn(-0.2f, 1.10f) else -1f
            val rippleBoost = if (rippleActive) (sin(rippleProgress * Math.PI).toFloat().coerceIn(0f, 1f) * 1.05f).coerceIn(0f, 1f) else 0f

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
            bezelRect.set(inset, inset, w - inset, h - inset)
            val r = physicalCornerPx.coerceIn(0f, min(w, h) * 0.5f)
            val widths = fallbackBezelWidths
            val alphas = fallbackBezelAlphas
            for (i in widths.indices) {
                fallbackBezelPaint.strokeWidth = widths[i]
                fallbackBezelPaint.alpha = (alphas[i] * bezelAuraIntensity).roundToInt().coerceIn(0, 255)
                canvas.drawRoundRect(bezelRect, r, r, fallbackBezelPaint)
            }
        }

        private fun drawFallbackWaterRipple(canvas: Canvas, cardRect: RectF) {
            val p = rippleProgress.coerceIn(0f, 1f)
            val centerY = cardRect.top + cardRect.height() * lerp(1.08f, -0.18f, p)
            val edgeY = centerY + cardRect.height() * 0.085f
            val env = sin(p * Math.PI).toFloat().coerceIn(0f, 1f)
            fallbackWavePath.rewind()
            fallbackWavePath.moveTo(cardRect.left, edgeY)
            fallbackWavePath.quadTo(cardRect.centerX(), centerY, cardRect.right, edgeY)
            val s = updateRibbonShader(cardRect.centerX(), centerY, shaderTimeSec * 55f)
            fallbackRippleRingPaint.shader = s
            fallbackRippleRingPaint.strokeCap = Paint.Cap.ROUND
            fallbackRippleRingPaint.strokeWidth = dpF(42f)
            fallbackRippleRingPaint.alpha = (76 * env).roundToInt().coerceIn(0, 255)
            canvas.drawPath(fallbackWavePath, fallbackRippleRingPaint)
            fallbackRippleRingPaint.strokeWidth = dpF(14f)
            fallbackRippleRingPaint.alpha = (150 * env).roundToInt().coerceIn(0, 255)
            canvas.drawPath(fallbackWavePath, fallbackRippleRingPaint)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            if (displayCardRect.width() <= 1f) updateDisplayCardRect()

            // 1. Clean dark dim scrim over the GPU-blurred full-screen backdrop
            val dimAlpha = (BACKDROP_DIM_MAX_ALPHA * floatProgress.coerceIn(0f, 1f))
                .roundToInt().coerceIn(0, 255)
            if (dimAlpha > 0) {
                canvas.drawColor(Color.argb(dimAlpha, 0, 0, 0))
            }

            val cardR = currentCardCornerRadius()

            // Compute borderless lifted giant-card rect (subtle press-charge scale when holding full card)
            val cardScale = 1f -
                0.032f * idleHoldChargeFrac +
                0.010f * sin(idleTapPulseFrac * Math.PI).toFloat()
            if (abs(cardScale - 1f) > 0.0005f) {
                val cx = displayCardRect.centerX()
                val cy = displayCardRect.centerY()
                val hw = displayCardRect.width() * 0.5f * cardScale
                val hh = displayCardRect.height() * 0.5f * cardScale
                effectiveCardRect.set(cx - hw, cy - hh, cx + hw, cy + hh)
            } else {
                effectiveCardRect.set(displayCardRect)
            }

            // 2. Frozen screenshot clipped cleanly into the borderless rounded giant card
            cardClipPath.rewind()
            cardClipPath.addRoundRect(effectiveCardRect, cardR, cardR, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(cardClipPath)

            if (!bitmap.isRecycled) {
                var drewWithRippleShader = false
                if (rippleActive &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    canvas.isHardwareAccelerated &&
                    w > 1f && h > 1f &&
                    effectiveCardRect.width() > 1f && effectiveCardRect.height() > 1f
                ) {
                    val rs = waterRippleShader as? RuntimeShader
                    val bs = bitmapShader
                    if (rs != null && bs != null) {
                        drewWithRippleShader = runCatching {
                            bitmapMatrix.setRectToRect(bitmapSrcRect, effectiveCardRect, Matrix.ScaleToFit.FILL)
                            bs.setLocalMatrix(bitmapMatrix)
                            rs.setInputShader("uContent", bs)
                            rs.setFloatUniform("uResolution", w, h)
                            rs.setFloatUniform("uOrigin", effectiveCardRect.centerX(), effectiveCardRect.bottom - dpF(6f))
                            rs.setFloatUniform("uProgress", rippleProgress)
                            rs.setFloatUniform("uAmplitude", dpF(26f))
                            rs.setFloatUniform("uTime", shaderTimeSec)
                            rippleBitmapPaint.shader = rs
                            canvas.drawRect(effectiveCardRect, rippleBitmapPaint)
                            true
                        }.getOrDefault(false)
                    }
                }
                if (!drewWithRippleShader) {
                    canvas.drawBitmap(bitmap, null, effectiveCardRect, imgPaint)
                    if (rippleActive) {
                        drawFallbackWaterRipple(canvas, effectiveCardRect)
                    }
                }
            }

            // 2a-e. Selection Scrim, Outward-Only Aura, White Corner Brackets & Hold Charge
            if (selectionAlpha > 0.01f && selectionRect.width() > 2f && selectionRect.height() > 2f) {
                val mf = morphFrac
                val rawL = lerp(morphStartRect.left, selectionRect.left, mf)
                val rawT = lerp(morphStartRect.top, selectionRect.top, mf)
                val rawR = lerp(morphStartRect.right, selectionRect.right, mf)
                val rawB = lerp(morphStartRect.bottom, selectionRect.bottom, mf)

                // Organic breathing scale during center long-press lift anticipation + subtle drag lift
                val pressScale = 1f - 0.038f * holdChargeFrac +
                    0.014f * sin(tapPulseFrac * Math.PI).toFloat() +
                    0.015f * moveBoostFrac
                val cx = (rawL + rawR) * 0.5f
                val cy = (rawT + rawB) * 0.5f
                val hw = (rawR - rawL) * 0.5f * pressScale
                val hh = (rawB - rawT) * 0.5f * pressScale
                activeSelRect.set(cx - hw, cy - hh, cx + hw, cy + hh)

                val corner = dpF(SELECTION_CORNER_DP)
                val r = min(corner, min(activeSelRect.width(), activeSelRect.height()) * 0.5f)

                // Dimmed cool scrim strictly outside the clear selection cutout.
                // Re-apply EVEN_ODD after rewind() (SkPath::rewind resets fillType to WINDING)
                // and use CCW for the inner hole so both fill rules leave the interior 100% unobstructed.
                scrimPaint.alpha = (SELECTION_SCRIM_MAX_ALPHA * selectionAlpha).roundToInt().coerceIn(0, 255)
                scrimPath.rewind()
                scrimPath.fillType = Path.FillType.EVEN_ODD
                scrimPath.addRect(effectiveCardRect, Path.Direction.CW)
                scrimPath.addRoundRect(activeSelRect, r, r, Path.Direction.CCW)
                canvas.drawPath(scrimPath, scrimPaint)

                // Outward-only iridescent aura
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

                // Four clean white rounded corner L-brackets
                drawXiaomiCornerBrackets(canvas, activeSelRect, r, selectionAlpha)

                // Crisp transient pixel-dimension pill ONLY while actively resizing (zero resting clutter)
                if (sizeBadgeAlpha > 0.02f && !bitmap.isRecycled) {
                    val cropDims = computeCropBoundsFromCanvas(
                        selLeft = activeSelRect.left,
                        selTop = activeSelRect.top,
                        selRight = activeSelRect.right,
                        selBottom = activeSelRect.bottom,
                        canvasRect = targetCanvasRect,
                        bitmapWidth = bitmap.width,
                        bitmapHeight = bitmap.height,
                        minCropPx = 1
                    )
                    if (cropDims != null) {
                        val bw = cropDims.right - cropDims.left
                        val bh = cropDims.bottom - cropDims.top
                        if (bw != cachedSizeBadgeW || bh != cachedSizeBadgeH) {
                            cachedSizeBadgeW = bw
                            cachedSizeBadgeH = bh
                            cachedSizeBadgeLabel = "$bw × $bh"
                            cachedSizeBadgeTextW = sizeBadgeTextPaint.measureText(cachedSizeBadgeLabel)
                        }
                        val badgeAlpha = (sizeBadgeAlpha * selectionAlpha).coerceIn(0f, 1f)
                        val padH = dpF(9f)
                        val badgeW = (cachedSizeBadgeTextW + padH * 2f).coerceAtLeast(dpF(58f))
                        val badgeH = dpF(22f)
                        val gap = dpF(8f)
                        val badgeL = (activeSelRect.centerX() - badgeW * 0.5f).coerceIn(
                            effectiveCardRect.left + dpF(6f),
                            (effectiveCardRect.right - dpF(6f) - badgeW).coerceAtLeast(effectiveCardRect.left + dpF(6f))
                        )
                        val aboveTop = activeSelRect.top - gap - badgeH
                        val badgeT = if (aboveTop >= effectiveCardRect.top + dpF(6f)) {
                            aboveTop
                        } else {
                            (activeSelRect.top + dpF(8f)).coerceAtMost(
                                (activeSelRect.bottom - badgeH - dpF(6f)).coerceAtLeast(effectiveCardRect.top + dpF(6f))
                            )
                        }
                        sizeBadgeRect.set(badgeL, badgeT, badgeL + badgeW, badgeT + badgeH)
                        val badgeR = badgeH * 0.5f
                        sizeBadgeBgPaint.alpha = (200 * badgeAlpha).roundToInt().coerceIn(0, 255)
                        sizeBadgeStrokePaint.alpha = (72 * badgeAlpha).roundToInt().coerceIn(0, 255)
                        sizeBadgeTextPaint.alpha = (245 * badgeAlpha).roundToInt().coerceIn(0, 255)
                        canvas.drawRoundRect(sizeBadgeRect, badgeR, badgeR, sizeBadgeBgPaint)
                        canvas.drawRoundRect(sizeBadgeRect, badgeR, badgeR, sizeBadgeStrokePaint)
                        val fm = sizeBadgeTextPaint.fontMetrics
                        val ty = sizeBadgeRect.centerY() - (fm.ascent + fm.descent) * 0.5f
                        canvas.drawText(cachedSizeBadgeLabel, sizeBadgeRect.centerX(), ty, sizeBadgeTextPaint)
                    }
                }

                // Sleek "录为 GIF" action pill anchored outside selection cutout (never covers image interior)
                if (onRecordRegionGif != null && selectionAlpha > 0.25f) {
                    if (activeSelRect.left != cachedPillSelL ||
                        activeSelRect.top != cachedPillSelT ||
                        activeSelRect.right != cachedPillSelR ||
                        activeSelRect.bottom != cachedPillSelB ||
                        effectiveCardRect.top != cachedPillBoundsT ||
                        effectiveCardRect.bottom != cachedPillBoundsB ||
                        effectiveCardRect.left != cachedPillBoundsL ||
                        effectiveCardRect.right != cachedPillBoundsR
                    ) {
                        val pill = computeRecordGifPillRect(
                            selLeft = activeSelRect.left,
                            selTop = activeSelRect.top,
                            selRight = activeSelRect.right,
                            selBottom = activeSelRect.bottom,
                            boundsTop = effectiveCardRect.top,
                            boundsBottom = effectiveCardRect.bottom,
                            boundsLeft = effectiveCardRect.left,
                            boundsRight = effectiveCardRect.right,
                            density = density
                        )
                        recordGifPillRect.set(pill.left, pill.top, pill.right, pill.bottom)
                        cachedPillSelL = activeSelRect.left
                        cachedPillSelT = activeSelRect.top
                        cachedPillSelR = activeSelRect.right
                        cachedPillSelB = activeSelRect.bottom
                        cachedPillBoundsT = effectiveCardRect.top
                        cachedPillBoundsB = effectiveCardRect.bottom
                        cachedPillBoundsL = effectiveCardRect.left
                        cachedPillBoundsR = effectiveCardRect.right
                    }
                    recordGifPillVisible = true
                    val pAlpha = (selectionAlpha * 255f).roundToInt().coerceIn(0, 255)
                    val pCorner = recordGifPillRect.height() * 0.5f
                    val pillScale = 1f - 0.08f * gifPillPressFrac
                    val dotBreath = 0.55f + 0.45f * (0.5f + 0.5f * sin(shaderTimeSec * 3.8f))
                    canvas.save()
                    if (abs(pillScale - 1f) > 0.001f) {
                        canvas.scale(pillScale, pillScale, recordGifPillRect.centerX(), recordGifPillRect.centerY())
                    }
                    gifPillBgPaint.alpha = (pAlpha * 0.84f).roundToInt()
                    gifPillStrokePaint.alpha = (pAlpha * 0.34f).roundToInt()
                    gifPillDotHaloPaint.alpha = (pAlpha * 0.28f * dotBreath).roundToInt().coerceIn(0, 255)
                    gifPillDotPaint.alpha = (pAlpha * (0.65f + 0.35f * dotBreath)).roundToInt().coerceIn(0, 255)
                    gifPillTextPaint.alpha = pAlpha
                    canvas.drawRoundRect(recordGifPillRect, pCorner, pCorner, gifPillBgPaint)
                    canvas.drawRoundRect(recordGifPillRect, pCorner, pCorner, gifPillStrokePaint)
                    val dotX = recordGifPillRect.left + dpF(15f)
                    val dotY = recordGifPillRect.centerY()
                    canvas.drawCircle(dotX, dotY, dpF(5.5f), gifPillDotHaloPaint)
                    canvas.drawCircle(dotX, dotY, dpF(3.3f), gifPillDotPaint)
                    val fm = gifPillTextPaint.fontMetrics
                    val textY = recordGifPillRect.centerY() - (fm.ascent + fm.descent) * 0.5f
                    canvas.drawText("录为 GIF", recordGifPillRect.centerX() + dpF(6f), textY, gifPillTextPaint)
                    canvas.restore()
                } else {
                    recordGifPillVisible = false
                }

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

            // 2f. Silky pastel-iridescent circling ribbon trail
            drawXiaomiLiquidRibbon(canvas, trailFadeAlpha)

            // 2g. Subtle converging fingertip ring while long-pressing the giant card to lift full screen
            if (idleHoldChargeFrac > 0.02f) {
                val ringR = lerp(dpF(38f), dpF(14f), idleHoldChargeFrac)
                val ringAlpha = (sin(idleHoldChargeFrac * Math.PI).toFloat().coerceIn(0f, 1f) * 215f)
                    .roundToInt().coerceIn(0, 255)
                holdRipplePaint.shader = updateRibbonShader(lastMoveX, lastMoveY, shaderTimeSec * 90f)
                holdRipplePaint.alpha = ringAlpha
                canvas.drawCircle(lastMoveX, lastMoveY, ringR, holdRipplePaint)
            }

            canvas.restore()

            // 3. Brief entrance confirmation bezel aura (fades completely to 0)
            drawBezelConfirmationAura(canvas, w, h)
        }

        private fun fadeOutMissedStroke() {
            missFadeAnimator?.cancel()
            if (OverlayDesignTokens.isReducedMotion()) {
                missFadeAnimator = null
                strokePoints.clear()
                trailFadeAlpha = 1f
                invalidate()
                stopAmbientClockIfIdle()
                return
            }
            val startAlpha = trailFadeAlpha
            missFadeAnimator = ValueAnimator.ofFloat(startAlpha, 0f).apply {
                duration = OverlayDesignTokens.PANEL_EXIT_MS
                interpolator = OverlayDesignTokens.effectsExitInterpolator()
                addUpdateListener { a ->
                    trailFadeAlpha = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (missFadeAnimator === animation) missFadeAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (missFadeAnimator === animation) missFadeAnimator = null
                        if (cancelled) return
                        strokePoints.clear()
                        trailFadeAlpha = 1f
                        invalidate()
                        stopAmbientClockIfIdle()
                    }
                })
                start()
            }
        }

        private fun clearSelectionToIdle() {
            if (state != CanvasState.ADJUSTING) return
            stopInteractionTimers()
            holdChargeAnimator?.cancel()
            holdChargeAnimator = null
            moveBoostAnimator?.cancel()
            moveBoostAnimator = null
            animateSizeBadgeVisible(false)
            lastBoundaryClampMask = 0
            state = CanvasState.IDLE
            activeHandle = SelectionHandle.OUTSIDE
            if (OverlayDesignTokens.isReducedMotion()) {
                clearSelectionAnimator?.cancel()
                selectionAlpha = 0f
                invalidate()
                stopAmbientClockIfIdle()
                return
            }
            val startA = selectionAlpha
            clearSelectionAnimator?.cancel()
            clearSelectionAnimator = ValueAnimator.ofFloat(startA, 0f).apply {
                duration = OverlayDesignTokens.PANEL_EXIT_MS
                interpolator = OverlayDesignTokens.effectsExitInterpolator()
                addUpdateListener { a ->
                    selectionAlpha = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (clearSelectionAnimator === animation) clearSelectionAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (clearSelectionAnimator === animation) clearSelectionAnimator = null
                        if (cancelled) return
                        selectionAlpha = 0f
                        invalidate()
                        stopAmbientClockIfIdle()
                    }
                })
                start()
            }
        }

        private fun enterAdjustingState(snapped: RectF, fromBounds: RectF) {
            ensureAmbientClock()
            clearSelectionAnimator?.cancel()
            missFadeAnimator?.cancel()
            missFadeAnimator = null
            state = CanvasState.ADJUSTING
            morphStartRect.set(fromBounds)
            selectionRect.set(snapped)
            morphFrac = 0f
            selectionAlpha = 0f
            holdChargeFrac = 0f
            moveBoostFrac = 0f
            OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.CONFIRM, force = true)

            if (OverlayDesignTokens.isReducedMotion()) {
                trailFadeOutAnimator?.cancel()
                morphAnimator?.cancel()
                strokePoints.clear()
                trailFadeAlpha = 1f
                morphFrac = 1f
                selectionAlpha = 1f
                invalidate()
                return
            }

            trailFadeOutAnimator?.cancel()
            val startTrail = trailFadeAlpha
            trailFadeOutAnimator = ValueAnimator.ofFloat(startTrail, 0f).apply {
                duration = OverlayDesignTokens.CARD_EXIT_MS
                interpolator = OverlayDesignTokens.effectsExitInterpolator()
                addUpdateListener { a ->
                    trailFadeAlpha = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (trailFadeOutAnimator === animation) trailFadeOutAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (trailFadeOutAnimator === animation) trailFadeOutAnimator = null
                        if (cancelled) return
                        strokePoints.clear()
                        trailFadeAlpha = 1f
                    }
                })
                start()
            }

            morphAnimator?.cancel()
            morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 250L
                interpolator = OverlayDesignTokens.spatialSnappySpring()
                addUpdateListener { a ->
                    val f = a.animatedValue as Float
                    morphFrac = f
                    selectionAlpha = (a.animatedFraction * 1.30f).coerceIn(0f, 1f)
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (morphAnimator === animation) morphAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (morphAnimator === animation) morphAnimator = null
                        if (cancelled) return
                        morphFrac = 1f
                        selectionAlpha = 1f
                        invalidate()
                    }
                })
                start()
            }
        }

        private fun startCenterLongPressTimers() {
            stopInteractionTimers()
            val visualRunnable = Runnable {
                if (!trackingFreshDown || centerDraggingMove || centerLongPressFired || dismissing) return@Runnable
                if (OverlayDesignTokens.isReducedMotion()) return@Runnable
                ensureAmbientClock()
                holdChargeAnimator?.cancel()
                val remaining = (LONG_PRESS_LIFT_MS - HOLD_VISUAL_DELAY_MS).coerceAtLeast(120L)
                holdChargeAnimator = ValueAnimator.ofFloat(holdChargeFrac, 1f).apply {
                    duration = remaining
                    interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                    addUpdateListener { a ->
                        holdChargeFrac = a.animatedValue as Float
                        invalidate()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationCancel(animation: Animator) {
                            if (holdChargeAnimator === animation) holdChargeAnimator = null
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (holdChargeAnimator === animation) holdChargeAnimator = null
                        }
                    })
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
                if (OverlayDesignTokens.isReducedMotion()) {
                    holdChargeAnimator = null
                    holdChargeFrac = 0f
                    invalidate()
                    return
                }
                holdChargeAnimator = ValueAnimator.ofFloat(holdChargeFrac, 0f).apply {
                    duration = OverlayDesignTokens.CARD_EXIT_MS
                    interpolator = OverlayDesignTokens.effectsExitInterpolator()
                    addUpdateListener { a ->
                        holdChargeFrac = a.animatedValue as Float
                        invalidate()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        private var cancelled = false
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                            if (holdChargeAnimator === animation) holdChargeAnimator = null
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (holdChargeAnimator === animation) holdChargeAnimator = null
                            if (cancelled) return
                            holdChargeFrac = 0f
                            invalidate()
                        }
                    })
                    start()
                }
            }
        }

        private fun startIdleCardLongPressTimers() {
            stopInteractionTimers()
            val visualRunnable = Runnable {
                if (!trackingFreshDown || !idlePendingDraw || idleHoldFired || dismissing) return@Runnable
                if (OverlayDesignTokens.isReducedMotion()) return@Runnable
                ensureAmbientClock()
                idleHoldChargeAnimator?.cancel()
                val remaining = (LONG_PRESS_LIFT_MS - HOLD_VISUAL_DELAY_MS).coerceAtLeast(120L)
                idleHoldChargeAnimator = ValueAnimator.ofFloat(idleHoldChargeFrac, 1f).apply {
                    duration = remaining
                    interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                    addUpdateListener { a ->
                        idleHoldChargeFrac = a.animatedValue as Float
                        invalidate()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationCancel(animation: Animator) {
                            if (idleHoldChargeAnimator === animation) idleHoldChargeAnimator = null
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (idleHoldChargeAnimator === animation) idleHoldChargeAnimator = null
                        }
                    })
                    start()
                }
            }
            val confirmRunnable = Runnable {
                if (!trackingFreshDown || !idlePendingDraw || idleHoldFired || dismissing) return@Runnable
                idleHoldFired = true
                idlePendingDraw = false
                trackingFreshDown = false
                triggerStrongHaptic(this)
                finalizeCropWithCrossfade(
                    selection = RectF(
                        targetCanvasRect.left,
                        targetCanvasRect.top,
                        targetCanvasRect.right,
                        targetCanvasRect.bottom
                    ),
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

        private fun cancelIdleCardLongPressTimers() {
            stopInteractionTimers()
            if (idleHoldChargeFrac > 0.005f) {
                idleHoldChargeAnimator?.cancel()
                if (OverlayDesignTokens.isReducedMotion()) {
                    idleHoldChargeAnimator = null
                    idleHoldChargeFrac = 0f
                    invalidate()
                    stopAmbientClockIfIdle()
                    return
                }
                idleHoldChargeAnimator = ValueAnimator.ofFloat(idleHoldChargeFrac, 0f).apply {
                    duration = OverlayDesignTokens.CARD_EXIT_MS
                    interpolator = OverlayDesignTokens.effectsExitInterpolator()
                    addUpdateListener { a ->
                        idleHoldChargeFrac = a.animatedValue as Float
                        invalidate()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        private var cancelled = false
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                            if (idleHoldChargeAnimator === animation) idleHoldChargeAnimator = null
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (idleHoldChargeAnimator === animation) idleHoldChargeAnimator = null
                            if (cancelled) return
                            idleHoldChargeFrac = 0f
                            invalidate()
                            stopAmbientClockIfIdle()
                        }
                    })
                    start()
                }
            }
        }

        private fun animateMoveBoost(active: Boolean) {
            moveBoostAnimator?.cancel()
            val target = if (active) 1f else 0f
            if (OverlayDesignTokens.isReducedMotion()) {
                moveBoostAnimator = null
                moveBoostFrac = target
                invalidate()
                return
            }
            moveBoostAnimator = ValueAnimator.ofFloat(moveBoostFrac, target).apply {
                duration = if (active) 150L else OverlayDesignTokens.PRESS_RELEASE_MS
                interpolator = if (active) {
                    OverlayDesignTokens.spatialStandardSpring()
                } else {
                    OverlayDesignTokens.spatialCriticallyDampedSpring()
                }
                addUpdateListener { a ->
                    moveBoostFrac = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        if (moveBoostAnimator === animation) moveBoostAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (moveBoostAnimator === animation) moveBoostAnimator = null
                    }
                })
                start()
            }
        }

        private fun animateGifPillPress(pressed: Boolean) {
            gifPillPressAnimator?.cancel()
            val target = if (pressed) 1f else 0f
            if (OverlayDesignTokens.isReducedMotion()) {
                gifPillPressAnimator = null
                gifPillPressFrac = target
                invalidate()
                return
            }
            gifPillPressAnimator = ValueAnimator.ofFloat(gifPillPressFrac, target).apply {
                duration = if (pressed) OverlayDesignTokens.PRESS_DOWN_MS else OverlayDesignTokens.PRESS_RELEASE_MS
                interpolator = if (pressed) {
                    OverlayDesignTokens.effectsPressDownInterpolator()
                } else {
                    OverlayDesignTokens.spatialPressReleaseSpring()
                }
                addUpdateListener { a ->
                    gifPillPressFrac = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        if (gifPillPressAnimator === animation) gifPillPressAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (gifPillPressAnimator === animation) gifPillPressAnimator = null
                    }
                })
                start()
            }
        }

        private fun animateSizeBadgeVisible(visible: Boolean) {
            val target = if (visible) 1f else 0f
            sizeBadgeAnimator?.cancel()
            if (OverlayDesignTokens.isReducedMotion()) {
                sizeBadgeAlpha = target
                invalidate()
                return
            }
            sizeBadgeAnimator = ValueAnimator.ofFloat(sizeBadgeAlpha, target).apply {
                duration = if (visible) 130L else 155L
                interpolator = if (visible) {
                    OverlayDesignTokens.effectsEnterInterpolator()
                } else {
                    OverlayDesignTokens.effectsExitInterpolator()
                }
                addUpdateListener { a ->
                    sizeBadgeAlpha = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        if (sizeBadgeAnimator === animation) sizeBadgeAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (sizeBadgeAnimator === animation) sizeBadgeAnimator = null
                    }
                })
                start()
            }
        }

        private fun animateCornerHandleGrab(handle: SelectionHandle) {
            val isCorner = handle == SelectionHandle.TOP_LEFT ||
                handle == SelectionHandle.TOP_RIGHT ||
                handle == SelectionHandle.BOTTOM_LEFT ||
                handle == SelectionHandle.BOTTOM_RIGHT
            val isResizeHandle = isCorner ||
                handle == SelectionHandle.LEFT ||
                handle == SelectionHandle.RIGHT ||
                handle == SelectionHandle.TOP ||
                handle == SelectionHandle.BOTTOM
            animateSizeBadgeVisible(isResizeHandle)
            if (isCorner) {
                grabbedCornerHandle = handle
            }
            val target = if (isCorner) 1f else 0f
            handleGrabAnimator?.cancel()
            if (OverlayDesignTokens.isReducedMotion()) {
                handleGrabFrac = target
                if (!isCorner) grabbedCornerHandle = SelectionHandle.OUTSIDE
                invalidate()
                return
            }
            handleGrabAnimator = ValueAnimator.ofFloat(handleGrabFrac, target).apply {
                duration = if (isCorner) 135L else 165L
                interpolator = if (isCorner) {
                    OverlayDesignTokens.spatialSnappySpring()
                } else {
                    OverlayDesignTokens.spatialCriticallyDampedSpring()
                }
                addUpdateListener { a ->
                    handleGrabFrac = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (handleGrabAnimator === animation) handleGrabAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (handleGrabAnimator === animation) handleGrabAnimator = null
                        if (cancelled) return
                        if (target <= 0.01f && handleGrabFrac <= 0.01f) {
                            grabbedCornerHandle = SelectionHandle.OUTSIDE
                        }
                    }
                })
                start()
            }
        }

        private fun triggerTapDiscoveryPulse() {
            OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK)
            tapPulseAnimator?.cancel()
            if (OverlayDesignTokens.isReducedMotion()) {
                tapPulseAnimator = null
                tapPulseFrac = 0f
                return
            }
            tapPulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = OverlayDesignTokens.EMPHASIS_POP_MS
                interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                addUpdateListener { a ->
                    tapPulseFrac = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (tapPulseAnimator === animation) tapPulseAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (tapPulseAnimator === animation) tapPulseAnimator = null
                        if (cancelled) return
                        tapPulseFrac = 0f
                        invalidate()
                    }
                })
                start()
            }
        }

        private fun triggerIdleCardTapPulse() {
            OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK)
            idleTapPulseAnimator?.cancel()
            if (OverlayDesignTokens.isReducedMotion()) {
                idleTapPulseAnimator = null
                idleTapPulseFrac = 0f
                return
            }
            idleTapPulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = OverlayDesignTokens.EMPHASIS_POP_MS
                interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                addUpdateListener { a ->
                    idleTapPulseFrac = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        if (idleTapPulseAnimator === animation) idleTapPulseAnimator = null
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (idleTapPulseAnimator === animation) idleTapPulseAnimator = null
                        if (cancelled) return
                        idleTapPulseFrac = 0f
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
            val nextMask = computeSelectionClampMask(
                selLeft = selectionRect.left,
                selTop = selectionRect.top,
                selRight = selectionRect.right,
                selBottom = selectionRect.bottom,
                boundsLeft = targetCanvasRect.left,
                boundsTop = targetCanvasRect.top,
                boundsRight = targetCanvasRect.right,
                boundsBottom = targetCanvasRect.bottom,
                minSizePx = minSz
            )
            if ((nextMask and lastBoundaryClampMask.inv()) != 0) {
                OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK)
            }
            lastBoundaryClampMask = nextMask
            invalidate()
        }

        private fun isInsideFloatingCard(x: Float, y: Float, marginPx: Float = 0f): Boolean =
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
                    idlePendingDraw = false
                    idleHoldFired = false
                    edgeSwipeTriggered = false
                    val nearOuterEdge = !isInsideFloatingCard(event.x, event.y) ||
                        event.x <= cardEdgeMarginPx ||
                        event.x >= width - cardEdgeMarginPx
                    edgeDownSide = if (nearOuterEdge) {
                        when {
                            event.rawX <= edgeZonePx -> -1
                            width > 0 && event.rawX >= width - edgeZonePx -> 1
                            else -> 0
                        }
                    } else {
                        0
                    }

                    if (state == CanvasState.ADJUSTING) {
                        if (onRecordRegionGif != null && recordGifPillVisible &&
                            recordGifPillRect.contains(event.x, event.y)
                        ) {
                            recordGifPillDown = true
                            activeHandle = SelectionHandle.OUTSIDE
                            OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK, force = true)
                            animateGifPillPress(true)
                            return true
                        }
                        recordGifPillDown = false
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
                                // Hold still -> lift circled card under finger; drag -> move selection box.
                                startCenterLongPressTimers()
                            }
                            SelectionHandle.OUTSIDE -> Unit
                            else -> {
                                morphAnimator?.cancel()
                                morphAnimator = null
                                morphFrac = 1f
                                selectionAlpha = 1f
                                lastBoundaryClampMask = computeSelectionClampMask(
                                    selLeft = selectionRect.left,
                                    selTop = selectionRect.top,
                                    selRight = selectionRect.right,
                                    selBottom = selectionRect.bottom,
                                    boundsLeft = targetCanvasRect.left,
                                    boundsTop = targetCanvasRect.top,
                                    boundsRight = targetCanvasRect.right,
                                    boundsBottom = targetCanvasRect.bottom,
                                    minSizePx = dpF(MIN_SELECTION_DP)
                                )
                                OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK, force = true)
                                animateCornerHandleGrab(activeHandle)
                                invalidate()
                            }
                        }
                        return true
                    }

                    // IDLE: tap outside floating giant card on blurred+dimmed backdrop exits on UP
                    if (!isInsideFloatingCard(event.x, event.y)) {
                        activeHandle = SelectionHandle.OUTSIDE
                        return true
                    }

                    // IDLE inside giant card: hold still -> lift full-screen card; swipe -> draw circle
                    activeHandle = SelectionHandle.CENTER
                    idlePendingDraw = true
                    startIdleCardLongPressTimers()
                    return true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    trackingFreshDown = false
                    idlePendingDraw = false
                    cancelCenterLongPressTimers()
                    cancelIdleCardLongPressTimers()
                    if (centerDraggingMove) {
                        centerDraggingMove = false
                        animateMoveBoost(false)
                    }
                    if (recordGifPillDown) {
                        recordGifPillDown = false
                        animateGifPillPress(false)
                    }
                    if (grabbedCornerHandle != SelectionHandle.OUTSIDE || sizeBadgeAlpha > 0.01f) {
                        animateCornerHandleGrab(SelectionHandle.OUTSIDE)
                    }
                    lastBoundaryClampMask = 0
                    if (state == CanvasState.DRAWING) {
                        state = CanvasState.IDLE
                        strokePoints.clear()
                        invalidate()
                        stopAmbientClockIfIdle()
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (edgeDownSide != 0 && !edgeSwipeTriggered && event.pointerCount == 1) {
                        val inwardDx = if (edgeDownSide < 0) event.rawX - downX else downX - event.rawX
                        val dy = abs(event.rawY - downY)
                        if (inwardDx >= edgeSwipeThresholdPx && inwardDx > dy * 1.25f) {
                            edgeSwipeTriggered = true
                            edgeDownSide = 0
                            trackingFreshDown = false
                            idlePendingDraw = false
                            cancelCenterLongPressTimers()
                            cancelIdleCardLongPressTimers()
                            OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK)
                            if (state == CanvasState.DRAWING) {
                                state = CanvasState.IDLE
                                strokePoints.clear()
                            }
                            dismissAnimated(notifyDismissed = true)
                            return true
                        }
                    }
                    if (!trackingFreshDown || event.pointerCount != 1) return true
                    if (recordGifPillDown) {
                        if (!recordGifPillRect.contains(event.x, event.y)) {
                            recordGifPillDown = false
                            animateGifPillPress(false)
                        }
                        return true
                    }
                    val prevMoveX = lastMoveX
                    val prevMoveY = lastMoveY
                    lastMoveX = event.x
                    lastMoveY = event.y
                    lastRawX = event.rawX
                    lastRawY = event.rawY

                    if (state == CanvasState.ADJUSTING) {
                        when (activeHandle) {
                            SelectionHandle.CENTER -> {
                                val totalDist = hypot(event.x - downX, event.y - downY)
                                if (!centerDraggingMove && totalDist >= dpF(CENTER_MOVE_SLOP_DP)) {
                                    // Transition cleanly into box-translation mode & cancel lift hold
                                    centerDraggingMove = true
                                    morphAnimator?.cancel()
                                    morphAnimator = null
                                    morphFrac = 1f
                                    selectionAlpha = 1f
                                    lastBoundaryClampMask = computeSelectionClampMask(
                                        selLeft = selectionRect.left,
                                        selTop = selectionRect.top,
                                        selRight = selectionRect.right,
                                        selBottom = selectionRect.bottom,
                                        boundsLeft = targetCanvasRect.left,
                                        boundsTop = targetCanvasRect.top,
                                        boundsRight = targetCanvasRect.right,
                                        boundsBottom = targetCanvasRect.bottom
                                    )
                                    cancelCenterLongPressTimers()
                                    OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK, force = true)
                                    animateMoveBoost(true)
                                }
                                if (centerDraggingMove) {
                                    val dx = event.x - prevMoveX
                                    val dy = event.y - prevMoveY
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
                                    val nextMask = computeSelectionClampMask(
                                        selLeft = selectionRect.left,
                                        selTop = selectionRect.top,
                                        selRight = selectionRect.right,
                                        selBottom = selectionRect.bottom,
                                        boundsLeft = targetCanvasRect.left,
                                        boundsTop = targetCanvasRect.top,
                                        boundsRight = targetCanvasRect.right,
                                        boundsBottom = targetCanvasRect.bottom
                                    )
                                    if ((nextMask and lastBoundaryClampMask.inv()) != 0) {
                                        OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK)
                                    }
                                    lastBoundaryClampMask = nextMask
                                    invalidate()
                                }
                            }
                            SelectionHandle.OUTSIDE -> {
                                val dist = hypot(event.x - downX, event.y - downY)
                                if (dist >= dpF(OUTSIDE_REDRAW_SLOP_DP) && isInsideFloatingCard(downX, downY)) {
                                    outsideSwitchedToDraw = true
                                    clearSelectionAnimator?.cancel()
                                    clearSelectionAnimator = null
                                    morphAnimator?.cancel()
                                    morphAnimator = null
                                    missFadeAnimator?.cancel()
                                    missFadeAnimator = null
                                    trailFadeOutAnimator?.cancel()
                                    trailFadeOutAnimator = null
                                    ensureAmbientClock()
                                    state = CanvasState.DRAWING
                                    selectionAlpha = 0f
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

                    if (state == CanvasState.IDLE && idlePendingDraw) {
                        val dist = hypot(event.x - downX, event.y - downY)
                        if (dist >= dpF(CENTER_MOVE_SLOP_DP)) {
                            idlePendingDraw = false
                            cancelIdleCardLongPressTimers()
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
                            ensureAmbientClock()
                            state = CanvasState.DRAWING
                            strokePoints.clear()
                            applySmoothedPoint(downX, downY)
                            for (h in 0 until event.historySize) {
                                applySmoothedPoint(event.getHistoricalX(h), event.getHistoricalY(h))
                            }
                            applySmoothedPoint(event.x, event.y)
                            invalidate()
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
                    val wasEdgeSwipe = edgeSwipeTriggered
                    edgeDownSide = 0
                    edgeSwipeTriggered = false
                    if (wasEdgeSwipe) return true
                    if (!trackingFreshDown) return true
                    trackingFreshDown = false

                    if (state == CanvasState.ADJUSTING) {
                        if (recordGifPillDown) {
                            recordGifPillDown = false
                            animateGifPillPress(false)
                            if (onRecordRegionGif != null && recordGifPillVisible &&
                                recordGifPillRect.contains(event.x, event.y)
                            ) {
                                val crop = computeCropBoundsFromCanvas(
                                    selLeft = selectionRect.left,
                                    selTop = selectionRect.top,
                                    selRight = selectionRect.right,
                                    selBottom = selectionRect.bottom,
                                    canvasRect = targetCanvasRect,
                                    bitmapWidth = bitmap.width,
                                    bitmapHeight = bitmap.height,
                                    minCropPx = 24
                                )
                                if (crop != null) {
                                    val screenRect = Rect(crop.left, crop.top, crop.right, crop.bottom)
                                    val viewRect = if (bitmap.width > 0 && bitmap.height > 0 && width > 0 && height > 0) {
                                        val sx = width.toFloat() / bitmap.width.toFloat()
                                        val sy = height.toFloat() / bitmap.height.toFloat()
                                        Rect(
                                            (crop.left * sx).roundToInt().coerceIn(0, width - 1),
                                            (crop.top * sy).roundToInt().coerceIn(0, height - 1),
                                            (crop.right * sx).roundToInt().coerceIn(1, width),
                                            (crop.bottom * sy).roundToInt().coerceIn(1, height)
                                        )
                                    } else {
                                        screenRect
                                    }
                                    triggerStrongHaptic(this)
                                    dismissImmediate()
                                    onDismissed()
                                    onRecordRegionGif.invoke(viewRect)
                                    return true
                                }
                            }
                            activeHandle = SelectionHandle.OUTSIDE
                            return true
                        }
                        when (activeHandle) {
                            SelectionHandle.CENTER -> {
                                cancelCenterLongPressTimers()
                                if (centerDraggingMove) {
                                    centerDraggingMove = false
                                    animateMoveBoost(false)
                                } else if (!centerLongPressFired) {
                                    // Brief tap inside center: keep box intact with gentle tactile pulse
                                    triggerTapDiscoveryPulse()
                                }
                                activeHandle = SelectionHandle.OUTSIDE
                            }
                            SelectionHandle.OUTSIDE -> {
                                val dist = hypot(event.x - downX, event.y - downY)
                                if (!outsideSwitchedToDraw && dist < dpF(OUTSIDE_REDRAW_SLOP_DP)) {
                                    if (isInsideFloatingCard(downX, downY)) {
                                        clearSelectionToIdle()
                                    } else {
                                        dismissAnimated(notifyDismissed = true)
                                    }
                                }
                            }
                            else -> {
                                activeHandle = SelectionHandle.OUTSIDE
                                lastBoundaryClampMask = 0
                                animateCornerHandleGrab(SelectionHandle.OUTSIDE)
                                invalidate()
                            }
                        }
                        return true
                    }

                    if (state == CanvasState.IDLE) {
                        cancelIdleCardLongPressTimers()
                        val wasPendingDraw = idlePendingDraw
                        idlePendingDraw = false
                        if (!idleHoldFired) {
                            val dist = hypot(event.x - downX, event.y - downY)
                            if (activeHandle == SelectionHandle.OUTSIDE) {
                                if (dist < dpF(MIN_STROKE_TRAVEL_DP)) {
                                    dismissAnimated(notifyDismissed = true)
                                }
                            } else if (wasPendingDraw) {
                                // Brief tap inside giant card: stay open with gentle card bounce
                                triggerIdleCardTapPulse()
                            }
                        }
                        activeHandle = SelectionHandle.OUTSIDE
                        return true
                    }

                    if (state == CanvasState.DRAWING) {
                        applySmoothedPoint(event.x, event.y)
                        val travel = computeStrokeTravelPx()
                        if (travel < dpF(MIN_STROKE_TRAVEL_DP)) {
                            state = CanvasState.IDLE
                            fadeOutMissedStroke()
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
                    val pendingEdgeSide = edgeDownSide
                    val wasEdgeSwipe = edgeSwipeTriggered
                    edgeDownSide = 0
                    edgeSwipeTriggered = false
                    trackingFreshDown = false
                    idlePendingDraw = false
                    cancelCenterLongPressTimers()
                    cancelIdleCardLongPressTimers()
                    if (centerDraggingMove) {
                        centerDraggingMove = false
                        animateMoveBoost(false)
                    }
                    if (recordGifPillDown) {
                        recordGifPillDown = false
                        animateGifPillPress(false)
                    }
                    if (grabbedCornerHandle != SelectionHandle.OUTSIDE || sizeBadgeAlpha > 0.01f) {
                        animateCornerHandleGrab(SelectionHandle.OUTSIDE)
                    }
                    lastBoundaryClampMask = 0
                    if (state == CanvasState.DRAWING) {
                        state = CanvasState.IDLE
                        strokePoints.clear()
                        invalidate()
                        stopAmbientClockIfIdle()
                    }
                    activeHandle = SelectionHandle.OUTSIDE
                    if (pendingEdgeSide != 0 && !wasEdgeSwipe) {
                        dismissAnimated(notifyDismissed = true)
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    private class BackAwareFrameLayout(
        context: Context,
        private val onBackTriggered: () -> Unit
    ) : FrameLayout(context) {
        private var backInvokedCallback: Any? = null

        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            requestFocus()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val cb = OnBackInvokedCallback { onBackTriggered() }
                backInvokedCallback = cb
                runCatching {
                    findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                        cb
                    )
                }
            }
        }

        override fun onDetachedFromWindow() {
            unregisterBackCallback()
            super.onDetachedFromWindow()
        }

        fun unregisterBackCallback() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val cb = backInvokedCallback as? OnBackInvokedCallback
                backInvokedCallback = null
                if (cb != null) {
                    runCatching { findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb) }
                }
            } else {
                backInvokedCallback = null
            }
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
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
