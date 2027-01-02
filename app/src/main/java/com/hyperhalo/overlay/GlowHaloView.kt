package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.TypedValue
import android.view.Choreographer
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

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

    var cornerRadiusPx: Float = dp(OverlayDesignTokens.CARD_RADIUS_DP.toFloat())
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

    /** Optional translucent iridescent fill sheen inside the glowing border (0f..1f). */
    var innerFillGlowAlpha: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    /** Optional specular pearl white rim boost overlaid on the rotating aurora core (0f..1f). */
    var whiteCoreBoost: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    private var ambientMode: Boolean = false
    private var ambientBlend: Float = 0f // 0f = active/charging, 1f = calm ambient

    private val haloColors = HyperAuroraShaders.AURORA_COLORS
    private val haloPositions = HyperAuroraShaders.AURORA_POSITIONS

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

    private val innerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val whiteCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = android.graphics.Color.WHITE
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
        whiteCorePaint.strokeCap = cap
        when {
            edgeMarquee -> {
                wideBloomPaint.strokeWidth = dp(32f)
                outerBloomPaint.strokeWidth = dp(20f)
                softHaloPaint.strokeWidth = dp(12f)
                midGlowPaint.strokeWidth = dp(5.8f)
                crispRimPaint.strokeWidth = dp(2.0f)
                whiteCorePaint.strokeWidth = dp(1.2f)
            }
            compact -> {
                wideBloomPaint.strokeWidth = dp(6.0f)
                outerBloomPaint.strokeWidth = dp(4.0f)
                softHaloPaint.strokeWidth = dp(2.6f)
                midGlowPaint.strokeWidth = dp(1.6f)
                crispRimPaint.strokeWidth = dp(0.95f)
                whiteCorePaint.strokeWidth = dp(0.75f)
            }
            else -> {
                applyStandardStrokeWidths(ambientBlend)
            }
        }
    }

    private fun applyStandardStrokeWidths(blend: Float) {
        val b = blend.coerceIn(0f, 1f)
        wideBloomPaint.strokeWidth = dp(18.5f + (16.5f - 18.5f) * b)
        outerBloomPaint.strokeWidth = dp(12.2f + (10.8f - 12.2f) * b)
        softHaloPaint.strokeWidth = dp(7.6f + (6.8f - 7.6f) * b)
        midGlowPaint.strokeWidth = dp(4.0f + (3.6f - 4.0f) * b)
        crispRimPaint.strokeWidth = dp(1.8f + (1.7f - 1.8f) * b)
        whiteCorePaint.strokeWidth = dp(1.2f)
    }

    private var ambientPeriodMsOnAttach: Long = 5200L
    private var ambientFadeInMsOnAttach: Long = 300L

    /** Fades the halo smoothly from its current state to [peak] while continuing rotation seamlessly. */
    fun startAmbient(
        peak: Float = 0.6f,
        periodMs: Long = 5200L,
        fadeInMs: Long = 300L
    ) {
        ambientMode = true
        ambientPeriodMsOnAttach = periodMs
        ambientFadeInMsOnAttach = fadeInMs
        if (!isAttachedToWindow) {
            // Never start an infinite animator on a detached view (nothing would ever cancel it).
            // Remember the request; onAttachedToWindow starts it.
            pauseAmbient()
            ambientBlend = 1f
            applyStyle()
            ambientPeakOnAttach = peak
            return
        }
        val target = peak.coerceIn(0f, 1f)
        if (OverlayDesignTokens.isReducedMotion()) {
            pauseAmbient()
            ambientBlend = 1f
            applyStyle()
            progress = target
            return
        }
        val fromProgress = progress
        val fromBlend = if (fromProgress <= 0.02f) 1f else ambientBlend
        val startAngle = ((sweepAngle % 360f) + 360f) % 360f
        pauseAmbient()
        if (abs(target - fromProgress) <= 0.05f && fromBlend >= 0.95f) {
            ambientBlend = 1f
            if (!edgeMarquee && !compact) {
                applyStandardStrokeWidths(1f)
            }
            progress = target
        } else {
            ambientBlend = fromBlend
            if (!edgeMarquee && !compact) {
                applyStandardStrokeWidths(fromBlend)
            }
            fadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = fadeInMs.coerceAtLeast(1L)
                interpolator = OverlayDesignTokens.effectsEnterInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    ambientBlend = fromBlend + (1f - fromBlend) * f
                    if (!edgeMarquee && !compact) {
                        applyStandardStrokeWidths(ambientBlend)
                    }
                    progress = fromProgress + (target - fromProgress) * f
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        if (fadeAnimator === animation) fadeAnimator = null
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (fadeAnimator === animation) fadeAnimator = null
                    }
                })
                start()
            }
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
        ambientBlend = 1f
        applyStyle()
        ambientPeakOnAttach = peak
        ambientPeriodMsOnAttach = 5200L
        ambientFadeInMsOnAttach = OverlayDesignTokens.PANEL_ENTER_MS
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
        ambientBlend = 0f
        if (!edgeMarquee && !compact) applyStandardStrokeWidths(0f)
        pauseAmbient()
    }

    fun stopAndFadeOut(
        durationMs: Long = OverlayDesignTokens.CARD_EXIT_MS,
        onEnd: (() -> Unit)? = null
    ) {
        ambientPeakOnAttach = -1f
        pauseAmbient()
        if (OverlayDesignTokens.isReducedMotion() ||
            !isAttachedToWindow ||
            durationMs <= 0L ||
            (progress <= 0.01f && alpha <= 0.01f)
        ) {
            ambientMode = false
            ambientBlend = 0f
            progress = 0f
            alpha = 0f
            whiteCoreBoost = 0f
            innerFillGlowAlpha = 0f
            onEnd?.invoke()
            return
        }
        // Keep current ambientBlend & stroke widths locked throughout fade-out so there is zero
        // 1-frame brightness or radius pop when transitioning out of ambient/charge glow.
        val startProgress = progress
        val startAlpha = alpha
        val startAngle = sweepAngle
        val startWhiteCore = whiteCoreBoost
        val startInnerFill = innerFillGlowAlpha
        var finished = false
        val finishOnce = {
            if (!finished) {
                finished = true
                ambientMode = false
                ambientBlend = 0f
                onEnd?.invoke()
            }
        }
        fadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val inv = (1f - f).coerceIn(0f, 1f)
                progress = (startProgress * inv).coerceIn(0f, 1f)
                alpha = (startAlpha * inv).coerceIn(0f, 1f)
                whiteCoreBoost = (startWhiteCore * inv).coerceIn(0f, 1f)
                innerFillGlowAlpha = (startInnerFill * inv).coerceIn(0f, 1f)
                sweepAngle = startAngle + 30f * f
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    if (fadeAnimator === animation) fadeAnimator = null
                    finishOnce()
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (fadeAnimator === animation) fadeAnimator = null
                    finishOnce()
                }
            })
            start()
        }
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
            innerFillPaint.shader = nextShader
        }

        val activeShader = shader ?: return
        shaderMatrix.setRotate(sweepAngle, cx, cy)
        activeShader.setLocalMatrix(shaderMatrix)

        val inset = if (edgeMarquee) {
            haloInsetPx.coerceAtLeast(dp(1.2f))
        } else {
            val halfMaxStroke = wideBloomPaint.strokeWidth * 0.5f + dp0_5
            val breathe = dp4 * (1f - progress) * (1f - ambientBlend)
            (haloInsetPx - breathe).coerceAtLeast(halfMaxStroke)
        }
        drawRect.set(inset, inset, width - inset, height - inset)
        if (drawRect.width() <= 0f || drawRect.height() <= 0f) return
        val maxR = minOf(drawRect.width(), drawRect.height()) / 2f
        val drawRadius = (if (compact) cornerRadiusPx - inset else cornerRadiusPx).coerceIn(0f, maxR)

        when {
            edgeMarquee -> {
                wideBloomPaint.alpha = (progress * 26f).toInt().coerceIn(0, 255)
                outerBloomPaint.alpha = (progress * 58f).toInt().coerceIn(0, 255)
                softHaloPaint.alpha = (progress * 114f).toInt().coerceIn(0, 255)
                midGlowPaint.alpha = (progress * 182f).toInt().coerceIn(0, 255)
                crispRimPaint.alpha = (progress * 238f).toInt().coerceIn(0, 255)
            }
            compact -> {
                wideBloomPaint.alpha = (progress * 18f).toInt().coerceIn(0, 255)
                outerBloomPaint.alpha = (progress * 44f).toInt().coerceIn(0, 255)
                softHaloPaint.alpha = (progress * 88f).toInt().coerceIn(0, 255)
                midGlowPaint.alpha = (progress * 155f).toInt().coerceIn(0, 255)
                crispRimPaint.alpha = (progress * 232f).toInt().coerceIn(0, 255)
            }
            else -> {
                val b = ambientBlend.coerceIn(0f, 1f)
                wideBloomPaint.alpha = (progress * (18f + (17f - 18f) * b)).toInt().coerceIn(0, 255)
                outerBloomPaint.alpha = (progress * (44f + (42f - 44f) * b)).toInt().coerceIn(0, 255)
                softHaloPaint.alpha = (progress * (92f + (88f - 92f) * b)).toInt().coerceIn(0, 255)
                midGlowPaint.alpha = (progress * (168f + (162f - 168f) * b)).toInt().coerceIn(0, 255)
                crispRimPaint.alpha = (progress * (244f + (240f - 244f) * b)).toInt().coerceIn(0, 255)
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
            if (innerFillGlowAlpha > 0.005f) {
                innerFillPaint.alpha = (innerFillGlowAlpha * progress * 255f).toInt().coerceIn(0, 56)
                canvas.drawRoundRect(drawRect, drawRadius, drawRadius, innerFillPaint)
            }
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, wideBloomPaint)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, outerBloomPaint)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, softHaloPaint)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, midGlowPaint)
            canvas.drawRoundRect(drawRect, drawRadius, drawRadius, crispRimPaint)
            if (whiteCoreBoost > 0.005f) {
                whiteCorePaint.alpha = (whiteCoreBoost * progress * 210f).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(drawRect, drawRadius, drawRadius, whiteCorePaint)
            }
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

