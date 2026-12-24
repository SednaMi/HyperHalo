package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickTranslationEngineTest {

    @Test
    fun shouldTranslate_acceptsForeignSnippetsAndRejectsChineseOrCode() {
        assertTrue(QuickTranslationEngine.shouldTranslate("Hello world, good morning"))
        assertTrue(QuickTranslationEngine.shouldTranslate("おはようございます"))
        assertTrue(QuickTranslationEngine.shouldTranslate("안녕하세요 반갑습니다"))
        assertTrue(QuickTranslationEngine.shouldTranslate("Привет мир"))

        // Reject Chinese, URLs, emails, paths, package names, identifiers, acronyms
        assertFalse(QuickTranslationEngine.shouldTranslate("今天天气非常好"))
        assertFalse(QuickTranslationEngine.shouldTranslate("使用 Kotlin 写一个函数"))
        assertFalse(QuickTranslationEngine.shouldTranslate("https://example.com/hello"))
        assertFalse(QuickTranslationEngine.shouldTranslate("user@example.com"))
        assertFalse(QuickTranslationEngine.shouldTranslate("com.hyperhalo.core"))
        assertFalse(QuickTranslationEngine.shouldTranslate("v0.6.0"))
        assertFalse(QuickTranslationEngine.shouldTranslate("snake_case_name"))
        assertFalse(QuickTranslationEngine.shouldTranslate("camelCaseMethod"))
        assertFalse(QuickTranslationEngine.shouldTranslate("BV1xx411c7mD"))
        assertFalse(QuickTranslationEngine.shouldTranslate("API"))
        assertFalse(QuickTranslationEngine.shouldTranslate("0xFF00AA"))
        assertFalse(QuickTranslationEngine.shouldTranslate("123456"))
        assertFalse(QuickTranslationEngine.shouldTranslate("/data/local/tmp/a.txt"))
    }

    @Test
    fun parsers_extractCleanTranslationsFromAllProviders() {
        val googleJson = """[[["你好","Hello ",null,null,10],["世界","world",null,null,10]],null,"en"]"""
        assertEquals("你好世界", QuickTranslationEngine.parseGoogleAtResponse(googleJson))
        assertNull(QuickTranslationEngine.parseGoogleAtResponse("not json"))

        val youdaoHtml = """
            <html><body>
            <ul id="translateResult">
                <li>世界你好 &amp; 早上好</li>
            </ul>
            </body></html>
        """.trimIndent()
        assertEquals("世界你好 & 早上好", QuickTranslationEngine.parseYoudaoMobileHtml(youdaoHtml))
        assertNull(QuickTranslationEngine.parseYoudaoMobileHtml("<div>empty</div>"))

        val myMemoryJson = """{"responseStatus":200,"responseData":{"translatedText":"大家好&#39;早上好"}}"""
        assertEquals("大家好'早上好", QuickTranslationEngine.parseMyMemoryResponse(myMemoryJson))
        assertNull(
            QuickTranslationEngine.parseMyMemoryResponse(
                """{"responseStatus":403,"responseData":{"translatedText":"blocked"}}"""
            )
        )
    }

    @Test
    fun parsers_preventDoubleDecodeRejectWarningsAndJoinMultipleYoudaoItems() {
        // Single-pass HTML entity decode must not double-decode &amp;lt; into <
        assertEquals("&lt;b&gt; & \"hi\"", QuickTranslationEngine.decodeHtmlEntities("&amp;lt;b&amp;gt; &amp; &quot;hi&quot;"))

        // Multi-line Youdao <li> items should all be preserved
        val multiLiHtml = """
            <html><body>
            <ul id="translateResult">
                <li>第一行译文 &amp;lt;1&amp;gt;</li>
                <li>第二行译文</li>
            </ul>
            </body></html>
        """.trimIndent()
        assertEquals("第一行译文 &lt;1&gt;\n第二行译文", QuickTranslationEngine.parseYoudaoMobileHtml(multiLiHtml))

        // Youdao rate-limit / error page must be rejected
        val blockedYoudao = """<ul id="translateResult"><li>请求过于频繁，请稍后再试</li></ul>"""
        assertNull(QuickTranslationEngine.parseYoudaoMobileHtml(blockedYoudao))

        // MyMemory HTTP 200 warning must be rejected
        val warningJson = """{"responseStatus":200,"responseData":{"translatedText":"MYMEMORY WARNING: YOU USED ALL AVAILABLE FREE TRANSLATIONS FOR TODAY"}}"""
        assertNull(QuickTranslationEngine.parseMyMemoryResponse(warningJson))
        val quotaFinishedJson = """{"responseStatus":200,"quotaFinished":true,"responseData":{"translatedText":"测试"}}"""
        assertNull(QuickTranslationEngine.parseMyMemoryResponse(quotaFinishedJson))
    }

    @Test
    fun detectSourceLang_distinguishesMajorLatinAndNonLatinLanguages() {
        assertEquals("fr", QuickTranslationEngine.detectSourceLang("Bonjour, merci pour votre aide"))
        assertEquals("de", QuickTranslationEngine.detectSourceLang("Hallo, das ist nicht schwer"))
        assertEquals("es", QuickTranslationEngine.detectSourceLang("Hola, muchas gracias por todo"))
        assertEquals("ja", QuickTranslationEngine.detectSourceLang("おはようございます"))
        assertEquals("ko", QuickTranslationEngine.detectSourceLang("안녕하세요 반갑습니다"))
        assertEquals("en", QuickTranslationEngine.detectSourceLang("Hello world, good morning"))
    }
}
