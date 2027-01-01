package com.hyperhalo.core

import android.app.Dialog
import android.content.Context
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import com.hyperhalo.BuildConfig
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/**
 * Integrates HyperLight SFG API (`HyperLightSoftGlassClient`) with HyperOS 4 glass rendering:
 * - On privileged hosts where `View.getPassWindowBlurEnabled()` is permitted, uses native `MiGlass`.
 * - On standard app processes where Xiaomi restricts `PassBlur` to system packages, avoids black
 *   unbound `MiGlass` and renders Android 12+ `Window.setBackgroundBlurRadius()` paired with a
 *   4-layer optical [SoftGlassOpticalDrawable] driven live by HyperLight's 42-slot parameters.
 */
object HyperMaterialHelper {

    private const val TAG = "HyperMaterialHelper"
    internal const val GLASS_PARAMS_SIZE = HyperLightSoftGlassClient.GLASS_PARAMS_SIZE
    internal const val DEFAULT_SLOT_MASK = HyperLightSoftGlassClient.DEFAULT_SLOT_MASK
    internal const val DEFAULT_BASE_SMALL_BLUR = 36
    internal const val DEFAULT_BASE_BIG_BLUR = 500
    internal const val DEFAULT_BG_BLUR_RADIUS = 100
    internal const val WARMUP_HIDDEN_ALPHA = 0.001f

    internal val DEFAULT_UNIFIED_BASE_PARAMS = floatArrayOf(
        0.67f, 0.16f, 0.09f, 0.0f, 0.24f, 1.4f, -0.02f, 0.30f,
        0.6f, 1.0f, 0.03f, 1.0f, 1.0f, 1.0f, 0.10f, 0.2f,
        0.3f, 1.0f, 1.0f, 72.0f, 3.8f, 80.0f, 800.0f, 1.2f,
        1.0f, -0.4f, 0.6f, -0.8f, 1.4f, 0.7f, 0.8f, 1.15f,
        4.0f, 2.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 0.0f
    )

