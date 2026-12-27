package com.hyperhalo.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class AnimatedMediaConverterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        AnimatedMediaConverter.clearCachesForTest()
    }

    @Test
    fun prepareMotionPhotoInDir_mvimgSourceSkipsCopyAndReturnsSameFile() {
        val dir = tempFolder.newFolder("portal_mvimg_skip")
        val src = File(dir, "MVIMG_1001_1.jpg").apply { writeBytes(ByteArray(256) { 0x42 }) }
        val pruneCalls = AtomicInteger(0)
        val probeCalls = AtomicInteger(0)

        val prepared = AnimatedMediaConverter.prepareMotionPhotoInDir(
            sourceFile = src,
            targetDir = dir,
            format = GallerySaver.ImageFormat("jpg", "image/jpeg", isAnimated = false, isLivePhoto = true),
            payloadType = PayloadType.LIVE_PHOTO,
            allowBlockingTranscode = true,
            onMainThread = false,
            isMotionPhotoProbe = {
                probeCalls.incrementAndGet()
                true
            },
            onPruneDir = { pruneCalls.incrementAndGet() }
        )

        assertNotNull(prepared)
        assertEquals(src.absolutePath, prepared!!.file.absolutePath)
        assertEquals("image/jpeg", prepared.mimeType)
        assertEquals(0, pruneCalls.get())
        assertEquals(0, probeCalls.get())
        assertEquals(1, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun prepareMotionPhotoInDir_mainThreadNeverProbesDiskOrCreatesCopy() {
        val srcDir = tempFolder.newFolder("src_main")
        val outDir = tempFolder.newFolder("out_main")
        val plainJpg = File(srcDir, "cap_1002.jpg").apply { writeBytes(ByteArray(256) { 0x11 }) }
        val probeCalls = AtomicInteger(0)

        // Unknown static JPEG on main thread: MUST NOT invoke isMotionPhotoProbe (zero 64KB disk I/O).
        val staticRes = AnimatedMediaConverter.prepareMotionPhotoInDir(
            sourceFile = plainJpg,
            targetDir = outDir,
            format = GallerySaver.ImageFormat("jpg", "image/jpeg", isAnimated = false, isLivePhoto = false),
            payloadType = PayloadType.IMAGE,
            allowBlockingTranscode = true,
            onMainThread = true,
            isMotionPhotoProbe = {
                probeCalls.incrementAndGet()
                true
            },
            onPruneDir = {}
        )
        assertNull(staticRes)
        assertEquals(0, probeCalls.get())
        assertEquals(0, outDir.listFiles()?.size ?: 0)

        // Known LIVE_PHOTO on main thread without MVIMG_ prefix: returns sourceFile without blocking copy.
        val liveRes = AnimatedMediaConverter.prepareMotionPhotoInDir(
            sourceFile = plainJpg,
            targetDir = outDir,
            format = GallerySaver.ImageFormat("jpg", "image/jpeg", isAnimated = false, isLivePhoto = true),
            payloadType = PayloadType.LIVE_PHOTO,
            allowBlockingTranscode = true,
            onMainThread = true,
            isMotionPhotoProbe = {
                probeCalls.incrementAndGet()
                true
            },
            onPruneDir = {}
        )
        assertNotNull(liveRes)
        assertEquals(plainJpg.absolutePath, liveRes!!.file.absolutePath)
        assertEquals("image/jpeg", liveRes.mimeType)
        assertEquals(0, probeCalls.get())
        assertEquals(0, outDir.listFiles()?.size ?: 0)
    }

    @Test
    fun prepareMotionPhotoInDir_cachesPreparedAliasAndReusesOnMainThread() {
        val srcDir = tempFolder.newFolder("src_cache")
        val outDir = tempFolder.newFolder("out_cache")
        val src = File(srcDir, "stash_55_1234.jpg").apply {
            writeBytes(ByteArray(1024) { it.toByte() })
            // Simulate a stale stash file whose inode mtime will be refreshed by hardlink.
            setLastModified(System.currentTimeMillis() - 120_000L)
        }
        val pruneCalls = AtomicInteger(0)
        val liveFmt = GallerySaver.ImageFormat("jpg", "image/jpeg", isAnimated = false, isLivePhoto = true)

        // 1st call (background prewarm): creates MVIMG_ alias once.
        val first = AnimatedMediaConverter.prepareMotionPhotoInDir(
            sourceFile = src,
            targetDir = outDir,
            format = liveFmt,
            payloadType = PayloadType.LIVE_PHOTO,
            allowBlockingTranscode = true,
            onMainThread = false,
            onPruneDir = { pruneCalls.incrementAndGet() }
        )
        assertNotNull(first)
        assertTrue(first!!.file.name.startsWith("MVIMG_"))
        assertTrue(first.file.exists())
        assertNotEquals(src.absolutePath, first.file.absolutePath)
        assertEquals(1, pruneCalls.get())
        assertEquals(1, outDir.listFiles()?.size ?: 0)

        // 2nd call (background): hits cache, no extra file or prune call!
        val second = AnimatedMediaConverter.prepareMotionPhotoInDir(
            sourceFile = src,
            targetDir = outDir,
            format = liveFmt,
            payloadType = PayloadType.LIVE_PHOTO,
            allowBlockingTranscode = true,
            onMainThread = false,
            onPruneDir = { pruneCalls.incrementAndGet() }
        )
        assertEquals(first.file.absolutePath, second!!.file.absolutePath)
        assertEquals(1, pruneCalls.get())
        assertEquals(1, outDir.listFiles()?.size ?: 0)

        // 3rd call (main-thread drag start): immediately reuses cached MVIMG_ alias!
        val third = AnimatedMediaConverter.prepareMotionPhotoInDir(
            sourceFile = src,
            targetDir = outDir,
            format = liveFmt,
            payloadType = PayloadType.LIVE_PHOTO,
            allowBlockingTranscode = false,
            onMainThread = true,
            onPruneDir = { pruneCalls.incrementAndGet() }
        )
        assertEquals(first.file.absolutePath, third!!.file.absolutePath)
        assertEquals(1, outDir.listFiles()?.size ?: 0)
    }

    @Test
    fun prepareMotionPhotoInDir_offThreadNonBlockingSkipsDiskProbe() {
        val dir = tempFolder.newFolder("non_blocking")
        val src = File(dir, "cap_77.jpg").apply { writeBytes(ByteArray(128) { 7 }) }
        val probeCalls = AtomicInteger(0)

        val res = AnimatedMediaConverter.prepareMotionPhotoInDir(
            sourceFile = src,
            targetDir = dir,
            format = GallerySaver.ImageFormat("jpg", "image/jpeg", isAnimated = false, isLivePhoto = false),
            payloadType = PayloadType.IMAGE,
            allowBlockingTranscode = false,
            onMainThread = false,
            isMotionPhotoProbe = {
                probeCalls.incrementAndGet()
                true
            },
            onPruneDir = {}
        )
        assertNull(res)
        assertEquals(0, probeCalls.get())
    }
}
