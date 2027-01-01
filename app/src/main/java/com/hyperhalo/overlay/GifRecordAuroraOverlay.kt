package com.hyperhalo.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.hyperhalo.core.HyperMaterialHelper
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full-screen touch-through aurora halo rendered strictly OUTSIDE [safeRect] during region GIF
 * recording (`canvas.clipOutRect(safeRect)` guarantees zero overlay pixels pollute the output GIF).
 *
 * Replaces the legacy red rectangle with a Super-XiaoAi / Screen Recognition style bottom-lit
 * iridescent aurora glow and soft perimeter shimmer.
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
            invalidate()
        }

    var intensityFrac: Float = 1f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val midHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val bottomDomePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomBarPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val domeMatrix = Matrix()
    private val barMatrix = Matrix()
    private val bottomDomeShader = RadialGradient(
        0f,
        0f,
        1f,
        intArrayOf(
            Color.argb(255, 255, 136, 132),
            Color.argb(173, 167, 139, 250),
            Color.argb(92, 79, 158, 255),
            Color.TRANSPARENT
        ),
        floatArrayOf(0f, 0.38f, 0.72f, 1f),
        Shader.TileMode.CLAMP
    )
    private val bottomBarShader = LinearGradient(
        0f, 0f, 1f, 0f,
        intArrayOf(
            Color.TRANSPARENT,
            Color.argb(255, 255, 148, 108),
            Color.argb(255, 255, 226, 244),
            Color.argb(255, 102, 186, 255),
            Color.TRANSPARENT
        ),
        floatArrayOf(0f, 0.18f, 0.50f, 0.82f, 1f),
        Shader.TileMode.CLAMP
    )

    private val haloRect = RectF()
    private val barRect = RectF()
    private val shaderMatrix = Matrix()
    private var sweepShader: SweepGradient? = null
    private var cachedCx = -1f
    private var cachedCy = -1f
    private val density = context.resources.displayMetrics.density

    init {
        setLayerType(LAYER_TYPE_NONE, null)
        outerHaloPaint.strokeWidth = dp(18f)
        midHaloPaint.strokeWidth = dp(9f)
        rimPaint.strokeWidth = dp(2.2f)
        bottomDomePaint.shader = bottomDomeShader
        bottomBarPaint.shader = bottomBarShader
    }

    private fun dp(v: Float): Float = v * density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0 || safeRect.isEmpty || intensityFrac <= 0.005f) return

        val pulse = (0.88f + 0.12f * sin(auroraPhaseSec * 3.1f)) * intensityFrac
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
            outerHaloPaint.shader = sweepShader
            midHaloPaint.shader = sweepShader
            rimPaint.shader = sweepShader
        }
        sweepShader?.let { s ->
            shaderMatrix.setRotate(auroraPhaseSec * 68f, cx, cy)
            s.setLocalMatrix(shaderMatrix)
        }

        // Clip out safeRect so every rendered pixel stays strictly OUTSIDE the recorded GIF region.
        canvas.save()
        canvas.clipOutRect(safeRect)

        val corner = min(dp(14f), min(safeRect.width(), safeRect.height()) * 0.25f)
        val baseOutset = dp(2.4f)
        haloRect.set(
            (safeRect.left - baseOutset).coerceAtLeast(1f),
            (safeRect.top - baseOutset).coerceAtLeast(1f),
            (safeRect.right + baseOutset).coerceAtMost(width - 1f),
            (safeRect.bottom + baseOutset).coerceAtMost(height - 1f)
        )

        // Subtle outward-only iridescent halo around selection perimeter
        outerHaloPaint.alpha = (46f * pulse).roundToInt().coerceIn(0, 255)
        midHaloPaint.alpha = (98f * pulse).roundToInt().coerceIn(0, 255)
        rimPaint.alpha = (218f * pulse).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(haloRect, corner, corner, outerHaloPaint)
        canvas.drawRoundRect(haloRect, corner, corner, midHaloPaint)
        canvas.drawRoundRect(haloRect, corner, corner, rimPaint)

        // Bottom-lit aurora dome & glowing light bar anchored strictly below safeRect.bottom
        val selW = safeRect.width().toFloat().coerceAtLeast(dp(48f))
        val driftX = selW * 0.10f * sin(auroraPhaseSec * 2.4f)
        val domeR = maxOf(dp(44f), selW * (0.44f + 0.08f * progressFrac))
        val domeCy = safeRect.bottom + dp(6f)
        val domeAlpha = (145f * pulse).roundToInt().coerceIn(0, 255)
        domeMatrix.setScale(domeR, domeR)
        domeMatrix.postTranslate(cx + driftX, domeCy)
        bottomDomeShader.setLocalMatrix(domeMatrix)
        bottomDomePaint.alpha = domeAlpha
        val domeTop = safeRect.bottom.toFloat()
        val domeBottom = (safeRect.bottom + domeR * 0.58f).coerceAtMost(height.toFloat())
        canvas.drawRect(
            (safeRect.left - domeR * 0.25f).coerceAtLeast(0f),
            domeTop,
            (safeRect.right + domeR * 0.25f).coerceAtMost(width.toFloat()),
            domeBottom,
            bottomDomePaint
        )

        // Crisp luminous bottom-edge bar that sweeps across as progress advances
        val barH = dp(4.5f)
        val barTop = (safeRect.bottom + dp(1.5f)).coerceAtMost(height - barH)
        val barHalf = (selW * 0.42f + selW * 0.08f * progressFrac)
        val barL = (cx - barHalf).coerceAtLeast(1f)
        val barR = (cx + barHalf).coerceAtMost(width - 1f)
        val barAlpha = (232f * pulse).roundToInt().coerceIn(0, 255)
        barMatrix.setScale((barR - barL).coerceAtLeast(1f), 1f)
        barMatrix.postTranslate(barL, barTop)
        bottomBarShader.setLocalMatrix(barMatrix)
        bottomBarPaint.alpha = barAlpha
        barRect.set(barL, barTop, barR, barTop + barH)
        canvas.drawRoundRect(barRect, barH * 0.5f, barH * 0.5f, bottomBarPaint)

        canvas.restore()
    }
}

