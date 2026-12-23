package com.hyperhalo.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalContentFilterTest {

    @Test
    fun isNoisePlayerText_filtersPlayerButtonLabels() {
        assertTrue(PortalContentFilter.isNoisePlayerText("暂停视频，按钮"))
        assertTrue(PortalContentFilter.isNoisePlayerText("暂停视频"))
        assertTrue(PortalContentFilter.isNoisePlayerText("播放视频，按钮"))
        assertTrue(PortalContentFilter.isNoisePlayerText("双击点赞"))
        assertTrue(PortalContentFilter.isNoisePlayerText("倍速播放"))
        assertTrue(PortalContentFilter.isNoisePlayerText("   "))
    }

    @Test
    fun isNoisePlayerText_keepsNormalUserContent() {
        assertFalse(PortalContentFilter.isNoisePlayerText("深圳湾万象城晚上一起吃饭"))
        assertFalse(PortalContentFilter.isNoisePlayerText("帮我总结一下这段话的核心重点"))
        assertFalse(PortalContentFilter.isNoisePlayerText("https://example.com/article"))
    }

    @Test
    fun isVideoEdgeSpeedZone_detectsDouyinEdgesAndAllowsCenter() {
        val screenW = 1080
        assertTrue(PortalContentFilter.isVideoEdgeSpeedZone("com.ss.android.ugc.aweme", 80f, screenW))
        assertTrue(PortalContentFilter.isVideoEdgeSpeedZone("com.ss.android.ugc.aweme", 980f, screenW))
        assertFalse(PortalContentFilter.isVideoEdgeSpeedZone("com.ss.android.ugc.aweme", 540f, screenW))
        assertFalse(PortalContentFilter.isVideoEdgeSpeedZone("com.tencent.mm", 80f, screenW))
    }

    @Test
    fun defaultBlacklist_containsMtManager() {
        assertTrue("bin.mt.plus" in PortalContentFilter.DEFAULT_BLACKLIST)
    }

    @Test
    fun isVoiceHoldButtonText_filtersWeChatVoiceButtonsAndKeepsChatMessages() {
        assertTrue(PortalContentFilter.isVoiceHoldButtonText("按住 说话"))
        assertTrue(PortalContentFilter.isVoiceHoldButtonText("按住说话"))
        assertTrue(PortalContentFilter.isVoiceHoldButtonText("松开 结束"))
        assertTrue(PortalContentFilter.isVoiceHoldButtonText("松开 取消"))
        assertTrue(PortalContentFilter.isVoiceHoldButtonText("上滑取消"))
        assertTrue(PortalContentFilter.isVoiceHoldButtonText("按住 说话，按钮"))
        assertTrue(PortalContentFilter.isVoiceHoldButtonText("Hold to Talk"))
        assertTrue(PortalContentFilter.isVoiceHoldButtonText("Release to send"))
        assertTrue(PortalContentFilter.isNoisePlayerText("按住 说话"))
        assertTrue(PortalContentFilter.isNoisePlayerText("松开 结束"))
        assertFalse(PortalContentFilter.isVoiceHoldButtonText("请按住说话发一段语音给我"))
        assertFalse(PortalContentFilter.isNoisePlayerText("请按住说话发一段语音给我"))
    }

    @Test
    fun isNavigationActionDescription_matchesShortNavLabelsAndKeepsContent() {
        assertTrue(PortalContentFilter.isNavigationActionDescription("返回"))
        assertTrue(PortalContentFilter.isNavigationActionDescription("关闭，按钮"))
        assertTrue(PortalContentFilter.isNavigationActionDescription("搜索"))
        assertTrue(PortalContentFilter.isNavigationActionDescription("更多"))
        assertTrue(PortalContentFilter.isNavigationActionDescription("Navigate up"))
        assertTrue(PortalContentFilter.isNavigationActionDescription("Back"))
        assertTrue(PortalContentFilter.isNavigationActionDescription("Share button".take(5)))
        assertFalse(PortalContentFilter.isNavigationActionDescription("返回的时候看到一只很可爱的猫"))
        assertFalse(PortalContentFilter.isNavigationActionDescription("今天去上海出差"))
        assertFalse(PortalContentFilter.isNavigationActionDescription(null))
        assertFalse(PortalContentFilter.isNavigationActionDescription(""))
    }

    @Test
    fun isInTopOrBottomChromeBar_detectsHeaderAndFooterOnly() {
        val screenH = 2400
        val density = 3f
        assertTrue(PortalContentFilter.isInTopOrBottomChromeBar(topPx = 120, bottomPx = 280, screenHeightPx = screenH, density = density))
        assertTrue(PortalContentFilter.isInTopOrBottomChromeBar(topPx = 2200, bottomPx = 2360, screenHeightPx = screenH, density = density))
        assertFalse(PortalContentFilter.isInTopOrBottomChromeBar(topPx = 600, bottomPx = 1200, screenHeightPx = screenH, density = density))
    }
}
