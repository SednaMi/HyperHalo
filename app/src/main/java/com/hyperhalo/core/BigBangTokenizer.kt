package com.hyperhalo.core

import java.text.BreakIterator
import java.util.Locale
import kotlin.math.ceil

enum class TokenKind {
    WORD,
    URL,
    PUNCT
}

enum class BigBangMode {
    WORD,
    SENTENCE
}

data class BigBangToken(
    val index: Int,
    val text: String,
    val kind: TokenKind,
    val paragraphIndex: Int = 0,
    val startOffset: Int = 0,
    val endOffset: Int = 0
)

/**
 * Pure Kotlin/Java offline tokenizer for HyperHalo BigBang (文字大爆炸).
 * Zero NDK / native dependencies; preserves original line breaks/paragraphs,
 * merges consecutive punctuation clusters, removes empty/invisible capsules,
 * and preserves URLs and compound ASCII tokens unbroken.
 */
object BigBangTokenizer {

    // Keep bracketed emoji/sticker tags like [酷币], [滑稽], [doge] and compound ASCII tokens unbroken.
    private val atomicSegmentRegex = Regex(
        """\[[^\s\[\]]{1,12}\]|[A-Za-z0-9]+(?:[._\-+@][A-Za-z0-9]+)+"""
    )
    private val invisibleCharsRegex = Regex("""[\u200B\u200C\u200E\u200F\u202A-\u202E\u2060\uFEFF]""")

    private val cjkParticles = setOf(
        '的', '了', '在', '是', '和', '与', '或', '把', '被',
        '给', '向', '去', '到', '从', '对', '但', '而', '及', '等'
    )

    fun tokenize(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): List<BigBangToken> {
        if (rawText.isBlank()) return emptyList()

        val result = mutableListOf<BigBangToken>()
        val len = rawText.length
        var lineStart = 0
        var paragraphIndex = 0

        while (lineStart <= len) {
            var lineEnd = lineStart
            while (lineEnd < len && rawText[lineEnd] != '\n' && rawText[lineEnd] != '\r') {
                lineEnd++
            }
            val line = rawText.substring(lineStart, lineEnd)
            val beforeCount = result.size
            if (line.isNotBlank()) {
                tokenizeParagraphLine(
                    line = line,
                    baseOffset = lineStart,
                    paragraphIndex = paragraphIndex,
                    customCleanRules = customCleanRules,
                    out = result
                )
            }
            if (result.size > beforeCount) {
                paragraphIndex++
            }

            if (lineEnd >= len) break
            lineStart = if (rawText[lineEnd] == '\r' && lineEnd + 1 < len && rawText[lineEnd + 1] == '\n') {
                lineEnd + 2
            } else {
                lineEnd + 1
            }
        }

        return mergeConsecutivePunctuation(result)
    }

    private val versionOrDecimalRegex = Regex("""v?\d+(?:\.\d+)+""", RegexOption.IGNORE_CASE)
    private val commonAbbrevRegex = Regex(
        """\b(?:Mr|Mrs|Ms|Dr|Prof|St|Jr|Sr|vs|etc|e\.g|i\.e|U\.S|U\.K|No)\.""",
        RegexOption.IGNORE_CASE
    )
    private val leadingListMarkerRegex = Regex("""^\s*\d{1,3}\.\s+""")
    private val sentenceClosingChars = setOf('”', '’', '」', '』', '》', '）', ')', ']', '"', '\'')
    private val fullWidthTerminators = setOf('。', '！', '？', '；')
    private val asciiTerminators = setOf('.', '!', '?', ';')

