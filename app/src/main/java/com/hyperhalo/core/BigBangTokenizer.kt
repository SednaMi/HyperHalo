package com.hyperhalo.core

import java.text.BreakIterator
import java.util.Locale

enum class TokenKind {
    WORD,
    URL,
    PUNCT
}

data class BigBangToken(
    val index: Int,
    val text: String,
    val kind: TokenKind
)

/**
 * Pure Kotlin/Java offline tokenizer for HyperHalo BigBang (文字大爆炸).
 * Zero NDK / native dependencies; preserves URLs and compound ASCII tokens unbroken.
 */
object BigBangTokenizer {

    private val compoundAsciiRegex = Regex("""[A-Za-z0-9]+(?:[._\-+@][A-Za-z0-9]+)+""")

    private val cjkParticles = setOf(
        '的', '了', '在', '是', '和', '与', '或', '把', '被',
        '给', '向', '去', '到', '从', '对', '但', '而', '及', '等'
    )

    fun tokenize(rawText: String): List<BigBangToken> {
        if (rawText.isBlank()) return emptyList()

        val result = mutableListOf<BigBangToken>()
        val urlSpans = UrlExtractor.findUrlSpans(rawText).sortedBy { it.start }

        var cursor = 0
        for (span in urlSpans) {
            if (span.start < cursor) continue
            if (span.start > cursor) {
                appendNonUrlSegment(rawText.substring(cursor, span.start), result)
            }
            val urlText = span.rawText.trim()
            if (urlText.isNotEmpty()) {
                result += BigBangToken(index = result.size, text = urlText, kind = TokenKind.URL)
            }
            cursor = span.end
        }
        if (cursor < rawText.length) {
            appendNonUrlSegment(rawText.substring(cursor), result)
        }

        return result
    }

    fun joinSelectedTokens(tokens: List<BigBangToken>, selectedIndices: Set<Int>): String {
        if (tokens.isEmpty() || selectedIndices.isEmpty()) return ""
        val selected = tokens
            .filter { it.index in selectedIndices }
            .sortedBy { it.index }
        if (selected.isEmpty()) return ""

        val sb = StringBuilder()
        var prevText: String? = null
        for (token in selected) {
            val current = token.text
            if (current.isEmpty()) continue
            if (prevText != null && needsSpaceBetween(prevText, current)) {
                sb.append(' ')
            }
            sb.append(current)
            prevText = current
        }
        return sb.toString()
    }

    private fun appendNonUrlSegment(segment: String, out: MutableList<BigBangToken>) {
        if (segment.isBlank()) return

        var cursor = 0
        for (match in compoundAsciiRegex.findAll(segment)) {
            val start = match.range.first
            val end = match.range.last + 1
            if (start < cursor) continue
            if (start > cursor) {
                appendBreakIteratorSegment(segment.substring(cursor, start), out)
            }
            val value = match.value
            if (value.isNotEmpty()) {
                out += BigBangToken(index = out.size, text = value, kind = TokenKind.WORD)
            }
            cursor = end
        }
        if (cursor < segment.length) {
            appendBreakIteratorSegment(segment.substring(cursor), out)
        }
    }

    private fun appendBreakIteratorSegment(segment: String, out: MutableList<BigBangToken>) {
        if (segment.isBlank()) return

        val iterator = BreakIterator.getWordInstance(Locale.CHINA)
        iterator.setText(segment)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val piece = segment.substring(start, end).trim()
            if (piece.isNotEmpty()) {
                if (isPunctuationOnly(piece)) {
                    out += BigBangToken(index = out.size, text = piece, kind = TokenKind.PUNCT)
                } else if (piece.length > 6 && isPureCjk(piece)) {
                    for (sub in refineLongCjkToken(piece)) {
                        out += BigBangToken(index = out.size, text = sub, kind = TokenKind.WORD)
                    }
                } else {
                    out += BigBangToken(index = out.size, text = piece, kind = TokenKind.WORD)
                }
            }
            start = end
            end = iterator.next()
        }
    }

    private fun refineLongCjkToken(token: String): List<String> {
        val parts = mutableListOf<String>()
        val buf = StringBuilder()
        var splitByParticle = false

        for (ch in token) {
            if (ch in cjkParticles) {
                splitByParticle = true
                if (buf.isNotEmpty()) {
                    parts += buf.toString()
                    buf.setLength(0)
                }
                parts += ch.toString()
            } else {
                buf.append(ch)
            }
        }
        if (buf.isNotEmpty()) {
            parts += buf.toString()
        }

        if (!splitByParticle) {
            return chunkLongCjk(token)
        }

        val refined = mutableListOf<String>()
        for (part in parts) {
            if (part.length > 8) {
                refined += chunkLongCjk(part)
            } else {
                refined += part
            }
        }
        return refined
    }

    private fun chunkLongCjk(text: String): List<String> {
        val chunks = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            val remaining = text.length - i
            val step = when {
                remaining <= 4 -> remaining
                remaining == 5 -> 3
                remaining == 6 -> 3
                else -> 4
            }
            chunks += text.substring(i, i + step)
            i += step
        }
        return chunks
    }

    private fun isPureCjk(text: String): Boolean =
        text.all { ch -> ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' }

    private fun isPunctuationOnly(text: String): Boolean =
        text.all { ch -> !ch.isLetterOrDigit() && !ch.isWhitespace() }

    private fun isAsciiAlphaNum(ch: Char): Boolean =
        (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9')

    private fun needsSpaceBetween(left: String, right: String): Boolean {
        if (left.isEmpty() || right.isEmpty()) return false
        return isAsciiAlphaNum(left.last()) && isAsciiAlphaNum(right.first())
    }
}
