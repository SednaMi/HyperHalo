package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WeChatMiniProgramLinkTest {

    @Test
    fun `extracts standalone short link`() {
        val hit = SmartEntityExtractor.extractWeChatMiniProgramLink("#小程序://滴滴出行/30CaSJ3X8Lnz4Db")
        assertNotNull(hit)
        assertEquals(SmartEntityExtractor.WeChatMiniProgramLinkKind.SHORT_LINK, hit!!.kind)
        assertEquals("#小程序://滴滴出行/30CaSJ3X8Lnz4Db", hit.rawLink)
        assertEquals("滴滴出行", hit.displayName)
        assertEquals("30CaSJ3X8Lnz4Db", hit.token)
    }

    @Test
    fun `extracts short link inside mixed chinese share text with trailing punctuation`() {
        val hit = SmartEntityExtractor.extractWeChatMiniProgramLink(
            "点开链接打车领券：#小程序://滴滴出行/30CaSJ3X8Lnz4Db，快来试试！"
        )
        assertNotNull(hit)
        assertEquals(SmartEntityExtractor.WeChatMiniProgramLinkKind.SHORT_LINK, hit!!.kind)
        assertEquals("#小程序://滴滴出行/30CaSJ3X8Lnz4Db", hit.rawLink)
        assertEquals("滴滴出行", hit.displayName)
        assertEquals("30CaSJ3X8Lnz4Db", hit.token)
    }

    @Test
    fun `normalizes full width punctuation in short link`() {
        val hit = SmartEntityExtractor.extractWeChatMiniProgramLink(
            "＃小程序：//滴滴出行／30CaSJ3X8Lnz4Db。"
        )
        assertNotNull(hit)
        assertEquals(SmartEntityExtractor.WeChatMiniProgramLinkKind.SHORT_LINK, hit!!.kind)
        assertEquals("#小程序://滴滴出行/30CaSJ3X8Lnz4Db", hit.rawLink)
        assertEquals("滴滴出行", hit.displayName)
        assertEquals("30CaSJ3X8Lnz4Db", hit.token)
    }

    @Test
    fun `extracts weixin dl business scheme and token`() {
        val hit = SmartEntityExtractor.extractWeChatMiniProgramLink(
            "打开 weixin://dl/business/?t=abc123456&scene=1001）"
        )
        assertNotNull(hit)
        assertEquals(SmartEntityExtractor.WeChatMiniProgramLinkKind.WEIXIN_SCHEME, hit!!.kind)
        assertEquals("weixin://dl/business/?t=abc123456&scene=1001", hit.rawLink)
        assertNull(hit.displayName)
        assertEquals("abc123456", hit.token)
    }

    @Test
    fun `extracts wxaurl short url`() {
        val hit = SmartEntityExtractor.extractWeChatMiniProgramLink(
            "链接 https://wxaurl.cn/AbCdEf12345。"
        )
        assertNotNull(hit)
        assertEquals(SmartEntityExtractor.WeChatMiniProgramLinkKind.WXA_URL, hit!!.kind)
        assertEquals("https://wxaurl.cn/AbCdEf12345", hit.rawLink)
        assertNull(hit.displayName)
        assertEquals("AbCdEf12345", hit.token)
    }

    @Test
    fun `returns null for regular text and non mini program urls`() {
        assertNull(SmartEntityExtractor.extractWeChatMiniProgramLink("今天天气不错"))
        assertNull(SmartEntityExtractor.extractWeChatMiniProgramLink("https://example.com/hello"))
        assertNull(SmartEntityExtractor.extractWeChatMiniProgramLink("#小程序://测试"))
    }

    @Test
    fun `card top hint resolves mini program link`() {
        val namedHint = CardTopHintResolver.resolveSync("#小程序://滴滴出行/30CaSJ3X8Lnz4Db")
        assertNotNull(namedHint)
        assertEquals(TopHintKind.WECHAT_MINIPROGRAM, namedHint!!.kind)
        assertEquals("微信小程序 · 滴滴出行", namedHint.displayLine)
        assertEquals("#小程序://滴滴出行/30CaSJ3X8Lnz4Db", namedHint.copyValue)
        assertEquals("已复制小程序链接", namedHint.copyToast)

        val urlHint = CardTopHintResolver.resolveSync("https://wxaurl.cn/AbCdEf12345")
        assertNotNull(urlHint)
        assertEquals(TopHintKind.WECHAT_MINIPROGRAM, urlHint!!.kind)
        assertEquals("微信小程序链接", urlHint.displayLine)
        assertEquals("https://wxaurl.cn/AbCdEf12345", urlHint.copyValue)
    }

    @Test
    fun `intent router ranks wechat first with expected reason and queryOverride`() {
        val payload = PortalPayload(
            type = PayloadType.TEXT,
            text = "推荐你打开 #小程序://滴滴出行/30CaSJ3X8Lnz4Db，很好用！"
        )
        val matches = IntentRouter.matchLocal(payload = payload, installedPackages = null, onlyInstalled = false)
        assertNotNull(matches.firstOrNull())
        val top = matches.first()
        assertEquals("wechat", top.rule.id)
        assertEquals("打开小程序「滴滴出行」", top.reason)
        assertEquals("#小程序://滴滴出行/30CaSJ3X8Lnz4Db", top.queryText)
    }
}
