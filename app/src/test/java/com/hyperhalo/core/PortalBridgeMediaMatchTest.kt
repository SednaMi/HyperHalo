package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class PortalBridgeMediaMatchTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun matchesMediaRequest_samePackageAndNearby_returnsTrue() {
        assertTrue(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "com.tencent.mm",
                reqX = 430f,
                reqY = 820f,
                maxDistPx = 192f,
                ageMs = 500L
            )
        )
    }

    @Test
    fun matchesMediaRequest_farAwayOrCrossPackage_returnsFalse() {
        assertFalse(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 100f,
                entryY = 200f,
                reqPkg = "com.tencent.mm",
                reqX = 500f,
                reqY = 600f,
                maxDistPx = 192f,
                ageMs = 400L
            )
        )
        assertFalse(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "com.xingin.xhs",
                reqX = 400f,
                reqY = 800f,
                maxDistPx = 192f,
                ageMs = 200L
            )
        )
    }

    @Test
    fun matchesMediaRequest_missingCoords_requiresFreshSamePackage() {
        assertTrue(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "com.tencent.mm",
                reqX = -1f,
                reqY = -1f,
                maxDistPx = 192f,
                ageMs = 900L
            )
        )
        assertFalse(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "com.tencent.mm",
                reqX = -1f,
                reqY = -1f,
                maxDistPx = 192f,
                ageMs = 1500L
            )
        )
        assertFalse(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "",
                reqX = -1f,
                reqY = -1f,
                maxDistPx = 192f,
                ageMs = 300L
            )
        )
    }

    @Test
    fun isAllowedImagePathForRoots_allowsPortalImagesAndTransferStashImages() {
        val dataRoot = tempFolder.newFolder("app_data")
        val cacheDir = File(dataRoot, "cache").apply { mkdirs() }
        val portalDir = File(cacheDir, "portal_images").apply { mkdirs() }
        val stashDir = File(cacheDir, TransferStationStore.STASH_DIR_NAME).apply { mkdirs() }

        val capJpg = File(portalDir, "cap_1001.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val capGif = File(portalDir, "cap_1002.gif").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val stashPng = File(stashDir, "stash_2001.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val stashWebp = File(stashDir, "stash_2002.webp").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        assertTrue(PortalBridgeProvider.isAllowedImagePathForRoots(capJpg.absolutePath, portalDir, stashDir))
        assertTrue(PortalBridgeProvider.isAllowedImagePathForRoots(capGif.absolutePath, portalDir, stashDir))
        assertTrue(PortalBridgeProvider.isAllowedImagePathForRoots(stashPng.absolutePath, portalDir, stashDir))
        assertTrue(PortalBridgeProvider.isAllowedImagePathForRoots(stashWebp.absolutePath, portalDir, stashDir))
    }

    @Test
    fun isAllowedImagePathForRoots_rejectsPrivateDirsSessionIndexTraversalAndBadExt() {
        val dataRoot = tempFolder.newFolder("app_data_sec")
        val cacheDir = File(dataRoot, "cache").apply { mkdirs() }
        val portalDir = File(cacheDir, "portal_images").apply { mkdirs() }
        val stashDir = File(cacheDir, TransferStationStore.STASH_DIR_NAME).apply { mkdirs() }
        val sharedPrefsDir = File(dataRoot, "shared_prefs").apply { mkdirs() }
        val logsDir = File(cacheDir, "logs").apply { mkdirs() }
        val userDeDir = tempFolder.newFolder("data", "user_de", "0", "com.example")

        val sessionTsv = File(stashDir, "session_index.tsv").apply { writeText("id\ttext") }
        val sessionJpg = File(stashDir, "session_index_leak.jpg").apply { writeBytes(byteArrayOf(1)) }
        val prefsXml = File(sharedPrefsDir, "portal_prefs.xml").apply { writeText("<map/>") }
        val prefsFakeJpg = File(sharedPrefsDir, "secret.jpg").apply { writeBytes(byteArrayOf(1)) }
        val logFakePng = File(logsDir, "diag.png").apply { writeBytes(byteArrayOf(1)) }
        val nonImageInPortal = File(portalDir, "cap_1.txt").apply { writeText("hello") }
        val userDeFile = File(userDeDir, "private.jpg").apply { writeBytes(byteArrayOf(1)) }

        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(sessionTsv.absolutePath, portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(sessionJpg.absolutePath, portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(prefsXml.absolutePath, portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(prefsFakeJpg.absolutePath, portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(logFakePng.absolutePath, portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(nonImageInPortal.absolutePath, portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(userDeFile.absolutePath, portalDir, stashDir))

        // Directory traversal attempts escaping portal_images / transfer_stash
        val traversalPrefs = File(portalDir, "../../shared_prefs/secret.jpg").path
        val traversalLogs = File(stashDir, "../logs/diag.png").path
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(traversalPrefs, portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(traversalLogs, portalDir, stashDir))

        // Blank, null-byte, and non-existent paths
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots("", portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(null, portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots("${portalDir.absolutePath}/a.jpg\u0000.png", portalDir, stashDir))
        assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(File(portalDir, "missing.jpg").absolutePath, portalDir, stashDir))

        // Symlink escape out of portal_images (best-effort on OSes permitting unprivileged symlinks)
        val symlinkFile = File(portalDir, "escape_link.jpg")
        val symlinkCreated = runCatching {
            Files.createSymbolicLink(symlinkFile.toPath(), prefsFakeJpg.toPath())
            true
        }.getOrDefault(false)
        if (symlinkCreated) {
            assertFalse(PortalBridgeProvider.isAllowedImagePathForRoots(symlinkFile.absolutePath, portalDir, stashDir))
        }
    }

    @Test
    fun isAllowedSharedMediaPath_allowsPublicMediaAndRejectsPrivateAndUserDe() {
        assertTrue(PortalBridgeProvider.isAllowedSharedMediaPath("/storage/emulated/0/DCIM/Camera/IMG_001.jpg"))
        assertTrue(PortalBridgeProvider.isAllowedSharedMediaPath("/storage/emulated/0/Pictures/Screenshots/cap.PNG"))
        assertTrue(PortalBridgeProvider.isAllowedSharedMediaPath("/storage/emulated/0/Download/meme.gif"))
        assertTrue(PortalBridgeProvider.isAllowedSharedMediaPath("/storage/emulated/0/Android/media/com.tencent.mm/pic.webp"))

        assertFalse(PortalBridgeProvider.isAllowedSharedMediaPath("/data/user_de/0/io.github.sednami.hyperhalo/shared_prefs/a.jpg"))
        assertFalse(PortalBridgeProvider.isAllowedSharedMediaPath("/data/data/com.tencent.mm/cache/a.jpg"))
        assertFalse(PortalBridgeProvider.isAllowedSharedMediaPath("/storage/emulated/0/Android/data/com.tencent.mm/cache/a.jpg"))
        assertFalse(PortalBridgeProvider.isAllowedSharedMediaPath("/storage/emulated/0/Android/obb/com.example/a.png"))
        assertFalse(PortalBridgeProvider.isAllowedSharedMediaPath("/storage/emulated/0/DCIM/../Android/data/com.example/a.jpg"))
        assertFalse(PortalBridgeProvider.isAllowedSharedMediaPath("/storage/emulated/0/Download/script.sh"))
        assertFalse(PortalBridgeProvider.isAllowedSharedMediaPath("/etc/hosts"))
    }

    @Test
    fun canAccessCapture_enforcesUidOwnershipAndPreventsOverwriteAfterRestart() {
        // Same UID allowed
        assertTrue(PortalBridgeProvider.canAccessCapture(ownerUid = 10200, callerUid = 10200, callerIsPrivileged = false, fileHasContent = true))
        // Different UID rejected
        assertFalse(PortalBridgeProvider.canAccessCapture(ownerUid = 10200, callerUid = 10201, callerIsPrivileged = false, fileHasContent = false))
        assertFalse(PortalBridgeProvider.canAccessCapture(ownerUid = 10200, callerUid = 10201, callerIsPrivileged = false, fileHasContent = true))
        // Privileged UID always allowed
        assertTrue(PortalBridgeProvider.canAccessCapture(ownerUid = 10200, callerUid = 1000, callerIsPrivileged = true, fileHasContent = true))
        // Missing ownership record (e.g., process restart): allow empty/new file, block overwriting populated file
        assertTrue(PortalBridgeProvider.canAccessCapture(ownerUid = null, callerUid = 10201, callerIsPrivileged = false, fileHasContent = false))
        assertFalse(PortalBridgeProvider.canAccessCapture(ownerUid = null, callerUid = 10201, callerIsPrivileged = false, fileHasContent = true))
    }

    @Test
    fun isMediaOwnerAllowed_enforcesUidAndPackageBinding() {
        // UID-bound slot
        assertTrue(PortalBridgeProvider.isMediaOwnerAllowed(10200, "com.tencent.mm", 10200, setOf("com.tencent.mm"), false))
        assertFalse(PortalBridgeProvider.isMediaOwnerAllowed(10200, "com.tencent.mm", 10201, setOf("com.evil.app"), false))
        assertTrue(PortalBridgeProvider.isMediaOwnerAllowed(10200, "com.tencent.mm", 1000, emptySet(), true))

        // Package-bound on-demand slot (OWNER_BY_PACKAGE)
        assertTrue(
            PortalBridgeProvider.isMediaOwnerAllowed(
                PortalBridgeProvider.OWNER_BY_PACKAGE,
                "com.tencent.mobileqq",
                10300,
                setOf("com.tencent.mobileqq"),
                false
            )
        )
        assertFalse(
            PortalBridgeProvider.isMediaOwnerAllowed(
                PortalBridgeProvider.OWNER_BY_PACKAGE,
                "com.tencent.mobileqq",
                10301,
                setOf("com.evil.app"),
                false
            )
        )
        assertFalse(
            PortalBridgeProvider.isMediaOwnerAllowed(
                PortalBridgeProvider.OWNER_BY_PACKAGE,
                "",
                10301,
                setOf("com.evil.app"),
                false
            )
        )
    }

    @Test
    fun resolveConsumeWaitTimeoutMs_capsMainThreadAndExtendsBackgroundOnDemand() {
        assertTrue(PortalBridgeProvider.RECENT_MEDIA_TTL_MS >= 5000L)
        assertTrue(PortalBridgeProvider.ON_DEMAND_WAIT_TIMEOUT_MS >= 1200L)

        // Background callers get full responsive timeouts (1100ms pending, 1400ms on-demand).
        assertEquals(
            PortalBridgeProvider.PENDING_WAIT_TIMEOUT_MS,
            PortalBridgeProvider.resolveConsumeWaitTimeoutMs(
                triggeredOnDemand = false,
                callerOnMainThread = false
            )
        )
        assertEquals(
            PortalBridgeProvider.ON_DEMAND_WAIT_TIMEOUT_MS,
            PortalBridgeProvider.resolveConsumeWaitTimeoutMs(
                triggeredOnDemand = true,
                callerOnMainThread = false
            )
        )

        // Main-thread callers are strictly capped to prevent 1s+ Binder stalls.
        assertEquals(
            PortalBridgeProvider.MAIN_THREAD_MAX_WAIT_TIMEOUT_MS,
            PortalBridgeProvider.resolveConsumeWaitTimeoutMs(
                triggeredOnDemand = false,
                callerOnMainThread = true
            )
        )
        assertEquals(
            PortalBridgeProvider.MAIN_THREAD_MAX_WAIT_TIMEOUT_MS,
            PortalBridgeProvider.resolveConsumeWaitTimeoutMs(
                triggeredOnDemand = true,
                callerOnMainThread = true
            )
        )
        assertTrue(PortalBridgeProvider.MAIN_THREAD_MAX_WAIT_TIMEOUT_MS <= 400L)
    }

    @Test
    fun shouldTriggerPrune_throttlesByIntervalAndCallStride() {
        // First call always triggers.
        assertTrue(
            PortalBridgeProvider.shouldTriggerPrune(
                nowMs = 1_000L,
                lastPruneMs = 0L,
                callsSinceLastPrune = 1
            )
        )
        // Rapid calls under stride and within interval are throttled.
        assertFalse(
            PortalBridgeProvider.shouldTriggerPrune(
                nowMs = 5_000L,
                lastPruneMs = 1_000L,
                callsSinceLastPrune = PortalBridgeProvider.PRUNE_CALL_STRIDE - 1
            )
        )
        // Reaching call stride triggers prune even within interval.
        assertTrue(
            PortalBridgeProvider.shouldTriggerPrune(
                nowMs = 5_000L,
                lastPruneMs = 1_000L,
                callsSinceLastPrune = PortalBridgeProvider.PRUNE_CALL_STRIDE
            )
        )
        // Exceeding interval triggers prune even with 1 call.
        assertTrue(
            PortalBridgeProvider.shouldTriggerPrune(
                nowMs = 1_000L + PortalBridgeProvider.PRUNE_MIN_INTERVAL_MS,
                lastPruneMs = 1_000L,
                callsSinceLastPrune = 1
            )
        )
    }

    @Test
    fun pruneOldCapturesSync_deletesOnlyStaleFilesBeyondMaxCount() {
        val dir = tempFolder.newFolder("prune_sync")
        val now = System.currentTimeMillis()
        // 3 old files + 2 fresh files; maxFiles = 2 -> only the 3 old overflow files should be removed.
        val files = (1..5).map { idx ->
            File(dir, "cap_$idx.jpg").apply {
                writeBytes(byteArrayOf(idx.toByte()))
                setLastModified(if (idx <= 3) now - 60_000L + idx * 100L else now - 1_000L + idx * 100L)
            }
        }
        PortalBridgeProvider.pruneOldCapturesSync(dir, maxFiles = 2)
        assertFalse(files[0].exists())
        assertFalse(files[1].exists())
        assertFalse(files[2].exists())
        assertTrue(files[3].exists())
        assertTrue(files[4].exists())
    }

    @Test
    fun onDemandAnimatedPackages_includesTwitterAndExtendedTimeouts() {
        assertTrue(PortalBridgeProvider.isOnDemandAnimatedPackage("com.twitter.android"))
        assertTrue("com.twitter.android" in PortalBridgeProvider.ON_DEMAND_ANIMATED_PKGS)
        assertTrue(PortalBridgeProvider.isOnDemandAnimatedPackage("com.xingin.xhs"))
        assertFalse(PortalBridgeProvider.isOnDemandAnimatedPackage("com.tencent.mobileqq"))
        assertFalse(PortalBridgeProvider.isOnDemandAnimatedPackage("com.tencent.tim"))
        assertEquals(3000L, PortalBridgeProvider.PENDING_WAIT_TIMEOUT_MS)
        assertEquals(3000L, PortalBridgeProvider.ON_DEMAND_WAIT_TIMEOUT_MS)
        assertEquals(350L, PortalBridgeProvider.MAIN_THREAD_MAX_WAIT_TIMEOUT_MS)
        assertEquals(
            3000L,
            PortalBridgeProvider.resolveConsumeWaitTimeoutMs(triggeredOnDemand = true, callerOnMainThread = false)
        )
        assertEquals(
            350L,
            PortalBridgeProvider.resolveConsumeWaitTimeoutMs(triggeredOnDemand = true, callerOnMainThread = true)
        )
    }

    @Test
    fun shouldAcceptCacheRecentMedia_allowsWhenPendingClearedAndRejectsDifferentActiveToken() {
        // Previous waiter timed out and cleared pendingMediaEntry -> still accept!
        assertTrue(PortalBridgeProvider.shouldAcceptCacheRecentMedia(pendingToken = null, incomingToken = "xhs:42"))
        // Matching active pending token -> accept!
        assertTrue(PortalBridgeProvider.shouldAcceptCacheRecentMedia(pendingToken = "xhs:42", incomingToken = "xhs:42"))
        // Blank incoming token -> accept (ownership checked separately)!
        assertTrue(PortalBridgeProvider.shouldAcceptCacheRecentMedia(pendingToken = "xhs:99", incomingToken = ""))
        // Different active pending gesture -> reject stale token!
        assertFalse(PortalBridgeProvider.shouldAcceptCacheRecentMedia(pendingToken = "xhs:99", incomingToken = "xhs:42"))
    }

    @Test
    fun retainActiveCapturePaths_preventsPruneUntilAllReferencesReleased() {
        val dir = tempFolder.newFolder("pinned_prune")
        val staleTime = System.currentTimeMillis() - 60_000L
        val pinned = File(dir, "cap_pinned.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(staleTime - 10_000L)
        }
        val newer = File(dir, "cap_newer.jpg").apply {
            writeBytes(byteArrayOf(4, 5, 6))
            setLastModified(staleTime)
        }
        try {
            PortalBridgeProvider.retainActiveCapturePaths(listOf(pinned.absolutePath))
            PortalBridgeProvider.retainActiveCapturePaths(listOf(pinned.absolutePath))
            PortalBridgeProvider.pruneOldCapturesSync(dir, maxFiles = 1)
            assertTrue("Pinned file must survive prune", pinned.exists())
            assertTrue(newer.exists())

            PortalBridgeProvider.releaseActiveCapturePaths(listOf(pinned.absolutePath))
            PortalBridgeProvider.pruneOldCapturesSync(dir, maxFiles = 1)
            assertTrue("Pinned file with refCount=1 must still survive prune", pinned.exists())

            PortalBridgeProvider.releaseActiveCapturePaths(listOf(pinned.absolutePath))
            PortalBridgeProvider.pruneOldCapturesSync(dir, maxFiles = 1)
            assertFalse("Unpinned stale file should be pruned", pinned.exists())
        } finally {
            PortalBridgeProvider.clearPinnedCapturePathsForTest()
        }
    }
}
