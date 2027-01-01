package com.hyperhalo.core

/**
 * Pure Kotlin, zero-network entity extractor for OTP verification codes,
 * parcel pickup codes, and phone numbers.
 */
object SmartEntityExtractor {

    enum class CodeKind {
        PICKUP_CODE,
        VERIFICATION_CODE
    }

    data class ExtractedCode(
        val kind: CodeKind,
        val code: String,
        val displayLabel: String
    )

    enum class WeChatMiniProgramLinkKind {
        SHORT_LINK,    // #小程序://滴滴出行/30CaSJ3X8Lnz4Db
        WEIXIN_SCHEME, // weixin://dl/business/?t=xxx or ?appid=...
        WXA_URL        // https://wxaurl.cn/xxx
    }

    data class WeChatMiniProgramLink(
        val kind: WeChatMiniProgramLinkKind,
        val rawLink: String,
        val displayName: String?,
        val token: String?
    )

    private val mpShortLinkRegex = Regex(
        """#小程序://([^/\s]{1,40})/([A-Za-z0-9_-]{6,64})"""
    )
    private val mpWeixinSchemeRegex = Regex(
        """weixin://dl/business/\?[^\s"'<>）)】\]」』，。！？；]+""",
        RegexOption.IGNORE_CASE
    )
    private val mpWxaUrlRegex = Regex(
        """https?://wxaurl\.cn/([A-Za-z0-9_-]{6,64})""",
        RegexOption.IGNORE_CASE
    )
    private val mpTrailingPunctuation = setOf(
        '。', '，', '!', '！', ')', '）', ']', '】', '」', '』', ';', '；', '.', ','
    )
    private val mpTokenParamRegex = Regex("""(?:^|&)t=([A-Za-z0-9_-]+)""")

    private const val MAX_CODE_TEXT_LEN = 400
    private const val MAX_PHONE_TEXT_LEN = 300

    private val emailRegex = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val isoDateRegex = Regex("""^(?:19|20)\d{2}-\d{1,2}-\d{1,2}$""")
    private val monthDayHyphenDateRegex = Regex("""^(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\d|3[01])$""")
    private val cnMobileRawRegex = Regex("""^1[3-9]\d{9}$""")
    private val hotlineLikeRegex = Regex("""^(?:400\d{7}|800\d{7}|95\d{3,4}|100\d{2}|123\d{2})$""")

    // Pickup code patterns
    private val pickupContextRegex = Regex(
        """取件码|提货码|取货码|凭码|丰巢|菜鸟|驿站|快递柜|速递易|妈妈驿站|兔喜|近邻宝|熊猫快收|袋鼠柜|格口|货架"""
    )
    private val pickupExplicitRegex = Regex(
        """(?:取件码|提货码|取货码|凭码)\s*[:：为是【\[「(]*\s*([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,4}){1,3}|[A-Za-z0-9]{4,8})(?![A-Za-z0-9])"""
    )
    private val pickupStandaloneHyphenRegex = Regex(
        """(?<![A-Za-z0-9\-])([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,4}){1,3})(?![A-Za-z0-9\-])"""
    )
    private val pickupPingRegex = Regex(
        """凭\s*[:：]?\s*([A-Za-z0-9\-]{4,10})(?:\s*(?:取件|提货|到))"""
    )
    private val pickupFallbackDigitsRegex = Regex("""(?<![A-Za-z0-9\-])(\d{4,8})(?![A-Za-z0-9\-])""")

    // Verification code (OTP) patterns
    private val otpContextRegex = Regex(
        """验证码|校验码|动态码|确认码|安全码|登录码|注册码|短信码|口令码|动态密码|verification\s*code|security\s*code|login\s*code|passcode|one[- ]?time\s*(?:code|password)|\botp\b""",
        RegexOption.IGNORE_CASE
    )
    private val otpAfterKeywordRegex = Regex(
        """(?:验证码|校验码|动态码|确认码|安全码|登录码|注册码|短信码|口令码|动态密码|verification\s*code|security\s*code|login\s*code|passcode|one[- ]?time\s*(?:code|password)|\botp\b)(?:\s*(?:is|为|是))?[^0-9A-Za-z]{0,10}([0-9]{4,8})(?![0-9])""",
        RegexOption.IGNORE_CASE
    )
    private val otpBeforeKeywordRegex = Regex(
        """(?<![A-Za-z0-9])([0-9]{4,8})(?![A-Za-z0-9])\s*(?:[（(【\[]\s*)?(?:(?:是您的|为您的|为您|是|为|is\s+your)\s*)?(?:登录|注册|修改|重置|绑定|支付|动态|短信|安全|身份|邮箱)?(?:验证码|校验码|动态码|确认码|verification\s*code|security\s*code|otp)""",
        RegexOption.IGNORE_CASE
    )
    private val otpFallbackDigitsRegex = Regex("""(?<![A-Za-z0-9])(\d{4,8})(?![A-Za-z0-9])""")
    private val otpBadSuffixRegex = Regex("""^\s*(?:年|月|日|分钟|小时|秒|元|块)""")
    private val otpBadPrefixChars = setOf('¥', '$', '€', '£', '￥')

