package com.hyperhalo.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Zero-network, sub-millisecond offline converter for Stage-1 / Stage-2 subtle bottom annotations.
 * Supports:
 * - Currencies (built-in baseline table + optional cached live rates from [FxRateCache])
 * - Physical & digital units (length, weight, temperature, volume, speed, area, storage)
 * - Timezones (converting foreign zone times into the user's local timezone)
 *
 * Strictly guarded against false positives (e.g. regex/shell `$1`, CSS `10px`, version strings,
 * and long paragraphs > 30 non-whitespace chars).
 */
object QuickConversionEngine {

    enum class Kind {
        CURRENCY,
        UNIT,
        TIMEZONE
    }

    data class ConversionResult(
        val kind: Kind,
        val displayLine: String,
        val copyValue: String,
        val isStale: Boolean = false
    )

    const val MAX_TRIGGER_NON_WS_CHARS = 30
    const val STALE_THRESHOLD_MS = 7L * 24L * 60L * 60L * 1000L

    /**
     * Built-in baseline rates expressed as 1 USD = X currency.
     * Used offline when no fresher cached rates exist (marked with `· 较旧`).
     */
    val BASELINE_RATES_PER_USD: Map<String, Double> = linkedMapOf(
        "USD" to 1.0,
        "CNY" to 7.24,
        "HKD" to 7.78,
        "EUR" to 0.92,
        "GBP" to 0.79,
        "JPY" to 153.0,
        "KRW" to 1390.0,
        "TWD" to 32.3,
        "SGD" to 1.34,
        "AUD" to 1.54,
        "CAD" to 1.39,
        "CHF" to 0.88,
        "MYR" to 4.44,
        "THB" to 34.5
    )

    val SUPPORTED_TARGET_CURRENCIES: List<Pair<String, String>> = listOf(
        "CNY" to "人民币 (CNY)",
        "HKD" to "港币 (HKD)",
        "USD" to "美元 (USD)",
        "JPY" to "日元 (JPY)",
        "EUR" to "欧元 (EUR)",
        "GBP" to "英镑 (GBP)",
        "TWD" to "新台币 (TWD)"
    )

    private val currencySymbols = mapOf(
        "CNY" to "¥",
        "HKD" to "HK$",
        "USD" to "$",
        "EUR" to "€",
        "GBP" to "£",
        "JPY" to "JPY ",
        "KRW" to "₩",
        "TWD" to "NT$",
        "SGD" to "S$",
        "AUD" to "A$",
        "CAD" to "C$",
        "CHF" to "CHF ",
        "MYR" to "RM",
        "THB" to "฿"
    )

    private val currencyNames = mapOf(
        "CNY" to "人民币",
        "HKD" to "港币",
        "USD" to "美元",
        "EUR" to "欧元",
        "GBP" to "英镑",
        "JPY" to "日元",
        "KRW" to "韩元",
        "TWD" to "新台币",
        "SGD" to "新币",
        "AUD" to "澳元",
        "CAD" to "加元",
        "CHF" to "瑞郎",
        "MYR" to "马币",
        "THB" to "泰铢"
    )

    // --- Regexes with strict boundaries ---
    private val hexLiteralRegex = Regex("""(?<![A-Za-z0-9_])0x[0-9A-Fa-f]+""")
    private val rangeConnectorRegex = Regex("""^\s*(?:[-~～–—]+|到|至|to)\s*$""", RegexOption.IGNORE_CASE)
    private val kuaiClassifierFollowerRegex = Regex(
        """^(?:电池|电芯|电|饼干|饼|糖|肉|鱼|鸡|鸭|鹅|猪|牛|羊|布|砖|石|木|板|冰|手表|表|屏幕|屏|硬盘|显卡|主板|内存|芯片|玻璃|瓦|地|田|土|云|玉|金|银|铁|铜|钢|炭|煤|肥皂|香皂|橡皮|蛋糕|面包|披萨|豆腐|西瓜|苹果|水果|巧克力|腹肌|肌肉|骨头|皮|纸|牌|奖牌|金牌|银牌|铜牌|碑|毛巾|手帕|抹布|窗帘|地毯|模组|区域)"""
    )
    private val yuanNonCurrencyFollowerRegex = Regex(
        """^(?:[一二三四五六七八九十多高]次|方程|函数|运算|数组|组|环|素|老|勋|宵|旦|气|神|婴|音|宇宙)"""
    )
    private val daoNonCurrencyFollowerRegex = Regex(
        """^(?:流|片|刃|锋|口|疤|伤|客|法|光|剑|叉|具|子|柄|鞘|郎|削|切|砍|捅)"""
    )
    private val englishInPhraseFollowerRegex = Regex("""^\s+[A-Za-z0-9]""")

    private val prefixCurrencyRegex = Regex(
        """(?<![A-Za-z0-9_])(HK\$|US\$|NT\$|S\$|A\$|C\$|CA\$|AU\$|CN¥|JP¥|RMB|USD|CNY|HKD|EUR|GBP|JPY|KRW|TWD|SGD|AUD|CAD|CHF|MYR|THB|人民币|美元|美金|港币|港元|欧元|英镑|英磅|日元|日圆|韩元|新台币|台币|新币|澳元|加元|瑞郎|马币|泰铢|[$€£¥₩])(\s*)(\d{1,3}(?:,\d{3})+(?:\.\d{1,4})?|\d+(?:\.\d{1,4})?)([kKmMwW万亿]?)(?![A-Za-z0-9_])""",
        RegexOption.IGNORE_CASE
    )

    private val suffixCurrencyRegex = Regex(
        """(?<![A-Za-z0-9_.$¥€£])(?<!\d,)(\d{1,3}(?:,\d{3})+(?:\.\d{1,4})?|\d+(?:\.\d{1,4})?)([kKmMwW万亿]?)\s*(USD|CNY|RMB|HKD|EUR|GBP|JPY|KRW|TWD|SGD|AUD|CAD|CHF|MYR|THB|美元|美金|刀|人民币|块|元|港币|港元|欧元|英镑|英磅|镑|日元|日圆|円|韩元|新台币|台币|新币|澳元|加元|瑞郎|马币|泰铢)(?![A-Za-z0-9_])""",
        RegexOption.IGNORE_CASE
    )

    private val feetInchesRegex = Regex(
        """(?<![A-Za-z0-9_])([3-8])\s*['′]\s*(\d{1,2}(?:\.\d+)?)\s*["″]?(?![A-Za-z0-9_])"""
    )

    private val unitRegex = Regex(
        """(?<![A-Za-z0-9_.])(?<!\d,)(-?(?:\d{1,3}(?:,\d{3})+(?:\.\d{1,4})?|\d+(?:\.\d{1,4})?))\s*(°C|°F|℃|℉|km/h|mph|fl\s*oz|sq\s*ft|m²|ft²|km|cm|mm|mi|yd|ft|in|kg|lb|lbs|oz|ml|mL|gal|TB|GB|MB|KB|英里|公里|千米|英尺|英寸|磅|盎司|加仑|摄氏度|华氏度|平方米|平方英尺)(?![A-Za-z0-9_])""",
        RegexOption.IGNORE_CASE
    )

    private val tzTimeRegex = Regex(
        """(?<![A-Za-z0-9_])(\d{1,2})(?::(\d{2}))?\s*(am|pm)?\s*(UTC[+-]\d{1,2}(?::\d{2})?|GMT[+-]\d{1,2}(?::\d{2})?|PST|PDT|EST|EDT|CST|CDT|MST|MDT|UTC|GMT|BST|CET|CEST|JST|KST|SGT|HKT|AEST|AEDT|IST)(?![A-Za-z0-9_])""",
        RegexOption.IGNORE_CASE
    )

    private val tzPrefixTimeRegex = Regex(
        """(?<![A-Za-z0-9_])(UTC[+-]\d{1,2}(?::\d{2})?|GMT[+-]\d{1,2}(?::\d{2})?|PST|PDT|EST|EDT|MST|MDT|UTC|GMT|BST|CET|CEST|JST|KST|SGT|HKT|AEST|AEDT)\s+(\d{1,2}):(\d{2})(?![A-Za-z0-9_])""",
        RegexOption.IGNORE_CASE
    )

    private val zoneAliases: Map<String, ZoneId> = mapOf(
        "PST" to ZoneOffset.ofHours(-8),
        "PDT" to ZoneOffset.ofHours(-7),
        "MST" to ZoneOffset.ofHours(-7),
        "MDT" to ZoneOffset.ofHours(-6),
        "CST" to ZoneOffset.ofHours(8),
        "CDT" to ZoneOffset.ofHours(-5),
        "EST" to ZoneOffset.ofHours(-5),
        "EDT" to ZoneOffset.ofHours(-4),
        "UTC" to ZoneOffset.UTC,
        "GMT" to ZoneOffset.UTC,
        "BST" to ZoneOffset.ofHours(1),
        "CET" to ZoneOffset.ofHours(1),
        "CEST" to ZoneOffset.ofHours(2),
        "IST" to ZoneOffset.ofHoursMinutes(5, 30),
        "SGT" to ZoneOffset.ofHours(8),
        "HKT" to ZoneOffset.ofHours(8),
        "JST" to ZoneOffset.ofHours(9),
        "KST" to ZoneOffset.ofHours(9),
        "AEST" to ZoneOffset.ofHours(10),
        "AEDT" to ZoneOffset.ofHours(11)
    )

    fun convert(
        rawText: String,
        targetCurrencies: List<String> = listOf("CNY"),
        ratesPerUsd: Map<String, Double> = BASELINE_RATES_PER_USD,
        ratesUpdatedAtMs: Long = 0L,
        nowMillis: Long = System.currentTimeMillis(),
        localZoneId: ZoneId = ZoneId.systemDefault()
    ): ConversionResult? {
        // Fast zero-allocation pre-check: reject long or multi-line text before allocating.
        var nonEmptyLines = 0
        var lineHasContent = false
        var nonWsCount = 0
        for (ch in rawText) {
            if (ch == '\n' || ch == '\r') {
                if (lineHasContent) {
                    nonEmptyLines++
                    if (nonEmptyLines > 3) return null
                    lineHasContent = false
                }
            } else if (!ch.isWhitespace() && ch != '\u00A0' && ch != '\u202F' && ch != '\u3000' && ch != '\uFEFF') {
                lineHasContent = true
                nonWsCount++
                if (nonWsCount > MAX_TRIGGER_NON_WS_CHARS) return null
            }
        }
        if (lineHasContent) {
            nonEmptyLines++
            if (nonEmptyLines > 3) return null
        }
        if (nonWsCount < 2) return null

        val trimmedRaw = rawText.trim()
        val text = normalizeInput(trimmedRaw)
        // Never trigger on URLs or hex literals
        if (text.startsWith("http://", ignoreCase = true) ||
            text.startsWith("https://", ignoreCase = true) ||
            hexLiteralRegex.containsMatchIn(text)
        ) {
            return null
        }

        // 1. Timezone conversion (check before units/currency so "3pm EST" doesn't collide)
        tryConvertTimezone(text, nowMillis, localZoneId)?.let { return it }

        // 2. Currency conversion
        tryConvertCurrency(text, targetCurrencies, ratesPerUsd, ratesUpdatedAtMs, nowMillis)?.let { return it }

        // 3. Unit conversion
        tryConvertUnit(text)?.let { return it }

        return null
    }

    private data class CurrencyHit(
        val start: Int,
        val end: Int,
        val code: String,
        val amount: Double
    )

    private fun tryConvertCurrency(
        text: String,
        targetCurrencies: List<String>,
        ratesPerUsd: Map<String, Double>,
        ratesUpdatedAtMs: Long,
        nowMillis: Long
    ): ConversionResult? {
        val candidates = mutableListOf<CurrencyHit>()

        for (m in prefixCurrencyRegex.findAll(text)) {
            val symbol = m.groupValues[1]
            val space = m.groupValues[2]
            val numStr = m.groupValues[3]
            val multStr = m.groupValues[4]

            // Anti-false-positive guard for code/shell/regex variables like "$1", "$2", "$0"
            if (symbol == "$" && space.isEmpty() && multStr.isEmpty() && !numStr.contains('.') && !numStr.contains(',')) {
                val n = numStr.toIntOrNull()
                if (n != null && n < 10) continue
            }
            val code = mapSymbolOrCode(symbol)
            val parsed = parseScaledNumber(numStr, multStr)
            if (code != null && parsed != null && parsed > 0.0) {
                candidates += CurrencyHit(m.range.first, m.range.last, code, parsed)
            }
        }

        for (m in suffixCurrencyRegex.findAll(text)) {
            val numStr = m.groupValues[1]
            val multStr = m.groupValues[2]
            val unit = m.groupValues[3]
            val after = text.substring((m.range.last + 1).coerceAtMost(text.length))
            if ((unit == "块" && kuaiClassifierFollowerRegex.containsMatchIn(after)) ||
                (unit == "元" && yuanNonCurrencyFollowerRegex.containsMatchIn(after)) ||
                (unit == "刀" && daoNonCurrencyFollowerRegex.containsMatchIn(after))
            ) {
                continue
            }
            val code = mapSymbolOrCode(unit)
            val parsed = parseScaledNumber(numStr, multStr)
            if (code != null && parsed != null && parsed > 0.0) {
                candidates += CurrencyHit(m.range.first, m.range.last, code, parsed)
            }
        }

        if (candidates.isEmpty()) return null
        candidates.sortBy { it.start }
        val hits = mutableListOf<CurrencyHit>()
        for (hit in candidates) {
            if (hits.none { hit.start <= it.end && hit.end >= it.start }) {
                hits += hit
            }
        }

        val cleanTargets = targetCurrencies
            .map { it.uppercase(Locale.US) }
            .filter { it in BASELINE_RATES_PER_USD }
            .distinct()
            .take(2)
            .ifEmpty { listOf("CNY") }

        val isStale = ratesUpdatedAtMs <= 0L ||
            nowMillis < ratesUpdatedAtMs ||
            (nowMillis - ratesUpdatedAtMs) > STALE_THRESHOLD_MS

        if (hits.size == 2) {
            val first = hits[0]
            val second = hits[1]
            val between = if (second.start > first.end) text.substring(first.end + 1, second.start) else ""
            val isRange = rangeConnectorRegex.matches(between)
            val r1 = ratesPerUsd[first.code] ?: BASELINE_RATES_PER_USD[first.code]
            val r2 = ratesPerUsd[second.code] ?: BASELINE_RATES_PER_USD[second.code]
            if (r1 != null && r1 > 0.0 && r2 != null && r2 > 0.0) {
                val dst = cleanTargets.firstOrNull { it != first.code && it != second.code }
                    ?: cleanTargets.firstOrNull { it != first.code }
                    ?: if (first.code == "CNY") "USD" else "CNY"
                val dstRate = ratesPerUsd[dst] ?: BASELINE_RATES_PER_USD[dst]
                if (dstRate != null && dstRate > 0.0) {
                    val v1 = formatCurrency(dst, (first.amount / r1) * dstRate)
                    val v2 = formatCurrency(dst, (second.amount / r2) * dstRate)
                    val combinedCopy = if (isRange) "$v1 ~ $v2" else "$v1 · $v2"
                    val body = "≈ $combinedCopy"
                    val display = if (isStale) "$body · 较旧" else body
                    return ConversionResult(
                        kind = Kind.CURRENCY,
                        displayLine = display,
                        copyValue = combinedCopy,
                        isStale = isStale
                    )
                }
            }
        }

        val first = hits.first()
        val src = first.code
        val amt = first.amount
        val srcRate = ratesPerUsd[src] ?: BASELINE_RATES_PER_USD[src] ?: return null
        if (srcRate <= 0.0) return null

        val effectiveTargets = cleanTargets.filter { it != src }.ifEmpty {
            // If user selected CNY and grabbed CNY, fall back to USD so conversion is still useful
            listOf(if (src == "CNY") "USD" else "CNY")
        }

        val usdAmount = amt / srcRate
        val formattedParts = effectiveTargets.mapNotNull { dst ->
            val dstRate = ratesPerUsd[dst] ?: BASELINE_RATES_PER_USD[dst] ?: return@mapNotNull null
            val converted = usdAmount * dstRate
            formatCurrency(dst, converted)
        }
        if (formattedParts.isEmpty()) return null

        val primaryCopy = formattedParts.first()
        val body = "≈ " + formattedParts.joinToString(" · ")
        val display = if (isStale) "$body · 较旧" else body
        return ConversionResult(
            kind = Kind.CURRENCY,
            displayLine = display,
            copyValue = primaryCopy,
            isStale = isStale
        )
    }

    private fun mapSymbolOrCode(raw: String): String? {
        return when (raw.trim().uppercase(Locale.US)) {
            "$", "US$", "USD", "美元", "美金", "刀" -> "USD"
            "¥", "CN¥", "CNY", "RMB", "人民币", "块", "元" -> "CNY"
            "HK$", "HKD", "港币", "港元" -> "HKD"
            "€", "EUR", "欧元" -> "EUR"
            "£", "GBP", "英镑", "英磅", "镑" -> "GBP"
            "JP¥", "JPY", "日元", "日圆", "円" -> "JPY"
            "₩", "KRW", "韩元" -> "KRW"
            "NT$", "TWD", "新台币", "台币" -> "TWD"
            "S$", "SGD", "新币" -> "SGD"
            "A$", "AU$", "AUD", "澳元" -> "AUD"
            "C$", "CA$", "CAD", "加元" -> "CAD"
            "CHF", "瑞郎" -> "CHF"
            "MYR", "马币" -> "MYR"
            "THB", "泰铢" -> "THB"
            else -> null
        }
    }

    private fun parseScaledNumber(numStr: String, multStr: String): Double? {
        val base = numStr.replace(",", "").toDoubleOrNull() ?: return null
        val mult = when (multStr.lowercase(Locale.US)) {
            "k" -> 1_000.0
            "w", "万" -> 10_000.0
            "m" -> 1_000_000.0
            "亿" -> 100_000_000.0
            else -> 1.0
        }
        return base * mult
    }

    private fun formatCurrency(code: String, value: Double): String {
        val sym = currencySymbols[code] ?: "$code "
        val rounded = when {
            !value.isFinite() -> return ""
            code == "JPY" || code == "KRW" -> String.format(Locale.US, "%,d", value.roundToLong())
            else -> trimTrailingDecimalZeros(String.format(Locale.US, "%,.2f", value))
        }
        val suffix = if (code == "CNY" || code == "HKD" || code == "USD" || code == "EUR" || code == "GBP") {
            " $code"
        } else {
            ""
        }
        return "$sym$rounded$suffix".trim()
    }

    private fun trimTrailingDecimalZeros(formatted: String): String {
        if (!formatted.contains('.')) return formatted
        return formatted.trimEnd('0').trimEnd('.')
    }

    private val multiSpaceRegex = Regex(""" {2,}""")
    private val anyWhitespaceRegex = Regex("""\s+""")
    private val hhmmFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    private fun normalizeInput(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch in '\uFF10'..'\uFF19' -> sb.append(('0'.code + (ch.code - '\uFF10'.code)).toChar())
                ch == '\uFF0E' -> sb.append('.')
                ch == '\uFF0C' -> sb.append(',')
                ch == '\uFFE5' -> sb.append('¥')
                ch == '\uFF04' -> sb.append('$')
                ch == '\uFFE1' -> sb.append('£')
                ch == '\r' || ch == '\n' || ch == '\t' ||
                    ch == '\u00A0' || ch == '\u202F' || ch == '\u205F' || ch == '\u3000' ||
                    ch in '\u2000'..'\u200D' || ch == '\uFEFF' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString().replace(multiSpaceRegex, " ").trim()
    }

    private fun tryConvertUnit(text: String): ConversionResult? {
        feetInchesRegex.find(text)?.let { m ->
            val feet = m.groupValues[1].toDoubleOrNull() ?: return@let
            val inches = m.groupValues[2].toDoubleOrNull() ?: return@let
            if (inches < 12.0) {
                val cm = (feet * 12.0 + inches) * 2.54
                val formatted = "${formatSmart(cm)} cm"
                return ConversionResult(Kind.UNIT, "≈ $formatted", formatted)
            }
        }

        for (m in unitRegex.findAll(text)) {
            val numStr = m.groupValues[1]
            val value = numStr.replace(",", "").toDoubleOrNull() ?: continue
            val rawUnit = m.groupValues[2].replace(anyWhitespaceRegex, "").lowercase(Locale.US)
            if (rawUnit == "in") {
                val unitOffset = m.value.length - m.groupValues[2].length
                val hadSpaceBeforeUnit = unitOffset > 0 && m.value[unitOffset - 1].isWhitespace()
                val after = text.substring((m.range.last + 1).coerceAtMost(text.length))
                if (hadSpaceBeforeUnit && englishInPhraseFollowerRegex.containsMatchIn(after)) {
                    continue
                }
            }

            val pair: Pair<String, String> = when (rawUnit) {
            "°f", "℉", "华氏度" -> {
                val c = (value - 32.0) * 5.0 / 9.0
                "${formatSmart(c)} °C" to "${formatSmart(c)}°C"
            }
            "°c", "℃", "摄氏度" -> {
                val f = value * 9.0 / 5.0 + 32.0
                "${formatSmart(f)} °F" to "${formatSmart(f)}°F"
            }
            "mi", "英里" -> {
                val km = value * 1.609344
                "${formatSmart(km)} km" to "${formatSmart(km)} km"
            }
            "km", "公里", "千米" -> {
                val mi = value / 1.609344
                "${formatSmart(mi)} mi" to "${formatSmart(mi)} mi"
            }
            "ft", "英尺" -> {
                val cm = value * 30.48
                val out = if (cm >= 100.0) "${formatSmart(cm / 100.0)} m" else "${formatSmart(cm)} cm"
                out to out
            }
            "in", "英寸" -> {
                val cm = value * 2.54
                "${formatSmart(cm)} cm" to "${formatSmart(cm)} cm"
            }
            "yd" -> {
                val meters = value * 0.9144
                "${formatSmart(meters)} m" to "${formatSmart(meters)} m"
            }
            "cm" -> {
                val inches = value / 2.54
                "${formatSmart(inches)} in" to "${formatSmart(inches)} in"
            }
            "mm" -> {
                val inches = value / 25.4
                "${formatSmart(inches)} in" to "${formatSmart(inches)} in"
            }
            "lb", "lbs", "磅" -> {
                val kg = value * 0.45359237
                "${formatSmart(kg)} kg" to "${formatSmart(kg)} kg"
            }
            "kg" -> {
                val lb = value / 0.45359237
                "${formatSmart(lb)} lb" to "${formatSmart(lb)} lb"
            }
            "oz", "盎司" -> {
                val g = value * 28.349523
                "${formatSmart(g)} g" to "${formatSmart(g)} g"
            }
            "floz" -> {
                val ml = value * 29.57353
                "${formatSmart(ml)} mL" to "${formatSmart(ml)} mL"
            }
            "gal", "加仑" -> {
                val l = value * 3.7854118
                "${formatSmart(l)} L" to "${formatSmart(l)} L"
            }
            "ml" -> {
                val floz = value / 29.57353
                "${formatSmart(floz)} fl oz" to "${formatSmart(floz)} fl oz"
            }
            "mph" -> {
                val kmh = value * 1.609344
                "${formatSmart(kmh)} km/h" to "${formatSmart(kmh)} km/h"
            }
            "km/h" -> {
                val mph = value / 1.609344
                "${formatSmart(mph)} mph" to "${formatSmart(mph)} mph"
            }
            "sqft", "ft²", "平方英尺" -> {
                val sqm = value * 0.09290304
                "${formatSmart(sqm)} m²" to "${formatSmart(sqm)} m²"
            }
            "m²", "平方米" -> {
                val sqft = value / 0.09290304
                "${formatSmart(sqft)} ft²" to "${formatSmart(sqft)} ft²"
            }
            "tb" -> {
                val gb = value * 1024.0
                "${formatSmart(gb)} GB" to "${formatSmart(gb)} GB"
            }
            "gb" -> {
                val out = if (value >= 1024.0) "${formatSmart(value / 1024.0)} TB" else "${formatSmart(value * 1024.0)} MB"
                out to out
            }
            "mb" -> {
                val out = if (value >= 1024.0) "${formatSmart(value / 1024.0)} GB" else "${formatSmart(value * 1024.0)} KB"
                out to out
            }
            "kb" -> {
                val out = if (value >= 1024.0) "${formatSmart(value / 1024.0)} MB" else "${formatSmart(value * 1024.0)} B"
                out to out
            }
            else -> null
        } ?: continue

            return ConversionResult(
                kind = Kind.UNIT,
                displayLine = "≈ ${pair.first}",
                copyValue = pair.second
            )
        }
        return null
    }

    private fun tryConvertTimezone(
        text: String,
        nowMillis: Long,
        localZoneId: ZoneId
    ): ConversionResult? {
        var hour: Int
        var minute: Int
        var zoneToken: String

        val m1 = tzTimeRegex.find(text)
        if (m1 != null) {
            val rawHour = m1.groupValues[1].toIntOrNull() ?: return null
            minute = m1.groupValues[2].toIntOrNull() ?: 0
            val amPm = m1.groupValues[3].lowercase(Locale.US)
            zoneToken = m1.groupValues[4].uppercase(Locale.US)

            if (amPm.isEmpty() && m1.groupValues[2].isEmpty()) {
                // Require either ":mm" or "am/pm" so "8 UTC" doesn't false-trigger easily
                return null
            }
            hour = when (amPm) {
                "am" -> {
                    if (rawHour !in 1..12) return null
                    if (rawHour == 12) 0 else rawHour
                }
                "pm" -> {
                    if (rawHour !in 1..12) return null
                    if (rawHour in 1..11) rawHour + 12 else rawHour
                }
                else -> rawHour
            }
        } else {
            val m2 = tzPrefixTimeRegex.find(text) ?: return null
            zoneToken = m2.groupValues[1].uppercase(Locale.US)
            hour = m2.groupValues[2].toIntOrNull() ?: return null
            minute = m2.groupValues[3].toIntOrNull() ?: return null
        }

        if (hour !in 0..23 || minute !in 0..59) return null
        val sourceZone = resolveZoneId(zoneToken) ?: return null

        val nowInstant = Instant.ofEpochMilli(nowMillis)
        val srcDate = ZonedDateTime.ofInstant(nowInstant, sourceZone).toLocalDate()
        val srcZdt = ZonedDateTime.of(srcDate, LocalTime.of(hour, minute), sourceZone)
        val localZdt = srcZdt.withZoneSameInstant(localZoneId)

        // Skip if source offset already equals local offset (no meaningful conversion)
        if (srcZdt.offset == localZdt.offset) return null

        val localToday: LocalDate = ZonedDateTime.ofInstant(nowInstant, localZoneId).toLocalDate()
        val dayPrefix = when (localZdt.toLocalDate().toEpochDay() - localToday.toEpochDay()) {
            1L -> "次日 "
            -1L -> "昨日 "
            else -> ""
        }
        val hhmm = localZdt.format(hhmmFormatter)
        val copyVal = "${dayPrefix}$hhmm"
        return ConversionResult(
            kind = Kind.TIMEZONE,
            displayLine = "本地 $copyVal",
            copyValue = copyVal
        )
    }

    private fun resolveZoneId(token: String): ZoneId? {
        zoneAliases[token]?.let { return it }
        if (token.startsWith("UTC") || token.startsWith("GMT")) {
            val offsetPart = token.removePrefix("UTC").removePrefix("GMT")
            if (offsetPart.isEmpty()) return ZoneOffset.UTC
            val normalized = normalizeOffset(offsetPart) ?: return null
            return runCatching { ZoneOffset.of(normalized) }.getOrNull()
        }
        return null
    }

    private fun normalizeOffset(raw: String): String? {
        val sign = raw.firstOrNull() ?: return null
        if (sign != '+' && sign != '-') return null
        val rest = raw.substring(1)
        val parts = rest.split(':')
        if (parts.size > 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
        if (h !in 0..18 || m !in 0..59) return null
        if (h == 18 && m > 0) return null
        return String.format(Locale.US, "%c%02d:%02d", sign, h, m)
    }

    private fun formatSmart(value: Double): String {
        val absVal = abs(value)
        return when {
            absVal >= 100.0 -> String.format(Locale.US, "%.1f", value).removeSuffix(".0")
            absVal >= 10.0 -> String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
            else -> String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
        }
    }
}
