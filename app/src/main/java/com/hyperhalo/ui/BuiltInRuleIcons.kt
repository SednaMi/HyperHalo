package com.hyperhalo.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.hyperhalo.core.RouteRule
import com.hyperhalo.core.UrlExtractor
import kotlin.math.abs

object BuiltInRuleIcons {

    private val fallbackPalettes = listOf(
        0xFF3B82F6.toInt() to 0xFF1D4ED8.toInt(),
        0xFF10B981.toInt() to 0xFF059669.toInt(),
        0xFFF59E0B.toInt() to 0xFFD97706.toInt(),
        0xFF8B5CF6.toInt() to 0xFF6D28D9.toInt(),
        0xFFEC4899.toInt() to 0xFFBE185D.toInt(),
        0xFF06B6D4.toInt() to 0xFF0284C7.toInt()
    )

    @Volatile
    private var cachedBrowserPkg: String? = null
    @Volatile
    private var cachedBrowserPkgAtMs: Long = 0L

    private val iconImageCache = LruCache<String, ImageBitmap>(128)

    fun getCachedImageBitmap(key: String, sizePx: Int): ImageBitmap? =
        iconImageCache.get("$key@$sizePx")

    fun putCachedImageBitmap(key: String, sizePx: Int, bitmap: ImageBitmap) {
        iconImageCache.put("$key@$sizePx", bitmap)
    }

    fun getOrLoadImageBitmap(context: Context, rule: RouteRule, sizePx: Int): Pair<String, ImageBitmap> {
        val k = cacheKey(context, rule)
        val cached = iconImageCache.get("$k@$sizePx")
        if (cached != null) return k to cached
        val loaded = loadRoundedIcon(context, rule, sizePx).asImageBitmap()
        iconImageCache.put("$k@$sizePx", loaded)
        return k to loaded
    }

    fun fastCacheKey(rule: RouteRule): String {
        if (rule.id == "browser") {
            return "browser:${cachedBrowserPkg.orEmpty()}"
        }
        return "${rule.id}:${rule.packageName}"
    }

    private fun getDefaultBrowserPackageCached(context: Context): String {
        val now = android.os.SystemClock.uptimeMillis()
        val prev = cachedBrowserPkg
        if (prev != null && now - cachedBrowserPkgAtMs < 30_000L) {
            return prev
        }
        val resolved = UrlExtractor.resolveDefaultBrowserPackage(context).orEmpty()
        cachedBrowserPkg = resolved
        cachedBrowserPkgAtMs = now
        return resolved
    }

    fun cacheKey(context: Context, rule: RouteRule): String {
        if (rule.id == "browser") {
            return "browser:${getDefaultBrowserPackageCached(context)}"
        }
        return "${rule.id}:${rule.packageName}"
    }

    fun loadRoundedIcon(context: Context, rule: RouteRule, sizePx: Int): Bitmap {
        val safeSize = sizePx.coerceAtLeast(1)
        val cornerPx = safeSize * (11f / 46f)

        return when (rule.id) {
            "bigbang" -> drawBigBangIcon(safeSize, cornerPx)
            "copy" -> drawCopyIcon(safeSize, cornerPx)
            "dial" -> {
                val dialDrawable = runCatching {
                    val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:10086"))
                    context.packageManager.resolveActivity(intent, 0)?.loadIcon(context.packageManager)
                }.getOrNull()
                if (dialDrawable != null) {
                    renderDrawableAsSquircle(dialDrawable, safeSize, cornerPx)
                } else {
                    drawDialFallbackIcon(safeSize, cornerPx)
                }
            }
            "save_contact" -> drawSaveContactIcon(safeSize, cornerPx)
            "browser" -> {
                val browserPkg = getDefaultBrowserPackageCached(context)
                val drawable = browserPkg.takeIf { it.isNotBlank() }?.let { loadAppIconDrawable(context, it) }
                if (drawable != null) {
                    renderDrawableAsSquircle(drawable, safeSize, cornerPx)
                } else {
                    drawBrowserFallbackIcon(safeSize, cornerPx)
                }
            }
            "gallery" -> {
                val pkg = rule.packageName.ifBlank { "com.miui.gallery" }
                val drawable = loadAppIconDrawable(context, pkg)
                    ?: if (pkg != "com.miui.gallery") loadAppIconDrawable(context, "com.miui.gallery") else null
                if (drawable != null) {
                    renderDrawableAsSquircle(drawable, safeSize, cornerPx)
                } else {
                    drawGalleryFallbackIcon(safeSize, cornerPx)
                }
            }
            "calendar" -> {
                val drawable = listOf(
                    rule.packageName,
                    "com.android.calendar",
                    "com.google.android.calendar"
                ).filter { it.isNotBlank() }
                    .distinct()
                    .firstNotNullOfOrNull { loadAppIconDrawable(context, it) }
                if (drawable != null) {
                    renderDrawableAsSquircle(drawable, safeSize, cornerPx)
                } else {
                    drawLetterFallbackIcon(rule, safeSize, cornerPx)
                }
            }
            else -> {
                val drawable = rule.packageName.takeIf { it.isNotBlank() }?.let { loadAppIconDrawable(context, it) }
                if (drawable != null) {
                    renderDrawableAsSquircle(drawable, safeSize, cornerPx)
                } else {
                    drawLetterFallbackIcon(rule, safeSize, cornerPx)
                }
            }
        }
    }

