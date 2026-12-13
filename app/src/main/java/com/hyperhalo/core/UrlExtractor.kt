package com.hyperhalo.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/**
 * Extracts and normalizes explicit http(s) URLs and bare-domain URLs from mixed CJK/ASCII text,
 * and resolves the user's default browser package.
 */
object UrlExtractor {

    data class UrlSpan(
        val start: Int,
        val end: Int,
        val rawText: String,
        val normalizedUrl: String
    )

    private const val TLD_ALTERNATION =
        "com|cn|net|org|io|dev|app|me|tv|cc|co|ai|gg|top|xyz|vip|icu|info|edu|gov|hk|tw|jp|uk|de|fr|ru|kr"

    private val URL_REGEX = Regex(
        """(?i)(https?://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+)|((?<![A-Za-z0-9_@/.])(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+(?:$TLD_ALTERNATION)(?::\d+)?(?:[/?#][A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]*)?(?![A-Za-z0-9_-]|\.[A-Za-z0-9]))"""
    )

    private val TRAILING_ASCII_PUNCTUATION = setOf('.', ',', ';', ':', '!', '?', '\'', '"', '}')

    private val PREFERRED_BROWSER_PACKAGES = listOf(
        "com.android.browser",
        "com.mi.globalbrowser",
        "com.android.chrome",
        "com.microsoft.emmx",
        "com.quark.browser",
        "org.mozilla.firefox",
        "com.UCMobile",
        "com.tencent.mtt",
        "mark.via",
        "com.kiwibrowser.browser",
        "com.brave.browser"
    )

    private class DeobfuscatedText(
        val cleaned: String,
        val origStarts: IntArray,
        val origEnds: IntArray
    )

    private val bracketEmojiRegex = Regex("""\[[\u4E00-\u9FFF]{1,6}\]""")

    fun findUrlSpans(text: String): List<UrlSpan> {
        if (text.isBlank()) return emptyList()
        val view = buildDeobfuscatedView(text)
        if (view.cleaned.isEmpty()) return emptyList()

        val spans = mutableListOf<UrlSpan>()
        for (match in URL_REGEX.findAll(view.cleaned)) {
            val rawCandidate = match.value
            val cleaned = trimTrailingDelimiters(rawCandidate)
            if (cleaned.isEmpty()) continue
            if (!isValidCandidate(cleaned)) continue
            val cStart = match.range.first
            val cEndInclusive = cStart + cleaned.length - 1
            val origStart = view.origStarts[cStart]
            val origEnd = view.origEnds[cEndInclusive]
            spans += UrlSpan(
                start = origStart,
                end = origEnd,
                rawText = cleaned,
                normalizedUrl = normalizeUrl(cleaned)
            )
        }
        return spans
    }

    fun extractFirstUrl(text: String): String? = findUrlSpans(text).firstOrNull()?.normalizedUrl

    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    fun resolveDefaultBrowserPackage(context: Context): String? {
        val pm = context.packageManager ?: return null
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.example.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }

        fun isValidBrowser(pkg: String?, activityName: String?): Boolean {
            if (pkg.isNullOrBlank()) return false
            if (pkg == "android" || pkg == "com.android.internal.app" || pkg == context.packageName) {
                return false
            }
            if (activityName?.contains("ResolverActivity", ignoreCase = true) == true) {
                return false
            }
            return true
        }

        val defaultInfo = runCatching {
            pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        val defaultPkg = defaultInfo?.activityInfo?.packageName
        val defaultAct = defaultInfo?.activityInfo?.name
        if (isValidBrowser(defaultPkg, defaultAct)) {
            return defaultPkg
        }

        val candidates = runCatching {
            pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName
                val act = info.activityInfo?.name
                if (isValidBrowser(pkg, act)) pkg else null
            }
            .distinct()

        if (candidates.isEmpty()) return null
        return PREFERRED_BROWSER_PACKAGES.firstOrNull { it in candidates } ?: candidates.first()
    }

