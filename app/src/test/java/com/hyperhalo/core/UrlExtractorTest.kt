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

    @Test
    fun extractFirstUrl_normalizesFullWidthPunctuationAndStripsIsolatedObfuscationCjk() {
        assertEquals(
            "https://github.com/user/repo",
            UrlExtractor.extractFirstUrl("分享地址 https：//github。com／user／repo 拿走")
        )
        assertEquals(
            "https://pan.baidu.com/s/1ab2c3?pwd=9988",
            UrlExtractor.extractFirstUrl("链接 https://pan.baidu.com/s/1a删b2去c3?pwd=9988 提取")
        )
        assertEquals(
            "https://github.com/foo/bar",
            UrlExtractor.extractFirstUrl("项目 github删.com/foo/bar 好用")
        )
        val customRule = UrlCleanRule(
            id = "strip_star",
            name = "去星号",
            pattern = """\*+""",
            replacement = ""
        )
        assertEquals(
            "https://example.com/abc",
            UrlExtractor.extractFirstUrl("地址 https://example.com/***abc", listOf(customRule))
        )
        assertTrue(UrlExtractor.isDirectUrlQuery("https://example.com/abc"))
        assertTrue(UrlExtractor.isDirectUrlQuery("github.com/user/repo"))
        assertTrue(!UrlExtractor.isDirectUrlQuery("看看 github.com/user/repo 教程"))
    }

    @Test
    fun extractShareCodeAndAppendBaiduPanPwd() {
        assertEquals("ab12", UrlExtractor.extractShareCode("链接：https://pan.baidu.com/s/1xyz 提取码：ab12"))
        assertEquals("0000", UrlExtractor.extractShareCode("链接：https://pan.baidu.com/s/EXAMPLE-0000-FAKE\n提取码：0000"))
        assertEquals(
            "bx6j",
            UrlExtractor.extractShareCode(
                "全新版本//@理智理智理:htt[酷币]ps://ww[酷币]bfa.lanz[酷币]oub.com/b0[酷币]kphlq5a\n密码:bx6j\n[受虐滑稽]船新版本"
            )
        )
        assertEquals(
            "https://wwbfa.lanzoub.com/b0kphlq5a",
            UrlExtractor.extractFirstUrl(
                "全新版本//@理智理智理:htt[酷币]ps://ww[酷币]bfa.lanz[酷币]oub.com/b0[酷币]kphlq5a\n密码:bx6j\n[受虐滑稽]船新版本"
            )
        )
        assertEquals("9988", UrlExtractor.extractShareCode("分享文件 密码: 9988 快拿"))
        assertEquals("k3m9", UrlExtractor.extractShareCode("https://123pan.com/s/abc 访问码=k3m9"))
        assertEquals("mmgg", UrlExtractor.extractShareCode("pwd=mmgg"))
        assertEquals("X7Y8", UrlExtractor.extractShareCode("code: X7Y8"))
        assertNull(UrlExtractor.extractShareCode("postcode 100080"))
        assertNull(UrlExtractor.extractShareCode("普通文本没有任何提取信息"))

        assertEquals(
            "https://pan.baidu.com/s/1abcDEF?pwd=ab12",
            UrlExtractor.appendBaiduPanPwdIfNeeded("https://pan.baidu.com/s/1abcDEF", "ab12")
        )
        assertEquals(
            "https://pan.baidu.com/s/1abcDEF?from=share&pwd=ab12#top",
            UrlExtractor.appendBaiduPanPwdIfNeeded("https://pan.baidu.com/s/1abcDEF?from=share#top", "ab12")
        )
        // Already contains pwd= -> must not duplicate
        assertEquals(
            "https://pan.baidu.com/s/1abcDEF?pwd=9999",
            UrlExtractor.appendBaiduPanPwdIfNeeded("https://pan.baidu.com/s/1abcDEF?pwd=9999", "ab12")
        )
        // Non-Baidu link -> keep URL unchanged
        assertEquals(
            "https://www.123pan.com/s/abc",
            UrlExtractor.appendBaiduPanPwdIfNeeded("https://www.123pan.com/s/abc", "ab12")
        )
    }

    @Test
    fun extractFirstUrl_handlesLongTextWithObfuscatedColonAndChinesePeriod() {
        val longText = """
            #HyperOS4# #小米15Pro#

            Make Mi Great Genesis，让小米伟大重生。

            MMGG 2.0.0 现已发布。项目基于 HyperDragShare 开发，面向已 Root 的小米设备。用过第一代的朋友，这次可以先试试单指拖拽、双指分词，以及改过的中转站。

            下载和升级

            请从发布页手动下载 arm64-v8a 安装包。[下载 MMGG 2.0.0](https删//github。com/chenran0408/MMGG/releases/tag/v2.0.0)

            致谢
            MMGG 是社区开源项目，与小米公司无隶属或合作关系。
        """.trimIndent()

        val extracted = UrlExtractor.extractFirstUrl(longText)
        assertEquals("https://github.com/chenran0408/MMGG/releases/tag/v2.0.0", extracted)

        val tokens = BigBangTokenizer.tokenize(longText)
        assertTrue(tokens.any { it.kind == TokenKind.URL && it.text == "https://github.com/chenran0408/MMGG/releases/tag/v2.0.0" })

        assertEquals("https://github.com/a/b", UrlExtractor.extractFirstUrl("github删。com/a/b"))
        assertEquals("https://github.com/a/b", UrlExtractor.extractFirstUrl("github。删com/a/b"))
        assertEquals("http://example.com/test", UrlExtractor.extractFirstUrl("http删//example。com/test"))
        assertEquals("https://amap.com/x", UrlExtractor.extractFirstUrl("地址amap.com/x。"))
    }

    @Test
    fun findUrlSpans_customCleanRulePreservesExactOffsetsAndMultipleUrls() {
        val customRule = UrlCleanRule(
            id = "strip_star",
            name = "去星号",
            pattern = """\*+""",
            replacement = ""
        )
        val text = "链接 https://example.com/***abc 验证码 654321 备用 https://b.com/***xyz 结束"
        val spans = UrlExtractor.findUrlSpans(text, listOf(customRule))
        assertEquals(2, spans.size)

        assertEquals("https://example.com/abc", spans[0].normalizedUrl)
        assertEquals("https://example.com/***abc", text.substring(spans[0].start, spans[0].end))

        assertEquals("https://b.com/xyz", spans[1].normalizedUrl)
        assertEquals("https://b.com/***xyz", text.substring(spans[1].start, spans[1].end))
        assertTrue(spans[0].end < spans[1].start)

        // Must not mask out OTP code in SmartEntityExtractor
        val otp = SmartEntityExtractor.extractCode(text, listOf(customRule))
        assertEquals("654321", otp?.code)
    }

    @Test
    fun findUrlSpans_doesNotMergeNoSpaceConjunctionAndSupportsIpv6AndRejectsCodebase() {
        val noSpace = "对比a.com和b.com哪个更快"
        val spans = UrlExtractor.findUrlSpans(noSpace)
        assertEquals(2, spans.size)
        assertEquals("https://a.com", spans[0].normalizedUrl)
        assertEquals("https://b.com", spans[1].normalizedUrl)

        assertNull(UrlExtractor.extractShareCode("check the codebase for details"))
        assertEquals("1234", UrlExtractor.extractShareCode("code 1234"))

        assertEquals("http://[::1]:8080/api", UrlExtractor.extractFirstUrl("本地服务 http://[::1]:8080/api 调试"))
        assertEquals("https://[2001:db8::1]/status", UrlExtractor.extractFirstUrl("监控 https://[2001:db8::1]/status"))
    }
}
