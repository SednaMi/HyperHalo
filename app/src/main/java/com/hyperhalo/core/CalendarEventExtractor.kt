package com.hyperhalo.core

import java.time.LocalDate
import java.util.Calendar

/**
 * Lightweight, zero-dependency offline extractor that parses Chinese & English
 * dates, times, time ranges, titles, and locations from arbitrary text snippets
 * for one-drag Calendar event creation.
 */
object CalendarEventExtractor {

    data class ExtractedEvent(
        val title: String,
        val description: String,
        val beginTimeMillis: Long?,
        val endTimeMillis: Long?,
        val allDay: Boolean,
        val location: String? = null
    )

    private data class DateMatch(
        val year: Int,
        val month: Int, // 1..12
        val day: Int,
        val range: IntRange
    )

    private data class TimeOfDay(
        val hour: Int,   // 0..23
        val minute: Int, // 0..59
        val dayOverflow: Int = 0
    )

    private data class TimeMatch(
        val start: TimeOfDay,
        val end: TimeOfDay?,
        val range: IntRange
    )

    private val fullDateRegex = Regex(
        """(?<!\d)(20\d{2})\s*[年\-/.]\s*(\d{1,2})\s*[月\-/.]\s*(\d{1,2})\s*[日号]?(?!\d)"""
    )
    private val monthDayCnRegex = Regex(
        """(?<!\d)(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]?(?!\d)"""
    )
    private val monthDaySlashRegex = Regex(
        """(?<![\dA-Za-z:/.\-¥￥$€£₩])(\d{1,2})([/.\-])(\d{1,2})(?![\dA-Za-z:/.\-])"""
    )
    private val numericUnitSuffixRegex = Regex(
        """^\s*(?:%|‰|分钟|小时|秒|天|周|个月|年|元|块|刀|美元|人民币|人|个|次|件|张|条|本|位|倍|折|分(?:钟)?|米|厘米|毫米|公里|千米|克|千克|斤|公斤|ml|mL|L|kg|g|cm|mm|km|px|dp|sp|MB|GB|TB|KB|Hz|°|℃|℉)""",
        RegexOption.IGNORE_CASE
    )
    private val decimalPrefixGuardRegex = Regex(
        """(?:评分|得分|分数|版本|价格|售价|单价|满|减|折|率|比|约|共|重|长|宽|高|厚|¥|￥|\$|€|£|v)\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val dateContextHintRegex = Regex(
        """日期|截止|会议|日程|周[一二三四五六日天]|星期|礼拜|上午|下午|晚上|早上|凌晨|中午|傍晚|明早|明晚|今晚|活动|预约|安排|出发|返程|开售|发布|考试|面试|复诊|聚餐|看电影|:\d{2}|：\d{2}|\d+\s*(?:am|pm)|[0-9一二两三四五六七八九十]\s*点""",
        RegexOption.IGNORE_CASE
    )
    private val relativeDayRegex = Regex(
        """(大后天|后天|明天|明日|今天|今日|明早|明晚|今晚|今早)"""
    )
    private val weekdayRegex = Regex(
        """(下下|下|本|这)?(?:周|星期|礼拜)([一二三四五六日天1-7])"""
    )

    // Time ranges like "14:00-15:30", "下午2点到4点半", "9:00 至 10:30"
    private val colonTimeRangeRegex = Regex(
        """(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|今晚|明早|明晚)?\s*(\d{1,2})[:：](\d{2})\s*(am|pm)?\s*(?:[-~～至到])\s*(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上)?\s*(\d{1,2})[:：](\d{2})\s*(am|pm)?""",
        RegexOption.IGNORE_CASE
    )
    private val cnTimeRangeRegex = Regex(
        """(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|今晚|明早|明晚)?\s*([0-9一二两三四五六七八九十]{1,3})\s*[点时](半|([0-5]?\d)\s*分?)?\s*(?:[-~～至到])\s*(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上)?\s*([0-9一二两三四五六七八九十]{1,3})\s*[点时](半|([0-5]?\d)\s*分?)?"""
    )
    private val colonTimeRegex = Regex(
        """(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|今晚|明早|明晚)?\s*(\d{1,2})[:：](\d{2})\s*(am|pm)?""",
        RegexOption.IGNORE_CASE
    )
    private val cnTimeRegex = Regex(
        """(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|今晚|明早|明晚)?\s*([0-9一二两三四五六七八九十]{1,3})\s*([点时])(半|一刻|三刻|([0-5]?\d)\s*分?)?"""
    )
    private val yiDianIdiomSuffixRegex = Regex(
        """^(?:点|都|也|儿|不|没|就|才|半会|间|兴起|冲动|之间|小)"""
    )
    private val yiDianIdiomPrefixRegex = Regex(
        """(?:有|差|好|坏|快|慢|早|晚|多|少|这|那|哪|再|更|稍|略|一)$"""
    )
    private val cnPointNonTimeFollowerRegex = Regex(
        """^(?:建议|意见|看法|原因|问题|注意|要求|体会|总结|说明|收获|感受|启示|想法|理由|变化|区别|优势|不足|改进|思考|经验|措施|内容|核心|原则|重点|要点|难点|亮点|特点|优点|缺点|痛点|卖点|提示|事项|心得|感悟|规则|步骤|方法|技巧|思路|结论|发现|疑问|目标|标准|条件|因素|影响|作用|意义|价值|风险|隐患|挑战|趋势|方向|细节|地方|东西|意思|道理|水平|本事|用|关系|差别|差距|感觉|印象|毛病|遗憾)"""
    )
    private val amPmTimeRegex = Regex(
        """(?<![\dA-Za-z])(\d{1,2})(?::(\d{2}))?\s*(am|pm)(?![A-Za-z])""",
        RegexOption.IGNORE_CASE
    )

    private val locationRegex = Regex(
        """(?:地点|位置|地址|会议室)\s*[:：]\s*([^\n，,。；;]{2,32})"""
    )

    private val leadingFillerRegex = Regex(
        """^(?:提醒我|记得|别忘了|不要忘了|安排|预定|预约|定个日程|新建日程|日程|活动|会议|在|于|去|到|的|[:：,，、\-\s])+"""
    )
    private val multiWhitespaceRegex = Regex("""\s+""")
    private val trailingFillerRegex = Regex(
        """(?:[:：,，、\-\s]|的|一下|哦|哈|吧|呀|啊)+$"""
    )

    private const val DEFAULT_DURATION_MS = 60L * 60L * 1000L

    /**
     * Returns true if [text] contains a clear date or time signal suitable for creating a calendar event.
     */
    fun hasCalendarSignal(text: String, nowMillis: Long = System.currentTimeMillis()): Boolean {
        return extract(text, nowMillis) != null
    }

    /**
     * Parses [rawText] into an [ExtractedEvent], or returns null when no clear date/time is present.
     */
    fun extract(rawText: String, nowMillis: Long = System.currentTimeMillis()): ExtractedEvent? {
        val text = rawText.trim()
        if (text.length < 2 || text.length > 500) return null
        // Skip pure URLs so link-heavy text doesn't false-trigger calendar pinning
        if (text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true)) {
            if (!text.contains('\n') && !text.contains(' ')) return null
        }

        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val dateMatch = parseDate(text, nowCal)
        val timeMatch = parseTime(text)

        if (dateMatch == null && timeMatch == null) return null

        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        if (dateMatch != null) {
            cal.set(Calendar.YEAR, dateMatch.year)
            cal.set(Calendar.MONTH, dateMatch.month - 1)
            cal.set(Calendar.DAY_OF_MONTH, dateMatch.day)
        }

        val allDay: Boolean
        val beginMillis: Long
        val endMillis: Long

        if (timeMatch != null) {
            allDay = false
            if (timeMatch.start.dayOverflow > 0) {
                cal.add(Calendar.DAY_OF_MONTH, timeMatch.start.dayOverflow)
            }
            cal.set(Calendar.HOUR_OF_DAY, timeMatch.start.hour)
            cal.set(Calendar.MINUTE, timeMatch.start.minute)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            // If only a time was given (no date) and it already passed today, schedule for tomorrow
            if (dateMatch == null && timeMatch.start.dayOverflow == 0 && cal.timeInMillis < nowMillis - 5 * 60_000L) {
                cal.add(Calendar.DAY_OF_MONTH, 1)
            }
            beginMillis = cal.timeInMillis
            endMillis = if (timeMatch.end != null) {
                val endCal = (cal.clone() as Calendar).apply {
                    set(Calendar.HOUR_OF_DAY, timeMatch.end.hour)
                    set(Calendar.MINUTE, timeMatch.end.minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (endCal.timeInMillis <= beginMillis) {
                    endCal.add(Calendar.DAY_OF_MONTH, 1)
                }
                endCal.timeInMillis
            } else {
                beginMillis + DEFAULT_DURATION_MS
            }
        } else {
            allDay = true
            cal.set(Calendar.HOUR_OF_DAY, 9)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            beginMillis = cal.timeInMillis
            endMillis = beginMillis + DEFAULT_DURATION_MS
        }

        val location = locationRegex.find(text)?.groupValues?.getOrNull(1)?.trim()
        val title = buildTitle(text, dateMatch?.range, timeMatch?.range, location)

        return ExtractedEvent(
            title = title,
            description = text,
            beginTimeMillis = beginMillis,
            endTimeMillis = endMillis,
            allDay = allDay,
            location = location
        )
    }

    /**
     * Always produces a usable [ExtractedEvent] when the user explicitly drags text onto Calendar,
     * even if no explicit date/time was detected (defaults to next whole hour with text as title).
     */
    fun extractOrFallback(rawText: String, nowMillis: Long = System.currentTimeMillis()): ExtractedEvent {
        extract(rawText, nowMillis)?.let { return it }
        val text = rawText.trim()
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            add(Calendar.HOUR_OF_DAY, 1)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val title = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(60).orEmpty()
            .ifBlank { "新建日程" }
        return ExtractedEvent(
            title = title,
            description = text.take(2000),
            beginTimeMillis = cal.timeInMillis,
            endTimeMillis = cal.timeInMillis + DEFAULT_DURATION_MS,
            allDay = false,
            location = locationRegex.find(text.take(500))?.groupValues?.getOrNull(1)?.trim()
        )
    }

    private fun parseDate(text: String, now: Calendar): DateMatch? {
        fullDateRegex.find(text)?.let { m ->
            val y = m.groupValues[1].toIntOrNull() ?: return@let
            val mo = m.groupValues[2].toIntOrNull() ?: return@let
            val d = m.groupValues[3].toIntOrNull() ?: return@let
            if (isValidDate(y, mo, d)) {
                return DateMatch(y, mo, d, m.range)
            }
        }

        monthDayCnRegex.find(text)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull() ?: return@let
            val d = m.groupValues[2].toIntOrNull() ?: return@let
            val y = resolveYearForMonthDay(mo, d, now)
            if (isValidDate(y, mo, d)) {
                return DateMatch(y, mo, d, m.range)
            }
        }

        relativeDayRegex.find(text)?.let { m ->
            val token = m.groupValues[1]
            val offsetDays = when (token) {
                "今天", "今日", "今晚", "今早" -> 0
                "明天", "明日", "明早", "明晚" -> 1
                "后天" -> 2
                "大后天" -> 3
                else -> 0
            }
            val target = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, offsetDays) }
            return DateMatch(
                year = target.get(Calendar.YEAR),
                month = target.get(Calendar.MONTH) + 1,
                day = target.get(Calendar.DAY_OF_MONTH),
                range = m.range
            )
        }

        weekdayRegex.find(text)?.let { m ->
            val prefix = m.groupValues[1]
            val targetDow = parseChineseWeekday(m.groupValues[2]) ?: return@let
            val currentDow = now.get(Calendar.DAY_OF_WEEK)
            // Convert Sunday=1..Saturday=7 to Monday=1..Sunday=7
            val curMonBased = if (currentDow == Calendar.SUNDAY) 7 else currentDow - 1
            val tgtMonBased = if (targetDow == Calendar.SUNDAY) 7 else targetDow - 1
            val delta = when (prefix) {
                "下下" -> (7 - curMonBased) + 7 + tgtMonBased
                "下" -> (7 - curMonBased) + tgtMonBased
                "本", "这" -> tgtMonBased - curMonBased
                else -> {
                    val diff = tgtMonBased - curMonBased
                    if (diff < 0) diff + 7 else diff
                }
            }
            val target = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, delta) }
            return DateMatch(
                year = target.get(Calendar.YEAR),
                month = target.get(Calendar.MONTH) + 1,
                day = target.get(Calendar.DAY_OF_MONTH),
                range = m.range
            )
        }

        for (m in monthDaySlashRegex.findAll(text)) {
            val moToken = m.groupValues[1]
            val sep = m.groupValues[2]
            val dToken = m.groupValues[3]
            val mo = moToken.toIntOrNull() ?: continue
            val d = dToken.toIntOrNull() ?: continue
            if (mo !in 1..12 || d !in 1..31) continue

            val before = text.substring(0, m.range.first)
            val after = text.substring((m.range.last + 1).coerceAtMost(text.length))
            if (numericUnitSuffixRegex.containsMatchIn(after)) continue
            if (decimalPrefixGuardRegex.containsMatchIn(before)) continue
            if (sep == ".") {
                // Dot-separated M.D (e.g. "3.14", "8.5", "9.9") is a decimal unless date/time context exists.
                if (!dateContextHintRegex.containsMatchIn(text)) continue
            } else if (sep == "-") {
                // Hyphen-separated M-D (e.g. "5-10") requires zero-padded MM-DD or date/time context.
                val zeroPadded = moToken.length == 2 && dToken.length == 2
                if (!zeroPadded && !dateContextHintRegex.containsMatchIn(text)) continue
            }

            val y = resolveYearForMonthDay(mo, d, now)
            if (isValidDate(y, mo, d)) {
                return DateMatch(y, mo, d, m.range)
            }
        }

        return null
    }

    private fun parseTime(text: String): TimeMatch? {
        colonTimeRangeRegex.find(text)?.let { m ->
            val startPeriod = m.groupValues[1].ifBlank { m.groupValues[4] }
            val startM = m.groupValues[3].toIntOrNull() ?: return@let
            val startTod = buildTimeOfDay(m.groupValues[2].toIntOrNull() ?: return@let, startM, startPeriod) ?: return@let
            val endPeriod = m.groupValues[5].ifBlank { m.groupValues[8] }.ifBlank { startPeriod }
            val endM = m.groupValues[7].toIntOrNull() ?: return@let
            val endTod = buildTimeOfDay(m.groupValues[6].toIntOrNull() ?: return@let, endM, endPeriod) ?: return@let
            return TimeMatch(startTod, endTod, m.range)
        }

        cnTimeRangeRegex.find(text)?.let { m ->
            val startPeriod = m.groupValues[1]
            val rawStartH = parseCnNumber(m.groupValues[2]) ?: return@let
            val startM = parseCnMinute(m.groupValues[3], m.groupValues[4])
            val startTod = buildTimeOfDay(rawStartH, startM, startPeriod) ?: return@let
            val endPeriod = m.groupValues[5].ifBlank { startPeriod }
            val rawEndH = parseCnNumber(m.groupValues[6]) ?: return@let
            val endM = parseCnMinute(m.groupValues[7], m.groupValues[8])
            val endTod = buildTimeOfDay(rawEndH, endM, endPeriod) ?: return@let
            return TimeMatch(startTod, endTod, m.range)
        }

        colonTimeRegex.find(text)?.let { m ->
            val period = m.groupValues[1].ifBlank { m.groupValues[4] }
            val min = m.groupValues[3].toIntOrNull() ?: return@let
            val tod = buildTimeOfDay(m.groupValues[2].toIntOrNull() ?: return@let, min, period) ?: return@let
            return TimeMatch(tod, null, m.range)
        }

        for (m in cnTimeRegex.findAll(text)) {
            val period = m.groupValues[1]
            val numToken = m.groupValues[2]
            val unitChar = m.groupValues[3]
            val minSuffix = m.groupValues[4]
            val minDigits = m.groupValues[5]
            val rawH = parseCnNumber(numToken) ?: continue
            val min = parseCnMinute(minSuffix, minDigits)

            val before = text.substring(0, m.range.first)
            val after = text.substring((m.range.last + 1).coerceAtMost(text.length))
            val hasClockMarker = after.startsWith("钟") || after.startsWith("整")
            if (period.isEmpty() && minSuffix.isEmpty() && !hasClockMarker) {
                if (numToken == "一" &&
                    (yiDianIdiomSuffixRegex.containsMatchIn(after) ||
                        yiDianIdiomPrefixRegex.containsMatchIn(before) ||
                        unitChar == "时")
                ) {
                    continue
                }
                if (unitChar == "点" && cnPointNonTimeFollowerRegex.containsMatchIn(after)) {
                    continue
                }
            }
            val tod = buildTimeOfDay(rawH, min, period) ?: continue
            return TimeMatch(tod, null, m.range)
        }

        amPmTimeRegex.find(text)?.let { m ->
            val rawH = m.groupValues[1].toIntOrNull() ?: return@let
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val period = m.groupValues[3]
            val tod = buildTimeOfDay(rawH, min, period) ?: return@let
            return TimeMatch(tod, null, m.range)
        }

        return null
    }

    private fun buildTitle(
        text: String,
        dateRange: IntRange?,
        timeRange: IntRange?,
        location: String?
    ): String {
        val sb = StringBuilder(text)
        val sortedRanges = listOfNotNull(dateRange, timeRange).sortedBy { it.first }
        val mergedRanges = mutableListOf<IntRange>()
        for (r in sortedRanges) {
            val prev = mergedRanges.lastOrNull()
            if (prev != null && r.first <= prev.last + 1) {
                mergedRanges[mergedRanges.lastIndex] = prev.first..maxOf(prev.last, r.last)
            } else {
                mergedRanges += r
            }
        }
        for (r in mergedRanges.asReversed()) {
            val start = r.first.coerceIn(0, sb.length)
            val endExclusive = (r.last + 1).coerceIn(start, sb.length)
            sb.replace(start, endExclusive, " ")
        }
        var candidate = sb.toString()
        if (!location.isNullOrBlank()) {
            candidate = candidate.replace(locationRegex, " ")
        }
        candidate = candidate
            .replace(multiWhitespaceRegex, " ")
            .trim()
            .replace(leadingFillerRegex, "")
            .replace(trailingFillerRegex, "")
            .trim()

        if (candidate.length < 2) {
            return text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(60).orEmpty()
                .ifBlank { "新建日程" }
        }
        return candidate.take(60)
    }

    private fun buildTimeOfDay(rawHour: Int, minute: Int, period: String): TimeOfDay? {
        if (minute !in 0..59 || rawHour !in 0..24) return null
        if (rawHour == 24) {
            return if (minute == 0) TimeOfDay(hour = 0, minute = 0, dayOverflow = 1) else null
        }
        val h = adjustHour(rawHour, period)
        return if (h in 0..23) TimeOfDay(hour = h, minute = minute) else null
    }

    private fun adjustHour(rawHour: Int, period: String): Int {
        val p = period.trim().lowercase()
        if (rawHour !in 0..23) return -1
        return when (p) {
            "下午", "傍晚", "晚上", "今晚", "明晚", "pm" -> {
                if (p == "pm" && rawHour !in 1..12) return -1
                if (rawHour in 1..11) rawHour + 12 else rawHour
            }
            "中午" -> {
                if (rawHour in 1..5) rawHour + 12 else rawHour
            }
            "凌晨", "am" -> {
                if (p == "am" && rawHour !in 1..12) return -1
                if (rawHour == 12) 0 else rawHour
            }
            else -> rawHour
        }
    }

    private fun parseCnMinute(fullSuffix: String, digitsGroup: String): Int {
        if (fullSuffix == "半") return 30
        if (fullSuffix == "一刻") return 15
        if (fullSuffix == "三刻") return 45
        return digitsGroup.toIntOrNull()?.coerceIn(0, 59) ?: 0
    }

    private fun parseCnNumber(token: String): Int? {
        token.toIntOrNull()?.let { return it }
        return when (token) {
            "零", "〇" -> 0
            "一" -> 1
            "二", "两" -> 2
            "三" -> 3
            "四" -> 4
            "五" -> 5
            "六" -> 6
            "七" -> 7
            "八" -> 8
            "九" -> 9
            "十" -> 10
            "十一" -> 11
            "十二" -> 12
            "十三" -> 13
            "十四" -> 14
            "十五" -> 15
            "十六" -> 16
            "十七" -> 17
            "十八" -> 18
            "十九" -> 19
            "二十" -> 20
            "二十一" -> 21
            "二十二" -> 22
            "二十三" -> 23
            else -> null
        }
    }

    private fun parseChineseWeekday(token: String): Int? = when (token) {
        "一", "1" -> Calendar.MONDAY
        "二", "2" -> Calendar.TUESDAY
        "三", "3" -> Calendar.WEDNESDAY
        "四", "4" -> Calendar.THURSDAY
        "五", "5" -> Calendar.FRIDAY
        "六", "6" -> Calendar.SATURDAY
        "日", "天", "7" -> Calendar.SUNDAY
        else -> null
    }

    private fun resolveYearForMonthDay(month: Int, day: Int, now: Calendar): Int {
        val curYear = now.get(Calendar.YEAR)
        val curMonth = now.get(Calendar.MONTH) + 1
        val curDay = now.get(Calendar.DAY_OF_MONTH)
        return if (month < curMonth || (month == curMonth && day < curDay - 1)) {
            curYear + 1
        } else {
            curYear
        }
    }

    private fun isValidDate(year: Int, month: Int, day: Int): Boolean {
        if (year !in 2020..2099 || month !in 1..12 || day !in 1..31) return false
        return runCatching {
            LocalDate.of(year, month, day)
            true
        }.getOrDefault(false)
    }
}