    fun tokenizeBySentence(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): List<BigBangToken> {
        if (rawText.isBlank()) return emptyList()

        val result = mutableListOf<BigBangToken>()
        val len = rawText.length
        var lineStart = 0
        var paragraphIndex = 0

        while (lineStart <= len) {
            var lineEnd = lineStart
            while (lineEnd < len && rawText[lineEnd] != '\n' && rawText[lineEnd] != '\r') {
                lineEnd++
            }
            val line = rawText.substring(lineStart, lineEnd)
            val beforeCount = result.size
            if (line.isNotBlank()) {
                splitLineIntoSentences(
                    line = line,
                    baseOffset = lineStart,
                    paragraphIndex = paragraphIndex,
                    customCleanRules = customCleanRules,
                    out = result
                )
            }
            if (result.size > beforeCount) {
                paragraphIndex++
            }

            if (lineEnd >= len) break
            lineStart = if (rawText[lineEnd] == '\r' && lineEnd + 1 < len && rawText[lineEnd + 1] == '\n') {
                lineEnd + 2
            } else {
                lineEnd + 1
            }
        }

        return result
    }

    private fun splitLineIntoSentences(
        line: String,
        baseOffset: Int,
        paragraphIndex: Int,
        customCleanRules: List<UrlCleanRule>,
        out: MutableList<BigBangToken>
    ) {
        val protectedRanges = mutableListOf<IntRange>()
        UrlExtractor.findUrlSpans(line, customCleanRules).forEach { span ->
            if (span.end > span.start) protectedRanges += span.start until span.end
        }
        versionOrDecimalRegex.findAll(line).forEach { m ->
            protectedRanges += m.range
        }
        commonAbbrevRegex.findAll(line).forEach { m ->
            protectedRanges += m.range
        }
        leadingListMarkerRegex.find(line)?.let { m ->
            protectedRanges += m.range
        }

        protectedRanges.sortBy { it.first }
        var protIdx = 0
        fun isProtected(idx: Int): Boolean {
            while (protIdx < protectedRanges.size && protectedRanges[protIdx].last < idx) {
                protIdx++
            }
            var j = protIdx
            while (j < protectedRanges.size && protectedRanges[j].first <= idx) {
                if (idx in protectedRanges[j]) return true
                j++
            }
            return false
        }

        var segStart = 0
        var i = 0
        val len = line.length
        while (i < len) {
            val ch = line[i]
            var splitEnd = -1

            if (!isProtected(i)) {
                when {
                    ch in fullWidthTerminators -> {
                        var end = i + 1
                        while (end < len && line[end] in fullWidthTerminators) end++
                        while (end < len && line[end] in sentenceClosingChars) end++
                        splitEnd = end
                    }

                    ch == '…' -> {
                        var end = i + 1
                        while (end < len && line[end] == '…') end++
                        val hasEllipsisRun = (end - i) >= 2
                        if (hasEllipsisRun) {
                            while (end < len && line[end] in sentenceClosingChars) end++
                            var k = end
                            var restHasContent = false
                            while (k < len) {
                                if (!line[k].isWhitespace()) {
                                    restHasContent = true
                                    break
                                }
                                k++
                            }
                            if (restHasContent) {
                                splitEnd = end
                            } else {
                                i = end
                                continue
                            }
                        }
                    }

                    ch in asciiTerminators -> {
                        val nextIdx = i + 1
                        val nextCh = if (nextIdx < len) line[nextIdx] else null
                        val validBoundary = nextCh == null ||
                            nextCh.isWhitespace() ||
                            nextCh in sentenceClosingChars ||
                            isCjkChar(nextCh)
                        if (validBoundary) {
                            var end = nextIdx
                            while (end < len && line[end] in asciiTerminators) end++
                            while (end < len && line[end] in sentenceClosingChars) end++
                            splitEnd = end
                        }
                    }
                }
            }

            if (splitEnd > segStart) {
                emitSentenceToken(line, segStart, splitEnd, baseOffset, paragraphIndex, out)
                segStart = splitEnd
                i = splitEnd
            } else {
                i++
            }
        }

        if (segStart < len) {
            emitSentenceToken(line, segStart, len, baseOffset, paragraphIndex, out)
        }
    }

