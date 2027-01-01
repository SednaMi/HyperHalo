package com.hyperhalo.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Test

class QrCodeDecoderTest {

    @Test
    fun decodePixels_decodesBlackQrOnTransparentBackground() {
        val payload = "https://github.com/SednaMi/HyperHalo"
        val size = 240
        val matrix = QRCodeWriter().encode(
            payload,
            BarcodeFormat.QR_CODE,
            size,
            size,
            mapOf(EncodeHintType.MARGIN to 4)
        )
        // Simulate a PNG with black QR modules and fully transparent (0x00000000) background
        val pixels = IntArray(size * size) { idx ->
            val x = idx % size
            val y = idx / size
            if (matrix.get(x, y)) 0xFF000000.toInt() else 0x00000000
        }

        val decoded = QrCodeDecoder.decodePixels(size, size, pixels)
        assertEquals(payload, decoded)
    }

    @Test
    fun flattenAlphaOnWhite_compositesTransparentAndSemiTransparentPixels() {
        val pixels = intArrayOf(
            0x00000000,         // fully transparent -> white
            0xFF000000.toInt(), // opaque black -> black
            0x80000000.toInt()  // 50% black -> mid-gray (~127)
        )
        val out = QrCodeDecoder.flattenAlphaOnWhite(pixels)
        assertEquals(0xFFFFFFFF.toInt(), out[0])
        assertEquals(0xFF000000.toInt(), out[1])
        val midR = (out[2] ushr 16) and 0xFF
        assertEquals(127, midR)
    }

    @Test
    fun flattenAlphaOnWhite_returnsSameArrayInstanceWhenAllPixelsOpaque() {
        val opaque = intArrayOf(
            0xFF000000.toInt(),
            0xFFFFFFFF.toInt(),
            0xFF123456.toInt()
        )
        val out = QrCodeDecoder.flattenAlphaOnWhite(opaque)
        org.junit.Assert.assertSame(opaque, out)
    }
}
