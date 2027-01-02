package com.hyperhalo.xposed

import com.hyperhalo.core.PortalSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceGuardTest {

    @Test
    fun `pre-extract stationary delay is within 100 to 140 ms`() {
        assertTrue(
            "PRE_EXTRACT_DELAY_MS=${ContentCaptureHook.PRE_EXTRACT_DELAY_MS} must be in 100..140",
            ContentCaptureHook.PRE_EXTRACT_DELAY_MS in 100L..140L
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

    @Test
    fun `SystemServerHook hasNewlyAppearedDismissiblePopup requires fresh baseline and focusable popup`() {
        val baseWin = SystemServerHook.AppWindowCandidate(identityHash = 10, type = 1, flags = 0)
        val preExistingDialog = SystemServerHook.AppWindowCandidate(identityHash = 20, type = 2, flags = 0)
        val preExistingPanel = SystemServerHook.AppWindowCandidate(identityHash = 21, type = 1000, flags = 0)
        val newMediaSubWin = SystemServerHook.AppWindowCandidate(identityHash = 30, type = 1001, flags = 0)
        val newNonFocusablePanel = SystemServerHook.AppWindowCandidate(identityHash = 31, type = 1000, flags = 0x8)
        val newFocusablePanel = SystemServerHook.AppWindowCandidate(identityHash = 32, type = 1000, flags = 0)
        val newFocusableDialog = SystemServerHook.AppWindowCandidate(identityHash = 33, type = 2, flags = 0)
        val newAttachedDialog = SystemServerHook.AppWindowCandidate(identityHash = 34, type = 1003, flags = 0)

        // No baseline -> never dismiss
        assertFalse(
            SystemServerHook.hasNewlyAppearedDismissiblePopup(
                listOf(baseWin, newFocusableDialog),
                baselineWindowHashes = setOf(10),
                hasFreshBaseline = false
            )
        )
        // Pre-existing dialogs/panels -> never dismiss
        assertFalse(
            SystemServerHook.hasNewlyAppearedDismissiblePopup(
                listOf(baseWin, preExistingDialog, preExistingPanel),
                baselineWindowHashes = setOf(10, 20, 21),
                hasFreshBaseline = true
            )
        )
        // Newly appeared media sub-window or non-focusable panel -> never dismiss
        assertFalse(
            SystemServerHook.hasNewlyAppearedDismissiblePopup(
                listOf(baseWin, newMediaSubWin, newNonFocusablePanel),
                baselineWindowHashes = setOf(10),
                hasFreshBaseline = true
            )
        )
        // Newly appeared focusable popup/dialog with baseline base activity -> allow dismiss
        assertTrue(
            SystemServerHook.hasNewlyAppearedDismissiblePopup(
                listOf(baseWin, newFocusablePanel),
                baselineWindowHashes = setOf(10),
                hasFreshBaseline = true,
                focusedWindowHash = newFocusablePanel.identityHash
            )
        )
        assertTrue(
            SystemServerHook.hasNewlyAppearedDismissiblePopup(
                listOf(baseWin, newFocusableDialog),
                baselineWindowHashes = setOf(10),
                hasFreshBaseline = true,
                focusedWindowHash = newFocusableDialog.identityHash
            )
        )
        assertTrue(
            SystemServerHook.hasNewlyAppearedDismissiblePopup(
                listOf(baseWin, newAttachedDialog),
                baselineWindowHashes = setOf(10),
                hasFreshBaseline = true,
                focusedWindowHash = newAttachedDialog.identityHash
            )
        )
    }

    @Test
    fun `SystemServerHook isAllowedHostRelayMethod allows only host capture bridge methods`() {
        assertTrue(SystemServerHook.isAllowedHostRelayMethod("register_host_messenger"))
        assertTrue(SystemServerHook.isAllowedHostRelayMethod("collect_item"))
        assertTrue(SystemServerHook.isAllowedHostRelayMethod("alloc_capture"))
        assertTrue(SystemServerHook.isAllowedHostRelayMethod("open_portal"))
        assertTrue(SystemServerHook.isAllowedHostRelayMethod("begin_recent_media"))
        assertTrue(SystemServerHook.isAllowedHostRelayMethod("abort_recent_media"))
        assertTrue(SystemServerHook.isAllowedHostRelayMethod("clear_recent_media"))
        assertTrue(SystemServerHook.isAllowedHostRelayMethod("cache_recent_media"))
        assertTrue(SystemServerHook.isAllowedHostRelayMethod("barometer_direct_capture_miss"))

        assertFalse(SystemServerHook.isAllowedHostRelayMethod("barometer_press_feedback"))
        assertFalse(SystemServerHook.isAllowedHostRelayMethod("barometer_press_cancel"))
        assertFalse(SystemServerHook.isAllowedHostRelayMethod("cleanup_temp_media"))
        assertFalse(SystemServerHook.isAllowedHostRelayMethod("native_sidebar_shown"))
        assertFalse(SystemServerHook.isAllowedHostRelayMethod("open_transfer_station"))
        assertFalse(SystemServerHook.isAllowedHostRelayMethod("unknown"))
        assertFalse(SystemServerHook.isAllowedHostRelayMethod(null))
    }

    @Test
    fun `ContentCaptureHook direct capture dedup suppresses racing long-press and duplicate triggers`() {
        assertTrue(
            shouldSuppressDuplicateDirectCapture(
                lastOpenPortalAtMs = 5000L,
                lastOpenPortalX = 400f,
                lastOpenPortalY = 900f,
                nowMs = 5200L,
                tapX = 420f,
                tapY = 915f,
                maxDistPx = 192f
            )
        )
        assertFalse(
            shouldSuppressDuplicateDirectCapture(
                lastOpenPortalAtMs = 5000L,
                lastOpenPortalX = 400f,
                lastOpenPortalY = 900f,
                nowMs = 5600L,
                tapX = 410f,
                tapY = 910f,
                maxDistPx = 192f
            )
        )
        assertFalse(
            shouldSuppressDuplicateDirectCapture(
                lastOpenPortalAtMs = 5000L,
                lastOpenPortalX = 400f,
                lastOpenPortalY = 900f,
                nowMs = 5200L,
                tapX = 800f,
                tapY = 1400f,
                maxDistPx = 192f
            )
        )
        assertTrue(isWithinRecentDirectCaptureWindow(5000L, 5300L))
        assertFalse(isWithinRecentDirectCaptureWindow(5000L, 5800L))
        assertFalse(isWithinRecentDirectCaptureWindow(0L, 5300L))
        assertEquals(10_000, SystemServerHook.BAROMETER_SAMPLING_PERIOD_US)
        assertTrue(com.hyperhalo.core.PortalBridgeProvider.isOnDemandAnimatedPackage("com.tencent.tim"))
        assertFalse(com.hyperhalo.core.PortalBridgeProvider.isOnDemandAnimatedPackage("com.tencent.mobileqq"))
    }

    @Test
    fun `ContentCaptureHook isAuthorityBlockedError detects HMA hidden authority errors`() {
        assertTrue(
            isAuthorityBlockedError(
                IllegalArgumentException("Unknown authority io.github.sednami.hyperhalo.bridge")
            )
        )
        assertTrue(isAuthorityBlockedError(SecurityException("Permission Denial")))
        assertFalse(isAuthorityBlockedError(IllegalArgumentException("invalid width")))
        assertFalse(isAuthorityBlockedError(IllegalStateException("disconnected")))
    }

    @Test
    fun `ContentCaptureHook isDecorativeImageResourceName skips background and overlay image ids`() {
        assertTrue(isDecorativeImageResourceName("chatting_bg_iv"))
        assertTrue(isDecorativeImageResourceName("wallpaper_view"))
        assertTrue(isDecorativeImageResourceName("swipe_back_shadow"))
        assertTrue(isDecorativeImageResourceName("ic_mask"))
        assertTrue(isDecorativeImageResourceName("bg"))
        assertFalse(isDecorativeImageResourceName("chatting_content_iv"))
        assertFalse(isDecorativeImageResourceName("photo_view"))
        assertFalse(isDecorativeImageResourceName("avatar_img"))
        assertFalse(isDecorativeImageResourceName(null))
    }

    @Test
    fun `ContentCaptureHook isLargeContainerBounds detects near-fullscreen containers`() {
        assertTrue(isLargeContainerBounds(1120, 1950, 1120, 2436))
        assertTrue(isLargeContainerBounds(1000, 1600, 1120, 2436))
        assertFalse(isLargeContainerBounds(420, 420, 1120, 2436))
        assertFalse(isLargeContainerBounds(900, 500, 1120, 2436))
    }

    @Test
    fun `PortalOverlayController isOversizedContainerRect rejects tall full-width frames`() {
        assertTrue(
            com.hyperhalo.overlay.PortalOverlayController.isOversizedContainerRect(
                rawW = 1120,
                rawH = 1950,
                screenW = 1120,
                screenH = 2436,
                edgeMarginPx = 6
            )
        )
        assertTrue(
            com.hyperhalo.overlay.PortalOverlayController.isOversizedContainerRect(
                rawW = 1040,
                rawH = 1700,
                screenW = 1120,
                screenH = 2436,
                edgeMarginPx = 6
            )
        )
        assertFalse(
            com.hyperhalo.overlay.PortalOverlayController.isOversizedContainerRect(
                rawW = 950,
                rawH = 600,
                screenW = 1120,
                screenH = 2436,
                edgeMarginPx = 6
            )
        )
        assertFalse(
            com.hyperhalo.overlay.PortalOverlayController.isOversizedContainerRect(
                rawW = 400,
                rawH = 1800,
                screenW = 1120,
                screenH = 2436,
                edgeMarginPx = 6
            )
        )
    }

    @Test
    fun `isCustomContentImageViewClassName recognizes WeChat QImageView hierarchy only`() {
        assertTrue(isCustomContentImageViewClassName("com.tencent.mm.ui.widget.QImageView"))
        assertTrue(isCustomContentImageViewClassName("com.tencent.mm.memory.ui.QPictureView"))
        assertTrue(isCustomContentImageViewClassName("com.tencent.mm.ui.widget.QFadeImageView"))
        assertTrue(isCustomContentImageViewClassName("com.tencent.mm.plugin.sns.ui.TagImageView"))
        assertTrue(isCustomContentImageViewClassName("com.tencent.mm.plugin.sns.ui.MaskImageView"))
        assertTrue(isCustomContentImageViewClassName("com.tencent.mm.plugin.sns.ui.CornerMaskImageView"))
        assertFalse(isCustomContentImageViewClassName("android.widget.TextView"))
        assertFalse(isCustomContentImageViewClassName("android.widget.FrameLayout"))
        assertFalse(isCustomContentImageViewClassName("com.tencent.mm.plugin.sns.ui.MaskImageWithLivePhotoTagView"))
    }

    @Test
    fun `isDecorativeImageClassName allows WeChat mask image widgets and skips generic overlays`() {
        assertFalse(isDecorativeImageClassName("com.tencent.mm.plugin.sns.ui.MaskImageView"))
        assertFalse(isDecorativeImageClassName("com.tencent.mm.plugin.sns.ui.CornerMaskImageView"))
        assertFalse(isDecorativeImageClassName("com.tencent.mm.plugin.sns.ui.AsyncMaskImageView"))
        assertTrue(isDecorativeImageClassName("com.example.GradientMaskView"))
        assertTrue(isDecorativeImageClassName("com.example.ScrimOverlayView"))
        assertTrue(isDecorativeImageClassName("com.example.ShadowImageView"))
        assertTrue(isDecorativeImageClassName("com.example.BackgroundImageView"))
    }

    @Test
    fun `isDecorativeImageResourceName respects allowMaskToken without weakening bg filter`() {
        assertFalse(isDecorativeImageResourceName("mask_img", allowMaskToken = true))
        assertTrue(isDecorativeImageResourceName("ic_mask"))
        assertTrue(isDecorativeImageResourceName("chatting_bg_iv", allowMaskToken = true))
        assertTrue(isDecorativeImageResourceName("chatting_bg_iv", allowMaskToken = false))
    }

    @Test
    fun `isImageAccessibilityDescription matches image index labels only`() {
        assertTrue(isImageAccessibilityDescription("图片第1张共9张"))
        assertTrue(isImageAccessibilityDescription("图片第4张共9张"))
        assertTrue(isImageAccessibilityDescription("图片，第2张，共9张"))
        assertTrue(isImageAccessibilityDescription("图片"))
        assertFalse(isImageAccessibilityDescription("图片第1张共9张很好看"))
        assertFalse(isImageAccessibilityDescription("今天天气不错"))
        assertFalse(isImageAccessibilityDescription(null))
        assertFalse(isImageAccessibilityDescription(""))
    }

    @Test
    fun `isAllowedLongPressViewGroupClassName permits X Compose CoolApk XHS and WeChat hosts only`() {
        assertTrue(isAllowedLongPressViewGroupClassName("androidx.compose.ui.platform.ComposeView", "com.twitter.android"))
        assertTrue(isAllowedLongPressViewGroupClassName("androidx.compose.ui.platform.AndroidComposeView", "com.twitter.android"))
        assertTrue(isAllowedLongPressViewGroupClassName("com.x.media.playback.videooutput.VideoOutputSurfaceHost", "com.twitter.android"))
        assertTrue(isAllowedLongPressViewGroupClassName("androidx.media3.ui.PlayerView", "com.twitter.android"))
        assertFalse(isAllowedLongPressViewGroupClassName("android.widget.LinearLayout", "com.twitter.android"))

        assertTrue(isAllowedLongPressViewGroupClassName("androidx.compose.ui.platform.AndroidComposeView", "com.coolapk.market"))
        assertTrue(isAllowedLongPressViewGroupClassName("com.xingin.xhs.player.RedPlayerView", "com.xingin.xhs"))
        assertTrue(isAllowedLongPressViewGroupClassName("com.tencent.mm.plugin.sns.ui.FlexibleLivePhotoView", "com.tencent.mm"))
        assertFalse(isAllowedLongPressViewGroupClassName("androidx.compose.ui.platform.AndroidComposeView", "com.ss.android.ugc.aweme"))
        assertFalse(isAllowedLongPressViewGroupClassName("android.widget.FrameLayout", "com.xingin.xhs"))
    }

    @Test
    fun `isDedicatedEmojiViewClassName matches dedicated WeChat emoji views`() {
        assertTrue(isDedicatedEmojiViewClassName("com.tencent.mm.plugin.gif.MMAnimateView"))
        assertTrue(isDedicatedEmojiViewClassName("com.tencent.mm.ui.chatting.viewitems.ChattingEmojiView"))
        assertTrue(isDedicatedEmojiViewClassName("com.tencent.mm.emoji.view.EmojiStatusView"))
        assertTrue(isDedicatedEmojiViewClassName("com.tencent.mm.emoji.view.BaseEmojiView"))
        assertFalse(isDedicatedEmojiViewClassName("com.tencent.mm.ui.widget.QImageView"))
        assertFalse(isDedicatedEmojiViewClassName("com.ss.android.ugc.aweme.feed.widget.FeedImageView"))
    }

    @Test
    fun `mergeHitCandidates reserves slot 1 for liveHits when prioritizeLiveSlot is enabled`() {
        val images = listOf("img0", "img1", "img2", "img3", "img4", "img5")
        val lives = listOf("live0", "live1")
        val smalls = listOf("small0")
        val leaves = listOf("leaf0")

        val prioritized = mergeHitCandidates(images, lives, smalls, leaves, prioritizeLiveSlot = true)
        assertEquals(
            listOf("img0", "live0", "img1", "img2", "img3", "img4", "img5", "live1", "small0", "leaf0"),
            prioritized
        )

        val normal = mergeHitCandidates(images, lives, smalls, leaves, prioritizeLiveSlot = false)
        assertEquals(
            listOf("img0", "img1", "img2", "img3", "img4", "img5", "live0", "live1", "small0", "leaf0"),
            normal
        )
    }

    @Test
    fun `PortalContentFilter view-aware isVideoEdgeSpeedZone unblocks Douyin comments and photo slides`() {
        val douyin = "com.ss.android.ugc.aweme"
        val bili = "tv.danmaku.bili"

        // Douyin fullscreen video feed edge -> still blocked for 2x speed-up gesture
        assertTrue(
            com.hyperhalo.core.PortalContentFilter.isVideoEdgeSpeedZone(
                sourcePkg = douyin,
                touchX = 80f,
                screenWidth = 1080,
                viewWidth = 1080,
                viewHeight = 2200,
                screenHeight = 2400,
                isVideoOrFeedSurface = true
            )
        )
        // Douyin comment / multi-slide photo ImageView at screen edge -> allowed!
        assertFalse(
            com.hyperhalo.core.PortalContentFilter.isVideoEdgeSpeedZone(
                sourcePkg = douyin,
                touchX = 80f,
                screenWidth = 1080,
                viewWidth = 1080,
                viewHeight = 1440,
                screenHeight = 2400,
                isVideoOrFeedSurface = false
            )
        )
        // Douyin non-fullscreen video thumbnail at screen edge -> allowed!
        assertFalse(
            com.hyperhalo.core.PortalContentFilter.isVideoEdgeSpeedZone(
                sourcePkg = douyin,
                touchX = 80f,
                screenWidth = 1080,
                viewWidth = 520,
                viewHeight = 700,
                screenHeight = 2400,
                isVideoOrFeedSurface = true
            )
        )
        // Bilibili fullscreen video edge -> still blocked; small comment image -> allowed
        assertTrue(
            com.hyperhalo.core.PortalContentFilter.isVideoEdgeSpeedZone(
                sourcePkg = bili,
                touchX = 950f,
                screenWidth = 1080,
                viewWidth = 1080,
                viewHeight = 2000,
                screenHeight = 2400,
                isVideoOrFeedSurface = true
            )
        )
        assertFalse(
            com.hyperhalo.core.PortalContentFilter.isVideoEdgeSpeedZone(
                sourcePkg = bili,
                touchX = 950f,
                screenWidth = 1080,
                viewWidth = 300,
                viewHeight = 300,
                screenHeight = 2400,
                isVideoOrFeedSurface = false
            )
        )
    }

    @Test
    fun `X stationary hold timeout beats X native Compose blur at 260ms and enables charging halo`() {
        assertEquals(260L, resolveXHoldTimeoutMs(680L))
        assertEquals(260L, resolveXHoldTimeoutMs(400L))
        assertEquals(260L, resolveXHoldTimeoutMs(350L))
        assertEquals(220L, resolveXHoldTimeoutMs(220L))
        assertEquals(150L, resolveXHoldTimeoutMs(50L))
        assertTrue(X_STATIONARY_HOLD_MAX_MS <= 260L)

        assertTrue(resolveXRequireCharge(isXPkg = true, isStationaryHold = true))
        assertFalse(resolveXRequireCharge(isXPkg = true, isStationaryHold = false))
        assertFalse(resolveXRequireCharge(isXPkg = false, isStationaryHold = true))
    }

    @Test
    fun `resolveInflightPreExtractWaitMs caps drag wait at 180ms for instant lifted card`() {
        assertEquals(180L, resolveInflightPreExtractWaitMs(isLivePkg = true, isXPkg = false))
        assertEquals(180L, resolveInflightPreExtractWaitMs(isLivePkg = false, isXPkg = true))
        assertEquals(180L, resolveInflightPreExtractWaitMs(isLivePkg = false, isXPkg = false))
    }

    @Test
    fun `Douyin idx 0 loaded static miss does not skip liveHits slot 1 while still blocking animated leaks`() {
        // When idx=0 is static image and idx=1 is a live-photo player view in Douyin,
        // do NOT break at idx=0 so LivePhotoExtractor runs on idx=1.
        assertFalse(
            shouldBreakAfterIdx0StaticMiss(
                isLivePkg = true,
                idx = 0,
                isLoadedStatic = true,
                hasNextLiveCandidate = true
            )
        )
        // But block AnimatedMediaExtractor on idx >= 1 so Douyin's 156x156 shield GIF can never leak.
        assertTrue(shouldSkipAnimatedOnFallbackView(blockAnimatedAfterIdx0Static = true, idx = 1))
        assertTrue(shouldSkipAnimatedOnFallbackView(blockAnimatedAfterIdx0Static = true, idx = 2))
        assertFalse(shouldSkipAnimatedOnFallbackView(blockAnimatedAfterIdx0Static = true, idx = 0))
        assertFalse(shouldSkipAnimatedOnFallbackView(blockAnimatedAfterIdx0Static = false, idx = 1))

        // If there is no live candidate at idx=1 (or not a live pkg), break immediately at idx=0.
        assertTrue(
            shouldBreakAfterIdx0StaticMiss(
                isLivePkg = true,
                idx = 0,
                isLoadedStatic = true,
                hasNextLiveCandidate = false
            )
        )
        assertTrue(
            shouldBreakAfterIdx0StaticMiss(
                isLivePkg = false,
                idx = 0,
                isLoadedStatic = true,
                hasNextLiveCandidate = true
            )
        )
    }

    @Test
    fun `PortalOverlayController shouldUpgradeSessionMatch enforces sourcePkg and touch proximity`() {
        val fn = com.hyperhalo.overlay.PortalOverlayController.Companion::shouldUpgradeSessionMatch
        assertTrue(fn("com.xingin.xhs", 500f, 800f, "com.xingin.xhs", 520f, 815f, 200f))
        assertTrue(fn("com.xingin.xhs", 500f, 800f, "com.xingin.xhs", -1f, -1f, 200f))
        assertTrue(fn("com.xingin.xhs", -1f, -1f, "com.xingin.xhs", 520f, 815f, 200f))
        assertFalse(fn("com.xingin.xhs", 500f, 800f, "com.xingin.xhs", 900f, 1200f, 200f))
        assertFalse(fn("com.xingin.xhs", 500f, 800f, "com.ss.android.ugc.aweme", 500f, 800f, 200f))
        assertFalse(fn("", 500f, 800f, "", 500f, 800f, 200f))
    }

    @Test
    fun `CoolApk confirmed animated GIF prioritizes AnimatedMediaExtractor over LivePhotoExtractor`() {
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedDrawableClassName("com.bumptech.glide.load.resource.gif.GifDrawable"))
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedDrawableClassName("android.graphics.drawable.AnimatedImageDrawable"))
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedDrawableClassName("com.facebook.fresco.animation.drawable.AnimatedDrawable2"))
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedDrawableClassName("com.example.MovieDrawable"))
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedDrawableClassName("com.tencent.mm.plugin.gif.MMGIFDrawable"))
        assertTrue(AnimatedMediaExtractor.isConfirmedAnimatedDrawableClassName("android.graphics.drawable.Animatable2"))

        assertFalse(AnimatedMediaExtractor.isConfirmedAnimatedDrawableClassName("android.graphics.drawable.AnimatedVectorDrawable"))
        assertFalse(AnimatedMediaExtractor.isConfirmedAnimatedDrawableClassName("android.graphics.drawable.BitmapDrawable"))
        assertFalse(AnimatedMediaExtractor.isConfirmedAnimatedDrawableClassName("com.example.LoadingDrawable"))

        assertTrue(shouldPrioritizeAnimatedBeforeLive(isDedicatedEmoji = false, isConfirmedAnimatedDrawable = true))
        assertTrue(shouldPrioritizeAnimatedBeforeLive(isDedicatedEmoji = true, isConfirmedAnimatedDrawable = false))
        assertFalse(shouldPrioritizeAnimatedBeforeLive(isDedicatedEmoji = false, isConfirmedAnimatedDrawable = false))
    }

    @Test
    fun `MiuiContentExtensionHook dispatches async for on-demand animated packages even without bitmap`() {
        assertTrue(MiuiContentExtensionHook.shouldDispatchTaplusImageAsync(takeover = true, hasValidBitmap = false, sourcePkg = "com.xingin.xhs"))
        assertTrue(MiuiContentExtensionHook.shouldDispatchTaplusImageAsync(takeover = true, hasValidBitmap = false, sourcePkg = "com.twitter.android"))
        assertTrue(MiuiContentExtensionHook.shouldDispatchTaplusImageAsync(takeover = true, hasValidBitmap = true, sourcePkg = "com.example.other"))
        assertFalse(MiuiContentExtensionHook.shouldDispatchTaplusImageAsync(takeover = false, hasValidBitmap = false, sourcePkg = "com.xingin.xhs"))
        assertFalse(MiuiContentExtensionHook.shouldDispatchTaplusImageAsync(takeover = true, hasValidBitmap = false, sourcePkg = "com.example.other"))
    }

    @Test
    fun `Douyin small comment or sticker view blocks idx 1 fallback while main content slides remain allowed`() {
        val douyin = "com.ss.android.ugc.aweme"
        val density = 3.0f

        // Small sticker (160dp x 160dp = 480px) -> NEVER fall through to idx=1 background feed TextureView
        assertTrue(
            shouldBlockDouyinFallbackToIdx1(
                hostPkg = douyin,
                idx = 0,
                viewWidth = 480,
                viewHeight = 480,
                density = density,
                inCommentContainer = false
            )
        )
        // Larger image inside a comment bottom-sheet container -> NEVER fall through to idx=1
        assertTrue(
            shouldBlockDouyinFallbackToIdx1(
                hostPkg = douyin,
                idx = 0,
                viewWidth = 900,
                viewHeight = 900,
                density = density,
                inCommentContainer = true
            )
        )
        // Douyin main content slide (360dp x 480dp = 1080x1440px, NOT in comment container) -> allowed!
        assertFalse(
            shouldBlockDouyinFallbackToIdx1(
                hostPkg = douyin,
                idx = 0,
                viewWidth = 1080,
                viewHeight = 1440,
                density = density,
                inCommentContainer = false
            )
        )
        // Non-Douyin apps are unaffected
        assertFalse(
            shouldBlockDouyinFallbackToIdx1(
                hostPkg = "com.xingin.xhs",
                idx = 0,
                viewWidth = 300,
                viewHeight = 300,
                density = density,
                inCommentContainer = true
            )
        )

        // Comment container class / resource entry name classifier
        assertTrue(isDouyinCommentContainerClassOrResName("com.ss.android.ugc.aweme.comment.ui.CommentListFragment"))
        assertTrue(isDouyinCommentContainerClassOrResName("comment_bottom_sheet_root"))
        assertTrue(isDouyinCommentContainerClassOrResName("emoji_sticker_container"))
        assertTrue(isDouyinCommentContainerClassOrResName("com.bytedance.dux.sheet.DuxBottomSheetDialog"))
        assertFalse(isDouyinCommentContainerClassOrResName("com.ss.android.ugc.aweme.feed.widget.FeedSwipeRefreshLayout"))

        // AssembleScaleView is recognized as an extractable custom content image view & not decorative
        assertTrue(isCustomContentImageViewClassName("com.ss.android.ugc.aweme.feed.widget.AssembleScaleView"))
        assertFalse(isDecorativeImageClassName("com.ss.android.ugc.aweme.feed.widget.AssembleScaleView"))
    }

    @Test
    fun `Douyin comment fallback allows compatible same-container TextureView but blocks oversized background player`() {
        val douyin = "com.ss.android.ugc.aweme"
        // Compatible comment TextureView inside same comment item -> allowed
        assertFalse(
            shouldBlockDouyinFallbackToIdx1(
                hostPkg = douyin,
                idx = 0,
                viewWidth = 360,
                viewHeight = 480,
                density = 3.0f,
                inCommentContainer = true,
                nextViewWidth = 360,
                nextViewHeight = 480,
                nextInSameCommentContainer = true,
                screenWidth = 1080,
                screenHeight = 2400
            )
        )
        // Oversized fullscreen background feed player -> still blocked!
        assertTrue(
            shouldBlockDouyinFallbackToIdx1(
                hostPkg = douyin,
                idx = 0,
                viewWidth = 360,
                viewHeight = 480,
                density = 3.0f,
                inCommentContainer = true,
                nextViewWidth = 1080,
                nextViewHeight = 2400,
                nextInSameCommentContainer = true,
                screenWidth = 1080,
                screenHeight = 2400
            )
        )
        // WeChat generic LivePhoto / FlexibleVideoView containers allowed
        assertTrue(isAllowedLongPressViewGroupClassName("com.tencent.mm.plugin.sns.ui.SnsLivePhotoLayout", "com.tencent.mm"))
        assertTrue(isAllowedLongPressViewGroupClassName("com.tencent.mm.plugin.sns.ui.FlexibleVideoView", "com.tencent.mm"))
    }
}
