package com.hyperhalo.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.hyperhalo.core.HyperMaterialHelper
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full-screen touch-through optical aurora halo rendered strictly OUTSIDE [safeRect] during region
 * GIF recording (`canvas.clipOutRect(safeRect)` guarantees zero overlay pixels pollute the output GIF).
 *
 * Uses a continuous single-field GPU AGSL Gaussian glow (API 33+) whose Euclidean exterior distance
 * field naturally yields smooth rounded outer contours with zero color-step borders or corner bites,
 * with a single feathered `BlurMaskFilter.Blur.OUTER` fallback on API 31-32.
 */
internal class GifRecordAuroraIndicatorView(
    context: Context,
    private val safeRect: Rect
) : View(context) {

    var progressFrac: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    var auroraPhaseSec: Float = 0f
        set(value) {
            field = value
            if (abs(progressFrac - displayedProgressFrac) > 0.001f) {
                displayedProgressFrac += (progressFrac - displayedProgressFrac) * 0.20f
            } else {
                displayedProgressFrac = progressFrac
            }
            invalidate()
        }

    var intensityFrac: Float = 1f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    private var displayedProgressFrac: Float = 0f
    private val density = context.resources.displayMetrics.density
    private var agslShader: Any? = null // RuntimeShader on API 33+
    private val agslPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // API 31-32 single-pass Gaussian exterior fallback (no stepped borders)
    private val fallbackBlurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fallbackRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val safeRectF = RectF()
    private val shaderMatrix = Matrix()
    private var sweepShader: SweepGradient? = null
    private var cachedCx = -1f
    private var cachedCy = -1f

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            agslShader = HyperAuroraShaders.createGifRecordAuroraShader()
        }
        if (agslShader != null) {
            setLayerType(LAYER_TYPE_NONE, null)
        } else {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            fallbackBlurPaint.maskFilter = BlurMaskFilter(dp(18f), BlurMaskFilter.Blur.OUTER)
            fallbackRimPaint.strokeWidth = dp(1.2f)
        }
    }

    private fun dp(v: Float): Float = v * density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0 || safeRect.isEmpty || intensityFrac <= 0.004f) return

        // Clip out safeRect as an absolute guarantee zero overlay pixels pollute the recorded GIF.
        canvas.save()
        canvas.clipOutRect(safeRect)

        val spreadPx = dp(24f + 4f * displayedProgressFrac)
        val pad = (spreadPx * 1.85f).roundToInt()
        val drawL = (safeRect.left - pad).coerceAtLeast(0).toFloat()
        val drawT = (safeRect.top - pad).coerceAtLeast(0).toFloat()
        val drawR = (safeRect.right + pad).coerceAtMost(width).toFloat()
        val drawB = (safeRect.bottom + pad).coerceAtMost(height).toFloat()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val rs = agslShader as? RuntimeShader
            if (rs != null) {
                rs.setFloatUniform(
                    "uRect",
                    safeRect.left.toFloat(),
                    safeRect.top.toFloat(),
                    safeRect.right.toFloat(),
                    safeRect.bottom.toFloat()
                )
                rs.setFloatUniform("uSpread", spreadPx)
                rs.setFloatUniform("uTime", auroraPhaseSec)
                rs.setFloatUniform("uIntensity", intensityFrac)
                rs.setFloatUniform("uProgress", displayedProgressFrac)
                agslPaint.shader = rs
                canvas.drawRect(drawL, drawT, drawR, drawB, agslPaint)
                canvas.restore()
                return
            }
        }

        // Smooth single-blur exterior fallback for API 31-32
        val cx = safeRect.exactCenterX()
        val cy = safeRect.exactCenterY()
        if (sweepShader == null || cachedCx != cx || cachedCy != cy) {
            cachedCx = cx
            cachedCy = cy
            sweepShader = SweepGradient(
                cx,
                cy,
                HyperAuroraShaders.AURORA_COLORS,
                HyperAuroraShaders.AURORA_POSITIONS
            )
            fallbackBlurPaint.shader = sweepShader
            fallbackRimPaint.shader = sweepShader
        }
        sweepShader?.let { s ->
            shaderMatrix.setRotate(auroraPhaseSec * 46f, cx, cy)
            s.setLocalMatrix(shaderMatrix)
        }
        val pulse = (0.90f + 0.10f * sin(auroraPhaseSec * 2.6f)) * intensityFrac
        safeRectF.set(safeRect)
        fallbackBlurPaint.alpha = (210f * pulse).roundToInt().coerceIn(0, 255)
        canvas.drawRect(safeRectF, fallbackBlurPaint)
        fallbackRimPaint.alpha = (150f * pulse).roundToInt().coerceIn(0, 255)
        canvas.drawRect(safeRectF, fallbackRimPaint)

        canvas.restore()
    }
}

/**
 * Floating Apple-capsule cancel & progress pill rendered outside the GIF recording region.
 */
