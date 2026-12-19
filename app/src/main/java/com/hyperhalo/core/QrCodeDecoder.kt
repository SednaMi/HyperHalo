package com.hyperhalo.core

import android.graphics.BitmapFactory
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer

/**
 * Offline QR decoder for the dragged image (first frame for GIF). Returns null when no QR is found.
 */
object QrCodeDecoder {
    private const val MAX_SIDE_PX = 1600
    private const val FALLBACK_SIDE_PX = 720

    fun decodeFile(path: String): String? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        var primarySample = 1
        while (maxSide / primarySample > MAX_SIDE_PX) primarySample *= 2

        decodeWithSample(path, primarySample)?.let { return@runCatching it }

        // Retry with a smaller sample size for high-res screenshots / posters where HybridBinarizer misses small codes.
        var fallbackSample = primarySample
        while (maxSide / fallbackSample > FALLBACK_SIDE_PX) fallbackSample *= 2
        if (fallbackSample > primarySample) {
            decodeWithSample(path, fallbackSample)?.let { return@runCatching it }
        }
        null
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun decodeWithSample(path: String, sampleSize: Int): String? {
        val bitmap = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sampleSize })
            ?: return null
        try {
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val source = RGBLuminanceSource(w, h, pixels)
            val reader = MultiFormatReader().apply {
                setHints(
                    mapOf(
                        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                        DecodeHintType.TRY_HARDER to true,
                        DecodeHintType.ALSO_INVERTED to true,
                        DecodeHintType.CHARACTER_SET to "UTF-8"
                    )
                )
            }
            val attempts = listOf(
                { BinaryBitmap(HybridBinarizer(source)) },
                { BinaryBitmap(GlobalHistogramBinarizer(source)) },
                { BinaryBitmap(HybridBinarizer(source.invert())) },
                { BinaryBitmap(GlobalHistogramBinarizer(source.invert())) }
            )
            for (makeBitmap in attempts) {
                try {
                    reader.reset()
                    val decoded = reader.decodeWithState(makeBitmap()).text
                    if (!decoded.isNullOrBlank()) return decoded
                } catch (_: NotFoundException) {
                    // Try next binarizer / polarity.
                }
            }
            return null
        } finally {
            bitmap.recycle()
        }
    }
}
