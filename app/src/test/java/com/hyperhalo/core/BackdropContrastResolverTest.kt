package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BackdropContrastResolverTest {

    private fun buildRawScreencap(
        width: Int,
        height: Int,
        format: Int,
        pixelProvider: (x: Int, y: Int) -> Int
    ): ByteArray {
        val buf = ByteBuffer.allocate(16 + width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(width)
        buf.putInt(height)
        buf.putInt(format)
        buf.putInt(2) // dataspace
        for (y in 0 until height) {
            for (x in 0 until width) {
                val argb = pixelProvider(x, y)
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val a = (argb ushr 24) and 0xFF
                if (format == 5) {
                    // BGRA_8888
                    buf.put(b.toByte())
                    buf.put(g.toByte())
                    buf.put(r.toByte())
                    buf.put(a.toByte())
                } else {
                    // RGBA_8888
                    buf.put(r.toByte())
                    buf.put(g.toByte())
                    buf.put(b.toByte())
                    buf.put(a.toByte())
                }
            }
        }
        return buf.array()
    }

    @Test
    fun parseRawScreencapToLumaGrid_handlesRgbaAndBgra() {
        val rgba = buildRawScreencap(32, 32, format = 1) { _, y ->
            if (y < 16) 0xFF626262.toInt() else 0xFFF4F6FA.toInt()
        }
        val rgbaGrid = BackdropContrastResolver.parseRawScreencapToLumaGrid(ByteArrayInputStream(rgba), step = 16)
        assertNotNull(rgbaGrid)
        rgbaGrid!!
        assertEquals(2, rgbaGrid.width)
        assertEquals(2, rgbaGrid.height)
        assertEquals(32, rgbaGrid.screenWidth)
        assertEquals(32, rgbaGrid.screenHeight)
        assertEquals(0x62, rgbaGrid.luma[0].toInt() and 0xFF)
        assertTrue((rgbaGrid.luma[2].toInt() and 0xFF) > 240)

        val bgra = buildRawScreencap(32, 32, format = 5) { _, y ->
            if (y < 16) 0xFFFF0000.toInt() else 0xFF0000FF.toInt()
        }
        val bgraGrid = BackdropContrastResolver.parseRawScreencapToLumaGrid(ByteArrayInputStream(bgra), step = 16)
        assertNotNull(bgraGrid)
        bgraGrid!!
        // Pure red luma ~54, pure blue luma ~18
        assertEquals(54, bgraGrid.luma[0].toInt() and 0xFF)
        assertEquals(18, bgraGrid.luma[2].toInt() and 0xFF)
    }

    @Test
    fun sampleRegionLuma_returnsMedianIgnoringOutliers() {
        val luma = ByteArray(16) { 98.toByte() } // ~0.384 (CoolApk dimmed scrim)
        luma[0] = 255.toByte() // bright outlier
        luma[1] = 255.toByte()
        val grid = BackdropContrastResolver.LumaGrid(
            width = 4,
            height = 4,
            screenWidth = 400,
            screenHeight = 400,
            luma = luma
        )
        val sampled = BackdropContrastResolver.sampleRegionLuma(grid, 0, 0, 400, 400)
        assertNotNull(sampled)
        assertEquals(98f / 255f, sampled!!, 0.01f)
    }

    @Test
    fun resolveUseLightText_adaptsToBackdropAndHysteresis() {
        // Light theme + dimmed CoolApk scrim (0.384) -> must choose white text
        assertTrue(
            BackdropContrastResolver.resolveUseLightText(
                backdropLuma = 0.384f,
                isDarkTheme = false,
                currentlyLightText = null
            )
        )
        // Light theme + bright page (0.95) -> dark text
        assertFalse(
            BackdropContrastResolver.resolveUseLightText(
                backdropLuma = 0.95f,
                isDarkTheme = false,
                currentlyLightText = null
            )
        )
        // Dark theme + dark page (0.12) -> white text
        assertTrue(
            BackdropContrastResolver.resolveUseLightText(
                backdropLuma = 0.12f,
                isDarkTheme = true,
                currentlyLightText = null
            )
        )
        // Dark theme + bright white page (0.95) -> dark text
        assertFalse(
            BackdropContrastResolver.resolveUseLightText(
                backdropLuma = 0.95f,
                isDarkTheme = true,
                currentlyLightText = null
            )
        )
        // Light theme + medium-dark backdrop (0.45..0.54) matches HyperOS 4's 0.55 threshold -> white text
        assertTrue(
            BackdropContrastResolver.resolveUseLightText(
                backdropLuma = 0.45f,
                isDarkTheme = false,
                currentlyLightText = null
            )
        )
        assertTrue(
            BackdropContrastResolver.resolveUseLightText(
                backdropLuma = 0.54f,
                isDarkTheme = false,
                currentlyLightText = null
            )
        )
        // Hysteresis: luma 0.55 stays true if already true, stays false if already false
        assertTrue(
            BackdropContrastResolver.resolveUseLightText(
                backdropLuma = 0.55f,
                isDarkTheme = false,
                currentlyLightText = true
            )
        )
        assertFalse(
            BackdropContrastResolver.resolveUseLightText(
                backdropLuma = 0.55f,
                isDarkTheme = false,
                currentlyLightText = false
            )
        )
    }

    @Test
    fun resolveGroupUseLight_prioritizesWhiteWhenAnySlotIsDark() {
        // Mixed dark + bright slots -> entire pinned footer uses white
        assertTrue(
            BackdropContrastResolver.resolveGroupUseLight(
                slotLumas = listOf(0.38f, 0.85f),
                isDarkTheme = false,
                currentlyLight = null
            )
        )
        // Both bright -> dark
        assertFalse(
            BackdropContrastResolver.resolveGroupUseLight(
                slotLumas = listOf(0.85f, 0.90f),
                isDarkTheme = false,
                currentlyLight = null
            )
        )
        // Both dark -> white
        assertTrue(
            BackdropContrastResolver.resolveGroupUseLight(
                slotLumas = listOf(0.15f, 0.20f),
                isDarkTheme = false,
                currentlyLight = null
            )
        )
        // Hysteresis on min luma (0.55 stays true if already true, false if already false)
        assertTrue(
            BackdropContrastResolver.resolveGroupUseLight(
                slotLumas = listOf(0.55f, 0.92f),
                isDarkTheme = false,
                currentlyLight = true
            )
        )
        assertFalse(
            BackdropContrastResolver.resolveGroupUseLight(
                slotLumas = listOf(0.55f, 0.92f),
                isDarkTheme = false,
                currentlyLight = false
            )
        )
    }

    @Test
    fun resolveSurfaceUseLightText_compositesOpacityAndRespectsThemeLock() {
        val lockedDark = BackdropContrastResolver.SurfaceContrastMetrics(
            surfaceAlpha = 0.95f,
            surfaceLuma = 0.12f,
            lockToTheme = true
        )
        assertTrue(
            BackdropContrastResolver.resolveSurfaceUseLightText(
                backdropLuma = 0.98f,
                isDarkTheme = true,
                currentlyLightText = null,
                surface = lockedDark
            )
        )
        val lockedLight = BackdropContrastResolver.SurfaceContrastMetrics(
            surfaceAlpha = 0.95f,
            surfaceLuma = 0.98f,
            lockToTheme = true
        )
        assertFalse(
            BackdropContrastResolver.resolveSurfaceUseLightText(
                backdropLuma = 0.05f,
                isDarkTheme = false,
                currentlyLightText = null,
                surface = lockedLight
            )
        )

        // LIGHT_FROSTED READABLE_PANEL dark over pure white app: effective = 0.98*0.38 + 0.11*0.62 = 0.44 < 0.55 -> light text
        val darkReadableFrosted = BackdropContrastResolver.SurfaceContrastMetrics(
            surfaceAlpha = 0.62f,
            surfaceLuma = 0.11f
        )
        assertTrue(
            BackdropContrastResolver.resolveSurfaceUseLightText(
                backdropLuma = 0.98f,
                isDarkTheme = true,
                currentlyLightText = null,
                surface = darkReadableFrosted
            )
        )

        // SOFT_GLASS DEFAULT over bright white app adapts to dark text
        val softGlassDefault = BackdropContrastResolver.SurfaceContrastMetrics(
            surfaceAlpha = 0.08f,
            surfaceLuma = 0.12f
        )
        assertFalse(
            BackdropContrastResolver.resolveSurfaceUseLightText(
                backdropLuma = 0.95f,
                isDarkTheme = true,
                currentlyLightText = null,
                surface = softGlassDefault
            )
        )

        // Group helper respects lock and composited luma
        assertTrue(
            BackdropContrastResolver.resolveGroupSurfaceUseLight(
                slotLumas = listOf(0.95f, 0.98f),
                isDarkTheme = true,
                currentlyLight = null,
                surface = lockedDark
            )
        )
        assertFalse(
            BackdropContrastResolver.resolveGroupSurfaceUseLight(
                slotLumas = listOf(0.95f, 0.98f),
                isDarkTheme = true,
                currentlyLight = null,
                surface = softGlassDefault
            )
        )
    }

    @Test
    fun parseRawScreencapToLumaGrid_supportsRgba1010102Fp16AndRejectsUnknownFormat() {
        // RGBA_1010102 (format 43): top half white (1023,1023,1023), bottom half pure green (0,1023,0)
        val w = 16
        val h = 32
        val buf10 = ByteBuffer.allocate(16 + w * h * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf10.putInt(w)
        buf10.putInt(h)
        buf10.putInt(43)
        buf10.putInt(0)
        for (y in 0 until h) {
            val packed = if (y < 16) {
                (3 shl 30) or (1023 shl 20) or (1023 shl 10) or 1023
            } else {
                (3 shl 30) or (1023 shl 10)
            }
            for (x in 0 until w) buf10.putInt(packed)
        }
        val grid10 = BackdropContrastResolver.parseRawScreencapToLumaGrid(ByteArrayInputStream(buf10.array()), step = 16)
        assertNotNull(grid10)
        assertEquals(255, grid10!!.luma[0].toInt() and 0xFF)
        assertEquals(182, grid10.luma[1].toInt() and 0xFF) // pure green luma ~182

        // RGBA_FP16 (format 22): 1.0f in IEEE-754 binary16 is 0x3C00, 0.0f is 0x0000
        val bufFp16 = ByteBuffer.allocate(16 + w * h * 8).order(ByteOrder.LITTLE_ENDIAN)
        bufFp16.putInt(w)
        bufFp16.putInt(h)
        bufFp16.putInt(22)
        bufFp16.putInt(0)
        for (y in 0 until h) {
            val rH: Short = if (y < 16) 0x3C00 else 0x0000
            val gH: Short = if (y < 16) 0x3C00 else 0x0000
            val bH: Short = if (y < 16) 0x3C00 else 0x0000
            for (x in 0 until w) {
                bufFp16.putShort(rH)
                bufFp16.putShort(gH)
                bufFp16.putShort(bH)
                bufFp16.putShort(0x3C00)
            }
        }
        val gridFp16 = BackdropContrastResolver.parseRawScreencapToLumaGrid(ByteArrayInputStream(bufFp16.array()), step = 16)
        assertNotNull(gridFp16)
        assertEquals(255, gridFp16!!.luma[0].toInt() and 0xFF)
        assertEquals(0, gridFp16.luma[1].toInt() and 0xFF)

        // Unknown pixel format returns null rather than garbled luma
        val bufUnknown = ByteBuffer.allocate(16 + 64).order(ByteOrder.LITTLE_ENDIAN)
        bufUnknown.putInt(4).putInt(4).putInt(999).putInt(0)
        assertNull(BackdropContrastResolver.parseRawScreencapToLumaGrid(ByteArrayInputStream(bufUnknown.array()), step = 1))
    }
}