    private fun trimTrailingDelimiters(raw: String): String {
        var current = raw
        while (current.isNotEmpty()) {
            val last = current.last()
            val shouldStrip = when {
                last in TRAILING_ASCII_PUNCTUATION -> true
                last == ')' -> current.count { it == ')' } > current.count { it == '(' }
                last == ']' -> current.count { it == ']' } > current.count { it == '[' }
                else -> false
            }
            if (shouldStrip) {
                current = current.dropLast(1)
            } else {
                break
            }
        }
        return current
    }

    private fun buildDeobfuscatedView(text: String): DeobfuscatedText {
        val n = text.length
        val sb = StringBuilder(n)
        val starts = IntArray(n)
        val ends = IntArray(n)
        var outLen = 0
        var i = 0

        while (i < n) {
            val bridgeEnd = consumeBridgeCluster(text, i)
            if (bridgeEnd > i) {
                var wsLeftCount = 0
                while (wsLeftCount < outLen) {
                    val ch = sb[outLen - 1 - wsLeftCount]
                    if (ch == ' ' || ch == '\t') wsLeftCount++ else break
                }
                val leftChar = if (outLen - wsLeftCount > 0) sb[outLen - wsLeftCount - 1] else null
                var wsRightEnd = bridgeEnd
                while (wsRightEnd < n && (text[wsRightEnd] == ' ' || text[wsRightEnd] == '\t')) {
                    wsRightEnd++
                }
                val rightChar = text.getOrNull(wsRightEnd)

                val shouldBridge = leftChar != null &&
                    rightChar != null &&
                    isUrlAsciiChar(leftChar) &&
                    isUrlAsciiChar(rightChar) &&
                    (wsLeftCount == 0 ||
                        wsRightEnd == bridgeEnd ||
                        isUrlStructuralChar(leftChar) ||
                        isUrlStructuralChar(rightChar))

                if (shouldBridge) {
                    outLen -= wsLeftCount
                    sb.setLength(outLen)
                    i = wsRightEnd
                    continue
                }

                while (i < bridgeEnd) {
                    sb.append(text[i])
                    starts[outLen] = i
                    ends[outLen] = i + 1
                    outLen++
                    i++
                }
                continue
            }

            sb.append(text[i])
            starts[outLen] = i
            ends[outLen] = i + 1
            outLen++
            i++
        }

        return DeobfuscatedText(
            cleaned = sb.toString(),
            origStarts = starts,
            origEnds = ends
        )
    }

    private fun consumeBridgeCluster(text: String, pos: Int): Int {
        val n = text.length
        if (pos >= n) return -1
        var cur = pos
        var matched = false

        while (cur < n) {
            if (text[cur] == '[') {
                val m = bracketEmojiRegex.matchAt(text, cur)
                if (m != null) {
                    cur = m.range.last + 1
                    matched = true
                    continue
                }
            }
            val cp = text.codePointAt(cur)
            if (isBridgeCodePoint(cp)) {
                cur += Character.charCount(cp)
                matched = true
                continue
            }
            break
        }
        return if (matched) cur else -1
    }

    private fun isBridgeCodePoint(cp: Int): Boolean {
        return cp in 0x200B..0x200D ||
            cp == 0xFEFF ||
            cp in 0xFE00..0xFE0F ||
            cp == 0x20E3 ||
            cp in 0x1F000..0x1FAFF ||
            cp in 0x2300..0x27BF ||
            cp in 0x2B00..0x2BFF ||
            cp == 0x2934 ||
            cp == 0x2935 ||
            cp == 0x3030 ||
            cp == 0x303D ||
            cp == 0x3297 ||
            cp == 0x3299 ||
            cp in 0xE0020..0xE007F
    }

    private fun isUrlAsciiChar(c: Char): Boolean {
        return c in 'A'..'Z' ||
            c in 'a'..'z' ||
            c in '0'..'9' ||
            c in "-._~:/?#[]@!$&'()*+,;=%"
    }

    private fun isUrlStructuralChar(c: Char): Boolean = c in "/.?&=#:-_"

    private fun isValidCandidate(candidate: String): Boolean {
        val lower = candidate.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val withoutScheme = candidate.substringAfter("://")
            val authority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            val host = authority.substringAfterLast('@').substringBefore(':')
            return host.isNotEmpty() && host.any { it.isLetterOrDigit() }
        }
        return candidate.contains('.')
    }
}
