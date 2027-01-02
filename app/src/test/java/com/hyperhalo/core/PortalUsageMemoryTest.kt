package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalUsageMemoryTest {

    private val dayMs = 24L * 3600L * 1000L

    @Test
    fun usageTracker_requiresTwoUsesBeforeBoostingAndCapsAtTwo() {
        val tracker = PortalUsageMemory.UsageMemoryTracker()
        val t0 = 1_700_000_000_000L

        // Single accidental use must NOT boost
        tracker.record("com.xingin.xhs", isImage = true, ruleId = "gallery", nowMs = t0)
        assertTrue(tracker.topBoosted("com.xingin.xhs", isImage = true, nowMs = t0).isEmpty())

        // Second use crosses threshold (score ≈ 2.0 >= 1.8)
        tracker.record("com.xingin.xhs", isImage = true, ruleId = "gallery", nowMs = t0 + 1_000L)
        assertEquals(
            listOf("gallery"),
            tracker.topBoosted("com.xingin.xhs", isImage = true, nowMs = t0 + 2_000L)
        )

        // Separate payload kind bucket (TXT vs IMG) stays isolated
        assertTrue(tracker.topBoosted("com.xingin.xhs", isImage = false, nowMs = t0 + 2_000L).isEmpty())

        // Add more apps; cap strictly at top 2 ordered by score
        repeat(3) { tracker.record("com.xingin.xhs", isImage = true, ruleId = "wechat", nowMs = t0 + 3_000L + it) }
        repeat(4) { tracker.record("com.xingin.xhs", isImage = true, ruleId = "notes", nowMs = t0 + 4_000L + it) }
        assertEquals(
            listOf("notes", "wechat"),
            tracker.topBoosted("com.xingin.xhs", isImage = true, nowMs = t0 + 5_000L)
        )

        // Ignored utility rules are never recorded
        repeat(5) { tracker.record("com.xingin.xhs", isImage = true, ruleId = "copy", nowMs = t0 + 6_000L) }
        repeat(5) { tracker.record("com.xingin.xhs", isImage = true, ruleId = "bigbang", nowMs = t0 + 6_000L) }
        repeat(5) { tracker.record("com.xingin.xhs", isImage = true, ruleId = "stash", nowMs = t0 + 6_000L) }
        assertEquals(
            listOf("notes", "wechat"),
            tracker.topBoosted("com.xingin.xhs", isImage = true, nowMs = t0 + 7_000L)
        )
    }

    @Test
    fun usageTracker_decaysAfterHalfLifeAndEvictsOldestBucketsAndRules() {
        val tracker = PortalUsageMemory.UsageMemoryTracker()
        val t0 = 1_700_000_000_000L

        tracker.record("com.tencent.mm", isImage = false, ruleId = "deepseek", nowMs = t0)
        tracker.record("com.tencent.mm", isImage = false, ruleId = "deepseek", nowMs = t0 + 1_000L)
        assertEquals(listOf("deepseek"), tracker.topBoosted("com.tencent.mm", isImage = false, nowMs = t0 + 2_000L))

        // After one 14-day half-life, score drops from ~2.0 to ~1.0 (< 1.8)
        assertTrue(
            tracker.topBoosted("com.tencent.mm", isImage = false, nowMs = t0 + 14L * dayMs).isEmpty()
        )

        // Max 12 rules per bucket
        for (i in 1..20) {
            tracker.record("com.example.heavy", isImage = false, ruleId = "app_$i", nowMs = t0 + i)
        }
        assertEquals(PortalUsageMemory.MAX_RULES_PER_BUCKET, tracker.ruleCount("com.example.heavy", isImage = false))

        // Max 40 buckets; oldest bucket evicted
        for (i in 1..45) {
            tracker.record("com.example.pkg$i", isImage = false, ruleId = "notes", nowMs = t0 + 10_000L + i)
        }
        assertEquals(PortalUsageMemory.MAX_BUCKETS, tracker.bucketCount())
    }

    @Test
    fun usageTracker_jsonRoundTripPreservesState() {
        val tracker = PortalUsageMemory.UsageMemoryTracker()
        val t0 = 1_700_000_000_000L
        tracker.record("com.xingin.xhs", isImage = true, ruleId = "gallery", nowMs = t0)
        tracker.record("com.xingin.xhs", isImage = true, ruleId = "gallery", nowMs = t0 + 500L)

        val restored = PortalUsageMemory.UsageMemoryTracker()
        restored.loadFromJson(tracker.toJson())
        assertEquals(
            listOf("gallery"),
            restored.topBoosted("com.xingin.xhs", isImage = true, nowMs = t0 + 1_000L)
        )
    }

    @Test
    fun intentRouter_habitBoostPromotesTopTwoWithoutOverridingStrongIntents() {
        val customOrder = listOf("gemini", "wechat", "browser", "deepseek", "notes", "qq")

        // Plain text with no strong intent: boosted #1 (notes) and #2 (qq) rise to top in exact rank order
        val plainMatches = IntentRouter.matchLocal(
            payload = PortalPayload(type = PayloadType.TEXT, text = "随手记一下这条灵感"),
            customOrderOverride = customOrder,
            boostedRuleIds = listOf("notes", "qq", "weibo") // 3rd must be ignored (cap = 2)
        )
        assertEquals("notes", plainMatches[0].rule.id)
        assertEquals("qq", plainMatches[1].rule.id)
        assertEquals("gemini", plainMatches[2].rule.id)

        // Express number: strong intent wins over habit boost
        val expressMatches = IntentRouter.matchLocal(
            payload = PortalPayload(type = PayloadType.TEXT, text = "顺丰单号 SF1234567890123"),
            installedPackages = setOf("com.cainiao.wireless", "com.miui.notes", "com.tencent.mobileqq"),
            onlyInstalled = true,
            customOrderOverride = customOrder,
            boostedRuleIds = listOf("notes", "qq")
        )
        assertEquals("cainiao", expressMatches.first().rule.id)

        // Taobao code: strong intent wins over habit boost
        val tbMatches = IntentRouter.matchLocal(
            payload = PortalPayload(type = PayloadType.TEXT, text = "￥Ab12Cd34Ef￥"),
            customOrderOverride = customOrder,
            boostedRuleIds = listOf("notes", "qq")
        )
        assertEquals("taobao", tbMatches.first().rule.id)

        // Address: strong intent wins over habit boost
        val addrMatches = IntentRouter.matchLocal(
            payload = PortalPayload(type = PayloadType.TEXT, text = "晚上在深圳湾万象城碰面"),
            customOrderOverride = customOrder,
            boostedRuleIds = listOf("notes", "qq")
        )
        assertEquals("amap", addrMatches.first().rule.id)

        // URL: strong intent wins over habit boost
        val urlMatches = IntentRouter.matchLocal(
            payload = PortalPayload(type = PayloadType.TEXT, text = "https://example.com/post/1"),
            customOrderOverride = customOrder,
            boostedRuleIds = listOf("notes", "qq")
        )
        assertEquals("browser", urlMatches.first().rule.id)
    }

    @Test
    fun cardTopHint_fromQrCodeHandlesCleanUrlPlainTextAndWeChatScheme() {
        assertNull(CardTopHintResolver.fromQrCode("   "))

        val urlHint = CardTopHintResolver.fromQrCode("https://www.xiaohongshu.com/explore/abc?xsec_token=TK1&xhsshare=CopyLink")
        assertNotNull(urlHint)
        assertEquals(TopHintKind.QR_CODE, urlHint!!.kind)
        assertEquals("https://www.xiaohongshu.com/explore/abc?xsec_token=TK1", urlHint.copyValue)
        assertEquals("https://www.xiaohongshu.com/explore/abc?xsec_token=TK1", urlHint.actionUrl)
        assertEquals("已复制二维码链接", urlHint.copyToast)
        assertTrue(urlHint.displayLine.startsWith("二维码 · "))
        assertTrue(urlHint.displayLine.length <= "二维码 · ".length + 26)

        val textHint = CardTopHintResolver.fromQrCode("WIFI:T:WPA;S:MyHomeWiFi;P:secret123456;;")
        assertNotNull(textHint)
        assertEquals(TopHintKind.QR_CODE, textHint!!.kind)
        assertEquals("WIFI:T:WPA;S:MyHomeWiFi;P:secret123456;;", textHint.copyValue)
        assertEquals("已复制二维码内容", textHint.copyToast)
        assertNull(textHint.actionUrl)
        assertTrue(textHint.displayLine.startsWith("二维码 · "))

        val wxHint = CardTopHintResolver.fromQrCode("weixin://dl/business/?t=abc123")
        assertNotNull(wxHint)
        assertEquals("weixin://dl/business/?t=abc123", wxHint!!.actionUrl)
        assertEquals("已复制二维码内容", wxHint.copyToast)

        // Priority check: OTP (400) > QR_CODE (380) > WECHAT_MINIPROGRAM (350)
        val otp = CardTopHint(TopHintKind.OTP_OR_PICKUP_CODE, "验证码 123456", "123456", "ok")
        val mp = CardTopHint(TopHintKind.WECHAT_MINIPROGRAM, "小程序", "x", "ok")
        assertEquals(urlHint, CardTopHintResolver.selectWinner(mp, urlHint))
        assertEquals(otp, CardTopHintResolver.selectWinner(urlHint, otp))
    }
}