    private fun emitSentenceToken(
        line: String,
        rawStart: Int,
        rawEnd: Int,
        baseOffset: Int,
        paragraphIndex: Int,
        out: MutableList<BigBangToken>
    ) {
        var s = rawStart
        var e = rawEnd
        while (s < e && (line[s].isWhitespace() || line[s] in "\u200B\u200C\u200D\u2060\uFEFF")) s++
        while (e > s && (line[e - 1].isWhitespace() || line[e - 1] in "\u200B\u200C\u200D\u2060\uFEFF")) e--
        if (s >= e) return
        val clean = cleanVisibleToken(line.substring(s, e))
        if (clean.isEmpty()) return
        out += BigBangToken(
            index = out.size,
            text = clean,
            kind = TokenKind.WORD,
            paragraphIndex = paragraphIndex,
            startOffset = baseOffset + s,
            endOffset = baseOffset + e
        )
    }

    fun mapSelectionAcrossModes(
        sourceTokens: List<BigBangToken>,
        selectedIndices: Set<Int>,
        targetTokens: List<BigBangToken>
    ): Set<Int> {
        if (sourceTokens.isEmpty() || selectedIndices.isEmpty() || targetTokens.isEmpty()) {
            return emptySet()
        }
        val selectedSpans = sourceTokens
            .filter { it.index in selectedIndices && it.endOffset > it.startOffset }
            .map { it.startOffset to it.endOffset }
            .sortedBy { it.first }
        if (selectedSpans.isEmpty()) return emptySet()

        val mergedSpans = ArrayList<Pair<Int, Int>>(selectedSpans.size)
        for (span in selectedSpans) {
            val prev = mergedSpans.lastOrNull()
            if (prev != null && span.first <= prev.second) {
                mergedSpans[mergedSpans.lastIndex] = prev.first to maxOf(prev.second, span.second)
            } else {
                mergedSpans.add(span)
            }
        }

        val sortedTargets = targetTokens
            .filter { it.endOffset > it.startOffset }
            .sortedBy { it.startOffset }
        val mapped = linkedSetOf<Int>()
        var spanIdx = 0
        for (target in sortedTargets) {
            while (spanIdx < mergedSpans.size && mergedSpans[spanIdx].second <= target.startOffset) {
                spanIdx++
            }
            if (spanIdx < mergedSpans.size && target.startOffset < mergedSpans[spanIdx].second && target.endOffset > mergedSpans[spanIdx].first) {
                mapped.add(target.index)
            }
        }
        return mapped
    }

