package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TempMediaLeaseManagerTest {

    @Test
    fun dragActiveLease_blocksDeletionUntilReleasedAndHonorsPostDropExtension() {
        var nowMs = 10_000L
        val mgr = TempMediaLeaseManager(clockMs = { nowMs })
        val uri = "content://media/external/images/media/101"

        val dragToken = mgr.registerPublishedAndAcquire(
            cacheKey = "k1",
            uriString = uri,
            purpose = TempMediaLeaseManager.LeasePurpose.DRAG_ACTIVE
        )
        assertTrue(mgr.hasActiveLease(uri))
        assertEquals(Long.MAX_VALUE, mgr.effectiveRemainingMs(uri))
        // Even hours later, an active drag lease never expires or allows deletion
        nowMs += 3_600_000L
        assertFalse(mgr.tryBeginDelete(uri))

        // On accepted drop, extend 15s so receiver app can finish async import
        val release = mgr.releaseLease(dragToken, extendTtlMs = TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS)
        assertFalse(release.shouldDeleteNow)
        assertEquals(TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS, release.nextCleanupDelayMs)
        assertFalse(mgr.tryBeginDelete(uri))

        // After 15s elapses, deletion is permitted
        nowMs += TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS
        assertFalse(mgr.hasActiveLease(uri))
        assertTrue(mgr.tryBeginDelete(uri))
        mgr.finishDelete(uri, deletedOrGone = true)
        assertNull(mgr.cachedUriForKey("k1"))
    }

    @Test
    fun canceledDrag_doesNotDeleteUriStillHeldByClipboardOrShareLease() {
        var nowMs = 5_000L
        val mgr = TempMediaLeaseManager(clockMs = { nowMs })
        val uri = "content://media/external/images/media/202"

        val clipToken = mgr.registerPublishedAndAcquire(
            cacheKey = "k2",
            uriString = uri,
            purpose = TempMediaLeaseManager.LeasePurpose.CLIPBOARD
        )
        val cached = mgr.lookupCachedAndAcquire(
            cacheKey = "k2",
            purpose = TempMediaLeaseManager.LeasePurpose.DRAG_ACTIVE,
            isReadable = { true }
        )
        assertNotNull(cached)
        val dragToken = cached!!.second

        // Drag is canceled with 0ms extend -> clipboard 120s lease still protects URI
        val cancelDecision = mgr.releaseLease(dragToken, extendTtlMs = TempMediaLeaseManager.CANCELED_DROP_TTL_MS)
        assertFalse(cancelDecision.shouldDeleteNow)
        assertEquals(TempMediaLeaseManager.CLIPBOARD_TTL_MS, cancelDecision.nextCleanupDelayMs)
        assertFalse(mgr.tryBeginDelete(uri))

        // Releasing clipboard lease too allows immediate deletion
        val finalDecision = mgr.releaseLease(clipToken, extendTtlMs = 0L)
        assertTrue(finalDecision.shouldDeleteNow)
        assertNull(finalDecision.nextCleanupDelayMs)
        assertTrue(mgr.tryBeginDelete(uri))
    }

    @Test
    fun lookupCachedAndAcquire_rejectsDeletingOrUnreadableEntryAndEvictsCache() {
        var nowMs = 1_000L
        val mgr = TempMediaLeaseManager(clockMs = { nowMs })
        val uri = "content://media/external/images/media/303"

        val shareToken = mgr.registerPublishedAndAcquire(
            cacheKey = "k3",
            uriString = uri,
            purpose = TempMediaLeaseManager.LeasePurpose.SHARE,
            ttlMs = 1_000L
        )
        assertNotNull(shareToken)

        // Advance past expiry and begin deletion
        nowMs += 2_000L
        assertTrue(mgr.tryBeginDelete(uri))
        // While deletion is in flight, cache lookup must refuse to hand out the URI
        assertNull(
            mgr.lookupCachedAndAcquire(
                cacheKey = "k3",
                purpose = TempMediaLeaseManager.LeasePurpose.SHARE,
                isReadable = { true }
            )
        )
        mgr.finishDelete(uri, deletedOrGone = true)
        assertNull(mgr.cachedUriForKey("k3"))

        // Duplicate delete attempt within recentDeleted window is rejected
        assertFalse(mgr.tryBeginDelete(uri, force = true))
    }

    @Test
    fun lookupCachedAndAcquire_evictsStaleUnreadableUri() {
        val mgr = TempMediaLeaseManager(clockMs = { 1_000L })
        val uri = "content://media/external/images/media/404"
        mgr.registerPublishedAndAcquire(
            cacheKey = "k4",
            uriString = uri,
            purpose = TempMediaLeaseManager.LeasePurpose.SHARE
        )
        val hit = mgr.lookupCachedAndAcquire(
            cacheKey = "k4",
            purpose = TempMediaLeaseManager.LeasePurpose.SHARE,
            isReadable = { false }
        )
        assertNull(hit)
        assertNull(mgr.cachedUriForKey("k4"))
    }

    @Test
    fun releaseLeaseWithExtend_doesNotResurrectDeletingOrDeletedOrReleasedUri() {
        var nowMs = 1_000L
        val mgr = TempMediaLeaseManager(clockMs = { nowMs })
        val uri = "content://media/external/images/media/505"
        val token = mgr.registerPublishedAndAcquire(
            cacheKey = "k5",
            uriString = uri,
            purpose = TempMediaLeaseManager.LeasePurpose.DRAG_ACTIVE
        )

        // Release without extension -> eligible for deletion
        assertTrue(mgr.releaseLease(token, extendTtlMs = 0L).shouldDeleteNow)
        // Re-releasing an already-released token with extendTtlMs must NOT recreate a lease
        val lateExtend = mgr.releaseLease(token, extendTtlMs = TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS)
        assertFalse(mgr.hasActiveLease(uri))
        assertNull(lateExtend.nextCleanupDelayMs)

        // While deletion is in flight or after finishDelete, extending must NOT resurrect
        assertTrue(mgr.tryBeginDelete(uri))
        val duringDelete = mgr.releaseLease(token, extendTtlMs = TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS)
        assertFalse(mgr.hasActiveLease(uri))
        assertNull(duringDelete.nextCleanupDelayMs)
        mgr.finishDelete(uri, deletedOrGone = true)
        val afterDelete = mgr.releaseLease(token, extendTtlMs = TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS)
        assertFalse(mgr.hasActiveLease(uri))
        assertNull(afterDelete.nextCleanupDelayMs)
    }

    @Test
    fun isSafeCustomRuleUri_blocksDangerousSchemesAndHonorsAllowTel() {
        assertFalse(HyperFreeformLauncher.isSafeCustomRuleUri("javascript:alert(1)"))
        assertFalse(HyperFreeformLauncher.isSafeCustomRuleUri("file:///data/local/tmp/x"))
        assertFalse(HyperFreeformLauncher.isSafeCustomRuleUri("content://com.hyperhalo.bridge/file/cap_1.jpg"))
        assertFalse(HyperFreeformLauncher.isSafeCustomRuleUri("intent:#Intent;end"))
        assertFalse(HyperFreeformLauncher.isSafeCustomRuleUri("sms:10086"))
        assertFalse(HyperFreeformLauncher.isSafeCustomRuleUri("package:com.hyperhalo"))
        assertFalse(HyperFreeformLauncher.isSafeCustomRuleUri("tel:10086", allowTelScheme = false))
        assertTrue(HyperFreeformLauncher.isSafeCustomRuleUri("tel:10086", allowTelScheme = true))
        assertTrue(HyperFreeformLauncher.isSafeCustomRuleUri("https://example.com/search?q=hi"))
        assertTrue(HyperFreeformLauncher.isSafeCustomRuleUri("bilibili://search?keyword=hi"))
    }

    @Test
    fun hasLeftShareTargetAfterResume_detectsExitOnlyAfterTargetResumed() {
        val ignored = setOf(
            "io.github.sednami.hyperhalo",
            "android",
            "com.android.systemui",
            "com.miui.contentextension",
            "com.miui.securitycenter"
        )
        assertFalse(hasLeftShareTargetAfterResume(emptyList(), "com.tencent.mm", ignored))
        assertFalse(
            hasLeftShareTargetAfterResume(
                listOf("com.xingin.xhs", "io.github.sednami.hyperhalo"),
                "com.tencent.mm",
                ignored
            )
        )
        assertFalse(
            hasLeftShareTargetAfterResume(
                listOf("com.xingin.xhs", "com.tencent.mm", "com.android.systemui", "io.github.sednami.hyperhalo"),
                "com.tencent.mm",
                ignored
            )
        )
        assertTrue(
            hasLeftShareTargetAfterResume(
                listOf("com.xingin.xhs", "com.tencent.mm", "com.miui.gallery"),
                "com.tencent.mm",
                ignored
            )
        )
        assertTrue(
            hasLeftShareTargetAfterResume(
                listOf("com.tencent.mm", "com.miui.home"),
                "com.tencent.mm",
                ignored
            )
        )
        assertTrue(
            hasLeftShareTargetAfterResume(
                listOf("com.xingin.xhs", "com.tencent.mm", "com.xingin.xhs"),
                "com.tencent.mm",
                ignored
            )
        )
    }
}
