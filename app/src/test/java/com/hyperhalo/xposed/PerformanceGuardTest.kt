package com.hyperhalo.xposed

import com.hyperhalo.core.PortalSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceGuardTest {

    @Test
    fun `pre-extract stationary delay is within 180 to 200 ms`() {
        assertTrue(
            "PRE_EXTRACT_DELAY_MS=${ContentCaptureHook.PRE_EXTRACT_DELAY_MS} must be in 180..200",
            ContentCaptureHook.PRE_EXTRACT_DELAY_MS in 180L..200L
        )
    }

    @Test
    fun `extractPackageNameFromArg resolves supported shapes without calling toString`() {
        class GetterHolder {
            @Suppress("unused")
            fun getPackageName(): String = "io.github.sednami.hyperhalo"
        }

        class NameFieldHolder {
            @Suppress("unused")
            private val mName: String = "com.example.named"
        }

        class InnerPkg {
            @Suppress("unused")
            fun getPackageName(): String = "com.example.inner"
        }

        class PkgFieldHolder {
            @Suppress("unused")
            private val pkg: InnerPkg = InnerPkg()
        }

        class ExplodingToString {
            override fun toString(): String {
                throw AssertionError("toString() must not be called in hot AppsFilter path")
            }
        }

        assertEquals("io.github.sednami.hyperhalo", SystemServerHook.extractPackageNameFromArg("io.github.sednami.hyperhalo"))
        assertEquals("io.github.sednami.hyperhalo", SystemServerHook.extractPackageNameFromArg(GetterHolder()))
        assertEquals("com.example.named", SystemServerHook.extractPackageNameFromArg(NameFieldHolder()))
        assertEquals("com.example.inner", SystemServerHook.extractPackageNameFromArg(PkgFieldHolder()))
        assertNull(SystemServerHook.extractPackageNameFromArg(ExplodingToString()))
        assertNull(SystemServerHook.extractPackageNameFromArg(42))
        assertNull(SystemServerHook.extractPackageNameFromArg(null))
    }

    @Test
    fun `ContentCaptureHook does not fall back to startService when rejected by policy`() {
        assertFalse(shouldFallbackAfterBridgeCall(ok = true, rejectedByPolicy = false))
        assertFalse(shouldFallbackAfterBridgeCall(ok = false, rejectedByPolicy = true))
        assertTrue(shouldFallbackAfterBridgeCall(ok = false, rejectedByPolicy = false))
    }

    @Test
    fun `ContentCaptureHook resolveLongPressDockSide recognizes SMART AUTO LEFT and RIGHT`() {
        assertEquals(PortalSide.LEFT, resolveLongPressDockSide("LEFT", 100f))
        assertEquals(PortalSide.RIGHT, resolveLongPressDockSide("RIGHT", -100f))
        assertEquals(PortalSide.LEFT, resolveLongPressDockSide("AUTO", -25f))
        assertEquals(PortalSide.RIGHT, resolveLongPressDockSide("AUTO", 25f))
        assertEquals(PortalSide.LEFT, resolveLongPressDockSide("SMART", -25f))
        assertEquals(PortalSide.RIGHT, resolveLongPressDockSide("SMART", 25f))
        assertEquals(PortalSide.RIGHT, resolveLongPressDockSide(null, -25f))
    }

    @Test
    fun `MiuiContentExtensionHook blacklist method matcher excludes allow prefix`() {
        assertTrue(MiuiContentExtensionHook.isBlacklistBoolQueryMethodName("isInBlacklist"))
        assertTrue(MiuiContentExtensionHook.isBlacklistBoolQueryMethodName("checkAppBlocklist"))
        assertTrue(MiuiContentExtensionHook.isBlacklistBoolQueryMethodName("isNotSupportApp"))
        assertFalse(MiuiContentExtensionHook.isBlacklistBoolQueryMethodName("allowBlacklistOverride"))
        assertFalse(MiuiContentExtensionHook.isBlacklistBoolQueryMethodName("allowInBlacklist"))
        assertFalse(MiuiContentExtensionHook.isBlacklistBoolQueryMethodName("updateBlacklist"))
    }

    @Test
    fun `WeChatScanHook computeQrDecodeSampleSize scales down oversized images`() {
        assertEquals(1, WeChatScanHook.computeQrDecodeSampleSize(1200, 900, 1600))
        assertEquals(1, WeChatScanHook.computeQrDecodeSampleSize(1600, 1600, 1600))
        assertEquals(2, WeChatScanHook.computeQrDecodeSampleSize(3200, 2400, 1600))
        assertEquals(4, WeChatScanHook.computeQrDecodeSampleSize(8000, 6000, 1600))
        assertEquals(1, WeChatScanHook.computeQrDecodeSampleSize(0, 0, 1600))
    }

    @Test
    fun `WeChatScanHook isAllowedShareCaptionActivity restricts autofill to share activities`() {
        assertTrue(WeChatScanHook.isAllowedShareCaptionActivity("com.tencent.mm.ui.tools.ShareImgUI"))
        assertTrue(WeChatScanHook.isAllowedShareCaptionActivity("com.tencent.mm.ui.transmit.SelectConversationUI"))
        assertTrue(WeChatScanHook.isAllowedShareCaptionActivity("com.tencent.mm.ui.transmit.SendAppMessageWrapperUI"))
        assertFalse(WeChatScanHook.isAllowedShareCaptionActivity("com.tencent.mm.ui.LauncherUI"))
        assertFalse(WeChatScanHook.isAllowedShareCaptionActivity("com.tencent.mm.plugin.wallet.pay.ui.WalletPayUI"))
        assertFalse(WeChatScanHook.isAllowedShareCaptionActivity(null))
    }

    @Test
    fun `SystemServerHook hasDismissibleAppPopup only allows dismiss when base activity and popup coexist`() {
        assertFalse(SystemServerHook.hasDismissibleAppPopup(emptyList()))
        assertFalse(SystemServerHook.hasDismissibleAppPopup(listOf(1)))
        assertFalse(SystemServerHook.hasDismissibleAppPopup(listOf(2)))
        assertFalse(SystemServerHook.hasDismissibleAppPopup(listOf(1000)))
        assertTrue(SystemServerHook.hasDismissibleAppPopup(listOf(1, 2)))
        assertTrue(SystemServerHook.hasDismissibleAppPopup(listOf(1, 1000)))
        assertTrue(SystemServerHook.hasDismissibleAppPopup(listOf(1, 1002, 1)))
    }
}
