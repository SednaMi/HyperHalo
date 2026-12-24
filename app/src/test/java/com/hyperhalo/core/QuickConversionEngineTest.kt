package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class QuickConversionEngineTest {

    private val freshNow = 1_780_000_000_000L
    private val freshUpdated = freshNow - 60_000L
    private val staleUpdated = freshNow - QuickConversionEngine.STALE_THRESHOLD_MS - 1_000L

    @Test
    fun convert_usdToSingleAndDualTargetCurrencies() {
        val single = QuickConversionEngine.convert(
            rawText = "$19.99",
            targetCurrencies = listOf("CNY"),
            ratesUpdatedAtMs = freshUpdated,
            nowMillis = freshNow
        )
        assertNotNull(single)
        single!!
        assertEquals(QuickConversionEngine.Kind.CURRENCY, single.kind)
        assertFalse(single.isStale)
        assertTrue(single.displayLine.contains("¥144.73"))
        assertFalse(single.displayLine.contains("较旧"))

        val dual = QuickConversionEngine.convert(
            rawText = "USD 100",
            targetCurrencies = listOf("CNY", "HKD"),
            ratesUpdatedAtMs = staleUpdated,
            nowMillis = freshNow
        )
        assertNotNull(dual)
        dual!!
        assertTrue(dual.isStale)
        assertTrue(dual.displayLine.contains("CNY"))
        assertTrue(dual.displayLine.contains("HKD"))
        assertTrue(dual.displayLine.endsWith("· 较旧"))
    }

    @Test
    fun convert_blocksCodeVariablesUrlsAndLongParagraphs() {
        // Shell/regex variable false-positive guard
        assertNull(QuickConversionEngine.convert("\$1", nowMillis = freshNow))
        assertNull(QuickConversionEngine.convert("\$2", nowMillis = freshNow))
        // Hex & CSS & URL guards
        assertNull(QuickConversionEngine.convert("0x10", nowMillis = freshNow))
        assertNull(QuickConversionEngine.convert("https://example.com/$50", nowMillis = freshNow))
        // Long text (> 30 non-whitespace chars) stays silent
        val longSentence = "这是一段超过三十个非空白字符的长句子用来验证顺手换算在长文场景下保持完全静默不打扰用户\$19.99"
        assertNull(QuickConversionEngine.convert(longSentence, nowMillis = freshNow))
    }

    @Test
    fun convert_unitsLengthWeightTemperatureAndStorage() {
        val temp = QuickConversionEngine.convert("77°F", nowMillis = freshNow)
        assertNotNull(temp)
        assertEquals(QuickConversionEngine.Kind.UNIT, temp!!.kind)
        assertTrue(temp.displayLine.contains("25 °C"))

        val height = QuickConversionEngine.convert("5'11\"", nowMillis = freshNow)
        assertNotNull(height)
        assertTrue(height!!.displayLine.contains("180.3 cm"))

        val weight = QuickConversionEngine.convert("10 lb", nowMillis = freshNow)
        assertNotNull(weight)
        assertTrue(weight!!.displayLine.contains("4.54 kg"))

        val speed = QuickConversionEngine.convert("60 mph", nowMillis = freshNow)
        assertNotNull(speed)
        assertTrue(speed!!.displayLine.contains("96.56 km/h"))
    }

    @Test
    fun convert_timezoneToLocalZone() {
        val now = ZonedDateTime.of(2026, 6, 10, 12, 0, 0, 0, ZoneOffset.ofHours(8))
            .toInstant()
            .toEpochMilli()
        val res = QuickConversionEngine.convert(
            rawText = "14:00 UTC",
            nowMillis = now,
            localZoneId = ZoneOffset.ofHours(8)
        )
        assertNotNull(res)
        assertEquals(QuickConversionEngine.Kind.TIMEZONE, res!!.kind)
        assertEquals("本地 22:00", res.displayLine)
        assertEquals("22:00", res.copyValue)
    }

    @Test
    fun convert_gbpChineseVariantsAndMaxTwoDecimals() {
        val inputs = listOf(
            "45 英镑",
            "45英镑",
            "45\u00A0英镑",
            "英镑 45",
            "45 镑",
            "45英磅",
            "£45",
            "价格\n45 英镑",
            "４５ 英镑"
        )
        val decimalRegex = Regex("""\.(\d+)""")
        for (input in inputs) {
            val res = QuickConversionEngine.convert(
                rawText = input,
                targetCurrencies = listOf("CNY"),
                ratesUpdatedAtMs = freshUpdated,
                nowMillis = freshNow
            )
            assertNotNull("Expected match for: $input", res)
            assertEquals(QuickConversionEngine.Kind.CURRENCY, res!!.kind)
            assertTrue("Expected ¥412.41 for $input, got ${res.displayLine}", res.displayLine.contains("¥412.41"))
            decimalRegex.findAll(res.displayLine).forEach { m ->
                assertTrue("Expected <=2 decimals in ${res.displayLine}", m.groupValues[1].length <= 2)
            }
        }
    }

    @Test
    fun convert_multiAmountRangeAndIndividualSelection() {
        val range = QuickConversionEngine.convert(
            rawText = "同一个会员，20 美元到 500 美元",
            targetCurrencies = listOf("CNY"),
            ratesUpdatedAtMs = freshUpdated,
            nowMillis = freshNow
        )
        assertNotNull(range)
        range!!
        assertEquals(QuickConversionEngine.Kind.CURRENCY, range.kind)
        assertTrue("Expected both 20 USD and 500 USD in ${range.displayLine}", range.displayLine.contains("¥144.8") && range.displayLine.contains("¥3,620"))
        assertTrue(range.displayLine.contains("~"))

        val single = QuickConversionEngine.convert(
            rawText = "500 美元",
            targetCurrencies = listOf("CNY"),
            ratesUpdatedAtMs = freshUpdated,
            nowMillis = freshNow
        )
        assertNotNull(single)
        assertTrue(single!!.displayLine.contains("¥3,620"))
    }

    @Test
    fun convert_handlesThousandsDecimalsKbUnitAndRejectsFalsePositives() {
        val prefix = QuickConversionEngine.convert(
            rawText = "\$1,299.99",
            targetCurrencies = listOf("CNY"),
            ratesUpdatedAtMs = freshUpdated,
            nowMillis = freshNow
        )
        assertNotNull(prefix)
        assertTrue("Expected ¥9,411.93, got ${prefix!!.displayLine}", prefix.displayLine.contains("¥9,411.93"))

        val suffix = QuickConversionEngine.convert(
            rawText = "1,299.99 USD",
            targetCurrencies = listOf("CNY"),
            ratesUpdatedAtMs = freshUpdated,
            nowMillis = freshNow
        )
        assertNotNull(suffix)
        assertTrue("Expected ¥9,411.93, got ${suffix!!.displayLine}", suffix.displayLine.contains("¥9,411.93"))

        val km = QuickConversionEngine.convert("1,500 km", nowMillis = freshNow)
        assertNotNull(km)
        assertTrue("Expected ~932.1 mi, got ${km!!.displayLine}", km.displayLine.contains("932.1 mi"))

        val kmAfterZhComma = QuickConversionEngine.convert("距离，1,500 km", nowMillis = freshNow)
        assertNotNull(kmAfterZhComma)
        assertTrue("Expected ~932.1 mi, got ${kmAfterZhComma!!.displayLine}", kmAfterZhComma.displayLine.contains("932.1 mi"))

        val kb = QuickConversionEngine.convert("2048 KB", nowMillis = freshNow)
        assertNotNull(kb)
        assertEquals(QuickConversionEngine.Kind.UNIT, kb!!.kind)
        assertTrue("Expected 2 MB, got ${kb.displayLine}", kb.displayLine.contains("2 MB"))

        // False positives must stay silent
        assertNull(QuickConversionEngine.convert("2 in 1", nowMillis = freshNow))
        assertNull(QuickConversionEngine.convert("3 in stock", nowMillis = freshNow))
        assertNull(QuickConversionEngine.convert("3块电池", nowMillis = freshNow))
        assertNull(QuickConversionEngine.convert("1元二次方程", nowMillis = freshNow))
        assertNull(QuickConversionEngine.convert("3刀流", nowMillis = freshNow))

        // "10x $50" must NOT be blocked by hex literal guard
        val tenX = QuickConversionEngine.convert(
            rawText = "10x \$50",
            targetCurrencies = listOf("CNY"),
            ratesUpdatedAtMs = freshUpdated,
            nowMillis = freshNow
        )
        assertNotNull(tenX)
        assertTrue(tenX!!.displayLine.contains("¥362"))

        // Non-range dual amount must NOT fabricate "~"
        val sumExpr = QuickConversionEngine.convert(
            rawText = "\$10 + \$20",
            targetCurrencies = listOf("CNY"),
            ratesUpdatedAtMs = freshUpdated,
            nowMillis = freshNow
        )
        assertNotNull(sumExpr)
        assertFalse("Must not format '+' as range '~': ${sumExpr!!.displayLine}", sumExpr.displayLine.contains("~"))
    }

    @Test
    fun convert_timezoneValidatesCstClockHoursAndOffsetBounds() {
        val now = ZonedDateTime.of(2026, 6, 10, 12, 0, 0, 0, ZoneOffset.ofHours(8))
            .toInstant()
            .toEpochMilli()

        // CST is China Standard Time (UTC+8): same as UTC+8 local -> null; vs UTC+0 -> 02:00
        assertNull(
            QuickConversionEngine.convert("10:00 CST", nowMillis = now, localZoneId = ZoneOffset.ofHours(8))
        )
        val cstToUtc = QuickConversionEngine.convert("10:00 CST", nowMillis = now, localZoneId = ZoneOffset.UTC)
        assertNotNull(cstToUtc)
        assertEquals("本地 02:00", cstToUtc!!.displayLine)

        // Invalid 12-hour clock and out-of-range UTC offset must be rejected
        assertNull(QuickConversionEngine.convert("15am EST", nowMillis = now, localZoneId = ZoneOffset.ofHours(8)))
        assertNull(QuickConversionEngine.convert("10:00 UTC+99", nowMillis = now, localZoneId = ZoneOffset.ofHours(8)))
    }
}