    // Phone number patterns
    private val cnMobileRegex = Regex(
        """(?<![A-Za-z0-9+])(?:\+?86[\s\-]?)?(1[3-9]\d[\s\-]?\d{4}[\s\-]?\d{4})(?![A-Za-z0-9])"""
    )
    private val serviceHotlineRegex = Regex(
        """(?<![A-Za-z0-9])(400[\-\s]?\d{3}[\-\s]?\d{4}|800[\-\s]?\d{3}[\-\s]?\d{4})(?![A-Za-z0-9])"""
    )
    private val cnLandlineRegex = Regex(
        """(?<![A-Za-z0-9])(0\d{2,3}[\-\s]\d{7,8})(?![A-Za-z0-9])"""
    )
    private val intlPhoneRegex = Regex(
        """(?<![A-Za-z0-9])(\+(?!86)\d{1,3}[\s\-]?\d{2,4}[\s\-]?\d{3,4}(?:[\s\-]?\d{3,4})?)(?![A-Za-z0-9])"""
    )
    private val shortHotlineRegex = Regex(
        """(?<![A-Za-z0-9])(95\d{3,4}|100\d{2}|123\d{2})(?![A-Za-z0-9])"""
    )
    private val phoneContextRegex = Regex(
        """电话|热线|客服|致电|拨打|联系|tel|call|phone""",
        RegexOption.IGNORE_CASE
    )
    private val separatorsRegex = Regex("""[\s\-]+""")

    fun extractCode(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): ExtractedCode? = extractCodeInternal(
        rawText = rawText,
        customCleanRules = customCleanRules,
        precomputedExpressNo = null,
        hasPrecomputedExpressNo = false,
        precomputedUrlMasked = null
    )

