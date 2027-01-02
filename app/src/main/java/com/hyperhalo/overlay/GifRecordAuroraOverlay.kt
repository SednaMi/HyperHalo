package com.hyperhalo.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.hyperhalo.core.HyperMaterialHelper
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full-screen touch-through optical viewfinder frame rendered strictly OUTSIDE [safeRect] during
 * region GIF recording (`canvas.clipOutRect(safeRect)` guarantees zero overlay pixels pollute
 * the recorded output GIF).
 *
 * Uses a rounded-rect AGSL shader (API 33+) centered on an optically expanded `outerFrameRect`
 * drawn only across the 4 non-overlapping exterior strips, paired with a subtle dark contrast
 * groove and 4 crisp rounded corner brackets. Pure hardware rendering (`LAYER_TYPE_NONE`) on all
 * API levels.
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
            if (OverlayDesignTokens.isReducedMotion() || lastPhaseSec.isNaN()) {
                displayedProgressFrac = clamped
            }
            invalidate()
        }

    var auroraPhaseSec: Float = 0f
        set(value) {
            val dt = if (lastPhaseSec.isNaN()) 0f else (value - lastPhaseSec).coerceIn(0f, 0.1f)
            lastPhaseSec = value
            field = value
            val k = if (dt > 0f) OverlayDesignTokens.dampFactor(12f, dt) else 1f
            if (abs(progressFrac - displayedProgressFrac) > 0.001f) {
                displayedProgressFrac += (progressFrac - displayedProgressFrac) * k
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

    private var lastPhaseSec: Float = Float.NaN
    private var displayedProgressFrac: Float = 0f
    private val density = context.resources.displayMetrics.density
    private var agslShader: Any? = null // RuntimeShader on API 33+
    private val agslPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Dark optical contrast groove so the bright aurora rim reads cleanly on pure-white apps
    private val contrastGroovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4.2f)
        color = 0x54000000
    }

    // Crisp rounded corner L-brackets matching HyperOS selection viewfinder DNA
    private val bracketShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(4.2f)
        color = 0x6B000000
    }
    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(2.6f)
        color = 0xFAFFFFFF.toInt()
    }
    private val bracketPath = Path()
    private val arcRect = RectF()
    private val outerFrameRect = RectF()
    private var cachedBracketL = Float.NaN
    private var cachedBracketT = Float.NaN
    private var cachedBracketR = Float.NaN
    private var cachedBracketB = Float.NaN
    private var cachedBracketRadius = Float.NaN

    // Pure hardware-accelerated API 31-32 fallback strokes (no software BlurMaskFilter)
    private val fallbackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val fallbackStrokeWidthsDp = floatArrayOf(14f, 7f, 2.8f)
    private val fallbackStrokeAlphas = floatArrayOf(58f, 125f, 240f)
    private val shaderMatrix = Matrix()
    private var sweepShader: SweepGradient? = null
    private var cachedCx = -1f
    private var cachedCy = -1f

    init {
        setLayerType(LAYER_TYPE_NONE, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            agslShader = HyperAuroraShaders.createGifRecordAuroraShader()
        }
    }

    private fun dp(v: Float): Float = v * density

    private fun rebuildCornerBracketsIfNeeded(rect: RectF, radiusPx: Float) {
        if (cachedBracketL == rect.left &&
            cachedBracketT == rect.top &&
            cachedBracketR == rect.right &&
            cachedBracketB == rect.bottom &&
            cachedBracketRadius == radiusPx
        ) {
            return
        }
        cachedBracketL = rect.left
        cachedBracketT = rect.top
        cachedBracketR = rect.right
        cachedBracketB = rect.bottom
        cachedBracketRadius = radiusPx
        bracketPath.rewind()
        val arm = min(dp(14f), min(rect.width(), rect.height()) * 0.25f)
        val r = min(radiusPx, arm * 0.92f).coerceAtLeast(1f)
        val d = r * 2f
        val l = rect.left
        val t = rect.top
        val ri = rect.right
        val b = rect.bottom

        // Top-left
        bracketPath.moveTo(l, t + arm)
        bracketPath.lineTo(l, t + r)
        arcRect.set(l, t, l + d, t + d)
        bracketPath.arcTo(arcRect, 180f, 90f, false)
        bracketPath.lineTo(l + arm, t)

        // Top-right
        bracketPath.moveTo(ri - arm, t)
        bracketPath.lineTo(ri - r, t)
        arcRect.set(ri - d, t, ri, t + d)
        bracketPath.arcTo(arcRect, 270f, 90f, false)
        bracketPath.lineTo(ri, t + arm)

        // Bottom-right
        bracketPath.moveTo(ri, b - arm)
        bracketPath.lineTo(ri, b - r)
        arcRect.set(ri - d, b - d, ri, b)
        bracketPath.arcTo(arcRect, 0f, 90f, false)
        bracketPath.lineTo(ri - arm, b)

        // Bottom-left
        bracketPath.moveTo(l + arm, b)
        bracketPath.lineTo(l + r, b)
        arcRect.set(l, b - d, l + d, b)
        bracketPath.arcTo(arcRect, 90f, 90f, false)
        bracketPath.lineTo(l, b - arm)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0 || safeRect.isEmpty || intensityFrac <= 0.004f) return

        // Expand frame outward so even rounded inner AA edges stay strictly outside safeRect corners
        val maxR = min(safeRect.width(), safeRect.height()) * 0.25f
        val frameRadius = min(dp(12f), maxR).coerceAtLeast(dp(2f))
        val rimWidthPx = dp(2.8f)
        val frameGap = (frameRadius * 0.293f + rimWidthPx * 0.55f + dp(1.2f)).coerceAtLeast(dp(4.0f))
        outerFrameRect.set(
            safeRect.left - frameGap,
            safeRect.top - frameGap,
            safeRect.right + frameGap,
            safeRect.bottom + frameGap
        )

        // Belt-and-suspenders hardware clip: zero pixels can ever enter the recorded GIF rect
        canvas.save()
        canvas.clipOutRect(safeRect)

        // 1. Dark optical contrast groove so the bright rim stands out on pure-white apps
        contrastGroovePaint.alpha = (0x54 * intensityFrac).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(outerFrameRect, frameRadius, frameRadius, contrastGroovePaint)

        // 2. Iridescent rim & vivid outer aura strictly across 4 exterior strips
        val spreadPx = dp(16f + 3f * displayedProgressFrac)
        val pad = (spreadPx * 2.0f).roundToInt()
        val drawL = (outerFrameRect.left - pad).coerceAtLeast(0f)
        val drawT = (outerFrameRect.top - pad).coerceAtLeast(0f)
        val drawR = (outerFrameRect.right + pad).coerceAtMost(width.toFloat())
        val drawB = (outerFrameRect.bottom + pad).coerceAtMost(height.toFloat())
        val safeL = safeRect.left.toFloat()
        val safeT = safeRect.top.toFloat()
        val safeRi = safeRect.right.toFloat()
        val safeB = safeRect.bottom.toFloat()

        var drawnWithAgsl = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val rs = agslShader as? RuntimeShader
            if (rs != null) {
                rs.setFloatUniform(
                    "uRect",
                    outerFrameRect.left,
                    outerFrameRect.top,
                    outerFrameRect.right,
                    outerFrameRect.bottom
                )
                rs.setFloatUniform("uCornerRadius", frameRadius)
                rs.setFloatUniform("uRimWidth", rimWidthPx)
                rs.setFloatUniform("uSpread", spreadPx)
                rs.setFloatUniform("uTime", auroraPhaseSec)
                rs.setFloatUniform("uIntensity", intensityFrac)
                rs.setFloatUniform("uProgress", displayedProgressFrac)
                agslPaint.shader = rs
                if (safeT > drawT) canvas.drawRect(drawL, drawT, drawR, safeT, agslPaint)
                if (drawB > safeB) canvas.drawRect(drawL, safeB, drawR, drawB, agslPaint)
                if (safeL > drawL && safeB > safeT) canvas.drawRect(drawL, safeT, safeL, safeB, agslPaint)
                if (drawR > safeRi && safeB > safeT) canvas.drawRect(safeRi, safeT, drawR, safeB, agslPaint)
                drawnWithAgsl = true
            }
        }

        if (!drawnWithAgsl) {
            // Pure hardware feathered round-rect fallback for API 31-32
            val cx = outerFrameRect.centerX()
            val cy = outerFrameRect.centerY()
            if (sweepShader == null || cachedCx != cx || cachedCy != cy) {
                cachedCx = cx
                cachedCy = cy
                sweepShader = SweepGradient(
                    cx,
                    cy,
                    HyperAuroraShaders.AURORA_COLORS,
                    HyperAuroraShaders.AURORA_POSITIONS
                )
                fallbackStrokePaint.shader = sweepShader
            }
            val reducedMotion = OverlayDesignTokens.isReducedMotion()
            sweepShader?.let { s ->
                shaderMatrix.setRotate(if (reducedMotion) 0f else auroraPhaseSec * 46f, cx, cy)
                s.setLocalMatrix(shaderMatrix)
            }
            val pulse = if (reducedMotion) {
                intensityFrac
            } else {
                (0.92f + 0.08f * sin(auroraPhaseSec * 2.4f)) * intensityFrac
            }
            for (i in fallbackStrokeWidthsDp.indices) {
                fallbackStrokePaint.strokeWidth = dp(fallbackStrokeWidthsDp[i])
                fallbackStrokePaint.alpha = (fallbackStrokeAlphas[i] * pulse).roundToInt().coerceIn(0, 255)
                canvas.drawRoundRect(outerFrameRect, frameRadius, frameRadius, fallbackStrokePaint)
            }
        }

        // 3. Crisp rounded corner viewfinder L-brackets (cached across 120Hz frames)
        rebuildCornerBracketsIfNeeded(outerFrameRect, frameRadius)
        bracketShadowPaint.alpha = (0x6B * intensityFrac).roundToInt().coerceIn(0, 255)
        bracketPaint.alpha = (0xFA * intensityFrac).roundToInt().coerceIn(0, 255)
        canvas.drawPath(bracketPath, bracketShadowPaint)
        canvas.drawPath(bracketPath, bracketPaint)

        canvas.restore()
    }
}

