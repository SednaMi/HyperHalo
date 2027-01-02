package com.hyperhalo.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Hardware-accelerated rounded-rect morph layer inspired by Xiaomi HyperOS Launcher's
 * icon-zoom transition (continuous rounded-rect clipping + isotropic CENTER_CROP mapping
 * + constant-width optical border), avoiding scaleX/scaleY aspect distortion and per-frame
 * layout passes.
 */
internal class CaptureMorphView(
    context: Context,
    private val isDark: Boolean,
    private var imageBitmap: Bitmap? = null,
    private var textSnapshot: Bitmap? = null,
    private val ownsImageBitmap: Boolean = false,
    private val ownsTextSnapshot: Boolean = false
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private val curRect = RectF()
    private val rimRect = RectF()
    private val contourRect = RectF()
    private val drawRect = RectF()
    private val clipPath = Path()
    private val shaderMatrix = Matrix()
    private val rimShaderMatrix = Matrix()
    private val sheenShaderMatrix = Matrix()

    private var curRadiusPx: Float = 0f
    private var surfaceAlpha: Float = 0f
    private var rimAlpha: Float = 0f
    private var contentAlpha: Float = 1f
    private var released: Boolean = false

    val isReleased: Boolean get() = released
    val currentWidth: Float get() = curRect.width()
    val currentHeight: Float get() = curRect.height()

    private var imageShader: BitmapShader? = imageBitmap?.takeIf { !it.isRecycled }?.let {
        BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }

    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        shader = imageShader
    }

    private val fillColor = Color.parseColor(if (isDark) "#ED222631" else "#F5F4F6FA")
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }

    // Subtle top-down glass catchlight sheen mapped into unit coordinates (zero per-frame allocs).
    private val sheenGradient = LinearGradient(
        0f, 0f, 0f, 1f,
        intArrayOf(
            if (isDark) 0x20FFFFFF else 0x52FFFFFF,
            0x00FFFFFF,
            if (isDark) 0x10000000 else 0x0B0F172A
        ),
        floatArrayOf(0f, 0.45f, 1f),
        Shader.TileMode.CLAMP
    )
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = sheenGradient
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // Directional optical specular rim matching HyperMaterialHelper.OpticalCardRimDrawable.
    private val rimGradient = LinearGradient(
        0f, 0f, 1f, 1f,
        intArrayOf(
            if (isDark) 0x8CFFFFFF.toInt() else 0xC8FFFFFF.toInt(),
            if (isDark) 0x34FFFFFF else 0x52FFFFFF,
            if (isDark) 0x5EFFFFFF else 0x8AFFFFFF.toInt()
        ),
        floatArrayOf(0f, 0.5f, 1f),
        Shader.TileMode.CLAMP
    )
    private val rimStrokePx = (1.0f * density).coerceAtLeast(1.5f)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = rimStrokePx
        shader = rimGradient
    }

    // Hairline outer contour keeps the morphing card crisp on pure-white and busy backdrops.
    private val contourColor = Color.parseColor(if (isDark) "#2B000000" else "#2A0F172A")
    private val contourStrokePx = (0.75f * density).coerceAtLeast(1f)
    private val contourInsetPx = contourStrokePx * 0.5f
    private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = contourStrokePx
        color = contourColor
    }

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
    }

    fun updateFrame(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        cornerRadiusPx: Float,
        surfaceAlpha: Float,
        rimAlpha: Float,
        contentAlpha: Float = 1f
    ) {
        if (released) return
        curRect.set(left, top, right, bottom)
        curRadiusPx = cornerRadiusPx
        this.surfaceAlpha = surfaceAlpha.coerceIn(0f, 1f)
        this.rimAlpha = rimAlpha.coerceIn(0f, 1f)
        this.contentAlpha = contentAlpha.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (released) return
        val w = curRect.width()
        val h = curRect.height()
        if (w <= 1f || h <= 1f || surfaceAlpha <= 0.002f) return
        val minSide = minOf(w, h)
        val r = curRadiusPx.coerceIn(0f, minSide * 0.5f)
        val bmp = imageBitmap
        if (bmp != null && !bmp.isRecycled && imageShader != null) {
            val bw = bmp.width.toFloat().coerceAtLeast(1f)
            val bh = bmp.height.toFloat().coerceAtLeast(1f)
            val scale = maxOf(w / bw, h / bh)
            val dx = curRect.left + (w - bw * scale) * 0.5f
            val dy = curRect.top + (h - bh * scale) * 0.5f
            shaderMatrix.setScale(scale, scale)
            shaderMatrix.postTranslate(dx, dy)
            imageShader?.setLocalMatrix(shaderMatrix)
            imagePaint.alpha = (surfaceAlpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRoundRect(curRect, r, r, imagePaint)
        } else {
            val baseFillA = Color.alpha(fillColor)
            fillPaint.alpha = (baseFillA * surfaceAlpha).roundToInt().coerceIn(0, 255)
            canvas.drawRoundRect(curRect, r, r, fillPaint)

            sheenShaderMatrix.setScale(w, h)
            sheenShaderMatrix.postTranslate(curRect.left, curRect.top)
            sheenGradient.setLocalMatrix(sheenShaderMatrix)
            sheenPaint.alpha = (surfaceAlpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRoundRect(curRect, r, r, sheenPaint)

            val snap = textSnapshot
            if (snap != null && !snap.isRecycled && contentAlpha > 0.005f) {
                val sw = snap.width.toFloat().coerceAtLeast(1f)
                val sh = snap.height.toFloat().coerceAtLeast(1f)
                val fitScale = minOf(w / sw, h / sh).coerceIn(0.65f, 1.12f)
                val drawW = sw * fitScale
                val drawH = sh * fitScale
                val cx = curRect.centerX()
                val cy = curRect.centerY()
                drawRect.set(
                    cx - drawW * 0.5f,
                    cy - drawH * 0.5f,
                    cx + drawW * 0.5f,
                    cy + drawH * 0.5f
                )
                clipPath.reset()
                clipPath.addRoundRect(curRect, r, r, Path.Direction.CW)
                val saveCount = canvas.save()
                canvas.clipPath(clipPath)
                textPaint.alpha = (surfaceAlpha * contentAlpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawBitmap(snap, null, drawRect, textPaint)
                canvas.restoreToCount(saveCount)
            }
        }

        if (rimAlpha > 0.005f && minSide > rimStrokePx * 2.5f) {
            val effectiveRimAlpha = (rimAlpha * surfaceAlpha).coerceIn(0f, 1f)
            val rimScale = (minSide / (24f * density)).coerceIn(0.55f, 1f)
            val activeRimStroke = rimStrokePx * rimScale
            val activeRimInset = activeRimStroke * 0.5f
            rimPaint.strokeWidth = activeRimStroke
            rimRect.set(
                curRect.left + activeRimInset,
                curRect.top + activeRimInset,
                curRect.right - activeRimInset,
                curRect.bottom - activeRimInset
            )
            val rimW = rimRect.width().coerceAtLeast(1f)
            val rimH = rimRect.height().coerceAtLeast(1f)
            rimShaderMatrix.setScale(rimW, rimH)
            rimShaderMatrix.postTranslate(rimRect.left, rimRect.top)
            rimGradient.setLocalMatrix(rimShaderMatrix)
            val rimR = (r - activeRimInset).coerceIn(0f, minOf(rimW, rimH) * 0.5f)
            rimPaint.alpha = (255f * effectiveRimAlpha).roundToInt().coerceIn(0, 255)
            canvas.drawRoundRect(rimRect, rimR, rimR, rimPaint)

            contourRect.set(
                curRect.left + contourInsetPx,
                curRect.top + contourInsetPx,
                curRect.right - contourInsetPx,
                curRect.bottom - contourInsetPx
            )
            val contourR = (r - contourInsetPx).coerceIn(0f, minOf(contourRect.width(), contourRect.height()) * 0.5f)
            contourPaint.alpha = (Color.alpha(contourColor) * effectiveRimAlpha).roundToInt().coerceIn(0, 255)
            canvas.drawRoundRect(contourRect, contourR, contourR, contourPaint)
        }
    }

    fun release() {
        if (released) return
        released = true
        imagePaint.shader = null
        imageShader = null
        val oldImg = imageBitmap
        imageBitmap = null
        if (ownsImageBitmap && oldImg != null && !oldImg.isRecycled) {
            runCatching { oldImg.recycle() }
        }
        val oldSnap = textSnapshot
        textSnapshot = null
        if (ownsTextSnapshot && oldSnap != null && !oldSnap.isRecycled) {
            runCatching { oldSnap.recycle() }
        }
    }

    companion object {
        fun renderTextPreviewBitmap(
            context: Context,
            text: String,
            widthPx: Int,
            heightPx: Int,
            isDark: Boolean
        ): Bitmap? {
            val clean = text.trim()
            if (clean.isEmpty() || widthPx < 8 || heightPx < 8) return null
            val density = context.resources.displayMetrics.density
            val safeW = widthPx.coerceIn(8, 1024)
            val safeH = heightPx.coerceIn(8, 1024)
            return runCatching {
                val tv = TextView(context).apply {
                    this.text = clean.take(64)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    gravity = Gravity.CENTER
                    setTextColor(
                        if (isDark) OverlayDesignTokens.DARK_PRIMARY_INK
                        else OverlayDesignTokens.LIGHT_PRIMARY_INK
                    )
                    val padH = (12f * density).roundToInt()
                    val padV = (8f * density).roundToInt()
                    setPadding(padH, padV, padH, padV)
                }
                val wSpec = MeasureSpec.makeMeasureSpec(safeW, MeasureSpec.EXACTLY)
                val hSpec = MeasureSpec.makeMeasureSpec(safeH, MeasureSpec.EXACTLY)
                tv.measure(wSpec, hSpec)
                tv.layout(0, 0, safeW, safeH)
                val bmp = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                tv.draw(canvas)
                bmp
            }.getOrNull()
        }
    }
}
