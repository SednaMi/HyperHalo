package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Build
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.annotation.RequiresApi
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Shared Xiaomi HyperOS Super-XiaoAi inspired GPU AGSL shaders (API 33+) with smooth
 * hardware-accelerated Canvas fallbacks (API 31-32):
 *
 * - [BEZEL_AURORA_AGSL]: Full-screen physical-corner iridescent edge aura + bottom-up
 *   gesture-bar charging aurora mist with synced ripple edge flare.
 * - [WATER_RIPPLE_AGSL]: Real optical refractive water-ripple confirmation wave with
 *   subtle chromatic dispersion and iridescent wavefront sheen.
 * - [SELECTION_OUTER_AURA_AGSL]: Outward-only Gaussian iridescent aura around the cropped
 *   selection box, keeping interior pixels 100% crisp and unobstructed.
 */
internal object HyperAuroraShaders {

    /** Refined Xiaomi HyperOS Super-XiaoAi iridescent palette (warm coral -> rose -> iris -> azure -> glacier -> peach). */
    val AURORA_COLORS: IntArray = intArrayOf(
        0xFFFF7F5C.toInt(),
        0xFFFF6499.toInt(),
        0xFFA78BFA.toInt(),
        0xFF4F9EFF.toInt(),
        0xFF72D6FF.toInt(),
        0xFFFFB870.toInt(),
        0xFFFF7F5C.toInt()
    )

    val AURORA_POSITIONS: FloatArray = floatArrayOf(
        0f, 0.17f, 0.38f, 0.58f, 0.75f, 0.89f, 1f
    )

    /** Pastel-luminous spectrum tuned for the circling brush trail over light & dark apps. */
    val RIBBON_COLORS: IntArray = intArrayOf(
        0xFFFFDF7A.toInt(),
        0xFFFF9866.toInt(),
        0xFFFF74AD.toInt(),
        0xFFC084FC.toInt(),
        0xFF5FA8FF.toInt(),
        0xFF7CE0FF.toInt(),
        0xFFFFDF7A.toInt()
    )

    val RIBBON_POSITIONS: FloatArray = floatArrayOf(
        0f, 0.16f, 0.34f, 0.54f, 0.72f, 0.87f, 1f
    )

    private const val PALETTE_GLSL = """
half3 xiaomiAurora(float t) {
    float f = fract(t);
    half3 c0 = half3(1.00, 0.50, 0.36); // coral orange
    half3 c1 = half3(1.00, 0.39, 0.60); // sakura rose
    half3 c2 = half3(0.65, 0.53, 0.99); // soft iris
    half3 c3 = half3(0.31, 0.62, 1.00); // hyper azure
    half3 c4 = half3(0.45, 0.84, 1.00); // glacier cyan
    half3 c5 = half3(1.00, 0.73, 0.44); // warm peach-gold
    if (f < 0.18) return mix(c0, c1, half(f / 0.18));
    if (f < 0.38) return mix(c1, c2, half((f - 0.18) / 0.20));
    if (f < 0.58) return mix(c2, c3, half((f - 0.38) / 0.20));
    if (f < 0.75) return mix(c3, c4, half((f - 0.58) / 0.17));
    if (f < 0.89) return mix(c4, c5, half((f - 0.75) / 0.14));
    return mix(c5, c0, half((f - 0.89) / 0.11));
}
"""

