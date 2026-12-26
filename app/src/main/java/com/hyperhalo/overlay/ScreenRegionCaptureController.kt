package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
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
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full-screen frozen screenshot canvas for gesture-bar screen capture.
 * - Seamless dual-stream bottom-up bezel marquee entrance (`PathMeasure`).
 * - Liquid 120Hz tapered spline rainbow ribbon trail (3 filled-Path GPU passes, zero beads).
 * - Persistent adjustable selection box (`IDLE` -> `DRAWING` -> `ADJUSTING`) with 4 corner
 *   L-arcs, 4 mid-edge drag pills, corner/edge resize, and center tap OR drag-to-grab live handoff.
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
    private val ambientEdgeHalo: Boolean = true
) {

    internal data class IntBounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    )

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
        private const val HANDLE_SLOP_DP = 26f
        private const val CENTER_DRAG_SLOP_DP = 10f
        private const val OUTSIDE_REDRAW_SLOP_DP = 14f
        private const val MAX_STROKE_POINTS = 512
        private const val SELECTION_CORNER_DP = 16f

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
                val halfW = (tailHalfW + (headHalfW - tailHalfW) * t).coerceAtLeast(0.5f)
                leftX[i] = spineX[i] + nx * halfW
                leftY[i] = spineY[i] + ny * halfW
                rightX[i] = spineX[i] - nx * halfW
                rightY[i] = spineY[i] - ny * halfW
            }

            val capSteps = 5
            val totalVerts = n + capSteps + n
            val outX = FloatArray(totalVerts)
            val outY = FloatArray(totalVerts)
            var idx = 0
            for (i in 0 until n) {
                outX[idx] = leftX[i]
                outY[idx] = leftY[i]
                idx++
            }
            // Rounded fingertip head arc from +normal through +tangent to -normal.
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
    private var dialog: Dialog? = null
    private var rootLayout: FrameLayout? = null
    private var sourceBitmap: Bitmap? = null
    private var cropView: HaloCropOverlayView? = null
    private var edgeHaloView: GlowHaloView? = null
    private var edgeRevealAnimator: ValueAnimator? = null
    private var backInvokedCallback: Any? = null
    private var dismissing: Boolean = false

    val isShowing: Boolean
        get() = dialog?.isShowing == true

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
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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

        val root = FrameLayout(appContext).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            alpha = 1f
        }
        rootLayout = root

        val view = HaloCropOverlayView(appContext, bmp).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleX = 1.018f
            scaleY = 1.018f
            alpha = 0f
        }
        cropView = view
        root.addView(view)

        if (ambientEdgeHalo) {
            val halo = GlowHaloView(appContext).apply {
                edgeMarquee = true
                compact = false
                cornerRadiusPx = resolveCornerRadiusPx()
                haloInsetPx = dpF(1.5f)
                edgeRevealFraction = 0.04f
                progress = 0.2f
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                isClickable = false
                isFocusable = false
                enableAmbient(peak = 0.85f)
            }
            edgeHaloView = halo
            root.addView(halo)
        }

        // Focusable so Back key and gesture Back cancel cleanly with exit animation.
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
            edgeHaloView?.let { halo ->
                halo.stopAmbient()
                halo.visibility = View.GONE
                (halo.parent as? FrameLayout)?.removeView(halo)
            }
            edgeHaloView = null
            cropView = null
            rootLayout = null
            if (!bmp.isRecycled) bmp.recycle()
            sourceBitmap = null
            return false
        }
        dialog = dlg
        view.post { triggerStrongHaptic(view) }
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(210L)
            .setInterpolator(PathInterpolator(0.18f, 0.9f, 0.22f, 1.0f))
            .start()
        edgeHaloView?.let { halo ->
            halo.post {
                halo.startAmbient(peak = 0.85f, periodMs = 3200L, fadeInMs = 260L)
                edgeRevealAnimator?.cancel()
                edgeRevealAnimator = ValueAnimator.ofFloat(0.04f, 1f).apply {
                    duration = 310L
                    interpolator = PathInterpolator(0.18f, 0.92f, 0.24f, 1.0f)
                    addUpdateListener { a ->
                        halo.edgeRevealFraction = a.animatedValue as Float
                    }
                    start()
                }
            }
        }
        return true
    }

    private fun dismissAnimated(notifyDismissed: Boolean) {
        if (dismissing) return
        dismissing = true
        edgeRevealAnimator?.cancel()
        edgeRevealAnimator = null
        cropView?.stopAnimators()
        val root = rootLayout
        if (root == null) {
            dismissImmediate()
            if (notifyDismissed) onDismissed()
            return
        }
        root.animate().cancel()
        root.animate()
            .scaleX(0.985f)
            .scaleY(0.985f)
            .alpha(0f)
            .setDuration(155L)
            .setInterpolator(DecelerateInterpolator(1.3f))
            .withEndAction {
                dismissImmediate()
                if (notifyDismissed) onDismissed()
            }
            .start()
    }

    fun dismissImmediate() {
        dismissing = true
        edgeRevealAnimator?.cancel()
        edgeRevealAnimator = null
        cropView?.stopAnimators()
        rootLayout?.animate()?.cancel()
        edgeHaloView?.let { halo ->
            halo.animate().cancel()
            halo.stopAmbient()
            halo.visibility = View.GONE
            (halo.parent as? FrameLayout)?.removeView(halo)
        }
        edgeHaloView = null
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

    private fun finalizeCropWithCrossfade(
        selection: RectF,
        viewW: Int,
        viewH: Int,
        liveDrag: Boolean,
        touchX: Float,
        touchY: Float
    ) {
        if (dismissing) return
        dismissing = true
        val bmp = sourceBitmap
        if (bmp == null || bmp.isRecycled) {
            dismissImmediate()
            onDismissed()
            return
        }
        val norm = RectF(
            min(selection.left, selection.right).coerceIn(0f, viewW.toFloat()),
            min(selection.top, selection.bottom).coerceIn(0f, viewH.toFloat()),
            max(selection.left, selection.right).coerceIn(0f, viewW.toFloat()),
            max(selection.top, selection.bottom).coerceIn(0f, viewH.toFloat())
        )
        val cropRect = computeCropRect(norm, viewW, viewH, bmp.width, bmp.height) ?: run {
            dismissImmediate()
            onDismissed()
            return
        }
        val screenRect = Rect(
            norm.left.roundToInt(),
            norm.top.roundToInt(),
            norm.right.roundToInt(),
            norm.bottom.roundToInt()
        )
        val dir = PortalBridgeProvider.captureDir(appContext).apply { mkdirs() }
        val dst = File(dir, "crop_${System.currentTimeMillis()}.jpg")
        var cropped: Bitmap? = null
        val saved = try {
            cropped = Bitmap.createBitmap(
                bmp,
                cropRect.left,
                cropRect.top,
                cropRect.width(),
                cropRect.height()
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
        if (saved) {
            dialog?.window?.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            )
            onRegionCropped(dst.absolutePath, screenRect, liveDrag, touchX, touchY)
            val root = rootLayout
            if (root != null) {
                root.animate().cancel()
                root.animate()
                    .alpha(0f)
                    .setDuration(130L)
                    .setInterpolator(DecelerateInterpolator(1.2f))
                    .withEndAction { dismissImmediate() }
                    .start()
            } else {
                dismissImmediate()
            }
        } else {
            dismissImmediate()
            onDismissed()
        }
    }

    private inner class HaloCropOverlayView(
        context: Context,
        private val bitmap: Bitmap
    ) : View(context) {

        private val haloColors = intArrayOf(
            0xFFFF9A44.toInt(),
            0xFFFF6B8B.toInt(),
            0xFFA78BFA.toInt(),
            0xFF60A5FA.toInt(),
            0xFFE0F2FE.toInt(),
            0xFFFF9A44.toInt()
        )
        private val haloPositions = floatArrayOf(0f, 0.2f, 0.44f, 0.68f, 0.85f, 1f)

        private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x4A000000
            style = Paint.Style.FILL
        }

        // Single-pass filled ribbon paints (zero overlapping drawLine round-cap beads).
        private val ribbonWidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ribbonMidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ribbonCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val beadGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFE0F2FE.toInt()
        }
        private val beadCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        // Selection box paints (4-pass rotating rainbow border + corner L-arcs + mid-edge pills).
        private val outerBloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(18f)
        }
        private val midBloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(10f)
        }
        private val innerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(4.5f)
        }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(2.1f)
        }
        private val cornerHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = dpF(3.2f)
        }
        private val edgePillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = dpF(2.6f)
        }

        private val scrimPath = Path().apply { fillType = Path.FillType.EVEN_ODD }
        private val ribbonPath = Path()
        private val handlePath = Path()
        private val dstRect = RectF()
        private val selectionRect = RectF()
        private val scaledSnapRect = RectF()
        private val strokePoints = ArrayList<Pair<Float, Float>>(64)
        private var smoothedX = 0f
        private var smoothedY = 0f

        private var state = CanvasState.IDLE
        private var trackingFreshDown = false
        private var activeHandle = SelectionHandle.OUTSIDE
        private var downX = 0f
        private var downY = 0f
        private var downRawX = 0f
        private var downRawY = 0f
        private var outsideSwitchedToDraw = false

        private var revealFrac = 0f
        private var trailFadeAlpha = 1f
        private var sweepPhase = 0f

        private val springInterpolator = OvershootInterpolator(1.2f)
        private var rotateAnimator: ValueAnimator? = null
        private var missFadeAnimator: ValueAnimator? = null
        private var trailFadeOutAnimator: ValueAnimator? = null
        private var revealAnimator: ValueAnimator? = null
        private var rainbowShader: SweepGradient? = null
        private val shaderMatrix = Matrix()
        private var shaderKey = 0L

        private fun ensureRotateAnimator() {
            if (rotateAnimator != null) return
            rotateAnimator = ValueAnimator.ofFloat(sweepPhase, sweepPhase + 360f).apply {
                duration = 2200L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { a ->
                    sweepPhase = a.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun stopRotateAnimator() {
            rotateAnimator?.cancel()
            rotateAnimator = null
        }

        fun stopAnimators() {
            stopRotateAnimator()
            missFadeAnimator?.cancel()
            missFadeAnimator = null
            trailFadeOutAnimator?.cancel()
            trailFadeOutAnimator = null
            revealAnimator?.cancel()
            revealAnimator = null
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

        private fun updateShader(cx: Float, cy: Float, angle: Float): SweepGradient {
            val key = (cx.roundToInt().toLong() shl 32) or (cy.roundToInt().toLong() and 0xFFFFFFFFL)
            val s = if (rainbowShader == null || key != shaderKey) {
                shaderKey = key
                SweepGradient(cx, cy, haloColors, haloPositions).also { rainbowShader = it }
            } else {
                rainbowShader!!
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

        private fun drawLiquidRibbon(canvas: Canvas, alphaScale: Float) {
            if (strokePoints.isEmpty() || alphaScale <= 0.02f) return
            val s = updateShader(width * 0.5f, height * 0.5f, sweepPhase)
            ribbonWidePaint.shader = s
            ribbonMidPaint.shader = s
            ribbonCorePaint.shader = s

            val stepPx = dpF(3f).coerceAtLeast(3f)
            val tailW = dpF(1.2f)
            val headW = dpF(3.6f)
            if (strokePoints.size >= 2) {
                val widePoly = buildSmoothRibbonPolygon(strokePoints, tailW * 2.3f, headW * 2.3f, stepPx)
                if (widePoly != null) {
                    fillPolygonPath(widePoly)
                    ribbonWidePaint.alpha = (48 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonPath, ribbonWidePaint)
                }
                val midPoly = buildSmoothRibbonPolygon(strokePoints, tailW * 1.45f, headW * 1.45f, stepPx)
                if (midPoly != null) {
                    fillPolygonPath(midPoly)
                    ribbonMidPaint.alpha = (140 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonPath, ribbonMidPaint)
                }
                val corePoly = buildSmoothRibbonPolygon(strokePoints, tailW * 0.62f, headW * 0.62f, stepPx)
                if (corePoly != null) {
                    fillPolygonPath(corePoly)
                    ribbonCorePaint.alpha = (245 * alphaScale).roundToInt().coerceIn(0, 255)
                    canvas.drawPath(ribbonPath, ribbonCorePaint)
                }
            }
            val head = strokePoints[strokePoints.size - 1]
            beadGlowPaint.alpha = (115 * alphaScale).roundToInt().coerceIn(0, 255)
            beadCorePaint.alpha = (248 * alphaScale).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(head.first, head.second, dpF(9.5f), beadGlowPaint)
            canvas.drawCircle(head.first, head.second, dpF(3.4f), beadCorePaint)
        }

        private fun drawCornerAndEdgeHandles(canvas: Canvas, rect: RectF, radius: Float, f: Float) {
            val l = rect.left
            val t = rect.top
            val r = rect.right
            val b = rect.bottom
            val len = min(dpF(16f), min(rect.width(), rect.height()) * 0.28f)
            val cornerR = min(radius, len * 0.9f)

            cornerHandlePaint.alpha = (235 * f).roundToInt().coerceIn(0, 255)
            handlePath.rewind()
            // Top-left L
            handlePath.moveTo(l, t + len)
            handlePath.lineTo(l, t + cornerR)
            handlePath.quadTo(l, t, l + cornerR, t)
            handlePath.lineTo(l + len, t)
            // Top-right L
            handlePath.moveTo(r - len, t)
            handlePath.lineTo(r - cornerR, t)
            handlePath.quadTo(r, t, r, t + cornerR)
            handlePath.lineTo(r, t + len)
            // Bottom-right L
            handlePath.moveTo(r, b - len)
            handlePath.lineTo(r, b - cornerR)
            handlePath.quadTo(r, b, r - cornerR, b)
            handlePath.lineTo(r - len, b)
            // Bottom-left L
            handlePath.moveTo(l + len, b)
            handlePath.lineTo(l + cornerR, b)
            handlePath.quadTo(l, b, l, b - cornerR)
            handlePath.lineTo(l, b - len)
            canvas.drawPath(handlePath, cornerHandlePaint)

            // 4 subtle mid-edge drag pills
            edgePillPaint.alpha = (180 * f).roundToInt().coerceIn(0, 255)
            val halfPill = dpF(11f)
            val cx = rect.centerX()
            val cy = rect.centerY()
            if (rect.width() > halfPill * 5f) {
                canvas.drawLine(cx - halfPill, t, cx + halfPill, t, edgePillPaint)
                canvas.drawLine(cx - halfPill, b, cx + halfPill, b, edgePillPaint)
            }
            if (rect.height() > halfPill * 5f) {
                canvas.drawLine(l, cy - halfPill, l, cy + halfPill, edgePillPaint)
                canvas.drawLine(r, cy - halfPill, r, cy + halfPill, edgePillPaint)
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            dstRect.set(0f, 0f, w, h)
            if (!bitmap.isRecycled) {
                canvas.drawBitmap(bitmap, null, dstRect, imgPaint)
            }

            if (state == CanvasState.ADJUSTING && selectionRect.width() > 2f && selectionRect.height() > 2f) {
                val f = revealFrac.coerceIn(0f, 1f)
                val springScale = 0.94f + 0.06f * springInterpolator.getInterpolation(f)
                val cx = selectionRect.centerX()
                val cy = selectionRect.centerY()
                val hw = selectionRect.width() * 0.5f * springScale
                val hh = selectionRect.height() * 0.5f * springScale
                scaledSnapRect.set(cx - hw, cy - hh, cx + hw, cy + hh)

                val corner = dpF(SELECTION_CORNER_DP)
                val r = min(corner, min(scaledSnapRect.width(), scaledSnapRect.height()) * 0.5f)
                scrimPaint.alpha = (0x4A * f).roundToInt().coerceIn(0, 255)
                scrimPath.rewind()
                scrimPath.addRect(0f, 0f, w, h, Path.Direction.CW)
                scrimPath.addRoundRect(scaledSnapRect, r, r, Path.Direction.CW)
                canvas.drawPath(scrimPath, scrimPaint)

                val s = updateShader(cx, cy, sweepPhase)
                outerBloomPaint.shader = s
                midBloomPaint.shader = s
                innerHaloPaint.shader = s
                rimPaint.shader = s
                outerBloomPaint.alpha = (40 * f).roundToInt().coerceIn(0, 255)
                midBloomPaint.alpha = (92 * f).roundToInt().coerceIn(0, 255)
                innerHaloPaint.alpha = (168 * f).roundToInt().coerceIn(0, 255)
                rimPaint.alpha = (248 * f).roundToInt().coerceIn(0, 255)

                canvas.drawRoundRect(scaledSnapRect, r, r, outerBloomPaint)
                canvas.drawRoundRect(scaledSnapRect, r, r, midBloomPaint)
                canvas.drawRoundRect(scaledSnapRect, r, r, innerHaloPaint)
                canvas.drawRoundRect(scaledSnapRect, r, r, rimPaint)
                drawCornerAndEdgeHandles(canvas, scaledSnapRect, r, f)
            }

            drawLiquidRibbon(canvas, trailFadeAlpha)
        }

        private fun fadeOutMissedStroke() {
            missFadeAnimator?.cancel()
            val startAlpha = trailFadeAlpha
            missFadeAnimator = ValueAnimator.ofFloat(startAlpha, 0f).apply {
                duration = 140L
                interpolator = DecelerateInterpolator(1.3f)
                addUpdateListener { a ->
                    trailFadeAlpha = a.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        strokePoints.clear()
                        trailFadeAlpha = 1f
                        if (state == CanvasState.IDLE) stopRotateAnimator()
                        invalidate()
                    }
                })
                start()
            }
        }

        private fun enterAdjustingState(snapped: RectF) {
            state = CanvasState.ADJUSTING
            selectionRect.set(snapped)
            revealFrac = 0f
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            edgeHaloView?.animate()?.alpha(0.22f)?.setDuration(180L)?.start()
            ensureRotateAnimator()

            trailFadeOutAnimator?.cancel()
            val startTrail = trailFadeAlpha
            trailFadeOutAnimator = ValueAnimator.ofFloat(startTrail, 0f).apply {
                duration = 140L
                interpolator = DecelerateInterpolator(1.2f)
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

            revealAnimator?.cancel()
            revealAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 180L
                interpolator = DecelerateInterpolator(1.3f)
                addUpdateListener { a ->
                    revealFrac = a.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun applySmoothedPoint(rawX: Float, rawY: Float) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = rawX.coerceIn(0f, w)
            val cy = rawY.coerceIn(0f, h)
            if (strokePoints.isEmpty()) {
                smoothedX = cx
                smoothedY = cy
                strokePoints.add(cx to cy)
                return
            }
            smoothedX = smoothedX * 0.45f + cx * 0.55f
            smoothedY = smoothedY * 0.45f + cy * 0.55f
            val last = strokePoints[strokePoints.size - 1]
            if (hypot(smoothedX - last.first, smoothedY - last.second) >= dpF(1.6f)) {
                if (strokePoints.size < MAX_STROKE_POINTS) {
                    strokePoints.add(smoothedX to smoothedY)
                }
            }
        }

        private fun resizeSelection(handle: SelectionHandle, x: Float, y: Float) {
            val w = width.toFloat()
            val h = height.toFloat()
            val minSz = dpF(MIN_SELECTION_DP)
            val cx = x.coerceIn(0f, w)
            val cy = y.coerceIn(0f, h)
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

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (dismissing) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.pointerCount != 1) return true
                    downX = event.x
                    downY = event.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    trackingFreshDown = true
                    outsideSwitchedToDraw = false

                    if (state == CanvasState.ADJUSTING) {
                        activeHandle = hitTestSelectionHandle(
                            x = event.x,
                            y = event.y,
                            left = selectionRect.left,
                            top = selectionRect.top,
                            right = selectionRect.right,
                            bottom = selectionRect.bottom,
                            slopPx = dpF(HANDLE_SLOP_DP)
                        )
                        if (activeHandle != SelectionHandle.CENTER &&
                            activeHandle != SelectionHandle.OUTSIDE
                        ) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        return true
                    }

                    // IDLE -> start DRAWING
                    missFadeAnimator?.cancel()
                    missFadeAnimator = null
                    trailFadeOutAnimator?.cancel()
                    trailFadeOutAnimator = null
                    trailFadeAlpha = 1f
                    state = CanvasState.DRAWING
                    strokePoints.clear()
                    applySmoothedPoint(event.x, event.y)
                    ensureRotateAnimator()
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    trackingFreshDown = false
                    if (state == CanvasState.DRAWING) {
                        state = CanvasState.IDLE
                        strokePoints.clear()
                        stopRotateAnimator()
                        invalidate()
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!trackingFreshDown || event.pointerCount != 1) return true
                    if (state == CanvasState.ADJUSTING) {
                        when (activeHandle) {
                            SelectionHandle.CENTER -> {
                                val dist = hypot(event.x - downX, event.y - downY)
                                if (dist >= dpF(CENTER_DRAG_SLOP_DP)) {
                                    // Instant live grab handoff!
                                    trackingFreshDown = false
                                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                    finalizeCropWithCrossfade(
                                        selection = selectionRect,
                                        viewW = width,
                                        viewH = height,
                                        liveDrag = true,
                                        touchX = event.rawX,
                                        touchY = event.rawY
                                    )
                                }
                            }
                            SelectionHandle.OUTSIDE -> {
                                val dist = hypot(event.x - downX, event.y - downY)
                                if (dist >= dpF(OUTSIDE_REDRAW_SLOP_DP)) {
                                    outsideSwitchedToDraw = true
                                    state = CanvasState.DRAWING
                                    edgeHaloView?.animate()?.alpha(1f)?.setDuration(160L)?.start()
                                    trailFadeAlpha = 1f
                                    strokePoints.clear()
                                    applySmoothedPoint(downX, downY)
                                    for (h in 0 until event.historySize) {
                                        applySmoothedPoint(event.getHistoricalX(h), event.getHistoricalY(h))
                                    }
                                    applySmoothedPoint(event.x, event.y)
                                    ensureRotateAnimator()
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
                                val dist = hypot(event.x - downX, event.y - downY)
                                performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                finalizeCropWithCrossfade(
                                    selection = selectionRect,
                                    viewW = width,
                                    viewH = height,
                                    liveDrag = dist >= dpF(CENTER_DRAG_SLOP_DP),
                                    touchX = if (dist >= dpF(CENTER_DRAG_SLOP_DP)) event.rawX else -1f,
                                    touchY = if (dist >= dpF(CENTER_DRAG_SLOP_DP)) event.rawY else -1f
                                )
                            }
                            SelectionHandle.OUTSIDE -> {
                                val dist = hypot(event.x - downX, event.y - downY)
                                if (!outsideSwitchedToDraw && dist < dpF(OUTSIDE_REDRAW_SLOP_DP)) {
                                    dismissAnimated(notifyDismissed = true)
                                }
                            }
                            else -> activeHandle = SelectionHandle.OUTSIDE
                        }
                        return true
                    }

                    if (state == CanvasState.DRAWING) {
                        applySmoothedPoint(event.x, event.y)
                        val travel = computeStrokeTravelPx()
                        if (travel < dpF(MIN_STROKE_TRAVEL_DP)) {
                            stopRotateAnimator()
                            dismissAnimated(notifyDismissed = true)
                            return true
                        }
                        val snapped = if (!bitmap.isRecycled && width > 0 && height > 0) {
                            runCatching {
                                ScreenRegionSnapper.snapRegion(
                                    bitmap = bitmap,
                                    strokePoints = strokePoints.toList(),
                                    viewW = width,
                                    viewH = height,
                                    density = density
                                )
                            }.getOrNull()
                        } else {
                            null
                        }
                        if (snapped == null) {
                            state = CanvasState.IDLE
                            fadeOutMissedStroke()
                        } else {
                            enterAdjustingState(snapped)
                        }
                    }
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    trackingFreshDown = false
                    if (state == CanvasState.DRAWING) {
                        state = CanvasState.IDLE
                        strokePoints.clear()
                        stopRotateAnimator()
                        invalidate()
                    }
                    activeHandle = SelectionHandle.OUTSIDE
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
