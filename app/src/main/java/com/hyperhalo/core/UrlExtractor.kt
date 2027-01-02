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
        "com|cn|net|org|io|dev|app|me|tv|cc|co|ai|gg|top|xyz|vip|icu|info|edu|gov|hk|tw|jp|uk|de|fr|ru|kr|be|ly|to|la|im|site|online|tech|cloud|pro|link|gl|page|wiki|blog|shop|store"

    private val URL_REGEX = Regex(
        """(?i)(https?:?//[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+)|((?<![A-Za-z0-9_@/.])(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+(?:$TLD_ALTERNATION)(?::\d+)?(?:[/?#][A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]*)?(?![A-Za-z0-9_-]|\.[A-Za-z0-9]))"""
    )

    private val TRAILING_ASCII_PUNCTUATION = setOf('.', ',', ';', ':', '!', '?', '\'', '"', '}')

    private val UNIVERSAL_TRACKING_PARAMS = setOf(
        "spm", "spm_id_from", "from_spmid", "vd_source",
        "share_source", "share_medium", "share_plat", "share_session_id",
        "share_tag", "share_from", "share_from_user_hidden", "share_token",
        "xhsshare", "appuid", "apptime", "xsec_source", "author_share",
        "buvid", "bbid", "fbclid", "gclid", "yclid", "mc_cid", "mc_eid",
        "igshid", "tt_from", "u_code", "iid", "did", "enter_from",
        "previous_page", "ut_sk", "suid", "bxsign", "sourcetype",
        "share_crt_v", "un_site", "sp_tk", "plat_id", "unique_k",
        "is_story_h5", "ref_src", "ref_url", "feature", "pp"
    )

    private val YOUTUBE_SPOTIFY_STRIP_PARAMS = setOf("si")
    private val X_TWITTER_STRIP_PARAMS = setOf("s", "t")
    private val BILIBILI_STRIP_PARAMS = setOf("ts", "mid", "msource", "from_source")
    private val XHS_STRIP_PARAMS = setOf(
        "xhsshare", "appuid", "apptime", "xsec_source",
        "share_from_user_hidden", "author_share", "type", "shareredid"
    )
    private val WECHAT_MP_STRIP_PARAMS = setOf(
        "scene", "subscene", "clicktime", "enterid",
        "sessionid", "srcid", "poc_token", "wx_header"
    )

    // Critical functional params that must NEVER be stripped for specific hosts.
    private val XHS_KEEP_PARAMS = setOf("xsec_token")
    private val WECHAT_MP_KEEP_PARAMS = setOf("__biz", "mid", "idx", "sn", "chksm")
    private val BILIBILI_KEEP_PARAMS = setOf("p", "t", "bvid", "aid", "page", "keyword")
    private val COMMERCE_KEEP_PARAMS = setOf("id", "itemid", "skuid", "goods_id", "q", "keyword")

    private const val MAX_SCAN_CHARS = 16_384
    private const val MAX_CLEAN_REGEX_CACHE = 64
    private val cleanRegexCacheLock = Any()
    private val cleanRegexCache = object : LinkedHashMap<String, Regex>(MAX_CLEAN_REGEX_CACHE + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?): Boolean =
            size > MAX_CLEAN_REGEX_CACHE
    }
    private const val BROWSER_CACHE_TTL_MS = 60_000L
    @Volatile
    private var cachedDefaultBrowserPkg: String? = null
    @Volatile
    private var cachedDefaultBrowserAtMs: Long = 0L
    @Volatile
    private var cachedDefaultBrowserValid: Boolean = false

    private fun getCachedCleanRegex(pattern: String): Regex {
        synchronized(cleanRegexCacheLock) {
            cleanRegexCache[pattern]?.let { return it }
        }
        val compiled = Regex(pattern)
        synchronized(cleanRegexCacheLock) {
            cleanRegexCache[pattern] = compiled
        }
        return compiled
    }

    internal fun maskUrlSpans(text: String, spans: List<UrlSpan>): String {
        if (spans.isEmpty()) return text
        val chars = text.toCharArray()
        for (span in spans) {
            val s = span.start.coerceIn(0, chars.size)
            val e = span.end.coerceIn(s, chars.size)
            for (i in s until e) {
                chars[i] = ' '
            }
        }
        return String(chars)
    }

    private val SHARE_CODE_REGEX = Regex(
        """(?:(?:提取码|提取碼|访问码|訪問碼|密码|密碼|口令|分享码)(?:[ \t]*[:：=][ \t]*|[ \t]+)?|(?<![A-Za-z])(?:pwd|passcode|code)(?:[ \t]*[:：=][ \t]*|[ \t]+))[\[\(（【「『]?([0-9A-Za-z]{4,8})(?![0-9A-Za-z])""",
        RegexOption.IGNORE_CASE
    )
    private val BAIDU_PAN_PATH_REGEX = Regex("""(?i)pan\.baidu\.com/s/""")
    private val URL_HAS_PWD_PARAM_REGEX = Regex("""(?i)[?&]pwd=""")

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

    private class CjkBridgeMatch(
        val wsLeftCount: Int,
        val nextIndex: Int
    )

    private val HORIZONTAL_WHITESPACE_REGEX = Regex("[ \\t]+")

    /**
     * Common single/double Chinese characters inserted inside URLs to bypass platform censorship
     * (e.g. "https://pan.baidu删.com/s/1去abc" or "b23去掉.tv/BV1xx").
     */
    private val NOISE_CJK_CHARS = setOf(
        '删', '去', '掉', '空', '格', '点', '防', '和', '谐', '吞', '屏', '蔽', '河', '蟹',
        '字', '中', '文', '汉', '符', '号', '加', '插', '入', '无', '视', '忽', '略', '剔', '除'
    )

    private val CONJUNCTION_CJK_SLICES = setOf("和", "与", "或", "及")

    fun findUrlSpans(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): List<UrlSpan> {
        if (rawText.isBlank()) return emptyList()
        val text = if (rawText.length > MAX_SCAN_CHARS) rawText.substring(0, MAX_SCAN_CHARS) else rawText

        // If the user explicitly configured custom clean rules and they modify the text,
        // extract from the cleaned text while preserving exact original character offsets.
        if (customCleanRules.any { it.enabled && it.pattern.isNotBlank() }) {
            val customTrack = applyCustomCleanRulesWithOffsets(text, customCleanRules)
            if (customTrack.cleaned != text && customTrack.cleaned.isNotBlank()) {
                val customView = buildDeobfuscatedView(customTrack.cleaned)
                val customSpans = mutableListOf<UrlSpan>()
                for (match in URL_REGEX.findAll(customView.cleaned)) {
                    val cleaned = trimTrailingDelimiters(match.value)
                    if (cleaned.isEmpty() || !isValidCandidate(cleaned)) continue
                    val cStart = match.range.first
                    val cEndInclusive = cStart + cleaned.length - 1
                    val trackStartIdx = customView.origStarts[cStart]
                        .coerceIn(0, customTrack.origStarts.lastIndex)
                    val trackEndIdx = (customView.origEnds[cEndInclusive] - 1)
                        .coerceIn(trackStartIdx, customTrack.origEnds.lastIndex)
                    val origStart = customTrack.origStarts[trackStartIdx].coerceIn(0, text.length)
                    val origEnd = customTrack.origEnds[trackEndIdx].coerceIn(origStart, text.length)
                    val repaired = repairMissingSchemeColon(cleaned)
                    customSpans += UrlSpan(
                        start = origStart,
                        end = origEnd,
                        rawText = repaired,
                        normalizedUrl = normalizeUrl(repaired)
                    )
                }
                if (customSpans.isNotEmpty()) {
                    return customSpans
                }
            }
        }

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
            val repaired = repairMissingSchemeColon(cleaned)
            spans += UrlSpan(
                start = origStart,
                end = origEnd,
                rawText = repaired,
                normalizedUrl = normalizeUrl(repaired)
            )
        }
        return spans
    }

    fun extractFirstUrl(
        text: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): String? = findUrlSpans(text, customCleanRules).firstOrNull()?.normalizedUrl

    /**
     * Scans [text] for a cloud-drive share / extraction code (e.g. "提取码：ab12", "pwd=xxxx").
     */
    fun extractShareCode(text: String): String? {
        if (text.isBlank()) return null
        return SHARE_CODE_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * For Baidu Pan share links (`pan.baidu.com/s/`) without an existing `pwd=` parameter,
     * appends `?pwd=<code>` (or `&pwd=<code>` before any `#fragment`) for direct password-free entry.
     */
    fun appendBaiduPanPwdIfNeeded(url: String, code: String?): String {
        val cleanCode = code?.trim().orEmpty()
        if (cleanCode.isEmpty()) return url
        if (!BAIDU_PAN_PATH_REGEX.containsMatchIn(url)) return url
        if (URL_HAS_PWD_PARAM_REGEX.containsMatchIn(url)) return url
        val hashIdx = url.indexOf('#')
        val base = if (hashIdx >= 0) url.substring(0, hashIdx) else url
        val fragment = if (hashIdx >= 0) url.substring(hashIdx) else ""
        val separator = if ('?' in base) '&' else '?'
        return "$base${separator}pwd=$cleanCode$fragment"
    }

    /**
     * Resolves [text] to a normalized URL when [text] itself IS a direct URL (including
     * manually stitched URL fragments separated by horizontal whitespace), or null otherwise.
     */
    fun resolveDirectUrl(
        text: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val spans = findUrlSpans(trimmed, customCleanRules)
        if (spans.size == 1) {
            val span = spans[0]
            val before = trimmed.substring(0, span.start).trim()
            val after = trimmed.substring(span.end).trim()
            if (before.isEmpty() && after.isEmpty()) {
                return span.normalizedUrl
            }
        }
        return resolveSpacedUrlFragmentFallback(trimmed, customCleanRules)
    }

    /**
     * Returns true when [text] is essentially a direct URL (not a multi-word search phrase
     * that merely happens to contain or follow an old link).
     */
    fun isDirectUrlQuery(
        text: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): Boolean = resolveDirectUrl(text, customCleanRules) != null

    private fun resolveSpacedUrlFragmentFallback(
        trimmed: String,
        customCleanRules: List<UrlCleanRule>
    ): String? {
        if (!trimmed.any { it == ' ' || it == '\t' }) return null
        if (trimmed.any { it == '\n' || it == '\r' }) return null

        val parts = trimmed.split(HORIZONTAL_WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (parts.size !in 2..4) return null
        if (parts.any { part -> part.any { !isUrlAsciiChar(it) } }) return null

        // Never merge two separate explicit URLs (e.g. "https://a.com https://b.com")
        for (idx in 1 until parts.size) {
            if (parts[idx].startsWith("http://", ignoreCase = true) ||
                parts[idx].startsWith("https://", ignoreCase = true)
            ) {
                return null
            }
        }

        // Guard against plain search phrases like "https://github.com tutorial" where the first
        // fragment is already a complete URL and the trailing part is just a plain word.
        val first = parts[0]
        val second = parts[1]
        val firstEndsWithStructural = isUrlStructuralChar(first.last())
        val secondHasStructural = second.any { isUrlStructuralChar(it) }
        val firstLooksComplete = findUrlSpans(first, customCleanRules).let { s ->
            s.size == 1 && s[0].start == 0 && s[0].end == first.length &&
                !first.substringAfterLast('.').all { it.isDigit() }
        }
        if (firstLooksComplete && !firstEndsWithStructural && !secondHasStructural) {
            return null
        }

        val compact = parts.joinToString("")
        val compactSpans = findUrlSpans(compact, customCleanRules)
        if (compactSpans.size != 1) return null
        val span = compactSpans[0]
        return if (span.start == 0 && span.end == compact.length) {
            span.normalizedUrl
        } else {
            null
        }
    }

    private fun applyCustomCleanRulesWithOffsets(
        text: String,
        rules: List<UrlCleanRule>
    ): DeobfuscatedText {
        var curText = text
        var curStarts = IntArray(text.length) { it }
        var curEnds = IntArray(text.length) { it + 1 }

        for (rule in rules) {
            if (!rule.enabled || rule.pattern.isBlank()) continue
            val next = runCatching {
                val regex = getCachedCleanRegex(rule.pattern)
                val matcher = regex.toPattern().matcher(curText)
                if (!matcher.find()) return@runCatching null

                val nextSb = StringBuilder(curText.length)
                var startsArr = IntArray(curText.length)
                var endsArr = IntArray(curText.length)
                var outLen = 0
                fun appendOffset(s: Int, e: Int) {
                    if (outLen >= startsArr.size) {
                        val nextCap = (startsArr.size * 2).coerceAtLeast(16)
                        startsArr = startsArr.copyOf(nextCap)
                        endsArr = endsArr.copyOf(nextCap)
                    }
                    startsArr[outLen] = s
                    endsArr[outLen] = e
                    outLen++
                }
                val expandBuf = StringBuffer()
                var lastEnd = 0

                do {
                    val mStart = matcher.start()
                    val mEnd = matcher.end()
                    for (idx in lastEnd until mStart) {
                        nextSb.append(curText[idx])
                        appendOffset(curStarts[idx], curEnds[idx])
                    }
                    expandBuf.setLength(0)
                    matcher.appendReplacement(expandBuf, rule.replacement)
                    val unmatchedLen = mStart - lastEnd
                    val replacementText = if (expandBuf.length > unmatchedLen) {
                        expandBuf.substring(unmatchedLen)
                    } else {
                        ""
                    }
                    if (replacementText.isNotEmpty()) {
                        val repOrigStart = if (mStart < mEnd && mStart < curStarts.size) {
                            curStarts[mStart]
                        } else if (mStart < curStarts.size) {
                            curStarts[mStart]
                        } else {
                            text.length
                        }
                        val repOrigEnd = if (mStart < mEnd && mEnd - 1 < curEnds.size) {
                            curEnds[mEnd - 1]
                        } else {
                            repOrigStart
                        }
                        for (c in replacementText) {
                            nextSb.append(c)
                            appendOffset(repOrigStart, repOrigEnd)
                        }
                    }
                    lastEnd = mEnd
                } while (matcher.find())

                for (idx in lastEnd until curText.length) {
                    nextSb.append(curText[idx])
                    appendOffset(curStarts[idx], curEnds[idx])
                }

                DeobfuscatedText(
                    cleaned = nextSb.toString(),
                    origStarts = if (outLen == startsArr.size) startsArr else startsArr.copyOf(outLen),
                    origEnds = if (outLen == endsArr.size) endsArr else endsArr.copyOf(outLen)
                )
            }.getOrNull()

            if (next != null) {
                curText = next.cleaned
                curStarts = next.origStarts
                curEnds = next.origEnds
            }
        }
        return DeobfuscatedText(curText, curStarts, curEnds)
    }

    private fun repairMissingSchemeColon(raw: String): String {
        return when {
            raw.startsWith("https//", ignoreCase = true) -> "https://" + raw.substring(7)
            raw.startsWith("http//", ignoreCase = true) -> "http://" + raw.substring(6)
            else -> raw
        }
    }

    private fun ensureHttpScheme(trimmed: String): String {
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    private fun hostMatches(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")

    /**
     * Strips known pure-tracking query parameters while preserving URL scheme, path,
     * fragment, functional parameters (per-host allowlists), and exact original encoding
     * of kept parameters. Returns [url] unchanged if parsing fails or nothing needs stripping.
     */
    fun stripTrackingParams(url: String): String {
        if (url.isBlank()) return url
        return runCatching {
            if (url.any { it <= ' ' }) return@runCatching url
            val schemeEnd = url.indexOf("://")
            if (schemeEnd <= 0) return@runCatching url
            val scheme = url.substring(0, schemeEnd).lowercase()
            if (scheme != "http" && scheme != "https") return@runCatching url

            val hashIdx = url.indexOf('#')
            val withoutHash = if (hashIdx >= 0) url.substring(0, hashIdx) else url
            val fragment = if (hashIdx >= 0) url.substring(hashIdx) else ""

            val queryIdx = withoutHash.indexOf('?')
            if (queryIdx < 0) return@runCatching url

            val beforeQuery = withoutHash.substring(0, queryIdx)
            val queryString = withoutHash.substring(queryIdx + 1)

            val afterScheme = beforeQuery.substring(schemeEnd + 3)
            val authority = afterScheme.substringBefore('/')
            val host = extractAuthorityHost(authority).lowercase().trimEnd('.')
            if (host.isEmpty() || !host.any { it.isLetterOrDigit() }) return@runCatching url

            if (queryString.isEmpty()) return@runCatching beforeQuery + fragment

            val isXhs = hostMatches(host, "xiaohongshu.com") || hostMatches(host, "xhslink.com")
            val isWeChatMp = hostMatches(host, "mp.weixin.qq.com")
            val isBilibili = hostMatches(host, "bilibili.com")
            val isYoutubeOrSpotify = hostMatches(host, "youtube.com") ||
                hostMatches(host, "youtu.be") ||
                hostMatches(host, "open.spotify.com")
            val isXTwitter = hostMatches(host, "x.com") || hostMatches(host, "twitter.com")
            val isCommerce = hostMatches(host, "taobao.com") ||
                hostMatches(host, "tmall.com") ||
                hostMatches(host, "m.tb.cn") ||
                hostMatches(host, "tb.cn") ||
                hostMatches(host, "jd.com") ||
                hostMatches(host, "yangkeduo.com") ||
                hostMatches(host, "pinduoduo.com")

            val parts = queryString.split('&')
            val kept = ArrayList<String>(parts.size)
            var changed = false

            for (part in parts) {
                if (part.isEmpty()) {
                    changed = true
                    continue
                }
                val eqIdx = part.indexOf('=')
                val keyLower = (if (eqIdx >= 0) part.substring(0, eqIdx) else part).lowercase()

                val mustKeep = (isXhs && keyLower in XHS_KEEP_PARAMS) ||
                    (isWeChatMp && keyLower in WECHAT_MP_KEEP_PARAMS) ||
                    (isBilibili && keyLower in BILIBILI_KEEP_PARAMS) ||
                    (isCommerce && keyLower in COMMERCE_KEEP_PARAMS)

                val shouldStrip = !mustKeep && (
                    keyLower.startsWith("utm_") ||
                        keyLower in UNIVERSAL_TRACKING_PARAMS ||
                        (isYoutubeOrSpotify && keyLower in YOUTUBE_SPOTIFY_STRIP_PARAMS) ||
                        (isXTwitter && keyLower in X_TWITTER_STRIP_PARAMS) ||
                        (isBilibili && keyLower in BILIBILI_STRIP_PARAMS) ||
                        (isXhs && keyLower in XHS_STRIP_PARAMS) ||
                        (isWeChatMp && keyLower in WECHAT_MP_STRIP_PARAMS)
                    )

                if (shouldStrip) {
                    changed = true
                } else {
                    kept += part
                }
            }

            if (!changed) return@runCatching url
            if (kept.isEmpty()) {
                beforeQuery + fragment
            } else {
                "$beforeQuery?${kept.joinToString("&")}$fragment"
            }
        }.getOrDefault(url)
    }

    /**
     * Replaces URLs found inside [text] with their tracking-stripped equivalents while leaving
     * all surrounding non-URL text completely untouched.
     */
    fun cleanTextUrls(
        text: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): String {
        if (text.isBlank()) return text
        val spans = findUrlSpans(text, customCleanRules)
        if (spans.isEmpty()) return text

        val sb = StringBuilder(text.length)
        var cursor = 0
        var modified = false

        for (span in spans) {
            if (span.start < cursor || span.start > text.length || span.end > text.length) continue
            sb.append(text, cursor, span.start)

            val originalSlice = text.substring(span.start, span.end)
            val hadExplicitScheme = originalSlice.startsWith("http://", ignoreCase = true) ||
                originalSlice.startsWith("https://", ignoreCase = true)
            val spanHasScheme = span.rawText.startsWith("http://", ignoreCase = true) ||
                span.rawText.startsWith("https://", ignoreCase = true)

            val replacement = if (hadExplicitScheme || spanHasScheme) {
                val repairedOriginal = repairMissingSchemeColon(originalSlice)
                if (repairedOriginal.startsWith("http://", ignoreCase = true) ||
                    repairedOriginal.startsWith("https://", ignoreCase = true)
                ) {
                    if (span.normalizedUrl != originalSlice) span.normalizedUrl else originalSlice
                } else {
                    span.normalizedUrl
                }
            } else {
                val originalWithScheme = ensureHttpScheme(repairMissingSchemeColon(originalSlice))
                if (span.normalizedUrl != originalWithScheme) {
                    if (span.normalizedUrl.startsWith("https://", ignoreCase = true)) {
                        span.normalizedUrl.substring(8)
                    } else {
                        span.normalizedUrl
                    }
                } else {
                    originalSlice
                }
            }

            if (replacement != originalSlice) {
                modified = true
            }
            sb.append(replacement)
            cursor = span.end
        }

        if (!modified) return text
        if (cursor < text.length) {
            sb.append(text, cursor, text.length)
        }
        return sb.toString()
    }

    fun normalizeUrl(raw: String): String {
        val trimmed = repairMissingSchemeColon(raw.trim())
        if (trimmed.isEmpty()) return ""
        return stripTrackingParams(ensureHttpScheme(trimmed))
    }

    fun resolveDefaultBrowserPackage(context: Context): String? {
        val now = android.os.SystemClock.uptimeMillis()
        if (cachedDefaultBrowserValid && (now - cachedDefaultBrowserAtMs) in 0L..BROWSER_CACHE_TTL_MS) {
            return cachedDefaultBrowserPkg
        }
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
        val resolved = if (isValidBrowser(defaultPkg, defaultAct)) {
            defaultPkg
        } else {
            val candidates = runCatching {
                pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)
            }.getOrDefault(emptyList())
                .mapNotNull { info ->
                    val pkg = info.activityInfo?.packageName
                    val act = info.activityInfo?.name
                    if (isValidBrowser(pkg, act)) pkg else null
                }
                .distinct()
            if (candidates.isEmpty()) null else PREFERRED_BROWSER_PACKAGES.firstOrNull { it in candidates } ?: candidates.first()
        }
        cachedDefaultBrowserPkg = resolved
        cachedDefaultBrowserAtMs = now
        cachedDefaultBrowserValid = true
        return resolved
    }

    private fun trimTrailingDelimiters(raw: String): String {
        var end = raw.length
        if (end == 0) return raw
        var openParen = 0
        var closeParen = 0
        var openBracket = 0
        var closeBracket = 0
        for (ch in raw) {
            when (ch) {
                '(' -> openParen++
                ')' -> closeParen++
                '[' -> openBracket++
                ']' -> closeBracket++
            }
        }
        while (end > 0) {
            val last = raw[end - 1]
            val shouldStrip = when {
                last in TRAILING_ASCII_PUNCTUATION -> true
                last == ')' && closeParen > openParen -> {
                    closeParen--
                    true
                }
                last == ']' && closeBracket > openBracket -> {
                    closeBracket--
                    true
                }
                else -> false
            }
            if (shouldStrip) end-- else break
        }
        return if (end == raw.length) raw else raw.substring(0, end)
    }

    /**
     * Unified anti-censorship URL cleaning pipeline:
     * 1. Full-width / Chinese punctuation normalization (。->., ：->:, ／->/, etc.) when adjacent to URL ASCII
     * 2. Strip isolated obfuscation CJK characters (e.g. "删", "去") and [emoji]/Emoji between URL ASCII tokens
     * 3. Preserve exact original start/end offset maps for BigBang chip highlighting
     */
    private fun buildDeobfuscatedView(text: String): DeobfuscatedText {
        val n = text.length
        val normalizedChars = CharArray(n)
        for (idx in 0 until n) {
            normalizedChars[idx] = normalizeUrlPunctuationIfContextual(text, idx)
        }
        val normText = String(normalizedChars)

        val sb = StringBuilder(n)
        val starts = IntArray(n)
        val ends = IntArray(n)
        var outLen = 0
        var i = 0

        while (i < n) {
            val bridgeEnd = consumeBridgeCluster(normText, i)
            if (bridgeEnd > i) {
                var wsLeftCount = 0
                while (wsLeftCount < outLen) {
                    val ch = sb[outLen - 1 - wsLeftCount]
                    if (ch == ' ' || ch == '\t') wsLeftCount++ else break
                }
                val leftChar = if (outLen - wsLeftCount > 0) sb[outLen - wsLeftCount - 1] else null
                var wsRightEnd = bridgeEnd
                while (wsRightEnd < n && (normText[wsRightEnd] == ' ' || normText[wsRightEnd] == '\t')) {
                    wsRightEnd++
                }
                val rightChar = normText.getOrNull(wsRightEnd)

                val shouldBridge = leftChar != null &&
                    rightChar != null &&
                    isUrlOrNormalizableChar(leftChar) &&
                    isUrlOrNormalizableChar(rightChar) &&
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
                    sb.append(normText[i])
                    starts[outLen] = i
                    ends[outLen] = i + 1
                    outLen++
                    i++
                }
                continue
            }

            // Stage 2b: Strip 1..2 isolated obfuscation CJK characters (and immediately adjacent
            // horizontal whitespace) wedged inside URL ASCII tokens
            // (e.g. "https://pan.baidu删.com/s/1去abc" or "https://share.12 删3pan.cn/abc")
            val cjkBridge = consumeIsolatedObfuscationCjk(normText, i, sb, outLen)
            if (cjkBridge != null) {
                outLen -= cjkBridge.wsLeftCount
                sb.setLength(outLen)
                i = cjkBridge.nextIndex
                continue
            }

            sb.append(normText[i])
            starts[outLen] = i
            ends[outLen] = i + 1
            outLen++
            i++
        }

        val bridged = sb.toString()
        val postNorm = CharArray(bridged.length) { idx ->
            normalizeUrlPunctuationIfContextual(bridged, idx)
        }
        return DeobfuscatedText(
            cleaned = String(postNorm),
            origStarts = starts,
            origEnds = ends
        )
    }

    private fun normalizeUrlPunctuationIfContextual(text: String, idx: Int): Char {
        val c = text[idx]
        // Full-width ASCII letters & digits (Ａ-Ｚ, ａ-ｚ, ０-９)
        if (c in '\uFF10'..'\uFF19' || c in '\uFF21'..'\uFF3A' || c in '\uFF41'..'\uFF5A') {
            return (c.code - 0xFEE0).toChar()
        }
        val mapped = when (c) {
            '。', '．', '｡' -> '.'
            '：' -> ':'
            '／' -> '/'
            '？' -> '?'
            '＆' -> '&'
            '＝' -> '='
            '＃' -> '#'
            '－' -> '-'
            '＿' -> '_'
            '～' -> '~'
            else -> return c
        }
        val prev = text.getOrNull(idx - 1)
        val next = text.getOrNull(idx + 1)
        val prevIsUrl = prev != null && (isUrlAsciiChar(prev) || isNormalizableUrlChar(prev))
        val nextIsUrl = next != null && (isUrlAsciiChar(next) || isNormalizableUrlChar(next))
        // Only normalize Chinese/full-width punctuation when BOTH sides look like URL characters,
        // so normal sentence endings like "地址amap.com/x。" stay intact as trailing punctuation.
        return if (prevIsUrl && nextIsUrl) mapped else c
    }

    private fun isNormalizableUrlChar(c: Char): Boolean {
        return c in '\uFF10'..'\uFF19' ||
            c in '\uFF21'..'\uFF3A' ||
            c in '\uFF41'..'\uFF5A' ||
            c in "。．｡：／？＆＝＃－＿～"
    }

    private fun consumeIsolatedObfuscationCjk(
        text: String,
        pos: Int,
        outSb: StringBuilder,
        outLen: Int
    ): CjkBridgeMatch? {
        if (outLen <= 0 || pos >= text.length) return null
        if (!isCjkChar(text[pos])) return null

        var wsLeftCount = 0
        while (wsLeftCount < outLen) {
            val ch = outSb[outLen - 1 - wsLeftCount]
            if (ch == ' ' || ch == '\t') wsLeftCount++ else break
        }
        val leftIdx = outLen - wsLeftCount - 1
        if (leftIdx < 0) return null
        val leftChar = outSb[leftIdx]
        if (!isUrlOrNormalizableChar(leftChar)) return null

        var cur = pos
        var count = 0
        while (cur < text.length && isCjkChar(text[cur]) && count < 3) {
            cur++
            count++
        }
        // Only treat 1..2 isolated CJK characters as inline URL obfuscation
        if (count !in 1..2) return null

        var wsRightEnd = cur
        while (wsRightEnd < text.length && (text[wsRightEnd] == ' ' || text[wsRightEnd] == '\t')) {
            wsRightEnd++
        }
        val wsRightCount = wsRightEnd - cur
        val rightChar = text.getOrNull(wsRightEnd) ?: return null
        if (!isUrlOrNormalizableChar(rightChar)) return null

        // Never bridge into a brand-new explicit http(s):// URL
        if (text.startsWith("http://", startIndex = wsRightEnd, ignoreCase = true) ||
            text.startsWith("https://", startIndex = wsRightEnd, ignoreCase = true)
        ) {
            return null
        }

        val slice = text.substring(pos, cur)
        // Protect normal Chinese conjunctions (e.g. "a.com和b.com", "a.com 和 b.com") —
        // single '和' is not treated as a noise character on its own (only "和谐" is).
        if (slice in CONJUNCTION_CJK_SLICES) return null
        val hasStrongNoiseChar = slice.any { it in NOISE_CJK_CHARS && (it != '和' || slice == "和谐") }
        val adjacentStructural = isUrlStructuralChar(leftChar) || isUrlStructuralChar(rightChar)
        val hasWhitespace = wsLeftCount > 0 || wsRightCount > 0

        if (hasWhitespace) {
            if (wsLeftCount > 0 && wsRightCount > 0) {
                // Spaces on both sides (e.g. "12 删 3pan.cn" vs "a.com 和 b.com"):
                // only bridge when it's an unambiguous obfuscation hint char.
                if (!hasStrongNoiseChar) return null
            } else {
                // Space on only one side (e.g. "12 删3pan.cn" or "baidu 删.com"):
                // require an obfuscation hint char or adjacent URL structural punctuation,
                // and never swallow a standalone conjunction like "和".
                if (slice == "和") return null
                if (!hasStrongNoiseChar && !adjacentStructural) return null
            }
        } else if (!hasStrongNoiseChar && !adjacentStructural) {
            // Strictly 1 char wedged inside a single token without spaces (e.g. "ht中tps://", "bai度du.com")
            if (count > 1) return null
            val lookback = outSb.substring((outLen - 16).coerceAtLeast(0), outLen)
            val lookahead = text.substring(cur, (cur + 16).coerceAtMost(text.length))
            val looksLikeUrlContext = lookback.contains("://") ||
                lookback.contains('.') ||
                lookback.contains('/') ||
                lookahead.contains("://") ||
                lookahead.contains('.') ||
                lookahead.contains('/')
            if (!looksLikeUrlContext) return null
        }
        return CjkBridgeMatch(wsLeftCount = wsLeftCount, nextIndex = wsRightEnd)
    }

    private fun isCjkChar(c: Char): Boolean =
        c in '\u4E00'..'\u9FFF' || c in '\u3400'..'\u4DBF'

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

    private fun isUrlOrNormalizableChar(c: Char): Boolean =
        isUrlAsciiChar(c) || isNormalizableUrlChar(c)

    private fun isUrlStructuralChar(c: Char): Boolean = c in "/.?&=#:-_"

    private fun extractAuthorityHost(authority: String): String {
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.startsWith("[")) {
            val closeIdx = hostPort.indexOf(']')
            if (closeIdx <= 1) return ""
            val ipv6 = hostPort.substring(1, closeIdx)
            val validIpv6 = ipv6.contains(':') &&
                ipv6.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
            return if (validIpv6) ipv6 else ""
        }
        return hostPort.substringBefore(':')
    }

    private fun isValidCandidate(candidate: String): Boolean {
        val lower = candidate.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val withoutScheme = candidate.substringAfter("://")
            val authority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            val host = extractAuthorityHost(authority)
            return host.isNotEmpty() && host.any { it.isLetterOrDigit() }
        }
        if (lower.startsWith("http//") || lower.startsWith("https//")) {
            val withoutScheme = candidate.substringAfter("//")
            val authority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            val host = extractAuthorityHost(authority)
            return (host.contains('.') || host.contains(':')) && host.any { it.isLetterOrDigit() }
        }
        return candidate.contains('.')
    }
}