    private fun isCjkChar(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'

    private const val ESTIMATED_CHARS_PER_LINE = 22f

    private data class ParagraphVisualSpan(
        val paragraphIndex: Int,
        val topLine: Float,
        val bottomLine: Float
    )

    /**
     * Resolves the paragraph index nearest to [anchorCharOffset] (exact TextView offset)
     * or [anchorParagraphRatio] (0f..1f estimated from touchY inside contentRect).
     */
    fun resolveAnchorParagraph(
        tokens: List<BigBangToken>,
        anchorCharOffset: Int = -1,
        anchorParagraphRatio: Float = -1f,
        rawText: String = ""
    ): Int {
        if (tokens.isEmpty()) return -1
        if (anchorCharOffset >= 0) {
            val exact = tokens.firstOrNull { anchorCharOffset in it.startOffset..it.endOffset }
            if (exact != null) return exact.paragraphIndex
            val nearest = tokens.minByOrNull { token ->
                when {
                    anchorCharOffset < token.startOffset -> token.startOffset - anchorCharOffset
                    anchorCharOffset > token.endOffset -> anchorCharOffset - token.endOffset
                    else -> 0
                }
            }
            if (nearest != null) return nearest.paragraphIndex
        }
        if (anchorParagraphRatio in 0f..1f) {
            val maxPara = tokens.maxOf { it.paragraphIndex }
            if (maxPara <= 0) return 0
            val (spans, totalLines) = if (rawText.isNotBlank()) {
                buildVisualSpansFromRawText(rawText)
            } else {
                buildVisualSpansFromTokens(tokens)
            }
            if (spans.isEmpty() || totalLines <= 0f) return 0
            val targetLine = anchorParagraphRatio.coerceIn(0f, 1f) * totalLines
            val hit = spans.firstOrNull { targetLine in it.topLine..it.bottomLine }
                ?: spans.minByOrNull { span ->
                    when {
                        targetLine < span.topLine -> span.topLine - targetLine
                        targetLine > span.bottomLine -> targetLine - span.bottomLine
                        else -> 0f
                    }
                }
            return (hit?.paragraphIndex ?: 0).coerceIn(0, maxPara)
        }
        return -1
    }

    private fun estimateVisualWidth(text: String): Float {
        var width = 0f
        for (ch in text) {
            width += when {
                ch.isWhitespace() -> 0.4f
                ch.code < 128 -> 0.55f
                else -> 1.0f
            }
        }
        return width
    }

    private fun buildVisualSpansFromRawText(rawText: String): Pair<List<ParagraphVisualSpan>, Float> {
        val spans = mutableListOf<ParagraphVisualSpan>()
        val len = rawText.length
        var lineStart = 0
        var paragraphIndex = 0
        var cursorLine = 0f

        while (lineStart <= len) {
            var lineEnd = lineStart
            while (lineEnd < len && rawText[lineEnd] != '\n' && rawText[lineEnd] != '\r') {
                lineEnd++
            }
            val line = rawText.substring(lineStart, lineEnd)
            val cleaned = cleanVisibleToken(line)
            if (cleaned.isNotEmpty()) {
                val lineCount = ceil(estimateVisualWidth(cleaned) / ESTIMATED_CHARS_PER_LINE).coerceAtLeast(1f)
                val top = cursorLine
                val bottom = top + lineCount
                spans += ParagraphVisualSpan(paragraphIndex, top, bottom)
                cursorLine = bottom + 0.35f
                paragraphIndex++
            } else if (spans.isNotEmpty()) {
                cursorLine += 1.0f
            }

            if (lineEnd >= len) break
            lineStart = if (rawText[lineEnd] == '\r' && lineEnd + 1 < len && rawText[lineEnd + 1] == '\n') {
                lineEnd + 2
            } else {
                lineEnd + 1
            }
        }
        if (spans.isEmpty()) return emptyList<ParagraphVisualSpan>() to 0f
        val totalLines = maxOf(spans.last().bottomLine, cursorLine - 0.35f).coerceAtLeast(1f)
        return spans to totalLines
    }

    private fun buildVisualSpansFromTokens(tokens: List<BigBangToken>): Pair<List<ParagraphVisualSpan>, Float> {
        val grouped = tokens.groupBy { it.paragraphIndex }.toSortedMap()
        if (grouped.isEmpty()) return emptyList<ParagraphVisualSpan>() to 0f
        val spans = mutableListOf<ParagraphVisualSpan>()
        var cursorLine = 0f
        for ((paraIdx, paraTokens) in grouped) {
            var width = 0f
            for (token in paraTokens) {
                width += estimateVisualWidth(token.text)
            }
            val lineCount = ceil(width / ESTIMATED_CHARS_PER_LINE).coerceAtLeast(1f)
            val top = cursorLine
            val bottom = top + lineCount
            spans += ParagraphVisualSpan(paraIdx, top, bottom)
            cursorLine = bottom + 0.35f
        }
        val totalLines = spans.last().bottomLine.coerceAtLeast(1f)
        return spans to totalLines
    }

    fun joinSelectedTokens(tokens: List<BigBangToken>, selectedIndices: Set<Int>): String {
        if (tokens.isEmpty() || selectedIndices.isEmpty()) return ""
        val selected = tokens
            .filter { it.index in selectedIndices }
            .sortedBy { it.index }
        if (selected.isEmpty()) return ""

        val sb = StringBuilder()
        var prevToken: BigBangToken? = null
        for (token in selected) {
            val current = token.text
            if (current.isEmpty()) continue
            if (prevToken != null) {
                if (token.paragraphIndex != prevToken.paragraphIndex) {
                    sb.append('\n')
                } else if (!shouldConcatenateUrlFragment(prevToken, token) &&
                    needsSpaceBetween(prevToken.text, current)
                ) {
                    sb.append(' ')
                }
            }
            sb.append(current)
            prevToken = token
        }
        return sb.toString()
    }

    private fun tokenizeParagraphLine(
        line: String,
        baseOffset: Int,
        paragraphIndex: Int,
        customCleanRules: List<UrlCleanRule>,
        out: MutableList<BigBangToken>
    ) {
        val urlSpans = UrlExtractor.findUrlSpans(line, customCleanRules).sortedBy { it.start }
        var cursor = 0
        for (span in urlSpans) {
            if (span.start < cursor) continue
            if (span.start > cursor) {
                appendNonUrlSegment(
                    segment = line.substring(cursor, span.start),
                    baseOffset = baseOffset + cursor,
                    paragraphIndex = paragraphIndex,
                    out = out
                )
            }
            val urlText = cleanVisibleToken(span.rawText)
            if (urlText.isNotEmpty()) {
                out += BigBangToken(
                    index = out.size,
                    text = urlText,
                    kind = TokenKind.URL,
                    paragraphIndex = paragraphIndex,
                    startOffset = baseOffset + span.start,
                    endOffset = baseOffset + span.end
                )
            }
            cursor = span.end
        }
        if (cursor < line.length) {
            appendNonUrlSegment(
                segment = line.substring(cursor),
                baseOffset = baseOffset + cursor,
                paragraphIndex = paragraphIndex,
                out = out
            )
        }
    }

    private fun appendNonUrlSegment(
        segment: String,
        baseOffset: Int,
        paragraphIndex: Int,
        out: MutableList<BigBangToken>
    ) {
        if (segment.isBlank()) return

        var cursor = 0
        for (match in atomicSegmentRegex.findAll(segment)) {
            val start = match.range.first
            val end = match.range.last + 1
            if (start < cursor) continue
            if (start > cursor) {
                appendBreakIteratorSegment(
                    segment = segment.substring(cursor, start),
                    baseOffset = baseOffset + cursor,
                    paragraphIndex = paragraphIndex,
                    out = out
                )
            }
            val value = cleanVisibleToken(match.value)
            if (value.isNotEmpty()) {
                out += BigBangToken(
                    index = out.size,
                    text = value,
                    kind = TokenKind.WORD,
                    paragraphIndex = paragraphIndex,
                    startOffset = baseOffset + start,
                    endOffset = baseOffset + end
                )
            }
            cursor = end
        }
        if (cursor < segment.length) {
            appendBreakIteratorSegment(
                segment = segment.substring(cursor),
                baseOffset = baseOffset + cursor,
                paragraphIndex = paragraphIndex,
                out = out
            )
        }
    }

    private val wordBreakIterator = ThreadLocal.withInitial {
        BreakIterator.getWordInstance(Locale.CHINA)
    }
    private val mergeableExpressivePunct = setOf('!', '?', '！', '？', '…', '.', '。', '-', '—', '~', '～')

    private fun isInvisibleOrSpace(ch: Char): Boolean {
        return ch.isWhitespace() ||
            ch in '\u202A'..'\u202E' ||
            ch in "\u200B\u200C\u200E\u200F\u2060\uFEFF"
    }

    private fun appendBreakIteratorSegment(
        segment: String,
        baseOffset: Int,
        paragraphIndex: Int,
        out: MutableList<BigBangToken>
    ) {
        if (segment.isBlank()) return

        val iterator = wordBreakIterator.get() ?: BreakIterator.getWordInstance(Locale.CHINA)
        iterator.setText(segment)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val piece = cleanVisibleToken(segment.substring(start, end))
            if (piece.isNotEmpty()) {
                if (isPunctuationOnly(piece)) {
                    out += BigBangToken(
                        index = out.size,
                        text = piece,
                        kind = TokenKind.PUNCT,
                        paragraphIndex = paragraphIndex,
                        startOffset = baseOffset + start,
                        endOffset = baseOffset + end
                    )
                } else if (piece.length > 6 && isPureCjk(piece)) {
                    var segPos = start
                    for (sub in refineLongCjkToken(piece)) {
                        val cleanSub = cleanVisibleToken(sub)
                        if (cleanSub.isNotEmpty()) {
                            while (segPos < end && isInvisibleOrSpace(segment[segPos])) {
                                segPos++
                            }
                            val subStart = segPos
                            var matched = 0
                            while (segPos < end && matched < cleanSub.length) {
                                if (isInvisibleOrSpace(segment[segPos])) {
                                    segPos++
                                } else {
                                    segPos++
                                    matched++
                                }
                            }
                            val subEnd = segPos.coerceAtLeast(subStart)
                            out += BigBangToken(
                                index = out.size,
                                text = cleanSub,
                                kind = TokenKind.WORD,
                                paragraphIndex = paragraphIndex,
                                startOffset = baseOffset + subStart,
                                endOffset = baseOffset + subEnd
                            )
                        }
                    }
                } else {
                    out += BigBangToken(
                        index = out.size,
                        text = piece,
                        kind = TokenKind.WORD,
                        paragraphIndex = paragraphIndex,
                        startOffset = baseOffset + start,
                        endOffset = baseOffset + end
                    )
                }
            }
            start = end
            end = iterator.next()
        }
    }

