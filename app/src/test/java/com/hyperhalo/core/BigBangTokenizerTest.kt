package com.hyperhalo.core

import org.junit.Assert.assertEquals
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
}
