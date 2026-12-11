package com.hyperportal.core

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
}