/**
 * Floating touchable cancel & progress pill rendered outside the GIF recording region.
 */
internal class GifRecordControlPillView(
    context: Context,
    isDark: Boolean,
    private val onCancelClick: () -> Unit
) : FrameLayout(context) {

    private var progressFrac: Float = 0f
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDark) 0x38FFFFFF else 0x26000000
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var progressShader: LinearGradient? = null
    private var cachedProgressLeft = Float.NaN
    private var cachedProgressRight = Float.NaN
    private val trackRect = RectF()
    private val progressRect = RectF()
    private val density = context.resources.displayMetrics.density

    init {
        val cornerPx = dp(18f)
        val style = HyperMaterialHelper.createMediaBadgeStyle(context, cornerPx, isDark)
        background = style.background
        elevation = dp(6f)
        isClickable = true
        isFocusable = false
        setPadding(dpInt(14f), dpInt(6f), dpInt(14f), dpInt(9f))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = false
            isFocusable = false
        }
        val label = TextView(context).apply {
            text = "录制动图中 · 取消"
            setTextColor(style.textColor)
            setShadowLayer(dp(2f), 0f, 0f, style.shadowColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
        }
        val closeGlyph = TextView(context).apply {
            text = "✕"
            setTextColor(style.textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            alpha = 0.85f
            setPadding(dpInt(6f), 0, 0, 0)
        }
        row.addView(label)
        row.addView(closeGlyph)
        addView(
            row,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onCancelClick()
        }
        setWillNotDraw(false)
    }

    fun setProgress(progress: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        if (progressFrac == clamped) return
        progressFrac = clamped
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= dp(24f) || h <= dp(10f)) return
        val left = dp(14f)
        val right = w - dp(14f)
        val barH = dp(2.4f)
        val top = h - dp(5.5f)
        trackRect.set(left, top, right, top + barH)
        canvas.drawRoundRect(trackRect, barH * 0.5f, barH * 0.5f, trackPaint)
        val fillR = left + (right - left) * progressFrac
        if (fillR > left + 1f) {
            if (progressShader == null || cachedProgressLeft != left || cachedProgressRight != right) {
                cachedProgressLeft = left
                cachedProgressRight = right
                progressShader = LinearGradient(
                    left, top, right, top,
                    intArrayOf(0xFFFF8866.toInt(), 0xFFA78BFA.toInt(), 0xFF4F9EFF.toInt()),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
                progressPaint.shader = progressShader
            }
            progressRect.set(left, top, fillR, top + barH)
            canvas.drawRoundRect(progressRect, barH * 0.5f, barH * 0.5f, progressPaint)
        }
    }

    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density).roundToInt()
}
