package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class CalendarEventExtractorTest {

    // Fixed anchor: Wednesday, 2026-06-10 10:00:00 local time
    private fun anchorMillis(): Long = Calendar.getInstance().apply {
        set(2026, Calendar.JUNE, 10, 10, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun calOf(millis: Long): Calendar = Calendar.getInstance().apply {
        timeInMillis = millis
    }

    @Test
    fun extract_fullDateWithColonTimeRangeAndLocation() {
        val text = "2026年6月18日 14:00-15:30 产品评审会 地点：3楼会议室A"
        val event = CalendarEventExtractor.extract(text, anchorMillis())

        assertNotNull(event)
        event!!
        assertFalse(event.allDay)
        val begin = calOf(event.beginTimeMillis!!)
        val end = calOf(event.endTimeMillis!!)
        assertEquals(2026, begin.get(Calendar.YEAR))
        assertEquals(Calendar.JUNE, begin.get(Calendar.MONTH))
        assertEquals(18, begin.get(Calendar.DAY_OF_MONTH))
        assertEquals(14, begin.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, begin.get(Calendar.MINUTE))
        assertEquals(15, end.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, end.get(Calendar.MINUTE))
        assertEquals("3楼会议室A", event.location)
        assertTrue(event.title.contains("产品评审会"))
    }

    @Test
    fun extract_relativeTomorrowWithChineseAfternoonTime() {
        val text = "提醒我明天下午3点半去牙科复诊"
        val event = CalendarEventExtractor.extract(text, anchorMillis())

        assertNotNull(event)
        event!!
        assertFalse(event.allDay)
        val begin = calOf(event.beginTimeMillis!!)
        assertEquals(2026, begin.get(Calendar.YEAR))
        assertEquals(Calendar.JUNE, begin.get(Calendar.MONTH))
        assertEquals(11, begin.get(Calendar.DAY_OF_MONTH))
        assertEquals(15, begin.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, begin.get(Calendar.MINUTE))
        assertEquals(60L * 60L * 1000L, event.endTimeMillis!! - event.beginTimeMillis!!)
        assertTrue(event.title.contains("牙科复诊"))
    }

    @Test
    fun extract_nextWeekdayWithAmPmTime() {
        // Anchor is Wed 2026-06-10 -> 下周五 is 2026-06-19
        val text = "下周五 4:30pm 团队同步"
        val event = CalendarEventExtractor.extract(text, anchorMillis())

        assertNotNull(event)
        event!!
        assertFalse(event.allDay)
        val begin = calOf(event.beginTimeMillis!!)
        assertEquals(2026, begin.get(Calendar.YEAR))
        assertEquals(Calendar.JUNE, begin.get(Calendar.MONTH))
        assertEquals(19, begin.get(Calendar.DAY_OF_MONTH))
        assertEquals(16, begin.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, begin.get(Calendar.MINUTE))
    }

    @Test
    fun extract_dateOnlyProducesAllDayEvent() {
        val text = "6月25日 提交物理 IA 初稿"
        val event = CalendarEventExtractor.extract(text, anchorMillis())

        assertNotNull(event)
        event!!
        assertTrue(event.allDay)
        val begin = calOf(event.beginTimeMillis!!)
        assertEquals(2026, begin.get(Calendar.YEAR))
        assertEquals(Calendar.JUNE, begin.get(Calendar.MONTH))
        assertEquals(25, begin.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun extract_ignoresBareUrlAndPlainNonDateText() {
        assertNull(CalendarEventExtractor.extract("https://example.com/2026/06/18/post", anchorMillis()))
        assertFalse(CalendarEventExtractor.hasCalendarSignal("这是一段没有日期和时间的普通文字", anchorMillis()))
    }

    @Test
    fun extractOrFallback_producesUsableEventEvenWithoutDateOrTime() {
        val event = CalendarEventExtractor.extractOrFallback("买牛奶和燕麦", anchorMillis())
        assertEquals("买牛奶和燕麦", event.title)
        assertFalse(event.allDay)
        val begin = calOf(event.beginTimeMillis!!)
        assertEquals(11, begin.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, begin.get(Calendar.MINUTE))
    }
}
