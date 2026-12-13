package com.hyperhalo.core

import android.content.Context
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

    private data class TrackedWindow(
        val windowRef: WeakReference<Window>,
        val cornerRadiusPx: Float,
        val isDark: Boolean,
        val surfaceStyle: GlassSurfaceStyle
    )

    private class GlassViewLifecycle(
        private val onAttachOrResize: (View) -> Unit
    ) : View.OnAttachStateChangeListener, View.OnLayoutChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (v.width > 0 && v.height > 0) {
                onAttachOrResize(v)
            }
            v.post {
                if (v.isAttachedToWindow && v.width > 0 && v.height > 0) {
                    onAttachOrResize(v)
                }
            }
        }

        override fun onViewDetachedFromWindow(v: View) {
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
            if (v.isAttachedToWindow && w > 0 && h > 0 && (w != oldW || h != oldH)) {
                onAttachOrResize(v)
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
            bodyPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bodyPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    @Volatile
    private var sfgClient: HyperLightSoftGlassClient? = null

    @Volatile
    private var passBlurAllowedInProcess: Boolean? = null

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
    private val methodSetPassWindowBlurEnabled: Method? by lazy {
        findClassMethod(View::class.java, "setPassWindowBlurEnabled", Boolean::class.javaPrimitiveType!!)
    }
    private val methodGetPassWindowBlurEnabled: Method? by lazy {
        findClassMethod(View::class.java, "getPassWindowBlurEnabled")
    }
    private val baseGlassBlurRadii: Pair<Int, Int> by lazy {
        resolveStockGlassBlurRadii()
    }

    @Synchronized
    fun init(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (sfgClient != null) return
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
        surfaceStyle: GlassSurfaceStyle = GlassSurfaceStyle.DEFAULT
    ): Int {
        init(context)
        trackWindow(window, cornerRadiusPx, isDark, surfaceStyle)
        val sfg = getSfgSnapshot(context)
        return applyGlassToWindow(context, window, cornerRadiusPx, isDark, sfg, surfaceStyle)
    }

    private fun resolveGlassTargetView(window: Window): View {
        return window.findViewById<View>(android.R.id.content) ?: window.decorView
    }

    private fun configureRoundedClip(view: View, cornerRadiusPx: Float) {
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
        runCatching { methodViewSetSmoothCornerEnabled?.invoke(view, true) }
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

    private fun applyGlassToWindow(
        context: Context,
        window: Window,
        cornerRadiusPx: Float,
        isDark: Boolean,
        sfg: SfgSnapshot,
        surfaceStyle: GlassSurfaceStyle
    ): Int {
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        window.setFormat(PixelFormat.TRANSLUCENT)

        val decor = window.decorView
        val targetView = resolveGlassTargetView(window)
        configureRoundedClip(targetView, cornerRadiusPx)

        val miGlassSupported = HyperLightSoftGlassClient.isSystemGlassSupported()
        if (miGlassSupported && passBlurAllowedInProcess == true && targetView.isAttachedToWindow && targetView.width > 0 && targetView.height > 0) {
            commitNativeMiGlass(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, force = true)
            val (_, bigPx) = computeScaledRadiiForSnapshot(sfg)
            return bigPx
        }

        // Always apply clean SurfaceFlinger Window blur + SoftGlassOpticalDrawable immediately
        // so frame 0 before attach/probe never shows unstyled/black glass.
        val blurRadius = applyWindowBlurFallback(context, window, decor, targetView, cornerRadiusPx, isDark, sfg, surfaceStyle)

        if (miGlassSupported && passBlurAllowedInProcess != false) {
            ensureLifecycleAttached(targetView) { attachedTarget ->
                val latestSfg = getSfgSnapshot(context)
                if (probeOrCheckPassBlurAllowed(attachedTarget)) {
                    commitNativeMiGlass(context, window, decor, attachedTarget, cornerRadiusPx, isDark, surfaceStyle, force = true)
                } else {
                    applyWindowBlurFallback(context, window, decor, attachedTarget, cornerRadiusPx, isDark, latestSfg, surfaceStyle)
                }
            }
            if (targetView.isAttachedToWindow && targetView.width > 0 && targetView.height > 0) {
                if (probeOrCheckPassBlurAllowed(targetView)) {
                    commitNativeMiGlass(context, window, decor, targetView, cornerRadiusPx, isDark, surfaceStyle, force = true)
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

    private fun probeOrCheckPassBlurAllowed(target: View): Boolean {
        passBlurAllowedInProcess?.let { return it }
        if (!target.isAttachedToWindow) return false
        val allowed = runCatching {
            methodSetPassWindowBlurEnabled?.invoke(target, true)
            (methodGetPassWindowBlurEnabled?.invoke(target) as? Boolean) == true
        }.getOrDefault(false)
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
        force: Boolean
    ) {
        val sfg = getSfgSnapshot(context)
        val client = sfgClient
        var params42: FloatArray
        var smallPx: Int
        var bigPx: Int
        var bgBlurPx: Int

        if (client != null && sfg.connected && sfg.softGlassEnabled) {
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
            val (baseSmall, baseBig) = baseGlassBlurRadii
            params42 = DEFAULT_UNIFIED_BASE_PARAMS.clone()
            smallPx = baseSmall
            bigPx = baseBig
            bgBlurPx = DEFAULT_BG_BLUR_RADIUS
        }

        if (surfaceStyle == GlassSurfaceStyle.READABLE_PANEL) {
            params42 = tuneReadablePanelGlassParams(params42, isDark)
            val (adjSmall, adjBig, adjBg) = tuneReadablePanelBlurRadii(smallPx, bigPx, bgBlurPx)
            smallPx = adjSmall
            bigPx = adjBig
            bgBlurPx = adjBg
        }

        // Keep DecorView fully transparent & unclipped so MiGlass renders strictly inside
        // targetView's rounded outline/path without leaking black corners on the root surface.
        if (decor !== targetView) {
            HyperLightSoftGlassClient.clearSystemGlass(decor)
            decor.clipToOutline = false
        }
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        decor.background = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { window.setBackgroundBlurRadius(0) }
        }

        configureRoundedClip(targetView, cornerRadiusPx)
        targetView.background = if (surfaceStyle == GlassSurfaceStyle.READABLE_PANEL) {
            GradientDrawable().apply {
                setColor(Color.parseColor(if (isDark) "#5C141822" else "#6BF6F8FC"))
                cornerRadius = cornerRadiusPx
            }
        } else {
            null
        }
        targetView.setWillNotDraw(false)
        runCatching { methodClearMiBackgroundBlendColor?.invoke(targetView) }
        applyMiBackgroundBlurRoundRectPath(targetView, cornerRadiusPx)
        if (force) {
            HyperLightSoftGlassClient.invalidateAppliedHash(targetView)
        }
        if (force || HyperLightSoftGlassClient.shouldApplyGlass(targetView, params42)) {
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
        surfaceStyle: GlassSurfaceStyle
    ): Int {
        HyperLightSoftGlassClient.clearSystemGlass(targetView)
        if (decor !== targetView) {
            HyperLightSoftGlassClient.clearSystemGlass(decor)
        }
        val params42 = buildMiGlassParams(sfg)
        val blurRadius = computeWindowBlurRadiusPx(sfg).let {
            if (surfaceStyle == GlassSurfaceStyle.READABLE_PANEL) it.coerceAtLeast(84) else it
        }

        configureRoundedClip(decor, cornerRadiusPx)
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
        if (lifecycleMap.containsKey(decor)) return
        val lifecycle = GlassViewLifecycle(onAttachOrResize)
        lifecycleMap[decor] = lifecycle
        decor.addOnAttachStateChangeListener(lifecycle)
        decor.addOnLayoutChangeListener(lifecycle)
    }

    private fun trackWindow(
        window: Window,
        cornerRadiusPx: Float,
        isDark: Boolean,
        surfaceStyle: GlassSurfaceStyle
    ) {
        trackedWindows.removeAll { it.windowRef.get() == null || it.windowRef.get() === window }
        trackedWindows.add(TrackedWindow(WeakReference(window), cornerRadiusPx, isDark, surfaceStyle))
    }

    private fun reapplyTrackedWindows(context: Context, sfg: SfgSnapshot) {
        val iterator = trackedWindows.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val win = entry.windowRef.get()
            if (win == null) {
                trackedWindows.remove(entry)
                continue
            }
            if (win.decorView.isAttachedToWindow) {
                applyGlassToWindow(context, win, entry.cornerRadiusPx, entry.isDark, sfg, entry.surfaceStyle)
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
