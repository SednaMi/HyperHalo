package com.hyperhalo.core

import com.hyperhalo.xposed.computeTextAnchorRatio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BigBangTokenizerTest {

    @Test
    fun preservesExplicitAndBareUrlsAsSingleChips() {
        val raw = "项目地址 https://github.com/octocat/hello-world?tab=1，备用 b23.tv/BV1xx411c7mD 快来看看"
        val tokens = BigBangTokenizer.tokenize(raw)

        val urlTokens = tokens.filter { it.kind == TokenKind.URL }
        assertEquals(2, urlTokens.size)
        assertEquals("https://github.com/octocat/hello-world?tab=1", urlTokens[0].text)
        assertEquals("b23.tv/BV1xx411c7mD", urlTokens[1].text)
        assertTrue(tokens.any { it.kind == TokenKind.PUNCT && it.text == "，" })
    }

    @Test
    fun protectsCompoundAsciiAndSegmentsMixedChineseEnglish() {
        val raw = "升级 HyperOS 4 v0.3.0 联系 test.user@example.com，小米15 Pro-Max 很流畅！"
        val tokens = BigBangTokenizer.tokenize(raw)
        val texts = tokens.map { it.text }

        assertTrue("Expected HyperOS token in $texts", "HyperOS" in texts)
        assertTrue("Expected 4 token in $texts", "4" in texts)
        assertTrue("Expected v0.3.0 protected token in $texts", "v0.3.0" in texts)
        assertTrue("Expected email protected token in $texts", "test.user@example.com" in texts)
        assertTrue("Expected Pro-Max protected token in $texts", "Pro-Max" in texts)
        assertEquals(TokenKind.PUNCT, tokens.last().kind)
    }

    @Test
    fun refinesLongPureCjkSentencesIntoReadableChips() {
        val raw = "明天去深圳万象城的苹果店买新手机和耳机"
        val tokens = BigBangTokenizer.tokenize(raw)

        assertTrue("Expected multiple CJK chips, got $tokens", tokens.size >= 4)
        assertEquals(raw, tokens.joinToString("") { it.text })
    }

    @Test
    fun joinsSelectedTokensInOriginalOrderWithSmartSpacing() {
        val tokens = listOf(
            BigBangToken(0, "在", TokenKind.WORD),
            BigBangToken(1, "深圳", TokenKind.WORD),
            BigBangToken(2, "万象城", TokenKind.WORD),
            BigBangToken(3, "体验", TokenKind.WORD),
            BigBangToken(4, "HyperOS", TokenKind.WORD),
            BigBangToken(5, "4", TokenKind.WORD),
            BigBangToken(6, "!", TokenKind.PUNCT)
        )

        // Empty selection -> ""
        assertEquals("", BigBangTokenizer.joinSelectedTokens(tokens, emptySet()))

        // Out-of-order selection indices still concatenate in original text order
        assertEquals(
            "深圳万象城",
            BigBangTokenizer.joinSelectedTokens(tokens, setOf(2, 1))
        )

        // Space inserted ONLY between ASCII letter/digit boundaries
        assertEquals(
            "HyperOS 4",
            BigBangTokenizer.joinSelectedTokens(tokens, setOf(5, 4))
        )

        // Mixed CJK + ASCII + punct
        assertEquals(
            "深圳万象城HyperOS 4!",
            BigBangTokenizer.joinSelectedTokens(tokens, setOf(6, 4, 2, 1, 5))
        )
    }

    @Test
    fun collapsesEmojiObfuscatedUrlIntoSingleCleanUrlChip() {
        val raw = "快看https://github.com/😀foo/bar不错"
        val tokens = BigBangTokenizer.tokenize(raw)
        val urlTokens = tokens.filter { it.kind == TokenKind.URL }
        assertEquals(1, urlTokens.size)
        assertEquals("https://github.com/foo/bar", urlTokens[0].text)
        assertTrue(tokens.any { it.kind == TokenKind.WORD && it.text == "快看" })
        assertTrue(tokens.any { it.kind == TokenKind.WORD && it.text == "不错" })
    }

    @Test
    fun preservesParagraphsMergesConsecutivePunctuationAndResolvesAnchor() {
        val raw = "第一段内容……\u200B\n\n第二段在这里！？\n第三段结尾"
        val tokens = BigBangTokenizer.tokenize(raw)

        assertTrue(tokens.none { it.text.isBlank() || it.text.contains('\u200B') })
        assertTrue(tokens.any { it.kind == TokenKind.PUNCT && it.text == "……" })
        assertTrue(tokens.any { it.kind == TokenKind.PUNCT && it.text == "！？" })

        val para0 = tokens.filter { it.paragraphIndex == 0 }
        val para1 = tokens.filter { it.paragraphIndex == 1 }
        val para2 = tokens.filter { it.paragraphIndex == 2 }
        assertTrue(para0.isNotEmpty() && para1.isNotEmpty() && para2.isNotEmpty())

        val joined = BigBangTokenizer.joinSelectedTokens(
            tokens,
            setOf(para0.first().index, para1.first().index)
        )
        assertTrue(joined.contains('\n'))

        val secondParaStart = raw.indexOf("第二段")
        assertEquals(1, BigBangTokenizer.resolveAnchorParagraph(tokens, anchorCharOffset = secondParaStart))
        assertEquals(2, BigBangTokenizer.resolveAnchorParagraph(tokens, anchorParagraphRatio = 0.95f))
    }

    @Test
    fun collapsesSpacedObfuscationCjkInsideUrlWithoutMergingNormalConjunctions() {
        val obfuscated = "网盘链接 https://1827929890.share.12 删3pan.cn/123pan/khcujv-iVF0d?pwd=mmgg# 提取码"
        val tokens = BigBangTokenizer.tokenize(obfuscated)
        val urlTokens = tokens.filter { it.kind == TokenKind.URL }
        assertEquals(1, urlTokens.size)
        assertEquals("https://1827929890.share.123pan.cn/123pan/khcujv-iVF0d?pwd=mmgg#", urlTokens[0].text)

        val bothSpaces = "https://1827929890.share.12 删 3pan.cn/123pan/khcujv-iVF0d?pwd=mmgg#"
        val bothSpaceUrls = BigBangTokenizer.tokenize(bothSpaces).filter { it.kind == TokenKind.URL }
        assertEquals(1, bothSpaceUrls.size)
        assertEquals("https://1827929890.share.123pan.cn/123pan/khcujv-iVF0d?pwd=mmgg#", bothSpaceUrls[0].text)

        // Normal Chinese conjunction between two separate URLs must NOT be merged
        val twoUrls = "对比 a.com 和 b.com 哪个快"
        val splitUrls = BigBangTokenizer.tokenize(twoUrls).filter { it.kind == TokenKind.URL }
        assertEquals(2, splitUrls.size)
        assertEquals("a.com", splitUrls[0].text)
        assertEquals("b.com", splitUrls[1].text)
    }

    @Test
    fun seamlesslyJoinsAdjacentUrlFragmentsAndRoutesDirectInBrowser() {
        val tokens = listOf(
            BigBangToken(0, "https://1827929890.share.12", TokenKind.URL),
            BigBangToken(1, "3pan.cn/123pan/khcujv-iVF0d?pwd=mmgg#", TokenKind.URL),
            BigBangToken(2, "https://example.com/other", TokenKind.URL)
        )

        // Adjacent URL fragment without http(s):// joins seamlessly without space
        val stitched = BigBangTokenizer.joinSelectedTokens(tokens, setOf(0, 1))
        assertEquals("https://1827929890.share.123pan.cn/123pan/khcujv-iVF0d?pwd=mmgg#", stitched)

        // Two distinct full URLs still keep a space between them
        val twoFull = BigBangTokenizer.joinSelectedTokens(tokens, setOf(0, 2))
        assertEquals("https://1827929890.share.12 https://example.com/other", twoFull)
        assertFalse(UrlExtractor.isDirectUrlQuery(twoFull))

        // Spaced URL fragments still qualify as direct URL query and open directly in browser
        val spacedFragment = "https://1827929890.share.12 3pan.cn/123pan/khcujv-iVF0d?pwd=mmgg#"
        assertTrue(UrlExtractor.isDirectUrlQuery(spacedFragment))
        assertEquals(
            "https://1827929890.share.123pan.cn/123pan/khcujv-iVF0d?pwd=mmgg#",
            UrlExtractor.resolveDirectUrl(spacedFragment)
        )

        val browserRule = IntentRouter.builtInRules.first { it.id == "browser" }
        assertEquals(
            "https://1827929890.share.123pan.cn/123pan/khcujv-iVF0d?pwd=mmgg#",
            IntentRouter.buildTargetUri(browserRule, spacedFragment, manualSelection = true)
        )
    }

    @Test
    fun keepsBracketedEmojiTagsIntactAsSingleTokens() {
        val raw = "太强了[酷币][滑稽]真的[doge]！"
        val tokens = BigBangTokenizer.tokenize(raw)
        val texts = tokens.map { it.text }

        assertTrue("Expected [酷币] as a single token in $texts", "[酷币]" in texts)
        assertTrue("Expected [滑稽] as a single token in $texts", "[滑稽]" in texts)
        assertTrue("Expected [doge] as a single token in $texts", "[doge]" in texts)
        assertFalse("Must not split '[' into separate punct token in $texts", "[" in texts)
        assertFalse("Must not split '][' into separate punct token in $texts", "][" in texts)
        assertEquals(raw, tokens.joinToString("") { it.text })
    }

    @Test
    fun resolvesAnchorParagraphUsingVisualHeightWhenParagraphLengthsVary() {
        val raw = """
            原文：Antigravity 官方发布了后台日志狂写硬盘问题的修复。CLI 在 12 月 15 日发了 1.5.31，更新日志说后台任务日志改为只追加新输出。桌面版 2.40.1（更新日志标注 12 月 14 日）说会减少活跃会话和长时间后台命令期间的磁盘写入，逐步推送，可能还没到你手上。
            	
            后台命令只要还在输出，agy 就每秒把整份任务日志从头重写一遍，日志越长，写得越多。
            	
            后果是大量反复写盘。issue 发起人在 agy 1.5.11 和 Linux 上实测：一份 25MB 的日志，约 3.5 小时里进程累计写入 287GB，这是他一个人的数据。报告人和评论者担心，这会白白消耗 SSD 寿命。评论区有 4 位 macOS 用户、2 位 Windows 用户（其中 1 位用桌面版）贴了自测数据。
            	
            我没有实测 1.5.31，这条 issue 截至 12 月 15 日还开着。X 上有位 Windows 用户称，他的桌面版 2.40.1 开了不到 2 小时，两个进程合计写了 5.7GB，只是他一个人的反馈。
            	
            升级和检查：
            1. 运行 agy --version，低于 1.5.31 就运行 agy update，桌面版可升到 2.40.1 以上。
            2. Linux 或 macOS 上用 CLI 的，可以看一眼大于 10 MiB 的任务日志：
            find ~/.gemini/antigravity-cli/brain -path '*/tasks/task-*.log' -size +10M -exec ls -lh {} +
            它只适用于 Linux 和 macOS 上的 CLI。
            	
            你那边已经升到新版本了吗？
            #Antigravity #AI编程 #谷歌 #SSD #程序员
        """.trimIndent()
        val tokens = BigBangTokenizer.tokenize(raw)

        // Paragraph 3 ("我没有实测 1.5.31...") sits around 50%..60% of the visual height;
        // linear paragraph-count mapping used to jump down to paragraph 6 ("2. Linux 或 macOS...").
        for (ratio in listOf(0.50f, 0.55f, 0.60f)) {
            assertEquals(
                "Expected ratio=$ratio to resolve to paragraph 3",
                3,
                BigBangTokenizer.resolveAnchorParagraph(tokens, anchorParagraphRatio = ratio, rawText = raw)
            )
        }
        assertEquals(0, BigBangTokenizer.resolveAnchorParagraph(tokens, anchorParagraphRatio = 0.05f, rawText = raw))
        val maxPara = tokens.maxOf { it.paragraphIndex }
        assertEquals(maxPara, BigBangTokenizer.resolveAnchorParagraph(tokens, anchorParagraphRatio = 0.98f, rawText = raw))
    }

    @Test
    fun tokenizeBySentence_splitsProperlyAndProtectsUrlsDecimalsAndListMarkers() {
        val raw = """
            1. 升级 HyperOS v0.6.0，访问 https://example.com/a.b?c=1！效果不错。
            第二段的第一句。“真的吗？”他问道。……后面还有一句。
            Hello Mr. Smith! Version 3.14 is ready.
        """.trimIndent()
        val sentences = BigBangTokenizer.tokenizeBySentence(raw)
        val texts = sentences.map { it.text }

        assertEquals(
            listOf(
                "1. 升级 HyperOS v0.6.0，访问 https://example.com/a.b?c=1！",
                "效果不错。",
                "第二段的第一句。",
                "“真的吗？”",
                "他问道。",
                "……",
                "后面还有一句。",
                "Hello Mr. Smith!",
                "Version 3.14 is ready."
            ),
            texts
        )

        val enJoined = BigBangTokenizer.joinSelectedTokens(sentences, setOf(7, 8))
        assertEquals("Hello Mr. Smith! Version 3.14 is ready.", enJoined)

        val zhJoined = BigBangTokenizer.joinSelectedTokens(sentences, setOf(0, 1))
        assertEquals("1. 升级 HyperOS v0.6.0，访问 https://example.com/a.b?c=1！效果不错。", zhJoined)
    }

    @Test
    fun mapSelectionAcrossModes_preservesSelectedSpanBetweenSentenceAndWord() {
        val raw = "第一句话很清晰。第二句话用来测试映射！"
        val sentenceTokens = BigBangTokenizer.tokenizeBySentence(raw)
        val wordTokens = BigBangTokenizer.tokenize(raw)

        // Select second sentence -> switch to word mode -> all words in second sentence stay selected
        val mappedWords = BigBangTokenizer.mapSelectionAcrossModes(sentenceTokens, setOf(1), wordTokens)
        assertTrue(mappedWords.isNotEmpty())
        assertEquals("第二句话用来测试映射！", BigBangTokenizer.joinSelectedTokens(wordTokens, mappedWords))

        // Switch back to sentence mode -> second sentence stays selected
        val mappedSentences = BigBangTokenizer.mapSelectionAcrossModes(wordTokens, mappedWords, sentenceTokens)
        assertEquals(setOf(1), mappedSentences)
    }

    @Test
    fun preservesZwjEmojisAndDoesNotClassifyEmojisAsPunctuation() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"
        val coder = "\uD83D\uDC69\u200D\uD83D\uDCBB"
        val rainbow = "\uD83C\uDFF3\uFE0F\u200D\uD83C\uDF08"
        val raw = "家人$family 开发者$coder 彩虹$rainbow！"
        val tokens = BigBangTokenizer.tokenize(raw)

        val joined = tokens.joinToString("") { it.text }
        assertTrue("Expected family ZWJ emoji intact in $joined", joined.contains(family))
        assertTrue("Expected coder ZWJ emoji intact in $joined", joined.contains(coder))
        assertTrue("Expected rainbow ZWJ emoji intact in $joined", joined.contains(rainbow))
        assertTrue(
            "Emojis must not be classified as TokenKind.PUNCT: $tokens",
            tokens.none { it.kind == TokenKind.PUNCT && (it.text.contains(family) || it.text.contains(coder)) }
        )
        assertEquals(TokenKind.PUNCT, tokens.last().kind)
    }

    @Test
    fun doesNotMergeBracketsOrSpacedPunctuationAndTracksZeroWidthCjkOffsets() {
        val brackets = BigBangTokenizer.tokenize("「你好」（世界）")
        val punctTexts = brackets.filter { it.kind == TokenKind.PUNCT }.map { it.text }
        assertTrue("Must keep closing and opening brackets separate: $punctTexts", "」（" !in punctTexts)
        assertTrue("」" in punctTexts)
        assertTrue("（" in punctTexts)

        val spaced = BigBangTokenizer.tokenize("真的吗 ! ?")
        val spacedPunct = spaced.filter { it.kind == TokenKind.PUNCT }.map { it.text }
        assertEquals(listOf("!", "?"), spacedPunct)

        // Zero-width char inside long CJK sequence must not drift token offsets
        val raw = "前缀测试明天去深圳\u200B万象城的苹果店买新手机"
        val tokens = BigBangTokenizer.tokenize(raw)
        assertTrue(tokens.size >= 3)
        for (token in tokens) {
            val sliced = raw.substring(token.startOffset, token.endOffset).replace("\u200B", "")
            assertEquals("Offset drift for token=$token", token.text, sliced)
        }
    }

    @Test
    fun customUrlCleanRuleDoesNotSwallowWholeLineInWordOrSentenceMode() {
        val rule = UrlCleanRule(id = "star", name = "star", pattern = """\*+""", replacement = "")
        val raw = "第一句 https://a.com/***1。第二句 https://b.com/***2！"
        val words = BigBangTokenizer.tokenize(raw, listOf(rule))
        val urls = words.filter { it.kind == TokenKind.URL }.map { it.text }
        assertEquals(listOf("https://a.com/1", "https://b.com/2"), urls)
        assertTrue(words.any { it.text.contains("第一") || it.text == "第一句" })
        assertTrue(words.any { it.text.contains("第二") || it.text == "第二句" })

        val sentences = BigBangTokenizer.tokenizeBySentence(raw, listOf(rule))
        assertEquals(2, sentences.size)
    }

    @Test
    fun computeTextAnchorRatioHandlesNormalScrolledAndOutOfBoundsViews() {
        assertEquals(-1f, computeTextAnchorRatio(tapY = -1f, viewTopOnScreen = 100, viewHeight = 500), 0.001f)
        assertEquals(-1f, computeTextAnchorRatio(tapY = 200f, viewTopOnScreen = 100, viewHeight = 0, layoutHeight = 0), 0.001f)

        // Normal TextView
        assertEquals(0.5f, computeTextAnchorRatio(tapY = 350f, viewTopOnScreen = 100, viewHeight = 500), 0.001f)

        // Scrolled long TextView extending above screen top (viewTopOnScreen < 0)
        assertEquals(
            1700f / 3000f,
            computeTextAnchorRatio(tapY = 500f, viewTopOnScreen = -1200, viewHeight = 3000),
            0.001f
        )

        // Internally scrollable TextView (layoutHeight > viewHeight, contentScrollY > 0)
        assertEquals(
            (400f + 1200f - 20f) / 2400f,
            computeTextAnchorRatio(
                tapY = 500f,
                viewTopOnScreen = 100,
                viewHeight = 800,
                contentScrollY = 1200,
                paddingTop = 20,
                layoutHeight = 2400
            ),
            0.001f
        )

        // Clamp out-of-bounds taps
        assertEquals(0f, computeTextAnchorRatio(tapY = 10f, viewTopOnScreen = 100, viewHeight = 500), 0.001f)
        assertEquals(1f, computeTextAnchorRatio(tapY = 999f, viewTopOnScreen = 100, viewHeight = 500), 0.001f)

        // End-to-end: computed ratio resolves to the expected paragraph
        val raw = """
            第一段很长的介绍文字用来占位，模拟真实信息流里的长文内容第一段第一段。
            第二段继续补充细节说明，确保段落比例落在中间区域第二段第二段第二段。
            第三段是收尾总结，位置在最底部区域第三段第三段第三段第三段第三段。
        """.trimIndent()
        val tokens = BigBangTokenizer.tokenize(raw)
        val midRatio = computeTextAnchorRatio(tapY = 300f, viewTopOnScreen = 150, viewHeight = 300)
        assertEquals(1, BigBangTokenizer.resolveAnchorParagraph(tokens, anchorParagraphRatio = midRatio, rawText = raw))
        val endRatio = computeTextAnchorRatio(tapY = 440f, viewTopOnScreen = 150, viewHeight = 300)
        assertEquals(2, BigBangTokenizer.resolveAnchorParagraph(tokens, anchorParagraphRatio = endRatio, rawText = raw))
    }
}
