package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlExtractorTest {

    @Test
    fun extractFirstUrl_stripsCjkAndFullWidthPunctuation() {
        val text = "地址 https://amap.com/x，快来看"
        assertEquals("https://amap.com/x", UrlExtractor.extractFirstUrl(text))

        val spans = UrlExtractor.findUrlSpans(text)
        assertEquals(1, spans.size)
        assertEquals("https://amap.com/x", spans[0].rawText)
        assertEquals(spans[0].rawText, text.substring(spans[0].start, spans[0].end))
    }

    @Test
    fun extractFirstUrl_preservesBalancedParensAndStripsUnbalanced() {
        val balanced = "参考 https://en.wikipedia.org/wiki/Kotlin_(programming_language) 介绍"
        assertEquals(
            "https://en.wikipedia.org/wiki/Kotlin_(programming_language)",
            UrlExtractor.extractFirstUrl(balanced)
        )

        val wrapped = "(详见 https://example.com/path/to/page)."
        assertEquals("https://example.com/path/to/page", UrlExtractor.extractFirstUrl(wrapped))

        val nestedWrapped = "(详见 https://en.wikipedia.org/wiki/Kotlin_(programming_language))"
        assertEquals(
            "https://en.wikipedia.org/wiki/Kotlin_(programming_language)",
            UrlExtractor.extractFirstUrl(nestedWrapped)
        )

        val bracketed = "[https://example.com/foo/bar];"
        assertEquals("https://example.com/foo/bar", UrlExtractor.extractFirstUrl(bracketed))
    }

    @Test
    fun extractFirstUrl_matchesBareDomainsAndNormalizesScheme() {
        assertEquals("https://github.com/user/repo", UrlExtractor.extractFirstUrl("看下 github.com/user/repo 这个项目"))
        assertEquals("https://b23.tv/BV1xx411c7mD", UrlExtractor.extractFirstUrl("视频链接b23.tv/BV1xx411c7mD，超好看"))
        assertEquals("https://amap.com/x", UrlExtractor.extractFirstUrl("地址amap.com/x。"))
        assertEquals("https://www.baidu.com", UrlExtractor.extractFirstUrl("打开 www.baidu.com!"))
        assertEquals("https://example.io", UrlExtractor.normalizeUrl("example.io"))
        assertEquals("http://example.com/a", UrlExtractor.normalizeUrl("http://example.com/a"))
    }

    @Test
    fun extractFirstUrl_excludesEmailsAndCodeFilenamesAndVersions() {
        assertNull(UrlExtractor.extractFirstUrl("联系我 user@example.com 或者 foo.bar@sub.domain.cn"))
        assertNull(UrlExtractor.extractFirstUrl("修改 MainActivity.kt 和 build.gradle.kts"))
        assertNull(UrlExtractor.extractFirstUrl("已升级到 v0.2.0 和 v1.3.4"))
        assertNull(UrlExtractor.extractFirstUrl("检查 config.yaml 和 app.dev.txt"))
    }

    @Test
    fun findUrlSpans_findsMultipleUrlsWithExactOffsets() {
        val text = "先看 github.com/foo/bar 再看 https://b23.tv/xyz！"
        val spans = UrlExtractor.findUrlSpans(text)
        assertEquals(2, spans.size)
        assertEquals("github.com/foo/bar", spans[0].rawText)
        assertEquals("https://github.com/foo/bar", spans[0].normalizedUrl)
        assertEquals(spans[0].rawText, text.substring(spans[0].start, spans[0].end))

        assertEquals("https://b23.tv/xyz", spans[1].rawText)
        assertEquals("https://b23.tv/xyz", spans[1].normalizedUrl)
        assertEquals(spans[1].rawText, text.substring(spans[1].start, spans[1].end))
        assertTrue(spans[0].end < spans[1].start)
    }

    @Test
    fun extractFirstUrl_bridgesEmojiAndBracketObfuscatedUrlsWithoutFalseBridging() {
        assertEquals(
            "https://github.com/nishuodedui/repo",
            UrlExtractor.extractFirstUrl("分享项目 https://github.com/😀nishuodedui/repo 看看")
        )
        assertEquals(
            "https://pan.baidu.com/s/1ab2c3?pwd=1234",
            UrlExtractor.extractFirstUrl("网盘 https://pan.baidu.com/s/1a🔥b2🍉c3?pwd=1234 提取")
        )
        assertEquals(
            "https://github.com/foo/bar",
            UrlExtractor.extractFirstUrl("开源仓库 github😀.com/foo/bar 推荐")
        )
        assertEquals(
            "https://b23.tv/abcdef",
            UrlExtractor.extractFirstUrl("视频 https://b23.tv/abc[微笑]def 快看")
        )
        assertEquals(
            "https://github.com/foo",
            UrlExtractor.extractFirstUrl("看这个👉https://github.com/foo🔥很好用")
        )
        // Spaced emoji between URL and English word must NOT bridge
        assertEquals(
            "https://a.com/x",
            UrlExtractor.extractFirstUrl("Check https://a.com/x 🔥 awesome tool")
        )
    }
}