    private const val BEZEL_AURORA_AGSL = """
uniform float2 uResolution;
uniform float uCornerRadius;
uniform float uTime;
uniform float uIntensity;
uniform float uBottomMode;
uniform float uChargeProgress;
uniform float uRippleY;
uniform float uRippleBoost;
""" + PALETTE_GLSL + """
half4 main(float2 fragCoord) {
    if (uIntensity <= 0.002) return half4(0.0);
    float2 res = max(uResolution, float2(2.0));
    float2 halfSz = res * 0.5;
    float2 p = fragCoord - halfSz;
    float minSide = min(res.x, res.y);
    float r = clamp(uCornerRadius, 1.0, max(min(halfSz.x, halfSz.y) - 1.0, 1.0));
    float2 q = abs(p) - (halfSz - float2(r));
    float sdf = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
    if (sdf > 4.0) return half4(0.0);
    float dIn = max(-sdf, 0.0);

    float angle = atan(p.y, p.x + 0.0001);
    float normAngle = angle / 6.2831853 + 0.5;
    float waveMod = 0.055 * sin(angle * 2.0 - uTime * 1.65) + 0.03 * cos(angle * 3.0 + uTime * 1.15);
    half3 col = xiaomiAurora(normAngle + 0.72 + uTime * 0.14 + waveMod);

    float alpha = 0.0;
    float coreMix = 0.0;

    if (uBottomMode > 0.5) {
        // Gesture-bar long-press charging: unmistakable rising bottom aurora mist + corner climb
        float cp = clamp(uChargeProgress, 0.0, 1.0);
        float dBottom = max(res.y - fragCoord.y, 0.0);
        float dxNorm = (fragCoord.x - halfSz.x) / max(halfSz.x, 1.0);
        float dxSq = dxNorm * dxNorm;

        // Lush bottom horizon dome rising cleanly above the user's thumb
        float domeSpread = mix(3.1, 1.25, cp);
        float domeProfile = exp(-dxSq * domeSpread);
        float organicWave = 7.0 * sin(dxNorm * 5.2 + uTime * 4.4) + 4.0 * cos(dxNorm * 8.4 - uTime * 3.1);
        float domeHeight = max(minSide * mix(0.13, 0.28, cp) * (0.48 + 0.52 * domeProfile) + organicWave * cp, 4.0);
        float horizonMist = exp(-(dBottom * dBottom) / max(domeHeight * domeHeight * 0.42, 4.0));
        horizonMist *= (0.34 + 0.66 * domeProfile) * (0.48 + 0.52 * cp);

        // Luminous pill-arc light bar directly above the gesture indicator
        float pillHalf = mix(0.24, 0.62, cp);
        float pillX = max(abs(dxNorm) - pillHalf, 0.0);
        float pillH = minSide * mix(0.022, 0.036, cp);
        float pillCore = exp(-pillX * pillX * 26.0) * exp(-dBottom / max(pillH, 1.0)) * (0.55 + 0.45 * cp);

        // Soft feathered bezel glow climbing around bottom corners and lower edges
        float yFromBottom = dBottom / res.y;
        float reach = mix(0.08, 0.62, cp);
        float climbMask = 1.0 - smoothstep(reach * 0.35, reach, yFromBottom);
        float edgeW = minSide * mix(0.042, 0.068, cp);
        float sideGlow = exp(-(dIn * dIn) / max(edgeW * edgeW * 0.52, 4.0)) * climbMask * (0.35 + 0.65 * cp);
        float sideRim = exp(-dIn / max(edgeW * 0.24, 1.0)) * climbMask * 0.52;

        // Shift bottom dome colors smoothly horizontally so the mist shimmers across the bar
        half3 bottomCol = xiaomiAurora(dxNorm * 0.42 + 0.5 + uTime * 0.24 + 0.06 * sin(dxNorm * 3.0 - uTime * 2.2));
        float domeWeight = clamp(horizonMist + pillCore, 0.0, 1.0);
        col = mix(col, bottomCol, half(domeWeight));

        alpha = clamp(horizonMist * 0.62 + pillCore * 0.78 + sideGlow * 0.55 + sideRim * 0.42, 0.0, 0.96);
        coreMix = clamp(pillCore * 0.58 + sideRim * 0.35, 0.0, 0.55);
    } else {
        // Full-screen Xiaomi Super-XiaoAi power-key perimeter aura (Screenshot 1)
        float glowW = minSide * 0.074;
        float coreW = glowW * 0.23;
        float outerGlow = exp(-(dIn * dIn) / max(glowW * glowW * 0.58, 4.0));
        float innerRim = exp(-dIn / max(coreW, 1.0));

        float flare = 0.0;
        if (uRippleBoost > 0.002) {
            float normY = fragCoord.y / res.y;
            float dy = (normY - uRippleY) / 0.16;
            flare = exp(-(dy * dy)) * uRippleBoost;
        }
        float expandedGlow = exp(-(dIn * dIn) / max(glowW * glowW * 1.15, 4.0)) * flare * 0.55;
        alpha = clamp(outerGlow * 0.66 + innerRim * 0.58 + expandedGlow + flare * innerRim * 0.40, 0.0, 0.98);
        coreMix = clamp(innerRim * 0.42 + flare * innerRim * 0.38, 0.0, 0.62);
    }

    alpha *= uIntensity;
    if (alpha < 0.003) return half4(0.0);
    half3 finalCol = mix(col, half3(1.0, 0.97, 0.95), half(coreMix));
    return half4(finalCol * half(alpha), half(alpha));
}
"""

