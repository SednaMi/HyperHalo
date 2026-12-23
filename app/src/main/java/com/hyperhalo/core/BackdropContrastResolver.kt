package com.hyperhalo.core

import android.graphics.Bitmap
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure screen luminance sampling and contrast decision helpers for adaptive text card readability.
 */
object BackdropContrastResolver {

    const val LIGHT_TEXT_COLOR = 0xF8FFFFFF.toInt()
    const val LIGHT_TEXT_SHADOW = 0x80000000.toInt()
    const val DARK_TEXT_COLOR = 0xF014171F.toInt()
    const val DARK_TEXT_SHADOW = 0x73FFFFFF.toInt()
    const val LIGHT_ICON_COLOR = 0xFAFFFFFF.toInt()
    const val DARK_ICON_COLOR = 0xEB141820.toInt()

    private const val HEADER_SIZE_BYTES = 16
    private const val MAX_DIMENSION_PX = 8192
    private const val FORMAT_BGRA_8888 = 5

    data class LumaGrid(
        val width: Int,
        val height: Int,
        val screenWidth: Int,
        val screenHeight: Int,
        val luma: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is LumaGrid) return false
            return width == other.width &&
                height == other.height &&
                screenWidth == other.screenWidth &&
                screenHeight == other.screenHeight &&
                luma.contentEquals(other.luma)
        }

        override fun hashCode(): Int {
            var result = width
            result = 31 * result + height
            result = 31 * result + screenWidth
            result = 31 * result + screenHeight
            result = 31 * result + luma.contentHashCode()
            return result
        }
    }

    fun rgbToLumaByte(r: Int, g: Int, b: Int): Byte {
        val luma = (2126 * r + 7152 * g + 722 * b + 5000) / 10000
        return luma.coerceIn(0, 255).toByte()
    }

    fun parseRawScreencapToLumaGrid(input: InputStream, step: Int = 16): LumaGrid? {
        if (step < 1) return null
        val header = ByteArray(HEADER_SIZE_BYTES)
        if (!readFully(input, header, HEADER_SIZE_BYTES)) return null

        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val width = bb.int
        val height = bb.int
        val format = bb.int
        @Suppress("UNUSED_VARIABLE")
        val colorspace = bb.int

        if (width !in 1..MAX_DIMENSION_PX || height !in 1..MAX_DIMENSION_PX) {
            return null
        }

        val gridW = (width + step - 1) / step
        val gridH = (height + step - 1) / step
        if (gridW <= 0 || gridH <= 0) return null

        val out = ByteArray(gridW * gridH)
        val rowBytes = width * 4
        val rowBuf = ByteArray(rowBytes)
        val isBgra = format == FORMAT_BGRA_8888

        for (y in 0 until height) {
            if (!readFully(input, rowBuf, rowBytes)) {
                return null
            }
            if (y % step != 0) continue
            val gy = y / step
            val rowOffset = gy * gridW
            var gx = 0
            var x = 0
            while (x < width) {
                val off = x * 4
                val r: Int
                val g: Int
                val b: Int
                if (isBgra) {
                    b = rowBuf[off].toInt() and 0xFF
                    g = rowBuf[off + 1].toInt() and 0xFF
                    r = rowBuf[off + 2].toInt() and 0xFF
                } else {
                    r = rowBuf[off].toInt() and 0xFF
                    g = rowBuf[off + 1].toInt() and 0xFF
                    b = rowBuf[off + 2].toInt() and 0xFF
                }
                out[rowOffset + gx] = rgbToLumaByte(r, g, b)
                gx++
                x += step
            }
        }

        return LumaGrid(
            width = gridW,
            height = gridH,
            screenWidth = width,
            screenHeight = height,
            luma = out
        )
    }

    fun bitmapToLumaGrid(bitmap: Bitmap, screenWidth: Int, screenHeight: Int): LumaGrid? {
        if (bitmap.isRecycled) return null
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val needsSwCopy = bitmap.config == Bitmap.Config.HARDWARE
        val swBitmap = if (needsSwCopy) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        } else {
            bitmap
        }
        return try {
            val pixels = IntArray(w * h)
            swBitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val out = ByteArray(pixels.size)
            for (i in pixels.indices) {
                val px = pixels[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                out[i] = rgbToLumaByte(r, g, b)
            }
            LumaGrid(
                width = w,
                height = h,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                luma = out
            )
        } finally {
            if (needsSwCopy && !swBitmap.isRecycled) {
                swBitmap.recycle()
            }
        }
    }

    fun sampleRegionLuma(
        grid: LumaGrid,
        leftPx: Int,
        topPx: Int,
        widthPx: Int,
        heightPx: Int
    ): Float? {
        if (grid.width <= 0 ||
            grid.height <= 0 ||
            grid.screenWidth <= 0 ||
            grid.screenHeight <= 0 ||
            widthPx <= 0 ||
            heightPx <= 0 ||
            grid.luma.size < grid.width * grid.height
        ) {
            return null
        }

        val x0 = ((leftPx.toLong() * grid.width) / grid.screenWidth).toInt().coerceIn(0, grid.width - 1)
        val x1 = (((leftPx + widthPx - 1).toLong() * grid.width) / grid.screenWidth).toInt()
            .coerceIn(x0, grid.width - 1)
        val y0 = ((topPx.toLong() * grid.height) / grid.screenHeight).toInt().coerceIn(0, grid.height - 1)
        val y1 = (((topPx + heightPx - 1).toLong() * grid.height) / grid.screenHeight).toInt()
            .coerceIn(y0, grid.height - 1)

        val hist = IntArray(256)
        var count = 0
        for (gy in y0..y1) {
            val rowOff = gy * grid.width
            for (gx in x0..x1) {
                val v = grid.luma[rowOff + gx].toInt() and 0xFF
                hist[v]++
                count++
            }
        }
        if (count == 0) return null

        val target = count / 2
        var acc = 0
        for (i in 0 until 256) {
            acc += hist[i]
            if (acc > target) {
                return i / 255f
            }
        }
        return 1f
    }

    data class SurfaceContrastMetrics(
        val surfaceAlpha: Float,
        val surfaceLuma: Float,
        val lockToTheme: Boolean = false
    )

    fun resolveUseLightText(
        backdropLuma: Float,
        @Suppress("UNUSED_PARAMETER") isDarkTheme: Boolean,
        currentlyLightText: Boolean?
    ): Boolean {
        val luma = backdropLuma.coerceIn(0f, 1f)
        return when (currentlyLightText) {
            null -> luma < 0.55f
            true -> luma <= 0.60f
            false -> luma < 0.50f
        }
    }

    fun resolveSurfaceUseLightText(
        backdropLuma: Float,
        isDarkTheme: Boolean,
        currentlyLightText: Boolean?,
        surface: SurfaceContrastMetrics
    ): Boolean {
        if (surface.lockToTheme) return isDarkTheme
        val alpha = surface.surfaceAlpha.coerceIn(0f, 1f)
        val effectiveLuma = backdropLuma.coerceIn(0f, 1f) * (1f - alpha) +
            surface.surfaceLuma.coerceIn(0f, 1f) * alpha
        return resolveUseLightText(effectiveLuma, isDarkTheme, currentlyLightText)
    }

    fun resolveGroupUseLight(
        slotLumas: Collection<Float>,
        isDarkTheme: Boolean,
        currentlyLight: Boolean?
    ): Boolean {
        val minLuma = slotLumas.minOrNull() ?: return currentlyLight ?: isDarkTheme
        return resolveUseLightText(
            backdropLuma = minLuma,
            isDarkTheme = isDarkTheme,
            currentlyLightText = currentlyLight
        )
    }

    fun resolveGroupSurfaceUseLight(
        slotLumas: Collection<Float>,
        isDarkTheme: Boolean,
        currentlyLight: Boolean?,
        surface: SurfaceContrastMetrics
    ): Boolean {
        if (surface.lockToTheme) return isDarkTheme
        val minLuma = slotLumas.minOrNull() ?: return currentlyLight ?: isDarkTheme
        return resolveSurfaceUseLightText(minLuma, isDarkTheme, currentlyLight, surface)
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var offset = 0
        while (offset < len) {
            val read = input.read(buf, offset, len - offset)
            if (read <= 0) return false
            offset += read
        }
        return true
    }
}