/**
 * Compact 120Hz hardware-accelerated finger-anchored luminous press orb/ripple for live
 * barometer firm-press feedback.
 *
 * Smoothly chases 50-100Hz barometer samples via critically-damped exponential interpolation
 * on [Choreographer], renders multi-pass GPU Gaussian aurora strokes + soft radial under-glow
 * with zero per-frame allocations, bridges post-trigger host extraction with a pearl-bright
 * lock pulse, and honors [OverlayDesignTokens.isReducedMotion].
 */
internal class FingerPressGlowView(context: Context) : View(context) {

    companion object {
        const val OVERLAY_SIZE_DP = 144
        private const val RIPPLE_DURATION_SEC = 0.28f
    }

    private val auroraColors = HyperAuroraShaders.AURORA_COLORS
    private val auroraPositions = HyperAuroraShaders.AURORA_POSITIONS

    private var sweepShader: SweepGradient? = null
    private var mistShader: RadialGradient? = null
    private var cachedW = -1
    private var cachedH = -1
    private val sweepMatrix = Matrix()
    private val mistMatrix = Matrix()

    private val mistPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
    }
    private val wideBloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(15f)
    }
    private val outerBloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(9.5f)
    }
    private val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4.6f)
    }
    private val crispRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.9f)
    }
    private val whiteCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.15f)
        color = Color.WHITE
    }

    private val minRingRadiusPx = dp(24f)
    private val maxRingRadiusPx = dp(48f)
    private val rippleEndRadiusPx = dp(62f)
    private val mistBaseRadiusPx = dp(52f)

    private var targetProgress: Float = 0f
    private var displayedProgress: Float = 0f
    private var sweepAngleDeg: Float = 0f
    private var rippleAgeSec: Float = -1f
    private var committed: Boolean = false
    private var commitAgeSec: Float = 0f
    private var dismissing: Boolean = false
    private var tickerActive: Boolean = false
    private var lastFrameNanos: Long = 0L

    private var dismissAnimator: ValueAnimator? = null
    private var commitExpireRunnable: Runnable? = null

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!tickerActive || !isAttachedToWindow || dismissing) {
                tickerActive = false
                lastFrameNanos = 0L
                return
            }
            val dtSec = if (lastFrameNanos == 0L) {
                1f / 120f
            } else {
                ((frameTimeNanos - lastFrameNanos).coerceIn(1_000_000L, 40_000_000L)) / 1_000_000_000f
            }
            lastFrameNanos = frameTimeNanos

            val rate = if (targetProgress >= displayedProgress) 24f else 18f
            val blend = (1.0 - exp((-dtSec * rate).toDouble())).toFloat()
            val diff = targetProgress - displayedProgress
            displayedProgress = if (abs(diff) < 0.002f) {
                targetProgress
            } else {
                (displayedProgress + diff * blend).coerceIn(0f, 1f)
            }

            val speedDegPerSec = if (committed) {
                410f
            } else {
                130f + 260f * displayedProgress
            }
            sweepAngleDeg = (sweepAngleDeg + speedDegPerSec * dtSec) % 360f

            if (rippleAgeSec >= 0f) {
                rippleAgeSec += dtSec
                if (rippleAgeSec >= RIPPLE_DURATION_SEC) {
                    rippleAgeSec = -1f
                }
            }
            if (committed) {
                commitAgeSec += dtSec
            }

            invalidate()
            if (displayedProgress > 0.004f || targetProgress > 0.004f || rippleAgeSec >= 0f || committed) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                tickerActive = false
                lastFrameNanos = 0L
            }
        }
    }

    init {
        setLayerType(LAYER_TYPE_NONE, null)
        isClickable = false
        isFocusable = false
    }

    fun updateProgress(progress: Float) {
        if (dismissing) return
        val clamped = progress.coerceIn(0f, 1f)
        val firstEngage = displayedProgress <= 0.005f && targetProgress <= 0.005f && clamped > 0f
        targetProgress = clamped
        if (OverlayDesignTokens.isReducedMotion()) {
            stopTicker()
            displayedProgress = clamped.coerceAtLeast(0.18f)
            rippleAgeSec = -1f
            invalidate()
            return
        }
        if (firstEngage) {
            // Seed immediately so frame 0 is already visibly lit under the finger.
            displayedProgress = maxOf(clamped * 0.55f, 0.20f).coerceAtMost(1f)
            rippleAgeSec = 0f
            invalidate()
        }
        ensureTickerRunning()
    }

    /**
     * Bridges the 40-150ms post-trigger extraction window with a pearl-bright locked bloom so
     * there is zero dark gap before the captured card or target halo arrives.
     */
    fun startCommitPulse(maxHoldMs: Long = 450L, onExpire: () -> Unit) {
        if (dismissing) return
        committed = true
        commitAgeSec = 0f
        targetProgress = 1f
        displayedProgress = maxOf(displayedProgress, 0.88f)
        cancelCommitExpire()
        val expire = Runnable {
            commitExpireRunnable = null
            if (!dismissing) {
                onExpire()
            }
        }
        commitExpireRunnable = expire
        postDelayed(expire, maxHoldMs.coerceAtLeast(80L))
        if (OverlayDesignTokens.isReducedMotion()) {
            displayedProgress = 1f
            invalidate()
        } else {
            ensureTickerRunning()
            invalidate()
        }
    }

    fun burstAndDismiss(onEnd: () -> Unit) {
        if (dismissing) return
        dismissing = true
        cancelCommitExpire()
        stopTicker()
        dismissAnimator?.cancel()
        dismissAnimator = null
        var finished = false
        val finishOnce = {
            if (!finished) {
                finished = true
                onEnd()
            }
        }
        if (OverlayDesignTokens.isReducedMotion() || !isAttachedToWindow) {
            alpha = 0f
            displayedProgress = 0f
            finishOnce()
            return
        }
        val startScale = scaleX
        val startAlpha = alpha
        val startAngle = sweepAngleDeg
        val startProg = displayedProgress.coerceIn(0.20f, 1f)
        val peakProg = maxOf(startProg, 0.92f)
        dismissAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OverlayDesignTokens.PRESS_GLOW_BURST_MS
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val s = startScale + (1.22f - startScale) * f
                scaleX = s
                scaleY = s
                alpha = (startAlpha * (1f - f)).coerceIn(0f, 1f)
                // Smoothly swell from live progress toward peak then taper without a frame-0 radius jump.
                val swell = if (f < 0.25f) {
                    val u = f / 0.25f
                    startProg + (peakProg - startProg) * u
                } else {
                    val u = (f - 0.25f) / 0.75f
                    peakProg * (1f - 0.35f * u)
                }
                displayedProgress = swell.coerceIn(0f, 1f)
                sweepAngleDeg = startAngle + 55f * f
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    if (dismissAnimator === animation) dismissAnimator = null
                    finishOnce()
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (dismissAnimator === animation) dismissAnimator = null
                    finishOnce()
                }
            })
            start()
        }
    }

    fun cancelAndDismiss(animate: Boolean, onEnd: () -> Unit) {
        if (dismissing) return
        dismissing = true
        committed = false
        cancelCommitExpire()
        stopTicker()
        dismissAnimator?.cancel()
        dismissAnimator = null
        var finished = false
        val finishOnce = {
            if (!finished) {
                finished = true
                onEnd()
            }
        }
        if (!animate || OverlayDesignTokens.isReducedMotion() || !isAttachedToWindow) {
            alpha = 0f
            displayedProgress = 0f
            finishOnce()
            return
        }
        val startScale = scaleX
        val startAlpha = alpha
        val startProg = displayedProgress
        val startAngle = sweepAngleDeg
        dismissAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OverlayDesignTokens.PRESS_GLOW_CANCEL_MS
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val s = startScale + (0.72f - startScale) * f
                scaleX = s
                scaleY = s
                alpha = (startAlpha * (1f - f)).coerceIn(0f, 1f)
                displayedProgress = (startProg * (1f - f)).coerceIn(0f, 1f)
                sweepAngleDeg = startAngle + 24f * f
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    if (dismissAnimator === animation) dismissAnimator = null
                    finishOnce()
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (dismissAnimator === animation) dismissAnimator = null
                    finishOnce()
                }
            })
            start()
        }
    }

    fun stopImmediate() {
        dismissing = true
        committed = false
        cancelCommitExpire()
        stopTicker()
        dismissAnimator?.cancel()
        dismissAnimator = null
        displayedProgress = 0f
        targetProgress = 0f
        alpha = 0f
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!dismissing && !OverlayDesignTokens.isReducedMotion() && (targetProgress > 0.004f || committed)) {
            ensureTickerRunning()
        }
    }

    override fun onDetachedFromWindow() {
        cancelCommitExpire()
        stopTicker()
        dismissAnimator?.cancel()
        dismissAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = displayedProgress
        if ((p <= 0.005f && rippleAgeSec < 0f) || width <= 0 || height <= 0) return

        val cx = width * 0.5f
        val cy = height * 0.5f
        if (sweepShader == null || mistShader == null || cachedW != width || cachedH != height) {
            cachedW = width
            cachedH = height
            val nextSweep = SweepGradient(cx, cy, auroraColors, auroraPositions)
            sweepShader = nextSweep
            wideBloomPaint.shader = nextSweep
            outerBloomPaint.shader = nextSweep
            midGlowPaint.shader = nextSweep
            crispRimPaint.shader = nextSweep
            ripplePaint.shader = nextSweep

            val nextMist = RadialGradient(
                cx,
                cy,
                mistBaseRadiusPx,
                intArrayOf(
                    0x50A78BFA,
                    0x2E4F9EFF,
                    0x14FF7F5C,
                    0x00000000
                ),
                floatArrayOf(0f, 0.48f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
            mistShader = nextMist
            mistPaint.shader = nextMist
        }

        val activeSweep = sweepShader ?: return
        sweepMatrix.setRotate(sweepAngleDeg, cx, cy)
        activeSweep.setLocalMatrix(sweepMatrix)

        // Ease-out curve for organic radius growth under finger pressure
        val easedP = 1f - (1f - p) * (1f - p)
        // Hold steady during commit bridge so the orb never strobes while waiting for host capture.
        val ringRadius = minRingRadiusPx + (maxRingRadiusPx - minRingRadiusPx) * easedP

        // 1. Translucent iridescent under-finger mist (keeps content underneath legible)
        mistShader?.let { mShader ->
            val mistScale = 0.48f + 0.56f * easedP
            mistMatrix.setScale(mistScale, mistScale, cx, cy)
            mShader.setLocalMatrix(mistMatrix)
            val mistAlpha = if (committed) 245 else (95f + 140f * easedP).toInt().coerceIn(0, 245)
            mistPaint.alpha = mistAlpha
            canvas.drawCircle(cx, cy, mistBaseRadiusPx * mistScale, mistPaint)
        }

        // 2. Initial engagement expanding shockwave ring (liquid light contact feedback)
        if (rippleAgeSec >= 0f && !OverlayDesignTokens.isReducedMotion()) {
            val rf = (rippleAgeSec / RIPPLE_DURATION_SEC).coerceIn(0f, 1f)
            val easedRf = 1f - (1f - rf) * (1f - rf) * (1f - rf)
            val rippleRadius = minRingRadiusPx + (rippleEndRadiusPx - minRingRadiusPx) * easedRf
            val rippleAlpha = ((1f - easedRf) * 125f).toInt().coerceIn(0, 255)
            if (rippleAlpha > 2) {
                ripplePaint.alpha = rippleAlpha
                canvas.drawCircle(cx, cy, rippleRadius, ripplePaint)
            }
        }

        // 3. Multi-pass GPU Gaussian iridescent aurora ring
        if (p > 0.005f) {
            val intensity = (0.34f + 0.66f * easedP).coerceIn(0f, 1f)
            wideBloomPaint.alpha = (intensity * 30f).toInt().coerceIn(0, 255)
            outerBloomPaint.alpha = (intensity * 68f).toInt().coerceIn(0, 255)
            midGlowPaint.alpha = (intensity * 155f).toInt().coerceIn(0, 255)
            crispRimPaint.alpha = (intensity * 238f).toInt().coerceIn(0, 255)

            canvas.drawCircle(cx, cy, ringRadius, wideBloomPaint)
            canvas.drawCircle(cx, cy, ringRadius, outerBloomPaint)
            canvas.drawCircle(cx, cy, ringRadius, midGlowPaint)
            canvas.drawCircle(cx, cy, ringRadius, crispRimPaint)

            // 4. Pearl-white specular core ignites as pressure approaches trigger & peaks on commit
            val coreBoost = when {
                committed -> 0.92f
                p > 0.45f -> ((p - 0.45f) / 0.55f) * 0.72f
                else -> 0f
            }
            if (coreBoost > 0.01f) {
                whiteCorePaint.alpha = (coreBoost * 225f).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, ringRadius, whiteCorePaint)
            }
        }
    }

    private fun ensureTickerRunning() {
        if (!tickerActive && isAttachedToWindow && !dismissing) {
            tickerActive = true
            lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private fun stopTicker() {
        if (tickerActive) {
            tickerActive = false
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        }
        lastFrameNanos = 0L
    }

    private fun cancelCommitExpire() {
        commitExpireRunnable?.let { removeCallbacks(it) }
        commitExpireRunnable = null
    }

    private fun dp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        resources.displayMetrics
    )
}