    private const val WATER_RIPPLE_AGSL = """
uniform shader uContent;
uniform float2 uResolution;
uniform float2 uOrigin;
uniform float uProgress;
uniform float uAmplitude;
uniform float uTime;
""" + PALETTE_GLSL + """
half4 main(float2 fragCoord) {
    float2 res = max(uResolution, float2(2.0));
    if (uProgress <= 0.001 || uProgress >= 0.999 || uAmplitude <= 0.05) {
        return uContent.eval(fragCoord);
    }
    float p = clamp(uProgress, 0.0, 1.0);
    float2 norm = fragCoord / res;
    float nx = (fragCoord.x - res.x * 0.5) / max(res.x * 0.5, 1.0);

    // Full-width curved liquid wavefront sweeping strictly from bottom to top
    // (same optical feel as HyperOS Super-XiaoAi power-key wake-up, traveling upward)
    float waveCenterY = mix(1.08, -0.18, p);
    float bow = 0.085 * nx * nx;
    float waveY = waveCenterY + bow;

    float dWave = (norm.y - waveY) / 0.135;
    float env = exp(-(dWave * dWave) * 2.1);

    float fadeIn = smoothstep(0.0, 0.07, p);
    float fadeOut = 1.0 - smoothstep(0.76, 1.0, p);
    float strength = env * fadeIn * fadeOut;

    if (strength < 0.002) {
        return uContent.eval(fragCoord);
    }

    // Single smooth lens bulge (no jagged multi-ring sine oscillation)
    float refract = -dWave * strength;
    float2 dir = normalize(float2(nx * 0.22, -1.0));
    float2 offset = dir * (refract * uAmplitude * 1.45);
    float chroma = strength * uAmplitude * 0.42;

    float2 maxCoord = res - float2(1.0);
    float2 uvR = clamp(fragCoord + offset + dir * chroma, float2(0.0), maxCoord);
    float2 uvG = clamp(fragCoord + offset, float2(0.0), maxCoord);
    float2 uvB = clamp(fragCoord + offset - dir * chroma, float2(0.0), maxCoord);

    half r = uContent.eval(uvR).r;
    half g = uContent.eval(uvG).g;
    half b = uContent.eval(uvB).b;
    half3 rgb = half3(r, g, b);

    // Luminous iridescent wavefront crest + subtle trailing shimmer
    float dCrest = dWave + 0.10;
    float crest = exp(-(dCrest * dCrest) * 4.8) * fadeIn * fadeOut;
    float trailT = (dWave - 0.55) / 0.9;
    float trail = exp(-(trailT * trailT)) * step(0.0, dWave) * fadeIn * fadeOut * 0.16;
    half3 shimmerCol = mix(xiaomiAurora(nx * 0.44 + 0.50 + uTime * 0.22), half3(1.0, 0.98, 0.96), half(0.45));
    half sheenAlpha = half(clamp(crest * 0.46 + trail, 0.0, 0.52));
    half3 screened = half3(1.0) - (half3(1.0) - rgb) * (half3(1.0) - shimmerCol * half(0.85));
    half3 outRgb = mix(rgb, screened, sheenAlpha);
    return half4(outRgb, half(1.0));
}
"""

