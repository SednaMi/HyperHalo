package com.hyperhalo.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator

/**
 * Super-XiaoAi Focus Notification inspired iridescent rotating neon halo.
 *
 * - Charging mode (default): uses software layer + BlurMaskFilter for a wide bloom while charging.
 * - Ambient / card mode ([enableAmbient] / [startAmbient]): switches to pure GPU hardware-accelerated
 *   multi-pass translucent strokes so dragging & sidebar scrolling stay locked at 120 FPS with zero
 *   software-bitmap CPU overhead.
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

    /** Thin variant for halos that sit inside a card (no wide bloom spilling over content). */
    var compact: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyStyle()
            invalidate()
        }

    private var hardwareGlow: Boolean = false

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
    }

    private val softHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val crispRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private var ambientPeakOnAttach = -1f
    private var rotateAnimator: ValueAnimator? = null
    private var fadeAnimator: ValueAnimator? = null

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        applyStyle()
    }

    private fun applyStyle() {
        if (hardwareGlow) {
            outerBloomPaint.maskFilter = null
            softHaloPaint.maskFilter = null
            midGlowPaint.maskFilter = null
            if (compact) {
                outerBloomPaint.strokeWidth = dp(6.0f)
                softHaloPaint.strokeWidth = dp(3.8f)
                midGlowPaint.strokeWidth = dp(2.2f)
                crispRimPaint.strokeWidth = dp(1.3f)
            } else {
                outerBloomPaint.strokeWidth = dp(11f)
                softHaloPaint.strokeWidth = dp(6.8f)
                midGlowPaint.strokeWidth = dp(3.8f)
                crispRimPaint.strokeWidth = dp(1.8f)
            }
        } else if (compact) {
            outerBloomPaint.strokeWidth = dp(4f)
            outerBloomPaint.maskFilter = BlurMaskFilter(dp(5f), BlurMaskFilter.Blur.NORMAL)
            midGlowPaint.strokeWidth = dp(2.4f)
            midGlowPaint.maskFilter = BlurMaskFilter(dp(2.5f), BlurMaskFilter.Blur.NORMAL)
            crispRimPaint.strokeWidth = dp(1.4f)
        } else {
            outerBloomPaint.strokeWidth = dp(11f)
            outerBloomPaint.maskFilter = BlurMaskFilter(dp(14f), BlurMaskFilter.Blur.NORMAL)
            midGlowPaint.strokeWidth = dp(5f)
            midGlowPaint.maskFilter = BlurMaskFilter(dp(5f), BlurMaskFilter.Blur.NORMAL)
            crispRimPaint.strokeWidth = dp(2.4f)
        }
    }

    /** Fades the halo in to [peak] and keeps the gradient rotating on GPU until [stopAmbient] / detach. */
    fun startAmbient(peak: Float = 0.6f, periodMs: Long = 5200L, fadeInMs: Long = 320L) {
        stopAmbient()
        if (!hardwareGlow) {
            hardwareGlow = true
            setLayerType(LAYER_TYPE_NONE, null)
            applyStyle()
        }
        val target = peak.coerceIn(0f, 1f)
        fadeAnimator = ValueAnimator.ofFloat(0f, target).apply {
            duration = fadeInMs
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener { progress = it.animatedValue as Float }
            start()
        }
        rotateAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = periodMs
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { sweepAngle = it.animatedValue as Float }
            start()
        }
    }

    /** Starts the ambient halo as soon as the view is attached (and stops it on detach). */
    fun enableAmbient(peak: Float = 0.6f) {
        if (!hardwareGlow) {
            hardwareGlow = true
            setLayerType(LAYER_TYPE_NONE, null)
            applyStyle()
        }
        ambientPeakOnAttach = peak
        if (isAttachedToWindow) startAmbient(peak)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (ambientPeakOnAttach >= 0f) startAmbient(ambientPeakOnAttach)
    }

    fun stopAmbient() {
        fadeAnimator?.cancel()
        fadeAnimator = null
        rotateAnimator?.cancel()
        rotateAnimator = null
    }

    override fun onDetachedFromWindow() {
        stopAmbient()
        super.onDetachedFromWindow()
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

        val breathe = if (hardwareGlow) 0f else dp(6f) * (1f - progress)
        val minInset = if (compact) dp(0.5f) else dp(6f)
        val inset = (haloInsetPx - breathe).coerceAtLeast(minInset)
        drawRect.set(inset, inset, width - inset, height - inset)
        if (drawRect.width() <= 0f || drawRect.height() <= 0f) return
        val maxR = minOf(drawRect.width(), drawRect.height()) / 2f
        val drawRadius = (if (compact) cornerRadiusPx - inset else cornerRadiusPx).coerceIn(0f, maxR)

        if (hardwareGlow) {
            outerBloomPaint.shader = activeShader
            outerBloomPaint.alpha = (progress * 44f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, outerBloomPaint)

            softHaloPaint.shader = activeShader
            softHaloPaint.alpha = (progress * 88f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, softHaloPaint)

            midGlowPaint.shader = activeShader
            midGlowPaint.alpha = (progress * 155f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, midGlowPaint)

            crispRimPaint.shader = activeShader
            crispRimPaint.alpha = (progress * 235f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, crispRimPaint)
        } else {
            outerBloomPaint.shader = activeShader
            outerBloomPaint.alpha = (progress * 215f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, outerBloomPaint)

            midGlowPaint.shader = activeShader
            midGlowPaint.alpha = (progress * 240f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, midGlowPaint)

            crispRimPaint.shader = activeShader
            crispRimPaint.alpha = (progress * 255f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, crispRimPaint)
        }
    }

    private fun dp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        resources.displayMetrics
    )
}
