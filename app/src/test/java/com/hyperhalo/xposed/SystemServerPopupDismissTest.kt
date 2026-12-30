package com.hyperhalo.xposed

import android.view.WindowManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemServerPopupDismissTest {

    private val baseActivity = SystemServerHook.AppWindowCandidate(
        identityHash = 100,
        type = WindowManager.LayoutParams.TYPE_BASE_APPLICATION,
        flags = 0
    )

    @Test
    fun preExistingAlphaZeroWindowInBaselineDoesNotTriggerBack() {
        val preExistingHud = SystemServerHook.AppWindowCandidate(
            identityHash = 200,
            type = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            flags = 0,
            isFocused = true
        )
        val result = SystemServerHook.hasNewlyAppearedDismissiblePopup(
            currentWindows = listOf(baseActivity, preExistingHud),
            baselineWindowHashes = setOf(baseActivity.identityHash, preExistingHud.identityHash),
            hasFreshBaseline = true,
            focusedWindowHash = preExistingHud.identityHash,
            targetPkg = "com.tencent.mm"
        )
        assertFalse(result)
    }

    @Test
    fun nonFocusedNewPopupWindowDoesNotTriggerBack() {
        val newPopup = SystemServerHook.AppWindowCandidate(
            identityHash = 300,
            type = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            flags = 0,
            isFocused = false
        )
        val resultNoFocus = SystemServerHook.hasNewlyAppearedDismissiblePopup(
            currentWindows = listOf(baseActivity, newPopup),
            baselineWindowHashes = setOf(baseActivity.identityHash),
            hasFreshBaseline = true,
            focusedWindowHash = baseActivity.identityHash,
            targetPkg = "com.tencent.mm"
        )
        val resultZeroFocus = SystemServerHook.hasNewlyAppearedDismissiblePopup(
            currentWindows = listOf(baseActivity, newPopup),
            baselineWindowHashes = setOf(baseActivity.identityHash),
            hasFreshBaseline = true,
            focusedWindowHash = 0,
            targetPkg = "com.tencent.mm"
        )
        assertFalse(resultNoFocus)
        assertFalse(resultZeroFocus)
    }

    @Test
    fun shortVideoAppWithNewTypeApplicationDoesNotTriggerBack() {
        val shareSheet = SystemServerHook.AppWindowCandidate(
            identityHash = 400,
            type = WindowManager.LayoutParams.TYPE_APPLICATION,
            flags = 0,
            isFocused = true
        )
        for (pkg in listOf("com.ss.android.ugc.aweme.lite", "com.smile.gifmaker")) {
            val result = SystemServerHook.hasNewlyAppearedDismissiblePopup(
                currentWindows = listOf(baseActivity, shareSheet),
                baselineWindowHashes = setOf(baseActivity.identityHash),
                hasFreshBaseline = true,
                focusedWindowHash = shareSheet.identityHash,
                targetPkg = pkg
            )
            assertFalse("Expected $pkg TYPE_APPLICATION not to trigger Back", result)
        }
    }

    @Test
    fun shortVideoAppWithFocusedApplicationPanelTriggersBack() {
        val panel = SystemServerHook.AppWindowCandidate(
            identityHash = 500,
            type = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            flags = 0,
            isFocused = true
        )
        val result = SystemServerHook.hasNewlyAppearedDismissiblePopup(
            currentWindows = listOf(baseActivity, panel),
            baselineWindowHashes = setOf(baseActivity.identityHash),
            hasFreshBaseline = true,
            focusedWindowHash = panel.identityHash,
            targetPkg = "com.ss.android.ugc.aweme.lite"
        )
        assertTrue(result)
    }

    @Test
    fun normalAppWithFocusedNewTypeApplicationOrPanelTriggersBack() {
        val appDialog = SystemServerHook.AppWindowCandidate(
            identityHash = 600,
            type = WindowManager.LayoutParams.TYPE_APPLICATION,
            flags = 0,
            isFocused = true
        )
        val panel = SystemServerHook.AppWindowCandidate(
            identityHash = 601,
            type = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            flags = 0,
            isFocused = true
        )
        assertTrue(
            SystemServerHook.hasNewlyAppearedDismissiblePopup(
                currentWindows = listOf(baseActivity, appDialog),
                baselineWindowHashes = setOf(baseActivity.identityHash),
                hasFreshBaseline = true,
                focusedWindowHash = appDialog.identityHash,
                targetPkg = "com.tencent.mm"
            )
        )
        assertTrue(
            SystemServerHook.hasNewlyAppearedDismissiblePopup(
                currentWindows = listOf(baseActivity, panel),
                baselineWindowHashes = setOf(baseActivity.identityHash),
                hasFreshBaseline = true,
                focusedWindowHash = panel.identityHash,
                targetPkg = "com.tencent.mm"
            )
        )
    }

    @Test
    fun `shouldInterceptOverlayBackKey enforces active state self-inject guard expiry and keyCode`() {
        val base = 10_000L
        assertTrue(
            SystemServerHook.shouldInterceptOverlayBackKey(
                overlayActive = true,
                updatedAtMs = base,
                nowMs = base + 500L,
                lastSelfInjectMs = 0L,
                keyCode = android.view.KeyEvent.KEYCODE_BACK
            )
        )
        // Suppress self-injected BACK within 180ms
        assertFalse(
            SystemServerHook.shouldInterceptOverlayBackKey(
                overlayActive = true,
                updatedAtMs = base,
                nowMs = base + 100L,
                lastSelfInjectMs = base + 10L,
                keyCode = android.view.KeyEvent.KEYCODE_BACK
            )
        )
        // Expire stale active state after 120s safety cap
        assertFalse(
            SystemServerHook.shouldInterceptOverlayBackKey(
                overlayActive = true,
                updatedAtMs = base,
                nowMs = base + 121_000L,
                lastSelfInjectMs = 0L,
                keyCode = android.view.KeyEvent.KEYCODE_BACK
            )
        )
        // Pass through non-BACK keys and inactive state
        assertFalse(
            SystemServerHook.shouldInterceptOverlayBackKey(
                overlayActive = true,
                updatedAtMs = base,
                nowMs = base + 500L,
                lastSelfInjectMs = 0L,
                keyCode = android.view.KeyEvent.KEYCODE_VOLUME_UP
            )
        )
        assertFalse(
            SystemServerHook.shouldInterceptOverlayBackKey(
                overlayActive = false,
                updatedAtMs = base,
                nowMs = base + 500L,
                lastSelfInjectMs = 0L,
                keyCode = android.view.KeyEvent.KEYCODE_BACK
            )
        )
    }

    @Test
    fun shouldTriggerOverlayEdgeBack_detectsInwardSwipesSymmetrically() {
        assertTrue(SystemServerHook.shouldTriggerOverlayEdgeBack(true, 10f, 900f, 120f, 920f, 84f))
        assertTrue(SystemServerHook.shouldTriggerOverlayEdgeBack(false, 1110f, 900f, 990f, 915f, 84f))
        assertFalse(SystemServerHook.shouldTriggerOverlayEdgeBack(true, 10f, 900f, 50f, 900f, 84f))
        assertFalse(SystemServerHook.shouldTriggerOverlayEdgeBack(true, 10f, 900f, 120f, 1100f, 84f))
    }

    @Test
    fun bigImageViewerHelpers_recognizeZoomClassesBoundsAndFastTimeout() {
        assertTrue(isZoomImageViewerClassName("com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView"))
        assertTrue(isZoomImageViewerClassName("com.github.chrisbanes.photoview.PhotoView"))
        assertTrue(isZoomImageViewerClassName("com.tencent.mm.ui.base.WxImageView"))
        assertTrue(isCustomContentImageViewClassName("com.github.chrisbanes.photoview.PhotoView"))
        assertFalse(isDecorativeImageClassName("com.tencent.mm.ui.base.WxImageView"))

        assertTrue(isLargeImageViewerBounds(500, 700, 1080, 2400, isZoomViewerClass = true))
        assertTrue(isLargeImageViewerBounds(800, 1000, 1080, 2400, isZoomViewerClass = false))
        assertFalse(isLargeImageViewerBounds(220, 220, 1080, 2400, isZoomViewerClass = false))

        assertTrue(resolveBigImageHoldTimeoutMs(680L) in 280L..380L)
        assertTrue(resolveBigImageHoldTimeoutMs(100L) == 280L)
    }
}