    private const val SELECTION_OUTER_AURA_AGSL = """
uniform float4 uRect;
uniform float uCornerRadius;
uniform float uSpread;
uniform float uTime;
uniform float uIntensity;
""" + PALETTE_GLSL + """
half4 main(float2 fragCoord) {
    if (uIntensity <= 0.002) return half4(0.0);
    float2 center = (uRect.xy + uRect.zw) * 0.5;
    float2 halfSz = max((uRect.zw - uRect.xy) * 0.5, float2(1.0));
    float r = clamp(uCornerRadius, 1.0, max(min(halfSz.x, halfSz.y), 1.0));
    float2 p = fragCoord - center;
    float2 q = abs(p) - (halfSz - float2(r));
    float sdf = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;

    // Keep interior 100% crisp and clear (outward-only Xiaomi glow!)
    if (sdf <= 0.0) return half4(0.0);

    float spread = max(uSpread, 4.0);
    float softCloud = exp(-(sdf * sdf) / (spread * spread * 0.46));
    float tightEdge = exp(-sdf / (spread * 0.20));
    float alpha = clamp((softCloud * 0.56 + tightEdge * 0.34) * uIntensity, 0.0, 0.88);
    if (alpha < 0.003) return half4(0.0);

    float angle = atan(p.y, p.x + 0.0001);
    // Offset phase so left leans cool sky-blue and right leans warm coral-peach (Screenshot 3!)
    float phase = angle / 6.2831853 + 0.04 + uTime * 0.09 + 0.045 * sin(angle * 2.0 - uTime * 1.1);
    half3 col = xiaomiAurora(phase);
    col = mix(col, half3(1.0, 0.98, 0.96), half(tightEdge * 0.22));
    return half4(col * half(alpha), half(alpha));
}
"""

    private const val GIF_RECORD_AURORA_AGSL = """
uniform float4 uRect;
uniform float uCornerRadius;
uniform float uRimWidth;
uniform float uSpread;
uniform float uTime;
uniform float uIntensity;
uniform float uProgress;
""" + PALETTE_GLSL + """
half4 main(float2 fragCoord) {
    if (uIntensity <= 0.002) return half4(0.0);
    float2 center = (uRect.xy + uRect.zw) * 0.5;
    float2 halfSz = max((uRect.zw - uRect.xy) * 0.5, float2(1.0));
    float r = clamp(uCornerRadius, 1.0, min(halfSz.x, halfSz.y) - 1.0);
    float rimW = max(uRimWidth, 2.0);
    float2 p = fragCoord - center;
    float2 q = abs(p) - (halfSz - float2(r));
    float sdf = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
    if (sdf <= -rimW * 0.85) return half4(0.0);

    // 1. DPI-scaled luminous iridescent jewel rim centered on outerFrameRect (sdf == 0)
    float rimSigma2 = max(rimW * rimW * 0.42, 2.5);
    float rim = exp(-(sdf * sdf) / rimSigma2);
    // 2. Vivid chromatic outer aura (strictly outside outerFrameRect)
    float outD = max(sdf, 0.0);
    float spread = max(uSpread, 8.0);
    float tightGlow = exp(-outD / max(spread * 0.42, 4.0)) * smoothstep(-rimW * 0.55, rimW * 0.2, sdf);
    // 3. Soft outer atmospheric halo
    float softBloom = exp(-(outD * outD) / (spread * spread * 0.52)) * smoothstep(-rimW * 0.55, rimW * 0.4, sdf);
    float breathe = 0.93 + 0.07 * sin(uTime * 2.4);
    float alpha = clamp((rim * 1.0 + tightGlow * 0.65 + softBloom * 0.38) * breathe * uIntensity, 0.0, 1.0);
    if (alpha < 0.003) return half4(0.0);

    float angle = atan(p.y, p.x + 0.0001);
    float phase = angle / 6.2831853 + 0.08 + uTime * 0.16 + 0.045 * sin(angle * 2.0 - uTime * 1.3);
    half3 col = xiaomiAurora(phase);

    // Vivid clockwise progress trace + luminous comet head along the rounded frame
    // Guarded by elapsedMask so low progress values never wrap a comet tail backward past 12 o'clock.
    float cwT = fract(angle / 6.2831853 + 0.25);
    float elapsedMask = step(0.005, uProgress) * step(cwT, uProgress);
    float behindHead = max(uProgress - cwT, 0.0);
    float cometHead = exp(-behindHead * 16.0) * elapsedMask;
    float traceBoost = elapsedMask * 0.30 + cometHead * 0.48;

    float specTop = 0.72 + 0.28 * clamp(-p.y / halfSz.y, 0.0, 1.0);
    float pearl = clamp(rim * 0.38 * specTop + traceBoost * rim, 0.0, 0.78);
    col = mix(col, half3(1.0, 0.99, 0.98), half(pearl));
    return half4(col * half(alpha), half(alpha));
}
"""

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun createBezelAuroraShader(): RuntimeShader? = runCatching {
        RuntimeShader(BEZEL_AURORA_AGSL)
    }.getOrNull()

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun createWaterRippleShader(): RuntimeShader? = runCatching {
        RuntimeShader(WATER_RIPPLE_AGSL)
    }.getOrNull()

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun createSelectionOuterAuraShader(): RuntimeShader? = runCatching {
        RuntimeShader(SELECTION_OUTER_AURA_AGSL)
    }.getOrNull()

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun createGifRecordAuroraShader(): RuntimeShader? = runCatching {
        RuntimeShader(GIF_RECORD_AURORA_AGSL)
    }.getOrNull()
}