    internal fun extractCodeInternal(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList(),
        precomputedExpressNo: String? = null,
        hasPrecomputedExpressNo: Boolean = false,
        precomputedUrlMasked: String? = null
    ): ExtractedCode? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_CODE_TEXT_LEN) return null

        val masked = precomputedUrlMasked ?: maskUrls(trimmed, customCleanRules)
        val expressNo = if (hasPrecomputedExpressNo) {
            precomputedExpressNo
        } else {
            IntentRouter.extractExpressNumberFromMasked(masked)
        }

        // 1. Pickup code (checked first when pickup context exists)
        if (pickupContextRegex.containsMatchIn(masked)) {
            extractPickupCode(masked, expressNo)?.let { code ->
                return ExtractedCode(CodeKind.PICKUP_CODE, code, "取件码")
            }
        }

        // 2. Verification code (OTP)
        if (otpContextRegex.containsMatchIn(masked)) {
            extractOtpCode(masked)?.let { code ->
                return ExtractedCode(CodeKind.VERIFICATION_CODE, code, "验证码")
            }
        }

        return null
    }

    private fun extractPickupCode(masked: String, expressNo: String?): String? {
        for (match in pickupExplicitRegex.findAll(masked)) {
            val candidate = match.groupValues[1].trim()
            if (isValidPickupCandidate(candidate, expressNo)) {
                return candidate
            }
        }
        for (match in pickupPingRegex.findAll(masked)) {
            val candidate = match.groupValues[1].trim()
            if (isValidPickupCandidate(candidate, expressNo)) {
                return candidate
            }
        }
        for (match in pickupStandaloneHyphenRegex.findAll(masked)) {
            val candidate = match.groupValues[1].trim()
            if (monthDayHyphenDateRegex.matches(candidate)) continue
            if (isValidPickupCandidate(candidate, expressNo)) {
                return candidate
            }
        }
        for (match in pickupFallbackDigitsRegex.findAll(masked)) {
            val candidate = match.groupValues[1].trim()
            if (isValidPickupDigitsFallback(candidate, masked, match.range, expressNo)) {
                return candidate
            }
        }
        return null
    }

    private fun isValidPickupCandidate(candidate: String, expressNo: String?): Boolean {
        if (candidate.isEmpty()) return false
        if (!candidate.any { it.isDigit() }) return false
        if (isoDateRegex.matches(candidate)) return false
        if (candidate.contains('-')) {
            val firstPart = candidate.substringBefore('-')
            if (firstPart.length == 4 && firstPart.all { it.isDigit() }) return false
        }
        val compact = candidate.replace("-", "")
        if (cnMobileRawRegex.matches(compact)) return false
        if (expressNo != null && compact.equals(expressNo, ignoreCase = true)) return false
        return true
    }

    private fun isValidPickupDigitsFallback(
        candidate: String,
        masked: String,
        range: IntRange,
        expressNo: String?
    ): Boolean {
        if (cnMobileRawRegex.matches(candidate)) return false
        if (hotlineLikeRegex.matches(candidate)) return false
        if (expressNo != null && candidate.equals(expressNo, ignoreCase = true)) return false
        val after = masked.substring((range.last + 1).coerceAtMost(masked.length))
        if (otpBadSuffixRegex.containsMatchIn(after)) return false
        val prevIdx = range.first - 1
        if (prevIdx >= 0 && masked[prevIdx] in otpBadPrefixChars) return false
        return true
    }

    private fun isValidOtpMatch(masked: String, group: MatchGroup): Boolean {
        val candidate = group.value
        if (cnMobileRawRegex.matches(candidate)) return false
        val prevIdx = group.range.first - 1
        if (prevIdx >= 0 && masked[prevIdx] in otpBadPrefixChars) return false
        val after = masked.substring((group.range.last + 1).coerceAtMost(masked.length))
        if (otpBadSuffixRegex.containsMatchIn(after)) return false
        return true
    }

    private fun extractOtpCode(masked: String): String? {
        for (match in otpAfterKeywordRegex.findAll(masked)) {
            val group = match.groups[1] ?: continue
            if (isValidOtpMatch(masked, group)) {
                return group.value
            }
        }
        for (match in otpBeforeKeywordRegex.findAll(masked)) {
            val group = match.groups[1] ?: continue
            if (isValidOtpMatch(masked, group)) {
                return group.value
            }
        }
        if (masked.length <= 180) {
            for (match in otpFallbackDigitsRegex.findAll(masked)) {
                val candidate = match.groupValues[1]
                if (cnMobileRawRegex.matches(candidate)) continue
                if (hotlineLikeRegex.matches(candidate)) continue
                val prevIdx = match.range.first - 1
                if (prevIdx >= 0 && masked[prevIdx] in otpBadPrefixChars) continue
                val after = masked.substring((match.range.last + 1).coerceAtMost(masked.length))
                if (otpBadSuffixRegex.containsMatchIn(after)) continue
                return candidate
            }
        }
        return null
    }

    fun extractPhoneNumber(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): String? = extractPhoneNumber(
        rawText = rawText,
        customCleanRules = customCleanRules,
        precomputedExpressNo = null,
        hasPrecomputedExpressNo = false,
        precomputedUrlMasked = null
    )

    internal fun extractPhoneNumber(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList(),
        precomputedExpressNo: String? = null,
        hasPrecomputedExpressNo: Boolean = true,
        precomputedUrlMasked: String? = null
    ): String? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_PHONE_TEXT_LEN) return null

        val urlMasked = precomputedUrlMasked ?: maskUrls(trimmed, customCleanRules)
        val expressNo = if (hasPrecomputedExpressNo) {
            precomputedExpressNo
        } else {
            IntentRouter.extractExpressNumberFromMasked(urlMasked)
        }
        val masked = maskEmails(urlMasked)

        // 1. CN mobile (+86 optional -> clean 11 digits)
        for (match in cnMobileRegex.findAll(masked)) {
            val clean = separatorsRegex.replace(match.groupValues[1], "")
            if (clean.length == 11 && !matchesExpress(clean, expressNo)) {
                return clean
            }
        }

        // 2. Service hotlines (400 / 800)
        for (match in serviceHotlineRegex.findAll(masked)) {
            val clean = separatorsRegex.replace(match.groupValues[1], "")
            if (!matchesExpress(clean, expressNo)) {
                return clean
            }
        }

        // 3. CN landline with explicit area-code separator
        for (match in cnLandlineRegex.findAll(masked)) {
            val raw = match.groupValues[1]
            if (isoDateRegex.matches(raw)) continue
            val clean = separatorsRegex.replace(raw, "")
            if (clean.length in 10..12 && !matchesExpress(clean, expressNo)) {
                return clean
            }
        }

        // 4. International numbers (+...)
        for (match in intlPhoneRegex.findAll(masked)) {
            val clean = separatorsRegex.replace(match.groupValues[1], "")
            val digitCount = clean.count { it.isDigit() }
            if (digitCount in 8..15 && !matchesExpress(clean.trimStart('+'), expressNo)) {
                return clean
            }
        }

        // 5. Short official hotlines (only when standalone or explicit phone context, and not an OTP/pickup code)
        val isShortStandalone = shortHotlineRegex.matchEntire(trimmed) != null
        val hasPhoneContext = phoneContextRegex.containsMatchIn(masked)
        if (isShortStandalone || hasPhoneContext) {
            val hasCode = extractCodeInternal(
                rawText = trimmed,
                customCleanRules = customCleanRules,
                precomputedExpressNo = expressNo,
                hasPrecomputedExpressNo = true,
                precomputedUrlMasked = urlMasked
            ) != null
            if (!hasCode) {
                for (match in shortHotlineRegex.findAll(masked)) {
                    val clean = match.groupValues[1]
                    if (!matchesExpress(clean, expressNo)) {
                        return clean
                    }
                }
            }
        }

        return null
    }

    fun extractWeChatMiniProgramLink(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): WeChatMiniProgramLink? = extractWeChatMiniProgramLink(
        rawText = rawText,
        customCleanRules = customCleanRules,
        precomputedFirstUrl = null,
        hasPrecomputedFirstUrl = false
    )

    internal fun extractWeChatMiniProgramLink(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList(),
        precomputedFirstUrl: String? = null,
        hasPrecomputedFirstUrl: Boolean = true
    ): WeChatMiniProgramLink? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null

        // 1. Short link: #小程序://name/token (normalize full-width punctuation first)
        val normalized = trimmed
            .replace('＃', '#')
            .replace('：', ':')
            .replace('／', '/')
        mpShortLinkRegex.find(normalized)?.let { match ->
            val name = match.groupValues[1].trim()
            val token = match.groupValues[2].trim().trimEnd { it in mpTrailingPunctuation }
            if (name.isNotEmpty() && token.length >= 6) {
                return WeChatMiniProgramLink(
                    kind = WeChatMiniProgramLinkKind.SHORT_LINK,
                    rawLink = "#小程序://$name/$token",
                    displayName = name,
                    token = token
                )
            }
        }

        // 2. weixin://dl/business/?...
        mpWeixinSchemeRegex.find(trimmed)?.let { match ->
            val rawLink = match.value.trimEnd { it in mpTrailingPunctuation }
            val query = rawLink.substringAfter('?', "")
            val token = mpTokenParamRegex.find(query)?.groupValues?.getOrNull(1)
            return WeChatMiniProgramLink(
                kind = WeChatMiniProgramLinkKind.WEIXIN_SCHEME,
                rawLink = rawLink,
                displayName = null,
                token = token
            )
        }

        // 3. https://wxaurl.cn/xxx (direct regex + UrlExtractor probe for anti-censorship text)
        mpWxaUrlRegex.find(trimmed)?.let { match ->
            val token = match.groupValues[1].trimEnd { it in mpTrailingPunctuation }
            val rawLink = match.value.trimEnd { it in mpTrailingPunctuation }
            return WeChatMiniProgramLink(
                kind = WeChatMiniProgramLinkKind.WXA_URL,
                rawLink = rawLink,
                displayName = null,
                token = token
            )
        }
        val extractedUrl = if (hasPrecomputedFirstUrl) {
            precomputedFirstUrl
        } else {
            UrlExtractor.extractFirstUrl(trimmed, customCleanRules)
        }
        extractedUrl?.let { url ->
            mpWxaUrlRegex.find(url)?.let { match ->
                val token = match.groupValues[1].trimEnd { it in mpTrailingPunctuation }
                val rawLink = match.value.trimEnd { it in mpTrailingPunctuation }
                return WeChatMiniProgramLink(
                    kind = WeChatMiniProgramLinkKind.WXA_URL,
                    rawLink = rawLink,
                    displayName = null,
                    token = token
                )
            }
        }

        return null
    }

    private fun matchesExpress(candidate: String, expressNo: String?): Boolean {
        return expressNo != null && candidate.equals(expressNo, ignoreCase = true)
    }

    private fun maskUrls(text: String, customCleanRules: List<UrlCleanRule>): String {
        val urlSpans = UrlExtractor.findUrlSpans(text, customCleanRules)
        if (urlSpans.isEmpty()) return text
        val chars = text.toCharArray()
        for (span in urlSpans) {
            val s = span.start.coerceIn(0, chars.size)
            val e = span.end.coerceIn(s, chars.size)
            for (i in s until e) {
                chars[i] = ' '
            }
        }
        return String(chars)
    }

    private fun maskEmails(text: String): String {
        var chars: CharArray? = null
        for (m in emailRegex.findAll(text)) {
            val buf = chars ?: text.toCharArray().also { chars = it }
            for (i in m.range.first..m.range.last) {
                buf[i] = ' '
            }
        }
        return if (chars == null) text else String(chars)
    }
}
