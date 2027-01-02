package com.hyperhalo.core

import java.time.ZoneId

/**
 * Unified top-hint slot arbitration for the floating card and BigBang bottom preview.
 * Ensures at most ONE hint pill is displayed at a time, ordered strictly by priority.
 */
enum class TopHintKind(val priority: Int) {
    OTP_OR_PICKUP_CODE(400),
    QR_CODE(380),
    WECHAT_MINIPROGRAM(350),
    QUICK_CONVERSION(300),
    QUICK_TRANSLATION(200),
    NUMBERED_ITEMS(100)
}

data class CardTopHint(
    val kind: TopHintKind,
    val displayLine: String,
    val copyValue: String,
    val copyToast: String,
    val actionUrl: String? = null
)

object CardTopHintResolver {

    fun resolveSync(
        rawText: String,
        targetCurrencies: List<String> = listOf("CNY"),
        ratesPerUsd: Map<String, Double> = QuickConversionEngine.BASELINE_RATES_PER_USD,
        ratesUpdatedAtMs: Long = 0L,
        nowMillis: Long = System.currentTimeMillis(),
        localZoneId: ZoneId = ZoneId.systemDefault(),
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): CardTopHint? {
        SmartEntityExtractor.extractCode(rawText, customCleanRules)?.let { hit ->
            return CardTopHint(
                kind = TopHintKind.OTP_OR_PICKUP_CODE,
                displayLine = "${hit.displayLabel} ${hit.code}",
                copyValue = hit.code,
                copyToast = "已复制${hit.displayLabel}：${hit.code}"
            )
        }
        SmartEntityExtractor.extractWeChatMiniProgramLink(rawText, customCleanRules)?.let { mp ->
            return CardTopHint(
                kind = TopHintKind.WECHAT_MINIPROGRAM,
                displayLine = if (!mp.displayName.isNullOrBlank()) "微信小程序 · ${mp.displayName}" else "微信小程序链接",
                copyValue = mp.rawLink,
                copyToast = "已复制小程序链接"
            )
        }
        QuickConversionEngine.convert(
            rawText = rawText,
            targetCurrencies = targetCurrencies,
            ratesPerUsd = ratesPerUsd,
            ratesUpdatedAtMs = ratesUpdatedAtMs,
            nowMillis = nowMillis,
            localZoneId = localZoneId
        )?.let { conv ->
            return CardTopHint(
                kind = TopHintKind.QUICK_CONVERSION,
                displayLine = conv.displayLine,
                copyValue = conv.copyValue,
                copyToast = "已复制换算结果：${conv.copyValue}"
            )
        }
        return null
    }

    fun shouldAttemptTranslation(
        syncWinner: CardTopHint?,
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): Boolean {
        val priorityAllows = syncWinner == null || syncWinner.kind.priority < TopHintKind.QUICK_TRANSLATION.priority
        return priorityAllows && QuickTranslationEngine.shouldTranslate(rawText, customCleanRules)
    }

    fun fromTranslation(translated: String): CardTopHint? {
        val clean = translated.trim()
        if (clean.isEmpty()) return null
        return CardTopHint(
            kind = TopHintKind.QUICK_TRANSLATION,
            displayLine = "译 · $clean",
            copyValue = clean,
            copyToast = "已复制译文"
        )
    }

    private val whitespaceCollapseRegex = Regex("""\s+""")

    fun fromQrCode(
        rawQr: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): CardTopHint? {
        val trimmed = rawQr.trim()
        if (trimmed.isEmpty()) return null
        val cleanedUrl = UrlExtractor.resolveDirectUrl(trimmed, customCleanRules)
            ?: UrlExtractor.extractFirstUrl(trimmed, customCleanRules)
        if (cleanedUrl != null) {
            val withoutScheme = cleanedUrl
                .removePrefix("https://")
                .removePrefix("http://")
                .removePrefix("HTTPS://")
                .removePrefix("HTTP://")
            val compactUrlLabel = if (withoutScheme.length > 26) {
                withoutScheme.take(25) + "…"
            } else {
                withoutScheme
            }
            return CardTopHint(
                kind = TopHintKind.QR_CODE,
                displayLine = "二维码 · $compactUrlLabel",
                copyValue = cleanedUrl,
                copyToast = "已复制二维码链接",
                actionUrl = cleanedUrl
            )
        }
        val singleLine = trimmed.replace(whitespaceCollapseRegex, " ")
        return CardTopHint(
            kind = TopHintKind.QR_CODE,
            displayLine = "二维码 · ${singleLine.take(24)}",
            copyValue = trimmed,
            copyToast = "已复制二维码内容",
            actionUrl = if (trimmed.startsWith("weixin://", ignoreCase = true)) trimmed else null
        )
    }

    fun selectWinner(current: CardTopHint?, candidate: CardTopHint?): CardTopHint? {
        if (candidate == null) return current
        if (current == null) return candidate
        return if (candidate.kind.priority > current.kind.priority) candidate else current
    }

    fun canReplace(current: CardTopHint?, candidate: CardTopHint?): Boolean {
        return candidate != null && (current == null || candidate.kind.priority > current.kind.priority)
    }
}