/**
 * Dedicated full-screen touch-through GPU overlay shown while holding the bottom gesture bar.
 *
 * Replaces thin edge strokes with an unmistakable Xiaomi HyperOS Super-XiaoAi rising bottom
 * aurora dome (clearly visible above & around the thumb), luminous gesture-bar core highlight,
 * and feathered lower-corner bezel aurora with continuous organic shimmer.
 */
internal class GestureBarChargeView(context: Context) : View(context) {

    var cornerRadiusPx: Float = dp(38f)
        set(value) {
            field = value
            invalidate()
        }

    var chargeProgress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    var glowIntensity: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private var shaderTimeSec: Float = 0f
    private var bezelShader: Any? = null // RuntimeShader on API 33+
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // API 31-32 fallback paints
    private val fallbackMistPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val fallbackSweepMatrix = Matrix()
    private val fallbackMistMatrix = Matrix()
    private val fallbackPillMatrix = Matrix()
    private val fallbackMistShader = RadialGradient(
        0f, 0f, 1f,
        intArrayOf(
            Color.argb(255, 255, 130, 128),
            Color.argb(184, 167, 139, 250),
            Color.argb(107, 79, 158, 255),
            Color.TRANSPARENT
        ),
        floatArrayOf(0f, 0.40f, 0.72f, 1f),
        Shader.TileMode.CLAMP
    )
    private val fallbackPillShader = LinearGradient(
        0f, 0f, 1f, 0f,
        intArrayOf(
            Color.TRANSPARENT,
            Color.argb(255, 255, 162, 118),
            Color.argb(255, 255, 224, 240),
            Color.argb(255, 110, 180, 255),
            Color.TRANSPARENT
        ),
        floatArrayOf(0f, 0.22f, 0.5f, 0.78f, 1f),
        Shader.TileMode.CLAMP
    )
    private var fallbackSweepShader: SweepGradient? = null
    private var fallbackSweepW = -1
    private var fallbackSweepH = -1
    private val fallbackRect = RectF()

    private var chargeAnimator: ValueAnimator? = null
    private var shimmerAnimator: ValueAnimator? = null
    private var cancelAnimator: ValueAnimator? = null

    init {
        setLayerType(LAYER_TYPE_NONE, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            bezelShader = HyperAuroraShaders.createBezelAuroraShader()
        }
        fallbackMistPaint.shader = fallbackMistShader
        fallbackPillPaint.shader = fallbackPillShader
    }