    data class SfgSnapshot(
        val connected: Boolean = false,
        val active: Boolean = false,
        val softGlassEnabled: Boolean = false,
        val materialActive: Boolean = false,
        val unifyEnabled: Boolean = false,
        val presetId: String = "",
        val revision: Long = 0L,
        val glassBlurPercent: Int = 100,
        val backgroundBlurPercent: Int = 100,
        val sidebarBrightness: Float = 0.0f,
        val offsetSidePanel: Float = 0.6f,
        val shadeBlendColor: Int = 0,
        val slotMask: Long = DEFAULT_SLOT_MASK,
        val unifiedBaseParams: FloatArray = DEFAULT_UNIFIED_BASE_PARAMS.clone(),
        val slotOffsets: FloatArray = FloatArray(GLASS_PARAMS_SIZE)
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SfgSnapshot) return false
            return connected == other.connected &&
                active == other.active &&
                softGlassEnabled == other.softGlassEnabled &&
                materialActive == other.materialActive &&
                unifyEnabled == other.unifyEnabled &&
                presetId == other.presetId &&
                revision == other.revision &&
                glassBlurPercent == other.glassBlurPercent &&
                backgroundBlurPercent == other.backgroundBlurPercent &&
                sidebarBrightness == other.sidebarBrightness &&
                offsetSidePanel == other.offsetSidePanel &&
                shadeBlendColor == other.shadeBlendColor &&
                slotMask == other.slotMask &&
                unifiedBaseParams.contentEquals(other.unifiedBaseParams) &&
                slotOffsets.contentEquals(other.slotOffsets)
        }

        override fun hashCode(): Int {
            var result = connected.hashCode()
            result = 31 * result + active.hashCode()
            result = 31 * result + softGlassEnabled.hashCode()
            result = 31 * result + materialActive.hashCode()
            result = 31 * result + unifyEnabled.hashCode()
            result = 31 * result + presetId.hashCode()
            result = 31 * result + revision.hashCode()
            result = 31 * result + glassBlurPercent
            result = 31 * result + backgroundBlurPercent
            result = 31 * result + sidebarBrightness.hashCode()
            result = 31 * result + offsetSidePanel.hashCode()
            result = 31 * result + shadeBlendColor
            result = 31 * result + slotMask.hashCode()
            result = 31 * result + unifiedBaseParams.contentHashCode()
            result = 31 * result + slotOffsets.contentHashCode()
            return result
        }
    }

    enum class GlassSurfaceStyle {
        DEFAULT,
        READABLE_PANEL
    }

    enum class SystemMaterialMode(val displayName: String) {
        SOFT_GLASS("系统柔光玻璃"),
        LIGHT_FROSTED("系统轻透磨砂"),
        BLUR_DISABLED("系统模糊已关闭")
    }

    enum class EffectiveCardMaterial {
        SOFT_GLASS,
        LIGHT_FROSTED,
        SOLID,
        DARK_PILL
    }

    data class MediaBadgeStyle(
        val background: Drawable,
        val textColor: Int,
        val shadowColor: Int
    )

    internal fun resolveEffectiveCardMaterial(
        cardMaterialPref: String,
        useHyperLightSfg: Boolean,
        systemMode: SystemMaterialMode
    ): EffectiveCardMaterial = when (PortalPrefs.normalizeCardBadgeMaterialMode(cardMaterialPref)) {
        PortalPrefs.CARD_MATERIAL_SOFT_GLASS -> EffectiveCardMaterial.SOFT_GLASS
        PortalPrefs.CARD_MATERIAL_LIGHT_FROSTED -> EffectiveCardMaterial.LIGHT_FROSTED
        PortalPrefs.CARD_MATERIAL_DARK_PILL -> EffectiveCardMaterial.DARK_PILL
        else -> if (useHyperLightSfg) {
            EffectiveCardMaterial.SOFT_GLASS
        } else {
            when (systemMode) {
                SystemMaterialMode.SOFT_GLASS -> EffectiveCardMaterial.SOFT_GLASS
                SystemMaterialMode.LIGHT_FROSTED -> EffectiveCardMaterial.LIGHT_FROSTED
                SystemMaterialMode.BLUR_DISABLED -> EffectiveCardMaterial.SOLID
            }
        }
    }

    private class OpticalCardRimDrawable(
        private val cornerRadiusPx: Float,
        private val isDark: Boolean,
        private val density: Float,
        private val topAlpha: Int,
        private val midAlpha: Int,
        private val bottomAlpha: Int,
        private val strokeDp: Float,
        private val contourAlpha: Int
    ) : Drawable() {
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (strokeDp * density).coerceAtLeast(1.5f)
        }
        private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (0.5f * density).coerceAtLeast(1f)
            color = Color.argb(contourAlpha, if (isDark) 0 else 20, if (isDark) 0 else 23, if (isDark) 0 else 31)
        }
        private val rimRect = RectF()
        private val contourRect = RectF()

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            super.onBoundsChange(bounds)
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val inset = rimPaint.strokeWidth * 0.5f
            rimRect.set(inset, inset, w - inset, h - inset)
            val cInset = contourPaint.strokeWidth * 0.5f
            contourRect.set(cInset, cInset, w - cInset, h - cInset)
            rimPaint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(
                    Color.argb(topAlpha, 255, 255, 255),
                    Color.argb(midAlpha, 255, 255, 255),
                    Color.argb(bottomAlpha, 255, 255, 255)
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        override fun draw(canvas: Canvas) {
            val w = rimRect.width()
            val h = rimRect.height()
            if (w <= 0f || h <= 0f) return
            val maxR = minOf(bounds.width(), bounds.height()) / 2f
            val r = (cornerRadiusPx - rimPaint.strokeWidth * 0.5f).coerceIn(0f, maxR)
            canvas.drawRoundRect(rimRect, r, r, rimPaint)
            if (contourAlpha > 0) {
                val cr = (cornerRadiusPx - contourPaint.strokeWidth * 0.5f).coerceIn(0f, maxR)
                canvas.drawRoundRect(contourRect, cr, cr, contourPaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            val clamped = alpha.coerceIn(0, 255)
            rimPaint.alpha = clamped
            contourPaint.alpha = (contourAlpha * (clamped / 255f)).roundToInt()
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            rimPaint.colorFilter = colorFilter
            contourPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    fun createMediaBadgeStyle(
        context: Context,
        cornerRadiusPx: Float,
        isDark: Boolean
    ): MediaBadgeStyle {
        val settings = PortalPrefs.settings.value
        val sysMode = resolveSystemMaterialMode(context)
        val effective = resolveEffectiveCardMaterial(
            cardMaterialPref = settings.cardBadgeMaterialMode,
            useHyperLightSfg = settings.useHyperLightSfg,
            systemMode = sysMode
        )
        val density = context.resources.displayMetrics.density
        return when (effective) {
            EffectiveCardMaterial.SOFT_GLASS -> {
                val sfg = getSfgSnapshot(context)
                val sfgActive = sfg.connected && sfg.softGlassEnabled
                val params42 = buildMiGlassParams(sfg)
                MediaBadgeStyle(
                    background = SoftGlassOpticalDrawable(
                        cornerRadiusPx = cornerRadiusPx,
                        isDark = isDark,
                        params42 = params42,
                        sfgActive = sfgActive,
                        unifyEnabled = sfg.unifyEnabled,
                        offsetSidePanel = sfg.offsetSidePanel,
                        density = density,
                        surfaceStyle = GlassSurfaceStyle.READABLE_PANEL
                    ),
                    textColor = if (isDark) BackdropContrastResolver.LIGHT_TEXT_COLOR else BackdropContrastResolver.DARK_TEXT_COLOR,
                    shadowColor = if (isDark) BackdropContrastResolver.LIGHT_TEXT_SHADOW else BackdropContrastResolver.DARK_TEXT_SHADOW
                )
            }
            EffectiveCardMaterial.LIGHT_FROSTED -> MediaBadgeStyle(
                background = SystemLightFrostedDrawable(
                    cornerRadiusPx = cornerRadiusPx,
                    isDark = isDark,
                    density = density,
                    surfaceStyle = GlassSurfaceStyle.READABLE_PANEL
                ),
                textColor = if (isDark) BackdropContrastResolver.LIGHT_TEXT_COLOR else BackdropContrastResolver.DARK_TEXT_COLOR,
                shadowColor = if (isDark) BackdropContrastResolver.LIGHT_TEXT_SHADOW else BackdropContrastResolver.DARK_TEXT_SHADOW
            )
            EffectiveCardMaterial.SOLID -> MediaBadgeStyle(
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = cornerRadiusPx
                    setColor(Color.parseColor(if (isDark) "#E61D222B" else "#EBFFFFFF"))
                    setStroke((0.8f * density).roundToInt().coerceAtLeast(1), Color.parseColor(if (isDark) "#38FFFFFF" else "#22000000"))
                },
                textColor = if (isDark) BackdropContrastResolver.LIGHT_TEXT_COLOR else BackdropContrastResolver.DARK_TEXT_COLOR,
                shadowColor = Color.TRANSPARENT
            )
            EffectiveCardMaterial.DARK_PILL -> MediaBadgeStyle(
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = cornerRadiusPx
                    setColor(Color.parseColor("#88000000"))
                    setStroke((1f * density).roundToInt().coerceAtLeast(1), Color.parseColor("#44FFFFFF"))
                },
                textColor = Color.WHITE,
                shadowColor = Color.parseColor("#66000000")
            )
        }
    }

    fun createCardBorderDrawable(
        context: Context,
        cornerRadiusPx: Float,
        isDark: Boolean
    ): Drawable {
        val settings = PortalPrefs.settings.value
        val sysMode = resolveSystemMaterialMode(context)
        val effective = resolveEffectiveCardMaterial(
            cardMaterialPref = settings.cardBadgeMaterialMode,
            useHyperLightSfg = settings.useHyperLightSfg,
            systemMode = sysMode
        )
        val density = context.resources.displayMetrics.density
        return when (effective) {
            EffectiveCardMaterial.SOFT_GLASS -> {
                val sfg = getSfgSnapshot(context)
                val params42 = buildMiGlassParams(sfg)
                val dirScale = (params42[28].coerceIn(0.2f, 3.0f) / 1.4f).coerceIn(0.45f, 1.5f)
                val oppScale = (params42[29].coerceIn(0.1f, 2.0f) / 0.7f).coerceIn(0.45f, 1.4f)
                OpticalCardRimDrawable(
                    cornerRadiusPx = cornerRadiusPx,
                    isDark = isDark,
                    density = density,
                    topAlpha = ((if (isDark) 0xA8 else 0xD8) * dirScale).roundToInt().coerceIn(80, 235),
                    midAlpha = ((if (isDark) 0x3C else 0x5A) * dirScale).roundToInt().coerceIn(28, 128),
                    bottomAlpha = ((if (isDark) 0x6A else 0x98) * oppScale).roundToInt().coerceIn(48, 180),
                    strokeDp = 1.5f,
                    contourAlpha = if (isDark) 0x26 else 0x16
                )
            }
            EffectiveCardMaterial.LIGHT_FROSTED -> OpticalCardRimDrawable(
                cornerRadiusPx = cornerRadiusPx,
                isDark = isDark,
                density = density,
                topAlpha = if (isDark) 0x96 else 0xE6,
                midAlpha = if (isDark) 0x36 else 0x6E,
                bottomAlpha = if (isDark) 0x5E else 0xA4,
                strokeDp = 1.5f,
                contourAlpha = if (isDark) 0x2C else 0x18
            )
            EffectiveCardMaterial.SOLID -> GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = cornerRadiusPx
                setStroke(
                    (1.5f * density).roundToInt().coerceAtLeast(1),
                    Color.parseColor(if (isDark) "#55FFFFFF" else "#26000000")
                )
            }
            EffectiveCardMaterial.DARK_PILL -> GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = cornerRadiusPx
                setStroke(
                    (2f * density).roundToInt().coerceAtLeast(1),
                    Color.parseColor(if (isDark) "#66FFFFFF" else "#CCFFFFFF")
                )
            }
        }
    }

    private data class TrackedWindow(
        val windowRef: WeakReference<Window>,
        val cornerRadiusPx: Float,
        val isDark: Boolean,
        val surfaceStyle: GlassSurfaceStyle,
        val smoothCorner: Boolean = true
    )

    private class GlassViewLifecycle(
        @Volatile var onAttachOrResize: (View) -> Unit
    ) : View.OnAttachStateChangeListener, View.OnLayoutChangeListener {
        private var committed = false
        private var lastCommittedW = -1
        private var lastCommittedH = -1

        fun resetCommitState() {
            committed = false
            lastCommittedW = -1
            lastCommittedH = -1
        }

        fun commitIfNeeded(v: View): Boolean {
            if (!v.isAttachedToWindow) return false
            val w = v.width
            val h = v.height
            if (w <= 0 || h <= 0) return false
            if (committed && w == lastCommittedW && h == lastCommittedH) return true
            committed = true
            lastCommittedW = w
            lastCommittedH = h
            onAttachOrResize(v)
            return true
        }

        override fun onViewAttachedToWindow(v: View) {
            if (!commitIfNeeded(v)) {
                v.post { commitIfNeeded(v) }
            }
        }

        override fun onViewDetachedFromWindow(v: View) {
            resetCommitState()
            HyperLightSoftGlassClient.clearSystemGlass(v)
        }

        override fun onLayoutChange(
            v: View,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            oldLeft: Int,
            oldTop: Int,
            oldRight: Int,
            oldBottom: Int
        ) {
            val w = right - left
            val h = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if (v.isAttachedToWindow && w > 0 && h > 0 && (!committed || w != oldW || h != oldH)) {
                commitIfNeeded(v)
            }
        }
    }

    internal class SoftGlassOpticalDrawable(
        private val cornerRadiusPx: Float,
        private val isDark: Boolean,
        params42: FloatArray,
        sfgActive: Boolean,
        unifyEnabled: Boolean,
        offsetSidePanel: Float,
        private val density: Float,
        surfaceStyle: GlassSurfaceStyle = GlassSurfaceStyle.DEFAULT
    ) : Drawable() {

        private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val bodyRect = RectF()
        private val rimRect = RectF()
        private val contourRect = RectF()

        private val bodyColor: Int
        private val innerBottomStrength: Float
        private val rimTopAlpha: Int
        private val rimBottomAlpha: Int
        private val rimMidAlpha: Int
        private val bodyBaseAlpha: Int
        private val contourBaseAlpha: Int

        init {
            val alphaSlot = params42[14].coerceIn(0f, 0.6f)
            val bgBrightSlot = params42[34].coerceIn(-1.0f, 1.2f)
            val userBrightDelta = (if (sfgActive && unifyEnabled) {
                bgBrightSlot - offsetSidePanel
            } else {
                bgBrightSlot
            }).coerceIn(-0.6f, 0.6f)

            val tintR = (params42[11].coerceIn(0f, 1f) * 255f)
            val tintG = (params42[12].coerceIn(0f, 1f) * 255f)
            val tintB = (params42[13].coerceIn(0f, 1f) * 255f)
            val tintDiffers = kotlin.math.abs(params42[11] - 1f) > 0.02f ||
                kotlin.math.abs(params42[12] - 1f) > 0.02f ||
                kotlin.math.abs(params42[13] - 1f) > 0.02f

            val baseR = if (isDark) 44f else 244f
            val baseG = if (isDark) 48f else 246f
            val baseB = if (isDark) 58f else 250f
            val brightShift = userBrightDelta * (if (isDark) 60f else 18f)

            var r = (baseR + brightShift).coerceIn(12f, 255f)
            var g = (baseG + brightShift).coerceIn(12f, 255f)
            var b = (baseB + brightShift).coerceIn(12f, 255f)
            if (tintDiffers) {
                val mixRatio = params42[16].coerceIn(0f, 0.65f)
                r = r + (tintR - r) * mixRatio
                g = g + (tintG - g) * mixRatio
                b = b + (tintB - b) * mixRatio
            }

            val baseAlpha = if (surfaceStyle == GlassSurfaceStyle.READABLE_PANEL) {
                if (isDark) {
                    (0.56f + alphaSlot * 0.55f).coerceIn(0.50f, 0.78f)
                } else {
                    (0.62f + alphaSlot * 0.48f).coerceIn(0.56f, 0.82f)
                }
            } else if (isDark) {
                (0.30f + alphaSlot * 0.65f).coerceIn(0.22f, 0.54f)
            } else if (!sfgActive) {
                (0.34f + alphaSlot * 0.45f).coerceIn(0.26f, 0.46f)
            } else {
                (0.38f + alphaSlot * 0.55f).coerceIn(0.30f, 0.58f)
            }
            val aInt = (baseAlpha * 255f).roundToInt().coerceIn(28, 215)
            bodyColor = Color.argb(aInt, r.roundToInt(), g.roundToInt(), b.roundToInt())
            bodyPaint.color = bodyColor

            innerBottomStrength = (params42[10].coerceIn(0f, 0.2f) / 0.03f).coerceIn(0.4f, 1.8f)
            val dirScale = (params42[28].coerceIn(0.2f, 3.0f) / 1.4f).coerceIn(0.25f, 1.8f)
            val oppScale = (params42[29].coerceIn(0.1f, 2.0f) / 0.7f).coerceIn(0.25f, 1.6f)

            rimTopAlpha = ((if (isDark) 0x42 else 0x5C) * dirScale).roundToInt().coerceIn(14, 120)
            rimMidAlpha = ((if (isDark) 0x10 else 0x16) * dirScale).roundToInt().coerceIn(6, 48)
            rimBottomAlpha = ((if (isDark) 0x24 else 0x34) * oppScale).roundToInt().coerceIn(10, 88)

            rimPaint.strokeWidth = (0.75f * density).coerceAtLeast(1.2f)
            contourPaint.strokeWidth = (0.5f * density).coerceAtLeast(1f)
            contourPaint.color = Color.parseColor(if (isDark) "#1A000000" else "#0D000000")
            bodyBaseAlpha = Color.alpha(bodyColor)
            contourBaseAlpha = Color.alpha(contourPaint.color)
        }

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            super.onBoundsChange(bounds)
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return

            bodyRect.set(0f, 0f, w, h)
            val rimInset = 0.4f * density
            rimRect.set(rimInset, rimInset, w - rimInset, h - rimInset)
            val contourInset = 0.25f * density
            contourRect.set(contourInset, contourInset, w - contourInset, h - contourInset)

            val topSheenAlpha = (if (isDark) 0x10 else 0x14)
            val botSheenAlpha = ((if (isDark) 0x16 else 0x24) * innerBottomStrength).roundToInt().coerceIn(10, 68)
            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(
                    Color.argb(topSheenAlpha, 255, 255, 255),
                    Color.TRANSPARENT,
                    Color.argb(botSheenAlpha, 255, 255, 255)
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )

            rimPaint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(
                    Color.argb(rimTopAlpha, 255, 255, 255),
                    Color.argb(rimMidAlpha, 255, 255, 255),
                    Color.argb(rimBottomAlpha, 255, 255, 255)
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        override fun getOutline(outline: Outline) {
            val w = bounds.width()
            val h = bounds.height()
            if (w > 0 && h > 0) {
                val r = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
                outline.setRoundRect(bounds, r)
            } else {
                outline.setRoundRect(0, 0, 1, 1, cornerRadiusPx.coerceAtLeast(0f))
            }
            outline.alpha = 1f
        }

        override fun draw(canvas: Canvas) {
            val w = bodyRect.width()
            val h = bodyRect.height()
            if (w <= 0f || h <= 0f) return
            val r = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
            canvas.drawRoundRect(bodyRect, r, r, bodyPaint)
            canvas.drawRoundRect(bodyRect, r, r, sheenPaint)
            val rimRadius = (r - 0.4f * density).coerceAtLeast(0f)
            canvas.drawRoundRect(rimRect, rimRadius, rimRadius, rimPaint)
            val contourRadius = (r - 0.25f * density).coerceAtLeast(0f)
            canvas.drawRoundRect(contourRect, contourRadius, contourRadius, contourPaint)
        }

        override fun setAlpha(alpha: Int) {
            val clamped = alpha.coerceIn(0, 255)
            val scale = clamped / 255f
            bodyPaint.alpha = (bodyBaseAlpha * scale).roundToInt()
            sheenPaint.alpha = clamped
            rimPaint.alpha = clamped
            contourPaint.alpha = (contourBaseAlpha * scale).roundToInt()
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bodyPaint.colorFilter = colorFilter
            sheenPaint.colorFilter = colorFilter
            rimPaint.colorFilter = colorFilter
            contourPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * Airy light-frosted optical surface ("轻透磨砂风格") paired with system Window blur
     * when the user turns off HyperLight SFG soft-glass mode.
     */
    internal class SystemLightFrostedDrawable(
        private val cornerRadiusPx: Float,
        private val isDark: Boolean,
        private val density: Float,
        surfaceStyle: GlassSurfaceStyle = GlassSurfaceStyle.DEFAULT
    ) : Drawable() {

        private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val frostSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val bodyRect = RectF()
        private val rimRect = RectF()
        private val contourRect = RectF()

        private val topTintAlpha: Int
        private val bottomTintAlpha: Int
        private val rimTopAlpha: Int
        private val rimMidAlpha: Int
        private val rimBottomAlpha: Int
        private val bodyBaseAlpha: Int
        private val contourBaseAlpha: Int

        init {
            val isReadable = surfaceStyle == GlassSurfaceStyle.READABLE_PANEL
            // Light & airy frosted tint: crisp legibility while preserving soft translucent depth
            bodyPaint.color = if (isDark) {
                Color.parseColor(if (isReadable) "#9E181C24" else "#661F242E")
            } else {
                Color.parseColor(if (isReadable) "#A8F7F9FC" else "#6EF7F9FC")
            }
            topTintAlpha = if (isDark) 0x16 else 0x38
            bottomTintAlpha = if (isDark) 0x0A else 0x1A
            rimTopAlpha = if (isDark) 0x3A else 0xB8
            rimMidAlpha = if (isDark) 0x14 else 0x4C
            rimBottomAlpha = if (isDark) 0x24 else 0x72

            rimPaint.strokeWidth = (0.75f * density).coerceAtLeast(1.2f)
            contourPaint.strokeWidth = (0.5f * density).coerceAtLeast(1f)
            contourPaint.color = Color.parseColor(if (isDark) "#26000000" else "#12000000")
            bodyBaseAlpha = Color.alpha(bodyPaint.color)
            contourBaseAlpha = Color.alpha(contourPaint.color)
        }

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            super.onBoundsChange(bounds)
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return

            bodyRect.set(0f, 0f, w, h)
            val rimInset = 0.4f * density
            rimRect.set(rimInset, rimInset, w - rimInset, h - rimInset)
            val contourInset = 0.25f * density
            contourRect.set(contourInset, contourInset, w - contourInset, h - contourInset)

            frostSheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(
                    Color.argb(topTintAlpha, 255, 255, 255),
                    Color.TRANSPARENT,
                    Color.argb(bottomTintAlpha, 255, 255, 255)
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )

            rimPaint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(
                    Color.argb(rimTopAlpha, 255, 255, 255),
                    Color.argb(rimMidAlpha, 255, 255, 255),
                    Color.argb(rimBottomAlpha, 255, 255, 255)
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        override fun getOutline(outline: Outline) {
            val w = bounds.width()
            val h = bounds.height()
            if (w > 0 && h > 0) {
                val r = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
                outline.setRoundRect(bounds, r)
            } else {
                outline.setRoundRect(0, 0, 1, 1, cornerRadiusPx.coerceAtLeast(0f))
            }
            outline.alpha = 1f
        }

        override fun draw(canvas: Canvas) {
            val w = bodyRect.width()
            val h = bodyRect.height()
            if (w <= 0f || h <= 0f) return
            val r = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
            canvas.drawRoundRect(bodyRect, r, r, bodyPaint)
            canvas.drawRoundRect(bodyRect, r, r, frostSheenPaint)
            val rimRadius = (r - 0.4f * density).coerceAtLeast(0f)
            canvas.drawRoundRect(rimRect, rimRadius, rimRadius, rimPaint)
            val contourRadius = (r - 0.25f * density).coerceAtLeast(0f)
            canvas.drawRoundRect(contourRect, contourRadius, contourRadius, contourPaint)
        }

        override fun setAlpha(alpha: Int) {
            val clamped = alpha.coerceIn(0, 255)
            val scale = clamped / 255f
            bodyPaint.alpha = (bodyBaseAlpha * scale).roundToInt()
            frostSheenPaint.alpha = clamped
            rimPaint.alpha = clamped
            contourPaint.alpha = (contourBaseAlpha * scale).roundToInt()
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bodyPaint.colorFilter = colorFilter
            frostSheenPaint.colorFilter = colorFilter
            rimPaint.colorFilter = colorFilter
            contourPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    @Volatile
    private var sfgClient: HyperLightSoftGlassClient? = null

    @Volatile
    private var systemMaterialObserverRegistered: Boolean = false

    @Volatile
    private var passBlurAllowedInProcess: Boolean? = null

    /** Elapsed-realtime of the last failed PassWindowBlur probe (cooldown retry instead of permanent disable). */
    @Volatile
    private var passBlurFailedAtMs: Long = 0L

    @Volatile
    private var lastObserverAttemptMs: Long = 0L

    @Volatile
    private var cachedSystemMaterialMode: SystemMaterialMode? = null

    @Volatile
    private var cachedSystemMaterialModeAtMs: Long = 0L

    internal const val PASS_BLUR_RETRY_COOLDOWN_MS = 5_000L
    internal const val SYSTEM_MODE_CACHE_TTL_MS = 1_000L
    internal const val OBSERVER_RETRY_COOLDOWN_MS = 5_000L
    internal const val MATERIAL_READY_TIMEOUT_MS = 3_000L
    private const val MATERIAL_READY_MAX_CHECKS = 10

    /** True when the PassWindowBlur capability should be (re)probed now. */
    internal fun shouldProbePassBlur(cachedAllowed: Boolean?, failedAtMs: Long, nowMs: Long): Boolean =
        when (cachedAllowed) {
            null -> true
            true -> false
            false -> nowMs - failedAtMs >= PASS_BLUR_RETRY_COOLDOWN_MS
        }

    /** True when a cached system-material mode may still be served without re-reading Settings. */
    internal fun isSystemModeCacheValid(hasCached: Boolean, cachedAtMs: Long, nowMs: Long): Boolean =
        hasCached && nowMs >= cachedAtMs && nowMs - cachedAtMs < SYSTEM_MODE_CACHE_TTL_MS

    private fun isPassBlurDisallowedNow(): Boolean =
        passBlurAllowedInProcess == false &&
            !shouldProbePassBlur(false, passBlurFailedAtMs, SystemClock.elapsedRealtime())

    private fun resetDecorElevation(decor: View) {
        if (decor.elevation != 0f) decor.elevation = 0f
    }

    private fun removeLifecycle(view: View) {
        val lifecycle = lifecycleMap.remove(view) ?: return
        view.removeOnAttachStateChangeListener(lifecycle)
        view.removeOnLayoutChangeListener(lifecycle)
    }

    private val trackedWindows = CopyOnWriteArrayList<TrackedWindow>()
    private val lifecycleMap: MutableMap<View, GlassViewLifecycle> =
        Collections.synchronizedMap(WeakHashMap())

    private val methodViewSetSmoothCornerEnabled: Method? by lazy {
        findClassMethod(View::class.java, "setSmoothCornerEnabled", Boolean::class.javaPrimitiveType!!)
    }
    private val methodSetMiBackgroundBlurPath: Method? by lazy {
        findClassMethod(View::class.java, "setMiBackgroundBlurPath", Path::class.java)
    }
    private val methodClearMiBackgroundBlendColor: Method? by lazy {
        findClassMethod(View::class.java, "clearMiBackgroundBlendColor")
    }
    private val methodAddMiBackgroundBlendColor: Method? by lazy {
        findClassMethod(
            View::class.java,
            "addMiBackgroundBlendColor",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        )
    }
    private val methodSetMiViewMaterialType: Method? by lazy {
        findClassMethod(View::class.java, "setMiViewMaterialType", Int::class.javaPrimitiveType!!)
    }
    private val methodSetMiViewBlurMode: Method? by lazy {
        findClassMethod(View::class.java, "setMiViewBlurMode", Int::class.javaPrimitiveType!!)
    }
    private val methodSetMiBackgroundBlurMode: Method? by lazy {
        findClassMethod(View::class.java, "setMiBackgroundBlurMode", Int::class.javaPrimitiveType!!)
    }
    private val methodSetMiBackgroundBlurRadius: Method? by lazy {
        findClassMethod(View::class.java, "setMiBackgroundBlurRadius", Int::class.javaPrimitiveType!!)
    }
    private val methodSetPassWindowBlurEnabled: Method? by lazy {
        findClassMethod(View::class.java, "setPassWindowBlurEnabled", Boolean::class.javaPrimitiveType!!)
    }
    private val methodGetPassWindowBlurEnabled: Method? by lazy {
        findClassMethod(View::class.java, "getPassWindowBlurEnabled")
    }
    private data class StockGlassConfig(
        val params42: FloatArray,
        val smallBlurPx: Int,
        val bigBlurPx: Int
    )

    private val baseGlassBlurRadii: Pair<Int, Int> by lazy {
        resolveStockGlassBlurRadii()
    }
    private val stockLightGlassConfig: StockGlassConfig by lazy {
        resolveStockGlassConfig(isDark = false)
    }
    private val stockDarkGlassConfig: StockGlassConfig by lazy {
        resolveStockGlassConfig(isDark = true)
    }

    @Synchronized
    fun init(context: Context) {
        val appCtx = context.applicationContext ?: context
        val existing = sfgClient
        if (existing != null) {
            // Retry (throttled) when an earlier registration failed, e.g. during Direct Boot.
            existing.start()
            if (!systemMaterialObserverRegistered) registerSystemMaterialObserver(appCtx)
            return
        }
        val client = HyperLightSoftGlassClient(
            appCtx,
            BuildConfig.APPLICATION_ID,
            "HyperHalo",
            BuildConfig.VERSION_NAME
        ) { snap ->
            reapplyTrackedWindows(appCtx, fromClientSnapshot(snap))
        }
        sfgClient = client
        client.start()
        registerSystemMaterialObserver(appCtx)
    }

    private fun registerSystemMaterialObserver(appCtx: Context) {
        if (systemMaterialObserverRegistered) return
        val now = SystemClock.elapsedRealtime()
        if (lastObserverAttemptMs != 0L && now - lastObserverAttemptMs < OBSERVER_RETRY_COOLDOWN_MS) return
        lastObserverAttemptMs = now
        runCatching {
            val cr = appCtx.contentResolver
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    cachedSystemMaterialMode = null
                    if (!PortalPrefs.settings.value.useHyperLightSfg) {
                        reapplyForSettingsChange(appCtx)
                    }
                }
            }
            cr.registerContentObserver(Settings.Secure.getUriFor("material_style"), false, observer)
            cr.registerContentObserver(Settings.Secure.getUriFor("material_style_selected"), false, observer)
            cr.registerContentObserver(Settings.Secure.getUriFor("background_blur_enable"), false, observer)
            // Only flag as registered once every registration succeeded.
            systemMaterialObserverRegistered = true
        }
    }

    fun resolveSurfaceContrastMetrics(
        context: Context,
        isDark: Boolean,
        surfaceStyle: GlassSurfaceStyle
    ): BackdropContrastResolver.SurfaceContrastMetrics {
        val useSfg = PortalPrefs.settings.value.useHyperLightSfg
        val sysMode = if (useSfg) null else resolveSystemMaterialMode(context)
        return when (sysMode) {
            SystemMaterialMode.BLUR_DISABLED -> BackdropContrastResolver.SurfaceContrastMetrics(
                surfaceAlpha = 0.95f,
                surfaceLuma = if (isDark) 0.12f else 0.98f,
                lockToTheme = true
            )
            SystemMaterialMode.LIGHT_FROSTED -> BackdropContrastResolver.SurfaceContrastMetrics(
                surfaceAlpha = if (surfaceStyle == GlassSurfaceStyle.READABLE_PANEL) {
                    if (isDark) 0.62f else 0.66f
                } else {
                    if (isDark) 0.40f else 0.43f
                },
                surfaceLuma = if (isDark) 0.11f else 0.96f
            )
            else -> BackdropContrastResolver.SurfaceContrastMetrics(
                surfaceAlpha = if (surfaceStyle == GlassSurfaceStyle.READABLE_PANEL) {
                    if (isDark) 0.34f else 0.36f
                } else {
                    if (isDark) 0.08f else 0.10f
                },
                surfaceLuma = if (isDark) 0.12f else 0.96f
            )
        }
    }

    fun resolveSystemMaterialMode(context: Context): SystemMaterialMode {
        val now = SystemClock.elapsedRealtime()
        val cached = cachedSystemMaterialMode
        if (cached != null && isSystemModeCacheValid(true, cachedSystemMaterialModeAtMs, now)) return cached
        val mode = readSystemMaterialMode(context)
        cachedSystemMaterialMode = mode
        cachedSystemMaterialModeAtMs = now
        return mode
    }

    private fun readSystemMaterialMode(context: Context): SystemMaterialMode {
        val cr = context.contentResolver
        val blurEnabled = runCatching {
            Settings.Secure.getInt(cr, "background_blur_enable", 1)
        }.getOrDefault(1)
        if (blurEnabled == 0) return SystemMaterialMode.BLUR_DISABLED

        val style = runCatching {
            Settings.Secure.getInt(cr, "material_style", -1)
        }.getOrDefault(-1).let { value ->
            if (value >= 0) value else runCatching {
                Settings.Secure.getInt(cr, "material_style_selected", 0)
            }.getOrDefault(0)
        }
        return if (style == 1) SystemMaterialMode.SOFT_GLASS else SystemMaterialMode.LIGHT_FROSTED
    }

    fun refreshSfgSnapshot(context: Context) {
        init(context)
        sfgClient?.refreshAsync()
    }

    fun getSfgSnapshot(context: Context, forceRefresh: Boolean = false): SfgSnapshot {
        init(context)
        val client = sfgClient ?: return SfgSnapshot()
        val snap = if (forceRefresh) client.refreshNow() else client.snapshot
        return fromClientSnapshot(snap)
    }

    private fun fromClientSnapshot(snap: HyperLightSoftGlassClient.Snapshot): SfgSnapshot {
        if (!snap.available) return SfgSnapshot()
        return SfgSnapshot(
            connected = true,
            active = snap.softGlassEnabled || snap.materialActive,
            softGlassEnabled = snap.softGlassEnabled,
            materialActive = snap.materialActive,
            unifyEnabled = snap.unifyEnabled,
            presetId = snap.currentPresetId.orEmpty(),
            revision = snap.revision,
            glassBlurPercent = snap.glassBlurPercent,
            backgroundBlurPercent = snap.backgroundBlurPercent,
            sidebarBrightness = snap.bgBrightnessSidebar,
            offsetSidePanel = snap.offsetSidePanel,
            shadeBlendColor = snap.shadeBlendBionicsColor,
            slotMask = snap.slotMask,
            unifiedBaseParams = snap.unifiedBaseParams,
            slotOffsets = snap.slotOffsets
        )
    }

    fun applyWindowGlassBlur(
        context: Context,
        window: Window,
        cornerRadiusPx: Float,
        isDark: Boolean,
        surfaceStyle: GlassSurfaceStyle = GlassSurfaceStyle.DEFAULT,
        smoothCorner: Boolean = true
    ): Int {
        init(context)
        trackWindow(window, cornerRadiusPx, isDark, surfaceStyle, smoothCorner)
        val sfg = getSfgSnapshot(context)
        return applyGlassToWindow(context, window, cornerRadiusPx, isDark, sfg, surfaceStyle, smoothCorner)
    }

    private val windowUsesNativeContentGlass = Collections.synchronizedMap(WeakHashMap<Window, Boolean>())

    fun resolveScaleTargetView(window: Window): View {
        return if (windowUsesNativeContentGlass[window] == true) {
            window.findViewById<View>(android.R.id.content) ?: window.decorView
        } else {
            window.decorView
        }
    }

    private fun resolveGlassTargetView(window: Window): View {
        return window.findViewById<View>(android.R.id.content) ?: window.decorView
    }

    private fun configureRoundedClip(view: View, cornerRadiusPx: Float, smoothCorner: Boolean = true) {
        view.clipToOutline = true
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                val w = v.width
                val h = v.height
                if (w > 0 && h > 0) {
                    val r = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
                    outline.setRoundRect(0, 0, w, h, r)
                } else {
                    outline.setRoundRect(0, 0, 1, 1, cornerRadiusPx.coerceAtLeast(0f))
                }
            }
        }
        runCatching { methodViewSetSmoothCornerEnabled?.invoke(view, smoothCorner) }
    }

    private fun applyMiBackgroundBlurRoundRectPath(view: View, cornerRadiusPx: Float) {
        val method = methodSetMiBackgroundBlurPath ?: return
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
        val path = Path().apply {
            addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        }
        runCatching { method.invoke(view, path) }
    }

    fun reapplyForSettingsChange(context: Context) {
        val appCtx = context.applicationContext ?: context
        val sfg = getSfgSnapshot(appCtx)
        reapplyTrackedWindows(appCtx, sfg)
    }

    internal fun computeSystemFrostedBlurRadiusPx(surfaceStyle: GlassSurfaceStyle): Int =
        if (surfaceStyle == GlassSurfaceStyle.READABLE_PANEL) 104 else 88

    private fun syncScaleTargetAfterModeSwitch(decor: View, targetView: View, usesContentGlass: Boolean) {
        if (decor === targetView) return
        if (usesContentGlass) {
            if (decor.scaleX != 1f || decor.scaleY != 1f) {
                if (targetView.scaleX == 1f && targetView.scaleY == 1f) {
                    targetView.scaleX = decor.scaleX
                    targetView.scaleY = decor.scaleY
                }
                decor.scaleX = 1f
                decor.scaleY = 1f
            }
        } else {
            if (targetView.scaleX != 1f || targetView.scaleY != 1f) {
                targetView.scaleX = 1f
                targetView.scaleY = 1f
            }
        }
    }

    private fun applySystemFrostedBlur(
        context: Context,
        window: Window,
        decor: View,
        targetView: View,
        cornerRadiusPx: Float,
        isDark: Boolean,
        surfaceStyle: GlassSurfaceStyle,
        smoothCorner: Boolean = true
    ): Int {
        HyperLightSoftGlassClient.clearSystemGlass(targetView)
        if (decor !== targetView) {
            HyperLightSoftGlassClient.clearSystemGlass(decor)
        }
        resetDecorElevation(decor)
        windowUsesNativeContentGlass[window] = false
        syncScaleTargetAfterModeSwitch(decor, targetView, usesContentGlass = false)
        val blurRadius = computeSystemFrostedBlurRadiusPx(surfaceStyle)
        configureRoundedClip(decor, cornerRadiusPx, smoothCorner)
        targetView.background = null
        decor.background = null
        window.setBackgroundDrawable(
            SystemLightFrostedDrawable(
                cornerRadiusPx = cornerRadiusPx,
                isDark = isDark,
                density = context.resources.displayMetrics.density,
                surfaceStyle = surfaceStyle
            )
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { window.setBackgroundBlurRadius(blurRadius) }
        }
        decor.invalidateOutline()
        decor.invalidate()
        Log.i(TAG, "applySystemFrostedBlur: blur=$blurRadius isDark=$isDark style=$surfaceStyle")
        return blurRadius
    }

    private fun applySolidSurface(
        context: Context,
        window: Window,
        decor: View,
        targetView: View,
        cornerRadiusPx: Float,
        isDark: Boolean,
        surfaceStyle: GlassSurfaceStyle,
        smoothCorner: Boolean = true
    ): Int {
        removeLifecycle(targetView)
        HyperLightSoftGlassClient.clearSystemGlass(targetView)
        if (decor !== targetView) {
            HyperLightSoftGlassClient.clearSystemGlass(decor)
        }
        windowUsesNativeContentGlass[window] = false
        syncScaleTargetAfterModeSwitch(decor, targetView, usesContentGlass = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { window.setBackgroundBlurRadius(0) }
        }
        val density = context.resources.displayMetrics.density
        val isReadable = surfaceStyle == GlassSurfaceStyle.READABLE_PANEL
        val fillColor = if (isDark) {
            Color.parseColor(if (isReadable) "#F21E2026" else "#EA23262E")
        } else {
            Color.parseColor(if (isReadable) "#F5FFFFFF" else "#EEF7F8FA")
        }
        val strokeColor = Color.parseColor(if (isDark) "#2EFFFFFF" else "#26000000")
        configureRoundedClip(decor, cornerRadiusPx, smoothCorner)
        targetView.background = null
        decor.background = null
        decor.elevation = 6f * density
        window.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(fillColor)
                cornerRadius = cornerRadiusPx
                setStroke((0.75f * density).roundToInt().coerceAtLeast(1), strokeColor)
            }
        )
        decor.invalidateOutline()
        decor.invalidate()
        Log.i(TAG, "applySolidSurface: isDark=$isDark style=$surfaceStyle")
        return 0
    }

    internal fun shouldDeferPreAttachFallback(
        miGlassSupported: Boolean,
        passBlurAllowed: Boolean?,
        isAttached: Boolean
    ): Boolean = miGlassSupported && passBlurAllowed == true && !isAttached

    /**
     * Waits until the dialog's material target view is attached, laid out with non-zero bounds,
     * has committed its native glass/blur material once, and has had one animation frame to
     * latch its backdrop blur buffer before revealing the window.
     */
    fun runWhenMaterialReady(dialog: Dialog, onReady: () -> Unit) {
        val win = dialog.window ?: return
        val targetView = resolveGlassTargetView(win)
        // Weak dialog ref + clearable callback so listeners left on a never-attached view
        // cannot pin the Dialog / caller closure.
        val dialogRef = WeakReference(dialog)
        var pendingOnReady: (() -> Unit)? = onReady
        var fired = false
        var attachListener: View.OnAttachStateChangeListener? = null
        var layoutListener: View.OnLayoutChangeListener? = null
        val timeoutHandler = Handler(Looper.getMainLooper())
        var timeoutRunnable: Runnable? = null

        fun cleanup() {
            attachListener?.let { targetView.removeOnAttachStateChangeListener(it) }
            layoutListener?.let { targetView.removeOnLayoutChangeListener(it) }
            attachListener = null
            layoutListener = null
            timeoutRunnable?.let { timeoutHandler.removeCallbacks(it) }
            timeoutRunnable = null
        }

        fun scheduleReadyFrame() {
            if (fired) return
            fired = true
            cleanup()
            val ready = pendingOnReady
            pendingOnReady = null
            lifecycleMap[targetView]?.commitIfNeeded(targetView)
            targetView.invalidateOutline()
            targetView.invalidate()
            targetView.postOnAnimation {
                val d = dialogRef.get()
                if (d != null && d.isShowing && win.decorView.isAttachedToWindow) {
                    ready?.invoke()
                }
            }
        }

        // Safety net: dialog dismissed/collected before the view ever became ready (or still
        // never ready after a long grace period) -> drop listeners and the callback.
        var checks = 0
        val watchdog = object : Runnable {
            override fun run() {
                if (fired) return
                val d = dialogRef.get()
                checks++
                if (d == null || !d.isShowing || checks >= MATERIAL_READY_MAX_CHECKS) {
                    fired = true
                    pendingOnReady = null
                    cleanup()
                } else {
                    timeoutHandler.postDelayed(this, MATERIAL_READY_TIMEOUT_MS)
                }
            }
        }
        timeoutRunnable = watchdog
        timeoutHandler.postDelayed(watchdog, MATERIAL_READY_TIMEOUT_MS)

        if (targetView.isAttachedToWindow && targetView.width > 0 && targetView.height > 0) {
            scheduleReadyFrame()
            return
        }

        layoutListener = View.OnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            if (v.isAttachedToWindow && (right - left) > 0 && (bottom - top) > 0) {
                scheduleReadyFrame()
            }
        }
        attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (v.width > 0 && v.height > 0) {
                    scheduleReadyFrame()
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                cleanup()
            }
        }
        targetView.addOnLayoutChangeListener(layoutListener)
        targetView.addOnAttachStateChangeListener(attachListener)
    }

    private fun applyGlassToWindow(
        context: Context,
        window: Window,
        cornerRadiusPx: Float,
        isDark: Boolean,
        sfg: SfgSnapshot,
        surfaceStyle: GlassSurfaceStyle,
        smoothCorner: Boolean = true
    ): Int {
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        window.setFormat(PixelFormat.TRANSLUCENT)

        val decor = window.decorView
        val targetView = resolveGlassTargetView(window)
        configureRoundedClip(targetView, cornerRadiusPx, smoothCorner)

        val useHyperLightSfg = PortalPrefs.settings.value.useHyperLightSfg
        val sysMode = if (useHyperLightSfg) null else resolveSystemMaterialMode(context)
        val effectiveSfg = if (useHyperLightSfg) sfg else SfgSnapshot()

        if (sysMode == SystemMaterialMode.BLUR_DISABLED) {
            // Solid surface needs no lifecycle; drop any stale one so it cannot re-apply glass later.
            removeLifecycle(targetView)
            return applySolidSurface(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, smoothCorner)
        }

        val miGlassSupported = HyperLightSoftGlassClient.isSystemGlassSupported()
        val appCtx = context.applicationContext ?: context
        val windowRef = WeakReference(window)
        val decorRef = WeakReference(decor)
        val nativeRefreshCallback: (View) -> Unit = { attachedTarget ->
            val w = windowRef.get()
            val d = decorRef.get()
            if (w != null && d != null) {
                val latestUseSfg = PortalPrefs.settings.value.useHyperLightSfg
                val latestSysMode = if (latestUseSfg) null else resolveSystemMaterialMode(appCtx)
                val latestRawSfg = getSfgSnapshot(appCtx)
                val latestEffectiveSfg = if (latestUseSfg) latestRawSfg else SfgSnapshot()
                when {
                    latestSysMode == SystemMaterialMode.BLUR_DISABLED -> {
                        applySolidSurface(appCtx, w, d, attachedTarget, cornerRadiusPx, isDark, surfaceStyle, smoothCorner)
                    }
                    probeOrCheckPassBlurAllowed(attachedTarget) -> {
                        commitNativeMaterial(appCtx, w, d, attachedTarget, cornerRadiusPx, isDark, surfaceStyle, force = true, smoothCorner = smoothCorner)
                    }
                    latestUseSfg || latestSysMode == SystemMaterialMode.SOFT_GLASS -> {
                        applyWindowBlurFallback(appCtx, w, d, attachedTarget, cornerRadiusPx, isDark, latestEffectiveSfg, surfaceStyle, smoothCorner)
                    }
                    else -> {
                        applySystemFrostedBlur(appCtx, w, d, attachedTarget, cornerRadiusPx, isDark, surfaceStyle, smoothCorner)
                    }
                }
            }
        }
        if (miGlassSupported && passBlurAllowedInProcess == true && targetView.isAttachedToWindow && targetView.width > 0 && targetView.height > 0) {
            ensureLifecycleAttached(targetView, nativeRefreshCallback)
            return commitNativeMaterial(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, force = true, smoothCorner = smoothCorner)
        }

        // When native PassWindowBlur is already confirmed allowed in this process, avoid
        // installing Window blur before attach only to tear it down on frame 1 (which causes
        // a 1-2 frame dark unblurred flash during SurfaceFlinger pipeline handoff).
        val blurRadius = if (shouldDeferPreAttachFallback(miGlassSupported, passBlurAllowedInProcess, targetView.isAttachedToWindow)) {
            windowUsesNativeContentGlass[window] = true
            syncScaleTargetAfterModeSwitch(decor, targetView, usesContentGlass = true)
            if (decor !== targetView) {
                HyperLightSoftGlassClient.clearSystemGlass(decor)
                decor.clipToOutline = false
            }
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            decor.background = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { window.setBackgroundBlurRadius(0) }
            }
            targetView.background = null
            resetDecorElevation(decor)
            if (useHyperLightSfg || sysMode == SystemMaterialMode.SOFT_GLASS) {
                computeWindowBlurRadiusPx(effectiveSfg)
            } else {
                computeSystemFrostedBlurRadiusPx(surfaceStyle)
            }
        } else if (useHyperLightSfg || sysMode == SystemMaterialMode.SOFT_GLASS) {
            applyWindowBlurFallback(context, window, decor, targetView, cornerRadiusPx, isDark, effectiveSfg, surfaceStyle, smoothCorner)
        } else {
            applySystemFrostedBlur(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, smoothCorner)
        }

        if (miGlassSupported && !isPassBlurDisallowedNow()) {
            ensureLifecycleAttached(targetView, nativeRefreshCallback)
            if (targetView.isAttachedToWindow && targetView.width > 0 && targetView.height > 0) {
                if (probeOrCheckPassBlurAllowed(targetView)) {
                    return commitNativeMaterial(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, force = true, smoothCorner = smoothCorner)
                }
            }
        } else {
            ensureLifecycleAttached(targetView) { attachedTarget ->
                attachedTarget.invalidateOutline()
                attachedTarget.invalidate()
            }
        }
        return blurRadius
    }

    private fun commitNativeMaterial(
        context: Context,
        window: Window,
        decor: View,
        targetView: View,
        cornerRadiusPx: Float,
        isDark: Boolean,
        surfaceStyle: GlassSurfaceStyle,
        force: Boolean,
        smoothCorner: Boolean = true
    ): Int {
        if (PortalPrefs.settings.value.useHyperLightSfg) {
            commitNativeMiGlass(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, force, smoothCorner)
            val (_, bigPx) = computeScaledRadiiForSnapshot(getSfgSnapshot(context))
            return bigPx
        }
        return when (resolveSystemMaterialMode(context)) {
            SystemMaterialMode.BLUR_DISABLED -> {
                applySolidSurface(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, smoothCorner)
            }
            SystemMaterialMode.SOFT_GLASS -> {
                commitNativeMiGlass(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, force, smoothCorner)
                baseGlassBlurRadii.second
            }
            SystemMaterialMode.LIGHT_FROSTED -> {
                commitHyperOsAdvancedMaterial(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, smoothCorner)
            }
        }
    }

    /**
     * HyperOS 4 native Advanced Material (高级材质 / 弥散毛玻璃):
     * Uses View-level PassBlur (`setPassWindowBlurEnabled`) + `MiBackgroundBlur` (`setMiBackgroundBlurMode(1)`)
     * + dual-layer `MiBackgroundBlendColor`, explicitly disabling `MiGlass` (`setMiViewMaterialType(0)`).
     */
    private fun commitHyperOsAdvancedMaterial(
        context: Context,
        window: Window,
        decor: View,
        targetView: View,
        cornerRadiusPx: Float,
        isDark: Boolean,
        surfaceStyle: GlassSurfaceStyle,
        smoothCorner: Boolean = true
    ): Int {
        val density = context.resources.displayMetrics.density
        val isReadable = surfaceStyle == GlassSurfaceStyle.READABLE_PANEL
        val blurRadiusPx = if (isReadable) {
            (density * 52f).roundToInt().coerceIn(110, 200)
        } else {
            (density * 42f).roundToInt().coerceIn(84, 160)
        }

        resetDecorElevation(decor)
        // Clear any residual MiGlass state from both target and decor views
        HyperLightSoftGlassClient.clearSystemGlass(targetView)
        if (decor !== targetView) {
            HyperLightSoftGlassClient.clearSystemGlass(decor)
            decor.clipToOutline = false
        }
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        decor.background = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { window.setBackgroundBlurRadius(0) }
        }

        configureRoundedClip(targetView, cornerRadiusPx, smoothCorner)
        // Hairline specular rim only; body remains transparent so hardware MiBackgroundBlur + BlendColor shines cleanly
        targetView.background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = cornerRadiusPx
            setStroke(
                (0.75f * density).roundToInt().coerceAtLeast(1),
                Color.parseColor(if (isDark) "#2BFFFFFF" else "#59FFFFFF")
            )
        }
        targetView.setWillNotDraw(false)

        // Explicitly select HyperOS Advanced Material (MaterialType = 0, PassBlur + MiBackgroundBlur + BlendColor)
        windowUsesNativeContentGlass[window] = true
        syncScaleTargetAfterModeSwitch(decor, targetView, usesContentGlass = true)
        HyperLightSoftGlassClient.markExternalManaged(targetView)
        runCatching { methodSetMiViewMaterialType?.invoke(targetView, 0) }
        runCatching { methodSetPassWindowBlurEnabled?.invoke(targetView, true) }
        runCatching { methodSetMiViewBlurMode?.invoke(targetView, 1) }
        runCatching { methodSetMiBackgroundBlurMode?.invoke(targetView, 1) }
        runCatching { methodSetMiBackgroundBlurRadius?.invoke(targetView, blurRadiusPx) }
        runCatching { methodClearMiBackgroundBlendColor?.invoke(targetView) }

        val (blendColors, blendModes) = resolveHyperOsBlendLayers(isDark, isReadable)
        val addBlend = methodAddMiBackgroundBlendColor
        if (addBlend != null) {
            for (i in blendColors.indices) {
                if (i < blendModes.size) {
                    runCatching { addBlend.invoke(targetView, blendColors[i], blendModes[i]) }
                }
            }
        }
        applyMiBackgroundBlurRoundRectPath(targetView, cornerRadiusPx)
        targetView.invalidateOutline()
        targetView.invalidate()

        Log.i(TAG, "commitHyperOsAdvancedMaterial: blur=$blurRadiusPx isDark=$isDark readable=$isReadable blendCount=${blendColors.size}")
        return blurRadiusPx
    }

    internal fun resolveHyperOsBlendLayers(isDark: Boolean, isReadable: Boolean): Pair<IntArray, IntArray> {
        // Try reading system miuix.theme.token.BlurToken if present on device classpath
        val tokenPair = runCatching {
            val colorGroup = Class.forName(
                if (isDark) "miuix.theme.token.BlurToken\$BlendColor\$Dark"
                else "miuix.theme.token.BlurToken\$BlendColor\$Light"
            )
            val modeGroup = Class.forName(
                if (isDark) "miuix.theme.token.BlurToken\$BlendMode\$Dark"
                else "miuix.theme.token.BlurToken\$BlendMode\$Light"
            )
            val fieldName = if (isReadable) "HEAVY" else "DEFAULT"
            val colors = colorGroup.getField(fieldName).get(null) as? IntArray
            val modes = modeGroup.getField("DEFAULT").get(null) as? IntArray
            if (colors != null && modes != null && colors.isNotEmpty() && colors.size == modes.size) {
                colors to modes
            } else {
                null
            }
        }.getOrNull()
        if (tokenPair != null) return tokenPair

        // Verified HyperOS 4 Advanced Material dual-layer light-frosted blend colors & modes
        return if (isDark) {
            val colors = if (isReadable) {
                intArrayOf(0x4C8A8A8A, 0x961A1C22.toInt())
            } else {
                intArrayOf(0x388A8A8A, 0x581E2026.toInt())
            }
            colors to intArrayOf(19, 100)
        } else {
            val colors = if (isReadable) {
                intArrayOf(0x70FFFFFF, 0x8AF7F7F7.toInt())
            } else {
                intArrayOf(0x4DFFFFFF, 0x4DF7F7F7.toInt())
            }
            colors to intArrayOf(18, 100)
        }
    }

    private fun probeOrCheckPassBlurAllowed(target: View): Boolean {
        val now = SystemClock.elapsedRealtime()
        val cached = passBlurAllowedInProcess
        if (!shouldProbePassBlur(cached, passBlurFailedAtMs, now)) return cached == true
        if (!target.isAttachedToWindow) return false
        val allowed = runCatching {
            methodSetPassWindowBlurEnabled?.invoke(target, true)
            (methodGetPassWindowBlurEnabled?.invoke(target) as? Boolean) == true
        }.getOrDefault(false)
        if (!allowed) passBlurFailedAtMs = now
        passBlurAllowedInProcess = allowed
        Log.i(TAG, "probePassWindowBlurAllowed=$allowed")
        return allowed
    }

    private fun commitNativeMiGlass(
        context: Context,
        window: Window,
        decor: View,
        targetView: View,
        cornerRadiusPx: Float,
        isDark: Boolean,
        surfaceStyle: GlassSurfaceStyle,
        force: Boolean,
        smoothCorner: Boolean = true
    ) {
        val useHyperLightSfg = PortalPrefs.settings.value.useHyperLightSfg
        val sfg = getSfgSnapshot(context)
        val client = sfgClient
        var params42: FloatArray
        var smallPx: Int
        var bigPx: Int
        var bgBlurPx: Int

        if (useHyperLightSfg && client != null && sfg.connected && sfg.softGlassEnabled) {
            val (baseSmall, baseBig) = baseGlassBlurRadii
            params42 = client.tuneGlassParams(
                null,
                HyperLightSoftGlassClient.Scene.SIDEBAR,
                HyperLightSoftGlassClient.Tint.NONE,
                0f,
                !isDark,
                true
            )
            val blurPair = client.tuneGlassBlurRadius(baseSmall, baseBig)
            smallPx = blurPair[0]
            bigPx = blurPair[1]
            bgBlurPx = client.tuneBackgroundBlurRadius(DEFAULT_BG_BLUR_RADIUS)
        } else {
            // HyperOS 4 native default stock MiGlass material (no HyperLight SFG overrides)
            val stock = if (isDark) stockDarkGlassConfig else stockLightGlassConfig
            params42 = tuneStockSoftGlassParams(stock.params42, isDark)
            smallPx = stock.smallBlurPx
            bigPx = stock.bigBlurPx
            bgBlurPx = DEFAULT_BG_BLUR_RADIUS
        }

        if (surfaceStyle == GlassSurfaceStyle.READABLE_PANEL) {
            params42 = tuneReadablePanelGlassParams(params42, isDark)
            val (adjSmall, adjBig, adjBg) = tuneReadablePanelBlurRadii(smallPx, bigPx, bgBlurPx)
            smallPx = adjSmall
            bigPx = adjBig
            bgBlurPx = adjBg
        }

        resetDecorElevation(decor)
        // Keep DecorView fully transparent & unclipped so MiGlass renders strictly inside
        // targetView's rounded outline/path without leaking black corners on the root surface.
        windowUsesNativeContentGlass[window] = true
        syncScaleTargetAfterModeSwitch(decor, targetView, usesContentGlass = true)
        if (decor !== targetView) {
            HyperLightSoftGlassClient.clearSystemGlass(decor)
            decor.clipToOutline = false
        }
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        decor.background = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { window.setBackgroundBlurRadius(0) }
        }

        configureRoundedClip(targetView, cornerRadiusPx, smoothCorner)
        targetView.background = when {
            surfaceStyle == GlassSurfaceStyle.READABLE_PANEL -> GradientDrawable().apply {
                setColor(Color.parseColor(if (isDark) "#45141822" else "#4AF6F8FC"))
                cornerRadius = cornerRadiusPx
            }
            !useHyperLightSfg && !isDark -> GradientDrawable().apply {
                setColor(Color.parseColor("#16FFFFFF"))
                cornerRadius = cornerRadiusPx
            }
            else -> null
        }
        targetView.setWillNotDraw(false)
        runCatching { methodClearMiBackgroundBlendColor?.invoke(targetView) }
        applyMiBackgroundBlurRoundRectPath(targetView, cornerRadiusPx)
        if (force) {
            HyperLightSoftGlassClient.invalidateAppliedHash(targetView)
        }
        if (force || HyperLightSoftGlassClient.shouldApplyGlass(targetView, params42, smallPx, bigPx, bgBlurPx)) {
            HyperLightSoftGlassClient.applySystemGlass(targetView, params42, smallPx, bigPx, bgBlurPx)
            applyMiBackgroundBlurRoundRectPath(targetView, cornerRadiusPx)
            targetView.invalidateOutline()
            targetView.invalidate()
        }
    }

    private fun applyWindowBlurFallback(
        context: Context,
        window: Window,
        decor: View,
        targetView: View,
        cornerRadiusPx: Float,
        isDark: Boolean,
        sfg: SfgSnapshot,
        surfaceStyle: GlassSurfaceStyle,
        smoothCorner: Boolean = true
    ): Int {
        HyperLightSoftGlassClient.clearSystemGlass(targetView)
        if (decor !== targetView) {
            HyperLightSoftGlassClient.clearSystemGlass(decor)
        }
        resetDecorElevation(decor)
        windowUsesNativeContentGlass[window] = false
        syncScaleTargetAfterModeSwitch(decor, targetView, usesContentGlass = false)
        val params42 = buildMiGlassParams(sfg)
        val blurRadius = computeWindowBlurRadiusPx(sfg).let {
            if (surfaceStyle == GlassSurfaceStyle.READABLE_PANEL) it.coerceAtLeast(84) else it
        }

        configureRoundedClip(decor, cornerRadiusPx, smoothCorner)
        targetView.background = null
        decor.background = null
        window.setBackgroundDrawable(
            SoftGlassOpticalDrawable(
                cornerRadiusPx = cornerRadiusPx,
                isDark = isDark,
                params42 = params42,
                sfgActive = sfg.connected && sfg.softGlassEnabled,
                unifyEnabled = sfg.unifyEnabled,
                offsetSidePanel = sfg.offsetSidePanel,
                density = context.resources.displayMetrics.density,
                surfaceStyle = surfaceStyle
            )
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { window.setBackgroundBlurRadius(blurRadius) }
        }
        decor.invalidateOutline()
        decor.invalidate()
        if (BuildConfig.DEBUG) {
            Log.i(TAG, "applyWindowBlurFallback: blur=$blurRadius isDark=$isDark style=$surfaceStyle sfg=${sfg.softGlassEnabled} preset=${sfg.presetId}")
        }
        return blurRadius
    }

    internal fun tuneStockSoftGlassParams(baseParams: FloatArray, isDark: Boolean): FloatArray {
        val out = baseParams.copyOf(GLASS_PARAMS_SIZE)
        if (!isDark) {
            out[6] = out[6].coerceAtLeast(0.14f)
            out[7] = out[7].coerceAtMost(0.05f)
            out[11] = out[11].coerceAtLeast(0.94f)
            out[12] = out[12].coerceAtLeast(0.95f)
            out[13] = out[13].coerceAtLeast(0.98f)
            out[14] = out[14].coerceIn(0.10f, 0.24f)
            out[16] = out[16].coerceAtLeast(0.36f)
            out[34] = out[34].coerceAtLeast(0.28f)
        } else {
            out[34] = out[34].coerceAtMost(0.10f)
        }
        return out
    }

    private fun resolveStockGlassConfig(isDark: Boolean): StockGlassConfig {
        val candidateNames = if (isDark) {
            listOf(
                "Glass_Common_Medium_Regular_Dark",
                "Glass_Common_Medium_Bold_Dark",
                "Glass_Common_Small_Thin"
            )
        } else {
            listOf(
                "Glass_Common_Medium_Regular_Low_Light",
                "Glass_Common_Medium_Regular_High_Light",
                "Glass_Common_Medium_Bold_Light"
            )
        }
        val (fallbackSmall, fallbackBig) = baseGlassBlurRadii
        val resolved = runCatching {
            val tokenClass = Class.forName("miuix.theme.token.GlassToken")
            val toShaderParams = tokenClass.getMethod("toShaderParams")
            for (fieldName in candidateNames) {
                val tokenObj = runCatching { tokenClass.getField(fieldName).get(null) }.getOrNull()
                    ?: continue
                val shaderParams = (runCatching { toShaderParams.invoke(tokenObj) }.getOrNull() as? FloatArray)
                    ?.takeIf { it.size >= GLASS_PARAMS_SIZE }
                    ?.copyOf(GLASS_PARAMS_SIZE)
                    ?: continue
                val blurConfig = runCatching { tokenObj.javaClass.getField("blurRadius").get(tokenObj) }
                    .getOrNull()
                    ?: runCatching { tokenObj.javaClass.getMethod("getBlurRadius").invoke(tokenObj) }.getOrNull()
                val small = blurConfig?.let { readIntMember(it, "smallBlurRadius", "getSmallBlurRadius") }
                    ?.coerceAtLeast(1) ?: fallbackSmall
                val big = blurConfig?.let { readIntMember(it, "bigBlurRadius", "getBigBlurRadius") }
                    ?.coerceAtLeast(1) ?: fallbackBig
                return@runCatching StockGlassConfig(shaderParams, small, big)
            }
            null
        }.getOrNull()
        return resolved ?: StockGlassConfig(DEFAULT_UNIFIED_BASE_PARAMS.clone(), fallbackSmall, fallbackBig)
    }

    internal fun tuneReadablePanelGlassParams(baseParams: FloatArray, isDark: Boolean): FloatArray {
        val out = baseParams.copyOf(GLASS_PARAMS_SIZE)
        // Boost glass alpha/opacity slot (slot 14) so text panels are less transparent
        // while still following HyperLight SFG preset geometry and specular rim.
        out[14] = maxOf(out[14] * 2.4f, if (isDark) 0.34f else 0.30f).coerceAtMost(0.55f)
        // Strengthen tint mix (slot 16) and gently anchor tint RGB (slots 11..13) for legibility.
        out[16] = maxOf(out[16], if (isDark) 0.58f else 0.52f).coerceAtMost(0.75f)
        val targetR = if (isDark) 0.12f else 0.96f
        val targetG = if (isDark) 0.13f else 0.97f
        val targetB = if (isDark) 0.16f else 0.99f
        out[11] = out[11] + (targetR - out[11]) * 0.55f
        out[12] = out[12] + (targetG - out[12]) * 0.55f
        out[13] = out[13] + (targetB - out[13]) * 0.55f
        // Prevent bright sidebar brightness offset from washing out dark-mode text contrast.
        out[34] = if (isDark) {
            out[34].coerceAtMost(0.15f)
        } else {
            out[34].coerceAtLeast(0.25f)
        }
        return out
    }

    internal fun tuneReadablePanelBlurRadii(
        smallPx: Int,
        bigPx: Int,
        bgBlurPx: Int
    ): Triple<Int, Int, Int> {
        return Triple(
            smallPx.coerceAtLeast(24),
            bigPx.coerceAtLeast(280),
            bgBlurPx.coerceAtLeast(64)
        )
    }

    private fun computeScaledRadiiForSnapshot(sfg: SfgSnapshot): Pair<Int, Int> {
        val (baseSmall, baseBig) = baseGlassBlurRadii
        return computeScaledGlassRadii(
            baseSmall = baseSmall,
            baseBig = baseBig,
            glassBlurPercent = sfg.glassBlurPercent,
            sfgEnabled = sfg.connected && sfg.softGlassEnabled
        )
    }

    private fun ensureLifecycleAttached(decor: View, onAttachOrResize: (View) -> Unit) {
        val existing = lifecycleMap[decor]
        if (existing != null) {
            existing.onAttachOrResize = onAttachOrResize
            existing.resetCommitState()
            return
        }
        val lifecycle = GlassViewLifecycle(onAttachOrResize)
        lifecycleMap[decor] = lifecycle
        decor.addOnAttachStateChangeListener(lifecycle)
        decor.addOnLayoutChangeListener(lifecycle)
    }

    private fun trackWindow(
        window: Window,
        cornerRadiusPx: Float,
        isDark: Boolean,
        surfaceStyle: GlassSurfaceStyle,
        smoothCorner: Boolean = true
    ) {
        trackedWindows.removeAll { it.windowRef.get() == null || it.windowRef.get() === window }
        trackedWindows.add(TrackedWindow(WeakReference(window), cornerRadiusPx, isDark, surfaceStyle, smoothCorner))
    }

    private fun reapplyTrackedWindows(context: Context, sfg: SfgSnapshot) {
        val appCtx = context.applicationContext ?: context
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                reapplyTrackedWindows(appCtx, sfg)
            }
            return
        }
        val iterator = trackedWindows.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val win = entry.windowRef.get()
            if (win == null) {
                trackedWindows.remove(entry)
                continue
            }
            if (win.decorView.isAttachedToWindow) {
                runCatching {
                    applyGlassToWindow(appCtx, win, entry.cornerRadiusPx, entry.isDark, sfg, entry.surfaceStyle, entry.smoothCorner)
                }
            }
        }
    }

    internal fun applySlotParam(base: Float, slider: Float): Float =
        if (base == 0f) slider else base * (1f + slider / 10f)

    internal fun buildMiGlassParams(sfg: SfgSnapshot): FloatArray {
        val base = if (sfg.unifiedBaseParams.size >= GLASS_PARAMS_SIZE) {
            sfg.unifiedBaseParams
        } else {
            DEFAULT_UNIFIED_BASE_PARAMS
        }
        val out = base.copyOf(GLASS_PARAMS_SIZE)
        if (sfg.connected && sfg.softGlassEnabled) {
            if (sfg.materialActive) {
                val offsets = sfg.slotOffsets
                for (i in 0 until GLASS_PARAMS_SIZE) {
                    if (i < offsets.size && ((sfg.slotMask ushr i) and 1L) != 0L && !offsets[i].isNaN()) {
                        out[i] = applySlotParam(base[i], offsets[i])
                    }
                }
            }
            if (!sfg.sidebarBrightness.isNaN()) {
                out[34] = sfg.sidebarBrightness + (if (sfg.unifyEnabled) sfg.offsetSidePanel else 0f)
            }
        }
        return out
    }

    internal fun computeScaledGlassRadii(
        baseSmall: Int = DEFAULT_BASE_SMALL_BLUR,
        baseBig: Int = DEFAULT_BASE_BIG_BLUR,
        glassBlurPercent: Int,
        sfgEnabled: Boolean
    ): Pair<Int, Int> {
        val sBase = baseSmall.coerceAtLeast(1)
        val bBase = baseBig.coerceAtLeast(1)
        if (!sfgEnabled || glassBlurPercent == 100) return sBase to bBase
        fun scale(radius: Int): Int =
            if (glassBlurPercent <= 0) 0 else (radius * glassBlurPercent / 100f).roundToInt().coerceAtLeast(1)
        return scale(sBase) to scale(bBase)
    }

    internal fun computeBackgroundBlurRadiusPx(
        baseRadius: Int = DEFAULT_BG_BLUR_RADIUS,
        backgroundBlurPercent: Int,
        sfgEnabled: Boolean
    ): Int {
        if (!sfgEnabled || backgroundBlurPercent == 100) return baseRadius
        return (baseRadius * (backgroundBlurPercent.coerceAtLeast(0) / 100f)).toInt()
    }

    internal fun computeWindowBlurRadiusPx(sfg: SfgSnapshot): Int {
        if (!sfg.connected || !sfg.softGlassEnabled) return 96
        if (sfg.glassBlurPercent <= 0) return 0
        val glassPart = 48f + sfg.glassBlurPercent.coerceIn(1, 200) * 0.95f
        val bgFactor = 0.75f + 0.25f * (sfg.backgroundBlurPercent.coerceIn(0, 200) / 100f)
        return (glassPart * bgFactor).roundToInt().coerceIn(36, 165)
    }

    private fun resolveStockGlassBlurRadii(): Pair<Int, Int> {
        return runCatching {
            val tokenClass = Class.forName("miuix.theme.token.GlassToken")
            val tokenObj = tokenClass.getField("Glass_Common_Small_Thin").get(null)
                ?: return@runCatching DEFAULT_BASE_SMALL_BLUR to DEFAULT_BASE_BIG_BLUR
            val blurConfig = runCatching { tokenObj.javaClass.getField("blurRadius").get(tokenObj) }
                .getOrNull()
                ?: runCatching { tokenObj.javaClass.getMethod("getBlurRadius").invoke(tokenObj) }.getOrNull()
                ?: return@runCatching DEFAULT_BASE_SMALL_BLUR to DEFAULT_BASE_BIG_BLUR

            val small = readIntMember(blurConfig, "smallBlurRadius", "getSmallBlurRadius")
                ?: DEFAULT_BASE_SMALL_BLUR
            val big = readIntMember(blurConfig, "bigBlurRadius", "getBigBlurRadius")
                ?: DEFAULT_BASE_BIG_BLUR
            small.coerceAtLeast(1) to big.coerceAtLeast(1)
        }.getOrDefault(DEFAULT_BASE_SMALL_BLUR to DEFAULT_BASE_BIG_BLUR)
    }

    private fun readIntMember(target: Any, fieldName: String, getterName: String): Int? {
        runCatching {
            val f = target.javaClass.getField(fieldName)
            return (f.get(target) as? Number)?.toInt()
        }
        runCatching {
            val m = target.javaClass.getMethod(getterName)
            return (m.invoke(target) as? Number)?.toInt()
        }
        return null
    }

    private fun findClassMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        return runCatching {
            clazz.getMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrElse {
            var cur: Class<*>? = clazz
            while (cur != null) {
                val m = runCatching {
                    cur.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
                }.getOrNull()
                if (m != null) return m
                cur = cur.superclass
            }
            null
        }
    }
}
