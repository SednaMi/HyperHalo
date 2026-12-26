package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WeChatMiniProgramHookTest {

    @Test
    fun `selectPreferredShortLinkSceneName prefers SINGLE_CHATTING then FAVORITE then fallbacks`() {
        assertEquals(
            "SINGLE_CHATTING",
            WeChatScanHook.selectPreferredShortLinkSceneName(listOf("FINDER", "GROUP_CHATTING", "SINGLE_CHATTING"))
        )
        assertEquals(
            "FAVORITE",
            WeChatScanHook.selectPreferredShortLinkSceneName(listOf("FINDER", "TIME_LINE", "FAVORITE"))
        )
        assertEquals(
            "GROUP_CHATTING",
            WeChatScanHook.selectPreferredShortLinkSceneName(listOf("FINDER", "GROUP_CHATTING"))
        )
        assertEquals(
            "CUSTOM_FIRST",
            WeChatScanHook.selectPreferredShortLinkSceneName(listOf("CUSTOM_FIRST", "OTHER"))
        )
        assertEquals(
            "SINGLE_CHATTING",
            WeChatScanHook.selectPreferredShortLinkSceneName(emptyList())
        )
    }

    private fun buildPngChunk(type: String, data: ByteArray): ByteArray {
        val out = ByteArray(12 + data.size)
        out[0] = ((data.size ushr 24) and 0xFF).toByte()
        out[1] = ((data.size ushr 16) and 0xFF).toByte()
        out[2] = ((data.size ushr 8) and 0xFF).toByte()
        out[3] = (data.size and 0xFF).toByte()
        type.toByteArray(Charsets.US_ASCII).copyInto(out, destinationOffset = 4)
        data.copyInto(out, destinationOffset = 8)
        return out
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    @Test
    fun `detectStaticOriginalImageExt accepts static JPEG PNG WebP HEIC and rejects animated formats`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        assertEquals("jpg", AnimatedMediaExtractor.detectStaticOriginalImageExt(jpeg))

        val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ihdr = buildPngChunk("IHDR", ByteArray(13))
        val actl = buildPngChunk("acTL", ByteArray(8))
        val idat = buildPngChunk("IDAT", ByteArray(16))
        val iend = buildPngChunk("IEND", ByteArray(0))
        assertEquals("png", AnimatedMediaExtractor.detectStaticOriginalImageExt(pngSig + ihdr + idat + iend))
        assertNull(AnimatedMediaExtractor.detectStaticOriginalImageExt(pngSig + ihdr + actl + idat + iend))

        val staticWebp = "RIFF1234WEBPVP8 0000000000".toByteArray(Charsets.US_ASCII)
        assertEquals("webp", AnimatedMediaExtractor.detectStaticOriginalImageExt(staticWebp))
        val animWebp = "RIFF1234WEBPVP8X0000000000ANIM0000".toByteArray(Charsets.US_ASCII)
        assertNull(AnimatedMediaExtractor.detectStaticOriginalImageExt(animWebp))

        val anmfWebp = "RIFF1234WEBPVP8 0000000000ANMF0000".toByteArray(Charsets.US_ASCII)
        assertNull(AnimatedMediaExtractor.detectStaticOriginalImageExt(anmfWebp))

        val staticHeic = hexToBytes("0000001c6674797068656963000000006d69663168656963000000006d657461")
        assertEquals("heic", AnimatedMediaExtractor.detectStaticOriginalImageExt(staticHeic))

        val gif = "GIF89a0123456789abcdef".toByteArray(Charsets.US_ASCII)
        assertNull(AnimatedMediaExtractor.detectStaticOriginalImageExt(gif))
    }
}