    private fun canMergePunctPair(prevText: String, nextText: String): Boolean {
        if (prevText.isEmpty() || nextText.isEmpty()) return false
        val allSameChar = prevText.all { it == prevText[0] } && nextText.all { it == prevText[0] }
        if (allSameChar) {
            val ch = prevText[0]
            return ch in mergeableExpressivePunct
        }
        return prevText.all { it in mergeableExpressivePunct } &&
            nextText.all { it in mergeableExpressivePunct } &&
            prevText.all { it == '!' || it == '?' || it == '！' || it == '？' } &&
            nextText.all { it == '!' || it == '?' || it == '！' || it == '？' }
    }

    /**
     * Merges consecutive expressive punctuation tokens in the same paragraph (e.g. "……", "?!", "---", "——")
     * when they are strictly adjacent in the original string without merging brackets/quotes,
     * and re-indexes sequentially without gaps.
     */
    private fun mergeConsecutivePunctuation(rawTokens: List<BigBangToken>): List<BigBangToken> {
        if (rawTokens.isEmpty()) return emptyList()
        val merged = ArrayList<BigBangToken>(rawTokens.size)
        for (token in rawTokens) {
            val clean = cleanVisibleToken(token.text)
            if (clean.isEmpty()) continue
            val prev = merged.lastOrNull()
            if (prev != null &&
                prev.kind == TokenKind.PUNCT &&
                token.kind == TokenKind.PUNCT &&
                prev.paragraphIndex == token.paragraphIndex &&
                token.startOffset == prev.endOffset &&
                prev.text.length + clean.length <= 6 &&
                canMergePunctPair(prev.text, clean)
            ) {
                merged[merged.lastIndex] = prev.copy(
                    text = prev.text + clean,
                    endOffset = maxOf(prev.endOffset, token.endOffset)
                )
            } else {
                merged += token.copy(index = merged.size, text = clean)
            }
        }
        return merged
    }