    fun startCharging(durationMs: Long) {
        cancelAnimator?.cancel()
        cancelAnimator = null
        chargeAnimator?.cancel()
        shimmerAnimator?.cancel()

        val safeDur = durationMs.coerceIn(220L, 480L)
        post {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        chargeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = safeDur
            interpolator = OverlayDesignTokens.effectsEnterInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                chargeProgress = f
                glowIntensity = (0.28f + 0.72f * f).coerceIn(0f, 1f)
            }
            start()
        }
        if (!OverlayDesignTokens.isReducedMotion()) {
            shimmerAnimator = ValueAnimator.ofFloat(0f, 100f).apply {
                duration = 100_000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    shaderTimeSec = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
    }

    fun stopAndFadeOut(onEnd: () -> Unit) {
        chargeAnimator?.cancel()
        chargeAnimator = null
        val startIntensity = glowIntensity
        val startCharge = chargeProgress
        if (startIntensity <= 0.02f || OverlayDesignTokens.isReducedMotion()) {
            stopImmediate()
            onEnd()
            return
        }
        cancelAnimator?.cancel()
        cancelAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 155L
            interpolator = OverlayDesignTokens.effectsExitInterpolator()
            var cancelled = false
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                glowIntensity = startIntensity * f
                chargeProgress = startCharge * (0.4f + 0.6f * f)
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    stopImmediate()
                    onEnd()
                }
            })
            start()
        }
    }

    fun stopImmediate() {
        chargeAnimator?.cancel()
        chargeAnimator = null
        shimmerAnimator?.cancel()
        shimmerAnimator = null
        cancelAnimator?.cancel()
        cancelAnimator = null
    }

    override fun onDetachedFromWindow() {
        stopImmediate()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || glowIntensity <= 0.004f) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val rs = bezelShader as? RuntimeShader
            if (rs != null) {
                rs.setFloatUniform("uResolution", w, h)
                rs.setFloatUniform("uCornerRadius", cornerRadiusPx)
                rs.setFloatUniform("uTime", shaderTimeSec)
                rs.setFloatUniform("uIntensity", glowIntensity)
                rs.setFloatUniform("uBottomMode", 1f)
                rs.setFloatUniform("uChargeProgress", chargeProgress)
                rs.setFloatUniform("uRippleY", -1f)
                rs.setFloatUniform("uRippleBoost", 0f)
                shaderPaint.shader = rs
                canvas.drawRect(0f, 0f, w, h, shaderPaint)
                return
            }
        }

        // Smooth GPU fallback for API 31-32
        drawFallbackBottomAurora(canvas, w, h)
    }

    private fun drawFallbackBottomAurora(canvas: Canvas, w: Float, h: Float) {
        val cp = chargeProgress
        val domeR = min(w, h) * (0.34f + 0.28f * cp)
        val domeCy = h + domeR * 0.35f
        val driftX = w * 0.08f * sin(shaderTimeSec * 2.2f)
        val mistAlpha = (165 * glowIntensity * (0.5f + 0.5f * cp)).roundToInt().coerceIn(0, 255)
        fallbackMistMatrix.setScale(domeR, domeR)
        fallbackMistMatrix.postTranslate(w * 0.5f + driftX, domeCy)
        fallbackMistShader.setLocalMatrix(fallbackMistMatrix)
        fallbackMistPaint.alpha = mistAlpha
        canvas.drawRect(0f, h - domeR, w, h, fallbackMistPaint)

        // Luminous pill highlight along bottom edge
        val pillW = w * (0.28f + 0.44f * cp)
        val pillH = dp(10f + 8f * cp)
        val pillAlpha = (220 * glowIntensity).roundToInt().coerceIn(0, 255)
        val pillLeft = w * 0.5f - pillW * 0.5f
        fallbackPillMatrix.setScale(pillW.coerceAtLeast(1f), 1f)
        fallbackPillMatrix.postTranslate(pillLeft, h)
        fallbackPillShader.setLocalMatrix(fallbackPillMatrix)
        fallbackPillPaint.alpha = pillAlpha
        fallbackRect.set(pillLeft, h - pillH, pillLeft + pillW, h + pillH * 0.5f)
        canvas.drawRoundRect(fallbackRect, pillH, pillH, fallbackPillPaint)

        // Lower edge glow
        if (fallbackSweepShader == null || fallbackSweepW != width || fallbackSweepH != height) {
            fallbackSweepW = width
            fallbackSweepH = height
            fallbackSweepShader = SweepGradient(
                w * 0.5f, h * 0.5f,
                HyperAuroraShaders.AURORA_COLORS,
                HyperAuroraShaders.AURORA_POSITIONS
            )
        }
        val sweep = fallbackSweepShader ?: return
        fallbackSweepMatrix.setRotate(shaderTimeSec * 70f, w * 0.5f, h * 0.5f)
        sweep.setLocalMatrix(fallbackSweepMatrix)
        fallbackEdgePaint.shader = sweep
        val clipTop = h * (1f - (0.14f + 0.42f * cp))
        canvas.save()
        canvas.clipRect(0f, clipTop, w, h)
        val inset = dp(2f)
        fallbackRect.set(inset, inset, w - inset, h - inset)
        val r = cornerRadiusPx.coerceIn(0f, min(w, h) * 0.5f)
        fallbackEdgePaint.strokeWidth = dp(22f)
        fallbackEdgePaint.alpha = (46 * glowIntensity).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(fallbackRect, r, r, fallbackEdgePaint)
        fallbackEdgePaint.strokeWidth = dp(9f)
        fallbackEdgePaint.alpha = (115 * glowIntensity).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(fallbackRect, r, r, fallbackEdgePaint)
        canvas.restore()
    }

    private fun dp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        resources.displayMetrics
    )
}