    /**
     * Pure white monochrome vector mask for tinting pinned utility slots cleanly with
     * [android.graphics.PorterDuffColorFilter] (zero outline halo).
     */
    fun loadPinnedUtilityMask(ruleId: String, sizePx: Int): Bitmap =
        drawPinnedUtilityGlyph(ruleId, sizePx, Color.WHITE)

    /**
     * Minimalist monochrome vector glyphs on transparent background for the fixed bottom
     * capsule zone ("bigbang" magic wand + stars, "copy" overlapping rounded-square outlines).
     */
    fun loadPinnedUtilityIcon(ruleId: String, sizePx: Int, isDark: Boolean): Bitmap =
        drawPinnedUtilityGlyph(
            ruleId = ruleId,
            sizePx = sizePx,
            tint = if (isDark) 0xFAFFFFFF.toInt() else 0xEB141820.toInt()
        )

    /**
     * Pure-white stacked-card Transfer Station icon with a soft translucent shadow
     * so it remains permanently crisp and readable over both bright and dark wallpapers.
     */
    fun loadTriggerStashIcon(sizePx: Int): Bitmap {
        val safeSize = sizePx.coerceAtLeast(1)
        val whiteGlyph = drawPinnedUtilityGlyph("stash", safeSize, Color.WHITE)
        val output = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val shadowOffsetY = (safeSize * 0.025f).coerceAtLeast(1f)
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = android.graphics.PorterDuffColorFilter(0x42000000, PorterDuff.Mode.SRC_IN)
        }
        canvas.drawBitmap(whiteGlyph, 0f, shadowOffsetY, shadowPaint)
        canvas.drawBitmap(whiteGlyph, 0f, 0f, null)
        whiteGlyph.recycle()
        return output
    }

    private fun tintWithAlpha(color: Int, factor: Float): Int {
        val baseAlpha = Color.alpha(color)
        val nextAlpha = (baseAlpha * factor).toInt().coerceIn(0, 255)
        return Color.argb(nextAlpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun drawPinnedUtilityGlyph(ruleId: String, sizePx: Int, tint: Int): Bitmap {
        val safeSize = sizePx.coerceAtLeast(1)
        if (ruleId != "bigbang" && ruleId != "copy" && ruleId != "stash") {
            return drawLetterFallbackIcon(
                RouteRule(
                    id = ruleId,
                    name = ruleId,
                    packageName = "",
                    category = com.hyperhalo.core.IntentCategory.SEARCH,
                    schemeTemplate = ""
                ),
                safeSize,
                safeSize * (11f / 46f)
            )
        }
        val bitmap = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = safeSize.toFloat()

        when (ruleId) {
            "bigbang" -> {
                val baseStrokeW = (s * 0.065f).coerceAtLeast(1.8f)
                val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = tint
                    style = Paint.Style.FILL
                }
                val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = tint
                    style = Paint.Style.STROKE
                    strokeWidth = baseStrokeW
                    strokeCap = Paint.Cap.ROUND
                }
                fun drawSparkle(cx: Float, cy: Float, outer: Float, inner: Float, paint: Paint) {
                    val p = Path().apply {
                        moveTo(cx, cy - outer)
                        lineTo(cx + inner, cy - inner)
                        lineTo(cx + outer, cy)
                        lineTo(cx + inner, cy + inner)
                        lineTo(cx, cy + outer)
                        lineTo(cx - inner, cy + inner)
                        lineTo(cx - outer, cy)
                        lineTo(cx - inner, cy - inner)
                        close()
                    }
                    canvas.drawPath(p, paint)
                }

                // Crisp foreground wand + 3 sparkles (no contrast keyline halo)
                canvas.drawLine(s * 0.23f, s * 0.77f, s * 0.62f, s * 0.38f, strokePaint)
                val tipPaint = Paint(strokePaint).apply {
                    strokeWidth = (s * 0.075f).coerceAtLeast(2.0f)
                }
                canvas.drawLine(s * 0.56f, s * 0.44f, s * 0.64f, s * 0.36f, tipPaint)
                drawSparkle(s * 0.73f, s * 0.27f, s * 0.095f, s * 0.028f, fillPaint)
                drawSparkle(s * 0.49f, s * 0.25f, s * 0.065f, s * 0.020f, fillPaint)
                drawSparkle(s * 0.75f, s * 0.50f, s * 0.060f, s * 0.018f, fillPaint)
            }

            "copy" -> {
                val strokeW = (s * 0.065f).coerceAtLeast(1.6f)
                val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = tint
                    style = Paint.Style.STROKE
                    strokeWidth = strokeW
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val corner = s * 0.085f
                val frontRect = RectF(s * 0.34f, s * 0.34f, s * 0.75f, s * 0.75f)
                val backRect = RectF(s * 0.24f, s * 0.24f, s * 0.65f, s * 0.65f)

                // Draw back frame clipped outside front frame so lines stay crisp without overlap clutter
                canvas.save()
                val clipOut = Path().apply {
                    addRoundRect(
                        RectF(
                            frontRect.left - strokeW * 0.6f,
                            frontRect.top - strokeW * 0.6f,
                            frontRect.right + strokeW * 0.6f,
                            frontRect.bottom + strokeW * 0.6f
                        ),
                        corner,
                        corner,
                        Path.Direction.CW
                    )
                }
                canvas.clipOutPath(clipOut)
                canvas.drawRoundRect(backRect, corner, corner, strokePaint)
                canvas.restore()

                canvas.drawRoundRect(frontRect, corner, corner, strokePaint)
            }

            "stash" -> {
                val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                }
                // 3rd (top) peek card
                fillPaint.color = tintWithAlpha(tint, 0.42f)
                canvas.drawRoundRect(
                    RectF(s * 0.31f, s * 0.16f, s * 0.69f, s * 0.25f),
                    s * 0.045f,
                    s * 0.045f,
                    fillPaint
                )
                // 2nd (middle) peek card
                fillPaint.color = tintWithAlpha(tint, 0.72f)
                canvas.drawRoundRect(
                    RectF(s * 0.22f, s * 0.28f, s * 0.78f, s * 0.38f),
                    s * 0.065f,
                    s * 0.065f,
                    fillPaint
                )
                // 1st (front) main card with punched photo + text-line cutouts
                val save = canvas.saveLayer(0f, 0f, s, s, null)
                fillPaint.color = tint
                canvas.drawRoundRect(
                    RectF(s * 0.13f, s * 0.41f, s * 0.87f, s * 0.85f),
                    s * 0.13f,
                    s * 0.13f,
                    fillPaint
                )
                val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                }
                // Mini photo square on left
                canvas.drawRoundRect(
                    RectF(s * 0.22f, s * 0.51f, s * 0.43f, s * 0.74f),
                    s * 0.055f,
                    s * 0.055f,
                    clearPaint
                )
                // Upper text line pill on right
                canvas.drawRoundRect(
                    RectF(s * 0.49f, s * 0.54f, s * 0.77f, s * 0.605f),
                    s * 0.032f,
                    s * 0.032f,
                    clearPaint
                )
                // Lower shorter text line pill on right
                canvas.drawRoundRect(
                    RectF(s * 0.49f, s * 0.655f, s * 0.69f, s * 0.715f),
                    s * 0.030f,
                    s * 0.030f,
                    clearPaint
                )
                canvas.restoreToCount(save)
            }

            else -> {
                return drawLetterFallbackIcon(
                    RouteRule(
                        id = ruleId,
                        name = ruleId,
                        packageName = "",
                        category = com.hyperhalo.core.IntentCategory.SEARCH,
                        schemeTemplate = ""
                    ),
                    safeSize,
                    safeSize * (11f / 46f)
                )
            }
        }
        return bitmap
    }

    private fun loadAppIconDrawable(context: Context, packageName: String): Drawable? {
        return runCatching {
            context.packageManager.getApplicationIcon(packageName)
        }.getOrNull()?.let { d -> d.constantState?.newDrawable()?.mutate() ?: d.mutate() }
    }

    private fun renderDrawableAsSquircle(drawable: Drawable, sizePx: Int, cornerPx: Float): Bitmap {
        val source = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val srcCanvas = Canvas(source)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(srcCanvas)

        val output = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val outCanvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        outCanvas.drawRoundRect(
            RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()),
            cornerPx,
            cornerPx,
            paint
        )
        source.recycle()
        return output
    }

    private fun createGradientSquircleBitmap(
        sizePx: Int,
        cornerPx: Float,
        startColor: Int,
        endColor: Int
    ): Pair<Bitmap, Canvas> {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = sizePx.toFloat()
        val rect = RectF(0f, 0f, s, s)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, s, s, startColor, endColor, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(rect, cornerPx, cornerPx, bgPaint)
        return bitmap to canvas
    }

    /**
     * "bigbang": gradient #FF4F46E5 -> #FF06B6D4 squircle with crisp white exploded capsule/spark icon.
     */
    private fun drawBigBangIcon(sizePx: Int, cornerPx: Float): Bitmap {
        val (bitmap, canvas) = createGradientSquircleBitmap(
            sizePx = sizePx,
            cornerPx = cornerPx,
            startColor = 0xFF4F46E5.toInt(),
            endColor = 0xFF06B6D4.toInt()
        )
        val s = sizePx.toFloat()
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = (s * 0.062f).coerceAtLeast(1.5f)
            strokeCap = Paint.Cap.ROUND
        }

        // Upper-left and lower-right exploded word capsules
        val capsuleRadius = s * 0.085f
        canvas.save()
        canvas.rotate(-28f, s * 0.34f, s * 0.38f)
        canvas.drawRoundRect(
            RectF(s * 0.19f, s * 0.30f, s * 0.49f, s * 0.46f),
            capsuleRadius,
            capsuleRadius,
            fillPaint
        )
        canvas.restore()

        canvas.save()
        canvas.rotate(-28f, s * 0.66f, s * 0.62f)
        canvas.drawRoundRect(
            RectF(s * 0.51f, s * 0.54f, s * 0.81f, s * 0.70f),
            capsuleRadius,
            capsuleRadius,
            fillPaint
        )
        canvas.restore()

        // Crisp center 4-point spark
        val cx = s * 0.50f
        val cy = s * 0.50f
        val outer = s * 0.145f
        val inner = s * 0.042f
        val sparkPath = Path().apply {
            moveTo(cx, cy - outer)
            lineTo(cx + inner, cy - inner)
            lineTo(cx + outer, cy)
            lineTo(cx + inner, cy + inner)
            lineTo(cx, cy + outer)
            lineTo(cx - inner, cy + inner)
            lineTo(cx - outer, cy)
            lineTo(cx - inner, cy - inner)
            close()
        }
        canvas.drawPath(sparkPath, fillPaint)

        // Two diagonal burst rays in the open corners
        canvas.drawLine(s * 0.63f, s * 0.31f, s * 0.74f, s * 0.22f, strokePaint)
        canvas.drawLine(s * 0.26f, s * 0.78f, s * 0.37f, s * 0.69f, strokePaint)

        return bitmap
    }

    /**
     * "copy": gradient #FF0284C7 -> #FF2563EB squircle with two overlapping white rounded sheet rectangles.
     */
    private fun drawCopyIcon(sizePx: Int, cornerPx: Float): Bitmap {
        val (bitmap, canvas) = createGradientSquircleBitmap(
            sizePx = sizePx,
            cornerPx = cornerPx,
            startColor = 0xFF0284C7.toInt(),
            endColor = 0xFF2563EB.toInt()
        )
        val s = sizePx.toFloat()
        val sheetCorner = s * 0.09f
        val strokeWidth = (s * 0.058f).coerceAtLeast(1.5f)

        // Back sheet (upper-left, subtle translucent white fill + crisp white border)
        val backRect = RectF(s * 0.24f, s * 0.22f, s * 0.62f, s * 0.66f)
        val backFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x4DFFFFFF
            style = Paint.Style.FILL
        }
        val backStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6FFFFFF.toInt()
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
        }
        canvas.drawRoundRect(backRect, sheetCorner, sheetCorner, backFill)
        canvas.drawRoundRect(backRect, sheetCorner, sheetCorner, backStroke)

        // Front sheet (lower-right, solid crisp white)
        val frontRect = RectF(s * 0.38f, s * 0.34f, s * 0.76f, s * 0.78f)
        val frontFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(frontRect, sheetCorner, sheetCorner, frontFill)

        return bitmap
    }

    /**
     * Fallback "browser": #FF2563EB -> #FF38BDF8 squircle with white globe meridians.
     */
    private fun drawBrowserFallbackIcon(sizePx: Int, cornerPx: Float): Bitmap {
        val (bitmap, canvas) = createGradientSquircleBitmap(
            sizePx = sizePx,
            cornerPx = cornerPx,
            startColor = 0xFF2563EB.toInt(),
            endColor = 0xFF38BDF8.toInt()
        )
        val s = sizePx.toFloat()
        val cx = s * 0.5f
        val cy = s * 0.5f
        val r = s * 0.30f

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = (s * 0.056f).coerceAtLeast(1.5f)
        }

        // Outer globe circle
        canvas.drawCircle(cx, cy, r, strokePaint)
        // Central meridian oval
        canvas.drawOval(RectF(cx - r * 0.48f, cy - r, cx + r * 0.48f, cy + r), strokePaint)
        // Equator line
        canvas.drawLine(cx - r, cy, cx + r, cy, strokePaint)
        // Upper & lower latitude lines clipped inside the globe circle
        val clipPath = Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(clipPath)
        val latOffset = r * 0.52f
        canvas.drawLine(cx - r, cy - latOffset, cx + r, cy - latOffset, strokePaint)
        canvas.drawLine(cx - r, cy + latOffset, cx + r, cy + latOffset, strokePaint)
        canvas.restore()

        return bitmap
    }

    /**
     * Fallback "gallery": warm coral/orange gradient squircle with white mountain + sun photo glyph.
     */
    private fun drawGalleryFallbackIcon(sizePx: Int, cornerPx: Float): Bitmap {
        val (bitmap, canvas) = createGradientSquircleBitmap(
            sizePx = sizePx,
            cornerPx = cornerPx,
            startColor = 0xFFFF6B4A.toInt(),
            endColor = 0xFFFF9F1C.toInt()
        )
        val s = sizePx.toFloat()
        val frameRect = RectF(s * 0.21f, s * 0.24f, s * 0.79f, s * 0.76f)
        val frameCorner = s * 0.095f

        val frameStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = (s * 0.055f).coerceAtLeast(1.5f)
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        val frameClip = Path().apply {
            addRoundRect(frameRect, frameCorner, frameCorner, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(frameClip)

        // Sun circle
        canvas.drawCircle(s * 0.63f, s * 0.39f, s * 0.072f, fillPaint)

        // Back mountain peak (slightly translucent)
        val backMountainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            style = Paint.Style.FILL
        }
        val backMountain = Path().apply {
            moveTo(s * 0.44f, s * 0.76f)
            lineTo(s * 0.64f, s * 0.51f)
            lineTo(s * 0.82f, s * 0.76f)
            close()
        }
        canvas.drawPath(backMountain, backMountainPaint)

        // Front mountain peak
        val frontMountain = Path().apply {
            moveTo(s * 0.18f, s * 0.76f)
            lineTo(s * 0.42f, s * 0.46f)
            lineTo(s * 0.66f, s * 0.76f)
            close()
        }
        canvas.drawPath(frontMountain, fillPaint)

        canvas.restore()
        canvas.drawRoundRect(frameRect, frameCorner, frameCorner, frameStroke)

        return bitmap
    }

    /**
     * Fallback "dial": green gradient squircle with crisp white phone handset icon.
     */
    private fun drawDialFallbackIcon(sizePx: Int, cornerPx: Float): Bitmap {
        val (bitmap, canvas) = createGradientSquircleBitmap(
            sizePx = sizePx,
            cornerPx = cornerPx,
            startColor = 0xFF22C55E.toInt(),
            endColor = 0xFF16A34A.toInt()
        )
        val s = sizePx.toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val handset = Path().apply {
            moveTo(s * 0.30f, s * 0.25f)
            lineTo(s * 0.42f, s * 0.25f)
            lineTo(s * 0.47f, s * 0.39f)
            lineTo(s * 0.39f, s * 0.46f)
            quadTo(s * 0.44f, s * 0.56f, s * 0.54f, s * 0.61f)
            lineTo(s * 0.61f, s * 0.53f)
            lineTo(s * 0.75f, s * 0.58f)
            lineTo(s * 0.75f, s * 0.70f)
            quadTo(s * 0.75f, s * 0.76f, s * 0.68f, s * 0.76f)
            quadTo(s * 0.24f, s * 0.72f, s * 0.24f, s * 0.32f)
            quadTo(s * 0.24f, s * 0.25f, s * 0.30f, s * 0.25f)
            close()
        }
        canvas.drawPath(handset, paint)
        return bitmap
    }

    /**
     * "save_contact": warm amber/orange gradient squircle with crisp white person-plus glyph
     * so it stays visually distinct from the green phone dialer icon.
     */
    private fun drawSaveContactIcon(sizePx: Int, cornerPx: Float): Bitmap {
        val (bitmap, canvas) = createGradientSquircleBitmap(
            sizePx = sizePx,
            cornerPx = cornerPx,
            startColor = 0xFFF59E0B.toInt(),
            endColor = 0xFFEA580C.toInt()
        )
        val s = sizePx.toFloat()
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = (s * 0.068f).coerceAtLeast(1.8f)
            strokeCap = Paint.Cap.ROUND
        }
        // Person head + shoulders shifted slightly left to leave room for the '+' sign
        canvas.drawCircle(s * 0.42f, s * 0.36f, s * 0.125f, fillPaint)
        val bodyPath = Path().apply {
            moveTo(s * 0.20f, s * 0.73f)
            quadTo(s * 0.20f, s * 0.54f, s * 0.42f, s * 0.54f)
            quadTo(s * 0.64f, s * 0.54f, s * 0.64f, s * 0.73f)
            close()
        }
        canvas.drawPath(bodyPath, fillPaint)
        // Plus badge on the right
        val px = s * 0.74f
        val py = s * 0.42f
        val pr = s * 0.105f
        canvas.drawLine(px - pr, py, px + pr, py, strokePaint)
        canvas.drawLine(px, py - pr, px, py + pr, strokePaint)
        return bitmap
    }

    /**
     * Fallback for other rules: colored squircle with white first character of rule.name.
     */
    private fun drawLetterFallbackIcon(rule: RouteRule, sizePx: Int, cornerPx: Float): Bitmap {
        val (startColor, endColor) = fallbackPalettes[(rule.id.hashCode() and Int.MAX_VALUE) % fallbackPalettes.size]
        val (bitmap, canvas) = createGradientSquircleBitmap(
            sizePx = sizePx,
            cornerPx = cornerPx,
            startColor = startColor,
            endColor = endColor
        )
        val s = sizePx.toFloat()
        val label = rule.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = s * 0.46f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val fm = textPaint.fontMetrics
        val baseline = s * 0.5f - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(label, s * 0.5f, baseline, textPaint)
        return bitmap
    }
}
