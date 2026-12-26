package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CaptureSizePolicyTest {

    @Test
    fun normalImages_keepSmallAndCapLargeAt4096() {
        assertEquals(1080 to 1920, computeCaptureTargetSize(1080, 1920))
        assertEquals(3000 to 2000, computeCaptureTargetSize(3000, 2000))
        assertEquals(4096 to 2731, computeCaptureTargetSize(6000, 4000))
    }

    @Test
    fun longImages_preserveResolutionAndStayWithinBudgets() {
        assertEquals(1080 to 9000, computeCaptureTargetSize(1080, 9000))
        assertEquals(1080 to 12000, computeCaptureTargetSize(1080, 12000))

        val (outW, outH) = computeCaptureTargetSize(1080, 20000)
        assertTrue("Expected outH <= 16384, got $outH", outH <= 16384)
        assertTrue("Expected pixels <= 16M, got ${outW.toLong() * outH.toLong()}", outW.toLong() * outH.toLong() <= 16_000_000L)
        val origAspect = 20000.0 / 1080.0
        val outAspect = outH.toDouble() / outW.toDouble()
        assertTrue("Expected aspect ratio preserved (orig=$origAspect, out=$outAspect)", abs(origAspect - outAspect) < 0.05)
    }
}