@SuppressLint("ClickableViewAccessibility")
internal class GifRecordControlPillView(
    context: Context,
    isDark: Boolean,
    private val onCancelClick: () -> Unit
) : FrameLayout(context) {

    private var targetProgressFrac: Float = 0f
    private var displayedProgressFrac: Float = 0f
    private var pulsePhaseSec: Float = 0f
    private val recDotView: RecordingDotView
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDark) 0x33FFFFFF else 0x20000000
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var progressShader: LinearGradient? = null
    private var cachedProgressLeft = Float.NaN
    private var cachedProgressRight = Float.NaN
    private val trackRect = RectF()
    private val progressRect = RectF()
    private val density = context.resources.displayMetrics.density

    init {
        val cornerPx = dp(OverlayDesignTokens.PILL_RADIUS_DP.toFloat())
        val style = HyperMaterialHelper.createMediaBadgeStyle(context, cornerPx, isDark)
        background = style.background
        elevation = dp(6f)
        isClickable = true
        isFocusable = false
        setPadding(dpInt(14f), dpInt(8f), dpInt(12f), dpInt(10f))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = false
            isFocusable = false
        }

        recDotView = RecordingDotView(context)
        val label = TextView(context).apply {
            text = "录制动图中"
            setTextColor(style.textColor)
            setShadowLayer(dp(1.5f), 0f, 0f, style.shadowColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSingleLine = true
        }
        val divider = View(context).apply {
            setBackgroundColor(if (isDark) OverlayDesignTokens.DARK_DIVIDER else OverlayDesignTokens.LIGHT_DIVIDER)
        }
        val closeGlyph = OverlayDesignTokens.CloseGlyphView(
            context = context,
            initialColor = style.textColor,
            strokeDp = 1.6f,
            insetFraction = 0.24f
        ).apply {
            alpha = 0.84f
        }

        row.addView(
            recDotView,
            LinearLayout.LayoutParams(dpInt(12f), dpInt(12f)).apply {
                marginEnd = dpInt(6f)
            }
        )
        row.addView(label)
        row.addView(
            divider,
            LinearLayout.LayoutParams(dpInt(0.75f).coerceAtLeast(1), dpInt(11f)).apply {
                marginStart = dpInt(9f)
                marginEnd = dpInt(8f)
            }
        )
        row.addView(
            closeGlyph,
            LinearLayout.LayoutParams(dpInt(15f), dpInt(15f))
        )
        addView(
            row,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(0.93f)
                        .scaleY(0.93f)
                        .setDuration(75L)
                        .setInterpolator(OverlayDesignTokens.appleSmoothInterpolator())
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(210L)
                        .setInterpolator(OverlayDesignTokens.appleSpringInterpolator(0.72f, 12f))
                        .start()
                }
            }
            false
        }

        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onCancelClick()
        }
        setWillNotDraw(false)
    }

    fun setProgress(progress: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        if (targetProgressFrac == clamped) return
        targetProgressFrac = clamped
        invalidate()
    }

    fun onAuroraTick(phaseSec: Float) {
        pulsePhaseSec = phaseSec
        val breath = 0.36f + 0.64f * (0.5f + 0.5f * sin(phaseSec * 3.8f))
        recDotView.pulseAlpha = breath
        if (abs(targetProgressFrac - displayedProgressFrac) > 0.001f) {
            displayedProgressFrac += (targetProgressFrac - displayedProgressFrac) * 0.22f
            invalidate()
        } else if (displayedProgressFrac != targetProgressFrac) {
            displayedProgressFrac = targetProgressFrac
            invalidate()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val insetX = dp(20f)
        if (w <= insetX * 2f + dp(8f) || h <= dp(12f)) return
        val left = insetX
        val right = w - insetX
        val barH = dp(2.0f)
        val top = h - dp(4.5f)
        trackRect.set(left, top, right, top + barH)
        canvas.drawRoundRect(trackRect, barH * 0.5f, barH * 0.5f, trackPaint)
        val fillR = left + (right - left) * displayedProgressFrac
        if (fillR > left + 1f) {
            if (progressShader == null || cachedProgressLeft != left || cachedProgressRight != right) {
                cachedProgressLeft = left
                cachedProgressRight = right
                progressShader = LinearGradient(
                    left, top, right, top,
                    intArrayOf(0xFFFF7F5C.toInt(), 0xFFA78BFA.toInt(), 0xFF4F9EFF.toInt()),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
                progressPaint.shader = progressShader
            }
            progressRect.set(left, top, fillR, top + barH)
            canvas.drawRoundRect(progressRect, barH * 0.5f, barH * 0.5f, progressPaint)
        }
    }

    private class RecordingDotView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF453A.toInt()
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF453A.toInt()
        }

        var pulseAlpha: Float = 1f
            set(value) {
                val c = value.coerceIn(0.25f, 1f)
                if (abs(field - c) < 0.01f) return
                field = c
                invalidate()
            }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val coreR = 3.2f * density
            val haloR = 5.4f * density
            haloPaint.alpha = (pulseAlpha * 72f).roundToInt().coerceIn(0, 255)
            corePaint.alpha = ((0.55f + 0.45f * pulseAlpha) * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, haloR, haloPaint)
            canvas.drawCircle(cx, cy, coreR, corePaint)
        }
    }

    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density).roundToInt()
}
