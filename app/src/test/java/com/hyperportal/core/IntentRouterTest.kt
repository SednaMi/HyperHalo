package com.hyperportal.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentRouterTest {

    @Test
    fun matchLocal_prioritizesTaobaoOnTaobaoCode() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "复制这段口令￥Ab12Cd34Ef￥打开")
        )
        assertTrue(matches.isNotEmpty())
        assertEquals("taobao", matches.first().rule.id)
    }

    @Test
    fun matchLocal_prioritizesJdOnJdLink() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "https://3.cn/12345 京东口令")
        )
        assertTrue(matches.any { it.rule.id == "jd" && it.confidence >= 0.99f })
        assertEquals("jd", matches.first().rule.id)
    }

    @Test
    fun matchLocal_prioritizesBrowserOnGenericUrl() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "看看这篇文章 https://example.com/post/1")
        )
        assertTrue(matches.first().rule.id in setOf("quark", "chrome", "browser"))
    }

    @Test
    fun matchLocal_prioritizesNavigationOnAddressHint() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "晚上在深圳市民中心见面")
        )
        val topIds = matches.take(3).map { it.rule.id }
        assertTrue("amap" in topIds || "baidumap" in topIds)
    }

    @Test
    fun matchLocal_includesGeminiForTextAndImage() {
        val textMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "帮我总结这段会议记录")
        )
        assertEquals("gemini", textMatches.first().rule.id)

        val imageMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/sample.jpg")
        )
        assertTrue(imageMatches.all { it.rule.supportsImage })
        assertTrue(imageMatches.take(2).any { it.rule.id == "gemini" })
        assertTrue(imageMatches.any { it.rule.id == "wechat" })
    }

    @Test
    fun matchLocal_onlyInstalledFiltersOutMissingPackages() {
        val installedSubset = setOf(
            "com.google.android.apps.bard",
            "com.autonavi.minimap"
        )
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "导航去坂田万科广场"),
            installedPackages = installedSubset,
            onlyInstalled = true
        )
        assertFalse(matches.any { it.rule.id == "baidumap" })
        assertTrue(matches.any { it.rule.id == "amap" })
        assertTrue(matches.any { it.rule.id == "gemini" })
    }

    @Test
    fun mergeAiResult_promotesRecommendedRulesAndRefinedEntity() {
        val payload = PortalPayload(type = PayloadType.TEXT, text = "公司在坂田万科，先去公司再去市民中心")
        val local = IntentRouter.matchLocal(payload)
        val card = AiActionCard(
            intent = "navigation",
            entity = "坂田万科",
            summary = "优先导航去坂田万科",
            recommendedRuleIds = listOf("amap", "baidumap")
        )
        val merged = IntentRouter.mergeAiResult(local, card)
        assertEquals("amap", merged[0].rule.id)
        assertEquals("坂田万科", merged[0].queryText)
    }

    @Test
    fun buildTargetUri_encodesChineseQuerySafely() {
        val amap = IntentRouter.builtInRules.first { it.id == "amap" }
        val uri = IntentRouter.buildTargetUri(amap, "坂田 万科")
        assertTrue(uri.startsWith("androidamap://poi?sourceApplication=HyperPortal&keywords="))
        assertTrue(uri.contains("%20"))
    }

    @Test
    fun builtInRules_includeNeteaseCoolapkPiliplusDianpingRikkahub() {
        val ids = IntentRouter.builtInRules.map { it.id }.toSet()
        assertTrue("netease" in ids)
        assertTrue("coolapk" in ids)
        assertTrue("piliplus" in ids)
        assertTrue("dianping" in ids)
        assertTrue("rikkahub" in ids)

        val netease = IntentRouter.builtInRules.first { it.id == "netease" }
        assertEquals("orpheus://nm/search/result?keyword=%E6%99%B4%E5%A4%A9", IntentRouter.buildTargetUri(netease, "晴天"))

        val taobao = IntentRouter.builtInRules.first { it.id == "taobao" }
        assertEquals("https://s.m.taobao.com/h5?q=%E8%80%B3%E6%9C%BA", IntentRouter.buildTargetUri(taobao, "耳机"))
    }

    @Test
    fun matchLocal_prioritizesAmapOnMallMeetup() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "晚上 7 点在深圳湾万象城 L2 碰面")
        )
        assertTrue(matches.take(3).any { it.rule.id == "amap" })
    }

    @Test
    fun matchLocal_returnsAllInstalledMatchingAppsWithout16Cap() {
        val installedAll = IntentRouter.builtInRules.map { it.packageName }.toSet()
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "晴天"),
            installedPackages = installedAll,
            onlyInstalled = true
        )
        assertTrue(matches.size > 16)
        assertTrue(matches.any { it.rule.id == "amap" })
        assertTrue(matches.any { it.rule.id == "taobao" })
        assertTrue(matches.any { it.rule.id == "jd" })
        assertTrue(matches.any { it.rule.id == "netease" })
    }

    @Test
    fun matchLocal_includesGalleryForImageAndGifAndExcludesForText() {
        val imageMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/sample.png")
        )
        assertEquals("gallery", imageMatches.first().rule.id)

        val gifMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.GIF, imagePath = "/tmp/sample.gif")
        )
        assertEquals("gallery", gifMatches.first().rule.id)

        val textMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "你好")
        )
        assertTrue(textMatches.none { it.rule.id == "gallery" })
    }
}
