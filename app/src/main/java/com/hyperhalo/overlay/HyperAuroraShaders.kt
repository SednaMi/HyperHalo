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
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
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
 * - [AMBIENT_BACKDROP_AGSL]: Deep obsidian-aurora spatial backdrop behind the floating canvas.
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
    float2 delta = fragCoord - uOrigin;
    float dist = length(delta);
    float maxDx = max(uOrigin.x, res.x - uOrigin.x);
    float maxDy = max(uOrigin.y, res.y - uOrigin.y);
    float maxRadius = length(float2(maxDx, maxDy)) * 1.12;
    float radius = uProgress * maxRadius;

    float bandW = max(min(res.x, res.y) * 0.17, 48.0);
    float dWave = (dist - radius) / bandW;
    float env = exp(-(dWave * dWave) * 2.1);

    float fadeIn = smoothstep(0.0, 0.08, uProgress);
    float fadeOut = 1.0 - smoothstep(0.64, 1.0, uProgress);
    float strength = env * fadeIn * fadeOut;

    if (strength < 0.002) {
        return uContent.eval(fragCoord);
    }

    float2 dir = delta / max(dist, 0.001);
    float waveProfile = sin(dWave * 4.2) * strength;
    float2 offset = dir * (waveProfile * uAmplitude);
    float chroma = strength * uAmplitude * 0.26;

    float2 maxCoord = res - float2(1.0);
    float2 uvR = clamp(fragCoord + offset + dir * chroma, float2(0.0), maxCoord);
    float2 uvG = clamp(fragCoord + offset, float2(0.0), maxCoord);
    float2 uvB = clamp(fragCoord + offset - dir * chroma, float2(0.0), maxCoord);

    half r = uContent.eval(uvR).r;
    half g = uContent.eval(uvG).g;
    half b = uContent.eval(uvB).b;
    half3 rgb = half3(r, g, b);

    // Subtle Super-XiaoAi iridescent caustic shimmer riding along the liquid crest
    float dCrest = dWave - 0.12;
    float crest = exp(-(dCrest * dCrest) * 5.2) * fadeIn * fadeOut;
    float angle = atan(delta.y, delta.x + 0.0001) / 6.2831853 + 0.5;
    half3 shimmerCol = mix(xiaomiAurora(angle + uTime * 0.22), half3(1.0, 0.98, 0.96), half(0.42));
    half sheenAlpha = half(clamp(crest * 0.36 + strength * 0.10, 0.0, 0.45));
    // Soft screen blend keeps highlights luminous on both pure white and pure black screens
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

    private const val AMBIENT_BACKDROP_AGSL = """
uniform float2 uResolution;
uniform float uTime;
uniform float uAlpha;

half4 main(float2 fragCoord) {
    if (uAlpha <= 0.002) return half4(0.0);
    float2 res = max(uResolution, float2(2.0));
    float2 uv = fragCoord / res;

    // Deep velvety HyperOS obsidian slate
    half3 col = half3(0.047, 0.059, 0.098);

    // Upper-left deep sapphire aura
    float2 c1 = float2(0.08 + 0.04 * sin(uTime * 0.55), 0.14 + 0.04 * cos(uTime * 0.45));
    float d1 = length((uv - c1) * float2(1.15, 0.85));
    col += half3(0.11, 0.22, 0.46) * half(exp(-d1 * d1 * 4.4) * 0.72);

    // Mid-right soft amethyst-plum aura
    float2 c2 = float2(0.95 + 0.03 * cos(uTime * 0.48), 0.48 + 0.06 * sin(uTime * 0.42));
    float d2 = length((uv - c2) * float2(1.25, 0.80));
    col += half3(0.32, 0.13, 0.30) * half(exp(-d2 * d2 * 4.8) * 0.68);

    // Bottom horizon soft Super-XiaoAi twilight bloom (indigo + warm coral hint)
    float2 c3 = float2(0.46 + 0.12 * sin(uTime * 0.62), 0.99);
    float d3 = length((uv - c3) * float2(0.95, 2.35));
    col += half3(0.27, 0.21, 0.52) * half(exp(-d3 * d3 * 2.8) * 0.82);

    float2 c4 = float2(0.76 + 0.08 * cos(uTime * 0.52), 0.96);
    float d4 = length((uv - c4) * float2(1.15, 2.55));
    col += half3(0.46, 0.22, 0.24) * half(exp(-d4 * d4 * 3.4) * 0.52);

    half a = half(clamp(uAlpha, 0.0, 1.0));
    return half4(col * a, a);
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
    fun createAmbientBackdropShader(): RuntimeShader? = runCatching {
        RuntimeShader(AMBIENT_BACKDROP_AGSL)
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
            interpolator = PathInterpolator(0.16f, 0.92f, 0.24f, 1.0f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                chargeProgress = f
                glowIntensity = (0.28f + 0.72f * f).coerceIn(0f, 1f)
            }
            start()
        }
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

    fun stopAndFadeOut(onEnd: () -> Unit) {
        chargeAnimator?.cancel()
        chargeAnimator = null
        val startIntensity = glowIntensity
        val startCharge = chargeProgress
        if (startIntensity <= 0.02f) {
            stopImmediate()
            onEnd()
            return
        }
        cancelAnimator?.cancel()
        cancelAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 155L
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                glowIntensity = startIntensity * f
                chargeProgress = startCharge * (0.4f + 0.6f * f)
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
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
        fallbackMistPaint.shader = RadialGradient(
            w * 0.5f + driftX,
            domeCy,
            domeR,
            intArrayOf(
                Color.argb(mistAlpha, 255, 130, 128),
                Color.argb((mistAlpha * 0.72f).roundToInt(), 167, 139, 250),
                Color.argb((mistAlpha * 0.42f).roundToInt(), 79, 158, 255),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.40f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, h - domeR, w, h, fallbackMistPaint)

        // Luminous pill highlight along bottom edge
        val pillW = w * (0.28f + 0.44f * cp)
        val pillH = dp(10f + 8f * cp)
        val pillAlpha = (220 * glowIntensity).roundToInt().coerceIn(0, 255)
        fallbackPillPaint.shader = LinearGradient(
            w * 0.5f - pillW * 0.5f, h,
            w * 0.5f + pillW * 0.5f, h,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(pillAlpha, 255, 162, 118),
                Color.argb(pillAlpha, 255, 224, 240),
                Color.argb(pillAlpha, 110, 180, 255),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.22f, 0.5f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
        fallbackRect.set(w * 0.5f - pillW * 0.5f, h - pillH, w * 0.5f + pillW * 0.5f, h + pillH * 0.5f)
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
