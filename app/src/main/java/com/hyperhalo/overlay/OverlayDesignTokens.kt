package com.hyperhalo.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.Interpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import kotlin.math.abs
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
     * Supports under-damped (`dampingRatio < 1.0`) and true critically damped (`dampingRatio = 1.0`).
     */
    class AppleSpringInterpolator(
        private val dampingRatio: Float = 0.82f,
        private val angularFreq: Float = 9.5f
    ) : Interpolator {
        private val zeta = dampingRatio.coerceIn(0.35f, 1.0f).toDouble()
        private val omega = angularFreq.coerceIn(4f, 24f).toDouble()
        private val isCriticallyDamped = zeta >= 0.999
        private val omegaD = if (isCriticallyDamped) 0.0 else omega * sqrt(1.0 - zeta * zeta)
        private val zetaScale = if (isCriticallyDamped) 0.0 else zeta / sqrt(1.0 - zeta * zeta)
        private val endValue = rawResponse(1.0)

        private fun rawResponse(t: Double): Double {
            return if (isCriticallyDamped) {
                1.0 - (1.0 + omega * t) * exp(-omega * t)
            } else {
                val decay = exp(-zeta * omega * t)
                1.0 - decay * (cos(omegaD * t) + zetaScale * sin(omegaD * t))
            }
        }

        override fun getInterpolation(input: Float): Float {
            if (input <= 0f) return 0f
            if (input >= 1f) return 1f
            return (rawResponse(input.toDouble()) / endValue).toFloat()
        }
    }

    // -------------------------------------------------------------------------
    // A. Spatial Presets (position, scale, transform, layout reflow)
    //    Tuned for "利落跟手" feel: brisk take-off, calm settle, zero mushy wobble.
    // -------------------------------------------------------------------------

    /**
     * Calm, near-zero-overshoot spring for panel/card entrances (BigBang, Transfer Station,
     * TopHint, SecondaryCapsule) and FLIP row reflow.
     */
    fun spatialStandardSpring(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.90f, angularFreq = 9.2f)

    /**
     * Crisp, fluid spatial spring for dock expand/side-switch, drag card lift, highlight pill
     * slide, mode tab indicator, and snap-rect morph.
     */
    fun spatialSnappySpring(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.88f, angularFreq = 10.6f)

    /**
     * Strictly zero-overshoot critically damped spring (Apple default `damping = 1.0`) for drag
     * release settle, back-stack lag return, card tilt settle, handle release, and collapse/reset.
     */
    fun spatialCriticallyDampedSpring(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 1.0f, angularFreq = 10.4f)

    /**
     * Restrained, tactile release spring (~1.1% overshoot) for slots, buttons, and pills.
     */
    fun spatialPressReleaseSpring(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.82f, angularFreq = 10.8f)

    /**
     * Controlled emphasis spring (~3.2% overshoot) for count badges, fanned back-stack reveal,
     * arrival kick settle, absorb pulse, and check badges so physical response reads cleanly at 120Hz.
     */
    fun spatialEmphasisSpring(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.74f, angularFreq = 10.4f)

    // -------------------------------------------------------------------------
    // B. Effects Presets (opacity, color, press-down, hover, exit, dwell, suction)
    //    Strictly monotonic, zero overshoot.
    // -------------------------------------------------------------------------

    /**
     * Crisp ease-out (`cubic-bezier(0.18, 0.88, 0.28, 1)`) for window/backdrop alpha fade-in
     * and content reveals with immediate visual arrival.
     */
    fun effectsEnterInterpolator(): Interpolator = PathInterpolator(0.18f, 0.88f, 0.28f, 1f)

    /**
     * Immediate-start balanced ease-out (`cubic-bezier(0.22, 0.61, 0.36, 1)`);
     * zero ease-in lag while decaying evenly so fades and dismissals feel brisk and legible.
     */
    fun effectsExitInterpolator(): Interpolator = PathInterpolator(0.22f, 0.61f, 0.36f, 1f)

    /**
     * Responsive press-down curve paired with `PRESS_DOWN_MS` (`ACTION_DOWN`).
     */
    fun effectsPressDownInterpolator(): Interpolator = PathInterpolator(0.16f, 0.90f, 0.26f, 1f)

    /**
     * Smooth ease for hover states, color/tint transitions, and backdrop contrast fades.
     */
    fun effectsHoverInterpolator(): Interpolator = PathInterpolator(0.22f, 0.1f, 0.25f, 1f)

    /**
     * Balanced ease-in-out for continuous on-screen travel/morph effects.
     */
    fun effectsMoveInterpolator(): Interpolator = PathInterpolator(0.65f, 0f, 0.35f, 1f)

    /**
     * Dedicated magnetic suction acceleration ONLY for cards flying into Transfer Station /
     * target drop points; immediate initial pickup followed by brisk pull-in.
     */
    fun effectsSuctionInterpolator(): Interpolator = PathInterpolator(0.32f, 0.04f, 0.70f, 0.08f)

    /**
     * Readable, strictly monotonic progress sweep for hover dwell charging rings
     * (SecondaryCapsule / Copy->Stash morph): gentle immediate visibility, steady cadence to 1.0.
     */
    fun effectsDwellProgressInterpolator(): Interpolator = PathInterpolator(0.16f, 0.20f, 0.30f, 0.96f)

    /**
     * Crisp ease-out for soft magnetic slot attraction / release settle curves.
     */
    fun effectsMagneticPullInterpolator(): Interpolator = PathInterpolator(0.18f, 0.86f, 0.26f, 1f)

    // -------------------------------------------------------------------------
    // C. Legacy & Compatibility Presets
    // -------------------------------------------------------------------------

    fun enterInterpolator(): Interpolator = effectsEnterInterpolator()
    fun exitInterpolator(): Interpolator = effectsExitInterpolator()
    fun hoverInterpolator(): Interpolator = effectsHoverInterpolator()

    @Deprecated(
        message = "Use spatialEmphasisSpring() or spatialSnappySpring()",
        replaceWith = ReplaceWith("spatialEmphasisSpring()")
    )
    fun springOvershoot(tension: Float = 1.2f): Interpolator = OvershootInterpolator(tension)

    /**
     * Direct callers to semantic `spatial*` presets (`spatialStandardSpring`, `spatialSnappySpring`,
     * `spatialCriticallyDampedSpring`, `spatialPressReleaseSpring`, `spatialEmphasisSpring`).
     */
    fun appleSpringInterpolator(dampingRatio: Float = 0.82f, angularFreq: Float = 9.5f): Interpolator =
        AppleSpringInterpolator(dampingRatio, angularFreq)

    @Deprecated(
        message = "Use spatialEmphasisSpring() for controlled feedback",
        replaceWith = ReplaceWith("spatialEmphasisSpring()")
    )
    fun appleBouncySpringInterpolator(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.66f, angularFreq = 10.5f)

    /**
     * Direct callers to semantic `effects*` presets (`effectsHoverInterpolator`,
     * `effectsPressDownInterpolator`, `effectsEnterInterpolator`, `effectsExitInterpolator`).
     */
    fun appleSmoothInterpolator(): Interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)

    /** Dedicated to `CaptureMorphView` icon-zoom X axis morph. */
    fun hyperLauncherRectSpringX(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.90f, angularFreq = 11.4f)

    /** Dedicated to `CaptureMorphView` icon-zoom Y axis morph. */
    fun hyperLauncherRectSpringY(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.90f, angularFreq = 9.6f)

    /** Dedicated to `CaptureMorphView` icon-zoom scale morph. */
    fun hyperLauncherScaleSpring(): Interpolator =
        AppleSpringInterpolator(dampingRatio = 0.91f, angularFreq = 10.8f)

    // -------------------------------------------------------------------------
    // D. Real Physics Spring Specs, Haptics & Gesture Math Helpers
    // -------------------------------------------------------------------------

    data class SpringPhysicsSpec(val stiffness: Float, val dampingRatio: Float)

    val SPRING_PHYSICS_SPATIAL_STANDARD = SpringPhysicsSpec(stiffness = 340f, dampingRatio = 0.90f)
    val SPRING_PHYSICS_SPATIAL_SNAPPY = SpringPhysicsSpec(stiffness = 460f, dampingRatio = 0.88f)
    val SPRING_PHYSICS_CRITICALLY_DAMPED = SpringPhysicsSpec(stiffness = 390f, dampingRatio = 1.0f)
    val SPRING_PHYSICS_FLICK_MOMENTUM = SpringPhysicsSpec(stiffness = 300f, dampingRatio = 0.86f)
    val SPRING_PHYSICS_DRAG_LAG_SETTLE = SpringPhysicsSpec(stiffness = 420f, dampingRatio = 1.0f)

    /**
     * Unified haptic feedback tiers with per-tier debounce windows so fast sweeps / hovers
     * never smear into a muddy buzz while confirmations stay crisp.
     */
    enum class HapticTier(val feedbackConstant: Int, val minIntervalMs: Long) {
        /** Subtle detent for hover glides, slot switches, selection toggles, sweep selection. */
        TICK(HapticFeedbackConstants.CLOCK_TICK, 38L),
        /** Crisp confirmation for capture land, drop launch, capsule open, commit actions. */
        CONFIRM(HapticFeedbackConstants.CONFIRM, 65L),
        /** Negative tactile cue for duplicate capture, max limit, or rejected gesture. */
        REJECT(HapticFeedbackConstants.REJECT, 120L),
        /** Tactile engagement cue on drag lift / long-press capture. */
        LIFT(HapticFeedbackConstants.LONG_PRESS, 90L)
    }

    private var lastHapticTickUptimeMs: Long = 0L
    private var lastHapticConfirmUptimeMs: Long = 0L
    private var lastHapticRejectUptimeMs: Long = 0L
    private var lastHapticLiftUptimeMs: Long = 0L

    /**
     * Emits a tiered haptic pulse with automatic debounce for [tier]. Pass `force = true`
     * for critical causal events that must never be suppressed by an earlier pulse.
     */
    fun performHaptic(view: View?, tier: HapticTier, force: Boolean = false): Boolean {
        if (view == null) return false
        val now = SystemClock.uptimeMillis()
        val last = when (tier) {
            HapticTier.TICK -> lastHapticTickUptimeMs
            HapticTier.CONFIRM -> lastHapticConfirmUptimeMs
            HapticTier.REJECT -> lastHapticRejectUptimeMs
            HapticTier.LIFT -> lastHapticLiftUptimeMs
        }
        if (!force && now - last < tier.minIntervalMs) return false
        when (tier) {
            HapticTier.TICK -> lastHapticTickUptimeMs = now
            HapticTier.CONFIRM -> lastHapticConfirmUptimeMs = now
            HapticTier.REJECT -> lastHapticRejectUptimeMs = now
            HapticTier.LIFT -> lastHapticLiftUptimeMs = now
        }
        return runCatching { view.performHapticFeedback(tier.feedbackConstant) }.getOrDefault(false)
    }

    /**
     * Frame-rate-independent exponential smoothing factor in `[0, 1]` for 60Hz/90Hz/120Hz
     * per-frame inertia, magnetic slot pull, and clearance lift interpolation:
     * `current += (target - current) * dampFactor(lambda, dtSeconds)`.
     */
    fun dampFactor(lambda: Float, dtSeconds: Float): Float {
        if (lambda <= 0f || dtSeconds <= 0f) return 0f
        val safeDt = dtSeconds.coerceAtMost(0.05f)
        return (1.0 - exp((-lambda * safeDt).toDouble())).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Shortens settle duration slightly when the user releases with high gesture velocity so
     * fast flicks snap home crisply without feeling floaty.
     */
    fun computeVelocityAdjustedDurationMs(
        baseDurationMs: Long,
        velocityPxPerSec: Float,
        minDurationMs: Long = 110L
    ): Long {
        val speed = abs(velocityPxPerSec)
        val factor = (1f / (1f + speed / 2600f)).coerceIn(0.55f, 1f)
        return (baseDurationMs * factor).roundToInt().toLong().coerceAtLeast(minDurationMs)
    }

    /**
     * Apple WWDC exponential momentum projection for deciding snap targets from release velocity.
     */
    fun projectMomentum(velocityPxPerSec: Float, decelerationRate: Float = 0.998f): Float =
        (velocityPxPerSec / 1000f) * decelerationRate / (1f - decelerationRate)

    /**
     * Soft boundary resistance curve (Apple rubber-banding).
     */
    fun rubberband(overshootPx: Float, dimensionPx: Float, constant: Float = 0.55f): Float {
        if (dimensionPx <= 0f) return 0f
        return (overshootPx * dimensionPx * constant) / (dimensionPx + constant * abs(overshootPx))
    }

    /**
     * Returns true when system animator duration scale is disabled (reduced motion fallback).
     */
    fun isReducedMotion(): Boolean = !ValueAnimator.areAnimatorsEnabled()

    // -------------------------------------------------------------------------
    // E. Duration Constants
    // -------------------------------------------------------------------------

    const val PANEL_ENTER_MS = 250L
    const val PANEL_EXIT_MS = 185L
    const val CARD_ENTER_MS = 210L
    const val CARD_EXIT_MS = 165L
    const val CAPSULE_ENTER_MS = 175L
    const val CAPSULE_EXIT_MS = 135L
    const val CAPTURE_MORPH_SHRINK_MS = 255L
    const val CAPTURE_MORPH_FLY_MS = 275L
    const val CAPTURE_HALO_FLASH_MS = 340L
    const val PRESS_GLOW_CANCEL_MS = 120L
    const val PRESS_GLOW_BURST_MS = 150L
    const val HOVER_MS = 130L
    const val CONTRAST_FADE_MS = 140L

    const val PRESS_DOWN_MS = 80L
    const val PRESS_RELEASE_MS = 185L
    const val DOCK_EXPAND_MS = 230L
    const val DOCK_COLLAPSE_MS = 160L
    const val DOCK_SWITCH_EXIT_MS = 110L
    const val REFLOW_MS = 225L
    const val SUCTION_EXIT_MS = 175L
    const val EMPHASIS_POP_MS = 220L
    const val CHIP_TOGGLE_MS = 165L
    const val STACK_FAN_IN_MS = 240L
    const val STACK_KICK_OUT_MS = 90L
    const val STACK_KICK_SETTLE_MS = 195L
    const val DWELL_RING_FADE_OUT_MS = 100L
    const val STAGGER_STEP_MS = 10L
    const val STAGGER_MAX_ITEMS = 4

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
