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

    @Test
    fun addressOnNavigationSlotOffersTaxiAndRoutes() {
        val parent = match(rule("baidumap", IntentCategory.NAVIGATION, "com.baidu.BaiduMap"), textPayload.text)
        val ids = SecondaryActions.resolve(parent, textPayload, null).map { it.id }
        assertEquals(listOf("taxi_didi", "route_amap"), ids)
    }

    @Test
    fun taxiCopiesAddressBeforeLaunch() {
        val parent = match(rule("amap", IntentCategory.NAVIGATION, "com.autonavi.minimap"), textPayload.text)
        val didi = SecondaryActions.resolve(parent, textPayload, null).first { it.id == "taxi_didi" }
        assertEquals(textPayload.text, didi.copyBeforeLaunch)
    }

    @Test
    fun nonNavigationTextSlotHasNoCapsule() {
        val parent = match(rule("taobao", IntentCategory.SHOPPING), "x")
        assertTrue(SecondaryActions.resolve(parent, textPayload, null).isEmpty())
    }

    @Test
    fun actionSlotsNeverHaveCapsule() {
        val copy = match(rule("copy", IntentCategory.SEARCH, scheme = "action://copy_text"))
        assertTrue(SecondaryActions.resolve(copy, imagePayload, "https://a.b").isEmpty())
    }

    @Test
    fun imageWithoutQrHasNoCapsule() {
        val parent = match(rule("browser", IntentCategory.SEARCH))
        assertTrue(SecondaryActions.resolve(parent, imagePayload, null).isEmpty())
    }

    @Test
    fun urlQrOffersWechatAlipayBrowserCopy() {
        val parent = match(rule("wechat", IntentCategory.SOCIAL))
        val ids = SecondaryActions.resolve(parent, imagePayload, "https://example.com/a?b=1").map { it.id }
        assertEquals(listOf("qr_wechat", "qr_alipay", "browser", "qr_copy"), ids)
    }

    @Test
    fun plainTextQrSkipsWechatAndSearches() {
        val parent = match(rule("wechat", IntentCategory.SOCIAL))
        val actions = SecondaryActions.resolve(parent, imagePayload, "hello world")
        assertEquals(listOf("qr_alipay", "browser", "qr_copy"), actions.map { it.id })
        assertEquals("搜索", actions[1].label)
    }
}
