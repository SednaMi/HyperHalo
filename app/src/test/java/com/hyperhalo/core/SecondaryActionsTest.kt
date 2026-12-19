package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryActionsTest {

    private fun rule(id: String, category: IntentCategory, pkg: String = "pkg.$id", scheme: String = "x://{q}") =
        RouteRule(id = id, name = id, packageName = pkg, category = category, schemeTemplate = scheme)

    private fun match(rule: RouteRule, query: String = "") =
        RouteMatch(rule = rule, queryText = query, confidence = 1f, reason = "t")

    private val textPayload = PortalPayload(type = PayloadType.TEXT, text = "北京市海淀区中关村大街1号")
    private val imagePayload = PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/a.png")
    private val wechatRule = rule("wechat", IntentCategory.SOCIAL, "com.tencent.mm", scheme = "action://share")

    @Test
    fun navigationSlotsNeverHaveSecondaryMenu() {
        val amap = match(rule("amap", IntentCategory.NAVIGATION, "com.autonavi.minimap"), "地址：北京市海淀区中关村大街1号")
        val baidu = match(rule("baidumap", IntentCategory.NAVIGATION, "com.baidu.BaiduMap"), textPayload.text)
        val didi = match(rule("didi", IntentCategory.NAVIGATION, "com.sdu.didi.psnger"), textPayload.text)

        assertTrue(SecondaryActions.resolve(amap, textPayload, null).isEmpty())
        assertTrue(SecondaryActions.resolve(baidu, textPayload, null).isEmpty())
        assertTrue(SecondaryActions.resolve(didi, textPayload, null).isEmpty())
    }

    @Test
    fun nonWeChatSlotsWithQrImageHaveNoCapsule() {
        val qrUrl = "https://example.com/a?b=1&c=2"
        val browser = match(rule("browser", IntentCategory.SEARCH, ""))
        val edge = match(rule("edge", IntentCategory.SEARCH, "com.microsoft.emmx"))
        val alipay = match(rule("alipay", IntentCategory.SEARCH, "com.eg.android.AlipayGphone"))
        val qq = match(rule("qq", IntentCategory.SOCIAL, "com.tencent.mobileqq", scheme = "action://share"))
        val amap = match(rule("amap", IntentCategory.NAVIGATION, "com.autonavi.minimap"))

        assertTrue(SecondaryActions.resolve(browser, imagePayload, qrUrl).isEmpty())
        assertTrue(SecondaryActions.resolve(edge, imagePayload, qrUrl).isEmpty())
        assertTrue(SecondaryActions.resolve(alipay, imagePayload, qrUrl).isEmpty())
        assertTrue(SecondaryActions.resolve(qq, imagePayload, qrUrl).isEmpty())
        assertTrue(SecondaryActions.resolve(amap, imagePayload, qrUrl).isEmpty())
    }

    @Test
    fun actionSlotsNeverHaveCapsule() {
        val copy = match(rule("copy", IntentCategory.SEARCH, scheme = "action://copy_text"))
        val gallery = match(rule("gallery", IntentCategory.SEARCH, scheme = "action://save_gallery"))
        val bigbang = match(rule("bigbang", IntentCategory.SEARCH, scheme = "action://big_bang"))
        val calendar = match(rule("calendar", IntentCategory.SOCIAL, scheme = "action://create_calendar_event"))

        assertTrue(SecondaryActions.resolve(copy, imagePayload, "https://a.b").isEmpty())
        assertTrue(SecondaryActions.resolve(gallery, imagePayload, "https://a.b").isEmpty())
        assertTrue(SecondaryActions.resolve(bigbang, imagePayload, "https://a.b").isEmpty())
        assertTrue(SecondaryActions.resolve(calendar, imagePayload, "https://a.b").isEmpty())
    }

    @Test
    fun wechatWithPlainTextHasNoCapsule() {
        val parent = match(wechatRule, "hello")
        assertTrue(SecondaryActions.resolve(parent, textPayload, "https://example.com").isEmpty())
    }

    @Test
    fun wechatImageWithoutQrHasNoCapsule() {
        val parent = match(wechatRule)
        assertTrue(SecondaryActions.resolve(parent, imagePayload, null).isEmpty())
        assertTrue(SecondaryActions.resolve(parent, imagePayload, "   ").isEmpty())
    }

    @Test
    fun wechatUrlOrTextQrOffersOnlyWeChatScan() {
        val parent = match(wechatRule)
        for (qrContent in listOf("https://example.com/a?b=1&c=2", "hello world")) {
            val actions = SecondaryActions.resolve(parent, imagePayload, qrContent)
            assertEquals(listOf("qr_wechat"), actions.map { it.id })
            assertEquals("微信扫码", actions[0].label)
            assertEquals("action://wechat_scan", actions[0].match.rule.schemeTemplate)
            assertEquals(qrContent, actions[0].copyBeforeLaunch)
        }
    }

    @Test
    fun wechatNativeQrUrlOffersOnlyWeChatOpen() {
        val parent = match(wechatRule)
        val actions = SecondaryActions.resolve(parent, imagePayload, "https://weixin.qq.com/r/abc123")
        assertEquals(listOf("qr_wechat"), actions.map { it.id })
        assertEquals("微信打开", actions[0].label)
        assertEquals("http://weixin.qq.com/r/abc123", actions[0].match.queryText)

        val schemeActions = SecondaryActions.resolve(parent, imagePayload, "weixin://dl/business/?t=1")
        assertEquals(listOf("qr_wechat"), schemeActions.map { it.id })
        assertEquals("微信打开", schemeActions[0].label)
        assertEquals("weixin://dl/business/?t=1", schemeActions[0].match.queryText)
    }

    @Test
    fun installedPackagesFilterWeChatQrAction() {
        val parent = match(wechatRule)
        assertTrue(
            SecondaryActions.resolve(
                parent,
                imagePayload,
                "https://example.com/qr",
                installedPackages = setOf("com.eg.android.AlipayGphone")
            ).isEmpty()
        )
        val available = SecondaryActions.resolve(
            parent,
            imagePayload,
            "https://example.com/qr",
            installedPackages = setOf("com.tencent.mm")
        )
        assertEquals(listOf("qr_wechat"), available.map { it.id })
    }
}
