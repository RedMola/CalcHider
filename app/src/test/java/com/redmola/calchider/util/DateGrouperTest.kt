package com.redmola.calchider.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class DateGrouperTest {

    private val zone = ZoneId.of("Asia/Seoul")
    private fun millis(text: String): Long =
        LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    private val now = millis("2026-12-29T12:00")

    @Test
    fun labelsTodayAndYesterday() {
        assertEquals("오늘", DateGrouper.label(millis("2026-12-29T00:10"), now, zone))
        assertEquals("어제", DateGrouper.label(millis("2026-12-28T23:50"), now, zone))
    }

    @Test
    fun labelsThisWeekAndThisMonth() {
        assertEquals("이번 주", DateGrouper.label(millis("2026-12-24T09:00"), now, zone))
        assertEquals("이번 달", DateGrouper.label(millis("2026-12-01T09:00"), now, zone))
    }

    @Test
    fun labelsOlderDatesByYearAndMonth() {
        assertEquals("2026년 11월", DateGrouper.label(millis("2026-11-15T09:00"), now, zone))
        assertEquals("2025년 12월", DateGrouper.label(millis("2025-12-15T09:00"), now, zone))
    }

    @Test
    fun futureTimestampFallsIntoMonthOrYearLabel() {
        assertEquals("이번 달", DateGrouper.label(millis("2026-12-31T09:00"), now, zone))
        assertEquals("2027년 1월", DateGrouper.label(millis("2027-01-02T09:00"), now, zone))
    }
}