    private fun cleanVisibleToken(raw: String): String {
        val stripped = invisibleCharsRegex.replace(raw, "").trim()
        return if (stripped.all { it.isWhitespace() || Character.isISOControl(it) }) "" else stripped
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

    private fun isPunctuationOnly(text: String): Boolean {
        if (text.isEmpty()) return false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val type = Character.getType(cp)
            val isPunct = type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                type == Character.DASH_PUNCTUATION.toInt() ||
                type == Character.START_PUNCTUATION.toInt() ||
                type == Character.END_PUNCTUATION.toInt() ||
                type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.OTHER_PUNCTUATION.toInt()
            if (!isPunct) return false
            i += Character.charCount(cp)
        }
        return true
    }

    private fun isAsciiAlphaNum(ch: Char): Boolean =
        (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9')

    private fun shouldConcatenateUrlFragment(prev: BigBangToken, next: BigBangToken): Boolean {
        if (prev.kind != TokenKind.URL || next.kind != TokenKind.URL) return false
        return !next.text.startsWith("http://", ignoreCase = true) &&
            !next.text.startsWith("https://", ignoreCase = true)
    }

    private fun needsSpaceBetween(left: String, right: String): Boolean {
        if (left.isEmpty() || right.isEmpty()) return false
        val last = left.last()
        return (isAsciiAlphaNum(last) || last in ".!?;:,") && isAsciiAlphaNum(right.first())
    }
}
