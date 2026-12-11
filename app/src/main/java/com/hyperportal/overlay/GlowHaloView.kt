package com.hyperportal.overlay

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.TypedValue
import android.view.View

/**
 * Super-XiaoAi Focus Notification inspired iridescent rotating neon halo.
 * Uses software layer so BlurMaskFilter renders a smooth multi-layer glow
 * around the target text or image region while charging.
 */
class GlowHaloView(context: Context) : View(context) {

    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    var sweepAngle: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    var cornerRadiusPx: Float = dp(22f)
    var haloInsetPx: Float = dp(20f)

    private val haloColors = intArrayOf(
        0xFFFF9A44.toInt(),
        0xFFFF6B8B.toInt(),
        0xFFA78BFA.toInt(),
        0xFF60A5FA.toInt(),
        0xFFE0F2FE.toInt(),
        0xFFFF9A44.toInt()
    )
    private val haloPositions = floatArrayOf(0f, 0.2f, 0.44f, 0.68f, 0.85f, 1f)

    private var shader: SweepGradient? = null
    private var shaderW = -1
    private var shaderH = -1
    private val shaderMatrix = Matrix()
    private val drawRect = RectF()

    private val outerBloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(11f)
        maskFilter = BlurMaskFilter(dp(14f), BlurMaskFilter.Blur.NORMAL)
    }

    private val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(5f)
        maskFilter = BlurMaskFilter(dp(5f), BlurMaskFilter.Blur.NORMAL)
    }

    private val crispRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
    }

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (progress <= 0.01f || width <= 0 || height <= 0) return

        val cx = width / 2f
        val cy = height / 2f
        if (shader == null || shaderW != width || shaderH != height) {
            shaderW = width
            shaderH = height
            shader = SweepGradient(cx, cy, haloColors, haloPositions)
        }

        val activeShader = shader ?: return
        shaderMatrix.setRotate(sweepAngle, cx, cy)
        activeShader.setLocalMatrix(shaderMatrix)

        val breathe = dp(6f) * (1f - progress)
        val inset = (haloInsetPx - breathe).coerceAtLeast(dp(6f))
        drawRect.set(inset, inset, width - inset, height - inset)
        if (drawRect.width() <= 0f || drawRect.height() <= 0f) return

        outerBloomPaint.shader = activeShader
        outerBloomPaint.alpha = (progress * 215f).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(drawRect, cornerRadiusPx, cornerRadiusPx, outerBloomPaint)

        midGlowPaint.shader = activeShader
        midGlowPaint.alpha = (progress * 240f).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(drawRect, cornerRadiusPx, cornerRadiusPx, midGlowPaint)

        crispRimPaint.shader = activeShader
        crispRimPaint.alpha = (progress * 255f).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(drawRect, cornerRadiusPx, cornerRadiusPx, crispRimPaint)
    }

    private fun dp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        resources.displayMetrics
    )
}
