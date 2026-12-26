package com.hyperhalo.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator

/**
 * Super-XiaoAi Focus Notification inspired iridescent rotating neon halo.
 *
 * Uses pure GPU hardware-accelerated multi-pass strokes with Gaussian-like alpha falloff
 * for both charging and ambient/card modes so rendering stays locked at 120Hz with zero
 * CPU software-layer stalls or hard edge clipping.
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

    /** Full-screen bezel marquee mode: hugs physical rounded screen edge with lush inward bloom. */
    var edgeMarquee: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyStyle()
            invalidate()
        }

    /** Bottom-up reveal fraction (0f..1f) used during gesture-bar marquee rise animation. */
    var edgeRevealFraction: Float = 1f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    private var ambientMode: Boolean = false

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
    private val leftHalfPath = Path()
    private val rightHalfPath = Path()
    private val leftSegPath = Path()
    private val rightSegPath = Path()
    private val cornerArcRect = RectF()
    private val leftMeasure = PathMeasure()
    private val rightMeasure = PathMeasure()
    private var leftHalfLen = 0f
    private var rightHalfLen = 0f
    private var cachedHalfW = -1
    private var cachedHalfH = -1
    private var cachedHalfInset = -1f
    private var cachedHalfRadius = -1f

    private val wideBloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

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

    private val dp0_5: Float = dp(0.5f)
    private val dp4: Float = dp(4f)

    private var ambientPeakOnAttach = -1f
    private var rotateAnimator: ValueAnimator? = null
    private var fadeAnimator: ValueAnimator? = null

    init {
        setLayerType(LAYER_TYPE_NONE, null)
        applyStyle()
    }

    private fun applyStyle() {
        val cap = if (edgeMarquee) Paint.Cap.ROUND else Paint.Cap.BUTT
        wideBloomPaint.strokeCap = cap
        outerBloomPaint.strokeCap = cap
        softHaloPaint.strokeCap = cap
        midGlowPaint.strokeCap = cap
        crispRimPaint.strokeCap = cap
        when {
            edgeMarquee -> {
                wideBloomPaint.strokeWidth = dp(26f)
                outerBloomPaint.strokeWidth = dp(17f)
                softHaloPaint.strokeWidth = dp(10.5f)
                midGlowPaint.strokeWidth = dp(5.2f)
                crispRimPaint.strokeWidth = dp(2.2f)
            }
            compact -> {
                wideBloomPaint.strokeWidth = dp(5.4f)
                outerBloomPaint.strokeWidth = dp(3.8f)
                softHaloPaint.strokeWidth = dp(2.6f)
                midGlowPaint.strokeWidth = dp(1.7f)
                crispRimPaint.strokeWidth = dp(1.1f)
            }
            else -> {
                wideBloomPaint.strokeWidth = dp(16f)
                outerBloomPaint.strokeWidth = dp(11f)
                softHaloPaint.strokeWidth = dp(7.2f)
                midGlowPaint.strokeWidth = dp(4.2f)
                crispRimPaint.strokeWidth = dp(2.1f)
            }
        }
    }

    private var ambientPeriodMsOnAttach: Long = 5200L
    private var ambientFadeInMsOnAttach: Long = 320L

    /** Fades the halo smoothly from its current state to [peak] while continuing rotation seamlessly. */
    fun startAmbient(peak: Float = 0.6f, periodMs: Long = 5200L, fadeInMs: Long = 320L) {
        ambientMode = true
        ambientPeriodMsOnAttach = periodMs
        ambientFadeInMsOnAttach = fadeInMs
        if (!isAttachedToWindow) {
            // Never start an infinite animator on a detached view (nothing would ever cancel it).
            // Remember the request; onAttachedToWindow starts it.
            pauseAmbient()
            ambientPeakOnAttach = peak
            return
        }
        val fromProgress = progress
        val startAngle = ((sweepAngle % 360f) + 360f) % 360f
        pauseAmbient()
        val target = peak.coerceIn(0f, 1f)
        fadeAnimator = ValueAnimator.ofFloat(fromProgress, target).apply {
            duration = fadeInMs
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener { progress = it.animatedValue as Float }
            start()
        }
        rotateAnimator = ValueAnimator.ofFloat(startAngle, startAngle + 360f).apply {
            duration = periodMs
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { sweepAngle = it.animatedValue as Float }
            start()
        }
    }

    /** Starts the ambient halo as soon as the view is attached (and stops it on detach). */
    fun enableAmbient(peak: Float = 0.6f) {
        ambientMode = true
        ambientPeakOnAttach = peak
        ambientPeriodMsOnAttach = 5200L
        ambientFadeInMsOnAttach = 320L
        if (isAttachedToWindow) startAmbient(peak, ambientPeriodMsOnAttach, ambientFadeInMsOnAttach)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (ambientPeakOnAttach >= 0f && isShown) {
            startAmbient(ambientPeakOnAttach, ambientPeriodMsOnAttach, ambientFadeInMsOnAttach)
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (ambientPeakOnAttach < 0f) return
        if (visibility == VISIBLE && isAttachedToWindow && windowVisibility == VISIBLE) {
            if (rotateAnimator == null) {
                startAmbient(ambientPeakOnAttach, ambientPeriodMsOnAttach, ambientFadeInMsOnAttach)
            }
        } else {
            pauseAmbient()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (ambientPeakOnAttach < 0f) return
        if (visibility == VISIBLE && isAttachedToWindow && isShown) {
            if (rotateAnimator == null) {
                startAmbient(ambientPeakOnAttach, ambientPeriodMsOnAttach, ambientFadeInMsOnAttach)
            }
        } else {
            pauseAmbient()
        }
    }

    private fun pauseAmbient() {
        fadeAnimator?.cancel()
        fadeAnimator = null
        rotateAnimator?.cancel()
        rotateAnimator = null
    }

    fun stopAmbient() {
        ambientPeakOnAttach = -1f
        ambientMode = false
        pauseAmbient()
    }

    override fun onDetachedFromWindow() {
        pauseAmbient()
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
            val nextShader = SweepGradient(cx, cy, haloColors, haloPositions)
            shader = nextShader
            wideBloomPaint.shader = nextShader
            outerBloomPaint.shader = nextShader
            softHaloPaint.shader = nextShader
            midGlowPaint.shader = nextShader
            crispRimPaint.shader = nextShader
        }

        val activeShader = shader ?: return
        shaderMatrix.setRotate(sweepAngle, cx, cy)
        activeShader.setLocalMatrix(shaderMatrix)

        val inset = if (edgeMarquee) {
            haloInsetPx.coerceAtLeast(dp(1.2f))
        } else {
            val halfMaxStroke = wideBloomPaint.strokeWidth * 0.5f + dp0_5
            val breathe = if (ambientMode) 0f else dp4 * (1f - progress)
            (haloInsetPx - breathe).coerceAtLeast(halfMaxStroke)
        }
        drawRect.set(inset, inset, width - inset, height - inset)
        if (drawRect.width() <= 0f || drawRect.height() <= 0f) return
        val maxR = minOf(drawRect.width(), drawRect.height()) / 2f
        val drawRadius = (if (compact) cornerRadiusPx - inset else cornerRadiusPx).coerceIn(0f, maxR)

        when {
            edgeMarquee -> {
                wideBloomPaint.alpha = (progress * 34f).toInt().coerceIn(0, 255)
                outerBloomPaint.alpha = (progress * 72f).toInt().coerceIn(0, 255)
                softHaloPaint.alpha = (progress * 128f).toInt().coerceIn(0, 255)
                midGlowPaint.alpha = (progress * 195f).toInt().coerceIn(0, 255)
                crispRimPaint.alpha = (progress * 245f).toInt().coerceIn(0, 255)
            }
            compact -> {
                wideBloomPaint.alpha = (progress * 22f).toInt().coerceIn(0, 255)
                outerBloomPaint.alpha = (progress * 52f).toInt().coerceIn(0, 255)
                softHaloPaint.alpha = (progress * 98f).toInt().coerceIn(0, 255)
                midGlowPaint.alpha = (progress * 165f).toInt().coerceIn(0, 255)
                crispRimPaint.alpha = (progress * 240f).toInt().coerceIn(0, 255)
            }
            else -> {
                wideBloomPaint.alpha = (progress * 20f).toInt().coerceIn(0, 255)
                outerBloomPaint.alpha = (progress * 48f).toInt().coerceIn(0, 255)
                softHaloPaint.alpha = (progress * 96f).toInt().coerceIn(0, 255)
                midGlowPaint.alpha = (progress * 175f).toInt().coerceIn(0, 255)
                crispRimPaint.alpha = (progress * 255f).toInt().coerceIn(0, 255)
            }
        }
        val useDualStreamSurge = edgeMarquee && edgeRevealFraction < 0.999f
        if (useDualStreamSurge) {
            if (cachedHalfW != width ||
                cachedHalfH != height ||
                cachedHalfInset != inset ||
                cachedHalfRadius != drawRadius
            ) {
                cachedHalfW = width
                cachedHalfH = height
                cachedHalfInset = inset
                cachedHalfRadius = drawRadius
                rebuildHalfPaths(drawRect, drawRadius)
            }
            val frac = edgeRevealFraction.coerceIn(0f, 1f)
            leftSegPath.rewind()
            leftMeasure.getSegment(0f, leftHalfLen * frac, leftSegPath, true)
            leftSegPath.rLineTo(0f, 0f)
            rightSegPath.rewind()
            rightMeasure.getSegment(0f, rightHalfLen * frac, rightSegPath, true)
            rightSegPath.rLineTo(0f, 0f)
            canvas.drawPath(leftSegPath, wideBloomPaint)
            canvas.drawPath(rightSegPath, wideBloomPaint)
            canvas.drawPath(leftSegPath, outerBloomPaint)
            canvas.drawPath(rightSegPath, outerBloomPaint)
            canvas.drawPath(leftSegPath, softHaloPaint)
            canvas.drawPath(rightSegPath, softHaloPaint)
            canvas.drawPath(leftSegPath, midGlowPaint)
            canvas.drawPath(rightSegPath, midGlowPaint)
            canvas.drawPath(leftSegPath, crispRimPaint)
            canvas.drawPath(rightSegPath, crispRimPaint)
        } else {
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, wideBloomPaint)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, outerBloomPaint)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, softHaloPaint)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, midGlowPaint)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, crispRimPaint)
        }
    }

    private fun rebuildHalfPaths(rect: RectF, r: Float) {
        val left = rect.left
        val top = rect.top
        val right = rect.right
        val bottom = rect.bottom
        val cx = rect.centerX()
        val d = r * 2f

        leftHalfPath.rewind()
        leftHalfPath.moveTo(cx, bottom)
        leftHalfPath.lineTo(left + r, bottom)
        if (r > 0f) {
            cornerArcRect.set(left, bottom - d, left + d, bottom)
            leftHalfPath.arcTo(cornerArcRect, 90f, 90f, false)
        }
        leftHalfPath.lineTo(left, top + r)
        if (r > 0f) {
            cornerArcRect.set(left, top, left + d, top + d)
            leftHalfPath.arcTo(cornerArcRect, 180f, 90f, false)
        }
        leftHalfPath.lineTo(cx, top)
        leftMeasure.setPath(leftHalfPath, false)
        leftHalfLen = leftMeasure.length

        rightHalfPath.rewind()
        rightHalfPath.moveTo(cx, bottom)
        rightHalfPath.lineTo(right - r, bottom)
        if (r > 0f) {
            cornerArcRect.set(right - d, bottom - d, right, bottom)
            rightHalfPath.arcTo(cornerArcRect, 90f, -90f, false)
        }
        rightHalfPath.lineTo(right, top + r)
        if (r > 0f) {
            cornerArcRect.set(right - d, top, right, top + d)
            rightHalfPath.arcTo(cornerArcRect, 0f, -90f, false)
        }
        rightHalfPath.lineTo(cx, top)
        rightMeasure.setPath(rightHalfPath, false)
        rightHalfLen = rightMeasure.length
    }

    private fun dp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        resources.displayMetrics
    )
}