/**
 * Floating Liquid Glass capsule with a circular iridescent progress-ring stop button rendered
 * outside the GIF recording region.
 */
@SuppressLint("ClickableViewAccessibility")
internal class GifRecordControlPillView(
    context: Context,
    isDark: Boolean,
    private val onCancelClick: () -> Unit
) : FrameLayout(context) {

    private var targetProgressFrac: Float = 0f
    private var displayedProgressFrac: Float = 0f
    private var lastPhaseSec: Float = Float.NaN
    private val recDotView: RecordingDotView
    private val progressCloseView: CircularProgressCloseView
    private val density = context.resources.displayMetrics.density

    init {
        val cornerPx = dp(OverlayDesignTokens.PILL_RADIUS_DP.toFloat())
        val style = HyperMaterialHelper.createMediaBadgeStyle(context, cornerPx, isDark)
        background = style.background
        elevation = dp(8f)
        isClickable = true
        isFocusable = false
        setPadding(dpInt(12f), dpInt(6f), dpInt(6f), dpInt(6f))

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
        progressCloseView = CircularProgressCloseView(
            context = context,
            isDark = isDark,
            glyphColor = style.textColor
        )

        row.addView(
            recDotView,
            LinearLayout.LayoutParams(dpInt(12f), dpInt(12f)).apply {
                marginEnd = dpInt(6f)
            }
        )
        row.addView(
            label,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dpInt(8f)
            }
        )
        row.addView(
            progressCloseView,
            LinearLayout.LayoutParams(dpInt(24f), dpInt(24f))
        )
        addView(
            row,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        setOnTouchListener { v, event ->
            if (OverlayDesignTokens.isReducedMotion()) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(0.93f)
                        .scaleY(0.93f)
                        .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                        .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                        .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                        .start()
                }
            }
            false
        }

        setOnClickListener {
            OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK, force = true)
            onCancelClick()
        }
    }

    override fun onDetachedFromWindow() {
        animate().cancel()
        super.onDetachedFromWindow()
    }

    fun setProgress(progress: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        if (targetProgressFrac == clamped) return
        targetProgressFrac = clamped
        if (OverlayDesignTokens.isReducedMotion()) {
            displayedProgressFrac = clamped
            progressCloseView.progress = clamped
        }
    }

    fun onAuroraTick(phaseSec: Float) {
        val dt = if (lastPhaseSec.isNaN()) 0f else (phaseSec - lastPhaseSec).coerceIn(0f, 0.1f)
        lastPhaseSec = phaseSec
        if (!OverlayDesignTokens.isReducedMotion()) {
            val breath = 0.36f + 0.64f * (0.5f + 0.5f * sin(phaseSec * 3.8f))
            recDotView.pulseAlpha = breath
        } else {
            recDotView.pulseAlpha = 1f
        }
        val k = if (dt > 0f) OverlayDesignTokens.dampFactor(12f, dt) else 1f
        if (abs(targetProgressFrac - displayedProgressFrac) > 0.001f) {
            displayedProgressFrac += (targetProgressFrac - displayedProgressFrac) * k
            progressCloseView.progress = displayedProgressFrac
        } else if (displayedProgressFrac != targetProgressFrac) {
            displayedProgressFrac = targetProgressFrac
            progressCloseView.progress = displayedProgressFrac
        }
    }

    private class CircularProgressCloseView(
        context: Context,
        isDark: Boolean,
        glyphColor: Int
    ) : FrameLayout(context) {
        private val density = context.resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDark) 0x1AFFFFFF else 0x10000000
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
            color = if (isDark) 0x30FFFFFF else 0x22000000
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2.0f * density
        }
        private val arcRect = RectF()
        private var ringShader: SweepGradient? = null
        private val ringMatrix = Matrix()
        private var cachedCx = -1f
        private var cachedCy = -1f

        var progress: Float = 0f
            set(value) {
                val c = value.coerceIn(0f, 1f)
                if (abs(field - c) < 0.001f) return
                field = c
                invalidate()
            }

        init {
            setWillNotDraw(false)
            isClickable = false
            isFocusable = false
            val glyphSize = (11f * density).roundToInt()
            val closeGlyph = OverlayDesignTokens.CloseGlyphView(
                context = context,
                initialColor = glyphColor,
                strokeDp = 1.55f,
                insetFraction = 0.24f
            ).apply {
                alpha = 0.90f
            }
            addView(closeGlyph, LayoutParams(glyphSize, glyphSize, Gravity.CENTER))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val maxR = min(cx, cy)
            if (maxR <= 2f) return
            val ringInset = 1.5f * density
            val r = (maxR - ringInset).coerceAtLeast(1f)
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, trackPaint)
            if (progress > 0.004f) {
                if (ringShader == null || cachedCx != cx || cachedCy != cy) {
                    cachedCx = cx
                    cachedCy = cy
                    val shader = SweepGradient(
                        cx,
                        cy,
                        HyperAuroraShaders.AURORA_COLORS,
                        HyperAuroraShaders.AURORA_POSITIONS
                    )
                    ringMatrix.setRotate(-90f, cx, cy)
                    shader.setLocalMatrix(ringMatrix)
                    ringShader = shader
                    arcPaint.shader = shader
                }
                arcRect.set(cx - r, cy - r, cx + r, cy + r)
                canvas.drawArc(arcRect, -90f, progress * 360f, false, arcPaint)
            }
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
            val coreR = 3.0f * density
            val haloR = 5.0f * density
            haloPaint.alpha = (pulseAlpha * 72f).roundToInt().coerceIn(0, 255)
            corePaint.alpha = ((0.55f + 0.45f * pulseAlpha) * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, haloR, haloPaint)
            canvas.drawCircle(cx, cy, coreR, corePaint)
        }
    }

    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density).roundToInt()
}
