package com.hyperhalo.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AicrOcrClientTest {

    @Test
    fun ocrPluginCandidates_includesVisionServiceDescriptor() {
        assertTrue(
            "Expected IVisionService descriptor in OCR_PLUGIN_CANDIDATES",
            AicrOcrClient.OCR_PLUGIN_CANDIDATES.contains("com.xiaomi.aicr.plugin.IVisionService")
        )
    }

    @Test
    fun runInterruptibleOcrStage_returnsValueWhenCompletedWithinTimeout() = runBlocking {
        val result = AicrOcrClient.runInterruptibleOcrStage(
            label = "test-ok",
            timeoutMs = 1_000L
        ) {
            "recognized-text"
        }
        assertEquals("recognized-text", result)
    }

    @Test
    fun runInterruptibleOcrStage_timesOutPromptlyWhenWorkerBlocks() = runBlocking {
        val releaseLatch = CountDownLatch(1)
        val startedMs = System.nanoTime()
        try {
            val result = AicrOcrClient.runInterruptibleOcrStage(
                label = "test-hang",
                timeoutMs = 150L
            ) {
                releaseLatch.await(5, TimeUnit.SECONDS)
                "late-result"
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedMs)
            assertNull(result)
            assertTrue("Expected timeout promptly (<1500ms), got ${elapsedMs}ms", elapsedMs < 1_500L)
        } finally {
            releaseLatch.countDown()
        }
    }
}
