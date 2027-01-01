package com.hyperhalo.overlay

import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Shared motion curves, timing, corner geometry, ink tokens, and safe-area helpers
 * across Portal, Transfer Station, BigBang, and Secondary Capsule overlays.
 */
object OverlayDesignTokens {

    /**
     * Exact analytical damped harmonic oscillator curve matching Apple's
     * CASpringAnimation / UISpringTimingParameters, normalized to f(0)=0 and f(1)=1.
     */
    class AppleSpringInterpolator(
        private val dampingRatio: Float = 0.82f,
        private val angularFreq: Float = 9.5f
    ) : Interpolator {
        private val zeta = dampingRatio.coerceIn(0.35f, 0.995f).toDouble()
        private val omega = angularFreq.coerceIn(4f, 24f).toDouble()
        private val omegaD = omega * sqrt(1.0 - zeta * zeta)
        private val zetaScale = zeta / sqrt(1.0 - zeta * zeta)
        private val endValue = rawResponse(1.0)

        private fun rawResponse(t: Double): Double {
            val decay = exp(-zeta * omega * t)
            return 1.0 - decay * (cos(omegaD * t) + zetaScale * sin(omegaD * t))
        }

        override fun getInterpolation(input: Float): Float {
            if (input <= 0f) return 0f
            if (input >= 1f) return 1f
            return (rawResponse(input.toDouble()) / endValue).toFloat()
        }
    }

    fun enterInterpolator(): Interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    fun exitInterpolator(): Interpolator = PathInterpolator(0.4f, 0f, 1f, 1f)
    fun hoverInterpolator(): Interpolator = DecelerateInterpolator(1.5f)
    fun springOvershoot(tension: Float = 1.2f): Interpolator = OvershootInterpolator(tension)
    fun appleSpringInterpolator(dampingRatio: Float = 0.82f, angularFreq: Float = 9.5f): Interpolator =
        AppleSpringInterpolator(dampingRatio, angularFreq)
    fun appleBouncySpringInterpolator(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.66f, angularFreq = 10.5f)
    fun appleSmoothInterpolator(): Interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
    fun hyperLauncherRectSpringX(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.89f, angularFreq = 13.5f)
    fun hyperLauncherRectSpringY(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.89f, angularFreq = 10.8f)
    fun hyperLauncherScaleSpring(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.90f, angularFreq = 12.2f)

    const val PANEL_ENTER_MS = 220L
    const val PANEL_EXIT_MS = 160L
    const val CARD_ENTER_MS = 160L
    const val CARD_EXIT_MS = 120L
    const val CAPSULE_ENTER_MS = 140L
    const val CAPSULE_EXIT_MS = 115L
    const val CAPTURE_MORPH_SHRINK_MS = 225L
    const val CAPTURE_MORPH_FLY_MS = 250L
    const val CAPTURE_HALO_FLASH_MS = 210L
    const val HOVER_MS = 110L
    const val CONTRAST_FADE_MS = 130L

    const val PANEL_RADIUS_DP = 22
    const val DOCK_SLOT_RADIUS_DP = 13
    const val PINNED_SLOT_RADIUS_DP = DOCK_SLOT_RADIUS_DP
    const val ROW_RADIUS_DP = 14
    const val CHIP_BLOCK_RADIUS_DP = 12
    const val CARD_RADIUS_DP = 18
    const val MINI_CARD_RADIUS_DP = 10
    const val THUMB_RADIUS_DP = 8
    const val FLOATING_STAGE_RADIUS_DP = 28
    const val PILL_RADIUS_DP = 999

    const val DARK_PRIMARY_INK = 0xF5FFFFFF.toInt()
    const val LIGHT_PRIMARY_INK = 0xF014171F.toInt()
    const val DARK_SECONDARY_INK = 0xB8FFFFFF.toInt()
    const val LIGHT_SECONDARY_INK = 0x9914171F.toInt()
    const val DARK_DIVIDER = 0x33FFFFFF.toInt()
    const val LIGHT_DIVIDER = 0x24000000.toInt()

    /**
     * Crisp vector close glyph ('X') drawn with anti-aliased rounded caps, avoiding
     * baseline/optical misalignment from Unicode '×'/'✕' glyphs across system fonts.
     */
    class CloseGlyphView(
        context: Context,
        initialColor: Int,
        private val strokeDp: Float = 1.65f,
        private val insetFraction: Float = 0.28f
    ) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = strokeDp * density
            color = initialColor
        }

        var glyphColor: Int = initialColor
            set(value) {
                if (field == value) return
                field = value
                paint.color = value
                invalidate()
            }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = (width - paddingLeft - paddingRight).toFloat()
            val h = (height - paddingTop - paddingBottom).toFloat()
            if (w <= 0f || h <= 0f) return
            val size = minOf(w, h)
            val cx = paddingLeft + w * 0.5f
            val cy = paddingTop + h * 0.5f
            val half = size * (0.5f - insetFraction.coerceIn(0.15f, 0.42f))
            canvas.drawLine(cx - half, cy - half, cx + half, cy + half, paint)
            canvas.drawLine(cx + half, cy - half, cx - half, cy + half, paint)
        }
    }

    data class SafeScreenMetrics(
        val width: Int,
        val height: Int,
        val topInset: Int,
        val bottomInset: Int,
        val leftInset: Int = 0,
        val rightInset: Int = 0
    )

    fun getSafeScreenMetrics(windowManager: WindowManager?, resources: Resources): SafeScreenMetrics {
        val density = resources.displayMetrics.density
        val minTop = (36f * density).roundToInt()
        val minBottom = (28f * density).roundToInt()
        val bounds = runCatching { windowManager?.maximumWindowMetrics?.bounds }.getOrNull()
        val width = bounds?.width()?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = bounds?.height()?.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val insets = runCatching {
            windowManager?.currentWindowMetrics?.windowInsets?.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
        }.getOrNull()
        val topInset = (insets?.top ?: minTop).coerceAtLeast(minTop)
        val bottomInset = (insets?.bottom ?: minBottom).coerceAtLeast(minBottom)
        // Horizontal safe area (landscape cutout / gesture bars); no artificial minimum.
        val leftInset = (insets?.left ?: 0).coerceAtLeast(0)
        val rightInset = (insets?.right ?: 0).coerceAtLeast(0)
        return SafeScreenMetrics(
            width = width,
            height = height,
            topInset = topInset,
            bottomInset = bottomInset,
            leftInset = leftInset,
            rightInset = rightInset
        )
    }

    fun configureEdgeToEdgeWindow(lp: WindowManager.LayoutParams) {
        lp.fitInsetsTypes = 0
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
}
